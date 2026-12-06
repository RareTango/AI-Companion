package com.raretango.aicompanion.desktop

import java.awt.Desktop
import java.awt.GraphicsEnvironment
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.Toolkit
import java.awt.TrayIcon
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

/**
 * An icon in the taskbar's notification area: started from the .exe there's no window, so this
 * is how you open her again or quit. Returns false where there's no tray (e.g. a server).
 */
private fun addTrayIcon(name: () -> String, url: String, quit: () -> Unit): Boolean {
    if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) return false
    return try {
        val image = Toolkit.getDefaultToolkit().getImage(Companion::class.java.getResource("/web/icon.png"))
        val menu = PopupMenu()
        val open = MenuItem("Open ${name()}").apply { addActionListener { openBrowser(url) } }
        menu.add(open)
        menu.addSeparator()
        menu.add(MenuItem("Quit").apply { addActionListener { quit() } })
        val icon = TrayIcon(image, "${name()} (AI Companion)", menu).apply {
            isImageAutoSize = true
            addActionListener { openBrowser(url) } // double-click
        }
        icon.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mousePressed(e: java.awt.event.MouseEvent) { open.label = "Open ${name()}"; icon.toolTip = "${name()} (AI Companion)" }
        })
        SystemTray.getSystemTray().add(icon)
        true
    } catch (e: Exception) { false }
}

fun main(args: Array<String>) {
    var port: Int? = null
    var data = dataDir()
    var browser = true
    var tray = true
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--port" -> port = args.getOrNull(++i)?.toIntOrNull()
            "--data" -> data = File(args.getOrNull(++i) ?: data.path).absoluteFile
            "--no-browser" -> browser = false
            "--no-tray" -> tray = false
            "--help", "-h" -> {
                println("AI Companion PC client\n  --port N       web port (default 8765)\n  --data DIR     where her data lives (default $data)\n  --no-browser   don't open the browser\n  --no-tray      no icon in the notification area")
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
    Runtime.getRuntime().addShutdownHook(Thread { server.stop(); companion.voice.stopServer(); companion.store.close() })
    val hasTray = tray && addTrayIcon({ companion.config.settings.companionName }, url) { System.exit(0) }
    println(if (hasTray) "Quit from the icon in the taskbar's notification area." else "Close this window (or press Ctrl+C) to stop.")
    if (browser) openBrowser(url)
    Thread.currentThread().join()
}
