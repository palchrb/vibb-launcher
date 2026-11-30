//! Design 149: system apps not installed for the phone's user - the report's two keys at the intake, the bootstrap's
//! filter, the parent's tick (`device_policy.install_system_apps_json`, written only by Device › Apps' switch), the
//! policy's `install_system_apps`, and the one rule `allowed_on_phone` on every page that lists or counts allowed apps.

use super::*;
use serde_json::json;

const GOOGLE_CLOCK: &str = "com.google.android.deskclock";
/// The AOSP clock an OEM left out for the user: a pre-149 bootstrap allowlisted it by name.
const CLOCK: &str = "com.android.deskclock";
const DIALER: &str = "com.android.dialer";
const CALC: &str = "com.android.calculator2";
const GAME: &str = "org.example.game";

async fn ticks(app: &TestApp, id: i64) -> Option<String> {
    sqlx::query_scalar("SELECT install_system_apps_json FROM device_policy WHERE device_id = ?")
        .bind(id)
        .fetch_one(&app.db)
        .await
        .unwrap()
}

async fn allowlist(app: &TestApp, id: i64) -> Option<String> {
    sqlx::query_scalar("SELECT allowlist_json FROM device_policy WHERE device_id = ?")
        .bind(id)
        .fetch_one(&app.db)
        .await
        .unwrap()
}

async fn set_column(app: &TestApp, id: i64, column: &str, value: Option<&str>) {
    sqlx::query(&format!(
        "UPDATE device_policy SET {column} = ? WHERE device_id = ?"
    ))
    .bind(value)
    .bind(id)
    .execute(&app.db)
    .await
    .unwrap();
}

/// The phone's report: Google's clock installed, the AOSP clock, dialer and calculator on the phone but not for the
/// user (the calculator's install failed at the last sync when `failed`), a game.
fn report(failed: bool) -> serde_json::Value {
    json!({ "installed_apps": [
        { "package_name": GOOGLE_CLOCK, "label": "Clock", "preinstalled": true },
        { "package_name": CLOCK, "label": "AOSP Clock", "preinstalled": true, "not_installed": true },
        { "package_name": DIALER, "label": "Phone", "preinstalled": true, "not_installed": true },
        { "package_name": CALC, "label": "Calculator", "preinstalled": true, "not_installed": true,
          "enable_failed": failed },
        { "package_name": GAME, "label": "Game", "preinstalled": false },
    ], "call_state": { "system_dialer": DIALER } })
}

/// A phone set up before 149: its bootstrap allowlisted both clocks, the dialer and the calculator by name; nothing
/// ticked; calls not managed (the dialer's row is a switch).
async fn old_phone(app: &TestApp) -> (i64, String) {
    let (id, token) = app.enrolled_device("Telefon 1").await;
    set_column(
        app,
        id,
        "allowlist_json",
        Some(&json!([GOOGLE_CLOCK, CLOCK, DIALER, CALC]).to_string()),
    )
    .await;
    set_column(app, id, "calls_mode", Some("unmanaged")).await;
    app.post_status(&token, report(false)).await;
    (id, token)
}

async fn toggle(app: &TestApp, cookie: &str, id: i64, package: &str, on: bool) {
    let mut fields = vec![("package_name", package)];
    if on {
        fields.push(("selected", "on"));
    }
    let res = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/apps/toggle"),
            Some(cookie),
            &fields,
        )
        .await;
    assert_eq!(res.status, StatusCode::SEE_OTHER, "{}", res.text());
}

async fn app_added_events(app: &TestApp) -> i64 {
    sqlx::query_scalar("SELECT COUNT(*) FROM parent_events WHERE kind = 'app_added'")
        .fetch_one(&app.db)
        .await
        .unwrap()
}

/// Device › Apps' row of `package`: its HTML up to the end of its switch's form.
fn row<'a>(html: &'a str, package: &str) -> &'a str {
    let at = html
        .find(&format!("id=\"app-{package}\""))
        .unwrap_or_else(|| panic!("no row for {package}: {html}"));
    &html[at..at + html[at..].find("</form>").unwrap()]
}

fn on(row: &str) -> bool {
    row.contains("name=\"selected\" checked")
}

