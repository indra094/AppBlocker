package com.indrajeet.appblocker.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.indrajeet.appblocker.AppBlockerApplication
import com.indrajeet.appblocker.R
import com.indrajeet.appblocker.blocking.RuleEvaluator
import com.indrajeet.appblocker.blocking.RuleSnapshot
import com.indrajeet.appblocker.ui.BlockedActivity
import com.indrajeet.appblocker.util.HostNormalizer
import java.time.ZonedDateTime
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class BlockAccessibilityService : AccessibilityService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var ruleSnapshot: RuleSnapshot = RuleSnapshot(emptyList())

    @Volatile
    private var currentPackage: String? = null


    private val settingsPackages = mutableSetOf<String>()

    private var lastShownKey: String? = null
    private var lastShownAt: Long = 0L

    companion object {
        private const val TAG = "BlockAccessibility"
        private const val SAFE_REDIRECT_URL = "https://github.com"
        private const val SAFE_REDIRECT_HOST = "github.com"
        private val WHATSAPP_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")
        private val MEET_PACKAGES = setOf("com.google.android.apps.meetings", "com.google.android.apps.tachyon")
        private val MEET_END_MARKERS = listOf("leave call", "leave meeting", "end call", "hang up", "disconnect")
        private val MEET_END_IDS = listOf("leave_call", "leave_meeting", "end_call", "hangup", "disconnect")
        private val MEET_CALL_MARKERS = listOf("mute", "microphone", "camera", "captions", "participants", "share screen", "stop presenting", "meeting details", "chat")
        private val WHATSAPP_END_CALL_MARKERS = listOf(
            "end call",
            "hang up",
            "decline",
            "leave call"
        )
        private val WHATSAPP_END_CALL_VIEW_ID_MARKERS = listOf(
            "end_call",
            "hangup",
            "decline",
            "leave_call"
        )
        private val WHATSAPP_IN_CALL_MARKERS = listOf(
            "mute",
            "speaker",
            "switch camera",
            "turn off camera",
            "turn on camera",
            "calling",
            "ringing",
            "reconnecting"
        )
    }

    private val ticker = object : Runnable {
        override fun run() {
            runCatching { evaluateCurrentContext() }
                .onFailure { Log.e(TAG, "Ticker evaluation failed", it) }
            mainHandler.postDelayed(this, 2_000)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        runCatching {
            serviceInfo = serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }

            val repository = (application as AppBlockerApplication).repository
            settingsPackages.clear()
            settingsPackages.addAll(discoverSettingsPackages())
            serviceScope.launch {
                repository.observeRuleSnapshot().collectLatest {
                    ruleSnapshot = it
                }
            }
            mainHandler.post(ticker)
        }
            .onFailure { Log.e(TAG, "Failed to initialize accessibility service", it) }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        runCatching {
            val currentEvent = event ?: return
            val eventType = currentEvent.eventType
            if (eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
                return
            }
            val packageName = currentEvent.packageName?.toString() ?: return
            if (packageName == this.packageName) {
                return
            }
            val foregroundPackage = activeWindowPackageName()
            if (foregroundPackage == this.packageName) {
                return
            }
            val isWindowChangeEvent =
                eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
            val isBrowserContentEvent =
                eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                    packageName in BrowserSupport.browserAddressBars.keys
            val isWhatsappActivityEvent =
                packageName in WHATSAPP_PACKAGES &&
                    (
                        isWindowChangeEvent ||
                            eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                            eventType == AccessibilityEvent.TYPE_VIEW_CLICKED
                        )
            val isMeetActivityEvent = packageName in MEET_PACKAGES &&
                (isWindowChangeEvent || eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                    eventType == AccessibilityEvent.TYPE_VIEW_CLICKED)
            if (!isWindowChangeEvent && !isBrowserContentEvent && !isWhatsappActivityEvent && !isMeetActivityEvent) {
                return
            }
            when {
                foregroundPackage != null -> currentPackage = foregroundPackage
                isWindowChangeEvent || isBrowserContentEvent -> currentPackage = packageName
            }
            if (isWhatsappActivityEvent) {
                handleWhatsappActivityEvent(currentEvent)
            }
            if (isMeetActivityEvent && isPackageBlocked(packageName, ZonedDateTime.now())) {
                disconnectMeetCallWhenBlocked(packageName, ZonedDateTime.now())
            }
            evaluateCurrentContext()
        }
            .onFailure { Log.e(TAG, "Accessibility event handling failed", it) }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        mainHandler.removeCallbacks(ticker)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun evaluateCurrentContext() {
        val activeRootPackage = rootInActiveWindow?.packageName?.toString()
        // Do not reuse a stale Settings package while one of AppBlocker's own
        // activities (including BlockedActivity) is in the foreground.
        if (activeRootPackage == packageName) {
            return
        }
        val activePackage = activeRootPackage ?: currentPackage
        if (activePackage != null) {
            currentPackage = activePackage
        }
        val now = ZonedDateTime.now()
        disconnectWhatsappCallWhenBlocked(activePackage, now)
        disconnectMeetCallWhenBlocked(activePackage, now)

        val foregroundPackage = activePackage ?: return
        val snapshot = ruleSnapshot

        // Strict Mode is automatic: it is active whenever at least one bucket
        // containing a target has a currently active schedule. It protects the
        // entire Settings app, not only the Accessibility or AppBlocker pages.
        val strictModeActive = snapshot.buckets.any { bucket ->
            (bucket.blockedPackages.isNotEmpty() || bucket.blockedHosts.isNotEmpty()) &&
                RuleEvaluator.isBlockingActive(bucket.schedules, now)
        }
        if (foregroundPackage in settingsPackages && strictModeActive) {
            triggerBlock(
                reason = "Strict Mode is active while a bucket schedule is running",
                target = foregroundPackage,
                forceHome = false,
                minIntervalMs = 500,
                showBlockedScreen = true
            )
            return
        }
        if (snapshot.buckets.isEmpty()) {
            return
        }

        val appBucket = RuleEvaluator.activeBucketForPackage(snapshot, foregroundPackage, now)
        if (appBucket != null) {
            triggerBlock(
                reason = "Blocked by ${appBucket.bucketName}",
                target = foregroundPackage,
                forceHome = true,
                minIntervalMs = 0,
                showBlockedScreen = true
            )
            return
        }

        if (foregroundPackage in BrowserSupport.browserAddressBars.keys) {
            val host = readCurrentHost(foregroundPackage) ?: return
            val hostMatch = RuleEvaluator.activeBucketForHost(snapshot, host, now) ?: return
            if (hostMatch.second == SAFE_REDIRECT_HOST) {
                // Avoid redirect loops if safe URL itself is blocked.
                triggerBlock(
                    reason = "Blocked by ${hostMatch.first.bucketName}",
                    target = hostMatch.second,
                    forceHome = true,
                    minIntervalMs = 1_000
                )
                return
            }
            redirectBlockedWebsite(
                browserPackage = foregroundPackage,
                blockedHost = hostMatch.second,
                bucketName = hostMatch.first.bucketName
            )
        }
    }

    private fun disconnectWhatsappCallWhenBlocked(
        activePackage: String?,
        now: ZonedDateTime
    ): Boolean {
        val candidates = activePackage?.takeIf { it in WHATSAPP_PACKAGES }
            ?.let(::listOf) ?: WHATSAPP_PACKAGES.toList()
        for (targetPackage in candidates) {
            if (!isPackageBlocked(targetPackage, now)) continue
            val root = findVisibleWhatsappCallRoot(targetPackage) ?: continue
            val disconnected = tapWhatsappEndCall(root)
            triggerBlock(
                reason = if (disconnected) {
                    "WhatsApp call ended because the app is blocked"
                } else {
                    "WhatsApp call detected while the app is blocked"
                },
                target = targetPackage,
                forceHome = false,
                minIntervalMs = 5_000,
                showBlockedScreen = false
            )
            return true
        }
        return false
    }

    private fun disconnectMeetCallWhenBlocked(activePackage: String?, now: ZonedDateTime): Boolean {
        val candidates = activePackage?.takeIf { it in MEET_PACKAGES }
            ?.let(::listOf) ?: MEET_PACKAGES.toList()
        for (targetPackage in candidates) {
            if (!isPackageBlocked(targetPackage, now)) continue
            val root = findMeetCallRoot(targetPackage) ?: continue
            val actualPackage = root.packageName?.toString()?.takeIf { it in MEET_PACKAGES } ?: targetPackage
            val ended = forEachNode(root) { node ->
                if (nodeMatchesAnyMarker(node, MEET_END_MARKERS, MEET_END_IDS)) clickNodeOrParent(node) else false
            }
            triggerBlock(
                reason = if (ended) "Google Meet call ended because the app is blocked" else "Google Meet call detected while the app is blocked",
                target = actualPackage,
                forceHome = false,
                minIntervalMs = 5_000,
                showBlockedScreen = false
            )
            return true
        }
        return false
    }

    private fun findMeetCallRoot(activePackage: String?): AccessibilityNodeInfo? {
        fun looksLikeMeetCall(root: AccessibilityNodeInfo): Boolean {
            var signals = 0
            val endControl = forEachNode(root) { node ->
                if (nodeMatchesAnyMarker(node, MEET_END_MARKERS, MEET_END_IDS)) true
                else { if (nodeMatchesAnyMarker(node, MEET_CALL_MARKERS, emptyList())) signals++; false }
            }
            return endControl || signals >= 2
        }
        val active = rootInActiveWindow
        if (active != null && (active.packageName?.toString() in MEET_PACKAGES) &&
            looksLikeMeetCall(active)) return active
        return runCatching { windows }.getOrNull().orEmpty().asSequence()
            .mapNotNull { runCatching { it.root }.getOrNull() }
            .filter { it.packageName?.toString() in MEET_PACKAGES }
            .firstOrNull(::looksLikeMeetCall)
    }

    private fun handleWhatsappActivityEvent(event: AccessibilityEvent) {
        val packageName = event.packageName?.toString() ?: return
        if (!isPackageBlocked(packageName, ZonedDateTime.now())) {
            return
        }
        if (packageName !in WHATSAPP_PACKAGES) {
            return
        }
        disconnectWhatsappCallWhenBlocked(packageName, ZonedDateTime.now())
    }

    private fun isPackageBlocked(packageName: String, now: ZonedDateTime): Boolean =
        RuleEvaluator.activeBucketForPackage(ruleSnapshot, packageName, now) != null

    private fun isProtectedAppManagementScreen(): Boolean {
        if (!isManagementProtectionActive()) {
            return false
        }

        // Settings may expose the page as a search result, a detail screen, or a
        // separate accessibility window. Inspect all currently accessible roots.
        val roots = mutableListOf<AccessibilityNodeInfo>()
        rootInActiveWindow?.let { roots.add(it) }
        runCatching { windows }.getOrNull().orEmpty().forEach { window ->
            runCatching { window.root }.getOrNull()?.let { roots.add(it) }
        }

        if (roots.isEmpty()) {
            return false
        }

        val haystack = StringBuilder(2048)
        roots.forEach { root ->
            appendNodeStrings(root, haystack, depth = 0, maxDepth = 8, maxChars = 12_000)
        }
        val normalized = haystack.toString().lowercase(Locale.US)

        val appMarkers = listOf(
            packageName.lowercase(Locale.US),
            getString(R.string.app_name).lowercase(Locale.US),
            getString(R.string.service_label).lowercase(Locale.US)
        )
        val hasAppMarker = appMarkers.any { normalized.contains(it) }

        // Do not require AppBlocker's label to be present on Accessibility
        // settings pages. Android/OEM versions often omit the selected service
        // name from the accessibility tree, which previously let users reach
        // the page and switch the service off.
        val isAccessibilitySettingsPage = normalized.contains("accessibility")

        // App-specific management pages remain guarded by requiring an
        // AppBlocker marker, so ordinary app details and admin pages stay usable.
        val appManagementMarkers = listOf(
            "app info",
            "app details",
            "uninstall",
            "force stop",
            "device admin",
            "device administrator"
        )
        val isAppManagementPage = hasAppMarker &&
            appManagementMarkers.any { normalized.contains(it) }

        return isAccessibilitySettingsPage || isAppManagementPage
    }

    private fun isManagementProtectionActive(): Boolean {
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return enabledServices.contains(
            "$packageName/${BlockAccessibilityService::class.java.name}",
            ignoreCase = true
        )
    }

    private fun appendNodeStrings(
        node: AccessibilityNodeInfo?,
        accumulator: StringBuilder,
        depth: Int,
        maxDepth: Int,
        maxChars: Int
    ) {
        if (node == null || depth > maxDepth || accumulator.length >= maxChars) {
            return
        }
        node.viewIdResourceName?.let {
            accumulator.append(it).append('\n')
        }
        node.text?.toString()?.let {
            accumulator.append(it).append('\n')
        }
        node.contentDescription?.toString()?.let {
            accumulator.append(it).append('\n')
        }
        for (index in 0 until node.childCount) {
            appendNodeStrings(
                node = node.getChild(index),
                accumulator = accumulator,
                depth = depth + 1,
                maxDepth = maxDepth,
                maxChars = maxChars
            )
            if (accumulator.length >= maxChars) {
                return
            }
        }
    }

    private fun discoverSettingsPackages(): Set<String> {
        val discovered = mutableSetOf(
            "com.android.settings",
            "com.android.tv.settings"
        )
        listOf(
            Settings.ACTION_SETTINGS,
            Settings.ACTION_ACCESSIBILITY_SETTINGS,
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Settings.ACTION_SECURITY_SETTINGS
        ).forEach { action ->
            val settingsIntent = Intent(action).apply {
                if (action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
                    data = Uri.parse("package:$packageName")
                }
            }
            packageManager.queryIntentActivities(settingsIntent, 0).forEach { info ->
                discovered.add(info.activityInfo.packageName)
            }
        }
        return discovered
    }

    private fun activeWindowPackageName(): String? {
        return rootInActiveWindow
            ?.packageName
            ?.toString()
            ?.takeUnless { it == this.packageName }
    }

    private fun readCurrentHost(browserPackage: String): String? {
        val root = rootInActiveWindow ?: return null
        val ids = BrowserSupport.browserAddressBars[browserPackage].orEmpty()
        for (viewId in ids) {
            val nodes = root.findAccessibilityNodeInfosByViewId(viewId)
            nodes.firstNotNullOfOrNull { node ->
                HostNormalizer.normalizeOrNull(node.text?.toString())
                    ?: HostNormalizer.normalizeOrNull(node.contentDescription?.toString())
            }?.let { return it }
        }
        return findUrlLikeText(root)
    }

    private fun findUrlLikeText(node: AccessibilityNodeInfo?): String? {
        if (node == null) {
            return null
        }
        HostNormalizer.normalizeOrNull(node.text?.toString())?.let { return it }
        HostNormalizer.normalizeOrNull(node.contentDescription?.toString())?.let { return it }
        for (index in 0 until node.childCount) {
            findUrlLikeText(node.getChild(index))?.let { return it }
        }
        return null
    }

    private fun looksLikeWhatsappCall(root: AccessibilityNodeInfo): Boolean {
        var callSignals = 0
        val foundEndControl = forEachNode(root) { node ->
            if (nodeMatchesAnyMarker(node, WHATSAPP_END_CALL_MARKERS, WHATSAPP_END_CALL_VIEW_ID_MARKERS)) {
                true
            } else {
                if (nodeMatchesAnyMarker(node, WHATSAPP_IN_CALL_MARKERS, emptyList())) {
                    callSignals += 1
                }
                false
            }
        }
        return foundEndControl || callSignals >= 2
    }

    private fun findVisibleWhatsappCallRoot(activePackage: String?): AccessibilityNodeInfo? {
        val activeRoot = rootInActiveWindow
        if (
            activeRoot != null &&
            (activeRoot.packageName?.toString() in WHATSAPP_PACKAGES) &&
            looksLikeWhatsappCall(activeRoot)
        ) {
            return activeRoot
        }

        return runCatching { windows }
            .getOrNull()
            .orEmpty()
            .asSequence()
            .mapNotNull { window -> runCatching { window.root }.getOrNull() }
            .filter { root -> root.packageName?.toString() in WHATSAPP_PACKAGES }
            .firstOrNull(::looksLikeWhatsappCall)
    }

    private fun tapWhatsappEndCall(root: AccessibilityNodeInfo): Boolean {
        var clicked = false
        forEachNode(root) { node ->
            if (nodeMatchesAnyMarker(node, WHATSAPP_END_CALL_MARKERS, WHATSAPP_END_CALL_VIEW_ID_MARKERS)) {
                clicked = clickNodeOrParent(node)
            }
            clicked
        }
        return clicked
    }

    private fun nodeMatchesAnyMarker(
        node: AccessibilityNodeInfo,
        textMarkers: List<String>,
        viewIdMarkers: List<String>
    ): Boolean {
        val viewId = node.viewIdResourceName?.lowercase(Locale.US)
        if (viewId != null && viewIdMarkers.any(viewId::contains)) {
            return true
        }

        return sequenceOf(
            node.text?.toString(),
            node.contentDescription?.toString()
        )
            .filterNotNull()
            .map { it.lowercase(Locale.US) }
            .any { value -> textMarkers.any(value::contains) }
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            current = current.parent
        }
        return false
    }

    private fun forEachNode(
        node: AccessibilityNodeInfo?,
        visit: (AccessibilityNodeInfo) -> Boolean
    ): Boolean {
        if (node == null) {
            return false
        }
        if (visit(node)) {
            return true
        }
        for (index in 0 until node.childCount) {
            if (forEachNode(node.getChild(index), visit)) {
                return true
            }
        }
        return false
    }

    private fun redirectBlockedWebsite(
        browserPackage: String,
        blockedHost: String,
        bucketName: String
    ) {
        val now = System.currentTimeMillis()
        val key = "redirect::$browserPackage::$blockedHost::$bucketName"
        if (key == lastShownKey && now - lastShownAt < 2_000) {
            return
        }
        lastShownKey = key
        lastShownAt = now

        val packageRedirect = Intent(
            Intent.ACTION_VIEW,
            Uri.parse(SAFE_REDIRECT_URL)
        ).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            setPackage(browserPackage)
        }

        runCatching {
            startActivity(packageRedirect)
        }.onFailure {
            val genericRedirect = Intent(
                Intent.ACTION_VIEW,
                Uri.parse(SAFE_REDIRECT_URL)
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(genericRedirect)
        }
    }

    private fun triggerBlock(
        reason: String,
        target: String,
        forceHome: Boolean = false,
        minIntervalMs: Long = 2_000,
        showBlockedScreen: Boolean = true
    ) {
        val now = System.currentTimeMillis()
        val key = "$reason::$target"
        if (key == lastShownKey && now - lastShownAt < minIntervalMs) {
            return
        }
        lastShownKey = key
        lastShownAt = now

        if (forceHome) {
            runCatching { performGlobalAction(GLOBAL_ACTION_HOME) }
                .onFailure { Log.e(TAG, "Failed to send user home for $target", it) }
        }
        if (!showBlockedScreen) {
            return
        }

        val intent = Intent(this, BlockedActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_NO_HISTORY or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            )
            putExtra(BlockedActivity.EXTRA_REASON, reason)
            putExtra(BlockedActivity.EXTRA_TARGET, target)
        }
        runCatching { startActivity(intent) }
            .onFailure { Log.e(TAG, "Failed to show blocked screen for $target", it) }
    }
}
