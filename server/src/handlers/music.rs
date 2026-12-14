//! The parent's music pages (design 21 §1.2, design 31 §3.4): the Music tab `/music` (the library,
//! Add, On phones) and its sub-pages `/music/settings` (new episodes, Storytel, the music app's
//! catalog row, files no entry uses), `/music/categories`, `/music/import`, `/music/storytel` (the
//! shelf) and `/music/entries/{id}` (an entry's cover, episodes, settings, own files, phones), and
//! a phone's Device › Music parts and saves (`/devices/{id}/music`, design 31 step 7: the app,
//! the library's switches, mobile data, the storage limit, the volume cap, Storytel, Sonos, what
//! the phone reports; the page itself is `device_pages::view_music`).
//!
//! No form makes the page jump to the top (design 31 §5.1, server/CLAUDE.md): every save
//! redirects to the page its form is on, at its row or group (`#entry-<id>`, `#category-<id>`,
//! `#storytel`, `#music-entry-<id>`, `#music-settings`, `#sweep`, ...) - without JS the answer
//! lands on the form, with JS `scroll-restore.js` keeps the place; a refused one (400) shows the page again
//! with the values as entered and the error by the field, which is `autofocus`ed. Every change
//! nudges the phones it reaches (SSE) and is in the security log (`music_*`,
//! `storytel_login_saved/cleared`).

use std::collections::{HashMap, HashSet};
use std::net::SocketAddr;
use std::path::{Path as FsPath, PathBuf};

use askama::Template;
use axum::extract::multipart::Field;
use axum::extract::{ConnectInfo, Multipart, Path, State};
use axum::http::{StatusCode, header};
use axum::response::{Html, IntoResponse, Redirect, Response};
use axum::{Extension, Form};
use chrono::{DateTime, Utc};
use sha2::{Digest, Sha256};
use tokio::io::AsyncWriteExt;

use crate::AppState;
use crate::handlers::device_pages::{Note, Row};
use crate::i18n::{Lang, Words};
use crate::models::{DevicePolicy, DeviceStatus, InstalledApp};
use crate::music::{
    self, CACHE_CHOICES, MAX_CATEGORY_NAME_CHARS, MAX_ENTRIES, MAX_FILE_BYTES, MAX_FILES_PER_ENTRY,
    MAX_LIBRARY_BYTES, MAX_NAME_CHARS, MIN_FREE_BYTES, MusicCategory, MusicEntry, MusicFile,
    ORDERS, STORAGE_LIMITS, VOLUME_CAPS,
};
use crate::photos::{self, MUSIC_COVERS, Shape};
use crate::security::{self, CurrentAdmin};

type FormMap = HashMap<String, String>;

pub(super) fn server_error(lang: Lang, err: impl std::fmt::Display, what: &str) -> Response {
    tracing::error!(%err, "{what}");
    crate::i18n::error(
        lang,
        StatusCode::INTERNAL_SERVER_ERROR,
        "error.music_failed",
    )
}

fn field(form: &FormMap, key: &str) -> String {
    form.get(key).cloned().unwrap_or_default()
}

pub(super) fn nudge(state: &AppState, devices: &[i64]) {
    for device in devices {
        let _ = state.command_notify.send(*device);
    }
}

pub(super) async fn log_event(
    state: &AppState,
    admin: &crate::models::AdminUser,
    kind: &str,
    detail: security::Detail,
) {
    security::record_security_event(&state.db, kind, Some(&admin.username), None, Some(detail))
        .await;
}

/// A log line's facts: an entry's or a category's id (`entry 12`), as `device {id}` is a fact.
fn facts(text: impl AsRef<str>) -> security::Detail {
    security::Detail::facts(text)
}

/// "on"/"off" as a word of the log's (`security.detail.on`/`.off`, `Detail::word`).
fn on_off_key(on: bool) -> &'static str {
    if on {
        "security.detail.on"
    } else {
        "security.detail.off"
    }
}

/// A random file-name part (never anything the browser sent).
fn random_name() -> String {
    security::generate_device_token()[..32].to_string()
}

// ------------------------------------------------------------------------------------------------
// The music app's catalog row
// ------------------------------------------------------------------------------------------------

/// The music app's catalog row: by package (migration 0049 names it) or by its `music-v` prefix.
pub(crate) async fn music_app_row(
    db: &sqlx::SqlitePool,
) -> Result<Option<crate::models::TrackedApp>, sqlx::Error> {
    sqlx::query_as(
        "SELECT * FROM tracked_apps WHERE package_name IN ('me.vibb.music', 'me.vibb.music.debug') \
         OR release_tag_prefix = ? ORDER BY id LIMIT 1",
    )
    .bind(crate::config::MUSIC_RELEASE_TAG_PREFIX)
    .fetch_optional(db)
    .await
}

/// `POST /music/catalog-row`: adds the music app to the Apps catalog when it isn't there (a server
/// whose launcher row 0049 didn't recognise): the configured release repo, `music-v*` releases,
/// `vibb-music.apk`, stable only, "Musikk" on the phones.
pub async fn add_catalog_row(
    State(state): State<AppState>,
    lang: Lang,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
) -> Response {
    match music_app_row(&state.db).await {
        Ok(Some(_)) => return Redirect::to("/music/settings#app").into_response(),
        Ok(None) => {}
        Err(err) => return server_error(lang, err, "music app row lookup failed"),
    }
    let inserted = sqlx::query(
        "INSERT INTO tracked_apps (name, package_name, source_type, github_repo, asset_pattern, \
         include_prereleases, release_tag_prefix, display_label, display_icon, display_color) \
         VALUES ('Vibb Musikk', 'me.vibb.music', 'github', ?, '^vibb-music\\.apk$', 0, ?, \
         'Musikk', 'music_note', 'peach')",
    )
    .bind(&state.config.server_release_repo)
    .bind(crate::config::MUSIC_RELEASE_TAG_PREFIX)
    .execute(&state.db)
    .await;
    if let Err(err) = inserted {
        return server_error(lang, err, "couldn't add the music app to the catalog");
    }
    log_event(
        &state,
        &admin,
        "music_app_catalog_added",
        security::Detail::words(
            "security.detail.music.app_from",
            &[("repo", &state.config.server_release_repo)],
        ),
    )
    .await;
    Redirect::to("/music/settings#app").into_response()
}

// ------------------------------------------------------------------------------------------------
// /music and its sub-pages (design 31 §3.4): the tab (library, Add, On phones), Settings,
// Categories and Import from Vibb
// ------------------------------------------------------------------------------------------------

/// One row of the library on `/music`.
pub struct EntryRow {
    pub id: i64,
    pub name: String,
    /// "NRK series · 98 episodes · 2 phones".
    pub sub: String,
    pub category_color: String,
    pub category_icon: String,
    /// Own files missing on this server.
    pub missing: i64,
    pub cover: Option<String>,
    pub first: bool,
    pub last: bool,
    /// What the sweep knows (NRK, RSS and Storytel entries, design 21b §3).
    pub sweep: Option<SweepCard>,
}

/// An NRK/RSS/Storytel entry's sweep part (design 21b §3).
pub struct SweepCard {
    /// The source's own title, when it differs from the entry's name.
    pub source_title: Option<String>,
    /// A feed on the home network or tailnet.
    pub lan: bool,
    /// "98 episodes", "4 books": the library row's count.
    pub count: Option<String>,
    /// "42 episodes · 31 with episode art · newest: <title> · 9 Oct".
    pub episodes: Option<String>,
    /// "first 100 episodes (the series has more)", "list cut to the newest 812 (size limit)".
    pub notes: Vec<String>,
    /// A Spotify show listed as an audiobook's chapters: the entry page's orange line (design 113).
    pub audiobook: bool,
    pub status: StatusBlock,
    /// Check now isn't allowed before this ("14:20").
    pub check_after: Option<String>,
    /// The offline select (never for Spotify: it streams, design 26c §3.2).
    pub offline: bool,
    pub cache: i64,
    pub caches: Vec<(i64, String)>,
    /// A Spotify entry's link back to Spotify (`https://open.spotify.com/<kind>/<id>`, the
    /// Developer Policy's link-back, design 26c §3.6, §7.3).
    pub spotify_link: Option<String>,
}

/// The entry's status (`.music-status`, swapped in place by `static/music-cards.js` while
/// `busy`).
#[derive(Clone)]
pub struct StatusBlock {
    pub entry_id: i64,
    pub text: String,
    /// "ok", "busy" or "error".
    pub tone: &'static str,
    pub busy: bool,
}

/// A phone row on the Music tab ("Anna · 6 of 9") and on an entry's page (with what the phone
/// reported about the entry).
pub struct PhoneRow {
    pub id: i64,
    pub name: String,
    pub initial: String,
    pub avatar: &'static str,
    pub photo: Option<String>,
    /// "6 of 9" on the tab; the phone's line on an entry's page.
    pub value: String,
    pub href: String,
}

impl PhoneRow {
    /// `entry`: the row links to that entry's switch on the phone's page (from an entry's page).
    fn new(device: &crate::models::Device, value: String, entry: Option<i64>) -> Self {
        PhoneRow {
            id: device.id,
            name: device.name.clone(),
            initial: crate::handlers::devices::initial(&device.name),
            avatar: crate::handlers::devices::avatar_class(device),
            photo: crate::handlers::devices::avatar_photo(device),
            value,
            href: phone_music_href(device.id, entry),
        }
    }
}

/// Where a phone's music is set: Device › Music (design 31 step 7), at an entry's switch when one
/// is named.
fn phone_music_href(device_id: i64, entry: Option<i64>) -> String {
    match entry {
        Some(entry) => format!("/devices/{device_id}/music#music-entry-{entry}"),
        None => format!("/devices/{device_id}/music"),
    }
}

pub struct CategoryView {
    pub id: i64,
    pub name: String,
    pub icon: String,
    pub color: String,
    pub tile: String,
    pub entries: i64,
    pub first: bool,
    pub last: bool,
    /// The editor is open: asked for (`?open=`) or refused.
    pub open: bool,
    pub error: Option<String>,
    pub error_field: &'static str,
}

/// The values of the "Podcast or NRK link" form.
#[derive(Default)]
pub struct AddForm {
    pub link: String,
    pub category: String,
    pub error: Option<String>,
}

/// "Upload your own files" (a new entry for uploads).
#[derive(Default)]
pub struct OwnForm {
    pub name: String,
    pub category: String,
    pub error: Option<String>,
}

/// "New category".
pub struct NewCategoryForm {
    pub name: String,
    pub icon: String,
    pub color: String,
    pub error: Option<String>,
    pub error_field: &'static str,
}

impl Default for NewCategoryForm {
    fn default() -> Self {
        NewCategoryForm {
            name: String::new(),
            icon: "music_note".to_string(),
            color: "sky".to_string(),
            error: None,
            error_field: "",
        }
    }
}

pub struct StorytelCard {
    /// The server has a usable key (else the form is disabled).
    pub key_available: bool,
    /// "9 Oct 2026" when a login is stored.
    pub saved_on: Option<String>,
    /// A login is stored but sealed with another key: enter it again.
    pub stale: bool,
    pub phones: i64,
    pub error: Option<String>,
    /// How the last save went (a session flash): "Saved - Storytel shows 4 series and books".
    pub notice: Option<String>,
    /// What went wrong with the login (design 26b §2.3; nothing while it is fine, design 113),
    /// the retry rule behind its ⓘ, and whether it is bad news.
    pub status: Option<String>,
    pub status_detail: Option<String>,
    pub status_error: bool,
    /// The last login's facts under the ⓘ while a login is stored (design 58 §2.7): from the
    /// account's memory, never a column.
    pub session: Option<String>,
}

pub struct CatalogCard {
    pub id: i64,
    pub name: String,
    pub release: Option<String>,
    pub phones: i64,
}

/// `/music`, the tab (design 31 §3.4).
#[derive(Template)]
#[template(path = "music.html")]
struct MusicTemplate {
    lang: Lang,
    title: String,
    entries: Vec<EntryRow>,
    entry_count: i64,
    max_entries: i64,
    /// `?edit=1`: the rows show ↑ ↓ instead of Check now and Offline.
    edit: bool,
    category_options: Vec<(i64, String)>,
    category_count: usize,
    add: AddForm,
    own: OwnForm,
    /// The From Storytel row's value (a key): "Signed in" or "No login".
    storytel_value: &'static str,
    /// The "From Spotify ›" row's value (design 31 §3.4's Add rows, design 26c step 2b): "Signed
    /// in" (an account that can read), "No login", or "No app" - a key.
    spotify_state: &'static str,
    phones: Vec<PhoneRow>,
    bell: crate::parent_events::Bell,
}
crate::i18n::words!(MusicTemplate);

/// `/music/settings`: new episodes, Storytel, Spotify (design 47), the music app, files no entry
/// uses.
#[derive(Template)]
#[template(path = "music_settings.html")]
struct MusicSettingsTemplate {
    lang: Lang,
    title: String,
    storytel: StorytelCard,
    /// Storytel on each phone (design 47 §1.7): `(id, name, on)`, every phone.
    storytel_switches: Vec<(i64, String, bool)>,
    /// The "On phones" row is open (`?storytel=phones`, after one of its switches saved).
    storytel_phones_open: bool,
    spotify: super::music_spotify::SpotifySetup,
    catalog: Option<CatalogCard>,
    /// Own files on disk no entry names (qa-21-step1-code #7): how many and how big.
    orphans: Option<(usize, String)>,
    /// The sweep setting (design 21b §3): the hours and every choice.
    sweep_hours: i64,
    /// Each choice and its words ("Every 6 hours").
    sweep_choices: Vec<(i64, String)>,
}
crate::i18n::words!(MusicSettingsTemplate);

/// `/music/categories`.
#[derive(Template)]
#[template(path = "music_categories.html")]
struct MusicCategoriesTemplate {
    lang: Lang,
    title: String,
    categories: Vec<CategoryView>,
    /// Each icon and the key of its name.
    icons: Vec<(&'static str, &'static str)>,
    /// Each colour, its tile colour and the key of its name.
    colors: Vec<(&'static str, &'static str, &'static str)>,
    new_category: NewCategoryForm,
}
crate::i18n::words!(MusicCategoriesTemplate);

/// `/music/import` (design 21a).
#[derive(Template)]
#[template(path = "music_import.html")]
struct MusicImportTemplate {
    lang: Lang,
    title: String,
    category_options: Vec<(i64, String)>,
    import: super::music_import::ImportCard,
}
crate::i18n::words!(MusicImportTemplate);

/// A refused category save: its id, the values and the error.
type RefusedCategory = (i64, String, String, String, String, &'static str);

fn tile_of(color: &str) -> String {
    music::color_hex(color).unwrap_or("#5C6370").to_string()
}

/// The key of a category icon's name (`music_icons::ICONS`; `every_music_icon_is_worded`).
fn icon_word(key: &str) -> &'static str {
    match key {
        "music_note" => "music.icon.music_note",
        "star" => "music.icon.star",
        "menu_book" => "music.icon.menu_book",
        "mic" => "music.icon.mic",
        "auto_stories" => "music.icon.auto_stories",
        "bedtime" => "music.icon.bedtime",
        "headphones" => "music.icon.headphones",
        "radio" => "music.icon.radio",
        "piano" => "music.icon.piano",
        "pets" => "music.icon.pets",
        "favorite" => "music.icon.favorite",
        "rocket_launch" => "music.icon.rocket_launch",
        _ => "music.icon.music_note",
    }
}

/// The key of a category colour's name (`music_icons::COLORS`).
fn color_word(key: &str) -> &'static str {
    match key {
        "rose" => "music.color.rose",
        "gold" => "music.color.gold",
        "terracotta" => "music.color.terracotta",
        "teal" => "music.color.teal",
        "indigo" => "music.color.indigo",
        "purple" => "music.color.purple",
        "green" => "music.color.green",
        _ => "music.color.sky",
    }
}

/// "9 Oct 2026" (nb "9. okt. 2026"), the local date with its year.
fn date_with_year(zone: &crate::display_time::Zone, time: DateTime<Utc>) -> String {
    let day = zone.local(time).date_naive();
    crate::i18n::t_params(
        zone.lang(),
        "time.date_year",
        &[
            ("day", &chrono::Datelike::day(&day).to_string()),
            ("month", &zone.month_name(day)),
            ("year", &chrono::Datelike::year(&day).to_string()),
        ],
    )
}

/// The sweep setting's choice: "Every 1 hour", "Every 6 hours" (nb "Hver time", "Hver 6. time").
fn every_hours(lang: Lang, hours: i64) -> String {
    if hours == 1 {
        crate::i18n::t(lang, "music.settings.every_hour").to_string()
    } else {
        crate::i18n::t_params(
            lang,
            "music.settings.every_hours",
            &[("hours", &hours.to_string())],
        )
    }
}

/// An offline choice's words: "None", "5", "All", and a value from a Vibb import "7 (from Vibb)".
fn cache_label(lang: Lang, cache: i64) -> String {
    match cache {
        0 => crate::i18n::t(lang, "music.cache.none").to_string(),
        -1 => crate::i18n::t(lang, "music.cache.all").to_string(),
        n => n.to_string(),
    }
}

/// The offline select of an NRK/RSS entry: every choice, plus the entry's own value when it is none
/// of them (an import keeps the Vibb box's, design 21a).
fn cache_choices(lang: Lang, stored: i64) -> Vec<(i64, String)> {
    let mut caches: Vec<(i64, String)> = CACHE_CHOICES
        .iter()
        .map(|value| (*value, cache_label(lang, *value)))
        .collect();
    if !music::valid_cache(stored) {
        caches.push((
            stored,
            crate::i18n::t_params(lang, "music.cache.from_vibb", &[("n", &stored.to_string())]),
        ));
    }
    caches
}

fn html(
    lang: Lang,
    status: StatusCode,
    page: Result<impl Template, sqlx::Error>,
    what: &str,
) -> Response {
    match page {
        Ok(page) => (status, Html(page.render().unwrap())).into_response(),
        Err(err) => server_error(lang, err, what),
    }
}

/// `GET /music[?edit=1]`: the tab.
pub async fn show(
    State(state): State<AppState>,
    lang: Lang,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    axum::extract::Query(query): axum::extract::Query<HashMap<String, String>>,
) -> Response {
    let edit = query.get("edit").is_some_and(|v| v == "1");
    render_music(
        &state,
        admin.id,
        StatusCode::OK,
        edit,
        AddForm::default(),
        OwnForm::default(),
        lang,
    )
    .await
}

async fn render_music(
    state: &AppState,
    admin_id: i64,
    status: StatusCode,
    edit: bool,
    add: AddForm,
    own: OwnForm,
    lang: Lang,
) -> Response {
    let page = music_page(state, admin_id, edit, add, own, lang).await;
    html(lang, status, page, "couldn't load the music page")
}

async fn music_page(
    state: &AppState,
    admin_id: i64,
    edit: bool,
    add: AddForm,
    own: OwnForm,
    lang: Lang,
) -> Result<MusicTemplate, sqlx::Error> {
    let categories: Vec<MusicCategory> =
        sqlx::query_as("SELECT * FROM music_categories ORDER BY sort, id")
            .fetch_all(&state.db)
            .await?;
    let entries: Vec<MusicEntry> = sqlx::query_as(
        "SELECT id, name, category_id, source, target, key, play_order, cache, resume, \
         cover_hash, sort FROM music_entries ORDER BY sort, id",
    )
    .fetch_all(&state.db)
    .await?;
    let files: HashMap<i64, (i64, i64)> = sqlx::query_as::<_, (i64, i64, i64)>(
        "SELECT entry_id, COUNT(*), SUM(missing) FROM music_files GROUP BY entry_id",
    )
    .fetch_all(&state.db)
    .await?
    .into_iter()
    .map(|(entry, count, missing)| (entry, (count, missing)))
    .collect();

    let category_of = |id: i64| categories.iter().find(|c| c.id == id);
    let count = entries.len();
    let view = SweepView::load(state, state.music_sweep.now(), lang).await?;
    let entry_rows = entries
        .iter()
        .enumerate()
        .map(|(index, e)| {
            let category = category_of(e.category_id);
            let (file_count, missing) = files.get(&e.id).copied().unwrap_or((0, 0));
            let sweep = view.card(e);
            let phones = view.phone_count(e);
            let kind = music::kind_key(&e.source, e.target.as_deref());
            let mut sub = vec![crate::i18n::t(lang, kind).to_string()];
            match &sweep {
                // "Storytel book" already says it is one book.
                Some(_) if kind == "music.kind.storytel_book" => {}
                Some(card) => sub.extend(card.count.clone()),
                None => sub.push(crate::i18n::t_count(
                    lang,
                    "music.tab.files",
                    file_count,
                    &[],
                )),
            }
            sub.push(match phones {
                0 => crate::i18n::t(lang, "music.tab.no_phones").to_string(),
                n => crate::i18n::t_count(lang, "music.tab.phones", n, &[]),
            });
            if sweep.as_ref().is_some_and(|s| s.lan) {
                sub.push(crate::i18n::t(lang, "music.tab.home_network").to_string());
            }
            EntryRow {
                id: e.id,
                name: e.name.clone(),
                sub: sub.join(" · "),
                category_color: tile_of(category.map_or("", |c| c.color.as_str())),
                category_icon: category
                    .map(|c| c.icon.clone())
                    .filter(|i| music::icon_known(i))
                    .unwrap_or_else(|| "music_note".to_string()),
                missing,
                // The parent's cover, else the source's (design 21b §3), else the category tile.
                cover: e.cover_hash.clone().or_else(|| view.source_cover(e.id)),
                first: index == 0,
                last: index + 1 == count,
                sweep,
            }
        })
        .collect();

    // "Anna · 6 of 9": the entries each phone has ticked.
    let devices: Vec<crate::models::Device> =
        sqlx::query_as("SELECT * FROM devices ORDER BY name, id")
            .fetch_all(&state.db)
            .await?;
    let ticks: HashMap<i64, i64> = sqlx::query_as::<_, (i64, i64)>(
        "SELECT device_id, COUNT(*) FROM device_music_entries GROUP BY device_id",
    )
    .fetch_all(&state.db)
    .await?
    .into_iter()
    .collect();
    let phones = devices
        .iter()
        .map(|d| {
            let ticked = ticks.get(&d.id).copied().unwrap_or(0);
            PhoneRow::new(
                d,
                crate::i18n::t_params(
                    lang,
                    "music.tab.phone_ticked",
                    &[
                        ("ticked", &ticked.to_string()),
                        ("count", &count.to_string()),
                    ],
                ),
                None,
            )
        })
        .collect();

    let (stored, fingerprint): (bool, Option<String>) = sqlx::query_as(
        "SELECT ciphertext IS NOT NULL, key_fingerprint FROM music_storytel WHERE id = 1",
    )
    .fetch_one(&state.db)
    .await?;
    let signed_in = stored && login_opens(state, fingerprint.as_deref());

    Ok(MusicTemplate {
        lang,
        title: crate::i18n::t(lang, "nav.music").to_string(),
        entries: entry_rows,
        entry_count: count as i64,
        max_entries: MAX_ENTRIES,
        edit,
        category_options: categories.iter().map(|c| (c.id, c.name.clone())).collect(),
        category_count: categories.len(),
        add,
        own,
        storytel_value: if signed_in {
            "music.tab.signed_in"
        } else {
            "music.tab.no_login"
        },
        spotify_state: if !view.spotify_configured {
            "music.tab.no_app"
        } else if crate::spotify::accounts(&state.db)
            .await?
            .iter()
            .any(|row| row.needs_login == 0)
        {
            "music.tab.signed_in"
        } else {
            "music.tab.no_login"
        },
        phones,
        bell: crate::parent_events::Bell::load(&state.db, admin_id).await,
    })
}

/// Whether a stored Storytel login, sealed under the key `fingerprint`, opens with this server's
/// key: the tab's "Signed in" and Settings' "Enter the login again" both ask this.
fn login_opens(state: &AppState, fingerprint: Option<&str>) -> bool {
    state
        .music_key
        .as_ref()
        .is_some_and(|key| fingerprint == Some(key.fingerprint.as_str()))
}

/// `GET /music/settings[?login=<outcome>|saved=N|cleared=1|removed=1|storytel=phones]`; shows
/// (once) how the last Storytel save went (a session flash). The Spotify group's notices come by
/// the query (design 47 §1.2); nothing else on the page reads those keys.
pub async fn show_settings(
    State(state): State<AppState>,
    lang: Lang,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    headers: axum::http::HeaderMap,
    session: tower_sessions::Session,
    axum::extract::Query(query): axum::extract::Query<HashMap<String, String>>,
) -> Response {
    let notice: Option<String> = session.remove(STORYTEL_NOTICE_FLASH).await.ok().flatten();
    render_settings(
        &state,
        &headers,
        state.net.is_trusted(peer.ip()),
        StatusCode::OK,
        (None, notice),
        super::music_spotify::Entered::query(query),
        lang,
    )
    .await
}

/// The settings page as it is, without a session (the tests call it with another state).
#[cfg(test)]
pub(crate) async fn render_settings_plain(state: &AppState) -> Response {
    render_settings(
        state,
        &axum::http::HeaderMap::new(),
        false,
        StatusCode::OK,
        (None, None),
        Default::default(),
        Lang::En,
    )
    .await
}

