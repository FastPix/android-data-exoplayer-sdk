package io.fastpix.exoplayer_data_sdk.media

import com.google.android.exoplayer2.C
import org.junit.Assert.assertEquals
import org.junit.Test

class ContentPlayheadTest {

    @Test
    fun `the playhead never runs past the content's end`() {
        assertEquals(98_431, contentPlayhead(98_533, 98_431, isLive = false))
        assertEquals(50_000, contentPlayhead(50_000, 98_431, isLive = false))
        assertEquals(98_431, contentPlayhead(98_431, 98_431, isLive = false))
    }

    @Test
    fun `the playhead is never before the content's start`() {
        assertEquals(0, contentPlayhead(-254, 98_431, isLive = false))
        assertEquals(0, contentPlayhead(-254, C.TIME_UNSET, isLive = true))
    }

    @Test
    fun `without a known end the position is reported as it is`() {
        assertEquals(98_533, contentPlayhead(98_533, C.TIME_UNSET, isLive = false))
        assertEquals(120_000, contentPlayhead(120_000, 60_000, isLive = true))
    }
}
