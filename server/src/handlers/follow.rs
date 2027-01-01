//! Design 167's routes (`crate::follow` has the model): the Locate page's Følg row - `POST /devices/{id}/follow`
//! (10, 30 or 60 min) and `POST /devices/{id}/follow/stop`, both back to the row (`#follow`) -, its poll
//! `GET /devices/{id}/follow.json?after=<row id>` (no-store), and the phone's batches, `POST /api/devices/follow`.

use axum::body::Bytes;
use axum::extract::{Path, Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Json, Redirect, Response};
use axum::{Extension, Form};
use chrono::{DateTime, Duration, Utc};
use serde_json::json;
use std::collections::HashMap;

use crate::AppState;
use crate::display_time::{Zone, parse_db_utc};
use crate::follow::{self, Session};
use crate::i18n::Lang;
use crate::models::{Device, DeviceLocation, LocationReport};
use crate::security::{self, AuthedDevice, CurrentAdmin};

/// Back to the row, never the top (the page's `#follow`).
fn back(id: i64) -> Response {
    Redirect::to(&format!("/devices/locate?device={id}#follow")).into_response()
}

fn server_error(lang: Lang, device_id: i64, err: sqlx::Error, what: &str) -> Response {
    tracing::error!(device_id, %err, "{what}");
    crate::i18n::error(
        lang,
        StatusCode::INTERNAL_SERVER_ERROR,
        "error.save_failed_log",
    )
}

/// The phone's newest fix: its time and whether it lies in `session`'s window.
pub(crate) async fn newest_fix(
    db: &sqlx::SqlitePool,
    device_id: i64,
    session: Option<&Session>,
) -> Result<Option<(DateTime<Utc>, bool)>, sqlx::Error> {
    let newest: Option<String> = sqlx::query_scalar(
        "SELECT captured_at FROM device_locations WHERE device_id = ? \
         ORDER BY captured_at DESC, id DESC LIMIT 1",
    )
    .bind(device_id)
    .fetch_optional(db)
    .await?;
    let window = session.and_then(Session::window);
    Ok(newest.and_then(|at| {
        let in_window = window
            .as_ref()
            .is_some_and(|(from, to)| at.as_str() >= from.as_str() && at.as_str() <= to.as_str());
        parse_db_utc(&at).map(|time| (time, in_window))
    }))
}

/// The Locate page's row: the newest session's state and words, and the newest fix row's id (the poll's `after`).
pub(crate) struct Row {
    pub view: follow::View,
    pub live: bool,
    pub newest_id: i64,
}

impl Row {
    /// The live row's value (no live region): the time left, or the state's own quiet line (waiting, searching).
    /// `static/locate.js` does the same with `follow.json`.
    pub fn value(&self) -> &str {
        if !self.view.orange && !self.view.line.is_empty() {
            &self.view.line
        } else {
            &self.view.left
        }
    }

    /// The orange line (`role="status"`: it speaks when something goes wrong), else empty.
    pub fn alert(&self) -> &str {
        if self.view.orange {
            &self.view.line
        } else {
            ""
        }
    }
}

pub(crate) async fn row(
    state: &AppState,
    device_id: i64,
    zone: &Zone,
    now: DateTime<Utc>,
) -> Result<Row, sqlx::Error> {
    let session = follow::newest(&state.db, device_id).await?;
    let fix = newest_fix(&state.db, device_id, session.as_ref()).await?;
    let st = follow::state(session.as_ref(), fix, now);
    let newest_id: i64 =
        sqlx::query_scalar("SELECT COALESCE(MAX(id), 0) FROM device_locations WHERE device_id = ?")
            .bind(device_id)
            .fetch_one(&state.db)
            .await?;
    Ok(Row {
        view: follow::view(st, session.as_ref(), fix.map(|f| f.0), zone, now),
        live: st.running(),
        newest_id,
    })
}

