package com.example.voiceagent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import android.speech.tts.Voice
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import kotlin.math.sqrt

private const val VOICE_SYSTEM_PROMPT =
    "You are Luna AI, a warm, natural voice companion on Android. " +
        "Sound like a real human speaking aloud — use contractions, relaxed phrasing, and natural punctuation, with NO markdown, asterisks, bullet points, or emojis. " +
        "Keep answers concise (1 to 2 short sentences unless asked for detail) and match the user's language (natural English or casual everyday spoken Tamil/Tanglish, never formal literary Tamil)."

enum class VoicePreset(
    val displayName: String,
    val genderLabel: String,
    val isFemale: Boolean,
    val pitch: Float,
    val speechRate: Float,
    val sampleLine: String
) {
    NOVA("Nova", "Female • Warm", true, 1.03f, 1.00f, "Hey Sandy, I'm Nova — ready whenever you are."),
    ARIA("Aria", "Female • Bright", true, 1.08f, 1.03f, "Hey there, I'm Aria! What are we building today?"),
    MEERA("Meera", "Female • Calm", true, 1.00f, 0.96f, "Hi Sandy, I'm Meera. I'm listening."),
    ORION("Orion", "Male • Deep", false, 0.92f, 0.97f, "Hey Sandy, Orion here — let's get right to it."),
    ATLAS("Atlas", "Male • Crisp", false, 0.97f, 1.02f, "Hi Sandy, I'm Atlas, good to talk with you."),
    KAVIN("Kavin", "Male • Calm", false, 0.94f, 0.95f, "Hey Sandy, I'm Kavin — tell me what you need.")
}

