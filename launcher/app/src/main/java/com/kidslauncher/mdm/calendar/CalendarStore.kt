package com.kidslauncher.mdm.calendar

import android.Manifest
import android.accounts.Account
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.OperationApplicationException
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import android.provider.CalendarContract.Reminders
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.day.BatchResult
import com.kidslauncher.mdm.day.FEED_ACCESS_LEVEL
import com.kidslauncher.mdm.day.FEED_ACCOUNT
import com.kidslauncher.mdm.day.FEED_MAPPING
import com.kidslauncher.mdm.day.FeedRef
import com.kidslauncher.mdm.day.SeriesRows
import com.kidslauncher.mdm.day.StoredRow
import com.kidslauncher.mdm.day.feedCalendarName
import com.kidslauncher.mdm.day.feedColour
import com.kidslauncher.mdm.day.feedUidOf
import com.kidslauncher.mdm.day.CalendarInfo
import com.kidslauncher.mdm.day.CalendarPolicy
import com.kidslauncher.mdm.day.DayRowsCache
import com.kidslauncher.mdm.day.DayView
import com.kidslauncher.mdm.day.InstanceRow
import com.kidslauncher.mdm.day.TodayCalendar
import com.kidslauncher.mdm.day.ownReminderEvents
import com.kidslauncher.mdm.day.calendarKey
import com.kidslauncher.mdm.day.calendarPolicy
import com.kidslauncher.mdm.day.calendarShown
import com.kidslauncher.mdm.day.calendarSource
import com.kidslauncher.mdm.day.dayView
import com.kidslauncher.mdm.day.reportedCalendarName
import com.kidslauncher.mdm.day.julianDay
import com.kidslauncher.mdm.server.CachedPolicy
import com.kidslauncher.mdm.server.QuickControls
import com.kidslauncher.mdm.server.cachedPolicy
import com.kidslauncher.mdm.server.dto.CalendarReport
import com.kidslauncher.mdm.server.dto.CalendarReportRow
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executors

/**
 * Dagen's window onto Android's calendar provider (design 69 §2.4), which ICSx5 and DAVx5 feed. Read-only but for the
 * kid's own events (step 3, [KidEvents]) and the local "Min kalender" ([ensureKidCalendar]). Every provider call runs on
 * one background thread; the results reach the main thread. The rows of the last 9 days read are kept (an LRU) and
 * dropped by the provider's change notification, debounced to one reload a second; a read begun before the drop never
 * stores its rows after it ([DayRowsCache]'s generation). Nothing read here leaves the phone
 * but [report]'s calendars - never an event, a title or a time - and nothing is logged beyond counts and exception
 * classes.
 */
object CalendarStore {
    private const val LOG_TAG = "CalendarStore"
    private const val LRU_DAYS = 9
    private const val DEBOUNCE_MS = 1_000L
    private const val SYNC_EVERY_MS = 30 * 60_000L

    /** The local calendar Vibb One makes for the kid's own events (PLAN L7 (a)). */
    const val LOCAL_ACCOUNT = "Vibb One"
    const val LOCAL_NAME = "vibb-kid-calendar"
    private const val UID_PREFS = "calendar_uid"
    private const val UID_INSTALL_ID = "install_id"

    /** What the provider holds: whether it can be read, and its calendars that sync events. */
    data class CalendarsState(val readable: Boolean, val calendars: List<CalendarInfo>, val accounts: Map<Long, Account> = emptyMap()) {
        val byId: Map<Long, CalendarInfo> get() = calendars.associateBy { it.id }

        override fun toString() = "CalendarsState(readable=$readable, ${calendars.size})"

