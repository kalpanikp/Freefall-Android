package com.freefall.android.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A Gmail-like compose screen: the body already holds the signature. */
fun composeScreen(body: String = "\n\nThank you & Regards\nPrashant", subjectShown: Boolean = true) = Screen(
    1080, 2400,
    listOfNotNull(
        Node(0, "field", text = "padam@flow-avenue.com", hint = "To", viewId = "to", box = Box(40, 300, 1040, 400), clickable = true, editable = true, pkg = "com.google.android.gm"),
        if (subjectShown) Node(1, "field", hint = "Subject", viewId = "subject", box = Box(40, 420, 1040, 520), clickable = true, editable = true, pkg = "com.google.android.gm") else null,
        Node(2, "field", text = body, hint = "Compose email", viewId = "body", box = Box(40, 540, 1040, 1400), clickable = true, editable = true, focused = true, pkg = "com.google.android.gm"),
        Node(3, "button", desc = "Send", viewId = "send", box = Box(900, 100, 1040, 220), clickable = true, pkg = "com.google.android.gm"),
    ).mapIndexed { i, n -> n.copy(order = i) },
    pkg = "com.google.android.gm",
)

/** Records what the field would hold, and keeps the screen in step with it. */
class ComposeDevice(var body: String = "\n\nThank you & Regards\nPrashant") : Device {
    val log = ArrayList<String>()
    var opens = 0
    var screens = 0
    var subjectAfter = 0 // the Subject field appears after this many screen reads
    override fun screen(): Screen = composeScreen(body, subjectShown = ++screens > subjectAfter)
    override fun frame(): Frame? = null
    override fun tap(x: Int, y: Int, node: Node?, durationMs: Long): Boolean { log.add("tap ${node?.label}"); return true }
    override fun longPress(x: Int, y: Int, node: Node?) = true
    override fun doubleTap(x: Int, y: Int) = true
    override fun setText(node: Node?, text: String, append: Boolean): Boolean {
        if (node?.viewId == "body") body = if (append) body + text else text
        log.add("text ${node?.viewId}=${text.replace("\n", "|")}")
        return true
    }
    override fun focused(): Node? = screen().nodes.first { it.focused }
    override fun key(key: String) = true
    override fun scroll(dir: String, node: Node?, durationMs: Long) = true
    override fun swipe(dir: String, durationMs: Long) = true
    override fun openApp(name: String): String? { opens++; return null }
    override fun dial(number: String): String? = null
    override fun openLink(url: String): String? = null
    override fun awaitEditable(ms: Long): Node? = focused()
}

/** The bugs in the 16 Dec 2026 session log. */
class SessionBugsTest {
    private val msg = "Hi Padam, the QR code has been implemented from the backend. Please deploy it at Flow Brew and Dine."

    @Test fun namespaced_tool_names_work() {
        val d = ComposeDevice()
        val a = Agent(d, FakeUi(), null, Pace.FAST)
        assertTrue(a.run("default_api:say", JSONObject().put("text", "hi")).optBoolean("ok"))
        assertTrue(a.run("tools.act", JSONObject().put("lines", JSONArray().put("open \"Gmail\""))).optBoolean("ok"))
    }

    @Test fun a_repeated_open_runs_once() {
        val d = ComposeDevice()
        val a = Agent(d, FakeUi(), null, Pace.FAST)
        val r1 = a.act(listOf("open \"Instagram\""))
        val r2 = a.act(listOf("open \"Instagram\""))
        assertTrue(r1.optBoolean("ok") && r2.optBoolean("ok"))
        assertEquals(1, d.opens)
        assertTrue(r2.has("note"))
        a.act(listOf("open \"Chrome\""))
        assertEquals(2, d.opens)
    }

    @Test fun body_goes_above_the_signature() {
        val d = ComposeDevice()
        val a = Agent(d, FakeUi(), null, Pace.FAST)
        val r = a.act(listOf("type @\"Compose email\" \"$msg\" before \"Thank you\""))
        assertTrue(r.toString(), r.optBoolean("ok"))
        assertTrue(d.body, d.body.startsWith(msg))
        assertTrue(d.body, d.body.endsWith("Thank you & Regards\nPrashant"))
    }

    @Test fun the_same_text_is_never_typed_twice() {
        val d = ComposeDevice()
        val a = Agent(d, FakeUi(), null, Pace.FAST)
        a.act(listOf("type @\"Compose email\" \"$msg\" before \"Thank you\""))
        val once = d.body
        // What the log shows: the model typing the body again, and again.
        val r2 = a.act(listOf("tap @\"Thank you\"", "type \"$msg\""))
        val r3 = a.act(listOf("type @\"Compose email\" \"$msg\" before \"Thank you\""))
        assertEquals(once, d.body)
        assertTrue(r2.optBoolean("ok") && r2.has("notes"))
        assertTrue(r3.optBoolean("ok"))
    }

    @Test fun waits_for_a_field_that_is_still_appearing() {
        val d = ComposeDevice().apply { subjectAfter = 3 }
        val a = Agent(d, FakeUi(), null, Pace.FAST)
        assertTrue(a.act(listOf("tap @\"Subject\"")).optBoolean("ok"))
    }

    @Test fun a_missing_target_lists_what_is_there() {
        val d = ComposeDevice().apply { subjectAfter = 1000 }
        val a = Agent(d, FakeUi(), null, Pace.FAST).apply { findWaitMs = 300 }
        val r = a.act(listOf("tap @\"Subject\""))
        assertFalse(r.optBoolean("ok"))
        assertTrue(r.optString("error"), r.optString("error").contains("Visible:") && r.optString("error").contains("Send"))
    }

    @Test fun parses_before() {
        assertEquals(Line.Type("Hi", Ref(desc = "Body"), "Thank you"), Lines.parse("type @\"Body\" \"Hi\" before \"Thank you\""))
        assertEquals(Line.Type("Hi", null, "Thanks"), Lines.parse("type \"Hi\" above \"Thanks\""))
    }
}