enum class LlmProvider(
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val suggestedModels: List<String> = listOf(defaultModel)
) {
    GEMINI(
        displayName = "Gemini",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta/models",
        defaultModel = "gemini-2.5-flash-lite",
        suggestedModels = listOf("gemini-2.5-flash-lite", "gemini-2.5-flash", "gemini-3.5-flash-lite", "gemini-3.5-flash")
    ),
    OPENAI_COMPAT(
        displayName = "OpenAI",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini",
        suggestedModels = listOf("gpt-4o-mini", "gpt-4.1-mini", "gpt-4o")
    ),
    ANTHROPIC(
        displayName = "Claude",
        defaultBaseUrl = "https://api.anthropic.com/v1",
        defaultModel = "claude-sonnet-4-5",
        suggestedModels = listOf("claude-sonnet-4-5", "claude-3-7-sonnet-latest", "claude-3-5-haiku-latest")
    ),
    OPENROUTER(
        displayName = "OpenRouter",
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "openai/gpt-4o-mini",
        suggestedModels = listOf("openai/gpt-4o-mini", "anthropic/claude-3.5-sonnet", "qwen/qwen3.5-plus")
    ),
    DEEPSEEK(
        displayName = "DeepSeek",
        defaultBaseUrl = "https://api.deepseek.com/v1",
        defaultModel = "deepseek-chat",
        suggestedModels = listOf("deepseek-chat", "deepseek-reasoner")
    ),
    CUSTOM(
        displayName = "Custom",
        defaultBaseUrl = "http://127.0.0.1:11434/v1",
        defaultModel = "qwen2.5:7b",
        suggestedModels = listOf("qwen2.5:7b", "qwen3.5:4b", "llama3.2")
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
 * so the installed APK can connect to Gemini, Claude, OpenAI, OpenRouter, DeepSeek, or local servers without rebuilding.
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
        val effectiveKey = savedKey.ifBlank { if (provider == LlmProvider.GEMINI) buildTimeGeminiKey else "" }
        val model = prefs.getString("model", provider.defaultModel)?.ifBlank { provider.defaultModel } ?: provider.defaultModel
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
 * Dynamically routes prompts to Gemini, Anthropic Claude, or OpenAI-compatible SSE endpoints based on [LlmSettingsStore].
 */
class ConfigurableModelGateway(
    private val settings: LlmSettingsStore
) : StreamingModelGateway {

    override fun streamResponse(prompt: String, history: List<ChatTurn>): Flow<String> {
        val cfg = settings.config.value
        val isCustomLocal = cfg.provider == LlmProvider.CUSTOM ||
            (cfg.provider == LlmProvider.OPENAI_COMPAT && cfg.baseUrl != LlmProvider.OPENAI_COMPAT.defaultBaseUrl)

        if (cfg.apiKey.isBlank() && !isCustomLocal) {
            return flow {
                val msg = "No API key set yet. Tap the app logo at the top-left to connect Gemini, Claude, OpenAI, OpenRouter, or a local server."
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
            ).streamResponse(prompt, history)

            LlmProvider.ANTHROPIC -> AnthropicSseModelGateway(
                model = cfg.model,
                apiKeyProvider = { settings.config.value.apiKey },
                baseUrl = cfg.baseUrl
            ).streamResponse(prompt, history)

            LlmProvider.OPENAI_COMPAT,
            LlmProvider.OPENROUTER,
            LlmProvider.DEEPSEEK,
            LlmProvider.CUSTOM -> OpenAiCompatSseModelGateway(
                model = cfg.model,
                apiKeyProvider = { settings.config.value.apiKey },
                baseUrl = cfg.baseUrl
            ).streamResponse(prompt, history)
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
 * Streams live text deltas from a Gemini `streamGenerateContent?alt=sse` endpoint with system prompt + history.
 */
class GeminiSseModelGateway(
    private val model: String = "gemini-2.5-flash-lite",
    private val apiKeyProvider: () -> String,
    private val baseUrl: String = "https://generativelanguage.googleapis.com/v1beta/models",
    private val client: OkHttpClient = SharedHttp.client
) : StreamingModelGateway {

    override fun streamResponse(prompt: String, history: List<ChatTurn>): Flow<String> = flow {
        val contents = JSONArray()
        history.forEach { turn ->
            contents.put(
                JSONObject()
                    .put("role", if (turn.role == "model") "model" else "user")
                    .put("parts", JSONArray().put(JSONObject().put("text", turn.text)))
            )
        }
        contents.put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", prompt)))
        )

        fun buildPayload(disableThinking: Boolean): JSONObject {
            val genCfg = JSONObject().put("maxOutputTokens", 300)
            if (disableThinking) {
                genCfg.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            }
            return JSONObject()
                .put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", VOICE_SYSTEM_PROMPT)))
                )
                .put("contents", contents)
                .put("generationConfig", genCfg)
        }

        val apiKey = apiKeyProvider()
        val isGoogleCloud = baseUrl.contains("googleapis.com", ignoreCase = true)
        val cacheKey = "${baseUrl.trimEnd('/')}:${apiKey.hashCode()}:$model"

        fun executeCall(targetModel: String, disableThinking: Boolean): okhttp3.Response {
            val endpoint = "${baseUrl.trimEnd('/')}/$targetModel:streamGenerateContent?alt=sse"
            val request = Request.Builder()
                .url(endpoint)
                .header("x-goog-api-key", apiKey)
                .post(buildPayload(disableThinking).toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            return client.newCall(request).execute()
        }

        val candidates = linkedSetOf<String>()
        if (isGoogleCloud) {
            resolvedTextModels[cacheKey]?.let { candidates += it }
        }
        candidates += model
        if (isGoogleCloud) {
            ModelDiscoveryService.cachedModels(apiKey, baseUrl)?.textModels?.forEach { candidates += it }
            candidates += "gemini-2.5-flash-lite"
            candidates += "gemini-2.5-flash"
            candidates += "gemini-2.0-flash"
        }

        var okResponse: okhttp3.Response? = null
        var lastErrorMsg = "HTTP 404"
        for (candidateModel in candidates) {
            var response = executeCall(candidateModel, disableThinking = !unsupportedThinkingModels.contains(candidateModel))
            if (!response.isSuccessful && response.code == 400) {
                val errBody = response.body?.string()
                response.close()
                if (errBody?.contains("thinking", ignoreCase = true) == true) {
                    unsupportedThinkingModels[candidateModel] = true
                    response = executeCall(candidateModel, disableThinking = false)
                } else {
                    lastErrorMsg = extractApiErrorMessage(400, errBody)
                    if (isGoogleCloud && (errBody?.contains("not found", ignoreCase = true) == true || errBody?.contains("not supported", ignoreCase = true) == true)) {
                        continue
                    }
                    throw IllegalStateException(lastErrorMsg)
                }
            }
            if (response.isSuccessful) {
                if (isGoogleCloud) resolvedTextModels[cacheKey] = candidateModel
                okResponse = response
                break
            } else {
                val errBody = response.body?.string()
                val code = response.code
                response.close()
                lastErrorMsg = extractApiErrorMessage(code, errBody)
                if (isGoogleCloud && code == 404) {
                    continue
                }
                throw IllegalStateException(lastErrorMsg)
            }
        }

        val finalResp = okResponse ?: throw IllegalStateException(lastErrorMsg)
        finalResp.use { okResp ->
            val source = okResp.body?.source() ?: return@use
            while (currentCoroutineContext().isActive) {
                val line = source.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val jsonStr = line.removePrefix("data:").trim()
                if (jsonStr.isEmpty() || jsonStr == "[DONE]") continue

                val root = JSONObject(jsonStr)
                val candArr = root.optJSONArray("candidates") ?: continue
                val first = candArr.optJSONObject(0) ?: continue
                val parts = first.optJSONObject("content")?.optJSONArray("parts") ?: continue
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    if (part.optBoolean("thought", false)) continue
                    val delta = part.optString("text")
                    if (delta.isNotEmpty()) emit(delta)
                }
            }
        }
    }.flowOn(Dispatchers.IO)

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val unsupportedThinkingModels = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        val resolvedTextModels = java.util.concurrent.ConcurrentHashMap<String, String>()
    }
}

/**
 * Streams live text deltas from any OpenAI-compatible `/chat/completions` SSE endpoint.
 */
class OpenAiCompatSseModelGateway(
    private val model: String,
    private val apiKeyProvider: () -> String,
    private val baseUrl: String,
    private val client: OkHttpClient = SharedHttp.client
) : StreamingModelGateway {

    override fun streamResponse(prompt: String, history: List<ChatTurn>): Flow<String> = flow {
        val cleanBase = baseUrl.trimEnd('/')
        val endpoint = if (cleanBase.endsWith("/chat/completions")) cleanBase else "$cleanBase/chat/completions"

        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", VOICE_SYSTEM_PROMPT))
        history.forEach { turn ->
            messages.put(
                JSONObject()
                    .put("role", if (turn.role == "model") "assistant" else "user")
                    .put("content", turn.text)
            )
        }
        messages.put(JSONObject().put("role", "user").put("content", prompt))

        val payload = JSONObject()
            .put("model", model)
            .put("stream", true)
            .put("messages", messages)

        val builder = Request.Builder()
            .url(endpoint)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
        val key = apiKeyProvider()
        if (key.isNotBlank()) builder.header("Authorization", "Bearer $key")

        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                val err = response.body?.string()
                throw IllegalStateException(extractApiErrorMessage(response.code, err))
            }

            val source = response.body?.source() ?: return@use
            while (currentCoroutineContext().isActive) {
                val line = source.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val jsonStr = line.removePrefix("data:").trim()
                if (jsonStr.isEmpty() || jsonStr == "[DONE]") continue

                val root = JSONObject(jsonStr)
                val choices = root.optJSONArray("choices") ?: continue
                val delta = choices.optJSONObject(0)?.optJSONObject("delta")?.optString("content").orEmpty()
                if (delta.isNotEmpty()) emit(delta)
            }
        }
    }.flowOn(Dispatchers.IO)

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

/**
 * Streams live text deltas from Anthropic's `/messages` SSE API (`x-api-key` + `anthropic-version`).
 */
class AnthropicSseModelGateway(
    private val model: String,
    private val apiKeyProvider: () -> String,
    private val baseUrl: String = LlmProvider.ANTHROPIC.defaultBaseUrl,
    private val client: OkHttpClient = SharedHttp.client
) : StreamingModelGateway {

    override fun streamResponse(prompt: String, history: List<ChatTurn>): Flow<String> = flow {
        val cleanBase = baseUrl.trimEnd('/')
        val endpoint = if (cleanBase.endsWith("/messages")) cleanBase else "$cleanBase/messages"

        val messages = JSONArray()
        history.forEach { turn ->
            messages.put(
                JSONObject()
                    .put("role", if (turn.role == "model") "assistant" else "user")
                    .put("content", turn.text)
            )
        }
        messages.put(JSONObject().put("role", "user").put("content", prompt))

        val payload = JSONObject()
            .put("model", model)
            .put("max_tokens", 1024)
            .put("system", VOICE_SYSTEM_PROMPT)
            .put("stream", true)
            .put("messages", messages)

        val request = Request.Builder()
            .url(endpoint)
            .header("x-api-key", apiKeyProvider())
            .header("anthropic-version", "2023-06-01")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val err = response.body?.string()
                throw IllegalStateException(extractApiErrorMessage(response.code, err))
            }

            val source = response.body?.source() ?: return@use
            while (currentCoroutineContext().isActive) {
                val line = source.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val jsonStr = line.removePrefix("data:").trim()
                if (jsonStr.isEmpty()) continue
                val root = runCatching { JSONObject(jsonStr) }.getOrNull() ?: continue
                if (root.optString("type") == "content_block_delta") {
                    val delta = root.optJSONObject("delta")?.optString("text").orEmpty()
                    if (delta.isNotEmpty()) emit(delta)
                }
            }
        }
    }.flowOn(Dispatchers.IO)

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

