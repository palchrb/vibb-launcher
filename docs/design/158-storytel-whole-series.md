# Design 158: Storytel - a whole series without the heart

Status: design note, **revision 2**, 2026-12-14, branch `design-158`, read against `main` fd6189329 (07b1f30ff differs
only in PLAN.md). Not built. Revision 1: c712a5bdb. Revision 2 takes the design QA of rev 1 (0H 8M + Lows, all taken;
§15) and one more live GET (§1, M5). The owner's Q1-Q3 (§12) are open.

PLAN's inbox item "Storytel: a whole series without the heart", approved by the owner 2026-12-14 ("Do it" - new
series entries default "Hele serien", existing ones stay "Bare hjertede"; the live check is the feature itself on the
phone). The owner first: "alt som vi laster ned må per nå være hjertet for å havne i bokhylla og så over på vibb
music", "Test gjerne hele serien automatisk takk", "Kanskje vi kan legge inn at man kan velge om man skal kun legge
inn hjertede bøker - eller alle under serien?".

Marks: **[code]** this repo at fd6189329; **[live]** unauthenticated GETs of Storytel's explore API (the research's
three, and rev 2's one with the pinned `Accept`, 2026-12-14; samples in the session scratchpad, never in the repo);
**[ext]** other clients' code (jo1gi/audiobook-dl `storytel.py`, music-assistant `providers/storytel`,
debba/storytel-player `storytelApi.ts`), read, not run; **[assumed]** not checked.

## 0. Verdict

Buildable. **Server M-**, the fake Storytel **S**, no contract change; the music app unchanged unless Q2 takes its
small rule (**S**). A Storytel **series** entry gets a stored choice "Fra Storytel": **"Hele serien"** lists every
released subscription audiobook of the series from Storytel's explore API (`GET /explore/lists/series/{id}`, 10 a
page, unauthenticated with the family login's `store` claim - the shape verified live), so a book Storytel releases
in the series is listed at the next sweep without a heart; **"Bare hjertede"** is today's shelf. A standalone book
always follows the shelf. **A series still needs one hearted book once**, to be picked from the shelf (Q3 would drop
that). Migration **0193** (design 157's build takes 0192) adds `music_entries.storytel_books`, `'shelf'` for every
existing row; the picker's select defaults to "Hele serien" for what the parent adds from now on.

The phones get the same listing shape (one `ok` item per book, key = the consumable id, `url: null`), but a longer
list **does** change what the kid's phone does: more downloads (Q1), a Nytt tray that fills when an existing entry is
switched (Q2), and on a switch back the unhearted books - their copies and the kid's hearts on them - go (D6). Whether
Storytel mints a book that isn't on the shelf is unconfirmed; the feature itself is the check (§9).

## 1. What the code says (and where the research or rev 1 was off)

- **Today's listing [code].** `music_sweep::storytel_check` (music_sweep.rs 2696) reads the family's shelf
  (`Account::shelf_counted`, 5 minutes old at most, fresh for Sjekk nå), finds the group whose target is the entry's
  and lists its books; no group is `not_on_shelf`; every error keeps the last good list. The item mapping keeps a known
  book's row (first sighting, art), so a book listed by either path under the same key keeps its row.
- **The key [code][live].** The shelf keys a book by `model.id`, never the abook format's id (`storytel.rs` 415). In
  the explore list the item `id` equals the format's id for books 1-8 and differs from book 9 on (`771782` vs format
  `771647`), and under the pinned `Accept` each item's `deepLink` is `storytel://book-details-page/book-details/
  consumables/<item id>`: the item `id` is the consumable id. The shelf fixture's `160661` has the same title under
  the same id in the live list.
- **The pinned version, checked live (QA M5).** One unauthenticated GET, `Accept:
  application/vnd.storytel.explore-v21+json`, `store=STHP-NO`, `orderBy=seriesOrder`, series 26175 page 1: **200**,
  content type `application/vnd.storytel.explore-v21+json`, `totalCount` 37, `nextPageToken` "10", the same ten ids in
  the same order, `seriesOrder` checked. Against the research's sample (fetched without that `Accept`) the items are
  identical but for `deepLink` (above); the top level differs: `id` is `"26175"` (not `"series_26175"`), and
  `listMetadata` has **no `seriesMetadata`** - its picture is `listMetadata.imageUrl.url`, plus `authors`, `narrators`,
  `genre`, `language`; new top-level `showTotalCount`, `trackingId`. The parser reads the v21 shape (D4).
- **The store [ext][live].** storytel-player's `countryFromJwt` returns the two-letter country ("it"), not the claim;
  the explore call takes the whole claim ("STHP-NO", verified). Bearer without `store` is **unverified**: audiobook-dl
  pages with its session's bearer and no `store`, but always with `includeLanguages`. Hence D3: the verified shape
  whenever the claim is there, the bearer only as the fallback, and the card says which case a login is (`LoginFacts`).
- **The phone on a book that won't mint [code].** A 403/404/410/451 mint is `no_audio` (`StorytelApi.kt`
  `NO_AUDIO_STATUSES`), tried again a day later (`storytelRetryDelayMs`; a new listing version clears stale item
  errors, `deleteStaleItemErrors`); the book never downloads and **on the phone a Storytel book shows only with its
  copy**, so the kid never sees it there. **On a Sonos room every listed Storytel book shows** (`Snapshot.visible`,
  `remote`, data/Snapshot.kt 184): such a book shows on a room and fails when played there (the play's mint gets no
  URL: `storytelUnavailable`, "Kan ikke spilles på Sonos"). The parent sees it on the entry page's phone row: "{count}
  feiler (Storytel ga ingen lyd for denne boka)" (`SweepView::phone_lines`).
- **The burst [code].** Bounded by "Bøker på telefonen" (`storytelKeepSet`: the first `cache` books in reading order +
  the bookmarked book and the next, one at a time, none below 1.5 GB free) - but the picker adds every Storytel entry at
  `cache = -1` ("Alle bøker"), so for a new whole-series entry the bound is the whole series; and a lower count also
  hides books on the phone. Q1.
- **The Nytt tray (QA M2) [code].** An existing entry is neither `pending` nor `settling` (`NewItems.kt`
  `entryNews`), and every Storytel book is news-eligible (line 38): switching an existing entry to the whole series makes
  every unhearted book fresh at once; they enter the family-wide tray (`NEWS_MAX` 30, newest first, evicting other
  entries' NY), and "N nye i Musikk" (`NewNotifier`) climbs as books download - hidden books hold slots too. A new
  entry is fine: `pending` adds only its first book. Q2.
- **A switch back (QA M3) [code].** A listing that no longer names a book deletes the kid's music-app hearts on it for
  good (`Sync.applyListing` -> `pruneFavourites`, Sync.kt 262-270) and its copy goes, the bookmarked book's too
  (`storytelKeepSet` keeps the bookmark only while it is listed, Storytel.kt 64). Positions and bookmarks survive
  (Sync.kt 184), so a book listed again resumes where it was.
- **The picker (QA M7) [code].** `add_storytel` adds only groups on the shelf (handlers/music.rs 2251-2259): a series
  needs one hearted book once. `parse_link` knows no Storytel link.
- **`flag_reports` [code]** skips Storytel by design. Unchanged.
- **The entry page [code]** is a "Lagre" form posting to `/music/entries/{id}#settings`, not auto-save.
- **`MusicEntry` (QA M1) [code]** is flattened into the phones' `LibraryRow` (music.rs 1007) read with the column list
  `LIBRARY_ENTRIES` (991-996): a field on `MusicEntry` without that column fails every phone's library read. The new
  column stays **off** `MusicEntry` (D1).
