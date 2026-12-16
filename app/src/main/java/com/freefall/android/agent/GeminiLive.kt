package com.freefall.android.agent

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Gemini Live (BidiGenerateContent over a WebSocket), as Freefall's brain
 * speaks it (providers/gemini_live.py): audio and screen frames go in as
 * realtimeInput, function calls come back as toolCall and are answered with
 * toolResponse. Context window compression keeps a long audio+video session
 * going; session resumption carries it across Google's ~10-minute socket
 * rotation (goAway) and dropped connections.
 */
class GeminiLive(
    private val apiKey: String,
    model: String,
    private val system: String,
    private val listener: Listener,
    private val speak: Boolean = false,
    private val baseUrl: String = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent",
    private val client: OkHttpClient = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(20, TimeUnit.SECONDS).build(),
) {
    val model = model.removePrefix("models/")

    interface Listener {
        fun onReady()
        fun onToolCall(id: String, name: String, args: JSONObject)
        fun onToolCancel(ids: List<String>)
        fun onUserActivity(active: Boolean)
        fun onUserText(text: String, final: Boolean)
        fun onAgentText(text: String)
        fun onAgentAudio(pcm24k: ByteArray)
        fun onInterrupted()
        fun onTurnComplete()
        fun onClosed(error: String?)
        /** One reply's bill, in US dollars (every reply bills the whole context). */
        fun onUsage(usd: Double) {}
    }

    @Volatile private var ws: WebSocket? = null
    @Volatile private var ready = false
    @Volatile private var closing = false
    @Volatile private var handle: String? = null
    @Volatile private var lastFrameAt = 0L
    private var reconnects = 0
    private val lock = Any()

    fun connect() {
        closing = false
        val req = Request.Builder().url("$baseUrl?key=$apiKey").build()
        ws = client.newWebSocket(req, Socket())
    }

    fun close() {
        closing = true
        ws?.close(1000, "bye")
        ws = null
    }

    fun setupMessage(): JSONObject {
        val gen = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put("mediaResolution", "MEDIA_RESOLUTION_LOW")
        val setup = JSONObject()
            .put("model", "models/$model")
            .put("generationConfig", gen)
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("tools", Prompt.tools())
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put(
                "realtimeInputConfig",
                JSONObject()
                    .put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
                    .put("automaticActivityDetection", JSONObject().put("silenceDurationMs", 300)),
            )
            .put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))
            .put("sessionResumption", handle?.let { JSONObject().put("handle", it) } ?: JSONObject())
        return JSONObject().put("setup", setup)
    }

    private fun send(o: JSONObject): Boolean {
        val s = ws ?: return false
        if (!ready) return false
        return s.send(o.toString())
    }

    /** PCM16 mono 16 kHz, little endian. */
    fun sendAudio(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        send(
            JSONObject().put(
                "realtimeInput",
                JSONObject().put("audio", JSONObject().put("mimeType", "audio/pcm;rate=16000").put("data", b64(pcm))),
            ),
        )
    }

    fun audioStreamEnd() {
        send(JSONObject().put("realtimeInput", JSONObject().put("audioStreamEnd", true)))
    }

    /** A JPEG of the screen. Gemini Live takes at most one a second: extra frames are dropped. */
    fun sendFrame(jpeg: ByteArray, now: Long = System.currentTimeMillis()): Boolean {
        synchronized(lock) {
            if (now - lastFrameAt < 1000) return false
            lastFrameAt = now
        }
        return send(
            JSONObject().put(
                "realtimeInput",
                JSONObject().put("video", JSONObject().put("mimeType", "image/jpeg").put("data", b64(jpeg))),
            ),
        )
    }

    fun sendText(text: String) {
        if (text.isNotBlank()) send(JSONObject().put("realtimeInput", JSONObject().put("text", text)))
    }

    fun sendToolResponse(id: String, name: String, response: JSONObject) {
        send(
            JSONObject().put(
                "toolResponse",
                JSONObject().put(
                    "functionResponses",
                    JSONArray().put(JSONObject().put("id", id).put("name", name).put("response", response)),
                ),
            ),
        )
    }

    /** Handle one server message (public for tests). */
    fun handle(text: String) {
        val msg = try { JSONObject(text) } catch (e: Exception) { return }
        if (msg.has("setupComplete")) {
            ready = true
            reconnects = 0
            listener.onReady()
            return
        }
        msg.optJSONObject("error")?.let { listener.onClosed(it.optString("message", it.optString("status", "error"))); return }
        msg.optJSONObject("sessionResumptionUpdate")?.let { u ->
            u.optString("newHandle").takeIf { it.isNotEmpty() }?.let { handle = it }
        }
        if (msg.has("goAway")) rotate()
        msg.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            for (i in 0 until calls.length()) {
                val fc = calls.getJSONObject(i)
                listener.onToolCall(fc.optString("id"), fc.optString("name"), fc.optJSONObject("args") ?: JSONObject())
            }
        }
        msg.optJSONObject("toolCallCancellation")?.optJSONArray("ids")?.let { ids ->
            listener.onToolCancel((0 until ids.length()).map { ids.getString(it) })
        }
        msg.optJSONObject("usageMetadata")?.let { listener.onUsage(Cost.usd(it)) }
        msg.optJSONObject("voiceActivity")?.let { listener.onUserActivity(it.optString("type") == "ACTIVITY_START") }
        val sc = msg.optJSONObject("serverContent") ?: return
        sc.optJSONObject("inputTranscription")?.let { t ->
            val tx = t.optString("text")
            if (tx.isNotEmpty()) listener.onUserText(tx, t.optBoolean("finished", false))
        }
        if (sc.optBoolean("interrupted")) listener.onInterrupted()
        sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val p = parts.getJSONObject(i)
                if (p.optBoolean("thought")) continue
                p.optJSONObject("inlineData")?.optString("data")?.takeIf { it.isNotEmpty() }?.let {
                    if (speak) listener.onAgentAudio(Base64.getDecoder().decode(it))
                }
            }
        }
        sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { listener.onAgentText(it) }
        if (sc.optBoolean("turnComplete") && sc.optString("interactionStatus") != "IN_PROGRESS") listener.onTurnComplete()
    }

    /** goAway or a dropped socket: reconnect with the resumption handle. */
    private fun rotate() {
        if (closing) return
        if (++reconnects > 5) {
            listener.onClosed("lost the connection to Gemini Live")
            return
        }
        ready = false
        val old = ws
        connect()
        old?.close(1000, "rotate")
    }

    private inner class Socket : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send(setupMessage().toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket === ws) handle(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
            if (webSocket === ws) handle(bytes.utf8())
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== ws || closing) return
            if (code == 1000 || handle == null) listener.onClosed(if (code == 1000) null else "Gemini Live closed: $reason ($code)")
            else rotate()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (webSocket !== ws || closing) return
            val why = response?.let { "HTTP ${it.code}: " + (it.body?.string()?.take(300) ?: "") } ?: (t.message ?: t.javaClass.simpleName)
            if (!ready && handle == null) listener.onClosed("Could not start Gemini Live ($why)") else rotate()
        }
    }

    companion object {
        fun b64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)
    }
}