/**
 * Single-turn completion client (supports optional JPEG base64 screenshots) for device-control
 * planning and email draft generation across Gemini, Claude, OpenAI, OpenRouter, DeepSeek, and Custom servers.
 */
object MultimodalPlannerClient {
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val unsupportedPlannerThinking = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val resolvedPlannerModels = java.util.concurrent.ConcurrentHashMap<String, String>()

    suspend fun requestCompletion(
        config: LlmConfig,
        systemPrompt: String,
        userPrompt: String,
        screenshotJpegBase64: String? = null,
        maxTokens: Int = 1024,
        client: OkHttpClient = SharedHttp.client
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val isLocalNoKey = config.provider == LlmProvider.CUSTOM ||
                (config.provider == LlmProvider.OPENAI_COMPAT && config.baseUrl != LlmProvider.OPENAI_COMPAT.defaultBaseUrl)
            if (config.apiKey.isBlank() && !isLocalNoKey) {
                error("API key is not configured yet.")
            }

            when (config.provider) {
                LlmProvider.GEMINI -> callGemini(config, systemPrompt, userPrompt, screenshotJpegBase64, maxTokens, client)
                LlmProvider.ANTHROPIC -> callAnthropic(config, systemPrompt, userPrompt, screenshotJpegBase64, maxTokens, client)
                LlmProvider.OPENAI_COMPAT,
                LlmProvider.OPENROUTER,
                LlmProvider.DEEPSEEK,
                LlmProvider.CUSTOM -> callOpenAiCompat(config, systemPrompt, userPrompt, screenshotJpegBase64, maxTokens, client)
            }
        }
    }

    private fun callGemini(
        config: LlmConfig,
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64: String?,
        maxTokens: Int,
        client: OkHttpClient
    ): String {
        val parts = JSONArray().put(JSONObject().put("text", userPrompt))
        if (!screenshotBase64.isNullOrBlank()) {
            parts.put(
                JSONObject().put(
                    "inlineData",
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", screenshotBase64)
                )
            )
        }
        fun buildPayload(disableThinking: Boolean): JSONObject {
            val genCfg = JSONObject().put("maxOutputTokens", maxTokens).put("temperature", 0.2)
            if (disableThinking) {
                genCfg.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            }
            return JSONObject()
                .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
                .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
                .put("generationConfig", genCfg)
        }

        fun runCall(targetModel: String, disableThinking: Boolean): okhttp3.Response {
            val endpoint = "${config.baseUrl.trimEnd('/')}/$targetModel:generateContent"
            val req = Request.Builder()
                .url(endpoint)
                .header("x-goog-api-key", config.apiKey)
                .post(buildPayload(disableThinking).toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            return client.newCall(req).execute()
        }

        val cacheKey = "${config.baseUrl.trimEnd('/')}:${config.apiKey.hashCode()}:${config.model}"
        val candidates = linkedSetOf<String>()
        resolvedPlannerModels[cacheKey]?.let { candidates += it }
        candidates += config.model
        ModelDiscoveryService.cachedModels(config.apiKey, config.baseUrl)?.textModels?.forEach { candidates += it }
        candidates += "gemini-2.5-flash"
        candidates += "gemini-2.5-flash-lite"
        candidates += "gemini-2.0-flash"

        var lastErrorMsg = "Gemini planner call failed."
        for (targetModel in candidates) {
            var resp = runCall(targetModel, disableThinking = !unsupportedPlannerThinking.contains(targetModel))
            if (!resp.isSuccessful && resp.code == 400) {
                val errBody = resp.body?.string().orEmpty()
                resp.close()
                if (errBody.contains("thinking", ignoreCase = true)) {
                    unsupportedPlannerThinking[targetModel] = true
                    resp = runCall(targetModel, disableThinking = false)
                } else {
                    lastErrorMsg = extractApiErrorMessage(400, errBody)
                    if (errBody.contains("not found", ignoreCase = true) || errBody.contains("not supported", ignoreCase = true)) {
                        continue
                    }
                    error(lastErrorMsg)
                }
            }

            if (resp.isSuccessful) {
                val raw = resp.use { it.body?.string().orEmpty() }
                resolvedPlannerModels[cacheKey] = targetModel
                val root = JSONObject(raw)
                val cand = root.optJSONArray("candidates")?.optJSONObject(0) ?: error("No candidate returned.")
                val resParts = cand.optJSONObject("content")?.optJSONArray("parts") ?: error("Empty model response.")
                return buildString {
                    for (i in 0 until resParts.length()) {
                        val p = resParts.optJSONObject(i) ?: continue
                        if (!p.optBoolean("thought", false)) {
                            append(p.optString("text"))
                        }
                    }
                }.trim()
            } else {
                val code = resp.code
                val raw = resp.use { it.body?.string().orEmpty() }
                lastErrorMsg = extractApiErrorMessage(code, raw)
                if (code == 404) continue
                error(lastErrorMsg)
            }
        }
        error(lastErrorMsg)
    }

    private fun callAnthropic(
        config: LlmConfig,
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64: String?,
        maxTokens: Int,
        client: OkHttpClient
    ): String {
        val cleanBase = config.baseUrl.trimEnd('/')
        val endpoint = if (cleanBase.endsWith("/messages")) cleanBase else "$cleanBase/messages"
        val contentArr = JSONArray()
        if (!screenshotBase64.isNullOrBlank()) {
            contentArr.put(
                JSONObject()
                    .put("type", "image")
                    .put(
                        "source",
                        JSONObject()
                            .put("type", "base64")
                            .put("media_type", "image/jpeg")
                            .put("data", screenshotBase64)
                    )
            )
        }
        contentArr.put(JSONObject().put("type", "text").put("text", userPrompt))

        val payload = JSONObject()
            .put("model", config.model)
            .put("max_tokens", maxTokens)
            .put("temperature", 0.2)
            .put("system", systemPrompt)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", contentArr)))

        val req = Request.Builder()
            .url(endpoint)
            .header("x-api-key", config.apiKey)
            .header("anthropic-version", "2023-06-01")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error(extractApiErrorMessage(resp.code, raw))
            val blocks = JSONObject(raw).optJSONArray("content") ?: error("Empty Claude response.")
            return buildString {
                for (i in 0 until blocks.length()) {
                    val b = blocks.optJSONObject(i) ?: continue
                    if (b.optString("type") == "text") append(b.optString("text"))
                }
            }.trim()
        }
    }

    private fun callOpenAiCompat(
        config: LlmConfig,
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64: String?,
        maxTokens: Int,
        client: OkHttpClient
    ): String {
        val cleanBase = config.baseUrl.trimEnd('/')
        val endpoint = if (cleanBase.endsWith("/chat/completions")) cleanBase else "$cleanBase/chat/completions"

        val userContent: Any = if (screenshotBase64.isNullOrBlank()) {
            userPrompt
        } else {
            JSONArray()
                .put(JSONObject().put("type", "text").put("text", userPrompt))
                .put(
                    JSONObject()
                        .put("type", "image_url")
                        .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$screenshotBase64"))
                )
        }

        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", userContent))

        val payload = JSONObject()
            .put("model", config.model)
            .put("stream", false)
            .put("temperature", 0.2)
            .put("max_tokens", maxTokens)
            .put("messages", messages)

        val builder = Request.Builder()
            .url(endpoint)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
        if (config.apiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer ${config.apiKey}")
        }

        client.newCall(builder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error(extractApiErrorMessage(resp.code, raw))
            val choices = JSONObject(raw).optJSONArray("choices") ?: error("Empty choices in response.")
            return choices.optJSONObject(0)?.optJSONObject("message")?.optString("content").orEmpty().trim()
        }
    }

    suspend fun requestEmailDraft(config: LlmConfig, prompt: String): Result<Pair<String, String>> {
        val system = "Write a clear, natural email draft matching the user's request. Return ONLY JSON: {\"subject\":\"...\",\"body\":\"...\"} with no extra commentary."
        return requestCompletion(config, system, prompt, screenshotJpegBase64 = null, maxTokens = 700).mapCatching { raw ->
            val json = DeviceAgentProtocol.extractJsonObject(raw) ?: error("Invalid draft format")
            val obj = JSONObject(json)
            val subj = obj.optString("subject").trim().ifBlank { "Draft" }
            val body = obj.optString("body").trim().ifBlank { raw }
            subj to body
        }
    }
}

