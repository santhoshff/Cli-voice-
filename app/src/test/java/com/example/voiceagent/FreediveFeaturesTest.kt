package com.example.voiceagent

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class FreediveFeaturesTest {

    @Test
    fun `PhoneToolsEngine calculates arithmetic percentages and handles division by zero`() {
        val calc1 = PhoneToolsEngine.calculate("(2 + 3) * 4")
        assertNotNull(calc1)
        assertTrue(calc1!!.formatted().contains("= 20"))

        val pct = PhoneToolsEngine.calculate("15% of 80")
        assertNotNull(pct)
        assertTrue(pct!!.formatted().contains("= 12"))

        assertNull(PhoneToolsEngine.calculate("10 / 0"))
    }

    @Test
    fun `PhoneToolsEngine converts units accurately across dimensions`() {
        val miles = PhoneToolsEngine.convertUnits("5 miles to km")
        assertNotNull(miles)
        assertTrue(miles!!.contains("8.0467 km"))

        val temp = PhoneToolsEngine.convertUnits("72 F to C")
        assertNotNull(temp)
        assertTrue(temp!!.contains("22.2222 °C"))

        val gib = PhoneToolsEngine.convertUnits("1 GiB to MiB")
        assertNotNull(gib)
        assertTrue(gib!!.contains("= 1024 MiB"))

        val height = PhoneToolsEngine.convertUnits("5 ft 8 in to cm")
        assertNotNull(height)
        assertTrue(height!!.contains("172.72 cm"))
    }

    @Test
    fun `PhoneToolsEngine computes world clock and meeting time comparisons`() {
        val fixedNow = Instant.parse("2026-05-18T12:00:00Z")
        val tokyo = PhoneToolsEngine.worldClockAnswer("What time is it in Tokyo?", fixedNow)
        assertNotNull(tokyo)
        assertTrue(tokyo!!.contains("Tokyo"))
        assertTrue(tokyo.contains("21:00"))

        val meeting = PhoneToolsEngine.worldClockAnswer("2026-05-18 09:00 London to Tokyo", fixedNow)
        assertNotNull(meeting)
        assertTrue(meeting!!.contains("17:00"))
    }

    @Test
    fun `PhoneToolsEngine parses timer durations and system settings safely`() {
        assertEquals(300, PhoneToolsEngine.parseTimerSeconds("Set a timer for 5 minutes"))
        assertEquals(1800, PhoneToolsEngine.parseTimerSeconds("countdown half an hour"))
        assertEquals(90, PhoneToolsEngine.parseTimerSeconds("Start a 90 seconds timer"))
        assertNull(PhoneToolsEngine.parseTimerSeconds("Set a timer for 30 hours"))

        assertNotNull(PhoneToolsEngine.findSystemDestination("Open Wi-Fi settings"))
        assertNull(PhoneToolsEngine.findSystemDestination("Open Wi-Fi settings and turn it off"))
        assertTrue(PhoneToolsEngine.wantsEmailDraft("Draft a warm email to Jo"))
    }

    @Test
    fun `DeviceAgentProtocol parses Freedive JSON actions and ink strokes`() {
        val tapRes = DeviceAgentProtocol.parseProposal("""```json
            {"tool":"do","tap":7,"strategy":"Open Stopwatch"}
            ```""".trimIndent()).getOrThrow()
        assertTrue(tapRes.tool is AgentActionTool.TapRef)
        assertEquals(7, (tapRes.tool as AgentActionTool.TapRef).refId)
        assertEquals("Open Stopwatch", tapRes.strategy)

        val typeRes = DeviceAgentProtocol.parseProposal("""{"tool":"do","ref":3,"type":"orchids","leave":true}""").getOrThrow()
        val typeTool = typeRes.tool as AgentActionTool.TypeText
        assertEquals(3, typeTool.refId)
        assertEquals("orchids", typeTool.text)
        assertTrue(typeTool.leave)

        val drawRes = DeviceAgentProtocol.parseProposal("""{"tool":"annotate","draw":[[1,4,10,20,50,60,80,20]]}""").getOrThrow()
        val drawTool = drawRes.tool as AgentActionTool.AnnotateDraw
        assertEquals(1, drawTool.strokes.size)
        assertEquals(3, drawTool.strokes[0].points.size)

        val finishRes = DeviceAgentProtocol.parseProposal("""{"tool":"finish","done":"Stopwatch selected","proof":[7]}""").getOrThrow()
        val fin = finishRes.tool as AgentActionTool.Finish
        assertFalse(fin.isAnswer)
        assertEquals(listOf(7), fin.proofRefs)
    }

    @Test
    fun `ScreenUiDiff detects label changes and state updates`() {
        val node1 = ScreenControlNode(1, "Stopwatch", "tab", "tab_sw", 0, 0, 100, 100, 0, 0, 200, 100, true, false, false, false, false, null, selected = false, focused = false, enabled = true, isPassword = false)
        val node2 = node1.copy(selected = true)
        val node3 = node1.copy(refId = 2, label = "Start", viewId = "btn_start", selected = false)

        val prev = ObservedScreen(1, "com.android.deskclock", "Clock", 1080, 2400, false, false, listOf(node1))
        val curr = ObservedScreen(1, "com.android.deskclock", "Clock", 1080, 2400, false, false, listOf(node2, node3))

        val diff = ScreenUiDiff.summarize(prev, curr)
        assertTrue(diff.contains("Stopwatch selected=true"))
        assertTrue(diff.contains("Start"))
        assertTrue(curr.toPromptSummary().contains("Clock"))
    }

    @Test
    fun `ConversationCodec and SkillsMemoryCodec preserve history and filter verified hints`() {
        val thread = ConversationThread(
            id = "t1",
            messages = listOf(
                ConversationEntry(question = "Open Stopwatch", reply = "Opened.", isPhoneTask = true, steps = listOf("Open Clock", "Tap Stopwatch"), durationMs = 1200L)
            )
        )
        val decoded = ConversationCodec.decodeThread("t1", ConversationCodec.encodeThread(thread))
        assertNotNull(decoded)
        assertEquals("Open Stopwatch", decoded!!.title)
        assertEquals(listOf("Open Clock", "Tap Stopwatch"), decoded.messages[0].steps)

        val skills = listOf(
            UserSkill(id = "s1", title = "Check Stopwatch", instructions = "Open Clock then Stopwatch", enabled = true),
            UserSkill(id = "s2", title = "Disabled Skill", instructions = "Stopwatch secret", enabled = false)
        )
        val routes = listOf(
            LearnedRoute("com.android.deskclock", "Clock", "Alarm", "Stopwatch", "00:00", confirmations = 2, paused = false),
            LearnedRoute("com.android.deskclock", "Clock", "Alarm", "Timer", "00:00", confirmations = 1, paused = false)
        )
        val hints = SkillsMemoryCodec.buildHintContext("Open Stopwatch in Clock", skills, routes, "com.android.deskclock")
        assertTrue(hints.contains("Check Stopwatch"))
        assertFalse(hints.contains("Disabled Skill"))
        assertTrue(hints.contains("Tap 'Stopwatch'".lowercase()) || hints.contains("tap 'Stopwatch'"))
        assertFalse(hints.contains("Timer"))
    }

    @Test
    fun `AnthropicSseModelGateway streams Claude deltas with required headers`() = runTest {
        val server = MockWebServer()
        val sse = listOf(
            "event: content_block_delta",
            """data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hello "}}""",
            "",
            "event: content_block_delta",
            """data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Sandy"}}""",
            ""
        ).joinToString("\n") + "\n"
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse))
        server.start()
        try {
            val gw = AnthropicSseModelGateway(
                model = "claude-sonnet-4-5",
                apiKeyProvider = { "sk-ant-test" },
                baseUrl = server.url("/v1").toString(),
                client = OkHttpClient()
            )
            val tokens = gw.streamResponse("Hi").toList()
            assertEquals(listOf("Hello ", "Sandy"), tokens)
            val req = server.takeRequest()
            assertEquals("sk-ant-test", req.getHeader("x-api-key"))
            assertEquals("2023-06-01", req.getHeader("anthropic-version"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `Voice IDs remain completely unchanged across presets`() {
        assertEquals("Aoede", GeminiLiveProtocol.liveVoiceNameFor(VoicePreset.NOVA))
        assertEquals("Zephyr", GeminiLiveProtocol.liveVoiceNameFor(VoicePreset.ARIA))
        assertEquals("Kore", GeminiLiveProtocol.liveVoiceNameFor(VoicePreset.MEERA))
        assertEquals("Charon", GeminiLiveProtocol.liveVoiceNameFor(VoicePreset.ORION))
        assertEquals("Puck", GeminiLiveProtocol.liveVoiceNameFor(VoicePreset.ATLAS))
        assertEquals("Orus", GeminiLiveProtocol.liveVoiceNameFor(VoicePreset.KAVIN))

        assertEquals("nova", NeuralSpeechProtocol.openAiVoiceFor(VoicePreset.NOVA))
        assertEquals("shimmer", NeuralSpeechProtocol.openAiVoiceFor(VoicePreset.ARIA))
        assertEquals("alloy", NeuralSpeechProtocol.openAiVoiceFor(VoicePreset.MEERA))
        assertEquals("onyx", NeuralSpeechProtocol.openAiVoiceFor(VoicePreset.ORION))
        assertEquals("echo", NeuralSpeechProtocol.openAiVoiceFor(VoicePreset.ATLAS))
        assertEquals("fable", NeuralSpeechProtocol.openAiVoiceFor(VoicePreset.KAVIN))
    }

    @Test
    fun `GeminiSseModelGateway sends thinkingBudget 0 and falls back on unsupported thinking HTTP 400`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"Unknown field thinkingConfig"}}"""))
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("""data: {"candidates":[{"content":{"parts":[{"text":"hidden","thought":true},{"text":"Fast reply!"}]}}]}""" + "\n\n")
        )
        server.start()
        try {
            val gw = GeminiSseModelGateway(
                model = "legacy-gemini-test",
                apiKeyProvider = { "test-key" },
                baseUrl = server.url("/v1beta/models").toString(),
                client = OkHttpClient()
            )
            val tokens = gw.streamResponse("Hi").toList()
            assertEquals(listOf("Fast reply!"), tokens)

            val firstReqBody = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals(0, firstReqBody.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getInt("thinkingBudget"))

            val retryReqBody = JSONObject(server.takeRequest().body.readUtf8())
            assertFalse(retryReqBody.getJSONObject("generationConfig").has("thinkingConfig"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `DeviceAgentProtocol parses doubleTap media controls and submit flag`() {
        val dblRef = DeviceAgentProtocol.parseProposal("""{"tool":"do","doubleTap":12}""").getOrThrow().tool
            as AgentActionTool.DoubleTapRef
        assertEquals(12, dblRef.refId)

        val dblPt = DeviceAgentProtocol.parseProposal("""{"tool":"do","doubleTap":[500,480]}""").getOrThrow().tool
            as AgentActionTool.DoubleTapPoint
        assertEquals(500, dblPt.xNorm)
        assertEquals(480, dblPt.yNorm)

        val media = DeviceAgentProtocol.parseProposal("""{"tool":"do","media":"play_pause"}""").getOrThrow().tool
            as AgentActionTool.MediaControl
        assertEquals(MediaControlAction.PLAY_PAUSE, media.action)

        val typed = DeviceAgentProtocol.parseProposal("""{"tool":"do","ref":9,"type":"hi","submit":true}""").getOrThrow().tool
            as AgentActionTool.TypeText
        assertEquals("hi", typed.text)
        assertTrue(typed.submit)
    }

    @Test
    fun `ObservedScreen summary includes viewId hints on interactive tabs and icons`() {
        val reels = ScreenControlNode(
            1, "Reels", "tab", "clips_tab",
            400, 2100, 600, 2300, 370, 880, 555, 960,
            clickable = true, longClickable = false, editable = false, scrollable = false,
            checkable = false, checked = null, selected = false, focused = false, enabled = true, isPassword = false
        )
        val dm = ScreenControlNode(
            2, "", "button", "action_bar_inbox_button",
            920, 100, 1040, 220, 850, 40, 960, 90,
            clickable = true, longClickable = false, editable = false, scrollable = false,
            checkable = false, checked = null, selected = false, focused = false, enabled = true, isPassword = false
        )
        val summary = ObservedScreen(1, "com.instagram.android", "Instagram", 1080, 2400, false, false, listOf(reels, dm))
            .toPromptSummary()
        assertTrue(summary.contains("Reels #clips_tab"))
        assertTrue(summary.contains("#action_bar_inbox_button"))
    }

    @Test
    fun `MultimodalPlannerClient falls back cleanly on HTTP 404 model error`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":{"message":"Model not found"}}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"candidates":[{"content":{"parts":[{"text":"{\"tool\":\"do\",\"tap\":1}"}]}}]}"""
            )
        )
        server.start()
        try {
            val cfg = LlmConfig(
                provider = LlmProvider.GEMINI,
                apiKey = "test-key",
                model = "nonexistent-model-test",
                baseUrl = server.url("/v1beta/models").toString()
            )
            val res = MultimodalPlannerClient.requestCompletion(
                config = cfg,
                systemPrompt = "Return JSON",
                userPrompt = "Tap Reels",
                client = OkHttpClient()
            )
            assertTrue(res.isSuccess)
            assertEquals("""{"tool":"do","tap":1}""", res.getOrThrow())
            val firstReq = server.takeRequest()
            val secondReq = server.takeRequest()
            assertTrue(firstReq.path!!.contains("nonexistent-model-test:generateContent"))
            assertTrue(secondReq.path!!.contains("gemini-2.5-flash:generateContent"))
        } finally {
            server.shutdown()
        }
    }
}
