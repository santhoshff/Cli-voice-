package com.example.voiceagent

import android.Manifest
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
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                VoiceAgentRoot()
            }
        }
    }
}

@Composable
private fun VoiceAgentRoot() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val settingsStore = remember(context) {
        LlmSettingsStore(context = context, buildTimeGeminiKey = BuildConfig.GEMINI_API_KEY)
    }
    val llmConfig by settingsStore.config.collectAsState()

    val controller = remember(scope, settingsStore) {
        ReactiveAgentController(
            scope = scope,
            modelGateway = ConfigurableModelGateway(settingsStore)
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
        ClauseStreamingTts(context) {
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

    LaunchedEffect(controller, tts, context) {
        controller.speechSink = tts
        controller.deviceActionHandler = { utterance ->
            AndroidAppLauncher.tryHandleOpenCommand(context, utterance)
        }
    }

    LaunchedEffect(Unit) {
        checkUpdates(showUpToDateMessage = false)
    }

    LaunchedEffect(tts, llmConfig.voicePreset) {
        tts.setVoicePreset(llmConfig.voicePreset)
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
            stopGeminiLive()
            speechBridge.destroy()
            tts.shutdown()
        }
    }

    CallScreen(
        controller = controller,
        llmConfig = llmConfig,
        onSaveLlmConfig = { settingsStore.save(it) },
        onPreviewVoice = { tts.previewVoice(it) },
        availableUpdate = availableRelease,
        updateProgress = updateProgress,
        updateStatus = updateStatus,
        checkingUpdate = checkingUpdate,
        onCheckUpdate = { checkUpdates(showUpToDateMessage = true) },
        onInstallUpdate = { installAvailableUpdate() },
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
                        speechBridge.stopListening()
                        tts.stopNow()
                        stopGeminiLive()
                        liveResetTurn.set(true)
                        controller.setLiveMode(true)
                        val session = GeminiLiveSession(
                            context = context,
                            scope = scope,
                            apiKey = llmConfig.apiKey,
                            voicePreset = llmConfig.voicePreset,
                            preferredLiveModel = ModelDiscoveryService.cachedLiveModel(
                                apiKey = llmConfig.apiKey,
                                baseUrl = llmConfig.baseUrl
                            ).orEmpty(),
                            baseRestUrl = llmConfig.baseUrl,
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
                                AndroidAppLauncher.tryHandleOpenCommand(context, "open $appName")
                                    ?: "App $appName not found on device"
                            },
                            onError = { message ->
                                scope.launch(Dispatchers.Main.immediate) {
                                    stopGeminiLive()
                                    controller.reportLiveError(message)
                                }
                            }
                        )
                        liveSession = session
                        session.start()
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
