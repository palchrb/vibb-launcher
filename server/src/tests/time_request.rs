//! Design r13 §2.5-2.8: `POST /api/devices/time-request` - the kid's "Be om mer tid" from the
//! phone's notification: the three answers of the shared contract `contracts/core/time_request.json`,
//! one row per request id, the day's cap and a retried third request, the news rule, a stale
//! request, the push and each parent's "Asks for more time" switch. Design 100 §14: the answer card
//! on the summary until a parent answers or the day ends, each answer, D9's pause under a rule, the
//! first answer winning, a fitting lift answering, a newer request superseding, the policy's answer
//! (the contract's `policy_*` rows) and migration 0149's backfill. Design 153: a request for an app group - its own
//! card, its own supersede, the shared cap, a group lift as its only yes, `group_answers` (`policy_group_*`).

use axum::http::{Method, StatusCode};
use chrono::{Duration, Utc};
use serde_json::{Value, json};

use crate::display_time::Zone;

use super::web_push::{ENDPOINT, subscribe};
use super::{TestApp, assert_redirect};

/// The launcher's body and the three answers (`TimeRequestsTest` encodes and decodes exactly
/// these).
const TIME_REQUEST: &str = crate::contracts::contract!("core/time_request.json");

const PAPPAS_ENDPOINT: &str = "https://web.push.apple.com/QK1-pappas-fake-endpoint";

fn contract() -> Value {
    serde_json::from_str(TIME_REQUEST).unwrap()
}

/// A request `minutes_ago`, with an id made from `n`.
fn body(n: u32, minutes_ago: i64) -> Value {
    json!({
        "id": format!("{n:032x}"),
        "asked_at_ms": (Utc::now() - Duration::minutes(minutes_ago)).timestamp_millis(),
    })
}

async fn post(app: &TestApp, token: &str, body: Value) -> (StatusCode, Value) {
    let res = app
        .request(
            Method::POST,
            "/api/devices/time-request",
            Some(token),
            Some(body),
        )
        .await;
    let json = if res.status == StatusCode::OK {
        res.json()
    } else {
        Value::Null
    };
    (res.status, json)
}

async fn count(app: &TestApp, device: i64) -> i64 {
    sqlx::query_scalar(
        "SELECT COUNT(*) FROM parent_events WHERE device_id = ? AND kind = 'extra_time_request'",
    )
    .bind(device)
    .fetch_one(&app.db)
    .await
    .unwrap()
}

/// qa-r13-rule-card-code Q-8: a Phone Setup zone whose day began at least an hour ago and ends at
/// least two hours from now, so "a minute ago" and "31 minutes ago" are today and "26 hours ago"
/// is before it, at any hour the suite runs (one of three zones 6-8 hours apart always is).
async fn steady_zone(app: &TestApp) -> Zone {
    let now = Utc::now();
    for name in ["Europe/Oslo", "Asia/Tokyo", "America/New_York"] {
        let zone = Zone::from_setting(name);
        let into = now - zone.start_of_today(now);
        if into >= Duration::hours(1) && into <= Duration::hours(22) {
            sqlx::query("UPDATE provisioning_settings SET time_zone = ? WHERE id = 1")
                .bind(name)
                .execute(&app.db)
                .await
                .unwrap();
            assert_eq!(Zone::load(&app.db, crate::i18n::Lang::En).await, zone);
            return zone;
        }
    }
    unreachable!("three zones 6-8 hours apart: one is between 01:00 and 22:00")
}

/// A status report saying how much screen time is left today: the day is Phone Setup's today
/// (Q-8: never the UTC date).
async fn report(app: &TestApp, token: &str, lock_reason: &str, used: i64, budget: i64) {
    let day = Zone::load(&app.db, crate::i18n::Lang::En)
        .await
        .today(Utc::now());
    let res = app
        .request(
            Method::POST,
            "/api/devices/status",
            Some(token),
            Some(json!({
                "lock_reason": lock_reason,
                "kiosk_engaged": true,
                "time_state": {
                    "day": day.to_string(),
                    "used_minutes": used, "budget_minutes": budget, "extra_minutes": 0,
                    "lock_reason": lock_reason, "calls_blocked": false, "lifts_active": [],
                },
            })),
        )
        .await;
    assert_eq!(res.status, StatusCode::NO_CONTENT, "{}", res.text());
}

/// Mamma and Pappa each with a subscription; Pappa's "Asks for more time" off.
async fn two_parents(app: &TestApp) -> String {
    let mamma = app.admin_cookie().await;
    subscribe(app, &mamma, ENDPOINT).await;
    let pappa = app.admin_cookie_as("pappa", "Pappa").await;
    subscribe(app, &pappa, PAPPAS_ENDPOINT).await;
    let on: Vec<(&str, &str)> = crate::parent_events::Kind::switches()
        .into_iter()
        .filter(|(name, _)| *name != "push_extra_time")
        .map(|(name, _)| (name, "on"))
        .collect();
    app.request_form(Method::POST, "/notifications/settings", Some(&pappa), &on)
        .await;
    mamma
}

/// The endpoints the sender pushes to now, and the titles.
async fn pushed(app: &TestApp) -> Vec<(String, String)> {
    crate::push::send_due(&app.state, Utc::now()).await.unwrap();
    let mut to: Vec<(String, String)> = app
        .pushes
        .take()
        .into_iter()
        .map(|r| {
            let title = super::web_push::payload(&r)["notification"]["title"]
                .as_str()
                .unwrap_or_default()
                .to_string();
            (r.endpoint, title)
        })
        .collect();
    to.sort();
    to
}

/// The contract's request (its instant moved to a minute ago) and every answer row: the first
/// post, a fourth of the day, one asked yesterday.
#[tokio::test]
async fn the_contract_answers() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let (_, token) = app.enrolled_device("Anna").await;
    let contract = contract();
    let answers = contract["answers"].as_array().unwrap();
    let mut request = contract["request"].clone();
    request["asked_at_ms"] = json!((Utc::now() - Duration::minutes(1)).timestamp_millis());
    assert_eq!(
        post(&app, &token, request).await,
        (StatusCode::OK, answers[0].clone())
    );
    for n in 1..=2 {
        assert_eq!(post(&app, &token, body(n, 1)).await.1, answers[0]);
    }
    assert_eq!(
        post(&app, &token, body(9, 1)).await,
        (StatusCode::OK, answers[1].clone())
    );
    let yesterday = body(10, 26 * 60);
    assert_eq!(
        post(&app, &token, yesterday).await,
        (StatusCode::OK, answers[2].clone())
    );
    // Design 153: the contract's group request for a group the phone doesn't have (another phone's fresh one).
    let (_, other) = app.enrolled_device("Emil").await;
    let mut request = contract["request_group"].clone();
    request["asked_at_ms"] = json!((Utc::now() - Duration::minutes(1)).timestamp_millis());
    assert_eq!(
        post(&app, &other, request).await,
        (StatusCode::OK, answers[3].clone())
    );
    // The handler's own encodings are the rows, byte for byte.
    use crate::handlers::device_api::TimeRequestAnswer;
    let encoded: Vec<Value> = [
        TimeRequestAnswer::ACCEPTED,
        TimeRequestAnswer::CAPPED,
        TimeRequestAnswer::STALE,
        TimeRequestAnswer::GONE,
    ]
    .iter()
    .map(|a| serde_json::to_value(a).unwrap())
    .collect();
    assert_eq!(&encoded, answers);
}

/// The first request: one row, worded from the server's own report, a push for the parent with
/// the switch on and none for the one with it off; the same id twice is one row.
#[tokio::test]
async fn a_request_raises_one_event_and_pushes_by_each_parents_switch() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let mamma = two_parents(&app).await;
    // Q-7: Mamma saved Notify Me About before the switch existed - a row that names no
    // `push_extra_time`: its default is on (migration 0096).
    sqlx::query(
        "INSERT INTO notification_prefs (admin_id) SELECT id FROM admin_users \
         WHERE id NOT IN (SELECT admin_id FROM notification_prefs)",
    )
    .execute(&app.db)
    .await
    .unwrap();
    let rows: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM notification_prefs")
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(rows, 2, "both parents have a row");
    let (id, token) = app.enrolled_device("Anna").await;
    report(&app, &token, "NONE", 10, 90).await;
    assert_eq!(
        post(&app, &token, body(1, 0)).await.1,
        json!({"accepted": true})
    );
    assert_eq!(count(&app, id).await, 1);
    let to = pushed(&app).await;
    assert_eq!(
        to,
        [(ENDPOINT.to_string(), "Anna: asks for more time".to_string())],
        "Mamma's switch is on, Pappa's off"
    );
    // A retried POST of the same id: one row, no second push.
    assert_eq!(
        post(&app, &token, body(1, 0)).await.1,
        json!({"accepted": true})
    );
    assert_eq!(count(&app, id).await, 1);
    assert!(pushed(&app).await.is_empty());
    // The inbox tells it from the report: 80 minutes left.
    let inbox = app.get_page("/notifications", &mamma).await.text();
    assert!(inbox.contains("Anna asks for more screen time"), "{inbox}");
    assert!(inbox.contains("1\u{a0}h 20\u{a0}min left"), "{inbox}");
    let target: String =
        sqlx::query_scalar("SELECT target FROM parent_events WHERE kind = 'extra_time_request'")
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert_eq!(
        target,
        format!("/devices/{id}#ask"),
        "the push opens the card"
    );
    // Notify Me About lists the switch once, on by default.
    let settings = app.get_page("/notifications/settings", &mamma).await.text();
    assert_eq!(settings.matches("name=\"push_extra_time\"").count(), 1);
    assert!(settings.contains("Asks for more time"));
    assert_eq!(
        super::input_checked(&settings, "push_extra_time", "on"),
        Some(true)
    );
}

