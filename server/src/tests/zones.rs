//! Safe zones, step 1 (design 64): the fix stored once, every stored fix judged once in time
//! order, one event per crossing (inbox always, push while news, each parent's switches), the
//! zone's editor and its refusals, the Locate page's group, retention and the security log. Design
//! 135's family zones, links, stale forms and per-parent alerts are `tests::family_zones`.

use axum::http::{Method, StatusCode, header};
use chrono::{Duration, Utc};
use serde_json::json;

use super::web_push::{ENDPOINT, subscribe};
use super::{TestApp, assert_redirect, form_action_of};

/// 30 m from Home's centre (59.9139, 10.7522): inside with a good fix.
pub(super) const NEAR: (f64, f64) = (59.91417, 10.7522);
/// 1 km away.
pub(super) const AWAY: (f64, f64) = (59.9229, 10.7522);

const PAPPAS_ENDPOINT: &str = "https://web.push.apple.com/QK1-pappas-fake-endpoint";

pub(super) fn at(minutes_ago: i64) -> String {
    (Utc::now() - Duration::minutes(minutes_ago)).to_rfc3339()
}

/// A status report carrying one fix (accuracy 20 m).
pub(super) async fn report(app: &TestApp, token: &str, place: (f64, f64), captured_at: &str) {
    let res = app
        .request(
            Method::POST,
            "/api/devices/status",
            Some(token),
            Some(json!({
                "lock_reason": "NONE",
                "kiosk_engaged": true,
                "location": {"latitude": place.0, "longitude": place.1,
                             "accuracy_meters": 20.0, "captured_at": captured_at},
            })),
        )
        .await;
    assert_eq!(res.status, StatusCode::NO_CONTENT, "{}", res.text());
}

pub(super) async fn count(app: &TestApp, sql: &str) -> i64 {
    sqlx::query_scalar(sql).fetch_one(&app.db).await.unwrap()
}

/// Design 135: a family zone and its link to `device`, straight into the tables; the link's id.
pub(super) async fn insert_zone(
    app: &TestApp,
    device: i64,
    name: &str,
    latitude: f64,
    longitude: f64,
    radius_m: i64,
) -> i64 {
    let zone: i64 = sqlx::query_scalar(
        "INSERT INTO family_zones (name, latitude, longitude, radius_m) VALUES (?, ?, ?, ?) \
         RETURNING id",
    )
    .bind(name)
    .bind(latitude)
    .bind(longitude)
    .bind(radius_m)
    .fetch_one(&app.db)
    .await
    .unwrap();
    sqlx::query_scalar("INSERT INTO device_zones (device_id, zone_id) VALUES (?, ?) RETURNING id")
        .bind(device)
        .bind(zone)
        .fetch_one(&app.db)
        .await
        .unwrap()
}

/// The family zone of a link.
pub(super) async fn zone_of(app: &TestApp, link: i64) -> i64 {
    sqlx::query_scalar("SELECT zone_id FROM device_zones WHERE id = ?")
        .bind(link)
        .fetch_one(&app.db)
        .await
        .unwrap()
}

/// The fields a browser posts from the form whose action starts with `action` on `html`, as
/// drawn: its hidden and text inputs, and its checked checkboxes.
pub(super) fn drawn(html: &str, action: &str) -> Vec<(String, String)> {
    let form = super::tags(html, "form")
        .into_iter()
        .find(|f| f.attr("action").is_some_and(|a| a.starts_with(action)))
        .unwrap_or_else(|| panic!("no form posting to {action}"));
    let body = &html[form.start..];
    let body = &body[..body.find("</form>").unwrap()];
    let unescape = |v: &str| {
        v.replace("&#39;", "'")
            .replace("&quot;", "\"")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
    };
    super::tags(body, "input")
        .into_iter()
        .filter_map(|input| {
            let name = input.attr("name")?;
            let value = unescape(input.attr("value").unwrap_or(""));
            match input.attr("type") {
                Some("checkbox") => input.has("checked").then(|| {
                    (
                        name.to_string(),
                        if value.is_empty() {
                            "on".to_string()
                        } else {
                            value
                        },
                    )
                }),
                _ => Some((name.to_string(), value)),
            }
        })
        .collect()
}

/// `fields` with `name` set to `value` (`None`: left out, an unticked box).
pub(super) fn set(fields: &mut Vec<(String, String)>, name: &str, value: Option<&str>) {
    fields.retain(|(k, _)| k != name);
    if let Some(value) = value {
        fields.push((name.to_string(), value.to_string()));
    }
}

/// Posts `fields` (owned) as a form.
pub(super) async fn post(
    app: &TestApp,
    cookie: &str,
    path: &str,
    fields: &[(String, String)],
) -> super::TestResponse {
    let refs: Vec<(&str, &str)> = fields
        .iter()
        .map(|(k, v)| (k.as_str(), v.as_str()))
        .collect();
    app.request_form(Method::POST, path, Some(cookie), &refs)
        .await
}

/// Adds a family zone through its editor, opened from `device`'s Zones page with that phone ticked
/// (design 135 §5.3); the link's id.
async fn add_zone(app: &TestApp, cookie: &str, device: i64, fields: &[(&str, &str)]) -> i64 {
    let mut all: Vec<(String, String)> = fields
        .iter()
        .map(|(k, v)| (k.to_string(), v.to_string()))
        .collect();
    all.push(("device".to_string(), device.to_string()));
    all.push((format!("phone_{device}"), "on".to_string()));
    let res = post(app, cookie, "/zones", &all).await;
    assert_eq!(res.status, StatusCode::SEE_OTHER, "{}", res.text());
    sqlx::query_scalar("SELECT MAX(id) FROM device_zones WHERE device_id = ?")
        .bind(device)
        .fetch_one(&app.db)
        .await
        .unwrap()
}

