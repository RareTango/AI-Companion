package com.raretango.aicompanion.desktop

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.raretango.aicompanion.core.Backup
import com.raretango.aicompanion.core.Brains
import com.raretango.aicompanion.core.ChatMessage
import com.raretango.aicompanion.core.CompanionSettings
import com.raretango.aicompanion.core.Emotions
import com.raretango.aicompanion.core.ImageInput
import com.raretango.aicompanion.core.Keys
import com.raretango.aicompanion.core.LinkProtocol
import com.raretango.aicompanion.core.Models
import com.raretango.aicompanion.core.OpenAiCompatBackend
import com.raretango.aicompanion.core.Personalities
import com.raretango.aicompanion.core.Profile
import com.raretango.aicompanion.core.UsagePeriods
import com.raretango.aicompanion.core.UsageTotals
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import kotlin.concurrent.withLock

class HttpError(val code: Int, message: String) : Exception(message)

/**
 * One small web server for two audiences:
 *  - you, in the browser on this computer: the chat UI and its /api/... (local connections only);
 *  - your phone, over Wi-Fi: /api/link/... (needs the pairing code).
 */
class Server(private val c: Companion, private val port: Int) {
    private val mapper = ObjectMapper()
    private lateinit var http: HttpServer

    fun start() {
        val bind = if (c.config.prefs.allowPhones) InetSocketAddress(port) else InetSocketAddress("127.0.0.1", port)
        http = HttpServer.create(bind, 32)
        http.executor = Executors.newCachedThreadPool { r -> Thread(r, "http").apply { isDaemon = true } }
        http.createContext("/") { ex -> handle(ex) }
        http.start()
    }

    fun stop() = http.stop(0)

    // ------------------------------------------------------------------ plumbing

    private fun handle(ex: HttpExchange) {
        try {
            val path = ex.requestURI.path
            when {
                path.startsWith("/api/link/") -> link(ex, path)
                path.startsWith("/api/") -> { requireLocal(ex); api(ex, path) }
                else -> { requireLocal(ex); static(ex, path) }
            }
        } catch (e: HttpError) {
            sendJson(ex, e.code, mapper.createObjectNode().put("error", e.message))
        } catch (e: Exception) {
            sendJson(ex, 500, mapper.createObjectNode().put("error", friendly(e)))
        } finally {
            ex.close()
        }
    }

    private fun friendly(e: Exception): String = when (e) {
        is com.anthropic.errors.UnauthorizedException -> "Your API key was rejected. Check it in Settings."
        is com.anthropic.errors.RateLimitException -> "Too many requests right now. Wait a moment and try again."
        is com.anthropic.errors.AnthropicServiceException -> "Claude returned an error (${e.statusCode()}): ${e.message}"
        else -> e.message ?: e.javaClass.simpleName
    }

    /** The chat UI and its API are for this computer only. */
    private fun requireLocal(ex: HttpExchange) {
        if (!ex.remoteAddress.address.isLoopbackAddress) throw HttpError(403, "The PC client's screens are only available on this computer.")
    }

