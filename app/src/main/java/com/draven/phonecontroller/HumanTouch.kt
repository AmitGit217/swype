package com.draven.phonecontroller

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp

/**
 * 0.3.11 "human touch": the small pure rules that make Swype feel like a person using the phone, not a
 * test robot checking boxes (Amit, S23+ feedback on 0.3.10: "the check of an action is robotic").
 *
 *  - Motion: easing and spring curves for the overlay, and a thumb-like curved swipe path.
 *  - Speech: short, varied cues and results ("On it.", "There you go.", "Listo.") instead of the same
 *    "Done." every time, failures said the way a friend would say them, and corporate filler removed
 *    from the model's replies ("Certainly!", "As an AI...").
 *
 * No Android types here, so every rule is unit-tested on the box (HumanTouchTest).
 */
object HumanTouch {
    /** How long the soft glow shows on a target before the tap, like a finger arriving (was a fixed 220 ms pause). */
    const val ACTION_LEAD_MS = 90L
    /** A real finger's tap lasts ~80-100 ms (was 60 ms). */
    const val TAP_MS = 85L
    /** Swipe stroke length: a relaxed flick, long enough to fling a list like a thumb does. */
    const val SWIPE_MS = 340L

    // ---------- motion curves ----------

    /** Smooth ease-in-out (cubic), 0..1 -> 0..1. */
    fun easeInOut(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return if (x < 0.5f) 4f * x * x * x else 1f - (-2f * x + 2f).let { it * it * it } / 2f
    }

    /** Ease-out (cubic): quick start, soft landing. */
    fun easeOut(t: Float): Float { val x = 1f - t.coerceIn(0f, 1f); return 1f - x * x * x }

    /**
     * Damped spring, 0..1 -> 0..~1.03..1: settles with one tiny, soft overshoot (like iOS springs).
     * Used for the target glow's scale-in and the ripple rings.
     */
    fun spring(t: Float, damping: Float = 6.5f, freq: Float = 1.15f): Float {
        val x = t.coerceIn(0f, 1f)
        if (x >= 1f) return 1f
        return 1f - exp(-damping * x) * cos(PI.toFloat() * freq * x)
    }

    /** A point on a quadratic Bezier: the curved, thumb-like swipe the ink trail follows. */
    fun quad(t: Float, x0: Float, y0: Float, cx: Float, cy: Float, x1: Float, y1: Float): Pair<Float, Float> {
        val u = 1f - t
        return (u * u * x0 + 2f * u * t * cx + t * t * x1) to (u * u * y0 + 2f * u * t * cy + t * t * y1)
    }

    /** A swipe: start, Bezier control point and end, in screen pixels. */
    data class Swipe(val x0: Float, val y0: Float, val cx: Float, val cy: Float, val x1: Float, val y1: Float) {
        fun at(t: Float) = quad(t, x0, y0, cx, cy, x1, y1)
    }

    /**
     * The swipe a right thumb makes inside [left, top, right, bottom]: it travels ~42% of the height, drifts a
     * little sideways and bows outwards in a soft arc, instead of a ruler-straight constant line down the middle.
     */
    fun swipe(down: Boolean, left: Float, top: Float, right: Float, bottom: Float): Swipe {
        val w = (right - left).coerceAtLeast(1f)
        val h = (bottom - top).coerceAtLeast(1f)
        val x = left + w * 0.56f
        val low = top + h * 0.71f
        val high = top + h * 0.29f
        val y0 = if (down) low else high
        val y1 = if (down) high else low
        val x1 = x - w * 0.04f               // the thumb pivots: the end drifts a little towards the palm
        val cx = x + w * 0.07f               // and bows outwards on the way
        val cy = (y0 + y1) / 2f
        return Swipe(x, y0, cx, cy, x1, y1)
    }

    // ---------- speech ----------

    private val ACK_EN = listOf("On it.", "Gotcha.", "Sure.", "Okay, one sec.", "Alright.", "You got it.")
    private val ACK_ES = listOf("Voy.", "Vale.", "Claro.", "Ahora mismo.", "Dame un segundo.", "Vale, voy.")
    private val DONE_EN = listOf("Done.", "There you go.", "All set.", "Okay, done.", "Here you go.", "That's it.")
    private val DONE_ES = listOf("Listo.", "Ya está.", "Hecho.", "Aquí lo tienes.", "Ya lo tienes.", "Todo listo.")

    /** Quick varied cue when a job that takes a moment starts, so there is no dead air. Never a checklist. */
    fun ack(lang: String, n: Int): String = pick(if (lang == "es") ACK_ES else ACK_EN, n)