/// The editor's save of the family zone `zone` as the page is drawn now, `changes` made on it.
async fn save_zone(
    app: &TestApp,
    cookie: &str,
    zone: i64,
    device: i64,
    changes: &[(&str, Option<&str>)],
) -> super::TestResponse {
    let html = app
        .get_page(&format!("/zones/{zone}?device={device}"), cookie)
        .await
        .text();
    let mut fields = drawn(&html, &format!("/zones/{zone}#"));
    for (name, value) in changes {
        set(&mut fields, name, *value);
    }
    post(app, cookie, &format!("/zones/{zone}"), &fields).await
}

async fn add_home(app: &TestApp, cookie: &str, device: i64) -> i64 {
    add_zone(
        app,
        cookie,
        device,
        &[
            ("name", "Home"),
            ("latitude", "59.9139"),
            ("longitude", "10.7522"),
            ("radius_m", "150"),
            ("notify_arrive", "on"),
            ("notify_leave", "on"),
        ],
    )
    .await
}

pub(super) async fn side(app: &TestApp, zone: i64) -> Option<String> {
    sqlx::query_scalar("SELECT side FROM device_zones WHERE id = ?")
        .bind(zone)
        .fetch_one(&app.db)
        .await
        .unwrap()
}

/// Mamma and Pappa each with a subscription; Pappa's "Zones" switch off.
async fn two_parents(app: &TestApp) -> String {
    let mamma = app.admin_cookie().await;
    subscribe(app, &mamma, ENDPOINT).await;
    let pappa = app.admin_cookie_as("pappa", "Pappa").await;
    subscribe(app, &pappa, PAPPAS_ENDPOINT).await;
    let on: Vec<(&str, &str)> = crate::parent_events::Kind::switches()
        .into_iter()
        .filter(|(name, _)| *name != "push_zones")
        .map(|(name, _)| (name, "on"))
        .collect();
    app.request_form(Method::POST, "/notifications/settings", Some(&pappa), &on)
        .await;
    mamma
}

/// Sends the due pushes; the endpoints they went to, sorted.
pub(super) async fn pushed_to(app: &TestApp) -> Vec<String> {
    crate::push::send_due(&app.state, Utc::now()).await.unwrap();
    let mut to: Vec<String> = app.pushes.take().into_iter().map(|r| r.endpoint).collect();
    to.sort();
    to
}

#[tokio::test]
async fn a_resent_fix_is_stored_once() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let fix = at(10);
    for _ in 0..3 {
        report(&app, &token, NEAR, &fix).await;
    }
    let rows = "SELECT COUNT(*) FROM device_locations";
    assert_eq!(
        count(&app, rows).await,
        1,
        "the cached fix in every report is one fix"
    );
    // The same instant written another way is the same fix (stored normalised).
    let same = chrono::DateTime::parse_from_rfc3339(&fix)
        .unwrap()
        .with_timezone(&chrono::FixedOffset::east_opt(3600).unwrap())
        .to_rfc3339();
    report(&app, &token, NEAR, &same).await;
    assert_eq!(count(&app, rows).await, 1);
    // Another time, or another place at that time, is another fix.
    report(&app, &token, NEAR, &at(9)).await;
    report(&app, &token, AWAY, &fix).await;
    assert_eq!(count(&app, rows).await, 3);
    // Another phone's identical fix is its own.
    let (_, other) = app.enrolled_device("Emil").await;
    report(&app, &other, NEAR, &fix).await;
    assert_eq!(count(&app, rows).await, 4);
    let mine: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM device_locations WHERE device_id = ?")
        .bind(id)
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(mine, 3);
}

/// The whole pipeline: the first side silent, a crossing raised once at its first fix, the inbox
/// worded from the parameters, the push to the parent whose switch is on.
#[tokio::test]
async fn a_report_pair_raises_one_arrival_for_the_parents_who_want_it() {
    let app = TestApp::new().await;
    let mamma = two_parents(&app).await;
    let (id, token) = app.enrolled_device("Anna").await;
    let home = add_home(&app, &mamma, id).await;
    // Away twice, a minute or more apart: the first side, silent.
    report(&app, &token, AWAY, &at(40)).await;
    report(&app, &token, AWAY, &at(35)).await;
    assert_eq!(side(&app, home).await.as_deref(), Some("outside"));
    assert_eq!(count(&app, "SELECT COUNT(*) FROM parent_events").await, 0);
    // Home: one fix is pending, the second confirms - at the first's time.
    let first = at(10);
    report(&app, &token, NEAR, &first).await;
    assert_eq!(count(&app, "SELECT COUNT(*) FROM parent_events").await, 0);
    let second = at(5);
    report(&app, &token, NEAR, &second).await;
    // The cached fix again and again: nothing more.
    report(&app, &token, NEAR, &second).await;
    report(&app, &token, NEAR, &second).await;
    let events: Vec<(String, String, String, String, Option<String>, String)> = sqlx::query_as(
        "SELECT kind, dedup_key, title, summary, params, happened_at FROM parent_events",
    )
    .fetch_all(&app.db)
    .await
    .unwrap();
    assert_eq!(events.len(), 1, "{events:?}");
    let (kind, key, title, summary, params, happened) = &events[0];
    assert_eq!(kind, "zone_arrived");
    let stored_first = crate::models::checked_location(&crate::models::LocationReport {
        latitude: NEAR.0,
        longitude: NEAR.1,
        accuracy_meters: Some(20.0),
        captured_at: first.clone(),
        ..Default::default()
    })
    .unwrap();
    assert_eq!(key, &format!("{home}:inside:{stored_first}"));
    assert_eq!(
        happened, &stored_first,
        "the crossing's time is the first fix of the pair"
    );
    assert_eq!(
        (title.as_str(), summary.as_str()),
        ("", ""),
        "no prose stored"
    );
    let params: serde_json::Value = serde_json::from_str(params.as_deref().unwrap()).unwrap();
    assert_eq!(params["zone"], "Home");
    assert_eq!(params["phone"], "Anna");
    assert_eq!(params["direction"], "arrived");
    assert_eq!(params["zone_id"], home);
    assert_eq!(side(&app, home).await.as_deref(), Some("inside"));
    // Pushed to Mamma only (Pappa's "Zones" is off), with the words.
    let to = pushed_to(&app).await;
    assert_eq!(to, [ENDPOINT]);
    // The inbox says it, from the parameters.
    let inbox = app.get_page("/notifications", &mamma).await;
    assert!(
        inbox.text().contains("Anna arrived at Home"),
        "{}",
        inbox.text()
    );
    // And leaving again is one more.
    report(&app, &token, AWAY, &at(3)).await;
    report(&app, &token, AWAY, &at(1)).await;
    let kinds: Vec<String> = sqlx::query_scalar("SELECT kind FROM parent_events ORDER BY id")
        .fetch_all(&app.db)
        .await
        .unwrap();
    assert_eq!(kinds, ["zone_arrived", "zone_left"]);
    let push: serde_json::Value = {
        crate::push::send_due(&app.state, Utc::now()).await.unwrap();
        let sent = app.pushes.take();
        assert_eq!(sent.len(), 1);
        super::web_push::payload(&sent[0])
    };
    assert_eq!(push["notification"]["title"], "Anna: left Home", "{push}");
}

