//! A parent pausing a time rule for a while ("Skole paused for 30 min") or adding screen time for
//! today ("+30 min") (handy step 6). Recorded in `time_lifts` and the security log, delivered in
//! `PolicyResponse.time_policy.lifts` after a nudge; the phone expires a rule pause by itself. A
//! rule pause can be ended early ("End now"); added screen time can't be taken back once the
//! phone has counted it.
//!
//! The forms live on the summary's Quick actions (step 10; End now there too since Now went, the
//! user 2026-10-20; Device › Time Rules had them too until 2026-11-01, the user: "det er bare
//! duplicat"). They return to the summary's `#quick` with a `done` code for its flash, whatever
//! `back` says (an older Time tab's `back=time` too). A second tap on a pause that is already
//! over, or a pause of a rule deleted or switched off in another tab, lands back there with
//! nothing written and says why.

use std::collections::HashMap;

use axum::extract::{Path, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Redirect, Response};
use axum::{Extension, Form};
use chrono::{DateTime, Utc};

use crate::AppState;
use crate::display_time::{Zone, parse_db_utc};
use crate::i18n::{Lang, t, t_params};
use crate::models::DeviceStatus;
use crate::security::{self, CurrentAdmin};
use crate::time_rules::{self, BUDGET_LIFT_DELIVERY_HOURS, TimeLiftRow};

fn server_error(lang: Lang, err: impl std::fmt::Display, what: &str) -> Response {
    tracing::error!(%err, "{what}");
    crate::i18n::error(
        lang,
        StatusCode::INTERNAL_SERVER_ERROR,
        "error.save_failed_log",
    )
}

/// Where a lift form returns (§5.1): the summary's group for it ([summary_group]), with `done` for
/// its flash. Since Device › Time Rules lost Extra Time Today, Pause a Rule and Recent
/// (2026-11-01) every form is the summary's; an older Time tab's `back=time` lands there too.
fn back_to(id: i64, group: &str, done: &str) -> Response {
    Redirect::to(&format!(
        "/devices/{id}?done={done}#{}",
        summary_group(group)
    ))
    .into_response()
}

/// The summary's group for one of Device › Time's: the tiles, Pause a rule… and the lifts with End
/// now are all Quick actions (design 48's Now went, the user 2026-10-20).
pub(crate) fn summary_group(_time_group: &str) -> &'static str {
    "quick"
}

/// Form: `target` ("rule" or "budget"), `rule` ("all" or a rule id - only for "rule"), `minutes`
/// (15/30/60/120 for a rule, 15/30/60 for screen time), `back` (ignored since 2026-11-01). The
/// rule must be one the phone can pause (design 123 §3.3, `lock_now::pausable`); a refusal of a rule
/// the phone has names it (`&rule=`).
pub async fn create_lift(
    State(state): State<AppState>,
    Path(id): Path<i64>,
    lang: Lang,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<HashMap<String, String>>,
) -> Response {
    match sqlx::query_scalar::<_, i64>("SELECT device_id FROM device_policy WHERE device_id = ?")
        .bind(id)
        .fetch_optional(&state.db)
        .await
    {
        Ok(Some(_)) => {}
        Ok(None) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found");
        }
        Err(err) => return server_error(lang, err, "failed to read a device"),
    }

    // Design 139 §5.3: the Skjermtid sheet's Hva (`what`): `budget`, or `group-{gid}` - the same as `target=group` with
    // `group={gid}`.
    let (target, group) = match form.get("what").map(String::as_str) {
        Some(what) if what.starts_with("group-") => ("group", what.strip_prefix("group-")),
        Some("budget") => ("budget", None),
        _ => (
            form.get("target").map(String::as_str).unwrap_or(""),
            form.get("group").map(String::as_str),
        ),
    };
    let minutes = form
        .get("minutes")
        .and_then(|m| m.trim().parse::<i64>().ok())
        .unwrap_or(0);
    if target == "group" {
        let Some(group_id) = group.and_then(|g| g.trim().parse::<i64>().ok()) else {
            return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.unknown_lift");
        };
        return match record_group_lift(&state, lang, id, &admin, group_id, minutes).await {
            Ok(done) => back_to(id, "extra", done),
            Err(refused) => refused,
        };
    }
    let rule = form.get("rule").map(|r| r.trim()).unwrap_or("all");
    match record_lift(&state, lang, id, &admin, target, rule, minutes).await {
        // Design 123 §3.4: the flash names the rule refused.
        Ok("pause_not_in_force") => Redirect::to(&format!(
            "/devices/{id}?done=pause_not_in_force&rule={}#quick",
            rule.parse::<i64>()
                .map(|r| r.to_string())
                .unwrap_or_default()
        ))
        .into_response(),
        Ok(done) => back_to(id, if target == "rule" { "pause" } else { "extra" }, done),
        Err(refused) => refused,
    }
}

