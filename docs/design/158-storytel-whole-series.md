# Design 158: Storytel - a whole series without the heart, and Storytel that streams

Status: design note, **revision 3**, 2026-12-14, branch `design-158b`, read against `main` 257ed95bc. Not built.
Revisions: 1 c712a5bdb; 2 daf3bcb2f (took the design QA of rev 1, §16; merged as a doc).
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
- **D14 - "N books" are kept from where the kid is.** `storytelKeepSet`: 0 none; -1 all; N - the bookmarked book and
  the books after it in reading order, N in all (books 1-N without a bookmark), plus the book after the bookmark
  (phase 1's rule, for N = 1). RSS's "newest N" has no meaning in a series, and with streaming "the first N" would pin
  books the kid finished while the one they're on streams. The PWA's words: "Ingen", "1 bok", "3 bøker", ..., "Alle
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
- **D17 - Playable = a copy, or a stream the gate allows.** `streamable(entry, item)` = `item.url != null ||
  entry.source == STORYTEL` (as `fetchable`) feeds `itemPlayable`'s `hasUrl`; so `playability` is LOCAL with a copy,
  STREAM when `streamAllowed(netCaps, streamMobileData)` (Wi-Fi, or mobile data with the streaming switch on, never
  roaming), else NEEDS_NETWORK. A Storytel book with a permanent `no_audio` item error and no copy is not playable
  until its day is up (as `newsListed` already reads it): the queue skips it instead of minting again on every pass.
- **D18 - "Never another book" offline.** `bookNotOnPhone` (and the cover-tap and stored-row waits) becomes "no copy
  and the stream gate shut": a place on such a book starts nothing and says "Ikke lastet ned - trenger Wi-Fi", never
  another book (26b §5.6's rule kept). With the gate open the book streams.
- **D19 - The stream reads the sealed copy, writes nothing.** `mediaItem`: the uri stays the source id
  `storytel:book:<cid>`, the custom cache key the sealed key, `ItemTag(cacheKey, publicOnly = true)` - `copyOnly` goes
  (Storytel was its only user; `itemRoute` sends a sealed key or a Storytel source id to the Storytel route as today).
  The route builds **`MediaCache.storytelStreamFactory`**: the sealed `CacheDataSource` read through `SealDataSource`
  (a partial or done copy's spans play from the phone), an upstream for the holes, and **no sink**. Writing the stream
  would make the player a second writer of a sealed book - the data key prepared at an open in the loader, racing the
  download job's `prepareSeal` - and design 117's "never one book under two keys" lives on one writer. A streamed book
  is fetched again when the keep set wants it; "Bøker på telefonen" is the copies. `StorageFactoriesTest` pins it by
  reflection (no sink on the stream factory, the seal reader on both).
- **D20 - The mint happens at each open.** The upstream is `StreamGate(StorytelStreamSource(http no-redirect))`:
  - `StorytelStreamSource.open(spec)` takes the cid from the `storytel:book:` uri, gets a URL and opens the CDN client
    (the download's: public, no redirects, the `LengthGuard`) with `spec`'s position and length - so a Range resume, a
    seek and a retry after a dropped connection each open with a valid URL;
  - the URL: one minted for the same cid less than 60 s ago is reused (a scrub's several opens cost one mint), held in
    memory only (`StreamUrls`, cid -> `Mint.Url` + elapsed time, dropped on a new Storytel generation, its `toString`
    redacted); else `StorytelAccount.mint(cid, 6 s, now + 10 s)` (the room's budget). A reused URL answered 401, 403 or
    410 at open is dropped and one fresh mint is tried in the same open; a fresh URL refused is the CDN's
    `http_<status>`;
  - `getUri()` returns the source id, never the minted URL (no token in an error, a log or Media3's `exo_redir`, which
    `CacheDataSource` writes only through a sink anyway [media3]);
  - the gate sits outside it: a shut gate mints nothing. The mint blocks the loader thread (allowed; Media3's loader
    interrupts it on a cancel [media3], and the asset call is `runInterruptible`).
  - **Mid-book expiry**: a URL is used only for the open it was minted (or reused) for; a CDN connection that drops,
    times out or is cut when its token runs out is a load error, Media3 retries the load from where it was with a new
    open [media3], and that open mints. Position, bookmark and the queue are untouched.
- **D21 - Mint failures at play.** `StorytelStreamSource` throws `StorytelStreamException(mint)` (an IOException):
  - `NoAudio` -> item error `no_audio` (recorded: `recordsItemError` gains Storytel), "Kan ikke spilles nå", the
    shared move-on to the next playable book (`onError`); the policy doesn't retry it;
  - `Failed(status)` / `Unreachable` -> `http_<status>` / `network`, Media3's retries first (each a new mint), then the
    same move-on; "Trenger internett" for an unreachable name as today;
  - `NotConfigured`, `Refused`, `LoginFailed` (the account, not the book) -> no item error, no retry, no move-on: paused
    at its place with "Trenger internett" for `LoginFailed` (the launcher or the server not reached) and "Kan ikke
    spilles nå" for the others; the report's `storytel` already says why.
  `SourceChangedPolicy` gains the fatal cases (`NoAudio`, the account's, a fresh URL refused); `MediaCache.errorCode`
  maps the exception through `mintItemError`.
- **D22 - The JWT is warm before a tap.** `StorytelAccount.prefetchIfDue()` (design 58 §5.1: an ask only when the kept
  JWT has less than `min(10 min, life / 3)` left) is called off main when a Storytel queue loads on the phone and at
  each move to a Storytel book without a copy - as the room does. **Latency at a tap**: with a kept JWT, the asset call
  (one request, ~0.5 s [assumed]) then the CDN's first bytes; without one, the bridge's ask first (the launcher asks the
  server, up to 10 s). Media3 shows buffering meanwhile. The next book's open happens near the end of the current one
  (the playlist's preparation of the next item [media3]), so an advance rarely waits.
- **D23 - Offline and the network.** No network or a shut gate: no mint (D18 says what the kid sees). The network up
  but the server unreachable: the JWT ask fails -> `LoginFailed` -> paused, "Trenger internett" (D21). A copy always
  plays, as today. `WAKE_MODE_NETWORK` while a book streams, `LOCAL` from its copy (today's rule by `hasCopy`).
- **D24 - Downloads and the keep set** (D14): unchanged machinery; `storytelKeepSet` from the kid's place; the parser
  no longer reads a Storytel 0 as -1 (no compatibility needed on the phones; the server never sends a vibb 0 after
  0193). The music RC names this server release (`min_server`), so a 0 always means none.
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
- **A book Storytel refuses** shows and fails at play, "Kan ikke spilles nå", and the next book plays (D21).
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
5. Later: a book Storytel releases in the series shows up without a heart.

## 11. Tests, phone rows

**Server (lean)**: fixtures in the v21 shape, fake titles and ids, series `4242` (the shelf fixture's, book `555`):
two pages (10 + 4, `totalCount` 14), item ids distinct from the format's, `bookId` and `deepLink`; one unreleased, one
purchase-only, one ebook-only, one locked, one id on both pages, one duration with hours.
- `storytel::tests`: `normalize_series_page_keeps_playable_audiobooks`; `series_reads_every_page` (joined, deduped,
  no `Authorization` with the claim and `store` in the URL, the bearer without it with one 401 re-login, the 300-book
  stop, a repeated or 257-character token `bad_series`, a differing total still lists);
  `the_store_claim_is_read_strictly` (and `LoginFacts.store`).
- `tests::music_storytel`: `a_whole_series_entry_lists_storytels_series` (no shelf read, `555` keeps its row; 404,
  empty, a page-2 503 each keep the list and leave the login row's `login_error` untouched);
  `switching_books_relists_at_once` (stored, `requested_at`, no check-request row, `assert_lands` `#settings`, back to
  shelf, a book stays `shelf`, `books=other` 400, a phone's library read still answers);
  `the_picker_defaults_to_hearted` (`shelf` selected, `series` stored when posted, `shelf` without the field, `cache`
  3); `storytel_takes_rsss_offline_choices` (0 and 3 saved on the page and the card, 0 sent as 0 in the library, an old
  vibb 0 in the import is -1).
- The migration: `migrations_from_73_in_order`'s row; a Storytel row with cache 0 and an RSS row with cache 0 before
  0193 read -1 and 0 after (the migration test's own database); a row without the column reads `'shelf'`.
- The existing suites cover words, the form and the scroll rule; the existing shelf tests run unchanged.

**Music app (unit)**:
- `StorytelTest`: `storytelKeepSet` from the bookmark (N = 1, 3, all, none, no bookmark, a bookmark not listed); the
  waits (`bookNotOnPhone`) with the gate open and shut.
- `RendererRulesTest`: a Storytel book without a copy is STREAM with the gate open, NEEDS_NETWORK shut, not playable
  with a `no_audio` error; `recordsItemError` for Storytel.
- `SnapshotTest`: every listed Storytel book visible on both renderers.
- `StorytelStreamSourceTest` (against `TinyHttp` and a fake mint): a mint per open; a reuse inside 60 s; a reused URL's
  403 -> one fresh mint in the same open; a fresh URL's 403 -> `http_403`; each `Mint` failure -> its exception and
  code; `getUri()` the source id; a Range open keeps the position; an interrupt ends a blocked mint.
- `StorageFactoriesTest`: the stream factory has no sink and reads through `SealDataSource`; the download factory
  unchanged. `ItemMediaSourceFactoryTest`/`itemRoute`: a Storytel book routes to the stream factory.
- `LibraryTest`: a Storytel cache of 0 parses as 0. `SourceScanTest`: `StreamUrls` redacted, no new `Authorization`.
- `PlayFailureTest`: the account's failures pause without an item error; `no_audio` moves on.

**Emulator rows** (Android 14 and 16 only; the owner's OK first; the fake Storytel with `--books`; jelly36 for
screenshots):
- **S1 - stream**: "Ingen" on the phone, tap a book on Wi-Fi: plays from the fake's CDN (its log: one mint, then the
  `Range` opens of seeks each with their own `FAKE-SIG-n` - or the same one within 60 s); the position is saved; no new
  cache resource for the book's key.
- **S2 - expiry and drops**: `--token-ttl 20 --drop-at 40`: the stream goes past 40 % with a new mint and a `Range`
  open; minutes of play past the token's life; no message to the kid.
- **S3 - a copy first**: a book half-downloaded (`--drop-at`, the job stopped) then played: the first half from the
  sealed copy (no CDN request for it), the rest streamed; the job later finishes the copy.
- **S4 - refused**: `--locked <cid>`: "Kan ikke spilles nå", the next book plays; the report's item error `no_audio`;
  a second tap the same day doesn't mint.
- **S5 - gates**: Wi-Fi off and the emulator on cellular, streaming switch off: "Ikke lastet ned - trenger Wi-Fi", the
  place unmoved; switch on: it streams.
- **S6 - the JWT down**: `--jwt-down` with no kept JWT: paused at its place, "Trenger internett", no item error; the
  fake back: a tap plays.
- **S7 - Nytt** (with Q2's rule if taken): a shelf entry switched to the whole series in the fake: the tray gains one
  item (rule) or every new book (no rule).

## 12. Questions to the owner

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
out); `src/music_sweep.rs` (§4, `request_relist`); `src/music.rs` (the library's cache, the error texts);
`src/music_import.rs` (vibb's 0 -> -1 there); `src/handlers/music.rs` (entry page, `save_entry`, `save_offline`, the
picker, `add_storytel`, the card's note, `storytel_session`, `storytel_caches` -> the shared choices with book words);
`templates/music_entry.html`, `templates/music_storytel.html`; `src/i18n/{en,nb}.json`; `src/tests/music_spotify.rs`;
`testdata/storytel/series_page1.json`, `series_page2.json`.

**Music app (M)**: `media/StorytelStreamSource.kt` (new: the source, `StreamUrls`, the exception);
`media/MediaCache.kt` (`storytelStreamFactory`, `errorCode`, `SourceChangedPolicy`); `media/ItemMediaSourceFactory.kt`
(`copyOnly` out, the route's factory); `data/Snapshot.kt` (D16); `playback/RendererRules.kt` (`streamable`,
`recordsItemError`); `playback/PlaybackService.kt` (`mediaItem`, `playable`'s `no_audio`, the waits, `onError`'s
account case, the prefetch); `logic/Storytel.kt` (`storytelKeepSet`, `bookNotOnPhone`); `logic/PlayFailure.kt`;
`model/Library.kt` (the 0 rule out); with Q2 `logic/NewItems.kt`; their tests. Docs: `music/CLAUDE.md` and
`docs/notes/music/storytel.md` ("Storytel is download-only" becomes "the copy first, else a stream"; the stream
factory; the mint at open), `docs/testing/emulator.md` (S1-S7).

**Fake Storytel (S)**: `scripts/fake-storytel.py` - `GET /explore/lists/series/<id>` (no `Authorization` needed; one
given must be the current JWT; the two fixture pages, else 404), the docstring, the selftest; the CDN already answers
`Range` and `--token-ttl`/`--drop-at`.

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
