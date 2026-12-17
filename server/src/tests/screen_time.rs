//! Design 161: the screen time history - the phone's `POST /api/devices/screen-time`, today's running value on the
//! newest status row, retention, the Week card and the kid's switch - on Device › Screen Time since design 163, with
//! its Today group and the old Monday links' redirect.

use axum::body::Body;
use axum::http::{Method, Request, StatusCode, header};
use chrono::{Duration, NaiveDate};
use serde_json::{Value, json};

use super::TestApp;

fn contract() -> Value {
    serde_json::from_str(
        &std::fs::read_to_string(crate::contracts::path("core/screen_time.json")).unwrap(),
    )
    .unwrap()
}

async fn today(app: &TestApp) -> NaiveDate {
    crate::screen_time::server_today(&app.db).await
}

fn date(day: NaiveDate) -> String {
    day.format("%Y-%m-%d").to_string()
}

/// A day of `total_s` with one app.
fn day(on: NaiveDate, total_s: i64) -> Value {
    json!({"day": date(on), "total_s": total_s, "groups": [],
           "apps": [{"pkg": "org.example.game", "label": "Game", "s": total_s / 2}],
           "other_s": total_s - total_s / 2})
}

async fn post(app: &TestApp, token: &str, body: Value) -> super::TestResponse {
    app.request(
        Method::POST,
        "/api/devices/screen-time",
        Some(token),
        Some(body),
    )
    .await
}

async fn stored(app: &TestApp, id: i64) -> Vec<(String, i64)> {
    sqlx::query_as("SELECT day, total_s FROM screen_time_days WHERE device_id = ? ORDER BY day")
        .bind(id)
        .fetch_all(&app.db)
        .await
        .unwrap()
}

/// A post stores and answers per day, in its order; a resent day replaces; a mixed post stores the good days; a body
/// that isn't JSON or has no days is a 400.
#[tokio::test]
async fn days_are_stored_and_answered_per_day() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Testtelefon").await;
    let today = today(&app).await;
    let yesterday = today - Duration::days(1);
    let old = today - Duration::days(20);
    let res = post(
        &app,
        &token,
        json!({"days": [day(yesterday, 3600), day(old, 600), {"day": "nope"}]}),
    )
    .await;
    assert_eq!(res.status, StatusCode::OK, "{}", res.text());
    assert_eq!(
        res.json(),
        json!({"days": [
            {"day": date(yesterday), "stored": true},
            {"day": date(old), "stored": false, "reason": "too_old"},
            {"day": "nope", "stored": false, "reason": "invalid"}
        ]})
    );
    assert_eq!(stored(&app, id).await, [(date(yesterday), 3600)]);
    // Resent: the newer count replaces.
    let res = post(&app, &token, json!({"days": [day(yesterday, 4200)]})).await;
    assert_eq!(res.json()["days"][0]["stored"], true);
    assert_eq!(stored(&app, id).await, [(date(yesterday), 4200)]);
    for body in [json!({"days": []}), json!({"nope": 1})] {
        assert_eq!(
            post(&app, &token, body).await.status,
            StatusCode::BAD_REQUEST
        );
    }
    let raw = Request::builder()
        .method(Method::POST)
        .uri("/api/devices/screen-time")
        .header(header::AUTHORIZATION, format!("Bearer {token}"))
        .body(Body::from("not json"))
        .unwrap();
    assert_eq!(app.send(raw).await.status, StatusCode::BAD_REQUEST);
}

/// §5: eight worst-case days padded to exactly the cap are taken; one byte more is a 413.
#[tokio::test]
async fn the_worst_case_body_fits_and_one_byte_more_is_413() {
    let app = TestApp::new().await;
    let (_, token) = app.enrolled_device("Testtelefon").await;
    let today = today(&app).await;
    let mut worst = contract()["limits"]["worst_day"].clone();
    let days: Vec<Value> = (1..=8)
        .map(|n| {
            worst["day"] = json!(date(today - Duration::days(n)));
            worst.clone()
        })
        .collect();
    let compact = json!({ "days": days }).to_string();
    assert!(
        compact.len() < crate::screen_time::BODY_LIMIT,
        "{}",
        compact.len()
    );
    let send = |len: usize| {
        let mut body = compact.clone();
        body.push_str(&" ".repeat(len - compact.len()));
        Request::builder()
            .method(Method::POST)
            .uri("/api/devices/screen-time")
            .header(header::AUTHORIZATION, format!("Bearer {token}"))
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(body))
            .unwrap()
    };
    let res = app.send(send(crate::screen_time::BODY_LIMIT)).await;
    assert_eq!(res.status, StatusCode::OK, "{}", res.text());
    let answers = res.json()["days"].as_array().unwrap().clone();
    assert_eq!(answers.len(), 8);
    assert!(answers.iter().all(|a| a["stored"] == true), "{answers:?}");
    let res = app.send(send(crate::screen_time::BODY_LIMIT + 1)).await;
    assert_eq!(res.status, StatusCode::PAYLOAD_TOO_LARGE);
}

