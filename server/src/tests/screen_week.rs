//! Design 161 §8: the Monday report (`screen_week::tick`) on a fixed clock - when it raises, what its push does, and
//! who gets it.

use chrono::{DateTime, Duration, NaiveDate, Utc};

use super::TestApp;

fn utc(text: &str) -> DateTime<Utc> {
    DateTime::parse_from_rfc3339(text)
        .unwrap()
        .with_timezone(&Utc)
}

fn day(text: &str) -> NaiveDate {
    NaiveDate::parse_from_str(text, "%Y-%m-%d").unwrap()
}

async fn zone(app: &TestApp, name: &str) {
    sqlx::query("UPDATE provisioning_settings SET time_zone = ? WHERE id = 1")
        .bind(name)
        .execute(&app.db)
        .await
        .unwrap();
}

/// Days stored for the phone, each an hour.
async fn days(app: &TestApp, id: i64, days: &[NaiveDate]) {
    for d in days {
        sqlx::query(
            "INSERT INTO screen_time_days (device_id, day, total_s, other_s) VALUES (?, ?, 3600, 3600)",
        )
        .bind(id)
        .bind(d.format("%Y-%m-%d").to_string())
        .execute(&app.db)
        .await
        .unwrap();
    }
}

/// A push subscription for `username`'s account.
async fn subscribe(app: &TestApp, username: &str) {
    sqlx::query(
        "INSERT INTO push_subscriptions \
         (admin_id, endpoint, p256dh, auth, origin, label, vapid_fp, state, session_epoch) \
         SELECT id, 'https://push.example/' || username, x'00', x'00', 'https://pwa.example', 'Test', 'fp', 'active', \
         session_epoch FROM admin_users WHERE username = ?",
    )
    .bind(username)
    .execute(&app.db)
    .await
    .unwrap();
}

/// The phone's `screen_week` events: `(dedup_key, [(endpoint, next_try_at)])`.
async fn raised(app: &TestApp, id: i64) -> Vec<(String, Vec<(String, Option<String>)>)> {
    let events: Vec<(i64, String)> = sqlx::query_as(
        "SELECT id, dedup_key FROM parent_events WHERE device_id = ? AND kind = 'screen_week' ORDER BY id",
    )
    .bind(id)
    .fetch_all(&app.db)
    .await
    .unwrap();
    let mut out = Vec::new();
    for (event, key) in events {
        let pushes: Vec<(String, Option<String>)> = sqlx::query_as(
            "SELECT s.endpoint, d.next_try_at FROM push_deliveries d \
             JOIN push_subscriptions s ON s.id = d.subscription_id WHERE d.event_id = ? ORDER BY s.endpoint",
        )
        .bind(event)
        .fetch_all(&app.db)
        .await
        .unwrap();
        out.push((key, pushes));
    }
    out
}

/// The week of 2026-12-07 (Monday) to 2026-12-13 (Sunday), in Oslo; the report on Monday 2026-12-14.
fn week(n: i64) -> Vec<NaiveDate> {
    (0..n)
        .map(|i| day("2026-12-07") + Duration::days(i))
        .collect()
}