/// §3: only `true` counts for either key, and `enable_failed` only beside `not_installed`.
#[tokio::test]
async fn the_intake_keeps_the_keys_only_as_true() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Telefon 1").await;
    app.post_status(
        &token,
        json!({ "installed_apps": [
            { "package_name": "org.example.a", "label": "A", "preinstalled": true, "not_installed": true,
              "enable_failed": true },
            { "package_name": "org.example.b", "label": "B", "not_installed": "yes", "enable_failed": 1 },
            { "package_name": "org.example.c", "label": "C", "enable_failed": true },
            { "package_name": "org.example.d", "label": "D", "not_installed": false, "enable_failed": null },
            // Code QA L1: a third-party app missing for the user (archived) is never "not installed": the phone
            // installs only system apps.
            { "package_name": "org.example.e", "label": "E", "not_installed": true, "enable_failed": true },
        ] }),
    )
    .await;
    let stored: String = sqlx::query_scalar(
        "SELECT installed_apps_json FROM device_status WHERE device_id = ? ORDER BY id DESC LIMIT 1",
    )
    .bind(id)
    .fetch_one(&app.db)
    .await
    .unwrap();
    let stored: serde_json::Value = serde_json::from_str(&stored).unwrap();
    assert_eq!(stored[0]["not_installed"], true, "{stored}");
    assert_eq!(stored[0]["enable_failed"], true, "{stored}");
    for app in &stored.as_array().unwrap()[1..] {
        assert!(app.get("not_installed").is_none(), "{stored}");
        assert!(app.get("enable_failed").is_none(), "{stored}");
    }
}

/// §2: a new phone's first list leaves out a safe default it has but not for its user, and writes no tick.
#[tokio::test]
async fn the_bootstrap_leaves_out_a_not_installed_default() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Telefon 1").await;
    assert_eq!(allowlist(&app, id).await, None);
    app.post_status(&token, report(false)).await;
    assert_eq!(
        allowlist(&app, id).await.as_deref(),
        Some(json!([GOOGLE_CLOCK]).to_string().as_str())
    );
    assert_eq!(ticks(&app, id).await, None);
    assert_eq!(app.policy(&token).await["install_system_apps"], json!([]));
}

/// §2: on adds the package to the allowlist and the ticks in one write, off removes both; on for a package already
/// allowlisted records the tick and tells the parents once; a corrupt set is overwritten.
#[tokio::test]
async fn the_switch_writes_the_allowlist_and_the_tick() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = old_phone(&app).await;
    assert_eq!(app.policy(&token).await["install_system_apps"], json!([]));

    // Already allowlisted (the bootstrap's duplicate): the tick is the change, told once.
    toggle(&app, &cookie, id, CLOCK, true).await;
    assert_eq!(
        ticks(&app, id).await.as_deref(),
        Some("[\"com.android.deskclock\"]")
    );
    assert_eq!(app_added_events(&app).await, 1);
    toggle(&app, &cookie, id, CLOCK, true).await;
    assert_eq!(
        app_added_events(&app).await,
        1,
        "a switch already on tells nothing"
    );
    // A new package: both written.
    toggle(&app, &cookie, id, GAME, true).await;
    assert_eq!(
        allowlist(&app, id).await.as_deref(),
        Some(
            json!([GOOGLE_CLOCK, CLOCK, DIALER, CALC, GAME])
                .to_string()
                .as_str()
        )
    );
    assert_eq!(
        ticks(&app, id).await.as_deref(),
        Some(json!([CLOCK, GAME]).to_string().as_str())
    );
    // The policy: the ticks on the allowlist, in its order.
    assert_eq!(
        app.policy(&token).await["install_system_apps"],
        json!([CLOCK, GAME])
    );
    // Off: both gone.
    toggle(&app, &cookie, id, CLOCK, false).await;
    assert_eq!(
        allowlist(&app, id).await.as_deref(),
        Some(
            json!([GOOGLE_CLOCK, DIALER, CALC, GAME])
                .to_string()
                .as_str()
        )
    );
    assert_eq!(
        ticks(&app, id).await.as_deref(),
        Some(json!([GAME]).to_string().as_str())
    );

    // A corrupt set is read as none (nothing installed) and the next toggle writes a valid one.
    set_column(&app, id, "install_system_apps_json", Some("not json")).await;
    assert_eq!(app.policy(&token).await["install_system_apps"], json!([]));
    toggle(&app, &cookie, id, DIALER, false).await;
    assert_eq!(ticks(&app, id).await.as_deref(), Some("[]"));
    set_column(&app, id, "install_system_apps_json", Some("{\"x\":1}")).await;
    toggle(&app, &cookie, id, CLOCK, true).await;
    assert_eq!(
        ticks(&app, id).await.as_deref(),
        Some("[\"com.android.deskclock\"]")
    );

    // Code QA L3: "on" for an app already allowed on the phone (a stale tab's second post after the upgrade) records
    // the tick but tells no parent.
    let told = app_added_events(&app).await;
    toggle(&app, &cookie, id, GOOGLE_CLOCK, true).await;
    assert_eq!(
        ticks(&app, id).await.as_deref(),
        Some(json!([CLOCK, GOOGLE_CLOCK]).to_string().as_str())
    );
    assert_eq!(app_added_events(&app).await, told);
}