/// The day's cap (D5): the fourth request isn't stored and answers `capped`; a retry of the third
/// is taken, not counted as a fourth.
#[tokio::test]
async fn three_a_day_and_a_retried_third_is_no_fourth() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Anna").await;
    for n in 1..=3 {
        assert_eq!(
            post(&app, &token, body(n, 0)).await.1,
            json!({"accepted": true})
        );
    }
    assert_eq!(
        post(&app, &token, body(3, 0)).await.1,
        json!({"accepted": true}),
        "the third again"
    );
    assert_eq!(count(&app, id).await, 3);
    assert_eq!(
        post(&app, &token, body(4, 0)).await.1,
        json!({"accepted": false, "reason": "capped"})
    );
    assert_eq!(count(&app, id).await, 3, "the fourth isn't stored");
    // Another phone has its own three.
    let (other, other_token) = app.enrolled_device("Ola").await;
    assert_eq!(
        post(&app, &other_token, body(4, 0)).await.1,
        json!({"accepted": true})
    );
    assert_eq!(count(&app, other).await, 1);
}

/// Asked 31 minutes ago: a row, no push (old news); asked yesterday: no row, `stale`; a phone clock
/// ahead counts as now; a bad id or body is 400.
#[tokio::test]
async fn news_stale_and_refused_bodies() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie().await;
    subscribe(&app, &cookie, ENDPOINT).await;
    let (id, token) = app.enrolled_device("Anna").await;
    assert_eq!(
        post(&app, &token, body(1, 31)).await.1,
        json!({"accepted": true})
    );
    assert_eq!(count(&app, id).await, 1);
    assert!(pushed(&app).await.is_empty(), "no push after 30 min");
    assert_eq!(
        post(&app, &token, body(2, 26 * 60)).await.1,
        json!({"accepted": false, "reason": "stale"})
    );
    assert_eq!(count(&app, id).await, 1);
    // A future instant is stored as now.
    assert_eq!(
        post(&app, &token, body(3, -120)).await.1,
        json!({"accepted": true})
    );
    let at: String =
        sqlx::query_scalar("SELECT happened_at FROM parent_events WHERE dedup_key = ?")
            .bind(format!("{:032x}", 3))
            .fetch_one(&app.db)
            .await
            .unwrap();
    let at = crate::display_time::parse_db_utc(&at).unwrap();
    assert!(
        at <= Utc::now() && at > Utc::now() - Duration::minutes(1),
        "{at}"
    );
    for bad in [
        json!({"id": "0123456789ABCDEF0123456789ABCDEF", "asked_at_ms": 1}),
        json!({"id": "0123456789abcde", "asked_at_ms": 1}),
        json!({"id": "x".repeat(32), "asked_at_ms": 1}),
        json!({"id": "a".repeat(65), "asked_at_ms": 1}),
        json!({"asked_at_ms": 1}),
        json!({"id": "a".repeat(32)}),
        json!("nope"),
    ] {
        assert_eq!(
            post(&app, &token, bad.clone()).await.0,
            StatusCode::BAD_REQUEST,
            "{bad}"
        );
    }
    // Without a token, nothing.
    let res = app
        .request(
            Method::POST,
            "/api/devices/time-request",
            None,
            Some(body(5, 0)),
        )
        .await;
    assert_eq!(res.status, StatusCode::UNAUTHORIZED);
}

#[test]
fn request_ids_are_lowercase_hex_of_16_to_64() {
    use crate::handlers::device_api::time_request_id_ok;
    assert!(time_request_id_ok(&"a".repeat(16)));
    assert!(time_request_id_ok(&"0f".repeat(32)));
    assert!(!time_request_id_ok(&"a".repeat(15)));
    assert!(!time_request_id_ok(&"a".repeat(65)));
    assert!(!time_request_id_ok("0123456789abcdeG"));
    assert!(!time_request_id_ok(""));
}

/// Q-7 (mutation S4): a parent whose Notify Me About row was saved before migration 0096 - every
/// other switch explicit, one off - has "Asks for more time" on after it.
#[tokio::test]
async fn a_parent_saved_before_the_migration_has_the_switch_on() {
    let (db, _dir) = super::cleanup::migrated_before(96).await;
    let admin: i64 = sqlx::query_scalar(
        "INSERT INTO admin_users (username, password_hash) VALUES ('mamma', 'x') RETURNING id",
    )
    .fetch_one(&db)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO notification_prefs (admin_id, push_pin_used, push_pin_lockout, \
         push_foreign_access, push_unseen_boot, push_low_battery, push_phone_off, push_phone_on, \
         push_zones) VALUES (?, 1, 1, 1, 1, 1, 0, 1, 1)",
    )
    .bind(admin)
    .execute(&db)
    .await
    .unwrap();
    super::cleanup::finish(&db).await;
    let on: bool =
        sqlx::query_scalar("SELECT push_extra_time FROM notification_prefs WHERE admin_id = ?")
            .bind(admin)
            .fetch_one(&db)
            .await
            .unwrap();
    assert!(on, "on by default for an existing parent (U7)");
}

/// Q-2: the cap counts the phone's own day - the zone its report names - not Phone Setup's.
/// Three requests stored in the window where the two days differ: the fourth is judged by the
/// phone's day (accepted when they were the phone's yesterday, capped when they are its today).
#[tokio::test]
async fn the_cap_counts_the_phones_own_day() {
    let app = TestApp::new().await;
    let setup = steady_zone(&app).await;
    let (id, token) = app.enrolled_device("Anna").await;
    let now = Utc::now();
    let setup_start = setup.start_of_today(now);
    // A zone 13 hours away from every candidate's: its day starts at least 5 minutes off Phone
    // Setup's, one way or the other.
    let (name, phone) = ["Pacific/Kiritimati", "Pacific/Niue"]
        .into_iter()
        .map(|name| (name, Zone::from_setting(name)))
        .find(|(_, zone)| (zone.start_of_today(now) - setup_start).num_minutes().abs() >= 5)
        .expect("two zones 25 hours apart can't both start their day with Phone Setup's");
    let phone_start = phone.start_of_today(now);
    let res = app
        .request(
            Method::POST,
            "/api/devices/status",
            Some(&token),
            Some(json!({
                "lock_reason": "NONE",
                "kiosk_engaged": true,
                "time_state": {
                    "day": phone.today(now).to_string(), "used_minutes": 10, "budget_minutes": 90,
                    "lock_reason": "NONE", "zone": name,
                },
            })),
        )
        .await;
    assert_eq!(res.status, StatusCode::NO_CONTENT, "{}", res.text());
    // Three requests a minute before the later of the two midnights: today for the zone whose
    // day began first, yesterday for the other.
    let at = setup_start.max(phone_start) - Duration::minutes(1);
    for n in 1..=3 {
        sqlx::query(
            "INSERT INTO parent_events (device_id, kind, dedup_key, title, summary, target, \
             happened_at) VALUES (?, 'extra_time_request', ?, '', '', '/devices', ?)",
        )
        .bind(id)
        .bind(format!("{n:032x}"))
        .bind(at.to_rfc3339_opts(chrono::SecondsFormat::Millis, true))
        .execute(&app.db)
        .await
        .unwrap();
    }
    let expected = if phone_start > setup_start {
        json!({"accepted": true})
    } else {
        json!({"accepted": false, "reason": "capped"})
    };
    assert_eq!(
        post(&app, &token, body(4, 0)).await.1,
        expected,
        "phone {name}"
    );
    // Without a zone in the report, Phone Setup's day counts.
    assert_eq!(crate::handlers::device_api::phone_zone(None, &setup), setup);
    let report = crate::time_state::TimeReport {
        zone: Some("Not/AZone".to_string()),
        ..Default::default()
    };
    assert_eq!(
        crate::handlers::device_api::phone_zone(Some(&report), &setup),
        setup
    );
}

// ---- Design 100 §14: the answer ----

/// The contract's request id (`time_request.json`'s `request.id`).
const RID: &str = "0123456789abcdef0123456789abcdef";

/// A parent's answer from the card: `value` is `15`, `30`, `60` or `no`.
async fn answer(
    app: &TestApp,
    cookie: &str,
    id: i64,
    request: &str,
    value: &str,
) -> super::TestResponse {
    app.request_form(
        Method::POST,
        &format!("/devices/{id}/time-request/answer"),
        Some(cookie),
        &[("request", request), ("answer", value)],
    )
    .await
}

/// The answer card on the summary (`None` without one).
fn card(html: &str) -> Option<&str> {
    let start = html.find("<section id=\"ask\"")?;
    let end = html[start..].find("</section>").map(|e| start + e)?;
    Some(&html[start..end])
}

/// The request's answer row: `(answer, lift_id)`.
async fn answer_row(app: &TestApp, device: i64, request: &str) -> Option<(String, Option<i64>)> {
    sqlx::query_as(
        "SELECT answer, lift_id FROM time_request_answers WHERE device_id = ? AND request_id = ?",
    )
    .bind(device)
    .bind(request)
    .fetch_optional(&app.db)
    .await
    .unwrap()
}

/// `served` (the policy's `time_policy`) is the contract's `row`: only the row's keys (and `answer`, which must be
/// absent when the row has none) compared, the instants the run's own - checked to be now and now + 12 h first.
#[track_caller]
fn assert_served(contract: &Value, row: &str, served: &Value) {
    let expected = &contract[row]["time_policy"];
    let mut served = served.clone();
    let now = Utc::now().timestamp_millis();
    let object = served.as_object_mut().unwrap();
    object.retain(|key, _| expected.get(key).is_some() || key == "answer");
    if let (Some(answer), Some(want)) = (object.get_mut("answer"), expected.get("answer")) {
        let at = answer["at_ms"].as_i64().unwrap();
        assert!((now - at).abs() < 120_000, "{row}: answered at {at}");
        answer["at_ms"] = want["at_ms"].clone();
    }
    // Design 153: each group answer's instant too.
    if let (Some(answers), Some(want)) = (
        object
            .get_mut("group_answers")
            .and_then(Value::as_array_mut),
        expected["group_answers"].as_array(),
    ) {
        for (answer, want) in answers.iter_mut().zip(want) {
            let at = answer["at_ms"].as_i64().unwrap();
            assert!((now - at).abs() < 120_000, "{row}: answered at {at}");
            answer["at_ms"] = want["at_ms"].clone();
        }
    }
    if let (Some(lifts), Some(want)) = (
        object.get_mut("lifts").and_then(Value::as_array_mut),
        expected["lifts"].as_array(),
    ) {
        for (lift, want) in lifts.iter_mut().zip(want) {
            let at = lift["at_ms"].as_i64().unwrap();
            assert!((now - at).abs() < 120_000, "{row}: given at {at}");
            let expires = lift["expires_at_ms"].as_i64().unwrap();
            assert!(
                (expires - at - 12 * 3_600_000).abs() < 120_000,
                "{row}: sent 12 h"
            );
            lift["at_ms"] = want["at_ms"].clone();
            lift["expires_at_ms"] = want["expires_at_ms"].clone();
        }
    }
    assert_eq!(&served, expected, "{row}");
}

