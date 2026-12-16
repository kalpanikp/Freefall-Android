package com.freefall.android.agent

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** What the agent needs from the phone (the accessibility service implements it). */
interface Device {
    fun screen(): Screen?
    fun frame(): Frame?
    fun tap(x: Int, y: Int, node: Node?, durationMs: Long): Boolean
    fun longPress(x: Int, y: Int, node: Node?): Boolean
    fun doubleTap(x: Int, y: Int): Boolean
    fun setText(node: Node?, text: String, append: Boolean): Boolean
    fun focused(): Node?
    fun key(key: String): Boolean
    fun scroll(dir: String, node: Node?, durationMs: Long): Boolean
    fun swipe(dir: String, durationMs: Long): Boolean
    fun openApp(name: String): String?
    /** Open the dialer with this number filled in (never places the call). */
    fun dial(number: String): String?
    fun openLink(url: String): String?
    /** Wait until a text field has input focus, up to `ms`. */
    fun awaitEditable(ms: Long): Node?
}

/** What the agent shows the person (the overlay and app UI implement it). */
interface Ui {
    fun companion(x: Int, y: Int)
    fun draw(d: Drawing)
    fun say(text: String)
    fun feed(who: String, text: String)
    fun status(s: String)
    /** Ask before a risky step. Blocks until answered; null = no answer in time (counts as no). */
    fun confirm(summary: String, timeoutMs: Long): Boolean?
    fun timing(ms: Long)
    /** A tool call and its result, for the session record. */
    fun record(kind: String, text: String) {}
}

/**
 * The live loop's hands: runs the model's tool calls on the phone through the
 * same rules as Freefall on the desktop (named targets, safety gate, confirm
 * before risky steps, never type passwords, stop at once).
 */
