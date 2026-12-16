package com.freefall.android.device

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import com.freefall.android.agent.Agent
import com.freefall.android.agent.Drawing
import com.freefall.android.agent.GeminiLive
import com.freefall.android.agent.Pace
import com.freefall.android.agent.Prompt
import com.freefall.android.agent.Ui
import com.freefall.android.agent.Vision
import org.json.JSONObject

/**
 * One Live session: the microphone and the screen stream into Gemini Live,
 * which acts through the agent while you talk. Ended by the bubble, the
 * notification's Stop, volume-down twice, or an error.
 */
class LiveSession private constructor(private val ctx: Context, private val a11y: FreefallAccessibility) : GeminiLive.Listener, Ui {
    private val prefs = Prefs(ctx)
    private val overlay = a11y.overlay
    private val agent = Agent(a11y, this, Vision(prefs.apiKey, prefs.visionModel), Pace.parse(prefs.pace))
    private val live = GeminiLive(prefs.apiKey, prefs.liveModel, Prompt.system(prefs.instructions), this, speak = prefs.speak)
    @Volatile private var running = true
    private var mic: Thread? = null
    private var frames: Thread? = null
    private var track: AudioTrack? = null
    private val userBuf = StringBuilder()
    private val agentBuf = StringBuilder()
    private val accent = Color.parseColor("#8B7CF6")
    private val log = SessionLog(ctx)
    @Volatile private var lastActive = System.currentTimeMillis()
    private var watchdog: Thread? = null
    private val inr get() = prefs.usdInr.toDouble()

    private fun active() { lastActive = System.currentTimeMillis() }

    private fun rupees(usd: Double) = "₹" + String.format(java.util.Locale.US, "%.2f", usd * inr)

    private fun begin() {
        State.starting = true
        State.error = null
        State.status = "Starting Live…"
        State.changed()
        overlay.status("Starting Live…", accent)
        State.costUsd = 0.0
        log.line("system", "Live starting with ${prefs.liveModel}, action speed ${prefs.pace}, auto-stop ${prefs.autoStopMin} min")
        if (prefs.instructions.isNotBlank()) log.line("system", "Custom instructions: ${prefs.instructions}")
        live.connect()
    }

    /** End the session. `error` is shown when it ended on its own. */
    fun end(error: String?) {
        if (!running) return
        running = false
        current = null
        agent.stop()
        agent.shutdown()
        live.close()
        mic?.interrupt()
        frames?.interrupt()
        track?.runCatching { stop(); release() }
        overlay.live(false)
        overlay.dismissConfirm()
        overlay.status(if (error != null) "Live stopped" else "", Color.parseColor("#EF4444"), 2500)
        State.live = false
        State.starting = false
        State.status = "Off"
        State.error = error
        if (error != null) State.add("error", error) else State.add("system", "Live ended.")
        log.line(if (error != null) "error" else "system", (error ?: "Live ended") + ". Session cost ≈ ${rupees(State.costUsd)} (\$${String.format(java.util.Locale.US, "%.4f", State.costUsd)})")
        watchdog?.interrupt()
        LiveService.stop(ctx)
    }

    /** Volume down twice, a long press on the bubble, Stop: everything stops now. */
    fun stopEverything() {
        agent.stop()
        overlay.clearDrawings()
        State.add("system", "Stopped. Nothing else will run.")
        end(null)
    }

    /** The person touched the screen while it acted: they take over. */
    fun userTouched() {
        agent.interrupt()
    }

    // ------------------------------------------------------------ Gemini Live
    override fun onReady() {
        if (!running) return
        State.live = true
        State.starting = false
        State.status = "Listening"
        State.add("system", "Live: just talk. Volume down twice to stop.")
        overlay.live(true)
        overlay.status("Listening…", Color.parseColor("#EF4444"), 2500)
        if (mic == null) startMic()
        if (frames == null) startFrames()
        if (watchdog == null) startWatchdog()
        log.line("system", "Live is on")
        if (prefs.speak) startSpeaker()
    }

    override fun onToolCall(id: String, name: String, args: JSONObject) {
        active()
        State.status = "Working"
        State.changed()
        agent.call(name, args) { r ->
            if (running) live.sendToolResponse(id, name, r)
            State.status = if (running) "Listening" else "Off"
            State.changed()
        }
    }

    override fun onToolCancel(ids: List<String>) {}

    override fun onUserActivity(active: Boolean) {
        active()
        if (active) {
            track?.runCatching { pause(); flush(); play() }
            agent.resume()
        } else {
            agent.heard()
        }
    }

