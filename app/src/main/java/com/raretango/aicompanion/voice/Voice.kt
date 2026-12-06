package com.raretango.aicompanion.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.Locale

/**
 * Reads replies aloud: with the phone's text-to-speech engine (free, offline), or by playing
 * her custom voice that the PC made (see [playWav]).
 */
class Voice(context: Context, private val onSpeaking: (Boolean) -> Unit) {
    private val cacheDir: File = context.applicationContext.cacheDir
    private var ready = false
    private var player: MediaPlayer? = null
    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        ready = status == TextToSpeech.SUCCESS
        if (ready) tts.language = Locale.getDefault()
    }

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = onSpeaking(true)
            override fun onDone(utteranceId: String?) = onSpeaking(false)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = onSpeaking(false)
            override fun onStop(utteranceId: String?, interrupted: Boolean) = onSpeaking(false)
        })
    }

    fun speak(text: String, rate: Float, pitch: Float) {
        if (!ready) return
        stopPlayer()
        tts.setSpeechRate(rate)
        tts.setPitch(pitch)
        tts.speak(clean(text), TextToSpeech.QUEUE_FLUSH, null, "reply-${System.nanoTime()}")
    }

    /** Plays a WAV made by the PC in her custom voice. Returns false if it couldn't be played. */
    fun playWav(wav: ByteArray): Boolean {
        stop()
        val file = File(cacheDir, "voice-reply.wav")
        return try {
            file.writeBytes(wav)
            val p = MediaPlayer()
            p.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
            )
            p.setDataSource(file.path)
            p.setOnCompletionListener { if (player === it) stopPlayer() }
            p.setOnErrorListener { mp, _, _ -> if (player === mp) stopPlayer(); true }
            p.prepare()
            player = p
            p.start()
            onSpeaking(true)
            true
        } catch (e: Exception) {
            stopPlayer()
            false
        }
    }

    private fun stopPlayer() {
        val p = player ?: return
        player = null
        runCatching { p.stop() }
        p.release()
        onSpeaking(false)
    }

    fun stop() {
        tts.stop()
        stopPlayer()
        onSpeaking(false)
    }

    fun shutdown() {
        stopPlayer()
        tts.shutdown()
    }

    companion object {
        /** What should be said: no markdown symbols, no long links. */
        fun clean(text: String): String = text.replace(Regex("[*_#`>]"), "").replace(Regex("https?://\\S+"), "a link")
    }
}
