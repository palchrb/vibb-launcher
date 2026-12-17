//! Design 35 step 1: the parent's events from their real inputs (a status report, `pin-events`),
//! the battery latch, the bell, the inbox and Notify Me About, retention.

use axum::http::{Method, StatusCode};
use serde_json::{Value, json};

use super::settings_pages::check_forms;
use super::{Section, TestApp, assert_redirect, device_page};

/// `(kind, title)` of a phone's events, oldest first, worded in English.
async fn events(app: &TestApp, device: i64) -> Vec<(String, String)> {
    super::told_events(app, device, crate::i18n::Lang::En)
        .await
        .into_iter()
        .map(|(kind, title, _)| (kind, title))
        .collect()
}

async fn kinds(app: &TestApp, device: i64) -> Vec<String> {
    events(app, device)
        .await
        .into_iter()
        .map(|(k, _)| k)
        .collect()
}

fn ago(hours: i64) -> String {
    (chrono::Utc::now() - chrono::Duration::hours(hours))
        .to_rfc3339_opts(chrono::SecondsFormat::Millis, true)
}

fn call_state(at: &str) -> Value {
    json!({ "call_state": { "state": "managed", "last_emergency_call_at": at } })
}

async fn post_pin_events(app: &TestApp, token: &str, body: &Value) {
    let res = app
        .request(
            Method::POST,
            "/api/devices/pin-events",
            Some(token),
            Some(body.clone()),
        )
        .await;
    assert_eq!(res.status, StatusCode::NO_CONTENT);
}

#[tokio::test]
async fn each_kind_is_raised_once_from_its_real_input() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Anna").await;

    // An emergency call: raised once, however often the report repeats it.
    let call = ago(1);
    app.post_status(&token, call_state(&call)).await;
    app.post_status(&token, call_state(&call)).await;
    // Starts without the launcher: when the count rises.
    let boots = |count: i64| json!({ "unseen_boots": { "count": count, "last_at_ms": 1_760_000_000_000_i64 } });
    app.post_status(&token, boots(1)).await;
    app.post_status(&token, boots(1)).await;
    // A foreign app: when the set appears or changes, by the phone's name for it in the detail.
    let foreign = json!({
        "foreign_access": { "admins": ["org.example.spy"], "accessibility": [] },
        "installed_apps": [{ "package_name": "org.example.spy", "label": "Helper" }],
    });
    app.post_status(&token, foreign.clone()).await;
    app.post_status(&token, foreign.clone()).await;
    // Parent-PIN events: a use and a lockout (a wrong try is no event), posted twice.
    let now_ms = chrono::Utc::now().timestamp_millis();
    let pins = json!({ "events": [
        { "id": "0123456789abcdef0123456789abcdef", "kind": "unlocked", "entry": "override", "at_ms": now_ms - 60_000 },
        { "id": "1123456789abcdef0123456789abcdef", "kind": "wrong", "entry": "pin_lock", "at_ms": now_ms - 50_000, "failures": 1 },
        { "id": "2123456789abcdef0123456789abcdef", "kind": "lockout", "entry": "pin_lock", "at_ms": now_ms - 40_000,
          "until_ms": now_ms + 900_000, "level": 1 },
    ] });
    post_pin_events(&app, &token, &pins).await;
    post_pin_events(&app, &token, &pins).await;

    assert_eq!(
        events(&app, id).await,
        [
            ("emergency_call", "Anna called an emergency number"),
            ("unseen_boot", "Anna's phone started without Vibb One"),
            ("foreign_access", "An app may read the PIN on Anna's phone"),
            ("pin_used", "Parent PIN used on Anna's phone"),
            ("pin_lockout", "Parent PIN locked on Anna's phone"),
        ]
        .map(|(k, t)| (k.to_string(), t.to_string()))
    );
    // Design 70 §4: nothing stored as words - the columns are empty, the parameters hold the facts,
    // and the inbox words each row in the reader's language, the detail too.
    type Stored = (
        String,
        String,
        Option<String>,
        Option<String>,
        Option<String>,
    );
    let stored: Vec<Stored> = sqlx::query_as(
        "SELECT title, summary, detail, push_title, params FROM parent_events ORDER BY id",
    )
    .fetch_all(&app.db)
    .await
    .unwrap();
    assert_eq!(stored.len(), 5);
    for (title, summary, detail, push_title, params) in &stored {
        assert!(title.is_empty() && summary.is_empty(), "{title:?}");
        assert!(detail.is_none() && push_title.is_none());
        assert!(params.is_some());
    }
    let cookie = app.admin_cookie().await;
    let en = app.get_page("/notifications", &cookie).await.text();
    let nb = app.get_page("/notifications?lang=nb", &cookie).await.text();
    for (en_words, nb_words) in [
        (
            "Anna called an emergency number",
            "Anna ringte et nødnummer",
        ),
        (
            "Anna&#39;s phone started without Vibb One",
            "Annas mobil startet uten Vibb One",
        ),
        (
            "An app may read the PIN on Anna&#39;s phone",
            "En app kan lese PIN-koden på Annas mobil",
        ),
        ("1 app with device admin", "1 app med enhetsadministrator"),
        ("Device admin: Helper.", "Enhetsadministrator: Helper."),
        (
            "Parent PIN used on Anna&#39;s phone",
            "Foreldre-PIN brukt på Annas mobil",
        ),
        ("Time lock · ", "Tidslås · "),
        (
            "Parent PIN locked on Anna&#39;s phone",
            "Foreldre-PIN sperret på Annas mobil",
        ),
        (
            "Too many wrong tries · until ",
            "For mange feil forsøk · til ",
        ),
        (
            "Safe mode or a start cut short",
            "Sikkermodus eller en avbrutt start",
        ),
    ] {
        assert!(en.contains(en_words), "{en_words}");
        assert!(nb.contains(nb_words), "{nb_words}");
        assert!(!nb.contains(en_words), "{en_words} on the nb page");
    }
    // The push words per kind, in both languages (the sender words at send time).
    let zone = crate::display_time::Zone::load(&app.db, crate::i18n::Lang::En).await;
    let now = chrono::Utc::now();
    let pushed = |lang: crate::i18n::Lang| {
        stored
            .iter()
            .zip([
                "emergency_call",
                "unseen_boot",
                "foreign_access",
                "pin_used",
                "pin_lockout",
            ])
            .map(|((title, summary, _, push_title, params), kind)| {
                crate::parent_events::pushed(
                    kind,
                    title.clone(),
                    summary.clone(),
                    push_title.clone(),
                    None,
                    params.as_deref(),
                    &zone.in_lang(lang),
                    now,
                )
                .0
            })
            .collect::<Vec<_>>()
    };
    assert_eq!(
        pushed(crate::i18n::Lang::En),
        [
            "Anna: emergency call",
            "Anna's phone: started without Vibb One",
            "Anna's phone: an app may read the PIN",
            "Anna's phone: parent PIN used",
            "Anna's phone: parent PIN locked",
        ]
    );
    assert_eq!(
        pushed(crate::i18n::Lang::Nb),
        [
            "Anna: nødanrop",
            "Annas mobil: startet uten Vibb One",
            "Annas mobil: en app kan lese PIN-koden",
            "Annas mobil: foreldre-PIN brukt",
            "Annas mobil: foreldre-PIN sperret",
        ]
    );

    // The same again after it went away is a new event; a rising count is a new start.
    app.post_status(&token, json!({})).await;
    app.post_status(&token, foreign).await;
    app.post_status(&token, boots(2)).await;
    // A newer call is a new event; the old one in a later report is not.
    app.post_status(&token, call_state(&ago(0))).await;
    app.post_status(&token, call_state(&call)).await;
    assert_eq!(
        kinds(&app, id).await[5..],
        ["foreign_access", "unseen_boot", "emergency_call"]
    );
}

