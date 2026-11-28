# Server notes: launcher-ui

Moved verbatim from server/CLAUDE.md on 2026-10-19; the core file's 'Where the rest is' lists every note.

## Launcher UI, contact photos, airplane mode (handy step 5, design `docs/design/05-ui-photos-i18n.md`, at the monorepo root)

- **Contact photos** (`src/photos.rs`, migration `0024`): upload per contact on the calls page (`POST /devices/{id}/contacts/{cid}/photo`, multipart field `photo`, route body limit ~10 MB; remove: `.../photo/remove`), scoped to the device (404 otherwise) but stored on the global `contacts` row (`photo_hash`), so every device with the contact gets it and is nudged. Never stored as sent: decoded with the pure-Rust `image` crate (already in the tree via `totp-rs`'s QR feature; we enable `jpeg`/`webp`; format sniffed from the bytes, limits 8000 px / 256 MiB), EXIF orientation applied, cut to a square (centred, or since 0123 the parent's view in the kept original, below), shrunk to ≤ 512 px, re-encoded JPEG q85 - which drops all metadata (EXIF/GPS). Decoding is capped at 40 MP / 8000 px a side / 128 MiB, only the ≤ 512 px crop is copied and rotated, and `photos::process_limited` runs one upload at a time on a blocking thread. Store + `photo_hash` commit and `prune`/`recover_missing` share one file lock (`photos::lock_files`), so a prune can't delete a just-stored photo (QA step 5 #2/#3). Files: `AppState.photo_dir` (`data/contact_photos/<sha256>.jpg`, a temp dir in tests). `photos::prune` deletes unreferenced files after replace/remove/contact remove/device delete. Backups include the photos (`contact_photos/<hash>.jpg` in the zip); the root restore script still swaps only the DB, and at startup `photos::recover_missing` extracts missing referenced photos from `data/backups/*.zip` (hash checked) and sets `photo_hash = NULL` for any it can't find. Admin thumbnails: `/contact-photos/{hash}` (session).
- **The kept original** (migration `0123`, 2026-11-03; the user's "Ja takk" to QA photo-crop M2): an upload is also kept as a downscaled original for re-cropping - `photos::process_contact`: decoded within the same limits, shrunk (`imageops::thumbnail`) to `photos::original_size` (never enlarged; at most 2048×1536 pixels in all, applied last, so a square photo is 1774×1774; the long side at most 2048 px, unless that squeezes a panorama's short side below 1024 - then the short side up to 1024 and the long side past 2048, within the pixels: 8000×1000 is kept at 5017×627), turned upright from EXIF, flattened on white and re-encoded as JPEG q90, so it has **no location (GPS), camera or other metadata**; it is **never sent to the phones** (no policy names it, the device API serves only the square). The square is cut from it (`photos::view_square`, at most 512 px, q85) at the parent's view and stored as the contact's photo exactly as before. `contacts.photo_original_hash` + `contacts.photo_view` (`"x,y,w,h"`: the square's left, top and side as fractions of the original's width and height, `photos::View`; stored snapped to the pixels cut), both NULL for a photo from before 0123 and cleared with the photo (remove, a lost square in `recover_missing`). The view is validated on the original: four finite numbers, inside it, square, and at least `photos::MIN_VIEW_SIDE` (228 px, the 76 dp circle at 3x; cover only for a smaller original), each within 2 px of slack - anything else is the 400 with the reason under the photo (`device.calls.crop.*`) and nothing changes; no view (no JS) is cover, centred. Files: `photos::CONTACT_ORIGINALS` in `AppState.photo_original_dir` (`data/contact_photo_originals/<sha256>.jpg`), its own directory but the contact photos' lock (`photos::lock_files`): an upload stores both files and commits all three columns in one hold; `photos::prune` prunes both stores (a referenced original stays, an unreferenced one goes); backups carry `contact_photo_originals/<hash>.jpg`, stored in the zip as they are (a JPEG doesn't compress further; 0.5-1.5 MB each, so a zip grows by about 1 MB per contact with a photo - DEPLOY.md, "Backups"), and `recover_missing` puts them back (a lost original forgets the original and view, the square stays; a lost square clears all three, tested). An original lost while the server runs: the adjust's `<img>` fails and the cropper adjusts the stored square instead (`data-photo-square`); a re-cut posted for it forgets the original under the lock and answers `device.calls.crop.original_lost` (QA photo-original L2). Saving an adjust without a move (the re-cut's snapped view equals `photo_view`) commits nothing and nudges no phone (L1). The kept original's markers are pinned: only APP0, DQT, SOF0 and DHT before the scan (no APPn, no COM). Served to the signed-in parent only: `GET /contact-photos/original/{hash}` (`calls::view_photo_original`) behind `require_full_auth` like every page, only while a contact with a photo names that hash (else 404), `Cache-Control: private, no-store`, never on the phones' listener (`tests::listeners`). The privacy line is the Contacts group's footer (`device.calls.photo_privacy`: kept without location or camera data, in the backups too, never sent to the phones). The refusals of every picture upload (contact photos, wallpapers, music covers, the phone's own picture) are i18n since this round: `PhotoError::key`/`text(lang)`, `photo.error.*` with the limits filled in from the constants (QA photo-original M1).
- **The parent picks the crop** (`static/photo-crop.js`, 2026-11-03; the user: "jeg ønsker at forelderen selv velger utsnittet i PWA"): on Device › Calls a chosen photo opens a dialog (`[data-crop-dialog]` in `device_calls.html`, outside `<main>`) instead of uploading: the photo in a square frame under a veil with the phone's circle cut out (the square's inscribed circle, as the launcher's `centerCrop` 76 dp avatar shows it), drag to move, pinch / the slider / the wheel / + and - to zoom (from cover, the shorter side across, to 4x), the arrow keys to move; the page behind is `inert`, a focus trap, Escape cancels. The zoom stops where the square is 230 px of the original the server will keep (`originalSize`, the mirror of `photos::original_size`, from `data-original-*`; the server's floor is 228). Save puts the square into the form's hidden `view` (`"x,y,w,h"`, fractions of the upright photo, `viewText`) and calls the hooked `form.submit()` with the picked file itself: the same route, the same redirect to `?open=<id>#contact-<id>` with scroll-restore keeping the row where it was (no jump), the same 400 page with the reason under the photo; the server keeps the original and cuts the square. A photo past the server's upload or decoder limits (`data-max-bytes`, `data-max-input-*`: over 10 MB, 8000 px or 40 MP, a 12 MB 48 MP iPhone JPEG) goes up as its copy instead - the whole photo at the original's size, drawn here shrunk by halves with `imageSmoothingQuality = "high"`, JPEG 0.95, put into the file input with `DataTransfer` - so it is still accepted. Cancel empties the input. "Adjust crop" (`data-photo-adjust`, hidden until the script shows it) opens the kept original (`/contact-photos/original/{hash}`, `data-photo-original`) at its saved view (`data-photo-view`, `viewOf`): it zooms out to cover and in to the same 230 px limit, and Save sends only the new `view` with `original` and an empty file - the server checks `original` is still the contact's (else "the photo was replaced meanwhile", 400) and cuts again from it (`photos::recut`), so a re-crop can widen again with no generation loss. A photo stored before 0123 has no original: its adjust opens the stored square, a refinement of it that only zooms in while the square stays at least 230 px, and uploads the new square (drawn here at most `data-side`) as the file - the server keeps that square as the original from then on. The picked file is shown from a `blob:` URL, so `ADMIN_CSP`'s `img-src` has `blob:` (only same-origin script can make one; design 33). The picture is decoded by an `<img>` (`decode()`), which applies EXIF orientation in Chrome 81+, Firefox 77+ and Safari 13.1+, and drawn once into a working canvas of at most 8 MP (by area, so a banner keeps its short side), so a 10 MB photo doesn't stall the drags; a file the browser can't decode goes up as it is with no view and the server says why (or cuts cover, centred). Known and accepted (QA photo-original L8): the zoom limit is in the kept original's pixels and a square is never enlarged, so a deep zoom stores less than 512 px - at 4x of a 4:3 photo the square is 1536 / 4 = 384 px (v1 cut it from the up-to-8 MP working copy: 512). Still above the 228 px the 76 dp circle needs at 3x; only a phone surface drawing the photo larger than about 128 dp would see it. Without JS, canvas `toBlob` or a settable file input the script does nothing and the input autosaves as before (the script removes its `data-autosave` only where it takes over); the server then keeps the original with a centred view. The phones and the device API are unchanged. Tests: `jstest/photo-crop.test.js` (the maths, the original's size, the view's text, and the dialog with a fake canvas: a picked photo's view, the over-limit copy, an adjust's start at the saved view and zoom out), `photos::tests` (the view's validation, the original's size, the 512 cut and the re-cut), `tests::launcher_ui::the_original_is_kept_and_the_square_cut_at_the_view` (orientation before the view, the re-cut, refusals, remove), `an_original_is_never_served_to_a_device` (and prune), `backups_carry_photos_and_a_restore_gets_them_back`, `photo_is_reencoded_and_reaches_the_device` (the adjust control, the dialog's attributes and words).
- **Device API**: `call_policy.contacts[].photo` (hash or null); `GET /api/devices/contact-photos/{hash}` (bearer) serves it only when a contact on *this* device has that hash (invalid hash, other device's contact, missing file: 404).
- **`launcher_ui`** (always sent): `{language: "system"|"nb"|"en", home_columns: 3|4, clock_format: "system"|"24"|"12", wallpapers: [...]}` (wallpapers since step 8, clock_format since design 34 P12) from `device_policy.launcher_language`/`home_columns`, set on the phone's Home Screen page (`/devices/{id}/home`, design 31 step 5; `POST /devices/{id}/launcher`, one form, 400 on unknown values). The launcher applies the language with the per-app locale API. Server text stays English (PWA i18n is a later step).
- **Hardening**: ninth switch `disallow_airplane_mode`, **default off** (the family travels).
- **Status** `notification_listener_enabled` (`device_status` column): `false` shows "Notification access off" on Home Screen (the adb command behind its ⓘ) and an Attention row (no device-owner API grants notification-listener access).
- **Clock format** (design 34 P12, migration `0075_clock_format.sql`): `device_policy.clock_format` `'system'|'24'|'12'` (default `'system'`, CHECK), the "Clock" select (Follow the phone / 24 h / 12 h) in Home Screen's launcher form, sent as `launcher_ui.clock_format` (always; `models::clock_format` maps anything stored that isn't one of `CLOCK_FORMATS` to "system"). The launcher writes Android's `TIME_12_24`, so the status bar and every Vibb clock show the same. `POST /devices/{id}/launcher` with an unknown or missing `clock_format` is a 400. Status `clock_format_applied` (`device_status` column, true/false/NULL; NULL = "Follow the phone"): `false` while the policy asks for 24 h or 12 h shows "Clock format not applied" above the Language group (`device_pages::clock_format_note`, the adb grant `appops set ... WRITE_SETTINGS allow` and the Settings path behind its ⓘ); no Attention row. Tests: `tests::launcher_ui::clock_format_*`, `the_clock_format_column_takes_only_its_three_values` (the CHECK), `device_pages` (the form, the redirect table), `policy_json_keys_snapshot`'s `ui_keys`, `music_spotify::migrations_73_to_95_in_order` (the migration order).
- **The same app-op for touch sounds** (launcher round 9 §4): kid Settings' "Touch sounds and vibration" (Home Screen's fifth Quick control, `QUICK_CONTROL_TOUCH` = 16, off on a new phone - see `play-and-updates.md`) writes `SOUND_EFFECTS_ENABLED` / `HAPTIC_FEEDBACK_ENABLED` through the same "Modify system settings" grant; without it the kid sees the switches read-only. Since 2026-10-24 the grant itself is reported (`write_settings_granted`, `device_status` column, migration 0090): About This Phone's "Modify system settings" row, after the battery's - "Allowed", or "Not allowed" with the on-phone path (Vibb One's Settings › Pause all restrictions › Modify system settings) and adb as the shortcut (`device_pages::WRITE_SETTINGS_STEPS`, also the clock warning's ⓘ); NULL shows nothing (`tests::play::write_settings_grant_is_stored_and_shown`). With the bit off by default the parent ticks it after granting, as the group's ⓘ says (`docs/setup/android-settings.md`).
- The device page's latest status breaks `reported_at` ties by `id` (two reports in one second).

