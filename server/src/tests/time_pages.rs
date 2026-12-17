//! Design 31 step 9: Settings › Time Rules (`/schedules`), the Daily Limit page, the rule editor
//! and Device › Time. The POST routes are the step-6 ones; this checks the pages, where every form
//! returns (the redirect table, §5.1, built from the rendered forms), the `section` split of
//! `/schedules/device/{id}` (§5.6, H1), refusals in place and local times.

use axum::http::{Method, StatusCode};
use serde_json::json;

use super::settings_pages::encloses;
use super::{
    Section, TestApp, assert_redirect, autosaves, device_page, form_action_of, input_checked,
    nav_current, tags,
};

/// An editor's band (design 84): the back link, the title and Save, above the form.
fn bar(html: &str) -> &str {
    let at = html.find("<header class=\"band").expect("the band");
    let end = html[at..].find("</header>").unwrap();
    &html[at..at + end]
}

/// An editor's flash box, the form's first box in view (`.editor-flash`): the save's flash or a
/// refusal's reason.
fn flash_box(html: &str) -> &str {
    let at = html
        .find("<div class=\"editor-flash\">")
        .expect("the flash box");
    let end = html[at..].find("</div>").unwrap();
    &html[at..at + end]
}

/// A form on a page: its action, where it starts, and its hidden fields.
type Form = (String, usize, Vec<(String, String)>);

/// Every form on `html`.
fn forms(html: &str) -> Vec<Form> {
    tags(html, "form")
        .into_iter()
        .map(|form| {
            let end = html[form.start..]
                .find("</form>")
                .map_or(html.len(), |e| form.start + e);
            let hidden = tags(&html[form.start..end], "input")
                .into_iter()
                .filter(|input| input.attr("type") == Some("hidden"))
                .map(|input| {
                    (
                        input.attr("name").unwrap_or("").to_string(),
                        input.attr("value").unwrap_or("").to_string(),
                    )
                })
                .collect();
            (
                form.attr("action").unwrap_or("").to_string(),
                form.start,
                hidden,
            )
        })
        .collect()
}

/// The section `id`'s markup.
fn section<'a>(html: &'a str, id: &str) -> &'a str {
    let at = html
        .find(&format!("<section id=\"{id}\""))
        .unwrap_or_else(|| panic!("no section {id}"));
    &html[at..at + html[at..].find("</section>").unwrap()]
}

async fn report(app: &TestApp, token: &str, state: serde_json::Value) {
    let res = app
        .request(
            Method::POST,
            "/api/devices/status",
            Some(token),
            Some(json!({
                "lock_reason": state["lock_reason"].as_str().unwrap_or("NONE"),
                "kiosk_engaged": true,
                "time_state": state
            })),
        )
        .await;
    assert_eq!(res.status, StatusCode::NO_CONTENT, "{}", res.text());
}

async fn add_rule(app: &TestApp, device: Option<i64>, name: &str, days: &str) -> i64 {
    sqlx::query_scalar(
        "INSERT INTO time_rules (device_id, name, kind, calls_allowed, exempt_apps_json, \
         days_json) VALUES (?, ?, 'school', 0, '[\"org.fossify.calendar\"]', ?) RETURNING id",
    )
    .bind(device)
    .bind(name)
    .bind(days)
    .fetch_one(&app.db)
    .await
    .unwrap()
}

const SCHOOL_DAYS: &str = r#"[{"start":495,"end":870},{"start":495,"end":870},{"start":495,"end":870},{"start":495,"end":870},{"start":495,"end":870},null,null]"#;

async fn budget_of(app: &TestApp, id: i64) -> (String, bool) {
    sqlx::query_as(
        "SELECT daily_budget_json, custom_schedule_enabled FROM device_policy WHERE device_id = ?",
    )
    .bind(id)
    .fetch_one(&app.db)
    .await
    .unwrap()
}

/// Settings › Time Rules: everyone's rules as rows with their days, the daily limit's row, a row
/// per phone to its Time page. Links only - no form, nothing to jump from.
#[tokio::test]
async fn time_rules_lists_rules_the_limit_and_the_phones() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (anna, _) = app.enrolled_device("Anna").await;
    let (emil, _) = app.enrolled_device("Emil").await;
    let skole = add_rule(&app, None, "Skole", SCHOOL_DAYS).await;
    let broken = add_rule(&app, None, "Broken", "[1,2]").await;
    // A whole day reads as the editor shows it, not as it is served (`end: 0`; qa-66-code M1).
    add_rule(
        &app,
        None,
        "Helg",
        r#"[null,null,null,null,{"start":1200,"end":1439},{"start":0,"end":1439},null]"#,
    )
    .await;
    add_rule(&app, Some(emil), "Emil's own", SCHOOL_DAYS).await;
    // Emil has Skole and Broken switched off (migration 0115).
    for rule in [skole, broken] {
        sqlx::query("INSERT INTO device_rule_off (device_id, rule_id) VALUES (?, ?)")
            .bind(emil)
            .bind(rule)
            .execute(&app.db)
            .await
            .unwrap();
    }
    sqlx::query(
        "UPDATE global_schedule SET daily_budget_json = '[90,90,90,90,90,120,120]' WHERE id = 1",
    )
    .execute(&app.db)
    .await
    .unwrap();

    let html = app.get_page("/schedules", &cookie).await.text();
    assert_eq!(nav_current(&html), "settings");
    assert!(html.contains("<a class=\"nav-back\" href=\"/settings\">"));
    assert!(html.contains("<h1 class=\"page-title\">Time Rules</h1>"));
    assert!(tags(&html, "form").is_empty(), "links only");
    let rules = section(&html, "rules");
    assert!(rules.contains(&format!("href=\"/schedules/rules/{skole}\"")));
    assert!(rules.contains("Mon-Fri 08:15-14:30 · calls off"), "{rules}");
    // Where a phone has one of everyone's rules off, the rule's row says so.
    let skole_row = &rules[rules
        .find(&format!("href=\"/schedules/rules/{skole}\""))
        .unwrap()..];
    assert!(
        skole_row[..skole_row.find("</a>").unwrap()]
            .contains("<span data-off-for>Off for Emil</span>"),
        "{skole_row}"
    );
    assert_eq!(rules.matches("data-off-for").count(), 2, "Skole and Broken");
    assert!(rules.contains("Each rule is on for every phone until it is switched off"));
    assert!(
        rules.contains("Fri 20:00-23:59, Sat 00:00-23:59 · calls off"),
        "{rules}"
    );
    // A rule that doesn't read says so and still opens (to be saved again or deleted).
    assert!(rules.contains(&format!("href=\"/schedules/rules/{broken}\"")));
    assert!(rules.contains("Can&#39;t be read"));
    assert!(
        !rules.contains("Emil's own"),
        "a phone's own rule is on its Time page"
    );
    assert!(rules.contains("href=\"/schedules/rules/new\""));
    let limit = section(&html, "screen-time");
    assert!(limit.contains("href=\"/schedules/screen-time\""));
    assert!(limit.contains("Mon-Fri 90 min · Sat-Sun 2 h"), "{limit}");
    let phones = section(&html, "phones");
    let anna_row = &phones[phones
        .find(&format!("href=\"/devices/{anna}/time\""))
        .unwrap()..];
    // Each phone's rules in force: Anna everyone's three, Emil Helg and his own.
    assert!(anna_row[..anna_row.find("</a>").unwrap()].contains("data-in-force>3 rules<"));
    let emil_row = &phones[phones
        .find(&format!("href=\"/devices/{emil}/time\""))
        .unwrap()..];
    assert!(emil_row[..emil_row.find("</a>").unwrap()].contains("data-in-force>2 rules<"));
    // Design 113: the emergency fact once, in the rules' ⓘ; no footer under the phones.
    let rules_info = &rules[rules.find("<div class=\"group-footer\">").unwrap()..];
    assert!(
        rules_info.contains("<details class=\"info\">"),
        "{rules_info}"
    );
    assert!(rules_info.contains("<p>Emergency calls always work.</p>"));
    assert!(!phones.contains("group-footer"), "{phones}");
    // No device picker any more.
    assert!(!html.contains("Select a device"));

    // A stored limit that doesn't read says so.
    sqlx::query("UPDATE global_schedule SET daily_budget_json = '[60]' WHERE id = 1")
        .execute(&app.db)
        .await
        .unwrap();
    let html = app.get_page("/schedules", &cookie).await.text();
    assert!(section(&html, "screen-time").contains("Can&#39;t be read"));
}

/// Daily Limit: one form, Save returns to its group with the flash; a refused day renders the page
/// again (400) as typed, the reason under that day, focused; nothing written.
#[tokio::test]
async fn the_daily_limit_saves_in_place_and_refuses_in_place() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let html = app.get_page("/schedules/screen-time", &cookie).await.text();
    assert_eq!(nav_current(&html), "settings");
    assert!(html.contains("<a class=\"nav-back\" href=\"/schedules\">"));
    assert_eq!(
        form_action_of(&html, "b0"),
        Some("/schedules/global#screen-time")
    );
    assert!(!html.contains("data-flash"));

    let res = app
        .request_form(
            Method::POST,
            "/schedules/global",
            Some(&cookie),
            &[("b0", "90"), ("b5", "120")],
        )
        .await;
    assert_redirect(&res, "/schedules/screen-time?saved=1", Some("screen-time"));
    let html = app
        .get_page("/schedules/screen-time?saved=1", &cookie)
        .await
        .text();
    assert!(section(&html, "screen-time").contains("data-flash=\"screen-time\""));
    assert!(html.contains("name=\"b0\" value=\"90\""));

    let res = app
        .request_form(
            Method::POST,
            "/schedules/global",
            Some(&cookie),
            &[("b0", "\"><b>x"), ("b3", "lots")],
        )
        .await;
    assert_eq!(res.status, StatusCode::BAD_REQUEST);
    let html = res.text();
    // The first bad day is refused; what was typed comes back escaped.
    assert!(html.contains("value=\"&#34;&#62;&#60;b&#62;x\""), "{html}");
    assert!(!html.contains("<b>x"));
    let b0 = tags(&html, "input")
        .into_iter()
        .find(|t| t.attr("name") == Some("b0"))
        .unwrap();
    assert!(b0.has("autofocus") && b0.attr("aria-invalid") == Some("true"));
    assert!(html.contains("id=\"b0-error\""));
    assert!(html.contains("value=\"lots\""));
    let stored: String =
        sqlx::query_scalar("SELECT daily_budget_json FROM global_schedule WHERE id = 1")
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert_eq!(stored, "[90,null,null,null,null,120,null]");
}