/// Design 70 §4: a row raised before slice 2 keeps its stored English on the nb page - the two
/// real shapes (qa-s-i18n-2-code L3): a 2026-10-25 `phone_off` with its words stored and
/// `{"location"}` for params, and an older `foreign_access` with a stored detail. Neither is
/// worded from its params; the detail reader keeps the stored one.
#[tokio::test]
async fn older_rows_keep_their_stored_english() {
    let app = TestApp::new().await;
    let (id, _) = app.enrolled_device("Anna").await;
    let insert = |kind: &'static str,
                  title: &'static str,
                  summary: &'static str,
                  detail: Option<&'static str>,
                  params: Option<&'static str>| {
        let app = &app;
        async move {
            sqlx::query(
                "INSERT INTO parent_events (device_id, kind, dedup_key, title, summary, target, \
                 detail, params, happened_at) VALUES (?, ?, ?, ?, ?, '/devices', ?, ?, datetime('now'))",
            )
            .bind(id)
            .bind(kind)
            .bind(format!("old-{kind}"))
            .bind(title)
            .bind(summary)
            .bind(detail)
            .bind(params)
            .execute(&app.db)
            .await
            .unwrap();
        }
    };
    insert(
        "phone_off",
        "Anna was turned off",
        "21:14 · battery 3 %, probably flat",
        Some("Last position from 21:10: shown on Locate"),
        Some(r#"{"location":{"lat":59.9,"lng":10.7,"at_ms":1761419400000}}"#),
    )
    .await;
    insert(
        "foreign_access",
        "An app may read the PIN on Anna",
        "1 app with device admin",
        Some("Device admin: Helper."),
        None,
    )
    .await;
    let cookie = app.admin_cookie().await;
    let nb = app.get_page("/notifications?lang=nb", &cookie).await.text();
    for stored in [
        "Anna was turned off",
        "21:14 · battery 3 %, probably flat",
        "Last position from 21:10: shown on Locate",
        "An app may read the PIN on Anna",
        "1 app with device admin",
        "Device admin: Helper.",
    ] {
        assert!(nb.contains(stored), "{stored} on the nb page");
    }
    assert!(!nb.contains("ble slått av") && !nb.contains("se kartet i Finn"));
    // The readers directly, in nb.
    let zone = crate::display_time::Zone::load(&app.db, crate::i18n::Lang::Nb).await;
    let now = chrono::Utc::now();
    let rows = super::told_events(&app, id, crate::i18n::Lang::Nb).await;
    assert_eq!(rows[0].1, "Anna was turned off");
    assert_eq!(rows[1].1, "An app may read the PIN on Anna");
    assert_eq!(
        crate::parent_events::detail(
            "foreign_access",
            "An app may read the PIN on Anna",
            Some("Device admin: Helper.".to_string()),
            None,
            &zone,
            now
        )
        .as_deref(),
        Some("Device admin: Helper.")
    );
    assert_eq!(
        crate::parent_events::detail(
            "phone_off",
            "Anna was turned off",
            Some("Last position from 21:10: shown on Locate".to_string()),
            Some(r#"{"location":{"lat":59.9,"lng":10.7,"at_ms":1761419400000}}"#),
            &zone,
            now
        )
        .as_deref(),
        Some("Last position from 21:10: shown on Locate")
    );
}

/// The emergency call compares with the previous report (§2.1): a call already reported before
/// an upgrade is not announced, nor a days-old call in a first report or after a report without
/// `call_state` (qa-35-s1-code N4).
#[tokio::test]
async fn an_old_emergency_call_is_not_announced() {
    let app = TestApp::new().await;
    // An older server stored the call in the previous report: the same instant, no event.
    let (id, token) = app.enrolled_device("Anna").await;
    let call = ago(3);
    sqlx::query("INSERT INTO device_status (device_id, lock_reason, kiosk_engaged, call_state_json) VALUES (?, 'NONE', 1, ?)")
        .bind(id)
        .bind(call_state(&call)["call_state"].to_string())
        .execute(&app.db)
        .await
        .unwrap();
    app.post_status(&token, call_state(&call)).await;
    assert!(events(&app, id).await.is_empty());
    // A phone's first report with a call two days old.
    let (ola, ola_token) = app.enrolled_device("Ola").await;
    let old = ago(48);
    app.post_status(&ola_token, call_state(&old)).await;
    app.post_status(&ola_token, call_state(&old)).await;
    // A report without `call_state`, then the old call again.
    app.post_status(&ola_token, json!({})).await;
    app.post_status(&ola_token, call_state(&old)).await;
    assert!(events(&app, ola).await.is_empty());
}

/// The latch's `AND battery_low_since IS NULL` (qa-35-s1-code L2): two reports that both read the
/// phone armed latch once, and the first latch's instant stays.
#[tokio::test]
async fn two_parallel_low_reports_latch_once() {
    let app = TestApp::new().await;
    let (id, _) = app.enrolled_device("Anna").await;
    let first = crate::parent_events::Phone::load(&app.db, id)
        .await
        .unwrap();
    let mut second = crate::parent_events::Phone::load(&app.db, id)
        .await
        .unwrap();
    second.now += chrono::Duration::seconds(5);
    let low = crate::models::BatteryReport {
        level: 12,
        charging: false,
        low: true,
    };
    crate::parent_events::battery_report(&app.state, &first, &low).await;
    crate::parent_events::battery_report(&app.state, &second, &low).await;
    assert_eq!(kinds(&app, id).await, ["low_battery"]);
    let latch: Option<String> =
        sqlx::query_scalar("SELECT battery_low_since FROM devices WHERE id = ?")
            .bind(id)
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert_eq!(
        latch,
        Some(
            first
                .now
                .to_rfc3339_opts(chrono::SecondsFormat::Millis, true)
        )
    );
}

/// Design 35 §2.5: one event per latch; plugged in and out while low is the same latch; re-armed
/// on battery above Android's level.
#[tokio::test]
async fn the_battery_latches_once() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let battery = |level: i64, charging: bool, low: bool| json!({ "battery": { "level": level, "charging": charging, "low": low } });
    let low_events = || async {
        kinds(&app, id)
            .await
            .into_iter()
            .filter(|k| k == "low_battery")
            .count()
    };
    let line = |html: &str| -> Option<String> {
        let start = html.find("data-battery>")? + "data-battery>".len();
        Some(html[start..start + html[start..].find('<').unwrap()].to_string())
    };

    // A report without `battery`: nothing, no line.
    app.post_status(&token, json!({})).await;
    assert_eq!(low_events().await, 0);
    assert_eq!(line(&app.get_page("/devices", &cookie).await.text()), None);

    app.post_status(&token, battery(14, false, true)).await;
    assert_eq!(low_events().await, 1);
    let title = events(&app, id)
        .await
        .into_iter()
        .find(|(kind, _)| kind == "low_battery")
        .unwrap()
        .1;
    assert_eq!(title, "Anna's phone is low on battery (14 %)");
    // Latched and on battery: the status lines lead with it (the user's pick C, 2026-11-01).
    let list = app.get_page("/devices?lang=nb", &cookie).await.text();
    assert_eq!(super::status_lines(&list), ["Lavt batteri, 14 %"]);
    let summary = app
        .get_page(&device_page(id, Section::Summary), &cookie)
        .await
        .text();
    assert_eq!(super::status_lines(&summary)[0], "Low battery, 14 %");
    assert!(
        summary.contains("<span class=\"tone-orange\" data-battery>Low battery, 14 %</span>"),
        "{summary}"
    );
    // Its words say "battery": no hidden "Battery" before them for a screen reader.
    assert!(
        summary.contains("</b></span><span class=\"tone-orange\" data-battery>"),
        "{summary}"
    );
    // Plugged in (Android clears `low`), unplugged at 12 % (`low` again): still the one latch.
    app.post_status(&token, battery(13, true, false)).await;
    app.post_status(&token, battery(12, false, true)).await;
    app.post_status(&token, battery(12, true, true)).await;
    assert_eq!(low_events().await, 1);
    // The line on the Devices row and the device page.
    for page in ["/devices".to_string(), device_page(id, Section::Summary)] {
        let html = app.get_page(&page, &cookie).await.text();
        assert_eq!(line(&html).as_deref(), Some("12 %, charging"), "{page}");
    }
    // On battery above the level: armed again; the next low is a second event.
    app.post_status(&token, battery(25, false, false)).await;
    let latch: Option<String> =
        sqlx::query_scalar("SELECT battery_low_since FROM devices WHERE id = ?")
            .bind(id)
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert_eq!(latch, None);
    app.post_status(&token, battery(15, false, true)).await;
    assert_eq!(low_events().await, 2);

    // A level out of range drops the battery, never the report.
    app.post_status(&token, json!({ "battery": { "level": 150, "charging": false, "low": true }, "lock_reason": "BEDTIME" })).await;
    app.post_status(&token, json!({ "battery": { "level": "x" } }))
        .await;
    let latest: Vec<(String, Option<i64>)> = sqlx::query_as(
        "SELECT lock_reason, battery_level FROM device_status WHERE device_id = ? ORDER BY id DESC LIMIT 2",
    )
    .bind(id)
    .fetch_all(&app.db)
    .await
    .unwrap();
    assert_eq!(
        latest,
        [("NONE".to_string(), None), ("BEDTIME".to_string(), None)]
    );
    assert_eq!(line(&app.get_page("/devices", &cookie).await.text()), None);
    assert_eq!(low_events().await, 2);
}

