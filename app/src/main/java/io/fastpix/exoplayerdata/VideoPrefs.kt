package io.fastpix.exoplayerdata

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/** Google's public IMA sample VMAP: one preroll, one midroll and one postroll */
const val SAMPLE_VMAP_AD_TAG =
    "https://pubads.g.doubleclick.net/gampad/ads?iu=/21775744923/external/vmap_ad_samples" +
            "&sz=640x480&cust_params=sample_ar%3Dpremidpost&ciu_szs=300x250&gdfp_req=1&ad_rule=1" +
            "&output=vmap&unviewed_position_start=1&env=vp&impl=s&cmsid=496&vid=short_onecue&correlator="

/** Google's public IMA sample VAST: one preroll that can be skipped after 5 s */
const val SAMPLE_SKIPPABLE_AD_TAG =
    "https://pubads.g.doubleclick.net/gampad/ads?iu=/21775744923/external/single_preroll_skippable" +
            "&sz=640x480&ciu_szs=300x250%2C728x90&gdfp_req=1&output=vast&unviewed_position_start=1" +
            "&env=vp&impl=s&correlator="

/** Google's public IMA sample VMAP: a preroll, a midroll pod every 10 s and a postroll */
const val SAMPLE_MANY_MIDROLLS_AD_TAG =
    "https://pubads.g.doubleclick.net/gampad/ads?iu=/21775744923/external/vmap_ad_samples" +
            "&sz=640x480&cust_params=sample_ar%3Dpremidpostlongpod&ciu_szs=300x250&gdfp_req=1&ad_rule=1" +
            "&output=vmap&unviewed_position_start=1&env=vp&impl=s&cmsid=496&vid=short_onecue&correlator="

/** Google's public IMA sample ad unit, which serves each single ad of [podsAdSchedule] */
const val SAMPLE_SINGLE_AD_TAG =
    "https://pubads.g.doubleclick.net/gampad/ads?slotname=/21775744923/external/vmap_ad_samples" +
            "&sz=640x480&cust_params=sample_ar%3Dpremidpostlongpod&unviewed_position_start=1" +
            "&output=xml_vast3&impl=s&env=vp&gdfp_req=1&ad_rule=0&vad_type=linear&cmsid=496" +
            "&video_doc_id=short_onecue"

/**
 * An ad schedule (VMAP) of our own: 1 preroll, 2 ads at 0:20, 2 ads at 0:40 and 1 postroll. Each ad
 * of a pod is an AdBreak with the same time and break ID, as in Google's own sample schedules
 */
fun podsAdSchedule(): String {
    val correlator = System.currentTimeMillis()
    fun ad(time: String, breakId: String, number: Int, slot: String) =
        """<vmap:AdBreak timeOffset="$time" breakType="linear" breakId="$breakId">""" +
                """<vmap:AdSource id="$breakId-ad-$number" allowMultipleAds="false" followRedirects="true">""" +
                """<vmap:AdTagURI templateType="vast3"><![CDATA[$SAMPLE_SINGLE_AD_TAG&$slot&ppos=$number""" +
                """&correlator=$correlator]]></vmap:AdTagURI></vmap:AdSource></vmap:AdBreak>"""
    return """<?xml version="1.0" encoding="UTF-8"?>""" +
            """<vmap:VMAP xmlns:vmap="http://www.iab.net/videosuite/vmap" version="1.0">""" +
            ad("start", "preroll", 1, "vpos=preroll&pod=1") +
            ad("00:00:20.000", "midroll-1", 1, "vpos=midroll&cue=20000&pod=2&mridx=1") +
            ad("00:00:20.000", "midroll-1", 2, "vpos=midroll&cue=20000&pod=2&mridx=1") +
            ad("00:00:40.000", "midroll-2", 1, "vpos=midroll&cue=40000&pod=3&mridx=2") +
            ad("00:00:40.000", "midroll-2", 2, "vpos=midroll&cue=40000&pod=3&mridx=2") +
            ad("end", "postroll", 1, "vpos=postroll&pod=4") +
            "</vmap:VMAP>"
}

/** An ad tag that returns HTTP 404 (non-existent FastPix playback ID), for testing IMA ad errors */
const val BROKEN_AD_TAG = "https://stream.fastpix.io/7a1d6c2e-4b8f-4e2a-9c3d-5f6e7a8b9c0d.m3u8"