/// [create_lift]'s core, shared with design 93's Regler sheet (`rules_now`, "Sett på pause"):
/// checks the lift, writes its row, nudges the phone. `Ok` is the flash code (`pause`, `extra`,
/// `gone` for a rule deleted since the page loaded, or `pause_not_in_force` for a rule of the phone
/// that can't be paused now - switched off for it, or without days and not turned on -, both with
/// nothing written); `Err` is an error page. `rule`:
/// "all" (or empty) or a rule id, read only for a rule pause. Design 100 §14.4: one `BEGIN
/// IMMEDIATE` transaction (QA R2-L6: it reads the open request it may answer, as the answer card's
/// does), in which a lift that can unlock what locks answers the phone's open request for more time
/// `yes` (QA R2-M2: decided from the phone's fresh report, else from the request's own state); the
/// security line and the nudge after the commit.
#[allow(clippy::result_large_err)]
pub(crate) async fn record_lift(
    state: &AppState,
    lang: Lang,
    id: i64,
    admin: &crate::models::AdminUser,
    target: &str,
    rule: &str,
    minutes: i64,
) -> Result<&'static str, Response> {
    if !time_rules::valid_lift(target, minutes) {
        return Err(crate::i18n::error(
            lang,
            StatusCode::BAD_REQUEST,
            "error.unknown_lift",
        ));
    }

    let (rule_id, rule_name) = if target == "rule" {
        match rule {
            "all" | "" => (None, None),
            raw => {
                let Ok(rule_id) = raw.parse::<i64>() else {
                    return Err(crate::i18n::error(
                        lang,
                        StatusCode::BAD_REQUEST,
                        "error.unknown_rule",
                    ));
                };
                let scopes =
                    match crate::lock_now::rule_scopes(&state.db, id, chrono::Utc::now()).await {
                        Ok(scopes) => scopes,
                        Err(err) => {
                            return Err(server_error(lang, err, "failed to read time rules"));
                        }
                    };
                let Some(rule) = scopes.pausable.into_iter().find(|r| r.id == rule_id) else {
                    // Design 123 §3.4: deleted since the page loaded is `gone`; a rule the phone has that can't
                    // lock now (switched off for it, or without days and not turned on) is `pause_not_in_force`.
                    return Ok(if scopes.phone.iter().any(|r| r.id == rule_id) {
                        "pause_not_in_force"
                    } else {
                        "gone"
                    });
                };
                (Some(rule.id), Some(rule.name))
            }
        }
    } else {
        (None, None)
    };

    // What decides whether the lift answers an open request, read before the transaction.
    let now = chrono::Utc::now();
    let zone = Zone::load(&state.db, lang).await;
    let read = async {
        let device =
            sqlx::query_as::<_, crate::models::Device>("SELECT * FROM devices WHERE id = ?")
                .bind(id)
                .fetch_optional(&state.db)
                .await?;
        let fresh = match &device {
            Some(device) => crate::time_answers::fresh_report(state, device, &zone, now).await?,
            None => None,
        };
        let day_start = crate::time_answers::phone_day_start(&state.db, id, now).await?;
        Ok::<_, sqlx::Error>((fresh, day_start))
    };
    let (fresh, day_start) = match read.await {
        Ok(read) => read,
        Err(err) => {
            return Err(server_error(
                lang,
                err,
                "failed to read the phone's request",
            ));
        }
    };
    let written = async {
        let mut tx = state.db.begin_with("BEGIN IMMEDIATE").await?;
        let lift_id = insert_lift(
            &mut tx,
            id,
            target,
            rule_id,
            rule_name.as_deref(),
            minutes,
            &admin.username,
        )
        .await?;
        crate::time_answers::answer_with_lift(
            &mut tx,
            id,
            day_start,
            fresh.as_ref(),
            &zone,
            now,
            (lift_id, target, rule_id, minutes),
            admin,
        )
        .await?;
        tx.commit().await
    };
    if let Err(err) = written.await {
        return Err(server_error(lang, err, "failed to record a lift"));
    }
    lift_line(state, admin, id, target, rule_name.as_deref(), minutes).await;
    let _ = state.command_notify.send(id);
    Ok(if target == "rule" { "pause" } else { "extra" })
}

