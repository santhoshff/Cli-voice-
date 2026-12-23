package com.example.voiceagent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class NeuralVoiceEngineTest {

    @Test
    fun `openAiVoiceFor maps all six presets to distinct OpenAI neural voices`() {
        val voices = VoicePreset.entries.map { NeuralSpeechProtocol.openAiVoiceFor(it) }
        assertEquals(6, voices.size)
        assertTrue(voices.all { it.isNotBlank() })
        assertEquals(voices.size, voices.toSet().size)
        assertEquals("nova", NeuralSpeechProtocol.openAiVoiceFor(VoicePreset.NOVA))
        assertEquals("onyx", NeuralSpeechProtocol.openAiVoiceFor(VoicePreset.ORION))
    }

    @Test
    fun `buildGeminiRestTtsJson and extractGeminiRestTtsAudioChunks round-trip PCM audio`() {
        val payload = JSONObject(
            NeuralSpeechProtocol.buildGeminiRestTtsJson(
                text = "Hey Sandy, your build is ready.",
                voiceName = "Aoede"
            )
        )
        val gen = payload.getJSONObject("generationConfig")
        assertEquals("AUDIO", gen.getJSONArray("responseModalities").getString(0))
        assertEquals(
            "Aoede",
            gen.getJSONObject("speechConfig")
                .getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig")
                .getString("voiceName")
        )
        val promptText = payload.getJSONArray("contents")
            .getJSONObject(0)
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
        assertTrue(promptText.contains("Hey Sandy, your build is ready."))

        val pcm1 = byteArrayOf(1, 2, 3, 4)
        val pcm2 = byteArrayOf(5, 6)
        val responseJson = JSONObject()
            .put(
                "candidates",
                JSONArray().put(
                    JSONObject().put(
                        "content",
                        JSONObject().put(
                            "parts",
                            JSONArray()
                                .put(
                                    JSONObject().put(
                                        "inlineData",
                                        JSONObject()
                                            .put("mimeType", "audio/pcm;rate=24000")
                                            .put("data", Base64.getEncoder().encodeToString(pcm1))
                                    )
                                )
                                .put(
                                    JSONObject().put(
                                        "inlineData",
                                        JSONObject()
                                            .put("mimeType", "text/plain")
                                            .put("data", Base64.getEncoder().encodeToString(byteArrayOf(9, 9)))
                                    )
                                )
                                .put(
                                    JSONObject().put(
                                        "inlineData",
                                        JSONObject()
                                            .put("mimeType", "audio/L16;rate=24000")
                                            .put("data", Base64.getEncoder().encodeToString(pcm2))
                                    )
                                )
                        )
                    )
                )
            )
            .toString()

        val decoded = NeuralSpeechProtocol.extractGeminiRestTtsAudioChunks(responseJson)
        assertEquals(2, decoded.size)
        assertArrayEquals(pcm1, decoded[0])
        assertArrayEquals(pcm2, decoded[1])
    }

    @Test
    fun `buildBidiSpeakSetupJson builds minimal audio-only synthesis setup`() {
        val setup = JSONObject(
            NeuralSpeechProtocol.buildBidiSpeakSetupJson(
                model = "gemini-2.5-flash-native-audio-preview-12-2025",
                voiceName = "Kore"
            )
        ).getJSONObject("setup")

        assertEquals("models/gemini-2.5-flash-native-audio-preview-12-2025", setup.getString("model"))
        assertEquals("AUDIO", setup.getJSONObject("generationConfig").getJSONArray("responseModalities").getString(0))
        assertFalse(setup.has("inputAudioTranscription"))
        assertFalse(setup.has("outputAudioTranscription"))
        assertFalse(setup.has("tools"))
    }

    @Test
    fun `buildOpenAiTtsRequestJson formats PCM request payload`() {
        val obj = JSONObject(
            NeuralSpeechProtocol.buildOpenAiTtsRequestJson(
                text = "Testing natural speech.",
                model = "gpt-4o-mini-tts",
                voice = "shimmer"
            )
        )
        assertEquals("gpt-4o-mini-tts", obj.getString("model"))
        assertEquals("Testing natural speech.", obj.getString("input"))
        assertEquals("shimmer", obj.getString("voice"))
        assertEquals("pcm", obj.getString("response_format"))
    }

    @Test
    fun `cleanForSpeech and findSentenceBoundary handle markdown and decimals cleanly`() {
        assertEquals(
            "Here is the update ready for Luna AI",
            NeuralSpeechProtocol.cleanForSpeech("**Here** is the `update`   #ready for *Luna AI*~")
        )
        assertEquals(-1, NeuralSpeechProtocol.findSentenceBoundary("Version 1.0.18 is building now", spokenFirstClause = false))
        val sentenceText = "Version 1.0 is live. Ready to test?"
        assertEquals(sentenceText.indexOf("live.") + 4, NeuralSpeechProtocol.findSentenceBoundary(sentenceText, spokenFirstClause = true))
        val clauseText = "I finished checking your build, and it is ready now"
        assertEquals(clauseText.indexOf(','), NeuralSpeechProtocol.findSentenceBoundary(clauseText, spokenFirstClause = false))
    }

    @Test
    fun `ModelDiscoveryService parseModelsResponse extracts and prioritizes ttsModels`() {
        val raw = """
            {
              "models": [
                {"name": "models/gemini-2.5-pro-preview-tts", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-2.5-flash-preview-tts", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-2.5-flash-lite", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-2.5-flash-native-audio-preview-12-2025", "supportedGenerationMethods": ["bidiGenerateContent"]}
              ]
            }
        """.trimIndent()

        val parsed = ModelDiscoveryService.parseModelsResponse(raw)
        assertEquals("gemini-2.5-flash-preview-tts", parsed.bestTtsModel)
        assertEquals(
            listOf("gemini-2.5-flash-preview-tts", "gemini-2.5-pro-preview-tts"),
            parsed.ttsModels
        )
        assertEquals(listOf("gemini-2.5-flash-lite"), parsed.textModels)
        assertEquals("gemini-2.5-flash-native-audio-preview-12-2025", parsed.bestLiveModel)
    }
}
