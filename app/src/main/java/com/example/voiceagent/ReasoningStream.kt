package com.example.voiceagent

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.roundToInt

/**
 * Shared motion scale from transitions.dev (`_root.css`).
 */
object TransitionMotionTokens {
    const val DURATION_STAGGER_MS = 40
    const val DURATION_MICRO_MS = 80
    const val DURATION_QUICK_MS = 150
    const val DURATION_FAST_MS = 250
    const val DURATION_MEDIUM_MS = 350
    const val DURATION_SLOW_MS = 400
    const val DURATION_VERY_SLOW_MS = 500

    val EaseSmoothOut = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)
    val EaseBounce = CubicBezierEasing(0.34f, 1.36f, 0.64f, 1f)

    val DistanceMicro = 4.dp
    val DistanceSmall = 6.dp
    val DistanceBase = 8.dp
    val DistanceMedium = 12.dp
    val DistanceLarge = 30.dp

    const val SCALE_LARGE = 0.96f
    const val SCALE_MEDIUM = 0.97f
    const val SCALE_SMALL = 0.98f
    const val SCALE_TINY = 0.99f

    val BlurSmall = 2.dp
    val BlurMedium = 3.dp
    val BlurLarge = 8.dp
}

/**
 * Tunable motion tokens matching transitions.dev "Reasoning stream" (`--reason-*`):
 *  - `--reason-hold: 840ms`
 *  - `--reason-step: 500ms`
 *  - `--reason-lines: 2`
 *  - `--reason-fade: 28px`
 *  - `--reason-ease: cubic-bezier(0.22, 1, 0.36, 1)`
 */
data class ReasoningStreamTokens(
    val holdMs: Long = 840L,
    val stepDurationMs: Int = 500,
    val linesPerStep: Int = 2,
    val fadeSize: Dp = 28.dp,
    val easing: CubicBezierEasing = TransitionMotionTokens.EaseSmoothOut
)

/**
 * Pure-JVM calculation helpers for Reasoning stream step size & seamless loop wrap.
 */
object ReasoningStreamMath {
    data class StepTarget(
        val tweenTargetPx: Float,
        val postWrapOffsetPx: Float,
        val wrapped: Boolean
    )

    fun stepDistancePx(lineHeightPx: Float, linesPerStep: Int): Float {
        if (lineHeightPx <= 0f || linesPerStep <= 0) return 0f
        return lineHeightPx * linesPerStep
    }

    fun computeStep(
        currentOffsetPx: Float,
        lineHeightPx: Float,
        linesPerStep: Int,
        copyHeightPx: Float
    ): StepTarget {
        val step = stepDistancePx(lineHeightPx, linesPerStep)
        if (step <= 0f || copyHeightPx <= 0f) {
            return StepTarget(tweenTargetPx = currentOffsetPx, postWrapOffsetPx = currentOffsetPx, wrapped = false)
        }
        val landed = currentOffsetPx + step
        return if (landed >= copyHeightPx) {
            StepTarget(
                tweenTargetPx = landed,
                postWrapOffsetPx = (landed - copyHeightPx).coerceAtLeast(0f),
                wrapped = true
            )
        } else {
            StepTarget(
                tweenTargetPx = landed,
                postWrapOffsetPx = landed,
                wrapped = false
            )
        }
    }
}

/**
 * Transitions.dev — Reasoning stream (`t-reason` Compose port).
 *
 * Clones the reasoning transcript once inside a fixed viewport with a true vertical
 * alpha mask (`BlendMode.DstIn`) at the top & bottom edges (`fadeSize = 28.dp`),
 * stepping up `linesPerStep` lines every `holdMs` with `stepDurationMs` and `EaseSmoothOut`,
 * then snapping seamlessly back by one copy height mid-hold.
 */
