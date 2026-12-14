# Design 157: Screen rotation - the kid's switch, Vibb One upright from the PWA

Status: design note, **revision 3**, 2026-12-14, built on branch `build-157` (from `main` 895cb1bab).
Revision 1: b3915b51b. Revision 2 takes the design QA of rev 1 (0H 3M 7L, all taken; §12). Revision 3 takes the
owner's answers to Q1-Q5 (§10, 2026-12-14) and what the build found (§13): **"Alltid stående" covers Home only**.
PLAN's inbox item "Screen rotation: the kid's switch, Home locked portrait from the PWA", approved by the owner
2026-12-14: "Per nå virker det som home screen roterer når telefonen gjør det; burde vi tilatte å slå av det? gir ikke
nødvcendigvis mening på en liten telefon" ... "legg til den knappen for barnet, men kanskje vi i pwa under advanced kan
låse bare home screen, slik at barnet fortsatt kan stille på å låse skjermen eller ikke, basert på alle andre funksjoner
ex launcher? ... dette bør også kunne legges i den toolbaren".

Marks: **[code]** this repo at 021549546; **[docs]** developer.android.com (Android 16's behaviour changes, read
2026-12-14); **[aosp]** AOSP from memory, not re-read; **[assumed]** not checked. Each [aosp]/[assumed] that matters is
an emulator row in §9.

## 0. Verdict

Buildable as sketched, with corrections from the code (§1): the old switch is a parent-only setting behind the PIN,
not the kid's; it already uses `NOSENSOR`, not `PORTRAIT`; the music app is already portrait in its manifest; and six
of Vibb One's screens don't go through `UIObject`. Three parts, one round, one migration:

1. **The kid's "Roter skjermen"** on Kid Settings = Android's own auto-rotate for the whole phone
   (`Settings.System.ACCELEROMETER_ROTATION`), behind a new quick-control bit **256** the parent sets on Home Screen's
   Hurtigkontroller. Writable with the "Modify system settings" app-op the setup already asks for; without it the row
   is greyed, under the card's one shared read-only line.
2. **The same switch in Snarveier** (`rotate`, bit 256), the tenth item, last in the default order.
3. **Advanced › Startskjerm › "Alltid stående"** (on by default, rev 3: Home only): Home keeps the phone's natural
   orientation (`SCREEN_ORIENTATION_NOSENSOR`) whatever the kid picks; off, it follows the kid's switch. Every other
   Vibb screen follows the kid's switch. The policy's `launcher_ui.home_portrait`, applied live. Four screens outside
   `UIObject` are `nosensor` in the manifest, always. The parent-only "Roter skjermen" in the PIN-gated Settings goes.

Size: launcher **M-**, server **S**. Emulator rows on 14 and 16.

## 1. What the code says (and where the sketch was off)

- **Today's switch [code].** `display.rotate_screen` (`res/xml/preferences.xml:15`, default true,
  `LauncherPreferences$Config.java:37`'s `display` group - its only key) is a row in the **parent's PIN-gated
  Settings**, not on Kid Settings. `UIObject.onCreate` (`ui/UIObject.kt:25`) sets `SCREEN_ORIENTATION_NOSENSOR` when it
  is off - read once at create, so a change shows only on an activity's next create. Nothing else reads it.
- **Who goes through `UIObject` [code].** Every `UIObjectActivity`: Home, the app list (`AbstractListActivity`), the
  parent's Settings, Koble til and the setup flow, `LockActivity` (the time-rule screen), `RulePauseActivity`,
  `CaptivePortalEntry`, `LegalInfoActivity`, Kid Settings, `KidPhotoActivity`, `PictureActivity`, and every
  `KidPageActivity` (Meldinger, tråd, Kalender, hendelse, Telefonbok, the Wi-Fi, Bluetooth, sound and Snarveier pages).
- **Vibb screens outside `UIObject` [code]** (QA M2), each opaque and full-screen:
  - `calls.InCallActivity` (`AppCompatActivity`, direct-boot-aware);
  - `lock.BootCoverActivity` (plain `Activity`, its own `:bootcover` process, direct-boot-aware, manifest 230-240);
  - `portal.PortalWindowActivity` (`ComponentActivity`, the `:portal` process, where `Application.onCreate` returns
    early: no cached policy and no pref listener across processes; manifest ~337);
  - `play.PlayLinkBlockedActivity` (plain `Activity`, opaque, manifest ~1075);
  - `lock.PinLockActivity` (`portrait` in the manifest already, legacy - phase D removes it).
  The translucent or one-pixel windows (`BrightnessSheetActivity`, `ShortcutAirplaneActivity`, `LinkGateActivity`,
  `MapLinkActivity`, the trampolines) are no screens of their own.
