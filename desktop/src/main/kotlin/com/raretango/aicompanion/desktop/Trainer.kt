package com.raretango.aicompanion.desktop

import com.fasterxml.jackson.databind.ObjectMapper
import com.raretango.aicompanion.core.CompanionStore
import com.raretango.aicompanion.core.Personalities
import com.raretango.aicompanion.core.Keys
import com.raretango.aicompanion.core.TrainingData
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Fine-tunes a model on everything she is: your chats, her memories of you, her own thoughts
 * and her personality. The heavy lifting is trainer/train.py (Unsloth or Hugging Face PEFT);
 * this class prepares the data, runs it, follows its progress and picks up the result: a
 * .gguf file that the PC (through Ollama) and the phone can both run offline.
 */
class Trainer(private val home: File, private val config: Config, private val store: CompanionStore) {
    data class Status(
        val running: Boolean = false,
        val task: String = "",
        val phase: String = "",
        val progress: Double? = null,
        val log: List<String> = emptyList(),
        val error: String? = null,
        val done: String? = null,
    )

    private val mapper = ObjectMapper()
    val dir: File get() = File(home, "training").apply { mkdirs() }
    private val venv: File get() = File(dir, "venv")

    @Volatile var status = Status(); private set
    @Volatile private var process: Process? = null
    private val log = ArrayDeque<String>()

    companion object {
        val BASE_MODELS = listOf(
            "unsloth/Qwen3-1.7B" to "Qwen3 1.7B: small, runs fast on the phone",
            "unsloth/Llama-3.2-3B-Instruct" to "Llama 3.2 3B: balanced, good on the phone",
            "unsloth/Qwen3-4B-Instruct-2507" to "Qwen3 4B: best for phone + PC",
            "unsloth/gemma-3-4b-it" to "Gemma 3 4B: warm writing style",
            "unsloth/Qwen3-8B" to "Qwen3 8B: PC only, smarter",
            "unsloth/Mistral-Nemo-Instruct-2407" to "Mistral Nemo 12B: PC only, needs a big GPU",
        )
        private val IS_WINDOWS = System.getProperty("os.name").lowercase().contains("win")
    }

    private fun venvPython(): File = if (IS_WINDOWS) File(venv, "Scripts/python.exe") else File(venv, "bin/python")

    /** The Python that runs training: yours if set, else the client's own environment. */
    fun python(): String {
        config.prefs.pythonPath.takeIf { it.isNotBlank() }?.let { return it }
        if (venvPython().exists()) return venvPython().path
        return systemPython()
    }

    private fun systemPython(): String = if (IS_WINDOWS) "python" else "python3"

    fun toolsInstalled(): Boolean = config.prefs.pythonPath.isNotBlank() || venvPython().exists()

    /** Writes the dataset and returns its file and stats. */
    fun exportDataset(): Pair<File, TrainingData.Stats> {
        val p = Personalities.fromJson(store.getValue(Keys.PERSONALITY))
        val (jsonl, stats) = TrainingData.build(store, config.settings, p)
        val f = File(dir, "dataset.jsonl")
        f.writeText(jsonl)
        Config.restrict(f)
        return f to stats
    }

    /** Copies the bundled scripts out of the jar, so Python can run them. */
    private fun extractScripts(): File {
        val out = File(dir, "scripts").apply { mkdirs() }
        for (name in listOf("train.py", "requirements.txt", "README.md")) {
            javaClass.getResourceAsStream("/trainer/$name")?.use { input -> File(out, name).outputStream().use { input.copyTo(it) } }
        }
        return out
    }

    private fun line(s: String) {
        synchronized(log) {
            log.addLast(s)
            while (log.size > 400) log.removeFirst()
            status = status.copy(log = log.toList())
        }
    }

    /** Sets up a private Python environment with the training packages (one time, needs internet). */
    @Synchronized
    fun installTools(): Boolean {
        if (status.running) return false
        val scripts = extractScripts()
        val pip = listOf(venvPython().path, "-m", "pip", "install")
        val nvidia = hasNvidiaGpu()
        val steps = buildList {
            add(listOf(systemPython(), "-m", "venv", venv.path))
            add(pip + listOf("--upgrade", "pip"))
            // The default PyTorch wheels on Windows are CPU-only: get the CUDA build when there's an NVIDIA card.
            if (nvidia) add(pip + listOf("torch", "--index-url", "https://download.pytorch.org/whl/cu128"))
            add(pip + listOf("-r", File(scripts, "requirements.txt").path))
            if (nvidia) add(pip + listOf("unsloth"))
        }
        start("Installing training tools", steps) { ok ->
            if (ok) "Training tools are installed." else null
        }
        return true
    }

