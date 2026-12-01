package me.vibb.music.sonos

import android.annotation.SuppressLint
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.ConnectException
import java.net.InetAddress
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertPathValidatorException
import java.security.cert.CertPathValidatorException.BasicReason
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateFactory
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/*
 * The speaker's local event socket, the connection (design 53 §2.2): OkHttp's own WebSocket (no new
 * dependency) to `wss://<cached ip>:1443/websocket/api`, its lifetime ([socketWanted]), the host gate
 * and the pinned trust (the Sonos root, the udn: round 53-c), the backoff and the parks, the liveness rule and the health the session
 * reads. Ours (GPL-3.0 or later): vibb polls only. Android-free but for [SuppressLint] (the main
 * thread comes in as [SocketMain]); SonosSocketTest drives it through a fake [WebSocket.Factory].
 *
 * Events only: the socket never commands the speaker (UPnP does), never writes Room, and a URL
 * from a message (a `MOVED`'s or a player's `websocketUrl`) is never dialled - only the cached ip of
 * the uid we command, built with [HttpUrl.Builder] as every URL here.
 */

/**
 * The `X-Sonos-Api-Key` a speaker accepts on its local socket: the RFC 4122 example UUID (the one the
 * open-source `sonos-websocket` sends). Public, not a secret - it looks fake because it is the example.
 */
const val SONOS_WS_API_KEY = "123e4567-e89b-12d3-a456-426655440000"

/** The subprotocol, the port and the path the socket lives at (design 53 §0.1). */
const val SONOS_WS_PROTOCOL = "v1.api.smartspeaker.audio"
const val SONOS_WS_PORT = 1443
const val SONOS_WS_PATH = "/websocket/api"

/**
 * The socket's lifetime (design 53 §2.2): open while the session is [armed] (a play or an adopt armed
 * it - the polling rule, battery), Wi-Fi is up ([wifiNetwork]) and the renderer isn't [closed]; closed at
 * the disarm, a stop, the hand-off and the release. A parked uid is the socket's own business since 53-c
 * (a park holds for the ip it was earned at, which only the socket re-reads): wanted, it dials nothing.
 */
fun socketWanted(armed: Boolean, wifiNetwork: Any?, closed: Boolean, uid: String?): Boolean =
    armed && wifiNetwork != null && !closed && !uid.isNullOrEmpty()

/** `https://<ip>:1443/websocket/api` for an IP literal (OkHttp maps https to wss), or null. */
fun socketUrl(ip: String): HttpUrl? {
    if (!isIpLiteral(ip)) return null
    return try {
        HttpUrl.Builder().scheme("https").host(ip).port(SONOS_WS_PORT).encodedPath(SONOS_WS_PATH).build()
    } catch (_: IllegalArgumentException) {
        null
    }
}

/**
 * A speaker's address as design 53 §2.2 names it (qa-53a-code 6): RFC 1918 (10/8, 172.16/12, 192.168/16),
 * link-local 169.254/16, IPv6 ULA fc00::/7 and link-local fe80::/10 - never loopback, `0.0.0.0/8`,
 * CGNAT/the tailnet or anything the public-address guard's wider set also calls private. A literal is
 * parsed, never looked up.
 */
fun speakerLiteral(host: String): Boolean {
    if (!isIpLiteral(host)) return false
    val b = runCatching { InetAddress.getByName(host) }.getOrNull()?.address?.map { it.toInt() and 0xFF } ?: return false
    return when (b.size) {
        4 -> b[0] == 10 || (b[0] == 172 && b[1] in 16..31) || (b[0] == 192 && b[1] == 168) || (b[0] == 169 && b[1] == 254)
        16 -> (b[0] and 0xFE) == 0xFC || (b[0] == 0xFE && (b[1] and 0xC0) == 0x80)
        else -> false
    }
}

/**
 * The host gate before any connect (design 53 §2.2): https to an IP literal in a speaker's range
 * ([speakerLiteral]) that is the cached ip of the uid we command ([cachedIp]), port 1443, the socket's
 * path. Anything else is never dialled.
 */
fun socketGate(url: HttpUrl, cachedIp: String?): Boolean {
    val cached = cachedIp?.let(::socketUrl) ?: return false
    return url.scheme == "https" && speakerLiteral(url.host) &&
        url.host == cached.host && url.port == SONOS_WS_PORT && url.encodedPath == SONOS_WS_PATH
}

/**
 * The Sonos Device Authentication Root CA (`O=Sonos, Inc`, `OU=Sonos Devices`, valid 2015-10-05..2055-09-25, SHA-256
 * [SONOS_ROOT_SHA256]): the root a speaker's own certificate chains to (design 53, "53-c status"). A public
 * certificate and nothing else - the copy in github.com/nickblt/sonos-websocket, `src/certs/sonos-ca.pem` (no code
 * taken from there), kept because its fingerprint matched the root of the user's speaker's own chain (`openssl
 * s_client` to the speaker at 1443, 2026-10-21: leaf -> this root, `Verify return code: 0 (ok)`). SonosTrustTest
 * checks the fingerprint.
 */