/// Music › Settings with `status`: the Storytel card's error and notice, the Spotify group's
/// state (a refusal's values, or the page's query; the request's headers and the peer's trust
/// feed the redirect URI it suggests). It carries the Spotify page's CSP: the login form's 303
/// goes to Spotify's accounts service, and a browser checks `form-action` on it (design 47 §1.2).
pub(crate) async fn render_settings(
    state: &AppState,
    headers: &axum::http::HeaderMap,
    peer_trusted: bool,
    status: StatusCode,
    (storytel_error, storytel_notice): (Option<String>, Option<String>),
    spotify: super::music_spotify::Entered,
    lang: Lang,
) -> Response {
    // The page's query rides in the Spotify state: `?storytel=phones` opens Storytel's row.
    let open = spotify.query_value("storytel") == Some("phones");
    let page = async {
        let spotify =
            super::music_spotify::setup_view(state, headers, peer_trusted, spotify, lang).await?;
        settings_page(state, storytel_error, storytel_notice, open, spotify, lang).await
    }
    .await;
    let mut response = html(lang, status, page, "couldn't load the music settings");
    match axum::http::HeaderValue::from_str(&super::music_spotify::page_csp(state)) {
        Ok(csp) => {
            response
                .headers_mut()
                .insert(axum::http::header::CONTENT_SECURITY_POLICY, csp);
        }
        Err(err) => tracing::error!(%err, "music settings: the page's CSP isn't a header value"),
    }
    response
}

async fn settings_page(
    state: &AppState,
    storytel_error: Option<String>,
    storytel_notice: Option<String>,
    storytel_phones_open: bool,
    spotify: super::music_spotify::SpotifySetup,
    lang: Lang,
) -> Result<MusicSettingsTemplate, sqlx::Error> {
    type StoredRow = (
        Option<Vec<u8>>,
        Option<String>,
        Option<String>,
        i64,
        Option<String>,
        Option<i64>,
        Option<String>,
        Option<String>,
        Option<String>,
    );
    let stored: StoredRow = sqlx::query_as(
        "SELECT ciphertext, key_fingerprint, saved_at, generation, login_refused_at, \
         login_refused_generation, login_ok_at, login_error, login_error_at FROM music_storytel \
         WHERE id = 1",
    )
    .fetch_one(&state.db)
    .await?;
    let storytel_switches: Vec<(i64, String, bool)> = sqlx::query_as(
        "SELECT d.id, d.name, p.music_storytel FROM devices d \
         JOIN device_policy p ON p.device_id = d.id ORDER BY d.name, d.id",
    )
    .fetch_all(&state.db)
    .await?;
    let storytel_phones = storytel_switches.iter().filter(|(_, _, on)| *on).count() as i64;
    let zone = crate::display_time::Zone::load(&state.db, lang).await;
    let saved_on = stored.0.as_ref().map(|_| {
        stored
            .2
            .as_deref()
            .and_then(crate::music_sweep::parse_stamp)
            .map(|t| date_with_year(&zone, t))
            .unwrap_or_else(|| crate::i18n::t(lang, "music.settings.earlier").to_string())
    });
    let stale = stored.0.is_some() && !login_opens(state, stored.1.as_deref());
    let (status, status_detail, status_error) = if stored.0.is_some() && !stale {
        storytel_status(
            &zone,
            stored.3,
            stored.4.as_deref(),
            stored.5,
            stored.7.as_deref(),
            stored.8.as_deref(),
            state.music_sweep.now(),
        )
        .map_or((None, None, false), |(text, detail, bad)| {
            (Some(text), detail, bad)
        })
    } else {
        (None, None, false)
    };
    let storytel = StorytelCard {
        key_available: state.music_key.is_some(),
        saved_on,
        stale,
        phones: storytel_phones,
        error: storytel_error,
        notice: storytel_notice,
        status,
        status_detail,
        status_error,
        session: stored
            .0
            .as_ref()
            .map(|_| storytel_session(lang, state.storytel.facts())),
    };

    let catalog = match music_app_row(&state.db).await? {
        Some(app) => {
            let phones: i64 = sqlx::query_scalar(
                "SELECT COUNT(*) FROM device_tracked_apps WHERE tracked_app_id = ?",
            )
            .bind(app.id)
            .fetch_one(&state.db)
            .await?;
            Some(CatalogCard {
                id: app.id,
                name: app.name,
                release: app.latest_release_tag,
                phones,
            })
        }
        None => None,
    };

    Ok(MusicSettingsTemplate {
        lang,
        title: crate::i18n::t(lang, "music.settings.title").to_string(),
        storytel,
        storytel_switches,
        storytel_phones_open,
        spotify,
        catalog,
        orphans: music::orphan_files(&state.db, &state.music_files_dir)
            .await
            .map(|o| {
                (!o.files.is_empty())
                    .then(|| (o.files.len(), music::megabytes(lang, o.bytes as i64)))
            })?,
        sweep_hours: crate::music_sweep::sweep_hours(&state.db).await?,
        sweep_choices: crate::music_sweep::SWEEP_HOURS
            .iter()
            .map(|hours| (*hours, every_hours(lang, *hours)))
            .collect(),
    })
}

/// `GET /music/categories[?open=<id>]`: `open` keeps that category's editor open, so a save or
/// a move comes back to it as it was (qa-31-s12-code N8).
pub async fn show_categories(
    State(state): State<AppState>,
    lang: Lang,
    axum::extract::Query(query): axum::extract::Query<HashMap<String, String>>,
) -> Response {
    let open = query.get("open").and_then(|v| v.parse().ok());
    render_categories(&state, StatusCode::OK, None, None, open, lang).await
}

async fn render_categories(
    state: &AppState,
    status: StatusCode,
    new_category: Option<NewCategoryForm>,
    refused: Option<RefusedCategory>,
    open: Option<i64>,
    lang: Lang,
) -> Response {
    let page = categories_page(state, new_category, refused, open, lang).await;
    html(lang, status, page, "couldn't load the music categories")
}

async fn categories_page(
    state: &AppState,
    new_category: Option<NewCategoryForm>,
    refused: Option<RefusedCategory>,
    open: Option<i64>,
    lang: Lang,
) -> Result<MusicCategoriesTemplate, sqlx::Error> {
    let categories: Vec<MusicCategory> =
        sqlx::query_as("SELECT * FROM music_categories ORDER BY sort, id")
            .fetch_all(&state.db)
            .await?;
    let in_use: HashMap<i64, i64> = sqlx::query_as::<_, (i64, i64)>(
        "SELECT category_id, COUNT(*) FROM music_entries GROUP BY category_id",
    )
    .fetch_all(&state.db)
    .await?
    .into_iter()
    .collect();
    let count = categories.len();
    let views = categories
        .iter()
        .enumerate()
        .map(|(index, c)| {
            let mut view = CategoryView {
                id: c.id,
                name: c.name.clone(),
                icon: c.icon.clone(),
                color: c.color.clone(),
                tile: tile_of(&c.color),
                entries: in_use.get(&c.id).copied().unwrap_or(0),
                first: index == 0,
                last: index + 1 == count,
                open: open == Some(c.id),
                error: None,
                error_field: "",
            };
            if let Some((id, name, icon, color, error, error_field)) = &refused
                && *id == c.id
            {
                view.name = name.clone();
                view.icon = icon.clone();
                view.color = color.clone();
                view.tile = tile_of(color);
                view.error = Some(error.clone());
                view.open = true;
                view.error_field = error_field;
            }
            view
        })
        .collect();
    Ok(MusicCategoriesTemplate {
        lang,
        title: crate::i18n::t(lang, "music.categories.title").to_string(),
        categories: views,
        icons: crate::music_icons::ICONS
            .iter()
            .map(|(k, _)| (*k, icon_word(k)))
            .collect(),
        colors: crate::music_icons::COLORS
            .iter()
            .map(|(k, hex)| (*k, *hex, color_word(k)))
            .collect(),
        new_category: new_category.unwrap_or_default(),
    })
}

/// `GET /music/import`; shows (once) how the last import went (design 21a, a session flash).
pub async fn show_import(
    State(state): State<AppState>,
    lang: Lang,
    session: tower_sessions::Session,
) -> Response {
    let result: Option<super::music_import::ImportResult> = session
        .remove(super::music_import::RESULT_FLASH)
        .await
        .ok()
        .flatten();
    let card = super::music_import::ImportCard {
        result,
        ..Default::default()
    };
    render_import(&state, StatusCode::OK, card, lang).await
}

/// The import page with its card as given (a preview, or a refused import).
pub(super) async fn render_import(
    state: &AppState,
    status: StatusCode,
    card: super::music_import::ImportCard,
    lang: Lang,
) -> Response {
    let page = async {
        let category_options: Vec<(i64, String)> =
            sqlx::query_as("SELECT id, name FROM music_categories ORDER BY sort, id")
                .fetch_all(&state.db)
                .await?;
        Ok(MusicImportTemplate {
            lang,
            title: crate::i18n::t(lang, "music.import.title").to_string(),
            category_options,
            import: card,
        })
    }
    .await;
    html(lang, status, page, "couldn't load the import page")
}

/// `POST /music/orphans/delete`: deletes the own files no entry names (left by restoring an older
/// backup), and the directories of entries that are gone. Looked up again here, so a file that got
/// its row meanwhile stays.
pub async fn delete_orphans(
    State(state): State<AppState>,
    lang: Lang,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
) -> Response {
    let orphans = match music::orphan_files(&state.db, &state.music_files_dir).await {
        Ok(orphans) => orphans,
        Err(err) => return server_error(lang, err, "couldn't list the music files"),
    };
    let mut deleted = 0;
    for file in &orphans.files {
        if tokio::fs::remove_file(file).await.is_ok() {
            deleted += 1;
        }
        // An entry directory left empty goes too (best effort: fails while not empty).
        if let Some(parent) = file.parent() {
            tokio::fs::remove_dir(parent).await.ok();
        }
    }
    log_event(
        &state,
        &admin,
        "music_orphans_deleted",
        security::Detail::counted(
            "security.detail.music.orphans",
            deleted as i64,
            &[("size", &music::megabytes(Lang::En, orphans.bytes as i64))],
        ),
    )
    .await;
    Redirect::to("/music/settings#orphans").into_response()
}

/// The category for a new entry: the one picked, else the first whose `default_kind` matches the
/// source, else the first. `Err` when there is none, or the picked one doesn't exist.
async fn pick_category(
    db: &sqlx::SqlitePool,
    picked: &str,
    source: &str,
) -> Result<Result<i64, &'static str>, sqlx::Error> {
    // `Err` holds a key.
    let categories: Vec<MusicCategory> =
        sqlx::query_as("SELECT * FROM music_categories ORDER BY sort, id")
            .fetch_all(db)
            .await?;
    if let Ok(id) = picked.trim().parse::<i64>() {
        return Ok(categories
            .iter()
            .find(|c| c.id == id)
            .map(|c| c.id)
            .ok_or("music.error.category_gone"));
    }
    Ok(music::default_category(&categories, source)
        .map(|c| c.id)
        .ok_or("music.error.no_category"))
}

async fn entry_count(db: &sqlx::SqlitePool) -> Result<i64, sqlx::Error> {
    sqlx::query_scalar("SELECT COUNT(*) FROM music_entries")
        .fetch_one(db)
        .await
}

/// The `sort` of an entry added now: after every other (the carousel order).
pub(super) const NEXT_SORT: &str = "(SELECT COALESCE(MAX(sort), 0) + 10 FROM music_entries)";
/// Ends an `INSERT INTO music_entries ... SELECT ...` so it inserts nothing once the library holds
/// the bound limit (`MAX_ENTRIES`): the count and the write are one statement.
pub(super) const BELOW_ENTRY_LIMIT: &str = "WHERE (SELECT COUNT(*) FROM music_entries) < ?";

/// A refused "Podcast or NRK link": the tab, the link kept, the reason in its open form.
async fn refused_add(state: &AppState, admin_id: i64, form: AddForm, lang: Lang) -> Response {
    render_music(
        state,
        admin_id,
        StatusCode::BAD_REQUEST,
        false,
        form,
        OwnForm::default(),
        lang,
    )
    .await
}

/// A refused "Upload your own files": the tab, the name kept, the reason in its open form.
async fn refused_own(state: &AppState, admin_id: i64, form: OwnForm, lang: Lang) -> Response {
    render_music(
        state,
        admin_id,
        StatusCode::BAD_REQUEST,
        false,
        AddForm::default(),
        form,
        lang,
    )
    .await
}

/// `POST /music`: adds an NRK or RSS entry from a pasted link, after one GET that must look like
/// the source; its title becomes the name. 400 (the page, the link kept, the reason by the field)
/// when it isn't.
pub async fn add_link(
    State(state): State<AppState>,
    lang: Lang,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<FormMap>,
) -> Response {
    let link_text = field(&form, "link");
    let picked = field(&form, "category");
    let refuse = |error: String| AddForm {
        link: link_text.clone(),
        category: picked.clone(),
        error: Some(error),
    };
    let link = match music::parse_link(&link_text) {
        Ok(link) => link,
        Err(error) => {
            return refused_add(
                &state,
                admin.id,
                refuse(crate::i18n::t(lang, error).to_string()),
                lang,
            )
            .await;
        }
    };
    let full = || {
        crate::i18n::t_params(
            lang,
            "music.error.library_full",
            &[("max", &MAX_ENTRIES.to_string())],
        )
    };
    match entry_count(&state.db).await {
        Ok(n) if n >= MAX_ENTRIES => {
            return refused_add(&state, admin.id, refuse(full()), lang).await;
        }
        Ok(_) => {}
        Err(err) => return server_error(lang, err, "music entry count failed"),
    }
    let target = link.target();
    let exists: Option<String> =
        match sqlx::query_scalar("SELECT name FROM music_entries WHERE target = ?")
            .bind(&target)
            .fetch_optional(&state.db)
            .await
        {
            Ok(name) => name,
            Err(err) => return server_error(lang, err, "music entry lookup failed"),
        };
    if let Some(name) = exists {
        let error =
            crate::i18n::t_params(lang, "music.error.link_exists_named", &[("name", &name)]);
        return refused_add(&state, admin.id, refuse(error), lang).await;
    }
    let category = match pick_category(&state.db, &picked, link.source()).await {
        Ok(Ok(id)) => id,
        Ok(Err(error)) => {
            return refused_add(
                &state,
                admin.id,
                refuse(crate::i18n::t(lang, error).to_string()),
                lang,
            )
            .await;
        }
        Err(err) => return server_error(lang, err, "music category lookup failed"),
    };
    let title = match music::check_link(state.music_fetch.as_ref(), &link, lang).await {
        Ok(title) => title,
        Err(err) => {
            return refused_add(&state, admin.id, refuse(err.message(lang)), lang).await;
        }
    };
    // The limit is checked in the INSERT itself (qa-21-step1-code #6): two adds can't pass it.
    let inserted: Result<Option<i64>, sqlx::Error> = sqlx::query_scalar(&format!(
        "INSERT INTO music_entries (name, category_id, source, target, key, cache, resume, sort) \
         SELECT ?, ?, ?, ?, ?, ?, 1, {NEXT_SORT} {BELOW_ENTRY_LIMIT} RETURNING id"
    ))
    .bind(&title)
    .bind(category)
    .bind(link.source())
    .bind(&target)
    .bind(music::state_key(&target))
    .bind(music::DEFAULT_CACHE)
    .bind(MAX_ENTRIES)
    .fetch_optional(&state.db)
    .await;
    let id = match inserted {
        Ok(Some(id)) => id,
        Ok(None) => {
            return refused_add(&state, admin.id, refuse(full()), lang).await;
        }
        // Added by another request since the check above.
        Err(sqlx::Error::Database(err)) if err.is_unique_violation() => {
            let error = crate::i18n::t(lang, "music.error.link_exists").to_string();
            return refused_add(&state, admin.id, refuse(error), lang).await;
        }
        Err(err) => return server_error(lang, err, "couldn't add a music entry"),
    };
    // Its first fill comes before anything waiting (design 21b §2.2).
    state.music_sweep.wake();
    // A feed by its host only (security review P7): a private or paid feed's URL often carries a
    // token, and the log keeps it 180 days.
    let logged = match &link {
        music::Link::Rss { url } => security::Detail::words(
            "security.detail.music.entry_feed",
            &[
                ("id", &id.to_string()),
                ("title", &title),
                (
                    "host",
                    reqwest::Url::parse(url)
                        .ok()
                        .and_then(|url| url.host_str().map(str::to_string))
                        .as_deref()
                        .unwrap_or("?"),
                ),
            ],
        ),
        _ => security::Detail::words(
            "security.detail.music.entry_source",
            &[
                ("id", &id.to_string()),
                ("title", &title),
                ("source", &target),
            ],
        ),
    };
    log_event(
        &state,
        &admin,
        "music_entry_added",
        logged.with_facts(format!("entry {id}")),
    )
    .await;
    Redirect::to(&format!("/music#entry-{id}")).into_response()
}

/// `POST /music/own`: a new "own files" entry (name, category), then its page for the uploads.
pub async fn add_own(
    State(state): State<AppState>,
    lang: Lang,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<FormMap>,
) -> Response {
    let name_text = field(&form, "name");
    let picked = field(&form, "category");
    let refuse = |error: String| OwnForm {
        name: name_text.clone(),
        category: picked.clone(),
        error: Some(error),
    };
    let Some(name) = music::clean_name(&name_text, MAX_NAME_CHARS) else {
        let error = name_refusal(lang);
        return refused_own(&state, admin.id, refuse(error), lang).await;
    };
    // The 200-entry limit is the INSERT's own condition below.
    let category = match pick_category(&state.db, &picked, "own").await {
        Ok(Ok(id)) => id,
        Ok(Err(error)) => {
            return refused_own(
                &state,
                admin.id,
                refuse(crate::i18n::t(lang, error).to_string()),
                lang,
            )
            .await;
        }
        Err(err) => return server_error(lang, err, "music category lookup failed"),
    };
    // The key is "own-" and 12 random hex digits, unique for good: after a restore the ids come
    // back, and the music app keys positions and downloads by it (qa-21-step1-code #7). The limit
    // is checked in the INSERT itself (#6).
    let inserted: Result<Option<i64>, sqlx::Error> = sqlx::query_scalar(&format!(
        "INSERT INTO music_entries (name, category_id, source, key, cache, resume, sort) \
         SELECT ?, ?, 'own', ?, -1, 0, {NEXT_SORT} {BELOW_ENTRY_LIMIT} RETURNING id"
    ))
    .bind(&name)
    .bind(category)
    .bind(music::new_own_key())
    .bind(MAX_ENTRIES)
    .fetch_optional(&state.db)
    .await;
    let id = match inserted {
        Ok(Some(id)) => id,
        Ok(None) => {
            let error = crate::i18n::t_params(
                lang,
                "music.error.library_full",
                &[("max", &MAX_ENTRIES.to_string())],
            );
            return refused_own(&state, admin.id, refuse(error), lang).await;
        }
        Err(err) => return server_error(lang, err, "couldn't add an own-files entry"),
    };
    log_event(
        &state,
        &admin,
        "music_entry_added",
        security::Detail::words(
            "security.detail.music.entry_own_files",
            &[("id", &id.to_string()), ("name", &name)],
        )
        .with_facts(format!("entry {id}")),
    )
    .await;
    Redirect::to(&format!("/music/entries/{id}#files")).into_response()
}

/// Swaps `sort` with the neighbour above or below (`direction` "up"/"down") among `table`'s rows.
async fn move_row(
    db: &sqlx::SqlitePool,
    table: &str,
    id: i64,
    direction: &str,
) -> Result<bool, sqlx::Error> {
    let rows: Vec<(i64, i64)> =
        sqlx::query_as(&format!("SELECT id, sort FROM {table} ORDER BY sort, id"))
            .fetch_all(db)
            .await?;
    let Some(index) = rows.iter().position(|(row, _)| *row == id) else {
        return Ok(false);
    };
    let other = match direction {
        "up" if index > 0 => index - 1,
        "down" if index + 1 < rows.len() => index + 1,
        _ => return Ok(true),
    };
    // Renumber all rows in order (10, 20, ...) with the two swapped: equal sorts can't stick.
    let mut order: Vec<i64> = rows.iter().map(|(row, _)| *row).collect();
    order.swap(index, other);
    let mut tx = db.begin().await?;
    for (position, row) in order.iter().enumerate() {
        sqlx::query(&format!("UPDATE {table} SET sort = ? WHERE id = ?"))
            .bind((position as i64 + 1) * 10)
            .bind(row)
            .execute(&mut *tx)
            .await?;
    }
    tx.commit().await?;
    Ok(true)
}

/// `POST /music/entries/{id}/move` (`direction` up/down): the carousel order on every phone.
pub async fn move_entry(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<FormMap>,
) -> Response {
    match move_row(&state.db, "music_entries", id, &field(&form, "direction")).await {
        Ok(true) => {}
        Ok(false) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.music_entry_not_found");
        }
        Err(err) => return server_error(lang, err, "couldn't move a music entry"),
    }
    let phones: Vec<i64> =
        sqlx::query_scalar("SELECT DISTINCT device_id FROM device_music_entries")
            .fetch_all(&state.db)
            .await
            .unwrap_or_default();
    nudge(&state, &phones);
    log_event(
        &state,
        &admin,
        "music_entry_moved",
        facts(format!("entry {id}")),
    )
    .await;
    Redirect::to(&format!("/music?edit=1#entry-{id}")).into_response()
}

/// "Give it a name (at most 60 characters)."
fn name_refusal(lang: Lang) -> String {
    crate::i18n::t_params(
        lang,
        "music.error.name",
        &[("max", &MAX_NAME_CHARS.to_string())],
    )
}

/// A category as typed: `Err((message, field))`.
fn check_category(
    lang: Lang,
    name: &str,
    icon: &str,
    color: &str,
) -> Result<String, (String, &'static str)> {
    let Some(name) = music::clean_name(name, MAX_CATEGORY_NAME_CHARS) else {
        return Err((
            crate::i18n::t_params(
                lang,
                "music.error.category_name",
                &[("max", &MAX_CATEGORY_NAME_CHARS.to_string())],
            ),
            "name",
        ));
    };
    if !music::icon_known(icon) {
        return Err((crate::i18n::t(lang, "music.error.icon").to_string(), "icon"));
    }
    if music::color_hex(color).is_none() {
        return Err((
            crate::i18n::t(lang, "music.error.colour").to_string(),
            "color",
        ));
    }
    Ok(name)
}

/// `POST /music/categories`: a new category (name, icon, colour), last in the row.
pub async fn add_category(
    State(state): State<AppState>,
    lang: Lang,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<FormMap>,
) -> Response {
    let (name, icon, color) = (
        field(&form, "name"),
        field(&form, "icon"),
        field(&form, "color"),
    );
    let checked = match check_category(lang, &name, &icon, &color) {
        Ok(checked) => checked,
        Err((error, error_field)) => {
            let form = NewCategoryForm {
                name,
                icon,
                color,
                error: Some(error),
                error_field,
            };
            return render_categories(
                &state,
                StatusCode::BAD_REQUEST,
                Some(form),
                None,
                None,
                lang,
            )
            .await;
        }
    };
    let inserted: Result<i64, sqlx::Error> = sqlx::query_scalar(
        "INSERT INTO music_categories (name, icon, color, sort) \
         VALUES (?, ?, ?, (SELECT COALESCE(MAX(sort), 0) + 10 FROM music_categories)) RETURNING id",
    )
    .bind(&checked)
    .bind(&icon)
    .bind(&color)
    .fetch_one(&state.db)
    .await;
    let id = match inserted {
        Ok(id) => id,
        Err(err) => return server_error(lang, err, "couldn't add a music category"),
    };
    log_event(
        &state,
        &admin,
        "music_category_added",
        facts(format!("category {id}: {checked}")),
    )
    .await;
    Redirect::to(&format!("/music/categories?open={id}#category-{id}")).into_response()
}

/// `POST /music/categories/{id}`: renames it and sets its icon and colour.
pub async fn save_category(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<FormMap>,
) -> Response {
    let (name, icon, color) = (
        field(&form, "name"),
        field(&form, "icon"),
        field(&form, "color"),
    );
    let checked = match check_category(lang, &name, &icon, &color) {
        Ok(checked) => checked,
        Err((error, error_field)) => {
            let refused = (id, name, icon, color, error, error_field);
            return render_categories(
                &state,
                StatusCode::BAD_REQUEST,
                None,
                Some(refused),
                None,
                lang,
            )
            .await;
        }
    };
    let updated =
        sqlx::query("UPDATE music_categories SET name = ?, icon = ?, color = ? WHERE id = ?")
            .bind(&checked)
            .bind(&icon)
            .bind(&color)
            .bind(id)
            .execute(&state.db)
            .await;
    match updated {
        Ok(result) if result.rows_affected() == 0 => {
            return crate::i18n::error(
                lang,
                StatusCode::NOT_FOUND,
                "error.music_category_not_found",
            );
        }
        Ok(_) => {}
        Err(err) => return server_error(lang, err, "couldn't save a music category"),
    }
    nudge(
        &state,
        &music::phones_with_category(&state.db, id)
            .await
            .unwrap_or_default(),
    );
    log_event(
        &state,
        &admin,
        "music_category_changed",
        facts(format!("category {id}: {checked}")),
    )
    .await;
    Redirect::to(&format!("/music/categories?open={id}#category-{id}")).into_response()
}