/// Design 139 D9: extra time for one of the phone's app groups - a `group` lift, delivered for
/// [BUDGET_LIFT_DELIVERY_HOURS] like screen time's and added once to the day the phone first sees it (a day set to 0
/// too, design 153 §3a). Design 153 D5: in the lift's transaction it answers that group's open request for more time
/// `yes` - never another group's or screen time's (`time_answers::answer_group_with_lift`). A group of another phone,
/// or one gone, is a 404.
#[allow(clippy::result_large_err)]
async fn record_group_lift(
    state: &AppState,
    lang: Lang,
    id: i64,
    admin: &crate::models::AdminUser,
    group_id: i64,
    minutes: i64,
) -> Result<&'static str, Response> {
    if !time_rules::valid_lift("group", minutes) {
        return Err(crate::i18n::error(
            lang,
            StatusCode::BAD_REQUEST,
            "error.unknown_lift",
        ));
    }
    let day_start =
        match crate::time_answers::phone_day_start(&state.db, id, chrono::Utc::now()).await {
            Ok(day_start) => day_start,
            Err(err) => {
                return Err(server_error(
                    lang,
                    err,
                    "failed to read the phone's request",
                ));
            }
        };
    // Code QA L4: the group's read and the lift's row in one transaction - a group deleted in between is the 404 below,
    // never a lift of a group that is gone.
    let written = async {
        let mut tx = state.db.begin_with("BEGIN IMMEDIATE").await?;
        let Some((lift_id, name)) =
            insert_group_lift(&mut tx, id, group_id, minutes, &admin.username).await?
        else {
            return Ok(None);
        };
        crate::time_answers::answer_group_with_lift(
            &mut tx,
            id,
            day_start,
            group_id,
            (lift_id, minutes),
            admin,
        )
        .await?;
        tx.commit().await?;
        Ok::<_, sqlx::Error>(Some(name))
    };
    let group_name = match written.await {
        Ok(Some(name)) => name,
        Ok(None) => {
            return Err(crate::i18n::error(
                lang,
                StatusCode::NOT_FOUND,
                "error.group_not_found",
            ));
        }
        Err(err) => return Err(server_error(lang, err, "failed to record a group lift")),
    };
    lift_line(state, admin, id, "group", Some(&group_name), minutes).await;
    let _ = state.command_notify.send(id);
    Ok("extra")
}

