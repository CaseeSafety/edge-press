package com.edgepress

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlin.math.roundToInt

/**
 * Silent volume engine. Everything runs on the main thread.
 *
 * - Picks the stream the way the stock keys would (call > ringing > active media > media for 5 s after it
 *   stopped > the user's idle target), then adjusts it with flags = 0, so nothing asks SystemUI for its panel.
 * - Owns the hold-to-repeat loop. It does not depend on the system delivering ACTION_DOWN repeats to the
 *   accessibility service, which is not guaranteed.
 * - Publishes a [VolumeState] (volume, min/max, muted, stream, over-scroll direction) to [listener].
 */
class VolumeController(context: Context) {

    enum class Source { KEY, TOUCH, EXTERNAL, OVERSCROLL_END }

    fun interface Listener {
        fun onVolumeState(state: VolumeState, source: Source)
    }

    companion object {
        private const val TAG = "EdgePressVolume"

        /** Same grace window the framework uses before falling back to the idle stream. */
        private const val MEDIA_GRACE_MS = 5000L
        private const val REPEAT_INITIAL_MS = 380L
        private const val REPEAT_MS = 85L

        /** A lost ACTION_UP must never run the volume to zero. */
        private const val MAX_HOLD_MS = 12_000L
    }

    private val appContext = context.applicationContext
    private val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val handler = Handler(Looper.getMainLooper())

    var listener: Listener? = null

    var state: VolumeState = read(AudioManager.STREAM_MUSIC, 0, 0)
        private set

    private var lastMusicActiveAt = 0L

    private var holdDir = 0
    private var holdStream = AudioManager.STREAM_MUSIC
    private var holdStartedAt = 0L

    /** True while a hardware key is held and this controller owns the repeat loop. */
    val isHolding: Boolean get() = holdDir != 0

    /** Steps taken in the current hold (1 = just the initial press). The HUD thins out from step 2 on. */
    var holdSteps = 0
        private set

    private val repeat = object : Runnable {
        override fun run() {
            if (holdDir == 0) return
            if (SystemClock.uptimeMillis() - holdStartedAt > MAX_HOLD_MS) {
                stopHold()
                return
            }
            if (step(holdDir)) handler.postDelayed(this, REPEAT_MS)
        }
    }

    // ---- hardware keys -------------------------------------------------------------------------------

    /** Key down: one step immediately, then repeat after a short delay while held. */
    fun startHold(direction: Int) {
        handler.removeCallbacks(repeat)
        holdDir = direction
        holdStream = resolveStream()
        holdStartedAt = SystemClock.uptimeMillis()
        holdSteps = 0
        if (step(direction)) handler.postDelayed(repeat, REPEAT_INITIAL_MS)
    }

    /** The other volume key is still down after one was released: keep repeating without an extra step. */
    fun resumeHold(direction: Int) {
        handler.removeCallbacks(repeat)
        holdDir = direction
        holdStream = resolveStream()
        holdStartedAt = SystemClock.uptimeMillis()
        handler.postDelayed(repeat, REPEAT_INITIAL_MS)
    }

    /** Key up (or interruption): stop repeating and let the HUD release any over-scroll. */
    fun stopHold() {
        handler.removeCallbacks(repeat)
        if (holdDir == 0) return
        holdDir = 0
        holdSteps = 0
        if (state.overscroll != 0) publish(state.copy(overscroll = 0), Source.OVERSCROLL_END)
    }

    // ---- direct touch on the HUD ---------------------------------------------------------------------

    /** Scrubbing: set the current stream to the step closest to [fraction] (0..1). */
    fun setFraction(fraction: Float) {
        val s = state
        val target = (s.min + fraction.coerceIn(0f, 1f) * (s.max - s.min)).roundToInt().coerceIn(s.min, s.max)
        if (target == s.volume && !s.muted) return
        try {
            am.setStreamVolume(s.stream, target, 0)
        } catch (e: SecurityException) {
            // Do Not Disturb policy forbids changing the ringer stream; keep what the system reports
            Log.w(TAG, "setStreamVolume blocked", e)
        }
        publish(read(s.stream, s.volume, 0), Source.TOUCH)
    }

