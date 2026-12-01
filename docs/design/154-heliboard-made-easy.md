# 154 - HeliBoard made easy

Status: design rev 1, 2026-12-01 (PLAN 7c, queue item (5) of 2026-11-22). Launcher + server + contract, no migration,
no policy key. Not in the QR setup. Stands on HeliBoard's source (tag `v4.2` = F-Droid's suggested 4201, and
`v4.3-beta2` = HEAD `106386356`, read 2026-12-01), AOSP's `frameworks/base` on `android14-release` (`6e47c7075b91`),
`android15-release` (`cc8bb19595c6`), `android16-release` (`99b01a65cc4c`) and `android17-release` (`94b4c163b7df`),
and Codeberg `Helium314/aosp-dictionaries` at `5fc377b7d1bd`. No emulator run yet: step 0 (§9) comes before the build.

## 0. The owner's choices (visible costs first)

**Q1 - HeliBoard the only keyboard, or beside the phone's own?**
- **(a) Only HeliBoard (recommended).** While HeliBoard is the keyboard, Vibb hides the phone's other keyboards
  (Gboard on the Jelly Star). Costs you see: no voice typing (Gboard's mic), no Gboard extras (GIFs, translate,
  stickers), no swipe (Q2); the keyboard switcher has nothing to switch to. Nothing typed reaches Google - also not
  through Gboard's spell checker, which reads text fields even while another keyboard types (§2.6). If HeliBoard goes
  (unticked, removed, wrong key) the phone's keyboard comes back by itself; in a pause the others are unhidden (the
  standing rule) but come back switched off - the parent switches one on in Android's Settings if needed.
- **(b) Beside the phone's own.** HeliBoard is the default, Gboard stays; the kid can switch with the switcher, and
  Vibb sets HeliBoard back at the next apply (minutes). Cost: whatever the kid types after a switch goes through
  Gboard, and Gboard's spell checker may keep reading text fields. Also less robust: HeliBoard is only "enabled" in
  Android's list at the next reboot (§2.1), so until then the switcher can't switch back to it.

**Q2 - Swipe (glide typing)?**
- **(a) Not now (recommended).** No open library exists that HeliBoard can load (§2.5). The NLnet-funded open
  library is being built by HeliBoard's own author (data gathering ends 2027-01-01); when it ships in HeliBoard, swipe
  comes with a HeliBoard update and no Vibb work.
- **(b) Google's closed library by hand.** The parent copies `libjni_latinime.so` (from a GApps package) onto the
  phone and loads it in HeliBoard › Gesture typing in a pause. Vibb never serves it (Google's licence doesn't allow
  it) and can't check it beyond HeliBoard's own checksum. Cost: closed code inside the process that sees every
  keystroke (it has no network: HeliBoard has no INTERNET permission), and a by-hand step per phone.

**Q3 - May the kid open HeliBoard's own settings?**
- **(a) Yes (recommended).** HeliBoard is allowed (Tillatt), so lock task lets the keyboard's own settings key open
  them: theme, layout, languages, sounds, clipboard. All local - no network, no account. The kid can also remove a
  language or the dictionary; the parent fixes it in the flow. Off Home by default (§3.4), so no stray icon.
- **(b) No.** Vibb keeps HeliBoard off lock task's list outside a window (as Aurora, design 150 §2.2); the settings key
  does nothing for the kid, and the parent changes HeliBoard only in a pause. Cost: one more special case in the plan
  (S), and the kid's theme or layout wishes go through the parent.

Not a question, decided: languages come from Android's language list, not from the PWA (§2.4 - there is no way in);
the Norwegian dictionary is optional and quiet in the setup flow (§3.7).

## 1. Short answer

The parent adds HeliBoard (`helium314.keyboard`, F-Droid) in Apps and ticks it for the phone. Vibb installs it, and
from the next apply on makes it the default keyboard by itself - a Device Owner may write `DEFAULT_INPUT_METHOD` on
14-17 - and (Q1 a) hides the other keyboards, which makes Android switch HeliBoard on. The server serves the Norwegian
bokmål dictionary (pinned by SHA-256); one tap in the setup flow hands it to HeliBoard, which asks "Add dictionary?"
once (OK). HeliBoard's languages follow Android's language list while nobody changed them in HeliBoard, so Norwegian +
English is Android's Languages page (an optional flow step), not a PWA setting. No swipe now (Q2). Three setup steps:
`keyboard` (required, normally done by Vibb itself - a line only when it failed), `keyboard_dictionary` and
`keyboard_languages` (optional, quiet). Size **M** in all (launcher M, server S, contract S).

