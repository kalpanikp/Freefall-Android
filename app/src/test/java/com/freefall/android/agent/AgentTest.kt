package com.freefall.android.agent

import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** A WhatsApp-like chat screen. */
fun chatScreen(text: String = "") = Screen(
    1080, 2400,
    listOf(
        Node(0, "button", desc = "Navigate up", box = Box(0, 100, 120, 220), clickable = true, pkg = "com.whatsapp"),
        Node(1, "text", text = "Mom", box = Box(140, 110, 600, 200), clickable = true, pkg = "com.whatsapp"),
        Node(2, "button", desc = "Video call", box = Box(800, 100, 920, 220), clickable = true, pkg = "com.whatsapp"),
        Node(3, "text", text = "See you at 8", box = Box(60, 900, 700, 980), pkg = "com.whatsapp"),
        Node(4, "field", text = text, hint = "Message", viewId = "entry", box = Box(40, 2200, 880, 2320), clickable = true, editable = true, focused = true, pkg = "com.whatsapp"),
        Node(5, "button", desc = "Send", viewId = "send", box = Box(900, 2200, 1040, 2320), clickable = true, pkg = "com.whatsapp"),
        Node(6, "field", hint = "Password", box = Box(40, 1500, 1040, 1600), editable = true, password = true, pkg = "com.whatsapp"),
    ).mapIndexed { i, n -> n.copy(order = i) },
    pkg = "com.whatsapp",
)

class FakeDevice(var screen: Screen = chatScreen()) : Device {
    val log = ArrayList<String>()
    var typed = ""
    override fun screen() = screen
    override fun frame(): Frame? = Frame(ByteArray(10), 768, 1706, System.currentTimeMillis())
    override fun tap(x: Int, y: Int, node: Node?, durationMs: Long): Boolean { log.add("tap ${node?.label ?: "$x,$y"}"); return true }
    override fun longPress(x: Int, y: Int, node: Node?): Boolean { log.add("long ${node?.label}"); return true }
    override fun doubleTap(x: Int, y: Int): Boolean { log.add("double $x,$y"); return true }
    override fun setText(node: Node?, text: String, append: Boolean): Boolean {
        if (node?.password == true) return false
        typed = if (append) typed + text else text
        log.add("text ${node?.label}=$typed")
        return true
    }
    override fun focused(): Node? = screen.nodes.firstOrNull { it.focused }
    override fun key(key: String): Boolean { log.add("key $key"); return true }
    override fun scroll(dir: String, node: Node?, durationMs: Long): Boolean { log.add("scroll $dir"); return true }
    override fun swipe(dir: String, durationMs: Long): Boolean { log.add("swipe $dir"); return true }
    override fun openApp(name: String): String? = if (name.equals("WhatsApp", true)) { log.add("open $name"); null } else "no app called \"$name\" is installed"
    override fun dial(number: String): String? { log.add("dial $number"); return null }
    override fun openLink(url: String): String? { log.add("link $url"); return null }
    override fun awaitEditable(ms: Long): Node? = focused()?.takeIf { it.editable }
}

class FakeUi(var answer: Boolean? = true) : Ui {
    val asked = ArrayList<String>()
    val drawings = ArrayList<Drawing>()
    val feedLog = ArrayList<String>()
    var timing: Long? = null
    override fun companion(x: Int, y: Int) {}
    override fun draw(d: Drawing) { drawings.add(d) }
    override fun say(text: String) {}
    override fun feed(who: String, text: String) { feedLog.add("$who: $text") }
    override fun status(s: String) {}
    override fun confirm(summary: String, timeoutMs: Long): Boolean? { asked.add(summary); return answer }
    override fun timing(ms: Long) { timing = ms }
}

