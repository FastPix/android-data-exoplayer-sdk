package io.fastpix.exoplayer_data_sdk.ads

import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.source.ads.AdPlaybackState
import com.google.ads.interactivemedia.v3.api.Ad
import com.google.ads.interactivemedia.v3.api.AdError
import com.google.ads.interactivemedia.v3.api.AdErrorEvent
import io.fastpix.data.domain.enums.PlayerEventType
import io.fastpix.data.domain.model.AdModel
import io.fastpix.exoplayer_data_sdk.RecordingSdk
import io.fastpix.exoplayer_data_sdk.SinglePeriodTimeline
import io.fastpix.exoplayer_data_sdk.events.PlaybackEventDispatcher
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import com.google.ads.interactivemedia.v3.api.AdEvent as ImaAdEvent

/** On Robolectric: an ad schedule with playable ads needs android.net.Uri */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdTrackerTest {
    /** A preroll pod of two ads, a midroll at 30s and a postroll, over 60s of content */
    private val schedule = AdPlaybackState("ads", 0L, 30_000_000L, C.TIME_END_OF_SOURCE)
        .withContentDurationUs(60_000_000L)
        .withAdCount(0, 2)
        .withAdDurationsUs(0, 10_000_000L, 5_000_000L)
        // The pod's ads are ready to play, as they are once IMA has loaded their VAST
        .withAvailableAdUri(0, 0, Uri.parse("https://ads.example.com/a.mp4"))
        .withAvailableAdUri(0, 1, Uri.parse("https://ads.example.com/b.mp4"))
        .withAdCount(1, 1)
        .withAdCount(2, 1)

    private val main = StandardTestDispatcher()
    private val recording = RecordingSdk()
    private val exoPlayer = mockk<ExoPlayer>(relaxed = true)
    private var contentResumed = 0
    private val playback = mockk<PlaybackEventDispatcher>(relaxed = true)
    private val tracker = AdTracker(exoPlayer, recording.sink, playback, onContentResumed = { contentResumed++ })

    /** Each event with the ad the SDK would read for it */
    private val sent = mutableListOf<Pair<PlayerEventType, AdModel?>>()
    private val sentTypes get() = sent.map { it.first }

    @OptIn(ExperimentalCoroutinesApi::class)
    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Before
    fun setUp() {
        // The tracker's timed checks (an ad starting to move, IMA's held adPlay, content resuming) run on
        // Main; here they wait for a test to advance the clock, which these tests don't
        Dispatchers.setMain(main)
        useSchedule(schedule)
        every { exoPlayer.currentPeriodIndex } returns 0
        every { exoPlayer.contentDuration } returns C.TIME_UNSET
        every { exoPlayer.isPlaying } returns false
        playContent()
        recording.onDispatch = { sent += it to tracker.currentAd() }
    }

    private fun useSchedule(state: AdPlaybackState) {
        every { exoPlayer.currentTimeline } returns SinglePeriodTimeline(state, periodDurationUs = 60_000_000L)
    }

    private fun playAd(group: Int, index: Int) {
        every { exoPlayer.isPlayingAd } returns true
        every { exoPlayer.currentAdGroupIndex } returns group
        every { exoPlayer.currentAdIndexInAdGroup } returns index
    }

    private fun playContent() {
        every { exoPlayer.isPlayingAd } returns false
    }

    private fun enterFirstPrerollAd() {
        playAd(0, 0)
        tracker.sync()
        sent.clear()
    }

    private fun ad(type: PlayerEventType): AdModel? = sent.single { it.first == type }.second

    /** The ad plays on: its position moves and the tracker's next checks run */
    private fun adMoves(toMs: Long = 100) {
        every { exoPlayer.currentPosition } returns toMs
        main.scheduler.advanceTimeBy(50)
        main.scheduler.runCurrent()
    }

    // Schedule

    @Test
    fun `a schedule with a preroll is signalled once`() {
        tracker.onTimelineChanged()
        tracker.onTimelineChanged()
        assertEquals(listOf(PlayerEventType.prerollScheduled), sentTypes)
        assertNull(ad(PlayerEventType.prerollScheduled))
    }

    @Test
    fun `a schedule without a preroll is not signalled`() {
        useSchedule(AdPlaybackState("ads", 30_000_000L))
        tracker.onTimelineChanged()
        assertTrue(sent.isEmpty())
    }

    // Breaks and ads

    @Test
    fun `entering the preroll opens the break and plays its first ad`() {
        playAd(0, 0)
        tracker.sync()
        assertEquals(
            listOf(PlayerEventType.adBreakStart, PlayerEventType.prerollRequested, PlayerEventType.adPlay),
            sentTypes,
        )
    }

    @Test
    fun `an ad that starts while playback runs is an impression once it moves`() {
        every { exoPlayer.isPlaying } returns true
        playAd(0, 0)
        tracker.sync()
        // ExoPlayer calls an ad playing before its frames move
        assertFalse(PlayerEventType.adImpression in sentTypes)

        adMoves()
        assertEquals(PlayerEventType.adImpression, sentTypes.last())
    }

    @Test
    fun `an ad that ran out rolls into the next ad of the pod`() {
        enterFirstPrerollAd()
        playAd(0, 1)
        tracker.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_AUTO_TRANSITION)

        assertEquals(listOf(PlayerEventType.adEnded, PlayerEventType.adPlay), sentTypes)
        assertEquals(0, ad(PlayerEventType.adEnded)?.assetIndex)
        assertEquals(1, ad(PlayerEventType.adPlay)?.assetIndex)
    }

    @Test
    fun `leaving the last ad closes the break and resumes content`() {
        enterFirstPrerollAd()
        playContent()
        tracker.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_AUTO_TRANSITION)

        assertEquals(listOf(PlayerEventType.adEnded, PlayerEventType.adBreakEnd), sentTypes)
        assertEquals(1, contentResumed)
    }

    @Test
    fun `an ad that ended as content failed still ends`() {
        enterFirstPrerollAd()
        playContent()
        // One player update: the timeline changes first, then the reason the ad was left
        tracker.onTimelineChanged()
        assertFalse(PlayerEventType.adBreakEnd in sentTypes)
        tracker.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_AUTO_TRANSITION)
        assertEquals(listOf(PlayerEventType.adEnded, PlayerEventType.adBreakEnd), sentTypes.filter { it != PlayerEventType.prerollScheduled })
    }

    @Test
    fun `a break closes at the end of the update when no reason comes`() {
        enterFirstPrerollAd()
        playContent()
        tracker.onTimelineChanged()
        tracker.sync()
        assertEquals(PlayerEventType.adBreakEnd, sentTypes.last())
    }

    // Breaks that failed to load

    /** Content past the preroll, the midroll at 30 s failed to load */
    private fun midrollFails(atMs: Long = 26_000) {
        every { exoPlayer.isPlaying } returns true
        every { exoPlayer.contentPosition } returns atMs
        useSchedule(schedule.withAdLoadError(1, 0))
        tracker.onImaAdEvent(loadError())
        tracker.onTimelineChanged()
        sent.clear()
    }

    private fun contentReaches(ms: Long) {
        every { exoPlayer.contentPosition } returns ms
        main.scheduler.advanceTimeBy(150)
        main.scheduler.runCurrent()
    }

    private fun loadError(): ImaAdEvent {
        val otherAd = imaAd(position = 9)
        return mockk {
            every { ad } returns otherAd
            every { type } returns ImaAdEvent.AdEventType.LOG
            every { adData } returns mapOf("type" to "adLoadError", "errorCode" to "1009", "errorMessage" to "no ads")
        }
    }

    @Test
    fun `a midroll that failed to load is one adError once content passes it`() {
        midrollFails()
        contentReaches(30_100)
        assertTrue(sent.isEmpty())

        contentReaches(30_600)
        contentReaches(31_000)
        tracker.onTimelineChanged()
        contentReaches(32_000)
        assertEquals(listOf(PlayerEventType.adError), sentTypes)
        val error = ad(PlayerEventType.adError)
        assertEquals("adgroup-1", error?.breakId)
        assertEquals("midroll", error?.breakPosition)
        assertEquals("1009", error?.errorCode)
        assertEquals("ima", error?.errorSource)
    }

    @Test
    fun `a failed midroll the viewer never reaches is not reported`() {
        midrollFails()
        contentReaches(28_000)
        tracker.onRelease()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `leaving while content is stopped at a failed midroll reports it`() {
        midrollFails()
        every { exoPlayer.isPlaying } returns false
        contentReaches(30_000)
        assertTrue(sent.isEmpty())
        tracker.onRelease()
        assertEquals(listOf(PlayerEventType.adError), sentTypes)
    }

    @Test
    fun `a failed postroll is reported when content ends`() {
        every { exoPlayer.contentPosition } returns 60_000
        useSchedule(schedule.withAdLoadError(2, 0))
        tracker.onTimelineChanged()
        sent.clear()
        tracker.onEnded()
        assertEquals("postroll", ad(PlayerEventType.adError)?.breakPosition)
    }

    /** IMA's log of an ad it dropped because it did not start in time */
    private fun gaveUp(offsetSeconds: Double, position: Int = 1): ImaAdEvent {
        val dropped = imaAd(position = position)
        val info = dropped.adPodInfo
        every { info.timeOffset } returns offsetSeconds
        return mockk {
            every { ad } returns dropped
            every { type } returns ImaAdEvent.AdEventType.LOG
            every { adData } returns mapOf("type" to "adPlayError", "errorCode" to "402", "errorMessage" to "timeout of 8 seconds")
        }
    }

    @Test
    fun `a postroll IMA gave up on before it opened is one adError when content ends`() {
        contentReaches(59_900)
        tracker.onImaAdEvent(gaveUp(-1.0))
        // ExoPlayer marks it skipped and content runs to its end
        useSchedule(schedule.withSkippedAdGroup(2))
        tracker.onTimelineChanged()
        assertTrue(PlayerEventType.adError !in sentTypes)

        tracker.onEnded()
        tracker.onEnded()
        val error = ad(PlayerEventType.adError)
        assertEquals("postroll", error?.breakPosition)
        assertEquals("402", error?.errorCode)
        assertEquals("timeout of 8 seconds", error?.errorMessage)
        assertEquals("ima", error?.errorSource)
    }

    @Test
    fun `an ad IMA gave up on while it was loading failed, it was not skipped`() {
        enterFirstPrerollAd()
        tracker.onImaAdEvent(gaveUp(0.0))
        useSchedule(schedule.withSkippedAdGroup(0))
        playContent()
        tracker.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_SKIP)
        assertEquals(listOf(PlayerEventType.adError, PlayerEventType.adBreakEnd), sentTypes - PlayerEventType.adPlay)
        assertEquals("402", ad(PlayerEventType.adError)?.errorCode)
        assertEquals("adgroup-0:0", ad(PlayerEventType.adError)?.assetId)
    }

    @Test
    fun `the pod goes on after an ad IMA gave up on`() {
        enterFirstPrerollAd()
        tracker.onImaAdEvent(gaveUp(0.0))
        playAd(0, 1)
        tracker.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_SKIP)
        playContent()
        tracker.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_AUTO_TRANSITION)
        assertEquals(
            listOf(PlayerEventType.adError, PlayerEventType.adPlay, PlayerEventType.adEnded, PlayerEventType.adBreakEnd),
            sentTypes,
        )
    }

    @Test
    fun `an ad failure IMA both reports and logs is one adError`() {
        val error = mockk<AdErrorEvent> {
            every { error } returns AdError(AdError.AdErrorType.PLAY, AdError.AdErrorCode.VAST_MEDIA_LOAD_TIMEOUT, "timeout")
        }
        enterFirstPrerollAd()
        tracker.onImaAdError(error)
        tracker.onImaAdEvent(gaveUp(0.0))
        tracker.onImaAdError(error)
        assertEquals(1, sentTypes.count { it == PlayerEventType.adError })
    }

    @Test
    fun `a break IMA already sent an error for is not reported twice`() {
        every { exoPlayer.isPlaying } returns true
        every { exoPlayer.contentPosition } returns 26_000
        tracker.onTimelineChanged()
        tracker.onImaAdError(mockk { every { error } returns mockk(relaxed = true) })
        useSchedule(schedule.withAdLoadError(1, 0))
        tracker.onTimelineChanged()
        contentReaches(31_000)
        assertEquals(1, sentTypes.count { it == PlayerEventType.adError })
    }

    @Test
    fun `an ad that failed while its break was open is not reported again as a failed break`() {
        playAd(1, 0)
        tracker.sync()
        useSchedule(schedule.withAdLoadError(1, 0))
        playContent()
        tracker.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_SKIP)
        every { exoPlayer.isPlaying } returns true
        sent.clear()
        tracker.onTimelineChanged()
        contentReaches(31_000)
        assertFalse(PlayerEventType.adError in sentTypes)
    }

    // An ad that failed inside its open break (Gowtham's 0a880e06)

    private fun midrollAdFailsWhileOpen() {
        playAd(1, 0)
        tracker.sync()
        sent.clear()
        useSchedule(schedule.withAdLoadError(1, 0))
        playContent()
        tracker.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_SKIP)
    }

    @Test
    fun `an ad that failed to load inside its open break is one adError`() {
        // IMA only logs it: adLoadError, no ad error event
        tracker.onImaAdEvent(loadError())
        midrollAdFailsWhileOpen()
        assertEquals(listOf(PlayerEventType.adError, PlayerEventType.adBreakEnd), sentTypes)
        val error = ad(PlayerEventType.adError)
        assertEquals("1009", error?.errorCode)
        assertEquals("adgroup-1", error?.breakId)
        assertEquals("ima", error?.errorSource)

        every { exoPlayer.isPlaying } returns true
        tracker.onTimelineChanged()
        contentReaches(31_000)
        assertEquals(1, sentTypes.count { it == PlayerEventType.adError })
    }

    @Test
    fun `an ad that failed inside its break with no reason logged still gets an adError`() {
        midrollAdFailsWhileOpen()
        assertEquals("The ad failed to load", ad(PlayerEventType.adError)?.errorMessage)
    }

    @Test
    fun `an ad failure IMA reported while its break was open is not sent again on leaving it`() {
        playAd(1, 0)
        tracker.sync()
        tracker.onImaAdError(mockk { every { error } returns mockk(relaxed = true) })
        useSchedule(schedule.withAdLoadError(1, 0))
        playContent()
        tracker.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_SKIP)
        assertEquals(1, sentTypes.count { it == PlayerEventType.adError })
    }

    // A failed break content stopped at, then the viewer seeked away (Gowtham's 0a880e06)

    /** Midrolls at 30 s and 40 s; the 30 s one failed to load, and content (offline too) stopped at its cue */
    private fun contentStopsAtFailedMidroll() {
        useSchedule(
            AdPlaybackState("ads", 0L, 30_000_000L, 40_000_000L)
                .withContentDurationUs(60_000_000L)
                .withAdCount(0, 1).withAdCount(1, 1).withAdCount(2, 1)
                .withAdLoadError(1, 0)
        )
        every { exoPlayer.isPlaying } returns true
        every { exoPlayer.contentPosition } returns 26_000
        tracker.onImaAdEvent(loadError())
        tracker.onTimelineChanged()
        every { exoPlayer.isPlaying } returns false
        contentReaches(30_018)
        sent.clear()
    }

    @Test
    fun `a failed break content stopped at is reported when the viewer seeks past the next one`() {
        contentStopsAtFailedMidroll()
        every { exoPlayer.isPlaying } returns true
        contentReaches(45_000)
        assertEquals(listOf(PlayerEventType.adError), sentTypes)
        assertEquals("adgroup-1", ad(PlayerEventType.adError)?.breakId)
        assertEquals("1009", ad(PlayerEventType.adError)?.errorCode)
    }

    @Test
    fun `a failed break content stopped at is reported when the viewer seeks back and leaves`() {
        contentStopsAtFailedMidroll()
        contentReaches(10_000)
        tracker.onRelease()
        assertEquals(listOf(PlayerEventType.adError), sentTypes)
    }

    @Test
    fun `a failed break a seek jumped over is still not reported`() {
        useSchedule(
            AdPlaybackState("ads", 0L, 30_000_000L, 40_000_000L)
                .withContentDurationUs(60_000_000L)
                .withAdCount(0, 1).withAdCount(1, 1).withAdCount(2, 1)
                .withAdLoadError(1, 0)
        )
        every { exoPlayer.isPlaying } returns true
        every { exoPlayer.contentPosition } returns 26_000
        tracker.onImaAdEvent(loadError())
        tracker.onTimelineChanged()
        contentReaches(27_000)
        sent.clear()
        contentReaches(45_000)
        tracker.onRelease()
        assertFalse(PlayerEventType.adError in sentTypes)
    }

    @Test
    fun `an ad skipped through the player is skipped, not ended`() {
        enterFirstPrerollAd()
        playContent()
        tracker.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_SKIP)
        assertEquals(listOf(PlayerEventType.adSkipped, PlayerEventType.adBreakEnd), sentTypes)
    }

    @Test
    fun `an ad left by a seek is cancelled`() {
        enterFirstPrerollAd()
        playContent()
        tracker.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_SEEK)
        assertEquals(listOf(PlayerEventType.adCanceled, PlayerEventType.adBreakEnd), sentTypes)
    }

    @Test
    fun `moving to the next ad of the pod does not resume content`() {
        enterFirstPrerollAd()
        playAd(0, 1)
        tracker.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_AUTO_TRANSITION)
        assertEquals(0, contentResumed)
    }

    @Test
    fun `nothing changes while the ad position stays the same`() {
        enterFirstPrerollAd()
        tracker.sync()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `nothing is tracked once released`() {
        recording.sink.isReleased = true
        playAd(0, 0)
        tracker.sync()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `the ad is only readable during its own dispatch`() {
        playAd(0, 0)
        tracker.sync()
        assertNull(tracker.currentAd())
    }

    @Test
    fun `a first frame during an ad is its impression once the ad moves`() {
        enterFirstPrerollAd()
        every { exoPlayer.isPlaying } returns true
        tracker.onRenderedFirstFrame()
        assertTrue(sent.isEmpty())

        adMoves()
        assertEquals(listOf(PlayerEventType.adImpression), sentTypes)
    }

    @Test
    fun `a first frame while the ad is still loading is not an impression`() {
        enterFirstPrerollAd()
        tracker.onRenderedFirstFrame()
        adMoves()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `a first frame during content is not an impression`() {
        tracker.onRenderedFirstFrame()
        assertTrue(sent.isEmpty())
    }

    // The ad model

    @Test
    fun `a preroll ad describes its break and asset`() {
        playAd(0, 1)
        tracker.sync()
        val model = ad(PlayerEventType.adPlay)!!

        assertEquals("adgroup-0", model.breakId)
        assertEquals("preroll", model.breakPosition)
        assertEquals(0L, model.timeOffset)
        assertEquals(15_000L, model.breakDuration)
        assertEquals("adgroup-0:1", model.assetId)
        assertEquals(1, model.assetIndex)
        assertEquals(5_000L, model.assetDuration)
    }

    @Test
    fun `a break is named by its group, and unknown durations are left out`() {
        playAd(1, 0)
        tracker.sync()
        val model = ad(PlayerEventType.adPlay)!!

        assertEquals("adgroup-1", model.breakId)
        assertEquals("midroll", model.breakPosition)
        assertEquals(30_000L, model.timeOffset)
        assertNull(model.breakDuration)
        assertNull(model.assetDuration)
    }

    @Test
    fun `a postroll sits at the end of the content`() {
        playAd(2, 0)
        tracker.sync()
        val model = ad(PlayerEventType.adPlay)!!

        assertEquals("postroll", model.breakPosition)
        assertEquals(60_000L, model.timeOffset)
    }

    @Test
    fun `a midroll break does not count as a preroll request`() {
        playAd(1, 0)
        tracker.sync()
        assertFalse(PlayerEventType.prerollRequested in sentTypes)
    }

    // IMA

    @Test
    fun `an ads request carries its tag, which later ads inherit`() {
        tracker.onAdsRequested("https://ads.example.com/vmap")
        val request = ad(PlayerEventType.adRequest)!!
        assertEquals("https://ads.example.com/vmap", request.tagUrl)

        playAd(1, 0)
        tracker.sync()
        // IMA's adPlay waits for IMA to describe the ad, at most a second
        assertFalse(PlayerEventType.adPlay in sentTypes)
        main.scheduler.advanceTimeBy(1_001)
        main.scheduler.runCurrent()
        assertEquals("https://ads.example.com/vmap", ad(PlayerEventType.adPlay)?.tagUrl)
    }

    @Test
    fun `an IMA ad's adPlay is sent as soon as IMA describes that ad`() {
        tracker.onAdsRequested("https://ads.example.com/vmap")
        playAd(0, 0)
        tracker.sync()
        tracker.onImaAdEvent(imaEvent(ImaAdEvent.AdEventType.LOADED, imaAd()))
        assertEquals("ad-1", ad(PlayerEventType.adPlay)?.adId)
    }

    /** IMA plays the pod's first ad, then ExoPlayer rolls into the second, which is moving at once */
    private fun rollIntoSecondImaAd() {
        tracker.onAdsRequested("https://ads.example.com/vmap")
        every { exoPlayer.isPlaying } returns true
        playAd(0, 0)
        tracker.sync()
        tracker.onImaAdEvent(imaEvent(ImaAdEvent.AdEventType.LOADED, imaAd()))
        adMoves(10_000)
        sent.clear()
        every { exoPlayer.currentPosition } returns 0L
        playAd(0, 1)
        tracker.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_AUTO_TRANSITION)
        adMoves()
    }

    @Test
    fun `the next IMA ad of a pod starts once IMA describes it`() {
        rollIntoSecondImaAd()
        // Moving, but IMA has only described the ad before it
        assertEquals(listOf(PlayerEventType.adEnded), sentTypes)

        tracker.onImaAdEvent(imaEvent(ImaAdEvent.AdEventType.LOADED, imaAd(position = 2, id = "ad-2")))
        adMoves(120)
        assertEquals(listOf(PlayerEventType.adEnded, PlayerEventType.adPlay, PlayerEventType.adImpression), sentTypes)
        assertEquals("ad-1", ad(PlayerEventType.adEnded)?.adId)
        assertEquals("ad-2", ad(PlayerEventType.adPlay)?.adId)
        assertEquals("ad-2", ad(PlayerEventType.adImpression)?.adId)
    }

    @Test
    fun `an ad IMA never describes still starts, shortly`() {
        rollIntoSecondImaAd()
        main.scheduler.advanceTimeBy(300)
        main.scheduler.runCurrent()
        assertEquals(listOf(PlayerEventType.adEnded, PlayerEventType.adPlay, PlayerEventType.adImpression), sentTypes)
        assertNull(ad(PlayerEventType.adPlay)?.adId)
    }

    @Test
    fun `IMA's started event is the impression and carries the VAST metadata`() {
        enterFirstPrerollAd()
        tracker.onImaAdEvent(imaEvent(ImaAdEvent.AdEventType.STARTED, imaAd()))

        assertEquals(listOf(PlayerEventType.adImpression), sentTypes)
        val model = ad(PlayerEventType.adImpression)!!
        assertEquals("ad-1", model.adId)
        assertEquals("creative-1", model.creativeId)
        assertEquals("GDFP", model.adSystem)
        assertEquals(5.0, model.skipTimeOffset!!, 0.0)
        assertEquals(listOf("wrapper-ad"), model.wrapperAdIds)
    }

    @Test
    fun `other IMA events only update the VAST metadata`() {
        enterFirstPrerollAd()
        tracker.onImaAdEvent(imaEvent(ImaAdEvent.AdEventType.LOADED, imaAd(position = 2)))
        assertTrue(sent.isEmpty())

        playAd(0, 1)
        tracker.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_AUTO_TRANSITION)
        assertEquals("ad-1", ad(PlayerEventType.adPlay)?.adId)
    }

    @Test
    fun `an unskippable ad reports no skip offset`() {
        tracker.onAdsRequested("https://ads.example.com/vmap")
        enterFirstPrerollAd()
        tracker.onImaAdEvent(imaEvent(ImaAdEvent.AdEventType.STARTED, imaAd(skipTimeOffset = -1.0)))
        assertNull(ad(PlayerEventType.adImpression)?.skipTimeOffset)
    }

    @Test
    fun `an IMA error outside a break reports the ad tag`() {
        tracker.onAdsRequested("https://ads.example.com/vmap")
        sent.clear()
        val error = mockk<AdError> {
            every { errorType } returns AdError.AdErrorType.PLAY
            every { errorCodeNumber } returns 1009
            every { message } returns "VAST response was empty"
        }
        tracker.onImaAdError(mockk<AdErrorEvent> { every { this@mockk.error } returns error })

        val model = ad(PlayerEventType.adError)!!
        assertEquals("1009", model.errorCode)
        assertEquals("VAST response was empty", model.errorMessage)
        assertEquals("ima", model.errorSource)
        assertEquals(true, model.errorFatal)
        assertEquals("https://ads.example.com/vmap", model.tagUrl)
    }

    // Ad media

    @Test
    fun `an ad's first media load is its asset URL`() {
        tracker.onAdMediaLoadStarted(0, 1, "https://ads.example.com/ad-2.mp4")
        tracker.onAdMediaLoadStarted(0, 1, "https://ads.example.com/ad-2-retry.mp4")
        playAd(0, 1)
        tracker.sync()
        assertEquals("https://ads.example.com/ad-2.mp4", ad(PlayerEventType.adPlay)?.assetUrl)
    }

    @Test
    fun `an ad whose media has not loaded has no asset URL`() {
        tracker.onAdMediaLoadStarted(0, 0, "https://ads.example.com/ad-1.mp4")
        playAd(0, 1)
        tracker.sync()
        assertNull(ad(PlayerEventType.adPlay)?.assetUrl)
    }

    /** An IMA ad of the preroll pod, at [position] (from 1) */
    private fun imaAd(skipTimeOffset: Double = 5.0, position: Int = 1, id: String = "ad-1"): Ad = mockk {
        every { adPodInfo } returns mockk {
            every { adPosition } returns position
            every { timeOffset } returns 0.0
        }
        every { adId } returns id
        every { creativeId } returns "creative-1"
        every { advertiserName } returns "Acme"
        every { dealId } returns ""
        every { this@mockk.skipTimeOffset } returns skipTimeOffset
        every { adWrapperIds } returns arrayOf("wrapper-ad")
        every { adWrapperCreativeIds } returns emptyArray()
        every { adWrapperSystems } returns emptyArray()
        every { adSystem } returns "GDFP"
    }

    private fun imaEvent(type: ImaAdEvent.AdEventType, ad: Ad): ImaAdEvent = mockk {
        every { this@mockk.type } returns type
        every { this@mockk.ad } returns ad
    }
}