/// D25, §6: today's value is kept on the newest status row and cleared from the older; a bad one is dropped and the
/// report kept.
#[tokio::test]
async fn today_lives_on_the_newest_row() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Testtelefon").await;
    let today = today(&app).await;
    app.post_status(&token, json!({"screen_today": day(today, 600)}))
        .await;
    app.post_status(&token, json!({"screen_today": day(today, 1200)}))
        .await;
    let rows: Vec<Option<String>> = sqlx::query_scalar(
        "SELECT screen_today_json FROM device_status WHERE device_id = ? ORDER BY id",
    )
    .bind(id)
    .fetch_all(&app.db)
    .await
    .unwrap();
    assert_eq!(rows.len(), 2);
    assert_eq!(rows[0], None);
    let newest: Value = serde_json::from_str(rows[1].as_deref().unwrap()).unwrap();
    assert_eq!(newest["total_s"], 1200);
    // Over 39 hours: dropped, the report stored all the same.
    app.post_status(&token, json!({"screen_today": day(today, 140_401)}))
        .await;
    let rows: Vec<Option<String>> = sqlx::query_scalar(
        "SELECT screen_today_json FROM device_status WHERE device_id = ? ORDER BY id",
    )
    .bind(id)
    .fetch_all(&app.db)
    .await
    .unwrap();
    assert_eq!(rows, [None, None, None]);
}

/// §6: the days of the current week and the 12 whole weeks before it stay; older ones go.
#[tokio::test]
async fn retention_keeps_twelve_weeks() {
    let app = TestApp::new().await;
    let (id, _) = app.enrolled_device("Testtelefon").await;
    let monday = crate::screen_time::monday_of(today(&app).await);
    let kept = monday - Duration::weeks(12);
    let gone = kept - Duration::days(1);
    for d in [kept, gone] {
        sqlx::query(
            "INSERT INTO screen_time_days (device_id, day, total_s, other_s) VALUES (?, ?, 60, 60)",
        )
        .bind(id)
        .bind(date(d))
        .execute(&app.db)
        .await
        .unwrap();
    }
    let pruned = crate::retention::prune(&app.db).await;
    assert_eq!(pruned.screen_time_days, 1);
    assert_eq!(stored(&app, id).await, [(date(kept), 60)]);
}

