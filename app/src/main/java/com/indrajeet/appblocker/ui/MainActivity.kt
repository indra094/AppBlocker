package com.indrajeet.appblocker.ui

import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import com.indrajeet.appblocker.service.BlockAccessibilityService
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import com.indrajeet.appblocker.admin.BlockDeviceAdminReceiver
import com.indrajeet.appblocker.ui.theme.AppBlockerTheme

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel.refreshManagementState()
        viewModel.enforceSupervisedPolicies()
        setContent {
            AppBlockerTheme {
                HomeScreen(
                    viewModel = viewModel,
                    openAccessibilitySettings = {
                        launchSettingsSafely(
                            primary = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                            fallback = Intent(Settings.ACTION_SETTINGS),
                            failureMessage = "Couldn't open Accessibility settings on this device."
                        )
                    },
                    requestBatteryUnrestricted = {
                        val appDetailsIntent = appDetailsSettingsIntent()
                        val requestIntent = batteryOptimizationRequestIntent()
                        val alreadyUnrestricted = isIgnoringBatteryOptimizations()

                        launchSettingsSafely(
                            primary = if (alreadyUnrestricted) appDetailsIntent else requestIntent,
                            fallback = if (alreadyUnrestricted) {
                                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                            } else {
                                appDetailsIntent
                            },
                            failureMessage = "Couldn't open battery optimization settings."
                        )
                    },
                    requestDeviceAdmin = {
                        val admin = ComponentName(this, BlockDeviceAdminReceiver::class.java)
                        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
                            putExtra(
                                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                                "AppBlocker uses device admin as part of supervised setup. " +
                                    "For stronger uninstall protection, finish device-owner " +
                                    "provisioning from the laptop script on an eligible device."
                            )
                        }
                        launchSettingsSafely(
                            primary = intent,
                            fallback = Intent(Settings.ACTION_SECURITY_SETTINGS),
                            failureMessage = "Couldn't open device admin setup settings."
                        )
                    },
                    openNotificationAccessSettings = {
                        launchSettingsSafely(
                            primary = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
                            fallback = Intent(Settings.ACTION_SETTINGS),
                            failureMessage = "Couldn't open notification access settings."
                        )
                    },
                    openUsageAccessSettings = {
                        launchSettingsSafely(
                            primary = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS),
                            fallback = Intent(Settings.ACTION_SETTINGS),
                            failureMessage = "Couldn't open usage access settings."
                        )
                    },
                    openDeviceAdminSettings = {
                        launchSettingsSafely(
                            primary = Intent(Settings.ACTION_SECURITY_SETTINGS),
                            fallback = Intent(Settings.ACTION_SETTINGS),
                            failureMessage = "Couldn't open security settings on this device."
                        )
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshManagementState()
        viewModel.refreshWeeklyUsage()

        val policiesApplied = viewModel.enforceSupervisedPolicies()
        if (policiesApplied && isAccessibilityServiceEnabled()) {
            val activityManager = getSystemService(ActivityManager::class.java)
            if (activityManager?.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE) {
                // Enter kiosk mode only after Accessibility has been enabled during setup.
                // This avoids trapping a first-time user before the blocking service is ready.
                runCatching { startLockTask() }
            }
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        val component = packageName + "/" + BlockAccessibilityService::class.java.name
        return enabledServices.split(':').any { it.equals(component, ignoreCase = true) }
    }

    private fun launchSettingsSafely(
        primary: Intent,
        fallback: Intent?,
        failureMessage: String
    ) {
        if (tryStartActivity(primary)) {
            return
        }
        if (fallback != null && tryStartActivity(fallback)) {
            return
        }
        Toast.makeText(this, failureMessage, Toast.LENGTH_LONG).show()
    }

    private fun tryStartActivity(intent: Intent): Boolean {
        return try {
            startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalStateException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun batteryOptimizationRequestIntent(): Intent {
        return Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")
        )
    }

    private fun appDetailsSettingsIntent(): Intent {
        return Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName")
        )
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val powerManager = getSystemService(PowerManager::class.java) ?: return false
        return powerManager.isIgnoringBatteryOptimizations(packageName)
    }
}