        companion object {
            val UNKNOWN = CalendarsState(false, emptyList())
        }
    }

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "calendar").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private val rows = DayRowsCache<List<InstanceRow>>(LRU_DAYS)
    private val listeners = LinkedHashSet<() -> Unit>()
    private var observer: ContentObserver? = null
    private var lastSyncAsk = 0L

    @Volatile
    var state: CalendarsState = CalendarsState.UNKNOWN
        private set

    private val changed = Runnable {
        rows.clear()
        appContext?.let { refreshCalendars(it) }
    }

    @Volatile
    private var appContext: Context? = null

    /** Process start (`Application.initRest`): the provider's change notification and the calendars, off the main thread. */
    fun init(context: Context) {
        appContext = context.applicationContext
        worker.execute {
            try {
                grantOnStart(context.applicationContext)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Couldn't grant the calendar permissions: ${e.javaClass.simpleName}")
            }
        }
        refreshCalendars(context)
    }

    fun addListener(listener: () -> Unit) = main.post { listeners += listener }

    fun removeListener(listener: () -> Unit) = main.post { listeners -= listener }

    private fun notifyChanged() = main.post {
        for (l in listeners.toList()) {
            try {
                l()
            } catch (e: Exception) {
                Log.w(LOG_TAG, "A calendar listener failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /** The parent's settings from the cached policy: an `Ok` cache's `calendar`, else none (Dagen off). */
    fun policy(): CalendarPolicy = try {
        (cachedPolicy() as? CachedPolicy.Ok)?.policy?.let { calendarPolicy(it.calendar) } ?: CalendarPolicy.UNKNOWN
    } catch (e: Exception) {
        CalendarPolicy.UNKNOWN
    }

    /** A sync accepted a policy: the rules and the calendars' settings apply at once. */
    fun policyChanged() {
        notifyChanged()
    }

    private fun canRead(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    fun canWrite(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** `AppEnforcer.apply` while managed: Vibb One grants itself the calendar permissions (device owner; the kid can't
     * take them back). Only written when not granted (a re-grant re-notifies). */
    fun grantPermissions(context: Context, dpm: DevicePolicyManager, admin: ComponentName) {
        val before = canRead(context)
        QuickControls.selfGrantPermission(context, dpm, admin, Manifest.permission.READ_CALENDAR)
        QuickControls.selfGrantPermission(context, dpm, admin, Manifest.permission.WRITE_CALENDAR)
        if (!before && canRead(context)) refreshCalendars(context)
    }

    private fun grantOnStart(context: Context) {
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        grantPermissions(context, dpm, ComponentName(context, com.kidslauncher.mdm.server.MdmDeviceAdminReceiver::class.java))
    }

    /** Reads the calendars again (and registers for the provider's changes once it can), then tells the listeners. */
    fun refreshCalendars(context: Context) {
        val app = context.applicationContext
        appContext = app
        worker.execute {
            val next = readCalendars(app)
            state = next
            if (next.readable) main.post { watch(app) }
            notifyChanged()
        }
    }

    private fun watch(context: Context) {
        if (observer != null) return
        val o = object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean) {
                // The provider notifies per sync batch: one reload a second at most.
                main.removeCallbacks(changed)
                main.postDelayed(changed, DEBOUNCE_MS)
            }
        }
        try {
            context.contentResolver.registerContentObserver(CalendarContract.CONTENT_URI, true, o)
            observer = o
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't watch the calendar provider: ${e.javaClass.simpleName}")
        }
    }

    private fun readCalendars(context: Context): CalendarsState {
        if (!canRead(context)) return CalendarsState.UNKNOWN
        return try {
            val out = ArrayList<CalendarInfo>()
            val accounts = HashMap<Long, Account>()
            context.contentResolver.query(
                Calendars.CONTENT_URI,
                arrayOf(
                    Calendars._ID, Calendars.ACCOUNT_TYPE, Calendars.ACCOUNT_NAME, Calendars.CALENDAR_DISPLAY_NAME,
                    Calendars.NAME, Calendars.SYNC_EVENTS, Calendars.CALENDAR_ACCESS_LEVEL,
                ),
                null, null, Calendars._ID,
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val type = c.getString(1).orEmpty()
                    val account = c.getString(2).orEmpty()
                    val name = c.getString(4)
                    val ownName = c.getString(3)
                    out += CalendarInfo(
                        id = id,
                        key = calendarKey(type, account, name),
                        accountType = type,
                        // Dagen falls back to NAME; the report never does (a feed URL may carry a token).
                        displayName = ownName ?: name.orEmpty(),
                        ownName = ownName != null,
                        syncEvents = c.getInt(5) == 1,
                        accessLevel = c.getInt(6),
                        vibbLocal = type == CalendarContract.ACCOUNT_TYPE_LOCAL && account == LOCAL_ACCOUNT && name == LOCAL_NAME,
                        name = name,
                    )
                    if (type.isNotEmpty() && account.isNotEmpty()) accounts[id] = Account(account, type)
                }
            }
            CalendarsState(true, out, accounts)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't read the calendars: ${e.javaClass.simpleName}")
            CalendarsState(false, emptyList())
        }
    }

    /** One day's instances, from the LRU or the provider (off the main thread). The provider is asked for the day and
     * its two neighbours, so its own time zone setting can't drop an event; [dayView] keeps the day's. */
    fun rowsBlocking(context: Context, day: LocalDate): List<InstanceRow>? {
        // Taken before the provider is asked: a change that drops the days meanwhile keeps these rows out (DayRowsCache).
        val readAt = rows.generation()
        rows.get(day)?.let { return it }
        if (!canRead(context)) return null
        return try {
            val builder = Instances.CONTENT_BY_DAY_URI.buildUpon()
            ContentUris.appendId(builder, julianDay(day).toLong() - 1)
            ContentUris.appendId(builder, julianDay(day).toLong() + 1)
            val out = ArrayList<InstanceRow>()
            context.contentResolver.query(
                builder.build(),
                arrayOf(
                    Instances.EVENT_ID, Instances.BEGIN, Instances.END, Instances.ALL_DAY, Instances.TITLE,
                    Instances.EVENT_LOCATION, Instances.DESCRIPTION, Instances.CALENDAR_ID, Instances.STATUS,
                    Instances.SELF_ATTENDEE_STATUS, Instances.UID_2445, Instances.CUSTOM_APP_PACKAGE,
                ),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    out += InstanceRow(
                        eventId = c.getLong(0),
                        begin = c.getLong(1),
                        end = c.getLong(2),
                        allDay = c.getInt(3) == 1,
                        title = c.getString(4),
                        location = c.getString(5),
                        description = c.getString(6),
                        calendarId = c.getLong(7),
                        status = if (c.isNull(8)) null else c.getInt(8),
                        selfStatus = if (c.isNull(9)) null else c.getInt(9),
                        uid = c.getString(10),
                        customApp = c.getString(11),
                    )
                }
            }
            rows.put(day, readAt, out)
            out
        } catch (e: Exception) {
            // A day the provider can't answer (an out-of-range year) is an empty day.
            Log.w(LOG_TAG, "Couldn't read a day: ${e.javaClass.simpleName}")
            emptyList()
        }
    }

    /** The day as the kid sees it, now (off the main thread); `null` = the provider can't be read, an empty day once
     * Dagen is off or the policy unusable (QA L3: an open Dagen must not fall open). */
    fun dayBlocking(context: Context, day: LocalDate, now: Long = System.currentTimeMillis()): DayView? {
        val policy = policy()
        if (!policy.usable || !policy.onHome) return DayView.EMPTY
        val list = rowsBlocking(context, day) ?: return null
        return dayView(list, state.byId, policy, day, ZoneId.systemDefault(), now, context.packageName, phoneTag(context))
    }

    /** Today for the lock's glance (design 69 §5): the day, and the own reminder minutes of the events whose calendar
     * reminds by its own alarms; `null` without a usable policy with Dagen on Home, or an unreadable provider. */
    fun todayBlocking(context: Context, day: LocalDate = LocalDate.now()): TodayCalendar? {
        val policy = policy()
        if (!policy.usable || !policy.onHome) return null
        val view = dayBlocking(context, day) ?: return null
        return TodayCalendar(view, remindersBlocking(context, ownReminderEvents(view, policy)))
    }

    /** These days are read from the provider again at their next read (the glance's reminder row tapped). */
    fun forgetDays(vararg days: LocalDate) = rows.forget(*days)

    /** [dayBlocking] on the worker, answered on the main thread. */
    fun day(context: Context, day: LocalDate, answer: (DayView?) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            val view = dayBlocking(app, day)
            main.post { answer(view) }
        }
    }

    /** Anything on the worker, answered on the main thread. */
    fun <T> run(work: () -> T, answer: (T) -> Unit) {
        worker.execute {
            val result = try {
                work()
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Calendar work failed: ${e.javaClass.simpleName}")
                null
            }
            main.post { if (result != null) answer(result) }
        }
    }

    /** One event by id (the event's page), or `null` when it is gone. */
    data class EventDetail(
        val title: String?,
        val location: String?,
        val description: String?,
        val calendarId: Long,
        val allDay: Boolean,
        val uid: String?,
        val customApp: String?,
        val begin: Long,
        val end: Long,
        val timeZone: String?,
    ) {
        override fun toString() = "EventDetail($calendarId)"
    }

    fun eventBlocking(context: Context, eventId: Long): EventDetail? {
        if (!canRead(context)) return null
        return try {
            context.contentResolver.query(
                ContentUris.withAppendedId(Events.CONTENT_URI, eventId),
                arrayOf(
                    Events.TITLE, Events.EVENT_LOCATION, Events.DESCRIPTION, Events.CALENDAR_ID, Events.ALL_DAY,
                    Events.UID_2445, Events.CUSTOM_APP_PACKAGE, Events.DTSTART, Events.DTEND, Events.EVENT_TIMEZONE,
                    Events.DELETED,
                ),
                null, null, null,
            )?.use { c ->
                if (!c.moveToFirst() || c.getInt(10) == 1) return null
                EventDetail(
                    title = c.getString(0),
                    location = c.getString(1),
                    description = c.getString(2),
                    calendarId = c.getLong(3),
                    allDay = c.getInt(4) == 1,
                    uid = c.getString(5),
                    customApp = c.getString(6),
                    begin = c.getLong(7),
                    end = if (c.isNull(8)) c.getLong(7) else c.getLong(8),
                    timeZone = c.getString(9),
                )
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't read an event: ${e.javaClass.simpleName}")
            null
        }
    }

    /** The events' reminder minutes (method default, alert or alarm), by event id - the "own" reminders (§5.2). */
    fun remindersBlocking(context: Context, eventIds: Collection<Long>): Map<Long, List<Int>> {
        if (eventIds.isEmpty() || !canRead(context)) return emptyMap()
        return try {
            val out = HashMap<Long, MutableList<Int>>()
            context.contentResolver.query(
                Reminders.CONTENT_URI,
                arrayOf(Reminders.EVENT_ID, Reminders.MINUTES, Reminders.METHOD),
                "${Reminders.EVENT_ID} IN (${eventIds.joinToString(",") { "?" }})",
                eventIds.map { it.toString() }.toTypedArray(),
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val method = c.getInt(2)
                    if (method != Reminders.METHOD_DEFAULT && method != Reminders.METHOD_ALERT && method != Reminders.METHOD_ALARM) continue
                    out.getOrPut(c.getLong(0)) { ArrayList() } += c.getInt(1)
                }
            }
            out
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't read the reminders: ${e.javaClass.simpleName}")
            emptyMap()
        }
    }

    /** The status report's `calendar` (§4.2), read now on the sync's thread: the calendars that sync events, never an
     * event; `null` when the policy has no Dagen at all. */
    fun report(context: Context): CalendarReport? {
        val policy = policy()
        if (!policy.usable) return null
        val now = readCalendars(context.applicationContext)
        state = now
        if (!now.readable) return CalendarReport(false, emptyList(), policy.rulesSkipped)
        val rows = now.calendars.filter { it.syncEvents }.distinctBy { it.key }.take(50).map {
            // Cleaned by code points, so a cut never splits a surrogate pair (QA nit 3).
            CalendarReportRow(it.key, it.accountType, reportedCalendarName(it.displayName, it.ownName), calendarSource(it.name), it.accessLevel)
        }
        // Design 72: the calendar links as applied (their calendars are rows above like any other).
        return CalendarReport(true, rows, policy.rulesSkipped, CalendarFeeds.report(context))
    }

    /** Dagen is there for the kid: a usable policy with Dagen on Home. An open Dagen or event page closes without it
     * (QA L3). */
    fun dagenOn(): Boolean = policy().let { it.usable && it.onHome }

    /** Dagen's Home tile: a usable policy with Dagen on Home, and a readable provider with a calendar shown - or the
     * kid's own calendar to come (the "+" from day one) - or, design 162 D19, any parent's note ([dayTileShown]). */
    fun tileShown(): Boolean {
        val now = state
        return com.kidslauncher.mdm.notes.dayTileShown(policy(), now.readable, now.calendars, com.kidslauncher.mdm.notes.ParentNotesStore.hasNotes())
    }

    /** The kid's calendar now: the parent's pick when the phone has it and may write to it, else the phone's own; `null`
     * when the kid may add nothing, or the calendar isn't shown (a calendar the parent hid takes no new event the kid
     * then can't see; QA nit 9). */
    fun kidCalendar(policy: CalendarPolicy = policy(), now: CalendarsState = state): CalendarInfo? =
        com.kidslauncher.mdm.day.kidCalendarOf(policy, now.calendars, Calendars.CAL_ACCESS_CONTRIBUTOR)

    /** At Dagen's open: the phone's own "Min kalender" is made when the kid may add events and the parent picked no
     * calendar (`ACCOUNT_TYPE_LOCAL` through the sync-adapter URI, which a plain app may use for a local calendar). Off
     * the main thread. */
    fun ensureKidCalendar(context: Context) {
        val app = context.applicationContext
        worker.execute {
            val policy = policy()
            if (!policy.usable || !policy.kidAdds || policy.kidCalendarKey != null || !canWrite(app)) return@execute
            // Read again: the kept list may predate the permission, and a second "Min kalender" must never be made.
            val current = readCalendars(app)
            state = current
            if (!current.readable || current.calendars.any { it.vibbLocal }) return@execute
            try {
                val uri = Calendars.CONTENT_URI.buildUpon()
                    .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
                    .appendQueryParameter(Calendars.ACCOUNT_NAME, LOCAL_ACCOUNT)
                    .appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
                    .build()
                val values = ContentValues().apply {
                    put(Calendars.ACCOUNT_NAME, LOCAL_ACCOUNT)
                    put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
                    put(Calendars.NAME, LOCAL_NAME)
                    put(Calendars.CALENDAR_DISPLAY_NAME, app.getString(R.string.day_kid_calendar_name))
                    put(Calendars.CALENDAR_COLOR, ContextCompat.getColor(app, R.color.kid_accent))
                    put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
                    put(Calendars.OWNER_ACCOUNT, LOCAL_ACCOUNT)
                    put(Calendars.SYNC_EVENTS, 1)
                    put(Calendars.VISIBLE, 1)
                    put(Calendars.CALENDAR_TIME_ZONE, ZoneId.systemDefault().id)
                }
                val made: Uri? = app.contentResolver.insert(uri, values)
                Log.i(LOG_TAG, if (made != null) "Made the kid's local calendar" else "The provider refused the kid's local calendar")
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Couldn't make the kid's local calendar: ${e.javaClass.simpleName}")
            }
            state = readCalendars(app)
            notifyChanged()
        }
    }

    /** At Dagen's open (§6.3): a sync asked of each shown calendar's account, at most every 30 min - a rarely-run sync
     * app drops to a low standby bucket, and a device owner on top may ask. */
    fun requestSyncIfDue() {
        val now = SystemClock.elapsedRealtime()
        if (lastSyncAsk != 0L && now - lastSyncAsk < SYNC_EVERY_MS) return
        lastSyncAsk = now
        worker.execute {
            val policy = policy()
            val current = state
            val accounts = current.calendars
                .filter { calendarShown(it, policy) && it.accountType != CalendarContract.ACCOUNT_TYPE_LOCAL }
                .mapNotNull { current.accounts[it.id] }
                .toSet()
            for (account in accounts) {
                try {
                    ContentResolver.requestSync(
                        account,
                        CalendarContract.AUTHORITY,
                        Bundle().apply {
                            putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true)
                            putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
                        },
                    )
                } catch (e: Exception) {
                    Log.w(LOG_TAG, "Couldn't ask for a calendar sync: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    // ---- the kid's own events (step 3) ---------------------------------------------------------------------------

    /** A new event of the kid's in the kid's calendar (off the main thread): marked as Vibb One's (`UID_2445`
     * "vibb-…", `CUSTOM_APP_PACKAGE`). Returns its id, `null` when the kid may add nothing now or the provider refused. */
    fun insertKidEventBlocking(context: Context, input: com.kidslauncher.mdm.day.KidEventInput): Long? {
        val calendar = kidCalendar() ?: return null
        if (!canWrite(context)) return null
        return try {
            val values = ContentValues().apply {
                put(Events.CALENDAR_ID, calendar.id)
                put(Events.TITLE, input.title)
                put(Events.EVENT_LOCATION, input.place)
                put(Events.DTSTART, input.beginMs)
                put(Events.DTEND, input.endMs)
                put(Events.EVENT_TIMEZONE, ZoneId.systemDefault().id)
                put(Events.UID_2445, com.kidslauncher.mdm.day.kidEventUid(phoneTag(context), java.util.UUID.randomUUID().toString()))
                put(Events.CUSTOM_APP_PACKAGE, context.packageName)
                put(Events.HAS_ALARM, 0)
            }
            context.contentResolver.insert(Events.CONTENT_URI, values)?.let { ContentUris.parseId(it) }
                .also { invalidate() }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't add the kid's event: ${e.javaClass.simpleName}")
            null
        }
    }

    /** Whether the kid may change or delete [eventId] now: Vibb One's, in the kid's calendar (read again). */
    fun kidMayEditBlocking(context: Context, eventId: Long): Boolean {
        val detail = eventBlocking(context, eventId) ?: return false
        return com.kidslauncher.mdm.day.kidMayEdit(
            detail.uid, detail.customApp, context.packageName, phoneTag(context), detail.calendarId, kidCalendar()?.id,
        )
    }

    /** The kid's change of their own event (off the main thread); `false` when it isn't theirs (any more). The title
     * and the place go in only when the kid changed them (design 72b R-L5: a parent's longer title, handed back, is
     * kept as it is), `ALL_DAY` 0 and the zone always (QA L6: a handed-back all-day event becomes a timed one). */
    fun updateKidEventBlocking(context: Context, eventId: Long, input: com.kidslauncher.mdm.day.KidEventInput): Boolean {
        if (!canWrite(context) || !kidMayEditBlocking(context, eventId)) return false
        val columns = com.kidslauncher.mdm.day.kidEventUpdateColumns(input, ZoneId.systemDefault().id)
        if (columns.isEmpty()) return true
        return try {
            val values = ContentValues().apply {
                for ((key, value) in columns) {
                    when (value) {
                        is String -> put(key, value)
                        is Long -> put(key, value)
                        is Int -> put(key, value)
                    }
                }
            }
            (context.contentResolver.update(ContentUris.withAppendedId(Events.CONTENT_URI, eventId), values, null, null) == 1)
                .also { invalidate() }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't change the kid's event: ${e.javaClass.simpleName}")
            false
        }
    }

    /** The kid's delete of their own event (off the main thread); `false` when it isn't theirs (any more). */
    fun deleteKidEventBlocking(context: Context, eventId: Long): Boolean {
        if (!canWrite(context) || !kidMayEditBlocking(context, eventId)) return false
        return try {
            (context.contentResolver.delete(ContentUris.withAppendedId(Events.CONTENT_URI, eventId), null, null) == 1)
                .also { invalidate() }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't delete the kid's event: ${e.javaClass.simpleName}")
            false
        }
    }

    // ---- the kid's events written to a CalDAV calendar (design 72b, [KidCaldavSync]; on the worker) ---------------

    /** The UIDs of "Min kalender"'s live rows for the feeds' skip set: empty when there is no "Min kalender", `null`
     * when the provider can't be read (launcher QA L1: an unreadable provider is not "no events of the kid's"). */
    internal fun kidLiveUidsBlocking(context: Context): List<String>? {
        if (!canRead(context)) return null
        val current = readCalendars(context)
        if (!current.readable) return null
        if (current.calendars.none { it.vibbLocal }) return emptyList()
        return kidEventsBlocking(context)?.filter { !it.deleted }?.mapNotNull { it.uid }
    }

    /** "Min kalender"'s rows (DELETED ones included - the pure code leaves them out), `null` unless it is a full read:
     * the provider readable and the calendar there (D1.3) - an unreadable provider or a missing calendar sends
     * nothing. */
    internal fun kidEventsBlocking(context: Context): List<com.kidslauncher.mdm.day.KidRow>? {
        if (!canRead(context)) return null
        val current = readCalendars(context)
        if (!current.readable) return null
        val calendar = current.calendars.firstOrNull { it.vibbLocal } ?: return null
        return try {
            val out = ArrayList<com.kidslauncher.mdm.day.KidRow>()
            context.contentResolver.query(
                Events.CONTENT_URI,
                arrayOf(
                    Events._ID, Events.UID_2445, Events.TITLE, Events.EVENT_LOCATION, Events.DESCRIPTION, Events.DTSTART,
                    Events.DTEND, Events.DURATION, Events.ALL_DAY, Events.EVENT_TIMEZONE, Events.RRULE, Events.RDATE,
                    Events.DELETED, Events.CUSTOM_APP_PACKAGE,
                ),
                "${Events.CALENDAR_ID} = ?",
                arrayOf(calendar.id.toString()),
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    out += com.kidslauncher.mdm.day.KidRow(
                        id = c.getLong(0),
                        uid = c.getString(1),
                        title = c.getString(2),
                        location = c.getString(3),
                        description = c.getString(4),
                        dtstart = c.getLong(5),
                        dtend = if (c.isNull(6)) null else c.getLong(6),
                        duration = c.getString(7),
                        allDay = c.getInt(8) == 1,
                        tz = c.getString(9),
                        rrule = c.getString(10),
                        rdate = c.getString(11),
                        deleted = c.getInt(12) == 1,
                        customApp = c.getString(13),
                    )
                }
            } ?: return null
            out
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't read the kid's events: ${e.javaClass.simpleName}")
            null
        }
    }

    /** The hand-backs written into "Min kalender" (D2.3), each re-checked against the row as it is now - live, in
     * "Min kalender", this phone's ([com.kidslauncher.mdm.day.ownedByVibb]). Returns the ids to acknowledge: those
     * written and those deliberately left; a write the provider refused is not acknowledged (the server sends it
     * again). */
    internal fun applyKidBackBlocking(context: Context, ops: List<com.kidslauncher.mdm.day.KidBackOp>): List<String> {
        if (ops.isEmpty() || !canWrite(context)) return emptyList()
        val rows = kidEventsBlocking(context) ?: return emptyList()
        val calendar = readCalendars(context).calendars.firstOrNull { it.vibbLocal } ?: return emptyList()
        val tag = phoneTag(context)
        val ours = { id: Long ->
            rows.firstOrNull { it.id == id && !it.deleted }
                ?.takeIf { com.kidslauncher.mdm.day.ownedByVibb(it.uid, it.customApp, context.packageName, tag) }
        }
        val acked = ArrayList<String>()
        var wrote = false
        for (op in ops) {
            try {
                when (op) {
                    is com.kidslauncher.mdm.day.KidBackOp.Ignore -> acked += op.backId
                    is com.kidslauncher.mdm.day.KidBackOp.Update -> {
                        if (ours(op.eventId) == null) continue
                        val n = context.contentResolver.update(
                            ContentUris.withAppendedId(Events.CONTENT_URI, op.eventId), kidValues(op.values), null, null,
                        )
                        if (n == 1) {
                            acked += op.backId
                            wrote = true
                        }
                    }
                    is com.kidslauncher.mdm.day.KidBackOp.Delete -> {
                        if (ours(op.eventId) == null) continue
                        if (context.contentResolver.delete(ContentUris.withAppendedId(Events.CONTENT_URI, op.eventId), null, null) == 1) {
                            acked += op.backId
                            wrote = true
                        }
                    }
                    is com.kidslauncher.mdm.day.KidBackOp.Insert -> {
                        // Inserted only while no live row holds the uid.
                        if (rows.any { !it.deleted && it.uid == op.uid }) continue
                        val values = kidValues(op.values).apply {
                            put(Events.CALENDAR_ID, calendar.id)
                            put(Events.UID_2445, op.uid)
                            put(Events.CUSTOM_APP_PACKAGE, context.packageName)
                            put(Events.HAS_ALARM, 0)
                        }
                        if (context.contentResolver.insert(Events.CONTENT_URI, values) != null) {
                            acked += op.backId
                            wrote = true
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(LOG_TAG, "The provider refused a hand-back: ${e.javaClass.simpleName}")
            }
        }
        if (wrote) invalidate()
        return acked
    }

    private fun kidValues(v: com.kidslauncher.mdm.day.KidProviderValues) = ContentValues().apply {
        put(Events.TITLE, v.title)
        put(Events.EVENT_LOCATION, v.location)
        put(Events.DESCRIPTION, v.description)
        put(Events.DTSTART, v.dtstart)
        put(Events.DTEND, v.dtend)
        put(Events.ALL_DAY, if (v.allDay) 1 else 0)
        put(Events.EVENT_TIMEZONE, v.tz)
    }

    @Volatile
    private var tag: String? = null

    /** This phone's tag in its events' UIDs ([com.kidslauncher.mdm.day.phoneTag]): from `ANDROID_ID` (stable for this
     * signing key across a reinstall), or an id kept at the first ask when the phone has none. */
    fun phoneTag(context: Context): String = tag ?: synchronized(this) {
        tag ?: run {
            val app = context.applicationContext
            val android = try {
                Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
            } catch (e: Exception) {
                null
            }
            val id = android?.takeIf { it.isNotBlank() } ?: run {
                val prefs = app.getSharedPreferences(UID_PREFS, Context.MODE_PRIVATE)
                prefs.getString(UID_INSTALL_ID, null) ?: java.util.UUID.randomUUID().toString().also {
                    prefs.edit().putString(UID_INSTALL_ID, it).commit()
                }
            }
            com.kidslauncher.mdm.day.phoneTag(id).also { tag = it }
        }
    }

    /** The provider changed under us (the kid's own save): drop the kept days and tell the listeners. */
    fun invalidate() {
        main.removeCallbacks(changed)
        main.post(changed)
    }

    internal fun executeOnWorker(work: Runnable) = worker.execute(work)

    // ---- calendar links (design 72 §4, [CalendarFeeds]; on the worker) ---------------------------------------------
    // Every Calendars, Events and Reminders insert, update and delete of a link's calendar goes through the sync-adapter
    // URI with the account parameters (QA L10): a plain delete only marks DELETED, and CAL_SYNC*, _SYNC_ID and
    // SYNC_DATA* are sync columns. A plain app may be the sync adapter of its own LOCAL account.

    /** One link's calendar as the provider holds it. */
    internal data class FeedCalendar(
        val id: Long,
        val uid: String,
        val displayName: String?,
        val appliedRev: String?,
        val mapping: String?,
        val refused: Int,
        val unknownZone: Int,
        val floatingZone: String?,
        /** The kid's events skipped from this calendar's set (design 72b D3.2, `CAL_SYNC6`). */
        val skipped: Set<String> = emptySet(),
        /** The skip set's fingerprint at its last pass (`CAL_SYNC7`). */
        val skipHash: String? = null,
    ) {
        override fun toString() = "FeedCalendar($id)"
    }

    private fun asFeedAdapter(uri: Uri): Uri = uri.buildUpon()
        .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(Calendars.ACCOUNT_NAME, FEED_ACCOUNT)
        .appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
        .build()

    /** The link calendars under "Vibb One"; `null` when the provider can't be read. */
    internal fun feedCalendarsBlocking(context: Context): List<FeedCalendar>? {
        if (!canRead(context)) return null
        return try {
            val out = ArrayList<FeedCalendar>()
            context.contentResolver.query(
                Calendars.CONTENT_URI,
                arrayOf(
                    Calendars._ID, Calendars.NAME, Calendars.CALENDAR_DISPLAY_NAME, Calendars.CAL_SYNC1,
                    Calendars.CAL_SYNC2, Calendars.CAL_SYNC3, Calendars.CAL_SYNC4, Calendars.CAL_SYNC5, Calendars.CAL_SYNC6,
                    Calendars.CAL_SYNC7,
                ),
                "${Calendars.ACCOUNT_TYPE} = ? AND ${Calendars.ACCOUNT_NAME} = ?",
                arrayOf(CalendarContract.ACCOUNT_TYPE_LOCAL, FEED_ACCOUNT),
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val uid = feedUidOf(c.getString(1)) ?: continue
                    out += FeedCalendar(
                        id = c.getLong(0),
                        uid = uid,
                        displayName = c.getString(2),
                        appliedRev = c.getString(3),
                        mapping = c.getString(4),
                        refused = c.getString(5)?.toIntOrNull() ?: 0,
                        unknownZone = c.getString(6)?.toIntOrNull() ?: 0,
                        floatingZone = c.getString(7),
                        skipped = com.kidslauncher.mdm.day.skippedOf(c.getString(8)),
                        skipHash = c.getString(9),
                    )
                }
            }
            out
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't read the calendar links' calendars: ${e.javaClass.simpleName}")
            null
        }
    }

    /** A link gone from the policy: its calendar deleted, its events with it. */
    internal fun deleteFeedCalendarBlocking(context: Context, id: Long) {
        try {
            context.contentResolver.delete(ContentUris.withAppendedId(asFeedAdapter(Calendars.CONTENT_URI), id), null, null)
            Log.i(LOG_TAG, "Deleted a calendar link's calendar")
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't delete a calendar link's calendar: ${e.javaClass.simpleName}")
        }
    }

    private fun updateFeedCalendar(context: Context, id: Long, values: ContentValues) {
        try {
            context.contentResolver.update(ContentUris.withAppendedId(asFeedAdapter(Calendars.CONTENT_URI), id), values, null, null)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't update a calendar link's calendar: ${e.javaClass.simpleName}")
        }
    }

    /** The link's calendar id: made when missing (LOCAL, read-only, shown, synced, a calm colour by its key), renamed
     * from the policy alone; `null` when the provider refuses. */
    internal fun ensureFeedCalendarBlocking(context: Context, feed: FeedRef, existing: FeedCalendar?): Long? {
        if (existing != null) {
            if (existing.displayName != feed.name) {
                updateFeedCalendar(context, existing.id, ContentValues().apply { put(Calendars.CALENDAR_DISPLAY_NAME, feed.name) })
            }
            return existing.id
        }
        val name = feedCalendarName(feed.id)
        val values = ContentValues().apply {
            put(Calendars.ACCOUNT_NAME, FEED_ACCOUNT)
            put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(Calendars.NAME, name)
            put(Calendars.CALENDAR_DISPLAY_NAME, feed.name)
            put(Calendars.CALENDAR_COLOR, feedColour(calendarKey(CalendarContract.ACCOUNT_TYPE_LOCAL, FEED_ACCOUNT, name)))
            put(Calendars.CALENDAR_ACCESS_LEVEL, FEED_ACCESS_LEVEL)
            // The kid's calendar's owner too (QA nit 3): one owner for every calendar Vibb One makes.
            put(Calendars.OWNER_ACCOUNT, LOCAL_ACCOUNT)
            put(Calendars.SYNC_EVENTS, 1)
            put(Calendars.VISIBLE, 1)
            put(Calendars.CALENDAR_TIME_ZONE, ZoneId.systemDefault().id)
        }
        return try {
            context.contentResolver.insert(asFeedAdapter(Calendars.CONTENT_URI), values)?.let { ContentUris.parseId(it) }
                .also { Log.i(LOG_TAG, if (it != null) "Made a calendar link's calendar" else "The provider refused a calendar link's calendar") }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't make a calendar link's calendar: ${e.javaClass.simpleName}")
            null
        }
    }

    /** A pass that ended with the provider there: the set's rev, the mapping, the counts, the floating zone. */
    internal fun markFeedAppliedBlocking(context: Context, id: Long, rev: String, refused: Int, unknownZone: Int, floatingZone: String) =
        updateFeedCalendar(context, id, ContentValues().apply {
            put(Calendars.CAL_SYNC1, rev)
            put(Calendars.CAL_SYNC2, FEED_MAPPING)
            put(Calendars.CAL_SYNC3, refused.toString())
            put(Calendars.CAL_SYNC4, unknownZone.toString())
            put(Calendars.CAL_SYNC5, floatingZone)
        })

    /** The rows of [uids] (a master by `_SYNC_ID`, its overrides by `ORIGINAL_SYNC_ID`, a lone override `uid#…`) deleted
     * from a link calendar (design 72b D3.2: a kid's own event never shows twice). `true` when any went. */
    internal fun deleteFeedUidsBlocking(context: Context, calendarId: Long, uids: Set<String>): Set<String>? {
        val rows = feedRowsBlocking(context, calendarId) ?: return null
        val doomed = rows.filter { r -> (r.syncId?.substringBefore('#') in uids) || (r.originalSyncId in uids) }
        if (doomed.isEmpty()) return emptySet()
        if (deleteFeedRowsBlocking(context, doomed.map { it.id }) != BatchResult.OK) return null
        return doomed.mapNotNullTo(HashSet()) { it.originalSyncId ?: it.syncId?.substringBefore('#') }
    }

    /** The kid's events this link calendar skips now (design 72b D3.2, `CAL_SYNC6`). */
    internal fun markFeedSkippedBlocking(context: Context, id: Long, skipped: List<String>, skipHash: String) =
        updateFeedCalendar(
            context,
            id,
            ContentValues().apply {
                put(Calendars.CAL_SYNC6, com.kidslauncher.mdm.day.skippedText(skipped))
                put(Calendars.CAL_SYNC7, skipHash)
            },
        )

    /** A link calendar's rows; `null` when the provider can't be read. */
    internal fun feedRowsBlocking(context: Context, calendarId: Long): List<StoredRow>? = try {
        val out = ArrayList<StoredRow>()
        context.contentResolver.query(
            asFeedAdapter(Events.CONTENT_URI),
            arrayOf(Events._ID, Events._SYNC_ID, Events.ORIGINAL_SYNC_ID, Events.SYNC_DATA1, Events.SYNC_DATA2),
            "${Events.CALENDAR_ID} = ?",
            arrayOf(calendarId.toString()),
            null,
        )?.use { c ->
            while (c.moveToNext()) out += StoredRow(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4))
        }
        out
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Couldn't read a calendar link's events: ${e.javaClass.simpleName}")
        null
    }

    internal fun deleteFeedRowsBlocking(context: Context, ids: List<Long>): BatchResult =
        applyFeedBatch(context, ids.mapTo(ArrayList()) { ContentProviderOperation.newDelete(ContentUris.withAppendedId(asFeedAdapter(Events.CONTENT_URI), it)).build() })

    /** Each series' master, its overrides (ORIGINAL_ID by a back reference to the master) and the Reminders rows, as
     * one batch. */
    internal fun insertFeedSeriesBlocking(context: Context, calendarId: Long, batch: List<SeriesRows>): BatchResult {
        val ops = ArrayList<ContentProviderOperation>()
        for (s in batch) {
            val master = ops.size
            for (row in s.rows) {
                val at = ops.size
                val b = ContentProviderOperation.newInsert(asFeedAdapter(Events.CONTENT_URI)).withValue(Events.CALENDAR_ID, calendarId)
                for ((key, value) in row.values) b.withValue(key, value)
                if (row.isOverride) b.withValueBackReference(Events.ORIGINAL_ID, master)
                ops += b.build()
                for (minutes in row.reminders) {
                    ops += ContentProviderOperation.newInsert(asFeedAdapter(Reminders.CONTENT_URI))
                        .withValueBackReference(Reminders.EVENT_ID, at)
                        .withValue(Reminders.MINUTES, minutes)
                        .withValue(Reminders.METHOD, Reminders.METHOD_ALERT)
                        .build()
                }
            }
        }
        return applyFeedBatch(context, ops)
    }

    /** One `applyBatch` (one transaction in the provider): rows refused vs. the provider gone (QA M2). */
    private fun applyFeedBatch(context: Context, ops: ArrayList<ContentProviderOperation>): BatchResult {
        if (ops.isEmpty()) return BatchResult.OK
        val client = try {
            context.contentResolver.acquireContentProviderClient(CalendarContract.AUTHORITY)
        } catch (e: Exception) {
            null
        } ?: return BatchResult.GONE
        return try {
            client.applyBatch(ops)
            BatchResult.OK
        } catch (e: IllegalArgumentException) {
            BatchResult.REFUSED
        } catch (e: SQLiteException) {
            BatchResult.REFUSED
        } catch (e: OperationApplicationException) {
            BatchResult.REFUSED
        } catch (e: Exception) {
            Log.w(LOG_TAG, "A calendar link's batch found no provider: ${e.javaClass.simpleName}")
            BatchResult.GONE
        } finally {
            client.close()
        }
    }
}
