package com.freefall.android.agent

/**
 * Freefall's command lines, for a phone. The live model never writes pixel
 * coordinates: it names targets (@"Search field", @"second result") or uses
 * a ref from find (@t1), and the resolver finds them.
 *
 *   tap @"target"            long @"target"        double @"target"
 *   type "text"              type @"field" "text"  clear @"field"
 *   type @"field" "text" before "Thank you"   (inserts above existing text, e.g. a signature)
 *   press back|home|recents|enter|notifications|quick
 *   scroll up|down|left|right [@"target"]
 *   swipe up|down|left|right
 *   open "App name"          wait 300
 *   dial "+91 98xxxxxxxx"     (opens the dialer with the number; never calls)
 *   link "https://wa.me/9198xxxxxxxx"   (opens a web, WhatsApp, maps or mail link)
 */
sealed class Line {
    data class Tap(val target: Ref, val long: Boolean = false, val double: Boolean = false) : Line()
    /** `before`: put the text in front of this existing text in the field (an email signature). */
    data class Type(val text: String, val into: Ref? = null, val before: String? = null) : Line()
    data class Clear(val target: Ref) : Line()
    data class Press(val key: String) : Line()
    data class Scroll(val dir: String, val target: Ref?) : Line()
    data class Swipe(val dir: String) : Line()
    data class Open(val app: String) : Line()
    data class Wait(val ms: Long) : Line()
    data class Dial(val number: String) : Line()
    data class Link(val url: String) : Line()
}

/** @"description" or @t3 (a ref from find). */
data class Ref(val desc: String? = null, val ref: String? = null) {
    override fun toString() = desc?.let { "\"$it\"" } ?: "@$ref"
}

object Lines {
    val KEYS = setOf("back", "home", "recents", "enter", "notifications", "quick", "search")
    val DIRS = setOf("up", "down", "left", "right")
    const val MAX_TEXT = 2000
    const val MAX_WAIT = 5000L

    private val VERB_ALIASES = mapOf(
        "click" to "tap", "press_on" to "tap", "touch" to "tap",
        "longpress" to "long", "long-press" to "long", "hold" to "long",
        "doubletap" to "double", "double-tap" to "double",
        "launch" to "open", "start" to "open",
    )

    fun parse(raw: String): Line {
        var s = raw.trim().removePrefix("- ").removePrefix("* ").trim().trim('`')
        if (s.isEmpty()) throw IllegalArgumentException("empty line")
        val verbEnd = s.indexOfFirst { it.isWhitespace() }.let { if (it < 0) s.length else it }
        val verb = s.substring(0, verbEnd).lowercase().let { VERB_ALIASES[it] ?: it }
        s = s.substring(verbEnd).trim()
        val toks = Tokens(s)
        return when (verb) {
            "tap", "long", "double" -> {
                if (verb == "tap" && toks.peekWord()?.lowercase() == "on") toks.word()
                val r = toks.ref() ?: throw IllegalArgumentException("$verb needs @\"target\"")
                toks.end()
                Line.Tap(r, long = verb == "long", double = verb == "double")
            }
            "type" -> {
                val into = toks.ref()
                val text = toks.quoted() ?: throw IllegalArgumentException("type needs \"text\"")
                var before: String? = null
                if ((toks.peekWord()?.lowercase() ?: "") in setOf("before", "above")) {
                    toks.word()
                    before = toks.quoted()?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw IllegalArgumentException("before needs \"existing text\"")
                }
                toks.end()
                if (text.length > MAX_TEXT) throw IllegalArgumentException("text too long")
                Line.Type(text, into, before)
            }
            "clear" -> Line.Clear(toks.ref() ?: throw IllegalArgumentException("clear needs @\"field\"")).also { toks.end() }
            "press", "key" -> {
                val k = (toks.word() ?: throw IllegalArgumentException("press needs a key")).lowercase()
                    .let { mapOf("return" to "enter", "go" to "enter", "submit" to "enter", "overview" to "recents")[it] ?: it }
                if (k !in KEYS) throw IllegalArgumentException("unknown key $k (phone keys: ${KEYS.joinToString()})")
                toks.end()
                Line.Press(k)
            }
            "scroll" -> {
                val d = (toks.word() ?: "down").lowercase()
                if (d !in DIRS) throw IllegalArgumentException("scroll up, down, left or right")
                val r = toks.ref()
                toks.end()
                Line.Scroll(d, r)
            }
            "swipe" -> {
                val d = (toks.word() ?: throw IllegalArgumentException("swipe needs a direction")).lowercase()
                if (d !in DIRS) throw IllegalArgumentException("swipe up, down, left or right")
                toks.end()
                Line.Swipe(d)
            }
            "open" -> {
                val app = toks.quoted() ?: toks.rest().trim().takeIf { it.isNotEmpty() }
                    ?: throw IllegalArgumentException("open needs an app name")
                Line.Open(app)
            }
            "dial", "call" -> {
                val n = (toks.quoted() ?: toks.rest()).trim()
                val digits = n.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
                if (digits.count { it.isDigit() } !in 3..15) throw IllegalArgumentException("dial needs a phone number")
                Line.Dial(digits)
            }
            "link", "url", "visit" -> {
                val u = (toks.quoted() ?: toks.rest()).trim()
                Line.Link(Links.check(u))
            }
            "wait" -> {
                val ms = toks.word()?.toLongOrNull() ?: throw IllegalArgumentException("wait needs milliseconds")
                if (ms !in 0..MAX_WAIT) throw IllegalArgumentException("wait 0..$MAX_WAIT")
                Line.Wait(ms)
            }
            else -> throw IllegalArgumentException("unknown command $verb (use tap, long, double, type, clear, press, scroll, swipe, open, dial, link, wait)")
        }
    }
}

