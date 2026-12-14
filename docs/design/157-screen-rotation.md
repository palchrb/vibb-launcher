# Design 157: Screen rotation - the kid's switch, Vibb One upright from the PWA

Status: design note, revision 1, 2026-12-14, branch `design-rotation`, read against `main` 021549546. Not built.
PLAN's inbox item "Screen rotation: the kid's switch, Home locked portrait from the PWA", approved by the owner
2026-12-14: "Per nå virker det som home screen roterer når telefonen gjør det; burde vi tilatte å slå av det? gir ikke
nødvcendigvis mening på en liten telefon" ... "legg til den knappen for barnet, men kanskje vi i pwa under advanced kan
låse bare home screen, slik at barnet fortsatt kan stille på å låse skjermen eller ikke, basert på alle andre funksjoner
ex launcher? ... dette bør også kunne legges i den toolbaren".

Marks: **[code]** this repo at 021549546; **[docs]** developer.android.com (Android 16's behaviour changes, read
2026-12-14); **[aosp]** AOSP from memory, not re-read; **[assumed]** not checked. Each [aosp]/[assumed] that matters is
an emulator row in §9.

## 0. Verdict

Buildable as sketched, with three corrections from the code (§1): the old switch is a parent-only setting behind the
PIN, not the kid's; it already uses `NOSENSOR`, not `PORTRAIT`; and the music app is already portrait in its manifest.
Three parts, one round, one migration:

1. **The kid's "Roter skjermen"** on Kid Settings = Android's own auto-rotate for the whole phone
   (`Settings.System.ACCELEROMETER_ROTATION`), behind a new quick-control bit **256** the parent sets on Home Screen's
   Hurtigkontroller. Writable with the "Modify system settings" app-op the setup already asks for; without it the row
   is the touch row's read-only state.
2. **The same switch in Snarveier** (`rotate`, bit 256), the tenth item, last in the default order.
3. **Advanced › Skjermretning › "Alltid stående"** (on by default): Vibb One's own screens keep the phone's natural
   orientation (`SCREEN_ORIENTATION_NOSENSOR`) whatever the kid picks; off, they follow the kid's switch. The policy's
   `launcher_ui.vibb_portrait`, applied live. The parent-only "Roter skjermen" in the PIN-gated Settings goes.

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
  Not: `InCallActivity` (`AppCompatActivity`, direct-boot-aware), `PinLockActivity` (portrait in the manifest, legacy -
  phase D removes it), and the translucent or one-pixel windows (`BrightnessSheetActivity`,
  `ShortcutAirplaneActivity`, `LinkGateActivity`, `MapLinkActivity`, the trampolines).
- **Home handles rotation in place [code].** `HomeActivity` and most kid pages declare
  `configChanges="orientation|screenSize|uiMode"`, so a live orientation change reflows without a recreate.
- **The music app [code]** has `android:screenOrientation="portrait"` on its one activity
  (`music/app/src/main/AndroidManifest.xml:56`): it never follows the kid's switch. Out of scope; unchanged.
- **The precedent for a `Settings.System` switch [code]:** the touch row (bit 16, `server/TouchFeedback.kt`,
  `QuickControls.setTouchSounds`): writable only with `Settings.System.canWrite`; without it the phone's state at 50 %
  with "Kan ikke endres på denne telefonen ennå." A device owner can't grant itself the app-op, and
  `DevicePolicyManager.setSystemSetting` takes only brightness and the screen timeout (`QuickControls.kt:252`,
  `ScreenTimeout.kt:53`) - not rotation.
