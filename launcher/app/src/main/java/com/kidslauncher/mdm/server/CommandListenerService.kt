package com.kidslauncher.mdm.server

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.kidslauncher.mdm.COMMAND_LISTENER_NOTIFICATION_ID
import com.kidslauncher.mdm.assistant.AIRPLANE_STREAM_HOLD_MS
import com.kidslauncher.mdm.assistant.airplaneHoldsStream
import com.kidslauncher.mdm.assistant.airplaneStreamReopens
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.push.BackstopAlarm
import com.kidslauncher.mdm.push.LastByteInterceptor
import com.kidslauncher.mdm.push.PushState
import com.kidslauncher.mdm.push.SSE_DROP_WAKELOCK_MS
import com.kidslauncher.mdm.push.SSE_NETWORK_SETTLE_MS
import com.kidslauncher.mdm.push.SSE_READ_TIMEOUT_MS
import com.kidslauncher.mdm.push.SyncRunner
import com.kidslauncher.mdm.push.sseDropWakeLockDue
import com.kidslauncher.mdm.push.sseReconnectOnNetwork
import com.kidslauncher.mdm.push.sseStale
import com.kidslauncher.mdm.push.syncOnSseReopen
import java.io.FileDescriptor
import java.io.PrintWriter
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources

private const val LOG_TAG = "CommandListenerService"
private const val INITIAL_RECONNECT_DELAY_MS = 5_000L
private const val MAX_RECONNECT_DELAY_MS = 60_000L
private const val NOT_ENROLLED_RETRY_DELAY_MS = 30_000L
private const val EXTRA_SYNC_REASON = "reason"

/** Design 108 §3.9: the stream's app-push event (`event: up`, `data: up`; the contract's `event`). */
const val UP_EVENT = "up"

/** One background thread for the stream's token reads (design r10, Q-6). */
private val TOKEN_READER: java.util.concurrent.Executor = java.util.concurrent.Executors.newSingleThreadExecutor()

/**
 * The process anchor (handy step 7, design 07 §2 and the decisions after QA review): an always-on
 * foreground service of type `specialUse` ("parental control enforcement" - no 6 h daily cap, and
 * allowed to start from BOOT_COMPLETED on Android 15, unlike `dataSync`). It keeps the process
 * alive (the screen on/off/unlock signals moved to the process-wide receiver in
 * `lock/PinLockRuntime` in step 10), and every background sync runs inside it
 * ([SyncRunner], with a wake lock and timeouts).
 *
 * Sync nudges arrive over the SSE stream only (design 19 removed FCM): a long-lived connection to
 * `/api/devices/commands/stream` through the embedded tailnet's SOCKS proxy, held whenever this
 * service runs. Every event is a content-free nudge. The server's keepalive comes every 240 s by
 * default, so a 300 s read timeout notices a silently dead stream while the phone is awake. Deep
 * sleep stops both that watchdog and the Handler that runs the reconnect backoff, so (design 19,
 * SSE hardening):
 * - every body read is stamped ([LastByteInterceptor], elapsed realtime); [checkStream] - on every
 *   sync request (the backstop alarm's included) and at screen-on/unlock - reconnects a stream
 *   that is down, and one that has been silent for [com.kidslauncher.mdm.push.SSE_STALE_MS]
 *   (marked down first, like any drop);
 * - the up -> down edge takes a ~30 s wake lock (at most every 10 min, released at the next open),
 *   so the 5 s and 10 s retries run even in deep sleep - after every server restart;
 * - every reopen after a drop syncs ([syncOnSseReopen]): a nudge sent while no stream was
 *   subscribed is lost - at most once per 10 min, except after a deaf stream (last byte >= 300 s
 *   ago: a read timeout or a stale stream), which always syncs.
 * The backstop alarm (15 min while the stream is down) remains the last resort (QA #8).
 *
 * The periodic backstop is [BackstopAlarm] (a while-idle alarm on elapsed realtime), not a timer
 * here: `Handler` time stops in deep sleep. One sync also runs whenever this service starts
 * (after unlock, boot, an update), catching nudges missed while the process was down.
 *
 * Never direct-boot-aware: before the first unlock nothing here may run (CE storage, tsnet, the
 * BFU lockout incidents in CLAUDE.md).
 */
