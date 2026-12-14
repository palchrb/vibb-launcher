package com.kidslauncher.mdm.server

import android.app.PendingIntent
import android.app.admin.DeviceAdminInfo
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.location.Location
import com.kidslauncher.mdm.zones.withFixCheck
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import com.kidslauncher.mdm.NOTIFICATION_CHANNEL_RING
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.RING_NOTIFICATION_ID
import com.kidslauncher.mdm.places.AttemptPath
import com.kidslauncher.mdm.places.WifiPlaces
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.zones.ZoneWatch
import com.kidslauncher.mdm.zones.fixCheck
import com.kidslauncher.mdm.zones.fixClaimedM
import com.kidslauncher.mdm.zones.fixSky
import com.kidslauncher.mdm.zones.fixSupported
import com.kidslauncher.mdm.zones.withFixCheck
import com.kidslauncher.mdm.zones.withFixSupported
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

private const val LOG_TAG = "LocateCommands"
private const val RING_DURATION_MS = 30_000L
// The balanced path's wait (design 64 §4.4); the precise path's are [preciseFix]'s.
private const val FRESH_LOCATION_TIMEOUT_MS = 15_000L

// An active fetch (requestFreshFix) shows Android's location-in-use indicator and visibly slows
// down the sync it runs in - confirmed live, reported as "Sync now takes longer and the green
// location dot shows up every time." How often one happens is the parent's location policy now
// (handy step 6: off / on request / every N >= 10 minutes - see locationAction); a `locate`
// command ("Update location now") always asks for a fresh fix unless location is off (security
// review P-L2: a `ring` doesn't).
private const val CACHED_LOCATION_PROVIDER = "kid_phone_cached"

// Design 64 step 2 (Q-1): the kept slot - a passive or series fix kept for the next heartbeat or
// crossing, never the cached (reported) fix. Default prefs, a CachedFix JSON.
private const val KEPT_FIX_KEY = "zone_kept_fix"

// Security review P-L2's fix round (L2): set, in one commit, before a fix switches Location on, cleared after its
// restore - a process that dies mid-fix leaves it, and the next sync switches Location back off.
private const val LOCATION_SWITCHED_ON_KEY = "location_switched_on_by_fix"

// Android's location-in-use indicator fires on *any* LocationManager query that returns a fix -
// confirmed live, the passive getLastKnownLocation() fallback below was still triggering it (and
// still touching LocationManager) on every throttled-skip sync, even after gating the active fetch
// alone. This app now keeps its own copy of the last fix it obtained instead, so a skipped cycle
// can hand that back without calling into LocationManager at all.
// Design 64 step 2: the fix's own provider and mock flag ride along (an older cache has neither:
// the provider unknown, not mock), so a cached re-send reports where the fix came from.
@Serializable
private data class CachedFix(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float?,
    val timeMs: Long,
    val provider: String? = null,
    val mock: Boolean = false,
    /** The fix's elapsed realtime and boot: its age at send is told by them, never by the wall clock. */
    val elapsedMs: Long? = null,
    val bootCount: Int = -1,
    /** Design 131: what confirmed a Wi-Fi fix (`gnss`, `link`), kept with it for every re-send. */
    val check: String? = null,
    /** Design 146 build: a kept satellite fix's `satellites` extra (`null` none) - the heartbeat weighs it again. */
    val satellites: Int? = null,
    /** Design 146 (code QA M3): a `link` Wi-Fi fix's D3 support, kept across a new process for the passive feed's keep. */
    val supported: Boolean = false,
    /** Design 160 (QA M2): a kept satellite fix's strongest C/N0 and claimed accuracy (`null` none), beside its satellites. */
    val maxCn0: Int? = null,
    val claimedM: Float? = null,
    /** Design 160 D3 (code QA L1): its satellites borrowed from its stream's sky. */
    val sky: Boolean = false,
)

/**
 * Find My Device: locate/ring/lock/wipe, dispatched from [MdmSyncWorker] whenever the server's
 * `pendingCommand` is present - never a push, same 2-minute-polling tradeoff as everything else in
 * this app. Same "direct, silent Device-Owner API" style as [QuickControls].
 */
object LocateCommands {

