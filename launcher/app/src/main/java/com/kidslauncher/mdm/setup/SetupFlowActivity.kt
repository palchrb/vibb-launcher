package com.kidslauncher.mdm.setup

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.assistant.AirplaneOn
import com.kidslauncher.mdm.assistant.AirplaneRuntime
import com.kidslauncher.mdm.assistant.AssistantSetup
import com.kidslauncher.mdm.databinding.ActivitySetupFlowBinding
import com.kidslauncher.mdm.map.MapLinkStep
import com.kidslauncher.mdm.push.SyncRunner
import com.kidslauncher.mdm.server.AppEnforcer
import com.kidslauncher.mdm.server.ParentPinEntry
import com.kidslauncher.mdm.server.RelockTrigger
import com.kidslauncher.mdm.server.RestrictionsPause
import com.kidslauncher.mdm.server.SystemPageAccess
import com.kidslauncher.mdm.server.WindowRelock
import com.kidslauncher.mdm.server.systemPageAccess
import com.kidslauncher.mdm.ui.ParentPinDialog
import com.kidslauncher.mdm.ui.UIObjectActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val LOG_TAG = "SetupFlow"

/** The sync reason of the flow's returns, ticks and "Prøv igjen" (design 114 §4.1). */
const val SETUP_SYNC_REASON = "setup"

/**
 * Design 114 §6.2: the guided setup - one step a screen, in table order, over the missing steps that apply, read live.
 * In the setup hold Home leads here (guidance, not a lock: Back does nothing, Home brings this task back); from parent
 * Settings' "Oppsett" row and from the setup notification it opens too. Its own task (QA M2), so a Home press from
 * Android's page returns to the same screen; the run's skips live in [SetupRun]. Its only lasting acts are a tick of a
 * parent step and "Ferdig", which locks.
 */
class SetupFlowActivity : UIObjectActivity() {
    private lateinit var binding: ActivitySetupFlowBinding
    private var job: Job? = null
    private val handler = Handler(Looper.getMainLooper())

    /** The step whose page is open now (its window ends at the return). */
    private var openedStep: SetupStep? = null
    /** Design 110's step 2 between "Åpne" and its page: MapLinkStep.begin runs (code QA L1). */
    private var mapStepOpening = false
    private var callFilterQueue: List<Intent> = emptyList()

    /** Design 98 §3.5: the Wi-Fi panel opened from here; its return (or a resume after a pause while it was up) ends
     * the step. The route's own voice activity pauses this screen before the panel opens - that resume must not. */
    private var wifiPanelShown = false
    private var wifiPanelPaused = false

    /** When the Wait screen first showed (its buttons come after [FLOW_WAIT_BUTTONS_MS], QA M3). */
    private var waitSinceMs: Long? = null

    /** The run was shown in the setup hold: when the hold ends, the flow closes and Home is the child's. */
    private var heldRun = false

    /** Design 154 §3.5: the dictionary's download and its retries are running; its line ([dictionaryLine]). */
    private var dictionaryFetching = false
    private var dictionaryLine: Int? = null

    private val pageLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { pageReturned() }