/// `n` unread events "Event 0." .. of the first phone, oldest first.
async fn many_events(app: &TestApp, n: i64) {
    sqlx::query(
        "WITH RECURSIVE c(x) AS (SELECT 0 UNION ALL SELECT x + 1 FROM c WHERE x + 1 < ?) \
         INSERT INTO parent_events (device_id, kind, dedup_key, title, summary, target, happened_at) \
         SELECT (SELECT MIN(id) FROM devices), 'pin_used', 'k' || x, 'Event ' || x || '.', 's', \
                '/devices', '2026-10-18T12:00:00.000Z' FROM c",
    )
    .bind(n)
    .execute(&app.db)
    .await
    .unwrap();
}

/// Three unread events of two phones, newest first.
async fn three_events(app: &TestApp) -> (i64, i64) {
    let (anna, anna_token) = app.enrolled_device("Anna").await;
    let (ola, ola_token) = app.enrolled_device("Emma <b>").await;
    app.post_status(&anna_token, call_state(&ago(1))).await;
    app.post_status(&ola_token, call_state(&ago(1))).await;
    app.post_status(
        &anna_token,
        json!({ "battery": { "level": 10, "charging": false, "low": true } }),
    )
    .await;
    (anna, ola)
}

#[tokio::test]
async fn the_bell_counts_on_every_tab_page() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    for (page, tab) in [
        ("/devices", "devices"),
        ("/apps", "apps"),
        ("/devices/locate", "locate"),
        ("/music", "music"),
        ("/settings", "settings"),
    ] {
        let html = app.get_page(page, &cookie).await.text();
        assert!(
            html.contains(&format!(
                "href=\"/notifications?from={tab}\" data-unread=\"0\" aria-label=\"Notifications\""
            )),
            "{page}: {html}"
        );
        assert!(!html.contains("bell-count"), "{page}");
    }
    three_events(&app).await;
    for page in [
        "/devices",
        "/apps",
        "/devices/locate",
        "/music",
        "/settings",
    ] {
        let html = app.get_page(page, &cookie).await.text();
        let bar = &html[html.find("<header class=\"band").unwrap()..];
        let bar = &bar[..bar.find("</header>").unwrap()];
        assert!(
            bar.contains("data-unread=\"3\" aria-label=\"Notifications, 3 unread\"")
                && bar.contains("<span class=\"bell-count\" aria-hidden=\"true\">3</span>"),
            "{page}: {bar}"
        );
    }
    let hub = app.get_page("/settings", &cookie).await.text();
    let row = &hub[hub.find("data-row=\"notifications\"").unwrap()..];
    // The hub's row leads to Notification Settings, where no event is (design 45 §1.6): no
    // count on it - the Settings tab's bell has it (qa-r5-b-code L2).
    let row = &row[..row.find("</a>").unwrap()];
    assert!(
        !row.contains("unread") && !row.contains("row-value"),
        "{row}"
    );
    // 99+ at most.
    many_events(&app, 100).await;
    let html = app.get_page("/devices", &cookie).await.text();
    assert!(html.contains("aria-hidden=\"true\">99+</span>"), "{html}");
}

