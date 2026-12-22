package com.example.voiceagent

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
 * Android 13+ (AGSL) port of ThoughtOrb.metal (`thoughtOrbSiriWave`),
 * extended with smooth state crossfading, variable speed clock, and voice `level` reactivity.
 */

private const val THOUGHT_ORB_AGSL = """
uniform float2 origin;
uniform float2 size;
uniform float time;
uniform float level;
uniform float3 b0; uniform float3 b1; uniform float3 b2; uniform float3 b3;
uniform float3 ground;
uniform float3 crest;
uniform float3 rimCool;
uniform float3 rimWarm;

float sat(float x) { return clamp(x, 0.0, 1.0); }
float3 sat3(float3 c) { return clamp(c, float3(0.0), float3(1.0)); }

float3 saturateColor(float3 c, float amount) {
    float l = dot(c, float3(0.2126, 0.7152, 0.0722));
    return sat3(mix(float3(l), c, 1.0 + amount));
}

float glassProfile(float depth, float rimWidth) {
    float d = sat(depth / max(rimWidth, 0.001));
    return pow(1.0 - sqrt(max(1.0 - (1.0 - d) * (1.0 - d), 0.0)), 0.68);
}

float lobe(float2 n, float2 dir, float cut, float power) {
    return pow(sat((dot(n, dir) - cut) / max(1.0 - cut, 0.001)), power);
}

float3 modelBody(float3 c, float2 p) {
    c = mix(c, crest, 0.1 * 0.22 * smoothstep(0.15, 1.15, dot(p, float2(-0.32, 0.78))));
    c *= 1.0 - 0.1 * 0.34 * smoothstep(-0.1, 1.2, dot(p, float2(0.45, -0.62)));
    c *= 1.0 - 0.1 * 0.22 * smoothstep(0.72, 1.08, length(p));
    return sat3(c);
}

float3 interior(float2 p, float t, float ampBoost) {
    float env = pow(sat(1.0 - p.x * p.x), 1.75);
    float drift = t * 2.4;
    float baseAmp = 0.266 + ampBoost * 0.14;

    float total = 0.0;
    float dominant = 0.0;
    float3 spectral = float3(0.0);

    for (int i = 0; i < 4; i++) {
        float centred = float(i) - 1.5;
        float amp = baseAmp * (1.0 - abs(centred) * 0.055)
                    * (0.82 + 0.18 * sin(t * 0.48 + centred * 1.1));
        float wave = sin(p.x * 1.45 * (1.0 + centred * 0.05) + drift + centred * 2.05);
        float bw = 0.115 * (1.0 + abs(centred) * 0.55);
        float d = p.y - (env * amp * wave);
        float w = exp(-d * d / max(bw * bw, 0.0001)) * env;

        float3 tint = b0;
        if (i == 1) tint = b1;
        else if (i == 2) tint = b2;
        else if (i == 3) tint = b3;

        spectral += tint * w * w;
        dominant += w * w;
        total += w;
    }
    spectral /= max(dominant, 0.0001);

    float dMain = p.y - env * baseAmp * sin(p.x * 1.45 + drift);
    float crestLine = exp(-dMain * dMain / 0.0028) * env;

    float3 col = mix(float3(0.0), ground, smoothstep(-0.82, 0.82, p.y)) * 0.08;
    col += spectral * (1.0 - exp(-total * 0.7)) * env * 1.14;
    col += crest * crestLine * 0.18;
    col /= 1.0 + col * 0.19;
    return modelBody(col, p);
}

half4 main(float2 frag) {
    float2 fc = frag - origin;
    fc.y = size.y - fc.y;

    float m = min(size.x, size.y);
    float2 uv = (fc - 0.5 * size) / m;
    float px = 1.0 / m;
    float t = time * 1.311;

    float kRadius = 0.45;
    float2 p = uv / kRadius;
    float pd = length(p);
    float2 nrm = pd > 0.0001 ? p / pd : float2(0.0, 1.0);
    float ball = 1.0 - smoothstep(1.0 - px / kRadius, 1.0 + px / kRadius, pd);

    float edgeDepth = max(1.0 - pd, 0.0);
    float profile = glassProfile(edgeDepth, 0.05 + 0.42 * 0.72);
    float2 rp = p - nrm * (1.15 * 0.5 * profile);

    float3 col = interior(rp, t, level);

    float split = 0.14 * 0.72 * 0.5 * profile;
    if (split > 0.0008) {
        float3 lo = interior(rp - nrm * split, t, level);
        float3 up = interior(rp + nrm * split, t, level);
        col = float3(lo.r, col.g, up.b);
    }

    float rim = pow(1.0 - smoothstep(0.0, 0.026 + 0.075 * 0.72, edgeDepth), 1.8) * ball;
    col = mix(col, crest, rim * 0.5 * 0.28);

    float disp = rim * 0.72 * 1.12;
    col = mix(col, rimCool, disp * lobe(nrm, normalize(float2(0.84, 0.54)), -0.32, 1.8));
    col = mix(col, rimWarm, disp * lobe(nrm, normalize(float2(-0.62, -0.78)), -0.28, 2.0));
    col *= 1.0 - rim * 0.12 * max(dot(nrm, float2(0.45, -0.89)), 0.0);

    col = mix(col, crest, sat(rim * lobe(nrm, normalize(float2(-0.68, 0.73)), 0.2, 2.8) * 0.36 * 1.4));
    col = mix(col, rimCool, sat(rim * lobe(nrm, normalize(float2(0.74, -0.67)), 0.4, 3.6) * 0.36));

    float mask = 1.0 - smoothstep(kRadius - px, kRadius + px, length(uv));
    col = saturateColor(sat3(col * 2.15), 0.32);
    return half4(half3(col * mask), half(mask));
}
"""

