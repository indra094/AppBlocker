# AppBlocker

`AppBlocker` is a Kotlin/Jetpack Compose Android app for self-control or supervised-device scenarios. It lets a user:

- add buckets
- add apps and website hostnames inside each bucket
- define recurring blocking windows with date ranges inside each bucket
- extend existing schedules without allowing reductions

## Android strict mode

When AppBlocker is provisioned as the Android Device Owner and its Accessibility
service has been enabled, the app enters Android Lock Task Mode.

- AppBlocker and the device's ordinary launchable apps remain available.
- Settings and Accessibility Settings packages are excluded from the Lock Task
  allowlist.
- Android's `DISALLOW_CONFIG_ACCESSIBILITY` device-owner restriction is also
  enabled after AppBlocker's Accessibility service is first enabled. This is the
  primary protection against changing or disabling Accessibility services through
  Settings, including when Settings is reached through system search or the
  notification shade.
- The Accessibility restriction remains in place if the service is subsequently
  reported as disabled; it is cleared only by the authenticated laptop
  uninstall-release action. This prevents a disable-then-reenable bypass.
- Existing bucket selections and schedules continue to be enforced by the
  Accessibility service; kiosk allowlisting does not override those blocking rules.
- Home and the notification shade remain available. The launcher can open permitted
  apps, while Settings activities remain outside the Lock Task allowlist; Recents is disabled.
- Strict mode is applied when AppBlocker resumes. After a device reboot, launch
  AppBlocker to re-enter Lock Task Mode.
- The authenticated laptop uninstall-release action clears the Accessibility
  configuration restriction and Lock Task allowlist before releasing Device Owner state.

Strict mode requires Device Owner provisioning. A normal Device Admin grant is
not sufficient. Android OEMs may expose different Settings packages or system
entry points, so verify the behavior on each supported device model. This is a
managed-device lockdown, not a guarantee against factory reset or recovery-mode
access.

## What this build does

- Blocks selected apps when a blocking window is active by using an `AccessibilityService`.
- Blocks selected websites in supported browsers by reading the visible address bar through the same accessibility service.
- Redirects blocked website hits to `https://github.com` instead of force-closing the browser.
- Silences WhatsApp / WhatsApp Business notifications during active WhatsApp app-block windows when Notification Access is enabled.
- Best-effort ends WhatsApp / WhatsApp Business and Google Meet calls whenever that app is blocked by an active bucket rule. Call termination uses the same bucket membership, schedule, days, and date range as ordinary app blocking; there are no separate call-only hours.
- Shows a weekly screen-time tracker when Usage Access is enabled.
- Stores rules locally with Room.
- Treats targets as append-only.
- Treats schedules as append-only or expandable-only.

## Important platform boundary

This project does **not** try to hide itself or bypass Android's security model. The supported path for "not removable from the phone UI" is to provision the app as an official **device owner** on a supervised device. In that model:

- the app is installed from a laptop with `adb`
- the app is assigned as device owner with `adb`
- uninstall requires a laptop script that first removes device-owner admin, then uninstalls

This only works on a device that is freshly reset or otherwise meets Android's device-owner provisioning requirements.

## Important setup steps

0. In the same PowerShell session, set a release token used by uninstall script + app build:
$env:APPBLOCKER_RELEASE_TOKEN = "indra123"
$env:ORG_GRADLE_PROJECT_appblockerLaptopReleaseToken = $env:APPBLOCKER_RELEASE_TOKEN
1. Build and install:
   scripts/build-debug.ps1
   scripts/install.ps1
2. Open AppBlocker and enable:
   - Accessibility service for AppBlocker
   - Battery mode as **Unrestricted**
   - Notification access for AppBlocker (needed for WhatsApp notification silencing and best-effort handling of minimized WhatsApp / Google Meet calls)
   - Usage access for AppBlocker (needed for weekly screen-time totals)
3. Create at least one bucket.
4. Inside that bucket, add:
   - one or more apps and/or domains
   - at least one time window that is active now (or during your test time)

If a domain is not blocked, the most common causes are:

- accessibility is off
- battery optimization is still enabled
- the domain is not in the same active bucket/time window
- browser URL extraction did not expose the host in that specific browser build