/// Back never shows a read event as unread (qa-35-s1-code L4): the inbox is never stored, so the
/// back-forward cache doesn't keep it. The tab pages keep their cache (the bell may lag one
/// navigation after Back - accepted).
#[tokio::test]
async fn the_inbox_is_never_stored_the_tab_pages_keep_their_cache() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    for (page, cache) in [
        ("/notifications", "no-store"),
        ("/devices", "private, no-cache"),
        ("/apps", "private, no-cache"),
        ("/devices/locate", "private, no-cache"),
        ("/music", "private, no-cache"),
        ("/settings", "private, no-cache"),
    ] {
        let res = app.get_page(page, &cookie).await;
        assert_eq!(
            res.headers
                .get(axum::http::header::CACHE_CONTROL)
                .and_then(|v| v.to_str().ok()),
            Some(cache),
            "{page}"
        );
    }
}

/// Design 45: the inbox is the page alone - no settings form, a gear to Notification Settings -
/// and opening it reads exactly the rows it shows: they keep their dot this once, the gear's
/// `data-unread` (the app badge's source) carries what is left, a `?device=` filter leaves the
/// other phone's rows unread.
#[tokio::test]
async fn opening_the_inbox_reads_the_rows_it_shows() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (anna, ola) = three_events(&app).await;
    let unread = |app: &TestApp| {
        let db = app.db.clone();
        async move {
            sqlx::query_scalar::<_, i64>(
                "SELECT device_id FROM parent_events e WHERE NOT EXISTS (SELECT 1 FROM parent_event_reads r WHERE r.event_id = e.id) ORDER BY id",
            )
            .fetch_all(&db)
            .await
            .unwrap()
        }
    };
    // Emma's phone only: its one row read, Anna's two still unread (the badge says 2).
    let html = app
        .get_page(&format!("/notifications?from=music&device={ola}"), &cookie)
        .await
        .text();
    assert_eq!(html.matches("data-event=").count(), 1);
    assert_eq!(html.matches("class=\"unread-dot\"").count(), 1);
    assert!(
        html.contains(&format!("<option value=\"{ola}\" selected>")),
        "{html}"
    );
    assert!(
        html.contains(&format!(
            "href=\"/notifications/settings?from=music&#38;device={ola}\" \
             id=\"notification-settings\" data-unread=\"2\" aria-label=\"Notification settings\""
        )),
        "{html}"
    );
    assert!(!html.contains("Mark all"), "nothing left under the filter");
    assert_eq!(unread(&app).await, [anna, anna]);

    // All phones: the two still unread carry their dot, everything is read now.
    let page = app.get_page("/notifications?from=music", &cookie).await;
    assert_eq!(page.status, StatusCode::OK);
    let html = page.text();
    check_forms("/notifications", &html);
    assert_eq!(super::nav_current(&html), "");
    assert!(
        html.contains("<a class=\"nav-back\" href=\"/music\">"),
        "{html}"
    );
    assert_eq!(html.matches("class=\"unread-dot\"").count(), 2);
    assert_eq!(
        html.matches("<span class=\"visually-hidden\">Unread: </span>")
            .count(),
        2
    );
    assert!(html.contains("data-unread=\"0\""), "{html}");
    // No settings here: they are behind the gear.
    for settings in [
        "push-on-form",
        "id=\"devices\"",
        "id=\"events\"",
        "push_low_battery",
    ] {
        assert!(!html.contains(settings), "{settings}");
    }
    assert!(!html.contains("notifications.js"));
    // Newest first, the name escaped.
    let at = |text: &str| html.find(text).unwrap_or_else(|| panic!("{text}: {html}"));
    assert!(
        at("Anna&#39;s phone is low on battery (10 %)")
            < at("Emma &#60;b&#62; called an emergency number")
    );
    assert!(at("Emma &#60;b&#62; called") < at("Anna called an emergency number"));
    assert!(unread(&app).await.is_empty());
    // Back (a reload: the page is never stored) shows no dots - the rows are read, by design.
    let html = app
        .get_page("/notifications?from=music", &cookie)
        .await
        .text();
    assert!(!html.contains("unread-dot"));
    let html = app.get_page("/devices", &cookie).await.text();
    assert!(html.contains("data-unread=\"0\""), "the bell follows");
}

