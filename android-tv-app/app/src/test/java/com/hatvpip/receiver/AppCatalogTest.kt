package com.hatvpip.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppCatalogTest {
    private val apps = listOf(
        InstalledApp("Netflix", "com.netflix.ninja"),
        InstalledApp("YouTube", "com.google.android.youtube.tv"),
        InstalledApp("Settings", "com.android.tv.settings"),
        InstalledApp("Settings", "com.other.settings")
    )

    @Test
    fun repeatedNamesGetTheirPackageAppended() {
        assertEquals(
            listOf(
                "Netflix",
                "YouTube",
                "Settings (com.android.tv.settings)",
                "Settings (com.other.settings)"
            ),
            AppCatalog.uniqueLabels(apps)
        )
    }

    @Test
    fun resolvesListedLabelsPackagesAndPlainNames() {
        assertEquals("com.netflix.ninja", AppCatalog.resolve("netflix", apps))
        assertEquals("com.netflix.ninja", AppCatalog.resolve("  Netflix ", apps))
        assertEquals("com.google.android.youtube.tv", AppCatalog.resolve("com.google.android.youtube.tv", apps))
        assertEquals("com.other.settings", AppCatalog.resolve("Settings (com.other.settings)", apps))
    }

    @Test
    fun anAmbiguousPlainNameIsNotGuessed() {
        assertNull(AppCatalog.resolve("Settings", apps))
    }

    @Test
    fun unknownPackagesPassThroughButUnknownNamesDoNot() {
        assertEquals("org.example.tool", AppCatalog.resolve("org.example.tool", apps))
        assertNull(AppCatalog.resolve("Nonexistent app", apps))
        assertNull(AppCatalog.resolve("", apps))
    }

    @Test
    fun jsonCarriesLabelNameAndPackage() {
        val json = AppCatalog.toJson(apps)
        val first = json.getJSONArray("apps").getJSONObject(2)

        assertEquals(4, json.getInt("count"))
        assertEquals("Settings (com.android.tv.settings)", first.getString("label"))
        assertEquals("Settings", first.getString("name"))
        assertEquals("com.android.tv.settings", first.getString("package"))
    }
}
