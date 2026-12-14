package com.kidslauncher.mdm.places

import com.kidslauncher.mdm.server.dto.PolicyZone
import com.kidslauncher.mdm.zones.distanceM
import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/*
 * Wi-Fi places, learned on the phone (design 125 step 1, `docs/design/125-wifi-places-on-the-phone.md`) - the pure
 * rules, no Android imports, tested in PlacesTest over `wifi_places.json` and a synthetic town. When the phone's own
 * satellite fix is good, the Wi-Fi access points (and the serving cell) heard at that moment are taught where they must
 * be; later a scan matched against the table gives a fix computed on the phone (`vibb_wifi`, `vibb_cell`). Nothing of
 * the table leaves the phone: rows are keyed by an HMAC under a per-install key, never a BSSID, SSID or cell id.
 *
 * Ideas borrowed (design 125 §10): the moving-SSID list (the asset `places/moving_ssids.json`, from Local NLP Backend's
 * `RfEmitter.kt`, GPL-3.0, and microG's `MovingWifiHelper.kt`, Apache-2.0), the stale-scan guard, complete-link
 * grouping and stream pairing (Local NLP Backend), the connected AP always present (microG), the oldest result's time
 * (GrapheneOS NetworkLocation), the weighted-centroid row (Déjà Vu). The code here is our own.
 */

// --- D1, D2: who teaches and how a scan is paired with the teacher ---

/** A teaching fix is at least this accurate (D1). */
const val TEACH_ACCURACY_MAX_M = 25f

/** ... no faster than this (a car's GPS lags the scan). */
const val TEACH_SPEED_MAX_MPS = 3f

/** ... from at least this many satellites (the fix's `satellites` extra; missing = no teach, design 125 §8 check 1). */
const val TEACH_SATELLITES_MIN = 5

/** The GPS try's log names the signal of at most this many of its last fixes (2026-11-23). */
const val SIGNAL_LOG_FIXES = 10

/** A stream fix pairs with a scan result this close in elapsed time (D2, Local NLP Backend's way). */
const val PAIR_STREAM_MS = 1_000L

/** Any other teacher pairs results within this (D2). */
const val PAIR_SINGLE_MS = 30_000L

/** The speed a pairing assumes when the fix has none (D2). */
const val UNKNOWN_SPEED_MPS = 1.5f

/** A pairing worse than this teaches nothing (D2). */
const val ACC_EFF_MAX_M = 40.0

/** At most this many APs per teach, the strongest (D2). */
const val TEACH_APS_MAX = 60

// --- D5-D8: rows ---

/** Teaches this far apart count as separate occasions (D5). */
const val OCCASION_GAP_MIN = 30

/** A row's sighting weight is capped here: the newest ~20 sightings dominate (D6). */
const val WEIGHT_CAP = 20f

/** A row with two moves within this is blocked as long; a zone link with two outside sightings too (D7, D12). */
const val BLOCK_MIN = 60 * 24 * 60

/** A row unseen this long goes (D8). */
const val ROW_UNSEEN_MIN = 180 * 24 * 60

/** At most this many rows; the least recently seen go first (D8). */
const val ROWS_MAX = 4000

/** `days` counts distinct local days up to this. */
const val DAYS_CAP = 1000

/** Cells' range lies within these (D10). */
const val CELL_RANGE_MIN_M = 500f
const val CELL_RANGE_MAX_M = 10_000f

/** A band: a row's range floor (what a phone hears through walls) and its move reach (D6, D7). */
enum class Band(val code: Int, val floorM: Float, val reachM: Double) {
    NONE(0, 0f, 0.0),
    G24(1, 100f, 300.0),
    G5(2, 60f, 150.0),
    G6(3, 60f, 150.0),
    CELL(4, CELL_RANGE_MIN_M, 20_000.0),
    ;

    companion object {
        fun of(code: Int): Band = entries.firstOrNull { it.code == code } ?: NONE
    }
}

fun bandOf(frequencyMhz: Int): Band = when {
    frequencyMhz < 3000 -> Band.G24
    frequencyMhz < 5925 -> Band.G5
    else -> Band.G6
}

// --- D9: the lookup ---

/** A fresh scan's results are at most this old (D9). */
const val SCAN_FRESH_MS = 30_000L

/** The fallback takes results at most this old - reported, never fresh (D9, M2). */
const val SCAN_FALLBACK_MS = 120_000L

/** A lookup needs at least this many usable results that fresh (D9, L8). */
const val SCAN_RESULTS_MIN = 3

/** A scan is stale only when at least this many results repeat their level ... */
const val STALE_REPEATS_MIN = 5

/** ... and they are at least this share of the results the previous scan heard too (code QA H1: a still phone repeats
 * whole-number levels often - a few repeats are noise, only a whole repeated list is an old one). */
const val STALE_SHARE = 0.8

/** A learned fix is never better than this ... */
const val LEARNED_ACCURACY_FLOOR_M = 30.0

/** ... and over this there is none (D9). */
const val LEARNED_ACCURACY_MAX_M = 200.0

/** The share of the cluster's median range in the accuracy (D9's 0.5). The synthetic town: taught from every street,
 * 0.5 gives a median accuracy of 106 m against a median error of 15 m (every fix within); taught from one street only,
 * 70 m against 36 m (79 % within), where 0.25 held only 54 % (code QA H2). Kept until the Jelly Star's leave-one-out
 * counts (D16) say otherwise. */
const val RANGE_SHARE = 0.5

/** A cell fix over this is none (D10). */
const val CELL_FIX_MAX_M = 5_000.0

/** A learned serving cell this much further than its range from a Wi-Fi fix vetoes it (D10). */
const val CELL_VETO_SLACK_M = 2_000.0

// --- D11, D12, D14-D16 ---

/** The teaching fix's budget, a local day (D11). */
const val TEACH_PER_DAY = 6

/** A zone link needs this many inside occasions on [LINK_DAYS_MIN] local days (D12). */
const val LINK_OCCASIONS_MIN = 3
const val LINK_DAYS_MIN = 2

/** A network heard this far outside a zone's edge revokes its link (D12). */
const val LINK_OUTSIDE_SLACK_M = 200.0

/** Without a GPS try of this design for this long, the next heartbeat runs GPS too (D14, M3). */
const val REFRESH_MS = 24 * 60 * 60_000L

/** A GPS fix this far from a learned fix of >= 3 networks taken within [CONTRADICTION_WINDOW_MS] contradicts it (D15). */
const val LEARNED_CONTRADICTION_M = 500.0
const val CONTRADICTION_WINDOW_MS = 10 * 60_000L

/** The counts' window (D15, D16). */
const val COUNT_DAYS = 30

/** `locate` waits this long instead of a minute when a learned fix of >= 3 networks within 60 m is in hand (L5). */
const val LOCATE_SHORT_MS = 20_000L
const val LOCATE_SHORT_ACCURACY_M = 60.0

// --- D4: which APs are usable ---

/** The moving-SSID list as data (`assets/places/moving_ssids.json`): every section's lists together. */
@Serializable
data class MovingSection(
    val words: List<String> = emptyList(),
    val prefixes: List<String> = emptyList(),
    val suffixes: List<String> = emptyList(),
    val exact: List<String> = emptyList(),
    val contains: List<String> = emptyList(),
    @kotlinx.serialization.SerialName("first_words") val firstWords: List<String> = emptyList(),
)

class MovingSsids(sections: Collection<MovingSection>) {
    private val words = sections.flatMap { it.words }.map { it.lowercase() }.toHashSet()
    private val prefixes = sections.flatMap { it.prefixes }.map { it.lowercase() }
    private val suffixes = sections.flatMap { it.suffixes }.map { it.lowercase() }
    private val exact = sections.flatMap { it.exact }.map { it.lowercase() }.toHashSet()
    private val contains = sections.flatMap { it.contains }.map { it.lowercase() }
    private val firstWords = sections.flatMap { it.firstWords }.map { it.lowercase() }.toHashSet()

    /** A phone, a car, a coach, a train, a dashcam or an aircraft by its SSID - or a car's default SSID, the BSSID's
     * last three octets ([bssid] normalised). */
    fun moving(ssid: String, bssid: String): Boolean {
        val lc = ssid.lowercase()
        val split = lc.split(NOT_LETTER).filter { it.isNotEmpty() }
        return split.any { it in words } ||
            prefixes.any { lc.startsWith(it) } ||
            suffixes.any { lc.endsWith(it) } ||
            lc in exact ||
            contains.any { lc.contains(it) } ||
            split.firstOrNull() in firstWords ||
            lc == bssid.takeLast(8).replace(":", "")
    }

    companion object {
        private val NOT_LETTER = Regex("[^a-z]")
        private val json = Json { ignoreUnknownKeys = true }

        /** The asset: `{"sections": {"<name>": {words, prefixes, suffixes, exact, contains, first_words}}}`. */
        fun parse(text: String): MovingSsids = MovingSsids(json.decodeFromString<MovingFile>(text).sections.values)
    }
}

@Serializable
private data class MovingFile(val sections: Map<String, MovingSection>)

/** A BSSID as `xx:xx:xx:xx:xx:xx` lowercase, or `null` when it doesn't parse. */
fun normalBssid(raw: String?): String? {
    val parts = raw?.trim()?.lowercase()?.split(':') ?: return null
    if (parts.size != 6 || parts.any { it.length != 2 || it.toIntOrNull(16) == null }) return null
    return parts.joinToString(":")
}

/** `WifiInfo`'s BSSID when connected: `null` and `02:00:00:00:00:00` (no location access) mean not (microG's guard). */
fun connectedBssid(raw: String?): String? = normalBssid(raw)?.takeIf { it != "02:00:00:00:00:00" && it != "00:00:00:00:00:00" }

/**
 * D4: a parseable unicast BSSID with the locally administered bit clear (hotspots, Wi-Fi Direct, most virtual BSSIDs),
 * an SSID without `_nomap` or `_optout` (any case), and not a moving SSID. A hidden SSID is kept.
 */
fun usableAp(bssid: String?, ssid: String?, moving: MovingSsids): Boolean {
    val b = usableBssid(bssid) ?: return false
    val s = ssid.orEmpty()
    val lc = s.lowercase()
    if ("_nomap" in lc || "_optout" in lc) return false
    return s.isEmpty() || !moving.moving(s, b)
}

/** D4's BSSID half: normalised, unicast, the locally administered bit clear, not all zero - or `null`. */
fun usableBssid(bssid: String?): String? {
    val b = normalBssid(bssid) ?: return null
    val first = b.substring(0, 2).toInt(16)
    return b.takeUnless { first and 0x03 != 0 || it == "00:00:00:00:00:00" }
}

// --- D5: keys ---

/** The rows' keys (D5): HMAC-SHA256 under the install's 32-byte key, cut short. No BSSID, SSID or cell id is kept. */
class PlaceKeys(secret: ByteArray) {
    private val spec = SecretKeySpec(secret.copyOf(), "HmacSHA256")

