//! In-process tests: the real router from `build_admin_router`, a fresh migrated SQLite database per
//! test (a temp file, so WAL mode and multiple pool connections behave as in production), and
//! requests sent straight to the router - no network, no background tasks.

mod admin_auth;
mod airplane_mode;
mod android_lock_page;
mod app_display;
mod app_groups;
mod app_lock;
mod app_logos;
mod app_page;
mod app_updates;
mod attention;
mod avatars;
mod backup_secrets;
mod blocked_numbers;
mod bluetooth_pairing;
mod caldav;
mod caldav_per_phone;
mod calendar;
mod calendar_check;
mod calendar_feeds;
mod calls;
mod calls_simpler;
mod catalog_holds;
mod catalog_pins;
mod cleanup;
mod clock_skew;
mod command_expiry;
mod command_receipts;
mod contact_requests;
mod custom_dns;
mod deploy_scripts;
mod device_api;
mod device_key;
mod device_pages;
mod devices_list;
mod dialer_row;
mod dns_blocklist;
mod docker;
mod edge;
mod emergency_menu;
mod emulator_keys;
mod enrol_key;
mod enrollment;
pub(crate) mod fake_dav;
mod family_zones;
mod fdroid;
mod hardening;
mod i18n_pages;
mod install_now;
mod intake_limits;
mod launcher_ui;
mod leave_tailnet;
mod listeners;
mod locate_page;
mod location_follow;
mod locations;
mod lock_glance;
mod lock_now;
mod logins;
mod min_server;
mod mmsc_hosts;
mod mobile_network;
pub(crate) mod music;
mod music_art;
pub(crate) mod music_spotify;
mod music_storytel;
mod music_sweep;
mod notification_channels;
mod notification_listeners;
mod notifications;
mod outbound_clients;
mod parent_notes;
mod parent_pin;
mod parents;
mod passkey_only;
mod passkeys;
mod play;
mod policy_etag;
mod power;
mod provisioning;
mod rename_phone;
mod rotation;
mod rule_pause;
mod safety_changes;
mod screen_time;
mod screen_week;
pub(crate) mod seeded_family;
mod server_tls;
mod settings_log;
pub(crate) mod settings_pages;
mod setup_status;
mod shell;
mod shortcuts;
mod sms;
mod sms_page;
mod sound_mode;
mod status_heartbeat;
mod step10;
mod step11;
mod step9;
mod summary;
mod system_apps;
mod time_pages;
mod time_request;
mod time_rules;
mod tracked_apps;
mod unified_push;
mod wallpapers;
mod weather;
mod web_push;
mod window_relock;
mod zone_networks;
mod zone_watch;
mod zones;

use axum::Router;
use axum::body::Body;
use axum::extract::ConnectInfo;
use axum::http::{HeaderMap, Method, Request, StatusCode, header};
use http_body_util::BodyExt;
use sqlx::SqlitePool;
use tower::ServiceExt;
use tower_sessions_sqlx_store::SqliteStore;

use crate::config::ForkConfig;
use crate::{AppState, build_admin_router, connect_db, dns_engine, security};

/// The password of every account [TestApp::admin_cookie] and [TestApp::admin_cookie_as] sign in (a re-auth form's).
/// A fixture's 2026 date as the pages show it now ("6 Oct", or "6 Oct 2026" once the clock is past 2026:
/// `display_time::Zone::date_of` adds the year for another year than today's).
pub fn in_2026(day_month: &str) -> String {
    use chrono::Datelike;
    if chrono::Utc::now().year() == 2026 {
        day_month.to_string()
    } else {
        format!("{day_month} 2026")
    }
}

pub const ADMIN_PASSWORD: &str = "correct horse battery staple";

pub struct TestApp {
    pub router: Router,
    /// The same state the router was built with - lets tests call an admin handler directly
    /// (skipping the session/2FA middleware) or build a second router with different config.
    pub state: AppState,
    pub db: SqlitePool,
    /// Every music source fetch's canned answers (designs 21, 21b): `fetch.answer(url, status,
    /// body)`.
    pub fetch: std::sync::Arc<music::CannedFetch>,
    /// The push services (design 35): every push recorded, answered from a script.
    pub pushes: std::sync::Arc<web_push::ScriptedPush>,
    _dir: tempfile::TempDir,
}

/// The peer every plain test request comes from.
pub const LOOPBACK_PEER: std::net::SocketAddr =
    std::net::SocketAddr::new(std::net::IpAddr::V4(std::net::Ipv4Addr::LOCALHOST), 40000);

pub struct TestResponse {
    pub status: StatusCode,
    pub headers: HeaderMap,
    pub body: Vec<u8>,
}

impl TestResponse {
    pub fn json(&self) -> serde_json::Value {
        serde_json::from_slice(&self.body).unwrap_or_else(|e| {
            panic!(
                "response is not JSON ({e}): {}",
                String::from_utf8_lossy(&self.body)
            )
        })
    }
}