fn card(html: &str) -> String {
    let start = html.find(r#"<section id="screen-week""#).expect("the card");
    let end = html[start..].find("</section>").unwrap() + start;
    html[start..end].to_string()
}

/// §7.1: nothing yet says so in grey; usage access off is the step's own line at the card; a missing day is "–"; the
/// card's ‹ stops at the oldest week with a row; a tapped day's line.
#[tokio::test]
async fn the_card_states() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Testtelefon").await;
    // Enrolled a month ago: the card's ‹ stops at the oldest week with a row, not at the enrolment.
    sqlx::query("UPDATE devices SET enrolled_at = datetime('now', '-30 days') WHERE id = ?")
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    let page = format!("/devices/{id}/screen-time");
    let html = card(&app.get_page(&page, &cookie).await.text());
    assert!(html.contains("No data yet"), "{html}");
    assert!(!html.contains("data-setup-warning"), "{html}");

    // Usage access off: the step's line and its link, nothing else.
    app.post_status(
        &token,
        json!({"setup": {"device_owner": true, "usage_access": false}}),
    )
    .await;
    let html = card(&app.get_page(&page, &cookie).await.text());
    assert!(
        html.contains(r#"data-setup-warning="usage_access""#),
        "{html}"
    );
    assert!(html.contains("App usage data is off"), "{html}");

    // Last week: Monday, Tuesday and Thursday counted; the other days missing.
    let monday = crate::screen_time::monday_of(today(&app).await) - Duration::days(7);
    let res = post(
        &app,
        &token,
        json!({"days": [day(monday, 3600), day(monday + Duration::days(1), 7200), day(monday + Duration::days(3), 5400)]}),
    )
    .await;
    assert_eq!(res.status, StatusCode::OK);
    let week = format!("{page}?st_week={}", date(monday));
    let html = card(&app.get_page(&week, &cookie).await.text());
    assert!(html.contains("Last week"), "{html}");
    // Its links stay on this page (design 163 §3.3).
    assert!(html.contains(&format!("href=\"{page}?st_week=")), "{html}");
    assert!(html.contains("1\u{a0}h 30\u{a0}min"), "the average: {html}");
    assert!(html.contains("Total 4\u{a0}h 30\u{a0}min"), "{html}");
    // Wednesday and Friday to Sunday: "–" each.
    assert_eq!(html.matches("st-missing").count(), 4, "{html}");
    assert!(html.contains(": not counted"), "{html}");
    assert!(html.contains("Game"), "{html}");
    // ‹ stops here: no row before this week.
    assert!(!html.contains(r#"aria-label="Week before""#), "{html}");
    assert!(html.contains(r#"aria-label="Week after""#), "{html}");
    // A tapped day: its own line, and the same bar again clears it.
    let tapped = format!("{week}&st_day={}", date(monday + Duration::days(1)));
    let html = card(&app.get_page(&tapped, &cookie).await.text());
    assert!(html.contains("data-st-line>Tuesday"), "{html}");
    assert!(html.contains("st-selected"), "{html}");
    // This week: ‹ goes back to last week.
    let html = card(&app.get_page(&page, &cookie).await.text());
    assert!(html.contains(r#"aria-label="Week before""#), "{html}");
    assert!(!html.contains(r#"aria-label="Week after""#), "{html}");
}

/// §7.2: For the Child's switch (design 163 D9) is off by default, saves at its group and reaches the policy.
#[tokio::test]
async fn the_kid_switch_lands_at_its_group() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Testtelefon").await;
    assert_eq!(
        app.policy(&token).await["launcher_ui"]["screen_time_kid"],
        false
    );
    let html = app
        .get_page(&format!("/devices/{id}/screen-time"), &cookie)
        .await
        .text();
    assert_eq!(
        super::input_checked(&html, "screen_time_kid", "on"),
        Some(false)
    );
    assert!(super::autosaves(&html, "screen_time_kid"));
    let res = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/screen-week/kid"),
            Some(&cookie),
            &[("screen_time_kid", "on")],
        )
        .await;
    assert_eq!(
        res.location(),
        Some(format!("/devices/{id}/screen-time#for-child").as_str())
    );
    app.assert_lands(&res, &cookie).await;
    assert_eq!(
        app.policy(&token).await["launcher_ui"]["screen_time_kid"],
        true
    );
    let res = app
        .request_form(
            Method::POST,
            "/devices/999999/screen-week/kid",
            Some(&cookie),
            &[],
        )
        .await;
    assert_eq!(res.status, StatusCode::NOT_FOUND);
}

/// D18: "Screen time each Monday" on Notify Me About, on by default, saved like the others.
#[tokio::test]
async fn notify_me_about_has_the_monday_switch() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let html = app
        .get_page("/notifications/settings", &cookie)
        .await
        .text();
    assert!(html.contains("Screen time each Monday"), "{html}");
    assert_eq!(
        super::input_checked(&html, "push_screen_week", "on"),
        Some(true)
    );
    let res = app
        .request_form(
            Method::POST,
            "/notifications/settings",
            Some(&cookie),
            &[("push_zones", "on")],
        )
        .await;
    assert_eq!(res.status, StatusCode::SEE_OTHER);
    let html = app
        .get_page("/notifications/settings", &cookie)
        .await
        .text();
    assert_eq!(
        super::input_checked(&html, "push_screen_week", "on"),
        Some(false)
    );
}

/// Code QA M1, M2: a group seen only in today's running value is named by the phone's groups; a running value from a
/// row that isn't fresh is no "today" at all.
#[tokio::test]
async fn todays_group_is_named_and_a_stale_today_is_not_shown() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Testtelefon").await;
    let group: i64 = sqlx::query_scalar(
        "INSERT INTO app_groups (device_id, name, apps_json, days_json) \
         VALUES (?, 'Spill', '[\"org.example.game\"]', '[null,null,null,null,null,null,null]') RETURNING id",
    )
    .bind(id)
    .fetch_one(&app.db)
    .await
    .unwrap();
    let mut today_value = day(today(&app).await, 1200);
    today_value["groups"] = json!([{"id": group, "s": 600}]);
    app.post_status(&token, json!({"screen_today": today_value}))
        .await;
    let page = format!("/devices/{id}/screen-time");
    let html = card(&app.get_page(&page, &cookie).await.text());
    assert!(html.contains("st-dot st-tone-1"), "{html}");
    assert!(
        html.contains("Spill"),
        "the legend and the list name it: {html}"
    );
    // The newest row three hours old: its running value is no longer today.
    sqlx::query(
        "UPDATE device_status SET reported_at = datetime('now', '-3 hours') WHERE device_id = ?",
    )
    .bind(id)
    .execute(&app.db)
    .await
    .unwrap();
    let html = card(&app.get_page(&page, &cookie).await.text());
    assert!(html.contains("No data yet"), "{html}");
}

/// Design 163 §3.3, D3: Screen Time's groups in order, and Today's one row - "Left" with a limit (its extra minutes
/// under it), "Used up" once reached, "Used" without one; no Today without a count for today.
#[tokio::test]
async fn the_page_and_its_today() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Telefon 1").await;
    let page = format!("/devices/{id}/screen-time");
    let html = app.get_page(&page, &cookie).await.text();
    assert!(
        html.contains("<h1 class=\"page-title\">Screen Time</h1>"),
        "{html}"
    );
    assert!(html.contains(&format!("<a class=\"nav-back\" href=\"/devices/{id}\">")));
    assert!(!html.contains(r#"<section id="today""#), "no count yet");
    let today_of = |html: &str| {
        let start = html.find(r#"<section id="today""#).expect("Today");
        html[start..start + html[start..].find("</section>").unwrap()].to_string()
    };
    // Phone Setup's zone set: the report's day is the page's today.
    sqlx::query("UPDATE provisioning_settings SET time_zone = 'UTC' WHERE id = 1")
        .execute(&app.db)
        .await
        .unwrap();
    let day = date(today(&app).await);
    let state = |used: i64, budget: Option<i64>, extra: i64| {
        json!({"time_state": {"day": day, "used_minutes": used, "budget_minutes": budget,
            "extra_minutes": extra, "active_rule_id": null, "active_rule_name": null, "calls_blocked": false,
            "lock_reason": "NONE", "lifts_active": []}})
    };
    for (used, budget, extra, label, value) in [
        (35, Some(90), 30, ">Left<", ">55\u{a0}min<"),
        (90, Some(90), 0, ">Left<", ">Used up<"),
        (40, None, 0, ">Used<", ">40\u{a0}min<"),
    ] {
        app.post_status(&token, state(used, budget, extra)).await;
        let html = app.get_page(&page, &cookie).await.text();
        let today = today_of(&html);
        assert!(
            today.contains(label) && today.contains(value),
            "{value}: {today}"
        );
        assert_eq!(today.matches("data-row=").count(), 1, "one row: {today}");
        assert_eq!(
            today.contains("Includes 30\u{a0}min extra"),
            extra > 0,
            "{today}"
        );
        let order: Vec<usize> = ["today", "screen-week", "screen-time", "groups", "for-child"]
            .iter()
            .map(|g| html.find(&format!("<section id=\"{g}\"")).expect(g))
            .collect();
        assert!(order.windows(2).all(|w| w[0] < w[1]), "{order:?}");
    }
    // Nothing used and no limit: no count, no Today.
    app.post_status(&token, state(0, None, 0)).await;
    let html = app.get_page(&page, &cookie).await.text();
    assert!(!html.contains(r#"<section id="today""#), "{html}");
}

/// Design 163 D6: an old Monday link to the summary lands on Screen Time's week (303, the query kept; the browser keeps
/// `#screen-week`); the summary itself has no card.
#[tokio::test]
async fn an_old_monday_link_lands_on_the_week() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Telefon 1").await;
    let res = app
        .get_page(
            &format!("/devices/{id}?st_week=2026-10-12&st_day=2026-10-13"),
            &cookie,
        )
        .await;
    assert_eq!(res.status, StatusCode::SEE_OTHER);
    assert_eq!(
        res.location(),
        Some(format!("/devices/{id}/screen-time?st_week=2026-10-12&st_day=2026-10-13").as_str())
    );
    // A value is passed on encoded, never as a second parameter (code QA L5).
    let res = app
        .get_page(
            &format!("/devices/{id}?st_week=2026-10-12%26x%3D1"),
            &cookie,
        )
        .await;
    assert_eq!(res.status, StatusCode::SEE_OTHER);
    assert_eq!(
        res.location(),
        Some(format!("/devices/{id}/screen-time?st_week=2026-10-12%26x%3D1").as_str())
    );
    // `st_day` alone is no week link: the summary.
    for page in [
        format!("/devices/{id}?st_day=2026-10-13"),
        format!("/devices/{id}"),
    ] {
        let res = app.get_page(&page, &cookie).await;
        assert_eq!(res.status, StatusCode::OK, "{page}");
        assert!(!res.text().contains(r#"<section id="screen-week""#));
    }
}
