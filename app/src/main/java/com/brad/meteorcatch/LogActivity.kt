package com.brad.meteorcatch

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.util.Size
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** Every saved event, newest first, grouped by session. Tap a row to play the clip. */
class LogActivity : Activity() {

    private val loader = Executors.newFixedThreadPool(2)
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(10, 10, 14))
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(TextView(this).apply {
            text = "Capture log"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(Button(this).apply {
            text = "Share log"
            isAllCaps = false
            setOnClickListener { shareLog() }
        })
        top.addView(Button(this).apply {
            text = "Clear log"
            isAllCaps = false
            setOnClickListener {
                AlertDialog.Builder(this@LogActivity)
                    .setMessage("Clear the log? Your videos and photos stay in the gallery.")
                    .setPositiveButton("Clear") { _, _ -> EventLog.clear(this@LogActivity); render() }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        })
        top.addView(Button(this).apply {
            text = "Back"
            isAllCaps = false
            setOnClickListener { finish() }
        })
        root.addView(top)
        root.addView(TextView(this).apply {
            text = appLine()
            textSize = 12f
            setTextColor(Color.rgb(160, 160, 170))
        })
        root.addView(TextView(this).apply {
            text = "Tap the picture to see the best still. Tap the row to play the video."
            textSize = 12f
            setTextColor(Color.rgb(160, 160, 170))
        })

        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(list) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        render()
    }

    override fun onDestroy() {
        super.onDestroy()
        loader.shutdownNow()
    }

    private fun render() {
        list.removeAllViews()
        val events = EventLog.readAll(this).sortedByDescending { it.time }
        if (events.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "Nothing captured yet. Arm the camera and point it at the sky."
                setTextColor(Color.LTGRAY)
                setPadding(0, dp(24), 0, 0)
            })
            return
        }
        val dayFmt = SimpleDateFormat("EEE MMM d, h:mm a", Locale.US)
        val timeFmt = SimpleDateFormat("h:mm:ss a", Locale.US)
        var currentSession = Long.MIN_VALUE
        for (e in events) {
            if (e.session != currentSession) {
                currentSession = e.session
                val count = events.count { it.session == e.session && it.kind != "session" }
                val start = if (e.session > 0) dayFmt.format(Date(e.session)) else "Session"
                list.addView(TextView(this).apply {
                    text = "Session started $start · $count event${if (count == 1) "" else "s"}"
                    textSize = 15f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(Color.rgb(120, 220, 160))
                    setPadding(0, dp(18), 0, dp(6))
                })
            }
            list.addView(if (e.kind == "session") reportRow(e) else row(e, timeFmt))
        }
    }

    /** The session report: plain text, no picture. */
    private fun reportRow(e: EventLog.Event): TextView = TextView(this).apply {
        text = e.info
        textSize = 13f
        setTextColor(Color.rgb(210, 210, 220))
        setBackgroundColor(Color.rgb(24, 24, 32))
        setPadding(dp(10), dp(8), dp(10), dp(8))
        setTextIsSelectable(true)
    }

    private fun appLine(): String =
        "FlashCatch ${BuildConfig.VERSION_NAME} · ${if (Prefs(this).pro) "Pro" else "Free"}"

    private fun row(e: EventLog.Event, timeFmt: SimpleDateFormat): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
            setOnClickListener {
                if (e.video.isNotEmpty()) open(Uri.parse(e.video), "video/*")
                else e.photo?.let { open(Uri.parse(it), "image/*") }
            }
        }
        val thumb = ImageView(this).apply {
            setBackgroundColor(Color.rgb(30, 30, 36))
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        row.addView(thumb, LinearLayout.LayoutParams(dp(160), dp(90)))
        val kind = e.kind.replaceFirstChar { it.uppercase() }
        val label = TextView(this)
        val what = if (e.video.isEmpty()) "still photo" else "${(e.seconds * 10).roundToInt() / 10f} s clip"
        label.text = "$kind · ${timeFmt.format(Date(e.time))}\n$what" + (if (e.info.isNotEmpty()) "\n${e.info}" else "")
        label.setTextColor(Color.WHITE)
        label.textSize = 14f
        label.setPadding(dp(14), 0, 0, 0)
        row.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        e.photo?.let { p ->
            thumb.setOnClickListener { open(Uri.parse(p), "image/*") }
        }

        val src = Uri.parse(e.photo ?: e.video)
        loader.execute {
            val bmp = try {
                contentResolver.loadThumbnail(src, Size(320, 180), null)
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                if (bmp != null) thumb.setImageBitmap(bmp)
                else label.text = label.text.toString() + "\n(file missing)"
            }
        }
        return row
    }

    private fun open(uri: Uri, type: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, type)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (_: Exception) {
        }
    }

    /** Send the log as plain text (to email, a chat, or Claude) for tuning. */
    private fun shareLog() {
        val events = EventLog.readAll(this).sortedByDescending { it.time }.take(300)
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val text = buildString {
            append("FlashCatch log, newest first\n")
            append(appLine()).append('\n')
            for (e in events) {
                if (e.kind == "session") {
                    append('\n').append(e.info).append("\n\n")
                    continue
                }
                append(fmt.format(Date(e.time))).append(" · ").append(e.kind)
                if (e.info.isNotEmpty()) append(" · ").append(e.info)
                append('\n')
            }
        }
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(send, "Share log"))
        } catch (_: Exception) {
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
}