/// §6, code QA nit 4: the Calls page's re-add of the dialer and the SMS apps never records a tick, and leaves out an
/// SMS app the phone has but not for its user.
#[tokio::test]
async fn the_dialer_and_sms_re_add_never_tick() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Telefon 1").await;
    set_column(&app, id, "allowlist_json", Some(&json!([GAME]).to_string())).await;
    sqlx::query(
        "UPDATE device_policy SET calls_mode = 'managed', sms_mode = 'managed' WHERE device_id = ?",
    )
    .bind(id)
    .execute(&app.db)
    .await
    .unwrap();
    app.post_status(
        &token,
        json!({ "installed_apps": [
            { "package_name": GAME, "label": "Game" },
            { "package_name": "com.google.android.dialer", "label": "Phone", "preinstalled": true },
            { "package_name": "com.google.android.apps.messaging", "label": "Messages", "preinstalled": true },
            { "package_name": "com.android.messaging", "label": "AOSP Messages", "preinstalled": true,
              "not_installed": true },
        ], "call_state": { "system_dialer": "com.google.android.dialer" } }),
    )
    .await;
    let res = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/calls/settings"),
            Some(&cookie),
            &[
                ("section", "channels"),
                ("calls_mode", "unmanaged"),
                ("sms_mode", "unmanaged"),
            ],
        )
        .await;
    assert_eq!(res.status, StatusCode::SEE_OTHER, "{}", res.text());
    assert_eq!(
        allowlist(&app, id).await.as_deref(),
        Some(
            json!([
                GAME,
                "com.google.android.dialer",
                "com.google.android.apps.messaging"
            ])
            .to_string()
            .as_str()
        )
    );
    assert_eq!(ticks(&app, id).await, None);
}

/// Code QA nit 1: a browser that gets around the filter is a line on the Web Filter page only while it is allowed on
/// the phone - not while the phone has it but not for its user.
#[tokio::test]
async fn a_not_installed_browser_is_no_bypass_line() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Telefon 1").await;
    set_column(
        &app,
        id,
        "allowlist_json",
        Some("[\"org.mozilla.firefox\"]"),
    )
    .await;
    app.post_status(
        &token,
        json!({ "installed_apps": [
            { "package_name": "org.mozilla.firefox", "label": "Firefox", "preinstalled": true, "not_installed": true },
        ] }),
    )
    .await;
    let page = app.get_page("/dns", &cookie).await.text();
    assert!(
        !page.contains("Firefox can get around the filter"),
        "{page}"
    );
    toggle(&app, &cookie, id, "org.mozilla.firefox", true).await;
    let page = app.get_page("/dns", &cookie).await.text();
    assert!(page.contains("Firefox can get around the filter"), "{page}");
}

/// Code QA nit 2: Chrome allowlisted before 149 but not installed for the user is not ticked, so Chrome only for logins
/// can be on - and the Sign-in page says Chrome isn't on the phone, as for a Chrome it doesn't have.
#[tokio::test]
async fn a_not_installed_chrome_is_absent_on_the_sign_in_page() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Telefon 1").await;
    set_column(&app, id, "allowlist_json", Some("[\"com.android.chrome\"]")).await;
    sqlx::query("UPDATE device_policy SET login_browser_enabled = 1 WHERE device_id = ?")
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    app.post_status(
        &token,
        json!({ "installed_apps": [
            { "package_name": "com.android.chrome", "label": "Chrome", "preinstalled": true, "not_installed": true },
        ] }),
    )
    .await;
    let page = app
        .get_page(&format!("/devices/{id}/logins"), &cookie)
        .await
        .text();
    assert!(page.contains("data-row=\"no-chrome\""), "{page}");
    assert!(!page.contains("data-row=\"chrome-ticked\""), "{page}");
}