- **Rotation in place or by recreate [code].** `HomeActivity` and most kid pages declare
  `configChanges="orientation|screenSize|uiMode"`, so a rotation reflows without a recreate. `LockActivity` and
  `LegalInfoActivity` declare only `uiMode` (manifest 202, 206): they recreate on a rotation (D7; rev 3 leaves them so).
- **The music app [code]** has `android:screenOrientation="portrait"` on its one activity
  (`music/app/src/main/AndroidManifest.xml:56`): it never follows the kid's switch. Out of scope; unchanged.
- **The precedent for a `Settings.System` switch [code]:** the touch row (bit 16, `server/TouchFeedback.kt`,
  `QuickControls.setTouchSounds`) and the sound picks (bit 8): writable only with `Settings.System.canWrite`; without it
  the phone's state at 50 %, each with its own "Kan ikke endres på denne telefonen ennå."
  (`kid_settings_picks_read_only`, `activity_kid_settings.xml:556`; `kid_settings_touch_read_only`). A device owner
  can't grant itself the app-op, and `DevicePolicyManager.setSystemSetting` takes only brightness and the screen
  timeout (`QuickControls.kt:252`, `ScreenTimeout.kt:53`) - not rotation.
- **The `write_settings` rule lives in three places [code]** (QA M1): the launcher's `SetupSteps.kt`
  `WRITE_SETTINGS_USED`; the server's `airplane_mode::write_settings_needed`; and the server's setup page,
  `setup_status.rs:718` `Inputs::write_settings_used` with the step table's features (`setup_status.rs:256`,
  `["touch", "clock_format"]`), `FEATURES` (`:580`) and `feature_on` (`:1585`). A step's features must be in the
  contract's top-level `features` list (`setup_steps.json:39-58`); `SetupStepsTest.kt:64-65` checks the union.
  Today it applies with bit 8 (Sound, in every new phone's default mask), bit 16 or a clock format.
- **Lock task [docs].** `LOCK_TASK_FEATURE_NOTIFICATIONS` gives the shade but "the Quick Settings panel remains
  disabled": in the kiosk the kid can't reach Android's Auto-rotate tile - hence Vibb's own switch. In a pause the tile
  is reachable; D4 follows whoever changes it.

## 2. Decisions

- **D1 - The kid's switch is Android's auto-rotate, nothing of Vibb's.** On: `ACCELEROMETER_ROTATION = 1`. Off:
  `USER_ROTATION = ROTATION_0` first, then `ACCELEROMETER_ROTATION = 0`, so the lock lands on the natural (upright)
  orientation even when the phone is held sideways (the owner: "låse skjerm format på stående vs tillate rotering").
  Both are public `Settings.System` keys, written with the app-op [aosp]. Not a restriction: a pause, the override and
  the bit going off change nothing; the setting stays as the kid left it.
- **D2 - A new bit, 256 (`QuickControlFeature.ROTATE`, `QUICK_CONTROL_ROTATE`).** The parent's row on Home Screen ›
  Hurtigkontroller, beside Skjermlysstyrke, as every other kid switch. In a new phone's default mask and set on every
  existing phone by the migration (Q3, with its cost). `write_settings` applies with it, in all three places and the
  contract (§6): a new feature `rotate` (page `home`, anchor `quick-controls`).
- **D3 - Without the app-op: greyed, one line per card** (QA M3, "say it once"). The card "Tilkobling, skjerm og lyd"
  gets one shared line, "Kan ikke endres på denne telefonen ennå.", at its foot, shown when any of its "Modify system
  settings" rows (Ringetone/Meldingslyd, the touch row, Roter skjermen) shows and is read-only. Those rows go to 50 %,
  not clickable, without a line of their own: `kid_settings_picks_read_only` and `kid_settings_touch_read_only` are
  replaced by the one `kid_settings_write_read_only` view (the string stays). The Snarveier item is dimmed (a tap does
  nothing, as every dimmed item). The parent's fix is the setup step already in the list. No fallback path: there is
  none to take (§1).
- **D4 - The kid's switch follows outside changes.** Kid Settings re-reads on every resume and watches
  `Settings.System.getUriFor(ACCELEROMETER_ROTATION)` with a `ContentObserver` while started; `ShortcutsRuntime` adds the
  same observer to its process-wide signals (`requestRefresh`). A change from Android's tile in a pause, adb or
  anything else shows within a second.
- **D5 - The PWA's switch: Home upright, by `NOSENSOR`** (rev 3, Q1: Home only). On (the default): `HomeActivity`
  requests `SCREEN_ORIENTATION_NOSENSOR`; off: `SCREEN_ORIENTATION_UNSPECIFIED`, so it follows the kid's switch.
  `NOSENSOR` and not `PORTRAIT`, because:
  - on a phone with natural portrait (the Jelly Star, every phone Vibb targets) both give the same upright screen, and
    `NOSENSOR` also ignores a rotation the kid locked sideways through Android's rotate button [aosp:
    `DisplayRotation.rotationForOrientation` applies neither the sensor nor the user rotation to it and returns
    `ROTATION_0`];
  - it is not a fixed orientation, so on a large screen on 14-15 it is never letterboxed, and it is **not** on Android
    16's list of ignored values (portrait, landscape and their variants) [docs];
  - it is what the old switch already used: no new platform path.
  On an Android 16+ large display (smallest width >= 600dp) that ignores apps' orientation requests altogether, it is
  a no-op: not letterboxed and not locked - the screen follows the display (QA L7). On a tablet with natural landscape
  it keeps landscape; "stående" is then not literal. Tablets aren't a Vibb target.