#[tokio::test]
async fn the_inbox_rows_open_and_mark_all_as_read() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (anna, ola) = three_events(&app).await;
    // A row's tap marks it read and goes where it happened.
    let call: i64 = sqlx::query_scalar(
        "SELECT id FROM parent_events WHERE device_id = ? AND kind = 'emergency_call'",
    )
    .bind(anna)
    .fetch_one(&app.db)
    .await
    .unwrap();
    let res = app
        .request_form(
            Method::POST,
            &format!("/notifications/{call}/open"),
            Some(&cookie),
            &[],
        )
        .await;
    assert_redirect(&res, &format!("/devices/{anna}/calls"), None);
    let html = app.get_page("/devices", &cookie).await.text();
    assert!(html.contains("data-unread=\"2\""), "{html}");
    // An event gone meanwhile, or a target that isn't a local path: back to the inbox.
    let res = app
        .request_form(
            Method::POST,
            "/notifications/999/open",
            Some(&cookie),
            &[("from", "music"), ("device", &ola.to_string())],
        )
        .await;
    assert_redirect(
        &res,
        &format!("/notifications?from=music&device={ola}"),
        Some("inbox"),
    );
    sqlx::query("UPDATE parent_events SET target = '//evil.example/x' WHERE id = ?")
        .bind(call)
        .execute(&app.db)
        .await
        .unwrap();
    let res = app
        .request_form(
            Method::POST,
            &format!("/notifications/{call}/open"),
            Some(&cookie),
            &[],
        )
        .await;
    assert_redirect(&res, "/notifications?from=devices", Some("inbox"));

    // Mark All as Read, for one phone: the rest of the shown phone's (an older page's) go.
    let res = app
        .request_form(
            Method::POST,
            "/notifications/read-all",
            Some(&cookie),
            &[("from", "apps"), ("device", &anna.to_string())],
        )
        .await;
    assert_redirect(
        &res,
        &format!("/notifications?from=apps&device={anna}"),
        Some("inbox"),
    );
    let unread: Vec<i64> =
        sqlx::query_scalar("SELECT device_id FROM parent_events e WHERE NOT EXISTS (SELECT 1 FROM parent_event_reads r WHERE r.event_id = e.id)")
            .fetch_all(&app.db)
            .await
            .unwrap();
    assert_eq!(unread, [ola]);
    let res = app
        .request_form(Method::POST, "/notifications/read-all", Some(&cookie), &[])
        .await;
    assert_redirect(&res, "/notifications?from=devices", Some("inbox"));
    app.assert_lands(&res, &cookie).await;
    // The routes need a session; a signed-out inbox marks nothing.
    sqlx::query("DELETE FROM parent_event_reads")
        .execute(&app.db)
        .await
        .unwrap();
    let res = app
        .request(
            Method::POST,
            &format!("/notifications/{call}/open"),
            None,
            None,
        )
        .await;
    assert_eq!(res.location(), Some("/login"));
    let res = app.request(Method::GET, "/notifications", None, None).await;
    assert_eq!(res.location(), Some("/login"));
    let unread: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM parent_events e WHERE NOT EXISTS (SELECT 1 FROM parent_event_reads r WHERE r.event_id = e.id)")
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert_eq!(unread, 3);
}

