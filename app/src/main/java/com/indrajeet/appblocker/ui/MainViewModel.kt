package com.indrajeet.appblocker.ui

import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.indrajeet.appblocker.AppBlockerApplication
import com.indrajeet.appblocker.admin.BlockDeviceAdminReceiver
import com.indrajeet.appblocker.data.BlockBucketEntity
import com.indrajeet.appblocker.data.BucketDetails
import com.indrajeet.appblocker.data.PolicyViolationException
import com.indrajeet.appblocker.data.ScheduleDraft
import com.indrajeet.appblocker.util.InstalledApp
import com.indrajeet.appblocker.util.InstalledAppScanner
import com.indrajeet.appblocker.util.LockTaskPackagePolicy
import com.indrajeet.appblocker.util.ScreenTimeTracker
import com.indrajeet.appblocker.util.WeeklyUsageSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class HomeUiState(
    val buckets: List<BucketDetails> = emptyList(),
    val installedApps: List<InstalledApp> = emptyList(),
    val weeklyUsage: List<WeeklyUsageSummary> = emptyList(),
    val isDeviceAdminActive: Boolean = false,
    val isDeviceOwner: Boolean = false,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = (application as AppBlockerApplication).repository
    private val installedApps = MutableStateFlow<List<InstalledApp>>(emptyList())
    private val weeklyUsageState = MutableStateFlow<List<WeeklyUsageSummary>>(emptyList())
    private val deviceAdminState = MutableStateFlow(isCurrentAppDeviceAdmin(application))
    private val deviceOwnerState = MutableStateFlow(isCurrentAppDeviceOwner(application))

    val uiState: StateFlow<HomeUiState> = combine(
        repository.observeBucketDetails(),
        installedApps,
        weeklyUsageState,
        deviceAdminState,
        deviceOwnerState
    ) { buckets, apps, weeklyUsage, isDeviceAdminActive, isDeviceOwner ->
        HomeUiState(
            buckets = buckets,
            installedApps = apps,
            weeklyUsage = weeklyUsage,
            isDeviceAdminActive = isDeviceAdminActive,
            isDeviceOwner = isDeviceOwner
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = HomeUiState()
    )

    init {
        viewModelScope.launch(Dispatchers.IO) {
            installedApps.value = InstalledAppScanner.scan(getApplication())
            refreshWeeklyUsage()
        }
    }

    suspend fun addBucket(name: String): String {
        repository.addBucket(name)
        return "Bucket added."
    }

    suspend fun addBlockedApp(bucket: BlockBucketEntity, app: InstalledApp): String {
        val added = repository.addAppTarget(bucket.id, app.packageName, app.label)
        return if (added) {
            "${app.label} added to ${bucket.name}."
        } else {
            "${app.label} was already in ${bucket.name}."
        }
    }

    suspend fun addBlockedSite(bucket: BlockBucketEntity, host: String): String {
        val added = repository.addWebsiteTarget(bucket.id, host)
        return if (added) {
            "Website added to ${bucket.name}."
        } else {
            "That website was already in ${bucket.name}."
        }
    }

    suspend fun addSchedule(bucket: BlockBucketEntity, draft: ScheduleDraft): String {
        repository.addSchedule(bucket.id, draft)
        return "Blocking window added to ${bucket.name}."
    }

    suspend fun extendSchedule(id: Long, draft: ScheduleDraft): String {
        repository.extendSchedule(id, draft)
        return "Blocking window extended."
    }

    fun toUserMessage(error: Throwable): String {
        return when (error) {
            is PolicyViolationException -> error.message ?: "That change is not allowed."
            is IllegalArgumentException -> error.message ?: "Invalid input."
            else -> "Something went wrong."
        }
    }

    fun refreshManagementState() {
        val application = getApplication<Application>()
        deviceAdminState.value = isCurrentAppDeviceAdmin(application)
        deviceOwnerState.value = isCurrentAppDeviceOwner(application)
    }

    fun refreshWeeklyUsage() {
        val application = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            weeklyUsageState.value = ScreenTimeTracker.loadWeeklyUsage(context = application)
        }
    }

    /**
     * Applies strict-mode kiosk policy when AppBlocker is provisioned as Device Owner.
     *
     * The first successful detection of the enabled Accessibility service is persisted.
     * Lock Task is then re-entered on every AppBlocker resume, even if the service has
     * subsequently been switched off. This closes the previous gap where disabling the
     * service caused AppBlocker to stop re-entering kiosk mode.
     */
    fun enforceSupervisedPolicies(): Boolean {
        val application = getApplication<Application>()
        val manager = application.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = ComponentName(application, BlockDeviceAdminReceiver::class.java)
        if (!manager.isAdminActive(admin) || !manager.isDeviceOwnerApp(application.packageName)) {
            return false
        }

        if (isAccessibilityServiceEnabled(application)) {
            application.getSharedPreferences(PREFERENCES_NAME, Application.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ACCESSIBILITY_SETUP_COMPLETED, true)
                .apply()
        }

        val packageManager = application.packageManager
        val settingsPackages = mutableSetOf(
            "com.android.settings",
            "com.android.tv.settings"
        )
        listOf(Settings.ACTION_SETTINGS, Settings.ACTION_ACCESSIBILITY_SETTINGS).forEach { action ->
            val settingsIntent = Intent(action)
            packageManager.queryIntentActivities(settingsIntent, PackageManager.MATCH_ALL)
                .forEach { resolveInfo ->
                    settingsPackages += resolveInfo.activityInfo.packageName
                }
        }

        val launchablePackages = InstalledAppScanner.scan(application).map { it.packageName }
        val permittedPackages = LockTaskPackagePolicy.allowedPackages(
            appPackageName = application.packageName,
            launchablePackages = launchablePackages,
            settingsPackages = settingsPackages
        )

        // Keep independent hardening operations best-effort so a failure in one
        // policy does not prevent the Lock Task allowlist from being applied.
        runCatching { manager.setUninstallBlocked(admin, application.packageName, true) }
            .onFailure { Log.e(TAG, "Failed to block AppBlocker uninstall.", it) }
        runCatching { manager.clearUserRestriction(admin, android.os.UserManager.DISALLOW_APPS_CONTROL) }
            .onFailure { Log.e(TAG, "Failed to clear apps-control restriction.", it) }

        return runCatching {
            manager.setLockTaskPackages(admin, permittedPackages.toTypedArray())
            manager.setLockTaskFeatures(
                admin,
                DevicePolicyManager.LOCK_TASK_FEATURE_HOME or
                    DevicePolicyManager.LOCK_TASK_FEATURE_NOTIFICATIONS
            )
            true
        }.onFailure {
            Log.e(TAG, "Failed to apply Lock Task policy.", it)
        }.getOrDefault(false)
    }

    /**
     * True after the user has completed Accessibility setup once on this Device Owner
     * installation. Do not gate this on the service's current enabled state: that would
     * prevent kiosk mode from being re-entered after the service was switched off.
     */
    fun shouldKeepLockTaskActive(): Boolean {
        val application = getApplication<Application>()
        if (!isCurrentAppDeviceOwner(application)) return false
        return application.getSharedPreferences(PREFERENCES_NAME, Application.MODE_PRIVATE)
            .getBoolean(KEY_ACCESSIBILITY_SETUP_COMPLETED, false)
    }

    private fun isAccessibilityServiceEnabled(application: Application): Boolean {
        val enabledServices = Settings.Secure.getString(
            application.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        val component = application.packageName + "/" +
            com.indrajeet.appblocker.service.BlockAccessibilityService::class.java.name
        return enabledServices.split(':').any { it.equals(component, ignoreCase = true) }
    }

    private fun isCurrentAppDeviceAdmin(application: Application): Boolean {
        val manager = application.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = ComponentName(application, BlockDeviceAdminReceiver::class.java)
        return manager.isAdminActive(admin)
    }

    private fun isCurrentAppDeviceOwner(application: Application): Boolean {
        val manager = application.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = ComponentName(application, BlockDeviceAdminReceiver::class.java)
        return manager.isAdminActive(admin) && manager.isDeviceOwnerApp(application.packageName)
    }

    companion object {
        private const val TAG = "MainViewModel"
        private const val PREFERENCES_NAME = "appblocker_strict_mode"
        private const val KEY_ACCESSIBILITY_SETUP_COMPLETED = "accessibility_setup_completed"
    }
}