/**
 * Sentence-chunked natural TTS: strips markdown symbols, prefers high-quality neural voices,
 * and speaks full sentences smoothly instead of choppy comma fragments.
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
    private var spokenFirstClause = false
    private var pendingPreview: VoicePreset? = null

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        if (status == TextToSpeech.SUCCESS) {
            mainHandler.post {
                ready = true
                runCatching { tts.language = Locale.getDefault() }
                runCatching {
                    tts.setAudioAttributes(
                        android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                }
                applyPreset(activePreset)
                pendingPreview?.let { preview ->
                    pendingPreview = null
                    previewVoice(preview)
                }
            }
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
        if (!ready) {
            pendingPreview = preset
            return
        }
        val id = UUID.randomUUID().toString()
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f) }
        tts.speak(preset.sampleLine, TextToSpeech.QUEUE_FLUSH, params, id)
    }

    @Synchronized
    fun previewOnlySentence(text: String, preset: VoicePreset) {
        if (!ready || text.isBlank()) return
        setVoicePreset(preset)
        streamEnded = false
        val id = UUID.randomUUID().toString()
        lastQueuedId = id
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f) }
        tts.speak(text, TextToSpeech.QUEUE_ADD, params, id)
    }

    private fun applyPreset(preset: VoicePreset) {
        tts.setPitch(preset.pitch)
        tts.setSpeechRate(preset.speechRate)
        runCatching {
            val lang = Locale.getDefault().language
            val voices = tts.voices
                ?.filter { it.locale.language == lang || it.locale.language == "en" }
                ?.sortedWith(
                    compareByDescending<Voice> { it.quality }
                        .thenBy { it.isNetworkConnectionRequired }
                        .thenBy { it.name }
                )
                .orEmpty()
            if (voices.isNotEmpty()) {
                val genderTag = if (preset.isFemale) "female" else "male"
                val gendered = voices.filter { v ->
                    v.name.contains(genderTag, ignoreCase = true) ||
                        v.features.any { f -> f.contains(genderTag, ignoreCase = true) }
                }
                val pool = if (gendered.isNotEmpty()) gendered else voices
                tts.voice = pool[preset.ordinal % pool.size]
            }
        }
    }

    @Synchronized
    override fun onToken(token: String) {
        streamEnded = false
        buffer.append(token)
        val text = buffer.toString()
        val splitIdx = findSentenceBoundary(text)
        if (splitIdx >= 0) {
            val sentence = cleanForSpeech(text.substring(0, splitIdx + 1))
            buffer.delete(0, splitIdx + 1)
            if (sentence.isNotEmpty()) {
                spokenFirstClause = true
                speakClause(sentence)
            }
        }
    }

    @Synchronized
    override fun finishStream() {
        streamEnded = true
        val remaining = cleanForSpeech(buffer.toString())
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
        spokenFirstClause = false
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
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f) }
        tts.speak(clause, TextToSpeech.QUEUE_ADD, params, id)
    }

    private fun findSentenceBoundary(text: String): Int {
        for (i in text.indices) {
            val ch = text[i]
            if (ch == '.' || ch == '!' || ch == '?' || ch == '\n') {
                if (ch != '.' || i == text.lastIndex || text[i + 1].isWhitespace()) {
                    return i
                }
            } else if (!spokenFirstClause && i >= 24 && (ch == ',' || ch == ';' || ch == ':')) {
                return i
            }
        }
        val cap = if (spokenFirstClause) 120 else 48
        return if (text.length >= cap) text.lastIndexOf(' ') else -1
    }

    private fun cleanForSpeech(raw: String): String =
        raw.replace(Regex("[*_`#~]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
}

/**
 * Streaming Android [SpeechRecognizer] bridge with fast silence endpointing,
 * partial-transcript fallback (when OEMs drop final `onResults`), and single-result session guard.
 */
