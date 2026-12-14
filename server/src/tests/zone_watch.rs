//! Safe zones, step 2 (design 64 §4): the phone watches - `location_policy.zones` and the served
//! interval's floor, the status report's `extra_locations` (every fix stored, then one judging)
//! and `zone_watch` (the fences, the mock counter), and the shared contract
//! `contracts/core/zone_status_report.json`.

use axum::http::{Method, StatusCode};
use chrono::{DateTime, Duration, Utc};
use serde_json::{Value, json};

use super::TestApp;

/// The launcher's body (`ZoneReportTest` encodes exactly this).
const ZONE_REPORT: &str = crate::contracts::contract!("core/zone_status_report.json");

/// 30 m from Home's centre (59.9139, 10.7522): inside with a good fix.
const NEAR: (f64, f64) = (59.91417, 10.7522);
/// 1 km away.
const AWAY: (f64, f64) = (59.9229, 10.7522);

fn at(minutes_ago: i64) -> String {
    (Utc::now() - Duration::minutes(minutes_ago)).to_rfc3339()
}

fn fix(place: (f64, f64), captured_at: &str) -> Value {
    json!({"latitude": place.0, "longitude": place.1, "accuracy_meters": 20.0,
           "captured_at": captured_at})
}

fn watch(fences: i64, mock_ignored: i64) -> Value {
    json!({"fences": fences, "motion_sensor": true, "location_on": true,
           "background_location": true, "mock_ignored": mock_ignored})
}

/// A status report with `extra`.
async fn post(app: &TestApp, token: &str, extra: Value) {
    let mut body = json!({"lock_reason": "NONE", "kiosk_engaged": true});
    body.as_object_mut()
        .unwrap()
        .extend(extra.as_object().unwrap().clone());
    let res = app
        .request(Method::POST, "/api/devices/status", Some(token), Some(body))
        .await;
    assert_eq!(res.status, StatusCode::NO_CONTENT, "{}", res.text());
}

async fn count(app: &TestApp, sql: &str) -> i64 {
    sqlx::query_scalar(sql).fetch_one(&app.db).await.unwrap()
}

/// Home (r = 150 m) on the phone, straight into the table; its id.
async fn add_home(app: &TestApp, device: i64) -> i64 {
    super::zones::insert_zone(app, device, "Home", 59.9139, 10.7522, 150).await
}

async fn set_location(app: &TestApp, device: i64, mode: &str, interval: i64) {
    sqlx::query(
        "UPDATE device_policy SET location_mode = ?, location_interval_minutes = ? \
         WHERE device_id = ?",
    )
    .bind(mode)
    .bind(interval)
    .bind(device)
    .execute(&app.db)
    .await
    .unwrap();
}

async fn location_policy(app: &TestApp, token: &str) -> Value {
    app.request(Method::GET, "/api/devices/policy", Some(token), None)
        .await
        .json()["location_policy"]
        .clone()
}

/// `(kind, happened_at)` of the phone's events, oldest first.
async fn events(app: &TestApp) -> Vec<(String, String)> {
    sqlx::query_as("SELECT kind, happened_at FROM parent_events ORDER BY id")
        .fetch_all(&app.db)
        .await
        .unwrap()
}

/// The stored form of `captured_at`.
fn stored(captured_at: &str) -> String {
    crate::models::checked_location(&crate::models::LocationReport {
        latitude: 0.0,
        longitude: 0.0,
        accuracy_meters: None,
        captured_at: captured_at.to_string(),
        ..Default::default()
    })
    .unwrap()
}

/// The contract with its instants moved so its newest fix is a minute old (the gaps kept).
fn the_contract_now() -> Value {
    let mut report: Value = serde_json::from_str(ZONE_REPORT).unwrap();
    let newest = DateTime::parse_from_rfc3339(report["location"]["captured_at"].as_str().unwrap())
        .unwrap()
        .with_timezone(&Utc);
    let shift = Utc::now() - Duration::minutes(1) - newest;
    let moved = |fix: &mut Value| {
        let t = DateTime::parse_from_rfc3339(fix["captured_at"].as_str().unwrap())
            .unwrap()
            .with_timezone(&Utc);
        fix["captured_at"] = json!((t + shift).to_rfc3339());
    };
    moved(&mut report["location"]);
    for extra in report["extra_locations"].as_array_mut().unwrap() {
        moved(extra);
    }
    report
}