    /**
     * Plain [android.location.LocationManager], never `FusedLocationProviderClient` - this app has
     * no Google Play Services anywhere (GrapheneOS has none). Self-grants the location permissions
     * first, and - separately - ensures the phone's system-wide Location toggle is on, since
     * `LocationManager` returns nothing at all while it's off, regardless of any permission held
     * (the same platform-level gate discovered tonight while building the WiFi network picker,
     * except there it was a surprising side effect of scanning APIs; here it's simply what the
     * Location toggle fundamentally controls). Security review P-L2: like the WiFi picker, a fix
     * that had to switch Location on switches it back off afterwards, unless the policy needs it on
     * ([staysOn], [locationStaysOn]). P-L3: a cached or last-known fix older than [maxCachedAgeMs]
     * is never reported ([cachedFixMaxAgeMs]; `null` = any age). [explicit]: the parent's `locate` - a
     * [LocationAction.FRESH] fix then takes [preciseFix]'s longer, fused-first path. [places]: design 125's attempt
     * with the `network` provider off (the Wi-Fi places, [WifiPlaces.attempt]); its answers come back in it.
     * [capTryAtMs]: the heartbeat's cap try (design 124 D5, code QA H1), requested at that instant - the vouch stays
     * the cached fix unless the attempt brings a genuinely fresh fix or renews it ([capTryTakes]).
     */
    suspend fun currentLocation(
        context: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
        action: LocationAction,
        staysOn: Boolean,
        maxCachedAgeMs: Long?,
        explicit: Boolean = false,
        places: WifiPlaces.Ask? = null,
        capTryAtMs: Long? = null,
    ): Location? {
        // Off: no permission grants, no Location toggle, no LocationManager - nothing at all.
        if (action == LocationAction.NONE) return null
        // The fix's age from elapsed realtime when it has one (a wall clock set forward can't age it out), else the
        // wall clock against the fix's own time.
        fun reportable(fix: Location) = cachedFixReportable(
            fix.elapsedRealtimeNanos.takeIf { it > 0 }?.let { android.os.SystemClock.elapsedRealtime() - it / 1_000_000L }
                ?: (System.currentTimeMillis() - fix.time),
            maxCachedAgeMs,
        )
        // Not due: our own cached fix only, no LocationManager call (no indicator, no slow sync).
        if (action == LocationAction.CACHED) return loadCachedFix()?.takeIf(::reportable)

        QuickControls.selfGrantPermission(
            context,
            dpm,
            admin,
            android.Manifest.permission.ACCESS_FINE_LOCATION,
        )
        QuickControls.selfGrantPermission(
            context,
            dpm,
            admin,
            android.Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        QuickControls.selfGrantPermission(
            context,
            dpm,
            admin,
            android.Manifest.permission.ACCESS_BACKGROUND_LOCATION,
        )
        // Design 125 D17: the Wi-Fi scan's results, read with the fine location above (no neverForLocation any more).
        QuickControls.selfGrantPermission(context, dpm, admin, android.Manifest.permission.NEARBY_WIFI_DEVICES)

        // Diagnostic - unlike every other permission self-granted in this app,
        // ACCESS_BACKGROUND_LOCATION hasn't been confirmed to actually work via Device-Owner
        // self-grant. If it silently fails, this makes that visible in logs immediately instead of
        // another guessing cycle like tonight's WiFi/Bluetooth scan diagnosis.
        val backgroundGranted = ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.ACCESS_BACKGROUND_LOCATION,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        Log.i(LOG_TAG, "currentLocation: ACCESS_BACKGROUND_LOCATION granted=$backgroundGranted")

        val switchedOn = !QuickControls.isLocationEnabled(context)
        if (switchedOn) {
            markSwitchedOn(context, true)
            QuickControls.setLocationEnabled(dpm, admin, true)
        }
        try {
            return freshOrLastKnown(context, action, explicit, ::reportable, places, capTryAtMs)
        } finally {
            if (locationBackOff(switchedOn, staysOn)) {
                Log.i(LOG_TAG, "Location back off after the fix")
                QuickControls.setLocationEnabled(dpm, admin, false)
            }
            if (switchedOn) markSwitchedOn(context, false)
        }
    }

    private fun markSwitchedOn(context: Context, on: Boolean) {
        val edit = PreferenceManager.getDefaultSharedPreferences(context).edit()
        (if (on) edit.putBoolean(LOCATION_SWITCHED_ON_KEY, true) else edit.remove(LOCATION_SWITCHED_ON_KEY)).commit()
    }

    /**
     * P-L2's fix round (L2): a fix whose process died before its restore left Location on - switched back off now
     * ([locationBackOff], the same exceptions: [staysOn]). Called by the sync before its location step, so no fix of
     * this process runs (the sync mutex; only the sync takes a fix through [currentLocation]).
     */
    fun restoreAfterDeadFix(context: Context, dpm: DevicePolicyManager, admin: ComponentName, staysOn: Boolean) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (!prefs.getBoolean(LOCATION_SWITCHED_ON_KEY, false)) return
        if (locationBackOff(switchedOn = true, staysOn = staysOn) && QuickControls.isLocationEnabled(context)) {
            Log.i(LOG_TAG, "Location back off after a fix that didn't finish")
            QuickControls.setLocationEnabled(dpm, admin, false)
        }
        prefs.edit().remove(LOCATION_SWITCHED_ON_KEY).commit()
    }

