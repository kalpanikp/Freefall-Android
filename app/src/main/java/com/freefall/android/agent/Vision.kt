package com.freefall.android.agent

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * One-shot Gemini calls on the newest frame: locate a target the
 * accessibility tree does not have (games, canvases, unlabeled web views),
 * and answer yes/no checks. Same key as Live.
 */
class Vision(
    private val apiKey: String,
    private val model: String = "gemini-3.1-flash-lite",
    private val base: String = "https://generativelanguage.googleapis.com/v1beta",
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS).build(),
) {
    private fun call(jpeg: ByteArray, prompt: String): JSONObject {
        val body = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray()
                            .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", GeminiLive.b64(jpeg))))
                            .put(JSONObject().put("text", prompt)),
                    ),
                ),
            )
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json").put("temperature", 0))
        val req = Request.Builder()
            .url("$base/models/$model:generateContent")
            .header("x-goog-api-key", apiKey)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw IllegalStateException("Gemini ${r.code}: ${text.take(200)}")
            val out = JSONObject(text).getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
            return parseJsonLoose(out)
        }
    }

    /** Where `target` is, in frame pixels, or null. */
    fun locate(frame: Frame, target: String): Pair<Int, Int>? {
        val o = call(
            frame.jpeg,
            "This is a phone screenshot. Find the UI element the user calls: \"$target\". " +
                "Reply only JSON: {\"found\": true|false, \"x\": 0-1000, \"y\": 0-1000} with the centre of the element " +
                "as fractions of the image width and height times 1000.",
        )
        if (!o.optBoolean("found", false)) return null
        val x = o.optDouble("x", -1.0)
        val y = o.optDouble("y", -1.0)
        if (x !in 0.0..1000.0 || y !in 0.0..1000.0) return null
        return (x / 1000.0 * frame.width).toInt() to (y / 1000.0 * frame.height).toInt()
    }

    fun check(frame: Frame, question: String): Pair<Boolean, String> {
        val o = call(frame.jpeg, "This is the user's phone screen now. Question: $question\nReply only JSON: {\"answer\": true|false, \"why\": \"a few words\"}")
        return o.optBoolean("answer", false) to o.optString("why")
    }

    companion object {
        fun parseJsonLoose(s: String): JSONObject {
            val start = s.indexOf('{')
            val end = s.lastIndexOf('}')
            if (start < 0 || end <= start) throw IllegalStateException("no JSON in reply")
            return JSONObject(s.substring(start, end + 1))
        }
    }
}