/// Design 153 §5.3: a `group` lift's row for the phone's group `group_id`, in the caller's transaction - the group's
/// read and the insert together: `(the lift's id, the group's name)`, `None` (nothing written) for a group of another
/// phone or one gone. Quick actions' group lift and the answer card's yes to a group request both write it.
pub(crate) async fn insert_group_lift(
    conn: &mut sqlx::SqliteConnection,
    id: i64,
    group_id: i64,
    minutes: i64,
    created_by: &str,
) -> Result<Option<(i64, String)>, sqlx::Error> {
    let name: Option<String> =
        sqlx::query_scalar("SELECT name FROM app_groups WHERE id = ? AND device_id = ?")
            .bind(group_id)
            .bind(id)
            .fetch_optional(&mut *conn)
            .await?;
    let Some(name) = name else {
        return Ok(None);
    };
    let lift_id: i64 = sqlx::query_scalar(
        "INSERT INTO time_lifts (device_id, target, minutes, expires_at, created_by, group_id, group_name) \
         VALUES (?, 'group', ?, datetime('now', ?), ?, ?, ?) RETURNING id",
    )
    .bind(id)
    .bind(minutes)
    .bind(format!("+{BUDGET_LIFT_DELIVERY_HOURS} hours"))
    .bind(created_by)
    .bind(group_id)
    .bind(&name)
    .fetch_one(&mut *conn)
    .await?;
    Ok(Some((lift_id, name)))
}

/// A parent's lift row (`target` "rule" with `rule_id` - `None`: every rule - or "budget"), in the
/// caller's transaction: a rule pause is sent while it runs, added screen time for
/// [BUDGET_LIFT_DELIVERY_HOURS]. Its id.
pub(crate) async fn insert_lift(
    conn: &mut sqlx::SqliteConnection,
    id: i64,
    target: &str,
    rule_id: Option<i64>,
    rule_name: Option<&str>,
    minutes: i64,
    created_by: &str,
) -> Result<i64, sqlx::Error> {
    let delivery = if target == "rule" {
        format!("+{minutes} minutes")
    } else {
        format!("+{BUDGET_LIFT_DELIVERY_HOURS} hours")
    };
    sqlx::query_scalar(
        "INSERT INTO time_lifts (device_id, target, rule_id, rule_name, minutes, expires_at, \
         created_by) VALUES (?, ?, ?, ?, ?, datetime('now', ?), ?) RETURNING id",
    )
    .bind(id)
    .bind(target)
    .bind(rule_id)
    .bind(rule_name)
    .bind(minutes)
    .bind(&delivery)
    .bind(created_by)
    .fetch_one(&mut *conn)
    .await
}

/// The security log's line for a parent's lift (after its commit): the rule paused, every rule, the
/// screen time added, or an app group's extra time (`target` "group", `rule_name` the group's name; design 153 §5.3).
pub(crate) async fn lift_line(
    state: &AppState,
    admin: &crate::models::AdminUser,
    id: i64,
    target: &str,
    rule_name: Option<&str>,
    minutes: i64,
) {
    let device = id.to_string();
    let detail = match (target, rule_name) {
        ("rule", Some(rule)) => security::Detail::words(
            "security.detail.lift.rule",
            &[("device", &device), ("minutes", &minutes.to_string())],
        )
        .rule("rule", rule),
        ("rule", None) => security::Detail::words(
            "security.detail.lift.all_rules",
            &[("device", &device), ("minutes", &minutes.to_string())],
        ),
        ("group", Some(group)) => security::Detail::words(
            "security.detail.lift.group",
            &[
                ("device", &device),
                ("minutes", &minutes.to_string()),
                ("group", group),
            ],
        ),
        _ => security::Detail::words(
            "security.detail.lift.budget",
            &[("device", &device), ("minutes", &minutes.to_string())],
        ),
    }
    .with_facts(format!("device {id}"));
    security::record_security_event(
        &state.db,
        "time_lift",
        Some(&admin.username),
        None,
        Some(detail),
    )
    .await;
}