/// Design 100 §14.5: the contract's `policy_*` rows are what this server serves (with the instants of the run):
/// Pappa's "Nei", Mamma's "+30 min", "+30 min" from a parent with no display name (no `by`: never the login, D11),
/// and Mamma's Quick actions lift with no request (no `answer`). The
/// rows pin `answer`'s and a lift's keys (`policy_json_keys_snapshot` pins `time_policy`'s own).
#[tokio::test]
async fn the_contract_policies() {
    let contract = contract();
    assert_eq!(contract["request"]["id"], RID);
    for (row, parent, value) in [
        ("policy_no", Some(("pappa", "Pappa")), "no"),
        ("policy_yes", Some(("mamma", "Mamma")), "30"),
        ("policy_unnamed", None, "30"),
    ] {
        let app = TestApp::new().await;
        steady_zone(&app).await;
        let cookie = match parent {
            Some((username, name)) => app.admin_cookie_as(username, name).await,
            None => app.admin_cookie().await,
        };
        let (id, token) = app.enrolled_device("Emma").await;
        let mut request = contract["request"].clone();
        request["asked_at_ms"] = json!((Utc::now() - Duration::minutes(1)).timestamp_millis());
        assert_eq!(
            post(&app, &token, request).await.1,
            json!({"accepted": true})
        );
        let res = answer(&app, &cookie, id, RID, value).await;
        assert!(res.status.is_redirection(), "{row}: {}", res.text());
        assert_served(&contract, row, &app.policy(&token).await["time_policy"]);
    }
    // Code QA L8: a yes under a rule (D9's pause), then "End now": the answer stays a yes but names no lift and no
    // minutes, so the phone says nothing of time given.
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie_as("mamma", "Mamma").await;
    let (id, token) = app.enrolled_device("Emma").await;
    report(&app, &token, "BEDTIME", 10, 90).await;
    let mut request = contract["request"].clone();
    request["asked_at_ms"] = json!((Utc::now() - Duration::minutes(1)).timestamp_millis());
    assert_eq!(
        post(&app, &token, request).await.1,
        json!({"accepted": true})
    );
    let res = answer(&app, &cookie, id, RID, "30").await;
    assert_redirect(&res, &format!("/devices/{id}?done=pause"), Some("quick"));
    let ended = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/lifts/1/end"),
            Some(&cookie),
            &[],
        )
        .await;
    assert!(ended.status.is_redirection(), "{}", ended.text());
    assert_served(
        &contract,
        "policy_ended",
        &app.policy(&token).await["time_policy"],
    );

    let app = TestApp::new().await;
    let cookie = app.admin_cookie_as("mamma", "Mamma").await;
    let (id, token) = app.enrolled_device("Emma").await;
    let lifted = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/lifts"),
            Some(&cookie),
            &[("target", "budget"), ("minutes", "30")],
        )
        .await;
    assert_redirect(&lifted, &format!("/devices/{id}?done=extra"), Some("quick"));
    assert_served(
        &contract,
        "policy_lift_only",
        &app.policy(&token).await["time_policy"],
    );
}

/// §14.4: the card right after the header (never the sheet's first child) and before Quick actions, with the
/// request's own words and four answers; the old "Asked for more time at" note is gone. "+15 min" is a lift and a
/// `yes` row in one go, lands on #quick with the flash, nudges the phone, and the card is gone; the inbox words the
/// answer for the other parent. A lift made before the request answers nothing.
#[tokio::test]
async fn the_card_shows_the_open_request_until_an_answer() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let page = format!("/devices/{id}");
    let html = app.get_page(&page, &cookie).await.text();
    assert!(card(&html).is_none(), "no request yet");
    // A lift before the request (a minute earlier) answers nothing.
    let lifted = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/lifts"),
            Some(&cookie),
            &[("target", "budget"), ("minutes", "15"), ("back", "summary")],
        )
        .await;
    assert_redirect(&lifted, &format!("{page}?done=extra"), Some("quick"));
    sqlx::query("UPDATE time_lifts SET created_at = datetime('now', '-1 minute')")
        .execute(&app.db)
        .await
        .unwrap();
    report(&app, &token, "SCREEN_TIME", 90, 90).await;
    let request = format!("{:032x}", 1);
    assert_eq!(
        post(&app, &token, body(1, 0)).await.1,
        json!({"accepted": true})
    );
    assert_eq!(answer_row(&app, id, &request).await, None);

    let html = app.get_page(&page, &cookie).await.text();
    let at = html.find("<section id=\"ask\"").expect("the card");
    assert!(html.find("</header>").unwrap() < at, "after the header");
    assert!(
        at < html.find("<section id=\"quick\"").unwrap(),
        "above Quick actions"
    );
    let ask = card(&html).unwrap();
    assert!(
        ask.contains("aria-label=\"Request for more screen time\""),
        "{ask}"
    );
    assert!(ask.contains("Anna asks for more screen time"), "{ask}");
    assert!(ask.contains("Screen time used up"), "{ask}");
    assert!(
        ask.contains(&format!("action=\"/devices/{id}/time-request/answer#ask\"")),
        "{ask}"
    );
    assert!(
        ask.contains(&format!("name=\"request\" value=\"{request}\"")),
        "{ask}"
    );
    for value in ["15", "30", "60", "no"] {
        assert!(
            ask.contains(&format!("name=\"answer\" value=\"{value}\"")),
            "{value}: {ask}"
        );
    }
    assert!(ask.contains(">+15 min<") && ask.contains(">+1 h<") && ask.contains(">No<"));
    assert!(!ask.contains("data-ask-pauses"), "screen time, not a rule");
    assert!(!html.contains("data-asked"), "the old note is gone");
    super::settings_pages::check_forms(&page, &html);

    let mut nudges = app.state.command_notify.subscribe();
    let res = answer(&app, &cookie, id, &request, "15").await;
    assert_redirect(&res, &format!("{page}?done=extra"), Some("quick"));
    app.assert_lands(&res, &cookie).await;
    assert_eq!(nudges.try_recv().ok(), Some(id));
    let lift: (i64, String, i64) =
        sqlx::query_as("SELECT id, target, minutes FROM time_lifts ORDER BY id DESC LIMIT 1")
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert_eq!((lift.1.as_str(), lift.2), ("budget", 15));
    assert_eq!(
        answer_row(&app, id, &request).await,
        Some(("yes".to_string(), Some(lift.0)))
    );
    let html = app.get_page(&page, &cookie).await.text();
    assert!(card(&html).is_none(), "answered");
    let inbox = app.get_page("/notifications", &cookie).await.text();
    assert!(inbox.contains("parent gave 15\u{a0}min"), "{inbox}");
}

/// "Nei": no lift, a `no` row, the security line and the nudge; the flash says the kid sees it on the phone (§14.7);
/// the inbox says who said no.
#[tokio::test]
async fn no_is_written_and_seen() {
    let (flash, words) = ("answer_no_seen", "You said no. Anna sees it on the phone.");
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie_as("pappa", "Pappa").await;
    let (id, token) = app.enrolled_device("Anna").await;
    app.post_status(&token, json!({})).await;
    assert_eq!(
        post(&app, &token, body(1, 0)).await.1,
        json!({"accepted": true})
    );
    let mut nudges = app.state.command_notify.subscribe();
    let res = answer(&app, &cookie, id, &format!("{:032x}", 1), "no").await;
    assert_redirect(&res, &format!("/devices/{id}?done={flash}"), Some("quick"));
    assert_eq!(nudges.try_recv().ok(), Some(id));
    assert_eq!(
        answer_row(&app, id, &format!("{:032x}", 1)).await,
        Some(("no".to_string(), None))
    );
    let lifts: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM time_lifts")
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(lifts, 0);
    let lines = super::security_words(&app, "time_request_no", crate::i18n::Lang::En).await;
    assert_eq!(lines.len(), 1, "{lines:?}");
    assert!(
        lines[0].contains("no to a request for more time"),
        "{lines:?}"
    );
    let html = app
        .get_page(&format!("/devices/{id}?done={flash}"), &cookie)
        .await
        .text();
    assert!(html.contains(words), "{html}");
    assert!(card(&html).is_none());
    let inbox = app.get_page("/notifications", &cookie).await.text();
    assert!(inbox.contains("Pappa said no"), "{inbox}");
    // The phone: the answer with Pappa's name.
    let policy = app.policy(&token).await;
    assert_eq!(policy["time_policy"]["answer"]["answer"], "no");
    assert_eq!(policy["time_policy"]["answer"]["by"], "Pappa");
}

/// D9 decided at the answer (QA R2-M2): asked with the screen time used up, then Leggetid locks (a fresh report):
/// the card says its buttons pause the rules, and "+30 min" pauses every rule for 30 minutes - a `yes` with that lift.
#[tokio::test]
async fn under_a_rule_the_minutes_pause_the_rules() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie_as("mamma", "Mamma").await;
    let (id, token) = app.enrolled_device("Anna").await;
    report(&app, &token, "SCREEN_TIME", 90, 90).await;
    assert_eq!(
        post(&app, &token, body(1, 0)).await.1,
        json!({"accepted": true})
    );
    report(&app, &token, "BEDTIME", 90, 90).await;
    let html = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    let ask = card(&html).expect("the card");
    assert!(
        ask.contains("Screen time used up"),
        "the ask's own words: {ask}"
    );
    assert!(
        ask.contains("The buttons pause the rules in force."),
        "{ask}"
    );
    let res = answer(&app, &cookie, id, &format!("{:032x}", 1), "30").await;
    assert_redirect(&res, &format!("/devices/{id}?done=pause"), Some("quick"));
    let lift: (i64, String, Option<i64>, i64) =
        sqlx::query_as("SELECT id, target, rule_id, minutes FROM time_lifts")
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert_eq!((lift.1.as_str(), lift.2, lift.3), ("rule", None, 30));
    let policy = app.policy(&token).await;
    let served = &policy["time_policy"];
    assert_eq!(served["answer"]["lift_id"], lift.0);
    assert_eq!(served["answer"]["minutes"], 30);
    assert_eq!(served["answer"]["by"], "Mamma");
    assert_eq!(served["lifts"][0]["target"], "rule");
    assert_eq!(served["lifts"][0]["by"], "Mamma");
}