const val SONOS_ROOT_PEM = """
-----BEGIN CERTIFICATE-----
MIIGUzCCBDugAwIBAgIJAN526bolv8HvMA0GCSqGSIb3DQEBCwUAMIGVMQswCQYD
VQQGEwJVUzETMBEGA1UECAwKQ2FsaWZvcm5pYTEWMBQGA1UEBwwNU2FudGEgQmFy
YmFyYTETMBEGA1UECgwKU29ub3MsIEluYzEWMBQGA1UECwwNU29ub3MgRGV2aWNl
czEsMCoGA1UEAwwjU29ub3MgRGV2aWNlIEF1dGhlbnRpY2F0aW9uIFJvb3QgQ0Ew
IBcNMTUxMDA1MDE1MDM4WhgPMjA1NTA5MjUwMTUwMzhaMIGVMQswCQYDVQQGEwJV
UzETMBEGA1UECAwKQ2FsaWZvcm5pYTEWMBQGA1UEBwwNU2FudGEgQmFyYmFyYTET
MBEGA1UECgwKU29ub3MsIEluYzEWMBQGA1UECwwNU29ub3MgRGV2aWNlczEsMCoG
A1UEAwwjU29ub3MgRGV2aWNlIEF1dGhlbnRpY2F0aW9uIFJvb3QgQ0EwggIiMA0G
CSqGSIb3DQEBAQUAA4ICDwAwggIKAoICAQCYP0pOHXxJNjApEW1sl1pXZmty0HAI
nDAO75u1wyazBmgtReQVK+OSrW3nm1obhZIaZy7tsz7oEgVI79pPwFSeEa9wsoaG
5UzfiasSu5rsf+s5yGL7nnN658nNEIVDZAJdh6FAXzIt2TsvBqYp7HdO66ZBEBb9
UK5848WlbQnLFyab4ZihuCHklxVzeOsalLDiQWdXhmM9GHar/gy9rufKvmSwlXPi
hhU5KgwoK9rW9pIb8bAbTT3uiRfQh8SmH041CT28YXSDKLvPnja8xbigIVG0r8Fo
w9L7F7az4lW1OaIuszNbejUjd+9yw4fBHeg9cEwcrkqkklIrtpjyDIpwN8dBf7Ff
kUBQhHlbQyX37PsCl8pbpKsMrEvjDbTJW893slmIjnf0XLYqAr+JOsKZDs9VQRED
mJJAUWKKz9H1J/Ed+rId7OGmAD1DeWDnHsgszU+38eS6Tcscdiuor+R94Wb+mSGg
VL6rWWsLTW4lbmcYcKYCt5KMycr8bVw4kDxHKJmZVqcug7GfyMpcy8alE9NgswaM
SNMpKPL/XABmvcLmd3O1xr15m5USrkdva1U/O90PLu73H1Uw/qGjx6KBKjygRDPl
grLRGBv+yHd3+5u0ztCD5Ag9R9xTxq5Pep/UwA4XTAZbsuOddH2lg+3iMYsDubEq
SmKdWDDK+W0zGwIDAQABo4GhMIGeMA8GA1UdEwEB/wQFMAMBAf8wHQYDVR0OBBYE
FPKs3CiyYmhuy6zGRmirXT9ti4IRMB8GA1UdIwQYMBaAFPKs3CiyYmhuy6zGRmir
XT9ti4IRMA4GA1UdDwEB/wQEAwIBBjA7BgNVHR8ENDAyMDCgLqAshipodHRwOi8v
Y2VydHMud3Muc29ub3MuY29tL2NlcnRzL2RldmljZS9jcmwwDQYJKoZIhvcNAQEL
BQADggIBAA/ISAUd1IKddANWy5MgqRCwJYWtGOriFqp9GcvPbrLUz6SfJ86lZCFz
4GSrTSKQICXVaGuLOnC7fQMiBTbq9R7eKih5hrQZz8O/LqvobgLUNMzS1ahvgqx8
Yz0avj6T4//MKQSd4mt5wS6b3zCl7AZwtwA9drCcoAyUegl2/Pp4DoIRm9w91POL
GurgSmHJ8D+8GZwyi5V9LWuvaglI97MzzmisgxRerkOEXFlT4fM6nT70bk39bFhK
CQZmrRigrYA0A1rHemt0xr1YtdUkK3Uyu1yvSScXguIq/H/SGnOtcCX/q6uOBHRO
hKAxLscUgEQefLbGo2awMJGdheNIAyTMA3jjd1rLpAFPbDaMPfDM8Wkmu0/SrJob
uBaHP/xDd5A47J0dv3enkFnuaYkt0w9qiiUzXQzk8h6Si5VQ65EyxLyU/xxRt7Bk
vU5XbaL5lL8AvAJBxO4Az1a+aLY0gXJzSCvuOH+9pdhDBU2DBr6ji9eCAp1fjESd
JG5kQlpYoDrr+BT4divD5Onnq6OY3l2iVQW8V5JzELtn+YXjekjxrRTUKB+AJe3o
PCBKkzssZY5+sXEQVIVXoRMk4xivZXyidTPqNlNFGuz57N7Qi/okHYOzeBuTZZiQ
lpUhu6Y8JTH5zRGs/zdwXTIDbB0hQyoDHlIRcHcP6Ywg4Y6C+OL7
-----END CERTIFICATE-----
"""

