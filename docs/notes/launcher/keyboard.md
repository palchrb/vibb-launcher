# HeliBoard as the phone's keyboard (design 154)

Design: `docs/design/154-heliboard-made-easy.md` (rev 3). Code: `keyboard/` (`Keyboard.kt` pure, `KeyboardRuntime.kt`,
`KeyboardDictionary.kt`), `server/EnforcementPlan.kt`'s `keyboard` input, the pass in `AppEnforcer.applyHeld`, the
three setup steps (`setup/`). Tests: `KeyboardTest`, `KeyboardDictionaryContractTest`, `SetupStepsTest`.

## The rule

- **Verified** (`keyboardState`): apps managed (an allowlist), HeliBoard (`helium314.keyboard`) installed for this
  user, in the effective allowlist, signed with the catalog's pin (`catalogPins()`; no pin = another signer), no
  `INTERNET` requested, an IME declared (its id read from its `android.view.InputMethod` service). A throw, an
  unreadable pin store (`catalogPinsOrNull()` `null`, `CatalogPin.Unreadable`; design 164 A-D2) or an
  update in flight (`PACKAGE_REMOVED` with `EXTRA_REPLACING`, no `PACKAGE_REPLACED` yet, at most 2 min) is unknown and
  keeps the last decision made for this install (`keyboard` prefs, device-protected: an apply may run before unlock);
  unknown with none acts on nothing.
