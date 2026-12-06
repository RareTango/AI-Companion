package com.raretango.aicompanion.desktop

import java.awt.Desktop
import java.io.File
import java.net.BindException
import java.net.URI
import java.util.Properties

private fun dataDir(): File {
    val os = System.getProperty("os.name").lowercase()
    val home = System.getProperty("user.home")
    return when {
        os.contains("win") -> File(System.getenv("APPDATA") ?: "$home/AppData/Roaming", "AI-Companion")
        os.contains("mac") -> File(home, "Library/Application Support/AI-Companion")
        else -> File(System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() } ?: "$home/.local/share", "ai-companion")
    }
}

private fun openBrowser(url: String) {
    try {
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            Desktop.getDesktop().browse(URI(url)); return
        }
    } catch (e: Exception) { /* fall through */ }
    val os = System.getProperty("os.name").lowercase()
    val cmd = when {
        os.contains("win") -> listOf("rundll32", "url.dll,FileProtocolHandler", url)
        os.contains("mac") -> listOf("open", url)
        else -> listOf("xdg-open", url)
    }
    runCatching { ProcessBuilder(cmd).start() }
}

fun main(args: Array<String>) {
    var port: Int? = null
    var data = dataDir()
    var browser = true
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--port" -> port = args.getOrNull(++i)?.toIntOrNull()
            "--data" -> data = File(args.getOrNull(++i) ?: data.path).absoluteFile
            "--no-browser" -> browser = false
            "--help", "-h" -> {
                println("AI Companion PC client\n  --port N       web port (default 8765)\n  --data DIR     where her data lives (default $data)\n  --no-browser   don't open the browser")
                return
            }
        }
        i++
    }
    data.mkdirs()
    val version = Properties().apply { Companion::class.java.getResourceAsStream("/version.properties")?.use { load(it) } }
        .getProperty("version", "dev").let { if (it.contains("$")) "dev" else it }
    val companion = Companion(data, version)
    val p = port ?: companion.config.prefs.port
    val server = Server(companion, p)
    val url = "http://localhost:$p/"
    try {
        server.start()
    } catch (e: BindException) {
        println("Port $p is busy; AI Companion is probably already running. Opening it.")
        if (browser) openBrowser(url)
        return
    }
    println("AI Companion is running at $url")
    println("Her data lives in ${data.absolutePath}")
    println("Phone link: pairing code ${companion.config.prefs.pairingCode} (Settings > PC link in the phone app)")
    println("Close this window (or press Ctrl+C) to stop.")
    Runtime.getRuntime().addShutdownHook(Thread { server.stop(); companion.voice.stopServer(); companion.store.close() })
    if (browser) openBrowser(url)
    Thread.currentThread().join()
}
