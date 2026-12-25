package com.example.voiceagent

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import java.net.URL
import java.util.UUID

/** Shared lifecycle state consumed by [VoiceOrbAuto], [ShaderOrb], and [VoiceOrb]. */
enum class AgentState {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING
}

sealed interface AgentEvent {
    data class VoiceFrame(val isSpeaking: Boolean, val rms: Float) : AgentEvent
    data class UserUtterance(val transcript: String, val isFinal: Boolean) : AgentEvent
    data class StreamToken(val streamId: Long, val token: String, val rms: Float) : AgentEvent
    data class StreamFinished(val streamId: Long) : AgentEvent
    data class WorkerCompleted(val taskId: String, val spokenSummary: String, val artifact: CanvasCard?) : AgentEvent
    data class WorkerFailed(val taskId: String, val reason: String) : AgentEvent
    data object BargeInInterrupt : AgentEvent
}

data class CanvasCard(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val body: String
)

data class AgentUiState(
    val agentState: AgentState = AgentState.IDLE,
    val statusLabel: String = "Ready",
    val orbLevel: Float = 0f,
    val userTranscript: String = "",
    val streamedReply: String = "",
    val isStreaming: Boolean = false,
    val isDictating: Boolean = false,
    val isLiveMode: Boolean = false,
    val reasoningLines: List<String> = emptyList(),
    val latestCard: CanvasCard? = null,
    val taskSteps: List<String> = emptyList(),
    val taskDurationMs: Long = 0L,
    val inkStrokes: List<InkStroke> = emptyList(),
    val inkTitle: String = "",
    val emailDraft: Pair<String, String>? = null,
    val timerSeconds: Int? = null
)

data class ChatTurn(
    val role: String, // "user" or "model"
    val text: String
)

interface VoiceSpeechSink {
    fun onToken(token: String)
    fun finishStream()
    fun stopNow()
}

interface StreamingModelGateway {
    fun streamResponse(prompt: String, history: List<ChatTurn> = emptyList()): Flow<String>
}

class LocalDemoModelGateway : StreamingModelGateway {
    override fun streamResponse(prompt: String, history: List<ChatTurn>): Flow<String> = flow {
        val text = "Tap the app logo at the top-left to connect your API key."
        text.split(" ").forEachIndexed { idx, word ->
            emit(if (idx == 0) word else " $word")
            delay(45)
        }
    }
}

/**
 * Streamlined dual-loop controller:
 *  - Routes every prompt to the live LLM with conversation history (no fake stub overrides).
 *  - Prevents mic-noise self-interruption and deduplicates repeated OEM SpeechRecognizer callbacks.
 *  - Coordinates TTS playback completion so Live Mode waits cleanly before re-opening the mic.
 */