/// Code QA L9: asked under a rule that a fresh report says no longer locks, the card says its buttons add screen time
/// (the sub-line keeps the ask's own words).
#[tokio::test]
async fn asked_under_a_rule_that_ended_the_minutes_add_time() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    report(&app, &token, "BEDTIME", 90, 90).await;
    assert_eq!(
        post(&app, &token, body(1, 0)).await.1,
        json!({"accepted": true})
    );
    report(&app, &token, "SCREEN_TIME", 90, 90).await;
    let html = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    let ask = card(&html).expect("the card");
    assert!(ask.contains("data-ask-adds"), "{ask}");
    assert!(
        ask.contains("No rule locks now: the buttons add screen time."),
        "{ask}"
    );
    assert!(!ask.contains("data-ask-pauses"), "{ask}");
}

/// The first answer wins (§14.4): the second parent's card writes nothing and says who answered; "Nei" after a
/// yes too. One lift.
#[tokio::test]
async fn the_first_answer_wins() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let mamma = app.admin_cookie_as("mamma", "Mamma").await;
    let pappa = app.admin_cookie_as("pappa", "Pappa").await;
    let (id, token) = app.enrolled_device("Anna").await;
    assert_eq!(
        post(&app, &token, body(1, 0)).await.1,
        json!({"accepted": true})
    );
    let request = format!("{:032x}", 1);
    let res = answer(&app, &mamma, id, &request, "30").await;
    assert_redirect(&res, &format!("/devices/{id}?done=extra"), Some("quick"));
    for value in ["15", "no"] {
        let res = answer(&app, &pappa, id, &request, value).await;
        assert_redirect(
            &res,
            &format!("/devices/{id}?done=answered_already&request={request}"),
            Some("quick"),
        );
    }
    let lifts: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM time_lifts")
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(lifts, 1);
    let html = app
        .get_page(
            &format!("/devices/{id}?done=answered_already&request={request}"),
            &pappa,
        )
        .await
        .text();
    assert!(html.contains("Mamma has already answered."), "{html}");
    // Code QA L6: the stale card names who answered its own request, not the newest answer.
    let second = format!("{:032x}", 2);
    assert_eq!(
        post(&app, &token, body(2, 0)).await.1,
        json!({"accepted": true})
    );
    let res = answer(&app, &pappa, id, &second, "no").await;
    assert_redirect(
        &res,
        &format!("/devices/{id}?done=answer_no_seen"),
        Some("quick"),
    );
    let html = app
        .get_page(
            &format!("/devices/{id}?done=answered_already&request={request}"),
            &pappa,
        )
        .await
        .text();
    assert!(html.contains("Mamma has already answered."), "{html}");
    // An answer that isn't one, and a request the phone never asked.
    let res = answer(&app, &pappa, id, &request, "45").await;
    assert_eq!(res.status, StatusCode::BAD_REQUEST);
    let res = answer(&app, &pappa, id, &format!("{:032x}", 7), "no").await;
    assert_eq!(res.status, StatusCode::NOT_FOUND);
}

/// QA R2-M2: a lift from Quick actions answers the open request only when it can unlock what locks - a rule pause
/// leaves a used-up request open, added screen time answers it (by the parent who gave it).
#[tokio::test]
async fn a_fitting_lift_answers_the_open_request() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie_as("mamma", "Mamma").await;
    let (id, token) = app.enrolled_device("Anna").await;
    report(&app, &token, "SCREEN_TIME", 90, 90).await;
    assert_eq!(
        post(&app, &token, body(1, 0)).await.1,
        json!({"accepted": true})
    );
    let request = format!("{:032x}", 1);
    let res = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/lifts"),
            Some(&cookie),
            &[("target", "rule"), ("rule", "all"), ("minutes", "30")],
        )
        .await;
    assert!(res.status.is_redirection(), "{}", res.text());
    assert_eq!(answer_row(&app, id, &request).await, None, "a rule pause");
    // Design 139 §5.2: extra time for an app group never answers a request for screen time (`fits`).
    let group: i64 = sqlx::query_scalar(
        "INSERT INTO app_groups (device_id, name, apps_json, days_json) VALUES (?, 'Spill', \
         '[\"org.example.game\"]', '[60,60,60,60,60,60,60]') RETURNING id",
    )
    .bind(id)
    .fetch_one(&app.db)
    .await
    .unwrap();
    let res = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/lifts"),
            Some(&cookie),
            &[("what", &format!("group-{group}")), ("minutes", "15")],
        )
        .await;
    assert!(res.status.is_redirection(), "{}", res.text());
    assert_eq!(
        answer_row(&app, id, &request).await,
        None,
        "a group's extra time"
    );
    let html = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    assert!(card(&html).is_some(), "still open");
    let res = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/lifts"),
            Some(&cookie),
            &[("target", "budget"), ("minutes", "15")],
        )
        .await;
    assert!(res.status.is_redirection(), "{}", res.text());
    let budget: i64 = sqlx::query_scalar("SELECT MAX(id) FROM time_lifts")
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(
        answer_row(&app, id, &request).await,
        Some(("yes".to_string(), Some(budget)))
    );
    let answer = &app.policy(&token).await["time_policy"]["answer"];
    assert_eq!(answer["by"], "Mamma");
    assert_eq!(answer["minutes"], 15);
}

/// Code QA L7: a request asked under a rule turned on now (design 93's copy, run on the phone as a negative id) is
/// answered by a pause of the rule it copies - the twin lifts the copy too; a pause of another rule isn't.
#[tokio::test]
async fn a_pause_of_the_copied_rule_answers_a_request_under_its_copy() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie_as("mamma", "Mamma").await;
    let (id, token) = app.enrolled_device("Anna").await;
    let days = r#"[{"start":1080,"end":1110},{"start":1080,"end":1110},{"start":1080,"end":1110},{"start":1080,"end":1110},{"start":1080,"end":1110},{"start":1080,"end":1110},{"start":1080,"end":1110}]"#;
    for (rule, name) in [(41, "Middag"), (42, "Lekser")] {
        sqlx::query(
            "INSERT INTO time_rules (id, device_id, name, kind, calls_allowed, exempt_apps_json, days_json, \
             sort_order) VALUES (?, ?, ?, 'custom', 1, '[]', ?, ?)",
        )
        .bind(rule)
        .bind(id)
        .bind(name)
        .bind(days)
        .bind(rule)
        .execute(&app.db)
        .await
        .unwrap();
    }
    let today = Zone::load(&app.db, crate::i18n::Lang::En)
        .await
        .today(Utc::now());
    sqlx::query(
        "INSERT INTO time_lock_now (id, device_id, rule_id, rule_name, zone, local_date, start_minute, \
         end_minute, ends_at) VALUES (7, ?, 41, 'Middag', 'Europe/Oslo', ?, 0, 1439, datetime('now', '+2 hours'))",
    )
    .bind(id)
    .bind(today.to_string())
    .execute(&app.db)
    .await
    .unwrap();
    let res = app
        .request(
            Method::POST,
            "/api/devices/status",
            Some(&token),
            Some(json!({
                "lock_reason": "RULE",
                "kiosk_engaged": true,
                "time_state": {
                    "day": today.to_string(),
                    "used_minutes": 10, "budget_minutes": 90, "extra_minutes": 0,
                    "lock_reason": "RULE", "active_rule_id": -7, "calls_blocked": false, "lifts_active": [],
                },
            })),
        )
        .await;
    assert_eq!(res.status, StatusCode::NO_CONTENT, "{}", res.text());
    assert_eq!(
        post(&app, &token, body(1, 0)).await.1,
        json!({"accepted": true})
    );
    let request = format!("{:032x}", 1);
    for rule in ["42", "41"] {
        let res = app
            .request_form(
                Method::POST,
                &format!("/devices/{id}/lifts"),
                Some(&cookie),
                &[("target", "rule"), ("rule", rule), ("minutes", "30")],
            )
            .await;
        assert!(res.status.is_redirection(), "{}", res.text());
        if rule == "42" {
            assert_eq!(answer_row(&app, id, &request).await, None, "another rule");
        }
    }
    let lift: i64 = sqlx::query_scalar("SELECT MAX(id) FROM time_lifts")
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(
        answer_row(&app, id, &request).await,
        Some(("yes".to_string(), Some(lift))),
        "the rule the copy copies"
    );
}