/// The launcher's report (the contract): all three fixes stored, the zones judged once in time
/// order - away, then two at Home 2 min apart - so "arrived" at the first Home fix; the watch
/// stored; its mock count logged.
#[tokio::test]
async fn a_launcher_report_raises_the_arrival() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let home = add_home(&app, id).await;
    // Away twice before: Home's side is known (outside), so the arrival isn't the silent first.
    post(&app, &token, json!({"location": fix(AWAY, &at(50))})).await;
    post(&app, &token, json!({"location": fix(AWAY, &at(45))})).await;
    let report = the_contract_now();
    let res = app
        .request(
            Method::POST,
            "/api/devices/status",
            Some(&token),
            Some(report.clone()),
        )
        .await;
    assert_eq!(res.status, StatusCode::NO_CONTENT);
    assert_eq!(
        count(&app, "SELECT COUNT(*) FROM device_locations").await,
        5
    );
    let first_home = report["extra_locations"][1]["captured_at"]
        .as_str()
        .unwrap();
    assert_eq!(
        events(&app).await,
        [("zone_arrived".to_string(), stored(first_home))]
    );
    let side: Option<String> = sqlx::query_scalar("SELECT side FROM device_zones WHERE id = ?")
        .bind(home)
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(side.as_deref(), Some("inside"));
    let kept = crate::zones::last_zone_watch(&app.db, id)
        .await
        .unwrap()
        .unwrap();
    assert_eq!(
        kept,
        crate::zones::ZoneWatch {
            fences: 1,
            motion_sensor: true,
            location_on: true,
            background_location: true,
            mock_ignored: 2,
            wifi_disagreed: 3,
        }
    );
    let logged = super::security_words(&app, "mock_location_ignored", crate::i18n::Lang::En).await;
    assert_eq!(logged.len(), 1);
    assert!(logged[0].contains("ignored 2 made-up"), "{logged:?}");
    // Design 131: the Wi-Fi fix's check stored on it alone, and the disagreements' quiet line.
    let checks: Vec<(Option<String>, Option<String>)> =
        sqlx::query_as("SELECT provider, fix_check FROM device_locations")
            .fetch_all(&app.db)
            .await
            .unwrap();
    assert!(checks.contains(&(Some("vibb_wifi".to_string()), Some("link".to_string()))));
    assert!(checks.contains(&(Some("vibb_apple".to_string()), None)));
    assert_eq!(
        super::security_words(&app, "phone_wifi_disagreed", crate::i18n::Lang::En).await,
        ["phone 1: 3 times (3 in all)"]
    );
    // The still re-send's `still_since_age_ms` (34 min) is dropped as older than this new
    // enrolment; once the enrolment is older it is taken, no earlier than the report's own fix
    // 1 km away 12 min before the re-sent one (code QA M4).
    let since = || async {
        sqlx::query_scalar::<_, Option<String>>(
            "SELECT still_since FROM device_locations WHERE resent_at IS NOT NULL",
        )
        .fetch_one(&app.db)
        .await
        .unwrap()
    };
    assert_eq!(since().await, None);
    sqlx::query("UPDATE devices SET enrolled_at = datetime('now', '-1 day') WHERE id = ?")
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    app.request(
        Method::POST,
        "/api/devices/status",
        Some(&token),
        Some(report.clone()),
    )
    .await;
    let away = report["extra_locations"][0]["captured_at"]
        .as_str()
        .unwrap();
    assert_eq!(since().await, Some(stored(away)));
    // The same report again: nothing new (the fixes are stored, the count didn't rise).
    app.request(
        Method::POST,
        "/api/devices/status",
        Some(&token),
        Some(report),
    )
    .await;
    assert_eq!(
        count(&app, "SELECT COUNT(*) FROM device_locations").await,
        5
    );
    assert_eq!(events(&app).await.len(), 1);
    assert_eq!(
        count(
            &app,
            "SELECT COUNT(*) FROM security_events WHERE event_type = 'mock_location_ignored'"
        )
        .await,
        1
    );
}

/// The policy carries the zones while Regularly - id, centre and radius, never the name - and
/// none otherwise; the served interval is at least 30 min only with zones and a watch that holds
/// fences, and the parent's choice is never written.
#[tokio::test]
async fn the_policy_serves_the_zones_and_the_floor() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Anna").await;
    // No zones: Regularly every 10 min is served as chosen, `zones` always the key.
    set_location(&app, id, "interval", 10).await;
    assert_eq!(
        location_policy(&app, &token).await,
        json!({"mode": "interval", "interval_minutes": 10, "zones": []})
    );
    let home = add_home(&app, id).await;
    // Zones and no zone_watch yet (none reported, or no watch in the report): as chosen, the zones
    // sent.
    let policy = location_policy(&app, &token).await;
    assert_eq!(policy["interval_minutes"], 10);
    assert_eq!(
        policy["zones"],
        json!([{"id": home, "latitude": 59.9139, "longitude": 10.7522, "radius_m": 150, "networks": []}])
    );
    assert!(!policy.to_string().contains("Home"), "no name: {policy}");
    // A watch without fences (they couldn't be registered): still as chosen.
    post(&app, &token, json!({"zone_watch": watch(0, 0)})).await;
    assert_eq!(location_policy(&app, &token).await["interval_minutes"], 10);
    // The phone holds the fence: at least 30.
    post(&app, &token, json!({"zone_watch": watch(1, 0)})).await;
    assert_eq!(location_policy(&app, &token).await["interval_minutes"], 30);
    let chosen: i64 = sqlx::query_scalar(
        "SELECT location_interval_minutes FROM device_policy WHERE device_id = ?",
    )
    .bind(id)
    .fetch_one(&app.db)
    .await
    .unwrap();
    assert_eq!(chosen, 10, "never written");
    // A longer choice stays.
    set_location(&app, id, "interval", 60).await;
    assert_eq!(location_policy(&app, &token).await["interval_minutes"], 60);
    // Only when asked: no zones on the phone, the interval as stored.
    set_location(&app, id, "on_request", 10).await;
    assert_eq!(
        location_policy(&app, &token).await,
        json!({"mode": "on_request", "interval_minutes": 10, "zones": []})
    );
    // The last zone deleted: the parent's 10 back.
    set_location(&app, id, "interval", 10).await;
    sqlx::query("DELETE FROM device_zones")
        .execute(&app.db)
        .await
        .unwrap();
    assert_eq!(
        location_policy(&app, &token).await,
        json!({"mode": "interval", "interval_minutes": 10, "zones": []})
    );
}

/// Q-11 (S6): a watch reported before the phone was enrolled into the row anew belongs to the
/// earlier install: no floor until the new one reports.
#[tokio::test]
async fn a_watch_from_before_a_re_enrollment_gives_no_floor() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Anna").await;
    set_location(&app, id, "interval", 10).await;
    add_home(&app, id).await;
    post(&app, &token, json!({"zone_watch": watch(1, 0)})).await;
    assert_eq!(location_policy(&app, &token).await["interval_minutes"], 30);
    sqlx::query("UPDATE device_status SET reported_at = datetime('now', '-1 hour')")
        .execute(&app.db)
        .await
        .unwrap();
    sqlx::query("UPDATE devices SET enrolled_at = datetime('now', '-1 minute') WHERE id = ?")
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    let policy = location_policy(&app, &token).await;
    assert_eq!(policy["interval_minutes"], 10);
    assert_eq!(policy["zones"].as_array().unwrap().len(), 1);
}

/// Q-11 (S8): a report whose own location is older than its extra (a confirm whose GPS failed and
/// fell back to an older fix) - all stored, then judged once in time order: the arrival at the
/// earlier fix.
#[tokio::test]
async fn a_location_older_than_its_extra_is_judged_in_order() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Anna").await;
    add_home(&app, id).await;
    post(&app, &token, json!({"location": fix(AWAY, &at(60))})).await;
    post(&app, &token, json!({"location": fix(AWAY, &at(55))})).await;
    let (early, late) = (at(20), at(15));
    post(
        &app,
        &token,
        json!({"extra_locations": [fix(NEAR, &late)], "location": fix(NEAR, &early)}),
    )
    .await;
    assert_eq!(
        events(&app).await,
        [("zone_arrived".to_string(), stored(&early))]
    );
}

