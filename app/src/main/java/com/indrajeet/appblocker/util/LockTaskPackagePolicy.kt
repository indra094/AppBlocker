package com.indrajeet.appblocker.util

/**
 * Builds the Lock Task allowlist without hiding ordinary launchable apps.
 * Blocking selections remain enforced by AppBlocker's AccessibilityService.
 */
object LockTaskPackagePolicy {
    fun allowedPackages(
        appPackageName: String,
        launchablePackages: Collection<String>,
        settingsPackages: Collection<String>
    ): Set<String> {
        val blockedFromKiosk = settingsPackages.toSet()
        return (launchablePackages + appPackageName)
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filterNot(blockedFromKiosk::contains)
            .toSortedSet()
            .also { it.add(appPackageName) }
    }
}