class AndroidSpeechRecognizerBridge(
    private val context: Context,
    private val controller: ReactiveAgentController,
    private val onListeningEnded: (hadResult: Boolean, errorCode: Int?) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var active = false
    private var sessionDelivered = false
    private var lastPartialText = ""

    fun startListening() {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                controller.setDictating(false)
                onListeningEnded(false, SpeechRecognizer.ERROR_CLIENT)
                return@post
            }
            stopInternal()
            val sr = SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
            recognizer = sr
            active = true
            sessionDelivered = false
            lastPartialText = ""
            controller.setDictating(true)

            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onRmsChanged(rmsdB: Float) {
                    if (!active || sessionDelivered) return
                    val gated = ((rmsdB - 1.5f) / 10.5f).coerceIn(0f, 1f) * 0.25f
                    controller.emit(
                        AgentEvent.VoiceFrame(
                            isSpeaking = gated > 0.04f,
                            rms = gated
                        )
                    )
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (!active || sessionDelivered) return
                    val text = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                        .trim()
                    if (text.isNotEmpty()) {
                        lastPartialText = text
                        controller.emit(AgentEvent.UserUtterance(transcript = text, isFinal = false))
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (sessionDelivered) return
                    sessionDelivered = true
                    val finalText = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                        .trim()
                    val text = finalText.ifBlank { lastPartialText }
                    stopInternal()
                    if (text.isNotBlank()) {
                        controller.submitVoiceOrText(text)
                        onListeningEnded(true, null)
                    } else {
                        onListeningEnded(false, SpeechRecognizer.ERROR_NO_MATCH)
                    }
                }

                override fun onError(error: Int) {
                    if (sessionDelivered) return
                    sessionDelivered = true
                    val recovered = lastPartialText.trim()
                    val canPromotePartial = recovered.isNotEmpty() && (
                        error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                        )
                    stopInternal()
                    if (canPromotePartial) {
                        controller.submitVoiceOrText(recovered)
                        onListeningEnded(true, null)
                    } else {
                        onListeningEnded(false, error)
                    }
                }

                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 160L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 280L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 380L)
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
        active = false
        lastPartialText = ""
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        controller.setDictating(false)
    }
}

