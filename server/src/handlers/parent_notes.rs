//! Design 162's routes: the Husk! sheet's add and remove on the phone's page (§7.3), and the phone's `POST
//! /api/devices/parent-notes/ticks` (§5). The model, the caps and the sheet are `crate::parent_notes`. Neither PWA route
//! is a setting or a security matter (D23: both in `settings_log::NOT_SAVES`); none makes an inbox event or a push.
//! Every answer lands on the open sheet (`?open=notes`), never the top of the page: an add on its form's group
//! (`#notes-add`, where a refusal's line is), a remove on the sheet (`#notes-sheet`).

use axum::Extension;
use axum::Json;
use axum::body::Bytes;
use axum::extract::{Path, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Redirect, Response};
use chrono::{Duration, Utc};
use serde_json::{Value, json};

use crate::AppState;
use crate::i18n::Lang;
use crate::parent_notes::{self, NewNote};
use crate::security::AuthedDevice;

/// An add's answer: back to the open sheet's form (`#notes-add`, the form's group); a refusal's code (and the phone it
/// names) in the address (§7.4), its line drawn in the form above Legg til (gate 162 F2).
fn back(id: i64, refusal: Option<(&str, i64)>) -> Response {
    let done = refusal
        .map(|(code, phone)| format!("done={code}&phone={phone}&"))
        .unwrap_or_default();
    Redirect::to(&format!("/devices/{id}?{done}open=notes#notes-add")).into_response()
}

/// A remove's answer: back to the open sheet (its lists).
fn back_to_sheet(id: i64) -> Response {
    Redirect::to(&format!("/devices/{id}?open=notes#notes-sheet")).into_response()
}

fn server_error(lang: Lang, err: impl std::fmt::Display, what: &str) -> Response {
    tracing::error!(%err, "{what}");
    crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.save_failed")
}

/// `POST /devices/{id}/notes` (§7.3): `text`, `when` (`today`, `tomorrow` or `weekly`), `days` (1-7, repeated, for
/// `weekly`), `also` (another phone's id, repeated). The text cleaned (D3), the date from `when` and the phone's today
/// (D5), the targets this phone and each `also` that is another enrolled phone; the caps per target (D4) and the inserts
/// in one transaction - one target over a cap refuses the whole add, nothing stored. Each target nudged.
pub async fn add(
    State(state): State<AppState>,
    Path(id): Path<i64>,
    lang: Lang,
    body: Bytes,
) -> Response {
    match sqlx::query_scalar::<_, i64>("SELECT id FROM devices WHERE id = ?")
        .bind(id)
        .fetch_optional(&state.db)
        .await
    {
        Ok(Some(_)) => {}
        Ok(None) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found");
        }
        Err(err) => return server_error(lang, err, "can't read a phone"),
    }
    let mut text = String::new();
    let mut when = String::new();
    let mut days = 0i64;
    let mut also: Vec<i64> = Vec::new();
    for (key, value) in form_urlencoded::parse(&body) {
        match &*key {
            "text" => text = value.into_owned(),
            "when" => when = value.into_owned(),
            "days" => {
                if let Some(day) = value.parse::<u32>().ok().filter(|d| (1..=7).contains(d)) {
                    days |= 1 << (day - 1);
                }
            }
            "also" => {
                if let Ok(phone) = value.parse::<i64>() {
                    also.push(phone);
                }
            }
            _ => {}
        }
    }
    let text = crate::calendar::clean(&text, parent_notes::TEXT_MAX);
    if text.is_empty() {
        return back(id, Some(("notes_empty", id)));
    }
    let now = Utc::now();
    let today = match crate::time_answers::phone_today(&state.db, id, now).await {
        Ok(today) => today,
        Err(err) => return server_error(lang, err, "can't read the phone's day"),
    };
    let new = match when.as_str() {
        "today" => NewNote::On(today),
        "tomorrow" => NewNote::On(today + Duration::days(1)),
        "weekly" if days == 0 => return back(id, Some(("notes_days", id))),
        "weekly" => NewNote::Weekly(days),
        _ => return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.out_of_date"),
    };
    // The other phones that are still enrolled: one gone since the page was drawn is left out.
    let mut targets = vec![id];
    if !also.is_empty() {
        let enrolled: Vec<i64> = match sqlx::query_scalar(
            "SELECT id FROM devices WHERE enrolled_at IS NOT NULL AND id != ? ORDER BY id",
        )
        .bind(id)
        .fetch_all(&state.db)
        .await
        {
            Ok(enrolled) => enrolled,
            Err(err) => return server_error(lang, err, "can't read the phones"),
        };
        targets.extend(enrolled.into_iter().filter(|p| also.contains(p)));
    }
    // Each target's own today counts its 30 (a phone abroad may be a day apart); the date is this phone's (D5).
    let mut todays = Vec::with_capacity(targets.len());
    for target in &targets {
        match crate::time_answers::phone_today(&state.db, *target, now).await {
            Ok(day) => todays.push(day),
            Err(err) => return server_error(lang, err, "can't read a phone's day"),
        }
    }
    let stored: Result<Option<(&'static str, i64)>, sqlx::Error> = async {
        let mut tx = state.db.begin_with("BEGIN IMMEDIATE").await?;
        for (target, target_today) in targets.iter().zip(&todays) {
            let notes = sqlx::query_as::<_, parent_notes::Note>(
                "SELECT id, text, day, weekdays FROM parent_notes WHERE device_id = ?",
            )
            .bind(target)
            .fetch_all(&mut *tx)
            .await?;
            if let Some(refusal) = parent_notes::cap_check(&notes, new, *target_today) {
                return Ok(Some((refusal.code(), *target)));
            }
            let (day, weekdays) = match new {
                NewNote::On(date) => (Some(date.format("%Y-%m-%d").to_string()), 0),
                NewNote::Weekly(days) => (None, days),
            };
            sqlx::query(
                "INSERT INTO parent_notes (device_id, text, day, weekdays) VALUES (?, ?, ?, ?)",
            )
            .bind(target)
            .bind(&text)
            .bind(day)
            .bind(weekdays)
            .execute(&mut *tx)
            .await?;
        }
        tx.commit().await?;
        Ok(None)
    }
    .await;
    match stored {
        Ok(Some(refusal)) => back(id, Some(refusal)),
        Ok(None) => {
            for target in &targets {
                let _ = state.command_notify.send(*target);
            }
            tracing::info!(
                device_id = id,
                phones = targets.len(),
                "a parent note added"
            );
            back(id, None)
        }
        Err(err) => server_error(lang, err, "can't store a parent note"),
    }
}