    private val windowListener: () -> Unit = {
        if (!AssistantSetup.setupWindowOpen()) {
            SetupRun.reset()
            if (heldRun) finish() else refresh()
        } else {
            refresh()
        }
    }
    private val appliedListener: () -> Unit = { handler.post { refresh() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySetupFlowBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (intent?.getBooleanExtra(EXTRA_FROM_SETTINGS, false) == true && savedInstanceState == null) SetupRun.reset()
        // Code QA L4: the page in flight survives a recreation, so its window still ends at the return.
        savedInstanceState?.let { state ->
            openedStep = state.getString(STATE_OPENED)?.let { SetupStep.of(it) }
            wifiPanelShown = state.getBoolean(STATE_WIFI_SHOWN)
            wifiPanelPaused = state.getBoolean(STATE_WIFI_PAUSED)
            heldRun = state.getBoolean(STATE_HELD)
            callFilterQueue = state.getParcelableArrayList(STATE_QUEUE, Intent::class.java).orEmpty()
        }
        // §6.2.1: Back does nothing while the hold lasts (a dispatcher callback: predictive back on 16 at targetSdk 36
        // never calls onBackPressed); otherwise it closes the flow.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!RestrictionsPause.holdActive()) {
                    SetupRun.clearReturnAfterPause()
                    finish()
                }
            }
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_OPENED, openedStep?.key)
        outState.putBoolean(STATE_WIFI_SHOWN, wifiPanelShown)
        outState.putBoolean(STATE_WIFI_PAUSED, wifiPanelPaused)
        outState.putBoolean(STATE_HELD, heldRun)
        outState.putParcelableArrayList(STATE_QUEUE, ArrayList(callFilterQueue))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_FROM_SETTINGS, false)) SetupRun.reset()
    }

    override fun onResume() {
        super.onResume()
        // Code QA L6: the hold ended while Android's page was in front - close into Home, not "Not open".
        if (heldRun && !RestrictionsPause.holdActive()) {
            SetupRun.reset()
            finish()
            return
        }
        WindowRelock.addListener(windowListener)
        AppEnforcer.addAppliedListener(appliedListener)
        if (wifiPanelShown && wifiPanelPaused) endWifiStepNow("resume")
        // Design 154 §3.5: HeliBoard copied the dictionary in its onCreate - the flow's copy goes.
        if (!dictionaryFetching) {
            val app = applicationContext
            lifecycleScope.launch(Dispatchers.IO) { com.kidslauncher.mdm.keyboard.KeyboardDictionary.deleteCopy(app) }
        }
        refresh()
    }

    /** Android 16's Internet panel (row 5) is a SystemUI dialog over this screen: no pause, no resume, no result after
     * the switch - the step is read again when the screen gets its focus back (the emulator gate of 2026-11-19). */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) refresh()
    }

    /** "Sett på pause i 2 t" (the gate of 2026-11-19, row 13): the pause's leave of lock task clears the flow's task -
     * Android 14 starts Home (whose resume brings the flow back), Android 16 leaves Settings in front. Either way the
     * flow comes back once, unless the parent closed it. */
    override fun onDestroy() {
        if (!isChangingConfigurations) {
            val app = applicationContext
            handler.postDelayed({
                if (SetupRun.takeReturnAfterPause(SystemClock.elapsedRealtime(), AssistantSetup.setupWindowOpen())) {
                    try {
                        app.startActivity(intent(app))
                    } catch (e: Exception) {
                        Log.w(LOG_TAG, "Couldn't bring the flow back: ${e.javaClass.simpleName}")
                    }
                }
            }, FLOW_RETURN_DELAY_MS)
        }
        super.onDestroy()
    }

    override fun onPause() {
        if (wifiPanelShown) wifiPanelPaused = true
        WindowRelock.removeListener(windowListener)
        AppEnforcer.removeAppliedListener(appliedListener)
        handler.removeCallbacksAndMessages(null)
        super.onPause()
    }

    /** One screen's state, read off the main thread. */
    private class State(
        val screen: FlowScreen,
        val access: SystemPageAccess?,
        val pages: List<Intent>,
        val progress: Pair<Int, Int>?,
        val windowOpen: Boolean,
        val hold: Boolean,
        val dialerRole: Boolean = false,
        /** Design 154 §3.7: why the `keyboard` step is missing, on its screen. */
        val keyboardWhy: com.kidslauncher.mdm.keyboard.KeyboardWhy? = null,
    )

    private fun compute(app: Context): State {
        val windowOpen = AssistantSetup.setupWindowOpen()
        val missing = SetupReadings.missing(app)
        val screens = flowScreens(missing, SetupRun.skipped(), windowOpen, SetupReadings.policyKnown())
        val first = screens.first()
        var pages = emptyList<Intent>()
        var access: SystemPageAccess? = null
        if (first is FlowScreen.Step) {
            val step = first.step
            SetupRun.markShown(step.key)
            pages = if (step == SetupStep.WIFI_AIRPLANE) {
                if (AirplaneRuntime.roleHeld(app)) SetupPages.intents(app, step) else emptyList()
            } else {
                SetupPages.intents(app, step)
            }
            // Design 114b: a step done in the PWA has no page here - its line and "Senere" only.
            if (!step.inPwa) access = systemPageAccess(
                pageAvailable = pages.isNotEmpty(),
                windowOpen = windowOpen,
                overrideApplied = AppEnforcer.lastEnforcedOverride == true,
                pageMissing = step.key in SetupRun.pageMissing(),
            )
        }
        val steps = screens.filterIsInstance<FlowScreen.Step>().map { it.step }
        val progress = if (first is FlowScreen.Step) flowProgress(SetupRun.shown(), steps) else null
        AssistantSetup.refreshNotice(app)
        val dialerRole = first is FlowScreen.Step && first.step == SetupStep.VIBB_NOTIFICATIONS &&
            com.kidslauncher.mdm.calls.CallSystem.dialerRoleHeld(app)
        val keyboardWhy = if (first is FlowScreen.Step && first.step == SetupStep.KEYBOARD) {
            com.kidslauncher.mdm.keyboard.KeyboardRuntime.report(app)?.why
        } else {
            null
        }
        return State(first, access, pages, progress, windowOpen, RestrictionsPause.holdActive(), dialerRole, keyboardWhy)
    }

    private fun refresh() {
        val app = applicationContext
        job?.cancel()
        job = lifecycleScope.launch {
            val state = withContext(Dispatchers.IO) {
                try {
                    compute(app)
                } catch (e: Exception) {
                    Log.w(LOG_TAG, "Reading the steps failed: ${e.javaClass.simpleName}")
                    null
                }
            } ?: return@launch
            render(state)
        }
    }

    private fun button(view: Button, text: Int?, action: (() -> Unit)?) {
        view.visibility = if (text == null) View.GONE else View.VISIBLE
        if (text == null) return
        view.setText(text)
        view.isEnabled = action != null
        view.setOnClickListener { action?.invoke() }
    }

    private fun render(state: State) {
        if (state.hold) heldRun = true
        binding.setupList.removeAllViews()
        binding.setupProgress.visibility = if (state.progress != null) View.VISIBLE else View.GONE
        state.progress?.let { (i, n) -> binding.setupProgress.text = getString(R.string.setup_flow_progress, i, n) }
        if (state.screen !is FlowScreen.Wait) waitSinceMs = null
        when (val screen = state.screen) {
            FlowScreen.NotOpen -> {
                binding.setupTitle.setText(R.string.settings_setup_title)
                binding.setupLine.text = ""
                button(binding.setupPrimary, R.string.setup_flow_pause) { pauseWithPin() }
                button(binding.setupSecondary, null, null)
                button(binding.setupTertiary, null, null)
            }
            FlowScreen.Wait -> {
                val since = waitSinceMs ?: SystemClock.elapsedRealtime().also { waitSinceMs = it }
                val waited = SystemClock.elapsedRealtime() - since
                binding.setupTitle.setText(R.string.setup_flow_wait)
                binding.setupLine.text = ""
                if (waited >= FLOW_WAIT_BUTTONS_MS) {
                    button(binding.setupPrimary, R.string.setup_flow_retry) {
                        SyncRunner.request(applicationContext, SETUP_SYNC_REASON)
                    }
                    button(binding.setupSecondary, R.string.setup_flow_finish) { finishFlow() }
                } else {
                    button(binding.setupPrimary, null, null)
                    button(binding.setupSecondary, null, null)
                    handler.postDelayed({ refresh() }, FLOW_WAIT_BUTTONS_MS - waited + 100)
                }
                button(binding.setupTertiary, null, null)
            }
            is FlowScreen.Step -> renderStep(screen.step, state)
            is FlowScreen.End -> {
                binding.setupTitle.text = if (screen.left == 0) {
                    getString(R.string.setup_flow_ready)
                } else {
                    resources.getQuantityString(R.plurals.setup_flow_left, screen.left, screen.left)
                }
                for (step in screen.leftSteps) {
                    val row = layoutInflater.inflate(android.R.layout.simple_list_item_1, binding.setupList, false) as TextView
                    row.setText(step.nameRes)
                    row.setOnClickListener {
                        SetupRun.unskip(step.key)
                        refresh()
                    }
                    binding.setupList.addView(row)
                }
                binding.setupLine.text = if (state.windowOpen) getString(R.string.setup_flow_finish_line) else ""
                button(binding.setupPrimary, R.string.setup_flow_finish) { finishFlow() }
                button(binding.setupSecondary, null, null)
                button(binding.setupTertiary, null, null)
            }
        }
    }

    private fun renderStep(step: SetupStep, state: State) {
        binding.setupTitle.setText(step.nameRes)
        val access = state.access
        // Design 154 §7: HeliBoard asking for the network or under another key - nothing to do on the phone.
        val keyboardNothingHere = when (state.keyboardWhy) {
            com.kidslauncher.mdm.keyboard.KeyboardWhy.NETWORK -> R.string.setup_how_keyboard_network
            com.kidslauncher.mdm.keyboard.KeyboardWhy.SIGNER -> R.string.setup_how_keyboard_signer
            else -> null
        }.takeIf { step == SetupStep.KEYBOARD }
        binding.setupLine.text = when {
            keyboardNothingHere != null -> getString(keyboardNothingHere)
            access == SystemPageAccess.WAIT -> getString(R.string.setup_flow_wait)
            access == SystemPageAccess.NO_PAGE -> getString(R.string.setup_flow_no_page)
            else -> listOfNotNull(
                setupHowRes(step, android.os.Build.VERSION.SDK_INT)?.let { getString(it) },
                // Design 107's gate §6ax: while Vibb is the dialer Android greys an off channel's switch.
                getString(R.string.setup_how_vibb_notifications_role).takeIf { step == SetupStep.VIBB_NOTIFICATIONS && state.dialerRole },
                // Design 154 §3.5: the dictionary's download, or its failure.
                dictionaryLine?.let { getString(it) }.takeIf { step == SetupStep.KEYBOARD_DICTIONARY },
            ).joinToString("\n")
        }
        val buttons = flowButtons(step, pageMissing = access == SystemPageAccess.NO_PAGE || keyboardNothingHere != null)
        val fetching = step == SetupStep.KEYBOARD_DICTIONARY && dictionaryFetching
        val views = listOf(binding.setupPrimary, binding.setupSecondary, binding.setupTertiary)
        for ((i, view) in views.withIndex()) {
            val which = buttons.getOrNull(i)
            when (which) {
                null -> button(view, null, null)
                FlowButton.OPEN -> button(view, R.string.setup_flow_open, if (access == SystemPageAccess.CAN_OPEN && !fetching) ({ open(step, state.pages) }) else null)
                FlowButton.LATER -> button(view, R.string.setup_flow_later) { skip(step) }
                FlowButton.SKIP -> button(view, R.string.setup_flow_skip) { skip(step) }
                FlowButton.DID_IT -> button(view, R.string.setup_flow_did_it) { tick(step) }
            }
        }
    }

    private fun skip(step: SetupStep) {
        SetupRun.skip(step.key)
        refresh()
    }

    /** §4.4: "Gjort" - the tick waits in the pending set (the row leaves at once) and goes with the next sync. */
    private fun tick(step: SetupStep) {
        val app = applicationContext
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { SetupTicks.add(app, step) }
            SyncRunner.request(app, SETUP_SYNC_REASON)
            refresh()
        }
    }

    /** "Sett på pause i 2 t": the parent PIN through the gate, as Settings' switch. */
    private fun pauseWithPin() {
        ParentPinDialog.show(
            this,
            lifecycleScope,
            ParentPinEntry.PAUSE,
            title = R.string.settings_mdm_restrictions_paused_pin_title,
            notConfigured = R.string.toast_mdm_pause_needs_pin,
        ) {
            // Leaving lock task clears the flow's task and Android starts Home; Home's resume brings the flow back.
            SetupRun.markPausedFromFlow(SystemClock.elapsedRealtime())
            refresh()
        }
    }

    /** "Ferdig" (§6.1.3): ends the window if one is open - the hold or a pause - before the flow finishes into Home
     * (QA M2: synchronous, so Home's resume can't still see the hold); without a window it only closes. */
    private fun finishFlow() {
        val app = applicationContext
        if (AssistantSetup.setupWindowOpen()) {
            try {
                WindowRelock.lockAgain(app, RelockTrigger.LOCK_AGAIN)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Lock again failed", e)
            }
        }
        SetupRun.reset()
        SetupRun.clearReturnAfterPause()
        heldRun = false
        finish()
    }

    /** "Åpne": the step's page, inside design 98's windows where the step needs one. */
    private fun open(step: SetupStep, pages: List<Intent>) {
        val app = applicationContext
        when (step) {
            SetupStep.ASSISTANT, SetupStep.DEFAULT_APPS -> lifecycleScope.launch {
                // Row 14 (QA H1): the window opened without a new snapshot, so the page is usable and the comparison
                // stays against the original holders.
                withContext(Dispatchers.IO) { AssistantSetup.openPickWindow(app, keepSnapshot = step == SetupStep.DEFAULT_APPS) }
                launchPages(step, pages)
            }
            // Design 114b: the early step asks for the same two roles, in the same window.
            SetupStep.CALL_FILTER, SetupStep.CALL_FILTER_EARLY -> lifecycleScope.launch {
                val requests = withContext(Dispatchers.IO) {
                    AssistantSetup.openPickWindow(app)
                    AssistantSetup.screeningRoleIntents(app)
                }
                callFilterQueue = requests.drop(1)
                val first = requests.firstOrNull()
                if (first == null || !launch(step, first)) AssistantSetup.endPickWindow(app, "call_filter")
            }
            // Design 119: the browser role's request, DISALLOW_CONFIG_DEFAULT_APPS lifted while its dialog is open (M5).
            SetupStep.VIBB_BROWSER -> lifecycleScope.launch {
                val first = withContext(Dispatchers.IO) {
                    com.kidslauncher.mdm.logins.BrowserRoleStep.open(app)
                    com.kidslauncher.mdm.logins.BrowserRoleStep.requestIntents(app).firstOrNull()
                }
                if (first == null || !launch(step, first)) com.kidslauncher.mdm.logins.BrowserRoleStep.end(app)
            }
            SetupStep.WIFI_AIRPLANE -> lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) { AssistantSetup.startWifiStep(app) }
                if (result != AirplaneOn.GO) {
                    Toast.makeText(app, R.string.settings_wifi_apm_failed, Toast.LENGTH_LONG).show()
                } else {
                    wifiPanelShown = true
                    wifiPanelPaused = false
                    if (!launch(step, AssistantSetup.wifiPanelIntent())) endWifiStepNow("no_panel")
                }
            }
            // Design 110's step 2 (finding 1): the apps holding Vibb One's hosts suspended while its page is open, so
            // "Add link" offers them all; given back at the return ([pageReturned]), or by MapLinkStep's own limits.
            // Code QA L1: "Åpne" again while the page opens or is open does nothing (a second page's return would give
            // the apps back under the first). L2: a recreation or finish during begin still gives them back.
            SetupStep.MAP_VIBB_LINKS -> if (!mapStepOpening && openedStep == null) {
                mapStepOpening = true
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { MapLinkStep.begin(app) }
                        launchPages(step, pages)
                    } finally {
                        mapStepOpening = false
                        if (openedStep == null) withContext(NonCancellable + Dispatchers.IO) { MapLinkStep.end(app) }
                    }
                }
            }
            SetupStep.KEYBOARD_DICTIONARY -> openDictionary(step)
            else -> launchPages(step, pages)
        }
    }

    /**
     * Design 154 §3.5: "Åpne" on Ordbok - the dictionary downloaded from the server (any network: the parent's tap),
     * checked by size and SHA-256, and handed to HeliBoard, whose "Add dictionary?" the parent answers (OK, then Back).
     * A failure is tried again after 5, 15 and 45 s while the screen is there (a 503's `Retry-After` when longer), then
     * "Fikk ikke hentet ordboka." and "Åpne" starts again; a 404 (an older server) is not retried.
     */
    private fun openDictionary(step: SetupStep) {
        if (dictionaryFetching) return
        val app = applicationContext
        dictionaryLine = R.string.setup_keyboard_dictionary_fetching
        dictionaryFetching = true
        lifecycleScope.launch {
            var attempt = 0
            var file: java.io.File? = null
            while (file == null) {
                when (val done = withContext(Dispatchers.IO) { com.kidslauncher.mdm.keyboard.KeyboardDictionary.download(app) }) {
                    is com.kidslauncher.mdm.keyboard.KeyboardDictionary.Download.Ok -> file = done.file
                    com.kidslauncher.mdm.keyboard.KeyboardDictionary.Download.NotFound -> break
                    is com.kidslauncher.mdm.keyboard.KeyboardDictionary.Download.Failed -> {
                        attempt++
                        val wait = com.kidslauncher.mdm.keyboard.dictionaryRetryDelayMs(attempt, done.retryAfterSec) ?: break
                        kotlinx.coroutines.delay(wait)
                    }
                }
            }
            dictionaryLine = if (file == null) R.string.setup_keyboard_dictionary_failed else null
            dictionaryFetching = false
            if (file != null) {
                try {
                    if (!launch(step, com.kidslauncher.mdm.keyboard.KeyboardDictionary.handOff(app, file))) {
                        dictionaryLine = R.string.setup_keyboard_dictionary_failed
                    }
                } catch (e: Exception) {
                    Log.w(LOG_TAG, "Couldn't hand the dictionary over: ${e.javaClass.simpleName}")
                    dictionaryLine = R.string.setup_keyboard_dictionary_failed
                }
            }
            refresh()
        }
        refresh()
    }

    private fun launch(step: SetupStep, intent: Intent): Boolean = try {
        openedStep = step
        pageLauncher.launch(intent)
        true
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Couldn't open ${intent.action}: ${e.javaClass.simpleName}")
        openedStep = null
        false
    }

    /** The first of [pages] Android finds; every one missing makes the step NO_PAGE for the run. */
    private fun launchPages(step: SetupStep, pages: List<Intent>) {
        for (page in pages) {
            try {
                openedStep = step
                pageLauncher.launch(page)
                return
            } catch (e: ActivityNotFoundException) {
                Log.w(LOG_TAG, "No page for ${page.action}, trying the next")
            } catch (e: SecurityException) {
                // Design 126 code QA L3: a page that resolves but is guarded (a Play-services activity behind a
                // permission) - the next one, Android's own, may open.
                Log.w(LOG_TAG, "The page for ${page.action} is guarded, trying the next")
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Couldn't open the page for ${page.action}: ${e.javaClass.simpleName}")
                // Code QA L3: no page is open, so the step's window ends (the map step's holders given back).
                openedStep = null
                return
            }
        }
        openedStep = null
        SetupRun.markPageMissing(step.key)
        refresh()
    }

    /** Back from Android's page (by Back, or Home bringing this task back): the step's window ends, the step is read
     * again - done moves on, not done stays - and the PWA hears of it at once. */
    private fun pageReturned() {
        val app = applicationContext
        val step = openedStep
        openedStep = null
        when (step) {
            SetupStep.ASSISTANT -> {
                AssistantSetup.endPickWindow(app, "page")
                AssistantSetup.roleMaybeChanged(app)
            }
            SetupStep.DEFAULT_APPS -> AssistantSetup.endPickWindow(app, "page")
            SetupStep.VIBB_BROWSER -> com.kidslauncher.mdm.logins.BrowserRoleStep.end(app)
            SetupStep.CALL_FILTER, SetupStep.CALL_FILTER_EARLY -> {
                val next = callFilterQueue.firstOrNull()
                callFilterQueue = callFilterQueue.drop(1)
                if (next != null && launch(step, next)) return
                AssistantSetup.endPickWindow(app, "call_filter")
            }
            SetupStep.WIFI_AIRPLANE -> {
                endWifiStepNow("result")
                return
            }
            SetupStep.MAP_VIBB_LINKS -> {
                // The holders back before the report, so it reads the state the parent left (design 110, finding 1).
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { MapLinkStep.end(app) }
                    SyncRunner.request(app, SETUP_SYNC_REASON)
                    refresh()
                }
                return
            }
            else -> Unit
        }
        SyncRunner.request(app, SETUP_SYNC_REASON)
        refresh()
    }

    private fun endWifiStepNow(why: String) {
        wifiPanelShown = false
        wifiPanelPaused = false
        val app = applicationContext
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { AssistantSetup.endWifiStep(app, why) }
            refresh()
        }
    }

    companion object {
        private const val EXTRA_FROM_SETTINGS = "me.vibb.launcher.extra.SETUP_FROM_SETTINGS"
        private const val STATE_OPENED = "opened_step"
        private const val STATE_WIFI_SHOWN = "wifi_panel_shown"
        private const val STATE_WIFI_PAUSED = "wifi_panel_paused"
        private const val STATE_HELD = "held_run"
        private const val STATE_QUEUE = "call_filter_queue"

        /** The notifications' tap (the setup notice, the hold's window notice): its own task. */
        fun intent(context: Context): Intent =
            Intent(context, SetupFlowActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        /** §6.2.1: from Home's resume during the hold - a foreground start; the flow's task comes to the front. */
        fun startFromHome(activity: Activity): Boolean = try {
            activity.startActivity(intent(activity))
            true
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't start the setup flow: ${e.javaClass.simpleName}")
            false
        }

        /** §6.3: parent Settings' "Oppsett" row - a new run. */
        fun startFromSettings(activity: Activity) {
            activity.startActivity(Intent(activity, SetupFlowActivity::class.java).putExtra(EXTRA_FROM_SETTINGS, true))
        }
    }
}
