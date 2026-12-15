package com.hatvpip.receiver

import org.junit.Assert.assertEquals
import org.junit.Test

class AppIconRequestTest {
    @Test
    fun sizeDefaultsAndStaysInRange() {
        assertEquals(128, AppIconRequest.clampSize(null))
        assertEquals(48, AppIconRequest.clampSize(1))
        assertEquals(256, AppIconRequest.clampSize(5000))
        assertEquals(96, AppIconRequest.clampSize(96))
    }

    @Test
    fun appsAreCleanedDeduplicatedAndCapped() {
        assertEquals(
            listOf("Netflix", "com.plexapp.android"),
            AppIconRequest.cleanApps(listOf(" Netflix ", "", "Netflix", "com.plexapp.android"))
        )
        val many = (1..100).map { "app$it" }
        assertEquals(AppIconRequest.MAX_APPS, AppIconRequest.cleanApps(many).size)
        assertEquals("app1", AppIconRequest.cleanApps(many).first())
    }
}