/// "End now": an active rule pause stops being sent, and the phone drops it on its next sync. A
/// pause that is already over (a second tap, another tab) changes nothing and lands back; a lift
/// this phone never had is a 404.
pub async fn end_lift(
    State(state): State<AppState>,
    Path((id, lift_id)): Path<(i64, i64)>,
    lang: Lang,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
) -> Response {
    match sqlx::query(
        "UPDATE time_lifts SET ended_early_at = datetime('now') WHERE id = ? AND device_id = ? \
         AND target = 'rule' AND ended_early_at IS NULL AND expires_at > datetime('now')",
    )
    .bind(lift_id)
    .bind(id)
    .execute(&state.db)
    .await
    {
        Ok(done) if done.rows_affected() == 0 => {
            match sqlx::query_scalar::<_, i64>(
                "SELECT id FROM time_lifts WHERE id = ? AND device_id = ? AND target = 'rule'",
            )
            .bind(lift_id)
            .bind(id)
            .fetch_optional(&state.db)
            .await
            {
                Ok(Some(_)) => back_to(id, "lifts", "over"),
                Ok(None) => crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.no_such_pause"),
                Err(err) => server_error(lang, err, "failed to read a lift"),
            }
        }
        Ok(_) => {
            security::record_security_event(
                &state.db,
                "time_lift_ended",
                Some(&admin.username),
                None,
                Some(
                    security::Detail::words(
                        "security.detail.lift_ended",
                        &[("device", &id.to_string()), ("lift", &lift_id.to_string())],
                    )
                    .with_facts(format!("device {id}")),
                ),
            )
            .await;
            let _ = state.command_notify.send(id);
            back_to(id, "lifts", "ended")
        }
        Err(err) => server_error(lang, err, "failed to end a lift"),
    }
}

/// A flash after a lift form (`?done=`): Device › Time's group it belongs to ([summary_group]
/// maps it on the summary), its key, and whether it is a refusal. `None` for an unknown code.
pub(crate) fn done_flash(code: &str) -> Option<(&'static str, &'static str, bool)> {
    Some(match code {
        "extra" => ("extra", "device.summary.flash.extra", false),
        "pause" => ("pause", "device.summary.flash.pause", false),
        "gone" => ("pause", "device.summary.flash.gone", true),
        // Design 123 §3.4: a rule the phone has that can't be paused (switched off, or without days and not on).
        "pause_not_in_force" => ("pause", "device.summary.flash.pause_not_in_force", true),
        "ended" => ("lifts", "device.summary.flash.ended", false),
        "over" => ("lifts", "device.summary.flash.over", false),
        // Design 100 §14.4: the answer card's answers - "Nei" (the kid sees it on the phone), and a stale card's three
        // reasons, nothing written.
        "answer_no_seen" => ("extra", "device.summary.flash.answer_no_seen", false),
        // Design 156: a login ask's yes.
        "login_opened" => ("extra", "device.summary.flash.login_opened", false),
        "answered_already" => ("extra", "device.summary.flash.answered_already", true),
        "asked_again" => ("extra", "device.summary.flash.asked_again", true),
        "request_gone" => ("extra", "device.summary.flash.request_gone", true),
        // Design 93's Regler sheet: a rule turned on now, and its refusals (the sheet reopens).
        "on" => ("pause", "device.summary.flash.on", false),
        "on_changed" => ("pause", "device.summary.flash.on_changed", false),
        "on_ended" => ("pause", "device.summary.flash.on_ended", false),
        "on_over" => ("pause", "device.summary.flash.on_over", false),
        "on_busy" => ("pause", "device.summary.flash.on_busy", true),
        "changed_elsewhere" => ("pause", "device.summary.flash.changed_elsewhere", true),
        "on_no_zone" => ("pause", "device.summary.flash.on_no_zone", true),
        "on_needs_rule" => ("pause", "device.summary.flash.on_needs_rule", true),
        "on_gone" => ("pause", "device.summary.flash.on_gone", true),
        "til_past" => ("pause", "device.summary.flash.til_past", true),
        "til_invalid" => ("pause", "device.summary.flash.til_invalid", true),
        "past_midnight" => ("pause", "device.summary.flash.past_midnight", true),
        "day_over" => ("pause", "device.summary.flash.day_over", true),
        _ => return None,
    })
}

