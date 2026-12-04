//! The answer card on a phone's summary (design 100 §14.4): the kid's open request for more time, answered with
//! "+15 min", "+30 min", "+1 t" or "Nei". One form posts to `/devices/{id}/time-request/answer#ask` (the card's own
//! group, so `scroll-restore.js` makes it a staying post); the answer lands on `#quick` with its flash, where the card
//! was. The first parent's answer wins for every parent (`time_answers::write_answer`); the phone learns it from its
//! policy (`time_policy.answer`). Design 153: a group's request has its own card (`#ask-g{gid}`) posting here too; its
//! yes is always a `group` lift for that group (`time_policy.group_answers`).

use std::collections::HashMap;

use axum::extract::{Path, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Redirect, Response};
use axum::{Extension, Form};

use crate::AppState;
use crate::display_time::Zone;
use crate::i18n::Lang;
use crate::models::AdminUser;
use crate::security::{self, CurrentAdmin};
use crate::time_answers::{self, Given, Need, Standing, Target};

/// The security log's line for a parent's "Nei" (after its commit); a yes is the lift's own line. Design 156 (code QA
/// L4): a login ask's "Nei" is `login_request_no`.
async fn no_line(state: &AppState, admin: &AdminUser, id: i64, login: bool) {
    let (event, words) = if login {
        ("login_request_no", "security.detail.login_request_no")
    } else {
        ("time_request_no", "security.detail.time_request_no")
    };
    security::record_security_event(
        &state.db,
        event,
        Some(&admin.username),
        None,
        Some(
            security::Detail::words(words, &[("device", &id.to_string())])
                .with_facts(format!("device {id}")),
        ),
    )
    .await;
}

/// Design 156: the security log's line for the login mode - opened for `minutes` (`Some`), or ended (`None`).
pub(crate) async fn login_mode_line(
    state: &AppState,
    admin: &AdminUser,
    id: i64,
    minutes: Option<i64>,
) {
    let device = id.to_string();
    let detail = match minutes {
        Some(minutes) => security::Detail::words(
            "security.detail.login_mode.opened",
            &[("device", &device), ("minutes", &minutes.to_string())],
        ),
        None => security::Detail::words("security.detail.login_mode.ended", &[("device", &device)]),
    };
    security::record_security_event(
        &state.db,
        "login_mode",
        Some(&admin.username),
        None,
        Some(detail.with_facts(format!("device {id}"))),
    )
    .await;
}