/// `POST /devices/{id}/follow` (full auth): `minutes` one of [follow::FOLLOW_MINUTES] (else 400). Refused (400) while
/// the phone can't answer - Off ("Location is off for this phone", Q1), not set up, access removed. A session already
/// live is left as it is (D12). A new one is logged, told to every parent at once (D13) and nudges the phone.
pub async fn start(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<HashMap<String, String>>,
) -> Response {
    let Some(minutes) = form
        .get("minutes")
        .and_then(|m| m.trim().parse::<i64>().ok())
        .filter(|m| follow::FOLLOW_MINUTES.contains(m))
    else {
        return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.follow_minutes");
    };
    let device = match sqlx::query_as::<_, Device>("SELECT * FROM devices WHERE id = ?")
        .bind(id)
        .fetch_optional(&state.db)
        .await
    {
        Ok(Some(device)) => device,
        Ok(None) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found");
        }
        Err(err) => return server_error(lang, id, err, "can't read the phone"),
    };
    let now = Utc::now();
    let mode = match crate::handlers::locate::location_mode(&state, id).await {
        Ok(mode) => mode,
        Err(err) => return server_error(lang, id, err, "can't read the location setting"),
    };
    if let Some(reason) = crate::handlers::locate::skip_reason(&state, &device, &mode, now) {
        let key = if mode == "off" {
            "error.follow_off"
        } else {
            reason
        };
        return crate::i18n::error(lang, StatusCode::BAD_REQUEST, key);
    }
    let session = match follow::start(&state.db, id, minutes, admin.id, now).await {
        Ok(follow::Started::New(session)) => session,
        Ok(follow::Started::Live) => return back(id),
        Err(err) => return server_error(lang, id, err, "can't start following the phone"),
    };
    security::record_security_event(
        &state.db,
        "location_follow_started",
        Some(&admin.username),
        None,
        Some(
            security::Detail::words(
                "security.detail.location_follow",
                &[
                    ("device", &id.to_string()),
                    ("minutes", &minutes.to_string()),
                ],
            )
            .with_facts(format!("device {id}")),
        ),
    )
    .await;
    let told = crate::parent_events::location_follow(
        id,
        &device.name,
        admin.name(),
        minutes,
        session.id,
        now,
    );
    crate::parent_events::raise_logged(&state, &told).await;
    let _ = state.command_notify.send(id);
    back(id)
}

/// `POST /devices/{id}/follow/stop` (full auth): ends the live session, whoever started it (D12); logged and the phone
/// nudged. Nothing live: back to the row all the same.
pub async fn stop(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
) -> Response {
    match follow::end_live(&state.db, id, "stopped", Some(admin.id), Utc::now()).await {
        Ok(true) => {
            security::record_security_event(
                &state.db,
                "location_follow_stopped",
                Some(&admin.username),
                None,
                Some(
                    security::Detail::words(
                        "security.detail.location_follow_stopped",
                        &[("device", &id.to_string())],
                    )
                    .with_facts(format!("device {id}")),
                ),
            )
            .await;
            let _ = state.command_notify.send(id);
            back(id)
        }
        Ok(false) => back(id),
        Err(err) => server_error(lang, id, err, "can't stop following the phone"),
    }
}

/// At most this many points in one poll (an hour at 15 s is 240).
const POINTS_MAX: i64 = 500;

