# Cli-voice-

Android (Jetpack Compose + AGSL) and iOS (SwiftUI) voice-agent UI with automated APK builds via GitHub Actions.

## Structure

- `app/src/main/java/com/example/voiceagent/`
  - `MainActivity.kt` — App entry point requesting `RECORD_AUDIO` and wiring `ReactiveAgentController` + `MicRmsMeter` + `CallScreen`.
  - `VoiceOrbShader.kt` — Original AGSL `ShaderOrb` + `VoiceOrbAuto`.
  - `ThoughtOrbShader.kt` — Android 13+ AGSL port of `thoughtOrbSiriWave` (`ThoughtShaderOrb` / `ThoughtOrbAuto`) with shell refraction, chromatic rim dispersion, and voice reactivity.
  - `VoiceAgentCore.kt` — `ReactiveAgentController`, `StreamingModelGateway`, `VoiceOrb` Phase-1 Canvas fallback, and `CallScreen` Compose layout.
  - `LiveModelBridge.kt` — `GeminiSseModelGateway` (SSE token streaming) and `MicRmsMeter` (`AudioRecord` RMS metering).
- `ios/ThoughtAgentStore.swift` — `@MainActor @Observable` `ThoughtAgentStore` and `ThoughtAgentView` for `ThoughtOrb`.
- `.github/workflows/build-apk.yml` — Builds `app-debug.apk` on push to `main` and uploads it as `cli-voice-debug-apk`.

## Building the APK in GitHub Actions

1. (Optional) Add `GEMINI_API_KEY` under **Settings → Secrets and variables → Actions** to enable live Gemini streaming in the built APK (otherwise it uses `LocalDemoModelGateway`).
2. Push to `main` or run **Build Android APK** manually from the **Actions** tab.
3. Download the `cli-voice-debug-apk` artifact from the completed workflow run.
