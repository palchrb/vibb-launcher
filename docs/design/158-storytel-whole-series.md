# Design 158: Storytel - a whole series without the heart, and Storytel that streams

Status: design note, **revision 5**, 2026-12-14: **built** on branch `build-158` (server, PWA, music app, fake Storytel);
emulator rows S1-S9 (§11, Android 14 and 16) and the owner's Jelly check (§10) owed. **Q3 is not in this build**: the
pasted series link waits for the owner's Jelly check (§10 step 3) - designed here, not built.
**Rev 5** records the owner's answers of 2026-12-14 (§12): yes to D14, D15, Q2 (in this build) and Q3 (after §10 step
3); the defaults as recommended ("Bare hjertede" everywhere, the field "Fra Storytel", RSS's cache list, migration 0193 -
still the next free on `main`). What the build changed in the note: §18.
Revisions: 1 c712a5bdb; 2 daf3bcb2f (took the design QA of rev 1, §16; merged as a doc); 3 95d10990e; 4 d39d2bb7b.
**Rev 4** takes the design QA of rev 3 (0H 5M 10L, all taken, §17): the stream's CDN client and the debug switch, the
held books downloaded while they stream, every `itemPlayable` caller, the stream's own mint budget and the JWT kept
warm while a book plays, and a Storytel failure mid-book that pauses instead of moving on. The owner's open points:
D14, D15, Q2, Q3.
**Rev 3** takes the owner's two decisions of 2026-12-14: every entry defaults to "Bare hjertede" and Storytel's "Bøker
på telefonen" gets RSS's choices; **Storytel streams on the phone** as RSS does - its copy first, else a stream from a
fresh mint at play. Rev 3 adds the music app's side (§8), migration 0193's cache fix, and new phone rows. Q1 is moot
(§12); Q2 and Q3 are open.

PLAN's inbox item "Storytel: a whole series without the heart", approved 2026-12-14. The owner: "alt som vi laster ned
må per nå være hjertet for å havne i bokhylla og så over på vibb music", "Test gjerne hele serien automatisk takk",
"Kanskje vi kan legge inn at man kan velge om man skal kun legge inn hjertede bøker - eller alle under serien?", then
"det er hjertede episoder som lastes ned i utgpunktet, men at man kan velge alle episoder? og at det bør veære mulig å
velge mellom å laste ned 0, alle eller x,y,z som for rss?", and "Do it" to streaming: the copy first, else a stream
from a fresh mint at play, a fresh mint when the signed URL runs out mid-book, mobile data by the music app's own
switch.

Marks: **[code]** this repo at 257ed95bc; **[live]** unauthenticated GETs of Storytel's explore API (2026-12-14; the
samples are in the session scratchpad, never in the repo); **[ext]** other clients' code (jo1gi/audiobook-dl,
music-assistant, debba/storytel-player), read, not run; **[media3]** Media3's behaviour from its code as we use it,
not re-read for this note; **[assumed]** not checked. Each [media3]/[assumed] that matters is a phone row (§11).

## 0. Verdict

Buildable in one round, three parts: **server M-** (the choice, the series read, Storytel's download counts), **music
app M** (streaming), the fake Storytel **S**. No contract change; the listing keeps its shape.

1. **"Fra Storytel"** on a Storytel series entry: **"Bare hjertede"** (the default everywhere, every existing and every
   new entry) lists the family shelf's books as today; **"Hele serien"** lists every released subscription audiobook of
   the series from Storytel's explore API (verified live, unauthenticated with the login's `store` claim), so a book
   Storytel releases appears at the next sweep without a heart. A standalone book always follows the shelf. A series
   still needs one hearted book once to be picked (Q3 would drop that). Migration **0193** adds
   `music_entries.storytel_books`.
2. **"Bøker på telefonen"** takes RSS's choices (Ingen, 1, 3, 5, 10, 20, Alle) and means the offline copies only, kept
   **from where the kid is** in the series (D14). A new Storytel entry starts at **3** (D15, recommended over PLAN's
   "Alle": with streaming a copy is for offline play only). The migration turns a stored Storytel `0` (vibb's "all")
   into `-1`, since 0 now means none.
3. **Storytel streams.** Every listed book shows on the phone; a book with its (sealed) copy plays from it, any other
   streams through the streaming switch's gate from a URL the phone mints when the player opens the book - and mints
   again on every later open (a seek, a dropped connection), so an expired token never ends a book. The stream writes
   nothing to the phone (D19): the sealed copies of design 117 keep their one writer, the download job. A book
   Storytel refuses shows to the kid and fails at play ("Kan ikke spilles nå"), and the parent's phone row says so.

The off-shelf mint is still unconfirmed; streaming makes it the first thing the owner sees (§10).

## 1. What the code says (and where the research, rev 2 or the brief was off)

- **Today's listing [code].** `music_sweep::storytel_check` reads the family's shelf (5 minutes old at most, fresh for
  Sjekk nå) and lists the group whose target is the entry's; no group is `not_on_shelf`; every error keeps the last
  good list. A known book keeps its row (first sighting, art) under the same key by either path.
- **The key [code][live].** The shelf keys a book by `model.id`, never the abook format's id. In the explore list the
  item `id` equals the format's id for books 1-8 and differs from book 9 on (`771782` vs `771647`); under the pinned
  `Accept` each item's `deepLink` is `.../book-details/consumables/<item id>`: the item `id` is the consumable id.
- **The pinned version [live].** One GET with `Accept: application/vnd.storytel.explore-v21+json`, `store=STHP-NO`,
  `orderBy=seriesOrder`, series 26175 page 1: 200, `totalCount` 37, `nextPageToken` "10", the same ten ids in order.
  Top level: `id` `"26175"`, `listMetadata.imageUrl.url` the picture (no `seriesMetadata`), `title` the name.
- **The store [ext][live].** The explore call takes the whole `store` claim ("STHP-NO", verified). Bearer without
  `store` is unverified (audiobook-dl pages with its bearer and no `store`, always with `includeLanguages`).
- **Download-only today [code]** (design 26b §3.2-§4.4, `docs/notes/music/storytel.md`): `Snapshot.visible` shows a
  Storytel book on the phone only with its copy (on a Sonos room always); `mediaItem` gives it the uri
  `storytel:book:<cid>`, the sealed cache key and `ItemTag(copyOnly = true)`; `itemRoute` sends it to
  `MediaCache.storytelPlaybackFactory` - a `CacheDataSource` with **no upstream** and no sink, read through
  `SealDataSource`; `itemPlayable` needs a copy (its url is null); `bookNotOnPhone` (and `coverTapAwaitsBook`,
  `storedRowAwaitsBook`) makes a place on a book without a copy start nothing ("Ikke lastet ned - trenger Wi-Fi",
  never another book); `recordsItemError(entry, hasUrl)` records nothing for a Storytel book on the player. "N av M
  lastet ned" counts the visible books; "Del N av M" counts `snap.listed` (`countedOrder`).
- **RSS streaming [code]** (design 30): no copy -> `playability` STREAM when `streamAllowed(netCaps, streamMobileData)`
  (internet, a physical transport, never roaming, unmetered unless the music app's streaming switch is on); the
  `StreamGate` asks the same at every open; `WAKE_MODE_NETWORK` without a copy; a stream is written through to the
  cache by the `ThroughSink` above depth 0.
- **The mint [code]** (design 26b §4.1, design 58 §5): `StorytelAccount.mint(cid, timeoutMs, deadlineMs)` - the JWT
  the server hands out through the launcher's bridge (kept in memory, asked at most once at a time, 10 s), then
  `GET /assets/v2/consumables/<cid>/abook` without following the 302; `Mint.Url` (redacted), `NoAudio` (403, 404, 410,
  451, a 3xx without a usable Location), `Failed(status)`, `Unreachable`, and the account's `NotConfigured`, `Refused`,
  `LoginFailed`. A room mints with `(6 s, now + 10 s)` and refreshes the JWT ahead (`prefetchIfDue`).
- **Design 117 [code].** A Storytel book's copy is sealed: key `sealed:<entry key>:<cid>`, one data key per book in a
  record, written only through `SealDataSink` by the download job (which prepares the seal before its mint), "never
  one book under two keys". `ThroughSink` refuses a Storytel book (`refusePlainBook`).
- **Storytel's cache values [code].** The server reads a Storytel `cache` 0 as all (`storytel::cache_value`, vibb's
  rule) on save, in the card, the import and the library (music.rs 1131); the phone's parser does the same
  (`Library.kt` 225). The PWA's choices are `[-1, 5, 10, 20]`; the add stores -1. RSS's are `music::CACHE_CHOICES`
  `[0, 1, 3, 5, 10, 20, -1]`, a new RSS entry `DEFAULT_CACHE` = 5.
- **The keep set [code].** `storytelKeepSet`: the **first** `cache` books in reading order, plus the bookmarked book and
  the next. With streaming that pins books 1-N whatever the kid is on (D14).
- **The Nytt tray [code].** An existing entry is neither `pending` nor `settling`, every Storytel book is news-eligible,
  and the tray (30, family-wide) and "N nye i Musikk" show only visible items. Today a fresh book shows once
  downloaded; with streaming every listed book is visible, so a new book shows at once - and an existing entry switched
  to "Hele serien" puts every unhearted book in the tray **at once** (Q2).
- **A switch back [code].** A listing that no longer names a book deletes the kid's hearts on it (`pruneFavourites`) and
  its copy (the bookmarked one too); positions survive.
- **The picker [code]** adds only groups on the shelf. **`MusicEntry`** is flattened into the phones' `LibraryRow`: the
  new column stays off it. **Migrations**: highest on `main` 0192 (design 157): this is **0193**.

## 2. Decisions - the server

- **D1 - The choice is stored, read where used.** `music_entries.storytel_books TEXT NOT NULL DEFAULT 'shelf' CHECK
  (storytel_books IN ('shelf', 'series'))`; `'series'` only on a `storytel:series:*` entry. Not a `MusicEntry` field:
  read by its own query in `check_entry`, the entry page and the picker. Existing rows, the import and every other
  source read `'shelf'`.
- **D2 - "Hele serien" reads the series list, never the shelf.** `GET .../explore/lists/series/{id}?includeListDetails
  =true&includeFormats=abook&kidsMode=false&orderBy=seriesOrder[&store=<claim>][&nextPageToken=<token>]` until the
  token is null or absent; collecting stops at `MAX_SERIES_BOOKS` = 300 kept books, and at `MAX_SERIES_PAGES` = 40 as a
  request bound, all within `SERIES_BUDGET` = 120 s. Never `not_on_shelf`.
- **D3 - Store, bearer, version.** With the login's `store` claim (1-32 `[A-Za-z0-9-]`, read with `jwt_payload`, never
  logged): **no `Authorization`** (verified; no 401 path; the bearer not sent to one more API). Without it: the bearer
  and no `store`, with `fetch_shelf`'s one re-login and retry on a 401. `Accept: ...explore-v21+json` always. A
  `nextPageToken` over 256 characters, or the one before again, is `bad_series`.
