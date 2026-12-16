package com.freefall.android.agent

/**
 * Finds a spoken target ("search field", "Send button", "second result") in
 * the accessibility tree. Cheapest first: exact label, then words and role,
 * then ordinals. When nothing on the tree fits (a game, a canvas, a web view
 * without labels), the agent falls back to vision (Vision.locate).
 */
object Resolver {
    private val ROLE_WORDS = mapOf(
        "field" to setOf("field"), "box" to setOf("field"), "input" to setOf("field"), "textbox" to setOf("field"),
        "bar" to setOf("field"), "searchbar" to setOf("field"),
        "button" to setOf("button"), "icon" to setOf("button", "image"), "link" to setOf("link", "text"),
        "checkbox" to setOf("check"), "switch" to setOf("switch"), "toggle" to setOf("switch", "check"),
        "tab" to setOf("tab"), "image" to setOf("image"), "photo" to setOf("image"), "picture" to setOf("image"),
        "result" to setOf("text", "view", "button", "link"), "item" to setOf("text", "view", "button"),
        "row" to setOf("view", "text"), "message" to setOf("text", "view"), "chat" to setOf("view", "text"),
    )
    private val HARD_ROLES = setOf(
        "field", "box", "input", "textbox", "bar", "searchbar", "button", "checkbox", "switch", "toggle", "tab",
    )
    private val ORDINALS = mapOf(
        "first" to 1, "1st" to 1, "second" to 2, "2nd" to 2, "third" to 3, "3rd" to 3, "fourth" to 4, "4th" to 4,
        "fifth" to 5, "5th" to 5, "sixth" to 6, "seventh" to 7, "eighth" to 8, "last" to -1, "top" to 1,
    )
    private val STOP = setOf("the", "a", "an", "on", "in", "of", "to", "at", "this", "that", "my", "for", "with", "and", "or")

    fun words(s: String): List<String> =
        s.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim().split(' ').filter { it.isNotEmpty() }

    fun find(desc: String, screen: Screen): Found? {
        val q = words(desc)
        if (q.isEmpty()) return null
        val ordinal = q.firstNotNullOfOrNull { ORDINALS[it] }
        val roles = q.flatMap { ROLE_WORDS[it] ?: emptySet() }.toSet()
        // "button", "field" name a kind of control; "message", "result", "icon"
        // also name what is in it, so they stay words to match too.
        val content = q.filter { it !in STOP && it !in ORDINALS && it !in HARD_ROLES }
        val visible = screen.nodes.filter {
            it.box.width > 2 && it.box.height > 2 && it.box.right > 0 && it.box.bottom > 0 &&
                it.box.left < screen.width && it.box.top < screen.height
        }

        // Ordinals over a role or a generic list: "second result", "first item".
        if (ordinal != null && content.isEmpty()) {
            val pool = visible.filter { n ->
                (roles.isEmpty() || n.role in roles) && (n.clickable || n.role == "field") && n.label.isNotBlank()
            }.sortedBy { it.order }
            val pick = if (ordinal == -1) pool.lastOrNull() else pool.getOrNull(ordinal - 1)
            return pick?.let { at(it) }
        }

        val scored = visible.mapNotNull { n -> score(n, q, content, roles)?.let { n to it } }
            .sortedWith(compareByDescending<Pair<Node, Double>> { it.second }.thenBy { it.first.order })
        if (scored.isEmpty()) return null
        if (ordinal != null && ordinal > 0) {
            val best = scored.first().second
            val tied = scored.filter { it.second >= best - 0.01 }.sortedBy { it.first.order }
            return tied.getOrNull(ordinal - 1)?.let { at(it.first) } ?: at(scored.first().first)
        }
        return at(scored.first().first)
    }

    private fun score(n: Node, q: List<String>, content: List<String>, roles: Set<String>): Double? {
        val label = listOf(n.text, n.desc, n.hint, n.viewId.replace('_', ' ')).joinToString(" ")
        val lw = words(label)
        if (lw.isEmpty() && roles.isEmpty()) return null
        var s = 0.0
        val phrase = content.joinToString(" ")
        val full = words(n.label).joinToString(" ")
        if (phrase.isNotEmpty() && full == phrase) s += 10.0
        else if (phrase.isNotEmpty() && lw.joinToString(" ").contains(phrase)) s += 6.0
        if (content.isNotEmpty()) {
            val hit = content.count { w -> lw.any { it == w || (w.length >= 4 && it.startsWith(w)) || (it.length >= 4 && w.startsWith(it)) } }
            if (hit == 0) return null
            s += 4.0 * hit / content.size
        }
        if (roles.isNotEmpty()) {
            if (n.role in roles) s += 3.0 else if (content.isEmpty()) return null else s -= 1.0
        }
        if (n.clickable || n.editable) s += 1.0
        if (!n.enabled) s -= 2.0
        // Prefer the control itself over a big container that merely contains the words.
        if (n.box.area > 0) s -= minOf(1.5, n.box.area / 2_000_000.0)
        return s
    }

    private fun at(n: Node) = Found(n.box.cx, n.box.cy, n, "tree")
}

/**
 * The safety gate. Freefall asks before anything that sends, pays, deletes
 * or posts, and never types into a password field.
 */
object Safety {
    private val RISKY = listOf(
        "send", "pay", "buy", "purchase", "order", "checkout", "place order", "book now", "confirm", "transfer",
        "delete", "remove", "discard", "erase", "uninstall", "unsubscribe", "post", "publish", "share", "tweet",
        "reply all", "submit", "sign out", "log out", "factory reset", "call", "dial", "accept", "approve",
    )
    private val SAFE_CONTEXT = listOf("search", "cancel", "back", "close", "not now", "skip")

    /** Why tapping this needs the person's OK, or null when it doesn't. */
    fun tapNeedsConfirm(found: Found): String? {
        val label = found.node?.label?.lowercase() ?: return null
        if (SAFE_CONTEXT.any { label == it }) return null
        val hit = RISKY.firstOrNull { w -> Regex("\\b${Regex.escape(w)}\\b").containsMatchIn(label) } ?: return null
        return "Tap \"${found.node.label.take(60)}\"" + when (hit) {
            "send", "reply all", "post", "publish", "tweet", "share" -> " (sends or posts)"
            "pay", "buy", "purchase", "order", "checkout", "place order", "book now", "transfer" -> " (spends money)"
            "delete", "remove", "discard", "erase", "uninstall", "factory reset" -> " (deletes)"
            "call", "dial" -> " (places a call)"
            else -> ""
        }
    }

    /** Typing a newline into a chat field sends it; pressing enter there too. */
    fun enterNeedsConfirm(focused: Node?): String? {
        val l = (focused?.label ?: "").lowercase()
        val pkg = focused?.pkg.orEmpty()
        val chat = listOf("message", "reply", "comment", "chat", "tweet", "post").any { it in l } ||
            listOf("whatsapp", "telegram", "messaging", "instagram", "slack", "gm", "discord", "signal").any { it in pkg }
        return if (chat) "Press enter in \"${focused?.label?.take(40) ?: "the message field"}\" (may send it)" else null
    }

    fun typeRefused(target: Node?): String? =
        if (target?.password == true) "That's a password field. Freefall never types passwords: please type it yourself." else null
}
