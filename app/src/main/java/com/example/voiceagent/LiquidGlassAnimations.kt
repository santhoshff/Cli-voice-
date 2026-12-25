package com.example.voiceagent

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/*
 * Native Android Jetpack Compose + AGSL port of all animations, optical physics, and springs
 * from bilalgursen/liquid-glass (MIT License — https://github.com/bilalgursen/liquid-glass):
 *  - Analytical damped spring solver (`stepSpring`) & out-of-phase liquid wobble (`HOVER_X` / `HOVER_Y`)
 *  - Pointer-reactive rubber-band gel pull & transverse sqrt thinning (`PULL`)
 *  - Internal luminance press `GLOW` & surface `LIGHT`
 *  - `TAB_BAR` lifted magnifying & velocity-flexing capsule lens (`TabBarMotionEngine`)
 *  - `GOOEY` droplet split/merge & smooth-minimum (`smin`) metaball cohesion (`COHESION`)
 *  - `GATHER` & `SWEEP` screen distortion wave (`RenderEffect` AGSL on API 33+ + chromatic Canvas on API 26+)
 *  - `MENU` / `MORPH` growing glass containers with staggered item reveal & letter blur-from-dark reveal
 *  - `GlassSlideToConfirm` & `GlassToaster`
 */

object LiquidGlassPhysics {

    data class SpringSpec(val omega: Float, val zeta: Float)
    data class PeriodSpec(val response: Float, val damping: Float) {
        fun toSpring(): SpringSpec = SpringSpec(
            omega = (2f * PI.toFloat()) / response.coerceAtLeast(0.01f),
            zeta = damping
        )
    }

    data class SpringState(var x: Float = 0f, var v: Float = 0f)

    /**
     * Exact analytical damped harmonic spring solver from `engine.ts` (`stepSpring`).
     * Returns true while still moving.
     */
    fun stepSpring(s: SpringState, target: Float, spec: SpringSpec, dt: Float): Boolean {
        val safeDt = dt.coerceIn(0f, 0.05f)
        val omega = spec.omega
        val zeta = spec.zeta
        val d = s.x - target
        if (zeta > 0.9995f) {
            val b = s.v + omega * d
            val e = exp(-omega * safeDt)
            s.x = target + (d + b * safeDt) * e
            s.v = (s.v - omega * b * safeDt) * e
        } else {
            val wd = omega * sqrt((1f - zeta * zeta).coerceAtLeast(1e-6f))
            val b = (s.v + zeta * omega * d) / wd
            val e = exp(-zeta * omega * safeDt)
            val cosV = cos(wd * safeDt)
            val sinV = sin(wd * safeDt)
            val x = (d * cosV + b * sinV) * e
            s.x = target + x
            s.v = e * wd * (b * cosV - d * sinV) - zeta * omega * x
        }
        val scale = max(1f, abs(target))
        val settled = abs(s.x - target) < 5e-4f * scale && abs(s.v) < 0.005f * scale
        if (settled) {
            s.x = target
            s.v = 0f
        }
        return !settled
    }

    /** Exact kit springs (`SPRINGS` in `engine.ts`). */
    val PRESS = SpringSpec(16f, 0.6f)
    val HOVER_X = SpringSpec(17f, 0.42f)
    val HOVER_Y = SpringSpec(12f, 0.34f)
    val DROPLET_OUT = SpringSpec(5f, 0.72f)
    val DROPLET_IN = SpringSpec(13f, 0.7f)
    val BUD_BODY = SpringSpec(9f, 0.6f)
    val BUD_OUT = SpringSpec(10.8f, 0.75f)
    val BUD_IN = SpringSpec(31.46f, 1f)
    val SLIDE = SpringSpec(14f, 0.75f)
    val DRAG = SpringSpec(40f, 0.999f)

    /** Exact `GLOW` & `LIGHT` constants (`engine.ts`). */
    object Glow {
        const val AMOUNT = 3.55f
        const val REACH = 1.65f
        const val SPREAD = 3f
        const val HOLD_SEC = 0.2f
        const val RISE_SPEED = 60f
        const val FADE_SPEED = 5.5f
        const val SPREAD_SPEED = 5f
        const val STRENGTH_DARK = 0.16f
        const val RISE_SEC = 0.24f
        const val FADE_SEC = 0.42f
    }

    /** Exact `PULL` constants (`engine.ts`). */
    object Pull {
        const val SMALL_UNTIL = 72f
        const val SMALL_REACH = 4f
        const val SMALL_REACH_PER_PX = 0.15f
        const val REACH = 3f
        const val REACH_PER_PX = 0.04f
        const val REACH_MAX = 10f
        const val RESISTANCE = 0.55f
        const val STRETCH = 0.5f
        const val SMALL_STRETCH_MAX = 0.2f
        const val STRETCH_MAX = 0.12f
        val RELEASE_SPEC = PeriodSpec(response = 0.5f, damping = 1f - 0.42f).toSpring()
    }

    /** Exact `GOOEY` & `MENU` & `MORPH` constants (`engine.ts`). */
    object MenuMotion {
        const val OPEN_DURATION_MS = 380
        const val CLOSE_DURATION_MS = 240
        const val ITEMS_AT = 0.85f
        const val ITEMS_GAP_MS = 45
        const val ITEMS_FADE_MS = 220
        const val CONTENT_ZOOM = 0.14f
        const val CONTENT_BLUR_DP = 6f
        const val LETTER_DURATION_MS = 280
        const val LETTER_GAP_MS = 14
        const val LETTER_BLUR_DP = 8f
        val EaseSmooth = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)
    }

    /** Exact `TAB_BAR` constants (`glass-tab-bar-motion.ts`). */
    object TabBar {
        val SETTLE = PeriodSpec(0.4f, 0.85f)
        val FOLLOW = PeriodSpec(0.2f, 0.85f)
        val SIZE = PeriodSpec(0.25f, 1f)
        val RISE = PeriodSpec(0.25f, 1f)
        val FADE = PeriodSpec(0.4f, 1f)
        const val LIFT_PX = 16f
        const val MAGNIFY = 0.16f
        const val HANG_SEC = 0.22f
        const val NEAR_PX = 8f
        const val PULL_PX = 32f
    }

    /** Exact `GATHER` & `SWEEP` constants (`glass-gather.ts`, `glass-sweep.ts`). */
    object GatherSweep {
        const val GATHER_IN_MS = 360f
        const val GATHER_RELEASE_MS = 220f
        const val GATHER_RUN_MS = 1100f
        const val SWEEP_RUN_MS = 1450f
        const val PULL = 0.16f
        const val FALLOFF = 0.45f
        const val CREST = 22f
        const val TROUGH = 8f
        const val TIGHT = 28f
        const val SPLIT = 2.2f

        /** Cosine palette from `glass-sweep.ts`. */
        fun paletteColor(t: Float): Color {
            val a0 = 0.3868f; val a1 = 0.4775f; val a2 = 0.9051f
            val b0 = 0.3987f; val b1 = 0.2431f; val b2 = 0.0931f
            val c0 = 0.5f; val c1 = 0.5f; val c2 = 0.5f
            val d0 = 0.4333f; val d1 = 0.0268f; val d2 = 0.7671f
            val r = (a0 + b0 * cos(2f * PI.toFloat() * (c0 * t + d0))).coerceIn(0f, 1f)
            val g = (a1 + b1 * cos(2f * PI.toFloat() * (c1 * t + d1))).coerceIn(0f, 1f)
            val b = (a2 + b2 * cos(2f * PI.toFloat() * (c2 * t + d2))).coerceIn(0f, 1f)
            return Color(r, g, b, 1f)
        }
    }

    /** Exact rubber-band offset from `engine.ts` (`rubberBand`). */
    fun rubberBand(offset: Float, limit: Float, resistance: Float = Pull.RESISTANCE): Float {
        if (limit <= 0f) return 0f
        return sign(offset) * limit * (1f - 1f / ((abs(offset) * resistance) / limit + 1f))
    }

    /** Smooth minimum SDF fusion (`smin`) from `engine.ts` / Liquid Glass Studio. */
    fun smin(a: Float, b: Float, k: Float): Float {
        if (k <= 0.001f) return min(a, b)
        val h = (k - abs(a - b)).coerceAtLeast(0f) / k
        return min(a, b) - h * h * k * 0.25f
    }

    /** Computes translation + gel stretch/thinning from a pointer drag delta. */
    data class PullTransform(val tx: Float, val ty: Float, val sx: Float, val sy: Float)

    fun computePullTransform(dx: Float, dy: Float, widthPx: Float, heightPx: Float): PullTransform {
        val longest = max(widthPx, heightPx).coerceAtLeast(1f)
        val isSmall = longest <= Pull.SMALL_UNTIL
        val reach = if (isSmall) {
            Pull.SMALL_REACH + Pull.SMALL_REACH_PER_PX * longest
        } else {
            min(Pull.REACH_MAX, Pull.REACH + Pull.REACH_PER_PX * longest)
        }
        val tx = rubberBand(dx, reach)
        val ty = rubberBand(dy, reach)
        val maxStretch = if (isSmall) Pull.SMALL_STRETCH_MAX else Pull.STRETCH_MAX
        val rawStretchX = (Pull.STRETCH * abs(tx) / widthPx.coerceAtLeast(1f)).coerceIn(0f, maxStretch)
        val rawStretchY = (Pull.STRETCH * abs(ty) / heightPx.coerceAtLeast(1f)).coerceIn(0f, maxStretch)
        val sx = (1f + rawStretchX) / sqrt(1f + rawStretchY)
        val sy = (1f + rawStretchY) / sqrt(1f + rawStretchX)
        return PullTransform(tx, ty, sx, sy)
    }

    /** Soft clamping past edge (`soft` in `glass-tab-bar-motion.ts`). */
    fun soft(x: Float, low: Float, high: Float): Float {
        val edge = x.coerceIn(low, high)
        val tail = (high - low) / 3f
        return if (tail > 0f) edge + tail * tanh((0.55f * (x - edge)) / tail) else edge
    }
}