/// `POST /music/categories/{id}/move` (`direction` up/down): the tiles' order on the phones.
pub async fn move_category(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<FormMap>,
) -> Response {
    match move_row(
        &state.db,
        "music_categories",
        id,
        &field(&form, "direction"),
    )
    .await
    {
        Ok(true) => {}
        Ok(false) => {
            return crate::i18n::error(
                lang,
                StatusCode::NOT_FOUND,
                "error.music_category_not_found",
            );
        }
        Err(err) => return server_error(lang, err, "couldn't move a music category"),
    }
    let phones: Vec<i64> =
        sqlx::query_scalar("SELECT DISTINCT device_id FROM device_music_entries")
            .fetch_all(&state.db)
            .await
            .unwrap_or_default();
    nudge(&state, &phones);
    log_event(
        &state,
        &admin,
        "music_category_moved",
        facts(format!("category {id}")),
    )
    .await;
    Redirect::to(&format!("/music/categories?open={id}#category-{id}")).into_response()
}

/// `POST /music/categories/{id}/delete`: only while no entry uses it (else 400, the card says so).
pub async fn delete_category(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
) -> Response {
    let category: Option<MusicCategory> =
        match sqlx::query_as("SELECT * FROM music_categories WHERE id = ?")
            .bind(id)
            .fetch_optional(&state.db)
            .await
        {
            Ok(category) => category,
            Err(err) => return server_error(lang, err, "music category lookup failed"),
        };
    let Some(category) = category else {
        return crate::i18n::error(
            lang,
            StatusCode::NOT_FOUND,
            "error.music_category_not_found",
        );
    };
    let used: i64 =
        match sqlx::query_scalar("SELECT COUNT(*) FROM music_entries WHERE category_id = ?")
            .bind(id)
            .fetch_one(&state.db)
            .await
        {
            Ok(used) => used,
            Err(err) => return server_error(lang, err, "music category use lookup failed"),
        };
    if used > 0 {
        let refused = (
            id,
            category.name.clone(),
            category.icon.clone(),
            category.color.clone(),
            crate::i18n::t_count(lang, "music.error.category_used", used, &[]),
            "delete",
        );
        return render_categories(
            &state,
            StatusCode::BAD_REQUEST,
            None,
            Some(refused),
            None,
            lang,
        )
        .await;
    }
    if let Err(err) = sqlx::query("DELETE FROM music_categories WHERE id = ?")
        .bind(id)
        .execute(&state.db)
        .await
    {
        return server_error(lang, err, "couldn't delete a music category");
    }
    log_event(
        &state,
        &admin,
        "music_category_deleted",
        facts(format!("category {id}: {}", category.name)),
    )
    .await;
    Redirect::to("/music/categories#categories").into_response()
}

// ------------------------------------------------------------------------------------------------
// Storytel
// ------------------------------------------------------------------------------------------------

/// The Storytel card's session facts (design 58 §2.7): how long the server's session lives and
/// whether Storytel put an e-mail address in it, and the country (design 158 D11) - words, never
/// the values.
fn storytel_session(lang: Lang, facts: Option<crate::storytel::LoginFacts>) -> String {
    use crate::i18n::{t, t_params};
    match facts {
        Some(facts) => t_params(
            lang,
            "music.settings.session",
            &[
                ("min", &(facts.left_s / 60).to_string()),
                (
                    "email",
                    t(
                        lang,
                        match facts.has_email {
                            crate::storytel::Presence::Yes => "music.settings.session_email.yes",
                            crate::storytel::Presence::No => "music.settings.session_email.no",
                            crate::storytel::Presence::Unknown => {
                                "music.settings.session_email.unknown"
                            }
                        },
                    ),
                ),
                // Design 158 D11: whether the whole-series read can go without the bearer.
                (
                    "store",
                    t(
                        lang,
                        if facts.store {
                            "music.settings.session_email.yes"
                        } else {
                            "music.settings.session_email.no"
                        },
                    ),
                ),
            ],
        ),
        None => t(lang, "music.settings.session_unknown").to_string(),
    }
}

/// The session key of the Storytel card's one-time notice after a save.
const STORYTEL_NOTICE_FLASH: &str = "storytel_notice";

async fn storytel_phones(db: &sqlx::SqlitePool) -> Vec<i64> {
    sqlx::query_scalar("SELECT device_id FROM device_policy WHERE music_storytel = 1")
        .fetch_all(db)
        .await
        .unwrap_or_default()
}

/// The card's line about the stored login (design 26b §2.3) from `music_storytel`'s stamps and
/// `login_error` (a code): `(text, the retry rule for its ⓘ, bad news)`, `None` while all is well or
/// Storytel hasn't been asked (design 113: an accepted login says nothing).
fn storytel_status(
    zone: &crate::display_time::Zone,
    generation: i64,
    refused_at: Option<&str>,
    refused_generation: Option<i64>,
    error: Option<&str>,
    error_at: Option<&str>,
    now: DateTime<Utc>,
) -> Option<(String, Option<String>, bool)> {
    use crate::i18n::{t, t_params};
    let lang = zone.lang();
    // "10:02" from `login_error_at`, else "at the last try".
    let when = error_at.and_then(crate::music_sweep::parse_stamp);
    // A sentence with its time, or without one ("… at the last try").
    let timed = |key_at: &str, key: &str, params: &[(&str, &str)]| match when {
        Some(at) => {
            let at = zone.when(at, now);
            let mut all = params.to_vec();
            all.push(("when", at.as_str()));
            t_params(lang, key_at, &all)
        }
        None => t_params(lang, key, params),
    };
    let code = error?;
    let text = match code {
        "login_refused" => {
            let at = refused_at
                .and_then(crate::music_sweep::parse_stamp)
                .filter(|_| refused_generation == Some(generation));
            let Some(at) = at else {
                return Some((
                    t(lang, "music.settings.storytel_refused").to_string(),
                    None,
                    true,
                ));
            };
            let retry = match crate::storytel::cooldown_until(
                refused_at,
                refused_generation,
                generation,
                now,
            ) {
                Some(until) => t_params(
                    lang,
                    "music.settings.storytel_retry_until",
                    &[("until", &zone.until(until, now))],
                ),
                None => t(lang, "music.settings.storytel_retry_next").to_string(),
            };
            return Some((
                t_params(
                    lang,
                    "music.settings.storytel_refused_at",
                    &[("when", &zone.when(at, now))],
                ),
                Some(retry),
                true,
            ));
        }
        "storytel_key" => t(lang, "music.settings.storytel_other_key").to_string(),
        "no_jwt" => timed(
            "music.settings.storytel_no_session_at",
            "music.settings.storytel_no_session",
            &[],
        ),
        // Design 58 §2.6: only the fake-login guard records it while a login is stored.
        "storytel_off" => t(lang, "music.settings.storytel_not_asked").to_string(),
        "network" | "timeout" => timed(
            "music.settings.storytel_unreachable_at",
            "music.settings.storytel_unreachable",
            &[],
        ),
        code => match code.strip_prefix("http_") {
            Some(status) => timed(
                "music.settings.storytel_answered_at",
                "music.settings.storytel_answered",
                &[("status", status)],
            ),
            None => timed(
                "music.settings.storytel_shelf_unread_at",
                "music.settings.storytel_shelf_unread",
                &[],
            ),
        },
    };
    Some((text, None, true))
}

/// `POST /music/storytel` (`email`, `password`): before anything is stored, one probe with the
/// entered login (vibb `/storytel/credentials`: a login and one bookshelf, at most
/// [crate::storytel::PROBE_BUDGET] in all). Refused: nothing stored, the saved login unchanged, a
/// 400 with the reason by the field. Accepted or unreachable: sealed with the server's key, the
/// generation bumped (the cooldown cleared), the probe's JWT and shelf kept, the phones nudged,
/// and a one-time notice on the card. Never shown back, never logged; the fields never prefilled.
pub async fn save_storytel(
    State(state): State<AppState>,
    lang: Lang,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    headers: axum::http::HeaderMap,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    session: tower_sessions::Session,
    Form(form): Form<FormMap>,
) -> Response {
    use crate::storytel::Probe;
    let refuse = |error: &str| Some(error.to_string());
    let peer_trusted = state.net.is_trusted(peer.ip());
    let refused = |status: StatusCode, entered: Option<String>| {
        render_settings(
            &state,
            &headers,
            peer_trusted,
            status,
            (entered, None),
            Default::default(),
            lang,
        )
    };
    let Some(key) = state.music_key.clone() else {
        let entered = refuse(crate::i18n::t(lang, "music.settings.storytel_off_save"));
        return refused(StatusCode::SERVICE_UNAVAILABLE, entered).await;
    };
    let email = field(&form, "email").trim().to_string();
    let password = field(&form, "password");
    let email_ok = (3..=200).contains(&email.chars().count())
        && email.contains('@')
        && !email.chars().any(|c| c.is_control() || c.is_whitespace());
    if !email_ok {
        let entered = refuse(crate::i18n::t(lang, "music.settings.enter_email"));
        return refused(StatusCode::BAD_REQUEST, entered).await;
    }
    if password.is_empty()
        || password.chars().count() > 200
        || password.chars().any(char::is_control)
    {
        let entered = refuse(crate::i18n::t(lang, "music.settings.enter_password"));
        return refused(StatusCode::BAD_REQUEST, entered).await;
    }
    let probe =
        crate::storytel::probe(&state, &email, &password, crate::storytel::PROBE_BUDGET).await;
    let (login, shelf, error_code, notice) = match probe {
        Probe::Refused { status, outage } => {
            // A typo must not cut every phone off (26b §9): the saved login stays as it was.
            let detail = match status {
                Some(status) => security::Detail::words(
                    "security.detail.music.storytel_answered",
                    &[("status", &status.to_string())],
                ),
                None => security::Detail::words("security.detail.music.storytel_no_session", &[]),
            };
            // An outage is no refusal (design 58 §2.3, code QA nit 4).
            let event = if outage {
                "storytel_login_failed"
            } else {
                "storytel_login_refused"
            };
            log_event(&state, &admin, event, detail).await;
            // Worded by the login's class (QA L5, design 58 §2.3): a 5xx, a 408, a 429 or no
            // session is Storytel's trouble, not a wrong password. Nothing is stored either way.
            let text = match (outage, status) {
                (false, _) => crate::i18n::t(lang, "music.settings.save_refused").to_string(),
                (true, Some(status)) => crate::i18n::t_params(
                    lang,
                    "music.settings.save_answered",
                    &[("status", &status.to_string())],
                ),
                (true, None) => crate::i18n::t(lang, "music.settings.save_no_session").to_string(),
            };
            let entered = refuse(&text);
            return refused(StatusCode::BAD_REQUEST, entered).await;
        }
        Probe::Accepted { login, shelf } => {
            let notice =
                crate::i18n::t_count(lang, "music.settings.saved_shelf", shelf.len() as i64, &[]);
            (Some(login), Some(shelf), None, notice)
        }
        Probe::Unreachable { code, login } => {
            // `storytel_off` here is only the STORYTEL_BASE guard: nothing was asked (design 58 §2.6).
            let notice = if code == crate::storytel::StorytelError::NotConfigured.code() {
                crate::i18n::t(lang, "music.settings.saved_not_asked").to_string()
            } else {
                crate::i18n::t(lang, "music.settings.saved_unreachable").to_string()
            };
            (login, None, Some(code), notice)
        }
    };
    let now = crate::music_sweep::stamp(state.music_sweep.now());
    let ok_at = login.as_ref().map(|_| now.clone());
    let error_at = error_code.as_ref().map(|_| now.clone());
    let plain = serde_json::json!({"email": email, "password": password}).to_string();
    let (ciphertext, nonce) = key.seal(plain.as_bytes());
    let saved: Result<i64, sqlx::Error> = sqlx::query_scalar(
        "UPDATE music_storytel SET ciphertext = ?, nonce = ?, key_fingerprint = ?, \
         saved_at = ?, generation = generation + 1, login_refused_at = NULL, \
         login_refused_generation = NULL, login_ok_at = ?, login_error = ?, login_error_at = ? \
         WHERE id = 1 RETURNING generation",
    )
    .bind(&ciphertext)
    .bind(&nonce)
    .bind(&key.fingerprint)
    // The sweep's clock (QA L1 of 2b): the schedule compares it with its checks' stamps.
    .bind(&now)
    .bind(ok_at)
    .bind(error_code)
    .bind(error_at)
    .fetch_one(&state.db)
    .await;
    let generation = match saved {
        Ok(generation) => generation,
        Err(err) => return server_error(lang, err, "couldn't save the Storytel login"),
    };
    state.storytel.keep(generation, login, shelf);
    nudge(&state, &storytel_phones(&state.db).await);
    // The Storytel entries that failed for want of a (good) login are due now (QA L1 of 2b,
    // `music_sweep::schedule`); the probe's shelf serves them.
    state.music_sweep.wake();
    log_event(
        &state,
        &admin,
        "storytel_login_saved",
        security::Detail::default(),
    )
    .await;
    if let Err(err) = session.insert(STORYTEL_NOTICE_FLASH, notice).await {
        tracing::warn!(%err, "couldn't keep the Storytel notice for the page");
    }
    Redirect::to("/music/settings#storytel").into_response()
}

/// `POST /music/storytel/clear`: forgets the login (and the server's session with it); the phones
/// delete theirs (generation 0).
pub async fn clear_storytel(
    State(state): State<AppState>,
    lang: Lang,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
) -> Response {
    let cleared = sqlx::query(
        "UPDATE music_storytel SET ciphertext = NULL, nonce = NULL, key_fingerprint = NULL, \
         saved_at = NULL, generation = generation + 1, login_refused_at = NULL, \
         login_refused_generation = NULL, login_ok_at = NULL, login_error = NULL, \
         login_error_at = NULL WHERE id = 1",
    )
    .execute(&state.db)
    .await;
    if let Err(err) = cleared {
        return server_error(lang, err, "couldn't clear the Storytel login");
    }
    state.storytel.forget().await;
    nudge(&state, &storytel_phones(&state.db).await);
    log_event(
        &state,
        &admin,
        "storytel_login_cleared",
        security::Detail::default(),
    )
    .await;
    Redirect::to("/music/settings#storytel").into_response()
}

/// One book in a picker row's details.
pub struct PickerBook {
    pub order: String,
    pub title: String,
    pub duration: String,
    pub flags: String,
}

/// One group of the shelf (a series or a standalone book).
pub struct PickerRow {
    pub index: usize,
    /// A series (not a standalone book).
    pub series: bool,
    pub target: String,
    pub name: String,
    /// "Series · 5 hearted books" or "Book".
    pub what: String,
    pub kids: bool,
    pub checked: bool,
    /// "2 books marked locked by Storytel - each is tried anyway".
    pub notes: Vec<String>,
    pub books: Vec<PickerBook>,
    /// The library entry it already is.
    pub in_library: Option<i64>,
}

#[derive(Template)]
#[template(path = "music_storytel.html")]
struct StorytelPickerTemplate {
    lang: Lang,
    title: String,
    /// No login stored (or no key): a pointer to the Storytel card instead of the shelf.
    no_login: bool,
    /// Storytel's answer when the shelf couldn't be read.
    error: Option<String>,
    rows: Vec<PickerRow>,
    /// Groups on the shelf in all (the kids filter hides some).
    shelf_total: usize,
    all: bool,
    categories: Vec<(i64, String)>,
    category: i64,
    /// After an add: how many, and whether the library got full.
    added: Option<i64>,
    full: bool,
    max_entries: i64,
    form_error: Option<String>,
    /// A series is listed: the "Fra Storytel" select (design 158 §5) shows.
    any_series: bool,
    /// Its choice: `shelf` ("Bare hjertede", the default) or `series`.
    books: String,
}
crate::i18n::words!(StorytelPickerTemplate);

fn book_order(order: f64) -> String {
    if order == 0.0 {
        String::new()
    } else if order.fract() == 0.0 && order.abs() < 1e15 {
        format!("{}", order as i64)
    } else {
        order.to_string()
    }
}

/// "1:05" (hours and minutes).
fn book_duration(ms: i64) -> String {
    if ms <= 0 {
        return String::new();
    }
    let minutes = ms / 60_000;
    format!("{}:{:02}", minutes / 60, minutes % 60)
}

/// What the picker shows after a read of the shelf, and what a refused add brings back.
struct PickerView {
    all: bool,
    added: Option<i64>,
    full: bool,
    form_error: Option<String>,
    category: Option<i64>,
    ticked: std::collections::HashSet<String>,
    /// The posted "Fra Storytel" (a refused add brings it back).
    books: Option<String>,
}

async fn render_picker(
    state: &AppState,
    status: StatusCode,
    shelf: Result<std::sync::Arc<Vec<crate::storytel::Group>>, crate::storytel::StorytelError>,
    view: PickerView,
    lang: Lang,
) -> Response {
    use crate::storytel::{StorytelError, TargetKind};
    let page: Result<StorytelPickerTemplate, sqlx::Error> = async {
        let categories: Vec<MusicCategory> =
            sqlx::query_as("SELECT * FROM music_categories ORDER BY sort, id")
                .fetch_all(&state.db)
                .await?;
        let in_library: HashMap<String, i64> = sqlx::query_as::<_, (String, i64)>(
            "SELECT target, id FROM music_entries WHERE source = 'storytel' AND target IS NOT NULL",
        )
        .fetch_all(&state.db)
        .await?
        .into_iter()
        .collect();
        let category = view
            .category
            .filter(|id| categories.iter().any(|c| c.id == *id))
            .or_else(|| music::default_category(&categories, "storytel").map(|c| c.id))
            .unwrap_or(-1);
        let (no_login, error, groups) = match shelf {
            Ok(groups) => (false, None, groups),
            Err(StorytelError::NotConfigured) => (true, None, Default::default()),
            Err(err) => {
                let zone = crate::display_time::Zone::load(&state.db, lang).await;
                let text = err.message(&zone, state.music_sweep.now());
                (false, Some(text), Default::default())
            }
        };
        let rows: Vec<PickerRow> = groups
            .iter()
            .enumerate()
            .filter(|(_, g)| view.all || g.kids)
            .map(|(index, g)| {
                let locked = g.books.iter().filter(|b| b.locked).count();
                let geo = g.books.iter().filter(|b| b.geo).count();
                let mut notes = Vec::new();
                if locked > 0 {
                    notes.push(crate::i18n::t_count(
                        lang,
                        "music.storytel.locked",
                        locked as i64,
                        &[],
                    ));
                }
                if geo > 0 {
                    notes.push(crate::i18n::t_count(
                        lang,
                        "music.storytel.geo",
                        geo as i64,
                        &[],
                    ));
                }
                PickerRow {
                    index,
                    series: g.kind == TargetKind::Series,
                    target: g.target.clone(),
                    name: if g.name.trim().is_empty() {
                        g.target.clone()
                    } else {
                        g.name.clone()
                    },
                    what: match g.kind {
                        TargetKind::Series => crate::i18n::t_count(
                            lang,
                            "music.storytel.series",
                            g.books.len() as i64,
                            &[],
                        ),
                        TargetKind::Book => crate::i18n::t(lang, "music.storytel.book").to_string(),
                    },
                    kids: g.kids,
                    checked: view.ticked.contains(&g.target),
                    notes,
                    books: g
                        .books
                        .iter()
                        .map(|b| PickerBook {
                            order: book_order(b.order),
                            title: b.title.clone(),
                            duration: book_duration(b.duration_ms),
                            flags: [
                                b.locked
                                    .then(|| crate::i18n::t(lang, "music.storytel.marked_locked")),
                                b.geo
                                    .then(|| crate::i18n::t(lang, "music.storytel.not_here")),
                            ]
                            .into_iter()
                            .flatten()
                            .collect::<Vec<_>>()
                            .join(" · "),
                        })
                        .collect(),
                    in_library: in_library.get(&g.target).copied(),
                }
            })
            .collect();
        Ok(StorytelPickerTemplate {
            lang,
            title: crate::i18n::t(lang, "music.storytel.title").to_string(),
            no_login,
            error,
            shelf_total: groups.len(),
            all: view.all,
            categories: categories.iter().map(|c| (c.id, c.name.clone())).collect(),
            category,
            added: view.added,
            full: view.full,
            max_entries: MAX_ENTRIES,
            form_error: view.form_error,
            any_series: rows.iter().any(|r| r.series),
            books: view
                .books
                .filter(|b| b == "series")
                .unwrap_or_else(|| "shelf".to_string()),
            rows,
        })
    }
    .await;
    match page {
        Ok(page) => (status, Html(page.render().unwrap())).into_response(),
        Err(err) => server_error(lang, err, "couldn't load the Storytel shelf page"),
    }
}

/// `GET /music/storytel[?all=1][&added=N]`: the shelf picker (vibb `/storytel/shelf` and
/// `renderStorytelShelf`): a fresh bookshelf, one row per series or standalone book in shelf
/// order, kids' books only unless `all=1`; what is already in the library is ticked and
/// disabled. Text only: no remote images.
pub async fn storytel_shelf(
    State(state): State<AppState>,
    lang: Lang,
    axum::extract::Query(query): axum::extract::Query<HashMap<String, String>>,
) -> Response {
    let shelf = state.storytel.bookshelf(&state).await;
    let view = PickerView {
        all: query.get("all").is_some_and(|v| v == "1"),
        added: query.get("added").and_then(|v| v.parse().ok()),
        full: query.get("full").is_some_and(|v| v == "1"),
        form_error: None,
        category: None,
        ticked: Default::default(),
        books: None,
    };
    render_picker(&state, StatusCode::OK, shelf, view, lang).await
}

/// A new Storytel entry's "Bøker på telefonen" (design 158 D15): three books from the child's place;
/// the others stream.
pub const STORYTEL_NEW_CACHE: i64 = 3;

