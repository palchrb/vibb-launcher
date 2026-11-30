# 149 - System apps not installed for the user, set up on the parent's tick

Status: design rev 2, 2026-11-30 (design QA taken, §9). Server + launcher + contract; server migration 0190, release
server 0.99.0 first. Checked against the Android 14-17 docs only; nothing measured yet - `enableSystemApp` on 14 and 16
is to be measured by §7's rows (17 owed, no API 37 image).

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
only, `devices::toggle_app`, through a **new toggle-only edit** `set_parent_tick(conn, device_id, package, on)` run in
the same `BEGIN IMMEDIATE` transaction as the allowlist edit (`edit_allowlist_in`) - not inside `add_to_allowlist`,
which the catalog auto-allow shares (`device_api.rs` `allow_installed_catalog_apps`) and whose closure returns `false`
for a package already listed:
- **On** (Device › Apps' switch, the app page's Tillatt, Device › Music): the package is added - any package, whatever
  the last report says (a stale report can't lose the tick; the phone decides what is a missing system app). The edit's
  change flag counts a set-only change (the package already allowlisted), so `added` and `app_added_event` fire.
- **Off**: removed with the allowlist entry.
Never written by the bootstrap, `allow_installed_catalog_apps`, `calls::save_settings` or a migration. A corrupt value
is read as empty (logged; nothing installed: closed), and the next toggle overwrites it with a valid list.

**The policy** gains `install_system_apps: [String]`, always sent: the set intersected with the allowlist, in the
allowlist's order; `[]` for NULL, corrupt, or an unmanaged phone (NULL allowlist). `policy_json_keys_snapshot` and the
launcher's `PolicyResponse` (`installSystemApps: List<String> = emptyList()`) + `PolicyResponseCompatTest` in the same
commit. An older launcher ignores the key (`ignoreUnknownKeys`); the new launcher on an older server reads `[]`.

**The bootstrap** also leaves out a package reported `not_installed` (one `.filter`): a new phone's stored list then
names only apps it has. Not needed for safety - (b) is - only for honesty.

**A phone re-enrolled into its own row** (`device_api.rs`, the re-enrolment keeps `device_policy`) installs every
earlier tick that is missing at its first sync: consistent with "on = installs".

**Un-ticking later**: the app is hidden (`setApplicationHidden`) like every app not allowed; Vibb never returns it to
"not installed for the user" (the device owner's `PackageInstaller` uninstall could, but Vibb uses it only for the
server's `packagesToUninstall`, which never names a preinstalled app - `toggle_app`'s `removable`). It then reports as
installed (hidden keeps `FLAG_INSTALLED`) and shows as any unticked preinstalled app. On again it is just unhidden.

## 3. The report (contract `contracts/core/installed_apps_report.json`)

Two keys on each `installed_apps` entry, both left out when false (the `other_signer` pattern):
- `not_installed: true` - the package lacks `FLAG_INSTALLED` for this user (read in `collectInstalledApps`' existing
  `getPackageInfo`; the flag `otherSignerOf` already reads). Hidden-by-Vibb apps keep the flag, so never marked.
- `enable_failed: true` - only beside `not_installed`: the latest sync's own try (§5) asked `enableSystemApp` for it
  and the read-back still said not installed.
Server `InstalledApp`: `not_installed`, `enable_failed` as `bool` with `#[serde(default, skip_serializing_if =
"Not::not", deserialize_with = "lenient_true")]` - only `true` counts, so an odd value never shows a false label or
starts an install. `cap_installed_apps` keeps `enable_failed` only with `not_installed`. Stored in
`installed_apps_json` as today, no column. The contract file gains one entry with both keys; its readers are the
server's `tests::app_updates` and `tests::music` and the launcher's `SyncScheduleTest` (README row adds
"`not_installed` (149)").

## 4. The PWA: one rule, "allowed on this phone"

A pure helper `devices::allowed_on_phone(allowlist, ticks, installed) -> BTreeSet<String>`: the allowlist minus every
package the last report marks `not_installed` that isn't in the set. A bootstrapped duplicate on a stored allowlist is
then not allowed on any page - as what it is, not on the phone - and turning it on is the parent's choice (§2). The
stored allowlist keeps it (inert: the phone can't show an app that isn't there); no heartbeat rewrites the parent's
list. Every page that lists or counts allowed apps uses it:
- `devices::app_rows` (`AppRows.allowed` and each row's `checked`): Device › Apps' rows and groups, the app page (its
  head's Tillatt and its cards read the row), the lock-screen media card (`checked`);
- `schedules::scope_apps` (`allowed`): the time-rule Exceptions and App groups' offer (`app_groups::offer`);
- `calls::call_report`'s findings (the dialer and SMS app "not allowed", "SMS app allowed" - role holders are installed,
  but one rule everywhere);
- `logins::chrome_ticked`.
`attention.rs`'s relock counts and `notification_listeners::known_packages` keep the stored list (they never show an
app as allowed). A tick made before 149 of an app that is not installed isn't in the set: that row shows off, and the
parent turns it on again - the first time Vibb can act on it.

| State | nb | en | Tone | Key |
|---|---|---|---|---|
| Present, not installed; switch off | Ikke installert | Not installed | quiet | `device.apps.not_installed` (exists) |
| Switch on, the phone hasn't installed it yet | Installerer … | Installing… | quiet | `device.apps.setting_up` (new) |
| The phone's last sync tried and it stayed out | Installeringen mislyktes | Install failed | orange (`install_failed`) | `device.apps.install_failed` (exists) |
| Installed | - | - | nothing (design 113) | - |

No (i): "Ikke installert" beside a switch, then "Installerer …", says it. The failure is orange because it is wrong,
not a choice; every sync tries again (§5), so it clears by itself once the phone can. Words rules checked: state words
only, no sub-line explaining, one new key, nb and en.

## 5. The phone (148 B's `server/SystemAppEnable.kt` brought back, changed)

- `systemAppsToEnable(requested, allowlist, state)`: only packages in the policy's `installSystemApps` **and** the
  effective allowlist (`effectiveAllowlist`, the relock's blocked apps out - a block defers the install until it
  lifts), `FLAG_SYSTEM` without `FLAG_INSTALLED` (`MATCH_UNINSTALLED_PACKAGES`), each once. No `keepOff`: that
  intersection is the guard (`packagesToUninstall` never names a system app; a hidden app is installed).
- **When**: only in a sync's apply (`fromSync`) of a policy carrying the parent's choice (fresh or `Ok` cache - never
  `Fallback` or `Apply(null)`), in `applyHeld` under AppEnforcer's lock, right after the device-owner check and
  **before** `TimeRulesRuntime.currentLock`, `controllablePackages` and the plan - so an app installed now is planned
  like any other (a clock installed at bedtime: `ClockApp.systemClocks` queries without `MATCH_UNINSTALLED_PACKAGES`,
  `ClockApp.kt`, and now sees it). Never in `applyCurrent` or `enforceOnNewPackage`.
- **How**: `AppLoadHold.touch`, `dpm.enableSystemApp(admin, pkg)`, then the state read back (148's QA L2: AOSP drops
  `installExistingPackageAsUser`'s result). Installed: `Log.i` "Installed the allowlisted system app <pkg> for this
  user"; else `Log.w` with the exception's class. Every throw caught; the apply goes on. No call-state read (142 M3).
- **No skip set** (148 B's `stayedOut` and any prune are gone): every sync tries each missing requested app again, so a
  parent's off-and-on, a reboot or an OEM that later allows it all just work. The packages that stayed out in this
  sync's try replace a process-held `lastEnableFailed` set, which that sync's status report reads for `enable_failed`.
  No loop: a refused enable sends no broadcast, and a success leaves the app installed (not asked again).
- **PACKAGE_ADDED**: a success fires `LauncherApps.onPackageAdded` -> `enforceOnNewPackage`, which finds it allowed (or
  suspends it under a rule); Home's list refreshes from the same callback. The status report after the sync's apply
  carries the new state, so "Installerer …" lasts one sync (the toggle's SSE nudge starts it).
- **Android 14-17**: `enableSystemApp(ComponentName, String)` (API 21; device or profile owner; throws
  `IllegalArgumentException` for a non-system package - filtered first) is unchanged in 34-36 by the docs; 37 assumed.
  `ApplicationInfoFlags` API 33. All to be measured (§7).

## 6. Tests

Server: migration in `migrations_from_73_in_order` (automatic); the intake keeps `not_installed`/`enable_failed` only as
`true`, `enable_failed` only with `not_installed`; the bootstrap leaves out a `not_installed` safe default and writes
no set; `toggle_app` on adds to allowlist and set in one transaction, off removes both, on for an already-allowlisted
package changes the set and fires one `app_added` event, a corrupt set is overwritten; the catalog auto-allow and the
dialer re-add never touch the set; the policy's `install_system_apps` = set ∩ allowlist, `[]` for NULL/corrupt/
unmanaged; `policy_json_keys_snapshot`; `allowed_on_phone` (pure); a bootstrapped `not_installed` duplicate is off on
Device › Apps, the app page, the Exceptions, App groups' offer, the Calls findings and the lock-screen card, and on once
ticked; the rows in nb and en: off + "Ikke installert", on + "Installerer …", orange "Installeringen mislyktes", an
installed row says nothing (`nb_pages_have_no_english` covers the key).
Launcher: `SystemAppEnableTest` (148 B's, re-pointed: only requested ∩ effective allowlist, a bootstrapped allowlisted
package not requested is never asked, `parentChoice` false / null allowlist / relock-blocked, the read-back, a failure
retried next call, `lastEnableFailed` replaced per try; a source check that the call sits before `currentLock` and is
gated on `fromSync`); the report's two keys from a pure helper (left out when false; `enable_failed` only with
`not_installed`); `PolicyResponseCompatTest`; `SyncScheduleTest` on the contract.

## 7. Emulator rows (API 34 and 36; the owner's OK first)

| Row | Steps | Expect |
|---|---|---|
| E1 | `pm uninstall --user 0` the clock, then enrol (bootstrap) | allowlist without it; row off "Ikke installert"; no `SystemAppEnable` line |
| E2 | Old phone: the clock put on the allowlist by SQL (a pre-149 bootstrap), uninstalled for user 0; sync | still not installed; off on Apps and in a rule's Exceptions |
| E3 | Turn it on | "Installerer …", then `Installed the allowlisted system app`; `pm list packages --user 0` has it; on Home; row plain on |
| E4 | Bedtime on, then turn on another not-installed app | installed and suspended in the same apply |
| E5 | Turn it off, then on | hidden (`FLAG_INSTALLED` kept, row plain off); on: unhidden, no `enableSystemApp` |

## 8. Owner questions (the design QA agrees with all three recommendations; the owner, 2026-11-30: yes to all three)

1. **Un-ticked: hidden, never "not installed" again** (§2) - the same as every preinstalled app. Recommend yes.
2. **Duplicates already on a phone's stored list** are not allowed on any page (§4's one rule), rather than the server
   pruning the stored list from a report. Recommend the rule: no heartbeat rewrites a parent's list.
3. **Any tick of any package records the signal** (the phone picks the missing system apps), not only a tick of a row
   reported "Ikke installert" - a stale report can't lose a tick. Recommend yes.

Answered 2026-11-30, yes to all: (1) an app turned off is only hidden, never returned to not-installed; (2) bootstrapped
duplicates count as not allowed on every page through the one rule, and the stored list is never pruned; (3) any tick
of any package records the signal.

## 9. Design QA (rev 1 e777ea6c2: 0H 2M 4L, 4 nits - all taken)

- M1: "shows off" covered only the Apps rows -> one helper `allowed_on_phone` and its call sites (§4).
- M2: `stayedOut` and its prune could miss an off->on between syncs and keep an orange line -> no skip set; every sync
  apply tries, `enable_failed` from that sync's try (§5).
- L1: a new toggle-only set edit, not `add_to_allowlist`; its flag counts a set-only change (§2). L2: enable before the
  lock, `controllablePackages` and the plan; `keepOff` dropped (§5). L3: re-enrolment into its own row (§2). L4:
  nothing measured yet; API 21.
- Nits: a corrupt set is overwritten by the next toggle; `tests::music` reads the contract; the device owner's uninstall
  reworded; pre-149 ticks of a missing app show off until ticked again (§4).

## 10. Code QA (d48488749: 0H 0M 4L, 4 nits - all taken)

- L1: a third-party app missing for the user (archived, `pm uninstall -k --user 0`) was reported `not_installed` and,
  ticked, said "Installerer …" for good -> the intake keeps `not_installed` (and `enable_failed`) only on a
  `preinstalled` app (`device_api::cap_installed_apps`), the one place every reader goes through.
- L2: a fallback sync emptied `lastEnableFailed` -> only an apply with the parent's choice (a try) replaces it. A new
  process's report-only post (Flymodus) before its first sync still reports none: the orange line returns at the
  next sync's try.
- L3: "on" for an app already allowed (a stale tab after the upgrade) recorded a tick and told the parents ->
  `app_added` for a tick-only change only when the last report had the app `not_installed`.
- L4: the sync's `lockKey` is computed before the apply's install, so an app installed at bedtime costs one more full
  apply at the next check. Harmless; left as it is.
- Nits: the Web Filter's bypass lines read `allowed_on_phone`; the SMS re-add and Element X's check skip a
  `not_installed` package; a not-installed Chrome is absent on the Sign-in page (as a Chrome the phone doesn't have:
  the role may be on, with the page's "Chrome isn't on the phone"); the Apps tab's count calls `on_phone`; a
  behavioural test of the dialer and SMS re-add.
