package com.kidslauncher.mdm.ui.kidsettings

import android.app.ActivityManager
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.drawable.StateListDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.Color
import android.media.AudioManager
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewOutlineProvider
import android.widget.CompoundButton
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.assistant.AirplaneRoute
import com.kidslauncher.mdm.assistant.AirplaneRowState
import com.kidslauncher.mdm.assistant.AirplaneRuntime
import com.kidslauncher.mdm.assistant.AssistantSetup
import com.kidslauncher.mdm.assistant.airplaneLineRes
import com.kidslauncher.mdm.assistant.airplaneRow
import com.kidslauncher.mdm.apps.AbstractAppInfo
import com.kidslauncher.mdm.apps.AppFilter.Companion.AppSetVisibility
import com.kidslauncher.mdm.databinding.ItemKidHiddenAppBinding
import com.kidslauncher.mdm.databinding.ActivityKidSettingsBinding
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.CachedPolicy
import com.kidslauncher.mdm.server.KidMobileRow
import com.kidslauncher.mdm.server.LockReason
import com.kidslauncher.mdm.server.MdmDeviceAdminReceiver
import com.kidslauncher.mdm.server.MobileNetworkRuntime
import com.kidslauncher.mdm.server.QuickControls
import com.kidslauncher.mdm.server.SoundChoice
import com.kidslauncher.mdm.server.SoundNote
import com.kidslauncher.mdm.server.SoundRowState
import com.kidslauncher.mdm.server.TouchRowState
import com.kidslauncher.mdm.server.cachedPolicy
import com.kidslauncher.mdm.server.describeSoundRow
import com.kidslauncher.mdm.ui.LockActivity
import com.kidslauncher.mdm.ui.UIObjectActivity
import com.kidslauncher.mdm.ui.quickcontrols.BluetoothDevicesActivity
import com.kidslauncher.mdm.ui.quickcontrols.WifiNetworksActivity
import com.kidslauncher.mdm.ui.home.KidAvatars
import com.kidslauncher.mdm.ui.home.homeApps
import com.kidslauncher.mdm.ui.look.LookMode
import com.kidslauncher.mdm.ui.look.PageLook
import com.kidslauncher.mdm.ui.wallpaper.InkChoice
import com.kidslauncher.mdm.ui.wallpaper.KidInk
import com.kidslauncher.mdm.ui.wallpaper.Wallpaper
import com.kidslauncher.mdm.ui.wallpaper.WallpaperFill
import com.kidslauncher.mdm.ui.wallpaper.WallpaperRender
import com.kidslauncher.mdm.ui.wallpaper.WallpaperStore
import com.kidslauncher.mdm.ui.wallpaper.inkForColours
import com.kidslauncher.mdm.shortcuts.ShortcutsNotification
import com.kidslauncher.mdm.shortcuts.ShortcutsRuntime
import com.kidslauncher.mdm.shortcuts.pickerStart
import com.kidslauncher.mdm.shortcuts.shortcutCandidates
import com.kidslauncher.mdm.timerules.ScreenTimeToday
import com.kidslauncher.mdm.timerules.durationWords
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The kid's own Settings (design 08-ui-polish.md §2, mockup KidSettings.dc.html), opened by the
 * Home grid's last tile and by swiping left on Home. It replaces Quick Controls: the same
 * device-owner switches ([QuickControls] - never Android's Quick Settings tiles or
 * `Settings.Panel` intents, so no third-party tile or system screen is reachable from here, see
 * KidScreensEscapeTest), shown only as the parent's `quick_controls_mask` allows
 * ([controlsSection]), plus the wallpaper picker. Nothing here is PIN-gated because nothing here
 * changes a rule; the parent's Settings stay in the drawer behind the PIN.
 *
 * The screen re-renders when a sync stores a new policy (the mask can change while it is open).
 * The sound row (design 18) re-reads the phone on every ringer-mode or Do Not Disturb change
 * while the screen is shown - the volume keys change it underneath. The touch row (design r9 §4) is
 * read again on every resume and after a tap's write; the rotate row (design 157 §3.1) too, and on every change of Android's
 * auto-rotate while the screen is started (D4: the tile in a pause, adb). The ringtone and message sound rows ([SoundPicks]) show the
 * phone's sounds, read off the main thread on every resume (the picker is its own page). The kid's hidden apps (the user, 2026-11-03) are filtered again on
 * every resume, policy and change of the hidden set.
 *
 * A task of its own (design 111, 2026-11-17), as Meldinger's, Kalender's and the phone book's: `${applicationId}.kidsettings`
 * with its four sub-pages, in Recents as "Innstillinger" until Back, opened by one intent ([intent]) from the tile and
 * the swipe. Opaque on the plain night ground (the user, Q1: no copy of the wallpaper here), so Android draws its task
 * animation, and the window, the splash and the content are the one colour (`KidSettingsTheme`). The sub-pages check
 * the rule and their row themselves ([SubPageGuard]); this screen redirects under any rule ([redirectIfLocked]).
 */
class KidSettingsActivity : UIObjectActivity() {
    private lateinit var binding: ActivityKidSettingsBinding
    private lateinit var dpm: DevicePolicyManager
    private lateinit var admin: ComponentName
    private var lastLogged: String? = null
    private var lastSoundLogged: String? = null
    private var lastTouchLogged: TouchRowState? = null

    /** Touch writes still running (main thread): the switches keep what was tapped until the last one
     * ends and the row is read again (qa-r9-revision-check N2). */
    private var touchWrites = 0

    /** Design 157 D3: which "Modify system settings" rows show read-only now (false while hidden) - the card's one line
     * shows for any ([renderWriteReadOnly]). */
    private var touchReadOnly = false
    private var picksReadOnly = false
    private var rotateReadOnly = false

    /** Rotate writes still running (main thread), as [touchWrites]. */
    private var rotateWrites = 0
    private var section: ControlsSection? = null
    private var ink: InkChoice? = null

    /** One of the kid's hidden apps: what unhides it, the name the kid sees, the icon as Home draws it. */
    private class HiddenApp(val raw: AbstractAppInfo, val label: String, val icon: android.graphics.Bitmap?)