/// The 101st event is on the older page and stays unread until that page is opened; Mark All as
/// Read says how many are left.
#[tokio::test]
async fn an_empty_inbox_and_older_pages() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let html = app.get_page("/notifications", &cookie).await.text();
    assert!(
        html.contains("<p class=\"row row-note\">Nothing yet</p>"),
        "{html}"
    );
    assert!(html.contains("<a class=\"nav-back\" href=\"/devices\">"));
    app.enrolled_device("Anna").await;
    many_events(&app, 101).await;
    let html = app.get_page("/notifications", &cookie).await.text();
    assert_eq!(html.matches("data-event=").count(), 100);
    assert!(!html.contains("Event 0."));
    assert!(html.contains("Mark 1 as read"), "{html}");
    assert!(html.contains("data-unread=\"1\""));
    let start = html.find("data-row=\"older\"").expect("Show older");
    let href = &html[..start];
    let href = &href[href.rfind("href=\"").unwrap() + 6..];
    let href = href[..href.find('"').unwrap()].replace("&amp;", "&");
    let older = app.get_page(&href, &cookie).await.text();
    assert!(
        older.contains("Event 0.") && older.contains("data-row=\"newest\""),
        "{older}"
    );
    assert_eq!(older.matches("data-event=").count(), 1);
    assert_eq!(older.matches("class=\"unread-dot\"").count(), 1);
    assert!(!older.contains("Mark all"));
}

/// Notification Settings (design 45 §1.2): This Device, Getting Notifications and Notify Me About
/// behind the inbox's gear; the Settings hub's row and the back link.
#[tokio::test]
async fn the_settings_page_holds_the_three_groups() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    three_events(&app).await;
    let page = app
        .get_page("/notifications/settings?from=music", &cookie)
        .await;
    assert_eq!(page.status, StatusCode::OK);
    assert_eq!(
        page.headers
            .get(axum::http::header::CACHE_CONTROL)
            .and_then(|v| v.to_str().ok()),
        Some("no-store")
    );
    let html = page.text();
    check_forms("/notifications/settings", &html);
    assert_eq!(super::nav_current(&html), "");
    assert!(html.contains("<a class=\"nav-back\" href=\"/notifications?from=music\">"));
    assert!(html.contains("<h1 class=\"page-title\">Notification Settings</h1>"));
    for group in ["id=\"this-device\"", "id=\"devices\"", "id=\"events\""] {
        assert!(html.contains(group), "{group}");
    }
    assert!(!html.contains("data-event="), "no inbox here");
    let unread: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM parent_events e WHERE NOT EXISTS (SELECT 1 FROM parent_event_reads r WHERE r.event_id = e.id)")
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert_eq!(unread, 3, "the settings page reads nothing");
    let hub = app.get_page("/settings", &cookie).await.text();
    assert!(
        hub.contains("href=\"/notifications/settings?from=settings\" data-row=\"notifications\"")
    );
}