    private fun hasNvidiaGpu(): Boolean = try {
        val p = ProcessBuilder("nvidia-smi", "-L").redirectErrorStream(true).start()
        p.inputStream.readBytes()
        p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0
    } catch (e: Exception) { false }

    /** Starts a fine-tuning run. */
    @Synchronized
    fun train(): Boolean {
        if (status.running) return false
        val (data, stats) = exportDataset()
        if (stats.total < 10) {
            status = Status(error = "Not enough to learn from yet (${stats.total} examples). Chat with her a bit more first.")
            return false
        }
        val scripts = extractScripts()
        val name = config.settings.companionName.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifBlank { "companion" } + "-tuned"
        val out = File(dir, "out")
        val cmd = listOf(
            python(), "-u", File(scripts, "train.py").path,
            "--data", data.path,
            "--base", config.prefs.trainBaseModel,
            "--epochs", config.prefs.trainEpochs.toString(),
            "--quant", config.prefs.trainQuant,
            "--out", out.path,
            "--name", name,
            "--ollama",
        )
        line("Dataset: " + stats.describe())
        start("Fine-tuning ${config.prefs.trainBaseModel}", listOf(cmd)) { ok ->
            if (!ok) return@start null
            val result = File(out, "result.json").takeIf { it.exists() }?.let { mapper.readTree(it) }
            val gguf = result?.path("gguf")?.asText("").orEmpty()
            if (gguf.isBlank() || !File(gguf).exists()) {
                status = status.copy(error = "Training finished but no .gguf file was produced. See the log.")
                return@start null
            }
            val ollama = result?.path("ollama")?.asText("").orEmpty()
            config.update(p = config.prefs.copy(tunedModelPath = gguf, tunedOllamaName = ollama))
            "Done! Her trained brain is ready" + (if (ollama.isNotBlank()) " (in Ollama as \"$ollama\")" else "") + "."
        }
        return true
    }

    private fun start(task: String, steps: List<List<String>>, onFinish: (Boolean) -> String?) {
        synchronized(log) { log.clear() }
        status = Status(running = true, task = task, phase = "Starting…")
        Thread({
            var ok = true
            for (cmd in steps) {
                line("$ " + cmd.joinToString(" "))
                try {
                    val pb = ProcessBuilder(cmd).directory(dir).redirectErrorStream(true)
                    pb.environment()["PYTHONIOENCODING"] = "utf-8"
                    pb.environment()["TQDM_DISABLE"] = "1"
                    pb.environment()["HF_HUB_DISABLE_PROGRESS_BARS"] = "1"
                    pb.environment()["PIP_PROGRESS_BAR"] = "off"
                    val p = pb.start()
                    process = p
                    p.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { l -> handle(l) }
                    val code = p.waitFor()
                    if (code != 0) {
                        ok = false
                        status = status.copy(error = status.error ?: "Stopped with exit code $code. See the log.")
                        break
                    }
                } catch (e: Exception) {
                    ok = false
                    status = status.copy(error = "Couldn't run ${cmd.first()}: ${e.message}. Is Python 3.10+ installed? You can set its path in Training settings.")
                    break
                }
            }
            process = null
            val done = try { onFinish(ok) } catch (e: Exception) { status = status.copy(error = e.message); null }
            status = status.copy(running = false, phase = if (ok && done != null) "Finished" else "Stopped", done = done, progress = if (ok) 1.0 else status.progress)
        }, "trainer").apply { isDaemon = true }.start()
    }

    /** Lines like "PROGRESS 0.42" and "PHASE Training" come from train.py. */
    private fun handle(l: String) {
        when {
            l.startsWith("PROGRESS ") -> l.removePrefix("PROGRESS ").trim().toDoubleOrNull()?.let { status = status.copy(progress = it) }
            l.startsWith("PHASE ") -> { status = status.copy(phase = l.removePrefix("PHASE ").trim()); line(l) }
            l.startsWith("ERROR ") -> { status = status.copy(error = l.removePrefix("ERROR ").trim()); line(l) }
            else -> line(l)
        }
    }

    fun stop() {
        process?.let { p ->
            p.descendants().forEach { it.destroy() }
            p.destroy()
            if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly()
        }
        status = status.copy(error = "Stopped.")
    }
}