/// §2: the policy's `install_system_apps` is the ticks on the allowlist only; `[]` for an unmanaged phone or a tick off
/// the list.
#[tokio::test]
async fn the_policy_serves_the_ticks_on_the_allowlist() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Telefon 1").await;
    set_column(
        &app,
        id,
        "install_system_apps_json",
        Some(&json!([CLOCK, GAME]).to_string()),
    )
    .await;
    // Unmanaged (a NULL allowlist).
    assert_eq!(app.policy(&token).await["install_system_apps"], json!([]));
    set_column(
        &app,
        id,
        "allowlist_json",
        Some(&json!([GAME, GOOGLE_CLOCK]).to_string()),
    )
    .await;
    assert_eq!(
        app.policy(&token).await["install_system_apps"],
        json!([GAME])
    );
    set_column(&app, id, "install_system_apps_json", None).await;
    assert_eq!(app.policy(&token).await["install_system_apps"], json!([]));
}

/// §2: the catalog's auto-allow never records a tick, and no writer but the switch's touches the column.
#[tokio::test]
async fn only_the_switch_writes_the_ticks() {
    let app = TestApp::new().await;
    let (id, token) = app.enrolled_device("Telefon 1").await;
    set_column(&app, id, "allowlist_json", Some("[]")).await;
    let tracked: i64 = sqlx::query_scalar(
        "INSERT INTO tracked_apps (name, package_name, github_repo) VALUES ('Game', ?, 'example/game') RETURNING id",
    )
    .bind(GAME)
    .fetch_one(&app.db)
    .await
    .unwrap();
    sqlx::query("INSERT INTO device_tracked_apps (device_id, tracked_app_id) VALUES (?, ?)")
        .bind(id)
        .bind(tracked)
        .execute(&app.db)
        .await
        .unwrap();
    app.post_status(
        &token,
        json!({ "installed_apps": [
            { "package_name": GAME, "label": "Game", "installer": "me.vibb.launcher" }
        ] }),
    )
    .await;
    assert_eq!(
        allowlist(&app, id).await.as_deref(),
        Some("[\"org.example.game\"]")
    );
    assert_eq!(ticks(&app, id).await, None);

    // The source: the column is written in `system_apps` alone, whose writer only the switch's edit calls (never the
    // catalog's `add_to_allowlist`, the dialer's re-add in `calls::save_settings` or the bootstrap).
    let mut writers = Vec::new();
    let mut callers = Vec::new();
    let mut stack = vec![std::path::PathBuf::from(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/src"
    ))];
    while let Some(dir) = stack.pop() {
        for entry in std::fs::read_dir(&dir).unwrap() {
            let path = entry.unwrap().path();
            if path.is_dir() {
                if !path.ends_with("tests") {
                    stack.push(path);
                }
                continue;
            }
            if path.extension().is_none_or(|e| e != "rs") {
                continue;
            }
            let text = std::fs::read_to_string(&path).unwrap();
            let code = text.split("#[cfg(test)]").next().unwrap();
            let name = path.file_name().unwrap().to_string_lossy().to_string();
            if code.contains("SET install_system_apps_json") {
                writers.push(name.clone());
            }
            if code.contains("set_parent_tick(&mut") {
                callers.push(name);
            }
        }
    }
    assert_eq!(writers, ["system_apps.rs"]);
    assert_eq!(callers, ["devices.rs"]);
    let devices = include_str!("../handlers/devices.rs");
    let toggle = &devices[devices.find("pub(crate) async fn parent_toggle(").unwrap()..];
    assert!(toggle[..toggle.find("\n}\n").unwrap()].contains("set_parent_tick(&mut tx,"));
}

