//! Design 167, Følg: the session's start and Stop (one live a phone, Off refused and ending it), the policy's
//! `location_policy.follow` (absent without one), the phone's batches (`POST /api/devices/follow`: its own sessions
//! only, the window, the 24 h after, Off stores nothing), the start's push once per session, `follow.json`'s points
//! by row id, the Locate row, and the shared contract `contracts/core/location_follow.json`.

use axum::http::{Method, StatusCode};
use chrono::{Duration, Utc};
use serde_json::{Value, json};

use super::TestApp;

const CONTRACT: &str = crate::contracts::contract!("core/location_follow.json");

fn contract() -> Value {
    serde_json::from_str(CONTRACT).unwrap()
}

async fn count(app: &TestApp, sql: &str) -> i64 {
    sqlx::query_scalar(sql).fetch_one(&app.db).await.unwrap()
}

async fn set_mode(app: &TestApp, device: i64, mode: &str) {
    sqlx::query("UPDATE device_policy SET location_mode = ? WHERE device_id = ?")
        .bind(mode)
        .bind(device)
        .execute(&app.db)
        .await
        .unwrap();
}

async fn start(app: &TestApp, cookie: &str, device: i64, minutes: &str) -> super::TestResponse {
    app.request_form(
        Method::POST,
        &format!("/devices/{device}/follow"),
        Some(cookie),
        &[("minutes", minutes)],
    )
    .await
}

async fn session_id(app: &TestApp, device: i64) -> i64 {
    sqlx::query_scalar(
        "SELECT id FROM location_follows WHERE device_id = ? ORDER BY id DESC LIMIT 1",
    )
    .bind(device)
    .fetch_one(&app.db)
    .await
    .unwrap()
}

/// The contract's batch for `session`, its fixes' ages as the contract has them.
fn batch(session: i64) -> Value {
    let mut batch = contract()["batch"].clone();
    batch["session"] = json!(session);
    batch
}

async fn post_batch(app: &TestApp, token: &str, body: Value) -> super::TestResponse {
    app.request(Method::POST, "/api/devices/follow", Some(token), Some(body))
        .await
}

async fn fixes(app: &TestApp, device: i64) -> i64 {
    sqlx::query_scalar("SELECT COUNT(*) FROM device_locations WHERE device_id = ?")
        .bind(device)
        .fetch_one(&app.db)
        .await
        .unwrap()
}

/// Moves the phone's session back by `minutes` (its start and end), as if it had run that long ago.
async fn shift(app: &TestApp, session: i64, minutes: i64) {
    let moved = |at: String| {
        let t = crate::display_time::parse_db_utc(&at).unwrap() - Duration::minutes(minutes);
        crate::zones::instant(t)
    };
    let (started, until): (String, String) =
        sqlx::query_as("SELECT started_at, until_at FROM location_follows WHERE id = ?")
            .bind(session)
            .fetch_one(&app.db)
            .await
            .unwrap();
    sqlx::query("UPDATE location_follows SET started_at = ?, until_at = ? WHERE id = ?")
        .bind(moved(started))
        .bind(moved(until))
        .bind(session)
        .execute(&app.db)
        .await
        .unwrap();
}

/// Start lands on the row, the policy serves the session in the contract's shape, the push goes once to every parent,
/// a second press changes nothing, Stop by another parent ends it, and the key is absent again.
#[tokio::test]
async fn start_serve_push_and_stop() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let other = app.admin_cookie_as("parent2", "Pappa").await;
    let (id, token) = app.enrolled_device("Telefon 1").await;

    let policy = app.policy(&token).await;
    assert_eq!(policy["location_policy"], contract()["policy_none"]);
    assert!(
        policy["location_policy"].get("follow").is_none(),
        "absent, never null"
    );

    assert_eq!(
        start(&app, &cookie, id, "45").await.status,
        StatusCode::BAD_REQUEST
    );
    let res = start(&app, &cookie, id, "30").await;
    super::assert_redirect(
        &res,
        &format!("/devices/locate?device={id}"),
        Some("follow"),
    );
    app.assert_lands(&res, &cookie).await;
    let session = session_id(&app, id).await;

    let served = app.policy(&token).await["location_policy"].clone();
    let follow = served["follow"].as_object().unwrap();
    let mut keys: Vec<&String> = follow.keys().collect();
    keys.sort();
    let wanted = contract()["policy"]["follow"].clone();
    let mut wanted_keys: Vec<&String> = wanted.as_object().unwrap().keys().collect();
    wanted_keys.sort();
    assert_eq!(keys, wanted_keys);
    assert_eq!(follow["id"], json!(session));
    let left = follow["until_ms"].as_i64().unwrap() - Utc::now().timestamp_millis();
    assert!((29 * 60_000..=30 * 60_000).contains(&left), "{left}");

    // Two presses, one session and one push (the key is the session's id).
    let again = start(&app, &other, id, "10").await;
    super::assert_redirect(
        &again,
        &format!("/devices/locate?device={id}"),
        Some("follow"),
    );
    assert_eq!(
        count(&app, "SELECT COUNT(*) FROM location_follows").await,
        1
    );
    let told = super::told_events(&app, id, crate::i18n::Lang::Nb).await;
    let follows: Vec<_> = told.iter().filter(|e| e.0 == "location_follow").collect();
    assert_eq!(follows.len(), 1, "{told:?}");
    assert_eq!(follows[0].1, "parent følger Telefon 1s mobil i 30 min");
    assert_eq!(
        count(
            &app,
            "SELECT COUNT(*) FROM security_events WHERE event_type = 'location_follow_started'"
        )
        .await,
        1
    );

    // Stop by the other parent.
    let stopped = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/follow/stop"),
            Some(&other),
            &[],
        )
        .await;
    super::assert_redirect(
        &stopped,
        &format!("/devices/locate?device={id}"),
        Some("follow"),
    );
    app.assert_lands(&stopped, &other).await;
    assert!(
        app.policy(&token).await["location_policy"]
            .get("follow")
            .is_none()
    );
    assert_eq!(
        count(
            &app,
            "SELECT COUNT(*) FROM security_events WHERE event_type = 'location_follow_stopped'"
        )
        .await,
        1
    );
    // After the end one tap starts a new one - a push of its own.
    start(&app, &cookie, id, "10").await;
    assert_ne!(session_id(&app, id).await, session);
    let told = super::told_events(&app, id, crate::i18n::Lang::En).await;
    assert_eq!(told.iter().filter(|e| e.0 == "location_follow").count(), 2);
}

