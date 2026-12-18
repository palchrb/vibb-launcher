//! Design 162: the Husk! sheet's routes, the tile and the sheet, the policy's `parent_notes`, the phone's ticks and the
//! retention. The pure parts and the contract are `parent_notes::tests`.

use axum::http::{Method, StatusCode};
use serde_json::{Value, json};

use super::TestApp;

/// A fixed-offset zone whose local hour is `hour` now (Etc/GMT's signs are inverted).
fn zone_at(hour: u32) -> String {
    use chrono::Timelike;
    let utc = chrono::Utc::now().hour() as i32;
    let mut offset = (hour as i32 - utc).rem_euclid(24);
    if offset > 14 {
        offset -= 24;
    }
    match offset {
        0 => "Etc/GMT".to_string(),
        o if o > 0 => format!("Etc/GMT-{o}"),
        o => format!("Etc/GMT+{}", -o),
    }
}

/// The phone reports `zone` as its own (D5).
async fn report_zone(app: &TestApp, token: &str, zone: &str) {
    app.post_status(
        token,
        json!({"time_state": {"day": "2026-12-17", "used_minutes": 0, "lock_reason": "NONE",
                              "lifts_active": [], "zone": zone}}),
    )
    .await;
}

/// The phone's today in `zone`.
fn today_in(zone: &str) -> chrono::NaiveDate {
    let tz: chrono_tz::Tz = zone.parse().unwrap();
    chrono::Utc::now().with_timezone(&tz).date_naive()
}

/// The Husk! tile's `<a>` on a page.
fn notes_tile(page: &str) -> &str {
    let at = page.find("data-sheet=\"notes-sheet\"").unwrap();
    let start = page[..at].rfind("<a class=\"qa").unwrap();
    &page[start..start + page[start..].find("</a>").unwrap()]
}

async fn count(app: &TestApp, sql: &str) -> i64 {
    sqlx::query_scalar(sql).fetch_one(&app.db).await.unwrap()
}

async fn note(app: &TestApp, device: i64, text: &str, day: Option<&str>, weekdays: i64) -> i64 {
    sqlx::query_scalar(
        "INSERT INTO parent_notes (device_id, text, day, weekdays) VALUES (?, ?, ?, ?) RETURNING id",
    )
    .bind(device)
    .bind(text)
    .bind(day)
    .bind(weekdays)
    .fetch_one(&app.db)
    .await
    .unwrap()
}

/// §7.3, D1, D23: an add stores one row per target and nudges each; an `also` that isn't another enrolled phone is
/// left out; the answer lands on the open sheet; no Security Log line for an add or a remove.
#[tokio::test]
async fn an_add_stores_a_row_per_phone_and_nudges_each() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (one, token) = app.enrolled_device("Telefon 1").await;
    let (two, _) = app.enrolled_device("Telefon 2").await;
    let (unenrolled, _) = app.create_device("Testtelefon").await;
    report_zone(&app, &token, "UTC").await;
    let mut nudges = app.state.command_notify.subscribe();
    let res = app
        .request_form(
            Method::POST,
            &format!("/devices/{one}/notes"),
            Some(&cookie),
            &[
                ("text", "  Gymtøy\u{202E} "),
                ("when", "today"),
                ("also", &two.to_string()),
                ("also", &unenrolled.to_string()),
            ],
        )
        .await;
    assert_eq!(
        res.location(),
        Some(format!("/devices/{one}?open=notes#notes-add").as_str())
    );
    app.assert_lands(&res, &cookie).await;
    let rows: Vec<(i64, String, Option<String>)> =
        sqlx::query_as("SELECT device_id, text, day FROM parent_notes ORDER BY device_id")
            .fetch_all(&app.db)
            .await
            .unwrap();
    let today = today_in("UTC").to_string();
    assert_eq!(
        rows,
        vec![
            (one, "Gymtøy".to_string(), Some(today.clone())),
            (two, "Gymtøy".to_string(), Some(today.clone())),
        ]
    );
    let mut nudged = vec![nudges.recv().await.unwrap(), nudges.recv().await.unwrap()];
    nudged.sort_unstable();
    assert_eq!(nudged, vec![one, two]);
    // The page, open: the note under Today, "Also Telefon 2" but never the phone not set up.
    let page = app
        .get_page(&format!("/devices/{one}?open=notes"), &cookie)
        .await
        .text();
    assert!(page.contains("id=\"notes-today\""));
    assert!(!page.contains("data-refused"));
    assert!(page.contains("Also Telefon 2"));
    assert!(!page.contains("Also Testtelefon"));
    assert!(!page.contains(
        "id=\"notes-sheet\" role=\"region\" aria-labelledby=\"notes-sheet-title\" hidden"
    ));

    // A weekly note (Tuesday and Thursday), then its remove: back on the open sheet.
    let res = app
        .request_form(
            Method::POST,
            &format!("/devices/{one}/notes"),
            Some(&cookie),
            &[
                ("text", "Ta med nøkkel"),
                ("when", "weekly"),
                ("days", "2"),
                ("days", "4"),
            ],
        )
        .await;
    app.assert_lands(&res, &cookie).await;
    let weekly: i64 = count(&app, "SELECT id FROM parent_notes WHERE weekdays = 10").await;
    let res = app
        .request_form(
            Method::POST,
            &format!("/devices/{one}/notes/{weekly}/remove"),
            Some(&cookie),
            &[],
        )
        .await;
    assert_eq!(
        res.location(),
        Some(format!("/devices/{one}?open=notes#notes-sheet").as_str())
    );
    app.assert_lands(&res, &cookie).await;
    assert_eq!(count(&app, "SELECT COUNT(*) FROM parent_notes").await, 2);
    assert_eq!(
        count(
            &app,
            "SELECT COUNT(*) FROM security_events WHERE event_type = 'settings_saved'"
        )
        .await,
        0
    );
}