class LinesTest {
    @Test fun parses_the_phone_grammar() {
        assertEquals(Line.Tap(Ref(desc = "Send button")), Lines.parse("tap @\"Send button\""))
        assertEquals(Line.Tap(Ref(desc = "x")), Lines.parse("click on @\"x\""))
        assertEquals(Line.Tap(Ref(ref = "t3"), long = true), Lines.parse("long-press @t3"))
        assertEquals(Line.Type("hi \"there\"", Ref(desc = "Message")), Lines.parse("type @\"Message\" \"hi \\\"there\\\"\""))
        assertEquals(Line.Press("enter"), Lines.parse("press return"))
        assertEquals(Line.Scroll("down", null), Lines.parse("scroll down"))
        assertEquals(Line.Open("Google Maps"), Lines.parse("open \"Google Maps\""))
        assertEquals(Line.Open("Spotify"), Lines.parse("open Spotify"))
        assertEquals(Line.Wait(300), Lines.parse("- wait 300"))
        assertEquals(Line.Dial("+919876543210"), Lines.parse("dial \"+91 98765 43210\""))
        assertEquals(Line.Link("https://wa.me/919876543210?text=Hi"), Lines.parse("link \"wa.me/919876543210?text=Hi\""))
        for (bad in listOf("dial \"12\"", "link \"upi://pay?pa=x\"", "link \"intent:#Intent;end\"", "link \"file:///sdcard/x\"")) {
            try { Lines.parse(bad); fail("accepted: $bad") } catch (_: IllegalArgumentException) {}
        }
    }

    @Test fun refuses_coordinates_and_junk() {
        for (bad in listOf("tap 100 200", "tap @x", "press ctrl+a", "wait 99999", "type @\"a\"", "rm -rf /", "scroll sideways", "type \"unterminated")) {
            try { Lines.parse(bad); fail("accepted: $bad") } catch (_: IllegalArgumentException) {}
        }
    }
}

class ResolverTest {
    private val s = chatScreen()

    @Test fun finds_by_label_role_and_ordinal() {
        assertEquals(5, Resolver.find("Send button", s)!!.node!!.id)
        assertEquals(4, Resolver.find("message field", s)!!.node!!.id)
        assertEquals(2, Resolver.find("video call", s)!!.node!!.id)
        assertEquals(1, Resolver.find("Mom", s)!!.node!!.id)
        assertEquals(0, Resolver.find("first button", s)!!.node!!.id)
        assertNull(Resolver.find("Settings gear", s))
    }
}

class SafetyTest {
    @Test fun asks_before_sending_and_never_types_passwords() {
        assertNotNull(Safety.tapNeedsConfirm(Found(0, 0, chatScreen().nodes[5], "tree")))
        assertNull(Safety.tapNeedsConfirm(Found(0, 0, chatScreen().nodes[1], "tree")))
        assertNotNull(Safety.enterNeedsConfirm(chatScreen().nodes[4]))
        assertNotNull(Safety.typeRefused(chatScreen().nodes[6]))
    }
}

class DrawTest {
    @Test fun parses_drawings() {
        assertEquals(DrawSpec("circle", Ref(desc = "Send"), "Tap here", color = "red", keep = true), DrawLines.parse("circle @\"Send\" \"Tap here\" red keep"))
        assertEquals(DrawSpec("step", Ref(desc = "Mom"), "First", k = 2), DrawLines.parse("step 2 @\"Mom\" \"First\""))
        assertEquals(DrawSpec("box", Ref(desc = "x")), DrawLines.parse("highlight @\"x\""))
        assertEquals("answer", DrawLines.parse("answer \"**Yes**\"").shape)
        for (bad in listOf("circle", "step @\"x\"", "label @\"x\"", "answer", "sparkle @\"x\"", "circle @\"x\" chartreuse")) {
            try { DrawLines.parse(bad); fail("accepted: $bad") } catch (_: IllegalArgumentException) {}
        }
    }

    @Test fun pace_types_everything_within_the_cap() {
        val text = "x".repeat(400)
        val (parts, gap) = Pace.DELIBERATE.chunks(text)
        assertEquals(text, parts.joinToString(""))
        assertTrue(gap * parts.size <= 2600)
        assertEquals(listOf(text) to 0L, Pace.FAST.chunks(text))
    }
}

class AgentTest {
    @Test fun types_into_the_field_then_asks_before_send() {
        val d = FakeDevice()
        val ui = FakeUi(answer = false)
        val a = Agent(d, ui, null, Pace.FAST)
        a.heard()
        val r = a.act(listOf("type @\"Message\" \"I'm on my way\"", "tap @\"Send\""))
        assertFalse(r.getBoolean("ok"))
        assertTrue(r.getString("error").contains("declined"))
        assertEquals("I'm on my way", d.typed)
        assertEquals(1, ui.asked.size)
        assertFalse(d.log.any { it.startsWith("tap Send") })
        assertNotNull(ui.timing)
        ui.answer = true
        assertTrue(a.act(listOf("tap @\"Send\"")).getBoolean("ok"))
        assertTrue(d.log.contains("tap Send"))
    }

