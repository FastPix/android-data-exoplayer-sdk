package io.fastpix.exoplayer_data_sdk.ads

import com.google.ads.interactivemedia.v3.api.Ad
import com.google.ads.interactivemedia.v3.api.AdError
import com.google.ads.interactivemedia.v3.api.AdErrorEvent
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.source.ads.AdPlaybackState
import io.fastpix.data.domain.enums.PlayerEventType
import io.fastpix.data.domain.model.AdModel
import io.fastpix.data.utils.Logger
import io.fastpix.exoplayer_data_sdk.events.EventSink
import io.fastpix.exoplayer_data_sdk.events.PlaybackEventDispatcher
import io.fastpix.exoplayer_data_sdk.events.TAG
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import com.google.ads.interactivemedia.v3.api.AdEvent as ImaAdEvent

/**
 * Ad tracking. Breaks and ads are read from the player's ad schedule; IMA adds its VAST metadata
 * on top. ExoPlayer 2.19.1 has no HLS interstitials, so IMA is the only ad source
 */
internal class AdTracker(
    private val exoPlayer: ExoPlayer,
    private val sink: EventSink,
    private val playback: PlaybackEventDispatcher,
    /** Called when the last ad of a break is left and content plays again */
    private val onContentResumed: () -> Unit,
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var currentImaAd: Ad? = null
    private var adTagUrl: String? = null
    /** Ad group and index being played, or null during content */
    private var currentAdSlot: Pair<Int, Int>? = null
    private var lastDiscontinuityReason: Int? = null
    private var prerollScheduledSignalled = false
    /** IMA's ad response (its schedule) has been reported for the current ad tag request */
    private var imaResponseSignalled = false
    /** Media URI of each ad, by ad group and index, from the ad's first media load */
    private val adMediaUris = mutableMapOf<Pair<Int, Int>, String>()
    /** The ad of the ad event being dispatched; read by currentAd() for the duration of that dispatch */
    private var dispatchingAd: AdModel? = null

    /** Back from an ad break; sends content's playing if it resumes without a stall */
    private var contentResumeJob: Job? = null
    /**
     * An ad the player calls playing whose position has not moved yet: its start (adPlaying, the
     * impression) waits in [pendingAdStart] until it does
     */
    private var adStartJob: Job? = null
    private val pendingAdStart = mutableListOf<() -> Unit>()
    /**
     * An IMA ad's adPlay, held until IMA describes that ad (its LOADED event, which comes just after
     * ExoPlayer starts the ad), so the row carries the ad's VAST details. Any other event sends it first
     */
    private var heldImaPlay: Pair<Int, Int>? = null
    private var heldImaPlayJob: Job? = null
    /** The ad IMA already reported skipped, so the player's skip transition out of it isn't sent again */
    private var skipReportedFor: Pair<Int, Int>? = null
    /** The ad IMA gave up playing, already sent as adError: the player leaves it as if it had been skipped */
    private var gaveUpOn: Pair<Int, Int>? = null
    /** The ad whose error came through IMA's error listener, so the same failure in IMA's log isn't sent again */
    private var imaErrorFor: Pair<Int, Int>? = null

    /** Breaks whose ads all failed to load before content reached them, by ad group: sent once it does */
    private val heldFailures = mutableMapOf<Int, AdModel>()
    /**
     * Held failures whose break content did reach: it stopped right at the cue (the network was off).
     * A seek away from there still reports them, unlike a seek that jumps over the break
     */
    private val reachedHeldFailures = mutableSetOf<Int>()
    private var heldFailuresJob: Job? = null
    /** Ad groups that opened, or whose failure is already held or sent */
    private val settledAdGroups = mutableSetOf<Int>()
    /** Code and message of IMA's last failed ad load, until the break it belongs to is known */
    private var imaLoadError: Pair<String?, String?>? = null
    /** When IMA last sent an error of its own outside an ad, or 0: the break it failed is not sent again */
    private var imaErrorSentAt = 0L

    /**
     * The postroll ended and ExoPlayer is returning to the content's end only to finish it: its load
     * there is not a stall, and the content does not play again
     */
    var endingAfterPostroll = false

    fun currentAd(): AdModel? = dispatchingAd

    fun onAdsRequested(tagUrl: String) {
        adTagUrl = tagUrl
        imaResponseSignalled = false
        dispatchAdEvent(PlayerEventType.adRequest, AdModel(tagUrl = tagUrl))
    }

    fun onImaAdEvent(event: ImaAdEvent) {
        event.ad?.let { currentImaAd = it }
        heldImaPlay?.let { slot -> if (imaAdFor(slot) != null) flushImaPlay() }
        when (event.type) {
            ImaAdEvent.AdEventType.STARTED ->
                dispatchAdEvent(PlayerEventType.adImpression, currentAdSlot?.let(::adModel))
            ImaAdEvent.AdEventType.FIRST_QUARTILE ->
                dispatchAdEvent(PlayerEventType.adFirstQuartile, currentAdSlot?.let(::adModel))
            ImaAdEvent.AdEventType.MIDPOINT ->
                dispatchAdEvent(PlayerEventType.adMidpoint, currentAdSlot?.let(::adModel))
            ImaAdEvent.AdEventType.THIRD_QUARTILE ->
                dispatchAdEvent(PlayerEventType.adThirdQuartile, currentAdSlot?.let(::adModel))
            ImaAdEvent.AdEventType.SKIPPED -> {
                skipReportedFor = currentAdSlot
                dispatchAdEvent(PlayerEventType.adSkipped, currentAdSlot?.let(::adModel))
            }
            // The viewer tapped "Learn more" (the click-through); a tap elsewhere on the ad is TAPPED
            ImaAdEvent.AdEventType.CLICKED ->
                dispatchAdEvent(PlayerEventType.adClick, currentAdSlot?.let(::adModel))
            ImaAdEvent.AdEventType.LOG -> event.adData?.let { onImaLog(it, event.ad) }
            else -> Unit
        }
    }

    /** Failures IMA only logs: they raise no ad error */
    private fun onImaLog(data: Map<String, String>, ad: Ad?) {
        when (data["type"]) {
            // A break whose ads could not be fetched: only this and the schedule tell
            "adLoadError" -> {
                imaLoadError = data["errorCode"] to data["errorMessage"]
                describeHeldFailure()
            }
            "adPlayError" -> onImaGaveUp(slotOf(ad) ?: currentAdSlot ?: return, data["errorCode"], data["errorMessage"])
        }
    }

    /**
     * IMA dropped a loaded ad because it did not start in time (402, 8 s by default). ExoPlayer marks it
     * skipped, not failed. It is sent now when its break is open; otherwise (a postroll dropped while
     * the content's end was still loading) it is held until content reaches the break
     */
    private fun onImaGaveUp(slot: Pair<Int, Int>, code: String?, message: String?) {
        val group = slot.first
        val failed = adModel(slot)?.copy(errorCode = code, errorMessage = message, errorSource = "ima", errorFatal = true) ?: return
        if (group == currentAdSlot?.first) {
            gaveUpOn = slot
            if (imaErrorFor != slot) dispatchAdEvent(PlayerEventType.adError, failed)
            return
        }
        // Already held from the schedule, without IMA's reason
        if (heldFailures[group]?.errorCode == null && group in heldFailures) heldFailures[group] = failed
        if (!settledAdGroups.add(group)) return
        val alreadySent = System.currentTimeMillis() - imaErrorSentAt < IMA_ERROR_SETTLE_MS
        imaErrorSentAt = 0L
        if (alreadySent) return
        heldFailures[group] = failed
        Logger.log(TAG, "AD_ERROR_HELD: IMA gave up on adgroup-$group before it opened")
        watchHeldFailures()
    }

    fun onImaAdError(event: AdErrorEvent) {
        imaErrorFor = currentAdSlot
        if (currentAdSlot != null && currentAdSlot == gaveUpOn) return
        val error = event.error
        // The ad request itself failed before content played: IMA requests ads before content
        // starts, so this was the preroll request, and there is no ad schedule to signal it from
        val prerollRequestFailed = error.errorType == AdError.AdErrorType.LOAD &&
                currentAdSlot == null && !prerollScheduledSignalled &&
                (currentPeriod()?.adGroupCount ?: 0) == 0 && exoPlayer.contentPosition <= 0L
        if (prerollRequestFailed) {
            prerollScheduledSignalled = true
            val preroll = AdModel(tagUrl = adTagUrl, breakPosition = "preroll")
            dispatchAdEvent(PlayerEventType.prerollScheduled, preroll)
            dispatchAdEvent(PlayerEventType.prerollRequested, preroll)
        }
        val fallback = AdModel(tagUrl = adTagUrl, breakPosition = if (prerollRequestFailed) "preroll" else null)
        val model = (currentAdSlot?.let(::adModel) ?: fallback).copy(
            errorCode = error.errorCodeNumber.toString(),
            errorMessage = error.message,
            errorSource = "ima",
            errorFatal = true, // an IMA ad error ends that ad by contract
        )
        if (currentAdSlot == null) imaErrorSentAt = System.currentTimeMillis()
        dispatchAdEvent(PlayerEventType.adError, model)
    }

    fun onTimelineChanged() {
        signalImaResponse()
        signalPrerollScheduled()
        // When content fails just as an ad ends, the timeline changes in the same update, and ExoPlayer
        // reports that before why the ad was left. Leaving it waits for that reason (onPositionDiscontinuity,
        // or onEvents when there is none), or the ad would close without its adEnded
        if (currentAdSlot == null) sync()
        holdFailedBreaks()
    }

    fun onPositionDiscontinuity(reason: Int) {
        lastDiscontinuityReason = reason
        // The viewer seeking away from the end plays on as usual
        if (reason == Player.DISCONTINUITY_REASON_SEEK) endingAfterPostroll = false
        sync()
    }

    /** Content ended */
    fun onEnded() {
        reportReachedFailure(ended = true)
        endingAfterPostroll = false
    }

    /**
     * The ad reached the screen, for ads that start without a playing event of their own.
     * Between two ads of a pod the next ad's first frame is reported before the other
     * callbacks, so the ad position is brought up to date first: adPlay before the impression
     */
    fun onRenderedFirstFrame() {
        sync()
        // ExoPlayer shows an ad's first frame while it is still loading, before playback starts
        // (a preroll most of all). That is not the ad playing: the playing sent once it
        // starts is the impression then
        if (exoPlayer.isPlayingAd && exoPlayer.isPlaying) {
            whenAdMoves { dispatchAdEvent(PlayerEventType.adImpression, currentAdSlot?.let(::adModel)) }
        }
    }

    /** The ad's own position, during an ad */
    fun adPlayheadTime(): Long? = exoPlayer.takeIf { it.isPlayingAd }?.currentPosition

    /**
     * The ad at [adGroupIndex], [adIndexInAdGroup] began loading its media from [uri]. The period
     * hides the ad's URI in ExoPlayer 2.19.1, so the first media load of each ad stands in for it
     */
    fun onAdMediaLoadStarted(adGroupIndex: Int, adIndexInAdGroup: Int, uri: String) {
        adMediaUris.putIfAbsent(adGroupIndex to adIndexInAdGroup, uri)
    }

    /**
     * Turns the player's ad position into ad events: a new ad group opens a break, each ad in it
     * is an attempt, and leaving the group closes the break. An ad that ran into the next period
     * played to its end; one left any other way (skipped, seeked past) did not
     */
    fun sync() {
        if (sink.isReleased) return
        val slot = if (exoPlayer.isPlayingAd) {
            exoPlayer.currentAdGroupIndex to exoPlayer.currentAdIndexInAdGroup
        } else {
            null
        }
        val previous = currentAdSlot
        if (slot == previous) return
        // Prepared again after an error inside this break: the player sits on its first ad until IMA
        // has it again, then goes on with the ad it stopped in
        if (slot != null && slot.first == previous?.first && adState(slot) == AdPlaybackState.AD_STATE_UNAVAILABLE) return
        currentAdSlot = slot
        val reason = lastDiscontinuityReason
        lastDiscontinuityReason = null

        previous?.let { leaveAd(it, next = slot, reason = reason) }
        slot?.let { enterAd(it, previous = previous) }
    }

    /**
     * Runs [action] once the ad now playing is seen moving. ExoPlayer reports an ad playing, and its
     * first frame, before its position starts to advance: about 100 ms on most devices, but 0.5 to
     * 0.9 s on some, and the ad's frames start moving only then. Outside an ad it runs at once. If
     * the ad stops (paused, stalled) or is left first, it never runs: the next playing brings the
     * ad's start again.
     *
     * An ad that follows another in its pod moves at once, a few ms before IMA describes it. Its
     * start waits for that too, shortly, or the held adPlay would be sent ahead of it without the details
     */
    fun whenAdMoves(action: () -> Unit) {
        val slot = currentAdSlot
        if (slot == null || !exoPlayer.isPlayingAd) {
            action()
            return
        }
        pendingAdStart += action
        if (adStartJob?.isActive == true) return
        val from = exoPlayer.currentPosition
        val startedAt = System.currentTimeMillis()
        adStartJob = scope.launch(Dispatchers.Main) {
            var waitedForDetails = 0L
            while (true) {
                delay(AD_MOVE_CHECK_MS)
                if (sink.isReleased || currentAdSlot != slot || !exoPlayer.isPlaying) {
                    pendingAdStart.clear()
                    return@launch
                }
                // Past either limit it is sent anyway, rather than never
                if (System.currentTimeMillis() - startedAt >= AD_MOVE_MAX_WAIT_MS) break
                if (exoPlayer.currentPosition <= from) continue
                if (heldImaPlay == null || waitedForDetails >= AD_START_DETAILS_MAX_WAIT_MS) break
                waitedForDetails += AD_MOVE_CHECK_MS
            }
            val actions = pendingAdStart.toList()
            pendingAdStart.clear()
            actions.forEach { it() }
        }
    }

    fun cancelAdStart() {
        adStartJob?.cancel()
        adStartJob = null
        pendingAdStart.clear()
    }

    fun cancelContentResume() {
        contentResumeJob?.cancel()
        contentResumeJob = null
    }

    /** Sends the held adPlay, with whatever IMA has described by now */
    fun flushImaPlay() {
        val slot = heldImaPlay ?: return
        heldImaPlay = null
        heldImaPlayJob?.cancel()
        heldImaPlayJob = null
        dispatchAdEvent(PlayerEventType.adPlay, adModel(slot))
    }

    /**
     * The view is about to end. Content that stopped at a break whose ads failed to load (the network
     * was off) never got past it, so that failure is sent now
     */
    fun onRelease() {
        // Reads the player, which may be gone or on another thread by now; ending the view must go on
        try {
            reportReachedFailure(ended = false, pastCueMs = 0L)
            // Content stopped at a failed break, and the viewer seeked back before it or left
            reportReached(heldFailures.keys.toList())
        } catch (e: Exception) {
            Logger.log(TAG, "AD_ERROR_HELD: not reported: ${e.message}")
        }
    }

    /** Stops every pending check, once the view has ended */
    fun reset() {
        heldFailuresJob?.cancel()
        heldFailures.clear()
        reachedHeldFailures.clear()
        cancelContentResume()
        cancelAdStart()
        heldImaPlayJob?.cancel()
        heldImaPlay = null
    }

    /**
     * Finds breaks whose ads all failed to load before they opened: ExoPlayer marks them failed in the
     * ad schedule and plays past them, so no ad is ever entered to report it from. The failure is held
     * until content reaches the break, as the viewer may never get there
     */
    private fun holdFailedBreaks() {
        val period = currentPeriod() ?: return
        for (group in 0 until period.adGroupCount) {
            val count = period.getAdCountInAdGroup(group)
            if (group in settledAdGroups || count <= 0) continue
            if ((0 until count).any { period.getAdState(group, it) != AdPlaybackState.AD_STATE_ERROR }) continue
            settledAdGroups += group
            val alreadySent = System.currentTimeMillis() - imaErrorSentAt < IMA_ERROR_SETTLE_MS
            imaErrorSentAt = 0L
            if (alreadySent) continue
            heldFailures[group] = adModel(group to 0)?.copy(errorSource = "ima", errorFatal = true) ?: continue
            Logger.log(TAG, "AD_ERROR_HELD: adgroup-$group failed before its cue")
        }
        describeHeldFailure()
        watchHeldFailures()
    }

    /** Sends each held failure once content plays past its break */
    private fun watchHeldFailures() {
        if (heldFailures.isEmpty() || heldFailuresJob?.isActive == true) return
        heldFailuresJob = scope.launch(Dispatchers.Main) {
            while (heldFailures.isNotEmpty() && !sink.isReleased) {
                delay(HELD_FAILURE_CHECK_MS)
                noteReachedFailures()
                if (exoPlayer.isPlaying && !exoPlayer.isPlayingAd && !playback.isSeeking) reportReachedFailure(ended = false)
            }
        }
    }

    /**
     * Marks the held failures whose break content is at: just past the cue, where content that also
     * failed to load stops. A seek that lands further on is not reaching the break
     */
    private fun noteReachedFailures() {
        if (exoPlayer.isPlayingAd || playback.isSeeking) return
        val period = currentPeriod() ?: return
        val position = exoPlayer.contentPosition
        for (group in heldFailures.keys) {
            if (group >= period.adGroupCount) continue
            val cueUs = period.getAdGroupTimeUs(group)
            if (cueUs == C.TIME_END_OF_SOURCE) continue
            if (position in cueUs / 1000 until cueUs / 1000 + HELD_FAILURE_PAST_CUE_MS) reachedHeldFailures += group
        }
    }

    /** Sends the held failures of [groups] that content reached, and stops holding them */
    private fun reportReached(groups: Collection<Int>) {
        for (group in groups.sorted()) {
            if (!reachedHeldFailures.remove(group)) continue
            heldFailures.remove(group)?.let { dispatchAdEvent(PlayerEventType.adError, it) }
        }
    }

    /** Gives IMA's load error to the held failure still without one; they arrive in either order */
    private fun describeHeldFailure() {
        val (code, message) = imaLoadError ?: return
        val (group, model) = heldFailures.entries.lastOrNull { it.value.errorCode == null } ?: return
        heldFailures[group] = model.copy(errorCode = code, errorMessage = message)
        imaLoadError = null
    }

    /**
     * Sends the held failure of the break content has just gone past. Only the last break crossed
     * counts, as the player plays only that one. A moment past the cue, because content that also
     * failed to load stops right at it
     */
    private fun reportReachedFailure(ended: Boolean, pastCueMs: Long = HELD_FAILURE_PAST_CUE_MS) {
        if (heldFailures.isEmpty()) return
        val period = currentPeriod() ?: return
        val position = exoPlayer.contentPosition
        val last = (0 until period.adGroupCount).lastOrNull { group ->
            val cueUs = period.getAdGroupTimeUs(group)
            if (cueUs == C.TIME_END_OF_SOURCE) ended else cueUs / 1000 + pastCueMs <= position
        } ?: return
        // Breaks before it that content stopped at were reached all the same
        reportReached(heldFailures.keys.filter { it < last })
        reachedHeldFailures.remove(last)
        val failed = heldFailures[last]
        heldFailures.keys.removeAll { it <= last }
        if (failed != null) dispatchAdEvent(PlayerEventType.adError, failed)
    }

    /** Leaving the ad at [slot]: it ended if it ran out on its own, and the break closes unless [next] is in it */
    private fun leaveAd(slot: Pair<Int, Int>, next: Pair<Int, Int>?, reason: Int?) {
        cancelAdStart()
        // The player leaves a failed ad as if it had played out or been skipped
        val failed = slot == gaveUpOn || adState(slot) == AdPlaybackState.AD_STATE_ERROR
        // An ad IMA gave up on (402) or raised an error for is already reported. One whose media or ad
        // list failed to load raises neither: IMA only logs it (adLoadError), so it is sent here
        if (failed && slot != gaveUpOn && slot != imaErrorFor) {
            val (code, message) = imaLoadError ?: (null to "The ad failed to load")
            imaLoadError = null
            adModel(slot)?.copy(errorCode = code, errorMessage = message, errorSource = "ima", errorFatal = true)
                ?.let { dispatchAdEvent(PlayerEventType.adError, it) }
        }
        val skipped = !failed &&
                (reason == Player.DISCONTINUITY_REASON_SKIP || adState(slot) == AdPlaybackState.AD_STATE_SKIPPED)
        if (skipped) {
            // IMA reports its own skip, already sent
            if (skipReportedFor != slot) dispatchAdEvent(PlayerEventType.adSkipped, adModel(slot))
        } else if (!failed && reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
            dispatchAdEvent(PlayerEventType.adEnded, adModel(slot))
        } else if (!failed && reason != null) {
            // Left by a seek or a skip; an ad the source already reported as skipped is unaffected
            dispatchAdEvent(PlayerEventType.adCanceled, adModel(slot))
        }
        if (next?.first != slot.first) {
            val model = adModel(slot)
            dispatchAdEvent(PlayerEventType.adBreakEnd, model)
            // After a finished or skipped postroll only the content's ended is left; a seek out of
            // it is the viewer moving, and plays on as usual
            endingAfterPostroll = next == null && model?.breakPosition == "postroll" &&
                    (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION || skipped || failed)
        }
        if (next == null) onContentResumed()
        if (next == null && !endingAfterPostroll) watchContentResume()
    }

    /**
     * Content is back after an ad break. If it stalls first, buffered then playing follow as usual;
     * if ExoPlayer rolls straight into it, the player's state never changes and nothing would mark
     * content as playing again, so playing is sent once content is seen running
     */
    private fun watchContentResume() {
        cancelContentResume()
        contentResumeJob = scope.launch(Dispatchers.Main) {
            delay(CONTENT_RESUME_CHECK_MS)
            val running = exoPlayer.isPlaying && !exoPlayer.isPlayingAd &&
                    exoPlayer.playbackState == Player.STATE_READY
            if (!sink.isReleased && running && !playback.isBuffering && !playback.isSeeking) playback.contentResumed()
        }
    }

    /** The ad's state in the player's ad schedule (AdPlaybackState.AD_STATE_*), or null when unknown */
    private fun adState(slot: Pair<Int, Int>): Int? {
        val period = currentPeriod() ?: return null
        if (slot.first >= period.adGroupCount) return null
        val count = period.getAdCountInAdGroup(slot.first)
        if (slot.second !in 0 until count) return null
        return period.getAdState(slot.first, slot.second)
    }

    /** Entering the ad at [slot]: a new ad group opens a break, and every ad is an attempt */
    private fun enterAd(slot: Pair<Int, Int>, previous: Pair<Int, Int>?) {
        val model = adModel(slot)
        gaveUpOn = null
        imaErrorFor = null
        settledAdGroups += slot.first
        if (previous?.first != slot.first) {
            dispatchAdEvent(PlayerEventType.adBreakStart, model)
            // Nothing else announces a preroll request per break, so it is signalled here
            if (model?.breakPosition == "preroll") dispatchAdEvent(PlayerEventType.prerollRequested, model)
        }
        if (adTagUrl != null && imaAdFor(slot) == null) holdImaPlay(slot) else dispatchAdEvent(PlayerEventType.adPlay, model)
        // A seek that lands in a break (ExoPlayer plays the midroll it skipped) ends here, as the SDK
        // ends it at adBreakStart. Left open, the ad loading would go unreported (no buffering is
        // sent during a seek), and an ad that never loads would leave the view looking like playback
        if (playback.isSeeking) {
            playback.isSeeking = false
            playback.seeked()
            // Only while it is set to play: after a seek made while paused, the viewer's play is next
            if (exoPlayer.playWhenReady && exoPlayer.playbackState == Player.STATE_BUFFERING && !playback.isBuffering) {
                playback.isBuffering = true
                playback.buffering()
            }
        }
        // An ad that starts while playback is already running is on screen at once. ExoPlayer rolls
        // from one ad of a pod into the next without a new playing event or a new first frame, so
        // this is the only impression signal the second and later ads of a pod get
        if (exoPlayer.isPlaying) whenAdMoves { dispatchAdEvent(PlayerEventType.adImpression, adModel(slot)) }
    }

    /** IMA's ad for [slot]: its pod at the same break time, and its position in that pod */
    private fun imaAdFor(slot: Pair<Int, Int>): Ad? {
        val ad = currentImaAd ?: return null
        val info = ad.adPodInfo ?: return null
        val period = currentPeriod() ?: return null
        if (slot.first !in 0 until period.adGroupCount || info.adPosition - 1 != slot.second) return null
        return ad.takeIf { isBreakAt(period.getAdGroupTimeUs(slot.first), info.timeOffset) }
    }

    /** Where [ad] sits in the player's ad schedule */
    private fun slotOf(ad: Ad?): Pair<Int, Int>? {
        val info = ad?.adPodInfo ?: return null
        val period = currentPeriod() ?: return null
        val group = (0 until period.adGroupCount).firstOrNull { isBreakAt(period.getAdGroupTimeUs(it), info.timeOffset) }
        return group?.let { it to info.adPosition - 1 }
    }

    /** Whether IMA's pod at [imaOffsetSeconds] (-1 for the postroll) is the player's break at [timeUs] */
    private fun isBreakAt(timeUs: Long, imaOffsetSeconds: Double): Boolean =
        if (timeUs == C.TIME_END_OF_SOURCE) imaOffsetSeconds < 0 else
            imaOffsetSeconds >= 0 && abs(imaOffsetSeconds * 1_000_000 - timeUs) < 1_000_000

    private fun holdImaPlay(slot: Pair<Int, Int>) {
        flushImaPlay()
        heldImaPlay = slot
        heldImaPlayJob = scope.launch(Dispatchers.Main) {
            delay(IMA_DETAILS_MAX_WAIT_MS)
            flushImaPlay()
        }
    }

    /**
     * IMA's ad response: ExoPlayer builds the ad schedule from it, so the first schedule with breaks
     * after the request is the response arriving (Web's adResponse; IMA's AdsManagerLoadedEvent is
     * not exposed by ImaAdsLoader). The count is the ads it returned, when IMA knows them all;
     * with VMAP each break's ads are fetched later, so it is left out
     */
    private fun signalImaResponse() {
        if (adTagUrl == null || imaResponseSignalled) return
        val period = currentPeriod()?.takeIf { it.adGroupCount > 0 } ?: return
        imaResponseSignalled = true
        val counts = (0 until period.adGroupCount).map { period.getAdCountInAdGroup(it) }
        val adsReturned = counts.takeIf { c -> c.all { it >= 0 } }?.sum()
        dispatchAdEvent(PlayerEventType.adResponse, AdModel(tagUrl = adTagUrl, responseCount = adsReturned))
    }

    /** The schedule has a preroll: known before it is requested, so a preroll that never fills still counts as requested */
    private fun signalPrerollScheduled() {
        if (prerollScheduledSignalled) return
        val period = currentPeriod() ?: return
        val hasPreroll = (0 until period.adGroupCount).any { period.getAdGroupTimeUs(it) == 0L }
        if (!hasPreroll) return
        prerollScheduledSignalled = true
        dispatchAdEvent(PlayerEventType.prerollScheduled, null)
    }

    /**
     * The current period, which carries the ad schedule. ExoPlayer 2.19.1 keeps the period's
     * AdPlaybackState private, so ad groups are read through the period's own accessors
     */
    private fun currentPeriod(): Timeline.Period? {
        val timeline = exoPlayer.currentTimeline
        if (timeline.isEmpty) return null
        return timeline.getPeriod(exoPlayer.currentPeriodIndex, Timeline.Period())
    }

    /** The break and ad at [slot] as the player's ad schedule describes them, plus IMA's VAST metadata */
    private fun adModel(slot: Pair<Int, Int>): AdModel? {
        val period = currentPeriod() ?: return null
        val (groupIndex, adIndex) = slot
        if (groupIndex !in 0 until period.adGroupCount) return null
        val groupTimeUs = period.getAdGroupTimeUs(groupIndex)
        // ExoPlayer 2.19.1 ad groups carry no IDs, so the break is named by its index
        val breakId = "adgroup-$groupIndex"
        val contentDurationUs = period.durationUs.takeIf { it != C.TIME_UNSET }
            ?: exoPlayer.contentDuration.takeIf { it != C.TIME_UNSET }?.times(1000)
        val position = when {
            groupTimeUs == C.TIME_END_OF_SOURCE -> "postroll"
            groupTimeUs <= 0L -> "preroll"
            else -> "midroll"
        }
        val offsetMs = if (groupTimeUs == C.TIME_END_OF_SOURCE) contentDurationUs?.div(1000) else groupTimeUs / 1000
        // IMA leaves the count unset (-1) until it knows the pod's size
        val durationsUs = (0 until period.getAdCountInAdGroup(groupIndex).coerceAtLeast(0))
            .map { period.getAdDurationUs(groupIndex, it) }
        val breakDurationMs = durationsUs
            .takeIf { it.isNotEmpty() && it.all { d -> d != C.TIME_UNSET && d > 0 } }
            ?.sum()?.div(1000)
        // Only the IMA ad that is this one: IMA describes the next ad before ExoPlayer reaches it
        val ima = imaAdFor(slot)
        return AdModel(
            adId = ima?.adId,
            creativeId = ima?.creativeId,
            advertiserName = ima?.advertiserName,
            dealId = ima?.dealId,
            skipTimeOffset = ima?.skipTimeOffset?.takeIf { it >= 0 },
            wrapperAdIds = ima?.adWrapperIds?.toList(),
            wrapperCreativeIds = ima?.adWrapperCreativeIds?.toList(),
            wrapperSystems = ima?.adWrapperSystems?.toList(),
            adSystem = ima?.adSystem,
            breakId = breakId,
            breakPosition = position,
            timeOffset = offsetMs,
            breakDuration = breakDurationMs,
            tagUrl = adTagUrl,
            assetId = "$breakId:$adIndex",
            assetUrl = adMediaUris[slot],
            assetIndex = adIndex,
            assetDuration = durationsUs.getOrNull(adIndex)
                ?.takeIf { it != C.TIME_UNSET && it > 0 }?.div(1000),
        )
    }

    private fun dispatchAdEvent(type: PlayerEventType, model: AdModel?) {
        if (!sink.canDispatch) return
        flushImaPlay()
        Logger.log(TAG, "PLAYER_EVENT: $type")
        dispatchingAd = model
        try {
            sink.dispatch(type)
        } finally {
            dispatchingAd = null
        }
    }

    private companion object {
        /** How often a playing ad is checked for its position starting to move */
        const val AD_MOVE_CHECK_MS = 15L
        /** An ad still not moving after this long has its start sent anyway */
        const val AD_MOVE_MAX_WAIT_MS = 3_000L
        /** A moving ad's start waits this long for IMA to describe the ad (it takes ~10 ms), for apps that don't forward IMA's events */
        const val AD_START_DETAILS_MAX_WAIT_MS = 250L
        /** IMA describes its ad within ~50 ms of ExoPlayer starting it; an adPlay is not held longer than this */
        const val IMA_DETAILS_MAX_WAIT_MS = 1_000L
        /**
         * ExoPlayer reports a stall on returning to content within a few ms; this is past it, and short
         * enough that playing lands when content resumes (at 300 ms the playhead was ~500 ms on)
         */
        const val CONTENT_RESUME_CHECK_MS = 100L
        const val HELD_FAILURE_CHECK_MS = 100L
        const val HELD_FAILURE_PAST_CUE_MS = 500L
        /** The ad schedule shows a break as failed within a few ms of IMA's error for it */
        const val IMA_ERROR_SETTLE_MS = 1_000L
    }
}
