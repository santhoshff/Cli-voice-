package com.example.voiceagent

import android.content.Context
import android.graphics.Rect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.resume

data class AgentTaskResult(
    val spokenReply: String,
    val cardTitle: String? = null,
    val cardBody: String? = null,
    val steps: List<String> = emptyList(),
    val status: TaskOutcomeStatus = TaskOutcomeStatus.DONE,
    val durationMs: Long = 0L,
    val inkStrokes: List<InkStroke> = emptyList(),
    val emailDraft: Pair<String, String>? = null,
    val timerSeconds: Int? = null,
    val mapQuery: String? = null
)

class DeviceAgentRunner(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settingsStore: LlmSettingsStore,
    private val controlStore: AppControlStore,
    private val skillsStore: SkillsMemoryStore,
    private val historyStore: ConversationHistoryStore
) {
    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val _liveSteps = MutableStateFlow<List<String>>(emptyList())
    val liveSteps: StateFlow<List<String>> = _liveSteps.asStateFlow()

    private val _pendingConfirmation = MutableStateFlow<PendingStepConfirmation?>(null)
    val pendingConfirmation: StateFlow<PendingStepConfirmation?> = _pendingConfirmation.asStateFlow()

    private var activeJob: Job? = null
    @Volatile private var cancelled = false

    fun stopNow() {
        cancelled = true
        _isPaused.value = false
        _pendingConfirmation.value?.onCancel?.invoke()
        _pendingConfirmation.value = null
        activeJob?.cancel()
        activeJob = null
        _isRunning.value = false
        LunaControlService.current?.hideTaskOverlays()
    }

    fun togglePause(): Boolean {
        val next = !_isPaused.value
        _isPaused.value = next
        val svc = LunaControlService.current
        if (svc != null && _isRunning.value) {
            val latest = _liveSteps.value.lastOrNull() ?: "Working…"
            svc.showTaskStatusStrip(
                title = if (next) "Paused" else "Luna Agent",
                subtitle = latest,
                paused = next
            )
        }
        return next
    }

    private suspend fun waitIfPausedOrCancelled() {
        while (_isPaused.value && !cancelled) {
            delay(120L)
        }
        if (cancelled) error("Stopped by user")
    }

    fun shouldHandleAsAgentTask(utterance: String): Boolean {
        val trimmed = utterance.trim()
        if (trimmed.isEmpty()) return false
        if (PhoneToolsEngine.tryLocalTool(context, trimmed) != null) return true
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower.startsWith("inspect screen") ||
            lower.startsWith("point to ") ||
            lower.startsWith("circle ") ||
            lower.startsWith("draw ") ||
            lower.startsWith("sketch ")
        ) {
            return true
        }
        val prefs = controlStore.state.value
        if (prefs.workspaceMode != WorkspaceMode.WATCH || !prefs.agentModeEnabled) return false
        if (LunaControlService.current == null) return false

        // Keep normal voice/chat questions on the ultra-fast streaming LLM path;
        // route phone/app/media/navigation/UI commands (English + Tamil/Tanglish) through the device controller.
        val imperativePrefixes = listOf(
            "open ", "launch ", "go to ", "navigate ", "tap ", "click ", "press ",
            "double tap ", "long press ", "hold ", "scroll ", "swipe ", "type ",
            "enter ", "reply ", "send ", "message ", "dm ", "like ", "comment ",
            "share ", "follow ", "unfollow ", "search ", "play ", "pause", "resume",
            "next ", "previous ", "mute", "unmute", "volume ", "hide keyboard",
            "go back", "go home", "switch to ", "turn on ", "turn off ", "show ", "close "
        )
        val exactCommands = setOf(
            "back", "home", "recents", "recent apps", "notifications", "quick settings",
            "reels", "messages", "inbox", "next", "previous", "scroll down", "scroll up",
            "swipe left", "swipe right", "like", "pause", "play", "resume", "mute",
            "unmute", "volume up", "volume down"
        )
        val screenTargets = listOf(
            "this screen", "my screen", "on screen", "what's on screen", "what is on screen",
            "this app", "current app", "current screen", "reels", "reel", "messages",
            "direct message", "inbox", "stories", "story", "comments", "notifications",
            "quick settings", "recents", "in clock", "in settings", "in youtube",
            "on youtube", "in instagram", "on instagram", "in whatsapp", "on whatsapp",
            "in chrome", "in files", "in calculator", "in gmail", "into \"", " -> "
        )
        val tamilControlHints = listOf(
            "ரீல்ஸ்", "மெசேஜ்", "இன்ஸ்டாகிராம்", "யூடியூப்", "வாட்ஸ்அப்", "செட்டிங்ஸ்",
            "ஸ்க்ரோல்", "லைக்", "கமெண்ட்", "ஓபன்", "தொடு", "அழுத்து", "பேக்", "ஹோம்",
            "வால்யூம்", "நெக்ஸ்ட்", "பாஸ்", "பிளே"
        )
        return lower in exactCommands ||
            imperativePrefixes.any { lower.startsWith(it) } ||
            screenTargets.any { lower.contains(it) } ||
            tamilControlHints.any { trimmed.contains(it) }
    }

    suspend fun executeGoal(goal: String, fromOverlay: Boolean = false): AgentTaskResult {
        val startedAt = System.currentTimeMillis()
        cancelled = false
        _isPaused.value = false
        _isRunning.value = true
        _liveSteps.value = emptyList()
        val steps = mutableListOf<String>()

        fun addStep(step: String) {
            steps += step
            _liveSteps.value = steps.toList()
            if (fromOverlay) {
                LunaControlService.current?.showTaskStatusStrip("Luna Agent", step, _isPaused.value)
            }
        }

        try {
            // 1. Check Fast Local Phone Tools (0ms offline math/units/clock/battery/settings/apps/timers)
            when (val local = PhoneToolsEngine.tryLocalTool(context, goal)) {
                is LocalToolResult.Answer -> {
                    addStep("${local.title}: ${local.text}")
                    return AgentTaskResult(
                        spokenReply = local.spoken,
                        cardTitle = local.title,
                        cardBody = local.text,
                        steps = steps,
                        durationMs = System.currentTimeMillis() - startedAt
                    )
                }
                is LocalToolResult.Timer -> {
                    val mins = local.totalSeconds / 60
                    val rem = local.totalSeconds % 60
                    val pretty = if (mins > 0 && rem == 0) "$mins minute${if (mins == 1) "" else "s"}"
                    else if (mins > 0) "${mins}m ${rem}s"
                    else "${local.totalSeconds}s"
                    addStep("Countdown ready for $pretty")
                    if (fromOverlay) {
                        PhoneToolsEngine.launchSystemTimerIntent(context, local.totalSeconds, local.label)
                    }
                    return AgentTaskResult(
                        spokenReply = "Starting a $pretty timer.",
                        cardTitle = "Countdown Timer",
                        cardBody = pretty,
                        steps = steps,
                        durationMs = System.currentTimeMillis() - startedAt,
                        timerSeconds = local.totalSeconds
                    )
                }
                is LocalToolResult.EmailDraftRequest -> {
                    addStep("Drafting email…")
                    val draftRes = MultimodalPlannerClient.requestEmailDraft(settingsStore.config.value, local.prompt)
                    val (subj, body) = draftRes.getOrElse {
                        "Quick note" to goal
                    }
                    addStep("Email draft prepared (subject: $subj)")
                    return AgentTaskResult(
                        spokenReply = "I've drafted that email for you. Review it before opening your mail app.",
                        cardTitle = "Email Draft: $subj",
                        cardBody = body,
                        steps = steps,
                        durationMs = System.currentTimeMillis() - startedAt,
                        emailDraft = subj to body
                    )
                }
                is LocalToolResult.MapSearch -> {
                    addStep("Searching maps for ${local.query}")
                    PhoneToolsEngine.launchMapSearchIntent(context, local.query)
                    return AgentTaskResult(
                        spokenReply = "Opening Maps search for ${local.query}.",
                        cardTitle = "Map Search",
                        cardBody = local.query,
                        steps = steps,
                        durationMs = System.currentTimeMillis() - startedAt,
                        mapQuery = local.query
                    )
                }
                is LocalToolResult.CalendarDate -> {
                    addStep("Opening Calendar on ${local.formattedDate}")
                    PhoneToolsEngine.launchCalendarDateIntent(context, local.epochMillis)
                    return AgentTaskResult(
                        spokenReply = "Opening Calendar for ${local.formattedDate}.",
                        cardTitle = "Calendar Date",
                        cardBody = local.formattedDate,
                        steps = steps,
                        durationMs = System.currentTimeMillis() - startedAt
                    )
                }
                is LocalToolResult.AppOrSettings -> {
                    addStep("Opening ${local.label}")
                    val confirmed = confirmStepIfRequired("Open ${local.label}", local.packageHint)
                    if (!confirmed) {
                        return AgentTaskResult(
                            spokenReply = "Cancelled opening ${local.label}.",
                            steps = steps,
                            status = TaskOutcomeStatus.STOPPED,
                            durationMs = System.currentTimeMillis() - startedAt
                        )
                    }
                    runCatching { context.startActivity(local.intent) }
                    return AgentTaskResult(
                        spokenReply = "Opening ${local.label}.",
                        cardTitle = local.label,
                        cardBody = "Launched ${local.label}",
                        steps = steps,
                        durationMs = System.currentTimeMillis() - startedAt
                    )
                }
                null -> Unit
            }

            // 2. Manual local Accessibility inspection ("inspect screen", "point to X", "circle X")
            val lower = goal.trim().lowercase(Locale.ROOT)
            val svc = LunaControlService.current
            if (lower == "inspect screen" || lower == "what is on screen" || lower == "read screen") {
                if (svc == null) {
                    return AgentTaskResult(
                        spokenReply = "Turn on Luna Control in Android Accessibility settings so I can read the screen.",
                        steps = steps,
                        status = TaskOutcomeStatus.BLOCKED,
                        durationMs = System.currentTimeMillis() - startedAt
                    )
                }
                val screen = withContext(Dispatchers.Main) {
                    AccessibilityScreenReader.captureScreen(svc, controlStore.state.value.excludedPackages)
                }
                val labels = screen.controls
                    .map { it.label.ifBlank { it.viewId } }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .take(35)
                val prevHint = svc.getPreviousAppPackage()?.let { pkg ->
                    PhoneToolsEngine.listInstalledApps(context).firstOrNull { it.packageName == pkg }?.label ?: pkg
                }
                val summary = if (labels.isEmpty()) {
                    if (screen.packageName == context.packageName && prevHint != null) {
                        "Luna AI is in the foreground (previous app: $prevHint). Use control_phone to switch back to $prevHint and act on it."
                    } else {
                        "No readable controls found on ${screen.appLabel}."
                    }
                } else {
                    "In ${screen.appLabel}: ${labels.joinToString(", ")}."
                }
                addStep(summary)
                return AgentTaskResult(
                    spokenReply = summary,
                    cardTitle = "Screen Inspection (${screen.appLabel})",
                    cardBody = labels.joinToString("\n"),
                    steps = steps,
                    durationMs = System.currentTimeMillis() - startedAt
                )
            }

            // 2b. Standalone vector ink sketch ("Draw a kitten", "Sketch a mountain") works in Chat or over apps
            if (lower.startsWith("draw ") || lower.startsWith("sketch ")) {
                addStep("Sketching '$goal'…")
                val drawSys = "You are a vector sketch artist. Return ONLY raw JSON: " +
                    """{"tool":"annotate","draw":[[colorIdx,width,x1,y1,x2,y2,...],...]} """ +
                    "where colorIdx is 0..7 (1=coral,2=gold,3=green,4=blue,5=purple,6=pink,7=white), width is 2..6, coords are integers 0..100."
                val res = MultimodalPlannerClient.requestCompletion(
                    config = settingsStore.config.value,
                    systemPrompt = drawSys,
                    userPrompt = goal,
                    screenshotJpegBase64 = null,
                    maxTokens = 2048
                )
                val strokes = res.getOrNull()?.let { DeviceAgentProtocol.parseProposal(it).getOrNull()?.tool }
                    as? AgentActionTool.AnnotateDraw
                if (strokes != null && strokes.strokes.isNotEmpty()) {
                    addStep("Drew ${strokes.strokes.size} smooth ink strokes")
                    if (fromOverlay) svc?.showFloatingInkCanvas(strokes.strokes)
                    return AgentTaskResult(
                        spokenReply = "Here's your sketch. Tap Save PNG if you'd like to keep it.",
                        cardTitle = "Luna Sketch (${strokes.strokes.size} strokes)",
                        cardBody = goal,
                        steps = steps,
                        durationMs = System.currentTimeMillis() - startedAt,
                        inkStrokes = strokes.strokes
                    )
                }
            }

            // 3. Full Freedive Multi-Step Accessibility Planner Loop
            if (svc == null) {
                return AgentTaskResult(
                    spokenReply = "Enable Luna Control in Android Accessibility settings to automate apps.",
                    cardTitle = "Accessibility Required",
                    cardBody = "Open Phone Control Setup in Luna AI's menu to enable Watch Luna.",
                    steps = steps,
                    status = TaskOutcomeStatus.BLOCKED,
                    durationMs = System.currentTimeMillis() - startedAt
                )
            }

            if (!DeviceAgentProtocol.isSafeGoal(goal)) {
                return AgentTaskResult(
                    spokenReply = "I couldn't process that request.",
                    steps = steps,
                    status = TaskOutcomeStatus.STOPPED,
                    durationMs = System.currentTimeMillis() - startedAt
                )
            }

            // 3a. Instant 0ms hardware/navigation/media/swipe fast-path when unambiguous
            tryDirectSystemOrGesture(svc, goal, startedAt, ::addStep, steps)?.let { fastRes ->
                return fastRes
            }

            return runPlannerLoop(svc, goal, fromOverlay, startedAt, ::addStep, steps)
        } finally {
            _isRunning.value = false
            _isPaused.value = false
            _pendingConfirmation.value = null
            LunaControlService.current?.hideTaskOverlays()
        }
    }

    private suspend fun tryDirectSystemOrGesture(
        svc: LunaControlService,
        goal: String,
        startedAt: Long,
        addStep: (String) -> Unit,
        steps: MutableList<String>
    ): AgentTaskResult? {
        val clean = goal.trim().lowercase(Locale.ROOT).trimEnd('.', '!', '?')
        if (clean.contains(" and ") || clean.contains(" then ") || clean.contains(",")) return null

        val navKey = when (clean) {
            "go back", "back", "பேக்", "பின்னால் போ" -> AgentNavigationKey.BACK
            "go home", "home", "home screen", "ஹோம்", "ஹோம் போ" -> AgentNavigationKey.HOME
            "hide keyboard", "close keyboard", "dismiss keyboard" -> AgentNavigationKey.HIDE_KEYBOARD
            "open notifications", "show notifications", "notifications", "pull down notifications" -> AgentNavigationKey.NOTIFICATIONS
            "open quick settings", "quick settings", "control center" -> AgentNavigationKey.QUICK_SETTINGS
            "open recents", "recents", "recent apps", "switch app", "app switcher" -> AgentNavigationKey.RECENTS
            "previous app", "switch back", "last app" -> AgentNavigationKey.PREVIOUS
            else -> null
        }
        if (navKey != null) {
            addStep("System ${navKey.name.lowercase()}")
            withContext(Dispatchers.Main) { svc.performGlobalNavigation(navKey) }
            val reply = when (navKey) {
                AgentNavigationKey.BACK -> "Went back."
                AgentNavigationKey.HOME -> "Went to Home screen."
                AgentNavigationKey.HIDE_KEYBOARD -> "Keyboard hidden."
                AgentNavigationKey.NOTIFICATIONS -> "Opened notifications."
                AgentNavigationKey.QUICK_SETTINGS -> "Opened Quick Settings."
                AgentNavigationKey.RECENTS -> "Opened recent apps."
                AgentNavigationKey.PREVIOUS -> "Switched to previous app."
                AgentNavigationKey.SEARCH -> "Submitted search."
            }
            return AgentTaskResult(reply, cardTitle = "Navigation", cardBody = reply, steps = steps, durationMs = System.currentTimeMillis() - startedAt)
        }

        val mediaAction = when (clean) {
            "pause", "pause video", "pause music", "play", "resume", "resume video", "play pause", "பாஸ்", "பிளே" -> MediaControlAction.PLAY_PAUSE
            "next track", "next song", "skip song", "skip track" -> MediaControlAction.NEXT
            "previous track", "previous song", "last song" -> MediaControlAction.PREVIOUS
            "volume up", "increase volume", "louder", "வால்யூம் ஏத்து", "சவுண்ட் ஏத்து" -> MediaControlAction.VOLUME_UP
            "volume down", "decrease volume", "quieter", "lower volume", "வால்யூம் குறை", "சவுண்ட் குறை" -> MediaControlAction.VOLUME_DOWN
            "mute", "unmute", "toggle mute" -> MediaControlAction.MUTE
            else -> null
        }
        if (mediaAction != null) {
            addStep("Media ${mediaAction.name.lowercase()}")
            withContext(Dispatchers.Main) { svc.performMediaControl(mediaAction) }
            val reply = when (mediaAction) {
                MediaControlAction.PLAY_PAUSE -> "Toggled play/pause."
                MediaControlAction.NEXT -> "Skipped to next track."
                MediaControlAction.PREVIOUS -> "Returned to previous track."
                MediaControlAction.VOLUME_UP -> "Turned volume up."
                MediaControlAction.VOLUME_DOWN -> "Turned volume down."
                MediaControlAction.MUTE -> "Toggled mute."
            }
            return AgentTaskResult(reply, cardTitle = "Media & Volume", cardBody = reply, steps = steps, durationMs = System.currentTimeMillis() - startedAt)
        }

        val swipeDir = when (clean) {
            "next reel", "scroll down", "swipe down", "go down", "ஸ்க்ரோல் பண்ணு", "அடுத்த ரீல்", "நெக்ஸ்ட் ரீல்" -> AgentMoveDirection.DOWN
            "previous reel", "scroll up", "swipe up", "go up", "முந்தைய ரீல்" -> AgentMoveDirection.UP
            "swipe left", "next story" -> AgentMoveDirection.RIGHT
            "swipe right", "previous story" -> AgentMoveDirection.LEFT
            else -> null
        }
        if (swipeDir != null) {
            val currentScreen = withContext(Dispatchers.Main) {
                AccessibilityScreenReader.captureScreen(svc, controlStore.state.value.excludedPackages)
            }
            if (currentScreen.packageName == context.packageName) {
                svc.getPreviousAppPackage()?.let { prev ->
                    if (!isLauncherPackage(prev)) {
                        svc.launchAppByPackage(prev)
                        delay(700L)
                    }
                }
            }
            addStep("Swipe ${swipeDir.name.lowercase()}")
            svc.performSwipe(swipeDir, null)
            delay(250L)
            return AgentTaskResult("Done.", cardTitle = "Gesture", cardBody = "Swiped ${swipeDir.name.lowercase()}.", steps = steps, durationMs = System.currentTimeMillis() - startedAt)
        }

        return null
    }

    private fun isLauncherPackage(pkg: String): Boolean {
        val lower = pkg.lowercase(Locale.ROOT)
        return lower.contains("launcher") || lower == "com.android.systemui" || lower == context.packageName
    }

    private suspend fun waitForExternalScreen(svc: LunaControlService, excluded: Set<String>, maxWaitMs: Long = 1650L): ObservedScreen {
        var latest = withContext(Dispatchers.Main) {
            AccessibilityScreenReader.captureScreen(svc, excluded)
        }
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline &&
            (latest.packageName.isBlank() || latest.packageName == context.packageName || latest.controls.isEmpty())
        ) {
            delay(150L)
            waitIfPausedOrCancelled()
            latest = withContext(Dispatchers.Main) {
                AccessibilityScreenReader.captureScreen(svc, excluded)
            }
        }
        return latest
    }

    private suspend fun runPlannerLoop(
        svc: LunaControlService,
        goal: String,
        fromOverlay: Boolean,
        startedAt: Long,
        addStep: (String) -> Unit,
        steps: MutableList<String>
    ): AgentTaskResult {
        var prevScreen: ObservedScreen? = null
        var fullTreeNext = false
        var drawnStrokes = mutableListOf<InkStroke>()
        var repeatedProposalCount = 0
        var lastProposalKey = ""
        val prefs = controlStore.state.value
        val installedApps = withContext(Dispatchers.IO) { PhoneToolsEngine.listInstalledApps(context) }
        val installedHints = installedApps.filter { app ->
            goal.contains(app.label, ignoreCase = true) ||
                goal.split(' ').any { w -> w.length >= 4 && app.label.contains(w, ignoreCase = true) }
        }.map { it.label }

        val prevPkg = svc.getPreviousAppPackage()
        val prevAppLabel = prevPkg?.let { pkg ->
            installedApps.firstOrNull { it.packageName == pkg }?.label ?: pkg
        }

        val systemPrompt = DeviceAgentProtocol.buildPlannerSystemPrompt(
            allowScreenshots = prefs.shareScreenshots,
            allowDrawing = true
        )

        for (turn in 1..DeviceAgentProtocol.MAX_TURNS) {
            waitIfPausedOrCancelled()
            val cfg = settingsStore.config.value

            var currentScreen = withContext(Dispatchers.Main) {
                AccessibilityScreenReader.captureScreen(svc, prefs.excludedPackages)
            }

            // If Luna AI itself is in the foreground on Turn 1, jump directly into the requested app
            // (or resume the previous app) so we inspect real app controls instead of Luna AI's empty shell.
            if (turn == 1 && (currentScreen.packageName == context.packageName || currentScreen.packageName.isBlank())) {
                val mentionedApp = installedApps
                    .sortedByDescending { it.label.length }
                    .firstOrNull { it.label.length >= 3 && goal.contains(it.label, ignoreCase = true) }
                if (mentionedApp != null) {
                    addStep("Open ${mentionedApp.label}")
                    if (!confirmStepIfRequired("Open ${mentionedApp.label}", mentionedApp.packageName)) {
                        return cancelledResult(steps, startedAt)
                    }
                    svc.launchAppByPackage(mentionedApp.packageName)
                    currentScreen = waitForExternalScreen(svc, prefs.excludedPackages)
                } else if (prevPkg != null && !isLauncherPackage(prevPkg)) {
                    val resumeName = prevAppLabel ?: "previous app"
                    addStep("Switch to $resumeName")
                    svc.launchAppByPackage(prevPkg)
                    currentScreen = waitForExternalScreen(svc, prefs.excludedPackages)
                }
            }

            if (currentScreen.isSecure) {
                return AgentTaskResult(
                    spokenReply = "Stopped because ${currentScreen.appLabel} is marked private or excluded.",
                    steps = steps,
                    status = TaskOutcomeStatus.BLOCKED,
                    durationMs = System.currentTimeMillis() - startedAt
                )
            }

            val diffSummary = ScreenUiDiff.summarize(prevScreen, currentScreen)

            // Record learned route between screen transitions if enabled
            if (prefs.learnRoutes && prevScreen != null && prevScreen.packageName == currentScreen.packageName &&
                prevScreen.signatureHint() != currentScreen.signatureHint() && steps.isNotEmpty()
            ) {
                skillsStore.recordVerifiedTransition(
                    appPackage = currentScreen.packageName,
                    appLabel = currentScreen.appLabel,
                    fromHint = prevScreen.signatureHint(),
                    controlLabel = steps.last(),
                    toHint = currentScreen.signatureHint()
                )
            }

            val screenshotB64 = if (prefs.shareScreenshots && !currentScreen.isSecure) {
                AccessibilityScreenReader.captureScreenshotBase64(svc)
            } else null

            val memoryHints = if (prefs.useMemoryForTasks) {
                SkillsMemoryCodec.buildHintContext(
                    goal = goal,
                    skills = skillsStore.skills.value,
                    routes = skillsStore.routes.value,
                    activePackage = currentScreen.packageName
                )
            } else ""

            val userPrompt = DeviceAgentProtocol.buildTurnUserPrompt(
                goal = goal,
                turnNumber = turn,
                screen = currentScreen,
                diffSummary = diffSummary,
                stepHistory = steps,
                installedAppsHint = installedHints,
                memoryHints = memoryHints,
                fullTree = fullTreeNext,
                previousAppHint = prevAppLabel
            )
            fullTreeNext = false

            addStep("Turn $turn: Planning on ${currentScreen.appLabel}…")
            val modelResp = MultimodalPlannerClient.requestCompletion(
                config = cfg,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                screenshotJpegBase64 = screenshotB64,
                maxTokens = 1400
            )
            waitIfPausedOrCancelled()

            val rawReply = modelResp.getOrElse { err ->
                val msg = err.message ?: "Model request failed."
                return AgentTaskResult(
                    spokenReply = msg,
                    cardTitle = "Agent Error",
                    cardBody = msg,
                    steps = steps,
                    status = TaskOutcomeStatus.FAILED,
                    durationMs = System.currentTimeMillis() - startedAt
                )
            }

            val proposal = DeviceAgentProtocol.parseProposal(rawReply).getOrNull()
            if (proposal == null) {
                // Retry on malformed JSON up to 3 times
                repeatedProposalCount++
                if (repeatedProposalCount >= 3) {
                    return AgentTaskResult(
                        spokenReply = "The model returned an unexpected action format.",
                        cardBody = rawReply.take(400),
                        steps = steps,
                        status = TaskOutcomeStatus.FAILED,
                        durationMs = System.currentTimeMillis() - startedAt
                    )
                }
                prevScreen = currentScreen
                continue
            }

            val proposalKey = proposal.tool.toString()
            if (proposalKey == lastProposalKey) {
                repeatedProposalCount++
                if (repeatedProposalCount >= 4) {
                    return AgentTaskResult(
                        spokenReply = "Stopped because the same screen step kept repeating without progress.",
                        steps = steps,
                        status = TaskOutcomeStatus.STOPPED,
                        durationMs = System.currentTimeMillis() - startedAt
                    )
                }
            } else {
                repeatedProposalCount = 0
                lastProposalKey = proposalKey
            }

            prevScreen = currentScreen

            when (val tool = proposal.tool) {
                is AgentActionTool.Look -> {
                    fullTreeNext = tool.full
                    addStep("Inspecting screen${if (tool.wait) " (waiting)" else ""}…")
                    delay(if (tool.wait) 1100L else 300L)
                }

                is AgentActionTool.OpenApp -> {
                    val matched = PhoneToolsEngine.resolveLauncherApp(context, tool.appName)
                    if (matched == null) {
                        addStep("App '${tool.appName}' not found")
                    } else {
                        val stepDesc = "Open ${matched.label}"
                        addStep(stepDesc)
                        if (!confirmStepIfRequired(stepDesc, matched.packageName)) {
                            return cancelledResult(steps, startedAt)
                        }
                        val intent = context.packageManager.getLaunchIntentForPackage(matched.packageName)
                            ?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (intent != null) {
                            runCatching { context.startActivity(intent) }
                            delay(950L)
                        }
                    }
                }

                is AgentActionTool.TapRef -> {
                    val target = currentScreen.controls.firstOrNull { it.refId == tool.refId }
                    if (target == null) {
                        addStep("Ref #${tool.refId} missing on screen, retrying")
                    } else {
                        val name = target.label.ifBlank { target.viewId }.ifBlank { "button #${target.refId}" }
                        val stepDesc = if (tool.hold) "Hold '$name'" else "Tap '$name'"
                        addStep(stepDesc)
                        if (!confirmStepIfRequired(stepDesc, currentScreen.packageName)) {
                            return cancelledResult(steps, startedAt)
                        }
                        svc.performTap(target, hold = tool.hold)
                        delay(550L)
                    }
                }

                is AgentActionTool.DoubleTapRef -> {
                    val target = currentScreen.controls.firstOrNull { it.refId == tool.refId }
                    if (target == null) {
                        addStep("Ref #${tool.refId} missing on screen, retrying")
                    } else {
                        val name = target.label.ifBlank { target.viewId }.ifBlank { "item #${target.refId}" }
                        val stepDesc = "Double tap '$name'"
                        addStep(stepDesc)
                        if (!confirmStepIfRequired(stepDesc, currentScreen.packageName)) {
                            return cancelledResult(steps, startedAt)
                        }
                        svc.performDoubleTap(target)
                        delay(450L)
                    }
                }

                is AgentActionTool.TapBatch -> {
                    val names = tool.refIds.mapNotNull { id ->
                        currentScreen.controls.firstOrNull { it.refId == id }
                    }
                    val stepDesc = "Tap sequence (${names.size} items)"
                    addStep(stepDesc)
                    if (!confirmStepIfRequired(stepDesc, currentScreen.packageName)) {
                        return cancelledResult(steps, startedAt)
                    }
                    for (node in names) {
                        waitIfPausedOrCancelled()
                        svc.performTap(node, hold = false)
                        delay(280L)
                    }
                }

                is AgentActionTool.TapPoint -> {
                    val px = (tool.xNorm / 1000f * currentScreen.widthPx).toInt()
                    val py = (tool.yNorm / 1000f * currentScreen.heightPx).toInt()
                    val stepDesc = "Tap screen point (${tool.xNorm}, ${tool.yNorm})"
                    addStep(stepDesc)
                    if (!confirmStepIfRequired(stepDesc, currentScreen.packageName)) {
                        return cancelledResult(steps, startedAt)
                    }
                    svc.performTapAt(px, py)
                    delay(500L)
                }

                is AgentActionTool.DoubleTapPoint -> {
                    val px = (tool.xNorm / 1000f * currentScreen.widthPx).toInt()
                    val py = (tool.yNorm / 1000f * currentScreen.heightPx).toInt()
                    val stepDesc = "Double tap (${tool.xNorm}, ${tool.yNorm})"
                    addStep(stepDesc)
                    if (!confirmStepIfRequired(stepDesc, currentScreen.packageName)) {
                        return cancelledResult(steps, startedAt)
                    }
                    svc.performDoubleTapAt(px, py)
                    delay(450L)
                }

                is AgentActionTool.TypeText -> {
                    val target = currentScreen.controls.firstOrNull { it.refId == tool.refId }
                    if (target == null || target.isPassword) {
                        addStep("Cannot type into field #${tool.refId}")
                    } else {
                        val stepDesc = "Type \"${tool.text.take(30)}\""
                        addStep(stepDesc)
                        if (!confirmStepIfRequired(stepDesc, currentScreen.packageName)) {
                            return cancelledResult(steps, startedAt)
                        }
                        svc.performTypeText(target, tool.text, submit = tool.submit)
                        delay(450L)
                        if (tool.leave) {
                            return AgentTaskResult(
                                spokenReply = "I've entered the text in the field for you to review.",
                                cardTitle = "Draft Entered",
                                cardBody = tool.text,
                                steps = steps,
                                durationMs = System.currentTimeMillis() - startedAt
                            )
                        }
                    }
                }

                is AgentActionTool.ScrollPane -> {
                    val target = tool.refId?.let { id -> currentScreen.controls.firstOrNull { it.refId == id } }
                        ?: currentScreen.controls.firstOrNull { it.scrollable }
                    val stepDesc = "Scroll ${tool.direction.name.lowercase()}"
                    addStep(stepDesc)
                    svc.performScroll(target, tool.direction)
                    delay(650L)
                }

                is AgentActionTool.SwipeScreen -> {
                    val target = tool.refId?.let { id -> currentScreen.controls.firstOrNull { it.refId == id } }
                    addStep("Swipe ${tool.direction.name.lowercase()}")
                    svc.performSwipe(tool.direction, target)
                    delay(600L)
                }

                is AgentActionTool.SystemKey -> {
                    addStep("System ${tool.key.name.lowercase()}")
                    if (!confirmStepIfRequired("Press ${tool.key.name.lowercase()}", currentScreen.packageName)) {
                        return cancelledResult(steps, startedAt)
                    }
                    withContext(Dispatchers.Main) {
                        svc.performGlobalNavigation(tool.key)
                    }
                    delay(650L)
                }

                is AgentActionTool.MediaControl -> {
                    addStep("Media ${tool.action.name.lowercase()}")
                    withContext(Dispatchers.Main) {
                        svc.performMediaControl(tool.action)
                    }
                    delay(300L)
                }

                is AgentActionTool.AnnotatePoint -> {
                    val target = currentScreen.controls.firstOrNull { it.refId == tool.refId }
                    if (target != null) {
                        addStep(if (tool.circle) "Circled '${target.label}'" else "Pointed at '${target.label}'")
                        svc.animateCursorTo(target.centerXPx(), target.centerYPx())
                        svc.showAnnotationHighlight(target.rectPx(), circle = tool.circle)
                        return AgentTaskResult(
                            spokenReply = "Here's ${target.label.ifBlank { "that control" }}.",
                            cardTitle = "Highlighted Control",
                            cardBody = target.label,
                            steps = steps,
                            durationMs = System.currentTimeMillis() - startedAt
                        )
                    }
                }

                is AgentActionTool.AnnotateBox -> {
                    val r = Rect(
                        (tool.leftNorm / 1000f * currentScreen.widthPx).toInt(),
                        (tool.topNorm / 1000f * currentScreen.heightPx).toInt(),
                        (tool.rightNorm / 1000f * currentScreen.widthPx).toInt(),
                        (tool.bottomNorm / 1000f * currentScreen.heightPx).toInt()
                    )
                    svc.showAnnotationHighlight(r, circle = false)
                    return AgentTaskResult(
                        spokenReply = "Highlighted that area on screen.",
                        steps = steps,
                        durationMs = System.currentTimeMillis() - startedAt
                    )
                }

                is AgentActionTool.AnnotateDraw -> {
                    if (tool.append) drawnStrokes.addAll(tool.strokes)
                    else drawnStrokes = tool.strokes.toMutableList()
                    addStep("Drew ${tool.strokes.size} ink strokes")
                    if (fromOverlay) {
                        svc.showFloatingInkCanvas(drawnStrokes.toList())
                    }
                    return AgentTaskResult(
                        spokenReply = "Here's your drawing. You can save it as a PNG.",
                        cardTitle = "Luna Sketch (${drawnStrokes.size} strokes)",
                        cardBody = "Tap Save PNG to store it in Pictures/Luna AI.",
                        steps = steps,
                        durationMs = System.currentTimeMillis() - startedAt,
                        inkStrokes = drawnStrokes.toList()
                    )
                }

                is AgentActionTool.Speak -> {
                    addStep(tool.message)
                    val st = if (tool.isBlocked) TaskOutcomeStatus.BLOCKED else TaskOutcomeStatus.REPLIED
                    if (fromOverlay) svc.showFloatingReplyBubble(tool.message)
                    return AgentTaskResult(
                        spokenReply = tool.message,
                        cardTitle = if (tool.isBlocked) "Action Needed" else "Luna",
                        cardBody = tool.message,
                        steps = steps,
                        status = st,
                        durationMs = System.currentTimeMillis() - startedAt
                    )
                }

                is AgentActionTool.Finish -> {
                    addStep("Verified: ${tool.message}")
                    if (prefs.teachNextTask && steps.isNotEmpty()) {
                        skillsStore.publishLessonDraft(goal, steps)
                        controlStore.update { it.copy(teachNextTask = false) }
                    }
                    if (fromOverlay) svc.showFloatingReplyBubble(tool.message)
                    return AgentTaskResult(
                        spokenReply = tool.message,
                        cardTitle = if (tool.isAnswer) "Screen Answer" else "Task Completed",
                        cardBody = tool.message,
                        steps = steps,
                        status = TaskOutcomeStatus.DONE,
                        durationMs = System.currentTimeMillis() - startedAt
                    )
                }
            }
        }

        return AgentTaskResult(
            spokenReply = "Reached the ${DeviceAgentProtocol.MAX_TURNS}-step limit. Please check the app.",
            steps = steps,
            status = TaskOutcomeStatus.STOPPED,
            durationMs = System.currentTimeMillis() - startedAt
        )
    }

    private fun cancelledResult(steps: List<String>, startedAt: Long) = AgentTaskResult(
        spokenReply = "Stopped.",
        steps = steps,
        status = TaskOutcomeStatus.STOPPED,
        durationMs = System.currentTimeMillis() - startedAt
    )

    private suspend fun confirmStepIfRequired(description: String, pkg: String?): Boolean {
        if (controlStore.state.value.quickNavigation) return true
        return suspendCancellableCoroutine { cont ->
            _pendingConfirmation.value = PendingStepConfirmation(
                title = "Confirm Action",
                description = description,
                packageName = pkg,
                onConfirm = {
                    _pendingConfirmation.value = null
                    if (cont.isActive) cont.resume(true)
                },
                onCancel = {
                    _pendingConfirmation.value = null
                    if (cont.isActive) cont.resume(false)
                }
            )
        }
    }
}