/// `POST /music/storytel/add` (`target` repeated, `category`, `all`, `books`): each ticked group of
/// the shelf becomes a library entry (source `storytel`, order `auto` = oldest first,
/// [STORYTEL_NEW_CACHE] books on the phone, resume on, a series' "Fra Storytel" as posted), skipped when already in the library, within the entry limit. A target
/// that isn't on the shelf refuses the whole form (vibb 4c: a raw target is privileged). No phone
/// is ticked by itself (design 20 decision 6).
pub async fn add_storytel(
    State(state): State<AppState>,
    lang: Lang,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<Vec<(String, String)>>,
) -> Response {
    // A repeated field: `FormMap` would keep one `target` (QA L3). At most `MAX_ENTRIES` of them
    // are read (code QA L6: the library can't take more, and a huge form costs nothing then).
    let mut targets: Vec<String> = Vec::new();
    let mut seen = std::collections::HashSet::new();
    let mut fields = 0;
    let mut too_many = false;
    for (name, value) in &form {
        if name != "target" {
            continue;
        }
        fields += 1;
        if fields > MAX_ENTRIES {
            too_many = true;
            break;
        }
        if seen.insert(value.as_str()) {
            targets.push(value.clone());
        }
    }
    let value = |key: &str| {
        form.iter()
            .rev()
            .find(|(name, _)| name == key)
            .map(|(_, v)| v.as_str())
            .unwrap_or("")
    };
    let all = value("all") == "1";
    let picked = value("category").to_string();
    // Design 158 D5: "Bare hjertede" unless "Hele serien" is posted; for a series only.
    let books = if value("books") == "series" {
        "series"
    } else {
        "shelf"
    };
    let shelf = state
        .storytel
        .shelf(&state, crate::storytel::SHELF_TTL)
        .await;
    let refuse = |error: String| PickerView {
        all,
        added: None,
        full: false,
        form_error: Some(error),
        category: picked.trim().parse().ok(),
        ticked: targets.iter().cloned().collect(),
        books: Some(books.to_string()),
    };
    let groups = match &shelf {
        Ok(groups) => groups.clone(),
        Err(_) => {
            let view = refuse(crate::i18n::t(lang, "music.storytel.unread").to_string());
            return render_picker(&state, StatusCode::SERVICE_UNAVAILABLE, shelf, view, lang).await;
        }
    };
    if too_many {
        let view = refuse(crate::i18n::t_params(
            lang,
            "music.storytel.too_many",
            &[("max", &MAX_ENTRIES.to_string())],
        ));
        return render_picker(&state, StatusCode::BAD_REQUEST, shelf, view, lang).await;
    }
    if targets.is_empty() {
        let view = refuse(crate::i18n::t(lang, "music.storytel.tick_first").to_string());
        return render_picker(&state, StatusCode::BAD_REQUEST, shelf, view, lang).await;
    }
    let mut chosen = Vec::new();
    for target in &targets {
        match groups.iter().find(|g| &g.target == target) {
            Some(group) => chosen.push(group),
            None => {
                let view = refuse(crate::i18n::t(lang, "music.storytel.not_on_shelf").to_string());
                return render_picker(&state, StatusCode::BAD_REQUEST, shelf, view, lang).await;
            }
        }
    }
    let category = match pick_category(&state.db, &picked, "storytel").await {
        Ok(Ok(id)) => id,
        Ok(Err(error)) => {
            let view = refuse(crate::i18n::t(lang, error).to_string());
            return render_picker(&state, StatusCode::BAD_REQUEST, shelf, view, lang).await;
        }
        Err(err) => return server_error(lang, err, "music category lookup failed"),
    };
    let mut added = 0;
    let mut full = false;
    for group in chosen {
        let exists: bool =
            match sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM music_entries WHERE target = ?)")
                .bind(&group.target)
                .fetch_one(&state.db)
                .await
            {
                Ok(exists) => exists,
                Err(err) => return server_error(lang, err, "music entry lookup failed"),
            };
        if exists {
            continue;
        }
        // No title from Storytel: the kind, in the adding parent's language (the name is stored, as Spotify's and a
        // feed's fallback; design 70 §7).
        let name = music::cut_title(&group.name, MAX_NAME_CHARS).unwrap_or_else(|| {
            crate::i18n::t(
                lang,
                match group.kind {
                    crate::storytel::TargetKind::Series => "music.default_name.storytel_series",
                    crate::storytel::TargetKind::Book => "music.default_name.storytel_book",
                },
            )
            .to_string()
        });
        let books = match group.kind {
            crate::storytel::TargetKind::Series => books,
            crate::storytel::TargetKind::Book => "shelf",
        };
        // The limit is the INSERT's own condition (phase 1). Three books on the phone (design 158
        // D15: the others stream).
        let inserted: Result<Option<i64>, sqlx::Error> = sqlx::query_scalar(&format!(
            "INSERT INTO music_entries (name, category_id, source, target, key, play_order, \
             cache, resume, storytel_books, sort) SELECT ?, ?, 'storytel', ?, ?, 'auto', ?, 1, ?, \
             {NEXT_SORT} {BELOW_ENTRY_LIMIT} RETURNING id"
        ))
        .bind(&name)
        .bind(category)
        .bind(&group.target)
        .bind(music::state_key(&group.target))
        .bind(STORYTEL_NEW_CACHE)
        .bind(books)
        .bind(MAX_ENTRIES)
        .fetch_optional(&state.db)
        .await;
        let id = match inserted {
            Ok(Some(id)) => id,
            Ok(None) => {
                full = true;
                break;
            }
            // Added by another request since the check above.
            Err(sqlx::Error::Database(err)) if err.is_unique_violation() => continue,
            Err(err) => return server_error(lang, err, "couldn't add a Storytel entry"),
        };
        added += 1;
        log_event(
            &state,
            &admin,
            "music_entry_added",
            security::Detail::words(
                "security.detail.music.entry_storytel",
                &[
                    ("id", &id.to_string()),
                    ("name", &name),
                    ("target", &group.target),
                ],
            )
            .with_facts(format!("entry {id}")),
        )
        .await;
    }
    if full && added == 0 {
        let view = refuse(crate::i18n::t_params(
            lang,
            "music.error.library_full",
            &[("max", &MAX_ENTRIES.to_string())],
        ));
        return render_picker(&state, StatusCode::BAD_REQUEST, shelf, view, lang).await;
    }
    if added > 0 {
        state.music_sweep.wake();
    }
    Redirect::to(&format!(
        "/music/storytel?{}added={added}{}#added",
        if all { "all=1&" } else { "" },
        if full { "&full=1" } else { "" }
    ))
    .into_response()
}

// ------------------------------------------------------------------------------------------------
// /music/entries/{id}
// ------------------------------------------------------------------------------------------------

pub struct EntryForm {
    pub name: String,
    pub category: i64,
    pub order: String,
    pub cache: i64,
    pub resume: bool,
    /// A Storytel series' "Fra Storytel" (design 158 D1): `shelf` or `series`.
    pub books: String,
    pub error: Option<String>,
    pub error_field: &'static str,
}

pub struct FileRow {
    pub id: i64,
    pub title: String,
    pub detail: String,
    pub missing: bool,
    pub art: Option<String>,
}

#[derive(Template)]
#[template(path = "music_entry.html")]
struct EntryTemplate {
    lang: Lang,
    title: String,
    entry: MusicEntry,
    /// The kind's key (`music::kind_key`).
    kind: &'static str,
    own: bool,
    /// A Storytel entry: its own offline choices (books from the child's place), the target as text.
    storytel: bool,
    /// A Storytel series: "Fra Storytel" (design 158 §5).
    storytel_series: bool,
    /// A Spotify entry (design 26c §3.6): no offline choice (it streams), the link back to
    /// Spotify; in context mode no play order either (Spotify picks it).
    spotify: bool,
    spotify_context: bool,
    /// A Spotify artist: its context-mode hint is the artist's, never the playlist's "no logged-in account may list"
    /// (emulator check §6l A, F5).
    spotify_artist: bool,
    spotify_link: Option<String>,
    /// The status group's header's key ([list_title]): "Books", "Tracks" or "Episodes".
    list_title: &'static str,
    form: EntryForm,
    categories: Vec<(i64, String)>,
    orders: Vec<(&'static str, &'static str)>,
    /// The offline choices, plus the entry's own value when it is none of them (an import keeps
    /// the Vibb box's, design 21a).
    caches: Vec<(i64, String)>,
    files: Vec<FileRow>,
    file_count: i64,
    max_files: i64,
    /// The phones with it ticked, each with what it last reported about the entry.
    phones: Vec<PhoneRow>,
    /// What went wrong with an upload (each file on its own line), and how many were saved.
    upload_problems: Vec<String>,
    upload_saved: usize,
    cover_error: Option<String>,
    /// The sweep's status and Check now (NRK, RSS and Storytel, design 21b §3).
    sweep: Option<SweepCard>,
    /// The cover the sweep fetched from the source (shown while the parent has none).
    source_cover: Option<String>,
}
crate::i18n::words!(EntryTemplate);

/// The entry page's list header (design 31 step 12, qa-26c-merge2-code M1): a Storytel series'
/// "Books", a Spotify playlist's, album's, track's or artist's "Tracks", every other's "Episodes"
/// (NRK, RSS, a Spotify show or episode).
fn list_title(entry: &MusicEntry) -> &'static str {
    match entry.source.as_str() {
        "storytel" => "music.entry.books",
        "spotify" => match entry
            .target
            .as_deref()
            .and_then(crate::spotify::parse_target)
            .map(|r| r.kind)
        {
            Some(crate::spotify::LinkKind::Show | crate::spotify::LinkKind::Episode) | None => {
                "music.entry.episodes"
            }
            Some(_) => "music.entry.tracks",
        },
        _ => "music.entry.episodes",
    }
}

/// What a refused form on an entry's page brings back.
#[derive(Default)]
struct EntryEntered {
    form: Option<EntryForm>,
    upload_problems: Vec<String>,
    upload_saved: usize,
    cover_error: Option<String>,
}

async fn load_entry(db: &sqlx::SqlitePool, id: i64) -> Result<Option<MusicEntry>, sqlx::Error> {
    sqlx::query_as(
        "SELECT id, name, category_id, source, target, key, play_order, cache, resume, \
         cover_hash, sort FROM music_entries WHERE id = ?",
    )
    .bind(id)
    .fetch_optional(db)
    .await
}

fn duration_text(ms: Option<i64>) -> Option<String> {
    let seconds = ms? / 1000;
    Some(if seconds >= 3600 {
        format!(
            "{}:{:02}:{:02}",
            seconds / 3600,
            (seconds / 60) % 60,
            seconds % 60
        )
    } else {
        format!("{}:{:02}", seconds / 60, seconds % 60)
    })
}

pub async fn show_entry(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
) -> Response {
    render_entry(&state, id, StatusCode::OK, EntryEntered::default(), lang).await
}

async fn render_entry(
    state: &AppState,
    id: i64,
    status: StatusCode,
    entered: EntryEntered,
    lang: Lang,
) -> Response {
    let entry = match load_entry(&state.db, id).await {
        Ok(Some(entry)) => entry,
        Ok(None) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.music_entry_not_found");
        }
        Err(err) => return server_error(lang, err, "music entry lookup failed"),
    };
    let page: Result<EntryTemplate, sqlx::Error> = async {
        let categories: Vec<(i64, String)> =
            sqlx::query_as("SELECT id, name FROM music_categories ORDER BY sort, id")
                .fetch_all(&state.db)
                .await?;
        let files: Vec<MusicFile> = sqlx::query_as(
            "SELECT id, entry_id, original_name, size, sha256, title, artist, album, \
             track_no, duration_ms, art_hash, sort, missing FROM music_files \
             WHERE entry_id = ? ORDER BY sort, id",
        )
        .bind(id)
        .fetch_all(&state.db)
        .await?;
        let devices: Vec<crate::models::Device> = sqlx::query_as(
            "SELECT d.* FROM devices d JOIN device_music_entries m ON m.device_id = d.id \
             WHERE m.entry_id = ? ORDER BY d.name, d.id",
        )
        .bind(id)
        .fetch_all(&state.db)
        .await?;
        let view = SweepView::load(state, state.music_sweep.now(), lang).await?;
        let mut lines: HashMap<i64, String> = view.phone_lines(&entry).into_iter().collect();
        let phones = devices
            .iter()
            .map(|d| PhoneRow::new(d, lines.remove(&d.id).unwrap_or_default(), Some(entry.id)))
            .collect();
        let storytel = entry.source == "storytel";
        let spotify = entry.source == "spotify";
        let spotify_context = spotify
            && view
                .listings
                .get(&entry.id)
                .is_some_and(|l| l.spotify_mode.as_deref() == Some("context"));
        let spotify_ref = entry
            .target
            .as_deref()
            .filter(|_| spotify)
            .and_then(crate::spotify::parse_target);
        let spotify_artist = spotify_ref
            .as_ref()
            .is_some_and(|r| r.kind == crate::spotify::LinkKind::Artist);
        let spotify_link = spotify_ref.map(|r| r.open_url());
        let stored_books = storytel_books(&state.db, id).await?;
        let form = entered.form.unwrap_or_else(|| EntryForm {
            name: entry.name.clone(),
            category: entry.category_id,
            order: entry.play_order.clone(),
            cache: entry.cache,
            resume: entry.resume,
            books: stored_books,
            error: None,
            error_field: "",
        });
        let file_rows = files
            .iter()
            .map(|f| {
                let detail = [
                    f.track_no.map(|t| {
                        crate::i18n::t_params(lang, "music.entry.track", &[("n", &t.to_string())])
                    }),
                    f.artist.clone(),
                    f.album.clone(),
                    duration_text(f.duration_ms),
                    Some(music::megabytes(lang, f.size)),
                    Some(f.original_name.clone()),
                ]
                .into_iter()
                .flatten()
                .collect::<Vec<_>>()
                .join(" · ");
                FileRow {
                    id: f.id,
                    title: f.display_title(),
                    detail,
                    missing: f.missing,
                    art: f.art_hash.clone(),
                }
            })
            .collect();
        Ok(EntryTemplate {
            lang,
            title: entry.name.clone(),
            kind: music::kind_key(&entry.source, entry.target.as_deref()),
            own: entry.source == "own",
            storytel,
            storytel_series: storytel_series(&entry),
            spotify,
            spotify_context,
            spotify_artist,
            spotify_link,
            list_title: list_title(&entry),
            form,
            categories,
            orders: ORDERS.to_vec(),
            caches: if storytel {
                storytel_caches(lang, entry.cache)
            } else {
                cache_choices(lang, entry.cache)
            },
            file_count: files.len() as i64,
            files: file_rows,
            max_files: MAX_FILES_PER_ENTRY,
            phones,
            upload_problems: entered.upload_problems,
            upload_saved: entered.upload_saved,
            cover_error: entered.cover_error,
            sweep: view.card(&entry),
            source_cover: view.source_cover(entry.id),
            entry,
        })
    }
    .await;
    match page {
        Ok(page) => (status, Html(page.render().unwrap())).into_response(),
        Err(err) => server_error(lang, err, "couldn't load a music entry's page"),
    }
}

/// A Storytel entry's "Bøker på telefonen" (design 158 D13, D14): RSS's choices in book words -
/// "Ingen", "1 bok", "3 bøker", ..., "Alle bøker" - plus its own value when it is none of them (an
/// import keeps the Vibb box's).
fn storytel_caches(lang: Lang, stored: i64) -> Vec<(i64, String)> {
    let mut caches: Vec<(i64, String)> = CACHE_CHOICES
        .iter()
        .map(|value| {
            let label = match value {
                0 => crate::i18n::t(lang, "music.cache.none").to_string(),
                -1 => crate::i18n::t(lang, "music.cache.all_books").to_string(),
                n => crate::i18n::t_count(lang, "music.cache.books", *n, &[]),
            };
            (*value, label)
        })
        .collect();
    if !music::valid_cache(stored) {
        caches.push((
            stored,
            crate::i18n::t_params(lang, "music.cache.from_vibb", &[("n", &stored.to_string())]),
        ));
    }
    caches
}

/// A Storytel series entry's "Fra Storytel" (design 158 D1): `shelf` (the family's shelf, the
/// default) or `series` (Storytel's whole series list). Read where it is used: it is no
/// `MusicEntry` field, so the phones' library never carries it.
async fn storytel_books(db: &sqlx::SqlitePool, id: i64) -> Result<String, sqlx::Error> {
    sqlx::query_scalar("SELECT storytel_books FROM music_entries WHERE id = ?")
        .bind(id)
        .fetch_one(db)
        .await
}

/// Whether a Storytel target is a series (the only kind "Fra Storytel" applies to).
fn storytel_series(entry: &MusicEntry) -> bool {
    entry.source == "storytel"
        && entry
            .target
            .as_deref()
            .and_then(crate::storytel::parse_target)
            .is_some_and(|(kind, _)| kind == crate::storytel::TargetKind::Series)
}

/// `POST /music/entries/{id}`: name, category, play order and offline depth (not for own files:
/// always in order, always all) and resume; for a Storytel series "Fra Storytel" (`books`: `shelf`
/// or `series`, kept without the field; a change lists the entry again at once, design 158 D6).
pub async fn save_entry(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<FormMap>,
) -> Response {
    let entry = match load_entry(&state.db, id).await {
        Ok(Some(entry)) => entry,
        Ok(None) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.music_entry_not_found");
        }
        Err(err) => return server_error(lang, err, "music entry lookup failed"),
    };
    let own = entry.source == "own";
    let spotify = entry.source == "spotify";
    let name_text = field(&form, "name");
    let category = field(&form, "category").trim().parse::<i64>().unwrap_or(-1);
    // A Spotify entry in context mode has no order select (Spotify picks it, design 26c §3.3).
    let order = if own || (spotify && !form.contains_key("order")) {
        entry.play_order.clone()
    } else {
        field(&form, "order")
    };
    let cache = if own {
        -1
    } else if spotify {
        // Spotify streams: nothing is kept offline (design 26c §3.2).
        0
    } else {
        field(&form, "cache")
            .trim()
            .parse::<i64>()
            .unwrap_or(i64::MIN)
    };
    let stored_books = match storytel_books(&state.db, id).await {
        Ok(books) => books,
        Err(err) => return server_error(lang, err, "music entry lookup failed"),
    };
    // Design 158 D5: without the field the stored value; anything but the two words is refused.
    // A non-series entry has no such field: whatever is posted is ignored (code QA L4).
    let posted_books = form
        .get("books")
        .map(|v| v.trim().to_string())
        .filter(|_| storytel_series(&entry));
    let books_ok = matches!(posted_books.as_deref(), None | Some("shelf" | "series"));
    let books = posted_books
        .clone()
        .filter(|_| books_ok)
        .unwrap_or_else(|| stored_books.clone());
    let resume = form.get("resume").is_some_and(|v| v == "on");
    let refuse = |error: String, error_field: &'static str| EntryEntered {
        form: Some(EntryForm {
            name: name_text.clone(),
            category,
            order: order.clone(),
            cache,
            resume,
            books: books.clone(),
            error: Some(error),
            error_field,
        }),
        ..Default::default()
    };
    let Some(name) = music::clean_name(&name_text, MAX_NAME_CHARS) else {
        let entered = refuse(name_refusal(lang), "name");
        return render_entry(&state, id, StatusCode::BAD_REQUEST, entered, lang).await;
    };
    if !books_ok {
        let entered = refuse(
            crate::i18n::t(lang, "music.error.pick_books").to_string(),
            "books",
        );
        return render_entry(&state, id, StatusCode::BAD_REQUEST, entered, lang).await;
    }
    let category_exists: bool =
        match sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM music_categories WHERE id = ?)")
            .bind(category)
            .fetch_one(&state.db)
            .await
        {
            Ok(exists) => exists,
            Err(err) => return server_error(lang, err, "music category lookup failed"),
        };
    if !category_exists {
        let entered = refuse(
            crate::i18n::t(lang, "music.error.pick_category").to_string(),
            "category",
        );
        return render_entry(&state, id, StatusCode::BAD_REQUEST, entered, lang).await;
    }
    if !music::valid_order(&order) {
        let entered = refuse(
            crate::i18n::t(lang, "music.error.pick_order").to_string(),
            "order",
        );
        return render_entry(&state, id, StatusCode::BAD_REQUEST, entered, lang).await;
    }
    // One of the choices, or the value it already has (an import keeps the Vibb box's, 21a).
    if !own && !spotify && !music::valid_cache(cache) && cache != entry.cache {
        let entered = refuse(
            crate::i18n::t(lang, "error.music_pick_offline").to_string(),
            "cache",
        );
        return render_entry(&state, id, StatusCode::BAD_REQUEST, entered, lang).await;
    }
    let updated = sqlx::query(
        "UPDATE music_entries SET name = ?, category_id = ?, play_order = ?, cache = ?, \
         resume = ?, storytel_books = ? WHERE id = ?",
    )
    .bind(&name)
    .bind(category)
    .bind(&order)
    .bind(cache)
    .bind(resume)
    .bind(&books)
    .bind(id)
    .execute(&state.db)
    .await;
    if let Err(err) = updated {
        return server_error(lang, err, "couldn't save a music entry");
    }
    if books != stored_books {
        // Design 158 D6: the new list at once (no Check now spent; that one then waits its 15
        // minutes) - but within Check now's own limit (code QA L3): while it is blocked, the change
        // is saved and lists at the entry's next check.
        let now = state.music_sweep.now();
        let relist = match crate::music_sweep::check_now_blocked_until(&state.db, id, now).await {
            Ok(blocked) => blocked.is_none(),
            Err(err) => return server_error(lang, err, "music check lookup failed"),
        };
        if relist {
            if let Err(err) = crate::music_sweep::request_relist(&state.db, id, now).await {
                return server_error(lang, err, "couldn't list a music entry again");
            }
            state.music_sweep.wake();
        }
    } else if order != entry.play_order {
        // An NRK series' window follows its order: the refill shouldn't wait (QA 1c #10).
        state.music_sweep.wake();
    }
    nudge(
        &state,
        &music::phones_with_entry(&state.db, id)
            .await
            .unwrap_or_default(),
    );
    let detail = if storytel_series(&entry) {
        security::Detail::words(
            "security.detail.music.entry_changed_series",
            &[
                ("id", &id.to_string()),
                ("name", &name),
                ("order", &order.to_string()),
                ("cache", &cache.to_string()),
                ("resume", &resume.to_string()),
                ("books", &books),
            ],
        )
    } else {
        security::Detail::words(
            "security.detail.music.entry_changed",
            &[
                ("id", &id.to_string()),
                ("name", &name),
                ("order", &order.to_string()),
                ("cache", &cache.to_string()),
                ("resume", &resume.to_string()),
            ],
        )
    };
    log_event(
        &state,
        &admin,
        "music_entry_changed",
        detail.with_facts(format!("entry {id}")),
    )
    .await;
    Redirect::to(&format!("/music/entries/{id}#settings")).into_response()
}

/// `POST /music/entries/{id}/delete`: the entry, its ticks, its own files (rows and disk) and
/// covers nothing else uses.
pub async fn delete_entry(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
) -> Response {
    let entry = match load_entry(&state.db, id).await {
        Ok(Some(entry)) => entry,
        Ok(None) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.music_entry_not_found");
        }
        Err(err) => return server_error(lang, err, "music entry lookup failed"),
    };
    let phones = match music::phones_with_entry(&state.db, id).await {
        Ok(phones) => phones,
        Err(err) => return server_error(lang, err, "music entry lookup failed"),
    };
    if let Err(err) = sqlx::query("DELETE FROM music_entries WHERE id = ?")
        .bind(id)
        .execute(&state.db)
        .await
    {
        return server_error(lang, err, "couldn't delete a music entry");
    }
    tokio::fs::remove_dir_all(state.music_files_dir.join(id.to_string()))
        .await
        .ok();
    MUSIC_COVERS.prune(&state.db, &state.music_cover_dir).await;
    // Its items went with it (cascade): so did their episode pictures (design 27 §1.4).
    crate::photos::MUSIC_ART
        .prune(&state.db, &state.music_art_dir)
        .await;
    nudge(&state, &phones);
    log_event(
        &state,
        &admin,
        "music_entry_deleted",
        facts(format!("entry {id}: {}", entry.name)),
    )
    .await;
    Redirect::to("/music#entries").into_response()
}

/// `POST /music/entries/{id}/cover` (multipart `cover`): the parent's cover, square, at most 512 px,
/// no metadata (`photos::process`), in the music cover store.
pub async fn upload_cover(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    mut multipart: Multipart,
) -> Response {
    match load_entry(&state.db, id).await {
        Ok(Some(_)) => {}
        Ok(None) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.music_entry_not_found");
        }
        Err(err) => return server_error(lang, err, "music entry lookup failed"),
    }
    let refuse = |message: &str| EntryEntered {
        cover_error: Some(message.to_string()),
        ..Default::default()
    };
    let mut image = None;
    loop {
        match multipart.next_field().await {
            Ok(Some(field)) if field.name() == Some("cover") => match field.bytes().await {
                Ok(bytes) => image = Some(bytes),
                Err(_) => {
                    let entered = refuse(&photos::PhotoError::TooLarge.text(lang));
                    return render_entry(&state, id, StatusCode::BAD_REQUEST, entered, lang).await;
                }
            },
            Ok(Some(_)) => {}
            Ok(None) => break,
            Err(_) => {
                let entered = refuse(&photos::PhotoError::TooLarge.text(lang));
                return render_entry(&state, id, StatusCode::BAD_REQUEST, entered, lang).await;
            }
        }
    }
    let Some(bytes) = image else {
        let entered = refuse(&photos::PhotoError::Empty.text(lang));
        return render_entry(&state, id, StatusCode::BAD_REQUEST, entered, lang).await;
    };
    let processed = match photos::process_limited(bytes, Shape::Square).await {
        Ok(processed) => processed,
        Err(err) => {
            return render_entry(
                &state,
                id,
                StatusCode::BAD_REQUEST,
                refuse(&err.text(lang)),
                lang,
            )
            .await;
        }
    };
    let result = {
        let _files = MUSIC_COVERS.lock().await;
        if let Err(err) = photos::store(&state.music_cover_dir, &processed).await {
            return server_error(lang, err, "couldn't store a music cover");
        }
        sqlx::query("UPDATE music_entries SET cover_hash = ? WHERE id = ?")
            .bind(&processed.hash)
            .bind(id)
            .execute(&state.db)
            .await
    };
    MUSIC_COVERS.prune(&state.db, &state.music_cover_dir).await;
    if let Err(err) = result {
        return server_error(lang, err, "couldn't save a music cover");
    }
    nudge(
        &state,
        &music::phones_with_entry(&state.db, id)
            .await
            .unwrap_or_default(),
    );
    log_event(
        &state,
        &admin,
        "music_cover_changed",
        facts(format!("entry {id}")),
    )
    .await;
    Redirect::to(&format!("/music/entries/{id}#cover")).into_response()
}

/// `POST /music/entries/{id}/cover/remove`: back to the source's art (or an own file's).
pub async fn remove_cover(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
) -> Response {
    let updated = sqlx::query("UPDATE music_entries SET cover_hash = NULL WHERE id = ?")
        .bind(id)
        .execute(&state.db)
        .await;
    match updated {
        Ok(result) if result.rows_affected() == 0 => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.music_entry_not_found");
        }
        Ok(_) => {}
        Err(err) => return server_error(lang, err, "couldn't remove a music cover"),
    }
    MUSIC_COVERS.prune(&state.db, &state.music_cover_dir).await;
    nudge(
        &state,
        &music::phones_with_entry(&state.db, id)
            .await
            .unwrap_or_default(),
    );
    log_event(
        &state,
        &admin,
        "music_cover_changed",
        security::Detail::words(
            "security.detail.music.cover_removed",
            &[("id", &id.to_string())],
        )
        .with_facts(format!("entry {id}")),
    )
    .await;
    Redirect::to(&format!("/music/entries/{id}#cover")).into_response()
}

/// A temp file deleted on drop unless kept (an error, a cut-off upload, a dropped request).
struct TempFile {
    path: PathBuf,
    keep: bool,
}