    /** [currentLocation]'s fix with Location on: a fresh one, else the newest last-known, else the cached one - the
     * last two only when [reportable]. A fresh or last-known fix becomes the cached one. At a cap try ([capTryAtMs],
     * code QA H1) only a fix [capTryTakes] does; else the cached fix - the vouch; the caller asks with no age limit, as
     * for a still re-send - the cache untouched and no last-known fallback (the caller re-sends it with `still` or drops it). */
    private suspend fun freshOrLastKnown(
        context: Context,
        action: LocationAction,
        explicit: Boolean,
        reportable: (Location) -> Boolean,
        places: WifiPlaces.Ask?,
        capTryAtMs: Long?,
    ): Location? {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

        // getLastKnownLocation is purely passive - it only ever returns a location if something
        // else on the device already requested a fresh fix recently. Confirmed live: with
        // permission granted and Location on, every provider still returned null forever because
        // nothing had actively triggered GPS/network on this device. requestFreshFix() below
        // actively asks for one; both this and the passive fallback below are only reached on a
        // due/forced cycle (a `ring`/`locate` command, the throttle window elapsing, or no cache
        // yet at all) - confirmed live that doing either on every single sync visibly slowed it
        // down and showed the location-in-use indicator every time, which isn't needed for a trail
        // that's meant to update periodically, not continuously. Written synchronously (commit(),
        // not the generated setter's apply()) for the same reason as TrackedAppUpdateState.save -
        // a due cycle often runs right before checkForTrackedAppUpdates triggers a self-update,
        // which SIGKILLs this process, and an async write can lose the race against that kill.
        saveLastActiveFetchAt(context, System.currentTimeMillis())
        // Design 64 step 2, decision 14: a release build ignores a mock fix (`Location.isMock`)
        // and counts it - the fresh one and every last-known candidate; the debug build takes it.
        // Design 64 §4.4, design 124 D9: the heartbeat, a crossing's first fix and the low-battery
        // fix take the balanced path ([balancedFirst]); the rest the precise one. Design 125 D14: with the network
        // provider off (Google's location accuracy off) the Wi-Fi places' attempt instead - a scan beside GPS.
        // Design 134 D14: Google's location accuracy on - the fingerprint goes (nothing here scans, H1).
        if (places != null && !WifiPlaces.networkOff(lm)) com.kidslauncher.mdm.places.StillPrints.drop(context, com.kidslauncher.mdm.places.DropReason.GLA)
        val requested = when {
            places != null && WifiPlaces.networkOff(lm) -> {
                val path = when {
                    action == LocationAction.FRESH_BALANCED -> AttemptPath.HEARTBEAT
                    explicit -> AttemptPath.LOCATE
                    else -> AttemptPath.CONFIRM
                }
                // Design 159 D3: in the places slot; a wait that timed out takes the last-known path below.
                WifiPlaces.syncAttempt(context, lm, path, places) { ZoneWatch.accept(context, it) }
            }
            action == LocationAction.FRESH_BALANCED -> balancedFirst(context, lm)
            else -> requestFreshFix(context, lm, preciseFix(explicit && action == LocationAction.FRESH))?.takeIf { ZoneWatch.accept(context, it) }
        }
        // Design 134 D4: an inconclusive try after a move is withheld - no last-known, no cached fix, nothing reported.
        if (places?.withheld == true) {
            TrustedClock.readGnss(context)
            return null
        }
        if (capTryAtMs != null) {
            val takes = com.kidslauncher.mdm.zones.capTryTakes(requested?.time, capTryAtMs, places?.notFresh == true, places?.renewed == true)
            if (takes && requested != null) saveCachedFix(context, requested)
            TrustedClock.readGnss(context)
            return if (takes) requested else loadCachedFix()?.takeIf(reportable)
        }
        val fresh = requested ?: try {
            // Design 145 D9: with the network provider off `gps` alone, and never a fix of our own stream - its attempt
            // decided on it (a weak one it held back carries a newer time than the link fix it reported).
            val networkOff = WifiPlaces.networkOff(lm)
            com.kidslauncher.mdm.zones.lastKnownProviders(networkOff)
                .mapNotNull { provider ->
                    try {
                        // Design 160 D2: a weak satellite fix floored before the filters.
                        lm.getLastKnownLocation(provider)?.let(WifiPlaces::floored)
                    } catch (e: Exception) {
                        null
                    }
                }
                .filter { !(networkOff && WifiPlaces.ownLastKnown(it.elapsedRealtimeNanos / 1_000_000)) }
                .filter { ZoneWatch.accept(context, it) && reportable(it) }
                // Design 146 (code QA M2): never the passive fix 145's keep just refused - another app's last `gps` fix;
                // after the other filters, so only a candidate that would be taken is judged and counted (verification L3).
                .filter { !WifiPlaces.lastKnownRefused(context, it, networkOff) }
                .maxByOrNull { it.time }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to read cached location", e)
            null
        }

        if (fresh != null) {
            saveCachedFix(context, fresh)
        }
        // A location request may have given the satellite time: an anchor for the decisions' clock.
        TrustedClock.readGnss(context)
        return fresh ?: loadCachedFix()?.takeIf(reportable)
    }