/** [SONOS_ROOT_PEM]'s SHA-256 over its DER, as `openssl x509 -fingerprint -sha256` prints it. */
const val SONOS_ROOT_SHA256 = "42:DC:D4:A7:D4:B2:3B:D2:86:83:B4:03:37:7B:A8:8A:16:9B:35:78:EC:94:F4:15:BB:E6:FD:48:3D:D5:A0:8F"

/** What a speaker's certificate names its player by: `urn:sonos:udn:RINCON_<...>`, a URI in its SAN. */
const val SONOS_UDN_PREFIX = "urn:sonos:udn:"

private val SONOS_ROOT: X509Certificate by lazy { pemCertificate(SONOS_ROOT_PEM) }

/** The pinned root's [rootOnlyTrust], built once: immutable and thread-safe, so every socket client shares it. */
private val SONOS_TRUST: X509TrustManager by lazy { rootOnlyTrust(SONOS_ROOT) }

/** The pinned root ([SONOS_ROOT_PEM]), parsed once. */
fun sonosRoot(): X509Certificate = SONOS_ROOT

/** [rootOnlyTrust] over the pinned root alone. */
fun sonosTrust(): X509TrustManager = SONOS_TRUST

fun pemCertificate(pem: String): X509Certificate =
    CertificateFactory.getInstance("X.509").generateCertificate(pem.trim().byteInputStream()) as X509Certificate

/**
 * A trust manager whose one anchor is [root]: the platform's own chain validation (the path built over the
 * intermediates the server sends, validity, signatures, the CA flags, the leaf's key usages) over a `KeyStore`
 * holding [root] alone - never the system's CAs, never trust-all.
 */
fun rootOnlyTrust(root: X509Certificate): X509TrustManager {
    val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setCertificateEntry("pinned-root", root)
    }
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
    return factory.trustManagers.filterIsInstance<X509TrustManager>().single()
}

/**
 * The players a certificate names: its SAN's `urn:sonos:udn:` URIs, the prefix taken off. Measured on the user's
 * speaker (2026-10-21): the SAN's `URI:urn:sonos:udn:RINCON_<12 hex><5 digits>` is, after the prefix, exactly the
 * uid the app commands - the device description's `<UDN>uuid:RINCON_...</UDN>` without `uuid:` ([Soap.parseUdn]).
 */
fun certificateUdns(leaf: X509Certificate): List<String> =
    leaf.subjectAlternativeNames.orEmpty()
        .filter { it.size >= 2 && it[0] == SAN_URI }
        .mapNotNull { (it[1] as? String)?.takeIf { uri -> uri.startsWith(SONOS_UDN_PREFIX) }?.removePrefix(SONOS_UDN_PREFIX) }

/** `GeneralName`'s uniformResourceIdentifier, as `getSubjectAlternativeNames` numbers it. */
private const val SAN_URI = 6

/** [speakerCertRefusal]'s class for a certificate outside its dates: the phone's clock, likely - never parked. */
const val CERT_DATES = "dates"

/**
 * Why the speaker's [chain] is refused for [uid] - a reason class only, never anything of the certificate (its SAN
 * also holds the household, a user and the serial) - or null: accepted. Accepted = the chain verifies against
 * [roots] (the pinned root's [rootOnlyTrust]; a chain with intermediates under it too, as long as the speaker sends
 * them) and the leaf's SAN names our player: one of its `urn:sonos:udn:`s equal to [uid], the uid whose cached ip was
 * dialled (the CA vouches for every name it lists). A chain refused while one of its certificates is outside its
 * dates is [CERT_DATES]: a phone whose clock is far off (a flat battery, before network time) sees that on every
 * speaker, and it is no statement about the speaker.
 */
fun speakerCertRefusal(chain: Array<out X509Certificate>?, authType: String?, uid: String, roots: X509TrustManager): String? {
    if (chain.isNullOrEmpty()) return "no chain"
    try {
        roots.checkServerTrusted(chain, authType?.takeIf { it.isNotEmpty() } ?: "UNKNOWN")
    } catch (e: Exception) {
        return if (outOfDates(chain, e)) CERT_DATES else "chain"
    }
    val udns = try {
        certificateUdns(chain[0])
    } catch (_: Exception) {
        return "san unreadable"
    }
    return when {
        udns.isEmpty() -> "no udn"
        udns.none { it.equals(uid, ignoreCase = true) } -> "udn mismatch"
        else -> null
    }
}

/** A certificate of [chain] outside its dates now, or the platform saying so in [e]'s causes. */
private fun outOfDates(chain: Array<out X509Certificate>, e: Exception): Boolean {
    fun dates(t: Throwable?) = t is CertificateExpiredException || t is CertificateNotYetValidException ||
        (t is CertPathValidatorException && (t.reason == BasicReason.EXPIRED || t.reason == BasicReason.NOT_YET_VALID))
    return chain.any { c -> dates(runCatching { c.checkValidity() }.exceptionOrNull()) } ||
        generateSequence<Throwable>(e) { it.cause }.take(8).any(::dates)
}

