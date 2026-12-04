package com.raretango.aicompanion.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.Settings
import com.fasterxml.jackson.databind.ObjectMapper
import com.raretango.aicompanion.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/** The newest published build on GitHub Releases. */
data class ReleaseInfo(
    val tag: String,
    val versionName: String,
    val versionCode: Int,
    val pushedBy: String,
    val commit: String,
    val commitMessage: String,
    val publishedAt: String,
    val apkUrl: String?,
    val apkSize: Long,
    val pageUrl: String,
) {
    val isNewer: Boolean get() = versionCode > BuildConfig.VERSION_CODE
}

/**
 * Checks GitHub Releases for a newer APK, downloads it and hands it to Android's installer.
 * The CI workflow publishes one release per push to main, with a body like:
 *   Pushed by: @someone
 *   Commit: abc1234
 *   Message: ...
 */
class Updater(private val context: Context) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()
    private val mapper = ObjectMapper()

    fun latest(): ReleaseInfo {
        val req = Request.Builder()
            .url("https://api.github.com/repos/${BuildConfig.GITHUB_REPO}/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "AI-Companion-Updater")
            .build()
        http.newCall(req).execute().use { resp ->
            if (resp.code == 404) throw IllegalStateException("No release has been published yet.")
            if (!resp.isSuccessful) throw IllegalStateException("GitHub answered ${resp.code}.")
            val root = mapper.readTree(resp.body!!.string())
            val tag = root.path("tag_name").asText()
            val body = root.path("body").asText("")
            fun field(name: String) = Regex("(?im)^\\s*\\**$name\\**:\\s*(.+)$").find(body)?.groupValues?.get(1)?.trim().orEmpty()
            val apk = root.path("assets").firstOrNull { it.path("name").asText().endsWith(".apk") }
            val versionName = tag.removePrefix("v")
            return ReleaseInfo(
                tag = tag,
                versionName = versionName,
                versionCode = field("Build").toIntOrNull() ?: versionName.substringAfterLast('.').toIntOrNull() ?: 0,
                pushedBy = field("Pushed by").ifBlank { root.path("author").path("login").asText("unknown") },
                commit = field("Commit"),
                commitMessage = field("Message"),
                publishedAt = root.path("published_at").asText(""),
                apkUrl = apk?.path("browser_download_url")?.asText(),
                apkSize = apk?.path("size")?.asLong(0) ?: 0,
                pageUrl = root.path("html_url").asText(""),
            )
        }
    }

    /** Downloads the APK, reporting progress 0..1. */
    fun download(release: ReleaseInfo, onProgress: (Float) -> Unit): File {
        val url = release.apkUrl ?: throw IllegalStateException("This release has no APK attached.")
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "AI-Companion-${release.versionName}.apk")
        val req = Request.Builder().url(url).header("User-Agent", "AI-Companion-Updater").build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Download failed (${resp.code}).")
            val body = resp.body!!
            val total = body.contentLength().takeIf { it > 0 } ?: release.apkSize
            body.byteStream().use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        if (total > 0) onProgress(done.toFloat() / total)
                    }
                }
            }
        }
        return out
    }

    fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    /** Opens the "Install unknown apps" switch for this app. */
    fun openInstallPermission() {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** Streams the APK into a PackageInstaller session; Android then asks you to confirm. */
    fun install(apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            apk.inputStream().use { input ->
                session.openWrite("base.apk", 0, apk.length()).use { out ->
                    input.copyTo(out)
                    session.fsync(out)
                }
            }
            val intent = Intent(context, InstallResultReceiver::class.java)
            val pending = PendingIntent.getBroadcast(
                context, sessionId, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(pending.intentSender)
        }
    }
}

/** Receives the installer's answer; shows Android's confirmation screen when it asks for one. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    ?: intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let { context.startActivity(it) }
            }
            PackageInstaller.STATUS_SUCCESS -> Unit
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Install failed"
                android.widget.Toast.makeText(context, "Update not installed: $msg", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
}