    /** Security review P-L3: location went "Off" - the cached (reported) fix and the kept one go, so nothing from
     * before the switch is ever sent; design 124 D2: and nothing vouches for a fix across an Off; design 125 D19: and
     * the learned Wi-Fi places go. */
    fun clearCachedFix(context: Context) {
        com.kidslauncher.mdm.zones.MotionGate.markMoved()
        WifiPlaces.clear(context, "off")
        // Design 159 D6 (L-1): the queue's fixes go, so the mirror of what the server judged goes too.
        ZoneWatch.clearMirror(context)
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val key = LauncherPreferences.mdm().keys().cachedLocationJson()
        if (prefs.contains(key) || prefs.contains(KEPT_FIX_KEY)) prefs.edit().remove(key).remove(KEPT_FIX_KEY).commit()
    }

    private fun cachedFix(): CachedFix? {
        val raw = LauncherPreferences.mdm().cachedLocationJson() ?: return null
        return try {
            ServerJson.decodeFromString<CachedFix>(raw)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to decode cached location fix", e)
            null
        }
    }

    /** The cached fix as a [Location] with its own provider (the old marker provider for a fix
     * cached before design 64 step 2) and mock flag. */
    private fun loadCachedFix(): Location? {
        val cached = cachedFix() ?: return null
        return Location(cached.provider ?: CACHED_LOCATION_PROVIDER).apply {
            latitude = cached.latitude
            longitude = cached.longitude
            cached.accuracy?.let { accuracy = it }
            time = cached.timeMs
            isMock = cached.mock
            // Its elapsed time only in its own boot: across a reboot the age is unknown.
            if (cached.elapsedMs != null && cached.bootCount >= 0 && cached.bootCount == BootClock.bootCount()) {
                elapsedRealtimeNanos = cached.elapsedMs * 1_000_000L
            }
        }.withFixCheck(cached.check).withFixSupported(cached.supported)
    }

    /** The cached fix as the zone queue keeps it (`null` without one) - the moving series compares
     * a check's fix with it. */
    fun cachedQueued(): com.kidslauncher.mdm.zones.QueuedFix? = cachedFix()?.let {
        com.kidslauncher.mdm.zones.QueuedFix(it.latitude, it.longitude, it.accuracy, it.timeMs, it.provider, it.mock, it.elapsedMs, it.bootCount, it.check, supported = it.supported)
    }

    /**
     * Design 64 §4.5: one check of the moving series - a balanced fused fix only (no GPS, no
     * permission grant, no Location switch: the fences' registration granted what it needs, and
     * with Location off there is nothing to check), through the mock rule, stamped as our own fix;
     * the caller keeps it ([keepFix]) or sends it. `null` when there is none.
     */
    suspend fun seriesFix(context: Context): Location? {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val fix = requestBalancedFix(context, lm)?.takeIf { ZoneWatch.accept(context, it) } ?: return null
        stampSeriesFetch(context)
        return fix
    }

    /** Design 125b C9.3: the last fresh fix as a platform fix for an attempt's `Ask.lastFresh` - its check kept, its age by
     * elapsed realtime when of this boot (the sync's and the series' one builder). */
    fun asLastFresh(q: com.kidslauncher.mdm.zones.QueuedFix): Location = Location(q.provider ?: "cached").apply {
        latitude = q.latitude
        longitude = q.longitude
        q.accuracy?.let { accuracy = it }
        time = q.timeMs
        val now = android.os.SystemClock.elapsedRealtime()
        val age = com.kidslauncher.mdm.zones.fixAgeMs(q, now, BootClock.bootCount())
        if (age != null) elapsedRealtimeNanos = (now - age) * 1_000_000
    }.withFixCheck(q.check)

    /** A series check's fix stamped as our own active fetch - the fused one ([seriesFix]) or the places attempt's
     * (design 159 D2), one stamp site for both. */
    fun stampSeriesFetch(context: Context) {
        saveLastActiveFetchAt(context, System.currentTimeMillis())
    }

