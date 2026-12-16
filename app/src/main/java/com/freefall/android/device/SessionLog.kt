package com.freefall.android.device

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Every Live session as text: what you said, what Freefall said, each tool
 * call and its result, errors, cost. No audio, no screenshots. Kept on the
 * phone (last 20 sessions) until you share one.
 */
class SessionLog(ctx: Context) {
    private val dir = File(ctx.filesDir, "sessions").apply { mkdirs() }
    private val started = Date()
    val file = File(dir, "freefall-" + SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).format(started) + ".txt")
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

    init {
        file.writeText(
            "Freefall for Android session, ${SimpleDateFormat("d MMM yyyy HH:mm", Locale.US).format(started)}\n" +
                "Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n\n",
        )
        dir.listFiles()?.sortedByDescending { it.name }?.drop(20)?.forEach { it.delete() }
    }

    @Synchronized
    fun line(kind: String, text: String) {
        val t = text.replace("\n", " ⏎ ").take(4000)
        runCatching { file.appendText("${clock.format(Date())}  ${kind.uppercase().padEnd(7)} $t\n") }
    }

    companion object {
        fun latest(ctx: Context): File? =
            File(ctx.filesDir, "sessions").listFiles()?.filter { it.name.endsWith(".txt") }?.maxByOrNull { it.name }

        /** Copy the newest session to Downloads/Freefall and open the share sheet. */
        fun share(ctx: Context): String? {
            val f = latest(ctx) ?: return "No sessions yet: start Live once first."
            val uri: Uri = if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, f.name)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Freefall")
                }
                val r = ctx.contentResolver
                val u = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return "Couldn't save to Downloads."
                r.openOutputStream(u)?.use { it.write(f.readBytes()) }
                u
            } else {
                return "Needs Android 10 or newer."
            }
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Freefall session ${f.name}")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startActivity(Intent.createChooser(send, "Share Freefall session").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return null
        }
    }
}
