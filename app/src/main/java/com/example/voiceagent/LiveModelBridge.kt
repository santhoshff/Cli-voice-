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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

enum class VoicePreset(
    val displayName: String,
    val genderLabel: String,
    val isFemale: Boolean,
    val pitch: Float,
    val speechRate: Float,
    val sampleLine: String
) {
    NOVA("Nova", "Female • Warm", true, 1.06f, 1.02f, "Hi Sandy, I'm Nova."),
    ARIA("Aria", "Female • Bright", true, 1.18f, 1.06f, "Hi Sandy, I'm Aria."),
    MEERA("Meera", "Female • Calm", true, 0.98f, 0.94f, "Hi Sandy, I'm Meera."),
    ORION("Orion", "Male • Deep", false, 0.78f, 0.96f, "Hi Sandy, I'm Orion."),
    ATLAS("Atlas", "Male • Crisp", false, 0.90f, 1.04f, "Hi Sandy, I'm Atlas."),
    KAVIN("Kavin", "Male • Calm", false, 0.84f, 0.92f, "Hi Sandy, I'm Kavin.")
}

enum class LlmProvider(val displayName: String, val defaultBaseUrl: String, val defaultModel: String) {
    GEMINI(
        displayName = "Gemini",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta/models",
        defaultModel = "gemini-3.5-flash-lite"
    ),
    OPENAI_COMPAT(
        displayName = "OpenAI / Custom",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini"
    )
}

data class LlmConfig(
    val provider: LlmProvider = LlmProvider.GEMINI,
    val apiKey: String = "",
    val model: String = LlmProvider.GEMINI.defaultModel,
    val baseUrl: String = LlmProvider.GEMINI.defaultBaseUrl,
    val voicePreset: VoicePreset = VoicePreset.NOVA
)

/**
 * Persists user-configured LLM credentials, endpoint settings, and voice preset locally in SharedPreferences
 * so the installed APK can connect to Gemini or any OpenAI-compatible server without rebuilding.
 */
class LlmSettingsStore(
    context: Context,
    private val buildTimeGeminiKey: String = ""
) {
    private val prefs = context.applicationContext.getSharedPreferences("cli_voice_llm_settings", Context.MODE_PRIVATE)

    private val _config = MutableStateFlow(load())
    val config: StateFlow<LlmConfig> = _config.asStateFlow()

    private fun load(): LlmConfig {
        val providerName = prefs.getString("provider", LlmProvider.GEMINI.name) ?: LlmProvider.GEMINI.name
        val provider = runCatching { LlmProvider.valueOf(providerName) }.getOrDefault(LlmProvider.GEMINI)
        val savedKey = prefs.getString("api_key", "") ?: ""
        val effectiveKey = savedKey.ifBlank { buildTimeGeminiKey }
        val rawModel = prefs.getString("model", provider.defaultModel)?.ifBlank { provider.defaultModel } ?: provider.defaultModel
        val model = if (provider == LlmProvider.GEMINI && rawModel == "gemini-2.5-flash") {
            "gemini-3.5-flash-lite"
        } else {
            rawModel
        }
        val baseUrl = prefs.getString("base_url", provider.defaultBaseUrl)?.ifBlank { provider.defaultBaseUrl } ?: provider.defaultBaseUrl
        val voiceName = prefs.getString("voice_preset", VoicePreset.NOVA.name) ?: VoicePreset.NOVA.name
        val voicePreset = runCatching { VoicePreset.valueOf(voiceName) }.getOrDefault(VoicePreset.NOVA)
        return LlmConfig(
            provider = provider,
            apiKey = effectiveKey,
            model = model,
            baseUrl = baseUrl,
            voicePreset = voicePreset
        )
    }

    fun save(next: LlmConfig) {
        prefs.edit()
            .putString("provider", next.provider.name)
            .putString("api_key", next.apiKey.trim())
            .putString("model", next.model.trim().ifBlank { next.provider.defaultModel })
            .putString("base_url", next.baseUrl.trim().trimEnd('/').ifBlank { next.provider.defaultBaseUrl })
            .putString("voice_preset", next.voicePreset.name)
            .apply()
        _config.value = load()
    }
}

/**
 * Dynamically routes prompts to Gemini SSE or OpenAI-compatible SSE based on [LlmSettingsStore].
 */
