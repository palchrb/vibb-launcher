package com.kidslauncher.mdm.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.lock.ButtonRole
import com.kidslauncher.mdm.server.AnchorNotice

/*
 * Design 100 §8.3's ask block, for the time-rule screen and (design 153 §4.3) an app group's sheet: one binder, each
 * screen with its own [AskLook]. Code QA L2 (only a changed text is set: a live region speaks every text set) and L3
 * (the pill always focusable, so TalkBack's focus stays on it as "Be om mer tid" turns into the note) hold for both.
 */

/** What the block's pill is: the accent "Be om mer tid", the open request's note (text, not clickable), or the ringed
 * "Spør igjen". */
enum class AskPill { ASK, NOTE, AGAIN }

/** What the block shows (pure, `AskBlockTest`): the [line] above the pill, the pill's [pillText] and [pill] kind (no
 * pill: `null`), and the day's cap line ([capped]). */
data class AskShown(val line: String?, val pillText: String?, val pill: AskPill?, val capped: Boolean)

/** [ask] as the block shows it, [note] the note's words (`AnchorNotice.noteText`), [askText] "Be om mer tid",
 * [againText] "Spør igjen". */
fun askShown(ask: LockAsk, note: String?, askText: String, againText: String): AskShown = when {
    ask == LockAsk.Button -> AskShown(null, askText, AskPill.ASK, capped = false)
    ask is LockAsk.Note && ask.again == AgainPart.NONE ->
        if (note == null) AskShown(null, null, null, capped = false) else AskShown(null, note, AskPill.NOTE, capped = false)
    ask is LockAsk.Note && ask.again == AgainPart.ASK_AGAIN -> AskShown(note, againText, AskPill.AGAIN, capped = false)
    else -> AskShown(note, null, null, capped = true)
}

/** A screen's look of the block: the note pill's background (`null`: none - the sheet's note is a plain line), its
 * text colour and gravity, and the "Spør igjen" ring. */
data class AskLook(val noteBackground: Int?, val noteColor: Int, val noteGravity: Int, val againBackground: Int)

/** The block's views: the [block] around them, the [line], the [pill] and the [capped] line. */
data class AskViews(val block: View, val line: TextView, val pill: TextView, val capped: TextView)

object AskBlock {
    /** The time-rule screen's (design 100 §8.3): the note in a dim pill, the dim ring. */
    val LOCK = AskLook(R.drawable.bg_lock_ask_dim, R.color.kid_core, Gravity.CENTER, R.drawable.bg_lock_ask_outline)

    /** An app group's sheet (design 153 §4.3): the note as a dim line, the ring on no fill (the lock's dim fill
     * doesn't suit the sheet's ground in Lys). */
    val SHEET = AskLook(null, R.color.kid_core_dim, Gravity.START or Gravity.CENTER_VERTICAL, R.drawable.bg_sheet_ask_outline)

    /** Binds [ask] to [views] in [look]; `null` hides the block. */
    fun bind(context: Context, views: AskViews, ask: LockAsk?, look: AskLook) {
        if (ask == null) {
            views.block.visibility = View.GONE
            return
        }
        views.block.visibility = View.VISIBLE
        val note = (ask as? LockAsk.Note)?.let { AnchorNotice.noteText(context, it.note) }
        val shown = askShown(ask, note, context.getString(R.string.anchor_ask_more_time), context.getString(R.string.lock_ask_again))
        val line = views.line
        if (line.text.toString() != shown.line.orEmpty()) line.text = shown.line
        line.visibility = if (shown.line == null) View.GONE else View.VISIBLE
        views.capped.visibility = if (shown.capped) View.VISIBLE else View.GONE
        val pill = views.pill
        val kind = shown.pill
        if (kind == null || shown.pillText == null) {
            pill.visibility = View.GONE
            return
        }
        pill.visibility = View.VISIBLE
        if (pill.text.toString() != shown.pillText) pill.text = shown.pillText
        val clickable = kind != AskPill.NOTE
        // A note with no pill around it lines up with the sheet's other lines (2 dp in); a pill keeps its 20 dp.
        val density = context.resources.displayMetrics.density
        val inset = ((if (kind == AskPill.NOTE && look.noteBackground == null) 2 else 20) * density).toInt()
        pill.setPaddingRelative(inset, pill.paddingTop, inset, pill.paddingBottom)
        when (kind) {
            AskPill.ASK -> {
                pill.setBackgroundResource(R.drawable.bg_lock_ask_fill)
                pill.setTextColor(ContextCompat.getColor(context, R.color.kid_ground))
                pill.gravity = Gravity.CENTER
                pill.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17f)
            }
            AskPill.NOTE -> {
                if (look.noteBackground == null) pill.background = null else pill.setBackgroundResource(look.noteBackground)
                pill.setTextColor(ContextCompat.getColor(context, look.noteColor))
                pill.gravity = look.noteGravity
                pill.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
            }
            AskPill.AGAIN -> {
                pill.setBackgroundResource(look.againBackground)
                pill.setTextColor(ContextCompat.getColor(context, R.color.kid_accent))
                pill.gravity = Gravity.CENTER
                pill.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17f)
            }
        }
        pill.isClickable = clickable
        // Code QA L3: always focusable - TalkBack's focus stays on the pill as it turns into the note.
        pill.isFocusable = true
        pill.accessibilityDelegate = if (clickable) ButtonRole else null
    }
}