/**
 * Pure Kotlin TabBar spring physics (`createTabBarMotion` from `glass-tab-bar-motion.ts`).
 */
class TabBarMotionEngine(
    private var widthPx: Float,
    private var heightPx: Float,
    private var slotCenters: FloatArray,
    private var slotWidths: FloatArray,
    initialIndex: Int = 0
) {
    data class Frame(
        val barX: Float,
        val barY: Float,
        val barSx: Float,
        val barSy: Float,
        val lensCenterX: Float,
        val lensWidth: Float,
        val lensFlexSx: Float,
        val lensFlexSy: Float,
        val lensDriftX: Float,
        val lift: Float,
        val upClear: Float,
        val overIndex: Int,
        val moving: Boolean
    )

    private var index = initialIndex.coerceIn(0, (slotCenters.size - 1).coerceAtLeast(0))
    private val xSpring = LiquidGlassPhysics.SpringState(centre(index), 0f)
    private val wSpring = LiquidGlassPhysics.SpringState(slotWidth(index), 0f)
    private var goalX = xSpring.x
    private var goalW = wSpring.x
    private var travelSpec = LiquidGlassPhysics.TabBar.SETTLE

    private val liftSpring = LiquidGlassPhysics.SpringState(0f, 0f)
    private val clearSpring = LiquidGlassPhysics.SpringState(0f, 0f)
    private var raised = false
    private var raisedFor = 0f
    private var lowering = false
    private var arriving = false

    // Velocity-based flex (`createFlex` in `glass-tab-bar-motion.ts`)
    private val flexW = LiquidGlassPhysics.SpringState(1f, 0f)
    private val flexH = LiquidGlassPhysics.SpringState(1f, 0f)
    private val flexDrift = LiquidGlassPhysics.SpringState(0f, 0f)
    private var flexAt: Float? = null
    private var flexSpeed = 0f
    private var flexChange = 0f
    private var flexSampled = false
    private var flexSince = 0f
    private var flexTargetW = 1f
    private var flexTargetH = 1f
    private var flexTargetDrift = 0f
    private var flexSpec = LiquidGlassPhysics.PeriodSpec(0.444f, 0.56f)

    // Bar swell & pull springs
    private val growSpring = LiquidGlassPhysics.SpringState(1f, 0f)
    private val pullXSpring = LiquidGlassPhysics.SpringState(0f, 0f)
    private val pullYSpring = LiquidGlassPhysics.SpringState(0f, 0f)
    private val strainSpring = LiquidGlassPhysics.SpringState(0f, 0f)
    private var barTargetGrow = 1f
    private var barTargetX = 0f
    private var barTargetY = 0f
    private var barTargetStrain = 0f

    private var held = false
    private var holdIndex = index
    private var holdFromX = 0f
    private var holdFromY = 0f
    private var overIndex = index
    private var dragged = false

    val selectedIndex: Int get() = index
    val isHeld: Boolean get() = held

    private fun centre(i: Int): Float = slotCenters.getOrElse(i) { widthPx / 2f }
    private fun slotWidth(i: Int): Float = slotWidths.getOrElse(i) { heightPx }

    private fun weigh(): Triple<Float, LiquidGlassPhysics.PeriodSpec, LiquidGlassPhysics.PeriodSpec> {
        val long = max(widthPx, heightPx)
        val small = long < 120f
        val t = if (small) 0f else ((min(widthPx, heightPx) - 44f) / 116f).coerceIn(0f, 1f)
        val s = if (small) 0f else ((long - 44f) / 116f).coerceIn(0f, 1f)
        val scale = if (long > 0f) 1f + (16f - 12f * t) / long else 1f
        val holdSpec = LiquidGlassPhysics.PeriodSpec(0.262f + 0.052f * s, 0.625f)
        val relSpec = LiquidGlassPhysics.PeriodSpec(0.4f - 0.04f * s, 0.375f + 0.225f * s)
        return Triple(scale, holdSpec, relSpec)
    }

    private fun tabAt(px: Float): Int {
        fun inside(i: Int): Boolean {
            if (i !in slotCenters.indices) return false
            val half = slotWidth(i) / 2f
            return px >= slotCenters[i] - half && px < slotCenters[i] + half
        }
        if (inside(index)) return index
        return slotCenters.indices.firstOrNull { inside(it) } ?: -1
    }

    private fun nearest(px: Float): Int {
        if (slotCenters.isEmpty()) return 0
        var best = 0
        var bestDist = abs(slotCenters[0] - px)
        for (i in 1 until slotCenters.size) {
            val d = abs(slotCenters[i] - px)
            if (d < bestDist) {
                bestDist = d
                best = i
            }
        }
        return best
    }

    private fun pullTo(px: Float, py: Float) {
        if (!held) return
        val threshold = if (max(widthPx, heightPx) < 120f) 2000f else 12000f
        fun along(now: Float, start: Float, length: Float): Float {
            val way = now - start
            val inside = now.coerceIn(0f, length) - start.coerceIn(0f, length)
            return sign(way) * min(
                LiquidGlassPhysics.TabBar.PULL_PX / max(1f, length),
                (abs(way) - 0.75f * abs(inside)) / threshold
            )
        }
        val dx = along(px, holdFromX, widthPx)
        val dy = along(py, holdFromY, heightPx)
        val (wScale, _, _) = weigh()
        barTargetGrow = wScale
        barTargetX = dx * widthPx
        barTargetY = dy * heightPx
        barTargetStrain = abs(dx) - abs(dy)
    }

    fun updateLayout(w: Float, h: Float, centers: FloatArray, widths: FloatArray) {
        widthPx = w
        heightPx = h
        slotCenters = centers
        slotWidths = widths
        if (!held) {
            goalX = centre(index)
            goalW = slotWidth(index)
            travelSpec = LiquidGlassPhysics.TabBar.SETTLE
        }
    }

    fun select(newIndex: Int) {
        if (held || newIndex == index || newIndex !in slotCenters.indices) return
        index = newIndex
        goalX = centre(newIndex)
        goalW = slotWidth(newIndex)
        travelSpec = LiquidGlassPhysics.TabBar.SETTLE
    }

    fun press(px: Float, py: Float): Boolean {
        val hit = tabAt(px).let { if (it >= 0) it else nearest(px) }
        if (hit !in slotCenters.indices) return false
        arriving = false
        lowering = false
        held = true
        holdIndex = hit
        overIndex = hit
        holdFromX = px
        holdFromY = py
        dragged = false
        pullTo(px, py)
        goalX = centre(hit)
        goalW = slotWidth(hit)
        travelSpec = LiquidGlassPhysics.TabBar.SETTLE
        raised = true
        raisedFor = 0f
        return true
    }

    fun move(px: Float, py: Float) {
        if (!held) return
        val way = px - holdFromX
        val hit = tabAt(px)
        overIndex = if (hit >= 0) hit else nearest(px)
        pullTo(px, py)
        if (abs(way) < 0.5f && !dragged) return
        dragged = true
        val half = slotWidth(overIndex) / 2f
        goalX = (centre(holdIndex) + way).coerceIn(half, max(half, widthPx - half))
        goalW = slotWidth(overIndex)
        travelSpec = LiquidGlassPhysics.TabBar.FOLLOW
    }

    fun release(choose: Boolean = true): Int {
        if (!held) return index
        val target = overIndex
        held = false
        barTargetGrow = 1f
        barTargetX = 0f
        barTargetY = 0f
        barTargetStrain = 0f
        if (choose && target in slotCenters.indices) index = target
        goalX = centre(index)
        goalW = slotWidth(index)
        travelSpec = LiquidGlassPhysics.TabBar.SETTLE
        arriving = abs(xSpring.x - goalX) >= LiquidGlassPhysics.TabBar.NEAR_PX
        lowering = !arriving
        return index
    }

    private fun stepUnit(
        s: LiquidGlassPhysics.SpringState,
        target: Float,
        period: LiquidGlassPhysics.PeriodSpec,
        dt: Float,
        unit: Float = 1f
    ): Boolean {
        val moving = LiquidGlassPhysics.stepSpring(s, target, period.toSpring(), dt)
        if (!moving || abs(s.x - target) * unit >= 0.01f || abs(s.v) * unit >= 0.2f) return moving
        s.x = target
        s.v = 0f
        return false
    }

    fun step(dt: Float): Frame {
        val safeDt = dt.coerceIn(0.001f, 0.05f)
        val a = stepUnit(xSpring, goalX, travelSpec, safeDt)
        val b = stepUnit(wSpring, goalW, LiquidGlassPhysics.TabBar.SIZE, safeDt)
        if (arriving && abs(xSpring.x - goalX) < LiquidGlassPhysics.TabBar.NEAR_PX) {
            arriving = false
            lowering = true
        }
        raisedFor += safeDt
        if (lowering && raisedFor >= LiquidGlassPhysics.TabBar.HANG_SEC) {
            raised = false
            lowering = false
        }
        val c = stepUnit(liftSpring, if (raised) 1f else 0f, LiquidGlassPhysics.TabBar.RISE, safeDt, LiquidGlassPhysics.TabBar.LIFT_PX)
        val d = stepUnit(clearSpring, if (raised) 1f else 0f, if (raised) LiquidGlassPhysics.TabBar.RISE else LiquidGlassPhysics.TabBar.FADE, safeDt, 2f)

        val (_, holdSpec, relSpec) = weigh()
        val barPeriod = if (held) holdSpec else relSpec
        val e = stepUnit(growSpring, barTargetGrow, barPeriod, safeDt, widthPx)
        val f = stepUnit(pullXSpring, barTargetX, barPeriod, safeDt)
        val g = stepUnit(pullYSpring, barTargetY, barPeriod, safeDt)
        val h = stepUnit(strainSpring, barTargetStrain, barPeriod, safeDt, widthPx)

        // Velocity-coupled flex (`createFlex`)
        flexSince += safeDt
        val drawn = xSpring.x + flexDrift.x * flexW.x
        val prevAt = flexAt
        if (prevAt == null || flexSince > 0.051f) {
            flexSampled = false
            flexAt = drawn
            flexSpeed = 0f
            flexChange = 0f
            flexSince = 0f
        } else if (flexSince >= 0.4f / 120f) {
            val next = prevAt + 0.3f * (drawn - prevAt)
            val weight = if (flexSampled) 0.3f else 1f
            val nowSpeed = flexSpeed + weight * ((next - prevAt) / flexSince - flexSpeed)
            flexChange += weight * ((abs(nowSpeed) - abs(flexSpeed)) / flexSince - flexChange)
            flexSpeed = nowSpeed
            flexAt = next
            flexSampled = true
            flexSince = 0f
        }
        val fwMoving = stepUnit(flexW, flexTargetW, flexSpec, safeDt, wSpring.x)
        val fhMoving = stepUnit(flexH, flexTargetH, flexSpec, safeDt, heightPx)
        val fdMoving = stepUnit(flexDrift, flexTargetDrift, flexSpec, safeDt)
        val pillH = max(1f, heightPx - 6f)
        val pillW = max(1f, wSpring.x)
        val tNorm = ((min(pillW, pillH) - 37f) / 33f).coerceIn(0f, 1f)
        val room = 10f + 90f * tNorm
        val low = 0.9f - 0.15f * tNorm
        val high = 1.1f + 0.05f * tNorm
        val push = if (abs(flexChange) < 0.001f) 0f else flexChange / (2000f + 500f * tNorm)
        val widest = min(high, 1f + room / pillW)
        val thinnest = max(low, 1f - room / pillH)
        val sx = LiquidGlassPhysics.soft(1f + push * (widest - 1f), max(low, 1f - room / pillW), widest)
        val sy = LiquidGlassPhysics.soft(1f + push * (thinnest - 1f), thinnest, min(high, 1f + room / pillH))
        flexTargetW = sx
        flexTargetH = sy
        flexTargetDrift = (((1f - sx) * pillW) / 2f) * if (flexSpeed < -0.001f) -1f else 1f
        flexSpec = LiquidGlassPhysics.PeriodSpec(0.444f + 0.056f * tNorm, 0.56f + 0.34f * tNorm)

        val strainClamp = strainSpring.x.coerceIn(-0.08f, 0.08f)
        val barSx = (growSpring.x + strainClamp).coerceAtLeast(0.85f)
        val barSy = (growSpring.x - strainClamp).coerceAtLeast(0.85f)

        val moving = a || b || c || d || e || f || g || h || fwMoving || fhMoving || fdMoving ||
            abs(sx - flexW.x) > 1e-4f || abs(sy - flexH.x) > 1e-4f

        return Frame(
            barX = pullXSpring.x,
            barY = pullYSpring.x,
            barSx = barSx,
            barSy = barSy,
            lensCenterX = xSpring.x,
            lensWidth = wSpring.x,
            lensFlexSx = flexW.x,
            lensFlexSy = flexH.x,
            lensDriftX = flexDrift.x,
            lift = liftSpring.x.coerceIn(0f, 1.15f),
            upClear = clearSpring.x.coerceIn(0f, 1f),
            overIndex = overIndex,
            moving = moving
        )
    }
}