If WhatsApp notifications are not silenced during block windows, the most common causes are:

- notification access is off
- WhatsApp is not added as a blocked app in an active bucket/time window

If WhatsApp or Google Meet calls are not ended while the app is blocked by an active bucket rule, the most common causes are:

- accessibility is off
- notification access is off, so an ongoing minimized/background call could not be ended from its notification or surfaced when the blocked period starts
- the in-call UI did not expose an accessible end-call control on that device/build
- Android did not expose the minimized call surface or a notification hang-up action on that device/build

If weekly screen time is empty, the most common causes are:

- usage access is off
- there has not been enough recorded device usage yet during the current week

## Block device settings

- In Device Owner strict mode, Settings and Accessibility Settings are excluded from the Lock Task allowlist.
- After AppBlocker's Accessibility service is enabled, Android's `DISALLOW_CONFIG_ACCESSIBILITY` user restriction blocks changing Accessibility service configuration. This is applied by Device Owner and remains active until the authenticated uninstall-release action.
- Ordinary launchable apps remain available; bucket app selections and schedules continue to be enforced by the Accessibility service.
- The notification shade remains available, but Settings activities are not allowlisted.
- Outside Device Owner strict mode, AppBlocker's AccessibilityService provides only best-effort detection/blocking of protected Settings screens; Android does not offer a supported Accessibility-only lock.

Note: strict mode requires Device Owner provisioning and should be tested on each OEM/device build.

## Supported browsers for website blocking

The first implementation checks the address bar in these browsers:

- Chrome
- Brave
- Firefox
- Microsoft Edge
- Samsung Internet

Website blocking is best-effort because Android does not expose a universal browser URL API to third-party apps.

## Project layout

- `app/` Android application
- `ios/` SwiftUI iPhone application scaffold using Apple's Screen Time APIs
- `scripts/build-debug.ps1` build helper
- `scripts/delete-buckets.ps1` delete selected buckets from the laptop
- `scripts/ios-build-debug.ps1` iOS build helper for macOS + Xcode
- `scripts/ios-delete-buckets.ps1` delete selected iOS buckets from an exported/shared rule file
- `scripts/ios-install.ps1` iOS install helper for Simulator or a connected device on macOS
- `scripts/ios-reset-bucket-schedules.ps1` clear selected iOS bucket windows from an exported/shared rule file
- `scripts/ios-uninstall.ps1` iOS uninstall helper for Simulator or a connected device on macOS
- `scripts/install.ps1` install helper
- `scripts/provision-device-owner.ps1` device-owner helper
- `scripts/reset-bucket-schedules.ps1` remove time windows from selected buckets on the laptop
- `scripts/uninstall.ps1` admin removal + uninstall helper (supports optional `-KeepBuckets`)

For iPhone install steps, see `ios/README.md`.
Note: building/installing the iOS app requires macOS/Xcode (Windows-only machines need a Mac/hosted Mac/CI for that step).

## iPhone maintenance parity

The iPhone build now supports the same bucket-maintenance outcomes as the Android build:

- delete buckets
- clear a bucket's schedules without deleting its targets
- export/import rule files for laptop-side edits

On iPhone, these actions are available in two supported ways:

- directly in the app from the bucket overflow menu and the top-right maintenance menu
- from laptop scripts by exporting `AppBlocker-buckets.json`, running an iOS maintenance script against that file, then importing it back into the app

Apple still does not allow third-party apps to recreate Android-only capabilities such as Accessibility-driven browser URL inspection, device-owner provisioning, or app-controlled uninstall hardening. The iOS implementation uses the closest supported equivalents: Screen Time shields, Files-based rule transfer, and Apple's own supervision / Screen Time controls.

## Build notes

The project is configured for:

- JDK 17
- Android Gradle Plugin 8.4.2
- Gradle 8.6
- Android SDK Platform 34 / Build Tools 34.0.0

If you see this warning during build:

- `Warning: SDK processing. This version only understands SDK XML versions up to 3 but an SDK file of version 4 was encountered.`

it usually means Android Studio and the Android command-line SDK tools are from different release times. The APK can still build, but updating the command-line tools is recommended.

## Debugging steps

