# 154 - HeliBoard made easy

Status: design rev 3, 2026-12-01 (rev 1 966d7f535; its design QA 1H 4M 6L + nits all taken, §13; rev 3: the owner's
answers, the streamed dictionary, Voice Typing, the default's observer and step 0's findings, §14). PLAN 7c, queue
item (5) of 2026-11-22. Launcher + server + contract, no migration, no policy key. Not in the QR setup. Stands on
HeliBoard's source (tag `v4.2` = F-Droid's suggested 4201, and `v4.3-beta2` = HEAD `106386356`, read 2026-12-01),
AOSP's `frameworks/base` on `android14-release` (`6e47c7075b91`), `android15-release` (`cc8bb19595c6`),
`android16-release` (`99b01a65cc4c`) and `android17-release` (`94b4c163b7df`), and Codeberg
`Helium314/aosp-dictionaries` at `5fc377b7d1bd`. Step 0 (§9) ran on 16 and 14 on 2026-12-01 (emulator.md §6cz):
P1, P2, P5's second order and P6 pass; its findings are in rev 3.

## 0. The owner's choices (visible costs first)

**Answered 2026-12-01: Q1 (a), Q2 (a), Q3 (a)** (rev 3). The (b) options are kept below as the record of what was
offered; the body of this note builds only the (a)s.

**Q1 - HeliBoard the only keyboard, or beside the phone's own?**
- **(a) Only HeliBoard (recommended; chosen).** While HeliBoard is the keyboard, Vibb hides the phone's own keyboards
  (Gboard on the Jelly Star; a known list, §3.3) and Google Voice Typing (rev 3: Speech Services by Google, while no
  accessibility service is on). Costs you see: no voice typing, no Gboard extras
  (GIFs, translate, stickers), no swipe (Q2), no spell checker (step 0: Android doesn't pick HeliBoard's), and with
  no accessibility service on, no Google text-to-speech (Speech Services is also the TTS engine: Maps' voice,
  read-aloud). The switcher has nothing of Gboard's or Voice Typing's to switch to; on Google images it can still list
  Play services' autofill keyboard, which can't be hidden, so Vibb writes HeliBoard back the moment the default moves
  (§3.2b). The keyboard sends nothing to Google, and Gboard's spell checker, which reads text fields even while
  another keyboard types (§2.6), goes with Gboard (Android's autofill and system services still see fields, as today). If HeliBoard stops being
  verified (unticked, another key, an update asking for the network) Vibb brings Gboard back and makes it the keyboard
  before HeliBoard goes (§3.2). In a pause the others are unhidden (the standing rule) but come back switched off -
  the parent switches one on in Android's Settings if needed. **A broken HeliBoard update** (it crashes, but is still
  verified) leaves the phone without a soft keyboard until the parent unticks HeliBoard in the PWA (Vibb then brings
  Gboard back by itself, remotely) or, in a pause, switches Gboard on in Android's Settings; design 90's update wait
  (48 h by default) keeps most bad releases away. Vibb's PIN keypad and Android's lock PIN pad need no keyboard.
- **(b) Beside the phone's own (not chosen).** HeliBoard is the default, Gboard stays; the kid can switch with the switcher, and
  Vibb sets HeliBoard back at the next apply (minutes). Cost: whatever the kid types after a switch goes through
  Gboard, and Gboard's spell checker may keep reading text fields. Also less robust: HeliBoard joins Android's enabled
  list only when the parent switches it on in the flow (in a pause) or at the next reboot (§2.1); until then the
  switcher can't switch back to it.

**Q2 - Swipe (glide typing)?**
- **(a) Not now (recommended; chosen).** No open library exists that HeliBoard can load (§2.5). The NLnet-funded open
  library is being built by HeliBoard's own author (data gathering ends 2027-01-01); when it ships in HeliBoard, swipe
  comes with a HeliBoard update and no Vibb work.
- **(b) Google's closed library by hand (not built).** The parent may still do this by hand in a pause - nothing in
  Vibb is built for it. The parent copies `libjni_latinime.so` (from a GApps package) onto the
  phone and loads it in HeliBoard › Gesture typing in a pause. Vibb never serves it (Google's licence doesn't allow
  it) and can't check it beyond HeliBoard's own checksum. Cost: closed code inside the process that sees every
  keystroke (it has no network: HeliBoard has no INTERNET permission), and a by-hand step per phone.

**Q3 - May the kid open HeliBoard's own settings?**
- **(a) Yes (recommended; chosen).** HeliBoard is allowed (Tillatt), so lock task lets the keyboard's own settings key open
  them: theme, layout, languages, sounds, clipboard. All local - no network, no account. The kid can also remove a
  language or the dictionary; the parent fixes it in the flow. Off Home by default (§3.4), so no stray icon.
- **(b) No (not chosen).** Vibb keeps HeliBoard off lock task's list outside a window (as Aurora, design 150 §2.2); the settings key
  does nothing for the kid, and the parent changes HeliBoard only in a pause. Cost: one more special case in the plan
  (S), and the kid's theme or layout wishes go through the parent.

Not a question, decided: languages come from Android's language list, not from the PWA (§2.4 - there is no way in);
the Norwegian dictionary is optional and quiet in the setup flow (§3.7).

## 1. Short answer

The parent adds HeliBoard (`helium314.keyboard`, F-Droid) in Apps and ticks it for the phone. Vibb installs it, and
from the next apply on makes it the default keyboard by itself - a Device Owner may write `DEFAULT_INPUT_METHOD` on
14-17 - and (Q1 a) hides the phone's own keyboards, which makes Android switch HeliBoard on (in a pause the parent
switches it on in the flow instead). The server streams the Norwegian bokmål dictionary through from its pinned
Codeberg URL (pinned by size and SHA-256, never stored, rev 3); one tap in the setup flow downloads it, checks it and
hands it to HeliBoard, which asks "Add dictionary?" once (OK, then Back). HeliBoard's languages follow Android's language list while nobody changed them in HeliBoard, so Norwegian +
English is Android's Languages page (an optional flow step), not a PWA setting; a long press on the space bar switches
them. No swipe now (Q2). Three setup steps:
`keyboard` (required, normally done by Vibb itself - an orange line only when something is wrong),
`keyboard_dictionary` and `keyboard_languages` (optional, quiet). Size **M** in all (launcher M, server S, contract S).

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
  `NewDictionaryDialog` (HEAD L162-167, v4.2 L155-158). The dialog is composed outside the welcome-wizard branch
  (HEAD L151-157, v4.2 L145-151), so it is drawn even when HeliBoard isn't switched on - but then over the wizard (on
  v4.2 a second dialog), which the flow avoids by asking for the dictionary only after `keyboard` is done (§3.7).
  The dialog checks the file, picks the language from the dictionary's header (`main:nb`, `locale nb` -> Norsk
  bokmål), and one OK stores it under that language and broadcasts `NEW_DICTIONARY_INTENT_ACTION`. No silent path:
  the OK is the parent's.