/// §4: a bootstrapped duplicate not installed for the user is off on every page that lists or counts allowed apps,
/// and on once the parent ticks it.
#[tokio::test]
async fn a_not_installed_duplicate_is_off_everywhere_until_ticked() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = old_phone(&app).await;

    let apps = device_page(id, Section::Apps);
    let exceptions = "/schedules/rules/new";
    let groups = format!("/devices/{id}/time/groups/new");
    let dialer_finding = |app: &TestApp| {
        let db = app.db.clone();
        let state = app.state.clone();
        async move {
            let policy: crate::models::DevicePolicy =
                sqlx::query_as("SELECT * FROM device_policy WHERE device_id = ?")
                    .bind(id)
                    .fetch_one(&db)
                    .await
                    .unwrap();
            crate::handlers::calls::call_report(&state, &policy)
                .await
                .unwrap()
                .problems()
                .contains(&crate::handlers::calls::CallProblem::DialerNotAllowed)
        }
    };

    // Before the tick: off on Apps, no page, not in the Exceptions or a group's offer, the dialer finding.
    let html = app.get_page(&apps, &cookie).await.text();
    assert!(!on(row(&html, CLOCK)) && !on(row(&html, DIALER)));
    assert!(on(row(&html, GOOGLE_CLOCK)));
    let res = app
        .get_page(&format!("/devices/{id}/apps/{CLOCK}"), &cookie)
        .await;
    assert_eq!(res.status, StatusCode::SEE_OTHER, "no app page");
    // (A clock is never in a group: the calculator stands for every app there.)
    for page in [exceptions, groups.as_str()] {
        let html = app.get_page(page, &cookie).await.text();
        assert!(
            !html.contains(&format!("value=\"{CALC}\"")),
            "{page}: {html}"
        );
    }
    assert!(dialer_finding(&app).await);
    let lock = app
        .get_page(&device_page(id, Section::Lock), &cookie)
        .await
        .text();
    assert!(
        lock.contains("Clock") && !lock.contains("AOSP Clock"),
        "{lock}"
    );
    // The summary counts the switches on: Google's clock alone.
    let summary = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    assert!(summary.contains("1 allowed"), "{summary}");

    // Ticked: on everywhere (the phone installs it).
    toggle(&app, &cookie, id, CLOCK, true).await;
    toggle(&app, &cookie, id, DIALER, true).await;
    toggle(&app, &cookie, id, CALC, true).await;
    let html = app.get_page(&apps, &cookie).await.text();
    assert!(on(row(&html, CLOCK)) && on(row(&html, DIALER)));
    let res = app
        .get_page(&format!("/devices/{id}/apps/{CLOCK}"), &cookie)
        .await;
    assert_eq!(res.status, StatusCode::OK, "the app page");
    for page in [exceptions, groups.as_str()] {
        let html = app.get_page(page, &cookie).await.text();
        assert!(
            html.contains(&format!("value=\"{CALC}\"")),
            "{page}: {html}"
        );
    }
    assert!(!dialer_finding(&app).await);
    let lock = app
        .get_page(&device_page(id, Section::Lock), &cookie)
        .await
        .text();
    assert!(lock.contains("AOSP Clock"), "{lock}");
    let summary = app
        .get_page(&format!("/devices/{id}"), &cookie)
        .await
        .text();
    assert!(summary.contains("4 allowed"), "{summary}");
}

/// §4's table, in both languages: off "Not installed", on "Installing…", the last sync's failure orange, an installed
/// row says nothing.
#[tokio::test]
async fn the_rows_say_the_install_state() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = old_phone(&app).await;
    toggle(&app, &cookie, id, CALC, true).await;
    let apps = device_page(id, Section::Apps);
    for (lang, off, setting_up) in [
        ("en", "Not installed", "Installing…"),
        ("nb", "Ikke installert", "Installerer …"),
    ] {
        let html = app
            .get_page(&format!("{apps}?lang={lang}"), &cookie)
            .await
            .text();
        let clock = row(&html, CLOCK);
        assert!(!on(clock) && clock.contains(off), "{clock}");
        assert!(!clock.contains("tone-orange"), "{clock}");
        let calc = row(&html, CALC);
        assert!(on(calc) && calc.contains(setting_up), "{calc}");
        assert!(!calc.contains("tone-orange"), "{calc}");
        let google = row(&html, GOOGLE_CLOCK);
        assert!(!google.contains("row-sub"), "{google}");
    }

    // The phone's last sync tried and the calculator stayed out: orange, until a sync installs it.
    app.post_status(&token, report(true)).await;
    for (lang, failed) in [("en", "Install failed"), ("nb", "Installeringen mislyktes")] {
        let html = app
            .get_page(&format!("{apps}?lang={lang}"), &cookie)
            .await
            .text();
        let calc = row(&html, CALC);
        assert!(
            calc.contains(&format!(
                "tone-orange\" data-installing=\"false\" data-failed=\"true\">{failed}"
            )),
            "{calc}"
        );
    }
    // Installed: the row says nothing.
    app.post_status(
        &token,
        json!({ "installed_apps": [
            { "package_name": CALC, "label": "Calculator", "preinstalled": true },
        ] }),
    )
    .await;
    let html = app.get_page(&apps, &cookie).await.text();
    let calc = row(&html, CALC);
    assert!(on(calc) && !calc.contains("row-sub"), "{calc}");
}
