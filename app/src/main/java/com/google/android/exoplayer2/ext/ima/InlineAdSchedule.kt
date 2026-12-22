package com.google.android.exoplayer2.ext.ima

import android.content.Context
import android.view.View
import android.view.ViewGroup
import com.google.ads.interactivemedia.v3.api.AdDisplayContainer
import com.google.ads.interactivemedia.v3.api.FriendlyObstructionPurpose
import com.google.ads.interactivemedia.v3.api.ImaSdkFactory
import com.google.ads.interactivemedia.v3.api.ImaSdkSettings
import com.google.ads.interactivemedia.v3.api.player.VideoAdPlayer

/**
 * Lets IMA play an ad schedule the app supplies itself (a data URI). IMA 3.30.3, the version the
 * ExoPlayer 2.19.1 extension uses, crashes on a request without an ad tag URL and the video never
 * starts, so each request begins with an empty one. An ad tag replaces it as usual. In this package
 * because ExoPlayer keeps setImaFactory to its own
 */
fun ImaAdsLoader.Builder.allowInlineAdSchedule(): ImaAdsLoader.Builder = setImaFactory(InlineAdScheduleFactory)

/** ExoPlayer's own default factory, but for the empty ad tag URL */
private object InlineAdScheduleFactory : ImaUtil.ImaFactory {
    private val ima get() = ImaSdkFactory.getInstance()

    override fun createAdsRequest() = ima.createAdsRequest().apply { adTagUrl = "" }

    override fun createImaSdkSettings() = ima.createImaSdkSettings().apply {
        language = java.util.Locale.getDefault().language
    }

    override fun createAdsRenderingSettings() = ima.createAdsRenderingSettings()

    override fun createAdDisplayContainer(container: ViewGroup, player: VideoAdPlayer) =
        ImaSdkFactory.createAdDisplayContainer(container, player)

    override fun createAudioAdDisplayContainer(context: Context, player: VideoAdPlayer) =
        ImaSdkFactory.createAudioAdDisplayContainer(context, player)

    override fun createFriendlyObstruction(view: View, purpose: FriendlyObstructionPurpose, detailedReason: String?) =
        ima.createFriendlyObstruction(view, purpose, detailedReason)

    override fun createAdsLoader(context: Context, settings: ImaSdkSettings, container: AdDisplayContainer) =
        ima.createAdsLoader(context, settings, container)
}
