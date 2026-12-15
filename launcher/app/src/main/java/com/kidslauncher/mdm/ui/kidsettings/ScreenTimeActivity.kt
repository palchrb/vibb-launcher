package com.kidslauncher.mdm.ui.kidsettings

import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import androidx.lifecycle.lifecycleScope
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.databinding.ActivityScreenTimeBinding
import com.kidslauncher.mdm.databinding.ItemScreenTimeRowBinding
import com.kidslauncher.mdm.server.CachedPolicy
import com.kidslauncher.mdm.server.cachedPolicy
import com.kidslauncher.mdm.server.dto.ScreenDay
import com.kidslauncher.mdm.timerules.ScreenTimeToday
import com.kidslauncher.mdm.timerules.ScreenUseHistory
import com.kidslauncher.mdm.timerules.VIBB_CALENDAR
import com.kidslauncher.mdm.timerules.VIBB_MESSAGES
import com.kidslauncher.mdm.timerules.VIBB_PHONE
import com.kidslauncher.mdm.timerules.durationWords
import com.kidslauncher.mdm.timerules.mondayOf
import com.kidslauncher.mdm.timerules.weekSummary
import com.kidslauncher.mdm.ui.KidHeader
import com.kidslauncher.mdm.ui.KidInsets
import com.kidslauncher.mdm.ui.look.KidPageActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Design 161 §4.2: the kid's Skjermtid page, Kid Settings' sixth activity in its task - the PWA card's twin from the
 * phone's own days (D23): the week with ‹ › back as far as the store holds a day, the average large ("om dagen", or
 * today's total with "i dag" on a week with no finished day), the total and the change on one plain line (no arrow, no
 * colour, no praise), the bars, then Grupper and Mest brukt for the week or the tapped day. A missing day, no access or
 * nothing yet is a quiet "–". It leaves when the parent's switch goes off or a rule locks ([SubPageGuard]); opening it
 * cancels the Monday notice.
 */
class ScreenTimeActivity : KidPageActivity() {
    private lateinit var binding: ActivityScreenTimeBinding
    private val guard = SubPageGuard(this, SubPage.SCREEN_TIME, stayed = { load() })

