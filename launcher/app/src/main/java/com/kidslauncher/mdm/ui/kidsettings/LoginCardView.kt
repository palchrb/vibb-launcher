package com.kidslauncher.mdm.ui.kidsettings

import android.app.Activity
import android.graphics.Typeface
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.lock.ButtonRole
import com.kidslauncher.mdm.logins.LoginCard
import com.kidslauncher.mdm.server.AnchorNotice
import com.kidslauncher.mdm.timerules.RequestState
import com.kidslauncher.mdm.timerules.TimeAsk
import com.kidslauncher.mdm.ui.ClockFormat

/**
 * Design 156 §3 (the owner's mockup, 2026-12-04): Kid Settings' "Innlogging" card - the whole look in one place, over
 * the pure [com.kidslauncher.mdm.logins.loginCard]. One thing at a time in the card: the accent pill "Be om
 * innlogging"; the dim note pill ("Spurt kl. 14:02 · venter på svar"); "Åpen til 14:13" with a small accent dot; the
 * answer's line with the ringed "Spør igjen"; or the day's cap line alone. No card when nothing is offered or open.
 */
class LoginCardView(private val activity: Activity, private val section: View, private val line: TextView, private val pill: TextView) {
    /** Main thread only: a read is running, and (code QA nit) another was asked for meanwhile - read again when done. */
    private var loading = false
    private var again = false

    /** Reads the card off the main thread, then binds it (main thread). */
    fun load() {
        if (loading) {
            again = true
            return
        }
        loading = true
        val app = activity.applicationContext
        Thread {
            val now = TimeAsk.loginCardFor(app)
            activity.runOnUiThread {
                loading = false
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                bind(now)
                if (again) {
                    again = false
                    load()
                }
            }
        }.start()
    }

    private fun bind(now: TimeAsk.LoginCardNow) {
        val card = now.card
        if (card == null) {
            section.visibility = View.GONE
            return
        }
        section.visibility = View.VISIBLE
        val note = AnchorNotice.noteText(activity, now.note, login = true)
        when (card) {
            LoginCard.Ask -> {
                showLine(null)
                showPill(activity.getString(R.string.kid_login_ask), R.drawable.bg_lock_ask_fill, R.color.kid_ground, clickable = true)
            }
            is LoginCard.Open -> {
                showLine(activity.getString(R.string.kid_login_open, ClockFormat.formatClock(activity, card.untilMs)), open = true)
                hidePill()
            }
            is LoginCard.Note -> when {
                card.capped -> {
                    showLine(activity.getString(R.string.lock_ask_capped))
                    hidePill()
                }
                card.state is RequestState.Pending || card.state is RequestState.Waiting -> {
                    showLine(null)
                    showPill(note.orEmpty(), R.drawable.bg_lock_ask_dim, R.color.kid_core, clickable = false)
                }
                else -> {
                    showLine(note)
                    if (card.again) {
                        showPill(activity.getString(R.string.lock_ask_again), R.drawable.bg_lock_ask_outline, R.color.kid_accent, clickable = true)
                    } else {
                        hidePill()
                    }
                }
            }
        }
        if (line.visibility == View.GONE && pill.visibility == View.GONE) section.visibility = View.GONE
    }

    /** The card's line: [text] (`null`: none); [open] the mode's "Åpen til" - ink, extra bold, the dot before it. */
    private fun showLine(text: String?, open: Boolean = false) {
        if (text.isNullOrEmpty()) {
            line.visibility = View.GONE
            return
        }
        line.visibility = View.VISIBLE
        if (line.text.toString() != text) line.text = text
        line.setTextColor(ContextCompat.getColor(activity, if (open) R.color.kid_ink else R.color.kid_core))
        line.typeface = ResourcesCompat.getFont(activity, if (open) R.font.nunito_extrabold else R.font.nunito_bold) ?: Typeface.DEFAULT_BOLD
        line.setCompoundDrawablesRelativeWithIntrinsicBounds(if (open) R.drawable.ic_kid_login_dot else 0, 0, 0, 0)
        line.compoundDrawablePadding = (8 * activity.resources.displayMetrics.density).toInt()
    }

    private fun showPill(text: String, background: Int, color: Int, clickable: Boolean) {
        pill.visibility = View.VISIBLE
        if (pill.text.toString() != text) pill.text = text
        pill.setBackgroundResource(background)
        pill.setTextColor(ContextCompat.getColor(activity, color))
        pill.isClickable = clickable
        // As 153's block (code QA L3): always focusable, so TalkBack's focus stays on it as the pill turns into the note.
        pill.isFocusable = true
        pill.accessibilityDelegate = if (clickable) ButtonRole else null
        pill.setOnClickListener(
            if (clickable) {
                View.OnClickListener {
                    val app = activity.applicationContext
                    Thread { TimeAsk.askLoginNow(app) }.start()
                }
            } else {
                null
            },
        )
        if (!clickable) pill.isClickable = false
    }

    private fun hidePill() {
        pill.visibility = View.GONE
        pill.setOnClickListener(null)
    }
}
