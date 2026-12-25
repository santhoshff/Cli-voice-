package com.example.voiceagent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.animation.ValueAnimator
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.min

class LunaControlService : AccessibilityService() {

    companion object {
        private var instanceRef = WeakReference<LunaControlService>(null)
        val current: LunaControlService? get() = instanceRef.get()

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        private var onGoalSubmittedHook: ((String, Boolean) -> Unit)? = null
        private var onStopRequestedHook: (() -> Unit)? = null
        private var onPauseToggleHook: (() -> Boolean)? = null
        private var appInForeground: Boolean = false

        fun bindTaskCallbacks(
            onSubmitGoal: (goal: String, spoken: Boolean) -> Unit,
            onStopRequested: () -> Unit,
            onPauseToggle: () -> Boolean
        ) {
            onGoalSubmittedHook = onSubmitGoal
            onStopRequestedHook = onStopRequested
            onPauseToggleHook = onPauseToggle
        }

        fun setAppForeground(inForeground: Boolean) {
            appInForeground = inForeground
            current?.refreshFloatingVisibility()
        }

        fun requestShowAskBar() {
            current?.openAskBar()
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val windowManager by lazy { getSystemService(WindowManager::class.java) }
    private val controlStore by lazy { AppControlStore(this) }

    private var previousAppPackage: String? = null
    private var currentForegroundPackage: String? = null

    private var orbView: View? = null
    private var orbParams: WindowManager.LayoutParams? = null

    private var askBarView: View? = null
    private var askInputField: EditText? = null
    private var askMicButton: TextView? = null
    private var overlaySpeechRecognizer: SpeechRecognizer? = null
    private var overlayListening = false

    private var statusStripView: View? = null
    private var statusTitleView: TextView? = null
    private var statusSubtitleView: TextView? = null
    private var statusPauseBtn: TextView? = null
    private var isPausedVisual = false

    private var replyBubbleView: View? = null
    private var annotationOverlayView: AnnotationOverlayView? = null
    private var cursorView: PointerCursorView? = null
    private var inkCardView: View? = null

    private var orbXRatio = 0.94f
    private var orbYRatio = 0.46f

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
        _connected.value = true
        serviceScope.launch {
            controlStore.state.collect {
                refreshFloatingVisibility()
            }
        }
        refreshFloatingVisibility()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isNotBlank() && pkg != packageName && pkg != "com.android.systemui") {
            if (currentForegroundPackage != pkg) {
                previousAppPackage = currentForegroundPackage
                currentForegroundPackage = pkg
            }
        }
    }