/// Status and body of a response from a handler called directly (see `TestApp::state`).
pub async fn read_response(response: axum::response::Response) -> TestResponse {
    let status = response.status();
    let headers = response.headers().clone();
    let body = response
        .into_body()
        .collect()
        .await
        .expect("failed to read body")
        .to_bytes()
        .to_vec();
    TestResponse {
        status,
        headers,
        body,
    }
}

impl TestResponse {
    pub fn text(&self) -> String {
        String::from_utf8_lossy(&self.body).into_owned()
    }

    /// The `Location` header of a redirect.
    pub fn location(&self) -> Option<&str> {
        self.headers
            .get(header::LOCATION)
            .and_then(|v| v.to_str().ok())
    }
}

impl TestApp {
    pub async fn new() -> Self {
        Self::with_net(crate::net::NetConfig::default()).await
    }

    /// A test app whose listeners are configured like `vars` (`BIND_ADDR`, `ADMIN_PUBLIC`, ...,
    /// design 22 §2).
    pub async fn with_env(vars: &[(&str, &str)]) -> Self {
        let vars = vars
            .iter()
            .map(|(k, v)| (k.to_string(), v.to_string()))
            .collect();
        let mut config = ForkConfig::for_tests();
        config.pwa_default_lang = ForkConfig::from_vars(&vars).pwa_default_lang;
        config.status_heartbeat = ForkConfig::from_vars(&vars).status_heartbeat;
        let passkeys = crate::webauthn::PasskeyConfig::from_vars(&vars)
            .expect("the test's PASSKEY_RP_ID/PASSKEY_ORIGINS");
        Self::with_net_config(crate::net::NetConfig::from_vars(&vars), config, passkeys).await
    }

    /// A test app with `config` (the default listeners).
    pub async fn with_config(config: ForkConfig) -> Self {
        Self::with_net_config(crate::net::NetConfig::default(), config, Default::default()).await
    }

    pub async fn with_net(net: crate::net::NetConfig) -> Self {
        Self::with_net_config(net, ForkConfig::for_tests(), Default::default()).await
    }