    // ---- external changes ----------------------------------------------------------------------------

    /** Re-read the current stream (another app, Bluetooth absolute volume, ...). Publishes only on change. */
    fun refresh() {
        val s = state
        val now = read(s.stream, s.volume, s.overscroll)
        if (now.volume != s.volume || now.muted != s.muted || now.max != s.max || now.min != s.min) {
            publish(now.copy(previousVolume = s.volume), Source.EXTERNAL)
        }
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        holdDir = 0
        listener = null
    }

    // ---- internals -----------------------------------------------------------------------------------

    /** @return true if the hold may keep repeating (false once at a limit or when the system refuses). */
    private fun step(direction: Int): Boolean {
        val stream = holdStream
        holdSteps++
        val before = read(stream, -1, 0)
        val ringer = isRingStream(stream)

        val atLimit = if (direction > 0) {
            before.volume >= before.max && !(ringer && before.muted)
        } else {
            before.volume <= before.min && !(ringer && am.ringerMode != AudioManager.RINGER_MODE_SILENT)
        }
        if (atLimit) {
            publish(before.copy(previousVolume = before.volume, overscroll = direction), Source.KEY)
            return false
        }

        val flags = if (ringer) AudioManager.FLAG_ALLOW_RINGER_MODES or AudioManager.FLAG_VIBRATE else 0
        try {
            am.adjustStreamVolume(stream, direction, flags)
        } catch (e: SecurityException) {
            Log.w(TAG, "adjustStreamVolume blocked", e)
            publish(before, Source.KEY)
            return false
        }

        val after = read(stream, before.volume, 0)
        publish(after, Source.KEY)
        // Nothing moved although we were not at a limit (safe-volume cap, policy): stop, don't spin.
        return after.volume != before.volume || after.muted != before.muted
    }

    private fun publish(s: VolumeState, source: Source) {
        state = s
        listener?.onVolumeState(s, source)
    }

    private fun read(stream: Int, previous: Int, overscroll: Int): VolumeState {
        val max = am.getStreamMaxVolume(stream)
        val min = if (Build.VERSION.SDK_INT >= 28) {
            am.getStreamMinVolume(stream)
        } else if (stream == AudioManager.STREAM_VOICE_CALL) 1 else 0
        val vol = am.getStreamVolume(stream)
        val ringerOff = isRingStream(stream) && am.ringerMode != AudioManager.RINGER_MODE_NORMAL
        val muted = ringerOff || am.isStreamMute(stream) || (min == 0 && vol == 0)
        return VolumeState(
            stream = stream,
            volume = vol,
            min = min,
            max = max,
            muted = muted,
            vibrate = ringerOff && am.ringerMode == AudioManager.RINGER_MODE_VIBRATE,
            previousVolume = if (previous < 0) vol else previous,
            overscroll = overscroll
        )
    }

    private fun isRingStream(stream: Int) =
        stream == AudioManager.STREAM_RING || stream == AudioManager.STREAM_NOTIFICATION

    /** Mirrors the stock routing so call and media volume are never hijacked. */
    private fun resolveStream(): Int {
        when (am.mode) {
            AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION -> return AudioManager.STREAM_VOICE_CALL
            AudioManager.MODE_RINGTONE -> return AudioManager.STREAM_RING
        }
        val now = SystemClock.uptimeMillis()
        if (am.isMusicActive) {
            lastMusicActiveAt = now
            return AudioManager.STREAM_MUSIC
        }
        if (lastMusicActiveAt != 0L && now - lastMusicActiveAt < MEDIA_GRACE_MS) return AudioManager.STREAM_MUSIC
        return if (Prefs.isIdleRinger(appContext)) AudioManager.STREAM_RING else AudioManager.STREAM_MUSIC
    }
}
