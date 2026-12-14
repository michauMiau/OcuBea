package com.ocubea.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HighSpeedPlanTest {
    private val advertised = intArrayOf(
        1920, 1080, 30, 120, 1,
        1280, 720, 30, 120, 5,
        1280, 720, 30, 240, 1,
        720, 480, 30, 120, 8,
    )

    @Test
    fun `parses driver groups`() {
        assertEquals(4, HighSpeedPlan.parse(advertised).size)
        assertEquals(HighSpeedConfig(1280, 720, 30, 120, 5), HighSpeedPlan.parse(advertised)[1])
    }

    @Test
    fun `chooses narrowest range reaching the request`() {
        val chosen = HighSpeedPlan.choose(HighSpeedPlan.parse(advertised), 1280, 720, 60)
        assertEquals(HighSpeedConfig(1280, 720, 30, 120, 5), chosen?.config)
    }

    @Test
    fun `refuses a size or rate the camera does not advertise`() {
        assertNull(HighSpeedPlan.choose(HighSpeedPlan.parse(advertised), 1280, 720, 300))
        assertNull(HighSpeedPlan.choose(HighSpeedPlan.parse(advertised), 800, 600, 60))
    }
}