- **D4 - What is listed (v21).** Per item: the `abook` format (none: skipped); its `isReleased: false`: skipped; its
  `availabilityInfo`, when present, needs a `subscription` entry whose `isReleased` isn't false (else skipped:
  purchase-only); key = item `id` (`id_text` + `consumable_id_ok`), never the format's `id`, `bookId` or `deepLink`;
  title; `seriesInfo.orderInSeries` (0 without); `duration{hours,minutes,seconds}` as ms; the format's cover;
  `kidsBook`; `isLockedContent`/`isGeoRestricted` as data. A key seen twice: the first. Sorted `(order, title)` as the
  shelf. Name `title`, picture `listMetadata.imageUrl.url`. A total unlike `totalCount` is logged, never a failure.
- **D5 - Defaults: "Bare hjertede" everywhere** (the owner, rev 3). The picker's select and a new entry: `'shelf'`; the
  entry page shows the stored value; a POST without the field is `'shelf'` on the add and "unchanged" on the entry page.
- **D6 - A change lists at once, and what a switch does.** A changed value sets `music_listings.requested_at` to now
  (`music_sweep::request_relist`: no `music_check_requests` row; Sjekk nå then waits its 15 minutes) and wakes the
  sweeper. Shelf -> series: the hearted books keep keys, rows, copies and hearts; the others join (and the tray, Q2).
  Series -> shelf: the unhearted books leave; on each phone their copies go (the bookmarked one too) and the kid's
  hearts on them are deleted; positions stay. The field's (i) says it in one sentence - a choice, never a warning.
- **D7 - Failures keep the last good list.** Any page failing fails the whole check, with a code on the entry's card:
  `series_gone` (404), `series_empty` (nothing listable), `bad_series` (unreadable, truncated, `items` not a list, a bad
  or repeated token); the rest are today's.
- **D8 - Past the cap**: the first 300 kept books, `plan.capped`, the card's note with the kept count.
- **D9 - The server doesn't learn from the phones.** A refused book is the phone's `no_audio`; the server keeps listing
  it; `flag_reports` keeps skipping Storytel.
- **D10 - Nothing of a series read reaches the login card.** No `music_storytel` write, no health OK; network, timeout
  and 5xx record the health Transient class; the error is on the entry's card.
- **D11 - `LoginFacts.store: bool`**: the Storytel card's session line and the login's log line say whether the claim
  is there.
