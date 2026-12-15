package com.easyreader.app.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

class Speaker(context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var ready = false
    private var failed = false
    private var pending: Triple<Int, String, Locale>? = null

    var onParagraphFinished: ((Int) -> Unit)? = null
    var onError: (() -> Unit)? = null

    private val tts = TextToSpeech(context.applicationContext) { status ->
        if (status == TextToSpeech.SUCCESS) {
            ready = true
            pending?.let { (idx, text, loc) ->
                pending = null
                speakInternal(idx, text, loc)
            }
        } else {
            failed = true
            pending = null
            mainHandler.post { onError?.invoke() }
        }
    }.apply {
        setOnUtteranceProgressListener(
            object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) {
                    val idx = utteranceId?.toIntOrNull() ?: return
                    mainHandler.post { onParagraphFinished?.invoke(idx) }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post { onError?.invoke() }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    mainHandler.post { onError?.invoke() }
                }
            },
        )
    }

    fun speak(index: Int, text: String, locale: Locale) {
        if (failed) {
            onError?.invoke()
            return
        }
        if (!ready) {
            pending = Triple(index, text, locale)
            return
        }
        speakInternal(index, text, locale)
    }

    private fun speakInternal(index: Int, text: String, locale: Locale) {
        val langResult = tts.setLanguage(locale)
        if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
            tts.language = Locale.getDefault()
        }
        val maxLen = TextToSpeech.getMaxSpeechInputLength().coerceAtLeast(1000)
        val trimmed = text.take(maxLen)
        val res = tts.speak(trimmed, TextToSpeech.QUEUE_FLUSH, null, index.toString())
        if (res != TextToSpeech.SUCCESS) {
            mainHandler.post { onError?.invoke() }
        }
    }

    fun stop() {
        pending = null
        runCatching { tts.stop() }
    }

    fun shutdown() {
        pending = null
        runCatching {
            tts.stop()
            tts.shutdown()
        }
    }
}
