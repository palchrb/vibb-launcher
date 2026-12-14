package me.vibb.music.logic

import me.vibb.music.bridge.JwtResult
import me.vibb.music.model.Entry
import me.vibb.music.model.PlayItem
import me.vibb.music.model.Source
import me.vibb.music.sonos.normUri
import me.vibb.music.sonos.pyUnquote
import me.vibb.music.storytel.Mint

/*
 * Storytel's rules on the phone, ported from palchrb/vibb `pi/vibb/storytel.py` (`TARGET_RE`,
 * `is_storytel`, `parse_target`, `series_target`, `book_target`, `sync`'s keep and download order,
 * `DISK_FLOOR`), `pi/vibb/content.py` (`expand_entries`, `cache_key_for`) and `pi/daemon.py`
 * (`_sonos_known_duration`, the adopt's `consumableId` match; MIT License, Copyright (c) 2026
 * palchrb), reimplemented in Kotlin under the GPL-3.0 (or later) - see NOTICE.md. Design 26b §3,
 * §4.3, §4.5, §5.3, §5.4, §5.7. Pure; StorytelRulesTest.
 *
 * A Storytel book is listed with `url: null` (a signed URL expires, so it is never listed): it is
 * minted per download attempt, per Sonos play and, on the phone, at each open of a stream (design 158
 * D20: the copy first, else a stream). Its marker `storytel:book:<cid>` stands in for the URL wherever
 * one would be stored.
 */

/** `TARGET_RE`. */
private val TARGET = Regex("^storytel:(series|book):([A-Za-z0-9_-]+)$")

enum class StorytelKind { SERIES, BOOK }

/** A parsed Storytel target: a series or one standalone book, by Storytel's id. */
data class StorytelTarget(val kind: StorytelKind, val id: String)

/** `is_storytel`: anything Storytel-shaped, valid or not. */
fun isStorytel(target: String?): Boolean = target?.startsWith("storytel:") == true

/** `parse_target`: `storytel:series:<id>` or `storytel:book:<id>`, nothing else. */
fun storytelTarget(target: String?): StorytelTarget? {
    val m = TARGET.matchEntire(target ?: return null) ?: return null
    return StorytelTarget(if (m.groupValues[1] == "series") StorytelKind.SERIES else StorytelKind.BOOK, m.groupValues[2])
}

/** `series_target`. */
fun seriesTarget(seriesId: String): String = "storytel:series:$seriesId"

/** `book_target`: also the marker that stands in for a book's signed URL. */
fun bookTarget(consumableId: String): String = "storytel:book:$consumableId"

/** Can [item] of [entry] be downloaded? With a `url`, or when Storytel mints one (design 26b §3.3);
 * a Spotify item never (design 26c §4.2: the web player streams it, nothing is kept). */
fun fetchable(entry: Entry, item: PlayItem): Boolean =
    entry.source != Source.SPOTIFY && (item.url != null || entry.source == Source.STORYTEL)

/**
 * The books a Storytel entry keeps on the phone (design 158 D14, the owner's yes of 2026-12-14): its copies only -
 * every other book streams. 0 none; -1 all; N the bookmarked book and the books after it in play order ([playOrder]
 * over [readingOrder] - the order the kid hears), N in all, plus the one after the bookmark for N = 1 (phase 1's "the
 * next"); never past the series' end (code QA nit: no wrap back to the books the kid finished); without a bookmark, or
 * one no longer listed, the first N in play order. Never "the first N" of the series: that would keep the books the
 * kid finished while the one they are on streams.
 */
fun storytelKeepSet(entry: Entry, readingOrder: List<String>, bookmarkKey: String?): Set<String> {
    val keep = linkedSetOf<String>()
    if (entry.cache == 0 || readingOrder.isEmpty()) return keep
    val order = playOrder(entry, readingOrder)
    if (entry.cache < 0) return keep.apply { addAll(order) }
    val from = bookmarkKey?.let { order.indexOf(it) }?.takeIf { it >= 0 }
    if (from == null) return keep.apply { addAll(order.take(entry.cache)) }
    return keep.apply { addAll(order.drop(from).take(maxOf(entry.cache, 2))) }
}

/**
 * The books to fetch, in order: kept and not on the phone, the bookmarked book first (the one the kid
 * plays next), then reading order (vibb `for b in books`), never newest first.
 */