class ReactiveAgentController(
    private val scope: CoroutineScope,
    private val workerExecutor: AgentWorkerExecutor = DefaultAgentWorkerExecutor(),
    private val modelGateway: StreamingModelGateway = LocalDemoModelGateway(),
    var speechSink: VoiceSpeechSink? = null,
    var deviceActionHandler: ((String) -> String?)? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val alwaysSpeakReplies: Boolean = false
) {
    var asyncTaskHandler: (suspend (String) -> AgentTaskResult?)? = null
    var onConversationRecorded: ((ConversationEntry) -> Unit)? = null
    var onBargeInRequested: (() -> Unit)? = null

    private val _events = Channel<AgentEvent>(
        capacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    private val _uiState = MutableStateFlow(AgentUiState())
    val uiState: StateFlow<AgentUiState> = _uiState.asStateFlow()

    private val conversationHistory = ArrayDeque<ChatTurn>()
    private var activeWorkerJob: Job? = null
    private var activeStreamJob: Job? = null
    private var activeStreamId: Long = 0L
    private var activeTaskId: String? = null
    private var lastUtteranceText: String = ""
    private var lastUtteranceMs: Long = 0L
    private var awaitingSpeechPlayback: Boolean = false

    init {
        scope.launch {
            for (event in _events) {
                when (event) {
                    is AgentEvent.VoiceFrame -> handleVoiceFrame(event)
                    is AgentEvent.UserUtterance -> handleUtterance(event)
                    is AgentEvent.StreamToken -> handleStreamToken(event)
                    is AgentEvent.StreamFinished -> handleStreamFinished(event)
                    is AgentEvent.WorkerCompleted -> handleWorkerCompleted(event)
                    is AgentEvent.WorkerFailed -> handleWorkerFailed(event)
                    AgentEvent.BargeInInterrupt -> handleBargeIn()
                }
            }
        }
    }

    fun emit(event: AgentEvent) {
        _events.trySend(event)
    }

    fun submitVoiceOrText(input: String) {
        emit(AgentEvent.UserUtterance(transcript = input, isFinal = true))
    }

    fun interruptAndCancel() {
        emit(AgentEvent.BargeInInterrupt)
    }

    fun clearDisplayState() {
        conversationHistory.clear()
        _uiState.update {
            it.copy(
                userTranscript = "",
                streamedReply = "",
                reasoningLines = emptyList(),
                latestCard = null,
                taskSteps = emptyList(),
                taskDurationMs = 0L,
                inkStrokes = emptyList(),
                inkTitle = "",
                emailDraft = null,
                timerSeconds = null
            )
        }
    }

    fun dismissEmailDraft() {
        _uiState.update { it.copy(emailDraft = null) }
    }

    fun dismissTimerCard() {
        _uiState.update { it.copy(timerSeconds = null) }
    }

    fun dismissInkCard() {
        _uiState.update { it.copy(inkStrokes = emptyList(), inkTitle = "") }
    }

    fun loadConversationThread(thread: ConversationThread) {
        conversationHistory.clear()
        thread.messages.takeLast(10).forEach { msg ->
            conversationHistory.addLast(ChatTurn("user", msg.question))
            conversationHistory.addLast(ChatTurn("model", msg.reply))
        }
        while (conversationHistory.size > 10) conversationHistory.removeFirst()
        val last = thread.messages.lastOrNull()
        _uiState.update {
            it.copy(
                userTranscript = last?.question.orEmpty(),
                streamedReply = last?.reply.orEmpty(),
                isStreaming = false,
                latestCard = null,
                taskSteps = last?.steps.orEmpty(),
                taskDurationMs = last?.durationMs ?: 0L,
                inkStrokes = emptyList(),
                emailDraft = null,
                timerSeconds = null
            )
        }
    }

    fun recordOverlayResult(goal: String, result: AgentTaskResult) {
        recordTurn("user", goal)
        recordTurn("model", result.spokenReply)
        onConversationRecorded?.invoke(
            ConversationEntry(
                question = goal,
                reply = result.spokenReply,
                isPhoneTask = result.steps.isNotEmpty(),
                steps = result.steps,
                durationMs = result.durationMs,
                status = result.status
            )
        )
        _uiState.update {
            it.copy(
                userTranscript = goal,
                streamedReply = result.spokenReply,
                taskSteps = result.steps,
                taskDurationMs = result.durationMs,
                inkStrokes = result.inkStrokes,
                inkTitle = result.cardTitle ?: "",
                emailDraft = result.emailDraft,
                timerSeconds = result.timerSeconds,
                latestCard = if (result.cardTitle != null && result.cardBody != null &&
                    result.inkStrokes.isEmpty() && result.emailDraft == null && result.timerSeconds == null
                ) CanvasCard(title = result.cardTitle, body = result.cardBody) else null
            )
        }
        val speakAloud = alwaysSpeakReplies || _uiState.value.isLiveMode
        if (speakAloud && result.spokenReply.isNotBlank()) {
            speechSink?.stopNow()
            speechSink?.onToken(result.spokenReply)
            speechSink?.finishStream()
        }
    }

    fun onSpeechPlaybackFinished() {
        awaitingSpeechPlayback = false
        _uiState.update { state ->
            if (state.agentState == AgentState.SPEAKING && !state.isStreaming) {
                state.copy(
                    agentState = if (state.isLiveMode) AgentState.LISTENING else AgentState.IDLE,
                    statusLabel = if (state.isLiveMode) "Listening" else "Ready",
                    orbLevel = 0f
                )
            } else {
                state
            }
        }
    }

    fun applyLiveState(agentState: AgentState, label: String, level: Float) {
        _uiState.update { state ->
            state.copy(
                agentState = agentState,
                statusLabel = label,
                orbLevel = level.coerceIn(0f, 1f),
                isStreaming = agentState == AgentState.SPEAKING && state.isStreaming
            )
        }
    }

    fun setLiveUserTranscript(chunk: String, resetTurn: Boolean) {
        val clean = chunk.trim()
        if (clean.isEmpty()) return
        _uiState.update { state ->
            val updated = if (resetTurn || state.userTranscript.isBlank()) {
                clean
            } else {
                val joined = (state.userTranscript + " " + clean).trim()
                if (joined.length > 220) clean else joined
            }
            state.copy(
                userTranscript = updated,
                streamedReply = if (resetTurn) "" else state.streamedReply
            )
        }
    }

    fun appendLiveAssistantText(delta: String, turnComplete: Boolean) {
        _uiState.update { state ->
            state.copy(
                isStreaming = !turnComplete,
                streamedReply = if (delta.isNotEmpty()) state.streamedReply + delta else state.streamedReply,
                agentState = if (turnComplete && state.isLiveMode) AgentState.LISTENING else if (!turnComplete) AgentState.SPEAKING else state.agentState,
                statusLabel = if (turnComplete && state.isLiveMode) "Listening" else if (!turnComplete) "Speaking" else state.statusLabel,
                orbLevel = if (turnComplete) 0f else state.orbLevel
            )
        }
    }

    fun reportLiveError(message: String) {
        awaitingSpeechPlayback = false
        _uiState.update { state ->
            state.copy(
                isLiveMode = false,
                isDictating = false,
                agentState = AgentState.IDLE,
                statusLabel = "Error",
                orbLevel = 0f,
                isStreaming = false,
                streamedReply = message
            )
        }
    }

    fun setDictating(active: Boolean) {
        _uiState.update {
            val keepSpeaking = it.agentState == AgentState.SPEAKING || it.agentState == AgentState.THINKING
            it.copy(
                isDictating = active,
                agentState = when {
                    active && !keepSpeaking -> AgentState.LISTENING
                    !active && it.agentState == AgentState.LISTENING -> AgentState.IDLE
                    else -> it.agentState
                },
                statusLabel = when {
                    active && !keepSpeaking -> "Listening"
                    !active && it.agentState == AgentState.LISTENING -> "Ready"
                    else -> it.statusLabel
                },
                orbLevel = if (active) it.orbLevel else 0f
            )
        }
    }

    fun setLiveMode(enabled: Boolean) {
        if (!enabled) {
            awaitingSpeechPlayback = false
            speechSink?.stopNow()
            activeStreamId++
            activeTaskId = null
            activeStreamJob?.cancel()
            activeWorkerJob?.cancel()
        }
        _uiState.update {
            it.copy(
                isLiveMode = enabled,
                agentState = if (enabled) AgentState.LISTENING else AgentState.IDLE,
                statusLabel = if (enabled) "Listening" else "Ready",
                orbLevel = 0f,
                isStreaming = false
            )
        }
    }

    private fun handleVoiceFrame(frame: AgentEvent.VoiceFrame) {
        val current = _uiState.value
        // Only drive listening visuals while actually listening; never barge-in from speaker noise
        if (current.agentState == AgentState.LISTENING && current.isDictating) {
            _uiState.update {
                it.copy(orbLevel = frame.rms.coerceIn(0f, 0.25f))
            }
        }
    }

    private fun handleUtterance(event: AgentEvent.UserUtterance) {
        if (!event.isFinal) {
            _uiState.update { it.copy(userTranscript = event.transcript) }
            return
        }
        val text = event.transcript.trim()
        if (text.isEmpty()) return

        // De-duplicate identical SpeechRecognizer callbacks fired within 1.8s
        val now = clockMs()
        if (text.equals(lastUtteranceText, ignoreCase = true) && (now - lastUtteranceMs) < 1800L) {
            return
        }
        lastUtteranceText = text
        lastUtteranceMs = now

        if (text.equals("stop", ignoreCase = true) || text.equals("cancel", ignoreCase = true)) {
            handleBargeIn()
            streamReply("Stopped.")
            return
        }

        _uiState.update {
            it.copy(
                isDictating = false,
                userTranscript = text,
                streamedReply = "",
                latestCard = null,
                taskSteps = emptyList(),
                taskDurationMs = 0L,
                inkStrokes = emptyList(),
                inkTitle = "",
                emailDraft = null,
                timerSeconds = null
            )
        }

        // Check local device action (e.g. "open Instagram") before hitting LLM
        val actionReply = deviceActionHandler?.invoke(text)
        if (actionReply != null) {
            recordTurn("user", text)
            recordTurn("model", actionReply)
            onConversationRecorded?.invoke(ConversationEntry(question = text, reply = actionReply))
            streamReply(actionReply)
            return
        }

        val taskHook = asyncTaskHandler
        if (taskHook != null) {
            activeWorkerJob?.cancel()
            activeStreamJob?.cancel()
            val taskId = UUID.randomUUID().toString()
            activeTaskId = taskId
            _uiState.update {
                it.copy(
                    agentState = AgentState.THINKING,
                    statusLabel = "Thinking",
                    orbLevel = 0.04f,
                    reasoningLines = listOf(
                        "Checking instant phone tools & timers…",
                        "Inspecting active workspace & Accessibility screen…",
                        "Loading enabled skills & learned route hints…",
                        "Preparing next verified action…"
                    )
                )
            }
            activeWorkerJob = scope.launch(ioDispatcher) {
                try {
                    val result = taskHook(text)
                    if (activeTaskId != taskId) return@launch
                    activeTaskId = null
                    if (result == null) {
                        streamFromGateway(prompt = text)
                        return@launch
                    }
                    recordTurn("user", text)
                    recordTurn("model", result.spokenReply)
                    onConversationRecorded?.invoke(
                        ConversationEntry(
                            question = text,
                            reply = result.spokenReply,
                            isPhoneTask = result.steps.isNotEmpty(),
                            steps = result.steps,
                            durationMs = result.durationMs,
                            status = result.status
                        )
                    )
                    val card = if (result.cardTitle != null && result.cardBody != null &&
                        result.inkStrokes.isEmpty() && result.emailDraft == null && result.timerSeconds == null
                    ) CanvasCard(title = result.cardTitle, body = result.cardBody) else null

                    _uiState.update {
                        it.copy(
                            latestCard = card,
                            taskSteps = result.steps,
                            taskDurationMs = result.durationMs,
                            inkStrokes = result.inkStrokes,
                            inkTitle = result.cardTitle ?: "",
                            emailDraft = result.emailDraft,
                            timerSeconds = result.timerSeconds,
                            reasoningLines = emptyList()
                        )
                    }
                    streamReply(result.spokenReply)
                } catch (_: CancellationException) {
                    // Interrupted cleanly
                } catch (t: Throwable) {
                    if (activeTaskId != taskId) return@launch
                    activeTaskId = null
                    streamReply("Sorry, something went wrong: ${t.message ?: "unknown"}")
                }
            }
            return
        }

        streamFromGateway(prompt = text)
    }

    private fun recordTurn(role: String, text: String) {
        if (text.isBlank()) return
        conversationHistory.addLast(ChatTurn(role, text))
        while (conversationHistory.size > 10) {
            conversationHistory.removeFirst()
        }
    }

    private fun handleWorkerCompleted(event: AgentEvent.WorkerCompleted) {
        if (event.taskId != activeTaskId) return
        activeTaskId = null
        _uiState.update { it.copy(latestCard = event.artifact) }
        streamReply(event.spokenSummary)
    }

    private fun handleWorkerFailed(event: AgentEvent.WorkerFailed) {
        if (event.taskId != activeTaskId) return
        activeTaskId = null
        streamReply("Sorry, something went wrong: ${event.reason}")
    }

    private fun handleStreamToken(event: AgentEvent.StreamToken) {
        if (event.streamId != activeStreamId) return
        _uiState.update {
            it.copy(
                agentState = AgentState.SPEAKING,
                statusLabel = "Speaking",
                orbLevel = event.rms.coerceIn(0f, 0.25f),
                streamedReply = it.streamedReply + event.token,
                isStreaming = true,
                reasoningLines = emptyList()
            )
        }
    }

    private fun handleStreamFinished(event: AgentEvent.StreamFinished) {
        if (event.streamId != activeStreamId) return
        _uiState.update { state ->
            if (awaitingSpeechPlayback) {
                state.copy(
                    isStreaming = false,
                    statusLabel = "Speaking"
                )
            } else {
                state.copy(
                    agentState = AgentState.IDLE,
                    statusLabel = "Ready",
                    orbLevel = 0f,
                    isStreaming = false
                )
            }
        }
    }

    private fun handleBargeIn() {
        awaitingSpeechPlayback = false
        speechSink?.stopNow()
        onBargeInRequested?.invoke()
        activeStreamId++
        activeTaskId = null
        activeStreamJob?.cancel()
        activeWorkerJob?.cancel()
        _uiState.update {
            it.copy(
                agentState = if (it.isLiveMode) AgentState.LISTENING else AgentState.IDLE,
                statusLabel = if (it.isLiveMode) "Listening" else "Ready",
                orbLevel = 0f,
                isStreaming = false,
                reasoningLines = emptyList()
            )
        }
    }

    private fun streamFromGateway(prompt: String) {
        activeStreamJob?.cancel()
        speechSink?.stopNow()
        val streamId = ++activeStreamId
        val speakAloud = alwaysSpeakReplies || _uiState.value.isLiveMode
        awaitingSpeechPlayback = speakAloud
        val historySnapshot = conversationHistory.toList()

        _uiState.update {
            it.copy(
                agentState = AgentState.THINKING,
                statusLabel = "Thinking",
                orbLevel = 0.03f,
                streamedReply = "",
                isStreaming = true,
                reasoningLines = listOf(
                    "Reading recent conversation context (${historySnapshot.size} turns)…",
                    "Checking intent & local app actions…",
                    "Opening pooled SSE stream to model…",
                    "Preparing spoken response tokens…"
                )
            )
        }

        activeStreamJob = scope.launch(ioDispatcher) {
            val replyBuilder = StringBuilder()
            try {
                var idx = 0
                modelGateway.streamResponse(prompt, historySnapshot).collect { token ->
                    ensureActive()
                    replyBuilder.append(token)
                    val rms = 0.09f + 0.12f * kotlin.math.abs(kotlin.math.sin(idx * 0.85)).toFloat()
                    idx++
                    if (speakAloud) speechSink?.onToken(token)
                    emit(AgentEvent.StreamToken(streamId = streamId, token = token, rms = rms))
                }
                ensureActive()
                val fullReply = replyBuilder.toString().trim()
                if (fullReply.isNotEmpty()) {
                    recordTurn("user", prompt)
                    recordTurn("model", fullReply)
                    onConversationRecorded?.invoke(ConversationEntry(question = prompt, reply = fullReply))
                }
                if (speakAloud) speechSink?.finishStream()
                emit(AgentEvent.StreamFinished(streamId = streamId))
            } catch (_: CancellationException) {
                awaitingSpeechPlayback = false
            } catch (t: Throwable) {
                awaitingSpeechPlayback = false
                emit(AgentEvent.StreamToken(streamId, "Connection error: ${t.message ?: "unknown"}", 0.05f))
                emit(AgentEvent.StreamFinished(streamId))
            }
        }
    }

    private fun streamReply(fullText: String) {
        activeStreamJob?.cancel()
        speechSink?.stopNow()
        val streamId = ++activeStreamId
        val speakAloud = alwaysSpeakReplies || _uiState.value.isLiveMode
        awaitingSpeechPlayback = speakAloud
        if (speakAloud && fullText.isNotBlank()) {
            speechSink?.onToken(fullText)
            speechSink?.finishStream()
        }
        _uiState.update {
            it.copy(
                agentState = AgentState.SPEAKING,
                statusLabel = "Speaking",
                streamedReply = "",
                isStreaming = true
            )
        }

        activeStreamJob = scope.launch {
            val words = fullText.split(" ")
            words.forEachIndexed { idx, word ->
                ensureActive()
                val token = if (idx == 0) word else " $word"
                val rms = 0.09f + 0.12f * kotlin.math.abs(kotlin.math.sin(idx * 0.85)).toFloat()
                emit(AgentEvent.StreamToken(streamId = streamId, token = token, rms = rms))
                delay(14)
            }
            ensureActive()
            emit(AgentEvent.StreamFinished(streamId = streamId))
        }
    }
}

data class WorkerResult(
    val spokenSummary: String,
    val artifact: CanvasCard?
)

interface AgentWorkerExecutor {
    suspend fun execute(goal: String): WorkerResult
}

/** Silent background worker: executes tools off the UI thread and returns only the final result. */
class DefaultAgentWorkerExecutor : AgentWorkerExecutor {
    override suspend fun execute(goal: String): WorkerResult {
        delay(1400)
        return WorkerResult(
            spokenSummary = "Done. I finished handling \"$goal\" in the background and placed the result right below.",
            artifact = CanvasCard(
                title = "Result",
                body = "Completed \"$goal\" cleanly without exposing background logs."
            )
        )
    }
}

/** Phase 1 Canvas fallback orb used by [VoiceOrbAuto] below Android 13. */
@Composable
fun VoiceOrb(state: AgentState, level: Float, modifier: Modifier = Modifier) {
    val targetColor = when (state) {
        AgentState.IDLE -> Color(0xFF9A9A9C)
        AgentState.LISTENING -> Color(0xFF4D8AFF)
        AgentState.THINKING -> Color(0xFFA78BFA)
        AgentState.SPEAKING -> Color(0xFF22D3EE)
    }
    val glowColor by animateColorAsState(targetColor, tween(400), label = "fallbackColor")
    val loud by animateFloatAsState((level * 4f).coerceIn(0f, 1f), spring(), label = "fallbackLoud")

    Canvas(modifier.size(280.dp)) {
        val baseR = size.minDimension * 0.275f
        val r = baseR * (1f + loud * 0.14f)
        drawCircle(
            brush = Brush.radialGradient(
                listOf(glowColor.copy(alpha = 0.45f), Color.Transparent),
                center = center,
                radius = r * 1.6f
            ),
            radius = r * 1.6f,
            center = center
        )
        drawCircle(
            brush = Brush.radialGradient(
                listOf(glowColor.copy(alpha = 0.85f), Color(0xFF0B1020)),
                center = Offset(center.x - r * 0.25f, center.y - r * 0.25f),
                radius = r
            ),
            radius = r,
            center = center
        )
    }
}

@Composable
fun AppLogoBadge(
    remoteLogoUrl: String? = null,
    configured: Boolean = false,
    onClick: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var remoteBitmap by remember(remoteLogoUrl) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(remoteLogoUrl) {
        if (remoteLogoUrl.isNullOrBlank()) {
            remoteBitmap = null
            return@LaunchedEffect
        }
        remoteBitmap = withContext(Dispatchers.IO) {
            runCatching {
                URL(remoteLogoUrl).openStream().use { stream ->
                    BitmapFactory.decodeStream(stream)?.asImageBitmap()
                }
            }.getOrNull()
        }
    }

    val shape = RoundedCornerShape(10.dp)
    Box(modifier = modifier) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(shape)
                .liquidGlassInteractive(
                    cornerRadius = 10.dp,
                    tintColor = Color.White,
                    tintAlpha = 0.06f,
                    borderAlpha = 0.24f,
                    enablePull = true,
                    enableSwell = true
                )
                .clickable(role = Role.Button, onClick = onClick)
        ) {
            val bmp = remoteBitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = "App settings",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Image(
                    painter = painterResource(id = R.drawable.app_logo),
                    contentDescription = "App settings",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
        // Subtle status dot: green when connected, amber when API key is missing
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .size(9.dp)
                .clip(CircleShape)
                .background(if (configured) Color(0xFF22C55E) else Color(0xFFF59E0B))
                .border(1.5.dp, Color(0xFF080A10), CircleShape)
        )
    }
}