    async fn with_net_config(
        net: crate::net::NetConfig,
        config: ForkConfig,
        passkeys: crate::webauthn::PasskeyConfig,
    ) -> Self {
        // As `main` does before anything opens a connection: handlers that build a reqwest
        // client (the DNS upstream switch refreshes the blocklists) need the process-wide rustls
        // provider. The FCM tests used to install it as a side effect (design 19).
        let _ = rustls::crypto::ring::default_provider().install_default();
        let dir = tempfile::tempdir().expect("failed to create temp dir");
        let url = format!("sqlite://{}", dir.path().join("test.db").display());
        let db = connect_db(&url).await;

        let session_store = SqliteStore::new(db.clone());
        session_store
            .migrate()
            .await
            .expect("failed to run session store migrations");
        // Plain HTTP in tests, so cookies must not be Secure-only (`INSECURE_COOKIES`: the
        // cookie is a plain `handy`).
        let session_layer = crate::security::session_layer(session_store, true, 30);

        let (command_notify, _) = tokio::sync::broadcast::channel(64);
        let fetch = std::sync::Arc::new(music::CannedFetch::default());
        let pushes = std::sync::Arc::new(web_push::ScriptedPush::default());
        let state = AppState {
            db: db.clone(),
            session_cookie: crate::security::session_cookie_name(true),
            dns_compiled: dns_engine::empty_compiled_blocklist(),
            command_notify,
            config: std::sync::Arc::new(config),
            server_version: crate::server_version(),
            data_dir: std::sync::Arc::new(dir.path().join("data")),
            photo_dir: std::sync::Arc::new(dir.path().join("contact_photos")),
            photo_original_dir: std::sync::Arc::new(dir.path().join("contact_photo_originals")),
            dns_feed_dir: std::sync::Arc::new(dir.path().join("dns_feeds")),
            wallpaper_dir: std::sync::Arc::new(dir.path().join("wallpapers")),
            avatar_dir: std::sync::Arc::new(dir.path().join("device_avatars")),
            app_logo_dir: std::sync::Arc::new(dir.path().join("app_logos")),
            app_logos: Default::default(),
            command_streams: Default::default(),
            app_syncs: Default::default(),
            apk_upload: std::sync::Arc::new(tokio::sync::Semaphore::new(1)),
            tracked_apps_dir: std::sync::Arc::new(dir.path().join("tracked_apps")),
            music_files_dir: std::sync::Arc::new(dir.path().join("music_files")),
            music_cover_dir: std::sync::Arc::new(dir.path().join("music_covers")),
            music_art_dir: std::sync::Arc::new(dir.path().join("music_art")),
            music_key: Some(std::sync::Arc::new(
                crate::music_secret::MusicKey::from_bytes(&[42; 32]),
            )),
            // Made in the temp dir, as the server makes its own (never a fixture).
            kid_pin_key: Some(std::sync::Arc::new(
                crate::kid_pin::load(&dir.path().join("data").join("keys").join("kid-pin.key"))
                    .expect("the Child PIN's key in the temp dir"),
            )),
            // The real gate (one request at a time), without the 200 ms spacing.
            music_fetch: std::sync::Arc::new(crate::music_net::Gated::new(
                fetch.clone(),
                std::time::Duration::ZERO,
            )),
            music_sweep: Default::default(),
            music_libraries: Default::default(),
            storytel: Default::default(),
            spotify: Default::default(),
            net: std::sync::Arc::new(net),
            audit: Default::default(),
            limits: Default::default(),
            tokens: Default::default(),
            // Design 129 §7.2: the fake attestation (no test needs a real chain but `attestation::tests`), and an
            // empty, fresh revocation list.
            device_keys: {
                let mut keys = crate::device_key::DeviceKeys::default();
                keys.attest = crate::device_key::testing::fake_attest;
                keys.status
                    .take(br#"{"entries": {}}"#, chrono::Utc::now())
                    .expect("an empty list");
                std::sync::Arc::new(keys)
            },
            enrollment: Default::default(),
            passwords: Default::default(),
            passkeys: std::sync::Arc::new(crate::passkeys::Passkeys::new(passkeys)),
            push: std::sync::Arc::new(crate::push::Push::new(
                Some(std::sync::Arc::new(
                    crate::webpush::VapidKey::from_pkcs8(
                        &crate::webpush::VapidKey::generate_pkcs8(),
                    )
                    .unwrap(),
                )),
                None,
                pushes.clone(),
            )),
            kid_writes: Default::default(),
            screen_week: Default::default(),
            server_release: Default::default(),
            launcher_check: Default::default(),
            // MET through its own real gate, answered by the canned fetch; a short wait so a slow fetch's test takes
            // no 6 s.
            weather_fetch: std::sync::Arc::new(crate::music_net::Gated::new(
                fetch.clone(),
                std::time::Duration::ZERO,
            )),
            // The web filter's lists answered by the canned fetch (`fetch.answer(url, ..)`).
            blocklist_fetch: fetch.clone(),
            // The map tiles from OpenStreetMap answered by the canned fetch.
            tile_fetch: fetch.clone(),
            map_tiles: Default::default(),
            weather: {
                let mut weather = crate::weather_cache::Weather::default();
                weather.forecast_wait = std::time::Duration::from_millis(500);
                weather.nowcast_wait = std::time::Duration::from_millis(500);
                // A quick retry's "5 s" is 50 ms here.
                weather.quick_second = std::time::Duration::from_millis(10);
                std::sync::Arc::new(weather)
            },
            unified_push: Default::default(),
            // Every integration's calls out answered by the canned fetch, without the spacing.
            integrations: crate::integrations::Integrations::with_source(fetch.clone()),
        };

        // The setup QR's launcher check as if it had just passed (design 86): no test downloads
        // the real launcher; `launcher_check::tests` and `tests::provisioning` set other results.
        state.launcher_check.set(
            &state.config,
            crate::launcher_check::Checked {
                verdict: crate::launcher_check::Verdict::Works,
                version: Some("0.39.0".to_string()),
                published: None,
                min_sdk: Some(34),
            },
        );

        TestApp {
            router: build_admin_router(state.clone(), session_layer),
            state,
            db,
            fetch,
            pushes,
            _dir: dir,
        }
    }

    pub async fn request(
        &self,
        method: Method,
        uri: &str,
        bearer: Option<&str>,
        json: Option<serde_json::Value>,
    ) -> TestResponse {
        let mut builder = Request::builder().method(method).uri(uri);
        if let Some(token) = bearer {
            builder = builder.header(header::AUTHORIZATION, format!("Bearer {token}"));
        }
        let body = match json {
            Some(value) => {
                builder = builder.header(header::CONTENT_TYPE, "application/json");
                Body::from(value.to_string())
            }
            None => Body::empty(),
        };
        self.send(builder.body(body).expect("failed to build request"))
            .await
    }

    /// The phone's `GET /api/devices/policy` with `token`: a 200, as JSON.
    pub async fn policy(&self, token: &str) -> serde_json::Value {
        let res = self
            .request(Method::GET, "/api/devices/policy", Some(token), None)
            .await;
        assert_eq!(res.status, StatusCode::OK, "{}", res.text());
        res.json()
    }

    /// The phone's `POST /api/devices/status` with `token`: `{"lock_reason": "NONE",
    /// "kiosk_engaged": true}` with `extra`'s keys over it; a 204.
    pub async fn post_status(&self, token: &str, extra: serde_json::Value) {
        let mut body = serde_json::json!({ "lock_reason": "NONE", "kiosk_engaged": true });
        for (key, value) in extra.as_object().expect("an object of status keys") {
            body[key] = value.clone();
        }
        let res = self
            .request(Method::POST, "/api/devices/status", Some(token), Some(body))
            .await;
        assert_eq!(res.status, StatusCode::NO_CONTENT, "{}", res.text());
    }

    /// Sends a request through the router as a real connection would: with a fixed loopback
    /// `ConnectInfo` (handlers that rate-limit by client address extract it).
    pub async fn send(&self, request: Request<Body>) -> TestResponse {
        self.send_via(&self.router, LOOPBACK_PEER, request).await
    }

    /// Sends a request through `router` (the admin router, or [TestApp::device_router]) from the
    /// TCP peer `peer`.
    pub async fn send_via(
        &self,
        router: &Router,
        peer: std::net::SocketAddr,
        request: Request<Body>,
    ) -> TestResponse {
        read_response(self.call_via(router, peer, request).await).await
    }

    /// [TestApp::send_via] without reading the body (a stream).
    pub async fn call_via(
        &self,
        router: &Router,
        peer: std::net::SocketAddr,
        mut request: Request<Body>,
    ) -> axum::response::Response {
        request.extensions_mut().insert(ConnectInfo(peer));
        router
            .clone()
            .oneshot(request)
            .await
            .expect("router returned an error")
    }

    /// The admin listener's router on a changed copy of the state (another config), with its own
    /// session layer on the same database.
    pub fn admin_router(&self, state: AppState) -> Router {
        let store = SqliteStore::new(self.db.clone());
        build_admin_router(state, crate::security::session_layer(store, true, 30))
    }

    /// The phone listener's router (`DEVICE_BIND_ADDR`) on the same state.
    pub fn device_router(&self) -> Router {
        crate::build_device_router(self.state.clone())
    }

    /// A urlencoded form POST (or other method) with an optional session cookie, as a browser
    /// sends the admin UI's forms. Repeated keys are sent repeatedly.
    pub async fn request_form(
        &self,
        method: Method,
        uri: &str,
        cookie: Option<&str>,
        fields: &[(&str, &str)],
    ) -> TestResponse {
        let body = form_urlencoded::Serializer::new(String::new())
            .extend_pairs(fields)
            .finish();
        let mut builder = Request::builder()
            .method(method)
            .uri(uri)
            .header(header::CONTENT_TYPE, "application/x-www-form-urlencoded");
        if let Some(cookie) = cookie {
            builder = builder.header(header::COOKIE, cookie);
        }
        self.send(
            builder
                .body(Body::from(body))
                .expect("failed to build request"),
        )
        .await
    }

    /// A GET with a session cookie (an admin page).
    pub async fn get_page(&self, uri: &str, cookie: &str) -> TestResponse {
        let request = Request::builder()
            .uri(uri)
            .header(header::COOKIE, cookie)
            .body(Body::empty())
            .expect("failed to build request");
        self.send(request).await
    }

    /// A redirect's `#fragment` is on the page it lands on (qa-browser-fixes-code L1): without JS
    /// a fragment that names nothing leaves the answer at the top. Follows `response` (a redirect)
    /// with a GET and checks that page has `id="<fragment>"`; a redirect without one passes.
    #[track_caller]
    pub fn assert_lands<'a>(
        &'a self,
        response: &'a TestResponse,
        cookie: &'a str,
    ) -> impl std::future::Future<Output = ()> + 'a {
        let location = response
            .location()
            .unwrap_or_else(|| panic!("not a redirect: {}", response.status))
            .to_string();
        let caller = std::panic::Location::caller();
        async move {
            let Some((page, fragment)) = location.split_once('#') else {
                return;
            };
            let landed = self.get_page(page, cookie).await;
            assert_eq!(landed.status, StatusCode::OK, "{location} (from {caller})");
            assert!(
                landed.text().contains(&format!("id=\"{fragment}\"")),
                "{location} lands on no #{fragment} (from {caller})"
            );
        }
    }

    /// Logs in through the real `/login` and `/auth/verify-2fa` forms as a fully onboarded admin
    /// (password changed, TOTP enrolled with a fixed secret) and returns the session cookie
    /// (`name=value`) for `request_form`/`get_page`, so admin routes run behind the real
    /// session/2FA middleware.
    pub async fn admin_cookie(&self) -> String {
        self.signed_in_as("parent", None).await
    }

    /// [Self::admin_cookie] for another ready account in the same family (design 62): `username`
    /// with the display name `name`, the same password and TOTP secret as "parent".
    pub async fn admin_cookie_as(&self, username: &str, name: &str) -> String {
        self.signed_in_as(username, Some(name)).await
    }

    async fn signed_in_as(&self, username: &str, name: Option<&str>) -> String {
        const PASSWORD: &str = ADMIN_PASSWORD;
        const TOTP_SECRET: &str = "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP";
        sqlx::query(
            "INSERT OR IGNORE INTO admin_users \
             (username, display_name, password_hash, must_change_password, totp_secret, \
              totp_enabled) \
             VALUES (?, ?, ?, 0, ?, 1)",
        )
        .bind(username)
        .bind(name)
        .bind(security::hash_password(PASSWORD))
        .bind(TOTP_SECRET)
        .execute(&self.db)
        .await
        .expect("failed to seed the admin user");

        let login = self
            .request_form(
                Method::POST,
                "/login",
                None,
                &[("username", username), ("password", PASSWORD)],
            )
            .await;
        assert_eq!(
            login.location(),
            Some("/auth/verify-2fa"),
            "{}",
            login.text()
        );
        let cookie = session_cookie(&login).expect("login set no session cookie");

        let code = self.next_totp_code(username, TOTP_SECRET).await;
        let verify = self
            .request_form(
                Method::POST,
                "/auth/verify-2fa",
                Some(&cookie),
                &[("code", &code)],
            )
            .await;
        assert_eq!(verify.location(), Some("/"), "{}", verify.text());
        session_cookie(&verify).unwrap_or(cookie)
    }

    /// An onboarded admin row ("parent", as [Self::admin_cookie] seeds it, without a session), for
    /// a handler called directly with its `CurrentAdmin`.
    pub async fn an_admin(&self) -> crate::models::AdminUser {
        sqlx::query(
            "INSERT OR IGNORE INTO admin_users \
             (username, password_hash, must_change_password, totp_enabled) VALUES ('parent', 'x', 0, 1)",
        )
        .execute(&self.db)
        .await
        .expect("failed to seed the admin user");
        sqlx::query_as(concat!(
            crate::admin_select!(),
            " WHERE username = 'parent'"
        ))
        .fetch_one(&self.db)
        .await
        .expect("no admin")
    }

    /// A TOTP code the server accepts now: for the current step, or a later one when that step
    /// was already used (a code works once - design 22 §3.2.1), waiting for it if needed.
    pub async fn next_totp_code(&self, username: &str, secret: &str) -> String {
        let last: Option<i64> =
            sqlx::query_scalar("SELECT totp_last_step FROM admin_users WHERE username = ?")
                .bind(username)
                .fetch_one(&self.db)
                .await
                .expect("no such admin");
        loop {
            let now_step = (crate::admin_auth::now_secs() / 30) as i64;
            let step = last.map_or(now_step, |last| now_step.max(last + 1));
            if step <= now_step + 1 {
                return security::totp_for_secret(secret, username).generate(step as u64 * 30);
            }
            tokio::time::sleep(std::time::Duration::from_millis(500)).await;
        }
    }

    /// Inserts a device the way `handlers::devices::create_device` does (its own tone, kiosk on,
    /// policy row present) and gives it a setup-QR enrollment code (design 22: stored hashed, valid
    /// 30 minutes), returning `(device_id, enrollment_code)`.
    pub async fn create_device(&self, name: &str) -> (i64, String) {
        let id: i64 = sqlx::query_scalar(&crate::handlers::devices::insert_device_sql())
            .bind(name)
            .fetch_one(&self.db)
            .await
            .expect("failed to insert device");
        sqlx::query("INSERT INTO device_policy (device_id, kiosk_desired) VALUES (?, 1)")
            .bind(id)
            .execute(&self.db)
            .await
            .expect("failed to insert device policy");
        let code = self.new_code(id, crate::enrollment::Kind::Qr).await;
        (id, code)
    }

    /// Design 114 §5.8: a Parent PIN for the phone (a fake hash), which Connect and New Setup Code need before they
    /// make a code.
    pub async fn set_parent_pin(&self, device_id: i64) {
        sqlx::query(
            "UPDATE device_policy SET override_pin_hash = 'aGFzaA', override_pin_salt = 'c2FsdA' \
             WHERE device_id = ?",
        )
        .bind(device_id)
        .execute(&self.db)
        .await
        .expect("failed to set a Parent PIN");
    }

    /// A new enrollment code of `kind` for a device, as the device page or the QR page makes one.
    pub async fn new_code(&self, device_id: i64, kind: crate::enrollment::Kind) -> String {
        crate::enrollment::new_code(&self.state, device_id, kind)
            .await
            .expect("failed to make an enrollment code")
            .0
    }

    /// Creates and enrolls a device, returning `(device_id, bearer_token)`.
    pub async fn enrolled_device(&self, name: &str) -> (i64, String) {
        let (id, code) = self.create_device(name).await;
        let res = self
            .request(
                Method::POST,
                "/api/devices/enroll",
                None,
                Some(crate::tests::enroll_body(&code)),
            )
            .await;
        assert_eq!(res.status, StatusCode::OK, "enrollment failed");
        let token = res.json()["device_token"]
            .as_str()
            .expect("no device_token in enroll response")
            .to_string();
        (id, token)
    }
}