    override fun onUserText(text: String, final: Boolean) {
        active()
        userBuf.append(text)
        State.add("you", userBuf.toString().trim(), partial = !final)
        if (final) {
            log.line("you", userBuf.toString().trim())
            userBuf.setLength(0)
            agent.heard()
        }
    }

    override fun onAgentText(text: String) {
        agentBuf.append(text)
        State.add("agent", agentBuf.toString().trim(), partial = true)
    }

    override fun onAgentAudio(pcm24k: ByteArray) {
        track?.write(pcm24k, 0, pcm24k.size)
    }

    override fun onInterrupted() {
        track?.runCatching { pause(); flush(); play() }
    }

    override fun onTurnComplete() {
        if (userBuf.isNotEmpty()) {
            State.add("you", userBuf.toString().trim())
            log.line("you", userBuf.toString().trim())
            userBuf.setLength(0)
        }
        if (agentBuf.isNotEmpty()) {
            val t = agentBuf.toString().trim()
            State.add("agent", t)
            log.line("freefall", t)
            overlay.status(t, Color.parseColor("#E5E7EB"), 8000)
            agentBuf.setLength(0)
        }
        State.status = "Listening"
        State.changed()
    }

    override fun onClosed(error: String?) = end(error)

    override fun onUsage(usd: Double) {
        State.costUsd += usd
        overlay.liveLabel("Live · ${rupees(State.costUsd)} · Volume down twice to stop")
        State.changed()
    }

    /** Stops Live after a few silent minutes, so a forgotten session can't drain the credit. */
    private fun startWatchdog() {
        val limit = prefs.autoStopMin
        if (limit <= 0) return
        watchdog = Thread({
            try {
                while (running) {
                    Thread.sleep(5000)
                    if (System.currentTimeMillis() - lastActive > limit * 60_000L) {
                        State.add("system", "No speech for $limit min, so Live stopped to save your credit.")
                        end(null)
                    }
                }
            } catch (_: InterruptedException) {
            }
        }, "freefall-watchdog").apply { isDaemon = true; start() }
    }

    // ------------------------------------------------------------ streams
    @SuppressLint("MissingPermission") // checked before the session starts
    private fun startMic() {
        mic = Thread({
            val rate = 16_000
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val src = if (prefs.speak) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION
            val rec = try {
                AudioRecord(src, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 6400) * 2)
            } catch (e: Exception) {
                end("Microphone: ${e.message}")
                return@Thread
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                end("Microphone is not available")
                return@Thread
            }
            val buf = ByteArray(3200) // 100 ms
            rec.startRecording()
            try {
                while (running && !Thread.currentThread().isInterrupted) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) live.sendAudio(buf.copyOf(n))
                }
            } finally {
                rec.stop()
                rec.release()
            }
        }, "freefall-mic").apply { start() }
    }

    /** One screenshot a second: Gemini Live's video rate. */
    private fun startFrames() {
        frames = Thread({
            try {
                while (running) {
                    val t0 = System.currentTimeMillis()
                    a11y.capture()?.let { live.sendFrame(it.jpeg) }
                    Thread.sleep((1000 - (System.currentTimeMillis() - t0)).coerceAtLeast(50))
                }
            } catch (_: InterruptedException) {
            }
        }, "freefall-frames").apply { start() }
    }

    private fun startSpeaker() {
        val rate = 24_000
        track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT) * 4)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().apply { play() }
    }

    // ------------------------------------------------------------ Ui (for the agent)
    override fun companion(x: Int, y: Int) { overlay.companion(x, y, accent) }
    override fun draw(d: Drawing) { overlay.draw(d) }
    override fun say(text: String) { overlay.status(text, Color.parseColor("#E5E7EB"), 8000) }
    override fun feed(who: String, text: String) {
        State.add(who, text)
        log.line(who, text)
    }
    override fun record(kind: String, text: String) = log.line(kind, text)
    override fun status(s: String) {
        State.status = s
        State.changed()
        overlay.status(s, Color.parseColor("#F5B13D"), 3000)
    }
    override fun confirm(summary: String, timeoutMs: Long): Boolean? = overlay.confirm(summary, timeoutMs)
    override fun timing(ms: Long) {
        log.line("timing", "first action $ms ms after you finished talking")
        State.timingMs = ms
        State.changed()
    }

    companion object {
        @Volatile var current: LiveSession? = null
            private set

        /** Start Live (called by LiveService once it is in the foreground). */
        fun start(ctx: Context): String? {
            val a11y = FreefallAccessibility.instance ?: return "Turn on Freefall in Accessibility settings first."
            if (!Prefs(ctx).hasKey) return "Add your Google API key in Freefall first."
            current?.let { return null }
            val s = LiveSession(ctx.applicationContext, a11y)
            current = s
            s.begin()
            return null
        }
    }
}
