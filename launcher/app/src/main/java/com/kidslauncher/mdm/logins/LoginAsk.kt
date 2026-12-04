package com.kidslauncher.mdm.logins

import android.os.Handler
import android.os.Looper
import com.kidslauncher.mdm.timerules.AskStep
import com.kidslauncher.mdm.timerules.RequestState
import java.util.concurrent.CopyOnWriteArraySet

/*
 * Design 156 §3: the kid's login ask - when Kid Settings offers it (D6), what a tap does, and which card shows. Pure and
 * JVM-tested (`LoginAskTest` over `time_request.json`'s `login_states` rows); the record and its upload are design 153's
 * (`TimeRequests`, `AskSource.Login`), the card's view one small binder (`ui/kidsettings/LoginCardView.kt`).
 */

/** The policy still takes a login ask (D14): the role on (Chrome not ticked, a managed phone) with a site listed and
 * the parent's asks on. */
fun loginAsksOpen(policy: LoginBrowserPolicy?, allowlist: List<String>?): Boolean {
    val role = loginRoleOf(policy, allowlist)
    return role is LoginRole.On && role.hosts.isNotEmpty() && policy?.asks == true
}

/** D6's inputs, read fresh at each render and at the tap. */
data class LoginAskInputs(
    /** The role `On` ([loginRoleOf]). */
    val roleOn: Boolean,
    /** Chrome's lockdown written and read back (`BrowserConfig`'s ready). */
    val roleReady: Boolean,
    /** The role's sites, each through [loginEntry]. */
    val hosts: List<String>,
    /** The parent's "Forespørsler" (D14). */
    val asks: Boolean,
    /** The link gate on. */
    val gateOn: Boolean,
    /** Vibb One holds `ROLE_BROWSER`. */
    val roleHeld: Boolean,
    /** A pause or the parent code's override. */
    val lifted: Boolean,
    /** A time rule or the used-up screen time locks the phone. */
    val timeLocked: Boolean,
    /** Play's update window. */
    val updateWindow: Boolean,
    /** A login window or the login mode is open. */
    val windowOpen: Boolean,
    val enrolled: Boolean,
)

/** D6: a yes could open Chrome now - only then is "Be om innlogging" offered. */
fun loginAskOffered(i: LoginAskInputs): Boolean =
    i.roleOn && i.roleReady && i.hosts.isNotEmpty() && i.asks && i.gateOn && i.roleHeld && !i.lifted &&
        !i.timeLocked && !i.updateWindow && !i.windowOpen && i.enrolled

/** The tap's step (153's `askStep` shape): ASK only while [offered] and the state may ask (Idle, or answered with the
 * day's three not used). */
fun loginAskStep(offered: Boolean, state: RequestState): AskStep {
    val askable = state == RequestState.Idle || (state is RequestState.Answered && state.canAskAgain)
    return if (offered && askable) AskStep.ASK else AskStep.IGNORE
}

/** The Kid Settings card (§3's table): the pill, a note (153's words) with "Spør igjen" or the cap's line, or the mode
 * open until [Open.untilMs]. */
sealed interface LoginCard {
    data object Ask : LoginCard

    data class Note(val state: RequestState, val again: Boolean, val capped: Boolean) : LoginCard

    data class Open(val untilMs: Long) : LoginCard
}

/**
 * The card for [state] (the login ask's, `TimeRequests.loginState`) with the mode ending at [modeEndsMs] (wall clock,
 * `null` while no mode is open): the mode open wins; a request on its way or answered shows its note - "Spør igjen"
 * while [offered] and under the three, the cap's line once they are used; Idle shows the pill only while offered;
 * Capped (no record of today) shows the cap's line only while offered. Nothing else: no card. Code QA L3: an ask on
 * its way or waiting shows only while the policy still takes one ([asksOpen], [loginAsksOpen]) - the parent turning asks
 * or the role off closes it on the server, so "venter på svar" would wait for nothing until midnight.
 */
fun loginCard(offered: Boolean, modeEndsMs: Long?, state: RequestState, asksOpen: Boolean = true): LoginCard? = when {
    modeEndsMs != null -> LoginCard.Open(modeEndsMs)
    state is RequestState.Pending || state is RequestState.Waiting ->
        if (asksOpen) LoginCard.Note(state, again = false, capped = false) else null
    state is RequestState.Answered -> LoginCard.Note(state, again = offered && state.canAskAgain, capped = !state.canAskAgain)
    state == RequestState.Capped -> if (offered) LoginCard.Note(state, again = false, capped = true) else null
    else -> if (offered) LoginCard.Ask else null
}

/** The card's listeners (Kid Settings while it shows): told on the main thread when the login record or the mode
 * changes. */
object LoginAskEvents {
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val main by lazy { Handler(Looper.getMainLooper()) }

    fun add(listener: () -> Unit) {
        listeners += listener
    }

    fun remove(listener: () -> Unit) {
        listeners -= listener
    }

    fun changed() {
        if (listeners.isEmpty()) return
        try {
            main.post { listeners.forEach { it() } }
        } catch (e: RuntimeException) {
            // No main looper (a JVM test): nobody listens there.
        }
    }
}