/// Q-11 (S12) and Q-3: "Here now" counts in the served interval (the floor's 30 min, so a fix 45
/// min old is fresh where the parent's 10 would make it stale), and from the fix's last still
/// re-send - a phone lying at home re-sends its old fix, the fix's own time unchanged.
#[tokio::test]
async fn here_now_counts_the_served_interval_and_a_still_re_send() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    set_location(&app, id, "interval", 10).await;
    add_home(&app, id).await;
    post(&app, &token, json!({"location": fix(AWAY, &at(70))})).await;
    post(&app, &token, json!({"location": fix(NEAR, &at(50))})).await;
    let home_fix = fix(NEAR, &at(45));
    post(&app, &token, json!({"location": home_fix.clone()})).await;
    let page = || async {
        app.get_page(&format!("/devices/{id}/zones"), &cookie)
            .await
            .text()
    };
    // The parent's 10 min: 45 min is past two intervals.
    assert!(!page().await.contains("data-here>Here now"));
    let fresh_now = || async {
        let (when, mode, interval) = crate::zones::freshness_inputs(&app.db, id).await.unwrap();
        (
            crate::zones::fresh(when, &mode, interval, Utc::now()),
            interval,
        )
    };
    // F-6 (S12): the parent's 10 min as served, 45 min is stale for the summary too.
    assert_eq!(fresh_now().await, (false, 10));
    // The phone watches: served 30, two intervals are 60 min.
    post(&app, &token, json!({"zone_watch": watch(1, 0)})).await;
    assert!(page().await.contains("data-here>Here now"));
    // ... and the summary's freshness counts in the served 30 before any still re-send.
    assert_eq!(fresh_now().await, (true, 30));
    // 70 min later by the fix's own time: stale without a re-send...
    sqlx::query("UPDATE device_locations SET captured_at = ? WHERE latitude = ?")
        .bind(stored(&at(70)))
        .bind(NEAR.0)
        .execute(&app.db)
        .await
        .unwrap();
    let newest: String = sqlx::query_scalar("SELECT MAX(captured_at) FROM device_locations")
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert!(!page().await.contains("data-here>Here now"));
    assert_eq!(fresh_now().await, (false, 30));
    // ... a re-send that isn't still changes nothing ...
    let mut resent = fix(NEAR, &newest);
    post(
        &app,
        &token,
        json!({"location": resent.clone(), "zone_watch": watch(1, 0)}),
    )
    .await;
    assert!(!page().await.contains("data-here>Here now"));
    // ... a still one makes it current again; the fix's own time stays, no new row.
    let mut still = watch(1, 0);
    still["still"] = json!(true);
    resent["accuracy_meters"] = json!(20.0);
    post(
        &app,
        &token,
        json!({"location": resent, "zone_watch": still}),
    )
    .await;
    assert!(page().await.contains("data-here>Here now"));
    assert_eq!(
        count(&app, "SELECT COUNT(*) FROM device_locations").await,
        3
    );
    let kept: String = sqlx::query_scalar("SELECT MAX(captured_at) FROM device_locations")
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(kept, newest);
    // The devices list's summary agrees (the same freshness).
    assert_eq!(fresh_now().await, (true, 30));
}

/// Design 124 D1/D13: a Regularly phone without zones re-sends its fix as still too - Locate says "Hasn't moved
/// since", the fix's own time stays and the parent's interval is served unchanged (no fences, no floor).
#[tokio::test]
async fn a_still_re_send_without_zones_shows_hasnt_moved_since() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    set_location(&app, id, "interval", 15).await;
    let home = fix(NEAR, &at(180));
    post(
        &app,
        &token,
        json!({"location": home.clone(), "zone_watch": watch(0, 0)}),
    )
    .await;
    let page = || async {
        app.get_page(&format!("/devices/locate?device={id}"), &cookie)
            .await
            .text()
    };
    assert!(!page().await.contains("data-fix-still"));
    let mut still = watch(0, 0);
    still["still"] = json!(true);
    post(&app, &token, json!({"location": home, "zone_watch": still})).await;
    let html = page().await;
    assert!(
        html.contains(" data-fix-still=\"Hasn&#39;t moved since "),
        "{html}"
    );
    assert!(html.contains(" data-fix-seen=\"Recent\""), "{html}");
    assert_eq!(count(&app, "SELECT COUNT(*) FROM device_zones").await, 0);
    assert_eq!(
        count(&app, "SELECT COUNT(*) FROM device_locations").await,
        1
    );
    assert_eq!(location_policy(&app, &token).await["interval_minutes"], 15);
}