/* ============================================================================
 * Screen-Wide Gather + Sweep Distortion Wave (`glass-gather.ts` & `glass-sweep.ts`)
 * ============================================================================ */

@Stable
class LiquidGlassEffectsController {
    internal data class WaveEvent(
        val id: Long,
        val origin: Offset,
        val startedAtMs: Long,
        val isSweep: Boolean,
        val accentColor: Color
    )

    internal data class ToastMessage(
        val id: Long,
        val title: String,
        val body: String,
        val accent: Color
    )

    internal val activeWaves = mutableStateListOf<WaveEvent>()
    internal val activeToasts = mutableStateListOf<ToastMessage>()
    private var nextId = 1L

    fun triggerGather(origin: Offset = Offset.Unspecified, accent: Color = Color(0xFF38BDF8)) {
        val now = System.currentTimeMillis()
        activeWaves += WaveEvent(nextId++, origin, now, isSweep = false, accentColor = accent)
        if (activeWaves.size > 3) activeWaves.removeAt(0)
    }

    fun triggerSweep(origin: Offset = Offset.Unspecified, accent: Color = Color(0xFF60A5FA)) {
        val now = System.currentTimeMillis()
        activeWaves += WaveEvent(nextId++, origin, now, isSweep = true, accentColor = accent)
        if (activeWaves.size > 3) activeWaves.removeAt(0)
    }

    fun showToast(title: String, body: String = "", accent: Color = Color(0xFF22D3EE)) {
        val id = nextId++
        activeToasts += ToastMessage(id, title, body, accent)
        if (activeToasts.size > 3) activeToasts.removeAt(0)
        triggerGather(Offset.Unspecified, accent)
    }