/// Q1: no Følg while Off - the start answers 400, and a switch to Off ends a live session (the key absent).
#[tokio::test]
async fn off_refuses_and_ends() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Telefon 1").await;
    set_mode(&app, id, "off").await;
    let refused = start(&app, &cookie, id, "10").await;
    assert_eq!(refused.status, StatusCode::BAD_REQUEST);
    assert_eq!(refused.text(), "Location is off for this phone.");
    assert_eq!(
        count(&app, "SELECT COUNT(*) FROM location_follows").await,
        0
    );
    // No row on the page under Off.
    let page = app
        .get_page(&format!("/devices/locate?device={id}"), &cookie)
        .await;
    assert!(!page.text().contains("id=\"follow\""));

    set_mode(&app, id, "on_request").await;
    start(&app, &cookie, id, "60").await;
    assert!(app.policy(&token).await["location_policy"]["follow"].is_object());
    let res = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/location-policy"),
            Some(&cookie),
            &[("mode", "off")],
        )
        .await;
    assert_eq!(res.status, StatusCode::SEE_OTHER);
    assert!(
        app.policy(&token).await["location_policy"]
            .get("follow")
            .is_none()
    );
    // Ended, then erased with the location history by Off's prune.
    assert_eq!(
        count(&app, "SELECT COUNT(*) FROM location_follows").await,
        0
    );
}

/// The route: the contract's batch stored and answered `on`; another phone's session 404 `over`; Off stores nothing;
/// a late fix inside the window after the end is stored and answered `over`; past 24 h nothing; bad bodies 400.
#[tokio::test]
async fn the_batches() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Telefon 1").await;
    let (other, other_token) = app.enrolled_device("Telefon 2").await;
    start(&app, &cookie, id, "30").await;
    let session = session_id(&app, id).await;

    let res = post_batch(&app, &token, batch(session)).await;
    assert_eq!(res.status, StatusCode::OK, "{}", res.text());
    let answer = res.json();
    let mut keys: Vec<String> = answer.as_object().unwrap().keys().cloned().collect();
    keys.sort();
    let mut wanted: Vec<String> = contract()["answer_on"]
        .as_object()
        .unwrap()
        .keys()
        .cloned()
        .collect();
    wanted.sort();
    assert_eq!(keys, wanted);
    assert_eq!(answer["state"], "on");
    assert_eq!(fixes(&app, id).await, 2);
    let seen: Option<String> =
        sqlx::query_scalar("SELECT phone_seen_at FROM location_follows WHERE id = ?")
            .bind(session)
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert!(seen.is_some());
    // The same batch again stores nothing twice.
    post_batch(&app, &token, batch(session)).await;
    assert_eq!(fixes(&app, id).await, 2);
    // Searching.
    let mut searching = contract()["batch_searching"].clone();
    searching["session"] = json!(session);
    assert_eq!(
        post_batch(&app, &token, searching).await.json()["state"],
        "on"
    );

    // Another phone's session: 404 over, nothing stored for either.
    let res = post_batch(&app, &other_token, batch(session)).await;
    assert_eq!(res.status, StatusCode::NOT_FOUND);
    assert_eq!(res.json(), contract()["answer_over"]);
    assert_eq!(fixes(&app, other).await, 0);

    // Bodies that don't read, or too many fixes.
    let res = post_batch(&app, &token, json!({"fixes": []})).await;
    assert_eq!(res.status, StatusCode::BAD_REQUEST);
    let mut many = batch(session);
    let one = many["fixes"][0].clone();
    many["fixes"] = Value::Array(vec![one; 21]);
    assert_eq!(
        post_batch(&app, &token, many).await.status,
        StatusCode::BAD_REQUEST
    );

    // Off stores nothing (the session still answers: Off's own end is the PWA's).
    set_mode(&app, id, "off").await;
    let mut fresh = batch(session);
    fresh["fixes"][0]["age_ms"] = json!(1000);
    fresh["fixes"][0]["latitude"] = json!(0.0031);
    fresh["fixes"].as_array_mut().unwrap().truncate(1);
    post_batch(&app, &token, fresh.clone()).await;
    assert_eq!(fixes(&app, id).await, 2);
    set_mode(&app, id, "on_request").await;

    // After the end: a queued fix captured inside the window is stored, the answer `over`.
    shift(&app, session, 40).await;
    let mut late = batch(session);
    late["fixes"].as_array_mut().unwrap().truncate(1);
    late["fixes"][0]["latitude"] = json!(0.0041);
    late["fixes"][0]["age_ms"] = json!(12 * 60_000);
    let res = post_batch(&app, &token, late).await;
    assert_eq!(res.json(), contract()["answer_over"]);
    assert_eq!(fixes(&app, id).await, 3);
    // One captured after the window's edge isn't.
    let mut outside = batch(session);
    outside["fixes"].as_array_mut().unwrap().truncate(1);
    outside["fixes"][0]["latitude"] = json!(0.0051);
    outside["fixes"][0]["age_ms"] = json!(60_000);
    post_batch(&app, &token, outside).await;
    assert_eq!(fixes(&app, id).await, 3);
    // Past 24 h: over, nothing stored.
    shift(&app, session, 24 * 60).await;
    let mut old = batch(session);
    old["fixes"].as_array_mut().unwrap().truncate(1);
    old["fixes"][0]["latitude"] = json!(0.0061);
    old["fixes"][0]["age_ms"] = json!((24 * 60 + 52) * 60_000);
    let res = post_batch(&app, &token, old).await;
    assert_eq!(res.status, StatusCode::OK);
    assert_eq!(res.json(), contract()["answer_over"]);
    assert_eq!(fixes(&app, id).await, 3);
}

