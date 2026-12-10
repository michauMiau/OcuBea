package com.ocubea.onvif

import org.junit.Assert.assertTrue
import org.junit.Test

class OnvifEventsTest {
    @Test
    fun `pull point subscription is advertised`() {
        val response = OnvifEvents.response(
            "CreatePullPointSubscription",
            "http://192.168.1.29:8080",
            motionActive = false,
        )
        assertTrue(response.contains("<tev:CreatePullPointSubscriptionResponse>"))
        assertTrue(response.contains("<wsnt:SubscriptionReference>"))
        assertTrue(response.contains("http://192.168.1.29:8080/onvif/pullpoint"))
    }

    @Test
    fun `pull messages emits motion state`() {
        val active = OnvifEvents.response(
            "PullMessages",
            "http://192.168.1.29:8080",
            motionActive = true,
        )
        assertTrue(active.contains("tns1:RuleEngine/CellMotionDetector/Motion"))
        assertTrue(active.contains("tns1:VideoSource/MotionAlarm"))
        assertTrue(active.contains("<tt:SimpleItem Name=\"State\" Value=\"true\" />"))

        val inactive = OnvifEvents.response(
            "PullMessages",
            "http://192.168.1.29:8080",
            motionActive = false,
        )
        assertTrue(inactive.contains("<tt:SimpleItem Name=\"State\" Value=\"false\" />"))
    }

    @Test
    fun `event properties names motion topics`() {
        val response = OnvifEvents.response(
            "GetEventProperties",
            "http://192.168.1.29:8080",
            motionActive = false,
        )
        assertTrue(response.contains("<CellMotionDetector>"))
        assertTrue(response.contains("<Motion wstop:topic=\"true\">"))
        assertTrue(response.contains("<MotionAlarm wstop:topic=\"true\">"))
    }
}