    fun dismissToast(id: Long) {
        activeToasts.removeAll { it.id == id }
    }
}

val LocalLiquidGlassEffects = compositionLocalOf<LiquidGlassEffectsController?> { null }

private const val GATHER_SWEEP_AGSL = """
uniform shader composable;
uniform float2 uRes;
uniform float2 uOrigin;
uniform float uGather;
uniform float uFront;
uniform float uWidth;
uniform float uRing;
uniform float uSweepProg;
uniform float uSweepAlpha;
uniform float3 uAccent;

float sat(float x) { return clamp(x, 0.0, 1.0); }

half4 main(float2 fragCoord) {
    float2 px = fragCoord;
    float span = max(min(uRes.x, uRes.y), 120.0);
    float2 d = px - uOrigin;
    float dist = length(d);
    float2 dir = dist > 0.001 ? d / dist : float2(0.0, 0.0);
    float reach = span * 1.35;
    float within = 1.0 - smoothstep(0.6 * reach, reach, dist);

    // Gather inward lean
    float near = exp(-dist / (0.45 * span));
    float2 move = d * uGather * 0.14 * near;

    // Gather ripple crest & trough
    float u = (dist - uFront) / max(uWidth, 4.0);
    float crest = exp(-u * u);
    float trough = exp(-pow(abs((u + 2.6) / 1.4), 2.0));
    move -= dir * (crest * 22.0 - trough * 8.0) * uRing * within;

    // Sweep diagonal distortion wave
    float diag = (px.x * 0.35 + px.y * 0.94) / max(uRes.y * 1.15, 1.0);
    float bandDist = (diag - (uSweepProg * 1.35 - 0.18)) * 7.5;
    float band = exp(-bandDist * bandDist) * uSweepAlpha;
    move -= float2(0.35, 0.94) * (band * 16.0);

    float2 sp = clamp(px + move * within, float2(0.0), uRes - float2(1.0));
    half4 col = composable.eval(sp);

    // Chromatic split along crest & sweep front
    float split = (crest * uRing * 3.0 * within) + (band * 4.5);
    if (split > 0.35) {
        float2 splitDir = band > 0.05 ? float2(0.35, 0.94) : dir;
        col.r = composable.eval(clamp(sp + splitDir * split, float2(0.0), uRes - float2(1.0))).r;
        col.b = composable.eval(clamp(sp - splitDir * split, float2(0.0), uRes - float2(1.0))).b;
    }

    // Specular sweep band tint + crisp highlight edge
    float edgeGlow = band * 0.34 + crest * uRing * 0.12 * within;
    col.rgb += half3(uAccent) * half(edgeGlow);
    col.rgb += half3(1.0) * half(band * 0.14 * exp(-bandDist * bandDist * 3.5));
    return col;
}
"""

@Composable
fun LiquidGlassGatherSweepContainer(
    modifier: Modifier = Modifier,
    controller: LiquidGlassEffectsController = remember { LiquidGlassEffectsController() },
    content: @Composable BoxScope.() -> Unit
) {
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    var tickMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(controller.activeWaves.size) {
        while (controller.activeWaves.isNotEmpty()) {
            withFrameNanos {
                val now = System.currentTimeMillis()
                tickMs = now
                controller.activeWaves.removeAll { ev ->
                    val maxDur = if (ev.isSweep) LiquidGlassPhysics.GatherSweep.SWEEP_RUN_MS else LiquidGlassPhysics.GatherSweep.GATHER_RUN_MS
                    (now - ev.startedAtMs).toFloat() >= maxDur + 80f
                }
            }
        }
    }

    val latestWave = controller.activeWaves.lastOrNull()
    val w = boxSize.width.toFloat().coerceAtLeast(1f)
    val h = boxSize.height.toFloat().coerceAtLeast(1f)
    val defaultOrigin = Offset(w * 0.5f, h * 0.38f)

    // Evaluate latest wave parameters for AGSL RenderEffect & Canvas fallback
    var gatherPull = 0f
    var waveFront = 0f
    var waveWidth = 44f
    var waveRing = 0f
    var sweepProg = 0f
    var sweepAlpha = 0f
    var accentColor = Color(0xFF38BDF8)
    var waveOrigin = defaultOrigin

    if (latestWave != null) {
        val elapsed = (tickMs - latestWave.startedAtMs).toFloat().coerceAtLeast(0f)
        accentColor = latestWave.accentColor
        waveOrigin = if (latestWave.origin != Offset.Unspecified) latestWave.origin else defaultOrigin
        val reach = min(w, h) * 1.15f
        if (latestWave.isSweep) {
            val k = (elapsed / LiquidGlassPhysics.GatherSweep.SWEEP_RUN_MS).coerceIn(0f, 1f)
            val eased = 1f - (1f - k) * (1f - k) * (1f - k)
            sweepProg = eased
            sweepAlpha = sin(k * PI.toFloat()).coerceIn(0f, 1f)
            gatherPull = (1f - (elapsed / 420f).coerceIn(0f, 1f)) * 0.7f
            waveFront = reach * eased
            waveRing = (1f - k) * 0.65f
        } else {
            val inK = (elapsed / LiquidGlassPhysics.GatherSweep.GATHER_IN_MS).coerceIn(0f, 1f)
            val releaseK = ((elapsed - LiquidGlassPhysics.GatherSweep.GATHER_IN_MS) / LiquidGlassPhysics.GatherSweep.GATHER_RELEASE_MS).coerceIn(0f, 1f)
            gatherPull = if (elapsed < LiquidGlassPhysics.GatherSweep.GATHER_IN_MS) {
                inK * inK * (3f - 2f * inK)
            } else {
                (1f - releaseK) * (1f - releaseK)
            }
            val k = (elapsed / LiquidGlassPhysics.GatherSweep.GATHER_RUN_MS).coerceIn(0f, 1f)
            val crestTravel = 1f - Math.pow((1f - k).toDouble(), 2.4).toFloat()
            waveFront = reach * (0.08f + 0.92f * crestTravel)
            waveRing = Math.pow((1f - k).toDouble(), 1.2).toFloat()
            waveWidth = max(24f, reach / (2f * sqrt(LiquidGlassPhysics.GatherSweep.TIGHT)))
        }
    }

    val agslShader = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { RuntimeShader(GATHER_SWEEP_AGSL) }.getOrNull()
        } else null
    }

    val effectModifier = if (
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        agslShader != null &&
        latestWave != null &&
        (gatherPull > 0.01f || waveRing > 0.01f || sweepAlpha > 0.01f)
    ) {
        Modifier.graphicsLayer {
            agslShader.setFloatUniform("uRes", w, h)
            agslShader.setFloatUniform("uOrigin", waveOrigin.x, waveOrigin.y)
            agslShader.setFloatUniform("uGather", gatherPull)
            agslShader.setFloatUniform("uFront", waveFront)
            agslShader.setFloatUniform("uWidth", waveWidth)
            agslShader.setFloatUniform("uRing", waveRing)
            agslShader.setFloatUniform("uSweepProg", sweepProg)
            agslShader.setFloatUniform("uSweepAlpha", sweepAlpha)
            agslShader.setFloatUniform("uAccent", accentColor.red, accentColor.green, accentColor.blue)
            renderEffect = RenderEffect.createRuntimeShaderEffect(agslShader, "composable").asComposeRenderEffect()
        }
    } else {
        Modifier
    }

    CompositionLocalProvider(LocalLiquidGlassEffects provides controller) {
        Box(
            modifier = modifier
                .onSizeChanged { boxSize = it }
                .then(effectModifier)
        ) {
            content()

            // Crisp chromatic wave overlay for pre-Android 13 (and subtle specular sheen above all APIs)
            if (latestWave != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU &&
                (waveRing > 0.02f || sweepAlpha > 0.02f)
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    if (waveRing > 0.02f) {
                        drawCircle(
                            color = accentColor.copy(alpha = 0.22f * waveRing),
                            radius = waveFront,
                            center = waveOrigin,
                            style = Stroke(width = 16.dp.toPx() * waveRing)
                        )
                        drawCircle(
                            color = Color.White.copy(alpha = 0.16f * waveRing),
                            radius = (waveFront - 6.dp.toPx()).coerceAtLeast(1f),
                            center = waveOrigin,
                            style = Stroke(width = 2.dp.toPx())
                        )
                    }
                    if (sweepAlpha > 0.02f) {
                        val bandY = size.height * (sweepProg * 1.25f - 0.12f)
                        drawRect(
                            brush = Brush.verticalGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    accentColor.copy(alpha = 0.24f * sweepAlpha),
                                    Color.White.copy(alpha = 0.18f * sweepAlpha),
                                    Color.Transparent
                                ),
                                startY = bandY - 90.dp.toPx(),
                                endY = bandY + 90.dp.toPx()
                            )
                        )
                    }
                }
            }
        }
    }
}