    override fun onInterrupt() {
        onStopRequestedHook?.invoke()
        hideTaskOverlays()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instanceRef.get() === this) {
            instanceRef.clear()
        }
        _connected.value = false
        removeAllOverlays()
        serviceScope.cancel()
    }

    fun getPreviousAppPackage(): String? = previousAppPackage

    fun launchAppByPackage(pkg: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(pkg)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            ?: return false
        return runCatching { startActivity(intent); true }.getOrDefault(false)
    }

    fun refreshFloatingVisibility() {
        mainHandler.post {
            val prefs = controlStore.state.value
            val shouldShow = prefs.floatingOrbOverApps && !appInForeground
            if (shouldShow) {
                showOrbIfNeeded()
            } else {
                removeOrbAndAskBar()
            }
        }
    }

    private fun overlayLayoutParams(
        width: Int = WRAP_CONTENT,
        height: Int = WRAP_CONTENT,
        focusable: Boolean = false,
        touchable: Boolean = true
    ): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (!focusable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
    }

    private fun showOrbIfNeeded() {
        if (orbView != null) return
        val dm = resources.displayMetrics
        val size = dp(52)
        val params = overlayLayoutParams(size, size, focusable = false, touchable = true).apply {
            x = ((dm.widthPixels - size) * orbXRatio).toInt().coerceIn(dp(8), dm.widthPixels - size - dp(8))
            y = ((dm.heightPixels - size) * orbYRatio).toInt().coerceIn(dp(48), dm.heightPixels - size - dp(48))
        }

        val view = object : FrameLayout(this) {
            private var downRawX = 0f
            private var downRawY = 0f
            private var startX = 0
            private var startY = 0
            private var moved = false

            override fun onTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startX = params.x
                        startY = params.y
                        moved = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downRawX).toInt()
                        val dy = (event.rawY - downRawY).toInt()
                        if (abs(dx) > dp(6) || abs(dy) > dp(6)) moved = true
                        if (moved) {
                            params.x = (startX + dx).coerceIn(dp(6), dm.widthPixels - size - dp(6))
                            params.y = (startY + dy).coerceIn(dp(36), dm.heightPixels - size - dp(36))
                            orbXRatio = params.x.toFloat() / (dm.widthPixels - size).coerceAtLeast(1)
                            orbYRatio = params.y.toFloat() / (dm.heightPixels - size).coerceAtLeast(1)
                            runCatching { windowManager.updateViewLayout(this, params) }
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            toggleAskBar()
                        }
                        return true
                    }
                }
                return super.onTouchEvent(event)
            }
        }.apply {
            contentDescription = "Ask Luna"
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#FF005C"), Color.parseColor("#2B5CFF"), Color.parseColor("#0F172A"))
            ).apply {
                shape = GradientDrawable.OVAL
                setStroke(dp(2), Color.parseColor("#AA22D3EE"))
            }
            elevation = dp(8).toFloat()

            val innerDot = TextView(context).apply {
                text = "✦"
                textSize = 19f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            }
            addView(innerDot, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }

        if (runCatching { windowManager.addView(view, params) }.isSuccess) {
            orbView = view
            orbParams = params
        }
    }

    private fun toggleAskBar() {
        if (askBarView != null) dismissAskBar() else openAskBar()
    }

    fun openAskBar() {
        mainHandler.post {
            showOrbIfNeeded()
            if (askBarView != null) return@post

            val dm = resources.displayMetrics
            val barWidth = min(dp(332), dm.widthPixels - dp(24))
            val orbY = orbParams?.y ?: dp(140)
            val barY = if (orbY > dm.heightPixels / 2) orbY - dp(72) else orbY + dp(62)

            val params = overlayLayoutParams(barWidth, WRAP_CONTENT, focusable = true, touchable = true).apply {
                x = ((dm.widthPixels - barWidth) / 2).coerceAtLeast(dp(12))
                y = barY.coerceIn(dp(48), dm.heightPixels - dp(120))
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#F0101522"))
                    cornerRadius = dp(28).toFloat()
                    setStroke(dp(1), Color.parseColor("#44FFFFFF"))
                }
                elevation = dp(10).toFloat()
                setPadding(dp(12), dp(6), dp(8), dp(6))
            }

            val input = EditText(this).apply {
                hint = "Ask Luna…"
                setHintTextColor(Color.parseColor("#88FFFFFF"))
                setTextColor(Color.WHITE)
                textSize = 14f
                background = null
                maxLines = 2
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                imeOptions = EditorInfo.IME_ACTION_SEND
                setOnEditorActionListener { _, actionId, event ->
                    if (actionId == EditorInfo.IME_ACTION_SEND ||
                        (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                    ) {
                        val goal = text?.toString()?.trim().orEmpty()
                        if (goal.isNotEmpty()) submitOverlayGoal(goal, spoken = false)
                        true
                    } else false
                }
            }
            askInputField = input

            val micBtn = TextView(this).apply {
                text = "🎙"
                textSize = 16f
                setTextColor(Color.parseColor("#FF22D3EE"))
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(8), dp(8), dp(8))
                setOnClickListener { toggleOverlaySpeech() }
            }
            askMicButton = micBtn

            val sendBtn = TextView(this).apply {
                text = "↑"
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#FF2B5CFF"))
                }
                setPadding(dp(11), dp(6), dp(11), dp(6))
                setOnClickListener {
                    val goal = input.text?.toString()?.trim().orEmpty()
                    if (goal.isNotEmpty()) submitOverlayGoal(goal, spoken = false)
                }
            }

            val closeBtn = TextView(this).apply {
                text = "×"
                textSize = 18f
                setTextColor(Color.parseColor("#AAFFFFFF"))
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(6), dp(6), dp(6))
                setOnClickListener { dismissAskBar() }
            }

            row.addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(micBtn)
            row.addView(sendBtn)
            row.addView(closeBtn)

            if (runCatching { windowManager.addView(row, params) }.isSuccess) {
                askBarView = row
                input.requestFocus()
            }
        }
    }

    private fun submitOverlayGoal(goal: String, spoken: Boolean) {
        dismissAskBar()
        val hook = onGoalSubmittedHook
        if (hook != null) {
            hook.invoke(goal, spoken)
        } else {
            // Wake main activity safely if controller isn't mounted yet
            val launch = Intent(this, MainActivity::class.java)
                .putExtra("luna_pending_goal", goal)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { startActivity(launch) }
        }
    }

    private fun toggleOverlaySpeech() {
        if (overlayListening) {
            stopOverlaySpeech()
            return
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Grant microphone permission inside Luna AI first.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Speech recognition unavailable on this device.", Toast.LENGTH_SHORT).show()
            return
        }
        stopOverlaySpeech()
        val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        overlaySpeechRecognizer = recognizer
        overlayListening = true
        askMicButton?.text = "●"
        askMicButton?.setTextColor(Color.parseColor("#FFFF4F86"))

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onError(error: Int) {
                stopOverlaySpeech()
            }
            override fun onResults(results: Bundle?) {
                val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                stopOverlaySpeech()
                if (best.isNotEmpty()) {
                    submitOverlayGoal(best, spoken = true)
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val part = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (part.isNotEmpty()) askInputField?.setText(part)
            }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        recognizer.startListening(intent)
    }

    private fun stopOverlaySpeech() {
        overlayListening = false
        askMicButton?.text = "🎙"
        askMicButton?.setTextColor(Color.parseColor("#FF22D3EE"))
        runCatching { overlaySpeechRecognizer?.destroy() }
        overlaySpeechRecognizer = null
    }

    fun dismissAskBar() {
        mainHandler.post {
            stopOverlaySpeech()
            askBarView?.let { runCatching { windowManager.removeView(it) } }
            askBarView = null
            askInputField = null
            askMicButton = null
        }
    }

    fun showTaskStatusStrip(title: String, subtitle: String, paused: Boolean = false) {
        mainHandler.post {
            isPausedVisual = paused
            if (statusStripView == null) {
                val dm = resources.displayMetrics
                val width = min(dp(340), dm.widthPixels - dp(24))
                val params = overlayLayoutParams(width, WRAP_CONTENT, focusable = false, touchable = true).apply {
                    x = (dm.widthPixels - width) / 2
                    y = dp(42)
                }

                val root = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#EB0D121D"))
                        cornerRadius = dp(26).toFloat()
                        setStroke(dp(1), Color.parseColor("#5522D3EE"))
                    }
                    elevation = dp(10).toFloat()
                    setPadding(dp(12), dp(8), dp(10), dp(8))
                }

                val textCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                }
                val titleView = TextView(this).apply {
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    maxLines = 1
                }
                val subView = TextView(this).apply {
                    textSize = 12f
                    setTextColor(Color.parseColor("#FF7DD3FC"))
                    maxLines = 2
                }
                statusTitleView = titleView
                statusSubtitleView = subView
                textCol.addView(titleView)
                textCol.addView(subView)

                val pauseBtn = TextView(this).apply {
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#22FFFFFF"))
                        cornerRadius = dp(16).toFloat()
                    }
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                    setOnClickListener {
                        val nowPaused = onPauseToggleHook?.invoke() ?: false
                        text = if (nowPaused) "Resume" else "Pause"
                    }
                }
                statusPauseBtn = pauseBtn

                val stopBtn = TextView(this).apply {
                    text = "■ Stop"
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#FFDC2626"))
                        cornerRadius = dp(16).toFloat()
                    }
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                    setOnClickListener {
                        onStopRequestedHook?.invoke()
                        hideTaskOverlays()
                    }
                }

                val spacer = LinearLayout.LayoutParams(dp(6), 1)
                root.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                root.addView(pauseBtn)
                root.addView(View(this), spacer)
                root.addView(stopBtn)

                if (runCatching { windowManager.addView(root, params) }.isSuccess) {
                    statusStripView = root
                }
            }

            statusTitleView?.text = title
            statusSubtitleView?.text = subtitle
            statusPauseBtn?.text = if (paused) "Resume" else "Pause"
        }
    }

    fun showFloatingReplyBubble(replyText: String) {
        mainHandler.post {
            dismissFloatingReplyBubble()
            val dm = resources.displayMetrics
            val width = min(dp(320), dm.widthPixels - dp(28))
            val params = overlayLayoutParams(width, WRAP_CONTENT, focusable = false, touchable = true).apply {
                x = (dm.widthPixels - width) / 2
                y = dp(106)
            }

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#F2111827"))
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1), Color.parseColor("#6622D3EE"))
                }
                elevation = dp(12).toFloat()
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val header = TextView(this).apply {
                text = "Luna AI"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#FF22D3EE"))
            }
            val close = TextView(this).apply {
                text = "×"
                textSize = 18f
                setTextColor(Color.parseColor("#AAFFFFFF"))
                setPadding(dp(8), 0, dp(4), 0)
                setOnClickListener { dismissFloatingReplyBubble() }
            }
            topRow.addView(header, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            topRow.addView(close)

            val body = TextView(this).apply {
                text = replyText.take(600)
                textSize = 14f
                setTextColor(Color.WHITE)
                setPadding(0, dp(4), 0, 0)
            }
            card.addView(topRow)
            card.addView(body)

            if (runCatching { windowManager.addView(card, params) }.isSuccess) {
                replyBubbleView = card
            }
        }
    }

    fun dismissFloatingReplyBubble() {
        mainHandler.post {
            replyBubbleView?.let { runCatching { windowManager.removeView(it) } }
            replyBubbleView = null
        }
    }

    fun showAnnotationHighlight(rect: Rect, circle: Boolean) {
        mainHandler.post {
            dismissAnnotationHighlight()
            val dm = resources.displayMetrics
            val params = overlayLayoutParams(dm.widthPixels, dm.heightPixels, focusable = false, touchable = false)
            val view = AnnotationOverlayView(this, RectF(rect), circle)
            if (runCatching { windowManager.addView(view, params) }.isSuccess) {
                annotationOverlayView = view
                mainHandler.postDelayed({ dismissAnnotationHighlight() }, 4500L)
            }
        }
    }

    fun dismissAnnotationHighlight() {
        mainHandler.post {
            annotationOverlayView?.let { runCatching { windowManager.removeView(it) } }
            annotationOverlayView = null
        }
    }

    fun showFloatingInkCanvas(strokes: List<InkStroke>) {
        mainHandler.post {
            dismissInkCanvas()
            val dm = resources.displayMetrics
            val size = min(dp(320), dm.widthPixels - dp(24))
            val params = overlayLayoutParams(size, size + dp(48), focusable = false, touchable = true).apply {
                x = (dm.widthPixels - size) / 2
                y = (dm.heightPixels - size) / 2
            }

            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#F50B0F1A"))
                    cornerRadius = dp(22).toFloat()
                    setStroke(dp(1), Color.parseColor("#55FFFFFF"))
                }
                elevation = dp(12).toFloat()
                setPadding(dp(10), dp(8), dp(10), dp(10))
            }

            val inkView = InkCanvasView(this, strokes)

            val bar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val title = TextView(this).apply {
                text = "Luna Sketch"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            }
            val saveBtn = TextView(this).apply {
                text = "Save PNG"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#FF22D3EE"))
                setPadding(dp(10), dp(4), dp(10), dp(4))
                setOnClickListener {
                    val saved = saveInkBitmapToGallery(inkView.renderBitmap(size, size))
                    Toast.makeText(
                        this@LunaControlService,
                        if (saved) "Saved sketch to Pictures/Luna AI" else "Could not save image",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            val closeBtn = TextView(this).apply {
                text = "×"
                textSize = 18f
                setTextColor(Color.parseColor("#AAFFFFFF"))
                setPadding(dp(8), dp(2), dp(6), dp(2))
                setOnClickListener { dismissInkCanvas() }
            }
            bar.addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            bar.addView(saveBtn)
            bar.addView(closeBtn)

            container.addView(bar)
            container.addView(inkView, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

            if (runCatching { windowManager.addView(container, params) }.isSuccess) {
                inkCardView = container
            }
        }
    }

    fun dismissInkCanvas() {
        mainHandler.post {
            inkCardView?.let { runCatching { windowManager.removeView(it) } }
            inkCardView = null
        }
    }

    private fun saveInkBitmapToGallery(bmp: Bitmap): Boolean {
        return runCatching {
            val name = "Luna_AI_drawing_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.png"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Luna AI")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val resolver = contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            resolver.openOutputStream(uri)?.use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            } ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            bmp.recycle()
            true
        }.getOrDefault(false)
    }

    suspend fun animateCursorTo(xPx: Int, yPx: Int) {
        suspendCancellableCoroutine { cont ->
            mainHandler.post {
                val dm = resources.displayMetrics
                if (cursorView == null) {
                    val params = overlayLayoutParams(dm.widthPixels, dm.heightPixels, focusable = false, touchable = false)
                    val v = PointerCursorView(this)
                    if (runCatching { windowManager.addView(v, params) }.isSuccess) {
                        cursorView = v
                    }
                }
                val v = cursorView
                if (v == null) {
                    if (cont.isActive) cont.resume(Unit)
                    return@post
                }
                v.animateTo(xPx.toFloat(), yPx.toFloat()) {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
        }
    }

    fun hideTaskOverlays() {
        mainHandler.post {
            statusStripView?.let { runCatching { windowManager.removeView(it) } }
            statusStripView = null
            statusTitleView = null
            statusSubtitleView = null
            statusPauseBtn = null
            cursorView?.let { runCatching { windowManager.removeView(it) } }
            cursorView = null
        }
    }

    private fun removeOrbAndAskBar() {
        dismissAskBar()
        orbView?.let { runCatching { windowManager.removeView(it) } }
        orbView = null
        orbParams = null
    }

    private fun removeAllOverlays() {
        removeOrbAndAskBar()
        hideTaskOverlays()
        dismissFloatingReplyBubble()
        dismissAnnotationHighlight()
        dismissInkCanvas()
    }

    // --- Real Accessibility Action Execution ---

    fun performGlobalNavigation(key: AgentNavigationKey): Boolean {
        return when (key) {
            AgentNavigationKey.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
            AgentNavigationKey.BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
            AgentNavigationKey.HIDE_KEYBOARD -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    softKeyboardController.showMode = SHOW_MODE_HIDDEN
                    mainHandler.postDelayed({ softKeyboardController.showMode = SHOW_MODE_AUTO }, 500L)
                    true
                } else {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
            }
            AgentNavigationKey.RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            AgentNavigationKey.NOTIFICATIONS -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            AgentNavigationKey.QUICK_SETTINGS -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            AgentNavigationKey.PREVIOUS -> {
                val prevPkg = previousAppPackage ?: return false
                val intent = packageManager.getLaunchIntentForPackage(prevPkg)
                    ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return false
                runCatching { startActivity(intent); true }.getOrDefault(false)
            }
            AgentNavigationKey.SEARCH -> {
                val focused = activeAppRoot()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && focused != null) {
                    focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                } else false
            }
        }
    }

    fun performMediaControl(action: MediaControlAction): Boolean {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return when (action) {
            MediaControlAction.PLAY_PAUSE -> dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            MediaControlAction.NEXT -> dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_NEXT)
            MediaControlAction.PREVIOUS -> dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            MediaControlAction.VOLUME_UP -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                true
            }
            MediaControlAction.VOLUME_DOWN -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                true
            }
            MediaControlAction.MUTE -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
                true
            }
        }
    }

    private fun dispatchMediaKey(am: AudioManager, keyCode: Int): Boolean {
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return true
    }

    suspend fun performTap(nodeModel: ScreenControlNode, hold: Boolean = false): Boolean {
        animateCursorTo(nodeModel.centerXPx(), nodeModel.centerYPx())
        val node = findLiveNode(nodeModel)
        if (node != null && !nodeModel.isPassword) {
            val clickableNode = findClickableTarget(node, hold)
            if (clickableNode != null) {
                val actionId = if (hold) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
                if (clickableNode.performAction(actionId)) return true
            }
        }
        return dispatchTapGesture(nodeModel.centerXPx().toFloat(), nodeModel.centerYPx().toFloat(), hold)
    }

    suspend fun performTapAt(xPx: Int, yPx: Int): Boolean {
        animateCursorTo(xPx, yPx)
        return dispatchTapGesture(xPx.toFloat(), yPx.toFloat(), hold = false)
    }

    suspend fun performDoubleTap(nodeModel: ScreenControlNode): Boolean {
        animateCursorTo(nodeModel.centerXPx(), nodeModel.centerYPx())
        return performDoubleTapAt(nodeModel.centerXPx(), nodeModel.centerYPx(), skipCursor = true)
    }

    suspend fun performDoubleTapAt(xPx: Int, yPx: Int, skipCursor: Boolean = false): Boolean {
        if (!skipCursor) animateCursorTo(xPx, yPx)
        val ok1 = dispatchTapGesture(xPx.toFloat(), yPx.toFloat(), hold = false)
        delay(85L)
        val ok2 = dispatchTapGesture(xPx.toFloat(), yPx.toFloat(), hold = false)
        return ok1 || ok2
    }

    suspend fun performTypeText(nodeModel: ScreenControlNode, text: String, submit: Boolean = false): Boolean {
        // First tap & focus the field so lazy containers (Instagram DM/Search/Comments) activate an EditText
        performTap(nodeModel, hold = false)
        delay(200L)

        val liveRoot = activeAppRoot(nodeModel.windowId)
        val targetNode = findLiveNode(nodeModel)
            ?.let { if (it.isEditable) it else findEditableDescendant(it) ?: it }
            ?: liveRoot?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return false

        if (targetNode.isPassword) return false
        targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var typed = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!typed) {
            // Fallback via Clipboard paste when custom EditText implementations reject ACTION_SET_TEXT
            typed = withContext(Dispatchers.Main) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("luna_input", text))
                targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
        }
        if (typed && submit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            delay(100L)
            targetNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return typed
    }

    suspend fun performScroll(nodeModel: ScreenControlNode?, direction: AgentMoveDirection): Boolean {
        if (nodeModel != null) {
            val node = findLiveNode(nodeModel)
            if (node != null) {
                val action = when (direction) {
                    AgentMoveDirection.FORWARD, AgentMoveDirection.DOWN, AgentMoveDirection.RIGHT ->
                        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    AgentMoveDirection.BACKWARD, AgentMoveDirection.UP, AgentMoveDirection.LEFT ->
                        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                if (node.performAction(action)) return true
            }
        }
        return performSwipe(direction, nodeModel)
    }

    suspend fun performSwipe(direction: AgentMoveDirection, nodeModel: ScreenControlNode?): Boolean {
        val dm = resources.displayMetrics
        val box = nodeModel?.rectPx() ?: Rect(
            (dm.widthPixels * 0.12f).toInt(),
            (dm.heightPixels * 0.16f).toInt(),
            (dm.widthPixels * 0.88f).toInt(),
            (dm.heightPixels * 0.84f).toInt()
        )
        val cx = box.centerX().toFloat()
        val cy = box.centerY().toFloat()
        val dx = box.width() * 0.40f
        val dy = box.height() * 0.42f
        val (sx, sy, ex, ey) = when (direction) {
            AgentMoveDirection.UP, AgentMoveDirection.BACKWARD -> arrayOf(cx, cy - dy, cx, cy + dy)
            AgentMoveDirection.DOWN, AgentMoveDirection.FORWARD -> arrayOf(cx, cy + dy, cx, cy - dy)
            AgentMoveDirection.LEFT -> arrayOf(cx - dx, cy, cx + dx, cy)
            AgentMoveDirection.RIGHT -> arrayOf(cx + dx, cy, cx - dx, cy)
        }
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        return dispatchPathGesture(path, durationMs = 240L)
    }

    private suspend fun dispatchTapGesture(x: Float, y: Float, hold: Boolean): Boolean {
        val path = Path().apply { moveTo(x.coerceAtLeast(1f), y.coerceAtLeast(1f)) }
        return dispatchPathGesture(path, durationMs = if (hold) 650L else 60L)
    }

    private fun setOverlaysPassThrough(passThrough: Boolean) {
        mainHandler.post {
            listOfNotNull(orbView, statusStripView, replyBubbleView).forEach { v ->
                val lp = v.layoutParams as? WindowManager.LayoutParams ?: return@forEach
                lp.flags = if (passThrough) {
                    lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                } else {
                    lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                }
                runCatching { windowManager.updateViewLayout(v, lp) }
            }
        }
    }

    private suspend fun dispatchPathGesture(path: Path, durationMs: Long): Boolean {
        setOverlaysPassThrough(true)
        delay(24L)
        return try {
            suspendCancellableCoroutine { cont ->
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
                    .build()
                val accepted = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }
                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    null
                )
                if (!accepted && cont.isActive) cont.resume(false)
            }
        } finally {
            setOverlaysPassThrough(false)
        }
    }

    private fun activeAppRoot(preferredWindowId: Int = -1): AccessibilityNodeInfo? {
        val allWindows = runCatching { windows.orEmpty() }.getOrDefault(emptyList())
        if (preferredWindowId != -1) {
            allWindows.firstOrNull {
                it.id == preferredWindowId && it.root?.packageName?.toString() != packageName
            }?.root?.let { return it }
        }
        val activeNonLuna = allWindows.firstOrNull {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                (it.isActive || it.isFocused) &&
                it.root?.packageName?.toString() != packageName
        } ?: allWindows.firstOrNull {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                it.root?.packageName?.toString() != packageName
        }
        return activeNonLuna?.root ?: rootInActiveWindow?.takeIf { it.packageName?.toString() != packageName }
    }

    private fun findClickableTarget(node: AccessibilityNodeInfo, hold: Boolean): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        repeat(4) {
            val c = cur ?: return null
            if (if (hold) c.isLongClickable else c.isClickable) return c
            cur = c.parent
        }
        return null
    }

    private fun findEditableDescendant(node: AccessibilityNodeInfo, depth: Int = 0): AccessibilityNodeInfo? {
        if (depth > 4) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { child ->
                findEditableDescendant(child, depth + 1)?.let { return it }
            }
        }
        return null
    }

    private fun findLiveNode(target: ScreenControlNode): AccessibilityNodeInfo? {
        val root = activeAppRoot(target.windowId) ?: return null
        var fallback: AccessibilityNodeInfo? = null
        val rect = Rect()

        fun search(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > 34) return null
            if (node.isVisibleToUser) {
                node.getBoundsInScreen(rect)
                val dist = abs(rect.left - target.leftPx) + abs(rect.top - target.topPx) +
                    abs(rect.right - target.rightPx) + abs(rect.bottom - target.bottomPx)
                val lbl = node.contentDescription?.toString()?.trim().orEmpty()
                    .ifBlank { node.text?.toString()?.trim().orEmpty() }
                val vid = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()
                if (dist <= 20 && (target.label.isBlank() || lbl == target.label || vid == target.viewId || target.label.contains(lbl, ignoreCase = true))) {
                    return node
                }
                if (fallback == null && target.label.isNotBlank() && lbl.equals(target.label, ignoreCase = true)) {
                    fallback = node
                } else if (fallback == null && target.viewId.isNotBlank() && vid == target.viewId) {
                    fallback = node
                }
            }
            for (i in 0 until node.childCount) {
                search(node.getChild(i), depth + 1)?.let { return it }
            }
            return null
        }
        return search(root, 0) ?: fallback
    }

    private class AnnotationOverlayView(
        context: Context,
        private val rect: RectF,
        private val circle: Boolean
    ) : View(context) {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF22D3EE")
            style = Paint.Style.STROKE
            strokeWidth = 8f
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#2622D3EE")
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val pad = 10f
            val r = RectF(rect.left - pad, rect.top - pad, rect.right + pad, rect.bottom + pad)
            if (circle) {
                val radius = maxOf(r.width(), r.height()) / 2f + 6f
                canvas.drawCircle(r.centerX(), r.centerY(), radius, fillPaint)
                canvas.drawCircle(r.centerX(), r.centerY(), radius, strokePaint)
            } else {
                canvas.drawRoundRect(r, 20f, 20f, fillPaint)
                canvas.drawRoundRect(r, 20f, 20f, strokePaint)
            }
        }
    }

    private class PointerCursorView(context: Context) : View(context) {
        private val curPos = PointF(-100f, -100f)
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF22D3EE")
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }
        private val pearlPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            setShadowLayer(12f, 0f, 2f, Color.parseColor("#AA000000"))
        }

        fun animateTo(tx: Float, ty: Float, onDone: () -> Unit) {
            val sx = if (curPos.x < 0f) tx else curPos.x
            val sy = if (curPos.y < 0f) ty else curPos.y
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 210L
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    val t = anim.animatedFraction
                    curPos.x = sx + (tx - sx) * t
                    curPos.y = sy + (ty - sy) * t
                    invalidate()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) = onDone()
                    override fun onAnimationCancel(animation: android.animation.Animator) = onDone()
                })
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (curPos.x >= 0f && curPos.y >= 0f) {
                canvas.drawCircle(curPos.x, curPos.y, 20f, pearlPaint)
                canvas.drawCircle(curPos.x, curPos.y, 23f, ringPaint)
            }
        }
    }

    private class InkCanvasView(
        context: Context,
        private val strokes: List<InkStroke>
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            drawOnto(canvas, width.toFloat(), height.toFloat())
        }

        fun renderBitmap(w: Int, h: Int): Bitmap {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.drawColor(Color.parseColor("#FF0B0F1A"))
            drawOnto(c, w.toFloat(), h.toFloat())
            return bmp
        }

        private fun drawOnto(canvas: Canvas, w: Float, h: Float) {
            if (w <= 0f || h <= 0f) return
            strokes.forEach { stroke ->
                paint.color = InkStroke.PALETTE.getOrElse(stroke.colorIndex) { Color.WHITE }
                paint.strokeWidth = stroke.width * 2.5f
                val path = Path()
                stroke.points.forEachIndexed { idx, (px, py) ->
                    val x = (px / 100f) * w
                    val y = (py / 100f) * h
                    if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                canvas.drawPath(path, paint)
            }
        }
    }
}

class LunaQuickTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        tile.label = "Ask Luna"
        tile.state = if (LunaControlService.current != null) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (LunaControlService.current != null) {
            LunaControlService.requestShowAskBar()
        } else {
            val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }
    }
}

class LunaVoiceInteractionService : VoiceInteractionService()

class LunaVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = object : VoiceInteractionSession(this) {
        override fun onShow(args: Bundle?, showFlags: Int) {
            super.onShow(args, showFlags)
            if (LunaControlService.current != null) {
                LunaControlService.requestShowAskBar()
                hide()
            } else {
                startAssistantActivity(Intent(context, MainActivity::class.java))
                hide()
            }
        }
    }
}
