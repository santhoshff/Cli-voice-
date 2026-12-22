package com.example.voiceagent

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class RevealUnit { CHARACTERS, WORDS }
enum class RevealPreset { RISE, BLUR, SOFTEN }

data class TextRevealStyle(
    val highlight: Color = Color.White.copy(alpha = 0.90f),
    val highlightBorder: Color = Color.White.copy(alpha = 0.35f),
    val highlightInk: Color = Color(0xFFFF0000),
    val masksRise: Boolean = true,
    val blurRadius: Dp = 8.dp,
    val highlightDurationMs: Int = 500
)

private data class RevealChunk(
    val id: Int,
    val words: List<List<Pair<Int, String>>>,
    val highlighted: Boolean
) {
    val lastUnitIndex: Int
        get() = words.lastOrNull()?.lastOrNull()?.first ?: 0
}

/**
 * Jetpack Compose port of SwiftPieces `TextReveal.swift`:
 *  - Duration-normalized quadratic stagger across words or characters
 *  - `.rise` baseline-clipped lift, `.blur`, and `.soften` presets
 *  - Growing glass pill highlight that flips covered text to [TextRevealStyle.highlightInk] under its leading edge
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TextReveal(
    text: String,
    modifier: Modifier = Modifier,
    unit: RevealUnit = RevealUnit.WORDS,
    preset: RevealPreset = RevealPreset.RISE,
    durationSec: Float = 0.8f,
    delaySec: Float = 0f,
    trigger: Any = 0,
    highlights: List<String> = emptyList(),
    color: Color = Color.White,
    textAlign: TextAlign = TextAlign.Start,
    textStyle: TextStyle = LocalTextStyle.current,
    style: TextRevealStyle = TextRevealStyle()
) {
    val (chunks, unitCount) = remember(text, unit, highlights) {
        buildRevealChunks(text, unit, highlights)
    }

    val horizontalArrangement = when (textAlign) {
        TextAlign.Center -> Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)
        TextAlign.End -> Arrangement.spacedBy(5.dp, Alignment.End)
        else -> Arrangement.spacedBy(5.dp, Alignment.Start)
    }

    FlowRow(
        modifier = modifier,
        horizontalArrangement = horizontalArrangement,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        chunks.forEach { chunk ->
            RevealChunkView(
                chunk = chunk,
                unitCount = unitCount,
                preset = preset,
                durationSec = durationSec,
                delaySec = delaySec,
                trigger = trigger,
                color = color,
                textStyle = textStyle,
                style = style
            )
        }
    }
}

@Composable
private fun RevealChunkView(
    chunk: RevealChunk,
    unitCount: Int,
    preset: RevealPreset,
    durationSec: Float,
    delaySec: Float,
    trigger: Any,
    color: Color,
    textStyle: TextStyle,
    style: TextRevealStyle
) {
    val wipeProgress = remember(trigger, chunk.id) { Animatable(0f) }

    if (chunk.highlighted) {
        LaunchedEffect(trigger, chunk.id) {
            wipeProgress.snapTo(0f)
            val startSec = revealStartSec(chunk.lastUnitIndex, unitCount, durationSec, delaySec)
            val landingSec = 0.35f
            delay(((startSec + landingSec) * 1000f).toLong().coerceAtLeast(0L))
            wipeProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = style.highlightDurationMs,
                    easing = CubicBezierEasing(0.4f, 0f, 0.2f, 1f)
                )
            )
        }
    }

    val p = wipeProgress.value.coerceIn(0f, 1f)
    Box(
        modifier = if (chunk.highlighted) {
            Modifier
                .padding(horizontal = 3.dp)
                .drawWithContent {
                    if (p > 0f) {
                        val pad = size.height * 0.14f
                        val w = (size.width + pad * 2f) * p
                        val r = size.height * 0.24f
                        drawRoundRect(
                            color = style.highlight,
                            topLeft = Offset(-pad, -size.height * 0.02f),
                            size = Size(w, size.height * 1.04f),
                            cornerRadius = CornerRadius(r, r)
                        )
                    }
                    drawContent()
                }
        } else {
            Modifier
        }
    ) {
        ChunkUnitsRow(
            chunk = chunk,
            unitCount = unitCount,
            preset = preset,
            durationSec = durationSec,
            delaySec = delaySec,
            trigger = trigger,
            color = color,
            textStyle = textStyle,
            style = style,
            animated = true
        )

        if (chunk.highlighted && p > 0.005f) {
            Box(
                modifier = Modifier.drawWithContent {
                    clipRect(right = size.width * p) {
                        this@drawWithContent.drawContent()
                    }
                }
            ) {
                ChunkUnitsRow(
                    chunk = chunk,
                    unitCount = unitCount,
                    preset = preset,
                    durationSec = durationSec,
                    delaySec = delaySec,
                    trigger = trigger,
                    color = style.highlightInk,
                    textStyle = textStyle,
                    style = style,
                    animated = false
                )
            }
        }
    }
}

@Composable
private fun ChunkUnitsRow(
    chunk: RevealChunk,
    unitCount: Int,
    preset: RevealPreset,
    durationSec: Float,
    delaySec: Float,
    trigger: Any,
    color: Color,
    textStyle: TextStyle,
    style: TextRevealStyle,
    animated: Boolean
) {
    Row(verticalAlignment = Alignment.Bottom) {
        chunk.words.forEachIndexed { wIdx, word ->
            if (wIdx > 0) {
                Text(
                    text = " ",
                    style = textStyle,
                    fontWeight = FontWeight.Medium,
                    color = color
                )
            }
            word.forEach { (idx, token) ->
                if (animated) {
                    RevealUnitView(
                        token = token,
                        index = idx,
                        unitCount = unitCount,
                        preset = preset,
                        durationSec = durationSec,
                        delaySec = delaySec,
                        trigger = trigger,
                        color = color,
                        textStyle = textStyle,
                        style = style
                    )
                } else {
                    Text(
                        text = token,
                        style = textStyle,
                        fontWeight = FontWeight.Medium,
                        color = color
                    )
                }
            }
        }
    }
}

@Composable
private fun RevealUnitView(
    token: String,
    index: Int,
    unitCount: Int,
    preset: RevealPreset,
    durationSec: Float,
    delaySec: Float,
    trigger: Any,
    color: Color,
    textStyle: TextStyle,
    style: TextRevealStyle
) {
    val progress = remember(trigger, index) { Animatable(0f) }

    LaunchedEffect(trigger, index) {
        progress.snapTo(0f)
        val startMs = (revealStartSec(index, unitCount, durationSec, delaySec) * 1000f).toLong().coerceAtLeast(0L)
        if (startMs > 0L) delay(startMs)
        progress.animateTo(
            targetValue = 1f,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessLow
            )
        )
    }

    val v = progress.value.coerceIn(0f, 1f)
    val baseModifier = if (preset == RevealPreset.RISE && style.masksRise) {
        Modifier.clipToBounds()
    } else {
        Modifier
    }

    Box(modifier = baseModifier) {
        val animModifier = Modifier
            .graphicsLayer {
                when (preset) {
                    RevealPreset.RISE -> {
                        translationY = (1f - v) * size.height * 1.05f
                        alpha = if (style.masksRise) 1f else v
                    }
                    RevealPreset.BLUR -> {
                        alpha = v
                    }
                    RevealPreset.SOFTEN -> {
                        alpha = v
                        val s = 0.96f + 0.04f * v
                        scaleX = s
                        scaleY = s
                    }
                }
            }
            .then(
                if (preset == RevealPreset.BLUR && v < 0.99f) {
                    Modifier.blur(style.blurRadius * (1f - v))
                } else {
                    Modifier
                }
            )

        Text(
            text = token,
            style = textStyle,
            fontWeight = FontWeight.Medium,
            color = color,
            modifier = animModifier
        )
    }
}

private fun revealStartSec(index: Int, unitCount: Int, durationSec: Float, delaySec: Float): Float {
    if (unitCount <= 1) return delaySec
    val x = index.toFloat() / (unitCount - 1).toFloat()
    return delaySec + maxOf(0f, durationSec - 0.5f) * x * (0.7f + 0.3f * x)
}

private fun buildRevealChunks(
    text: String,
    unit: RevealUnit,
    highlights: List<String>
): Pair<List<RevealChunk>, Int> {
    val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
    val phrases = highlights
        .map { phrase -> phrase.split(Regex("\\s+")).map(::normalizeWord).filter { it.isNotEmpty() } }
        .filter { it.isNotEmpty() }

    val chunks = mutableListOf<RevealChunk>()
    var unitIdx = 0

    fun unitPieces(word: String): List<Pair<Int, String>> = when (unit) {
        RevealUnit.CHARACTERS -> word.map { ch -> (unitIdx++ to ch.toString()) }
        RevealUnit.WORDS -> listOf(unitIdx++ to word)
    }

    var i = 0
    while (i < words.size) {
        val matchLen = phrases
            .filter { p ->
                i + p.size <= words.size &&
                    p.zip(words.subList(i, i + p.size)).all { (a, b) -> a == normalizeWord(b) }
            }
            .maxOfOrNull { it.size }

        if (matchLen != null) {
            val group = words.subList(i, i + matchLen).map(::unitPieces)
            chunks += RevealChunk(id = chunks.size, words = group, highlighted = true)
            i += matchLen
        } else {
            chunks += RevealChunk(id = chunks.size, words = listOf(unitPieces(words[i])), highlighted = false)
            i += 1
        }
    }
    return chunks to unitIdx
}

private fun normalizeWord(word: String): String =
    word.lowercase().filter { it.isLetterOrDigit() }