    /** Varied short "done" (the same "Done." every time sounds like a machine). */
    fun done(lang: String, n: Int): String = pick(if (lang == "es") DONE_ES else DONE_EN, n)

    /** "Opening WhatsApp." said a few natural ways. */
    fun opening(app: String, lang: String, n: Int): String {
        val a = app.trim()
        val en = listOf("Opening " + a + ".", "Here's " + a + ".", "Sure, " + a + ".", "Okay, opening " + a + ".")
        val es = listOf("Abriendo " + a + ".", "Te abro " + a + ".", "Vale, " + a + ".", "Ahí va " + a + ".")
        return pick(if (lang == "es") es else en, n)
    }

    /** Should a job get a spoken cue up front? Only when it takes a moment: several steps, opening or searching. */
    fun wantsAck(steps: List<Step>): Boolean =
        steps.size > 1 || steps.any { it is Step.Open || it is Step.Search || it is Step.NeedsModel }

    private fun pick(options: List<String>, n: Int) = options[Math.floorMod(n, options.size)]

    /**
     * A runner result ("✗ Can't see \"Send\" on the screen", "■ Stopped") said like a person would say it.
     * Never reads symbols or log jargon aloud.
     */
    fun sayResult(result: String, lang: String, n: Int): String {
        val es = lang == "es"
        val r = result.replace(Regex("^[^\\p{L}\\p{N}]+"), "").trim()
        if (result.startsWith("✓") || r.isBlank()) return done(lang, n)
        if (result.startsWith("■")) return if (es) "Vale, paro." else "Okay, stopped."
        if (result.startsWith("✖")) return if (es) "Vale, no lo hago." else "Okay, I won't."
        Regex("Can't see \"(.+?)\"").find(r)?.let { m ->
            val what = m.groupValues[1]
            return if (es) "Mmm, no encuentro " + what + " en la pantalla." else "Hmm, I can't find " + what + " on the screen."
        }
        Regex("No app called \"(.+?)\"").find(r)?.let { m ->
            val app = m.groupValues[1]
            return if (es) "No encuentro ninguna app llamada " + app + "." else "I can't find an app called " + app + "."
        }
        Regex("\"(.+?)\" didn't come to the front").find(r)?.let { m ->
            val app = m.groupValues[1]
            return if (es) app + " no se abrió. ¿Lo intento otra vez?" else app + " didn't open. Want me to try again?"
        }
        if (r.startsWith("No text field")) return if (es) "No veo dónde escribir." else "I don't see anywhere to type."
        if (r.startsWith("Typed, but")) return if (es) "Lo escribí, pero no aparece. ¿Le echas un ojo?" else "I typed it, but it's not showing. Can you take a look?"
        if (r.startsWith("Nothing to scroll")) return if (es) "Aquí no hay nada que deslizar." else "There's nothing to scroll here."
        if (r.startsWith("Error") || r.contains("failed", ignoreCase = true)) return if (es) "Uy, algo falló. ¿Lo intento otra vez?" else "Oops, that didn't work. Want me to try again?"
        return r.take(160)
    }

    // ---------- the model's voice ----------

    private val ROBOTIC = listOf(
        Regex("^(certainly|absolutely)[!.,]\\s*", RegexOption.IGNORE_CASE),
        Regex("\\bas an ai( language model| assistant)?,?\\s*", RegexOption.IGNORE_CASE),
        Regex("\\bi am an ai( language model| assistant)?[.,]?\\s*", RegexOption.IGNORE_CASE),
        Regex("\\bi will now (perform|execute|proceed to)\\s*", RegexOption.IGNORE_CASE),
        Regex("\\b(action|task) (completed|performed|executed) successfully\\.?", RegexOption.IGNORE_CASE),
        Regex("\\bis there anything else i can (help|assist) you with( today)?\\??", RegexOption.IGNORE_CASE),
        Regex("\\bhow (can|may) i (assist|help) you( today)?\\??", RegexOption.IGNORE_CASE),
        Regex("\\bcomo (un )?(modelo de lenguaje|ia|inteligencia artificial),?\\s*", RegexOption.IGNORE_CASE),
        Regex("¿?en qué más puedo ayudarte\\??", RegexOption.IGNORE_CASE),
    )

    /** Strips corporate / robotic filler from a spoken reply. Keeps the text when nothing would be left. */
    fun humanize(text: String): String {
        var s = text.trim()
        for (r in ROBOTIC) s = s.replace(r, "")
        s = s.replace(Regex("\\s+"), " ").replace(Regex("\\s+([,.!?])"), "$1").trim().trimStart(',', ' ')
        if (s.isNotEmpty() && s[0].isLowerCase()) s = s[0].uppercaseChar() + s.substring(1)
        return s.ifBlank { text.trim() }
    }
}