    private fun hmac(text: String, bytes: Int): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(spec)
        return mac.doFinal(text.toByteArray(Charsets.UTF_8)).copyOf(bytes).toHex()
    }

    fun ap(bssid: String): String = hmac("ap|$bssid", KEY_BYTES)

    /** One router's bands and links: the MLO address when set, else the BSSID's first five octets. */
    fun device(bssid: String, mld: String?): String = hmac("dev|" + (normalBssid(mld) ?: bssid.substring(0, 14)), SHORT_BYTES)

    /** A mesh's nodes and a router's bands: the SSID, or the device for a hidden one. */
    fun network(ssid: String?, device: String): String = if (ssid.isNullOrEmpty()) device else hmac("net|$ssid", SHORT_BYTES)

    fun cell(id: String): String = hmac("cell|$id", KEY_BYTES)

    /** Design 131: a saved network as a zone link is bound to it - its security class ([LinkClass]: WPA2 and WPA3
     * personal are one, so a mesh or a band that negotiates the other changes nothing) and Android's id of the saved
     * network. Saved anew (a new id) or another class is another binding, and the link learns again. The first byte is
     * the class, so a rebind after a reboot ([teachLinks]) keeps to it. */
    fun binding(security: LinkSecurity, networkId: Int): String {
        val cls = security.linkClass()
        return "%02x".format(cls.code) + hmac("bind|${cls.name}|$networkId", SHORT_BYTES - 1)
    }

    /** A policy zone as a link sees it: id, centre and radius - a change drops its links (D12). */
    fun zone(z: PolicyZone): String = hmac("zone|${z.id}|${z.latitude}|${z.longitude}|${z.radiusM}", KEY_BYTES)

    companion object {
        const val KEY_BYTES = 12
        const val SHORT_BYTES = 8
    }
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

private fun String.hexBytes(bytes: Int): ByteArray = ByteArray(bytes) { i -> if (2 * i + 2 <= length) substring(2 * i, 2 * i + 2).toInt(16).toByte() else 0 }

// --- What a scan heard ---

/** A scan result as the platform gave it; [elapsedMs] since boot. Never stored. */
data class ScanAp(val bssid: String, val ssid: String?, val mld: String?, val frequencyMhz: Int, val rssi: Int, val elapsedMs: Long)

/** The connected network (`WifiInfo` with the active network's `NOT_METERED`); never stored. Design 131: its security
 * ([LinkSecurity], from `WifiInfo.getCurrentSecurityType()`) and Android's id of the saved network
 * (`WifiInfo.getNetworkId()`, -1 unknown) - what a zone link is bound to. Design 134 revision 4: the AP's MLO address
 * ([mld], `WifiInfo.getApMldMacAddress()`, API 33), its device key's part as a scan result's. */
data class Connected(
    val bssid: String?,
    val ssid: String?,
    val rssi: Int,
    val frequencyMhz: Int,
    val unmetered: Boolean,
    val security: LinkSecurity = LinkSecurity.OTHER,
    val networkId: Int = -1,
    val mld: String? = null,
    /** Design 138 (QA L7): Android gave the name unquoted - hex, not UTF-8 - so it is never reported or confirmed. */
    val hexName: Boolean = false,
)

/** A usable result by its keys; [suspect]: its level repeats the previous scan's (D9's stale guard). [bssid] is held in
 * memory for design 125 step 2's ask alone - never stored or logged. */
data class Heard(
    val key: String,
    val device: String,
    val network: String,
    val band: Band,
    val rssi: Int,
    val elapsedMs: Long,
    val suspect: Boolean = false,
    val connected: Boolean = false,
    val kind: RowKind = RowKind.WIFI,
    val bssid: String = "",
    /** Design 125b: a cell's wire form (`CellWire.text`, what the ask sends) and whether it is a registered cell. */
    val wire: String = "",
    val registered: Boolean = false,
)

/** A result's level and time as the previous scan heard it - memory only, by key. */
data class Reading(val elapsedMs: Long, val rssi: Int)

/** [heard] with the scan's stale verdict and the readings the next scan compares with. */
data class Hearing(val heard: List<Heard>, val stale: Boolean, val readings: Map<String, Reading>)

/**
 * The scan's usable results by key (D4, D9): the connected AP only when unmetered (a metered one's results go - a
 * hotspot), and added when the results lack it (at [nowElapsedMs]); a result whose level equals the previous reading
 * of a newer result is suspect (never taught, a quarter weight); the scan is stale only when at least
 * [STALE_REPEATS_MIN] repeat and they are [STALE_SHARE] of the results the previous scan heard too.
 */
fun hear(results: List<ScanAp>, connected: Connected?, keys: PlaceKeys, moving: MovingSsids, previous: Map<String, Reading>, nowElapsedMs: Long): Hearing {
    val connectedB = connectedBssid(connected?.bssid)
    val all = results.toMutableList()
    if (connected != null && connectedB != null) {
        if (!connected.unmetered) all.removeAll { normalBssid(it.bssid) == connectedB }
        else if (all.none { normalBssid(it.bssid) == connectedB }) {
            all += ScanAp(connectedB, connected.ssid, null, connected.frequencyMhz, connected.rssi, nowElapsedMs)
        }
    }
    val heard = all.filter { usableAp(it.bssid, it.ssid, moving) }.distinctBy { normalBssid(it.bssid) }.map { r ->
        val b = normalBssid(r.bssid)!!
        val key = keys.ap(b)
        val device = keys.device(b, r.mld)
        val before = previous[key]
        Heard(
            key = key,
            device = device,
            network = keys.network(r.ssid, device),
            band = bandOf(r.frequencyMhz),
            rssi = r.rssi,
            elapsedMs = r.elapsedMs,
            suspect = before != null && r.elapsedMs > before.elapsedMs && r.rssi == before.rssi,
            connected = b == connectedB && connected?.unmetered == true,
            bssid = b,
        )
    }
    val again = heard.count { h -> previous[h.key]?.let { h.elapsedMs > it.elapsedMs } == true }
    val repeats = heard.count { it.suspect }
    val stale = repeats >= STALE_REPEATS_MIN && repeats >= STALE_SHARE * again
    return Hearing(heard, stale, heard.associate { it.key to Reading(it.elapsedMs, it.rssi) })
}

// --- D1, D2: the teacher and the pairing ---

/** A fix as a teacher sees it; [elapsedMs] since boot. Design 160 (D2): [accuracyM] is the floored accuracy
 * ([gnssAccuracyFloor]), [claimedM] the platform's own ([claim]), [maxCn0] the fix's strongest C/N0 (`null` none). */
data class TeachFix(
    val lat: Double,
    val lng: Double,
    val accuracyM: Float?,
    val speedMps: Float?,
    val elapsedMs: Long,
    val provider: String?,
    val satellites: Int?,
    val mock: Boolean,
    val maxCn0: Int? = null,
    val claimedM: Float? = null,
    /** Design 160 D3 (code QA L1): an uncounted fix whose [satellites] and [maxCn0] are its stream's sky's - it judges
     * weak and checks as that sky, but never counts as its own: no overrule, `nosat` for teaching, a tie goes to the
     * fix that counted. */
    val sky: Boolean = false,
)

/** Design 160 (D2): the accuracy the platform claimed - a positional [TeachFix] (no claim of its own) reads its
 * accuracy as its claim. */
fun TeachFix.claim(): Float? = claimedM ?: accuracyM

// --- Design 160: a GNSS signal floor ---

/** A counted satellite fix of fewer satellites than this is weak (D1; provisional, design 160 §4). */
const val GNSS_WEAK_SATELLITES = 6

/** ... or one whose strongest satellite is under this C/N0, in dB-Hz (provisional). */
const val GNSS_WEAK_CN0 = 30

/** A weak fix claims no better than this ([gnssAccuracyFloor]). Equal to [GNSS_CHECK_ACCURACY_M] by value only. */
const val GNSS_WEAK_FLOOR_M = 50f

/**
 * Design 160 D1: a counted satellite fix ([satellites] >= 1) is weak with fewer than [GNSS_WEAK_SATELLITES] satellites,
 * or with a [maxCn0] (when present) under [GNSS_WEAK_CN0]. `null` for an uncounted fix (missing or 0: design 145 D1
 * decides those). Read from the signal only, never from an accuracy, so a fix re-read from storage judges the same.
 */
fun gnssWeak(satellites: Int?, maxCn0: Int?): Boolean? {
    val sats = satellites?.takeIf { it >= 1 } ?: return null
    return sats < GNSS_WEAK_SATELLITES || (maxCn0 != null && maxCn0 < GNSS_WEAK_CN0)
}

/** Design 160 (QA M2): a stored fix (the kept slot's) as the Location's [TeachFix] was - its claim, its signal and its
 * floored accuracy - so a re-read weak kept fix refuses as `weak` and is no strong fix. */
fun teachFixOf(q: com.kidslauncher.mdm.zones.QueuedFix): TeachFix {
    val claim = q.claimedM ?: q.accuracy
    val acc = if (q.provider == "gps") gnssAccuracyFloor(claim, q.satellites, q.maxCn0) else q.accuracy
    return TeachFix(q.latitude, q.longitude, acc, null, q.elapsedMs ?: 0L, q.provider, q.satellites, q.mock, q.maxCn0, claim, q.sky)
}

/** Design 160 D1: the floored accuracy - `max(claim, 50 m)` for a weak fix ([gnssWeak]), else the [claim]; a missing
 * accuracy stays missing. Idempotent. */
fun gnssAccuracyFloor(claim: Float?, satellites: Int?, maxCn0: Int?): Float? {
    claim ?: return null
    return if (claim.isFinite() && gnssWeak(satellites, maxCn0) == true) maxOf(claim, GNSS_WEAK_FLOOR_M) else claim
}

/**
 * Design 160 D3: for each fix of one stream, the index of the counted fix whose sky it shares - a counted fix its own,
 * an uncounted fix the first counted fix after it, else the last one before it; `null` in a stream with no counted fix.
 */
fun streamSky(fixes: List<TeachFix>): List<Int?> {
    val counted = fixes.indices.filter { gpsCounted(fixes[it]) }
    return fixes.indices.map { i -> if (i in counted) i else counted.firstOrNull { it > i } ?: counted.lastOrNull { it < i } }
}

/** Design 160 D3: whether each fix of a stream is weak - its own [gnssWeak], or for an uncounted fix the verdict of the
 * counted fix whose sky it shares ([streamSky]); none in a stream with no counted fix. */
fun streamWeak(fixes: List<TeachFix>): List<Boolean> =
    streamSky(fixes).map { s -> s != null && gnssWeak(fixes[s].satellites, fixes[s].maxCn0) == true }

/**
 * D1: only our own and passive `gps` fixes teach - `satellites` >= 5, not mock in a release build ([release]),
 * accuracy <= 25 m, speed unknown or <= 3 m/s. `fused` only after the Jelly Star's check (§8 step 2), so never yet;
 * never `network`, a balanced fix or our own `vibb_*` fixes.
 */
fun teaches(fix: TeachFix, release: Boolean): Boolean = teachRefusal(fix, release) == null

/** Why [fix] doesn't teach (D1, code QA M4's counts) - `provider`, `mock`, `coarse`, `nosat` (a borrowed sky too:
 * design 160 code QA L2), `fast` on the claim ([claim]), then design 160's `weak` ([gnssWeak], QA L3: only the fixes the
 * floor alone takes out) - or `null`. */
