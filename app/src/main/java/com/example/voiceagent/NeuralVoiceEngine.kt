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
            } else if (!spokenFirstClause && i >= 18 && (ch == ',' || ch == ';' || ch == ':')) {
                return i
            }
        }
        val cap = if (spokenFirstClause) 130 else 44
        return if (text.length >= cap) text.lastIndexOf(' ') else -1
    }
}

/**
 * Low-latency streaming neural speech sink for Mic dictation, Text replies, and Settings voice previews:
 *  - Preserves exact Gemini (`Aoede`, `Zephyr`, `Kore`, `Charon`, `Puck`, `Orus`) and OpenAI neural voice IDs.
 *  - Streams 24 kHz PCM chunks straight into [AudioTrack] as each chunk arrives (no waiting for TurnComplete).
 *  - Remembers the working TTS path per API key so subsequent turns never waste round trips on failing endpoints.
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
        val chunkChannel: Channel<ByteArray>,
        val producedAudio: CompletableDeferred<Boolean>
    )

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val workingRestTtsByKey = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val preferBidiByKey = java.util.concurrent.ConcurrentHashMap<Int, Boolean>()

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
            // Drain queued sentences immediately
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
        val chunkCh = Channel<ByteArray>(Channel.UNLIMITED)
        val produced = CompletableDeferred<Boolean>()
        pendingNeuralCount.incrementAndGet()

        scope.launch(Dispatchers.IO) {
            var gotAudio = false
            try {
                if (epoch.get() == itemEpoch) {
                    gotAudio = streamNeuralPcm24k(sentence, cfgSnapshot, preset, itemEpoch) { pcm ->
                        if (pcm.isNotEmpty() && epoch.get() == itemEpoch) {
                            gotAudio = true
                            chunkCh.trySend(pcm)
                        }
                    }
                }
            } finally {
                produced.complete(gotAudio)
                chunkCh.close()
            }
        }

        playbackChannel?.trySend(QueuedSentence(itemEpoch, sentence, preset, chunkCh, produced))
    }

    private fun ensurePlayerStarted() {
        if (playbackWorker?.isActive == true && playbackChannel != null) return
        val ch = Channel<QueuedSentence>(Channel.UNLIMITED)
        playbackChannel = ch
        playbackWorker = scope.launch(Dispatchers.IO) {
            for (item in ch) {
                try {
                    if (epoch.get() != item.epoch) {
                        item.chunkChannel.close()
                        continue
                    }
                    val track = getOrCreateTrack()
                    for (pcm in item.chunkChannel) {
                        if (epoch.get() != item.epoch) break
                        if (pcm.isNotEmpty() && track != null) {
                            runCatching {
                                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                                track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                            }
                        }
                    }
                    val hadAudio = item.producedAudio.await()
                    if (!hadAudio && epoch.get() == item.epoch) {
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

    private suspend fun streamNeuralPcm24k(
        text: String,
        cfg: LlmConfig,
        preset: VoicePreset,
        itemEpoch: Long,
        onChunk: (ByteArray) -> Unit
    ): Boolean {
        return when (cfg.provider) {
            LlmProvider.GEMINI -> streamGeminiPcm24k(text, cfg, preset, itemEpoch, onChunk)
            LlmProvider.OPENAI_COMPAT -> streamOpenAiPcm24k(text, cfg, preset, itemEpoch, onChunk)
            LlmProvider.ANTHROPIC,
            LlmProvider.OPENROUTER,
            LlmProvider.DEEPSEEK,
            LlmProvider.CUSTOM -> false
        }
    }

    private suspend fun streamGeminiPcm24k(
        text: String,
        cfg: LlmConfig,
        preset: VoicePreset,
        itemEpoch: Long,
        onChunk: (ByteArray) -> Unit
    ): Boolean {
        val voiceName = GeminiLiveProtocol.liveVoiceNameFor(preset)
        val keyHash = cfg.apiKey.hashCode()
        val discovered = ModelDiscoveryService.cachedModels(cfg.apiKey, cfg.baseUrl)
        if (discovered == null) {
            ModelDiscoveryService.warmUpAsync(scope, cfg.apiKey, cfg.baseUrl)
        }

        if (preferBidiByKey[keyHash] != true) {
            val cachedModel = workingRestTtsByKey[keyHash]
            val ttsCandidates = buildList {
                if (cachedModel != null) add(cachedModel)
                discovered?.ttsModels?.forEach { if (!contains(it)) add(it) }
                NeuralSpeechProtocol.FALLBACK_TTS_MODELS.forEach { if (!contains(it)) add(it) }
            }

            val restPayload = NeuralSpeechProtocol.buildGeminiRestTtsJson(text, voiceName)
            for (model in ttsCandidates) {
                if (epoch.get() != itemEpoch) return false
                // Stream audio chunks over SSE first; fall back to unary JSON if SSE emits nothing
                val streamed = streamGeminiRestTtsSse(cfg.baseUrl, model, cfg.apiKey, restPayload, itemEpoch, onChunk)
                if (streamed) {
                    workingRestTtsByKey[keyHash] = model
                    return true
                }
                val unaryEndpoint = "${cfg.baseUrl.trimEnd('/')}/$model:generateContent"
                val req = Request.Builder()
                    .url(unaryEndpoint)
                    .header("x-goog-api-key", cfg.apiKey)
                    .post(restPayload.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                val chunks = runCatching {
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use emptyList()
                        NeuralSpeechProtocol.extractGeminiRestTtsAudioChunks(resp.body?.string().orEmpty())
                    }
                }.getOrDefault(emptyList())
                if (chunks.isNotEmpty()) {
                    chunks.forEach(onChunk)
                    workingRestTtsByKey[keyHash] = model
                    return true
                }
            }
        }

        // Fast streaming WebSocket Live Audio fallback (pushes chunks immediately as generated)
        val liveCandidates = buildList {
            discovered?.liveAudioModels?.forEach { add(it) }
            GeminiLiveProtocol.FALLBACK_LIVE_MODELS.forEach { if (!contains(it)) add(it) }
        }
        for (liveModel in liveCandidates) {
            if (epoch.get() != itemEpoch) return false
            val ok = streamViaBidiWebSocket(text, cfg.apiKey, liveModel, voiceName, itemEpoch, onChunk)
            if (ok) {
                preferBidiByKey[keyHash] = true
                return true
            }
        }
        return false
    }

    private fun streamGeminiRestTtsSse(
        baseUrl: String,
        model: String,
        apiKey: String,
        restPayload: String,
        itemEpoch: Long,
        onChunk: (ByteArray) -> Unit
    ): Boolean {
        val sseEndpoint = "${baseUrl.trimEnd('/')}/$model:streamGenerateContent?alt=sse"
        val req = Request.Builder()
            .url(sseEndpoint)
            .header("x-goog-api-key", apiKey)
            .post(restPayload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return runCatching {
            var emitted = false
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val src = resp.body?.source() ?: return@use false
                while (epoch.get() == itemEpoch) {
                    val line = src.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val jsonStr = line.removePrefix("data:").trim()
                    if (jsonStr.isEmpty() || jsonStr == "[DONE]") continue
                    val chunks = NeuralSpeechProtocol.extractGeminiRestTtsAudioChunks(jsonStr)
                    for (pcm in chunks) {
                        emitted = true
                        onChunk(pcm)
                    }
                }
                emitted
            }
        }.getOrDefault(false)
    }

    private suspend fun streamViaBidiWebSocket(
        text: String,
        apiKey: String,
        model: String,
        voiceName: String,
        itemEpoch: Long,
        onChunk: (ByteArray) -> Unit
    ): Boolean = withTimeoutOrNull(12_000L) {
        suspendCancellableCoroutine { cont ->
            val emittedAny = AtomicBoolean(false)
            val completed = AtomicBoolean(false)
            val wsUrl =
                "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
            val req = Request.Builder().url(wsUrl).build()

            fun finish(success: Boolean) {
                if (completed.compareAndSet(false, true) && cont.isActive) {
                    cont.resumeWith(Result.success(success))
                }
            }

            val ws = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (epoch.get() != itemEpoch) {
                        webSocket.close(1000, "cancelled")
                        finish(false)
                        return
                    }
                    webSocket.send(NeuralSpeechProtocol.buildBidiSpeakSetupJson(model, voiceName))
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(webSocket, bytes.utf8())
                override fun onMessage(webSocket: WebSocket, textMsg: String) = handle(webSocket, textMsg)

                private fun handle(webSocket: WebSocket, raw: String) {
                    if (epoch.get() != itemEpoch) {
                        webSocket.close(1000, "cancelled")
                        finish(false)
                        return
                    }
                    for (ev in GeminiLiveProtocol.parseServerFrame(raw)) {
                        when (ev) {
                            LiveServerEvent.SetupComplete -> {
                                webSocket.send(GeminiLiveProtocol.buildTextTurnJson(text))
                            }
                            is LiveServerEvent.AudioChunk -> {
                                emittedAny.set(true)
                                onChunk(ev.pcm24k)
                            }
                            LiveServerEvent.TurnComplete -> {
                                webSocket.close(1000, "done")
                                finish(emittedAny.get())
                                return
                            }
                            is LiveServerEvent.Error -> {
                                webSocket.close(1000, "error")
                                finish(emittedAny.get())
                                return
                            }
                            else -> Unit
                        }
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    finish(emittedAny.get())
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    finish(emittedAny.get())
                }
            })

            cont.invokeOnCancellation {
                runCatching { ws.close(1000, "cancelled") }
            }
        }
    } ?: false

    private fun streamOpenAiPcm24k(
        text: String,
        cfg: LlmConfig,
        preset: VoicePreset,
        itemEpoch: Long,
        onChunk: (ByteArray) -> Unit
    ): Boolean {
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
            val ok = runCatching {
                var emitted = false
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use false
                    val stream = resp.body?.byteStream() ?: return@use false
                    val buf = ByteArray(4096)
                    while (epoch.get() == itemEpoch) {
                        val read = stream.read(buf)
                        if (read <= 0) break
                        emitted = true
                        onChunk(buf.copyOf(read))
                    }
                    emitted
                }
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }
}
