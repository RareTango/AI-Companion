package com.raretango.aicompanion.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/** Reads replies aloud with the phone's text-to-speech engine (free: no tokens used). */
class Voice(context: Context, private val onSpeaking: (Boolean) -> Unit) {
    private var ready = false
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
        val clean = text.replace(Regex("[*_#`>]"), "").replace(Regex("https?://\\S+"), "a link")
        tts.setSpeechRate(rate)
        tts.setPitch(pitch)
        tts.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "reply-${System.nanoTime()}")
    }

    fun stop() {
        tts.stop()
        onSpeaking(false)
    }

    fun shutdown() = tts.shutdown()
}
