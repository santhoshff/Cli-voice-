package com.example.voiceagent

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Paint
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun WorkspaceModePill(
    mode: WorkspaceMode,
    accessibilityConnected: Boolean,
    onSelect: (WorkspaceMode) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = CircleShape,
        color = Color.White.copy(alpha = 0.08f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            WorkspaceMode.entries.forEach { item ->
                val selected = item == mode
                val bg = if (selected) Color(0xFF2B5CFF).copy(alpha = 0.88f) else Color.Transparent
                Surface(
                    shape = CircleShape,
                    color = bg,
                    modifier = Modifier.clickable(role = Role.Tab) { onSelect(item) }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        if (item == WorkspaceMode.WATCH) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(if (accessibilityConnected) Color(0xFF4ADE80) else Color(0xFFFBBF24))
                            )
                        }
                        Text(
                            text = item.label,
                            color = Color.White.copy(alpha = if (selected) 1f else 0.72f),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun StepTimelineCard(
    steps: List<String>,
    isRunning: Boolean,
    isPaused: Boolean,
    durationMs: Long,
    onTogglePause: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember(isRunning) { mutableStateOf(isRunning) }
    if (steps.isEmpty() && !isRunning) return

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = Color.White.copy(alpha = 0.07f),
        border = BorderStroke(1.dp, Color(0xFF22D3EE).copy(alpha = if (isRunning) 0.55f else 0.22f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val durText = if (durationMs > 0L) " • ${String.format(Locale.US, "%.1fs", durationMs / 1000f)}" else ""
                Text(
                    text = if (isRunning) {
                        if (isPaused) "Paused (${steps.size} steps)" else "Watching & acting (${steps.size} steps)…"
                    } else {
                        "See steps (${steps.size})$durText"
                    },
                    color = Color(0xFF7DD3FC),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .weight(1f)
                        .clickable { expanded = !expanded }
                )
                if (isRunning) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(
                            onClick = onTogglePause,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text(if (isPaused) "Resume" else "Pause", color = Color.White, style = MaterialTheme.typography.labelSmall)
                        }
                        TextButton(
                            onClick = onStop,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("Stop", color = Color(0xFFFF6B6B), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                } else {
                    Text(
                        text = if (expanded) "Hide" else "Show",
                        color = Color.White.copy(alpha = 0.65f),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.clickable { expanded = !expanded }
                    )
                }
            }
            AnimatedVisibility(visible = expanded && steps.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    steps.forEachIndexed { idx, s ->
                        Text(
                            text = "${idx + 1}. $s",
                            color = Color.White.copy(alpha = 0.82f),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun EmailDraftActionCard(
    subject: String,
    body: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = Color(0xFF121827),
        border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.45f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Email Draft (Recipient Blank)", color = Color(0xFF38BDF8), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                Text("×", color = Color.White.copy(alpha = 0.6f), modifier = Modifier.clickable { onDismiss() }.padding(4.dp))
            }
            Text("Subject: $subject", color = Color.White, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(body, color = Color.White.copy(alpha = 0.82f), style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        clipboard.setText(AnnotatedString("Subject: $subject\n\n$body"))
                        Toast.makeText(context, "Draft copied to clipboard", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Copy Draft")
                }
                Button(
                    onClick = { PhoneToolsEngine.launchEmailIntent(context, subject, body) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Open in Mail")
                }
            }
        }
    }
}

@Composable
fun CountdownTimerCard(
    totalSeconds: Int,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var remaining by remember(totalSeconds) { mutableStateOf(totalSeconds) }
    var running by remember(totalSeconds) { mutableStateOf(true) }

    LaunchedEffect(totalSeconds, running) {
        while (running && remaining > 0) {
            delay(1000L)
            remaining -= 1
        }
    }

    val h = remaining / 3600
    val m = (remaining % 3600) / 60
    val s = remaining % 60
    val formatted = if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%02d:%02d", m, s)

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = Color(0xFF121827),
        border = BorderStroke(1.dp, if (remaining == 0) Color(0xFF4ADE80) else Color(0xFF22D3EE).copy(alpha = 0.45f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(if (remaining == 0) "Time's up!" else "Countdown Timer", color = Color(0xFF22D3EE), style = MaterialTheme.typography.labelMedium)
                Text("×", color = Color.White.copy(alpha = 0.6f), modifier = Modifier.clickable { onDismiss() }.padding(4.dp))
            }
            Text(formatted, color = Color.White, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { running = !running }, modifier = Modifier.weight(1f)) {
                    Text(if (running) "Pause" else "Resume")
                }
                Button(onClick = { PhoneToolsEngine.launchSystemTimerIntent(context, totalSeconds, "Luna Timer") }, modifier = Modifier.weight(1f)) {
                    Text("Clock App")
                }
            }
        }
    }
}

@Composable
fun InkSketchCard(
    strokes: List<InkStroke>,
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = Color(0xFF0B0F1A),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = Color.White, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Save PNG",
                        color = Color(0xFF22D3EE),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable {
                            val ok = saveStrokesPng(context, strokes)
                            Toast.makeText(
                                context,
                                if (ok) "Saved to Pictures/Luna AI" else "Could not save PNG",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    )
                    Text("×", color = Color.White.copy(alpha = 0.65f), modifier = Modifier.clickable { onDismiss() }.padding(4.dp))
                }
            }
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF070A12))
            ) {
                strokes.forEach { stroke ->
                    val colorInt = InkStroke.PALETTE.getOrElse(stroke.colorIndex) { 0xFFFFFFFF.toInt() }
                    val path = Path()
                    stroke.points.forEachIndexed { idx, (px, py) ->
                        val x = (px / 100f) * size.width
                        val y = (py / 100f) * size.height
                        if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                    drawPath(
                        path = path,
                        color = Color(colorInt),
                        style = Stroke(width = stroke.width * 3f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                }
            }
        }
    }
}

private fun saveStrokesPng(context: Context, strokes: List<InkStroke>): Boolean = runCatching {
    val sizePx = 1024
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val c = android.graphics.Canvas(bmp)
    c.drawColor(android.graphics.Color.parseColor("#FF0B0F1A"))
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    strokes.forEach { s ->
        paint.color = InkStroke.PALETTE.getOrElse(s.colorIndex) { android.graphics.Color.WHITE }
        paint.strokeWidth = s.width * 5f
        val path = android.graphics.Path()
        s.points.forEachIndexed { i, (px, py) ->
            val x = (px / 100f) * sizePx
            val y = (py / 100f) * sizePx
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        c.drawPath(path, paint)
    }
    val fileName = "Luna_AI_drawing_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.png"
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Luna AI")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
    }
    val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
    context.contentResolver.openOutputStream(uri)?.use { out ->
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
    } ?: return false
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        context.contentResolver.update(uri, values, null, null)
    }
    bmp.recycle()
    true
}.getOrDefault(false)

@Composable
fun WorkspaceDrawerDialog(
    currentThread: ConversationThread,
    savedThreads: List<ConversationThread>,
    accessibilityConnected: Boolean,
    onNewChat: (temporary: Boolean) -> Unit,
    onSelectThread: (String) -> Unit,
    onDeleteThread: (String) -> Unit,
    onOpenPhoneControl: () -> Unit,
    onOpenSkills: () -> Unit,
    onOpenQuickTools: () -> Unit,
    onOpenModelVoice: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF101522),
        titleContentColor = Color.White,
        textContentColor = Color.White,
        title = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Luna Workspace", style = MaterialTheme.typography.titleMedium)
                if (currentThread.isTemporary) {
                    Surface(shape = CircleShape, color = Color(0xFF9333EA).copy(alpha = 0.25f)) {
                        Text("Temporary", color = Color(0xFFE9D5FF), style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
                    }
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { onNewChat(false); onDismiss() },
                        modifier = Modifier.weight(1f)
                    ) { Text("New Chat") }
                    OutlinedButton(
                        onClick = { onNewChat(!currentThread.isTemporary); onDismiss() },
                        modifier = Modifier.weight(1f)
                    ) { Text(if (currentThread.isTemporary) "Exit Temp" else "Temp Chat") }
                }

                HorizontalDivider(color = Color.White.copy(alpha = 0.1f))

                WorkspaceMenuRow(
                    title = "Phone Control & Floating Orb",
                    subtitle = if (accessibilityConnected) "Accessibility Connected • Ready across apps" else "Tap to enable Watch Luna & floating orb",
                    accentColor = if (accessibilityConnected) Color(0xFF4ADE80) else Color(0xFFFBBF24),
                    onClick = { onDismiss(); onOpenPhoneControl() }
                )
                WorkspaceMenuRow(
                    title = "Skills & Route Memory",
                    subtitle = "Save custom workflows, teach tasks & manage learned routes",
                    accentColor = Color(0xFF22D3EE),
                    onClick = { onDismiss(); onOpenSkills() }
                )
                WorkspaceMenuRow(
                    title = "Quick Tools & Examples",
                    subtitle = "Math, unit converter, world clock, timers, drafts & sketches",
                    accentColor = Color(0xFFA78BFA),
                    onClick = { onDismiss(); onOpenQuickTools() }
                )
                WorkspaceMenuRow(
                    title = "Model, API Key & Voice",
                    subtitle = "Gemini, Claude, OpenAI, OpenRouter, DeepSeek, Custom + Voices",
                    accentColor = Color(0xFF60A5FA),
                    onClick = { onDismiss(); onOpenModelVoice() }
                )

                HorizontalDivider(color = Color.White.copy(alpha = 0.1f))
                Text("Recent Conversations (${savedThreads.size})", style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.7f))

                if (savedThreads.isEmpty()) {
                    Text("No saved conversations yet.", style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.45f))
                } else {
                    savedThreads.take(20).forEach { thread ->
                        val active = thread.id == currentThread.id && !currentThread.isTemporary
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (active) Color(0xFF2B5CFF).copy(alpha = 0.25f) else Color.White.copy(alpha = 0.05f),
                            modifier = Modifier.fillMaxWidth().clickable {
                                onSelectThread(thread.id)
                                onDismiss()
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(thread.title, color = Color.White, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${thread.messages.size} turns", color = Color.White.copy(alpha = 0.5f), style = MaterialTheme.typography.labelSmall)
                                }
                                Text(
                                    "🗑",
                                    modifier = Modifier.clickable { onDeleteThread(thread.id) }.padding(horizontal = 6.dp)
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
private fun WorkspaceMenuRow(
    title: String,
    subtitle: String,
    accentColor: Color,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color.White.copy(alpha = 0.06f),
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = Color.White, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = Color.White.copy(alpha = 0.65f), style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
fun PhoneControlSetupDialog(
    prefs: AppControlPreferences,
    accessibilityConnected: Boolean,
    onUpdatePrefs: ((AppControlPreferences) -> AppControlPreferences) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var excludedInput by remember(prefs.excludedPackages) {
        mutableStateOf(prefs.excludedPackages.joinToString(", "))
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF101522),
        titleContentColor = Color.White,
        textContentColor = Color.White,
        title = { Text("Phone Control (Freedive Mode)", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (accessibilityConnected) Color(0xFF064E3B).copy(alpha = 0.55f) else Color(0xFF78350F).copy(alpha = 0.45f),
                    border = BorderStroke(1.dp, if (accessibilityConnected) Color(0xFF4ADE80) else Color(0xFFFBBF24))
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = if (accessibilityConnected) "Luna Control Accessibility is ON" else "Enable Luna Control in Accessibility",
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.labelLarge
                        )
                        Text(
                            text = "Lets Luna read visible UI controls, tap buttons, fill fields, scroll panes, and float the Ask Luna orb over other apps.",
                            color = Color.White.copy(alpha = 0.78f),
                            style = MaterialTheme.typography.labelSmall
                        )
                        Button(
                            onClick = {
                                runCatching {
                                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (accessibilityConnected) "Accessibility Settings" else "Enable Accessibility Now")
                        }
                    }
                }

                ControlSwitchRow(
                    title = "Agent Mode (Share UI Controls)",
                    subtitle = "Allow Watch Luna to inspect visible controls and operate apps",
                    checked = prefs.agentModeEnabled,
                    onCheckedChange = { v -> onUpdatePrefs { it.copy(agentModeEnabled = v) } }
                )
                ControlSwitchRow(
                    title = "Quick Navigation (Auto-Step)",
                    subtitle = "Run verified routine taps smoothly. Turn OFF to confirm every tap individually.",
                    checked = prefs.quickNavigation,
                    onCheckedChange = { v -> onUpdatePrefs { it.copy(quickNavigation = v) } }
                )
                ControlSwitchRow(
                    title = "Share Screenshots (Android 11+)",
                    subtitle = "Send screen image for unlabeled buttons & visual checks (off by default for privacy)",
                    checked = prefs.shareScreenshots,
                    onCheckedChange = { v -> onUpdatePrefs { it.copy(shareScreenshots = v) } }
                )
                ControlSwitchRow(
                    title = "Floating Orb Over Apps",
                    subtitle = "Show draggable Ask Luna orb & live task pill outside Luna AI",
                    checked = prefs.floatingOrbOverApps,
                    onCheckedChange = { v -> onUpdatePrefs { it.copy(floatingOrbOverApps = v) } }
                )
                ControlSwitchRow(
                    title = "Teach Next Watch Task",
                    subtitle = "Capture verified steps from your next Watch Luna task into a reusable Skill",
                    checked = prefs.teachNextTask,
                    onCheckedChange = { v -> onUpdatePrefs { it.copy(teachNextTask = v) } }
                )

                OutlinedTextField(
                    value = excludedInput,
                    onValueChange = { excludedInput = it },
                    label = { Text("Excluded Packages (comma-separated)") },
                    placeholder = { Text("com.android.settings, com.whatsapp") },
                    singleLine = false,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(
                    onClick = {
                        val set = excludedInput.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                        onUpdatePrefs { it.copy(excludedPackages = set) }
                        Toast.makeText(context, "Excluded apps updated", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Save Excluded Packages")
                }

                Text(
                    "Tip: Pull down Android Quick Settings, tap Edit, and drag 'Ask Luna' into your tiles for one-tap access from anywhere.",
                    color = Color.White.copy(alpha = 0.6f),
                    style = MaterialTheme.typography.labelSmall
                )
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text("Done") }
        }
    )
}

@Composable
private fun ControlSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = Color.White, style = MaterialTheme.typography.labelLarge)
            Text(subtitle, color = Color.White.copy(alpha = 0.62f), style = MaterialTheme.typography.labelSmall)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
fun SkillsAndMemoryDialog(
    prefs: AppControlPreferences,
    skills: List<UserSkill>,
    routes: List<LearnedRoute>,
    draftLesson: UserSkill?,
    onUpdatePrefs: ((AppControlPreferences) -> AppControlPreferences) -> Unit,
    onSaveSkill: (UserSkill) -> Unit,
    onToggleSkill: (String, Boolean) -> Unit,
    onDeleteSkill: (String) -> Unit,
    onDismissDraft: () -> Unit,
    onTogglePauseAppRoutes: (String, Boolean) -> Unit,
    onForgetAppRoutes: (String) -> Unit,
    onClearAll: () -> Unit,
    onDismiss: () -> Unit
) {
    var titleDraft by remember(draftLesson) { mutableStateOf(draftLesson?.title.orEmpty()) }
    var instrDraft by remember(draftLesson) { mutableStateOf(draftLesson?.instructions.orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF101522),
        titleContentColor = Color.White,
        textContentColor = Color.White,
        title = { Text("Skills & Route Memory", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ControlSwitchRow(
                    title = "Learn App Routes Locally",
                    subtitle = "Remember verified screen transitions after 2 confirming tasks",
                    checked = prefs.learnRoutes,
                    onCheckedChange = { v -> onUpdatePrefs { it.copy(learnRoutes = v) } }
                )
                ControlSwitchRow(
                    title = "Use Memory Hints in Tasks",
                    subtitle = "Include enabled skills & verified routes when planning",
                    checked = prefs.useMemoryForTasks,
                    onCheckedChange = { v -> onUpdatePrefs { it.copy(useMemoryForTasks = v) } }
                )

                HorizontalDivider(color = Color.White.copy(alpha = 0.1f))
                Text(if (draftLesson != null) "Review Taught Skill Draft" else "Add Custom Skill", style = MaterialTheme.typography.labelLarge, color = Color(0xFF22D3EE))
                OutlinedTextField(
                    value = titleDraft,
                    onValueChange = { titleDraft = it },
                    label = { Text("Skill Title") },
                    placeholder = { Text("Check Stopwatch") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = instrDraft,
                    onValueChange = { instrDraft = it },
                    label = { Text("Instructions") },
                    placeholder = { Text("Open Clock and switch to the Stopwatch tab") },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            onSaveSkill(UserSkill(title = titleDraft, instructions = instrDraft))
                            titleDraft = ""
                            instrDraft = ""
                            onDismissDraft()
                        },
                        enabled = titleDraft.isNotBlank() && instrDraft.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) { Text("Save Skill") }
                    if (draftLesson != null) {
                        OutlinedButton(onClick = { onDismissDraft(); titleDraft = ""; instrDraft = "" }) {
                            Text("Discard")
                        }
                    }
                }

                if (skills.isNotEmpty()) {
                    Text("Saved Skills (${skills.size})", style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.7f))
                    skills.forEach { sk ->
                        Surface(shape = RoundedCornerShape(12.dp), color = Color.White.copy(alpha = 0.05f), modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(sk.title, color = Color.White, style = MaterialTheme.typography.labelLarge)
                                    Text(sk.instructions, color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                Switch(checked = sk.enabled, onCheckedChange = { onToggleSkill(sk.id, it) })
                                Text("🗑", modifier = Modifier.clickable { onDeleteSkill(sk.id) }.padding(start = 8.dp))
                            }
                        }
                    }
                }

                val byApp = routes.groupBy { it.appPackage }
                if (byApp.isNotEmpty()) {
                    Text("Learned Routes (${routes.size})", style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.7f))
                    byApp.forEach { (pkg, list) ->
                        val label = list.first().appLabel
                        val paused = list.all { it.paused }
                        val confirmed = list.count { it.confirmations >= 2 }
                        Surface(shape = RoundedCornerShape(12.dp), color = Color.White.copy(alpha = 0.05f), modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(label, color = Color.White, style = MaterialTheme.typography.labelLarge)
                                    Text("$confirmed verified • ${list.size} transitions", color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.labelSmall)
                                }
                                TextButton(onClick = { onTogglePauseAppRoutes(pkg, !paused) }) {
                                    Text(if (paused) "Resume" else "Pause", style = MaterialTheme.typography.labelSmall)
                                }
                                TextButton(onClick = { onForgetAppRoutes(pkg) }) {
                                    Text("Forget", color = Color(0xFFFF6B6B), style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }

                if (skills.isNotEmpty() || routes.isNotEmpty()) {
                    TextButton(onClick = onClearAll) {
                        Text("Clear All Skills & Route Memory", color = Color(0xFFFF6B6B))
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
fun QuickToolsCatalogDialog(
    onRunCommand: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val examples = listOf(
        "Math & Units" to listOf("18 * 4", "15% of 80", "5 miles to km", "72 F to C", "1 GiB to MiB"),
        "World Clock" to listOf("What time is it in Tokyo?", "9 am in New York to London", "UTC time"),
        "Device & System" to listOf("How much battery is left?", "How much storage is free?", "Set a timer for 5 minutes", "Open Wi-Fi settings"),
        "Freedive Agent & Sketch" to listOf("Open Clock and go to Stopwatch", "Draft a short email asking Jo to move rehearsal to Friday", "Draw a sleepy kitten with a heart", "Inspect screen")
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF101522),
        titleContentColor = Color.White,
        textContentColor = Color.White,
        title = { Text("Quick Tools & Command Catalog", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "Tap any command to run it immediately. Select math or units in any other app and tap 'Luna Math' in Android's text menu too!",
                    color = Color.White.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.labelSmall
                )
                examples.forEach { (category, cmds) ->
                    Text(category, color = Color(0xFF22D3EE), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    cmds.forEach { cmd ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = Color.White.copy(alpha = 0.06f),
                            modifier = Modifier.fillMaxWidth().clickable {
                                onDismiss()
                                onRunCommand(cmd)
                            }
                        ) {
                            Text(
                                text = cmd,
                                color = Color.White.copy(alpha = 0.92f),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}