/// §14.4 (QA R2-L6): a newer request of the day supersedes the open one - the card shows the newer, the older's card says so; a request of another day is no longer open; a
/// retry of the newer one supersedes nothing more.
#[tokio::test]
async fn a_second_request_supersedes_the_first() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    assert_eq!(
        post(&app, &token, body(1, 31)).await.1,
        json!({"accepted": true})
    );
    assert_eq!(
        post(&app, &token, body(2, 0)).await.1,
        json!({"accepted": true})
    );
    assert_eq!(
        post(&app, &token, body(2, 0)).await.1,
        json!({"accepted": true})
    );
    assert_eq!(
        answer_row(&app, id, &format!("{:032x}", 1)).await,
        Some(("superseded".to_string(), None))
    );
    assert_eq!(answer_row(&app, id, &format!("{:032x}", 2)).await, None);
    let html = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    let ask = card(&html).expect("the newer one's card");
    assert!(ask.contains(&format!("value=\"{:032x}\"", 2)), "{ask}");
    let res = answer(&app, &cookie, id, &format!("{:032x}", 1), "30").await;
    assert_redirect(
        &res,
        &format!("/devices/{id}?done=asked_again"),
        Some("quick"),
    );
    let html = app
        .get_page(&format!("/devices/{id}?done=asked_again"), &cookie)
        .await
        .text();
    assert!(html.contains("Anna asked again."), "{html}");
    // Superseded is never the phone's answer.
    assert!(
        app.policy(&token).await["time_policy"]
            .get("answer")
            .is_none()
    );
    // Yesterday's request (stored before the day's start) is no longer open.
    sqlx::query(
        "INSERT INTO parent_events (device_id, kind, dedup_key, title, summary, target, happened_at) \
         VALUES (?, 'extra_time_request', ?, '', '', '/devices', datetime('now', '-30 hours'))",
    )
    .bind(id)
    .bind(format!("{:032x}", 9))
    .execute(&app.db)
    .await
    .unwrap();
    let res = answer(&app, &cookie, id, &format!("{:032x}", 9), "no").await;
    assert_redirect(
        &res,
        &format!("/devices/{id}?done=request_gone"),
        Some("quick"),
    );
}

/// QA R2-M4: migration 0149 answers what a lift answered before it (any lift at or after the request, r13's rule),
/// so the open-request rule is one query: the first such lift's `yes` with its parent; a request no lift followed
/// stays open; a phone-key pause never answered one.
#[tokio::test]
async fn the_migration_answers_the_requests_a_lift_answered() {
    let (db, _dir) = super::cleanup::migrated_before(149).await;
    let mamma: i64 = sqlx::query_scalar(
        "INSERT INTO admin_users (username, password_hash, display_name) VALUES ('mamma', 'x', 'Mamma') RETURNING id",
    )
    .fetch_one(&db)
    .await
    .unwrap();
    let device: i64 = sqlx::query_scalar("INSERT INTO devices (name) VALUES ('Anna') RETURNING id")
        .fetch_one(&db)
        .await
        .unwrap();
    for (key, ago) in [("r1", "-3 hours"), ("r2", "-30 minutes")] {
        sqlx::query(
            "INSERT INTO parent_events (device_id, kind, dedup_key, title, summary, target, happened_at, \
             created_at) VALUES (?, 'extra_time_request', ?, '', '', '/devices', datetime('now', ?), \
             datetime('now', ?))",
        )
        .bind(device)
        .bind(key)
        .bind(ago)
        .bind(ago)
        .execute(&db)
        .await
        .unwrap();
    }
    // Before r1 (answers nothing), after r1 (its answer, and not r2's), a phone-key pause after r2 (nothing).
    for (ago, by, key) in [
        ("-4 hours", Some("mamma"), None),
        ("-2 hours", Some("mamma"), None),
        ("-1 hours", Some("mamma"), None),
        (
            "-10 minutes",
            None,
            Some("0123456789abcdef0123456789abcdef"),
        ),
    ] {
        sqlx::query(
            "INSERT INTO time_lifts (device_id, target, rule_id, minutes, created_at, expires_at, created_by, \
             phone_key) VALUES (?, 'budget', NULL, 15, datetime('now', ?), datetime('now', '+1 hour'), ?, ?)",
        )
        .bind(device)
        .bind(ago)
        .bind(by)
        .bind(key)
        .execute(&db)
        .await
        .unwrap();
    }
    // Code QA L10: a rule pause that closed a request under r13 is a yes that names no lift (no minutes).
    let ola: i64 = sqlx::query_scalar("INSERT INTO devices (name) VALUES ('Ola') RETURNING id")
        .fetch_one(&db)
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO parent_events (device_id, kind, dedup_key, title, summary, target, happened_at, created_at) \
         VALUES (?, 'extra_time_request', 'r3', '', '', '/devices', datetime('now', '-3 hours'), \
         datetime('now', '-3 hours'))",
    )
    .bind(ola)
    .execute(&db)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO time_lifts (device_id, target, rule_id, minutes, created_at, expires_at, created_by) \
         VALUES (?, 'rule', NULL, 15, datetime('now', '-2 hours'), datetime('now', '-1 hours'), 'mamma')",
    )
    .bind(ola)
    .execute(&db)
    .await
    .unwrap();
    super::cleanup::finish(&db).await;
    type Row = (String, String, Option<i64>, Option<i64>, Option<String>);
    let rows: Vec<Row> = sqlx::query_as(
        "SELECT request_id, answer, lift_id, answered_by, by_name FROM time_request_answers ORDER BY request_id",
    )
    .fetch_all(&db)
    .await
    .unwrap();
    assert_eq!(
        rows,
        [
            (
                "r1".to_string(),
                "yes".to_string(),
                Some(2),
                Some(mamma),
                Some("Mamma".to_string())
            ),
            (
                "r3".to_string(),
                "yes".to_string(),
                None,
                Some(mamma),
                Some("Mamma".to_string())
            ),
        ]
    );
}

// ---- Design 153: the kid asks for more time for an app group ----

/// The contract's group request id (`time_request.json`'s `request_group.id`).
const GID_RID: &str = "fedcba9876543210fedcba9876543210";

/// An app group of the phone with these days (Monday first), its id.
async fn group(app: &TestApp, device: i64, name: &str, days: &str) -> i64 {
    sqlx::query_scalar(
        "INSERT INTO app_groups (device_id, name, apps_json, days_json) \
         VALUES (?, ?, '[\"org.example.game\"]', ?) RETURNING id",
    )
    .bind(device)
    .bind(name)
    .bind(days)
    .fetch_one(&app.db)
    .await
    .unwrap()
}

const SIXTY: &str = "[60,60,60,60,60,60,60]";
const ZERO: &str = "[0,0,0,0,0,0,0]";

/// A request for group `gid` `minutes_ago`, with an id made from `n`.
fn group_body(n: u32, minutes_ago: i64, gid: i64) -> Value {
    let mut b = body(n, minutes_ago);
    b["group_id"] = json!(gid);
    b
}

/// The request's stored parameters.
async fn params_of(app: &TestApp, request: &str) -> Value {
    let params: String = sqlx::query_scalar("SELECT params FROM parent_events WHERE dedup_key = ?")
        .bind(request)
        .fetch_one(&app.db)
        .await
        .unwrap();
    serde_json::from_str(&params).unwrap()
}

/// The group's card on the summary (`None` without one).
fn group_card(html: &str, gid: i64) -> Option<&str> {
    let start = html.find(&format!("<section id=\"ask-g{gid}\""))?;
    let end = html[start..].find("</section>").map(|e| start + e)?;
    Some(&html[start..end])
}

/// The pushes' `(title, body)` sent now.
async fn pushed_words(app: &TestApp) -> Vec<(String, String)> {
    crate::push::send_due(&app.state, Utc::now()).await.unwrap();
    app.pushes
        .take()
        .into_iter()
        .map(|r| {
            let n = &super::web_push::payload(&r)["notification"];
            (
                n["title"].as_str().unwrap_or_default().to_string(),
                n["body"].as_str().unwrap_or_default().to_string(),
            )
        })
        .collect()
}

type LiftRow = (i64, String, Option<i64>, Option<String>, i64);

/// The lifts written: `(id, target, group_id, group_name, minutes)`.
async fn lifts(app: &TestApp) -> Vec<LiftRow> {
    sqlx::query_as("SELECT id, target, group_id, group_name, minutes FROM time_lifts ORDER BY id")
        .fetch_all(&app.db)
        .await
        .unwrap()
}

/// §8 test 1: a group request is stored with its group (`group_id`, its name, `state` `group`), pushed with the
/// group's name and opening its own card; another phone's group, a deleted one or `-1` is `gone` with nothing stored.
/// Revision 3: a 0-day ask is `group_not_today`, its card's sub-line "14:02 · Not today" / "Ikke i dag", the push the
/// clock alone.
#[tokio::test]
async fn a_group_request_names_its_group_and_a_foreign_one_is_gone() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let mamma = two_parents(&app).await;
    let (id, token) = app.enrolled_device("Anna").await;
    report(&app, &token, "NONE", 10, 90).await;
    let gid = group(&app, id, "Spill", SIXTY).await;
    assert_eq!(
        post(&app, &token, group_body(1, 0, gid)).await,
        (StatusCode::OK, json!({"accepted": true}))
    );
    let request = format!("{:032x}", 1);
    let params = params_of(&app, &request).await;
    assert_eq!(params["group_id"], json!(gid));
    assert_eq!(params["group"], json!("Spill"));
    assert_eq!(params["state"], json!("group"));
    assert!(params.get("left_minutes").is_none() && params.get("rule").is_none());
    let target: String = sqlx::query_scalar("SELECT target FROM parent_events WHERE dedup_key = ?")
        .bind(&request)
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(target, format!("/devices/{id}#ask-g{gid}"));
    let words = pushed_words(&app).await;
    assert_eq!(words.len(), 1, "Mamma's switch on, Pappa's off");
    assert_eq!(words[0].0, "Anna: asks for more time for Spill");
    assert!(!words[0].1.contains('·'), "the clock alone: {}", words[0].1);
    let inbox = app.get_page("/notifications", &mamma).await.text();
    assert!(
        inbox.contains("Anna asks for more time for Spill"),
        "{inbox}"
    );

    // Another phone's group, a deleted one, a negative id: gone, nothing stored.
    let (other, _) = app.enrolled_device("Emil").await;
    let theirs = group(&app, other, "Spill", SIXTY).await;
    let deleted = group(&app, id, "Film", SIXTY).await;
    sqlx::query("DELETE FROM app_groups WHERE id = ?")
        .bind(deleted)
        .execute(&app.db)
        .await
        .unwrap();
    for gone in [theirs, deleted, -1] {
        assert_eq!(
            post(&app, &token, group_body(2, 0, gone)).await,
            (StatusCode::OK, json!({"accepted": false, "reason": "gone"})),
            "{gone}"
        );
    }
    assert_eq!(count(&app, id).await, 1);

    // Revision 3: a 0 day's ask says so on its card (a quiet value), not in the push.
    let zero = group(&app, id, "Video", ZERO).await;
    assert_eq!(
        post(&app, &token, group_body(3, 0, zero)).await.1,
        json!({"accepted": true})
    );
    assert_eq!(
        params_of(&app, &format!("{:032x}", 3)).await["state"],
        json!("group_not_today")
    );
    let words = pushed_words(&app).await;
    assert!(!words[0].1.contains('·'), "{}", words[0].1);
    let html = app.get_page(&format!("/devices/{id}"), &mamma).await.text();
    let card = group_card(&html, zero).expect("the 0-day card");
    assert!(card.contains(" · Not today</span>"), "{card}");
    assert!(!card.contains("data-ask-locked"), "{card}");
    let used_up = group_card(&html, gid).expect("Spill's card");
    let sub = &used_up[used_up.find("class=\"ask-sub\">").unwrap()..];
    assert!(
        !sub[..sub.find("</span>").unwrap()].contains('·'),
        "{used_up}"
    );
    let html = app
        .get_page(&format!("/devices/{id}?lang=nb"), &mamma)
        .await
        .text();
    let card = group_card(&html, zero).unwrap();
    assert!(card.contains("Anna ber om mer tid til Video"), "{card}");
    assert!(card.contains(" · Ikke i dag</span>"), "{card}");
}