impl Drop for TempFile {
    fn drop(&mut self) {
        if !self.keep {
            let _ = std::fs::remove_file(&self.path);
        }
    }
}

enum ReceiveError {
    /// The upload stopped half-way (the rest of the request is unusable).
    CutOff,
    TooBig,
    Empty,
    /// The data disk would get below [MIN_FREE_BYTES] (qa-21-step1-code #5).
    NoSpace,
    Disk(String),
}

/// How often (bytes written) an upload looks at the free space again.
const DISK_CHECK_BYTES: u64 = 64 * 1024 * 1024;

/// Stops an upload before it takes the data disk below `floor` (qa-21-step1-code #5): the free
/// space is looked at before the first byte and again every [DISK_CHECK_BYTES], so two uploads at
/// once or a file bigger than what's left stop too - the SQLite database shares that disk. A catalog
/// app's manual upload streams through it too (`tracked_apps::upload_tracked_app_release`).
pub(crate) struct DiskGuard<'a> {
    dir: &'a FsPath,
    floor: u64,
    next_check: u64,
}

/// [DiskGuard::check]'s answer when the disk would get below its floor.
#[derive(Debug, PartialEq, Eq)]
pub(crate) struct NoSpace;

impl From<NoSpace> for ReceiveError {
    fn from(_: NoSpace) -> Self {
        ReceiveError::NoSpace
    }
}

impl<'a> DiskGuard<'a> {
    pub(crate) fn new(dir: &'a FsPath, floor: u64) -> Self {
        DiskGuard {
            dir,
            floor,
            next_check: 0,
        }
    }

    /// `written` = bytes of this file written so far.
    pub(crate) fn check(&mut self, written: u64) -> Result<(), NoSpace> {
        if written < self.next_check {
            return Ok(());
        }
        self.next_check = written + DISK_CHECK_BYTES;
        match music::free_bytes(self.dir) {
            Some(free) if free >= self.floor => Ok(()),
            _ => Err(NoSpace),
        }
    }
}

/// Streams one multipart file to `<dir>/<random>.part`, hashing it as it goes; nothing is held in
/// memory beyond one chunk. Stops (the temp file goes) when the disk gets below `floor`.
async fn receive(
    file_field: &mut Field<'_>,
    dir: &FsPath,
    floor: u64,
) -> Result<(TempFile, u64, String), ReceiveError> {
    let mut guard = DiskGuard::new(dir, floor);
    guard.check(0)?;
    let temp = TempFile {
        path: dir.join(format!("{}.part", random_name())),
        keep: false,
    };
    let mut out = tokio::fs::File::create(&temp.path)
        .await
        .map_err(|e| ReceiveError::Disk(e.to_string()))?;
    let mut digest = Sha256::new();
    let mut size: u64 = 0;
    while let Some(chunk) = file_field.chunk().await.map_err(|_| ReceiveError::CutOff)? {
        size += chunk.len() as u64;
        if size > MAX_FILE_BYTES {
            return Err(ReceiveError::TooBig);
        }
        guard.check(size)?;
        digest.update(&chunk);
        out.write_all(&chunk)
            .await
            .map_err(|e| ReceiveError::Disk(e.to_string()))?;
    }
    if size == 0 {
        return Err(ReceiveError::Empty);
    }
    out.flush()
        .await
        .and(out.sync_all().await)
        .map_err(|e| ReceiveError::Disk(e.to_string()))?;
    Ok((temp, size, hex::encode(digest.finalize())))
}

/// What became of one received own file.
#[derive(Debug, PartialEq, Eq)]
enum Kept {
    Added(i64),
    /// A missing file of the entry with the same content, back in place (its id and path kept).
    Restored(i64),
    /// The entry already has this file.
    Duplicate,
    /// The entry holds [MAX_FILES_PER_ENTRY] files.
    Full,
    Failed,
}

/// Keeps one received own file of entry `entry_id` (`temp` read by lofty as `tags`):
/// - a **missing** file of the entry with the same SHA-256 is restored in place - same id and
///   path, so the phones' copies and handover marks stay valid (qa-21-step1-code #2);
/// - the same content already present is refused;
/// - anything else is added, unless the entry is full (checked in the INSERT itself, #6).
///
/// The file is renamed into place before its row is written; a failed row write removes it again
/// (so does an entry deleted meanwhile: the foreign key refuses the row, or the rename finds no
/// directory).
#[allow(clippy::too_many_arguments)]
async fn keep_upload(
    state: &AppState,
    entry_id: i64,
    mut temp: TempFile,
    size: u64,
    sha256: &str,
    original: &str,
    tags: &music::AudioTags,
) -> Kept {
    // (id, path, missing, art_hash) of a file of this entry with the same content.
    type Same = (i64, String, bool, Option<String>);
    let existing: Result<Option<Same>, sqlx::Error> = sqlx::query_as(
        "SELECT id, path, missing, art_hash FROM music_files \
             WHERE entry_id = ? AND sha256 = ? ORDER BY missing DESC, id LIMIT 1",
    )
    .bind(entry_id)
    .bind(sha256)
    .fetch_optional(&state.db)
    .await;
    let existing = match existing {
        Ok(existing) => existing,
        Err(err) => {
            tracing::error!(%err, "music file lookup failed");
            return Kept::Failed;
        }
    };
    let art = async {
        match tags.picture.clone() {
            Some(picture) => photos::process_limited(picture.into(), Shape::Square)
                .await
                .ok(),
            None => None,
        }
    };
    match existing {
        Some((_, _, false, _)) => Kept::Duplicate,
        Some((file_id, path, true, art_hash)) => {
            let Some(final_path) = music::file_path(&state.music_files_dir, &path) else {
                return Kept::Failed;
            };
            if let Some(parent) = final_path.parent() {
                tokio::fs::create_dir_all(parent).await.ok();
            }
            if let Err(err) = tokio::fs::rename(&temp.path, &final_path).await {
                tracing::error!(%err, "couldn't put a restored music file back");
                return Kept::Failed;
            }
            temp.keep = true;
            // Its embedded art too, when the cover was lost with the rest.
            let art = if art_hash.is_none() { art.await } else { None };
            let _covers = MUSIC_COVERS.lock().await;
            let new_art = match &art {
                Some(processed) => photos::store(&state.music_cover_dir, processed)
                    .await
                    .ok()
                    .map(|()| processed.hash.clone()),
                None => None,
            };
            let updated = sqlx::query(
                "UPDATE music_files SET missing = 0, art_hash = COALESCE(art_hash, ?) WHERE id = ?",
            )
            .bind(&new_art)
            .bind(file_id)
            .execute(&state.db)
            .await;
            match updated {
                Ok(result) if result.rows_affected() == 1 => Kept::Restored(file_id),
                Ok(_) => {
                    tokio::fs::remove_file(&final_path).await.ok();
                    Kept::Failed
                }
                Err(err) => {
                    tracing::error!(%err, "couldn't restore a music file's row");
                    tokio::fs::remove_file(&final_path).await.ok();
                    Kept::Failed
                }
            }
        }
        None => {
            let stored_name = format!("{}.{}", random_name(), tags.ext);
            let dir = state.music_files_dir.join(entry_id.to_string());
            let final_path = dir.join(&stored_name);
            if let Err(err) = tokio::fs::rename(&temp.path, &final_path).await {
                tracing::error!(%err, "couldn't move an uploaded music file into place");
                return Kept::Failed;
            }
            temp.keep = true;
            let art = art.await;
            let inserted: Result<Option<i64>, sqlx::Error> = {
                let _covers = MUSIC_COVERS.lock().await;
                let art_hash = match &art {
                    Some(processed) => photos::store(&state.music_cover_dir, processed)
                        .await
                        .ok()
                        .map(|()| processed.hash.clone()),
                    None => None,
                };
                sqlx::query_scalar(
                    "INSERT INTO music_files (entry_id, path, original_name, size, sha256, title, \
                     artist, album, track_no, duration_ms, art_hash, sort) \
                     SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0 \
                     WHERE (SELECT COUNT(*) FROM music_files WHERE entry_id = ?) < ? RETURNING id",
                )
                .bind(entry_id)
                .bind(format!("{entry_id}/{stored_name}"))
                .bind(original)
                .bind(i64::try_from(size).unwrap_or(i64::MAX))
                .bind(sha256)
                .bind(&tags.title)
                .bind(&tags.artist)
                .bind(&tags.album)
                .bind(tags.track_no)
                .bind(tags.duration_ms)
                .bind(&art_hash)
                .bind(entry_id)
                .bind(MAX_FILES_PER_ENTRY)
                .fetch_optional(&state.db)
                .await
            };
            match inserted {
                Ok(Some(file_id)) => Kept::Added(file_id),
                Ok(None) => {
                    tokio::fs::remove_file(&final_path).await.ok();
                    Kept::Full
                }
                Err(err) => {
                    tracing::error!(%err, "couldn't store an own music file");
                    tokio::fs::remove_file(&final_path).await.ok();
                    Kept::Failed
                }
            }
        }
    }
}

/// The browser's file name, reduced to its last component and cut to 200 characters.
fn original_name(name: Option<&str>) -> String {
    let name = name.unwrap_or("");
    let last = name.rsplit(['/', '\\']).next().unwrap_or(name);
    last.chars()
        .filter(|c| !c.is_control())
        .take(200)
        .collect::<String>()
        .trim()
        .to_string()
}

/// Removes own files (rows, disk) - after an upload pushed a phone's library over the limit.
async fn remove_files(state: &AppState, ids: &[i64]) {
    for id in ids {
        let path: Option<String> = sqlx::query_scalar("SELECT path FROM music_files WHERE id = ?")
            .bind(id)
            .fetch_optional(&state.db)
            .await
            .ok()
            .flatten();
        sqlx::query("DELETE FROM music_files WHERE id = ?")
            .bind(id)
            .execute(&state.db)
            .await
            .ok();
        if let Some(path) = path.and_then(|p| music::file_path(&state.music_files_dir, &p)) {
            tokio::fs::remove_file(path).await.ok();
        }
    }
}

/// `POST /music/entries/{id}/files` (multipart, repeated `file`): own files, each streamed to disk
/// (`.part`, hashed on the way, at most 1 GB, refused below 1 GB free), read with lofty by content
/// (mp3/m4a/m4b/ogg/opus/flac/wav, anything else deleted and listed), its tags and embedded art
/// kept. A file that would make a phone's library too big (QA #4) is taken back. Back to `#files`;
/// with problems, the page (400) lists them next to how many were saved.
pub async fn upload_files(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    mut multipart: Multipart,
) -> Response {
    let entry = match load_entry(&state.db, id).await {
        Ok(Some(entry)) => entry,
        Ok(None) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.music_entry_not_found");
        }
        Err(err) => return server_error(lang, err, "music entry lookup failed"),
    };
    if entry.source != "own" {
        // Its page has no upload form: only a hand-made request gets here.
        return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.music_own_only");
    }
    let dir = state.music_files_dir.join(id.to_string());
    if let Err(err) = tokio::fs::create_dir_all(&dir).await {
        return server_error(lang, err, "couldn't create a music file directory");
    }
    let mut added: Vec<i64> = Vec::new();
    let mut restored: Vec<i64> = Vec::new();
    let mut problems: Vec<String> = Vec::new();
    // "<file>: <what>" in the reader's language.
    let problem = |key: &str, original: &str, params: &[(&str, &str)]| {
        let mut all = params.to_vec();
        all.push(("file", original));
        crate::i18n::t_params(lang, key, &all)
    };
    loop {
        let mut file_field = match multipart.next_field().await {
            Ok(Some(file_field)) => file_field,
            Ok(None) => break,
            Err(_) => {
                problems.push(crate::i18n::t(lang, "music.upload.stopped").to_string());
                break;
            }
        };
        if file_field.name() != Some("file") {
            continue;
        }
        let original = original_name(file_field.file_name());
        if original.is_empty() {
            continue; // the empty part a browser sends when no file was chosen
        }
        let (temp, size, sha256) = match receive(&mut file_field, &dir, MIN_FREE_BYTES).await {
            Ok(received) => received,
            Err(ReceiveError::CutOff) => {
                problems.push(problem("music.upload.file_stopped", &original, &[]));
                break;
            }
            Err(ReceiveError::TooBig) => {
                problems.push(problem(
                    "music.upload.too_big",
                    &original,
                    &[("gb", &(MAX_FILE_BYTES / 1_000_000_000).to_string())],
                ));
                continue;
            }
            Err(ReceiveError::Empty) => {
                problems.push(problem("music.upload.empty", &original, &[]));
                continue;
            }
            Err(ReceiveError::NoSpace) => {
                problems.push(problem(
                    "music.upload.no_space",
                    &original,
                    &[("gb", &(MIN_FREE_BYTES / 1_000_000_000).to_string())],
                ));
                break;
            }
            Err(ReceiveError::Disk(err)) => {
                tracing::error!(%err, "couldn't write an uploaded music file");
                problems.push(problem("music.upload.disk", &original, &[]));
                break;
            }
        };
        let tags = {
            let path = temp.path.clone();
            let name = original.clone();
            tokio::task::spawn_blocking(move || music::read_audio(&path, &name))
                .await
                .ok()
                .flatten()
        };
        let Some(tags) = tags else {
            problems.push(problem("music.upload.not_audio", &original, &[]));
            continue;
        };
        match keep_upload(&state, id, temp, size, &sha256, &original, &tags).await {
            Kept::Added(file_id) => added.push(file_id),
            Kept::Restored(file_id) => restored.push(file_id),
            Kept::Duplicate => problems.push(problem("music.upload.duplicate", &original, &[])),
            Kept::Full => problems.push(problem(
                "music.upload.full",
                &original,
                &[("max", &MAX_FILES_PER_ENTRY.to_string())],
            )),
            Kept::Failed => problems.push(problem("music.upload.failed", &original, &[])),
        }
    }
    if let Err(err) = music::resort_files(&state.db, id).await {
        tracing::error!(%err, "couldn't sort an entry's files");
    }
    // QA #4: no phone's library may pass the limit - the new files go again if one would.
    let phones = music::phones_with_entry(&state.db, id)
        .await
        .unwrap_or_default();
    if !added.is_empty() {
        for phone in &phones {
            let too_big =
                match music::cached_library(&state.db, &state.music_libraries, *phone).await {
                    Ok(library) => library.is_some_and(|l| l.json.len() > MAX_LIBRARY_BYTES),
                    Err(err) => {
                        tracing::error!(%err, "couldn't check a phone's library size");
                        true
                    }
                };
            if too_big {
                remove_files(&state, &added).await;
                music::resort_files(&state.db, id).await.ok();
                problems.push(crate::i18n::t_count(
                    lang,
                    "music.upload.library_too_big",
                    added.len() as i64,
                    &[("mb", &(MAX_LIBRARY_BYTES / 1_000_000).to_string())],
                ));
                added.clear();
                break;
            }
        }
    }
    MUSIC_COVERS.prune(&state.db, &state.music_cover_dir).await;
    if !added.is_empty() || !restored.is_empty() {
        nudge(&state, &phones);
        log_event(
            &state,
            &admin,
            "music_files_added",
            security::Detail::counted(
                "security.detail.music.files_added",
                added.len() as i64,
                &[
                    ("id", &id.to_string()),
                    ("restored", &restored.len().to_string()),
                ],
            )
            .with_facts(format!("entry {id}")),
        )
        .await;
    }
    if problems.is_empty() {
        return Redirect::to(&format!("/music/entries/{id}#files")).into_response();
    }
    let entered = EntryEntered {
        upload_problems: problems,
        upload_saved: added.len() + restored.len(),
        ..Default::default()
    };
    render_entry(&state, id, StatusCode::BAD_REQUEST, entered, lang).await
}

/// `POST /music/entries/{id}/files/{file_id}/delete`.
pub async fn delete_file(
    State(state): State<AppState>,
    lang: Lang,
    Path((id, file_id)): Path<(i64, i64)>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
) -> Response {
    let row: Option<(String, String)> = match sqlx::query_as(
        "SELECT path, original_name FROM music_files WHERE id = ? AND entry_id = ?",
    )
    .bind(file_id)
    .bind(id)
    .fetch_optional(&state.db)
    .await
    {
        Ok(row) => row,
        Err(err) => return server_error(lang, err, "music file lookup failed"),
    };
    let Some((path, name)) = row else {
        return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.music_file_not_found");
    };
    // Back to where the parent was (qa-21-step1-code #8): the next file in the list, else the one
    // before, else the card.
    let neighbours: Vec<i64> =
        sqlx::query_scalar("SELECT id FROM music_files WHERE entry_id = ? ORDER BY sort, id")
            .bind(id)
            .fetch_all(&state.db)
            .await
            .unwrap_or_default();
    let anchor = neighbours
        .iter()
        .position(|f| *f == file_id)
        .and_then(|at| {
            neighbours
                .get(at + 1)
                .or_else(|| at.checked_sub(1).and_then(|b| neighbours.get(b)))
        })
        .map_or_else(|| "files".to_string(), |next| format!("file-{next}"));
    if let Err(err) = sqlx::query("DELETE FROM music_files WHERE id = ?")
        .bind(file_id)
        .execute(&state.db)
        .await
    {
        return server_error(lang, err, "couldn't delete a music file");
    }
    if let Some(path) = music::file_path(&state.music_files_dir, &path) {
        tokio::fs::remove_file(path).await.ok();
    }
    music::resort_files(&state.db, id).await.ok();
    MUSIC_COVERS.prune(&state.db, &state.music_cover_dir).await;
    nudge(
        &state,
        &music::phones_with_entry(&state.db, id)
            .await
            .unwrap_or_default(),
    );
    log_event(
        &state,
        &admin,
        "music_file_deleted",
        facts(format!("entry {id}: {name}")),
    )
    .await;
    Redirect::to(&format!("/music/entries/{id}#{anchor}")).into_response()
}

/// `GET /music-covers/{hash}` (session): a cover for the parent's pages. The name is the JPEG's
/// SHA-256 (`photos::store` never rewrites a file), so a new cover is a new URL: cached for good,
/// as the contact photos and the avatars.
pub async fn view_cover(State(state): State<AppState>, Path(hash): Path<String>) -> Response {
    let Some(path) = photos::path_for(&state.music_cover_dir, &hash) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    match tokio::fs::read(&path).await {
        Ok(bytes) => (
            [
                (header::CONTENT_TYPE, "image/jpeg"),
                (
                    header::CACHE_CONTROL,
                    "private, max-age=31536000, immutable",
                ),
            ],
            bytes,
        )
            .into_response(),
        Err(_) => StatusCode::NOT_FOUND.into_response(),
    }
}

// ------------------------------------------------------------------------------------------------
// The sweep on the cards (design 21b §3)
// ------------------------------------------------------------------------------------------------

/// "9 Oct" (nb "9. okt."), the local date without its year.
fn day_text(zone: &crate::display_time::Zone, time: DateTime<Utc>) -> String {
    let day = zone.local(time).date_naive();
    crate::i18n::t_params(
        zone.lang(),
        "time.date",
        &[
            ("day", &chrono::Datelike::day(&day).to_string()),
            ("month", &zone.month_name(day)),
        ],
    )
}

/// "just now", "5 min ago", "2 h ago", "3 days ago" (in the zone's language).
fn ago(zone: &crate::display_time::Zone, time: DateTime<Utc>, now: DateTime<Utc>) -> String {
    use crate::i18n::{t, t_count, t_params};
    let lang = zone.lang();
    let minutes = (now - time).num_minutes().max(0);
    match minutes {
        0 => t(lang, "time.just_now").to_string(),
        1..=59 => t_params(lang, "time.min_ago", &[("n", &minutes.to_string())]),
        60..=2879 => t_params(lang, "time.h_ago", &[("n", &(minutes / 60).to_string())]),
        _ => t_count(lang, "music.days_ago", minutes / 1440, &[]),
    }
}

/// What the cards need from the sweep, read with a few aggregate queries (design 21b §3: 200
/// cards on a Pi Zero).
struct SweepView {
    now: DateTime<Utc>,
    /// Times in the Phone Setup zone (design 31 M4).
    zone: crate::display_time::Zone,
    current: Option<i64>,
    listings: HashMap<i64, crate::music_sweep::Listing>,
    /// Entry -> the newest listed item's title and date.
    newest: HashMap<i64, (Option<String>, Option<String>)>,
    /// Entry -> how many listed items have their own picture (design 27 §1.5).
    with_art: HashMap<i64, i64>,
    /// Entry -> its schedule and how many due entries come before it.
    schedule: HashMap<i64, (crate::music_sweep::Scheduled, usize)>,
    /// Entry -> the phones with it ticked (id, name), by name.
    phones: HashMap<i64, Vec<(i64, String)>>,
    /// Phone -> its last music report and when it came.
    reports: HashMap<i64, (music::MusicState, Option<DateTime<Utc>>)>,
    /// Check now is blocked for every entry until then (the hourly and daily limits).
    check_block: Option<DateTime<Utc>>,
    /// A Storytel login is stored, and the phones whose Storytel switch is off: the library's gate
    /// (design 26b §2.7) for the per-phone lines and the phone count (QA L2 of 2b).
    storytel_stored: bool,
    storytel_off: HashSet<i64>,
    /// A Spotify app is set up, the phones that play as an account (phone -> the account's
    /// name) and every account's name (the reader line): the Spotify gate (design 26c §3.6).
    spotify_configured: bool,
    spotify_bound: HashMap<i64, String>,
    spotify_accounts: HashMap<i64, String>,
    /// `SPOTIFY_ARTIST_ALBUMS` (design 26c §3.3): an artist in context mode was refused its albums.
    spotify_artist_albums: bool,
}

impl SweepView {
    async fn load(
        state: &AppState,
        now: DateTime<Utc>,
        lang: Lang,
    ) -> Result<SweepView, sqlx::Error> {
        use crate::music_sweep::{self as sweep, parse_stamp};
        // Before the rows: a check that ends while they are read still shows (QA 1c #18).
        let current = state.music_sweep.current();
        let listings: HashMap<i64, sweep::Listing> =
            sqlx::query_as::<_, sweep::Listing>("SELECT * FROM music_listings")
                .fetch_all(&state.db)
                .await?
                .into_iter()
                .map(|l| (l.entry_id, l))
                .collect();
        let newest: HashMap<i64, (Option<String>, Option<String>)> =
            sqlx::query_as::<_, (i64, Option<String>, Option<String>, String)>(
                "SELECT i.entry_id, i.title, i.published_at, i.first_seen_at FROM music_items i \
                 WHERE i.state = 'ok' AND i.seq = (SELECT MAX(j.seq) FROM music_items j \
                   WHERE j.entry_id = i.entry_id AND j.state = 'ok')",
            )
            .fetch_all(&state.db)
            .await?
            .into_iter()
            .map(|(entry, title, published, seen)| (entry, (title, published.or(Some(seen)))))
            .collect();
        let with_art: HashMap<i64, i64> = sqlx::query_as::<_, (i64, i64)>(
            "SELECT entry_id, COUNT(*) FROM music_items \
             WHERE art_hash IS NOT NULL AND state != 'pending' GROUP BY entry_id",
        )
        .fetch_all(&state.db)
        .await?
        .into_iter()
        .collect();
        let mut ahead = 0;
        let schedule = sweep::schedule(&state.db, now)
            .await?
            .into_iter()
            .map(|s| {
                let position = ahead;
                if s.at <= now {
                    ahead += 1;
                }
                (s.entry_id, (s, position))
            })
            .collect();
        let mut phones: HashMap<i64, Vec<(i64, String)>> = HashMap::new();
        for (entry, device, name) in sqlx::query_as::<_, (i64, i64, String)>(
            "SELECT m.entry_id, d.id, d.name FROM device_music_entries m \
             JOIN devices d ON d.id = m.device_id ORDER BY d.name, d.id",
        )
        .fetch_all(&state.db)
        .await?
        {
            phones.entry(entry).or_default().push((device, name));
        }
        let reports = sqlx::query_as::<_, (i64, Option<String>, Option<String>)>(
            "SELECT d.id, \
               (SELECT s.music_state_json FROM device_status s WHERE s.device_id = d.id \
                ORDER BY s.reported_at DESC, s.id DESC LIMIT 1), \
               (SELECT s.reported_at FROM device_status s WHERE s.device_id = d.id \
                ORDER BY s.reported_at DESC, s.id DESC LIMIT 1) \
             FROM devices d WHERE d.id IN (SELECT device_id FROM device_music_entries)",
        )
        .fetch_all(&state.db)
        .await?
        .into_iter()
        .filter_map(|(device, json, at)| {
            let report = music::parse_music_state(json.as_deref())?;
            Some((device, (report, at.as_deref().and_then(parse_stamp))))
        })
        .collect();
        let storytel_stored: bool = sqlx::query_scalar(
            "SELECT EXISTS(SELECT 1 FROM music_storytel WHERE id = 1 AND ciphertext IS NOT NULL)",
        )
        .fetch_one(&state.db)
        .await?;
        let storytel_off: HashSet<i64> =
            sqlx::query_scalar("SELECT device_id FROM device_policy WHERE music_storytel = 0")
                .fetch_all(&state.db)
                .await?
                .into_iter()
                .collect();
        let spotify_configured = crate::spotify::app(state).await?.is_some();
        let spotify_bound: HashMap<i64, String> = sqlx::query_as::<_, (i64, String)>(
            "SELECT p.device_id, a.display_name FROM device_policy p \
             JOIN music_spotify_accounts a ON a.id = p.music_spotify_account",
        )
        .fetch_all(&state.db)
        .await?
        .into_iter()
        .collect();
        let spotify_accounts: HashMap<i64, String> = sqlx::query_as::<_, (i64, String)>(
            "SELECT id, display_name FROM music_spotify_accounts",
        )
        .fetch_all(&state.db)
        .await?
        .into_iter()
        .collect();
        Ok(SweepView {
            now,
            zone: crate::display_time::Zone::load(&state.db, lang).await,
            current,
            listings,
            newest,
            with_art,
            schedule,
            phones,
            reports,
            check_block: sweep::check_now_blocked_until(&state.db, -1, now).await?,
            storytel_stored,
            storytel_off,
            spotify_configured,
            spotify_bound,
            spotify_accounts,
            spotify_artist_albums: state.spotify.config().artist_albums,
        })
    }

