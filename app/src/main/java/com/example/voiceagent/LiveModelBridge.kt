package com.example.voiceagent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID
import kotlin.math.sqrt

/**
 * Streams live text deltas from a Gemini `streamGenerateContent?alt=sse` endpoint (or your own backend proxy).
 * Keep API keys out of source control — load them from `BuildConfig` / `local.properties` or use a backend proxy.
 */
class GeminiSseModelGateway(
    private val model: String = "gemini-2.5-flash",
    private val apiKeyProvider: () -> String,
    private val baseUrl: String = "https://generativelanguage.googleapis.com/v1beta/models"
) : StreamingModelGateway {

    override fun streamResponse(prompt: String): Flow<String> = flow {
        val endpoint = "$baseUrl/$model:streamGenerateContent?alt=sse"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 60_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("x-goog-api-key", apiKeyProvider())
        }

        try {
            val payload = JSONObject().put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", prompt))
                    )
                )
            )

            conn.outputStream.use { os ->
                os.write(payload.toString().toByteArray(Charsets.UTF_8))
            }

            if (conn.responseCode !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.readText() ?: "HTTP ${conn.responseCode}"
                throw IllegalStateException(err)
            }

            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                while (currentCoroutineContext().isActive) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val jsonStr = line.removePrefix("data:").trim()
                    if (jsonStr.isEmpty() || jsonStr == "[DONE]") continue

                    val root = JSONObject(jsonStr)
                    val candidates = root.optJSONArray("candidates") ?: continue
                    val first = candidates.optJSONObject(0) ?: continue
                    val parts = first.optJSONObject("content")?.optJSONArray("parts") ?: continue
                    for (i in 0 until parts.length()) {
                        val delta = parts.optJSONObject(i)?.optString("text").orEmpty()
                        if (delta.isNotEmpty()) emit(delta)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }.flowOn(Dispatchers.IO)
}

/**
 * Clause-chunked streaming TTS: speaks immediately on the first punctuation boundary (`.` `!` `?` `\n` or `,`)
 * while the LLM is still streaming later tokens, eliminating end-of-turn synthesis pauses.
 */
class ClauseStreamingTts(
    context: Context,
    private val onFinishedAll: () -> Unit
) : VoiceSpeechSink {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val buffer = StringBuilder()
    private var ready = false
    private var lastQueuedId: String? = null
    private var streamEnded = false

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        if (status == TextToSpeech.SUCCESS) {
            tts.language = Locale.getDefault()
            ready = true
        }
    }.apply {
        setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onError(utteranceId: String?) {
                if (streamEnded && utteranceId == lastQueuedId) {
                    mainHandler.post { onFinishedAll() }
                }
            }

            override fun onDone(utteranceId: String?) {
                if (streamEnded && utteranceId == lastQueuedId) {
                    mainHandler.post { onFinishedAll() }
                }
            }
        })
    }

    @Synchronized
    override fun onToken(token: String) {
        streamEnded = false
        buffer.append(token)
        val text = buffer.toString()
        val splitIdx = findClauseBoundary(text)
        if (splitIdx >= 0) {
            val clause = text.substring(0, splitIdx + 1).trim()
            buffer.delete(0, splitIdx + 1)
            if (clause.isNotEmpty()) speakClause(clause)
        }
    }

    @Synchronized
    override fun finishStream() {
        streamEnded = true
        val remaining = buffer.toString().trim()
        buffer.clear()
        if (remaining.isNotEmpty()) {
            speakClause(remaining)
        } else if (lastQueuedId == null) {
            mainHandler.post { onFinishedAll() }
        }
    }

    @Synchronized
    override fun stopNow() {
        buffer.clear()
        streamEnded = false
        lastQueuedId = null
        if (ready) tts.stop()
    }

    fun shutdown() {
        stopNow()
        tts.shutdown()
    }

    private fun speakClause(clause: String) {
        if (!ready) return
        val id = UUID.randomUUID().toString()
        lastQueuedId = id
        tts.speak(clause, TextToSpeech.QUEUE_ADD, null, id)
    }

    private fun findClauseBoundary(text: String): Int {
        for (i in text.indices) {
            val ch = text[i]
            if (ch == '.' || ch == '!' || ch == '?' || ch == '\n') return i
            if (ch == ',' && i >= 24) return i
        }
        return if (text.length >= 90) text.lastIndexOf(' ') else -1
    }
}

/**
 * Streaming Android [SpeechRecognizer] bridge feeding live RMS + partial transcripts into [ReactiveAgentController].
 */
class AndroidSpeechRecognizerBridge(
    private val context: Context,
    private val controller: ReactiveAgentController,
    private val onListeningEnded: (hadResult: Boolean) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var active = false

    fun startListening() {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                controller.setDictating(false)
                onListeningEnded(false)
                return@post
            }
            stopInternal()
            val sr = SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
            recognizer = sr
            active = true
            controller.setDictating(true)

            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onRmsChanged(rmsdB: Float) {
                    val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f) * 0.25f
                    controller.emit(
                        AgentEvent.VoiceFrame(
                            isSpeaking = norm > 0.03f,
                            rms = norm
                        )
                    )
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                    if (text.isNotBlank()) {
                        controller.emit(AgentEvent.UserUtterance(transcript = text, isFinal = false))
                    }
                }

                override fun onResults(results: Bundle?) {
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                    active = false
                    controller.setDictating(false)
                    if (text.isNotBlank()) {
                        controller.submitVoiceOrText(text)
                        onListeningEnded(true)
                    } else {
                        onListeningEnded(false)
                    }
                }

                override fun onError(error: Int) {
                    active = false
                    controller.setDictating(false)
                    onListeningEnded(false)
                }

                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            sr.startListening(intent)
        }
    }

    fun stopListening() {
        mainHandler.post { stopInternal() }
    }

    fun destroy() {
        mainHandler.post {
            stopInternal()
            recognizer?.destroy()
            recognizer = null
        }
    }

    private fun stopInternal() {
        if (active) {
            runCatching { recognizer?.cancel() }
        }
        runCatching { recognizer?.destroy() }
        recognizer = null
        active = false
        controller.setDictating(false)
    }
}

/**
 * Raw PCM RMS meter for custom audio pipelines (when not using [AndroidSpeechRecognizerBridge]).
 */
class MicRmsMeter(
    private val controller: ReactiveAgentController,
    private val scope: CoroutineScope,
    private val speechThreshold: Float = 0.025f
) {
    private var micJob: Job? = null

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun start() {
        if (micJob?.isActive == true) return
        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(1024)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf
        )

        micJob = scope.launch(Dispatchers.IO) {
            val buffer = ShortArray(minBuf / 2)
            recorder.startRecording()
            try {
                while (isActive) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val norm = buffer[i] / 32768.0
                            sumSq += norm * norm
                        }
                        val rms = sqrt(sumSq / read).toFloat()
                        controller.emit(
                            AgentEvent.VoiceFrame(
                                isSpeaking = rms >= speechThreshold,
                                rms = rms.coerceIn(0f, 0.25f)
                            )
                        )
                    }
                }
            } finally {
                runCatching { recorder.stop() }
                recorder.release()
            }
        }
    }

    fun stop() {
        micJob?.cancel()
        micJob = null
    }
}