    /** Main thread: the stored days by date (known ones), today's running value, the week shown and the tapped day. */
    private var days: Map<LocalDate, ScreenDay> = emptyMap()
    private var today: ScreenDay? = null
    private var weeksBack = 0L
    private var picked = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        binding = ActivityScreenTimeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        KidInsets.apply(binding.root)
        KidHeader.bind(this, binding.screenTimeHeader, R.string.kid_settings_screen_time, back = R.string.kid_back_settings)
        binding.screenTimePrev.setOnClickListener {
            weeksBack++
            picked = -1
            render()
        }
        binding.screenTimeNext.setOnClickListener {
            if (weeksBack > 0) weeksBack--
            picked = -1
            render()
        }
        binding.screenTimeBars.onDay = { i ->
            picked = if (picked == i) -1 else i
            render()
        }
    }

    override fun onStart() {
        super.onStart()
        guard.start()
    }

    override fun onResume() {
        super.onResume()
        if (guard.check()) return
        ScreenUseHistory.cancelNotice(this)
        load()
    }

    override fun onStop() {
        guard.stop()
        super.onStop()
    }

    /** The store and today, off the main thread; then the page. */
    private fun load() {
        val app = applicationContext
        lifecycleScope.launch {
            val read = withContext(Dispatchers.IO) {
                val stored = ScreenUseHistory.read(app).days.filter { it.known }
                    .associate { LocalDate.parse(it.day.day) to it.day }
                val now = runCatching { ScreenTimeToday.refresh(app) }.getOrNull()
                stored to now
            }
            days = read.first
            today = read.second
            render()
        }
    }

    private fun zoneToday(): LocalDate = LocalDate.now(ZoneId.systemDefault())

    private fun render() {
        val todayDate = zoneToday()
        val thisMonday = mondayOf(todayDate)
        val oldest = days.keys.minOrNull()
        val maxBack = if (oldest == null) 0L else maxOf(0L, (thisMonday.toEpochDay() - mondayOf(oldest).toEpochDay()) / 7)
        weeksBack = weeksBack.coerceIn(0L, maxBack)
        val monday = thisMonday.minusWeeks(weeksBack)
        binding.screenTimePrev.visibility = if (weeksBack < maxBack) View.VISIBLE else View.INVISIBLE
        binding.screenTimeNext.visibility = if (weeksBack > 0) View.VISIBLE else View.INVISIBLE
        val pattern = DateTimeFormatter.ofPattern(getString(R.string.screen_time_date_pattern), locale())
        binding.screenTimeWeek.text = when (weeksBack) {
            0L -> getString(R.string.screen_time_this_week)
            1L -> getString(R.string.screen_time_last_week)
            else -> "${monday.format(pattern)}–${monday.plusDays(6).format(pattern)}"
        }
        // Each day: its stored count, else today's running value for its own date (D27).
        val week = (0L until 7L).map { monday.plusDays(it) }
        val shown: Map<LocalDate, ScreenDay> = week.mapNotNull { d ->
            (days[d] ?: today?.takeIf { it.day == d.toString() })?.let { d to it }
        }.toMap()
        val counted = week.mapNotNull { days[it]?.totalS }
        val previous = (1L..7L).mapNotNull { days[monday.minusDays(it)]?.totalS }
        val summary = weekSummary(counted, previous)
        val todayS = today?.takeIf { LocalDate.parse(it.day) in week && days[LocalDate.parse(it.day)] == null }?.totalS
        when {
            summary.avgS != null -> {
                binding.screenTimeBig.text = durationWords(this, summary.avgS)
                binding.screenTimeBigSub.text = getString(R.string.screen_time_per_day)
            }
            todayS != null -> {
                binding.screenTimeBig.text = durationWords(this, todayS)
                binding.screenTimeBigSub.text = getString(R.string.screen_time_today)
            }
            else -> {
                binding.screenTimeBig.text = "–"
                binding.screenTimeBigSub.text = ""
            }
        }
        val pickedDay = week.getOrNull(picked)?.takeIf { it in shown }
        if (pickedDay == null) picked = -1
        binding.screenTimeLine.text = when {
            pickedDay != null -> getString(
                R.string.screen_time_day,
                pickedDay.format(DateTimeFormatter.ofPattern("EEEE", locale())).replaceFirstChar { it.titlecase(locale()) } +
                    " " + pickedDay.format(pattern),
                durationWords(this, shown.getValue(pickedDay).totalS),
            )
            summary.counted > 0 -> {
                val total = getString(R.string.screen_time_total, durationWords(this, summary.totalS))
                summary.changePct?.let { "$total · ${changeWords(it)}" } ?: total
            }
            else -> ""
        }
        binding.screenTimeLine.visibility = if (binding.screenTimeLine.text.isEmpty()) View.GONE else View.VISIBLE
        // The week's three largest groups, by the policy's names now (a group gone is Annet's).
        val names = (cachedPolicy() as? CachedPolicy.Ok)?.policy?.timePolicy?.groups.orEmpty().associate { it.id to it.name }
        val groupSums = HashMap<Long, Long>()
        for (d in shown.values) for (g in d.groups) if (g.id in names) groupSums[g.id] = (groupSums[g.id] ?: 0L) + g.s
        val top = groupSums.entries.filter { it.value > 0 }.sortedWith(compareByDescending<Map.Entry<Long, Long>> { it.value }.thenBy { it.key })
            .take(3).map { it.key }
        val letters = getString(R.string.screen_time_letters).split(',')
        binding.screenTimeBars.bars = week.mapIndexed { i, d ->
            val day = shown[d]
            val parts = if (day == null) {
                emptyList()
            } else if (top.isEmpty()) {
                listOf(0 to day.totalS)
            } else {
                var rest = day.totalS
                val list = top.mapIndexed { rank, id ->
                    val s = minOf(rest, day.groups.filter { it.id == id }.sumOf { it.s })
                    rest -= s
                    rank to s
                }
                list + (3 to rest)
            }
            WeekBarsView.Bar(parts, missing = day == null && d.isBefore(todayDate), letter = letters.getOrElse(i) { "" })
        }
        binding.screenTimeBars.average = summary.avgS
        binding.screenTimeBars.legend = if (top.isEmpty()) emptyList() else
            top.mapIndexed { rank, id -> names.getValue(id) to rank } + (getString(R.string.screen_time_other) to 3)
        binding.screenTimeBars.selected = picked
        // Code QA L6: TalkBack reads the week day by day - each day's time, or "ikke målt" for a past day without one.
        val dayWords = DateTimeFormatter.ofPattern("EEEE", locale())
        binding.screenTimeBars.contentDescription = (listOf(binding.screenTimeWeek.text.toString()) +
            week.filter { !it.isAfter(todayDate) }.map { d ->
                val name = d.format(dayWords).replaceFirstChar { it.titlecase(locale()) } + " " + d.format(pattern)
                val time = shown[d]?.let { durationWords(this, it.totalS) } ?: getString(R.string.screen_time_missing_spoken)
                "$name: $time"
            }).joinToString(". ")
        // The lists: the tapped day's, else the week's.
        val listed = if (pickedDay != null) listOf(shown.getValue(pickedDay)) else shown.values.toList()
        val listedTotal = listed.sumOf { it.totalS }
        val groupRows = groupSums.keys.sortedByDescending { groupSums[it] }.mapNotNull { id ->
            val s = listed.sumOf { d -> d.groups.filter { it.id == id }.sumOf { it.s } }
            if (s > 0) names.getValue(id) to s else null
        }
        val grouped = groupRows.sumOf { it.second }
        val groupsWithRest = if (groupRows.isEmpty()) emptyList() else
            groupRows + listOfNotNull((getString(R.string.screen_time_other) to (listedTotal - grouped)).takeIf { it.second > 0 })
        fill(binding.screenTimeGroups, groupsWithRest.map { Triple(it.first, it.second, null as String?) })
        binding.screenTimeGroupsHeading.visibility = if (groupsWithRest.isEmpty()) View.GONE else View.VISIBLE
        val apps = HashMap<String, Pair<Long, String?>>()
        for (d in listed) for (a in d.apps) apps[a.pkg] = ((apps[a.pkg]?.first ?: 0L) + a.s) to (apps[a.pkg]?.second ?: a.label)
        val topApps = apps.entries.sortedWith(compareByDescending<Map.Entry<String, Pair<Long, String?>>> { it.value.first }.thenBy { it.key })
            .take(5).map { Triple(appName(it.key, it.value.second), it.value.first, it.key) }
        fill(binding.screenTimeTop, topApps)
        binding.screenTimeTopHeading.visibility = if (topApps.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun locale(): Locale = resources.configuration.locales[0]

    private fun changeWords(pct: Long): String = when {
        pct == 0L -> getString(R.string.screen_time_same)
        pct < 0 -> getString(R.string.screen_time_less, -pct)
        else -> getString(R.string.screen_time_more, pct)
    }

    private fun appName(pkg: String, label: String?): String = when (pkg) {
        VIBB_MESSAGES -> getString(R.string.screen_time_vibb_messages)
        VIBB_PHONE -> getString(R.string.screen_time_vibb_phone)
        VIBB_CALENDAR -> getString(R.string.screen_time_vibb_calendar)
        else -> if (pkg.startsWith("vibb:")) getString(R.string.screen_time_vibb_home) else label ?: pkg
    }

    /** [rows] (name, seconds, the package for an icon) into [list]. */
    private fun fill(list: LinearLayout, rows: List<Triple<String, Long, String?>>) {
        list.removeAllViews()
        list.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
        for ((name, seconds, pkg) in rows) {
            val row = ItemScreenTimeRowBinding.inflate(layoutInflater, list, true)
            row.screenTimeRowName.text = name
            row.screenTimeRowTime.text = durationWords(this, seconds)
            val icon: Drawable? = when {
                pkg == null -> null
                pkg.startsWith("vibb:") -> getDrawable(R.mipmap.ic_launcher)
                // Code QA L4: an app the device owner hides keeps its icon.
                else -> runCatching { packageManager.getApplicationIcon(packageManager.getApplicationInfo(pkg, ScreenUseHistory.hiddenToo)) }.getOrNull()
            }
            row.screenTimeRowIcon.visibility = if (icon == null) View.GONE else View.VISIBLE
            row.screenTimeRowIcon.setImageDrawable(icon)
        }
    }
}
