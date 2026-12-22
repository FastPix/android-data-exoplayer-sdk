package io.fastpix.exoplayer_data_sdk

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import com.google.ads.interactivemedia.v3.api.AdErrorEvent
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.ui.PlayerView
import com.google.android.exoplayer2.ui.StyledPlayerView
import io.fastpix.data.FastPixAnalytics
import io.fastpix.data.domain.SDKConfiguration
import io.fastpix.data.domain.listeners.PlayerListener
import io.fastpix.data.domain.model.AdDataDetails
import io.fastpix.data.domain.model.AdModel
import io.fastpix.data.domain.model.ApplicationDataDetails
import io.fastpix.data.domain.model.BandwidthModel
import io.fastpix.data.domain.model.CustomDataDetails
import io.fastpix.data.domain.model.ErrorModel
import io.fastpix.data.domain.model.PlayerDataDetails
import io.fastpix.data.domain.model.VideoDataDetails
import io.fastpix.data.domain.model.ViewerDataDetails
import io.fastpix.exoplayer_data_sdk.ads.AdTracker
import io.fastpix.exoplayer_data_sdk.events.PlaybackEventDispatcher
import io.fastpix.exoplayer_data_sdk.events.PulseScheduler
import io.fastpix.exoplayer_data_sdk.listeners.AnalyticsEventRouter
import io.fastpix.exoplayer_data_sdk.listeners.PlayerStateRouter
import io.fastpix.exoplayer_data_sdk.media.ContentMediaTracker
import io.fastpix.exoplayer_data_sdk.media.contentPlayhead
import io.fastpix.exoplayer_data_sdk.network.BandwidthMetricDispatcher
import io.fastpix.exoplayer_data_sdk.network.BandwidthMetricHls
import io.fastpix.data.utils.Logger
import io.fastpix.exoplayer_data_sdk.events.EventSink
import io.fastpix.exoplayer_data_sdk.events.TAG
import io.fastpix.exoplayer_data_sdk.sdkInfo.FastPixExoplayerLibraryInfo
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import com.google.ads.interactivemedia.v3.api.AdEvent as ImaAdEvent

/**
 * FastPix ExoPlayer wrapper that automatically integrates with FastPixDataSDK
 * This wrapper provides a seamless integration between ExoPlayer and FastPix analytics
 */