/* ============================================================================
 * Interactive Liquid Glass Optics + Pull + Wobble + Touch Glow (`glass-layer.tsx`)
 * ============================================================================ */

private const val GLASS_PILL_LIGHT_AGSL = """
uniform float2 uRes;
uniform float2 uGlowPos;
uniform float uGlowAmount;
uniform float uGlowRadius;
uniform float uPulse;
uniform float3 uTint;
uniform float uTintAlpha;

float sat(float x) { return clamp(x, 0.0, 1.0); }

half4 main(float2 fragCoord) {
    float2 uv = fragCoord / max(uRes, float2(1.0));
    float dGlow = length(fragCoord - uGlowPos);
    float glowField = exp(-(dGlow * dGlow) / max(uGlowRadius * uGlowRadius, 400.0));
    float light = sat(glowField * uGlowAmount);

    // Top specular reflection + edge Fresnel + warm bottom caustic
    float topRefl = smoothstep(0.55, 0.0, uv.y) * 0.16;
    float edgeDist = min(min(uv.x, 1.0 - uv.x) * (uRes.x / max(uRes.y, 1.0)), min(uv.y, 1.0 - uv.y));
    float rim = exp(-edgeDist * 14.0) * (0.28 + 0.25 * uPulse);
    float caustic = smoothstep(0.45, 1.0, uv.y) * 0.08 * (1.0 - abs(uv.x - 0.5) * 1.4);

    float3 col = uTint * uTintAlpha;
    col += float3(1.0) * (topRefl + rim + light * 0.42);
    col += float3(0.55, 0.85, 1.0) * (caustic + light * 0.16);
    float alpha = sat(uTintAlpha + topRefl * 0.5 + rim * 0.75 + light * 0.32 + caustic);
    return half4(col, alpha);
}
"""

/**
 * Adds full Liquid Glass physics to any Compose surface:
 *  - Out-of-phase X/Y wobble (`HOVER_X` + `HOVER_Y` + `PRESS`)
 *  - Rubber-band gel pull + stretch along drag + transverse sqrt thinning (`PULL`)
 *  - Touch-point internal illumination (`GLOW` + `LIGHT`) + AGSL top reflection / Fresnel rim
 */
fun Modifier.liquidGlassInteractive(
    cornerRadius: Dp = 20.dp,
    tintColor: Color = Color.White,
    tintAlpha: Float = 0.09f,
    borderAlpha: Float = 0.22f,
    enablePull: Boolean = true,
    enableSwell: Boolean = true,
    pulseKey: Any? = null,
    onOriginTap: ((Offset) -> Unit)? = null
): Modifier = composed {
    var sizePx by remember { mutableStateOf(IntSize(1, 1)) }
    var rootBounds by remember { mutableStateOf(Rect.Zero) }

    val wobbleX = remember { LiquidGlassPhysics.SpringState(1f, 0f) }
    val wobbleY = remember { LiquidGlassPhysics.SpringState(1f, 0f) }
    val pullX = remember { LiquidGlassPhysics.SpringState(0f, 0f) }
    val pullY = remember { LiquidGlassPhysics.SpringState(0f, 0f) }
    val glowAmt = remember { LiquidGlassPhysics.SpringState(0f, 0f) }
    val glowRadius = remember { LiquidGlassPhysics.SpringState(80f, 0f) }

    var isHeld by remember { mutableStateOf(false) }
    var dragDelta by remember { mutableStateOf(Offset.Zero) }
    var glowOrigin by remember { mutableStateOf(Offset.Zero) }
    var glowHoldTimer by remember { mutableFloatStateOf(0f) }
    var animNonce by remember { mutableIntStateOf(0) }

    // Render snapshot values
    var rx by remember { mutableFloatStateOf(0f) }
    var ry by remember { mutableFloatStateOf(0f) }
    var sx by remember { mutableFloatStateOf(1f) }
    var sy by remember { mutableFloatStateOf(1f) }
    var rGlow by remember { mutableFloatStateOf(0f) }
    var rGlowRadius by remember { mutableFloatStateOf(80f) }

    // External pulse (e.g., on state transition / action completion)
    LaunchedEffect(pulseKey) {
        if (pulseKey != null && pulseKey != 0 && pulseKey != false) {
            glowOrigin = Offset(sizePx.width / 2f, sizePx.height / 2f)
            glowAmt.x = 0.85f
            glowRadius.x = max(sizePx.width, sizePx.height) * 0.45f
            glowHoldTimer = 0.14f
            wobbleX.x = 1.07f
            wobbleY.x = 1.05f
            animNonce++
        }
    }

    LaunchedEffect(animNonce, isHeld) {
        var lastNs = withFrameNanos { it }
        var keepRunning = true
        while (keepRunning) {
            withFrameNanos { now ->
                val dt = ((now - lastNs) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                lastNs = now

                val w = sizePx.width.toFloat().coerceAtLeast(1f)
                val h = sizePx.height.toFloat().coerceAtLeast(1f)

                val targetScale = if (isHeld && enableSwell) 1.045f else 1f
                val m1 = LiquidGlassPhysics.stepSpring(wobbleX, targetScale, LiquidGlassPhysics.HOVER_X, dt)
                val m2 = LiquidGlassPhysics.stepSpring(wobbleY, targetScale, LiquidGlassPhysics.HOVER_Y, dt)

                val pullTarget = if (isHeld && enablePull) {
                    LiquidGlassPhysics.computePullTransform(dragDelta.x, dragDelta.y, w, h)
                } else {
                    LiquidGlassPhysics.PullTransform(0f, 0f, 1f, 1f)
                }
                val pullSpec = if (isHeld) LiquidGlassPhysics.DRAG else LiquidGlassPhysics.Pull.RELEASE_SPEC
                val m3 = LiquidGlassPhysics.stepSpring(pullX, pullTarget.tx, pullSpec, dt)
                val m4 = LiquidGlassPhysics.stepSpring(pullY, pullTarget.ty, pullSpec, dt)

                if (glowHoldTimer > 0f && !isHeld) {
                    glowHoldTimer -= dt
                }
                val glowTarget = if (isHeld) 1f else if (glowHoldTimer > 0f) 0.72f else 0f
                val glowSpec = if (glowTarget > glowAmt.x) {
                    LiquidGlassPhysics.SpringSpec(LiquidGlassPhysics.Glow.RISE_SPEED * 0.45f, 0.85f)
                } else {
                    LiquidGlassPhysics.SpringSpec(LiquidGlassPhysics.Glow.FADE_SPEED * 1.4f, 1f)
                }
                val m5 = LiquidGlassPhysics.stepSpring(glowAmt, glowTarget, glowSpec, dt)
                val targetRad = if (glowTarget > 0f) max(w, h) * 0.95f else max(w, h) * 1.55f
                val m6 = LiquidGlassPhysics.stepSpring(
                    glowRadius,
                    targetRad,
                    LiquidGlassPhysics.SpringSpec(LiquidGlassPhysics.Glow.SPREAD_SPEED * 1.8f, 1f),
                    dt
                )

                val pullStretch = if (enablePull && (abs(pullX.x) > 0.2f || abs(pullY.x) > 0.2f)) {
                    LiquidGlassPhysics.computePullTransform(pullX.x * 2.2f, pullY.x * 2.2f, w, h)
                } else {
                    LiquidGlassPhysics.PullTransform(0f, 0f, 1f, 1f)
                }

                rx = pullX.x
                ry = pullY.x
                sx = wobbleX.x * pullStretch.sx
                sy = wobbleY.x * pullStretch.sy
                rGlow = glowAmt.x.coerceIn(0f, 1.2f)
                rGlowRadius = glowRadius.x.coerceAtLeast(24f)

                keepRunning = isHeld || m1 || m2 || m3 || m4 || m5 || m6 || glowHoldTimer > 0f
            }
        }
    }

    val pillShader = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { RuntimeShader(GLASS_PILL_LIGHT_AGSL) }.getOrNull()
        } else null
    }

    this
        .onSizeChanged { sizePx = it }
        .onGloballyPositioned { coords -> rootBounds = coords.boundsInRoot() }
        .pointerInput(enablePull, enableSwell) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                isHeld = true
                dragDelta = Offset.Zero
                glowOrigin = down.position
                glowRadius.x = max(sizePx.width, sizePx.height) * 0.35f
                glowHoldTimer = LiquidGlassPhysics.Glow.HOLD_SEC
                if (enableSwell) {
                    wobbleX.v += 0.45f
                    wobbleY.v -= 0.32f
                }
                animNonce++
                onOriginTap?.invoke(rootBounds.topLeft + down.position)

                while (true) {
                    val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed) break
                    dragDelta += change.positionChange()
                    glowOrigin = change.position
                }
                isHeld = false
                dragDelta = Offset.Zero
                animNonce++
            }
        }
        .graphicsLayer {
            translationX = rx
            translationY = ry
            scaleX = sx
            scaleY = sy
        }
        .drawWithContent {
            val cr = cornerRadius.toPx()
            val w = size.width
            val h = size.height

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && pillShader != null) {
                pillShader.setFloatUniform("uRes", w.coerceAtLeast(1f), h.coerceAtLeast(1f))
                pillShader.setFloatUniform("uGlowPos", glowOrigin.x, glowOrigin.y)
                pillShader.setFloatUniform("uGlowAmount", rGlow)
                pillShader.setFloatUniform("uGlowRadius", rGlowRadius)
                pillShader.setFloatUniform("uPulse", ((sx - 1f) * 8f).coerceIn(0f, 1f))
                pillShader.setFloatUniform("uTint", tintColor.red, tintColor.green, tintColor.blue)
                pillShader.setFloatUniform("uTintAlpha", tintAlpha)
                drawRoundRect(
                    brush = ShaderBrush(pillShader),
                    cornerRadius = CornerRadius(cr, cr)
                )
            } else {
                drawRoundRect(
                    color = tintColor.copy(alpha = tintAlpha),
                    cornerRadius = CornerRadius(cr, cr)
                )
                // Top specular reflection + subtle rim
                drawRoundRect(
                    brush = Brush.verticalGradient(
                        listOf(Color.White.copy(alpha = 0.16f), Color.Transparent)
                    ),
                    cornerRadius = CornerRadius(cr, cr)
                )
                if (rGlow > 0.01f) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(Color.White.copy(alpha = 0.28f * rGlow), Color.Transparent),
                            center = glowOrigin,
                            radius = rGlowRadius
                        ),
                        center = glowOrigin,
                        radius = rGlowRadius
                    )
                }
            }

            // Crisp hairline Fresnel glass rim
            drawRoundRect(
                brush = Brush.linearGradient(
                    colors = listOf(
                        Color.White.copy(alpha = borderAlpha * 1.45f),
                        Color.White.copy(alpha = borderAlpha * 0.45f),
                        Color(0xFF7DD3FC).copy(alpha = borderAlpha * 0.9f)
                    ),
                    start = Offset(0f, 0f),
                    end = Offset(w, h)
                ),
                cornerRadius = CornerRadius(cr, cr),
                style = Stroke(width = 1.dp.toPx())
            )

            drawContent()
        }
}

