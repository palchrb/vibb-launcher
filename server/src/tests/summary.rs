//! The phone's summary (`/devices/{id}`, design 31 §3.2, step 10): the header, Quick actions,
//! Now and Activity (design 48), the not-set-up variant, where every form returns, and the reads
//! that must fail loudly.
//! The design 24b groups (the foreign-app warning, blocked apps, the last relock) are pinned in
//! `window_relock.rs`, the Attention rows in `attention.rs` and `devices_list.rs`.

use axum::http::{Method, StatusCode};
use chrono::{DateTime, Duration, Utc};
use serde_json::json;

use super::settings_pages::forms;
use super::{Section, TestApp, assert_redirect, device_page, status_lines};

/// One group of the summary: `<section id="…">` to its end.
fn group<'a>(html: &'a str, id: &str) -> &'a str {
    let start = html
        .find(&format!("<section id=\"{id}\""))
        .unwrap_or_else(|| panic!("no #{id} in {html}"));
    let end = html[start..]
        .find("</section>")
        .map_or(html.len(), |e| start + e);
    &html[start..end]
}

/// The phone's Activity page (2026-11-13: the summary keeps one row of it), `query` after `?`.
async fn activity_page(app: &TestApp, id: i64, cookie: &str, query: &str) -> String {
    let url = if query.is_empty() {
        format!("/devices/{id}/activity")
    } else {
        format!("/devices/{id}/activity?{query}")
    };
    app.get_page(&url, cookie).await.text()
}

fn header(html: &str) -> &str {
    let start = html
        .find("<header class=\"summary-head\"")
        .expect("the header");
    &html[start..start + html[start..].find("</header>").unwrap()]
}

async fn add_rule(app: &TestApp, name: &str) -> i64 {
    sqlx::query_scalar(
        "INSERT INTO time_rules (device_id, name, kind, calls_allowed, exempt_apps_json, days_json) \
         VALUES (NULL, ?, 'school', 1, '[]', \
         '[{\"start\":495,\"end\":870},null,null,null,null,null,null]') RETURNING id",
    )
    .bind(name)
    .fetch_one(&app.db)
    .await
    .unwrap()
}

/// §3.2 item 1, §3.10 (the user's pick C, 2026-11-01): "Not seen yet"; away and online say what
/// the phone reported, never "seen …"; offline "last seen" alone; Disconnected's link; the name
/// escaped; the sub-page header (no brand bar).
#[tokio::test]
async fn the_header_says_whether_the_phone_is_connected() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna <b>").await;
    let page = || {
        let (app, cookie) = (&app, &cookie);
        async move {
            app.get_page(&device_page(id, Section::Summary), cookie)
                .await
                .text()
        }
    };
    let html = page().await;
    let head = header(&html);
    // The name is the band's title (design 84), escaped there and everywhere on the page.
    assert!(
        html.contains("<h1 class=\"page-title\">Anna &#60;b&#62;</h1>"),
        "{html}"
    );
    assert!(!html.contains("Anna <b>"), "{html}");
    assert!(head.contains("Anna &#60;b&#62;"), "{head}");
    assert!(!head.contains("<h1"), "{head}");
    assert!(!head.contains("seen seen"), "{head}");
    assert!(
        head.contains("<span class=\"state-offline\">Not seen yet</span></span></p>"),
        "{head}"
    );
    assert_eq!(status_lines(head), ["Not seen yet"]);
    assert!(
        html.contains("<a class=\"nav-back\" href=\"/devices\">"),
        "{html}"
    );
    assert!(!html.contains("class=\"app-header\""), "{html}");

    // A report, no stream: Away, in its green minute read as online - the green dot -, the battery
    // under it (a network change drops the stream for a moment; 2026-11-01, design 121).
    app.post_status(
        &token,
        json!({ "battery": { "level": 100, "charging": false, "low": false } }),
    )
    .await;
    let html = page().await;
    let head = header(&html);
    // One line (design 101): the dot at its start, the state's word, the battery; no dot on the picture.
    assert!(head.contains("class=\"state-dot dot-online\""), "{head}");
    assert!(!head.contains("avatar-dot"), "{head}");
    assert!(head.contains("data-status=\"online\""), "{head}");
    assert_eq!(head.matches("data-line>").count(), 1, "{head}");
    assert_eq!(status_lines(head), ["Online · 100 %"]);
    assert!(!head.contains("seen"), "{head}");
    // A stream open: Online.
    let _stream = app.state.command_streams.open(id);
    let html = page().await;
    let head = header(&html);
    assert!(
        head.contains("<span class=\"part\"><span class=\"state-online\">Online</span></span>"),
        "{head}"
    );
    assert_eq!(status_lines(head), ["Online · 100 %"]);
    let nb = app
        .get_page(
            &format!("{}?lang=nb", device_page(id, Section::Summary)),
            &cookie,
        )
        .await
        .text();
    assert_eq!(status_lines(header(&nb)), ["På nett · 100 %"]);
    drop(_stream);
    // Disconnected: one line and the way back.
    sqlx::query("UPDATE devices SET token_hash = NULL WHERE id = ?")
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    let html = page().await;
    let head = header(&html);
    assert_eq!(status_lines(head), ["Disconnected · access removed"]);
    assert!(head.contains("data-connect-again"), "{head}");
    // Two hours of silence (nothing in memory, as after a restart): Offline, "last seen" alone.
    let (emil, _) = app.enrolled_device("Emil").await;
    sqlx::query("UPDATE devices SET last_seen_at = datetime('now', '-2 hours') WHERE id = ?")
        .bind(emil)
        .execute(&app.db)
        .await
        .unwrap();
    let html = app
        .get_page(&device_page(emil, Section::Summary), &cookie)
        .await
        .text();
    let head = header(&html);
    let seen: String = sqlx::query_scalar("SELECT last_seen_at FROM devices WHERE id = ?")
        .bind(emil)
        .fetch_one(&app.db)
        .await
        .unwrap();
    let zone = crate::display_time::Zone::load(&app.db, crate::i18n::Lang::En).await;
    let seen = crate::display_time::parse_db_utc(&seen).unwrap();
    // Its clock time today, "yesterday HH:MM" right after local midnight (`Zone::since`); the
    // test runs at any hour.
    assert_eq!(
        status_lines(head),
        [format!(
            "Offline · last seen {}",
            zone.since(seen, chrono::Utc::now())
        )]
    );
    assert!(!head.contains("changes"), "{head}");
}

/// Design 101 §3: one line - the lock (while a rule locks), the zone with its pin and the battery; no screen time and
/// no bar in the header (the Skjermtid tile says it).
#[tokio::test]
async fn the_header_is_one_line_with_the_lock_zone_and_battery() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let today = crate::display_time::Zone::load(&app.db, crate::i18n::Lang::En)
        .await
        .today(chrono::Utc::now())
        .to_string();
    app.post_status(
        &token,
        json!({ "battery": { "level": 82, "charging": false, "low": false },
                "time_state": { "lock_reason": "NONE", "day": today, "used_minutes": 42,
                                "budget_minutes": 90 } }),
    )
    .await;
    let html = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    let head = header(&html);
    assert!(!head.contains("data-lock"), "{head}");
    assert_eq!(status_lines(head), ["Online · 82 %"]);
    assert!(!head.contains("screen-time"), "{head}");
    assert!(!head.contains("meter"), "{head}");
    app.post_status(
        &token,
        json!({ "battery": { "level": 82, "charging": false, "low": false },
                "time_state": { "lock_reason": "BEDTIME", "active_rule_name": "Leggetid",
                                "day": today, "used_minutes": 42, "budget_minutes": 90 } }),
    )
    .await;
    let html = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    let head = header(&html);
    assert!(head.contains("data-lock>Leggetid</span>"), "{head}");
    // The lock leads, the battery follows, in one line; the parts are boxes (M2) and the dot opens the line.
    assert_eq!(status_lines(head), ["Leggetid · 82 %"]);
    assert!(head.contains("<span class=\"part\">"), "{head}");
    assert!(
        head.contains("aria-hidden=\"true\"></span><span class=\"part\">"),
        "{head}"
    );
    assert!(!head.contains("meter"), "{head}");
}