#[tokio::test]
async fn the_switches_and_old_news() {
    let app = TestApp::new().await;
    let mamma = two_parents(&app).await;
    let (id, token) = app.enrolled_device("Anna").await;
    // Design 135 decision 7: Arrive off (this parent's, for this phone and zone) leaves the event
    // in the inbox and only stops the push.
    let school = add_zone(
        &app,
        &mamma,
        id,
        &[
            ("name", "School"),
            ("latitude", "59.9139"),
            ("longitude", "10.7522"),
            ("radius_m", "150"),
        ],
    )
    .await;
    let page = app
        .get_page(&format!("/devices/{id}/zones"), &mamma)
        .await
        .text();
    let mut fields = drawn(&page, &format!("/devices/{id}/zones#"));
    set(&mut fields, &format!("arrive_{school}"), None);
    let res = post(&app, &mamma, &format!("/devices/{id}/zones"), &fields).await;
    assert!(res.status.is_redirection(), "{}", res.text());
    report(&app, &token, AWAY, &at(50)).await;
    report(&app, &token, AWAY, &at(45)).await;
    report(&app, &token, NEAR, &at(4)).await;
    report(&app, &token, NEAR, &at(2)).await;
    assert_eq!(side(&app, school).await.as_deref(), Some("inside"));
    assert_eq!(
        count(
            &app,
            "SELECT COUNT(*) FROM parent_events WHERE kind = 'zone_arrived'"
        )
        .await,
        1
    );
    assert_eq!(count(&app, "SELECT COUNT(*) FROM push_deliveries").await, 0);
    // A departure confirmed by a fix 3 hours old (a phone back after a day without data): in the
    // inbox, never pushed.
    sqlx::query("DELETE FROM device_locations")
        .execute(&app.db)
        .await
        .unwrap();
    sqlx::query("UPDATE device_zones SET evaluated_at = NULL, evaluated_fix_id = NULL")
        .execute(&app.db)
        .await
        .unwrap();
    report(&app, &token, AWAY, &at(200)).await;
    report(&app, &token, AWAY, &at(180)).await;
    assert_eq!(
        count(
            &app,
            "SELECT COUNT(*) FROM parent_events WHERE kind = 'zone_left'"
        )
        .await,
        1
    );
    assert_eq!(count(&app, "SELECT COUNT(*) FROM push_deliveries").await, 0);
    assert!(pushed_to(&app).await.is_empty());
}

