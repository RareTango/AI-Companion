package com.raretango.aicompanion.core

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The link between the phone and the PC client, over your home Wi-Fi.
 *
 * The PC client runs a small web server (default port 8765). The phone authenticates with the
 * pairing code shown on the PC. Through it the phone can:
 *  - sync: both sides end up with the same memories, feelings, personality, summary and chats;
 *  - borrow the PC's brain (its local model or Claude) to write replies;
 *  - download the model the PC fine-tuned, to run it on the phone offline.
 */
object LinkProtocol {
    const val DEFAULT_PORT = 8765
    const val HELLO = "/api/link/hello"
    const val LLM = "/api/link/llm"
    const val SYNC = "/api/link/sync"
    const val MODEL = "/api/link/model"
    const val AVATARS = "/api/link/avatars"
    const val AVATAR_FILE = "/api/link/avatar"
    const val TTS = "/api/link/tts"

    private val mapper = ObjectMapper()

    fun requestToJson(req: LlmRequest): String {
        val o = mapper.createObjectNode()
        o.put("purpose", req.purpose).put("max_tokens", req.maxTokens).put("effort", req.effort)
            .put("temperature", req.temperature)
        val sys = o.putArray("system"); req.system.forEach { sys.add(it) }
        val turns = o.putArray("turns")
        req.turns.forEach { t ->
            val n = turns.addObject().put("role", t.role).put("text", t.text)
            t.image?.let { n.putObject("image").put("base64", it.base64).put("media_type", it.mediaType) }
        }
        return mapper.writeValueAsString(o)
    }

    fun requestFromJson(json: String): LlmRequest {
        val o = mapper.readTree(json)
        return LlmRequest(
            model = "",
            system = o.path("system").map { it.asText() },
            turns = o.path("turns").map { n ->
                val img = n.path("image").takeIf { it.isObject }?.let { ImageInput(it.path("base64").asText(), it.path("media_type").asText("image/jpeg")) }
                Turn(n.path("role").asText("user"), n.path("text").asText(""), img)
            },
            maxTokens = o.path("max_tokens").asLong(1024),
            effort = o.path("effort").asText("low"),
            purpose = o.path("purpose").asText("chat"),
            temperature = o.path("temperature").asDouble(0.8),
        )
    }

    fun replyToJson(r: Reply): String = mapper.writeValueAsString(
        mapper.createObjectNode().put("text", r.text).put("model", r.model).put("stop_reason", r.stopReason),
    )

    fun normalizeAddress(address: String): String {
        var a = address.trim().trimEnd('/')
        if (a.isEmpty()) return a
        if (!a.startsWith("http://") && !a.startsWith("https://")) a = "http://$a"
        // Add the default port when none was given.
        val hostPart = a.substringAfter("://")
        if (!hostPart.contains(':')) a = "$a:$DEFAULT_PORT"
        return a
    }
}

/** What the PC says about itself. */
data class PcInfo(
    val name: String,
    val companionName: String,
    val brain: String,
    val model: String,
    val tunedModelName: String?,
    val tunedModelSize: Long,
    val tunedModelUpdated: Long,
    /** The PC can speak her replies in her custom voice. */
    val customVoice: Boolean = false,
)

class PcLinkClient(address: String, private val token: String) {
    val base = LinkProtocol.normalizeAddress(address)
    private val mapper = ObjectMapper()

    private fun req(path: String) = Request.Builder().url(base + path).header("Authorization", "Bearer $token")

