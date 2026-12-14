package com.kidslauncher.mdm.server

import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val LOG_TAG = "QuickControls"

/**
 * Bits for [com.kidslauncher.mdm.server.dto.PolicyResponse.quickControlsMask] - which switches
 * show up on [com.kidslauncher.mdm.ui.kidsettings.KidSettingsActivity], the launcher's
 * swipe-left-from-home replacement for Android's native Quick Settings shade. Must match the
 * server's `QUICK_CONTROL_*` constants in `handlers/devices.rs`.
 */
object QuickControlFeature {
    const val WIFI: Long = 1
    const val BLUETOOTH: Long = 2
    const val BRIGHTNESS: Long = 4

    /** The sound row (design 18): Sound / Silent (vibrate). Only shows the row - the volume keys
     * and the volume panel still change the ringer, so this is no lock (QA #4). */
    const val SOUND: Long = 8

    /** Touch sounds and vibration (design r9 §4): Android's two switches for taps. Off on a new phone
     * (the parent grants "Modify system settings" first). */
    const val TOUCH: Long = 16

    /** Design 97 §4.3: the kid's own Mobildata switch (Off = only Vibb uses mobile data). In a new phone's default
     * mask (D3). */
    const val MOBILE_DATA: Long = 32

    /** Design 98 §4.1: the kid's own Flymodus switch, shown only while Vibb One holds the assistant role. In a new
     * phone's default mask (D1). */
    const val AIRPLANE: Long = 64

    /** Design 99: Snarveier, the kid's quick panel in the shade (`shortcuts/`). Not a Kid Settings switch: the kid's
     * picker row shows with it. In a new phone's default mask and set on every phone by the server's migration 0148
     * (D2), since Home's flashlight tile went into the panel. */
    const val SHORTCUTS: Long = 128

    /** Design 157 D2: the kid's "Roter skjermen" - Android's own auto-rotate for the whole phone, on Kid Settings and in
     * Snarveier. In a new phone's default mask and set on every phone by the server's migration 0192 (Q3). */
    const val ROTATE: Long = 256
}

/**
 * The MAC randomization a network Vibb adds gets (design 126 A7): an open one (no key)
 * `RANDOMIZATION_NON_PERSISTENT` - a new random address after 4 h away, at the DHCP lease and at least daily, instead
 * of Android's same random address on every visit; one with a key `null`, Android's persistent per-network address (a
 * home or school network would see a new device every day). Only the network's creator may set it, which Vibb is for
 * every network it adds ([QuickControls.connectToWifiNetwork]); API 33, below minSdk.
 */
@Suppress("DEPRECATION")
fun joinMacSetting(secured: Boolean): Int? =
    if (secured) null else android.net.wifi.WifiConfiguration.RANDOMIZATION_NON_PERSISTENT

/**
 * Whether a join may go ahead (design 126 code QA L2): a secured network needs a password. Without one Vibb would add
 * an open profile under that SSID (`KeyMgmt.NONE`), which never connects and shadows the network from then on - so the
 * Wi-Fi page's Connect stays off until the field has text, and [QuickControls.connectToWifiNetwork] refuses it too.
 */
fun joinAllowed(security: WifiSecurity, password: String?): Boolean =
    security != WifiSecurity.UNSUPPORTED && (!security.secured || !password.isNullOrEmpty())

/**
 * A scanned network's security as Vibb's Wi-Fi page joins it (the 131 gate, 2026-11-25): `OPEN` (OWE too, saved open
 * as before), `PSK` (WPA2 personal, with or without WPA3 beside it), `SAE` (WPA3 personal alone), `UNSUPPORTED` (an
 * enterprise, WEP or WAPI network: a password alone never joins it, so Vibb doesn't save one).
 */
enum class WifiSecurity(val secured: Boolean) { OPEN(false), PSK(true), SAE(true), UNSUPPORTED(true) }

/** [WifiSecurity] from a scan result's capabilities string (`[WPA2-PSK-CCMP][RSN-PSK+SAE-CCMP][ESS]` and the like). */
fun wifiSecurityOf(capabilities: String?): WifiSecurity {
    val caps = capabilities.orEmpty()
    return when {
        caps.contains("WAPI") || caps.contains("EAP") || caps.contains("WEP") -> WifiSecurity.UNSUPPORTED
        caps.contains("PSK") -> WifiSecurity.PSK
        caps.contains("SAE") -> WifiSecurity.SAE
        else -> WifiSecurity.OPEN
    }
}

