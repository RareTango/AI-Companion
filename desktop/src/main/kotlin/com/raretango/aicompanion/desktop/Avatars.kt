package com.raretango.aicompanion.desktop

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class Avatar(val type: String, val name: String, val path: String)

/** Live2D (.zip of the model folder) and VRM (.vrm) models, stored like on the phone. */
class Avatars(home: File) {
    val root: File = File(home, "models").apply { mkdirs() }

    private fun safe(name: String) = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(60).ifBlank { "model" }

    fun import(fileName: String, input: InputStream): Avatar {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".vrm") -> {
                val dir = File(root, "vrm").apply { mkdirs() }
                val target = File(dir, safe(fileName))
                target.outputStream().use { input.copyTo(it) }
                Avatar("vrm", fileName.removeSuffix(".vrm"), "vrm/${target.name}")
            }
            lower.endsWith(".zip") -> importZip(fileName, input)
            lower == "live2dcubismcore.min.js" -> {
                File(root, "live2dcubismcore.min.js").outputStream().use { input.copyTo(it) }
                Avatar("core", "Cubism Core", "live2dcubismcore.min.js")
            }
            else -> throw IllegalArgumentException("Pick a Live2D model .zip or a .vrm file.")
        }
    }

    private fun importZip(fileName: String, input: InputStream): Avatar {
        val folder = safe(fileName.removeSuffix(".zip").removeSuffix(".ZIP"))
        val dir = File(File(root, "live2d"), folder)
        dir.deleteRecursively()
        dir.mkdirs()
        val canonicalRoot = dir.canonicalPath + File.separator
        ZipInputStream(input).use { zip ->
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
        val model = dir.walkTopDown().firstOrNull { it.name.endsWith(".model3.json") }
        if (model == null) {
            dir.deleteRecursively()
            throw IllegalArgumentException("No .model3.json found in the zip. Live2D Cubism 3 or newer models are supported.")
        }
        return Avatar("live2d", folder, "live2d/" + model.relativeTo(File(root, "live2d")).invariantSeparatorsPath)
    }

    fun installed(): List<Avatar> {
        val list = ArrayList<Avatar>()
        File(root, "live2d").listFiles()?.sorted()?.forEach { dir ->
            dir.walkTopDown().firstOrNull { it.name.endsWith(".model3.json") }?.let {
                list.add(Avatar("live2d", dir.name, "live2d/" + it.relativeTo(File(root, "live2d")).invariantSeparatorsPath))
            }
        }
        File(root, "vrm").listFiles()?.sorted()?.forEach { f ->
            if (f.name.endsWith(".vrm")) list.add(Avatar("vrm", f.name.removeSuffix(".vrm"), "vrm/${f.name}"))
        }
        return list
    }

    fun delete(path: String) {
        val a = installed().firstOrNull { it.path == path } ?: return
        when (a.type) {
            "vrm" -> File(root, a.path).delete()
            "live2d" -> File(File(root, "live2d"), a.path.substringAfter("live2d/").substringBefore('/')).deleteRecursively()
        }
    }

    /** Sends an avatar to the phone: the .vrm itself, or the Live2D folder zipped up. */
    fun send(path: String, out: OutputStream) {
        val a = installed().firstOrNull { it.path == path } ?: throw NoSuchElementException(path)
        if (a.type == "vrm") {
            File(root, a.path).inputStream().use { it.copyTo(out) }
            return
        }
        val dir = File(File(root, "live2d"), a.path.substringAfter("live2d/").substringBefore('/'))
        ZipOutputStream(out).use { zip ->
            dir.walkTopDown().filter { it.isFile }.forEach { f ->
                zip.putNextEntry(ZipEntry(f.relativeTo(dir).invariantSeparatorsPath))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }
}