/// What the answer did.
enum Outcome {
    /// Written: the lift's target for a yes, and the group's name for a group's (design 153).
    Done(Given, &'static str, Option<String>),
    /// Nothing written: why.
    Stale(Standing),
    /// Design 156 rev 3: minutes the request's target doesn't take (a login ask takes 10 alone, a time ask never 10).
    Bad,
}

/// `POST /devices/{id}/time-request/answer`: form `request` (the phone's request id) and `answer` (`15`, `30`, `60`
/// or `no`). One `BEGIN IMMEDIATE` transaction: the request must be the phone's open one; for minutes a lift is
/// written - screen time, or a pause of every rule when a rule locks (D9, decided now from the phone's fresh report,
/// else the request's own state: QA R2-M2) -; the answer row (a second parent's conflicts and rolls back); the answer
/// in the event's params. After the commit the security line and the nudge. A stale card writes nothing and says
/// why; an unknown request is a 404. Design 153 D4: a group's request (the target the SQL matched, QA L3) is answered
/// with a `group` lift for its group whatever locks the phone - never screen time, never a rule pause; its group gone
/// meanwhile is "no longer open".
pub async fn answer(
    State(state): State<AppState>,
    Path(id): Path<i64>,
    lang: Lang,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<HashMap<String, String>>,
) -> Response {
    let request = form.get("request").map(|r| r.trim()).unwrap_or("");
    let minutes = match form.get("answer").map(String::as_str) {
        // Design 156: a login ask's yes (its target alone takes it).
        Some("10") => Some(10),
        Some("15") => Some(15),
        Some("30") => Some(30),
        Some("60") => Some(60),
        Some("no") => None,
        _ => return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.unknown_lift"),
    };
    if !crate::handlers::device_api::time_request_id_ok(request) {
        return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.no_such_request");
    }
    let device = match crate::handlers::device_pages::load_device(&state, id).await {
        Ok(device) => device,
        Err((status, key)) => return crate::i18n::error(lang, status, key),
    };
    let now = chrono::Utc::now();
    let zone = Zone::load(&state.db, lang).await;
    let read = async {
        let fresh = time_answers::fresh_report(&state, &device, &zone, now).await?;
        let day_start = time_answers::phone_day_start(&state.db, id, now).await?;
        Ok::<_, sqlx::Error>((fresh, day_start))
    };
    let (fresh, day_start) = match read.await {
        Ok(read) => read,
        Err(err) => return server_error(lang, err),
    };
    // Design 156 §4: a login ask is answerable only while the role is on with sites and the kid's asks on (D14).
    let login_open = match crate::handlers::device_pages::load_policy(&state, id).await {
        Ok(policy) => match crate::logins::browser_policy(&state.db, &policy).await {
            Ok(browser) => browser.is_some_and(|b| b.asks && !b.hosts.is_empty()),
            Err(err) => return server_error(lang, err),
        },
        Err((status, key)) => return crate::i18n::error(lang, status, key),
    };
    let written = async {
        let mut tx = state.db.begin_with("BEGIN IMMEDIATE").await?;
        let (open, asked_for) =
            match time_answers::standing(&mut tx, id, request, day_start).await? {
                Standing::Open(open, target) => (open, target),
                other => {
                    tx.rollback().await?;
                    return Ok::<_, sqlx::Error>(Outcome::Stale(other));
                }
            };
        let mut group_name = None;
        let (given, target) = match (minutes, asked_for) {
            // Design 156 §6: a login ask's yes is a grant of the login mode, in this transaction (a `false` from
            // `write_answer` below rolls it back with the answer).
            (_, Target::Login) if !login_open => {
                tx.rollback().await?;
                return Ok(Outcome::Stale(Standing::Gone));
            }
            (Some(minutes), Target::Login) if minutes == crate::logins::MODE_MINUTES => {
                crate::logins::give(&mut tx, id, Some(request), &admin, now).await?;
                (Given::Grant { minutes }, "login")
            }
            (Some(_), Target::Login) => {
                tx.rollback().await?;
                return Ok(Outcome::Bad);
            }
            (Some(10), _) => {
                tx.rollback().await?;
                return Ok(Outcome::Bad);
            }
            (Some(minutes), Target::Group(gid)) => {
                let Some((lift_id, name)) = crate::handlers::lifts::insert_group_lift(
                    &mut tx,
                    id,
                    gid,
                    minutes,
                    &admin.username,
                )
                .await?
                else {
                    tx.rollback().await?;
                    return Ok(Outcome::Stale(Standing::Gone));
                };
                group_name = Some(name);
                (Given::Yes { lift_id, minutes }, "group")
            }
            (Some(minutes), Target::Screen) => {
                let asked = open.params.as_ref().map(|p| p.state.as_str());
                let target = match time_answers::need(fresh.as_ref(), asked, &zone, now) {
                    Need::Rules { .. } => "rule",
                    Need::Time => "budget",
                };
                let lift_id = crate::handlers::lifts::insert_lift(
                    &mut tx,
                    id,
                    target,
                    None,
                    None,
                    minutes,
                    &admin.username,
                )
                .await?;
                (Given::Yes { lift_id, minutes }, target)
            }
            // Design 156 (code QA L4): a login ask's "Nei" has its own security line.
            (None, Target::Login) => (Given::No, "login"),
            (None, _) => (Given::No, ""),
        };
        if !time_answers::write_answer(&mut tx, id, request, given, &admin).await? {
            tx.rollback().await?;
            return Ok(Outcome::Stale(Standing::Answered));
        }
        tx.commit().await?;
        Ok(Outcome::Done(given, target, group_name))
    };
    let outcome = match written.await {
        Ok(outcome) => outcome,
        Err(err) => return server_error(lang, err),
    };
    let done = match outcome {
        Outcome::Done(Given::Yes { minutes, .. }, target, group) => {
            crate::handlers::lifts::lift_line(
                &state,
                &admin,
                id,
                target,
                group.as_deref(),
                minutes,
            )
            .await;
            let _ = state.command_notify.send(id);
            if target == "rule" { "pause" } else { "extra" }
        }
        Outcome::Done(Given::Grant { minutes }, _, _) => {
            login_mode_line(&state, &admin, id, Some(minutes)).await;
            let _ = state.command_notify.send(id);
            "login_opened"
        }
        Outcome::Bad => {
            return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.unknown_lift");
        }
        Outcome::Done(Given::No, target, _) => {
            no_line(&state, &admin, id, target == "login").await;
            let _ = state.command_notify.send(id);
            // §14.7: the launcher shows "Nei" and the name.
            "answer_no_seen"
        }
        Outcome::Stale(Standing::Unknown) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.no_such_request");
        }
        Outcome::Stale(Standing::Answered) => "answered_already",
        Outcome::Stale(Standing::Gone) => "request_gone",
        Outcome::Stale(Standing::AskedAgain | Standing::Open(..)) => "asked_again",
    };
    // Code QA L6: "… har allerede svart." names who answered this very card's request.
    let request = if done == "answered_already" {
        format!("&request={request}")
    } else {
        String::new()
    };
    Redirect::to(&format!("/devices/{id}?done={done}{request}#quick")).into_response()
}

fn server_error(lang: Lang, err: sqlx::Error) -> Response {
    tracing::error!(%err, "failed to answer a request for more time");
    crate::i18n::error(
        lang,
        StatusCode::INTERNAL_SERVER_ERROR,
        "error.save_failed_log",
    )
}
