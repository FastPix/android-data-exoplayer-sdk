package io.fastpix.exoplayer_data_sdk.media

import com.google.android.exoplayer2.C

/**
 * The content playhead to report: ExoPlayer's content position, which runs a little past the end once
 * content ends (98,533 for a 98,431 ms source), held at the duration. A live stream or an unknown
 * duration has no end to hold it at. Just after a preroll it can also be a little before the start
 * (-254 ms), which is reported as 0
 */
internal fun contentPlayhead(positionMs: Long, durationMs: Long, isLive: Boolean): Int {
    val known = durationMs != C.TIME_UNSET && durationMs > 0 && !isLive
    return (if (known) minOf(positionMs, durationMs) else positionMs).coerceAtLeast(0L).toInt()
}
