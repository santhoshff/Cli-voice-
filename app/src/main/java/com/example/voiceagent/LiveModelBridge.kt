package com.example.voiceagent

import android.Manifest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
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
 * Captures live microphone PCM frames and feeds normalized RMS (`0f..0.25f`) into [ReactiveAgentController]
 * so the ThoughtOrb wave and halo react directly to your voice.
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