fun storytelWanted(keep: Set<String>, readingOrder: List<String>, have: Set<String>, bookmarkKey: String?): List<String> {
    val wanted = readingOrder.filter { it in keep && it !in have }
    return if (bookmarkKey != null && bookmarkKey in wanted) listOf(bookmarkKey) + (wanted - bookmarkKey) else wanted
}

/**
 * Where [item] comes from, as the download rows and the retry rule name it: its url, or for a
 * Storytel book the marker `storytel:book:<cid>` (design 26b §3.3) - a URL minted per attempt must
 * never read as "a new url", or every attempt would discard the partial copy.
 */
fun sourceId(entry: Entry, item: PlayItem): String? = if (entry.source == Source.STORYTEL) bookTarget(item.key) else item.url

/** The item error of a mint that got no audio for the book (locked, not in this country, gone). */
const val NO_AUDIO = "no_audio"

/** Is a Storytel book's failure [code] permanent (QA M7)? Only `no_audio`: every attempt mints a fresh URL, so an `http_<code>` heals. */
fun storytelPermanentFailure(code: String?): Boolean = code == NO_AUDIO

/** A Storytel book's retry delay: a day for `no_audio`, else 2 min doubling, at most 6 h (phase 1's numbers). */
fun storytelRetryDelayMs(code: String?, attempts: Int): Long =
    if (storytelPermanentFailure(code)) RETRY_PERMANENT_MS else (RETRY_FIRST_MS shl (attempts - 1).coerceIn(0, 20)).coerceAtMost(RETRY_MAX_MS)

/** [entry]'s retry delay: Storytel's classes for a Storytel book, phase 1's ([retryDelayMs]) for every other item. */
fun retryDelayFor(entry: Entry, code: String?, attempts: Int): Long =
    if (entry.source == Source.STORYTEL) storytelRetryDelayMs(code, attempts) else retryDelayMs(code, attempts)

/** The item error a download attempt reports for [mint] (design 26b §4.3), null when it is none of the book's. */
fun mintItemError(mint: Mint): String? = when (mint) {
    is Mint.NoAudio -> NO_AUDIO
    is Mint.Failed -> itemErrorCode(mint.status, badMedia = false)
    is Mint.Unreachable -> "network"
    is Mint.Url, Mint.NotConfigured, is Mint.Refused, is Mint.LoginFailed -> null
}

/**
 * Does [mint] stop every Storytel book of the run (vibb `sync` stops on a login failure)? The login
 * failures (no item error then), and a 401 that a fresh JWT got too (qa-26b-step1-code L4: that book
 * gets `http_401`, the rest wait - the worker comes back in 2 minutes, design 58 §5.3 - not one ask per book).
 */
fun mintStopsRun(mint: Mint): Boolean =
    mint is Mint.NotConfigured || mint is Mint.Refused || mint is Mint.LoginFailed || (mint is Mint.Failed && mint.status == 401)

/**
 * Why a Sonos play of a Storytel book went out with no URL (design 26b §5.1): the code a failed mint
 * reports - `no_audio` (locked, not in this country, gone: the item error), `http_<status>` and
 * `network` (transient: the next play mints again), and the login's own words (`storytel_off`,
 * `login_refused`, `login_failed`: the account's state, which the report's `storytel` says). A [Mint.Url]
 * is no failure (null).
 */
fun sonosMintCode(mint: Mint): String? = when (mint) {
    is Mint.Url -> null
    Mint.NotConfigured -> "storytel_off"
    is Mint.Refused -> "login_refused"
    is Mint.LoginFailed -> "login_failed"
    is Mint.NoAudio, is Mint.Failed, is Mint.Unreachable -> mintItemError(mint)
}

/**
 * Does the phone wait for [key]'s copy (design 26b §5.6, qa-26b-step4b-code M1; design 158 D18)? A Storytel book
 * that is listed ([listed]), has no copy on the phone ([copies]) and can't stream now ([playable]: the streaming
 * gate shut, or a login that can't mint, D17). Where the kid's place is such a book, the phone starts nothing and
 * says "Ikke lastet ned - trenger Wi-Fi": never another book (vibb's book 1 from 0 is an accident, §9), and the
 * entry's bookmark stays on it. With the gate open the book streams. False for every other source, an unknown key,
 * or a book that left the list (then the phone's own rules pick the start).
 */
