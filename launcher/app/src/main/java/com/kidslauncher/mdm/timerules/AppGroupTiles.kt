package com.kidslauncher.mdm.timerules

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.LayoutInflater
import android.widget.TextView
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.calls.setUpKidSheet
import com.kidslauncher.mdm.server.AnchorNotice
import com.kidslauncher.mdm.server.AppEnforcer
import com.kidslauncher.mdm.server.currentPolicyDecision
import com.kidslauncher.mdm.ui.AskBlock
import com.kidslauncher.mdm.ui.AskViews
import com.kidslauncher.mdm.ui.LockAsk
import com.kidslauncher.mdm.ui.hasButton

/**
 * Design 139 §4.3 (Q2 (b)): an app suspended by a closed app group and nothing else ([com.kidslauncher.mdm.server
 * .EnforcementPlan.groupOnly]) stays on Home and in the app list, dimmed, and a tap opens its group's sheet - the
 * group's name and "Brukt opp i dag", "Ikke i dag" or "Kan ikke telle nå". The MIT list code (`apps/AppFilter`,
 * `ui/list/`) only calls in here. The last plan's set is kept across a process start, as `PlatformRefusals.storePlan`.
 */
object AppGroupTiles {
    private const val LOG_TAG = "AppGroupTiles"
    private const val PREFS = "app_group_tiles"
    private const val KEY_GROUP_ONLY = "group_only"

    /** A dimmed tile's alpha. */
    const val DIM_ALPHA = 0.4f

    @Volatile
    private var stored: Set<String>? = null

    @Volatile
    private var storedRead = false

