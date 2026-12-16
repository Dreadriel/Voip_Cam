package com.dreadriel.voicecam

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * Wraps Android's SpeechRecognizer.
 *
 * In passive mode it restarts itself after every result, error or silence, so the
 * app is always listening while it is on screen. The caller decides what to do
 * with each utterance (wake word handling lives in MainActivity).
 */
class VoiceListener(
    private val ctx: Context,
    private val onPartial: (String) -> Unit,
    private val onUtterance: (String) -> Unit,
    private val onListening: (Boolean) -> Unit,
    private val onFatal: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var recognizer: SpeechRecognizer? = null
    private var useOnDevice = Build.VERSION.SDK_INT >= 33 &&
        runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) }.getOrDefault(false)

    /** Words the recognizer should expect, e.g. the wake word (Android 13+). */
    var biasWords: List<String> = emptyList()

    var passive = false
        private set
    private var paused = false
    private var active = false
    private var mutedBeep = false

    fun setPassive(on: Boolean) {
        passive = on
        if (on) { if (!paused) listenSoon(0) } else stop()
    }

    /** One-shot listen (mic button). Works in either mode. */
    fun listenOnce() {
        cancelCurrent()
        listenSoon(0)
    }

    /** Stop listening while the app is speaking, so it doesn't hear itself. */
    fun pause() {
        paused = true
        main.removeCallbacksAndMessages(null)
        cancelCurrent()
    }

    fun resume() {
        paused = false
        if (passive) listenSoon(300)
    }

    fun stop() {
        main.removeCallbacksAndMessages(null)
        cancelCurrent()
    }

    fun destroy() {
        stop()
        recognizer?.destroy()
        recognizer = null
    }

    private fun cancelCurrent() {
        if (active) runCatching { recognizer?.cancel() }
        active = false
        unmuteBeep()
        onListening(false)
    }

    private fun listenSoon(delayMs: Long) {
        main.removeCallbacksAndMessages(null)
        main.postDelayed({ begin() }, delayMs)
    }

    private fun ensureRecognizer(): SpeechRecognizer? {
        recognizer?.let { return it }
        if (!SpeechRecognizer.isRecognitionAvailable(ctx) && !useOnDevice) {
            onFatal("No speech recognizer found. Install or enable the Google app.")
            return null
        }
        val r = if (useOnDevice && Build.VERSION.SDK_INT >= 31) SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
        else SpeechRecognizer.createSpeechRecognizer(ctx)
        r.setRecognitionListener(listener)
        recognizer = r
        return r
    }

    private fun begin() {
        if (paused) return
        val r = ensureRecognizer() ?: return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
            if (Build.VERSION.SDK_INT >= 33 && biasWords.isNotEmpty())
                putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(biasWords))
        }
        // The recognizer chimes every time it starts; in passive mode that would beep
        // constantly, so silence the music stream briefly while it spins up.
        if (passive && !mutedBeep) {
            runCatching { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0) }
            mutedBeep = true
            main.postDelayed({ unmuteBeep() }, 1200)
        }
        active = true
        try {
            r.startListening(intent)
        } catch (e: Exception) {
            Log.e(TAG, "startListening failed", e)
            active = false
            if (passive) listenSoon(1000)
        }
    }

    private fun unmuteBeep() {
        if (mutedBeep) {
            runCatching { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0) }
            mutedBeep = false
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { onListening(true) }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                ?.takeIf { it.isNotBlank() }?.let(onPartial)
        }

        override fun onResults(results: Bundle?) {
            active = false
            onListening(false)
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!text.isNullOrBlank()) onUtterance(text)
            if (passive && !paused) listenSoon(150)
        }

        override fun onError(error: Int) {
            active = false
            onListening(false)
            when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> { onFatal("Microphone permission is needed."); return }
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
                SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> if (useOnDevice) {
                    // On-device model missing: fall back to the normal recognizer.
                    useOnDevice = false
                    recognizer?.destroy(); recognizer = null
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> runCatching { recognizer?.cancel() }
                SpeechRecognizer.ERROR_CLIENT -> { recognizer?.destroy(); recognizer = null }
            }
            if (passive && !paused) listenSoon(if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 700 else 200)
        }
    }

    companion object { private const val TAG = "VoiceListener" }
}
