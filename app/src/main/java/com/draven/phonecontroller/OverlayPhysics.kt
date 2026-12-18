package com.draven.phonecontroller

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin motion math for the floating overlay pill (no Android types), so it is unit-tested on the JVM.
 *
 * Coordinates are screen pixels of the pill's left edge unless noted. The overlay window itself uses
 * gravity END, so its x grows to the left: [leftToEndX] / [endXToLeft] convert between the two.
 */
object OverlayPhysics {

    /** A damped spring on one axis. [zeta] = 1 is critically damped, < 1 lightly damped (a whisper of overshoot). */
    class Spring(
        var value: Float,
        var velocity: Float = 0f,
        var target: Float = value,
        val omega: Float = 16f,
        val zeta: Float = 1f,
    ) {
        /** Advances the spring by [dt] seconds using the closed-form solution (stable at any frame length). */
        fun step(dt: Float) {
            if (dt <= 0f) return
            val (x, v) = advance(value, velocity, target, dt, omega, zeta)
            value = x; velocity = v
        }

        /** Settled: close to the target and barely moving. */
        fun settled(posEps: Float = 0.5f, velEps: Float = 8f) = abs(value - target) <= posEps && abs(velocity) <= velEps
    }

    /** Closed-form damped-spring step. Returns (position, velocity) after [dt] seconds. */
    fun advance(x0: Float, v0: Float, target: Float, dt: Float, omega: Float, zeta: Float): Pair<Float, Float> {
        val d = (x0 - target).toDouble()
        val v = v0.toDouble()
        val w = omega.toDouble()
        val t = dt.toDouble()
        val z = zeta.toDouble()
        return if (abs(z - 1.0) < 1e-4) {
            // critically damped: (A + B t) e^(-w t)
            val a = d
            val b = v + w * d
            val e = exp(-w * t)
            val x = (a + b * t) * e
            val vel = (b - w * (a + b * t)) * e
            (target + x).toFloat() to vel.toFloat()
        } else if (z < 1.0) {
            // underdamped
            val wd = w * sqrt(1 - z * z)
            val a = d
            val b = (v + z * w * d) / wd
            val e = exp(-z * w * t)
            val c = cos(wd * t); val s = sin(wd * t)
            val x = e * (a * c + b * s)
            val vel = e * ((b * wd - z * w * a) * c - (a * wd + z * w * b) * s)
            (target + x).toFloat() to vel.toFloat()
        } else {
            // overdamped
            val r = w * sqrt(z * z - 1)
            val r1 = -z * w + r
            val r2 = -z * w - r
            val c2 = (v - r1 * d) / (r2 - r1)
            val c1 = d - c2
            val e1 = exp(r1 * t); val e2 = exp(r2 * t)
            (target + c1 * e1 + c2 * e2).toFloat() to (c1 * r1 * e1 + c2 * r2 * e2).toFloat()
        }
    }

    fun clamp(v: Float, lo: Float, hi: Float): Float = if (hi < lo) lo else max(lo, min(hi, v))
    fun clamp(v: Int, lo: Int, hi: Int): Int = if (hi < lo) lo else max(lo, min(hi, v))

    /** Window x (gravity END, distance from the right edge) <-> left edge on screen. */
    fun endXToLeft(endX: Int, screenW: Int, width: Int) = screenW - endX - width
    fun leftToEndX(left: Int, screenW: Int, width: Int) = screenW - left - width

    /** Keeps the pill fully on screen while dragging (top margin respected, bottom clear of the nav bar). */
    fun clampDrag(left: Float, top: Float, screenW: Int, screenH: Int, width: Int, height: Int, margin: Int): Pair<Float, Float> =
        clamp(left, 0f, (screenW - width).toFloat().coerceAtLeast(0f)) to
            clamp(top, margin.toFloat(), (screenH - height - margin * 4).toFloat().coerceAtLeast(margin.toFloat()))

    /**
     * Where the pill's left edge should rest after a release. A flick (|vx| >= [flingMin]) throws it to the edge
     * in the flick's direction; otherwise it goes to the nearer edge, judged by where it would coast to.
     */
    fun snapTargetLeft(
        left: Float, vx: Float, screenW: Int, width: Int, margin: Int,
        flingMin: Float = 650f, lookaheadSec: Float = 0.12f,
    ): Int {
        val rightRest = (screenW - width - margin).coerceAtLeast(margin)
        val center = left + width / 2f
        val toRight = when {
            vx >= flingMin -> true
            vx <= -flingMin -> false
            else -> center + vx * lookaheadSec >= screenW / 2f
        }
        return if (toRight) rightRest else margin
    }

    /** Resting top after release: coast a little with the vertical flick, then stay on screen. */
    fun snapTargetTop(top: Float, vy: Float, screenH: Int, height: Int, margin: Int, lookaheadSec: Float = 0.10f): Int =
        clamp((top + vy * lookaheadSec).toInt(), margin, (screenH - height - margin * 4).coerceAtLeast(margin))

    /**
     * Starting velocity for the snap spring: keep the finger's momentum when it points at the target,
     * drop it when it points away, and cap it so a wild flick never slingshots.
     */
    fun snapStartVelocity(from: Float, target: Float, v: Float, maxSpeed: Float = 6000f): Float {
        val toward = target - from
        if (toward == 0f) return 0f
        val sameWay = (v > 0f) == (toward > 0f)
        return if (sameWay) clamp(v, -maxSpeed, maxSpeed) else 0f
    }

    /** Press feedback: 1.0 at rest, [pressed] (0.96) while held, springing back on release. */
    const val PRESSED_SCALE = 0.96f
}
