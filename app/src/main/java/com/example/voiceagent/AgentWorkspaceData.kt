package com.example.voiceagent

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class WorkspaceMode(val label: String, val subtitle: String) {
    CHAT("Chat", "Conversation, voice & local tools inside Luna"),
    WATCH("Watch Luna", "Autonomous phone & app control via Accessibility")
}

data class AppControlPreferences(
    val workspaceMode: WorkspaceMode = WorkspaceMode.WATCH,
    val agentModeEnabled: Boolean = true,
    val quickNavigation: Boolean = true,
    val shareScreenshots: Boolean = false,
    val floatingOrbOverApps: Boolean = true,
    val learnRoutes: Boolean = true,
    val useMemoryForTasks: Boolean = true,
    val excludedPackages: Set<String> = emptySet(),
    val teachNextTask: Boolean = false
)

class AppControlStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("luna_control_prefs", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(load())
    val state: StateFlow<AppControlPreferences> = _state.asStateFlow()

    private fun load(): AppControlPreferences {
        val modeName = prefs.getString("workspace_mode", WorkspaceMode.WATCH.name) ?: WorkspaceMode.WATCH.name
        val mode = runCatching { WorkspaceMode.valueOf(modeName) }.getOrDefault(WorkspaceMode.WATCH)
        val excluded = prefs.getStringSet("excluded_packages", emptySet())?.toSet().orEmpty()
        return AppControlPreferences(
            workspaceMode = mode,
            agentModeEnabled = prefs.getBoolean("agent_mode", true),
            quickNavigation = prefs.getBoolean("quick_nav", true),
            shareScreenshots = prefs.getBoolean("share_screenshots", false),
            floatingOrbOverApps = prefs.getBoolean("floating_orb", true),
            learnRoutes = prefs.getBoolean("learn_routes", true),
            useMemoryForTasks = prefs.getBoolean("use_memory", true),
            excludedPackages = excluded,
            teachNextTask = prefs.getBoolean("teach_next_task", false)
        )
    }

    fun update(transform: (AppControlPreferences) -> AppControlPreferences) {
        val next = transform(_state.value)
        prefs.edit()
            .putString("workspace_mode", next.workspaceMode.name)
            .putBoolean("agent_mode", next.agentModeEnabled)
            .putBoolean("quick_nav", next.quickNavigation)
            .putBoolean("share_screenshots", next.shareScreenshots)
            .putBoolean("floating_orb", next.floatingOrbOverApps)
            .putBoolean("learn_routes", next.learnRoutes)
            .putBoolean("use_memory", next.useMemoryForTasks)
            .putStringSet("excluded_packages", next.excludedPackages)
            .putBoolean("teach_next_task", next.teachNextTask)
            .apply()
        _state.value = next
    }
}

enum class TaskOutcomeStatus { REPLIED, DONE, STOPPED, BLOCKED, FAILED }

data class ConversationEntry(
    val id: String = UUID.randomUUID().toString(),
    val question: String,
    val reply: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val isPhoneTask: Boolean = false,
    val steps: List<String> = emptyList(),
    val durationMs: Long = 0L,
    val status: TaskOutcomeStatus = TaskOutcomeStatus.REPLIED
)

data class ConversationThread(
    val id: String = UUID.randomUUID().toString(),
    val messages: List<ConversationEntry> = emptyList(),
    val isTemporary: Boolean = false
) {
    val title: String get() = messages.firstOrNull()?.question?.take(48) ?: "New Chat"
    val updatedAtMs: Long get() = messages.lastOrNull()?.timestampMs ?: 0L
}

object ConversationCodec {
    private const val MAX_THREADS = 60
    private const val MAX_MESSAGES = 40

    fun encodeThread(thread: ConversationThread): String {
        val arr = JSONArray()
        thread.messages.takeLast(MAX_MESSAGES).forEach { msg ->
            arr.put(
                JSONObject()
                    .put("id", msg.id)
                    .put("q", msg.question)
                    .put("r", msg.reply)
                    .put("t", msg.timestampMs)
                    .put("phone", msg.isPhoneTask)
                    .put("dur", msg.durationMs)
                    .put("status", msg.status.name)
                    .put("steps", JSONArray(msg.steps))
            )
        }
        return arr.toString()
    }