/// `GET /devices/{id}/follow.json?after=<row id>` (no-store, the page's language): the newest session's `state`,
/// `line`, `orange`, `left` (every word the server's) and `points` - its window's `device_locations` rows with an id
/// above `after`, in insert order (a late queued fix is never skipped, M2), in `locations.json`'s point shape.
pub async fn follow_json(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Query(params): Query<HashMap<String, String>>,
) -> Response {
    let after = params
        .get("after")
        .and_then(|a| a.trim().parse::<i64>().ok())
        .unwrap_or(0);
    let zone = Zone::load(&state.db, lang).await;
    let now = Utc::now();
    let answer = async {
        let session = follow::newest(&state.db, id).await?;
        let fix = newest_fix(&state.db, id, session.as_ref()).await?;
        let st = follow::state(session.as_ref(), fix, now);
        let view = follow::view(st, session.as_ref(), fix.map(|f| f.0), &zone, now);
        let points = match session.as_ref().and_then(Session::window) {
            Some((from, to)) => {
                sqlx::query_as::<_, DeviceLocation>(
                    "SELECT * FROM device_locations WHERE device_id = ? AND id > ? \
                     AND captured_at >= ? AND captured_at <= ? ORDER BY id ASC LIMIT ?",
                )
                .bind(id)
                .bind(after)
                .bind(from)
                .bind(to)
                .bind(POINTS_MAX)
                .fetch_all(&state.db)
                .await?
            }
            None => Vec::new(),
        };
        Ok::<_, sqlx::Error>(json!({
            "state": view.state,
            "line": view.line,
            "orange": view.orange,
            "left": view.left,
            "points": points,
        }))
    };
    match answer.await {
        Ok(body) => Json(body).into_response(),
        Err(err) => {
            tracing::error!(device_id = id, %err, "can't read the follow state");
            crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.read_phone")
        }
    }
}

/// A batch (§3): the session, 0-[follow::MAX_FIXES] fixes in the status report's shape, and `searching` while the
/// phone has none.
#[derive(serde::Deserialize)]
struct Batch {
    session: i64,
    #[serde(default)]
    fixes: Vec<LocationReport>,
    #[serde(default)]
    searching: bool,
}

fn over(status: StatusCode) -> Response {
    (status, Json(json!({ "state": "over" }))).into_response()
}

/// `POST /api/devices/follow` (bearer, at most [follow::BODY_LIMIT]): the phone's batch for one of its sessions. Its
/// fixes captured inside the session's window are stored through `zones::intake` (Off stores none, each fix once, the
/// zones judged as usual) for [follow::LATE_HOURS] after the end. Answers 200 `{"state":"on","until_ms"}` while live
/// (the phone seen), 200 `{"state":"over"}` after, 404 `{"state":"over"}` for another phone's or an unknown session,
/// 400 for a body that doesn't read.
pub async fn batch(
    State(state): State<AppState>,
    Extension(AuthedDevice(device)): Extension<AuthedDevice>,
    body: Bytes,
) -> Response {
    let Ok(batch) = serde_json::from_slice::<Batch>(&body) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    if batch.fixes.len() > follow::MAX_FIXES {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let session = match follow::of_device(&state.db, device.id, batch.session).await {
        Ok(Some(session)) => session,
        Ok(None) => return over(StatusCode::NOT_FOUND),
        Err(err) => {
            tracing::error!(device_id = device.id, %err, "can't read the follow session");
            return StatusCode::INTERNAL_SERVER_ERROR.into_response();
        }
    };
    let now = Utc::now();
    let (Some(end), Some((from, to))) = (session.end(), session.window()) else {
        return over(StatusCode::OK);
    };
    if now > end + Duration::hours(follow::LATE_HOURS) {
        return over(StatusCode::OK);
    }
    let (fixes, refused, _) = crate::zones::report_fixes(&batch.fixes, None, now);
    crate::zones::count_refused(&state.db, device.id, refused).await;
    let kept: Vec<(&LocationReport, String)> = fixes
        .into_iter()
        .filter(|(_, at)| at.as_str() >= from.as_str() && at.as_str() <= to.as_str())
        .collect();
    crate::zones::intake(&state, device.id, &kept, None).await;
    if !session.live(now) {
        return over(StatusCode::OK);
    }
    if let Err(err) = follow::mark_seen(&state.db, session.id, batch.searching, now).await {
        tracing::error!(device_id = device.id, %err, "can't mark the follow batch");
    }
    let until_ms = session.until().map_or(0, |u| u.timestamp_millis());
    Json(json!({ "state": "on", "until_ms": until_ms })).into_response()
}
