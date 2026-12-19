package com.michelle.bitecam

import android.content.Context

/** Simple saved settings. Profile 0 = landscape 4K, 1 = portrait 1080p. */
class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("bitecam", Context.MODE_PRIVATE)

    var profile: Int
        get() = sp.getInt("profile", 0)
        set(v) = sp.edit().putInt("profile", v).apply()

    val landscape: Boolean get() = profile == 0
    val uhd: Boolean get() = profile == 0

    var preRoll: Boolean
        get() = sp.getBoolean("preRoll", true)
        set(v) = sp.edit().putBoolean("preRoll", v).apply()

    var beep: Boolean
        get() = sp.getBoolean("beep", true)
        set(v) = sp.edit().putBoolean("beep", v).apply()

    var flashSignal: Boolean
        get() = sp.getBoolean("flashSignal", true)
        set(v) = sp.edit().putBoolean("flashSignal", v).apply()

    var blackScreen: Boolean
        get() = sp.getBoolean("blackScreen", false)
        set(v) = sp.edit().putBoolean("blackScreen", v).apply()

    var zoom: Float
        get() = sp.getFloat("zoom", 1f)
        set(v) = sp.edit().putFloat("zoom", v).apply()

    var torch: Boolean
        get() = sp.getBoolean("torch", false)
        set(v) = sp.edit().putBoolean("torch", v).apply()

    var batteryAsked: Boolean
        get() = sp.getBoolean("batteryAsked", false)
        set(v) = sp.edit().putBoolean("batteryAsked", v).apply()

    var profileChosen: Boolean
        get() = sp.getBoolean("profileChosen", false)
        set(v) = sp.edit().putBoolean("profileChosen", v).apply()
}