/**
 * The security a network Vibb adds is saved with (the 131 gate, 2026-11-25): a WPA2 one (WPA3 beside it or not)
 * `SECURITY_TYPE_PSK`, which Android saves with its own WPA3 upgrade beside it (`wpa2-psk` and `wpa3-sae^` in `cmd wifi
 * list-networks`); a WPA3-only one `SECURITY_TYPE_SAE`, so it joins where a vendor turned that upgrade off; an open one
 * open; an unsupported one `null` (never saved). The old `allowedKeyManagement` with both `WPA_PSK` and `SAE` set was
 * read by Android as WPA3 alone: such a network never matched a WPA2-only router. API 30.
 */
@Suppress("DEPRECATION")
fun joinSecurityType(security: WifiSecurity): Int? = when (security) {
    WifiSecurity.OPEN -> android.net.wifi.WifiConfiguration.SECURITY_TYPE_OPEN
    WifiSecurity.PSK -> android.net.wifi.WifiConfiguration.SECURITY_TYPE_PSK
    WifiSecurity.SAE -> android.net.wifi.WifiConfiguration.SECURITY_TYPE_SAE
    WifiSecurity.UNSUPPORTED -> null
}

/**
 * Direct, silent Device-Owner API calls backing the Quick Controls screen - deliberately not
 * Android's own Quick Settings tiles or panel intents (`Settings.Panel.ACTION_WIFI` etc.), since
 * this whole screen exists specifically to give a kid safe toggle access without depending on any
 * Android UI surface a third-party app could also publish into (see
 * [AppEnforcer.applyVpnRestrictions] for the concrete case - Tailscale's own Quick Settings tile
 * bypassing its managed-config restriction - that motivated this).
 */
object QuickControls {

    /** The adapter via [BluetoothManager] (`BluetoothAdapter.getDefaultAdapter()` is deprecated). */
    private fun bluetoothAdapter(context: Context): BluetoothAdapter? =
        context.applicationContext.getSystemService(BluetoothManager::class.java)?.adapter

    /**
     * [WifiManager.setWifiEnabled] is deprecated for regular apps since Android 10, which always
     * fails it silently (returns false, does nothing) - but Device Owner apps are explicitly
     * exempted from that restriction, so this still works for us with zero prompts.
     */
    fun setWifiEnabled(context: Context, enabled: Boolean): Boolean {
        return try {
            val wifiManager =
                context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiManager.setWifiEnabled(enabled)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to set WiFi enabled=$enabled", e)
            false
        }
    }

    fun isWifiEnabled(context: Context): Boolean {
        return try {
            val wifiManager =
                context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiManager.isWifiEnabled
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to read WiFi enabled state", e)
            false
        }
    }

    /**
     * Same Device-Owner exemption as WiFi above, this time for the Android 13+ restriction on
     * [BluetoothAdapter.enable]/[BluetoothAdapter.disable]. Also silently self-grants
     * `BLUETOOTH_CONNECT` first (a normal runtime permission, not blocked from Device-Owner
     * self-granting the way `CAMERA` is on Android 12+) since that's required to call these on
     * API 31+, and a kid should never see a system permission dialog on this screen.
     */
    fun setBluetoothEnabled(
        context: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
        enabled: Boolean,
    ): Boolean {
        return try {
            grantBluetoothConnectIfNeeded(context, dpm, admin)
            val adapter = bluetoothAdapter(context) ?: return false
            @Suppress("DEPRECATION", "MissingPermission")
            if (enabled) adapter.enable() else adapter.disable()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to set Bluetooth enabled=$enabled", e)
            false
        }
    }

    @Suppress("MissingPermission")
    fun isBluetoothEnabled(context: Context): Boolean {
        return bluetoothAdapter(context)?.isEnabled == true
    }

    /** `internal`: the Bluetooth page grants it before its first list read (design 52). */
    internal fun grantBluetoothConnectIfNeeded(
        context: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        selfGrantPermission(context, dpm, admin, android.Manifest.permission.BLUETOOTH_CONNECT)
    }