- **Migrations [code].** Highest on `main`: 0191; design 157's build uses 0192 and goes first ("build after design
  157"): **0193**. `migrations_from_73_in_order` (src/tests/music_spotify.rs 211ff) lists every file (QA M8).
- **The existing tests [code]** add series through the picker with a helper posting no `books` field: a missing field
  is `'shelf'` (D5), so they stay as they are.
- **The shelf fixture** (`server/testdata/storytel/bookshelf.json`) carries real titles; the new fixtures carry fake
  titles and ids only.

## 2. Decisions

- **D1 - The choice is the entry's, stored, read where it is used.** `music_entries.storytel_books TEXT NOT NULL
  DEFAULT 'shelf' CHECK (storytel_books IN ('shelf', 'series'))`. `'series'` only on a `storytel:series:*` entry (the
  handlers store `'shelf'` for anything else). **Not a `MusicEntry` field** (QA M1): read by its own query in
  `check_entry`, `render_entry`/`save_entry` and the picker. Existing rows, the Vibb import (it names no such column:
  an import keeps what the Vibb box did) and every other source read `'shelf'`.
- **D2 - "Hele serien" reads Storytel's series list, never the shelf.** `GET
  https://api.storytel.net/explore/lists/series/{seriesId}?includeListDetails=true&includeFormats=abook&kidsMode=false
  &orderBy=seriesOrder[&store=<claim>][&nextPageToken=<token>]`, page after page until `nextPageToken` is null or
  absent; collecting **stops at `MAX_SERIES_BOOKS` = 300 kept books** (as Spotify's `pages_tallied`) and, as a request
  bound, at `MAX_SERIES_PAGES` = 40 pages; all within `SERIES_BUDGET` = 120 s. A whole-series entry never fails
  `not_on_shelf`, and un-hearting its books changes nothing.
- **D3 - Store, bearer, version (QA M5).** With the login's `store` claim (a string of 1-32 `[A-Za-z0-9-]`, read with
  `jwt_payload` from the kept JWT, never logged or kept elsewhere): **no `Authorization`** - the verified shape, no 401
  churn, the family's bearer not sent to one more API. Without the claim: the bearer and no `store` (audiobook-dl's
  way, unverified), with `fetch_shelf`'s one re-login and retry on a 401; a 400 then is `http_400` on the card, and the
  Storytel card's session line says the claim is missing. `Accept: application/vnd.storytel.explore-v21+json` always
  (verified, §1). The URL is built with `reqwest::Url` query pairs; a `nextPageToken` over 256 characters, or the
  same as the one before, is `bad_series`.
- **D4 - What is listed (the v21 shape).** Per item: the `abook` format (none: skipped, an ebook-only book);
  `isReleased: false` on it: skipped (listed once released); its `availabilityInfo`, when present, must hold a
  `subscription` entry whose `isReleased` isn't false (else skipped: purchase-only, or not on the subscription yet);
  absent: kept. Key = item `id` (`id_text` + `consumable_id_ok`, else skipped with a warning) - never the format's
  `id`, `bookId` or the `deepLink`; title; `seriesInfo.orderInSeries` (0 without); `duration{hours,minutes,seconds}`
  as ms (0 = none); the **format's** cover (items carry none of their own); `kidsBook`; the format's
  `isLockedContent`/`isGeoRestricted` **as data** (every book is tried, as today). A key seen twice (offset paging
  under an insert) is kept once, the first. Books sorted as the shelf's: `(order, title)`. No language filter. The
  series' name is the top-level `title`, its picture `listMetadata.imageUrl.url`. A total that differs from
  `totalCount` is logged (counts only), never a failure.
- **D5 - Defaults.** The **picker** shows "Hele serien" selected; the add stores the posted `books` for each ticked
  series, `'shelf'` for a standalone book. The **entry page** always shows the stored value. A POST without the field
  (an old page, the tests' helper) is `'shelf'` on the add and "unchanged" on the entry page: the server never moves
  an entry to the whole series on a missing field.
- **D6 - A change lists at once, and what a switch does.** Saving a different value sets the entry's
  `music_listings.requested_at` to now (`music_sweep::request_relist`: `request_check`'s upsert without the
  `music_check_requests` row, so it doesn't count against Sjekk nå's 12 an hour / 48 a day; Sjekk nå on that entry
  then waits its 15 minutes, as after its own press) and wakes the sweeper. **Shelf -> series**: the hearted books keep
  their keys, rows, copies and the kid's hearts; the others join the list (and the tray, Q2). **Series -> shelf**: the
  books not on the shelf leave the list; on each phone their copies go (the bookmarked one too, when it isn't hearted)
  and the kid's hearts on them are deleted for good; positions stay, so a book listed again resumes where it was. The
  field's (i) says it in one sentence - a parent's choice, never a warning.
- **D7 - Failures keep the last good list.** Any failure of any page fails the whole check (never a half list that
  would drop books from the phones) with a code on the entry's card; the list stays. New codes: `series_gone` (404),
  `series_empty` (200 and nothing listable after D4), `bad_series` (unreadable JSON, a truncated page, `items` not a
  list, a bad or repeated token); the rest are today's (`http_<n>`, `network`, `timeout`, the login codes).
- **D8 - Past the cap.** The first 300 kept books in Storytel's order, sorted, `plan.capped = true`; the card says
  "de første {cap} bøkene (serien har flere)" with `cap` = the kept count. `keep_end` stays `"first"`.
- **D9 - The server doesn't learn from the phones.** A book that won't mint is the phone's `no_audio`: hidden on the
  phone, shown on a room where it fails at play, listed on the parent's phone row. The server keeps listing it -
  Storytel's answer to one phone at one time is no reason to hide the book everywhere, and the parent's remedy is the
  choice itself. `flag_reports` keeps skipping Storytel.
- **D10 - Nothing of a series read reaches the login card (QA M4).** A series read writes nothing to
  `music_storytel` (no `ShelfOk`, no `Failed`) and records no health OK; only the login it may cause records, through
  `bearer`/`login` as today. A network, timeout or 5xx page answer records the health `storytel` Transient class (as the
  shelf's); D7's codes and other statuses are the entry's alone, on its card (`storytel_status`, handlers/music.rs
  1699ff, is untouched).
- **D11 - The login's facts say whether the claim is there.** `LoginFacts.store: bool` (design 58 §2.7), set at the
  login from the payload; the Storytel card's session line and the login's log line (`store_claim=yes|no`) say it.
- **D12 - The picker's series line counts hearted books.** "Serie · 3 hjertede bøker": the shelf's count is true
  whichever choice is selected (QA Low).

## 3. The read (`storytel.rs`)

- **Constants**: `SERIES_LIST = "https://api.storytel.net/explore/lists/series"`, `SERIES_ACCEPT`,
  `MAX_SERIES_BOOKS = 300`, `MAX_SERIES_PAGES = 40`, `MAX_PAGE_TOKEN = 256`, `SERIES_BUDGET = 120 s`; `Config.series`
  (`{base}/explore/lists/series` under `STORYTEL_BASE`, which sends only a fake login). Kind `Page` (2 MB, 30 s).
- **`pub fn normalize_series_page(raw: &[u8]) -> Result<SeriesPage, ShelfError>`**, pure: `SeriesPage { name,
  cover, books: Vec<Book>, next: Option<String>, total: Option<u64> }` (D4). `items` absent or null = no books, not a
  list = error; `next` = `nextPageToken` as text (string or number; null, absent or "" = none).
- **`fn store_of(jwt: &Jwt) -> Option<String>`** (D3), also feeding `LoginFacts.store` at the login (D11);
  **`fn series_request(config, bearer: Option<&Jwt>, series_id, store, token)`**.
- **One authorised GET** (`fetch_authed`): `fetch_shelf`'s loop (bearer, one 401 re-login and retry while the refused
  session is the kept one, every request counted in `sent`) lifted out; `fetch_shelf` keeps its own recording, the
  series' no-claim path uses it without (D10).
- **`pub async fn series(&self, state, series_id) -> (Result<SeriesRead, StorytelError>, u32)`**: `SeriesRead {
  group: Group, capped: bool }`. `credentials`; the kept JWT through `bearer` (a login when none is usable, counted);
  the claim; then pages (D2, D3) under `SERIES_BUDGET` (past it `Fetch(Timeout)`). No session lock, no cache. Empty ->
  `SeriesEmpty`; `Group { kind: Series, series_id, target: series_target(id), name: page 1's title else the first
  book's `seriesInfo.name` (else the check keeps the entry's title), kids: any book's, cover: page 1's picture else
  the first book's, books }`.