/// `POST /devices/{id}/notes/{note}/remove` (§7.3, D12): deletes this phone's note and its ticks (cascade), the phone
/// nudged; another phone's note is a 404, a note already gone lands on the sheet as a remove does.
pub async fn remove(
    State(state): State<AppState>,
    Path((id, note)): Path<(i64, i64)>,
    lang: Lang,
) -> Response {
    match sqlx::query("DELETE FROM parent_notes WHERE id = ? AND device_id = ?")
        .bind(note)
        .bind(id)
        .execute(&state.db)
        .await
    {
        // Nothing deleted: another phone's note is a 404 (§7.3); a note already gone (a second tap on ×, another
        // parent, the retention pass) is what the parent wanted - back on the open sheet, no nudge (code QA M1).
        Ok(done) if done.rows_affected() == 0 => {
            match sqlx::query_scalar::<_, i64>("SELECT 1 FROM parent_notes WHERE id = ?")
                .bind(note)
                .fetch_optional(&state.db)
                .await
            {
                Ok(Some(_)) => {
                    crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.no_such_note")
                }
                Ok(None) => back_to_sheet(id),
                Err(err) => server_error(lang, err, "can't read a parent note"),
            }
        }
        Ok(_) => {
            let _ = state.command_notify.send(id);
            back_to_sheet(id)
        }
        Err(err) => server_error(lang, err, "can't remove a parent note"),
    }
}

/// `POST /api/devices/parent-notes/ticks` (§5): `{"ticks": [...]}`, 1 to `TICKS_MAX` ticks, at most `BODY_LIMIT`
/// bytes (a 413 above, the route's layer). 200 with one answer per posted tick in its order, stored or refused (D10:
/// the phone marks either sent); 400 only for a body that isn't JSON or has no `ticks` array of 1-20; 500 when the store
/// fails (the phone keeps them). "Today" is the phone's (D5). Never an inbox event, a push or a nudge.
pub async fn ticks(
    State(state): State<AppState>,
    Extension(AuthedDevice(device)): Extension<AuthedDevice>,
    body: Bytes,
) -> Response {
    let Ok(body) = serde_json::from_slice::<Value>(&body) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let Some(ticks) = body
        .get("ticks")
        .and_then(Value::as_array)
        .filter(|ticks| (1..=parent_notes::TICKS_MAX).contains(&ticks.len()))
    else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let stored = async {
        let today = crate::time_answers::phone_today(&state.db, device.id, Utc::now()).await?;
        parent_notes::intake(&state.db, device.id, ticks, today).await
    }
    .await;
    match stored {
        Ok(answers) => Json(json!({ "ticks": answers })).into_response(),
        Err(err) => {
            tracing::error!(device_id = device.id, %err, "can't store the parent notes' ticks");
            StatusCode::INTERNAL_SERVER_ERROR.into_response()
        }
    }
}
