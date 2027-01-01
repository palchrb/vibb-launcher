mod admin_auth;
mod airplane_mode;
mod apk;
mod app_display;
mod app_downloads;
mod app_groups;
mod app_icons;
mod app_logos;
mod app_permissions;
mod attention;
mod attestation;
mod audit;
mod backup_schema;
mod blocked_numbers;
mod boot_witness;
mod builtin;
mod caldav;
mod calendar;
mod calendar_feeds;
mod calendar_kid_events;
mod catalog_holds;
mod clock_skew;
mod config;
#[cfg(test)]
mod contracts;
mod crashes;
mod device_key;
mod device_routes;
mod display_time;
mod dns_engine;
mod dns_server;
mod emergency;
mod enrol_key;
mod enrollment;
mod fdroid;
mod follow;
mod gate;
mod handlers;
mod i18n;
mod ics;
mod install_failure;
mod install_now;
mod integration_health;
mod integrations;
mod jar_signature;
mod keyboard_dictionary;
mod keys;
mod kid_lock;
mod kid_pin;
mod kiosk_escapes;
mod launcher_check;
mod limits;
mod lock;
mod lock_glance;
mod lock_now;
mod logins;
mod map_tiles;
mod mmsc_hosts;
mod mobile_network;
mod models;
mod music;
mod music_icons;
mod music_import;
mod music_net;
mod music_secret;
mod music_sources;
mod music_sweep;
mod net;
mod notification_channels;
mod notification_listeners;
mod parent_events;
mod parent_notes;
mod parent_pin;
mod parents;
mod passkeys;
mod phone;
mod phone_status;
mod photos;
mod play;
mod push;
mod retention;
mod screen_time;
mod screen_week;
mod security;
mod server_tls;
mod settings_log;
mod setup_status;
mod shortcuts;
mod sms;
mod sound_mode;
mod spotify;
mod startup;
mod status_bar;
mod status_heartbeat;
mod storytel;
mod streams;
mod system_apps;
#[cfg(test)]
mod tests;
mod time_answers;
mod time_rules;
mod time_state;
mod unified_push;
mod wallpapers;
mod weather;
mod weather_cache;
mod webauthn;
mod webpush;
mod window_relock;
mod zone_networks;
mod zones;

use axum::Router;
use axum::extract::DefaultBodyLimit;
use axum::http::StatusCode;
use axum::middleware::from_fn_with_state;
use axum::response::{IntoResponse, Redirect, Response};
use axum::routing::{get, post};
use sqlx::SqlitePool;
use sqlx::sqlite::{SqliteConnectOptions, SqlitePoolOptions, SqliteSynchronous};
use std::str::FromStr;
use tower_http::compression::Predicate as _;
use tower_http::services::ServeDir;
use tower_sessions::SessionManagerLayer;
use tower_sessions::session_store::ExpiredDeletion;
use tower_sessions_sqlx_store::SqliteStore;

#[derive(Clone)]
pub struct AppState {
    pub db: SqlitePool,
    /// The admin session cookie's name (`security::session_cookie_name`, `INSECURE_COOKIES`):
    /// the sign-in log's "came with a session cookie" asks for this one alone.
    pub session_cookie: &'static str,
    /// The compiled blocklist every device's on-device filter resolves its own effective list
    /// from - see `dns_engine::CompiledBlocklist`'s doc comment. This server no longer runs a
    /// live DNS server itself (Phase E of the on-device-filtering migration retired it, see
    /// CLAUDE.md) - filtering happens entirely on-device now.
    pub dns_compiled: dns_engine::SharedCompiledBlocklist,
    /// Broadcasts a device id the instant a command is queued for it (see
    /// `handlers::locate::queue_command`) - lets `handlers::device_api::commands_stream`'s SSE
    /// connection wake a connected device immediately instead of waiting for its next 2-minute
    /// policy poll. A `send` with no active subscribers (device offline/asleep) is expected and
    /// harmless - that device just picks the command up on its next regular poll instead, same as
    /// before this existed.
    pub command_notify: tokio::sync::broadcast::Sender<i64>,
    /// Fork-specific settings from env vars (release repo, launcher provisioning values) - see
    /// `config::ForkConfig`.
    pub config: std::sync::Arc<config::ForkConfig>,
    /// This server's own version ([APP_VERSION] by Software Updates' parser,
    /// [server_version]): the releases of ours that name a newer one are held (design 140). A
    /// field so a test can run another.
    pub server_version: (u64, u64, u64),
    /// `data/` (a temp dir in tests): the backups, their schedule and a restore's marker
    /// (`handlers::backups`), so a test can drive them without touching the working directory.
    pub data_dir: std::sync::Arc<std::path::PathBuf>,
    /// Where contact photos are stored (`data/contact_photos`; a temp dir in tests) - see
    /// `photos`.
    pub photo_dir: std::sync::Arc<std::path::PathBuf>,
    /// The contact photos' kept originals (`data/contact_photo_originals`; a temp dir in tests) - their own
    /// directory (`photos::CONTACT_ORIGINALS`, migration 0123), the parent's alone: never served to a phone.
    pub photo_original_dir: std::sync::Arc<std::path::PathBuf>,
    /// Each DNS blocklist feed's last good domains (`dns_engine`, QA of the security wave, Low 8):
    /// a feed that can't be downloaded after a restart is loaded from here.
    pub dns_feed_dir: std::sync::Arc<std::path::PathBuf>,
    /// Where wallpaper images are stored (`data/wallpapers`; a temp dir in tests) - its own
    /// directory, because `photos::prune` deletes every file there no contact references.
    pub wallpaper_dir: std::sync::Arc<std::path::PathBuf>,
    /// The phones' own pictures (`data/device_avatars`; a temp dir in tests) - its own store,
    /// `photos::DEVICE_AVATARS`, backed up like the contact photos.
    pub avatar_dir: std::sync::Arc<std::path::PathBuf>,
    /// The apps' real logos the phones drew (`data/app_logos`; a temp dir in tests, design 87): shared by every
    /// phone, never backed up - `app_logos`.
    pub app_logo_dir: std::sync::Arc<std::path::PathBuf>,
    /// The app logos' refusals, upload budgets and full-store log lines, in memory only (`app_logos::Memory`).
    pub app_logos: std::sync::Arc<app_logos::Memory>,
    /// Which phones hold the SSE command stream open right now, in memory only (design 19 Q1):
    /// the device page's "Instant changes" line. See `streams`.
    pub command_streams: std::sync::Arc<streams::CommandStreams>,
    /// Which catalog apps are syncing and how each one's last sync ended - one sync per app at a
    /// time (`handlers::tracked_apps::AppSyncs`).
    pub app_syncs: std::sync::Arc<handlers::tracked_apps::AppSyncs>,
    /// One manual APK upload at a time, across all catalog apps (code QA M1 of the upstream fixes):
    /// `handlers::tracked_apps::upload_tracked_app_release`.
    pub apk_upload: std::sync::Arc<tokio::sync::Semaphore>,
    /// Where catalog apps' cached APKs are stored (`data/tracked_apps/<app id>/`; a temp dir in
    /// tests) - see `handlers::tracked_apps`.
    pub tracked_apps_dir: std::sync::Arc<std::path::PathBuf>,
    /// Vibb music (design 21): the parent's own audio files (`data/music_files/<entry id>/`, never
    /// backed up) and the cover store (`data/music_covers`, `photos::MUSIC_COVERS`).
    pub music_files_dir: std::sync::Arc<std::path::PathBuf>,
    pub music_cover_dir: std::sync::Arc<std::path::PathBuf>,
    /// Episode art the sweep fetched (`data/music_art`, `photos::MUSIC_ART`, design 27): its own
    /// store, never backed up.
    pub music_art_dir: std::sync::Arc<std::path::PathBuf>,
    /// The key the Storytel login is sealed with (`music_secret`); `None` = Storytel is off.
    pub music_key: Option<std::sync::Arc<music_secret::MusicKey>>,
    /// The key the Child PIN is sealed with (`kid_pin`, design 59 §2.1, `data/keys/kid-pin.key`);
    /// `None` = PINs are saved without a copy to send or show. Never the lock itself.
    pub kid_pin_key: Option<std::sync::Arc<music_secret::MusicKey>>,
    /// Every music source fetch - the add check, the sweep, source covers (design 21b §2.1/§2.7):
    /// `music_net::HttpSource` behind the one gate (`music_net::Gated`); canned in the tests.
    pub music_fetch: std::sync::Arc<dyn music_net::Source>,
    /// The music sweep's wake-up and what it is checking (`music_sweep::Sweep`).
    pub music_sweep: std::sync::Arc<music_sweep::Sweep>,
    /// Each phone's built music library, under the library revision (`music::LibraryCache`).
    pub music_libraries: std::sync::Arc<music::LibraryCache>,
    /// The server's one Storytel session (design 26b §2.1): the JWT and the last shelf in memory,
    /// one login at a time (`storytel::Account`).
    pub storytel: std::sync::Arc<storytel::Account>,
    /// Spotify (design 26c §2): the environment's settings, the unfinished logins and each
    /// account's access token in memory, one refresh per account at a time
    /// (`spotify::Accounts`).
    pub spotify: std::sync::Arc<spotify::Accounts>,
    /// Where this server listens and whom it believes (design 22 §2): `net::NetConfig`.
    pub net: std::sync::Arc<net::NetConfig>,
    /// Security events that come in floods, written at most once a minute per client
    /// (`audit::EventThrottle`).
    pub audit: std::sync::Arc<audit::EventThrottle>,
    /// The device API's limits and each phone's last access, in memory (`limits::Limits`).
    pub limits: std::sync::Arc<limits::Limits>,
    /// `token_hash -> device id`, so a token check never touches the database
    /// (`security::TokenIndex`).
    pub tokens: std::sync::Arc<security::TokenIndex>,
    /// The phones' hardware keys (design 129): the key index, the signature clock, the nonces and Google's
    /// revocation list, in memory (`device_key::DeviceKeys`).
    pub device_keys: std::sync::Arc<device_key::DeviceKeys>,
    /// Whether a typed enrollment code is live, and the typed-code pause (`enrollment`).
    pub enrollment: std::sync::Arc<enrollment::Enrollment>,
    /// argon2 off the async workers, one at a time with a short queue (`admin_auth`).
    pub passwords: std::sync::Arc<admin_auth::PasswordGate>,
    /// Passkeys (design 74): `PASSKEY_RP_ID`/`PASSKEY_ORIGINS` as checked at start and the
    /// ceremonies' challenges, in memory only (`passkeys::Passkeys`).
    pub passkeys: std::sync::Arc<passkeys::Passkeys>,
    /// Web Push to the parents' devices (design 35 §4): the VAPID key (`None` = push is off),
    /// the transport (scripted in the tests) and the sender's wake-up (`push::Push`).
    pub push: std::sync::Arc<push::Push>,
    /// The kid's events written to a CalDAV calendar (design 72b): the write job's wake-up and the tests' clock
    /// (`calendar_kid_events::KidWrites`).
    pub kid_writes: std::sync::Arc<calendar_kid_events::KidWrites>,
    /// Design 161 D19: the Monday report's wake-up - a phone's posted days may hold the Sunday it waits for.
    pub screen_week: std::sync::Arc<tokio::sync::Notify>,
    /// The newest server release, read from GitHub off the request path
    /// (`handlers::system_update::ServerRelease`).
    pub server_release: std::sync::Arc<handlers::system_update::ServerRelease>,
    /// The setup QR's launcher check (design 86), read off the request path
    /// (`launcher_check::LauncherCheck`).
    pub launcher_check: std::sync::Arc<launcher_check::LauncherCheck>,
    /// MET's requests (design 75 §3.3): their own `music_net::HttpSource` behind their own gate, never the music
    /// fetch's (a card's nowcast must not queue behind a 120 s feed); canned in the tests.
    pub weather_fetch: std::sync::Arc<dyn music_net::Source>,
    /// The web filter's list downloads (`dns_engine::compile_blocklist`): their own `music_net::HttpSource`, public
    /// addresses only, never the music fetch's gate (a 30 MB list must not hold a cover); canned in the tests.
    pub blocklist_fetch: std::sync::Arc<dyn music_net::Source>,
    /// The PWA's map tiles from OpenStreetMap (`map_tiles`): their own `music_net::HttpSource`, public addresses
    /// only; canned in the tests.
    pub tile_fetch: std::sync::Arc<dyn music_net::Source>,
    /// The map tile cache's download gate and budget (`map_tiles::MapTiles`).
    pub map_tiles: std::sync::Arc<map_tiles::MapTiles>,
    /// The weather's caches in memory, its locks and the phones' ask limits
    /// (`weather_cache::Weather`).
    pub weather: std::sync::Arc<weather_cache::Weather>,
    /// App push (design 108): the `up` channel and its coalescing, the push routes' buckets and slots, in memory
    /// only (`unified_push::UnifiedPush`).
    pub unified_push: std::sync::Arc<unified_push::UnifiedPush>,
    /// The integrations behind the boundary (`integrations`, design 110's pilot): each one's own state, client and
    /// cache; the core reaches them only through `integrations::Integration`.
    pub integrations: integrations::Integrations,
}