@Composable
fun LiquidGlassBox(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 20.dp,
    tintColor: Color = Color.White,
    tintAlpha: Float = 0.09f,
    borderAlpha: Float = 0.20f,
    enablePull: Boolean = true,
    enableSwell: Boolean = true,
    pulseKey: Any? = null,
    contentAlignment: Alignment = Alignment.Center,
    content: @Composable BoxScope.() -> Unit
) {
    val shape = RoundedCornerShape(cornerRadius)
    Box(
        modifier = modifier
            .clip(shape)
            .liquidGlassInteractive(
                cornerRadius = cornerRadius,
                tintColor = tintColor,
                tintAlpha = tintAlpha,
                borderAlpha = borderAlpha,
                enablePull = enablePull,
                enableSwell = enableSwell,
                pulseKey = pulseKey
            ),
        contentAlignment = contentAlignment,
        content = content
    )
}

/* ============================================================================
 * Lifted Magnifying Liquid Glass Sliding Tab Bar (`glass-tab-bar-motion.ts`)
 * ============================================================================ */

@Composable
fun <T> LiquidGlassTabBar(
    items: List<T>,
    selectedItem: T,
    itemLabel: (T) -> String,
    itemDotColor: (T) -> Color? = { null },
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    val effects = LocalLiquidGlassEffects.current
    val selectedIdx = items.indexOf(selectedItem).coerceAtLeast(0)
    var barSize by remember { mutableStateOf(IntSize(240, 44)) }
    val slotCenters = remember(items.size, barSize) {
        val count = items.size.coerceAtLeast(1)
        val segW = barSize.width.toFloat() / count
        FloatArray(count) { i -> segW * (i + 0.5f) }
    }
    val slotWidths = remember(items.size, barSize) {
        val count = items.size.coerceAtLeast(1)
        val segW = (barSize.width.toFloat() / count) - 6f
        FloatArray(count) { segW.coerceAtLeast(24f) }
    }
    val motion = remember(items.size) {
        TabBarMotionEngine(
            widthPx = barSize.width.toFloat().coerceAtLeast(180f),
            heightPx = barSize.height.toFloat().coerceAtLeast(40f),
            slotCenters = slotCenters,
            slotWidths = slotWidths,
            initialIndex = selectedIdx
        )
    }

    LaunchedEffect(barSize, items.size) {
        if (barSize.width > 0 && barSize.height > 0) {
            motion.updateLayout(barSize.width.toFloat(), barSize.height.toFloat(), slotCenters, slotWidths)
        }
    }
    LaunchedEffect(selectedIdx) {
        motion.select(selectedIdx)
    }

    var frame by remember { mutableStateOf(motion.step(0.016f)) }
    var tickTrigger by remember { mutableIntStateOf(0) }
    var barBounds by remember { mutableStateOf(Rect.Zero) }

    LaunchedEffect(selectedIdx, barSize, tickTrigger) {
        var lastNs = withFrameNanos { it }
        var active = true
        while (active) {
            withFrameNanos { now ->
                val dt = ((now - lastNs) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                lastNs = now
                val f = motion.step(dt)
                frame = f
                active = f.moving || motion.isHeld
            }
        }
    }

    Box(
        modifier = modifier
            .height(38.dp)
            .onGloballyPositioned { barBounds = it.boundsInRoot() }
            .onSizeChanged { barSize = it }
            .graphicsLayer {
                translationX = frame.barX
                translationY = frame.barY
                scaleX = frame.barSx
                scaleY = frame.barSy
            }
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.08f))
            .border(1.dp, Color.White.copy(alpha = 0.16f), CircleShape)
            .pointerInput(items) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    motion.press(down.position.x, down.position.y)
                    tickTrigger++
                    while (true) {
                        val ev = awaitPointerEvent()
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (!ch.pressed) break
                        motion.move(ch.position.x, ch.position.y)
                        ch.consume()
                    }
                    val chosenIdx = motion.release(choose = true)
                    tickTrigger++
                    items.getOrNull(chosenIdx)?.let { chosen ->
                        if (chosen != selectedItem) {
                            effects?.triggerSweep(
                                origin = Offset(barBounds.left + frame.lensCenterX, barBounds.center.y),
                                accent = Color(0xFF38BDF8)
                            )
                        }
                        onSelect(chosen)
                    }
                }
            }
    ) {
        // Lifted, velocity-flexing Liquid Glass capsule lens
        val pillH = (barSize.height - 6).coerceAtLeast(24).toFloat()
        val liftExtra = frame.lift * 4.5f
        val lensW = (frame.lensWidth * frame.lensFlexSx + liftExtra).coerceAtLeast(28f)
        val lensH = (pillH * frame.lensFlexSy + liftExtra * 0.55f).coerceAtLeast(22f)
        val lensLeft = (frame.lensCenterX + frame.lensDriftX - lensW / 2f).coerceIn(2f, max(2f, barSize.width - lensW - 2f))
        val lensTop = ((barSize.height - lensH) / 2f)

        Box(
            modifier = Modifier
                .offset { IntOffset(lensLeft.roundToInt(), lensTop.roundToInt()) }
                .size(
                    width = with(androidx.compose.ui.platform.LocalDensity.current) { lensW.toDp() },
                    height = with(androidx.compose.ui.platform.LocalDensity.current) { lensH.toDp() }
                )
                .graphicsLayer {
                    val mag = 1f + frame.upClear * LiquidGlassPhysics.TabBar.MAGNIFY * 0.38f
                    scaleX = mag
                    scaleY = mag
                }
                .clip(CircleShape)
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color(0xFF3B82F6).copy(alpha = 0.78f + frame.upClear * 0.14f),
                            Color(0xFF2563EB).copy(alpha = 0.88f)
                        )
                    )
                )
                .border(
                    width = (1f + frame.upClear * 0.6f).dp,
                    brush = Brush.verticalGradient(
                        listOf(
                            Color.White.copy(alpha = 0.58f + frame.upClear * 0.25f),
                            Color(0xFF38BDF8).copy(alpha = 0.28f)
                        )
                    ),
                    shape = CircleShape
                )
        )

        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            items.forEachIndexed { idx, item ->
                val isOver = idx == frame.overIndex
                val dot = itemDotColor(item)
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (dot != null) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(dot)
                        )
                        Spacer(Modifier.width(5.dp))
                    }
                    Text(
                        text = itemLabel(item),
                        color = Color.White.copy(alpha = if (isOver) 1f else 0.72f),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (isOver) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/* ============================================================================
 * Gooey Droplet + Cohesion Metaball Action Cluster (`glass-action-button.tsx`)
 * ============================================================================ */

private const val GOOEY_COHESION_AGSL = """
uniform float2 uRes;
uniform float2 uDropPos;
uniform float uDropRadius;
uniform float2 uMainPos;
uniform float uMainRadius;
uniform float uK;
uniform float3 uDropColor;
uniform float3 uMainColor;
uniform float uActiveGlow;

float sdCircle(float2 p, float2 c, float r) {
    return length(p - c) - r;
}

float smin(float a, float b, float k) {
    if (k <= 0.001) return min(a, b);
    float h = clamp(0.5 + 0.5 * (b - a) / k, 0.0, 1.0);
    return mix(b, a, h) - k * h * (1.0 - h);
}

half4 main(float2 fragCoord) {
    float dMain = sdCircle(fragCoord, uMainPos, uMainRadius);
    float dDrop = uDropRadius > 1.0 ? sdCircle(fragCoord, uDropPos, uDropRadius) : 9999.0;

    float h = uDropRadius > 1.0 ? clamp(0.5 + 0.5 * (dMain - dDrop) / max(uK, 1.0), 0.0, 1.0) : 1.0;
    float d = uDropRadius > 1.0 ? smin(dMain, dDrop, uK) : dMain;

    float aa = 1.0 - smoothstep(-1.2, 1.2, d);
    if (aa <= 0.001) return half4(0.0);

    float3 baseCol = mix(uMainColor, uDropColor, h);
    // Rim highlight + specular top gleam inside the merged metaball
    float rim = smoothstep(-5.0, -0.5, d) * 0.42;
    float topSpec = exp(-abs(d + 2.5) * 0.35) * (0.28 + 0.25 * uActiveGlow);
    float3 finalCol = clamp(baseCol + float3(1.0) * (rim * 0.45 + topSpec), 0.0, 1.0);
    return half4(finalCol * aa, aa * 0.92);
}
"""

/**
 * Draws a continuous Liquid Glass gooey metaball bridge (`COHESION` + `BUD` droplet split/merge)
 * connecting adjacent circular action orbs (e.g. Mic / Send / Live Sparkle).
 */
@Composable
fun LiquidGlassGooeyCluster(
    showDroplet: Boolean,
    liveActive: Boolean,
    modifier: Modifier = Modifier,
    dropletTint: Color = Color(0xFF4D8AFF),
    mainTint: Color = Color(0xFF22D3EE),
    content: @Composable RowScope.() -> Unit
) {
    val dropProgress by animateFloatAsState(
        targetValue = if (showDroplet) 1f else 0f,
        animationSpec = spring(
            dampingRatio = if (showDroplet) 0.72f else 0.7f,
            stiffness = if (showDroplet) 320f else 540f
        ),
        label = "gooeyDrop"
    )
    val glowPulse by animateFloatAsState(
        targetValue = if (liveActive) 1f else 0f,
        animationSpec = tween(260),
        label = "gooeyLiveGlow"
    )
    val gooShader = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { RuntimeShader(GOOEY_COHESION_AGSL) }.getOrNull()
        } else null
    }

    Box(
        modifier = modifier.drawBehind {
            val w = size.width
            val h = size.height
            if (w <= 4f || h <= 4f) return@drawBehind
            val mainR = (h * 0.48f).coerceAtLeast(12f)
            val mainCx = w - mainR - 1.dp.toPx()
            val cy = h / 2f
            val dropR = (h * 0.42f) * dropProgress
            val dropCx = mainCx - (mainR + dropR + 6.dp.toPx()) * dropProgress
            val cohesionK = (h * 0.34f) * (0.35f + 0.65f * (1f - abs(dropProgress - 0.5f) * 1.4f)).coerceIn(0.2f, 1f)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && gooShader != null) {
                gooShader.setFloatUniform("uRes", w, h)
                gooShader.setFloatUniform("uMainPos", mainCx, cy)
                gooShader.setFloatUniform("uMainRadius", mainR)
                gooShader.setFloatUniform("uDropPos", dropCx, cy)
                gooShader.setFloatUniform("uDropRadius", dropR)
                gooShader.setFloatUniform("uK", cohesionK)
                gooShader.setFloatUniform("uDropColor", dropletTint.red, dropletTint.green, dropletTint.blue)
                gooShader.setFloatUniform(
                    "uMainColor",
                    if (liveActive) mainTint.red else 0.94f,
                    if (liveActive) mainTint.green else 0.96f,
                    if (liveActive) mainTint.blue else 1.0f
                )
                gooShader.setFloatUniform("uActiveGlow", glowPulse)
                drawRect(brush = ShaderBrush(gooShader))
            } else if (dropProgress > 0.08f) {
                // Smooth Canvas metaball bridge fallback for Android 8–12
                val bridgeAlpha = (0.30f * (1f - abs(dropProgress - 0.55f))).coerceIn(0f, 0.32f)
                drawLine(
                    brush = Brush.horizontalGradient(listOf(dropletTint.copy(alpha = bridgeAlpha), mainTint.copy(alpha = bridgeAlpha))),
                    start = Offset(dropCx, cy),
                    end = Offset(mainCx, cy),
                    strokeWidth = (h * 0.44f) * dropProgress,
                    cap = StrokeCap.Round
                )
            }
        },
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            content = content
        )
    }
}