fun teachRefusal(fix: TeachFix, release: Boolean): String? {
    val acc = fix.claim()?.takeIf { it.isFinite() && it >= 0f }
    val speed = fix.speedMps?.takeIf { it.isFinite() }
    return when {
        fix.provider != "gps" -> "provider"
        fix.mock && release -> "mock"
        acc == null || acc > TEACH_ACCURACY_MAX_M -> "coarse"
        (fix.satellites ?: 0) < TEACH_SATELLITES_MIN || fix.sky -> "nosat"
        speed != null && speed > TEACH_SPEED_MAX_MPS -> "fast"
        gnssWeak(fix.satellites, fix.maxCn0) == true -> "weak"
        else -> null
    }
}

/** A fix this fast ends a teaching wait early (code QA L1): it won't stop in the next seconds. */
fun tooFastToTeach(fix: TeachFix): Boolean = fix.speedMps?.let { it.isFinite() && it > TEACH_SPEED_MAX_MPS } == true

/**
 * Code QA M1: the results a teach may use beyond its sightings - the LOO count, the zone links' strikes, D15's
 * contradiction: heard after the last motion fire ([movedAtElapsedMs]) and within [windowMs] of the [best] teacher.
 */
fun pairedWith(heard: List<Heard>, best: TeachFix, windowMs: Long, movedAtElapsedMs: Long): List<Heard> =
    heard.filter { it.elapsedMs > movedAtElapsedMs && abs(it.elapsedMs - best.elapsedMs) <= windowMs }

/** Where a result was heard: the teacher's position and the pairing's error ([accEff], D2). */
data class Sighting(val heard: Heard, val lat: Double, val lng: Double, val accEff: Double)

/**
 * D2: each result paired with the teacher nearest in elapsed time within [windowMs] ([PAIR_STREAM_MS] for a GPS
 * stream, [PAIR_SINGLE_MS] otherwise), `accEff = acc + speed x |dt|` (speed unknown: 1.5 m/s) and at most
 * [ACC_EFF_MAX_M]; suspect results never teach, a stale scan nothing; the [TEACH_APS_MAX] strongest Wi-Fi results.
 * The serving cell pairs within [PAIR_SINGLE_MS] whatever the teacher, with no cap: its range is kilometres (D10).
 * [teachers] are the fixes that passed [teaches].
 */
fun pairings(hearing: Hearing, teachers: List<TeachFix>, windowMs: Long): List<Sighting> {
    if (hearing.stale || teachers.isEmpty()) return emptyList()
    val sightings = hearing.heard.filter { !it.suspect }.mapNotNull { h ->
        val cell = h.kind == RowKind.CELL
        val t = teachers.minBy { abs(it.elapsedMs - h.elapsedMs) }
        val dt = abs(t.elapsedMs - h.elapsedMs)
        if (dt > (if (cell) maxOf(windowMs, PAIR_SINGLE_MS) else windowMs)) return@mapNotNull null
        val speed = t.speedMps?.takeIf { it.isFinite() } ?: UNKNOWN_SPEED_MPS
        val accEff = (t.accuracyM ?: return@mapNotNull null) + speed * dt / 1000.0
        if (accEff > ACC_EFF_MAX_M && !cell) null else Sighting(h, t.lat, t.lng, accEff)
    }
    val (cells, wifi) = sightings.partition { it.heard.kind == RowKind.CELL }
    return wifi.sortedByDescending { it.heard.rssi }.take(TEACH_APS_MAX) + cells
}

// --- D5-D8: the rows ---

/** A row's kind (D18): an AP, a cell, a zone link, an AP's position from Apple (design 125 A9). */
enum class RowKind(val code: Int) {
    WIFI(1),
    CELL(2),
    LINK(3),
    APPLE(4),

    /** Design 125b C7: a cell's position from Apple, keyed by step 1's cell key. */
    APPLE_CELL(5),

    /** Design 138 D5: a router of a learned zone link - [PlaceRow.key] the zone's key, [PlaceRow.device] the router's
     * device key (its BSSID's first five octets, or its multi-link address), [PlaceRow.network] the network's key. */
    LINK_AP(6),
    ;

    companion object {
        fun of(code: Int): RowKind? = entries.firstOrNull { it.code == code }
    }
}

/**
 * One row of the table (D5, D18). Times in minutes since the epoch, [lastDay] a local epoch day. For a [RowKind.LINK]
 * [key] is the zone's key, [network] the linked network, [occasions]/[days] the inside occasions and days, [moves]
 * the outside strikes. [lastTeachMin] is the last counted occasion.
 */
data class PlaceRow(
    val kind: RowKind,
    val key: String,
    val device: String = "",
    val network: String = "",
    val band: Band = Band.NONE,
    val lat: Double = 0.0,
    val lng: Double = 0.0,
    val weight: Float = 0f,
    val rangeM: Float = 0f,
    val occasions: Int = 0,
    val days: Int = 0,
    val lastDay: Int = 0,
    val lastTeachMin: Int = 0,
    val lastSeenMin: Int = 0,
    val moves: Int = 0,
    val lastMoveMin: Int = 0,
    val blockedUntilMin: Int = 0,
) {
    fun blocked(nowMin: Int): Boolean = nowMin < blockedUntilMin

    /** D9: a trusted row - not blocked, taught on two occasions. */
    fun trusted(nowMin: Int): Boolean = !blocked(nowMin) && occasions >= 2

    val id: String get() = when (kind) {
        RowKind.LINK -> "$key/$network"
        RowKind.LINK_AP -> "p/$key/$device"
        RowKind.APPLE -> "a/$key"
        RowKind.APPLE_CELL -> "c/$key"
        else -> key
    }
}

/** D6: a sighting's weight - the signal and the pairing's error. */
fun sightingWeight(rssi: Int, accEff: Double, kind: RowKind = RowKind.WIFI): Float {
    val q = if (kind == RowKind.CELL) 1.0 else ((rssi + 100) / 40.0).coerceIn(0.1, 1.0)
    val a = (10.0 / accEff.coerceAtLeast(0.1)).coerceIn(0.25, 1.0)
    return (q * a).toFloat()
}

private fun clampRange(kind: RowKind, band: Band, rangeM: Double): Float {
    val floored = maxOf(rangeM, band.floorM.toDouble())
    return (if (kind == RowKind.CELL) floored.coerceAtMost(CELL_RANGE_MAX_M.toDouble()) else floored).toFloat()
}

private fun startRow(s: Sighting, nowMin: Int, today: Int, moves: Int, lastMoveMin: Int, blockedUntilMin: Int): PlaceRow = PlaceRow(
    kind = s.heard.kind,
    key = s.heard.key,
    device = s.heard.device,
    network = s.heard.network,
    band = s.heard.band,
    lat = s.lat,
    lng = s.lng,
    weight = sightingWeight(s.heard.rssi, s.accEff, s.heard.kind),
    rangeM = clampRange(s.heard.kind, s.heard.band, s.accEff),
    occasions = 1,
    days = 1,
    lastDay = today,
    lastTeachMin = nowMin,
    lastSeenMin = nowMin,
    moves = moves,
    lastMoveMin = lastMoveMin,
    blockedUntilMin = blockedUntilMin,
)

/** What one row did at a teach. */
enum class RowChange { NEW, TAUGHT, MOVED, BLOCKED, SKIPPED }

/**
 * D6, D7: one sighting into its row. A new row starts there; a blocked row is a tombstone (skipped); a block that ran
 * out restarts the row. A sighting further than the band's reach beyond its error is a move: the row restarts there
 * with one more move, and a second move within [BLOCK_MIN] blocks it as long. Otherwise the weighted centroid moves
 * towards it (the weight capped at [WEIGHT_CAP]), the range grows to cover it (floored by band, never capped for
 * Wi-Fi), an occasion counts when [OCCASION_GAP_MIN] passed, a day when the local day changed.
 */
fun teachRow(row: PlaceRow?, s: Sighting, nowMin: Int, today: Int): Pair<PlaceRow, RowChange> {
    if (row == null) return startRow(s, nowMin, today, 0, 0, 0) to RowChange.NEW
    if (row.blocked(nowMin)) return row to RowChange.SKIPPED
    if (row.blockedUntilMin != 0) return startRow(s, nowMin, today, 0, 0, 0) to RowChange.NEW
    val d = distanceM(row.lat, row.lng, s.lat, s.lng)
    if (d - s.accEff > row.band.reachM) {
        val recent = row.moves > 0 && nowMin - row.lastMoveMin in 0 until BLOCK_MIN
        val moves = if (recent) row.moves + 1 else 1
        if (moves >= 2) {
            return row.copy(moves = moves, lastMoveMin = nowMin, blockedUntilMin = nowMin + BLOCK_MIN, lastSeenMin = nowMin) to RowChange.BLOCKED
        }
        return startRow(s, nowMin, today, moves, nowMin, 0) to RowChange.MOVED
    }
    val w = sightingWeight(s.heard.rssi, s.accEff, row.kind)
    val total = row.weight + w
    val lat = (row.lat * row.weight + s.lat * w) / total
    val lng = (row.lng * row.weight + s.lng * w) / total
    val reach = distanceM(lat, lng, s.lat, s.lng) + s.accEff
    val occasion = nowMin - row.lastTeachMin !in 0 until OCCASION_GAP_MIN
    return row.copy(
        lat = lat,
        lng = lng,
        weight = minOf(total, WEIGHT_CAP),
        rangeM = clampRange(row.kind, row.band, maxOf(row.rangeM.toDouble(), reach)),
        occasions = if (occasion) row.occasions + 1 else row.occasions,
        days = if (today != row.lastDay) (row.days + 1).coerceAtMost(DAYS_CAP) else row.days,
        lastDay = today,
        lastTeachMin = if (occasion) nowMin else row.lastTeachMin,
        lastSeenMin = nowMin,
    ) to RowChange.TAUGHT
}

/** The table after a teach, and what changed - counts only, for the log. */
data class TeachOutcome(val rows: List<PlaceRow>, val taught: Int, val new: Int, val moved: Int)

/** Every sighting into its row ([teachRow]), then [prune]. */
fun teach(rows: List<PlaceRow>, sightings: List<Sighting>, nowMin: Int, today: Int): TeachOutcome {
    if (sightings.isEmpty()) return TeachOutcome(rows, 0, 0, 0)
    val byId = LinkedHashMap<String, PlaceRow>()
    rows.forEach { byId[it.id] = it }
    var new = 0
    var moved = 0
    var taught = 0
    sightings.distinctBy { it.heard.key }.forEach { s ->
        val (row, change) = teachRow(byId[s.heard.key], s, nowMin, today)
        byId[row.id] = row
        when (change) {
            RowChange.NEW -> new++
            RowChange.MOVED, RowChange.BLOCKED -> moved++
            RowChange.TAUGHT -> taught++
            RowChange.SKIPPED -> {}
        }
    }
    return TeachOutcome(prune(byId.values.toList(), nowMin), taught + new + moved, new, moved)
}

/** D8: rows unseen for [ROW_UNSEEN_MIN] go (a blocked row stays while blocked); above [ROWS_MAX] the least recently
 * seen go first, tombstones included. Apple rows (A9) on their own: live ones and tombstones while they block, at most
 * [APPLE_ROWS_MAX]. */
