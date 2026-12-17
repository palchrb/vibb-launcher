//! Design 161: the screen time history's routes - the phone's `POST /api/devices/screen-time` ([days], §5) and the
//! "Show on the phone" switch ([kid_switch], §7.2). The checks and the card are `crate::screen_time`.
//!
//! Design 163: Device › Screen Time (`GET /devices/{id}/screen-time`, [view_page], `device_screen_time.html`) - how
//! much, and what the child sees: Today (one number, D3), Week (161's card), Daily Limit (the Own limit switch and the
//! 7 limits, posted to `/schedules/device/{id}`), App groups and For the Child. When the phone locks is Lock Times
//! (`/devices/{id}/time`, `handlers::schedules`).

use std::collections::{BTreeMap, HashMap};

use askama::Template;
use axum::extract::{Path, Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Redirect, Response};
use axum::{Extension, Form, Json};
use chrono::Utc;
use serde_json::{Value, json};

use crate::AppState;
use crate::display_time::Zone;
use crate::handlers::device_pages::Note;
use crate::handlers::schedules::{
    BudgetInput, GroupRow, RefusedBudget, budget_entered, budget_inputs, budget_summary,
    group_rows, read_failed_in, render,
};
use crate::i18n::{Lang, Words, t, t_params};
use crate::models::{Device, DevicePolicy, DeviceStatus};
use crate::security::AuthedDevice;
use crate::time_rules;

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

/// Screen Time › For the Child's "Show on the phone" (§7.2, `device_policy.screen_time_kid`, migration 0194; design 163
/// D9): the kid's Skjermtid row, page and Monday notice. Auto-saves; answered at its group (never the top), the phone
/// nudged.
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
            Redirect::to(&format!("/devices/{id}/screen-time#for-child")).into_response()
        }
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't save the kid's screen time switch");
            crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.save_failed")
        }
    }
}

