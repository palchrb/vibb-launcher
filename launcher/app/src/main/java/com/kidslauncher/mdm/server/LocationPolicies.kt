package com.kidslauncher.mdm.server

import com.kidslauncher.mdm.server.dto.LocationPolicy
import com.kidslauncher.mdm.server.dto.PolicyResponse

/*
 * When a location goes into the status report - pure, tested in LocationPolicyTest. The parent
 * picks per device (handy step 6): off, on request (only for a `locate` command), or every
 * N minutes. An active fix shows Android's location indicator and costs battery (CLAUDE.md
 * gotchas), so everything else uses our own cached fix or nothing.
 */

enum class LocationAction {
    /** No location in the report, and no LocationManager call. */
    NONE,

    /** Our own cached last fix (no LocationManager call). */
    CACHED,

    /** A fresh fix now - the precise path, GPS first (a `locate` command, a crossing's
     * confirming fix); `locate`'s own is fused first at high accuracy, longer ([preciseFix]). */
    FRESH,

    /** Design 64 §4.4: a fresh fix now through the fused provider at balanced power (Wi-Fi/cell
     * before GPS) - the heartbeat and a crossing's first fix; GPS only when fused gives nothing. */
    FRESH_BALANCED,
    ;

    /** A LocationManager fix is taken (either path). */
    val fresh: Boolean get() = this == FRESH || this == FRESH_BALANCED
}

const val MIN_LOCATION_INTERVAL_MINUTES = 10

/**
 * Security review P-M1 (2026-11-17 apps review): the location policy the phone goes by under the enforced [policy] - a
 * fresh or cached policy's, or under a [PolicyToApply.Fallback] the parent's choice the [LastEnforcedPlan] carries. A
 * policy without one (a plan written before P-M1's fix, [NOTHING_ALLOWED_FALLBACK]) is "Only when asked": no parent
 * choice known is never a fix every N minutes, and the parent's `locate` still answers. `null` only on a phone that has
 * never had a policy.
 */
fun enforcedLocationPolicy(policy: PolicyResponse?): LocationPolicy? = policy?.let { it.locationPolicy ?: LocationPolicy() }

/**
 * [forced]: a `locate` command asked for the phone's location now (security review P-L2: a `ring` is no request for
 * the location). [sinceLastFreshMs]: wall
 * time since the last active fetch (negative - the clock went back - counts as due).
 * An unknown mode is treated as "on_request".
 */
fun locationAction(policy: LocationPolicy?, forced: Boolean, sinceLastFreshMs: Long): LocationAction {
    val p = policy ?: LocationPolicy()
    return when (p.mode) {
        "off" -> LocationAction.NONE
        "interval" -> {
            val intervalMs = p.intervalMinutes.coerceAtLeast(MIN_LOCATION_INTERVAL_MINUTES) * 60_000L
            if (forced || sinceLastFreshMs < 0 || sinceLastFreshMs >= intervalMs) LocationAction.FRESH else LocationAction.CACHED
        }
        else -> if (forced) LocationAction.FRESH else LocationAction.NONE
    }
}

/** The `locate` command's answer, shown on the server's command list. */
fun locateResultMessage(action: LocationAction, accuracyMeters: Float?, ageSeconds: Long?): Pair<Boolean, String> = when {
    action == LocationAction.NONE -> false to "location is off for this device"
    ageSeconds == null -> false to "no location fix"
    else -> true to buildString {
        append("fix")
        accuracyMeters?.let { append(" ±${it.toInt()} m") }
        append(", ${ageSeconds.coerceAtLeast(0)} s old")
    }
}

/**
 * The phone's system Location switch: `false` (off) when the parent chose location "off" - the
 * device owner switches it off, and with the CONFIG_LOCATION hardening switch it then stays off
 * (QA step 6 #7); `true` when that hardening switch wants it on for Find my device; `null` =
 * leave it as it is. Emergency calls send their location through the platform's own path.
 */