/// The rule editor is one form (§5.6): Save at the top, the type as an inline select, the calls
/// switch, 7 day rows, the exceptions in a `<details>` inside the form; Delete Rule… is a
/// `<details>` confirm outside it. A phone's own rule goes back to its Time page.
#[tokio::test]
async fn the_rule_editor_is_one_form_with_a_confirm() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    app.request(
        Method::POST,
        "/api/devices/status",
        Some(&token),
        Some(json!({
            "lock_reason": "NONE", "kiosk_engaged": true,
            "installed_apps": [
                {"package_name": "org.fossify.calendar", "label": "Kalender"},
                {"package_name": "org.fossify.clock", "label": "Klokke"}
            ]
        })),
    )
    .await;
    // Only the clock is allowed: the rule's calendar app stays ticked with its note (PLAN 2026-11-02).
    sqlx::query(
        "UPDATE device_policy SET allowlist_json = '[\"org.fossify.clock\"]' WHERE device_id = ?",
    )
    .bind(id)
    .execute(&app.db)
    .await
    .unwrap();
    let rule = add_rule(&app, None, "Skole", SCHOOL_DAYS).await;
    let html = app
        .get_page(&format!("/schedules/rules/{rule}"), &cookie)
        .await
        .text();
    assert_eq!(nav_current(&html), "settings");
    assert!(html.contains("<a class=\"nav-back\" href=\"/schedules\">"));
    assert!(html.contains("<h1 class=\"page-title\">Skole</h1>"));
    let all = forms(&html);
    let actions: Vec<&str> = all.iter().map(|(a, _, _)| a.as_str()).collect();
    let save = format!("/schedules/rules/{rule}#rule");
    let delete = format!("/schedules/rules/{rule}/delete");
    assert_eq!(actions, [save.as_str(), delete.as_str()]);
    for name in [
        "name",
        "kind",
        "calls_allowed",
        "d0_start",
        "d6_end",
        "exempt_apps",
    ] {
        assert_eq!(form_action_of(&html, name), Some(save.as_str()), "{name}");
    }
    // Save sits on the band, above the form, and submits it by its id.
    assert!(bar(&html).contains("form=\"rule\" data-save=\"rule\">Save</button>"));
    assert!(html.contains(&format!(
        "<form method=\"post\" action=\"{save}\" id=\"rule\">"
    )));
    assert!(html.find("</header>").unwrap() < all[0].1);
    assert!(html.contains("<option value=\"school\" selected>School</option>"));
    assert_eq!(input_checked(&html, "calls_allowed", ""), Some(false));
    assert!(html.contains("name=\"d0_start\" value=\"08:15\""));
    assert!(html.contains("name=\"d0_end\" value=\"14:30\""));
    assert!(html.contains("name=\"d5_start\" value=\"\""));
    // The exceptions: inside the form, in a <details>, the chosen app on.
    let exceptions = section(&html, "exceptions");
    assert!(exceptions.contains("<details class=\"cell disclosure\">"));
    assert!(exceptions.contains("data-value=\"apps\">Kalender<"));
    assert_eq!(
        input_checked(exceptions, "exempt_apps", "org.fossify.calendar"),
        Some(true)
    );
    assert_eq!(
        input_checked(exceptions, "exempt_apps", "org.fossify.clock"),
        Some(false)
    );
    assert!(exceptions.contains(
        "Kalender<span class=\"row-sub\" data-note=\"exception\">Not allowed on any phone</span>"
    ));
    for name in ["name", "kind", "calendar_allowed"] {
        assert_eq!(form_action_of(&html, name), Some(save.as_str()), "{name}");
    }
    // Delete is behind a confirm, after the rule's form.
    let confirm = section(&html, "delete");
    assert!(confirm.contains("<details class=\"confirm cell\">"));
    assert!(confirm.contains("Delete Rule&hellip;"));
    assert!(confirm.contains(&format!("action=\"{delete}\"")));
    assert!(!html.contains("confirm("));

    // A new rule: the same form, posting to /schedules/rules, no delete.
    let html = app.get_page("/schedules/rules/new", &cookie).await.text();
    assert!(html.contains("<h1 class=\"page-title\">New Rule</h1>"));
    assert_eq!(form_action_of(&html, "name"), Some("/schedules/rules#rule"));
    assert!(!html.contains("/delete"));
    // A phone's own: back to its Time page, its scope posted.
    let html = app
        .get_page(&format!("/schedules/rules/new?device={id}"), &cookie)
        .await
        .text();
    assert!(html.contains(&format!(
        "<a class=\"nav-back\" href=\"/devices/{id}/time\">"
    )));
    assert!(html.contains(&format!("name=\"scope\" value=\"{id}\"")));
    let own = add_rule(&app, Some(id), "Leggetid", SCHOOL_DAYS).await;
    let html = app
        .get_page(&format!("/schedules/rules/{own}"), &cookie)
        .await
        .text();
    assert!(html.contains(&format!(
        "<a class=\"nav-back\" href=\"/devices/{id}/time\">"
    )));
    assert!(section(&html, "delete").contains("Anna&#39;s phone is no longer locked by it."));

    // Unknown rule, unknown phone.
    let res = app.get_page("/schedules/rules/9999", &cookie).await;
    assert_eq!(res.status, StatusCode::NOT_FOUND);
    let res = app
        .get_page("/schedules/rules/new?device=9999", &cookie)
        .await;
    assert_eq!(res.status, StatusCode::NOT_FOUND);
    let res = app.get_page("/schedules/rules/new?device=x", &cookie).await;
    assert_eq!(res.status, StatusCode::BAD_REQUEST);
}

/// A refused rule renders its editor again (400) as typed, the reason under the field and that
/// field focused, so the answer lands on it; nothing is written.
#[tokio::test]
async fn a_refused_rule_renders_in_place_as_typed() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let rule = add_rule(&app, None, "Skole", SCHOOL_DAYS).await;
    let res = app
        .request_form(
            Method::POST,
            &format!("/schedules/rules/{rule}"),
            Some(&cookie),
            &[
                ("scope", ""),
                ("name", "Skole <ny>"),
                ("kind", "bedtime"),
                ("calls_allowed", "on"),
                ("exempt_apps", "org.fossify.calendar"),
                ("d0_start", "08:00"),
                ("d0_end", "13:00"),
                ("d3_start", "09:00"),
            ],
        )
        .await;
    assert_eq!(res.status, StatusCode::BAD_REQUEST);
    let html = res.text();
    assert!(html.contains("value=\"Skole &#60;ny&#62;\""));
    assert!(html.contains("<option value=\"bedtime\" selected>Bedtime</option>"));
    assert_eq!(input_checked(&html, "calls_allowed", ""), Some(true));
    assert_eq!(
        input_checked(&html, "exempt_apps", "org.fossify.calendar"),
        Some(true)
    );
    assert!(html.contains("name=\"d0_end\" value=\"13:00\""));
    let d3 = tags(&html, "input")
        .into_iter()
        .find(|t| t.attr("name") == Some("d3_start"))
        .unwrap();
    assert_eq!(d3.attr("value"), Some("09:00"));
    assert!(d3.has("autofocus") && d3.attr("aria-invalid") == Some("true"));
    assert!(html.contains("Thursday: give both times, or leave both empty."));
    // The reason is also the form's first box, which stays in view wherever the page opens.
    assert!(
        flash_box(&html).contains("Not saved. Thursday: give both times"),
        "{}",
        flash_box(&html)
    );
    let name: String = sqlx::query_scalar("SELECT name FROM time_rules WHERE id = ?")
        .bind(rule)
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(name, "Skole");

    // No name: the name field. Too many apps: the exceptions open with the reason.
    let res = app
        .request_form(
            Method::POST,
            "/schedules/rules",
            Some(&cookie),
            &[("scope", ""), ("name", " "), ("kind", "school")],
        )
        .await;
    assert_eq!(res.status, StatusCode::BAD_REQUEST);
    let html = res.text();
    let name = tags(&html, "input")
        .into_iter()
        .find(|t| t.attr("name") == Some("name"))
        .unwrap();
    assert!(name.has("autofocus"));
    assert!(html.contains("id=\"name-error\""));
    let apps: Vec<String> = (0..51).map(|i| format!("org.example.app{i}")).collect();
    let mut fields = vec![("scope", ""), ("name", "Mange"), ("kind", "custom")];
    fields.extend(apps.iter().map(|a| ("exempt_apps", a.as_str())));
    let res = app
        .request_form(Method::POST, "/schedules/rules", Some(&cookie), &fields)
        .await;
    assert_eq!(res.status, StatusCode::BAD_REQUEST);
    let html = res.text();
    let exceptions = section(&html, "exceptions");
    assert!(exceptions.contains("<details class=\"cell disclosure\" open>"));
    // In view: in the flash box, and right under the summary, above the 51 app rows (qa M2).
    assert!(flash_box(&html).contains("Not saved. Pick at most 50 apps."));
    let reason = exceptions.find("id=\"apps-error\"").unwrap();
    assert!(reason > exceptions.find("</summary>").unwrap());
    assert!(reason < exceptions.find("name=\"exempt_apps\"").unwrap());
    let count: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM time_rules")
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(count, 1);
}

