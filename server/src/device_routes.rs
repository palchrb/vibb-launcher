//! The device-facing API (`/api/devices/*`), in one place (design 22 S0): the admin listener
//! serves it next to the admin UI, and the phone listener (`DEVICE_BIND_ADDR`) serves only this.
//! Every new device route goes here, never into `main.rs` (a test checks that `main.rs` holds no
//! `"/api/devices` literal).
//!
//! Enrollment is unauthenticated (the enrollment code itself is the one-shot credential); every
//! other route requires the bearer token issued at enrollment (`security::require_device_token`,
//! with the per-device limits of `limits`). Every route sits behind `limits::device_edge` (the
//! in-flight guard for requests without a valid token, the timeout, the response headers) and a
//! 512 KiB body limit (enroll reads at most 32 KiB itself). Design 129: a request signed with the phone's hardware
//! key (`Vibb-Signature`) is authenticated as the bearer is (`device_key`); the key's own routes are below.

use axum::Router;
use axum::extract::DefaultBodyLimit;
use axum::middleware::from_fn_with_state;
use axum::routing::{delete, get, post};

use crate::{AppState, handlers, limits, security};

/// An enrollment request: a short code, and (design 129 §5.1) the new key's attestation chain and proof - at most
/// six certificates of 4 KiB each, Base64 (§3 item 1).
pub const ENROLL_BODY_LIMIT: usize = 32 * 1024;

