package com.edgepress

import android.content.Context

object Prefs {
    private const val FILE = "edgepress"
    private const val KEY_RIGHT = "edge_right"
    private const val KEY_ASSISTANT_PKGS = "assistant_packages"
    private const val KEY_HUD = "hud_enabled"
    private const val KEY_SNAPSHOT_BLUR = "hud_snapshot_blur"
    private const val KEY_IDLE_RINGER = "hud_idle_ringer"
    private const val KEY_PASSTHROUGH_PKGS = "hud_passthrough_packages"
    private const val KEY_LIMIT_HAPTIC = "hud_limit_haptic"
    private const val KEY_DENT_THICKNESS = "dent_thickness_dp"
    private const val KEY_DENT_LENGTH = "dent_length_dp"
    private const val KEY_EDGE_ENABLED = "edge_enabled"
    private const val KEY_SETUP_DONE = "setup_done"
    private const val KEY_NOTIF_ASKED = "notif_asked"
    private const val KEY_NOTIF_SKIPPED = "notif_skipped"

    // Edge dent size (how far it pushes in, and how long it is along the edge), in dp
    const val DENT_THICKNESS_MIN = 4f
    const val DENT_THICKNESS_MAX = 26f
    const val DENT_THICKNESS_DEFAULT = 11f
    const val DENT_LENGTH_MIN = 80f
    const val DENT_LENGTH_MAX = 400f
    const val DENT_LENGTH_DEFAULT = 230f

    const val MIN_RATIO = 0.05f
    const val MAX_RATIO = 0.95f

    // Index order matches EdgeOverlayView.UP / DOWN / POWER
    private val KEYS = arrayOf("ratio_volume_up", "ratio_volume_down", "ratio_power")
    private val DEFAULTS = floatArrayOf(0.30f, 0.42f, 0.50f)

    // Unverified starting guesses. Confirm on your device with:  adb logcat -s EdgePressA11y
    const val DEFAULT_ASSISTANT_PACKAGES =
        "com.google.android.googlequicksearchbox," + // Google app: Assistant / Gemini overlay on many devices
        "com.google.android.apps.bard," +            // standalone Gemini app
        "com.openai.chatgpt," +
        "com.microsoft.copilot," +
        "com.samsung.android.bixby.agent"

    // Apps that keep the real volume keys (camera shutter etc.). The default camera app, resolved through
    // MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA, is always added on top of this list.
    const val DEFAULT_PASSTHROUGH_PACKAGES =
        "com.sec.android.app.camera," +     // Samsung Camera
        "com.google.android.GoogleCamera," +
        "com.android.camera," +
        "com.android.camera2," +
        "com.sec.android.app.voicerecorder"