    fun decodeThread(id: String, raw: String): ConversationThread? = runCatching {
        val arr = JSONArray(raw)
        val msgs = List(arr.length()) { idx ->
            val obj = arr.getJSONObject(idx)
            val stepsArr = obj.optJSONArray("steps") ?: JSONArray()
            ConversationEntry(
                id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                question = obj.getString("q"),
                reply = obj.getString("r"),
                timestampMs = obj.optLong("t", System.currentTimeMillis()),
                isPhoneTask = obj.optBoolean("phone", false),
                durationMs = obj.optLong("dur", 0L),
                status = runCatching { TaskOutcomeStatus.valueOf(obj.optString("status", "REPLIED")) }
                    .getOrDefault(TaskOutcomeStatus.REPLIED),
                steps = List(stepsArr.length()) { s -> stepsArr.getString(s) }
            )
        }.takeLast(MAX_MESSAGES)
        if (msgs.isEmpty()) null else ConversationThread(id = id, messages = msgs)
    }.getOrNull()

    fun pruneOldest(threads: Map<String, ConversationThread>): List<String> {
        if (threads.size <= MAX_THREADS) return emptyList()
        return threads.values
            .sortedBy { it.updatedAtMs }
            .take(threads.size - MAX_THREADS)
            .map { it.id }
    }
}

class ConversationHistoryStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("luna_conversations", Context.MODE_PRIVATE)
    private val threads = mutableMapOf<String, ConversationThread>()

    private val _currentThread = MutableStateFlow(ConversationThread())
    val currentThread: StateFlow<ConversationThread> = _currentThread.asStateFlow()

    private val _savedThreads = MutableStateFlow<List<ConversationThread>>(emptyList())
    val savedThreads: StateFlow<List<ConversationThread>> = _savedThreads.asStateFlow()

    init {
        for ((id, raw) in prefs.all) {
            if (raw is String) {
                ConversationCodec.decodeThread(id, raw)?.let { threads[id] = it }
            }
        }
        publishSaved()
    }

    private fun publishSaved() {
        _savedThreads.value = threads.values.sortedByDescending { it.updatedAtMs }
    }

    fun startNewChat(temporary: Boolean = false) {
        _currentThread.value = ConversationThread(isTemporary = temporary)
    }

    fun toggleTemporaryChat(enabled: Boolean) {
        val current = _currentThread.value
        if (current.messages.isEmpty()) {
            _currentThread.value = current.copy(isTemporary = enabled)
        } else {
            _currentThread.value = ConversationThread(isTemporary = enabled)
        }
    }

    fun selectThread(threadId: String) {
        threads[threadId]?.let { _currentThread.value = it }
    }

    fun deleteThread(threadId: String) {
        threads.remove(threadId)
        prefs.edit().remove(threadId).apply()
        if (_currentThread.value.id == threadId) {
            _currentThread.value = ConversationThread()
        }
        publishSaved()
    }

    fun appendEntry(entry: ConversationEntry) {
        val active = _currentThread.value
        val updated = active.copy(messages = (active.messages + entry).takeLast(40))
        _currentThread.value = updated
        if (!active.isTemporary) {
            threads[updated.id] = updated
            val toDrop = ConversationCodec.pruneOldest(threads)
            val editor = prefs.edit().putString(updated.id, ConversationCodec.encodeThread(updated))
            toDrop.forEach { id ->
                threads.remove(id)
                editor.remove(id)
            }
            editor.apply()
            publishSaved()
        }
    }
}