/// The owner's report (2026-11-27): a still re-send's `still_since_age_ms` is stored on the fix
/// with `resent_at` (0185) as the receipt minus it; a re-send without it, or one that isn't still,
/// leaves none; a value before the enrolment, negative or not a number is dropped, never the
/// report. Code QA M4: never earlier than a stored fix after it that lies apart from the re-sent
/// one (an accuracy known on both).
#[tokio::test]
async fn a_still_re_send_stores_since_when_the_phone_is_still() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Anna").await;
    set_location(&app, id, "interval", 30).await;
    sqlx::query("UPDATE devices SET enrolled_at = datetime('now', '-1 day') WHERE id = ?")
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    let home = fix(NEAR, &at(30));
    post(&app, &token, json!({"location": home.clone()})).await;
    let kept = || async {
        sqlx::query_scalar::<_, Option<String>>(
            "SELECT still_since FROM device_locations WHERE latitude = ?",
        )
        .bind(NEAR.0)
        .fetch_one(&app.db)
        .await
        .unwrap()
        .map(|t| crate::display_time::parse_db_utc(&t).unwrap())
    };
    assert_eq!(kept().await, None);
    let four_hours = Duration::hours(4).num_milliseconds();
    let send = |age: Value, still: bool| {
        let mut w = watch(0, 0);
        w["still"] = json!(still);
        w["still_since_age_ms"] = age;
        json!({"location": home.clone(), "zone_watch": w})
    };
    let near = |t: Option<DateTime<Utc>>, want: DateTime<Utc>| {
        t.is_some_and(|t| (t - want).num_seconds().abs() < 30)
    };
    post(&app, &token, send(json!(four_hours), true)).await;
    assert!(near(kept().await, Utc::now() - Duration::hours(4)));
    // Not beside `still`: the stored one stays (nothing re-sent).
    post(&app, &token, send(json!(0), false)).await;
    assert!(near(kept().await, Utc::now() - Duration::hours(4)));
    for junk in [
        json!(Duration::days(2).num_milliseconds()),
        json!(-1),
        json!("yesterday"),
        Value::Null,
    ] {
        post(&app, &token, send(junk, true)).await;
        assert_eq!(kept().await, None);
    }
    // A fix 1 km away 2 h ago: the phone was elsewhere then, so not still since 4 h ago.
    let away_at = at(120);
    post(&app, &token, json!({"location": fix(AWAY, &away_at)})).await;
    post(&app, &token, send(json!(four_hours), true)).await;
    assert_eq!(
        kept().await,
        crate::display_time::parse_db_utc(&stored(&away_at))
    );
    // Without an accuracy it proves nothing.
    sqlx::query("UPDATE device_locations SET accuracy_meters = NULL WHERE latitude = ?")
        .bind(AWAY.0)
        .execute(&app.db)
        .await
        .unwrap();
    post(&app, &token, send(json!(four_hours), true)).await;
    assert!(near(kept().await, Utc::now() - Duration::hours(4)));
    assert_eq!(
        count(&app, "SELECT COUNT(*) FROM device_locations").await,
        2
    );
}

/// Code QA N-4: every extra fix is stored before the zones are judged, once, in time order -
/// a pair sent out of order in one report confirms at the earlier fix; more than 20 keeps the
/// newest 20; an invalid entry is dropped, never the report.
#[tokio::test]
async fn extra_locations_are_all_stored_then_judged_once() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Anna").await;
    add_home(&app, id).await;
    post(&app, &token, json!({"location": fix(AWAY, &at(60))})).await;
    post(&app, &token, json!({"location": fix(AWAY, &at(55))})).await;
    // Home twice, the later one first, and junk among them.
    let (early, late) = (at(20), at(15));
    post(
        &app,
        &token,
        json!({"extra_locations": [
            fix(NEAR, &late),
            {"latitude": 91.0, "longitude": 0.0, "captured_at": at(18)},
            {"latitude": "north"},
            fix(NEAR, &early),
        ]}),
    )
    .await;
    assert_eq!(
        count(&app, "SELECT COUNT(*) FROM device_locations").await,
        4
    );
    assert_eq!(
        events(&app).await,
        [("zone_arrived".to_string(), stored(&early))]
    );
    // Not a list at all: the report is kept, no fix.
    post(&app, &token, json!({"extra_locations": {"latitude": 1.0}})).await;
    // 25 extras: the newest 20 stored.
    let many: Vec<Value> = (0..25)
        .map(|i| fix((59.0 + i as f64 / 1000.0, 10.0), &at(200 - i)))
        .collect();
    post(&app, &token, json!({"extra_locations": many})).await;
    assert_eq!(
        count(&app, "SELECT COUNT(*) FROM device_locations").await,
        24
    );
    // The extras run 200..176 min ago, each at its own latitude: the oldest five (59.000 ..
    // 59.004) are the ones dropped.
    let lowest_kept: f64 =
        sqlx::query_scalar("SELECT MIN(latitude) FROM device_locations WHERE latitude < 59.5")
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert!((lowest_kept - 59.005).abs() < 1e-9, "{lowest_kept}");
}

/// Two reports at once carrying the same crossing's fixes: whichever judges first takes them,
/// the other finds nothing - one arrival.
#[tokio::test]
async fn two_parallel_reports_raise_one_crossing() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Anna").await;
    add_home(&app, id).await;
    post(&app, &token, json!({"location": fix(AWAY, &at(60))})).await;
    post(&app, &token, json!({"location": fix(AWAY, &at(55))})).await;
    let pair = json!({"extra_locations": [fix(NEAR, &at(10))], "location": fix(NEAR, &at(5))});
    tokio::join!(
        post(&app, &token, pair.clone()),
        post(&app, &token, pair.clone())
    );
    assert_eq!(
        count(&app, "SELECT COUNT(*) FROM device_locations").await,
        4
    );
    assert_eq!(events(&app).await.len(), 1);
}