#[derive(Template)]
#[template(path = "device_screen_time.html")]
struct ScreenTimeTemplate {
    lang: Lang,
    /// The phone's small picture on the band (design 84, `band::phone`).
    who: crate::handlers::devices::BandAvatar,
    title: String,
    device: Device,
    /// Above the first group: the screen-time record unreadable, storage full.
    warnings: Vec<Note>,
    /// Design 163 D3: Today's one row - its label ("Left" or "Used"), its value, and "Includes 30 min extra" under
    /// "Left"; `None` without a count for today (the group is absent).
    today: Option<(&'static str, String, Option<String>)>,
    /// The last report's age and exact time, for Today's footer - only once it is old.
    reported: Option<(String, String)>,
    /// Design 161 §7.1: the Week card; `None` for a phone not set up ("No data yet").
    card: Option<crate::screen_time::Card>,
    /// Design 114's lines (the usage access step's at `#screen-week`, design 163 D7).
    setup_warnings: crate::setup_status::Warnings,
    /// The Own limit switch (`custom_schedule_enabled`): on, the 7 day rows; off, everyone's.
    own_limit: bool,
    /// Everyone's daily limit as the off row's value, `None` when it doesn't read.
    everyone_limit: Option<String>,
    budget: Vec<BudgetInput>,
    budget_corrupt: bool,
    budget_saved: bool,
    /// Design 139 §5.3: App groups - a row per group to its editor.
    groups: Vec<GroupRow>,
    /// A group's row says "Can't count": its (i) says how to fix it.
    groups_cant_count: bool,
    /// The flash after a group's delete, or a group gone in another tab.
    group_notice: Option<&'static str>,
    /// For the Child's "Show on the phone" (`device_policy.screen_time_kid`).
    screen_time_kid: bool,
}
crate::i18n::words!(ScreenTimeTemplate);

/// GET `/devices/{id}/screen-time`: Device › Screen Time (design 163 §3.3).
pub async fn view_page(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    render_page(&state, id, &query, None, lang).await
}

/// The page; `entered` is a refused own-limits save (its page again, 400, as typed).
pub(crate) async fn render_page(
    state: &AppState,
    id: i64,
    query: &HashMap<String, String>,
    entered: Option<RefusedBudget<'_>>,
    lang: Lang,
) -> Response {
    let device = match sqlx::query_as::<_, Device>("SELECT * FROM devices WHERE id = ?")
        .bind(id)
        .fetch_optional(&state.db)
        .await
    {
        Ok(Some(device)) => device,
        Ok(None) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found");
        }
        Err(err) => return read_failed_in(lang, err, "the device"),
    };
    let policy =
        match sqlx::query_as::<_, DevicePolicy>("SELECT * FROM device_policy WHERE device_id = ?")
            .bind(id)
            .fetch_optional(&state.db)
            .await
        {
            Ok(Some(policy)) => policy,
            Ok(None) => {
                return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found");
            }
            Err(err) => return read_failed_in(lang, err, "the device's settings"),
        };
    let latest = match sqlx::query_as::<_, DeviceStatus>(
        "SELECT * FROM device_status WHERE device_id = ? ORDER BY reported_at DESC, id DESC LIMIT 1",
    )
    .bind(id)
    .fetch_optional(&state.db)
    .await
    {
        Ok(latest) => latest,
        Err(err) => return read_failed_in(lang, err, "the last report"),
    };
    let everyone_limit: Option<String> = match sqlx::query_scalar::<_, String>(
        "SELECT daily_budget_json FROM global_schedule WHERE id = 1",
    )
    .fetch_optional(&state.db)
    .await
    {
        Ok(json) => {
            time_rules::parse_budget(json.as_deref().unwrap_or(time_rules::UNLIMITED_BUDGET_JSON))
                .ok()
                .map(|b| budget_summary(lang, &b))
        }
        Err(err) => return read_failed_in(lang, err, "the global screen time"),
    };
    let zone = Zone::load(&state.db, lang).await;
    let now = Utc::now();
    let groups = match crate::app_groups::of_device(&state.db, id).await {
        Ok(rows) => group_rows(lang, &rows, latest.as_ref(), zone.today(now)),
        Err(err) => return read_failed_in(lang, err, "the app groups"),
    };
    let setup_warnings = crate::setup_status::page_warnings(
        lang,
        &policy,
        latest.as_ref(),
        &state.integrations.setup(state, id).await,
        "screen-time",
    );
    // Design 163 D13: a read error is the page's 500, as every other read here.
    let card = match device.enrolled_at.as_deref() {
        Some(enrolled) => {
            match week_card(
                state,
                lang,
                id,
                &zone,
                now,
                query,
                latest.as_ref(),
                enrolled,
            )
            .await
            {
                Ok(card) => Some(card),
                Err(err) => return read_failed_in(lang, err, "the phone's screen time"),
            }
        }
        None => None,
    };

    let report = latest.as_ref().and_then(|s| {
        crate::handlers::devices::time_report(
            &s.reported_at,
            &s.lock_reason,
            s.time_state_json.as_deref(),
        )
    });
    // Design 163 D3: one number - what is left while a limit is set, what is used when there is none. The daily
    // limit's count (the number the phone enforces), never 161's screen-on total.
    let today = report.as_ref().and_then(|(_, report)| {
        let screen = crate::time_state::screen_time(report, &zone, now)?;
        Some(match screen.budget {
            Some(budget) => (
                "device.screen_time.left",
                match (budget > screen.used, &screen.day) {
                    (true, None) => crate::display_time::duration(lang, budget - screen.used),
                    // Phone Setup's fallback zone: the phone's day, as "Used" says it (code QA L2).
                    (true, Some(day)) => t_params(
                        lang,
                        "devices.status.screen.on_day",
                        &[
                            (
                                "used",
                                &crate::display_time::duration(lang, budget - screen.used),
                            ),
                            ("day", day),
                        ],
                    ),
                    (false, None) => t(lang, "device.screen_time.used_up").to_string(),
                    (false, Some(day)) => {
                        t_params(lang, "device.summary.value.used_up_on_day", &[("day", day)])
                    }
                },
                report.extra_minutes.map(|m| {
                    t_params(
                        lang,
                        "device.time.includes_extra",
                        &[("extra", &crate::display_time::duration(lang, m))],
                    )
                }),
            ),
            None => ("device.screen_time.used", used_words(lang, &screen), None),
        })
    });
    let reported = today
        .as_ref()
        .and_then(|_| crate::handlers::schedules::old_report(&report, &zone, now));