- **The setup step [code]:** `write_settings` applies when bit 16 or bit 8 (Sound, in every new phone's default mask) is
  set or a clock format is chosen (`SetupSteps.kt` `WRITE_SETTINGS_USED`, the server's
  `airplane_mode::write_settings_needed`). So a default phone already needs the grant; bit 256 adds no new step in
  practice.
- **Lock task [docs].** `LOCK_TASK_FEATURE_NOTIFICATIONS` gives the shade but "the Quick Settings panel remains
  disabled": in the kiosk the kid can't reach Android's Auto-rotate tile - hence Vibb's own switch. In a pause the tile
  is reachable; §3.3 follows whoever changes it.

## 2. Decisions

- **D1 - The kid's switch is Android's auto-rotate, nothing of Vibb's.** On: `ACCELEROMETER_ROTATION = 1`. Off:
  `USER_ROTATION = ROTATION_0` first, then `ACCELEROMETER_ROTATION = 0`, so the lock lands on the natural (upright)
  orientation even when the phone is held sideways (the owner: "låse skjerm format på stående vs tillate rotering").
  Both are public `Settings.System` keys, written with the app-op [aosp]. Not a restriction: a pause, the override and
  the bit going off change nothing; the setting stays as the kid left it.
- **D2 - A new bit, 256 (`QuickControlFeature.ROTATE`, `QUICK_CONTROL_ROTATE`).** The parent's row on Home Screen ›
  Hurtigkontroller, beside Lysstyrke, as every other kid switch. In a new phone's default mask and set on every existing
  phone by the migration (Q3). `write_settings` applies with it too (both sides and the contract).
- **D3 - Without the app-op: the touch row's rule.** The switch shows the phone's state at 50 %, not clickable, with the
  existing "Kan ikke endres på denne telefonen ennå." (no new string). The Snarveier item is dimmed (a tap does nothing,
  as every dimmed item). The parent's fix is the setup step already in the list. No fallback path: there is none to
  take (§1).
- **D4 - The kid's switch follows outside changes.** Kid Settings re-reads on every resume and watches
  `Settings.System.getUriFor(ACCELEROMETER_ROTATION)` with a `ContentObserver` while started; `ShortcutsRuntime` adds the
  same observer to its process-wide signals (`requestRefresh`). A change from Android's tile in a pause, adb or
  anything else shows within a second.
- **D5 - The PWA's switch: Vibb One's own screens upright, by `NOSENSOR`.** On (the default): every `UIObjectActivity`
  requests `SCREEN_ORIENTATION_NOSENSOR`; off: `SCREEN_ORIENTATION_UNSPECIFIED`, so they follow the kid's switch.
  `NOSENSOR` and not `PORTRAIT`, because:
  - on a phone with natural portrait (the Jelly Star, every phone Vibb targets) both give the same upright screen, and
    `NOSENSOR` also ignores a rotation the kid locked sideways through Android's rotate button [aosp:
    `DisplayRotation.rotationForOrientation` applies neither the sensor nor the user rotation to it and returns
    `ROTATION_0`];
  - it is not a fixed orientation, so on a large screen on 14-15 it is never letterboxed, and it is **not** on Android
    16's list of ignored values (portrait, landscape and their variants) [docs] - one behaviour on 14-17;
  - it is what the old switch already used: no new platform path.
  On a tablet with natural landscape it keeps landscape; "stående" is then not literal. Tablets aren't a Vibb target.