0. One-time machine check:
   - `java -version` should show JDK 17
   - if missing, install JDK 17 and set `JAVA_HOME` to that JDK path
1. Build debug APK:
   - scripts/build-debug.ps1
   - this uses Gradle `--no-daemon` to avoid false daemon-dispatch failures after a successful build
2. Install on connected phone:
   scripts/install.ps1
3. Keep AppBlocker process logs open while testing:
   - `adb logcat | findstr /i "com.indrajeet.appblocker AndroidRuntime FATAL EXCEPTION"`
4. Capture full logs to a file when needed:
   - `adb logcat -d > logcat.txt`
5. If website blocking is inconsistent, re-check:
   - Accessibility service is ON for AppBlocker
   - Battery mode for AppBlocker is set to Unrestricted
   - Domain is in an active bucket/time window
   - Browser is in supported list and URL is visible in address bar

You can also debug from Android Studio:

- Open the project and run `app` on device/emulator.
- Use **Logcat** and filter by package `com.indrajeet.appblocker`.
- For Compose crashes, look for `java.lang.IllegalArgumentException` / `FATAL EXCEPTION` entries in Logcat first.

## Device-owner flow

1. In PowerShell, set matching token values:
   $env:APPBLOCKER_RELEASE_TOKEN = "<GENERATE_A_NEW_RANDOM_TOKEN>"
   $env:ORG_GRADLE_PROJECT_appblockerLaptopReleaseToken = $env:APPBLOCKER_RELEASE_TOKEN
2. Build the debug APK with `scripts/build-debug.ps1`.
3. Factory reset the Android device if needed so it can accept device-owner provisioning.
4. Make sure there is only one user profile on the device.
5. Remove any existing work profile / profile owner (for example Intune Company Portal profile owner) before provisioning.
6. Enable developer options and USB debugging on the phone.
7. Run `scripts/provision-device-owner.ps1`.
8. Enable the accessibility service from Android settings.

`set-device-owner` will fail if there are multiple users/profiles or another owner already present.

To remove the app later, run one of these in a shell where `APPBLOCKER_RELEASE_TOKEN` matches the value used at build time:

- Default (recommended): remove app **and** all blocked buckets/config:
  scripts/uninstall.ps1
- Optional: uninstall app but keep blocked buckets/config on device data partition:
  scripts/uninstall.ps1 -KeepBuckets
  - This mode uses Android package-manager uninstall with `-k` and may be user-0 scoped on modern Android builds.

To delete only certain buckets from the laptop without uninstalling:

- By bucket id:
  - `scripts/delete-buckets.ps1 -BucketId 3,5`
- By exact bucket name:
  scripts/delete-buckets.ps1 -BucketName Social,Games
scripts/delete-buckets.ps1 -BucketName "no\ chess\ just\ studies"

$env:APPBLOCKER_RELEASE_TOKEN = "<GENERATE_A_NEW_RANDOM_TOKEN>"
$env:ORG_GRADLE_PROJECT_appblockerLaptopReleaseToken = $env:APPBLOCKER_RELEASE_TOKEN
scripts/uninstall.ps1 -KeepBuckets
scripts/install.ps1
To keep a bucket but reset its timings from the laptop:

- By bucket id:
  - `scripts/reset-bucket-schedules.ps1 -BucketId 3,5`
- By exact bucket name:
  scripts/reset-bucket-schedules.ps1 -BucketName "social-media"
  scripts/reset-bucket-schedules.ps1 -BucketName "Pokemon\ unite"
  scripts/reset-bucket-schedules.ps1 -BucketName "chrome"
  scripts/reset-bucket-schedules.ps1 -BucketName "whatsapp"
  scripts/reset-bucket-schedules.ps1 -BucketName "google"
  scripts/reset-bucket-schedules.ps1 -BucketName "no\ chess\ just\ studies"

Notes:

- This uses the same `APPBLOCKER_RELEASE_TOKEN` as uninstall.
- Deleting a bucket also deletes its apps/domains and time windows through Room foreign-key cascade.
- Bucket-name deletion is exact-match and deletes all buckets with that exact name.
- Timing reset deletes all schedules in the matched bucket(s) but keeps the bucket plus its apps/domains.
