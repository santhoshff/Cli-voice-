package com.example.voiceagent

import android.Manifest
import android.annotation.SuppressLint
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

@SuppressLint("MissingPermission")
@Composable
private fun VoiceAgentRoot() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val controller = remember(scope) {
        val gateway: StreamingModelGateway = if (BuildConfig.GEMINI_API_KEY.isNotBlank()) {
            GeminiSseModelGateway(apiKeyProvider = { BuildConfig.GEMINI_API_KEY })
        } else {
            LocalDemoModelGateway()
        }
        ReactiveAgentController(scope = scope, modelGateway = gateway)
    }

    val micMeter = remember(controller, scope) { MicRmsMeter(controller, scope) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) micMeter.start()
    }

    DisposableEffect(Unit) {
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (hasMic) {
            micMeter.start()
        } else {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        onDispose { micMeter.stop() }
    }

    CallScreen(controller = controller)
}