fun bookNotOnPhone(entry: Entry, key: String?, copies: Collection<String>, listed: Collection<String>, playable: (String) -> Boolean): Boolean =
    entry.source == Source.STORYTEL && key != null && key !in copies && key in listed && !playable(key)

/** A cover tap on the phone ([coverTapPlan]: resume on, at the bookmark): waits when the bookmark's book can't play now. */
fun coverTapAwaitsBook(entry: Entry, bookmark: Bookmark?, copies: Collection<String>, listed: Collection<String>, playable: (String) -> Boolean): Boolean =
    entry.resume && bookNotOnPhone(entry, bookmark?.itemKey, copies, listed, playable)

/**
 * The stored queue on the phone (RESUME, `restoreThen`, a headset's play: [storedPlan]) waits when the
 * row's current item ([stored] at [rowIndex]) is a book that can't play now - [restoredQueue] would
 * skip to the next one there.
 */
fun storedRowAwaitsBook(
    entry: Entry, stored: List<String>, rowIndex: Int, copies: Collection<String>, listed: Collection<String>, playable: (String) -> Boolean,
): Boolean = bookNotOnPhone(entry, stored.getOrNull(rowIndex), copies, listed, playable)

/**
 * The books whose `no_audio` is within its day (design 158 D17: as the download's retry reads it): [errors] item key ->
 * (code, wall ms it was recorded). The queue skips them instead of minting again.
 */
fun noAudioBooks(errors: Map<String, Pair<String, Long>>, nowMs: Long): Set<String> =
    errors.filterValues { (code, at) -> code == NO_AUDIO && nowMs - at in 0 until RETRY_PERMANENT_MS }.keys

/**
 * The Storytel account's state as the phone keeps it (design 158 code QA M2): [stored] until [untilWallMs] - a `none` or
 * `refused` past its end reads `ok`, so a stale state never blocks a stream for long; null = never recorded (`ok`).
 */
fun storytelStateNow(stored: String?, untilWallMs: Long, nowWallMs: Long): String = when {
    stored == null || stored == "ok" -> "ok"
    nowWallMs >= untilWallMs -> "ok"
    else -> stored
}

/** The state a stream's own mint tells (design 158 code QA M2), with its end; null when it tells nothing of the account. */
fun storytelStateOf(mint: Mint, nowWallMs: Long): Pair<String, Long?>? = when (mint) {
    is Mint.Url -> "ok" to null
    Mint.NotConfigured -> "none" to nowWallMs + 2 * 60_000L
    is Mint.Refused -> "refused" to mint.untilWallMs
    else -> null
}

/** The Storytel account's states that can't mint (design 158 D17, `StorytelAccount.state()`): no login, or the cooldown. */
fun storytelCantMint(state: String): Boolean = state == "none" || state == "refused"

/**
 * Can a Storytel book without a copy not be minted now (design 158 D17)? The account can't ([storytelCantMint]
 * [state]), or the book got `no_audio` within its day ([noAudio]): the queue skips it instead of minting again, and a
 * tile is dimmed. False for every other source.
 */
fun storytelMintBlocked(entry: Entry, state: String, noAudio: Boolean): Boolean =
    entry.source == Source.STORYTEL && (storytelCantMint(state) || noAudio)

/** `DISK_FLOOR`: no Storytel book starts below this much free space (vibb's own floor, Storytel's only). */
const val STORYTEL_FREE_FLOOR = 1_500_000_000L

/** May a Storytel book start with [freeBytes] free? */
fun storytelRoom(freeBytes: Long): Boolean = freeBytes >= STORYTEL_FREE_FLOOR

/**
 * What a Storytel entry with books still wanted waits for (design 26b §4.5, QA M4): `login` while the
 * account isn't `ok` (Storytel off, or the server's cooldown after a refused login), `storage` below the
 * floor, else [shared] (the rule every entry gets; an unreachable session is a network matter and reads so).
 */
fun storytelWaiting(account: String, freeBytes: Long, shared: Waiting?): Waiting? = when {
    account != "ok" -> Waiting.LOGIN
    !storytelRoom(freeBytes) -> Waiting.STORAGE
    else -> shared
}

/**
 * The `consumableId` query parameter of [uri] (a signed CDN URL), as Python's `parse_qs` reads it:
 * parsed and exact, never a substring - the token can hold another book's digits (vibb
 * `storytel_sonos.py` 7, 14). Null when absent or blank.
 */