/// Design 101 §2.3: the picture opens its sheet (a `details.pic-menu`), never a link under it.
#[tokio::test]
async fn the_picture_opens_its_sheet() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    let html = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    let head = header(&html);
    assert!(head.contains("<details class=\"pic-menu\">"), "{head}");
    assert!(head.contains("class=\"pic-badge\""), "{head}");
    assert!(!head.contains("avatar-dot"), "{head}");
    assert!(
        !head.contains("avatar-remove") && !head.contains("avatar-add"),
        "{head}"
    );
    assert!(head.contains(">Add picture</label>"), "{head}");
    assert!(!head.contains("/avatar/remove"), "{head}");
    assert!(head.contains("data-confirm-cancel"), "{head}");
    assert_eq!(head.matches("data-autosave").count(), 1, "{head}");
    // With a picture (Change picture, the remove form): `tests::avatars`.
}

/// §3.2 item 3, design 93: the three tiles (design 123: Slå på regel always, Pause regler with something to pause), each a link
/// to its sheet; no Unlock (the Avansert page's row now) and no Locate (Finn has its own tab); no
/// auto-saving form on the page but the header's picture (server round C).
#[tokio::test]
async fn the_quick_actions_follow_the_phone() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let html = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    let quick = group(&html, "quick");
    assert!(quick.contains(">Screen time</span>"), "{quick}");
    // Design 123: Slå på regel always (its sheet says "No rules"); Pause regler only with something to pause.
    assert!(quick.contains("open=rules&amp;mode=on"), "{quick}");
    assert!(
        !quick.contains("open=rules&amp;mode=pause"),
        "nothing to pause: {quick}"
    );
    assert!(!quick.contains("start-pause"), "{quick}");
    assert!(!quick.contains("/devices/locate"), "{quick}");
    // The header's picture picker saves itself (server round C, `tests::avatars`); nothing else.
    let main = &html[html.find("<main").unwrap()..];
    assert_eq!(main.matches("data-autosave").count(), 1, "{main}");
    assert!(
        main.contains("name=\"picture\" accept=\"image/*\" data-autosave"),
        "{main}"
    );

    add_rule(&app, "Skole <i>").await;
    app.post_status(&token, json!({})).await;
    let html = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    let quick = group(&html, "quick");
    for tile in ["open=rules&amp;mode=pause", "open=rules&amp;mode=on"] {
        assert!(
            quick.contains(&format!("href=\"/devices/{id}?{tile}#quick\"")),
            "{tile}: {quick}"
        );
    }
    let sheet = &quick[quick.find("id=\"rules-sheet\"").expect("the sheet")..];
    assert!(sheet.contains(">Skole &#60;i&#62;</option>"), "{sheet}");
    assert!(sheet.contains(">All rules</option>"), "{sheet}");
    assert!(!quick.contains("end-windows"), "{quick}");
}

/// The sub-line of the Quick Actions tile that opens `mode` ("pause" or "on"), "" when it only holds its space.
fn tile_sub(quick: &str, mode: &str) -> String {
    let tile = &quick[at(quick, &format!("data-mode=\"{mode}\""))..];
    let tile = &tile[at(tile, "class=\"qa-sub\">") + "class=\"qa-sub\">".len()..];
    let line = &tile[..at(tile, "</span>")];
    if line == "&nbsp;" {
        String::new()
    } else {
        line.to_string()
    }
}

/// Design 101 §4 (QA M3, M4): Pause regler says "No rule now" only on a fresh report that no rule's window covers the
/// phone's clock; Slå på regel says "Next: Skole 14:30" (or "tomorrow") from the policy and the phone's clock, its
/// start after a running pause when the window still covers it, and a rule turned on now wins; Skjermtid without a
/// limit says what is used.
#[tokio::test]
async fn the_tiles_say_their_state() {
    use chrono::Timelike;
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    sqlx::query("UPDATE provisioning_settings SET time_zone = 'Europe/Oslo'")
        .execute(&app.db)
        .await
        .unwrap();
    let (id, token) = app.enrolled_device("Emma").await;
    let oslo: chrono_tz::Tz = "Europe/Oslo".parse().unwrap();
    // Not across Oslo's midnight (the day and "tomorrow" would flip between here and the render): wait it out.
    let mut local = Utc::now().with_timezone(&oslo);
    if local.hour() == 23 && local.minute() >= 58 {
        tokio::time::sleep(std::time::Duration::from_secs(150)).await;
        local = Utc::now().with_timezone(&oslo);
    }
    let day = |date: chrono::NaiveDate| date.to_string();
    let minute = i64::from(local.hour() * 60 + local.minute());
    // A rule every day: one window starting 90 minutes from now (over midnight if need be), 30 minutes long.
    let start = (minute + 90) % 1440;
    let end = (start + 30) % 1440;
    let days = (0..7)
        .map(|_| format!("{{\"start\":{start},\"end\":{end}}}"))
        .collect::<Vec<_>>()
        .join(",");
    let rule: i64 = sqlx::query_scalar(
        "INSERT INTO time_rules (device_id, name, kind, calls_allowed, exempt_apps_json, days_json) \
         VALUES (NULL, 'Skole', 'school', 1, '[]', ?) RETURNING id",
    )
    .bind(format!("[{days}]"))
    .fetch_one(&app.db)
    .await
    .unwrap();
    let clock = format!("{:02}:{:02}", start / 60, start % 60);
    let tomorrow = minute + 90 >= 1440;
    let next = if tomorrow {
        format!("Next: Skole {clock} tomorrow")
    } else {
        format!("Next: Skole {clock}")
    };
    let report = |day_of: chrono::NaiveDate, extra: serde_json::Value| {
        let mut state = json!({ "lock_reason": "NONE", "day": day(day_of), "zone": "Europe/Oslo",
                                "used_minutes": 25 });
        for (key, value) in extra.as_object().unwrap() {
            state[key] = value.clone();
        }
        json!({ "time_state": state })
    };
    let quick = || async {
        let html = app
            .get_page(&format!("/devices/{id}"), &cookie)
            .await
            .text();
        group(&html, "quick").to_string()
    };
    // Today's fresh report, no rule locking and none covering now: "No rule now"; the next start; the used time.
    app.post_status(&token, report(local.date_naive(), json!({})))
        .await;
    let q = quick().await;
    assert_eq!(tile_sub(&q, "pause"), "No rule now", "{q}");
    assert_eq!(tile_sub(&q, "on"), next, "{q}");
    assert!(q.contains("used today"), "no limit, 25 min used: {q}");
    assert!(!q.contains("No limit today"), "{q}");
    // Yesterday's report can't say it; the start still comes from the policy.
    app.post_status(
        &token,
        report(local.date_naive().pred_opt().unwrap(), json!({})),
    )
    .await;
    let q = quick().await;
    assert_eq!(tile_sub(&q, "pause"), "", "{q}");
    assert_eq!(tile_sub(&q, "on"), next, "{q}");
    // A report without a day isn't today's either.
    app.post_status(
        &token,
        json!({ "time_state": { "lock_reason": "NONE", "zone": "Europe/Oslo" } }),
    )
    .await;
    assert_eq!(tile_sub(&quick().await, "pause"), "");
    // The schedule says a rule is in force (it began 10 minutes ago) although the report says none: nothing.
    let began = (minute + 1440 - 10) % 1440;
    sqlx::query("UPDATE time_rules SET days_json = ? WHERE id = ?")
        .bind(format!(
            "[{}]",
            (0..7)
                .map(|_| format!("{{\"start\":{began},\"end\":{}}}", (began + 60) % 1440))
                .collect::<Vec<_>>()
                .join(",")
        ))
        .bind(rule)
        .execute(&app.db)
        .await
        .unwrap();
    app.post_status(&token, report(local.date_naive(), json!({})))
        .await;
    assert_eq!(tile_sub(&quick().await, "pause"), "");
    // A rule turned on now wins over "Next": its own line.
    sqlx::query(
        "INSERT INTO time_lock_now (device_id, rule_id, rule_name, zone, local_date, start_minute, end_minute, \
         ends_at) VALUES (?, ?, 'Skole', 'Europe/Oslo', ?, 600, 1439, datetime('now', '+1 hour'))",
    )
    .bind(id)
    .bind(rule)
    .bind(day(local.date_naive()))
    .execute(&app.db)
    .await
    .unwrap();
    let q = quick().await;
    assert!(tile_sub(&q, "on").starts_with("Skole on until"), "{q}");
    assert!(!q.contains("Next: "), "{q}");
}

