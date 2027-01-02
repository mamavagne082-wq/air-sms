package com.airhybrid.app.core

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Lightweight 100% online/system-powered Voice-to-Text dictation helper using Android's
 * built-in [SpeechRecognizer] (zero native libraries, zero offline model downloads).
 *
 * Streams live partial words (`EXTRA_PARTIAL_RESULTS = true`) straight into [targetEditText]
 * with Bangla (`bn-BD`) default and one-tap switching to English (`en-US`) or System Default.
 */
class VoiceDictationHelper(
    private val context: Context,
    private val targetEditText: EditText,
    private val statusBar: View,
    private val statusDot: View,
    private val statusText: TextView,
    private val langButton: TextView,
    private val stopButton: View,
    private val onNeedAudioPermission: () -> Unit
) {

    enum class LanguageMode(val tag: String, val label: String) {
        BANGLA("bn-BD", "বাংলা • bn-BD"),
        ENGLISH("en-US", "English • en-US"),
        SYSTEM("", "System")
    }

    private var speechRecognizer: SpeechRecognizer? = null
    private var pulseAnim: ObjectAnimator? = null
    private var isListening = false
    private var basePrefix = ""
    private var currentMode = LanguageMode.BANGLA

    init {
        langButton.text = currentMode.label
        langButton.setOnClickListener {
            cycleLanguage()
        }
        stopButton.setOnClickListener {
            stop()
        }
    }

    fun isCurrentlyListening(): Boolean = isListening

    fun cycleLanguage() {
        val all = LanguageMode.entries
        currentMode = all[(currentMode.ordinal + 1) % all.size]
        langButton.text = currentMode.label
        if (isListening) {
            // Restart recognition cleanly in the newly chosen language while keeping transcribed text
            stop(keepBase = false)
            startInternal()
        } else {
            Toast.makeText(context, "Dictation language: ${currentMode.label}", Toast.LENGTH_SHORT).show()
        }
    }

    fun toggle() {
        if (isListening) {
            stop()
        } else {
            start()
        }
    }

    fun start() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            onNeedAudioPermission()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            Toast.makeText(
                context,
                "Google / system speech recognition is unavailable on this device",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        startInternal()
    }

    private fun startInternal() {
        val rawBefore = targetEditText.text?.toString().orEmpty()
        basePrefix = when {
            rawBefore.isBlank() -> ""
            rawBefore.last().isWhitespace() -> rawBefore
            else -> "$rawBefore "
        }

        destroyRecognizerOnly()
        val recognizer = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        if (recognizer == null) {
            Toast.makeText(context, "Unable to initialize speech recognizer", Toast.LENGTH_SHORT).show()
            return
        }
        speechRecognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                isListening = true
                showListeningUi("Listening… (${currentMode.label})")
            }

            override fun onBeginningOfSpeech() {
                statusText.text = "Listening — speak now…"
            }

            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                statusText.text = "Finishing…"
            }

            override fun onError(error: Int) {
                val wasListening = isListening
                hideListeningUi()
                if (!wasListening || error == SpeechRecognizer.ERROR_CLIENT) return
                val msg = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected — tap mic to try again"
                    SpeechRecognizer.ERROR_AUDIO -> "Microphone busy — please try again"
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Online connection needed for voice-to-text"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        onNeedAudioPermission()
                        return
                    }
                    else -> "Voice recognition stopped ($error)"
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }

            override fun onResults(results: Bundle?) {
                val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (spoken.isNotEmpty()) {
                    applyTranscribedText(spoken)
                }
                hideListeningUi()
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (partial.isNotEmpty()) {
                    applyTranscribedText(partial)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val langTag = currentMode.tag.ifBlank { Locale.getDefault().toLanguageTag() }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            if (langTag.isNotBlank()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
            }
        }
        isListening = true
        showListeningUi("Starting mic… (${currentMode.label})")
        runCatching {
            recognizer.startListening(intent)
        }.onFailure {
            hideListeningUi()
            Toast.makeText(context, "Online voice typing unavailable on this device", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyTranscribedText(spoken: String) {
        val combined = "$basePrefix$spoken"
        targetEditText.setText(combined)
        targetEditText.setSelection(combined.length)
    }

    private fun showListeningUi(label: String) {
        statusBar.visibility = View.VISIBLE
        statusText.text = label
        langButton.text = currentMode.label
        pulseAnim?.cancel()
        pulseAnim = ObjectAnimator.ofFloat(statusDot, View.ALPHA, 1f, 0.25f).apply {
            duration = 550L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun hideListeningUi() {
        isListening = false
        pulseAnim?.cancel()
        pulseAnim = null
        statusDot.alpha = 1f
        statusBar.visibility = View.GONE
    }

    fun stop(keepBase: Boolean = true) {
        if (!isListening && statusBar.visibility == View.GONE) return
        isListening = false
        if (keepBase) {
            runCatching { speechRecognizer?.stopListening() }
        } else {
            runCatching { speechRecognizer?.cancel() }
        }
        hideListeningUi()
    }

    private fun destroyRecognizerOnly() {
        runCatching { speechRecognizer?.cancel() }
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
    }

    fun destroy() {
        hideListeningUi()
        destroyRecognizerOnly()
    }
}