#[tokio::test]
async fn a_moved_zone_forgets_its_side_and_a_rename_keeps_it() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Telefon 1").await;
    report(&app, &token, AWAY, &at(60)).await;
    let home = add_home(&app, &cookie, id).await;
    // The history before the zone is never judged: its cursor is at the newest fix.
    let cursor: Option<i64> = sqlx::query_scalar("SELECT evaluated_fix_id FROM device_zones")
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(cursor, Some(1));
    report(&app, &token, NEAR, &at(20)).await;
    report(&app, &token, NEAR, &at(10)).await;
    assert_eq!(side(&app, home).await.as_deref(), Some("inside"));
    assert_eq!(count(&app, "SELECT COUNT(*) FROM parent_events").await, 0);
    let zone = zone_of(&app, home).await;
    let save = |changes: Vec<(&'static str, Option<&'static str>)>| {
        let app = &app;
        let cookie = cookie.clone();
        async move {
            let res = save_zone(app, &cookie, zone, id, &changes).await;
            assert_redirect(
                &res,
                &format!("/devices/{id}/zones?zone=saved&zone_id={zone}"),
                Some(&format!("zone-{zone}")),
            );
            app.assert_lands(&res, &cookie).await;
        }
    };
    // A rename: the side stays.
    save(vec![("name", Some("Hjemme"))]).await;
    assert_eq!(side(&app, home).await.as_deref(), Some("inside"));
    // A wider circle: unknown again, silently set by the next pair.
    save(vec![("radius_m", Some("300"))]).await;
    assert_eq!(side(&app, home).await, None);
    report(&app, &token, NEAR, &at(4)).await;
    report(&app, &token, NEAR, &at(2)).await;
    assert_eq!(side(&app, home).await.as_deref(), Some("inside"));
    assert_eq!(count(&app, "SELECT COUNT(*) FROM parent_events").await, 0);
    // The security log names the phone and the zone, never a coordinate.
    let kinds: Vec<String> = sqlx::query_scalar(
        "SELECT event_type FROM security_events WHERE event_type LIKE 'zone_%' ORDER BY id",
    )
    .fetch_all(&app.db)
    .await
    .unwrap();
    let mut log: Vec<(String, String)> = Vec::new();
    for kind in ["zone_added", "zone_linked", "zone_changed"] {
        for words in super::security_words(&app, kind, crate::i18n::Lang::En).await {
            log.push((kind.to_string(), words));
        }
    }
    assert_eq!(
        kinds,
        ["zone_added", "zone_linked", "zone_changed", "zone_changed"]
    );
    // Design 135 §8: the family's lines name the zone; a link names the phone.
    assert_eq!(
        log,
        [
            ("zone_added".to_string(), "Home, 150 m".to_string()),
            (
                "zone_linked".to_string(),
                format!("phone {id} (Telefon 1): Home")
            ),
            (
                "zone_changed".to_string(),
                "Hjemme. Renamed from Home.".to_string()
            ),
            (
                "zone_changed".to_string(),
                "Hjemme. Radius 150 → 300 m.".to_string()
            ),
        ]
    );
    assert!(
        log.iter()
            .all(|(_, d)| !d.contains("59.") && !d.contains("10.75"))
    );
    // A new phone in the row: the sides go, the old phone's fixes are never judged again.
    let code = app.new_code(id, crate::enrollment::Kind::Qr).await;
    let res = app
        .request(
            Method::POST,
            "/api/devices/enroll",
            None,
            Some(crate::tests::enroll_body(&code)),
        )
        .await;
    assert_eq!(res.status, StatusCode::OK, "{}", res.text());
    assert_eq!(side(&app, home).await, None);
}

/// A fix stored but not judged (a crash or an error between the intake's two steps, or any other
/// path) is judged at the next report, once.
#[tokio::test]
async fn a_stored_fix_the_zones_have_not_judged_is_judged_next_time_once() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let home = add_home(&app, &cookie, id).await;
    let t45 = at(45);
    report(&app, &token, AWAY, &at(50)).await;
    report(&app, &token, AWAY, &t45).await;
    // Two fixes at Home written past the intake.
    for minutes in [20, 15] {
        sqlx::query(
            "INSERT INTO device_locations (device_id, latitude, longitude, accuracy_meters, \
             captured_at) VALUES (?, ?, ?, 20, ?)",
        )
        .bind(id)
        .bind(NEAR.0)
        .bind(NEAR.1)
        .bind(crate::zones::instant(
            Utc::now() - Duration::minutes(minutes),
        ))
        .execute(&app.db)
        .await
        .unwrap();
    }
    assert_eq!(side(&app, home).await.as_deref(), Some("outside"));
    // The next report re-sends an old fix: nothing new stored, the two judged.
    report(&app, &token, AWAY, &t45).await;
    assert_eq!(
        count(&app, "SELECT COUNT(*) FROM device_locations").await,
        4
    );
    assert_eq!(side(&app, home).await.as_deref(), Some("inside"));
    assert_eq!(count(&app, "SELECT COUNT(*) FROM parent_events").await, 1);
    report(&app, &token, AWAY, &t45).await;
    assert_eq!(count(&app, "SELECT COUNT(*) FROM parent_events").await, 1);
    // A late fix older than the cursor is stored for the trail, never judged.
    report(&app, &token, AWAY, &at(30)).await;
    report(&app, &token, AWAY, &at(29)).await;
    assert_eq!(side(&app, home).await.as_deref(), Some("inside"));
    assert_eq!(
        count(&app, "SELECT COUNT(*) FROM device_locations").await,
        6
    );
}

#[tokio::test]
async fn zone_events_go_with_the_location_history() {
    let app = TestApp::new().await;
    let (id, _) = app.enrolled_device("Anna").await;
    for (kind, key) in [
        ("zone_arrived", "a"),
        ("zone_left", "b"),
        ("unseen_boot", "c"),
        // Design 97 §6: a roaming notice names the country - it goes with them.
        ("roaming_started", "d"),
    ] {
        sqlx::query(
            "INSERT INTO parent_events (device_id, kind, dedup_key, title, summary, target, \
             happened_at, created_at) VALUES (?, ?, ?, '', '', '/x', '', datetime('now', '-8 days'))",
        )
        .bind(id)
        .bind(kind)
        .bind(key)
        .execute(&app.db)
        .await
        .unwrap();
    }
    // Kept 14 days: all stay.
    sqlx::query("UPDATE device_policy SET location_retention_days = 14")
        .execute(&app.db)
        .await
        .unwrap();
    crate::retention::prune(&app.db).await;
    assert_eq!(count(&app, "SELECT COUNT(*) FROM parent_events").await, 4);
    // 7 days: the zone events go, the other kind keeps its 90 days.
    sqlx::query("UPDATE device_policy SET location_retention_days = 7")
        .execute(&app.db)
        .await
        .unwrap();
    let pruned = crate::retention::prune(&app.db).await;
    assert_eq!(pruned.parent_events, 3);
    let left: Vec<String> = sqlx::query_scalar("SELECT kind FROM parent_events")
        .fetch_all(&app.db)
        .await
        .unwrap();
    assert_eq!(left, ["unseen_boot"]);
}

