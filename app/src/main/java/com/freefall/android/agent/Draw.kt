package com.freefall.android.agent

/**
 * Drawing on the phone screen to show where (never acting):
 *
 *   circle @"target" ["label"]      box @"target" ["label"]
 *   arrow @"target" ["label"]       step 2 @"target" ["Tap here"]
 *   label @"target" "text"          answer "a written answer"
 *   clear
 *
 * Options anywhere: a color name (red, blue, green, yellow, purple, orange,
 * teal, pink, white) and `keep` (stays until cleared; otherwise ~6 s).
 */
data class DrawSpec(
    val shape: String,
    val target: Ref? = null,
    val text: String? = null,
    val k: Int? = null,
    val color: String? = null,
    val keep: Boolean = false,
)

/** A resolved drawing in screen pixels, for the overlay. */
data class Drawing(
    val shape: String,
    val box: Box? = null,
    val text: String? = null,
    val k: Int? = null,
    val color: String? = null,
    val keep: Boolean = false,
)

object DrawLines {
    val SHAPES = setOf("circle", "box", "highlight", "arrow", "step", "label", "answer", "clear", "point")
    val COLORS = setOf("red", "blue", "green", "yellow", "purple", "orange", "teal", "pink", "white")

    fun parse(raw: String): DrawSpec {
        val s = raw.trim()
        val sp = s.indexOfFirst { it.isWhitespace() }.let { if (it < 0) s.length else it }
        val verb = s.substring(0, sp).lowercase().let { if (it == "highlight") "box" else it }
        if (verb !in SHAPES) throw IllegalArgumentException("unknown draw shape $verb")
        val t = Tokens(s.substring(sp))
        var target: Ref? = null
        var text: String? = null
        var k: Int? = null
        var color: String? = null
        var keep = false
        while (true) {
            val r = t.ref()
            if (r != null) { target = r; continue }
            val q = t.quoted()
            if (q != null) { text = q; continue }
            val w = t.word() ?: break
            val lw = w.lowercase().removePrefix("color=")
            when {
                lw == "keep" -> keep = true
                lw in COLORS -> color = lw
                w.toIntOrNull() != null && verb == "step" && k == null -> k = w.toInt()
                w.toIntOrNull() != null -> {} // a radius or size: the overlay sizes to the target
                else -> throw IllegalArgumentException("unknown draw option $w")
            }
        }
        when (verb) {
            "clear" -> {}
            "answer" -> if (text.isNullOrBlank()) throw IllegalArgumentException("answer needs \"text\"")
            "label" -> if (target == null || text.isNullOrBlank()) throw IllegalArgumentException("label needs @\"target\" \"text\"")
            "step" -> if (target == null || k == null || k !in 1..99) throw IllegalArgumentException("step needs a number 1-99 and @\"target\"")
            else -> if (target == null) throw IllegalArgumentException("$verb needs @\"target\"")
        }
        if ((text?.length ?: 0) > 1500) throw IllegalArgumentException("text too long")
        return DrawSpec(if (verb == "point") "circle" else verb, target, text, k, color, keep)
    }
}

/**
 * Action speed (Skydive's Deliberate / Balanced / Fast): how visibly the
 * agent moves and types. It never changes what is done.
 */
enum class Pace(val showMs: Long, val tapMs: Long, val swipeMs: Long, val charsPerStep: Int, val stepMs: Long) {
    DELIBERATE(450, 90, 650, 1, 35),
    BALANCED(160, 60, 350, 6, 20),
    FAST(0, 40, 220, Int.MAX_VALUE, 0);

    /** Typing split into chunks with a delay between, capped at 2.5 s total. */
    fun chunks(text: String): Pair<List<String>, Long> {
        if (charsPerStep >= text.length || stepMs == 0L) return listOf(text) to 0L
        val parts = text.chunked(charsPerStep)
        val per = minOf(stepMs * charsPerStep, 2500L / parts.size)
        return parts to per
    }

    companion object {
        fun parse(s: String?) = entries.firstOrNull { it.name.equals(s, true) } ?: BALANCED
    }
}
