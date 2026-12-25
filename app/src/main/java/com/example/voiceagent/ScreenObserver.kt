package com.example.voiceagent

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.roundToInt

data class ScreenControlNode(
    val refId: Int,
    val label: String,
    val role: String,
    val viewId: String,
    val leftPx: Int,
    val topPx: Int,
    val rightPx: Int,
    val bottomPx: Int,
    val normLeft: Int,
    val normTop: Int,
    val normRight: Int,
    val normBottom: Int,
    val clickable: Boolean,
    val longClickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checkable: Boolean,
    val checked: Boolean?,
    val selected: Boolean,
    val focused: Boolean,
    val enabled: Boolean,
    val isPassword: Boolean,
    val scrollDirections: List<String> = emptyList(),
    val currentValue: String = "",
    val windowId: Int = -1
) {
    fun centerXPx(): Int = (leftPx + rightPx) / 2
    fun centerYPx(): Int = (topPx + bottomPx) / 2
    fun rectPx(): Rect = Rect(leftPx, topPx, rightPx, bottomPx)
}

data class ObservedScreen(
    val windowId: Int,
    val packageName: String,
    val appLabel: String,
    val widthPx: Int,
    val heightPx: Int,
    val keyboardVisible: Boolean,
    val isSecure: Boolean,
    val controls: List<ScreenControlNode>,
    val truncated: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
) {
    fun signatureHint(): String {
        val topLabels = controls.asSequence()
            .map { it.label.ifBlank { it.viewId } }
            .filter { it.isNotBlank() }
            .distinct()
            .take(4)
            .joinToString(" | ")
        return "$appLabel: $topLabels".trim().take(120)
    }

    fun toPromptSummary(maxRows: Int = 120, includeFull: Boolean = false): String {
        val limit = if (includeFull) controls.size.coerceAtMost(160) else maxRows
        val arr = JSONArray()
        controls.take(limit).forEach { node ->
            val actions = buildList {
                if (node.clickable) add("tap")
                if (node.longClickable) add("hold")
                if (node.editable) add("type")
                if (node.scrollable) {
                    if (node.scrollDirections.isEmpty()) add("scroll")
                    else node.scrollDirections.forEach { add("scroll:$it") }
                }
                if (node.checked == true) add("checked")
                else if (node.checked == false) add("unchecked")
                if (node.selected) add("selected")
                if (node.focused) add("focused")
                if (!node.enabled) add("disabled")
                if (node.isPassword) add("password")
            }
            val displayText = buildString {
                append(node.label)
                if (!node.isPassword && node.currentValue.isNotBlank() && node.currentValue != node.label) {
                    if (isNotEmpty()) append(" = ")
                    append("\"${node.currentValue.take(48)}\"")
                }
                val isInteractive = node.clickable || node.longClickable || node.editable || node.role == "tab"
                if (node.viewId.isNotBlank() && (isEmpty() || (isInteractive && !node.label.contains(node.viewId, ignoreCase = true) && node.label.length < 36))) {
                    if (isNotEmpty()) append(" ")
                    append("#${node.viewId.take(28)}")
                }
            }.take(96)

            arr.put(
                JSONArray()
                    .put(node.refId)
                    .put(displayText)
                    .put(node.role)
                    .put(actions.joinToString(","))
                    .put(JSONArray().put(node.normLeft).put(node.normTop).put(node.normRight).put(node.normBottom))
            )
        }
        return JSONObject()
            .put("app", appLabel)
            .put("package", packageName)
            .put("keyboardVisible", keyboardVisible)
            .put("secure", isSecure)
            .put("shownRows", arr.length())
            .put("totalRows", controls.size)
            .put("rows", arr)
            .toString()
    }
}

object ScreenUiDiff {
    fun summarize(previous: ObservedScreen?, current: ObservedScreen): String {
        if (previous == null) return "Initial screen: ${current.appLabel} (${current.controls.size} rows)."
        val sameApp = previous.packageName == current.packageName
        if (!sameApp) {
            return "App switched from ${previous.appLabel} to ${current.appLabel}."
        }
        val prevMap = previous.controls.associateBy { "${it.role}:${it.label}:${it.viewId}" }
        val currMap = current.controls.associateBy { "${it.role}:${it.label}:${it.viewId}" }

        val appeared = currMap.keys.minus(prevMap.keys)
            .mapNotNull { currMap[it]?.label?.takeIf(String::isNotBlank) }
            .distinct()
            .take(8)
        val disappeared = prevMap.keys.minus(currMap.keys)
            .mapNotNull { prevMap[it]?.label?.takeIf(String::isNotBlank) }
            .distinct()
            .take(6)
        val stateChanges = buildList {
            for ((key, now) in currMap) {
                val old = prevMap[key]
                val lbl = now.label.ifBlank { now.viewId }
                if (old != null && lbl.isNotBlank()) {
                    if (old.checked != now.checked) add("$lbl checked=${now.checked}")
                    if (old.selected != now.selected) add("$lbl selected=${now.selected}")
                    if (old.currentValue != now.currentValue && !now.isPassword) {
                        add("$lbl text=\"${now.currentValue.take(40)}\"")
                    }
                }
            }
        }.take(6)

        return buildString {
            append("In ${current.appLabel}: ")
            if (stateChanges.isNotEmpty()) append("changed=${stateChanges.joinToString("; ")}. ")
            if (appeared.isNotEmpty()) append("appeared=${appeared.joinToString(", ")}. ")
            if (disappeared.isNotEmpty()) append("removed=${disappeared.joinToString(", ")}.")
            if (stateChanges.isEmpty() && appeared.isEmpty() && disappeared.isEmpty()) {
                append("layout/controls largely unchanged.")
            }
        }.trim()
    }
}