/// D4, §7.4: one full target refuses the whole add (nothing stored) and the line names it; an empty text and a weekly
/// note without days are refused too; another phone's note is no note here (404); a `when` the form never sends is a 400.
#[tokio::test]
async fn refusals_store_nothing_and_say_why_in_the_open_sheet() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (one, _) = app.enrolled_device("Telefon 1").await;
    let (two, _) = app.enrolled_device("Telefon 2").await;
    for i in 0..30 {
        note(&app, two, &format!("Lapp {i}"), None, 1).await;
    }
    let add = |fields: Vec<(&'static str, String)>| {
        let app = &app;
        let cookie = &cookie;
        async move {
            let fields: Vec<(&str, &str)> = fields.iter().map(|(k, v)| (*k, v.as_str())).collect();
            app.request_form(
                Method::POST,
                &format!("/devices/{one}/notes"),
                Some(cookie),
                &fields,
            )
            .await
        }
    };
    let res = add(vec![
        ("text", "Gymtøy".into()),
        ("when", "tomorrow".into()),
        ("also", two.to_string()),
    ])
    .await;
    assert_eq!(
        res.location(),
        Some(format!("/devices/{one}?done=notes_full&phone={two}&open=notes#notes-add").as_str())
    );
    app.assert_lands(&res, &cookie).await;
    let page = app
        .get_page(res.location().unwrap().split('#').next().unwrap(), &cookie)
        .await
        .text();
    // Gate 162 F2: the line is the form's own, right above Legg til (where the parent is, the place kept), and the
    // form is marked refused so static/swap.js keeps what was typed.
    let form = &page[page
        .find(&format!("action=\"/devices/{one}/notes#notes-add\""))
        .unwrap()..];
    let form = &form[..form.find("</form>").unwrap()];
    assert!(
        form.contains("class=\"cell qa-form notes-form\" data-refused>"),
        "{form}"
    );
    let line = form
        .find("data-flash=\"notes-add\">Telefon 2 has 30 notes</p>")
        .expect("the refusal's line in the form");
    assert!(line < form.find("type=\"submit\"").unwrap(), "{form}");
    assert_eq!(page.matches("data-flash=").count(), 1, "{page}");
    assert_eq!(
        count(
            &app,
            &format!("SELECT COUNT(*) FROM parent_notes WHERE device_id = {one}")
        )
        .await,
        0
    );

    let res = add(vec![("text", "\u{200B}".into()), ("when", "today".into())]).await;
    assert!(res.location().unwrap().contains("done=notes_empty"));
    let res = add(vec![("text", "Bok".into()), ("when", "weekly".into())]).await;
    assert!(res.location().unwrap().contains("done=notes_days"));
    let res = add(vec![("text", "Bok".into()), ("when", "2026-12-24".into())]).await;
    assert_eq!(res.status, StatusCode::BAD_REQUEST);
    // Five on a day: the sixth for that day is refused, another day is not.
    for i in 0..5 {
        let res = add(vec![
            ("text", format!("Lapp {i}")),
            ("when", "today".into()),
        ])
        .await;
        assert!(!res.location().unwrap().contains("done="));
    }
    let res = add(vec![("text", "Bok".into()), ("when", "today".into())]).await;
    assert!(
        res.location()
            .unwrap()
            .contains(&format!("done=notes_day_full&phone={one}"))
    );
    let res = add(vec![("text", "Bok".into()), ("when", "tomorrow".into())]).await;
    assert!(!res.location().unwrap().contains("done="));

    let theirs = note(&app, two, "Deres", None, 1).await;
    let res = app
        .request_form(
            Method::POST,
            &format!("/devices/{one}/notes/{theirs}/remove"),
            Some(&cookie),
            &[],
        )
        .await;
    assert_eq!(res.status, StatusCode::NOT_FOUND);
    assert_eq!(
        count(
            &app,
            &format!("SELECT COUNT(*) FROM parent_notes WHERE id = {theirs}")
        )
        .await,
        1
    );
    // A note already gone (a second tap on ×): back on the open sheet, no nudge (code QA M1).
    let mine = note(&app, one, "Min", None, 1).await;
    let remove = format!("/devices/{one}/notes/{mine}/remove");
    app.request_form(Method::POST, &remove, Some(&cookie), &[])
        .await;
    let mut nudges = app.state.command_notify.subscribe();
    let res = app
        .request_form(Method::POST, &remove, Some(&cookie), &[])
        .await;
    assert_eq!(
        res.location(),
        Some(format!("/devices/{one}?open=notes#notes-sheet").as_str())
    );
    app.assert_lands(&res, &cookie).await;
    assert!(nudges.try_recv().is_err());
}