- **Errors**: `StorytelError::{SeriesGone, SeriesEmpty, BadSeries}` with `code()` and `message()`; `class_of`:
  `BadSeries` none (Storytel's shape, the entry's), `SeriesGone`/`SeriesEmpty` none; `Fetch` and a 5xx/408/429
  `Status` Transient as today.
- The module's doc gains one paragraph (the series list, unauthenticated with the claim; still never bookmarks or
  audio) and an UPSTREAM line: the endpoint and its parameters as audiobook-dl and music-assistant call it (facts only,
  no code taken).

## 4. The check (`music_sweep.rs`)

- `check_entry` reads `storytel_books` with its other columns (its own SELECT, not `MusicEntry`) and passes it via
  `run_check` to `storytel_check(state, job, plan, target, books, mode)`.
- **Dispatch**: `parse_target(target)` is `(Series, id)` and `books == "series"` -> `state.storytel.series(state,
  &id)`; else today's shelf path. Both end in one `list_group(plan, group, now)` (today's mapping, unchanged), then
  `plan.capped = read.capped` for the series. The refused-login cooldown first for both (no request inside it);
  `job.spent()` before the read; the read's `sent` to `job.requests`.
- **Sjekk nå**: the same path, fresh by nature; its limits as today. **A routine sweep** reads every page each interval
  (the sweep hours, default 6 h; 24 h while no phone has it ticked): `ceil(books / 10)` GETs, 4 for a 37-book series,
  through `music_fetch` (one in flight, 200 ms apart). The art pass fetches each new book's cover once, as for the
  shelf.