fun prune(rows: List<PlaceRow>, nowMin: Int): List<PlaceRow> {
    val apple = rows.filter { it.kind == RowKind.APPLE }
    val appleCells = rows.filter { it.kind == RowKind.APPLE_CELL }
    val own = rows.filter { it.kind != RowKind.APPLE && it.kind != RowKind.APPLE_CELL }
    fun capped(kept: List<PlaceRow>, max: Int) = if (kept.size <= max) kept else kept.sortedByDescending { it.lastSeenMin }.take(max)
    return capped(own.filter { it.blocked(nowMin) || nowMin - it.lastSeenMin < ROW_UNSEEN_MIN }, ROWS_MAX) +
        capped(apple.filter { it.blocked(nowMin) || it.appleLive(nowMin) }, APPLE_ROWS_MAX) +
        capped(appleCells.filter { it.blocked(nowMin) || it.appleCellLive(nowMin) }, APPLE_CELL_ROWS_MAX)
}

/** The lookup changes nothing but `lastSeen` (D9, D8), at most once a day per row (code QA L4: no write for nothing);
 * the same list when nothing changed. */
fun touchSeen(rows: List<PlaceRow>, keys: Set<String>, nowMin: Int): List<PlaceRow> {
    fun stale(r: PlaceRow) = r.kind != RowKind.LINK && r.key in keys && nowMin - r.lastSeenMin !in 0 until SEEN_STEP_MIN
    return if (rows.none(::stale)) rows else rows.map { if (stale(it)) it.copy(lastSeenMin = nowMin) else it }
}

/** `lastSeen` moves at most this often (a day): the 180-day ageing needs no finer step. */
const val SEEN_STEP_MIN = 24 * 60

// --- D9: the lookup ---

/** The results a lookup may use and whether they make a fresh fix. */
data class ScanView(val heard: List<Heard>, val fresh: Boolean)

/**
 * D9's scan rule: results newer than the last motion fire ([movedAtElapsedMs]) and at most [SCAN_FRESH_MS] old - at
 * least [SCAN_RESULTS_MIN] of them - make a fresh lookup; else, or when the scan is stale, those at most
 * [SCAN_FALLBACK_MS] old make the fallback (never fresh); fewer is no lookup.
 */
fun scanView(hearing: Hearing, nowElapsedMs: Long, movedAtElapsedMs: Long): ScanView? {
    val wifi = hearing.heard.filter { it.kind == RowKind.WIFI && it.elapsedMs > movedAtElapsedMs }
    val fresh = wifi.filter { nowElapsedMs - it.elapsedMs in 0..SCAN_FRESH_MS }
    if (!hearing.stale && fresh.size >= SCAN_RESULTS_MIN) return ScanView(fresh, true)
    val fallback = wifi.filter { nowElapsedMs - it.elapsedMs in 0..SCAN_FALLBACK_MS }
    return if (fallback.size >= SCAN_RESULTS_MIN) ScanView(fallback, false) else null
}

/** A learned fix: [elapsedMs] the oldest used result's, [networks] the distinct networks in it, [keys] the rows used,
 * [source] whose positions (design 125 A9: any Apple position makes it `vibb_apple`). */
data class LearnedFix(
    val lat: Double,
    val lng: Double,
    val accuracyM: Double,
    val networks: Int,
    val elapsedMs: Long,
    val fresh: Boolean,
    val keys: Set<String>,
    val provider: String = PROVIDER_WIFI,
    val source: PlaceSource = PlaceSource.OWN,
    /** Design 138 (the single-router fix): from the confirmed router alone ([routerFix]) - never teaches. */
    val router: Boolean = false,
    /** Design 145 D3: a router fix whose neighbours, the router left out, make a fix inside its zone ([routerFix]). */
    val neighbours: Boolean = false,
)

const val PROVIDER_WIFI = "vibb_wifi"
const val PROVIDER_CELL = "vibb_cell"

/** A device heard now: its trusted rows' position and range, its best signal. */
private data class Device(
    val device: String,
    val network: String,
    val lat: Double,
    val lng: Double,
    val rangeM: Double,
    val rssi: Int,
    val occasions: Int,
    val band: Band,
    val weight: Double,
    val oldestMs: Long,
    val keys: Set<String>,
    val apple: Boolean,
)

/**
 * D9: the learned fix from [view] against [rows]. Trusted rows group into devices (weight-weighted), devices into
 * networks. Complete link: the device with the most others within `rangeA + rangeB` seeds the cluster (tie: the
 * stronger signal), and a device joins only within that of every member; the cluster must hold >= 2 networks and more
 * than half of the trusted networks heard. Position and accuracy by [learnedAccuracy]. `null` = no fix. Design 125 A9:
 * a result's row is a trusted own row or a live Apple row by [chooseRow].
 */
fun learnedFix(view: ScanView, rows: List<PlaceRow>, nowMin: Int, checkBand: Boolean = true, centreOnly: Boolean = false): LearnedFix? {
    val table = rows.asSequence().filter { it.kind == RowKind.WIFI }.associateBy { it.key }
    val apple = rows.asSequence().filter { it.kind == RowKind.APPLE }.associateBy { it.key }
    // Design 131: a result heard on another band than its row's, or under another network name, is left out.
    val chosen = view.heard.filter { it.kind == RowKind.WIFI && !(checkBand && otherBand(it, table[it.key])) && !otherName(it, table[it.key]) }
        .mapNotNull { h -> chooseRow(h, table[h.key], apple[h.key], nowMin)?.let { h to it } }
    val trustedHeard = chosen.map { (h, row) -> h to row.first }
    val fromApple = chosen.filter { it.second.second }.map { it.first.key }.toSet()
    val connectedNetworks = view.heard.filter { it.connected }.map { it.network }.toSet()
    val devices = trustedHeard.groupBy { it.first.device }.map { (device, pairs) ->
        val w = pairs.sumOf { it.second.weight.toDouble() }.coerceAtLeast(1e-6)
        val best = pairs.maxBy { it.first.rssi }
        val occasions = pairs.maxOf { it.second.occasions }
        val q = ((best.first.rssi + 100) / 40.0).coerceIn(0.1, 1.0)
        val suspect = if (pairs.all { it.first.suspect }) 0.25 else 1.0
        val network = best.first.network
        Device(
            device = device,
            network = network,
            lat = pairs.sumOf { it.second.lat * it.second.weight } / w,
            lng = pairs.sumOf { it.second.lng * it.second.weight } / w,
            rangeM = pairs.maxOf { it.second.rangeM.toDouble() },
            rssi = best.first.rssi,
            occasions = occasions,
            band = best.second.band,
            weight = q * minOf(occasions, 5) / 5.0 * suspect * (if (network in connectedNetworks) 2.0 else 1.0),
            oldestMs = pairs.minOf { it.first.elapsedMs },
            keys = pairs.map { it.first.key }.toSet(),
            apple = pairs.any { it.first.key in fromApple },
        )
    }
    if (devices.isEmpty()) return null
    fun near(a: Device, b: Device) = distanceM(a.lat, a.lng, b.lat, b.lng) <= a.rangeM + b.rangeM
    val seed = devices.maxWith(compareBy<Device>({ d -> devices.count { it !== d && near(d, it) } }, { it.rssi }))
    val cluster = mutableListOf(seed)
    devices.filter { it !== seed }.sortedByDescending { it.rssi }.forEach { d -> if (cluster.all { near(d, it) }) cluster += d }
    val networksHeard = devices.map { it.network }.toSet().size
    val networks = cluster.map { it.network }.toSet().size
    // Design 138 (QA M1): the neighbours' centre without the router keeps the complete link, not the majority rule.
    if (networks < 2 || (!centreOnly && networks * 2 <= networksHeard)) return null
    // The network is the witness: a mesh's nodes share one network's weight.
    val perNetwork = cluster.groupingBy { it.network }.eachCount()
    val weighted = cluster.map { it to it.weight / perNetwork.getValue(it.network) }
    val w = weighted.sumOf { it.second }.coerceAtLeast(1e-9)
    val lat = weighted.sumOf { (d, dw) -> d.lat * dw } / w
    val lng = weighted.sumOf { (d, dw) -> d.lng * dw } / w
    val spread = sqrt(weighted.sumOf { (d, dw) -> dw * distanceM(lat, lng, d.lat, d.lng).let { it * it } } / w)
    val rangeMed = weightedMedian(weighted.map { (d, dw) -> d.rangeM to dw })
    val occMed = cluster.map { it.occasions }.sorted().let { it[it.size / 2] }
    val strongest = cluster.maxBy { it.rssi }
    // Usable networks with no trusted row at all, heard stronger than every cluster member (L-M1's inflation).
    val trustedNetworks = devices.map { it.network }.toSet()
    val strongerUnknown = view.heard.filter { it.network !in trustedNetworks && it.rssi > strongest.rssi }.map { it.network }.toSet().size
    val acc = learnedAccuracy(spread, rangeMed, networks, occMed, strongest.rssi, strongest.band, strongerUnknown, cap = !centreOnly) ?: return null
    val source = when {
        cluster.none { it.apple } -> PlaceSource.OWN
        cluster.all { it.apple } -> PlaceSource.APPLE
        else -> PlaceSource.MIXED
    }
    val provider = if (source == PlaceSource.OWN) PROVIDER_WIFI else PROVIDER_APPLE
    return LearnedFix(lat, lng, acc, networks, cluster.minOf { it.oldestMs }, view.fresh, cluster.flatMap { it.keys }.toSet(), provider, source)
}

private fun weightedMedian(values: List<Pair<Double, Double>>): Double {
    val sorted = values.sortedBy { it.first }
    val half = sorted.sumOf { it.second } / 2
    var run = 0.0
    for ((v, w) in sorted) {
        run += w
        if (run >= half) return v
    }
    return sorted.last().first
}

/**
 * D9's 68 % estimate (M1), not a bound: `sqrt(spread^2 + (RANGE_SHARE x rangeMed)^2)`, x 1.5 with only two networks, x 1.3
 * when the median occasions are under 4; at least the weak-signal floor of the strongest member (>= -60 dBm none,
 * -60..-75 its band floor, -75..-85 1.5 x that, weaker 150 m); x 2 when two or more unknown networks are heard
 * stronger than every member; at least [LEARNED_ACCURACY_FLOOR_M]; over [LEARNED_ACCURACY_MAX_M] `null`.
 */
fun learnedAccuracy(spread: Double, rangeMed: Double, networks: Int, medianOccasions: Int, strongestRssi: Int, strongestBand: Band, strongerUnknown: Int, cap: Boolean = true): Double? {
    var acc = sqrt(spread * spread + (RANGE_SHARE * rangeMed) * (RANGE_SHARE * rangeMed))
    if (networks == 2) acc *= 1.5
    if (medianOccasions < 4) acc *= 1.3
    val floor = strongestBand.floorM.toDouble()
    acc = maxOf(
        acc,
        when {
            strongestRssi >= -60 -> 0.0
            strongestRssi >= -75 -> floor
            strongestRssi >= -85 -> 1.5 * floor
            else -> 150.0
        },
    )
    if (strongerUnknown >= 2) acc *= 2
    acc = maxOf(acc, LEARNED_ACCURACY_FLOOR_M)
    return acc.takeIf { !cap || it <= LEARNED_ACCURACY_MAX_M }
}

