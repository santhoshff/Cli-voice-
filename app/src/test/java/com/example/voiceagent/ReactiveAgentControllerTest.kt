package com.example.voiceagent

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
class ReactiveAgentControllerTest {

    private class RecordingSpeechSink : VoiceSpeechSink {
        val tokens = mutableListOf<String>()
        var finishCount = 0
        var stopCount = 0

        override fun onToken(token: String) {
            tokens += token
        }

        override fun finishStream() {
            finishCount++
        }

        override fun stopNow() {
            stopCount++
        }
    }

    @Test
    fun `controller streams prompts through gateway and caps conversation history at 10 turns`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controllerScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val recordedHistories = mutableListOf<List<ChatTurn>>()
            val gateway = object : StreamingModelGateway {
                override fun streamResponse(prompt: String, history: List<ChatTurn>): Flow<String> = flow {
                    recordedHistories += history
                    emit("Reply to ")
                    emit(prompt)
                }
            }

            var nowMs = 1_000L
            val sink = RecordingSpeechSink()
            val controller = ReactiveAgentController(
                scope = controllerScope,
                modelGateway = gateway,
                speechSink = sink,
                ioDispatcher = dispatcher,
                clockMs = { nowMs }
            )

            repeat(7) { idx ->
                nowMs += 2_500L
                controller.submitVoiceOrText("msg $idx")
                advanceUntilIdle()
            }

            assertEquals(7, recordedHistories.size)
            val seventhHistory = recordedHistories.last()
            assertEquals(10, seventhHistory.size)
            assertEquals(ChatTurn("user", "msg 1"), seventhHistory.first())
            assertEquals(ChatTurn("model", "Reply to msg 5"), seventhHistory.last())
            assertEquals("Reply to msg 6", controller.uiState.value.streamedReply)
            assertEquals(AgentState.IDLE, controller.uiState.value.agentState)
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun `duplicate utterances within 1800ms are suppressed and resumed after window`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controllerScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            var callCount = 0
            val gateway = object : StreamingModelGateway {
                override fun streamResponse(prompt: String, history: List<ChatTurn>): Flow<String> = flow {
                    callCount++
                    emit("Answer #$callCount")
                }
            }

            var nowMs = 10_000L
            val controller = ReactiveAgentController(
                scope = controllerScope,
                modelGateway = gateway,
                ioDispatcher = dispatcher,
                clockMs = { nowMs }
            )

            controller.submitVoiceOrText("Hey")
            advanceUntilIdle()
            assertEquals(1, callCount)

            nowMs = 11_000L // within 1.8s duplicate window
            controller.submitVoiceOrText("hey")
            advanceUntilIdle()
            assertEquals(1, callCount)

            nowMs = 12_500L // beyond 1.8s window
            controller.submitVoiceOrText("Hey")
            advanceUntilIdle()
            assertEquals(2, callCount)
            assertEquals("Answer #2", controller.uiState.value.streamedReply)
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun `deviceActionHandler intercepts app launch commands before hitting gateway`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controllerScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            var gatewayCalled = false
            val gateway = object : StreamingModelGateway {
                override fun streamResponse(prompt: String, history: List<ChatTurn>): Flow<String> = flow {
                    gatewayCalled = true
                    emit("Should not run")
                }
            }

            val controller = ReactiveAgentController(
                scope = controllerScope,
                modelGateway = gateway,
                deviceActionHandler = { text ->
                    if (text.equals("open Instagram", ignoreCase = true)) "Opening Instagram." else null
                },
                ioDispatcher = dispatcher
            )

            controller.submitVoiceOrText("open Instagram")
            advanceUntilIdle()