class Agent(
    private val device: Device,
    private val ui: Ui,
    private val vision: Vision?,
    var pace: Pace = Pace.BALANCED,
) {
    private val refs = HashMap<String, Found>()
    private var refN = 0
    private val stopped = AtomicBoolean(false)
    private val interrupted = AtomicBoolean(false)
    private val heardAt = AtomicLong(0)
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "freefall-agent").apply { isDaemon = true } }

    /** Stop everything now (volume-down twice, the Stop button). */
    fun stop() {
        stopped.set(true)
    }

    fun resume() {
        stopped.set(false)
    }

    /** The person touched the screen: the batch in progress ends, Live goes on. */
    fun interrupt() {
        interrupted.set(true)
    }

    val isStopped get() = stopped.get()

    /** The user stopped talking: the next action's delay is the number Skydive brags about. */
    fun heard() {
        heardAt.set(System.currentTimeMillis())
    }

    /** Run a tool call off the socket thread; reply with `answer`. */
    fun call(name: String, args: JSONObject, answer: (JSONObject) -> Unit) {
        worker.execute {
            ui.record("tool", "$name ${args}")
            val r = try {
                run(name, args)
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
            }
            ui.record("result", r.toString())
            // A failure is shown, not only told to the model.
            if (!r.optBoolean("ok", true) || (name == "find" && !r.optBoolean("found", true))) {
                val why = r.optString("error").ifBlank { if (name == "find") "couldn't find \"${args.optString("target")}\"" else "failed" }
                ui.feed("error", why)
                ui.say("⚠ $why")
            }
            answer(r)
        }
    }

    fun shutdown() {
        worker.shutdownNow()
    }

    fun run(name: String, args: JSONObject): JSONObject = when (name) {
        "act" -> act(strings(args.opt("lines")))
        "find" -> find(args.optString("target"))
        "check" -> check(args.optString("question"))
        "say" -> args.optString("text").let { ui.say(it); ui.feed("agent", it); JSONObject().put("ok", true) }
        "draw" -> draw(strings(args.opt("lines")))
        else -> JSONObject().put("ok", false).put("error", "unknown tool $name")
    }

    private fun strings(v: Any?): List<String> = when (v) {
        is JSONArray -> (0 until v.length()).map { v.optString(it) }.filter { it.isNotBlank() }
        is String -> v.lines().filter { it.isNotBlank() }
        else -> emptyList()
    }

    // ------------------------------------------------------------------ find
    private fun resolve(r: Ref, screen: Screen): Found? {
        r.ref?.let { return refs[it] }
        val desc = r.desc ?: return null
        Resolver.find(desc, screen)?.let { return it }
        // Not in the tree: look at the pixels.
        val v = vision ?: return null
        val f = device.frame() ?: return null
        val (fx, fy) = v.locate(f, desc) ?: return null
        val x = fx * screen.width / f.width
        val y = fy * screen.height / f.height
        // The node under that point, if any, so the safety gate sees its label.
        val under = screen.nodes.filter { it.box.contains(x, y) }.minByOrNull { it.box.area }
        return Found(x, y, under, "vision")
    }

    fun find(target: String): JSONObject {
        val screen = device.screen() ?: return JSONObject().put("found", false).put("error", "can't read the screen")
        val f = resolve(Ref(desc = target), screen) ?: return JSONObject().put("found", false)
        val id = "t${++refN}"
        refs[id] = f
        if (refs.size > 64) refs.remove("t${refN - 64}")
        return JSONObject().put("found", true).put("ref", id).put("label", f.label).put("how", f.how)
    }

    // ------------------------------------------------------------------ act
    fun act(lines: List<String>): JSONObject {
        if (lines.isEmpty()) return JSONObject().put("ok", false).put("error", "no lines")
        val done = JSONArray()
        interrupted.set(false)
        for (raw in lines.take(12)) {
            if (stopped.get()) return fail(done, "stopped by the user")
            if (interrupted.getAndSet(false)) return fail(done, "the user touched the screen and took over")
            val line = try { Lines.parse(raw) } catch (e: IllegalArgumentException) { return fail(done, "bad line '$raw': ${e.message}") }
            val err = step(line)
            if (err != null) return fail(done, "$raw: $err")
            done.put(raw)
            mark()
        }
        return JSONObject().put("ok", true).put("done", done)
    }

    private fun mark() {
        val t = heardAt.getAndSet(0)
        if (t > 0) ui.timing(System.currentTimeMillis() - t)
    }

    private fun fail(done: JSONArray, error: String) = JSONObject().put("ok", false).put("done", done).put("error", error)

    /** One line. Returns an error, or null when it ran. */
    fun step(line: Line): String? {
        ui.feed("action", describe(line))
        return when (line) {
            is Line.Tap -> {
                val screen = device.screen() ?: return "can't read the screen"
                val f = resolve(line.target, screen) ?: return "could not find ${line.target} on screen"
                show(f)
                Safety.tapNeedsConfirm(f)?.let { if (!ask(it)) return "the user declined: did not tap" }
                when {
                    line.long -> device.longPress(f.x, f.y, f.node)
                    line.double -> device.doubleTap(f.x, f.y)
                    else -> device.tap(f.x, f.y, f.node, pace.tapMs)
                }.ok("tap failed")
            }
            is Line.Type -> {
                var target: Node? = device.focused()
                if (line.into != null) {
                    val screen = device.screen() ?: return "can't read the screen"
                    val f = resolve(line.into, screen) ?: return "could not find ${line.into} on screen"
                    show(f)
                    Safety.typeRefused(f.node)?.let { return it }
                    if (f.node?.editable != true) {
                        device.tap(f.x, f.y, f.node, pace.tapMs)
                        // Focus and the keyboard arrive after the tap; slow apps take a moment.
                        target = device.awaitEditable(1500)
                    } else {
                        target = f.node
                    }
                } else if (target == null || !target.editable) {
                    target = device.awaitEditable(800)
                }
                Safety.typeRefused(target)?.let { return it }
                if (target == null || !target.editable) return "no text field is focused: tap the field first or use type @\"field\" \"text\" (for a phone number in the dialer use dial \"number\")"
                val (parts, gap) = pace.chunks(line.text)
                var append = line.into == null && target.text.isNotEmpty() && target.text != target.hint
                for ((i, p) in parts.withIndex()) {
                    if (stopped.get()) return "stopped by the user"
                    if (!device.setText(target, p, append)) return "could not type into ${target.label.ifBlank { "the field" }}"
                    append = true
                    if (gap > 0 && i < parts.size - 1) Thread.sleep(gap)
                }
                null
            }
            is Line.Clear -> {
                val screen = device.screen() ?: return "can't read the screen"
                val f = resolve(line.target, screen) ?: return "could not find ${line.target}"
                Safety.typeRefused(f.node)?.let { return it }
                device.setText(f.node, "", false).ok("could not clear it")
            }
            is Line.Press -> {
                if (line.key == "enter") Safety.enterNeedsConfirm(device.focused())?.let { if (!ask(it)) return "the user declined: did not press enter" }
                device.key(line.key).ok("could not press ${line.key}")
            }
            is Line.Scroll -> {
                val node = line.target?.let { r -> device.screen()?.let { resolve(r, it) }?.node }
                device.scroll(line.dir, node, pace.swipeMs).ok("could not scroll")
            }
            is Line.Swipe -> device.swipe(line.dir, pace.swipeMs).ok("could not swipe")
            is Line.Open -> device.openApp(line.app)
            is Line.Wait -> { Thread.sleep(line.ms); null }
            is Line.Dial -> device.dial(line.number)
            is Line.Link -> device.openLink(line.url)
        }
    }

    private fun Boolean.ok(err: String) = if (this) null else err

    private fun show(f: Found) {
        ui.companion(f.x, f.y)
        if (pace.showMs > 0) Thread.sleep(pace.showMs)
    }

    private fun ask(summary: String): Boolean {
        ui.status("Waiting for your OK")
        val a = ui.confirm(summary, 30_000)
        ui.feed("system", when (a) { true -> "Approved."; false -> "Denied."; null -> "No answer, so I didn't." })
        return a == true && !stopped.get()
    }

    private fun describe(l: Line) = when (l) {
        is Line.Tap -> (if (l.long) "long " else if (l.double) "double " else "tap ") + l.target
        is Line.Type -> "type " + (l.into?.let { "$it " } ?: "") + "\"" + l.text.take(40) + "\""
        is Line.Clear -> "clear ${l.target}"
        is Line.Press -> "press ${l.key}"
        is Line.Scroll -> "scroll ${l.dir}" + (l.target?.let { " $it" } ?: "")
        is Line.Swipe -> "swipe ${l.dir}"
        is Line.Open -> "open \"${l.app}\""
        is Line.Wait -> "wait ${l.ms}"
        is Line.Dial -> "dial ${l.number}"
        is Line.Link -> "link ${l.url.take(60)}"
    }

    // ------------------------------------------------------------------ check / draw
    fun check(q: String): JSONObject {
        val v = vision ?: return JSONObject().put("ok", false).put("error", "no verifier")
        Thread.sleep(250) // let the last action land on screen
        val f = device.frame() ?: return JSONObject().put("ok", false).put("error", "can't see the screen")
        val (a, why) = v.check(f, q)
        return JSONObject().put("answer", if (a) "yes" else "no").put("why", why)
    }

    fun draw(lines: List<String>): JSONObject {
        val drawn = JSONArray()
        for (raw in lines.take(12)) {
            val spec = try { DrawLines.parse(raw) } catch (e: IllegalArgumentException) {
                return JSONObject().put("ok", false).put("done", drawn).put("error", "bad draw '$raw': ${e.message}")
            }
            var box: Box? = null
            if (spec.target != null) {
                val screen = device.screen() ?: return JSONObject().put("ok", false).put("error", "can't read the screen")
                val f = resolve(spec.target, screen)
                    ?: return JSONObject().put("ok", false).put("done", drawn).put("error", "could not find ${spec.target}")
                if (f.node?.password == true) return JSONObject().put("ok", false).put("error", "never drawn over a password field")
                box = f.node?.box ?: Box(f.x - 40, f.y - 40, f.x + 40, f.y + 40)
            }
            ui.draw(Drawing(spec.shape, box, spec.text, spec.k, spec.color, spec.keep))
            if (spec.shape == "answer") ui.feed("agent", spec.text.orEmpty())
            drawn.put(raw)
            mark()
        }
        return JSONObject().put("ok", true).put("done", drawn)
    }
}