/// The mock counter is the phone's running count: a rise is one security line with the rise,
/// the same count nothing, a lower one (the data cleared) starts again silently - a report
/// without `zone_watch` in between doesn't make the next rise count from 0, and two parallel
/// reports log one rise (Q-9); a `zone_watch` that isn't one stores nothing.
#[tokio::test]
async fn the_mock_counter_logs_each_rise() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let lines = || async {
        super::security_words(&app, "mock_location_ignored", crate::i18n::Lang::En).await
    };
    post(&app, &token, json!({"zone_watch": watch(0, 0)})).await;
    assert!(lines().await.is_empty());
    post(&app, &token, json!({"zone_watch": watch(0, 3)})).await;
    post(&app, &token, json!({"zone_watch": watch(0, 3)})).await;
    // Not device owner for a moment: no watch.
    post(&app, &token, json!({})).await;
    post(&app, &token, json!({"zone_watch": watch(0, 3)})).await;
    tokio::join!(
        post(&app, &token, json!({"zone_watch": watch(0, 5)})),
        post(&app, &token, json!({"zone_watch": watch(0, 5)}))
    );
    post(&app, &token, json!({"zone_watch": watch(0, 1)})).await;
    let logged = lines().await;
    assert_eq!(logged.len(), 2, "{logged:?}");
    assert!(logged[0].contains("ignored 3 made-up locations") && logged[0].contains("(3 in all)"));
    // F-5: two different counts over the logged one at once. They may be served in either order:
    // 4 then 5 is two rises of 1; 5 then 4 is one rise of 2 (the 4 is then a lower count, taken
    // silently). Either way each line is its own real rise - never one read before the other's
    // write - and the rises add up to 2.
    let w = |n| crate::zones::ZoneWatch {
        fences: 0,
        motion_sensor: true,
        location_on: true,
        background_location: true,
        mock_ignored: n,
        wifi_disagreed: 0,
    };
    crate::zones::mock_rise(&app.db, id, Some(&w(3)))
        .await
        .unwrap();
    let before = lines().await.len();
    let (four, five) = (w(4), w(5));
    let (a, b) = tokio::join!(
        crate::zones::mock_rise(&app.db, id, Some(&four)),
        crate::zones::mock_rise(&app.db, id, Some(&five))
    );
    let rises: Vec<String> = [a.unwrap(), b.unwrap()]
        .into_iter()
        .flatten()
        .map(|d| crate::security::worded_test(&d))
        .collect();
    let rose = |l: &String| -> i64 {
        l.split("ignored ")
            .nth(1)
            .unwrap()
            .split(' ')
            .next()
            .unwrap()
            .parse()
            .unwrap()
    };
    let mut sizes: Vec<i64> = rises.iter().map(rose).collect();
    sizes.sort();
    assert!(sizes == [1, 1] || sizes == [2], "{rises:?}");
    // Each returned line is the one written, with its counter, in the same transaction.
    let written = lines().await;
    let rises: Vec<String> = rises.iter().map(|r| format!("phone {id}: {r}")).collect();
    assert_eq!(written[before..], rises[..], "{written:?}");
    // At 5 whichever order they ran in; the same count again: nothing.
    crate::zones::mock_rise(&app.db, id, Some(&w(5)))
        .await
        .unwrap();
    assert_eq!(
        crate::zones::mock_rise(&app.db, id, Some(&w(5)))
            .await
            .unwrap(),
        None
    );
    // A lower count clears the date; a re-enrollment clears both.
    crate::zones::mock_rise(&app.db, id, Some(&w(2)))
        .await
        .unwrap();
    assert_eq!(
        crate::zones::mock_logged_at(&app.db, id).await.unwrap(),
        None
    );
    crate::zones::mock_rise(&app.db, id, Some(&w(4)))
        .await
        .unwrap();
    assert!(
        crate::zones::mock_logged_at(&app.db, id)
            .await
            .unwrap()
            .is_some()
    );
    let code = app.new_code(id, crate::enrollment::Kind::Qr).await;
    let res = app
        .request(
            Method::POST,
            "/api/devices/enroll",
            None,
            Some(crate::tests::enroll_body(&code)),
        )
        .await;
    assert_eq!(res.status, StatusCode::OK);
    let after: (Option<i64>, Option<String>) =
        sqlx::query_as("SELECT mock_logged, mock_logged_at FROM devices WHERE id = ?")
            .bind(id)
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert_eq!(after, (None, None));
    let token = res.json()["device_token"].as_str().unwrap().to_string();
    assert!(logged[0].contains("The phone ignored 3 "), "{logged:?}");
    assert!(logged[1].contains("ignored 2 made-up locations") && logged[1].contains("(5 in all)"));
    // Junk is dropped: an unknown key's value, a wrong type, a count out of range.
    for junk in [
        json!({"fences": "1", "motion_sensor": true, "location_on": true,
               "background_location": true, "mock_ignored": 0}),
        json!({"fences": -1, "motion_sensor": true, "location_on": true,
               "background_location": true, "mock_ignored": 0}),
        json!({"fences": 1}),
        json!("watching"),
    ] {
        post(&app, &token, json!({"zone_watch": junk})).await;
        assert_eq!(
            crate::zones::last_zone_watch(&app.db, id).await.unwrap(),
            None
        );
    }
    let mut extra = watch(2, 1);
    extra["place"] = json!("59.9,10.7");
    post(&app, &token, json!({"zone_watch": extra})).await;
    let stored: String =
        sqlx::query_scalar("SELECT zone_watch_json FROM device_status ORDER BY id DESC LIMIT 1")
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert!(!stored.contains("place"), "{stored}");
}

/// The Locate page while the phone watches (design 64 §3.6's last row, decision 3): the note under
/// "Every" while the floor applies, the footer without "two intervals", the watch's line, and the
/// mock count in the location group.
#[tokio::test]
async fn the_locate_page_tells_the_floor_the_watch_and_the_mock_count() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    set_location(&app, id, "interval", 10).await;
    // Design 88: the mock count is Locate's, the watch line the Zones page's, the note Location
    // Settings' - read as one.
    let page = || async {
        let mut html = String::new();
        for url in [
            format!("/devices/locate?device={id}"),
            format!("/devices/{id}/zones"),
            format!("/devices/{id}/location-settings"),
        ] {
            html.push_str(&app.get_page(&url, &cookie).await.text());
        }
        html
    };
    // No zones, no watch: the parent's 10 min, no note, no line.
    let html = page().await;
    assert!(!html.contains("data-interval-note"), "{html}");
    assert!(!html.contains("data-zone-watch"));
    assert!(!html.contains("data-row=\"mock-ignored\""));
    add_home(&app, id).await;
    // Zones and no watch reported: as step 1 - judged at each fix, two intervals.
    let html = page().await;
    assert!(!html.contains("data-interval-note"));
    assert!(
        html.contains("within about two intervals (here 20 min)"),
        "{html}"
    );
    // The phone watches: the floor's note, the watch's own footer and line.
    post(&app, &token, json!({"zone_watch": watch(1, 0)})).await;
    let html = page().await;
    assert!(
        html.contains("data-interval-note>30 min while the phone has zones<"),
        "{html}"
    );
    assert!(html.contains("as soon as it notices a"));
    assert!(!html.contains("within about two intervals"));
    assert!(
        html.contains("data-zone-watch>Watching 1 zone on the phone.<"),
        "{html}"
    );
    // The parent's choice is still what the picker shows.
    assert!(html.contains("<option value=\"10\" selected>"), "{html}");
    // No motion sensor, Location off, no background grant, no fence yet: each says so.
    let mut no_sensor = watch(1, 0);
    no_sensor["motion_sensor"] = json!(false);
    post(&app, &token, json!({"zone_watch": no_sensor})).await;
    assert!(
        page()
            .await
            .contains("no motion sensor, so it takes a location every 30 min.")
    );
    let mut off = watch(1, 0);
    off["location_on"] = json!(false);
    post(&app, &token, json!({"zone_watch": off})).await;
    // Design 113: the two it can't watch in are one orange line, the reason behind its ⓘ.
    let html = page().await;
    assert!(html.contains("data-warning=\"zones-cant-watch\""), "{html}");
    assert!(html.contains("The phone can&#39;t watch the zones"));
    assert!(
        html.contains("<p>Location is off on the phone.</p>"),
        "{html}"
    );
    assert!(!html.contains("data-zone-watch"));
    let mut no_grant = watch(1, 0);
    no_grant["background_location"] = json!(false);
    post(&app, &token, json!({"zone_watch": no_grant})).await;
    let html = page().await;
    assert!(html.contains("data-warning=\"zones-cant-watch\""));
    assert!(html.contains("use its location in the background yet"));
    assert!(!html.contains("data-zone-watch"));
    post(&app, &token, json!({"zone_watch": watch(0, 0)})).await;
    let html = page().await;
    assert!(html.contains("set up its zones yet"));
    assert!(
        !html.contains("data-warning=\"zones-cant-watch\""),
        "quiet, behind the ⓘ"
    );
    assert!(!html.contains("data-interval-note"), "no fences, no floor");
    // A longer choice than the floor: no note.
    post(&app, &token, json!({"zone_watch": watch(1, 0)})).await;
    set_location(&app, id, "interval", 60).await;
    assert!(!page().await.contains("data-interval-note"));
    // The mock count, from the phone's running number.
    post(&app, &token, json!({"zone_watch": watch(1, 1)})).await;
    assert!(
        page()
            .await
            .contains("1 made-up location ignored, the last ")
    );
    post(&app, &token, json!({"zone_watch": watch(1, 4)})).await;
    let html = page().await;
    assert!(html.contains("data-row=\"mock-ignored\""));
    // With when the count last rose (Q-9): just now.
    assert!(
        html.contains("4 made-up locations ignored, the last "),
        "{html}"
    );
}

