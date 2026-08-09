package dev.phantom.profile

import kotlin.test.Test
import kotlin.test.assertEquals

class AdvertiseModeChoiceTest {

    @Test
    fun `an interval maps to the mode whose nominal value is closest`() {
        assertEquals(AdvertiseModeChoice.LOW_LATENCY, AdvertiseModeChoice.nearest(100))
        assertEquals(AdvertiseModeChoice.BALANCED, AdvertiseModeChoice.nearest(250))
        assertEquals(AdvertiseModeChoice.LOW_POWER, AdvertiseModeChoice.nearest(1000))
        assertEquals(AdvertiseModeChoice.BALANCED, AdvertiseModeChoice.nearest(400))
    }

    @Test
    fun `an interval below the fastest mode still resolves`() {
        assertEquals(AdvertiseModeChoice.LOW_LATENCY, AdvertiseModeChoice.nearest(20))
    }

    @Test
    fun `an interval beyond the slowest mode still resolves`() {
        assertEquals(AdvertiseModeChoice.LOW_POWER, AdvertiseModeChoice.nearest(10_000))
    }

    @Test
    fun `an interval exactly between two modes chooses the faster`() {
        assertEquals(AdvertiseModeChoice.LOW_LATENCY, AdvertiseModeChoice.nearest(175))
        assertEquals(AdvertiseModeChoice.BALANCED, AdvertiseModeChoice.nearest(625))
    }
}
