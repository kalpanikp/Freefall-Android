package com.freefall.android.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.freefall.android.device.FreefallAccessibility
import com.freefall.android.device.LiveSession
import com.freefall.android.device.Prefs
import com.freefall.android.device.SessionLog
import android.widget.Toast
import com.freefall.android.device.StartLiveActivity
import com.freefall.android.device.State

/** Setup, the Live button, the conversation, and settings. Built in code: no layouts to drift. */
class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private val dp by lazy { resources.displayMetrics.density }
    private lateinit var status: TextView
    private lateinit var setup: LinearLayout
    private lateinit var liveBtn: Button
    private lateinit var timing: TextView
    private lateinit var feed: LinearLayout
    private lateinit var feedScroll: ScrollView
    private val update: () -> Unit = { render() }

    private val bg = Color.parseColor("#0D0E12")
    private val panel = Color.parseColor("#15171D")
    private val muted = Color.parseColor("#9097A6")
    private val accent = Color.parseColor("#8B7CF6")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(px(16), px(12), px(16), px(12))
        }
        // header
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(text("Freefall", 22f, Color.WHITE, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        status = text("Off", 13f, muted).apply { background = round(panel, 99f); setPadding(px(12), px(5), px(12), px(5)) }
        head.addView(status)
        root.addView(head)
        root.addView(text("Talk, it taps. Gemini Live watches your screen and works your apps while you talk.", 13f, muted).apply { setPadding(0, px(4), 0, px(10)) })

        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        setup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(setup)

        liveBtn = Button(this).apply {
            textSize = 17f; isAllCaps = false; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            background = round(accent, 18f)
            setOnClickListener {
                if (LiveSession.current != null) LiveSession.current?.end(null)
                else startActivity(Intent(this@MainActivity, StartLiveActivity::class.java))
            }
        }
        body.addView(liveBtn, LinearLayout.LayoutParams(-1, px(58)).apply { topMargin = px(8) })
        timing = text("", 12f, muted).apply { gravity = Gravity.CENTER; setPadding(0, px(6), 0, 0) }
        body.addView(timing)
        body.addView(text("Start: this button, the bubble, the Quick Settings tile or the accessibility button.  Stop: volume down twice.", 12f, muted).apply {
            gravity = Gravity.CENTER; setPadding(0, px(4), 0, px(8))
        })

        body.addView(Button(this).apply {
            text = "Share last session (for Claude)"; isAllCaps = false; setTextColor(Color.WHITE)
            background = round(panel, 14f)
            setOnClickListener {
                SessionLog.share(this@MainActivity)?.let { Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show() }
            }
        }, LinearLayout.LayoutParams(-1, px(48)).apply { topMargin = px(4) })
        body.addView(text("Every Live session is saved as text (what you said, what it did, errors, cost). Share sends the newest one; a copy also goes to Downloads/Freefall.", 12f, muted).apply {
            setPadding(0, px(4), 0, 0)
        })

        body.addView(section("Conversation"))
        feed = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(10), px(8), px(10), px(8)); background = round(panel, 14f) }
        feedScroll = ScrollView(this).apply { addView(feed) }
        body.addView(feedScroll, LinearLayout.LayoutParams(-1, px(260)))

        buildSettings(body)
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        State.listen(update)
        render()
    }

    override fun onPause() {
        State.unlisten(update)
        super.onPause()
    }

    // ------------------------------------------------------------ render
    private fun render() {
        val a11y = FreefallAccessibility.instance != null
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notif = Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val key = prefs.hasKey

        setup.removeAllViews()
        if (!(a11y && mic && notif && key)) {
            setup.addView(section("Set up (one time)"))
            if (!a11y) {
                setup.addView(step(
                    "1. Allow restricted settings",
                    "Android blocks accessibility for apps installed outside the Play Store until you allow it: App info → ⋮ (top right) → Allow restricted settings.",
                    "Open App info",
                ) { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) })
                setup.addView(step(
                    "2. Turn on Freefall",
                    "Accessibility → Freefall → On. This lets it see the screen and tap and type for you. It never reads password fields.",
                    "Open Accessibility",
                ) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
            }
            if (!mic) setup.addView(step("3. Microphone", "Live hears you while it's on, and only then.", "Allow") {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            })
            if (!notif) setup.addView(step("4. Notifications", "Shows that Live is on, with a Stop button.", "Allow") {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
            })
            if (!key) setup.addView(keyStep())
        }

        val on = LiveSession.current != null
        liveBtn.text = when {
            State.starting -> "Starting Live…"
            on -> "Stop Live"
            else -> "Start Live"
        }
        liveBtn.background = round(if (on) Color.parseColor("#EF4444") else accent, 18f)
        liveBtn.isEnabled = a11y && mic && key
        liveBtn.alpha = if (liveBtn.isEnabled) 1f else 0.4f
        status.text = State.status
        val cost = if (State.costUsd > 0) "This session ≈ ₹" + String.format(java.util.Locale.US, "%.2f", State.costUsd * prefs.usdInr) else ""
        val t = State.timingMs?.let { "First action $it ms after you finished talking" } ?: ""
        timing.text = listOf(t, cost).filter { it.isNotEmpty() }.joinToString("  ·  ")

        feed.removeAllViews()
        val items = synchronized(State.feed) { State.feed.toList() }
        if (items.isEmpty()) feed.addView(text("Try: “Open WhatsApp and message Mom I'm on my way”, “Find the cheapest flight to Goa on this page”, “Show me how to crop this photo”.", 13f, muted))
        for (m in items.takeLast(60)) feed.addView(bubble(m))
        feedScroll.post { feedScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun bubble(m: State.Msg): View {
        val (fg, bgc, gravity) = when (m.who) {
            "you" -> Triple(Color.WHITE, accent, Gravity.END)
            "agent" -> Triple(Color.WHITE, Color.parseColor("#232733"), Gravity.START)
            "action" -> Triple(muted, Color.TRANSPARENT, Gravity.START)
            "error" -> Triple(Color.parseColor("#FCA5A5"), Color.parseColor("#2A1416"), Gravity.START)
            else -> Triple(muted, Color.TRANSPARENT, Gravity.CENTER)
        }
        val t = text(m.text, if (m.who == "action") 12f else 14f, fg).apply {
            if (m.who == "action") typeface = Typeface.MONOSPACE
            alpha = if (m.partial) 0.65f else 1f
            background = round(bgc, 12f)
            setPadding(px(10), px(6), px(10), px(6))
        }
        return LinearLayout(this).apply {
            this.gravity = gravity
            setPadding(0, px(3), 0, px(3))
            addView(t, LinearLayout.LayoutParams(-2, -2).apply { width = ViewGroup.LayoutParams.WRAP_CONTENT })
        }
    }

    // ------------------------------------------------------------ settings
    private fun buildSettings(body: LinearLayout) {
        body.addView(section("Action speed"))
        val speeds = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btns = ArrayList<Button>()
        for (sp in listOf("deliberate", "balanced", "fast")) {
            val b = Button(this).apply {
                text = sp.replaceFirstChar { it.uppercase() }; isAllCaps = false; setTextColor(Color.WHITE)
                setOnClickListener { prefs.pace = sp; btns.forEach { it.background = round(if (it.tag == sp) accent else panel, 12f) } }
                tag = sp
                background = round(if (prefs.pace == sp) accent else panel, 12f)
            }
            btns.add(b)
            speeds.addView(b, LinearLayout.LayoutParams(0, px(44), 1f).apply { marginEnd = px(6) })
        }
        body.addView(speeds)
        body.addView(text("How fast it shows where it acts and types. Takes effect next time you start Live.", 12f, muted))

        body.addView(section("Auto-stop (saves your credit)"))
        val stops = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val sbtns = ArrayList<Button>()
        for ((label, m) in listOf("Off" to 0, "1 min" to 1, "2 min" to 2, "5 min" to 5)) {
            val b = Button(this).apply {
                text = label; isAllCaps = false; setTextColor(Color.WHITE); tag = m
                background = round(if (prefs.autoStopMin == m) accent else panel, 12f)
                setOnClickListener { prefs.autoStopMin = m; sbtns.forEach { it.background = round(if (it.tag == m) accent else panel, 12f) } }
            }
            sbtns.add(b)
            stops.addView(b, LinearLayout.LayoutParams(0, px(44), 1f).apply { marginEnd = px(6) })
        }
        body.addView(stops)
        body.addView(text("Live bills while it listens, even in silence (roughly ₹1–4 a minute). It stops by itself after this long without speech or actions.", 12f, muted))

        body.addView(section("Options"))
        body.addView(toggle("Speak replies out loud", prefs.speak) { prefs.speak = it })
        body.addView(toggle("Show the floating bubble", prefs.bubble) {
            prefs.bubble = it
            FreefallAccessibility.instance?.overlay?.showBubble(it)
        })

        body.addView(section("Custom instructions"))
        val ins = EditText(this).apply {
            setText(prefs.instructions); setTextColor(Color.WHITE); setHintTextColor(muted); textSize = 14f
            hint = "e.g. I use Chrome and WhatsApp. Reply in Hinglish. Never send anything without asking."
            minLines = 2; background = round(panel, 12f); setPadding(px(12), px(10), px(12), px(10))
            setOnFocusChangeListener { _, has -> if (!has) prefs.instructions = text.toString() }
        }
        body.addView(ins)

        body.addView(section("Models"))
        body.addView(field("Live model", prefs.liveModel) { prefs.liveModel = it })
        body.addView(field("Vision model (finding unlabeled buttons, checks)", prefs.visionModel) { prefs.visionModel = it })
        body.addView(Button(this).apply {
            text = "Change Google API key"; isAllCaps = false; setTextColor(Color.WHITE); background = round(panel, 12f)
            setOnClickListener { prefs.apiKey = ""; render() }
        }, LinearLayout.LayoutParams(-1, px(44)).apply { topMargin = px(10) })
        body.addView(text("Based on Freefall (MIT). Your screen and voice go only to Google's Gemini, only while Live is on. Nothing is recorded.", 11f, muted).apply { setPadding(0, px(16), 0, px(24)) })
    }

    private fun keyStep(): View {
        val box = card()
        box.addView(text("5. Your Google API key", 15f, Color.WHITE, bold = true))
        box.addView(text("From aistudio.google.com → Get API key. Stored encrypted in this phone's keystore.", 13f, muted))
        val input = EditText(this).apply {
            hint = "Paste your key"; setTextColor(Color.WHITE); setHintTextColor(muted)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(input)
        box.addView(Button(this).apply {
            text = "Save key"; isAllCaps = false; setTextColor(Color.WHITE); background = round(accent, 12f)
            setOnClickListener { if (input.text.isNotBlank()) { prefs.apiKey = input.text.toString(); render() } }
        })
        return box
    }

    private fun step(title: String, desc: String, action: String, go: () -> Unit): View {
        val box = card()
        box.addView(text(title, 15f, Color.WHITE, bold = true))
        box.addView(text(desc, 13f, muted).apply { setPadding(0, px(2), 0, px(8)) })
        box.addView(Button(this).apply {
            text = action; isAllCaps = false; setTextColor(Color.WHITE); background = round(accent, 12f)
            setOnClickListener { go() }
        }, LinearLayout.LayoutParams(-2, px(42)))
        return box
    }

    private fun toggle(label: String, value: Boolean, set: (Boolean) -> Unit) = Switch(this).apply {
        text = label; isChecked = value; setTextColor(Color.WHITE); textSize = 15f
        setPadding(0, px(8), 0, px(8))
        setOnCheckedChangeListener { _, v -> set(v) }
    }

    private fun field(label: String, value: String, save: (String) -> Unit): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, px(6), 0, 0) }
        box.addView(text(label, 12f, muted))
        box.addView(EditText(this).apply {
            setText(value); setTextColor(Color.WHITE); textSize = 14f; isSingleLine = true
            setOnFocusChangeListener { _, has -> if (!has) save(text.toString()) }
        })
        return box
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = round(panel, 14f)
        setPadding(px(14), px(12), px(14), px(12))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8) }
    }

    private fun section(t: String) = text(t.uppercase(), 12f, muted, bold = true).apply {
        letterSpacing = 0.06f; setPadding(0, px(18), 0, px(8))
    }

    private fun text(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun round(color: Int, r: Float) = GradientDrawable().apply { setColor(color); cornerRadius = r * dp }
    private fun px(v: Int) = (v * dp).toInt()
}