/// Migration 0093: a fix keeps the phone's provider word (a short lowercase word or nothing) and
/// its mock flag; the Locate page shows them in the newest fix row's title only.
#[tokio::test]
async fn a_fix_keeps_its_provider_and_mock_flag_in_the_title_only() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let mut gps = fix(NEAR, &at(20));
    gps["provider"] = json!("gps");
    let mut odd = fix(AWAY, &at(15));
    odd["provider"] = json!("<b>GPS</b>");
    let mut mock = fix(NEAR, &at(10));
    mock["provider"] = json!("fused");
    mock["mock"] = json!(true);
    post(
        &app,
        &token,
        json!({"extra_locations": [gps, odd], "location": mock}),
    )
    .await;
    let rows: Vec<(Option<String>, Option<bool>)> =
        sqlx::query_as("SELECT provider, mock FROM device_locations ORDER BY captured_at")
            .fetch_all(&app.db)
            .await
            .unwrap();
    assert_eq!(
        rows,
        [
            (Some("gps".to_string()), None),
            (None, None),
            (Some("fused".to_string()), Some(true)),
        ]
    );
    let html = app
        .get_page(&format!("/devices/locate?device={id}"), &cookie)
        .await
        .text();
    assert!(html.contains(" · fused · test location\" "), "{html}");
    assert_eq!(html.matches("test location").count(), 1, "the title only");
    for (given, kept) in [
        (Some("gps"), Some("gps")),
        (Some(" network "), Some("network")),
        (Some("Fused"), None),
        (Some(""), None),
        (Some("a-very-long-provider-word"), None),
        (None, None),
    ] {
        assert_eq!(
            crate::models::location_provider(given).as_deref(),
            kept,
            "{given:?}"
        );
    }
}

/// QA M2: a mock count that goes 1, 0, 1, 0 writes its line within the phone's hourly budget -
/// 60 lines and one saying the rest weren't logged; a parent's lines about the phone don't count
/// (QA L-a).
#[tokio::test]
async fn alternating_mock_counts_stay_within_the_line_budget() {
    let app = TestApp::new().await;
    let (id, _) = app.enrolled_device("phone").await;
    for _ in 0..30 {
        sqlx::query(
            "INSERT INTO security_events (event_type, username, detail) VALUES ('zone_added', 'mamma', ?)",
        )
        .bind(format!("device {id}: a zone"))
        .execute(&app.db)
        .await
        .unwrap();
    }
    let w = |n| crate::zones::ZoneWatch {
        fences: 0,
        motion_sensor: true,
        location_on: true,
        background_location: true,
        mock_ignored: n,
        wifi_disagreed: 0,
    };
    let mut returned = 0;
    for _ in 0..70 {
        if crate::zones::mock_rise(&app.db, id, Some(&w(1)))
            .await
            .unwrap()
            .is_some()
        {
            returned += 1;
        }
        crate::zones::mock_rise(&app.db, id, Some(&w(0)))
            .await
            .unwrap();
    }
    let count = |kind: &'static str| {
        let db = app.db.clone();
        async move {
            sqlx::query_scalar::<_, i64>(
                "SELECT COUNT(*) FROM security_events WHERE event_type = ?",
            )
            .bind(kind)
            .fetch_one(&db)
            .await
            .unwrap()
        }
    };
    assert_eq!(count("mock_location_ignored").await, 60);
    assert_eq!(count("phone_lines_dropped").await, 1);
    assert_eq!(returned, 60, "a line is returned only when it was written");
}

/// A cell fix (design 125b C10) at `place` within `accuracy` metres.
fn cell(place: (f64, f64), captured_at: &str, accuracy: f64) -> Value {
    json!({"latitude": place.0, "longitude": place.1, "accuracy_meters": accuracy,
           "captured_at": captured_at, "provider": "vibb_cell"})
}

/// About 21 km past Home's edge.
const FAR: (f64, f64) = (60.1041, 10.7522);