- **D6 - Scope (Q1, Q2).** The rule covers every `UIObjectActivity` (§1's list) except `PictureActivity`, a received
  picture shown full-screen, which always follows the kid's switch (a landscape photo is bigger turned).
  `InCallActivity` gets `android:screenOrientation="nosensor"` in its manifest entry, always - it runs before the first
  unlock, where the cached policy (CE storage) can't be read, and a call is held upright [aosp: AOSP Dialer's in-call
  screen is `nosensor` too]. `PinLockActivity` stays `portrait` until phase D removes it. The translucent and one-pixel
  windows never request an orientation (a translucent window's request would turn the app under it); they are not
  `UIObjectActivity` and are not touched.
- **D7 - Live.** `UIObjectActivity` applies the rule in `onCreate` (as today) and in `onStart`, and while started it
  listens to the cached policy's pref key (`kidModePolicy`, the trigger `SubPageGuard` uses) and calls
  `setRequestedOrientation` when the answer changes. A started screen turns at once; a stopped one at its next start.
  No recreate: Home and the kid pages handle the configuration change in place; the others recreate as they do on a
  rotation today.
- **D8 - Fail direction.** The rule is cosmetic: no accepted policy, an unreadable cache, or a policy without the key
  reads as **on** (upright), the default. Pure `vibbOrientation(cached: CachedPolicy, followsRule: Boolean)`
  (`ui/VibbOrientation.kt`) returns `NATURAL` or `FOLLOW`; only the activity maps it to `ActivityInfo` constants.
- **D9 - The old switch goes (no backwards compatibility, root CLAUDE.md).** The `SwitchPreference`, its key and two
  strings, the `display` preference group, and `UIObject`'s read. A phone's stored `display.rotate_screen` value is
  left as an orphan key; nothing reads it.
- **D10 - No report field.** The PWA doesn't show the phone's auto-rotate state: it is the kid's, and nothing is wrong
  either way.

## 3. The kid

### 3.1 Kid Settings

A switch row "Roter skjermen" in the card "Tilkobling, skjerm og lyd", right after Lysstyrke (the screen's row), with
bit 256. `ControlsSection.Rows` gains `rotate`; mask 256 alone is a card, as each bit. Pure `server/AutoRotate.kt`:
`autoRotateRow(accelerometer: Int?, writable: Boolean?): AutoRotateRow` - `on` = the setting is 1 (missing or unreadable
reads 0, Android's own default for the key [aosp]), `writable` = `canWrite == true`. Rendered as the touch row: while a
write runs the switch keeps what was tapped; after it the row is read back, so a refused write flips back.

**Writes** only in `QuickControls.setAutoRotate(context, on): Boolean` (`suspend`, `Dispatchers.IO`, a `Mutex`;
`putInt` caught for `SecurityException`/`IllegalArgumentException`), the D1 order. Called from Kid Settings and from
`ShortcutsReceiver`. Never on the PIN lock or the time-rule screen (Kid Settings isn't reachable under a rule).

### 3.2 Snarveier

`ShortcutKey.ROTATE("rotate", QuickControlFeature.ROTATE)`, appended last to `SHORTCUT_DEFAULTS` (so no panel of
today changes: the first four offered still show). `ShortcutsPlatform.rotate: Pair<Boolean, Boolean>?` (on, writable;
`null` never - every phone has the setting). Offered with the bit; `on` the peach disc; `usable` = writable. A tap is a
broadcast like Wi-Fi's (no window): `ShortcutsReceiver` runs `shortcutTapAllowed`, then `setAutoRotate(!on)`; the
observer (D4) refreshes the cell. Candidate in the picker with the bit. Glyph: Material Symbols `screen_rotation`
(`shortcut_glyph_rotate`, pinned in `scripts/material-symbols.sh`); the content description is the name alone.

### 3.3 What happens where

| PWA "Alltid stående" | Kid's "Roter skjermen" | Vibb One's screens | Other apps |
|---|---|---|---|
| On (default) | On | upright | turn with the phone |
| On | Off | upright | upright (natural) |
| Off | On | turn with the phone | turn with the phone |
| Off | Off | upright | upright |

An app that asks for landscape itself (a video in full screen) gets it in every row - Android's rule, not ours.
With auto-rotate off, Android's own rotate button in the navigation bar can still turn the app in front once [aosp];
that is the kid's choice and no escape (Vibb's screens ignore it, D5).

## 4. The parent (PWA)

- **Home Screen › Hurtigkontroller**: a row "Roter skjermen" (`quick_control_rotate`) after Skjermlysstyrke, in the
  existing `section=quick` form (`handlers::devices::update_policy` adds bit 256 with the others; auto-saves, back to
  `#quick-controls`). No sub-line.
- **Advanced › Skjermretning** (`#orientation`, after Android Auto, the same shape): one switch "Alltid stående",
  `POST /devices/{id}/orientation` (`devices::update_orientation`, `update_android_auto`'s twin: 303 to
  `/devices/{id}/advanced#orientation`, the phone nudged, 404 for an unknown device, 500 on a DB error). The (i) says
  what on and off do. Off is the parent's choice: no orange line, no Attention (root CLAUDE.md "Words in the UI").
- **Setup**: `write_settings_needed` gains bit 256; nothing else on the setup page changes.

## 5. Words (nb / en)

Checked against "Words in the UI": labels of a word or two, no sub-lines, the explanation only behind the (i), the kid
sees two words.

| Where | nb | en | Key |
|---|---|---|---|
| Kid Settings row | Roter skjermen | Auto-rotate | `kid_settings_rotate` (new) |
| Without the app-op | Kan ikke endres på denne telefonen ennå. | (as today) | `kid_settings_touch_read_only` (exists) |
| Snarveier name (picker, content description) | Roter skjermen | Auto-rotate | `shortcut_full_rotate` (new); contract `shortcuts.json` |
| PWA Hurtigkontroller row | Roter skjermen | Auto-rotate | `device.home.rotate` (new) |
| PWA Advanced header | Skjermretning | Orientation | `device.advanced.orientation` (new) |
| PWA Advanced switch | Alltid stående | Always portrait | `device.advanced.orientation_portrait` (new) |
| PWA Advanced (i) | På: Vibb One står alltid oppreist. Av: Vibb One snur seg med telefonen når «Roter skjermen» er på. | On: Vibb One always stays upright. Off: Vibb One turns with the phone when Auto-rotate is on. | `device.advanced.orientation_info` (new) |

Deleted: `settings_display_rotate_screen` (nb "Roter skjermen", en "Rotate screen") and its key string.

## 6. Policy, contract, migration

- **Migration `0192_vibb_portrait.sql`** (the next free number at build time; 0192 today):
  `ALTER TABLE device_policy ADD COLUMN vibb_portrait INTEGER NOT NULL DEFAULT 1;` and, with Q3's yes,
  `UPDATE device_policy SET quick_controls_mask = quick_controls_mask | 256;`. `DevicePolicy.vibb_portrait`
  (`#[sqlx(default)]`), `DEFAULT_QUICK_CONTROLS` gains `QUICK_CONTROL_ROTATE`.
- **Policy**: `launcher_ui.vibb_portrait` (bool, always sent). Launcher DTO `LauncherUi.vibbPortrait: Boolean = true`
  (missing = on, D8). `policy_json_keys_snapshot`'s `launcher_ui` key list (`tests/device_api.rs:530`) and its default
  (`true`); `tests/launcher_ui.rs`' `launcher_settings` strips the key as the lock switches'.
- **Contracts** (one commit with both sides): `core/shortcuts.json` - the `rotate` item (bit 256, the names) and the
  defaults' tail; `core/setup_steps.json` - `write_settings`' `features` gains `rotate`, and a rule row "mask 256 alone:
  write_settings applies". No new contract file, no README row.
- **min_server** (design 140): the launcher RC names the server release that serves the key; the server ships first.

## 7. Android 14-17

- **The writes [aosp].** `ACCELEROMETER_ROTATION` and `USER_ROTATION` are in `Settings.System.PUBLIC_SETTINGS` and
  writable by an app with the WRITE_SETTINGS app-op from API 23 on; nothing in 14-17's behaviour changes touches them.
  Checked on 14 and 16 by E3 (17 isn't run). Foldables' per-posture lock (`Settings.Secure` device-state rotation lock)
  can override the global key on a foldable - no Vibb target; residue.
- **Android 16's large screens [docs].** Vibb One targets 36, so on displays with smallest width >= 600dp Android 16+
  ignores `portrait`/`landscape` and their variants from the manifest and `setRequestedOrientation`. `nosensor` is not
  on that list, so D5's rule holds there too; `InCallActivity`'s `nosensor` likewise. A phone (the Jelly Star, every
  emulator image we run) is far below 600dp: unaffected. No opt-out property (`PROPERTY_COMPAT_ALLOW_RESTRICTED_RESIZABILITY`
  goes away at target 37 anyway).
- **Lock task.** No lock-task feature governs rotation; the kiosk only takes Quick Settings away (§1). `setRequestedOrientation`
  of a locked task's activity works as outside it [assumed; E1 runs in the kiosk].
- **No API above 34** is used: no `SDK_INT` gate.

## 8. Files

**Launcher** (M-):
- `ui/UIObject.kt` - the rule in `onCreate`/`onStart`, the pref listener while started, `open val followsVibbPortrait`
  (false in `PictureActivity`); the old read gone.
- `ui/VibbOrientation.kt` (new, pure), `server/AutoRotate.kt` (new, pure), `server/QuickControls.kt`
  (`QuickControlFeature.ROTATE`, `setAutoRotate`), `server/dto/PolicyResponse.kt` (`vibbPortrait`).
- `ui/kidsettings/KidSettingsModel.kt` (`Rows.rotate`), `KidSettingsActivity.kt` (render, write, observer),
  `res/layout/activity_kid_settings.xml` (the row).
- `shortcuts/ShortcutsModel.kt` (the key, defaults, item, candidate), `ShortcutsRuntime.kt` (platform read, observer),
  `ShortcutsReceiver` (the tap), `res/drawable/shortcut_glyph_rotate.xml`, `scripts/material-symbols.sh`.
- `setup/SetupSteps.kt` (`BIT_ROTATE` in `WRITE_SETTINGS_USED`, `features`).
- `AndroidManifest.xml` (`InCallActivity` `nosensor`); `res/xml/preferences.xml`, `res/values*/strings.xml`,
  `res/values/donottranslate.xml`, `preferences/LauncherPreferences$Config.java` (the old switch out).

**Server** (S): `migrations/0192_vibb_portrait.sql`; `models.rs` (`DevicePolicy.vibb_portrait`, `LauncherUi.vibb_portrait`);
`handlers/device_api.rs` (serve it); `handlers/devices.rs` (`QUICK_CONTROL_ROTATE`, default, the form's bit,
`update_orientation`); `main.rs` (the route); `handlers/device_pages.rs` + `templates/device_advanced.html`
(`#orientation`) + `templates/device_home.html` (the row); `shortcuts.rs` (`ITEMS`); `airplane_mode.rs`
(`write_settings_needed`); `src/i18n/{en,nb}.json`.

**Contracts**: `core/shortcuts.json`, `core/setup_steps.json`.

**Docs**: `docs/notes/launcher/kid-settings.md` (a section; Snarveier's item list), `docs/notes/server/pwa.md`
(Advanced), `docs/notes/server/data-model.md` (0192), `docs/notes/server/device-api.md` (`launcher_ui.vibb_portrait`).

## 9. Tests and emulator rows

**Unit (lean):**
- Server: `policy_json_keys_snapshot` (the key, default `true`); a POST to `/orientation` off then on lands at
  `#orientation` (`assert_lands`) and the policy follows; the Home Screen form sets and clears bit 256 and keeps bit 32;
  a new device's mask has 256; `write_settings_needed` with 256 alone; the redirect table, `i18n::tests` and
  `nb_pages_have_no_english` cover the rest as they stand.
- Launcher: `PolicyResponseCompatTest` (`vibb_portrait` true, false, missing = true, through the cache round trip);
  `VibbOrientationTest` (Ok on/off, Absent, Corrupt, `followsRule = false`); `KidSettingsModelTest` (bit 256 alone is a
  card); `AutoRotateTest` (1, 0, missing, unreadable; writable or not) and a source scan that only
  `QuickControls.setAutoRotate` writes `ACCELEROMETER_ROTATION`/`USER_ROTATION` (as `TouchFeedbackTest`); `ShortcutsTest`
  (offered with the bit, dimmed without the app-op, last in the defaults, a candidate); the contract tests pick up
  `shortcuts.json` and `setup_steps.json`.

**Emulator** (Android 14 and 16 only; the owner's OK first, timeboxed, the gate recipe; jelly36 for screenshots):
- **E1 - default upright.** Enrolled, kiosk on, both switches on: rotate the emulator - Home, Innstillinger, Meldinger,
  Telefonbok stay upright; an allowed app turns. A received picture turns.
- **E2 - live.** With Home in front turned sideways, the PWA's switch off: Home turns within a sync, no restart; on
  again: Home upright at once. A one-pixel window (Lysstyrke's sheet) over a sideways app doesn't turn it.
- **E3 - the kid's switch.** Off: `settings get system accelerometer_rotation` = 0 and `user_rotation` = 0, other apps
  upright; on: 1. `adb shell settings put system accelerometer_rotation 1` while Kid Settings is shown: the switch
  follows; the Snarveier cell too.
- **E4 - without the app-op** (`appops set <pkg> WRITE_SETTINGS deny`): the row at 50 % with the line, the cell
  dimmed, a tap does nothing.
- **E5 - from sideways.** An app in landscape with auto-rotate locked sideways through Android's rotate button, then
  Home: Home comes upright (D5's [aosp]).

## 10. Questions to the owner

- **Q1 - Which screens are "Alltid stående"?** Recommended: all of Vibb One's own screens (Home, app list,
  Innstillinger, Meldinger, Kalender, Telefonbok, the time-rule screen, the parent's Settings) - your "ex launcher" -
  plus the call screen always upright. Alternative: Home alone (the other pages then follow the kid's switch).
- **Q2 - A received picture.** Recommended: Meldinger's full-screen picture always follows the kid's switch (a wide
  photo is bigger turned). Alternative: upright like the rest.
- **Q3 - The kid's switch on by default?** Recommended: yes - bit 256 in a new phone's mask and turned on for every
  existing phone by the migration (as Snarveier's 0148). The grant it needs is already a step on every phone with
  Sound on. Alternative: off until you turn it on per phone.
- **Q4 - The PWA words and place.** Recommended: Advanced › "Skjermretning" with the switch "Alltid stående" (what
  you asked for; your working title "Startskjerm stående" would say less than it does, since it covers all of Vibb
  One). Alternative: the switch on Home Screen beside the kid's "Roter skjermen".
- **Q5 - Without "Endre systeminnstillinger".** Recommended: the touch row's rule - the kid sees the switch greyed with
  "Kan ikke endres på denne telefonen ennå.", the Snarveier button dimmed. Alternative: no row and no button until the
  grant is there (fewer words for the kid, but the switch the parent turned on is then just missing).

## 11. Not chosen

- `SCREEN_ORIENTATION_PORTRAIT` (D5): ignored on large screens on 16+, letterboxed on 14-15, and the same as `NOSENSOR`
  on every phone Vibb targets.
- A Device Owner write of the rotation: no such API (`setSystemSetting`'s allow-list).
- Reporting the phone's auto-rotate state to the PWA (D10).
- Rotation rules for other apps (a per-app orientation): Android gives an app no way to set another's.