- **D12 - The picker's series line counts hearted books**: "Serie · 3 hjertede bøker".
- **D13 - Storytel takes RSS's offline choices** (the owner, rev 3): `music::CACHE_CHOICES` `[0, 1, 3, 5, 10, 20, -1]`
  on the entry page, the library card's select (`save_offline`) and the add; `storytel::CACHE_CHOICES` and
  `cache_value` go, except in the Vibb import (vibb's 0 there still means all, -> -1). The library sends the stored
  value (music.rs 1131 loses `cache_value`). Migration 0193 rewrites a stored Storytel `0` to `-1` (what it meant).
- **D14 - "N books" are kept from where the kid is** (open for the owner, recommended). `storytelKeepSet`: 0 none; -1
  all; N - the bookmarked book and the books after it **in play order** (`playOrder` - the order the kid hears, and
  phase 1's "the next" for N = 1, so one rule, not two; as built never past the series' end, §18), N in all, plus the one after the
  bookmark for N = 1; without a bookmark (or one no longer listed) the first N in play order. RSS's "newest N" has no
  meaning in a series, and with streaming "the first N" would pin books the kid finished while the one they're on
  streams. `StorytelTest` pins it with reading order and with newest-first. The PWA's words: "Ingen", "1 bok", "3 bøker", ..., "Alle
  bøker". The download order (the bookmarked book first, then reading order), the 1.5 GB floor and the downloads
  switch are as today.
- **D15 - A new Storytel entry starts at 3** (recommended; PLAN's line said the add keeps "Alle bøker", which predates
  streaming - one constant if the owner wants -1 or RSS's 5): with streaming a copy is only for offline play; three
  books from the kid's place cover a trip; audiobooks are 50-500 MB each where an episode is tens of MB, so RSS's 5 is
  more than a book series needs; "Alle" on a whole series would download it all. Existing entries keep their value.

## 3. The read (`storytel.rs`)

- **Constants**: `SERIES_LIST`, `SERIES_ACCEPT`, `MAX_SERIES_BOOKS = 300`, `MAX_SERIES_PAGES = 40`, `MAX_PAGE_TOKEN =
  256`, `SERIES_BUDGET = 120 s`; `Config.series` (`{base}/explore/lists/series` under `STORYTEL_BASE`). Kind `Page`.
- **`pub fn normalize_series_page(raw) -> Result<SeriesPage, ShelfError>`**, pure: `{ name, cover, books, next, total
  }` (D4); `items` absent or null = no books, not a list = error.
- **`fn store_of(jwt) -> Option<String>`** (D3, D11); **`fn series_request(config, bearer: Option<&Jwt>, series_id,
  store, token)`**; **`fetch_authed`** - `fetch_shelf`'s 401 loop lifted out.
- **`pub async fn series(&self, state, series_id) -> (Result<SeriesRead, StorytelError>, u32)`**, `SeriesRead { group,
  capped }`: credentials, the kept JWT through `bearer` (a login when none, counted), the claim, the pages under the
  budget; no session lock, no cache; empty -> `SeriesEmpty`; the `Group` as the shelf's (name, kids, cover, books).
- **Errors** `SeriesGone`, `SeriesEmpty`, `BadSeries` (codes `series_gone`, `series_empty`, `bad_series`);
  `class_of`: none for the three, `Fetch` and 5xx/408/429 Transient. The module's doc and an UPSTREAM line (facts
  only).

## 4. The check (`music_sweep.rs`)

`check_entry` reads `storytel_books` in its own SELECT; `storytel_check(state, job, plan, target, books, mode)`
dispatches `(Series, id)` + `"series"` to `state.storytel.series`, else the shelf; both end in `list_group` (today's
mapping), then `plan.capped` for the series. The cooldown first, `job.spent()` before, `sent` to `job.requests`. Sjekk
nå and a routine sweep read every page (`ceil(books / 10)` GETs per interval, 4 for a 37-book series). The card's
capped note and the two error-text maps know the new codes. The listing keeps its shape.

## 5. The parent (PWA)

- **The entry page** (`music_entry.html`): for a Storytel series, above "Bøker på telefonen", "Fra Storytel" with an
  (i) (`common.more_info`) and `<select name="books">` "Bare hjertede" / "Hele serien" showing the stored value;
  `save_entry` stores `series`/`shelf`, keeps the stored value without the field, refuses anything else (field `books`,
  400); a change -> D6; the security log's `entry_changed_series` detail. **"Bøker på telefonen"** for every Storytel
  entry (D13, D14): the seven choices with book words, its (i) "Bøkene fra der barnet er i serien lastes ned; de andre
  strømmes." with today's Wi-Fi sentence.
- **The picker** (`music_storytel.html`, `add_storytel`): a "Fra Storytel" row by "Kategori", "Bare hjertede" selected,
  shown when a series is listed; the add stores the posted value for a series, `'shelf'` for a book, and `cache` = 3
  (D15); the series line counts hearted books (D12).
- **The library card's offline select** (`save_offline`) takes D13's choices for Storytel.
- Redirects as today (`#settings`, the card's own anchor): no jump.

## 6. Words (nb / en)

Checked against root CLAUDE.md's "Words in the UI"; on the kid's phone nothing new - a streamed book reads as an RSS
episode does, a refused one as any item that can't play.

| Where | nb | en | Key |
|---|---|---|---|
| Entry page and picker, the field | Fra Storytel | From Storytel | `music.entry.storytel_books` (new) |
| Choice | Bare hjertede | Hearted only | `music.entry.storytel_books_shelf` (new) |
| Choice | Hele serien | Whole series | `music.entry.storytel_books_series` (new) |
| The field's (i) (the picker's top (i) takes the first sentence, `..._info_add`) | Hele serien henter nye bøker uten at du må hjerte dem. Bytter du tilbake, går bøkene som ikke er hjertet, ut av telefonen. | Whole series brings in new books without you hearting them. Switching back takes the unhearted books off the phone. | `music.entry.storytel_books_info`, `..._info_add` (new) |
| "Bøker på telefonen", choices | Ingen / 1 bok / {n} bøker / Alle bøker | None / 1 book / {n} books / All books | `music.cache.none` (exists), `music.cache.books.one/.other` (new), `music.cache.all_books` (exists); `music.cache.first`, `first_from_vibb` go |
| "Bøker på telefonen", its (i) | Bøkene fra der barnet er i serien lastes ned; de andre strømmes. | The books from where the child is in the series are downloaded; the others stream. | `music.entry.storytel_downloaded` (changed) |
| Picker, a series' line | Serie · {count} hjertet bok / Serie · {count} hjertede bøker | Series · {count} hearted book / books | `music.storytel.series.one/.other` (changed) |
| Card, never listed | Storytel finner ikke serien lenger. / Storytel har ingen bøker i serien som kan lyttes til nå. / Storytel sendte en serieliste denne serveren ikke kan lese. | Storytel no longer has this series. / Storytel has no books in this series to listen to now. / Storytel sent a series list this server can't read. | `music.check.storytel.{series_gone,series_empty,bad_series}` (new) |
| Card, listed before | finner ikke serien hos Storytel lenger / ingen bøker i serien kan lyttes til nå / Storytel sendte en serieliste denne serveren ikke kan lese | the series is no longer at Storytel / no book in the series can be listened to now / Storytel sent a series list this server can't read | `music.entry_error.{...}` (new) |
| Card note past the cap | de første {cap} bøkene (serien har flere) | first {cap} books (the series has more) | `music.card.capped_first_books` (new) |
| Storytel card, the session line | Økt: varer {min} min; inneholder en e-postadresse: {email}; inneholder landet: {store}. | Session: lives {min} min; holds an e-mail address: {email}; holds the country: {store}. | `music.settings.session` (changed) |
| Security log, a series' save | innslag {id}: {name}, rekkefølge {order}, lagring {cache}, fortsett {resume}, bøker {books} | entry {id}: {name}, order {order}, cache {cache}, resume {resume}, books {books} | `security.detail.music.entry_changed_series` (new) |

The phone's existing strings carry the rest: "Kan ikke spilles nå" (`cant_play`), "Ikke lastet ned - trenger Wi-Fi"
(`not_downloaded`), "Trenger internett" (the no-network message).

## 7. Migration

```sql
-- 0193_storytel_whole_series.sql (design 158): a Storytel series entry's "Fra Storytel" - 'shelf' lists the family
-- shelf's books of the series (design 26b §2.4; every entry before this file), 'series' every released subscription
-- audiobook of the series from Storytel's series list; a standalone book and every other source stay 'shelf'. Not in
-- the phones' library. And a Storytel cache of 0, vibb's "all", becomes -1: from here 0 means no books on the phone
-- (Storytel streams, design 158 rev 3).
ALTER TABLE music_entries ADD COLUMN storytel_books TEXT NOT NULL DEFAULT 'shelf'
    CHECK (storytel_books IN ('shelf', 'series'));
UPDATE music_entries SET cache = -1 WHERE source = 'storytel' AND cache = 0;
```

The UPDATE fires 0050's revision trigger once (the phones refetch their library: harmless). `migrations_from_73_in_order`
gains `(193, "storytel whole series")` and its doc line; `data-model.md` the column and the line.

## 8. Decisions - the music app: Storytel streams

The rule (the owner, rev 3): **the copy first, else a stream** - as RSS. What 26b's download-only rules become:

- **D16 - Every listed book is visible.** `Snapshot.visible`: a Storytel entry shows every listed book on both
  renderers. `forRenderer(remote)` keeps its signature and callers (Storytel was its only difference; removing the axis
  is a refactor of 1b's call sites with no behaviour - not now). "N av M lastet ned" and the list's offline marks keep
  phase 1's rules over the visible (now all) books; `countedOrder`/"Del N av M" are unchanged (the two orders now
  agree).
- **D17 - Playable = a copy, or a stream the gate allows.** `itemPlayable(kind, entry, item, hasCopy, caps,
  streamMobileData)` takes the item and computes `streamable` itself (`item.url != null || entry.source == STORYTEL`, as
  `fetchable`), so no caller can pass `url != null` again (QA M3): `ui/UiModel.kt` `unplayableNow` (:88, its comment at
  :83 rewritten - a Storytel entry with no copy is dimmed only when the gate is shut) and `favouritesUi` (:145),
  `PlaybackService` `mixPlayable` (:1161) and `playable` (:1649). `playability` is then LOCAL with a copy, STREAM when
  `streamAllowed(netCaps, streamMobileData)` (Wi-Fi, or mobile data with the streaming switch on, never roaming), else
  NEEDS_NETWORK. A Storytel book with a permanent `no_audio` item error and no copy is not playable until its day is up
  (as `newsListed` reads it): the queue skips it instead of minting again. **A Storytel login that can't mint**
  (`StorytelAccount.state()` `none` or `refused`, QA L9): every book without a copy is unplayable and its tile dimmed
  ("Kan ikke spilles nå"); the state comes from `Store.storytelState`, which the sync writes where it reads `state()`
  for the report (the UI never opens the managed config itself).
- **D18 - "Never another book" offline.** `bookNotOnPhone` (and the cover-tap and stored-row waits, which reach
  `UiModel.kt:246`) becomes "no copy and the book not playable now" (D17): a place on such a book starts nothing and says
  "Ikke lastet ned - trenger Wi-Fi", never another book (26b §5.6's rule kept). With the gate open the book streams.
  **Mid-book the same holds** (QA M5): for a Storytel book a gate refusal, a network failure, an `http_5xx`/408/429
  after Media3's retries and an unreachable JWT pause at the place ("Ikke lastet ned - trenger Wi-Fi" for the gate,
  "Trenger internett" otherwise; no move-on, no item error for the gate), so the bookmark never jumps to a later book
  that has a copy. Only `no_audio` and a fresh URL the CDN refuses move on (the book itself can't play).
- **D19 - The stream reads the sealed copy, writes nothing.** `mediaItem`: the uri stays the source id
  `storytel:book:<cid>`, the custom cache key the sealed key, `ItemTag(cacheKey, publicOnly = true)` - `copyOnly` goes
  (Storytel was its only user; `itemRoute` sends a sealed key or a Storytel source id to the Storytel route as today).
  The route builds **`MediaCache.storytelStreamFactory`**: the sealed `CacheDataSource` read through `SealDataSource`
  (a partial or done copy's spans play from the phone), an upstream for the holes, and **no sink**. Writing the stream
  would make the player a second writer of a sealed book - the data key prepared at an open in the loader, racing the
  download job's `prepareSeal` - and design 117's "never one book under two keys" lives on one writer. A streamed book
  is fetched again when the keep set wants it; "Bøker på telefonen" is the copies. The stream factory sets
  `FLAG_IGNORE_CACHE_ON_ERROR` (QA L4): a sealed span that can't be read (a lost key on a partial copy) is skipped for
  the stream, which goes on from the CDN - nothing is written, so nothing plain lands on the phone - and the sync's own
  `dropLostBooks` check removes the copy as today; the copy-only player's "Ikke lastet ned" for a lost key is gone with
  the copy-only player. `StorageFactoriesTest` pins it by reflection (no sink, the seal reader, the flag).
- **D20 - The mint happens at each open.** The upstream is `StreamGate(StorytelStreamSource(http no-redirect))`:
  - `StorytelStreamSource.open(spec)` takes the cid from the `storytel:book:` uri, gets a URL and opens the CDN client
    with `spec`'s position, length **and key** (the sealed key stays on the http `DataSpec`, so the `LengthGuard`
    compares against the copy's stored length, `MediaCache.kt:409-415`; QA L2) - so a Range resume, a seek and a retry
    after a dropped connection each open with a valid URL;
  - **the client is the download's** (QA M1): `MediaCache`'s no-redirect http with `publicOnly =
    StorytelEndpoints.publicDownloads()` - public-only in a release, the LAN client only with the debug switch on the
    fake (10.0.2.2), else the guarded client refuses the fake's CDN and every emulator row fails. The new reader of
    `publicDownloads()` is `ItemMediaSourceFactory.kt` (where the route builds the stream factory); `debugBase` keeps
    its five readers (`publicDownloads` is one), and `SourceScanTest`'s reader map (`SourceScanTest.kt:376-381`) lists
    `publicDownloads` as read by `Downloads.kt` and `ItemMediaSourceFactory.kt`; `StorytelEndpoints.kt:31`'s comment
    names both;
  - the URL: one minted for the same cid less than 60 s ago is reused (a scrub's several opens cost one mint) - and
    never past the URL's own expiry when it carries one (a numeric `expires`/`exp` query parameter in epoch seconds:
    reused only until 10 s before it; QA L3) - held in memory only (`StreamUrls`, cid -> `Mint.Url` + elapsed time,
    dropped on a new Storytel generation, its `toString` redacted); else a mint (D22's budget). **Mints are single-flight
    per cid** (QA L1): concurrent opens of one book wait for the one mint in flight. A reused URL answered 401, 403 or
    410 at open is dropped and one fresh mint is tried in the same open (the single-use case, proven by the fake's new
    `--single-use`, §11 S1); a fresh URL refused is the CDN's `http_<status>`;
  - the blocking wait is `runBlocking` on the loader thread; an `InterruptedException` (Media3's cancel interrupts the
    loader [media3]) is rethrown as `InterruptedIOException`, as `CacheDataSource` does (QA L1);
  - `getUri()` returns the source id, never the minted URL (no token in an error, a log or Media3's `exo_redir`, which
    `CacheDataSource` writes only through a sink anyway [media3]);
  - the gate sits outside it: a shut gate mints nothing; the asset call itself is `runInterruptible`.
  - **Mid-book expiry**: a URL is used only for the open it was minted (or reused) for; a CDN connection that drops,
    times out or is cut when its token runs out is a load error, Media3 retries the load from where it was with a new
    open [media3], and that open mints. Position, bookmark and the queue are untouched.
- **D21 - Mint failures at play.** `StorytelStreamSource` throws `StorytelStreamException(mint)` (an IOException):
  - `NoAudio` -> item error `no_audio` (recorded: `recordsItemError` gains Storytel), "Kan ikke spilles nå", the
    shared move-on to the next playable book (`onError`); the policy doesn't retry it;
  - `Failed(status)` / `Unreachable`, and a CDN `http_5xx`/408/429 -> Media3's retries first (each a new open, so a new
    or reused mint), then **paused at the place** (D18, QA M5): `http_<status>` / `network` recorded as the item's
    transient error, "Trenger internett"; a tap tries again;
  - `LoginFailed("unreachable")` or `("deadline")` (the waiter's time ran out; the ask goes on and its answer is kept):
    transient - Media3's next retry finds the kept JWT; if it fails again, paused at the place, "Trenger internett";
  - `NotConfigured`, `Refused`, `LoginFailed("busy"/"key")` (the account, not the book) -> no item error, no retry, no
    move-on: paused at its place, "Kan ikke spilles nå" (and D17 dims the tiles once the sync knows the state); the
    report's `storytel` already says why;
  - `NoAudio`, and a **fresh** URL the CDN refuses (401/403/404/410/451) -> the book can't play: item error, "Kan ikke
    spilles nå", the shared move-on to the next playable book - the only two that move on.
  `SourceChangedPolicy` gains the fatal cases (`NoAudio`, the account's, a fresh URL refused); `MediaCache.errorCode`
  maps the exception through `mintItemError`; `onError` gets a Storytel branch before its move-on (`PlayFailure`'s new
  `storytelPausesInPlace(code, gated)`).
- **D22 - The stream's mint budget, and the JWT warm** (QA M4). The room's `(6 s, now + 10 s)` would leave the JWT
  wait 4 s (`StorytelSession.bearer`: `min(10 s, deadline - now - timeout)`, :155), and a slow bridge would turn into
  `LoginFailed("unreachable")` and count an outage (the download's backoff, :186-187). The stream mints with **`(6 s,
  now + 17 s)`**: the bridge's whole 10 s, then the asset call's 6 s. `StorytelAccount.prefetchIfDue()` (design 58 §5.1:
  an ask only when the kept JWT has less than `min(10 min, life / 3)` left) is called off main when a Storytel queue
  loads on the phone, at each move to a Storytel book without a copy, and **on the 15 s position-save tick while a
  Storytel book streams** - a back-15-s seek an hour in mints, and the JWT may have run out by then. **Latency at a
  tap**: with a kept JWT, the asset call (one request, ~0.5 s [assumed]) then the CDN's first bytes; without one, the
  bridge's ask first. Media3 shows buffering meanwhile. The next book's open happens near the end of the current one
  [media3], so an advance rarely waits. **Doze** [assumed]: the bridge's ask (a binder call; the launcher's request to
  the server) with the screen off during a long stream is unverified - row S8.
- **D23 - Offline and the network.** No network or a shut gate: no mint (D18 says what the kid sees, before and
  mid-book). The network up but the server unreachable: D21's `LoginFailed` path. A copy always plays, as today.
  `WAKE_MODE_NETWORK` while a book streams, `LOCAL` from its copy (today's rule by `hasCopy`).
- **D24 - Downloads and the keep set** (D14): unchanged machinery but one: **the held skip doesn't apply to Storytel**
  (QA M2). `downloadPlan` skips an item the player holds (`DownloadPlan.kt:101`; held = the current and the next
  whenever a queue is loaded, `PlaybackService.kt:2790-2800`) because RSS's `ThroughSink` would hold the cache's lock;
  the sinkless Storytel stream takes no lock (Media3's `openNextSource` releases the hole span when there is no cache
  write source [media3]), so the bookmarked book and the next download while the kid streams them: `if (ref in held &&
  !item.hls && !storytel) continue`. Held still means never pruned. The parser no longer reads a Storytel 0 as -1. **The
  rollout gap** (QA L8): an older music app reads a Storytel 0 as all (`Library.kt:225`) - between the server release
  and the music RC, a parent's "Ingen" downloads every book on such a phone; accepted under "no backwards
  compatibility on the phones yet" (only emulators), and the RC names this server (`min_server`).
- **D25 - Sonos unchanged.** A room already plays every listed book, minting at play (26b §5); the speaker fetches.
- **D26 - What the parent sees for a refused book**: the entry page's phone row "{count} feiler (Storytel ga ingen lyd
  for denne boka)", from the item error the stream (D21) or the download records. Nothing new on the server.
- **D27 - Secrets** (design 26b §0, 58 §7): the minted URL lives in `StreamUrls` and the open's request only; never in
  Room, a file, `renderer.json`, a log, the report or a `toString`; `Authorization` still only in `StorytelApi.kt`;
  `MediaCache` adds none, so no bearer reaches the CDN (`SourceScanTest` as today, plus `StreamUrls`' redaction).
- **Android 14-17**: Media3 and OkHttp only; no platform API is new or version-dependent (the foreground service type,
  the wake mode and the network callback are today's for RSS). Rows on 14 and 16 (§11).

## 9. The kid's phone: what changes

- **Every book of a Storytel entry shows** and plays: its copy if there is one, else a stream on Wi-Fi (or mobile data
  with the streaming switch). "Bøker på telefonen" decides the copies only, from where the kid is (D14).
- **Offline**: a book with its copy plays; one without says "Ikke lastet ned - trenger Wi-Fi" and the place stays.
- **A book Storytel refuses** shows and fails at play, "Kan ikke spilles nå", and the next book plays (D21). **A
  network or gate failure mid-book** pauses at the place (D18): the kid taps again, never lands in another book.
- **A login that can't mint** (no login, or the refused-login cooldown): the books without a copy are dimmed (D17).
- **Nytt**: a book Storytel releases in a whole series shows in Nytt at once (no longer after its download). After the
  update, tray items that were waiting for their download show at once too (a one-time step). An existing entry
  switched to "Hele serien" puts every unhearted book in the tray at once: Q2.
- **A switch back** (D6): the unhearted books, their copies and the kid's hearts on them go; positions stay.
- **Sonos**: unchanged.

## 10. The owner's check after the release (the Jelly)

On the Jelly, Wi-Fi on:
1. **Streaming**: on a Storytel entry ("Bare hjertede"), set "Bøker på telefonen" to "Ingen" - every hearted book still
   shows; tap one: it plays within a few seconds; seek ahead a few minutes: it goes on.
2. **A long play**: let a book stream for an hour or more (past any token's life): it plays on, the place is kept.
3. **The whole series**: Musikk › Innstillinger's Storytel card says "inneholder landet: ja". On a short series' entry,
   "Fra Storytel" -> "Hele serien", Lagre; within a minute the entry page lists the whole series. On the phone tap an
   **unhearted** book: it plays (Storytel mints off the shelf). If it says "Kan ikke spilles nå" and the entry page's
   phone row says "feiler (Storytel ga ingen lyd for denne boka)": switch back to "Bare hjertede" and tell us.
4. **Offline**: Wi-Fi off, mobile data off: a downloaded book plays; another says "Ikke lastet ned - trenger Wi-Fi".
   Then, while a book streams, turn Wi-Fi off: it pauses where it was (not another book).
5. **Screen off**: start a book streaming, lock the phone and let it play for over an hour: it plays on.
6. Later: a book Storytel releases in the series shows up without a heart.

## 11. Tests, phone rows

**Server (lean)**: fixtures in the v21 shape, fake titles and ids, series `4242` (the shelf fixture's, book `555`):
two pages (10 + 4, `totalCount` 14), item ids distinct from the format's, `bookId` and `deepLink`; one unreleased, one
purchase-only, one ebook-only, one locked, one id on both pages, one duration with hours.
- `storytel::tests`: `normalize_series_page_keeps_playable_audiobooks`; `series_reads_every_page` (joined, deduped,
  no `Authorization` with the claim and `store` in the URL, the bearer without it with one 401 re-login, the 300-book
  stop, a repeated or 257-character token `bad_series`, a differing total still lists);
  `the_store_claim_is_read_strictly` (and `LoginFacts.store`).
- The cache-0 pins move (QA L6): `tests/music.rs` (:1979-1990, :4258, :4306) and `tests/music_storytel.rs` (the
  entry page's choices) assert a Storytel 0 stays 0; `music.rs`'s own `storytel_cache_zero_is_all` becomes "0 is none,
  the import's vibb 0 is all"; `storytel::tests`' `cache_value` case goes with the function.
- `tests::music_storytel`: `a_whole_series_entry_lists_storytels_series` (no shelf read, `555` keeps its row; 404,
  empty, a page-2 503 each keep the list and leave the login row's `login_error` untouched);
  `switching_books_relists_at_once` (stored, `requested_at`, no check-request row, `assert_lands` `#settings`, back to
  shelf, a book stays `shelf`, `books=other` 400, a phone's library read still answers);
  `the_picker_defaults_to_hearted` (`shelf` selected, `series` stored when posted, `shelf` without the field, `cache`
  3); `storytel_takes_rsss_offline_choices` (0 and 3 saved on the page and the card, 0 sent as 0 in the library, an old
  vibb 0 in the import is -1).
- `music_import::tests`: the preview of a vibb Storytel 3 reads "3 bøker" (D14's words; QA L7).
- The migration: `migrations_from_73_in_order`'s row (`src/tests/music_spotify.rs`, where that test lives); a Storytel row with cache 0 and an RSS row with cache 0 before
  0193 read -1 and 0 after (the migration test's own database); a row without the column reads `'shelf'`.
- The existing suites cover words, the form and the scroll rule; the existing shelf tests run unchanged.

**Music app (unit)**:
- `StorytelTest`: `storytelKeepSet` from the bookmark in play order (N = 1, 3, all, none, no bookmark, a bookmark not
  listed, newest-first, the wrap at the end); the waits (`bookNotOnPhone`) with the book playable and not.
- `StorytelDownloadTest`/`DownloadPlanTest`: a held Storytel book is planned and downloaded; a held RSS item still skipped
  (QA M2).
- `RendererRulesTest`: `itemPlayable(entry, item, ...)` - a Storytel book without a copy is STREAM with the gate open,
  NEEDS_NETWORK shut, not playable with a `no_audio` error or a `refused`/`none` login; `recordsItemError` for Storytel.
- `UiModelTest` (QA M3): a Storytel entry with no copy on Wi-Fi isn't dimmed (`unplayableNow`), is dimmed with the gate
  shut and with a refused login; `favouritesUi` counts a streamable book; the cover-tap wait only when not playable.
- `SnapshotTest`: every listed Storytel book visible on both renderers.
- `StorytelStreamSourceTest` (against `TinyHttp` and a fake mint): a mint per open; a reuse inside 60 s and never past
  a URL's `expires`; a reused URL's 403 -> one fresh mint in the same open; a fresh URL's 403 -> `http_403`; each `Mint`
  failure -> its exception and code; two concurrent opens -> one mint; `getUri()` the source id; a Range open keeps
  the position and the http spec keeps the sealed key; an interrupt ends a blocked mint with `InterruptedIOException`;
  the mint's budget is `(6 s, now + 17 s)`.
- `StorageFactoriesTest`: the stream factory has no sink, reads through `SealDataSource` and sets
  `FLAG_IGNORE_CACHE_ON_ERROR`; the download factory unchanged. `ItemMediaSourceFactoryTest`/`itemRoute`: a Storytel book routes to the stream factory.
- `LibraryTest`: a Storytel cache of 0 parses as 0. `SourceScanTest`: `StreamUrls` redacted, no new `Authorization`,
  `publicDownloads` read by `Downloads.kt` and `ItemMediaSourceFactory.kt` (QA M1).
- `PlayFailureTest` (QA M5): for Storytel the gate, `network`, `http_503` after retries and the account's failures pause
  in place (no move-on; no item error for the gate and the account); `no_audio` and a refused fresh URL move on; RSS
  unchanged (it moves on).

**Emulator rows** (Android 14 and 16 only; the owner's OK first; the fake Storytel with `--books`; jelly36 for
screenshots):
- **S1 - stream**: "Ingen" on the phone, tap a book on Wi-Fi: plays from the fake's CDN (its log: one mint, then the
  `Range` opens of seeks, the same `FAKE-SIG-n` within 60 s); the position is saved; no new cache resource for the
  book's key. Again with the fake's new **`--single-use`** (a token answers one request, then 403; QA L3): each seek's
  reused URL is refused and the same open mints afresh - the kid notices nothing.
- **S2 - expiry and drops**: `--token-ttl 20 --drop-at 40`: the stream goes past 40 % with a new mint and a `Range`
  open; minutes of play past the token's life; no message to the kid.
- **S3 - a copy first**: a book half-downloaded (`--drop-at`, the job stopped) then played: the first half from the
  sealed copy (no CDN request for it), the rest streamed; the job later finishes the copy.
- **S4 - refused**: `--locked <cid>`: "Kan ikke spilles nå", the next book plays; the report's item error `no_audio`;
  a second tap the same day doesn't mint.
- **S5 - gates**: Wi-Fi off and the emulator on cellular, streaming switch off: "Ikke lastet ned - trenger Wi-Fi", the
  place unmoved; switch on: it streams. **Mid-book** (QA M5): with a later book downloaded, turn Wi-Fi off while a
  book streams past its buffer: paused at the place, the bookmark on the same book, never the downloaded one.
- **S6 - the JWT down**: `--jwt-down` with no kept JWT: paused at its place, "Trenger internett", no item error; the
  fake back: a tap plays.
- **S7 - Nytt** (with Q2's rule if taken): a shelf entry switched to the whole series in the fake: the tray gains one
  item (rule) or every new book (no rule).
- **S8 - screen off past the JWT** (QA M4): `--jwt-ttl 300`, a book streaming, the screen off and `adb shell dumpsys
  deviceidle force-idle`; past the JWT's life, a Range reopen (`--drop-at`) mints through the bridge: plays on, or the
  row records what Doze does to the ask.
- **S9 - download while streaming** (QA M2): "1 bok", stream the bookmarked book: the job downloads it meanwhile (the
  fake's log: the job's mint and the player's), the playback undisturbed.

## 12. Questions to the owner - answered 2026-12-14

The owner: yes to D14 (the copies counted from the bookmark onward, in play order), yes to D15 (a new Storytel entry at
3), yes to Q2 (the music app's Nytt rule, in this build), yes to Q3 but **not in this build** (the pasted link after the
Jelly's §10 step 3 confirms the off-shelf mint); the defaults as recommended. The questions as they were asked:

- **D14 - the kept books from where the kid is** and **D15 - a new entry at 3**: recommended above; say if you want
  "the first N" (today's rule) or "Alle"/5.
- **Q1 - moot.** It asked what a new "Hele serien" entry keeps on the phone; with "Bare hjertede" the default and
  streaming, a lower count hides nothing. D15 (a new entry starts at 3) replaces it - say if you want "Alle" or 5.
- **Q2 - Nytt when you switch an existing entry to "Hele serien".** With streaming every new book is visible at once,
  so the switch puts every unhearted book of the series in the kid's Nytt (up to 30, pushing other entries' NY out)
  and "N nye i Musikk" jumps at once. Recommended: **a small music-app rule (S)** - a Storytel listing that brings more
  than 3 new books at once to an entry the phone already had marks them all seen and puts only the first of them in
  reading order in Nytt; one function and its tests, in this round's music RC. It also turns hearting 4+ books of a
  series at once into one NY. Alternative: accept a one-time flood per switch.
- **Q3 - No heart at all: paste a series link.** Recommended: **yes, after §10 step 3** confirms Storytel mints off the
  shelf - a field on the Storytel page taking `storytel.com/<land>/series/<slug>-<id>`, one series read for its name,
  added as "Hele serien"; size **S+**. With streaming it plays at once. Alternative: keep the one heart.

## 13. Files

**Server (M-)**: `migrations/0193_storytel_whole_series.sql`; `src/storytel.rs` (§3; `CACHE_CHOICES` and `cache_value`
out); `src/music_sweep.rs` (§4, `request_relist`); `src/music.rs` (the library's cache, the error texts, its cache
test); `src/music_import.rs` (vibb's 0 -> -1 there); `src/handlers/music_import.rs` (the preview's words, :92-93:
`first_books` -> the entry page's book words; QA L7); `src/handlers/music.rs` (entry page, `save_entry`,
`save_offline`, the picker, `add_storytel`, the card's note, `storytel_session`, `storytel_caches` -> the shared choices
with book words); `templates/music_entry.html`, `templates/music_storytel.html`; `src/i18n/{en,nb}.json`;
`src/tests/music.rs`, `src/tests/music_storytel.rs` (the cache pins), `src/tests/music_spotify.rs` (the migration list;
QA L6); `testdata/storytel/series_page1.json`, `series_page2.json`.

**Music app (M)**: `media/StorytelStreamSource.kt` (new: the source, `StreamUrls`, the single-flight mint, the
exception); `media/MediaCache.kt` (`storytelStreamFactory`, `errorCode`, `SourceChangedPolicy`);
`media/ItemMediaSourceFactory.kt` (`copyOnly` out, the route's factory, the new `publicDownloads()` reader);
`storytel/StorytelEndpoints.kt` (the readers' comment); `data/Snapshot.kt` (D16); `data/Store.kt`
(`storytelState`); `playback/RendererRules.kt` (`itemPlayable(entry, item, ...)`, `recordsItemError`);
`playback/PlaybackService.kt` (`mediaItem`, `playable`/`mixPlayable`, the waits, `onError`'s Storytel branch, the
prefetch on load, on a move and on the save tick); `ui/UiModel.kt` (`unplayableNow`, `favouritesUi`, the cover-tap
wait; QA M3); `sync/DownloadPlan.kt` (the held skip; QA M2); `sync/Sync.kt` (writes `storytelState`);
`logic/Storytel.kt` (`storytelKeepSet`, `bookNotOnPhone`); `logic/PlayFailure.kt` (`storytelPausesInPlace`);
`model/Library.kt` (the 0 rule out); with Q2 `logic/NewItems.kt`; their tests and `SourceScanTest`. Docs: `music/CLAUDE.md` and
`docs/notes/music/storytel.md` ("Storytel is download-only" becomes "the copy first, else a stream"; the stream
factory; the mint at open), `docs/testing/emulator.md` (S1-S7).

**Fake Storytel (S)**: `scripts/fake-storytel.py` - `GET /explore/lists/series/<id>` (no `Authorization` needed; one
given must be the current JWT; the two fixture pages, else 404), `--single-use` (a CDN token answers one request), the
docstring, the selftest; the CDN already answers `Range` and `--token-ttl`/`--drop-at`.

**Docs**: `docs/notes/server/music.md` (the choice, the read, the switch, the counts), `data-model.md`.

## 14. Not chosen

- **Writing the stream into the sealed copy** (D19): a second writer of a sealed book; the download job fetches what the
  keep set wants.
- **Reusing a minted URL for long** (D20): Storytel's tokens are short-lived and may be single-use (vibb treats them so);
  60 s covers a scrub.
- **Removing the renderer axis of `Snapshot`** (D16): no behaviour, many call sites.
- **Auto-heart**, **a union of shelf and series**, **a cheap gate on page 1**, **learning from `no_audio`**, **always
  the bearer**, **a language filter**: as in rev 2.
- **A pause between Storytel downloads**: with streaming and 3 books from the kid's place, not needed.

## 15. Risks

- **The off-shelf mint** is unconfirmed: the worst case is a whole series whose unhearted books say "Kan ikke spilles
  nå" - mended by the choice (§10 step 3).
- **Streaming's mint at every open** puts one asset call before each open; a kid's long scrub reuses the URL (60 s). If
  Storytel rate-limits asset calls [assumed], `Failed(429)` is transient and retried by Media3 with its back-off.
- **Media3's behaviour** [media3]: that a dropped load reopens from its position (S2), that the loader's cancel
  interrupts a blocked mint, that no sink means no `exo_redir` - each a unit test or a row.
- **Doze and the bridge** [assumed]: a JWT ask with the screen off during a long stream (S8); the 15 s prefetch keeps
  the JWT fresh while the screen is on, so the ask with the screen off is the case left.
- **The explore API is undocumented**: a moved field fails the check with a code and keeps the list.
- **401 churn on the fallback** (no claim): one re-login per whole-series check; none with the claim.
- **Offset paging** can skip a book inserted mid-read; the next sweep lists it.

## 16. Design QA of rev 1 (2026-12-14, on c712a5bdb: 0H 8M + Lows, all taken in rev 2)

| # | Finding | Taken |
|---|---|---|
| M1 | A `MusicEntry` field breaks `LibraryRow`/`LIBRARY_ENTRIES` | D1: off `MusicEntry`, own queries; a library read in the switch test |
| M2 | Switching floods the Nytt tray | §9, Q2 (rev 3: the flood is visible at once with streaming; the rule still recommended) |
| M3 | Series -> shelf deletes hearts and copies | D6, §9; one sentence behind the (i) |
| M4 | Series failures must not reach the login card | D10; asserted in §11 |
| M5 | Bearer-without-store and the v21 shape unverified | One GET (§1); D3 no bearer with the claim; D11 `LoginFacts.store` |
| M6 | The owner's check gave a false signal | §10 reworked (rev 3: streaming makes step 3 a tap) |
| M7 | A series still needs one heart | §0, §5; Q3 |
| M8 | The migration list test and a default test | §7, §11 |
| Low | Sonos rooms show every listed book | rev 3: every book shows on the phone too (D16) |
| Low | Cap count; stop while reading | D2, D8 |
| Low | `orderBy`; token bound; `totalCount` | D2, D3, D4 |
| Low | Fixtures' ids; no item-level cover | §11, D4 |
| Low | "Bøker" collides; (i) label; the picker's count | "Fra Storytel"; `common.more_info`; D12 |
| Low | The entry page shows the stored value | D5 |
| Low | 401 churn | §15 |

## 17. Design QA of rev 3 (2026-12-14, on 95d10990e: 0H 5M 10L, all taken)

| # | Finding | Taken |
|---|---|---|
| M1 | The stream's CDN client must take `publicDownloads()`, or the emulator's fake CDN is refused | D20: the download's client with `publicOnly = StorytelEndpoints.publicDownloads()`; the new reader `ItemMediaSourceFactory.kt`; `SourceScanTest`'s reader map and `StorytelEndpoints.kt`'s comment; §11, §13 |
| M2 | `downloadPlan` skips held items, so the books being streamed never download | D24: the held skip excludes Storytel (no sink, no lock); held still never pruned; `DownloadPlanTest`/`StorytelDownloadTest`, row S9 |
| M3 | `itemPlayable`'s callers still pass `url != null` | D17: `itemPlayable(entry, item, ...)` computes it; `UiModel.kt` (:83-88, :145, :246) and `PlaybackService` (:1161, :1649) named; `UiModelTest` |
| M4 | The room's budget leaves the JWT 4 s; a slow bridge counts an outage; the JWT may expire mid-book | D22: `(6 s, now + 17 s)`; the prefetch also on the 15 s save tick; D21: a waiter's time running out is transient (one retry); row S8 (screen off, Doze) |
| M5 | A failure mid-book moves on, often to a later book with a copy | D18, D21: for Storytel the gate, network, 5xx/408/429 after retries and an unreachable JWT pause in place; only `no_audio` and a refused fresh URL move on; `PlayFailureTest`, row S5 mid-book, §9, §10 |
| L1 | `runBlocking` in `open`; concurrent mints | D20: `InterruptedIOException`; single-flight per cid; a test |
| L2 | The http spec must keep the sealed key for `LengthGuard` | D20; a test |
| L3 | The 60 s reuse unproven | D20: never past a URL's `expires`; the fake's `--single-use`, row S1 |
| L4 | A lost key on a partial copy while streaming | D19: `FLAG_IGNORE_CACHE_ON_ERROR` on the stream factory (nothing is written, so nothing plain); the sync's `dropLostBooks` removes the copy |
| L5 | "The next" in play order vs "after it" in reading order | D14: play order throughout (wrapping, newest-first honoured); tests for both orders |
| L6 | The server's cache-0 pins live in `tests/music.rs` and `music_storytel.rs` | §11, §13 |
| L7 | The import preview's words | `handlers/music_import.rs` :92-93 in §13; a `music_import::tests` case |
| L8 | The rollout gap for an older app's 0 | D24: accepted under no phone back-compat; `min_server` |
| L9 | A Storytel login in cooldown fails every tap | D17: dimmed from `Store.storytelState` (written by the sync), "Kan ikke spilles nå" |
| L10 | `ContractFilesTest` | No change |

## 18. As built (rev 5, branch `build-158`)

Built as designed, with these choices the note left open or the code asked for:
- **The account's and the JWT's failures carry words of their own** (`STORYTEL_ACCOUNT`, `STORYTEL_LOGIN` in
  `logic/PlayFailure.kt`): never an `item_errors` code, so the report's validator never sees them. `http_416` and
  `bad_media` on a stream count as the book's (move on), as `no_audio` and a fresh URL refused do. The mint's own
  `Failed(401)` (a fresh JWT refused too) is the account's, not the book's: paused, "Kan ikke spilles nå", no item error
  - so the CDN's 401 on a fresh URL (the book's) and the asset call's never share a code.
- **The kid's place waits at a start and at a natural advance too** (D18): `start` with its book unable to stream now,
  and an advance to such a book, pause there with "Ikke lastet ned" instead of moving to a later book with a copy (a
  book refused today, `no_audio`, is moved past). A step (next/previous) goes to the next book that can play, as for
  every source.
- **The stream's open is `openStream`**, a function free of Media3's types: the unit tests can't build an
  `android.net.Uri` (no Robolectric), so `StorytelStreamSourceTest` drives it with a fake CDN and a fake mint; the
  adapter's spec (position, length, key) and `getUri()` are pinned by a source check there.
- **The single-flight mint is a per-book `Mutex`**: a second open waits for the first, then reuses its URL (one mint);
  a failed mint is tried again by the next open.
- **`no_audio` within its day** is read when a queue is built (`Active.noAudio`, from `item_errors`) and added on the
  failure; the favourites tile's run picker reads the account's state only (the run's own queue skips the book).
- **The prefetch** runs at a Storytel queue's load (whatever the first book), at each move to a book without a copy and
  on the 15 s tick while a Storytel queue is loaded - `prefetchIfDue` asks only when the JWT is due.
- **The picker's top (i)**: "Enkeltbøker fra en serie kan ikke velges." (its old second half named "de første N
  bøkene", gone with D13) and the field's first sentence (`..._info_add`). A refused `books` value re-renders the
  entry page with the error on the field (`music.error.pick_books`, "Velg et av valgene.").
- **The import's preview** says "{n} bøker lastes ned" (`music.import.cache.books`), the entry page's book words in
  the preview's own phrase.
- **The fake's series list** answers the server's fixtures (series 4242, two pages) - one source of truth with the
  server's tests; `--single-use` makes a CDN token answer one request.


### The code QA of the build (server 0H 1M 5L + nits; music 0H 2M 4L + 4 nits), all fixed

Server:
- **M1** - the series reads have their own health scope, `storytel`/`series`: OK after a read whose pages all
  answered 200 (an empty or unreadable list too), Transient for a transport failure, a timeout or a 5xx/408/429. The
  login's scope is never touched by them. `SERIES_BUDGET` starts after `bearer()` returns, so our own login and the
  fetch gate's wait never count as Storytel's timeout.
- **L1** - a series listing is marked (`music_listings.parser` = `STORYTEL_SERIES_LIST`; Storytel's listings have no
  feed parser). Back on "Bare hjertede" with no hearted book left, a shelf read that finds no group lists nothing - the
  phones drop the books, as the (i) says. A shelf listing that loses its group still fails `not_on_shelf` and keeps.
- **L2** - one re-login per whole series read (`fetch_authed`'s `relogged`); a later 401 is `http_401`.
- **L3** - a "Fra Storytel" change is saved, but lists again at once only while Check now isn't blocked for the
  entry; otherwise at its next check.
- **L4** - `books` posted for a standalone book (or any non-series entry) is ignored, the stored value kept.
- **L5** - the tests assert the card's words for `series_gone`, `series_empty` and a 503, the `series` health row after
  a good and a failed read, and that a failed read leaves the login's row and scope as they were.
- Nits: a seen key is skipped before the cap; a capped read stops before the token check; **a short read** - uncapped,
  fewer raw items than `totalCount` - fails `bad_series` and keeps the last list (a partial list would prune books,
  copies and hearts); the fake answers 406 on another `Accept` and has `--store-claim` (its login JWT holds a `store`
  claim, its JSON opened with a space so it never starts like a real JWT); the "Bøker på telefonen" (i)'s streaming
  sentence shows on a series only.

Music app:
- **M1** - a sealed book's lost key is retried now (`MediaCache.noRetry` no longer names it): every Storytel play has an
  upstream, so the retry ignores the cache and streams. `onError`'s Storytel branch takes every failure on the
  phone's own player except a done copy's `bad_media`: a lost key keeps its bookkeeping (the copy uncounted, a sync)
  and pauses; a done copy that hit the gate offline pauses - never a move-on.
- **M2** - `Store.storytelState` is kept with its end (`recordStorytelState`; `none`/`refused` read `ok` past it,
  `storytelStateNow`), written by the sync, by a Storytel queue's load (`StorytelAccount.stateUntil()` off main) and
  by the stream's own mint (`storytelStateOf`: a URL is `ok`).
- **L1** - a wait on a book the login can't mint (the gate open) says "Kan ikke spilles nå" (`storytelWaitMessage`).
- **L2** - the JWT is prefetched (at a move, a load and the 15 s tick) only when the current or the next book has no
  copy; `start` asks once.
- **L3** - a favourites run moves on past a book that can't stream (the wait is an entry's own queue's).
- **L4** - the expiry parameter is read case-insensitively (CloudFront's `Expires=`).
- Nits: the burst's one NY is the first that can play; **the keep set never wraps past the series' end** (D14 as
  answered: from the bookmark onward - the finished books are not kept); a wait's message is said once (its load's
  own failure stays quiet); `StorytelStreamSource.close()` clears its uri.