/// §7.1, §7.2, D6, D11, D19: the tile's three lines (untinted before 06:00), the sheet's lists - "Ticked off" at
/// `min(at_ms, received)` in the phone's zone, "Not ticked off", the repeat line, a weekly note's × only under Later -
/// and the orange line only while Kalender is off.
#[tokio::test]
async fn the_tile_and_the_sheet_say_the_day() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Telefon 1").await;
    let noon = zone_at(12);
    report_zone(&app, &token, &noon).await;
    let today = today_in(&noon);
    let gym = note(&app, id, "Gymtøy", Some(&today.to_string()), 0).await;
    let weekly = note(&app, id, "Ta med nøkkel", None, 0x7f).await;
    let tomorrow = (today + chrono::Duration::days(1)).to_string();
    note(&app, id, "Bok", Some(&tomorrow), 0).await;
    // Ticked an hour ago by the phone's clock, received now: the tap's time.
    let tapped = chrono::Utc::now() - chrono::Duration::hours(1);
    sqlx::query("INSERT INTO parent_note_ticks (note_id, day, ticked, at_ms) VALUES (?, ?, 1, ?)")
        .bind(gym)
        .bind(today.to_string())
        .bind(tapped.timestamp_millis())
        .execute(&app.db)
        .await
        .unwrap();
    let tz: chrono_tz::Tz = noon.parse().unwrap();
    let clock = tapped.with_timezone(&tz).format("%H:%M").to_string();
    let page = app
        .get_page(&format!("/devices/{id}?open=notes"), &cookie)
        .await
        .text();
    assert!(page.contains(&format!("note-ticked\">Ticked off {clock}</span>")));
    let tile = notes_tile(&page);
    assert!(
        tile.contains("1 of 2 ticked off") && tile.contains("qa-on"),
        "{tile}"
    );
    let today_list =
        &page[page.find("id=\"notes-today\"").unwrap()..page.find("id=\"notes-later\"").unwrap()];
    assert!(today_list.contains("Every day"));
    assert!(!today_list.contains(&format!("/notes/{weekly}/remove")));
    assert!(today_list.contains(&format!("/notes/{gym}/remove")));
    let later = &page[page.find("id=\"notes-later\"").unwrap()..];
    assert!(later.contains("Tomorrow") && later.contains(&format!("/notes/{weekly}/remove")));
    assert!(!page.contains("data-notes-calendar-off"));

    // A tick from a phone clock ahead: never later than the server got it.
    sqlx::query(
        "UPDATE parent_note_ticks SET at_ms = ?, received_at = datetime('now', '-2 hours')",
    )
    .bind((chrono::Utc::now() + chrono::Duration::hours(3)).timestamp_millis())
    .execute(&app.db)
    .await
    .unwrap();
    let received = (chrono::Utc::now() - chrono::Duration::hours(2))
        .with_timezone(&tz)
        .format("%H:%M")
        .to_string();
    let page = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    assert!(page.contains(&format!("Ticked off {received}")));

    // All ticked: the quiet line; Kalender off: the orange line.
    sqlx::query("INSERT INTO parent_note_ticks (note_id, day, ticked, at_ms) VALUES (?, ?, 1, 1)")
        .bind(weekly)
        .bind(today.to_string())
        .execute(&app.db)
        .await
        .unwrap();
    sqlx::query("UPDATE device_policy SET calendar_on_home = 0 WHERE device_id = ?")
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    let page = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    let tile = notes_tile(&page);
    assert!(
        tile.contains("All ticked off today") && !tile.contains("qa-on"),
        "{tile}"
    );
    assert!(page.contains("data-notes-calendar-off"));

    // Before 06:00 on the phone: some left, but no tint.
    sqlx::query("DELETE FROM parent_note_ticks; DELETE FROM parent_notes WHERE text = 'Bok'")
        .execute(&app.db)
        .await
        .unwrap();
    let night = zone_at(3);
    report_zone(&app, &token, &night).await;
    let night_today = today_in(&night).to_string();
    sqlx::query("UPDATE parent_notes SET day = ? WHERE id = ?")
        .bind(&night_today)
        .bind(gym)
        .execute(&app.db)
        .await
        .unwrap();
    let page = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    let tile = notes_tile(&page);
    assert!(
        tile.contains("0 of 2 ticked off") && !tile.contains("qa-on"),
        "{tile}"
    );
}