class ConfigurableModelGateway(
    private val settings: LlmSettingsStore
) : StreamingModelGateway {

    override fun streamResponse(prompt: String): Flow<String> {
        val cfg = settings.config.value
        val isCustomLocal = cfg.provider == LlmProvider.OPENAI_COMPAT &&
            cfg.baseUrl != LlmProvider.OPENAI_COMPAT.defaultBaseUrl

        if (cfg.apiKey.isBlank() && !isCustomLocal) {
            return flow {
                val msg = "No API key set yet. Tap the app logo at the top-left to paste your Gemini or OpenAI-compatible key."
                msg.split(" ").forEachIndexed { idx, w ->
                    emit(if (idx == 0) w else " $w")
                    delay(40)
                }
            }
        }

        return when (cfg.provider) {
            LlmProvider.GEMINI -> GeminiSseModelGateway(
                model = cfg.model,
                apiKeyProvider = { settings.config.value.apiKey },
                baseUrl = cfg.baseUrl
            ).streamResponse(prompt)

            LlmProvider.OPENAI_COMPAT -> OpenAiCompatSseModelGateway(
                model = cfg.model,
                apiKeyProvider = { settings.config.value.apiKey },
                baseUrl = cfg.baseUrl
            ).streamResponse(prompt)
        }
    }
}

private fun extractApiErrorMessage(statusCode: Int, rawBody: String?): String {
    if (rawBody.isNullOrBlank()) return "HTTP $statusCode"
    return runCatching {
        val msg = JSONObject(rawBody).optJSONObject("error")?.optString("message").orEmpty()
        if (msg.isNotBlank()) "HTTP $statusCode: $msg" else "HTTP $statusCode: $rawBody"
    }.getOrDefault("HTTP $statusCode: $rawBody")
}

/**
 * Streams live text deltas from a Gemini `streamGenerateContent?alt=sse` endpoint.
 */
class GeminiSseModelGateway(
    private val model: String = "gemini-3.5-flash-lite",
    private val apiKeyProvider: () -> String,
    private val baseUrl: String = "https://generativelanguage.googleapis.com/v1beta/models"
) : StreamingModelGateway {

    override fun streamResponse(prompt: String): Flow<String> = flow {
        val endpoint = "${baseUrl.trimEnd('/')}/$model:streamGenerateContent?alt=sse"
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
                val err = conn.errorStream?.bufferedReader()?.readText()
                throw IllegalStateException(extractApiErrorMessage(conn.responseCode, err))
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
 * Streams live text deltas from any OpenAI-compatible `/chat/completions` SSE endpoint
 * (OpenAI, OpenRouter, Groq, Together, Ollama, vLLM, etc.).
 */
class OpenAiCompatSseModelGateway(
    private val model: String,
    private val apiKeyProvider: () -> String,
    private val baseUrl: String
) : StreamingModelGateway {

    override fun streamResponse(prompt: String): Flow<String> = flow {
        val cleanBase = baseUrl.trimEnd('/')
        val endpoint = if (cleanBase.endsWith("/chat/completions")) cleanBase else "$cleanBase/chat/completions"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 60_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            val key = apiKeyProvider()
            if (key.isNotBlank()) setRequestProperty("Authorization", "Bearer $key")
        }

        try {
            val payload = JSONObject()
                .put("model", model)
                .put("stream", true)
                .put(
                    "messages",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("content", prompt)
                    )
                )

            conn.outputStream.use { os ->
                os.write(payload.toString().toByteArray(Charsets.UTF_8))
            }

            if (conn.responseCode !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.readText() ?: "HTTP ${conn.responseCode}"
                throw IllegalStateException("HTTP ${conn.responseCode}: $err")
            }

            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                while (currentCoroutineContext().isActive) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val jsonStr = line.removePrefix("data:").trim()
                    if (jsonStr.isEmpty() || jsonStr == "[DONE]") continue

                    val root = JSONObject(jsonStr)
                    val choices = root.optJSONArray("choices") ?: continue
                    val delta = choices.optJSONObject(0)?.optJSONObject("delta")?.optString("content").orEmpty()
                    if (delta.isNotEmpty()) emit(delta)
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
    private var activePreset: VoicePreset = VoicePreset.NOVA

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        if (status == TextToSpeech.SUCCESS) {
            tts.language = Locale.getDefault()
            ready = true
            applyPreset(activePreset)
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
    fun setVoicePreset(preset: VoicePreset) {
        activePreset = preset
        if (ready) applyPreset(preset)
    }

    @Synchronized
    fun previewVoice(preset: VoicePreset) {
        stopNow()
        setVoicePreset(preset)
        if (!ready) return
        val id = UUID.randomUUID().toString()
        tts.speak(preset.sampleLine, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    private fun applyPreset(preset: VoicePreset) {
        tts.setPitch(preset.pitch)
        tts.setSpeechRate(preset.speechRate)
        runCatching {
            val lang = Locale.getDefault().language
            val localVoices = tts.voices
                ?.filter { !it.isNetworkConnectionRequired && it.locale.language == lang }
                ?.sortedBy { it.name }
                .orEmpty()
            if (localVoices.isNotEmpty()) {
                val genderTag = if (preset.isFemale) "female" else "male"
                val gendered = localVoices.filter { v ->
                    v.name.contains(genderTag, ignoreCase = true) ||
                        v.features.any { f -> f.contains(genderTag, ignoreCase = true) }
                }
                val pool = if (gendered.isNotEmpty()) gendered else localVoices
                tts.voice = pool[preset.ordinal % pool.size]
            }
        }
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