/// §5.1: every form on the summary, posted with what it carries, returns to the group it is in -
/// the quick actions (End now at their end), the blocked apps - with the flash there; built from the rendered forms
/// (a form that moves can't keep a stale target), each action's fragment the redirect's.
#[tokio::test]
async fn every_form_on_the_summary_returns_to_its_group() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let rule = add_rule(&app, "Skole").await;
    // A pause running (End now in the Regler sheet and in Today), a launcher that takes the commands
    // with Play install mode open (Lås igjen in the row above Quick actions), and a blocked app
    // (Allow these apps…).
    sqlx::query(
        "INSERT INTO time_lifts (device_id, target, rule_id, rule_name, minutes, expires_at) \
         VALUES (?, 'rule', ?, 'Skole', 30, datetime('now', '+30 minutes'))",
    )
    .bind(id)
    .bind(rule)
    .execute(&app.db)
    .await
    .unwrap();
    app.post_status(&token,
        json!({ "install_mode": { "until_ms": chrono::Utc::now().timestamp_millis() + 600_000 },
                "relock_blocks": [{ "package_name": "org.example.game", "signer": null,
                                    "reason": "outside_play", "found": "install", "at_ms": null }] }),
    )
    .await;
    // Design 100 §14.4: the kid's open request, so the answer card is on the page.
    let request = "ab".repeat(16);
    let asked = app
        .request(
            Method::POST,
            "/api/devices/time-request",
            Some(&token),
            Some(json!({"id": request, "asked_at_ms": Utc::now().timestamp_millis()})),
        )
        .await;
    assert_eq!(asked.json(), json!({"accepted": true}));
    let summary = device_page(id, Section::Summary);
    let html = app.get_page(&summary, &cookie).await.text();
    // (action, what the parent picks, the expected Location and fragment)
    type Row<'a> = (String, Vec<(&'a str, &'a str)>, String, &'a str);
    let table: Vec<Row> = vec![
        (
            format!("/devices/{id}/end-windows#quick"),
            vec![],
            format!("{summary}?notice=end_windows_sent"),
            "quick",
        ),
        (
            format!("/devices/{id}/lifts#quick"),
            vec![("minutes", "15")],
            format!("{summary}?done=extra"),
            "quick",
        ),
        (
            format!("/devices/{id}/lifts/1/end#quick"),
            vec![],
            format!("{summary}?done=ended"),
            "quick",
        ),
        (
            format!("/devices/{id}/rules-now#quick"),
            vec![("mode", "pause"), ("rule", "all"), ("pause_minutes", "15")],
            format!("{summary}?done=pause"),
            "quick",
        ),
        // Design 162 §7.4: the Husk! sheet's add, refused (only a character the cleaning drops) - its line in the
        // form's own group (gate 162 F2).
        (
            format!("/devices/{id}/notes#notes-add"),
            vec![("text", "\u{200B}"), ("when", "today")],
            format!("{summary}?done=notes_empty&phone={id}&open=notes"),
            "notes-add",
        ),
        (
            format!("/devices/{id}/lifts/1/end#quick"),
            vec![],
            format!("{summary}?done=over"),
            "quick",
        ),
        (
            format!("/devices/{id}/allow-blocked#blocked-apps"),
            vec![],
            format!("{summary}?notice=allow_blocked_sent"),
            "blocked-apps",
        ),
    ];
    let mut found = forms(&html);
    // The header's picture comes first: a multipart upload, `tests::avatars`.
    assert_eq!(found.remove(0).0, format!("/devices/{id}/avatar#avatar"));
    // Then the answer card (design 100 §14.4, QA R2-M1): its action names the card itself (the staying post), and the
    // answer lands on Quick actions with its flash - the card is gone then.
    let (card, hidden) = found.remove(0);
    assert_eq!(card, format!("/devices/{id}/time-request/answer#ask"));
    assert_eq!(hidden, [("request".to_string(), request.clone())]);
    let res = app
        .request_form(
            Method::POST,
            card.split('#').next().unwrap(),
            Some(&cookie),
            &[("request", &request), ("answer", "15")],
        )
        .await;
    assert_redirect(&res, &format!("{summary}?done=extra"), Some("quick"));
    app.assert_lands(&res, &cookie).await;
    let page = app
        .get_page(&format!("{summary}?done=extra"), &cookie)
        .await
        .text();
    assert!(
        group(&page, "quick").contains("data-flash=\"quick\""),
        "{page}"
    );
    assert!(!page.contains("id=\"ask\""), "answered: {page}");
    assert_eq!(
        found.iter().map(|(a, _)| a.as_str()).collect::<Vec<_>>(),
        table.iter().map(|(a, ..)| a.as_str()).collect::<Vec<_>>(),
        "every form on the summary is in the table, in page order"
    );
    for ((action, hidden), (_, picked, path, fragment)) in found.iter().zip(&table) {
        assert!(action.ends_with(&format!("#{fragment}")), "{action}");
        let mut sent: Vec<(&str, &str)> = hidden
            .iter()
            .map(|(k, v)| (k.as_str(), v.as_str()))
            .collect();
        sent.extend(picked.iter().copied());
        let res = app
            .request_form(
                Method::POST,
                action.split('#').next().unwrap(),
                Some(&cookie),
                &sent,
            )
            .await;
        assert_redirect(&res, path, Some(fragment));
        app.assert_lands(&res, &cookie).await;
        // The flash is in that group, where the page lands (design 162: the Husk! sheet is inside Quick Actions).
        let page = app.get_page(path, &cookie).await.text();
        let section = if *fragment == "notes-add" {
            "quick"
        } else {
            fragment
        };
        assert!(
            group(&page, section).contains(&format!("data-flash=\"{fragment}\"")),
            "{action}: {page}"
        );
    }
    // The quick actions sent `back=summary`; End now did too.
    for (action, hidden) in &found {
        if action.contains("/lifts") {
            assert!(
                hidden.contains(&("back".to_string(), "summary".to_string())),
                "{action}"
            );
        }
    }
    // A reload never repeats an action: every answer was a redirect (PRG), the GET changes nothing.
    let before: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM time_lifts")
        .fetch_one(&app.db)
        .await
        .unwrap();
    app.get_page(&format!("{summary}?done=extra"), &cookie)
        .await;
    let after: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM time_lifts")
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(before, after);
}