pub const APP_VERSION: &str = concat!("v", env!("CARGO_PKG_VERSION"));

/// [APP_VERSION] as Software Updates reads a version (design 140 §4.1); `server_version_is_x_y_z`
/// pins that it reads.
pub fn server_version() -> (u64, u64, u64) {
    handlers::system_update::parse_version(APP_VERSION).unwrap_or_default()
}

/// The log filter: `rust_log` (RUST_LOG) or `info`, with reqwest never logging below `info`
/// (design 26b QA L10, code QA L2): the Storytel login's URL carries the e-mail and the encrypted
/// password (`pwd=`), and a reqwest version may log URLs at `debug` (0.12 logged each redirect's;
/// the 0.13 in the lock doesn't). Every `reqwest`/`reqwest::*` directive of `rust_log` is dropped
/// first, so a more specific one can't get past the floor. Defence in depth: it covers reqwest's
/// own events only.
pub fn log_filter(rust_log: Option<&str>) -> tracing_subscriber::EnvFilter {
    let own: Option<String> = rust_log.map(|value| {
        value
            .split(',')
            .filter(|directive| {
                let target = directive
                    .trim()
                    .split(['[', '='])
                    .next()
                    .unwrap_or("")
                    .trim();
                target != "reqwest" && !target.starts_with("reqwest::")
            })
            .collect::<Vec<_>>()
            .join(",")
    });
    own.filter(|value| !value.trim().is_empty())
        .and_then(|value| tracing_subscriber::EnvFilter::try_new(value).ok())
        .unwrap_or_else(|| tracing_subscriber::EnvFilter::new("info"))
        .add_directive("reqwest=info".parse().expect("a valid directive"))
}