    @Test fun no_answer_is_a_no_and_passwords_are_refused() {
        val d = FakeDevice()
        val a = Agent(d, FakeUi(answer = null), null, Pace.FAST)
        assertFalse(a.act(listOf("tap @\"Send\"")).getBoolean("ok"))
        val r = a.act(listOf("type @\"Password\" \"hunter2\""))
        assertFalse(r.getBoolean("ok"))
        assertTrue(r.getString("error").contains("password"))
        assertFalse(d.typed.contains("hunter2"))
    }

    @Test fun find_refs_open_apps_and_stop() {
        val d = FakeDevice()
        val a = Agent(d, FakeUi(), null, Pace.FAST)
        val f = a.find("video call")
        assertEquals("t1", f.getString("ref"))
        assertTrue(a.act(listOf("tap @t1", "open \"WhatsApp\"", "scroll down", "press back")).getBoolean("ok"))
        assertTrue(d.log.containsAll(listOf("tap Video call", "open WhatsApp", "scroll down", "key back")))
        assertFalse(a.act(listOf("open \"Nope\"")).getBoolean("ok"))
        a.stop()
        assertTrue(a.act(listOf("press home")).getString("error").contains("stopped"))
    }

    @Test fun draws_on_named_targets_never_on_passwords() {
        val ui = FakeUi()
        val a = Agent(FakeDevice(), ui, null, Pace.FAST)
        assertTrue(a.draw(listOf("circle @\"Send\" \"Tap here\"", "answer \"Yes\"")).getBoolean("ok"))
        assertEquals(Box(900, 2200, 1040, 2320), ui.drawings[0].box)
        assertFalse(a.draw(listOf("box @\"Password\"")).getBoolean("ok"))
    }
}