/// §5.1's table for the time pages, posted from the rendered forms: each lands on its own group
/// (Device › Time Rules' `#everyone`, `#own-rules`, `#screen-time`; Daily Limit's
/// `#screen-time`), a rule's save on its page's form (`#rule`: Save is at the top), a new rule on
/// its new page, a delete on the list it was in. Each fragment is checked to be the element that
/// holds its form, the action's fragment to be the redirect's, every auto-save to have a
/// `<noscript>` Save. A form the table doesn't know fails.
#[tokio::test]
async fn every_form_on_the_time_pages_returns_to_its_group() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    let global = add_rule(&app, None, "Skole", SCHOOL_DAYS).await;
    let own = add_rule(&app, Some(id), "Leggetid", SCHOOL_DAYS).await;
    // An own rule switched off (kept from before migration 0115) shows its switch; the Own limit
    // on shows the day rows' form.
    let kept = add_rule(&app, Some(id), "Gammel", SCHOOL_DAYS).await;
    sqlx::query("INSERT INTO device_rule_off (device_id, rule_id) VALUES (?, ?)")
        .bind(id)
        .bind(kept)
        .execute(&app.db)
        .await
        .unwrap();
    sqlx::query("UPDATE device_policy SET custom_schedule_enabled = 1 WHERE device_id = ?")
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    let time = device_page(id, Section::Time);
    // Design 163: the daily limit, the app groups and the kid's switch are Screen Time's.
    let screen = device_page(id, Section::ScreenTime);
    // Design 139 §5.3: an app group's editor (its apps already stored: no app need be reported).
    let group: i64 = sqlx::query_scalar(
        "INSERT INTO app_groups (device_id, name, apps_json, days_json) VALUES (?, 'Spill', \
         '[\"org.example.game\"]', '[60,60,60,60,60,120,120]') RETURNING id",
    )
    .bind(id)
    .fetch_one(&app.db)
    .await
    .unwrap();
    let pages = [
        time.clone(),
        screen.clone(),
        "/schedules/screen-time".to_string(),
        "/schedules/rules/new".to_string(),
        format!("/schedules/rules/new?device={id}"),
        format!("/schedules/rules/{global}"),
        format!("/schedules/rules/{own}"),
        format!("/devices/{id}/time/groups/new"),
        format!("/devices/{id}/time/groups/{group}"),
    ];
    let mut seen = Vec::new();
    for page in pages {
        let html = app.get_page(&page, &cookie).await.text();
        for (action, start, hidden) in forms(&html) {
            let (target, action_fragment) = match action.split_once('#') {
                Some((t, f)) => (t.to_string(), Some(f.to_string())),
                None => (action.clone(), None),
            };
            let mut sent = hidden.clone();
            let add = |sent: &mut Vec<(String, String)>, k: &str, v: &str| {
                sent.push((k.to_string(), v.to_string()))
            };
            let new_id = || async {
                sqlx::query_scalar::<_, i64>("SELECT MAX(id) FROM time_rules")
                    .fetch_one(&app.db)
                    .await
                    .unwrap()
            };
            let new_group = || async {
                sqlx::query_scalar::<_, i64>("SELECT MAX(id) FROM app_groups")
                    .fetch_one(&app.db)
                    .await
                    .unwrap()
            };
            let mut expected: (String, Option<&str>) =
                if target == format!("/devices/{id}/time/groups/new") {
                    add(&mut sent, "name", "Video");
                    add(&mut sent, "apps", "org.example.video");
                    (String::new(), Some("group")) // the new id, after the post
                } else if target == format!("/devices/{id}/time/groups/{group}") {
                    add(&mut sent, "name", "Spill");
                    add(&mut sent, "apps", "org.example.game");
                    add(&mut sent, "b0", "30");
                    (format!("{target}?saved=1"), Some("group"))
                } else if target == format!("/devices/{id}/time/groups/{group}/delete") {
                    (format!("{screen}?notice=group_deleted"), Some("groups"))
                } else if target == format!("/devices/{id}/time/rules/{global}") {
                    // Unticked: off for the phone.
                    (time.clone(), Some("everyone"))
                } else if target == format!("/devices/{id}/time/rules/{kept}") {
                    add(&mut sent, "on", "on");
                    (time.clone(), Some("own-rules"))
                } else if target == format!("/schedules/device/{id}") {
                    if hidden.contains(&("section".to_string(), "limit".to_string())) {
                        add(&mut sent, "own_limit", "on");
                        (screen.clone(), Some("screen-time"))
                    } else {
                        add(&mut sent, "b0", "45");
                        (format!("{screen}?saved=budget"), Some("screen-time"))
                    }
                } else if target == format!("/devices/{id}/screen-week/kid") {
                    // Design 161 §7.2, 163 D9: For the Child's switch.
                    add(&mut sent, "screen_time_kid", "on");
                    (screen.clone(), Some("for-child"))
                } else if target == "/schedules/global" {
                    add(&mut sent, "b6", "120");
                    (
                        "/schedules/screen-time?saved=1".to_string(),
                        Some("screen-time"),
                    )
                } else if target == "/schedules/rules" {
                    for (k, v) in [
                        ("name", "Ny"),
                        ("kind", "custom"),
                        ("d1_start", "10:00"),
                        ("d1_end", "11:00"),
                    ] {
                        add(&mut sent, k, v);
                    }
                    (String::new(), Some("rule")) // the new id, after the post
                } else if target.ends_with("/delete") {
                    if page.ends_with(&format!("/{own}")) {
                        (format!("{time}?notice=deleted"), Some("own-rules"))
                    } else {
                        ("/schedules?notice=deleted".to_string(), Some("rules"))
                    }
                } else if target.starts_with("/schedules/rules/") {
                    for (k, v) in [
                        ("name", "Saved"),
                        ("kind", "school"),
                        ("d2_start", "08:00"),
                        ("d2_end", "09:00"),
                    ] {
                        add(&mut sent, k, v);
                    }
                    (format!("{target}?saved=1"), Some("rule"))
                } else {
                    panic!("{page}: a form the table doesn't know: {action}");
                };
            // A form whose answer is this page lands on the group that holds it (a delete goes to
            // the list it was in, another page).
            let same_page = expected.0.is_empty()
                || expected.0.split('?').next() == Some(page.split('?').next().unwrap());
            if let (Some(fragment), true) = (expected.1, same_page) {
                assert!(
                    encloses(&html, fragment, start),
                    "{page}: {action} lands on #{fragment}, which doesn't hold the form"
                );
            }
            // On its own page the action carries exactly the redirect's fragment, so a refusal
            // rendered in the POST's answer lands where the redirect would (a browser also keeps
            // an action's fragment over a redirect without one); elsewhere it has none.
            if same_page {
                assert_eq!(
                    action_fragment.as_deref(),
                    expected.1,
                    "{page}: {action}: the action's fragment is the redirect's"
                );
            } else {
                assert_eq!(action_fragment, None, "{page}: {action}");
            }
            let body = &html[start..start + html[start..].find("</form>").unwrap()];
            if body.contains("data-autosave") {
                assert!(
                    body.contains("<noscript>"),
                    "{page}: {action} has no <noscript> Save"
                );
            }
            let fields: Vec<(&str, &str)> =
                sent.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
            let res = app
                .request_form(Method::POST, &target, Some(&cookie), &fields)
                .await;
            if target == "/schedules/rules" {
                expected.0 = format!("/schedules/rules/{}?saved=added", new_id().await);
            }
            if target == format!("/devices/{id}/time/groups/new") {
                expected.0 = format!(
                    "/devices/{id}/time/groups/{}?saved=added",
                    new_group().await
                );
            }
            assert_redirect(&res, &expected.0, expected.1);
            app.assert_lands(&res, &cookie).await;
            seen.push(target);
        }
    }
    let d = |r: &str| format!("/devices/{id}/{r}");
    assert_eq!(
        seen,
        [
            d(&format!("time/rules/{global}")),
            d(&format!("time/rules/{kept}")),
            format!("/schedules/device/{id}"),
            format!("/schedules/device/{id}"),
            d("screen-week/kid"),
            "/schedules/global".to_string(),
            "/schedules/rules".to_string(),
            "/schedules/rules".to_string(),
            format!("/schedules/rules/{global}"),
            format!("/schedules/rules/{global}/delete"),
            format!("/schedules/rules/{own}"),
            format!("/schedules/rules/{own}/delete"),
            d("time/groups/new"),
            d(&format!("time/groups/{group}")),
            d(&format!("time/groups/{group}/delete")),
        ],
        "every form on the pages is in the table, in page order"
    );
    // Each did what it says.
    assert_eq!(
        budget_of(&app, id).await,
        ("[45,null,null,null,null,null,null]".to_string(), true)
    );
    let names: Vec<(Option<i64>, String)> =
        sqlx::query_as("SELECT device_id, name FROM time_rules ORDER BY id")
            .fetch_all(&app.db)
            .await
            .unwrap();
    assert_eq!(
        names,
        [
            (Some(id), "Gammel".to_string()),
            (None, "Ny".to_string()),
            (Some(id), "Ny".to_string())
        ]
    );
    // Skole was switched off, then deleted (its switch with it); Gammel switched on.
    let off: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM device_rule_off")
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(off, 0);
}

/// H1 (§5.6): the Own limit switch and the own limits share `/schedules/device/{id}`; a post with
/// a section writes only that section. A switch-only post keeps the limits (an unticked switch
/// sends nothing, and an absent limit used to mean "no limit"); a limits-only post keeps the
/// switch. A post without a known section is a 400.
#[tokio::test]
async fn a_switch_only_post_keeps_the_limits() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    let route = format!("/schedules/device/{id}");
    let post = |fields: Vec<(&'static str, &'static str)>| {
        let (app, cookie, route) = (&app, &cookie, &route);
        async move {
            app.request_form(Method::POST, route, Some(cookie), &fields)
                .await
        }
    };
    let res = post(vec![("section", "budget"), ("b0", "60"), ("b6", "120")]).await;
    assert_redirect(
        &res,
        &format!("/devices/{id}/screen-time?saved=budget"),
        Some("screen-time"),
    );
    assert_eq!(
        budget_of(&app, id).await,
        ("[60,null,null,null,null,null,120]".to_string(), false)
    );

    // The Own limit switch on, then off: the limits stay.
    for on in [true, false] {
        let mut fields = vec![("section", "limit")];
        if on {
            fields.push(("own_limit", "on"));
        }
        let res = post(fields).await;
        assert_redirect(
            &res,
            &format!("/devices/{id}/screen-time"),
            Some("screen-time"),
        );
        assert_eq!(
            budget_of(&app, id).await,
            ("[60,null,null,null,null,null,120]".to_string(), on)
        );
    }
    // The limits while the switch is on: the switch stays on.
    post(vec![("section", "limit"), ("own_limit", "on")]).await;
    post(vec![("section", "budget"), ("b2", "30")]).await;
    assert_eq!(
        budget_of(&app, id).await,
        ("[null,null,30,null,null,null,null]".to_string(), true)
    );
    // No section or another one is a 400; a refused limit renders Screen Time (400) as typed,
    // nothing written.
    for fields in [
        vec![("b1", "15")],
        vec![("section", "switch"), ("custom_schedule_enabled", "on")],
        vec![("section", "everything")],
    ] {
        let res = post(fields).await;
        assert_eq!(res.status, StatusCode::BAD_REQUEST);
    }
    let res = post(vec![("section", "budget"), ("b4", "1441")]).await;
    assert_eq!(res.status, StatusCode::BAD_REQUEST);
    let html = res.text();
    assert!(html.contains("<h1 class=\"page-title\">Screen Time</h1>"));
    let b4 = tags(&html, "input")
        .into_iter()
        .find(|t| t.attr("name") == Some("b4"))
        .unwrap();
    assert_eq!(b4.attr("value"), Some("1441"));
    assert!(b4.has("autofocus"));
    assert!(section(&html, "screen-time").contains("Friday: 0 to 1440 minutes"));
    assert_eq!(
        budget_of(&app, id).await,
        ("[null,null,30,null,null,null,null]".to_string(), true)
    );
    let res = app
        .request_form(
            Method::POST,
            "/schedules/device/9999",
            Some(&cookie),
            &[("section", "limit")],
        )
        .await;
    assert_eq!(res.status, StatusCode::NOT_FOUND);
}

/// The form on `html` whose action is `action`, up to its `</form>`.
fn form_with<'a>(html: &'a str, action: &str) -> &'a str {
    let at = html
        .find(&format!("action=\"{action}\""))
        .unwrap_or_else(|| panic!("no form to {action}"));
    let start = html[..at].rfind("<form").unwrap();
    &html[start..at + html[at..].find("</form>").unwrap()]
}

