package com.devicelock.agent

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import android.telecom.TelecomManager
import android.util.Log

/**
 * Thin wrapper around [DevicePolicyManager] that expresses the locking policy
 * a phone-financing agent needs. Every method here requires the app to be the
 * **Device Owner** — see [isDeviceOwner].
 *
 * In production these actions are triggered by commands pushed from the backend
 * (e.g. "installment overdue -> LOCK"). For the POC we trigger them from the UI.
 */
class DeviceLockController(private val context: Context) {

    private val dpm: DevicePolicyManager =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    private val admin = LockAdminReceiver.componentName(context)

    /** True only when this app owns the device and can enforce policy. */
    fun isDeviceOwner(): Boolean = dpm.isDeviceOwnerApp(context.packageName)

    /**
     * Anti-removal policy that applies for the whole life of the loan — set at
     * enrollment and kept on regardless of lock state, so the customer can't
     * factory-reset, safe-boot, or add a user to wipe/escape the agent. Only
     * [releaseDevice] lifts these (loan fully paid). Idempotent.
     */
    fun applyManagedRestrictions() {
        if (!isDeviceOwner()) return
        for (restriction in MANAGED_RESTRICTIONS) {
            dpm.addUserRestriction(admin, restriction)
        }
        grantAgentPermissions()
        protectFromForceStop()
    }