/** The whole loop against a fake Gemini Live server: setup, a tool call, the agent acts, the tool response goes back. */
class LiveLoopTest {
    @Test fun tool_call_round_trip_over_a_websocket() {
        val server = MockWebServer()
        val fromClient = LinkedBlockingQueue<JSONObject>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = JSONObject(text)
                fromClient.add(m)
                if (m.has("setup")) {
                    webSocket.send("""{"setupComplete":{}}""")
                    webSocket.send("""{"serverContent":{"inputTranscription":{"text":"open the chat with mom and say hi","finished":true}}}""")
                    webSocket.send("""{"toolCall":{"functionCalls":[{"id":"c1","name":"act","args":{"lines":["type @\"Message\" \"hi\""]}}]}}""")
                }
            }
        }))
        server.start()
        val device = FakeDevice()
        val ui = FakeUi()
        val agent = Agent(device, ui, null, Pace.FAST)
        val ready = CountDownLatch(1)
        val heard = ArrayList<String>()
        lateinit var live: GeminiLive
        live = GeminiLive(
            "k", "gemini-4-live", Prompt.system("Reply in Hinglish"),
            object : GeminiLive.Listener {
                override fun onReady() = ready.countDown()
                override fun onToolCall(id: String, name: String, args: JSONObject) {
                    agent.call(name, args) { live.sendToolResponse(id, name, it) }
                }
                override fun onToolCancel(ids: List<String>) {}
                override fun onUserActivity(active: Boolean) {}
                override fun onUserText(text: String, final: Boolean) { heard.add(text); if (final) agent.heard() }
                override fun onAgentText(text: String) {}
                override fun onAgentAudio(pcm24k: ByteArray) {}
                override fun onInterrupted() {}
                override fun onTurnComplete() {}
                override fun onClosed(error: String?) {}
            },
            baseUrl = server.url("/ws").toString().replace("http", "ws"),
            client = OkHttpClient(),
        )
        live.connect()
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        val setup = fromClient.poll(5, TimeUnit.SECONDS)!!.getJSONObject("setup")
        assertEquals("models/gemini-4-live", setup.getString("model"))
        assertTrue(setup.getJSONObject("systemInstruction").toString().contains("Hinglish"))
        val names = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        assertEquals(listOf("act", "find", "check", "say", "draw"), (0 until names.length()).map { names.getJSONObject(it).getString("name") })
        assertTrue(setup.has("sessionResumption") && setup.has("contextWindowCompression"))

        var resp: JSONObject? = null
        val deadline = System.currentTimeMillis() + 5000
        while (resp == null && System.currentTimeMillis() < deadline) {
            val m = fromClient.poll(200, TimeUnit.MILLISECONDS) ?: continue
            if (m.has("toolResponse")) resp = m
        }
        val fr = resp!!.getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
        assertEquals("c1", fr.getString("id"))
        assertTrue(fr.getJSONObject("response").getBoolean("ok"))
        assertEquals("hi", device.typed)
        assertEquals(listOf("open the chat with mom and say hi"), heard)
        assertNotNull(ui.timing)

        // Audio and frames go out as realtimeInput; frames at most one a second.
        live.sendAudio(ByteArray(3200))
        assertTrue(live.sendFrame(ByteArray(100), now = 10_000))
        assertFalse(live.sendFrame(ByteArray(100), now = 10_500))
        val kinds = ArrayList<String>()
        while (true) {
            val m = fromClient.poll(1, TimeUnit.SECONDS) ?: break
            m.optJSONObject("realtimeInput")?.keys()?.forEach { kinds.add(it) }
        }
        assertEquals(listOf("audio", "video"), kinds)
        live.close()
        agent.shutdown()
        // The socket may still be closing: a slow shutdown is not a failure.
        runCatching { server.shutdown() }
    }

    @Test fun server_messages_map_to_events() {
        val got = ArrayList<String>()
        val l = GeminiLive("k", "m", "s", object : GeminiLive.Listener {
            override fun onReady() { got.add("ready") }
            override fun onToolCall(id: String, name: String, args: JSONObject) { got.add("call $name ${args.optJSONArray("lines")}") }
            override fun onToolCancel(ids: List<String>) { got.add("cancel $ids") }
            override fun onUserActivity(active: Boolean) { got.add("activity $active") }
            override fun onUserText(text: String, final: Boolean) { got.add("you $text $final") }
            override fun onAgentText(text: String) { got.add("agent $text") }
            override fun onAgentAudio(pcm24k: ByteArray) { got.add("audio ${pcm24k.size}") }
            override fun onInterrupted() { got.add("interrupted") }
            override fun onTurnComplete() { got.add("done") }
            override fun onClosed(error: String?) { got.add("closed $error") }
        }, speak = true)
        l.handle("""{"setupComplete":{}}""")
        l.handle("""{"voiceActivity":{"type":"ACTIVITY_START"}}""")
        l.handle("""{"serverContent":{"modelTurn":{"parts":[{"thought":true,"text":"hmm"},{"inlineData":{"data":"AAAA"}}]},"outputTranscription":{"text":"Opening it"},"turnComplete":true}}""")
        l.handle("""{"toolCall":{"functionCalls":[{"id":"1","name":"act","args":{"lines":["press home"]}}]}}""")
        l.handle("""{"toolCallCancellation":{"ids":["1"]}}""")
        l.handle("""{"serverContent":{"interrupted":true}}""")
        assertEquals(
            listOf("ready", "activity true", "audio 3", "agent Opening it", "done", "call act [\"press home\"]", "cancel [1]", "interrupted"),
            got,
        )
    }
}

class CostTest {
    @Test fun bills_by_modality() {
        val meta = JSONObject("""{"promptTokensDetails":[{"modality":"AUDIO","tokenCount":1000000},{"modality":"IMAGE","tokenCount":1000000},{"modality":"TEXT","tokenCount":1000000}],
            "responseTokensDetails":[{"modality":"AUDIO","tokenCount":1000000}],"thoughtsTokenCount":0}""")
        assertEquals(3.0 + 1.0 + 0.75 + 12.0, Cost.usd(meta), 1e-9)
        assertEquals(4.5 / 1_000_000 * 10, Cost.usd(JSONObject("""{"responseTokenCount":10}""")), 1e-12)
    }
}

class DialTest {
    @Test fun dial_and_whatsapp_links() {
        val d = FakeDevice()
        val a = Agent(d, FakeUi(), null, Pace.FAST)
        assertTrue(a.act(listOf("dial \"9876543210\"", "link \"https://wa.me/919876543210\"")).getBoolean("ok"))
        assertEquals(listOf("dial 9876543210", "link https://wa.me/919876543210"), d.log)
    }
}

class VisionTest {
    @Test fun loose_json() {
        assertEquals(500, Vision.parseJsonLoose("```json\n{\"x\": 500}\n```").getInt("x"))
    }
}