/** Which fresh-fix attempt (D14): the heartbeat's and a crossing's first fix and the low-battery fix; a crossing's
 * confirm; the parent's `locate`. */
enum class AttemptPath { HEARTBEAT, CONFIRM, LOCATE }

/** How an attempt runs (D14). */
enum class AttemptPlan {
    /** Scan and GPS together, the better kept (the learned fix only when it stands alone). */
    TOGETHER,

    /** The learned fix when it stands alone, else the zone link's renewal, else GPS. */
    LEARNED_FIRST,

    /** GPS, then the learned fix. */
    GPS_FIRST,

    /** GPS for 60 s, 20 s with a good learned fix in hand; the better kept. */
    LOCATE,
}

/** D14's table (code QA L7): the heartbeat's path after a move (`MOVED`, no sensor) or with the daily refresh due runs
 * scan and GPS together, otherwise the learned fix first; a crossing's confirm GPS first; `locate` its own. */
fun attemptPlan(path: AttemptPath, motion: com.kidslauncher.mdm.zones.Motion, refreshDue: Boolean): AttemptPlan = when (path) {
    AttemptPath.CONFIRM -> AttemptPlan.GPS_FIRST
    AttemptPath.LOCATE -> AttemptPlan.LOCATE
    AttemptPath.HEARTBEAT -> if (refreshDue || motion == com.kidslauncher.mdm.zones.Motion.MOVED || motion == com.kidslauncher.mdm.zones.Motion.NO_SENSOR) {
        AttemptPlan.TOGETHER
    } else {
        AttemptPlan.LEARNED_FIRST
    }
}

/** H2: after a motion fire ([movedSinceFresh]) a learned fix from fewer than three networks never stands alone - GPS
 * runs in the same attempt. One network never gives a fix at all ([learnedFix]). */
fun standsAlone(fix: LearnedFix, movedSinceFresh: Boolean): Boolean = fix.networks >= 3 || !movedSinceFresh

// --- D10: cells ---


/** Design 125b C9: what becomes of a cell fix the attempt ends with. */
enum class CellVerdict {
    /** Reported with its provider, accuracy and time - never fresh, never a vouch. */
    REPORT,

    /** Not reported (the cached fine fix keeps its age on the PWA). */
    WITHHOLD,

    /** Not reported, and counted: a still phone's cell fix far from its vouch. */
    CONTRADICTS,
}

/** A fix as [cellReport] compares with it: its place, accuracy and elapsed realtime in this boot (`null`: unknown - a
 * fix of another boot), never the wall clock (code QA L4). */
data class SeenFix(val lat: Double, val lng: Double, val accuracyM: Double, val elapsedMs: Long? = null)

/**
 * Design 125b C9 (step 3a for `vibb_cell`): a cell [fix] is reported only when nothing better holds. [locate] (the
 * parent's explicit `locate`, C9.5, the owner's Q10: yes) reports it whatever the rest says. While [still] (`motion()`
 * `STILL`) it is never reported: further than both accuracies + [CELL_VETO_SLACK_M] from the vouched fix ([vouch]) a
 * cell contradiction, else withheld (C9.2). The last fresh fix ([lastFresh]) under [STILL_SKIP_MAX_MS] old by elapsed
 * realtime ([nowElapsedMs]; an unknown age holds nothing back) and inside the cell fix's circle
 * (`d <= accCell + accFine`) keeps it back too (C9.3, the owner's Q6). Otherwise reported (C9.4).
 */
fun cellReport(fix: LearnedFix, still: Boolean, vouch: SeenFix?, lastFresh: SeenFix?, nowElapsedMs: Long, locate: Boolean): CellVerdict {
    if (locate) return CellVerdict.REPORT
    if (still) {
        val far = vouch != null && distanceM(fix.lat, fix.lng, vouch.lat, vouch.lng) > fix.accuracyM + vouch.accuracyM + CELL_VETO_SLACK_M
        return if (far) CellVerdict.CONTRADICTS else CellVerdict.WITHHOLD
    }
    val age = lastFresh?.elapsedMs?.let { nowElapsedMs - it }
    val holds = lastFresh != null && age != null && age in 0 until com.kidslauncher.mdm.zones.STILL_SKIP_MAX_MS &&
        distanceM(fix.lat, fix.lng, lastFresh.lat, lastFresh.lng) <= fix.accuracyM + lastFresh.accuracyM
    return if (holds) CellVerdict.WITHHOLD else CellVerdict.REPORT
}


// --- D12: the zone link ---

/** A zone as the links see it: its policy row and its key. */
data class LinkZone(val zone: PolicyZone, val key: String)

/** A link row counts once it has [LINK_OCCASIONS_MIN] inside occasions on [LINK_DAYS_MIN] days and isn't blocked. */
fun PlaceRow.linked(nowMin: Int): Boolean = kind == RowKind.LINK && !blocked(nowMin) && occasions >= LINK_OCCASIONS_MIN && days >= LINK_DAYS_MIN

/**
 * D12 at a teaching fix ([lat], [lng], [accuracyM]): a link row whose zone is gone or changed goes. Surely inside a zone
 * (`d + a <= r`) the connected unmetered network ([connected], `null` = none) gains an inside occasion under its
 * [binding] (design 131: a row of another binding starts its occasions over), and design 138 D5: the connected
 * router's device keys ([routers]) join the zone's routers ([RowKind.LINK_AP]) at every such teach, counted or not.
 * [only]: the zones that may learn (design 138 D6: a Wi-Fi teach); `null` all. Design 138 D7: the strikes go by router
 * ([strikeCandidates], [strikeStep], [applyStrikes]) - a heard network name strikes nothing any more.
 */
fun teachLinks(
    rows: List<PlaceRow>,
    zones: List<LinkZone>,
    lat: Double,
    lng: Double,
    accuracyM: Double,
    connected: String?,
    nowMin: Int,
    today: Int,
    binding: String = "",
    rebind: Boolean = false,
    routers: List<String> = emptyList(),
    only: Set<String>? = null,
): List<PlaceRow> {
    val zoneKeys = zones.map { it.key }.toSet()
    val out = rows.filter { (it.kind != RowKind.LINK && it.kind != RowKind.LINK_AP) || it.key in zoneKeys }.associateByTo(LinkedHashMap()) { it.id }
    for (z in zones) {
        if (only != null && z.key !in only) continue
        val d = distanceM(lat, lng, z.zone.latitude, z.zone.longitude)
        val r = z.zone.radiusM.toDouble()
        if (d + accuracyM <= r && connected != null) {
            val id = "${z.key}/$connected"
            val row = out[id]?.let { if (it.blockedUntilMin != 0 && !it.blocked(nowMin)) null else it }
            if (row?.blocked(nowMin) == true) continue
            // Design 131: another binding (the network saved anew, its security changed) learns again; its strikes stay.
            // Design 131 (code QA M1): the first teach after a reboot may rebind a row of the same class ([rebind]: the
            // ids Android gave its saved networks may have moved, and exactly one saved network has this name).
            val bound = row?.let {
                when {
                    it.device == binding -> it
                    rebind && it.device.take(2) == binding.take(2) -> it.copy(device = binding)
                    else -> it.copy(device = binding, occasions = 0, days = 0, lastTeachMin = nowMin - OCCASION_GAP_MIN)
                }
            }
            val base = bound ?: PlaceRow(RowKind.LINK, z.key, device = binding, network = connected, lastTeachMin = nowMin - OCCASION_GAP_MIN)
            val occasion = nowMin - base.lastTeachMin !in 0 until OCCASION_GAP_MIN
            out[id] = base.copy(
                occasions = base.occasions + if (occasion) 1 else 0,
                days = if (base.days == 0 || today != base.lastDay) base.days + 1 else base.days,
                lastDay = today,
                lastTeachMin = if (occasion) nowMin else base.lastTeachMin,
                lastSeenMin = nowMin,
            )
            // Design 138 D5 (L5): the connected router joins at every inside teach; a blocked one waits out its block.
            for (k in routers.distinct()) {
                val rid = "p/${z.key}/$k"
                val held = out[rid]?.let { if (it.blockedUntilMin != 0 && !it.blocked(nowMin)) null else it }
                if (held?.blocked(nowMin) == true) continue
                out[rid] = (held ?: PlaceRow(RowKind.LINK_AP, z.key, device = k, network = connected, lastTeachMin = nowMin)).copy(lastSeenMin = nowMin)
            }
        }
    }
    return out.values.toList()
}

/** A fix as the renewal reads it (the vouched one). */
data class Vouched(val lat: Double, val lng: Double, val accuracyM: Double)

// --- D14: the daily refresh; D11: the budget ---

/** D14 (M3): 24 h without a GPS try of this design - the clock set back counts as due. */
fun refreshDue(lastGpsTryMs: Long, nowMs: Long): Boolean = nowMs - lastGpsTryMs !in 0 until REFRESH_MS

/** The teaching fixes used on [day] (a local date). */
@Serializable
data class TeachBudget(val day: String, val used: Int)

fun teachesLeft(budget: TeachBudget?, today: String): Int = if (budget?.day == today) (TEACH_PER_DAY - budget.used).coerceAtLeast(0) else TEACH_PER_DAY

fun budgetAfterTeach(budget: TeachBudget?, today: String): TeachBudget =
    if (budget?.day == today) budget.copy(used = budget.used + 1) else TeachBudget(today, 1)

// --- D15, D16: the counts ---

/** The leave-one-out classes (D16). */
enum class LooClass { THREE, TWO, ZONE }

/** One local day's counts (D15, D16): hits of n per class, and the learned contradictions. */
@Serializable
data class DayCounts(
    val day: Int,
    val hit3: Int = 0,
    val n3: Int = 0,
    val hit2: Int = 0,
    val n2: Int = 0,
    val hitZone: Int = 0,
    val nZone: Int = 0,
    val contradictions: Int = 0,
    // Design 125 D16: by the source of the positions, with the summed error in metres.
    val hitOwn: Int = 0,
    val nOwn: Int = 0,
    val errOwn: Long = 0,
    val hitApple: Int = 0,
    val nApple: Int = 0,
    val errApple: Long = 0,
    val hitMixed: Int = 0,
    val nMixed: Int = 0,
    val errMixed: Long = 0,
    /** A9: a still phone's Apple fix outside its vouch. */
    val appleContradictions: Int = 0,
    /** Design 125b C9.2: a still phone's cell fix far from its vouch. */
    val cellContradictions: Int = 0,
    // Design 125b C11: the cell fix's leave-one-out by source, with the summed error in metres.
    val cellHitOwn: Int = 0,
    val cellNOwn: Int = 0,
    val cellErrOwn: Long = 0,
    val cellHitApple: Int = 0,
    val cellNApple: Int = 0,
    val cellErrApple: Long = 0,
    val cellHitMixed: Int = 0,
    val cellNMixed: Int = 0,
    val cellErrMixed: Long = 0,
)

/** The counts of the last [COUNT_DAYS] local days with one more observation on [today]. */
fun countsWith(days: List<DayCounts>, today: Int, change: (DayCounts) -> DayCounts): List<DayCounts> {
    val kept = days.filter { today - it.day in 0 until COUNT_DAYS }
    val current = kept.firstOrNull { it.day == today } ?: DayCounts(today)
    return kept.filter { it.day != today } + change(current)
}

