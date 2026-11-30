package me.vibb.music.sonos

/** A description longer than this is left out of a log line. */
private const val SHORT_DESCRIPTION = 40

/**
 * A stable, readable reason for a failure, for log lines. R8 renames our own exception classes in a release build
 * (`javaClass.simpleName` turned `UpnpFault` into `p6`), so these are spelled out; a platform class keeps its name.
 * Never the message: a [SpeakerUnreachable]'s carries the speaker's LAN address.
 */
fun failureReason(t: Throwable): String = when (t) {
    is UpnpFault -> "upnp fault ${t.code ?: "?"}" + (t.description?.takeIf { it.isNotBlank() && it.length <= SHORT_DESCRIPTION }?.let { " ($it)" } ?: "")
    is SpeakerUnreachable -> "unreachable" + (t.cause?.takeIf(::platformClass)?.let { " (${it.javaClass.simpleName})" } ?: "")
    is UnknownUid -> "unknown speaker"
    is SonosException -> "sonos error"
    else -> t.javaClass.simpleName
}

/** java, javax and android classes keep their names under R8; anything else may not. */
private fun platformClass(t: Throwable): Boolean =
    t.javaClass.name.let { it.startsWith("java.") || it.startsWith("javax.") || it.startsWith("android.") }