- **Which file:** `dictionaries/main_nb__experimental.dict` (1,133,014 words, next-word data, 2024-07-23; 7,582,271
  bytes, SHA-256 `144907462cf2a4c0d3b7c6e2aa67687a448a3f665ca449072ec433e85ff1b745`, which HeliBoard's own
  `known_dict_hashes.txt` lists). The legacy `main_nb.dict` (171,008 words, 2014, from OpenBoard) states no licence.
- **Licence (rev 2, QA L3; settled in rev 3).** The repository is GPL-3.0 (its `LICENSE`);
  `wordlists/main_nb__experimental.source` says the source word lists are from the Leipzig Corpora Collection
  (wortschatz.uni-leipzig.de) "under CC BY 4.0"; the README adds that the experimental lists were passed through a
  hunspell spellcheck (names fall out). Leipzig's own pages sit behind a bot wall (Anubis proof-of-work) and weren't
  read directly; the search index's copy of its Terms of Usage
  ([wortschatz.uni-leipzig.de/en/usage](https://wortschatz.uni-leipzig.de/en/usage)) says the project's data and
  applications in general are free for private and scientific use under **CC BY-NC**, and "the text corpora offered
  for download are made available under the Creative Commons licence **CC BY**". Two secondary sources (a Danish
  government data catalogue entry, an ACL Anthology page) describe the corpora as CC BY-NC - likely older wording.
  **Result:** the word lists come from the downloadable corpora, so CC BY - one-way compatible with GPL-3.0, with
  attribution (NOTICE.md). **Checked by the owner 2026-12-01:** the downloadable corpora are CC BY 4.0 (the site's
  own data and applications are CC BY-NC); the dictionary is built from the downloadable corpora, so it may be served.
  The credit goes where the setup credits its other CC BY sources: a paragraph in `NOTICE.md` (as MET's forecast,
  which the server fetches and the phone shows) and a line on the phone's Open Source Licenses page, in its CC BY
  block (`legal_info_weather`, followed by `CC-BY-4.0.txt`).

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
- So the phone's Android languages "Norsk bokmål" + "English" give HeliBoard nb + en until someone edits the
  languages inside HeliBoard (then HeliBoard's list rules). Step 0 (P4): the switch is a **long press on the space
  bar** (HeliBoard's "Choose input method" list); a swipe on it does nothing. A Device Owner can't set the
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
  on 17 not hideable but lock task refuses it, hardening.md). Step 0: both Google images enable **Google Voice Typing**
  (`com.google.android.tts/…voiceime.VoiceInputMethodService`, Speech Services by Google, a system app that is also
  the TTS engine) beside Gboard, and the switcher offered "Google Voice Typing" and "HeliBoard" with Gboard hidden. The
  owner's Jelly also has Play services' `com.google.android.gms/.autofill.service.AutofillInputMethodServiceProxy`
  enabled with `showInPicker=true` - part of Play services, never hideable. Rev 3 hides Voice Typing (§3.3) and
  writes HeliBoard back whenever the default moves (§3.2b).
- **The spell checker:** Android's text services bind one spell checker (`SELECTED_SPELL_CHECKER`, not writable by a
  Device Owner) for every text field, separately from the keyboard. If it is Gboard's, Gboard reads typed words even
  while HeliBoard types. Hiding Gboard removes its spell checker too. Step 0 (P2, 14 and 16): Android then picks
  **none** (`selected_spell_checker` empty, "no available spell checker services found" - HeliBoard's
  `AndroidSpellCheckerService` is listed but not picked, being non-system); Gboard's comes back with the unhide in a
  pause. So with Gboard hidden the phone has no spell checker, which is the privacy point; HeliBoard still suggests
  and corrects as it types.

## 3. Decisions

**3.1 The keyboard: verified, not verified, or unknown.** `HELIBOARD = "helium314.keyboard"`. Vibb reads HeliBoard
(pure `keyboardState`, beside `updateStoreVerified`) as:
- **verified** when all hold: apps are managed (an allowlist); it is installed for this user (`FLAG_INSTALLED` - a
  read with `MATCH_UNINSTALLED_PACKAGES` alone would count a package uninstalled for this user, as
  `AuroraStore.signers` guards); signed with the catalog's pin (`catalogPins()[HELIBOARD]`); in the effective allowlist
  (less the relock's blocks); its requested permissions don't include `android.permission.INTERNET`; it declares an
  IME (its id, `helium314.keyboard/.latin.LatinIME`, read from `InputMethodManager.inputMethodList` or the package's
  `android.view.InputMethod` service, never hard-coded);
- **not verified** when a read gives a definite other answer: not in the allowlist, not installed (the
  `NameNotFoundException` of a package that is not mid-update), another signer, INTERNET requested;
- **unknown** when a read throws or the package is mid-update (between `PACKAGE_REMOVED` with `EXTRA_REPLACING` and
  its `PACKAGE_REPLACED`): **the last decision stands** (the `keyboard` prefs in device-protected storage - an apply may run before unlock - with the install time it was
  made for) - no hide or unhide flap during an update (QA L6). `enforceOnNewPackage` after the update reads again.

**3.2 What Vibb does, and when.** One keyboard pass at the top of `apply()` (after the fence, before the
suspend/hide loop), diff-only, then the plan:
- **Verified, no window open:** `setSecureSetting(DEFAULT_INPUT_METHOD, id)` when the setting differs. Then (Q1 a) the
  plan hides the phone's own keyboards (§3.3); the hide makes Android switch HeliBoard on (§2.1).
- **Verified, a window open** (pause, setup hold, override): the write only once per HeliBoard install
  (`keyboard_written_install` = the `firstInstallTime` it was written for) - so a first install in the setup hold
  switches, and a parent who picks another keyboard in a pause keeps it until the relock. No hide, and no hide-unhide
  nudge (rev 1's, dropped - QA M3: it raced Android's IME-map check on 17 and yanked Gboard from a parent typing in a
  pause): HeliBoard is then bound but not yet switched on, so the `keyboard` step reads missing and its "Åpne" takes
  the parent to Android's on-screen keyboard page to switch it on (§3.7); outside the window the relock's hide does
  it.
- **Not verified while `DEFAULT_INPUT_METHOD` is HeliBoard's** (an approved update that asks for the network, the
  parent's untick, another key - QA M2), in or out of a window, in this order (QA M4, never zero keyboards; step 0's
  P5 showed the order is **required**): (1) the phone's own keyboards unhidden (and Voice Typing); (2)
  `DEFAULT_INPUT_METHOD` written **explicitly** to the first of the system keyboards that is installed (Gboard before
  AOSP's, §3.3; its id from its `android.view.InputMethod` service) - never Voice Typing, and never left to Android:
  in P5's first order Android made Voice Typing the default (listening, the mic on) and kept it after Gboard came
  back; (3) only then does the rest of the pass run - the allowlist's hide or the catalog's uninstall of HeliBoard come later in the same apply or after it. Android
  enables the new default at the rebuild the unhide causes, or at the latest at the next unlock; until then it is the
  bound keyboard anyway. HeliBoard stays installed while the parent keeps it ticked, but is never made the keyboard
  again until it is verified; the `keyboard` step names why (§3.7).
- **Not verified, not the default:** nothing written; the phone's own keyboards unhidden (the plan's `extraPackages`
  visit them, so a dropped hide is undone).
- **Unknown:** the last decision (§3.1).
- **The plan keeps a verified HeliBoard whatever Android's state (QA H1).** Today `inputMethods` =
  `keptInputMethods(enabledImes, …)` read before the pass (`AppEnforcer.kt:606,666`), so a fresh HeliBoard - not yet
  enabled or default - would not be in `neverRestrict` (`EnforcementPlan.kt:241`), and a time lock's `lockSuspends`
  (L285-287) would suspend it in the very pass that makes it the default. The plan takes `keyboard: KeyboardState?`
  and adds a verified HeliBoard to `inputMethods` (so to `neverRestrict`) itself; with Q1 (a) the hidden keyboards are
  taken out of it.
- **HeliBoard installed or updated** (`enforceOnNewPackage`, `onPackageChanged`): the full apply, as Aurora's (design
  150 §2.2), so a catalog install switches at once.