- **The card** (`SweepView::card`): `listing.capped` on a Storytel entry -> `music.card.capped_first_books` with
  `cap` = the listing's item count. `storytel_check_message` and `entry_error_text` know the three new codes.
- **The phones' listing shape is unchanged** - no new key, no contract file, no `min_server` dependency.

## 5. The parent (PWA)

- **The entry page** (`templates/music_entry.html`): in the settings form, for a Storytel series only
  (`storytel_series` on `EntryTemplate`), a field above "Bøker på telefonen": label "Fra Storytel", an (i)
  (`aria-label` `common.more_info`) with D6's sentence, a `<select name="books">` "Hele serien" (`series`) / "Bare
  hjertede" (`shelf`) showing the stored value, its error slot as the others' (`error_field == "books"`);
  `EntryForm.books` carries it back on a refused save.
- **`save_entry`**: for a Storytel series, `books` absent -> stored value; `series`/`shelf` -> stored; anything else ->
  refused (`error.music_pick_choice`, field `books`, 400). Other entries ignore it (they never show it). A changed
  value -> D6; the security log uses `security.detail.music.entry_changed_series` (today's detail plus `books`) for a
  Storytel series. Redirect `#settings` as today.
- **The picker** (`templates/music_storytel.html`, `add_storytel`): in the group with "Kategori", a second `pick` row
  "Fra Storytel" with the two choices, "Hele serien" selected, shown only when a listed row is a series; the field's
  first sentence joins the picker's top (i). `PickerView.books` keeps the choice on a refused add. The INSERT stores the
  posted value for a series, `'shelf'` for a book (D5); the log's facts name it. The series rows' line counts hearted
  books (D12). **A series appears in the picker only with one hearted book** (unchanged; Q3).
- Nothing else in the PWA changes.

## 6. Words (nb / en)

Checked against root CLAUDE.md's "Words in the UI": a label distinct from "Bøker på telefonen" and the list header
"Bøker" (QA Low), two short choices, the why behind the (i); a state as a few words; nothing new on the kid's phone.

| Where | nb | en | Key |
|---|---|---|---|
| Entry page and picker, the field | Fra Storytel | From Storytel | `music.entry.storytel_books` (new) |
| Choice | Hele serien | Whole series | `music.entry.storytel_books_series` (new) |
| Choice | Bare hjertede | Hearted only | `music.entry.storytel_books_shelf` (new) |
| The field's (i); the picker's top (i) takes the first sentence (`..._info_add`) | Hele serien henter nye bøker uten at du må hjerte dem. Bytter du tilbake, går bøkene som ikke er hjertet, ut av telefonen. | Whole series brings in new books without you hearting them. Switching back takes the unhearted books off the phone. | `music.entry.storytel_books_info`, `music.entry.storytel_books_info_add` (new) |
| Picker, a series' line | Serie · {count} hjertet bok / Serie · {count} hjertede bøker | Series · {count} hearted book / Series · {count} hearted books | `music.storytel.series.one/.other` (changed) |
| Card, never listed | Storytel finner ikke serien lenger. / Storytel har ingen bøker i serien som kan lyttes til nå. / Storytel sendte en serieliste denne serveren ikke kan lese. | Storytel no longer has this series. / Storytel has no books in this series to listen to now. / Storytel sent a series list this server can't read. | `music.check.storytel.{series_gone,series_empty,bad_series}` (new) |
| Card, listed before | finner ikke serien hos Storytel lenger / ingen bøker i serien kan lyttes til nå / Storytel sendte en serieliste denne serveren ikke kan lese | the series is no longer at Storytel / no book in the series can be listened to now / Storytel sent a series list this server can't read | `music.entry_error.{series_gone,series_empty,bad_series}` (new) |
| Card note past the cap | de første {cap} bøkene (serien har flere) | first {cap} books (the series has more) | `music.card.capped_first_books` (new) |
| Storytel card, the session line | Økt: varer {min} min; inneholder en e-postadresse: {email}; inneholder landet: {store}. | Session: lives {min} min; holds an e-mail address: {email}; holds the country: {store}. | `music.settings.session` (changed; `{store}` from `session_email.yes/no`) |
| Security log, a series' save | innslag {id}: {name}, rekkefølge {order}, lagring {cache}, fortsett {resume}, bøker {books} | entry {id}: {name}, order {order}, cache {cache}, resume {resume}, books {books} | `security.detail.music.entry_changed_series` (new) |

`StorytelError::message` uses the `music.check.storytel.*` sentences for the three codes.

## 7. Migration

`0193_storytel_whole_series.sql` (0193 with design 157's 0192 on `main`; else the next free number then, never below
one on `main`):

```sql
-- 0193_storytel_whole_series.sql (design 158): a Storytel series entry's "Fra Storytel". 'shelf' lists the family
-- shelf's books of the series (design 26b §2.4; every entry made before this file), 'series' every released
-- subscription audiobook of the series from Storytel's series list. A standalone book and every other source stay
-- 'shelf'. Not in the phones' library: the listing keeps its shape.
ALTER TABLE music_entries ADD COLUMN storytel_books TEXT NOT NULL DEFAULT 'shelf'
    CHECK (storytel_books IN ('shelf', 'series'));
```

`migrations_from_73_in_order` gains `(193, "storytel whole series")` and its doc comment "Design 158's whole series
0193" (QA M8). The ALTER doesn't fire 0050's `music_entries_update_revision`; a later save moves the library revision
as every entry save does (harmless). `docs/notes/server/data-model.md`: the column and the recent-migrations line.

## 8. The kid's phone: what changes

No phone code changes (unless Q2); the listing is longer, and that is felt:

- **Downloads.** The keep set, its order (the bookmarked book first, then reading order, one at a time), the 1.5 GB
  floor and the Wi-Fi rule are as today. "Alle bøker" (every add's default) fetches the whole series; "De første N"
  fetches books 1-N plus the bookmarked one and the next and hides the rest until the kid gets there. Q1.
- **Nytt.** A new whole-series entry adds one book to the tray (as any new entry). An existing entry switched to the
  whole series adds every unhearted book (QA M2): the tray fills to 30 and other entries' NY marks go, and "N nye i
  Musikk" climbs as books download. A book Storytel later releases adds one, as wanted. Q2.
- **A switch back** (D6): the unhearted books, their copies and the kid's hearts on them go; positions stay.
- **A book Storytel won't mint**: `no_audio`, tried again a day later; hidden on the phone; **shown on a Sonos room**,
  where playing it fails ("Kan ikke spilles på Sonos"); the parent's phone row says "{count} feiler (Storytel ga
  ingen lyd for denne boka)". If every unhearted book fails, the mint needs the shelf: back to "Bare hjertede" (and
  auto-heart, §13, is the next thing to talk about).
