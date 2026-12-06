package com.raretango.aicompanion.desktop

import com.fasterxml.jackson.databind.ObjectMapper
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.SecureRandom
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Her custom voice. A voice-cloning model (Chatterbox, run by voice/voice_server.py in its own
 * Python environment) speaks in the voice of a short sample recording, with more or less
 * expression depending on how she feels. The PC's browser UI plays it, and the phone can ask
 * for it over the link.
 */
class VoiceStudio(private val home: File, private val config: Config) {
    data class Status(
        val installing: Boolean = false,
        val serverState: String = "off", // off | starting | ready | error
        val phase: String = "",
        val device: String = "",
        val error: String? = null,
        val log: List<String> = emptyList(),
    )

    data class Sample(val file: String, val name: String, val size: Long, val seconds: Double)

    private val mapper = ObjectMapper()
    val dir: File get() = File(home, "voice").apply { mkdirs() }
    val samplesDir: File get() = File(dir, "samples").apply { mkdirs() }
    private val venv: File get() = File(dir, "venv")
    private val token = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    @Volatile var status = Status(); private set
    @Volatile private var server: Process? = null
    @Volatile private var port = 0
    private val log = ArrayDeque<String>()

    companion object {
        private val IS_WINDOWS = System.getProperty("os.name").lowercase().contains("win")

        /** How strongly each expression colours her voice, added to her expressiveness setting. */
        private val EXPRESSION_BOOST = mapOf(
            "excited" to 0.3, "surprised" to 0.25, "happy" to 0.15, "love" to 0.15, "pouty" to 0.1,
            "neutral" to 0.0, "thinking" to -0.05, "shy" to -0.05, "sad" to -0.1, "sleepy" to -0.15,
        )
    }

    private fun venvPython(): File = if (IS_WINDOWS) File(venv, "Scripts/python.exe") else File(venv, "bin/python")
    private fun basePython(): String = config.prefs.pythonPath.ifBlank { if (IS_WINDOWS) "python" else "python3" }

    fun toolsInstalled(): Boolean = venvPython().exists() && File(dir, "installed").exists()

    fun enabled(): Boolean = config.prefs.voiceEngine == "custom"

    private fun line(s: String) {
        synchronized(log) {
            log.addLast(s)
            while (log.size > 300) log.removeFirst()
            status = status.copy(log = log.toList())
        }
    }

    private fun extractScripts(): File {
        for (name in listOf("voice_server.py", "requirements.txt")) {
            javaClass.getResourceAsStream("/voice/$name")?.use { input -> File(dir, name).outputStream().use { input.copyTo(it) } }
        }
        return dir
    }

    private fun env(pb: ProcessBuilder): ProcessBuilder = pb.apply {
        environment()["PYTHONIOENCODING"] = "utf-8"
        environment()["TQDM_DISABLE"] = "1"
        environment()["HF_HUB_DISABLE_PROGRESS_BARS"] = "1"
        environment()["PIP_PROGRESS_BAR"] = "off"
        environment()["VOICE_TOKEN"] = token
    }

    // ------------------------------------------------------------------ install

    /** Sets up the voice model's private Python environment (one time, needs internet, a few GB). */
    @Synchronized
    fun installTools(): Boolean {
        if (status.installing) return false
        stopServer()
        extractScripts()
        File(dir, "installed").delete()
        val py = venvPython().path
        val steps = listOf(
            listOf(basePython(), "-m", "venv", venv.path),
            listOf(py, "-m", "pip", "install", "--upgrade", "pip"),
            listOf(py, "-m", "pip", "install", "-r", File(dir, "requirements.txt").path),
            listOf(py, "-u", File(dir, "voice_server.py").path, "--fix-cuda"),
        )
        synchronized(log) { log.clear() }
        status = status.copy(installing = true, phase = "Installing voice tools", error = null, log = emptyList())
        Thread({
            var ok = true
            for (cmd in steps) {
                line("$ " + cmd.joinToString(" "))
                try {
                    val p = env(ProcessBuilder(cmd).directory(dir).redirectErrorStream(true)).start()
                    p.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { handle(it) }
                    val code = p.waitFor()
                    if (code != 0) { ok = false; status = status.copy(error = "Installing stopped (exit code $code). See the log."); break }
                } catch (e: Exception) {
                    ok = false
                    status = status.copy(error = "Couldn't run ${cmd.first()}: ${e.message}. Is Python 3.10-3.13 installed? You can set its path in Training.")
                    break
                }
            }
            if (ok) File(dir, "installed").writeText("ok")
            status = status.copy(installing = false, phase = if (ok) "Voice tools are installed." else "")
            if (ok && enabled()) ensureServer()
        }, "voice-install").apply { isDaemon = true }.start()
        return true
    }

    private fun handle(l: String) {
        when {
            l.startsWith("PHASE ") -> { status = status.copy(phase = l.removePrefix("PHASE ").trim()); line(l) }
            l.startsWith("ERROR ") -> { status = status.copy(error = l.removePrefix("ERROR ").trim()); line(l) }
            l.startsWith("READY ") -> {
                val parts = l.removePrefix("READY ").trim().split(" ")
                port = parts.getOrNull(0)?.toIntOrNull() ?: 0
                status = status.copy(serverState = "ready", device = parts.getOrNull(1).orEmpty(), phase = "Her voice is ready.")
                line(l)
            }
            else -> line(l)
        }
    }

    // ------------------------------------------------------------------ server