    private fun sp(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun getRatio(c: Context, i: Int): Float =
        sp(c).getFloat(KEYS[i], DEFAULTS[i]).coerceIn(MIN_RATIO, MAX_RATIO)

    fun setRatio(c: Context, i: Int, v: Float) {
        sp(c).edit().putFloat(KEYS[i], v.coerceIn(MIN_RATIO, MAX_RATIO)).apply()
    }

    // ---- Edge effect master switch + setup state ----

    /** Master switch for the edge dent. Off = buttons never animate the edge (the volume HUD is separate). */
    fun isEdgeEnabled(c: Context): Boolean = sp(c).getBoolean(KEY_EDGE_ENABLED, true)

    fun setEdgeEnabled(c: Context, on: Boolean) {
        sp(c).edit().putBoolean(KEY_EDGE_ENABLED, on).apply()
    }

    /** True once the person has been through the setup flow and tapped Start. */
    fun isSetupDone(c: Context): Boolean = sp(c).getBoolean(KEY_SETUP_DONE, false)

    fun setSetupDone(c: Context, done: Boolean) {
        sp(c).edit().putBoolean(KEY_SETUP_DONE, done).apply()
    }

    fun wasNotifAsked(c: Context): Boolean = sp(c).getBoolean(KEY_NOTIF_ASKED, false)

    fun setNotifAsked(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(KEY_NOTIF_ASKED, v).apply()
    }

    fun isNotifSkipped(c: Context): Boolean = sp(c).getBoolean(KEY_NOTIF_SKIPPED, false)

    fun setNotifSkipped(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(KEY_NOTIF_SKIPPED, v).apply()
    }

    fun isRight(c: Context): Boolean = sp(c).getBoolean(KEY_RIGHT, true)

    fun setRight(c: Context, right: Boolean) {
        sp(c).edit().putBoolean(KEY_RIGHT, right).apply()
    }

    fun getAssistantPackagesRaw(c: Context): String =
        sp(c).getString(KEY_ASSISTANT_PKGS, DEFAULT_ASSISTANT_PACKAGES) ?: DEFAULT_ASSISTANT_PACKAGES

    fun setAssistantPackagesRaw(c: Context, raw: String) {
        sp(c).edit().putString(KEY_ASSISTANT_PKGS, raw).apply()
    }

    fun getAssistantPackages(c: Context): Set<String> =
        getAssistantPackagesRaw(c).split(',', '\n', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    // ---- Liquid glass volume HUD ----

    /** Master switch: off = volume keys are never consumed and the stock panel behaves as before. */
    fun isHudEnabled(c: Context): Boolean = sp(c).getBoolean(KEY_HUD, true)

    fun setHudEnabled(c: Context, enabled: Boolean) {
        sp(c).edit().putBoolean(KEY_HUD, enabled).apply()
    }

    /** false = live system window blur when the device supports it; true = one-shot screen snapshot blur. */
    fun isSnapshotBlur(c: Context): Boolean = sp(c).getBoolean(KEY_SNAPSHOT_BLUR, false)

    fun setSnapshotBlur(c: Context, on: Boolean) {
        sp(c).edit().putBoolean(KEY_SNAPSHOT_BLUR, on).apply()
    }

    /** When nothing is playing: false = keys adjust media (One UI default), true = ringer. */
    fun isIdleRinger(c: Context): Boolean = sp(c).getBoolean(KEY_IDLE_RINGER, false)

    fun setIdleRinger(c: Context, ringer: Boolean) {
        sp(c).edit().putBoolean(KEY_IDLE_RINGER, ringer).apply()
    }

    /** Buzz when the volume reaches its minimum or maximum. */
    fun isLimitHaptic(c: Context): Boolean = sp(c).getBoolean(KEY_LIMIT_HAPTIC, true)

    fun setLimitHaptic(c: Context, on: Boolean) {
        sp(c).edit().putBoolean(KEY_LIMIT_HAPTIC, on).apply()
    }

    fun getDentThicknessDp(c: Context): Float =
        sp(c).getFloat(KEY_DENT_THICKNESS, DENT_THICKNESS_DEFAULT).coerceIn(DENT_THICKNESS_MIN, DENT_THICKNESS_MAX)

    fun setDentThicknessDp(c: Context, v: Float) {
        sp(c).edit().putFloat(KEY_DENT_THICKNESS, v.coerceIn(DENT_THICKNESS_MIN, DENT_THICKNESS_MAX)).apply()
    }

    fun getDentLengthDp(c: Context): Float =
        sp(c).getFloat(KEY_DENT_LENGTH, DENT_LENGTH_DEFAULT).coerceIn(DENT_LENGTH_MIN, DENT_LENGTH_MAX)

    fun setDentLengthDp(c: Context, v: Float) {
        sp(c).edit().putFloat(KEY_DENT_LENGTH, v.coerceIn(DENT_LENGTH_MIN, DENT_LENGTH_MAX)).apply()
    }

    fun getPassthroughPackagesRaw(c: Context): String =
        sp(c).getString(KEY_PASSTHROUGH_PKGS, DEFAULT_PASSTHROUGH_PACKAGES) ?: DEFAULT_PASSTHROUGH_PACKAGES

    fun setPassthroughPackagesRaw(c: Context, raw: String) {
        sp(c).edit().putString(KEY_PASSTHROUGH_PKGS, raw).apply()
    }

    fun getPassthroughPackages(c: Context): Set<String> =
        getPassthroughPackagesRaw(c).split(',', '\n', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
}
