package com.example.voiceagent

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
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
    val latestCard: CanvasCard? = null
)

interface StreamingModelGateway {
    fun streamResponse(prompt: String): Flow<String>
}

class LocalDemoModelGateway : StreamingModelGateway {
    override fun streamResponse(prompt: String): Flow<String> = flow {
        val text = "I heard you — connect GeminiSseModelGateway in LiveModelBridge.kt to stream live model tokens here."
        text.split(" ").forEachIndexed { idx, word ->
            emit(if (idx == 0) word else " $word")
            delay(55)
        }
    }
}

/**
 * Streamlined dual-loop controller:
 *  - Background workers execute silently during [AgentState.THINKING] (no internal logs exposed to UI).
 *  - Transitions straight from THINKING into [AgentState.SPEAKING] with live token-by-token text streaming.
 *  - Epoch guards (`activeStreamId`, `activeTaskId`) ensure stale queued events never overwrite a barge-in.
 */
class ReactiveAgentController(
    private val scope: CoroutineScope,
    private val workerExecutor: AgentWorkerExecutor = DefaultAgentWorkerExecutor(),
    private val modelGateway: StreamingModelGateway = LocalDemoModelGateway()
) {
    private val _events = MutableSharedFlow<AgentEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    private val _uiState = MutableStateFlow(AgentUiState())
    val uiState: StateFlow<AgentUiState> = _uiState.asStateFlow()

    private var activeWorkerJob: Job? = null
    private var activeStreamJob: Job? = null
    private var activeStreamId: Long = 0L
    private var activeTaskId: String? = null

    init {
        scope.launch {
            _events.collect { event ->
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
        _events.tryEmit(event)
    }

    fun submitVoiceOrText(input: String) {
        emit(AgentEvent.UserUtterance(transcript = input, isFinal = true))
    }

    fun interruptAndCancel() {
        emit(AgentEvent.BargeInInterrupt)
    }

    private fun handleVoiceFrame(frame: AgentEvent.VoiceFrame) {
        val current = _uiState.value
        if (frame.isSpeaking && current.agentState == AgentState.SPEAKING) {
            handleBargeIn()
            return
        }
        if (frame.isSpeaking || current.agentState == AgentState.LISTENING) {
            _uiState.update {
                it.copy(
                    agentState = AgentState.LISTENING,
                    statusLabel = "Listening",
                    orbLevel = frame.rms.coerceIn(0f, 0.25f)
                )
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

        if (text.equals("stop", ignoreCase = true) || text.equals("cancel", ignoreCase = true)) {
            handleBargeIn()
            streamReply("Stopped.")
            return
        }

        _uiState.update {
            it.copy(
                userTranscript = text,
                streamedReply = "",
                latestCard = null
            )
        }

        if (requiresBackgroundTools(text)) {
            runSilentWorker(goal = text)
        } else {
            streamFromGateway(prompt = text)
        }
    }

    private fun runSilentWorker(goal: String) {
        activeWorkerJob?.cancel()
        activeStreamJob?.cancel()
        activeStreamId++

        val taskId = UUID.randomUUID().toString()
        activeTaskId = taskId

        // Only expose clean Thinking state; worker internals stay hidden
        _uiState.update {
            it.copy(
                agentState = AgentState.THINKING,
                statusLabel = "Thinking",
                orbLevel = 0.03f,
                isStreaming = false
            )
        }

        activeWorkerJob = scope.launch(Dispatchers.IO) {
            try {
                val result = workerExecutor.execute(goal = goal)
                ensureActive()
                emit(AgentEvent.WorkerCompleted(taskId, result.spokenSummary, result.artifact))
            } catch (_: CancellationException) {
                // Cleanly aborted on barge-in
            } catch (t: Throwable) {
                emit(AgentEvent.WorkerFailed(taskId, t.message ?: "Something went wrong."))
            }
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
        streamReply("I ran into a problem: ${event.reason}")
    }

    private fun handleStreamToken(event: AgentEvent.StreamToken) {
        if (event.streamId != activeStreamId) return
        _uiState.update {
            it.copy(
                agentState = AgentState.SPEAKING,
                statusLabel = "Speaking",
                orbLevel = event.rms.coerceIn(0f, 0.25f),
                streamedReply = it.streamedReply + event.token,
                isStreaming = true
            )
        }
    }

    private fun handleStreamFinished(event: AgentEvent.StreamFinished) {
        if (event.streamId != activeStreamId) return
        _uiState.update {
            it.copy(
                agentState = AgentState.IDLE,
                statusLabel = "Ready",
                orbLevel = 0f,
                isStreaming = false
            )
        }
    }

    private fun handleBargeIn() {
        activeStreamId++
        activeTaskId = null
        activeStreamJob?.cancel()
        activeWorkerJob?.cancel()
        _uiState.update {
            it.copy(
                agentState = AgentState.LISTENING,
                statusLabel = "Listening",
                orbLevel = 0f,
                isStreaming = false
            )
        }
    }

    private fun streamFromGateway(prompt: String) {
        activeStreamJob?.cancel()
        val streamId = ++activeStreamId
        _uiState.update {
            it.copy(
                agentState = AgentState.THINKING,
                statusLabel = "Thinking",
                orbLevel = 0.03f,
                streamedReply = "",
                isStreaming = true
            )
        }

        activeStreamJob = scope.launch(Dispatchers.IO) {
            try {
                var idx = 0
                modelGateway.streamResponse(prompt).collect { token ->
                    ensureActive()
                    val rms = 0.09f + 0.12f * kotlin.math.abs(kotlin.math.sin(idx * 0.85)).toFloat()
                    idx++
                    emit(AgentEvent.StreamToken(streamId = streamId, token = token, rms = rms))
                }
                ensureActive()
                emit(AgentEvent.StreamFinished(streamId = streamId))
            } catch (_: CancellationException) {
                // Aborted by barge-in
            } catch (t: Throwable) {
                emit(AgentEvent.StreamToken(streamId, "Connection error: ${t.message ?: "unknown"}", 0.05f))
                emit(AgentEvent.StreamFinished(streamId))
            }
        }
    }

    private fun streamReply(fullText: String) {
        activeStreamJob?.cancel()
        val streamId = ++activeStreamId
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
                delay(58)
            }
            ensureActive()
            emit(AgentEvent.StreamFinished(streamId = streamId))
        }
    }

    private fun requiresBackgroundTools(text: String): Boolean {
        val lower = text.lowercase()
        return listOf("search", "research", "file", "edit", "read", "write", "analyze", "patch", "build")
            .any { it in lower }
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
    Box(
        modifier = modifier
            .size(34.dp)
            .clip(shape)
            .border(1.dp, Color.White.copy(alpha = 0.16f), shape)
    ) {
        val bmp = remoteBitmap
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = "App logo",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Image(
                painter = painterResource(id = R.drawable.app_logo),
                contentDescription = "App logo",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

/**
 * Streamlined live-streaming screen:
 *  - Top-left [AppLogoBadge] (updates via rebuild or optional [remoteLogoUrl])
 *  - Glowing shader orb ([ThoughtOrbAuto]) inside a circular liquid-glass frame
 *  - Glassmorphic status pill
 *  - Live streaming assistant text alongside the orb (background worker internals stay hidden)
 */
@Composable
fun CallScreen(
    controller: ReactiveAgentController,
    modifier: Modifier = Modifier,
    remoteLogoUrl: String? = null
) {
    val ui by controller.uiState.collectAsState()
    var draft by remember { mutableStateOf("") }

    val glassFill = Color.White.copy(alpha = 0.08f)
    val glassBorder = Color.White.copy(alpha = 0.14f)

    Box(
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
                horizontalArrangement = Arrangement.Start,
                verticalAlignment = Alignment.CenterVertically
            ) {
                AppLogoBadge(remoteLogoUrl = remoteLogoUrl)
            }

            Spacer(Modifier.weight(0.28f))

            // Refracting ThoughtOrb inside a circular liquid-glass bubble
            Surface(
                shape = CircleShape,
                color = glassFill,
                border = BorderStroke(1.dp, glassBorder),
                modifier = Modifier.size(196.dp)
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                    ThoughtOrbAuto(
                        state = ui.agentState,
                        level = ui.orbLevel,
                        modifier = Modifier.size(168.dp)
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            // Glassmorphic status pill (Ready / Listening / Thinking / Speaking)
            Surface(
                shape = CircleShape,
                color = glassFill,
                border = BorderStroke(1.dp, glassBorder)
            ) {
                AnimatedContent(
                    targetState = ui.statusLabel,
                    transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(180)) },
                    label = "statusPill"
                ) { label ->
                    Text(
                        text = label,
                        color = Color.White.copy(alpha = 0.92f),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp)
                    )
                }
            }

            Spacer(Modifier.height(22.dp))

            // Live streaming response + user prompt (no noisy worker logs)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                AnimatedVisibility(visible = ui.userTranscript.isNotBlank()) {
                    Text(
                        text = ui.userTranscript,
                        color = Color.White.copy(alpha = 0.52f),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center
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

                ui.latestCard?.let { card ->
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = glassFill,
                        border = BorderStroke(1.dp, glassBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = card.title,
                                color = Color.White,
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = card.body,
                                color = Color.White.copy(alpha = 0.72f),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                }
            }

            // Glassmorphic bottom bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(28.dp))
                    .background(glassFill)
                    .border(1.dp, glassBorder, RoundedCornerShape(28.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.weight(1f),
                    placeholder = {
                        Text("Talk or type…", color = Color.White.copy(alpha = 0.45f))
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

                if (ui.agentState == AgentState.THINKING || ui.agentState == AgentState.SPEAKING) {
                    TextButton(onClick = { controller.interruptAndCancel() }) {
                        Text("Stop", color = Color(0xFFFF6B6B))
                    }
                } else {
                    Button(
                        onClick = {
                            if (draft.isNotBlank()) {
                                controller.submitVoiceOrText(draft)
                                draft = ""
                            }
                        },
                        shape = CircleShape
                    ) {
                        Text("Send")
                    }
                }
            }
        }
    }
}