fun DayCounts.loo(cls: LooClass, hit: Boolean): DayCounts {
    val h = if (hit) 1 else 0
    return when (cls) {
        LooClass.THREE -> copy(hit3 = hit3 + h, n3 = n3 + 1)
        LooClass.TWO -> copy(hit2 = hit2 + h, n2 = n2 + 1)
        LooClass.ZONE -> copy(hitZone = hitZone + h, nZone = nZone + 1)
    }
}

/** D16 by source (design 125): whether the GPS fix lay inside, and how far off the learned one was. */
fun DayCounts.looSource(source: PlaceSource, hit: Boolean, errorM: Double): DayCounts {
    val h = if (hit) 1 else 0
    val e = errorM.toLong().coerceAtLeast(0)
    return when (source) {
        PlaceSource.OWN -> copy(hitOwn = hitOwn + h, nOwn = nOwn + 1, errOwn = errOwn + e)
        PlaceSource.APPLE -> copy(hitApple = hitApple + h, nApple = nApple + 1, errApple = errApple + e)
        PlaceSource.MIXED -> copy(hitMixed = hitMixed + h, nMixed = nMixed + 1, errMixed = errMixed + e)
    }
}

/** The log line's counts (D16): `loo 3+=41/52 2=9/14 zone=3/3 own=38/47 apple=7/11 mixed=5/8 err own=12 apple=40
 * mixed=20 contradictions=0 apple_contradictions=0` - the mean error per source in metres. */
fun countsLine(days: List<DayCounts>): String {
    fun mean(err: Long, n: Int) = if (n == 0) "-" else (err / n).toString()
    val nOwn = days.sumOf { it.nOwn }
    val nApple = days.sumOf { it.nApple }
    val nMixed = days.sumOf { it.nMixed }
    return "loo 3+=${days.sumOf { it.hit3 }}/${days.sumOf { it.n3 }} 2=${days.sumOf { it.hit2 }}/${days.sumOf { it.n2 }} " +
        "zone=${days.sumOf { it.hitZone }}/${days.sumOf { it.nZone }} " +
        "own=${days.sumOf { it.hitOwn }}/$nOwn apple=${days.sumOf { it.hitApple }}/$nApple mixed=${days.sumOf { it.hitMixed }}/$nMixed " +
        "err own=${mean(days.sumOf { it.errOwn }, nOwn)} apple=${mean(days.sumOf { it.errApple }, nApple)} " +
        "mixed=${mean(days.sumOf { it.errMixed }, nMixed)} contradictions=${days.sumOf { it.contradictions }} " +
        "apple_contradictions=${days.sumOf { it.appleContradictions }} cell_contradictions=${days.sumOf { it.cellContradictions }}"
}

/** D16: before a GPS fix ([gpsLat], [gpsLng]) teaches, the learned fix the same scan gave against the table as it was:
 * its class and whether the GPS fix lies inside its reported accuracy; `null` when there was none. */
fun leaveOneOut(learned: LearnedFix?, gpsLat: Double, gpsLng: Double): Pair<LooClass, Boolean>? {
    learned ?: return null
    val cls = if (learned.networks >= 3) LooClass.THREE else LooClass.TWO
    return cls to (distanceM(learned.lat, learned.lng, gpsLat, gpsLng) <= learned.accuracyM)
}

/** D15: a GPS fix more than [LEARNED_CONTRADICTION_M] from a learned fix of >= 3 networks taken within
 * [CONTRADICTION_WINDOW_MS] (elapsed). */
fun learnedContradiction(learned: LearnedFix?, gpsLat: Double, gpsLng: Double, gpsElapsedMs: Long): Boolean =
    learned != null && learned.networks >= 3 && abs(gpsElapsedMs - learned.elapsedMs) <= CONTRADICTION_WINDOW_MS &&
        distanceM(learned.lat, learned.lng, gpsLat, gpsLng) > LEARNED_CONTRADICTION_M

// --- D14's keep-the-better ---

/** D14: GPS wins at equal or better accuracy; a missing accuracy is the worst. */
fun gpsWins(learnedM: Double?, gpsM: Float?): Boolean =
    gpsM != null && gpsM.isFinite() && (learnedM == null || gpsM <= learnedM)

// --- Design 131: a Wi-Fi fix carries what confirmed it ---

/** What confirmed a Wi-Fi fix, sent as its `check` (absent: the Wi-Fi alone; design 131 §2). */
enum class FixCheck(val wire: String) {
    /** A satellite fix within [GNSS_CHECK_WINDOW_MS] lies within both accuracies of it. */
    GNSS("gnss"),

    /** The phone is on a network holding a zone link the fix agrees with (design 138's [linkCheck]). */
    LINK("link"),
    ;

    companion object {
        fun of(wire: String?): FixCheck? = entries.firstOrNull { it.wire == wire }
    }
}

/** The connected network's security as the link check reads it: WPA2 or WPA3 personal, an enterprise network, or
 * anything else (open, OWE, unknown) - which never confirms. */
enum class LinkSecurity {
    PSK,
    SAE,
    EAP,
    OTHER,
    ;

    fun linkClass(): LinkClass = when (this) {
        PSK, SAE -> LinkClass.PERSONAL
        EAP -> LinkClass.ENTERPRISE
        OTHER -> LinkClass.NONE
    }
}

/** What a link is bound to of the security (code QA H1): Vibb saves a WPA2 network with Android's WPA3 upgrade
 * (`joinSecurityType`), and a mesh node or a band may negotiate either - one class. */
enum class LinkClass(val code: Int) { NONE(0), PERSONAL(1), ENTERPRISE(2) }

/** A still vouch a Wi-Fi fix is compared with: a `gps` fix of teaching quality (<= 25 m, >= 5 satellites, not mock in a
 * release build) or a checked Wi-Fi fix - never a poor indoor satellite fix, never the Wi-Fi alone (code QA H2). */
fun stillVouchQualifies(provider: String?, accuracyM: Float?, satellites: Int?, check: String?, mock: Boolean, release: Boolean): Boolean =
    (check != null && (provider == PROVIDER_WIFI || provider == PROVIDER_APPLE)) ||
        teachQuality(TeachFix(0.0, 0.0, accuracyM, null, 0, provider, satellites, mock), release)

/** A satellite fix confirms a Wi-Fi fix within this much elapsed time of it ... */
const val GNSS_CHECK_WINDOW_MS = 120_000L

/** ... and when it is at least this accurate; the carried last satellite fix too ([LastGnss]). */
const val GNSS_CHECK_ACCURACY_M = 50.0

/** A satellite fix of teaching quality further than this (and three times both accuracies) from a Wi-Fi fix overrules
 * it ([gpsOverrules]). */
const val GPS_OVERRULES_MIN_M = 500.0

/** Faster than this from the last satellite fix is no journey at all ([jumpGate]). */
const val JUMP_IMPOSSIBLE_MPS = 60.0

/** Faster than this (a bike) a Wi-Fi fix doesn't stand alone - unless a satellite fix within
 * [JUMP_VEHICLE_WINDOW_MS] went faster (a vehicle). */
const val JUMP_MOVING_MPS = 8.0
const val JUMP_VEHICLE_WINDOW_MS = 15 * 60_000L

/** A result heard on another band than its own row's: one radio never changes band, so it is left out of the fix. */
fun otherBand(h: Heard, own: PlaceRow?): Boolean =
    own != null && own.kind == RowKind.WIFI && own.band != Band.NONE && h.band != Band.NONE && own.band != h.band

/** A result heard under another network name than its own row was taught with (neither hidden): left out of the fix,
 * not counted - a renamed router does this, and the next teach learns it again. Apple rows carry no name. */
fun otherName(h: Heard, own: PlaceRow?): Boolean =
    own != null && own.kind == RowKind.WIFI && h.network != h.device && own.network != own.device && h.network != own.network

/** The attempt disagreed by band ([otherBand]): two or more results of [view] heard on another band than their own
 * rows', or one whose row would have carried the fix (none without it, one with it). One alone is noise. */
fun bandDisagrees(view: ScanView, rows: List<PlaceRow>, nowMin: Int): Boolean {
    val table = rows.asSequence().filter { it.kind == RowKind.WIFI }.associateBy { it.key }
    val other = view.heard.count { it.kind == RowKind.WIFI && otherBand(it, table[it.key]) }
    return other >= 2 || (other == 1 && learnedFix(view, rows, nowMin) == null && learnedFix(view, rows, nowMin, checkBand = false) != null)
}

/** The connected network as a zone link knows it: the network key (the SSID's, or the device's for a hidden one), its
 * binding ([PlaceKeys.binding]), its security and the connected AP's key (an enterprise network's check). */
data class LinkConn(val network: String, val binding: String, val security: LinkSecurity, val apKey: String?)

/** [connected] as a link sees it - by the network's name; `null` when not connected, metered (a hotspot) or without
 * Android's id of the saved network (-1: no link, neither taught nor checked; code QA M1). */
fun linkConn(connected: Connected?, keys: PlaceKeys): LinkConn? {
    if (connected == null || !connected.unmetered || connected.networkId < 0) return null
    val bssid = connectedBssid(connected.bssid)
    val ssid = connected.ssid?.takeIf { it.isNotEmpty() }
    val network = when {
        ssid != null -> keys.network(ssid, "")
        bssid != null -> keys.device(bssid, null)
        else -> return null
    }
    return LinkConn(network, keys.binding(connected.security, connected.networkId), connected.security, bssid?.let(keys::ap))
}


private fun TeachFix.acc(): Double? = accuracyM?.takeIf { it.isFinite() && it >= 0f }?.toDouble()

/** The platform's claimed accuracy ([claim]) as the satellite check and the overrule read it (design 160 D4, D5). */
private fun TeachFix.claimAcc(): Double? = claim()?.takeIf { it.isFinite() && it >= 0f }?.toDouble()

/** Design 160 D-extra (the owner's log of 2026-12-14): a fix whose `satellites` extra is present but counts none - it
 * checks nothing. A fix without the extra at all (`null`) is as before. */
fun gnssZeroCounted(g: TeachFix): Boolean = g.satellites == 0

/** A satellite fix of teaching quality, its speed aside: `gps`, not mock in a release build, <= 25 m, >= 5 satellites. */
fun teachQuality(g: TeachFix, release: Boolean): Boolean =
    g.provider == "gps" && !(g.mock && release) && (g.acc() ?: Double.MAX_VALUE) <= TEACH_ACCURACY_MAX_M && (g.satellites ?: 0) >= TEACH_SATELLITES_MIN

/** The satellite check: a `gps` fix ([g]) claiming at most [GNSS_CHECK_ACCURACY_M], within [GNSS_CHECK_WINDOW_MS] of
 * the Wi-Fi fix by elapsed time, lies within both accuracies of it - its claim's (design 160 D4: a weak checker,
 * [gnssWeak], only within the Wi-Fi fix's own). A fix whose extras count no satellite checks nothing (D-extra,
 * [gnssZeroCounted]). */
