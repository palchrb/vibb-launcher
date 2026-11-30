package com.kidslauncher.mdm.ui.settings.launcher

import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.drop
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreference
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanIntentResult
import com.journeyapps.barcodescanner.ScanOptions
import com.kidslauncher.mdm.BuildConfig
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.copyToClipboard
import com.kidslauncher.mdm.getDeviceInfo
import com.kidslauncher.mdm.server.MdmDeviceAdminReceiver
import com.kidslauncher.mdm.server.ParentPinEntry
import com.kidslauncher.mdm.server.QuickControls
import com.kidslauncher.mdm.server.RelockTrigger
import com.kidslauncher.mdm.server.RestrictionsPause
import com.kidslauncher.mdm.server.WindowRelock
import com.kidslauncher.mdm.server.AppEnforcer
import com.kidslauncher.mdm.play.AuroraStore
import com.kidslauncher.mdm.play.InstallModeStart
import com.kidslauncher.mdm.play.InstallStore
import com.kidslauncher.mdm.play.PlayRuntime
import com.kidslauncher.mdm.server.dto.ProvisioningExtras
import com.kidslauncher.mdm.server.performMdmSync
import com.kidslauncher.mdm.server.OutsideRow
import com.kidslauncher.mdm.server.ServerPinStore
import com.kidslauncher.mdm.openAppsList
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.ui.LegalInfoActivity
import com.kidslauncher.mdm.ui.ParentPinDialog
import com.kidslauncher.mdm.server.TailnetAuthKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val LOG_TAG = "SettingsFragmentLauncher"
/** Design 114 §6.3: the one setup row; the steps' own rows moved into the setup flow. */
private const val SETUP = "settings_setup"
private const val UNIFIED_PUSH = "settings_mdm_unified_push"
private const val APP_ACCESS = "settings_mdm_app_access"
private const val SERVER_CERT_ROW = "settings_mdm_server_cert"
private const val MAP_LINKS = "settings_map_links"
private const val MAP_LINKS_BACK = "settings_map_links_back"

/**
 * "Set"/"Not set" alone left no way to tell *which* key is configured, or to notice a stale one
 * from a prior scan - reported directly after the Tailscale key visibly worked but the summary
 * gave no indication anything had actually changed. Shows just enough (a masked prefix plus the
 * real last 4 characters) to recognize the value without displaying the secret itself on a screen
 * anyone glancing at the phone could read.
 */
/** A stored Tailscale key in Settings: a fixed mask, never a part of the key. */
private const val TAILNET_KEY_MASK = "••••••••"

/**
 * The [SettingsFragmentLauncher] holds all of the app's settings on a single screen.
 */
class SettingsFragmentLauncher : PreferenceFragmentCompat() {

    // Must be registered unconditionally before the fragment reaches CREATED - registering this
    // lazily inside a click listener (e.g. only when the "Scan setup QR" preference is tapped)
    // throws, per the Activity Result API's own contract.
    private val scanSetupQrLauncher = registerForActivityResult(ScanContract()) { result ->
        handleSetupQrScanResult(result)
    }