/// §3.2 item 4: Quick Actions ends with the pauses End now can still end (Now went, the user
/// 2026-10-20), in local time with the exact one in `title`; a pause of today that is over and
/// added screen time are history - Activity's since 2026-11-02, never Quick's.
#[tokio::test]
async fn quick_actions_list_running_pauses_in_local_time() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    sqlx::query("UPDATE provisioning_settings SET time_zone = 'Europe/Oslo'")
        .execute(&app.db)
        .await
        .unwrap();
    // A whole minute in the past, so the local clock time is known.
    let made = chrono::Utc::now() - chrono::Duration::minutes(2);
    let made = made - chrono::Duration::seconds(i64::from(chrono::Timelike::second(&made)));
    let stamp = made.format("%Y-%m-%d %H:%M:%S").to_string();
    let mut ids = Vec::new();
    for (target, rule, expires) in [
        ("rule", "Skole", "datetime('now', '+1 hour')"),
        ("rule", "Kveld", "datetime('now', '-1 minute')"),
        ("budget", "", "datetime('now', '+12 hours')"),
    ] {
        let lift: i64 = sqlx::query_scalar(&format!(
            "INSERT INTO time_lifts (device_id, target, rule_name, minutes, created_at, expires_at, created_by) \
             VALUES (?, ?, NULLIF(?, ''), 15, ?, {expires}, 'parent') RETURNING id"
        ))
        .bind(id)
        .bind(target)
        .bind(rule)
        .bind(&stamp)
        .fetch_one(&app.db)
        .await
        .unwrap();
        ids.push(lift);
    }
    let before = chrono::Utc::now();
    let html = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    let after = chrono::Utc::now();
    let quick = group(&html, "quick");
    let oslo = made.with_timezone(&chrono_tz::Europe::Oslo);
    assert!(
        quick.contains(&format!("data-lift=\"{}\"", ids[0])),
        "{quick}"
    );
    assert!(quick.contains("Skole paused for 15\u{a0}min"), "{quick}");
    // Its clock, or "yesterday 23:59" just after local midnight: the zone's own words at the
    // page's `now`, which lies between `before` and `after` (never the wall clock's day).
    let zone = crate::display_time::Zone::from_setting("Europe/Oslo");
    assert!(
        [before, after].iter().any(|now| quick.contains(&format!(
            "title=\"{}\">{} · parent</span>",
            oslo.format("%Y-%m-%d %H:%M:%S %Z"),
            zone.when(made, *now)
        ))),
        "{quick}"
    );
    // The pause that is over and the screen time: Activity's (2026-11-02), not Quick's; the running
    // pause is Quick's alone.
    let page = activity_page(&app, id, &cookie, "").await;
    let activity = group(&page, "activity");
    for lift in &ids[1..] {
        assert!(!quick.contains(&format!("data-lift=\"{lift}\"")), "{quick}");
        assert!(
            activity.contains(&format!("data-lift=\"{lift}\"")),
            "{activity}"
        );
    }
    assert!(!quick.contains("Kveld"), "{quick}");
    assert!(
        !activity.contains(&format!("data-lift=\"{}\"", ids[0])),
        "{activity}"
    );
    // Nothing happened: no lift rows, no Now, no Activity.
    let (emil, _) = app.enrolled_device("Emil").await;
    let html = app
        .get_page(&format!("/devices/{emil}"), &cookie)
        .await
        .text();
    assert!(!html.contains("data-lift"), "{html}");
    assert!(!html.contains("id=\"now\""), "{html}");
    assert!(!html.contains("id=\"activity\""), "{html}");
}

/// §3.2's not-set-up variant: the header, Connect This Phone (New Setup Code is a POST, the QR a
/// link, the typed-code pause), no Attention or quick actions, and every Sections row live.
#[tokio::test]
async fn a_phone_not_set_up_shows_connect_this_phone() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.create_device("Mia").await;
    // Design 114 §5.8: New Setup Code only with the phone's Parent PIN.
    app.set_parent_pin(id).await;
    // Both channels not managed (design 77 D2: a new phone starts with SMS managed).
    sqlx::query("UPDATE device_policy SET calls_mode = 'unmanaged', sms_mode = 'unmanaged' WHERE device_id = ?")
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    let html = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    assert!(header(&html).contains("<span class=\"state-offline\">Not set up</span></span></p>"));
    assert_eq!(status_lines(header(&html)), ["Not set up"]);
    let access = group(&html, "access");
    assert!(access.contains("Connect This Phone"), "{access}");
    assert!(
        access.contains(&format!(
            "<form method=\"post\" action=\"/devices/{id}/regenerate-code\""
        )),
        "{access}"
    );
    assert!(
        access.contains(&format!("href=\"/devices/{id}/provision\"")),
        "{access}"
    );
    for missing in ["id=\"quick\"", "id=\"attention\"", "id=\"today\"", "/lifts"] {
        assert!(!html.contains(missing), "{missing}");
    }
    for row in [
        "calls", "apps", "music", "time", "lock", "home", "filter", "about", "advanced",
    ] {
        assert!(html.contains(&format!("data-row=\"{row}\"")), "{row}");
    }
    assert!(html.contains(&format!("href=\"/devices/{id}/lock\" data-row=\"lock\"")));
    // Design 114 §5.8: without the Parent PIN an un-enrolled phone says so above Connect This Phone (no Attention rows
    // yet, qa-31-s10-code L1), linking with back=provision, and New Setup Code isn't offered; gone once a PIN is set.
    let warning = format!(
        "href=\"/devices/{id}/lock?back=provision#parent-pin\" data-warning=\"no-parent-pin\""
    );
    assert!(!html.contains(&warning), "{html}");
    sqlx::query("UPDATE device_policy SET override_pin_hash = NULL, override_pin_salt = NULL WHERE device_id = ?")
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    let html = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    assert!(html.contains(&warning), "{html}");
    assert!(html.find(&warning) < html.find("<section id=\"access\""));
    assert!(!html.contains("regenerate-code"), "{html}");
    app.set_parent_pin(id).await;
    let html = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    assert!(!html.contains(&warning), "{html}");
}

/// A pause still running behind more than ten newer lifts keeps its End now in Quick Actions
/// (qa-31-s10-code N3). A command is one row, in Activity: the lift rows have no answer lines
/// (design 48 §1.1).
#[tokio::test]
async fn quick_actions_keep_running_pauses_and_no_answer_lines() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    command(&app, id, "end_windows", Utc::now() - Duration::days(2), "").await;
    sqlx::query(
        "INSERT INTO time_lifts (device_id, target, rule_name, minutes, created_at, expires_at) \
         VALUES (?, 'rule', 'Skole', 120, datetime('now', '-1 minute'), datetime('now', '+2 hours'))",
    )
    .bind(id)
    .execute(&app.db)
    .await
    .unwrap();
    let pause: i64 = sqlx::query_scalar("SELECT MAX(id) FROM time_lifts")
        .fetch_one(&app.db)
        .await
        .unwrap();
    for _ in 0..11 {
        sqlx::query(
            "INSERT INTO time_lifts (device_id, target, minutes, expires_at) \
             VALUES (?, 'budget', 15, datetime('now', '+12 hours'))",
        )
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    }
    let html = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    let quick = group(&html, "quick");
    assert!(
        quick.contains(&format!("action=\"/devices/{id}/lifts/{pause}/end#quick\"")),
        "{quick}"
    );
    assert!(!quick.contains("+15\u{a0}min screen time"), "{quick}");
    assert!(!html.contains("data-answer"), "{html}");
    let page = activity_page(&app, id, &cookie, "").await;
    assert!(
        group(&page, "activity").contains("data-command=\"end_windows\""),
        "{page}"
    );
}

