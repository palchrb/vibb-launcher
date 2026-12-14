package com.kidslauncher.mdm.places

import com.kidslauncher.mdm.server.dto.PolicyZone
import com.kidslauncher.mdm.zones.distanceM
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/*
 * Design 146's build (`docs/design/146-location-plausibility.md` §6, §3 D4, "Build rev"): every attempt's GPS fix
 * measured against every Wi-Fi fix it had, the connected router's contradiction counted, the extras fallback, and 145's
 * keep for the passive feed - pure, no Android imports, tested in GpsVsTest. Nothing here is sent; the ring holds no
 * coordinate, key or name (the positions a pending pair is judged by stay in memory, [VsPending]).
 */

// --- The extras fallback (§3, QA M4) ---

/** This many GPS streams in a row in which no fix carried the `satellites` extra at all: the phone's GPS gives no
 * satellite extras, so 145's satellite rules (D1, D3) switch off and the keep goes by accuracy, until a fix carries it.
 * A fix with `satellites=0` carries it (the Jelly's first fix of nearly every stream, code QA H1): never counted. */
const val UNCOUNTED_STREAMS_OFF = 20

/** Whether any of a stream's [fixes] carried the `satellites` extra, 0 included ([TeachFix.satellites] non-null). */
fun extrasSeen(fixes: List<TeachFix>): Boolean = fixes.any { it.satellites != null }

/** The streams-in-a-row count after one more stream of [fixes] fixes ([seen]: [extrasSeen]). A stream with no fix says
 * nothing. */
fun uncountedAfter(n: Int, fixes: Int, seen: Boolean): Int = when {
    fixes == 0 -> n
    seen -> 0
    else -> minOf(n + 1, Int.MAX_VALUE - 1)
}

/** The phone's GPS gives satellite extras: fewer than [UNCOUNTED_STREAMS_OFF] streams in a row without one. */
fun extrasPresent(uncountedStreams: Int): Boolean = uncountedStreams < UNCOUNTED_STREAMS_OFF

// --- D4: the connected router's zone against the Wi-Fi fix, counted only ---

/** D4: the Wi-Fi [fix] lies surely outside (its centre further than its accuracy past the edge) every zone the
 * connected router holds a link to ([linked]; code QA L4: overlapping zones count once, and only outside them all). A
 * single-router fix is the router's own and never counts. */
fun routerDisagrees(fix: LearnedFix, linked: List<PolicyZone>): Boolean =
    !fix.router && linked.isNotEmpty() && linked.all { distanceM(fix.lat, fix.lng, it.latitude, it.longitude) - fix.accuracyM > it.radiusM }

// --- 145's keep for the passive feed (the owner's Jelly, 2026-12-01) ---

/** Whether the connected router holds a link to a zone the reported fix's centre lies in: yes, no, or the connection
 * (or the table's keys) couldn't be read now. */
enum class RouterHolds { YES, NO, UNREADABLE }

/** The reported (cached) fix [q] as 145's keep weighs it: a Wi-Fi fix (`vibb_wifi`, `vibb_apple`) with a `link` check
 * and an accuracy, its persisted D3 support as [LearnedFix.neighbours]; `null` for any other. */
fun reportedLink(q: com.kidslauncher.mdm.zones.QueuedFix?): LearnedFix? {
    if (q == null || q.check != FixCheck.LINK.wire || q.provider !in PRINT_WIFI_PROVIDERS) return null
    val acc = q.accuracy?.toDouble() ?: return null
    return LearnedFix(q.latitude, q.longitude, acc, 0, q.elapsedMs ?: 0L, false, emptySet(), q.provider ?: PROVIDER_WIFI, neighbours = q.supported)
}

/**
 * A satellite fix [g] no attempt of ours weighed - the passive feed's, the kept slot's, the last-known fallback's -
 * against the reported fix. Where the connected router holds the reported fix's zone ([holds] YES): against a reported
 * link fix ([link], [reportedLink]) 145's own [keepBetter] with its persisted support; against any other reported fix
 * (code QA M1: a weak GPS fix reported on arrival) at least D1 - an uncounted fix is never kept. The connection
 * unreadable (code QA L1): against a link fix D1 still holds (fail closed). Off the router, as before. [extras] the
 * fallback above. The reason (`nosat`, `weak`, `accuracy`), or `null`: kept as before.
 */