            assertFalse(gatewayCalled)
            assertEquals("Opening Instagram.", controller.uiState.value.streamedReply)
            assertEquals(AgentState.IDLE, controller.uiState.value.agentState)
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun `barge-in interrupt stops speech sink and cancels pending gateway tokens`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controllerScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val gateway = object : StreamingModelGateway {
                override fun streamResponse(prompt: String, history: List<ChatTurn>): Flow<String> = flow {
                    emit("First part")
                    delay(5_000L)
                    emit(" stale tail")
                }
            }
            val sink = RecordingSpeechSink()
            val controller = ReactiveAgentController(
                scope = controllerScope,
                modelGateway = gateway,
                speechSink = sink,
                ioDispatcher = dispatcher
            )

            controller.setLiveMode(true)
            controller.submitVoiceOrText("Explain quantum latency")
            advanceTimeBy(100L)
            testScheduler.runCurrent()
            assertEquals("First part", controller.uiState.value.streamedReply)
            assertTrue(controller.uiState.value.isStreaming)

            controller.interruptAndCancel()
            testScheduler.runCurrent()
            advanceTimeBy(10_000L)
            advanceUntilIdle()

            assertEquals("First part", controller.uiState.value.streamedReply)
            assertFalse(controller.uiState.value.isStreaming)
            assertEquals(AgentState.LISTENING, controller.uiState.value.agentState)
            assertTrue(sink.stopCount >= 1)
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun `live session helper methods drive Live UI state transcript streaming and error recovery`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controllerScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val controller = ReactiveAgentController(
                scope = controllerScope,
                ioDispatcher = dispatcher
            )

            controller.setLiveMode(true)
            assertTrue(controller.uiState.value.isLiveMode)
            assertEquals("Listening", controller.uiState.value.statusLabel)

            controller.setLiveUserTranscript("Vanakkam", resetTurn = true)
            controller.setLiveUserTranscript("Sandy", resetTurn = false)
            assertEquals("Vanakkam Sandy", controller.uiState.value.userTranscript)

            controller.applyLiveState(AgentState.SPEAKING, "Speaking", 0.22f)
            assertEquals(AgentState.SPEAKING, controller.uiState.value.agentState)
            assertEquals(0.22f, controller.uiState.value.orbLevel, 0.001f)

            controller.appendLiveAssistantText("Vanakkam ", turnComplete = false)
            assertTrue(controller.uiState.value.isStreaming)
            controller.appendLiveAssistantText("Sandy!", turnComplete = true)
            assertEquals("Vanakkam Sandy!", controller.uiState.value.streamedReply)
            assertFalse(controller.uiState.value.isStreaming)
            assertEquals(AgentState.LISTENING, controller.uiState.value.agentState)

            controller.reportLiveError("HTTP 401: Unauthorized")
            assertFalse(controller.uiState.value.isLiveMode)
            assertEquals("Error", controller.uiState.value.statusLabel)
            assertEquals("HTTP 401: Unauthorized", controller.uiState.value.streamedReply)
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun `alwaysSpeakReplies routes mic and text replies to speechSink outside Live mode`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controllerScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val gateway = object : StreamingModelGateway {
                override fun streamResponse(prompt: String, history: List<ChatTurn>): Flow<String> = flow {
                    emit("Hello ")
                    emit("Sandy!")
                }
            }
            val sink = RecordingSpeechSink()
            val controller = ReactiveAgentController(
                scope = controllerScope,
                modelGateway = gateway,
                speechSink = sink,
                ioDispatcher = dispatcher,
                alwaysSpeakReplies = true
            )

            controller.submitVoiceOrText("Hi Luna")
            advanceUntilIdle()

            assertEquals(listOf("Hello ", "Sandy!"), sink.tokens)
            assertEquals(1, sink.finishCount)
            assertEquals(AgentState.SPEAKING, controller.uiState.value.agentState)

            controller.onSpeechPlaybackFinished()
            assertEquals(AgentState.IDLE, controller.uiState.value.agentState)
            assertEquals("Ready", controller.uiState.value.statusLabel)
        } finally {
            controllerScope.cancel()
        }
    }
}
