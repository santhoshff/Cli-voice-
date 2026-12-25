package com.example.voiceagent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class LiquidGlassAnimationsTest {

    @Test
    fun `stepSpring converges smoothly with underdamped overshoot for HOVER_Y`() {
        val state = LiquidGlassPhysics.SpringState(0f, 0f)
        var maxPos = 0f
        var steps = 0
        while (steps < 240) {
            val moving = LiquidGlassPhysics.stepSpring(
                state,
                target = 1f,
                spec = LiquidGlassPhysics.HOVER_Y,
                dt = 1f / 60f
            )
            if (state.x > maxPos) maxPos = state.x
            steps++
            if (!moving) break
        }
        assertEquals(1f, state.x, 1e-3f)
        assertEquals(0f, state.v, 1e-2f)
        assertTrue("Expected underdamped overshoot (>1.0) on HOVER_Y, got $maxPos", maxPos > 1.05f)
    }

    @Test
    fun `stepSpring settles cleanly for near-critically-damped DRAG spring`() {
        val state = LiquidGlassPhysics.SpringState(0f, 0f)
        var moving = true
        repeat(180) {
            moving = LiquidGlassPhysics.stepSpring(
                state,
                target = 100f,
                spec = LiquidGlassPhysics.DRAG,
                dt = 1f / 60f
            )
        }
        assertFalse(moving)
        assertEquals(100f, state.x, 1e-2f)
    }

    @Test
    fun `rubberBand saturates monotonically below limit`() {
        val limit = 10f
        val rSmall = LiquidGlassPhysics.rubberBand(5f, limit)
        val rMed = LiquidGlassPhysics.rubberBand(50f, limit)
        val rLarge = LiquidGlassPhysics.rubberBand(500f, limit)
        val rNeg = LiquidGlassPhysics.rubberBand(-50f, limit)

        assertTrue(rSmall > 0f && rSmall < rMed && rMed < rLarge)
        assertTrue("rubberBand must stay strictly below limit, got $rLarge", rLarge < limit)
        assertEquals(-rMed, rNeg, 1e-5f)
        assertEquals(0f, LiquidGlassPhysics.rubberBand(20f, 0f), 1e-5f)
    }

    @Test
    fun `smin smooth minimum merges below hard min only within k`() {
        val k = 20f
        val close = LiquidGlassPhysics.smin(10f, 12f, k)
        assertTrue("smin(10, 12, 20) should bridge smoothly below 10, got $close", close < 10f)

        val far = LiquidGlassPhysics.smin(10f, 50f, k)
        assertEquals(10f, far, 1e-5f)

        val zeroK = LiquidGlassPhysics.smin(10f, 12f, 0f)
        assertEquals(10f, zeroK, 1e-5f)
    }

    @Test
    fun `computePullTransform produces bounded translation and volume-conserving thinning`() {
        val smallPull = LiquidGlassPhysics.computePullTransform(
            dx = 60f,
            dy = 0f,
            widthPx = 48f,
            heightPx = 48f
        )
        assertTrue(smallPull.tx > 0f)
        assertEquals(0f, smallPull.ty, 1e-5f)
        assertTrue("Pull along X must stretch sx > 1", smallPull.sx > 1f)
        assertTrue("Transverse sqrt thinning must shrink sy < 1", smallPull.sy < 1f)

        val largePillPull = LiquidGlassPhysics.computePullTransform(
            dx = 300f,
            dy = 300f,
            widthPx = 320f,
            heightPx = 64f
        )
        assertTrue(abs(largePillPull.tx) < LiquidGlassPhysics.Pull.REACH_MAX + 0.01f)
        assertTrue(largePillPull.sx <= 1f + LiquidGlassPhysics.Pull.STRETCH_MAX + 0.01f)
    }

    @Test
    fun `GatherSweep paletteColor yields valid normalized RGB across t`() {
        listOf(0f, 0.25f, 0.5f, 0.75f, 1f).forEach { t ->
            val color = LiquidGlassPhysics.GatherSweep.paletteColor(t)
            assertTrue(color.red in 0f..1f)
            assertTrue(color.green in 0f..1f)
            assertTrue(color.blue in 0f..1f)
            assertEquals(1f, color.alpha, 1e-5f)
        }
    }

    @Test
    fun `TabBarMotionEngine handles press move velocity flex and release settling`() {
        val engine = TabBarMotionEngine(
            widthPx = 300f,
            heightPx = 56f,
            slotCenters = floatArrayOf(75f, 225f),
            slotWidths = floatArrayOf(130f, 130f),
            initialIndex = 0
        )

        assertTrue(engine.press(80f, 28f))
        var pressedFrame: TabBarMotionEngine.Frame? = null
        repeat(15) {
            pressedFrame = engine.step(1f / 60f)
        }
        assertTrue("Press should lift capsule lens", (pressedFrame?.lift ?: 0f) > 0.1f)

        engine.move(220f, 28f)
        var peakFlex = 1f
        repeat(20) {
            val f = engine.step(1f / 60f)
            if (f.lensFlexSx > peakFlex) peakFlex = f.lensFlexSx
            if (abs(f.lensFlexSx - 1f) > 0.001f) {
                assertEquals(225f, f.lensCenterX, 150f)
            }
        }
        assertEquals(1, pressedFrame?.let { engine.step(1f / 60f).overIndex } ?: 1)

        val chosen = engine.release(choose = true)
        assertEquals(1, chosen)

        lateinit var settled: TabBarMotionEngine.Frame
        repeat(180) {
            settled = engine.step(1f / 60f)
        }
        assertEquals(225f, settled.lensCenterX, 0.5f)
        assertEquals(0f, settled.lift, 0.05f)
        assertEquals(0f, settled.barX, 0.2f)
        assertEquals(0f, settled.barY, 0.2f)
    }

    @Test
    fun `TabBarMotionEngine programmatic select animates smoothly to new slot`() {
        val engine = TabBarMotionEngine(
            widthPx = 300f,
            heightPx = 56f,
            slotCenters = floatArrayOf(75f, 225f),
            slotWidths = floatArrayOf(120f, 150f),
            initialIndex = 0
        )
        engine.select(1)
        val mid = engine.step(1f / 60f)
        assertTrue(mid.moving)

        lateinit var end: TabBarMotionEngine.Frame
        repeat(180) {
            end = engine.step(1f / 60f)
        }
        assertEquals(225f, end.lensCenterX, 0.5f)
        assertEquals(150f, end.lensWidth, 0.5f)
    }
}