    /**
     * Design 124 D9, for every `FRESH_BALANCED` fix (the heartbeat, a crossing's first fix, the low-battery fix): the
     * fused fix at balanced power first only while the network provider is on and fused is there (off - Location
     * Accuracy off on a GMS phone - fused could only wait for GPS; logged `path=gps`); worse than 200 m
     * ([com.kidslauncher.mdm.zones.balancedEnough]) or none -> GPS once ([preciseFix]), the better of the two kept
     * ([com.kidslauncher.mdm.zones.gpsBetter]). Every fix through the mock rule. Logged under `ZoneWatch` with the path
     * and the result, so a phone's nights can be read with `adb logcat -s ZoneWatch`.
     */
    private suspend fun balancedFirst(context: Context, lm: LocationManager): Location? {
        fun accuracy(fix: Location?) = fix?.takeIf { it.hasAccuracy() }?.accuracy
        // The network provider on and the fused provider there to ask.
        val balancedOn = try {
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) &&
                lm.hasProvider(LocationManager.FUSED_PROVIDER) && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)
        } catch (e: Exception) {
            false
        }
        val balanced = if (balancedOn) requestBalancedFix(context, lm)?.takeIf { ZoneWatch.accept(context, it) } else null
        val askGps = !com.kidslauncher.mdm.zones.balancedEnough(accuracy(balanced))
        val gps = if (askGps) requestFreshFix(context, lm, preciseFix(false))?.takeIf { ZoneWatch.accept(context, it) } else null
        val kept = if (balanced == null || com.kidslauncher.mdm.zones.gpsBetter(accuracy(balanced), accuracy(gps))) gps else balanced
        val path = when {
            !balancedOn -> "gps"
            askGps -> "balanced+gps"
            else -> "balanced"
        }
        Log.i("ZoneWatch", "Fresh fix path=$path result=${if (kept != null) "fresh" else "none"}")
        return kept
    }

    /** A one-shot fused fix at balanced power, bounded like [requestFreshFix]; `null` without the
     * fused provider, when it is off, or on its timeout. */
    private suspend fun requestBalancedFix(context: Context, lm: LocationManager): Location? {
        val provider = LocationManager.FUSED_PROVIDER
        try {
            if (!lm.hasProvider(provider) || !lm.isProviderEnabled(provider)) return null
        } catch (e: Exception) {
            return null
        }
        val request = android.location.LocationRequest.Builder(0L)
            .setQuality(android.location.LocationRequest.QUALITY_BALANCED_POWER_ACCURACY)
            .setDurationMillis(FRESH_LOCATION_TIMEOUT_MS)
            .build()
        return withTimeoutOrNull(FRESH_LOCATION_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val cancellationSignal = CancellationSignal()
                cont.invokeOnCancellation { cancellationSignal.cancel() }
                try {
                    lm.getCurrentLocation(provider, request, cancellationSignal, context.mainExecutor) { location ->
                        if (cont.isActive) cont.resume(location)
                    }
                } catch (e: Exception) {
                    Log.w(LOG_TAG, "Failed to request a balanced fix: ${e.javaClass.simpleName}")
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    /** When the cached (reported) fix was taken (its own time), `null` without one - for the kept
     * slot's "newer than" checks. */
    private fun cachedFixTimeMs(): Long? = cachedFix()?.timeMs

    /**
     * Design 64 step 2 (qa-design-64-step2-code Q-1): a kept fix - a passive fix
     * [com.kidslauncher.mdm.zones.passiveFixWorth] took, or a series check's that is no crossing
     * candidate - goes into **its own slot** (`zone_kept_fix`), never the cached fix: every sync
     * that takes no fresh fix re-sends the cached fix, so a kept fix there would ride on any
     * backstop, nudge or command sync. Only [promoteKept] moves it into the cached fix - at a due
     * heartbeat (`KEPT`) or a crossing's sync. Written only when newer than both.
     */
    @Synchronized
    fun keepFix(context: Context, location: Location) {
        val newest = listOfNotNull(cachedFixTimeMs(), keptFix()?.timeMs).maxOrNull()
        if (newest != null && location.time <= newest) return
        val kept = CachedFix(
            latitude = location.latitude,
            longitude = location.longitude,
            accuracy = if (location.hasAccuracy()) location.accuracy else null,
            timeMs = location.time,
            provider = providerOf(location),
            mock = location.isMock,
            elapsedMs = location.elapsedRealtimeNanos.takeIf { it > 0 }?.let { it / 1_000_000L },
            bootCount = BootClock.bootCount(),
            check = location.fixCheck(),
            supported = location.fixSupported(),
            satellites = location.extras?.getInt("satellites", -1)?.takeIf { it >= 0 },
            maxCn0 = location.extras?.getInt("maxCn0", -1)?.takeIf { it >= 0 },
            claimedM = location.fixClaimedM(),
            sky = location.fixSky(),
        )
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putString(KEPT_FIX_KEY, ServerJson.encodeToString(kept)).commit()
    }

    /** Design 146 build: the kept fix of [timeMs] goes - a heartbeat found that 145's keep refuses it now
     * (`WifiPlaces.keptRefused`); a newer one kept meanwhile stays. */
    @Synchronized
    fun dropKept(context: Context, timeMs: Long) {
        if (keptFix()?.timeMs == timeMs) PreferenceManager.getDefaultSharedPreferences(context).edit().remove(KEPT_FIX_KEY).commit()
    }

    private fun keptRaw(): String? = try {
        LauncherPreferences.getSharedPreferences().getString(KEPT_FIX_KEY, null)
    } catch (e: Exception) {
        null
    }

    private fun keptFix(): CachedFix? = keptRaw()?.let {
        try {
            ServerJson.decodeFromString<CachedFix>(it)
        } catch (e: Exception) {
            null
        }
    }

    /** The kept slot's fix when it is newer than the cached (reported) one - not yet reported;
     * `null` otherwise. */
    fun keptUnreported(): com.kidslauncher.mdm.zones.QueuedFix? {
        val kept = keptFix() ?: return null
        val cached = cachedFixTimeMs()
        if (cached != null && kept.timeMs <= cached) return null
        return com.kidslauncher.mdm.zones.QueuedFix(kept.latitude, kept.longitude, kept.accuracy, kept.timeMs, kept.provider, kept.mock, kept.elapsedMs, kept.bootCount, kept.check, kept.satellites, kept.supported, kept.maxCn0, kept.claimedM, kept.sky)
    }

    /** The reported (cached) fix and the kept fix newer than it ([keptUnreported]), read together under the writers'
     * monitor - what a fence broadcast judges its side by (`fenceVerdict`). */
    @Synchronized
    fun reportedAndKept(): Pair<com.kidslauncher.mdm.zones.QueuedFix?, com.kidslauncher.mdm.zones.QueuedFix?> =
        cachedQueued() to keptUnreported()

    /** The newest fix the phone knows, reported or kept - what the series times its next check by. */
    fun newestKnown(): com.kidslauncher.mdm.zones.QueuedFix? = keptUnreported() ?: cachedQueued()

    /** A due heartbeat's `KEPT` or a crossing's sync: the kept fix, if newer, becomes the cached
     * (reported) fix; the slot empties. True when one was promoted. */
    @Synchronized
    fun promoteKept(context: Context): Boolean {
        val raw = keptRaw()
        val promoted = keptUnreported() != null && raw != null
        val edit = PreferenceManager.getDefaultSharedPreferences(context).edit()
        if (promoted) edit.putString(LauncherPreferences.mdm().keys().cachedLocationJson(), raw)
        edit.remove(KEPT_FIX_KEY).commit()
        return promoted
    }

    /** The zone watch went (no zones, unmanaged, a new enrollment): nothing kept waits. */
    fun clearKept(context: Context) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (prefs.contains(KEPT_FIX_KEY)) prefs.edit().remove(KEPT_FIX_KEY).commit()
    }

    /** The provider a report names for [location] - its own, never the old cache marker. */
    fun providerOf(location: Location): String? = location.provider?.takeIf { it != CACHED_LOCATION_PROVIDER }

    // Both writes below commit() synchronously rather than going through the generated
    // apply()-based setters - see the call site's comment on why an async write here can lose the
    // race against a same-cycle self-update's SIGKILL.
    @Synchronized
    private fun saveCachedFix(context: Context, location: Location) {
        val cached = CachedFix(
            latitude = location.latitude,
            longitude = location.longitude,
            accuracy = if (location.hasAccuracy()) location.accuracy else null,
            timeMs = location.time,
            provider = providerOf(location),
            mock = location.isMock,
            elapsedMs = location.elapsedRealtimeNanos.takeIf { it > 0 }?.let { it / 1_000_000L },
            // Design 138 (verification QA L1): the fix's own boot - a vouch re-sent after a reboot has no elapsed time
            // here and keeps the boot it was cached in (unknown: -1), never this one.
            bootCount = if (location.elapsedRealtimeNanos > 0) {
                BootClock.bootCount()
            } else {
                cachedFix()?.takeIf { it.timeMs == location.time }?.bootCount ?: -1
            },
            check = location.fixCheck(),
            supported = location.fixSupported(),
        )
        val key = LauncherPreferences.mdm().keys().cachedLocationJson()
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putString(key, ServerJson.encodeToString(cached))
            .commit()
    }

    private fun saveLastActiveFetchAt(context: Context, timeMs: Long) {
        val key = LauncherPreferences.mdm().keys().lastActiveLocationFetchAtMs()
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putLong(key, timeMs)
            .commit()
    }

    /**
     * Actively requests a fresh fix, bridged into a suspend call since [MdmSyncWorker] already runs in
     * a coroutine - plain [LocationManager], no Google Play Services. [plan] ([preciseFix]) picks the
     * first enabled provider in its order and bounds the wait, so a fix that can't be acquired (e.g.
     * deep indoors) never stalls a sync for longer. The sync's own fixes use the one-shot
     * [LocationManager.getCurrentLocation] (GPS first, 15 s, design 64's precise path); the parent's
     * `locate` a one-update `requestLocationUpdates` with the fused provider first at high accuracy
     * (upstream 619f2bfab6 + 395a926122), since `getCurrentLocation` is capped at 30 s.
     */
    private suspend fun requestFreshFix(context: Context, lm: LocationManager, plan: PreciseFix): Location? {
        val provider = plan.providers.firstOrNull { provider ->
            try {
                lm.isProviderEnabled(provider)
            } catch (e: Exception) {
                false
            }
        } ?: return null
        // Design 160 D2: a weak satellite fix floored (Google's location accuracy on; the precise path and balancedFirst).
        return withTimeoutOrNull(plan.boundMs) {
            suspendCancellableCoroutine { cont ->
                if (plan.oneUpdate) {
                    val listener = object : LocationListener {
                        override fun onLocationChanged(location: Location) {
                            lm.removeUpdates(this)
                            if (cont.isActive) cont.resume(location)
                        }
                    }
                    cont.invokeOnCancellation { lm.removeUpdates(listener) }
                    val request = LocationRequest.Builder(1_000L)
                        .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
                        .setDurationMillis(plan.boundMs)
                        .setMaxUpdates(1)
                        .build()
                    try {
                        lm.requestLocationUpdates(provider, request, context.mainExecutor, listener)
                    } catch (e: Exception) {
                        Log.w(LOG_TAG, "Failed to request a fresh fix from $provider", e)
                        lm.removeUpdates(listener)
                        if (cont.isActive) cont.resume(null)
                    }
                } else {
                    val cancellationSignal = CancellationSignal()
                    cont.invokeOnCancellation { cancellationSignal.cancel() }
                    try {
                        lm.getCurrentLocation(provider, cancellationSignal, context.mainExecutor) { location ->
                            if (cont.isActive) cont.resume(location)
                        }
                    } catch (e: Exception) {
                        Log.w(LOG_TAG, "Failed to request fresh location fix", e)
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        }?.let(WifiPlaces::floored)
    }

    @Volatile
    private var ringPlayer: MediaPlayer? = null

    /** The volumes the first ring of a run saved ([ringVolumesToRestore]); cleared on restore. */
    private val restoredStreams = mutableMapOf<Int, Int>()
    private val ringHandler = Handler(Looper.getMainLooper())
    private var ringTimeoutRunnable: Runnable? = null

    /**
     * Raises the alarm stream to its maximum and loops the device's own configured alarm sound for
     * [RING_DURATION_MS] (or until [stopRingAndRestore] is called first - via the notification's
     * "Stop Ringing" action, or a `stop_ring` command from the server). The alarm stream plays
     * through silent and Do Not Disturb by design, the same reason a real alarm clock still rings
     * then. Never the ringer mode or the ringer-affected streams (RING/NOTIFICATION): as the device
     * owner a ringer-mode change works and ends any DND or bedtime mode, restoring Silent turns on
     * a manual DND, and those streams set the ringer mode themselves - restoring 0 left the phone
     * on Vibrate (design 18, QA #2; [RING_RAISED_STREAMS]). A second `ring` while one plays keeps
     * the first one's saved volumes. Uses whatever alarm sound the phone already has configured
     * rather than bundling a new audio asset.
     */
    fun ring(context: Context) {
        try {
            // A second ring starts its own full duration.
            ringTimeoutRunnable?.let { ringHandler.removeCallbacks(it) }
            ringTimeoutRunnable = null
            stopRingPlayback()
            // A silent time rule's Do Not Disturb silences alarms (server 0121): lifted for the ring, back after it.
            com.kidslauncher.mdm.timerules.ZenRuleRuntime.holdForRing(context, true)
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

            val current = RING_RAISED_STREAMS.associateWith { audioManager.getStreamVolume(it) }
            val toRestore = ringVolumesToRestore(restoredStreams.toMap(), current)
            restoredStreams.clear()
            restoredStreams.putAll(toRestore)
            RING_RAISED_STREAMS.forEach { stream ->
                try {
                    audioManager.setStreamVolume(stream, audioManager.getStreamMaxVolume(stream), 0)
                } catch (e: Exception) {
                    Log.w(LOG_TAG, "Failed to raise stream $stream", e)
                }
            }

            val alarmUri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getValidRingtoneUri(context)

            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                setDataSource(context, alarmUri)
                isLooping = true
                prepare()
                start()
            }
            ringPlayer = player

            showStopRingNotification(context)

            val timeout = Runnable { stopRingAndRestore(context) }
            ringTimeoutRunnable = timeout
            ringHandler.postDelayed(timeout, RING_DURATION_MS)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to ring device", e)
            // Code QA M1: a ring that never started puts everything back - the volumes and the silent rule's hold.
            stopRingAndRestore(context)
        }
    }

    /**
     * Stops playback, restores the volumes [ring] raised, and cancels the
     * notification - called either by [RING_DURATION_MS] naturally elapsing, the notification's
     * "Stop Ringing" action ([StopRingReceiver]), or a `stop_ring` command from the server
     * ([MdmSyncWorker]'s dispatch). Safe to call more than once (e.g. both the timeout and a manual
     * stop racing) - each step is independently guarded.
     */
    fun stopRingAndRestore(context: Context) {
        ringTimeoutRunnable?.let { ringHandler.removeCallbacks(it) }
        ringTimeoutRunnable = null
        stopRingPlayback()

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        restoredStreams.forEach { (stream, volume) ->
            try {
                audioManager.setStreamVolume(stream, volume, 0)
            } catch (e: Exception) {
                // Best-effort restore - harmless if it fails.
            }
        }
        restoredStreams.clear()
        com.kidslauncher.mdm.timerules.ZenRuleRuntime.holdForRing(context, false)

        cancelStopRingNotification(context)
    }

    private fun stopRingPlayback() {
        try {
            ringPlayer?.stop()
            ringPlayer?.release()
        } catch (e: Exception) {
            // Already stopped/released - harmless.
        } finally {
            ringPlayer = null
        }
    }

    /**
     * A HIGH-importance notification (its own channel, see [NOTIFICATION_CHANNEL_RING]) with a
     * "Stop Ringing" action - the whole reason this exists is to give the kid an obvious,
     * immediate way to silence the alarm once they unlock the device, rather than it just blaring
     * with no visible control. `setOngoing(true)` so it can't be swiped away by accident while the
     * ring is still active - it's cancelled properly by [cancelStopRingNotification] once the ring
     * actually stops, whether via timeout, the notification's own button, or a server command.
     */
    private fun showStopRingNotification(context: Context) {
        val stopIntent = Intent(context, StopRingReceiver::class.java)
        val stopPendingIntent = PendingIntent.getBroadcast(
            context,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_RING)
            .setSmallIcon(R.drawable.ic_stat_vibb)
            .setContentTitle(context.getString(R.string.notification_ring_title))
            .setContentText(context.getString(R.string.notification_ring_text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .addAction(
                R.drawable.baseline_close_24,
                context.getString(R.string.notification_ring_stop_action),
                stopPendingIntent,
            )
            .build()

        try {
            NotificationManagerCompat.from(context).notify(RING_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(LOG_TAG, "Failed to show stop-ring notification (missing POST_NOTIFICATIONS?)", e)
        }
    }

    private fun cancelStopRingNotification(context: Context) {
        try {
            NotificationManagerCompat.from(context).cancel(RING_NOTIFICATION_ID)
        } catch (e: Exception) {
            // Harmless - notification may already be gone.
        }
    }

    fun lock(dpm: DevicePolicyManager, admin: ComponentName): Boolean {
        return try {
            dpm.lockNow()
            true
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to lock device", e)
            false
        }
    }

    /** [remoteWipeReady] for this phone; `null` when we aren't device owner or it can't be read. */
    fun remoteWipeReady(context: Context): Boolean? = try {
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        if (dpm == null || !dpm.isDeviceOwnerApp(context.packageName)) {
            null
        } else {
            val admin = ComponentName(context, MdmDeviceAdminReceiver::class.java)
            remoteWipeReady(Build.VERSION.SDK_INT, dpm.hasGrantedPolicy(admin, DeviceAdminInfo.USES_POLICY_WIPE_DATA))
        }
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Couldn't read the wipe policy", e)
        null
    }

    /**
     * Factory-resets the phone (security review M8: `wipeDevice` on API 34+, [wipeCall]). Irreversible;
     * a reset that starts never returns - the phone reboots into it. A call that returns or throws
     * didn't wipe (but a dying system server, [WipeOutcome.GOING_DOWN]), and the result says so, so
     * the parent never believes a lost phone is erased when it isn't ([wipeOutcome], QA Low 3).
     */
    fun wipe(dpm: DevicePolicyManager): Pair<WipeOutcome, String> = try {
        when (wipeCall(Build.VERSION.SDK_INT)) {
            WipeCall.WIPE_DEVICE -> dpm.wipeDevice(WIPE_FLAGS)
            WipeCall.WIPE_DATA -> dpm.wipeData(WIPE_FLAGS)
        }
        WipeOutcome.RETURNED to wipeResultMessage(WipeOutcome.RETURNED)
    } catch (e: Exception) {
        Log.e(LOG_TAG, "Failed to wipe device", e)
        val outcome = wipeOutcome(e.javaClass.simpleName, e.cause?.javaClass?.simpleName)
        outcome to wipeResultMessage(outcome, "${e.javaClass.simpleName}: ${e.message}")
    }
}