/// Notify Me About: one form, every switch written (a missing one off); the switches govern the
/// push only - a switched-off kind is still stored. The emergency call has no switch.
#[tokio::test]
async fn the_switches_are_saved_and_events_still_stored() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let html = app
        .get_page("/notifications/settings", &cookie)
        .await
        .text();
    for name in [
        "push_pin_used",
        "push_pin_lockout",
        "push_foreign_access",
        "push_unseen_boot",
        "push_low_battery",
    ] {
        assert_eq!(
            super::input_checked(&html, name, "on"),
            Some(true),
            "{name}"
        );
        assert!(super::autosaves(&html, name), "{name}");
    }
    assert!(html.contains("Emergency call<span class=\"row-sub\">Always on</span>"));
    let res = app
        .request_form(
            Method::POST,
            "/notifications/settings",
            Some(&cookie),
            &[
                ("from", "settings"),
                ("push_pin_used", "on"),
                ("push_emergency_call", "off"),
            ],
        )
        .await;
    assert_redirect(
        &res,
        "/notifications/settings?from=settings",
        Some("events"),
    );
    app.assert_lands(&res, &cookie).await;
    let stored: (bool, bool, bool, bool, bool) = sqlx::query_as(
        "SELECT push_pin_used, push_pin_lockout, push_foreign_access, push_unseen_boot, push_low_battery \
         FROM notification_prefs",
    )
    .fetch_one(&app.db)
    .await
    .unwrap();
    assert_eq!(stored, (true, false, false, false, false));
    let html = app
        .get_page("/notifications/settings", &cookie)
        .await
        .text();
    assert_eq!(
        super::input_checked(&html, "push_low_battery", "on"),
        Some(false)
    );

    let (id, token) = app.enrolled_device("Anna").await;
    app.post_status(
        &token,
        json!({ "battery": { "level": 10, "charging": false, "low": true } }),
    )
    .await;
    assert_eq!(kinds(&app, id).await, ["low_battery"]);
}

#[tokio::test]
async fn events_go_with_their_phone_and_after_90_days() {
    let app = TestApp::new().await;
    let (anna, anna_token) = app.enrolled_device("Anna").await;
    let (ola, ola_token) = app.enrolled_device("Ola").await;
    app.post_status(&anna_token, call_state(&ago(1))).await;
    app.post_status(&ola_token, call_state(&ago(1))).await;
    app.post_status(&ola_token, call_state(&ago(0))).await;
    // One of Ola's events 91 days old (gone), the other 89 (kept): the 90 days (qa-35-s1-code L3).
    for (age, order) in [("-91 days", "MIN"), ("-89 days", "MAX")] {
        sqlx::query(&format!(
            "UPDATE parent_events SET created_at = datetime('now', '{age}') \
             WHERE id = (SELECT {order}(id) FROM parent_events WHERE device_id = ?)"
        ))
        .bind(ola)
        .execute(&app.db)
        .await
        .unwrap();
    }
    // Push rows (step 2 fills them): a month-old delivery and a subscription turned off a month ago.
    let admin: i64 = sqlx::query_scalar(
        "INSERT INTO admin_users (username, password_hash) VALUES ('p', 'x') RETURNING id",
    )
    .fetch_one(&app.db)
    .await
    .unwrap();
    // Subscriptions a push service ended 181 days ago (gone) and 31 (kept: as long as the security log since
    // 2026-11-04, `retention::PUSH_GONE_DAYS`); on the kept one, deliveries 31 days old (gone) and 29 (kept).
    let mut kept_sub = 0;
    for (n, age) in [(1, "-181 days"), (2, "-31 days")] {
        kept_sub = sqlx::query_scalar(
            "INSERT INTO push_subscriptions (admin_id, endpoint, p256dh, auth, origin, label, vapid_fp, state, gone_at) \
             VALUES (?, ?, x'00', x'00', 'https://pwa.example', 'Test', 'fp', 'gone', datetime('now', ?)) RETURNING id",
        )
        .bind(admin)
        .bind(format!("https://push.example/{n}"))
        .bind(age)
        .fetch_one(&app.db)
        .await
        .unwrap();
    }
    for age in ["-31 days", "-29 days"] {
        sqlx::query(
            "INSERT INTO push_deliveries (subscription_id, kind, token_hash, created_at) \
             VALUES (?, 'test', x'00', datetime('now', ?))",
        )
        .bind(kept_sub)
        .bind(age)
        .execute(&app.db)
        .await
        .unwrap();
    }
    let pruned = crate::retention::prune(&app.db).await;
    assert_eq!((pruned.parent_events, pruned.push_rows), (1, 2));
    assert_eq!(events(&app, ola).await.len(), 1);
    let left: (i64, i64) = sqlx::query_as(
        "SELECT (SELECT COUNT(*) FROM push_subscriptions), (SELECT COUNT(*) FROM push_deliveries)",
    )
    .fetch_one(&app.db)
    .await
    .unwrap();
    assert_eq!(left, (1, 1));
    // Deleting a phone deletes its events.
    sqlx::query("DELETE FROM devices WHERE id = ?")
        .bind(anna)
        .execute(&app.db)
        .await
        .unwrap();
    assert!(events(&app, anna).await.is_empty());
}

/// A target that isn't a local path is never stored (§2.2).
#[tokio::test]
async fn a_target_off_this_server_is_refused() {
    let app = TestApp::new().await;
    let (id, _) = app.enrolled_device("Anna").await;
    let phone = crate::parent_events::Phone::load(&app.db, id)
        .await
        .unwrap();
    let mut event = phone.unseen_boot(1, None);
    let mut conn = app.db.acquire().await.unwrap();
    for target in ["//evil.example/x", "https://evil.example/"] {
        event.target = target.to_string();
        assert_eq!(
            crate::parent_events::raise(&mut conn, &event)
                .await
                .unwrap(),
            None
        );
    }
    event.target = "/devices".to_string();
    assert!(
        crate::parent_events::raise(&mut conn, &event)
            .await
            .unwrap()
            .is_some()
    );
    assert_eq!(
        crate::parent_events::raise(&mut conn, &event)
            .await
            .unwrap(),
        None
    );
}