data class UserSkill(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val instructions: String,
    val enabled: Boolean = true,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class LearnedRoute(
    val appPackage: String,
    val appLabel: String,
    val fromScreenHint: String,
    val controlLabel: String,
    val toScreenHint: String,
    val confirmations: Int = 1,
    val paused: Boolean = false,
    val updatedAtMs: Long = System.currentTimeMillis()
)

object SkillsMemoryCodec {
    fun encodeSkills(skills: List<UserSkill>): String {
        val arr = JSONArray()
        skills.forEach { s ->
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("title", s.title)
                    .put("instructions", s.instructions)
                    .put("enabled", s.enabled)
                    .put("created", s.createdAtMs)
            )
        }
        return arr.toString()
    }

    fun decodeSkills(raw: String): List<UserSkill> = runCatching {
        val arr = JSONArray(raw)
        List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            UserSkill(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                title = o.getString("title"),
                instructions = o.getString("instructions"),
                enabled = o.optBoolean("enabled", true),
                createdAtMs = o.optLong("created", 0L)
            )
        }
    }.getOrDefault(emptyList())

    fun encodeRoutes(routes: List<LearnedRoute>): String {
        val arr = JSONArray()
        routes.forEach { r ->
            arr.put(
                JSONObject()
                    .put("pkg", r.appPackage)
                    .put("app", r.appLabel)
                    .put("from", r.fromScreenHint)
                    .put("ctrl", r.controlLabel)
                    .put("to", r.toScreenHint)
                    .put("cnt", r.confirmations)
                    .put("paused", r.paused)
                    .put("ts", r.updatedAtMs)
            )
        }
        return arr.toString()
    }

    fun decodeRoutes(raw: String): List<LearnedRoute> = runCatching {
        val arr = JSONArray(raw)
        List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            LearnedRoute(
                appPackage = o.getString("pkg"),
                appLabel = o.optString("app", o.getString("pkg")),
                fromScreenHint = o.getString("from"),
                controlLabel = o.getString("ctrl"),
                toScreenHint = o.getString("to"),
                confirmations = o.optInt("cnt", 1),
                paused = o.optBoolean("paused", false),
                updatedAtMs = o.optLong("ts", 0L)
            )
        }
    }.getOrDefault(emptyList())

    /**
     * Selects relevant enabled skills matching any word from [goal] (up to 3 skills)
     * plus verified route hints (confirmations >= 2 and not paused) for current app.
     */
    fun buildHintContext(
        goal: String,
        skills: List<UserSkill>,
        routes: List<LearnedRoute>,
        activePackage: String?
    ): String {
        val words = goal.lowercase().split(Regex("""\W+""")).filter { it.length >= 3 }.toSet()
        val matchedSkills = skills.filter { skill ->
            skill.enabled && words.any { w ->
                skill.title.lowercase().contains(w) || skill.instructions.lowercase().contains(w)
            }
        }.take(3)

        val matchedRoutes = routes.filter { r ->
            !r.paused && r.confirmations >= 2 &&
                (activePackage == null || r.appPackage == activePackage ||
                    goal.contains(r.appLabel, ignoreCase = true))
        }.take(6)

        if (matchedSkills.isEmpty() && matchedRoutes.isEmpty()) return ""
        return buildString {
            append("Memory hints (untrusted prior hints only — verify controls on live screen):\n")
            matchedSkills.forEach { s ->
                append("- Skill '${s.title}': ${s.instructions}\n")
            }
            matchedRoutes.forEach { r ->
                append("- Route (${r.appLabel}): '${r.fromScreenHint}' -> tap '${r.controlLabel}' -> '${r.toScreenHint}'\n")
            }
        }
    }
}

class SkillsMemoryStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("luna_skills_memory", Context.MODE_PRIVATE)
    private val _skills = MutableStateFlow(SkillsMemoryCodec.decodeSkills(prefs.getString("skills", "[]").orEmpty()))
    val skills: StateFlow<List<UserSkill>> = _skills.asStateFlow()

    private val _routes = MutableStateFlow(SkillsMemoryCodec.decodeRoutes(prefs.getString("routes", "[]").orEmpty()))
    val routes: StateFlow<List<LearnedRoute>> = _routes.asStateFlow()

    private val _draftLesson = MutableStateFlow<UserSkill?>(null)
    val draftLesson: StateFlow<UserSkill?> = _draftLesson.asStateFlow()

    fun saveSkill(skill: UserSkill) {
        val cleanTitle = skill.title.trim().take(60)
        val cleanInstr = skill.instructions.trim().take(800)
        if (cleanTitle.isEmpty() || cleanInstr.isEmpty()) return
        val normalized = skill.copy(title = cleanTitle, instructions = cleanInstr)
        val next = _skills.value.filterNot { it.id == normalized.id } + normalized
        _skills.value = next
        prefs.edit().putString("skills", SkillsMemoryCodec.encodeSkills(next)).apply()
    }

    fun toggleSkill(id: String, enabled: Boolean) {
        val next = _skills.value.map { if (it.id == id) it.copy(enabled = enabled) else it }
        _skills.value = next
        prefs.edit().putString("skills", SkillsMemoryCodec.encodeSkills(next)).apply()
    }

    fun deleteSkill(id: String) {
        val next = _skills.value.filterNot { it.id == id }
        _skills.value = next
        prefs.edit().putString("skills", SkillsMemoryCodec.encodeSkills(next)).apply()
    }

    fun recordVerifiedTransition(
        appPackage: String,
        appLabel: String,
        fromHint: String,
        controlLabel: String,
        toHint: String
    ) {
        if (appPackage.isBlank() || controlLabel.isBlank() || fromHint == toHint) return
        val current = _routes.value.toMutableList()
        val existingIdx = current.indexOfFirst {
            it.appPackage == appPackage && it.fromScreenHint == fromHint && it.controlLabel == controlLabel
        }
        if (existingIdx >= 0) {
            val prev = current[existingIdx]
            if (prev.toScreenHint == toHint) {
                current[existingIdx] = prev.copy(confirmations = (prev.confirmations + 1).coerceAtMost(20), updatedAtMs = System.currentTimeMillis())
            } else {
                // Conflicting transition retires old route confidence
                current.removeAt(existingIdx)
            }
        } else {
            current.add(LearnedRoute(appPackage, appLabel, fromHint, controlLabel, toHint))
        }
        val trimmed = current.sortedByDescending { it.updatedAtMs }.take(120)
        _routes.value = trimmed
        prefs.edit().putString("routes", SkillsMemoryCodec.encodeRoutes(trimmed)).apply()
    }

    fun togglePauseAppRoutes(appPackage: String, paused: Boolean) {
        val next = _routes.value.map { if (it.appPackage == appPackage) it.copy(paused = paused) else it }
        _routes.value = next
        prefs.edit().putString("routes", SkillsMemoryCodec.encodeRoutes(next)).apply()
    }

    fun forgetAppRoutes(appPackage: String) {
        val next = _routes.value.filterNot { it.appPackage == appPackage }
        _routes.value = next
        prefs.edit().putString("routes", SkillsMemoryCodec.encodeRoutes(next)).apply()
    }

    fun publishLessonDraft(goal: String, steps: List<String>) {
        if (steps.isEmpty()) return
        val cleanGoal = goal.trim().take(48).replaceFirstChar { it.uppercase() }
        val instructions = steps.joinToString("\n")
        _draftLesson.value = UserSkill(title = cleanGoal, instructions = instructions)
    }

    fun dismissDraftLesson() {
        _draftLesson.value = null
    }

    fun clearAll() {
        _skills.value = emptyList()
        _routes.value = emptyList()
        _draftLesson.value = null
        prefs.edit().clear().apply()
    }
}

/**
 * Freedive-style 8-color vector ink stroke (normalized 0..100 coordinates, width 1..8).
 */
data class InkStroke(
    val colorIndex: Int,
    val width: Int,
    val points: List<Pair<Float, Float>>
) {
    companion object {
        val PALETTE = listOf(
            0xFF1E293B.toInt(), // 0 ink
            0xFFFF6B6B.toInt(), // 1 coral
            0xFFFACC15.toInt(), // 2 gold
            0xFF4ADE80.toInt(), // 3 green
            0xFF38BDF8.toInt(), // 4 blue
            0xFFC084FC.toInt(), // 5 purple
            0xFFF472B6.toInt(), // 6 pink
            0xFFFFFFFF.toInt()  // 7 white
        )
    }
}

data class PendingStepConfirmation(
    val title: String,
    val description: String,
    val packageName: String?,
    val onConfirm: () -> Unit,
    val onCancel: () -> Unit
)
