package com.example.voiceagent

import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReasoningStreamTest {

    @Test
    fun `ReasoningStreamTokens defaults match transitions dev reasoning-stream tokens`() {
        val tokens = ReasoningStreamTokens()
        assertEquals(840L, tokens.holdMs)
        assertEquals(500, tokens.stepDurationMs)
        assertEquals(2, tokens.linesPerStep)
        assertEquals(28.dp, tokens.fadeSize)
        assertEquals(TransitionMotionTokens.EaseSmoothOut, tokens.easing)
    }

    @Test
    fun `ReasoningStreamMath advances two lines per step and wraps cleanly past copy height`() {
        val lineH = 20f
        val copyH = 120f

        val s1 = ReasoningStreamMath.computeStep(
            currentOffsetPx = 0f,
            lineHeightPx = lineH,
            linesPerStep = 2,
            copyHeightPx = copyH
        )
        assertEquals(40f, s1.tweenTargetPx, 0.001f)
        assertEquals(40f, s1.postWrapOffsetPx, 0.001f)
        assertFalse(s1.wrapped)

        val s2 = ReasoningStreamMath.computeStep(
            currentOffsetPx = 40f,
            lineHeightPx = lineH,
            linesPerStep = 2,
            copyHeightPx = copyH
        )
        assertEquals(80f, s2.tweenTargetPx, 0.001f)
        assertFalse(s2.wrapped)

        val s3 = ReasoningStreamMath.computeStep(
            currentOffsetPx = 80f,
            lineHeightPx = lineH,
            linesPerStep = 2,
            copyHeightPx = copyH
        )
        assertEquals(120f, s3.tweenTargetPx, 0.001f)
        assertEquals(0f, s3.postWrapOffsetPx, 0.001f)
        assertTrue(s3.wrapped)
    }

    @Test
    fun `ReasoningStreamMath handles partial wrap remainder and invalid zero inputs safely`() {
        val wrapWithRemainder = ReasoningStreamMath.computeStep(
            currentOffsetPx = 100f,
            lineHeightPx = 22f,
            linesPerStep = 2,
            copyHeightPx = 130f
        )
        assertEquals(144f, wrapWithRemainder.tweenTargetPx, 0.001f)
        assertEquals(14f, wrapWithRemainder.postWrapOffsetPx, 0.001f)
        assertTrue(wrapWithRemainder.wrapped)

        val invalidZero = ReasoningStreamMath.computeStep(
            currentOffsetPx = 0f,
            lineHeightPx = 0f,
            linesPerStep = 2,
            copyHeightPx = 100f
        )
        assertEquals(0f, invalidZero.tweenTargetPx, 0.001f)
        assertFalse(invalidZero.wrapped)
    }

    @Test
    fun `controller populates reasoningLines while thinking and clears on first token`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controllerScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val gateway = object : StreamingModelGateway {
                override fun streamResponse(prompt: String, history: List<ChatTurn>): Flow<String> = flow {
                    delay(1_000L)
                    emit("Done!")
                }
            }

            val controller = ReactiveAgentController(
                scope = controllerScope,
                modelGateway = gateway,
                ioDispatcher = dispatcher
            )

            controller.submitVoiceOrText("Explain reasoning stream")
            advanceTimeBy(100L)
            testScheduler.runCurrent()

            assertEquals(AgentState.THINKING, controller.uiState.value.agentState)
            assertTrue(controller.uiState.value.reasoningLines.isNotEmpty())

            advanceUntilIdle()
            assertEquals("Done!", controller.uiState.value.streamedReply)
            assertTrue(controller.uiState.value.reasoningLines.isEmpty())
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun `OpeningLogoTiming spans exact 4-second choreography`() {
        assertEquals(4_000L, OpeningLogoTiming.TOTAL_MS)
        assertEquals(
            OpeningLogoTiming.TOTAL_MS,
            OpeningLogoTiming.ENTRANCE_MS + OpeningLogoTiming.SHOWCASE_MS + OpeningLogoTiming.EXIT_MS
        )
    }
}
