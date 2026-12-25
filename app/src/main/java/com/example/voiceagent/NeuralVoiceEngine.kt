package com.example.voiceagent

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-JVM protocol helpers for Gemini REST/Live neural TTS and OpenAI-compatible neural speech.
 */
object NeuralSpeechProtocol {
    val FALLBACK_TTS_MODELS = listOf(
        "gemini-2.5-flash-preview-tts",
        "gemini-2.5-pro-preview-tts"
    )

    private const val READ_ALOUD_INSTRUCTION =
        "Read the user's exact words aloud in a warm, expressive, natural human voice like a live conversation. " +
            "Speak only the exact text provided without adding or removing words."

    fun openAiVoiceFor(preset: VoicePreset): String = when (preset) {
        VoicePreset.NOVA -> "nova"
        VoicePreset.ARIA -> "shimmer"
        VoicePreset.MEERA -> "alloy"
        VoicePreset.ORION -> "onyx"
        VoicePreset.ATLAS -> "echo"
        VoicePreset.KAVIN -> "fable"
    }

    fun buildGeminiRestTtsJson(text: String, voiceName: String): String =
        JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put(
                            "parts",
                            JSONArray().put(
                                JSONObject().put(
                                    "text",
                                    "Say this naturally with warm human intonation:\n$text"
                                )
                            )
                        )
                )
            )
            .put(
                "generationConfig",
                JSONObject()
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
            )
            .toString()

    fun extractGeminiRestTtsAudioChunks(rawJson: String): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return out
        val candidates = root.optJSONArray("candidates") ?: return out
        val first = candidates.optJSONObject(0) ?: return out
        val parts = first.optJSONObject("content")?.optJSONArray("parts") ?: return out
        for (i in 0 until parts.length()) {
            val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
            val mime = inline.optString("mimeType")
            val b64 = inline.optString("data")
            if (mime.startsWith("audio/", ignoreCase = true) && b64.isNotEmpty()) {
                runCatching { Base64.getDecoder().decode(b64) }.getOrNull()?.let { pcm ->
                    if (pcm.isNotEmpty()) out += pcm
                }
            }
        }
        return out
    }

    fun buildBidiSpeakSetupJson(model: String, voiceName: String): String =
        GeminiLiveProtocol.buildSetupJson(
            model = model,
            voiceName = voiceName,
            systemPrompt = READ_ALOUD_INSTRUCTION,
            includeTranscriptions = false,
            includeTools = false,
            includeLowLatencyHints = false
        )

    fun buildOpenAiTtsRequestJson(text: String, model: String, voice: String): String =
        JSONObject()
            .put("model", model)
            .put("input", text)
            .put("voice", voice)
            .put("response_format", "pcm")
            .toString()

    fun cleanForSpeech(raw: String): String =
        raw.replace(Regex("[*_`#~]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    fun findSentenceBoundary(text: String, spokenFirstClause: Boolean): Int {
        for (i in text.indices) {
            val ch = text[i]
            if (ch == '.' || ch == '!' || ch == '?' || ch == '\n') {
                if (ch != '.' || i == text.lastIndex || text[i + 1].isWhitespace()) {
                    return i
                }
            } else if (!spokenFirstClause && i >= 28 && (ch == ',' || ch == ';' || ch == ':')) {
                return i
            }
        }
        val cap = if (spokenFirstClause) 150 else 72
        return if (text.length >= cap) text.lastIndexOf(' ') else -1
    }
}

/**
 * Neural human speech sink for Mic dictation, Text replies, and Settings voice previews:
 *  - Uses Gemini Neural TTS (`gemini-2.5-flash-preview-tts` / `BidiGenerateContent` Live Voice fallback)
 *    or OpenAI Neural TTS (`/v1/audio/speech` PCM) for ChatGPT / Gemini / Claude-grade human voice.
 *  - Prefetches sentence N+1 audio while sentence N plays so multi-sentence replies flow seamlessly.
 *  - Falls back to [ClauseStreamingTts] only when offline or no compatible API key is set.
 */