#[tokio::main]
async fn main() {
    // Everything this process writes (the database, backups, keys) is for the
    // service user alone (security review M2): the systemd unit says so too, the container can't.
    rustix::process::umask(rustix::fs::Mode::from_raw_mode(0o077));
    dotenvy::dotenv().ok();
    // `info` unless RUST_LOG says otherwise: the startup lines (where the server listens, the
    // generated first password's file, the Storytel key) must reach the journal and `docker
    // logs`. tracing-subscriber's own default is errors only. reqwest never logs below `info`
    // here, whatever RUST_LOG says (`log_filter`).
    tracing_subscriber::fmt()
        .with_env_filter(log_filter(std::env::var("RUST_LOG").ok().as_deref()))
        .init();

    // Subcommands (design 22 §3.2.3, §6): run against the same .env and database, then exit.
    let args: Vec<String> = std::env::args().skip(1).collect();
    if let Some(command) = args.first() {
        std::process::exit(run_command(command, &args[1..]).await);
    }

    tracing::info!("Vibb Phone server {APP_VERSION} starting");

    // Rustls 0.23+ requires an explicit process-wide default crypto provider
    // before any TLS connection works - without this, the DNS filter's
    // upstream (DNS-over-TLS) forwarding silently fails with
    // NetError(NoConnections), no clearer error given. "ring" to match
    // hickory-resolver's "tls-ring" feature.
    rustls::crypto::ring::default_provider()
        .install_default()
        .expect("failed to install default rustls crypto provider");

    let database_url =
        std::env::var("DATABASE_URL").unwrap_or_else(|_| "sqlite://data/kidphone.db".into());
    let net_config = net::NetConfig::from_env();
    if !net_config.admin_device_api && net_config.device_bind_addr.is_none() {
        tracing::error!(
            "ADMIN_DEVICE_API=off and no DEVICE_BIND_ADDR: no listener would serve the phones - \
             set DEVICE_BIND_ADDR, or ADMIN_DEVICE_API=on"
        );
        std::process::exit(2);
    }
    // Design 74 D4.1/D4.2: a bad PASSKEY_RP_ID or PASSKEY_ORIGINS refuses to start, with the reason.
    let passkey_config = match webauthn::PasskeyConfig::from_env() {
        Ok(config) => config,
        Err(reason) => {
            tracing::error!("{reason}");
            std::process::exit(2);
        }
    };
    if net_config.device_bind_addr.as_deref() == Some(net_config.bind_addr.as_str()) {
        tracing::error!(
            "BIND_ADDR and DEVICE_BIND_ADDR are both {} - give the phone listener its own port",
            net_config.bind_addr
        );
        std::process::exit(2);
    }

    // data/ must be writable before anything else (design 22 §6: a bind mount isn't seeded from
    // the image).
    // Design 116 §5: data/backups too - in Docker a folder on the host, which must belong to uid 65532.
    for dir in ["data", "data/backups"] {
        if let Err(err) = startup::check_data_writable(std::path::Path::new(dir)) {
            tracing::error!("{err}");
            std::process::exit(1);
        }
    }
    startup::sweep_scratch(std::path::Path::new("data"));

    // A restore asked for in data/restore_request (the PWA's in the container, the owner's over
    // SSH on a systemd install): applied before the database is opened, and undone if the
    // restored one won't open.
    let db_path = startup::sqlite_path(&database_url);
    // A backup the backup check refused: logged in the live database once it is open.
    let mut refused_check = None;
    let restored = match &db_path {
        Some(path) => {
            match startup::apply_restore_request(std::path::Path::new("data"), path).await {
                Ok(restored) => restored,
                Err(err) => {
                    tracing::error!("restore refused, the database is unchanged: {err}");
                    refused_check = err.check;
                    None
                }
            }
        }
        None => None,
    };
    let (db, restored) = match try_connect_db(&database_url).await {
        Ok(db) => (db, restored),
        Err(err) => match (&restored, &db_path) {
            (Some(restore), Some(path)) => {
                tracing::error!(
                    "the restored backup {} doesn't open ({err}) - putting the previous database \
                     back",
                    restore.filename
                );
                if let Err(undo) = startup::undo_restore(path, restore) {
                    tracing::error!("{undo}");
                    std::process::exit(1);
                }
                (connect_db(&database_url).await, None)
            }
            _ => {
                tracing::error!("{err}");
                std::process::exit(1);
            }
        },
    };
    if let Some(restore) = &restored {
        tracing::info!("restored the backup {}", restore.filename);
        startup::record_restore(&db, restore).await;
    }
    if let Some(refusal) = &refused_check {
        startup::record_restore_refused(&db, refusal).await;
    }

    security::bootstrap_admin(&db, std::path::Path::new("data")).await;
    // Design 132 §4.2: the Child PINs this server can never send to Android's lock, counted once.
    kid_lock::log_legacy_pins(&db).await;

    let session_store = SqliteStore::new(db.clone());
    session_store
        .migrate()
        .await
        .expect("failed to run session store migrations");
    if restored.is_some() {
        startup::forget_sessions(&db).await;
    }

    tokio::task::spawn(
        session_store
            .clone()
            .continuously_delete_expired(tokio::time::Duration::from_secs(60 * 60)),
    );

    let insecure_cookies = std::env::var("INSECURE_COOKIES")
        .map(|v| v == "true" || v == "1")
        .unwrap_or(false);
    if insecure_cookies {
        tracing::warn!(
            "INSECURE_COOKIES is set - session cookies will be sent over plain HTTP. \
             This is for local LAN testing only and must never be set in production."
        );
    }

    let session_layer = security::session_layer(
        session_store,
        insecure_cookies,
        net_config.session_inactivity_days,
    );

    let fork_config = config::ForkConfig::from_env();
    if fork_config.launcher_signature_checksum.is_none() {
        tracing::warn!(
            "LAUNCHER_SIGNATURE_CHECKSUM is not set - the provisioning page shows no QR code \
             until it is (see DEPLOY.md)"
        );
    }
    // Design 129b §7 (H3): said at every start while the emulator profile is compiled in - and never in a build
    // without debug assertions (the compile_error! in attestation/mod.rs; this is a second guard against a profile
    // that turns them on for release).
    #[cfg(feature = "emulator_keys")]
    if !cfg!(debug_assertions) {
        panic!("emulator_keys is for debug builds only");
    }
    #[cfg(feature = "emulator_keys")]
    tracing::warn!(
        "built with emulator_keys: this server accepts emulator test keys, which anyone can forge - for the \
         emulator gate only (debug launcher, LAUNCHER_DEBUG_SIGNATURE_CHECKSUM {})",
        if fork_config.launcher_debug_signature_checksum.is_some() {
            "set"
        } else {
            "not set: every emulator key is refused `app`"
        }
    );

    // The Storytel login's key (design 21, QA #10): .env's MUSIC_SECRET_KEY, else our own key file
    // in data/keys/ (the only place the unit lets us write; no backup copies it), made on the first
    // start.
    let music_key_file = std::env::var("MUSIC_SECRET_KEY_FILE")
        .ok()
        .filter(|v| !v.trim().is_empty())
        .unwrap_or_else(|| music_secret::DEFAULT_KEY_FILE.to_string());
    let music_key = match music_secret::load(
        std::env::var("MUSIC_SECRET_KEY").ok().as_deref(),
        std::path::Path::new(&music_key_file),
    ) {
        Ok(key) => {
            if std::env::var("MUSIC_SECRET_KEY").is_ok_and(|v| !v.trim().is_empty()) {
                tracing::info!("Storytel logins are sealed with MUSIC_SECRET_KEY from .env");
            } else {
                tracing::info!("Storytel logins are sealed with the key in {music_key_file}");
            }
            Some(std::sync::Arc::new(key))
        }
        Err(err) => {
            tracing::error!("Storytel logins are off: {err}");
            None
        }
    };

    // The Child PIN's key (design 59 §2.1): its own file in data/keys/, made on the first start; a
    // file that doesn't parse is never replaced, and a Child PIN can't be saved until it reads
    // (design 132 §4.2).
    let kid_pin_key = match kid_pin::load(std::path::Path::new(kid_pin::DEFAULT_KEY_FILE)) {
        Ok(key) => Some(std::sync::Arc::new(key)),
        Err(err) => {
            tracing::error!(
                "Child PINs can't be kept to send to a phone or show (Android's lock): {err}"
            );
            None
        }
    };

    // Web Push's key (design 35 §4.1): data/keys/vapid-p256.pk8, made on the first start; a file
    // that doesn't parse turns push off, never replaced.
    let push_key = match push::load_key(std::path::Path::new(push::DEFAULT_KEY_FILE)) {
        Ok(key) => {
            push::forget_other_keys(&db, &key).await;
            Some(std::sync::Arc::new(key))
        }
        Err(err) => {
            tracing::error!("notifications to the parents' devices are off: {err}");
            None
        }
    };
    let push_subject = push::subject_of(std::env::var("VAPID_SUBJECT").ok().as_deref())
        .unwrap_or_else(|warning| {
            tracing::warn!("{warning}");
            None
        });

    // Spotify (design 26c §2.1, §9.3): the family's own client ID may come from .env, and the
    // base overrides are honoured only on loopback (the fake Spotify).
    let spotify_config = spotify::Config::from_env();
    for warning in &spotify_config.warnings {
        tracing::warn!("{warning}");
    }
    if spotify_config.accounts_override || spotify_config.api_override {
        tracing::warn!(
            "Spotify requests go to {} and {} (loopback overrides: the fake Spotify, design 26c \
             §9.3)",
            spotify_config.accounts_base,
            spotify_config.api_base
        );
    }

    // Storytel (design 58 §2.6): STORYTEL_BASE is honoured only on loopback (the fake Storytel).
    let storytel_config = storytel::Config::from_env();
    for warning in &storytel_config.warnings {
        tracing::warn!("{warning}");
    }
    if let Some(base) = &storytel_config.fake_base {
        tracing::warn!(
            "Storytel's login and bookshelf go to {base} (STORYTEL_BASE: the fake Storytel, design \
             58 §2.6); only a login at example.invalid (or a name under it) is sent"
        );
    }

    let (command_notify, _) = tokio::sync::broadcast::channel(64);
    let db_for_keys = db.clone();
    let state = AppState {
        db,
        session_cookie: security::session_cookie_name(insecure_cookies),
        dns_compiled: dns_engine::empty_compiled_blocklist(),
        command_notify,
        config: std::sync::Arc::new(fork_config),
        server_version: server_version(),
        data_dir: std::sync::Arc::new(std::path::PathBuf::from("data")),
        photo_dir: std::sync::Arc::new(std::path::PathBuf::from("data/contact_photos")),
        photo_original_dir: std::sync::Arc::new(std::path::PathBuf::from(
            "data/contact_photo_originals",
        )),
        dns_feed_dir: std::sync::Arc::new(std::path::PathBuf::from("data/dns_feeds")),
        wallpaper_dir: std::sync::Arc::new(std::path::PathBuf::from("data/wallpapers")),
        avatar_dir: std::sync::Arc::new(std::path::PathBuf::from("data/device_avatars")),
        app_logo_dir: std::sync::Arc::new(std::path::PathBuf::from("data/app_logos")),
        app_logos: Default::default(),
        command_streams: Default::default(),
        app_syncs: Default::default(),
        apk_upload: std::sync::Arc::new(tokio::sync::Semaphore::new(1)),
        tracked_apps_dir: std::sync::Arc::new(std::path::PathBuf::from(
            handlers::tracked_apps::TRACKED_APPS_DIR,
        )),
        music_files_dir: std::sync::Arc::new(std::path::PathBuf::from(music::MUSIC_FILES_DIR)),
        music_cover_dir: std::sync::Arc::new(std::path::PathBuf::from(music::MUSIC_COVERS_DIR)),
        music_art_dir: std::sync::Arc::new(std::path::PathBuf::from(music::MUSIC_ART_DIR)),
        music_key,
        kid_pin_key,
        music_fetch: std::sync::Arc::new(music_net::Gated::new(
            std::sync::Arc::new(music_net::HttpSource::new()),
            music_net::REQUEST_SPACING,
        )),
        music_sweep: Default::default(),
        music_libraries: Default::default(),
        storytel: std::sync::Arc::new(storytel::Account::new(storytel_config)),
        spotify: std::sync::Arc::new(spotify::Accounts::new(spotify_config)),
        net: std::sync::Arc::new(net_config),
        audit: Default::default(),
        limits: Default::default(),
        tokens: Default::default(),
        // Design 129 §4.3: the signature clock never steps back across a restart.
        device_keys: std::sync::Arc::new(device_key::DeviceKeys::with_clock(
            device_key::SigClock::starting(
                device_key::stored_clock(&db_for_keys).await,
                chrono::Utc::now().timestamp_millis(),
            ),
        )),
        enrollment: Default::default(),
        passwords: Default::default(),
        passkeys: std::sync::Arc::new(passkeys::Passkeys::new(passkey_config)),
        push: std::sync::Arc::new(
            push::Push::new(
                push_key,
                push_subject,
                std::sync::Arc::new(push::HttpTransport::new()),
            )
            .with_payload(std::env::var("PUSH_PAYLOAD").ok().as_deref()),
        ),
        kid_writes: Default::default(),
        screen_week: Default::default(),
        server_release: Default::default(),
        launcher_check: Default::default(),
        weather_fetch: std::sync::Arc::new(music_net::Gated::new(
            std::sync::Arc::new(music_net::HttpSource::new()),
            music_net::REQUEST_SPACING,
        )),
        weather: Default::default(),
        blocklist_fetch: std::sync::Arc::new(music_net::HttpSource::new()),
        tile_fetch: std::sync::Arc::new(music_net::HttpSource::new()),
        map_tiles: Default::default(),
        unified_push: Default::default(),
        integrations: Default::default(),
    };
    state
        .tokens
        .reload(&state.db)
        .await
        .expect("failed to read the device tokens");
    state
        .device_keys
        .index
        .reload(&state.db)
        .await
        .expect("failed to read the device keys");
    // Design 129 §3 item 10: without the launcher's certificate no phone key can be checked.
    if attestation::signature_digest(state.config.launcher_signature_checksum.as_deref()).is_none()
    {
        tracing::warn!(
            "LAUNCHER_SIGNATURE_CHECKSUM is not set: every phone key registration is refused (the phones keep \
             their bearer token)"
        );
    }
    state.enrollment.refresh(&state.db).await;
    dns_engine::compile_blocklist(&state, &state.dns_compiled).await;
    // After a restore the database may name photos or wallpapers that aren't on disk: take them
    // from the backups, or drop the reference (design 05, 08).
    photos::recover_missing(&state, &state.data_dir.join(handlers::backups::BACKUP_DIR)).await;
    // Own music files are never backed up: one that isn't on disk is listed as missing (design 21,
    // QA #3), and an upload a crash interrupted leaves no temp file.
    music::remove_partial_uploads(&state.music_files_dir).await;
    music::flag_missing_files(&state.db, &state.music_files_dir).await;

    tokio::task::spawn(handlers::backups::run_scheduled_backups(state.clone()));
    // Design 116 §4: the newest backup checked, if it has no row yet.
    tokio::task::spawn(handlers::backups::check_newest_unchecked(
        state.db.clone(),
        state.data_dir.to_path_buf(),
    ));
    // Software Updates shows the newest release without waiting on GitHub.
    let release_state = state.clone();
    tokio::task::spawn(async move {
        handlers::system_update::refresh_release(&release_state).await;
    });
    // The setup QR's launcher check (design 86), so Phone Setup and Connect rarely say "Checking":
    // a crash's temp file swept first (awaited, before any listener), then the check in the
    // background.
    launcher_check::start(&state).await;
    // The launcher's catalog row, so its self-updates need nothing added under Apps - before
    // the scheduled sync's first pass.
    handlers::tracked_apps::ensure_launcher_row(&state).await;
    // Partial downloads a crash left behind - before the scheduled sync can start a new one.
    handlers::tracked_apps::remove_partial_downloads(&state.tracked_apps_dir).await;
    // Design 90: release files neither served nor held, and held rows whose file is gone.
    handlers::tracked_apps::remove_orphan_files(&state).await;
    // Cached F-Droid indexes no app's repo uses any more (qa-fdroid-source-code Q-8).
    handlers::tracked_apps::remove_unused_fdroid_indexes(&state).await;
    // Hashes for cached files from before migration 0043 (design 13): the phones check them; then
    // the pins, versionCodes and (design 90) permissions - all before the hourly sync's first pass,
    // so an app upgraded past 0141 has its accepted set before a release is judged (QA L1).
    let catalog_state = state.clone();
    tokio::task::spawn(async move {
        handlers::tracked_apps::backfill_release_hashes(catalog_state.clone()).await;
        // Design 140: a release of ours held for an older server goes out once this one is new enough.
        handlers::tracked_apps::release_server_holds(&catalog_state).await;
        handlers::tracked_apps::run_scheduled_tracked_app_sync(catalog_state).await;
    });
    tokio::task::spawn(handlers::dns_filter::run_blocklist_refresh(state.clone()));
    // The map tile cache's upkeep once at start-up (`map_tiles::sweep`; then every 200 stored tiles).
    let tile_dir = state.data_dir.join(map_tiles::DIR);
    tokio::task::spawn_blocking(move || map_tiles::sweep(&tile_dir, std::time::SystemTime::now()));
    // Blocked domains, location history and status history (src/retention.rs).
    tokio::task::spawn(retention::run_pruning(state.clone()));
    // The music sweep (design 21b): lists every NRK/RSS entry, its first pass 60 s from now.
    tokio::task::spawn(music_sweep::run(state.clone()));
    // Calendar links (design 72): each linked calendar fetched at the parent's interval (`calendar_feeds::interval_of`), its first pass 30 s from now.
    tokio::task::spawn(calendar_feeds::run(state.clone()));
    // Design 72b: the kid's events written to the marked CalDAV calendars - woken by a phone's set, else every minute.
    tokio::task::spawn(calendar_kid_events::run(state.clone()));
    // Design 161 §8: the Monday screen time report - at start, every 10 minutes and when a phone's days come in.
    tokio::task::spawn(screen_week::run(state.clone()));
    // Design 24: parent PINs stored before the easy-PIN check get it once.
    tokio::task::spawn(parent_pin::run_easy_sweep(
        state.db.clone(),
        parent_pin::easy_candidates(),
    ));
    // Counts of throttled security events (refused admin requests, failed enrollments).
    tokio::task::spawn(audit::run_flusher(state.clone()));
    // Web Push (design 35 §4.6): what was queued before a restart goes now, the rest when raised.
    tokio::task::spawn(push::run_sender(state.clone()));
    // The server's own clock against GitHub's, at the start and every 10 minutes (`clock_skew::run_check`).
    tokio::task::spawn(clock_skew::run_check(state.config.github_api.clone()));
    // Design 129: the signature clock written every 10 s; Google's attestation status list fetched now and then.
    tokio::task::spawn(device_key::run_clock_writer(state.clone()));
    tokio::task::spawn(attestation::status_list::run(
        state.clone(),
        attestation::status_list::URL.to_string(),
    ));

    serve(state, session_layer).await;
}