/**
 * Streamlined live-streaming screen:
 *  - Tapping [AppLogoBadge] opens API key, model, and 6-voice settings
 *  - Pure glowing shader orb ([ThoughtOrbAuto]) centered with no outer ring overlay
 *  - Glassmorphic status pill + [TextReveal] animated text + streaming response
 */
@Composable
fun CallScreen(
    controller: ReactiveAgentController,
    modifier: Modifier = Modifier,
    remoteLogoUrl: String? = null,
    llmConfig: LlmConfig = LlmConfig(),
    onSaveLlmConfig: (LlmConfig) -> Unit = {},
    onPreviewVoice: (VoicePreset) -> Unit = {},
    onMicClick: () -> Unit = {},
    onLiveToggle: () -> Unit = {},
    availableUpdate: AppReleaseInfo? = null,
    updateProgress: Float? = null,
    updateStatus: String? = null,
    checkingUpdate: Boolean = false,
    onCheckUpdate: () -> Unit = {},
    onInstallUpdate: () -> Unit = {},
    controlStore: AppControlStore? = null,
    historyStore: ConversationHistoryStore? = null,
    skillsStore: SkillsMemoryStore? = null,
    agentRunner: DeviceAgentRunner? = null,
    accessibilityConnected: Boolean = false
) {
    val ui by controller.uiState.collectAsState()
    var draft by remember { mutableStateOf("") }
    var showSettings by remember { mutableStateOf(false) }
    var showDrawer by remember { mutableStateOf(false) }
    var showPhoneControl by remember { mutableStateOf(false) }
    var showSkills by remember { mutableStateOf(false) }
    var showQuickTools by remember { mutableStateOf(false) }

    val controlPrefs by (controlStore?.state ?: remember { MutableStateFlow(AppControlPreferences()) }).collectAsState()
    val currentThread by (historyStore?.currentThread ?: remember { MutableStateFlow(ConversationThread()) }).collectAsState()
    val savedThreads by (historyStore?.savedThreads ?: remember { MutableStateFlow(emptyList()) }).collectAsState()
    val skills by (skillsStore?.skills ?: remember { MutableStateFlow(emptyList()) }).collectAsState()
    val routes by (skillsStore?.routes ?: remember { MutableStateFlow(emptyList()) }).collectAsState()
    val draftLesson by (skillsStore?.draftLesson ?: remember { MutableStateFlow(null) }).collectAsState()

    val runnerRunning by (agentRunner?.isRunning ?: remember { MutableStateFlow(false) }).collectAsState()
    val runnerPaused by (agentRunner?.isPaused ?: remember { MutableStateFlow(false) }).collectAsState()
    val runnerSteps by (agentRunner?.liveSteps ?: remember { MutableStateFlow(emptyList()) }).collectAsState()
    val pendingConfirmation by (agentRunner?.pendingConfirmation ?: remember { MutableStateFlow(null) }).collectAsState()

    val glassFill = Color.White.copy(alpha = 0.08f)
    val glassBorder = Color.White.copy(alpha = 0.14f)

    val glassEffects = remember { LiquidGlassEffectsController() }

    LiquidGlassGatherSweepContainer(
        controller = glassEffects,
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF080A10), Color(0xFF0D111B), Color(0xFF07090E))
                )
            )
            .systemBarsPadding()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                AppLogoBadge(
                    remoteLogoUrl = remoteLogoUrl,
                    configured = llmConfig.apiKey.isNotBlank() || llmConfig.provider == LlmProvider.CUSTOM,
                    onClick = { showSettings = true }
                )

                WorkspaceModePill(
                    mode = controlPrefs.workspaceMode,
                    accessibilityConnected = accessibilityConnected,
                    onSelect = { nextMode ->
                        controlStore?.update { it.copy(workspaceMode = nextMode) }
                        if (nextMode == WorkspaceMode.WATCH && !accessibilityConnected) {
                            showPhoneControl = true
                        }
                    }
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (availableUpdate != null || updateProgress != null) {
                        val badgeText = when {
                            updateProgress != null -> "Updating ${(updateProgress * 100).toInt()}%"
                            availableUpdate != null -> "v${availableUpdate.versionName}"
                            else -> ""
                        }
                        LiquidGlassBox(
                            cornerRadius = 18.dp,
                            tintColor = Color(0xFF22D3EE),
                            tintAlpha = 0.22f,
                            borderAlpha = 0.55f,
                            pulseKey = badgeText,
                            modifier = Modifier.clickable(
                                enabled = updateProgress == null,
                                role = Role.Button,
                                onClick = onInstallUpdate
                            )
                        ) {
                            Text(
                                text = badgeText,
                                color = Color(0xFFECFEFF),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }

                    LiquidGlassBox(
                        cornerRadius = 19.dp,
                        tintColor = Color.White,
                        tintAlpha = 0.08f,
                        borderAlpha = 0.20f,
                        modifier = Modifier
                            .size(38.dp)
                            .clickable(role = Role.Button) { showDrawer = true }
                    ) {
                        Text("☰", color = Color.White, fontSize = 16.sp)
                    }
                }
            }

            Spacer(Modifier.weight(0.24f))

            // Pure glowing ThoughtOrb directly in the center (no outer ring overlay)
            ThoughtOrbAuto(
                state = ui.agentState,
                level = ui.orbLevel,
                modifier = Modifier.size(210.dp)
            )

            Spacer(Modifier.height(12.dp))

            // Liquid Glass status pill with letter blur-from-dark reveal + pulse swell
            LiquidGlassBox(
                cornerRadius = 22.dp,
                tintColor = when (ui.agentState) {
                    AgentState.LISTENING -> Color(0xFF4D8AFF)
                    AgentState.THINKING -> Color(0xFFA78BFA)
                    AgentState.SPEAKING -> Color(0xFF22D3EE)
                    AgentState.IDLE -> Color.White
                },
                tintAlpha = if (ui.agentState == AgentState.IDLE) 0.08f else 0.16f,
                borderAlpha = if (ui.agentState == AgentState.IDLE) 0.18f else 0.36f,
                pulseKey = ui.statusLabel
            ) {
                Box(modifier = Modifier.padding(horizontal = 18.dp, vertical = 7.dp)) {
                    LiquidGlassLetterReveal(
                        text = ui.statusLabel,
                        color = Color.White.copy(alpha = 0.94f),
                        fontWeight = FontWeight.Medium,
                        fontSize = 14.sp
                    )
                }
            }

            Spacer(Modifier.height(18.dp))

            // Live streaming response + Freedive step receipts / interactive tools
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                pendingConfirmation?.let { confirm ->
                    LiquidGlassMorphCard(
                        visibleKey = confirm.description,
                        cornerRadius = 18.dp,
                        tintColor = Color(0xFFFBBF24),
                        tintAlpha = 0.16f,
                        borderAlpha = 0.55f,
                        triggerGatherOnAppear = true,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(confirm.title, color = Color(0xFFFBBF24), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        Text(confirm.description, color = Color.White, style = MaterialTheme.typography.bodyMedium)
                        LiquidGlassSlideToConfirm(
                            label = "Slide to confirm step",
                            onConfirm = confirm.onConfirm
                        )
                        TextButton(onClick = confirm.onCancel, modifier = Modifier.align(Alignment.End)) {
                            Text("Cancel", color = Color(0xFFFF6B6B))
                        }
                    }
                }

                val activeSteps = if (runnerRunning && runnerSteps.isNotEmpty()) runnerSteps else ui.taskSteps
                if (runnerRunning || activeSteps.isNotEmpty()) {
                    StepTimelineCard(
                        steps = activeSteps,
                        isRunning = runnerRunning,
                        isPaused = runnerPaused,
                        durationMs = ui.taskDurationMs,
                        onTogglePause = { agentRunner?.togglePause() },
                        onStop = {
                            agentRunner?.stopNow()
                            controller.interruptAndCancel()
                        }
                    )
                }

                if (ui.userTranscript.isBlank() && ui.streamedReply.isBlank() && ui.latestCard == null &&
                    ui.agentState != AgentState.THINKING && ui.inkStrokes.isEmpty() && ui.emailDraft == null && ui.timerSeconds == null
                ) {
                    val hasAnyKey = llmConfig.apiKey.isNotBlank() || llmConfig.provider == LlmProvider.CUSTOM
                    TextReveal(
                        text = if (!hasAnyKey) {
                            "Tap the logo to connect your API key."
                        } else if (controlPrefs.workspaceMode == WorkspaceMode.WATCH && !accessibilityConnected) {
                            "Enable Accessibility in Menu to control apps."
                        } else {
                            "Ready when you are."
                        },
                        highlights = if (!hasAnyKey) listOf("logo") else if (controlPrefs.workspaceMode == WorkspaceMode.WATCH && !accessibilityConnected) listOf("Accessibility") else listOf("Ready"),
                        preset = RevealPreset.RISE,
                        textAlign = TextAlign.Center,
                        color = Color.White.copy(alpha = 0.88f),
                        textStyle = MaterialTheme.typography.titleMedium
                    )
                }

                AnimatedVisibility(visible = ui.userTranscript.isNotBlank()) {
                    Text(
                        text = ui.userTranscript,
                        color = Color.White.copy(alpha = 0.52f),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center
                    )
                }

                AnimatedVisibility(
                    visible = ui.agentState == AgentState.THINKING && ui.streamedReply.isBlank(),
                    enter = fadeIn(tween(TransitionMotionTokens.DURATION_FAST_MS, easing = TransitionMotionTokens.EaseSmoothOut)),
                    exit = fadeOut(tween(TransitionMotionTokens.DURATION_QUICK_MS))
                ) {
                    ReasoningStream(
                        lines = ui.reasoningLines.ifEmpty {
                            listOf(
                                "Connecting low-latency audio stream…",
                                "Filtering near-field speech & context…",
                                "Routing intent to voice model…",
                                "Preparing spoken response…"
                            )
                        },
                        viewportHeight = 96.dp,
                        cardColor = glassFill,
                        borderColor = glassBorder
                    )
                }

                AnimatedVisibility(
                    visible = ui.streamedReply.isNotBlank(),
                    enter = fadeIn(tween(200)),
                    exit = fadeOut(tween(150))
                ) {
                    Text(
                        text = ui.streamedReply + if (ui.isStreaming) "▍" else "",
                        color = Color.White.copy(alpha = 0.95f),
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 8.dp)
                    )
                }

                ui.emailDraft?.let { (subj, body) ->
                    EmailDraftActionCard(
                        subject = subj,
                        body = body,
                        onDismiss = { controller.dismissEmailDraft() }
                    )
                }

                ui.timerSeconds?.let { sec ->
                    CountdownTimerCard(
                        totalSeconds = sec,
                        onDismiss = { controller.dismissTimerCard() }
                    )
                }

                if (ui.inkStrokes.isNotEmpty()) {
                    InkSketchCard(
                        strokes = ui.inkStrokes,
                        title = ui.inkTitle.ifBlank { "Luna Sketch" },
                        onDismiss = { controller.dismissInkCard() }
                    )
                }

                ui.latestCard?.let { card ->
                    LiquidGlassMorphCard(
                        visibleKey = card.id,
                        cornerRadius = 18.dp,
                        tintColor = Color(0xFF1E293B),
                        tintAlpha = 0.30f,
                        borderAlpha = 0.24f,
                        triggerGatherOnAppear = true,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        TextReveal(
                            text = card.title,
                            preset = RevealPreset.RISE,
                            trigger = card.id,
                            color = Color.White,
                            textStyle = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = card.body,
                            color = Color.White.copy(alpha = 0.76f),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }

            // Liquid Glass bottom bar with Gooey Cohesion cluster (Send/Stop + Mic + Live Sparkle)
            LiquidGlassBox(
                cornerRadius = 30.dp,
                tintColor = if (ui.isLiveMode) Color(0xFF22D3EE) else Color.White,
                tintAlpha = if (ui.isLiveMode) 0.11f else 0.08f,
                borderAlpha = if (ui.isLiveMode) 0.34f else 0.18f,
                enablePull = false,
                enableSwell = false,
                pulseKey = ui.isLiveMode,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    TextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier.weight(1f),
                        placeholder = {
                            Text(
                                if (controlPrefs.workspaceMode == WorkspaceMode.WATCH) "Ask Luna or control apps…" else "Talk or type…",
                                color = Color.White.copy(alpha = 0.45f)
                            )
                        },
                        singleLine = true,
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White
                        )
                    )

                    if (draft.isNotBlank()) {
                        LiquidGlassBox(
                            cornerRadius = 18.dp,
                            tintColor = Color(0xFF2B5CFF),
                            tintAlpha = 0.45f,
                            borderAlpha = 0.45f,
                            modifier = Modifier.clickable(role = Role.Button) {
                                glassEffects.triggerGather(accent = Color(0xFF38BDF8))
                                controller.submitVoiceOrText(draft)
                                draft = ""
                            }
                        ) {
                            Text(
                                "Send",
                                color = Color.White,
                                style = MaterialTheme.typography.labelLarge,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                            )
                        }
                    } else if (runnerRunning || (!ui.isLiveMode && (ui.agentState == AgentState.THINKING || ui.agentState == AgentState.SPEAKING))) {
                        LiquidGlassBox(
                            cornerRadius = 18.dp,
                            tintColor = Color(0xFFEF4444),
                            tintAlpha = 0.35f,
                            borderAlpha = 0.45f,
                            modifier = Modifier.clickable(role = Role.Button) {
                                agentRunner?.stopNow()
                                controller.interruptAndCancel()
                            }
                        ) {
                            Text(
                                "Stop",
                                color = Color(0xFFFF8A8A),
                                style = MaterialTheme.typography.labelLarge,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                            )
                        }
                    }

                    LiquidGlassGooeyCluster(
                        showDroplet = true,
                        liveActive = ui.isLiveMode,
                        dropletTint = if (ui.isDictating && !ui.isLiveMode) Color(0xFF4D8AFF) else Color(0xFF334155),
                        mainTint = Color(0xFF22D3EE)
                    ) {
                        MicOutlineButton(
                            active = ui.isDictating && !ui.isLiveMode,
                            onClick = {
                                glassEffects.triggerGather(accent = Color(0xFF4D8AFF))
                                onMicClick()
                            }
                        )

                        LiveVoiceSparkleButton(
                            active = ui.isLiveMode,
                            onClick = {
                                glassEffects.triggerSweep(accent = Color(0xFF22D3EE))
                                onLiveToggle()
                            }
                        )
                    }
                }
            }
        }

        LiquidGlassToasterHost(
            controller = glassEffects,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 60.dp)
        )

        if (showDrawer) {
            WorkspaceDrawerDialog(
                currentThread = currentThread,
                savedThreads = savedThreads,
                accessibilityConnected = accessibilityConnected,
                onNewChat = { temp ->
                    historyStore?.startNewChat(temporary = temp)
                    controller.clearDisplayState()
                    glassEffects.showToast("New Conversation", if (temp) "Temporary chat active" else "Started fresh", Color(0xFF38BDF8))
                },
                onSelectThread = { id ->
                    historyStore?.selectThread(id)
                    historyStore?.currentThread?.value?.let { controller.loadConversationThread(it) }
                },
                onDeleteThread = { id -> historyStore?.deleteThread(id) },
                onOpenPhoneControl = { showPhoneControl = true },
                onOpenSkills = { showSkills = true },
                onOpenQuickTools = { showQuickTools = true },
                onOpenModelVoice = { showSettings = true },
                onDismiss = { showDrawer = false }
            )
        }

        if (showPhoneControl) {
            PhoneControlSetupDialog(
                prefs = controlPrefs,
                accessibilityConnected = accessibilityConnected,
                onUpdatePrefs = { transform -> controlStore?.update(transform) },
                onDismiss = { showPhoneControl = false }
            )
        }

        if (showSkills) {
            SkillsAndMemoryDialog(
                prefs = controlPrefs,
                skills = skills,
                routes = routes,
                draftLesson = draftLesson,
                onUpdatePrefs = { transform -> controlStore?.update(transform) },
                onSaveSkill = { sk -> skillsStore?.saveSkill(sk) },
                onToggleSkill = { id, en -> skillsStore?.toggleSkill(id, en) },
                onDeleteSkill = { id -> skillsStore?.deleteSkill(id) },
                onDismissDraft = { skillsStore?.dismissDraftLesson() },
                onTogglePauseAppRoutes = { pkg, p -> skillsStore?.togglePauseAppRoutes(pkg, p) },
                onForgetAppRoutes = { pkg -> skillsStore?.forgetAppRoutes(pkg) },
                onClearAll = { skillsStore?.clearAll() },
                onDismiss = { showSkills = false }
            )
        }

        if (showQuickTools) {
            QuickToolsCatalogDialog(
                onRunCommand = { cmd -> controller.submitVoiceOrText(cmd) },
                onDismiss = { showQuickTools = false }
            )
        }

        if (showSettings) {
            LlmSettingsDialog(
                initial = llmConfig,
                onPreviewVoice = onPreviewVoice,
                onDismiss = { showSettings = false },
                onSave = { updated ->
                    onSaveLlmConfig(updated)
                    showSettings = false
                    glassEffects.showToast("Settings Saved", "${updated.provider.displayName} • ${updated.voicePreset.displayName}", Color(0xFF22D3EE))
                },
                availableUpdate = availableUpdate,
                updateProgress = updateProgress,
                updateStatus = updateStatus,
                checkingUpdate = checkingUpdate,
                onCheckUpdate = onCheckUpdate,
                onInstallUpdate = onInstallUpdate
            )
        }

        var showOpeningLogo by remember { mutableStateOf(true) }
        if (showOpeningLogo) {
            OpeningLogoOverlay(onFinished = { showOpeningLogo = false })
        }
    }
}