    /**
     * Shared by every self-granted runtime permission this screen needs (BLUETOOTH_CONNECT above,
     * plus BLUETOOTH_SCAN and NEARBY_WIFI_DEVICES below) - Device Owner can silently flip a normal
     * runtime permission to granted with no dialog, the same mechanism used throughout this file.
     * `internal`, not `private`, so LocateCommands.kt can reuse it too - `private` on a member here
     * means private to this object, not merely file-scoped.
     *
     * Skips the DPM call entirely if already granted - confirmed live that re-issuing an
     * already-granted permission still triggers GrapheneOS/Android's "your organization allows
     * this app to access X" transparency notification every time, which turned into a real
     * every-2-minutes-forever annoyance for ACCESS_BACKGROUND_LOCATION specifically, since
     * [LocateCommands.currentLocation] (unlike the other self-grants here, which only run when a
     * kid opens the relevant Quick Controls screen) calls this on every single sync cycle.
     */
    internal fun selfGrantPermission(
        context: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
        permission: String,
    ) {
        val alreadyGranted = androidx.core.content.ContextCompat.checkSelfPermission(
            context,
            permission,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (alreadyGranted) return

        try {
            dpm.setPermissionGrantState(
                admin,
                context.packageName,
                permission,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
            )
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to self-grant $permission", e)
        }
    }

    /**
     * Grants one of our own permissions by policy (POLICY_FIXED) unless the DPM already holds it
     * granted - unlike [selfGrantPermission], which skips anything `checkSelfPermission` reports
     * as granted, including a grant a role made (then a role hand-back revokes it and kills us,
     * QA 09 #6). See [shouldFixOwnPermission].
     */
    internal fun fixOwnPermission(
        context: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
        permission: String,
    ) {
        try {
            val state = dpm.getPermissionGrantState(admin, context.packageName, permission)
            if (!shouldFixOwnPermission(state, selfGranted = true)) return
            dpm.setPermissionGrantState(admin, context.packageName, permission, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to fix own permission $permission", e)
        }
    }

    /**
     * [DevicePolicyManager.setSystemSetting] is a Device-Owner-only API restricted to a small
     * whitelist of settings keys - [Settings.System.SCREEN_BRIGHTNESS] is one of them, so this
     * works silently with no permission prompt (unlike a regular app, which needs the special
     * `WRITE_SETTINGS` app-op the user has to grant manually). Forces manual brightness mode
     * first, or auto-brightness would immediately override a slider drag.
     */
    fun setBrightness(dpm: DevicePolicyManager, admin: ComponentName, value: Int) {
        val clamped = value.coerceIn(0, 255)
        try {
            dpm.setSystemSetting(
                admin,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL.toString(),
            )
            dpm.setSystemSetting(admin, Settings.System.SCREEN_BRIGHTNESS, clamped.toString())
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to set brightness=$clamped", e)
        }
    }

    fun currentBrightness(context: Context): Int {
        return try {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        } catch (e: Exception) {
            128
        }
    }

    /**
     * The kid's sound row as the phone is now ([soundRowState], design 18): ringer mode,
     * interruption filter (DND), vibrator and notification-policy access, each read defensively -
     * an unreadable value makes the row read-only, never a guess that could end a DND.
     */
    fun soundState(context: Context): SoundRowState? {
        val app = context.applicationContext
        val hasVibrator = try {
            app.getSystemService(VibratorManager::class.java)?.defaultVibrator?.hasVibrator() == true
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to read the vibrator", e)
            false
        }
        val access = try {
            app.getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true
        } catch (e: Exception) {
            false
        }
        val state = soundRowState(ringerMode(app), interruptionFilter(app), hasVibrator, access)
        if (!access && state?.note == SoundNote.USE_VOLUME_KEYS) {
            // Defensive (QA #3): the device owner has policy access on Android 14-16, so this
            // should never be logged on a provisioned phone.
            Log.w(LOG_TAG, "No notification-policy access: the sound row can't leave Silent")
        }
        return state
    }

    /** `AudioManager.getRingerMode()`, -1 when unreadable. */
    fun ringerMode(context: Context): Int = try {
        context.applicationContext.getSystemService(AudioManager::class.java)?.ringerMode ?: -1
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Failed to read the ringer mode", e)
        -1
    }

    /** `NotificationManager.getCurrentInterruptionFilter()`, 0 (unknown) when unreadable. */
    fun interruptionFilter(context: Context): Int = try {
        context.applicationContext.getSystemService(NotificationManager::class.java)?.currentInterruptionFilter
            ?: NotificationManager.INTERRUPTION_FILTER_UNKNOWN
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Failed to read the interruption filter", e)
        NotificationManager.INTERRUPTION_FILTER_UNKNOWN
    }

    /**
     * A tap on the sound row: re-reads the state ([soundTapMode] on a fresh [soundState], so a
     * DND that began after the render is never ended) and sets Normal or Vibrate - never Silent,
     * never DND or an interruption filter. Returns whether the ringer mode was set; a
     * SecurityException (policy access needed to leave Silent) is caught per tap.
     */
    fun setSound(context: Context, choice: SoundChoice): Boolean {
        val mode = soundTapMode(soundState(context), choice) ?: return false
        return try {
            val audio = context.applicationContext.getSystemService(AudioManager::class.java) ?: return false
            audio.ringerMode = mode
            true
        } catch (e: SecurityException) {
            Log.w(LOG_TAG, "Setting the ringer mode to $mode was refused", e)
            false
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to set the ringer mode to $mode", e)
            false
        }
    }

    /** One touch write at a time, in the order of the taps (qa-r9-revision-check N2): the sound
     * switch's `loadSoundEffects()` can take seconds, and two writes must never finish out of order. */
    private val touchWrites = Mutex()

    /** Deprecated since API 33 (an app should follow the user's choice through `VibrationAttributes`), but still
     * the public key Android's own Touch feedback toggle writes and an app with the app-op may write. */
    @Suppress("DEPRECATION")
    private val HAPTIC_FEEDBACK_KEY = Settings.System.HAPTIC_FEEDBACK_ENABLED

    /**
     * The kid's touch row as the phone is now ([touchRowState], design r9 §4): both keys (missing =
     * on, as Android reads them), whether the phone vibrates and whether the "Modify system
     * settings" app-op is granted - the one way to write them (`Settings.System.canWrite`).
     */
    fun touchState(context: Context): TouchRowState {
        val app = context.applicationContext
        fun read(key: String): Int? = try {
            Settings.System.getInt(app.contentResolver, key)
        } catch (e: Exception) {
            null
        }
        val hasVibrator = try {
            app.getSystemService(VibratorManager::class.java)?.defaultVibrator?.hasVibrator() == true
        } catch (e: Exception) {
            false
        }
        val canWrite = try {
            Settings.System.canWrite(app)
        } catch (e: Exception) {
            false
        }
        return touchRowState(
            read(Settings.System.SOUND_EFFECTS_ENABLED), read(HAPTIC_FEEDBACK_KEY), hasVibrator, canWrite,
        )
    }

    /** "Lyd ved trykk": the setting, then the click samples loaded or freed as Android's Settings does
     * (AudioService gates every view's click sound on the setting). Whether the setting was written. */
    suspend fun setTouchSounds(context: Context, on: Boolean): Boolean = withContext(Dispatchers.IO) {
        touchWrites.withLock {
            val written = putTouch(context, Settings.System.SOUND_EFFECTS_ENABLED, on)
            if (written) {
                try {
                    val audio = context.applicationContext.getSystemService(AudioManager::class.java)
                    if (on) audio?.loadSoundEffects() else audio?.unloadSoundEffects()
                } catch (e: Exception) {
                    Log.w(LOG_TAG, "Failed to load or free the touch sounds", e)
                }
            }
            written
        }
    }

    /** "Vibrasjon ved trykk": `HAPTIC_FEEDBACK_ENABLED`. Whether it was written. */
    suspend fun setTouchVibration(context: Context, on: Boolean): Boolean = withContext(Dispatchers.IO) {
        touchWrites.withLock { putTouch(context, HAPTIC_FEEDBACK_KEY, on) }
    }

    /** Both public keys; without the app-op Android refuses (SecurityException, or IllegalArgumentException
     * for a key it doesn't let an app write) - the caller's re-read then flips the switch back. */
    private fun putTouch(context: Context, key: String, on: Boolean): Boolean = try {
        Settings.System.putInt(context.applicationContext.contentResolver, key, if (on) 1 else 0)
    } catch (e: SecurityException) {
        Log.w(LOG_TAG, "Writing $key was refused", e)
        false
    } catch (e: IllegalArgumentException) {
        Log.w(LOG_TAG, "Writing $key was refused", e)
        false
    }

    /** One rotation write at a time (design 157 §3.1): the off path writes two keys, in order. */
    private val rotateWrites = Mutex()

    /** The setting a rotate row watches (design 157 D4): a change from anywhere - Android's tile in a pause, adb -
     * shows at once. */
    val autoRotateUri: android.net.Uri get() = Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION)

    /** The kid's rotate row as the phone is now ([autoRotateRow], design 157 §3.1). */
    fun autoRotateState(context: Context): AutoRotateRow {
        val app = context.applicationContext
        val accelerometer = try {
            Settings.System.getInt(app.contentResolver, Settings.System.ACCELEROMETER_ROTATION)
        } catch (e: Exception) {
            null
        }
        val canWrite = try {
            Settings.System.canWrite(app)
        } catch (e: Exception) {
            null
        }
        return autoRotateRow(accelerometer, canWrite)
    }

    /**
     * The kid's "Roter skjermen" (design 157 D1) - the one place that writes `ACCELEROMETER_ROTATION` and
     * `USER_ROTATION` (`AutoRotateTest`'s scan). On: auto-rotate on. Off: the user rotation set to the natural one
     * first, then auto-rotate off, so the lock lands upright even when the phone is held sideways. Needs the "Modify
     * system settings" app-op; whether the switch was written (the caller reads the row back).
     */
    suspend fun setAutoRotate(context: Context, on: Boolean): Boolean = withContext(Dispatchers.IO) {
        rotateWrites.withLock {
            if (!on && !putRotation(context, Settings.System.USER_ROTATION, Surface.ROTATION_0)) return@withLock false
            putRotation(context, Settings.System.ACCELEROMETER_ROTATION, if (on) 1 else 0)
        }
    }

    /** Both public keys; without the app-op Android refuses - the caller's re-read then flips the switch back. */
    private fun putRotation(context: Context, key: String, value: Int): Boolean = try {
        Settings.System.putInt(context.applicationContext.contentResolver, key, value)
    } catch (e: SecurityException) {
        Log.w(LOG_TAG, "Writing $key was refused", e)
        false
    } catch (e: IllegalArgumentException) {
        Log.w(LOG_TAG, "Writing $key was refused", e)
        false
    }

    private fun wifiManager(context: Context): WifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    /**
     * WifiManager's scan/connect/configured-network APIs all hard-require system-wide Location to
     * be on - confirmed live via `WifiService`'s own `SecurityException("Location mode is disabled
     * for the device")`, thrown regardless of any app permission held (NEARBY_WIFI_DEVICES, which
     * had neverForLocation until design 125, only covered the runtime-permission side of this, not
     * this separate unconditional platform check). [WifiNetworksActivity] uses these to
     * silently flip Location on for the duration of that screen only (via the dedicated
     * Device-Owner API, no Settings/dialog involved) and restore whatever it was on exit - not a
     * permanent change to the phone's Location setting.
     */
    fun isLocationEnabled(context: Context): Boolean {
        val lm = context.applicationContext
            .getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
        return lm.isLocationEnabled
    }

    fun setLocationEnabled(dpm: DevicePolicyManager, admin: ComponentName, enabled: Boolean) {
        try {
            dpm.setLocationEnabled(admin, enabled)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to set location enabled=$enabled", e)
        }
    }

    /**
     * `savedNetworkId` is non-null when this SSID is already in the on-device saved-network list
     * (from [WifiManager.getPrivilegedConfiguredNetworks]) - lets the UI show "Saved"/"Connected"
     * and skip the password prompt (reconnect via the existing saved config) instead of asking
     * for a password again on a network already joined once.
     */
    data class WifiNetworkInfo(
        val ssid: String,
        val security: WifiSecurity,
        val signalLevel: Int,
        val savedNetworkId: Int?,
        val isConnected: Boolean,
    )

    /**
     * Kicks off a scan and delivers results once, via [WifiManager.SCAN_RESULTS_AVAILABLE_ACTION]
     * - not a live/repeating callback. Self-grants `NEARBY_WIFI_DEVICES` first: on Android 13+
     * that's what [WifiManager.startScan]/[WifiManager.scanResults] need instead of the old
     * location-permission requirement, and Device Owner can flip it on with no dialog same as
     * every other permission in this file. Since design 125 the manifest has no `neverForLocation`
     * (the scans are used for location), so the scan reads need the fine location permission too.
     */
    fun scanWifiNetworks(
        context: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
        onResult: (List<WifiNetworkInfo>) -> Unit,
    ) {
        selfGrantPermission(context, dpm, admin, android.Manifest.permission.NEARBY_WIFI_DEVICES)
        selfGrantPermission(context, dpm, admin, android.Manifest.permission.ACCESS_FINE_LOCATION)
        val appContext = context.applicationContext
        val wm = wifiManager(appContext)
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            appContext,
            android.Manifest.permission.NEARBY_WIFI_DEVICES,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        Log.i(LOG_TAG, "scanWifiNetworks: NEARBY_WIFI_DEVICES granted=$granted")

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                try {
                    appContext.unregisterReceiver(this)
                } catch (e: Exception) {
                    // Already unregistered - harmless.
                }
                onResult(collectWifiNetworks(wm))
            }
        }
        try {
            appContext.registerReceiver(
                receiver,
                IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
                Context.RECEIVER_NOT_EXPORTED,
            )
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to register WiFi scan receiver", e)
        }