/** Tiny tokenizer for one line: words, "quoted strings" and @refs. */
class Tokens(private val s: String) {
    private var i = 0

    private fun skip() {
        while (i < s.length && (s[i].isWhitespace() || s[i] == ',')) i++
    }

    fun peekWord(): String? {
        val save = i
        val w = word()
        i = save
        return w
    }

    fun word(): String? {
        skip()
        if (i >= s.length || s[i] == '"' || s[i] == '@') return null
        val start = i
        while (i < s.length && !s[i].isWhitespace() && s[i] != ',') i++
        return s.substring(start, i)
    }

    fun quoted(): String? {
        skip()
        if (i >= s.length || s[i] != '"' && s[i] != '“') return null
        i++
        val b = StringBuilder()
        while (i < s.length) {
            val c = s[i++]
            when {
                c == '\\' && i < s.length -> b.append(when (val n = s[i++]) { 'n' -> '\n'; 't' -> '\t'; else -> n })
                c == '"' || c == '”' -> return b.toString()
                else -> b.append(c)
            }
        }
        throw IllegalArgumentException("unterminated quote")
    }

    fun ref(): Ref? {
        skip()
        if (i >= s.length || s[i] != '@') return null
        i++
        if (i < s.length && (s[i] == '"' || s[i] == '“')) {
            val d = quoted()!!.trim()
            if (d.isEmpty()) throw IllegalArgumentException("empty target")
            return Ref(desc = d)
        }
        val start = i
        while (i < s.length && (s[i].isLetterOrDigit())) i++
        val r = s.substring(start, i)
        if (!Regex("t\\d+").matches(r)) throw IllegalArgumentException("use @\"description\" or a find ref like @t1")
        return Ref(ref = r)
    }

    fun rest(): String {
        val r = s.substring(i)
        i = s.length
        return r
    }

    fun end() {
        skip()
        if (i < s.length) throw IllegalArgumentException("unexpected \"${s.substring(i)}\"")
    }
}

/** Which links `link` may open: web pages and the usual app links, nothing that runs or installs. */
object Links {
    private val OK = listOf("https://", "http://", "whatsapp://", "tel:", "mailto:", "geo:", "sms:", "smsto:", "upi://")

    fun check(raw: String): String {
        var u = raw.trim().trim('"')
        if (u.isEmpty()) throw IllegalArgumentException("link needs a URL")
        if (!u.contains("://") && !u.contains(":")) u = "https://$u"
        if (u.startsWith("upi://", true)) throw IllegalArgumentException("payment links are not opened; ask the user to pay themselves")
        if (OK.none { u.startsWith(it, ignoreCase = true) }) throw IllegalArgumentException("only web, WhatsApp, phone, mail, SMS and map links")
        if (u.length > 2000) throw IllegalArgumentException("link too long")
        return u
    }
}
