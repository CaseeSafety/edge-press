package com.edgepress

/**
 * Snapshot of one audio stream, as published by [VolumeController] to the HUD.
 *
 * @param stream        AudioManager.STREAM_* the volume keys are currently steering
 * @param volume        current index in [min]..[max]
 * @param previousVolume index before the change that produced this snapshot (lets the HUD animate the fill
 *                      from where it was instead of popping in at the new level)
 * @param muted         stream muted, silent/vibrate ringer, or index at its floor of 0
 * @param vibrate       ringer is in vibrate mode (RING / NOTIFICATION only)
 * @param overscroll    -1 while a press is pushing past 0 %, +1 past 100 %, 0 otherwise
 */
data class VolumeState(
    val stream: Int,
    val volume: Int,
    val min: Int,
    val max: Int,
    val muted: Boolean,
    val vibrate: Boolean = false,
    val previousVolume: Int = volume,
    val overscroll: Int = 0
) {
    private val steps: Int get() = (max - min).coerceAtLeast(1)

    /** 0..1 position of [volume] inside the stream's range. */
    val fraction: Float get() = fractionOf(volume)

    /** What the fill should show: a muted stream reads as empty, like the iOS HUD. */
    val displayFraction: Float get() = if (muted) 0f else fraction

    fun fractionOf(index: Int): Float = ((index - min).toFloat() / steps).coerceIn(0f, 1f)
}
