package io.fastpix.exoplayer_data_sdk

import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.TransferListener
import java.util.concurrent.ConcurrentHashMap

/**
 * Times when each request's response starts (its first byte), which ExoPlayer's load events don't
 * carry. Attach it to the player's data source and pass the same instance to
 * [FastPixBaseExoPlayer]:
 *
 * ```
 * val requestTiming = RequestTiming()
 * DefaultMediaSourceFactory(DefaultDataSource.Factory(context).setTransferListener(requestTiming))
 * ```
 *
 * Without it, requestCompleted still carries the request's start, end and size, but no response start
 */
class RequestTiming : TransferListener {

    private val responseStartedAt = ConcurrentHashMap<String, Long>()

    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

    /** Called once the source is open, so the response has started arriving */
    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        if (!isNetwork) return
        // Entries are taken when their load ends; one that never is (a source used outside a load)
        // must not pile up
        if (responseStartedAt.size >= MAX_PENDING) responseStartedAt.clear()
        responseStartedAt[key(dataSpec)] = System.currentTimeMillis()
    }

    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) = Unit

    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

    /** The response start of the load of [dataSpec], removed once read; null when it was never seen */
    fun takeResponseStart(dataSpec: DataSpec): Long? = responseStartedAt.remove(key(dataSpec))

    private fun key(dataSpec: DataSpec) = "${dataSpec.uri}|${dataSpec.position}|${dataSpec.length}"

    private companion object {
        const val MAX_PENDING = 256
    }
}