    /** Design 110 §6.3: back from Google Play services' "Open by default" page - the row read again, and a sync so the
     * PWA's line follows. */
    private val mapLinksLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        context?.applicationContext?.let { com.kidslauncher.mdm.push.SyncRunner.request(it, "map_links_step") }
        updateMapLinkRows()
    }

    /** Design 68 §4.2, "App access": the row tapped and its access before Android's page opened - a change on return is
     * reported at once, so the PWA's line follows. */
    private var appAccessTapped: Pair<com.kidslauncher.mdm.server.AccessRow, com.kidslauncher.mdm.server.AccessState>? = null
    /** Rows whose every page threw ActivityNotFoundException on the last tap. */
    private val appAccessPageMissing = mutableSetOf<String>()
    private val appAccessLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val app = context?.applicationContext ?: return@registerForActivityResult
        val (row, before) = appAccessTapped ?: return@registerForActivityResult
        appAccessTapped = null
        lifecycleScope.launch {
            val now = withContext(Dispatchers.IO) { com.kidslauncher.mdm.server.AppAccessReader.stateNow(app, row) }
            if (now != before) com.kidslauncher.mdm.push.SyncRunner.request(app, "app_access")
            updateAccessRows()
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.preferences, rootKey)

        val hiddenApps = findPreference<Preference>(
            LauncherPreferences.apps().keys().hidden()
        )
        hiddenApps?.setOnPreferenceClickListener {
            openAppsList(requireContext(), hidden = true)
            true
        }

        val licenses = findPreference<Preference>("settings_meta_licenses")
        licenses?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), LegalInfoActivity::class.java))
            true
        }

        val version = findPreference<Preference>("settings_meta_version")
        version?.summary = BuildConfig.VERSION_NAME
        version?.setOnPreferenceClickListener {
            copyToClipboard(requireContext(), getDeviceInfo(requireContext()))
            true
        }

        val mdm = LauncherPreferences.mdm()

        val serverUrl = findPreference<Preference>(mdm.keys().serverUrl())
        serverUrl?.summary = serverUrlSummary(mdm.serverUrl())
        serverUrl?.setOnPreferenceClickListener {
            editServerUrl(serverUrl, mdm.serverUrl())
            true
        }

        // Design 76 D3: the certificate check - on, not on yet, or the last refusal; tapping it explains the recovery.
        val serverCert = findPreference<Preference>(SERVER_CERT_ROW)
        serverCert?.summary = serverCertSummary(requireContext())
        serverCert?.setOnPreferenceClickListener {
            AlertDialog.Builder(requireContext(), R.style.AlertDialogCustom)
                .setTitle(R.string.settings_mdm_server_cert)
                .setMessage(getString(R.string.server_cert_explain) + "\n\n" + serverCertRecovery(requireContext()))
                .setPositiveButton(android.R.string.ok, null)
                .show()
            true
        }

        val tailscaleAuthKey = findPreference<Preference>(TailnetAuthKey.prefKey())
        tailscaleAuthKey?.summary = tailscaleKeySummary()
        tailscaleAuthKey?.setOnPreferenceClickListener {
            showEditTextDialog(
                requireContext(),
                getString(R.string.settings_mdm_tailscale_auth_key),
                currentValue = null,
            ) { value ->
                // Sealed off the main thread (a Keystore call); the row shows what was kept.
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { TailnetAuthKey.set(value) }
                    tailscaleAuthKey.summary = tailscaleKeySummary()
                }
            }
            true
        }

        val scanSetupQr = findPreference<Preference>("settings_mdm_scan_setup_qr")
        scanSetupQr?.setOnPreferenceClickListener {
            launchSetupQrScanner()
            true
        }

        val enrollNow = findPreference<Preference>("settings_mdm_enroll_now")
        enrollNow?.setOnPreferenceClickListener {
            showEditTextDialog(
                requireContext(),
                getString(R.string.dialog_enrollment_code_title),
                currentValue = null,
            ) { code ->
                enrollWithServer(requireContext(), code)
            }
            true
        }

        val syncNow = findPreference<Preference>("settings_mdm_sync_now")
        syncNow?.setOnPreferenceClickListener {
            syncNowWithServer(requireContext())
            true
        }

        // Design 114 §6.3: "Oppsett" opens the setup flow (behind this screen's gate); its steps are there.
        findPreference<Preference>(SETUP)?.setOnPreferenceClickListener {
            (activity as? com.kidslauncher.mdm.ui.settings.SettingsActivity)?.ownPageOpening()
            activity?.let { com.kidslauncher.mdm.setup.SetupFlowActivity.startFromSettings(it) }
            true
        }

        // Design 110 §6.3: "Kartlenker" keeps only the way back (its two steps are the setup flow's, design 114 §2.6) -
        // Google Play services' "Open by default" page, explicit to the system's Settings, so only in a pause; outside
        // one the row says to pause first.
        findPreference<Preference>(MAP_LINKS_BACK)?.setOnPreferenceClickListener {
            openByDefaultPage(requireContext(), com.kidslauncher.mdm.map.MapLinkForms.SHORT_LINK_HOLDER)?.let { page ->
                openFirstPage(listOf(page), mapLinksLauncher)
            }
            updateMapLinkRows()
            true
        }

        val restrictionsPaused = findPreference<SwitchPreference>(mdm.keys().restrictionsPaused())
        // isActive() clears a pause that has run out, so the switch never shows a stale "on".
        restrictionsPaused?.isChecked = RestrictionsPause.isActive()
        restrictionsPaused?.setOnPreferenceChangeListener { _, newValue ->
            val context = requireContext()
            if (newValue == true) {
                // Turning it on always takes the PIN again, on top of the Settings gate: Settings
                // is open without one during setup (no policy yet), and a pause must never be.
                // The switch only flips once the PIN checks out; the gate has started the pause
                // (and re-applied) by then. No PIN, or a lockout: the dialog says so.
                ParentPinDialog.show(
                    context,
                    lifecycleScope,
                    ParentPinEntry.PAUSE,
                    title = R.string.settings_mdm_restrictions_paused_pin_title,
                    notConfigured = R.string.toast_mdm_pause_needs_pin,
                ) {
                    restrictionsPaused.isChecked = true
                    // The window is open now; its apply follows on a background thread (appliedListener).
                    updateSystemPageRows()
                }
                false
            } else {
                // Design 24b: ending the pause here locks the phone again (and ends an override).
                WindowRelock.lockAgainAsync(context, RelockTrigger.SETTINGS)
                true
            }
        }

        bindInstallRow(InstallStore.PLAY)
        bindInstallRow(InstallStore.AURORA)
    }

    private fun installRow(store: InstallStore): Preference? = findPreference(
        when (store) {
            InstallStore.PLAY -> "settings_play_install_mode"
            InstallStore.AURORA -> "settings_aurora_install_mode"
        },
    )

    /**
     * Play install mode (handy step 7) and Aurora's by-hand window (design 150 §2.3): the parent opens the store for 15
     * minutes with the PIN (again, on top of the Settings gate), one store at a time. New apps stay hidden until
     * allowlisted. Aurora's row is there only while Aurora is the verified update store.
     */
    private fun bindInstallRow(store: InstallStore) {
        val row = installRow(store) ?: return
        val aurora = store == InstallStore.AURORA
        if (aurora) {
            // A package read and two prefs files: off the main thread (code QA nit); hidden until it says.
            val app = requireContext().applicationContext
            lifecycleScope.launch {
                row.isVisible = withContext(Dispatchers.IO) { AuroraStore.verified(app) }
            }
        }
        updateInstallModeSummary(row, store)
        row.setOnPreferenceClickListener {
            val context = requireContext()
            if (PlayRuntime.installStore(context) == store) {
                PlayRuntime.endInstallMode(context)
                updateInstallModeSummary(row, store)
                return@setOnPreferenceClickListener true
            }
            // The PIN refusals (no PIN, a lockout) show in the PIN dialog; the others keep their
            // toasts (design 24 §2.4).
            val refusal = when (PlayRuntime.canStart(context, store)) {
                InstallModeStart.OK, InstallModeStart.NO_PIN, InstallModeStart.LOCKED_OUT -> null
                InstallModeStart.NOT_NEEDED ->
                    getString(if (aurora) R.string.toast_aurora_mode_not_needed else R.string.toast_play_install_mode_not_needed)
                InstallModeStart.TIME_LOCKED -> getString(R.string.toast_play_install_mode_time_locked)
                InstallModeStart.NO_STORE ->
                    getString(if (aurora) R.string.toast_aurora_mode_no_store else R.string.toast_play_install_mode_no_store)
                InstallModeStart.OTHER_OPEN ->
                    getString(R.string.toast_install_mode_other_open, InstallStore.entries.first { it != store }.label)
            }
            if (refusal != null) {
                Toast.makeText(context, refusal, Toast.LENGTH_LONG).show()
            } else {
                // The gate starts the window on a correct PIN.
                ParentPinDialog.show(
                    context,
                    lifecycleScope,
                    if (aurora) ParentPinEntry.AURORA_MODE else ParentPinEntry.INSTALL_MODE,
                    title = if (aurora) R.string.settings_aurora_install_mode_pin_title else R.string.settings_play_install_mode_pin_title,
                    notConfigured = if (aurora) R.string.toast_aurora_mode_needs_pin else R.string.toast_play_install_mode_needs_pin,
                ) { updateInstallModeSummary(row, store) }
            }
            true
        }
    }

    /** The key masked while it is stored; once the phone joined, it is gone (security review M12). */
    private fun tailscaleKeySummary(): String {
        // No decryption here (the main thread): a stored key shows as a fixed mask.
        return when {
            TailnetAuthKey.present() -> TAILNET_KEY_MASK
            com.kidslauncher.mdm.server.TsnetClient.joined(requireContext()) -> getString(R.string.settings_mdm_tailscale_joined)
            else -> getString(R.string.settings_mdm_not_set)
        }
    }

    /** The Server URL edit (security review S-M1): https, or http to a tailnet IP; anything else isn't saved, and the
     * dialog opens again with what was typed and the whole refusal above it ([refused]; E9 L1: a toast cut it at two
     * lines). */
    private fun editServerUrl(row: Preference, current: String?, refused: Boolean = false) {
        val mdm = LauncherPreferences.mdm()
        val message = if (refused) getString(R.string.server_url_refused) else null
        showEditTextDialog(requireContext(), getString(R.string.settings_mdm_server_url), current, message) { typed ->
            val value = typed.trim()
            if (value.isNotEmpty() && !com.kidslauncher.mdm.server.serverUrlUsable(value, BuildConfig.DEBUG)) {
                editServerUrl(row, typed, refused = true)
                return@showEditTextDialog
            }
            mdm.serverUrl(value)
            row.summary = serverUrlSummary(value)
            // The stream retries a closed path every 30 s; a sync now uses the new address at once.
            if (value.isNotEmpty() && com.kidslauncher.mdm.server.DeviceCredentials.stored(requireContext())) {
                com.kidslauncher.mdm.push.SyncRunner.request(requireContext().applicationContext, "server_url")
            }
        }
    }

    /** Where to point a phone that refuses its server (code QA H-1): the server's tailnet address when it named one. */
    private fun serverCertRecovery(context: Context): String =
        ServerPinStore.recovery(context)?.let { context.getString(R.string.server_cert_recovery, it) }
            ?: context.getString(R.string.server_cert_recovery_unknown)

    /** The certificate check's row (design 76 D3): the last refusal not yet told to the server, else on or off. */
    private fun serverCertSummary(context: Context): String {
        val refused = ServerPinStore.ring(context).lastOrNull { it.kind == OutsideRow.REFUSED }
        return when {
            refused != null -> getString(
                R.string.settings_mdm_server_cert_refused,
                refused.name,
                com.kidslauncher.mdm.ui.ClockFormat.formatClock(context, refused.atMs),
            )
            ServerPinStore.enforce(context) -> getString(R.string.settings_mdm_server_cert_on)
            else -> getString(R.string.settings_mdm_server_cert_off)
        }
    }

    /** Why the phone won't use a server address, whole (E9 L1: a toast shows two lines, and the advice was cut). */
    private fun showServerUrlRefused(context: Context) {
        AlertDialog.Builder(context, R.style.AlertDialogCustom)
            .setTitle(R.string.settings_mdm_server_url)
            .setMessage(R.string.server_url_refused)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** The address, and under it why the phone won't use it or how (security review S-M1). */
    private fun serverUrlSummary(url: String?): String {
        val shown = url.orNotSet()
        if (url.isNullOrBlank()) return shown
        val note = when (com.kidslauncher.mdm.server.serverUrlVerdict(url)) {
            com.kidslauncher.mdm.server.ServerUrlVerdict.HTTPS -> null
            com.kidslauncher.mdm.server.ServerUrlVerdict.TAILNET_HTTP -> R.string.settings_mdm_server_url_tailnet_http
            com.kidslauncher.mdm.server.ServerUrlVerdict.REFUSED ->
                if (com.kidslauncher.mdm.server.serverUrlUsable(url, BuildConfig.DEBUG)) null else R.string.settings_mdm_server_url_not_used
        }
        return if (note == null) shown else "$shown\n${getString(note)}"
    }

    private fun String?.orNotSet(): String = this?.takeIf { it.isNotBlank() }
        ?: getString(R.string.settings_mdm_not_set)

    override fun onResume() {
        super.onResume()
        // Re-read every time: a pause started or ended, or the dialog answered; and after each apply while shown.
        AppEnforcer.addAppliedListener(appliedListener)
        updateSystemPageRows()
        findPreference<Preference>(SERVER_CERT_ROW)?.summary = serverCertSummary(requireContext())
    }

    override fun onPause() {
        AppEnforcer.removeAppliedListener(appliedListener)
        super.onPause()
    }

    /** Starts the first of Android's [pages] that Android finds, through [launcher]; false only when every one
     * threw ActivityNotFoundException (any other failure is logged and counts as tried). */
    private fun openFirstPage(pages: List<Intent>, launcher: ActivityResultLauncher<Intent>): Boolean {
        for (page in pages) {
            try {
                (activity as? com.kidslauncher.mdm.ui.settings.SettingsActivity)?.ownPageOpening()
                launcher.launch(page)
                return true
            } catch (e: ActivityNotFoundException) {
                Log.w(LOG_TAG, "No page for ${page.action}, trying the next")
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Couldn't open the page for ${page.action}", e)
                return true
            }
        }
        return false
    }

    /** The rows read again: on resume, when the pause starts and after each apply. */
    private fun updateSystemPageRows() {
        updateSetupRow()
        updateAccessRows()
        updateUnifiedPushRow()
        updateMapLinkRows()
    }

    /** Design 110 §6.3: the "Kartlenker" group - its one row while the switch is off and Play services' links read
     * off; what to do, or "pause first". */
    private fun updateMapLinkRows() {
        val context = context ?: return
        val group = findPreference<androidx.preference.PreferenceCategory>(MAP_LINKS) ?: return
        val runtime = com.kidslauncher.mdm.map.MapLinksRuntime
        group.isVisible = com.kidslauncher.mdm.map.mapLinkBackShown(runtime.enabled(context), runtime.holderLinksAllowed(context))
        if (!group.isVisible) return
        // The emulator gate's finding 3: from Android 16 the "Open by default" page has "In the app" / "In your
        // browser", not the "Open supported links" switch (14's; 15 unverified, the switch's words kept there).
        val twoChoices = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.BAKLAVA
        findPreference<Preference>(MAP_LINKS_BACK)?.summary = getString(
            when {
                openByDefaultPage(context, com.kidslauncher.mdm.map.MapLinkForms.SHORT_LINK_HOLDER) == null -> R.string.map_links_pause_first
                twoChoices -> R.string.map_links_step_back_todo_16
                else -> R.string.map_links_step_back_todo
            },
        )
    }

    /** Design 110 §6.2: Android's "Open by default" page for [pkg], explicit to the system's Settings; null outside a
     * pause (Settings is hidden in the kiosk). Here, in the PIN-gated Settings - never in the kid's `map/` code. */
    private fun openByDefaultPage(context: Context, pkg: String): Intent? = com.kidslauncher.mdm.server.systemPageIntent(
        context,
        Intent(android.provider.Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, android.net.Uri.parse("package:$pkg")),
    )

    /**
     * Design 108 §6.5: "App push", the distributor's diagnostics - each registration's app, its own description (Element
     * X's account, kept on the phone only and shown only here) and its last delivery, and the notes (an app whose push
     * library is too old to share its identity, an app without the wake-up service). Shown while UP is on or anything is
     * registered or noted; read off the main thread.
     */
    private fun updateUnifiedPushRow() {
        val app = context?.applicationContext ?: return
        lifecycleScope.launch {
            val diagnostics = withContext(Dispatchers.IO) { com.kidslauncher.mdm.push.up.UpRuntime.diagnostics(app) }
            val context = context ?: return@launch
            val row = findPreference<Preference>(UNIFIED_PUSH) ?: return@launch
            val rows = diagnostics?.rows
            row.isVisible = diagnostics != null && (diagnostics.on || !rows.isNullOrEmpty() || diagnostics.notes.isNotEmpty())
            diagnostics ?: return@launch
            val pm = context.packageManager
            fun label(pkg: String): String = try {
                pm.getApplicationLabel(
                    pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong())),
                ).toString()
            } catch (e: Exception) {
                pkg
            }
            val now = System.currentTimeMillis()
            val lines = mutableListOf(getString(if (diagnostics.on) R.string.settings_up_on else R.string.settings_up_off))
            when {
                rows == null -> lines += getString(R.string.settings_up_unreadable)
                rows.isEmpty() && diagnostics.on -> lines += getString(R.string.settings_up_none)
                else -> for (reg in rows.sortedBy { it.pkg }) {
                    val delivered = when {
                        !reg.confirmed -> getString(R.string.settings_up_waiting)
                        reg.lastDeliveredMs == null -> getString(R.string.settings_up_not_delivered)
                        else -> getString(
                            R.string.settings_up_delivered,
                            android.text.format.DateUtils.formatSameDayTime(reg.lastDeliveredMs, now, java.text.DateFormat.SHORT, java.text.DateFormat.SHORT),
                        )
                    }
                    lines += listOfNotNull(label(reg.pkg), reg.message, delivered).joinToString(" · ")
                }
            }
            for (note in diagnostics.notes) {
                val text = when (note.kind) {
                    com.kidslauncher.mdm.push.up.NOTE_OLD_CONNECTOR -> R.string.settings_up_old_connector
                    com.kidslauncher.mdm.push.up.NOTE_UNANSWERED -> R.string.settings_up_unanswered
                    com.kidslauncher.mdm.push.up.NOTE_BAD_KEY -> R.string.settings_up_bad_key
                    else -> R.string.settings_up_no_raise
                }
                lines += getString(text, label(note.pkg))
            }
            row.summary = lines.joinToString("\n")
        }
    }

    /** "App access" (design 68 §4.2): read off the main thread, then the category's rows replaced; hidden while empty.
     * A row opens Android's page for its app and access only while one resolves (the pause or the override). */
    private fun updateAccessRows() {
        val app = context?.applicationContext ?: return
        val missing = appAccessPageMissing.toSet()
        lifecycleScope.launch {
            val rows = withContext(Dispatchers.IO) { com.kidslauncher.mdm.server.AppAccessReader.rows(app, missing) }
            val context = context ?: return@launch
            val category = findPreference<androidx.preference.PreferenceCategory>(APP_ACCESS) ?: return@launch
            category.removeAll()
            for (model in rows) {
                val row = model.row
                category.addPreference(
                    Preference(context).apply {
                        key = row.key
                        isPersistent = false
                        title = getString(R.string.app_access_row_title, row.label, getString(com.kidslauncher.mdm.server.accessNameRes(row.kind)))
                        summary = getString(com.kidslauncher.mdm.server.accessRowTextRes(model.text, row.kind), row.label)
                        setOnPreferenceClickListener {
                            appAccessPageMissing -= row.key
                            if (model.pages.isNotEmpty()) {
                                appAccessTapped = row to row.state
                                if (!openFirstPage(model.pages, appAccessLauncher)) appAccessPageMissing += row.key
                            }
                            updateAccessRows()
                            true
                        }
                    },
                )
            }
            category.isVisible = rows.isNotEmpty()
        }
    }

    private val appliedListener: () -> Unit = { updateSystemPageRows() }

    /** The setup row's read in flight: a newer one cancels it. */
    private var setupJob: kotlinx.coroutines.Job? = null

    /** Design 114 §6.3: "{n} steg igjen" in orange while required steps are left (the shared rule's N), else
     * "Fullført" quietly - read off the main thread. */
    private fun updateSetupRow() {
        val app = context?.applicationContext ?: return
        setupJob?.cancel()
        setupJob = lifecycleScope.launch {
            val left = withContext(Dispatchers.IO) { runCatching { com.kidslauncher.mdm.setup.SetupReadings.count(app) }.getOrNull() }
            val context = context ?: return@launch
            val row = findPreference<Preference>(SETUP) ?: return@launch
            row.summary = when {
                left == null -> null
                left == 0 -> getString(R.string.settings_setup_complete)
                else -> android.text.SpannableString(resources.getQuantityString(R.plurals.settings_setup_left, left, left)).apply {
                    setSpan(
                        android.text.style.ForegroundColorSpan(context.getColor(R.color.setup_left)),
                        0, length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
            }
        }
    }

    private fun updateInstallModeSummary(preference: Preference, store: InstallStore) {
        val until = PlayRuntime.windowUntil(requireContext(), store)
        preference.summary = if (until != null) {
            getString(
                R.string.settings_play_install_mode_active,
                com.kidslauncher.mdm.ui.ClockFormat.formatUntil(requireContext(), until),
            )
        } else {
            getString(
                when (store) {
                    InstallStore.PLAY -> R.string.settings_play_install_mode_summary
                    InstallStore.AURORA -> R.string.settings_aurora_install_mode_summary
                },
            )
        }
    }

    /**
     * [androidx.preference.EditTextPreference]'s built-in dialog doesn't pick up this app's
     * custom (dark) theme - it renders with invisible text/buttons. Uses the same themed
     * AlertDialog approach as the app-rename dialog instead.
     */
    private fun showEditTextDialog(
        context: Context,
        title: String,
        currentValue: String?,
        message: String? = null,
        onSave: (String) -> Unit,
    ) {
        val dialog = AlertDialog.Builder(context, R.style.AlertDialogCustom).apply {
            setTitle(title)
            message?.let { setMessage(it) }
            setView(R.layout.dialog_edit_text)
            setNegativeButton(android.R.string.cancel) { d, _ -> d.cancel() }
            setPositiveButton(android.R.string.ok) { d, _ ->
                val input = (d as? AlertDialog)?.findViewById<EditText>(R.id.dialog_edit_text_input)
                onSave(input?.text?.toString().orEmpty())
            }
        }.create()
        dialog.show()
        dialog.findViewById<EditText>(R.id.dialog_edit_text_input)?.setText(currentValue)
    }

    /**
     * Dev-testing shortcut: enrolls directly against the server URL typed into the preference
     * field above and the one-shot code shown on the admin site, over the local network, without
     * needing the full factory-reset -> scan-QR provisioning flow. Only touches the server's
     * enroll endpoint - it doesn't grant Device Owner (that still needs
     * `adb shell dpm set-device-owner` or real provisioning).
     */
    private fun enrollWithServer(context: Context, enrollmentCode: String) {
        val mdm = LauncherPreferences.mdm()
        val serverUrl = mdm.serverUrl()

        if (serverUrl.isNullOrBlank()) {
            Toast.makeText(context, R.string.toast_mdm_enroll_missing_fields, Toast.LENGTH_LONG)
                .show()
            return
        }
        if (enrollmentCode.isBlank()) {
            Toast.makeText(context, R.string.toast_mdm_enroll_missing_code, Toast.LENGTH_LONG)
                .show()
            return
        }

        val app = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            // Design r10: the token is sealed and committed on IO inside the enrolment (revision check N7).
            // Design 129b (code QA M2): the code already waits - nothing is sent again; the dialog shows its lines.
            if (com.kidslauncher.mdm.server.EnrolWait.waitingFor(enrollmentCode)) {
                withContext(Dispatchers.Main) { showEnrolWait(context) }
                return@launch
            }
            // Under QrExtras' mutex, as every enrolment and the waiting one's tries are.
            val outcome = com.kidslauncher.mdm.server.QrExtras.underLock {
                com.kidslauncher.mdm.server.Enrollment.enroll(app, serverUrl, enrollmentCode)
            }
            // Design 129b D11/D12: the server waits for a parent - the code keeps trying; the dialog says so.
            val waiting = outcome.exceptionOrNull() as? com.kidslauncher.mdm.server.EnrollWaiting
            if (waiting != null) {
                com.kidslauncher.mdm.server.EnrolWait.start(
                    app,
                    enrollmentCode,
                    waiting,
                    tryOnce = { com.kidslauncher.mdm.server.Enrollment.enroll(app, serverUrl, enrollmentCode) },
                )
                withContext(Dispatchers.Main) { showEnrolWait(context) }
                return@launch
            }
            withContext(Dispatchers.Main) {
                outcome.onSuccess {
                    // First policy now, not at the next backstop (up to 30 min away).
                    com.kidslauncher.mdm.push.SyncRunner.request(app, "enrolled")
                    Toast.makeText(context, R.string.toast_mdm_enroll_success, Toast.LENGTH_LONG)
                        .show()
                }.onFailure { e ->
                    Toast.makeText(
                        context,
                        context.getString(R.string.toast_mdm_enroll_failure, e.message),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /** Design 129b D12: the enrolment waits for a parent - "Venter på en forelder." and the attempt's number; while it
     * shows it follows the wait (code QA L3): enrolled closes it with the success toast, run out says so. */
    private fun showEnrolWait(context: Context) {
        val wait = com.kidslauncher.mdm.server.EnrolWait
        val lines = wait.lines(context) ?: return
        val dialog = AlertDialog.Builder(context, R.style.AlertDialogCustom)
            .setMessage(lines)
            .setPositiveButton(android.R.string.ok, null)
            .show()
        val watch = lifecycleScope.launch {
            wait.state.drop(1).collect { state ->
                if (!dialog.isShowing) return@collect
                when (state) {
                    com.kidslauncher.mdm.server.EnrolWait.State.Enrolled -> {
                        dialog.dismiss()
                        Toast.makeText(context, R.string.toast_mdm_enroll_success, Toast.LENGTH_LONG).show()
                    }
                    com.kidslauncher.mdm.server.EnrolWait.State.RanOut ->
                        dialog.setMessage(context.getString(R.string.enrol_code_ran_out))
                    is com.kidslauncher.mdm.server.EnrolWait.State.Waiting -> wait.lines(context)?.let { dialog.setMessage(it) }
                    null -> Unit
                }
            }
        }
        dialog.setOnDismissListener { watch.cancel() }
    }

    /**
     * Launches ZXing's embedded scanner activity for the in-app "Scan setup QR" flow - the
     * GrapheneOS-friendly counterpart to Android's native zero-touch QR provisioning (which has
     * no trigger in that OS's setup wizard at all, see kid-phone-server's `handlers::provisioning`).
     * Only meaningful once Device Owner is already granted some other way (currently
     * `adb shell dpm set-device-owner`) - scanning here never touches Device Owner state itself,
     * only the server URL/Tailscale key/enrollment code that would otherwise need typing in by
     * hand across three separate preference dialogs.
     */
    private fun launchSetupQrScanner() {
        val context = requireContext()
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = ComponentName(context, MdmDeviceAdminReceiver::class.java)
        if (dpm.isDeviceOwnerApp(context.packageName)) {
            // Silent grant, same mechanism/precedent as QuickControls' other self-granted runtime
            // permissions - a kid-phone parent scanning this during setup shouldn't need to
            // navigate a system permission dialog first.
            QuickControls.selfGrantPermission(context, dpm, admin, android.Manifest.permission.CAMERA)
        }
        scanSetupQrLauncher.launch(
            ScanOptions()
                // false told CaptureActivity to dynamically recompute the camera preview's
                // rotation transform on the fly - but this app has no actual rotation handling of
                // its own to match, and letting the transform recalculate against an Activity that
                // in practice never rotates produced a badly skewed preview (a narrow off-center
                // strip with diagonal artifacts, no visible framing rectangle) reported live.
                // Locking to the orientation already in effect at launch sidesteps that
                // recalculation entirely.
                .setOrientationLocked(true)
                .setBeepEnabled(false)
                // Restricting to just QR (the only format this feature ever produces) skips
                // decoding every frame against every other barcode symbology ZXing supports by
                // default - a real, not cosmetic, difference in how fast/reliably a code is
                // recognized, not just a validation nicety.
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt(getString(R.string.settings_mdm_scan_setup_qr_prompt))
        )
    }

    private fun handleSetupQrScanResult(result: ScanIntentResult) {
        val context = requireContext()
        val contents = result.contents
        if (contents == null) {
            Toast.makeText(context, R.string.toast_mdm_scan_qr_cancelled, Toast.LENGTH_SHORT).show()
            return
        }

        val extras = ProvisioningExtras.fromQrJson(contents)
        if (extras == null) {
            Toast.makeText(context, R.string.toast_mdm_scan_qr_invalid, Toast.LENGTH_LONG).show()
            return
        }

        // Security review S-M1: applyProvisioningExtras refuses it too; here the whole reason shows (E9 L1).
        if (!com.kidslauncher.mdm.server.serverUrlUsable(extras.serverUrl, BuildConfig.DEBUG)) {
            showServerUrlRefused(context)
            return
        }
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            // QA L3: the QR's one apply under its mutex; a re-scan of the code that enrolled this phone sends nothing.
            val outcome = com.kidslauncher.mdm.server.QrExtras.applyScanned(appContext, extras)
            if (outcome.exceptionOrNull() is com.kidslauncher.mdm.server.EnrollWaiting) {
                withContext(Dispatchers.Main) { showEnrolWait(context) }
                return@launch
            }
            withContext(Dispatchers.Main) {
                outcome.onSuccess {
                    Toast.makeText(context, R.string.toast_mdm_enroll_success, Toast.LENGTH_LONG)
                        .show()
                    // Refresh preference summaries in place - applyProvisioningExtras persisted
                    // new values this screen already read into local vals in onCreatePreferences,
                    // so those closures' captured Preference views need an explicit update rather
                    // than relying on a full screen recreation. Read the actual persisted values
                    // back rather than trusting extras.tailscaleAuthKey directly - a blank value in
                    // the scanned QR leaves whatever key was already configured untouched, and the
                    // summary should reflect that instead of falsely showing "Not set".
                    val mdm = LauncherPreferences.mdm()
                    findPreference<Preference>(mdm.keys().serverUrl())?.summary = serverUrlSummary(mdm.serverUrl())
                    findPreference<Preference>(TailnetAuthKey.prefKey())?.summary = tailscaleKeySummary()
                }.onFailure { e ->
                    Toast.makeText(
                        context,
                        context.getString(R.string.toast_mdm_enroll_failure, e.message),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /**
     * Dev-testing shortcut: runs the same policy fetch + enforcement cycle
     * [com.kidslauncher.mdm.server.CommandListenerService] runs periodically, immediately - avoids
     * waiting a full cycle per test iteration (e.g. right after changing the allowlist or kiosk
     * setting on the admin site). [performMdmSync]'s return value (whether the policy fetch
     * succeeded) is the "did this reach the server at all" signal the toast shows.
     */
    private fun syncNowWithServer(context: Context) {
        val mdm = LauncherPreferences.mdm()
        // Presence only: no Keystore call on the main thread (design r10, code QA Q-6); the sync reads the token itself.
        if (mdm.serverUrl().isNullOrBlank() || !com.kidslauncher.mdm.server.DeviceCredentials.stored(context)) {
            Toast.makeText(context, R.string.toast_mdm_enroll_missing_fields, Toast.LENGTH_LONG)
                .show()
            return
        }
        // Security review S-M1: the phone sends nothing to such an address - say why, not "couldn't reach".
        if (!com.kidslauncher.mdm.server.serverUrlUsable(mdm.serverUrl(), BuildConfig.DEBUG)) {
            showServerUrlRefused(context)
            return
        }

        val started = System.currentTimeMillis()
        CoroutineScope(Dispatchers.IO).launch {
            val reachedServer = try {
                performMdmSync(context).also {
                    com.kidslauncher.mdm.push.BackstopAlarm.schedule(context, afterSync = true)
                }
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Manual sync failed", e)
                false
            }
            withContext(Dispatchers.Main) {
                // Design 76 D3: a refused certificate says why, whole, like S-M1's closed path (E9 L1).
                val refused = ServerPinStore.lastRefusal?.takeIf { !reachedServer && it.atMs >= started }
                if (refused != null) {
                    AlertDialog.Builder(context, R.style.AlertDialogCustom)
                        .setTitle(R.string.settings_mdm_server_cert)
                        .setMessage(context.getString(R.string.server_cert_refused_sync, refused.name) + "\n\n" + serverCertRecovery(context))
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                    if (isAdded) findPreference<Preference>(SERVER_CERT_ROW)?.summary = serverCertSummary(context)
                    return@withContext
                }
                val messageRes =
                    if (reachedServer) R.string.toast_mdm_sync_done else R.string.toast_mdm_sync_failed
                Toast.makeText(context, messageRes, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
