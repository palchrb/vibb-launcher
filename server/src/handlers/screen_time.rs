//! Design 161: the screen time history's routes - the phone's `POST /api/devices/screen-time` ([days], §5) and Device ›
//! Time's "Child sees screen time" switch ([kid_switch], §7.2). The checks and the card are `crate::screen_time`.

use axum::extract::{Path, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Redirect, Response};
use axum::{Extension, Form, Json};
use serde_json::{Value, json};

use crate::AppState;
use crate::i18n::Lang;
use crate::security::AuthedDevice;

/// `POST /api/devices/screen-time` (§5): `{"days": [ScreenDay, ...]}`, 1 to `MAX_DAYS` days, at most `BODY_LIMIT`
/// bytes (a 413 above, the route's layer). 200 with one answer per posted day in its order, stored or refused (D12:
/// the phone marks either sent); 400 only for a body that isn't JSON or has no `days` array of 1-8 days; 500 when the
/// store fails (the phone keeps them for the next sync).
pub async fn days(
    State(state): State<AppState>,
    Extension(AuthedDevice(device)): Extension<AuthedDevice>,
    body: axum::body::Bytes,
) -> Response {
    let Ok(body) = serde_json::from_slice::<Value>(&body) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let Some(days) = body
        .get("days")
        .and_then(Value::as_array)
        .filter(|days| (1..=crate::screen_time::MAX_DAYS).contains(&days.len()))
    else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let today = crate::screen_time::server_today(&state.db).await;
    match crate::screen_time::intake(&state.db, device.id, days, today).await {
        Ok(answers) => {
            // D19: Sunday's row may be what the Monday report waits for.
            state.screen_week.notify_one();
            Json(json!({ "days": answers })).into_response()
        }
        Err(err) => {
            tracing::error!(device_id = device.id, %err, "can't store the phone's screen time");
            StatusCode::INTERNAL_SERVER_ERROR.into_response()
        }
    }
}

/// Device › Time › Ukesrapport's switch (§7.2, `device_policy.screen_time_kid`, migration 0194): the kid's Skjermtid
/// row, page and Monday notice. Auto-saves; answered at its group (never the top), the phone nudged.
pub async fn kid_switch(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Form(form): Form<std::collections::HashMap<String, String>>,
) -> Response {
    let result = sqlx::query(
        "UPDATE device_policy SET screen_time_kid = ?, updated_at = datetime('now') WHERE device_id = ?",
    )
    .bind(form.get("screen_time_kid").is_some_and(|v| v == "on"))
    .bind(id)
    .execute(&state.db)
    .await;
    match result {
        Ok(r) if r.rows_affected() == 0 => {
            crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found")
        }
        Ok(_) => {
            let _ = state.command_notify.send(id);
            Redirect::to(&format!("/devices/{id}/time#weekly-report")).into_response()
        }
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't save the kid's screen time switch");
            crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.save_failed")
        }
    }
}