object OpeningLogoTiming {
    const val ENTRANCE_MS = 900L
    const val SHOWCASE_MS = 2550L
    const val EXIT_MS = 550L
    const val TOTAL_MS = ENTRANCE_MS + SHOWCASE_MS + EXIT_MS
}

@Composable
private fun OpeningLogoOverlay(onFinished: () -> Unit) {
    val appleEaseOut = remember { androidx.compose.animation.core.CubicBezierEasing(0.16f, 1f, 0.3f, 1f) }
    val logoScale = remember { Animatable(0.78f) }
    val logoOffsetY = remember { Animatable(18f) }
    val logoAlpha = remember { Animatable(0f) }
    val rimSweep = remember { Animatable(0f) }
    val rimAlpha = remember { Animatable(1f) }
    val sheenOffset = remember { Animatable(-0.7f) }
    val auraScale = remember { Animatable(0.65f) }
    val auraAlpha = remember { Animatable(0f) }
    val titleAlpha = remember { Animatable(0f) }
    val titleOffsetY = remember { Animatable(12f) }
    val titleSpacing = remember { Animatable(5.5f) }
    val dividerWidth = remember { Animatable(0f) }
    val pulseProgress = remember { Animatable(0f) }
    val overlayAlpha = remember { Animatable(1f) }
    var dismissed by remember { mutableStateOf(false) }

    LaunchedEffect(dismissed) {
        if (dismissed) {
            overlayAlpha.animateTo(
                targetValue = 0f,
                animationSpec = tween(220, easing = TransitionMotionTokens.EaseSmoothOut)
            )
            onFinished()
            return@LaunchedEffect
        }

        // Beat 1 (0 -> 900ms): Lunar crescent rim draw + crisp entrance settle
        launch {
            logoAlpha.animateTo(1f, animationSpec = tween(420, easing = appleEaseOut))
        }
        launch {
            logoOffsetY.animateTo(0f, animationSpec = tween(720, easing = appleEaseOut))
        }
        launch {
            logoScale.animateTo(1f, animationSpec = tween(820, easing = appleEaseOut))
        }
        launch {
            auraAlpha.animateTo(0.65f, animationSpec = tween(800, easing = appleEaseOut))
        }
        launch {
            auraScale.animateTo(1f, animationSpec = tween(900, easing = appleEaseOut))
        }
        launch {
            rimSweep.animateTo(360f, animationSpec = tween(900, easing = appleEaseOut))
            rimAlpha.animateTo(0.18f, animationSpec = tween(600, easing = TransitionMotionTokens.EaseSmoothOut))
        }

        delay(OpeningLogoTiming.ENTRANCE_MS)

        // Beat 2 & 3 (900ms -> 3450ms): Silk sheen + Luna AI typography + subtle outer pulse
        launch {
            delay(120L)
            sheenOffset.animateTo(1.7f, animationSpec = tween(950, easing = appleEaseOut))
        }
        launch {
            delay(180L)
            launch { titleAlpha.animateTo(1f, animationSpec = tween(520, easing = appleEaseOut)) }
            launch { titleOffsetY.animateTo(0f, animationSpec = tween(520, easing = appleEaseOut)) }
            titleSpacing.animateTo(1.2f, animationSpec = tween(760, easing = appleEaseOut))
        }
        launch {
            delay(460L)
            dividerWidth.animateTo(1f, animationSpec = tween(520, easing = appleEaseOut))
        }
        launch {
            delay(900L)
            pulseProgress.animateTo(1f, animationSpec = tween(1400, easing = TransitionMotionTokens.EaseSmoothOut))
        }
        launch {
            delay(750L)
            auraScale.animateTo(1.10f, animationSpec = tween(900, easing = TransitionMotionTokens.EaseSmoothOut))
            auraScale.animateTo(1.0f, animationSpec = tween(900, easing = TransitionMotionTokens.EaseSmoothOut))
        }

        delay(OpeningLogoTiming.SHOWCASE_MS)

        // Beat 4 (3450ms -> 4000ms): Calm depth hand-off to center orb
        launch {
            logoScale.animateTo(0.93f, animationSpec = tween(OpeningLogoTiming.EXIT_MS.toInt(), easing = TransitionMotionTokens.EaseSmoothOut))
        }
        overlayAlpha.animateTo(
            targetValue = 0f,
            animationSpec = tween(OpeningLogoTiming.EXIT_MS.toInt(), easing = TransitionMotionTokens.EaseSmoothOut)
        )
        onFinished()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = overlayAlpha.value }
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF05060B), Color(0xFF0A0E18), Color(0xFF05060B))
                )
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { dismissed = true }
            ),
        contentAlignment = Alignment.Center
    ) {
        // Subtle ambient lunar aura (crimson + silver-indigo)
        Canvas(
            modifier = Modifier
                .size(280.dp)
                .graphicsLayer {
                    scaleX = auraScale.value
                    scaleY = auraScale.value
                    alpha = auraAlpha.value
                }
        ) {
            val center = Offset(size.width / 2f, size.height / 2f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0xFFFF1F5A).copy(alpha = 0.22f),
                        Color(0xFF6366F1).copy(alpha = 0.14f),
                        Color.Transparent
                    ),
                    center = center,
                    radius = size.minDimension * 0.48f
                ),
                center = center,
                radius = size.minDimension * 0.48f
            )
        }

        // Single clean lunar pulse & perimeter rim
        Canvas(modifier = Modifier.size(220.dp)) {
            val center = Offset(size.width / 2f, size.height / 2f)

            val p = pulseProgress.value
            if (p > 0f && p < 1f) {
                val r = 56.dp.toPx() + p * 48.dp.toPx()
                drawCircle(
                    color = Color.White.copy(alpha = (1f - p) * 0.24f),
                    radius = r,
                    center = center,
                    style = Stroke(width = 1.2.dp.toPx())
                )
            }

            if (rimSweep.value > 0f) {
                val ringRadius = 60.dp.toPx()
                drawArc(
                    brush = Brush.sweepGradient(
                        listOf(
                            Color.White.copy(alpha = 0.10f),
                            Color.White.copy(alpha = 0.85f),
                            Color(0xFFFF2D55),
                            Color.White.copy(alpha = 0.10f)
                        )
                    ),
                    startAngle = -90f,
                    sweepAngle = rimSweep.value,
                    useCenter = false,
                    topLeft = Offset(center.x - ringRadius, center.y - ringRadius),
                    size = Size(ringRadius * 2f, ringRadius * 2f),
                    style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round),
                    alpha = rimAlpha.value * logoAlpha.value
                )
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            Box(
                modifier = Modifier.graphicsLayer {
                    scaleX = logoScale.value
                    scaleY = logoScale.value
                    translationY = logoOffsetY.value
                    alpha = logoAlpha.value
                }
            ) {
                Surface(
                    shape = RoundedCornerShape(28.dp),
                    color = Color(0xFF0E1320),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.22f)),
                    shadowElevation = 24.dp,
                    modifier = Modifier.size(104.dp)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.app_logo),
                        contentDescription = "Luna AI opening logo",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .drawWithContent {
                                drawContent()
                                val pos = sheenOffset.value
                                if (pos > -0.65f && pos < 1.65f) {
                                    val w = size.width
                                    val h = size.height
                                    val band = w * 0.45f
                                    val startX = pos * (w + band) - band
                                    drawRect(
                                        brush = Brush.linearGradient(
                                            colors = listOf(
                                                Color.Transparent,
                                                Color.White.copy(alpha = 0.22f),
                                                Color.Transparent
                                            ),
                                            start = Offset(startX, 0f),
                                            end = Offset(startX + band, h)
                                        )
                                    )
                                }
                            }
                    )
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.graphicsLayer {
                    alpha = titleAlpha.value
                    translationY = titleOffsetY.value
                }
            ) {
                Text(
                    text = "LUNA AI",
                    color = Color.White.copy(alpha = 0.96f),
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = titleSpacing.value.sp
                )

                Box(
                    modifier = Modifier
                        .width((44f * dividerWidth.value).dp)
                        .height(1.5.dp)
                        .background(
                            Brush.horizontalGradient(
                                listOf(
                                    Color.Transparent,
                                    Color(0xFFFF2D55).copy(alpha = 0.85f),
                                    Color.Transparent
                                )
                            )
                        )
                )
            }
        }
    }
}