/// Design 129b §10.1: an enrolment body that passes - a fresh `TestKey`'s chain through the fake attestation for
/// `code`'s challenge, its proof, and an attempt. Every test that enrols a phone posts this.
pub fn enroll_body(code: &str) -> serde_json::Value {
    let key = crate::device_key::testing::TestKey::new();
    let challenge = crate::attestation::enroll_challenge(&crate::enrollment::normalize(code));
    let proof = key.sign(crate::attestation::proof_message(&challenge, "enroll").as_bytes());
    let b64u = |bytes: &[u8]| {
        base64::Engine::encode(&base64::engine::general_purpose::URL_SAFE_NO_PAD, bytes)
    };
    serde_json::json!({
        "enrollment_code": code,
        "attempt": b64u(&crate::device_key::random_bytes::<16>()),
        "chain": key.chain(&challenge, serde_json::json!({})),
        "proof": b64u(&proof),
    })
}

/// `name=value` of the first `Set-Cookie` header, if any.
fn session_cookie(response: &TestResponse) -> Option<String> {
    response
        .headers
        .get(header::SET_COOKIE)
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.split(';').next())
        .map(str::to_string)
}

// ------------------------------------------------------------------------------------------------
// Page markup helpers (design 31 §5.5, M8). Tests assert on what a control *is* - checked, saving
// itself, posting where - never on attribute order or whitespace, so a restyled switch
// (`class="sw" role="switch"`) or a moved handler (`data-autosave`) changes no test.
// ------------------------------------------------------------------------------------------------