    /**
     * Stops the user from force-stopping the agent or clearing its data from
     * Settings (Android 11+). A force-stopped app receives no push and runs no
     * background work until it is opened again, which silently disables locking.
     */
    private fun protectFromForceStop() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            dpm.setUserControlDisabledPackages(admin, listOf(context.packageName))
        }
    }

    /**
     * The loan is repaid but the lender keeps the phone enrolled for the next one. Unlock, and lift
     * every restriction (factory reset included) so the customer is never trapped. The app stays
     * device-owner, which is what lets a new loan start without wiping the phone.
     */
    fun relaxForRepeatLending() {
        if (!isDeviceOwner()) return
        if (isLocked()) unlock()
        for (restriction in MANAGED_RESTRICTIONS) {
            runCatching { dpm.clearUserRestriction(admin, restriction) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { dpm.setUserControlDisabledPackages(admin, emptyList()) }
        }
    }

    /** A new loan started: apply the anti-removal restrictions again. */
    fun rearm() {
        if (!isDeviceOwner()) return
        applyManagedRestrictions()
    }

    fun managedRestrictionsApplied(): Boolean {
        if (!isDeviceOwner()) return false
        val restrictions = dpm.getUserRestrictions(admin)
        return MANAGED_RESTRICTIONS.all { restrictions.getBoolean(it, false) }
    }

    private fun grantAgentPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        for (permission in AGENT_PERMISSIONS) {
            dpm.setPermissionGrantState(
                admin,
                context.packageName,
                permission,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
            )
        }
        // Lets the lock screen start from the background on stricter OEMs. Not
        // every OS version lets a device owner grant this one, so best effort.
        runCatching {
            dpm.setPermissionGrantState(
                admin,
                context.packageName,
                Manifest.permission.SYSTEM_ALERT_WINDOW,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
            )
        }
    }

    /**
     * Put the device into the "overdue / locked" state:
     *  - Allow our app to run as a kiosk (lock task) and lock it down hard
     *  - Disable debugging while locked
     *  - Show the full-screen payment-reminder lock screen
     *
     * Anti-removal restrictions are already in force from enrollment
     * ([applyManagedRestrictions]); we re-assert them here as belt-and-suspenders.
     */
    fun lock() {
        require(isDeviceOwner()) { "Not device owner" }

        // Permit our package to enter lock-task (kiosk) mode. The dialer is
        // whitelisted alongside it so the lock screen's emergency and support
        // call buttons can actually place a call — a locked customer must never
        // be left with no way to reach help.
        dpm.setLockTaskPackages(admin, lockTaskPackages())

        // Lock the kiosk down hard: no status bar, home, recents, notifications,
        // system info, or long-press power menu. LOCK_TASK_FEATURE_NONE (0) turns
        // every escape affordance off — the customer is left with only our screen.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE)
        }

        // Anti-removal restrictions persist across lock/unlock; ensure they're on.
        applyManagedRestrictions()
        // Disable adb/debugging only while locked.
        dpm.addUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES)

        // Make the lock screen the device HOME, so a reboot lands straight on it
        // with no usable window before it appears.
        setLockScreenAsHome(true)

        markLocked(true)
        // Not shown yet: [reassertLockScreen] keeps retrying until the lock
        // screen reports in, because some OEMs (Samsung One UI) can silently
        // block an activity started from the background.
        setLockScreenShown(false)
        LockCheckinReceiver.schedule(context)
        AgentSync.requestImmediateSync(context)

        showLockScreen()
    }

    /** Bring up the lock screen on top of everything. Never throws. */
    private fun showLockScreen() {
        val intent = Intent(context, LockScreenActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "Could not start the lock screen", it) }
    }

    /**
     * Watchdog, run from the 30-second lock alarm. If the device is meant to be
     * locked but the lock screen has never appeared since the lock command (the
     * launch was blocked or the process was killed), try again and hard-lock the
     * screen so the phone is not left fully usable. Does nothing once the lock
     * screen has been shown, so it never pulls the customer out of the dialer.
     */
    fun reassertLockScreen() {
        if (!isDeviceOwner() || !isLocked() || isLockScreenShown()) return
        Log.w(TAG, "Locked but lock screen not shown; retrying launch")
        showLockScreen()
        runCatching { dpm.lockNow() }
            .onFailure { Log.w(TAG, "lockNow failed", it) }
    }

    /**
     * While temporarily allowing the network panel/settings, pull the lock
     * screen back to the front once that short window expires.
     */
    fun bringLockScreenToFront() {
        if (!isDeviceOwner() || !isLocked()) return
        showLockScreen()
    }

    /** Called by [LockScreenActivity] once it is on screen. */
    fun markLockScreenShown() = setLockScreenShown(true)

    private fun isLockScreenShown(): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_SHOWN, false)

    private fun setLockScreenShown(shown: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_SHOWN, shown).apply()
    }

    /**
     * Route (or stop routing) HOME to our lock screen. While enabled, the
     * launcher is effectively replaced by the lock screen — including at boot.
     *
     * The HOME entry-point is a normally-disabled activity-alias, so when we're
     * not locked it isn't a home candidate at all (no launcher chooser). We
     * enable it and mark it the persistent preferred HOME while locked, and
     * reverse both on unlock.
     */
    private fun setLockScreenAsHome(enabled: Boolean) {
        val alias = ComponentName(context, LOCK_HOME_ALIAS)
        val pm = context.packageManager
        if (enabled) {
            pm.setComponentEnabledSetting(
                alias,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP,
            )
            val filter = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            dpm.addPersistentPreferredActivity(admin, filter, alias)
        } else {
            dpm.clearPackagePersistentPreferredActivities(admin, context.packageName)
            pm.setComponentEnabledSetting(
                alias,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
    }

    /**
     * Return the device to normal use (e.g. after a payment clears). Lifts only
     * the lock-specific restrictions — the anti-removal policy stays in force
     * because the loan is still outstanding.
     */
    /**
     * Packages allowed to run while the kiosk is active: this app, the default
     * dialer (emergency/support calls), and only the narrow network UI needed
     * to get the phone back online.
     */
    private fun lockTaskPackages(): Array<String> {
        val dialer = runCatching {
            (context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager)
                ?.defaultDialerPackage
        }.getOrNull()
        return (listOfNotNull(context.packageName, dialer) + networkSettingsPackages())
            .distinct()
            .toTypedArray()
    }

    /**
     * Re-apply the kiosk allow-list. Needed for phones that locked on an older
     * build before Settings was whitelisted — otherwise the network button
     * cannot open Wi‑Fi settings.
     */
    fun ensureLockTaskPackages() {
        if (!isDeviceOwner() || !isLocked()) return
        runCatching { dpm.setLockTaskPackages(admin, lockTaskPackages()) }
            .onFailure { Log.w(TAG, "setLockTaskPackages failed", it) }
    }

    /** Packages that handle the narrowest network UI we can open on this OEM. */
    fun networkSettingsPackages(): List<String> {
        val intents = networkSettingsIntents()
        val resolved = intents.mapNotNull { intent ->
            context.packageManager
                .resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo
                ?.packageName
        }
        return resolved.distinct()
    }

    /**
     * Intents to try, in order, when the lock screen asks to open network settings.
     *
     * On Android 10+ prefer the Internet panel, which is a compact overlay and
     * returns straight back to the lock screen instead of exposing the full
     * Settings app. Older Android versions have no such panel, so the narrowest
     * fallback we have is Wi-Fi settings.
     */
    fun networkSettingsIntents(): List<Intent> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            add(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY))
        } else {
            add(Intent(Settings.ACTION_WIFI_SETTINGS))
        }
    }.map { it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }

    fun unlock() {
        require(isDeviceOwner()) { "Not device owner" }

        dpm.clearUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES)
        // Hand HOME back to the normal launcher before leaving kiosk mode.
        setLockScreenAsHome(false)
        markLocked(false)
        LockCheckinReceiver.cancel(context)

        // Keep lock-task packages until [clearLockTaskSession] runs *after*
        // stopLockTask(). Clearing them first strands some OEMs (Aquos, etc.)
        // inside a pinned session with no way to exit.
        context.sendBroadcast(
            Intent(ACTION_UNLOCKED).setPackage(context.packageName),
        )
        context.startActivity(
            Intent(context, LockScreenActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_DISMISS, true)
            },
        )
    }

    /** Call only after the lock activity has left lock-task mode. */
    fun clearLockTaskSession() {
        if (!isDeviceOwner()) return
        dpm.setLockTaskPackages(admin, arrayOf())
    }

    /**
     * Loan fully paid: hand the device back to the customer. Lifts every
     * restriction and relinquishes Device Owner, after which the app is an
     * ordinary (uninstallable) app and the device is fully the customer's.
     *
     * Production should gate this on backend confirmation that the loan is
     * COMPLETED; here it is a staff-PIN-gated action.
     */
    fun releaseDevice() {
        if (!isDeviceOwner()) return

        dpm.clearUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES)
        for (restriction in MANAGED_RESTRICTIONS) {
            dpm.clearUserRestriction(admin, restriction)
        }
        dpm.setLockTaskPackages(admin, arrayOf())
        setLockScreenAsHome(false)
        markLocked(false)
        LockCheckinReceiver.cancel(context)

        @Suppress("DEPRECATION")
        dpm.clearDeviceOwnerApp(context.packageName)
    }

    /** Persist desired lock state so the lock screen can re-assert itself on reboot. */
    private fun markLocked(locked: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_LOCKED, locked).apply()
    }

    fun isLocked(): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_LOCKED, false)

    /**
     * Best-effort summary of the current device state for the staff screen.
     */
    fun statusSummary(): String = buildString {
        appendLine("Device owner: ${isDeviceOwner()}")
        appendLine("Managed restrictions: ${managedRestrictionsApplied()}")
        appendLine("Locked (policy): ${isLocked()}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            appendLine("API level: ${Build.VERSION.SDK_INT}")
        }
    }

    companion object {
        private const val PREFS = "device_lock_prefs"
        private const val KEY_LOCKED = "locked"
        private const val KEY_SHOWN = "lock_screen_shown"
        private const val TAG = "DeviceLock"

        /** Broadcast (package-internal) sent whenever the device is unlocked. */
        const val ACTION_UNLOCKED = "com.devicelock.agent.action.UNLOCKED"

        /** Intent extra: lock screen should leave kiosk and finish. */
        const val EXTRA_DISMISS = "dismiss"

        /** Normally-disabled HOME alias enabled only while locked. */
        private const val LOCK_HOME_ALIAS = "com.devicelock.agent.LockHomeAlias"

        /** Anti-removal restrictions kept on for the whole life of the loan. */
        private val MANAGED_RESTRICTIONS = arrayOf(
            UserManager.DISALLOW_FACTORY_RESET,
            UserManager.DISALLOW_SAFE_BOOT,
            UserManager.DISALLOW_ADD_USER,
        )

        private val AGENT_PERMISSIONS = arrayOf(
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_PHONE_NUMBERS,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION,
        )
    }
}