object AccessibilityScreenReader {

    fun captureScreen(
        service: AccessibilityService,
        excludedPackages: Set<String> = emptySet()
    ): ObservedScreen {
        val dm = service.resources.displayMetrics
        val width = dm.widthPixels.coerceAtLeast(1)
        val height = dm.heightPixels.coerceAtLeast(1)

        val windows = runCatching { service.windows.orEmpty() }.getOrDefault(emptyList())
        val imeVisible = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val activeAppWindow = windows.firstOrNull {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                (it.isActive || it.isFocused) &&
                it.root?.packageName?.toString() != service.packageName
        } ?: windows.firstOrNull {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                it.root?.packageName?.toString() != service.packageName
        }

        val root: AccessibilityNodeInfo? = activeAppWindow?.root ?: service.rootInActiveWindow
        val pkg = root?.packageName?.toString().orEmpty()
        val appLabel = resolveAppLabel(service, pkg)
        val windowId = activeAppWindow?.id ?: root?.windowId ?: -1

        if (root == null || pkg in excludedPackages || pkg == service.packageName) {
            return ObservedScreen(
                windowId = windowId,
                packageName = pkg,
                appLabel = appLabel,
                widthPx = width,
                heightPx = height,
                keyboardVisible = imeVisible,
                isSecure = pkg in excludedPackages,
                controls = emptyList()
            )
        }

        data class RawCandidate(
            val order: Int,
            val interactivePriority: Boolean,
            val node: ScreenControlNode
        )

        val candidates = mutableListOf<RawCandidate>()
        var visitedCount = 0
        var orderSeq = 0
        var truncated = false

        fun normX(px: Int): Int = ((px.toFloat() / width) * 1000f).roundToInt().coerceIn(0, 1000)
        fun normY(px: Int): Int = ((px.toFloat() / height) * 1000f).roundToInt().coerceIn(0, 1000)

        fun collectDescendantLabel(node: AccessibilityNodeInfo, maxDepth: Int = 4): String {
            val parts = linkedSetOf<String>()
            fun gather(cur: AccessibilityNodeInfo?, d: Int) {
                if (cur == null || d > maxDepth || parts.size >= 3) return
                if (!cur.isVisibleToUser || cur.isPassword) return
                val desc = cur.contentDescription?.toString()?.trim().orEmpty()
                val txt = cur.text?.toString()?.trim().orEmpty()
                val hint = cur.hintText?.toString()?.trim().orEmpty()
                val piece = desc.ifBlank { txt }.ifBlank { hint }
                if (piece.isNotBlank() && piece.length <= 64) {
                    parts += piece
                }
                for (i in 0 until cur.childCount) {
                    gather(cur.getChild(i), d + 1)
                    if (parts.size >= 3) break
                }
            }
            for (i in 0 until node.childCount) {
                gather(node.getChild(i), 1)
                if (parts.size >= 3) break
            }
            return parts.joinToString(" • ").take(96)
        }

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 34) return
            if (visitedCount >= 750) {
                truncated = true
                return
            }
            visitedCount++
            if (!node.isVisibleToUser) return

            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val validBounds = bounds.width() > 2 && bounds.height() > 2 &&
                bounds.right > 0 && bounds.bottom > 0 && bounds.left < width && bounds.top < height

            val isPass = node.isPassword
            val rawText = if (isPass) "" else node.text?.toString()?.trim().orEmpty()
            val desc = if (isPass) "" else node.contentDescription?.toString()?.trim().orEmpty()
            val hint = if (isPass) "" else (node.hintText?.toString()?.trim().orEmpty())

            val viewId = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()
            val role = simplifyRole(node.className?.toString().orEmpty(), node.isClickable, node.isEditable, node.isScrollable)