/// One start tag: where it starts in the page and its attributes in order (a bare attribute has
/// no value). Values are the raw text between the quotes, still HTML-escaped.
pub struct Tag<'a> {
    pub start: usize,
    pub attrs: Vec<(&'a str, Option<&'a str>)>,
}

impl<'a> Tag<'a> {
    pub fn attr(&self, name: &str) -> Option<&'a str> {
        self.attrs
            .iter()
            .find(|(key, _)| key.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.unwrap_or(""))
    }

    pub fn has(&self, name: &str) -> bool {
        self.attrs
            .iter()
            .any(|(key, _)| key.eq_ignore_ascii_case(name))
    }
}

/// Every `<name ...>` start tag in `html`, in page order.
pub fn tags<'a>(html: &'a str, name: &str) -> Vec<Tag<'a>> {
    let open = format!("<{name}");
    let mut found = Vec::new();
    let mut from = 0;
    while let Some(at) = html[from..].find(&open).map(|i| from + i) {
        from = at + open.len();
        let rest = &html[from..];
        // `<input` must not match `<inputs`: the name ends at whitespace, `/` or `>`.
        if !rest.starts_with(|c: char| c.is_ascii_whitespace() || c == '>' || c == '/') {
            continue;
        }
        let (attrs, len) = parse_attrs(rest);
        found.push(Tag { start: at, attrs });
        from += len;
    }
    found
}

