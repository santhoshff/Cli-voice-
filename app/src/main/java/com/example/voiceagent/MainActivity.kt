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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
    val bridgeHolder = remember { arrayOfNulls<AndroidSpeechRecognizerBridge>(1) }
    val reopenMicJob = remember { arrayOfNulls<Job>(1) }
    val silentRetryCount = remember { intArrayOf(0) }

    fun scheduleMicReopen(delayMs: Long) {
        reopenMicJob[0]?.cancel()
        reopenMicJob[0] = scope.launch {
            delay(delayMs)
            val state = controller.uiState.value
            if (state.isLiveMode && state.agentState != AgentState.THINKING && state.agentState != AgentState.SPEAKING) {
                bridgeHolder[0]?.startListening()
            }
        }
    }

    val tts = remember(context, scope) {
        ClauseStreamingTts(context) {
            controller.onSpeechPlaybackFinished()
            if (controller.uiState.value.isLiveMode) {
                // Cooldown prevents SpeechRecognizer from picking up speaker echo
                scheduleMicReopen(450L)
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
                } else if (controller.uiState.value.isLiveMode) {
                    val canRetry = errorCode == SpeechRecognizer.ERROR_NO_MATCH ||
                        errorCode == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    if (canRetry && silentRetryCount[0] < 2) {
                        silentRetryCount[0] += 1
                        scheduleMicReopen(650L)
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

    LaunchedEffect(tts, llmConfig.voicePreset) {
        tts.setVoicePreset(llmConfig.voicePreset)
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
            speechBridge.destroy()
            tts.shutdown()
        }
    }

    CallScreen(
        controller = controller,
        llmConfig = llmConfig,
        onSaveLlmConfig = { settingsStore.save(it) },
        onPreviewVoice = { tts.previewVoice(it) },
        onMicClick = {
            withMicPermission {
                reopenMicJob[0]?.cancel()
                silentRetryCount[0] = 0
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
                speechBridge.stopListening()
                controller.setLiveMode(false)
            } else {
                withMicPermission {
                    controller.setLiveMode(true)
                    speechBridge.startListening()
                }
            }
        }
    )
}