/// Lock Times (design 163; "Tidsregler" 2026-11-01): Now, Bedtime, everyone's rules with a switch each for this
/// phone, the phone's own rules - and no Extra Time Today, Pause a Rule or Recent (the summary's Quick actions and
/// Activity have them), nor Screen Time's groups. Every switch saves itself (with a `<noscript>` Save); one switched off
/// is dimmed. Screen Time's Own limit switch folds out the days.
#[tokio::test]
async fn device_time_rules_has_the_rules_alone() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    let skole = add_rule(&app, None, "Skole", SCHOOL_DAYS).await;
    let middag = add_rule(&app, None, "Middag", SCHOOL_DAYS).await;
    let own = add_rule(&app, Some(id), "Fotball", SCHOOL_DAYS).await;
    // A running pause: the page no longer lists it.
    sqlx::query(
        "INSERT INTO time_lifts (device_id, target, rule_id, rule_name, minutes, expires_at) \
         VALUES (?, 'rule', NULL, NULL, 30, datetime('now', '+30 minutes'))",
    )
    .bind(id)
    .execute(&app.db)
    .await
    .unwrap();
    let page = device_page(id, Section::Time);
    let html = app.get_page(&page, &cookie).await.text();
    assert_eq!(nav_current(&html), "devices");
    assert!(html.contains(&format!("<a class=\"nav-back\" href=\"/devices/{id}\">")));
    assert!(html.contains("<h1 class=\"page-title\">Lock Times</h1>"));
    assert!(html.contains("<title>Lock Times · Anna"), "the tab's title");
    let order: Vec<usize> = ["now", "bedtime", "everyone", "own-rules"]
        .iter()
        .map(|g| html.find(&format!("<section id=\"{g}\"")).expect(g))
        .collect();
    assert!(order.windows(2).all(|w| w[0] < w[1]), "{order:?}");
    for gone in [
        "extra",
        "pause",
        "lifts",
        "rules",
        "today",
        "screen-week",
        "screen-time",
        "groups",
        "for-child",
    ] {
        assert!(!html.contains(&format!("<section id=\"{gone}\"")), "{gone}");
    }
    assert!(!html.contains("/lifts"), "no lift form");
    assert!(!html.contains("End now"));
    assert!(section(&html, "now").contains("No report yet"));

    // Everyone's rules: a switch each, on, saving itself, back on #everyone.
    let everyone = section(&html, "everyone");
    for rule in [skole, middag] {
        let form = form_with(
            everyone,
            &format!("/devices/{id}/time/rules/{rule}#everyone"),
        );
        assert!(autosaves(form, "on"));
        assert_eq!(input_checked(form, "on", "on"), Some(true));
        assert!(form.contains("<noscript>"));
        assert!(!form.contains("row-dim"));
    }
    assert!(everyone.contains("Mon-Fri 08:15-14:30 · calls off"));
    // Design 113: the way to everyone's rules is a link row; the footer is an ⓘ alone.
    assert!(
        everyone.contains("<a class=\"row\" href=\"/schedules#rules\">"),
        "{everyone}"
    );
    assert!(!everyone.contains("under Settings."), "{everyone}");
    let panel = &everyone[everyone
        .find("<div class=\"info-panel\">")
        .expect("the footer ⓘ")..];
    assert!(panel.contains("A rule added later is on."), "{everyone}");
    // The own rules: rows to the editor, no switch while on.
    let own_rules = section(&html, "own-rules");
    assert!(own_rules.contains("Anna&#39;s Own Rules"), "{own_rules}");
    assert!(own_rules.contains(&format!("href=\"/schedules/rules/{own}\"")));
    assert!(own_rules.contains(&format!("href=\"/schedules/rules/new?device={id}\"")));
    assert!(tags(own_rules, "form").is_empty());
    let panel = &own_rules[own_rules
        .find("<div class=\"info-panel\">")
        .expect("the footer ⓘ")..];
    assert!(panel.contains("They apply as well as everyone&#39;s rules that are on."));
    assert!(
        panel.contains("Emergency calls always work."),
        "KEEP, in the ⓘ"
    );
    // No footer under Bedtime (design 113).
    assert!(!section(&html, "bedtime").contains("group-footer"));
    // Screen Time's daily limit: the Own limit switch off, everyone's limit as the row's value; its (i) says what
    // still works (design 163 D8).
    let screen = device_page(id, Section::ScreenTime);
    let screen_html = app.get_page(&screen, &cookie).await.text();
    let limit = section(&screen_html, "screen-time");
    assert!(autosaves(limit, "own_limit"));
    assert_eq!(input_checked(limit, "own_limit", ""), Some(false));
    assert!(limit.contains("<noscript>"));
    assert!(limit.contains("data-row=\"everyone-limit\""));
    assert!(!limit.contains("name=\"b0\""), "no day rows while off");
    assert!(
        limit.contains("emergency calls always do."),
        "the (i): {limit}"
    );

    // Skole switched off for Anna: dimmed and unticked; Middag stays on.
    let res = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/time/rules/{skole}"),
            Some(&cookie),
            &[],
        )
        .await;
    assert_redirect(&res, &page, Some("everyone"));
    let html = app.get_page(&page, &cookie).await.text();
    let everyone = section(&html, "everyone");
    let form = form_with(
        everyone,
        &format!("/devices/{id}/time/rules/{skole}#everyone"),
    );
    assert!(form.contains("class=\"cell row-dim\""), "{form}");
    assert_eq!(input_checked(form, "on", "on"), Some(false));
    let form = form_with(
        everyone,
        &format!("/devices/{id}/time/rules/{middag}#everyone"),
    );
    assert_eq!(input_checked(form, "on", "on"), Some(true));

    // The Own limit on: the seven days and Save fold out, everyone's row goes.
    sqlx::query("UPDATE device_policy SET custom_schedule_enabled = 1 WHERE device_id = ?")
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    let html = app.get_page(&screen, &cookie).await.text();
    let limit = section(&html, "screen-time");
    assert_eq!(input_checked(limit, "own_limit", ""), Some(true));
    assert!((0..7).all(|i| limit.contains(&format!("name=\"b{i}\""))));
    assert!(!limit.contains("data-row=\"everyone-limit\""));
    assert!(
        !limit.contains("Minutes a day"),
        "the unit and the placeholder say it"
    );
}

/// The phone's state on Device › Time comes from its last report, in the Phone Setup zone: the
/// report's age with the exact local time in `title`, the lock as §3.10's badge (an old report says
/// "at last report" and shows no screen time). The end ("until …") shows only once the phone sends
/// its time zone (`time_state.zone`): without it the badge degrades to the rule's name.
#[tokio::test]
async fn device_time_shows_the_phones_state_in_local_time() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    sqlx::query("UPDATE provisioning_settings SET time_zone = 'Asia/Tokyo' WHERE id = 1")
        .execute(&app.db)
        .await
        .unwrap();
    let (id, token) = app.enrolled_device("Anna").await;
    let zone = crate::display_time::Zone::from_setting("Asia/Tokyo");
    let now = chrono::Utc::now();
    let today = zone.today(now).to_string();
    let minute = {
        use chrono::Timelike;
        let local = zone.local(now);
        i64::from(local.hour() * 60 + local.minute())
    };
    // A rule running now on every day, ending in an hour (or tomorrow, past midnight).
    let window = json!({"start": (minute - 60).rem_euclid(1440), "end": (minute + 60) % 1440});
    let rule = add_rule(
        &app,
        None,
        "Skole",
        &serde_json::Value::Array(vec![window; 7]).to_string(),
    )
    .await;
    let state = |zone: Option<&str>, day: &str| {
        json!({
            "day": day, "used_minutes": 42, "budget_minutes": 90, "extra_minutes": 0,
            "active_rule_id": rule, "active_rule_name": "Skole", "calls_blocked": true,
            "lock_reason": "SCHOOL", "lifts_active": [], "zone": zone
        })
    };
    let time = device_page(id, Section::Time);

    // A launcher from before design 34 P13 sends no zone: the rule's name, no end.
    report(&app, &token, state(None, &today)).await;
    let html = app.get_page(&time, &cookie).await.text();
    let now_group = section(&html, "now");
    assert!(
        now_group.contains("<span class=\"badge badge-lock\">Skole</span>"),
        "{now_group}"
    );
    assert!(!now_group.contains("until"));
    assert!(now_group.contains(">Locked by a rule<"), "{now_group}");
    assert!(!now_group.contains("data-next"), "no Next under a rule");
    // Screen Time's Today (design 163 D3): what is left of the limit, alone.
    let screen = device_page(id, Section::ScreenTime);
    let today_group = section(&app.get_page(&screen, &cookie).await.text(), "today").to_string();
    assert!(today_group.contains(">Left<"), "{today_group}");
    assert!(today_group.contains(">48\u{a0}min<"), "{today_group}");
    assert!(!today_group.contains(">Used<"), "{today_group}");

    // Once a phone in the Phone Setup zone says so, the end shows. A fresh report: no word of when it came
    // (design 113: the footer only past window_relock::REPORT_AGE_NOTE_MS).
    report(&app, &token, state(Some("Asia/Tokyo"), &today)).await;
    let html = app.get_page(&time, &cookie).await.text();
    assert!(section(&html, "now").contains("Skole until "), "{html}");
    assert!(!section(&html, "now").contains("data-reported"), "{html}");

    // 20 minutes old, under the 35: still no footer, so the badge says when itself.
    let at = now - chrono::Duration::minutes(20) - chrono::Duration::seconds(30);
    for table in ["device_status SET reported_at", "devices SET last_seen_at"] {
        let column = if table.starts_with("devices") {
            "id"
        } else {
            "device_id"
        };
        sqlx::query(&format!("UPDATE {table} = ? WHERE {column} = ?"))
            .bind(at.format("%Y-%m-%d %H:%M:%S").to_string())
            .bind(id)
            .execute(&app.db)
            .await
            .unwrap();
    }
    let html = app.get_page(&time, &cookie).await.text();
    let now_group = section(&html, "now");
    assert!(!now_group.contains("data-reported"), "{now_group}");
    assert!(
        now_group.contains("Skole · at last report ("),
        "{now_group}"
    );

    // An old report (yesterday 10:00 UTC): its age, the exact local time in `title` - never the
    // UTC clock -, "at last report", no screen time.
    let yesterday = (now - chrono::Duration::days(1)).date_naive();
    let reported = yesterday.and_hms_opt(10, 0, 0).unwrap().and_utc();
    let phone_day = zone.local(reported).date_naive().to_string();
    report(&app, &token, state(Some("Asia/Tokyo"), &phone_day)).await;
    sqlx::query("UPDATE device_status SET reported_at = ? WHERE device_id = ?")
        .bind(reported.format("%Y-%m-%d %H:%M:%S").to_string())
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    sqlx::query("UPDATE devices SET last_seen_at = ? WHERE id = ?")
        .bind(reported.format("%Y-%m-%d %H:%M:%S").to_string())
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    let html = app.get_page(&time, &cookie).await.text();
    let now_group = section(&html, "now");
    assert!(
        now_group.contains(&format!("title=\"{}\"", zone.exact(reported))),
        "{now_group}"
    );
    assert!(now_group.contains("19:00:00 JST"));
    assert!(now_group.contains(&format!(">{}<", zone.relative(reported, now))));
    assert!(now_group.contains("Skole · at last report"), "{now_group}");
    assert!(!now_group.contains("until"));
    assert!(
        !app.get_page(&screen, &cookie)
            .await
            .text()
            .contains("<section id=\"today\""),
        "no Today from an old report"
    );
}

/// Device › Time fails loudly: an unknown phone is a 404, an unreadable part a 500 - never an
/// empty list that reads as "no rules". A phone not set up has the page (its rules reach it with
/// its first settings).
#[tokio::test]
async fn device_time_fails_loudly_and_works_before_setup() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let res = app
        .get_page(&device_page(9999, Section::Time), &cookie)
        .await;
    assert_eq!(res.status, StatusCode::NOT_FOUND);
    let (fresh, _) = app.create_device("New").await;
    let res = app
        .get_page(&device_page(fresh, Section::Time), &cookie)
        .await;
    assert_eq!(res.status, StatusCode::OK);
    assert!(res.text().contains("No report yet"));
    for table in ["device_rule_off", "time_rules"] {
        let app = TestApp::new().await;
        let cookie = app.admin_cookie().await;
        let (id, _) = app.enrolled_device("Anna").await;
        sqlx::query(&format!("ALTER TABLE {table} RENAME TO gone"))
            .execute(&app.db)
            .await
            .unwrap();
        let res = app.get_page(&device_page(id, Section::Time), &cookie).await;
        assert_eq!(res.status, StatusCode::INTERNAL_SERVER_ERROR, "{table}");
        let res = app.get_page("/schedules", &cookie).await;
        if table == "time_rules" {
            assert_eq!(res.status, StatusCode::INTERNAL_SERVER_ERROR);
        }
    }
}

