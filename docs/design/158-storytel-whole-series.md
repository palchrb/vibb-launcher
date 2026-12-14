# Design 158: Storytel - a whole series without the heart

Status: design note, **revision 1**, 2026-12-14, branch `design-158`, read against `main` fd6189329 (07b1f30ff differs
only in PLAN.md). Not built. PLAN's inbox item "Storytel: a whole series without the heart", approved by the owner
2026-12-14 ("Do it" - new series entries default "Hele serien", existing ones stay "Bare hjertede"; the live check is
the feature itself on the phone). The owner first: "alt som vi laster ned må per nå være hjertet for å havne i
bokhylla og så over på vibb music", "Test gjerne hele serien automatisk takk", "Kanskje vi kan legge inn at man kan
velge om man skal kun legge inn hjertede bøker - eller alle under serien?".

Marks: **[code]** this repo at fd6189329; **[live]** the research's three unauthenticated GETs of 2026-12-14 (samples
outside the repo); **[ext]** other clients' code (jo1gi/audiobook-dl `storytel.py`, music-assistant
`providers/storytel`, debba/storytel-player `storytelApi.ts`), read, not run; **[assumed]** not checked.

## 0. Verdict

Buildable, **server only**, size **M-** (server), the fake Storytel **S**; no launcher or music-app change, no contract
change. A Storytel **series** entry gets a stored choice "Bøker": **"Hele serien"** lists every released subscription
audiobook of the series from Storytel's explore API (`GET /explore/lists/series/{id}`, 10 a page), so a new book is
listed at the next sweep without a heart; **"Bare hjertede"** is today's shelf. A standalone book always follows the
shelf. Migration **0193** (design 157's build takes 0192) adds `music_entries.storytel_books`, `'shelf'` for every
existing row; the picker's and the entry page's select default to "Hele serien" for what the parent adds from now on.
The phone gets the same listing it gets today (one `ok` item per book, key = the consumable id, `url: null`) and mints
each book itself: whether Storytel lets it mint a book that isn't on the shelf is unconfirmed, and the feature itself
is the check (§9). One question for the owner (§12, Q1): what "Bøker på telefonen" a new whole-series entry starts at.

## 1. What the code says (and where the research or the sketch was off)

- **Today's listing [code].** `music_sweep::storytel_check` (music_sweep.rs 2696) reads the family's shelf
  (`Account::shelf_counted`, 5 minutes old at most, fresh for Sjekk nå), finds the group whose target is the entry's
  and lists its books; no group is `not_on_shelf`; every error keeps the last good list (the sweep's read never falls
  back to a kept shelf). The item mapping keeps a known book's row (first sighting, art), so a book listed by either
  path under the same key keeps its row.
- **The key [code][live].** The shelf keys a book by `model.id` and never the abook format's id (`storytel.rs` 415).
  In the explore samples the item `id` equals the abook format's id for books 1-8 and differs from book 9 on
  (`771782` vs format `771647`): the item `id` is the consumable id, the format id another space - as on the shelf.
  The shelf fixture's book `160661` has the same title under the same id in the live series list.
- **The store [ext], corrected.** The research's "storytel-player's `countryFromJwt` reads e.g. STHP-IT" is half of
  it: `countryFromJwt` returns the two-letter country ("it"); the explore call wants the whole claim ("STHP-NO",
  [live]). And audiobook-dl pages the same endpoint with a bearer and **no** `store` [ext]: with the family's JWT the
  claim is a belt, not a requirement. So no `no_store` error: `store` is sent when the claim is there (D3).
- **The phone on a book that won't mint [code], corrected.** "The phone already shows 'Kan ikke spilles nå' on a 403"
  is not what the kid sees: a 403/404/410/451 mint is `no_audio` (`StorytelApi.kt` `NO_AUDIO_STATUSES`), retried
  after a day (`storytelRetryDelayMs`); the book never downloads, and **on the phone a Storytel book shows only with
  its copy** (`Snapshot.forRenderer`, `docs/notes/music/storytel.md`) - so the kid never sees it. The parent sees it on
  the entry page's phone row: "{count} feiler (Storytel ga ingen lyd for denne boka)" (`SweepView::phone_lines`,
  `music.line.failing`, `music.entry_error.no_audio`). "Kan ikke spilles nå" is a room's (Sonos) answer.