/// `kid_phone_server <command>`; the exit code.
/// The shell's way back for an account (`admin_auth::reset_2fa`): `reset-2fa`, or `reset-sign-in`,
/// the clearer name of the same command now that a sign-in can be a passkey (design 74 D2.4).
fn is_reset_command(command: &str) -> bool {
    matches!(command, "reset-2fa" | "reset-sign-in")
}

async fn run_command(command: &str, args: &[String]) -> i32 {
    match (command, args) {
        ("healthcheck", []) => {
            let bind_addr =
                std::env::var("BIND_ADDR").unwrap_or_else(|_| net::DEFAULT_BIND_ADDR.into());
            match startup::healthcheck(&bind_addr).await {
                Ok(()) => 0,
                Err(err) => {
                    eprintln!("healthcheck: {err}");
                    1
                }
            }
        }
        ("selftest-tls", []) => {
            let _ = rustls::crypto::ring::default_provider().install_default();
            match startup::selftest_tls().await {
                Ok(message) => {
                    println!("{message}");
                    0
                }
                Err(err) => {
                    eprintln!("selftest-tls: {err}");
                    1
                }
            }
        }
        ("check-backup", [file]) => {
            handlers::backups::check_command(std::path::Path::new(file)).await
        }
        (command, [username]) if is_reset_command(command) => {
            let _ = rustls::crypto::ring::default_provider().install_default();
            let database_url = std::env::var("DATABASE_URL")
                .unwrap_or_else(|_| "sqlite://data/kidphone.db".into());
            if let Some(path) = startup::sqlite_path(&database_url)
                && !path.exists()
            {
                eprintln!(
                    "{command}: no database at {} - run this in the server's directory \
                     (/opt/kid-phone-server, or /app in the container)",
                    path.display()
                );
                return 1;
            }
            let db = connect_db(&database_url).await;
            match admin_auth::reset_2fa(&db, username, std::path::Path::new("data")).await {
                Ok(message) => {
                    println!("{message}");
                    0
                }
                Err(message) => {
                    eprintln!("{command}: {message}");
                    1
                }
            }
        }
        _ => {
            eprintln!(
                "usage: kid_phone_server [reset-2fa <user> | reset-sign-in <user> | healthcheck | \
                 selftest-tls | check-backup <file>]\n\
                 With no arguments it runs the server."
            );
            2
        }
    }
}

/// Both listeners (design 22 §2) until SIGTERM or Ctrl-C, then a graceful stop: no new
/// connections, the SSE streams end (`streams::CommandStreams::close_all`), and requests in
/// flight get [SHUTDOWN_GRACE] to finish.
async fn serve(state: AppState, session_layer: SessionManagerLayer<SqliteStore>) {
    let net = state.net.clone();
    let clock_state = state.clone();
    tracing::info!("{}", net.exposure_line());
    tracing::info!("{}", state.passkeys.config.startup_line());
    for warning in net.startup_warnings() {
        tracing::warn!("{warning}");
    }
    gate::note_login_list(&state).await;

    let admin_listener = match tokio::net::TcpListener::bind(&net.bind_addr).await {
        Ok(listener) => {
            // Design 76's recovery address: whether `[::]` answers IPv4 here (read-only, verification n3).
            server_tls::note_listener(false, &listener);
            listener
        }
        Err(err) => {
            tracing::error!("can't listen on BIND_ADDR {}: {err}", net.bind_addr);
            std::process::exit(1);
        }
    };
    let device_listener = match &net.device_bind_addr {
        Some(addr) => match tokio::net::TcpListener::bind(addr).await {
            Ok(listener) => {
                server_tls::note_listener(true, &listener);
                Some(listener)
            }
            Err(err) => {
                tracing::error!("can't listen on DEVICE_BIND_ADDR {addr}: {err}");
                std::process::exit(1);
            }
        },
        None => None,
    };

    let (stop_tx, stop_rx) = tokio::sync::watch::channel(false);
    let stopped = move || {
        let mut stop_rx = stop_rx.clone();
        async move {
            let _ = stop_rx.wait_for(|stop| *stop).await;
        }
    };
    let streams = state.command_streams.clone();
    let db = state.db.clone();

    let admin = axum::serve(
        admin_listener,
        build_admin_router(state.clone(), session_layer)
            .into_make_service_with_connect_info::<std::net::SocketAddr>(),
    )
    .with_graceful_shutdown(stopped());
    let device = device_listener.map(|listener| {
        axum::serve(
            listener,
            build_device_router(state)
                .into_make_service_with_connect_info::<std::net::SocketAddr>(),
        )
        .with_graceful_shutdown(stopped())
    });
    let both = async {
        tokio::try_join!(admin.into_future(), async {
            match device {
                Some(device) => device.await,
                None => Ok(()),
            }
        })
    };
    tokio::pin!(both);

    tokio::select! {
        result = &mut both => {
            if let Err(err) = result {
                tracing::error!("a listener failed: {err}");
                std::process::exit(1);
            }
        }
        () = shutdown_signal() => {
            tracing::info!("shutting down");
            let _ = stop_tx.send(true);
            streams.close_all();
            match tokio::time::timeout(SHUTDOWN_GRACE, &mut both).await {
                Ok(Ok(_)) => {}
                Ok(Err(err)) => tracing::error!("a listener failed while stopping: {err}"),
                Err(_) => tracing::warn!(
                    "requests still running after {} s - stopping anyway",
                    SHUTDOWN_GRACE.as_secs()
                ),
            }
        }
    }
    // Design 129 §4.3: the signature clock's last value, so no `t` accepted before this stop is accepted after it.
    device_key::store_clock(&clock_state).await;
    // Idle connections close at once; a background task's query gets a moment to finish.
    let _ = tokio::time::timeout(std::time::Duration::from_secs(2), db.close()).await;
}

/// How long requests in flight (an APK download, say) get after SIGTERM. Docker kills a
/// container 10 s after its stop signal.
const SHUTDOWN_GRACE: std::time::Duration = std::time::Duration::from_secs(8);

async fn shutdown_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };
    #[cfg(unix)]
    let terminate = async {
        match tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()) {
            Ok(mut signal) => {
                signal.recv().await;
            }
            Err(err) => {
                tracing::error!("can't watch for SIGTERM: {err}");
                std::future::pending::<()>().await;
            }
        }
    };
    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();
    tokio::select! {
        () = ctrl_c => {}
        () = terminate => {}
    }
}

/// `GET /healthz` on both listeners: `SELECT 1`, and only "ok" (no version, nothing else). It
/// skips every guard (the admin gate lets it through by path), so a container stays healthy with
/// any `ADMIN_*` setting.
async fn healthz(axum::extract::State(state): axum::extract::State<AppState>) -> Response {
    match sqlx::query_scalar::<_, i64>("SELECT 1")
        .fetch_one(&state.db)
        .await
    {
        Ok(_) => ([(axum::http::header::CACHE_CONTROL, "no-store")], "ok").into_response(),
        Err(err) => {
            tracing::error!(%err, "healthz: the database didn't answer");
            StatusCode::SERVICE_UNAVAILABLE.into_response()
        }
    }
}

/// `GET /ping` (a session): an empty 204, never cached - `static/reconnect.js` asks it after the
/// PWA was away or while a tapped page doesn't come, to know the server is reachable again.
async fn ping() -> Response {
    (
        StatusCode::NO_CONTENT,
        [(axum::http::header::CACHE_CONTROL, "no-store")],
    )
        .into_response()
}

/// Unknown paths: an empty 404 (both listeners).
async fn not_found() -> StatusCode {
    StatusCode::NOT_FOUND
}

/// The phone listener (`DEVICE_BIND_ADDR`, design 22 §2): the device API, app push's public routes (design 108,
/// `unified_push::routes`) and `/healthz`, nothing else - no session layer, no `/static`, and an empty 404 for every other path, so a proxy rule
/// meant for the phones can't expose the admin.
pub fn build_device_router(state: AppState) -> Router {
    device_routes::device_routes(state.clone())
        // Design 108 §3.2: the public push routes, on this listener alone (behind their own edge).
        .merge(unified_push::routes(state.clone()))
        .route("/healthz", get(healthz))
        .fallback(not_found)
        .with_state(state)
}

/// The body limit of the forms reachable without a session (`/login`, `/auth/verify-2fa`,
/// `/auth/passkey`).
const SIGNED_OUT_FORM_LIMIT: usize = 4096;
/// The unlock's form (design 74 D3.5): the largest assertion `/auth/passkey`'s 4 KiB takes, and a `next` of up to 512
/// bytes, urlencoded (qa-passkeys-3 server N2).
const LOCK_FORM_LIMIT: usize = 6 * 1024;
/// The unlock's options form: its `hint`, a credential id (at most `webauthn::MAX_CREDENTIAL_ID` bytes, base64url).
/// Past it the hint is ignored (every passkey is offered).
const LOCK_OPTIONS_LIMIT: usize = 1024;
/// A new passkey's form: the browser's credential as JSON (design 74 D1.2).
const PASSKEY_FORM_LIMIT: usize = 8192;