fun systemLocationTarget(policy: LocationPolicy?, hardeningForcesOn: Boolean): Boolean? = when {
    policy?.mode == "off" -> false
    hardeningForcesOn -> true
    else -> null
}

/**
 * Security review P-L2: the system Location switch stays on after a fix only when the policy needs it on - the
 * CONFIG_LOCATION hardening switch keeps it on for Find my device ([systemLocationTarget]), the zone watch's fences
 * need it, or a Følg session runs ([followLive], design 167 D9). Otherwise a fix that had to switch it on switches it
 * back off, so under "Only when asked" no app with a location permission can use it after a `locate`.
 */
fun locationStaysOn(policy: LocationPolicy?, hardeningForcesOn: Boolean, zonesOn: Boolean, followLive: Boolean): Boolean =
    systemLocationTarget(policy, hardeningForcesOn) == true || zonesOn || followLive

/** The Location switch goes back off after the fix: this fix switched it on ([switchedOn]) and nothing needs it on. */
fun locationBackOff(switchedOn: Boolean, staysOn: Boolean): Boolean = switchedOn && !staysOn

/**
 * Security review P-L3: the oldest cached fix the phone reports - the policy's interval (at least
 * [MIN_LOCATION_INTERVAL_MINUTES]; "Only when asked" has one too, 30 min by default). Older, the report carries none
 * rather than a fix hours or days old: neither a `CACHED` sync nor a fresh fix that failed falls back to it. [still]
 * (the zone watch's heartbeat re-send while the motion sensor says the phone hasn't moved, design 64 Q-3, at most
 * [com.kidslauncher.mdm.zones.STILL_SKIP_MAX_MS] after the last fresh fix) has no limit: the server counts that fix
 * as current.
 */
fun cachedFixMaxAgeMs(policy: LocationPolicy?, still: Boolean): Long? =
    if (still) null else (policy ?: LocationPolicy()).intervalMinutes.coerceAtLeast(MIN_LOCATION_INTERVAL_MINUTES) * 60_000L

/** A cached (or last-known) fix [ageMs] old may be reported under [maxAgeMs] (`null` = any age). */
fun cachedFixReportable(ageMs: Long, maxAgeMs: Long?): Boolean = maxAgeMs == null || ageMs <= maxAgeMs

/**
 * How [LocateCommands] asks for a [LocationAction.FRESH] fix (ported from upstream siesta5787/kids-launcher-mdm
 * 619f2bfab6 + 395a926122: Find My Device came back empty indoors). [providers] in order, the first enabled one
 * asked; [boundMs] the longest wait; [oneUpdate] a one-update `requestLocationUpdates` instead of `getCurrentLocation`,
 * which the platform caps at 30 s whatever is asked (`duration=+30s0ms` in `dumpsys location`).
 */
data class PreciseFix(val providers: List<String>, val boundMs: Long, val oneUpdate: Boolean)

/** The precise path's wait for the sync's own fixes (a crossing's confirm, a due interval without zones): today's. */
const val PRECISE_FIX_BOUND_MS = 15_000L

/** The parent's `locate` waits this long: a GPS-only phone indoors from a cold start needs over 30 s. */
const val EXPLICIT_FIX_BOUND_MS = 60_000L

/**
 * [explicit]: the parent's `locate` command - the fused provider at high accuracy first (GPS and Wi-Fi/cell together,
 * no Play Services through `LocationManager`; GPS-first never tried network, the only indoor source), then GPS, then
 * network, one update within [EXPLICIT_FIX_BOUND_MS]. Every other precise fix keeps design 64's path - GPS first,
 * `getCurrentLocation` within [PRECISE_FIX_BOUND_MS] - since it runs in the sync, under its mutex, unasked.
 */
fun preciseFix(explicit: Boolean): PreciseFix =
    if (explicit) {
        PreciseFix(listOf("fused", "gps", "network"), EXPLICIT_FIX_BOUND_MS, oneUpdate = true)
    } else {
        PreciseFix(listOf("gps", "network"), PRECISE_FIX_BOUND_MS, oneUpdate = false)
    }