/// §8 tests 2-3: the cap is shared (two screen-time requests and one group's, then a fourth of either is `capped`);
/// the supersede is per target - a group's request leaves screen time's open and the other way round, a second of the
/// same group supersedes the first, another group's leaves it.
#[tokio::test]
async fn the_cap_is_shared_and_the_supersede_is_per_target() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let (id, token) = app.enrolled_device("Anna").await;
    let spill = group(&app, id, "Spill", SIXTY).await;
    let film = group(&app, id, "Film", SIXTY).await;
    let accepted = json!({"accepted": true});
    assert_eq!(post(&app, &token, body(1, 0)).await.1, accepted);
    assert_eq!(
        post(&app, &token, group_body(2, 0, spill)).await.1,
        accepted
    );
    assert_eq!(answer_row(&app, id, &format!("{:032x}", 1)).await, None);
    assert_eq!(post(&app, &token, body(3, 0)).await.1, accepted);
    assert_eq!(
        answer_row(&app, id, &format!("{:032x}", 1)).await,
        Some(("superseded".to_string(), None))
    );
    assert_eq!(
        answer_row(&app, id, &format!("{:032x}", 2)).await,
        None,
        "screen time's ask leaves the group's open"
    );
    let capped = json!({"accepted": false, "reason": "capped"});
    assert_eq!(post(&app, &token, group_body(4, 0, film)).await.1, capped);
    assert_eq!(post(&app, &token, body(5, 0)).await.1, capped);
    assert_eq!(count(&app, id).await, 3);

    let app = TestApp::new().await;
    steady_zone(&app).await;
    let (id, token) = app.enrolled_device("Anna").await;
    let spill = group(&app, id, "Spill", SIXTY).await;
    let film = group(&app, id, "Film", SIXTY).await;
    assert_eq!(
        post(&app, &token, group_body(1, 0, spill)).await.1,
        accepted
    );
    assert_eq!(
        post(&app, &token, group_body(2, 0, spill)).await.1,
        accepted
    );
    assert_eq!(
        answer_row(&app, id, &format!("{:032x}", 1)).await,
        Some(("superseded".to_string(), None))
    );
    assert_eq!(post(&app, &token, group_body(3, 0, film)).await.1, accepted);
    assert_eq!(answer_row(&app, id, &format!("{:032x}", 2)).await, None);
    // The superseded one's card says she asked again (a newer request of its own group).
    let cookie = app.admin_cookie().await;
    let res = answer(&app, &cookie, id, &format!("{:032x}", 1), "15").await;
    assert_redirect(
        &res,
        &format!("/devices/{id}?done=asked_again"),
        Some("quick"),
    );
    assert!(lifts(&app).await.is_empty());
}

/// §8 tests 4, 5, 5b: screen time's card and a group's show together, in that order (a later group request never hides
/// screen time's); the group's card has its title and the clock, no (i) while the phone is open. "+15 min" on the
/// lower card writes one `group` lift for that group and the yes with its id, lands on #quick with the flash, logs a
/// group lift and nudges; screen time's card stays, its request open. The policy's `answer` stays screen time's.
#[tokio::test]
async fn the_group_card_beside_screen_times_and_its_yes() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie_as("mamma", "Mamma").await;
    let (id, token) = app.enrolled_device("Anna").await;
    report(&app, &token, "NONE", 10, 90).await;
    let gid = group(&app, id, "Spill", SIXTY).await;
    let accepted = json!({"accepted": true});
    assert_eq!(post(&app, &token, body(1, 0)).await.1, accepted);
    assert_eq!(post(&app, &token, group_body(2, 0, gid)).await.1, accepted);
    let page = format!("/devices/{id}");
    let html = app.get_page(&page, &cookie).await.text();
    let screen = html
        .find("<section id=\"ask\"")
        .expect("screen time's card");
    let grouped = html
        .find(&format!("<section id=\"ask-g{gid}\""))
        .expect("the group's card");
    assert!(screen < grouped, "screen time's first");
    assert!(
        grouped < html.find("<section id=\"quick\"").unwrap(),
        "above Quick actions"
    );
    let card = group_card(&html, gid).unwrap();
    assert!(
        card.contains("aria-label=\"Request for more time for Spill\""),
        "{card}"
    );
    assert!(card.contains("Anna asks for more time for Spill"), "{card}");
    assert!(
        card.contains(&format!(
            "action=\"/devices/{id}/time-request/answer#ask-g{gid}\""
        )),
        "{card}"
    );
    let request = format!("{:032x}", 2);
    assert!(card.contains(&format!("name=\"request\" value=\"{request}\"")));
    assert!(!card.contains("<details"), "no (i) while the phone is open");
    super::settings_pages::check_forms(&page, &html);

    let mut nudges = app.state.command_notify.subscribe();
    let res = answer(&app, &cookie, id, &request, "15").await;
    assert_redirect(&res, &format!("{page}?done=extra"), Some("quick"));
    app.assert_lands(&res, &cookie).await;
    assert_eq!(nudges.try_recv().ok(), Some(id));
    let written = lifts(&app).await;
    assert_eq!(written.len(), 1);
    assert_eq!(
        (
            written[0].1.as_str(),
            written[0].2,
            written[0].3.as_deref(),
            written[0].4
        ),
        ("group", Some(gid), Some("Spill"), 15)
    );
    assert_eq!(
        answer_row(&app, id, &request).await,
        Some(("yes".to_string(), Some(written[0].0)))
    );
    let lines = super::security_words(&app, "time_lift", crate::i18n::Lang::En).await;
    assert!(
        lines.iter().any(|l| l.contains("+15 min for Spill")),
        "{lines:?}"
    );
    let html = app.get_page(&page, &cookie).await.text();
    assert!(group_card(&html, gid).is_none(), "answered");
    assert!(self::card(&html).is_some(), "screen time's card stays");
    assert_eq!(answer_row(&app, id, &format!("{:032x}", 1)).await, None);
    let time = &app.policy(&token).await["time_policy"];
    assert!(time.get("answer").is_none(), "{time}");
    assert_eq!(time["group_answers"][0]["group_id"], json!(gid));
    assert_eq!(time["group_answers"][0]["minutes"], json!(15));
    let inbox = app.get_page("/notifications", &cookie).await.text();
    assert!(
        inbox.contains("Anna asks for more time for Spill"),
        "{inbox}"
    );
}

/// §8 tests 5 (D4's "never", QA L3), 5c (QA M3) and 6: under a fresh report of bedtime, and one of used-up screen
/// time, a group's yes is a `group` lift and nothing else, and its card has the quiet (i) "The phone is locked now";
/// the second parent's answer writes nothing; "Nei" on a group writes no lift. A report that isn't fresh gives no (i).
#[tokio::test]
async fn a_group_yes_is_a_group_lift_whatever_locks() {
    for locked in ["BEDTIME", "SCREEN_TIME"] {
        let app = TestApp::new().await;
        steady_zone(&app).await;
        let mamma = app.admin_cookie_as("mamma", "Mamma").await;
        let pappa = app.admin_cookie_as("pappa", "Pappa").await;
        let (id, token) = app.enrolled_device("Anna").await;
        let gid = group(&app, id, "Spill", SIXTY).await;
        assert_eq!(
            post(&app, &token, group_body(1, 0, gid)).await.1,
            json!({"accepted": true})
        );
        report(&app, &token, locked, 90, 90).await;
        let html = app.get_page(&format!("/devices/{id}"), &mamma).await.text();
        let card = group_card(&html, gid).unwrap();
        assert!(
            card.contains(
                "data-ask-locked>The phone is locked now. The minutes are for today only.<"
            ),
            "{locked}: {card}"
        );
        assert!(!card.contains("data-ask-pauses"), "{locked}: {card}");
        let request = format!("{:032x}", 1);
        let res = answer(&app, &mamma, id, &request, "30").await;
        assert_redirect(&res, &format!("/devices/{id}?done=extra"), Some("quick"));
        let res = answer(&app, &pappa, id, &request, "60").await;
        assert_redirect(
            &res,
            &format!("/devices/{id}?done=answered_already&request={request}"),
            Some("quick"),
        );
        let written = lifts(&app).await;
        assert_eq!(written.len(), 1, "{locked}");
        assert_eq!(
            (written[0].1.as_str(), written[0].2, written[0].4),
            ("group", Some(gid), 30),
            "{locked}"
        );
        // "Nei" on the next ask: no lift, the no.
        assert_eq!(
            post(&app, &token, group_body(2, 0, gid)).await.1,
            json!({"accepted": true})
        );
        let res = answer(&app, &pappa, id, &format!("{:032x}", 2), "no").await;
        assert_redirect(
            &res,
            &format!("/devices/{id}?done=answer_no_seen"),
            Some("quick"),
        );
        assert_eq!(lifts(&app).await.len(), 1);
        assert_eq!(
            answer_row(&app, id, &format!("{:032x}", 2)).await,
            Some(("no".to_string(), None))
        );
        // A report of another day no longer says what is true now: no (i).
        assert_eq!(
            post(&app, &token, group_body(3, 0, gid)).await.1,
            json!({"accepted": true})
        );
        sqlx::query(
            "UPDATE device_status SET time_state_json = json_set(time_state_json, '$.day', '2001-01-01')",
        )
        .execute(&app.db)
        .await
        .unwrap();
        let html = app.get_page(&format!("/devices/{id}"), &mamma).await.text();
        let card = group_card(&html, gid).unwrap();
        assert!(!card.contains("data-ask-locked"), "{locked}: {card}");
    }
}