/// Design 125b C10 (step 3a): a near cell fix never arrives, and "left" from cell fixes needs two
/// far ones at least 10 minutes apart - across reports, so the pending side's coarseness is read
/// from the stored fix - at the first one's time.
#[tokio::test]
async fn cell_fixes_leave_only_far_and_ten_minutes_apart() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Anna").await;
    add_home(&app, id).await;
    // Away first (the first side is silent), then near cell fixes: nothing.
    post(&app, &token, json!({"location": fix(AWAY, &at(120))})).await;
    post(&app, &token, json!({"location": fix(AWAY, &at(118))})).await;
    post(
        &app,
        &token,
        json!({"location": cell(NEAR, &at(100), 500.0)}),
    )
    .await;
    post(
        &app,
        &token,
        json!({"location": cell(NEAR, &at(95), 500.0)}),
    )
    .await;
    assert!(
        events(&app).await.is_empty(),
        "a near cell fix never arrives"
    );
    post(&app, &token, json!({"location": fix(NEAR, &at(90))})).await;
    post(&app, &token, json!({"location": fix(NEAR, &at(88))})).await;
    assert_eq!(events(&app).await.len(), 1);
    // Far cell fixes: the first pending, the second 9 minutes on nothing, 10 minutes on "left".
    let first = at(40);
    post(&app, &token, json!({"location": cell(FAR, &first, 1000.0)})).await;
    post(
        &app,
        &token,
        json!({"location": cell(FAR, &at(31), 1000.0)}),
    )
    .await;
    assert_eq!(events(&app).await.len(), 1);
    post(
        &app,
        &token,
        json!({"location": cell(FAR, &at(30), 1000.0)}),
    )
    .await;
    assert_eq!(
        events(&app).await.last().unwrap(),
        &("zone_left".to_string(), stored(&first))
    );
}

/// Design 125b C10 (QA M2): "Here now" counts from the newest fine fix - a fresh cell fix never
/// keeps it alive; no "At Home" badge on a cell fix.
#[tokio::test]
async fn a_cell_fix_never_keeps_here_now() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    set_location(&app, id, "interval", 10).await;
    add_home(&app, id).await;
    post(&app, &token, json!({"location": fix(AWAY, &at(90))})).await;
    post(&app, &token, json!({"location": fix(NEAR, &at(70))})).await;
    post(&app, &token, json!({"location": fix(NEAR, &at(65))})).await;
    post(&app, &token, json!({"location": cell(NEAR, &at(1), 30.0)})).await;
    let (when, mode, interval) = crate::zones::freshness_inputs(&app.db, id).await.unwrap();
    assert!(!crate::zones::fresh(when, &mode, interval, Utc::now()));
    let page = app
        .get_page(&format!("/devices/{id}/zones"), &cookie)
        .await
        .text();
    assert!(!page.contains("data-here>Here now"), "{page}");
    let locate = app
        .get_page(&format!("/devices/locate?device={id}"), &cookie)
        .await
        .text();
    assert!(!locate.contains("At Home"), "no badge on a cell fix");
}

/// Design 131: a Wi-Fi fix with what confirmed it (`check`), as the launcher sends it.
fn wifi(place: (f64, f64), captured_at: &str, check: Option<&str>) -> Value {
    let mut fix = json!({"latitude": place.0, "longitude": place.1, "accuracy_meters": 40.0,
           "captured_at": captured_at, "provider": "vibb_wifi"});
    if let Some(check) = check {
        fix["check"] = json!(check);
    }
    fix
}

/// Design 131: a Wi-Fi fix that nothing confirmed never makes an arrival, never keeps "Here now"
/// and is no "At Home" - Locate calls it "Wi-Fi estimate"; a satellite fix's arrival it confirms
/// within ten minutes; a linked one is a fine fix and shows no word.
#[tokio::test]
async fn a_wifi_fix_alone_is_an_estimate() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    set_location(&app, id, "interval", 10).await;
    add_home(&app, id).await;
    post(&app, &token, json!({"location": fix(AWAY, &at(90))})).await;
    post(&app, &token, json!({"location": fix(AWAY, &at(85))})).await;
    // The Wi-Fi alone at home, twice: no arrival, no "Here now".
    post(&app, &token, json!({"location": wifi(NEAR, &at(30), None)})).await;
    post(&app, &token, json!({"location": wifi(NEAR, &at(25), None)})).await;
    assert!(events(&app).await.is_empty());
    let (when, mode, interval) = crate::zones::freshness_inputs(&app.db, id).await.unwrap();
    assert!(!crate::zones::fresh(when, &mode, interval, Utc::now()));
    let locate = app
        .get_page(&format!("/devices/locate?device={id}"), &cookie)
        .await
        .text();
    assert!(locate.contains("Wi-Fi estimate"), "{locate}");
    assert!(
        !locate.to_lowercase().contains("at home"),
        "no badge on the Wi-Fi alone"
    );
    let nb = app
        .get_page(&format!("/devices/locate?device={id}&lang=nb"), &cookie)
        .await
        .text();
    assert!(nb.contains("Wi-Fi-anslag"), "{nb}");
    assert!(
        !nb.to_lowercase().contains("i sonen"),
        "no badge on the Wi-Fi alone"
    );
    // A still re-send of it refreshes nothing either.
    post(
        &app,
        &token,
        json!({"location": wifi(NEAR, &at(25), None), "zone_watch": {"fences": 1,
            "motion_sensor": true, "location_on": true, "background_location": true,
            "mock_ignored": 0, "still": true}}),
    )
    .await;
    let (when, mode, interval) = crate::zones::freshness_inputs(&app.db, id).await.unwrap();
    assert!(!crate::zones::fresh(when, &mode, interval, Utc::now()));
    // The walk home: satellites inside, the Wi-Fi alone 3 minutes later confirms the arrival.
    let first = at(10);
    post(&app, &token, json!({"location": fix(NEAR, &first)})).await;
    post(&app, &token, json!({"location": wifi(NEAR, &at(7), None)})).await;
    assert_eq!(
        events(&app).await,
        [("zone_arrived".to_string(), stored(&first))]
    );
    // A linked Wi-Fi fix is a fine fix: stored with its check, "At Home", no word.
    post(
        &app,
        &token,
        json!({"location": wifi(NEAR, &at(1), Some("link"))}),
    )
    .await;
    let check: Option<String> = sqlx::query_scalar(
        "SELECT fix_check FROM device_locations ORDER BY captured_at DESC LIMIT 1",
    )
    .fetch_one(&app.db)
    .await
    .unwrap();
    assert_eq!(check.as_deref(), Some("link"));
    let (when, mode, interval) = crate::zones::freshness_inputs(&app.db, id).await.unwrap();
    assert!(crate::zones::fresh(when, &mode, interval, Utc::now()));
    let locate = app
        .get_page(&format!("/devices/locate?device={id}"), &cookie)
        .await
        .text();
    assert!(locate.contains("at Home"), "{locate}");
    assert!(!locate.contains("Wi-Fi estimate"));
    // A check is kept only on a Wi-Fi provider, and only a known one.
    post(
        &app,
        &token,
        json!({"location": {"latitude": NEAR.0, "longitude": NEAR.1, "accuracy_meters": 10.0,
            "captured_at": at(0), "provider": "gps", "check": "link"}}),
    )
    .await;
    let check: Option<String> = sqlx::query_scalar(
        "SELECT fix_check FROM device_locations ORDER BY captured_at DESC LIMIT 1",
    )
    .fetch_one(&app.db)
    .await
    .unwrap();
    assert_eq!(check, None);
    assert_eq!(
        crate::models::fix_check(Some("vibb_apple"), Some("gnss")),
        Some("gnss")
    );
    assert_eq!(
        crate::models::fix_check(Some("vibb_wifi"), Some("sure")),
        None
    );
    assert_eq!(
        crate::models::fix_check(Some("vibb_cell"), Some("link")),
        None
    );
    assert_eq!(crate::models::fix_check(None, Some("link")), None);
}