    /// Why the library's gate keeps `entry` from `device` (design 26b §2.7, 26c §3.6); `None` =
    /// it is sent.
    fn gated(&self, entry: &MusicEntry, device: i64) -> Option<&'static str> {
        // A key: the phone line's "Not sent - <why>".
        match entry.source.as_str() {
            "storytel" => {
                if !self.storytel_stored {
                    return Some("music.gate.no_storytel_login");
                }
                self.storytel_off
                    .contains(&device)
                    .then_some("music.gate.storytel_off")
            }
            // As `spotify_gate!()`: the binding decides (qa-26c-step2b-code L1). Without an app a
            // bound phone still gets the entry; its line says it can't play.
            "spotify" if self.spotify_bound.contains_key(&device) => None,
            "spotify" if !self.spotify_configured => Some("music.gate.no_spotify_app"),
            "spotify" => Some("music.gate.spotify_off"),
            _ => None,
        }
    }

    /// The phones that get `entry` ("on N phones"): its ticks the gate lets through.
    fn phone_count(&self, entry: &MusicEntry) -> i64 {
        self.phones.get(&entry.id).map_or(0, |phones| {
            phones
                .iter()
                .filter(|(device, _)| self.gated(entry, *device).is_none())
                .count() as i64
        })
    }

    fn status(&self, entry: &MusicEntry) -> StatusBlock {
        use crate::i18n::{t, t_params};
        use crate::music_sweep::parse_stamp;
        let lang = self.zone.lang();
        let now = self.now;
        let block = |text: String, tone: &'static str, busy: bool| StatusBlock {
            entry_id: entry.id,
            text,
            tone,
            busy,
        };
        let listing = self.listings.get(&entry.id);
        // A check under way: its start stamp is newer than its end (a success zeroes `failures`, a
        // failure stamps `error_at`), and recent (a check a crash cut off doesn't last).
        let checking = listing.is_some_and(|l| {
            let started = l.checked_at.as_deref().and_then(parse_stamp);
            let failed = l.error_at.as_deref().and_then(parse_stamp);
            l.failures > 0
                && started.is_some_and(|at| {
                    failed.is_none_or(|f| f < at)
                        && now - at
                            < chrono::TimeDelta::minutes(crate::music_sweep::CHECKING_MINUTES)
                })
        });
        if self.current == Some(entry.id) || checking {
            return block(t(lang, "music.status.checking").to_string(), "busy", true);
        }
        let scheduled = self.schedule.get(&entry.id);
        let next_try = scheduled.map(|(s, _)| self.zone.until(s.at.max(now), now));
        // `first`: the first check, else a check.
        let waiting = |first: bool, ahead: usize| match (first, ahead) {
            (true, 0) => t(lang, "music.status.waiting_first").to_string(),
            (false, 0) => t(lang, "music.status.waiting").to_string(),
            (true, n) => t_params(
                lang,
                "music.status.waiting_first_ahead",
                &[("ahead", &n.to_string())],
            ),
            (false, n) => t_params(
                lang,
                "music.status.waiting_ahead",
                &[("ahead", &n.to_string())],
            ),
        };
        let failed = listing.filter(|l| l.failures > 0 && l.error.is_some());
        let listed = listing.and_then(|l| l.version.as_ref());
        if let Some((scheduled, ahead)) = scheduled
            && scheduled.at <= now
            && failed.is_none()
        {
            let first = match scheduled.why {
                crate::music_sweep::Why::New => true,
                _ => listed.is_none(),
            };
            return block(waiting(first, *ahead), "busy", true);
        }
        if let Some(listing) = failed {
            let code = listing.error.clone().unwrap_or_default();
            let next = next_try
                .map(|at| {
                    format!(
                        " {}",
                        t_params(lang, "music.status.next_try", &[("time", &at)])
                    )
                })
                .unwrap_or_default();
            let failed_at = listing
                .error_at
                .as_deref()
                .and_then(parse_stamp)
                .map(|at| self.zone.when(at, now))
                .unwrap_or_default();
            // Without a login the phones have dropped the entry (the gate), they keep nothing.
            let gated = entry.source == "storytel" && !self.storytel_stored;
            let text = match (listed, listing.listed_at.as_deref().and_then(parse_stamp)) {
                (Some(_), _) if gated => format!(
                    "{}{next}",
                    t_params(
                        lang,
                        "music.status.failed_gated",
                        &[
                            ("when", &failed_at),
                            (
                                "error",
                                &music::sweep_error_text(lang, &entry.source, &code)
                            ),
                        ],
                    )
                ),
                (Some(_), listed_at) => {
                    let error = music::sweep_error_text(lang, &entry.source, &code);
                    let text = match listed_at {
                        Some(listed) => t_params(
                            lang,
                            "music.status.failed_kept_from",
                            &[
                                ("when", &failed_at),
                                ("error", &error),
                                ("date", &day_text(&self.zone, listed)),
                            ],
                        ),
                        None => t_params(
                            lang,
                            "music.status.failed_kept",
                            &[("when", &failed_at), ("error", &error)],
                        ),
                    };
                    format!("{text}{next}")
                }
                (None, _) => format!(
                    "{}{next}",
                    t_params(
                        lang,
                        "music.status.unlisted",
                        &[(
                            "error",
                            &match entry.source.as_str() {
                                "storytel" => music::CheckError::Storytel(code).message(lang),
                                "spotify" => music::CheckError::Spotify(code).message(lang),
                                _ => music::CheckError::from_code(&code).message(lang),
                            }
                        )],
                    )
                ),
            };
            return block(text, "error", false);
        }
        match listing.and_then(|l| l.listed_at.as_deref().and_then(parse_stamp)) {
            Some(at) if listed.is_some() => block(
                t_params(
                    lang,
                    "music.status.checked",
                    &[("ago", &ago(&self.zone, at, now))],
                ),
                "ok",
                false,
            ),
            _ => block(waiting(true, 0), "busy", true),
        }
    }

    /// The cover the sweep fetched from the source.
    fn source_cover(&self, entry_id: i64) -> Option<String> {
        self.listings
            .get(&entry_id)
            .and_then(|l| l.cover_hash.clone())
    }

    /// The sweep part of an NRK/RSS/Storytel/Spotify card; `None` for own files.
    fn card(&self, entry: &MusicEntry) -> Option<SweepCard> {
        if !matches!(
            entry.source.as_str(),
            "nrk" | "rss" | "storytel" | "spotify"
        ) {
            return None;
        }
        if entry.source == "spotify" {
            return Some(self.spotify_card(entry));
        }
        use crate::i18n::{t_count, t_params};
        use crate::music_sweep::parse_stamp;
        let lang = self.zone.lang();
        let storytel = entry.source == "storytel";
        let listing = self.listings.get(&entry.id);
        let episodes = listing.filter(|l| l.version.is_some()).map(|l| {
            if storytel {
                // A series in reading order: its newest book is no news line (design 26b §2.3).
                return t_count(lang, "music.card.books", l.item_count, &[]);
            }
            let mut text = t_count(lang, "music.card.episodes", l.item_count, &[]);
            if let Some(count) = self.with_art.get(&entry.id).filter(|c| **c > 0) {
                text.push_str(" · ");
                text.push_str(&t_params(
                    lang,
                    "music.card.with_art",
                    &[("count", &count.to_string())],
                ));
            }
            if let Some((title, date)) = self.newest.get(&entry.id) {
                if let Some(title) = title {
                    text.push_str(" · ");
                    text.push_str(&t_params(lang, "music.card.newest", &[("title", title)]));
                }
                if let Some(date) = date.as_deref().and_then(parse_stamp) {
                    text.push_str(&format!(" · {}", day_text(&self.zone, date)));
                }
            }
            text
        });
        let count = listing.filter(|l| l.version.is_some()).map(|l| {
            let n = l.item_count.max(0);
            if storytel {
                t_count(lang, "music.card.books", n, &[])
            } else {
                t_count(lang, "music.card.episodes", n, &[])
            }
        });
        let mut notes = Vec::new();
        if let Some(listing) = listing.filter(|l| l.version.is_some()) {
            let series = entry
                .target
                .as_deref()
                .is_some_and(|t| t.contains("/serie/"));
            if listing.capped && storytel {
                // Design 158 D8: a whole series past the cap, the kept count.
                notes.push(t_params(
                    lang,
                    "music.card.capped_first_books",
                    &[("cap", &listing.item_count.to_string())],
                ));
            } else if listing.capped {
                let cap = if entry.source == "rss" {
                    crate::music_sweep::MAX_RSS_ITEMS
                } else {
                    crate::music_sweep::MAX_NRK_ITEMS
                };
                let first = listing.keep_end.as_deref() == Some("first");
                let key = match (first, series) {
                    (true, true) => "music.card.capped_first_series",
                    (true, false) => "music.card.capped_first_podcast",
                    (false, true) => "music.card.capped_newest_series",
                    (false, false) => "music.card.capped_newest_podcast",
                };
                notes.push(t_params(lang, key, &[("cap", &cap.to_string())]));
            }
            if listing.cut {
                let key = if listing.keep_end.as_deref() == Some("first") {
                    "music.card.cut_first"
                } else {
                    "music.card.cut_newest"
                };
                notes.push(t_params(
                    lang,
                    key,
                    &[("count", &listing.item_count.to_string())],
                ));
            }
        }
        // A Storytel entry offers RSS's choices in book words (design 158 D13).
        let (cache, caches) = if storytel {
            (entry.cache, storytel_caches(lang, entry.cache))
        } else {
            (entry.cache, cache_choices(lang, entry.cache))
        };
        Some(SweepCard {
            source_title: listing
                .and_then(|l| l.title.clone())
                .filter(|t| t != &entry.name),
            lan: listing.and_then(|l| l.lan) == Some(true),
            count,
            episodes,
            notes,
            audiobook: false,
            status: self.status(entry),
            check_after: self.check_after(entry),
            offline: true,
            cache,
            caches,
            spotify_link: None,
        })
    }

    /// Check now isn't allowed before this ("14:20", the Phone Setup zone): the entry's 15
    /// minutes, the hourly and daily limits.
    fn check_after(&self, entry: &MusicEntry) -> Option<String> {
        use crate::music_sweep::parse_stamp;
        let requested_gap = self
            .listings
            .get(&entry.id)
            .and_then(|l| l.requested_at.as_deref().and_then(parse_stamp))
            .map(|at| at + chrono::TimeDelta::minutes(crate::music_sweep::CHECK_NOW_GAP_MINUTES))
            .filter(|at| *at > self.now);
        requested_gap
            .max(self.check_block)
            .map(|at| self.zone.until(at, self.now))
    }

    /// A Spotify card's sweep part (design 26c §3.6): "42 tracks · read as Forelder", what was left
    /// out, a cap, a refused artist's albums, whether it is an audiobook; no offline select (it
    /// streams); the link back to Spotify.
    fn spotify_card(&self, entry: &MusicEntry) -> SweepCard {
        use crate::i18n::{t, t_count, t_params};
        use crate::spotify::LinkKind;
        let lang = self.zone.lang();
        let reference = entry
            .target
            .as_deref()
            .and_then(crate::spotify::parse_target);
        let kind = reference.as_ref().map(|r| r.kind);
        let listing = self.listings.get(&entry.id).filter(|l| l.version.is_some());
        let mut notes = Vec::new();
        // "42 tracks", "3 episodes".
        let counted = |n: i64| match kind {
            Some(LinkKind::Show | LinkKind::Episode) => {
                t_count(lang, "music.card.episodes", n, &[])
            }
            _ => t_count(lang, "music.card.tracks", n, &[]),
        };
        // The row's count ("42 tracks"; a context lists none) and the entry page's line with
        // the reader (which child's account listed it).
        let count = listing
            .filter(|l| l.spotify_mode.as_deref() != Some("context"))
            .map(|l| counted(l.item_count));
        let episodes = listing.map(|l| {
            let reader = l
                .spotify_reader
                .and_then(|id| self.spotify_accounts.get(&id))
                .map(|name| {
                    format!(
                        " · {}",
                        t_params(lang, "music.card.read_as", &[("name", name)])
                    )
                })
                .unwrap_or_default();
            if l.spotify_mode.as_deref() == Some("context") {
                return format!("{}{reader}", t(lang, "music.card.spotify_picks"));
            }
            format!("{}{reader}", counted(l.item_count))
        });
        // A show listed as an audiobook's chapters (2026-11-09): Spotify plays it only with listening time on the
        // child's own account - the entry page's orange line, the one place the parent reads about the entry.
        let audiobook = listing
            .is_some_and(|l| l.spotify_mode.as_deref() != Some("context") && l.spotify_audiobook);
        if let Some(listing) = listing {
            if listing.spotify_mode.as_deref() == Some("context") {
                // Context mode's why is the order line's ⓘ in the entry's form (design 113); a refused artist's
                // albums stay a note.
                if kind == Some(LinkKind::Artist) && self.spotify_artist_albums {
                    notes.push(t(lang, "music.card.artist_refused").to_string());
                }
            } else {
                if listing.spotify_skipped > 0 {
                    notes.push(t_params(
                        lang,
                        "music.card.left_out",
                        &[("count", &listing.spotify_skipped.to_string())],
                    ));
                }
                if listing.capped {
                    notes.push(match kind {
                        Some(LinkKind::Show) => t_params(
                            lang,
                            "music.card.capped_show",
                            &[("cap", &crate::spotify::MAX_SHOW_EPISODES.to_string())],
                        ),
                        Some(LinkKind::Artist) => t_params(
                            lang,
                            "music.card.capped_artist",
                            &[
                                ("albums", &crate::spotify::MAX_ARTIST_ALBUMS.to_string()),
                                ("tracks", &crate::spotify::MAX_ARTIST_TRACKS.to_string()),
                            ],
                        ),
                        Some(LinkKind::Album) => t_params(
                            lang,
                            "music.card.capped_album",
                            &[("cap", &crate::spotify::MAX_LIST_TRACKS.to_string())],
                        ),
                        _ => t_params(
                            lang,
                            "music.card.capped_playlist",
                            &[("cap", &crate::spotify::MAX_LIST_TRACKS.to_string())],
                        ),
                    });
                }
            }
        }
        SweepCard {
            source_title: self
                .listings
                .get(&entry.id)
                .and_then(|l| l.title.clone())
                .filter(|t| t != &entry.name),
            lan: false,
            count,
            episodes,
            notes,
            audiobook,
            status: self.status(entry),
            check_after: self.check_after(entry),
            offline: false,
            cache: 0,
            caches: Vec::new(),
            spotify_link: reference.map(|r| r.open_url()),
        }
    }

    /// What each phone with the entry ticked last reported about it (§3): (phone, line).
    fn phone_lines(&self, entry: &MusicEntry) -> Vec<(i64, String)> {
        let Some(phones) = self.phones.get(&entry.id) else {
            return Vec::new();
        };
        use crate::i18n::{t, t_params};
        let lang = self.zone.lang();
        let current = self.listings.get(&entry.id).and_then(|l| l.version.clone());
        let own = entry.source == "own";
        phones
            .iter()
            .map(|(device, _)| {
                if let Some(why) = self.gated(entry, *device) {
                    return (
                        *device,
                        t_params(lang, "music.line.not_sent", &[("why", t(lang, why))]),
                    );
                }
                if entry.source == "spotify" {
                    return (
                        *device,
                        self.spotify_phone_line(entry, *device, current.as_deref()),
                    );
                }
                let Some((report, at)) = self.reports.get(device) else {
                    return (*device, t(lang, "music.line.not_reported").to_string());
                };
                let row = report.downloads.iter().find(|d| d.entry == entry.id);
                let failing: Vec<&music::ItemError> = report
                    .item_errors
                    .iter()
                    .filter(|e| {
                        e.entry == entry.id && current.as_deref() == Some(e.version.as_str())
                    })
                    .collect();
                let mut parts: Vec<String> = Vec::new();
                match row {
                    Some(row) if !own && current.as_deref() != Some(row.version.as_str()) => {
                        parts.push(t(lang, "music.line.older_list").to_string())
                    }
                    Some(row) => {
                        let counts = [
                            ("have", row.have.to_string()),
                            ("want", row.want.to_string()),
                        ];
                        let counts: Vec<(&str, &str)> =
                            counts.iter().map(|(k, v)| (*k, v.as_str())).collect();
                        let mut text = if entry.source == "storytel" {
                            t_params(lang, "music.line.books_on_phone", &counts)
                        } else {
                            t_params(lang, "music.line.offline", &counts)
                        };
                        let waiting = match row.waiting.as_deref() {
                            Some("wifi") => Some("music.line.waiting_wifi"),
                            Some("storage") => Some("music.line.waiting_storage"),
                            Some("roaming") => Some("music.line.paused_roaming"),
                            Some("login") => Some("music.line.waiting_login"),
                            _ => None,
                        };
                        if let Some(key) = waiting {
                            text.push_str(" · ");
                            text.push_str(t(lang, key));
                        }
                        parts.push(text);
                    }
                    // It reported, but not on this entry yet.
                    None if failing.is_empty() => {
                        parts.push(t(lang, "music.line.nothing_reported").to_string())
                    }
                    None => {}
                }
                if let Some(first) = failing.first() {
                    parts.push(t_params(
                        lang,
                        "music.line.failing",
                        &[
                            ("count", &failing.len().to_string()),
                            (
                                "error",
                                &music::sweep_error_text(lang, &entry.source, &first.error),
                            ),
                        ],
                    ));
                }
                let mut line = parts.join(" · ");
                if let Some(at) = at.filter(|at| *at < self.now - chrono::TimeDelta::hours(1)) {
                    line.push(' ');
                    line.push_str(&t_params(
                        lang,
                        "music.line.as_of",
                        &[("when", &self.zone.when(at, self.now))],
                    ));
                }
                // "Has an older list", "3 of 5 offline": the line starts the row's sub-line.
                let mut chars = line.chars();
                let line = chars
                    .next()
                    .map(|c| c.to_uppercase().chain(chars).collect())
                    .unwrap_or_default();
                (*device, line)
            })
            .collect()
    }

    /// A bound phone's line on a Spotify card (design 26c §3.6): whom it plays as, and the tracks
    /// it couldn't play at the current list (`unplayable`). Nothing is downloaded, so no "on the
    /// phone" counts.
    fn spotify_phone_line(&self, entry: &MusicEntry, device: i64, current: Option<&str>) -> String {
        use crate::i18n::{t, t_params};
        let lang = self.zone.lang();
        let mut line = match self.spotify_bound.get(&device) {
            Some(account) if !self.spotify_configured => {
                t_params(lang, "music.line.plays_as_no_app", &[("name", account)])
            }
            Some(account) => t_params(lang, "music.plays_as", &[("name", account)]),
            None => t(lang, "music.spotify_off_phone").to_string(),
        };
        if let Some((report, at)) = self.reports.get(&device) {
            let failing: Vec<&music::ItemError> = report
                .item_errors
                .iter()
                .filter(|e| e.entry == entry.id && current == Some(e.version.as_str()))
                .collect();
            if let Some(first) = failing.first() {
                line.push_str(" · ");
                line.push_str(&t_params(
                    lang,
                    "music.line.failing",
                    &[
                        ("count", &failing.len().to_string()),
                        (
                            "error",
                            &music::sweep_error_text(lang, &entry.source, &first.error),
                        ),
                    ],
                ));
                if let Some(at) = at.filter(|at| *at < self.now - chrono::TimeDelta::hours(1)) {
                    line.push(' ');
                    line.push_str(&t_params(
                        lang,
                        "music.line.as_of",
                        &[("when", &self.zone.when(at, self.now))],
                    ));
                }
            }
        }
        line
    }
}

/// `POST /music/sweep` (`hours`): the family-wide sweep cadence; back to `#sweep`.
pub async fn save_sweep(
    State(state): State<AppState>,
    lang: Lang,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<FormMap>,
) -> Response {
    let Some(hours) = field(&form, "hours")
        .trim()
        .parse::<i64>()
        .ok()
        .filter(|h| crate::music_sweep::SWEEP_HOURS.contains(h))
    else {
        return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.music_pick_choice");
    };
    if let Err(err) = sqlx::query("UPDATE music_settings SET sweep_hours = ? WHERE id = 1")
        .bind(hours)
        .execute(&state.db)
        .await
    {
        return server_error(lang, err, "couldn't save the music sweep setting");
    }
    // Nothing is rewritten: the next pass reads the setting (design 21b §2.2).
    state.music_sweep.wake();
    log_event(
        &state,
        &admin,
        "music_sweep_saved",
        security::Detail::words(
            "security.detail.music.sweep",
            &[("hours", &hours.to_string())],
        ),
    )
    .await;
    Redirect::to("/music/settings#sweep").into_response()
}

/// `POST /music/entries/{id}/check` (`back` = "entry" from the entry's page): Check now, within
/// its limits (§2.1: 15 min per entry, 12 an hour, 48 a day); back to the page it came from. When
/// it isn't allowed the card already says when it is.
pub async fn check_now(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<FormMap>,
) -> Response {
    let back = if field(&form, "back") == "entry" {
        format!("/music/entries/{id}#status")
    } else {
        format!("/music#entry-{id}")
    };
    let entry = match load_entry(&state.db, id).await {
        Ok(Some(entry)) => entry,
        Ok(None) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.music_entry_not_found");
        }
        Err(err) => return server_error(lang, err, "music entry lookup failed"),
    };
    if !matches!(
        entry.source.as_str(),
        "nrk" | "rss" | "storytel" | "spotify"
    ) {
        return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.music_check_kinds");
    }
    let now = state.music_sweep.now();
    match crate::music_sweep::check_now_blocked_until(&state.db, id, now).await {
        Ok(Some(_)) => return Redirect::to(&back).into_response(),
        Ok(None) => {}
        Err(err) => return server_error(lang, err, "couldn't read the check limits"),
    }
    if let Err(err) = crate::music_sweep::request_check(&state.db, id, now).await {
        return server_error(lang, err, "couldn't ask for a check");
    }
    state.music_sweep.wake();
    log_event(
        &state,
        &admin,
        "music_check_requested",
        facts(format!("entry {id}: {}", entry.name)),
    )
    .await;
    Redirect::to(&back).into_response()
}

/// `POST /music/entries/{id}/offline` (`cache`): the card's offline select; back to the card. A
/// Storytel entry takes RSS's choices (design 158 D13); a Spotify entry has no select and is always
/// saved as 0 (design 26c §3.2).
pub async fn save_offline(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<FormMap>,
) -> Response {
    let entry = match load_entry(&state.db, id).await {
        Ok(Some(entry)) => entry,
        Ok(None) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.music_entry_not_found");
        }
        Err(err) => return server_error(lang, err, "music entry lookup failed"),
    };
    if entry.source == "own" {
        return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.music_own_offline");
    }
    let posted = field(&form, "cache")
        .trim()
        .parse::<i64>()
        .unwrap_or(i64::MIN);
    let (cache, allowed) = if entry.source == "spotify" {
        // Spotify streams: nothing is ever kept offline, whatever is posted (design 26c §3.2).
        (0, true)
    } else {
        (posted, music::valid_cache(posted) || posted == entry.cache)
    };
    if !allowed {
        return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.music_pick_offline");
    }
    if let Err(err) = sqlx::query("UPDATE music_entries SET cache = ? WHERE id = ?")
        .bind(cache)
        .bind(id)
        .execute(&state.db)
        .await
    {
        return server_error(lang, err, "couldn't save a music entry's offline choice");
    }
    nudge(
        &state,
        &music::phones_with_entry(&state.db, id)
            .await
            .unwrap_or_default(),
    );
    log_event(
        &state,
        &admin,
        "music_entry_saved",
        security::Detail::words(
            "security.detail.music.entry_offline",
            &[
                ("id", &id.to_string()),
                ("name", &entry.name),
                ("cache", &cache.to_string()),
            ],
        )
        .with_facts(format!("entry {id}")),
    )
    .await;
    Redirect::to(&format!("/music#entry-{id}")).into_response()
}

