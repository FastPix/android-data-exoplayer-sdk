package io.fastpix.exoplayer_data_sdk.listeners

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.Tracks
import com.google.android.exoplayer2.video.VideoSize
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.source.TrackGroupArray
import io.fastpix.exoplayer_data_sdk.PlayerEvent
import io.fastpix.exoplayer_data_sdk.ads.AdTracker
import io.fastpix.exoplayer_data_sdk.events.PlaybackEventDispatcher
import io.fastpix.exoplayer_data_sdk.media.ContentMediaTracker
import io.fastpix.exoplayer_data_sdk.network.BandwidthMetricDispatcher

/**
 * Turns ExoPlayer's state callbacks into playback events. Every callback brings the ad position up
 * to date first, so play, pause and buffering inside an ad break are marked as ad time
 */
internal class PlayerStateRouter(
    private val exoPlayer: ExoPlayer,
    private val media: ContentMediaTracker,
    private val playback: PlaybackEventDispatcher,
    private val ads: AdTracker,
    private val bandwidth: BandwidthMetricDispatcher,
) : Player.Listener {
    /** The playback state before the current one, to tell a retry's prepare from a stall */
    private var lastPlaybackState = Player.STATE_IDLE

    /** The viewer paused while a seek was still loading: the pause is sent once the seek settles */
    private var pausedDuringSeek = false

    /**
     * The player failed and has not been prepared again since. A seek made meanwhile leaves the last
     * event at seeked, not error, and the retry is still the play
     */
    private var failedSinceRetry = false

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        media.onMediaItemTransition(mediaItem)
        playback.onMediaItemChanged()
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        ads.onTimelineChanged()
        media.onTimelineChanged()
    }

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        media.onVideoSizeChanged(videoSize)
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        ads.sync()
        when (playbackState) {
            Player.STATE_READY -> {
                media.onReady()
                if (playback.isBuffering) {
                    playback.isBuffering = false
                    // Content that stalled after a break resumes here, with buffered then playing
                    ads.cancelContentResume()
                    playback.buffered()
                    // An ad that loaded after a stall is playing once its frames move. Loaded while
                    // paused, nothing plays
                    if (exoPlayer.playWhenReady) ads.whenAdMoves(playback::playing) else playback.pause()
                }
                if (playback.isSeeking) {
                    playback.isSeeking = false
                    playback.seeked()
                    if (pausedDuringSeek) playback.pause()
                }
                pausedDuringSeek = false
            }

            Player.STATE_BUFFERING -> {
                // Prepared again to play after an error or a stop (the app retrying once the
                // network is back): that is the play. Waiting for isPlaying would send it only once
                // a frame renders, inside the preroll the retry starts with, where it is not sent,
                // and the time spent loading would count as paused
                val retrying = lastPlaybackState == Player.STATE_IDLE
                val failed = failedSinceRetry
                if (retrying) failedSinceRetry = false
                if (exoPlayer.playWhenReady && retrying && (failed ||
                    playback.currentEventState == PlayerEvent.ERROR || playback.currentEventState == PlayerEvent.PAUSE)
                ) {
                    playback.play()
                } else if (!playback.isSeeking && !playback.isBuffering && !ads.endingAfterPostroll) {
                    playback.isBuffering = true
                    playback.buffering()
                }
            }

            Player.STATE_IDLE -> {
                // Stopped in the middle of a stall; after an error the stall is over already
                if (playback.currentEventState == PlayerEvent.BUFFERING) endStall()
                playback.pause()
            }

            Player.STATE_ENDED -> {
                ads.onEnded()
                // A live stream can end without a known duration
                val end = exoPlayer.contentDuration.takeIf { it != C.TIME_UNSET && it > 0 }?.toInt()
                playback.pause(end)
                playback.ended(end)
            }
        }
        lastPlaybackState = playbackState
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        ads.sync()
        if (playWhenReady) {
            pausedDuringSeek = false
            // Playing again while still loading: without this the wait would count as paused
            if (playback.pausedByViewer && exoPlayer.playbackState == Player.STATE_BUFFERING) playback.play()
            return
        }
        if (playback.isSeeking) pausedDuringSeek = true
        // Pausing ends a stall: the player may go on loading, but nobody is waiting for it
        if (playback.isBuffering) endStall()
        playback.pause()
    }

    private fun endStall() {
        playback.isBuffering = false
        playback.buffered()
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int
    ) {
        ads.onPositionDiscontinuity(reason)
        if (!playback.isSeeking && reason == Player.DISCONTINUITY_REASON_SEEK) {
            playback.isSeeking = true
            // A seek is not a pause: dispatch seeking only, so paused time stays accurate
            playback.seeking(oldPosition.positionMs.toInt())
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        // Play, pause and buffering inside an ad break are sent as usual; the SDK marks
        // them as ad time, and a playing inside the break is the ad's impression
        ads.sync()
        // Returning to the content's end after the postroll: it stops and starts only to end
        if (ads.endingAfterPostroll) return
        if (isPlaying) {
            // A seek during playback carries on without a play; after a seek made while paused,
            // playing again is the viewer pressing play
            if (playback.currentEventState != PlayerEvent.SEEKED || playback.pausedByViewer) playback.play()
            if (playback.isSeeking) playback.seeked()
            if (playback.isBuffering) {
                playback.isBuffering = false
                playback.buffered()
            }
            ads.whenAdMoves(playback::playing)
        } else {
            ads.cancelAdStart()
            // Playback stopping because it ended is not the viewer pausing; ended already sent its own pause
            if (exoPlayer.playbackState != Player.STATE_ENDED) playback.pause()
        }
    }

    override fun onRenderedFirstFrame() {
        ads.onRenderedFirstFrame()
    }

    override fun onEvents(player: Player, events: Player.Events) {
        ads.sync()
    }

    override fun onTracksChanged(tracks: Tracks) {
        try {
            val trackGroups = TrackGroupArray(*tracks.groups.map { it.mediaTrackGroup }.toTypedArray())
            media.onTracksChanged(trackGroups)
            bandwidth.onTracksChanged(trackGroups)
        } catch (ex: Exception) {
            media.onTracksUnreadable()
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        // The error ended any seek in progress; the retry's ready is not its seeked
        playback.isSeeking = false
        failedSinceRetry = true
        // An error can happen from any state
        if (playback.currentEventState != PlayerEvent.ERROR) playback.error(error)
    }
}