/// The summary: the Time card is a row ("Time Rules · 2 rules", the rules in force since each has
/// its own switch, 2026-11-01); its lifts are the quick actions (design 31 step 10), never the
/// rules' own forms.
#[tokio::test]
async fn the_device_page_has_a_time_row() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    let skole = add_rule(&app, None, "Skole", SCHOOL_DAYS).await;
    add_rule(&app, Some(id), "Fotball", SCHOOL_DAYS).await;
    let row_of = |html: &str| {
        let row = &html[html.find("data-row=\"time\"").unwrap()..];
        row[..row.find("</a>").unwrap()].to_string()
    };
    let html = app
        .get_page(&device_page(id, Section::Summary), &cookie)
        .await
        .text();
    let row = row_of(&html);
    assert!(html.contains(&format!("href=\"/devices/{id}/time\" data-row=\"time\"")));
    assert!(row.contains(">Lock Times<"), "{row}");
    assert!(row.contains(">2 rules<"), "{row}");
    assert!(!html.contains("id=\"time\""));
    assert!(!html.contains("/schedules/device/"));
    assert!(!html.contains("/schedules?device="));
    assert!(!html.contains("/time/rules/"));
    // Skole switched off: one rule in force; Pause offers only Fotball, while Slå på regel still
    // offers Skole (design 123: every rule the phone may use can be turned on).
    sqlx::query("INSERT INTO device_rule_off (device_id, rule_id) VALUES (?, ?)")
        .bind(id)
        .bind(skole)
        .execute(&app.db)
        .await
        .unwrap();
    let html = app
        .get_page(&device_page(id, Section::Summary), &cookie)
        .await
        .text();
    assert!(row_of(&html).contains(">1 rule<"));
    let quick = &html[html.find("<section id=\"quick\"").unwrap()..];
    let option = |name: &str| {
        let end = quick.find(&format!(">{name}</option>")).expect(name);
        let start = quick[..end].rfind("<option").unwrap();
        quick[start..end].to_string()
    };
    assert!(option("Fotball").contains(" data-pause"));
    assert!(option("Skole").contains(" data-on"));
    assert!(!option("Skole").contains(" data-pause"));
}

/// The row `key` of the phone page's Settings, up to its end.
fn settings_row(html: &str, key: &str) -> String {
    let row = &html[html
        .find(&format!("data-row=\"{key}\""))
        .unwrap_or_else(|| panic!("no row {key}"))..];
    row[..row.find("</a>").unwrap()].to_string()
}

/// A rule's every-day window starting a good hour from now in Phone Setup's `zone`, ending 30 minutes later.
fn soon(zone: &crate::display_time::Zone) -> String {
    use chrono::Timelike;
    let local = zone.local(chrono::Utc::now());
    let minute = i64::from(local.hour() * 60 + local.minute());
    let start = ((minute + 120) % 1440).min(1380);
    serde_json::Value::Array(vec![json!({"start": start, "end": start + 30}); 7]).to_string()
}

/// Design 163 D4, D10: Lock Times' Now says only what a rule does - "No", with the Quick Actions' "Next:" line, while
/// nothing locks and while only the used-up daily limit does (that is Screen Time's "Used up", never a rule).
#[tokio::test]
async fn lock_times_now_says_no_and_what_is_next() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    sqlx::query("UPDATE provisioning_settings SET time_zone = 'Europe/Oslo' WHERE id = 1")
        .execute(&app.db)
        .await
        .unwrap();
    let zone = crate::display_time::Zone::from_setting("Europe/Oslo");
    let (id, token) = app.enrolled_device("Telefon 1").await;
    let skole = add_rule(&app, None, "Skole", &soon(&zone)).await;
    let today = zone.today(chrono::Utc::now()).to_string();
    let time = device_page(id, Section::Time);
    for (reason, used, budget) in [("NONE", 0, None), ("SCREEN_TIME", 90, Some(90))] {
        report(
            &app,
            &token,
            json!({"day": today, "used_minutes": used, "budget_minutes": budget, "extra_minutes": 0,
                "active_rule_id": null, "active_rule_name": null, "calls_blocked": false,
                "lock_reason": reason, "lifts_active": [], "zone": "Europe/Oslo"}),
        )
        .await;
        let html = app.get_page(&time, &cookie).await.text();
        let now_group = section(&html, "now");
        assert!(now_group.contains(">Locked by a rule<"), "{now_group}");
        assert!(
            now_group.contains("<span class=\"row-value\">No</span>"),
            "{reason}: {now_group}"
        );
        assert!(
            now_group.contains("data-next>Next: Skole "),
            "{reason}: {now_group}"
        );
    }
    // Turned on now from Quick Actions, before the phone reports it: the tile's words, no Next (code QA L3).
    let res = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/rules-now"),
            Some(&cookie),
            &[
                ("mode", "on"),
                ("rule", &skole.to_string()),
                ("on_len", "day"),
                ("til", ""),
            ],
        )
        .await;
    assert!(res.status.is_redirection());
    let html = app.get_page(&time, &cookie).await.text();
    let now_group = section(&html, "now");
    assert!(now_group.contains(">Skole on until "), "{now_group}");
    assert!(now_group.contains(" · waiting<"), "{now_group}");
    assert!(!now_group.contains("data-next"), "{now_group}");
    // The used-up limit is Screen Time's.
    let screen = app
        .get_page(&device_page(id, Section::ScreenTime), &cookie)
        .await
        .text();
    assert!(section(&screen, "today").contains(">Used up<"), "{screen}");
}

/// Design 163 D5: the phone page's two Settings rows - Lock Times says tonight's bedtime, Screen Time D3's one number
/// (what is left with a limit, what is used without one), "Needs attention" on the side whose page shows the
/// warning; no week card on the phone page.
#[tokio::test]
async fn the_phone_page_rows_say_bedtime_and_screen_time() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    sqlx::query("UPDATE provisioning_settings SET time_zone = 'Europe/Oslo' WHERE id = 1")
        .execute(&app.db)
        .await
        .unwrap();
    let zone = crate::display_time::Zone::from_setting("Europe/Oslo");
    let today = zone.today(chrono::Utc::now()).to_string();
    let (id, token) = app.enrolled_device("Telefon 1").await;
    let summary = device_page(id, Section::Summary);
    let html = app.get_page(&summary, &cookie).await.text();
    assert!(!html.contains("id=\"screen-week\""), "the card moved");
    assert!(!html.contains("screen-week.js"));
    assert!(settings_row(&html, "time").contains(">None<"));
    let screen_row = settings_row(&html, "screen-time");
    assert!(html.contains(&format!(
        "href=\"/devices/{id}/screen-time\" data-row=\"screen-time\""
    )));
    assert!(screen_row.contains(">Screen Time<"), "{screen_row}");
    assert!(
        !screen_row.contains("row-value"),
        "no count today: {screen_row}"
    );

    // Every night 21:00: tonight's bedtime, whatever the day.
    sqlx::query(
        "INSERT INTO time_rules (device_id, name, kind, calls_allowed, days_json, bedtime) \
         VALUES (?, 'Bedtime', 'bedtime', 1, ?, 1)",
    )
    .bind(id)
    .bind(serde_json::Value::Array(vec![json!({"start": 1260, "end": 420}); 7]).to_string())
    .execute(&app.db)
    .await
    .unwrap();
    let state = |used: i64, budget: Option<i64>, storage_full: bool| {
        json!({"day": today, "used_minutes": used, "budget_minutes": budget, "extra_minutes": 0,
            "active_rule_id": null, "active_rule_name": null, "calls_blocked": false, "lock_reason": "NONE",
            "lifts_active": [], "zone": "Europe/Oslo", "storage_full": storage_full})
    };
    for (used, budget, value) in [
        (35, Some(90), ">55\u{a0}min left today<"),
        (90, Some(90), ">Used up today<"),
        (40, None, ">40\u{a0}min today<"),
    ] {
        report(&app, &token, state(used, budget, false)).await;
        let html = app.get_page(&summary, &cookie).await.text();
        assert!(settings_row(&html, "time").contains(">Bedtime 21:00<"));
        let row = settings_row(&html, "screen-time");
        assert!(row.contains(value), "{value}: {row}");
        assert!(!row.contains("row-value-action"), "{row}");
    }
    // Storage full is Screen Time's warning: its row says so in orange, Lock Times' doesn't.
    report(&app, &token, state(40, None, true)).await;
    let html = app.get_page(&summary, &cookie).await.text();
    let row = settings_row(&html, "screen-time");
    assert!(
        row.contains("row-value row-value-action\">Needs attention<"),
        "{row}"
    );
    assert!(settings_row(&html, "time").contains(">Bedtime 21:00<"));
}

/// The editor's Save stays in reach (on the band, which stays in place - design 84) and a save's
/// flash shows in the form's first box, which sticks under it, so it is in view wherever the page
/// returns (qa-31-s9-code L1); a phone's own rule saved while the phone follows everyone's says it
/// isn't in force yet (N2).
#[tokio::test]
async fn the_editor_bar_holds_save_and_its_flash() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    let css = std::fs::read_to_string("static/style.css").unwrap();
    let rule_css = &css[css.find("\n.editor-flash {").expect("the flash's rule")..];
    assert!(rule_css[..rule_css.find('}').unwrap()].contains("position: sticky"));
    let global = add_rule(&app, None, "Skole", SCHOOL_DAYS).await;
    let html = app
        .get_page(&format!("/schedules/rules/{global}?saved=1"), &cookie)
        .await
        .text();
    assert!(bar(&html).contains("data-save=\"rule\""));
    assert!(!bar(&html).contains("data-flash="), "the band");
    let top = flash_box(&html);
    assert!(top.contains("data-flash=\"rule\""));
    assert!(top.contains("The phones get it within seconds when online."));
    assert_eq!(
        html.matches("data-flash=").count(),
        1,
        "the flash only in its box"
    );
    let own = add_rule(&app, Some(id), "Leggetid", SCHOOL_DAYS).await;
    let html = app
        .get_page(&format!("/schedules/rules/{own}?saved=1"), &cookie)
        .await
        .text();
    // A phone's own rule applies at once (migration 0115) ...
    assert!(flash_box(&html).contains("Saved. The phones get it within seconds when online."));
    assert!(html.contains(&format!("href=\"/devices/{id}/time\"")));
    // ... unless it is switched off for the phone.
    sqlx::query("INSERT INTO device_rule_off (device_id, rule_id) VALUES (?, ?)")
        .bind(id)
        .bind(own)
        .execute(&app.db)
        .await
        .unwrap();
    let html = app
        .get_page(&format!("/schedules/rules/{own}?saved=added"), &cookie)
        .await
        .text();
    assert!(flash_box(&html).contains("Rule added. Switched off for Anna, so not in use there."));
}

/// An unreadable stored rule names what didn't read - it shows empty and a save writes it as
/// shown - also on a refused save of it (qa-31-s9-code L3); the device page's Time row says
/// "Needs attention" while a rule in force doesn't read (N5).
#[tokio::test]
async fn an_unreadable_rule_says_what_will_be_reset() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    let rule: i64 = sqlx::query_scalar(
        "INSERT INTO time_rules (name, kind, calls_allowed, exempt_apps_json, days_json) \
         VALUES ('Skole', 'school', 0, 'nope', '[1,2]') RETURNING id",
    )
    .fetch_one(&app.db)
    .await
    .unwrap();
    let html = app
        .get_page(&format!("/schedules/rules/{rule}"), &cookie)
        .await
        .text();
    assert!(html.contains("data-warning=\"rule-corrupt\""));
    assert!(
        html.contains("Its days and apps couldn&#39;t be read"),
        "{html}"
    );
    let res = app
        .request_form(
            Method::POST,
            &format!("/schedules/rules/{rule}"),
            Some(&cookie),
            &[("scope", ""), ("name", ""), ("kind", "school")],
        )
        .await;
    assert_eq!(res.status, StatusCode::BAD_REQUEST);
    assert!(
        res.text()
            .contains("Its days and apps couldn&#39;t be read")
    );
    let summary = app
        .get_page(&device_page(id, Section::Summary), &cookie)
        .await
        .text();
    let row = &summary[summary.find("data-row=\"time\"").unwrap()..];
    assert!(row[..row.find("</a>").unwrap()].contains(">Needs attention<"));
    // Saved again, it reads; the warning and the row's alarm go.
    let res = app
        .request_form(
            Method::POST,
            &format!("/schedules/rules/{rule}"),
            Some(&cookie),
            &[("scope", ""), ("name", "Skole"), ("kind", "school")],
        )
        .await;
    assert_redirect(
        &res,
        &format!("/schedules/rules/{rule}?saved=1"),
        Some("rule"),
    );
    let html = app
        .get_page(&format!("/schedules/rules/{rule}"), &cookie)
        .await
        .text();
    assert!(!html.contains("data-warning=\"rule-corrupt\""));
    let summary = app
        .get_page(&device_page(id, Section::Summary), &cookie)
        .await
        .text();
    let row = &summary[summary.find("data-row=\"time\"").unwrap()..];
    assert!(row[..row.find("</a>").unwrap()].contains(">1 rule<"));
}