/// Every device route with its auth layer. Takes the state for the middleware; the caller adds it
/// to the router with `with_state` as usual.
pub fn device_routes(state: AppState) -> Router<AppState> {
    let public_routes = Router::new().route(
        "/api/devices/enroll",
        // The handler reads its own body: at most ENROLL_BODY_LIMIT, within 5 s, inside its cap.
        post(handlers::device_api::enroll),
    );

    let authed_routes = Router::new()
        .route("/api/devices/policy", get(handlers::device_api::policy))
        // Design 95 §3.5: a gzip'd report (`Content-Encoding: gzip`, the policy's `status_gzip`) is inflated by the
        // handler itself (`device_api::report_body`), inside `require_device_token` (never an unauthenticated body) and
        // after the whole compressed body was read - so after its signed hash was checked (design 129 code QA L4).
        // Another encoding is a 415; the inflated bytes stop at the device limit with a 413 (a gzip bomb).
        .route("/api/devices/status", post(handlers::device_api::status))
        .route(
            "/api/devices/command-result",
            post(handlers::device_api::command_result),
        )
        .route(
            "/api/devices/command-receipt",
            post(handlers::device_api::command_receipt),
        )
        .route(
            "/api/devices/commands/stream",
            get(handlers::device_api::commands_stream),
        )
        .route(
            "/api/devices/apps",
            get(handlers::device_api::tracked_app_updates).layer(gzip_answers()),
        )
        .route(
            "/api/devices/wallpapers/{hash}",
            get(handlers::device_api::wallpaper_image),
        )
        // Design 154 §3.5: a keyboard dictionary streamed through from its pinned URL, never stored.
        .route(
            "/api/devices/keyboard/dictionaries/{sha256}",
            get(crate::keyboard_dictionary::dictionary),
        )
        .route(
            "/api/devices/contact-photos/{hash}",
            get(handlers::device_api::contact_photo),
        )
        .route(
            "/api/devices/apps/{id}/download",
            get(handlers::device_api::tracked_app_download),
        )
        .route(
            "/api/devices/apps/progress",
            post(handlers::device_api::install_progress),
        )
        .route(
            "/api/devices/dns-blocklist",
            get(handlers::device_api::dns_blocklist).layer(gzip_answers()),
        )
        .route(
            "/api/devices/dns-events",
            post(handlers::device_api::dns_events),
        )
        .route(
            "/api/devices/crashes",
            post(handlers::device_api::crash_reports),
        )
        .route(
            "/api/devices/pin-events",
            post(handlers::parent_pin::pin_events),
        )
        .route(
            "/api/devices/power",
            post(handlers::device_api::power).layer(DefaultBodyLimit::max(
                handlers::device_api::POWER_BODY_LIMIT,
            )),
        )
        .route(
            "/api/devices/time-request",
            post(handlers::device_api::time_request).layer(DefaultBodyLimit::max(
                handlers::device_api::TIME_REQUEST_BODY_LIMIT,
            )),
        )
        // Design 98 §4.4: the parent code's pause of the rule in force, set offline on the phone.
        .route(
            "/api/devices/rule-pause",
            post(handlers::rule_pause::intake)
                .layer(DefaultBodyLimit::max(handlers::rule_pause::BODY_LIMIT)),
        )
        // Design 77 §14: the kid asks for a new contact from the phone book.
        .route(
            "/api/devices/contact-request",
            post(handlers::contact_requests::intake).layer(DefaultBodyLimit::max(
                handlers::contact_requests::BODY_LIMIT,
            )),
        )
        // Calls & Contacts tidied (6): the request's picture, raw `image/jpeg` or `image/png`, after an accepted request.
        .route(
            "/api/devices/contact-request/{id}/photo",
            post(handlers::contact_requests::upload_photo).layer(DefaultBodyLimit::max(
                handlers::contact_requests::PHOTO_MAX_BYTES,
            )),
        )
        // Design 114 §4.4: the setup flow's "Gjort" on a step the parent ticks.
        .route(
            "/api/devices/setup/ticks",
            post(crate::setup_status::tick)
                .layer(DefaultBodyLimit::max(crate::setup_status::TICK_BODY_LIMIT)),
        )
        // Design 161 §5: the phone's counted days of screen time, answered per day.
        .route(
            "/api/devices/screen-time",
            post(handlers::screen_time::days)
                .layer(DefaultBodyLimit::max(crate::screen_time::BODY_LIMIT)),
        )
        // Design 162 §5: the kid's ticks on the parents' notes, answered per tick.
        .route(
            "/api/devices/parent-notes/ticks",
            post(handlers::parent_notes::ticks)
                .layer(DefaultBodyLimit::max(crate::parent_notes::BODY_LIMIT)),
        )
        // Design 167 §3: Følg's batches of fixes; the answer says whether the session is still on.
        .route(
            "/api/devices/follow",
            post(handlers::follow::batch).layer(DefaultBodyLimit::max(crate::follow::BODY_LIMIT)),
        )
        // Design 77 D16: the phone's held and blocked senders - who and when, never what.
        .route(
            "/api/devices/sms-held",
            post(crate::sms::held).layer(DefaultBodyLimit::max(crate::sms::HELD_BODY_LIMIT)),
        )
        .route(
            "/api/devices/music/library",
            get(handlers::music_api::library),
        )
        .route(
            "/api/devices/music/entries/{id}/items",
            get(handlers::music_api::listing),
        )
        .route(
            "/api/devices/music/covers/{hash}",
            get(handlers::music_api::cover),
        )
        .route(
            "/api/devices/music/files/{id}",
            get(handlers::music_api::file),
        )
        .route(
            "/api/devices/music/spotify/token",
            post(handlers::music_api::spotify_token),
        )
        .route(
            "/api/devices/music/storytel/token",
            post(handlers::music_api::storytel_token).layer(DefaultBodyLimit::max(
                handlers::music_api::STORYTEL_TOKEN_BODY_LIMIT,
            )),
        )
        // Design 87 §4.3: a logo the status report's answer asked for, raw `image/png`.
        .route(
            "/api/devices/app-logos/{hash}",
            post(crate::app_logos::upload)
                .layer(DefaultBodyLimit::max(crate::app_logos::MAX_BYTES)),
        )
        // Design 75 §3.4: the lock glance's weather and the card's nowcast line.
        .route(
            "/api/devices/weather",
            get(handlers::weather::forecast).layer(gzip_answers()),
        )
        .route(
            "/api/devices/weather/now",
            get(handlers::weather::now).layer(gzip_answers()),
        )
        // Design 72 §3: a calendar link's set, for a phone that has the link.
        .route(
            "/api/devices/calendar/feeds/{uid}",
            get(handlers::calendar::device_feed),
        )
        // Design 72b: the kid's own coming events, for the marked CalDAV calendar; the answer carries the parent's
        // edits back. Its sizes are checked in the handler (a 413 is said on the page).
        .route(
            "/api/devices/calendar/kid-events",
            post(crate::calendar_kid_events::post).layer(DefaultBodyLimit::max(
                crate::calendar_kid_events::BODY_LIMIT + 1,
            )),
        )
        // Design 108 §3.7: the phone's UnifiedPush registrations and its queue (the public push routes are
        // `unified_push::routes`, on the phone listener only).
        .route(
            "/api/devices/up/registrations",
            post(crate::unified_push::device::register).layer(DefaultBodyLimit::max(
                crate::unified_push::device::REGISTER_LIMIT,
            )),
        )
        .route(
            "/api/devices/up/registrations/{reg}",
            delete(crate::unified_push::device::unregister),
        )
        .route(
            "/api/devices/up/messages",
            post(crate::unified_push::device::messages).layer(DefaultBodyLimit::max(
                crate::unified_push::device::MESSAGES_LIMIT,
            )),
        )
        // Design 129 §5.2: the phone's hardware key - what the server holds, a challenge, the registration, a conflict.
        .route(
            "/api/devices/key",
            get(crate::device_key::routes::get_key)
                .post(crate::device_key::routes::post_key)
                .layer(DefaultBodyLimit::max(crate::device_key::routes::BODY_LIMIT)),
        )
        .route(
            "/api/devices/key/challenge",
            get(crate::device_key::routes::get_challenge),
        )
        .route(
            "/api/devices/key/conflict",
            post(crate::device_key::routes::post_conflict),
        )
        // The integrations' device routes (`integrations::Integration::device_routes`), behind the same token.
        .merge(state.integrations.device_routes())
        .layer(from_fn_with_state(
            state.clone(),
            security::require_device_token,
        ));

    Router::new()
        .merge(public_routes)
        .merge(authed_routes)
        // A phone never takes this server's time while its clock is off (`clock_skew::mark_answers`).
        .layer(axum::middleware::from_fn(crate::clock_skew::mark_answers))
        .layer(DefaultBodyLimit::max(limits::DEVICE_BODY_LIMIT))
        .layer(from_fn_with_state(state, limits::device_edge))
}

/// Gzip for the device answers that carry no secret (design 95 §3.3, step 95-T2): the catalog list, the DNS blocklist
/// and the weather - when the phone asks for it (OkHttp always does) and the answer is over 1 KiB. Never the policy (the
/// PIN hashes), the token answers, enroll, the command stream, images, audio or APKs: BREACH needs a secret in a
/// compressed answer, and these routes have none. The music library and listings and a calendar link's set gzip
/// themselves (`music_api::versioned_json`).
fn gzip_answers()
-> tower_http::compression::CompressionLayer<tower_http::compression::predicate::SizeAbove> {
    tower_http::compression::CompressionLayer::new()
        .compress_when(tower_http::compression::predicate::SizeAbove::new(1024))
}