- **The standing rule:** the hide is a restriction, so a pause and the override lift it (the others come back
  installed, switched off); the relock hides again. Nothing here is server-only.
- A refused or throwing write is logged and remembered (`keyboard_write_refused`, memory) for the step's reading.
- Unmanaged or calls-only phones (allowlist `null`): nothing.
- **Something else moving the default** (step 0): `pm clear` of HeliBoard moved it to Gboard, `am force-stop` of a
  default HeliBoard on 16 to Voice Typing, and the Jelly's Play services autofill keyboard can be picked in the
  switcher. None is the kid's path but the last; §3.2b writes HeliBoard back at once, and the next apply would too.

**3.2b The default's observer (rev 3, the owner's item 4).** A `ContentObserver` on
`Settings.Secure.DEFAULT_INPUT_METHOD`, registered once per process (`KeyboardRuntime.watch`, from
`Application.onCreate`; the setting is readable in direct boot). It acts only on what the last apply decided: the pass
stores `wanted` = HeliBoard's id when HeliBoard is verified, apps are managed and no window is open, else `null`.
On a change (debounced 500 ms) it re-reads the window (`OfflineOverride`, `RestrictionsPause`) and the setting, and when
`wanted` is set and the setting differs, writes `wanted` back with `setSecureSetting` - **at most 5 writes in any 60
s** (`observerWriteAllowed`, pure), every write logged with what it replaced, the sixth logged once ("budget spent")
and left to the next apply: no fight loop with something that keeps moving it. Inside a window it does nothing (the
parent's choice stands, §3.7 L5).

**3.3 The phone's own keyboards (Q1 a) - a known list, never a guess (QA M1).** Rev 1's "every IME package less
exclusions" would hide Android Accessibility Suite (`com.google.android.marvin.talkback`, which carries TalkBack's
braille keyboard) whenever TalkBack is off. The hide set is now:
- the known system keyboards `com.google.android.inputmethod.latin` (Gboard) and `com.android.inputmethod.latin`
  (AOSP's), plus any OEM keyboard the Jelly Star check finds (`adb shell ime list -a -s` on the phone; added to the
  list by name, `KNOWN_KEYBOARDS`), when installed (`FLAG_INSTALLED`, found with `MATCH_UNINSTALLED_PACKAGES` so a
  hidden one is found too);
- never a package that declares any `AccessibilityService` (enabled or not), never one the parent ticked allowed
  (the allowlist), never Vibb's own or one in `neverRestrict` for another reason;
- **Google Voice Typing (rev 3, the owner's (a)):** `com.google.android.tts` (Speech Services by Google) joins the hide
  set **except while any accessibility service is enabled** (`Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` not
  empty; unreadable counts as enabled - kept). It is the TTS engine TalkBack speaks with. Spelled out, so neither rule
  catches the wrong package:
  - M1's check is per package and literal: *this package itself* declares an `AccessibilityService`
    (`queryIntentServices(android.accessibilityservice.AccessibilityService)` with `MATCH_DISABLED_COMPONENTS` and
    `MATCH_UNINSTALLED_PACKAGES`, filtered by package). It runs on the keyboards of the known list only; Android
    Accessibility Suite (`com.google.android.marvin.talkback`, TalkBack) is never on the list and declares services,
    so it is never hidden.
  - Voice Typing's rule is its own and replaces M1 for that one package: it is never "exempt" for declaring or not
    declaring a service, only kept while a service (TalkBack or any other) is **enabled**. With none enabled nothing
    needs the TTS engine, so hiding it costs no accessibility.
  - TalkBack switched on later (the volume-key shortcut works in the kiosk): an observer on
    `ENABLED_ACCESSIBILITY_SERVICES` runs an apply at once (`KeyboardRuntime.watch`), which unhides Speech Services
    within seconds.
- a non-system keyboard needs no rule: one not allowlisted is hidden as every app is, one allowlisted is the
  parent's choice.

The default is written before the hide in the same pass (hiding the current default would leave Android to choose).
`keptInputMethods` then keeps HeliBoard alone of the keyboards outside windows. A refused hide (17's policy-exempt
list) goes to `PlatformRefusals` and the log, as every refused hide.

**3.4 HeliBoard on the kid's side.**
- **Off Home (QA L2):** the server reads HeliBoard as off Home where the display rows are read
  (`app_display::off_home`, and so `policy_app_display`): `helium314.keyboard` with no phone row of its own counts as
  `on_home = 0`; a row the parent saved (`on_home` 1 or 0) wins. So it holds however HeliBoard got allowed (the
  parent's tick, `add_to_allowlist` from the catalog's auto-allow at `device_api.rs:1443`, `edit_allowlist`), with no
  write. The app's page shows it off Home, and the parent can put it on Home. It shows in the app list only in a
  pause, as every `on_home = false` app.
- **Never in an app group:** `helium314.keyboard` joins the server's `NEVER_GROUPED` (Gboard and AOSP's keyboard are
  there); the phone spares it through `inputMethods` (§3.2, H1).
- **Its settings:** Q3 (a): HeliBoard is an allowed app, so it is pinned like any other and its settings key opens
  its settings in the kiosk. Nothing to build.