#[derive(Template)]
#[template(path = "partials/music_status_only.html")]
struct StatusTemplate<'a> {
    lang: Lang,
    status: &'a StatusBlock,
}
crate::i18n::words!(StatusTemplate<'_>);

#[derive(serde::Deserialize)]
pub struct CardsQuery {
    #[serde(default)]
    ids: String,
}

/// Most cards the in-place update asks for at once.
pub const MAX_CARD_IDS: usize = 200;

/// `GET /music/cards?ids=1,2,3` (admin): each NRK/RSS/Storytel/Spotify card's status block, for
/// `static/music-cards.js` while a card says Checking or Waiting.
pub async fn cards(
    State(state): State<AppState>,
    lang: Lang,
    axum::extract::Query(query): axum::extract::Query<CardsQuery>,
) -> Response {
    let ids: Result<Vec<i64>, _> = query
        .ids
        .split(',')
        .filter(|p| !p.trim().is_empty())
        .map(|p| p.trim().parse::<i64>())
        .collect();
    let Ok(ids) = ids else {
        return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.music_card_ids");
    };
    if ids.len() > MAX_CARD_IDS {
        return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.music_card_count");
    }
    let built: Result<Vec<serde_json::Value>, sqlx::Error> = async {
        let view = SweepView::load(&state, state.music_sweep.now(), lang).await?;
        let entries: Vec<MusicEntry> = sqlx::query_as(
            "SELECT id, name, category_id, source, target, key, play_order, cache, resume, \
             cover_hash, sort FROM music_entries \
             WHERE source IN ('nrk', 'rss', 'storytel', 'spotify')",
        )
        .fetch_all(&state.db)
        .await?;
        Ok(ids
            .iter()
            .filter_map(|id| entries.iter().find(|e| e.id == *id))
            .map(|entry| {
                let status = view.status(entry);
                serde_json::json!({
                    "id": entry.id,
                    "busy": status.busy,
                    "html": StatusTemplate { lang, status: &status }.render().unwrap_or_default(),
                })
            })
            .collect())
    }
    .await;
    match built {
        Ok(cards) => (
            [(header::CACHE_CONTROL, "no-store")],
            axum::Json(serde_json::json!({ "cards": cards })),
        )
            .into_response(),
        Err(err) => server_error(lang, err, "couldn't build the music cards"),
    }
}

// ------------------------------------------------------------------------------------------------
// Device › Music (design 31 step 7): the phone's music page
// ------------------------------------------------------------------------------------------------

/// One library entry on Device › Music: a switch, its own form (`#music-entry-<id>`).
pub struct MusicTick {
    pub id: i64,
    pub name: String,
    /// "NRK series · Podkast".
    pub detail: String,
    pub checked: bool,
    /// What the phone reported wrong with this entry ("not found at the source"), under its name.
    pub error: Option<String>,
    /// A refused tick of this entry (`?music_notice=too_big&music_entry=<id>`), under its row.
    pub notice: Option<&'static str>,
}

/// The music app's switch (`/apps/toggle` with `back=music`).
pub struct MusicAppSwitch {
    pub tracked_app_id: i64,
    pub package_name: String,
    pub checked: bool,
    /// "Installed", "Waiting for the phone", "Not installed", "No release yet" - a key.
    pub status: &'static str,
}

/// One Sonos room on Device › Music (design 26a §5.5).
pub struct SonosRoomRow {
    pub uid: String,
    /// The room's name as the phone reported it, else its uid.
    pub label: String,
    pub allowed: bool,
    /// In the phone's latest report; a room only in the stored scope says it isn't seen lately.
    pub reported: bool,
}

/// Device › Music's Sonos rooms (`#music-sonos`, design 26a §5.5): the "All rooms" switch and,
/// when it is off, one switch per room the phone reported (and any still in the stored scope).
pub struct SonosRoomsCard {
    pub all: bool,
    pub rows: Vec<SonosRoomRow>,
    /// One-shot message after a refused save (`?music_notice=sonos_...`).
    pub notice: Option<&'static str>,
}

impl SonosRoomsCard {
    /// `stored`: `device_policy.music_sonos_rooms_json`; `reported`: the latest `music_state`'s rooms.
    pub fn build(device_id: i64, stored: Option<&str>, reported: &[music::SonosRoom]) -> Self {
        let scope = music::sonos_rooms_allowed(device_id, stored);
        let mut rows: Vec<SonosRoomRow> = reported
            .iter()
            .map(|room| SonosRoomRow {
                uid: room.uid.clone(),
                label: if room.name.is_empty() {
                    room.uid.clone()
                } else {
                    room.name.clone()
                },
                allowed: scope.as_ref().is_none_or(|uids| uids.contains(&room.uid)),
                reported: true,
            })
            .collect();
        for uid in scope.iter().flatten() {
            if !rows.iter().any(|row| &row.uid == uid) {
                rows.push(SonosRoomRow {
                    uid: uid.clone(),
                    label: uid.clone(),
                    allowed: true,
                    reported: false,
                });
            }
        }
        SonosRoomsCard {
            all: scope.is_none(),
            rows,
            notice: None,
        }
    }

    /// No room ticked: the music app plays on no speaker.
    pub fn none_allowed(&self) -> bool {
        !self.all && !self.rows.iter().any(|row| row.allowed)
    }
}

/// Device › Music's Spotify part (`#music-spotify`, design 26c §2.5, §3.6): "Spotify plays as"
/// and what goes with it. Shown once a Spotify app is set up (or accounts or a binding remain).
pub struct SpotifyBindingCard {
    /// Every logged-in account (id, display name), by id.
    pub accounts: Vec<(i64, String)>,
    /// The account this phone plays as.
    pub bound: Option<i64>,
    /// What needs the parent (§4.2's sub-page warnings: a short title, one sentence).
    pub warnings: Vec<Note>,
    /// Why this phone's ticked Spotify entries aren't sent (not bound): the row's plain sub-line.
    pub note: Option<String>,
    /// One-shot message after a refused save (`?music_notice=spotify_...`).
    pub notice: Option<&'static str>,
}

/// Device › Music's parts (`device_pages::view_music`, design 31 step 7): the music app, the
/// library's switches, the one settings form, Sonos and what the phone reported - typed, worded as
/// rows and short warnings (§4).
pub struct MusicCard {
    pub app: Option<MusicAppSwitch>,
    /// A refused music app switch (`toggle_app` with `back=music`, `?music_notice=from_play`), in
    /// its group.
    pub app_refused: Option<&'static str>,
    pub ticks: Vec<MusicTick>,
    /// Streaming and downloads on mobile data (design 30 §1.1).
    pub stream_mobile_data: bool,
    pub download_mobile_data: bool,
    pub volume_cap: Option<i64>,
    /// Every choice and whether it is the current one.
    pub volume_caps: Vec<(i64, bool)>,
    /// The music storage limit in GB as sent (design 30 §1.8), `None` = no limit.
    pub storage_limit: Option<i64>,
    /// Every choice and whether it is the current one ("No limit" is `storage_limit.is_none()`).
    pub storage_limits: Vec<(i64, bool)>,
    /// The kept items alone pass the limit (design 30 §1.10): above the picker.
    pub over_limit: Option<Note>,
    pub storytel: bool,
    pub storytel_stored: bool,
    /// "2 Storytel entries aren't sent": ticked, but the switch is off or no login is saved
    /// (design 26b §2.3, §2.7). Under the switch.
    pub storytel_unsent: Option<String>,
    /// The unsent line is orange only while Storytel's switch is on (no login saved); quiet under Av.
    pub storytel_unsent_orange: bool,
    /// The phone's own Storytel login was refused (design 26b §4.5): above the switch.
    pub storytel_refused: Option<Note>,
    /// Above the first group: Vibb can't deliver music yet, or can't reach the music app.
    pub warnings: Vec<Note>,
    /// What the phone reported: the music app, the library, downloads, storage, Storytel.
    pub on_phone: Vec<Row>,
    pub sonos: SonosRoomsCard,
    pub spotify: Option<SpotifyBindingCard>,
}

/// `?music_notice=` codes of a tick or a Sonos save (the music app's switch uses
/// `devices::toggle_refusal`'s).
pub fn notice_text(lang: Lang, code: &str) -> Option<&'static str> {
    Some(crate::i18n::t(
        lang,
        match code {
            "too_big" => "device.music.notice.too_big",
            "sonos_too_many" => "device.music.notice.sonos_too_many",
            "sonos_unknown" => "device.music.notice.sonos_unknown",
            "spotify_unknown" => "device.music.notice.spotify_unknown",
            _ => return None,
        },
    ))
}

fn warning(title: &str, detail: String) -> Note {
    Note {
        warning: true,
        title: title.to_string(),
        value: None,
        sub: None,
        detail: Some(detail),
        fix: None,
    }
}

/// What on Device › Music needs the parent, typed (qa-31-s7-code M1): the page's warnings and the
/// summary's Attention rows both come from here, so they agree. All from the last report (and the
/// entries switched on for the phone).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct MusicWarnings {
    /// The launcher's bridge to the music app isn't bound.
    pub unreachable: bool,
    /// The phone has a music app signed with another key, which it refuses (the report's
    /// `installed_apps[].other_signer` on a music package).
    pub other_signer: bool,
    /// The phone's own Storytel login was refused (design 26b §4.5).
    pub storytel_refused: bool,
    /// The kept items alone pass the storage limit: what they use ("3.2 GB") and the limit in GB.
    pub over_limit: Option<(String, i64)>,
    /// Entries switched on for this phone that the phone reported an error for.
    pub failing_entries: usize,
    /// The phone plays as a Spotify account and its last Spotify outcome is one the parent must
    /// act on (`reauthorize`, `refused`, `not_premium`, `no_widevine`: design 26c §4.4) - the tiles
    /// say "Spør en voksen"; Device › Music's Spotify group says which.
    pub spotify_cant_play: bool,
    /// The bound account's side (qa-26c-merge2-code L3): from the accounts table, not the report -
    /// [spotify_account_warnings], filled in by `attention::facts_of`.
    pub spotify_account: SpotifyAccountWarnings,
}

/// What the account a phone plays as needs from the parent (design 26c §2.2, §2.5), for the
/// Attention rows: no Spotify app set up, the login to renew (ended, refused, or locked with
/// another key), the login ending within 14 days. (The account bound to another phone too is a quiet
/// note on the page, no row: 2026-11-18.)
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct SpotifyAccountWarnings {
    pub no_app: bool,
    pub renew: bool,
    pub ending: bool,
}

/// [SpotifyAccountWarnings] for the phone of `policy`: all false unless it plays as an account.
/// Two small reads (the app, the account), as `attention::facts`
/// allows (design 31 §3.8).
pub async fn spotify_account_warnings(
    state: &AppState,
    policy: &DevicePolicy,
) -> Result<SpotifyAccountWarnings, sqlx::Error> {
    let Some(id) = policy.music_spotify_account else {
        return Ok(SpotifyAccountWarnings::default());
    };
    let no_app = crate::spotify::app(state).await?.is_none();
    let Some(row) = crate::spotify::accounts(&state.db)
        .await?
        .into_iter()
        .find(|row| row.id == id)
    else {
        return Ok(SpotifyAccountWarnings {
            no_app,
            ..Default::default()
        });
    };
    let now = state.music_sweep.now();
    let ended = row.login_ends().is_some_and(|ends| now >= ends);
    let renew = row.needs_login != 0 || row.refresh_error.as_deref() == Some("key") || ended;
    Ok(SpotifyAccountWarnings {
        no_app,
        renew,
        ending: !renew && row.login_ending(now),
    })
}

impl MusicWarnings {
    pub fn any(&self) -> bool {
        *self != MusicWarnings::default()
    }
}

/// [MusicWarnings] from the phone's settings, its last report and the entries on for it (`ticked`); the
/// over-limit size in `lang`.
pub fn music_warnings(
    lang: Lang,
    policy: &DevicePolicy,
    latest: Option<&DeviceStatus>,
    ticked: &[i64],
) -> MusicWarnings {
    let report = music::parse_music_state(latest.and_then(|s| s.music_state_json.as_deref()));
    let report = report.as_ref();
    MusicWarnings {
        unreachable: report
            .and_then(|r| r.bridge.as_deref())
            .is_some_and(|b| b != "bound"),
        other_signer: latest
            .and_then(|s| s.installed_apps_json.as_deref())
            .and_then(|j| serde_json::from_str::<Vec<InstalledApp>>(j).ok())
            .is_some_and(|apps| {
                apps.iter().any(|a| {
                    a.other_signer && music::MUSIC_PACKAGES.contains(&a.package_name.as_str())
                })
            }),
        storytel_refused: report.and_then(|r| r.storytel.as_deref()) == Some("refused"),
        over_limit: report
            .and_then(|r| {
                r.cache_bytes.map(|bytes| {
                    music::storage(
                        lang,
                        bytes,
                        r.audio_bytes,
                        r.extra_bytes,
                        music::storage_limit(policy.music_storage_limit_gb),
                    )
                })
            })
            .and_then(|stored| stored.over_limit),
        failing_entries: report
            .map(|r| {
                ticked
                    .iter()
                    .filter(|id| r.entry_errors.iter().any(|e| e.entry == **id))
                    .count()
            })
            .unwrap_or(0),
        spotify_cant_play: policy.music_spotify_account.is_some()
            && matches!(
                report.and_then(|r| r.spotify.as_deref()),
                Some("reauthorize" | "refused" | "not_premium" | "no_widevine")
            ),
        spotify_account: SpotifyAccountWarnings::default(),
    }
}

/// The entries switched on for a phone (the Music row's count, [music_warnings]' `ticked`).
pub async fn ticked_entries(
    db: &sqlx::SqlitePool,
    device_id: i64,
) -> Result<Vec<i64>, sqlx::Error> {
    sqlx::query_scalar(
        "SELECT entry_id FROM device_music_entries WHERE device_id = ? ORDER BY entry_id",
    )
    .bind(device_id)
    .fetch_all(db)
    .await
}

/// Device › Music's parts for the phone of `policy`; `notice` and `notice_entry` are the page's
/// `?music_notice=` and `&music_entry=` (a refused save, shown in its group). A DB error is the
/// caller's 500.
pub(crate) async fn device_card(
    state: &AppState,
    policy: &DevicePolicy,
    latest_status: Option<&DeviceStatus>,
    notice: Option<&str>,
    notice_entry: Option<i64>,
    lang: Lang,
) -> Result<MusicCard, sqlx::Error> {
    // A refused Spotify binding goes by its select (design 26c §2.5), as Sonos's by its rooms.
    use crate::i18n::{t, t_count, t_params};
    let spotify_notice = notice
        .filter(|code| code.starts_with("spotify_"))
        .and_then(|code| notice_text(lang, code));
    let device_id = policy.device_id;
    let state_report =
        music::parse_music_state(latest_status.and_then(|s| s.music_state_json.as_deref()));
    // What the phone reported wrong with an entry, by its row - only while it is on for this
    // phone (qa-31-s7-code N3: an error under an off switch reads as current); an entry no longer
    // in the library has no row and nothing to fix.
    let errors: HashMap<i64, String> = state_report
        .iter()
        .flat_map(|report| &report.entry_errors)
        .map(|e| (e.entry, music::entry_error_text(lang, &e.error)))
        .collect();
    let row_notice = notice_entry.zip(
        notice
            .filter(|c| *c == "too_big")
            .and_then(|code| notice_text(lang, code)),
    );
    let entries: Vec<(i64, String, String, Option<String>, String, bool)> = sqlx::query_as(
        "SELECT e.id, e.name, e.source, e.target, COALESCE(c.name, ''), \
         EXISTS(SELECT 1 FROM device_music_entries d WHERE d.device_id = ? AND d.entry_id = e.id) \
         FROM music_entries e LEFT JOIN music_categories c ON c.id = e.category_id \
         ORDER BY e.sort, e.id",
    )
    .bind(device_id)
    .fetch_all(&state.db)
    .await?;
    let storytel_ticked = entries
        .iter()
        .filter(|(_, _, source, _, _, checked)| *checked && source == "storytel")
        .count();
    let spotify_ticked = entries
        .iter()
        .filter(|(_, _, source, _, _, checked)| *checked && source == "spotify")
        .count();
    let ticked: Vec<i64> = entries
        .iter()
        .filter(|(.., checked)| *checked)
        .map(|(id, ..)| *id)
        .collect();
    let ticks = entries
        .into_iter()
        .map(|(id, name, source, target, category, checked)| MusicTick {
            id,
            name,
            detail: format!(
                "{} · {category}",
                t(lang, music::kind_key(&source, target.as_deref()))
            ),
            checked,
            error: errors.get(&id).filter(|_| checked).cloned(),
            notice: row_notice
                .filter(|(entry, _)| *entry == id)
                .map(|(_, text)| text),
        })
        .collect();

    let installed: Vec<InstalledApp> = latest_status
        .and_then(|s| s.installed_apps_json.as_deref())
        .and_then(|j| serde_json::from_str(j).ok())
        .unwrap_or_default();
    let app = match music_app_row(&state.db).await? {
        Some(row) => {
            let checked: bool = sqlx::query_scalar(
                "SELECT EXISTS(SELECT 1 FROM device_tracked_apps \
                 WHERE device_id = ? AND tracked_app_id = ?)",
            )
            .bind(device_id)
            .bind(row.id)
            .fetch_one(&state.db)
            .await?;
            let on_phone = installed
                .iter()
                .any(|a| a.package_name == row.package_name && !row.package_name.is_empty());
            let status = match (on_phone, &row.latest_release_tag) {
                (true, _) => "device.apps.installed",
                (false, None) => "device.apps.no_release",
                (false, Some(_)) if checked => "device.music.waiting",
                (false, Some(_)) => "device.apps.not_installed",
            };
            Some(MusicAppSwitch {
                tracked_app_id: row.id,
                package_name: row.package_name,
                checked,
                status,
            })
        }
        None => None,
    };

    let library = music::cached_library(&state.db, &state.music_libraries, device_id).await?;
    let storytel_stored: bool = sqlx::query_scalar(
        "SELECT EXISTS(SELECT 1 FROM music_storytel WHERE id = 1 AND ciphertext IS NOT NULL)",
    )
    .fetch_one(&state.db)
    .await?;

    let found = music_warnings(lang, policy, latest_status, &ticked);
    let mut on_phone = Vec::new();
    let mut warnings = Vec::new();
    let storage_limit = music::storage_limit(policy.music_storage_limit_gb);
    let stored_rooms: Option<String> =
        sqlx::query_scalar("SELECT music_sonos_rooms_json FROM device_policy WHERE device_id = ?")
            .bind(device_id)
            .fetch_optional(&state.db)
            .await?
            .flatten();
    let mut sonos = SonosRoomsCard::build(
        device_id,
        stored_rooms.as_deref(),
        state_report
            .as_ref()
            .map_or(&[][..], |report| &report.sonos_rooms),
    );
    sonos.notice = notice
        .filter(|code| code.starts_with("sonos_"))
        .and_then(|code| notice_text(lang, code));
    match &state_report {
        Some(report) => {
            on_phone.extend(crate::handlers::device_pages::music_app_row(
                lang, "app", report,
            ));
            let current = library.as_ref().map(|l| l.version.as_str());
            let library_state = match (&report.library_version, current) {
                (Some(applied), Some(current)) if applied == current => {
                    Some("device.music.library_current")
                }
                (Some(_), Some(_)) => Some("device.music.library_waiting"),
                (None, Some(_)) => Some("device.music.library_missing"),
                (_, None) => None,
            };
            if let Some(value) = library_state {
                // The library's size only behind the ⓘ (§2.2b, qa-31-s7-code L3).
                let size = library.as_ref().map(|l| {
                    t_count(
                        lang,
                        "device.music.library_size",
                        ticked.len() as i64,
                        &[("kb", &format!("{:.1}", l.json.len() as f64 / 1000.0))],
                    )
                });
                on_phone.push(
                    Row::new("library", t(lang, "music.tab.library"), t(lang, value)).detail(size),
                );
            }
            if let Some(waiting) = report.downloads_waiting.filter(|n| *n > 0) {
                on_phone.push(Row::new(
                    "waiting",
                    t(lang, "device.music.waiting_download"),
                    waiting.to_string(),
                ));
            }
            if let Some(bytes) = report.cache_bytes {
                // An app from before design 30 step 3a sends no `audio_bytes`: only what it stores.
                let stored = music::storage(
                    lang,
                    bytes,
                    report.audio_bytes,
                    report.extra_bytes,
                    storage_limit,
                );
                on_phone.push(Row::new(
                    "stored",
                    t(lang, "device.music.stored"),
                    stored.stored,
                ));
                if let Some(downloads) = stored.downloads {
                    on_phone.push(Row::new(
                        "downloads",
                        t(lang, "device.music.downloads"),
                        downloads,
                    ));
                }
                if let Some(extras) = stored.extras {
                    on_phone.push(
                        Row::new("extras", t(lang, "device.music.extras"), extras)
                            .detail(Some(t(lang, "device.music.extras_info"))),
                    );
                }
            }
            // The phone's own Storytel login (design 26b §2.3, §4.5): `ok`, `none` or `refused` -
            // all the music app sends; anything else shows no row (qa-31-s7-code N1).
            match report.storytel.as_deref() {
                Some("ok") => on_phone.push(Row::new(
                    "storytel",
                    t(lang, "device.music.storytel_login"),
                    t(lang, "device.music.logged_in"),
                )),
                Some("none") => on_phone.push(Row::new(
                    "storytel",
                    t(lang, "device.music.storytel_login"),
                    t(lang, "music.settings.login_none"),
                )),
                Some("refused") => on_phone.push(
                    Row::new(
                        "storytel",
                        t(lang, "device.music.storytel_login"),
                        t(lang, "device.music.refused"),
                    )
                    .class("row-value-alarm"),
                ),
                _ => {}
            }
            on_phone.extend(spotify_report_row(lang, policy, report.spotify.as_deref()));
        }
        // The launcher sends no `music_state` without the music app (qa-21-step3-code L13).
        None if latest_status.is_some() => on_phone.push(Row::new(
            "app",
            t(lang, "device.music.app"),
            t(
                lang,
                if installed
                    .iter()
                    .any(|a| crate::music::MUSIC_PACKAGES.contains(&a.package_name.as_str()))
                {
                    "device.music.no_report"
                } else {
                    "device.apps.not_installed"
                },
            ),
        )),
        None => {}
    }
    // The phone refuses a music app signed with another key (the launcher's `MusicTrust`): say why music is silent.
    if found.other_signer {
        warnings.push(warning(
            t(lang, "device.music.other_signer"),
            t(lang, "device.music.other_signer_sub").to_string(),
        ));
    }
    if found.unreachable {
        warnings.push(warning(
            t(lang, "device.music.unreachable"),
            t(lang, "device.music.unreachable_sub").to_string(),
        ));
    }

    let spotify = spotify_binding_card(
        state,
        policy,
        state_report.as_ref().and_then(|r| r.spotify.as_deref()),
        spotify_ticked,
        spotify_notice,
        lang,
    )
    .await?;

    Ok(MusicCard {
        app,
        app_refused: notice.and_then(|code| crate::handlers::devices::toggle_refusal(lang, code)),
        ticks,
        stream_mobile_data: policy.music_stream_mobile_data,
        download_mobile_data: policy.music_download_mobile_data,
        volume_cap: music::volume_cap(policy.music_volume_cap_pct),
        volume_caps: VOLUME_CAPS
            .iter()
            .map(|cap| {
                (
                    *cap,
                    music::volume_cap(policy.music_volume_cap_pct) == Some(*cap),
                )
            })
            .collect(),
        storage_limit,
        storage_limits: STORAGE_LIMITS
            .iter()
            .map(|gb| (*gb, storage_limit == Some(*gb)))
            .collect(),
        over_limit: found.over_limit.as_ref().map(|(used, gb)| {
            warning(
                t(lang, "device.music.over_limit"),
                t_params(
                    lang,
                    "device.music.over_limit_sub",
                    &[("used", used), ("gb", &gb.to_string())],
                ),
            )
        }),
        storytel: policy.music_storytel,
        storytel_stored,
        storytel_unsent: (storytel_ticked > 0 && !(policy.music_storytel && storytel_stored)).then(
            || {
                t_count(
                    lang,
                    "device.music.storytel_unsent",
                    storytel_ticked as i64,
                    &[],
                )
            },
        ),
        storytel_unsent_orange: policy.music_storytel,
        storytel_refused: found.storytel_refused.then(|| {
            warning(
                t(lang, "device.music.storytel_refused"),
                t(lang, "device.music.storytel_refused_sub").to_string(),
            )
        }),
        warnings,
        on_phone,
        sonos,
        spotify,
    })
}