class CommandListenerService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var eventSource: EventSource? = null
    private var reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
    private var stopped = false
    private val connectRunnable = Runnable { connect() }
    private var firstStart = true
    /** Elapsed realtime of the last reopen's sync (`null`: none in this process). */
    private var lastReopenSyncAt: Long? = null
    /** Elapsed realtime of the current stream's last bytes (headers or body), stamped by its
     * [LastByteInterceptor] - one per connect, so a cancelled stream can't stamp the next one. */
    private var lastByte: AtomicLong? = null
    /** The dropped stream's last bytes, for the reopen's sync rule (`null`: none recorded). */
    private var lastByteBeforeDrop: Long? = null
    private var dropWakeLock: PowerManager.WakeLock? = null
    /** When the drop wake lock was last taken (elapsed realtime). */
    private var dropWakeLockAt: Long? = null
    /** The default network as the callback last said (`networkHandle`, `null` = none) and the one the current stream
     * opened on - main thread ([sseReconnectOnNetwork]). */
    private var defaultNetwork: Long? = null
    private var streamNetwork: Long? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val networkSettled = Runnable { followNetwork() }
    /** Design 121 §4.4: elapsed realtime until which Vibb's airplane switch holds the stream closed (0 = no hold) -
     * main thread. */
    private var airplaneHoldUntil = 0L
    /** A hold that ran out is released as on success (code QA L2): never a reconnect racing the radios. */
    private val airplaneHoldEnds = Runnable { releaseAirplaneHold(airplaneOn = true) }
    /** After a successful turn-on: until when the stream waits for another network than [airplaneHeldNetwork] (0 = no
     * wait; [airplaneStreamReopens]) - main thread. */
    private var airplaneWaitUntil = 0L
    private var airplaneHeldNetwork: Long? = null
    private val airplaneWaitEnds = Runnable { followNetwork() }

    private fun airplaneHeld(): Boolean = SystemClock.elapsedRealtime() < airplaneHoldUntil

    private fun buildClient(path: ServerPath, stamp: AtomicLong, credential: DeviceCredential): OkHttpClient {
        // Security review S-M1: the path read fresh per connect - the server may be reachable only through the
        // embedded tailnet's proxy, which may come up after this service (CLAUDE.md, the "by lazy" staleness bug).
        // Design 95 §3.5: a child of the shared base ([ServerClients]), so a sync can ride this stream's connection.
        val builder = ServerClients.base(path).newBuilder()
            // The server sends a keepalive comment every SSE_KEEPALIVE_SECS (240 s by default,
            // never more); five minutes of silence means the stream is dead - reconnect.
            .readTimeout(SSE_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            // The keepalives never reach the listener: stamp every read here (design 19 hole 1).
            .addNetworkInterceptor(LastByteInterceptor { stamp.set(SystemClock.elapsedRealtime()) })
            // Design 129 §4.3: the connect carries the credential - the bearer, or the key's signature beside it (the
            // server closes the stream when the phone's credential changes, §5.6).
            .credentialInterceptor(path.baseUrl, credential)
        return builder.build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Design 134 D13: `adb shell dumpsys activity service me.vibb.launcher/com.kidslauncher.mdm.server.CommandListenerService
     * still-print` prints the place fingerprint's record (counts, levels, rounded distances - no key or position); without
     * the argument one line. Android lets only a caller holding `DUMP` (adb's shell) reach a service's dump.
     */
    override fun dump(fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        try {
            // Design 146 §6: `gps-vs` prints the GPS-vs-Wi-Fi record (counts, classes, rounded distances - no position).
            if (args?.contains("gps-vs") == true) return com.kidslauncher.mdm.places.GpsVs.dump(applicationContext, writer)
            com.kidslauncher.mdm.places.StillPrints.dump(applicationContext, writer, args)
        } catch (e: Exception) {
            writer.println("still-print: not readable now (${e.javaClass.simpleName})")
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForeground(COMMAND_LISTENER_NOTIFICATION_ID, AnchorNotification.forStart(this))
        // That first, unconditionally (ForegroundServiceDidNotStartInTimeException otherwise): the view this process
        // posted last, or the plain "Vibb One" (design 100 §2.3; it never throws and reads no CE prefs). Then the one
        // poster's refresh - the Snarveier panel when it is shown - and the time left, read from CE prefs only now (any
        // fault leaves what is up).
        running = this
        AnchorNotification.anchorStarted(this)
        try {
            AnchorNotice.refreshNow(this)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't show the time left: ${e.javaClass.simpleName}")
        }
        // The screen on/off/unlock signals (screen time, time rules, the Play window, handy's PIN
        // lock) live in PinLockRuntime since step 10 - registered for the whole process from
        // Application, not for this service's lifetime (QA 10 #4).
        connect()
        watchDefaultNetwork()
        // Design 98 §5.1: airplane mode's edges, written synchronously for the whole process.
        com.kidslauncher.mdm.assistant.AirplaneRuntime.registerEdges(applicationContext)
        BackstopAlarm.schedule(applicationContext)
        // Design 167 D10, D11: a Følg session of the cached policy resumes with its time left (offline too), and a
        // session that died leaves Location off again. Never throws.
        com.kidslauncher.mdm.follow.FollowSessions.applyCurrent(applicationContext)
        // The sync at start runs from onStartCommand (always delivered after onCreate), so a cold
        // start through requestSync runs one sync, not two.
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val start = firstStart
        firstStart = false
        if (intent?.action != ACTION_SYNC && start) {
            // One sync at every process start: catches nudges missed while we were down.
            SyncRunner.runInService(applicationContext, "start")
        }
        if (intent?.action == ACTION_DOWNLOADS) {
            // Catalog downloads (design 13) run while this foreground service holds the process.
            AppDownloads.runInService(applicationContext, intent.getStringExtra(EXTRA_SYNC_REASON) ?: "request")
        }
        if (intent?.action == ACTION_SYNC) {
            val reason = intent.getStringExtra(EXTRA_SYNC_REASON) ?: "request"
            SyncRunner.runInService(applicationContext, reason, fromRequest = true)
            // The backstop also restarts a stalled SSE reconnect loop (Handler time stops in
            // deep sleep), and a stream that went silent while it slept.
            checkStream(reason, restartAttempt = true)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopped = true
        // Design 100 Q100-L5: under the poster's lock, so no post of 1002 lands after this (one no service owns).
        synchronized(AnchorNotification.lock) {
            if (running === this) running = null
        }
        handler.removeCallbacksAndMessages(null)
        networkCallback?.let { callback ->
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback) }
        }
        networkCallback = null
        stopSse()
        releaseDropWakeLock()
        // Design 64 §4.3: the passive feed is the anchor's; the next sync's apply starts it again.
        try {
            com.kidslauncher.mdm.zones.PassiveFixes.stop(applicationContext)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't stop the passive feed", e)
        }
        // Design 124 D4: without the anchor our UID may go idle and miss the trigger - nothing vouches.
        try {
            com.kidslauncher.mdm.zones.MotionGate.anchorStopped(applicationContext)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't disarm the motion sensor", e)
        }
        super.onDestroy()
    }

    private fun stopSse() {
        connectGen++
        handler.removeCallbacks(connectRunnable)
        eventSource?.cancel()
        eventSource = null
        PushState.sseConnected = false
    }

    /**
     * Main thread. A stream that is down is reconnected now (with [restartAttempt] also one whose
     * connect attempt is still in flight - the backstop, as before); one that is up but silent for
     * [com.kidslauncher.mdm.push.SSE_STALE_MS] is marked down first ([markDown]: the reopen then
     * syncs, the wake lock and the earlier backstop apply) and reconnected.
     */
    private fun checkStream(reason: String, restartAttempt: Boolean) {
        if (stopped || airplaneHeld()) return
        if (airplaneWaitUntil != 0L) {
            // After a turn-on the network decides (code QA H1), not a sync or the screen.
            followNetwork()
            return
        }
        if (!PushState.sseConnected) {
            if (eventSource != null && !restartAttempt) return
            handler.removeCallbacks(connectRunnable)
            reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
            connect()
            return
        }
        val since = SystemClock.elapsedRealtime() - (lastByte?.get() ?: return)
        if (!sseStale(since)) return
        Log.w(LOG_TAG, "Command stream silent for ${since / 1000} s ($reason) - reconnecting")
        val stale = eventSource
        eventSource = null
        stale?.cancel()
        markDown()
        handler.removeCallbacks(connectRunnable)
        reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
        connect()
    }

    /**
     * The default network's changes (the launcher is outside the VPN in every shape, so this is the physical network its
     * sockets use), settled for [SSE_NETWORK_SETTLE_MS]: each change reaches [followNetwork] once. Main thread.
     */
    private fun watchDefaultNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = changed(network.networkHandle)

            override fun onLost(network: Network) {
                if (defaultNetwork == network.networkHandle) changed(null)
            }

            private fun changed(handle: Long?) {
                if (handle == defaultNetwork) return
                defaultNetwork = handle
                handler.removeCallbacks(networkSettled)
                handler.postDelayed(networkSettled, SSE_NETWORK_SETTLE_MS)
            }
        }
        try {
            defaultNetwork = cm.activeNetwork?.networkHandle
            cm.registerDefaultNetworkCallback(callback, handler)
            networkCallback = callback
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't watch the default network: ${e.javaClass.simpleName}")
        }
    }

    /** Main thread: the settled default network ([sseReconnectOnNetwork]). A stream on a network that is gone is
     * dropped at once - not after its 5-min read timeout - with the shared pool's connections, and opened again on the
     * new one (with no network the open fails and backs off until the next change). */
    private fun followNetwork() {
        if (stopped || airplaneHeld()) return
        if (airplaneWaitUntil != 0L) {
            val waitedOut = SystemClock.elapsedRealtime() >= airplaneWaitUntil
            val reopen = airplaneStreamReopens(true, airplaneHeldNetwork, defaultNetwork, waitedOut)
            if (reopen || waitedOut) endAirplaneWait()
            if (!reopen) return
            Log.i(LOG_TAG, "Another network after airplane mode - opening the command stream")
            reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
            connect()
            return
        }
        if (!sseReconnectOnNetwork(eventSource != null, streamNetwork, defaultNetwork)) return
        Log.i(LOG_TAG, "Default network changed - reconnecting the command stream")
        val old = eventSource
        eventSource = null
        old?.cancel()
        ServerClients.streamDropped()
        markDown()
        handler.removeCallbacks(connectRunnable)
        reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
        connect()
    }

    /** Bumped by every [connect]: a token read that comes back after a newer connect (or the stop) is dropped. */
    private var connectGen = 0

    /** The credential (design 129 §2.1) is read off the main thread (design r10, code QA Q-6: a Keystore open, and while it is unreadable
     * nothing is memoised - every 30 s retry would be a keystore2 round trip on main), then the stream opens here. */
    private fun connect() {
        if (stopped || airplaneHeld()) return
        eventSource?.cancel()
        eventSource = null
        val gen = ++connectGen
        TOKEN_READER.execute {
            val credential = try {
                DeviceCredentials.current(applicationContext)
            } catch (e: Exception) {
                null
            }
            handler.post { if (gen == connectGen && !stopped) openStream(credential) }
        }
    }

    private fun openStream(credential: DeviceCredential?) {
        val mdm = LauncherPreferences.mdm()
        val serverUrl = mdm.serverUrl()
        if (serverUrl.isNullOrBlank() || credential == null) {
            handler.postDelayed(connectRunnable, NOT_ENROLLED_RETRY_DELAY_MS)
            return
        }

        // Security review S-M1: no stream to an address the rule refuses, nor to a tailnet one while tsnet is down -
        // tried again like an unenrolled phone (the Settings edit or tsnet coming up opens it then).
        val path = serverPathNow(serverUrl)
        if (path is ServerPath.Closed) {
            handler.postDelayed(connectRunnable, NOT_ENROLLED_RETRY_DELAY_MS)
            return
        }
        val request = Request.Builder()
            .url("${path.baseUrl}api/devices/commands/stream")
            .build()

        val stamp = AtomicLong(SystemClock.elapsedRealtime())
        lastByte = stamp
        streamNetwork = defaultNetwork
        eventSource = EventSources.createFactory(buildClient(path, stamp, credential)).newEventSource(
            request,
            object : EventSourceListener() {
                override fun onOpen(eventSource: EventSource, response: Response) {
                    Log.i(LOG_TAG, "Command stream connected")
                    handler.post {
                        if (eventSource !== this@CommandListenerService.eventSource || stopped) return@post
                        reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
                        val wasDown = !PushState.sseConnected
                        PushState.sseConnected = true
                        releaseDropWakeLock()
                        // Catch nudges missed while the stream was down or deaf (design 19,
                        // qa-19-code #2); the sync re-arms the backstop.
                        val now = SystemClock.elapsedRealtime()
                        val sinceSync = lastReopenSyncAt?.let { now - it }
                        val sinceLastByte = lastByteBeforeDrop?.let { now - it }
                        // Design 108 §2.2: every reopen pulls the app-push queue once (a no-op while UP is off).
                        if (wasDown) com.kidslauncher.mdm.push.up.UpRuntime.requestPull(applicationContext, "sse_open")
                        if (wasDown && syncOnSseReopen(sinceSync, sinceLastByte)) {
                            SyncRunner.request(applicationContext, "sse_open")
                            lastReopenSyncAt = now
                        }
                        lastByteBeforeDrop = null
                    }
                }

                override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                    // Design 108 §5.5: `up` (app push's queue has messages) pulls them, nothing else; every other event
                    // is today's content-free sync nudge.
                    if (type == UP_EVENT) {
                        com.kidslauncher.mdm.push.up.UpRuntime.requestPull(applicationContext, "sse")
                        return
                    }
                    Log.i(LOG_TAG, "Command stream nudge received, syncing early")
                    SyncRunner.request(applicationContext, "sse")
                }

                override fun onClosed(eventSource: EventSource) {
                    Log.i(LOG_TAG, "Command stream closed, reconnecting")
                    handler.post { streamDown(eventSource) }
                }

                override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                    Log.w(LOG_TAG, "Command stream connection failed, reconnecting", t)
                    handler.post { streamDown(eventSource) }
                }
            },
        )
    }

    /** Main thread. Ignores callbacks of a stream we already replaced or stopped. */
    private fun streamDown(source: EventSource) {
        if (source !== eventSource) return
        eventSource = null
        // Design 95 §3.5: the shared pool's idle connections go with the stream, so no sync waits on a dead one.
        ServerClients.streamDropped()
        markDown()
        scheduleReconnect()
    }

    /**
     * Main thread. The bookkeeping of a drop, on the up -> down edge only: the old stream's last
     * bytes kept for the reopen's sync rule, the wake lock for the first retries
     * (hole 3), and the backstop moved earlier - only ever earlier (15 min): a flapping stream must
     * not keep pushing it out until it never fires.
     */
    private fun markDown() {
        val wasUp = PushState.sseConnected
        PushState.sseConnected = false
        if (!wasUp) return
        lastByteBeforeDrop = lastByte?.get()
        takeDropWakeLock()
        BackstopAlarm.schedule(applicationContext, afterSync = false)
    }

    private fun takeDropWakeLock() {
        val now = SystemClock.elapsedRealtime()
        if (!sseDropWakeLockDue(dropWakeLockAt, now)) return
        try {
            val lock = dropWakeLock ?: getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kidslauncher:sse_reconnect")
                ?.apply { setReferenceCounted(false) }
                ?.also { dropWakeLock = it }
            lock?.acquire(SSE_DROP_WAKELOCK_MS)
            dropWakeLockAt = now
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't take the reconnect wake lock", e)
        }
    }

    private fun releaseDropWakeLock() {
        try {
            dropWakeLock?.takeIf { it.isHeld }?.release()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't release the reconnect wake lock", e)
        }
    }

    private fun scheduleReconnect() {
        if (stopped || airplaneHeld()) return
        handler.removeCallbacks(connectRunnable)
        handler.postDelayed(connectRunnable, reconnectDelayMs)
        // Exponential backoff so a server that's genuinely down isn't hammered.
        reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(MAX_RECONNECT_DELAY_MS)
    }

    /**
     * Main thread. Design 121 §4.4: before Vibb's switch turns airplane mode on, the stream is cancelled when airplane
     * mode will take its network ([airplaneHoldsStream]) - an RST_STREAM on the pooled HTTP/2 connection, which stays
     * for the turn-on's `going_on` report, so the front has the close before the report's answer - and its reconnect is
     * held until the route ends. No drop bookkeeping: no reconnect wake lock, no earlier backstop.
     */
    private fun holdForAirplane(wifiKept: Boolean?): Boolean {
        // The stream's network, or the default one while it is down (a reconnect then would race the radios).
        val network = if (eventSource != null) streamNetwork else defaultNetwork
        if (stopped || !airplaneHoldsStream(onWifi(network), wifiKept)) return false
        airplaneHoldUntil = SystemClock.elapsedRealtime() + AIRPLANE_STREAM_HOLD_MS
        airplaneHeldNetwork = network
        endAirplaneWait()
        handler.removeCallbacks(airplaneHoldEnds)
        handler.postDelayed(airplaneHoldEnds, AIRPLANE_STREAM_HOLD_MS)
        handler.removeCallbacks(connectRunnable)
        connectGen++
        val source = eventSource
        eventSource = null
        source?.cancel()
        if (PushState.sseConnected) lastByteBeforeDrop = lastByte?.get()
        PushState.sseConnected = false
        Log.i(LOG_TAG, "Command stream closed for airplane mode")
        return true
    }

    /**
     * Main thread: the route ended (or the hold ran out, as on success). After a failure the stream opens again at
     * once; after a success it waits for another network than the held one ([airplaneStreamReopens], code QA H1) - the
     * network callback, or [followNetwork] now and once the wait is over.
     */
    private fun releaseAirplaneHold(airplaneOn: Boolean) {
        handler.removeCallbacks(airplaneHoldEnds)
        if (airplaneHoldUntil == 0L && airplaneWaitUntil == 0L) return
        airplaneHoldUntil = 0L
        reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
        if (!airplaneOn) {
            endAirplaneWait()
            checkStream("airplane", restartAttempt = true)
            return
        }
        if (airplaneWaitUntil == 0L) {
            airplaneWaitUntil = SystemClock.elapsedRealtime() + AIRPLANE_STREAM_HOLD_MS
            handler.postDelayed(airplaneWaitEnds, AIRPLANE_STREAM_HOLD_MS)
        }
        followNetwork()
    }

    private fun endAirplaneWait() {
        airplaneWaitUntil = 0L
        handler.removeCallbacks(airplaneWaitEnds)
    }

    /** Whether the network with this handle is Wi-Fi (unknown: no). */
    private fun onWifi(handle: Long?): Boolean = try {
        handle != null && getSystemService(ConnectivityManager::class.java)
            ?.getNetworkCapabilities(Network.fromNetworkHandle(handle))
            ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
    } catch (e: Exception) {
        false
    }

    companion object {
        const val ACTION_SYNC = "com.kidslauncher.mdm.action.SYNC"
        const val ACTION_DOWNLOADS = "com.kidslauncher.mdm.action.DOWNLOADS"

        /** The live instance, for [checkStream]. Same process only. */
        @Volatile
        private var running: CommandListenerService? = null

        /** The anchor runs in this process (design r13 §2.3, design 100 §2.2: its notification is posted only then). */
        val isRunning: Boolean get() = running != null

        /**
         * At screen-on/unlock (`PinLockRuntime`'s process-wide receiver, design 19 QA #2d): costs
         * nothing, and that is when a lift or a lock matters - reconnects a stream that is down
         * (unless a connect attempt is in flight) or silent too long. A no-op while the anchor
         * isn't running.
         */
        fun checkStream(reason: String) {
            val service = running ?: return
            service.handler.post { service.checkStream(reason, restartAttempt = false) }
        }

        /**
         * Design 121 §4.4, from the airplane route's thread before its `going_on` report: closes the stream and holds
         * its reconnect when airplane mode will take its network ([holdForAirplane]); waits for the main thread, 1 s at
         * most. Returns whether it holds - then [releaseAirplaneHold] when the route ends. A no-op without the anchor.
         */
        fun holdForAirplane(wifiKept: Boolean?): Boolean {
            val service = running ?: return false
            val held = java.util.concurrent.atomic.AtomicBoolean(false)
            val done = java.util.concurrent.CountDownLatch(1)
            service.handler.post {
                held.set(service.holdForAirplane(wifiKept))
                done.countDown()
            }
            if (!done.await(1, TimeUnit.SECONDS)) {
                // Code QA L1: the close may land after the report; the hold's own timer releases it then.
                Log.w(LOG_TAG, "The main thread didn't close the command stream within 1 s - the report goes first")
            }
            return held.get()
        }

        /** The airplane route ended, airplane mode [airplaneOn] or not ([releaseAirplaneHold]). */
        fun releaseAirplaneHold(airplaneOn: Boolean) {
            val service = running ?: return
            service.handler.post { service.releaseAirplaneHold(airplaneOn) }
        }

        /** Starts the anchor (a no-op if it runs). Safe to call repeatedly. */
        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, CommandListenerService::class.java))
        }

        /** Starts the anchor if needed and has it run a sync ([SyncRunner]). A device owner may
         * start a foreground service from the background. */
        fun requestSync(context: Context, reason: String): Boolean = try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, CommandListenerService::class.java).setAction(ACTION_SYNC).putExtra(EXTRA_SYNC_REASON, reason),
            )
            true
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't start the anchor service for a sync", e)
            false
        }

        /** Starts the anchor if needed and has it run the download runner ([AppDownloads]): the
         * foreground service keeps the process's network in Doze (design 13 QA #5). */
        fun requestDownloads(context: Context, reason: String): Boolean = try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, CommandListenerService::class.java).setAction(ACTION_DOWNLOADS).putExtra(EXTRA_SYNC_REASON, reason),
            )
            true
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't start the anchor service for the downloads", e)
            false
        }
    }
}