/// The Time row says "Couldn't read" when the rules can't be read - the summary's only sign of it
/// (qa-31-s9-code L4).
#[tokio::test]
async fn the_time_row_says_when_the_rules_cant_be_read() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    sqlx::query("ALTER TABLE time_rules RENAME TO gone")
        .execute(&app.db)
        .await
        .unwrap();
    let res = app
        .get_page(&device_page(id, Section::Summary), &cookie)
        .await;
    assert_eq!(res.status, StatusCode::OK);
    let html = res.text();
    let row = &html[html.find("data-row=\"time\"").unwrap()..];
    assert!(
        row[..row.find("</a>").unwrap()].contains(">Couldn&#39;t read<"),
        "{row}"
    );
}

/// Design 66 §3.3: the rule editor never handles a phone's bedtime row. Its old link goes to the
/// Bedtime page (303), a save or delete through the editor is a 404 with nothing written, and
/// neither list of rules shows it.
#[tokio::test]
async fn the_bedtime_row_is_never_a_day_rule() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    sqlx::query("UPDATE device_policy SET custom_schedule_enabled = 1 WHERE device_id = ?")
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    let bedtime: i64 = sqlx::query_scalar(
        "INSERT INTO time_rules (device_id, name, kind, calls_allowed, days_json, bedtime) \
         VALUES (?, 'Bedtime', 'bedtime', 1, ?, 1) RETURNING id",
    )
    .bind(id)
    .bind(r#"[{"start":1260,"end":420},{"start":1260,"end":420},{"start":1260,"end":420},{"start":1260,"end":420},{"start":1350,"end":540},{"start":1350,"end":540},{"start":1260,"end":420}]"#)
    .fetch_one(&app.db)
    .await
    .unwrap();
    let stored = || async {
        sqlx::query_as::<_, (String, String)>("SELECT name, days_json FROM time_rules WHERE id = ?")
            .bind(bedtime)
            .fetch_one(&app.db)
            .await
            .unwrap()
    };
    let before = stored().await;

    let res = app
        .get_page(&format!("/schedules/rules/{bedtime}"), &cookie)
        .await;
    assert_eq!(res.status, StatusCode::SEE_OTHER);
    assert_eq!(
        res.location(),
        Some(format!("/devices/{id}/bedtime").as_str())
    );
    let scope = id.to_string();
    for (path, fields) in [
        (
            format!("/schedules/rules/{bedtime}"),
            vec![
                ("scope", scope.as_str()),
                ("name", "Dag"),
                ("kind", "custom"),
                ("d0_start", "08:00"),
                ("d0_end", "09:00"),
            ],
        ),
        (
            format!("/schedules/rules/{bedtime}/delete"),
            vec![("scope", scope.as_str())],
        ),
    ] {
        let res = app
            .request_form(Method::POST, &path, Some(&cookie), &fields)
            .await;
        assert_eq!(res.status, StatusCode::NOT_FOUND, "{path}");
    }
    assert_eq!(stored().await, before);
    for page in ["/schedules".to_string(), device_page(id, Section::Time)] {
        let html = app.get_page(&page, &cookie).await.text();
        assert!(
            !html.contains(&format!("href=\"/schedules/rules/{bedtime}\"")),
            "{page} lists the bedtime as a rule"
        );
    }
}

/// A bedtime row's stored days and calls, and how many the phone has.
async fn bedtime_of(app: &TestApp, id: i64) -> (i64, Option<(String, bool, String)>) {
    let rows: Vec<(String, bool, String)> = sqlx::query_as(
        "SELECT days_json, calls_allowed, exempt_apps_json FROM time_rules \
         WHERE device_id = ? AND bedtime = 1",
    )
    .bind(id)
    .fetch_all(&app.db)
    .await
    .unwrap();
    (rows.len() as i64, rows.into_iter().next())
}

const BEDTIME_FORM: &[(&str, &str)] = &[
    ("n0_start", "21:00"),
    ("n0_end", "07:00"),
    ("n1_start", "22:30"),
    ("n1_end", "09:00"),
    ("exempt_apps", "me.vibb.music"),
];

/// Design 66 §2: the Bedtime page. A phone without one opens with both rows at 21:00-07:00, calls
/// on and Add, nothing stored; Add and Save are one upsert back to the form (`#bedtime`, the
/// flash in the form's first box); a refusal renders the page (400) as typed with the reason under
/// its row and in that box; Remove lands on Device › Time's Bedtime group. Each is posted from the
/// rendered form and its landing checked (`assert_lands`); Device › Time and Settings › Time
/// Rules say the bedtime.
#[tokio::test]
async fn the_bedtime_page_adds_saves_refuses_and_removes_in_place() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let page = format!("/devices/{id}/bedtime");

    let html = app.get_page(&page, &cookie).await.text();
    assert_eq!(nav_current(&html), "devices");
    assert!(html.contains(&format!(
        "<a class=\"nav-back\" href=\"/devices/{id}/time\">"
    )));
    assert!(html.contains("data-save=\"bedtime\">Add</button>"));
    assert_eq!(html.matches("value=\"21:00\"").count(), 2);
    assert_eq!(html.matches("value=\"07:00\"").count(), 2);
    assert_eq!(input_checked(&html, "calls_allowed", "on"), Some(true));
    assert!(!html.contains("Remove Bedtime"), "nothing to remove yet");
    assert_eq!(
        bedtime_of(&app, id).await.0,
        0,
        "nothing stored by opening it"
    );
    let device_time = app
        .get_page(&device_page(id, Section::Time), &cookie)
        .await
        .text();
    assert!(section(&device_time, "bedtime").contains("Not set"));
    assert!(
        section(&app.get_page("/schedules", &cookie).await.text(), "phones").contains("No bedtime")
    );

    // Add, from the rendered form.
    let found = forms(&html);
    assert_eq!(found.len(), 1, "the one form, no Remove yet");
    assert_eq!(found[0].0, format!("{page}#bedtime"));
    assert!(encloses(&html, "bedtime", found[0].1));
    let mut nudges = app.state.command_notify.subscribe();
    let res = app
        .request_form(Method::POST, &page, Some(&cookie), BEDTIME_FORM)
        .await;
    assert_redirect(&res, &format!("{page}?saved=1"), Some("bedtime"));
    app.assert_lands(&res, &cookie).await;
    assert_eq!(nudges.try_recv().ok(), Some(id));
    let (count, row) = bedtime_of(&app, id).await;
    assert_eq!(count, 1);
    let (days, calls, apps) = row.unwrap();
    let school = json!({"start": 1260, "end": 420});
    let free = json!({"start": 1350, "end": 540});
    assert_eq!(
        serde_json::from_str::<serde_json::Value>(&days).unwrap(),
        json!([school, school, school, school, free, free, school])
    );
    assert!(!calls, "the switch was off in the post");
    assert_eq!(apps, "[\"me.vibb.music\"]");
    let html = app
        .get_page(&format!("{page}?saved=1"), &cookie)
        .await
        .text();
    assert!(
        html.contains("data-flash=\"bedtime\">Saved.</p>"),
        "design 113: no delivery sentence"
    );
    assert!(html.contains("Remove Bedtime"));
    assert!(html.contains("value=\"22:30\""));
    let summary = "Sun-Thu 21:00-07:00 · Fri-Sat 22:30-09:00";
    let device_time = app
        .get_page(&device_page(id, Section::Time), &cookie)
        .await
        .text();
    assert!(
        section(&device_time, "bedtime").contains(summary),
        "{device_time}"
    );
    let phones = app.get_page("/schedules", &cookie).await.text();
    assert!(section(&phones, "phones").contains(&format!("Bedtime {summary}")));
    // The phone gets it, and the summary's Pause a rule… offers it.
    let rules = app
        .request(Method::GET, "/api/devices/policy", Some(&token), None)
        .await
        .json()["time_policy"]["rules"]
        .clone();
    assert_eq!(rules[0]["kind"], "bedtime");
    let summary_page = app
        .get_page(&device_page(id, Section::Summary), &cookie)
        .await
        .text();
    assert!(section(&summary_page, "quick").contains(">Bedtime</option>"));

    // A save is the same upsert: still one row.
    let res = app
        .request_form(
            Method::POST,
            &page,
            Some(&cookie),
            &[
                ("n0_start", "20:30"),
                ("n0_end", "06:45"),
                ("calls_allowed", "on"),
            ],
        )
        .await;
    assert_redirect(&res, &format!("{page}?saved=1"), Some("bedtime"));
    let (count, row) = bedtime_of(&app, id).await;
    assert_eq!(count, 1);
    let (days, calls, _) = row.unwrap();
    assert!(calls);
    assert_eq!(
        serde_json::from_str::<serde_json::Value>(&days).unwrap()[4],
        serde_json::Value::Null,
        "an empty row is no bedtime those nights"
    );

    // A refusal: the page again as typed, the reason under its row and in the flash box.
    let res = app
        .request_form(
            Method::POST,
            &page,
            Some(&cookie),
            &[
                ("n0_start", "20:30"),
                ("n0_end", "06:45"),
                ("n1_start", "08:00"),
                ("n1_end", "09:00"),
            ],
        )
        .await;
    assert_eq!(res.status, StatusCode::BAD_REQUEST);
    let html = res.text();
    let why = "Fri\u{2011}Sat nights: bedtime starts after noon and ends before noon.";
    assert!(html.contains(&format!("data-flash=\"refused\">Not saved. {why}")));
    assert!(html.contains(&format!("data-flash=\"nights-1\">{why}")));
    assert!(html.contains("name=\"n1_start\" value=\"08:00\" aria-label=\"Fri\u{2011}Sat nights from\" aria-invalid=\"true\" aria-describedby=\"n1-error\" autofocus"));
    assert!(html.contains("value=\"20:30\""));
    assert_eq!(
        bedtime_of(&app, id).await.1.unwrap().0,
        days,
        "nothing written"
    );

    // Remove, from the rendered confirm: Device › Time's Bedtime group with its flash.
    let html = app.get_page(&page, &cookie).await.text();
    let remove = forms(&html)
        .into_iter()
        .find(|(action, _, _)| action.ends_with("/remove"))
        .expect("Remove Bedtime…");
    assert_eq!(remove.0, format!("{page}/remove"));
    let res = app
        .request_form(Method::POST, &remove.0, Some(&cookie), &[])
        .await;
    assert_redirect(
        &res,
        &format!("/devices/{id}/time?notice=bedtime_removed"),
        Some("bedtime"),
    );
    app.assert_lands(&res, &cookie).await;
    assert_eq!(bedtime_of(&app, id).await.0, 0);
    let device_time = app
        .get_page(
            &format!("/devices/{id}/time?notice=bedtime_removed"),
            &cookie,
        )
        .await
        .text();
    assert!(section(&device_time, "bedtime").contains("data-flash=\"bedtime\">Bedtime removed."));
    // Again (another tab): the same landing, nothing to log.
    let res = app
        .request_form(Method::POST, &remove.0, Some(&cookie), &[])
        .await;
    assert!(res.status.is_redirection());
    let logged: Vec<String> = sqlx::query_scalar(
        "SELECT event_type FROM security_events WHERE event_type LIKE 'bedtime_%' ORDER BY id",
    )
    .fetch_all(&app.db)
    .await
    .unwrap();
    assert_eq!(
        logged,
        ["bedtime_saved", "bedtime_saved", "bedtime_removed"]
    );

    // An unknown phone is a 404 on every route.
    for (method, path) in [
        (Method::GET, "/devices/999/bedtime"),
        (Method::POST, "/devices/999/bedtime"),
        (Method::POST, "/devices/999/bedtime/remove"),
    ] {
        let res = if method == Method::GET {
            app.get_page(path, &cookie).await
        } else {
            app.request_form(method, path, Some(&cookie), BEDTIME_FORM)
                .await
        };
        assert_eq!(res.status, StatusCode::NOT_FOUND, "{path}");
    }
}