/** A certificate the socket refused ([speakerCertRefusal]); its message is the reason class only. */
class SpeakerCertificateException(val reason: String) : CertificateException("speaker certificate refused: $reason")

/**
 * The `CN` of a principal, or null: the first relative name that is a `CN` (RFC 2253, split at the unescaped `,` and
 * `+` only, its escapes kept), without control characters, at most 64 characters - it reaches a debug log, and a
 * certificate's names are the speaker's (or a stranger's) to choose.
 */
fun commonName(principal: X500Principal): String? {
    val name = principal.getName(X500Principal.RFC2253)
    var start = 0
    var escaped = false
    for (i in 0..name.length) {
        val c = if (i == name.length) ',' else name[i]
        when {
            escaped -> escaped = false
            c == '\\' -> escaped = true
            c == ',' || c == '+' -> {
                val rdn = name.substring(start, i)
                if (rdn.startsWith("CN=")) return rdn.removePrefix("CN=").filterNot { it.isISOControl() }.take(64)
                start = i + 1
            }
        }
    }
    return null
}

/**
 * The speaker's certificate, checked (design 53 §2.2 "Trust", round 53-c): its chain against the pinned Sonos root
 * only and its SAN's udn against the [uid] we dial ([speakerCertRefusal]), in the handshake - before any message.
 * A refusal logs its reason class ([log], every build) and fails the handshake with a [SpeakerCertificateException]:
 * a failed connect, counted as a refused one (the backoff; five in a row at the same ip park the uid) unless it is
 * [CERT_DATES]. A debug build ([certLog]) notes the leaf's subject CN, issuer CN and its last year with the verdict
 * once per uid, verdict and process (design 53 §5 check 10) - never the SAN.
 *
 * A plain [X509TrustManager] whose inner call is the 2-argument `checkServerTrusted`, on purpose (qa-53c-code 6):
 * Conscrypt calls it so, and the network security config's trust manager then gets no host - no per-host policy and
 * no Certificate Transparency, which a private-CA leaf without SCTs would fail on targetSdk 36. An
 * `X509ExtendedTrustManager` handing the socket or the ip down would bring both in (`SourceScanTest`'s `d53`).
 */
@SuppressLint("CustomX509TrustManager")
private class SpeakerTrust(
    private val uid: String,
    private val roots: X509TrustManager,
    private val log: (String) -> Unit,
    private val certLog: ((String) -> Unit)?,
) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?): Unit =
        throw CertificateException("the speaker socket takes no client certificate")

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val refusal = speakerCertRefusal(chain, authType, uid, roots)
        val leaf = chain?.firstOrNull()
        val verdict = refusal?.let { "refused ($it)" } ?: "verified (the pinned root, the udn)"
        if (certLog != null && leaf != null && CERT_LOGGED.add("$uid $verdict")) {
            val year = leaf.notAfter.toInstant().atZone(ZoneOffset.UTC).year
            certLog.invoke(
                "sonos socket: certificate CN \"${commonName(leaf.subjectX500Principal)}\", issuer CN " +
                    "\"${commonName(leaf.issuerX500Principal)}\", valid to $year - $verdict",
            )
        }
        if (refusal != null) {
            log("sonos socket: certificate refused ($refusal)")
            throw SpeakerCertificateException(refusal)
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = roots.acceptedIssuers

    companion object {
        /** "<uid> <verdict>": a later verdict for the same uid (a stale ip's mismatch, then ours) is noted too. */
        val CERT_LOGGED: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }
}

/**
 * The socket's own client for [ip], the cached ip of [uid]: the SOAP client's ([base]: unbound to any `Network`,
 * design 26a §6.5) with connect 2 s (the read timeout is cleared by OkHttp after the upgrade), the 30 s ping (the
 * probe's heartbeat: a missing pong closes it), [SpeakerTrust] over [roots] (the pinned Sonos root's; a test passes
 * its own root's) and a host name verifier that accepts exactly [ip]. Used for the socket and nothing else; one per
 * (ip, uid) - its own `SSLContext`, so no pooled connection or TLS session crosses uids.
 */
fun speakerSocketClient(
    base: OkHttpClient,
    ip: String,
    uid: String,
    log: (String) -> Unit = {},
    certLog: ((String) -> Unit)? = null,
    roots: X509TrustManager = sonosTrust(),
): OkHttpClient {
    val trust = SpeakerTrust(uid, roots, log, certLog)
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), SecureRandom()) }
    val host = socketUrl(ip)?.host
    return base.newBuilder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .sslSocketFactory(tls.socketFactory, trust)
        .hostnameVerifier { name, _ -> host != null && name == host }
        .build()
}