    /** Starts the voice server if it isn't running (loading takes a while, the first time much longer). */
    @Synchronized
    fun ensureServer() {
        if (!toolsInstalled() || status.installing) return
        if (server?.isAlive == true) return
        extractScripts()
        port = 0
        status = status.copy(serverState = "starting", phase = "Loading her voice…", error = null)
        val cmd = listOf(venvPython().path, "-u", File(dir, "voice_server.py").path, "--port", "0")
        line("$ " + cmd.joinToString(" "))
        val p = try {
            env(ProcessBuilder(cmd).directory(dir).redirectErrorStream(true)).start()
        } catch (e: Exception) {
            status = status.copy(serverState = "error", error = "Couldn't start the voice server: ${e.message}")
            return
        }
        server = p
        Thread({
            p.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { handle(it) }
            val code = p.waitFor()
            if (server === p) {
                server = null
                port = 0
                status = status.copy(serverState = if (code == 0 || status.serverState == "off") "off" else "error",
                    error = if (code == 0) status.error else status.error ?: "The voice server stopped (exit code $code). See the log.")
            }
        }, "voice-server").apply { isDaemon = true }.start()
    }

    @Synchronized
    fun stopServer() {
        val p = server ?: return
        server = null
        port = 0
        status = status.copy(serverState = "off", phase = "")
        p.descendants().forEach { it.destroy() }
        p.destroy()
        if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly()
    }

    /**
     * Speaks [text] in her custom voice and returns a WAV file. [expression] is her face's
     * expression for this reply ("happy", "sad", ...), which sets how expressive she sounds.
     */
    fun speak(text: String, expression: String?, sampleFile: String = config.prefs.customVoice): ByteArray {
        if (!toolsInstalled()) throw VoiceUnavailable("Her custom voice isn't installed yet (Settings > Voice).")
        ensureServer()
        if (status.serverState != "ready" || port == 0) {
            throw VoiceUnavailable(if (status.serverState == "error") status.error ?: "Her voice couldn't load." else "Her voice is still loading.")
        }
        val voicePath = sampleFile.takeIf { it.isNotBlank() }?.let { safeSample(it) }?.takeIf { it.exists() }?.absolutePath.orEmpty()
        val base = config.prefs.voiceExpressiveness.coerceIn(0.0, 1.0)
        val exaggeration = (0.3 + base * 0.5 + (EXPRESSION_BOOST[expression] ?: 0.0) * (0.5 + base)).coerceIn(0.25, 1.2)
        val body = mapper.createObjectNode()
            .put("text", text).put("voice", voicePath).put("exaggeration", exaggeration)
            // Lower guidance for very expressive speech keeps the pace natural (the model's own advice).
            .put("cfg_weight", if (exaggeration > 0.7) 0.35 else 0.5).put("temperature", 0.8)
        val req = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/tts"))
            .header("Content-Type", "application/json").header("X-Voice-Token", token)
            .timeout(Duration.ofMinutes(5))
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build()
        val res = try {
            http.send(req, HttpResponse.BodyHandlers.ofByteArray())
        } catch (e: IOException) {
            throw VoiceUnavailable("The voice server didn't answer: ${e.message}")
        }
        if (res.statusCode() != 200) {
            val msg = runCatching { mapper.readTree(res.body()).path("error").asText() }.getOrNull().orEmpty()
            throw IOException("Her voice failed: ${msg.ifBlank { "error ${res.statusCode()}" }}")
        }
        return res.body()
    }

    class VoiceUnavailable(message: String) : IOException(message)

    // ------------------------------------------------------------------ samples

    private fun safeSample(file: String): File? {
        val f = File(samplesDir, File(file).name)
        return f.takeIf { it.name.endsWith(".wav") && it.canonicalPath.startsWith(samplesDir.canonicalPath) }
    }

    fun samples(): List<Sample> = samplesDir.listFiles { f -> f.name.endsWith(".wav") }.orEmpty().sortedBy { it.lastModified() }.map {
        Sample(it.name, it.name.removeSuffix(".wav").replace('-', ' ').replace('_', ' '), it.length(), wavSeconds(it))
    }

    /** Saves a sample recording. The browser converts any recording or file to a mono WAV first. */
    fun importSample(name: String, bytes: ByteArray): Sample {
        if (bytes.size < 44 || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" || String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") {
            throw IOException("That isn't a WAV recording.")
        }
        if (bytes.size > 20 * 1024 * 1024) throw IOException("That recording is too long. 10-30 seconds is plenty.")
        val base = name.substringBeforeLast('.').lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).ifBlank { "voice" }
        var f = File(samplesDir, "$base.wav")
        var n = 2
        while (f.exists()) f = File(samplesDir, "$base-${n++}.wav")
        f.writeBytes(bytes)
        Config.restrict(f)
        val s = samples().first { it.file == f.name }
        if (s.seconds < 3.0) { f.delete(); throw IOException("That recording is only ${"%.1f".format(s.seconds)} s. Record at least 5 seconds (10-20 is best).") }
        return s
    }

    fun deleteSample(file: String) {
        safeSample(file)?.delete()
    }

    fun sampleFile(file: String): File? = safeSample(file)?.takeIf { it.exists() }

    private fun wavSeconds(f: File): Double = try {
        javax.sound.sampled.AudioSystem.getAudioFileFormat(f).let { it.frameLength.toDouble() / it.format.frameRate }
    } catch (e: Exception) { 0.0 }
}