/// End now on a pause made yesterday: once ended it is no longer running, so its row leaves Quick
/// Actions for Activity, and Quick Actions has the flash where the save lands (no jump).
#[tokio::test]
async fn end_now_lands_on_quick_actions_when_nothing_else_is_left() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    sqlx::query(
        "INSERT INTO time_lifts (device_id, target, rule_name, minutes, created_at, expires_at) \
         VALUES (?, 'rule', 'Skole', 1500, datetime('now', '-1 day'), datetime('now', '+2 hours'))",
    )
    .bind(id)
    .execute(&app.db)
    .await
    .unwrap();
    let html = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    let (action, hidden) = forms(group(&html, "quick"))
        .into_iter()
        .find(|(action, _)| action.ends_with("/end#quick"))
        .expect("End now");
    let sent: Vec<(&str, &str)> = hidden
        .iter()
        .map(|(k, v)| (k.as_str(), v.as_str()))
        .collect();
    let res = app
        .request_form(
            Method::POST,
            action.split('#').next().unwrap(),
            Some(&cookie),
            &sent,
        )
        .await;
    assert_redirect(&res, &format!("/devices/{id}?done=ended"), Some("quick"));
    app.assert_lands(&res, &cookie).await;
    let html = app
        .get_page(&format!("/devices/{id}?done=ended"), &cookie)
        .await
        .text();
    let quick = group(&html, "quick");
    assert!(quick.contains("data-flash=\"quick\""), "{quick}");
    assert!(!quick.contains("data-lift"), "{quick}");
    assert!(!html.contains("id=\"now\""), "{html}");
    // History now: Activity's row, without End now.
    let page = activity_page(&app, id, &cookie, "").await;
    let activity = group(&page, "activity");
    assert!(activity.contains("Ended early"), "{activity}");
    assert!(!activity.contains("/end"), "{activity}");
}

/// Stored like `datetime('now')`.
fn db_time(t: DateTime<Utc>) -> String {
    t.format("%Y-%m-%d %H:%M:%S").to_string()
}

/// A command asked at `requested`; `then` sets more columns (SQL, may name `requested_at`).
async fn command(
    app: &TestApp,
    device: i64,
    command: &str,
    requested: DateTime<Utc>,
    then: &str,
) -> i64 {
    let id = sqlx::query_scalar(
        "INSERT INTO device_commands (device_id, command, requested_at) VALUES (?, ?, ?) \
         RETURNING id",
    )
    .bind(device)
    .bind(command)
    .bind(db_time(requested))
    .fetch_one(&app.db)
    .await
    .unwrap();
    if !then.is_empty() {
        sqlx::query(&format!("UPDATE device_commands SET {then} WHERE id = ?"))
            .bind(id)
            .execute(&app.db)
            .await
            .unwrap();
    }
    id
}

/// One of the phone's events, happened at `at` (stored as `parent_events::raise` does).
async fn event(app: &TestApp, device: i64, title: &str, at: DateTime<Utc>, target: &str) -> i64 {
    sqlx::query_scalar(
        "INSERT INTO parent_events (device_id, kind, dedup_key, title, summary, target, happened_at) \
         VALUES (?, 'pin_used', ?, ?, 'Lock screen opened', ?, ?) RETURNING id",
    )
    .bind(device)
    .bind(title)
    .bind(title)
    .bind(target)
    .bind(at.to_rfc3339_opts(chrono::SecondsFormat::Millis, true))
    .fetch_one(&app.db)
    .await
    .unwrap()
}

/// Where each needle first is in `haystack`.
fn at(haystack: &str, needle: &str) -> usize {
    haystack
        .find(needle)
        .unwrap_or_else(|| panic!("no {needle} in {haystack}"))
}

/// Design 48 §1.2, §1.3: commands and events in one list, newest first by when each was asked or
/// happened, each with the clock in the Phone Setup zone ("13:41", "yesterday 14:50", "15 Oct
/// 14:02"); an event without its avatar; the last row leads to this phone's inbox. The list is
/// its own page since 2026-11-13 (the user's pick B): the summary has one row to it under Quick
/// actions - "Activity", the newest row's words and clock, how many rows - and no header.
#[tokio::test]
async fn activity_mixes_commands_and_events_newest_first_with_the_clock() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    sqlx::query("UPDATE provisioning_settings SET time_zone = 'Europe/Oslo'")
        .execute(&app.db)
        .await
        .unwrap();
    let oslo = chrono_tz::Europe::Oslo;
    let now = Utc::now();
    let today = now.with_timezone(&oslo).date_naive();
    let local = |days: i64, h: u32, m: u32| {
        (today - Duration::days(days))
            .and_hms_opt(h, m, 0)
            .unwrap()
            .and_local_timezone(oslo)
            .single()
            .unwrap()
            .with_timezone(&Utc)
    };
    let this_minute = DateTime::from_timestamp(now.timestamp() - now.timestamp() % 60, 0).unwrap();
    let done = "delivered_at = requested_at, acknowledged_at = requested_at, result = 'ok'";
    command(
        &app,
        id,
        "end_windows",
        this_minute,
        &done.replace("'ok'", "'ended: pause'"),
    )
    .await;
    let pin = event(&app, id, "Parent PIN used", local(1, 14, 50), "/devices").await;
    command(&app, id, "ring", local(3, 14, 2), done).await;
    let off = event(&app, id, "Phone turned off", local(4, 9, 0), "/devices").await;

    let html = activity_page(&app, id, &cookie, "").await;
    let activity = group(&html, "activity");
    let order = [
        at(activity, "data-command=\"end_windows\""),
        at(activity, &format!("data-event=\"{pin}\"")),
        at(activity, "data-command=\"ring\""),
        at(activity, &format!("data-event=\"{off}\"")),
        at(activity, "data-row=\"everything\""),
    ];
    assert!(order.is_sorted(), "{activity}");
    let date = |t: DateTime<Utc>| {
        let t = t.with_timezone(&oslo);
        if t.date_naive().format("%Y").to_string() == today.format("%Y").to_string() {
            t.format("%-d %b %H:%M").to_string()
        } else {
            t.format("%-d %b %Y %H:%M").to_string()
        }
    };
    for words in [
        format!(
            ">{} · <span class=\"tone-green\">Done<",
            this_minute.with_timezone(&oslo).format("%H:%M")
        ),
        ">yesterday 14:50<".to_string(),
        format!(
            ">{} · <span class=\"tone-green\">Done<",
            date(local(3, 14, 2))
        ),
        format!(">{}<", date(local(4, 9, 0))),
    ] {
        assert!(activity.contains(&words), "{words}: {activity}");
    }
    assert!(!activity.contains("class=\"avatar"), "{activity}");
    assert!(
        activity.contains(&format!(
            "href=\"/notifications?from=devices&amp;device={id}\""
        )),
        "{activity}"
    );
    // The page: the phone's band, back to its summary.
    assert!(
        html.contains(&format!("class=\"nav-back\" href=\"/devices/{id}\"")),
        "{html}"
    );
    assert!(
        html.contains("<h1 class=\"page-title\">Activity</h1>"),
        "{html}"
    );
    super::settings_pages::check_forms(&format!("/devices/{id}/activity"), &html);

    // The summary: one row under Quick actions, no group of rows and no header.
    let summary = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    assert!(summary.find("id=\"quick\"").unwrap() < summary.find("id=\"activity\"").unwrap());
    let activity = group(&summary, "activity");
    assert!(!activity.contains("group-header"), "{activity}");
    assert!(!activity.contains("data-event="), "{activity}");
    assert!(
        !activity.contains("data-command="),
        "nothing to cancel: {activity}"
    );
    assert!(
        activity.contains(&format!(
            "<a class=\"row row-tile\" href=\"/devices/{id}/activity\" data-row=\"activity\">"
        )),
        "{activity}"
    );
    let row = &activity[at(activity, "data-row=\"activity\"")..];
    assert!(row.contains("class=\"tile tile-grey\""), "{row}");
    // The clock sits in its own nowrap span, so the sub-line is never cut in the middle of it.
    assert!(
        row.contains(&format!(
            ">Lock again · Done · <span class=\"nowrap\">{}</span></span>",
            this_minute.with_timezone(&oslo).format("%H:%M")
        )),
        "{row}"
    );
    // The page above was opened: it marked its events read, so no "new" badge (design 101 §5.1).
    assert!(!row.contains("data-activity-new"), "{row}");
    super::settings_pages::check_forms(&format!("/devices/{id}"), &summary);
}