/// Where a lift stands, typed (design 31 M5). A rule pause the server still sends follows the
/// phone's last `time_state.lifts_active` once that report is newer than the pause: the phone's
/// view wins - a reboot or late delivery can end a pause there before the server's expiry (QA
/// step 6 #8).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum LiftState {
    /// Sent, and the phone hasn't reported since.
    Waiting,
    /// The phone runs it, until the server's expiry.
    OnPhone,
    /// The phone reported after it and no longer runs it.
    EndedOnPhone,
    /// "End now" at this time.
    EndedEarly(DateTime<Utc>),
    /// Past its end.
    Over,
    /// Extra screen time, still offered to the phone.
    Sent,
    /// Extra screen time, no longer offered.
    Done,
}

impl LiftState {
    /// A running rule pause, from the phone's last report (`reported_at`, its `lifts_active`).
    pub(crate) fn of_running_pause(
        lift_id: i64,
        created_at: DateTime<Utc>,
        report: Option<(DateTime<Utc>, &[i64])>,
    ) -> LiftState {
        match report {
            Some((reported_at, active)) if reported_at >= created_at => {
                if active.contains(&lift_id) {
                    LiftState::OnPhone
                } else {
                    LiftState::EndedOnPhone
                }
            }
            _ => LiftState::Waiting,
        }
    }

    /// The row's value, in the Phone Setup zone and the reader's language: "Until 10:42", "Ended early 10:20".
    pub(crate) fn text(
        &self,
        expires_at: Option<DateTime<Utc>>,
        zone: &Zone,
        now: DateTime<Utc>,
    ) -> String {
        let lang = zone.lang();
        let at = |key, at: String| t_params(lang, key, &[("at", &at)]);
        match self {
            LiftState::Waiting => t(lang, "device.summary.lift_state.waiting").to_string(),
            LiftState::OnPhone => match expires_at {
                Some(end) => at("device.summary.lift_state.until", zone.until(end, now)),
                None => t(lang, "device.summary.lift_state.on_phone").to_string(),
            },
            LiftState::EndedOnPhone => {
                t(lang, "device.summary.lift_state.ended_on_phone").to_string()
            }
            LiftState::EndedEarly(when) => {
                at("device.summary.lift.ended_early", zone.when(*when, now))
            }
            LiftState::Over => match expires_at {
                Some(end) => at("device.summary.lift.ended", zone.when(end, now)),
                None => t(lang, "device.summary.lift.over").to_string(),
            },
            LiftState::Sent => t(lang, "device.summary.lift_state.sent").to_string(),
            LiftState::Done => t(lang, "device.summary.lift_state.done").to_string(),
        }
    }
}

/// One lift as the summary's Today lists it.
pub(crate) struct LiftView {
    pub id: i64,
    /// "Skole paused for 30 min", "All rules paused for 1 h", "+15 min screen time".
    pub what: String,
    /// When it was made, local ("10:12", "yesterday 21:40"), the exact time for `title=`, by whom.
    pub when: String,
    pub exact: String,
    pub by: String,
    pub status: String,
    /// A rule pause the server still sends: "End now".
    pub can_end: bool,
}

