package com.raretango.aicompanion.llm

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.raretango.aicompanion.core.LlmBackend
import com.raretango.aicompanion.core.LlmRequest
import com.raretango.aicompanion.core.Models
import com.raretango.aicompanion.core.Reply
import com.raretango.aicompanion.core.UsageRecord
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** A model file stored on the phone. */
data class LocalModelFile(val name: String, val path: String, val size: Long)

/** A model worth trying first, downloadable once; after that everything runs offline. */
data class StarterModel(val label: String, val note: String, val url: String) {
    val fileName: String get() = url.substringAfterLast('/').substringBefore('?')
}

/**
 * Keeps .gguf models in the app's private storage and the currently loaded one in memory.
 * Only one model is loaded at a time; loading another frees the first.
 */
class LocalModels(private val context: Context) {
    val dir: File get() = File(context.filesDir, "llm").apply { mkdirs() }

    private var handle = 0L
    private var loadedPath: String? = null
    private var loadedCtx = 0
    private val lock = Any()

    companion object {
        val STARTERS = listOf(
            StarterModel("Qwen3 1.7B", "1.1 GB · fast, good for chatting", "https://huggingface.co/unsloth/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q4_K_M.gguf"),
            StarterModel("Llama 3.2 3B", "2.0 GB · balanced", "https://huggingface.co/bartowski/Llama-3.2-3B-Instruct-GGUF/resolve/main/Llama-3.2-3B-Instruct-Q4_K_M.gguf"),
            StarterModel("Gemma 3 4B", "2.5 GB · smartest of these, slower", "https://huggingface.co/unsloth/gemma-3-4b-it-GGUF/resolve/main/gemma-3-4b-it-Q4_K_M.gguf"),
            StarterModel("Qwen3 4B Instruct", "2.5 GB · smart, good at following the format", "https://huggingface.co/unsloth/Qwen3-4B-Instruct-2507-GGUF/resolve/main/Qwen3-4B-Instruct-2507-Q4_K_M.gguf"),
        )

        private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(2, TimeUnit.MINUTES).build()

        /** Threads for the model: the big cores, leaving some for the UI. */
        fun threads(): Int = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 6)
    }

    fun installed(): List<LocalModelFile> =
        dir.listFiles { f -> f.name.endsWith(".gguf") }?.sortedBy { it.name.lowercase() }
            ?.map { LocalModelFile(it.name.removeSuffix(".gguf"), it.path, it.length()) }.orEmpty()

    private fun displayName(uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { return it }
        }
        return uri.lastPathSegment ?: "model.gguf"
    }

    private fun safe(name: String) = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(100)

    /** Copies a .gguf picked in the file manager into app storage. */
    fun import(uri: Uri, onProgress: (Float) -> Unit): LocalModelFile {
        val name = displayName(uri)
        require(name.lowercase().endsWith(".gguf")) { "Pick a .gguf model file." }
        val target = File(dir, safe(name))
        val total = context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        val part = File(target.path + ".part")
        try {
            context.contentResolver.openInputStream(uri)!!.use { input -> copy(input, part, total, onProgress) }
            if (!part.renameTo(target)) throw IOException("Couldn't save the model.")
        } finally {
            part.delete()
        }
        return LocalModelFile(target.name.removeSuffix(".gguf"), target.path, target.length())
    }

    /** Downloads a model (once); afterwards it's used offline. */
    fun download(url: String, onProgress: (Float) -> Unit): LocalModelFile {
        val clean = url.trim()
        require(clean.startsWith("https://") || clean.startsWith("http://")) { "That doesn't look like a link." }
        val name = safe(clean.substringAfterLast('/').substringBefore('?').ifBlank { "model.gguf" })
        require(name.lowercase().endsWith(".gguf")) { "The link must point to a .gguf file." }
        val target = File(dir, name)
        val part = File(target.path + ".part")
        try {
            http.newCall(Request.Builder().url(clean).build()).execute().use { res ->
                if (!res.isSuccessful) throw IOException("Download failed (${res.code}).")
                val body = res.body ?: throw IOException("Empty download.")
                body.byteStream().use { copy(it, part, body.contentLength(), onProgress) }
            }
            if (!part.renameTo(target)) throw IOException("Couldn't save the model.")
        } finally {
            part.delete()
        }
        return LocalModelFile(target.name.removeSuffix(".gguf"), target.path, target.length())
    }

    private fun copy(input: java.io.InputStream, out: File, total: Long, onProgress: (Float) -> Unit) {
        out.outputStream().use { o ->
            val buf = ByteArray(1 shl 16)
            var done = 0L
            var last = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                o.write(buf, 0, n)
                done += n
                if (total > 0 && done - last > total / 200) { last = done; onProgress(done.toFloat() / total) }
            }
        }
        onProgress(1f)
    }

    fun delete(path: String) {
        synchronized(lock) {
            if (loadedPath == path) unloadLocked()
            File(path).delete()
        }
    }

    private fun unloadLocked() {
        if (handle != 0L) LlamaNative.free(handle)
        handle = 0L
        loadedPath = null
    }

    fun unload() = synchronized(lock) { unloadLocked() }

    /** Short description of the loaded model, or null. */
    fun describeLoaded(): String? = synchronized(lock) {
        if (handle == 0L) null else String(LlamaNative.describe(handle), Charsets.UTF_8)
    }

    private fun ensureLoaded(path: String, nCtx: Int): Long {
        if (handle != 0L && loadedPath == path && loadedCtx == nCtx) return handle
        unloadLocked()
        if (!File(path).exists()) throw IllegalStateException("The offline model file is missing. Pick a model in Settings > Brain.")
        LlamaNative.init(context.applicationInfo.nativeLibraryDir)
        handle = LlamaNative.load(path.toByteArray(), nCtx, threads())
        loadedPath = path
        loadedCtx = nCtx
        return handle
    }

    /** Stops the reply being written. */
    fun stop() {
        val h = handle
        if (h != 0L) LlamaNative.abort(h)
    }

    /** Runs one request on the model at [path]. Drops the oldest turns if the conversation is too long. */
    fun generate(path: String, nCtx: Int, req: LlmRequest): String = synchronized(lock) {
        val h = ensureLoaded(path, nCtx)
        var turns = req.turns
        while (true) {
            val roles = ArrayList<ByteArray>()
            val contents = ArrayList<ByteArray>()
            val system = req.system.joinToString("\n\n")
            if (system.isNotBlank()) { roles += "system".toByteArray(); contents += system.toByteArray(Charsets.UTF_8) }
            turns.forEach { roles += it.role.toByteArray(); contents += it.text.toByteArray(Charsets.UTF_8) }
            val buffer = ByteArrayOutputStream()
            val sink = req.onPartial?.let { cb ->
                PieceSink { bytes ->
                    buffer.write(bytes)
                    cb(decodeComplete(buffer.toByteArray()))
                    true
                }
            }
            try {
                val out = LlamaNative.generate(h, roles.toTypedArray(), contents.toTypedArray(), req.maxTokens.toInt().coerceAtMost(4096), req.temperature.toFloat(), sink)
                return String(out, Charsets.UTF_8)
            } catch (e: IllegalStateException) {
                if (e.message?.startsWith("TOO_LONG") != true) throw e
                // Drop the oldest exchange and try again; the summary keeps the gist.
                if (turns.size <= 1) throw IllegalStateException("That message is too long for the offline model. Raise its context size in Settings > Brain.")
                turns = turns.drop(if (turns.size > 2) 2 else 1).let { t -> if (t.firstOrNull()?.role == "assistant") t.drop(1) else t }
            }
        }
        @Suppress("UNREACHABLE_CODE")
        ""
    }

    /** Decodes UTF-8, leaving out a character that's only partly there yet. */
    private fun decodeComplete(bytes: ByteArray): String {
        var end = bytes.size
        // Walk back over a trailing incomplete multi-byte sequence.
        var i = end - 1
        var cont = 0
        while (i >= 0 && (bytes[i].toInt() and 0xC0) == 0x80 && cont < 3) { i--; cont++ }
        if (i >= 0) {
            val lead = bytes[i].toInt() and 0xFF
            val need = when { lead >= 0xF0 -> 3; lead >= 0xE0 -> 2; lead >= 0xC0 -> 1; else -> 0 }
            if (need > cont) end = i
        }
        return String(bytes, 0, end, Charsets.UTF_8)
    }
}

/** The on-phone brain. */
class LlamaCppBackend(private val models: LocalModels, private val path: String, private val nCtx: Int) : LlmBackend {
    override val label = "On-phone model"
    override val supportsImages = false

    override fun send(req: LlmRequest): Reply {
        val text = models.generate(path, nCtx, req)
        val id = Models.localId(File(path).name.removeSuffix(".gguf"))
        return Reply(text, id, "end_turn", UsageRecord(System.currentTimeMillis(), id, req.purpose, 0, 0, 0, 0))
    }
}
