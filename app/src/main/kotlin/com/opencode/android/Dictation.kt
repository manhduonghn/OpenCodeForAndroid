package com.opencode.android

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale

/**
 * Join the text that was already in the composer with the recognizer's current transcript.
 * Partial results arrive repeatedly and each one replaces the previous tail, so only the final
 * string is appended to the base; a space is inserted when both sides have text.
 */
internal fun dictationText(base: String, transcript: String): String {
    val spoken = transcript.trim()
    if (spoken.isEmpty()) return base
    if (base.isEmpty()) return spoken
    return if (base.last().isWhitespace()) base + spoken else "$base $spoken"
}

/**
 * A single dictation pass over the system `SpeechRecognizer`.
 *
 * Every method must run on the main thread: that is where `SpeechRecognizer` is allowed to be
 * created and driven, and where its listener callbacks arrive. The session owns the recognizer
 * and destroys it exactly once, whether the pass ends with results, an error, or [cancel].
 *
 * The pass deliberately does not ask for offline recognition. Setting `EXTRA_PREFER_OFFLINE`
 * makes many devices pick an on-device engine whose language pack is not installed, and the
 * recognizer then fails before it even opens the microphone. Letting the platform choose its
 * normal engine (which may still be on-device) is the reliable default.
 */
internal class DictationSession(
    context: Context,
    private val onTranscript: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val onFinished: () -> Unit,
    private val onReady: () -> Unit = {},
    private val onLevel: (Float) -> Unit = {},
    private val onSpeechEnd: () -> Unit = {},
) : RecognitionListener {

    private val appContext = context.applicationContext
    private var recognizer: SpeechRecognizer? = null
    private var base = ""
    private var finished = false

    /** Starts listening after [baseText]. Must run on the main thread. */
    fun start(baseText: String): Boolean {
        base = baseText
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
            onError("Thiết bị không có dịch vụ nhận dạng giọng nói.")
            finish()
            return false
        }
        val created = try {
            SpeechRecognizer.createSpeechRecognizer(appContext)
        } catch (e: Exception) {
            onError("Không khởi động được nhận dạng giọng nói.")
            finish()
            return false
        }
        recognizer = created
        created.setRecognitionListener(this)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        }
        return try {
            created.startListening(intent)
            true
        } catch (e: Exception) {
            onError("Không bắt đầu được ghi âm.")
            finish()
            false
        }
    }

    /** Asks the recognizer to finalize; results arrive on the listener. */
    fun stop() {
        if (finished) return
        runCatching { recognizer?.stopListening() }
    }

    /** Drops this pass at once; no further callbacks reach the caller. */
    fun cancel() {
        if (finished) return
        finished = true
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        onFinished()
    }

    private fun finish() {
        if (finished) return
        finished = true
        runCatching { recognizer?.destroy() }
        recognizer = null
        onFinished()
    }

    private fun bestResult(bundle: Bundle?): String? =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull { it.isNotBlank() }

    override fun onPartialResults(partialResults: Bundle?) {
        if (finished) return
        bestResult(partialResults)?.let { onTranscript(dictationText(base, it)) }
    }

    override fun onResults(results: Bundle?) {
        if (finished) return
        bestResult(results)?.let { onTranscript(dictationText(base, it)) }
        finish()
    }

    override fun onError(error: Int) {
        if (finished) return
        when (error) {
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
            -> onError("Không nhận ra giọng nói. Hãy thử lại gần micro hơn.")
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                onError("Ứng dụng chưa được cấp quyền micro.")
            SpeechRecognizer.ERROR_AUDIO ->
                onError("Không thu được âm thanh từ micro.")
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_SERVER,
            -> onError("Nhận dạng giọng nói cần mạng và đang không kết nối được.")
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
            SpeechRecognizer.ERROR_CLIENT,
            -> onError("Bộ nhận dạng đang bận. Hãy thử lại sau vài giây.")
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS ->
                onError("Có quá nhiều yêu cầu nhận dạng. Hãy thử lại sau.")
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
            -> onError("Ngôn ngữ hiện tại chưa được hỗ trợ nhận dạng giọng nói.")
            else -> onError("Nhận dạng giọng nói gặp lỗi ($error).")
        }
        finish()
    }

    override fun onReadyForSpeech(params: Bundle?) {
        if (!finished) onReady()
    }

    override fun onBeginningOfSpeech() = Unit

    override fun onRmsChanged(rmsdB: Float) {
        if (!finished) onLevel(rmsdB)
    }

    override fun onBufferReceived(buffer: ByteArray?) = Unit

    override fun onEndOfSpeech() {
        if (!finished) onSpeechEnd()
    }

    override fun onEvent(eventType: Int, params: Bundle?) = Unit
}