fun passiveRefusal(g: TeachFix, link: LearnedFix?, holds: RouterHolds, extras: Boolean, release: Boolean): String? {
    if (g.provider != "gps") return null
    val nosat = Held.NOSAT.wire.takeIf { extras && !gpsCounted(g) }
    return when {
        holds == RouterHolds.NO -> null
        holds == RouterHolds.UNREADABLE -> if (link != null) nosat else null
        link == null -> nosat
        else -> keepBetter(g, link, FixCheck.LINK, release, link.neighbours, extras = extras).let { k -> if (k.wifi) k.held?.wire ?: "accuracy" else null }
    }
}

// --- §6: the data step ---

/** The plan a pair was taken in: an attempt's four ([AttemptPlan], the same order) and design 160 D6's teaching run. */
enum class VsPlan {
    TOGETHER,
    LEARNED_FIRST,
    GPS_FIRST,
    LOCATE,
    TEACH,
    ;

    companion object {
        fun of(plan: AttemptPlan): VsPlan = valueOf(plan.name)
    }
}

/** A Wi-Fi fix's class in a pair. */
enum class VsClass(val code: Int, val wire: String) {
    LINK(1, "link"),
    ROUTER(2, "router"),
    OWN(3, "own"),
    APPLE(4, "apple"),
    ;

    companion object {
        fun of(code: Int): VsClass = entries.first { it.code == code }
    }
}

/** A link fix's rest (design 138 D8), a router fix's neighbours (`fix`), an unchecked fix's `gnss` check; [NONE]
 * nothing to say. */
enum class VsRest(val code: Int, val wire: String?) {
    NONE(0, null),
    FIX(1, "fix"),
    ONE(2, "one"),
    NOTHING(3, "nothing"),
    NOFIX(4, "nofix"),
    UNKNOWN(5, "unknown"),
    GNSS(6, "gnss"),
    ;

    companion object {
        fun of(code: Int): VsRest = entries.first { it.code == code }
    }
}

/** What the next fresh fix said of a pair: it lay within both accuracies of the GPS fix, the Wi-Fi fix, both or
 * neither; unjudged after a fire, a boot, a day or a coarse fix; pending until then. */
enum class VsOutcome(val code: Int, val wire: String) {
    PENDING(0, "pending"),
    GPS(1, "gps"),
    WIFI(2, "wifi"),
    BOTH(3, "both"),
    NEITHER(4, "neither"),
    UNJUDGED(5, "unjudged"),
    ;

    companion object {
        fun of(code: Int): VsOutcome = entries.first { it.code == code }
    }
}

/**
 * One pair of the ring: the attempt's weighed GPS fix (satellites, max C/N0, claimed accuracy; -1 none) against one of
 * its Wi-Fi fixes (class, rest, networks, claimed accuracy), their distance in tens of metres, whether the GPS fix lies
 * outside both accuracies (its claim's), the plan, whether design 160 floored the GPS fix ([floored]), and what the next
 * fresh fix said ([byGps]: that fix was a satellite fix). When it was: wall minutes, elapsed seconds and the boot.
 * [seq] ties a pending pair to its positions in memory.
 */
data class VsPair(
    val seq: Int,
    val atMin: Int,
    val atElapsedS: Int,
    val boot: Int,
    val satellites: Int,
    val maxCn0: Int,
    val gpsAccuracyM: Int,
    val wifiAccuracyM: Int,
    val distance10: Int,
    val cls: VsClass,
    val rest: VsRest,
    val networks: Int,
    val outside: Boolean,
    val plan: VsPlan,
    val outcome: VsOutcome = VsOutcome.PENDING,
    val byGps: Boolean = false,
    val floored: Boolean = false,
)

/** A pending pair's positions - memory only, never stored: the next fresh fix is measured against them. */
data class VsPending(val seq: Int, val askId: Int, val gpsLat: Double, val gpsLng: Double, val gpsAccuracyM: Double, val wifiLat: Double, val wifiLng: Double, val wifiAccuracyM: Double)