## Wallpapers (handy step 8, design `docs/design/08-ui-polish.md`, at the monorepo root)

- **Data** (migration `0028`): `wallpapers` (`kind` color/gradient/image, `colors` JSON hex list, `image_hash`, `label`, `sort`, `builtin_key` for the six built-ins navy/forest/plum/green/sky/sunset - navy is id 1 -, `lock_screen` opt-in per photo) and `device_wallpapers` (cascades on device and wallpaper delete). Every device gets the built-ins (existing rows in the migration, new ones by the `devices_get_builtin_wallpapers` trigger); **uploads start on no device** until ticked in the Wallpapers group of the phone's Home Screen (`POST /devices/{id}/wallpapers`, repeated `wallpaper=<id>`, an unknown id is a 400 and nothing changes; back to `/devices/{id}/home`).
- **Uploads** (`/wallpapers` page under Settings, `handlers::wallpapers`): `photos::process(bytes, Shape::Portrait)` - same sniffing and limits as contact photos, the centred crop is computed on the **upright** size (EXIF 5-8 swap width/height) so it commutes with the orientation applied afterwards; cut to 9:20, shrunk to ≤ 1080×2400, never enlarged, JPEG q85 (q75/q65 if over 3 MB, else 400). Contact photos use `Shape::Square` (unchanged result).
- **Storage**: `photos::Store` - `CONTACT_PHOTOS` (`data/contact_photos`) and `WALLPAPERS` (`data/wallpapers`, `AppState.wallpaper_dir`) each with its own lock, prune (only its own directory - never share a dir: prune deletes every file the table doesn't reference), backup zip prefix (`wallpapers/<hash>.jpg`) and `recover_missing` at startup (a wallpaper whose image is in no backup is deleted). Deleting an upload (`POST /wallpapers/{id}/delete`; built-ins: 400) cascades, prunes and nudges the devices that had it.
- **The lock's background** (design 25, "Lock background", migration `0069`): `device_lock_wallpaper` (one row per
  device at most, composite key onto `device_wallpapers`, so unticking or deleting it falls back by itself) -> the policy's
  `launcher_ui.lock_wallpaper` (id or null = the lock shows Home's wallpaper, always sent). `POST /devices/{id}/lock-wallpaper`
  (`wallpaper` = "" or a ticked id, else 400; security event `lock_wallpaper_changed`; back to `/devices/{id}/lock#lock-wallpaper`). The tick save
  deletes only the unticked `device_wallpapers` rows (a delete-all would clear the lock choice by the cascade). Tests:
  `the_lock_wallpaper_is_homes_unless_a_ticked_one_is_chosen`.
- **Softer built-ins** (design 34 P8, migration `0076_softer_wallpapers.sql`, qa-34-design M1/N2): `green` is now a
  `gradient` `["#2A4A4F","#101820"]` "Fjord" (it was a `color` row; `kind` changed in the same UPDATE, since
  `checked_colours()` wants two colours for a gradient - a `color` row with two drops out of the policy), `sky`
  `["#34406A","#14141F"]` "Evening sky", `sunset` `["#5A3A4A","#1A1420"]` "Dusk". Rows matched by `builtin_key`, ids,
  keys and sort kept, so every tick, lock choice and kid's pick stays (softened). The policy's shape is unchanged; the launcher draws the new colours from the policy (its label strings are its own). Tests:
  `every_builtin_row_passes_to_policy_after_all_migrations`, `the_softened_builtins_keep_their_ids_and_keys` (also the
  PWA's two grids), `every_phone_gets_the_builtins_with_every_key`.
- **Fix round (qa-08-code.md #8)**: a failing wallpaper query is logged and the policy goes out with `wallpapers: []` (never a 500 for time rules/calls); `Store::add_to_zip` skips a file that vanished between `read_dir` and the read (a prune during a backup).
- **Wire**: `launcher_ui.wallpapers` - always a list, every key always present (`id, kind, colors, image, label, builtin_key, lock_screen`), in `sort` order; a row that doesn't validate is left out with a warning. `GET /api/devices/wallpapers/{hash}` (bearer) only for a wallpaper ticked for *this* device (else 404, like contact photos). Tests: `src/tests/wallpapers.rs`.

## App names and icons (design 14, `docs/design/14-app-display.md`, migration `0044_app_display.sql`)

- **Two levels**: a catalog default (`tracked_apps.display_label/display_icon/display_color`, by the row's package
  name; the catalog's admin name is never used) and a per-phone row (`device_app_display`, PK device + package,
  cascades with the device, <= 200 per phone) that replaces the default **as a whole** - also for Play and
  preinstalled apps outside the catalog. A phone row with neither label nor icon = Vibb style there (design 34); it is kept
  only while a default exists. Saving exactly the default, or nothing without one, keeps no row.
- **Wire**: `launcher_ui.app_display` - always a list (`policy_json_keys_snapshot`), `{package_name, label|null,
  icon|null, color}` resolved per phone (`app_display::policy_app_display`): unknown icons left out, unknown colours
  `auto`, entries with nothing left dropped; a failing query sends `[]` and logs (cosmetic, like wallpapers).
- **Forms** (`partials/app_display_group.html` since design 127, `AppDisplayForm`; `pwa.md`, "An app's own page"):
  every allowed app with a valid package (not the launcher) on its own page (`POST /devices/{id}/apps/display#display`,
  `action` save/reset, any other a 400, back to `/devices/{id}/apps/{package}#display`, nudges) and the catalog page (`POST /apps/tracked/{id}/display`, back to `?open=display#display`, open, nudges every
  phone). Validation (`app_display::validate`): label trimmed, 1-20 chars (`chars().count()`), no control chars;
  icon empty or known; colour `auto` or known; package per Android's grammar, never Play core. Refused: 400 with the
  phone's Apps page (the form's action carries `#app-<package>`, so the answer lands on the row) or the catalog page, that form open, the values kept, the error by the field and that field `autofocus`ed (the
  POST path differs, so scroll-restore can't help - the focus keeps the place). `static/app-display.js` previews
  live (the tile in the phone's resolved colour; `auto` previews slate).
- **Icons and colours**: `contracts/core/app_icons.json` (16 Material Symbols, 6 colours with design 14's seed and the
  tile the launcher draws - since design 34 one of its six tones), which the launcher's tests read too;
  `scripts/material-symbols.sh` (root) fetches the
  SVGs at a pinned commit with SHA-256s and writes `static/app-icons/<key>.svg` + `LICENSE.txt` (Apache-2.0), the
  launcher's vectors and both tables (`src/app_icons.rs`, generated, rustfmt-clean - don't edit). Tests check the
  table against the JSON, a glyph per icon with its "Converted from" line, and white >= 4.5:1 on every tile, none
  green or red by hue.
- **Three icon states** (design 34 P1, `docs/design/34-launcher-polish.md`, QA H1; no migration): **Vibb style**, worded "Automatic" / "Automatisk" in the PWA since 2026-11-02 (the
  default - no row, or `icon` NULL; the phone draws the app's monochrome glyph white on its tone), **the app's own
  logo** (`icon = 'own'`, `app_display::OWN`, stored and sent with colour `auto`; the phone draws the real icon in its
  own colours) and **a chosen glyph** (design 14). `own` is not in `ICONS`/`app_icons.json`: `validate` and
  `sanitized` accept it beside the glyphs. `DisplayValues::is_empty` (label and icon `None`, "nothing to send") is what
  `keep_row` and `policy_app_display` decide on; `is_own` is the logo. A catalog default may be `own`. The form's Icon
  radios are "Automatic" (`value=""`), "App logo" (`value="own"`, `static/app-display.js` disables the colour
  fieldset; the preview's tile says "Automatic" / "Logo" on `OWN_PREVIEW`) and the 16 glyphs; the colour keys
  keep their names in the database and read as their tones in the PWA (`color_label`: peach Rose, plum Plum, sky
  Blue, sunset Indigo, night Teal, grey Slate; `auto` "The app's tone", previewed slate `AUTO_PREVIEW`). The one
  secondary button is **Reset** (`action=reset`; no hint paragraph under the picker since 2026-11-02, the button's own label only; shown only with something to reset - `can_reset`: the phone's own row, or a stored catalog default): it deletes the phone's
  row (the phone then follows the catalog default, else Vibb style) or clears the catalog default. Vibb style with no
  name on a phone with a catalog default keeps an empty row (Vibb style there).
- Tests: `app_display::tests`, `src/tests/app_display.rs` (`the_apps_own_logo_is_stored_sent_and_shown`).
- **On Home** (design 69 §4.4, `device_app_display.on_home` in migration 0103): the device form's switch (Name and icon,
  device page only; `on_home_shown` marks a page that shows it, so a page without it never turns it off; Reset puts it
  back). Off sends `on_home: false` in the entry (the key is left out while on), and such a row is kept even with
  neither a label nor an icon; the launcher keeps the app off Home and the drawer except in a pause or the override - a
  sync app (ICSx5, DAVx5) that must stay allowed. `app_display::on_home_off_keeps_an_app_off_home`; `docs/notes/server/calendar.md`.
- **Meldinger, a part of Vibb One** (design 82 D9, D10, W1, W2; `docs/design/82-meldinger-as-an-app.md` §14): the
  built-in SMS app's name, icon and On Home are a `device_app_display` row under its key `me.vibb.builtin.messages`
  (`builtin::MESSAGES`), sent in `launcher_ui.app_display` like any entry. `save_app_display` accepts exactly that key of the reserved prefix and refuses `own` for it
  (`apps.display.error.icon_builtin`: no app logo to show). The form is `AppDisplayForm::builtin(MESSAGES_LOOK)`: no
  "App logo" radio, Automatic previewed as the chat glyph on `#347470` (`BuiltinLook`, the form's `data-auto-glyph` /
  `data-auto-tile`, read by `static/app-display.js`), a chosen glyph with colour Automatic on the same teal
  (`BuiltinLook::shown`), a colour only with a glyph as for every app, On Home with its own sub
  (`apps.builtin.on_home_sub`). **The row** on Device › Apps (`render_apps`, `AppView.builtin`,
  `partials/device_app_row.html`'s own branch): directly under Vibb One's, no switch, no permissions, "Part of Vibb
  One" - listed while `sms_mode` is `managed`, while a row is stored for the key, or while `sms_state.has_history`
  is true in the newest report that carries an `sms_state` (`sms::reported_history`; W2: the tile may linger on Home
  for old threads; a report from before the first unlock says nothing and is skipped), and
  outside managed the sub adds "SMS is not managed by Vibb". A save that leaves the row unlisted (Reset with SMS not
  managed and no threads) returns to `#allowed`, not to the row's anchor (`devices::messages_row_listed`). The parent's name shows there and on the Lock Screen
  row (`app_display::device_label`). Tests: `app_display::tests::a_builtin_keeps_its_look_until_a_glyph_is_chosen`,
  `tests/app_display.rs` `meldinger_has_a_row_and_a_name_and_icon_of_its_own` (saves and sends
  `sms_contract.json`'s `app.display`).

## Per-app permissions (design 68, `docs/design/68-app-permissions.md`, migration `0102_app_permissions.sql`)

- **The policy's `app_permissions`** (`app_permissions::policy_app_permissions`, from `device_app_denials` since design
  127 step 2, migration 0166): one `{package_name, camera?, location?, microphone?, contacts?}` (each `"deny"`) per app
  the parent switched a key off for on this phone; always a list, a failing read a 500 (fail closed - a lost list would
  hand the permissions back). The launcher denies such an app's
  `CAMERA` (`setPermissionGrantState` DENIED, never GRANTED) outside the pause and the override, waits for a call's
  end when the app holds the camera, and works out the special accesses each app wants from its own manifest - the
  server sends none of them.
- **The policy's `lock_media_apps`** (2026-11-04, `app_permissions::lock_media_apps`, from `device_lock_media_apps`,
  migration 0127): the package names the parent switched on as media players on the lock screen on this phone (Device ›
  Apps › Permissions), sorted, always a list; a failing read sends `[]` with an error log (it only hides a tile). The launcher counts them as lock media apps beside
  its own rule (category audio or video, or a browser): their playback shows on the lock's tile, as those apps' does.
- **The report's `installed_apps[].access`** (`app_permissions::AppAccess`): `camera` (`requested` | `admin_denied`,
  only for third-party apps that ask for it) and `manage_media`, `exact_alarm`, `write_settings`, `usage_access`,
  `full_screen` (`granted` | `denied` | `unknown`), only the keys the app declares; anything else is dropped at the
  intake. The contract is `contracts/core/installed_apps_report.json` (the launcher reads it too). The PWA's part: `pwa.md`, "Device › Apps: Permissions".

## The launcher is "Vibb One" (design 34 step 12, P11, `docs/design/34-launcher-polish.md`)

- **Every PWA text that names the launcher says "Vibb One"** (About This Phone's "Vibb One" row and the device page's
  "About This Phone · Vibb One 0.23.6", "Vibb One's Settings", Attention titles such as "Vibb One isn't the Home app",
  `provision_qr.html`'s setup text, "Vibb One didn't install that app", the clock warning's Settings path "›
  Vibb One ›" - pinned by `provisioning` and `launcher_ui` tests -, the security log's details "Vibb One's Settings
  opened." and "start(s) without Vibb One running", ...). **Not renamed**: "Vibb Phone" (the PWA), "Vibb style" (the icon state; in the PWA it reads "Automatic"), "Vibb music"/"Vibb
  Musikk" (the music app and its catalog row), "Import from Vibb", "(from Vibb)", the Vibb box/Pi (the vibb music
  project), "Vibb night" (a wallpaper), the Vibb logo/mark, the manifest's "Vibb phones", the 2FA issuer "Kids
  Device MDM" (it only labels new authenticator entries; a change would make a second entry look like another
  account), and every package, the admin component and the `kids-launcher-mdm.apk` asset (the QR and the catalog
  match by package/`is_launcher`, never by name).
- **Migration `0077_vibb_one.sql`**: `UPDATE tracked_apps SET name = 'Vibb One' WHERE is_launcher = 1 AND name IN
  ('Vibb', 'Kids Launcher')` - the two default names (the mockups' and the old runbook's; the startup seed of
  2026-10-15 names a row it creates "Vibb One" - "Apps tab"/"global catalog" bullets above). Any other
  name is the parent's and stays; nothing reads the name. Test:
  `tracked_apps::the_launcher_row_becomes_vibb_one_only_from_a_default_name` (an old database both ways: both
  defaults renamed, a parent's name, "vibb" in another case and non-launcher rows kept).

## Lock screen weather (design 75, `docs/design/75-lock-weather.md`, migrations `0122_lock_weather.sql`, `0126_weather_no_place.sql`)

- **The switch and the zone**: Lock Screen & PINs' Weather group (`#weather` on `/devices/{id}/lock`,
  `handlers::weather_page::card`, `device_lock.html`; the user moved it there on 2026-11-03). `device_policy.lock_weather` (off by default) is
  sent as `launcher_ui.lock_weather` (always; `policy_json_keys_snapshot`, the launcher's `PolicyResponseCompatTest`);
  `device_policy.weather_zone_id` (one of the phone's zones, `docs/notes/server/zones.md`) never leaves the server. Each
  save answers on its own anchor of the lock page (`#weather-lock`, `#weather-zone`), logs `lock_weather_changed` /
  `lock_weather_zone_changed` (the zone's name, never coordinates) only on a change, and nudges the phone. Note: no
  fresh position and no zone.
- **The routes** (`handlers::weather`, bearer): `GET /api/devices/weather` - `off` (no outside request),
  `no_position`, `unavailable` or `ok` with four hour entries and the card's days (§3.5; `contracts/core/weather.json`'s
  `answer`, shared with the launcher); `GET /api/devices/weather/now` - `none` or `ok` with the nowcast line or null.
  The line's word (`weather::NowFall`, item 1q, 2026-11-28; design 75 §3.2 said snow below 0 °C, else rain), by the
  first step: sleet → `precip_in`/`precip_all` ("Nedbør ..."); a temperature in the unsure band, -1 °C ≤ t < +2 °C,
  → "nedbør" whatever the code says (MET's first-step code already names the coming rain - the owner: "si nedbør om
  temp er slik at vi er usikker"); outside it the code's rain or snow, else snow below the band and rain above it; no
  temperature → the code's rain or snow, else "nedbør".
  20 and 60 asks a rolling hour per phone (429 with `Retry-After`), `no-store`, gzip when asked.
- **The position** (D5): the newest real fix (`COALESCE(mock, 0) = 0`) at most 6 h old and not in the future while
  Location is Regularly - its age from its last still re-send when that is newer (`resent_at`, design 124 D13; a phone
  lying still keeps its position); else the weather zone's centre (Location On request or Off too); else none. Snapped to a cell
  of 0.02° x 0.04° (`weather::Cell`): what MET and the cache see.
- **The pure part** (`weather.rs`): MET's hourly entries as `Hour`s, `merge` (24 h back), the words (D3-D4's window and
  rule table, the forms), the periods, the dusk (NOAA, the end of civil twilight after solar noon), the four entries
  (from 18:00 to midnight each with `tonight`, the rest of this evening beside tomorrow's card - design 75 §14)
  and the nowcast line - all in the phone's zone (`device_api::phone_zone`). Every row of `contracts/core/weather.json` runs
  in `weather::tests`; `WEATHER_CONTRACT_WRITE=1` rewrites the computed parts from `testdata/weather/` (recorded MET
  answers).
- **The fetches** (`weather_cache.rs`): `AppState.weather_fetch` (MET, its own gate, MET's User-Agent with
  `MET_CONTACT`), the only outside service the weather asks. A cell is fetched only when asked and past
  `max(now + (Expires − Date), now + the cell's floor) + 0-120 s`, conditionally, one forecast fetch at a time. **The floor
  is per cell** (MET's mail of 2026-11-05: the cache headers are an absolute minimum, and per location at most one fetch
  per 30 min in the Nordic region, per 3 h elsewhere): 30 min inside `weather::NORDIC_BOXES` (15 rectangles in
  degrees, `Cell::is_nordic`, each with its known overshoot in its comment: mainland Norway, Sweden, Finland and
  Denmark, Bornholm, Svalbard, Jan Mayen, Iceland and the Faroes). **Compliance first**: MET gives no coordinates and
  there is no coverage check to reuse (the nowcast learns it from MET's 422), so the boxes are cut tight and a cell
  they miss gets 3 h, which is within the terms anywhere; Estonia, Latvia, Lithuania, Russia (Kola, Karelia, St
  Petersburg, Kaliningrad), Poland, northern Germany, Shetland and Greenland are out (Finland's eastern boxes
  overshoot into the border strip only, no town). 3 h outside it; applied after every success (200, 203, 304 and a cut body), not to the 5xx quick retry or the failure backoff.
  Nowcast (Nordic only) is unchanged: its `Expires` (~5 min) with a 3-min least; a phone waits at
  most 6 s (the nowcast 3 s). 429 backs off (`Retry-After`, ≥ 10 min, doubling to 2 h), 403 waits 6 h, others 5-60
  min (never before a `Retry-After`, a 5xx's counted to 2 h at most); the old hours are served. **The quick retry** (2026-11-04; MET's edge answers a
  cold point - a rarely asked one, just past its `Expires` - with a fast 503 and `Retry-After: 5`, then serves it; MET's
  status-code page documents neither, so nothing depends on it): a 500/502/503/504 is asked again within the same fetch
  task (`weather_cache::quick_wait`) after its `Retry-After` when that is 0-60 s (seconds or an HTTP date, at least
  1 s; a longer one ends the quick tries), else 5 s then 15 s - at most 3 requests, then the old backoff unchanged.
  A phone whose cell has stored hours gets them at once and does not wait for the retry (a cell with none waits up to
  6 s as before).
  The server-wide lock is let go during the wait and the row's `next_fetch_at` set to the retry, so other cells fetch
  and no second ask fetches this one; the task goes on only while the row still holds that stamp (an erase ends it).
  A retried success logs one `info!`, no error. The nowcast keeps its own path (any failure: next ask after 2 min,
  longer than a quick retry's cap, and the card waits only 3 s). **A body MET cut short** (E9, 2026-11-04: a 200 of
  38 038 of ~65 000 bytes, from MET's cache until its `Expires`; the reason cells read `unreadable` that day) keeps its
  whole hourly entries (`weather::parse_cut_forecast`: only JSON that is right up to an early end; `merge_cut` keeps the
  old hours past the cut too), stored with `last_error = cut` and without its `Last-Modified` (so the next ask is unconditional; a 304 keeps `cut`),
  asked again after its `Expires`. A window, period or day the stored hours do not reach the end of is unknown, not dry
  (`weather::covers`: null period, no words, no low and high); a whole body never meets that. The Mountain View
  cell's answer (`testdata/weather/met_complete_mountain_view.json`, ECMWF's shape: no gust, no chance of rain, no
  `next_6_hours` on the last hourly entries) reads whole. Logs name a cell's row id and a code, never a coordinate
  (`tests::weather::a_failed_fetch_keeps_only_a_code`).
- **Retention**: `retention::prune` drops a cell not asked for in 48 h (or the longest `location_retention_days`, when
  shorter); a change of a phone's Location to Off (`update_location_policy`) erases `weather_cells` and the nowcasts
  at once (`weather_cache::erase`) - never the prune.
- **No place name** (2026-11-04, the user: "Vi dropper navnet"; design 75 §13): the Kartverket lookup, its cache
  `weather_places` (dropped by migration 0126) and the answer's `place` are gone; the Weather group's credit names MET
  and Yr/NRK only.
