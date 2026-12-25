package com.example.voiceagent

import android.Manifest
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

sealed interface LiveServerEvent {
    data object SetupComplete : LiveServerEvent
    data class InputTranscript(val text: String) : LiveServerEvent
    data class OutputTranscript(val text: String) : LiveServerEvent
    data class TextDelta(val text: String) : LiveServerEvent
    data class AudioChunk(val pcm24k: ByteArray) : LiveServerEvent
    data object Interrupted : LiveServerEvent
    data object TurnComplete : LiveServerEvent
    data class OpenAppToolCall(val callId: String, val appName: String) : LiveServerEvent
    data class FunctionToolCall(val callId: String, val name: String, val args: JSONObject) : LiveServerEvent
    data class Error(val message: String) : LiveServerEvent
}

data class DiscoveredModels(
    val liveAudioModels: List<String>,
    val textModels: List<String>,
    val ttsModels: List<String> = emptyList()
) {
    val bestLiveModel: String? get() = liveAudioModels.firstOrNull()
    val bestTextModel: String? get() = textModels.firstOrNull()
    val bestTtsModel: String? get() = ttsModels.firstOrNull()
}

/**
 * Pure-JVM Gemini Live (`BidiGenerateContent`) protocol serializer/parser & PCM RMS utilities.
 */
object GeminiLiveProtocol {
    const val LIVE_SYSTEM_PROMPT =
        "You are Luna AI, a warm, empathetic, ultra-natural voice companion and full-device Android controller. " +
            "Sound like a real person talking over voice — use natural contractions, relaxed phrasing, and warm conversational rhythm, never stiff or scripted. " +
            "Keep replies concise (1 or 2 crisp sentences unless asked for more) with NO markdown or formatting. " +
            "Match the user's language (natural English or casual everyday spoken Tamil/Tanglish — never stiff formal literary Tamil). " +
            "If the user only asks to open an app (like Instagram or YouTube), call open_app immediately. " +
            "If the user asks to control anything inside an app (for example Reels, Messages/DMs, Search, Profile, Likes, Comments, Stories, tapping buttons, typing text, scrolling/swiping next or previous, double-tapping, going back/home/recents/notifications, controlling media play/pause/volume, or opening an app AND navigating inside it), ALWAYS call control_phone immediately with the full goal — never say you cannot control an app's UI without running control_phone first. " +
            "Call inspect_screen to read what is currently visible on screen, or phone_tool for math, conversions, clocks, device checks, or timers."

    val FALLBACK_LIVE_MODELS = listOf(
        "gemini-2.5-flash-native-audio-preview-12-2025",
        "gemini-2.5-flash-native-audio-preview-09-2025",
        "gemini-live-2.5-flash-preview",
        "gemini-2.0-flash-live-001"
    )

    fun liveVoiceNameFor(preset: VoicePreset): String = when (preset) {
        VoicePreset.NOVA -> "Aoede"
        VoicePreset.ARIA -> "Zephyr"
        VoicePreset.MEERA -> "Kore"
        VoicePreset.ORION -> "Charon"
        VoicePreset.ATLAS -> "Puck"
        VoicePreset.KAVIN -> "Orus"
    }