#[tokio::test]
async fn the_zone_page_adds_saves_and_deletes_landing_on_its_row() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Telefon 1").await;
    // No fix: the form says so, the coordinates empty.
    let page = app
        .get_page(&format!("/zones/new?device={id}"), &cookie)
        .await;
    assert_eq!(page.status, StatusCode::OK);
    let html = page.text();
    assert!(html.contains("data-note=\"no-fix\""));
    assert_eq!(form_action_of(&html, "name"), Some("/zones#zone-form"));
    assert!(html.contains("id=\"zone-form\""));
    assert!(html.contains("value=\"150\""), "the default radius");
    assert_eq!(
        super::input_checked(&html, &format!("phone_{id}"), "on"),
        Some(true),
        "opened from the phone: it is ticked"
    );
    assert_eq!(
        page.headers
            .get(header::CACHE_CONTROL)
            .map(|v| v.to_str().unwrap()),
        Some("no-store")
    );
    // With a fix the new zone starts there.
    report(&app, &token, NEAR, &at(5)).await;
    let html = app
        .get_page(&format!("/zones/new?device={id}"), &cookie)
        .await
        .text();
    assert!(html.contains("value=\"59.914170\""), "{html}");
    assert!(html.contains("data-use-phone"));
    assert!(html.contains("Use Telefon 1&#39;s location"), "{html}");
    // Added: back at its cell on the phone's Zones page, with its line there.
    let res = app
        .request_form(
            Method::POST,
            "/zones",
            Some(&cookie),
            &[
                ("name", "Home"),
                ("latitude", "59.9139"),
                ("longitude", "10.7522"),
                ("radius_m", "150"),
                ("device", &id.to_string()),
                (&format!("phone_{id}"), "on"),
            ],
        )
        .await;
    let link: i64 = count(&app, "SELECT MAX(id) FROM device_zones").await;
    let home = zone_of(&app, link).await;
    assert_redirect(
        &res,
        &format!("/devices/{id}/zones?zone=added&zone_id={home}"),
        Some(&format!("zone-{home}")),
    );
    app.assert_lands(&res, &cookie).await;
    let zones = app.get_page(res.location().unwrap(), &cookie).await.text();
    assert!(zones.contains("data-flash=\"zone\">Added."));
    assert!(zones.contains("150 m"));
    // Its page, the delete confirm; an unknown zone or phone is a 404.
    let html = app
        .get_page(&format!("/zones/{home}?device={id}"), &cookie)
        .await
        .text();
    assert!(html.contains("Delete Home? Used by Telefon 1."), "{html}");
    assert_eq!(
        form_action_of(&html, "name"),
        Some(format!("/zones/{home}#zone-form").as_str())
    );
    for path in ["/zones/999", "/devices/999/zones"] {
        assert_eq!(
            app.get_page(path, &cookie).await.status,
            StatusCode::NOT_FOUND,
            "{path}"
        );
    }
    let unknown = app.get_page("/devices/999/zones.json", &cookie).await;
    assert_eq!(unknown.status, StatusCode::NOT_FOUND, "code QA N-8");
    let res = app
        .request_form(Method::POST, "/zones/999/delete", Some(&cookie), &[])
        .await;
    assert_eq!(res.status, StatusCode::NOT_FOUND);
    // The old per-phone editor routes are gone.
    assert_eq!(
        app.get_page(&format!("/devices/{id}/zones/{home}"), &cookie)
            .await
            .status,
        StatusCode::NOT_FOUND
    );
    // zones.json: the circles, no-store.
    let json = app
        .get_page(&format!("/devices/{id}/zones.json"), &cookie)
        .await;
    assert_eq!(
        json.headers
            .get(header::CACHE_CONTROL)
            .map(|v| v.to_str().unwrap()),
        Some("no-store")
    );
    assert_eq!(
        json.json(),
        json!([{"id": link, "name": "Home", "latitude": 59.9139, "longitude": 10.7522,
                "radius_m": 150}]),
        "the phone's link, by the link's id"
    );
    // Deleted: back to #zones with the line.
    let res = app
        .request_form(
            Method::POST,
            &format!("/zones/{home}/delete"),
            Some(&cookie),
            &[("device", &id.to_string())],
        )
        .await;
    assert_redirect(
        &res,
        &format!("/devices/{id}/zones?zone=deleted"),
        Some("zones"),
    );
    app.assert_lands(&res, &cookie).await;
    assert_eq!(count(&app, "SELECT COUNT(*) FROM device_zones").await, 0);
    assert_eq!(count(&app, "SELECT COUNT(*) FROM family_zones").await, 0);
    let detail = super::security_words(&app, "zone_deleted", crate::i18n::Lang::En).await;
    assert_eq!(detail, ["Home (Telefon 1)"]);
    let facts: Option<String> =
        sqlx::query_scalar("SELECT detail FROM security_events WHERE event_type = 'zone_deleted'")
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert_eq!(facts, None, "a family line names no phone");
}