/// The phone's status lines in `html` (`data-line`: the Devices row's one, the summary header's
/// one or two; `phone_status`) as a reader sees them: the tags and the screen reader's battery
/// name left out, the entities as Askama wrote them.
pub fn status_lines(html: &str) -> Vec<String> {
    let mut lines = Vec::new();
    let mut from = 0;
    while let Some(at) = html[from..].find(" data-line>").map(|i| from + i) {
        let element = &html[html[..at].rfind('<').unwrap() + 1..at];
        let element = element.split(' ').next().unwrap();
        let (open, close) = (format!("<{element}"), format!("</{element}>"));
        let body = &html[at + " data-line>".len()..];
        // The line's end: its own close tag, past the ones of the same name inside it.
        let (mut depth, mut end) = (1, 0);
        while depth > 0 {
            let next_open = body[end..]
                .match_indices(&open)
                .map(|(i, _)| end + i)
                .find(|&o| body[o + open.len()..].starts_with([' ', '>']));
            let next_close = end + body[end..].find(&close).expect("the line's end");
            match next_open {
                Some(o) if o < next_close => {
                    depth += 1;
                    end = o + open.len();
                }
                _ => {
                    depth -= 1;
                    end = next_close + if depth > 0 { close.len() } else { 0 };
                }
            }
        }
        let mut text = String::new();
        let mut rest = &body[..end];
        while let Some(lt) = rest.find('<') {
            text.push_str(&rest[..lt]);
            let tag_end = lt + rest[lt..].find('>').unwrap() + 1;
            rest = if rest[lt..tag_end].contains("visually-hidden") {
                let after = &rest[tag_end..];
                &after[after.find("</span>").unwrap() + "</span>".len()..]
            } else {
                &rest[tag_end..]
            };
        }
        text.push_str(rest);
        lines.push(text);
        from = at + " data-line>".len() + end;
    }
    lines
}

/// The attributes up to the tag's `>` (quotes respected) and how many bytes that took.
type Attrs<'a> = Vec<(&'a str, Option<&'a str>)>;

