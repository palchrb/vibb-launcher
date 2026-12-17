package com.kidslauncher.mdm.ui.day

import android.content.res.ColorStateList
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.recyclerview.widget.RecyclerView
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.day.DayRow
import com.kidslauncher.mdm.day.DayView
import com.kidslauncher.mdm.day.LegendEntry
import com.kidslauncher.mdm.day.RowKind
import com.kidslauncher.mdm.day.secondLine
import com.kidslauncher.mdm.notes.DayItem
import com.kidslauncher.mdm.notes.NotesDay
import com.kidslauncher.mdm.notes.ParentNotesStore
import com.kidslauncher.mdm.notes.dayItems
import com.kidslauncher.mdm.ui.ClockFormat

/** One day's rows (design 69 §2.1): all-day first, then the timed ones, then - with events from more than one calendar
 * (2026-10-27) - the key of dots and names; the empty day is one calm tile; `null` = not read yet (nothing shown). A
 * tap opens the event's own page. Design 162 §4.4: today's page leads with the Husk! card while [card] has notes,
 * whatever the day's read ([dayItems]). */
class DayListAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private var rows: List<DayRow> = emptyList()
    private var view: DayView? = null
    private var notes: NotesDay? = null
    private var items: List<DayItem> = emptyList()

    /** The day's key under the list, empty when the day has no event (DayView.legendShown). */
    private var legend: List<LegendEntry> = emptyList()

    /** The page's time column (px), measured at the first bind after a submit; 0 = not yet. */
    private var columnPx = 0

    fun submit(view: DayView?) {
        this.view = view
        rows = view?.let { it.allDay + it.timed }.orEmpty()
        legend = view?.takeIf { it.legendShown }?.legend.orEmpty()
        columnPx = 0
        items = dayItems(notes != null, view)
        notifyDataSetChanged()
    }

    /** Design 162 D17: the Husk! card's notes on this page (today's, inside the window), `null` for no card. */
    fun card(day: NotesDay?) {
        if (day == notes) return
        val had = notes != null
        notes = day
        items = dayItems(day != null, view)
        if (had && day != null) notifyItemChanged(0) else notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int = when (items[position]) {
        DayItem.Card -> CARD
        DayItem.Empty -> EMPTY
        is DayItem.Row -> ROW
        DayItem.Legend -> LEGEND
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            EMPTY -> object : RecyclerView.ViewHolder(inflater.inflate(R.layout.item_day_empty, parent, false)) {}
            LEGEND -> Legend(inflater.inflate(R.layout.item_day_legend, parent, false) as TextView)
            CARD -> NotesCard(inflater.inflate(R.layout.item_day_notes, parent, false))
            else -> Row(inflater.inflate(R.layout.item_day_event, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder) {
            is Row -> {
                if (columnPx == 0) columnPx = holder.columnFor(rows)
                val index = (items[position] as DayItem.Row).index
                // With more than one calendar on the day the row's TalkBack text names the calendar, as the key does.
                holder.bind(rows[index], columnPx, nameCalendar = legend.isNotEmpty())
            }
            is Legend -> holder.bind(legend)
            is NotesCard -> notes?.let { holder.bind(it) }
        }
    }

    /**
     * Design 162 D17, D25: the heading (the ring while a note is left; "Alt klart" when all are ticked) and one box per
     * note. A tap ticks or unticks at once ([ParentNotesStore.tick]: written, then sent); a ticked row is struck through
     * and dimmed and stays, so an untick is always there. Page tokens only.
     */
    class NotesCard(view: View) : RecyclerView.ViewHolder(view) {
        private val head: View = view.findViewById(R.id.day_notes_head)
        private val ring: View = view.findViewById(R.id.day_notes_ring)
        private val done: View = view.findViewById(R.id.day_notes_done)
        private val list: ViewGroup = view.findViewById(R.id.day_notes_rows)

        fun bind(day: NotesDay) {
            val context = itemView.context
            val allDone = day.allTicked
            ring.visibility = if (allDone) View.INVISIBLE else View.VISIBLE
            done.visibility = if (allDone) View.VISIBLE else View.GONE
            val title = context.getString(R.string.parent_notes_title)
            head.contentDescription = if (allDone) "$title, ${context.getString(R.string.parent_notes_all_done)}" else title
            ViewCompat.setAccessibilityHeading(head, true)
            while (list.childCount > day.notes.size) list.removeViewAt(list.childCount - 1)
            while (list.childCount < day.notes.size) {
                list.addView(LayoutInflater.from(context).inflate(R.layout.item_day_note, list, false))
            }
            day.notes.forEachIndexed { i, item ->
                val box = list.getChildAt(i) as android.widget.CheckBox
                box.text = item.note.text
                box.isChecked = item.ticked
                box.paintFlags = if (item.ticked) box.paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
                else box.paintFlags and android.graphics.Paint.STRIKE_THRU_TEXT_FLAG.inv()
                box.setTextColor(context.getColor(if (item.ticked) R.color.kid_page_dim else R.color.kid_page_ink))
                box.setOnClickListener { ParentNotesStore.tick(item.note.id, day.date, box.isChecked) }
            }
        }
    }

    /** The key: "● Skolen   ● Fotball   ● Mine", a DotSpan before each name that has a colour, wrapping as one text. */
    class Legend(private val text: TextView) : RecyclerView.ViewHolder(text) {
        fun bind(entries: List<LegendEntry>) {
            val density = text.resources.displayMetrics.density
            val line = SpannableStringBuilder()
            for ((i, entry) in entries.withIndex()) {
                if (i > 0) line.append(LEGEND_GAP)
                val color = entry.color
                if (color != null) {
                    val at = line.length
                    line.append(DOT_PLACEHOLDER)
                    line.setSpan(DotSpan(color.argb(text.context), (DOT_DP * density).toInt(), (DOT_GAP_DP * density).toInt()), at, at + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                line.append(entry.name)
            }
            text.text = line
            text.contentDescription = text.context.getString(R.string.day_legend_spoken, entries.joinToString(", ") { it.name })
        }
    }

    class Row(view: View) : RecyclerView.ViewHolder(view) {
        private val dot: View = view.findViewById(R.id.day_event_dot)
        private val start: TextView = view.findViewById(R.id.day_event_start)
        private val end: TextView = view.findViewById(R.id.day_event_end)
        private val title: TextView = view.findViewById(R.id.day_event_title)
        private val second: TextView = view.findViewById(R.id.day_event_second)
        private val more: View = view.findViewById(R.id.day_event_more)
        private val column: View = view.findViewById(R.id.day_event_time)
        private var cutByRule = false

        init {
            // The "›" shows when a text was cut: by the first-sentence rule, or by the two-line caps after layout.
            view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val cut = cutByRule || ellipsized(title) || ellipsized(second)
                val wanted = if (cut) View.VISIBLE else View.INVISIBLE
                if (more.visibility != wanted) more.visibility = wanted
            }
        }

        private fun ellipsized(text: TextView): Boolean {
            if (text.visibility != View.VISIBLE) return false
            // A word cut to "…" by the title's whole-word rule counts too (size-fixes code QA L3).
            if ((text as? com.kidslauncher.mdm.ui.WholeWordTextView)?.wordEllipsized == true) return true
            val layout: Layout = text.layout ?: return false
            return layout.lineCount > 0 && layout.getEllipsisCount(layout.lineCount - 1) > 0
        }

        /** The widest time text of [rows] at this row's paints (each text one line), as [timeColumnPx] wants it. */
        fun columnFor(rows: List<DayRow>): Int {
            val context = itemView.context
            val widest = rows.maxOfOrNull { row ->
                val (from, until) = times(context, row)
                maxOf(start.paint.measureText(from), end.paint.measureText(until))
            } ?: 0f
            val density = context.resources.displayMetrics.density
            return com.kidslauncher.mdm.day.timeColumnPx(widest, (TIME_COLUMN_MIN_DP * density).toInt(), density.toInt().coerceAtLeast(1))
        }

        fun bind(row: DayRow, columnPx: Int, nameCalendar: Boolean = false) {
            val context = itemView.context
            val (from, until) = times(context, row)
            if (columnPx > 0 && column.layoutParams.width != columnPx) {
                column.layoutParams = column.layoutParams.also { it.width = columnPx }
            }
            // The calendar's dot; without a colour the column stays (invisible), so the times keep one left edge.
            val color = row.color
            dot.visibility = if (color != null) View.VISIBLE else View.INVISIBLE
            if (color != null) dot.backgroundTintList = ColorStateList.valueOf(color.argb(context))
            start.text = from
            // Every timed start peach, the kid's own too: the dot and the key say the calendar (the user, 2026-11-09).
            start.setTextColor(context.getColor(if (row.kind == RowKind.ALL_DAY) R.color.kid_page_dim else R.color.kid_page_accent))
            end.text = until
            end.visibility = if (until.isEmpty()) View.GONE else View.VISIBLE
            title.text = row.title
            // The kid's own events say their calendar (§1b), every other the location, else the description's first
            // sentence; an ongoing one starts with "Pågår nå".
            val line = if (row.ownedByVibb && row.location.isBlank()) com.kidslauncher.mdm.day.Cut(row.calendarName, false)
            else secondLine(row.location, row.description)
            cutByRule = line.cut
            val shown = when {
                row.ongoing && line.text.isNotEmpty() -> context.getString(R.string.day_ongoing_with, line.text)
                row.ongoing -> context.getString(R.string.day_ongoing)
                else -> line.text
            }
            second.text = shown
            second.visibility = if (shown.isEmpty()) View.GONE else View.VISIBLE
            itemView.setBackgroundResource(if (row.ongoing) R.drawable.bg_day_event_now else R.drawable.bg_day_event)
            more.visibility = if (cutByRule) View.VISIBLE else View.INVISIBLE
            // One TalkBack node: "Pågår nå, 14:45 til 15:30, SFO: Leksehjelp" - ", Skolen" too on a day with more than
            // one calendar (the dot's meaning, as the key gives it).
            val spokenTime = when {
                row.kind == RowKind.ALL_DAY -> context.getString(R.string.day_all_day)
                until.isEmpty() -> from
                else -> context.getString(R.string.day_spoken_time, from, until)
            }
            val spoken = listOfNotNull(
                context.getString(R.string.day_ongoing).takeIf { row.ongoing },
                spokenTime,
                row.title,
                row.calendarName.takeIf { nameCalendar },
            )
            itemView.contentDescription = spoken.joinToString(", ")
            ViewCompat.replaceAccessibilityAction(
                itemView,
                AccessibilityActionCompat.ACTION_CLICK,
                context.getString(R.string.day_open_event),
                null,
            )
            itemView.setOnClickListener { context.startActivity(EventActivity.intent(context, row)) }
        }
    }

    private companion object {
        const val EMPTY = 0
        const val ROW = 1
        const val LEGEND = 2
        const val CARD = 3

        /** The key's dot: the rows' 8 dp, 6 dp before the name; three spaces between entries. */
        const val DOT_DP = 8
        const val DOT_GAP_DP = 6
        const val DOT_PLACEHOLDER = "\u25CF"
        const val LEGEND_GAP = "   "

        /** The time column's least width (dp): a 24-hour "14:45" at font 1.0. */
        const val TIME_COLUMN_MIN_DP = 56

        /** A row's two time lines: the start (or "Hele") over the end (or "dagen"); a multi-day row's arrow. Times in
         * 12 h carry their AM/PM (E5's L4). */
        fun times(context: android.content.Context, row: DayRow): Pair<String, String> {
            val time = { ms: Long -> ClockFormat.formatClock(context, ms) }
            val arrow = context.getString(R.string.day_continues)
            return when (row.kind) {
                RowKind.ALL_DAY -> context.getString(R.string.day_all_day_top) to context.getString(R.string.day_all_day_bottom)
                RowKind.TIMED -> time(row.begin) to if (row.end > row.begin) time(row.end) else ""
                RowKind.FIRST_DAY -> time(row.begin) to arrow
                RowKind.LAST_DAY -> arrow to time(row.end)
            }
        }
    }
}