/// Sunday's row in at 00:31: raised then, held to 08:00; a second tick raises nothing; 23:30 none; a removed parent and
/// one whose switch is off get no push, the event stored all the same.
#[tokio::test]
async fn sunday_in_raises_held_to_eight_and_once() {
    let app = TestApp::new().await;
    app.admin_cookie().await;
    app.admin_cookie_as("pappa", "Pappa").await;
    app.admin_cookie_as("bestemor", "Bestemor").await;
    for user in ["parent", "pappa", "bestemor"] {
        subscribe(&app, user).await;
    }
    sqlx::query(
        "INSERT INTO notification_prefs (admin_id, push_screen_week) SELECT id, 0 FROM admin_users WHERE username = 'pappa'",
    )
    .execute(&app.db)
    .await
    .unwrap();
    sqlx::query("UPDATE admin_users SET removed_at = datetime('now') WHERE username = 'bestemor'")
        .execute(&app.db)
        .await
        .unwrap();
    zone(&app, "Europe/Oslo").await;
    let (id, _) = app.enrolled_device("Testtelefon").await;
    days(&app, id, &week(7)).await;
    // Sunday 23:50 Oslo: not Monday yet.
    crate::screen_week::tick(&app.state, utc("2026-12-13T22:50:00Z")).await;
    assert!(raised(&app, id).await.is_empty());
    // Monday 00:31 Oslo.
    crate::screen_week::tick(&app.state, utc("2026-12-13T23:31:00Z")).await;
    assert_eq!(
        raised(&app, id).await,
        [(
            "2026-12-07".to_string(),
            vec![(
                "https://push.example/parent".to_string(),
                Some("2026-12-14 07:00:00".to_string())
            )]
        )]
    );
    crate::screen_week::tick(&app.state, utc("2026-12-14T09:00:00Z")).await;
    assert_eq!(raised(&app, id).await.len(), 1);
    let params: String =
        sqlx::query_scalar("SELECT params FROM parent_events WHERE kind = 'screen_week'")
            .fetch_one(&app.db)
            .await
            .unwrap();
    let params: serde_json::Value = serde_json::from_str(&params).unwrap();
    assert_eq!(params["avg_s"], 3600);
    assert_eq!(params["counted"], 7);

    // 23:30 Monday, another phone: raised without a push.
    let (late, _) = app.enrolled_device("Andre").await;
    days(&app, late, &week(7)).await;
    crate::screen_week::tick(&app.state, utc("2026-12-14T22:30:00Z")).await;
    assert_eq!(
        raised(&app, late).await,
        [("2026-12-07".to_string(), vec![])]
    );
}

/// Without Sunday: nothing before 12:00 Monday, raised at 12:00 with its push now; Sunday arriving later raises
/// nothing again. Two counted days: nothing. A missed Monday: Tuesday, inbox only.
#[tokio::test]
async fn noon_without_sunday_and_the_rest() {
    let app = TestApp::new().await;
    app.admin_cookie().await;
    subscribe(&app, "parent").await;
    zone(&app, "Europe/Oslo").await;
    let (id, _) = app.enrolled_device("Testtelefon").await;
    days(&app, id, &week(6)).await;
    let (two, _) = app.enrolled_device("To dager").await;
    days(&app, two, &week(2)).await;
    crate::screen_week::tick(&app.state, utc("2026-12-14T10:59:00Z")).await;
    assert!(raised(&app, id).await.is_empty());
    crate::screen_week::tick(&app.state, utc("2026-12-14T11:01:00Z")).await;
    assert_eq!(
        raised(&app, id).await,
        [(
            "2026-12-07".to_string(),
            vec![("https://push.example/parent".to_string(), None)]
        )]
    );
    days(&app, id, &[day("2026-12-13")]).await;
    crate::screen_week::tick(&app.state, utc("2026-12-14T12:00:00Z")).await;
    assert_eq!(raised(&app, id).await.len(), 1);
    assert!(raised(&app, two).await.is_empty());

    // A week whose Monday was missed: raised on Tuesday, no push.
    let (missed, _) = app.enrolled_device("Tredje").await;
    days(&app, missed, &week(7)).await;
    crate::screen_week::tick(&app.state, utc("2026-12-15T08:00:00Z")).await;
    assert_eq!(
        raised(&app, missed).await,
        [("2026-12-07".to_string(), vec![])]
    );
}

/// A Monday in a DST change (Iran's spring-forward at 00:00 on Monday 2021-03-22): 08:00 and 12:00 are local.
#[test]
fn a_dst_monday_keeps_local_hours() {
    use crate::parent_events::Push;
    let zone = crate::display_time::Zone::from_setting("Asia/Tehran");
    // 01:31 local (+04:30), Sunday in: held to 08:00 local = 03:30Z.
    assert_eq!(
        crate::screen_week::push_for(&zone, utc("2021-03-21T21:01:00Z"), true),
        Some(Push::Held(utc("2021-03-22T03:30:00Z")))
    );
    // 11:59 local without Sunday: waits; 12:01: now.
    assert_eq!(
        crate::screen_week::push_for(&zone, utc("2021-03-22T07:29:00Z"), false),
        None
    );
    assert_eq!(
        crate::screen_week::push_for(&zone, utc("2021-03-22T07:31:00Z"), false),
        Some(Push::Now)
    );
}
