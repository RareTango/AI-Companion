package com.raretango.aicompanion.llm

/** Receives each piece of a reply as UTF-8 bytes; return false to stop. */
fun interface PieceSink {
    fun onPiece(bytes: ByteArray): Boolean
}

/** JNI bindings to llama.cpp (see app/src/main/cpp/companion_llm.cpp). */
object LlamaNative {
    @Volatile private var initialized = false

    @Synchronized
    fun init(nativeLibDir: String) {
        if (initialized) return
        System.loadLibrary("companion-llm")
        backendInit(nativeLibDir.toByteArray())
        initialized = true
    }

    @JvmStatic external fun backendInit(libDir: ByteArray)
    @JvmStatic external fun load(path: ByteArray, nCtx: Int, nThreads: Int): Long
    @JvmStatic external fun free(handle: Long)
    @JvmStatic external fun describe(handle: Long): ByteArray
    @JvmStatic external fun contextSize(handle: Long): Int
    @JvmStatic external fun abort(handle: Long)
    @JvmStatic external fun generate(
        handle: Long,
        roles: Array<ByteArray>,
        contents: Array<ByteArray>,
        maxTokens: Int,
        temperature: Float,
        sink: PieceSink?,
    ): ByteArray
}