@Composable
fun LlmSettingsDialog(
    initial: LlmConfig,
    onPreviewVoice: (VoicePreset) -> Unit,
    onDismiss: () -> Unit,
    onSave: (LlmConfig) -> Unit,
    onDiscoverModels: suspend (String, String) -> Result<DiscoveredModels> = { key, url ->
        ModelDiscoveryService.discoverModels(apiKey = key, baseUrl = url)
    },
    availableUpdate: AppReleaseInfo? = null,
    updateProgress: Float? = null,
    updateStatus: String? = null,
    checkingUpdate: Boolean = false,
    onCheckUpdate: () -> Unit = {},
    onInstallUpdate: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    var provider by remember(initial) { mutableStateOf(initial.provider) }
    var apiKey by remember(initial) { mutableStateOf(initial.apiKey) }
    var model by remember(initial) { mutableStateOf(initial.model) }
    var baseUrl by remember(initial) { mutableStateOf(initial.baseUrl) }
    var voicePreset by remember(initial) { mutableStateOf(initial.voicePreset) }
    var detectingModels by remember { mutableStateOf(false) }
    var detectStatus by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF111521),
        titleContentColor = Color.White,
        textContentColor = Color.White,
        title = {
            Text("Model & Voice Settings", style = MaterialTheme.typography.titleMedium)
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    "Provider",
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.7f)
                )
                LlmProvider.entries.chunked(3).forEach { rowProviders ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        rowProviders.forEach { p ->
                            val selected = p == provider
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .liquidGlassInteractive(
                                        cornerRadius = 10.dp,
                                        tintColor = if (selected) Color(0xFF2B5CFF) else Color.White,
                                        tintAlpha = if (selected) 0.48f else 0.08f,
                                        borderAlpha = if (selected) 0.52f else 0.14f,
                                        pulseKey = selected
                                    )
                                    .clickable(role = Role.Button) {
                                        if (provider != p) {
                                            if (model == provider.defaultModel) model = p.defaultModel
                                            if (baseUrl == provider.defaultBaseUrl) baseUrl = p.defaultBaseUrl
                                            provider = p
                                            detectStatus = null
                                        }
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = p.displayName,
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelMedium,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(vertical = 10.dp, horizontal = 6.dp)
                                )
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = apiKey,
                    onValueChange = {
                        apiKey = it
                        detectStatus = null
                    },
                    label = { Text(if (provider == LlmProvider.CUSTOM) "API Key (optional for local 127.0.0.1)" else "Paste API Key") },
                    placeholder = { Text("AIza... / sk-ant-... / sk-...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                if (provider == LlmProvider.GEMINI) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = {
                                val trimmedKey = apiKey.trim()
                                if (trimmedKey.isEmpty()) {
                                    detectStatus = "Paste your Gemini API key first."
                                    return@OutlinedButton
                                }
                                detectingModels = true
                                detectStatus = "Testing key & discovering models..."
                                scope.launch {
                                    val result = onDiscoverModels(trimmedKey, baseUrl)
                                    detectingModels = false
                                    result.onSuccess { discovered ->
                                        discovered.bestTextModel?.let { model = it }
                                        val liveLabel = discovered.bestLiveModel ?: "auto-fallback"
                                        val textLabel = discovered.bestTextModel ?: model
                                        detectStatus = "OK • Live: $liveLabel • Text: $textLabel"
                                    }.onFailure { err ->
                                        detectStatus = err.message ?: "Model discovery failed"
                                    }
                                }
                            },
                            enabled = !detectingModels,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (detectingModels) "Testing Key..." else "Test Key & Auto-Detect Models")
                        }
                    }
                    detectStatus?.let { statusMsg ->
                        Text(
                            text = statusMsg,
                            color = if (statusMsg.startsWith("OK")) Color(0xFF4ADE80) else Color(0xFFFCA5A5),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }

                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("Model") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                val quickModels = provider.suggestedModels.take(2)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    quickModels.forEach { presetModel ->
                        val active = model == presetModel
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .liquidGlassInteractive(
                                    cornerRadius = 8.dp,
                                    tintColor = if (active) Color(0xFF2B5CFF) else Color.White,
                                    tintAlpha = if (active) 0.36f else 0.06f,
                                    borderAlpha = if (active) 0.50f else 0.12f,
                                    pulseKey = active
                                )
                                .clickable(role = Role.Button) { model = presetModel },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = presetModel,
                                color = Color.White,
                                style = MaterialTheme.typography.labelSmall,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(vertical = 6.dp, horizontal = 6.dp)
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("Base URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Text(
                    "Voice (tap to preview)",
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.7f)
                )

                VoicePreset.entries.chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        pair.forEach { preset ->
                            val selected = preset == voicePreset
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .liquidGlassInteractive(
                                        cornerRadius = 12.dp,
                                        tintColor = if (selected) Color(0xFF22D3EE) else Color.White,
                                        tintAlpha = if (selected) 0.22f else 0.06f,
                                        borderAlpha = if (selected) 0.65f else 0.14f,
                                        pulseKey = selected
                                    )
                                    .clickable(role = Role.Button) {
                                        voicePreset = preset
                                        onPreviewVoice(preset)
                                    }
                            ) {
                                Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                                    Text(
                                        text = preset.displayName,
                                        color = Color.White,
                                        style = MaterialTheme.typography.labelLarge
                                    )
                                    Text(
                                        text = preset.genderLabel,
                                        color = Color.White.copy(alpha = 0.65f),
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(color = Color.White.copy(alpha = 0.1f))

                Text(
                    "App Updates (v${BuildConfig.VERSION_NAME})",
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.7f)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onCheckUpdate,
                        enabled = !checkingUpdate && updateProgress == null,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (checkingUpdate) "Checking..." else "Check Updates")
                    }
                    if (availableUpdate != null) {
                        Button(
                            onClick = onInstallUpdate,
                            enabled = updateProgress == null,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                if (updateProgress != null) {
                                    "${(updateProgress * 100).toInt()}%"
                                } else {
                                    "Install v${availableUpdate.versionName}"
                                }
                            )
                        }
                    }
                }

                if (updateProgress != null) {
                    LinearProgressIndicator(
                        progress = { updateProgress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                updateStatus?.let { msg ->
                    Text(
                        text = msg,
                        color = if (msg.contains("ready", ignoreCase = true) || msg.contains("up to date", ignoreCase = true)) {
                            Color(0xFF4ADE80)
                        } else {
                            Color(0xFF93C5FD)
                        },
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        LlmConfig(
                            provider = provider,
                            apiKey = apiKey,
                            model = model,
                            baseUrl = baseUrl,
                            voicePreset = voicePreset
                        )
                    )
                }
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = Color.White.copy(alpha = 0.75f))
            }
        }
    )
}