/// One clock per Activity row (the user, 2026-10-20: "· 09:20 · 09:20"): design 38's start and
/// the Parent PIN's use carry their clock in the summary, which the row shows once, after it.
#[tokio::test]
async fn an_event_row_shows_its_clock_once() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Emma").await;
    sqlx::query("UPDATE provisioning_settings SET time_zone = 'Europe/Oslo'")
        .execute(&app.db)
        .await
        .unwrap();
    let now = Utc::now() - Duration::minutes(1);
    let happened = DateTime::from_timestamp(now.timestamp() - now.timestamp() % 60, 0).unwrap();
    let clock = happened
        .with_timezone(&chrono_tz::Europe::Oslo)
        .format("%H:%M")
        .to_string();
    // The last report's own clock, three hours earlier: never the row's.
    let earlier = (happened - Duration::hours(3))
        .with_timezone(&chrono_tz::Europe::Oslo)
        .format("%H:%M")
        .to_string();
    let mut ids = Vec::new();
    for (kind, title, summary) in [
        (
            "phone_on",
            "Emma was turned on",
            format!("{clock} · no shutdown seen · last report {earlier}, battery 10 %"),
        ),
        (
            "pin_used",
            "Parent PIN used on Emma",
            format!("Vibb One's Settings · {clock}"),
        ),
    ] {
        let event: i64 = sqlx::query_scalar(
            "INSERT INTO parent_events (device_id, kind, dedup_key, title, summary, target, happened_at) \
             VALUES (?, ?, ?, ?, ?, '/devices', ?) RETURNING id",
        )
        .bind(id)
        .bind(kind)
        .bind(kind)
        .bind(title)
        .bind(&summary)
        .bind(happened.to_rfc3339_opts(chrono::SecondsFormat::Millis, true))
        .fetch_one(&app.db)
        .await
        .unwrap();
        ids.push(event);
    }
    let before = Utc::now();
    let html = activity_page(&app, id, &cookie, "").await;
    let after = Utc::now();
    // The row's `when` is the zone's words at the page's `now` (between `before` and `after`):
    // "23:59", or "yesterday 23:59" just after local midnight - never the wall clock's day.
    let zone = crate::display_time::Zone::from_setting("Europe/Oslo");
    let whens = [zone.at(happened, before), zone.at(happened, after)];
    let activity = group(&html, "activity");
    let row = |event: i64| {
        let start = at(activity, &format!("data-event=\"{event}\""));
        let end = start + at(&activity[start..], "</button>");
        &activity[start..end]
    };
    let (on, pin) = (row(ids[0]), row(ids[1]));
    assert!(
        on.contains(&format!(
            "no shutdown seen · last report {earlier}, battery 10 % · <span title="
        )),
        "{on}"
    );
    assert!(
        pin.contains("Vibb One&#39;s Settings · <span title="),
        "{pin}"
    );
    for row in [on, pin] {
        // Once in the text; the exact time in `title=` ("… 18:56:00 CEST") is not shown.
        let exact = row.matches(&format!("{clock}:00")).count();
        assert_eq!(row.matches(&clock).count() - exact, 1, "{row}");
        assert!(
            whens
                .iter()
                .any(|when| row.contains(&format!(">{when}</span>"))),
            "{row}"
        );
    }
}

/// Design 48 §1.2, 48-7: the last week and at most fifty rows on the page (ten on the summary
/// until 2026-11-13) - but a command that can still be cancelled is shown at any age, outside
/// both, with its Cancel: on the summary as a row of its own above Activity's one row, back to the
/// summary's `#activity`; on the page back to the page's, its line first in the group (code QA M1:
/// in sight where the redirect lands). The summary's badge counts this parent's unread events of
/// the week's fifty rows; the page marks them read. The line shows even when nothing else is left.
#[tokio::test]
async fn activity_keeps_a_week_fifty_rows_and_what_can_be_cancelled() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Emma").await;
    let now = Utc::now();
    let eight_days = now - Duration::days(8);
    let waiting = command(&app, id, "end_windows", eight_days, "").await;
    let done = "delivered_at = requested_at, acknowledged_at = requested_at, result = 'ok'";
    command(&app, id, "ring", eight_days, done).await;
    event(&app, id, "Old", eight_days, "/devices").await;
    let add_events = |range: std::ops::RangeInclusive<i64>| {
        let app = &app;
        async move {
            for minute in range {
                event(
                    app,
                    id,
                    &format!("Event {minute}"),
                    now - Duration::minutes(minute),
                    "/devices",
                )
                .await;
            }
        }
    };
    add_events(1..=50).await;
    // Exactly the cap: the week's fifty events are new to this parent (not the eight-day-old command shown above with
    // Cancel, nor the old event).
    let summary = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    assert!(
        group(&summary, "activity").contains(
            "data-activity-new=\"50\"><span aria-hidden=\"true\">50 new</span>\
             <span class=\"visually-hidden\">50 new events</span>"
        ),
        "{summary}"
    );
    add_events(51..=52).await;
    let html = activity_page(&app, id, &cookie, "").await;
    let activity = group(&html, "activity");
    assert_eq!(activity.matches("data-event=").count(), 50, "{activity}");
    assert!(activity.contains(">Event 50<"), "{activity}");
    assert!(!activity.contains(">Event 51<"), "{activity}");
    assert!(!activity.contains(">Old<"), "{activity}");
    assert!(!activity.contains("data-command=\"ring\""), "{activity}");
    let row = super::locate_page::recent_row(activity, "end_windows");
    assert!(row.contains(">Cancel</button>"), "{row}");
    assert!(
        activity.contains(&format!(
            "action=\"/devices/{id}/commands/{waiting}/cancel#activity\""
        )),
        "{activity}"
    );
    assert!(activity.contains("<input type=\"hidden\" name=\"back\" value=\"activity\">"));

    // The summary: the waiting command as its own row with Cancel, then the one row; the page marked the fifty it
    // lists read, so no badge (the two past the cap aren't in the summary's rows either); its words are the newest
    // other row's.
    let summary = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    let activity = group(&summary, "activity");
    let row = super::locate_page::recent_row(activity, "end_windows");
    assert!(row.contains(">Cancel</button>"), "{row}");
    assert!(activity.contains("<input type=\"hidden\" name=\"back\" value=\"summary\">"));
    assert!(
        at(activity, "data-command=\"end_windows\"") < at(activity, "data-row=\"activity\""),
        "{activity}"
    );
    assert_eq!(activity.matches("data-command=").count(), 1, "{activity}");
    assert!(!activity.contains("data-event="), "{activity}");
    assert!(activity.contains(">Event 1 · "), "{activity}");
    assert!(!activity.contains("data-activity-new"), "{activity}");

    // The page's Cancel lands back on the page's group, with its line.
    let res = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/commands/{waiting}/cancel"),
            Some(&cookie),
            &[("back", "activity")],
        )
        .await;
    assert_redirect(
        &res,
        &format!("/devices/{id}/activity?cancel=done"),
        Some("activity"),
    );
    app.assert_lands(&res, &cookie).await;
    let html = activity_page(&app, id, &cookie, "cancel=done").await;
    let activity = group(&html, "activity");
    assert!(
        activity.contains("data-flash=\"activity\">Cancelled."),
        "{activity}"
    );
    assert!(
        at(activity, "data-flash=") < at(activity, "data-event="),
        "the line first: {activity}"
    );

    // The only row of another phone: cancelled from the summary, the group stays for its line.
    let (jack, _) = app.enrolled_device("Jack").await;
    let allow = command(&app, jack, "allow_blocked", eight_days, "").await;
    let html = app
        .get_page(&format!("/devices/{jack}"), &cookie)
        .await
        .text();
    let (action, hidden) = forms(group(&html, "activity"))
        .into_iter()
        .find(|(action, _)| action.contains(&format!("/commands/{allow}/cancel")))
        .expect("the Cancel");
    assert!(action.ends_with("#activity"), "{action}");
    let sent: Vec<(&str, &str)> = hidden
        .iter()
        .map(|(k, v)| (k.as_str(), v.as_str()))
        .collect();
    let res = app
        .request_form(
            Method::POST,
            action.split('#').next().unwrap(),
            Some(&cookie),
            &sent,
        )
        .await;
    assert_redirect(
        &res,
        &format!("/devices/{jack}?cancel=done"),
        Some("activity"),
    );
    app.assert_lands(&res, &cookie).await;
    let html = app
        .get_page(&format!("/devices/{jack}?cancel=done"), &cookie)
        .await
        .text();
    let activity = group(&html, "activity");
    assert!(
        activity.contains("data-flash=\"activity\">Cancelled. The phone will never get it."),
        "{activity}"
    );
    assert!(
        !activity.contains("data-command"),
        "8 days old and done: {activity}"
    );
}

