package com.brad.meteorcatch

import android.content.Context
import android.graphics.RectF

/** All user settings, stored in SharedPreferences so they survive restarts. */
class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("meteorcatch", Context.MODE_PRIVATE)

    var mode: Detector.Kind
        get() = if (sp.getString("mode", "meteor") == "lightning") Detector.Kind.LIGHTNING else Detector.Kind.METEOR
        set(v) = sp.edit().putString("mode", if (v == Detector.Kind.LIGHTNING) "lightning" else "meteor").apply()

    /** 1..100, higher catches fainter events (and more noise). */
    var sensitivity: Int
        get() = sp.getInt("sensitivity", 75)
        set(v) = sp.edit().putInt("sensitivity", v).apply()

    /** 1..100. Meteor: minimum streak size. Lightning: minimum share of sky that flashes. */
    var minSize: Int
        get() = sp.getInt("minSize", 20)
        set(v) = sp.edit().putInt("minSize", v).apply()

    var preSec: Int
        get() = sp.getInt("preSec", 3)
        set(v) = sp.edit().putInt("preSec", v).apply()

    var postSec: Int
        get() = sp.getInt("postSec", 4)
        set(v) = sp.edit().putInt("postSec", v).apply()

    /** Frames per second. The exposure of each frame is about 1/fps seconds. */
    var fps: Int
        get() = sp.getInt("fps", 30)
        set(v) = sp.edit().putInt("fps", v).apply()

    /** Camera zoom ratio (1 = normal, below 1 = ultrawide where the phone has one). */
    var zoom: Float
        get() = sp.getFloat("zoom", 1f)
        set(v) = sp.edit().putFloat("zoom", v).apply()

    /** Manual exposure: longest shutter the frame rate allows, fixed ISO. */
    var nightBoost: Boolean
        get() = sp.getBoolean("nightBoost", true)
        set(v) = sp.edit().putBoolean("nightBoost", v).apply()

    /** 0 = pick a default from the camera's range. */
    var iso: Int
        get() = sp.getInt("iso", 0)
        set(v) = sp.edit().putInt("iso", v).apply()

    var focusInfinity: Boolean
        get() = sp.getBoolean("focusInfinity", true)
        set(v) = sp.edit().putBoolean("focusInfinity", v).apply()

    /** Stop when battery falls to this percent while unplugged. */
    var batteryStop: Int
        get() = sp.getInt("batteryStop", 15)
        set(v) = sp.edit().putInt("batteryStop", v).apply()

    /** Meteor stills mode (RAW frames) instead of video. */
    var stills: Boolean
        get() = sp.getBoolean("stills", false)
        set(v) = sp.edit().putBoolean("stills", v).apply()

    /** Meteor mode on RAW: also record a video clip around each meteor. */
    var meteorVideo: Boolean
        get() = sp.getBoolean("meteorVideo", true)
        set(v) = sp.edit().putBoolean("meteorVideo", v).apply()

    /** Stills exposure in milliseconds. */
    var stillsMs: Int
        get() = sp.getInt("stillsMs", 500)
        set(v) = sp.edit().putInt("stillsMs", v).apply()

    /** Ask the camera for less noise smoothing and no sharpening. */
    var lowNr: Boolean
        get() = sp.getBoolean("lowNr", true)
        set(v) = sp.edit().putBoolean("lowNr", v).apply()

    /** Save a snapshot of what the detector saw each time it fires. */
    var diagnostics: Boolean
        get() = sp.getBoolean("diagnostics", true)
        set(v) = sp.edit().putBoolean("diagnostics", v).apply()

    /** Pro unlocked. For now only the hidden test switch sets this; later, Play purchases. */
    var pro: Boolean
        get() = sp.getBoolean("pro", false)
        set(v) = sp.edit().putBoolean("pro", v).apply()

    /** Pro: build one image per session with every catch layered onto it. */
    var stacking: Boolean
        get() = sp.getBoolean("stacking", true)
        set(v) = sp.edit().putBoolean("stacking", v).apply()

    /** Mask rectangles in normalized screen coordinates. */
    var maskRects: List<RectF>
        get() {
            val s = sp.getString("mask", "") ?: ""
            if (s.isBlank()) return emptyList()
            return s.split(";").mapNotNull { part ->
                val v = part.split(",").mapNotNull { it.toFloatOrNull() }
                if (v.size == 4) RectF(v[0], v[1], v[2], v[3]) else null
            }
        }
        set(list) = sp.edit().putString(
            "mask", list.joinToString(";") { "${it.left},${it.top},${it.right},${it.bottom}" }
        ).apply()

    /** How many times its own noise a cell must brighten. Sensitivity 100 -> 3, 1 -> 9. */
    fun sigmaK(): Float = 9f - (sensitivity.coerceIn(1, 100) - 1) * (6f / 99f)

    /** Smallest brightness jump (0-255 levels) that can count in video. Sensitivity 100 -> 3, 1 -> 12. */
    fun minJump(): Float = 12f - (sensitivity.coerceIn(1, 100) - 1) * (9f / 99f)

    fun minCells(): Int = 1 + minSize.coerceIn(1, 100) / 10

    fun minAreaFrac(): Float = 0.02f + minSize.coerceIn(1, 100) / 100f * 0.48f
}