#[tokio::test]
async fn every_refusal_comes_back_at_the_form_with_nothing_written() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    let home = zone_of(&app, add_home(&app, &cookie, id).await).await;
    let long = "x".repeat(41);
    let base = |name: &'static str| {
        vec![
            ("name", name),
            ("latitude", "59.95"),
            ("longitude", "10.7"),
            ("radius_m", "200"),
        ]
    };
    let with = |mut fields: Vec<(&'static str, &'static str)>, key: &str, value: &'static str| {
        for field in fields.iter_mut() {
            if field.0 == key {
                field.1 = value;
            }
        }
        fields
    };
    let long: &'static str = Box::leak(long.into_boxed_str());
    let cases: Vec<(Vec<(&str, &str)>, &str)> = vec![
        (base(""), "name-error"),
        (base(long), "name-error"),
        (base("HOME"), "name-error"),
        (with(base("School"), "latitude", "95"), "latitude-error"),
        (with(base("School"), "latitude", "abc"), "latitude-error"),
        (with(base("School"), "longitude", "181"), "longitude-error"),
        (with(base("School"), "radius_m", "99"), "radius-error"),
        (with(base("School"), "radius_m", "2001"), "radius-error"),
    ];
    // The editor's save carries the values it was drawn with (design 135, decision 12): a name
    // differs from "Home", so it is checked.
    let drawn_home = [
        ("was_name", "Home"),
        ("was_latitude", "59.913900"),
        ("was_longitude", "10.752200"),
        ("was_radius_m", "150"),
    ];
    for path in ["/zones".to_string(), format!("/zones/{home}")] {
        for (fields, error) in &cases {
            if path.ends_with(&home.to_string()) && fields[0].1 == "HOME" {
                // Its own name in another case is the same zone renamed, not taken.
                continue;
            }
            let mut fields = fields.clone();
            if path != "/zones" {
                fields.extend(drawn_home);
            }
            let res = app
                .request_form(Method::POST, &path, Some(&cookie), &fields)
                .await;
            assert_eq!(res.status, StatusCode::BAD_REQUEST, "{path} {fields:?}");
            let html = res.text();
            assert!(
                html.contains(&format!("id=\"{error}\"")),
                "{path} {fields:?}"
            );
            assert!(html.contains("aria-invalid=\"true\""));
            assert!(
                html.contains("#zone-form\" id=\"zone-form\""),
                "the answer is at the form"
            );
            assert!(html.contains("data-flash=\"refused\""));
        }
    }
    let stored: (String, f64, i64) =
        sqlx::query_as("SELECT name, latitude, radius_m FROM family_zones")
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert_eq!(
        stored,
        ("Home".to_string(), 59.9139, 150),
        "nothing written"
    );
    assert_eq!(count(&app, "SELECT COUNT(*) FROM family_zones").await, 1);
    // Renaming to its own name in other letters is fine.
    let mut renamed = base("HOME");
    renamed.extend(drawn_home);
    let res = app
        .request_form(
            Method::POST,
            &format!("/zones/{home}"),
            Some(&cookie),
            &renamed,
        )
        .await;
    assert_eq!(res.status, StatusCode::SEE_OTHER);
}

#[tokio::test]
async fn the_zones_page_says_what_the_location_setting_means_for_zones() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    let locate = || async {
        app.get_page(&format!("/devices/locate?device={id}"), &cookie)
            .await
            .text()
    };
    let page = || async {
        app.get_page(&format!("/devices/{id}/zones"), &cookie)
            .await
            .text()
    };
    // No zones: Add Zone and a line, no warnings.
    let html = page().await;
    assert!(html.contains("id=\"zones\""));
    assert!(html.contains("data-row=\"add-zone\""));
    assert!(!html.contains("data-warning=\"zones-need-regularly\""));
    assert!(!locate().await.contains(" data-zones"));
    add_home(&app, &cookie, id).await;
    // Only when asked (a new phone's default): the orange row and Locate Regularly.
    let html = page().await;
    assert!(html.contains("data-warning=\"zones-need-regularly\""));
    assert!(
        locate().await.contains(" data-zones"),
        "the map asks for the circles"
    );
    let action = format!("/devices/{id}/location-policy#zones");
    assert!(html.contains(&format!("action=\"{action}\"")));
    let res = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/location-policy"),
            Some(&cookie),
            &[("mode", "interval"), ("back", "zones")],
        )
        .await;
    assert_redirect(&res, &format!("/devices/{id}/zones"), Some("zones"));
    app.assert_lands(&res, &cookie).await;
    let mode: (String, i64) = sqlx::query_as(
        "SELECT location_mode, location_interval_minutes FROM device_policy WHERE device_id = ?",
    )
    .bind(id)
    .fetch_one(&app.db)
    .await
    .unwrap();
    assert_eq!(mode, ("interval".to_string(), 30), "the interval kept");
    // Regularly: the footer's timing, no warning.
    let html = page().await;
    assert!(!html.contains("data-warning=\"zones-need-regularly\""));
    assert!(!html.contains("data-warning=\"zones-cant-watch\""));
    assert!(
        html.contains("within about two intervals (here 1 hour)"),
        "{html}"
    );
    // "Keep location on" off: the kid can turn it off.
    assert!(!html.contains("data-note=\"location-unlocked\""));
    sqlx::query("UPDATE device_policy SET lock_location = 0")
        .execute(&app.db)
        .await
        .unwrap();
    assert!(page().await.contains("data-note=\"location-unlocked\""));
    // Off: Locate's location-off row says the zones see nothing.
    sqlx::query("UPDATE device_policy SET location_mode = 'off'")
        .execute(&app.db)
        .await
        .unwrap();
    assert!(
        locate()
            .await
            .contains("Zones can&#39;t see where the phone is.")
    );
    // Design 113: the Zones page says it once, as an orange line.
    let html = page().await;
    assert!(!html.contains("data-note=\"location-unlocked\""));
    assert!(html.contains("data-warning=\"zones-cant-watch\""), "{html}");
    assert!(
        html.contains("<p>Location is off for this phone.</p>"),
        "{html}"
    );
}