/// `follow.json?after=<row id>`: a late queued fix, older than the rows already shown, comes after them by its id;
/// the words are the server's; after the end the state is `over`.
#[tokio::test]
async fn follow_json_by_row_id() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Telefon 1").await;
    start(&app, &cookie, id, "30").await;
    let session = session_id(&app, id).await;
    shift(&app, session, 5).await;
    let mut now = batch(session);
    now["fixes"].as_array_mut().unwrap().truncate(1);
    now["fixes"][0]["age_ms"] = json!(5_000);
    post_batch(&app, &token, now).await;
    let first = app
        .get_page(
            &format!("/devices/{id}/follow.json?after=0&lang=en"),
            &cookie,
        )
        .await
        .json();
    assert_eq!(first["state"], "live");
    assert_eq!(first["orange"], false);
    assert_eq!(first["left"], "25 min left");
    let shown = first["points"].as_array().unwrap();
    assert_eq!(shown.len(), 1);
    let after = shown[0]["id"].as_i64().unwrap();
    // A fix from 3 minutes ago, queued offline, arrives now.
    let mut queued = batch(session);
    queued["fixes"].as_array_mut().unwrap().truncate(1);
    queued["fixes"][0]["latitude"] = json!(0.0071);
    queued["fixes"][0]["age_ms"] = json!(3 * 60_000);
    post_batch(&app, &token, queued).await;
    let next = app
        .get_page(&format!("/devices/{id}/follow.json?after={after}"), &cookie)
        .await
        .json();
    let points = next["points"].as_array().unwrap();
    assert_eq!(points.len(), 1, "{next}");
    assert_eq!(points[0]["latitude"], json!(0.0071));
    assert!(points[0]["captured_at"].as_str().unwrap() < shown[0]["captured_at"].as_str().unwrap());

    // The row, live (code QA L7): a `?requested=1` load - Update Location's own redirect - starts no wait while a
    // session runs (a Følg fix would reload the page at the map): the row hidden, no `data-waiting`, no wait line.
    let page = app
        .get_page(&format!("/devices/locate?device={id}&requested=1"), &cookie)
        .await
        .text();
    assert!(
        page.contains("id=\"update-location\" class=\"cell\" hidden>"),
        "{page}"
    );
    assert!(!page.contains("data-waiting"));
    assert!(!page.contains("id=\"fix_wait\""));
    assert!(page.contains(&format!("action=\"/devices/{id}/follow/stop#follow\"")));

    app.request_form(
        Method::POST,
        &format!("/devices/{id}/follow/stop"),
        Some(&cookie),
        &[],
    )
    .await;
    let over = app
        .get_page(&format!("/devices/{id}/follow.json?after=0"), &cookie)
        .await
        .json();
    assert_eq!(over["state"], "over");
    assert_eq!(over["left"], "");
    // Without a session the same load waits again.
    let page = app
        .get_page(&format!("/devices/locate?device={id}&requested=1"), &cookie)
        .await
        .text();
    assert!(page.contains("data-waiting") && page.contains("id=\"fix_wait\""));
}