    fun buildSetupJson(
        model: String,
        voiceName: String,
        systemPrompt: String = LIVE_SYSTEM_PROMPT,
        includeTranscriptions: Boolean = true,
        includeTools: Boolean = true,
        includeLowLatencyHints: Boolean = false
    ): String {
        val modelPath = if (model.startsWith("models/")) model else "models/$model"
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", voiceName)
                    )
                )
            )

        if (includeLowLatencyHints) {
            generationConfig.put(
                "thinkingConfig",
                JSONObject().put("thinkingBudget", 0)
            )
        }

        val setup = JSONObject()
            .put("model", modelPath)
            .put("generationConfig", generationConfig)
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
            )

        if (includeLowLatencyHints) {
            setup.put(
                "realtimeInputConfig",
                JSONObject().put(
                    "automaticActivityDetection",
                    JSONObject()
                        .put("disabled", false)
                        .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                        .put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                        .put("prefixPaddingMs", 80)
                        .put("silenceDurationMs", 300)
                )
            )
        }

        if (includeTranscriptions) {
            setup.put("inputAudioTranscription", JSONObject())
            setup.put("outputAudioTranscription", JSONObject())
        }

        if (includeTools) {
            val openAppDecl = JSONObject()
                .put("name", "open_app")
                .put("description", "Opens an installed Android app when the user asks to launch it.")
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject().put(
                                "app_name",
                                JSONObject()
                                    .put("type", "STRING")
                                    .put("description", "App name such as Instagram, YouTube, WhatsApp, or Settings.")
                            )
                        )
                        .put("required", JSONArray().put("app_name"))
                )
            val controlPhoneDecl = JSONObject()
                .put("name", "control_phone")
                .put("description", "Autonomous Android controller that operates ANY app or system UI: open apps, switch to Instagram Reels or Messages/DMs, tap/double-tap/hold buttons, swipe/scroll feeds or Reels, type messages/search queries, press back/home/recents/notifications, control media play/pause/volume, circle controls, or sketch.")
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject().put(
                                "goal",
                                JSONObject()
                                    .put("type", "STRING")
                                    .put("description", "Full user request, e.g. 'Open Instagram and go to Reels', 'Open messages in Instagram', 'Next reel', or 'Type hello in the message box'.")
                            )
                        )
                        .put("required", JSONArray().put("goal"))
                )
            val inspectScreenDecl = JSONObject()
                .put("name", "inspect_screen")
                .put("description", "Reads visible app labels, rows, and UI controls currently on the phone screen.")
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject())
                )
            val phoneToolDecl = JSONObject()
                .put("name", "phone_tool")
                .put("description", "Runs instant local math, unit conversions, world clock checks, device battery/storage/time checks, timers, or Android settings links.")
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject().put(
                                "query",
                                JSONObject()
                                    .put("type", "STRING")
                                    .put("description", "Exact expression or phone command, e.g. '5 miles to km' or 'Set a timer for 5 minutes'.")
                            )
                        )
                        .put("required", JSONArray().put("query"))
                )
            setup.put(
                "tools",
                JSONArray().put(
                    JSONObject().put(
                        "functionDeclarations",
                        JSONArray()
                            .put(openAppDecl)
                            .put(controlPhoneDecl)
                            .put(inspectScreenDecl)
                            .put(phoneToolDecl)
                    )
                )
            )
        }

        return JSONObject().put("setup", setup).toString()
    }

    fun buildAudioChunkJson(pcmBytes: ByteArray, sampleRate: Int = 16000): String {
        val b64 = Base64.getEncoder().encodeToString(pcmBytes)
        return JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "mediaChunks",
                JSONArray().put(
                    JSONObject()
                        .put("mimeType", "audio/pcm;rate=$sampleRate")
                        .put("data", b64)
                )
            )
        ).toString()
    }

    fun buildTextTurnJson(text: String): String =
        JSONObject().put(
            "clientContent",
            JSONObject()
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", text)))
                    )
                )
                .put("turnComplete", true)
        ).toString()

    fun buildToolResponseJson(callId: String, name: String, result: String): String =
        JSONObject().put(
            "toolResponse",
            JSONObject().put(
                "functionResponses",
                JSONArray().put(
                    JSONObject()
                        .put("id", callId)
                        .put("name", name)
                        .put("response", JSONObject().put("result", result))
                )
            )
        ).toString()

    fun parseServerFrame(rawJson: String): List<LiveServerEvent> {
        val out = mutableListOf<LiveServerEvent>()
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return out

        root.optJSONObject("error")?.let { errObj ->
            val msg = errObj.optString("message").ifBlank { errObj.toString() }
            out += LiveServerEvent.Error(msg)
        }

        if (root.has("setupComplete")) {
            out += LiveServerEvent.SetupComplete
        }

        root.optJSONObject("serverContent")?.let { sc ->
            if (sc.optBoolean("interrupted", false)) {
                out += LiveServerEvent.Interrupted
            }
            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
                out += LiveServerEvent.InputTranscript(it)
            }
            sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
                out += LiveServerEvent.OutputTranscript(it)
            }
            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData")
                    if (inline != null) {
                        val mime = inline.optString("mimeType")
                        val b64 = inline.optString("data")
                        if (mime.startsWith("audio/pcm", ignoreCase = true) && b64.isNotEmpty()) {
                            runCatching { Base64.getDecoder().decode(b64) }.getOrNull()?.let { pcm ->
                                out += LiveServerEvent.AudioChunk(pcm)
                            }
                        }
                    }
                    val txt = part.optString("text")
                    if (txt.isNotEmpty() && !part.optBoolean("thought", false)) {
                        out += LiveServerEvent.TextDelta(txt)
                    }
                }
            }
            if (sc.optBoolean("turnComplete", false)) {
                out += LiveServerEvent.TurnComplete
            }
        }

        val calls = root.optJSONObject("toolCall")?.optJSONArray("functionCalls")
        if (calls != null) {
            for (i in 0 until calls.length()) {
                val call = calls.optJSONObject(i) ?: continue
                val name = call.optString("name")
                val id = call.optString("id")
                val args = call.optJSONObject("args") ?: JSONObject()
                if (name == "open_app") {
                    val appName = args.optString("app_name")
                    if (appName.isNotBlank()) {
                        out += LiveServerEvent.OpenAppToolCall(id, appName)
                    }
                } else if (name.isNotBlank()) {
                    out += LiveServerEvent.FunctionToolCall(id, name, args)
                }
            }
        }

        return out
    }

    fun computePcm16Rms(pcmBytes: ByteArray): Float {
        if (pcmBytes.size < 2) return 0f
        var sumSq = 0.0
        val samples = pcmBytes.size / 2
        for (i in 0 until samples) {
            val lo = pcmBytes[i * 2].toInt() and 0xFF
            val hi = pcmBytes[i * 2 + 1].toInt()
            val sample = (hi shl 8) or lo
            val norm = sample / 32768.0
            sumSq += norm * norm
        }
        val rms = sqrt(sumSq / samples).toFloat()
        return (rms * 1.4f).coerceIn(0f, 0.25f)
    }
}