/// The summary's Today (qa-31-s10-code N3): the lifts made since the local midnight, and every
/// pause still running however many lifts came after it (at most 50), with their state (a DB
/// error is the caller's 500).
pub(crate) async fn today(
    db: &sqlx::SqlitePool,
    device_id: i64,
    latest: Option<&DeviceStatus>,
    zone: &Zone,
    now: DateTime<Utc>,
) -> Result<Vec<LiftView>, sqlx::Error> {
    #[derive(sqlx::FromRow)]
    struct LiftWithState {
        #[sqlx(flatten)]
        lift: TimeLiftRow,
        active: bool,
    }
    let since = zone.start_of_today(now);
    // `created_at` is `datetime('now')` text, so it compares as text.
    let lifts = sqlx::query_as::<_, LiftWithState>(
        "SELECT *, (ended_early_at IS NULL AND expires_at > datetime('now')) AS active \
         FROM time_lifts WHERE device_id = ? AND (created_at >= ? OR (target = 'rule' \
         AND ended_early_at IS NULL AND expires_at > datetime('now'))) \
         ORDER BY id DESC LIMIT 50",
    )
    .bind(device_id)
    .bind(since.format("%Y-%m-%d %H:%M:%S").to_string())
    .fetch_all(db)
    .await?;
    // Who made each lift, by display name (design 62 §6).
    let names = crate::parents::Names::load(db).await?;
    // What the phone last said it runs, and when.
    let reported: Option<(DateTime<Utc>, Vec<i64>)> = latest.and_then(|s| {
        let at = parse_db_utc(&s.reported_at)?;
        let state: serde_json::Value = serde_json::from_str(s.time_state_json.as_deref()?).ok()?;
        let active = state["lifts_active"]
            .as_array()
            .map(|ids| ids.iter().filter_map(serde_json::Value::as_i64).collect())
            .unwrap_or_default();
        Some((at, active))
    });
    Ok(lifts
        .into_iter()
        .map(|LiftWithState { lift, active }| {
            let created = parse_db_utc(&lift.created_at);
            let expires = parse_db_utc(&lift.expires_at);
            let lang = zone.lang();
            let length = crate::display_time::duration(lang, lift.minutes);
            let (what, state) = if lift.target == "rule" {
                let state = match (
                    lift.ended_early_at.as_deref().and_then(parse_db_utc),
                    active,
                ) {
                    (Some(at), _) => LiftState::EndedEarly(at),
                    (None, true) => LiftState::of_running_pause(
                        lift.id,
                        created.unwrap_or(now),
                        reported.as_ref().map(|(at, ids)| (*at, ids.as_slice())),
                    ),
                    (None, false) => LiftState::Over,
                };
                let what = match lift.rule_name.as_deref() {
                    Some(rule) => t_params(
                        lang,
                        "device.summary.lift.rule",
                        &[
                            ("rule", &crate::time_rules::shown_name(lang, rule)),
                            ("duration", &length),
                        ],
                    ),
                    None => t_params(
                        lang,
                        "device.summary.lift.all_rules",
                        &[("duration", &length)],
                    ),
                };
                (what, state)
            } else {
                (
                    match (lift.target.as_str(), lift.group_name.as_deref()) {
                        // Design 139: "Spill: 15 min ekstra".
                        ("group", Some(group)) => t_params(
                            lang,
                            "device.summary.lift.group_extra",
                            &[("group", group), ("duration", &length)],
                        ),
                        _ => t_params(lang, "device.summary.today.extra", &[("duration", &length)]),
                    },
                    // Code QA L6: a group lift whose group is gone is no longer sent.
                    if active && !(lift.target == "group" && lift.group_id.is_none()) {
                        LiftState::Sent
                    } else {
                        LiftState::Done
                    },
                )
            };
            LiftView {
                id: lift.id,
                what,
                when: created.map(|t| zone.when(t, now)).unwrap_or_default(),
                exact: created.map(|t| zone.exact(t)).unwrap_or_default(),
                // Design 98 §4.4.5: the parent code's pause on the phone has no parent; its source says so.
                by: match &lift.phone_key {
                    Some(_) => t(lang, "device.summary.lift.phone").to_string(),
                    None => lift
                        .created_by
                        .as_deref()
                        .map(|by| names.of_username(by).to_string())
                        .unwrap_or_default(),
                },
                status: state.text(expires, zone, now),
                can_end: lift.target == "rule" && active,
            }
        })
        .collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn utc(s: &str) -> DateTime<Utc> {
        parse_db_utc(s).unwrap()
    }

    #[test]
    fn a_running_pause_follows_the_phone_once_it_reported_after_it() {
        let created = utc("2026-10-05 10:00:00");
        assert_eq!(
            LiftState::of_running_pause(7, created, None),
            LiftState::Waiting
        );
        // A report from before the pause says nothing about it.
        assert_eq!(
            LiftState::of_running_pause(7, created, Some((utc("2026-10-05 09:59:00"), &[]))),
            LiftState::Waiting
        );
        assert_eq!(
            LiftState::of_running_pause(7, created, Some((utc("2026-10-05 10:01:00"), &[7]))),
            LiftState::OnPhone
        );
        assert_eq!(
            LiftState::of_running_pause(7, created, Some((utc("2026-10-05 10:01:00"), &[8]))),
            LiftState::EndedOnPhone
        );
    }

    #[test]
    fn lift_states_read_in_local_time() {
        let oslo = Zone::from_setting("Europe/Oslo");
        let now = utc("2026-10-05 10:00:00");
        let end = Some(utc("2026-10-05 10:30:00"));
        // 10:30 UTC is 12:30 in Oslo (CEST): never the UTC clock.
        assert_eq!(LiftState::OnPhone.text(end, &oslo, now), "Until 12:30");
        assert_eq!(
            LiftState::EndedEarly(utc("2026-10-05 09:50:00")).text(end, &oslo, now),
            "Ended early 11:50"
        );
        assert_eq!(
            LiftState::Over.text(Some(utc("2026-10-04 19:30:00")), &oslo, now),
            "Ended yesterday 21:30"
        );
        // Past midnight in Oslo.
        assert_eq!(
            LiftState::OnPhone.text(Some(utc("2026-10-05 22:30:00")), &oslo, now),
            "Until 00:30 tomorrow"
        );
        // An empty Phone Setup zone says so.
        assert_eq!(
            LiftState::OnPhone.text(end, &Zone::utc_fallback(), now),
            "Until 10:30 UTC"
        );
        assert_eq!(
            LiftState::Waiting.text(end, &oslo, now),
            "Waiting for the phone"
        );
    }

    #[test]
    fn durations_read_short() {
        use crate::display_time::duration;
        assert_eq!(duration(Lang::En, 15), "15\u{a0}min");
        assert_eq!(duration(Lang::En, 60), "1\u{a0}h");
        assert_eq!(duration(Lang::En, 120), "2\u{a0}h");
        assert_eq!(duration(Lang::En, 90), "1\u{a0}h 30\u{a0}min");
        assert_eq!(duration(Lang::Nb, 90), "1\u{a0}t 30\u{a0}min");
    }

    #[test]
    fn lift_states_read_in_norwegian() {
        let oslo = Zone::from_setting("Europe/Oslo").in_lang(Lang::Nb);
        let now = utc("2026-10-05 10:00:00");
        let end = Some(utc("2026-10-05 10:30:00"));
        assert_eq!(LiftState::OnPhone.text(end, &oslo, now), "Til 12:30");
        assert_eq!(
            LiftState::Waiting.text(end, &oslo, now),
            "Venter på telefonen"
        );
        assert_eq!(LiftState::Done.text(end, &oslo, now), "Ferdig");
    }

    #[test]
    fn every_done_code_names_a_group_of_the_page() {
        for code in [
            "extra",
            "pause",
            "gone",
            "ended",
            "over",
            "answer_no_seen",
            "answered_already",
            "asked_again",
            "request_gone",
        ] {
            let (group, text, _) = done_flash(code).unwrap();
            assert!(["extra", "pause", "lifts"].contains(&group), "{code}");
            assert_eq!(summary_group(group), "quick", "{code}");
            for lang in Lang::ALL {
                assert!(crate::i18n::has(lang, text), "{text}");
            }
        }
        assert_eq!(done_flash("<script>"), None);
    }
}