fun gnssConfirms(g: TeachFix?, fix: LearnedFix, release: Boolean): Boolean {
    g ?: return false
    val claim = g.claimAcc() ?: return false
    if (g.provider != "gps" || (g.mock && release) || claim > GNSS_CHECK_ACCURACY_M || gnssZeroCounted(g)) return false
    if (abs(g.elapsedMs - fix.elapsedMs) > GNSS_CHECK_WINDOW_MS) return false
    val radius = if (gnssWeak(g.satellites, g.maxCn0) == true) fix.accuracyM else claim + fix.accuracyM
    return distanceM(g.lat, g.lng, fix.lat, fix.lng) <= radius
}

/** Design 160 D-extra: the index of the fix a stream checks a Wi-Fi fix with - the most accurate (145 code QA L1) of
 * those that may check ([gnssZeroCounted] never); `null` for none. */
fun checkerPick(fixes: List<TeachFix>): Int? =
    fixes.withIndex().filter { !gnssZeroCounted(it.value) }.minWithOrNull(byAccuracyOwnFirst)?.index

/** Design 160 (code QA L1): the most accurate (floored) first; on a tie a fix with its own count before one that took
 * its stream's sky ([TeachFix.sky]). */
private val byAccuracyOwnFirst: Comparator<IndexedValue<TeachFix>> = compareBy({ it.value.acc() ?: Double.MAX_VALUE }, { it.value.sky })

/** Good satellites overrule a far Wi-Fi fix: [g] - `gps`, not mock in a release build, claiming <= 25 m from
 * >= [GNSS_WEAK_SATELLITES] satellites of its own (design 160 D5: on the claim, C/N0 not read; never a borrowed sky,
 * code QA L1) - further than
 * `max(500 m, 3 x (accGps + accWifi))`, the floored accuracy. Any other pair is the usual choice ([gpsWins]) - indoor
 * satellite fixes that claim more than they hold never win. */
fun gpsOverrules(g: TeachFix, fix: LearnedFix, release: Boolean): Boolean {
    val claim = g.claimAcc() ?: return false
    if (g.provider != "gps" || (g.mock && release) || claim > TEACH_ACCURACY_MAX_M || g.sky || (g.satellites ?: 0) < GNSS_WEAK_SATELLITES) return false
    val acc = g.acc() ?: return false
    return distanceM(g.lat, g.lng, fix.lat, fix.lng) > maxOf(GPS_OVERRULES_MIN_M, 3 * (acc + fix.accuracyM))
}

/** Design 145 D1: a satellite fix that names its satellites (`satellites` >= 1 in its extras). Missing or 0 - the
 * Jelly's first fix of nearly every stream, the emulator's own GNSS - is no count. */
fun gpsCounted(g: TeachFix): Boolean = (g.satellites ?: 0) >= 1

/** Design 145 D2: a strong satellite fix - the teaching bar, its speed aside ([teachQuality]). */
fun gpsStrong(g: TeachFix, release: Boolean): Boolean = teachQuality(g, release)

/** Why the keep held a satellite fix back (design 145 D10's log). */
enum class Held(val wire: String) {
    /** Weak against a supported link fix (D3). */
    WEAK("weak"),

    /** No satellite count against a Wi-Fi fix (D1). */
    NOSAT("nosat"),
}

/** What the attempt keeps of a satellite fix and a Wi-Fi fix, the check the Wi-Fi fix carries, whether they
 * disagreed and why a satellite fix was held back. */
data class Keep(val wifi: Boolean, val check: FixCheck?, val disagreed: Boolean = false, val held: Held? = null)

/**
 * The better of [gps] and [fix] (TOGETHER, LOCATE): the satellites when they overrule (a disagreement); an uncounted
 * satellite fix never beats a Wi-Fi fix (design 145 D1); against a [supported] link fix only a strong one wins (D3);
 * else by accuracy ([gpsWins]). A Wi-Fi fix kept carries its [check], or the satellites' when they agree
 * ([gnssConfirms] on [gnss], the stream's most accurate fix). [supported]: the neighbours, the router left out, place
 * the fix inside the zone - read only with a `link` check. [extras] false (design 146's fallback, [extrasPresent]: the
 * phone's GPS names no satellites): D1 and D3 are off, the choice by accuracy.
 */
fun keepBetter(
    gps: TeachFix?,
    fix: LearnedFix,
    check: FixCheck?,
    release: Boolean,
    supported: Boolean = false,
    gnss: TeachFix? = gps,
    extras: Boolean = true,
): Keep {
    // Code QA L1: the `gnss` check reads the stream's most accurate fix ([gnss]), not the counted one D6 weighs.
    fun wifi(held: Held? = null) = Keep(true, check ?: FixCheck.GNSS.takeIf { gnssConfirms(gnss, fix, release) }, held = held)
    return when {
        gps == null -> Keep(true, check)
        gpsOverrules(gps, fix, release) -> Keep(false, null, disagreed = true)
        extras && !gpsCounted(gps) -> wifi(Held.NOSAT)
        extras && check == FixCheck.LINK && supported && !gpsStrong(gps, release) -> wifi(Held.WEAK)
        gpsWins(fix.accuracyM, gps.accuracyM) -> Keep(false, null)
        else -> wifi()
    }
}

/**
 * Design 145 D6: the index of the fix a GPS try hands the keep - the most accurate of [fixes]; with [preferCounted]
 * (a Wi-Fi fix in hand to weigh against) the most accurate counted one ([gpsCounted]) when there is one; with
 * [strongFirst] (against a supported link fix, the teaching fix's keep - code QA L2) the most accurate strong one
 * ([gpsStrong]) before that. `null` for none.
 */
fun streamPick(fixes: List<TeachFix>, preferCounted: Boolean, strongFirst: Boolean = false, release: Boolean = true): Int? {
    fun best(of: List<IndexedValue<TeachFix>>) = of.minWithOrNull(byAccuracyOwnFirst)?.index
    val all = fixes.withIndex().toList()
    return (if (strongFirst) best(all.filter { gpsStrong(it.value, release) }) else null)
        ?: (if (preferCounted || strongFirst) best(all.filter { gpsCounted(it.value) }) else null)
        ?: best(all)
}

/** Design 145 D9 (code QA M1): the keep held a satellite fix back or kept a Wi-Fi fix over one - only then is the
 * run's newest fix a last-known the fallback must skip. */
fun keepHeldGps(k: AttemptKeep, gpsCame: Boolean): Boolean =
    k.held != null || (gpsCame && (k.kept == Kept.WIFI || k.kept == Kept.RENEW))

/** Design 145 D8 (code QA M1): the teaching fix keeps its best fix when it is strong, or when the phone is on no linked
 * router - there is nothing then for a weak fix to beat, and a departure must still show. */
fun teachKeeps(strong: Boolean, onLinkedRouter: Boolean): Boolean = strong || !onLinkedRouter

/** The last satellite fix (claiming at most [GNSS_CHECK_ACCURACY_M]), kept across a reboot: its place, its claimed
 * accuracy (design 160 D4: the check and the jump gate read the claim), its signal, its time by elapsed realtime in its
 * boot and by the decisions' clock, and when a satellite fix last went faster than [JUMP_MOVING_MPS]. */
@Serializable
data class LastGnss(
    val lat: Double,
    val lng: Double,
    val accuracyM: Double,
    val speedMps: Float? = null,
    val trustedMs: Long,
    val elapsedMs: Long,
    val bootCount: Int,
    val fastTrustedMs: Long? = null,
    val fastElapsedMs: Long? = null,
    val fastBoot: Int = -1,
    /** Design 160 D4: the fix's signal, so the carried check judges a weak fix as the stream did (`null` unknown). */
    val satellites: Int? = null,
    val maxCn0: Int? = null,
)

/** [prev] after the satellite fix [g] (its time [trustedMs] on the decisions' clock, in boot [bootCount]): a `gps` fix,
 * not mock in a release build; its place, claim and signal when it claims at most [GNSS_CHECK_ACCURACY_M], is not
 * older than [prev] and counts satellites when its extras say (design 160 D-extra: a 0-satellite fix is never the
 * place), and its speed stamp when faster than [JUMP_MOVING_MPS]. */
fun lastGnssWith(prev: LastGnss?, g: TeachFix, trustedMs: Long, bootCount: Int, release: Boolean): LastGnss? {
    if (g.provider != "gps" || (g.mock && release)) return prev
    val older = prev != null && prev.bootCount == bootCount && g.elapsedMs < prev.elapsedMs
    val acc = g.claimAcc()
    val base = if (acc != null && acc <= GNSS_CHECK_ACCURACY_M && !older && !gnssZeroCounted(g)) {
        LastGnss(
            g.lat, g.lng, acc, g.speedMps, trustedMs, g.elapsedMs, bootCount, prev?.fastTrustedMs, prev?.fastElapsedMs, prev?.fastBoot ?: -1,
            g.satellites, g.maxCn0,
        )
    } else {
        prev ?: return null
    }
    val fast = g.speedMps?.let { it.isFinite() && it > JUMP_MOVING_MPS } == true
    return if (fast) base.copy(fastTrustedMs = trustedMs, fastElapsedMs = g.elapsedMs, fastBoot = bootCount) else base
}

/** A time's age now: by elapsed realtime in its own boot, else by the decisions' clock; `null` unknown. */
private fun ageMs(trustedMs: Long?, elapsedMs: Long?, boot: Int, nowTrustedMs: Long, nowElapsedMs: Long, nowBoot: Int): Long? = when {
    elapsedMs != null && boot >= 0 && boot == nowBoot -> nowElapsedMs - elapsedMs
    trustedMs != null -> nowTrustedMs - trustedMs
    else -> null
}

/** What the jump from the last satellite fix says. */
enum class Jump {
    /** Nothing: a speed a walk, a bike or (after a fast satellite fix) a vehicle explains. */
    NONE,

    /** Faster than the movement bound: the fix doesn't stand alone, GPS runs. Not counted - a bus ride with no
     * satellites looks like this. */
    FAST,

    /** Faster than [JUMP_IMPOSSIBLE_MPS]: refused and counted. */
    IMPOSSIBLE,
}

/**
 * The jump gate from the last satellite fix [last]: `v = (d - accGps - accWifi) / dt`, `dt` by elapsed realtime in the
 * same boot, else by the decisions' clock ([nowTrustedMs]); over [JUMP_IMPOSSIBLE_MPS] impossible, over the movement
 * bound ([JUMP_MOVING_MPS], [JUMP_IMPOSSIBLE_MPS] while a satellite fix went faster within [JUMP_VEHICLE_WINDOW_MS])
 * fast. No satellite fix: nothing.
 */
fun jumpGate(fix: LearnedFix, last: LastGnss?, nowTrustedMs: Long, nowElapsedMs: Long, nowBoot: Int): Jump {
    last ?: return Jump.NONE
    val dtMs = if (last.bootCount == nowBoot) fix.elapsedMs - last.elapsedMs else nowTrustedMs - (nowElapsedMs - fix.elapsedMs) - last.trustedMs
    // The Wi-Fi fix older than the satellite fix (its results heard before it): no jump to judge.
    if (dtMs < 0) return Jump.NONE
    val d = distanceM(last.lat, last.lng, fix.lat, fix.lng) - last.accuracyM - fix.accuracyM
    if (d <= 0) return Jump.NONE
    val v = d / (maxOf(dtMs, 1_000L) / 1000.0)
    if (v > JUMP_IMPOSSIBLE_MPS) return Jump.IMPOSSIBLE
    val fastAge = ageMs(last.fastTrustedMs, last.fastElapsedMs, last.fastBoot, nowTrustedMs, nowElapsedMs, nowBoot)
    val bound = if (fastAge != null && fastAge in 0..JUMP_VEHICLE_WINDOW_MS) JUMP_IMPOSSIBLE_MPS else JUMP_MOVING_MPS
    return if (v > bound) Jump.FAST else Jump.NONE
}