/// The summary's one row (code QA L2, L3; design 101 §5): its words are the newest row not already shown above with
/// Cancel, escaped, the clock in a nowrap span; "2 nye" counts this parent's unread events of the phone, never a
/// command, and only while there are some; opening the Activity page marks what it lists read for this parent alone
/// (the unread dot on its rows, QA M7; the app badge's count, L6). A command still cancellable from before the week is
/// shown with its Cancel but is no row of the week, so alone it leaves no row to the page. An unknown phone's page is a
/// 404.
#[tokio::test]
async fn the_summary_row_counts_what_is_new_to_this_parent() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    // A second parent, made first: a new parent starts with nothing unread (design 62 §4.1).
    let other = app.admin_cookie_as("other", "Other").await;
    let (lily, _) = app.enrolled_device("Lily").await;
    let now = Utc::now();
    event(
        &app,
        lily,
        "<b>Jack</b>",
        now - Duration::minutes(5),
        "/devices",
    )
    .await;
    event(&app, lily, "Second", now - Duration::minutes(9), "/devices").await;
    command(&app, lily, "end_windows", now, "").await;
    let summary = app
        .get_page(&format!("/devices/{lily}"), &cookie)
        .await
        .text();
    let activity = group(&summary, "activity");
    assert!(
        super::locate_page::recent_row(activity, "end_windows").contains(">Cancel</button>"),
        "{activity}"
    );
    let newest = &activity[at(activity, "data-newest")..];
    let newest = &newest[..at(newest, "</span></span>")];
    assert!(newest.contains(">&#60;b&#62;Jack"), "{newest}");
    assert!(newest.contains(" · <span class=\"nowrap\">"), "{newest}");
    assert!(
        !newest.contains("Lock again"),
        "the waiting row is above: {newest}"
    );
    assert!(!activity.contains("<b>Jack"), "{activity}");
    // Two unread events and a command (which has no read state): "2 new", spoken in full.
    assert!(
        activity.contains(
            "data-activity-new=\"2\"><span aria-hidden=\"true\">2 new</span>\
             <span class=\"visually-hidden\">2 new events</span>"
        ),
        "{activity}"
    );
    assert!(!activity.contains("data-activity-count"), "{activity}");
    let nb = app
        .get_page(&format!("/devices/{lily}?lang=nb"), &cookie)
        .await
        .text();
    assert!(
        nb.contains(">2 nye</span>") && nb.contains("2 nye hendelser"),
        "{nb}"
    );

    // The page shows which are new (the dot and its word) and marks them read; the app badge's count is what is left.
    let page = activity_page(&app, lily, &cookie, "").await;
    assert_eq!(page.matches("class=\"unread-dot\"").count(), 2, "{page}");
    assert!(
        page.contains("<span class=\"visually-hidden\">Unread: </span>"),
        "{page}"
    );
    assert!(page.contains("<span hidden data-unread=\""), "{page}");
    let summary = app
        .get_page(&format!("/devices/{lily}"), &cookie)
        .await
        .text();
    assert!(
        !group(&summary, "activity").contains("data-activity-new"),
        "read now"
    );
    // Read is read: a second look has no dots.
    let again = activity_page(&app, lily, &cookie, "").await;
    assert!(!again.contains("unread-dot"), "{again}");
    // Another parent's state is untouched.
    let theirs = app
        .get_page(&format!("/devices/{lily}"), &other)
        .await
        .text();
    assert!(
        group(&theirs, "activity").contains("data-activity-new=\"2\""),
        "{theirs}"
    );

    // Only a command from before the week, still cancellable: its row and Cancel, no row to the page.
    let (jack, _) = app.enrolled_device("Jack").await;
    command(&app, jack, "end_windows", now - Duration::days(8), "").await;
    let summary = app
        .get_page(&format!("/devices/{jack}"), &cookie)
        .await
        .text();
    let activity = group(&summary, "activity");
    assert!(
        super::locate_page::recent_row(activity, "end_windows").contains(">Cancel</button>"),
        "{activity}"
    );
    assert!(!activity.contains("data-row=\"activity\""), "{activity}");

    let res = app.get_page("/devices/999999/activity", &cookie).await;
    assert_eq!(res.status, StatusCode::NOT_FOUND);
}

