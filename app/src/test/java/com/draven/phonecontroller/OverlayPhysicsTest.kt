package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class OverlayPhysicsTest {
    private val w = 1080
    private val pillW = 360
    private val margin = 36

    @Test fun criticalSpringReachesTargetWithoutOvershoot() {
        var x = 0f; var v = 0f
        var maxX = 0f
        repeat(120) {
            val (nx, nv) = OverlayPhysics.advance(x, v, 100f, 1f / 60f, 15f, 1f)
            x = nx; v = nv; maxX = maxOf(maxX, x)
        }
        assertEquals(100f, x, 0.5f)
        assertTrue("critical damping must not overshoot, max=$maxX", maxX <= 100.01f)
    }

    @Test fun lightlyDampedSpringOvershootsOnlySlightlyAndSettles() {
        val s = OverlayPhysics.Spring(0f, 0f, 100f, omega = 15f, zeta = 0.82f)
        var maxX = 0f
        repeat(180) { s.step(1f / 60f); maxX = maxOf(maxX, s.value) }
        assertTrue(maxX > 100f)
        assertTrue("overshoot should stay under 3%, max=$maxX", maxX < 103f)
        assertTrue(s.settled())
    }

    @Test fun springIsStableWithLongFrames() {
        val s = OverlayPhysics.Spring(0f, 5000f, 300f, omega = 15f, zeta = 0.82f)
        repeat(20) { s.step(0.25f) }
        assertEquals(300f, s.value, 0.5f)
    }

    @Test fun flickMomentumCarriesTheSpring() {
        // Same start, with momentum toward the target it gets there sooner.
        val still = OverlayPhysics.Spring(0f, 0f, 400f, 15f, 1f)
        val flung = OverlayPhysics.Spring(0f, 2000f, 400f, 15f, 1f)
        repeat(6) { still.step(1f / 60f); flung.step(1f / 60f) }
        assertTrue(flung.value > still.value)
    }

    @Test fun releaseSnapsToNearerEdgeWhenSlow() {
        assertEquals(margin, OverlayPhysics.snapTargetLeft(60f, 0f, w, pillW, margin))
        assertEquals(w - pillW - margin, OverlayPhysics.snapTargetLeft(600f, 0f, w, pillW, margin))
    }

    @Test fun flickSendsPillToEdgeInFlickDirection() {
        // Near the left edge but flicked right -> goes right.
        assertEquals(w - pillW - margin, OverlayPhysics.snapTargetLeft(80f, 1800f, w, pillW, margin))
        // Near the right edge but flicked left -> goes left.
        assertEquals(margin, OverlayPhysics.snapTargetLeft(640f, -1800f, w, pillW, margin))
    }

    @Test fun slowDriftUsesLookahead() {
        // Just left of centre, drifting right slowly: coast crosses the middle -> right edge.
        assertEquals(w - pillW - margin, OverlayPhysics.snapTargetLeft(330f, 400f, w, pillW, margin, flingMin = 650f))
    }

    @Test fun snapStartVelocityKeepsOnlyMomentumTowardTarget() {
        assertEquals(1500f, OverlayPhysics.snapStartVelocity(100f, 600f, 1500f), 0f)
        assertEquals(0f, OverlayPhysics.snapStartVelocity(100f, 600f, -1500f), 0f)
        assertEquals(-900f, OverlayPhysics.snapStartVelocity(600f, 100f, -900f), 0f)
        assertEquals(6000f, OverlayPhysics.snapStartVelocity(100f, 600f, 20000f), 0f)
        assertEquals(0f, OverlayPhysics.snapStartVelocity(100f, 100f, 500f), 0f)
    }

    @Test fun dragIsClampedOnScreen() {
        val (l1, t1) = OverlayPhysics.clampDrag(-50f, -20f, w, 2340, pillW, 120, 12)
        assertEquals(0f, l1, 0f); assertEquals(12f, t1, 0f)
        val (l2, t2) = OverlayPhysics.clampDrag(5000f, 5000f, w, 2340, pillW, 120, 12)
        assertEquals((w - pillW).toFloat(), l2, 0f); assertEquals((2340 - 120 - 48).toFloat(), t2, 0f)
    }

    @Test fun verticalReleaseCoastsAndStaysOnScreen() {
        assertEquals(12, OverlayPhysics.snapTargetTop(40f, -3000f, 2340, 120, 12))
        assertEquals(2340 - 120 - 48, OverlayPhysics.snapTargetTop(2000f, 3000f, 2340, 120, 12))
        assertEquals(500, OverlayPhysics.snapTargetTop(500f, 0f, 2340, 120, 12))
    }

    @Test fun endGravityConversionRoundTrips() {
        for (left in listOf(0, 36, 300, 684)) {
            val endX = OverlayPhysics.leftToEndX(left, w, pillW)
            assertEquals(left, OverlayPhysics.endXToLeft(endX, w, pillW))
        }
        // resting on the right edge: window x equals the margin
        assertEquals(margin, OverlayPhysics.leftToEndX(w - pillW - margin, w, pillW))
    }

    @Test fun pressScaleSpringsBackToOne() {
        val s = OverlayPhysics.Spring(1f, 0f, OverlayPhysics.PRESSED_SCALE, omega = 40f, zeta = 1f)
        repeat(20) { s.step(1f / 60f) }
        assertEquals(0.96f, s.value, 0.002f)
        val r = OverlayPhysics.Spring(s.value, s.velocity, 1f, omega = 22f, zeta = 0.6f)
        var peak = 0f
        repeat(90) { r.step(1f / 60f); peak = maxOf(peak, r.value) }
        assertEquals(1f, r.value, 0.002f)
        assertTrue("light overshoot on release feels springy", peak > 1f)
        assertTrue(peak < 1.02f)
        assertFalse(abs(r.velocity) > 0.05f)
    }
}
