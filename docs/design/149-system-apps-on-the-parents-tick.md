# 149 - System apps not installed for the user, set up on the parent's tick

Status: design, 2026-11-30. Server + launcher + contract; server migration 0190, release server 0.99.0 first.
Checked against Android 14-17 docs; `enableSystemApp` measured on 14 and 16 by the rows in §7 (17 owed, no API 37 image).

## 1. The problem, and why 148 B was dropped

A system app on the phone but not installed for user 0 (an OEM setup wizard's skip, a `pm uninstall --user 0` debloat)
is reported today (`controllablePackages` reads with `MATCH_UNINSTALLED_PACKAGES`) and can be ticked, but nothing
appears. 148 B (3629d8083, d0b6956d8; reverted 82dfe4127/8a9cf1886) called `enableSystemApp` for every allowlisted
one; its code QA's M1: the first-heartbeat bootstrap (`device_api.rs`, `SAFE_DEFAULT_APPS`, `CALL_AND_TEXT_APPS`)
allowlists both Google's and AOSP's clock, camera, calculator, dialer and Messages by name, so it would install the AOSP
copy an OEM left out on purpose. The owner (2026-11-30): the phone says which apps are not installed, the PWA shows
them, and Vibb installs one only when the parent turns it on. Upstream did the same shape (kid-phone-server 42232bf78,
kids-launcher-mdm 1d0061377) but enables every allowlisted one - 148 B's flaw; not copied.

## 2. Decision: an explicit parent signal (option b), plus a bootstrap filter

**(a) "the bootstrap skips not-installed packages, so any allowlisted not-installed app is a parent's tick" is
rejected**: the owner's database already holds bootstrapped allowlists, and nothing on the server knows which of their
packages are not installed until a new launcher reports it - and that launcher applies (enables) before its first
report. No migration can tell a bootstrapped duplicate from a parent's tick. (a) would also make every future automatic
allowlist writer (the dialer's re-add, catalog evidence, the next one) an installer by accident.

**(b), chosen**: `device_policy.install_system_apps_json` (migration `0190_install_system_apps.sql`,
`ALTER TABLE device_policy ADD COLUMN install_system_apps_json TEXT`; NULL = none, no row changed). Written in one place
only, `devices::toggle_app`, in the same `BEGIN IMMEDIATE` transaction as its allowlist edit (`edit_allowlist_in`):
- **On** (the parent's switch on Device › Apps, the app page's Tillatt, Device › Music): the package is added - any
  package, whatever the last report says (a stale report can't lose the tick; the phone decides what is a system app
  that is missing). An add that only changes this set (the package already allowlisted) counts as `added` for
  `app_added_event`.
- **Off**: removed with the allowlist entry.
Never written by the bootstrap, `allow_installed_catalog_apps`, `calls::save_settings` or a migration. A corrupt value
is read as empty and logged (nothing installed: closed); the toggle's edit then fails like a corrupt allowlist does
(`AllowlistError::Corrupt`, nothing written).

**The policy** gains `install_system_apps: [String]`, always sent: the set intersected with the allowlist, in the
allowlist's order; `[]` for NULL, corrupt, or an unmanaged phone (NULL allowlist). `policy_json_keys_snapshot` and the
launcher's `PolicyResponse` (`installSystemApps: List<String> = emptyList()`) + `PolicyResponseCompatTest` in the same
commit. An older launcher ignores the key (`ignoreUnknownKeys`); the new launcher on an older server reads `[]`.

**The bootstrap** also leaves out a package reported `not_installed` (one `.filter`): a new phone's stored list then
names only apps it has (the Calls page's SMS-app count reads it too). Not needed for safety - (b) is - only for honesty.

**Un-ticking later**: the app is hidden (`setApplicationHidden`) like every app not allowed; Vibb never returns it to
"not installed for the user" (no DPM call does that; `packagesToUninstall` only ever names non-preinstalled apps,
`toggle_app`'s `removable`). It then reports as installed (hidden keeps `FLAG_INSTALLED`) and shows as any unticked
preinstalled app. Turned on again it is just unhidden; no second `enableSystemApp` (it isn't missing).

## 3. The report (contract `contracts/core/installed_apps_report.json`)

Two keys on each `installed_apps` entry, both left out when false (the `other_signer` pattern):
- `not_installed: true` - the package lacks `FLAG_INSTALLED` for this user (read in `collectInstalledApps`' existing
  `getPackageInfo`; the flag `otherSignerOf` already reads). Hidden-by-Vibb apps keep the flag, so never marked.
- `enable_failed: true` - only beside `not_installed`: this process asked `enableSystemApp` for it and the read-back
  still says not installed (148 B's `stayedOut`).
Server `InstalledApp`: `not_installed`, `enable_failed` as `bool` with `#[serde(default, skip_serializing_if =
"Not::not", deserialize_with = "lenient_true")]` - only `true` counts, anything else is installed / not failed (an
odd value never shows a false label or starts an install). `cap_installed_apps` keeps `enable_failed` only with
`not_installed`. Stored in `installed_apps_json` as today, no column. The contract file gains one entry with both keys;
the server's `tests::app_updates` and the launcher's `SyncScheduleTest` read it (its README row adds
"`not_installed` (149)").

## 4. The PWA (Device › Apps rows, the app page's head; `devices.rs`' first pass)

For a reported app with `not_installed`, the switch shows **on only when the package is allowlisted AND in the set**:
a bootstrapped duplicate already on a stored allowlist shows off, as what it is - not on the phone - and turning it on
is the parent's choice (§2). It stays in the stored allowlist (inert: the phone can't show an app that isn't there); no
heartbeat ever rewrites the parent's list. Every other row is unchanged (an installed app's switch = the allowlist).

| State | nb | en | Tone | Key |
|---|---|---|---|---|
| Present, not installed; switch off | Ikke installert | Not installed | quiet | `device.apps.not_installed` (exists) |
| Switch on, the phone hasn't installed it yet | Installerer … | Installing… | quiet | `device.apps.setting_up` (new) |
| The phone tried and it stayed out | Installeringen mislyktes | Install failed | orange (`install_failed`) | `device.apps.install_failed` (exists) |
| Installed | - | - | nothing (design 113) | - |

No (i): "Ikke installert" beside a switch, then "Installerer …", says it. The failure is orange because it is wrong,
not a choice; the parent's fix is off and on again (§5 clears the skip). Words rules checked: state words only, no
sub-line explaining, one new key, nb and en.

## 5. The phone (148 B's `server/SystemAppEnable.kt` brought back, changed)

- `systemAppsToEnable(requested, allowlist, parentChoice, keepOff, state)`: only packages in the policy's
  `installSystemApps` **and** the effective allowlist (`effectiveAllowlist`, the relock's blocked apps out - a block
  defers the install until it lifts), `FLAG_SYSTEM` without `FLAG_INSTALLED` (`MATCH_UNINSTALLED_PACKAGES`), not in
  `keepOff` (`plan.hide` + `packagesToUninstall`, kept as defence), each once. Nothing unless `parentChoice` (a fresh
  or `Ok` cached policy - never `Fallback` or `Apply(null)`).
- `enableAllowedSystemApps`: in `AppEnforcer.apply`, under its lock, before the package loop (so the plan's
  suspension holds at once - a time rule, an app group); `AppLoadHold.touch`, `dpm.enableSystemApp(admin, pkg)`, then
  the state read back (QA L2: AOSP drops `installExistingPackageAsUser`'s result). Installed: `Log.i` "Installed the
  allowlisted system app <pkg> for this user"; else `Log.w` with the exception's class and the package goes to
  `stayedOut`. Every throw caught; the apply goes on. No call-state read (142 M3).
- **`stayedOut` change**: each apply first drops from it every package not in `installSystemApps`, so the parent's
  off-and-on retries once; a restart retries too. Otherwise one try per package per process (no loop on an OEM that
  refuses). The report's `enable_failed` reads the same set.
- Every apply path that calls `apply` with `parentChoice` runs it (the sync, `applyCurrent`); the status report that
  follows a sync's apply carries the new state, so "Installerer …" lasts one sync (an SSE nudge after the toggle).
- **PACKAGE_ADDED**: the enable fires `LauncherApps.onPackageAdded` -> `enforceOnNewPackage`, which finds it allowed
  (or suspends it under a rule, as the loop did); no `enableSystemApp` there, no loop. Home's list refreshes from the
  same callback.
- **Android 14-17**: `enableSystemApp(ComponentName, String)` (API 18; DO/PO; throws `IllegalArgumentException` for a
  non-system package - filtered first) unchanged in 34-36 [docs]; 37 [assumed], row owed. `ApplicationInfoFlags`
  (API 33). Hidden apps never match; Android 17's exempt Settings never reaches this (it is installed).

## 6. Tests

Server: migration in `migrations_from_73_in_order` (automatic); the intake keeps `not_installed`/`enable_failed` only as
`true`, `enable_failed` only with `not_installed`; the bootstrap leaves out a `not_installed` safe default and writes
no set; `toggle_app` on adds to allowlist and set in one write, off removes both, a corrupt set fails with nothing
written; on for an already-allowlisted package fires one `app_added` event; the policy's `install_system_apps` = set ∩
allowlist, `[]` for NULL/corrupt/unmanaged; the catalog auto-allow and the dialer re-add never touch the set;
`policy_json_keys_snapshot`; the Apps page and app page in nb and en: off + "Ikke installert", on + "Installerer …",
orange "Installeringen mislyktes", an installed row says nothing (`nb_pages_have_no_english` covers the key).
Launcher: `SystemAppEnableTest` (148 B's, re-pointed: only requested ∩ effective allowlist, a bootstrapped allowlisted
package not requested is never asked, `parentChoice` false / null allowlist / `keepOff`, read-back and `stayedOut`, the
`stayedOut` prune); the report's two keys from a pure helper (left out when false; `enable_failed` only with
`not_installed`); `PolicyResponseCompatTest`; `SyncScheduleTest` on the contract.

## 7. Emulator rows (API 34 and 36; the owner's OK first)

| Row | Steps | Expect |
|---|---|---|
| E1 | `pm uninstall --user 0` the clock, then enrol (bootstrap) | allowlist without it; row off "Ikke installert"; no `SystemAppEnable` line |
| E2 | Old phone: the clock put on the allowlist by SQL (a pre-149 bootstrap), uninstalled for user 0; sync | still not installed, row off "Ikke installert" |
| E3 | Turn it on | "Installerer …", then `Installed the allowlisted system app`; `pm list packages --user 0` has it; on Home; row plain on |
| E4 | A time rule on, then turn it on (another not-installed app) | installed and suspended in the same apply |
| E5 | Turn it off, then on | hidden (`FLAG_INSTALLED` kept, row plain off); on: unhidden, no `enableSystemApp` |

## 8. Owner questions

1. **Un-ticked: hidden, never "not installed" again** (§2) - the same as every preinstalled app. Recommend yes.
2. **Duplicates already on a phone's stored list** show off ("Ikke installert") though stored as allowed (§4), rather
   than the server pruning the stored list from a report. Recommend the display rule: no heartbeat rewrites a
   parent's list.
3. **Any tick of any package records the signal** (the phone picks the missing system apps), not only a tick of a row
   reported "Ikke installert" - a stale report can't lose a tick. Recommend yes.