/** What becomes of a Wi-Fi fix before GPS has a say. */
enum class WifiStep {
    /** Reported as it is. */
    USE,

    /** An Apple fix within the still vouch: the vouch re-sent with `still: true` (design 125 A9). */
    RENEW,

    /** It doesn't stand alone: GPS runs, and the fix is reported unchecked only when GPS gives nothing. */
    GPS,

    /** Not reported; GPS runs. */
    REFUSE,
}

data class WifiVerdict(val step: WifiStep, val disagreed: Boolean = false)

/**
 * A Wi-Fi [fix] with its [check] before GPS: a `link`-checked fix stands (and, fresh, becomes the next vouch). An
 * impossible jump from the last satellite fix ([jumpGate]) refuses any other (counted); a `gnss`-checked one stands.
 * While the phone is still (`STILL`) with a [vouch] ([stillVouchQualifies]: satellites of teaching quality or a checked
 * fix) an unchecked fix within `accOld + accNew` of it is used (an Apple one renews it), one outside is refused
 * (counted). An unchecked fix runs GPS while still (`STILL` without a vouch, `STILL_SINCE_TRY`) and after a jump over
 * the movement bound; otherwise it is used.
 */
fun wifiVerdict(fix: LearnedFix, check: FixCheck?, motion: com.kidslauncher.mdm.zones.Motion, vouch: Vouched?, jump: Jump): WifiVerdict {
    val still = motion == com.kidslauncher.mdm.zones.Motion.STILL
    return when {
        check == FixCheck.LINK -> WifiVerdict(WifiStep.USE)
        jump == Jump.IMPOSSIBLE -> WifiVerdict(WifiStep.REFUSE, disagreed = true)
        check != null -> WifiVerdict(WifiStep.USE)
        still && vouch != null ->
            if (distanceM(fix.lat, fix.lng, vouch.lat, vouch.lng) <= vouch.accuracyM + fix.accuracyM) {
                WifiVerdict(if (fix.source == PlaceSource.OWN) WifiStep.USE else WifiStep.RENEW)
            } else {
                WifiVerdict(WifiStep.REFUSE, disagreed = true)
            }
        still || motion == com.kidslauncher.mdm.zones.Motion.STILL_SINCE_TRY -> WifiVerdict(WifiStep.GPS)
        jump == Jump.FAST -> WifiVerdict(WifiStep.GPS)
        else -> WifiVerdict(WifiStep.USE)
    }
}

/** Code QA M1: the first teach after a boot ([boot] other than [lastBoot]) may rebind a zone link when the saved
 * networks' count is the last boot's and exactly one saved network has the connected name ([named]). */
fun rebindAllowed(lastBoot: Int?, lastCount: Int?, boot: Int, count: Int, named: Int): Boolean =
    lastBoot != null && lastBoot != boot && lastCount == count && named == 1

/**
 * [rebindAllowed]'s count and named from `getConfiguredNetworks` as `(name, network id)` pairs: saved networks, not
 * entries. Android lists a network once per security type it holds (the 131 gate on Android 14, 2026-11-25: a WPA2
 * network saved with Android's WPA3 upgrade came twice, `wpa2-psk` and `wpa3-sae^` under one id, and so never
 * rebound), so both count distinct ids.
 */
fun savedNetworkCounts(configs: List<Pair<String?, Int>>, ssid: String): Pair<Int, Int> =
    configs.map { it.second }.distinct().size to configs.filter { it.first == ssid }.map { it.second }.distinct().size

/** What an attempt keeps after the judging ([attemptKeep]). */
enum class Kept { WIFI, GPS, RENEW, NONE }

data class AttemptKeep(val kept: Kept, val check: FixCheck? = null, val disagreed: Boolean = false, val held: Held? = null)

/** Whether [plan] runs GPS after a Wi-Fi fix's [step] (`null`: no Wi-Fi fix): LEARNED_FIRST not when the fix is used
 * or renews; every other plan always. */
fun runsGps(plan: AttemptPlan, step: WifiStep?): Boolean =
    plan != AttemptPlan.LEARNED_FIRST || (step != WifiStep.USE && step != WifiStep.RENEW)

/**
 * The order after the judging, for every plan: GPS_FIRST keeps GPS when it came - unless the Wi-Fi fix is a [supported]
 * link fix or the GPS fix is uncounted, which go through [keepBetter] (design 145 D5) - else the Wi-Fi fix (one that
 * needed GPS unchecked, a refused one nothing); LEARNED_FIRST a used or renewing fix as it is ([runsGps]: no GPS ran);
 * otherwise a refused fix leaves GPS, and [keepBetter] decides - the satellites far off overrule (a disagreement), an
 * uncounted or (against a supported link) weak fix is held back, a kept Wi-Fi fix takes the satellites' check, an
 * Apple fix within the still vouch renews it. [extras] false: as [keepBetter], and GPS_FIRST keeps GPS when it came.
 */
fun attemptKeep(
    plan: AttemptPlan,
    step: WifiStep?,
    fix: LearnedFix?,
    check: FixCheck?,
    gps: TeachFix?,
    release: Boolean,
    supported: Boolean = false,
    gnss: TeachFix? = gps,
    extras: Boolean = true,
): AttemptKeep {
    if (fix == null || step == null) return AttemptKeep(if (gps != null) Kept.GPS else Kept.NONE)
    fun better(): AttemptKeep {
        val k = keepBetter(gps, fix, check, release, supported, gnss, extras)
        if (!k.wifi) return AttemptKeep(Kept.GPS, disagreed = k.disagreed)
        return AttemptKeep(if (step == WifiStep.RENEW) Kept.RENEW else Kept.WIFI, k.check, held = k.held)
    }
    if (plan == AttemptPlan.GPS_FIRST) {
        val weighs = gps != null && step != WifiStep.REFUSE && extras && ((check == FixCheck.LINK && supported) || !gpsCounted(gps))
        return when {
            weighs -> better()
            gps != null -> AttemptKeep(Kept.GPS)
            step == WifiStep.REFUSE -> AttemptKeep(Kept.NONE)
            step == WifiStep.RENEW -> AttemptKeep(Kept.RENEW)
            else -> AttemptKeep(Kept.WIFI, check)
        }
    }
    if (!runsGps(plan, step)) return if (step == WifiStep.RENEW) AttemptKeep(Kept.RENEW) else AttemptKeep(Kept.WIFI, check)
    if (step == WifiStep.REFUSE) return AttemptKeep(if (gps != null) Kept.GPS else Kept.NONE)
    return better()
}

/** A Wi-Fi fix stamps the fresh fix (and so stops the next heartbeat's GPS) only when fresh and checked. */
fun wifiFresh(fix: LearnedFix, check: FixCheck?): Boolean = fix.fresh && check != null

/** Locate's short stop: a link-checked Wi-Fi fix within [LOCATE_SHORT_ACCURACY_M]; anything else runs GPS longer. */
fun locateStopsShort(fix: LearnedFix?, check: FixCheck?): Boolean =
    fix != null && check == FixCheck.LINK && fix.accuracyM <= LOCATE_SHORT_ACCURACY_M

/** One attempt's disagreements: however many of its rules saw one, the counter rises once. */
class Disagreement {
    @Volatile var seen = false
        private set

    fun mark() {
        seen = true
    }

    /** The counter's rise for this attempt: 0 or 1. */
    fun rise(): Long = if (seen) 1L else 0L
}

// --- D18: the store's format ---

private val MAGIC = "VWP".toByteArray(Charsets.US_ASCII)
const val TABLE_VERSION = 1
private const val ROW_BYTES = 1 + 12 + 8 + 8 + 1 + 4 + 4 + 4 + 4 + 2 + 2 + 4 + 4 + 4 + 1 + 4 + 4

/** D18: magic `VWP`, a version byte, the row count, then fixed-width rows (positions as 1e-7 degree ints, times in
 * minutes). Sealed whole by the caller. */
fun encodeTable(rows: List<PlaceRow>): ByteArray {
    val buf = ByteBuffer.allocate(MAGIC.size + 1 + 4 + rows.size * ROW_BYTES)
    buf.put(MAGIC).put(TABLE_VERSION.toByte()).putInt(rows.size)
    for (r in rows) {
        buf.put(r.kind.code.toByte()).put(r.key.hexBytes(12)).put(r.device.hexBytes(8)).put(r.network.hexBytes(8))
        buf.put(r.band.code.toByte())
        buf.putInt(Math.round(r.lat * 1e7).toInt()).putInt(Math.round(r.lng * 1e7).toInt())
        buf.putFloat(r.weight).putFloat(r.rangeM)
        buf.putShort(r.occasions.coerceIn(0, 65535).toShort()).putShort(r.days.coerceIn(0, 65535).toShort())
        buf.putInt(r.lastDay).putInt(r.lastTeachMin).putInt(r.lastSeenMin)
        buf.put(r.moves.coerceIn(0, 255).toByte()).putInt(r.lastMoveMin).putInt(r.blockedUntilMin)
    }
    return buf.array()
}

/** The rows, or `null` for another magic, another version (the no-compat rule: dropped) or a wrong length. */
fun decodeTable(bytes: ByteArray): List<PlaceRow>? {
    if (bytes.size < MAGIC.size + 5 || !bytes.copyOf(MAGIC.size).contentEquals(MAGIC)) return null
    val buf = ByteBuffer.wrap(bytes, MAGIC.size, bytes.size - MAGIC.size)
    if (buf.get().toInt() != TABLE_VERSION) return null
    val count = buf.int
    if (count < 0 || buf.remaining().toLong() != count.toLong() * ROW_BYTES) return null
    fun hex(n: Int) = ByteArray(n).also { buf.get(it) }.toHex()
    return List(count) {
        val kind = RowKind.of(buf.get().toInt()) ?: return null
        val key = hex(12)
        val device = hex(8)
        val network = hex(8)
        PlaceRow(
            kind = kind,
            key = key,
            // Design 131: a link row's device field holds the saved network's binding.
            device = if (kind == RowKind.APPLE || kind == RowKind.APPLE_CELL) "" else device,
            network = if (kind == RowKind.APPLE || kind == RowKind.APPLE_CELL) "" else network,
            band = Band.of(buf.get().toInt()),
            lat = buf.int / 1e7,
            lng = buf.int / 1e7,
            weight = buf.float,
            rangeM = buf.float,
            occasions = buf.short.toInt() and 0xffff,
            days = buf.short.toInt() and 0xffff,
            lastDay = buf.int,
            lastTeachMin = buf.int,
            lastSeenMin = buf.int,
            moves = buf.get().toInt() and 0xff,
            lastMoveMin = buf.int,
            blockedUntilMin = buf.int,
        )
    }
}