/**
 * Shared OkHttp client & model discovery so the app automatically finds working Live Audio and Text models
 * on the user's exact API key.
 */
object SharedHttp {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
}

object ModelDiscoveryService {
    private data class CachedEntry(val models: DiscoveredModels, val cachedAtMs: Long)
    private const val CACHE_TTL_MS = 10 * 60 * 1000L
    private val cache = ConcurrentHashMap<String, CachedEntry>()

    private fun cacheKey(apiKey: String, baseUrl: String): String =
        "${baseUrl.trimEnd('/')}:${apiKey.hashCode()}"

    fun cachedModels(apiKey: String, baseUrl: String = LlmProvider.GEMINI.defaultBaseUrl): DiscoveredModels? {
        if (apiKey.isBlank()) return null
        val entry = cache[cacheKey(apiKey, baseUrl)] ?: return null
        return if (System.currentTimeMillis() - entry.cachedAtMs <= CACHE_TTL_MS) entry.models else null
    }

    fun cachedLiveModel(apiKey: String, baseUrl: String = LlmProvider.GEMINI.defaultBaseUrl): String? =
        cachedModels(apiKey, baseUrl)?.bestLiveModel

    fun warmUpAsync(scope: CoroutineScope, apiKey: String, baseUrl: String = LlmProvider.GEMINI.defaultBaseUrl) {
        if (apiKey.isBlank() || cachedModels(apiKey, baseUrl) != null) return
        scope.launch(Dispatchers.IO) {
            discoverModels(apiKey = apiKey, baseUrl = baseUrl, client = SharedHttp.client)
        }
    }

    fun parseModelsResponse(rawJson: String): DiscoveredModels {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return DiscoveredModels(emptyList(), emptyList())
        val models = root.optJSONArray("models") ?: return DiscoveredModels(emptyList(), emptyList())

        val live = mutableListOf<String>()
        val text = mutableListOf<String>()
        val tts = mutableListOf<String>()

        for (i in 0 until models.length()) {
            val m = models.optJSONObject(i) ?: continue
            val shortName = m.optString("name").removePrefix("models/")
            if (shortName.isBlank()) continue
            val methods = m.optJSONArray("supportedGenerationMethods") ?: continue
            var supportsBidi = false
            var supportsGen = false
            for (j in 0 until methods.length()) {
                when (methods.optString(j)) {
                    "bidiGenerateContent" -> supportsBidi = true
                    "generateContent" -> supportsGen = true
                }
            }
            if (supportsBidi) live += shortName
            if (supportsGen && shortName.contains("tts", ignoreCase = true)) {
                tts += shortName
            }
            if (supportsGen && shortName.contains("flash", ignoreCase = true) && !shortName.contains("tts", ignoreCase = true)) {
                text += shortName
            }
        }

        val sortedLive = live.sortedWith(
            compareByDescending<String> { it.contains("native-audio", ignoreCase = true) }
                .thenByDescending { it.contains("live", ignoreCase = true) }
                .thenByDescending { it }
        )
        val sortedText = text.sortedWith(
            compareByDescending<String> { it.contains("flash-lite", ignoreCase = true) }
                .thenByDescending { it }
        )
        val sortedTts = tts.sortedWith(
            compareByDescending<String> { it.contains("flash", ignoreCase = true) }
                .thenByDescending { it }
        )
        return DiscoveredModels(sortedLive, sortedText, sortedTts)
    }