private class ThoughtOrbPalette(
    val bands: List<Color>,
    val ground: Color,
    val crest: Color,
    val rimCool: Color,
    val rimWarm: Color,
)

private fun hexColor(v: Long) = Color(0xFF000000 or v)

private fun thoughtPaletteFor(state: AgentState): ThoughtOrbPalette = when (state) {
    AgentState.IDLE -> ThoughtOrbPalette(
        listOf(hexColor(0xFAFAFA), hexColor(0xC4C4C6), hexColor(0x8C8C8C), hexColor(0x5E5E60)),
        hexColor(0x121212), Color.White, hexColor(0xFAFAFA), hexColor(0x9A9A9C)
    )
    AgentState.LISTENING -> ThoughtOrbPalette(
        listOf(hexColor(0x2B5CFF), hexColor(0xFF4FA3), hexColor(0xFF6A2B), hexColor(0xE3170A)),
        hexColor(0x12082E), Color.White, hexColor(0x4D8AFF), hexColor(0xFF4A1A)
    )
    AgentState.THINKING -> ThoughtOrbPalette(
        listOf(hexColor(0xFF0000), hexColor(0xFFC1D6), hexColor(0x4A0A08), hexColor(0xFF005C)),
        hexColor(0x140808), Color.White, hexColor(0xFFC1D6), hexColor(0xFF005C)
    )
    AgentState.SPEAKING -> ThoughtOrbPalette(
        listOf(hexColor(0x22D3EE), hexColor(0xA5F3FC), hexColor(0x083344), hexColor(0x2DD4BF)),
        hexColor(0x04141A), Color.White, hexColor(0xA5F3FC), hexColor(0x2DD4BF)
    )
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
fun ThoughtShaderOrb(state: AgentState, level: Float, modifier: Modifier = Modifier) {
    val shader = remember { RuntimeShader(THOUGHT_ORB_AGSL) }
    val pal = thoughtPaletteFor(state)

    val bands = pal.bands.map { animateColorAsState(it, tween(500), label = "band").value }
    val ground by animateColorAsState(pal.ground, tween(500), label = "ground")
    val crest by animateColorAsState(pal.crest, tween(500), label = "crest")
    val rimCool by animateColorAsState(pal.rimCool, tween(500), label = "rimCool")
    val rimWarm by animateColorAsState(pal.rimWarm, tween(500), label = "rimWarm")

    val loud by animateFloatAsState((level * 4f).coerceIn(0f, 1f), spring(), label = "loud")
    val targetSpeed = when (state) {
        AgentState.IDLE -> 0.45f
        AgentState.LISTENING -> 0.95f
        AgentState.THINKING -> 1.0f
        AgentState.SPEAKING -> 1.15f
    }
    val speed by animateFloatAsState(targetSpeed, tween(600), label = "speed")
    val speedNow by rememberUpdatedState(speed)

    var timeSec by remember { mutableDoubleStateOf(0.0) }
    LaunchedEffect(Unit) {
        var last = 0L
        while (true) {
            withFrameNanos { now ->
                if (last != 0L) {
                    val dt = ((now - last) / 1_000_000_000.0).coerceIn(0.0, 0.05)
                    timeSec += dt * speedNow.toDouble()
                }
                last = now
            }
        }
    }

    val time = timeSec.toFloat()

    Canvas(modifier.size(220.dp)) {
        val orb = size.minDimension * 0.72f
        val origin = Offset(center.x - orb / 2f, center.y - orb / 2f)

        // Bounded soft halo behind the round glass orb (capped inside Canvas bounds)
        val glowR = (size.minDimension * 0.48f).coerceAtMost(orb * (0.68f + loud * 0.16f))
        drawCircle(
            brush = Brush.radialGradient(
                listOf(rimWarm.copy(alpha = if (state == AgentState.IDLE) 0.14f else 0.34f), Color.Transparent),
                center = center,
                radius = glowR
            ),
            radius = glowR,
            center = center
        )

        shader.setFloatUniform("origin", origin.x, origin.y)
        shader.setFloatUniform("size", orb, orb)
        shader.setFloatUniform("time", time)
        shader.setFloatUniform("level", loud)
        bands.forEachIndexed { i, c -> shader.setFloatUniform("b$i", c.red, c.green, c.blue) }
        shader.setFloatUniform("ground", ground.red, ground.green, ground.blue)
        shader.setFloatUniform("crest", crest.red, crest.green, crest.blue)
        shader.setFloatUniform("rimCool", rimCool.red, rimCool.green, rimCool.blue)
        shader.setFloatUniform("rimWarm", rimWarm.red, rimWarm.green, rimWarm.blue)

        drawRect(
            brush = ShaderBrush(shader),
            topLeft = origin,
            size = Size(orb, orb)
        )
    }
}

@Composable
fun ThoughtOrbAuto(state: AgentState, level: Float, modifier: Modifier = Modifier) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ThoughtShaderOrb(state, level, modifier)
    } else {
        VoiceOrb(state, level, modifier)
    }
}
