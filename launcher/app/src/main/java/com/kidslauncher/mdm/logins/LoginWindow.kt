package com.kidslauncher.mdm.logins

import android.app.Activity
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.kidslauncher.mdm.server.MdmDeviceAdminReceiver
import com.kidslauncher.mdm.server.BootClock
import com.kidslauncher.mdm.server.ServerJson
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

private const val LOG_TAG = "LoginWindow"
private const val PREFS = "login_window"
private const val KEY_RECORD = "record"
private const val KEY_LAST = "last_window"
private const val KEY_REFUSED = "refused"
/** Design 156 D1: the login mode's record ([ModeRecord]) and its spent grant ([ModeSpent]). */
private const val KEY_MODE = "mode"
private const val KEY_MODE_SPENT = "mode_spent"
/** Design 156 §15 (a): device-protected, readable before the first unlock - the process that let Chrome out for a
 * login ("boot:pid:start", nothing secret), while a record may still hold it. */
private const val BOOT_PREFS = "login_window_boot"
private const val KEY_CHROME_OUT = "chrome_out"
const val ACTION_LOGIN_WINDOW_CHECK = "me.vibb.launcher.action.LOGIN_WINDOW_CHECK"
const val ACTION_LOGIN_MODE_CHECK = "me.vibb.launcher.action.LOGIN_MODE_CHECK"

/**
 * Design 119 §4.4: the login window - Chrome unhidden for one login, the anchor ([LinkGateActivity]) under its tab, and
 * every way it ends. The record ([WindowRecord]) has a small lock of its own (M3), never the enforcer's: opening holds it
 * across "write the record, unhide Chrome", closing across "delete the record, hide Chrome", and the apply re-checks the
 * record under it right before its own Chrome step ([chromeStep]). Each holds it for one or two `dpm` calls.
 *
 * Fail closed (L5): the record names its boot and main process, so a restart's apply ([duringApply]) ends a window the
 * dead process held (`stale`) and hides Chrome; an inexact elapsed alarm ([LoginWindowReceiver]) is the timer's backstop.
 */
object LoginWindow {
    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    /** The anchors under open tabs (main thread only). */
    private val anchors = mutableListOf<WeakReference<Activity>>()

    /** The grace's start (§4.4, M4), `null` while none runs - in memory: a restart ends the window anyway. */
    @Volatile
    private var graceSince: Long? = null

    /** Rev 4 (design 119b §11, Q3): the close grace's start - ✕ or Back on Vibb's tab - `null` while none runs. In memory
     * like [graceSince]: a restart ends the window `stale` anyway, and the 5 minutes' alarm wakes a dead process. */
    @Volatile
    private var closedSince: Long? = null

    /** Rev 4: the screen-off watch of an open window (the worker only, [syncScreenWatch]) - the window's, not the anchor's,
     * since the close grace has no anchor. */
    private var screenWatch: BroadcastReceiver? = null

    private val tick = Runnable { worker.execute { appContext?.let { check(it) } } }

    @Volatile
    private var appContext: Context? = null

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** This main process: its pid and start, so a record of an earlier process is told apart. */
    fun processToken(): String = "${Process.myPid()}:${Process.getStartElapsedRealtime()}"

    // --- design 156 §15 (a): Chrome out, known before the first unlock ---

    private fun bootPrefs(context: Context) =
        context.applicationContext.createDeviceProtectedStorageContext().getSharedPreferences(BOOT_PREFS, Context.MODE_PRIVATE)

    /** Code QA L2: once per process (its first use is after `BootClock.init`), so a boot count read that fails later
     * can't make this process miss its own marker. */
    private val chromeOutOwner: String by lazy { "${BootClock.bootCount()}:${processToken()}" }

    /** Under the lock, before every unhide for a login: this process named as the one Chrome is out for (`commit()`, so
     * a reboot right after finds it). False when it couldn't be written - the unhide doesn't happen then. */
    private fun markChromeOutLocked(context: Context): Boolean = try {
        bootPrefs(context).edit().putString(KEY_CHROME_OUT, chromeOutOwner).commit()
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Couldn't mark Chrome out: ${e.javaClass.simpleName}")
        false
    }