    let mut warnings = Vec::new();
    if report.as_ref().is_some_and(|(_, r)| r.ledger_unreadable) {
        warnings.push(Note {
            warning: true,
            title: t(lang, "device.time.ledger_unreadable").to_string(),
            value: None,
            // The consequence is the news: under the title, not behind an ⓘ (design 113, QA M5).
            sub: Some(t(lang, "device.time.ledger_unreadable_sub").to_string()),
            detail: None,
            fix: None,
        });
    }
    // Storage full: one orange line, what it means and the fix behind its (i).
    if report.as_ref().is_some_and(|(_, r)| r.storage_full) {
        warnings.push(Note {
            warning: true,
            title: t(lang, "device.attention.storage_full").to_string(),
            value: None,
            sub: None,
            detail: Some(t(lang, "device.time.storage_full_info").to_string()),
            fix: None,
        });
    }

    let refused = entered.is_some();
    render(
        ScreenTimeTemplate {
            lang,
            who: crate::handlers::devices::BandAvatar::of(&device),
            title: format!("{} · {}", t(lang, "device.page.screen_time"), device.name),
            warnings,
            today,
            reported,
            card,
            setup_warnings,
            // A refused limits save keeps the rows open, as typed.
            own_limit: policy.custom_schedule_enabled || refused,
            everyone_limit,
            budget_corrupt: time_rules::parse_budget(&policy.daily_budget_json).is_err(),
            budget: match &entered {
                Some((fields, error)) => budget_entered(lang, fields, error),
                None => budget_inputs(lang, &policy.daily_budget_json),
            },
            budget_saved: !refused && query.get("saved").map(String::as_str) == Some("budget"),
            groups_cant_count: groups.iter().any(|g| g.alarm),
            groups,
            group_notice: match query.get("notice").map(String::as_str) {
                Some("group_deleted") => Some(t(lang, "device.groups.deleted")),
                Some("group_gone") => Some(t(lang, "device.groups.gone")),
                _ => None,
            },
            screen_time_kid: policy.screen_time_kid,
            device,
        },
        if refused {
            StatusCode::BAD_REQUEST
        } else {
            StatusCode::OK
        },
    )
}

/// What is used today without a limit (design 163 D3, D5): "40 min", "40 min on 13 Oct" in Phone Setup's fallback
/// zone (the phone's day, `ScreenTime::day`).
pub(crate) fn used_words(lang: Lang, screen: &crate::time_state::ScreenTime) -> String {
    let used = crate::display_time::duration(lang, screen.used);
    match &screen.day {
        Some(day) => t_params(
            lang,
            "devices.status.screen.on_day",
            &[("used", &used), ("day", day)],
        ),
        None => used,
    }
}

/// Design 161 §7.1: the Week card for the week `?st_week=` (else this one) and the day `?st_day=`; its links stay on
/// this page (design 163 §3.3).
#[allow(clippy::too_many_arguments)]
async fn week_card(
    state: &AppState,
    lang: Lang,
    id: i64,
    zone: &Zone,
    now: chrono::DateTime<Utc>,
    query: &HashMap<String, String>,
    latest: Option<&DeviceStatus>,
    enrolled: &str,
) -> Result<crate::screen_time::Card, sqlx::Error> {
    let own_names: BTreeMap<String, String> = crate::app_display::device_rows(&state.db, id)
        .await?
        .into_iter()
        .filter_map(|(package, values)| values.label.map(|label| (package, label)))
        .collect();
    let logos = crate::app_logos::phone_logos(state, id).await?;
    crate::screen_time::card(
        &state.db,
        crate::screen_time::CardInputs {
            device_id: id,
            lang,
            zone,
            today: zone.today(now),
            st_week: query.get("st_week").map(String::as_str),
            st_day: query.get("st_day").map(String::as_str),
            screen_today: latest.and_then(|s| s.screen_today_json.as_deref()),
            screen_today_fresh: latest
                .and_then(|s| crate::display_time::parse_db_utc(&s.reported_at))
                .is_some_and(|at| {
                    now - at <= chrono::Duration::hours(crate::screen_time::TODAY_FRESH_HOURS)
                }),
            enrolled: crate::display_time::parse_db_utc(enrolled)
                .map(|at| zone.local(at).date_naive()),
            own_names: &own_names,
            logos: &logos,
        },
    )
    .await
}