/** When a pair was taken. */
data class VsAt(val atMin: Int, val atElapsedMs: Long, val boot: Int)

/** [fix]'s class and rest as a pair names them: the router's own fix (its neighbours' fix inside: `fix`), a link fix
 * with its rest ([linkRest], `unknown` without one), else its source with a `gnss` check. */
fun vsClassOf(fix: LearnedFix, check: FixCheck?, linkRest: VsRest?): Pair<VsClass, VsRest> = when {
    fix.router -> VsClass.ROUTER to (if (fix.neighbours) VsRest.FIX else VsRest.NONE)
    check == FixCheck.LINK -> VsClass.LINK to (linkRest ?: VsRest.UNKNOWN)
    else -> (if (fix.provider == PROVIDER_APPLE) VsClass.APPLE else VsClass.OWN) to (if (check == FixCheck.GNSS) VsRest.GNSS else VsRest.NONE)
}

/** The pair of the weighed GPS fix [g] (its [maxCn0], `null` none) and one Wi-Fi [fix] of the attempt, with the
 * pending positions under [seq] for the attempt [askId]. Design 160 (QA L4): the GPS side on its claim ([claim]), so old
 * and new rows compare; [VsPair.floored] when its accuracy was floored. */
fun vsPair(seq: Int, askId: Int, g: TeachFix, maxCn0: Int?, fix: LearnedFix, check: FixCheck?, linkRest: VsRest?, plan: VsPlan, at: VsAt): Pair<VsPair, VsPending> {
    val gAcc = g.claim()?.takeIf { it.isFinite() && it >= 0f }?.toDouble()
    val floored = gAcc != null && g.accuracyM?.let { it.isFinite() && it > gAcc } == true
    val d = distanceM(g.lat, g.lng, fix.lat, fix.lng)
    val (cls, rest) = vsClassOf(fix, check, linkRest)
    val pair = VsPair(
        seq, at.atMin, (at.atElapsedMs / 1000).toInt(), at.boot,
        satellites = g.satellites ?: -1,
        maxCn0 = maxCn0 ?: -1,
        gpsAccuracyM = gAcc?.toInt() ?: -1,
        wifiAccuracyM = fix.accuracyM.toInt(),
        distance10 = Math.round(d / 10).toInt(),
        cls = cls,
        rest = rest,
        networks = fix.networks,
        outside = d > (gAcc ?: 0.0) + fix.accuracyM,
        plan = plan,
        floored = floored,
    )
    return pair to VsPending(seq, askId, g.lat, g.lng, gAcc ?: 0.0, fix.lat, fix.lng, fix.accuracyM)
}

/** A pair's token in the log and the dump: `link/fix/n3:d170x` (`x`: outside both accuracies). */
fun vsToken(p: VsPair): String =
    p.cls.wire + (p.rest.wire?.let { "/$it" } ?: "") + "/n${p.networks}:d${p.distance10 * 10}" + if (p.outside) "x" else ""

/** The `gps vs=` line's value: every pair of one attempt. */
fun vsText(pairs: List<VsPair>): String = pairs.joinToString(",", transform = ::vsToken)

/** The next fresh fix (its position never stored): accuracy, when, its boot, the motion gate's last fire or mark, and
 * whether it is a satellite fix. */
data class VsNext(val lat: Double, val lng: Double, val accuracyM: Float, val atMin: Int, val boot: Int, val movedAtElapsedMs: Long, val gps: Boolean)

/** [p] judged by [next] with its positions [pos] (design 134 D11's rule: unjudged after a fire or a boot, past
 * [OUTCOME_WAIT_MIN], with no positions or a fix coarser than [OUTCOME_ACCURACY_MAX_M]); within both accuracies of
 * each side. */