/** Why a connection ended. */
enum class SocketFailure {
    /**
     * A TCP refusal (an S1 speaker, a firmware without port 1443), or the speaker's certificate refused
     * ([SpeakerCertificateException] but [CERT_DATES]: another try at that ip meets the same certificate).
     */
    REFUSED,

    /** An HTTP answer instead of the upgrade (401/403/404: the key or the endpoint closed by a firmware update). */
    HTTP,

    /** A timeout, TLS (but a refused certificate; [CERT_DATES] is here), a reset, a close, a dead ping, a liveness miss. */
    OTHER,
}

/**
 * The reconnect delays (design 53 §2.2): 1, 2, 5, 15, 60 s, then every 300 s while wanted. They reset
 * only after a socket stayed healthy and passed a liveness check ([passed]), so a silent socket is
 * never rewarded. An HTTP answer, or [REFUSED_TO_PARK] refused connects in a row at one ip, park the
 * uid for [PARK_MS] (null from [failed]); another ip starts the streak over ([ipChanged]). Pure.
 */
class SocketBackoff {
    private var step = 0
    private var refused = 0

    /** The delay before the next connect, or null: park the uid. */
    fun failed(why: SocketFailure): Long? {
        if (why == SocketFailure.HTTP) return null
        if (why == SocketFailure.REFUSED) {
            if (++refused >= REFUSED_TO_PARK) return null
        } else {
            refused = 0
        }
        return DELAYS_MS[minOf(step++, DELAYS_MS.size - 1)]
    }

    /** The upgrade went through: the refused streak is over (the delays are not). */
    fun opened() {
        refused = 0
    }

    /**
     * The cache names another ip for the uid than the last dial's (qa-53c-code 1): what was refused was the old
     * address - a DHCP shuffle leaves another speaker's certificate, or a host without port 1443, there until the
     * next topology heals the cache - so the refused streak starts over.
     */
    fun ipChanged() {
        refused = 0
    }

    /**
     * The cache moved the uid to another ip (design 151 §2.2, AM-115): the refused streak starts over, and the delays
     * too when that ip is [fresh] - not dialled in the last [FLAP_MS] (an ip that flaps A/B/A keeps its pace).
     */
    fun moved(fresh: Boolean) {
        refused = 0
        if (fresh) step = 0
    }

    /** Healthy and live: the sequence starts over. */
    fun passed() {
        step = 0
        refused = 0
    }

    companion object {
        val DELAYS_MS = longArrayOf(1_000, 2_000, 5_000, 15_000, 60_000, 300_000)
        const val REFUSED_TO_PARK = 5
        const val PARK_MS = 6 * 3_600_000L

        /** While parked the cache's ip is looked at again this often (a moved ip voids the park), and at its end. */
        const val PARK_RECHECK_MS = 300_000L

        /** Design 151 §2.2: a redial the cache asked for goes no sooner than this after the last dial. */
        const val REDIAL_FLOOR_MS = 1_000L

        /** Design 151 §2.3: an ip dialled this recently is no fresh start ([moved]). */
        const val FLAP_MS = 300_000L

        /**
         * Design 151 §2.2 (qa L2): a stamp at the same ip this much (seconds) newer than the last one is a speaker back
         * after a reboot - the group watch answers every 60 s, so a gap past it means answers were missed.
         */
        const val REBOOT_GAP_S = 90.0
    }
}

/**
 * Parked uids (until, elapsed; the ip it was parked at), process memory only: a new renderer for the same room
 * still waits. A park is about the address it was earned at (qa-53c-code 1): once the cache names another ip for
 * the uid it is void - a wrong ip never parks a good speaker.
 */
class SocketParks {
    private data class Park(val until: Long, val ip: String)

    private val parks = ConcurrentHashMap<String, Park>()

    /** Until when [uid] is parked at [ip], or null: not parked, over, or parked at another ip (dropped). */
    fun parkedUntil(uid: String, ip: String?, now: Long): Long? {
        val p = parks[uid] ?: return null
        if (p.ip != ip || p.until <= now) {
            parks.remove(uid, p)
            return null
        }
        return p.until
    }

    fun park(uid: String, untilMs: Long, ip: String) {
        parks[uid] = Park(untilMs, ip)
    }

    companion object {
        val PROCESS = SocketParks()
    }
}

/**
 * The liveness rule (design 53 §2.2, revision check N3): a verb of ours that must change the speaker's
 * state (a pause on a confirmed PLAYING, a resume on a confirmed PAUSED, a new item or a step) owes a
 * `playbackStatus` within [LIVENESS_MS] of its answer; none came, the socket is dead. Any event at or
 * after the verb's [owe] pays it. Pure.
 */
class Liveness {
    private var since: Long? = null
    private var deadline: Long? = null

    /**
     * The connection's last event (its receipt): the speaker pushes 0.0-0.4 s after a command, often before
     * the verb's SOAP answer reaches main, so a debt can be paid before it is owed (qa-53a-code 2).
     */
    private var lastEventAt: Long? = null

