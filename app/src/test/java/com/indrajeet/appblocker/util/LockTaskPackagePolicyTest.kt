package com.indrajeet.appblocker.util

import org.junit.Assert.assertEquals
import org.junit.Test

class LockTaskPackagePolicyTest {
    @Test
    fun includesAppBlockerAndAllOrdinaryLaunchableApps() {
        val result = LockTaskPackagePolicy.allowedPackages(
            appPackageName = "com.example.appblocker",
            launchablePackages = listOf("com.example.phone", "com.example.browser"),
            settingsPackages = listOf("com.android.settings")
        )

        assertEquals(
            setOf("com.example.appblocker", "com.example.phone", "com.example.browser"),
            result
        )
    }

    @Test
    fun excludesEveryDiscoveredSettingsPackage() {
        val result = LockTaskPackagePolicy.allowedPackages(
            appPackageName = "com.example.appblocker",
            launchablePackages = listOf(
                "com.android.settings",
                "com.vendor.settings",
                "com.example.messages"
            ),
            settingsPackages = listOf("com.android.settings", "com.vendor.settings")
        )

        assertEquals(
            setOf("com.example.appblocker", "com.example.messages"),
            result
        )
    }

    @Test
    fun removesBlankAndDuplicatePackageNames() {
        val result = LockTaskPackagePolicy.allowedPackages(
            appPackageName = "com.example.appblocker",
            launchablePackages = listOf("", " ", "com.example.phone", "com.example.phone"),
            settingsPackages = emptyList()
        )

        assertEquals(setOf("com.example.appblocker", "com.example.phone"), result)
    }
}