#[tokio::test]
async fn here_now_the_fix_badge_and_the_summary_line() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let home = add_home(&app, &cookie, id).await;
    // Two zones far away: the Zones row counts all three (design 88).
    for (name, latitude) in [("Park", "60.5"), ("School", "61.0")] {
        add_zone(
            &app,
            &cookie,
            id,
            &[
                ("name", name),
                ("latitude", latitude),
                ("longitude", "10.7522"),
                ("radius_m", "150"),
            ],
        )
        .await;
    }
    report(&app, &token, NEAR, &at(20)).await;
    report(&app, &token, NEAR, &at(10)).await;
    assert_eq!(side(&app, home).await.as_deref(), Some("inside"));
    let html = app
        .get_page(&format!("/devices/locate?device={id}"), &cookie)
        .await
        .text();
    // The marker's bubble says it (design 88 revision 2: the age box went).
    assert!(
        html.contains("· within 20 m · at Home\""),
        "the popup's words: {html}"
    );
    // Design 88: the Zones row says it, the Zones page's row too.
    assert!(html.contains("3 · Here now: Home"), "{html}");
    assert!(
        app.get_page(&format!("/devices/{id}/zones"), &cookie)
            .await
            .text()
            .contains("data-here>Here now")
    );
    let summary = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    // The header's second line (the user's pick C, 2026-11-01): the zone and since when, the
    // clock alone today.
    let lines = super::status_lines(&summary);
    assert!(
        lines.last().is_some_and(|l| l.contains(" · Home since ")),
        "{lines:?}"
    );
    assert!(
        summary.contains("<span data-zone-now title=\""),
        "{summary}"
    );
    // The zone's pin (design 101) comes before it, in the same part.
    assert!(summary.contains("<svg class=\"pin\""), "{summary}");
    let nb = app
        .get_page(&format!("/devices/{id}?lang=nb"), &cookie)
        .await
        .text();
    let lines = super::status_lines(&nb);
    assert!(
        lines.last().is_some_and(|l| l.contains(" · Home siden ")),
        "{lines:?}"
    );
    // Notify Me About has the switch once.
    let settings = app
        .get_page("/notifications/settings", &cookie)
        .await
        .text();
    assert_eq!(settings.matches("name=\"push_zones\"").count(), 1);
    assert!(settings.contains("Zones: arrived and left"));
}

#[tokio::test]
async fn a_zone_needs_a_session() {
    let app = TestApp::new().await;
    let (id, _) = app.enrolled_device("Anna").await;
    for (method, path) in [
        (Method::GET, format!("/devices/{id}/zones.json")),
        (Method::GET, format!("/devices/{id}/zones")),
        (Method::POST, format!("/devices/{id}/zones")),
        (Method::GET, "/zones".to_string()),
        (Method::GET, "/zones/new".to_string()),
        (Method::POST, "/zones".to_string()),
        (Method::GET, "/zones/1".to_string()),
        (Method::POST, "/zones/1".to_string()),
        (Method::POST, "/zones/1/delete".to_string()),
    ] {
        let res = app.request_form(method, &path, None, &[]).await;
        assert_eq!(res.location(), Some("/login"), "{path}");
    }
}

/// The confirming fix's age alone decides the push (code QA Q-4): in Only when asked the first
/// fix may be hours old and the second the parent's fresh Update Location.
#[tokio::test]
async fn an_old_first_fix_with_a_fresh_confirming_one_is_pushed() {
    let app = TestApp::new().await;
    let mamma = two_parents(&app).await;
    let (id, token) = app.enrolled_device("Anna").await;
    let home = add_home(&app, &mamma, id).await;
    report(&app, &token, AWAY, &at(300)).await;
    report(&app, &token, AWAY, &at(290)).await;
    assert_eq!(side(&app, home).await.as_deref(), Some("outside"));
    report(&app, &token, NEAR, &at(180)).await;
    report(&app, &token, NEAR, &at(2)).await;
    let happened: String = sqlx::query_scalar("SELECT happened_at FROM parent_events")
        .fetch_one(&app.db)
        .await
        .unwrap();
    let age = Utc::now() - crate::display_time::parse_db_utc(&happened).unwrap();
    assert!(
        age > Duration::minutes(170),
        "told at the first fix, 3 h ago"
    );
    assert_eq!(
        pushed_to(&app).await,
        [ENDPOINT],
        "and pushed: the confirming fix is news"
    );
}

/// A second fix at a cursor's exact `captured_at` is fetched by its id (code QA Q-5): it moves
/// the zone's state.
#[tokio::test]
async fn a_fix_at_the_cursors_instant_is_judged_by_its_id() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let home = add_home(&app, &cookie, id).await;
    report(&app, &token, NEAR, &at(50)).await;
    report(&app, &token, NEAR, &at(45)).await;
    assert_eq!(side(&app, home).await.as_deref(), Some("inside"));
    // Two fixes at one instant, two places: the second is another fix, after the cursor.
    let instant = at(20);
    report(&app, &token, NEAR, &instant).await;
    let pending = "SELECT pending_side FROM device_zones";
    let none: Option<String> = sqlx::query_scalar(pending)
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(none, None);
    report(&app, &token, AWAY, &instant).await;
    let moved: Option<String> = sqlx::query_scalar(pending)
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(
        moved.as_deref(),
        Some("outside"),
        "the tie was fetched and judged"
    );
    let cursor: (String, i64) =
        sqlx::query_as("SELECT evaluated_at, evaluated_fix_id FROM device_zones")
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert_eq!(
        cursor.1,
        count(&app, "SELECT MAX(id) FROM device_locations").await
    );
}