            val actionList = node.actionList.orEmpty()
            val scrollDirs = buildList {
                if (node.isScrollable || actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }) add("forward")
                if (actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD }) add("backward")
            }

            val interactive = node.isClickable || node.isLongClickable || node.isEditable ||
                node.isScrollable || node.isCheckable || role == "tab"

            var primaryLabel = desc.ifBlank { rawText }.ifBlank { hint }.take(96)
            if (primaryLabel.isBlank() && interactive && !isPass) {
                primaryLabel = collectDescendantLabel(node)
            }

            val meaningful = interactive || primaryLabel.isNotBlank()

            if (validBounds && meaningful) {
                val checkedState: Boolean? = if (node.isCheckable) node.isChecked else null
                val currentVal = if (!isPass && node.isEditable) rawText else ""
                val control = ScreenControlNode(
                    refId = 0,
                    label = primaryLabel,
                    role = role,
                    viewId = viewId,
                    leftPx = bounds.left.coerceIn(0, width),
                    topPx = bounds.top.coerceIn(0, height),
                    rightPx = bounds.right.coerceIn(0, width),
                    bottomPx = bounds.bottom.coerceIn(0, height),
                    normLeft = normX(bounds.left),
                    normTop = normY(bounds.top),
                    normRight = normX(bounds.right),
                    normBottom = normY(bounds.bottom),
                    clickable = node.isClickable,
                    longClickable = node.isLongClickable,
                    editable = node.isEditable,
                    scrollable = node.isScrollable || scrollDirs.isNotEmpty(),
                    checkable = node.isCheckable,
                    checked = checkedState,
                    selected = node.isSelected,
                    focused = node.isFocused,
                    enabled = node.isEnabled,
                    isPassword = isPass,
                    scrollDirections = scrollDirs,
                    currentValue = currentVal,
                    windowId = windowId
                )
                candidates += RawCandidate(
                    order = orderSeq++,
                    interactivePriority = interactive,
                    node = control
                )
            }

            for (i in 0 until node.childCount) {
                walk(node.getChild(i), depth + 1)
                if (visitedCount >= 750) break
            }
        }

        walk(root, 0)

        // Prioritize ALL interactive controls (tabs, buttons, fields, icons, scrollables)
        // so navigation bars (e.g. Reels, Messages, Search) are never starved out by long feed lists.
        val interactiveList = candidates.filter { it.interactivePriority }.take(130)
        val remainingSlots = (160 - interactiveList.size).coerceAtLeast(0)
        val contextList = candidates.filterNot { it.interactivePriority }.take(remainingSlots)
        if (candidates.size > interactiveList.size + contextList.size) {
            truncated = true
        }
        val selected = (interactiveList + contextList)
            .sortedBy { it.order }
            .mapIndexed { idx, item -> item.node.copy(refId = idx + 1) }

        return ObservedScreen(
            windowId = windowId,
            packageName = pkg,
            appLabel = appLabel,
            widthPx = width,
            heightPx = height,
            keyboardVisible = imeVisible,
            isSecure = false,
            controls = selected,
            truncated = truncated
        )
    }

    private fun simplifyRole(className: String, clickable: Boolean, editable: Boolean, scrollable: Boolean): String {
        val short = className.substringAfterLast('.')
        return when {
            editable || short.contains("EditText", ignoreCase = true) -> "field"
            short.contains("CheckBox", ignoreCase = true) -> "checkbox"
            short.contains("Switch", ignoreCase = true) -> "switch"
            short.contains("RadioButton", ignoreCase = true) -> "radio"
            short.contains("Tab", ignoreCase = true) -> "tab"
            scrollable || short.contains("RecyclerView", ignoreCase = true) || short.contains("ScrollView", ignoreCase = true) -> "pane"
            clickable || short.contains("Button", ignoreCase = true) -> "button"
            short.contains("Image", ignoreCase = true) -> "image"
            short.contains("Text", ignoreCase = true) -> "text"
            else -> short.lowercase().ifBlank { "view" }
        }
    }

    private fun resolveAppLabel(service: AccessibilityService, pkg: String): String {
        if (pkg.isBlank()) return "Screen"
        return runCatching {
            val pm = service.packageManager
            val info = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(info).toString()
        }.getOrDefault(pkg.substringAfterLast('.'))
    }

    suspend fun captureScreenshotBase64(service: AccessibilityService): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return withTimeoutOrNull(3000L) {
            suspendCancellableCoroutine { cont ->
                runCatching {
                    service.takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        service.mainExecutor,
                        object : AccessibilityService.TakeScreenshotCallback {
                            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                                val encoded = runCatching {
                                    val hwBmp = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                                    val swBmp = hwBmp?.copy(Bitmap.Config.ARGB_8888, false)
                                    hwBmp?.recycle()
                                    result.hardwareBuffer.close()
                                    if (swBmp == null) null else encodeScaledJpeg(swBmp).also { swBmp.recycle() }
                                }.getOrNull()
                                if (cont.isActive) cont.resume(encoded)
                            }

                            override fun onFailure(errorCode: Int) {
                                if (cont.isActive) cont.resume(null)
                            }
                        }
                    )
                }.onFailure {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    private fun encodeScaledJpeg(bmp: Bitmap): String {
        val maxEdge = max(bmp.width, bmp.height).coerceAtLeast(1)
        val scale = if (maxEdge > 768) 768f / maxEdge else 1f
        val target = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                bmp,
                (bmp.width * scale).roundToInt().coerceAtLeast(1),
                (bmp.height * scale).roundToInt().coerceAtLeast(1),
                true
            )
        } else {
            bmp
        }
        val out = ByteArrayOutputStream()
        target.compress(Bitmap.CompressFormat.JPEG, 72, out)
        if (target !== bmp) target.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}