fun vsJudged(p: VsPair, pos: VsPending?, next: VsNext): VsPair {
    if (p.outcome != VsOutcome.PENDING) return p
    val usable = pos != null && next.accuracyM.isFinite() && next.accuracyM <= OUTCOME_ACCURACY_MAX_M &&
        next.boot == p.boot && next.movedAtElapsedMs <= p.atElapsedS * 1000L && next.atMin - p.atMin <= OUTCOME_WAIT_MIN
    if (!usable) return p.copy(outcome = VsOutcome.UNJUDGED, byGps = next.gps)
    val gps = distanceM(next.lat, next.lng, pos.gpsLat, pos.gpsLng) <= next.accuracyM + pos.gpsAccuracyM
    val wifi = distanceM(next.lat, next.lng, pos.wifiLat, pos.wifiLng) <= next.accuracyM + pos.wifiAccuracyM
    val outcome = when {
        gps && wifi -> VsOutcome.BOTH
        gps -> VsOutcome.GPS
        wifi -> VsOutcome.WIFI
        else -> VsOutcome.NEITHER
    }
    return p.copy(outcome = outcome, byGps = next.gps)
}

/** The ring: the pairs, oldest first, and the next pair's number. */
data class VsRing(val pairs: List<VsPair> = emptyList(), val nextSeq: Int = 0)

/** Pairs older than [RING_KEEP_MIN] go; a pending one past [OUTCOME_WAIT_MIN] is unjudged. */
fun vsRingAged(ring: VsRing, nowMin: Int): VsRing = ring.copy(
    pairs = ring.pairs.filter { nowMin - it.atMin <= RING_KEEP_MIN }.map {
        if (it.outcome == VsOutcome.PENDING && nowMin - it.atMin > OUTCOME_WAIT_MIN) it.copy(outcome = VsOutcome.UNJUDGED) else it
    },
)

/** [added] recorded - the ring aged, the newest [RING_MAX] kept. */
fun vsRingWith(ring: VsRing, added: List<VsPair>, nowMin: Int): VsRing =
    vsRingAged(ring, nowMin).let { r -> r.copy(pairs = (r.pairs + added).takeLast(RING_MAX), nextSeq = maxOf(r.nextSeq, (added.maxOfOrNull { it.seq } ?: -1) + 1)) }

/** The fresh fix [next] of the attempt [askId] judges every pending pair of an earlier attempt ([pending] by [VsPending.seq]);
 * the positions still waiting (this attempt's own) come back with the ring. */
fun vsRingAfterFix(ring: VsRing, pending: List<VsPending>, next: VsNext, askId: Int): Pair<VsRing, List<VsPending>> {
    val due = pending.filter { it.askId < askId }.associateBy { it.seq }
    val aged = vsRingAged(ring, next.atMin)
    val judged = aged.copy(pairs = aged.pairs.map { p -> if (p.outcome == VsOutcome.PENDING && (p.seq in due || pending.none { it.seq == p.seq })) vsJudged(p, due[p.seq], next) else p })
    return judged to pending.filter { it.askId >= askId }
}

// --- The sealed ring's format (as design 134's, P1) ---

const val VS_FORMAT_VERSION = 1
private val VS_MAGIC = "VGV".toByteArray(Charsets.US_ASCII)

/** The ring (32 bytes a pair, ~16 KB at 500). */
fun encodeVsRing(r: VsRing): ByteArray {
    val out = ByteArrayOutputStream()
    DataOutputStream(out).use { o ->
        o.write(VS_MAGIC)
        o.writeByte(VS_FORMAT_VERSION)
        o.writeInt(r.nextSeq)
        o.writeShort(r.pairs.size)
        for (p in r.pairs) {
            o.writeInt(p.seq)
            o.writeInt(p.atMin)
            o.writeInt(p.atElapsedS)
            o.writeInt(p.boot)
            o.writeByte(p.satellites.coerceIn(-1, 254) + 1)
            o.writeByte(p.maxCn0.coerceIn(-1, 254) + 1)
            o.writeShort(p.gpsAccuracyM.coerceIn(-1, Short.MAX_VALUE.toInt()))
            o.writeShort(p.wifiAccuracyM.coerceIn(0, Short.MAX_VALUE.toInt()))
            o.writeInt(p.distance10)
            o.writeByte(p.cls.code)
            o.writeByte(p.rest.code)
            o.writeByte(p.networks.coerceIn(0, 255))
            o.writeByte((if (p.outside) 1 else 0) or (if (p.byGps) 2 else 0) or (if (p.floored) 4 else 0))
            o.writeByte(p.plan.ordinal)
            o.writeByte(p.outcome.code)
        }
    }
    return out.toByteArray()
}