/// §5, D9, D12: stored, one answer per tick in order; a resend and an older change change nothing; a newer change
/// refreshes `received_at`; an untick; `gone` after a remove, `not_due`, `stale`; 20 taken, 21 a 400; 4 KiB taken and
/// one byte over a 413.
#[tokio::test]
async fn the_ticks_route_keeps_the_newest_change() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Telefon 1").await;
    report_zone(&app, &token, "UTC").await;
    let today = today_in("UTC");
    let day = today.to_string();
    let gym = note(&app, id, "Gymtøy", Some(&day), 0).await;
    let gone = note(&app, id, "Borte", Some(&day), 0).await;
    let post = |body: Value| {
        let app = &app;
        let token = &token;
        async move {
            app.request(
                Method::POST,
                "/api/devices/parent-notes/ticks",
                Some(token),
                Some(body),
            )
            .await
        }
    };
    let tick = |note: i64, day: &str, ticked: bool, at_ms: i64| json!({"note": note, "day": day, "ticked": ticked, "at_ms": at_ms});
    let state = || async {
        sqlx::query_as::<_, (bool, i64, String)>(
            "SELECT ticked, at_ms, received_at FROM parent_note_ticks WHERE note_id = ?",
        )
        .bind(gym)
        .fetch_one(&app.db)
        .await
        .unwrap()
    };

    let res = post(json!({"ticks": [tick(gym, &day, true, 1000)]})).await;
    assert_eq!(res.status, StatusCode::OK);
    assert_eq!(
        res.json(),
        json!({"ticks": [{"note": gym, "day": day, "stored": true}]})
    );
    // A resend and an older change: stored, nothing changed.
    let res =
        post(json!({"ticks": [tick(gym, &day, true, 1000), tick(gym, &day, false, 999)]})).await;
    assert_eq!(res.json()["ticks"][1]["stored"], true);
    let (ticked, at_ms, _) = state().await;
    assert!(ticked);
    assert_eq!(at_ms, 1000);
    // A newer untick refreshes received_at.
    sqlx::query("UPDATE parent_note_ticks SET received_at = '2026-01-01 00:00:00'")
        .execute(&app.db)
        .await
        .unwrap();
    post(json!({"ticks": [tick(gym, &day, false, 1001)]})).await;
    let (ticked, at_ms, received) = state().await;
    assert!(!ticked);
    assert_eq!(at_ms, 1001);
    assert_ne!(received, "2026-01-01 00:00:00");

    // Another phone's tick on this phone's note: `gone`, the stored row unchanged (code QA L6).
    let (_, other) = app.enrolled_device("Telefon 2").await;
    let before = state().await;
    let res = app
        .request(
            Method::POST,
            "/api/devices/parent-notes/ticks",
            Some(&other),
            Some(json!({"ticks": [tick(gym, &day, true, 9_000)]})),
        )
        .await;
    assert_eq!(res.json()["ticks"][0]["reason"], "gone");
    assert_eq!(state().await, before);

    // The refusals, in the posted order.
    sqlx::query("DELETE FROM parent_notes WHERE id = ?")
        .bind(gone)
        .execute(&app.db)
        .await
        .unwrap();
    let tomorrow = (today + chrono::Duration::days(1)).to_string();
    let far = (today - chrono::Duration::days(2)).to_string();
    let res = post(json!({"ticks": [
        tick(gone, &day, true, 5),
        tick(gym, &tomorrow, true, 5),
        tick(gym, &far, true, 5),
        tick(gym, &day, true, 0),
    ]}))
    .await;
    let reasons: Vec<Value> = res.json()["ticks"]
        .as_array()
        .unwrap()
        .iter()
        .map(|a| a["reason"].clone())
        .collect();
    assert_eq!(
        reasons,
        vec![
            json!("gone"),
            json!("not_due"),
            json!("stale"),
            json!("invalid")
        ]
    );

    // The bounds.
    let twenty: Vec<Value> = (0..20).map(|i| tick(gym, &day, true, 2000 + i)).collect();
    assert_eq!(
        post(json!({ "ticks": twenty })).await.status,
        StatusCode::OK
    );
    let mut many = twenty.clone();
    many.push(tick(gym, &day, true, 3000));
    assert_eq!(
        post(json!({ "ticks": many })).await.status,
        StatusCode::BAD_REQUEST
    );
    assert_eq!(
        post(json!({"ticks": []})).await.status,
        StatusCode::BAD_REQUEST
    );
    let padded = |len: usize| {
        let body = json!({"ticks": [tick(gym, &day, true, 4000)]}).to_string();
        let mut body = body.into_bytes();
        let close = body.pop().unwrap();
        body.resize(len - 1, b' ');
        body.push(close);
        axum::http::Request::builder()
            .method(Method::POST)
            .uri("/api/devices/parent-notes/ticks")
            .header(axum::http::header::AUTHORIZATION, format!("Bearer {token}"))
            .header(axum::http::header::CONTENT_TYPE, "application/json")
            .body(axum::body::Body::from(body))
            .unwrap()
    };
    assert_eq!(
        app.send(padded(crate::parent_notes::BODY_LIMIT))
            .await
            .status,
        StatusCode::OK
    );
    assert_eq!(
        app.send(padded(crate::parent_notes::BODY_LIMIT + 1))
            .await
            .status,
        StatusCode::PAYLOAD_TOO_LARGE
    );
    // Never an inbox event.
    assert_eq!(count(&app, "SELECT COUNT(*) FROM parent_events").await, 0);
}