## 2. Research (the evidence)

**2.1 A Device Owner can set the default keyboard, on 14, 15, 16 and 17.**
- `DevicePolicyManagerService.SECURE_SETTINGS_ALLOWLIST` is `DEFAULT_INPUT_METHOD`, `SKIP_FIRST_USE_HINTS`,
  `INSTALL_NON_MARKET_APPS`; the device-owner list adds `LOCATION_MODE` (DPMS `android14-release` L686-692,
  `android15-release` L694-700, `android16-release` L729-735, `android17-release` L719-725). Every other key throws
  "Device owners cannot update %s" - so `ENABLED_INPUT_METHODS` and `SELECTED_SPELL_CHECKER` are out.
- `setSecureSetting(DEFAULT_INPUT_METHOD, …)` marks the change as the owner's (`mCurrentInputMethodSet`, shown on
  Android's managed-device info page) and writes the setting (14 L15528, 15 L15306, 16 L15339, 17 L14853).
- `InputMethodManagerService` observes the key (17 L803: `DEFAULT_INPUT_METHOD`, `ENABLED_INPUT_METHODS`, … ->
  `updateInputMethodsFromSettingsLocked`) and binds the named IME at once: `setInputMethodLocked` looks it up in the
  method map, which holds every installed IME (system, enabled, or under the per-package threshold; L5237 on `main`),
  not only the enabled ones. The source's own comment: "We are assuming that whoever is changing DEFAULT_INPUT_METHOD
  and ENABLED_INPUT_METHODS is taking care of keeping them correctly in sync."
- It isn't added to Android's enabled list then. That happens at the next rebuild of the IME list: "Double check that
  the default IME is certainly enabled" -> `setInputMethodEnabledLocked(defaultImiId, true)` (14 L5310, 17 L5665). A
  rebuild runs at every user unlock and whenever an IME package appears or disappears; on 17 (and `main`) a package
  change that leaves the IME map unchanged returns early (17 L1009 `noUpdate`), so an unrelated install does not.
- **Hiding a keyboard does both jobs at once.** `setApplicationHidden` sends `ACTION_PACKAGE_REMOVED` without
  `EXTRA_REPLACING` (`BroadcastHelper.sendApplicationHiddenForUser`, 17 L946-958); `PackageMonitor` reads that as
  `PACKAGE_PERMANENT_CHANGE` (17 L515); IMMS then disables the hidden IME ("Input method uninstalled, disabling", 17
  L983, 14 L1503) and rebuilds - which enables the default. Unhidden later, that IME is back installed but switched
  off. With no enabled IME left at all, IMMS re-enables the system's default keyboards itself
  (`resetDefaultEnabledIme`).
- Same logic on 14 and 17; 15 and 16 from the same code (DPMS line numbers above). No version gate.

**2.2 The permitted input methods.** `setPermittedInputMethods` refuses a list that leaves out an enabled non-system
IME, and system IMEs are always permitted (`checkPackagesInPermittedListOrSystem`, DPMS `main` L12056-12086). IMMS does
not read the list (no `permitted` in IMMS on 14 or `main`); Android's Settings greys what is not permitted. Vibb's
list today is the allowlist while apps are managed and no window is open (`EnforcementPlan.kt:365-366`), and the
enabled keyboards that are system or allowlisted are never hidden or suspended (`keptInputMethods`,
`WindowRelockPlan.kt:454`). So an allowlisted HeliBoard is permitted and kept already - **nothing to change** - and the
permitted list can never shut out Gboard (a system app): Q1 (a) has to hide it.

**2.3 The dictionary.**
- HeliBoard ships no Norwegian dictionary (`app/src/main/assets/dicts/` has bg, bn, de, el, en-GB, en-US, es, fr, hu,
  it, nl, pl, pt-BR, pt-PT, ro, ru, sv, tr) and has no network to fetch one.
- **The hand-off exists:** `SettingsActivity2` declares `ACTION_VIEW` for `content://` `application/octet-stream`
  `.*\.dict` (manifest, v4.2 L66-76 and HEAD); `SettingsActivity.onCreate` copies the URI to a cache file and shows
  `NewDictionaryDialog` (HEAD L162-167, v4.2 L155-158), drawn over whatever screen is up (outside the welcome-wizard
  branch). The dialog checks the file, picks the language from the dictionary's header (`main:nb`, `locale nb` ->
  Norsk bokmål), and one OK stores it under that language and broadcasts `NEW_DICTIONARY_INTENT_ACTION`. No silent
  path: the OK is the parent's.