    /**
     * A verb went out at [since] and its answer came at [answeredAt]: true when an event at or after [since]
     * already came (paid at once - the check passed), else the event is owed within [LIVENESS_MS].
     */
    fun owe(since: Long, answeredAt: Long): Boolean {
        if (lastEventAt?.let { it >= since } == true) return true
        if (this.since == null) this.since = since
        deadline = answeredAt + LIVENESS_MS
        return false
    }

    /** An event at [at]: true when it paid an owed verb (the check passed). */
    fun seen(at: Long): Boolean {
        lastEventAt = at
        val s = since ?: return false
        if (at < s) return false
        since = null
        deadline = null
        return true
    }

    /** The owed event didn't come by its deadline. */
    fun missed(now: Long): Boolean = deadline?.let { now > it } ?: false

    /** A new connection owes and remembers nothing. */
    fun clear() {
        since = null
        deadline = null
        lastEventAt = null
    }

    companion object {
        /** Measured 0.0-0.4 s after a command (design 53 §0.1). */
        const val LIVENESS_MS = 3_000L
    }
}

/** The main thread, as the socket needs it ([post] runs in order; [postDelayed] after [delayMs]). */
interface SocketMain {
    fun post(block: () -> Unit)

    fun postDelayed(delayMs: Long, block: () -> Unit)
}

/** The event socket as the controller sees it (design 53 §2.2-§2.3). */
interface SonosEventLink {
    /** Healthy now: open, our coordinator's playback subscribed, its status read, and live. Any thread. */
    val healthy: Boolean

    /**
     * Design 152 §5.2-§5.3: the rooms whose `playerVolume:1` push is live - acknowledged on an open connection (our uid
     * for our own player). Never part of [healthy]. Any thread.
     */
    val volumeSubscribed: Set<String> get() = emptySet()

    /** Design 152 §5.4: our group's `groupVolume:1` push is live (acknowledged on an open connection). Any thread. */
    val groupVolumeSubscribed: Boolean get() = false

    /** A verb of ours that must change the state went out at [since] and was answered at [answeredAt]: an event is owed. */
    fun owed(since: Long, answeredAt: Long) {}

    /** Two polls in a row saw another state than the socket's (design 53 §2.2, "Disagreement"). */
    fun disagreed() {}

    companion object {
        val NONE = object : SonosEventLink {
            override val healthy: Boolean get() = false
        }
    }
}

/**
 * One room's socket: main-thread confined but for [healthy] (volatile, read by the session on IO)
 * and the listener, which parses on OkHttp's reader thread, sends the handshake's commands from
 * there (`WebSocket.send` is thread-safe) and posts compact [SocketEvent]s to the main thread.
 * [want] is the only door: a target (the uid, its Wi-Fi network) opens or re-targets it, null
 * closes it. Every failure leaves the app on polling - speed lost, never a feature.
 */
