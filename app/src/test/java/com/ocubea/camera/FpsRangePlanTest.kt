package com.ocubea.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class FpsRangePlanTest {
    private val ranges = listOf(14 to 14, 14 to 15, 15 to 15, 24 to 24, 14 to 30, 30 to 30)

    @Test
    fun `chooses widest advertised range with the requested upper bound`() {
        assertEquals(14 to 30, FpsRangePlan.choose(ranges, 30))
    }

    @Test
    fun `keeps a fixed range when the device only advertises that rate`() {
        assertEquals(24 to 24, FpsRangePlan.choose(listOf(24 to 24), 24))
    }

    @Test
    fun `falls back to the plain request when the device has no matching range`() {
        assertEquals(60 to 60, FpsRangePlan.choose(ranges, 60))
    }
}