/// Design 48 §1.2, 48-10: an event's row marks it read and goes where it happened; its form
/// carries this phone, so one pruned meanwhile (or a target that isn't a local path) comes back
/// to this phone's inbox, not the top of the summary.
#[tokio::test]
async fn an_event_opens_where_it_happened_or_this_phones_inbox() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    let target = format!("/devices/{id}/lock#parent-pin");
    let pin = event(&app, id, "Parent PIN used", Utc::now(), &target).await;
    let html = activity_page(&app, id, &cookie, "").await;
    let (action, hidden) = forms(group(&html, "activity"))
        .into_iter()
        .find(|(action, _)| action == &format!("/notifications/{pin}/open"))
        .expect("the event's form");
    assert_eq!(
        hidden,
        [("from", "devices".to_string()), ("device", id.to_string())]
            .map(|(k, v)| (k.to_string(), v))
    );
    let sent: Vec<(&str, &str)> = hidden
        .iter()
        .map(|(k, v)| (k.as_str(), v.as_str()))
        .collect();
    let res = app
        .request_form(Method::POST, &action, Some(&cookie), &sent)
        .await;
    assert_redirect(&res, &format!("/devices/{id}/lock"), Some("parent-pin"));
    let read: bool =
        sqlx::query_scalar("SELECT EXISTS (SELECT 1 FROM parent_event_reads WHERE event_id = ?)")
            .bind(pin)
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert!(read);
    sqlx::query("DELETE FROM parent_events")
        .execute(&app.db)
        .await
        .unwrap();
    let res = app
        .request_form(Method::POST, &action, Some(&cookie), &sent)
        .await;
    assert_redirect(
        &res,
        &format!("/notifications?from=devices&device={id}"),
        Some("inbox"),
    );
    app.assert_lands(&res, &cookie).await;
}

/// A lift (`time_lifts`) granted at `made`, over at `expires`; `early` set when ended with End now.
async fn lift(
    app: &TestApp,
    device: i64,
    rule: Option<&str>,
    minutes: i64,
    made: DateTime<Utc>,
    expires: DateTime<Utc>,
    early: Option<DateTime<Utc>>,
) -> i64 {
    sqlx::query_scalar(
        "INSERT INTO time_lifts (device_id, target, rule_name, minutes, created_at, expires_at, \
         created_by, ended_early_at) VALUES (?, ?, ?, ?, ?, ?, 'parent', ?) RETURNING id",
    )
    .bind(device)
    .bind(if rule == Some("budget") {
        "budget"
    } else {
        "rule"
    })
    .bind(rule.filter(|r| *r != "budget"))
    .bind(minutes)
    .bind(db_time(made))
    .bind(db_time(expires))
    .bind(early.map(db_time))
    .fetch_one(&app.db)
    .await
    .unwrap()
}

/// The user, 2026-11-02: ended pauses and extra time show in Activity (Device › Time Rules' Recent
/// went), mixed in by when each was granted, how it ended in the row, read-only; a pause still
/// running is Quick actions' alone, and one older than the week is gone.
#[tokio::test]
async fn activity_shows_ended_pauses_and_extra_time_by_when_granted() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    sqlx::query("UPDATE provisioning_settings SET time_zone = 'Europe/Oslo'")
        .execute(&app.db)
        .await
        .unwrap();
    let oslo = chrono_tz::Europe::Oslo;
    let now = Utc::now();
    let today = now.with_timezone(&oslo).date_naive();
    let yesterday = |h: u32, m: u32| {
        (today - Duration::days(1))
            .and_hms_opt(h, m, 0)
            .unwrap()
            .and_local_timezone(oslo)
            .single()
            .unwrap()
            .with_timezone(&Utc)
    };
    let all = lift(&app, id, None, 60, yesterday(10, 0), yesterday(11, 0), None).await;
    let extra = lift(
        &app,
        id,
        Some("budget"),
        15,
        yesterday(12, 0),
        yesterday(12, 0) + Duration::hours(12),
        None,
    )
    .await;
    let pin = event(&app, id, "Parent PIN used", yesterday(13, 0), "/devices").await;
    let skole = lift(
        &app,
        id,
        Some("Skole"),
        30,
        yesterday(14, 0),
        yesterday(14, 30),
        Some(yesterday(14, 10)),
    )
    .await;
    let running = lift(
        &app,
        id,
        Some("Kveld"),
        30,
        now - Duration::minutes(2),
        now + Duration::minutes(28),
        None,
    )
    .await;
    let old = now - Duration::days(8);
    let gone = lift(
        &app,
        id,
        Some("Gammel"),
        15,
        old,
        old + Duration::minutes(15),
        None,
    )
    .await;

    let html = activity_page(&app, id, &cookie, "").await;
    let activity = group(&html, "activity");
    let order = [
        at(activity, &format!("data-lift=\"{skole}\"")),
        at(activity, &format!("data-event=\"{pin}\"")),
        at(activity, &format!("data-lift=\"{extra}\"")),
        at(activity, &format!("data-lift=\"{all}\"")),
    ];
    assert!(order.is_sorted(), "{activity}");
    for words in [
        ">Skole paused for 30\u{a0}min<",
        ">yesterday 14:00 · <span class=\"tone-grey\">Ended early yesterday 14:10<",
        ">+15\u{a0}min extra screen time<",
        ">yesterday 12:00 · <span class=\"tone-green\">Added<",
        // A duration's number and unit never part at a line's end (2026-11-13: "h" alone).
        ">All rules paused for 1\u{a0}h<",
        ">yesterday 10:00 · <span class=\"tone-grey\">Ended yesterday 11:00<",
    ] {
        assert!(activity.contains(words), "{words}: {activity}");
    }
    // Read-only; the running pause is Quick actions' alone; the old one is past the week.
    assert!(!activity.contains("/lifts/"), "{activity}");
    let summary = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    assert!(
        group(&summary, "quick").contains(&format!("data-lift=\"{running}\"")),
        "{summary}"
    );
    // The summary's one row: the newest (the running pause is Quick's), its unit kept on.
    assert!(
        group(&summary, "activity").contains(
            ">Skole paused for 30\u{a0}min · <span class=\"nowrap\">yesterday 14:00</span></span>"
        ),
        "{summary}"
    );
    for lift in [running, gone] {
        assert!(
            !activity.contains(&format!("data-lift=\"{lift}\"")),
            "{activity}"
        );
    }

    let html = activity_page(&app, id, &cookie, "lang=nb").await;
    let activity = group(&html, "activity");
    for words in [
        ">Skole satt på pause i 30\u{a0}min<",
        ">i går 14:00 · <span class=\"tone-grey\">Avsluttet tidlig i går 14:10<",
        ">+15\u{a0}min ekstra skjermtid<",
        ">i går 12:00 · <span class=\"tone-green\">Lagt til<",
        ">Alle regler satt på pause i 1\u{a0}t<",
        ">i går 10:00 · <span class=\"tone-grey\">Sluttet i går 11:00<",
    ] {
        assert!(activity.contains(words), "{words}: {activity}");
    }
}

/// The phone, its settings, its last report and its lifts are a 500 on a DB error - never an
/// empty summary that reads as "nothing to say"; an unknown phone is a 404.
#[tokio::test]
async fn the_summary_fails_loudly_on_a_db_error() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    // The catalog's pins and the commands' answers too: without them an imposter or an answered
    // Allow would be offered (qa-31-s10-code L4).
    for table in [
        "time_lifts",
        "device_status",
        "device_policy",
        "tracked_apps",
        "device_commands",
    ] {
        sqlx::query(&format!("ALTER TABLE {table} RENAME TO {table}_gone"))
            .execute(&app.db)
            .await
            .unwrap();
        let res = app.get_page(&format!("/devices/{id}"), &cookie).await;
        assert_eq!(res.status, StatusCode::INTERNAL_SERVER_ERROR, "{table}");
        assert!(res.text().contains("Couldn't read this phone"), "{table}");
        sqlx::query(&format!("ALTER TABLE {table}_gone RENAME TO {table}"))
            .execute(&app.db)
            .await
            .unwrap();
    }
    let res = app.get_page(&format!("/devices/{id}"), &cookie).await;
    assert_eq!(res.status, StatusCode::OK);
    let res = app.get_page("/devices/9999", &cookie).await;
    assert_eq!(res.status, StatusCode::NOT_FOUND);
}