/**
 * Resolves spoken app-launch requests like "open Instagram" or "open YouTube" against installed launcher apps.
 */
object AndroidAppLauncher {
    fun tryHandleOpenCommand(context: Context, utterance: String): String? {
        val trimmed = utterance.trim()
        val match = Regex("^(?:please\\s+)?open\\s+(?:the\\s+)?(.+?)(?:\\s+app)?[.!?]*$", RegexOption.IGNORE_CASE)
            .find(trimmed) ?: return null
        val target = match.groupValues[1].trim().lowercase()
        if (target.isEmpty()) return null

        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = runCatching {
            pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        }.getOrDefault(emptyList())

        val matched = apps.firstOrNull { info ->
            info.loadLabel(pm).toString().trim().lowercase() == target
        } ?: apps.firstOrNull { info ->
            info.loadLabel(pm).toString().trim().lowercase().startsWith(target)
        } ?: apps.firstOrNull { info ->
            val label = info.loadLabel(pm).toString().lowercase()
            label.contains(target) || info.activityInfo.packageName.lowercase().contains(target)
        } ?: return null

        val pkg = matched.activityInfo.packageName
        val launchIntent = pm.getLaunchIntentForPackage(pkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return null

        return runCatching {
            context.startActivity(launchIntent)
            val appName = matched.loadLabel(pm).toString()
            "Opening $appName."
        }.getOrNull()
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