/// A zone that can't be judged never costs the trail its fix (code QA Q-6); once it can, the fix
/// is judged, once.
#[tokio::test]
async fn a_zone_error_keeps_the_fix_and_judges_it_later() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let home = add_home(&app, &cookie, id).await;
    report(&app, &token, AWAY, &at(50)).await;
    report(&app, &token, AWAY, &at(45)).await;
    // A row that doesn't decode: every judging fails.
    sqlx::query("UPDATE family_zones SET radius_m = 'garbled'")
        .execute(&app.db)
        .await
        .unwrap();
    report(&app, &token, NEAR, &at(20)).await;
    report(&app, &token, NEAR, &at(15)).await;
    assert_eq!(
        count(&app, "SELECT COUNT(*) FROM device_locations").await,
        4,
        "stored"
    );
    assert_eq!(
        side(&app, home).await.as_deref(),
        Some("outside"),
        "not judged yet"
    );
    sqlx::query("UPDATE family_zones SET radius_m = 150")
        .execute(&app.db)
        .await
        .unwrap();
    // The next report (its fix the cached one again) judges both, once.
    let last = at(10);
    report(&app, &token, NEAR, &last).await;
    report(&app, &token, NEAR, &last).await;
    assert_eq!(side(&app, home).await.as_deref(), Some("inside"));
    assert_eq!(count(&app, "SELECT COUNT(*) FROM parent_events").await, 1);
}

/// "Here now", the summary's line and the fix's badge only say what is known now (code QA Q-1,
/// Q-2): the badge is the newest fix's own side; "Here now" and "At Home since" need no other
/// side pending and a fresh newest fix; a stale phone's row says when it was last seen there.
#[tokio::test]
async fn here_now_needs_the_newest_fix_to_agree_and_be_fresh() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let home = add_home(&app, &cookie, id).await;
    report(&app, &token, NEAR, &at(30)).await;
    report(&app, &token, NEAR, &at(25)).await;
    let locate = format!("/devices/locate?device={id}");
    let zones = format!("/devices/{id}/zones");
    let summary = format!("/devices/{id}");
    assert!(
        app.get_page(&zones, &cookie)
            .await
            .text()
            .contains("data-here>Here now")
    );
    // The first fix outside: pending. Nothing says "at Home" under a fix 1 km away.
    report(&app, &token, AWAY, &at(5)).await;
    assert_eq!(side(&app, home).await.as_deref(), Some("inside"));
    let html = app.get_page(&locate, &cookie).await.text();
    assert!(!html.contains("At Home"), "no badge for a fix outside");
    assert!(!html.contains("at Home\""), "nor in the popup");
    assert!(!html.contains("Here now"), "nor in the Zones row");
    let html = app.get_page(&zones, &cookie).await.text();
    assert!(!html.contains("data-here"));
    assert!(!html.contains("data-last-seen"));
    let page = app.get_page(&summary, &cookie).await.text();
    assert!(!page.contains("data-zone-now"));
    // Back inside, then the phone goes quiet: two hours later (Only when asked: 1 h) it is stale.
    report(&app, &token, NEAR, &at(4)).await;
    assert!(
        app.get_page(&summary, &cookie)
            .await
            .text()
            .contains("data-zone-now title=")
    );
    sqlx::query(
        "UPDATE device_locations SET captured_at = strftime('%Y-%m-%dT%H:%M:%fZ', captured_at, '-2 hours')",
    )
    .execute(&app.db)
    .await
    .unwrap();
    let html = app.get_page(&zones, &cookie).await.text();
    assert!(!html.contains("data-here"));
    assert!(html.contains("data-last-seen>Last seen at Home "), "{html}");
    assert!(
        app.get_page(&locate, &cookie)
            .await
            .text()
            .contains("· within 20 m · at Home\""),
        "the fix itself is still inside"
    );
    assert!(
        !app.get_page(&summary, &cookie)
            .await
            .text()
            .contains("data-zone-now")
    );
    // Regularly every 2 hours: 4 h is fresh.
    sqlx::query(
        "UPDATE device_policy SET location_mode = 'interval', location_interval_minutes = 120",
    )
    .execute(&app.db)
    .await
    .unwrap();
    assert!(
        app.get_page(&zones, &cookie)
            .await
            .text()
            .contains("data-here>Here now")
    );
    assert!(
        app.get_page(&summary, &cookie)
            .await
            .text()
            .contains("data-zone-now")
    );
}

/// A new zone takes a fresh newest fix as its pending side (the coordinator's decision on open
/// question 2): one more fix confirms it, silently; an old fix seeds nothing.
#[tokio::test]
async fn a_new_zone_counts_a_fresh_fix_as_pending() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    report(&app, &token, NEAR, &at(10)).await;
    let home = add_home(&app, &cookie, id).await;
    let pending: Option<String> = sqlx::query_scalar("SELECT pending_side FROM device_zones")
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(pending.as_deref(), Some("inside"));
    assert_eq!(side(&app, home).await, None);
    report(&app, &token, NEAR, &at(5)).await;
    assert_eq!(side(&app, home).await.as_deref(), Some("inside"));
    assert_eq!(
        count(&app, "SELECT COUNT(*) FROM parent_events").await,
        0,
        "silent"
    );
    // A fix 40 minutes old seeds nothing: Home linked to a second phone from its Zones page.
    let (emil, token) = app.enrolled_device("Emil").await;
    report(&app, &token, NEAR, &at(40)).await;
    let html = app
        .get_page(&format!("/devices/{emil}/zones"), &cookie)
        .await
        .text();
    let mut fields = drawn(&html, &format!("/devices/{emil}/zones#"));
    set(
        &mut fields,
        &format!("use_{}", zone_of(&app, home).await),
        Some("on"),
    );
    let res = post(&app, &cookie, &format!("/devices/{emil}/zones"), &fields).await;
    assert!(res.status.is_redirection(), "{}", res.text());
    let seeded: Option<String> =
        sqlx::query_scalar("SELECT pending_side FROM device_zones WHERE device_id = ?")
            .bind(emil)
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert_eq!(seeded, None);
}