/** Another magic or version, or a broken file: `null` (dropped - the no-compat rule). */
fun decodeVsRing(bytes: ByteArray): VsRing? = try {
    DataInputStream(bytes.inputStream()).use { i ->
        val head = ByteArray(VS_MAGIC.size).also { i.readFully(it) }
        if (!head.contentEquals(VS_MAGIC) || i.readUnsignedByte() != VS_FORMAT_VERSION) return@use null
        val next = i.readInt()
        val pairs = List(i.readUnsignedShort()) {
            val seq = i.readInt()
            val atMin = i.readInt()
            val atElapsedS = i.readInt()
            val boot = i.readInt()
            val sats = i.readUnsignedByte() - 1
            val cn0 = i.readUnsignedByte() - 1
            val gAcc = i.readShort().toInt()
            val wAcc = i.readShort().toInt()
            val d10 = i.readInt()
            val cls = VsClass.of(i.readUnsignedByte())
            val rest = VsRest.of(i.readUnsignedByte())
            val networks = i.readUnsignedByte()
            val flags = i.readUnsignedByte()
            val plan = VsPlan.entries[i.readUnsignedByte()]
            VsPair(seq, atMin, atElapsedS, boot, sats, cn0, gAcc, wAcc, d10, cls, rest, networks, flags and 1 != 0, plan, VsOutcome.of(i.readUnsignedByte()), flags and 2 != 0, flags and 4 != 0)
        }
        VsRing(pairs, next)
    }
} catch (e: IOException) {
    null
} catch (e: RuntimeException) {
    null
}

// --- The dump (counts, classes, rounded distances and times only) ---

/** The counters kept beside the ring (plain prefs; counts only): D4's, the extras fallback's (since the epoch day the
 * extras went missing, -1 present), the passive feed's refusals and design 160's `gnss` checks by a weak fix. */
data class VsCounts(val routerDisagreed: Int = 0, val uncountedStreams: Int = 0, val extrasAbsentSinceDay: Int = -1, val passiveHeld: Int = 0, val gnssByWeak: Int = 0)

/** A pair as the dump's ring says it, without its time (`f`: the GPS fix was floored, design 160). */
fun vsPairText(p: VsPair): String {
    fun n(v: Int) = if (v < 0) "-" else v.toString()
    return "plan=${p.plan.name.lowercase()} sig=${n(p.satellites)}/${n(p.maxCn0)}@${n(p.gpsAccuracyM)}${if (p.floored) "f" else ""} wifi=${p.wifiAccuracyM} ${vsToken(p)} -> " +
        p.outcome.wire + if (p.outcome != VsOutcome.PENDING && p.outcome != VsOutcome.UNJUDGED) (if (p.byGps) " by=gps" else " by=wifi") else ""
}

/** The `gps-vs` dump: the counters, the pairs by class (outside of all) and by outcome, then the ring, newest first. */
fun vsDumpLines(counts: VsCounts, ring: VsRing, nowMin: Int): List<String> {
    val out = mutableListOf<String>()
    val extras = if (extrasPresent(counts.uncountedStreams)) "present" else "absent since=" + java.time.LocalDate.ofEpochDay(counts.extrasAbsentSinceDay.toLong())
    out += "gps-vs (design 146): extras=$extras uncounted_streams=${counts.uncountedStreams} router_disagreed=${counts.routerDisagreed} passive_held=${counts.passiveHeld} gnss_by_weak=${counts.gnssByWeak}"
    val pairs = vsRingAged(ring, nowMin).pairs
    out += "pairs=${pairs.size} outside " + VsClass.entries.joinToString(" ") { c -> "${c.wire}=${pairs.count { it.cls == c && it.outside }}/${pairs.count { it.cls == c }}" }
    out += "next " + VsOutcome.entries.joinToString(" ") { o -> "${o.wire}=${pairs.count { it.outcome == o }}" }
    out += "ring (newest first, ${pairs.size} of $RING_MAX):"
    for (p in pairs.asReversed()) out += "${java.time.Instant.ofEpochSecond(p.atMin * 60L)} ${vsPairText(p)}"
    return out
}