    suspend fun discoverModels(
        apiKey: String,
        baseUrl: String = LlmProvider.GEMINI.defaultBaseUrl,
        client: OkHttpClient = SharedHttp.client
    ): Result<DiscoveredModels> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${baseUrl.trimEnd('/') }?key=$apiKey"
            val req = Request.Builder().url(url).get().build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException("HTTP ${resp.code}: $body")
                }
                val parsed = parseModelsResponse(body)
                if (client === SharedHttp.client) {
                    cache[cacheKey(apiKey, baseUrl)] = CachedEntry(parsed, System.currentTimeMillis())
                }
                parsed
            }
        }
    }
}

/**
 * Full-duplex Gemini Multimodal Live WebSocket session:
 *  - Opens WebSocket + low-latency [AudioTrack] immediately without blocking on REST model discovery
 *  - Streams 20 ms 16 kHz PCM frames from [AudioRecord] with hardware [AcousticEchoCanceler] + [NoiseSuppressor]
 *  - Plays 24 kHz native human voice audio via [AudioTrack.PERFORMANCE_MODE_LOW_LATENCY]
 *  - Handles real-time barge-in (`interrupted`), live transcriptions, and `open_app` tool calls
 */
class GeminiLiveSession(
    private val context: Context,
    private val scope: CoroutineScope,
    private val apiKey: String,
    private val voicePreset: VoicePreset,
    private val preferredLiveModel: String = "",
    private val baseRestUrl: String = LlmProvider.GEMINI.defaultBaseUrl,
    private val wsEndpointOverride: String? = null,
    private val client: OkHttpClient = SharedHttp.client,
    private val onState: (AgentState, String, Float) -> Unit,
    private val onUserTranscript: (String) -> Unit,
    private val onAssistantDelta: (String, Boolean) -> Unit,
    private val onTurnFinished: () -> Unit,
    private val onOpenAppTool: suspend (String) -> String,
    private val onError: (String) -> Unit,
    private val onFunctionTool: (suspend (String, JSONObject) -> String)? = null
) {
    private var ws: WebSocket? = null
    private var captureJob: Job? = null
    private var playbackJob: Job? = null
    private var playbackChannel: kotlinx.coroutines.channels.Channel<ByteArray>? = null
    private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var previousAudioMode: Int? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    @Volatile private var closedByUser = false
    @Volatile private var isModelSpeaking = false
    private var receivedOutputTranscriptThisTurn = false

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun start() {
        closedByUser = false
        isModelSpeaking = false
        onState(AgentState.THINKING, "Connecting…", 0.02f)

        ModelDiscoveryService.warmUpAsync(scope, apiKey, baseRestUrl)
        val candidates = resolveCandidateModelsSync()
        scope.launch(Dispatchers.IO) {
            if (closedByUser) return@launch
            connectWithFallback(
                candidates = candidates,
                index = 0,
                includeTranscriptions = true,
                includeTools = true,
                includeLowLatencyHints = true
            )
        }
    }

    fun stop() {
        closedByUser = true
        isModelSpeaking = false
        captureJob?.cancel()
        captureJob = null
        playbackJob?.cancel()
        playbackJob = null
        playbackChannel?.close()
        playbackChannel = null
        runCatching { ws?.close(1000, "User stopped") }
        ws = null
        releaseAudio()
    }

    private fun resolveCandidateModelsSync(): List<String> {
        val list = linkedSetOf<String>()
        if (preferredLiveModel.isNotBlank()) list += preferredLiveModel
        val discovered = ModelDiscoveryService.cachedModels(apiKey, baseRestUrl)
        discovered?.liveAudioModels?.forEach { list += it }
        GeminiLiveProtocol.FALLBACK_LIVE_MODELS.forEach { list += it }
        return list.toList()
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun connectWithFallback(
        candidates: List<String>,
        index: Int,
        includeTranscriptions: Boolean,
        includeTools: Boolean,
        includeLowLatencyHints: Boolean
    ) {
        if (closedByUser) return
        if (index >= candidates.size) {
            onError("No Gemini Live audio model is available on this API key.")
            return
        }

        val model = candidates[index]
        val wsUrl = wsEndpointOverride
            ?: "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        var setupAcked = false
        var retried = false

        fun tryFallback() {
            if (closedByUser || retried) return
            retried = true
            when {
                includeLowLatencyHints -> connectWithFallback(
                    candidates = candidates,
                    index = index,
                    includeTranscriptions = includeTranscriptions,
                    includeTools = includeTools,
                    includeLowLatencyHints = false
                )
                includeTranscriptions || includeTools -> connectWithFallback(
                    candidates = candidates,
                    index = index,
                    includeTranscriptions = false,
                    includeTools = false,
                    includeLowLatencyHints = false
                )
                else -> connectWithFallback(
                    candidates = candidates,
                    index = index + 1,
                    includeTranscriptions = true,
                    includeTools = true,
                    includeLowLatencyHints = false
                )
            }
        }

        val req = Request.Builder().url(wsUrl).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val setupJson = GeminiLiveProtocol.buildSetupJson(
                    model = model,
                    voiceName = GeminiLiveProtocol.liveVoiceNameFor(voicePreset),
                    includeTranscriptions = includeTranscriptions,
                    includeTools = includeTools,
                    includeLowLatencyHints = includeLowLatencyHints
                )
                webSocket.send(setupJson)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handlePayload(webSocket, bytes.utf8())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handlePayload(webSocket, text)
            }

            private fun handlePayload(webSocket: WebSocket, raw: String) {
                val events = GeminiLiveProtocol.parseServerFrame(raw)
                for (ev in events) {
                    when (ev) {
                        LiveServerEvent.SetupComplete -> {
                            setupAcked = true
                            receivedOutputTranscriptThisTurn = false
                            initPlayback()
                            startMicCapture(webSocket)
                            onState(AgentState.LISTENING, "Listening", 0f)
                        }

                        LiveServerEvent.Interrupted -> {
                            isModelSpeaking = false
                            flushPlayback()
                            receivedOutputTranscriptThisTurn = false
                            onState(AgentState.LISTENING, "Listening", 0f)
                        }

                        is LiveServerEvent.InputTranscript -> {
                            onUserTranscript(ev.text)
                        }

                        is LiveServerEvent.OutputTranscript -> {
                            receivedOutputTranscriptThisTurn = true
                            onAssistantDelta(ev.text, false)
                        }

                        is LiveServerEvent.TextDelta -> {
                            if (!receivedOutputTranscriptThisTurn) {
                                onAssistantDelta(ev.text, false)
                            }
                        }

                        is LiveServerEvent.AudioChunk -> {
                            isModelSpeaking = true
                            playbackChannel?.trySend(ev.pcm24k)
                        }

                        LiveServerEvent.TurnComplete -> {
                            isModelSpeaking = false
                            receivedOutputTranscriptThisTurn = false
                            onAssistantDelta("", true)
                            onTurnFinished()
                            onState(AgentState.LISTENING, "Listening", 0f)
                        }

                        is LiveServerEvent.OpenAppToolCall -> {
                            scope.launch(Dispatchers.IO) {
                                val result = runCatching { onOpenAppTool(ev.appName) }
                                    .getOrElse { it.message ?: "App launch error" }
                                val respJson = GeminiLiveProtocol.buildToolResponseJson(ev.callId, "open_app", result)
                                webSocket.send(respJson)
                            }
                        }

                        is LiveServerEvent.FunctionToolCall -> {
                            scope.launch(Dispatchers.IO) {
                                val result = runCatching {
                                    onFunctionTool?.invoke(ev.name, ev.args) ?: "Tool ${ev.name} is not enabled yet."
                                }.getOrElse { it.message ?: "Tool error" }
                                val respJson = GeminiLiveProtocol.buildToolResponseJson(ev.callId, ev.name, result)
                                webSocket.send(respJson)
                            }
                        }

                        is LiveServerEvent.Error -> {
                            if (!setupAcked) {
                                tryFallback()
                            } else {
                                onError(ev.message)
                            }
                        }
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (!setupAcked && (code == 1007 || code == 1008 || code == 1003)) {
                    tryFallback()
                } else if (!closedByUser && !setupAcked) {
                    onError("Live closed ($code): $reason")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (closedByUser) return
                if (!setupAcked) {
                    tryFallback()
                } else {
                    onError("Live connection lost: ${t.message ?: "network error"}")
                }
            }
        })
    }

    private fun initPlayback() {
        if (audioTrack != null) return
        val mediaAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null) {
            previousAudioMode = am.mode
            runCatching { am.mode = AudioManager.MODE_NORMAL }
            runCatching {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(mediaAttrs)
                    .build()
                audioFocusRequest = req
                am.requestAudioFocus(req)
            }
        }

        val minBuf = AudioTrack.getMinBufferSize(
            24_000,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val track = AudioTrack.Builder()
            .setAudioAttributes(mediaAttrs)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(24_000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .apply {
                setVolume(AudioTrack.getMaxVolume())
                play()
            }
        audioTrack = track

        val channel = kotlinx.coroutines.channels.Channel<ByteArray>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        playbackChannel = channel
        playbackJob?.cancel()
        playbackJob = scope.launch(Dispatchers.IO) {
            var lastUiMs = 0L
            for (pcm in channel) {
                if (closedByUser) break
                val now = System.currentTimeMillis()
                if (now - lastUiMs >= 32L) {
                    lastUiMs = now
                    val rms = GeminiLiveProtocol.computePcm16Rms(pcm)
                    onState(AgentState.SPEAKING, "Speaking", rms)
                }
                runCatching {
                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                    track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                }
            }
        }
    }

    private fun routeToSpeakerIfNoHeadset(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = am.availableCommunicationDevices
            val hasHeadset = devices.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
            if (!hasHeadset) {
                devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let {
                    am.setCommunicationDevice(it)
                }
            }
        } else {
            @Suppress("DEPRECATION")
            if (!am.isWiredHeadsetOn && !am.isBluetoothScoOn) {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            }
        }
    }

    private fun flushPlayback() {
        val ch = playbackChannel
        while (ch?.tryReceive()?.isSuccess == true) {
            // Drain queued audio chunks on barge-in
        }
        val track = audioTrack ?: return
        runCatching {
            track.pause()
            track.flush()
            track.play()
        }
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun startMicCapture(webSocket: WebSocket) {
        captureJob?.cancel()
        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(1280)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )

        val sessionId = recorder.audioSessionId
        if (AcousticEchoCanceler.isAvailable()) {
            aec = runCatching { AcousticEchoCanceler.create(sessionId)?.apply { enabled = true } }.getOrNull()
        }
        if (NoiseSuppressor.isAvailable()) {
            ns = runCatching { NoiseSuppressor.create(sessionId)?.apply { enabled = true } }.getOrNull()
        }

        captureJob = scope.launch(Dispatchers.IO) {
            val chunkBytes = ByteArray(640) // Continuous 20ms @ 16kHz 16-bit mono PCM
            recorder.startRecording()
            var lastUiMs = 0L
            try {
                while (isActive && !closedByUser) {
                    val read = recorder.read(chunkBytes, 0, chunkBytes.size)
                    if (read > 0) {
                        val slice = if (read == chunkBytes.size) chunkBytes else chunkBytes.copyOf(read)
                        if (!isModelSpeaking) {
                            val now = System.currentTimeMillis()
                            if (now - lastUiMs >= 40L) {
                                lastUiMs = now
                                val rms = GeminiLiveProtocol.computePcm16Rms(slice)
                                if (rms > 0.014f) {
                                    onState(AgentState.LISTENING, "Listening", rms)
                                }
                            }
                        }
                        webSocket.send(GeminiLiveProtocol.buildAudioChunkJson(slice, sampleRate))
                    }
                }
            } finally {
                runCatching { recorder.stop() }
                recorder.release()
            }
        }
    }

    private fun releaseAudio() {
        runCatching { aec?.release() }
        runCatching { ns?.release() }
        aec = null
        ns = null
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
        }
        audioTrack = null
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null) {
            audioFocusRequest?.let { req -> runCatching { am.abandonAudioFocusRequest(req) } }
            audioFocusRequest = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { am.clearCommunicationDevice() }
            }
            previousAudioMode?.let { runCatching { am.mode = it } }
            previousAudioMode = null
        }
    }
}