/// The admin listener (`BIND_ADDR`): every admin route, middleware and the session layer, given
/// ready-made state, plus the device API unless `ADMIN_DEVICE_API=off`, behind the admin gate
/// (`gate::admin_gate`, design 22 §2). Split out of `main()` so tests can drive the exact same
/// router in-process (see `tests`) - nothing here may spawn background tasks or touch the
/// filesystem beyond what serving a request does.
pub fn build_admin_router(
    state: AppState,
    session_layer: SessionManagerLayer<SqliteStore>,
) -> Router {
    // Reachable without any session at all. /sw.js lives here too - a
    // service-worker fetch has no session cookie context the way a page
    // load does, so it can't sit behind require_full_auth.
    let public_routes = Router::new()
        // Signed-out forms take a few fields: 4 KiB, not axum's 2 MB (QA 22 Low 1).
        .route(
            "/login",
            get(handlers::auth::login_form)
                .post(handlers::auth::login)
                .layer(DefaultBodyLimit::max(SIGNED_OUT_FORM_LIMIT)),
        )
        .route(
            "/auth/verify-2fa",
            get(handlers::auth::verify_2fa_form)
                .post(handlers::auth::verify_2fa)
                .layer(DefaultBodyLimit::max(SIGNED_OUT_FORM_LIMIT)),
        )
        // Design 74 D1.4: a passkey sign-in - a `login` challenge for this session (counted in the
        // per-IP ban, a banned key gets 429), then the assertion, both factors at once.
        // A POST (qa-passkeys-1 B-M2): it writes a counted row, so csrf_guard must see it.
        .route(
            "/auth/passkey/options",
            post(handlers::passkeys::login_options)
                .layer(DefaultBodyLimit::max(SIGNED_OUT_FORM_LIMIT)),
        )
        .route(
            "/auth/passkey",
            post(handlers::passkeys::login).layer(DefaultBodyLimit::max(SIGNED_OUT_FORM_LIMIT)),
        )
        .route("/sw.js", get(handlers::sw::serve_sw))
        // Is this request's session signed in? 204 / 401, no body (2026-10-25: the sign-in page
        // asks before it stays on screen, static/reconnect.js). It answers itself - behind
        // require_full_auth a 401 would be the login's redirect. The admin gate still applies.
        .route("/api/session", get(security::session_check))
        // A phone's own picture (server round C): also a push's icon, which the browser fetches
        // for the service worker without the session cookie - so no session, only the picture's
        // own SHA-256 as the path, and only while a phone names it (`handlers::device_avatar`).
        // The admin gate still applies.
        .route("/phone-avatars/{hash}", get(handlers::device_avatar::view))
        // Spotify's redirect back after a login (design 26c §2.3): the admin cookie is
        // SameSite=Strict, so the browser doesn't send it on this navigation from
        // accounts.spotify.com. It does nothing without a live pending `state` and its
        // `spotify_login` cookie; the admin gate still applies.
        .route(
            "/music/spotify/callback",
            get(handlers::music_spotify::callback),
        )
        // Where the callback's 303 lands: a same-site step to the Spotify page, so the Strict
        // admin cookie is sent again (no code, no session needed).
        .route("/music/spotify/done", get(handlers::music_spotify::done))
        // The service worker's receipt (design 35 §7): the session may have expired while the
        // subscription lives. A per-delivery token instead; 1 KiB; the admin gate still applies.
        .route(
            "/notifications/receipt",
            post(handlers::notifications::receipt).layer(DefaultBodyLimit::max(1024)),
        );

    // Reachable with a valid session, even mid-onboarding (forced password
    // change / mandatory 2FA setup) - these routes ARE the onboarding gate,
    // so they can't themselves require onboarding to be complete.
    let onboarding_routes = Router::new()
        .route(
            "/auth/change-password",
            get(handlers::auth::change_password_form).post(handlers::auth::change_password),
        )
        .route(
            "/auth/setup-2fa",
            get(handlers::auth::setup_2fa_form).post(handlers::auth::setup_2fa_verify),
        )
        .route("/logout", post(handlers::auth::logout))
        .layer(from_fn_with_state(state.clone(), security::require_session));

    let admin_routes = Router::new()
        // The integrations' own pages and forms (`integrations::Integration::admin_routes`).
        .merge(state.integrations.admin_routes())
        .route("/", get(|| async { Redirect::to("/devices") }))
        // static/reconnect.js's ping (2026-10-21): is the server there, and is the session? An
        // empty 204 behind the session check (signed out: the login's redirect).
        .route("/ping", get(ping))
        .route("/devices", get(handlers::devices::list_devices))
        .route("/schedules", get(handlers::schedules::show_schedules))
        .route(
            "/schedules/screen-time",
            get(handlers::schedules::show_budget),
        )
        .route(
            "/schedules/global",
            post(handlers::schedules::save_global_schedule),
        )
        .route(
            "/schedules/device/{id}",
            post(handlers::schedules::save_device_schedule),
        )
        .route("/schedules/rules", post(handlers::schedules::create_rule))
        .route("/schedules/rules/new", get(handlers::schedules::new_rule))
        .route(
            "/schedules/rules/{rule_id}",
            get(handlers::schedules::show_rule).post(handlers::schedules::update_rule),
        )
        .route(
            "/schedules/rules/{rule_id}/delete",
            post(handlers::schedules::delete_rule),
        )
        .route(
            "/devices/{id}/time",
            get(handlers::schedules::view_device_time),
        )
        .route(
            "/devices/{id}/screen-time",
            get(handlers::screen_time::view_page),
        )
        .route(
            "/devices/{id}/time/rules/{rule_id}",
            post(handlers::schedules::switch_device_rule),
        )
        .route(
            "/devices/{id}/bedtime",
            get(handlers::bedtime::show_bedtime).post(handlers::bedtime::save_bedtime),
        )
        .route(
            "/devices/{id}/bedtime/remove",
            post(handlers::bedtime::remove_bedtime),
        )
        // Design 139 §5.3: a phone's app groups.
        .route(
            "/devices/{id}/time/groups/new",
            get(handlers::app_groups::new_group).post(handlers::app_groups::create_group),
        )
        .route(
            "/devices/{id}/time/groups/{gid}",
            get(handlers::app_groups::show_group).post(handlers::app_groups::save_group),
        )
        .route(
            "/devices/{id}/time/groups/{gid}/delete",
            post(handlers::app_groups::delete_group),
        )
        // Dagen (design 69 §3): Device › Calendar and its rule editor.
        .route(
            "/devices/{id}/calendar",
            get(handlers::calendar::view_calendar),
        )
        .route(
            "/devices/{id}/calendar/dagen",
            post(handlers::calendar::save_dagen),
        )
        // Design 72b D2.6: the kid's held deletes handed back to the phone ("Put them back on the phone").
        .route(
            "/devices/{id}/calendar/dagen/restore",
            post(handlers::calendar::restore_kid_events),
        )
        .route(
            "/devices/{id}/calendar/lock",
            post(handlers::calendar::save_lock),
        )
        .route(
            "/devices/{id}/calendar/calendars",
            post(handlers::calendar::save_calendars),
        )
        .route(
            "/devices/{id}/calendar/calendars/{key}/remove",
            post(handlers::calendar::remove_calendar),
        )
        .route(
            "/devices/{id}/calendar/rules",
            post(handlers::calendar::create_rule),
        )
        .route(
            "/devices/{id}/calendar/rules/new",
            get(handlers::calendar::new_rule),
        )
        .route(
            "/devices/{id}/calendar/rules/preview",
            post(handlers::calendar::preview_rule),
        )
        .route(
            "/devices/{id}/calendar/rules/{rule}",
            get(handlers::calendar::show_rule).post(handlers::calendar::update_rule),
        )
        .route(
            "/devices/{id}/calendar/rules/{rule}/move",
            post(handlers::calendar::move_rule),
        )
        .route(
            "/devices/{id}/calendar/rules/{rule}/delete",
            post(handlers::calendar::delete_rule),
        )
        // Design 72: the calendars the server fetches - links and CalDAV accounts (the family's), each with its own
        // page (the look of 2026-11-01), and Add Calendar.
        .route(
            "/devices/{id}/calendar/add",
            get(handlers::calendar_sources::show_add),
        )
        .route(
            "/devices/{id}/calendar/links",
            post(handlers::calendar_sources::add_link),
        )
        .route(
            "/devices/{id}/calendar/links/{uid}",
            get(handlers::calendar_sources::show_link),
        )
        .route(
            "/devices/{id}/calendar/links/{uid}/name",
            post(handlers::calendar_sources::rename_link),
        )
        // 2026-11-28: how often the server checks a source, on its row in the Calendar page's #sources.
        .route(
            "/devices/{id}/calendar/links/{uid}/check",
            post(handlers::calendar_sources::save_link_check),
        )
        .route(
            "/devices/{id}/calendar/caldav/{account}/check",
            post(handlers::calendar_sources::save_caldav_check),
        )
        .route(
            "/devices/{id}/calendar/links/{uid}/fetch",
            post(handlers::calendar_sources::fetch_link),
        )
        .route(
            "/devices/{id}/calendar/links/{uid}/remove",
            post(handlers::calendar_sources::remove_link),
        )
        .route(
            "/devices/{id}/calendar/caldav",
            post(handlers::calendar_sources::test_caldav),
        )
        .route(
            "/devices/{id}/calendar/caldav/{account}",
            get(handlers::calendar_sources::show_caldav),
        )
        .route(
            "/devices/{id}/calendar/caldav/{account}/test",
            post(handlers::calendar_sources::test_caldav_again),
        )
        .route(
            "/devices/{id}/calendar/caldav/{account}/calendars",
            post(handlers::calendar_sources::save_caldav_calendars),
        )
        // Design 136: "Delt i familien", the owner's page only.
        .route(
            "/devices/{id}/calendar/caldav/{account}/sharing",
            post(handlers::calendar_sources::save_caldav_sharing),
        )
        .route(
            "/devices/{id}/calendar/caldav/{account}/remove",
            post(handlers::calendar_sources::remove_caldav),
        )
        .route("/devices/{id}/lifts", post(handlers::lifts::create_lift))
        .route(
            "/devices/{id}/lifts/{lift_id}/end",
            post(handlers::lifts::end_lift),
        )
        .route(
            "/devices/{id}/time-request/answer",
            post(handlers::time_answer::answer),
        )
        .route(
            "/devices/{id}/rules-now",
            post(handlers::rules_now::rules_now),
        )
        // Design 162: the Husk! sheet's add and remove.
        .route("/devices/{id}/notes", post(handlers::parent_notes::add))
        .route(
            "/devices/{id}/notes/{note}/remove",
            post(handlers::parent_notes::remove),
        )
        .route(
            "/devices/{id}/lock-now/{lock_id}",
            post(handlers::rules_now::change_lock),
        )
        .route(
            "/devices/{id}/lock-now/{lock_id}/end",
            post(handlers::rules_now::end_lock),
        )
        .route(
            "/devices/{id}/location-policy",
            post(handlers::locate::update_location_policy),
        )
        .route(
            "/devices/{id}/location-retention",
            post(handlers::locate::update_location_retention),
        )
        .route(
            "/devices/{id}/command/locate",
            post(handlers::locate::locate),
        )
        // Design 85: Update All, every phone's Update Location.
        .route("/devices/locate/all", post(handlers::locate::locate_all))
        // Design 167: Følg, a live location for 10, 30 or 60 min, and its Stop.
        .route("/devices/{id}/follow", post(handlers::follow::start))
        .route("/devices/{id}/follow/stop", post(handlers::follow::stop))
        .route(
            "/devices/new",
            get(handlers::devices::new_device_form).post(handlers::devices::create_device),
        )
        .route(
            "/devices/{id}/provision",
            get(handlers::provisioning::provision_page).post(handlers::provisioning::provision_qr),
        )
        // 2026-11-22: the saved Wi-Fi network deleted.
        .route(
            "/devices/{id}/provision/wifi/forget",
            post(handlers::provisioning::forget_wifi),
        )
        .route("/devices/{id}", get(handlers::devices::view_device))
        // 2026-11-13: the phone's Activity, one row on the summary since.
        .route("/devices/{id}/activity", get(handlers::activity::view))
        // Design 31 step 3: About This Phone and Advanced (their forms keep their POST routes).
        .route(
            "/devices/{id}/about",
            get(handlers::device_pages::view_about),
        )
        .route(
            "/devices/{id}/advanced",
            get(handlers::device_pages::view_advanced),
        )
        // Step 4: Lock Screen & PINs.
        // Design 59 §2.2: "Show Child PIN…" posts to the page's own path (`action=reveal_kid_pin`).
        .route(
            "/devices/{id}/lock",
            get(handlers::device_pages::view_lock).post(handlers::device_pages::lock_action),
        )
        // Design 95 rev. 3: Device › Mobilnett, a page of its own (mobile data, data roaming, the settings lock).
        .route(
            "/devices/{id}/mobile",
            get(handlers::mobile_page::view).post(handlers::mobile_page::save),
        )
        // Design 114 §5.1: Device › Oppsett, and its parent steps' ticks.
        .route("/devices/{id}/setup", get(handlers::setup_page::view))
        .route(
            "/devices/{id}/setup/ticks",
            post(handlers::setup_page::tick),
        )
        // Design 102 §5: Device › Sign-in (Wi-Fi sign-in and Chrome only for logins), and Advanced's #wifi-signin row.
        .route(
            "/devices/{id}/logins",
            get(handlers::logins::view).post(handlers::logins::save),
        )
        // Step 6: Device › Apps (its forms: `/apps/toggle`, `/app-updates`, `/apps/display`,
        // `/apps/permissions`).
        .route("/devices/{id}/apps", get(handlers::device_pages::view_apps))
        // Design 127: an app's own page. axum's router ranks the static POST routes (`/apps/toggle`, `/apps/display`,
        // `/apps/permissions`, `/apps/lock-media`) above the capture, and a package always has a dot.
        .route(
            "/devices/{id}/apps/{package}",
            get(handlers::app_page::view_app),
        )
        // Step 5: Home Screen and Web Filter.
        .route("/devices/{id}/home", get(handlers::device_pages::view_home))
        // Design 75 §6: the weather's two rows are on Lock Screen & PINs.
        .route(
            "/devices/{id}/weather/lock",
            post(handlers::weather_page::save_lock),
        )
        .route(
            "/devices/{id}/weather/zone",
            post(handlers::weather_page::save_zone),
        )
        .route(
            "/devices/{id}/filter",
            get(handlers::device_pages::view_filter),
        )
        .route(
            "/devices/{id}/policy",
            post(handlers::devices::update_policy),
        )
        .route(
            "/devices/{id}/hardening",
            post(handlers::devices::update_hardening),
        )
        .route(
            "/devices/{id}/kid-lock",
            post(handlers::devices::update_kid_lock),
        )
        .route(
            "/devices/{id}/kid-pin/send",
            post(handlers::devices::send_kid_pin),
        )
        .route(
            "/devices/{id}/parent-pin",
            post(handlers::parent_pin::update_parent_pin),
        )
        .route(
            "/devices/{id}/end-windows",
            post(handlers::window_relock::end_windows),
        )
        .route(
            "/devices/{id}/allow-blocked",
            post(handlers::window_relock::allow_blocked),
        )
        .route(
            "/devices/{id}/start-pause",
            post(handlers::window_relock::start_pause),
        )
        .route(
            "/devices/{id}/regenerate-code",
            post(handlers::devices::regenerate_code),
        )
        .route("/devices/{id}/key-exception", post(enrol_key::confirm))
        .route(
            "/devices/{id}/revoke",
            post(handlers::devices::revoke_access),
        )
        .route(
            "/devices/{id}/leave-tailnet",
            post(handlers::devices::leave_tailnet),
        )
        .route(
            "/devices/{id}/server-tls/{action}",
            post(handlers::devices::server_tls),
        )
        .route(
            "/devices/{id}/delete",
            post(handlers::devices::delete_device),
        )
        .route("/devices/{id}/calls", get(handlers::calls::show_calls))
        .route(
            "/devices/{id}/calls/settings",
            post(handlers::calls::save_settings),
        )
        .route(
            "/devices/{id}/calls/emergency",
            post(handlers::calls::add_emergency),
        )
        // Design 77 step 4: the SMS settings, the sender names and the waiting messages' actions.
        .route(
            "/devices/{id}/calls/sms",
            post(handlers::calls_sms::save_sms),
        )
        // Design 80 §4.5: "Bruk dette nummeret" stores the number the phone reported.
        .route(
            "/devices/{id}/calls/own-number/use",
            post(handlers::calls_sms::use_own_number),
        )
        .route(
            "/devices/{id}/calls/names",
            post(handlers::calls_sms::add_name),
        )
        .route(
            "/devices/{id}/calls/names/remove",
            post(handlers::calls_sms::remove_name),
        )
        .route(
            "/devices/{id}/calls/held/drop-all",
            post(handlers::calls_sms::drop_all_held),
        )
        .route(
            "/devices/{id}/calls/held/{held_id}/allow",
            post(handlers::calls_sms::allow_held),
        )
        .route(
            "/devices/{id}/calls/held/{held_id}/drop",
            post(handlers::calls_sms::drop_held),
        )
        .route(
            "/devices/{id}/calls/mmsc/{row}/allow",
            post(handlers::calls_mmsc::allow),
        )
        .route(
            "/devices/{id}/calls/mmsc/{row}/decline",
            post(handlers::calls_mmsc::decline),
        )
        .route(
            "/devices/{id}/calls/requests/{request}/decline",
            post(handlers::contact_requests::decline),
        )
        .route(
            "/devices/{id}/calls/emergency/{entry}/move",
            post(handlers::calls::move_emergency),
        )
        .route(
            "/devices/{id}/calls/emergency/{entry}/remove",
            post(handlers::calls::remove_emergency),
        )
        .route(
            "/devices/{id}/kiosk-block",
            post(handlers::devices::update_kiosk_block),
        )
        .route(
            "/devices/{id}/android-auto",
            post(handlers::devices::update_android_auto),
        )
        .route(
            "/devices/{id}/orientation",
            post(handlers::devices::update_orientation),
        )
        .route(
            "/devices/{id}/screen-week/kid",
            post(handlers::screen_time::kid_switch),
        )
        .route(
            "/devices/{id}/spotify-diag",
            post(handlers::music_spotify::start_diag),
        )
        .route(
            "/devices/{id}/kiosk-escapes",
            post(handlers::devices::update_kiosk_escapes),
        )
        .route("/devices/{id}/contacts", post(handlers::calls::add_contact))
        .route(
            "/devices/{id}/contacts/{contact_id}",
            post(handlers::calls::update_contact),
        )
        .route(
            "/devices/{id}/contacts/{contact_id}/remove",
            post(handlers::calls::remove_contact),
        )
        .route(
            "/devices/{id}/contacts/{contact_id}/photo",
            post(handlers::calls::upload_photo)
                .layer(DefaultBodyLimit::max(photos::MAX_UPLOAD_BYTES + 64 * 1024)),
        )
        .route(
            "/devices/{id}/contacts/{contact_id}/photo/remove",
            post(handlers::calls::remove_photo),
        )
        .route("/contact-photos/{hash}", get(handlers::calls::view_photo))
        // A contact photo's kept original (migration 0123), for "Adjust crop": the parent's alone, behind the
        // session like every page, only while a contact names it - never on the phones' routes.
        .route(
            "/contact-photos/original/{hash}",
            get(handlers::calls::view_photo_original),
        )
        // Design 87: the apps' real logos the phones drew, behind the session like every page (no push uses one),
        // only a hash some phone names - never on the phones' routes.
        .route("/app-logos/{hash}", get(app_logos::view))
        // Advanced's Name row: the phone's name, PWA-only.
        .route(
            "/devices/{id}/name",
            post(handlers::device_pages::rename_device),
        )
        // The phone's own picture (server round C), from its summary's header.
        .route(
            "/devices/{id}/avatar",
            post(handlers::device_avatar::upload)
                .layer(DefaultBodyLimit::max(photos::MAX_UPLOAD_BYTES + 64 * 1024)),
        )
        .route(
            "/devices/{id}/avatar/remove",
            post(handlers::device_avatar::remove),
        )
        .route(
            "/devices/{id}/launcher",
            post(handlers::devices::update_launcher_ui),
        )
        .route(
            "/devices/{id}/screen-timeout",
            post(handlers::devices::update_screen_timeout),
        )
        .route(
            "/devices/{id}/wallpapers",
            post(handlers::wallpapers::save_device_wallpapers),
        )
        .route(
            "/devices/{id}/lock-wallpaper",
            post(handlers::wallpapers::save_lock_wallpaper),
        )
        .route(
            "/wallpapers",
            get(handlers::wallpapers::show)
                .post(handlers::wallpapers::upload)
                .layer(DefaultBodyLimit::max(photos::MAX_UPLOAD_BYTES + 64 * 1024)),
        )
        .route(
            "/wallpapers/{wallpaper_id}/lock-screen",
            post(handlers::wallpapers::set_lock_screen),
        )
        .route(
            "/wallpapers/{wallpaper_id}/delete",
            post(handlers::wallpapers::delete),
        )
        .route(
            "/wallpaper-images/{hash}",
            get(handlers::wallpapers::view_image),
        )
        .route(
            "/settings/calls",
            post(handlers::settings::save_country_code),
        )
        .route("/devices/locate", get(handlers::locate::show_locate))
        .route(
            "/devices/locate/phones.json",
            get(handlers::locate::phones_json),
        )
        .route(
            "/devices/{id}/locations.json",
            get(handlers::locate::locations_json),
        )
        // The maps' tiles through the server's cache (`map_tiles`): OpenStreetMap sees the server, never the parent.
        .route("/map-tiles/{z}/{x}/{file}", get(map_tiles::tile))
        .route(
            "/devices/{id}/locations",
            get(handlers::locate::show_locations),
        )
        .route(
            "/devices/{id}/locate-result.json",
            get(handlers::locate::locate_result_json),
        )
        .route(
            "/devices/{id}/follow.json",
            get(handlers::follow::follow_json),
        )
        // Design 64: a phone's zones (the list is the Zones page since design 88; design 135: one
        // auto-saving form, a switch per family zone).
        .route("/devices/{id}/zones.json", get(handlers::zones::zones_json))
        .route(
            "/devices/{id}/zones",
            get(handlers::locate::show_zones).post(handlers::zones::save_phone),
        )
        // Design 135: the family's zones and each zone's editor.
        .route(
            "/zones",
            get(handlers::zones::list_page).post(handlers::zones::create_zone),
        )
        .route("/zones/new", get(handlers::zones::new_zone))
        .route(
            "/zones/{zone_id}",
            get(handlers::zones::show_zone).post(handlers::zones::save_zone),
        )
        .route(
            "/zones/{zone_id}/delete",
            post(handlers::zones::delete_zone),
        )
        // Design 138: a zone's confirmed Wi-Fi routers (the family zone's, for every phone using it).
        .route("/zones/{zone_id}/wifi", post(handlers::zones::confirm_wifi))
        .route(
            "/zones/{zone_id}/wifi/{network_id}/delete",
            post(handlers::zones::remove_wifi),
        )
        // Design 88: Locate's Find Phone and Location Settings pages.
        .route("/devices/{id}/find", get(handlers::locate::show_find))
        .route(
            "/devices/{id}/location-settings",
            get(handlers::locate::show_location_settings),
        )
        .route("/devices/{id}/command/ring", post(handlers::locate::ring))
        .route(
            "/devices/{id}/command/stop-ring",
            post(handlers::locate::stop_ring),
        )
        .route("/devices/{id}/command/lock", post(handlers::locate::lock))
        .route("/devices/{id}/command/wipe", post(handlers::locate::wipe))
        .route(
            "/devices/{id}/commands/{command_id}/cancel",
            post(handlers::locate::cancel_command),
        )
        .route("/apps", get(handlers::tracked_apps::list_apps))
        .route(
            "/apps/tracked/new",
            get(handlers::tracked_apps::new_tracked_app_form)
                .post(handlers::tracked_apps::create_tracked_app),
        )
        .route(
            "/apps/tracked/{id}",
            // The Details form posts to the page's own path, so a refused save (400, the page
            // again) keeps the scroll position and the next form leaves from the right path.
            get(handlers::tracked_apps::view_tracked_app)
                .post(handlers::tracked_apps::update_tracked_app),
        )
        .route(
            "/apps/tracked/{id}/upload",
            post(handlers::tracked_apps::upload_tracked_app_release).layer(DefaultBodyLimit::max(
                handlers::tracked_apps::UPLOAD_BODY_LIMIT,
            )),
        )
        .route(
            "/apps/tracked/{id}/check",
            post(handlers::tracked_apps::check_now),
        )
        // Install Now (design 37): the launcher's page only.
        .route(
            "/apps/tracked/{id}/install-now/{device_id}",
            post(handlers::install_now::install),
        )
        .route(
            "/apps/tracked/{id}/install-now/{device_id}/cancel/{command_id}",
            post(handlers::install_now::cancel),
        )
        .route(
            "/apps/tracked/{id}/install-now.json",
            get(handlers::install_now::poll),
        )
        .route(
            "/apps/tracked/{id}/enabled",
            post(handlers::tracked_apps::set_enabled),
        )
        .route(
            "/apps/tracked/{id}/include-prereleases",
            post(handlers::tracked_apps::set_include_prereleases),
        )
        .route(
            "/apps/tracked/{id}/fdroid-build",
            post(handlers::tracked_apps::set_fdroid_build),
        )
        .route(
            "/apps/tracked/{id}/is-launcher",
            post(handlers::tracked_apps::set_is_launcher),
        )
        .route(
            "/apps/tracked/{id}/forget-package-name",
            post(handlers::tracked_apps::forget_package_name),
        )
        // Design 90: the held release's answers, Ask Again, Update Now, the wait and the switch.
        .route(
            "/apps/tracked/{id}/held/approve",
            post(handlers::tracked_apps::approve_held),
        )
        .route(
            "/apps/tracked/{id}/held/decline",
            post(handlers::tracked_apps::decline_held),
        )
        .route(
            "/apps/tracked/{id}/declined/ask-again",
            post(handlers::tracked_apps::ask_again),
        )
        .route(
            "/apps/tracked/{id}/update-now",
            post(handlers::tracked_apps::update_now),
        )
        .route(
            "/apps/tracked/{id}/release-wait",
            post(handlers::tracked_apps::save_release_wait),
        )
        .route(
            "/apps/tracked/{id}/always-ask",
            post(handlers::tracked_apps::set_always_ask),
        )
        .route(
            "/apps/tracked/{id}/confirm-package",
            post(handlers::tracked_apps::confirm_package),
        )
        .route(
            "/apps/tracked/{id}/delete",
            post(handlers::tracked_apps::delete_tracked_app),
        )
        .route(
            "/devices/{id}/apps/toggle",
            post(handlers::devices::toggle_app),
        )
        .route(
            "/devices/{id}/app-updates",
            post(handlers::devices::update_app_updates),
        )
        // Design 108 §3.10: Device › Apps' "App push" group - the phone's switch, Stop, Allow Again.
        .route(
            "/devices/{id}/app-push",
            post(handlers::app_push::save_switch),
        )
        .route(
            "/devices/{id}/app-push/stop",
            post(handlers::app_push::stop),
        )
        .route(
            "/devices/{id}/app-push/allow",
            post(handlers::app_push::allow),
        )
        .route(
            "/devices/{id}/apps/display",
            post(handlers::devices::save_app_display),
        )
        // Design 68: an app's camera off or back on (its Permissions under the row).
        .route(
            "/devices/{id}/apps/permissions",
            post(handlers::devices::save_app_permissions),
        )
        // 2026-11-04: an app shown as a media player on the lock screen, or not (in its Permissions).
        .route(
            "/devices/{id}/apps/lock-media",
            post(handlers::devices::save_lock_media),
        )
        // The lock's glance page (design 25): the apps it shows and, per app, the text (design 51)
        // - one three-way select per app since 2026-10-21.
        .route(
            "/devices/{id}/lock-screen/apps",
            post(handlers::lock_glance::save_app),
        )
        // Launcher round 7 §3: "Wake the screen for a notification".
        .route(
            "/devices/{id}/lock-wake",
            post(handlers::lock_glance::save_wake),
        )
        // Design 82 W3: "Buzz for a notification".
        .route(
            "/devices/{id}/lock-alert",
            post(handlers::lock_glance::save_alert),
        )
        // Design 144 §7.14: the lock screen's usage reads on or off, Advanced's debug switch (2026-12-22).
        .route(
            "/devices/{id}/lock-front-reads",
            post(handlers::lock_glance::save_front_reads),
        )
        .route(
            "/apps/tracked/{id}/display",
            post(handlers::tracked_apps::save_display),
        )
        // Vibb music (design 21).
        .route(
            "/music",
            get(handlers::music::show).post(handlers::music::add_link),
        )
        .route("/music/own", post(handlers::music::add_own))
        .route("/music/sweep", post(handlers::music::save_sweep))
        .route("/music/settings", get(handlers::music::show_settings))
        .route("/music/cards", get(handlers::music::cards))
        .route(
            "/music/entries/{id}/check",
            post(handlers::music::check_now),
        )
        .route(
            "/music/entries/{id}/offline",
            post(handlers::music::save_offline),
        )
        .route(
            "/music/orphans/delete",
            post(handlers::music::delete_orphans),
        )
        .route(
            "/music/import",
            get(handlers::music::show_import)
                .post(handlers::music_import::preview)
                .layer(DefaultBodyLimit::max(
                    music_import::MAX_IMPORT_BYTES + 64 * 1024,
                )),
        )
        .route(
            "/music/import/confirm",
            // The preview's document comes back form-encoded (up to about three times its size).
            post(handlers::music_import::confirm)
                .layer(DefaultBodyLimit::max(4 * music_import::MAX_IMPORT_BYTES)),
        )
        .route("/music/catalog-row", post(handlers::music::add_catalog_row))
        .route(
            "/music/categories",
            get(handlers::music::show_categories).post(handlers::music::add_category),
        )
        .route(
            "/music/categories/{id}",
            post(handlers::music::save_category),
        )
        .route(
            "/music/categories/{id}/move",
            post(handlers::music::move_category),
        )
        .route(
            "/music/categories/{id}/delete",
            post(handlers::music::delete_category),
        )
        .route(
            "/music/storytel",
            get(handlers::music::storytel_shelf).post(handlers::music::save_storytel),
        )
        .route("/music/storytel/add", post(handlers::music::add_storytel))
        // Spotify (design 26c step 1): the developer app, the accounts, the PKCE login (their
        // forms are on Music › Settings since design 47; /music/spotify is Add from Spotify).
        .route("/music/spotify", get(handlers::music_spotify::show))
        .route(
            "/music/spotify/app",
            post(handlers::music_spotify::save_app),
        )
        .route(
            "/music/spotify/app/clear",
            post(handlers::music_spotify::clear_app),
        )
        .route("/music/spotify/login", post(handlers::music_spotify::login))
        .route("/music/spotify/paste", post(handlers::music_spotify::paste))
        // Step 2b: a share link becomes an entry, ticked on the phones that play Spotify.
        .route("/music/spotify/add", post(handlers::music_spotify::add))
        .route(
            "/music/spotify/accounts/{id}/remove",
            post(handlers::music_spotify::remove_account),
        )
        // Design 47: from Music › Settings, where an account plays and Storytel per phone.
        .route(
            "/music/spotify/accounts/{id}/plays-on",
            post(handlers::music_spotify::save_plays_on),
        )
        .route(
            "/music/storytel/phones/{id}",
            post(handlers::music::save_storytel_phone),
        )
        .route(
            "/music/storytel/clear",
            post(handlers::music::clear_storytel),
        )
        .route(
            "/music/entries/{id}",
            get(handlers::music::show_entry).post(handlers::music::save_entry),
        )
        .route(
            "/music/entries/{id}/move",
            post(handlers::music::move_entry),
        )
        .route(
            "/music/entries/{id}/delete",
            post(handlers::music::delete_entry),
        )
        .route(
            "/music/entries/{id}/cover",
            post(handlers::music::upload_cover)
                .layer(DefaultBodyLimit::max(photos::MAX_UPLOAD_BYTES + 64 * 1024)),
        )
        .route(
            "/music/entries/{id}/cover/remove",
            post(handlers::music::remove_cover),
        )
        .route(
            "/music/entries/{id}/files",
            post(handlers::music::upload_files)
                .layer(DefaultBodyLimit::max(music::MAX_UPLOAD_REQUEST_BYTES)),
        )
        .route(
            "/music/entries/{id}/files/{file_id}/delete",
            post(handlers::music::delete_file),
        )
        .route("/music-covers/{hash}", get(handlers::music::view_cover))
        // Design 31 step 7: Device › Music, the GET chained with its settings form's POST (L5).
        .route(
            "/devices/{id}/music",
            get(handlers::device_pages::view_music).post(handlers::music::save_device_settings),
        )
        .route(
            "/devices/{id}/music/entries/{entry_id}",
            post(handlers::music::set_device_entry),
        )
        .route(
            "/devices/{id}/music/sonos-rooms",
            post(handlers::music::save_device_sonos_rooms),
        )
        .route(
            "/devices/{id}/music/spotify",
            post(handlers::music::save_device_spotify),
        )
        .route("/dns", get(handlers::dns_filter::show_dns_filter))
        .route("/dns/upstream", post(handlers::dns_filter::set_upstream))
        .route(
            "/dns/upstream/custom",
            post(handlers::dns_filter::set_custom),
        )
        .route(
            "/dns/blocklists/new",
            post(handlers::dns_filter::create_blocklist),
        )
        .route(
            "/dns/blocklists/{id}/toggle",
            post(handlers::dns_filter::toggle_blocklist),
        )
        .route(
            "/dns/blocklists/{id}/url",
            post(handlers::dns_filter::set_blocklist_url),
        )
        .route(
            "/dns/domains/new",
            post(handlers::dns_filter::create_custom_domain),
        )
        .route(
            "/dns/domains/{id}/delete",
            post(handlers::dns_filter::delete_custom_domain),
        )
        .route(
            "/dns/devices/{device_id}/blocklists/{blocklist_id}/override",
            post(handlers::dns_filter::set_device_blocklist_override),
        )
        .route("/dns/log", get(handlers::dns_filter::show_dns_log))
        .route(
            "/dns/log/{device_id}",
            post(handlers::dns_filter::set_dns_log),
        )
        .route("/settings", get(handlers::settings_hub::settings_hub))
        // Design 108 §3.10: the phones' public address for app push.
        .route(
            "/settings/push",
            get(handlers::app_push::show_settings).post(handlers::app_push::save_settings),
        )
        .route(
            "/settings/provisioning",
            get(handlers::settings::provisioning_settings_form)
                .post(handlers::settings::update_provisioning_settings),
        )
        .route(
            "/settings/provisioning/launcher-check",
            post(launcher_check::check_again),
        )
        .route("/backups", get(handlers::backups::list_backups))
        .route("/backups/create", post(handlers::backups::create_backup))
        .route(
            "/backups/upload",
            post(handlers::backups::upload_backup).layer(DefaultBodyLimit::max(200 * 1024 * 1024)),
        )
        // Privacy review 2026-11-17 M1: a POST with the password again.
        .route(
            "/backups/{filename}/download",
            post(handlers::backups::download_backup),
        )
        .route(
            "/backups/{filename}/delete",
            post(handlers::backups::delete_backup),
        )
        .route(
            "/backups/{filename}/restore",
            post(handlers::backups::restore_backup),
        )
        .route(
            "/backups/schedule",
            post(handlers::backups::save_backup_schedule),
        )
        .route("/updates", get(handlers::updates::show_updates_page))
        .route(
            "/updates/image-script/done",
            post(handlers::updates::dismiss_image_script_notice),
        )
        .route("/security", get(handlers::admin::security_log))
        .route("/security/unban", post(handlers::admin::unban_ip))
        // Design 35: the inbox and, since design 45, its settings page.
        .route("/notifications", get(handlers::notifications::page))
        .route(
            "/notifications/{id}/open",
            post(handlers::notifications::open),
        )
        .route(
            "/notifications/read-all",
            post(handlers::notifications::read_all),
        )
        .route(
            "/notifications/settings",
            get(handlers::notifications::settings_page)
                .post(handlers::notifications::save_settings),
        )
        .route(
            "/notifications/subscriptions.json",
            get(handlers::notifications::subscriptions_json),
        )
        .route(
            "/notifications/subscriptions",
            post(handlers::notifications::subscribe),
        )
        .route(
            "/notifications/subscriptions/unsubscribe",
            post(handlers::notifications::unsubscribe),
        )
        .route(lock::PUSH_SYNC_ROUTE, post(handlers::notifications::sync))
        .route(
            "/notifications/subscriptions/{id}/test",
            post(handlers::notifications::send_test),
        )
        .route(
            "/notifications/subscriptions/{id}/delete",
            post(handlers::notifications::remove),
        )
        .route("/account", get(handlers::auth::account_page))
        .route(
            "/account/password",
            post(handlers::auth::update_account_password),
        )
        .route("/account/reset-2fa", post(handlers::auth::reset_totp))
        .route(
            "/account/sign-out-everywhere",
            post(handlers::auth::sign_out_everywhere),
        )
        .route(
            "/account/dismiss-warning",
            post(handlers::auth::dismiss_login_warning),
        )
        // Design 62: your name, and the family's parents. The GETs serve Account, where a reload
        // of their POST's answer lands (static/reveal.js turns it into a GET of the same path).
        .route("/account/name", post(handlers::parents::set_name))
        // Design 70: the account's language.
        .route("/account/language", post(handlers::auth::set_language))
        .route(
            "/account/parents",
            get(handlers::auth::account_page).post(handlers::parents::add),
        )
        .route(
            "/account/parents/{id}/reset",
            get(handlers::auth::account_page).post(handlers::parents::reset),
        )
        .route(
            "/account/parents/{id}/remove",
            post(handlers::parents::remove),
        )
        // Design 74: your passkeys - a re-auth challenge for a form's route, a new passkey's
        // options (behind the re-auth) and the browser's answer (8 KiB), and a removal.
        .route(
            "/account/passkeys/reauth-options",
            post(handlers::passkeys::reauth_options),
        )
        .route(
            "/account/passkeys/options",
            post(handlers::passkeys::add_options),
        )
        .route(
            "/account/passkeys",
            post(handlers::passkeys::add).layer(DefaultBodyLimit::max(PASSKEY_FORM_LIMIT)),
        )
        .route(
            "/account/passkeys/{id}/remove",
            post(handlers::passkeys::remove),
        )
        // Design 74 step 2: "Kun passkey" on (a passkey confirms it), and its switch-off page (the passkey, a new
        // password and the TOTP in one write).
        .route(
            "/account/passkey-only",
            post(handlers::passkeys::passkey_only_on),
        )
        // Design 74 D3.1: the app lock's time for this browser, behind a passkey that works here.
        .route("/account/lock", post(handlers::lock::set))
        .route(
            "/account/password-sign-in",
            get(handlers::passkeys::password_sign_in_form)
                .post(handlers::passkeys::password_sign_in),
        )
        // A tapped notification's `?push=<delivery>` (server round 5 §1). Added before
        // `require_full_auth` so it runs inside it (a later layer runs earlier) and sees
        // `CurrentAdmin`.
        .layer(from_fn_with_state(
            state.clone(),
            handlers::notifications::push_marker,
        ))
        // A save (a POST answered with a 303 back to its page) in the security log, coalesced per
        // parent and page (Q29); inside require_full_auth too, for its `CurrentAdmin`.
        .layer(from_fn_with_state(state.clone(), settings_log::log_saves))
        .layer(from_fn_with_state(
            state.clone(),
            security::require_full_auth,
        ));

    // The app lock (design 74 §3): the lock screen, its challenge and the unlock - signed in, and exempt from the
    // lock by `lock::EXEMPT` (the router walk in `tests::app_lock` keeps every other route locked) - and the input
    // beacon. Not inside admin_routes' layers: none is a settings save or carries a push marker.
    let lock_routes = Router::new()
        .route(
            lock::LOCK_ROUTE,
            get(handlers::lock::page)
                .post(handlers::lock::unlock)
                .layer(DefaultBodyLimit::max(LOCK_FORM_LIMIT)),
        )
        .route(
            lock::OPTIONS_ROUTE,
            post(handlers::lock::options).layer(DefaultBodyLimit::max(LOCK_OPTIONS_LIMIT)),
        )
        // D3.3: the page's input beacon (static/app-lock.js, at most once a minute) - a use of the app, so the lock's
        // check moves the session's last use on the way in. Not exempt: locked, it is 423 like any other.
        .route(lock::BEACON_ROUTE, post(handlers::lock::used))
        .layer(from_fn_with_state(
            state.clone(),
            security::require_full_auth,
        ));

    let mut app = Router::new()
        .merge(public_routes)
        .merge(onboarding_routes)
        .merge(lock_routes)
        .merge(admin_routes);
    if state.net.admin_device_api {
        app = app.merge(device_routes::device_routes(state.clone()));
    }
    app.route("/healthz", get(healthz))
        .nest_service("/static", ServeDir::new("static"))
        .fallback(not_found)
        .with_state(state.clone())
        .layer(session_layer)
        // Every answer that sends the browser to /login, logged with why (2026-10-25).
        .layer(from_fn_with_state(
            state.clone(),
            security::log_sign_in_redirects,
        ))
        // Before the session is read: a cross-site form never acts (design 22 §3.2.5).
        .layer(from_fn_with_state(state.clone(), admin_auth::csrf_guard))
        // A save posted by scroll-restore.js learns where its redirect goes, so the page can replace its own history
        // entry (`admin_auth::stay_answer`, 2026-11-14).
        .layer(axum::middleware::from_fn(admin_auth::stay_answer))
        // A POST's own page is marked so reconnect.js never reloads it (qa-srv-sweep-resume M1).
        .layer(axum::middleware::from_fn(admin_auth::mark_post_answer))
        // Every page's iPhone status bar style by Safari's version (`status_bar`, 2026-11-10).
        .layer(axum::middleware::from_fn(status_bar::old_safari_bar))
        .layer(axum::middleware::from_fn(admin_auth::admin_headers))
        // Text answers gzip'd, never a page with a secret (`admin_auth::Compressible`).
        .layer(
            tower_http::compression::CompressionLayer::new().compress_when(
                tower_http::compression::predicate::SizeAbove::new(1024)
                    .and(admin_auth::compress_when),
            ),
        )
        // Outermost: a refused request never reaches the session store.
        .layer(from_fn_with_state(state, gate::admin_gate))
}

