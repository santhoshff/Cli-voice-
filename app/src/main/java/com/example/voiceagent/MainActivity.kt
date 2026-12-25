package com.example.voiceagent

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.SpeechRecognizer
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val initialPendingGoal = intent?.getStringExtra("luna_pending_goal")?.trim().orEmpty()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                VoiceAgentRoot(initialPendingGoal = initialPendingGoal)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }
}

@Composable
private fun VoiceAgentRoot(initialPendingGoal: String = "") {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val settingsStore = remember(context) {
        LlmSettingsStore(context = context, buildTimeGeminiKey = BuildConfig.GEMINI_API_KEY)
    }
    val controlStore = remember(context) { AppControlStore(context) }
    val historyStore = remember(context) { ConversationHistoryStore(context) }
    val skillsStore = remember(context) { SkillsMemoryStore(context) }

    val agentRunner = remember(context, scope, settingsStore, controlStore, skillsStore, historyStore) {
        DeviceAgentRunner(
            context = context,
            scope = scope,
            settingsStore = settingsStore,
            controlStore = controlStore,
            skillsStore = skillsStore,
            historyStore = historyStore
        )
    }

    val accessibilityConnected by LunaControlService.connected.collectAsState()
    val llmConfig by settingsStore.config.collectAsState()

    val controller = remember(scope, settingsStore) {
        ReactiveAgentController(
            scope = scope,
            modelGateway = ConfigurableModelGateway(settingsStore),
            alwaysSpeakReplies = true
        )
    }

    val ui by controller.uiState.collectAsState()
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var liveSession by remember { mutableStateOf<GeminiLiveSession?>(null) }
    val liveResetTurn = remember { AtomicBoolean(true) }
    val bridgeHolder = remember { arrayOfNulls<AndroidSpeechRecognizerBridge>(1) }
    val reopenMicJob = remember { arrayOfNulls<Job>(1) }
    val silentRetryCount = remember { intArrayOf(0) }

    var availableRelease by remember { mutableStateOf<AppReleaseInfo?>(null) }
    var checkingUpdate by remember { mutableStateOf(false) }
    var updateProgress by remember { mutableStateOf<Float?>(null) }
    var updateStatus by remember { mutableStateOf<String?>(null) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> LunaControlService.setAppForeground(true)
                Lifecycle.Event.ON_PAUSE -> LunaControlService.setAppForeground(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            LunaControlService.setAppForeground(false)
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    fun checkUpdates(showUpToDateMessage: Boolean) {
        if (checkingUpdate) return
        checkingUpdate = true
        if (showUpToDateMessage) updateStatus = "Checking for updates..."
        scope.launch {
            val res = InAppUpdater.checkForUpdate(BuildConfig.VERSION_CODE)
            checkingUpdate = false
            res.onSuccess { release ->
                availableRelease = release
                if (release != null) {
                    updateStatus = "Update v${release.versionName} ready to install"
                } else if (showUpToDateMessage) {
                    updateStatus = "Up to date (v${BuildConfig.VERSION_NAME})"
                }
            }.onFailure { err ->
                if (showUpToDateMessage) {
                    updateStatus = err.message ?: "Update check failed"
                }
            }
        }
    }

    fun installAvailableUpdate() {
        val release = availableRelease ?: return
        if (updateProgress != null) return
        updateProgress = 0f
        updateStatus = "Downloading v${release.versionName}..."
        scope.launch {
            val res = InAppUpdater.downloadUpdateApk(context, release.apkDownloadUrl) { p ->
                scope.launch(Dispatchers.Main.immediate) {
                    updateProgress = p
                }
            }
            updateProgress = null
            res.onSuccess { apkFile ->
                val hint = InAppUpdater.launchApkInstaller(context, apkFile)
                updateStatus = hint ?: "Installer opened for v${release.versionName}"
            }.onFailure { err ->
                updateStatus = err.message ?: "Update download failed"
            }
        }
    }

    fun stopGeminiLive() {
        liveSession?.stop()
        liveSession = null
    }

    fun scheduleMicReopen(delayMs: Long) {
        reopenMicJob[0]?.cancel()
        reopenMicJob[0] = scope.launch {
            delay(delayMs)
            val state = controller.uiState.value
            val usingGeminiLive = llmConfig.provider == LlmProvider.GEMINI && llmConfig.apiKey.isNotBlank()
            if (!usingGeminiLive && state.isLiveMode && state.agentState != AgentState.THINKING && state.agentState != AgentState.SPEAKING) {
                bridgeHolder[0]?.startListening()
            }
        }
    }

    val tts = remember(context, scope) {
        HybridNeuralSpeechSink(
            context = context,
            scope = scope,
            config = llmConfig
        ) {
            controller.onSpeechPlaybackFinished()
            val usingGeminiLive = llmConfig.provider == LlmProvider.GEMINI && llmConfig.apiKey.isNotBlank()
            if (!usingGeminiLive && controller.uiState.value.isLiveMode) {
                // Short cooldown avoids speaker echo while reopening SpeechRecognizer fast
                scheduleMicReopen(200L)
            }
        }
    }

    val speechBridge = remember(context, controller, scope) {
        AndroidSpeechRecognizerBridge(
            context = context,
            controller = controller,
            onListeningEnded = { hadResult, errorCode ->
                if (hadResult) {
                    silentRetryCount[0] = 0
                } else if (controller.uiState.value.isLiveMode && liveSession == null) {
                    val canRetry = errorCode == SpeechRecognizer.ERROR_NO_MATCH ||
                        errorCode == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    if (canRetry && silentRetryCount[0] < 2) {
                        silentRetryCount[0] += 1
                        scheduleMicReopen(250L)
                    } else {
                        silentRetryCount[0] = 0
                        controller.setLiveMode(false)
                    }
                }
            }
        ).also { bridgeHolder[0] = it }
    }

    LaunchedEffect(controller, tts, context, agentRunner, historyStore) {
        controller.speechSink = tts
        controller.deviceActionHandler = null
        controller.asyncTaskHandler = { utterance ->
            if (agentRunner.shouldHandleAsAgentTask(utterance)) {
                agentRunner.executeGoal(utterance, fromOverlay = false)
            } else {
                null
            }
        }
        controller.onConversationRecorded = { entry ->
            historyStore.appendEntry(entry)
        }
        controller.onBargeInRequested = {
            agentRunner.stopNow()
        }
        LunaControlService.bindTaskCallbacks(
            onSubmitGoal = { goal, _ ->
                scope.launch(Dispatchers.IO) {
                    val result = agentRunner.executeGoal(goal, fromOverlay = true)
                    withContext(Dispatchers.Main.immediate) {
                        controller.recordOverlayResult(goal, result)
                    }
                }
            },
            onStopRequested = {
                agentRunner.stopNow()
                controller.interruptAndCancel()
            },
            onPauseToggle = { agentRunner.togglePause() }
        )
    }

    LaunchedEffect(initialPendingGoal) {
        if (initialPendingGoal.isNotBlank()) {
            controller.submitVoiceOrText(initialPendingGoal)
        }
    }

    LaunchedEffect(Unit) {
        checkUpdates(showUpToDateMessage = false)
    }

    LaunchedEffect(tts, llmConfig) {
        tts.updateConfig(llmConfig)
    }

    LaunchedEffect(llmConfig.provider, llmConfig.apiKey, llmConfig.baseUrl) {
        if (llmConfig.provider == LlmProvider.GEMINI && llmConfig.apiKey.isNotBlank()) {
            ModelDiscoveryService.warmUpAsync(scope, llmConfig.apiKey, llmConfig.baseUrl)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            pendingAction?.invoke()
        }
        pendingAction = null
    }

    fun withMicPermission(action: () -> Unit) {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            action()
        } else {
            pendingAction = action
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            reopenMicJob[0]?.cancel()
            agentRunner.stopNow()
            stopGeminiLive()
            speechBridge.destroy()
            tts.shutdown()
        }
    }

    fun startGeminiLiveSession(cfg: LlmConfig) {
        speechBridge.stopListening()
        tts.stopNow()
        stopGeminiLive()
        liveResetTurn.set(true)
        controller.setLiveMode(true)
        val session = GeminiLiveSession(
            context = context,
            scope = scope,
            apiKey = cfg.apiKey,
            voicePreset = cfg.voicePreset,
            preferredLiveModel = ModelDiscoveryService.cachedLiveModel(
                apiKey = cfg.apiKey,
                baseUrl = cfg.baseUrl
            ).orEmpty(),
            baseRestUrl = cfg.baseUrl,
            onState = { state, label, level ->
                controller.applyLiveState(state, label, level)
            },
            onUserTranscript = { chunk ->
                controller.setLiveUserTranscript(
                    chunk = chunk,
                    resetTurn = liveResetTurn.getAndSet(false)
                )
            },
            onAssistantDelta = { delta, turnComplete ->
                controller.appendLiveAssistantText(delta, turnComplete)
            },
            onTurnFinished = {
                liveResetTurn.set(true)
            },
            onOpenAppTool = { appName ->
                val opened = withContext(Dispatchers.Main) {
                    AndroidAppLauncher.tryHandleOpenCommand(context, "open $appName")
                } ?: return@GeminiLiveSession "App $appName not found on device"
                val svc = LunaControlService.current
                if (svc == null) {
                    opened
                } else {
                    delay(700L)
                    val screen = withContext(Dispatchers.Main) {
                        AccessibilityScreenReader.captureScreen(svc, controlStore.state.value.excludedPackages)
                    }
                    val labels = screen.controls
                        .map { it.label.ifBlank { it.viewId } }
                        .filter { it.isNotBlank() }
                        .distinct()
                        .take(25)
                    if (labels.isEmpty()) opened
                    else "$opened Visible controls in ${screen.appLabel}: ${labels.joinToString(", ")}."
                }
            },
            onError = { message ->
                scope.launch(Dispatchers.Main.immediate) {
                    stopGeminiLive()
                    controller.reportLiveError(message)
                }
            },
            onFunctionTool = { name, args ->
                when (name) {
                    "control_phone" -> {
                        val goal = args.optString("goal").trim()
                        if (goal.isBlank()) "No goal supplied."
                        else withContext(Dispatchers.IO) {
                            agentRunner.executeGoal(goal, fromOverlay = LunaControlService.current != null).spokenReply
                        }
                    }
                    "inspect_screen" -> {
                        withContext(Dispatchers.IO) {
                            agentRunner.executeGoal("inspect screen", fromOverlay = false).spokenReply
                        }
                    }
                    "phone_tool" -> {
                        val query = args.optString("query").trim()
                        if (query.isBlank()) "No query supplied."
                        else withContext(Dispatchers.IO) {
                            agentRunner.executeGoal(query, fromOverlay = false).spokenReply
                        }
                    }
                    else -> "Tool $name handled."
                }
            }
        )
        liveSession = session
        session.start()
    }

    CallScreen(
        controller = controller,
        llmConfig = llmConfig,
        onSaveLlmConfig = { updated ->
            settingsStore.save(updated)
            if (ui.isLiveMode && updated.provider == LlmProvider.GEMINI && updated.apiKey.isNotBlank()) {
                withMicPermission { startGeminiLiveSession(updated) }
            }
        },
        onPreviewVoice = { tts.previewVoice(it) },
        availableUpdate = availableRelease,
        updateProgress = updateProgress,
        updateStatus = updateStatus,
        checkingUpdate = checkingUpdate,
        onCheckUpdate = { checkUpdates(showUpToDateMessage = true) },
        onInstallUpdate = { installAvailableUpdate() },
        controlStore = controlStore,
        historyStore = historyStore,
        skillsStore = skillsStore,
        agentRunner = agentRunner,
        accessibilityConnected = accessibilityConnected,
        onMicClick = {
            withMicPermission {
                reopenMicJob[0]?.cancel()
                silentRetryCount[0] = 0
                stopGeminiLive()
                if (ui.isDictating && !ui.isLiveMode) {
                    speechBridge.stopListening()
                } else {
                    controller.setLiveMode(false)
                    speechBridge.startListening()
                }
            }
        },
        onLiveToggle = {
            reopenMicJob[0]?.cancel()
            silentRetryCount[0] = 0
            if (ui.isLiveMode) {
                stopGeminiLive()
                speechBridge.stopListening()
                controller.setLiveMode(false)
            } else {
                withMicPermission {
                    if (llmConfig.provider == LlmProvider.GEMINI && llmConfig.apiKey.isNotBlank()) {
                        startGeminiLiveSession(llmConfig)
                    } else {
                        stopGeminiLive()
                        controller.setLiveMode(true)
                        speechBridge.startListening()
                    }
                }
            }
        }
    )
}