    private fun query(ex: HttpExchange): Map<String, String> =
        ex.requestURI.rawQuery.orEmpty().split('&').filter { it.contains('=') }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }

    private fun body(ex: HttpExchange): String = ex.requestBody.readBytes().toString(Charsets.UTF_8)
    private fun json(ex: HttpExchange): JsonNode = body(ex).let { if (it.isBlank()) mapper.createObjectNode() else mapper.readTree(it) }

    private fun send(ex: HttpExchange, code: Int, type: String, bytes: ByteArray) {
        ex.responseHeaders.set("Content-Type", type)
        ex.responseHeaders.set("Cache-Control", "no-store")
        ex.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) }
    }

    private fun sendJson(ex: HttpExchange, code: Int, node: Any) =
        send(ex, code, "application/json; charset=utf-8", mapper.writeValueAsBytes(node))

    private fun ok(ex: HttpExchange) = sendJson(ex, 200, mapper.createObjectNode().put("ok", true))

    private fun sendFile(ex: HttpExchange, f: File, type: String, download: String? = null) {
        ex.responseHeaders.set("Content-Type", type)
        if (download != null) ex.responseHeaders.set("Content-Disposition", "attachment; filename=\"$download\"")
        ex.sendResponseHeaders(200, f.length())
        ex.responseBody.use { out -> f.inputStream().use { it.copyTo(out) } }
    }

    private val types = mapOf(
        "html" to "text/html; charset=utf-8", "js" to "text/javascript; charset=utf-8", "css" to "text/css; charset=utf-8",
        "json" to "application/json", "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "webp" to "image/webp",
        "svg" to "image/svg+xml", "moc3" to "application/octet-stream", "vrm" to "application/octet-stream", "wav" to "audio/wav",
        "mp3" to "audio/mpeg", "ico" to "image/x-icon",
    )

    private fun typeOf(name: String) = types[name.substringAfterLast('.').lowercase()] ?: "application/octet-stream"

    /** Serves a file under [root] without letting ".." escape it. */
    private fun serveUnder(ex: HttpExchange, root: File, rel: String) {
        val f = File(root, URLDecoder.decode(rel, "UTF-8"))
        if (!f.canonicalPath.startsWith(root.canonicalPath + File.separator) || !f.isFile) throw HttpError(404, "Not found")
        sendFile(ex, f, typeOf(f.name))
    }

    private fun static(ex: HttpExchange, path: String) {
        when {
            path.startsWith("/models/") -> return serveUnder(ex, c.avatars.root, path.removePrefix("/models/"))
            path.startsWith("/photos/") -> return serveUnder(ex, c.photos, path.removePrefix("/photos/"))
        }
        val rel = if (path == "/") "index.html" else path.removePrefix("/")
        if (rel.contains("..")) throw HttpError(404, "Not found")
        val bytes = javaClass.getResourceAsStream("/web/$rel")?.use { it.readBytes() } ?: throw HttpError(404, "Not found")
        send(ex, 200, typeOf(rel), bytes)
    }

    // ------------------------------------------------------------------ phone link

    private fun constantTimeEquals(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    private fun link(ex: HttpExchange, path: String) {
        val auth = ex.requestHeaders.getFirst("Authorization").orEmpty().removePrefix("Bearer ").trim()
        if (auth.isEmpty() || !constantTimeEquals(auth.uppercase(), c.config.prefs.pairingCode)) throw HttpError(401, "Wrong pairing code.")
        when (path) {
            LinkProtocol.HELLO -> {
                val s = c.config.settings
                val o = mapper.createObjectNode()
                    .put("name", runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrDefault("PC"))
                    .put("version", c.version).put("companion", s.companionName).put("brain", s.brain)
                    .put("model", if (s.brain == Brains.CLAUDE) s.chatModel else s.localModel)
                o.put("custom_voice", c.voice.enabled() && c.voice.toolsInstalled())
                c.tunedModel()?.let { f -> o.putObject("tuned_model").put("name", f.name.removeSuffix(".gguf")).put("size", f.length()).put("updated", f.lastModified()) }
                sendJson(ex, 200, o)
            }
            LinkProtocol.SYNC -> send(ex, 200, "application/json; charset=utf-8", c.sync(body(ex)).toByteArray())
            LinkProtocol.LLM -> {
                val reply = c.phoneLlm(LinkProtocol.requestFromJson(body(ex)))
                send(ex, 200, "application/json; charset=utf-8", LinkProtocol.replyToJson(reply).toByteArray())
            }
            LinkProtocol.MODEL -> {
                val f = c.tunedModel() ?: throw HttpError(404, "No trained model yet. Train one in the PC client first.")
                sendFile(ex, f, "application/octet-stream", f.name)
            }
            LinkProtocol.TTS -> {
                if (!c.voice.enabled()) throw HttpError(409, "Her custom voice is off on the PC.")
                val o = json(ex)
                sendVoice(ex, o.path("text").asText(""), o.path("expression").asText(null))
            }
            LinkProtocol.AVATARS -> {
                val arr = mapper.createArrayNode()
                c.avatars.installed().forEach { arr.addObject().put("type", it.type).put("name", it.name).put("path", it.path) }
                sendJson(ex, 200, arr)
            }
            LinkProtocol.AVATAR_FILE -> {
                val p = query(ex)["path"] ?: throw HttpError(400, "Missing path")
                if (c.avatars.installed().none { it.path == p }) throw HttpError(404, "No such avatar")
                ex.responseHeaders.set("Content-Type", "application/octet-stream")
                ex.sendResponseHeaders(200, 0) // chunked: Live2D folders are zipped on the fly
                ex.responseBody.use { c.avatars.send(p, it) }
            }
            else -> throw HttpError(404, "Unknown link request")
        }
    }

    // ------------------------------------------------------------------ the UI's API

    private fun api(ex: HttpExchange, path: String) {
        val method = ex.requestMethod
        when (path) {
            "/api/state" -> sendJson(ex, 200, state())
            "/api/messages" -> sendJson(ex, 200, messages(c.store.recentMessages(query(ex)["limit"]?.toIntOrNull() ?: 200)))
            "/api/chat" -> sendJson(ex, 200, chat(json(ex)))
            "/api/settings" -> { applySettings(json(ex)); sendJson(ex, 200, state()) }
            "/api/personality" -> {
                val p = Personalities.fromJson(json(ex).toString())
                c.engine.savePersonality(p)
                sendJson(ex, 200, state())
            }
            "/api/memories" -> when (method) {
                "POST" -> {
                    val text = json(ex).path("text").asText("").trim()
                    if (text.isEmpty()) throw HttpError(400, "Write something to remember.")
                    c.store.addMemory(text, "fact", 4)
                    sendJson(ex, 200, state())
                }
                "DELETE" -> { c.store.deleteMemory(query(ex)["id"]?.toLongOrNull() ?: throw HttpError(400, "Missing id")); sendJson(ex, 200, state()) }
                else -> throw HttpError(405, "Method not allowed")
            }
            "/api/feelings/dismiss" -> { c.lock.withLock { c.engine.dismissConcern(json(ex).path("id").asText()) }; sendJson(ex, 200, state()) }
            "/api/memories/forget-all" -> { c.lock.withLock { c.store.deleteAllMemories(); c.engine.setSummary("") }; sendJson(ex, 200, state()) }
            "/api/learn" -> {
                val msg = c.lock.withLock { c.engine.learn(force = true).describe(c.config.settings.companionName) }
                sendJson(ex, 200, state().put("notice", msg))
            }
            "/api/fresh" -> {
                c.lock.withLock { runCatching { c.engine.learn(force = true) }; c.engine.startFresh() }
                sendJson(ex, 200, state().put("notice", "Started a fresh conversation. She still remembers you."))
            }
            "/api/delete-history" -> { c.lock.withLock { c.engine.deleteHistory() }; c.photos.listFiles()?.forEach { it.delete() }; sendJson(ex, 200, state()) }
            "/api/usage" -> sendJson(ex, 200, usage())
            "/api/backup" -> {
                val (j, _) = c.lock.withLock { Backup.export(c.store, c.version, Profile.fromJson(c.store.getValue(Keys.PROFILE))) }
                c.store.setValue(Keys.LAST_BACKUP, System.currentTimeMillis().toString())
                ex.responseHeaders.set("Content-Disposition", "attachment; filename=\"ai-companion-backup-${java.time.LocalDate.now()}.json\"")
                send(ex, 200, "application/json; charset=utf-8", j.toByteArray())
            }
            "/api/restore" -> {
                val r = c.lock.withLock { Backup.merge(c.store, body(ex), Profile.fromJson(c.store.getValue(Keys.PROFILE))) }
                r.profile?.let { c.config.update(s = it.applyTo(c.config.settings)) }
                sendJson(ex, 200, state().put("notice", r.counts.describe("Restored")))
            }
            "/api/local-models" -> {
                val s = c.config.settings
                val list = OpenAiCompatBackend(json(ex).path("url").asText(s.localServerUrl).ifBlank { s.localServerUrl }, "").listModels()
                val arr = mapper.createArrayNode(); list.forEach { arr.add(it) }
                sendJson(ex, 200, mapper.createObjectNode().set<JsonNode>("models", arr))
            }
            "/api/avatars/import" -> {
                val name = query(ex)["name"] ?: throw HttpError(400, "Missing file name")
                val a = c.avatars.import(name, ex.requestBody)
                if (a.type != "core") c.config.update(p = c.config.prefs.copy(avatarType = a.type, avatarPath = a.path))
                sendJson(ex, 200, state().put("notice", if (a.type == "core") "Live2D runtime imported." else "Imported ${a.name}."))
            }
            "/api/avatars/delete" -> {
                val p = json(ex).path("path").asText()
                c.avatars.delete(p)
                if (c.config.prefs.avatarPath == p) c.config.update(p = c.config.prefs.copy(avatarType = "builtin", avatarPath = ""))
                sendJson(ex, 200, state())
            }
            "/api/pairing/reset" -> { c.config.update(p = c.config.prefs.copy(pairingCode = newPairingCode())); sendJson(ex, 200, state()) }
            "/api/train/export" -> {
                val (f, stats) = c.trainer.exportDataset()
                sendJson(ex, 200, state().put("notice", "Saved ${stats.describe()} to ${f.path}."))
            }
            "/api/train/install" -> { c.trainer.installTools(); sendJson(ex, 200, state()) }
            "/api/train/start" -> { c.trainer.train(); sendJson(ex, 200, state()) }
            "/api/train/stop" -> { c.trainer.stop(); sendJson(ex, 200, state()) }
            "/api/train/use" -> {
                val name = c.config.prefs.tunedOllamaName.ifBlank { throw HttpError(400, "The trained model isn't in Ollama. Add it with: ollama create <name> -f Modelfile (in the training folder).") }
                c.updateSettings(c.config.settings.copy(brain = Brains.LOCAL, localModel = name))
                sendJson(ex, 200, state().put("notice", "She's now using her trained brain."))
            }
            "/api/voice/install" -> { c.voice.installTools(); sendJson(ex, 200, state()) }
            "/api/voice/start" -> { c.voice.ensureServer(); sendJson(ex, 200, state()) }
            "/api/voice/stop" -> { c.voice.stopServer(); sendJson(ex, 200, state()) }
            "/api/voice/say" -> {
                val o = json(ex)
                sendVoice(ex, o.path("text").asText(""), o.path("expression").asText(null), o.path("sample").asText(c.config.prefs.customVoice))
            }
            "/api/voice/sample" -> {
                val f = c.voice.sampleFile(query(ex)["file"].orEmpty()) ?: throw HttpError(404, "No such recording")
                sendFile(ex, f, "audio/wav")
            }
            "/api/voice/samples/import" -> {
                val s = c.voice.importSample(query(ex)["name"] ?: "voice", ex.requestBody.readBytes())
                // A new recording becomes her voice straight away.
                c.config.update(p = c.config.prefs.copy(customVoice = s.file))
                sendJson(ex, 200, state().put("notice", "Saved \"${s.name}\" (${"%.0f".format(s.seconds)} s) as her voice."))
            }
            "/api/voice/samples/delete" -> {
                val file = json(ex).path("file").asText()
                c.voice.deleteSample(file)
                if (c.config.prefs.customVoice == file) c.config.update(p = c.config.prefs.copy(customVoice = ""))
                sendJson(ex, 200, state())
            }
            else -> throw HttpError(404, "Unknown request")
        }
    }

    /** Her custom voice as a WAV, or 503 with a reason when it isn't available (the caller falls back to the system voice). */
    private fun sendVoice(ex: HttpExchange, text: String, expression: String?, sample: String = c.config.prefs.customVoice) {
        if (text.isBlank()) throw HttpError(400, "Nothing to say.")
        val wav = try {
            c.voice.speak(text.take(4000), expression, sample)
        } catch (e: VoiceStudio.VoiceUnavailable) {
            throw HttpError(503, e.message ?: "Her voice isn't available.")
        }
        send(ex, 200, "audio/wav", wav)
    }

    private fun chat(req: JsonNode): ObjectNode {
        val text = req.path("text").asText("")
        val img = req.path("image")
        var image: ImageInput? = null
        var imagePath: String? = null
        if (img.isObject) {
            val b64 = img.path("base64").asText()
            image = ImageInput(b64, img.path("media_type").asText("image/jpeg"))
            val f = File(c.photos, "photo_${System.currentTimeMillis()}.jpg")
            f.writeBytes(Base64.getDecoder().decode(b64))
            imagePath = f.path
        }
        val result = c.engine.chat(text, image, imagePath)
        c.maintainLater()
        val o = mapper.createObjectNode()
        o.set<JsonNode>("user", message(result.userMessage))
        o.set<JsonNode>("reply", message(result.reply))
        result.notice?.let { o.put("notice", it) }
        return o
    }

    private fun message(m: ChatMessage): ObjectNode = mapper.createObjectNode()
        .put("id", m.id).put("role", m.role).put("text", m.displayText).put("ts", m.ts).put("expression", m.expression)
        .put("photo", m.imagePath?.let { p -> File(p).takeIf { it.exists() && it.parentFile.canonicalPath == c.photos.canonicalPath }?.let { "/photos/" + it.name } })

    private fun messages(list: List<ChatMessage>) = mapper.createArrayNode().apply { list.forEach { add(message(it)) } }

    private fun applySettings(o: JsonNode) {
        var s: CompanionSettings = c.config.settings
        fun str(k: String) = o.path(k).takeIf { it.isTextual }?.asText()
        str("brain")?.let { s = s.copy(brain = it) }
        str("api_key")?.let { s = s.copy(apiKey = it.trim()) }
        str("companion_name")?.let { s = s.copy(companionName = it.ifBlank { "Aiko" }) }
        str("user_name")?.let { s = s.copy(userName = it) }
        str("chat_model")?.let { s = s.copy(chatModel = it) }
        str("memory_model")?.let { s = s.copy(memoryModel = it) }
        str("effort")?.let { s = s.copy(effort = it) }
        str("reply_length")?.let { s = s.copy(replyLength = it) }
        str("local_model")?.let { s = s.copy(localModel = it) }
        str("local_server_url")?.let { s = s.copy(localServerUrl = it.trim()) }
        if (o.has("temperature")) s = s.copy(temperature = o.path("temperature").asDouble(s.temperature).coerceIn(0.0, 2.0))
        if (o.has("max_reply_tokens")) s = s.copy(maxReplyTokens = o.path("max_reply_tokens").asLong(s.maxReplyTokens).coerceIn(256, 16000))
        if (o.has("history_limit")) s = s.copy(historyLimit = o.path("history_limit").asInt(s.historyLimit).coerceIn(8, 200))
        if (o.has("keep_recent")) s = s.copy(keepRecent = o.path("keep_recent").asInt(s.keepRecent).coerceIn(2, 100))
        if (o.has("learn_every")) s = s.copy(learnEvery = o.path("learn_every").asInt(s.learnEvery).coerceIn(1, 50))
        if (o.has("memories_per_message")) s = s.copy(memoriesPerMessage = o.path("memories_per_message").asInt(s.memoriesPerMessage).coerceIn(0, 20))
        if (o.has("daily_cost_limit")) s = s.copy(dailyCostLimit = o.path("daily_cost_limit").asDouble(0.0))
        if (o.has("weekly_cost_limit")) s = s.copy(weeklyCostLimit = o.path("weekly_cost_limit").asDouble(0.0))
        if (o.has("hard_stop")) s = s.copy(hardStop = o.path("hard_stop").asBoolean())
        if (o.has("use_fallback")) s = s.copy(useFallback = o.path("use_fallback").asBoolean())
        c.updateSettings(s)

        var p = c.config.prefs
        if (o.has("voice_enabled")) p = p.copy(voiceEnabled = o.path("voice_enabled").asBoolean())
        if (o.has("speech_rate")) p = p.copy(speechRate = o.path("speech_rate").asDouble(1.0))
        if (o.has("speech_pitch")) p = p.copy(speechPitch = o.path("speech_pitch").asDouble(1.25))
        if (o.has("voice_engine")) p = p.copy(voiceEngine = if (o.path("voice_engine").asText() == "custom") "custom" else "system")
        if (o.has("custom_voice")) p = p.copy(customVoice = o.path("custom_voice").asText(""))
        if (o.has("voice_expressiveness")) p = p.copy(voiceExpressiveness = o.path("voice_expressiveness").asDouble(0.5).coerceIn(0.0, 1.0))
        str("avatar_type")?.let { p = p.copy(avatarType = it) }
        str("avatar_path")?.let { p = p.copy(avatarPath = it) }
        str("python_path")?.let { p = p.copy(pythonPath = it.trim()) }
        str("train_base_model")?.let { p = p.copy(trainBaseModel = it.trim()) }
        str("train_quant")?.let { p = p.copy(trainQuant = it) }
        if (o.has("train_epochs")) p = p.copy(trainEpochs = o.path("train_epochs").asInt(2).coerceIn(1, 10))
        if (o.has("allow_phones")) p = p.copy(allowPhones = o.path("allow_phones").asBoolean())
        val engineChanged = p.voiceEngine != c.config.prefs.voiceEngine
        if (p != c.config.prefs) c.config.update(p = p)
        if (engineChanged) {
            // Free the graphics card and memory when her custom voice is off.
            if (p.voiceEngine == "custom") Thread { c.voice.ensureServer() }.start() else c.voice.stopServer()
        }
    }

    private fun lanAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress }
            .map { it.hostAddress + ":" + port }
    }.getOrDefault(emptyList())

    private fun state(): ObjectNode {
        val s = c.config.settings
        val p = c.config.prefs
        val o = mapper.createObjectNode()
        o.put("version", c.version)
        Config.settingsToJson(s, o.putObject("settings"), includeSecrets = false)
        val pc = o.putObject("pc")
        pc.put("voice_enabled", p.voiceEnabled).put("speech_rate", p.speechRate).put("speech_pitch", p.speechPitch)
            .put("avatar_type", p.avatarType).put("avatar_path", p.avatarPath).put("python_path", p.pythonPath)
            .put("train_base_model", p.trainBaseModel).put("train_epochs", p.trainEpochs).put("train_quant", p.trainQuant)
            .put("voice_engine", p.voiceEngine).put("custom_voice", p.customVoice).put("voice_expressiveness", p.voiceExpressiveness)
            .put("allow_phones", p.allowPhones).put("pairing_code", p.pairingCode).put("port", port)
        val addrs = pc.putArray("addresses"); lanAddresses().forEach { addrs.add(it) }
        c.store.getValue(Keys.LAST_SYNC)?.toLongOrNull()?.let { pc.put("last_sync", it) }

        o.put("brain_problem", c.brainFor(s).notReady)
        val e = c.engine.emotion()
        val pers = c.engine.personality()
        o.putObject("emotion").put("happiness", e.happiness).put("energy", e.energy).put("affection", e.affection)
            .put("trust", e.trust).put("loneliness", e.loneliness).put("feeling", e.feeling).put("days", e.daysTogether)
            .put("label", Emotions.label(e, pers.relationship)).put("idle", Emotions.idleExpression(e))
        val eo = o.path("emotion") as ObjectNode
        eo.put("hurt", e.hurt).put("contentment", e.contentment).put("last_tone", e.lastTone).put("lately", Emotions.lately(e))
        val jr = eo.putArray("journal")
        e.journal.takeLast(7).forEach { jr.addObject().put("date", it.date).put("happiness", it.happiness).put("note", it.note) }
        val cr = eo.putArray("concerns")
        e.concerns.forEach { cr.addObject().put("id", it.id).put("text", it.text).put("kind", it.kind).put("due", it.due) }
        o.set<JsonNode>("personality", mapper.readTree(Personalities.toJson(pers)))
        val traits = o.putArray("traits")
        Personalities.TRAITS.forEach { t -> traits.addObject().put("key", t.key).put("label", t.label).put("low", t.low).put("high", t.high) }

        val mem = o.putArray("memories")
        c.store.allMemories().forEach { m -> mem.addObject().put("id", m.id).put("text", m.text).put("category", m.category).put("importance", m.importance).put("uses", m.useCount) }
        o.put("summary", c.store.getValue(Keys.SUMMARY).orEmpty())

        val b = c.engine.budget()
        o.putObject("budget").put("today_tokens", b.today.totalTokens).put("today_cost", b.today.costUsd)
            .put("week_tokens", b.week.totalTokens).put("week_cost", b.week.costUsd)

        val av = o.putArray("avatars")
        c.avatars.installed().forEach { av.addObject().put("type", it.type).put("name", it.name).put("path", it.path) }
        val models = o.putArray("claude_models")
        Models.SELECTABLE.forEach { models.addObject().put("id", it.id).put("label", it.label) }
        val bases = o.putArray("base_models")
        Trainer.BASE_MODELS.forEach { (id, label) -> bases.addObject().put("id", id).put("label", label) }

        val t = c.trainer.status
        val tr = o.putObject("training")
        tr.put("running", t.running).put("task", t.task).put("phase", t.phase).put("error", t.error).put("done", t.done)
            .put("tools_installed", c.trainer.toolsInstalled()).put("python", c.trainer.python())
        t.progress?.let { tr.put("progress", it) }
        val log = tr.putArray("log"); t.log.takeLast(60).forEach { log.add(it) }
        c.tunedModel()?.let { f -> tr.put("tuned_model", f.path).put("tuned_size", f.length()).put("tuned_ollama", p.tunedOllamaName) }
        val v = c.voice.status
        val vo = o.putObject("voice")
        vo.put("installed", c.voice.toolsInstalled()).put("installing", v.installing).put("server", v.serverState)
            .put("phase", v.phase).put("device", v.device).put("error", v.error)
        val vlog = vo.putArray("log"); v.log.takeLast(40).forEach { vlog.add(it) }
        val samples = vo.putArray("samples")
        c.voice.samples().forEach { samples.addObject().put("file", it.file).put("name", it.name).put("seconds", it.seconds) }
        c.lastNotice?.let { o.put("notice", it); c.lastNotice = null }
        return o
    }

    private fun usage(): ObjectNode {
        val since = minOf(UsagePeriods.startOfWeek(), System.currentTimeMillis() - 7L * 86_400_000L)
        val records = c.store.usageSince(since)
        val o = mapper.createObjectNode()
        val days = o.putArray("days")
        UsagePeriods.daily(records, 7).forEach { (d, t) -> days.addObject().put("day", d.toString()).put("tokens", t.totalTokens).put("cost", t.costUsd) }
        val by = o.putArray("by_model")
        records.groupBy { it.model }.forEach { (m, list) ->
            val t = UsageTotals.of(list)
            by.addObject().put("model", if (Models.isCloud(m)) Models.byId(m).label.substringBefore(" (") else m.removePrefix("local:") + " (offline)")
                .put("calls", t.calls).put("tokens", t.totalTokens).put("cost", t.costUsd)
        }
        return o
    }
}
