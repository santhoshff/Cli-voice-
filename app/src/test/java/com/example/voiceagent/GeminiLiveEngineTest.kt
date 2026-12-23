package com.example.voiceagent

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class GeminiLiveEngineTest {

    @Test
    fun `liveVoiceNameFor maps all six presets to distinct Gemini voices`() {
        val mapped = VoicePreset.entries.map { GeminiLiveProtocol.liveVoiceNameFor(it) }
        assertEquals(6, mapped.size)
        assertTrue(mapped.all { it.isNotBlank() })
        assertEquals(mapped.size, mapped.toSet().size)
        assertEquals("Kore", GeminiLiveProtocol.liveVoiceNameFor(VoicePreset.MEERA))
        assertEquals("Puck", GeminiLiveProtocol.liveVoiceNameFor(VoicePreset.ATLAS))
    }

    @Test
    fun `buildSetupJson builds full and minimal setup payloads`() {
        val full = JSONObject(
            GeminiLiveProtocol.buildSetupJson(
                model = "gemini-2.5-flash-native-audio-preview-12-2025",
                voiceName = "Kore",
                includeTranscriptions = true,
                includeTools = true
            )
        ).getJSONObject("setup")

        assertEquals("models/gemini-2.5-flash-native-audio-preview-12-2025", full.getString("model"))
        val gen = full.getJSONObject("generationConfig")
        assertEquals("AUDIO", gen.getJSONArray("responseModalities").getString(0))
        assertEquals(
            "Kore",
            gen.getJSONObject("speechConfig")
                .getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig")
                .getString("voiceName")
        )
        assertTrue(full.has("inputAudioTranscription"))
        assertTrue(full.has("outputAudioTranscription"))
        val declName = full.getJSONArray("tools")
            .getJSONObject(0)
            .getJSONArray("functionDeclarations")
            .getJSONObject(0)
            .getString("name")
        assertEquals("open_app", declName)

        val minimal = JSONObject(
            GeminiLiveProtocol.buildSetupJson(
                model = "models/gemini-live-2.5-flash-preview",
                voiceName = "Aoede",
                includeTranscriptions = false,
                includeTools = false
            )
        ).getJSONObject("setup")
        assertEquals("models/gemini-live-2.5-flash-preview", minimal.getString("model"))
        assertFalse(minimal.has("inputAudioTranscription"))
        assertFalse(minimal.has("outputAudioTranscription"))
        assertFalse(minimal.has("tools"))
    }

    @Test
    fun `buildAudioChunkJson encodes PCM bytes cleanly`() {
        val rawPcm = byteArrayOf(0x01, 0x02, 0x7F, -0x80, 0x10, 0x20)
        val root = JSONObject(GeminiLiveProtocol.buildAudioChunkJson(rawPcm, sampleRate = 16000))
        val chunk = root.getJSONObject("realtimeInput").getJSONArray("mediaChunks").getJSONObject(0)
        assertEquals("audio/pcm;rate=16000", chunk.getString("mimeType"))
        val decoded = Base64.getDecoder().decode(chunk.getString("data"))
        assertArrayEquals(rawPcm, decoded)
    }

    @Test
    fun `buildTextTurnJson and buildToolResponseJson serialize expected structures`() {
        val turnRoot = JSONObject(GeminiLiveProtocol.buildTextTurnJson("Vanakkam"))
        val cc = turnRoot.getJSONObject("clientContent")
        assertTrue(cc.getBoolean("turnComplete"))
        assertEquals(
            "Vanakkam",
            cc.getJSONArray("turns").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text")
        )

        val toolRoot = JSONObject(GeminiLiveProtocol.buildToolResponseJson("call-7", "open_app", "Opening Instagram."))
        val resp = toolRoot.getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
        assertEquals("call-7", resp.getString("id"))
        assertEquals("open_app", resp.getString("name"))
        assertEquals("Opening Instagram.", resp.getJSONObject("response").getString("result"))
    }

    @Test
    fun `parseServerFrame extracts setup transcripts audio non-thought text interrupted turnComplete and toolCall`() {
        val pcmSample = byteArrayOf(12, 34, -56, 78)
        val b64 = Base64.getEncoder().encodeToString(pcmSample)
        val frame = """
            {
              "setupComplete": {},
              "serverContent": {
                "interrupted": true,
                "inputTranscription": {"text": "open instagram"},
                "outputTranscription": {"text": "Sure, opening Instagram."},
                "modelTurn": {
                  "parts": [
                    {"text": "hidden chain of thought", "thought": true},
                    {"text": "Sure!"},
                    {"inlineData": {"mimeType": "audio/pcm;rate=24000", "data": "$b64"}}
                  ]
                },
                "turnComplete": true
              },
              "toolCall": {
                "functionCalls": [
                  {"id": "fc-1", "name": "open_app", "args": {"app_name": "Instagram"}}
                ]
              }
            }
        """.trimIndent()

        val events = GeminiLiveProtocol.parseServerFrame(frame)
        assertTrue(events.any { it is LiveServerEvent.SetupComplete })
        assertTrue(events.any { it is LiveServerEvent.Interrupted })
        assertEquals(
            "open instagram",
            events.filterIsInstance<LiveServerEvent.InputTranscript>().single().text
        )
        assertEquals(
            "Sure, opening Instagram.",
            events.filterIsInstance<LiveServerEvent.OutputTranscript>().single().text
        )
        val texts = events.filterIsInstance<LiveServerEvent.TextDelta>().map { it.text }
        assertEquals(listOf("Sure!"), texts)
        val audio = events.filterIsInstance<LiveServerEvent.AudioChunk>().single()
        assertArrayEquals(pcmSample, audio.pcm24k)
        assertTrue(events.any { it is LiveServerEvent.TurnComplete })
        val tool = events.filterIsInstance<LiveServerEvent.OpenAppToolCall>().single()
        assertEquals("fc-1", tool.callId)
        assertEquals("Instagram", tool.appName)

        assertTrue(GeminiLiveProtocol.parseServerFrame("not-json").isEmpty())

        val errEvents = GeminiLiveProtocol.parseServerFrame("""{"error":{"code":400,"message":"Unsupported field"}}""")
        assertEquals("Unsupported field", errEvents.filterIsInstance<LiveServerEvent.Error>().single().message)
    }

    @Test
    fun `computePcm16Rms handles empty silence and signal amplitudes`() {
        assertEquals(0f, GeminiLiveProtocol.computePcm16Rms(byteArrayOf()), 0.0001f)
        assertEquals(0f, GeminiLiveProtocol.computePcm16Rms(ByteArray(32)), 0.0001f)

        // Two loud PCM16 samples (~0.5 full scale)
        val loud = byteArrayOf(0x00, 0x40, 0x00, 0x40)
        val rms = GeminiLiveProtocol.computePcm16Rms(loud)
        assertTrue("Expected positive clamped rms, got $rms", rms in 0.1f..0.25f)
    }

    @Test
    fun `ModelDiscoveryService parses and prioritizes native-audio live and flash-lite text models`() {
        val payload = """
            {
              "models": [
                {"name": "models/gemini-2.5-flash-tts", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-2.5-pro", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-3.5-flash", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-3.5-flash-lite", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-2.0-flash-live-001", "supportedGenerationMethods": ["bidiGenerateContent"]},
                {"name": "models/gemini-2.5-flash-native-audio-preview-12-2025", "supportedGenerationMethods": ["bidiGenerateContent"]}
              ]
            }
        """.trimIndent()

        val parsed = ModelDiscoveryService.parseModelsResponse(payload)
        assertEquals(
            "gemini-2.5-flash-native-audio-preview-12-2025",
            parsed.liveAudioModels.firstOrNull()
        )
        assertEquals("gemini-3.5-flash-lite", parsed.textModels.firstOrNull())
        assertFalse(parsed.textModels.any { it.contains("tts") })
        assertFalse(parsed.textModels.any { it.contains("pro") })
    }

    @Test
    fun `ModelDiscoveryService discoverModels fetches via HTTP and reports errors`() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"models":[{"name":"models/gemini-3.5-flash-lite","supportedGenerationMethods":["generateContent"]},{"name":"models/gemini-2.5-flash-native-audio-preview-12-2025","supportedGenerationMethods":["bidiGenerateContent"]}]}""")
            )
            server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":{"message":"Not found"}}"""))

            val ok = ModelDiscoveryService.discoverModels(
                apiKey = "test-key",
                baseUrl = server.url("/v1beta/models").toString(),
                client = OkHttpClient()
            )
            assertTrue(ok.isSuccess)
            assertEquals("gemini-3.5-flash-lite", ok.getOrThrow().bestTextModel)
            assertEquals("gemini-2.5-flash-native-audio-preview-12-2025", ok.getOrThrow().bestLiveModel)

            val fail = ModelDiscoveryService.discoverModels(
                apiKey = "test-key",
                baseUrl = server.url("/v1beta/models").toString(),
                client = OkHttpClient()
            )
            assertTrue(fail.isFailure)
            assertTrue(fail.exceptionOrNull()?.message?.contains("HTTP 404") == true)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `GeminiSseModelGateway streams SSE tokens with history and throws clear 404 error`() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val sseBody = """
                data: {"candidates":[{"content":{"parts":[{"text":"Hello "}]}}]}

                data: {"candidates":[{"content":{"parts":[{"text":"Sandy!"}]}}]}

                data: [DONE]
            """.trimIndent() + "\n"
            server.enqueue(MockResponse().setResponseCode(200).setBody(sseBody))
            server.enqueue(
                MockResponse()
                    .setResponseCode(404)
                    .setBody("""{"error":{"message":"models/old is deprecated"}}""")
            )

            val gateway = GeminiSseModelGateway(
                model = "gemini-3.5-flash-lite",
                apiKeyProvider = { "gem-key" },
                baseUrl = server.url("/v1beta/models").toString(),
                client = OkHttpClient()
            )

            val tokens = gateway.streamResponse(
                prompt = "How are you?",
                history = listOf(
                    ChatTurn("user", "Hi"),
                    ChatTurn("model", "Hey there!")
                )
            ).toList()
            assertEquals(listOf("Hello ", "Sandy!"), tokens)

            val req = server.takeRequest()
            assertEquals("gem-key", req.getHeader("x-goog-api-key"))
            val bodyJson = JSONObject(req.body.readUtf8())
            assertTrue(bodyJson.has("systemInstruction"))
            val contents = bodyJson.getJSONArray("contents")
            assertEquals(3, contents.length())
            assertEquals("user", contents.getJSONObject(0).getString("role"))
            assertEquals("model", contents.getJSONObject(1).getString("role"))
            assertEquals("How are you?", contents.getJSONObject(2).getJSONArray("parts").getJSONObject(0).getString("text"))

            var caught: Throwable? = null
            try {
                gateway.streamResponse("fail").toList()
            } catch (t: Throwable) {
                caught = t
            }
            assertEquals("HTTP 404: models/old is deprecated", caught?.message)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `OpenAiCompatSseModelGateway streams SSE deltas and maps history roles`() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val sseBody = """
                data: {"choices":[{"delta":{"content":"Vanakkam "}}]}

                data: {"choices":[{"delta":{"content":"nanba"}}]}

                data: [DONE]
            """.trimIndent() + "\n"
            server.enqueue(MockResponse().setResponseCode(200).setBody(sseBody))

            val gateway = OpenAiCompatSseModelGateway(
                model = "gpt-4o-mini",
                apiKeyProvider = { "sk-test" },
                baseUrl = server.url("/v1").toString(),
                client = OkHttpClient()
            )

            val tokens = gateway.streamResponse(
                prompt = "Tell me a fact",
                history = listOf(ChatTurn("user", "Hi"), ChatTurn("model", "Hello"))
            ).toList()
            assertEquals(listOf("Vanakkam ", "nanba"), tokens)

            val req = server.takeRequest()
            assertEquals("Bearer sk-test", req.getHeader("Authorization"))
            val messages = JSONObject(req.body.readUtf8()).getJSONArray("messages")
            assertEquals("system", messages.getJSONObject(0).getString("role"))
            assertEquals("assistant", messages.getJSONObject(2).getString("role"))
            assertEquals("Tell me a fact", messages.getJSONObject(3).getString("content"))
        } finally {
            server.shutdown()
        }
    }
}