@Composable
fun MicOutlineButton(
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tint = if (active) Color(0xFF4D8AFF) else Color(0xFF9CA3AF)
    Box(
        modifier = modifier
            .size(42.dp)
            .liquidGlassInteractive(
                cornerRadius = 21.dp,
                tintColor = if (active) Color(0xFF4D8AFF) else Color.White,
                tintAlpha = if (active) 0.22f else 0.06f,
                borderAlpha = if (active) 0.48f else 0.16f,
                enablePull = true,
                enableSwell = true,
                pulseKey = active
            )
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(22.dp)) {
            val strokePx = 1.9.dp.toPx()
            val capW = size.width * 0.28f
            val capH = size.height * 0.44f
            val capLeft = (size.width - capW) / 2f
            val capTop = size.height * 0.12f

            drawRoundRect(
                color = tint,
                topLeft = Offset(capLeft, capTop),
                size = Size(capW, capH),
                cornerRadius = CornerRadius(capW / 2f, capW / 2f),
                style = Stroke(width = strokePx)
            )

            val arcW = size.width * 0.56f
            val arcLeft = (size.width - arcW) / 2f
            val arcTop = size.height * 0.24f
            drawArc(
                color = tint,
                startAngle = 0f,
                sweepAngle = 180f,
                useCenter = false,
                topLeft = Offset(arcLeft, arcTop),
                size = Size(arcW, size.height * 0.46f),
                style = Stroke(width = strokePx, cap = StrokeCap.Round)
            )

            val stemTop = arcTop + size.height * 0.46f
            drawLine(
                color = tint,
                start = Offset(size.width / 2f, stemTop),
                end = Offset(size.width / 2f, size.height * 0.88f),
                strokeWidth = strokePx,
                cap = StrokeCap.Round
            )
        }
    }
}