val dummyData = listOf<DummyData>(
    // For testing ad tracking
    DummyData(
        "Video with Ads",
        "https://stream.fastpix.io/16ac212a-0f4f-49c5-9fd7-a42d9ff61541.m3u8",
        adTagUrl = SAMPLE_VMAP_AD_TAG,
    ),
    // For testing ad error tracking
    DummyData(
        "Video with broken Ads",
        "https://stream.fastpix.io/16ac212a-0f4f-49c5-9fd7-a42d9ff61541.m3u8",
        adTagUrl = BROKEN_AD_TAG,
    ),
    // For testing adSkipped
    DummyData(
        "Video with skippable Ad",
        "https://stream.fastpix.io/16ac212a-0f4f-49c5-9fd7-a42d9ff61541.m3u8",
        adTagUrl = SAMPLE_SKIPPABLE_AD_TAG,
    ),
    // For testing a seek past several midrolls
    DummyData(
        "Video with many midrolls",
        "https://stream.fastpix.io/16ac212a-0f4f-49c5-9fd7-a42d9ff61541.m3u8",
        adTagUrl = SAMPLE_MANY_MIDROLLS_AD_TAG,
    ),
    // For testing pods: 1 preroll, 2 ads at 0:20, 2 ads at 0:40 and 1 postroll
    DummyData(
        "Video with Ad pods (0:20, 0:40)",
        "https://stream.fastpix.io/16ac212a-0f4f-49c5-9fd7-a42d9ff61541.m3u8",
        adTagUrl = SAMPLE_SINGLE_AD_TAG,
        ownAdSchedule = true,
    ),
    // For testing business errors: HTTP 403, which the sample's errorClassifier marks as a business rule
    DummyData(
        "Video with business error (403)",
        "https://httpbin.org/status/403",
    ),
    // For testing the CMCD fields. It has one audio track and no subtitles, so the ExoPlayer 2.19.1 failure
    // on switching tracks with CMCD on can't happen here
    DummyData(
        "Video with CMCD",
        "https://stream.fastpix.io/16ac212a-0f4f-49c5-9fd7-a42d9ff61541.m3u8",
        cmcd = true,
    ),
    // Several audio and subtitle languages, for the audio and subtitle pickers
    DummyData(
        "Multiple Audio Tracks",
        "https://stream.fastpix.io/2125094c-db43-4748-90e1-18539f2ccf98.m3u8",
    ),
    DummyData(
        "16ac212a-0f4f-49c5-9fd7-a42d9ff61541",
        "https://stream.fastpix.io/16ac212a-0f4f-49c5-9fd7-a42d9ff61541.m3u8",
    ),
    DummyData(
        "3ad91e5f-0f45-403f-bda0-2a668a3581ee",
        "https://stream.fastpix.io/3ad91e5f-0f45-403f-bda0-2a668a3581ee.m3u8",
    ),
    DummyData(
        "46c09d0c-d97a-44b2-9737-c5e6daf30a41",
        "https://stream.fastpix.io/46c09d0c-d97a-44b2-9737-c5e6daf30a41.m3u8",
    ),
    DummyData(
        "d81105da-c78a-482e-b1dc-d89e10d8d682",
        "https://stream.fastpix.io/d81105da-c78a-482e-b1dc-d89e10d8d682.m3u8",
    ),
    DummyData(
        "f19268f5-9719-403f-87c9-b604fb3bdce3",
        "https://stream.fastpix.io/f19268f5-9719-403f-87c9-b604fb3bdce3.m3u8",
    ),
    DummyData(
        "112a2222-0f31-44a0-bcf6-30cfa6e1d17d",
        "https://stream.fastpix.io/112a2222-0f31-44a0-bcf6-30cfa6e1d17d.m3u8",
    ),
    DummyData(
        "ca854fd4-a3d0-4525-bd43-80de50887e1a",
        "https://stream.fastpix.io/ca854fd4-a3d0-4525-bd43-80de50887e1a.m3u8",
    ),
)


@Parcelize
data class DummyData(
    var id: String,
    var url: String,
    /** IMA ad tag (VAST or VMAP) whose ads play with this video; null for no ads */
    var adTagUrl: String? = null,
    /** IMA plays [podsAdSchedule], whose ads come from [adTagUrl], instead of requesting [adTagUrl] */
    var ownAdSchedule: Boolean = false,
    /** Sends CMCD with this video's requests. Only for streams without audio or subtitle tracks to switch to */
    var cmcd: Boolean = false,
) : Parcelable