/// QA L-b: an emergency call is never silent - past the urgent kinds' 3 pushes an hour every one is
/// still pushed, and one dated past the server's clock is announced at once (at the server's now).
#[tokio::test]
async fn every_emergency_call_is_pushed() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    super::web_push::subscribe(&app, &cookie, "https://web.push.apple.com/calls").await;
    let (id, token) = app.enrolled_device("Anna").await;
    let minutes_ago = |m: i64| {
        (chrono::Utc::now() - chrono::Duration::minutes(m))
            .to_rfc3339_opts(chrono::SecondsFormat::Millis, true)
    };
    for m in [50, 40, 30, 20, 10] {
        app.post_status(&token, call_state(&minutes_ago(m))).await;
    }
    app.post_status(&token, call_state(&minutes_ago(-30))).await;
    assert_eq!(
        kinds(&app, id).await,
        vec!["emergency_call"; 6],
        "the fast clock's call too"
    );
    let pushes: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM push_deliveries")
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(pushes, 6);
}

/// Design 116 §3.4: "Web filter down" is one event per down period (its `period`), pushed under its own switch, on by
/// default; none before 10 minutes, none for a parent's off.
#[tokio::test]
async fn the_filter_down_is_one_event_per_period() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Emma").await;
    let down = |ms: i64, period: &str| json!({"vpn_filter": {"state": "down", "down_ms": ms, "period": period}});
    app.post_status(&token, down(300_000, "5:3000")).await;
    assert!(kinds(&app, id).await.is_empty());
    for ms in [600_000, 900_000] {
        app.post_status(&token, down(ms, "5:3000")).await;
    }
    app.post_status(&token, json!({"vpn_filter": {"state": "up"}}))
        .await;
    app.post_status(&token, down(700_000, "5:4000000")).await;
    let told = events(&app, id).await;
    assert_eq!(
        told,
        [
            (
                "filter_down".to_string(),
                "Web filter down on Emma's phone".to_string()
            ),
            (
                "filter_down".to_string(),
                "Web filter down on Emma's phone".to_string()
            ),
        ]
    );

    // The parent's own off: no event.
    sqlx::query("UPDATE device_policy SET vpn_filter_enabled = 0 WHERE device_id = ?")
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    app.post_status(&token, down(900_000, "6:1000")).await;
    assert_eq!(events(&app, id).await.len(), 2);

    // Its own switch on Notify Me About, on by default.
    let html = app
        .get_page("/notifications/settings", &cookie)
        .await
        .text();
    assert_eq!(
        super::input_checked(&html, "push_filter_down", "on"),
        Some(true)
    );
    assert!(html.contains("Web filter down"));
    assert!(crate::parent_events::Kind::FilterDown.urgent());
}

/// Storage full (the phone can't save its screen time): one event a day per phone, pushed under its own switch, on by
/// default; the Time page's orange line with the fix behind its (i).
#[tokio::test]
async fn storage_full_is_told_once_a_day() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Emma").await;
    let full = |on: bool| {
        json!({"time_state": {"used_minutes": 10, "extra_minutes": 0, "calls_blocked": false,
                                               "lock_reason": "NONE", "lifts_active": [], "storage_full": on}})
    };
    app.post_status(&token, full(false)).await;
    assert!(kinds(&app, id).await.is_empty());
    for _ in 0..3 {
        app.post_status(&token, full(true)).await;
    }
    assert_eq!(
        events(&app, id).await,
        [(
            "storage_full".to_string(),
            "Storage is full on Emma's phone".to_string()
        )]
    );
    let key: String = sqlx::query_scalar(
        "SELECT dedup_key FROM parent_events WHERE device_id = ? AND kind = 'storage_full'",
    )
    .bind(id)
    .fetch_one(&app.db)
    .await
    .unwrap();
    let zone = crate::display_time::Zone::load(&app.db, crate::i18n::Lang::default()).await;
    assert_eq!(
        key,
        zone.today(chrono::Utc::now())
            .format("%Y-%m-%d")
            .to_string()
    );

    // Screen Time (design 163): one orange line, the fix behind its (i); Lock Times says nothing of it.
    let page = app
        .get_page(&format!("/devices/{id}/screen-time"), &cookie)
        .await
        .text();
    assert!(page.contains("Storage is full"), "{page}");
    assert!(page.contains("Free up space on the phone"));
    let time = app
        .get_page(&format!("/devices/{id}/time"), &cookie)
        .await
        .text();
    assert!(!time.contains("Storage is full"), "{time}");

    // Its own switch on Notify Me About, on by default.
    let html = app
        .get_page("/notifications/settings", &cookie)
        .await
        .text();
    assert_eq!(
        super::input_checked(&html, "push_storage_full", "on"),
        Some(true)
    );
    assert!(!crate::parent_events::Kind::StorageFull.urgent());

    // Saved again: the line goes.
    app.post_status(&token, full(false)).await;
    let page = app
        .get_page(&format!("/devices/{id}/screen-time"), &cookie)
        .await
        .text();
    assert!(!page.contains("Storage is full"), "{page}");
}