@Composable
fun LiveVoiceSparkleButton(
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bgColor by animateColorAsState(
        targetValue = if (active) Color(0xFF22D3EE) else Color.White,
        animationSpec = tween(220),
        label = "liveBtnBg"
    )
    val iconColor = Color(0xFF0B0D13)

    Box(
        modifier = modifier
            .size(46.dp)
            .liquidGlassInteractive(
                cornerRadius = 23.dp,
                tintColor = bgColor,
                tintAlpha = 0.92f,
                borderAlpha = if (active) 0.78f else 0.46f,
                enablePull = true,
                enableSwell = true,
                pulseKey = active
            )
            .then(
                if (active) Modifier.border(2.dp, Color.White.copy(alpha = 0.8f), CircleShape)
                else Modifier
            )
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(24.dp)) {
            val w = size.width
            val h = size.height
            val cx = w * 0.43f
            val cy = h * 0.56f
            val barStroke = 2.6.dp.toPx()

            // Left medium bar
            drawLine(
                color = iconColor,
                start = Offset(cx - w * 0.18f, cy - h * 0.14f),
                end = Offset(cx - w * 0.18f, cy + h * 0.14f),
                strokeWidth = barStroke,
                cap = StrokeCap.Round
            )
            // Center tall bar
            drawLine(
                color = iconColor,
                start = Offset(cx, cy - h * 0.24f),
                end = Offset(cx, cy + h * 0.24f),
                strokeWidth = barStroke,
                cap = StrokeCap.Round
            )
            // Right short bar
            drawLine(
                color = iconColor,
                start = Offset(cx + w * 0.18f, cy - h * 0.08f),
                end = Offset(cx + w * 0.18f, cy + h * 0.08f),
                strokeWidth = barStroke,
                cap = StrokeCap.Round
            )

            // 4-point sparkle star in top-right
            val sx = w * 0.76f
            val sy = h * 0.24f
            val sr = w * 0.20f
            val star = Path().apply {
                moveTo(sx, sy - sr)
                quadraticTo(sx, sy, sx + sr, sy)
                quadraticTo(sx, sy, sx, sy + sr)
                quadraticTo(sx, sy, sx - sr, sy)
                quadraticTo(sx, sy, sx, sy - sr)
                close()
            }
            drawPath(path = star, color = iconColor)
        }
    }
}