    private fun call(request: Request, client: OkHttpClient = http): String {
        try {
            client.newCall(request).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (res.code == 401) throw IOException("The PC rejected the pairing code. Check it in the PC client.")
                if (!res.isSuccessful) {
                    val msg = runCatching { mapper.readTree(body).path("error").asText() }.getOrNull().orEmpty()
                    throw IOException(msg.ifBlank { "The PC answered ${res.code}." })
                }
                return body
            }
        } catch (e: java.net.ConnectException) {
            throw IOException("Can't reach the PC at $base. Is the PC client running, and are both on the same Wi-Fi?", e)
        } catch (e: java.net.SocketTimeoutException) {
            throw IOException("The PC at $base didn't answer in time.", e)
        } catch (e: java.net.UnknownHostException) {
            throw IOException("Unknown PC address: $base", e)
        }
    }

    fun hello(): PcInfo {
        val o: JsonNode = mapper.readTree(call(req(LinkProtocol.HELLO).get().build(), quick))
        val tuned = o.path("tuned_model")
        return PcInfo(
            name = o.path("name").asText("PC"),
            companionName = o.path("companion").asText(""),
            brain = o.path("brain").asText(""),
            model = o.path("model").asText(""),
            tunedModelName = tuned.path("name").asText(null),
            tunedModelSize = tuned.path("size").asLong(0),
            tunedModelUpdated = tuned.path("updated").asLong(0),
            customVoice = o.path("custom_voice").asBoolean(false),
        )
    }

    /** Sends our snapshot and returns the PC's merged snapshot. */
    fun sync(snapshotJson: String): String =
        call(req(LinkProtocol.SYNC).post(snapshotJson.toRequestBody(JSON)).build())

    fun llm(request: LlmRequest): Reply {
        val o = mapper.readTree(call(req(LinkProtocol.LLM).post(LinkProtocol.requestToJson(request).toRequestBody(JSON)).build()))
        val model = "pc:" + o.path("model").asText("pc")
        return Reply(
            text = o.path("text").asText(""),
            model = model,
            stopReason = o.path("stop_reason").asText("end_turn"),
            // The PC records what it spent; the phone records nothing, so syncing never double-counts.
            usage = UsageRecord(System.currentTimeMillis(), model, request.purpose, 0, 0, 0, 0),
        )
    }

    /**
     * Her reply spoken in her custom voice by the PC, as a WAV file. Fails when the PC's custom
     * voice is off or still loading: the phone then uses its own voice.
     */
    fun speak(text: String, expression: String?): ByteArray {
        val o = mapper.createObjectNode().put("text", text)
        if (expression != null) o.put("expression", expression)
        try {
            voiceHttp.newCall(req(LinkProtocol.TTS).post(mapper.writeValueAsString(o).toRequestBody(JSON)).build()).execute().use { res ->
                if (res.code == 401) throw IOException("The PC rejected the pairing code.")
                if (!res.isSuccessful) {
                    val msg = runCatching { mapper.readTree(res.body?.string().orEmpty()).path("error").asText() }.getOrNull().orEmpty()
                    throw IOException(msg.ifBlank { "The PC couldn't speak (${res.code})." })
                }
                return res.body?.bytes() ?: throw IOException("The PC sent no audio.")
            }
        } catch (e: java.net.ConnectException) {
            throw IOException("Can't reach the PC at $base.", e)
        }
    }

    /** Downloads the PC's fine-tuned model to [target], reporting progress 0..1. */
    fun downloadModel(target: File, onProgress: (Float) -> Unit) {
        download(req(LinkProtocol.MODEL).get().build(), target, onProgress)
    }

    /** Avatar models installed on the PC: list of (type, name, path). */
    fun avatars(): List<Triple<String, String, String>> =
        mapper.readTree(call(req(LinkProtocol.AVATARS).get().build(), quick)).map {
            Triple(it.path("type").asText(), it.path("name").asText(), it.path("path").asText())
        }

    /** Downloads an avatar: a .vrm file, or a Live2D model folder packed as a .zip. */
    fun downloadAvatar(path: String, target: File, onProgress: (Float) -> Unit) {
        val url = (base + LinkProtocol.AVATAR_FILE).toHttpUrlWithQuery("path", path)
        download(Request.Builder().url(url).header("Authorization", "Bearer $token").get().build(), target, onProgress)
    }

    private fun String.toHttpUrlWithQuery(key: String, value: String): String =
        this + "?" + key + "=" + java.net.URLEncoder.encode(value, "UTF-8")

    private fun download(request: Request, target: File, onProgress: (Float) -> Unit) {
        val part = File(target.path + ".part")
        try {
            downloads.newCall(request).execute().use { res ->
                if (res.code == 401) throw IOException("The PC rejected the pairing code.")
                if (res.code == 404) throw IOException("The PC has nothing to send yet.")
                if (!res.isSuccessful) throw IOException("Download failed (${res.code}).")
                val body = res.body ?: throw IOException("Empty download.")
                val total = body.contentLength()
                body.byteStream().use { input ->
                    part.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        var done = 0L
                        var lastReport = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0 && done - lastReport > total / 200) { lastReport = done; onProgress(done.toFloat() / total) }
                        }
                    }
                }
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) throw IOException("Couldn't save ${target.name}.")
            onProgress(1f)
        } catch (e: java.net.ConnectException) {
            part.delete()
            throw IOException("Can't reach the PC at $base.", e)
        } catch (e: Exception) {
            part.delete()
            throw e
        }
    }

    companion object {
        private val JSON = "application/json".toMediaType()
        private val http = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.MINUTES).build()
        private val quick = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
        // Speaking a long reply on a PC without a graphics card can take a while.
        private val voiceHttp = OkHttpClient.Builder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(2, TimeUnit.MINUTES).build()
        private val downloads = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(5, TimeUnit.MINUTES).build()
    }
}

/** The phone uses the PC's brain. */
class PcLinkBackend(private val client: PcLinkClient) : LlmBackend {
    override val label = "PC"
    override val supportsImages = true
    override fun send(req: LlmRequest): Reply = client.llm(req)
}