/* ============================================================================
 * MENU / MORPH Growing Glass Card & Dialog Container (`glass-popup.tsx`)
 * ============================================================================ */

@Composable
fun LiquidGlassMorphCard(
    visibleKey: Any = Unit,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 18.dp,
    tintColor: Color = Color(0xFF1E293B),
    tintAlpha: Float = 0.36f,
    borderAlpha: Float = 0.24f,
    triggerGatherOnAppear: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val effects = LocalLiquidGlassEffects.current
    val grow = remember(visibleKey) { Animatable(0.84f) }
    val alpha = remember(visibleKey) { Animatable(0f) }
    val blurPx = remember(visibleKey) { Animatable(LiquidGlassPhysics.MenuMotion.CONTENT_BLUR_DP) }
    var cardBounds by remember { mutableStateOf(Rect.Zero) }

    LaunchedEffect(visibleKey) {
        launch {
            grow.animateTo(
                1f,
                animationSpec = spring(dampingRatio = 0.78f, stiffness = 420f)
            )
        }
        launch {
            alpha.animateTo(1f, animationSpec = tween(220, easing = LiquidGlassPhysics.MenuMotion.EaseSmooth))
        }
        launch {
            blurPx.animateTo(0f, animationSpec = tween(260, easing = LiquidGlassPhysics.MenuMotion.EaseSmooth))
        }
        if (triggerGatherOnAppear) {
            delay(40L)
            if (cardBounds != Rect.Zero) {
                effects?.triggerGather(cardBounds.center, Color(0xFF38BDF8))
            }
        }
    }

    Column(
        modifier = modifier
            .onGloballyPositioned { cardBounds = it.boundsInRoot() }
            .graphicsLayer {
                scaleX = grow.value
                scaleY = grow.value
                this.alpha = alpha.value
            }
            .then(if (blurPx.value > 0.3f) Modifier.blur(blurPx.value.dp) else Modifier)
            .clip(RoundedCornerShape(cornerRadius))
            .liquidGlassInteractive(
                cornerRadius = cornerRadius,
                tintColor = tintColor,
                tintAlpha = tintAlpha,
                borderAlpha = borderAlpha,
                enablePull = false,
                enableSwell = true,
                pulseKey = visibleKey
            )
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        content = content
    )
}