/// §8 test 7 (D5): Quick actions' group lift for G answers G's open request, not H's and not screen time's; a budget
/// lift answers screen time's and no group's. 8b: a group lift on a 0 day is written as on any day.
#[tokio::test]
async fn quick_actions_group_lift_answers_its_own_group() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie_as("mamma", "Mamma").await;
    let (id, token) = app.enrolled_device("Anna").await;
    report(&app, &token, "SCREEN_TIME", 90, 90).await;
    let spill = group(&app, id, "Spill", ZERO).await;
    let film = group(&app, id, "Film", SIXTY).await;
    let accepted = json!({"accepted": true});
    assert_eq!(post(&app, &token, body(1, 0)).await.1, accepted);
    assert_eq!(
        post(&app, &token, group_body(2, 0, spill)).await.1,
        accepted
    );
    assert_eq!(post(&app, &token, group_body(3, 0, film)).await.1, accepted);
    let what = format!("group-{spill}");
    let res = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/lifts"),
            Some(&cookie),
            &[("what", what.as_str()), ("minutes", "15")],
        )
        .await;
    assert_redirect(&res, &format!("/devices/{id}?done=extra"), Some("quick"));
    let written = lifts(&app).await;
    assert_eq!(
        (written[0].1.as_str(), written[0].2),
        ("group", Some(spill))
    );
    assert_eq!(
        answer_row(&app, id, &format!("{:032x}", 2)).await,
        Some(("yes".to_string(), Some(written[0].0)))
    );
    assert_eq!(answer_row(&app, id, &format!("{:032x}", 3)).await, None);
    assert_eq!(answer_row(&app, id, &format!("{:032x}", 1)).await, None);
    let lines = super::security_words(&app, "time_lift", crate::i18n::Lang::En).await;
    assert!(
        lines.iter().any(|l| l.contains("+15 min for Spill")),
        "{lines:?}"
    );
    // Screen time's lift answers screen time's request, never a group's.
    let res = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/lifts"),
            Some(&cookie),
            &[("target", "budget"), ("minutes", "15")],
        )
        .await;
    assert_redirect(&res, &format!("/devices/{id}?done=extra"), Some("quick"));
    assert_eq!(
        answer_row(&app, id, &format!("{:032x}", 1))
            .await
            .map(|r| r.0),
        Some("yes".to_string())
    );
    assert_eq!(answer_row(&app, id, &format!("{:032x}", 3)).await, None);
    let html = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    assert!(group_card(&html, spill).is_none());
    assert!(group_card(&html, film).is_some());
}

/// §5.6, §6, §8 test 9: the contract's `policy_group_*` rows are what this server serves - Mamma's "+15 min" and
/// Pappa's "Nei" on the contract's `request_group` - with no `answer` (screen time's only).
#[tokio::test]
async fn the_contract_group_policies() {
    let contract = contract();
    assert_eq!(contract["request_group"]["id"], GID_RID);
    for (row, (username, name), value) in [
        ("policy_group_yes", ("mamma", "Mamma"), "15"),
        ("policy_group_no", ("pappa", "Pappa"), "no"),
    ] {
        let app = TestApp::new().await;
        steady_zone(&app).await;
        let cookie = app.admin_cookie_as(username, name).await;
        let (id, token) = app.enrolled_device("Emma").await;
        let gid = group(&app, id, "Spill", SIXTY).await;
        assert_eq!(contract["request_group"]["group_id"], json!(gid));
        let mut request = contract["request_group"].clone();
        request["asked_at_ms"] = json!((Utc::now() - Duration::minutes(1)).timestamp_millis());
        assert_eq!(
            post(&app, &token, request).await.1,
            json!({"accepted": true})
        );
        let res = answer(&app, &cookie, id, GID_RID, value).await;
        assert!(res.status.is_redirection(), "{row}: {}", res.text());
        assert_served(&contract, row, &app.policy(&token).await["time_policy"]);
    }
}

/// §5.6, §8 test 9: `group_answers` holds the newest answer of each group asked in the phone's day; yesterday's is
/// left out; `answer` ignores group requests.
#[tokio::test]
async fn group_answers_are_the_newest_of_each_group_today() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie_as("mamma", "Mamma").await;
    let (id, token) = app.enrolled_device("Anna").await;
    let spill = group(&app, id, "Spill", SIXTY).await;
    let film = group(&app, id, "Film", SIXTY).await;
    for (n, gid, value) in [(1, spill, "no"), (2, spill, "30"), (3, film, "no")] {
        assert_eq!(
            post(&app, &token, group_body(n, 0, gid)).await.1,
            json!({"accepted": true})
        );
        let res = answer(&app, &cookie, id, &format!("{n:032x}"), value).await;
        assert!(res.status.is_redirection(), "{}", res.text());
    }
    let time = app.policy(&token).await["time_policy"].clone();
    assert!(time.get("answer").is_none(), "{time}");
    let answers = time["group_answers"].as_array().unwrap();
    assert_eq!(answers.len(), 2, "{time}");
    assert_eq!(answers[0]["group_id"], json!(spill));
    assert_eq!(answers[0]["request_id"], json!(format!("{:032x}", 2)));
    assert_eq!(answers[0]["answer"], json!("yes"));
    assert_eq!(answers[0]["minutes"], json!(30));
    assert_eq!(answers[1]["group_id"], json!(film));
    assert_eq!(answers[1]["answer"], json!("no"));
    // Film's request was yesterday's: left out.
    sqlx::query(
        "UPDATE parent_events SET happened_at = datetime('now', '-30 hours') WHERE dedup_key = ?",
    )
    .bind(format!("{:032x}", 3))
    .execute(&app.db)
    .await
    .unwrap();
    let time = app.policy(&token).await["time_policy"].clone();
    assert_eq!(time["group_answers"].as_array().unwrap().len(), 1, "{time}");
}

/// §8 test 11: the summary's form scan passes with two cards, each posting to its own card.
#[tokio::test]
async fn two_cards_keep_the_pages_rules() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let gid = group(&app, id, "Spill", SIXTY).await;
    post(&app, &token, body(1, 0)).await;
    post(&app, &token, group_body(2, 0, gid)).await;
    let page = format!("/devices/{id}");
    let html = app.get_page(&page, &cookie).await.text();
    assert_eq!(html.matches("class=\"ask-card\"").count(), 2);
    assert!(html.contains("/time-request/answer#ask\""));
    assert!(html.contains(&format!("/time-request/answer#ask-g{gid}\"")));
    super::settings_pages::check_forms(&page, &html);
}

// ---- Design 156: the login mode on request ----

/// The contract's login request id (`time_request.json`'s `request_login.id`).
const LRID: &str = "abcdef0123456789abcdef0123456789";

/// A login ask `minutes_ago`, with an id made from `n`.
fn login_body(n: u32, minutes_ago: i64) -> Value {
    let mut body = body(n, minutes_ago);
    body["login"] = json!(true);
    body
}

/// A save on Device › Innlogging.
async fn logins_save(
    app: &TestApp,
    cookie: &str,
    id: i64,
    fields: &[(&str, &str)],
) -> super::TestResponse {
    app.request_form(
        Method::POST,
        &format!("/devices/{id}/logins"),
        Some(cookie),
        fields,
    )
    .await
}

/// The role on with one own site, and the phone's role reported ready.
async fn login_role(app: &TestApp, cookie: &str, id: i64, token: &str) {
    for fields in [
        vec![("section", "apps"), ("on", "on")],
        vec![
            ("section", "site"),
            ("action", "add"),
            ("entry", "login.example"),
        ],
    ] {
        let res = logins_save(app, cookie, id, &fields).await;
        assert!(res.status.is_redirection(), "{fields:?}: {}", res.text());
    }
    app.post_status(
        token,
        json!({"login_browser": {"package": "com.android.chrome", "state": "on"}}),
    )
    .await;
}

/// The contract's login request, asked a minute ago.
fn login_request() -> Value {
    let mut request = contract()["request_login"].clone();
    request["asked_at_ms"] = json!((Utc::now() - Duration::minutes(1)).timestamp_millis());
    request
}

/// The policy's `time_policy.login_answer` is the contract's `row` (its instant the run's own).
#[track_caller]
fn assert_login_served(contract: &Value, row: &str, served: &Value) {
    let expected = &contract[row]["time_policy"]["login_answer"];
    let mut served = served["login_answer"].clone();
    let at = served["at_ms"].as_i64().unwrap();
    assert!(
        (Utc::now().timestamp_millis() - at).abs() < 120_000,
        "{row}: {at}"
    );
    served["at_ms"] = expected["at_ms"].clone();
    assert_eq!(&served, expected, "{row}");
}

