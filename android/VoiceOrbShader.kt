package com.example.voiceagent // same package as VoiceAgentPhase1.kt

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.unit.dp

/*
 * A dark glass ball with soft colored bands flowing through it, a highlight and a
 * glowing rim. Written from scratch for this app. The bands' motion speeds up when
 * the agent is thinking, and their swing grows with the voice loudness.
 *
 * Needs Android 13+ (AGSL). VoiceOrbAuto falls back to the Phase 1 canvas orb below that.
 * Not compiled or run yet: test on a device and tell me what to adjust.
 */

private const val ORB_AGSL = """
uniform float2 origin;
uniform float2 size;
uniform float time;
uniform float level;
uniform float3 b0; uniform float3 b1; uniform float3 b2; uniform float3 b3;
uniform float3 ground;
uniform float3 rimCool;
uniform float3 rimWarm;

// One soft horizontal band that snakes across the ball.
float band(float2 p, float idx, float t, float amp) {
    float off = (idx - 1.5) * 0.42;
    float w = amp * sin(p.x * 2.6 + t * (0.9 + idx * 0.23) + idx * 1.7)
            + 0.12 * sin(p.x * 5.1 - t * 1.3 + idx * 2.9);
    float d = p.y - off - w;
    return exp(-d * d * 7.0);
}

half4 main(float2 frag) {
    float2 p = ((frag - origin) / size) * 2.0 - 1.0;
    float d = length(p);
    float edge = 1.0 - smoothstep(0.985, 1.0, d);
    if (edge <= 0.0) return half4(0.0);

    float z = sqrt(max(0.0, 1.0 - d * d));       // sphere height
    float amp = 0.16 + level * 0.30;             // louder voice, wider swing

    float3 col = ground;
    col += b0 * band(p, 0.0, time, amp) * 0.85;
    col += b1 * band(p, 1.0, time, amp) * 0.75;
    col += b2 * band(p, 2.0, time, amp) * 0.70;
    col += b3 * band(p, 3.0, time, amp) * 0.85;

    float3 n = float3(p, z);
    float spec = pow(max(dot(n, normalize(float3(-0.35, -0.55, 0.75))), 0.0), 28.0);
    col += spec * 0.30;                           // glass highlight

    float fres = pow(1.0 - z, 3.0);               // rim glow
    col += mix(rimCool, rimWarm, p.x * 0.5 + 0.5) * fres * 0.9;

    col = clamp(col, 0.0, 1.0);
    return half4(half3(col * edge), half(edge));
}
"""

private class OrbPalette(
    val bands: List<Color>,
    val ground: Color,
    val rimCool: Color,
    val rimWarm: Color,
)

private fun hex(v: Long) = Color(0xFF000000 or v)

private fun paletteFor(state: AgentState): OrbPalette = when (state) {
    AgentState.IDLE -> OrbPalette(
        listOf(hex(0xFAFAFA), hex(0xC4C4C6), hex(0x8C8C8C), hex(0x5E5E60)),
        hex(0x121212), hex(0xFAFAFA), hex(0x9A9A9C)
    )
    AgentState.LISTENING -> OrbPalette(
        listOf(hex(0x2B5CFF), hex(0x4DB8FF), hex(0x0B1E6B), hex(0x7C5CFF)),
        hex(0x08102A), hex(0x4D8AFF), hex(0x7C5CFF)
    )
    AgentState.THINKING -> OrbPalette(
        listOf(hex(0xA78BFA), hex(0xF0ABFC), hex(0x2E1065), hex(0x6366F1)),
        hex(0x10081F), hex(0xF0ABFC), hex(0x6366F1)
    )
    AgentState.SPEAKING -> OrbPalette(
        listOf(hex(0x22D3EE), hex(0xA5F3FC), hex(0x083344), hex(0x2DD4BF)),
        hex(0x04141A), hex(0xA5F3FC), hex(0x2DD4BF)
    )
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
fun ShaderOrb(state: AgentState, level: Float, modifier: Modifier = Modifier) {
    val shader = remember { RuntimeShader(ORB_AGSL) }
    val pal = paletteFor(state)

    // Colors crossfade when the state changes.
    val bands = pal.bands.map { animateColorAsState(it, tween(500), label = "band").value }
    val ground by animateColorAsState(pal.ground, tween(500), label = "ground")
    val rimCool by animateColorAsState(pal.rimCool, tween(500), label = "rimCool")
    val rimWarm by animateColorAsState(pal.rimWarm, tween(500), label = "rimWarm")

    val loud by animateFloatAsState((level * 4f).coerceIn(0f, 1f), spring(), label = "loud")
    val targetSpeed = when (state) {
        AgentState.IDLE -> 0.35f
        AgentState.LISTENING -> 0.9f
        AgentState.THINKING -> 1.8f
        AgentState.SPEAKING -> 1.2f
    }
    val speed by animateFloatAsState(targetSpeed, tween(600), label = "speed")
    val speedNow by rememberUpdatedState(speed)

    // Our own clock, so the flow speeds up and slows down without jumping.
    var time by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        var last = 0L
        while (true) {
            withFrameNanos { now ->
                if (last != 0L) time += (now - last) / 1_000_000_000f * speedNow
                last = now
            }
        }
    }

    Canvas(modifier.size(280.dp)) {
        val orb = size.minDimension * 0.55f
        val origin = Offset(center.x - orb / 2f, center.y - orb / 2f)

        // Soft glow behind the ball, bigger when the voice is louder.
        val glowR = orb * (0.75f + loud * 0.35f)
        drawCircle(
            brush = Brush.radialGradient(
                listOf(rimWarm.copy(alpha = if (state == AgentState.IDLE) 0.18f else 0.45f), Color.Transparent),
                center = center, radius = glowR
            ),
            radius = glowR, center = center
        )

        shader.setFloatUniform("origin", origin.x, origin.y)
        shader.setFloatUniform("size", orb, orb)
        shader.setFloatUniform("time", time)
        shader.setFloatUniform("level", loud)
        bands.forEachIndexed { i, c -> shader.setFloatUniform("b$i", c.red, c.green, c.blue) }
        shader.setFloatUniform("ground", ground.red, ground.green, ground.blue)
        shader.setFloatUniform("rimCool", rimCool.red, rimCool.green, rimCool.blue)
        shader.setFloatUniform("rimWarm", rimWarm.red, rimWarm.green, rimWarm.blue)

        drawRect(
            brush = ShaderBrush(shader),
            topLeft = origin,
            size = Size(orb, orb)
        )
    }
}

/** Use this in CallScreen instead of VoiceOrb. Older phones get the Phase 1 orb. */
@Composable
fun VoiceOrbAuto(state: AgentState, level: Float, modifier: Modifier = Modifier) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ShaderOrb(state, level, modifier)
    } else {
        VoiceOrb(state, level, modifier)
    }
}