    /** Under the lock, after a record's removal: the marker goes once neither record is left and Chrome is hidden again
     * (or a pause keeps every app out) - code QA L1: an end whose hide failed keeps it, so the next start hides. */
    private fun settleChromeOutLocked(context: Context) {
        if (readRecord(context) != null || readMode(context) != null) return
        try {
            if (!liftedNow() && !dpm(context).isApplicationHidden(admin(context), CHROME_PACKAGE)) {
                Log.w(LOG_TAG, "Chrome is still out after a login's end: the marker stays for the next start")
                return
            }
            bootPrefs(context).edit().remove(KEY_CHROME_OUT).commit()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't settle the Chrome-out marker: ${e.javaClass.simpleName}")
        }
    }

    /** At the main process's start, before anything can open a window ([chromeHiddenAtStart]): Chrome hidden when an
     * earlier process or boot left it out - before the first unlock too (`LOCKED_BOOT_COMPLETED` starts the process).
     * The marker goes once the hide holds; the records themselves end `stale` once they can be read. A pause is
     * unreadable early in a start (before the unlock, or before the preferences load on a same-boot restart): Chrome is
     * hidden then, and the next apply in a pause unhides it (code QA L3). */
    private fun hideLeftOutLocked(context: Context) {
        var unreadable = false
        val marker = try {
            bootPrefs(context).getString(KEY_CHROME_OUT, null)
        } catch (e: Exception) {
            unreadable = true
            null
        }
        if (!chromeHiddenAtStart(marker, unreadable, chromeOutOwner, liftedNow())) return
        val hidden = try {
            dpm(context).setApplicationHidden(admin(context), CHROME_PACKAGE, true) ||
                dpm(context).isApplicationHidden(admin(context), CHROME_PACKAGE)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't hide Chrome at the start: ${e.javaClass.simpleName}")
            false
        }
        Log.i(LOG_TAG, "Chrome was left out for a login by an earlier process: hidden $hidden")
        if (hidden && marker != null) {
            try {
                bootPrefs(context).edit().remove(KEY_CHROME_OUT).commit()
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Couldn't clear the Chrome-out marker: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun readRecord(context: Context): WindowRecord? = try {
        prefs(context).getString(KEY_RECORD, null)?.let { ServerJson.decodeFromString(WindowRecord.serializer(), it) }
    } catch (e: Exception) {
        null
    }

    /** A window is open in this process now (the plan's input, §4.2). */
    fun isOpen(context: Context): Boolean = synchronized(lock) { openLocked(context) }

    /** Design 119b rev 3 (§10): [block] with [isOpen] read under the window's lock - the apply's gate and stub switch
     * (`LinkGateRuntime.afterLoop`), so a window's opening or end, which switch the stub under the same lock, can't fall
     * between the read and the switch. */
    fun <T> underLock(context: Context, block: (open: Boolean) -> T): T = synchronized(lock) { block(openLocked(context)) }

    /** Design 156 D1: "open" is either record - the link window's or the login mode's. */
    private fun openLocked(context: Context): Boolean = linkOpenLocked(context) || modeOpenLocked(context)

    /** The link window's record alone counts open. */
    private fun linkOpenLocked(context: Context): Boolean {
        val record = readRecord(context) ?: return false
        val step = loginWindowStep(record, graceSince, WindowEvent.CHECK, SystemClock.elapsedRealtime(), BootClock.bootCount(), processToken(), closedSince)
        return loginWindowCountsOpen(step.end)
    }

    // --- design 156: the login mode ---

    private fun readMode(context: Context): ModeRecord? = try {
        prefs(context).getString(KEY_MODE, null)?.let { ServerJson.decodeFromString(ModeRecord.serializer(), it) }
    } catch (e: Exception) {
        null
    }

    /** The mode's record alone counts open (no end due). */
    private fun modeOpenLocked(context: Context): Boolean {
        val mode = readMode(context) ?: return false
        return loginModeCheck(mode, SystemClock.elapsedRealtime(), BootClock.bootCount(), processToken()) == null
    }

    /** The mode is open now (the plan's Play services pin, D13; the kid's card). */
    fun modeOpen(context: Context): Boolean = synchronized(lock) { modeOpenLocked(context) }

    /** The open mode's end on the wall clock (the kid's "Åpen til 14:12"), `null` while none is open. */
    fun modeEndsMs(context: Context): Long? = synchronized(lock) {
        val mode = readMode(context)?.takeIf { modeOpenLocked(context) } ?: return@synchronized null
        mode.openedMs + (mode.endsElapsed - mode.openedElapsed)
    }

    /** The report's `mode_spent` (§5). */
    fun modeSpent(context: Context): ModeSpent? = try {
        prefs(context).getString(KEY_MODE_SPENT, null)?.let { ServerJson.decodeFromString(ModeSpent.serializer(), it) }
    } catch (e: Exception) {
        null
    }

    private fun writeSpent(context: Context, spent: ModeSpent) {
        prefs(context).edit().putString(KEY_MODE_SPENT, ServerJson.encodeToString(ModeSpent.serializer(), spent)).commit()
    }

    private val modeTick = Runnable { worker.execute { appContext?.let { modeCheck(it) } } }

    private fun trustedNowMs(): Long? = try {
        com.kidslauncher.mdm.server.TrustedClock.read().takeIf { it.trust != com.kidslauncher.mdm.server.ClockTrust.NONE }?.ms
    } catch (e: Exception) {
        null
    }

    /**
     * §5, from `AppEnforcer.applyHeld` right after [duringApply] (so the plan reads the mode): [loginModeStep] over the
     * policy's [grant] under the window's lock - an opening writes the spent record first (`commit()`, so a crash or a
     * reboot never opens the same grant twice), then the record, then unhides Chrome (a refused unhide removes the record
     * and marks the grant ended); the stub is left to the same apply's `afterLoop`. [allowed] is D9's, [ruleEnds] the
     * link window's own rule ([loginWindowRuleEnds]).
     */
    fun syncMode(context: Context, grant: ModeGrant?, allowed: Boolean, ruleEnds: Boolean) {
        appContext = context.applicationContext
        var end: String? = null
        var scheduled = false
        synchronized(lock) {
            val now = SystemClock.elapsedRealtime()
            val step = loginModeStep(
                readMode(context), grant, modeSpent(context)?.grant, allowed, ruleEnds, now, com.kidslauncher.mdm.server.TrustedClock.nowMs(),
                trustedNowMs(), BootClock.bootCount(), processToken(),
            )
            when (step) {
                ModeStep.None -> Unit
                is ModeStep.End -> end = step.end
                is ModeStep.Extend -> {
                    writeSpent(context, ModeSpent(step.record.grant, ended = false))
                    prefs(context).edit().putString(KEY_MODE, ServerJson.encodeToString(ModeRecord.serializer(), step.record)).commit()
                    Log.i(LOG_TAG, "The login mode extended to a newer grant")
                    scheduled = true
                }
                is ModeStep.Open -> {
                    writeSpent(context, ModeSpent(step.record.grant, ended = false))
                    prefs(context).edit().putString(KEY_MODE, ServerJson.encodeToString(ModeRecord.serializer(), step.record)).commit()
                    // §15 (a): the device-protected marker first, so a reboot finds Chrome out before the unlock.
                    val ok = markChromeOutLocked(context) && try {
                        dpm(context).setApplicationHidden(admin(context), CHROME_PACKAGE, false) ||
                            !dpm(context).isApplicationHidden(admin(context), CHROME_PACKAGE)
                    } catch (e: Exception) {
                        Log.w(LOG_TAG, "Couldn't unhide Chrome for the login mode: ${e.javaClass.simpleName}")
                        false
                    }
                    if (ok) {
                        Log.i(LOG_TAG, "The login mode is open")
                        scheduled = true
                    } else {
                        prefs(context).edit().remove(KEY_MODE).commit()
                        writeSpent(context, ModeSpent(step.record.grant, ended = true))
                        settleChromeOutLocked(context)
                    }
                }
            }
        }
        end?.let { endMode(context.applicationContext, it, fromApply = true) }
        if (scheduled) {
            scheduleMode(context)
            LoginAskEvents.changed()
        }
    }

    /** The checks with no policy (the mode's tick, its alarm, the screen-on, the process start): `stale`, `timeout` -
     * decided under the lock by [endMode] itself (code QA L1: an extension written between a check and its end is never
     * ended). [applyInline] (the alarm, code QA L2): the apply after an end runs on the caller's thread. */
    private fun modeCheck(context: Context, applyInline: Boolean = false) {
        if (!endMode(context, null, fromApply = false, applyInline = applyInline)) scheduleMode(context)
    }

    /** Design 156 §5: the screen-on steps the mode (a mode past its end never shows Chrome after a wake). */
    fun modeScreenOn(context: Context) {
        val app = context.applicationContext
        appContext = app
        worker.execute {
            try {
                modeCheck(app)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "The screen-on's mode check failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * The mode's end (119's shape): the record deleted, Chrome hidden unless the link record is open (or a pause has
     * every app out), the spent record `ended`, a sync asked. Outside the apply ([fromApply] false) the stub comes back
     * ([stubAfterWindow]) and an offline apply runs (D13: Play services off the kiosk list at once), after the lock - on
     * the caller's thread with [applyInline] (code QA L2: the alarm's receiver, before its `finish()`), else on its own.
     * [end] `null`: the policy-free checks ([loginModeCheck]) decide under the lock, so a record extended meanwhile is
     * kept (code QA L1). True when the mode ended.
     */
    private fun endMode(context: Context, end: String?, fromApply: Boolean, applyInline: Boolean = false): Boolean {
        val ended = synchronized(lock) {
            val mode = readMode(context) ?: return@synchronized null
            val why = end ?: loginModeCheck(mode, SystemClock.elapsedRealtime(), BootClock.bootCount(), processToken())
                ?: return@synchronized null
            prefs(context).edit().remove(KEY_MODE).commit()
            writeSpent(context, ModeSpent(mode.grant, ended = true))
            if (chromeHiddenAtEnd(linkOpenLocked(context), liftedNow())) {
                try {
                    dpm(context).setApplicationHidden(admin(context), CHROME_PACKAGE, true)
                } catch (e: Exception) {
                    Log.w(LOG_TAG, "Couldn't hide Chrome at the mode's end: ${e.javaClass.simpleName}")
                }
            }
            settleChromeOutLocked(context)
            why
        } ?: return false
        Log.i(LOG_TAG, "The login mode ended: $ended")
        main.removeCallbacks(modeTick)
        cancelModeAlarm(context)
        LoginAskEvents.changed()
        com.kidslauncher.mdm.push.SyncRunner.request(context, "login_mode")
        if (!fromApply) {
            stubAfterWindow(context)
            val apply = Runnable {
                try {
                    com.kidslauncher.mdm.server.AppEnforcer.applyCurrent(context)
                } catch (e: Exception) {
                    Log.w(LOG_TAG, "The apply after the mode's end failed: ${e.javaClass.simpleName}")
                }
            }
            // Else its own thread: the apply may wait for a running pass, and the window's worker steps the link window.
            if (applyInline) apply.run() else Thread(apply).start()
        }
        return true
    }

    private fun scheduleMode(context: Context) {
        val mode = synchronized(lock) { readMode(context) } ?: return
        main.removeCallbacks(modeTick)
        main.postDelayed(modeTick, (mode.endsElapsed - SystemClock.elapsedRealtime()).coerceAtLeast(0L) + 50L)
        try {
            val am = context.getSystemService(AlarmManager::class.java) ?: return
            // Inexact, no exact-alarm permission (§5): the handler is the timer, this wakes a dozing or dead process;
            // the screen-on step backs it.
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, mode.endsElapsed + 1_000L, modeAlarm(context))
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't set the mode's alarm: ${e.javaClass.simpleName}")
        }
    }

    private fun modeAlarm(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, 9902,
        Intent(context, LoginWindowReceiver::class.java).setAction(ACTION_LOGIN_MODE_CHECK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun cancelModeAlarm(context: Context) {
        try {
            context.getSystemService(AlarmManager::class.java)?.cancel(modeAlarm(context))
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't cancel the mode's alarm: ${e.javaClass.simpleName}")
        }
    }

    /** The mode's alarm: checked now (a `timeout` ends it), the apply that takes Play services off the kiosk list run
     * here, inside the receiver's `goAsync` (code QA L2: never on a bare thread after `finish()` in a dozing process). */
    internal fun onModeAlarm(context: Context) {
        appContext = context.applicationContext
        modeCheck(context.applicationContext, applyInline = true)
    }

    private fun dpm(context: Context) = context.getSystemService(DevicePolicyManager::class.java)
    private fun admin(context: Context) = ComponentName(context, MdmDeviceAdminReceiver::class.java)

    /**
     * §4.4 step 1, on the gate's worker: the record written (a second link keeps the first's opening) and Chrome unhidden,
     * under the window's lock. Returns whether Chrome is out; a refused unhide removes the record again.
     *
     * Code QA L2: [stillAllowed] - the gate's conditions read again under the lock (the role ready, no lock, no pause, no
     * update window): an apply between the gate's decision and here may have turned the role off, and its
     * [duringApply] saw no record then. Cheap reads only: the lock is held for them.
     */
    fun open(context: Context, session: Boolean, stillAllowed: () -> Boolean): Boolean {
        appContext = context.applicationContext
        // Rev 4 code QA nit: a refused unhide under a window that was already open ends that window through the end
        // path (its `last_window`, Chrome hidden, the anchors, the stub), not by a bare removal of its record.
        var endOpen = false
        val opened = synchronized(lock) {
            if (!stillAllowed()) {
                Log.i(LOG_TAG, "No login window: its conditions changed before it opened")
                return@synchronized false
            }
            val now = SystemClock.elapsedRealtime()
            val existing = readRecord(context)
            val record = windowOpenRecord(existing, now, System.currentTimeMillis(), BootClock.bootCount(), processToken(), session)
            prefs(context).edit().putString(KEY_RECORD, ServerJson.encodeToString(WindowRecord.serializer(), record)).commit()
            // Design 156 §15 (a): the device-protected marker first, so a reboot finds Chrome out before the unlock.
            val ok = markChromeOutLocked(context) && try {
                dpm(context).setApplicationHidden(admin(context), CHROME_PACKAGE, false) ||
                    !dpm(context).isApplicationHidden(admin(context), CHROME_PACKAGE)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Couldn't unhide Chrome: ${e.javaClass.simpleName}")
                false
            }
            if (!ok) {
                if (existing != null && record.openedElapsed == existing.openedElapsed) endOpen = true
                else {
                    prefs(context).edit().remove(KEY_RECORD).commit()
                    settleChromeOutLocked(context)
                }
            }
            // Rev 4: a new tab through the gate during the close grace keeps the window - under the lock, so a step
            // can't end the window on the old close grace between the record and here.
            if (ok) {
                graceSince = null
                closedSince = null
            }
            // Design 119b rev 3 (§10): the stub off while the window is open, before the gate starts the tab - Chrome is
            // the only provider then, so an app's own next tab has the app as its client.
            if (ok) LinkGateRuntime.switchStub(context, on = false)
            ok
        }
        if (opened) {
            schedule(context)
            Log.i(LOG_TAG, "A login window is open")
        }
        if (endOpen) step(context.applicationContext, WindowEvent.RULE)
        return opened
    }

    /** The record's session flag, after the bind's answer (H2: `false` when it didn't come within 2 s). */
    fun sessionHeld(context: Context, held: Boolean) = synchronized(lock) {
        val record = readRecord(context) ?: return@synchronized
        if (record.session != held) {
            prefs(context).edit().putString(KEY_RECORD, ServerJson.encodeToString(WindowRecord.serializer(), record.copy(session = held))).commit()
        }
    }

    /** An event on the open window (any thread): the grace follows it, an end closes the window. */
    fun event(context: Context, event: WindowEvent) {
        val app = context.applicationContext
        worker.execute { step(app, event) }
    }

    /** [event] now, on the caller's thread (the apply's `rule`/`tightened`, before it hides Chrome itself). Design 156:
     * the login mode ends with them too (`rule`, `tightened`). */
    fun eventNow(context: Context, event: WindowEvent) {
        step(context.applicationContext, event, fromApply = true)
        when (event) {
            WindowEvent.RULE -> endMode(context.applicationContext, "rule", fromApply = true)
            WindowEvent.TIGHTENED -> endMode(context.applicationContext, "tightened", fromApply = true)
            else -> Unit
        }
    }

    private fun check(context: Context) = step(context, WindowEvent.CHECK)

    /**
     * [fromApply]: the apply's own end (`duringApply`, [eventNow]) - its `afterLoop` switches the stub later in the same
     * pass, so the end leaves it (one hash change, not two). [front]: design 119b rev 3's front read (code QA M) for a
     * `left` - or rev 4's `closed`, the close grace run out - that waited for it ([graceAsksFront],
     * [loginGraceAfterFront]); `null` asks for one first.
     */
    private fun step(context: Context, event: WindowEvent, fromApply: Boolean = false, front: GraceFront? = null) {
        var ask = false
        val ended: Pair<WindowRecord, String>? = synchronized(lock) {
            val record = readRecord(context) ?: return@synchronized null
            val now = SystemClock.elapsedRealtime()
            var result = loginWindowStep(record, graceSince, event, now, BootClock.bootCount(), processToken(), closedSince)
            val due = result.end
            if (due != null && graceAsksFront(due, event)) {
                if (front == null) {
                    ask = true
                    return@synchronized null
                }
                result = loginGraceAfterFront(front, event, now, due)
                if (result.end == null) Log.i(LOG_TAG, "The $due grace ran out with ${front.name.lowercase()} in front: the window kept")
            }
            val end = result.end
            if (end == null) {
                graceSince = result.graceSince
                closedSince = result.closedSince
                null
            } else {
                // Delete the record, then hide Chrome - its process, its tab and any full Chrome task end. Not in a pause or
                // the override (code QA M2): every app is unhidden then, Chrome too; the pause's end hides it.
                prefs(context).edit().remove(KEY_RECORD).commit()
                graceSince = null
                closedSince = null
                // Design 156 D1: Chrome stays out while the login mode is open.
                if (chromeHiddenAtEnd(modeOpenLocked(context), liftedNow())) {
                    try {
                        dpm(context).setApplicationHidden(admin(context), CHROME_PACKAGE, true)
                    } catch (e: Exception) {
                        Log.w(LOG_TAG, "Couldn't hide Chrome at the window's end: ${e.javaClass.simpleName}")
                    }
                }
                settleChromeOutLocked(context)
                record to end
            }
        }
        if (ask) {
            // No timer meanwhile: the answer steps the window again (the 5 minutes' alarm stays the backstop).
            askFront(context, event)
            return
        }
        if (ended == null) {
            schedule(context)
            return
        }
        val (record, end) = ended
        Log.i(LOG_TAG, "The login window ended: $end")
        val last = LastWindow(record.openedMs, System.currentTimeMillis(), end, record.session)
        prefs(context).edit().putString(KEY_LAST, ServerJson.encodeToString(LastWindow.serializer(), last)).apply()
        main.removeCallbacks(tick)
        cancelAlarm(context)
        main.post { finishAnchors() }
        worker.execute { syncScreenWatch(context) }
        com.kidslauncher.mdm.push.SyncRunner.request(context, "login_window")
        if (!fromApply) stubAfterWindow(context)
    }

    /**
     * Rev 3 (code QA M): design 144's front read ([com.kidslauncher.mdm.lock.FrontReads], usage events, held for the fold
     * only) for a grace that ran out; the answer steps the window on its worker. A read that can't start counts as no
     * usage access: the window ends `left`, as before.
     */
    private fun askFront(context: Context, event: WindowEvent) {
        try {
            com.kidslauncher.mdm.lock.FrontReads.read(context) { state ->
                val front = graceFrontOf(state)
                worker.execute { step(context, event, front = front) }
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't read the front: ${e.javaClass.simpleName}")
            worker.execute { step(context, event, front = GraceFront.NO_ACCESS) }
        }
    }

    /**
     * Design 119b rev 3 (§10): after a window's end (not the apply's), the stub back to [customTabsStubOn] at once, not
     * at the next apply - read and set under the window's lock (code QA L1: a pause starting between a read outside it
     * and the switch would leave the stub on in the pause), unless a new window opened meanwhile (that one keeps it off).
     * Cheap reads: the gate's component, the pause, the cached policy. Last in [step], and never throws (code QA nit:
     * the alarm's receiver runs it on a bare thread).
     */
    private fun stubAfterWindow(context: Context) {
        try {
            synchronized(lock) {
                if (!openLocked(context)) {
                    val on = customTabsStubOn(LinkGateRuntime.enabled(context) && !liftedNow(), LinkGateRuntime.loginRole(), windowOpen = false)
                    LinkGateRuntime.switchStub(context, on)
                }
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't switch the stub after the window: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Rev 4 (worker only): the screen-off watch follows [isOpen] - on while a window is open, the close grace included
     * (no anchor then), off once it ended. Reads the state, so the order of the posts doesn't matter. The screen off
     * with a secure lock ends the window `locked`. Synced at each [schedule] (the opening, every step that keeps the
     * window) and at the end, so a registration that failed is tried again at the window's next step; the grace and the
     * 5 minutes bound a window without the watch.
     */
    private fun syncScreenWatch(context: Context) {
        // Design 156 D4: the link window's watch alone - the screen lock never ends the login mode.
        val open = try {
            synchronized(lock) { linkOpenLocked(context) }
        } catch (e: Exception) {
            false
        }
        val held = screenWatch
        if (open && held == null) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != Intent.ACTION_SCREEN_OFF) return
                    val keyguard = context.getSystemService(KeyguardManager::class.java)
                    if (keyguard?.isDeviceSecure == true || keyguard?.isKeyguardLocked == true) event(context, WindowEvent.SCREEN_LOCKED)
                }
            }
            try {
                ContextCompat.registerReceiver(context, receiver, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
                screenWatch = receiver
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Couldn't watch the screen: ${e.javaClass.simpleName}")
            }
        } else if (!open && held != null) {
            screenWatch = null
            try {
                context.unregisterReceiver(held)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Couldn't stop the screen watch: ${e.javaClass.simpleName}")
            }
        }
    }

    /** A pause or the parent code's override is on: every restriction lifted, Chrome unhidden with every app. */
    private fun liftedNow(): Boolean = try {
        com.kidslauncher.mdm.server.RestrictionsPause.isActive() || com.kidslauncher.mdm.server.OfflineOverride.isActive()
    } catch (e: Exception) {
        false
    }

    /**
     * From `AppEnforcer.applyHeld`, on its thread: a window that is over (`stale` after a restart or a reboot,
     * `timeout`; a run-out grace, `left` or rev 4's `closed`, after its front read) ends - with Chrome hidden - and one
     * whose rule no longer holds ends `rule` ([ruleEnds]: a time rule, the role off or not ready, the gate off, Play's
     * update window, a pause's start or end).
     */
    fun duringApply(context: Context, ruleEnds: Boolean) {
        appContext = context.applicationContext
        step(context.applicationContext, if (ruleEnds) WindowEvent.RULE else WindowEvent.CHECK, fromApply = true)
    }

    /**
     * The apply's Chrome hide step for the login role (§4.2, M3): under the window's lock, Chrome hidden unless a window
     * is open now - whatever the plan read a moment earlier - or Play's update window is in force ([updateWindow], code
     * QA M1). Returns `setApplicationHidden`'s answer.
     */
    fun chromeStep(context: Context, dpm: DevicePolicyManager, admin: ComponentName, updateWindow: Boolean): Boolean = synchronized(lock) {
        dpm.setApplicationHidden(admin, CHROME_PACKAGE, loginChromeHidden(true, openLocked(context), updateWindow))
    }

    /** [enforceOnNewPackage][com.kidslauncher.mdm.server.AppEnforcer.enforceOnNewPackage]'s check: the role's Chrome
     * reappeared (the window's own unhide, the update window's, a Play update) - hidden again under the lock unless a
     * window is open or the update window is in force; also the screen-on's hide after the update window (M1). */
    fun chromeAppeared(context: Context, dpm: DevicePolicyManager, admin: ComponentName, updateWindow: Boolean) = synchronized(lock) {
        if (loginChromeHidden(true, openLocked(context), updateWindow)) {
            try {
                dpm.setApplicationHidden(admin, CHROME_PACKAGE, true)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Couldn't hide Chrome: ${e.javaClass.simpleName}")
            }
        }
    }

    /** At the main process's start (L5): a record of an earlier process or boot ends (`stale`), Chrome hidden - and
     * first, from the device-protected marker, Chrome hidden before the first unlock (design 156 §15 (a)). */
    fun atProcessStart(context: Context) {
        val app = context.applicationContext
        appContext = app
        worker.execute {
            try {
                // Design 156 §15 (a): first, and before the first unlock too - the records below can't be read then.
                synchronized(lock) { hideLeftOutLocked(app) }
            } catch (e: Exception) {
                Log.w(LOG_TAG, "The start's Chrome check failed: ${e.javaClass.simpleName}")
            }
            try {
                if (synchronized(lock) { readRecord(app) } != null) check(app)
                // Design 156 §5: a mode of an earlier process or boot ends `stale` here (never reopened: its grant is
                // spent).
                modeCheck(app)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "The start's window check failed: ${e.javaClass.simpleName}")
            }
        }
    }

    // --- the anchors ---

    fun anchorStarted(activity: Activity) {
        anchors.removeAll { it.get() == null || it.get() === activity }
        anchors += WeakReference(activity)
    }

    fun anchorGone(activity: Activity) {
        anchors.removeAll { it.get() == null || it.get() === activity }
    }

    /** Main thread: every anchor finishes; one that is its own task's root (a `NEW_TASK` caller, L3) takes the task. */
    private fun finishAnchors() {
        val live = anchors.mapNotNull { it.get() }
        anchors.clear()
        for (anchor in live) {
            if (anchor.isFinishing) continue
            (anchor as? LinkGateActivity)?.endedByWindow()
            if (anchor.isTaskRoot) anchor.finishAndRemoveTask() else anchor.finish()
        }
    }

    // --- the timer and its backstop ---

    private fun schedule(context: Context) {
        val app = context.applicationContext
        worker.execute { syncScreenWatch(app) }
        val record = synchronized(lock) { readRecord(context) } ?: return
        val at = windowDeadline(record, graceSince, closedSince)
        main.removeCallbacks(tick)
        main.postDelayed(tick, (at - SystemClock.elapsedRealtime()).coerceAtLeast(0L) + 50L)
        try {
            val am = context.getSystemService(AlarmManager::class.java) ?: return
            // Inexact (L5): no exact-alarm permission; the handler is the timer, this only wakes a quiet process.
            am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, record.openedElapsed + LOGIN_WINDOW_MAX_MS + 1_000L, alarm(context))
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't set the window's alarm: ${e.javaClass.simpleName}")
        }
    }

    private fun alarm(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, 9901,
        Intent(context, LoginWindowReceiver::class.java).setAction(ACTION_LOGIN_WINDOW_CHECK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun cancelAlarm(context: Context) {
        try {
            context.getSystemService(AlarmManager::class.java)?.cancel(alarm(context))
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't cancel the window's alarm: ${e.javaClass.simpleName}")
        }
    }

    /** The alarm: the window checked now (a `timeout` ends it). */
    internal fun onAlarm(context: Context) {
        appContext = context.applicationContext
        check(context.applicationContext)
    }

    // --- the report ---

    /** The report's `last_window` (§7). */
    fun lastWindow(context: Context): LastWindow? = try {
        prefs(context).getString(KEY_LAST, null)?.let { ServerJson.decodeFromString(LastWindow.serializer(), it) }
    } catch (e: Exception) {
        null
    }

    private val refusedSerializer = kotlinx.serialization.builtins.ListSerializer(RefusedHost.serializer())

    /** The report's `refused` (§7, L9): the last 10 stopped hosts of the last 7 days. */
    fun refused(context: Context): List<RefusedHost> = refusedKept(storedRefused(context), com.kidslauncher.mdm.server.TrustedClock.nowMs())

    private fun storedRefused(context: Context): List<RefusedHost> = try {
        prefs(context).getString(KEY_REFUSED, null)?.let { ServerJson.decodeFromString(refusedSerializer, it) }.orEmpty()
    } catch (e: Exception) {
        emptyList()
    }

    /** A link the gate or Meldinger stopped (§4.3 step 6): its host kept for the PWA's "Stoppet nylig". */
    fun refuse(context: Context, url: String) {
        val host = refusedHostOf(url) ?: return
        synchronized(refusedSerializer) {
            val list = refusedWith(storedRefused(context), host, com.kidslauncher.mdm.server.TrustedClock.nowMs())
            prefs(context).edit().putString(KEY_REFUSED, ServerJson.encodeToString(refusedSerializer, list)).apply()
        }
    }
}

/** The window's backstop alarm (L5): checked in the main process, which the alarm starts if it is gone. */
class LoginWindowReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val mode = intent.action == ACTION_LOGIN_MODE_CHECK
        if (intent.action != ACTION_LOGIN_WINDOW_CHECK && !mode) return
        val pending = goAsync()
        Thread {
            try {
                if (mode) LoginWindow.onModeAlarm(context.applicationContext) else LoginWindow.onAlarm(context.applicationContext)
            } finally {
                pending.finish()
            }
        }.start()
    }
}