/// D7, D13: the policy carries the phone's notes (yesterday's kept); the retention keeps `date('now', '-3 days')` and
/// weekly notes, and drops what is older, ticks with it.
#[tokio::test]
async fn the_policy_carries_the_notes_and_the_retention_keeps_two_days() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Telefon 1").await;
    report_zone(&app, &token, "UTC").await;
    assert_eq!(
        app.policy(&token).await["parent_notes"],
        json!({"notes": []})
    );
    let today = today_in("UTC");
    let yesterday = (today - chrono::Duration::days(1)).to_string();
    let kept = note(&app, id, "I går", Some(&yesterday), 0).await;
    note(
        &app,
        id,
        "Før",
        Some(&(today - chrono::Duration::days(2)).to_string()),
        0,
    )
    .await;
    let weekly = note(&app, id, "Hver mandag", None, 1).await;
    let ids: Vec<i64> = app.policy(&token).await["parent_notes"]["notes"]
        .as_array()
        .unwrap()
        .iter()
        .map(|n| n["id"].as_i64().unwrap())
        .collect();
    assert_eq!(ids, vec![kept, weekly]);

    let old: i64 = sqlx::query_scalar(
        "INSERT INTO parent_notes (device_id, text, day) VALUES (?, 'Gammel', date('now', '-4 days')) RETURNING id",
    )
    .bind(id)
    .fetch_one(&app.db)
    .await
    .unwrap();
    let edge: i64 = sqlx::query_scalar(
        "INSERT INTO parent_notes (device_id, text, day) VALUES (?, 'Kant', date('now', '-3 days')) RETURNING id",
    )
    .bind(id)
    .fetch_one(&app.db)
    .await
    .unwrap();
    for n in [old, edge] {
        sqlx::query(
            "INSERT INTO parent_note_ticks (note_id, day, ticked, at_ms) \
             SELECT id, day, 1, 1 FROM parent_notes WHERE id = ?",
        )
        .bind(n)
        .execute(&app.db)
        .await
        .unwrap();
    }
    let pruned = crate::retention::prune(&app.db).await;
    assert!(pruned.parent_notes >= 2, "{pruned:?}");
    let left: Vec<i64> = sqlx::query_scalar("SELECT id FROM parent_notes ORDER BY id")
        .fetch_all(&app.db)
        .await
        .unwrap();
    assert!(!left.contains(&old) && left.contains(&edge) && left.contains(&weekly));
    assert_eq!(
        count(&app, "SELECT COUNT(*) FROM parent_note_ticks").await,
        1
    );
}