/**
 * Staggered item entrance matching `MENU` / `GOOEY` list reveal (`--glass-i`, `itemsGap`, `itemsFade`).
 */
@Composable
fun LiquidGlassStaggerItem(
    index: Int,
    triggerKey: Any = Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val alpha = remember(triggerKey, index) { Animatable(0f) }
    val slideY = remember(triggerKey, index) { Animatable(12f) }
    LaunchedEffect(triggerKey, index) {
        delay((index.coerceAtMost(7) * LiquidGlassPhysics.MenuMotion.ITEMS_GAP_MS).toLong())
        launch {
            alpha.animateTo(1f, tween(LiquidGlassPhysics.MenuMotion.ITEMS_FADE_MS, easing = LiquidGlassPhysics.MenuMotion.EaseSmooth))
        }
        slideY.animateTo(0f, spring(dampingRatio = 0.84f, stiffness = 480f))
    }
    Box(
        modifier = modifier.graphicsLayer {
            this.alpha = alpha.value
            translationY = slideY.value
        },
        content = content
    )
}

/* ============================================================================
 * Letter-by-Letter Blur-From-Dark Reveal (`glass-letter` / `glass-char`)
 * ============================================================================ */

@Composable
fun LiquidGlassLetterReveal(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.White,
    fontWeight: FontWeight = FontWeight.Medium,
    fontSize: androidx.compose.ui.unit.TextUnit = 14.sp
) {
    val chars = remember(text) { text.toList() }
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        chars.forEachIndexed { idx, ch ->
            val progress = remember(text, idx) { Animatable(0f) }
            LaunchedEffect(text, idx) {
                delay((idx.coerceAtMost(24) * LiquidGlassPhysics.MenuMotion.LETTER_GAP_MS).toLong())
                progress.animateTo(
                    1f,
                    tween(LiquidGlassPhysics.MenuMotion.LETTER_DURATION_MS, easing = LiquidGlassPhysics.MenuMotion.EaseSmooth)
                )
            }
            val p = progress.value
            val blurVal = ((1f - p) * LiquidGlassPhysics.MenuMotion.LETTER_BLUR_DP).coerceAtLeast(0f)
            Text(
                text = ch.toString(),
                color = color.copy(alpha = (color.alpha * p).coerceIn(0f, 1f)),
                fontWeight = fontWeight,
                fontSize = fontSize,
                modifier = if (blurVal > 0.4f) Modifier.blur(blurVal.dp) else Modifier
            )
        }
    }
}

/* ============================================================================
 * Liquid Glass Slide-to-Confirm (`glass-slide-to-confirm.tsx` + `pullPage`)
 * ============================================================================ */

@Composable
fun LiquidGlassSlideToConfirm(
    label: String,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier
) {
    val effects = LocalLiquidGlassEffects.current
    var trackWidth by remember { mutableFloatStateOf(0f) }
    var thumbOffset by remember { mutableFloatStateOf(0f) }
    var confirmed by remember { mutableStateOf(false) }
    var trackBounds by remember { mutableStateOf(Rect.Zero) }
    val thumbSizePx = with(androidx.compose.ui.platform.LocalDensity.current) { 42.dp.toPx() }
    val maxTravel = (trackWidth - thumbSizePx - 8f).coerceAtLeast(1f)
    val animatedThumb by animateFloatAsState(
        targetValue = if (confirmed) maxTravel else thumbOffset,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = 380f),
        label = "slideThumb"
    )
    val progress = (animatedThumb / maxTravel).coerceIn(0f, 1f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(50.dp)
            .onGloballyPositioned { trackBounds = it.boundsInRoot() }
            .onSizeChanged { trackWidth = it.width.toFloat() }
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.08f))
            .border(1.dp, Color(0xFF38BDF8).copy(alpha = 0.35f + 0.45f * progress), CircleShape)
            .padding(4.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        // Fill wake behind thumb
        Box(
            modifier = Modifier
                .fillMaxWidth(fraction = (0.14f + 0.86f * progress).coerceIn(0f, 1f))
                .height(42.dp)
                .clip(CircleShape)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            Color(0xFF2563EB).copy(alpha = 0.38f),
                            Color(0xFF22D3EE).copy(alpha = 0.45f * progress)
                        )
                    )
                )
        )

        Text(
            text = if (confirmed) "Confirmed ✓" else label,
            color = Color.White.copy(alpha = (0.92f - progress * 0.35f).coerceIn(0.45f, 1f)),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.align(Alignment.Center)
        )

        // Draggable Liquid Glass thumb
        Box(
            modifier = Modifier
                .offset { IntOffset(animatedThumb.roundToInt(), 0) }
                .size(42.dp)
                .clip(CircleShape)
                .background(
                    Brush.verticalGradient(
                        listOf(Color.White.copy(alpha = 0.96f), Color(0xFFBAE6FD))
                    )
                )
                .border(1.dp, Color.White, CircleShape)
                .pointerInput(maxTravel, confirmed) {
                    if (confirmed) return@pointerInput
                    detectHorizontalDragGestures(
                        onDragEnd = {
                            if (thumbOffset >= maxTravel * 0.82f) {
                                confirmed = true
                                thumbOffset = maxTravel
                                effects?.triggerSweep(
                                    origin = Offset(trackBounds.right - 24f, trackBounds.center.y),
                                    accent = Color(0xFF22D3EE)
                                )
                                onConfirm()
                            } else {
                                thumbOffset = 0f
                            }
                        },
                        onDragCancel = { thumbOffset = 0f },
                        onHorizontalDrag = { _, dragAmount ->
                            thumbOffset = (thumbOffset + dragAmount).coerceIn(0f, maxTravel)
                        }
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (confirmed) "✓" else "→",
                color = Color(0xFF0B1020),
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp
            )
        }
    }
}

/* ============================================================================
 * Liquid Glass Floating Toaster (`glass-toast.tsx` + `glass-gather.ts`)
 * ============================================================================ */

@Composable
fun LiquidGlassToasterHost(
    controller: LiquidGlassEffectsController,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        controller.activeToasts.forEach { toast ->
            LaunchedEffect(toast.id) {
                delay(2800L)
                controller.dismissToast(toast.id)
            }
            var dragX by remember(toast.id) { mutableFloatStateOf(0f) }
            LiquidGlassMorphCard(
                visibleKey = toast.id,
                cornerRadius = 24.dp,
                tintColor = toast.accent,
                tintAlpha = 0.20f,
                borderAlpha = 0.42f,
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer { translationX = LiquidGlassPhysics.rubberBand(dragX, 140f) }
                    .pointerInput(toast.id) {
                        detectHorizontalDragGestures(
                            onDragEnd = {
                                if (abs(dragX) > 72f) controller.dismissToast(toast.id)
                                else dragX = 0f
                            },
                            onDragCancel = { dragX = 0f },
                            onHorizontalDrag = { _, d -> dragX += d }
                        )
                    }
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(toast.title, color = Color.White, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        if (toast.body.isNotBlank()) {
                            Text(toast.body, color = Color.White.copy(alpha = 0.78f), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    Text(
                        "×",
                        color = Color.White.copy(alpha = 0.68f),
                        fontSize = 18.sp,
                        modifier = Modifier
                            .padding(horizontal = 6.dp)
                            .pointerInput(toast.id) {
                                detectTapGestures { controller.dismissToast(toast.id) }
                            }
                    )
                }
            }
        }
    }
}