/// Every migration in `migrations/`, compiled in.
pub(crate) static MIGRATOR: sqlx::migrate::Migrator = sqlx::migrate!("./migrations");

/// Opens the SQLite pool with this app's connection settings and runs all migrations; panics on
/// failure (tests, subcommands). `main` uses [try_connect_db].
pub async fn connect_db(database_url: &str) -> SqlitePool {
    try_connect_db(database_url)
        .await
        .unwrap_or_else(|err| panic!("{err}"))
}

/// [connect_db] without the panic. With migrations pending on an existing database, it first
/// takes `data/backups/pre-migrate-<from>-<to>.db` (`startup::pre_migration_backup`, design 22
/// §6) - for every deploy kind - and refuses to migrate without it.
pub async fn try_connect_db(database_url: &str) -> Result<SqlitePool, String> {
    let connect_options = SqliteConnectOptions::from_str(database_url)
        .map_err(|err| format!("invalid DATABASE_URL: {err}"))?
        .create_if_missing(true)
        .foreign_keys(true)
        .journal_mode(sqlx::sqlite::SqliteJournalMode::Wal)
        .synchronous(SqliteSynchronous::Normal)
        .busy_timeout(std::time::Duration::from_secs(5))
        // Deleted rows (retention pruning, the dropped monitoring tables) are overwritten in the
        // file instead of lingering in free pages.
        .pragma("secure_delete", "on");

    let db = SqlitePoolOptions::new()
        .connect_with(connect_options)
        .await
        .map_err(|err| format!("failed to connect to database: {err:?}"))?;

    if let Some(path) = startup::sqlite_path(database_url) {
        let latest = MIGRATOR
            .iter()
            .map(|migration| migration.version)
            .max()
            .unwrap_or(0);
        if let Some(backup) = startup::pre_migration_backup(&db, &path, latest).await? {
            tracing::info!(
                "migrations pending - the database before them is in {}",
                backup.display()
            );
        }
    }

    MIGRATOR
        .run(&db)
        .await
        .map_err(|err| format!("failed to run migrations: {err}"))?;
    // The old weekday/weekend/bedtime schedule becomes time rules, once per row (handy step 6).
    time_rules::migrate_legacy(&db)
        .await
        .map_err(|err| format!("failed to convert the old schedules into time rules: {err}"))?;
    // Rules that cross midnight become the phone's Bedtime or are split (design 66 §3.5); at
    // every start, idempotent, one transaction per phone or rule.
    time_rules::migrate_crossing(&db)
        .await
        .map_err(|err| format!("failed to convert the rules that cross midnight: {err}"))?;
    // A ring, pause or location update still waiting when the server stopped is never sent after
    // it starts again: the Pi has no RTC, so its clock may run behind until NTP fixes it, and the
    // hour couldn't be trusted (QA of cmd-expiry, Low 4).
    handlers::device_api::end_expiring_at_start(&db).await;

    Ok(db)
}
