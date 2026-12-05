package com.raretango.aicompanion.avatar

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.util.zip.ZipInputStream

/** An avatar model the user imported. [path] is relative to the models folder. */
data class InstalledAvatar(val type: String, val name: String, val path: String)

/**
 * Stores imported models under files/models so the WebView can load them from
 * https://appassets.androidplatform.net/models/...
 *
 *  - Live2D: a .zip of the model folder (must contain a *.model3.json).
 *  - VRM: a single .vrm file.
 *  - Optional: live2dcubismcore.min.js, if you'd rather not load Live2D's runtime from their site.
 */
class AvatarLibrary(private val context: Context) {
    val root: File get() = File(context.filesDir, "models").apply { mkdirs() }

    private fun displayName(uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { return it }
        }
        return uri.lastPathSegment ?: "model"
    }

    private fun safe(name: String) = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(60).ifBlank { "model" }

    fun import(uri: Uri): InstalledAvatar {
        val name = displayName(uri)
        val lower = name.lowercase()
        return when {
            lower.endsWith(".vrm") -> {
                val dir = File(root, "vrm").apply { mkdirs() }
                val target = File(dir, safe(name))
                context.contentResolver.openInputStream(uri)!!.use { input -> target.outputStream().use { input.copyTo(it) } }
                InstalledAvatar("vrm", name.removeSuffix(".vrm"), "vrm/${target.name}")
            }
            lower.endsWith(".zip") -> importLive2DZip(uri, name)
            lower == "live2dcubismcore.min.js" -> {
                context.contentResolver.openInputStream(uri)!!.use { input -> File(root, "live2dcubismcore.min.js").outputStream().use { input.copyTo(it) } }
                InstalledAvatar("core", "Cubism Core", "live2dcubismcore.min.js")
            }
            else -> throw IllegalArgumentException("Pick a Live2D model .zip or a .vrm file.")
        }
    }

    private fun importLive2DZip(uri: Uri, name: String): InstalledAvatar {
        val folder = safe(name.removeSuffix(".zip").removeSuffix(".ZIP"))
        val dir = File(File(root, "live2d"), folder)
        dir.deleteRecursively()
        dir.mkdirs()
        val canonicalRoot = dir.canonicalPath + File.separator
        context.contentResolver.openInputStream(uri)!!.use { raw ->
            ZipInputStream(raw).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val out = File(dir, entry.name)
                    // Refuse entries that would escape the folder ("zip slip").
                    if (!out.canonicalPath.startsWith(canonicalRoot)) throw SecurityException("Bad zip entry: ${entry.name}")
                    if (entry.isDirectory) out.mkdirs() else {
                        out.parentFile?.mkdirs()
                        out.outputStream().use { zip.copyTo(it) }
                    }
                    entry = zip.nextEntry
                }
            }
        }
        val modelFile = dir.walkTopDown().firstOrNull { it.name.endsWith(".model3.json") }
        if (modelFile == null) {
            dir.deleteRecursively()
            throw IllegalArgumentException("No .model3.json found in the zip. Live2D Cubism 3 or newer models are supported.")
        }
        return InstalledAvatar("live2d", folder, "live2d/" + modelFile.relativeTo(File(root, "live2d")).invariantSeparatorsPath)
    }

    fun installed(): List<InstalledAvatar> {
        val list = ArrayList<InstalledAvatar>()
        File(root, "live2d").listFiles()?.sorted()?.forEach { dir ->
            dir.walkTopDown().firstOrNull { it.name.endsWith(".model3.json") }?.let {
                list.add(InstalledAvatar("live2d", dir.name, "live2d/" + it.relativeTo(File(root, "live2d")).invariantSeparatorsPath))
            }
        }
        File(root, "vrm").listFiles()?.sorted()?.forEach { f ->
            if (f.name.endsWith(".vrm")) list.add(InstalledAvatar("vrm", f.name.removeSuffix(".vrm"), "vrm/${f.name}"))
        }
        return list
    }

    fun delete(a: InstalledAvatar) {
        when (a.type) {
            "vrm" -> File(root, a.path).delete()
            "live2d" -> File(File(root, "live2d"), a.path.substringAfter("live2d/").substringBefore('/')).deleteRecursively()
        }
    }

    fun hasCubismCore(): Boolean = File(root, "live2dcubismcore.min.js").exists()
}
