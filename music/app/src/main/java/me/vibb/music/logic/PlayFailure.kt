package me.vibb.music.logic

import me.vibb.music.media.MediaCache
import me.vibb.music.playback.PlayerHub
import me.vibb.music.sonos.SpeakerUnreachable
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/*
 * A failed item's words and its log line (PLAN "Round M1", the incident's diagnostics (1) and (2)). Media3 logs a fixed
 * "UnknownHostException (no network)" for any name failure (and android.util.Log prints no stack for one), so the
 * player logs the real cause itself; and a name that can't be looked up says "Trenger internett" instead of "Kan ikke
 * spilles nå". Pure; PlayFailureTest.
 */

/** [error] and its causes, at most eight (a cause cycle never loops; qa-music-splash-b Q-10). */
private fun causes(error: Throwable): Sequence<Throwable> = generateSequence(error) { it.cause }.take(8)

/**
 * Whether [error] failed for the network rather than the item: a name that couldn't be looked up anywhere in the cause
 * chain (no network, or the phone's DNS - the launcher's filter's upstream - not answering). Only that: a refused
 * connect (`ConnectException`) or a timeout (`SocketTimeoutException`) also come from a server that is down or slow
 * while the network works, so they keep today's words; a phone with no network at all never gets here (the streaming
 * gate says "Ikke lastet ned" first). Not the guard's [MediaCache.PrivateAddressException] (an `UnknownHostException`
 * by type, but a decision about the item: a public entry on a private address, 21b §2.7; qa-music-splash-b Q-2). The
 * accepted residual (Q-4): a host the parent's Web Filter blocks fails the same way (NODATA), so it reads "Trenger
 * internett" too - the parent blocked it, and the kid can do nothing either way.
 */
fun noNetwork(error: Throwable): Boolean =
    causes(error).any { it is UnknownHostException && it !is MediaCache.PrivateAddressException }

/**
 * Design 152 §6 (vibb AM-122, QA L4): a room's start failed because the room didn't answer - a [SpeakerUnreachable]
 * whose cause is a refused or unrouted connection or a timeout - so the kid reads "Fikk ikke kontakt med <rom> - er den
 * på?", not "Kan ikke spilles på Sonos". A timeout is also OkHttp's call deadline (an `InterruptedIOException`
 * "timeout") and our own budget spent (`Soap`'s, a `SocketTimeoutException` cause; code QA nit). A speaker that answered
 * without XML (an HTTP error) is also unreachable by type, but it did answer: today's words.
 */
fun roomUnreachable(error: Throwable): Boolean =
    error is SpeakerUnreachable && causes(error).drop(1).any {
        it is ConnectException || it is NoRouteToHostException || it is SocketTimeoutException || (it is InterruptedIOException && it.message == "timeout")
    }

/** A Storytel stream failed for the account, not the book (design 158 D21: `NotConfigured`, `Refused`, `LoginFailed` busy
 * or key): no item error, no retry, no move-on - "Kan ikke spilles nå". Never an `item_errors` code. */
const val STORYTEL_ACCOUNT = "storytel_account"

/** A Storytel stream's JWT couldn't be had in time (design 158 D21: `LoginFailed` unreachable or deadline): no item
 * error, paused, "Trenger internett". Never an `item_errors` code. */
const val STORYTEL_LOGIN = "storytel_login"

/** The codes of a Storytel book itself refused (design 158 D21): `no_audio`, a fresh URL the CDN refused, media that isn't. */
private val BOOK_REFUSED = setOf(NO_AUDIO, "http_401", "http_403", "http_404", "http_410", "http_451", "http_416", "bad_media")

/** Did the Storytel book itself fail ([code]): it can't play, so the queue moves on (design 158 D21)? */
fun storytelBookRefused(code: String): Boolean = code in BOOK_REFUSED

/**
 * Design 158 D18, D21 (QA M5): a Storytel book that fails on the phone without its copy pauses at its place - the
 * streaming gate ([gated]), the network, a 5xx/408/429 after Media3's retries, a JWT not had, the account - so the
 * bookmark never jumps to a later book that has a copy; only a book that itself can't play ([storytelBookRefused])
 * moves on.
 */
fun storytelPausesInPlace(code: String, gated: Boolean): Boolean = gated || !storytelBookRefused(code)

/** Whether a failed Storytel stream's [code] is recorded as the item's error: never the gate's, the account's or the JWT's. */
fun storytelRecordsError(code: String, gated: Boolean): Boolean = !gated && code != STORYTEL_ACCOUNT && code != STORYTEL_LOGIN

/** The kid's line for a failed Storytel stream: the gate "Ikke lastet ned", the book or the account "Kan ikke spilles nå",
 * else "Trenger internett". */
fun storytelFailureMessage(code: String, gated: Boolean): PlayerHub.Message = when {
    gated -> PlayerHub.Message.NOT_DOWNLOADED
    storytelBookRefused(code) || code == STORYTEL_ACCOUNT -> PlayerHub.Message.CANT_PLAY
    else -> PlayerHub.Message.NO_NETWORK
}

/** The player's line for a failed item: the streaming gate's [offline] first, then [noNetwork], else today's words. */
fun failureMessage(offline: Boolean, noNetwork: Boolean): PlayerHub.Message = when {
    offline -> PlayerHub.Message.NOT_DOWNLOADED
    noNetwork -> PlayerHub.Message.NO_NETWORK
    else -> PlayerHub.Message.CANT_PLAY
}

/**
 * The log line of a failed item: Media3's error code by name and number, then every cause's class and message (at most
 * eight). A URL's query and user info are cut from the messages (a minted Storytel URL's `token=` is a bearer).
 */
fun failureLine(codeName: String, code: Int, error: Throwable): String =
    "Playback failed: $codeName ($code): " + causes(error).joinToString(" <- ") { e ->
        e.javaClass.name + (e.message?.let { ": " + redactUrls(it) } ?: "")
    }

private val URL = Regex("""[a-zA-Z][a-zA-Z0-9+.-]*://[^\s"'<>]+""")

private fun redactUrls(text: String): String = URL.replace(text) { redactUri(it.value) }