fn parse_attrs(text: &str) -> (Attrs<'_>, usize) {
    let bytes = text.as_bytes();
    let mut attrs = Vec::new();
    let mut i = 0;
    loop {
        while i < bytes.len() && (bytes[i].is_ascii_whitespace() || bytes[i] == b'/') {
            i += 1;
        }
        if i >= bytes.len() || bytes[i] == b'>' {
            return (attrs, (i + 1).min(bytes.len()));
        }
        let key_start = i;
        while i < bytes.len()
            && !matches!(bytes[i], b'=' | b'>' | b'/')
            && !bytes[i].is_ascii_whitespace()
        {
            i += 1;
        }
        let key = &text[key_start..i];
        if i < bytes.len() && bytes[i] == b'=' {
            i += 1;
            match bytes.get(i).copied() {
                Some(quote @ (b'"' | b'\'')) => {
                    let value_start = i + 1;
                    let end = text[value_start..]
                        .find(quote as char)
                        .map_or(text.len(), |e| value_start + e);
                    attrs.push((key, Some(&text[value_start..end])));
                    i = (end + 1).min(bytes.len());
                }
                _ => {
                    let value_start = i;
                    while i < bytes.len() && bytes[i] != b'>' && !bytes[i].is_ascii_whitespace() {
                        i += 1;
                    }
                    attrs.push((key, Some(&text[value_start..i])));
                }
            }
        } else {
            attrs.push((key, None));
        }
    }
}

/// The form controls (`input`, `select`, `textarea`) named `name`, in page order.
fn controls<'a>(html: &'a str, name: &str) -> Vec<Tag<'a>> {
    let mut found: Vec<Tag<'a>> = ["input", "select", "textarea"]
        .iter()
        .flat_map(|kind| tags(html, kind))
        .filter(|tag| tag.attr("name") == Some(name))
        .collect();
    found.sort_by_key(|tag| tag.start);
    found
}

/// Whether the first `<input>` named `name` - with `value`, unless `value` is empty - is
/// checked; `None` when there is no such input. Slice `html` to one form or card first when the
/// name repeats.
pub fn input_checked(html: &str, name: &str, value: &str) -> Option<bool> {
    tags(html, "input")
        .into_iter()
        .find(|tag| {
            tag.attr("name") == Some(name) && (value.is_empty() || tag.attr("value") == Some(value))
        })
        .map(|tag| tag.has("checked"))
}

/// Whether a control named `name` saves its form when it changes: `data-autosave` (handled by
/// `static/autosave.js`), or an inline `onchange` that submits.
pub fn autosaves(html: &str, name: &str) -> bool {
    controls(html, name).iter().any(|tag| {
        tag.has("data-autosave") || tag.attr("onchange").is_some_and(|js| js.contains("submit"))
    })
}

/// The `action` of the form that holds the first control named `input_name`.
pub fn form_action_of<'a>(html: &'a str, input_name: &str) -> Option<&'a str> {
    let control = controls(html, input_name).into_iter().next()?;
    let form = tags(&html[..control.start], "form").into_iter().last()?;
    // The form must still be open at the control.
    if html[form.start..control.start].contains("</form>") {
        return None;
    }
    form.attr("action")
}

/// The tab the tab bar marks `aria-current="page"` (`devices`, `apps`, `locate`, `music`,
/// `settings`), or "" when none is (design 31 §3.1).
pub fn nav_current(html: &str) -> &str {
    let Some(start) = html.find("<nav class=\"tab-bar\"") else {
        return "";
    };
    let nav = &html[start..];
    let nav = &nav[..nav.find("</nav>").unwrap_or(nav.len())];
    tags(nav, "a")
        .into_iter()
        .find(|tag| tag.attr("aria-current") == Some("page"))
        .map_or("", |tag| tag.attr("data-tab").unwrap_or(""))
}

/// A phone's page in the PWA. Design 31 moves the device page's cards to sub-pages one step at a
/// time (§8); a test names the section, so a move changes this table, not the test.
#[derive(Clone, Copy, Debug)]
pub enum Section {
    /// `/devices/{id}`: the device page (the summary from design 31 step 10).
    Summary,
    /// `/devices/{id}/calls`: Calls & Contacts.
    Calls,
    /// `/devices/{id}/apps`: Apps (design 31 step 6) - Allowed and Not allowed, each app's switch
    /// and Name and icon, Download apps on Wi-Fi only.
    Apps,
    /// `/devices/{id}/music`: Music (design 31 step 7) - the music app, the library's switches,
    /// the settings form (mobile data, storage limit, volume cap, Storytel), Sonos, what the phone
    /// reported.
    Music,
    /// `/devices/{id}/time`: Lock Times (design 31 step 9, design 163) - whether a rule locks now and the next one,
    /// the bedtime, everyone's rules with a switch each, the phone's own rules.
    Time,
    /// `/devices/{id}/screen-time`: Screen Time (design 163) - Today, the Week card, the daily limit, the app groups,
    /// For the Child.
    ScreenTime,
    /// `/devices/{id}/calendar`: Calendar (design 69) - Dagen, the lock screen, the calendars, the title rules.
    Calendar,
    /// `/devices/{id}/lock`: Lock Screen & PINs (design 31 step 4) - the Child and Parent PINs,
    /// the screen timeout, the lock's background and notifications.
    Lock,
    /// `/devices/{id}/home`: Home Screen (design 31 step 5) - language and apps per row, the
    /// wallpapers, the quick controls.
    Home,
    /// `/devices/{id}/filter`: Web Filter (step 5) - the filter switch, this phone's lists and
    /// domains, the blocked-domain log.
    Filter,
    /// `/devices/{id}/about`: About This Phone (design 31 step 3) - the connection, sound,
    /// software, crash reports, starts without Vibb and the time lock.
    About,
    /// `/devices/{id}/advanced`: Advanced (step 3) - Restrictions, App screens, Updates &
    /// notifications, Connection, Remove Phone.
    Advanced,
}