**3.5 The dictionary hand-off (rev 3: streamed through, never stored - the owner's (b)).**
- **Server (QA L1, rev 3):** `GET /api/devices/keyboard/dictionaries/{sha256}` (device-authenticated as every route).
  `{sha256}` is checked against the contract's list before any IO (64 lowercase hex and listed, else 404
  `{"error":"unknown_dictionary"}`); one entry now (nb). The server **does not store or cache the file**: no
  `data/keyboard/`, no prefetch, no background fetch. Each request fetches the contract's pinned URL
  (`https://codeberg.org/Helium314/aosp-dictionaries/raw/commit/5fc377b7d1bd6514f3183d751f0205946a47701d/dictionaries/main_nb__experimental.dict`)
  through `fdroid::client()` (rustls, no proxy, https-only redirects) and streams it through to the phone:
  - Codeberg must answer within 8 s (under the phone's 10 s read wait), else 502 (empty); a non-2xx answer or a
    `Content-Length` other than the contract's size is a 502 before any byte goes out.
  - 200 `application/octet-stream` with `Content-Length` = the contract's size. While it streams the server counts and
    hashes: past the size it aborts at once; it holds back the last chunk until the end, and sends it only when the
    total is **exactly** the size and the SHA-256 matches - otherwise the connection is cut short, so a wrong file
    never arrives whole. A 30 s stall or 10 min in all (`INDEX_TOTAL_TIMEOUT`'s figure) aborts too.
  - At most two streams at once on the server (a semaphore): a third gets 503 (empty, `Retry-After: 30`).
  - The route is a file download for the device edge (`RouteClass::Long`: its own in-flight cap, no 30 s timeout).
- **Phone:** the flow's `keyboard_dictionary` screen, "Åpne": downloads through `createMdmApi` (the server's own
  transport, a 10-minute call timeout) to `cacheDir/keyboard/main_nb.dict` with the line "Henter ordboka …", checks the
  size and the SHA-256 against `KEYBOARD_DICTIONARY_NB` (a constant pinned to the contract by a test), then starts
  `Intent(ACTION_VIEW).setDataAndType(uri, "application/octet-stream").setPackage(HELIBOARD)` with
  `FLAG_GRANT_READ_URI_PERMISSION`; `uri` from the existing `${applicationId}.share` FileProvider with a new
  `<cache-path name="keyboard" path="keyboard/"/>` (HeliBoard's own filter matches: content scheme, `.dict`; step 0's
  P3 used exactly this hand-off). HeliBoard copies the file in `onCreate`; the flow deletes its copy when it resumes
  and before every download. The parent taps OK in HeliBoard's dialog, then Back once (step 0: HeliBoard's settings
  stay on top, in the flow's task), and taps "Gjort".
  - **Any network, not Wi-Fi only (decided in rev 3).** Catalog downloads wait for Wi-Fi because they run unattended;
    this one is the parent's tap, once, 7.6 MB, with the parent watching the screen - a Wi-Fi rule would only leave
    the step dead on a phone away from Wi-Fi.
  - **Retries:** a failed download (a network error, 5xx, 503, a wrong size or hash) is tried again by itself while the
    screen is open, after 5 s, 15 s and 45 s (a 503's `Retry-After` when longer, at most 60 s; `dictionaryRetryDelayMs`,
    pure); then "Fikk ikke hentet ordboka." and "Åpne" starts again. A 404 is not retried (the server doesn't know the
    file: an older server).
- Only in a window (the flow runs only there), and only once `keyboard` is done (§3.7), so the dialog never lands on
  HeliBoard's welcome wizard. Step 0 showed the dialog over the wizard is one dialog and does store the file, so
  `keyboard_ready` keeps the wizard out of sight rather than being needed for the store.

**3.6 Languages.** Nothing on the PWA. The `keyboard_languages` step reads the phone's language list
(`LocaleManager.getSystemLocales()`, not Vibb's own app locale): done when it has a locale with language `nb` or `no`
and one with `en`. "Åpne" opens Android's Languages page (`Settings.ACTION_LOCALE_SETTINGS`); the order there keeps
the phone's language first. Behind the (i): HeliBoard follows the phone's languages until someone changes them in
HeliBoard; a long press on the space bar switches. Step 0: adding a language **re-enables an unhidden Gboard** (IMMS
resets the enabled list on a locale change) - in a pause Gboard is unhidden, so it comes back switched on; the
relock's hide switches it off again (K4).

**3.7 The setup steps** (design 114's one table; `contracts/core/setup_steps.json`):

| key | need | read_by | when | summary | level | features | phone_page | nb / en |
|---|---|---|---|---|---|---|---|---|
| `keyboard` | required | phone | `keyboard` | count | action | `keyboard` | `android.settings.INPUT_METHOD_SETTINGS` | Tastatur / Keyboard |
| `keyboard_dictionary` | optional | parent | `keyboard_ready` | count | action | - | `android.intent.action.VIEW` (Vibb's hand-off, §3.5) | Ordbok / Dictionary |
| `keyboard_languages` | optional | phone | `keyboard` | count | action | - | `android.settings.LOCALE_SETTINGS` | Tastaturspråk / Keyboard languages |

- `when` `keyboard`: the latest report's `installed_apps` lists `helium314.keyboard` and the allowlist has it (server,
  `keyboard_input`, as `update_store_input`); the phone reads the same from `controllablePackages` and its policy.
  `when` `keyboard_ready`: `keyboard` and the `keyboard` reading `true` (QA M3: the dictionary waits for a switched-on
  HeliBoard; like `airplane_role` it reads another step's reading, so the contract's inputs gain only `keyboard`).
- Feature `keyboard`: Device › Apps, `#allowed` (where HeliBoard is ticked), as Aurora's `update_store`.
- **The `keyboard` reading (QA M2, M3, L5)** - the report's `setup.keyboard` (boolean) and, when false,
  `setup.keyboard_why`:
  - **done** when HeliBoard is verified, the default, and in Android's enabled list;
  - **done too** when a window is open and the default is another keyboard: a parent's choice in a pause, which the
    relock undoes - never orange (L5);
  - **missing**, with `keyboard_why`: `off` (HeliBoard the default but not switched on - the first install in a
    window; "Åpne" switches it on), `refused` (Vibb's write was refused), `network` (HeliBoard asks for INTERNET),
    `signer` (another key). Verified outside a window with another default (the observer's budget spent, a write
    that failed without a refusal) reads `refused` too. Not verified for any other reason (not allowlisted) takes the
    step away (`when`); an unknown read (§3.1) or a package that declares no IME reads `null` (never orange).

  The warn line names the reason (§7; `setup.warn.keyboard` alone when the report has no reason); no how-line tells
  the parent to switch on an unverified keyboard by hand.
- `keyboard_dictionary` can't be read (HeliBoard's private storage): a parent step, "Gjort" / "Hopp over", ticked
  through the existing tick routes.
- `keyboard_languages`: the report's `setup.keyboard_languages` (boolean, `null` unreadable).
- All three readings are present only while HeliBoard is installed (as `aurora`).
- The flow order follows the table: the default first, so the dictionary's dialog meets a switched-on HeliBoard.

## 4. The phone

- `keyboard/Keyboard.kt` (new, GPL, pure): `HELIBOARD`, `KNOWN_KEYBOARDS` (Gboard, AOSP's), `VOICE_TYPING`,
  `keyboardState` (verified / not verified with its reason / unknown, and the last decision for unknown),
  `keyboardHideSet` (M1 and Voice Typing's rule, §3.3), `keyboardSteps` (the pass's order), `keyboardReading`
  (`keyboard` + `keyboard_why`), `languagesDone`, `observerWriteAllowed` (§3.2b), `KEYBOARD_DICTIONARY_NB` (sha256,
  size), `dictionaryRetryDelayMs`.
- `keyboard/KeyboardRuntime.kt` (new, GPL): the reads (signers, `FLAG_INSTALLED`, requested permissions, the IME id,
  enabled IMEs, the default, the accessibility services), the last-decision prefs, the pass (`beforePlan`, called from
  `apply()`), the observers (§3.2b, §3.3), the report's readings.
- `keyboard/KeyboardDictionary.kt` (new, GPL): the download, its checks and the hand-off.
- `server/EnforcementPlan.kt`: input `keyboard: KeyboardPlan?` (HeliBoard when verified, the hide set); a verified
  HeliBoard in `inputMethods` whatever Android's state (H1); the hide set hidden while apps are managed and no window
  is open, out of `inputMethods`; every candidate in `extraPackages` (so a hide the plan drops is undone).
- `server/AppEnforcer.kt`: the keyboard pass before the plan - the write and its once-per-install rule in a window;
  when not verified while HeliBoard is the default, the unhide then the fallback write before anything else (M2,
  M4); `enforceOnNewPackage` for HeliBoard (a full apply).
- `server/MdmApi.kt`: `getKeyboardDictionary(sha256)`, streamed.
- `setup/SetupSteps.kt` (`keyboard`, `keyboard_ready`), `SetupReadings.kt` (the three readings and the report's
  `keyboard_why`), `SetupPages.kt` (the dictionary screen's "Åpne": HeliBoard's view intent, so the screen can open),
  `SetupFlowActivity` (the download's line, the retries, the hand-off, the delete at resume; the `keyboard` screen
  without "Åpne" for `network` and `signer`).
- `res/xml/share_paths.xml`: the `keyboard` cache path. Strings in both files. The Open Source Licenses page's CC BY
  block names the dictionary.
- `Application.onCreate`: `KeyboardRuntime.watch`.
- Notes: setup.md (the three steps), a new `docs/notes/launcher/keyboard.md` (the rule), launcher/CLAUDE.md's index.

## 5. The server

- `setup_status.rs`: the three steps, `When::Keyboard` (`keyboard_input`) and `When::KeyboardReady`, the report's
  `keyboard` and `keyboard_languages` in `REPORT_READINGS`, `keyboard_why` (one of four words, anything else dropped
  by `clean`), the warn line and the how-line by reason (`Choices` and the row read it), words; `HELIBOARD` beside
  `AURORA_STORE`.
- `keyboard_dictionary.rs` (new): the contract's list, the handler that streams the pinned file through
  `fdroid::client()` with its checks (§3.5); the route in `device_routes.rs`; `limits::route_class` counts it a file
  download.
- `app_groups.rs`: `NEVER_GROUPED` += `helium314.keyboard`.
- `app_display.rs::off_home`: `helium314.keyboard` without a phone row counts off Home (L2); the app page's save keeps
  a row for it when the parent puts it on Home (an on-Home row with no name or icon is otherwise deleted).
- i18n nb + en (§7). NOTICE.md: the dictionary's origin and licence. Notes: setup-status.md, device-api.md,
  play-and-updates.md (one line: HeliBoard's catalog row is an ordinary F-Droid row), pwa.md (the off-Home default).
- No migration, no policy key, no stored file, no PWA page beyond the step rows and the warning line.

## 6. Contracts (one commit with both sides)

- `contracts/core/setup_steps.json`: the three rows, feature `keyboard`, the input `keyboard` in every `needed` row
  and rows for the new steps (a fresh phone with HeliBoard not switched on: `keyboard` missing and counted, the
  dictionary not yet listed; one with `keyboard` done: the two optional ones listed; one with all done; one in a
  window with Gboard chosen: nothing missing), the report keys in `report` and `clean` (an unknown `keyboard_why`
  dropped).
- `contracts/core/keyboard_dictionary.json` (new): `dictionaries: [{lang, sha256, size, url, licence, source}]`, the
  route, the answers (200, 404, 502, 503 with `Retry-After`). Server through `contract!`; the launcher's test pins its
  constant to it. README row.

## 7. Words (nb / en; CLAUDE.md "Words in the UI")

| Key | nb | en |
|---|---|---|
| `setup.step.keyboard` | Tastatur | Keyboard |
| `setup.warn.keyboard` (no reason reported) | HeliBoard er ikke tastaturet | HeliBoard isn't the keyboard |
| `setup.warn.keyboard.off` | HeliBoard er ikke slått på | HeliBoard isn't switched on |
| `setup.warn.keyboard.refused` | Fikk ikke velge HeliBoard | Couldn't pick HeliBoard |
| `setup.warn.keyboard.network` | HeliBoard ber om nett | HeliBoard asks for the internet |
| `setup.warn.keyboard.signer` | HeliBoard har feil nøkkel | HeliBoard has the wrong key |
| `setup.how.keyboard` (i, for `off` and `refused`) | I en pause: Skjermtastatur › HeliBoard: på. | In a pause: On-screen keyboard › HeliBoard: on. |
| `setup.how.keyboard.network` (i) | Vibb bruker telefonens eget tastatur til HeliBoard er uten nett igjen. | Vibb uses the phone's own keyboard until HeliBoard is offline again. |
| `setup.how.keyboard.signer` (i) | Fjern HeliBoard og installer den fra Apper. | Remove HeliBoard and install it from Apps. |
| `setup.step.keyboard_dictionary` | Ordbok | Dictionary |
| `setup.why.keyboard_dictionary` (i) | Forslag og retting på norsk. | Suggestions and corrections in Norwegian. |
| `setup.how.keyboard_dictionary` (i) | På telefonen: Åpne, OK, så Tilbake. | On the phone: Open, OK, then Back. |
| `setup.step.keyboard_languages` | Tastaturspråk | Keyboard languages |
| `setup.why.keyboard_languages` (i) | HeliBoard følger telefonens språk til noen endrer dem i HeliBoard. Hold inne mellomromstasten for å bytte. | HeliBoard follows the phone's languages until someone changes them in HeliBoard. Hold the space bar to switch. |
| `setup.how.keyboard_languages` (i) | Språk: legg til English (eller Norsk bokmål). | Languages: add English (or Norsk bokmål). |
| phone `setup_how_keyboard` | Skjermtastatur › HeliBoard: på. | On-screen keyboard › HeliBoard: on. |
| phone `setup_how_keyboard_dictionary` | Åpne, OK, så Tilbake. | Open, OK, then Back. |
| phone `setup_how_keyboard_languages` | Legg til English (eller Norsk bokmål). Hold inne mellomromstasten for å bytte. | Add English (or Norsk bokmål). Hold the space bar to switch. |
| phone `setup_keyboard_dictionary_fetching` | Henter ordboka … | Getting the dictionary … |
| phone `setup_keyboard_dictionary_failed` | Fikk ikke hentet ordboka. | Couldn't get the dictionary. |

The phone's flow shows the `keyboard` step only for `off` and `refused` with its "Åpne"; for `network` and `signer`
its line is the PWA's how-line and no "Åpne" (nothing to do on the phone). Nothing new on the kid's screens. Android's
own names on the how-lines ("Skjermtastatur", "Språk") are the emulator gate's to check against 14 and 16 and the
Jelly Star.

## 8. Tests (lean)

- `KeyboardTest`: `keyboardState` - each input missing, another signer, INTERNET requested, not an IME -> not
  verified with its reason; a throw or mid-update -> unknown, and the last decision kept (L6); `FLAG_INSTALLED`
  false reads not installed; the once-per-install rule in a window; the reading's cases (done, done in a window with
  another default, `off`, `refused`, `network`, `signer`).
- `EnforcementPlanTest`: **verified, not yet default or enabled, a time lock on -> HeliBoard not suspended** (H1);
  the hide set hidden outside windows only, in `extraPackages`, HeliBoard alone kept; not verified -> nothing
  hidden. `KeyboardTest` for the hide set: never a known keyboard declaring an accessibility service, never an
  allowlisted one, never an unknown IME package or TalkBack's (M1); Voice Typing hidden with no accessibility service
  enabled, kept with one (or unreadable), whatever it declares.
- The keyboard pass's order (a pure `keyboardSteps` list over a fake DPM): not verified while default -> unhide, then
  the fallback write, before the plan (M2, M4); verified -> the write before the plan's hide.
- `SetupStepsTest` (the contract rows), a `KeyboardDictionaryContractTest` (the constant equals the contract's hash
  and size); the observer's budget (5 a minute) and the retry delays.
- A source scan beside `AuroraStoreScanTest`: the keyboard pass precedes the suspend/hide loop in `apply()`; no other
  `setSecureSetting`.
- Server: the steps' rule and words (`setup_status::tests` runs every contract row), the route (a bad or unlisted
  hash 404 before any fetch; against a local stub as the other upstream tests do: the right file 200 with its length
  and bytes; one byte short, one too many or a wrong hash never completes; a 404 or a longer `Content-Length` upstream
  502; a third stream 503), `NEVER_GROUPED`, `off_home` (no row -> off; a parent's on-Home row wins).

## 9. Emulator rows (owner's OK first; jelly36 = 16, compat34 = 14; 17 source only - no API 37 image runs here)

On `jelly36` set `settings put secure show_ime_with_hard_keyboard 1` first (`hw.keyboard = yes` hides soft keyboards).

**Step 0 - probe before the build** (no Vibb needed; HeliBoard 4.2 from f-droid.org by `adb install`; 14 and 16;
the owner confirms Leipzig's licence (§2.3) the same day):
- P1: `settings put secure default_input_method helium314.keyboard/.latin.LatinIME` (the write DPMS makes): HeliBoard
  shows in a text field at once? `enabled_input_methods` before and after; HeliBoard's settings open on its wizard?
- P2: `pm hide com.google.android.inputmethod.latin`: Gboard leaves the enabled list and HeliBoard joins it?
  `selected_spell_checker` before and after; `pm unhide`: Gboard back switched off?
- P3: `am start -n helium314.keyboard/helium314.keyboard.settings.SettingsActivity2 -a android.intent.action.VIEW -d
  file:///data/local/tmp/main_nb.dict`, twice: once with HeliBoard switched on (after P2) - the dialog, its language
  preselected Norsk bokmål, OK, "hvo" suggests "hvordan"; once on a fresh HeliBoard not switched on (after P1 alone) -
  what shows: the dialog over the wizard, two dialogs, or none (M3).
- P4: Android languages Norsk bokmål + English, fresh HeliBoard data: the space bar switches nb / en.
- P5 (M4): HeliBoard the only enabled keyboard and the default, Gboard hidden (after P2) -> `pm hide
  helium314.keyboard`, then `pm unhide com.google.android.inputmethod.latin`: does Android make Gboard enabled and the
  default by itself (`resetDefaultEnabledIme`), and how long is there no keyboard? Then the order §3.2 uses: from the
  same start, `pm unhide` Gboard, `settings put secure default_input_method <Gboard's id>`, then `pm hide` HeliBoard:
  a keyboard at every moment?
- P6 (H1): HeliBoard the default and enabled, `pm suspend helium314.keyboard` (shell may need the debug DO's
  `setPackagesSuspended` if refused): does a text field still get a keyboard, or none?
A failed P1, P2 or P5's second order sends this design back before any code. **Run 2026-12-01 (emulator.md §6cz):
all three pass on 14 and 16; the findings are §14.**

**After the build** (Vibb provisioned, kiosk on, HeliBoard from the catalog):
- K1 (14, 16): ticking HeliBoard -> within the apply after its install, the default is HeliBoard, it is in the enabled
  list, a text field in Meldinger shows it; Device › Oppsett: `keyboard` done, the two optional rows quiet. Again
  with a bedtime rule on when it installs: HeliBoard not suspended (H1).
- K2 (14, 16; Q1 a): Gboard and Speech Services hidden (`dumpsys package` `hidden=true`), Android Accessibility Suite
  not hidden (M1), no switcher entry for Gboard or Voice Typing, HeliBoard's held space bar offers no other keyboard;
  `selected_spell_checker` empty (no spell checker, step 0). `dumpsys package com.google.android.tts` for whether it
  declares an accessibility service (the rule doesn't depend on it - noted). TalkBack on by the volume-key shortcut ->
  Speech Services unhidden within seconds, TalkBack speaks; TalkBack off -> hidden at the next apply.
- K2b observer (16): `adb shell settings put secure default_input_method <Gboard's id>` (Gboard unhidden in a pause
  first, then relocked) or picking Play services' autofill keyboard in the switcher -> HeliBoard back within a second,
  the log line; six writes in a minute -> the sixth left to the next apply and logged once. In a pause nothing is
  written back.
- K3 fail closed (16): HeliBoard unticked -> Gboard unhidden and written the default before HeliBoard is hidden or
  removed, a keyboard at every moment (M4), the steps gone; a HeliBoard signed with another key installed in a pause
  -> not verified: nothing written, Gboard stays, `keyboard` orange "HeliBoard har feil nøkkel". The fallback is
  Gboard by name, never Voice Typing (step 0's P5), and no mic indicator comes on.
- K4 windows (16): a pause unhides Gboard (switched off); the parent switches to Gboard in Settings; the pause keeps
  it and `keyboard` stays quiet (L5); the relock -> HeliBoard again, Gboard hidden. Adding a language in the pause
  switches Gboard on (step 0); the relock's hide switches it off again. A first install inside the setup
  hold -> HeliBoard the default, `keyboard` missing `off`; the flow's "Åpne" -> on-screen keyboard page, switched on,
  the step done; only then the Ordbok screen comes.
- K5 dictionary (14, 16): the flow's Ordbok › Åpne: the download line, HeliBoard's dialog with Norsk bokmål, OK,
  Back, "Gjort"; suggestions in Norwegian; the copy in `cache/keyboard/` gone after the flow resumes; nothing under
  the server's `data/` afterwards. The server stopped -> retries, then "Fikk ikke hentet ordboka"; "Åpne" works after
  it starts. On mobile data only it downloads too.
- K6 languages (16): `keyboard_languages` missing with Norsk bokmål alone, done after English is added; a long press
  on the space bar switches.
- K7 kid's side (16): the keyboard's settings key opens HeliBoard's settings in the kiosk (Q3 a), its links lead
  nowhere (no browser allowed). HeliBoard not on Home.
- K8 reboot (16): after a reboot, `default_input_method` unchanged, the first text field after unlock shows HeliBoard
  (direct-boot aware); Gboard still hidden. `am force-stop helium314.keyboard` -> the default back to HeliBoard at
  once (§3.2b).
- K9 (16, M2): a HeliBoard build that requests INTERNET (the catalog's held release approved by the parent, or a test
  build under the pinned key in the debug setup) -> Gboard unhidden and the default first, `keyboard` orange
  "HeliBoard ber om nett", HeliBoard never the default again until a release without it.
- Jelly Star (owner): K1, K2, K2b and K5 once on the real phone; `adb shell ime list -a -s` for its OEM keyboards (§3.3);
  whether Android 16's restricted-settings guard greys HeliBoard's switch on Settings' keyboard page (the `keyboard`
  step's `off` path) - if so, the how-line adds "App info › ⋮ › Tillat begrensede innstillinger".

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
  `PackageManager.ResolveInfoFlags` (33), FileProvider grants, `ContentResolver.registerContentObserver` on
  `Settings.Secure` (1) - all at or below 34. Step 0 ran on 14 and 16 (§6cz). HeliBoard is minSdk 21, targetSdk
  37 (HEAD).

## 11. Steps and size

1. Step 0 probe (§9) and the owner's licence check (§2.3) - **done 2026-12-01**.
2. Contract + server: steps, the streamed route, `NEVER_GROUPED`, the off-Home default, words, NOTICE - **S**.
3. Launcher: `Keyboard.kt`, `KeyboardRuntime.kt`, the keyboard pass and the plan, the observers, the readings, the
   flow's download and hand-off - **M**.
4. Runbook `docs/setup/heliboard.md`: Apps › add from F-Droid `helium314.keyboard`, Tillatt; in a pause or the setup
   hold, Oppsett › Ordbok › Åpne › OK › Tilbake, Tastaturspråk if listed. **S**.
5. Code QA, the gate (§9), a launcher RC and a server release (server first: the phone's step rows need it).

Total **M**.

## 12. Not chosen

- Writing `ENABLED_INPUT_METHODS` or `SELECTED_SPELL_CHECKER`: not on a Device Owner's list (§2.1).
- Setting HeliBoard's languages from the PWA: no way into HeliBoard (§2.4); restoring a prepared backup needs its file
  picker and wipes all its settings.
- Shipping the dictionary in the launcher APK (+7.6 MB in every self-update) or committing it to the repo (+7.6 MB per
  revision, binary in a public repo): the pinned fetch keeps neither.
- Rev 2's server cache (`data/keyboard/`, a background single-flight fetch, a prefetch on allow, 503 while fetching):
  the owner chose (b) on 2026-12-01 - the server keeps nothing of the file and fetches only when a phone asks.
- Q1 (b), Q2 (b) and Q3 (b): not chosen (§0).
- Hiding Play services' autofill keyboard: it is part of Play services (never hidden or suspended, `PLAY_NEVER_RESTRICT`);
  the observer (§3.2b) answers it instead.
- Letting Android pick the fallback keyboard: it picks Voice Typing with the mic live (step 0's P5).
- The legacy `main_nb.dict` (2014, no licence stated); the nb emoji dictionary (AGPL-3.0 + Unicode data, optional for
  HeliBoard's emoji search - can follow later); Nynorsk (`main_nn.dict`, CC BY-SA 4.0) - one more row in the contract
  if the owner wants it.
- Serving Google's glide library: its licence forbids it (Q2 b is by hand only).
- FlorisBoard instead (own experimental glide, Apache-2.0): the owner asked for HeliBoard; a keyboard swap later is
  this design with another package name.
- A per-phone switch for "the keyboard": nothing to choose per phone - ticking HeliBoard is the switch.
- Rev 1's hide-then-unhide nudge in a window (QA M3): racy on 17 and it took Gboard from a parent typing in a pause;
  the parent's one switch on the `keyboard` step does it.
- Hiding every IME package but HeliBoard (rev 1, QA M1): it reaches packages that are more than a keyboard (Android
  Accessibility Suite); a known list is enough for the privacy point.
- Hiding an unverified HeliBoard the parent keeps ticked: the allowlist is the parent's; Vibb only stops making it the
  keyboard and says why.

## 13. Revision 2 (the design QA of 966d7f535: 1 High, 4 Medium, 6 Low, nits - all taken)

Each finding was checked against the code or the sources first.
- **H1** (verified: `AppEnforcer.kt:606,666` read `enabledImes` before the pass; `EnforcementPlan.kt:241`, L285-287):
  the plan adds a verified HeliBoard to `inputMethods` itself (§3.2); `EnforcementPlanTest` row; P6; K1's bedtime run.
- **M1** (verified: TalkBack's braille keyboard lives in Android Accessibility Suite): a known keyboard list, never a
  package declaring an accessibility service, never an allowlisted keyboard (§3.3); K2.
- **M2** (verified: rev 1 wrote nothing when unverified, so HeliBoard stayed the default): unhide, then write the
  phone's own keyboard as the default; the step reads default AND verified with a reason, no by-hand path for an
  unverified keyboard (§3.2, §3.7, §7); K9.
- **M3** taken - the nudge is gone, the step reads default AND enabled, the dictionary waits for `keyboard` (`when`
  `keyboard_ready`), P3 also runs on a HeliBoard not switched on. One part of the finding is not so: HeliBoard's
  dictionary dialog *is* composed outside the welcome-wizard branch (HEAD `SettingsActivity.kt` L151-157, v4.2
  L145-151), so it shows - but over the wizard (v4.2: two dialogs), which is reason enough for the gate (§2.3).
- **M4** taken: the unhide and the fallback write come before anything that hides, suspends or removes HeliBoard
  (§3.2); P5 for both orders; Q1's cost line names the broken-update case and which recovery covers it (the parent's
  untick, through M2's path, remotely; else a pause and Android's Settings).
- **L1** taken: `fdroid::client()`, the 10-min overall and 60 s stall timeouts, the hash checked against the list
  before any IO, the exact size, a background single-flight fetch (rev 3 replaced it with a stream-through, §14) with a prefetch on allow and 503 + `Retry-After`
  at once (§3.5).
- **L2** taken: the off-Home default lives in `app_display::off_home` (no row = off), so every way into the allowlist
  gets it (§3.4).
- **L3** taken: Leipzig's terms say CC BY for the downloadable corpora (via the search index; the site itself is behind
  a bot wall); older third-party pages say CC BY-NC. An owner check before the build; NC means no dictionary (§2.3).
- **L4** taken: "the keyboard sends nothing to Google" (Q1).
- **L5** taken: a different default in a window reads done; orange only for `off`, `refused`, `network`, `signer`
  (§3.7).
- **L6** taken: a tri-state read, unknown keeps the last decision; `FLAG_INSTALLED` checked (§3.1).
- Nits: K8 checks `default_input_method` across the reboot; `keyboard_languages` accepts `no` beside `nb`.

## 14. Revision 3 (2026-12-01: the owner's answers, step 0's findings)

- **The owner's answers:** Q1 (a) only HeliBoard; Q2 (a) no swipe from Vibb (a parent may load Google's library by
  hand in a pause - nothing built); Q3 (a) the kid may open HeliBoard's settings. §0 marks them; §3.3b (Q1 b) and the
  Q3 (b) plan item are gone; §11's totals lose their (b) variants.
- **The licence:** checked by the owner - Leipzig's downloadable corpora are CC BY 4.0 (the site's own data and apps
  CC BY-NC); our dictionary is built from the downloadable corpora. The gate is gone; NOTICE.md and the phone's Open
  Source Licenses page credit it (§2.3).
- **The dictionary's path, the owner's (b):** the server no longer stores or caches the file - no `data/keyboard/`,
  no prefetch, no background fetch. The route validates the hash against the contract before any IO, fetches the
  pinned URL with `fdroid::client()` within 8 s, and streams it through with `Content-Length` = the contract's size,
  aborting past it and withholding the last chunk unless the size and SHA-256 match; 10 min overall, a 30 s stall;
  502 when Codeberg fails before the first byte; 503 + `Retry-After: 30` past two streams; `RouteClass::Long` at the
  edge. The phone downloads on any network (decided: the parent's tap, once), checks size and SHA-256, hands the file
  to HeliBoard through the FileProvider, and retries after 5/15/45 s (§3.5). §5, §6 and the server's tests follow;
  data-model.md is no longer touched.
- **Google Voice Typing (the owner's (a)):** `com.google.android.tts` joins the hide set except while any
  accessibility service is enabled (unreadable = kept); M1's literal per-package check runs on the known keyboards
  only, so it neither exempts Speech Services nor reaches TalkBack's package; an observer on
  `ENABLED_ACCESSIBILITY_SERVICES` applies at once (§3.3). Q1 (a)'s cost line names voice typing and TTS.
- **The default's observer (owner's item 4):** a `ContentObserver` on `DEFAULT_INPUT_METHOD` writes HeliBoard back at
  once while managed, verified and outside windows - debounced, at most 5 writes a minute, each logged (§3.2b). It
  answers Play services' autofill keyboard on the Jelly (`showInPicker=true`, never hideable), `pm clear` and
  `force-stop`. §12's "not chosen" observer (a Q1 (b) concern) is gone.
- **Step 0's findings taken:** the fallback write names Gboard (or AOSP's) explicitly - Android would pick Voice Typing
  and keep it (§3.2); §3.2's order is required (P5); with Gboard hidden there is no spell checker (§2.6, K2); the
  language switch is a long press on the space bar (§2.4, §3.6, §7); after the dictionary's OK the parent needs Back
  once (§3.5, §7's how-lines); adding a language in a pause re-enables Gboard and the relock's hide undoes it (§3.6,
  K4); `pm clear` / `force-stop` move the default and the observer or the next apply fixes it (§3.2, K8). The dialog
  over the wizard is one dialog and stores the file, so `keyboard_ready` stays for the wizard's sake (§3.5).
- **Smaller:** the `keyboard` reading names the verified-but-not-default case outside a window `refused`, and an
  unknown read or a package with no IME `null` (§3.7); `setup.warn.keyboard` is the line when no reason was reported;
  the contract gains only the `keyboard` input (`keyboard_ready` reads the `keyboard` reading, as `airplane_role`);
  HeliBoard's on-Home row is kept by the app page's save (§5); K2, K2b, K3-K8 updated (§9).

## 15. Code QA of 2911f5a24 (1 High, 1 Medium, 6 Low, 6 nits - all fixed)

Each was checked against the code first; all held.
- **H1** HeliBoard unticked: the sync started the catalog's silent uninstall before the apply, so Android could move
  the default (Voice Typing listening, Play services' autofill keyboard, nothing) before the pass saw HeliBoard as the
  default, and the observer wrote the gone HeliBoard back. Now (a) `MdmSyncWorker` holds HeliBoard's uninstall until
  after `AppEnforcer.apply` (`uninstallAfterApply`); (b) the pass also writes the fallback when not verified and Android
  already moved the default (`defaultMovedByAndroid`: unset, Voice Typing, Play services' keyboard, or an uninstalled
  package) after a HeliBoard Vibb had made the keyboard (the last decision verified, or a keyboard still hidden); the
  last decision is forgotten once that fallback is written for a HeliBoard that is gone; (c) the observer writes only
  while HeliBoard is installed.
- **M1** the hide set is built only when HeliBoard reads back as the default after the pass's write; otherwise nothing
  is hidden and the log says so.
- **L1** a throwing IME read is unknown (`imeReadFailed`), never "declares no IME".
- **L2** the signer is checked before the allowlist, so a HeliBoard under another key, relock-blocked out of the
  effective allowlist, reads `signer` (K3).
- **L3** `wanted` is cleared at the pass's start and in its catch; the id is set only at its end.
- **L4** the server's sends to the phone wait at most the stall timeout (and never past the deadline): a phone that
  stops reading frees its slot.
- **L5** the fallback the pass wrote is in `KeyboardPlan.fallback`, kept by the plan (a controllable Gboard isn't
  hidden right after it was made the default).
- **L6** before the fallback's write the pass waits (at most 2 s) for Android's IME list to have it, and logs the
  current keyboard after the write (`InputMethodManager.getCurrentInputMethodInfo`, API 34) for K3.
- Nits: `writeRefused` dropped (the reading reads the default); §3.1's prefs are device-protected; the busy test holds
  the real semaphore; the pass's order runs through `runKeyboardPass` over `KeyboardOps`, with a recording fake in
  `KeyboardTest`; `LockUpPlanTest`'s exemption is the one constant line; NOTICE.md (and the phone's licences page) name
  aosp-dictionaries' GPL-3.0 beside the word lists' CC BY 4.0.
