package com.kidslauncher.mdm.portal

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.CaptivePortal
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.telecom.TelecomManager
import android.util.Log
import com.kidslauncher.mdm.logins.CaptivePortalPolicy
import com.kidslauncher.mdm.logins.portalPolicyOf
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.BootClock
import com.kidslauncher.mdm.server.LockReason
import com.kidslauncher.mdm.server.RestrictionsPause
import com.kidslauncher.mdm.server.ServerUrlVerdict
import com.kidslauncher.mdm.server.currentPolicyDecision
import com.kidslauncher.mdm.server.serverUrlVerdict
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

private const val LOG_TAG = "PortalRuntime"
/** The main process's own preferences (the file keeps design 102's first name): the grants, the sessions, the boot. */
private const val PREFS = "portal_budget"
private const val KEY_GRANTS = "grants"
/** The daily count's state until 2026-11-18: its grant fields carried into [KEY_GRANTS] once, then removed. */
private const val KEY_OLD_BUDGET = "budget"
private const val KEY_SESSIONS = "sessions"
private const val KEY_BOOT = "records_boot"
/** Rev 6: the last Wi-Fi connection that had its window (`<network handle>@<boot count>`): no auto-open on it again. */
private const val KEY_SPENT = "spent_connection"

/** Rev 6: a window started this recently counts as open, before its session file is written (an auto-open and a tap
 * on Home's line in the same second start one window). */
private const val START_GRACE_MS = 5_000L

/** Code QA M1: an unlock's auto-open waits this long, so Vibb's lock has left LOCKED and its leave's Home is up. */
private const val UNLOCK_SETTLE_MS = 1_000L

/** Android's own probe URL: the binderless start's first load, which the portal intercepts and redirects (§3.2). */
const val ANDROID_PROBE_URL = "http://connectivitycheck.gstatic.com/generate_204"

/** The window tells the main process its session is in (`sessions/<opened_ms>.json`): an explicit broadcast to the
 * non-exported [PortalSessionReceiver]. */
const val ACTION_SESSION_DONE = "com.kidslauncher.mdm.portal.SESSION_DONE"

/** Vibb One tells the window to close now (the PIN lock, Part A off, a pause's end): a broadcast to this package only,
 * which the window's receiver takes as not exported (R2-M4). */
const val ACTION_CLOSE_WINDOW = "com.kidslauncher.mdm.portal.CLOSE_WINDOW"

/** The opening a new window's start is for ([PortalSnapshot.openedMs], §6dc's Low 1). */
const val EXTRA_OPENED_MS = "com.kidslauncher.mdm.portal.OPENED_MS"

/** An opening's time is up ([PortalDueReceiver], §6dc's Low 2). */
const val ACTION_WINDOW_DUE = "com.kidslauncher.mdm.portal.WINDOW_DUE"

/** The due alarm fires this long after the opening's time, so a running window ends itself first, with its line. */
private const val DUE_GRACE_MS = 5_000L

/** A close Vibb One sent is checked this long after: a window that didn't hear it (frozen) is ended by the main process. */
private const val UNHEARD_MS = 5_000L

private const val DUE_REQUEST = 1026

/**
 * Design 102 Part A in Vibb One's main process: the parent's grants ([PortalGrants], in this process's own
 * preferences), the sessions the window sent back (the report's last 10), the reopen's records, the snapshot each
 * opening starts from, the captive Wi-Fi Home and the Wi-Fi page show ([wifi]), and the report.
 */
object PortalRuntime {
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    /** The captive Wi-Fi now: its network, whether it is `CAPTIVE_PORTAL` and not `VALIDATED`, and its SSID. */
    data class WifiNow(val network: Network?, val captive: Boolean, val validated: Boolean, val ssid: String?)

    @Volatile
    private var wifiNow = WifiNow(null, captive = false, validated = false, ssid = null)

    fun wifi(): WifiNow = wifiNow

    @Volatile
    private var appContext: Context? = null

    /** The pause ended ([RestrictionsPause.clear]): a window opened in it closes (its snapshot's end is the fallback). */
    fun pauseEnded() {
        appContext?.let { closeWindow(it, "pause") }
    }

    fun addListener(listener: () -> Unit) { listeners += listener }
    fun removeListener(listener: () -> Unit) { listeners -= listener }