- **D6 - Scope (Q1, Q2; rev 3).** The live rule covers **Home alone** (the owner: "nei jeg tenker egentlgi bare på
  hjem-skjermen? resten er bra"). Every other `UIObjectActivity` (§1's list: the app list, Innstillinger, Meldinger and
  its full-screen picture (Q2), Kalender, Telefonbok, the time-rule screen, the parent's Settings, the setup flow)
  requests nothing and follows the kid's switch, as every screen did before under the old switch's default.
  The four Vibb screens outside `UIObject` (QA M2) - technical, not the parent's switch - get `android:screenOrientation="nosensor"` in their manifest
  entries, **always**, whatever the PWA's switch says - they can't or needn't read the policy live:
  - `InCallActivity` and `BootCoverActivity` run before the first unlock, where the cached policy (CE storage) can't
    be read; a call is held upright [aosp: AOSP Dialer's in-call screen is `nosensor` too], and the boot cover is
    seconds long;
  - `PortalWindowActivity` lives in `:portal`, which has no cached policy and no listener on the main process's prefs;
    a Wi-Fi sign-in page is short and form-shaped;
  - `PlayLinkBlockedActivity` is a calm one-line note, there for a moment (`noHistory`).
  `PinLockActivity` stays `portrait` until phase D removes it. The translucent and one-pixel windows never request an
  orientation (a translucent window's request would turn the app under it); they are not touched.
- **D7 - Live (rev 3: Home only).** `HomeActivity.applyOrientation` runs in `onCreate`, at every start and in Home's
  existing pref listener on the cached policy's key (`kidModePolicy`) - already a **field** of the activity (QA L4),
  registered at start, unregistered in `onDestroy`. It sets `requestedOrientation` only when the answer changes. Home
  declares `orientation|screenSize`, so a turn reflows it in place; since the grid's tile size was computed from the
  width it was drawn at, `onConfigurationChanged` sizes the grid again when the width changed (the build found it:
  before, a turned Home kept portrait-sized tiles). `UIObject` requests nothing any more. Rev 2's `configChanges` for
  `LockActivity` and `LegalInfoActivity` is dropped: no switch makes them upright now, so they turn and recreate as
  they always have with the old switch's default.
- **D8 - Fail direction.** The rule is cosmetic: no accepted policy, an unreadable cache, or a policy without the key
  reads as **on** (upright), the default. The server always sends the key and never `null` (the column is
  `NOT NULL`; a `null` would fail the whole decode - `ServerJson` has no `coerceInputValues`, `ServerJson.kt:15-18`;
  QA L5). Pure `homeOrientation(cached: CachedPolicy)` (`ui/HomeOrientation.kt`, rev 3) returns `NATURAL` or
  `FOLLOW`; only `HomeActivity` maps it to `ActivityInfo` constants.
- **D9 - The old switch goes (no backwards compatibility, root CLAUDE.md).** The `SwitchPreference`, its key and two
  strings, the `display` preference group, and `UIObject`'s read. A phone's stored `display.rotate_screen` value is
  left as an orphan key; nothing reads it.
- **D10 - No report field.** The PWA doesn't show the phone's auto-rotate state: it is the kid's, and nothing is wrong
  either way.

## 3. The kid

### 3.1 Kid Settings

A switch row "Roter skjermen" in the card "Tilkobling, skjerm og lyd", right before Lysstyrke (the screen's two rows
together; rev 3: Lysstyrke is the card's last row, a slider without a divider, and the card's one read-only line sits
under it at the foot), with bit 256. `ControlsSection.Rows` gains `rotate`; mask 256 alone is a card, as each bit. Pure `server/AutoRotate.kt`:
`autoRotateRow(accelerometer: Int?, writable: Boolean?): AutoRotateRow` - `on` = the setting is 1 (missing or unreadable
reads 0, Android's own default for the key [aosp]), `writable` = `canWrite == true`. Rendered as the touch row: while a
write runs the switch keeps what was tapped; after it the row is read back, so a refused write flips back. Read-only:
D3's shared line.

**Writes** only in `QuickControls.setAutoRotate(context, on): Boolean` (`suspend`, `Dispatchers.IO`, a `Mutex`;
`putInt` caught for `SecurityException`/`IllegalArgumentException`), the D1 order. Called from Kid Settings and from
`ShortcutsRuntime.tap`. Never on the PIN lock or the time-rule screen (Kid Settings isn't reachable under a rule).

### 3.2 Snarveier

`ShortcutKey.ROTATE("rotate", QuickControlFeature.ROTATE)`, appended last to `SHORTCUT_DEFAULTS` (so no panel of
today changes: the first four offered still show). `ShortcutsPlatform.rotate: AutoRotateRow` - non-null, every phone
has the setting (QA L3). Offered with the bit; `on` the peach disc; `usable` = writable. A tap is a broadcast like
Wi-Fi's (no window): `ShortcutsReceiver` only does `goAsync()`; `ShortcutsRuntime.tap` builds the model again, passes
`shortcutTapAllowed`, then runs `setAutoRotate(!on)` (QA L3); the observer (D4) refreshes the cell. Candidate in the
picker with the bit. Glyph: Material Symbols `screen_rotation` (`shortcut_glyph_rotate`, pinned in
`scripts/material-symbols.sh`). The content description is the existing rule (`ShortcutsNotification.kt:122-130`):
the name with ", på"/", av" (`shortcut_desc_on`/`_off`), "ikke tilgjengelig" when dimmed - no new string.

### 3.3 What happens where

| PWA "Alltid stående" | Kid's "Roter skjermen" | Home | Vibb's other screens and other apps |
|---|---|---|---|
| On (default) | On | upright | turn with the phone |
| On | Off | upright | upright (natural) |
| Off | On | turns with the phone | turn with the phone |
| Off | Off | upright | upright |

The call screen, the boot cover, the Wi-Fi sign-in window and the Play note are upright in every row (D6). An app that
asks for landscape itself (a video in full screen) gets it in every row - Android's rule, not ours. With auto-rotate
off, Android's own rotate button in the navigation bar can still turn the app in front once [aosp]; that is the kid's
choice and no escape (Home ignores it while "Alltid stående" is on, D5).

## 4. The parent (PWA)

- **Home Screen › Hurtigkontroller**: a row "Roter skjermen" (`quick_control_rotate`) after Skjermlysstyrke, in the
  existing `section=quick` form (`handlers::devices::update_policy` adds bit 256 with the others; auto-saves, back to
  `#quick-controls`). No sub-line.
- **Advanced › Startskjerm** (`#orientation`, after Android Auto, the same shape; rev 3, Q4): one switch "Alltid stående",
  `POST /devices/{id}/orientation` (`devices::update_orientation`, `update_android_auto`'s twin: 303 to
  `/devices/{id}/advanced#orientation`, the phone nudged, 404 for an unknown device, 500 on a DB error). The (i) says
  what on and off do. Off is the parent's choice: no orange line, no Attention (root CLAUDE.md "Words in the UI").
- **Setup**: with bit 256 on and the grant missing, the setup page's `write_settings` warning shows at Home Screen's
  `#quick-controls` (the feature `rotate`, as `touch`'s). Nothing else on the setup page changes.

## 5. Words (nb / en)

Checked against "Words in the UI": labels of a word or two, no sub-lines, the explanation only behind the (i), the kid
sees two words, and the read-only line once per card.

| Where | nb | en | Key |
|---|---|---|---|
| Kid Settings row | Roter skjermen | Auto-rotate | `kid_settings_rotate` (new) |
| The card's read-only line (once) | Kan ikke endres på denne telefonen ennå. | (as today) | `kid_settings_touch_read_only` (exists) |
| Snarveier name (picker, content description) | Roter skjermen | Auto-rotate | `shortcut_full_rotate` (new); contract `shortcuts.json` |
| PWA Hurtigkontroller row | Roter skjermen | Auto-rotate | `device.home.rotate` (new) |
| PWA Advanced header | Startskjerm | Home screen | `device.advanced.orientation` (new) |
| PWA Advanced switch | Alltid stående | Always upright | `device.advanced.orientation_portrait` (new) |
| PWA Advanced (i) | På: startskjermen står alltid oppreist. Av: den snur seg med telefonen når «Roter skjermen» er på. | On: the home screen always stays upright. Off: it turns with the phone when Auto-rotate is on. | `device.advanced.orientation_info` (new) |

Deleted: `settings_display_rotate_screen` (nb "Roter skjermen", en "Rotate screen") and its key string.

## 6. Policy, contract, migration

- **Migration `0192_home_portrait.sql`** (rev 3: the key says what it covers; 0192 was still free at build time):
  `ALTER TABLE device_policy ADD COLUMN home_portrait INTEGER NOT NULL DEFAULT 1;` and, with Q3's yes,
  `UPDATE device_policy SET quick_controls_mask = quick_controls_mask | 256;`. `DevicePolicy.home_portrait` **without**
  `#[sqlx(default)]` (it would read `false` were the column absent; `lock_front_reads`, `models.rs:238`, has none -
  QA L1). `DEFAULT_QUICK_CONTROLS` gains `QUICK_CONTROL_ROTATE`.
- **Policy**: `launcher_ui.home_portrait` (bool, always sent, never `null`, D8). Launcher DTO
  `LauncherUi.homePortrait: Boolean = true` (missing = on). `policy_json_keys_snapshot`'s `launcher_ui` key list
  (`tests/device_api.rs:530`) and its default (`true`); `tests/launcher_ui.rs`' `launcher_settings` strips the key as
  the lock switches'.
- **The `write_settings` rule, every place** (QA M1): launcher `SetupSteps.kt` (`BIT_ROTATE` in `WRITE_SETTINGS_USED`,
  the step's features `touch`, `clock_format`, `rotate`); server `airplane_mode::write_settings_needed`; server
  `setup_status.rs` - `Inputs::write_settings_used` (256 with 8 and 16), the step table's features (`:256`), `FEATURES`
  (`:580`, `{rotate, home, quick-controls}`) and `feature_on` (`:1585`, `"rotate" => inputs.mask & QUICK_CONTROL_ROTATE
  != 0`).
- **Contracts** (one commit with both sides): `core/shortcuts.json` - the `rotate` item (bit 256, the names) and the
  defaults' tail; `core/setup_steps.json` - the top-level `features` gains `{"key": "rotate", "page": "home",
  "anchor": "quick-controls"}`, `write_settings`' `features` gains `rotate`, and a rule row "mask 256 alone:
  write_settings applies". No new contract file, no README row.
- **min_server** (design 140): the launcher RC names the server release that serves the key; the server ships first.

## 7. Android 14-17

- **The writes [aosp].** `ACCELEROMETER_ROTATION` and `USER_ROTATION` are in `Settings.System.PUBLIC_SETTINGS` and
  writable by an app with the WRITE_SETTINGS app-op from API 23 on; nothing in 14-17's behaviour changes touches them.
  Checked on 14 and 16 by E3. **17 isn't run**: the rule for this round's emulator gate is rows on 14 and 16 only
  (the lowest supported version and the Jelly Star's), and the code uses no API or behaviour that is new in 17. Foldables' per-posture lock
  (`Settings.Secure` device-state rotation lock) can override the global key on a foldable - no Vibb target; residue.
- **Android 16's large screens [docs].** Vibb One targets 36, so on displays with smallest width >= 600dp Android 16+
  ignores `portrait`/`landscape` and their variants from the manifest and `setRequestedOrientation`. `nosensor` is not
  on that list; where a large display ignores orientation requests altogether, D5's request is a no-op (not
  letterboxed, not locked). A phone (the Jelly Star, every emulator image we run) is far below 600dp: unaffected. No
  opt-out property (`PROPERTY_COMPAT_ALLOW_RESTRICTED_RESIZABILITY` goes away at target 37 anyway).
- **Lock task.** No lock-task feature governs rotation; the kiosk only takes Quick Settings away (§1).
  `setRequestedOrientation` of a locked task's activity works as outside it [assumed; E1 runs in the kiosk].
- **No API above 34** is used: no `SDK_INT` gate.

## 8. Files

**Launcher** (M-):
- `ui/UIObject.kt` - the old read gone, no request; `ui/HomeActivity.kt` - `applyOrientation` at create, start and
  on the cached policy, the grid sized again in `onConfigurationChanged` (rev 3).
- `ui/HomeOrientation.kt` (new, pure), `server/AutoRotate.kt` (new, pure), `server/QuickControls.kt`
  (`QuickControlFeature.ROTATE`, `autoRotateState`, `autoRotateUri`, `setAutoRotate`), `server/dto/PolicyResponse.kt`
  (`homePortrait`).
- `ui/kidsettings/KidSettingsModel.kt` (`Rows.rotate`), `KidSettingsActivity.kt` (render, write, observer, the one
  read-only line), `res/layout/activity_kid_settings.xml` (the row; the two read-only lines become one at the card's
  foot).
- `shortcuts/ShortcutsModel.kt` (the key, defaults, item, candidate), `ShortcutsRuntime.kt` (platform read, observer,
  the tap), `res/drawable/shortcut_glyph_rotate.xml`, `scripts/material-symbols.sh`.
- `setup/SetupSteps.kt` (`BIT_ROTATE` in `WRITE_SETTINGS_USED`, `features`).
- `AndroidManifest.xml`: `nosensor` on `InCallActivity`, `BootCoverActivity`, `PortalWindowActivity`,
  `PlayLinkBlockedActivity` (rev 3: no `configChanges` change).
- The old switch out: `res/xml/preferences.xml`, `res/values*/strings.xml`, `res/values/donottranslate.xml`,
  `preferences/LauncherPreferences$Config.java`.

**Server** (S): `migrations/0192_home_portrait.sql`; `models.rs` (`DevicePolicy.home_portrait`, `LauncherUi.home_portrait`);
`handlers/device_api.rs` (serve it); `handlers/devices.rs` (`QUICK_CONTROL_ROTATE`, default, the form's bit,
`update_orientation`); `main.rs` (the route); `handlers/device_pages.rs` + `templates/device_advanced.html`
(`#orientation`) + `templates/device_home.html` (the row); `shortcuts.rs` (`ITEMS`); `airplane_mode.rs`
(`write_settings_needed`); `setup_status.rs` (`write_settings_used`, the step's features, `FEATURES`, `feature_on`);
`src/i18n/{en,nb}.json`.

**Contracts**: `core/shortcuts.json`, `core/setup_steps.json`.

**Docs**: `docs/notes/launcher/kid-settings.md` (a section; Snarveier's item list; the shared read-only line in the
touch and picks sections), `docs/notes/server/pwa.md` (Advanced), `docs/notes/server/data-model.md` (0192),
`docs/notes/server/device-api.md` (`launcher_ui.home_portrait`), `docs/notes/server/setup-status.md` (the feature).

## 9. Tests and emulator rows

**Unit (lean):**
- Server: `policy_json_keys_snapshot` (the key, default `true`); a POST to `/orientation` off then on lands at
  `#orientation` (`assert_lands`) and the policy follows; the Home Screen form sets and clears bit 256 and keeps bit 32;
  a new device's mask has 256; `write_settings_needed` with 256 alone; the setup page with mask 256 alone (no touch,
  no sound, clock "system") and the grant missing shows the `write_settings` warning at Home Screen's
  `#quick-controls` (QA M1); the redirect table, `i18n::tests` and `nb_pages_have_no_english` cover the rest as they
  stand.
- Launcher: `PolicyResponseCompatTest` (`home_portrait` true, false, missing = true, through the cache round trip);
  `HomeOrientationTest` (Ok on/off, no `launcher_ui`, Absent, Corrupt; and the manifest test below); `KidSettingsModelTest` (bit 256 alone is a
  card); `AutoRotateTest` (1, 0, missing, unreadable; writable or not) and a source scan that only
  `QuickControls.setAutoRotate` writes `ACCELEROMETER_ROTATION`/`USER_ROTATION` (as `TouchFeedbackTest`); `ShortcutsTest`
  (offered with the bit, dimmed without the app-op, last in the defaults, a candidate); a manifest test (as
  `PinLockManifestTest`) that the four D6 screens are `nosensor`; the contract tests pick up `shortcuts.json` and
  `setup_steps.json` (`SetupStepsTest`'s feature union included).

**Emulator** (Android 14 and 16 only; the owner's OK first, timeboxed, the gate recipe; jelly36 for screenshots):
- **E1 - default upright.** Enrolled, kiosk on, both switches on: rotate the emulator - Home stays upright;
  Innstillinger, Meldinger, Telefonbok and an allowed app turn. A received picture turns.
- **E2 - live.** With Home in front turned sideways, the PWA's switch off: Home turns within a sync, no restart, its
  tiles sized for the wide screen; on again: Home upright at once, and the contacts row re-fits after turning back. A one-pixel window (Lysstyrke's sheet) over a
  sideways app doesn't turn it.
- **E3 - the kid's switch.** Off: `settings get system accelerometer_rotation` = 0 and `user_rotation` = 0, other apps
  upright; on: 1. `adb shell settings put system accelerometer_rotation 1` while Kid Settings is shown: the switch
  follows; the Snarveier cell too.
- **E4 - without the app-op** (`appops set <pkg> WRITE_SETTINGS deny`): the rotate, touch and pick rows at 50 % with
  the card's one line under them (once); the cell dimmed, a tap does nothing.
- **E5 - from sideways.** An app in landscape with auto-rotate locked sideways through Android's rotate button, then
  Home: Home comes upright (D5's [aosp]).
- **E6 - the call screen** (QA L6). Auto-rotate on, an allowed app held sideways, an incoming call: the call screen is
  upright; after the call the app is as it was.

## 10. Questions to the owner (answered 2026-12-14)

Answered: **Q1 (b)** Home only ("nei jeg tenker egentlgi bare på hjem-skjermen? resten er bra"); **Q2 (a)** the
picture follows the kid's switch; **Q3 (a)** on by default, the migration's cost accepted; **Q4** Advanced ›
"Startskjerm" with "Alltid stående", the explanation behind the (i) only; **Q5 (a)** greyed under the card's one line.
The questions as asked:

- **Q1 - Which screens are "Alltid stående"?** Recommended: all of Vibb One's own screens (Home, app list,
  Innstillinger, Meldinger, Kalender, Telefonbok, the time-rule screen, the parent's Settings) - your "ex launcher" -
  plus the call screen, the boot cover, the Wi-Fi sign-in window and the Play note always upright. Alternative: Home
  alone (the other pages then follow the kid's switch).
- **Q2 - A received picture.** Recommended: Meldinger's full-screen picture always follows the kid's switch (a wide
  photo is bigger turned). Alternative: upright like the rest.
- **Q3 - The kid's switch on by default?** Recommended: yes - bit 256 in a new phone's mask and turned on for every
  existing phone by the migration (as Snarveier's 0148). Taken, with its cost: **The cost** (QA L2): a phone where you turned Sound off (and
  have no touch row and no clock format) gets "Endre systeminnstillinger" as a new step left in its setup until the
  grant is given; on a phone with Sound on (the default) nothing new. Alternative: off until you turn it on per phone
  (no new step anywhere).
- **Q4 - The PWA words and place.** Recommended: Advanced › "Skjermretning" with the switch "Alltid stående" (what
  you asked for; your working title "Startskjerm stående" would say less than it does, since it covers all of Vibb
  One). Alternative: the switch on Home Screen beside the kid's "Roter skjermen".
- **Q5 - Without "Endre systeminnstillinger".** Recommended: the row greyed, under the card's one line "Kan ikke
  endres på denne telefonen ennå.", the Snarveier button dimmed. Alternative: no row and no button until the grant is
  there (fewer words for the kid, but the switch you turned on is then just missing).

## 11. Not chosen

- Rev 2's scope, every Vibb screen upright (Q1): the owner wants Home alone; the rest is the kid's.
- `SCREEN_ORIENTATION_PORTRAIT` (D5): ignored on large screens on 16+, letterboxed on 14-15, and the same as `NOSENSOR`
  on every phone Vibb targets.
- The PWA's switch for the four screens outside `UIObject` (D6): two can't read the policy before the first unlock,
  one runs in a process without it, and all four are brief.
- A Device Owner write of the rotation: no such API (`setSystemSetting`'s allow-list).
- Reporting the phone's auto-rotate state to the PWA (D10).
- Rotation rules for other apps (a per-app orientation): Android gives an app no way to set another's.

## 12. Design QA of rev 1 (2026-12-14, on b3915b51b: 0H 3M 7L, all taken)

| # | Finding | Taken |
|---|---|---|
| M1 | The `write_settings` rule has a third home, the server's `setup_status.rs` (`write_settings_used`, the step's features, `FEATURES`, `feature_on`), and the contract's top-level `features` must list the new feature | §1, D2, §4, §6 and §8 name every place; feature `rotate` (home, `quick-controls`); a server test for mask 256 alone (§9) |
| M2 | `PortalWindowActivity`, `BootCoverActivity`, `PlayLinkBlockedActivity` are Vibb screens outside `UIObject` | §1 lists them; D6: all three and `InCallActivity` `nosensor` in the manifest, always, with why; a manifest test |
| M3 | The read-only line would show three times in one card | D3: one shared line per card at its foot; the rows go 50 % without their own; §5, §8, E4 |
| L1 | `#[sqlx(default)]` on `vibb_portrait` would read false | §6: none, as `lock_front_reads` |
| L2 | Q3's migration adds a setup step on a phone with Sound off | §10 Q3 says the cost |
| L3 | The receiver only does `goAsync()`; the tap is `ShortcutsRuntime.tap`; the content description has ", på/av"; `rotate` nullable | §3.2 corrected; the existing description rule; non-null `AutoRotateRow` |
| L4 | `SharedPreferences` holds listeners weakly | D7: a field, onStart/onStop, as `SubPageGuard` |
| L5 | `null` would fail the whole decode | D8 and §6: always sent, never `null`; the compat test's three cases |
| L6 | No row for the call screen; `LockActivity`/`LegalInfoActivity` recreate on a turn | E6 added; both gain `orientation|screenSize` (D7, E2); §7 says why 17 isn't run |
| L7 | On Android 16+ large displays NOSENSOR is a no-op | D5 and §7, one sentence each |

## 13. Revision 3: the owner's answers and the build (2026-12-14)

- **Home only (Q1).** D5-D8, §0, §3.3, §4, §5, §6 and §8 now say Home. The live rule moved from `UIObjectActivity` to
  `HomeActivity`, whose pref listener on the cached policy already existed (D7 is simpler: no new listener). The key is
  `launcher_ui.home_portrait`, the column `home_portrait`, the migration `0192_home_portrait.sql` (rev 2's
  `vibb_portrait` would have named a wider scope than it has); the pure function `homeOrientation` without rev 2's
  `followsRule`.
- **Does anything depend on Home being upright?** No [code]. Until now every Vibb screen, Home included, turned with
  the phone (the old switch's default was on), so the app list (`ui/list/`), the setup flow, Koble til and the parent's
  Settings already ran turned; the setup QR scanner locks its own orientation (`setOrientationLocked(true)`); the
  time-rule screen's clock already handles landscape (`LockClockFace`). One gap found: Home turns in place
  (`configChanges`) but sized its grid only at render, so a turned Home kept portrait-sized tiles - with the switch off
  this is now a parent's choice, so `onConfigurationChanged` lays Home out again on a width change - the grid, and the
  contacts row once more after the next layout, when the root has its new width (code QA M1; E2 checks it). Home's
  `configChanges` also takes `smallestScreenSize|screenLayout` (code QA L1).
- **Rev 2's `configChanges` for `LockActivity`/`LegalInfoActivity` (QA L6) dropped**: it was for the switch off over
  screens the switch no longer covers; they turn and recreate as before.
- **§3.1's place**: the row sits right before Lysstyrke, not after (Lysstyrke is the card's last row; the shared line
  is the card's foot).
- **PWA words (Q4)**: heading "Startskjerm" / "Home screen", switch "Alltid stående" / "Always upright".
- **Lint**: the four `nosensor` entries draw lint's `DiscouragedApi` *warning* ("fixed screen orientations will be
  ignored ... from Android 16"), as `PinLockActivity`'s `portrait` already does. Android 16 ignores orientation
  requests only on displays of smallest width >= 600dp (D5, §7), where the request is a no-op; on a phone it holds.
  A warning, not an error: `lintDebug` passes, nothing suppressed.