/// D6/D14 at the intake: a login ask is taken only with the role on, a site listed and the asks on, else `gone`;
/// `login` with `group_id` is a 400; the login asks have their own three a day beside screen time's (rev 3, Q2).
#[tokio::test]
async fn a_login_ask_is_taken_only_while_asks_are_open_and_has_its_own_cap() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let gone = json!({"accepted": false, "reason": "gone"});
    assert_eq!(
        post(&app, &token, login_body(1, 0)).await.1,
        gone,
        "the role off"
    );
    logins_save(&app, &cookie, id, &[("section", "apps"), ("on", "on")]).await;
    assert_eq!(
        post(&app, &token, login_body(1, 0)).await.1,
        gone,
        "no sites"
    );
    login_role(&app, &cookie, id, &token).await;
    logins_save(&app, &cookie, id, &[("section", "asks")]).await;
    assert_eq!(
        post(&app, &token, login_body(1, 0)).await.1,
        gone,
        "asks off"
    );
    logins_save(&app, &cookie, id, &[("section", "asks"), ("asks", "on")]).await;
    let mut both = login_body(2, 0);
    both["group_id"] = json!(1);
    assert_eq!(post(&app, &token, both).await.0, StatusCode::BAD_REQUEST);
    let taken = json!({"accepted": true});
    for n in 10..13 {
        assert_eq!(
            post(&app, &token, body(n, 0)).await.1,
            taken,
            "screen time {n}"
        );
    }
    assert_eq!(post(&app, &token, login_request()).await.1, taken);
    for n in 20..22 {
        assert_eq!(
            post(&app, &token, login_body(n, 0)).await.1,
            taken,
            "login {n}"
        );
    }
    let capped = json!({"accepted": false, "reason": "capped"});
    assert_eq!(post(&app, &token, login_body(30, 0)).await.1, capped);
    assert_eq!(post(&app, &token, body(31, 0)).await.1, capped);
    assert_eq!(count(&app, id).await, 3, "screen time's three");
}

/// §4, §6: the card (`#ask-login`, "10 min · Nei") beside screen time's; "10 min" is a grant and a `yes` row in one
/// go (the event's params name the answer), landing on #quick; the policy's `mode` and `login_answer`
/// (`policy_login_yes`); 30 minutes is a 400, and 10 isn't screen time's; "Nei" is `policy_login_no`; with asks off the
/// card is gone and a stale card's post is "no longer open".
#[tokio::test]
async fn the_login_card_and_its_answers() {
    let contract = contract();
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie_as("mamma", "Mamma").await;
    let (id, token) = app.enrolled_device("Anna").await;
    login_role(&app, &cookie, id, &token).await;
    post(&app, &token, login_request()).await;
    post(&app, &token, body(1, 0)).await;
    let page = format!("/devices/{id}");
    let html = app.get_page(&page, &cookie).await.text();
    assert_eq!(html.matches("class=\"ask-card\"").count(), 2);
    let card = &html[html.find("<section id=\"ask-login\"").expect("#ask-login")..];
    let card = &card[..card.find("</section>").unwrap()];
    assert!(card.contains("Anna asks to log in"), "{card}");
    assert!(
        card.contains("value=\"10\"")
            && card.contains("value=\"no\"")
            && !card.contains("value=\"30\""),
        "{card}"
    );
    super::settings_pages::check_forms(&page, &html);
    assert_eq!(
        answer(&app, &cookie, id, LRID, "30").await.status,
        StatusCode::BAD_REQUEST
    );
    assert_eq!(
        answer(&app, &cookie, id, &format!("{:032x}", 1), "10")
            .await
            .status,
        StatusCode::BAD_REQUEST
    );
    let res = answer(&app, &cookie, id, LRID, "10").await;
    assert_redirect(
        &res,
        &format!("/devices/{id}?done=login_opened"),
        Some("quick"),
    );
    assert_eq!(
        answer_row(&app, id, LRID).await,
        Some(("yes".to_string(), None))
    );
    let params = params_of(&app, LRID).await;
    assert_eq!(
        (params["answer"].as_str(), params["minutes"].as_i64()),
        (Some("yes"), Some(10))
    );
    let policy = app.policy(&token).await;
    assert_login_served(&contract, "policy_login_yes", &policy["time_policy"]);
    assert_eq!(policy["login_browser"]["mode"]["minutes"], json!(10));
    assert!(
        policy["time_policy"].get("answer").is_none(),
        "screen time's stays open"
    );

    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie_as("pappa", "Pappa").await;
    let (id, token) = app.enrolled_device("Anna").await;
    login_role(&app, &cookie, id, &token).await;
    post(&app, &token, login_request()).await;
    assert!(
        answer(&app, &cookie, id, LRID, "no")
            .await
            .status
            .is_redirection()
    );
    let policy = app.policy(&token).await;
    assert_login_served(&contract, "policy_login_no", &policy["time_policy"]);
    assert_eq!(policy["login_browser"]["mode"], Value::Null);
    // Asks off: no card, and a stale card's post is "no longer open".
    post(&app, &token, login_body(5, 0)).await;
    logins_save(&app, &cookie, id, &[("section", "asks")]).await;
    let html = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    assert!(!html.contains("id=\"ask-login\""));
    let res = answer(&app, &cookie, id, &format!("{:032x}", 5), "10").await;
    assert_redirect(
        &res,
        &format!("/devices/{id}?done=request_gone"),
        Some("quick"),
    );
}

/// §4, §6: no group without a site; "Åpne nå" answers the open login ask (`yes`, the grant's minutes) and lands on
/// `#logins-mode`; the row turns "Open until"; a second open leaves one live grant; the row is "Åpne nå" again once the
/// phone reports the grant spent and ended; Avslutt ends it and the answer loses its minutes (`policy_login_ended`);
/// the asks switch lands on its anchor and reaches the policy.
#[tokio::test]
async fn open_now_and_end_on_the_innlogging_page() {
    let contract = contract();
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie_as("mamma", "Mamma").await;
    let (id, token) = app.enrolled_device("Anna").await;
    let page = format!("/devices/{id}/logins");
    logins_save(&app, &cookie, id, &[("section", "apps"), ("on", "on")]).await;
    let html = app.get_page(&page, &cookie).await.text();
    assert!(!html.contains("id=\"logins-mode\""), "no site, no group");
    login_role(&app, &cookie, id, &token).await;
    post(&app, &token, login_request()).await;
    let html = app.get_page(&page, &cookie).await.text();
    assert!(
        html.contains("data-mode-open") && html.contains("id=\"logins-asks\""),
        "{html}"
    );
    super::settings_pages::check_forms(&page, &html);
    let open = [("section", "mode"), ("action", "open")];
    let res = logins_save(&app, &cookie, id, &open).await;
    assert_redirect(&res, &page, Some("logins-mode"));
    app.assert_lands(&res, &cookie).await;
    assert_login_served(
        &contract,
        "policy_login_yes",
        &app.policy(&token).await["time_policy"],
    );
    let html = app.get_page(&page, &cookie).await.text();
    assert!(
        html.contains("data-row=\"mode-open\"") && html.contains("Open until"),
        "{html}"
    );
    // A second open: one live grant, the newest.
    logins_save(&app, &cookie, id, &open).await;
    let live: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM login_grants WHERE device_id = ? \
         AND datetime(until_at) > datetime('now')",
    )
    .bind(id)
    .fetch_one(&app.db)
    .await
    .unwrap();
    assert_eq!(live, 1);
    assert_eq!(
        app.policy(&token).await["login_browser"]["mode"]["grant"],
        json!(2)
    );
    // The phone reports grant 2 spent and ended (a reboot, say): "Åpne nå" again.
    app.post_status(
        &token,
        json!({"login_browser": {"package": "com.android.chrome", "state": "on",
               "mode_spent": {"grant": 2, "ended": true}}}),
    )
    .await;
    assert!(
        app.get_page(&page, &cookie)
            .await
            .text()
            .contains("data-mode-open")
    );
    let res = logins_save(&app, &cookie, id, &[("section", "mode"), ("action", "end")]).await;
    assert_redirect(&res, &page, Some("logins-mode"));
    let policy = app.policy(&token).await;
    assert_eq!(policy["login_browser"]["mode"], Value::Null);
    assert_login_served(&contract, "policy_login_ended", &policy["time_policy"]);
    let res = logins_save(&app, &cookie, id, &[("section", "asks")]).await;
    assert_redirect(&res, &page, Some("logins-asks"));
    app.assert_lands(&res, &cookie).await;
    assert_eq!(
        app.policy(&token).await["login_browser"]["asks"],
        json!(false)
    );
}

/// Code QA L3: asks turned off (or the role off) closes the open login ask - no card, its row `superseded`. L4: a
/// login ask's "Nei" logs its own security line. Nit c: "Åpne nå" refused (no site) lands on `#logins-apps`, and with
/// no ready report on the group's heading - anchors the answer renders.
#[tokio::test]
async fn asks_off_closes_the_login_ask_and_its_no_has_its_own_line() {
    let app = TestApp::new().await;
    steady_zone(&app).await;
    let cookie = app.admin_cookie_as("pappa", "Pappa").await;
    let (id, token) = app.enrolled_device("Anna").await;
    login_role(&app, &cookie, id, &token).await;
    post(&app, &token, login_request()).await;
    logins_save(&app, &cookie, id, &[("section", "asks")]).await;
    assert_eq!(
        answer_row(&app, id, LRID).await,
        Some(("superseded".to_string(), None))
    );
    logins_save(&app, &cookie, id, &[("section", "asks"), ("asks", "on")]).await;
    post(&app, &token, login_body(7, 0)).await;
    let no = format!("{:032x}", 7);
    assert!(
        answer(&app, &cookie, id, &no, "no")
            .await
            .status
            .is_redirection()
    );
    let lines: Vec<String> =
        sqlx::query_scalar("SELECT event_type FROM security_events ORDER BY id")
            .fetch_all(&app.db)
            .await
            .unwrap();
    assert!(lines.iter().any(|l| l == "login_request_no"), "{lines:?}");
    assert!(!lines.iter().any(|l| l == "time_request_no"), "{lines:?}");

    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _token) = app.enrolled_device("Anna").await;
    let page = format!("/devices/{id}/logins");
    logins_save(&app, &cookie, id, &[("section", "apps"), ("on", "on")]).await;
    let open = [("section", "mode"), ("action", "open")];
    let res = logins_save(&app, &cookie, id, &open).await;
    assert_redirect(&res, &page, Some("logins-apps"));
    app.assert_lands(&res, &cookie).await;
    logins_save(
        &app,
        &cookie,
        id,
        &[
            ("section", "site"),
            ("action", "add"),
            ("entry", "login.example"),
        ],
    )
    .await;
    let res = logins_save(&app, &cookie, id, &open).await;
    assert_redirect(&res, &page, Some("logins-child"));
    app.assert_lands(&res, &cookie).await;
}