/// Design 131 (the owner's Q4, 2026-11-24): the disagreements are one quiet security-log line, at
/// most one a day with the rises between summed; no Attention row; a re-enrolment clears the count.
#[tokio::test]
async fn the_wifi_disagreements_are_a_quiet_line() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _token) = app.enrolled_device("Anna").await;
    let w = |n| crate::zones::ZoneWatch {
        fences: 1,
        motion_sensor: true,
        location_on: true,
        background_location: true,
        mock_ignored: 0,
        wifi_disagreed: n,
    };
    let now = Utc::now();
    let rise = |n, at| {
        let db = app.db.clone();
        async move {
            crate::zones::wifi_disagreed_rise(&db, id, Some(&w(n)), at)
                .await
                .unwrap()
        }
    };
    assert!(rise(1, now).await.is_some());
    assert!(rise(1, now).await.is_none(), "no rise");
    assert!(
        rise(3, now + Duration::hours(1)).await.is_none(),
        "within the day"
    );
    assert!(rise(4, now + Duration::hours(25)).await.is_some());
    let lines = super::security_words(&app, "phone_wifi_disagreed", crate::i18n::Lang::En).await;
    assert_eq!(
        lines,
        ["phone 1: 1 time (1 in all)", "phone 1: 3 times (4 in all)"]
    );
    let nb = super::security_words(&app, "phone_wifi_disagreed", crate::i18n::Lang::Nb).await;
    assert!(nb[1].ends_with("3 ganger (4 i alt)"), "{nb:?}");
    // A lower count (the launcher's data cleared) is taken silently.
    assert!(rise(2, now + Duration::hours(50)).await.is_none());
    // No Attention row, no orange line: the summary and Locate say nothing of it.
    for page in [
        format!("/devices/{id}"),
        format!("/devices/locate?device={id}"),
    ] {
        let text = app.get_page(&page, &cookie).await.text();
        assert!(!text.contains("disagreed"), "{page}");
    }
    // A re-enrolment clears the count and its line's time.
    let code = app.new_code(id, crate::enrollment::Kind::Qr).await;
    let res = app
        .request(
            Method::POST,
            "/api/devices/enroll",
            None,
            Some(crate::tests::enroll_body(&code)),
        )
        .await;
    assert_eq!(res.status, StatusCode::OK);
    let after: (Option<i64>, Option<String>) =
        sqlx::query_as("SELECT wifi_disagreed_logged, wifi_disagreed_at FROM devices WHERE id = ?")
            .bind(id)
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert_eq!(after, (None, None));
}

/// Design 159 D11 (rule 2), the owner's return of 2026-12-14 as reports: the crossing's `gps` fix
/// surely inside, then the home router's `link` fix unsure by its accuracy (centre inside) 2 min
/// later - the arrival at the second report, at the GPS fix's time, pushed (news: confirmed 12 min
/// ago). A blocked router is no confirmed one.
#[tokio::test]
async fn a_link_fix_confirms_a_gps_started_arrival() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let mamma = app.admin_cookie().await;
    super::web_push::subscribe(&app, &mamma, super::web_push::ENDPOINT).await;
    set_location(&app, id, "interval", 10).await;
    let home = add_home(&app, id).await;
    sqlx::query(
        "INSERT INTO zone_networks (zone_id, ssid, bssid, blocked_at) \
         VALUES (?, 'Net-A', '00:00:5e:00:53:01', datetime('now'))",
    )
    .bind(home)
    .execute(&app.db)
    .await
    .unwrap();
    post(&app, &token, json!({"location": fix(AWAY, &at(90))})).await;
    post(&app, &token, json!({"location": fix(AWAY, &at(85))})).await;
    let link = |captured_at: &str| {
        json!({"latitude": NEAR.0, "longitude": NEAR.1, "accuracy_meters": 140.0,
               "captured_at": captured_at, "provider": "vibb_apple", "check": "link"})
    };
    let first = at(20);
    post(
        &app,
        &token,
        json!({"location": {"latitude": NEAR.0, "longitude": NEAR.1, "accuracy_meters": 22.0,
               "captured_at": first, "provider": "gps"}}),
    )
    .await;
    // Only a blocked router on Home: the link fix confirms nothing.
    post(&app, &token, json!({"location": link(&at(18))})).await;
    assert!(events(&app).await.is_empty());
    assert!(super::zones::pushed_to(&app).await.is_empty());
    // The router confirmed again: the next link fix, 8 min after the GPS fix, confirms.
    sqlx::query("UPDATE zone_networks SET blocked_at = NULL")
        .execute(&app.db)
        .await
        .unwrap();
    post(&app, &token, json!({"location": link(&at(12))})).await;
    assert_eq!(
        events(&app).await,
        [("zone_arrived".to_string(), stored(&first))]
    );
    assert_eq!(
        super::zones::pushed_to(&app).await,
        [super::web_push::ENDPOINT]
    );
}