class FastPixBaseExoPlayer(
    val context: Context,
    val playerView: View,
    private val exoPlayer: ExoPlayer,
    private val workSpaceId: String,
    private val beaconUrl: String? = null,
    private val enableLogging: Boolean = false,
    private val playerDataDetails: PlayerDataDetails? = null,
    private val videoDataDetails: VideoDataDetails? = null,
    private val customDataDetails: CustomDataDetails? = null,
    private val applicationDataDetails: ApplicationDataDetails? = null,
    private val viewerDataDetails: ViewerDataDetails? = null,
    /** The view's ad details from the app's ad server or VAST, sent on viewBegin and viewCompleted */
    private val adDataDetails: AdDataDetails? = null,
    /**
     * Classifies a player error for the app: true for a business rule (geo-block, entitlement),
     * false for a technical fault, null when the app can't tell. Null classifier = unclassified
     */
    private val errorClassifier: ((PlaybackException) -> Boolean?)? = null,
    /**
     * Whether the app's player controls are enabled. Needed when the app draws its own controls
     * (PlayerView use_controller = false); without it a custom UI reports nothing rather than false
     */
    private val controlsEnabled: (() -> Boolean?)? = null,
    /** Whether the app starts playback on its own (playWhenReady at load); null when unknown */
    private val autoPlay: Boolean? = null,
    /**
     * The [RequestTiming] attached to the player's data source, for each request's response start
     * (time to first byte). Without it requestCompleted has no response start
     */
    private val requestTiming: RequestTiming? = null,
) : PlayerListener {

    /**
     * The constructor as published in 1.1.4, kept so apps compiled against it still link. Hidden,
     * so new code resolves to the constructor above
     */
    @Deprecated("Kept for binary compatibility with 1.1.4", level = DeprecationLevel.HIDDEN)
    constructor(
        context: Context,
        playerView: View,
        exoPlayer: ExoPlayer,
        workSpaceId: String,
        beaconUrl: String? = null,
        enableLogging: Boolean = false,
        playerDataDetails: PlayerDataDetails? = null,
        videoDataDetails: VideoDataDetails? = null,
        customDataDetails: CustomDataDetails? = null,
    ) : this(
        context, playerView, exoPlayer, workSpaceId, beaconUrl, enableLogging,
        playerDataDetails, videoDataDetails, customDataDetails, applicationDataDetails = null,
    )

    private val playerInstanceId: String = UUID.randomUUID().toString()
    private val releaseStarted = AtomicBoolean(false)
    private val videoIdForLogs: String? get() = videoDataDetails?.videoId

    private val sink = EventSink()
    private val pulse = PulseScheduler(sink)
    private val playback = PlaybackEventDispatcher(sink, pulse, exoPlayer, enableLogging, errorClassifier)
    private val media = ContentMediaTracker(exoPlayer, videoDataDetails)
    private val bandwidth = BandwidthMetricDispatcher(sink, BandwidthMetricHls(exoPlayer, media))
    private val ads = AdTracker(exoPlayer, sink, playback, onContentResumed = playback::onContentResumed)
    private val analyticsListener = AnalyticsEventRouter(media, playback, bandwidth, ads, requestTiming)
    private val playerListener = PlayerStateRouter(exoPlayer, media, playback, ads, bandwidth)

    init {
        // An IMA ad's adPlay held for its VAST details goes out before any later playback event
        playback.beforeEvent = ads::flushImaPlay
        Logger.log(
            TAG,
            "SESSION_CREATED: videoId=${videoIdForLogs ?: "none"} playerInstanceId=$playerInstanceId"
        )
        exoPlayer.addAnalyticsListener(analyticsListener)
        exoPlayer.addListener(playerListener)
        val sdkConfiguration = SDKConfiguration(
            workspaceId = workSpaceId,
            beaconUrl = beaconUrl,
            playerData = playerDataDetails ?: PlayerDataDetails(
                "Exoplayer",
                "2.19.1"
            ),
            videoData = videoDataDetails,
            playerListener = this,
            enableLogging = enableLogging,
            customData = customDataDetails,
            applicationData = applicationDataDetails,
            viewerData = viewerDataDetails,
            adData = adDataDetails,
        )
        FastPixAnalytics.initialize(sdkConfiguration, context)
        // The SDK tracks one player at a time: if another player is already tracked, this one stays
        // untracked, sends nothing, and never releases the other player's view
        sink.sdk = FastPixAnalytics.getSDK()?.takeIf { it.isTracking(this) }
        if (sink.sdk == null) {
            Logger.logWarning(TAG, "Another player is already tracked; this player is not tracked")
        } else {
            playback.viewBegin()
            playback.playerReady()
            // With autoplay off, play waits for the viewer to press play (onIsPlayingChanged)
            if (exoPlayer.playWhenReady) playback.play()
        }
    }

    // Ads

    /** Call when the player requests ads (an IMA ad tag or VMAP) for the current media item */
    fun onAdsRequested(tagUrl: String) = ads.onAdsRequested(tagUrl)

    /**
     * Forward from ImaAdsLoader.Builder.setAdEventListener. IMA contributes the VAST metadata and
     * its own impression; breaks and ads themselves are read from the player
     */
    fun onImaAdEvent(event: ImaAdEvent) = ads.onImaAdEvent(event)

    /** Forward from ImaAdsLoader.Builder.setAdErrorListener */
    fun onImaAdError(event: AdErrorEvent) = ads.onImaAdError(event)

    fun release() {
        // release() is final. Core releases whichever player it tracks at the time, so a second
        // call must not reach it: it would end the view of a player tracked since. Atomic, so two
        // calls at the same moment release at most once
        if (!releaseStarted.compareAndSet(false, true)) return
        Logger.log(
            TAG,
            "onPlayerRelease(): begin playerInstanceId=$playerInstanceId videoId=${videoIdForLogs ?: "none"}"
        )
        // Before the view ends: a break content stopped at whose ads failed is reported now
        ads.onRelease()
        sink.isReleased = true
        pulse.cancel()
        ads.reset()
        if (sink.sdk != null) {
            FastPixAnalytics.release()
        }
        media.reset()
        playback.reset()
        bandwidth.reset()
        stopListening()
        Logger.log(TAG, "onPlayerRelease(): complete")
    }

    /** An app that plays its next video on the same player would otherwise collect a listener per view */
    private fun stopListening() {
        try {
            exoPlayer.removeListener(playerListener)
            exoPlayer.removeAnalyticsListener(analyticsListener)
        } catch (e: Exception) {
            // Called from another thread than the player's: the listeners stay, and send nothing
            Logger.log(TAG, "Player listeners not removed: ${e.message}")
        }
    }

    // PlayerListener: what the SDK reads from the player when it builds a beacon

    override fun playerHeight(): Int? = ceil(playerView.height / context.resources.displayMetrics.density).toInt()

    override fun playerWidth(): Int? = ceil(playerView.width / context.resources.displayMetrics.density).toInt()

    /** playerWidth and playerHeight are in dp; scaling needs the player's pixels on screen */
    override fun playerPixelDensity(): Float? = context.resources.displayMetrics.density

    override fun videoSourceWidth(): Int? = media.videoSourceWidth

    override fun videoSourceHeight(): Int? = media.videoSourceHeight

    /**
     * The content playhead. During an ad, currentPosition is the position inside the ad, which
     * content metrics (playback time, seeks, scaling) would read as content jumping around;
     * contentPosition holds the content position where the break interrupts it. Held at the
     * duration once content ends
     */
    override fun playHeadTime(): Int? = contentPlayhead(
        exoPlayer.contentPosition,
        exoPlayer.contentDuration,
        exoPlayer.isCurrentMediaItemLive,
    )

    override fun adPlayheadTime(): Long? = ads.adPlayheadTime()

    override fun mimeType(): String? = media.mimeType()

    override fun sourceFps(): Int? = media.frameRate

    override fun sourceAdvertisedBitrate(): String? = media.bitRate

    override fun sourceAdvertiseFrameRate(): Int? = media.frameRate

    override fun declaredFrameRate(): Double? = media.declaredFrameRate

    /**
     * The content's duration: during an ad, duration is the ad's. Null until it is known
     * (C.TIME_UNSET would narrow to 1)
     */
    override fun sourceDuration(): Int? =
        exoPlayer.contentDuration.takeIf { it != C.TIME_UNSET && it > 0 }?.toInt()

    override fun isPause(): Boolean? = !exoPlayer.isPlaying

    override fun isAutoPlay(): Boolean? = autoPlay

    override fun preLoad(): Boolean? = false

    override fun isBuffering(): Boolean? = exoPlayer.playbackState == Player.STATE_BUFFERING

    override fun playerCodec(): String? = media.playerCodec

    override fun sourceHostName(): String? =
        exoPlayer.currentMediaItem?.localConfiguration?.uri?.toString()

    override fun getPlayerError(): ErrorModel = playback.playerError()

    override fun getVideoCodec(): String? = media.codec

    override fun getSoftwareName(): String? = FastPixExoplayerLibraryInfo.SDK_NAME

    override fun getSoftwareVersion(): String? = FastPixExoplayerLibraryInfo.SDK_VERSION

    override fun isLive(): Boolean? = exoPlayer.isCurrentMediaItemLive

    override fun sourceUrl(): String? = media.sourceUrl()

    /**
     * Fullscreen means the player fills the window, whatever the orientation: a landscape phone
     * with a small player is not fullscreen. Reading the orientation instead lagged a pulse behind
     * entering and leaving fullscreen. Null before the player is laid out
     */
    override fun isFullScreen(): Boolean? {
        val root = playerView.rootView ?: return null
        if (playerView.width <= 0 || root.width <= 0) return null
        return playerView.width >= root.width * 0.95 && playerView.height >= root.height * 0.9
    }

    // ExoPlayer has no mute flag of its own: Player.mute() sets the volume to 0, so that is its mute state
    override fun isMuted(): Boolean? = exoPlayer.volume == 0f

    override fun volumeLevel(): Double? = exoPlayer.volume.toDouble()

    override fun playbackRate(): Double? = exoPlayer.playbackParameters.speed.toDouble()

    override fun isLooping(): Boolean? = exoPlayer.repeatMode != Player.REPEAT_MODE_OFF

    // useController = false can mean "custom controls", so only true is trusted from the player view
    override fun areControlsEnabled(): Boolean? =
        controlsEnabled?.invoke() ?: viewUsesController()?.takeIf { it }

    /** ExoPlayer 2.19.1 has two player views: StyledPlayerView and the older PlayerView */
    @Suppress("DEPRECATION")
    private fun viewUsesController(): Boolean? = when (playerView) {
        is StyledPlayerView -> playerView.useController
        is PlayerView -> playerView.useController
        else -> null
    }

    override fun isPictureInPicture(): Boolean? = context.findActivity()?.isInPictureInPictureMode

    override fun isSubtitlesOn(): Boolean? = media.viewerSubtitleFormat() != null

    override fun subtitlesLanguageCode(): String? = media.viewerSubtitleFormat()?.language

    override fun audioLanguageCode(): String? = media.contentFormat(C.TRACK_TYPE_AUDIO)?.language

    /** The content's buffer: during an ad, bufferedPosition and currentPosition are the ad's */
    override fun bufferLength(): Long? =
        (exoPlayer.contentBufferedPosition - exoPlayer.contentPosition).coerceAtLeast(0L)

    override fun programDateTime(): Long? = media.programDateTime()

    override fun audioCodec(): String? = media.contentFormat(C.TRACK_TYPE_AUDIO)?.codecs

    override fun audioBitrate(): Int? = media.audioBitrate()

    override fun dynamicRangeType(): String? = media.dynamicRangeType()

    override fun renditionName(): String? = media.renditionName()

    override fun currentAd(): AdModel? = ads.currentAd()

    override fun getBandWidthData(): BandwidthModel = bandwidth.bandwidthModel()
}

private fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