        val started = try {
            @Suppress("DEPRECATION")
            wm.startScan()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to start WiFi scan", e)
            false
        }
        Log.i(LOG_TAG, "scanWifiNetworks: startScan() returned $started")
        if (!started) {
            try {
                appContext.unregisterReceiver(receiver)
            } catch (e: Exception) {
                // Already unregistered - harmless.
            }
            onResult(collectWifiNetworks(wm))
        }
    }

    /**
     * [WifiManager.getConfiguredNetworks] is deprecated and returns an empty list for regular
     * apps targeting API 29+, but - like every other WiFi API in this file - still returns the
     * real list for Device Owner apps. There is no non-deprecated equivalent with the same scope
     * (the newer [WifiManager.getCallerConfiguredNetworks] only sees networks this app itself
     * added, not ones already saved before this feature existed or added via Settings).
     */
    @Suppress("DEPRECATION")
    private fun collectWifiNetworks(wm: WifiManager): List<WifiNetworkInfo> {
        val saved = try {
            wm.configuredNetworks ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        val savedIdBySsid = saved.associate { it.SSID?.trim('"').orEmpty() to it.networkId }
        val currentSsid = saved
            .firstOrNull { it.status == android.net.wifi.WifiConfiguration.Status.CURRENT }
            ?.SSID?.trim('"')

        val results = try {
            wm.scanResults ?: emptyList()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "getScanResults() threw", e)
            emptyList()
        }
        // Security review P-L4: counts only - nearby networks' names say where the kid is.
        Log.i(LOG_TAG, "collectWifiNetworks: raw scanResults=${results.size}, configuredNetworks=${saved.size}")

        return results
            .mapNotNull { result -> result.SSID?.takeIf { it.isNotBlank() }?.let { it to result } }
            .distinctBy { it.first }
            .map { (ssid, result) ->
                WifiNetworkInfo(
                    ssid = ssid,
                    security = wifiSecurityOf(result.capabilities),
                    signalLevel = wm.calculateSignalLevel(result.level),
                    savedNetworkId = savedIdBySsid[ssid],
                    isConnected = ssid == currentSsid,
                )
            }
            .sortedWith(
                compareByDescending<WifiNetworkInfo> { it.isConnected }
                    .thenByDescending { it.signalLevel },
            )
    }

    /**
     * Connects to a network, saving it first if it isn't already ([savedNetworkId] null).
     * [WifiManager.addNetworkPrivileged] (API 30+) is Device-Owner-privileged the same way
     * [setWifiEnabled] is - the same tier of access Settings itself uses. The security comes from
     * the scan ([joinSecurityType]): WPA2 with Android's WPA3 upgrade, WPA3 alone, or open; an
     * unsupported network (enterprise, WEP) is never saved.
     *
     * `WifiConfiguration` is deprecated as a whole since API 36 (in favour of network suggestions
     * and specifiers, which can't save a system network for every app), but
     * [WifiManager.addNetworkPrivileged] - the device-owner API this needs, not deprecated - still
     * takes one, and [WifiManager.enableNetwork]/[WifiManager.removeNetwork] work on its ids. So
     * the deprecation is suppressed here only, with the config built exactly as before.
     *
     * There is no public callback-based connect API on this platform version (the documented
     * `WifiManager.connect(int, ActionListener)` is a hidden/system-only overload, not present in
     * the public SDK this app compiles against) - [WifiManager.enableNetwork] with
     * `disableOthers = true` is the real public mechanism, and it only reports whether the
     * request itself was accepted, not whether the device actually associates. The caller is
     * expected to poll [scanWifiNetworks] afterwards and check [WifiNetworkInfo.isConnected] to
     * learn the real outcome (see `WifiNetworksActivity.pollForConnection`) - a wrong password
     * shows up as a silent connect/retry loop rather than a clean failure either way.
     */
    @Suppress("DEPRECATION")
    fun connectToWifiNetwork(
        context: Context,
        ssid: String,
        password: String?,
        security: WifiSecurity,
        savedNetworkId: Int?,
    ): Boolean {
        val wm = wifiManager(context)
        val type = joinSecurityType(security)
        if (savedNetworkId == null && (type == null || !joinAllowed(security, password))) {
            Log.w(LOG_TAG, "An unsupported network, or a secured one without a password: not added")
            return false
        }
        return try {
            val networkId = savedNetworkId ?: run {
                val config = android.net.wifi.WifiConfiguration().apply {
                    SSID = "\"$ssid\""
                    // Design 126 A7: a fresh address on an open network; Vibb adds it, so as its creator it may.
                    joinMacSetting(security.secured)?.let { macRandomizationSetting = it }
                    setSecurityParams(type ?: return false)
                    if (security.secured) preSharedKey = "\"$password\""
                }
                val result = wm.addNetworkPrivileged(config)
                if (result.statusCode != WifiManager.AddNetworkResult.STATUS_SUCCESS) {
                    Log.w(LOG_TAG, "addNetworkPrivileged failed: ${result.statusCode}")
                    return false
                }
                result.networkId
            }
            wm.enableNetwork(networkId, true)
        } catch (e: Exception) {
            val failure = e.javaClass.simpleName
            Log.w(LOG_TAG, "Failed to connect to the WiFi network: $failure")
            false
        }
    }

    /** [WifiManager.removeNetwork] - deprecated with `WifiConfiguration`, see [connectToWifiNetwork]. */
    @Suppress("DEPRECATION")
    fun forgetWifiNetwork(context: Context, networkId: Int): Boolean {
        return try {
            wifiManager(context).removeNetwork(networkId)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to forget WiFi network id=$networkId", e)
            false
        }
    }

    /**
     * One row of the Bluetooth page. [audio] = an A2DP sink (Connect/Disconnect through the A2DP
     * proxy); [state] for an audio device is the proxy's, for anything else the ACL link (design 52).
     * The name and address stay in memory: never logged.
     */
    data class BluetoothDeviceInfo(
        val name: String,
        val address: String,
        val bonded: Boolean,
        val audio: Boolean,
        val state: BtLink,
        /** An audio device by its UUIDs or its class ([btAudioClass], S-L5): pairing offered without the parent's
         * any-device switch. */
        val audioClass: Boolean = audio,
    ) {
        val connected: Boolean get() = state == BtLink.CONNECTED

        override fun toString() = "BluetoothDeviceInfo(bonded=$bonded, audio=$audio, audioClass=$audioClass, state=$state)"
    }

    /**
     * [BluetoothDevice.isConnected] (`@SystemApi`, on the sdk list, needs only `BLUETOOTH_CONNECT`):
     * the ACL link, any profile - the mark of a non-audio device (a watch, a keyboard). Fails soft to
     * `false`.
     */
    private fun BluetoothDevice.isConnectedReflective(): Boolean {
        return try {
            javaClass.getMethod("isConnected").invoke(this) as? Boolean ?: false
        } catch (e: Exception) {
            false
        }
    }

    /** A device's row; [proxies] null (a device found by the scan, no proxy) = the ACL mark. */
    @Suppress("MissingPermission")
    private fun BluetoothDevice.toInfo(proxies: BluetoothAudio.Proxies?): BluetoothDeviceInfo {
        val deviceName = try {
            name
        } catch (e: Exception) {
            null
        } ?: address
        val uuidList = try {
            uuids?.map { it.uuid.toString() }.orEmpty()
        } catch (e: Exception) {
            emptyList()
        }
        val kind = btKind(uuidList)
        val a2dpState = if (kind == BtKind.A2DP) BluetoothAudio.a2dpState(proxies, this) else null
        val leAudio = hasLeAudio(uuidList)
        // The ACL link only where btLink reads it (not for a plain A2DP device the proxy answers for).
        val acl = (kind != BtKind.A2DP || a2dpState == null || leAudio) && isConnectedReflective()
        val major = try {
            bluetoothClass?.majorDeviceClass
        } catch (e: Exception) {
            null
        }
        return BluetoothDeviceInfo(
            name = deviceName,
            address = address,
            bonded = bondState == BluetoothDevice.BOND_BONDED,
            audio = kind == BtKind.A2DP,
            state = btLink(kind, leAudio, a2dpState, acl),
            audioClass = btAudioClass(major, kind),
        )
    }

    /** The bonded devices with their states, read on IO through the screen's proxies. */
    @Suppress("MissingPermission")
    suspend fun bondedBluetoothDevices(context: Context, session: BluetoothAudio.Session?): List<BluetoothDeviceInfo> {
        val proxies = session?.proxies()
        return withContext(Dispatchers.IO) {
            val adapter = bluetoothAdapter(context) ?: return@withContext emptyList()
            try {
                adapter.bondedDevices.map { it.toInfo(proxies) }
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Reading the bonded devices failed: ${BluetoothAudio.failure(e)}")
                emptyList()
            }
        }
    }

    /** A device the scan found, read on IO (no proxy: the ACL mark; such a row only pairs). */
    suspend fun foundBluetoothDevice(device: BluetoothDevice): BluetoothDeviceInfo =
        withContext(Dispatchers.IO) { device.toInfo(null) }

    /**
     * Re-reads a single already-known device's state (after `ACTION_BOND_STATE_CHANGED`, the A2DP
     * or ACL broadcasts, a tap) without a rescan. On IO.
     */
    @Suppress("MissingPermission")
    suspend fun bluetoothDeviceInfo(context: Context, session: BluetoothAudio.Session?, address: String): BluetoothDeviceInfo? {
        val proxies = session?.proxies()
        return withContext(Dispatchers.IO) {
            val adapter = bluetoothAdapter(context) ?: return@withContext null
            try {
                adapter.getRemoteDevice(address).toInfo(proxies)
            } catch (e: Exception) {
                null
            }
        }
    }

    /**
     * Starts discovery and streams newly-found devices to [onDeviceFound] as they're seen
     * (Android's own discovery mechanism is inherently incremental, unlike the one-shot WiFi scan
     * above), then calls [onFinished] once discovery naturally ends (~12s). Returns the receiver
     * so the caller can unregister it in `onStop`/`onDestroy` via [stopBluetoothScan] - unlike the
     * WiFi scan helper, this one can't self-unregister after a single event. `null` when no discovery runs (no adapter,
     * the receiver refused, or `startDiscovery()` false): no [onFinished] comes then.
     */
    @Suppress("MissingPermission")
    fun scanBluetoothDevices(
        context: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
        onDeviceFound: (BluetoothDevice) -> Unit,
        onFinished: () -> Unit,
    ): BroadcastReceiver? {
        selfGrantPermission(context, dpm, admin, android.Manifest.permission.BLUETOOTH_SCAN)
        grantBluetoothConnectIfNeeded(context, dpm, admin)
        val adapter = bluetoothAdapter(context)
        if (adapter == null) {
            Log.w(LOG_TAG, "scanBluetoothDevices: no default BluetoothAdapter")
            return null
        }
        val appContext = context.applicationContext
        val scanGranted = androidx.core.content.ContextCompat.checkSelfPermission(
            appContext,
            android.Manifest.permission.BLUETOOTH_SCAN,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        Log.i(
            LOG_TAG,
            "scanBluetoothDevices: BLUETOOTH_SCAN granted=$scanGranted, adapter.isEnabled=${adapter.isEnabled}",
        )

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val device = intent.getParcelableExtra(
                            BluetoothDevice.EXTRA_DEVICE,
                            BluetoothDevice::class.java,
                        )
                        device?.let(onDeviceFound)
                    }

                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> onFinished()
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        try {
            // EXPORTED: the Bluetooth app (uid 1002) sends these; AOSP's BroadcastSkipPolicy skips a NOT_EXPORTED receiver for any sender but root/system/us ("Exported Denial"), and they are <protected-broadcast>s, so no other app can send them.
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to register Bluetooth discovery receiver", e)
            return null
        }
        val discoveryStarted = try {
            adapter.startDiscovery()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to start Bluetooth discovery", e)
            false
        }
        Log.i(LOG_TAG, "scanBluetoothDevices: startDiscovery() returned $discoveryStarted")
        if (!discoveryStarted) {
            // No discovery, so no ACTION_DISCOVERY_FINISHED will come: null tells the caller nothing runs (design 111
            // code QA L3 - a page waiting for the end would wait, and rescan, for ever).
            try {
                appContext.unregisterReceiver(receiver)
            } catch (e: Exception) {
                // Already unregistered - harmless.
            }
            return null
        }
        return receiver
    }

    fun stopBluetoothScan(context: Context, receiver: BroadcastReceiver?) {
        receiver?.let {
            try {
                context.applicationContext.unregisterReceiver(it)
            } catch (e: Exception) {
                // Already unregistered - harmless.
            }
        }
        try {
            @Suppress("MissingPermission")
            bluetoothAdapter(context)?.cancelDiscovery()
        } catch (e: Exception) {
            // Ignore - best-effort cleanup.
        }
    }

    @Suppress("MissingPermission")
    fun pairBluetoothDevice(context: Context, address: String): Boolean {
        val adapter = bluetoothAdapter(context) ?: return false
        return try {
            adapter.getRemoteDevice(address).createBond()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Pairing failed: ${BluetoothAudio.failure(e)}")
            false
        }
    }

    /**
     * [BluetoothDevice.removeBond] has no public equivalent - there is simply no other way to
     * unpair a device from app code, so this reflects into the hidden method, a long-standing,
     * widely-used pattern for exactly this gap. Fails soft (logs, returns false) rather than
     * crashing if some OS build ever removes/renames it.
     */
    @Suppress("MissingPermission")
    fun forgetBluetoothDevice(context: Context, address: String): Boolean {
        val adapter = bluetoothAdapter(context) ?: return false
        return try {
            val device = adapter.getRemoteDevice(address)
            val method = device.javaClass.getMethod("removeBond")
            method.invoke(device) as? Boolean ?: false
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Forget failed (hidden removeBond API): ${BluetoothAudio.failure(e)}")
            false
        }
    }

    /**
     * Connect = A2DP's hidden `connect(device)` through the proxy ([BluetoothAudio.connect]; a
     * connected device that isn't routed is made active instead). Not `BluetoothDevice.connect()`:
     * reachable, but the service asks `BLUETOOTH_PRIVILEGED` + `MODIFY_PHONE_STATE` (design 52 §0).
     * `true` = asked; the A2DP broadcast is the truth.
     */
    suspend fun connectBluetoothDevice(context: Context, session: BluetoothAudio.Session, address: String): Boolean =
        BluetoothAudio.connect(context, session, address)

    /** Disconnect the whole headset: A2DP and HFP ([BluetoothAudio.disconnect]). */
    suspend fun disconnectBluetoothDevice(context: Context, session: BluetoothAudio.Session, address: String): Boolean =
        BluetoothAudio.disconnect(context, session, address)
}