class HybridNeuralSpeechSink(
    private val context: Context,
    private val scope: CoroutineScope,
    private var config: LlmConfig,
    private val client: OkHttpClient = SharedHttp.client,
    private val onFinishedAll: () -> Unit
) : VoiceSpeechSink {

    private data class QueuedSentence(
        val epoch: Long,
        val text: String,
        val preset: VoicePreset,
        val audioDeferred: Deferred<List<ByteArray>?>
    )

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val fallbackTts = ClauseStreamingTts(context) {
        if (pendingNeuralCount.get() == 0 && streamEnded) {
            onFinishedAll()
        }
    }

    private val buffer = StringBuilder()
    private val epoch = AtomicLong(0L)
    @Volatile private var streamEnded = false
    @Volatile private var spokenFirstClause = false
    @Volatile private var usedOfflineFallbackInTurn = false
    private val pendingNeuralCount = AtomicInteger(0)

    private var audioTrack: AudioTrack? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var playbackChannel: Channel<QueuedSentence>? = null
    private var playbackWorker: Job? = null

    fun updateConfig(next: LlmConfig) {
        config = next
        fallbackTts.setVoicePreset(next.voicePreset)
    }

    fun previewVoice(preset: VoicePreset) {
        stopNow()
        val previewCfg = config.copy(voicePreset = preset)
        config = previewCfg
        fallbackTts.setVoicePreset(preset)

        if (!hasNeuralVoiceConfigured(previewCfg)) {
            fallbackTts.previewVoice(preset)
            return
        }

        val currentEpoch = epoch.get()
        streamEnded = false
        enqueueNeuralSentence(preset.sampleLine, preset, currentEpoch)
    }

    @Synchronized
    override fun onToken(token: String) {
        streamEnded = false
        buffer.append(token)
        val text = buffer.toString()
        val splitIdx = NeuralSpeechProtocol.findSentenceBoundary(text, spokenFirstClause)
        if (splitIdx >= 0) {
            val sentence = NeuralSpeechProtocol.cleanForSpeech(text.substring(0, splitIdx + 1))
            buffer.delete(0, splitIdx + 1)
            if (sentence.isNotEmpty()) {
                spokenFirstClause = true
                dispatchSentence(sentence)
            }
        }
    }

    @Synchronized
    override fun finishStream() {
        streamEnded = true
        val remaining = NeuralSpeechProtocol.cleanForSpeech(buffer.toString())
        buffer.clear()
        if (remaining.isNotEmpty()) {
            dispatchSentence(remaining)
        } else if (pendingNeuralCount.get() == 0) {
            if (!hasNeuralVoiceConfigured(config) || usedOfflineFallbackInTurn) {
                fallbackTts.finishStream()
            } else {
                scope.launch(Dispatchers.Main.immediate) { onFinishedAll() }
            }
        }
    }

    @Synchronized
    override fun stopNow() {
        epoch.incrementAndGet()
        buffer.clear()
        streamEnded = false
        spokenFirstClause = false
        usedOfflineFallbackInTurn = false
        pendingNeuralCount.set(0)
        fallbackTts.stopNow()
        val ch = playbackChannel
        while (ch?.tryReceive()?.isSuccess == true) {
            // Drain pending queued sentences immediately
        }
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.play()
        }
    }

    fun shutdown() {
        stopNow()
        playbackWorker?.cancel()
        playbackWorker = null
        playbackChannel?.close()
        playbackChannel = null
        releaseTrack()
        fallbackTts.shutdown()
    }

    private fun hasNeuralVoiceConfigured(cfg: LlmConfig): Boolean =
        cfg.apiKey.isNotBlank() && (cfg.provider == LlmProvider.GEMINI || cfg.provider == LlmProvider.OPENAI_COMPAT)

    private fun dispatchSentence(sentence: String) {
        if (!hasNeuralVoiceConfigured(config)) {
            fallbackTts.onToken("$sentence ")
            return
        }
        enqueueNeuralSentence(sentence, config.voicePreset, epoch.get())
    }

    private fun enqueueNeuralSentence(sentence: String, preset: VoicePreset, itemEpoch: Long) {
        ensurePlayerStarted()
        val cfgSnapshot = config
        val deferred = scope.async(Dispatchers.IO) {
            if (epoch.get() != itemEpoch) return@async null
            synthesizeNeuralPcm24k(sentence, cfgSnapshot, preset, itemEpoch)
        }
        pendingNeuralCount.incrementAndGet()
        playbackChannel?.trySend(QueuedSentence(itemEpoch, sentence, preset, deferred))
    }

    private fun ensurePlayerStarted() {
        if (playbackWorker?.isActive == true && playbackChannel != null) return
        val ch = Channel<QueuedSentence>(Channel.UNLIMITED)
        playbackChannel = ch
        playbackWorker = scope.launch(Dispatchers.IO) {
            for (item in ch) {
                try {
                    if (epoch.get() != item.epoch) continue
                    val chunks = item.audioDeferred.await()
                    if (epoch.get() != item.epoch) continue
                    if (!chunks.isNullOrEmpty()) {
                        playPcmChunks(chunks, item.epoch)
                    } else {
                        // Offline/API failure fallback so the user still hears a voice
                        usedOfflineFallbackInTurn = true
                        withContext(Dispatchers.Main) {
                            if (epoch.get() == item.epoch) {
                                fallbackTts.previewOnlySentence(item.text, item.preset)
                            }
                        }
                    }
                } finally {
                    val remaining = pendingNeuralCount.updateAndGet { c -> (c - 1).coerceAtLeast(0) }
                    if (remaining == 0 && streamEnded && epoch.get() == item.epoch) {
                        if (usedOfflineFallbackInTurn) {
                            withContext(Dispatchers.Main) { fallbackTts.finishStream() }
                        } else {
                            withContext(Dispatchers.Main) { onFinishedAll() }
                        }
                    }
                }
            }
        }
    }

    private fun playPcmChunks(chunks: List<ByteArray>, itemEpoch: Long) {
        val track = getOrCreateTrack() ?: return
        for (pcm in chunks) {
            if (epoch.get() != itemEpoch) break
            if (pcm.isEmpty()) continue
            runCatching {
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
            }
        }
    }

    private fun getOrCreateTrack(): AudioTrack? {
        audioTrack?.let { return it }
        val mediaAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null) {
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

        return runCatching {
            AudioTrack.Builder()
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
        }.getOrNull()?.also { audioTrack = it }
    }

    private fun releaseTrack() {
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
        }
    }

    private suspend fun synthesizeNeuralPcm24k(
        text: String,
        cfg: LlmConfig,
        preset: VoicePreset,
        itemEpoch: Long
    ): List<ByteArray>? {
        return when (cfg.provider) {
            LlmProvider.GEMINI -> synthesizeGeminiPcm24k(text, cfg, preset, itemEpoch)
            LlmProvider.OPENAI_COMPAT -> synthesizeOpenAiPcm24k(text, cfg, preset)
            LlmProvider.ANTHROPIC,
            LlmProvider.OPENROUTER,
            LlmProvider.DEEPSEEK,
            LlmProvider.CUSTOM -> null
        }
    }

    private suspend fun synthesizeGeminiPcm24k(
        text: String,
        cfg: LlmConfig,
        preset: VoicePreset,
        itemEpoch: Long
    ): List<ByteArray>? {
        val voiceName = GeminiLiveProtocol.liveVoiceNameFor(preset)
        val discovered = ModelDiscoveryService.cachedModels(cfg.apiKey, cfg.baseUrl)
            ?: ModelDiscoveryService.discoverModels(cfg.apiKey, cfg.baseUrl, client).getOrNull()

        val ttsCandidates = buildList {
            discovered?.ttsModels?.forEach { add(it) }
            NeuralSpeechProtocol.FALLBACK_TTS_MODELS.forEach { if (!contains(it)) add(it) }
        }

        val restPayload = NeuralSpeechProtocol.buildGeminiRestTtsJson(text, voiceName)
        for (model in ttsCandidates) {
            if (epoch.get() != itemEpoch) return null
            val endpoint = "${cfg.baseUrl.trimEnd('/')}/$model:generateContent"
            val req = Request.Builder()
                .url(endpoint)
                .header("x-goog-api-key", cfg.apiKey)
                .post(restPayload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val chunks = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    NeuralSpeechProtocol.extractGeminiRestTtsAudioChunks(resp.body?.string().orEmpty())
                }
            }.getOrDefault(emptyList())
            if (chunks.isNotEmpty()) return chunks
        }

        // Fallback to single-turn BidiGenerateContent Live Audio WebSocket if REST TTS model isn't enabled
        val liveCandidates = buildList {
            discovered?.liveAudioModels?.forEach { add(it) }
            GeminiLiveProtocol.FALLBACK_LIVE_MODELS.forEach { if (!contains(it)) add(it) }
        }
        for (liveModel in liveCandidates) {
            if (epoch.get() != itemEpoch) return null
            val liveChunks = synthesizeViaBidiWebSocket(text, cfg.apiKey, liveModel, voiceName, itemEpoch)
            if (!liveChunks.isNullOrEmpty()) return liveChunks
        }
        return null
    }

    private suspend fun synthesizeViaBidiWebSocket(
        text: String,
        apiKey: String,
        model: String,
        voiceName: String,
        itemEpoch: Long
    ): List<ByteArray>? = withTimeoutOrNull(12_000L) {
        suspendCancellableCoroutine { cont ->
            val chunks = mutableListOf<ByteArray>()
            val completed = AtomicBoolean(false)
            val wsUrl =
                "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
            val req = Request.Builder().url(wsUrl).build()

            fun finish(result: List<ByteArray>?) {
                if (completed.compareAndSet(false, true) && cont.isActive) {
                    cont.resumeWith(Result.success(result))
                }
            }

            val ws = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (epoch.get() != itemEpoch) {
                        webSocket.close(1000, "cancelled")
                        finish(null)
                        return
                    }
                    webSocket.send(NeuralSpeechProtocol.buildBidiSpeakSetupJson(model, voiceName))
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(webSocket, bytes.utf8())
                override fun onMessage(webSocket: WebSocket, textMsg: String) = handle(webSocket, textMsg)

                private fun handle(webSocket: WebSocket, raw: String) {
                    if (epoch.get() != itemEpoch) {
                        webSocket.close(1000, "cancelled")
                        finish(null)
                        return
                    }
                    for (ev in GeminiLiveProtocol.parseServerFrame(raw)) {
                        when (ev) {
                            LiveServerEvent.SetupComplete -> {
                                webSocket.send(GeminiLiveProtocol.buildTextTurnJson(text))
                            }
                            is LiveServerEvent.AudioChunk -> chunks += ev.pcm24k
                            LiveServerEvent.TurnComplete -> {
                                webSocket.close(1000, "done")
                                finish(chunks.toList())
                                return
                            }
                            is LiveServerEvent.Error -> {
                                webSocket.close(1000, "error")
                                finish(null)
                                return
                            }
                            else -> Unit
                        }
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    finish(if (chunks.isNotEmpty()) chunks.toList() else null)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    finish(if (chunks.isNotEmpty()) chunks.toList() else null)
                }
            })

            cont.invokeOnCancellation {
                runCatching { ws.close(1000, "cancelled") }
            }
        }
    }

    private fun synthesizeOpenAiPcm24k(
        text: String,
        cfg: LlmConfig,
        preset: VoicePreset
    ): List<ByteArray>? {
        val cleanBase = cfg.baseUrl.trimEnd('/')
        val rootBase = if (cleanBase.endsWith("/chat/completions")) {
            cleanBase.removeSuffix("/chat/completions")
        } else {
            cleanBase
        }
        val endpoint = "$rootBase/audio/speech"
        val voice = NeuralSpeechProtocol.openAiVoiceFor(preset)

        for (ttsModel in listOf("gpt-4o-mini-tts", "tts-1")) {
            val bodyJson = NeuralSpeechProtocol.buildOpenAiTtsRequestJson(text, ttsModel, voice)
            val req = Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer ${cfg.apiKey}")
                .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val pcm = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    resp.body?.bytes()?.takeIf { it.isNotEmpty() }
                }
            }.getOrNull()
            if (pcm != null) return listOf(pcm)
        }
        return null
    }
}