- **Which file:** `dictionaries/main_nb__experimental.dict` (1,133,014 words, next-word data, 2024-07-23; 7,582,271
  bytes, SHA-256 `144907462cf2a4c0d3b7c6e2aa67687a448a3f665ca449072ec433e85ff1b745`, which HeliBoard's own
  `known_dict_hashes.txt` lists). The legacy `main_nb.dict` (171,008 words, 2014, from OpenBoard) states no licence.
- **Licence:** the repository is GPL-3.0 (its `LICENSE`); `wordlists/main_nb__experimental.source` says the source
  word lists are from the Leipzig Corpora Collection (wortschatz.uni-leipzig.de) under CC BY 4.0 - one-way compatible
  with GPL-3.0 for redistribution, with attribution (NOTICE.md). The build re-reads Leipzig's download terms once
  (their page is script-rendered; not read here). Not Google's, not AOSP's: fine to serve from our server.

**2.4 Languages: no way in from outside.**
- HeliBoard exposes one dummy subtype to Android (`res/xml/method_dummy.xml`: "We don't want the subtypes managed by
  the system"); its languages are its own preference `enabled_subtypes` (`Settings.java` L180, default `""`). No
  managed configuration, no exported intent, no content provider for settings. Android's subtype APIs
  (`setExplicitlyEnabledInputMethodSubtypes`, `setAdditionalInputMethodSubtypes`) act on the calling IME only, and no
  secure setting a Device Owner may write touches subtypes (§2.1).
- Its backup/restore takes a zip only through its own file picker (`BackupRestorePreference.kt` L167-218) and clears
  every preference on restore - not a hand-off.
- **But its default is the phone's language list:** with `enabled_subtypes` empty, `getEnabledSubtypes(fallback =
  true)` (used by the keyboard itself, `RichInputMethodManager.kt` L70/88/151/197) returns one subtype per system
  locale, best match (`SubtypeSettings.kt` L219-234; v4.2 the same), reloaded on every configuration change
  (`LatinIME.onConfigurationChanged`). `nb` exists (`method.xml` L868: qwerty with å, ø, æ from
  `locale_key_texts/nb.txt`), and so do `en-US`/`en-GB` with built-in dictionaries.
- So the phone's Android languages "Norsk bokmål" + "English" give HeliBoard nb + en, switched with the space bar,
  until someone edits the languages inside HeliBoard (then HeliBoard's list rules). A Device Owner can't set the
  system language list on 14-17 (`LocaleManager.setSystemLocales` is a system API; the provisioning locale extra is
  one locale, at QR time). **Not possible from the PWA**; the parent adds the language on the phone once (§3.6).

**2.5 Glide typing: no open library HeliBoard can load.**
- HeliBoard loads a user-supplied `libjni_latinime.so` from its files dir only when its SHA-256 matches Google's
  known build (`JniUtils.java`: `CHECKSUM_ARM64 b1049983…`, or a checksum the user confirmed), else Google's
  `libjni_latinimegoogle` from the system image (only for a system app). README (v4.2 L41, HEAD): "no compatible open
  source library available".
- The open one is coming but not here: NLnet's "Gesture Typing for AOSP-derived Keyboards" (NGI Mobifree, started
  2025-06) builds "a drop-in replacement for said closed source gesture typing code"; HeliBoard's gesture data
  gathering ends 2027-01-01 (`GestureDataScreen.kt` `END_DATE_EPOCH_MILLIS`), the data set then published CC BY-SA 4.0.
- Other keyboards with their own swipe, none loadable into HeliBoard: FlorisBoard (Apache-2.0, built-in experimental
  glide), AnySoftKeyboard (Apache-2.0, built-in gesture typing), FUTO Keyboard (its "Source First" licence is not an
  open-source or GPL-compatible licence). Google's library may not be redistributed. Hence Q2.

**2.6 Security and fail-closed.**
- A keyboard sees everything typed in every app (not the parent PIN: Vibb's own keypad, design 24b; not Android's lock
  PIN: the Child PIN is 4-6 digits on keyguard's own pad, `kid_lock.rs`).
- **HeliBoard has no network:** manifest permissions are `READ_USER_DICTIONARY`, `RECEIVE_BOOT_COMPLETED`, `VIBRATE`,
  `WRITE_USER_DICTIONARY`, `READ_CONTACTS` (v4.2 L11-15, HEAD the same; f-droid.org's page for 4.1/4.2 lists the same;
  its dependencies - androidx, compose, kotlinx-serialization, reorderable, colorpicker - add none). Contacts are off
  by default (`Defaults.PREF_USE_CONTACTS = false`) and Device › Apps' Kontakter switch (design 127) decides the
  permission. Offensive words are blocked by default (`PREF_BLOCK_POTENTIALLY_OFFENSIVE = true`). `allowBackup` is
  moot: Vibb keeps Android's backup service off while managed (`BackupService.kt`).
- **The key:** f-droid.org builds HeliBoard reproducibly, "built and signed by the original developer"; the catalog
  pins the package and the signer of the first APK (server fail-closed rule), and a release asking for more
  permissions - INTERNET, say - waits for the parent (design 90). Vibb adds its own check (§3.1).
- **Switching:** the IME switcher (the nav bar's keyboard button, HeliBoard's language key held, and 16's revamped
  menu, `Flags.imeSwitcherRevamp`, IMMS 16 L1288) lists only enabled IMEs; it is a system window, not an activity,
  so lock task doesn't stop it. Its settings link needs Android's Settings, which the kiosk refuses (hidden on 14-16;
  on 17 not hideable but lock task refuses it, hardening.md). With Q1 (a) there is nothing to switch to.
- **The spell checker:** Android's text services bind one spell checker (`SELECTED_SPELL_CHECKER`, not writable by a
  Device Owner) for every text field, separately from the keyboard. If it is Gboard's, Gboard reads typed words even
  while HeliBoard types. Hiding Gboard removes its spell checker too; Android then picks another (HeliBoard ships
  `AndroidSpellCheckerService`) - the gate checks which (K2).

## 3. Decisions

**3.1 The keyboard: verified, or nothing.** `HELIBOARD = "helium314.keyboard"`. Vibb treats it as **the keyboard**
when all hold (pure `keyboardVerified`, beside `updateStoreVerified`): apps are managed (an allowlist); it is installed
for this user; signed with the catalog's pin (`catalogPins()[HELIBOARD]`); in the effective allowlist (less the
relock's blocks); its requested permissions don't include `android.permission.INTERNET`; it declares an IME
(`InputMethodManager.inputMethodList` has an entry of the package - its id, `helium314.keyboard/.latin.LatinIME`, is
read from there, never hard-coded). Anything unreadable reads "not verified". Not verified -> Vibb writes nothing and
hides nothing: Android's own keyboard choice stands.

**3.2 What Vibb does, and when.**
- **Every `apply()`**, early (before the suspend/hide loop), diff-only:
  - verified, no window open: `setSecureSetting(DEFAULT_INPUT_METHOD, id)` when the setting differs;
  - verified, a window open (pause, setup hold, override): the write only once per HeliBoard install
    (`keyboard_written_install` = the `firstInstallTime` it was written for, CE prefs) - so a first install in the setup
    hold switches, and a parent who picks another keyboard in a pause keeps it until the relock;
  - a refused or throwing write is logged and read back by the `keyboard` step (§3.7).
- **HeliBoard installed or updated** (`enforceOnNewPackage`, `onPackageChanged`): the full apply, as Aurora's (design
  150 §2.2), so a catalog install switches at once.
- **Q1 (a) - the other keyboards, in the plan** (`EnforcementPlan`, pure): while verified and no window is open, every
  other keyboard package is hidden; in a window, or not verified, they are unhidden (the plan's `extraPackages`, so a
  dropped hide is undone - as for the other Home apps). The default is written before the hide in the same pass
  (hiding the current default would leave Android to choose). "Other keyboards": the packages that declare an
  `android.view.InputMethod` service, found with `MATCH_UNINSTALLED_PACKAGES` (a hidden one too), less HeliBoard,
  Vibb's own, a package with an enabled accessibility service (TalkBack's braille keyboard), and a package in
  `neverRestrict` for another reason (dialer, WebView, Play services). `keptInputMethods` then keeps HeliBoard alone
  outside windows. A refused hide (17's policy-exempt list) goes to `PlatformRefusals` and the log, as every refused
  hide.
- **The first write in a window** leaves HeliBoard bound but not yet in Android's enabled list (§2.1), so its settings
  would open on its welcome wizard. With Q1 (a) the pass also hides and at once unhides the other keyboards once
  (they come back switched off, HeliBoard switched on) - the same end state the relock reaches.
- **The standing rule:** the hide is a restriction, so a pause and the override lift it (the others come back
  installed, switched off); the relock hides again. Nothing here is server-only.
- Unmanaged or calls-only phones (allowlist `null`): nothing.

**3.3 Q1 (b), if chosen instead.** No hide. The default is re-written at every apply outside windows, so the kid's
switch lasts until the next apply. HeliBoard joins Android's enabled list only at the next unlock after a reboot; the
`keyboard` step reads the default only, so it is done before that.

**3.4 HeliBoard on the kid's side.**
- **Off Home:** the first time the parent allows `helium314.keyboard` for a phone, the server stores its
  `device_app_display` row with `on_home = 0` (design 69 §4.4) unless a row exists - a default the parent can change on
  the app's page. It shows in the app list only in a pause, as every `on_home = false` app.
- **Never in an app group:** `helium314.keyboard` joins the server's `NEVER_GROUPED` (Gboard and AOSP's keyboard are
  there); the phone spares it already (`neverRestrict` keeps the keyboards).
- **Its settings:** Q3. With (b), the plan leaves HeliBoard off lock task's packages outside windows (not
  `lockTaskPackages`, like Aurora outside its window); the IME itself works either way (a service, not an activity).

**3.5 The dictionary hand-off.**
- **Server:** `GET /api/devices/keyboard/dictionaries/{sha256}` (device-authenticated as every route). Known hashes
  only - the contract's list, one entry now (nb). The file comes from the contract's pinned URL
  (`https://codeberg.org/Helium314/aosp-dictionaries/raw/commit/5fc377b7d1bd6514f3183d751f0205946a47701d/dictionaries/main_nb__experimental.dict`),
  fetched on first need, single-flight, streamed to a `.part` file, refused over the contract's size, its SHA-256
  checked before the rename to `data/keyboard/<sha256>.dict` (the F-Droid index's pattern, `fdroid::index_file`);
  a mismatch keeps nothing. Answers: 200 `application/octet-stream` with the bytes; 404
  `{"error":"unknown_dictionary"}`; 503 (empty) when the fetch failed - logged, retried at the next request.
- **Phone:** the flow's `keyboard_dictionary` screen, "Åpne": downloads through `ServerClients` to
  `cacheDir/keyboard/main_nb.dict` (any network: 7.6 MB once, in the parent's hands; a progress line; "Prøv igjen" on
  failure), checks the SHA-256 against `KEYBOARD_DICTIONARY_NB_SHA256` (a constant pinned to the contract by a test),
  then starts `Intent(ACTION_VIEW).setDataAndType(uri, "application/octet-stream").setPackage(HELIBOARD)` with
  `FLAG_GRANT_READ_URI_PERMISSION`; `uri` from the existing `${applicationId}.share` FileProvider with a new
  `<cache-path name="keyboard" path="keyboard/"/>` (HeliBoard's own filter matches: content scheme, `.dict`). HeliBoard
  copies the file in `onCreate`; the flow deletes its copy at its next resume (the hourly sweep of `cache/share/`
  takes `cache/keyboard/` too, for a missed one). The parent taps OK in HeliBoard's dialog, comes back, and taps "Gjort".
- Only in a window: the flow runs only there, so HeliBoard's activity can start whatever Q3 says.

**3.6 Languages.** Nothing on the PWA. The `keyboard_languages` step reads the phone's language list
(`LocaleManager.getSystemLocales()`, not Vibb's own app locale): done when it has a locale with language `nb` and one
with `en`. "Åpne" opens Android's Languages page (`Settings.ACTION_LOCALE_SETTINGS`); the order there keeps the
phone's language first. Behind the (i): HeliBoard follows the phone's languages until someone changes them in
HeliBoard.

**3.7 The setup steps** (design 114's one table; `contracts/core/setup_steps.json`):

| key | need | read_by | when | summary | level | features | phone_page | nb / en |
|---|---|---|---|---|---|---|---|---|
| `keyboard` | required | phone | `keyboard` | count | action | `keyboard` | `android.settings.INPUT_METHOD_SETTINGS` | Tastatur / Keyboard |
| `keyboard_dictionary` | optional | parent | `keyboard` | count | action | - | `android.intent.action.VIEW` (Vibb's hand-off, §3.5) | Ordbok / Dictionary |
| `keyboard_languages` | optional | phone | `keyboard` | count | action | - | `android.settings.LOCALE_SETTINGS` | Tastaturspråk / Keyboard languages |

- `when` `keyboard`: the latest report's `installed_apps` lists `helium314.keyboard` and the allowlist has it (server,
  `keyboard_input`, as `update_store_input`); the phone reads the same from `controllablePackages` and its policy.
- Feature `keyboard`: Device › Apps, `#allowed` (where HeliBoard is ticked), as Aurora's `update_store`.
- `keyboard` is done when `DEFAULT_INPUT_METHOD`'s package is `helium314.keyboard`. Normally Vibb did that itself, so
  the parent sees nothing; the orange line says only that it failed (an unverified HeliBoard - another key, an
  INTERNET permission - or a refused write).
- `keyboard_dictionary` can't be read (HeliBoard's private storage): a parent step, "Gjort" / "Hopp over", ticked
  through the existing tick routes.
- The report's `setup` gains `keyboard` and `keyboard_languages` (booleans, `null` unreadable), present only while
  HeliBoard is installed (as `aurora`).
- The flow order follows the table: the default first, so the dictionary's dialog meets a switched-on HeliBoard.

## 4. The phone

- `keyboard/Keyboard.kt` (new, GPL): `HELIBOARD`, `keyboardVerified` (pure), `KeyboardState` (verified id, the other
  keyboard packages), the readings (`isDefault`, `languagesDone`), `KEYBOARD_DICTIONARY_NB_SHA256`, the download and
  hand-off (`KeyboardDictionary.open(activity)`).
- `server/EnforcementPlan.kt`: input `keyboard: KeyboardState?`; Q1 (a) the others hidden outside windows, in
  `extraPackages`, out of `inputMethods`; Q3 (b) HeliBoard out of `lockTaskPackages` outside windows.
- `server/AppEnforcer.kt`: the write and its once-per-install rule in a window, the one hide-unhide after a first
  write in a window, `enforceOnNewPackage`/`onPackageChanged` for HeliBoard.
- `setup/SetupSteps.kt`, `SetupReadings.kt`, `SetupPages.kt` (the dictionary screen's "Åpne" by key, as `aurora`'s
  package URI), `SetupFlowActivity` (the download's line and retry).
- `res/xml/share_paths.xml`: the `keyboard` cache path. Strings in both files.
- Notes: setup.md (the three steps), app-permissions.md or a new `keyboard.md` (the rule), launcher/CLAUDE.md's index.

## 5. The server

- `setup_status.rs`: the three steps, `When::Keyboard` (`keyboard_input`), the report's two readings in
  `REPORT_READINGS`, words; `HELIBOARD` beside `AURORA_STORE`.
- `keyboard_dictionary.rs` (new): the contract's list, the fetch and cache, the route's handler; the route in
  `device_routes.rs`.
- `app_groups.rs`: `NEVER_GROUPED` += `helium314.keyboard`.
- `handlers::devices::toggle_app`: the `on_home = 0` default on the first allow (in the allowlist's transaction,
  `ON CONFLICT DO NOTHING`).
- i18n nb + en (§7). NOTICE.md: the dictionary's origin and licence. Notes: setup-status.md, device-api.md,
  play-and-updates.md (one line: HeliBoard's catalog row is an ordinary F-Droid row), data-model.md (`data/keyboard/`).
- No migration, no policy key, no PWA page beyond the step rows and the warning line.

## 6. Contracts (one commit with both sides)

- `contracts/core/setup_steps.json`: the three rows, feature `keyboard`, the input `keyboard` in `needed` rows (one
  fresh phone with HeliBoard: `keyboard` missing and counted, the two optional ones listed; one with all done), the
  report keys in `report` and `clean`.
- `contracts/core/keyboard_dictionary.json` (new): `dictionaries: [{lang: "nb", sha256, size, url, licence, source}]`,
  the route, the three answers. Server through `contract!`; the launcher's test pins its constant to it. README row.

## 7. Words (nb / en; CLAUDE.md "Words in the UI")

| Key | nb | en |
|---|---|---|
| `setup.step.keyboard` | Tastatur | Keyboard |
| `setup.warn.keyboard` | HeliBoard er ikke i bruk | HeliBoard isn't in use |
| `setup.how.keyboard` (i) | I en pause: Skjermtastatur › HeliBoard: på, og velg HeliBoard. | In a pause: On-screen keyboard › HeliBoard: on, and pick HeliBoard. |
| `setup.step.keyboard_dictionary` | Ordbok | Dictionary |
| `setup.why.keyboard_dictionary` (i) | Forslag og retting på norsk. | Suggestions and corrections in Norwegian. |
| `setup.how.keyboard_dictionary` (i) | På telefonen: Åpne, så OK. | On the phone: Open, then OK. |
| `setup.step.keyboard_languages` | Tastaturspråk | Keyboard languages |
| `setup.why.keyboard_languages` (i) | HeliBoard følger telefonens språk til noen endrer dem i HeliBoard. | HeliBoard follows the phone's languages until someone changes them in HeliBoard. |
| `setup.how.keyboard_languages` (i) | Språk: legg til English (eller Norsk bokmål). | Languages: add English (or Norsk bokmål). |
| phone `setup_how_keyboard` | Skjermtastatur › HeliBoard: på. | On-screen keyboard › HeliBoard: on. |
| phone `setup_how_keyboard_dictionary` | Åpne, så OK. | Open, then OK. |
| phone `setup_how_keyboard_languages` | Legg til English (eller Norsk bokmål). | Add English (or Norsk bokmål). |
| phone `setup_keyboard_dictionary_fetching` | Henter ordboka … | Getting the dictionary … |
| phone `setup_keyboard_dictionary_failed` | Fikk ikke hentet ordboka. | Couldn't get the dictionary. |

Nothing new on the kid's screens. Android's own names on the how-lines ("Skjermtastatur", "Språk") are the emulator
gate's to check against 14 and 16 and the Jelly Star.

## 8. Tests (lean)

- `KeyboardTest`: `keyboardVerified` - each input missing, unreadable, another signer, INTERNET requested, not an IME
  -> false; the once-per-install rule in a window.
- `EnforcementPlanTest`: the others hidden outside windows only, in `extraPackages`, HeliBoard alone kept; unverified
  -> nothing hidden; the exclusions (accessibility, `neverRestrict`); Q3 (b) if chosen.
- `SetupStepsTest` (the contract rows), a `KeyboardDictionaryContractTest` (the constant equals the contract's hash).
- A source scan beside `AuroraStoreScanTest`: the write precedes the hide in `apply()`; no other `setSecureSetting`.
- Server: the steps' rule and words (`setup_status::tests` runs every contract row), the route (known hash 200 from a
  seeded cache, unknown 404, a fetch that mismatches keeps nothing and answers 503 - the fetch against a local stub as
  the F-Droid tests do), `NEVER_GROUPED`, the `on_home` default once (a second allow, or a row the parent changed,
  untouched).

## 9. Emulator rows (owner's OK first; jelly36 = 16, compat34 = 14; 17 source only - no API 37 image runs here)

On `jelly36` set `settings put secure show_ime_with_hard_keyboard 1` first (`hw.keyboard = yes` hides soft keyboards).

**Step 0 - probe before the build** (no Vibb needed; HeliBoard 4.2 from f-droid.org by `adb install`; 14 and 16):
- P1: `settings put secure default_input_method helium314.keyboard/.latin.LatinIME` (the write DPMS makes): HeliBoard
  shows in a text field at once? `enabled_input_methods` before and after; HeliBoard's settings open on its wizard?
- P2: `pm hide com.google.android.inputmethod.latin`: Gboard leaves the enabled list and HeliBoard joins it?
  `selected_spell_checker` before and after; `pm unhide`: Gboard back switched off?
- P3: `am start -n helium314.keyboard/helium314.keyboard.settings.SettingsActivity2 -a android.intent.action.VIEW -d
  file:///data/local/tmp/main_nb.dict`: the dialog, its language preselected Norsk bokmål, OK; "hvo" suggests
  "hvordan".
- P4: Android languages Norsk bokmål + English, fresh HeliBoard data: the space bar switches nb / en.
A failed P1 or P2 sends this design back before any code.

**After the build** (Vibb provisioned, kiosk on, HeliBoard from the catalog):
- K1 (14, 16): ticking HeliBoard -> within the apply after its install, the default is HeliBoard, it is in the enabled
  list, a text field in Meldinger shows it; Device › Oppsett: `keyboard` done, the two optional rows quiet.
- K2 (14, 16; Q1 a): Gboard hidden (`dumpsys package` `hidden=true`), no switcher button, HeliBoard's held language
  key offers no other keyboard; the spell checker no longer Gboard's.
- K3 fail closed (16): HeliBoard unticked -> Gboard unhidden and the keyboard (Android's own choice), the steps gone;
  a HeliBoard signed with another key installed in a pause -> not verified: nothing written, Gboard stays.
- K4 windows (16): a pause unhides Gboard (switched off); the parent switches to Gboard in Settings; the pause keeps
  it; the relock -> HeliBoard again, Gboard hidden. A first install inside the setup hold -> HeliBoard default and
  enabled (the hide-unhide), its settings open without the wizard.
- K5 dictionary (14, 16): the flow's Ordbok › Åpne: the download line, HeliBoard's dialog with Norsk bokmål, OK,
  "Gjort"; suggestions in Norwegian; the cached copy gone after the flow resumes. Server stopped -> "Fikk ikke hentet
  ordboka", "Prøv igjen" works after it starts.
- K6 languages (16): `keyboard_languages` missing with Norsk bokmål alone, done after English is added; the space bar
  switches.
- K7 kid's side (16): with Q3 (a) the keyboard's settings key opens HeliBoard's settings in the kiosk, its links lead
  nowhere (no browser allowed); with (b) it does nothing. HeliBoard not on Home.
- K8 reboot (16): after a reboot, the first text field after unlock shows HeliBoard (direct-boot aware); Gboard still
  hidden.
- Jelly Star (owner): K1, K2 and K5 once on the real phone; whether Android 16's restricted-settings guard greys
  HeliBoard's switch on Settings' keyboard page (the `keyboard` step's by-hand path) - if so, the how-line adds "App
  info › ⋮ › Tillat begrensede innstillinger".

## 10. Android 14-17

- **14 (34):** the allowlist and the write (DPMS L686-692, L15528); IMMS's rebuild enables the default (L5310) and
  disables a disappearing IME (L1503). `compat34` rows.
- **15 (35):** the same DPMS code (L694-700, L15306). Source only.
- **16 (36):** the same (L729-735, L15339); the revamped IME switcher menu (`imeSwitcherRevamp`) - one enabled
  keyboard leaves it nothing to show. `jelly36` and the Jelly Star carry the gate.
- **17 (37):** the same (`android17-release` L719-725, L14853); IMMS rebuilds only on an IME-map change (L1009), which
  the hide is; Settings can't be hidden but lock task refuses it; a hide refused by the policy-exempt list is logged
  (Gboard isn't expected on it). Source only.
- No `SDK_INT` gate: `setSecureSetting` (21), `setApplicationHidden` (21), `LocaleManager.getSystemLocales` (33),
  `PackageManager.ResolveInfoFlags` (33), FileProvider grants - all at or below 34. HeliBoard is minSdk 21, targetSdk
  37 (HEAD).

## 11. Steps and size

1. Step 0 probe (§9, ~30 min of emulator, owner's OK).
2. Contract + server: steps, route and fetch, `NEVER_GROUPED`, the `on_home` default, words, NOTICE - **S** (the fetch
   reuses the F-Droid download's pattern).
3. Launcher: `Keyboard.kt`, the plan and `apply()` wiring, the readings, the flow's hand-off - **M**.
4. Runbook `docs/setup/heliboard.md`: Apps › add from F-Droid `helium314.keyboard`, Tillatt; in a pause or the setup
   hold, Oppsett › Ordbok › Åpne › OK, Tastaturspråk if listed. **S**.
5. Code QA, the gate (§9), a launcher RC and a server release (server first: the phone's step rows need it).

Total **M**. Q1 (b) instead of (a): about the same. Q3 (b): +S.

## 12. Not chosen

- Writing `ENABLED_INPUT_METHODS` or `SELECTED_SPELL_CHECKER`: not on a Device Owner's list (§2.1).
- Setting HeliBoard's languages from the PWA: no way into HeliBoard (§2.4); restoring a prepared backup needs its file
  picker and wipes all its settings.
- Shipping the dictionary in the launcher APK (+7.6 MB in every self-update) or committing it to the repo (+7.6 MB per
  revision, binary in a public repo): the pinned fetch keeps neither.
- The legacy `main_nb.dict` (2014, no licence stated); the nb emoji dictionary (AGPL-3.0 + Unicode data, optional for
  HeliBoard's emoji search - can follow later); Nynorsk (`main_nn.dict`, CC BY-SA 4.0) - one more row in the contract
  if the owner wants it.
- Serving Google's glide library: its licence forbids it (Q2 b is by hand only).
- FlorisBoard instead (own experimental glide, Apache-2.0): the owner asked for HeliBoard; a keyboard swap later is
  this design with another package name.
- A per-phone switch for "the keyboard": nothing to choose per phone - ticking HeliBoard is the switch.
- Re-asserting the default at once through a settings observer (Q1 b): fights the kid's switch in real time; the apply
  is enough for (b), and (a) leaves nothing to switch to.
