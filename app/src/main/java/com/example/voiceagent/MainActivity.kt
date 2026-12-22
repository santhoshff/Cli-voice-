package com.example.voiceagent

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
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

    val tts = remember(context) {
        ClauseStreamingTts(context) {
            if (controller.uiState.value.isLiveMode) {
                bridgeHolder[0]?.startListening()
            }
        }
    }

    val speechBridge = remember(context, controller) {
        AndroidSpeechRecognizerBridge(
            context = context,
            controller = controller,
            onListeningEnded = { hadResult ->
                if (!hadResult && controller.uiState.value.isLiveMode &&
                    controller.uiState.value.agentState == AgentState.IDLE
                ) {
                    bridgeHolder[0]?.startListening()
                }
            }
        ).also { bridgeHolder[0] = it }
    }

    LaunchedEffect(controller, tts) {
        controller.speechSink = tts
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
                if (ui.isDictating && !ui.isLiveMode) {
                    speechBridge.stopListening()
                } else {
                    controller.setLiveMode(false)
                    speechBridge.startListening()
                }
            }
        },
        onLiveToggle = {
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