- **Android 14-17**: no phone code without Q2; Q2's rule is pure Kotlin logic with no platform API - nothing differs
  between versions, unit tests only.

## 9. The owner's check after the release (QA M6)

On one phone, Wi-Fi on. Pick a **short series** (short books, say under 20 in all) whose entry is on "Alle bøker" and
has a hearted book or two already downloaded - or any entry whose hearted books are the series' first ones. Don't lower
"Bøker på telefonen" for the test: that would prune downloaded books outside the first N and read as a failure.
1. Storytel card (Musikk › Innstillinger): the session line says "inneholder landet: ja" (the verified shape; "nei"
   means the bearer fallback is what's tested).
2. Set "Fra Storytel" to "Hele serien", Lagre. Within a minute the entry page's "Bøker" group lists the whole series
   (no Sjekk nå needed).
3. The phone row: "x av y bøker på telefonen" - the hearted books are still counted as on the phone right away (not
   fetched again: the keys match), then x climbs as **unhearted** books download; play one on the phone (Storytel
   mints off the shelf).
4. If instead the row says "feiler (Storytel ga ingen lyd for denne boka)" for the unhearted books: switch back to
   "Bare hjertede" and tell us.
5. Later: a book Storytel releases in the series shows up after a sweep without a heart.

## 10. Files

**Server (M-)**: `migrations/0193_storytel_whole_series.sql`; `src/storytel.rs` (constants, `Config.series`,
`SeriesPage`, `normalize_series_page`, `store_of`, `series_request`, `fetch_authed`, `Account::series`,
`LoginFacts.store`, three error variants, `class_of`); `src/music_sweep.rs` (`check_entry`'s column, the dispatch,
`list_group`, `request_relist`); `src/music.rs` (`storytel_check_message`, `entry_error_text`); `src/handlers/music.rs`
(`EntryTemplate`/`EntryForm`, `render_entry`/`save_entry` with their own read of the column, `PickerView`,
`render_picker`, `add_storytel`, the card's capped note, `storytel_session`); `templates/music_entry.html`,
`templates/music_storytel.html`; `src/i18n/{en,nb}.json`; `src/tests/music_spotify.rs` (the migration list);
`testdata/storytel/series_page1.json`, `series_page2.json` (new, fake, v21 shape).

**Fake Storytel (S)**: `scripts/fake-storytel.py` - `GET /explore/lists/series/<id>` (no `Authorization` needed, as
Storytel's; one given must be the current JWT, 401 otherwise; no `nextPageToken` -> `series_page1.json`, `10` ->
`series_page2.json`, any other id or token 404), its docstring line, the selftest; `scripts/README.md` if its line
changes; `docs/testing/emulator.md`'s fake section (the route; a whole-series book needs its id in `--books`).

**Music app (S, only with Q2's rule)**: `logic/NewItems.kt` (`entryNews`), `NewItemsTest`.

**Docs**: `docs/notes/server/music.md` ("Vibb music: Storytel on the server": the choice, the read, the switch's
effects), `docs/notes/server/data-model.md`; with Q2 `docs/notes/music/` (the news rule). No contract, no README row.

## 11. Tests (lean)

Fixtures in the v21 shape with fake titles and ids, series `4242` (the shelf fixture's series with its book `555`, so
the fake's shelf and series agree): page 1 ten items, `nextPageToken: "10"`, `totalCount: 14`; page 2 four items,
`null`. Every item's `id` distinct from its format's `id`, its `bookId` and its `deepLink`'s number; among them `555`,
one unreleased, one purchase-only, one ebook-only, one locked (kept), one id repeated across the pages, one duration
with hours.

- `storytel::tests` - `normalize_series_page_keeps_playable_audiobooks` (the kept ids in order, the three skips, the
  item id never the format's or `bookId`, h/m/s -> ms, the format's cover, the locked flag, `next`, the title and
  `imageUrl`; `items` absent = empty, an object = error); `series_reads_every_page` (two pages joined in reading
  order, the repeat kept once, 2 requests, no `Authorization` with a claimed JWT and `store` in the URL; a JWT without
  the claim sends the bearer and no `store`, a page-2 401 then logs in once and retries; a chain of full pages stops at
  300 books with `capped`; a repeated or 257-character token is `bad_series`; a total unlike `totalCount` still
  lists); `the_store_claim_is_read_strictly` (`"STHP-XX"` used; absent, a space or `&` -> none; `LoginFacts.store`
  follows).
- `tests::music_storytel` - `a_whole_series_entry_lists_storytels_series` (added with `books=series`: a check reads the
  series and no shelf, lists `555` under its shelf key with its row, plus the unhearted books; then 404 ->
  `series_gone`, an empty series -> `series_empty`, a page-2 503 -> `http_503`, each with the list and its version
  unchanged and **the login row's `login_error` untouched**); `switching_books_relists_at_once` (Lagre with
  `books=series` on a shelf entry: stored, `requested_at` set, no `music_check_requests` row, `assert_lands` at
  `#settings`; the page then shows `series` selected; back to `shelf`: the shelf's list; a standalone book's form with
  `books=series` stays `shelf`; `books=other` -> 400 with the field marked; a phone's library read still answers -
  QA M1); `the_picker_offers_the_whole_series` (`series` selected when a series is listed, no row with only books; a
  POST with `books=series` stores `series` for the series and `shelf` for the book; without the field `shelf`).
- The migration: `migrations_from_73_in_order`'s new row, and in the last test a row inserted without the column reads
  back `'shelf'` (QA M8).
- `i18n::tests`, `nb_pages_have_no_english` and `pages_restore_scroll_after_auto_save` cover the words and the form as
  they stand; the existing shelf tests run unchanged (D5).
- `scripts/fake-storytel.py --selftest`: the two pages, a wrong JWT 401.
- With Q2: `NewItemsTest` - a settled Storytel entry gaining 4 fresh keys acknowledges all and adds the first in
  reading order; gaining 3 adds 3; a non-Storytel entry gaining 10 adds 10.

No emulator gate for the server's read; the live answer that matters - a mint off the shelf - only a real account
gives: §9.

## 12. Questions to the owner (open)

- **Q1 - What a new "Hele serien" entry keeps on the phone.** Recommended: **"Alle bøker" as today** - every book
  downloads (one at a time, Wi-Fi unless mobile data is on, stopped at 1.5 GB free), so every book and every new one
  shows on the phone, which is the point. The cost: a long series is many GB and many downloads in a row on the
  family's account; how Storytel sees that is unknown. Alternative: **"De første 5"** for a new whole-series entry
  (one constant) - books 1-5 plus the one the kid is on and the next; the rest, new ones too, stay hidden until the
  kid gets there.
- **Q2 - The Nytt tray when you switch an existing entry.** Switching fills the kid's Nytt with every unhearted book
  of the series (up to 30, pushing other entries' NY out) and "N nye i Musikk" climbs as they download. Recommended: **a
  small music-app rule, size S** - a Storytel listing that brings more than 3 new books at once to an entry the phone
  already had (a switch, or several books hearted at once) marks them all seen and puts only the first of them in
  reading order in Nytt; one function and its tests, in the next music RC alongside this server release (no server
  dependency, Android-neutral). It also changes today's case of hearting 4+ books of a series at once (one NY instead
  of four). Alternative: **accept** it - a one-time flood per switch that fades as the kid plays or as newer items push
  it out.
- **Q3 - No heart at all: paste a series link.** Today a series must be hearted once to appear in the picker.
  Recommended: **yes, but as a follow-up after §9** confirms Storytel mints off the shelf (if it doesn't, a series with
  no hearted book plays nothing). Then: a field on the Storytel page taking a link `storytel.com/<land>/series/<slug>-
  <id>` (as Spotify's links live on their own page), one series read for its name and to check it exists, added as
  "Hele serien" - size **S+** (`parse_link`'s Storytel form and its refusal on the general add, the page's field, the
  handler, tests). Alternative: keep the one heart (nothing to build).

## 13. Not chosen

- **Auto-heart** (`POST /libraries/bookshelf` for each new book): it writes into the family's Storytel account; only
  if §9 shows the mint needs the shelf.
- **A union of shelf and series** in "Hele serien": one more read and a merge for a rare case (a bought purchase-only
  book); such a book stays under "Bare hjertede".
- **A cheap gate** (page 1's `totalCount`/`followingInfo.newestItemReleaseDate` deciding whether to read the rest): a
  stored mark to save a few GETs a day per series.
- **Learning from the phones' `no_audio`**: D9.
- **Always sending the bearer**: unverified without `store`, a 401 path on every page, the family's bearer to one more
  API, and nothing gained over the verified shape (D3).
- **A pause between Storytel downloads on the phone**: a music-app change; only if Q1 and §9 call for it.
- **A language filter**: a series' books are listed as Storytel lists them.

## 14. Risks

- **The mint off the shelf** is unconfirmed (§8, §9): the worst case is a list of books the phone can't fetch - hidden
  on the phone, failing on a room, shown on the parent's phone row - mended by the choice.
- **The explore API is undocumented**: a new version, paging token or moved field fails the check with a code and
  keeps the list; the pinned `Accept` (verified 2026-12-14) and D4's tolerant reads keep the rest.
- **401 churn on the fallback**: without the claim, a family JWT the explore API rejects costs one re-login per
  whole-series check (the retry's 401 then fails `http_401`), within the login backoff; with the claim no bearer is
  sent and there is no 401 path.
- **Storytel's view of many downloads in a row** [assumed]: bounded by Q1 and the parent's "Bøker på telefonen".
- **Offset paging** can skip a book inserted mid-read; the next sweep lists it.

## 15. Design QA of rev 1 (2026-12-14, on c712a5bdb: 0H 8M + Lows, all taken)

| # | Finding | Taken |
|---|---|---|
| M1 | A `MusicEntry` field breaks `LibraryRow`/`LIBRARY_ENTRIES`, every phone's library read | D1: the column stays off `MusicEntry`, read by its own query in the check, the entry page and the picker; §1, §10; a library read in the switch test (§11) |
| M2 | Switching an existing entry floods the Nytt tray; "nothing on the phone changes" was wrong | §0, §1, §8 corrected; Q2 with a sized music-app rule (S) recommended; its tests in §11 |
| M3 | Series -> shelf deletes the kid's hearts on the dropped books and their copies, the bookmarked one too | D6 and §8 say it; one sentence behind the field's (i) (§6), a choice, not a warning |
| M4 | Series failures must not reach the login card | D10: nothing written to `music_storytel`, no health OK; Transient for network/timeout/5xx; the error on the entry's card; asserted in §11 |
| M5 | Bearer-without-store and the v21 shape unverified | One GET done (§1): 200, same items, `listMetadata.imageUrl` instead of `seriesMetadata`, `orderBy=seriesOrder` taken; D3 decided - no bearer with the claim, bearer only as the fallback; D11 `LoginFacts.store` on the card and the log line |
| M6 | §9's check gave a false signal and pruned copies | §9 reworked: a short series on "Alle bøker", or hearted books first in the series; no lowering; step 3 reworded |
| M7 | A series still needs one heart; a pasted link would drop it | §0 and §5 say it; Q3 sized S+, recommended after §9 |
| M8 | The migration list test and a default test | §7 and §11: `(193, "storytel whole series")` with its doc line; a row without the column reads `'shelf'` |
| Low | Sonos rooms show every listed book | §1, D9, §8: shown on a room, fails at play |
| Low | Cap note's count; stop while reading | D2: stop at 300 kept books (pages a separate bound, 40); D8 `cap` = the kept count |
| Low | Pin `orderBy`; bound the token; `totalCount` | D2 `orderBy=seriesOrder` (verified); D3 a token over 256 or repeated = `bad_series`; D4 a differing total logged, not failed |
| Low | Fixtures' ids; no item-level cover | §11: item id distinct from format id, `bookId`, `deepLink`; D4: the format's cover only |
| Low | "Bøker" collides; the (i)'s label; the picker's count | §6: "Fra Storytel"; `common.more_info`; D12 "hjertede bøker" |
| Low | D5: the entry page shows the stored value | D5 rewritten: only the picker defaults to "Hele serien" |
| Low | 401 churn | §14 |
