package com.brad.meteorcatch

import android.content.Context
import org.json.JSONObject
import java.io.File

/** Append-only log of saved events, one JSON object per line. */
object EventLog {

    class Event(
        val time: Long,
        val session: Long,
        val kind: String,
        val video: String,
        val photo: String?,
        val seconds: Float,
        /** Why it fired and the settings at the time, for tuning. */
        val info: String = ""
    )

    private fun file(ctx: Context) = File(ctx.filesDir, "events.jsonl")

    @Synchronized
    fun append(ctx: Context, e: Event) {
        val o = JSONObject()
            .put("time", e.time)
            .put("session", e.session)
            .put("kind", e.kind)
            .put("video", e.video)
            .put("photo", e.photo ?: "")
            .put("seconds", e.seconds.toDouble())
            .put("info", e.info)
        file(ctx).appendText(o.toString() + "\n")
    }

    /** Write a session's report, replacing the earlier one for the same session if there is one. */
    @Synchronized
    fun putSession(ctx: Context, e: Event) {
        val f = file(ctx)
        val keep = if (f.exists()) f.readLines().filter { line ->
            try {
                val o = JSONObject(line)
                !(o.optString("kind") == "session" && o.optLong("session") == e.session)
            } catch (_: Exception) {
                true
            }
        } else emptyList()
        f.writeText(if (keep.isEmpty()) "" else keep.joinToString("\n", postfix = "\n"))
        append(ctx, e)
    }

    @Synchronized
    fun readAll(ctx: Context): List<Event> {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        return f.readLines().mapNotNull { line ->
            try {
                val o = JSONObject(line)
                Event(
                    o.getLong("time"),
                    o.optLong("session"),
                    o.optString("kind", "meteor"),
                    o.getString("video"),
                    o.optString("photo").ifBlank { null },
                    o.optDouble("seconds", 0.0).toFloat(),
                    o.optString("info", "")
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    @Synchronized
    fun clear(ctx: Context) {
        file(ctx).delete()
    }
}
