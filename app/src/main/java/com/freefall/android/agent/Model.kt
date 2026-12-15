package com.freefall.android.agent

/** Screen rectangle in physical pixels. */
data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    val cx get() = (left + right) / 2
    val cy get() = (top + bottom) / 2
    val area get() = width.toLong() * height.toLong()
    fun contains(x: Int, y: Int) = x in left until right && y in top until bottom
    fun intersects(o: Box) = left < o.right && o.left < right && top < o.bottom && o.top < bottom
}

/**
 * One on-screen element from the accessibility tree, flattened. Password
 * fields keep their frame and role but never their text.
 */
data class Node(
    val id: Int,
    val role: String, // button, field, text, image, check, switch, list, tab, link, view
    val text: String = "",
    val desc: String = "",
    val hint: String = "",
    val viewId: String = "", // resource id without the package ("search_src_text")
    val box: Box,
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val password: Boolean = false,
    val enabled: Boolean = true,
    val focused: Boolean = false,
    val checked: Boolean? = null,
    val pkg: String = "",
    /** Index in reading order (top to bottom, left to right). */
    val order: Int = 0,
) {
    /** What a person would call it. Never the text of a password field. */
    val label: String
        get() = listOf(text, desc, hint, viewId.replace('_', ' '))
            .firstOrNull { it.isNotBlank() }?.trim().orEmpty()
}

/** The screen as the agent knows it at one instant. */
data class Screen(
    val width: Int,
    val height: Int,
    val nodes: List<Node>,
    val pkg: String = "",
    val secure: Boolean = false, // the app blocks capture (FLAG_SECURE): frames are black
)

/** A target found on screen: where to act, and what it is. */
data class Found(
    val x: Int,
    val y: Int,
    val node: Node?,
    val how: String, // "tree" or "vision"
) {
    val label get() = node?.label ?: "that spot"
}

/** JPEG of the screen, already downscaled for the model. */
class Frame(val jpeg: ByteArray, val width: Int, val height: Int, val at: Long)