- **The burst [code], corrected.** It is bounded by "Bøker på telefonen" (`storytelKeepSet`: the first `cache` books in
  reading order + the bookmarked book and the next, one at a time, none below 1.5 GB free) - but the picker adds every
  Storytel entry at `cache = -1` ("Alle bøker", `add_storytel`), so for a new whole-series entry the bound is the whole
  series. And since a book shows on the phone only with its copy, a lower count also hides books. Hence Q1.
- **`flag_reports` [code]** skips Storytel entries by design (nothing to re-resolve; a mint failure is the phone's).
  Unchanged (D9).
- **The entry page [code]** is a "Lagre" form posting to `/music/entries/{id}#settings`, not auto-save: the new select
  goes into it, above "Bøker på telefonen", and lands back at `#settings` (no jump).
- **`MusicEntry` [code]** is read with explicit column lists in three places (`handlers/music.rs` 548, 2447, 4450) and
  `check_entry` reads its own four columns (music_sweep.rs 1582): each gains the column.
- **Migration number [code].** Highest on `main`: 0191. Design 157's build uses 0192 and goes first (PLAN: "build after
  design 157"), so this takes **0193** - the next free number when it is built, never one below a number already on
  `main`.
- **The existing tests [code]** add series through the picker with a helper that posts no `books` field
  (`tests/music_storytel.rs` `add`): a missing field reads as `'shelf'` (D5), so they stay as they are.
- **The shelf fixture** (`server/testdata/storytel/bookshelf.json`) carries real titles; the new fixtures carry fake
  titles and ids only.

## 2. Decisions

- **D1 - The choice is the entry's, stored.** `music_entries.storytel_books TEXT NOT NULL DEFAULT 'shelf' CHECK
  (storytel_books IN ('shelf', 'series'))`. `'series'` only ever on a `storytel:series:*` entry (the handlers store
  `'shelf'` for everything else); the sweep reads it only for a Storytel series. Existing rows, the Vibb import
  (`music_import.rs`, which names no such column: an import keeps what the Vibb box did) and every other source read
  `'shelf'`.
- **D2 - "Hele serien" reads Storytel's series list, never the shelf.** `GET
  https://api.storytel.net/explore/lists/series/{seriesId}?includeListDetails=true&includeFormats=abook&kidsMode=false
  [&store=<claim>][&nextPageToken=<token>]`, page after page until `nextPageToken` is null or absent, at most
  `MAX_SERIES_PAGES` = 30 pages (300 books), all of it within `SERIES_BUDGET` = 120 s. The shelf isn't read: a
  whole-series entry never fails `not_on_shelf`, and un-hearting its books changes nothing.
- **D3 - Bearer, store, version.** Every page carries the family's bearer (`Account::bearer`, the kept JWT; a 401
  logs in again once and retries the page once, exactly as `fetch_shelf`), `Accept:
  application/vnd.storytel.explore-v21+json` (music-assistant's explore version [ext]: a pinned shape that Storytel's
  default can't move under us; a retired version answers `http_<n>` on the card and keeps the list), and `store` =
  the JWT payload's `store` claim when it is a string of 1-32 `[A-Za-z0-9-]` (read with `jwt_payload`, never logged
  or kept), else no `store`. The URL is built with `reqwest::Url` query pairs (the token is Storytel's, encoded).
- **D4 - What is listed.** Per item: the abook format (none: skipped, an ebook-only book); `isReleased: false` on it:
  skipped (listed once released); its `availabilityInfo`, when present, must hold a `subscription` entry whose
  `isReleased` isn't false (else skipped: purchase-only, or not on the subscription yet); absent: kept. Key = item
  `id` (`id_text` + `consumable_id_ok`, else skipped with a warning); title, `seriesInfo.orderInSeries` (0 without),
  `duration{hours,minutes,seconds}` as ms (0 = none), the format's cover else the item's (`cover`), `kidsBook`, and
  the format's `isLockedContent`/`isGeoRestricted` **as data** (every book is tried, as today). A key seen twice
  (Storytel's offset paging under an insert) is kept once, the first. Books sorted as the shelf's: `(order, title)`.
  No language filter (a series' books are listed as Storytel lists them).
- **D5 - Defaults.** The picker's and the entry page's select show "Hele serien" first and selected for a series not
  yet stored; the add stores the posted `books` for each ticked series (`'shelf'` for a standalone book). A POST
  without the field (an old page, the tests' helper) means `'shelf'` on the add and "unchanged" on the entry page: the
  server never moves an entry to the whole series on a missing field.
- **D6 - A change lists at once.** Saving a different "Bøker" sets the entry's `music_listings.requested_at` to now
  (`music_sweep::request_relist`: `request_check`'s upsert without the `music_check_requests` row, so it doesn't count
  against Sjekk nå's 12 an hour / 48 a day; Sjekk nå on that entry then waits its 15 minutes, as after its own press)
  and wakes the sweeper. Shelf -> series: the hearted books keep their keys,
  rows and copies; the others join the list. Series -> shelf: the books not on the shelf leave the list and the phone
  drops them, as a book un-hearted today.
- **D7 - Failures keep the last good list.** Any failure of any page fails the whole check (never a half list that
  would drop books from the phones) with a code on the card; the list stays. New codes: `series_gone` (404),
  `series_empty` (200 and nothing listable after D4), `bad_series` (unreadable JSON, a truncated page, `items` not a
  list, a repeated page token); the rest are today's (`http_<n>`, `network`, `timeout`, the login codes).
- **D8 - Past the cap.** The first 300 books in Storytel's order are kept, sorted, `plan.capped = true`, and the card
  says "de første 300 bøkene (serien har flere)". `keep_end` stays `"first"`.
- **D9 - The server doesn't learn from the phones.** A book that won't mint is the phone's `no_audio` (retried daily,
  shown on the parent's phone row, never on the kid's screen). The server keeps listing it: Storytel's answer to one
  phone at one time is no reason to hide the book from every phone, and the parent's remedy is the choice itself
  ("Bare hjertede"). `flag_reports` keeps skipping Storytel.
- **D10 - The login card.** A page answered 200 records `Outcome::ShelfOk` (it clears a stale login error, as a shelf
  read does); a series-specific failure (D7's codes, a 404) is the entry's alone and isn't recorded on the login row.
  Transport and 5xx failures go to the integration health as the shelf's do (`class_of`: `BadSeries` Transient,
  `SeriesGone`/`SeriesEmpty` none).

## 3. The read (`storytel.rs`)

- **Constants**: `SERIES_LIST = "https://api.storytel.net/explore/lists/series"`, `SERIES_ACCEPT`,
  `MAX_SERIES_PAGES = 30`, `SERIES_BUDGET = 120 s`; `Config.series` (`{base}/explore/lists/series` under
  `STORYTEL_BASE`, which sends only a fake login, so only a `FAKE-JWT-` reaches the fake). Kind `Page` (2 MB, 30 s).
- **`pub fn normalize_series_page(raw: &[u8]) -> Result<SeriesPage, ShelfError>`**, pure: `SeriesPage { name,
  cover, books: Vec<Book>, next: Option<String> }`. `name` = `title`, else `listMetadata.seriesMetadata.title`;
  `cover` = `listMetadata.seriesMetadata.cover.url`; `next` = `nextPageToken` as text (string or number; null, absent
  or "" = none); `items` absent or null = no books, not a list = error; D4 per item.
- **`fn store_of(jwt: &Jwt) -> Option<String>`** (D3), and **`fn series_request(config, jwt, series_id, store,
  token)`**.
- **One authorised GET** (`fetch_authed`): `fetch_shelf`'s loop (bearer, one 401 re-login and retry while the refused
  session is the kept one, every request counted in `sent`) lifted out and used by both; `fetch_shelf` keeps its own
  recording.
- **`pub async fn series(&self, state, series_id) -> (Result<SeriesRead, StorytelError>, u32)`**: `SeriesRead {
  group: Group, capped: bool }`. `credentials`, then pages (D2) under `SERIES_BUDGET` (past it `Fetch(Timeout)`); no
  session lock and no cache (each entry is its own series; the sweep's interval spaces the reads); the books
  deduplicated and sorted; empty -> `SeriesEmpty`; `Group { kind: Series, series_id, target: series_target(id), name:
  page 1's name else the first book's `seriesInfo.name` else the entry's own title (kept by the check), kids: any
  book's, cover: page 1's else the first book's, books }`.
- **Errors**: `StorytelError::{SeriesGone, SeriesEmpty, BadSeries}` with `code()` (`series_gone`, `series_empty`,
  `bad_series`) and `message()` keys; a 404 on any page is `SeriesGone`, another non-200 `Status(n)`.
- The module's doc gains one paragraph: it reads the shelf and, for a whole-series entry, the series list - still
  never bookmarks or audio. UPSTREAM line: the endpoint and its parameters as audiobook-dl and music-assistant call it
  (facts only, no code taken).

## 4. The check (`music_sweep.rs`)

- `check_entry` reads `storytel_books` with its other columns and passes it to `run_check` -> `storytel_check(state,
  job, plan, target, books, mode)`.
- **Dispatch**: `parse_target(target)` is `(Series, id)` and `books == "series"` -> `state.storytel.series(state,
  &id)`; else today's shelf path. Both end in one `list_group(plan, group, now)` (today's mapping, unchanged), then for
  the series path `plan.capped = read.capped`. The refused-login cooldown is read first for both (no request inside
  it); `job.spent()` before the read; the read's `sent` goes to `job.requests`.
- **Sjekk nå**: the same path, fresh by nature (no series cache); its limits as today. **A routine sweep** reads every
  page at each interval (the parent's sweep hours, default 6 h; 24 h while no phone has the entry ticked):
  `ceil(books / 10)` GETs per series, 4 for a 37-book series, through `music_fetch` (one in flight server-wide, 200 ms
  apart). The art pass fetches each new book's cover once, as for the shelf.
- **The card** (`SweepView::card`): `listing.capped` on a Storytel entry -> `music.card.capped_first_books` with `cap`
  = 300. `storytel_check_message` and `entry_error_text` know the three new codes.
- **The phones' listing is unchanged** - `build_listing`'s `{v, entry, version, items}` with `ok` items, `url: null`,
  the duration and the art hash; no new key, no contract file, no `min_server` dependency. A whole-series entry's list
  is simply longer.

## 5. The parent (PWA)

- **The entry page** (`templates/music_entry.html`): in the settings form, for a Storytel series only (`storytel_series`
  on `EntryTemplate`), a field above "Bøker på telefonen": label "Bøker", an (i) with one sentence, a `<select
  name="books">` "Hele serien" (`series`) / "Bare hjertede" (`shelf`), its error slot as the others'
  (`error_field == "books"`). `EntryForm.books` carries it back on a refused save.
- **`save_entry`**: for a Storytel series, `books` absent -> the stored value; `series`/`shelf` -> stored; anything
  else -> refused (`error.music_pick_choice`, field `books`, 400, the page with the field marked). Any other entry
  ignores the field. The UPDATE writes it; a changed value -> D6, and the security log uses
  `security.detail.music.entry_changed_series` (today's detail plus `books`) for a Storytel series' save. Redirect
  `#settings` as today.
- **The picker** (`templates/music_storytel.html`, `add_storytel`): in the group with "Kategori", a second `pick` row
  "Bøker" with the same two choices, "Hele serien" selected, shown only when a listed row is a series; the sentence of
  the entry page's (i) joins the picker's existing top (i) (one key, said once per page). `PickerView.books` keeps the
  choice on a refused add. The INSERT stores the posted value for a series, `'shelf'` for a book (D5); the log's facts
  name it (`entry <id>, books <value>`).
- Nothing else in the PWA changes: the library card's offline select, the phone rows and the Storytel card read as
  today.

## 6. Words (nb / en)

The copy table checked against root CLAUDE.md's "Words in the UI": a label and two one-or-two-word choices, the why
behind the (i) in one sentence, a state as a few words; nothing on the kid's phone.

| Where | nb | en | Key |
|---|---|---|---|
| Entry page and picker, the field | Bøker | Books | `music.entry.storytel_books` (new) |
| Choice | Hele serien | Whole series | `music.entry.storytel_books_series` (new) |
| Choice | Bare hjertede | Hearted only | `music.entry.storytel_books_shelf` (new) |
| The field's (i); the picker's top (i) | Hele serien henter nye bøker uten at du må hjerte dem. | Whole series brings in new books without you hearting them. | `music.entry.storytel_books_info` (new) |
| Card, never listed (`series_gone`) | Storytel finner ikke serien lenger. | Storytel no longer has this series. | `music.check.storytel.series_gone` (new) |
| Card, never listed (`series_empty`) | Storytel har ingen bøker i serien som kan lyttes til nå. | Storytel has no books in this series to listen to now. | `music.check.storytel.series_empty` (new) |
| Card, never listed (`bad_series`) | Storytel sendte en serieliste denne serveren ikke kan lese. | Storytel sent a series list this server can't read. | `music.check.storytel.bad_series` (new) |
| Card, listed before (`series_gone`) | finner ikke serien hos Storytel lenger | the series is no longer at Storytel | `music.entry_error.series_gone` (new) |
| Card, listed before (`series_empty`) | ingen bøker i serien kan lyttes til nå | no book in the series can be listened to now | `music.entry_error.series_empty` (new) |
| Card, listed before (`bad_series`) | Storytel sendte en serieliste denne serveren ikke kan lese | Storytel sent a series list this server can't read | `music.entry_error.bad_series` (new) |
| Card note past the cap | de første {cap} bøkene (serien har flere) | first {cap} books (the series has more) | `music.card.capped_first_books` (new) |
| Security log, a series' save | innslag {id}: {name}, rekkefølge {order}, lagring {cache}, fortsett {resume}, bøker {books} | entry {id}: {name}, order {order}, cache {cache}, resume {resume}, books {books} | `security.detail.music.entry_changed_series` (new) |

`StorytelError::message` (the picker's text) uses the `music.check.storytel.*` sentences for the three codes.

## 7. Migration

`0193_storytel_whole_series.sql` (0193 if design 157's 0192 is on `main` when this is built; else the next free
number then, never below one on `main`):

```sql
-- 0193_storytel_whole_series.sql (design 158): a Storytel series entry's "Bøker". 'shelf' lists the family shelf's
-- books of the series (design 26b §2.4; every entry made before this file), 'series' every released subscription
-- audiobook of the series from Storytel's series list. A standalone book and every other source stay 'shelf'.
-- The phones' listing doesn't change shape.
ALTER TABLE music_entries ADD COLUMN storytel_books TEXT NOT NULL DEFAULT 'shelf'
    CHECK (storytel_books IN ('shelf', 'series'));
```

The column is added, not updated, so 0050's `music_entries_update_revision` trigger doesn't fire for it; a later save
moves the library revision as every entry save does (harmless: the library doesn't carry the field).
`docs/notes/server/data-model.md`: the column and the recent-migrations line.

## 8. The phone (unchanged) and what the kid sees

- A whole-series book is listed like a hearted one; the phone's keep set, its download order (the bookmarked book
  first, then reading order, one at a time), its 1.5 GB floor and its Wi-Fi rule are as today.
- **"Alle bøker"** (every add's default today): the phone fetches the whole series, one book after the other - 37
  short books for Kokosbananas, many GB for a series of long books (the floor stops it). **"De første N"**: books 1-N
  plus the bookmarked book and the next; the rest stay hidden on the phone until the kid reaches them (a Storytel
  book shows only with its copy). This is Q1.
- **A book Storytel won't mint**: `no_audio`, tried again a day later, never shown to the kid; the parent's phone row
  on the entry page says "{count} feiler (Storytel ga ingen lyd for denne boka)". If every unhearted book fails this
  way, the mint needs the shelf: the parent switches the entry back to "Bare hjertede" (and auto-heart, §13, is the
  next step to talk about).
- Android 14-17: no phone code changes; nothing to check per version.

## 9. The owner's check after the release

On one phone, Wi-Fi on, one existing series entry with a few hearted books already downloaded:
1. Set "Bøker på telefonen" to "De første 5" first (keeps the test small), then "Bøker" to "Hele serien", Lagre.
2. Within a minute the entry page's "Bøker" group lists the whole series (no Sjekk nå needed).
3. The phone row: the hearted books that were on the phone are still counted as on it (not fetched again) - the keys
   match. Then an **unhearted** book among the first five downloads ("x av y bøker på telefonen" climbs) and plays
   on the phone - Storytel mints off the shelf.
4. If instead the row says "feiler (Storytel ga ingen lyd for denne boka)" for the unhearted books: switch back to
   "Bare hjertede" and tell us.
5. Later: a book Storytel releases in the series shows up after a sweep without a heart.

## 10. Files

**Server (M-)**: `migrations/0193_storytel_whole_series.sql`; `src/storytel.rs` (constants, `Config.series`,
`SeriesPage`, `normalize_series_page`, `store_of`, `series_request`, `fetch_authed`, `Account::series`, three error
variants, `class_of`); `src/music_sweep.rs` (`check_entry`'s column, the dispatch, `list_group`, `request_relist`);
`src/music.rs` (`MusicEntry.storytel_books`, `storytel_check_message`, `entry_error_text`); `src/handlers/music.rs`
(the three SELECTs, `EntryTemplate`/`EntryForm`, `save_entry`, `PickerView`, `render_picker`, `add_storytel`, the
card's capped note); `templates/music_entry.html`, `templates/music_storytel.html`; `src/i18n/{en,nb}.json`;
`testdata/storytel/series_page1.json`, `series_page2.json` (new, fake).

**Fake Storytel (S)**: `scripts/fake-storytel.py` - `GET /explore/lists/series/<id>` (the current JWT checked as the
shelf's, 401 otherwise; `store` ignored; no `nextPageToken` -> `series_page1.json`, `10` -> `series_page2.json`, any
other id or token 404), its docstring line, and the selftest; `scripts/README.md`'s entry if its one line changes;
`docs/testing/emulator.md`'s fake section names the route and that a whole-series book needs its id in `--books`.

**Docs**: `docs/notes/server/music.md` ("Vibb music: Storytel on the server": the choice and the read),
`docs/notes/server/data-model.md`. No contract, no README row.

## 11. Tests (lean)

Fixtures with fake titles and ids, series `4242` (the shelf fixture's "series" `4242` with its book `555`, so the
fake's shelf and series agree): page 1 ten items, `nextPageToken: "10"`, `totalCount: 14`; page 2 four items, `null`.
Among them `555` (the shelf's book), one unreleased, one purchase-only, one ebook-only, one locked (kept), one id
repeated across the pages, one book with `id` different from its format's id, one with hours in its duration.

- `storytel::tests` - `normalize_series_page_keeps_playable_audiobooks` (the kept ids in order, the three skips, the
  item id never the format's, h/m/s -> ms, the cover, the locked flag, `next`, the name and cover from the metadata;
  `items` absent = empty, `items` an object = error); `series_reads_every_page` (two pages joined in reading order,
  the repeat kept once, 2 requests; a page-2 401 logs in once and retries; a chain past 30 pages stops at 30 with
  `capped`; a repeated token is `bad_series`); `the_store_comes_from_the_claim` (a JWT with `store: "STHP-XX"` puts it
  in the URL; none, or one with a space or `&`, sends none).
- `tests::music_storytel` - `a_whole_series_entry_lists_storytels_series` (added with `books=series`: a check reads the
  series and no shelf, lists `555` under its shelf key with its row, the unhearted books, `not_on_shelf` impossible;
  then 404 -> `series_gone`, an empty series -> `series_empty`, a page-2 503 -> `http_503`, each with the list and its
  version unchanged); `switching_books_relists_at_once` (Lagre with `books=series` on a shelf entry: stored,
  `requested_at` set, no `music_check_requests` row, `assert_lands` at `#settings`; back to `shelf`: the shelf's list;
  a standalone book's form with `books=series` stays `shelf`; `books=other` -> 400 with the field marked);
  `the_picker_offers_the_whole_series` (the picker's select with `series` selected when a series is listed, absent with
  only books; a POST with `books=series` stores `series` for the series and `shelf` for the book; without the field
  `shelf`).
- The migration's default is checked by the last test's "without the field" and by `migrations_from_73_in_order`;
  `i18n::tests`, `nb_pages_have_no_english` and `pages_restore_scroll_after_auto_save` cover the words and the form as
  they stand. The existing shelf tests run unchanged (D5).
- `scripts/fake-storytel.py --selftest`: the two pages through the route, a wrong JWT 401.

No emulator gate is needed for the server's read (the fake and the unit tests cover it, and the phone is unchanged).
The live answer that matters - a mint off the shelf - only a real account gives: §9.

## 12. Questions to the owner (open)

- **Q1 - What a new "Hele serien" entry keeps on the phone.** Recommended: **"Alle bøker" as today** - every book of
  the series downloads (one at a time, Wi-Fi unless mobile data is on, stopped at 1.5 GB free), so every book and
  every new one shows on the phone, which is the point. The cost: a long series is many GB and many downloads in a
  row on the family's account, and Storytel's view of that is unknown [assumed]. Alternative: **"De første 5"** for a
  new whole-series entry (one constant) - books 1-5 plus the one the kid is on and the next; the rest, new ones too,
  stay hidden until the kid gets there. Either way the parent changes it per entry.

## 13. Not chosen

- **Auto-heart** (`POST /libraries/bookshelf` for each new book): it writes into the family's Storytel account; only
  if §9 shows the mint needs the shelf.
- **A union of shelf and series** in "Hele serien" (a bought purchase-only book hearted on the shelf): one more read
  and a merge for a rare case; such a book stays under "Bare hjertede".
- **A cheap gate** (page 1's `totalCount`/`followingInfo.newestItemReleaseDate` deciding whether to read the rest): a
  stored mark for a saving of a few GETs a day per series.
- **Learning from the phones' `no_audio`** (hiding a book the server-side): D9.
- **A pause between Storytel downloads on the phone**: a music-app change; only if Q1's answer and §9 call for it.
- **A language filter**: a series' books are listed as Storytel lists them.

## 14. Risks

- **The mint off the shelf** is unconfirmed (§8, §9): the worst case is a list of books the phone can't fetch,
  visible only to the parent, mended by the choice.
- **The explore API is undocumented**: a new version, a new paging token or a moved field fails the check with a
  code and keeps the list; the pinned `Accept` version and D4's tolerant reads keep the rest.
- **Storytel's view of many downloads in a row** [assumed]: bounded by Q1 and the parent's "Bøker på telefonen".
- **Offset paging** can skip a book inserted mid-read; the next sweep lists it.