/// The security log's rows of `event_type`, oldest first, as the log page reads them in `lang`
/// (design 70 §4: the words from `params`, else the stored facts or prose).
pub async fn security_words(
    app: &TestApp,
    event_type: &str,
    lang: crate::i18n::Lang,
) -> Vec<String> {
    let zone = crate::display_time::Zone::load(&app.db, lang).await;
    let now = chrono::Utc::now();
    sqlx::query_as::<_, (Option<String>, Option<String>)>(
        "SELECT detail, params FROM security_events WHERE event_type = ? ORDER BY id",
    )
    .bind(event_type)
    .fetch_all(&app.db)
    .await
    .unwrap()
    .into_iter()
    .map(|(detail, params)| {
        crate::security::Detail::shown(detail.as_deref(), params.as_deref(), &zone, now)
            .unwrap_or_default()
    })
    .collect()
}

/// `(kind, title, summary)` of a phone's events, oldest first, worded in `lang` as the inbox
/// words them (design 70 §4: nothing is stored as words any more).
pub async fn told_events(
    app: &TestApp,
    device: i64,
    lang: crate::i18n::Lang,
) -> Vec<(String, String, String)> {
    let zone = crate::display_time::Zone::load(&app.db, lang).await;
    let now = chrono::Utc::now();
    sqlx::query_as::<_, (String, String, String, Option<String>)>(
        "SELECT kind, title, summary, params FROM parent_events WHERE device_id = ? ORDER BY id",
    )
    .bind(device)
    .fetch_all(&app.db)
    .await
    .unwrap()
    .into_iter()
    .map(|(kind, title, summary, params)| {
        let (title, summary) =
            crate::parent_events::told(&kind, title, summary, params.as_deref(), &zone, now);
        (kind, title, summary)
    })
    .collect()
}

pub fn device_page(id: i64, section: Section) -> String {
    match section {
        Section::Summary => format!("/devices/{id}"),
        Section::Calls => format!("/devices/{id}/calls"),
        Section::Apps => format!("/devices/{id}/apps"),
        Section::Music => format!("/devices/{id}/music"),
        Section::Time => format!("/devices/{id}/time"),
        Section::ScreenTime => format!("/devices/{id}/screen-time"),
        Section::Calendar => format!("/devices/{id}/calendar"),
        Section::Lock => format!("/devices/{id}/lock"),
        Section::Home => format!("/devices/{id}/home"),
        Section::Filter => format!("/devices/{id}/filter"),
        Section::About => format!("/devices/{id}/about"),
        Section::Advanced => format!("/devices/{id}/advanced"),
    }
}

/// Add Contact's marker and switches as the page posts them with every switch on (design 80 D5).
pub const ADD_CONTACT_ALL_ON: [(&str, &str); 11] = [
    ("switches", "on"),
    ("calls_shown", "on"),
    ("calls", "on"),
    ("inbound", "on"),
    ("outbound", "on"),
    ("texts_shown", "on"),
    ("texts", "on"),
    ("sms_in", "on"),
    ("sms_out", "on"),
    ("show_on_home", "on"),
    ("mms", "on"),
];

/// A redirect (3xx) to `path` (with its query) and `fragment` (`None`: no `#` at all) - the
/// redirect table's check (design 31 §5.1).
#[track_caller]
pub fn assert_redirect(response: &TestResponse, path: &str, fragment: Option<&str>) {
    assert!(
        response.status.is_redirection(),
        "expected a redirect to {path}, got {}: {}",
        response.status,
        response.text()
    );
    let location = response.location().expect("a redirect without Location");
    let (got_path, got_fragment) = match location.split_once('#') {
        Some((p, f)) => (p, Some(f)),
        None => (location, None),
    };
    assert_eq!(got_path, path, "redirect path (Location: {location})");
    assert_eq!(
        got_fragment, fragment,
        "redirect fragment (Location: {location})"
    );
}
