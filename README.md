# Cli-voice-

Reactive voice-agent UI and shader components for Android (Jetpack Compose + AGSL) and iOS (SwiftUI).

## Structure

- `android/VoiceOrbShader.kt` — Original AGSL `ShaderOrb` + `VoiceOrbAuto` API 33+ fallback wrapper.
- `android/ThoughtOrbShader.kt` — Android 13+ AGSL port of `thoughtOrbSiriWave` (`ThoughtShaderOrb` / `ThoughtOrbAuto`) with equatorial taper, shell refraction, chromatic rim dispersion, and voice-level reactivity.
- `android/VoiceAgentCore.kt` — Streamlined `ReactiveAgentController`, `StreamingModelGateway`, `VoiceOrb` Phase-1 Canvas fallback, and `CallScreen` Compose layout with a circular liquid-glass orb frame and live token streaming.
- `android/LiveModelBridge.kt` — `GeminiSseModelGateway` (SSE token streaming via `HttpURLConnection`) and `MicRmsMeter` (`AudioRecord` RMS metering).
- `ios/ThoughtAgentStore.swift` — `@MainActor @Observable` `ThoughtAgentStore`, cooperative background `ThoughtWorkerProtocol`, and `ThoughtAgentView` bindings for `ThoughtOrb`.

## Quick Start (Android)

1. Copy the files under `android/` into your app's `com.example.voiceagent` package.
2. Add `INTERNET` and `RECORD_AUDIO` permissions to `AndroidManifest.xml`.
3. Provide your API key or backend proxy via `BuildConfig` / `local.properties` and wire `ReactiveAgentController`:

```kotlin
val scope = rememberCoroutineScope()
val controller = remember {
    ReactiveAgentController(
        scope = scope,
        modelGateway = GeminiSseModelGateway(
            model = "gemini-2.5-flash",
            apiKeyProvider = { BuildConfig.GEMINI_API_KEY }
        )
    )
}
val micMeter = remember { MicRmsMeter(controller, scope) }
CallScreen(controller = controller)
```