/// A stored bedtime that doesn't read (days that aren't two rows of nights, a restored or
/// hand-edited row) says "Can't be read" on both lists; its page opens with the rows empty and a
/// warning, and a save rewrites all seven days.
#[tokio::test]
async fn a_bedtime_that_cant_be_read() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    sqlx::query(
        "INSERT INTO time_rules (device_id, name, kind, calls_allowed, days_json, bedtime) \
         VALUES (?, 'Bedtime', 'bedtime', 1, ?, 1)",
    )
    .bind(id)
    .bind(r#"[{"start":1260,"end":420},null,null,null,null,null,null]"#)
    .execute(&app.db)
    .await
    .unwrap();
    let device_time = app
        .get_page(&device_page(id, Section::Time), &cookie)
        .await
        .text();
    assert!(section(&device_time, "bedtime").contains("text-alarm\">Can&#39;t be read"));
    let phones = app.get_page("/schedules", &cookie).await.text();
    assert!(
        section(&phones, "phones").contains("text-alarm\" data-bedtime>Bedtime can&#39;t be read")
    );
    let page = format!("/devices/{id}/bedtime");
    let html = app.get_page(&page, &cookie).await.text();
    assert!(html.contains("data-warning=\"bedtime-corrupt\""));
    // Design 113: what couldn't be read in view, how to fix it behind the ⓘ.
    assert!(
        html.contains(
            "<div class=\"attention-sub\">Its nights couldn&#39;t be read <details class=\"info\">"
        ),
        "{html}"
    );
    let warning = &html[html.find("data-warning=\"bedtime-corrupt\"").unwrap()..];
    let panel = &warning[warning.find("<div class=\"info-panel\">").expect("the ⓘ")..];
    assert!(
        panel.starts_with(
            "<div class=\"info-panel\"><p>They show empty here and are saved as you see them"
        ),
        "{panel}"
    );
    assert!(!html.contains("value=\"21:00\""), "the rows open empty");
    let res = app
        .request_form(Method::POST, &page, Some(&cookie), BEDTIME_FORM)
        .await;
    assert_redirect(&res, &format!("{page}?saved=1"), Some("bedtime"));
    let days: String =
        sqlx::query_scalar("SELECT days_json FROM time_rules WHERE device_id = ? AND bedtime = 1")
            .bind(id)
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert_eq!(
        crate::time_rules::Nights::from_days(&crate::time_rules::parse_days(&days).unwrap())
            .unwrap()
            .free,
        Some(crate::time_rules::DayWindow {
            start: 1350,
            end: 540
        })
    );
}

/// Two saves of a new bedtime at once (two tabs) end in one row, never a 500: the save is one
/// upsert on the partial unique index.
#[tokio::test]
async fn two_saves_of_a_new_bedtime_make_one_row() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("Anna").await;
    let page = format!("/devices/{id}/bedtime");
    let (a, b) = tokio::join!(
        app.request_form(Method::POST, &page, Some(&cookie), BEDTIME_FORM),
        app.request_form(Method::POST, &page, Some(&cookie), BEDTIME_FORM),
    );
    for res in [a, b] {
        assert_redirect(&res, &format!("{page}?saved=1"), Some("bedtime"));
    }
    assert_eq!(bedtime_of(&app, id).await.0, 1);
}

/// PLAN "Kalender usable during a time rule" (2026-11-02): the Exceptions offer the Vibb calendar
/// first (Kalender on the phone, its own `calendar_allowed`, never a package) and only the apps the
/// phones in scope allow - a phone's own rule and its bedtime that phone's allowlist, everyone's
/// rules the apps allowed on at least one phone. A ticked app outside stays in view with its note
/// (nothing stored is dropped by the page). A save stores the calendar, the phone gets it, the row's
/// value names it; with Kalender off on every phone the row shows only on a rule that has it.
#[tokio::test]
async fn the_exceptions_offer_the_vibb_calendar_and_the_allowed_apps() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (anna, anna_token) = app.enrolled_device("Anna").await;
    let (emil, emil_token) = app.enrolled_device("Emil").await;
    for (id, token, apps, allowed) in [
        (
            anna,
            &anna_token,
            json!([{"package_name": "com.android.chrome", "label": "Chrome"},
                   {"package_name": "org.fossify.clock", "label": "Klokke"}]),
            r#"["org.fossify.clock"]"#,
        ),
        (
            emil,
            &emil_token,
            json!([{"package_name": "org.fossify.clock", "label": "Klokke"},
                   {"package_name": "com.example.game", "label": "Spill"}]),
            r#"["org.fossify.clock","com.example.game"]"#,
        ),
    ] {
        let res = app
            .request(
                Method::POST,
                "/api/devices/status",
                Some(token),
                Some(json!({"lock_reason": "NONE", "kiosk_engaged": true, "installed_apps": apps})),
            )
            .await;
        assert_eq!(res.status, StatusCode::NO_CONTENT);
        sqlx::query("UPDATE device_policy SET allowlist_json = ? WHERE device_id = ?")
            .bind(allowed)
            .bind(id)
            .execute(&app.db)
            .await
            .unwrap();
    }
    let offered = |html: &str| -> Vec<String> {
        tags(section(html, "exceptions"), "input")
            .into_iter()
            .filter(|t| t.attr("name") == Some("exempt_apps"))
            .map(|t| t.attr("value").unwrap().to_string())
            .collect()
    };

    // Anna's own rule: her allowed app alone, the calendar row first, off.
    let html = app
        .get_page(&format!("/schedules/rules/new?device={anna}"), &cookie)
        .await
        .text();
    let exceptions = section(&html, "exceptions");
    assert_eq!(offered(&html), ["org.fossify.clock"]);
    assert_eq!(
        input_checked(exceptions, "calendar_allowed", "on"),
        Some(false)
    );
    assert!(
        exceptions.find("name=\"calendar_allowed\"").unwrap()
            < exceptions.find("name=\"exempt_apps\"").unwrap()
    );
    assert!(
        exceptions.contains(">Vibb calendar</span>"),
        "no sub-line (design 113)"
    );
    assert!(exceptions.contains("data-value=\"apps\">None<"));
    let panel = &exceptions[exceptions
        .find("<div class=\"group-footer\">")
        .expect("the footer ⓘ")..];
    assert!(panel.contains("<div class=\"info-panel\">"), "{panel}");
    assert!(panel.contains("Only apps the phone allows under Apps are listed."));
    // Everyone's: the apps allowed on at least one phone; Chrome is allowed on none.
    let html = app.get_page("/schedules/rules/new", &cookie).await.text();
    assert_eq!(offered(&html), ["org.fossify.clock", "com.example.game"]);
    assert!(
        section(&html, "exceptions")
            .contains("Only apps allowed on at least one phone are listed.")
    );
    // In Norwegian the row is Vibb-kalender.
    let html = app
        .get_page(
            &format!("/schedules/rules/new?device={anna}&lang=nb"),
            &cookie,
        )
        .await
        .text();
    assert!(section(&html, "exceptions").contains(">Vibb-kalender</span>"));

    // A save with the calendar and Chrome (posted by hand: not offered): stored, served, and Chrome
    // stays ticked with its note.
    let res = app
        .request_form(
            Method::POST,
            "/schedules/rules",
            Some(&cookie),
            &[
                ("scope", &anna.to_string()),
                ("name", "Kveld"),
                ("kind", "custom"),
                ("calendar_allowed", "on"),
                ("exempt_apps", "com.android.chrome"),
                ("d0_start", "18:00"),
                ("d0_end", "20:00"),
            ],
        )
        .await;
    assert_eq!(res.status, StatusCode::SEE_OTHER, "{}", res.text());
    let (rule, calendar): (i64, bool) =
        sqlx::query_as("SELECT id, calendar_allowed FROM time_rules WHERE name = 'Kveld'")
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert!(calendar);
    let rules = app.policy(&anna_token).await["time_policy"]["rules"].clone();
    assert_eq!(rules[0]["calendar_allowed"], json!(true), "{rules}");
    let html = app
        .get_page(&format!("/schedules/rules/{rule}"), &cookie)
        .await
        .text();
    let exceptions = section(&html, "exceptions");
    assert!(
        exceptions.contains("data-value=\"apps\">Vibb calendar, Chrome<"),
        "{exceptions}"
    );
    assert_eq!(
        input_checked(exceptions, "calendar_allowed", "on"),
        Some(true)
    );
    assert_eq!(
        input_checked(exceptions, "exempt_apps", "com.android.chrome"),
        Some(true)
    );
    assert!(exceptions.contains(
        "Chrome<span class=\"row-sub\" data-note=\"exception\">Not allowed on the phone</span>"
    ));
    // A save without the switch turns it off (every save writes it, H1).
    let res = app
        .request_form(
            Method::POST,
            &format!("/schedules/rules/{rule}"),
            Some(&cookie),
            &[
                ("scope", &anna.to_string()),
                ("name", "Kveld"),
                ("kind", "custom"),
                ("d0_start", "18:00"),
                ("d0_end", "20:00"),
            ],
        )
        .await;
    assert_redirect(
        &res,
        &format!("/schedules/rules/{rule}?saved=1"),
        Some("rule"),
    );
    let calendar: bool = sqlx::query_scalar("SELECT calendar_allowed FROM time_rules WHERE id = ?")
        .bind(rule)
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert!(!calendar);
    sqlx::query("UPDATE time_rules SET calendar_allowed = 1 WHERE id = ?")
        .bind(rule)
        .execute(&app.db)
        .await
        .unwrap();

    // Kalender off on Home for both phones: no row on a new rule, the row kept on one that has it.
    sqlx::query("UPDATE device_policy SET calendar_on_home = 0")
        .execute(&app.db)
        .await
        .unwrap();
    let html = app.get_page("/schedules/rules/new", &cookie).await.text();
    assert_eq!(input_checked(&html, "calendar_allowed", "on"), None);
    let html = app
        .get_page(&format!("/schedules/rules/{rule}"), &cookie)
        .await
        .text();
    assert_eq!(input_checked(&html, "calendar_allowed", "on"), Some(true));
    sqlx::query("UPDATE device_policy SET calendar_on_home = 1 WHERE device_id = ?")
        .bind(emil)
        .execute(&app.db)
        .await
        .unwrap();
    let html = app.get_page("/schedules/rules/new", &cookie).await.text();
    assert_eq!(
        input_checked(&html, "calendar_allowed", "on"),
        Some(false),
        "on for one phone"
    );

    // Emil's bedtime: the same row and his own allowlist, saved with the bedtime and served.
    let page = format!("/devices/{emil}/bedtime");
    let html = app.get_page(&page, &cookie).await.text();
    assert_eq!(offered(&html), ["org.fossify.clock", "com.example.game"]);
    assert_eq!(input_checked(&html, "calendar_allowed", "on"), Some(false));
    let res = app
        .request_form(
            Method::POST,
            &page,
            Some(&cookie),
            &[
                ("n0_start", "21:00"),
                ("n0_end", "07:00"),
                ("calendar_allowed", "on"),
            ],
        )
        .await;
    assert_redirect(&res, &format!("{page}?saved=1"), Some("bedtime"));
    let rules = app.policy(&emil_token).await["time_policy"]["rules"].clone();
    let bedtime = rules.as_array().unwrap().last().unwrap().clone();
    assert_eq!(bedtime["kind"], "bedtime");
    assert_eq!(bedtime["calendar_allowed"], json!(true));
    let html = app.get_page(&page, &cookie).await.text();
    assert!(section(&html, "exceptions").contains("data-value=\"apps\">Vibb calendar<"));
}