    /** Every apply stores its plan's group-only apps (written only when they changed). */
    fun storePlan(context: Context, groupOnly: Set<String>) {
        if (stored(context) == groupOnly) return
        stored = groupOnly
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet(KEY_GROUP_ONLY, groupOnly).apply()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't store the group-only apps: ${e.javaClass.simpleName}")
        }
    }

    private fun stored(context: Context): Set<String> {
        if (!storedRead) {
            stored = try {
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY_GROUP_ONLY, null)?.toSet()
            } catch (e: Exception) {
                null
            }
            storedRead = true
        }
        return stored.orEmpty()
    }

    /** The app is closed by its group alone: on Home and in the list, dimmed. */
    fun dimmed(context: Context, packageName: String?): Boolean =
        packageName != null && packageName in (AppEnforcer.lastPlanGroupOnly ?: stored(context))

    /** Home's grid: every dimmed app now. */
    fun dimmedSet(context: Context): Set<String> = AppEnforcer.lastPlanGroupOnly ?: stored(context)

    /** The list's one call: the icon's alpha. */
    fun alpha(context: Context, packageName: String?): Float = if (dimmed(context, packageName)) DIM_ALPHA else 1f

    /** `AppAction`'s one call: a dimmed app's tap opens its group's sheet instead of Android's "app paused". True when
     * handled. */
    fun intercept(context: Context, packageName: String?): Boolean {
        if (!dimmed(context, packageName) || context !is Activity) return false
        val group = groupOf(context, packageName ?: return false) ?: return false
        showSheet(context, group)
        return true
    }

    /** The closed group that holds [packageName] now. */
    private fun groupOf(context: Context, packageName: String): GroupState? = try {
        TimeRulesRuntime.snapshot(context, currentPolicyDecision().policy).groups.firstOrNull { it.closed && packageName in it.apps }
    } catch (e: Exception) {
        null
    }

    /** The sheet's line for [status]. */
    fun lineRes(status: GroupStatus): Int = when (status) {
        GroupStatus.NOT_TODAY -> R.string.app_group_not_today
        GroupStatus.CANT_COUNT -> R.string.app_group_cant_count
        else -> R.string.app_group_used_up
    }

    /**
     * Home's kid-sheet style (swipe down closes it, as every kid sheet since 2026-11-17). Design 153 §4.3: the
     * time-rule screen's ask block for the group ([TimeAsk.groupSheetFor], [AskBlock] in the sheet's look); the tap is
     * [TimeAsk.askGroupNow]. The sheet follows the group and its request (QA M4): every re-check's snapshot
     * ([TimeRulesRuntime.addLockListener]) and every change of a request ([AnchorNotice.addListener]) re-render it from
     * fresh reads, and a Pending note's 15-second mark too. Once the group opens, the line is the group's answer ("Mamma
     * ga deg 15 min") with no block, or with no answer of its own the sheet closes itself; a group gone closes it.
     */
    private fun showSheet(activity: Activity, group: GroupState) {
        val view = LayoutInflater.from(activity).inflate(R.layout.sheet_app_group, null)
        val dialog = Dialog(activity, R.style.KidSheetDialog)
        dialog.setContentView(view)
        dialog.setUpKidSheet(view)
        val name = view.findViewById<TextView>(R.id.app_group_name)
        val line = view.findViewById<TextView>(R.id.app_group_line)
        val views = AskViews(
            view.findViewById(R.id.app_group_ask),
            view.findViewById(R.id.app_group_ask_line),
            view.findViewById(R.id.app_group_ask_button),
            view.findViewById(R.id.app_group_ask_capped),
        )
        name.text = group.name
        line.setText(lineRes(group.status))
        val main = Handler(Looper.getMainLooper())
        var shownAsk: LockAsk? = null
        lateinit var render: () -> Unit
        // The 15-second mark runs from the main looper: never let it throw there.
        val mark = Runnable {
            try {
                render()
            } catch (e: Exception) {
                Log.w(LOG_TAG, "The group's sheet didn't re-render: ${e.javaClass.simpleName}")
            }
        }
        val onLock: (TimeRulesRuntime.Snapshot) -> Unit = { render() }
        val onRequest: () -> Unit = { render() }
        // Code QA L3: the listeners and the 15-second mark go with the sheet - on its dismiss, and when Home is gone
        // under it (a destroyed activity never dismisses its dialog).
        val stop = {
            TimeRulesRuntime.removeLockListener(onLock)
            AnchorNotice.removeListener(onRequest)
            main.removeCallbacks(mark)
        }
        render = render@{
            main.removeCallbacks(mark)
            if (activity.isFinishing || activity.isDestroyed) {
                stop()
                return@render
            }
            val sheet = try {
                TimeAsk.groupSheetFor(activity, TimeRulesRuntime.snapshot(activity, currentPolicyDecision().policy), group.id)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Couldn't work out the group's sheet: ${e.javaClass.simpleName}")
                return@render
            }
            if (sheet == null) {
                dialog.dismiss()
                return@render
            }
            val now = sheet.group
            name.text = now.name
            if (!now.closed) {
                // Opened by the group's own answer: it as the line. Opened otherwise - the pause or the override lifting
                // it (code QA nit: never an earlier gift's line over a lifted group), a raised limit -: the sheet goes.
                val given = (sheet.note as? AskNote.Given)?.takeIf { !now.lifted }?.let { AnchorNotice.noteText(activity, it) }
                if (given == null) {
                    dialog.dismiss()
                    return@render
                }
                if (line.text.toString() != given) line.text = given
                shownAsk = null
                AskBlock.bind(activity, views, null, AskBlock.SHEET)
                return@render
            }
            val state = activity.getString(lineRes(now.status))
            if (line.text.toString() != state) line.text = state
            shownAsk = sheet.ask
            AskBlock.bind(activity, views, sheet.ask, AskBlock.SHEET)
            // A Pending note turns into "sendes når telefonen er på nett" at its 15-second mark.
            val sending = ((sheet.ask as? LockAsk.Note)?.note as? AskNote.Sending)?.takeIf { !it.offline }
            if (sending != null) {
                val wait = sending.atMs + SENDING_OFFLINE_MS - sheet.nowMs
                main.postDelayed(mark, wait.coerceIn(0L, SENDING_OFFLINE_MS) + 100L)
            }
        }
        views.pill.setOnClickListener {
            if (shownAsk.hasButton) {
                TimeAsk.askGroupNow(activity, group.id)
                render()
            }
        }
        dialog.setOnShowListener {
            TimeRulesRuntime.addLockListener(onLock)
            AnchorNotice.addListener(onRequest)
        }
        dialog.setOnDismissListener { stop() }
        view.findViewById<TextView>(R.id.app_group_close).setOnClickListener { dialog.dismiss() }
        dialog.show()
        render()
    }
}