- **The pass** (`KeyboardRuntime.beforePlan`, before `computeEnforcementPlan` and its loop): verified outside a window
  -> `setSecureSetting(DEFAULT_INPUT_METHOD, HeliBoard)` when it differs (read back; a refusal is logged and read as
  `refused`); verified in a window -> written once per HeliBoard install (`written_install`), so a parent's own pick in a
  pause stands; **not verified while HeliBoard is the default -> the hidden keyboards unhidden, then Gboard (else AOSP's)
  written by name** - never Voice Typing, never left to Android (step 0's P5: it picked Voice Typing with the mic on).
  The same when Android already moved the default (unset, Voice Typing, Play services' keyboard, an uninstalled
  package) after a HeliBoard Vibb had made the keyboard; the sync holds HeliBoard's catalog uninstall until after the
  apply, so an untick writes the fallback first (code QA H1). The fallback's write waits up to 2 s for Android's IME
  list, and the plan keeps it (`KeyboardPlan.fallback`). The others are hidden only once HeliBoard reads back as the
  default. Only `KeyboardRuntime` writes a secure setting (`KeyboardTest`'s scan).
- **The plan** (`KeyboardPlan`): a verified HeliBoard is in `neverRestrict` whatever Android's state (H1: a time lock
  never suspends it in the pass that makes it the keyboard). While it is verified, apps are managed and no window is
  open, the hide set is hidden (and suspended): Gboard and AOSP's keyboard unless one declares an accessibility service
  itself (M1, literal, per package) or the parent allowed it; **Speech Services by Google** (`com.google.android.tts`,
  Voice Typing and the TTS engine) unless any accessibility service is enabled (unreadable = kept) - its own rule, not
  M1. **Design 164 A-D1: the hide set lifts only on a definite reason** (`keyboardHideDecision`): Hide as above;
  Lift (the candidates visited and unhidden) while unmanaged, in a window, with HeliBoard definitely not verified, or
  once a run of refusals has had its retry; Hold otherwise - an unknown read with no last decision, or a refused write
  of HeliBoard before the run lifts. The run (`RefusalRun`, `keyboardRefusals`, in memory): the passes whose own write
  didn't read back; it lifts at two or more refusals 30 s after its first (`RefusalRun.lifts`), ends on a write that
  reads back or a lift for another reason, and a refusal 5 min after the last starts a new one. Its retry apply
  (`refusalRetryDelay`) is scheduled again whenever the run still holds and none is pending. Held candidates go into `KeyboardPlan.hold`, out of `extraPackages`, and the
  loop skips them (`EnforcementPlan.keyboardHold`): neither hidden nor unhidden. Every installed candidate not held
  is in `extraPackages`, so a pause unhides them (the standing rule; they come back
  switched off or still on - hiding doesn't always disable an IME, §6da L2) and the relock hides them again. TalkBack's package is never on the list. Play services' autofill
  keyboard can't be hidden (Play services).
- **Boot and shutdown** (design 164 A-D6). HeliBoard isn't direct-boot aware, so before the first unlock Android's input
  method service starts a direct-boot keyboard, Gboard; a hidden Gboard crashes then ("Gboard has stopped" at every
  boot). Vibb runs nothing before the unlock, so: at `ACTION_SHUTDOWN` (BootCover's receiver, last, its own try)
  `KeyboardRuntime.atShutdown` unhides and unsuspends every hidden candidate; the default stays HeliBoard. A pass while
  shutting down holds a visible candidate (`Hold(shutdown)`). After the boot's first unlock (`unlockedAtElapsed` with
  `AndroidLock.firstCeStartOfBoot`) a visible candidate's hide waits `KEYBOARD_BOOT_HOLD_MS` (60 s, `Hold(boot)`), so
  the boot broadcasts queued to Gboard at the unlock reach it while visible (a hide before them crashed it: uptime
  20.9 s and 33.3 s, the unlock near 17 s); one `boot_settle` apply at the hold's end hides it. The hold
  (`keyboardHideWait`) only delays a Hide: it never lifts, a window or another reason wins, and with every candidate
  hidden it does nothing. If Android left Gboard the default after the direct-boot pick, the first pass after the unlock
  writes HeliBoard back (verified, outside a window). A flat battery's shutdown is Android's own and sends it; a hard cut
  without it (a kernel crash, a forced reset) leaves them hidden: the dialog can come once at that boot.
- **The observers** (`KeyboardRuntime.watch`, from `Application`'s unlocked tail): `DEFAULT_INPUT_METHOD` moved while the
  last apply wanted HeliBoard (verified, managed, no window) -> written back at once after 500 ms, at most 5 writes in
  any 60 s (`observerWriteAllowed`), each logged, the sixth logged once and left to the next apply. In a window it does
  nothing. `ENABLED_ACCESSIBILITY_SERVICES` changed -> an apply (TalkBack on by the volume keys gets its voice back);
  HeliBoard's `PACKAGE_REPLACED` -> an apply. `enforceOnNewPackage` sends HeliBoard and the candidates to the full apply,
  except a candidate's `onPackageAdded` within 10 s of our own unhide of it (`OwnUnhide.mark` right before the pass's or
  the loop's unhide, `ownUnhideEcho`; design 164 A-D3) - no echo apply.
- **The pass's log line** (design 164 A-D4, tag `Keyboard`, package names only): `Pass: policy <kind>, state
  verified|unknown|not:<why>, default <package>, hidden [<candidates hidden before the pass>], hide|hold|lift (<reason>)`.

## What step 0 showed (emulator.md §6cz, 14 and 16)

- The write binds HeliBoard at once; Android adds it to the enabled list only at the next IME rebuild (a hide, an
  unlock) - so a first install in a window reads `off` until the parent switches it on (the `keyboard` step's page).
- With Gboard hidden there is no spell checker at all (Android doesn't pick HeliBoard's, a non-system one).
- Adding a language re-enables an unhidden Gboard; the relock's hide undoes it.
- `pm clear` or `am force-stop` of HeliBoard moves the default; the observer writes it back.
- A suspended HeliBoard still types (P6).

## The readings (the report's `setup`)

Present only while HeliBoard is installed: `keyboard` (true when verified, the default and enabled; true in a window with
another default; false with `keyboard_why` `off`, `refused`, `network` or `signer`; `null` unknown or not an IME),
`keyboard_languages` (`LocaleManager.getSystemLocales()` has nb/no and en). The dictionary is the parent's tick.

## The dictionary (§3.5)

The flow's Ordbok › Åpne downloads `GET /api/devices/keyboard/dictionaries/{sha256}` (the server streams it through from
Codeberg, stores nothing) to `cacheDir/keyboard/` on any network, checks size and SHA-256 against
`KEYBOARD_DICTIONARY_NB` (pinned to `contracts/core/keyboard_dictionary.json`), retries after 5/15/45 s (a 503's
`Retry-After` when longer), then hands it to HeliBoard's `ACTION_VIEW` through the `.share` FileProvider's `keyboard`
path. The copy goes when the flow resumes and before every download. The parent: OK, Back, Gjort.