/// Migration 0121 (PLAN "an alarm ringing during school mode", the user 2026-11-02): a "Silent"
/// switch per rule and on Bedtime. The editor's Type presets it (a new rule is school: on), a save
/// writes it (absent = off, H1), the phone gets `silent`, the lists say "· silent"; a new bedtime
/// opens with it on, a save without it turns it off. Norwegian words on the nb page.
#[tokio::test]
async fn the_silent_switch_saves_serves_and_shows() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (anna, anna_token) = app.enrolled_device("Anna").await;

    // A new rule: school, Silent on, inside the rule's one form; what it does behind the ⓘ row right after the
    // switch's label (design 113, QA M8: never inside it).
    let html = app.get_page("/schedules/rules/new", &cookie).await.text();
    assert_eq!(input_checked(&html, "silent", "on"), Some(true));
    assert_eq!(
        form_action_of(&html, "silent"),
        Some("/schedules/rules#rule")
    );
    let silent_info = |html: &str| -> String {
        let row = &html[html.find("data-row=\"silent\"").unwrap()..];
        let label = &row[..row.find("</label>").unwrap()];
        assert!(
            label.contains(">Silent<") || label.contains(">Stille<"),
            "{label}"
        );
        assert!(
            !label.contains("row-sub") && !label.contains("<details"),
            "{label}"
        );
        let after = row[row.find("</label>").unwrap() + "</label>".len()..].trim_start();
        assert!(
            after.starts_with("<details class=\"info cell\">"),
            "{after}"
        );
        after[..after.find("</details>").unwrap()].to_string()
    };
    assert!(silent_info(&html).contains(
        "<p>No sounds, notifications, music or alarms while the rule is on. Calls the rule allows still ring.</p>"
    ));
    let nb = app
        .get_page("/schedules/rules/new?lang=nb", &cookie)
        .await
        .text();
    assert!(silent_info(&nb).contains("<p>Ingen lyder, varsler, musikk"));

    // Saved silent: stored, served, "· silent" in the lists.
    let days = |name: &'static str| -> Vec<(&'static str, String)> {
        vec![
            ("scope", String::new()),
            ("name", name.to_string()),
            ("kind", "school".to_string()),
            ("d0_start", "08:00".to_string()),
            ("d0_end", "14:00".to_string()),
        ]
    };
    let mut fields = days("Skole");
    fields.push(("silent", "on".to_string()));
    let pairs: Vec<(&str, &str)> = fields.iter().map(|(k, v)| (*k, v.as_str())).collect();
    let res = app
        .request_form(Method::POST, "/schedules/rules", Some(&cookie), &pairs)
        .await;
    assert_eq!(res.status, StatusCode::SEE_OTHER, "{}", res.text());
    let (rule, silent): (i64, bool) =
        sqlx::query_as("SELECT id, silent FROM time_rules WHERE name = 'Skole'")
            .fetch_one(&app.db)
            .await
            .unwrap();
    assert!(silent);
    let rules = app.policy(&anna_token).await["time_policy"]["rules"].clone();
    assert_eq!(rules[0]["silent"], json!(true), "{rules}");
    let list = app.get_page("/schedules", &cookie).await.text();
    assert!(list.contains("· calls off · silent<"), "{list}");
    let nb = app.get_page("/schedules?lang=nb", &cookie).await.text();
    assert!(nb.contains("· anrop av · stille<"), "{nb}");
    let time = app
        .get_page(&format!("/devices/{anna}/time"), &cookie)
        .await
        .text();
    assert!(time.contains("· calls off · silent<"));
    let html = app
        .get_page(&format!("/schedules/rules/{rule}"), &cookie)
        .await
        .text();
    assert_eq!(input_checked(&html, "silent", "on"), Some(true));

    // A save without it turns it off: not served silent, no tag.
    let fields = days("Skole");
    let pairs: Vec<(&str, &str)> = fields.iter().map(|(k, v)| (*k, v.as_str())).collect();
    let res = app
        .request_form(
            Method::POST,
            &format!("/schedules/rules/{rule}"),
            Some(&cookie),
            &pairs,
        )
        .await;
    assert_redirect(
        &res,
        &format!("/schedules/rules/{rule}?saved=1"),
        Some("rule"),
    );
    let rules = app.policy(&anna_token).await["time_policy"]["rules"].clone();
    assert_eq!(rules[0]["silent"], json!(false), "{rules}");
    let list = app.get_page("/schedules", &cookie).await.text();
    assert!(list.contains("· calls off<"), "{list}");
    assert!(!list.contains("silent<"));

    // A refused save keeps the switch as typed.
    let res = app
        .request_form(
            Method::POST,
            &format!("/schedules/rules/{rule}"),
            Some(&cookie),
            &[
                ("scope", ""),
                ("name", ""),
                ("kind", "custom"),
                ("silent", "on"),
            ],
        )
        .await;
    assert_eq!(res.status, StatusCode::BAD_REQUEST);
    assert_eq!(input_checked(&res.text(), "silent", "on"), Some(true));

    // A bedtime-kind day rule kept from before design 66 (a bedtime on the phone) gets the bedtime words.
    sqlx::query("UPDATE time_rules SET kind = 'bedtime' WHERE id = ?")
        .bind(rule)
        .execute(&app.db)
        .await
        .unwrap();
    let html = app
        .get_page(&format!("/schedules/rules/{rule}"), &cookie)
        .await
        .text();
    assert!(
        silent_info(&html)
            .contains("<p>No sounds or notifications during bedtime. Alarms still ring")
    );

    // Bedtime: a new one opens silent (alarms still ring, the group's ⓘ says so); a save keeps what is sent.
    let page = format!("/devices/{anna}/bedtime");
    let html = app.get_page(&page, &cookie).await.text();
    assert_eq!(input_checked(&html, "silent", "on"), Some(true));
    assert_eq!(
        form_action_of(&html, "silent"),
        Some(format!("{page}#bedtime").as_str())
    );
    assert!(html.contains("Alarms still ring"));
    let res = app
        .request_form(
            Method::POST,
            &page,
            Some(&cookie),
            &[("n0_start", "21:00"), ("n0_end", "07:00"), ("silent", "on")],
        )
        .await;
    assert_redirect(&res, &format!("{page}?saved=1"), Some("bedtime"));
    let rules = app.policy(&anna_token).await["time_policy"]["rules"].clone();
    let bedtime = rules.as_array().unwrap().last().unwrap().clone();
    assert_eq!(bedtime["kind"], "bedtime");
    assert_eq!(bedtime["silent"], json!(true));
    let time = app
        .get_page(&format!("/devices/{anna}/time"), &cookie)
        .await
        .text();
    assert!(
        time.contains("Sun-Thu nights 21:00-07:00 · silent<"),
        "{time}"
    );
    let res = app
        .request_form(
            Method::POST,
            &page,
            Some(&cookie),
            &[("n0_start", "21:00"), ("n0_end", "07:00")],
        )
        .await;
    assert_redirect(&res, &format!("{page}?saved=1"), Some("bedtime"));
    let rules = app.policy(&anna_token).await["time_policy"]["rules"].clone();
    let bedtime = rules.as_array().unwrap().last().unwrap().clone();
    assert_eq!(bedtime["silent"], json!(false));
    let html = app.get_page(&page, &cookie).await.text();
    assert_eq!(input_checked(&html, "silent", "on"), Some(false));
}

/// Design 70 §7: a name the server made goes to the phone blank, so the phone reports it blank;
/// the badge and Diagnostics name the rule by its id as the rules list does, in the parent's
/// language, and a save of the shown name - in either language - keeps the server's (no rename).
#[tokio::test]
async fn the_badge_names_a_blank_reported_rule_by_its_id() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let rule = add_rule(&app, None, "Outside allowed hours", SCHOOL_DAYS).await;
    report(
        &app,
        &token,
        json!({"active_rule_id": rule, "active_rule_name": "", "lock_reason": "RULE",
               "lifts_active": []}),
    )
    .await;
    let time = device_page(id, Section::Time);
    let html = app.get_page(&time, &cookie).await.text();
    assert!(
        section(&html, "now")
            .contains("<span class=\"badge badge-lock\">Outside allowed hours</span>"),
        "{html}"
    );
    let html = app
        .get_page(&format!("{time}?lang=nb"), &cookie)
        .await
        .text();
    assert!(
        section(&html, "now")
            .contains("<span class=\"badge badge-lock\">Utenfor tillatte tider</span>"),
        "{html}"
    );
    assert!(!html.contains("Outside allowed hours"), "{html}");
    let about = device_page(id, Section::About);
    let html = app
        .get_page(&format!("{about}?lang=nb"), &cookie)
        .await
        .text();
    assert_eq!(
        super::device_pages::value(&html, "time-lock").as_deref(),
        Some("Utenfor tillatte tider")
    );

    // The form in nb keeps its `?lang=`; a save in another language (the account's en) of the
    // name the form showed is still no rename (qa-s-i18n-5-code L1).
    let html = app
        .get_page(&format!("/schedules/rules/{rule}?lang=nb"), &cookie)
        .await
        .text();
    assert!(html.contains(&format!("action=\"/schedules/rules/{rule}?lang=nb#rule\"")));
    assert!(html.contains("value=\"Utenfor tillatte tider\""), "{html}");
    let res = app
        .request_form(
            Method::POST,
            &format!("/schedules/rules/{rule}"),
            Some(&cookie),
            &[
                ("scope", ""),
                ("name", "Utenfor tillatte tider"),
                ("kind", "custom"),
                ("d0_start", "08:00"),
                ("d0_end", "13:00"),
            ],
        )
        .await;
    assert_eq!(res.status, StatusCode::SEE_OTHER, "{}", res.text());
    let name: String = sqlx::query_scalar("SELECT name FROM time_rules WHERE id = ?")
        .bind(rule)
        .fetch_one(&app.db)
        .await
        .unwrap();
    assert_eq!(name, "Outside allowed hours");
    // The log names the rule in the reader's language too.
    let log = app.get_page("/security?lang=nb", &cookie).await.text();
    assert!(log.contains("Utenfor tillatte tider"), "{log}");
    assert!(!log.contains("Outside allowed hours"), "{log}");
}