class SonosSocket(
    /** The socket's own client for a uid's cached ip ([speakerSocketClient]); an [OkHttpClient] is a [WebSocket.Factory]. */
    private val clientFor: (ip: String, uid: String) -> WebSocket.Factory,
    /** The cached ip of a uid (`SpeakerCache.resolve`). */
    private val resolveIp: (uid: String) -> String?,
    private val clock: () -> Long,
    private val main: SocketMain,
    /** On the main thread. */
    private val onEvent: (SocketEvent) -> Unit,
    private val log: (String) -> Unit = {},
    private val parks: SocketParks = SocketParks.PROCESS,
) : SonosEventLink {
    /** What the socket is for: the uid we command on the Wi-Fi network it was asked on. */
    data class Target(val uid: String, val network: Any)

    private class Conn(val id: Int, val ws: WebSocket, val uid: String, val ip: String) {
        var opened = false
        var planHealthy = false
        var volumes: Set<String> = emptySet()
        var groupVolume = false
    }

    private var target: Target? = null
    private var conn: Conn? = null
    private var seq = 0
    private var retryToken = 0
    private var backoff = SocketBackoff()
    private val liveness = Liveness()

    /** The cached ip failed the host gate: nothing is dialled for this target. */
    private var gateRefused = false

    /** The ip this target was last dialled at (or found parked at): another one starts the refused streak over. */
    private var lastIp: String? = null

    /** This target's park was logged (the re-checks don't log it again). */
    private var parkNoted = false

    /** The ip the host gate refused ([gateRefused]; null: none cached): the cache naming it again dials nothing. */
    private var refusedIp: String? = null

    /** The last dial (the redial floor, design 151 §2.2) and each ip's last dial (the flap rule, §2.3). */
    private var lastDialAt: Long? = null
    private val dialedAt = mutableMapOf<String, Long>()

    /** The cache's last word on a uid ([cacheChanged]): a newer stamp at the same ip is a fresh topology answer. */
    private var known: Pair<String, Seen?>? = null

    @Volatile
    private var healthyNow = false

    override val healthy: Boolean get() = healthyNow

    @Volatile
    private var volumesNow: Set<String> = emptySet()

    override val volumeSubscribed: Set<String> get() = volumesNow

    @Volatile
    private var groupVolumeNow = false

    override val groupVolumeSubscribed: Boolean get() = groupVolumeNow

    /** Open, re-target or close (null). A change of the uid or of the Wi-Fi network closes the old one first. */
    fun want(next: Target?) {
        if (next == target) return
        target = next
        close("re-target")
        backoff = SocketBackoff()
        gateRefused = false
        refusedIp = null
        lastIp = null
        dialedAt.clear()
        parkNoted = false
        retryToken++
        if (next != null) connect()
    }

    /**
     * The cache's ip and stamp of [uid] changed (design 151 §2.1-§2.3, AM-115; `SpeakerCache.players`, main). Nothing
     * without a target for it, while a connection is open (it answered; if it ends, the retry reads the cache), or for
     * the ip the gate refused. Another ip than the last dial's, or any private ip after a gate refusal: a connect still
     * opening at the old one is cancelled (not counted), the backoff moved ([SocketBackoff.moved]) and the wait dropped - a
     * dial. The same ip with a stamp more than [SocketBackoff.REBOOT_GAP_S] newer while we wait to retry (a speaker back
     * after a reboot): the wait dropped, the backoff kept - a dial. Either goes at
     * once, or [SocketBackoff.REDIAL_FLOOR_MS] after the last dial. The socket never triggers discovery.
     */
    fun cacheChanged(uid: String, seen: Seen?) {
        val before = known?.takeIf { it.first == uid }?.second
        known = uid to seen
        val t = target?.takeIf { it.uid == uid } ?: return
        if (seen == null) return
        val c = conn
        if (c != null && c.opened) return
        if (gateRefused && seen.ip == refusedIp) return
        val now = clock()
        // qa L3: after a gate refusal a private ip back in the cache (the old one too) is a move - never the same-ip wait
        if (gateRefused || seen.ip != (c?.ip ?: lastIp)) {
            if (c != null) close("the speaker moved")
            gateRefused = false
            refusedIp = null
            backoff.moved(fresh = dialedAt[seen.ip]?.let { now - it < SocketBackoff.FLAP_MS } != true)
            log("sonos socket: ${t.uid} moved in the cache - redial")
        } else {
            // qa L2: every topology answer stamps it (the 60 s group watch): only a gap past REBOOT_GAP_S - answers it
            // missed, then one again - is a speaker back after a reboot
            val stamp = seen.seenAt ?: return
            val newer = before != null && before.ip == seen.ip && stamp - (before.seenAt ?: Double.NEGATIVE_INFINITY) > SocketBackoff.REBOOT_GAP_S
            // only while we wait to retry (a connect opening at this ip is still the one to wait for)
            if (!newer || c != null) return
            log("sonos socket: ${t.uid} answered a topology again - redial")
        }
        retryToken++
        val wait = lastDialAt?.let { it + SocketBackoff.REDIAL_FLOOR_MS - now } ?: 0L
        if (wait > 0) schedule(t, wait) else connect()
    }

    private fun connect() {
        val t = target ?: return
        if (conn != null || gateRefused) return
        val now = clock()
        val ip = resolveIp(t.uid)
        val url = ip?.let(::socketUrl)
        if (url == null || !socketGate(url, ip)) {
            // a public or unknown address is never dialled (design 53 §2.2): polling only, until a new target or ip
            gateRefused = true
            refusedIp = ip
            log("sonos socket: ${t.uid} has no private ip literal in the cache - not dialled")
            return
        }
        // refusals at the old address said nothing about this one (qa-53c-code 1)
        if (lastIp != null && ip != lastIp) backoff.ipChanged()
        lastIp = ip
        parks.parkedUntil(t.uid, ip, now)?.let {
            if (!parkNoted) log("sonos socket: ${t.uid} parked for ${(it - now) / 60_000} min - polling only")
            parkNoted = true
            return schedule(t, minOf(it - now, SocketBackoff.PARK_RECHECK_MS))
        }
        parkNoted = false
        lastDialAt = now
        dialedAt.entries.removeAll { now - it.value >= SocketBackoff.FLAP_MS }
        dialedAt[ip] = now
        val id = ++seq
        val request = Request.Builder()
            .url(url)
            .header("X-Sonos-Api-Key", SONOS_WS_API_KEY)
            .header("Sec-WebSocket-Protocol", SONOS_WS_PROTOCOL)
            .build()
        val ws = try {
            clientFor(ip, t.uid).newWebSocket(request, Listener(id, t.uid, ip))
        } catch (e: Exception) {
            log("sonos socket: no client (${e.javaClass.simpleName})")
            return retry(t, SocketFailure.OTHER, ip)
        }
        liveness.clear() // the last event and any debt are this connection's
        conn = Conn(id, ws, t.uid, ip)
    }

    /** Closes the connection we have (not a failure: nothing is counted). */
    private fun close(why: String) {
        val c = conn ?: return
        conn = null
        liveness.clear()
        c.ws.cancel()
        log("sonos socket: closed ($why)")
        health()
    }

    /** A failed connect at [ip]: the next try after the backoff's delay, or the park - at that ip, looked at again. */
    private fun retry(t: Target, why: SocketFailure, ip: String) {
        val delay = backoff.failed(why)
        if (delay == null) {
            parks.park(t.uid, clock() + SocketBackoff.PARK_MS, ip)
            parkNoted = true
            log("sonos socket: ${t.uid} parked for 6 h ($why) - polling only")
            return schedule(t, SocketBackoff.PARK_RECHECK_MS)
        }
        schedule(t, delay)
    }

    private fun schedule(t: Target, delayMs: Long) {
        val token = ++retryToken
        main.postDelayed(delayMs) { if (token == retryToken && target == t) connect() }
    }

    private fun health() {
        val c = conn
        volumesNow = if (c != null && c.opened) c.volumes else emptySet()
        groupVolumeNow = c != null && c.opened && c.groupVolume
        val h = c != null && c.opened && c.planHealthy
        if (h == healthyNow) return
        healthyNow = h
        log("sonos socket: ${if (h) "healthy" else "not healthy"}")
        onEvent(SocketEvent.Health(h))
    }

    // -- from the listener, on the main thread (a stale connection's word is dropped) --

    private fun opened(id: Int) {
        val c = conn?.takeIf { it.id == id } ?: return
        c.opened = true
        backoff.opened()
        log("sonos socket: open to ${c.uid}")
    }

    private fun planHealth(id: Int, healthy: Boolean) {
        val c = conn?.takeIf { it.id == id } ?: return
        c.planHealthy = healthy
        health()
    }

    /** Design 152 §5.2: the connection's acknowledged volume pushes changed. */
    private fun planVolumes(id: Int, rooms: Set<String>, group: Boolean) {
        val c = conn?.takeIf { it.id == id } ?: return
        c.volumes = rooms
        c.groupVolume = group
        health()
    }

    private fun event(id: Int, e: SocketEvent) {
        if (conn?.id != id) return
        if (e is SocketEvent.Playback && liveness.seen(e.at) && healthyNow) backoff.passed()
        onEvent(e)
    }

    private fun ended(id: Int, why: SocketFailure, detail: String) {
        val c = conn?.takeIf { it.id == id } ?: return
        conn = null
        liveness.clear()
        log("sonos socket: ended ($why: $detail)")
        health()
        target?.takeIf { it.uid == c.uid }?.let { retry(it, why, c.ip) }
    }

    /** The liveness miss, the disagreement: closed and counted as a failure. */
    private fun dead(why: String) {
        val c = conn ?: return
        c.ws.cancel()
        ended(c.id, SocketFailure.OTHER, why)
    }

    // -- the controller's hooks (main) --

    override fun owed(since: Long, answeredAt: Long) {
        if (!healthyNow) return
        if (liveness.owe(since, answeredAt)) {
            // its event came before the answer reached main: live (the backoff starts over, as in event())
            backoff.passed()
            return
        }
        val id = conn?.id ?: return
        main.postDelayed(Liveness.LIVENESS_MS + 1) {
            if (conn?.id == id && liveness.missed(clock())) dead("no event for our verb within ${Liveness.LIVENESS_MS} ms")
        }
    }

    override fun disagreed() {
        if (healthyNow) dead("two polls disagree with its state")
    }

    /** OkHttp's callbacks run on its reader thread: parse there, post to main. */
    private inner class Listener(private val id: Int, uid: String, ip: String) : WebSocketListener() {
        private val plan = SonosEvents.Plan(uid, ip)
        private var lastHealthy = false
        private var lastVolumes: Set<String> = emptySet()
        private var lastGroupVolume = false

        override fun onOpen(webSocket: WebSocket, response: Response) {
            main.post { opened(id) }
            for (c in plan.start()) webSocket.send(c)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val at = clock()
            val m = SonosEvents.parse(text) ?: return
            val step = plan.receive(m, at)
            for (c in step.commands) webSocket.send(c)
            for (e in step.events) main.post { event(id, e) }
            val h = plan.healthy
            if (h != lastHealthy) {
                lastHealthy = h
                main.post { planHealth(id, h) }
            }
            val v = plan.volumeSubscribed
            val g = plan.groupVolumeSubscribed
            if (v != lastVolumes || g != lastGroupVolume) {
                lastVolumes = v
                lastGroupVolume = g
                main.post { planVolumes(id, v, g) }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            main.post { ended(id, SocketFailure.OTHER, "closed $code") }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            // the platform wraps the trust manager's refusal (an SSLHandshakeException caused by it)
            val refusal = generateSequence(t) { it.cause }.take(8).filterIsInstance<SpeakerCertificateException>().firstOrNull()
            val why = when {
                response != null -> SocketFailure.HTTP
                t is ConnectException -> SocketFailure.REFUSED
                // a phone clock far off refuses every speaker: never parked (qa-53c-code 2)
                refusal != null && refusal.reason != CERT_DATES -> SocketFailure.REFUSED
                else -> SocketFailure.OTHER
            }
            // never the message: a platform's TLS error may quote the certificate
            val detail = response?.let { "HTTP ${it.code}" } ?: refusal?.let { "certificate refused, ${it.reason}" } ?: t.javaClass.simpleName
            main.post { ended(id, why, detail) }
        }
    }
}