fun consumableIdOf(uri: String?): String? {
    val query = uri?.substringAfter('?', "")?.substringBefore('#').orEmpty()
    if (query.isEmpty()) return null
    for (pair in query.split('&')) {
        val eq = pair.indexOf('=')
        if (eq < 0) continue
        if (formDecode(pair.substring(0, eq)) != "consumableId") continue
        val value = formDecode(pair.substring(eq + 1))
        if (value.isNotEmpty()) return value
    }
    return null
}

/** `unquote_plus`. */
private fun formDecode(s: String): String = pyUnquote(s.replace('+', ' '))

/**
 * Is the speaker's [live] uri the stream stored as [stored] (design 26b §5.3)? A Storytel marker
 * matches by the live uri's `consumableId`; anything else is 1b's [normUri] equality.
 */
fun sameStream(stored: String?, live: String?): Boolean {
    if (stored.isNullOrEmpty() || live.isNullOrEmpty()) return false
    val book = storytelTarget(stored)?.takeIf { it.kind == StorytelKind.BOOK }
    return if (book != null) consumableIdOf(live) == book.id else normUri(stored) == normUri(live)
}

/**
 * What `renderer.json` stores for a play of [itemKey] of [entry] sent as [uri] (design 26b §5.3, QA
 * M1): for Storytel the marker, never the signed URL (null when there is no book to name); for
 * everything else the uri as 1b stores it.
 */
fun storedUri(entry: Entry, itemKey: String?, uri: String?): String? =
    if (entry.source == Source.STORYTEL) (itemKey ?: consumableIdOf(uri))?.let(::bookTarget) else uri

/** [uri] for a log line (design 26b §5.7): scheme, host and path; the query (a token), the fragment and any userinfo cut. */
fun redactUri(uri: String?): String {
    val s = uri.orEmpty().substringBefore('?').substringBefore('#')
    val scheme = s.indexOf("://")
    if (scheme < 0) return s
    val start = scheme + 3
    val end = s.indexOf('/', start).let { if (it < 0) s.length else it }
    val at = s.lastIndexOf('@', end - 1)
    return if (at >= start) s.substring(0, start) + s.substring(at + 1) else s
}

/**
 * vibb `_sonos_known_duration`: the length (ms) of the book [uri] plays, from [queue] by the uri's
 * `consumableId` ("authoritative first", design 26b §5.4) - exact, so one book's length never lands
 * on another. Null for anything but a Storytel entry, an unknown book, no uri or a listed length of 0.
 */
fun durationByConsumableId(entry: Entry, uri: String?, queue: List<PlayItem>): Long? {
    if (entry.source != Source.STORYTEL) return null
    val want = consumableIdOf(uri) ?: return null
    // Only a real length: a listed 0 lets the carry fill the bar (vibb `if known:`, daemon.py 4663).
    return queue.firstOrNull { it.key == want }?.durationMs?.takeIf { it > 0 }
}

// --- the server's session (design 58 §5.2, §5.6) ------------------------------------------------------

/** The generation an unmanaged debug run with the fake (`/fake/jwt`) asks under: Storytel on. */
const val DEBUG_GENERATION = 1L

/**
 * The login generation the phone's session follows (design 58 §5.2): the managed config's
 * `storytel_generation` (0 = Storytel off on this phone); an unmanaged app has none - but with the debug
 * switch ([debugSwitch]), which asks the fake under [DEBUG_GENERATION] (§5.6).
 */
fun storytelGeneration(managed: Boolean, configured: Long, debugSwitch: Boolean): Long = when {
    managed -> configured
    debugSwitch -> DEBUG_GENERATION
    else -> 0
}

/** Every fake JWT's shape (design 58 §8: `FAKE-JWT-<n>`, never a real JWT's `eyJ`). */
const val FAKE_JWT_PREFIX = "FAKE-JWT-"

/**
 * A session while the debug switch is set (design 58 §5.6, Spotify's [debugSwitchToken]): the asset call then
 * goes to the debug base over plain http, so only a fake JWT may go with it - a real one (the server's, on a
 * managed phone with a `config.json` left behind) is `Unreachable("launcher")` and never sent. Every other answer
 * passes.
 */
fun debugSwitchJwt(r: JwtResult): JwtResult =
    if (r is JwtResult.Ok && !r.jwt.startsWith(FAKE_JWT_PREFIX)) JwtResult.Unreachable("launcher") else r