    /** The kid's hidden apps from the newest filter pass ([loadHiddenApps]; main thread), and whether their list is open. */
    private var hiddenApps: List<HiddenApp> = emptyList()
    private var hiddenOpen = false
    private var hiddenJob: Job? = null

    /** The phone's ringtone and message sound as the rows show them ([KidSounds.currentValue]; main thread), the newest read wins. */
    private var soundValues: Map<SoundKind, SoundValue> = emptyMap()
    private var soundValuesJob: Job? = null
    private var pickerOpening = false
    private var shortcutsJob: Job? = null
    private var screenTimeJob: Job? = null
    /** The look the preview is drawn in ([renderLook]); null before the first draw. */
    private var previewLook: LookMode? = null

    /** Volume keys, the volume panel or a DND schedule changed the ringer: show what is true now. */
    private val soundReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            section?.let { renderControls(it) }
        }
    }

    private val wallpaperListener: () -> Unit = { render() }
    /** A thumbnail arrived: only the picker is drawn again (qa-08-code.md #4). */
    private val thumbnailListener: () -> Unit = {
        val wallpaper = WallpaperStore.state
        renderWallpapers(wallpaperTiles(wallpaper.choices, wallpaper.current))
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            LauncherPreferences.mdm().keys().kidModePolicy() -> {
                render()
                WallpaperStore.refreshAsync(this)
                loadHiddenApps()
            }
            // An app shown again here, or hidden on Home: the list follows.
            LauncherPreferences.apps().keys().hidden() -> loadHiddenApps()
            // A time rule or the budget began while this screen was open: the lock comes first.
            LauncherPreferences.mdm().keys().lockReason() -> redirectIfLocked()
        }
    }

    private val wifiListener = CompoundButton.OnCheckedChangeListener { _, checked ->
        QuickControls.setWifiEnabled(this, checked)
        setManageEnabled(binding.kidSettingsWifiManage, checked)
    }

    /** Design 97 §4.3: the kid's Mobildata switch - On is mobile data for every allowed app, Off only Vibb One. */
    private val mobileListener = CompoundButton.OnCheckedChangeListener { _, checked ->
        MobileNetworkRuntime.setKidOff(this, !checked)
        renderControls(section ?: return@OnCheckedChangeListener)
    }

    /** Design 98 §4.1: the kid's Flymodus switch - On through the assistant's route, Off through the restriction's
     * blink; off the main thread, the row busy meanwhile. A plain tap: gesture and 3-button navigation alike. */
    private val airplaneListener = CompoundButton.OnCheckedChangeListener { _, checked ->
        val app = applicationContext
        Thread {
            if (checked) AirplaneRoute.turnOn(app) else AirplaneRoute.turnOff(app)
        }.start()
        section?.let { renderControls(it) }
    }

    /** The row follows the route, the edges and the role (main thread). */
    private val airplaneChanged: () -> Unit = { render() }

    /** The Flymodus row's own redraw while its cool-down or failure line shows (code QA L3: one pending at most). */
    private val airplaneRedraw = Runnable { section?.let { renderControls(it) } }

    private val bluetoothListener = CompoundButton.OnCheckedChangeListener { _, checked ->
        QuickControls.setBluetoothEnabled(this, dpm, admin, checked)
        setManageEnabled(binding.kidSettingsBluetoothManage, checked)
    }

    private val touchSoundsListener = CompoundButton.OnCheckedChangeListener { _, on ->
        writeTouch { QuickControls.setTouchSounds(this, on) }
    }

    private val touchVibrationListener = CompoundButton.OnCheckedChangeListener { _, on ->
        writeTouch { QuickControls.setTouchVibration(this, on) }
    }

    private val rotateListener = CompoundButton.OnCheckedChangeListener { _, on -> writeRotate(on) }

    /** Design 157 D4: Android's auto-rotate changed underneath (its tile in a pause, adb) - the row again. */
    private val rotateObserver = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            if (rotateWrites > 0) return
            val rows = section as? ControlsSection.Rows ?: return
            // Only its own row and the card's shared line: nothing else reads auto-rotate.
            renderRotate(rows.rotate)
            renderWriteReadOnly()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Its Recents card: the tile's name and the launcher's icon, as Kalender's, Meldinger's and the phone book's (the
        // root's description serves the whole task; minSdk 34 always has the Builder).
        setTaskDescription(
            ActivityManager.TaskDescription.Builder()
                .setLabel(getString(R.string.kid_settings_title))
                .setIcon(R.mipmap.ic_launcher)
                .build(),
        )
        binding = ActivityKidSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        admin = ComponentName(this, MdmDeviceAdminReceiver::class.java)

        com.kidslauncher.mdm.ui.KidInsets.apply(binding.root)
        com.kidslauncher.mdm.ui.KidHeader.bind(this, binding.kidSettingsHeader, R.string.kid_settings_title)

        binding.kidSettingsWifiSwitch.setOnCheckedChangeListener(wifiListener)
        binding.kidSettingsAirplaneSwitch.setOnCheckedChangeListener(airplaneListener)
        binding.kidSettingsWifiManage.setOnClickListener {
            if (it.isEnabled) startActivity(Intent(this, WifiNetworksActivity::class.java))
        }
        binding.kidSettingsBluetoothSwitch.setOnCheckedChangeListener(bluetoothListener)
        binding.kidSettingsBluetoothManage.setOnClickListener {
            if (it.isEnabled) startActivity(Intent(this, BluetoothDevicesActivity::class.java))
        }
        for ((button, choice) in soundButtons()) {
            // The click has already checked the button; the render puts back what the phone has.
            button.setOnClickListener {
                QuickControls.setSound(this, choice)
                section?.let { renderControls(it) }
            }
        }
        // Design 78 §7: the look's row, in every build since step 2 (Meldinger, Kalender, the phone book and the lists
        // here follow it, as its caption says).
        for ((button, mode) in lookButtons()) {
            button.setOnClickListener {
                PageLook.choose(this, mode)
                renderLook()
            }
        }
        for ((row, kind) in pickRows()) {
            row.setOnClickListener {
                // One picker per tap: a fast double tap would open two (cleared on the next resume).
                if (it.isEnabled && !pickerOpening) {
                    pickerOpening = true
                    KidSoundPickerActivity.start(this, kind)
                }
            }
        }
        binding.kidSettingsShortcutsRow.setOnClickListener {
            if (!pickerOpening) {
                pickerOpening = true
                ShortcutsPickerActivity.start(this)
            }
        }
        binding.kidSettingsScreenTimeRow.setOnClickListener {
            if (!pickerOpening) {
                pickerOpening = true
                startActivity(Intent(this, ScreenTimeActivity::class.java))
            }
        }
        binding.kidSettingsHiddenRow.setOnClickListener {
            hiddenOpen = !hiddenOpen
            renderHidden()
        }
        binding.kidSettingsBrightnessSeekbar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) QuickControls.setBrightness(dpm, admin, progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    override fun onStart() {
        super.onStart()
        // Code QA L1: a card brought back under a rule shows nothing until the time-rule screen is up - its old
        // content would take touches for those frames (it no longer sits under that screen in Home's task).
        coverIfLocked()
        LauncherPreferences.getSharedPreferences().registerOnSharedPreferenceChangeListener(prefsListener)
        WallpaperStore.addListener(wallpaperListener)
        WallpaperStore.addThumbnailListener(thumbnailListener)
        val soundChanges = IntentFilter().apply {
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
        }
        ContextCompat.registerReceiver(this, soundReceiver, soundChanges, ContextCompat.RECEIVER_NOT_EXPORTED)
        AirplaneRuntime.addListener(airplaneChanged)
        com.kidslauncher.mdm.logins.LoginAskEvents.add(loginChanged)
        contentResolver.registerContentObserver(QuickControls.autoRotateUri, false, rotateObserver)
    }

    /** Design 156 §3: the login card, bound by its own view alone. */
    private val loginCard by lazy {
        LoginCardView(this, binding.kidSettingsLoginSection, binding.kidSettingsLoginLine, binding.kidSettingsLoginPill)
    }

    /** The login record or the mode changed: the card again. */
    private val loginChanged: () -> Unit = { loginCard.load() }

    override fun onResume() {
        super.onResume()
        pickerOpening = false
        if (redirectIfLocked()) return
        // Also refreshes whether the system wallpaper is still ours (in the background).
        WallpaperStore.refreshAsync(this)
        render()
        loadHiddenApps()
        loadSoundValues()
        // Design 98 §3.6: the assistant role read on the screen's resume; a change asks for one report.
        val app = applicationContext
        Thread { AssistantSetup.roleMaybeChanged(app) }.start()
    }

    override fun onStop() {
        LauncherPreferences.getSharedPreferences().unregisterOnSharedPreferenceChangeListener(prefsListener)
        WallpaperStore.removeListener(wallpaperListener)
        WallpaperStore.removeThumbnailListener(thumbnailListener)
        runCatching { unregisterReceiver(soundReceiver) }
        AirplaneRuntime.removeListener(airplaneChanged)
        com.kidslauncher.mdm.logins.LoginAskEvents.remove(loginChanged)
        binding.root.removeCallbacks(airplaneRedraw)
        contentResolver.unregisterContentObserver(rotateObserver)
        super.onStop()
    }

    /** Under any rule the time-rule screen comes first, the content hidden meanwhile; shown again only without one. */
    private fun redirectIfLocked(): Boolean {
        if (!coverIfLocked()) return false
        LockActivity.start(this)
        return true
    }

    /** The content invisible while a rule or the budget is in force (no touch reaches it), visible otherwise; true
     * when covered. */
    private fun coverIfLocked(): Boolean {
        val locked = LauncherPreferences.mdm().lockReason() != LockReason.NONE
        binding.root.visibility = if (locked) View.INVISIBLE else View.VISIBLE
        return locked
    }

    /** The ink on the plain night ground (the layout's `kid_ground`, the window's and the splash's too): white, no scrim,
     * no shadow - the wallpaper's ink is Home's alone since design 111. */
    private val groundInk: InkChoice by lazy { inkForColours(listOf(getColor(R.color.kid_ground))) }

    private fun render() {
        // The plain night ground, never a copy of the wallpaper (design 111 Q1): the store only feeds the picker.
        val wallpaper = WallpaperStore.state
        val model = kidSettingsModel(
            dpm.isDeviceOwnerApp(packageName), cachedPolicy(), wallpaper.choices, wallpaper.current,
            roleHeld = AirplaneRuntime.roleHeld(this), airplaneOn = AirplaneRuntime.isOn(this),
        )
        renderInk(groundInk)
        renderWallpapers(model.wallpapers)
        val section = model.controls
        val described = section.describe()
        if (described != lastLogged) {
            // So "no switches" can be told apart on a device (design 08 §2, QA 08 #9).
            Log.i(TAG, "Connection and screen: $described")
            lastLogged = described
        }
        this.section = section
        renderLook()
        renderControls(section)
        renderShortcuts()
        renderScreenTime()
        binding.kidSettingsLocationLine.visibility = if (model.sharesLocation) View.VISIBLE else View.GONE
        renderHidden()
        loginCard.load()
    }

    /**
     * The kid's hidden apps that Home would otherwise show - Home's own filter ([homeApps]) with the hidden set taken
     * instead of left out - and their icons, off the main thread (the filter asks the package manager about every app,
     * the icons are drawn); the newest pass wins.
     */
    private fun loadHiddenApps() {
        val all = (application as? com.kidslauncher.mdm.Application)?.apps?.value ?: return
        val context = applicationContext
        val sizePx = KidAvatars.dp(this, HIDDEN_ICON_DP)
        hiddenJob?.cancel()
        hiddenJob = lifecycleScope.launch {
            hiddenApps = withContext(Dispatchers.Default) {
                homeApps(context, all, AppSetVisibility.EXCLUSIVE).map { info ->
                    val raw = info.getRawInfo()
                    val icon = try {
                        KidAvatars.renderAppIcon(context, raw.serialize(), { info.getIcon(context) }, sizePx)
                    } catch (e: Exception) {
                        Log.w(TAG, "Couldn't draw a hidden app's icon: ${e.javaClass.simpleName}")
                        null
                    }
                    HiddenApp(raw, info.getCustomLabel(context), icon)
                }
            }
            renderHidden()
        }
    }

    /** The row while the kid has hidden an app ([hiddenAppsView]); the list under it while open, in the ground's ink. */
    private fun renderHidden() {
        val view = hiddenAppsView(hiddenApps, hiddenOpen)
        hiddenOpen = view.open
        binding.kidSettingsHiddenCard.visibility = if (view.rowShown) View.VISIBLE else View.GONE
        binding.kidSettingsHiddenList.visibility = if (view.open) View.VISIBLE else View.GONE
        binding.kidSettingsHiddenRow.stateDescription =
            getString(if (view.open) R.string.kid_settings_hidden_open else R.string.kid_settings_hidden_closed)
        val down = if (binding.root.layoutDirection == View.LAYOUT_DIRECTION_RTL) -90f else 90f
        binding.kidSettingsHiddenChevron.rotation = if (view.open) down else 0f
        val ink = groundInk
        binding.kidSettingsHiddenChevron.imageTintList = ColorStateList.valueOf(ink.ink)
        val list = binding.kidSettingsHiddenList
        list.removeAllViews()
        for (app in view.listed) {
            val item = ItemKidHiddenAppBinding.inflate(layoutInflater, list, true)
            item.kidHiddenAppIcon.setImageBitmap(app.icon)
            item.kidHiddenAppLabel.text = app.label
            KidInk.label(item.kidHiddenAppLabel, ink)
            KidInk.label(item.kidHiddenAppShow, ink)
            item.kidHiddenAppRow.contentDescription = getString(R.string.kid_settings_hidden_show_app, app.label)
            item.kidHiddenAppRow.setOnClickListener { showAgain(app) }
        }
    }

    /** A tap on a hidden app: off the kid's hidden set at once - Home and the drawer follow its change. */
    private fun showAgain(app: HiddenApp) {
        LauncherPreferences.apps().hidden(LauncherPreferences.apps().hidden().orEmpty() - app.raw)
        hiddenApps = hiddenApps - app
        renderHidden()
    }

    /**
     * Design 99 §4.2: the Snarveier row with bit 128 and at least one item the parent allows - the picks as the value,
     * or "Skjult i varsellisten" while the kid has hidden the panel. The platform and the picks are read off the main
     * thread; the newest read wins.
     */
    private fun renderShortcuts() {
        shortcutsJob?.cancel()
        val context = this
        shortcutsJob = lifecycleScope.launch {
            val read = withContext(Dispatchers.IO) {
                val owner = dpm.isDeviceOwnerApp(packageName)
                val bits = (cachedPolicy() as? CachedPolicy.Ok)?.policy?.quickControlsMask
                if (!owner || bits == null || bits and com.kidslauncher.mdm.server.QuickControlFeature.SHORTCUTS == 0L) {
                    null
                } else {
                    val platform = ShortcutsRuntime.platform(context, bits)
                    val candidates = shortcutCandidates(bits, platform)
                    Triple(candidates, pickerStart(ShortcutsRuntime.storedPicks(context), candidates), ShortcutsRuntime.hidden(context))
                }
            }
            val shown = read != null && read.first.isNotEmpty()
            binding.kidSettingsShortcutsSection.visibility = if (shown) View.VISIBLE else View.GONE
            if (read == null || !shown) return@launch
            binding.kidSettingsShortcutsValue.text = when {
                read.third -> getString(R.string.kid_settings_shortcuts_hidden)
                read.second.isEmpty() -> getString(R.string.kid_settings_shortcuts_none)
                else -> read.second.joinToString(", ") { getString(ShortcutsNotification.fullNameRes(it)) }
            }
        }
    }

    /** Design 161 §4.2 (D22): the Skjermtid row while the parent's switch is on (gone at once when it goes off), today's
     * total as its value - read off the main thread, "–" when it can't be read; the newest read wins. */
    private fun renderScreenTime() {
        screenTimeJob?.cancel()
        val on = (cachedPolicy() as? CachedPolicy.Ok)?.policy?.launcherUi?.screenTimeKid == true
        binding.kidSettingsScreenTimeRow.visibility = if (on) View.VISIBLE else View.GONE
        if (!on) return
        val app = applicationContext
        screenTimeJob = lifecycleScope.launch {
            val today = withContext(Dispatchers.IO) { runCatching { ScreenTimeToday.refresh(app) }.getOrNull() }
            binding.kidSettingsScreenTimeValue.text = today?.let { durationWords(this@KidSettingsActivity, it.totalS) } ?: "\u2013"
        }
    }

    private fun renderControls(section: ControlsSection) {
        val message = when (section) {
            ControlsSection.NotOwner -> R.string.kid_settings_not_owner
            ControlsSection.NoPolicyYet -> R.string.kid_settings_no_policy
            ControlsSection.Unreadable -> R.string.kid_settings_unreadable
            ControlsSection.NoneEnabled -> null
            is ControlsSection.Rows -> null
        }
        val rows = section as? ControlsSection.Rows
        val soundShown = renderSound(rows?.sound == true)
        val picksShown = renderPicks(rows?.sound == true)
        val touchShown = renderTouch(rows?.touch == true)
        val rotateShown = renderRotate(rows?.rotate == true)
        renderWriteReadOnly()
        // Mask 0: no card and no heading - there is simply nothing to show.
        val mobileShown = renderMobile(rows?.mobileData == true)
        val airplaneShown = renderAirplane(rows)
        val airplaneOn = AirplaneRuntime.isOn(this)
        val anyRow = rows != null &&
            (rows.wifi || rows.bluetooth || rows.brightness || soundShown || picksShown || touchShown || mobileShown || airplaneShown ||
                rotateShown)
        binding.kidSettingsControlsHeading.visibility =
            if (section == ControlsSection.NoneEnabled || (rows != null && !anyRow)) View.GONE else View.VISIBLE
        binding.kidSettingsControlsMessage.visibility = if (message != null) View.VISIBLE else View.GONE
        message?.let { binding.kidSettingsControlsMessage.setText(it) }
        binding.kidSettingsCard.visibility = if (anyRow) View.VISIBLE else View.GONE

        binding.kidSettingsWifiRow.visibility = if (rows?.wifi == true) View.VISIBLE else View.GONE
        if (rows?.wifi == true) {
            val on = QuickControls.isWifiEnabled(this)
            // Showing the state must not switch the radio.
            binding.kidSettingsWifiSwitch.setOnCheckedChangeListener(null)
            binding.kidSettingsWifiSwitch.isChecked = on
            binding.kidSettingsWifiSwitch.setOnCheckedChangeListener(wifiListener)
            setManageEnabled(binding.kidSettingsWifiManage, on)
            // Design 98 §4.1: Android refuses Wi-Fi changes in airplane mode - read-only with its line.
            binding.kidSettingsWifiSwitch.isEnabled = !airplaneOn
            binding.kidSettingsWifiSwitch.alpha = if (airplaneOn) 0.5f else 1.0f
            binding.kidSettingsWifiLine.visibility = if (airplaneOn) View.VISIBLE else View.GONE
        }
        binding.kidSettingsBluetoothRow.visibility = if (rows?.bluetooth == true) View.VISIBLE else View.GONE
        if (rows?.bluetooth == true) {
            val on = QuickControls.isBluetoothEnabled(this)
            binding.kidSettingsBluetoothSwitch.setOnCheckedChangeListener(null)
            binding.kidSettingsBluetoothSwitch.isChecked = on
            binding.kidSettingsBluetoothSwitch.setOnCheckedChangeListener(bluetoothListener)
            setManageEnabled(binding.kidSettingsBluetoothManage, on)
        }
        binding.kidSettingsBrightnessRow.visibility = if (rows?.brightness == true) View.VISIBLE else View.GONE
        if (rows?.brightness == true) {
            binding.kidSettingsBrightnessSeekbar.progress = QuickControls.currentBrightness(this)
        }
        // The touch and rotate rows' dividers only between rows: none at the card's foot when nothing follows them.
        val brightness = rows?.brightness == true
        binding.kidSettingsRotateDivider.visibility = if (brightness) View.VISIBLE else View.GONE
        binding.kidSettingsTouchDivider.visibility = if (brightness || rotateShown) View.VISIBLE else View.GONE
    }

    /** Design 157 D3: the card's one "can't be changed" line, shown while any of its app-op rows shows read-only. */
    private fun renderWriteReadOnly() {
        binding.kidSettingsWriteReadOnly.visibility =
            if (touchReadOnly || picksReadOnly || rotateReadOnly) View.VISIBLE else View.GONE
    }

    /** Design 98 §4.1: the Flymodus row ([airplaneRow]) - the full row with bit 64 and the role, Off-only whenever
     * airplane mode is on. Returns whether it shows. */
    private fun renderAirplane(rows: ControlsSection.Rows?): Boolean {
        val now = System.currentTimeMillis()
        val restricted = AirplaneRuntime.restricted(this)
        val on = rows != null && (rows.airplaneOffOnly || (rows.airplane && AirplaneRuntime.isOn(this)))
        val wifiUp = QuickControls.isWifiEnabled(this)
        val busy = AirplaneRoute.busy
        val state = AirplaneRuntime.rowState(this, now) { error ->
            airplaneRow(
                bit = rows?.airplane == true,
                role = rows?.airplane == true,
                restricted = restricted,
                on = on,
                wifiUp = wifiUp,
                busy = busy,
                lastError = error?.first,
                errorAgeMs = error?.let { now - it.second },
            )
        }
        // The cool-down and a failure's line end by themselves: drawn again then - one pending redraw at most.
        binding.root.removeCallbacks(airplaneRedraw)
        binding.kidSettingsAirplaneRow.visibility = if (state != AirplaneRowState.HIDDEN) View.VISIBLE else View.GONE
        if (state == AirplaneRowState.HIDDEN) return false
        // Showing the state must not run the route.
        binding.kidSettingsAirplaneSwitch.setOnCheckedChangeListener(null)
        binding.kidSettingsAirplaneSwitch.isChecked = state.checked
        binding.kidSettingsAirplaneSwitch.setOnCheckedChangeListener(airplaneListener)
        binding.kidSettingsAirplaneSwitch.isEnabled = state.clickable
        binding.kidSettingsAirplaneSwitch.alpha = if (state.dimmed) 0.5f else 1.0f
        val line = airplaneLineRes(state)
        binding.kidSettingsAirplaneLine.visibility = if (line != null) View.VISIBLE else View.GONE
        line?.let { binding.kidSettingsAirplaneLine.setText(it) }
        if (state == AirplaneRowState.COOLDOWN || state == AirplaneRowState.FAILED) binding.root.postDelayed(airplaneRedraw, 2_000)
        return true
    }

    /** Design 97 §4.3: the kid's Mobildata row ([kidMobileRow]) when the parent's bit 32 is on. Returns whether it shows. */
    private fun renderMobile(wanted: Boolean): Boolean {
        val row = if (wanted) MobileNetworkRuntime.kidRowNow(this, (cachedPolicy() as? CachedPolicy.Ok)?.policy) else KidMobileRow.HIDDEN
        binding.kidSettingsMobileRow.visibility = if (row != KidMobileRow.HIDDEN) View.VISIBLE else View.GONE
        if (row == KidMobileRow.HIDDEN) return false
        val clickable = row == KidMobileRow.ON || row == KidMobileRow.OFF
        // Showing the state must not store a choice.
        binding.kidSettingsMobileSwitch.setOnCheckedChangeListener(null)
        binding.kidSettingsMobileSwitch.isChecked = row == KidMobileRow.ON
        binding.kidSettingsMobileSwitch.setOnCheckedChangeListener(mobileListener)
        binding.kidSettingsMobileSwitch.isEnabled = clickable
        binding.kidSettingsMobileSwitch.alpha = if (clickable) 1.0f else 0.5f
        val line = if (AirplaneRuntime.isOn(this)) R.string.kid_settings_mobile_airplane else when (row) {
            KidMobileRow.PARENT -> R.string.kid_settings_mobile_parent
            KidMobileRow.PHONE_OFF -> R.string.kid_settings_mobile_phone_off
            KidMobileRow.OFF -> R.string.kid_settings_mobile_off
            KidMobileRow.ON, KidMobileRow.HIDDEN -> null
        }
        binding.kidSettingsMobileLine.visibility = if (line != null) View.VISIBLE else View.GONE
        line?.let { binding.kidSettingsMobileLine.setText(it) }
        return true
    }

    /**
     * The sound row (design 18) when the parent's bit is on: hidden without a vibrator, read-only
     * with a note while Do Not Disturb is on ([com.kidslauncher.mdm.server.soundRowState]).
     * Returns whether it shows.
     */
    private fun renderSound(wanted: Boolean): Boolean {
        val state: SoundRowState? = if (wanted) QuickControls.soundState(this) else null
        if (wanted) {
            val described = state.describeSoundRow()
            if (described != lastSoundLogged) {
                Log.i(TAG, "Sound row: $described")
                lastSoundLogged = described
            }
        }
        binding.kidSettingsSoundRow.visibility = if (state != null) View.VISIBLE else View.GONE
        if (state == null) return false
        // The halves (design 34 P9): the phone's mode is the checked one - none while fully silent
        // or unknown -, both read-only together while Do Not Disturb is on (design 18).
        when (state.selected) {
            SoundChoice.SOUND -> binding.kidSettingsSoundGroup.check(R.id.kid_settings_sound_on)
            SoundChoice.SILENT_VIBRATE -> binding.kidSettingsSoundGroup.check(R.id.kid_settings_sound_vibrate)
            null -> binding.kidSettingsSoundGroup.clearCheck()
        }
        for ((button, _) in soundButtons()) {
            button.isEnabled = state.enabled
            button.alpha = if (state.enabled) 1.0f else 0.5f
        }
        val note = when (state.note) {
            SoundNote.DND_ON -> R.string.kid_settings_sound_dnd
            SoundNote.FULLY_SILENT -> R.string.kid_settings_sound_fully_silent
            SoundNote.USE_VOLUME_KEYS -> R.string.kid_settings_sound_volume_keys
            null -> null
        }
        binding.kidSettingsSoundNote.visibility = if (note != null) View.VISIBLE else View.GONE
        note?.let { binding.kidSettingsSoundNote.setText(it) }
        return true
    }

    /**
     * The touch row (design r9 §4) when the parent's bit is on: the phone's two switches; without the
     * "Modify system settings" app-op both read-only at 50 % under the card's "can't be changed" line; no
     * vibration switch without a vibrator. While a tap's write runs they keep what was tapped. Returns
     * whether the row shows.
     */
    private fun renderTouch(wanted: Boolean): Boolean {
        binding.kidSettingsTouchRow.visibility = if (wanted) View.VISIBLE else View.GONE
        if (!wanted) touchReadOnly = false
        if (!wanted || touchWrites > 0) return wanted
        val state = QuickControls.touchState(this)
        if (state != lastTouchLogged) {
            Log.i(TAG, "Touch row: $state")
            lastTouchLogged = state
        }
        val sounds = binding.kidSettingsTouchSounds
        val vibration = binding.kidSettingsTouchVibration
        showChecked(sounds, state.sounds, touchSoundsListener)
        vibration.visibility = if (state.vibration != null) View.VISIBLE else View.GONE
        state.vibration?.let { showChecked(vibration, it, touchVibrationListener) }
        for (switch in listOf(sounds, vibration)) {
            switch.isEnabled = state.writable
            switch.alpha = if (state.writable) 1.0f else 0.5f
        }
        touchReadOnly = !state.writable
        return true
    }

    /** Design 157 §3.1: "Roter skjermen" with bit 256 - Android's auto-rotate; without the app-op at 50 % under the
     * card's line. While a tap's write runs it keeps what was tapped; after it the row is read back. */
    private fun renderRotate(wanted: Boolean): Boolean {
        binding.kidSettingsRotateRow.visibility = if (wanted) View.VISIBLE else View.GONE
        if (!wanted) rotateReadOnly = false
        if (!wanted || rotateWrites > 0) return wanted
        val state = QuickControls.autoRotateState(this)
        val switch = binding.kidSettingsRotateSwitch
        showChecked(switch, state.on, rotateListener)
        switch.isEnabled = state.writable
        switch.alpha = if (state.writable) 1.0f else 0.5f
        rotateReadOnly = !state.writable
        return true
    }

    /** A rotate tap: the write off the main thread, then - after the last one - the row read again, so a refused write
     * flips back. */
    private fun writeRotate(on: Boolean) {
        rotateWrites++
        lifecycleScope.launch {
            try {
                QuickControls.setAutoRotate(this@KidSettingsActivity, on)
            } finally {
                rotateWrites--
            }
            if (rotateWrites == 0) section?.let { renderControls(it) }
        }
    }

    /**
     * The ringtone and message sound rows ([soundPicksState]) with the parent's sound bit - also on a phone without a
     * vibrator, where the sound row is hidden: each the phone's sound ([soundValue]) and a chevron; without the
     * "Modify system settings" app-op both at 50 %, not clickable, without the chevron, under the card's one line. Returns whether they show.
     */
    private fun renderPicks(wanted: Boolean): Boolean {
        val state = soundPicksState(wanted, KidSounds.canWrite(this))
        binding.kidSettingsPicksRow.visibility = if (state != null) View.VISIBLE else View.GONE
        picksReadOnly = state?.writable == false
        if (state == null) return false
        for ((row, kind) in pickRows()) {
            row.isEnabled = state.writable
            row.alpha = if (state.writable) 1.0f else 0.5f
            // E9 L7: a read-only row leads nowhere - no chevron.
            chevronView(kind).visibility = if (state.writable) View.VISIBLE else View.GONE
            val value = when (val v = soundValues[kind]) {
                is SoundValue.Named -> v.title
                SoundValue.NoSound -> getString(R.string.kid_settings_sound_none)
                SoundValue.Unnamed -> getString(R.string.kid_settings_sound_unnamed)
                null -> ""
            }
            valueView(kind).text = value
            row.contentDescription = listOf(getString(KidSoundPickerActivity.titleFor(kind)), value)
                .filter { it.isNotEmpty() }.joinToString(", ")
        }
        return true
    }

    /** The phone's two sounds for the rows, off the main thread (a MediaStore read each); then the rows again. */
    private fun loadSoundValues() {
        soundValuesJob?.cancel()
        soundValuesJob = lifecycleScope.launch {
            soundValues = SoundKind.entries.associateWith { KidSounds.currentValue(this@KidSettingsActivity, it).second }
            section?.let { renderControls(it) }
        }
    }

    private fun pickRows(): List<Pair<View, SoundKind>> = listOf(
        binding.kidSettingsRingtoneRow to SoundKind.RINGTONE,
        binding.kidSettingsMessageSoundRow to SoundKind.MESSAGE,
    )

    private fun valueView(kind: SoundKind): TextView = when (kind) {
        SoundKind.RINGTONE -> binding.kidSettingsRingtoneValue
        SoundKind.MESSAGE -> binding.kidSettingsMessageSoundValue
    }

    private fun chevronView(kind: SoundKind): View = when (kind) {
        SoundKind.RINGTONE -> binding.kidSettingsRingtoneChevron
        SoundKind.MESSAGE -> binding.kidSettingsMessageSoundChevron
    }

    /** Showing the phone's state must not write it. */
    private fun showChecked(switch: CompoundButton, checked: Boolean, listener: CompoundButton.OnCheckedChangeListener) {
        switch.setOnCheckedChangeListener(null)
        switch.isChecked = checked
        switch.setOnCheckedChangeListener(listener)
    }

    /** A touch switch's tap: the write off the main thread (the sound switch's `loadSoundEffects()` can
     * take seconds), then - after the last write - the row read again, so a refused write flips back. */
    private fun writeTouch(write: suspend () -> Boolean) {
        touchWrites++
        lifecycleScope.launch {
            try {
                write()
            } finally {
                touchWrites--
            }
            if (touchWrites == 0) section?.let { renderControls(it) }
        }
    }

    private fun soundButtons(): List<Pair<RadioButton, SoundChoice>> = listOf(
        binding.kidSettingsSoundOn to SoundChoice.SOUND,
        binding.kidSettingsSoundVibrate to SoundChoice.SILENT_VIBRATE,
    )

    private fun lookButtons(): List<Pair<RadioButton, LookMode>> = listOf(
        binding.kidSettingsLookDark to LookMode.DARK,
        binding.kidSettingsLookLight to LookMode.LIGHT,
    )

    /**
     * The look's row (design 78 §7): the kid's choice checked, and the preview drawn in it - inflated through
     * [PageLook.wrap], so its page tokens resolve in that look although this screen stays night. Redrawn at the tap.
     */
    private fun renderLook() {
        val look = PageLook.choice
        binding.kidSettingsLookGroup.check(if (look == LookMode.LIGHT) R.id.kid_settings_look_light else R.id.kid_settings_look_dark)
        if (look == previewLook) return
        previewLook = look
        binding.kidSettingsLookPreview.removeAllViews()
        LayoutInflater.from(PageLook.wrap(this, look)).inflate(R.layout.view_look_preview, binding.kidSettingsLookPreview, true)
    }

    private fun renderInk(ink: InkChoice) {
        for (view in listOf(
            binding.kidSettingsHeader.kidHeaderTitle, binding.kidSettingsWallpaperHeading, binding.kidSettingsWallpaperCaption,
            binding.kidSettingsLookHeading, binding.kidSettingsLookCaption,
            binding.kidSettingsControlsHeading, binding.kidSettingsControlsMessage, binding.kidSettingsWifiSwitch,
            binding.kidSettingsMobileSwitch, binding.kidSettingsMobileLine,
            binding.kidSettingsBluetoothSwitch, binding.kidSettingsBrightnessLabel, binding.kidSettingsSoundLabel,
            binding.kidSettingsSoundNote, binding.kidSettingsTouchSounds, binding.kidSettingsTouchVibration,
            binding.kidSettingsWriteReadOnly, binding.kidSettingsTouchKeyboard, binding.kidSettingsLocationLine,
            binding.kidSettingsRotateSwitch,
            binding.kidSettingsHiddenLabel,
            binding.kidSettingsRingtoneLabel, binding.kidSettingsRingtoneValue, binding.kidSettingsMessageSoundLabel,
            binding.kidSettingsMessageSoundValue,
            // The card's links in the ink too: peach on the card over a light or mid-tone ground
            // was ~2:1 (qa-34-s10-code M1). Bold, as before.
            binding.kidSettingsWifiManage, binding.kidSettingsBluetoothManage,
        )) {
            KidInk.label(view, ink)
        }
        for (chevron in listOf(binding.kidSettingsRingtoneChevron, binding.kidSettingsMessageSoundChevron)) {
            chevron.imageTintList = ColorStateList.valueOf(ink.ink)
        }
        if (ink != this.ink) {
            this.ink = ink
            for ((button, _) in soundButtons()) styleSegment(button, ink)
            for ((button, _) in lookButtons()) styleSegment(button, ink)
        }
    }

    /**
     * One half of the sound row's segmented control (design 34 P9, the pure `segmentColours`): the
     * chosen one the accent with night text (9.9:1), outlined in the ink on a light ground; the
     * other no fill with the wallpaper's ink on the white 8 % track (the group's background in the
     * layout). A quiet ripple in the ink, clipped to the half, is the press; a focused half gets a
     * 2 dp ring (night on the peach, else peach or the dark ink). The `state_checked` items come
     * first: a StateListDrawable takes the first match. The radio role stays the RadioButton's.
     */
    private fun styleSegment(button: RadioButton, ink: InkChoice) {
        KidInk.label(button, ink)
        val colours = segmentColours(ink, getColor(R.color.kid_accent), getColor(R.color.kid_ground))
        val checked = intArrayOf(android.R.attr.state_checked)
        val focusedChecked = intArrayOf(android.R.attr.state_focused, android.R.attr.state_checked)
        val focused = intArrayOf(android.R.attr.state_focused)
        button.setTextColor(
            ColorStateList(arrayOf(checked, intArrayOf()), intArrayOf(colours.checkedText, colours.uncheckedText)),
        )
        val radius = KidAvatars.dp(this, SEGMENT_RADIUS_DP).toFloat()
        val fills = StateListDrawable().apply {
            addState(checked, GradientDrawable().apply {
                cornerRadius = radius
                setColor(colours.checkedFill)
                colours.checkedStroke?.let { setStroke(KidAvatars.dp(this@KidSettingsActivity, SEGMENT_STROKE_DP), it) }
            })
            addState(intArrayOf(), GradientDrawable().apply {
                cornerRadius = radius
                setColor(Color.TRANSPARENT)
            })
        }
        val mask = GradientDrawable().apply {
            cornerRadius = radius
            setColor(Color.WHITE)
        }
        button.background = RippleDrawable(ColorStateList.valueOf(colours.press), fills, mask)
        val ring = KidAvatars.dp(this, SEGMENT_FOCUS_RING_DP)
        button.foreground = StateListDrawable().apply {
            addState(focusedChecked, GradientDrawable().apply {
                cornerRadius = radius
                setStroke(ring, colours.focusRingChecked)
            })
            addState(focused, GradientDrawable().apply {
                cornerRadius = radius
                setStroke(ring, colours.focusRingUnchecked)
            })
        }
    }

    /**
     * The picker (mockup KidSettings): four 64 dp tiles a row, 8 dp apart, radius 12; the shown
     * one with a 3 dp ring in the ink colour and a check, the others a thin ring. TalkBack reads
     * the name and whether it is chosen. Our own grid only - never the system picker.
     */
    private fun renderWallpapers(tiles: List<WallpaperTile>) {
        binding.kidSettingsWallpaperSection.visibility = if (tiles.isEmpty()) View.GONE else View.VISIBLE
        val grid = binding.kidSettingsWallpapers
        grid.removeAllViews()
        if (tiles.isEmpty()) return
        val ink = groundInk
        val gap = KidAvatars.dp(this, 8f)
        val tileHeight = KidAvatars.dp(this, 64f)
        val radius = KidAvatars.dp(this, 12f).toFloat()
        tiles.chunked(4).forEachIndexed { rowIndex, rowTiles ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, tileHeight).apply {
                    if (rowIndex > 0) topMargin = gap
                }
            }
            for (i in 0 until 4) {
                val tile = rowTiles.getOrNull(i)
                val cell = FrameLayout(this)
                cell.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (i > 0) marginStart = gap
                }
                if (tile != null) bindTile(cell, tile, ink, radius)
                row.addView(cell)
            }
            grid.addView(row)
        }
    }

    private fun bindTile(cell: FrameLayout, tile: WallpaperTile, ink: InkChoice, radius: Float) {
        val wallpaper = tile.wallpaper
        val fill = wallpaper.fill
        val thumb = (fill as? WallpaperFill.Image)?.let { WallpaperStore.thumbnail(this, it.hash, KidAvatars.dp(this, 64f)) }
        cell.background = WallpaperRender.GroundDrawable(fill, thumb, 0)
        cell.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) =
                outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
        cell.clipToOutline = true
        cell.foreground = GradientDrawable().apply {
            cornerRadius = radius
            if (tile.selected) {
                setStroke(KidAvatars.dp(this@KidSettingsActivity, 3f), ink.ink)
            } else {
                setStroke(KidAvatars.dp(this@KidSettingsActivity, 1f), (0x40 shl 24) or (ink.ink and 0xFFFFFF))
            }
        }
        if (tile.selected) {
            val check = ImageView(this).apply {
                setImageResource(R.drawable.ic_kid_check)
                imageTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val size = KidAvatars.dp(this, 22f)
            cell.addView(check, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        }
        val label = wallpaperLabel(wallpaper)
        cell.contentDescription = if (tile.selected) getString(R.string.kid_settings_wallpaper_selected, label) else label
        cell.isSelected = tile.selected
        cell.isClickable = true
        cell.isFocusable = true
        cell.setOnClickListener {
            if (!tile.selected) WallpaperStore.pick(this, wallpaper.id)
        }
    }

    /** Built-ins in the kid's language; uploads with the parent's name for them. */
    private fun wallpaperLabel(wallpaper: Wallpaper): String = when (wallpaper.builtinKey) {
        "vibb_night" -> getString(R.string.wallpaper_vibb_night)
        "navy" -> getString(R.string.wallpaper_navy)
        "forest" -> getString(R.string.wallpaper_forest)
        "plum" -> getString(R.string.wallpaper_plum)
        "green" -> getString(R.string.wallpaper_green)
        "sky" -> getString(R.string.wallpaper_sky)
        "sunset" -> getString(R.string.wallpaper_sunset)
        else -> wallpaper.label.ifBlank { getString(R.string.wallpaper_photo) }
    }

    /** Dims the "manage" link while its radio is off (a disabled TextView alone looks the same). */
    private fun setManageEnabled(view: TextView, enabled: Boolean) {
        view.isEnabled = enabled
        view.alpha = if (enabled) 1.0f else 0.4f
    }

    companion object {
        private const val TAG = "KidSettings"

        /**
         * The one way to open Kid Settings - Home's last tile and the swipe left (design 111): a task of its own
         * (`FLAG_ACTIVITY_NEW_TASK` with the manifest's `.kidsettings` affinity). A task already there comes back as it
         * was, a sub-page on top if one was open. Never an action, data, extras or `CLEAR_TOP`: nothing forwards into
         * the root, so the task's base intent is always this one and Android never stacks a second Kid Settings (the
         * phone book's code QA M1).
         */
        fun intent(context: Context): Intent =
            Intent(context, KidSettingsActivity::class.java).addFlags(LAUNCH_FLAGS)

        /** [intent]'s flags: a task of its own, and nothing else (KidSettingsTaskTest). */
        internal const val LAUNCH_FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK

        /** A hidden app's icon in the list (Home's tile drawn smaller). */
        private const val HIDDEN_ICON_DP = 40f
    }
}