/// Device › Music's "Plays as" (design 26c §2.5, §3.6; design 31 §4.2's shapes since the second
/// merge of main): the picker's accounts and what needs the parent as notes - no app, the login
/// (renewing, another key, ending; design 113: nothing while it isn't ending), one account on two
/// phones, the phone's own refusals (`music_state.spotify`) - plus the ticked Spotify entries an
/// unbound phone isn't sent. Dates in the Phone Setup zone. `None` while nothing about Spotify
/// exists here (no app, no account, no binding). The phone's passing words (`ok`, `unreachable`,
/// `quota`) are "On the phone" rows ([spotify_report_row]).
async fn spotify_binding_card(
    state: &AppState,
    policy: &DevicePolicy,
    reported: Option<&str>,
    ticked: usize,
    notice: Option<&'static str>,
    lang: Lang,
) -> Result<Option<SpotifyBindingCard>, sqlx::Error> {
    let configured = crate::spotify::app(state).await?.is_some();
    let rows = crate::spotify::accounts(&state.db).await?;
    let bound = policy
        .music_spotify_account
        .filter(|id| rows.iter().any(|row| row.id == *id));
    if !configured && rows.is_empty() && bound.is_none() {
        return Ok(None);
    }
    let now = state.music_sweep.now();
    use crate::i18n::{t, t_params};
    let zone = crate::display_time::Zone::load(&state.db, lang).await;
    let mut warnings = Vec::new();
    if !configured {
        warnings.push(warning(
            t(lang, "device.music.spotify.no_app"),
            t(lang, "device.music.spotify.no_app_sub").to_string(),
        ));
    }
    if let Some(row) = bound.and_then(|id| rows.iter().find(|row| row.id == id)) {
        let name = &row.display_name;
        let renew = row.needs_login != 0 || reported == Some("reauthorize");
        let named = |key: &str| t_params(lang, key, &[("name", name)]);
        if renew {
            warnings.push(warning(
                t(lang, "device.music.spotify.renew"),
                named("device.music.spotify.log_in_again"),
            ));
        } else if row.refresh_error.as_deref() == Some("key") {
            warnings.push(warning(
                t(lang, "device.music.spotify.other_key"),
                named("device.music.spotify.other_key_sub"),
            ));
        } else if let Some(ends) = row.login_ends() {
            // Design 113 P4: a login that isn't ending says nothing; within 14 days the orange
            // warning comes.
            if row.login_ending(now) {
                warnings.push(if now < ends {
                    warning(
                        &t_params(
                            lang,
                            "device.music.spotify.ends",
                            &[("date", &day_text(&zone, ends))],
                        ),
                        named("device.music.spotify.log_in_before"),
                    )
                } else {
                    warning(
                        t(lang, "device.music.spotify.ended"),
                        named("device.music.spotify.log_in_again"),
                    )
                });
            }
        }
        // One account plays on one phone at a time (§2.5).
        let phones: Vec<String> = sqlx::query_scalar(
            "SELECT d.name FROM devices d JOIN device_policy p ON p.device_id = d.id \
             WHERE p.music_spotify_account = ? ORDER BY d.name, d.id",
        )
        .bind(row.id)
        .fetch_all(&state.db)
        .await?;
        if phones.len() > 1 {
            // "Anna's", "Ola's" (nb "Anna", "Ola": "telefonene til Anna og Ola").
            let phones: Vec<String> = phones
                .iter()
                .map(|p| t_params(lang, "device.music.spotify.owner", &[("name", p)]))
                .collect();
            let listed = match phones.split_last() {
                Some((last, rest)) => t_params(
                    lang,
                    "device.music.spotify.phones_and",
                    &[("phones", &rest.join(", ")), ("last", last)],
                ),
                None => String::new(),
            };
            let two = phones.len() == 2;
            // The PWA allows it: a quiet note, not a warning (2026-11-18).
            warnings.push(Note {
                warning: false,
                ..warning(
                    t(
                        lang,
                        if two {
                            "device.music.spotify.shared_two"
                        } else {
                            "device.music.spotify.shared_several"
                        },
                    ),
                    t_params(
                        lang,
                        if two {
                            "device.music.spotify.shared_two_sub"
                        } else {
                            "device.music.spotify.shared_several_sub"
                        },
                        &[("phones", &listed), ("name", name)],
                    ),
                )
            });
        }
        // The phone's own refusals (§3.6, §4.4); `reauthorize` is the renewing note above.
        match reported {
            Some("refused") => warnings.push(warning(
                t(lang, "device.music.spotify.refused"),
                named("device.music.spotify.refused_sub"),
            )),
            Some("not_premium") => warnings.push(warning(
                t(lang, "device.music.spotify.not_premium"),
                named("device.music.spotify.not_premium_sub"),
            )),
            Some("no_widevine") => warnings.push(warning(
                t(lang, "device.music.spotify.no_widevine"),
                t(lang, "device.music.spotify.no_widevine_sub").to_string(),
            )),
            _ => {}
        }
    }
    let note = (bound.is_none() && ticked > 0).then(|| match ticked {
        1 => t(lang, "device.music.spotify.unsent_one").to_string(),
        n => t_params(
            lang,
            "device.music.spotify.unsent",
            &[("count", &n.to_string())],
        ),
    });
    Ok(Some(SpotifyBindingCard {
        accounts: rows
            .iter()
            .map(|row| (row.id, row.display_name.clone()))
            .collect(),
        bound,
        warnings,
        note,
        notice,
    }))
}

/// The phone's passing Spotify word as an "On the phone" row (as Storytel's login): `ok`
/// "Plays", `unreachable` "Couldn't reach Spotify", `quota` "Limit reached" - only while the
/// phone plays as an account. The words that need the parent are [spotify_binding_card]'s notes.
fn spotify_report_row(lang: Lang, policy: &DevicePolicy, reported: Option<&str>) -> Option<Row> {
    use crate::i18n::t;
    policy.music_spotify_account?;
    let label = t(lang, "music.spotify_name");
    Some(match reported? {
        "ok" => Row::new("spotify", label, t(lang, "device.music.spotify.plays")),
        "unreachable" => Row::new(
            "spotify",
            label,
            t(lang, "device.music.spotify.unreachable"),
        )
        .detail(Some(t(lang, "device.music.spotify.unreachable_sub"))),
        "quota" => Row::new("spotify", label, t(lang, "device.music.spotify.quota"))
            .detail(Some(t(lang, "device.music.spotify.quota_sub"))),
        _ => return None,
    })
}

/// `POST /devices/{id}/music/spotify` (`account`: "" or "off" = Spotify off on this phone, else
/// an account's id; design 26c §2.5): which Spotify account the phone plays as. One auto-saving
/// select on Device › Music (design 31 step 7), back to its group `/devices/{id}/music#music-spotify`
/// (below a long library: without JS a fragment-less redirect would land at the top); an
/// account that isn't logged in here is refused back at `#music-spotify` with nothing
/// changed (checked in the `UPDATE` itself, so a Remove can't slip in between). The binding moves
/// the library revision (0074's trigger): the phone's Spotify entries come or go with it.
pub async fn save_device_spotify(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<FormMap>,
) -> Response {
    let account = match field(&form, "account").trim() {
        "" | "off" => None,
        value => match value.parse::<i64>() {
            Ok(account) => Some(account),
            Err(_) => {
                return crate::settings_log::refused(Redirect::to(&format!(
                    "/devices/{id}/music?music_notice=spotify_unknown#music-spotify"
                )));
            }
        },
    };
    let saved: Result<Option<Option<String>>, sqlx::Error> = async {
        if !bind_spotify(&state.db, id, account).await? {
            return Ok(None);
        }
        let name: Option<String> = match account {
            Some(account) => {
                sqlx::query_scalar("SELECT display_name FROM music_spotify_accounts WHERE id = ?")
                    .bind(account)
                    .fetch_optional(&state.db)
                    .await?
            }
            None => None,
        };
        Ok(Some(name))
    }
    .await;
    let name = match saved {
        Ok(Some(name)) => name,
        Ok(None) => {
            let device: Result<bool, sqlx::Error> = sqlx::query_scalar(
                "SELECT EXISTS(SELECT 1 FROM device_policy WHERE device_id = ?)",
            )
            .bind(id)
            .fetch_one(&state.db)
            .await;
            return match device {
                Ok(true) => crate::settings_log::refused(Redirect::to(&format!(
                    "/devices/{id}/music?music_notice=spotify_unknown#music-spotify"
                ))),
                Ok(false) => {
                    crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found")
                }
                Err(err) => server_error(lang, err, "couldn't read a phone's policy"),
            };
        }
        Err(err) => return server_error(lang, err, "couldn't save a phone's Spotify account"),
    };
    nudge(&state, &[id]);
    log_event(
        &state,
        &admin,
        "music_spotify_binding_changed",
        match (account, name) {
            (Some(_), Some(name)) => security::Detail::words(
                "security.detail.music.spotify_as",
                &[("device", &id.to_string()), ("name", &name)],
            ),
            (Some(account), None) => security::Detail::words(
                "security.detail.music.spotify_as_account",
                &[
                    ("device", &id.to_string()),
                    ("account", &account.to_string()),
                ],
            ),
            (None, _) => security::Detail::words(
                "security.detail.music.spotify_off",
                &[("device", &id.to_string())],
            ),
        }
        .with_facts(format!("device {id}")),
    )
    .await;
    Redirect::to(&format!("/devices/{id}/music#music-spotify")).into_response()
}

/// Binds phone `device` to Spotify `account` (`None` = Spotify off on it): Device › Music's "Plays
/// as" and Music › Settings' "Plays on" (design 47 §1.6). The account must exist, checked in the
/// `UPDATE` itself (a Remove can't slip in between); `false` = no such phone or account, nothing
/// written. The binding moves the library revision (0074's trigger), so the phone syncs.
pub(crate) async fn bind_spotify<'e>(
    db: impl sqlx::SqliteExecutor<'e>,
    device: i64,
    account: Option<i64>,
) -> Result<bool, sqlx::Error> {
    let updated = sqlx::query(
        "UPDATE device_policy SET music_spotify_account = ?, updated_at = datetime('now') \
         WHERE device_id = ? AND (? IS NULL OR EXISTS \
           (SELECT 1 FROM music_spotify_accounts WHERE id = ?))",
    )
    .bind(account)
    .bind(device)
    .bind(account)
    .bind(account)
    .execute(db)
    .await?;
    Ok(updated.rows_affected() == 1)
}

/// `POST /music/storytel/phones/{id}` (`on` = the switch; design 47 §1.7): Storytel on that phone,
/// from Music › Settings' "On phones" row - `music_storytel` alone (Device › Music's form writes
/// the phone's other settings with it). The phone is nudged and the change logged as there; an
/// unknown phone is a 400. Back to the row, open (`?storytel=phones#storytel-phones`).
pub async fn save_storytel_phone(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<FormMap>,
) -> Response {
    let on = form.contains_key("on");
    let updated = sqlx::query(
        "UPDATE device_policy SET music_storytel = ?, updated_at = datetime('now') \
         WHERE device_id = ?",
    )
    .bind(on)
    .bind(id)
    .execute(&state.db)
    .await;
    match updated {
        Ok(done) if done.rows_affected() == 1 => {}
        Ok(_) => {
            return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.music_unknown_phone");
        }
        Err(err) => return server_error(lang, err, "couldn't save Storytel on a phone"),
    }
    nudge(&state, &[id]);
    log_event(
        &state,
        &admin,
        "music_phone_settings",
        security::Detail::words(
            if on {
                "security.detail.music.storytel.on"
            } else {
                "security.detail.music.storytel.off"
            },
            &[("device", &id.to_string())],
        )
        .with_facts(format!("device {id}")),
    )
    .await;
    Redirect::to("/music/settings?storytel=phones#storytel-phones").into_response()
}

/// `POST /devices/{id}/music/entries/{entry_id}` (`selected` = ticked): one auto-saving switch on
/// Device › Music, back to its row (`/devices/{id}/music#music-entry-<id>`). Ticking is refused when
/// the phone's library would pass the limit (QA #4): back to the row with `?music_notice=too_big`.
/// An entry deleted since the page loaded returns to the list (`#library`), an unknown phone is a
/// 404.
pub async fn set_device_entry(
    State(state): State<AppState>,
    lang: Lang,
    Path((id, entry_id)): Path<(i64, i64)>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<FormMap>,
) -> Response {
    let selected = form.contains_key("selected");
    let found: Result<(bool, Option<String>), sqlx::Error> = async {
        let device: bool = sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM devices WHERE id = ?)")
            .bind(id)
            .fetch_one(&state.db)
            .await?;
        let entry: Option<String> =
            sqlx::query_scalar("SELECT name FROM music_entries WHERE id = ?")
                .bind(entry_id)
                .fetch_optional(&state.db)
                .await?;
        Ok((device, entry))
    }
    .await;
    let name = match found {
        Ok((true, Some(name))) => name,
        // Deleted since the page loaded (another tab, a double tap): back to the list, nothing
        // written - never an error page for a row that is simply gone.
        Ok((true, None)) => {
            return Redirect::to(&format!("/devices/{id}/music#library")).into_response();
        }
        Ok((false, _)) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found");
        }
        Err(err) => return server_error(lang, err, "music tick lookup failed"),
    };
    if selected {
        // The size check and the tick in one write transaction (qa-21-step1-code #6): two quick
        // ticks can't pass the limit together.
        let ticked: Result<bool, sqlx::Error> = async {
            let mut tx = state.db.begin_with("BEGIN IMMEDIATE").await?;
            if !music::tick_fits(&mut tx, id, entry_id).await? {
                return Ok(false);
            }
            sqlx::query(
                "INSERT OR IGNORE INTO device_music_entries (device_id, entry_id) VALUES (?, ?)",
            )
            .bind(id)
            .bind(entry_id)
            .execute(&mut *tx)
            .await?;
            tx.commit().await?;
            Ok(true)
        }
        .await;
        match ticked {
            Ok(true) => {}
            Ok(false) => {
                return crate::settings_log::refused(Redirect::to(&format!(
                    "/devices/{id}/music?music_notice=too_big&music_entry={entry_id}#music-entry-{entry_id}"
                )));
            }
            Err(err) => return server_error(lang, err, "couldn't tick a music entry"),
        }
    } else if let Err(err) =
        sqlx::query("DELETE FROM device_music_entries WHERE device_id = ? AND entry_id = ?")
            .bind(id)
            .bind(entry_id)
            .execute(&state.db)
            .await
    {
        return server_error(lang, err, "couldn't untick a music entry");
    }
    nudge(&state, &[id]);
    // A ticked entry may now follow the setting instead of once a day (design 21b §2.2).
    state.music_sweep.wake();
    log_event(
        &state,
        &admin,
        "music_phone_entry",
        security::Detail::words(
            if selected {
                "security.detail.music.phone_entry.on"
            } else {
                "security.detail.music.phone_entry.off"
            },
            &[("device", &id.to_string()), ("name", &name)],
        )
        .with_facts(format!("device {id}")),
    )
    .await;
    // Back to that row, not the page's top (qa-21-step1-code #8).
    Redirect::to(&format!("/devices/{id}/music#music-entry-{entry_id}")).into_response()
}

/// `POST /devices/{id}/music`: the two mobile-data switches (`stream_mobile_data`,
/// `download_mobile_data`; design 30 §3), the volume cap (`volume_cap`: "off" or one of
/// [VOLUME_CAPS]), the music storage limit (`storage_limit`: "none" or one of [STORAGE_LIMITS]) and
/// Storytel on this phone (`storytel`). One auto-saving form (Device › Music's settings, design 31
/// §5.6: one group) marked `v=2`: a post without the marker or the storage limit is a 400 and writes
/// nothing; a missing checkbox is off; back to `/devices/{id}/music#music-settings`.
pub async fn save_device_settings(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<FormMap>,
) -> Response {
    if field(&form, "v") != "2" {
        return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.out_of_date");
    }
    let stream = form.contains_key("stream_mobile_data");
    let download = form.contains_key("download_mobile_data");
    let storytel = form.contains_key("storytel");
    let cap = match field(&form, "volume_cap").trim() {
        "" | "off" => None,
        value => match value.parse::<i64>() {
            Ok(pct) if VOLUME_CAPS.contains(&pct) => Some(pct),
            _ => {
                return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.music_volume_cap");
            }
        },
    };
    // `None` is no limit.
    let limit: Option<i64> = match field(&form, "storage_limit").trim() {
        "none" => None,
        value => match value.parse::<i64>() {
            Ok(gb) if STORAGE_LIMITS.contains(&gb) => Some(gb),
            _ => {
                return crate::i18n::error(
                    lang,
                    StatusCode::BAD_REQUEST,
                    "error.music_storage_limit",
                );
            }
        },
    };
    let updated: Result<Option<Option<i64>>, sqlx::Error> = sqlx::query_scalar(
        "UPDATE device_policy SET music_stream_mobile_data = ?, music_download_mobile_data = ?, \
         music_volume_cap_pct = ?, music_storytel = ?, \
         music_storage_limit_gb = ?, \
         updated_at = datetime('now') WHERE device_id = ? RETURNING music_storage_limit_gb",
    )
    .bind(stream)
    .bind(download)
    .bind(cap)
    .bind(storytel)
    .bind(limit)
    .bind(id)
    .fetch_optional(&state.db)
    .await;
    let stored_limit = match updated {
        Ok(None) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found");
        }
        Ok(Some(stored)) => stored,
        Err(err) => return server_error(lang, err, "couldn't save a phone's music settings"),
    };
    nudge(&state, &[id]);
    // "2 GB" and "80 %" are facts; "no limit" and "off" words of ours, worded for the reader.
    let device = id.to_string();
    let limit = music::storage_limit(stored_limit).map(|gb| format!("{gb} GB"));
    let cap_text = cap.map(|c| format!("{c} %"));
    let mut params = vec![("device", device.as_str())];
    params.extend(limit.as_deref().map(|limit| ("limit", limit)));
    params.extend(cap_text.as_deref().map(|cap| ("cap", cap)));
    let mut detail = security::Detail::words("security.detail.music.phone_settings", &params);
    if limit.is_none() {
        detail = detail.word("limit", "security.detail.no_limit");
    }
    if cap_text.is_none() {
        detail = detail.word("cap", "security.detail.off");
    }
    log_event(
        &state,
        &admin,
        "music_phone_settings",
        detail
            .word("stream", on_off_key(stream))
            .word("download", on_off_key(download))
            .word("storytel", on_off_key(storytel))
            .with_facts(format!("device {id}")),
    )
    .await;
    Redirect::to(&format!("/devices/{id}/music#music-settings")).into_response()
}

/// `POST /devices/{id}/music/sonos-rooms` (design 26a §5.5): the "All rooms" switch (`all`) or the
/// ticked rooms (`room`, repeated: speaker uids). With the switch on the stored scope is NULL (every
/// room); off, it is the ticked rooms - none ticked is none allowed. While the switch is on the card
/// sends every room as a hidden field, so turning it off keeps them all ticked until the parent
/// unticks one. One auto-saving form; back to Device › Music's `#music-sonos`.
pub async fn save_device_sonos_rooms(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<Vec<(String, String)>>,
) -> Response {
    let all = form.iter().any(|(key, _)| key == "all");
    let mut rooms: Vec<String> = Vec::new();
    for (key, value) in &form {
        if key != "room" {
            continue;
        }
        if !music::is_sonos_uid(value) {
            return refused_rooms(id, "sonos_unknown");
        }
        if !rooms.contains(value) {
            rooms.push(value.clone());
        }
    }
    if rooms.len() > music::MAX_SONOS_ROOMS {
        return refused_rooms(id, "sonos_too_many");
    }
    let stored = (!all).then(|| serde_json::to_string(&rooms).expect("a list of strings"));
    let saved: Result<Option<Option<String>>, sqlx::Error> = async {
        let updated = sqlx::query(
            "UPDATE device_policy SET music_sonos_rooms_json = ?, updated_at = datetime('now') \
             WHERE device_id = ?",
        )
        .bind(&stored)
        .bind(id)
        .execute(&state.db)
        .await?;
        if updated.rows_affected() == 0 {
            return Ok(None);
        }
        // The room names for the log, from the phone's latest report.
        sqlx::query_scalar(
            "SELECT music_state_json FROM device_status WHERE device_id = ? \
             ORDER BY reported_at DESC, id DESC LIMIT 1",
        )
        .bind(id)
        .fetch_optional(&state.db)
        .await
        .map(|report: Option<Option<String>>| Some(report.flatten()))
    }
    .await;
    let report = match saved {
        Ok(Some(report)) => music::parse_music_state(report.as_deref()),
        Ok(None) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found");
        }
        Err(err) => return server_error(lang, err, "couldn't save a phone's Sonos rooms"),
    };
    nudge(&state, &[id]);
    let names: Vec<String> = rooms
        .iter()
        .map(|uid| {
            report
                .as_ref()
                .and_then(|r| r.sonos_rooms.iter().find(|room| &room.uid == uid))
                .filter(|room| !room.name.is_empty())
                .map_or_else(|| uid.clone(), |room| room.name.clone())
        })
        .collect();
    let device = id.to_string();
    let detail = if all {
        security::Detail::words("security.detail.music.sonos.all", &[("device", &device)])
    } else if names.is_empty() {
        security::Detail::words("security.detail.music.sonos.none", &[("device", &device)])
    } else {
        security::Detail::words(
            "security.detail.music.sonos.only",
            &[
                ("device", &device),
                (
                    "rooms",
                    crate::audit::clip(&names.join(", "), MAX_ROOMS_EVENT_CHARS),
                ),
            ],
        )
    }
    .with_facts(format!("device {id}"));
    // Up to 32 names the phone sent: the row keeps a short detail (qa-26a-step3c-code L5).
    log_event(&state, &admin, "music_sonos_rooms_changed", detail).await;
    Redirect::to(&format!("/devices/{id}/music#music-sonos")).into_response()
}

/// The security event's detail is cut to this many characters.
const MAX_ROOMS_EVENT_CHARS: usize = 300;

/// A refused Sonos save: back to the rooms with the reason by them, nothing stored (qa-26a-step3c-code
/// L4; the form is a row of auto-saving ticks, so the page as it was is the values as entered).
fn refused_rooms(id: i64, code: &str) -> Response {
    crate::settings_log::refused(Redirect::to(&format!(
        "/devices/{id}/music?music_notice={code}#music-sonos"
    )))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn upload_names_keep_only_the_last_component() {
        assert_eq!(
            original_name(Some("C:\\Musikk\\01 Sang.mp3")),
            "01 Sang.mp3"
        );
        assert_eq!(original_name(Some("../../etc/passwd")), "passwd");
        assert_eq!(original_name(None), "");
        assert_eq!(duration_text(Some(3_723_000)).as_deref(), Some("1:02:03"));
        assert_eq!(duration_text(Some(61_000)).as_deref(), Some("1:01"));
    }
}

#[cfg(test)]
mod fix_tests {
    use super::*;

    /// qa-21-step1-code #5: the free space is looked at before the first byte and every 64 MB.
    #[test]
    fn the_disk_guard_stops_below_the_floor() {
        let dir = tempfile::tempdir().unwrap();
        let mut guard = DiskGuard::new(dir.path(), u64::MAX);
        assert_eq!(guard.check(0), Err(NoSpace));
        let mut guard = DiskGuard::new(dir.path(), 0);
        assert!(guard.check(0).is_ok());
        // Not looked at again before the next 64 MB (a floor that can't be met would show it).
        guard.floor = u64::MAX;
        assert!(guard.check(DISK_CHECK_BYTES - 1).is_ok());
        assert_eq!(guard.check(DISK_CHECK_BYTES), Err(NoSpace));
    }

    /// Test gap: an entry deleted while one of its uploads is on its way - the file goes, nothing
    /// is stored (the directory is gone, or the foreign key refuses the row).
    #[tokio::test]
    async fn an_upload_into_a_deleted_entry_leaves_no_file() {
        let app = crate::tests::TestApp::new().await;
        let tags = music::AudioTags {
            ext: "wav",
            title: None,
            artist: None,
            album: None,
            track_no: None,
            duration_ms: None,
            picture: None,
        };
        for directory_gone in [true, false] {
            let id: i64 = sqlx::query_scalar(
                "INSERT INTO music_entries (name, category_id, source, key) \
                 VALUES ('X', 1, 'own', ?) RETURNING id",
            )
            .bind(music::new_own_key())
            .fetch_one(&app.db)
            .await
            .unwrap();
            let dir = app.state.music_files_dir.join(id.to_string());
            std::fs::create_dir_all(&dir).unwrap();
            let temp_path = app.state.music_files_dir.join(format!("upload-{id}.part"));
            std::fs::write(&temp_path, b"audio").unwrap();
            // delete_entry meanwhile: the row goes, and (first case) the directory.
            sqlx::query("DELETE FROM music_entries WHERE id = ?")
                .bind(id)
                .execute(&app.db)
                .await
                .unwrap();
            if directory_gone {
                std::fs::remove_dir_all(&dir).unwrap();
            }
            let temp = TempFile {
                path: temp_path.clone(),
                keep: false,
            };
            let kept = keep_upload(&app.state, id, temp, 5, "abc", "a.wav", &tags).await;
            assert_eq!(kept, Kept::Failed, "directory gone: {directory_gone}");
            assert!(!temp_path.exists());
            let left = std::fs::read_dir(&dir).map(|d| d.count()).unwrap_or(0);
            assert_eq!(left, 0, "directory gone: {directory_gone}");
            let rows: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM music_files")
                .fetch_one(&app.db)
                .await
                .unwrap();
            assert_eq!(rows, 0);
        }
    }
}