/**
 * Gemini 4 Live paid-tier rates, USD per 1M tokens (Google's price page,
 * December 2026): text in 0.75, audio in 3.00, image/video in 1.00, text out
 * (thinking included) 4.50, audio out 12.00.
 */
object Cost {
    const val TEXT_IN = 0.75
    const val AUDIO_IN = 3.00
    const val IMAGE_IN = 1.00
    const val TEXT_OUT = 4.50
    const val AUDIO_OUT = 12.00

    fun usd(meta: JSONObject): Double {
        var c = 0.0
        val inD = meta.optJSONArray("promptTokensDetails")
        if (inD != null && inD.length() > 0) {
            for (i in 0 until inD.length()) {
                val d = inD.getJSONObject(i)
                val n = d.optLong("tokenCount")
                c += n * when (d.optString("modality")) {
                    "AUDIO" -> AUDIO_IN
                    "IMAGE", "VIDEO" -> IMAGE_IN
                    else -> TEXT_IN
                }
            }
        } else {
            c += meta.optLong("promptTokenCount") * TEXT_IN
        }
        val outD = meta.optJSONArray("responseTokensDetails")
        if (outD != null && outD.length() > 0) {
            for (i in 0 until outD.length()) {
                val d = outD.getJSONObject(i)
                c += d.optLong("tokenCount") * if (d.optString("modality") == "AUDIO") AUDIO_OUT else TEXT_OUT
            }
        } else {
            c += meta.optLong("responseTokenCount") * TEXT_OUT
        }
        c += meta.optLong("thoughtsTokenCount") * TEXT_OUT
        return c / 1_000_000.0
    }
}
