package com.ocubea.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverheatProtectionTest {
    @Test
    fun `unknown temperature does not pause`() {
        val protection = OverheatProtection()
        assertFalse(protection.update(null, 45))
        assertFalse(protection.update(Float.NaN, 45))
        assertFalse(protection.update(Float.POSITIVE_INFINITY, 45))
    }

    @Test
    fun `pauses at threshold and resumes after hysteresis`() {
        val protection = OverheatProtection(hysteresisC = 2f)
        assertFalse(protection.update(44.99f, 45))
        assertTrue(protection.update(45f, 45))
        assertTrue(protection.update(43.01f, 45))
        assertFalse(protection.update(43f, 45))
    }

    @Test
    fun `zero threshold disables pause`() {
        val protection = OverheatProtection()
        assertFalse(protection.update(100f, 0))
    }
}