@Composable
fun ReasoningStream(
    lines: List<String>,
    modifier: Modifier = Modifier,
    viewportHeight: Dp = 104.dp,
    tokens: ReasoningStreamTokens = ReasoningStreamTokens(),
    textColor: Color = Color.White.copy(alpha = 0.78f),
    cardColor: Color = Color.White.copy(alpha = 0.06f),
    borderColor: Color = Color.White.copy(alpha = 0.14f),
    textStyle: TextStyle = LocalTextStyle.current.copy(fontSize = 13.sp, lineHeight = 20.sp),
    reduceMotionOverride: Boolean? = null
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val systemReducedMotion = remember(context) {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
    }
    val reduceMotion = reduceMotionOverride ?: systemReducedMotion

    val transcript = remember(lines) {
        lines.filter { it.isNotBlank() }.joinToString(separator = "\n")
    }
    if (transcript.isEmpty()) return

    var copyHeightPx by remember(transcript) { mutableIntStateOf(0) }
    var measuredLineHeightPx by remember(transcript, textStyle) {
        val fallback = with(density) {
            if (textStyle.lineHeight != TextUnit.Unspecified) textStyle.lineHeight.toPx() else 20.dp.toPx()
        }.coerceAtLeast(18f)
        mutableFloatStateOf(fallback)
    }
    val offsetPx = remember(transcript) { Animatable(0f) }

    LaunchedEffect(transcript, copyHeightPx, measuredLineHeightPx, reduceMotion, tokens) {
        offsetPx.snapTo(0f)
        if (reduceMotion || copyHeightPx <= 0) return@LaunchedEffect

        while (isActive) {
            delay(tokens.holdMs)
            val step = ReasoningStreamMath.computeStep(
                currentOffsetPx = offsetPx.value,
                lineHeightPx = measuredLineHeightPx,
                linesPerStep = tokens.linesPerStep,
                copyHeightPx = copyHeightPx.toFloat()
            )
            if (step.tweenTargetPx > offsetPx.value) {
                offsetPx.animateTo(
                    targetValue = step.tweenTargetPx,
                    animationSpec = tween(
                        durationMillis = tokens.stepDurationMs,
                        easing = tokens.easing
                    )
                )
                if (step.wrapped) {
                    offsetPx.snapTo(step.postWrapOffsetPx)
                }
            }
        }
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = cardColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier
            .fillMaxWidth()
            .height(viewportHeight)
            .semantics { contentDescription = transcript }
    ) {
        // Alpha-masked viewport (.t-reason-viewport) so card background shows cleanly through
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 14.dp)
                .clipToBounds()
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                .drawWithContent {
                    drawContent()
                    val fadePx = with(density) { tokens.fadeSize.toPx() }.coerceAtMost(size.height * 0.44f)
                    if (fadePx > 0f && size.height > 0f) {
                        val topStop = (fadePx / size.height).coerceIn(0.01f, 0.49f)
                        val bottomStop = (1f - fadePx / size.height).coerceIn(0.51f, 0.99f)
                        drawRect(
                            brush = Brush.verticalGradient(
                                0f to Color.Transparent,
                                topStop to Color.Black,
                                bottomStop to Color.Black,
                                1f to Color.Transparent
                            ),
                            blendMode = BlendMode.DstIn
                        )
                    }
                }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        translationY = if (reduceMotion) 0f else -offsetPx.value
                    }
            ) {
                // Primary copy measured for exact wrap height
                Text(
                    text = transcript,
                    color = textColor,
                    style = textStyle,
                    onTextLayout = { layout ->
                        if (layout.lineCount > 0) {
                            val h = layout.getLineBottom(0) - layout.getLineTop(0)
                            if (h > 1f) measuredLineHeightPx = h
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 10.dp)
                        .onSizeChanged { size ->
                            if (size.height > 0) copyHeightPx = size.height
                        }
                )
                // Cloned copy (.t-reason-text clone) so the loop wraps without a visible jump
                if (!reduceMotion) {
                    Text(
                        text = transcript,
                        color = textColor,
                        style = textStyle,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp)
                    )
                }
            }
        }
    }
}