    /** From `Application.initRest`: drops the reopen's records of an earlier boot (R3-L3), and watches the Wi-Fi
     * networks for Home's line and the Wi-Fi page. Never throws. */
    fun start(context: Context) {
        val app = context.applicationContext
        appContext = app
        try {
            val prefs = prefs(app)
            val boot = BootClock.bootCount()
            if (prefs.getInt(KEY_BOOT, Int.MIN_VALUE) != boot) {
                PortalFiles.revisit(app.noBackupFilesDir).delete()
                prefs.edit().putInt(KEY_BOOT, boot).apply()
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't drop the old records: ${e.javaClass.simpleName}")
        }
        try {
            val cm = app.getSystemService(ConnectivityManager::class.java)
            val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
            cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val captive = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                    val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    val ssid = (caps.transportInfo as? WifiInfo)?.ssid?.let(::cleanSsid)
                    set(WifiNow(network, captive && !validated, validated, ssid))
                }

                override fun onLost(network: Network) {
                    if (wifiNow.network == network) set(WifiNow(null, captive = false, validated = false, ssid = null))
                }
            }, Handler(Looper.getMainLooper()))
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't watch the Wi-Fi: ${e.javaClass.simpleName}")
        }
        // Rev 6: a captive Wi-Fi found while the screen was off or locked opens its window at the next unlock - decided
        // [UNLOCK_SETTLE_MS] after it, so Vibb's own lock has dispatched its Unlocked and its leave has brought Home first
        // (code QA M1: this receiver is registered before PinLockRuntime's and ran ahead of it). USER_PRESENT is
        // SystemUI's, from its own uid, so EXPORTED (a protected broadcast: no app can send it; design 59's bug 1);
        // SCREEN_ON covers a phone with no keyguard at all; the lock's own leave of LOCKED is the third trigger.
        try {
            val wake = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == Intent.ACTION_USER_PRESENT || intent.action == Intent.ACTION_SCREEN_ON) autoOpenAfterUnlock("unlock")
                }
            }
            app.registerReceiver(wake, IntentFilter(Intent.ACTION_USER_PRESENT), Context.RECEIVER_EXPORTED)
            app.registerReceiver(wake, IntentFilter(Intent.ACTION_SCREEN_ON), Context.RECEIVER_NOT_EXPORTED)
            com.kidslauncher.mdm.lock.PinLockRuntime.addModeListener {
                if (!com.kidslauncher.mdm.lock.PinLockRuntime.chromeLocked) autoOpenAfterUnlock("the lock left")
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't watch the unlock: ${e.javaClass.simpleName}")
        }
    }

    private fun set(now: WifiNow) {
        if (now == wifiNow) return
        wifiNow = now
        listeners.forEach { it() }
        if (now.captive) autoOpenSoon("captive")
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** Rev 6: one auto-open decision at a time, off the main thread (it may run Vibb's https check). */
    private val autoRunner = Executors.newSingleThreadExecutor { r -> Thread(r, "portal-auto").apply { isDaemon = true } }

    private fun autoOpenSoon(why: String) {
        val app = appContext ?: return
        if (!wifiNow.captive) return
        autoRunner.execute { autoOpen(app, why) }
    }

    /** An unlock's decision, once the lock's leave and Home's start have landed (code QA M1). Main thread. */
    private fun autoOpenAfterUnlock(why: String) {
        if (!wifiNow.captive) return
        main.postDelayed({ autoOpenSoon(why) }, UNLOCK_SETTLE_MS)
    }

    /** This Wi-Fi connection's key: the `Network` handle (a reconnect is a new one) with the boot count (netIds restart
     * at boot). */
    private fun connectionKey(net: Network): String = "${net.networkHandle}@${BootClock.bootCount()}"

    /** The connection has had its window (any start, auto or the kid's): it never opens by itself again. */
    private fun spend(context: Context, net: Network) {
        prefs(context).edit().putString(KEY_SPENT, connectionKey(net)).apply()
    }

    private fun autoInput(context: Context, net: Network, passes: Boolean?): AutoOpenInput {
        val policy = policy()
        val now = wifiNow
        return AutoOpenInput(
            partOn = policy.enabled && entryEnabled(context),
            captive = now.network == net && now.captive,
            spent = prefs(context).getString(KEY_SPENT, null) == connectionKey(net),
            screenOn = context.getSystemService(PowerManager::class.java)?.isInteractive == true,
            keyguard = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false,
            locked = com.kidslauncher.mdm.lock.PinLockRuntime.chromeLocked,
            timeRule = runCatching { LauncherPreferences.mdm().lockReason() != LockReason.NONE }.getOrDefault(true),
            inCall = inCall(context),
            windowOpen = windowOpen(context),
            requireCode = policy.requireCode,
            pause = RestrictionsPause.isActive(),
            grantLeft = grantLeft(grants(context, policy)),
            passes = passes,
        )
    }

    /**
     * A call on, ringing or a VoIP call: ours; the audio mode (no permission needed: a call, a ring, VoIP, call
     * screening, a call or VoIP redirect); and, while READ_PHONE_STATE is held (self-granted only while calls are
     * managed), any call Telecom knows of - a refused read is yes. Without the permission only the audio mode tells, so
     * a system dialer's vibrate-only ring is not seen.
     */
    private fun inCall(context: Context): Boolean {
        if (com.kidslauncher.mdm.calls.OngoingCalls.hasLiveCall) return true
        if (context.getSystemService(AudioManager::class.java)?.mode in CALL_MODES) return true
        if (context.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return false
        return try {
            context.getSystemService(TelecomManager::class.java)?.isInCall != false
        } catch (e: SecurityException) {
            true
        }
    }

    private val CALL_MODES = setOf(
        AudioManager.MODE_IN_CALL,
        AudioManager.MODE_IN_COMMUNICATION,
        AudioManager.MODE_RINGTONE,
        AudioManager.MODE_CALL_SCREENING,
        AudioManager.MODE_CALL_REDIRECT,
        AudioManager.MODE_COMMUNICATION_REDIRECT,
    )

    /** Rev 6 ([portalAutoOpen]): the captive connection's window, by itself, once. On [autoRunner]. */
    private fun autoOpen(app: Context, why: String) {
        try {
            val net = wifiNow.network ?: return
            var step = portalAutoOpen(autoInput(app, net, null))
            if (step == AutoOpen.Check) {
                val passes = PortalCheck(net, serverCheckUrl()).passes()
                step = portalAutoOpen(autoInput(app, net, passes))
            }
            when (val s = step) {
                AutoOpen.Spent -> spend(app, net)
                is AutoOpen.Open -> {
                    val ssid = wifiNow.takeIf { it.network == net }?.ssid
                    val opened = prepareOpening(app, net, PortalKind.SIGN_IN, "vibb", s.approved, ANDROID_PROBE_URL, null, ssid, null)
                    if (opened == null) {
                        Log.i(LOG_TAG, "auto-open ($why): a window started meanwhile")
                        return
                    }
                    main.post {
                        try {
                            app.startActivity(windowIntent(app, net, null, opened))
                        } catch (e: Exception) {
                            Log.w(LOG_TAG, "The auto-open's start failed: ${e.javaClass.simpleName}")
                        }
                    }
                    main.postDelayed({ autoRunner.execute { checkStarted(app, net, opened) } }, START_GRACE_MS)
                }
                else -> Unit
            }
            if (step != AutoOpen.None) Log.i(LOG_TAG, "auto-open ($why): ${step.javaClass.simpleName}")
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The auto-open failed: ${e.javaClass.simpleName}")
        }
    }

    /** Code QA L1: a background start Android refused is silent. No session of [openedMs] after [START_GRACE_MS] (an
     * open file, or one already folded into the report): the connection isn't spent and no start holds the slot. An
     * auto-open takes no grant (code QA M2), so nothing else is given back. */
    private fun checkStarted(app: Context, net: Network, openedMs: Long) {
        try {
            val started = PortalFiles.session(app.noBackupFilesDir, openedMs).exists() || sessions(app).any { it.openedMs == openedMs }
            if (started) return
            synchronized(this) {
                if (prefs(app).getString(KEY_SPENT, null) == connectionKey(net)) prefs(app).edit().remove(KEY_SPENT).apply()
                lastStart = 0L
            }
            Log.w(LOG_TAG, "auto-open not started")
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The auto-open's start check failed: ${e.javaClass.simpleName}")
        }
    }

    /**
     * One opening's main-process half, off the main thread, under this object's lock (code QA L2: the entry and the
     * auto-open never both start a window; [take] and [grants] hold the same lock): one window at a time read again,
     * the start stamped, a grant's opening taken (a killed window has used it), the snapshot written, a sign-in's
     * connection spent (rev 6), the opening's due alarm armed (§6dc's Low 2). The snapshot's `openedMs`, or `null` when
     * a window is open or starting - the caller then brings it forward. The caller starts [windowIntent] with it.
     */
    @Synchronized
    fun prepareOpening(
        context: Context,
        net: Network,
        kind: PortalKind,
        start: String,
        approved: String,
        url: String,
        recordedSite: String?,
        ssid: String?,
        userAgent: String?,
    ): Long? {
        if (windowOpen(context)) return null
        lastStart = SystemClock.elapsedRealtime()
        take(context, approved)
        val snapshot = snapshotFor(context, kind, start, approved, url, recordedSite, ssid, userAgent)
        writeSnapshot(context, snapshot)
        if (kind == PortalKind.SIGN_IN) spend(context, net)
        // From the opening's elapsed start, as the window's own minutes (code QA L2): the window always ends first.
        val dueMs = portalDueMs(snapshot.openedMs, snapshot.minutes, snapshot.pauseEndMs)
        armDue(context, snapshot.openedElapsed + (dueMs - snapshot.openedMs) + DUE_GRACE_MS)
        return snapshot.openedMs
    }

    @Volatile
    private var lastStart = 0L

    /**
     * §6dc's Low 2: the opening's end from the main process at [at] (`elapsedRealtime`, [DUE_GRACE_MS] after the
     * opening's due time) - a window in the background is frozen by Android's app freezer and its own 1 s timer stops.
     * Exact and while idle with `USE_EXACT_ALARM`, as `TimeRuleAlarm` and the torch. One alarm: one window at a time,
     * [endDue] ends every open session that is due and re-arms for the earliest one still open.
     */
    private fun armDue(context: Context, at: Long) {
        try {
            val alarms = context.getSystemService(AlarmManager::class.java) ?: return
            if (alarms.canScheduleExactAlarms()) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, dueIntent(context))
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, dueIntent(context))
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't arm the window's end: ${e.javaClass.simpleName}")
        }
    }

    private fun dueIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context.applicationContext,
        DUE_REQUEST,
        Intent(context.applicationContext, PortalDueReceiver::class.java).setAction(ACTION_WINDOW_DUE),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /**
     * §6dc's Low 2: every open session that is due at [atMs] ([portalDue]) is ended here, in the main process - its
     * window is frozen in the background (or its close broadcast is held while `:portal` is cached), so it can't end
     * itself. The file is written first; then `:portal` is ended and its Recents card removed, but only when no other
     * session is still open and no start is in flight ([START_GRACE_MS]) - the main process's side of the live-window
     * count (code QA L3): a newer window in the same process stays. With `:portal` gone already the outcome is `lost`.
     * Then folded and reported, as [PortalSessionReceiver]. Each session counts to its own minutes (code QA L1), and the
     * alarm is armed again for the earliest session still open (the minutes raised, a clock step, a late alarm). Off the
     * main thread.
     */
    @Synchronized
    fun endDue(context: Context, atMs: Long, closeAll: Boolean) {
        try {
            val noBackup = context.noBackupFilesDir
            val minutes = policy().minutes
            val pauseOn = RestrictionsPause.isActive()
            val running = portalRunning(context)
            var ended = 0
            for (file in PortalFiles.readSessions(noBackup)) {
                val due = portalDue(file, atMs, minutes, pauseOn, closeAll) ?: continue
                PortalFiles.writeSession(noBackup, file.copy(closedMs = due.closedMs, outcome = if (running) due.outcome else "lost"))
                ended++
            }
            if (ended > 0) {
                val now = System.currentTimeMillis()
                val starting = lastStart != 0L && SystemClock.elapsedRealtime() - lastStart < START_GRACE_MS
                val open = PortalFiles.readSessions(noBackup).any { sessionOpen(it, now, minutes) }
                if (!starting && !open) endPortal(context)
                Log.i(LOG_TAG, "ended $ended window(s) from the main process${if (open || starting) ", another still open" else ""}")
                fold(context)
                com.kidslauncher.mdm.push.SyncRunner.request(context, "portal_session")
            }
            PortalFiles.readSessions(noBackup).filter { it.closedMs == null }.minOfOrNull { sessionDueMs(it, minutes) }?.let { dueMs ->
                armDue(context, SystemClock.elapsedRealtime() + (dueMs - System.currentTimeMillis()).coerceAtLeast(0L) + DUE_GRACE_MS)
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't end a due window: ${e.javaClass.simpleName}")
        }
    }

    /** `:portal` ended from the main process (a process of this app's own uid), and the window's Recents card with it:
     * a dead card would only restore a window that opens nothing (§6dc's Low 1). */
    private fun endPortal(context: Context) {
        val am = context.getSystemService(ActivityManager::class.java) ?: return
        runCatching {
            am.runningAppProcesses?.filter { isPortalProcess(it.processName) }?.forEach { android.os.Process.killProcess(it.pid) }
        }.onFailure { Log.w(LOG_TAG, "Couldn't end the window's process: ${it.javaClass.simpleName}") }
        val window = PortalWindowActivity::class.java.name
        for (task in runCatching { am.appTasks }.getOrDefault(emptyList())) {
            runCatching { if (task.taskInfo.baseIntent.component?.className == window) task.finishAndRemoveTask() }
        }
    }

    /** A new window in a task of its own (rev 6: its own affinity, so Home doesn't end it and any entry finds it);
     * MULTIPLE_TASK, so a window still showing its end line is never reused for a new opening. [openedMs] names the
     * opening (§6dc's Low 1): the window takes the snapshot only when it is that opening's. */
    fun windowIntent(context: Context, net: Network, portal: CaptivePortal?, openedMs: Long): Intent =
        Intent(context, PortalWindowActivity::class.java)
            .putExtra(ConnectivityManager.EXTRA_NETWORK, net)
            .putExtra(EXTRA_OPENED_MS, openedMs)
            .apply { portal?.let { putExtra(ConnectivityManager.EXTRA_CAPTIVE_PORTAL, it) } }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)

    /** The open window's task brought to the front from any task (rev 6, §6db's Low 1): NEW_TASK finds the window's
     * task by its component and affinity and moves it forward, no new instance (the same component and no data). With
     * no such task a stray instance starts and finishes at once (no network extra), as before. */
    fun forwardIntent(context: Context): Intent =
        Intent(context, PortalWindowActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun entryEnabled(context: Context): Boolean = try {
        context.packageManager.getComponentEnabledSetting(ComponentName(context, CaptivePortalEntry::class.java)) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    } catch (e: Exception) {
        false
    }

    /** An SSID as Android gives it, quotes off; `null` when unknown (`<unknown ssid>`, no Location). */
    fun cleanSsid(raw: String?): String? {
        val s = raw?.trim()?.removeSurrounding("\"") ?: return null
        return s.takeIf { it.isNotEmpty() && it != UNKNOWN_SSID }
    }

    private const val UNKNOWN_SSID = "<unknown ssid>"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun policy(): CaptivePortalPolicy = portalPolicyOf(runCatching { currentPolicyDecision().policy }.getOrNull())

    /** The grants now (the date, the policy's counter), stored again when they moved. */
    @Synchronized
    fun grants(context: Context, policy: CaptivePortalPolicy = policy()): PortalGrants {
        val prefs = prefs(context)
        val stored = storedGrants(prefs.getString(KEY_GRANTS, null), prefs.getString(KEY_OLD_BUDGET, null))
        val grants = grantsToday(stored, LocalDate.now(), policy.grant)
        if (grants != stored || prefs.contains(KEY_OLD_BUDGET)) save(context, grants)
        return grants
    }

    private fun save(context: Context, grants: PortalGrants) {
        prefs(context).edit()
            .putString(KEY_GRANTS, PortalJson.encodeToString(PortalGrantsJson.serializer(), PortalGrantsJson.of(grants)))
            .remove(KEY_OLD_BUDGET)
            .commit()
    }

    /** A grant's opening taken at the entry, before the start (a killed window has used it). */
    @Synchronized
    fun take(context: Context, approved: String) {
        save(context, takeGrant(grants(context), approved))
    }

    /** One window at a time (R3-L5): read from the session files, not from memory - and a start of the last few
     * seconds whose window hasn't written its file yet (rev 6). An open file counts only while `:portal` runs (code QA
     * L4: a window killed in the background for memory leaves its file open; the next window closes it as `lost`). */
    fun windowOpen(context: Context): Boolean {
        val started = lastStart
        if (started != 0L && SystemClock.elapsedRealtime() - started < START_GRACE_MS) return true
        val minutes = policy().minutes
        val now = System.currentTimeMillis()
        return PortalFiles.readSessions(context.noBackupFilesDir).any { sessionOpen(it, now, minutes) } && portalRunning(context)
    }

    /** This app's `:portal` process is alive (our own processes are always listed). Can't tell is yes. */
    private fun portalRunning(context: Context): Boolean = try {
        context.getSystemService(ActivityManager::class.java)?.runningAppProcesses
            ?.any { isPortalProcess(it.processName) } ?: true
    } catch (e: Exception) {
        true
    }

    /** The approval's inputs now (§3.2), but the network's and the check's, which the entry reads itself. */
    fun approveInput(context: Context, kind: PortalKind, networkOk: Boolean, passes: Boolean): ApproveInput {
        val policy = policy()
        return ApproveInput(
            kind = kind,
            networkOk = networkOk,
            passes = passes,
            locked = com.kidslauncher.mdm.lock.PinLockRuntime.chromeLocked,
            windowOpen = windowOpen(context),
            requireCode = policy.requireCode,
            pause = RestrictionsPause.isActive(),
            grantLeft = grantLeft(grants(context, policy)),
        )
    }

    /** The Wi-Fi page's row and Home's line for the connected Wi-Fi (§3.6). */
    fun row(context: Context): WifiPortalRow {
        val policy = policy()
        if (!policy.enabled) return WifiPortalRow.NONE
        val now = wifiNow
        return wifiRowState(
            partOn = true,
            captive = now.captive,
            revisit = now.network != null && !now.captive && revisitRecord(context, now) != null,
        )
    }

    /** Today's record matching the connected Wi-Fi ([revisitMatches]). */
    fun revisitRecord(context: Context, now: WifiNow = wifiNow): RevisitRecord? {
        val records = readRecords(context)
        return records.firstOrNull {
            revisitMatches(it, LocalDate.now().toString(), BootClock.bootCount(), now.network?.networkHandle, now.ssid)
        }
    }

    private fun readRecords(context: Context): List<RevisitRecord> = runCatching {
        PortalJson.decodeFromString(ListSerializer(RevisitRecordJson.serializer()), PortalFiles.revisit(context.noBackupFilesDir).readText())
            .map { it.record() }
            .filter { it.date == LocalDate.now().toString() }
    }.getOrDefault(emptyList())

    /** Part A off: every record goes (§3.8), and an open window closes. */
    fun partOff(context: Context) {
        PortalFiles.revisit(context.noBackupFilesDir).delete()
        closeWindow(context, "off")
    }

    /** Vibb One → the window: close now (R2-M4). Always sent (code QA M2: a pause window outlives its minutes): this
     * package only, to a receiver that isn't exported; no window running, nobody hears it. Android holds a broadcast to
     * a cached `:portal` until it runs again (§6dc's Low 2), so [UNHEARD_MS] later the main process ends what is still
     * open itself ([endDue]): any window for the lock and Part A off, a pause's window (and one past its minutes) for a
     * pause's end. */
    fun closeWindow(context: Context, why: String) {
        try {
            context.sendBroadcast(Intent(ACTION_CLOSE_WINDOW).setPackage(context.packageName).putExtra("why", why))
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't tell the window to close: ${e.javaClass.simpleName}")
        }
        val app = context.applicationContext
        val sentAt = System.currentTimeMillis()
        main.postDelayed({ autoRunner.execute { endDue(app, sentAt, closeAll = why != "pause") } }, UNHEARD_MS)
    }

    /** The snapshot for one opening, written before the window starts. */
    fun writeSnapshot(context: Context, snapshot: PortalSnapshot) {
        PortalFiles.write(PortalFiles.snapshot(context.noBackupFilesDir), PortalJson.encodeToString(PortalSnapshot.serializer(), snapshot))
    }

    /** The phone's own server as one operator of the https check: a public `https://` address only (R3-L4). */
    fun serverCheckUrl(): String? = runCatching { LauncherPreferences.mdm().serverUrl() }.getOrNull()
        ?.takeIf { serverUrlVerdict(it) == ServerUrlVerdict.HTTPS }

    /** The snapshot's fields this process knows: the filter, the pause, the lists, the server's check. */
    fun snapshotFor(
        context: Context,
        kind: PortalKind,
        start: String,
        approved: String,
        url: String,
        recordedSite: String?,
        network: String?,
        userAgent: String?,
    ): PortalSnapshot {
        val policy = policy()
        val decision = runCatching { currentPolicyDecision().policy }.getOrNull()
        val pause = RestrictionsPause.isActive()
        // Both clocks read together: the opening's one start (code QA L2).
        val openedMs = System.currentTimeMillis()
        val openedElapsed = SystemClock.elapsedRealtime()
        return PortalSnapshot(
            openedMs = openedMs,
            kind = kind.wire,
            start = start,
            approved = approved,
            url = url,
            recordedSite = recordedSite,
            network = network,
            userAgent = userAgent,
            minutes = policy.minutes,
            pauseEndMs = if (pause) LauncherPreferences.mdm().restrictionsPausedUntil() else null,
            filterOn = !pause && (decision?.vpnFilterEnabled ?: true),
            blocklistPath = File(context.filesDir, "dns_blocklist.tsv").absolutePath,
            spotify = runCatching { com.kidslauncher.mdm.music.musicSpotify(decision?.music) }.getOrDefault(false),
            serverCheckUrl = serverCheckUrl(),
            openedElapsed = openedElapsed,
        )
    }

    /**
     * The sessions the window sent back, folded in: each ended file into the report's last 10; a working sign-in's first
     * page into the reopen's records (§3.8); a file that never ended within its minutes is `lost` at its minutes' end.
     * Called by [PortalSessionReceiver] and before each report.
     */
    @Synchronized
    fun fold(context: Context) {
        val noBackup = context.noBackupFilesDir
        val policy = policy()
        val now = System.currentTimeMillis()
        for (file in PortalFiles.readSessions(noBackup)) {
            if (sessionOpen(file, now, policy.minutes)) continue
            val ended = if (file.closedMs == null) {
                file.copy(closedMs = sessionDueMs(file, policy.minutes), outcome = file.outcome ?: "lost")
            } else {
                file
            }
            addSession(context, ended)
            if (ended.kind == PortalKind.SIGN_IN.wire && (ended.outcome == "validated" || ended.outcome == "passes")) {
                keepRecord(context, ended)
            }
            PortalFiles.session(noBackup, file.openedMs).delete()
        }
    }

    private fun addSession(context: Context, ended: PortalSessionFile) {
        val list = sessions(context).filter { it.openedMs != ended.openedMs } + PortalSession(
            openedMs = ended.openedMs,
            closedMs = ended.closedMs,
            network = ended.network,
            firstHost = ended.firstHost,
            outcome = ended.outcome ?: "closed",
            visited = ended.visited.take(20),
            visitedCount = maxOf(ended.visitedCount, ended.visited.size),
            blockedHosts = ended.blockedHosts.take(10),
            blockedFrames = ended.blockedFrames.take(10),
            start = ended.start,
            approved = ended.approved,
        )
        prefs(context).edit().putString(KEY_SESSIONS, PortalJson.encodeToString(ListSerializer(PortalSession.serializer()), list.takeLast(10))).commit()
    }

    private fun sessions(context: Context): List<PortalSession> = runCatching {
        PortalJson.decodeFromString(ListSerializer(PortalSession.serializer()), prefs(context).getString(KEY_SESSIONS, "[]")!!)
    }.getOrDefault(emptyList())

    /** The record (§3.8): the first page's URL and only its site, the network's identity read now (the session's end),
     * with the boot count; never logged. */
    private fun keepRecord(context: Context, ended: PortalSessionFile) {
        val url = ended.firstUrl ?: return
        val site = ended.firstSite ?: return
        val now = wifiNow
        val record = RevisitRecord(
            url = url,
            site = site,
            ssid = now.ssid ?: ended.network,
            handle = now.network?.networkHandle ?: return,
            bootCount = BootClock.bootCount(),
            date = LocalDate.now().toString(),
        )
        val records = readRecords(context).filter { it.handle != record.handle && (it.ssid == null || it.ssid != record.ssid) } + record
        PortalFiles.write(
            PortalFiles.revisit(context.noBackupFilesDir),
            PortalJson.encodeToString(ListSerializer(RevisitRecordJson.serializer()), records.map(RevisitRecordJson::of)),
        )
    }

    /** Who handles Android's sign-in intent now: Vibb's entry, Android's own app (Part A off), or another. */
    fun handler(context: Context): String = try {
        val resolved = context.packageManager.resolveActivity(Intent(ConnectivityManager.ACTION_CAPTIVE_PORTAL_SIGN_IN), PackageManager.MATCH_DEFAULT_ONLY)
        when (resolved?.activityInfo?.packageName) {
            context.packageName -> "vibb"
            null -> "other"
            else -> if (resolved.activityInfo.packageName.contains("captiveportallogin")) "system" else "other"
        }
    } catch (e: Exception) {
        "other"
    }

    /** The report's `captive_portal` (§6.2); `null` when it can't be read. */
    fun report(context: Context): CaptivePortalReport? = try {
        fold(context)
        grants(context) // keeps the counter seen current, so a grant after this is one (a fresh state takes it as seen)
        CaptivePortalReport(
            handler = handler(context),
            parentCodeSet = com.kidslauncher.mdm.server.ParentPin.status(context).configured,
            sessions = sessions(context),
        )
    } catch (e: Exception) {
        Log.w(LOG_TAG, "The report failed: ${e.javaClass.simpleName}")
        null
    }

    /** The entry component, enabled with Part A (off: Android's own handler is the only one; `DONT_KILL_APP`). */
    fun setEntryEnabled(context: Context, on: Boolean) {
        val component = ComponentName(context, CaptivePortalEntry::class.java)
        val state = if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        try {
            if (context.packageManager.getComponentEnabledSetting(component) != state) {
                context.packageManager.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
                if (!on) partOff(context)
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't switch the sign-in entry: ${e.javaClass.simpleName}")
        }
    }
}

/** [PortalGrants] as stored. */
@kotlinx.serialization.Serializable
internal data class PortalGrantsJson(
    val date: String,
    val left: Int,
    val seen: Long,
) {
    fun grants() = PortalGrants(date, left, seen)

    companion object {
        fun of(g: PortalGrants) = PortalGrantsJson(g.date, g.left, g.seen)
    }
}

/** The stored grants: the `grants` pref, else the daily count's old `budget` pref's grant fields (today's unused grants
 * handed over once), else `null` (a fresh state); a malformed pref is `null`. Pure, `PortalRulesTest`. */
internal fun storedGrants(grantsJson: String?, oldBudgetJson: String?): PortalGrants? =
    grantsJson?.let { runCatching { PortalJson.decodeFromString(PortalGrantsJson.serializer(), it).grants() }.getOrNull() }
        ?: oldBudgetJson?.let { runCatching { PortalJson.decodeFromString(OldBudgetJson.serializer(), it).grants() }.getOrNull() }

/** The daily count's stored state until 2026-11-18, read once for its grant fields (an update keeps a grant). */
@kotlinx.serialization.Serializable
internal data class OldBudgetJson(
    val date: String,
    val grantUsed: Int = 0,
    val grantOpenings: Int = 0,
    val grantSeen: Long = 0L,
) {
    fun grants() = PortalGrants(date, (grantUsed - grantOpenings).coerceAtLeast(0), grantSeen)
}

/** [RevisitRecord] as stored in `revisit.json`. */
@kotlinx.serialization.Serializable
internal data class RevisitRecordJson(
    val url: String,
    val site: String,
    val ssid: String? = null,
    val handle: Long,
    val bootCount: Int,
    val date: String,
) {
    fun record() = RevisitRecord(url, site, ssid, handle, bootCount, date)

    companion object {
        fun of(r: RevisitRecord) = RevisitRecordJson(r.url, r.site, r.ssid, r.handle, r.bootCount, r.date)
    }
}
