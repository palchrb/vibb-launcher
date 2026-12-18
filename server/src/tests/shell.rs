//! Design 31 step 1, the shell: the 5-tab bar set per template, the Settings hub, the "Vibb Phone"
//! name, `autosave.js` instead of inline `onchange`, and the page-markup helpers in `tests/mod.rs`.

use axum::http::{Method, StatusCode};

use super::{
    Section, TestApp, assert_redirect, autosaves, device_page, form_action_of, input_checked,
    nav_current,
};

/// Every template that has the tab bar marks its own tab (L1), with no script: one landing page
/// and one inner page per tab.
#[tokio::test]
async fn every_page_marks_its_own_tab() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("phone").await;
    let entry = super::music::add_own(&app, &cookie, "Bilturen").await;
    let pages = [
        ("/devices".to_string(), "devices"),
        (device_page(id, Section::Summary), "devices"),
        (device_page(id, Section::Calls), "devices"),
        (device_page(id, Section::About), "devices"),
        (device_page(id, Section::Advanced), "devices"),
        (device_page(id, Section::Home), "devices"),
        (device_page(id, Section::Filter), "devices"),
        (device_page(id, Section::Time), "devices"),
        (device_page(id, Section::ScreenTime), "devices"),
        ("/devices/new".to_string(), "devices"),
        (format!("/devices/{id}/provision"), "devices"),
        ("/apps".to_string(), "apps"),
        ("/apps/tracked/new".to_string(), "apps"),
        ("/devices/locate".to_string(), "locate"),
        (format!("/devices/locate?device={id}"), "locate"),
        ("/music".to_string(), "music"),
        (format!("/music/entries/{entry}"), "music"),
        ("/music/spotify".to_string(), "music"),
        ("/settings".to_string(), "settings"),
        ("/schedules".to_string(), "settings"),
        ("/schedules/screen-time".to_string(), "settings"),
        ("/schedules/rules/new".to_string(), "settings"),
        ("/dns".to_string(), "settings"),
        ("/dns/log".to_string(), "settings"),
        ("/wallpapers".to_string(), "settings"),
        ("/settings/provisioning".to_string(), "settings"),
        ("/account".to_string(), "settings"),
        ("/security".to_string(), "settings"),
        ("/backups".to_string(), "settings"),
        // `/updates` asks GitHub when it renders; its tab is checked in the template below.
    ];
    for (page, tab) in pages {
        let res = app.get_page(&page, &cookie).await;
        assert_eq!(res.status, StatusCode::OK, "{page}");
        let html = res.text();
        assert_eq!(nav_current(&html), tab, "{page}");
        assert_eq!(
            html.matches("aria-current=\"page\"").count(),
            1,
            "{page}: one current tab"
        );
        // The bar has the 5 tabs, in order, and no script marks them.
        let bar = &html[html.find("<nav class=\"tab-bar\"").unwrap()..];
        let order: Vec<usize> = ["Devices", "Apps", "Locate", "Music", "Settings"]
            .iter()
            .map(|label| bar.find(&format!("<span>{label}</span>")).unwrap())
            .collect();
        assert!(order.windows(2).all(|w| w[0] < w[1]), "{page}: tab order");
        assert!(!html.contains("data-match="), "{page}: no path matcher");
        assert!(!html.contains("DNS/Filters"), "{page}: the old tab");
        // The band's title is the page's only <h1> (design 84).
        assert_eq!(html.matches("<h1").count(), 1, "{page}: one <h1>");
    }
    // The sign-in page has no tab bar.
    let login = app.get_page("/login", "").await.text();
    assert_eq!(nav_current(&login), "");
    assert!(login.contains("<h1 class=\"auth-title\">Vibb Phone</h1>"));
}

/// The tabs' landing pages: they open on the tab's band (design 84) - the mark, the title, the bell.
const LANDING_PAGES: [&str; 5] = [
    "devices_list.html",
    "apps_list.html",
    "device_locate.html",
    "music.html",
    "settings_hub.html",
];

/// Every template with the tab bar sets its tab right before including it, to one of the five
/// (the template decides, not the path - §3.1). There is no brand bar any more (§3.0, steps 10 and
/// 15): a landing page opens on the tab's band, every other page on a sub page's, a phone's or an
/// editor's (design 84, `partials/band.html`), which draws the back link - no template writes one.
#[test]
fn every_template_with_the_bar_sets_its_tab() {
    let mut with_bar = 0;
    assert!(!std::path::Path::new("templates/partials/app_header.html").exists());
    for path in super::device_api::template_files() {
        let text = std::fs::read_to_string(&path).unwrap();
        let file = path.file_name().unwrap().to_str().unwrap();
        assert!(!text.contains("app_header"), "{file}: the brand bar");
        let Some(at) = text.find("{% include \"partials/tab_bar.html\" %}") else {
            continue;
        };
        let landing = LANDING_PAGES.contains(&file);
        assert_eq!(
            text.contains("{% call band::tab("),
            landing,
            "{file}: a landing page opens on the tab's band, no other page does"
        );
        assert_eq!(
            ["sub", "phone", "app", "editor"]
                .iter()
                .any(|kind| text.contains(&format!("{{% call band::{kind}("))),
            !landing,
            "{file}: a sub-page's band has its back link, a landing page's none"
        );
        assert!(
            !text.contains("class=\"nav-back\""),
            "{file}: a back link of its own"
        );
        with_bar += 1;
        let before = text[..at].trim_end();
        let line = before.lines().last().unwrap_or("").trim();
        // Device › Apps and an app's own page (design 127) set it from a field (`device_pages::Tab`, only tab
        // names): Apps when opened from the Apps tab (`?from=`), else Devices - still the template's choice, never
        // the path's. Their rendered tabs are pinned by `device_pages::apps_from_the_apps_tab_*` and `app_page`.
        if file == "device_apps.html" || file == "device_app.html" {
            assert_eq!(line, "{% let tab = nav_tab.name() %}", "{file}");
            for tab in [
                crate::handlers::device_pages::Tab::Devices,
                crate::handlers::device_pages::Tab::Apps,
            ] {
                assert!(
                    ["devices", "apps", "locate", "music", "settings"].contains(&tab.name()),
                    "{tab:?}"
                );
            }
            continue;
        }
        // Location Settings: Devices when opened from the phone's page (`?from=device`), else Locate; pinned by
        // `locate_page::location_settings_goes_back_to_where_it_was_opened_from`.
        if file == "device_location_settings.html" {
            assert_eq!(line, "{% let tab = *tab_name %}", "{file}");
            continue;
        }
        let tab = line
            .strip_prefix("{% let tab = \"")
            .and_then(|rest| rest.strip_suffix("\" %}"))
            .unwrap_or_else(|| panic!("{}: no tab before the header", path.display()));
        // Notifications is reached from the bell on every tab page: no tab is current (design 35
        // §5.1).
        assert!(
            ["devices", "apps", "locate", "music", "settings"].contains(&tab)
                || (matches!(file, "notifications.html" | "notifications_settings.html")
                    && tab.is_empty()),
            "{}: {tab}",
            path.display()
        );
    }
    assert!(with_bar >= 36, "{with_bar} templates with the bar");
    let updates = std::fs::read_to_string("templates/updates.html").unwrap();
    assert!(updates.contains("{% let tab = \"settings\" %}"));
}

/// Design 84: every page in the shell opens on the night band, called once from
/// `partials/band.html`, and the partial alone writes the page's `<h1>`. The five pages outside the
/// shell (sign-in and the app lock) are named here: a new template has a band or the test fails.
#[test]
fn every_shell_page_opens_on_one_band() {
    const NO_BAND: [&str; 5] = [
        "change_password.html",
        "lock.html",
        "login.html",
        "setup_2fa.html",
        "verify_2fa.html",
    ];
    let mut with_band = 0;
    let mut without = Vec::new();
    for path in super::device_api::template_files() {
        let text = std::fs::read_to_string(&path).unwrap();
        let file = path.file_name().unwrap().to_str().unwrap().to_string();
        let calls = text.matches("{% call band::").count();
        if calls == 0 {
            without.push(file);
            continue;
        }
        assert_eq!(calls, 1, "{file}: one band");
        assert!(!text.contains("<h1"), "{file}: the band writes the <h1>");
        assert!(
            text.contains("{% import \"partials/band.html\" as band %}"),
            "{file}"
        );
        with_band += 1;
    }
    without.sort();
    assert_eq!(without, NO_BAND, "the pages without a band");
    assert!(with_band >= 49, "{with_band} templates with the band");
    // The partial is the only file that writes the large title.
    let mut dirs = vec![std::path::PathBuf::from("templates")];
    while let Some(dir) = dirs.pop() {
        for entry in std::fs::read_dir(&dir).unwrap() {
            let path = entry.unwrap().path();
            if path.is_dir() {
                dirs.push(path);
            } else if path.extension().is_some_and(|e| e == "html") {
                let text = std::fs::read_to_string(&path).unwrap();
                assert_eq!(
                    text.contains("<h1 class=\"page-title\""),
                    path.ends_with("partials/band.html"),
                    "{}",
                    path.display()
                );
            }
        }
    }
}

/// Design 84: an editor's Save stands on the band, outside its form, and submits it by the form's
/// id - each pair named here, so a renamed id fails the test rather than the button.
#[test]
fn every_editors_save_names_its_form() {
    for (file, id) in [
        ("schedule_rule.html", "rule"),
        ("device_bedtime.html", "bedtime"),
        ("family_zone.html", "zone-form"),
        ("device_calendar_rule.html", "rule-form"),
    ] {
        let text = std::fs::read_to_string(format!("templates/{file}")).unwrap();
        let call = &text[text.find("{% call band::editor(").expect(file)..];
        let call = &call[..call.find("{% endcall %}").unwrap()];
        assert!(
            call.contains(&format!(
                "<button type=\"submit\" class=\"title-action\" form=\"{id}\" data-save="
            )),
            "{file}: Save on the band"
        );
        let named = format!(" id=\"{id}\"");
        let form = text
            .lines()
            .find(|line| line.trim_start().starts_with("<form") && line.contains(&named))
            .unwrap_or_else(|| panic!("{file}: no form with id {id}"));
        assert!(form.contains("method=\"post\""), "{file}: {form}");
        // The band comes right before main, and the form is inside it.
        let band = text.find("{% call band::editor(").unwrap();
        let main = text
            .find("<main class=\"container container-fixed\">")
            .expect(file);
        assert!(band < main && main < text.find(form).unwrap(), "{file}");
    }
}

/// Apps and Music are tabs of their own now: the Apps|Music switch is gone from both pages.
#[tokio::test]
async fn apps_and_music_have_no_sub_switch() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    for page in ["/apps", "/music"] {
        let html = app.get_page(page, &cookie).await.text();
        assert!(!html.contains("section-tabs"), "{page}");
        assert!(!html.contains("aria-label=\"Apps and music\""), "{page}");
    }
}

/// The name is "Vibb Phone" (§5.3, L4); the manifest keeps its URL and identity.
#[tokio::test]
async fn the_app_is_called_vibb_phone_with_a_stable_identity() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let manifest = app
        .get_page("/static/manifest.webmanifest", &cookie)
        .await
        .text();
    let manifest: serde_json::Value = serde_json::from_str(&manifest).unwrap();
    assert_eq!(manifest["id"], "/");
    assert_eq!(manifest["start_url"], "/");
    assert_eq!(manifest["scope"], "/");
    assert_eq!(manifest["display"], "standalone");
    assert_eq!(manifest["name"], "Vibb Phone");
    assert_eq!(manifest["short_name"], "Vibb Phone");

    let html = app.get_page("/devices", &cookie).await.text();
    for needle in [
        "<title>Devices · Vibb Phone</title>",
        "<meta name=\"apple-mobile-web-app-title\" content=\"Vibb Phone\">",
        "<meta name=\"color-scheme\" content=\"light dark\">",
        // The manifest URL stays: older Chrome keys a WebAPK to it.
        "<link rel=\"manifest\" href=\"/static/manifest.webmanifest\">",
        // Not deferred: a switch tapped while the page still loads saves too (qa-31-s1-code L1).
        "<script src=\"/static/autosave.js?v=3\"></script>",
        // Edge to edge on an iPhone, so the safe-area insets are real (style.css takes them).
        "content=\"width=device-width, initial-scale=1.0, viewport-fit=cover\"",
        "<link rel=\"apple-touch-icon\" href=\"/static/icons/icon-180.png\">",
    ] {
        assert!(html.contains(needle), "{needle}");
    }
    // The vibb identity (2026-10-22): the icons the manifest and the head name are there at their
    // sizes, and the headings' Nunito comes from this server, never from a font service.
    let mut icons: Vec<(String, u32)> = manifest["icons"]
        .as_array()
        .unwrap()
        .iter()
        .map(|icon| {
            let sizes = icon["sizes"].as_str().unwrap();
            let src = icon["src"].as_str().unwrap().to_string();
            (src, sizes.split('x').next().unwrap().parse().unwrap())
        })
        .collect();
    icons.push(("/static/icons/icon-180.png".to_string(), 180));
    for (src, size) in icons {
        let png = std::fs::read(src.trim_start_matches('/')).unwrap();
        let side = |at: usize| u32::from_be_bytes(png[at..at + 4].try_into().unwrap());
        assert_eq!(
            (&png[1..4], side(16), side(20)),
            (&b"PNG"[..], size, size),
            "{src}"
        );
    }
    let css = std::fs::read_to_string("static/style.css").unwrap();
    // The one @font-face's file, and the head preloads exactly it (a rename of one alone would
    // fetch a 404 or the font twice on every page; qa-pwa-identity-d-code PD-2).
    let font = css
        .split("@font-face")
        .nth(1)
        .and_then(|block| block.split("src: url(\"").nth(1))
        .and_then(|rest| rest.split('"').next())
        .expect("an @font-face with a src url");
    assert_eq!(font, "fonts/nunito-latin-wght.woff2");
    assert!(html.contains(&format!(
        "<link rel=\"preload\" href=\"/static/{font}\" as=\"font\" type=\"font/woff2\" crossorigin>"
    )));
    assert!(
        std::fs::read(format!("static/{font}"))
            .unwrap()
            .starts_with(b"wOF2")
    );
    assert!(
        std::fs::metadata("static/fonts/OFL.txt").is_ok(),
        "the font's licence"
    );
    for text in [&css, &html] {
        assert!(!text.contains("googleapis") && !text.contains("gstatic"));
    }
    // Round 1's relayout script is gone with the fixed bar (design 43); pinch zoom stays.
    assert!(!html.contains("tab-bar.js"));
    assert!(!html.contains("user-scalable") && !html.contains("maximum-scale"));
    assert!(!html.contains("Kids Device MDM") && !html.contains("Kids MDM"));
    // The brand bar is gone from the tab pages (step 15).
    assert!(!html.contains("class=\"app-header\""));
    // The script that marked the tab is gone.
    assert!(!html.contains("bottom-nav"));
    // The service worker's registration is ES5 (§5.7).
    let register = std::fs::read_to_string("static/register-sw.js").unwrap();
    assert!(!register.contains("=>") && register.contains("function"));
}

/// The 54 inline `onchange="this.form.submit()"` became `data-autosave` (L7), handled by one
/// static script that saves through the hooked `form.submit()`.
#[tokio::test]
async fn auto_saving_controls_use_the_static_script() {
    for path in super::device_api::template_files() {
        let text = std::fs::read_to_string(&path).unwrap();
        assert!(
            !text.contains("this.form.submit()"),
            "{} still submits inline",
            path.display()
        );
    }
    let script = std::fs::read_to_string("static/autosave.js").unwrap();
    assert!(script.contains("data-autosave") && script.contains("form.submit()"));

    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("phone").await;
    let advanced = app
        .get_page(&device_page(id, Section::Advanced), &cookie)
        .await
        .text();
    assert!(autosaves(&advanced, "disallow_factory_reset"));
    assert_eq!(
        form_action_of(&advanced, "disallow_factory_reset"),
        Some(format!("/devices/{id}/hardening#restrictions").as_str())
    );
    let html = app
        .get_page(&device_page(id, Section::Lock), &cookie)
        .await
        .text();
    assert!(autosaves(&html, "screen_timeout_seconds"));
    // A Save button form doesn't save itself.
    assert!(!autosaves(&html, "new_pin"));
}

/// The markup helpers read attributes, not their order or spacing.
#[test]
fn the_markup_helpers_read_attributes() {
    let html = r#"
        <form method="post" action="/a"><input type="checkbox" name="x" value="on"  data-autosave>
        <input type="hidden" name="back" value="apps"></form>
        <form action='/b'>
          <input role="switch" class="sw" checked name="x" value="2" onchange="this.form.submit()">
          <select name="pick" data-autosave><option>1</option></select>
          <input type="text" name="plain" value="a > b">
        </form>
        <input name="loose">
        <nav class="tab-bar" aria-label="Main"><a href="/x" data-tab="apps">A</a>
          <a data-tab="music" aria-current="page" href="/music">M</a></nav>"#;
    assert_eq!(input_checked(html, "x", "on"), Some(false));
    assert_eq!(input_checked(html, "x", "2"), Some(true));
    assert_eq!(input_checked(html, "x", ""), Some(false), "the first one");
    assert_eq!(input_checked(html, "x", "3"), None);
    assert_eq!(input_checked(html, "missing", ""), None);
    assert!(autosaves(html, "x"));
    assert!(autosaves(html, "pick"));
    assert!(!autosaves(html, "plain"));
    assert!(!autosaves(html, "back"));
    assert_eq!(form_action_of(html, "back"), Some("/a"));
    assert_eq!(form_action_of(html, "pick"), Some("/b"));
    assert_eq!(form_action_of(html, "plain"), Some("/b"));
    assert_eq!(form_action_of(html, "loose"), None, "outside every form");
    assert_eq!(nav_current(html), "music");
    assert_eq!(
        nav_current("<nav class=\"tab-bar\"><a data-tab=\"apps\">"),
        ""
    );
}

#[tokio::test]
async fn redirects_are_checked_by_path_and_fragment() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let res = app
        .request_form(Method::POST, "/logout", Some(&cookie), &[])
        .await;
    assert_redirect(&res, "/login", None);
}

/// Settings is the hub (§3.6): every entrance the old Time rules and DNS/Filters tabs had, with
/// values from the database.
#[tokio::test]
async fn the_settings_hub_links_everything_with_cheap_values() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("phone").await;
    let days = "[null,null,null,null,null,null,null]";
    for (device, name) in [(None, "Skole"), (None, "Leggetid"), (Some(id), "Own")] {
        sqlx::query(
            "INSERT INTO time_rules (device_id, name, kind, calls_allowed, days_json) \
             VALUES (?, ?, 'custom', 1, ?)",
        )
        .bind(device)
        .bind(name)
        .bind(days)
        .execute(&app.db)
        .await
        .unwrap();
    }
    sqlx::query("UPDATE dns_blocklists SET enabled = 1 WHERE id IN (1, 2, 3)")
        .execute(&app.db)
        .await
        .unwrap();
    for received in [
        "datetime('now')",
        "datetime('now')",
        "'2001-01-01 00:00:00'",
    ] {
        sqlx::query(&format!(
            "INSERT INTO device_dns_events (device_id, domain, category, blocked_at, received_at) \
             VALUES (?, 'ads.example', 'ads', '2026-10-13T10:00:00Z', {received})"
        ))
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    }
    let wallpapers: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM wallpapers")
        .fetch_one(&app.db)
        .await
        .unwrap();

    let html = app.get_page("/settings", &cookie).await.text();
    assert_eq!(nav_current(&html), "settings");
    let row = |name: &str| -> String {
        let start = html
            .find(&format!("data-row=\"{name}\""))
            .unwrap_or_else(|| panic!("row {name}"));
        let start = html[..start].rfind("<a").unwrap();
        let rest = &html[start..];
        rest[..rest.find("</a>").unwrap()].to_string()
    };
    for (name, href, value) in [
        ("time-rules", "/schedules", Some("2 rules".to_string())),
        ("web-filter", "/dns", Some("3 lists".to_string())),
        ("blocked-activity", "/dns/log", Some("2 today".to_string())),
        ("wallpapers", "/wallpapers", Some(wallpapers.to_string())),
        ("phone-setup", "/settings/provisioning", None),
        (
            "software-updates",
            "/updates",
            Some(format!(
                "Server {}",
                crate::APP_VERSION.trim_start_matches('v')
            )),
        ),
        ("account", "/account", None),
        ("security-log", "/security", None),
    ] {
        let row = row(name);
        assert!(row.contains(&format!("href=\"{href}\"")), "{name}: {row}");
        match value {
            Some(value) => assert!(
                row.contains(&format!("<span class=\"row-value\">{value}</span>")),
                "{name}: {row}"
            ),
            None => assert!(!row.contains("row-value"), "{name}: {row}"),
        }
    }
    // Backups shows the newest file's day when there is one (`hub_values` below); always a link.
    assert!(row("backups").contains("href=\"/backups\""));
    assert!(
        html.contains("<form method=\"post\" action=\"/logout\" class=\"group\" data-sign-out>")
    );
    assert!(html.contains("<input type=\"hidden\" name=\"endpoint\" value=\"\">"));
    assert!(html.contains(">Sign Out</button>"));
    // Outline icons on tiles, not emoji.
    assert!(!html.contains("&#128"));
}

#[tokio::test]
async fn hub_values_say_none_when_there_is_nothing() {
    let app = TestApp::new().await;
    sqlx::query("UPDATE dns_blocklists SET enabled = 0")
        .execute(&app.db)
        .await
        .unwrap();
    let dir = tempfile::tempdir().unwrap();
    let now = chrono::Utc::now();
    let zone = crate::display_time::Zone::from_setting("Europe/Oslo");
    let values =
        crate::handlers::settings_hub::hub_values(&app.db, &dir.path().join("none"), &zone, now)
            .await;
    assert_eq!(values.time_rules.as_deref(), Some("No rules"));
    assert_eq!(values.web_filter.as_deref(), Some("No lists"));
    assert_eq!(values.blocked_today.as_deref(), Some("None today"));
    assert_eq!(values.backups, None, "no backup directory");

    // The newest backup zip by its time; other files don't count, however new.
    let day = std::time::Duration::from_secs(86_400);
    let made = std::time::SystemTime::now();
    let put = |name: &str, age: std::time::Duration| -> std::time::SystemTime {
        let path = dir.path().join(name);
        std::fs::write(&path, b"x").unwrap();
        let time = made - age;
        std::fs::File::options()
            .write(true)
            .open(&path)
            .unwrap()
            .set_modified(time)
            .unwrap();
        time
    };
    put("backup-20260904-030000.zip", day * 40);
    let newest = put("backup-20261010-030000.zip", day * 3);
    put("notes.txt", std::time::Duration::ZERO);
    put("backup-20261013-030000.zip.part", std::time::Duration::ZERO);
    let values = crate::handlers::settings_hub::hub_values(&app.db, dir.path(), &zone, now).await;
    let expected = crate::handlers::settings_hub::backup_label(
        &zone,
        chrono::DateTime::<chrono::Utc>::from(newest),
        now,
    );
    assert!(!expected.starts_with("Today"), "{expected}");
    assert_eq!(values.backups.as_deref(), Some(expected.as_str()));
}

/// The head-partial check walks subfolders (M8), and skips `partials/`.
#[test]
fn template_files_walk_subfolders_but_not_partials() {
    let dir = tempfile::tempdir().unwrap();
    for file in [
        "a.html",
        "device/b.html",
        "device/deeper/c.html",
        "partials/p.html",
        "sw.js",
    ] {
        let path = dir.path().join(file);
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        std::fs::write(path, "").unwrap();
    }
    let found: Vec<String> = super::device_api::template_files_in(dir.path())
        .iter()
        .map(|p| {
            p.strip_prefix(dir.path())
                .unwrap()
                .to_string_lossy()
                .replace('\\', "/")
        })
        .collect();
    assert_eq!(found, ["a.html", "device/b.html", "device/deeper/c.html"]);
}

/// The hub never waits for the network (M3): its module names no client or remote, its
/// handler reads only the database, and opening it fetches nothing.
#[tokio::test]
async fn the_settings_hub_makes_no_network_call() {
    let source = std::fs::read_to_string("src/handlers/settings_hub.rs").unwrap();
    for word in [
        "reqwest",
        "system_update",
        "music_fetch",
        "storytel",
        "github",
        "http://",
        "https://",
        "tokio::net",
    ] {
        assert!(!source.contains(word), "settings_hub.rs names {word}");
    }
    let uses: Vec<&str> = source
        .match_indices("state.")
        .map(|(i, _)| &source[i..i + 14])
        .collect();
    assert!(
        uses.iter()
            // Design 129: the attestation list's age, in memory (`state.device_keys.status`).
            .all(|u| u.starts_with("state.db") || *u == "state.data_dir" || *u == "state.device_k"),
        "the hub reads only state.db, the backups in state.data_dir and the key list's age: {uses:?}"
    );

    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let res = app.get_page("/settings", &cookie).await;
    assert_eq!(res.status, StatusCode::OK);
    assert!(app.fetch.requests.lock().unwrap().is_empty());
    assert!(app.fetch.calls.lock().unwrap().is_empty());
}

/// The tabs' landing pages open on the tab's band (design 84, F2b): main's first child, with the
/// round mark, the page's name - its only `<h1>` - and the page's actions, the bell last (Devices
/// and Apps: "+" before it). No brand bar, no brand row, no grey title bar and no back link.
#[tokio::test]
async fn the_tab_pages_open_on_their_large_title() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    app.enrolled_device("Anna").await;
    let ring_start = regex::Regex::new(r#"<path d="(M[^l]+)l"#).unwrap();
    for (page, title, add) in [
        ("/devices", "Devices", Some("/devices/new")),
        ("/apps", "Apps", Some("/apps/tracked/new")),
        ("/devices/locate", "Locate", None),
        ("/music", "Music", None),
        ("/settings", "Settings", None),
    ] {
        let html = app.get_page(page, &cookie).await.text();
        assert!(
            !html.contains("class=\"app-header\""),
            "{page}: the brand bar"
        );
        assert!(!html.contains("class=\"brand\""), "{page}");
        // The old tops are gone from every tab: the grey title bar, Devices' brand row and its word.
        for old in ["title-bar", "vibb-brand", "vibb-word", "vibb-mark"] {
            assert!(!html.contains(old), "{page}: {old}");
        }
        // Nor the old hand-drawn rings (perfect circles, not the art).
        assert!(!html.contains("<circle r=\"25\""), "{page}");
        assert!(!html.contains("class=\"nav-back\""), "{page}");
        // The band is main's first child, on every tab the same.
        let main = &html[html.find("<main class=\"container").unwrap()..];
        let main = &main[main.find('>').unwrap() + 1..];
        assert!(
            main.trim_start()
                .starts_with("<header class=\"band band-tab\">"),
            "{page}: something before the band"
        );
        let band = &main[..main.find("</header>").unwrap()];
        // Its mark is the app icon's own art (the user, 2026-10-22: the hand-drawn rings were "not the
        // right icon"): the lock screen's rings at rest in icon-192.png's frame, straight on the band - no
        // tile. Inline, so it is in the first frame; an <img> blanked on every load (2026-11-12).
        assert!(
            band.contains(
                "<svg class=\"band-mark\" viewBox=\"-28 -28 56 56\" width=\"36\" height=\"36\" aria-hidden=\"true\" focusable=\"false\">"
            ),
            "{page}: the mark"
        );
        assert!(!band.contains("<img"), "{page}: an <img> on the band");
        // The art's four rings (each starts at its radius on the right, as vibb_breath.html's) in its
        // peach and the cream core, cut to a small part of the page (every other point, to 0.1).
        let mark = &band[band.find("<svg class=\"band-mark\"").unwrap()..];
        let mark = &mark[..mark.find("</svg>").unwrap()];
        let starts: Vec<&str> = ring_start
            .captures_iter(mark)
            .map(|c| c.get(1).unwrap().as_str())
            .collect();
        assert_eq!(
            starts,
            ["M25.1 0", "M19.6 0", "M14.4 0", "M9.4 0"],
            "{page}"
        );
        assert!(mark.contains("<g fill=\"none\" stroke=\"#f0a884\" stroke-width=\"2.6\">"));
        assert!(
            mark.ends_with("</g><circle r=\"4.3\" fill=\"#fbe4dc\"/>"),
            "{page}"
        );
        assert!(
            mark.len() < 3000,
            "{page}: the mark is {} bytes",
            mark.len()
        );
        assert!(
            band.contains(&format!("<h1 class=\"page-title\">{title}</h1>")),
            "{page}: no title on the band"
        );
        assert_eq!(html.matches("<h1").count(), 1, "{page}: one <h1>");
        // The bell is the band's last action and the page's only bell (the user, 2026-10-20: it
        // must not move between tabs; a page's own action goes before it).
        let last = &band[band.rfind("class=\"title-action").expect("an action")..];
        assert!(
            last.starts_with("class=\"title-action title-bell\""),
            "{page}: the bell is not last: {last}"
        );
        assert_eq!(html.matches("title-bell").count(), 1, "{page}: one bell");
        // The status bar is night on every page, in both schemes (the user, 2026-10-22): one
        // theme-color, and the installed iPhone app's status bar style is `default` (iOS 27,
        // 2026-11-10) - an old Safari's is swapped in by the server
        // (`a_safari_26_gets_the_translucent_bar`).
        let themes: Vec<&str> = html
            .lines()
            .map(str::trim)
            .filter(|line| line.starts_with("<meta name=\"theme-color\""))
            .collect();
        assert_eq!(
            themes,
            ["<meta name=\"theme-color\" content=\"#0C0C14\">"],
            "{page}: theme-color"
        );
        assert!(
            html.contains(
                "<meta name=\"apple-mobile-web-app-status-bar-style\" content=\"default\">"
            ) && !html.contains("black-translucent"),
            "{page}: the status bar"
        );
        if let Some(href) = add {
            assert!(
                band.contains(&format!("href=\"{href}\"")) && band.contains("aria-label=\"Add "),
                "{page}: the band's +"
            );
        }
    }
}

/// The installed iPhone app's status bar by Safari's version (2026-11-10, `status_bar`): the page
/// Safari 26 loads says `black-translucent` - signed in or not -, Safari 27's and one without a
/// User-Agent keep head.html's `default`; every page varies by the User-Agent. Anything that isn't a
/// page passes as it is: a static file byte for byte, the event stream unbuffered. A POST's own page
/// goes through both rewrites (`mark_post_answer`). The rewritten page's length is
/// `status_bar::tests::a_rewritten_page_never_keeps_its_old_length`.
#[tokio::test]
async fn a_safari_26_gets_the_translucent_bar() {
    use axum::body::Body;
    use axum::http::{Request, header};
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let safari = |major: u32| {
        format!(
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_6 like Mac OS X) AppleWebKit/605.1.15 \
             (KHTML, like Gecko) Version/{major}.1 Mobile/15E148 Safari/604.1"
        )
    };
    let bar = |style: &str| {
        format!("<meta name=\"apple-mobile-web-app-status-bar-style\" content=\"{style}\">")
    };
    for (uri, ua, style) in [
        ("/login", Some(safari(26)), "black-translucent"),
        ("/devices", Some(safari(26)), "black-translucent"),
        ("/login", Some(safari(27)), "default"),
        ("/login", None, "default"),
    ] {
        let mut request = Request::builder().uri(uri);
        if uri != "/login" {
            request = request.header(header::COOKIE, &cookie);
        }
        if let Some(ua) = &ua {
            request = request.header(header::USER_AGENT, ua);
        }
        let res = app.send(request.body(Body::empty()).unwrap()).await;
        assert_eq!(res.status, StatusCode::OK, "{uri}");
        let html = res.text();
        assert_eq!(
            html.matches("apple-mobile-web-app-status-bar-style")
                .count(),
            1
        );
        assert!(html.contains(&bar(style)), "{uri} {ua:?}: {style}");
        assert!(
            res.headers
                .get_all(header::VARY)
                .iter()
                .any(|v| v == "User-Agent"),
            "{uri}"
        );
    }
    // The stylesheet: an old Safari gets the bytes any browser gets, and no `Vary: User-Agent`.
    let plain = app
        .send(
            Request::builder()
                .uri("/static/style.css")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
    let css = app
        .send(
            Request::builder()
                .uri("/static/style.css")
                .header(header::USER_AGENT, safari(26))
                .body(Body::empty())
                .unwrap(),
        )
        .await;
    assert_eq!(css.status, StatusCode::OK);
    assert!(!css.body.is_empty() && css.body == plain.body);
    assert!(
        !css.headers
            .get_all(header::VARY)
            .iter()
            .any(|v| v == "User-Agent")
    );
    // The event stream is never read whole: it answers at once, and a nudge arrives as its first chunk.
    let (id, token) = app.enrolled_device("phone").await;
    let moment = std::time::Duration::from_secs(5);
    let stream = tokio::time::timeout(
        moment,
        app.call_via(
            &app.router,
            super::LOOPBACK_PEER,
            Request::builder()
                .uri("/api/devices/commands/stream")
                .header(header::AUTHORIZATION, format!("Bearer {token}"))
                .header(header::USER_AGENT, safari(26))
                .body(Body::empty())
                .unwrap(),
        ),
    )
    .await
    .expect("the event stream was held back");
    assert_eq!(stream.headers()[header::CONTENT_TYPE], "text/event-stream");
    let mut events = stream.into_body();
    app.state.command_notify.send(id).unwrap();
    let first = tokio::time::timeout(moment, http_body_util::BodyExt::frame(&mut events))
        .await
        .expect("the event stream's first chunk was held back")
        .expect("the stream ended")
        .unwrap();
    assert_eq!(first.into_data().unwrap(), "data: command\n\n", "the nudge");
    // A POST's own page (a wrong password's sign-in page) is marked and carries the old Safari's bar.
    let wrong = app
        .send(
            Request::builder()
                .method(Method::POST)
                .uri("/login")
                .header(header::CONTENT_TYPE, "application/x-www-form-urlencoded")
                .header(header::USER_AGENT, safari(26))
                .body(Body::from("username=parent&password=not+the+password"))
                .unwrap(),
        )
        .await;
    let html = wrong.text();
    assert!(
        html.contains("<body data-post-answer") && html.contains(&bar("black-translucent")),
        "{}: {html}",
        wrong.status
    );
}

/// A save never jumps to the top (§5.1.4, the browser pass of 2026-10-14): on every page of the
/// PWA - with a phone that has apps, a contact, a rule, a catalog app and a music entry, so the
/// row forms render too - every form's action names the form's own group, which is also where its
/// redirect lands (each area's redirect table posts its forms); only the forms that leave the page
/// have none (`settings_pages::check_forms`).
#[tokio::test]
async fn every_form_on_every_page_lands_on_its_own_group() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("Anna").await;
    let (not_set_up, _) = app.create_device("Ola").await;
    super::app_display::report_installed(&app, &token, &["org.example.one", "org.example.two"])
        .await;
    let entry = super::music::add_own(&app, &cookie, "Bilturen").await;
    // Spotify (design 26c): an app, a child's login bound to Anna's phone (Device › Music's
    // Spotify group, Web Filter's notes and the override mark on a blocked Spotify host), a
    // Spotify entry, and the Spotify page itself.
    let account = super::music_spotify::listing::ready(&app).await;
    sqlx::query("UPDATE device_policy SET music_spotify_account = ? WHERE device_id = ?")
        .bind(account)
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO dns_custom_domains (domain, list_type, device_id) VALUES ('spotify.com', 'block', ?)",
    )
    .bind(id)
    .execute(&app.db)
    .await
    .unwrap();
    let spotify_entry = super::music_spotify::listing::entry(
        &app,
        "playlist",
        super::music_spotify::listing::PLAYLIST,
    )
    .await;
    for (path, fields) in [
        (
            format!("/devices/{id}/contacts"),
            [
                vec![("name", "Mamma"), ("number", "91234567")],
                super::ADD_CONTACT_ALL_ON.to_vec(),
            ]
            .concat(),
        ),
        (
            "/schedules/rules".to_string(),
            vec![("scope", ""), ("name", "Skole"), ("kind", "school")],
        ),
        (
            format!("/schedules/rules?device={id}"),
            vec![("scope", "1"), ("name", "Egen"), ("kind", "custom")],
        ),
        (
            "/apps/tracked/new".to_string(),
            vec![("name", "Notes"), ("source_type", "manual")],
        ),
    ] {
        let res = app
            .request_form(Method::POST, &path, Some(&cookie), &fields)
            .await;
        assert!(res.status.is_redirection(), "{path}: {}", res.text());
    }
    // A zone (design 64, code QA Q-3): Locate's #zones with Locate Regularly (a new phone is in
    // Only when asked), and the zone's two pages.
    super::zones::insert_zone(&app, id, "Home", 59.9139, 10.7522, 150).await;
    // Design 77 step 4: messages waiting (a stranger, a sender name, an emergency number), a blocked one and a listed
    // name, so the Calls page's held rows, Delete Everything Waiting and the names card render every form.
    let now_ms = chrono::Utc::now().timestamp_millis();
    for (n, class, sender, state) in [
        (1, "number", "+4790000099", "held"),
        (2, "alphanumeric", "DNB", "held"),
        (3, "short", "113", "held"),
        (4, "malformed", "", "blocked"),
    ] {
        sqlx::query(
            "INSERT INTO device_sms_held (device_id, held_id, at, kind, sender_class, sender, expires_at, state) \
             VALUES (?, ?, ?, 'sms', ?, ?, ?, ?)",
        )
        .bind(id)
        .bind(format!("{n:032x}"))
        .bind(now_ms - 60_000)
        .bind(class)
        .bind(sender)
        .bind(now_ms + 3_600_000)
        .bind(state)
        .execute(&app.db)
        .await
        .unwrap();
    }
    sqlx::query(
        "INSERT INTO device_sms_names (device_id, name, fold) VALUES (?, 'Posten', 'posten')",
    )
    .bind(id)
    .execute(&app.db)
    .await
    .unwrap();
    // Anna's bedtime (design 66), so its page shows Remove Bedtime...; Ola's opens as a new one.
    sqlx::query(
        "INSERT INTO time_rules (device_id, name, kind, calls_allowed, days_json, bedtime) \
         VALUES (?, 'Bedtime', 'bedtime', 1, ?, 1)",
    )
    .bind(id)
    .bind(serde_json::to_string(&vec![serde_json::json!({"start": 1260, "end": 420}); 7]).unwrap())
    .execute(&app.db)
    .await
    .unwrap();
    // Dagen (design 69): a reported calendar, a saved one gone from the phone, and a rule, so every form renders.
    sqlx::query(
        "UPDATE devices SET calendar_report = '{\"readable\":true,\"calendars\":[{\"key\":\"9f3a61c2d84be705\",\
         \"account_type\":\"at.bitfire.icsdroid\",\"name\":\"Skolen\",\"source\":null,\"access_level\":200}],\
         \"rules_skipped\":[]}' WHERE id = ?",
    )
    .bind(id)
    .execute(&app.db)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO device_calendars (device_id, calendar_key, shown) VALUES (?, 'c04e7b19a2f6d853', 0)",
    )
    .bind(id)
    .execute(&app.db)
    .await
    .unwrap();
    for _ in 0..2 {
        sqlx::query(
            "INSERT INTO device_calendar_rules (device_id, sort_order, field, match_kind, pattern, action) \
             VALUES (?, 1, 'title', 'contains', 'x', 'hide')",
        )
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    }
    // Design 72: a calendar link and a CalDAV account, so the Calendar page's rows and their own pages render.
    app.fetch.answer(
        "https://skole.example.no/k.ics",
        200,
        "BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n",
    );
    let link = crate::calendar_feeds::add(
        &app.state,
        id,
        "https://skole.example.no/k.ics",
        "Skolen",
        chrono::Utc::now(),
    )
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO caldav_accounts (server_url, username, password_sealed, password_nonce, password_key_fp, \
         hosts, principal, calendars_json, state, owner_device_id) VALUES ('https://dav.example.net/', 'forelder', x'00', x'00', '', \
         '[\"dav.example.net\"]', '/p/', \
         '[{\"id\":\"0123456789abcdef\",\"href\":\"https://dav.example.net/c/hjem/\",\"name\":\"Hjem\"}]', 'ok', ?)",
    )
    .bind(id)
    .execute(&app.db)
    .await
    .unwrap();
    // Design 136: a shared account seen from another phone, and a shared one no phone owns.
    for (user, owner) in [("forelder2", Some(id)), ("forelder3", None)] {
        sqlx::query(
            "INSERT INTO caldav_accounts (server_url, username, password_sealed, password_nonce, password_key_fp, \
             hosts, principal, calendars_json, state, owner_device_id, shared) \
             VALUES ('https://dav.example.net/', ?, x'00', x'00', '', '[\"dav.example.net\"]', '/p/', '[]', 'ok', ?, 1)",
        )
        .bind(user)
        .bind(owner)
        .execute(&app.db)
        .await
        .unwrap();
    }
    let mut pages = vec![
        format!("/devices/{id}/calendar/add"),
        format!("/devices/{id}/calendar/add?kind=caldav"),
        format!("/devices/{id}/calendar/links/{link}"),
        format!("/devices/{id}/calendar/caldav/1"),
        format!("/devices/{id}/calendar/caldav/2"),
        format!("/devices/{not_set_up}/calendar/caldav/2"),
        format!("/devices/{id}/calendar/caldav/3"),
        format!("/devices/{id}/calendar/rules/new"),
        format!("/devices/{id}/calendar/rules/1"),
        format!("/devices/{id}/bedtime"),
        format!("/devices/{not_set_up}/bedtime"),
        // Design 135: the family's zones and a zone's editor.
        "/zones".to_string(),
        format!("/zones/new?device={id}"),
        "/zones/1".to_string(),
        "/devices".to_string(),
        "/devices/new".to_string(),
        "/apps".to_string(),
        "/apps/tracked/new".to_string(),
        "/apps/tracked/1".to_string(),
        "/devices/locate".to_string(),
        format!("/devices/locate?device={id}"),
        // Design 88: Locate's rows' pages.
        format!("/devices/{id}/zones"),
        format!("/devices/{id}/find"),
        format!("/devices/{id}/location-settings"),
        "/music".to_string(),
        "/music?edit=1".to_string(),
        format!("/music/entries/{entry}"),
        format!("/music/entries/{spotify_entry}"),
        "/music/spotify".to_string(),
        "/music/settings".to_string(),
        "/music/categories".to_string(),
        "/music/import".to_string(),
        "/settings".to_string(),
        "/schedules".to_string(),
        "/schedules/screen-time".to_string(),
        "/schedules/rules/new".to_string(),
        "/schedules/rules/1".to_string(),
        "/schedules/rules/2".to_string(),
        "/dns".to_string(),
        "/dns/log".to_string(),
        "/wallpapers".to_string(),
        "/settings/provisioning".to_string(),
        "/account".to_string(),
        "/security".to_string(),
        "/backups".to_string(),
        "/notifications".to_string(),
    ];
    for phone in [id, not_set_up] {
        for section in [
            Section::Summary,
            Section::Calls,
            Section::Apps,
            Section::Music,
            Section::Time,
            Section::ScreenTime,
            Section::Calendar,
            Section::Lock,
            Section::Home,
            Section::Filter,
            Section::About,
            Section::Advanced,
        ] {
            pages.push(device_page(phone, section));
        }
        pages.push(format!("/devices/{phone}/activity"));
        pages.push(format!("/devices/{phone}/provision"));
    }
    // The Spotify parts are on the pages the loop checks.
    for (page, part) in [
        (
            device_page(id, Section::Music),
            format!("action=\"/devices/{id}/music/spotify#music-spotify\""),
        ),
        (
            device_page(id, Section::Filter),
            "data-spotify-override".to_string(),
        ),
        (
            "/music/spotify".to_string(),
            "action=\"/music/spotify/add#add\"".to_string(),
        ),
        (
            format!("/music/entries/{spotify_entry}"),
            "data-hint=\"spotify-order\"".to_string(),
        ),
    ] {
        let html = app.get_page(&page, &cookie).await.text();
        assert!(html.contains(&part), "{page} has no {part}");
    }
    let zones = app
        .get_page(&format!("/devices/{id}/zones"), &cookie)
        .await
        .text();
    assert!(zones.contains(&format!("action=\"/devices/{id}/location-policy#zones\"")));
    let mut forms = 0;
    for page in pages {
        let res = app.get_page(&page, &cookie).await;
        assert_eq!(res.status, StatusCode::OK, "{page}");
        let html = res.text();
        super::settings_pages::check_forms(&page, &html);
        forms += html.matches("<form").count();
    }
    // A floor, not a count: some forms show only at certain times of day (a rule in force, a
    // pause), so the number moves (149 in CI one morning). Every form found is checked above.
    assert!(forms > 120, "{forms} forms checked");
}

/// Where `style.css` breaks the shape every browser on the floor reads the same way (§5.7: no CSS
/// nesting): a `{` while a declaration block is open, a `}` with nothing open, a block, comment or
/// string still open at the end. A tiny tokenizer (comments, strings, braces), not a parser. One
/// lost `}` once turned the last 160 lines into nested rules that never applied (the browser pass
/// of 2026-10-14, Finding 1).
fn css_shape_error(css: &str) -> Option<String> {
    // The at-rules whose block holds rules; every other block holds declarations.
    const RULE_LISTS: [&str; 6] = [
        "@media",
        "@supports",
        "@keyframes",
        "@-webkit-keyframes",
        "@container",
        "@layer",
    ];
    let line = |at: usize| css[..at].matches('\n').count() + 1;
    // Each open block: whether it holds declarations, and the line it opened on.
    let mut open: Vec<(bool, usize)> = Vec::new();
    let mut prelude = String::new();
    let bytes = css.as_bytes();
    let mut at = 0;
    while at < bytes.len() {
        let c = bytes[at];
        match c {
            b'/' if bytes.get(at + 1) == Some(&b'*') => {
                let Some(end) = css[at + 2..].find("*/") else {
                    return Some(format!("line {}: a comment is never closed", line(at)));
                };
                at += 2 + end + 2;
                continue;
            }
            b'"' | b'\'' => {
                let start = at;
                at += 1;
                loop {
                    match bytes.get(at) {
                        Some(b'\\') => at += 2,
                        Some(&q) if q == c => break,
                        Some(b'\n') | None => {
                            return Some(format!("line {}: a string is never closed", line(start)));
                        }
                        Some(_) => at += 1,
                    }
                }
                prelude.push_str(&css[start..=at]);
            }
            b'{' => {
                if let Some(&(true, opened)) = open.last() {
                    return Some(format!(
                        "line {}: `{}` opens a rule inside the declaration block of line {opened} \
                         (a missing `}}`?)",
                        line(at),
                        prelude.trim()
                    ));
                }
                // The at-rule's name ends at a space or a `(`: `@media(min-width: 600px)` is valid.
                let head = prelude.trim_start();
                let name = &head[..head
                    .find(|c: char| c.is_whitespace() || c == '(')
                    .unwrap_or(head.len())];
                open.push((!RULE_LISTS.contains(&name), line(at)));
                prelude.clear();
            }
            b'}' => {
                if open.pop().is_none() {
                    return Some(format!("line {}: a `}}` with no block open", line(at)));
                }
                prelude.clear();
            }
            b';' => prelude.clear(),
            _ => {
                let len = css[at..].chars().next().map_or(1, char::len_utf8);
                prelude.push_str(&css[at..at + len]);
                at += len;
                continue;
            }
        }
        at += 1;
    }
    open.last()
        .map(|(_, opened)| format!("the block of line {opened} is never closed"))
}

#[test]
fn style_css_has_the_shape_browsers_read() {
    let css = std::fs::read_to_string("static/style.css").unwrap();
    assert_eq!(css_shape_error(&css), None);

    // The guard catches what it is for, and reads comments and strings as what they are.
    let fine = "@media (x) {\n a { content: \"}{\"; /* } { */ }\n}\n@font-face { src: url('a;b') }";
    assert_eq!(css_shape_error(fine), None);
    // Valid CSS it must not flag (qa-browser-fixes-code N1): an at-rule's condition with no space
    // before it, and the other at-rules that hold rules.
    for fine in [
        "@media(min-width: 600px) { a { b: c } }",
        "@supports(display: grid) { a { b: c } }",
        "@container card (min-width: 400px) { a { b: c } }",
        "@layer base { a { b: c } }\n@layer base, extra;",
    ] {
        assert_eq!(css_shape_error(fine), None, "{fine}");
    }
    let lost_brace =
        ".a {\n    padding-left: 64px;\n\n/* step 14 */\n.b,\n.c {\n    margin: 0;\n}\n";
    assert_eq!(
        css_shape_error(lost_brace).as_deref(),
        Some(
            "line 6: `.b,\n.c` opens a rule inside the declaration block of line 1 \
             (a missing `}`?)"
        )
    );
    for (css, error) in [
        ("a { b: c; }\n}", "line 2: a `}` with no block open"),
        (
            "@media (x) {\n a { b: c; }\n",
            "the block of line 1 is never closed",
        ),
        ("a { content: \"x }", "line 1: a string is never closed"),
        ("a { b: c } /* x", "line 1: a comment is never closed"),
    ] {
        assert_eq!(css_shape_error(css).as_deref(), Some(error), "{css}");
    }
}

/// Design 43, the app shell: the document doesn't scroll, `main.container` does, and nothing is
/// positioned against the viewport (an iOS standalone app's stale viewport moved the fixed bar) but
/// the status bar's night strip, which iOS only counts when it is fixed (2026-11-10).
/// Double-tap zoom is off where it is tapped - the scroller and the bar, since a scroller resets
/// an inherited `touch-action` -, never on `*` (Leaflet's own rules win on the map).
#[test]
fn the_app_shell_scrolls_main_not_the_document() {
    let mut css = std::fs::read_to_string("static/style.css").unwrap();
    while let Some(start) = css.find("/*") {
        let end = css[start..].find("*/").map_or(css.len(), |e| start + e + 2);
        css.replace_range(start..end, " ");
    }
    // The declarations of the first top-level rule for exactly `selector`.
    let block = |selector: &str| -> String {
        let open = format!("\n{selector} {{");
        let at = css
            .find(&open)
            .unwrap_or_else(|| panic!("no rule {selector}"))
            + open.len();
        let end = css[at..].find('}').unwrap() + at;
        css[at..end]
            .split_whitespace()
            .collect::<Vec<_>>()
            .join(" ")
    };
    let compact: String = css.split_whitespace().collect();
    assert_eq!(
        compact.matches("position:fixed").count(),
        1,
        "a fixed box besides the status bar's strip"
    );
    let body = block("body");
    for needle in [
        "height: 100vh; height: 100dvh;",
        "overflow: hidden;",
        "flex-direction: column;",
    ] {
        assert!(body.contains(needle), "body: {needle} in {body}");
    }
    assert!(
        !body.contains("min-height"),
        "never taller than the screen: {body}"
    );
    let main = block(".container");
    for needle in [
        "flex: 1 1 auto;",
        "min-height: 0;",
        "overflow-y: auto;",
        "touch-action: manipulation;",
    ] {
        assert!(main.contains(needle), ".container: {needle} in {main}");
    }
    assert!(
        !main.contains("max-width"),
        "the scroller spans the window: {main}"
    );
    // Design 103-16: swap.js alone keeps the place over a refresh in place.
    assert!(main.contains("overflow-anchor: none;"), "{main}");
    // Design 103 §4: every row line is one rule's `::before` - a 1 px line, scaled to half on 2x+ screens by one block
    // after every list's rule; a list's own rule sets only its `left`, and no 0.5 px row border is left.
    let base_at = css
        .find("\n.group > .row ~ .row::before,")
        .expect("the hairlines' base rule");
    let base_open = css[base_at..].find('{').unwrap() + base_at;
    let base = &css[base_at..base_open];
    let base_body: String = css[base_open + 1..base_open + css[base_open..].find('}').unwrap()]
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    assert_eq!(
        base_body,
        "content: \"\"; position: absolute; top: 0; right: 0; pointer-events: none; \
         border-top: 1px solid var(--sep-light);"
    );
    let selectors: Vec<&str> = base
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .collect();
    assert!(selectors.len() >= 17, "{selectors:?}");
    let scaled_at = css
        .rfind("@media (-webkit-min-device-pixel-ratio: 2), (min-resolution: 2dppx)")
        .expect("the 2dppx block");
    let scaled_end = scaled_at + css[scaled_at..].find("}\n}").unwrap();
    let scaled: String = css[scaled_at..scaled_end]
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    for needle in [
        "border-top: 0;",
        "height: 1px;",
        "background: var(--sep);",
        "transform: scaleY(0.5);",
        "transform-origin: 0 0;",
    ] {
        assert!(scaled.contains(needle), "2dppx: {needle} in {scaled}");
    }
    for selector in &selectors {
        assert!(scaled.contains(selector), "2dppx block lacks {selector}");
        // Every rule naming this hairline (a list's own) comes before the block and sets no border.
        let mut from = 0;
        while let Some(at) = css[from..].find(selector).map(|a| a + from) {
            from = at + selector.len();
            if at > scaled_at {
                continue;
            }
            let open = css[at..].find('{').unwrap() + at;
            let body = &css[open..open + css[open..].find('}').unwrap()];
            if at != base_at + css[base_at..].find(selector).unwrap() {
                assert!(
                    !body.contains("border-top"),
                    "{selector}: border-top in a list's rule: {body}"
                );
            }
        }
    }
    // The one 0.5 px border left is `.all-show`'s, inside a Leaflet popup (not a row line).
    assert_eq!(
        compact.matches("border-top:0.5px").count()
            + compact.matches("border-top-width:0.5px").count(),
        1,
        "a 0.5 px row border"
    );
    assert!(
        compact.contains(".all-show{display:block;margin-top:8px;padding-top:8px;border-top:0.5px")
    );
    // Main has no padding of its own (design 84): the band and the sheet inside it take the column
    // and every inset. The band is main's first child and scrolls away with the page; an editor's
    // is the body's child beside main (.band-fixed keeps its height) - a block, never fixed or
    // sticky. Its top is the status bar's room: 8 px under the inset, never less than the night
    // strip - 12 px in the installed app on iOS 27, where the inset is 0 (the user's pick on the
    // iPhone, 2026-11-10).
    assert!(main.contains("padding: 0;"), "{main}");
    let band = block(".band");
    assert!(
        band.contains("padding: var(--band-top) ") && !band.contains("position"),
        "{band}"
    );
    // What an iOS bounce shows past the content's ends is the scroller's own ground, never the
    // content's ink (the user's iPhone, 2026-11-11: the band's border-image outset painted nothing
    // there, a light field showed): night in main's top half, the page's ground in its bottom half,
    // and the sheet takes the rest of main's height, so nothing else ever shows it.
    assert!(!compact.contains("border-image:"), "the old outset");
    assert_eq!(
        block(".container:not(.container-fixed)"),
        "display: flex; flex-direction: column; \
         background: linear-gradient(var(--night) 50%, var(--bg) 50%);"
    );
    assert_eq!(block(".container > .sheet"), "flex: 1 0 auto;");
    // Design 101, 3a (the user, 2026-11-16): the summary's sheet starts where every other page's does (no gap of its
    // own: the phone's pages keep the sheet's edge in place). The picture lies in a layer over the band (z-index 9),
    // its top 13 px above the sheet's edge: -29 px from the content edge (border 1 + padding 15). And nothing that
    // holds the picture's sheet may be positioned: its panel and dim are placed against the body (the screen).
    assert!(!css.contains("\n.summary-sheet {"), "the summary's own gap");
    assert_eq!(
        block(".summary-sheet > .summary-head"),
        "margin-top: -29px;"
    );
    assert_eq!(block(".summary-sheet .pic-pick"), "z-index: 9;");
    for held in [".sheet", ".summary-head", ".avatar-edit"] {
        assert!(
            !block(held).contains("position"),
            "{held} must not be positioned (the picture sheet's containing block)"
        );
    }
    // main always has 1 px to scroll, so a short page's bounce is main's, never the document's.
    assert_eq!(
        block(".container:not(.container-fixed)::after"),
        "content: \"\"; flex: none; height: 1px;"
    );
    // Its last 22 px lie under the rounded top of the next box: the sheet, or an editor's main.
    assert!(band.contains("margin-bottom: -22px;"), "{band}");
    // A scrolling band lies over the sheet's top and the cap, night only outside the sheet's corners.
    let over = block(".container > .band");
    for needle in [
        "position: relative;",
        "z-index: 8;",
        "pointer-events: none;",
        "radial-gradient(circle at 100% 100%, transparent 22px, var(--night) 22.5px) left bottom / 22px 22px no-repeat,",
        "radial-gradient(circle at 0 100%, transparent 22px, var(--night) 22.5px) right bottom / 22px 22px no-repeat,",
        "linear-gradient(var(--night), var(--night)) left top / 100% calc(100% - 22px) no-repeat;",
    ] {
        assert!(over.contains(needle), "the band's foot: {needle} in {over}");
    }
    // Its contents take taps; the foot over the sheet's first box doesn't.
    assert_eq!(block(".container > .band > *"), "pointer-events: auto;");
    // The cap (the user's mockup, 2026-11-11): the sheet's rounded top stays under the status bar
    // once the band has gone - sticky in main, a pseudo-element (never the status bar's colour),
    // taking no room or tap, under the band. Not on an editor.
    let cap = block(".container:not(.container-fixed)::before");
    for needle in [
        "position: sticky;",
        "z-index: 7;",
        "top: var(--top-strip);",
        "box-sizing: border-box; height: 22px; margin-bottom: -22px;",
        "border-top: 1px solid transparent; border-radius: 22px 22px 0 0;",
        "box-shadow: 0 -50vh 0 50vh var(--night);",
        "pointer-events: none;",
    ] {
        assert!(cap.contains(needle), "the cap: {needle} in {cap}");
    }
    // Its edge (dark's hairline) only once main has scrolled: never alone above a bounced band.
    assert!(
        compact.contains(
            "@supports(animation-timeline:scroll()){.container:not(.container-fixed)::before{\
             animation:cap-edgelinearboth;animation-timeline:scroll();animation-range:0px1px;}}"
        ) && compact.contains("@keyframescap-edge{to{border-top-color:var(--band-edge);}}"),
        "the cap's edge"
    );
    // A row a #fragment's load focused wears no ring until a key moves (static/focus-mode.js).
    assert_eq!(block(".fragment-focus :target:focus"), "outline: none;");
    assert_eq!(block(".band-fixed"), "flex: none;");
    for under in [".sheet", ".container-fixed"] {
        let sheet = block(under);
        for needle in [
            "border-top: 1px solid var(--band-edge);",
            "border-radius: 22px 22px 0 0;",
            "background: var(--bg);",
        ] {
            assert!(sheet.contains(needle), "{under}: {needle} in {sheet}");
        }
        assert!(sheet.starts_with("padding: 15px "), "{under}: {sheet}");
    }
    // An editor's flash sticks inside `main`, and a sticky offset counts from inside the scroller's
    // padding: its `top: -15px` cancels exactly the 15 px of .container-fixed's top padding and its
    // own 15 px of padding give them back, so the line never moves. Change one, change the other.
    let editor = block(".editor-flash");
    for needle in [
        "position: sticky;",
        "top: -15px;",
        "margin-top: -15px;",
        "padding: 15px 0 8px;",
    ] {
        assert!(editor.contains(needle), "flash: {needle} in {editor}");
    }
    // The flash's negative margin stays inside its form: scroll-restore.js puts the form back at the
    // screen top it had, and a margin collapsing through the form would move that top by 15 px.
    assert_eq!(block(".container-fixed > form"), "display: flow-root;");
    // The bar floats over main's bottom (2026-10-22, the see-through bar): absolute in the body -
    // which is exactly the screen and never scrolls - never against the viewport, and main runs
    // under it with room below its last row for the bar, its 14 px and 16 px clear - the room is
    // the sheet's (an editor's main's) own bottom padding since design 84, and main's scroll-padding.
    assert!(
        body.contains("position: relative;"),
        "the bar's box: {body}"
    );
    let bar = block(".tab-bar");
    for needle in [
        "position: absolute;",
        "bottom: calc(14px + env(safe-area-inset-bottom, 0px));",
        "touch-action: manipulation;",
    ] {
        assert!(bar.contains(needle), ".tab-bar: {needle} in {bar}");
    }
    let room = "calc(var(--tab-bar-room) + env(safe-area-inset-bottom, 0px));";
    assert_eq!(
        block(".tab-bar ~ .container"),
        format!("scroll-padding-bottom: {room}")
    );
    for under in [
        ".tab-bar ~ .container > .sheet",
        ".tab-bar ~ .container-fixed",
    ] {
        assert_eq!(block(under), format!("padding-bottom: {room}"), "{under}");
    }
    let root = block(":root");
    // The bottom fade (2026-10-22, "like Nextcloud"): from 24 px above the bar's top to the ground
    // at the screen's edge, the whole width, absolute in the body between main and the bar, never
    // taking a tap; main leaves exactly that room under its last row, so the row clears the fade.
    assert!(
        root.contains("--tab-fade-above: 24px;")
            && root
                .contains("--tab-bar-room: calc(var(--tab-bar-h) + 14px + var(--tab-fade-above));"),
        "{root}"
    );
    assert_eq!(
        block(".tab-fade"),
        "position: absolute; z-index: 9; right: 0; bottom: 0; left: 0; \
         height: calc(var(--tab-bar-h) + 14px + var(--tab-fade-above) + env(safe-area-inset-bottom, 0px)); \
         background: linear-gradient(var(--bg-clear), var(--bg)); pointer-events: none;"
    );
    assert!(bar.contains("z-index: 10;"), "{bar}");
    let partial = std::fs::read_to_string("templates/partials/tab_bar.html").unwrap();
    assert!(
        partial.starts_with(
            "<div class=\"tab-fade\" aria-hidden=\"true\"></div>\n<nav class=\"tab-bar\""
        ),
        "the fade comes with the bar"
    );
    // The mark (the app icon) sits on the band with no tile behind it, the same on every tab.
    assert_eq!(
        block(".band-mark"),
        "flex: none; display: block; width: 36px; height: 36px; margin-right: 10px;"
    );
    assert!(!css.contains("--brand-tile"));
    // The old tops have no rule left: the grey title bar, Devices' brand row, the editors' bar.
    for old in [".title-bar", ".vibb-brand", ".vibb-mark", ".editor-bar"] {
        assert!(!css.contains(old), "{old}: the old top");
    }
    // Night behind the status bar on every page (the user, 2026-10-22; 2026-11-10): a real fixed
    // element - iOS takes the status area's colour and hides its top fade only from a fixed or
    // sticky box at the top edge, never a pseudo-element or an absolute box -, the top inset high,
    // over everything (the photo crop's veil is 3000), never taking a tap. In the installed iPhone
    // app it is at least 12 px, so it counts under the `default` bar too; anywhere else it is the
    // inset (nothing without one).
    assert_eq!(
        block(".top-strip"),
        "position: fixed; z-index: 4000; top: 0; left: 0; right: 0; height: var(--top-strip); \
         background: var(--night); pointer-events: none;"
    );
    // The old strip was a `body::before` rule; `.row-sheet-body::before` (the hairline) is not it.
    assert!(
        !css.lines().any(|line| {
            let line = line.trim_start();
            line.starts_with("body::before")
                || line.contains(", body::before")
                || line.contains(",body::before")
        }),
        "the old strip"
    );
    assert!(
        compact.contains(":root{--top-strip:env(safe-area-inset-top,0px);}")
            && compact.contains(
                "@media(display-mode:standalone){@supports(-webkit-touch-callout:none){\
                 :root{--top-strip:max(env(safe-area-inset-top,0px),12px);}\
                 html:not(.doc-scroll){background:var(--night);}}}"
            ),
        "the strip's height and the canvas"
    );
    // The installed iPhone app's canvas is night (2026-11-12): when WebKit loses the strip as the fixed top edge
    // (after a resume) iOS tints the status area's pocket with the canvas, which was the body's light ground. Not on
    // the pages that scroll the document - exactly the auth pages but /lock (night itself) mark their html
    // `doc-scroll`, with no `:has()` (iOS 14). And one frame off the night on a return (`static/top-strip.js`), so
    // WebKit sends the edge's colour again.
    assert_eq!(
        block(".top-strip.top-strip-nudge"),
        "background: #0C0C15; left: -1px;"
    );
    assert!(!css.contains(":has("), "no :has() on the browser floor");
    let head = std::fs::read_to_string("templates/partials/head.html").unwrap();
    assert!(head.contains("<script src=\"/static/top-strip.js?v=3\" defer></script>"));
    for path in super::device_api::template_files() {
        let text = std::fs::read_to_string(&path).unwrap();
        let auth = text.contains("<body class=\"auth-page");
        let lock = text.contains("<body class=\"auth-page lock-page\">");
        assert_eq!(
            text.contains("<html lang=\"{{ lang.code() }}\" class=\"doc-scroll\">"),
            auth && !lock,
            "{}: html.doc-scroll",
            path.display()
        );
    }
    // The installed app's shell is the layout viewport plus the inset: the screen under the
    // translucent bar (which iOS 26 reports the layout viewport short by), the page below the
    // `default` bar (where 100vh is still the screen) - never the strip's 12 px.
    assert!(
        compact.contains(
            "@media(display-mode:standalone){body{\
             height:min(100vh,calc(100%+env(safe-area-inset-top,0px)));}}"
        ),
        "the standalone shell"
    );
    // The sign-in pages' height and the lock page's centre follow the same shell.
    assert!(
        compact.contains(
            "@media(display-mode:standalone){.auth-page{\
             min-height:min(100vh,calc(100%+env(safe-area-inset-top,0px)));}}"
        ),
        "the standalone auth page"
    );
    assert!(
        compact.contains(
            "margin-top:max(0px,calc(min(100vh,calc(100dvh+env(safe-area-inset-top,0px)))/2\
             -var(--vibb-mark-size)/2-24px-var(--top-strip)));"
        ),
        "the standalone lock page's centre"
    );
    // A locked or hidden page hides every child of the body but the strip (iOS skips a hidden box).
    assert!(
        css.contains(
            "\nhtml.locked body > :not(.top-strip),\nhtml.veiled body > :not(.top-strip) \
             { visibility: hidden !important; }"
        ) && !css.contains("body > *"),
        "the veil"
    );
    assert!(editor.contains("z-index: 5;"), "{editor}");
    assert!(root.contains("--night: #0C0C14;"), "{root}");
    let manifest = std::fs::read_to_string("static/manifest.webmanifest").unwrap();
    assert!(
        manifest.contains("\"theme_color\": \"#0C0C14\""),
        "{manifest}"
    );
    assert!(!css.contains("\n* {\n    touch-action") && !body.contains("touch-action"));
    // The auth pages keep the document scroll.
    let auth = block(".auth-page");
    assert!(
        auth.contains("height: auto;") && auth.contains("overflow: visible;"),
        "{auth}"
    );
    // Every page has the shell's scroller, or is an auth page (body.auth-page, main.auth-card; the lock screen adds its
    // own classes to both - each matched as a whole class).
    let has_class = |text: &str, tag: &str, class: &str| {
        regex::Regex::new(&format!(r#"<{tag} class="([^"]*)""#))
            .unwrap()
            .captures(text)
            .is_some_and(|caps| caps[1].split_whitespace().any(|c| c == class))
    };
    let strip =
        regex::Regex::new(r#"\n<body[^>]*>\n<div class="top-strip" aria-hidden="true"></div>\n"#)
            .unwrap();
    for path in super::device_api::template_files() {
        let text = std::fs::read_to_string(&path).unwrap();
        if !text.contains("<body") {
            continue;
        }
        // The status bar's strip is the body's first element on every page, once.
        assert!(
            strip.is_match(&text) && text.matches("top-strip").count() == 1,
            "{}: the strip",
            path.display()
        );
        assert!(
            text.contains("<main class=\"container")
                || (has_class(&text, "body", "auth-page") && has_class(&text, "main", "auth-card")),
            "{} is neither in the shell nor an auth page",
            path.display()
        );
    }
}

/// The user's picks A and 3 (server round C, code QA Q-3): the filled buttons are the light peach with
/// night text (white on it was 2.6:1), `--strong` is gone, a tapped field drops the ring under
/// `pointer-focus` while its border takes the tint, a borderless one shows its underline, and every
/// page loads `focus-mode.js`.
#[test]
fn the_accent_rules_hold() {
    let mut css = std::fs::read_to_string("static/style.css").unwrap();
    while let Some(start) = css.find("/*") {
        let end = css[start..].find("*/").map_or(css.len(), |e| start + e + 2);
        css.replace_range(start..end, " ");
    }
    // The declarations of the first top-level rule whose selector list starts with `first`.
    let block = |first: &str| -> String {
        let at = css
            .find(&format!("\n{first}"))
            .unwrap_or_else(|| panic!("no rule {first}"));
        let open = css[at..].find('{').unwrap() + at + 1;
        let end = css[open..].find('}').unwrap() + open;
        css[open..end]
            .split_whitespace()
            .collect::<Vec<_>>()
            .join(" ")
    };
    let root = block(":root {");
    for token in [
        "--tint: #A64B25;",
        "--tint-fill: #E8895E;",
        "--tint-fill-hover: #E07A4C;",
        "--on-tint-fill: #0C0C14;",
        "--field-focus: #FFFFFF;",
        "--field-focus-line: #D9784C;",
    ] {
        assert!(root.contains(token), ":root: {token}");
    }
    // Design 103 D13 (a): the focused line's dark-mode peach.
    assert!(
        css.contains("--field-focus-line: #C08266;"),
        "dark --field-focus-line"
    );
    assert!(!css.contains("--strong"), "--strong is gone");
    for selector in ["button {", ".button-small {", ".act-strong {"] {
        let rule = block(selector);
        assert!(
            rule.contains("background: var(--tint-fill);")
                && rule.contains("color: var(--on-tint-fill);"),
            "{selector} {rule}"
        );
    }
    for selector in [
        "button:hover {",
        ".button-small:hover {",
        ".act-strong:hover {",
    ] {
        let rule = block(selector);
        assert!(
            rule.contains("background: var(--tint-fill-hover);")
                && rule.contains("color: var(--on-tint-fill);"),
            "{selector} {rule}"
        );
    }
    assert_eq!(
        block(".pointer-focus input:focus,"),
        "outline: none;",
        "a tapped field shows no ring"
    );
    // Design 103 §3: a tapped summary shows no ring either (Safari before 15.4).
    assert!(
        css.contains(".pointer-focus summary:focus {"),
        "summary in the pointer rule"
    );
    // Design 103 §5: 1 px of the lighter peach, no inset shadow.
    let field = block("input[type=\"text\"]:not(.row-input):focus,");
    for part in [
        "border-color: var(--field-focus-line);",
        "background-color: var(--field-focus);",
    ] {
        assert!(field.contains(part), "{part} in {field}");
    }
    assert!(!field.contains("box-shadow"), "no inset shadow: {field}");
    assert!(
        block("input.row-time:focus,")
            .contains("box-shadow: inset 0 0 0 1px var(--field-focus-line);"),
        "the day's small fields' 1 px"
    );
    assert!(
        block("input.row-input:focus,")
            .contains("box-shadow: inset 0 -1px 0 var(--field-focus-line);"),
        "a borderless field's underline"
    );
    // The keyboard keeps the ring: the :focus outline and the Safari-fallback reset stay.
    assert!(block("a:focus,").contains("outline: 2px solid var(--tint);"));
    let head = std::fs::read_to_string("templates/partials/head.html").unwrap();
    assert!(
        head.contains("<script src=\"/static/focus-mode.js?v="),
        "every page loads focus-mode.js"
    );
}

/// "dvh only after a vh fallback" (style.css's header; iOS 14, the floor, drops a `dvh` declaration
/// whole): every declaration with `dvh` follows the same property with `vh` in the same block.
#[test]
fn every_dvh_follows_a_vh_fallback() {
    fn missing(css: &str) -> Vec<String> {
        let mut text = css.to_string();
        while let Some(start) = text.find("/*") {
            let end = text[start..]
                .find("*/")
                .map_or(text.len(), |e| start + e + 2);
            text.replace_range(start..end, " ");
        }
        let parts: Vec<&str> = text.split([';', '{', '}']).map(str::trim).collect();
        let property = |decl: &str| decl.split(':').next().unwrap_or("").trim().to_string();
        (1..parts.len())
            .filter(|&i| parts[i].contains("dvh"))
            .filter(|&i| {
                let prev = parts[i - 1];
                property(prev) != property(parts[i]) || !prev.contains("vh") || prev.contains("dvh")
            })
            .map(|i| parts[i].to_string())
            .collect()
    }
    let css = std::fs::read_to_string("static/style.css").unwrap();
    assert!(css.contains("100dvh"), "the guard has something to check");
    assert_eq!(missing(&css), Vec::<String>::new());
    assert_eq!(
        missing("a {\n min-height: 100dvh;\n}"),
        ["min-height: 100dvh"]
    );
    assert_eq!(
        missing("a { height: 100vh; min-height: 100dvh }"),
        ["min-height: 100dvh"]
    );
    assert!(missing("a { min-height: 100vh; /* x */ min-height: 100dvh }").is_empty());
}

/// The class names a template's `class="..."` attributes use, with `{{ }}` and `{% %}` taken out:
/// `dot-{{ x }}` gives `dot-`, a dynamic prefix.
fn template_classes(html: &str) -> Vec<String> {
    let mut found = Vec::new();
    let mut rest = html;
    while let Some(at) = rest.find("class=\"") {
        rest = &rest[at + "class=\"".len()..];
        let Some(end) = rest.find('"') else { break };
        let mut value = rest[..end].to_string();
        for (open, close) in [("{{", "}}"), ("{%", "%}")] {
            while let Some(start) = value.find(open) {
                let stop = value[start..]
                    .find(close)
                    .map_or(value.len(), |e| start + e + close.len());
                value.replace_range(start..stop, " ");
            }
        }
        found.extend(value.split_whitespace().map(str::to_string));
        rest = &rest[end..];
    }
    found
}

/// Every `.class` named anywhere in `css` outside comments (a declaration's `url(a.svg)` adds
/// `svg`, which no template uses as a class - harmless).
fn css_classes(css: &str) -> std::collections::HashSet<String> {
    let mut text = String::new();
    let mut rest = css;
    while let Some(start) = rest.find("/*") {
        text.push_str(&rest[..start]);
        rest = rest[start..]
            .find("*/")
            .map_or("", |end| &rest[start + end + 2..]);
    }
    text.push_str(rest);
    text.match_indices('.')
        .filter(|(at, _)| {
            text.as_bytes()
                .get(at + 1)
                .is_some_and(|c| c.is_ascii_alphabetic())
        })
        .map(|(at, _)| {
            text[at + 1..]
                .chars()
                .take_while(|c| c.is_ascii_alphanumeric() || *c == '-' || *c == '_')
                .collect()
        })
        .collect()
}

/// Every class a template uses is defined in `style.css` (qa-26c-merge3-code L2): design 31's
/// clean-up deleted 36 classes, and a template keeping one would silently lose its style. The
/// allowlist holds the names that have no rule on purpose.
#[test]
fn every_class_a_template_uses_is_in_style_css() {
    const NO_RULE: [(&str, &str); 10] = [
        (
            "attention-",
            "a dynamic prefix (attention-{{ level }}): the levels have the rules",
        ),
        (
            "cal-",
            "a dynamic prefix (cal-{{ name }}): the eight calendar colours have the rules",
        ),
        (
            "dot-",
            "a dynamic prefix (dot-{{ state }}): dot-online, dot-away ... have the rules",
        ),
        (
            "music-status-",
            "a dynamic prefix (music-status-{{ kind }}): the kinds have the rules",
        ),
        (
            "state-",
            "a dynamic prefix (state-{{ state }}): state-online ... have the rules",
        ),
        (
            "tone-",
            "a dynamic prefix (tone-{{ tone }}): the tones have the rules",
        ),
        (
            "app-display-form",
            "a hook for static/app-display.js; styled as any form",
        ),
        (
            "app-row",
            "names the Apps tab's catalog rows; styled by .row",
        ),
        (
            "source-choice",
            "names the Add App source radios' wrapper; no style of its own",
        ),
        (
            "summary-more",
            "names the summary's group of Settings rows; styled by .group",
        ),
    ];
    let css = css_classes(&std::fs::read_to_string("static/style.css").unwrap());
    let mut missing = std::collections::BTreeSet::new();
    let mut dirs = vec![std::path::PathBuf::from("templates")];
    while let Some(dir) = dirs.pop() {
        for entry in std::fs::read_dir(&dir).unwrap() {
            let path = entry.unwrap().path();
            if path.is_dir() {
                dirs.push(path);
            } else if path.extension().is_some_and(|e| e == "html") {
                let html = std::fs::read_to_string(&path).unwrap();
                for class in template_classes(&html) {
                    if !css.contains(&class) && !NO_RULE.iter().any(|(name, _)| *name == class) {
                        missing.insert(format!("{class} ({})", path.display()));
                    }
                }
            }
        }
    }
    assert!(
        missing.is_empty(),
        "classes style.css doesn't define: {missing:?}"
    );
    // The allowlist holds only names that still have no rule.
    for (name, _) in NO_RULE {
        assert!(
            !css.contains(name),
            "{name} has a rule now: take it off the list"
        );
    }
    // The guard catches what it is for: .card went in the clean-up.
    assert_eq!(
        template_classes("<p class=\"row {% if x %}card{% endif %} dot-{{ s }}\">"),
        ["row", "card", "dot-"]
    );
    assert!(!css.contains("card"));
}

/// Pull down to refresh (2026-10-25): `static/pull-refresh.js` on the Devices list and a phone's
/// summary only - no template with a Leaflet map loads it, nor any other tab page.
#[tokio::test]
async fn pull_down_to_refresh_is_on_devices_and_the_summary_only() {
    const SCRIPT: &str =
        "<script src=\"/static/pull-refresh.js?v=5\" defer data-swap-ready></script>";
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("phone").await;
    for page in ["/devices".to_string(), device_page(id, Section::Summary)] {
        let html = app.get_page(&page, &cookie).await.text();
        assert_eq!(html.matches(SCRIPT).count(), 1, "{page}");
    }
    for page in ["/apps", "/music", "/settings", "/devices/locate"] {
        let html = app.get_page(page, &cookie).await.text();
        assert!(!html.contains("pull-refresh.js"), "{page}");
    }
    for entry in std::fs::read_dir("templates").unwrap() {
        let path = entry.unwrap().path();
        if path.extension().is_some_and(|e| e == "html") {
            let text = std::fs::read_to_string(&path).unwrap();
            let name = path.file_name().unwrap().to_string_lossy().to_string();
            let loads = text.contains("pull-refresh.js");
            assert!(!(loads && text.contains("leaflet")), "{name}: a map page");
            assert_eq!(
                loads,
                name == "devices_list.html" || name == "device_detail.html",
                "{name}"
            );
        }
    }
}

/// Saves in place (design 103 §2.5, §2.9): every `<script src>` in a template outside the head partial carries
/// `data-swap-ready` (its load pass runs again on `handy:swapped`, its listeners sit on nodes a save keeps) or is one
/// of the map pages' scripts, which keep a real reload (D6) - so a new page script fails safe, as a reload. The head
/// partial's own scripts are `static/swap.js`'s `HEAD_SCRIPTS`.
#[test]
fn every_page_script_is_swap_ready_or_listed() {
    const MAPS: &[&str] = &[
        "/static/leaflet/leaflet.js",
        "/static/map-marker.js",
        "/static/locate.js",
        "/static/locate-all.js",
        "/static/map-full.js",
        "/static/zones.js",
    ];
    let tag = regex::Regex::new(r#"<script src="([^"?]+)[^"]*"[^>]*>"#).unwrap();
    let mut files = super::device_api::template_files();
    for entry in std::fs::read_dir("templates/partials").unwrap() {
        let path = entry.unwrap().path();
        if !path.ends_with("head.html") {
            files.push(path);
        }
    }
    let mut ready = 0;
    for path in files {
        let text = std::fs::read_to_string(&path).unwrap();
        for found in tag.captures_iter(&text) {
            let src = &found[1];
            let whole = &found[0];
            if whole.contains(" data-swap-ready") {
                ready += 1;
                continue;
            }
            assert!(
                MAPS.contains(&src),
                "{}: {src} is neither data-swap-ready nor a map page's",
                path.display()
            );
        }
    }
    assert!(ready >= 20, "{ready} ready page scripts");
    let head = std::fs::read_to_string("templates/partials/head.html").unwrap();
    let swap = std::fs::read_to_string("static/swap.js").unwrap();
    for found in tag.captures_iter(&head) {
        let name = found[1]
            .trim_start_matches("/static/")
            .trim_end_matches(".js");
        assert!(
            swap.contains(&format!("\"{name}\": 1")),
            "swap.js's HEAD_SCRIPTS lacks {name}"
        );
    }
}

/// 2026-10-21, a tap after being away never "does nothing": every page carries
/// `static/reconnect.js` (deferred, from the head partial), and its ping `GET /ping` is an empty
/// 204 that is never cached with a session and the login's redirect without one. The backup
/// download is a form with the password since privacy review 2026-11-17 M1 (a submit ends the script's wait), never
/// a link it would wait on for a page that won't come.
#[tokio::test]
async fn every_page_carries_the_connecting_script_and_its_ping() {
    let head = std::fs::read_to_string("templates/partials/head.html").unwrap();
    assert!(head.contains("<script src=\"/static/reconnect.js?v=15\" defer></script>"));
    // Saves in place (design 103): swap.js un-deferred right after scroll-restore.js (which hands it a save's landing),
    // and auto-reload.js on every page, armed only by the server's `data-waits` marker.
    assert!(head.contains(
        "<script src=\"/static/scroll-restore.js?v=12\"></script>\n\
         <!-- Saves in place (design 103)"
    ));
    assert!(head.contains("<script src=\"/static/swap.js?v=3\"></script>"));
    assert!(
        head.find("/static/scroll-restore.js").unwrap() < head.find("/static/swap.js").unwrap()
            && head.find("/static/swap.js").unwrap() < head.find("/static/autosave.js").unwrap()
    );
    assert!(head.contains("<script src=\"/static/auto-reload.js?v=10\" defer></script>"));
    assert!(head.contains("<script src=\"/static/register-sw.js?v=7\" defer></script>"));
    // The live region a refreshed flash is spoken in, and the lost save's words (103-12, §2.6).
    let words = std::fs::read_to_string("templates/partials/js_words.html").unwrap();
    assert!(
        words.contains("<div id=\"swap-status\" class=\"visually-hidden\" role=\"status\"></div>")
    );
    assert!(words.contains("data-w-save-unknown=\"{{ self.t(\"js.save_unknown\") }}\""));
    // The tab-switch timing (Q28), off until `?timing=1`: on every page too, deferred.
    assert!(head.contains("<script src=\"/static/nav-timing.js?v=3\" defer></script>"));
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("phone").await;
    for page in [
        "/devices".to_string(),
        device_page(id, Section::Summary),
        "/apps".to_string(),
        "/music".to_string(),
        "/settings".to_string(),
    ] {
        let html = app.get_page(&page, &cookie).await.text();
        assert!(html.contains("/static/reconnect.js?v=15"), "{page}");
    }
    let signed_out = app.request(Method::GET, "/login", None, None).await;
    assert!(signed_out.text().contains("/static/reconnect.js?v=15"));
    // About's Page timing row turns the timing on in this browser (code QA M2: the installed
    // iPhone app has no address bar), back to its own group.
    let about = app.get_page("/updates", &cookie).await.text();
    assert!(
        about.contains("<a class=\"row\" href=\"/updates?timing=1#timing\" data-timing-toggle>"),
        "{about}"
    );
    assert!(about.contains("id=\"timing\""));

    let ping = app.get_page("/ping", &cookie).await;
    assert_eq!(ping.status, StatusCode::NO_CONTENT);
    assert!(ping.body.is_empty());
    assert_eq!(
        ping.headers
            .get(axum::http::header::CACHE_CONTROL)
            .and_then(|v| v.to_str().ok()),
        Some("no-store")
    );
    let ping = app.request(Method::GET, "/ping", None, None).await;
    assert_redirect(&ping, "/login", None);
    // The phone listener stays the device API and /healthz (qa-srv-sweep-resume-code L6a).
    let request = axum::http::Request::builder()
        .uri("/ping")
        .body(axum::body::Body::empty())
        .unwrap();
    let on_the_phones = app
        .send_via(&app.device_router(), super::LOOPBACK_PEER, request)
        .await;
    assert_eq!(on_the_phones.status, StatusCode::NOT_FOUND);

    let backups = std::fs::read_to_string("templates/backups.html").unwrap();
    assert!(
        backups.contains(
            "<form method=\"post\" action=\"/backups/{{ b.filename }}/download#backups\""
        )
    );
    assert!(!backups.contains("href=\"/backups/{{ b.filename }}/download"));
}

/// qa-srv-sweep-resume-code M1: a page that is a POST's own answer carries
/// `<body data-post-answer`, so reconnect.js never reloads it (a reload would resend the form) -
/// the setup code (200), a refused form shown again (400), a sign-in error; a page reached by a
/// GET doesn't, nor a POST's redirect.
#[tokio::test]
async fn a_posts_own_page_is_marked_so_it_is_never_reloaded() {
    let marked = |html: &str| html.contains("<body data-post-answer");
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.create_device("Anna").await;
    app.set_parent_pin(id).await;

    let code = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/regenerate-code"),
            Some(&cookie),
            &[],
        )
        .await;
    assert_eq!(code.status, StatusCode::OK);
    assert!(marked(&code.text()), "the setup code");

    let refused = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/provision"),
            Some(&cookie),
            &[("wifi_ssid", ""), ("wifi_password", "secret-wifi")],
        )
        .await;
    assert!(refused.text().contains("<body"), "{}", refused.status);
    assert!(marked(&refused.text()), "the setup form shown again");

    let wrong = app
        .request_form(
            Method::POST,
            "/login",
            None,
            &[("username", "parent"), ("password", "not the password")],
        )
        .await;
    assert!(
        marked(&wrong.text()),
        "the sign-in page's error: {}",
        wrong.status
    );

    for page in ["/devices".to_string(), format!("/devices/{id}/provision")] {
        let html = app.get_page(&page, &cookie).await.text();
        assert!(html.contains("<body") && !marked(&html), "{page}");
    }
    let redirect = app
        .request_form(
            Method::POST,
            &format!("/devices/{id}/lock-wake"),
            Some(&cookie),
            &[("on", "on")],
        )
        .await;
    assert!(redirect.status.is_redirection() && !marked(&redirect.text()));

    assert_eq!(
        crate::admin_auth::mark_body(b"<html><body class=\"x\">hi</body></html>"),
        b"<html><body data-post-answer class=\"x\">hi</body></html>"
    );
    assert_eq!(crate::admin_auth::mark_body(b"no page"), b"no page");
}

/// The lock screen takes over from the start-up splash with no jump (2026-11-03, "en fin overgang"): its mark and the
/// due page's resting mark are the same four rings in one viewBox, and style.css's `--vibb-mark-size` makes the ring at
/// rest (2 x 0.94 x its reach) the splash's `mark_share` of the shorter side - `scripts/pwa-startup-images.py` writes
/// it; this checks it, since CI doesn't run the script.
#[test]
fn the_lock_screens_mark_is_the_splashs() {
    let read = |path: &str| std::fs::read_to_string(path).unwrap();
    let paths = |svg: &str| -> Vec<String> {
        regex::Regex::new(r#"\sd="([^"]+)""#)
            .unwrap()
            .captures_iter(svg)
            .map(|c| c[1].to_string())
            .collect()
    };
    let breath = read("templates/partials/vibb_breath.html");
    let rest = read("static/vibb-rest.svg");
    let rings = paths(&breath);
    assert_eq!(rings.len(), 4);
    assert_eq!(paths(&rest), rings);
    for svg in [&breath, &rest] {
        assert!(svg.contains("viewBox=\"-30 -30 60 60\""));
    }
    let number = regex::Regex::new(r"-?\d+\.\d+").unwrap();
    let reach = rings
        .iter()
        .flat_map(|d| {
            number
                .find_iter(d)
                .map(|m| m.as_str().parse::<f64>().unwrap().abs())
        })
        .fold(0.0, f64::max)
        + 2.6 / 2.0;
    let screens: serde_json::Value =
        serde_json::from_str(&read("testdata/pwa_startup_screens.json")).unwrap();
    let share = screens["mark_share"].as_f64().unwrap();
    let size = share * 100.0 * 60.0 / (2.0 * 0.94 * reach);
    let css = read("static/style.css");
    assert!(
        css.contains(&format!(
            ":root {{ --vibb-mark-size: min({size:.2}vmin, 240px); }}"
        )),
        "run scripts/pwa-startup-images.py ({size:.2}vmin)"
    );
}

/// The installed iPhone app's start-up splash (2026-10-24): head.html links one image per row of
/// `testdata/pwa_startup_screens.json` (the list `scripts/pwa-startup-images.py` draws from), in
/// its order, each for exactly its portrait screen; each PNG exists with exactly the pixels its
/// media query implies, is served with long caching, and nothing else is in the folder. Android's
/// splash (the manifest's background) and every theme colour are the same night.
#[tokio::test]
async fn every_startup_image_has_its_screens_size() {
    let app = TestApp::new().await;
    let screens: serde_json::Value = serde_json::from_str(
        &std::fs::read_to_string("testdata/pwa_startup_screens.json").unwrap(),
    )
    .unwrap();
    let version = screens["version"].as_i64().unwrap();
    let screens = screens["screens"].as_array().unwrap();
    assert!(screens.len() >= 12, "{} screens", screens.len());

    // The rendered head of a page anyone gets (the sign-in page includes the same partial).
    let html = app.request(Method::GET, "/login", None, None).await.text();
    let links: Vec<_> = super::tags(&html, "link")
        .into_iter()
        .filter(|tag| tag.attr("rel") == Some("apple-touch-startup-image"))
        .map(|tag| {
            (
                tag.attr("media").unwrap().to_string(),
                tag.attr("href").unwrap().to_string(),
            )
        })
        .collect();
    assert_eq!(links.len(), screens.len());
    let mut files = Vec::new();
    for ((media, href), screen) in links.iter().zip(screens) {
        let (w, h, r) = (
            screen["width"].as_u64().unwrap(),
            screen["height"].as_u64().unwrap(),
            screen["ratio"].as_u64().unwrap(),
        );
        assert_eq!(
            *media,
            format!(
                "(device-width: {w}px) and (device-height: {h}px) and \
                 (-webkit-device-pixel-ratio: {r}) and (orientation: portrait)"
            )
        );
        let name = format!("startup-{}x{}.png", w * r, h * r);
        assert_eq!(*href, format!("/static/startup/{name}?v={version}"));
        let png = std::fs::read(format!("static/startup/{name}")).unwrap();
        assert_eq!(&png[..8], b"\x89PNG\r\n\x1a\n", "{name}");
        let size = |at: usize| u32::from_be_bytes(png[at..at + 4].try_into().unwrap()) as u64;
        assert_eq!((size(16), size(20)), (w * r, h * r), "{name}");
        let served = app.request(Method::GET, href, None, None).await;
        assert_eq!(served.status, StatusCode::OK, "{href}");
        assert_eq!(served.body, png, "{href}");
        assert_eq!(
            served
                .headers
                .get(axum::http::header::CACHE_CONTROL)
                .and_then(|v| v.to_str().ok()),
            Some("public, max-age=31536000, immutable"),
            "{href}"
        );
        files.push(name);
    }
    let mut on_disk: Vec<String> = std::fs::read_dir("static/startup")
        .unwrap()
        .map(|e| e.unwrap().file_name().into_string().unwrap())
        .collect();
    on_disk.sort();
    files.sort();
    assert_eq!(
        on_disk, files,
        "every PNG is linked, every link has its PNG"
    );
    let total: u64 = files
        .iter()
        .map(|f| {
            std::fs::metadata(format!("static/startup/{f}"))
                .unwrap()
                .len()
        })
        .sum();
    assert!(total < 300 * 1024, "{total} bytes");
    // Only those answers are cached for good: the rest of /static keeps its `?v=` habit, and a
    // miss under startup/ is never stored (qa-pwa-polish-a Q-8).
    for (path, status) in [
        ("/static/style.css", StatusCode::OK),
        ("/static/manifest.webmanifest", StatusCode::OK),
        ("/static/icons/icon-192.png", StatusCode::OK),
        ("/static/startup/startup-1x1.png", StatusCode::NOT_FOUND),
    ] {
        let res = app.request(Method::GET, path, None, None).await;
        assert_eq!(res.status, status, "{path}");
        let cache = res
            .headers
            .get(axum::http::header::CACHE_CONTROL)
            .and_then(|v| v.to_str().ok())
            .unwrap_or("");
        assert!(
            !cache.contains("immutable") && !cache.contains("max-age"),
            "{path}: {cache}"
        );
    }

    // One night: Android's splash ground, the theme colour, the page's meta.
    let manifest: serde_json::Value =
        serde_json::from_str(&std::fs::read_to_string("static/manifest.webmanifest").unwrap())
            .unwrap();
    assert_eq!(manifest["background_color"], "#0C0C14");
    assert_eq!(manifest["theme_color"], "#0C0C14");
    let themes: Vec<_> = super::tags(&html, "meta")
        .into_iter()
        .filter(|tag| tag.attr("name") == Some("theme-color"))
        .map(|tag| tag.attr("content").unwrap_or(""))
        .collect();
    assert_eq!(themes, ["#0C0C14"]);
}

/// Every confirm has a Cancel (PLAN "PWA small things" (3), 2026-11-01): each `<details>` whose class has `confirm` in the
/// templates, partials too, ends its form with the Cancel partial, which `static/confirm.js` (deferred, from the head)
/// shows and wires; rendered, it is hidden without JS and in the reader's language.
#[tokio::test]
async fn every_confirm_has_a_cancel() {
    let mut files = super::device_api::template_files();
    for entry in std::fs::read_dir("templates/partials").unwrap() {
        let path = entry.unwrap().path();
        // The Cancel itself names the confirm in its comment.
        if !path.ends_with("confirm_cancel.html") {
            files.push(path);
        }
    }
    // Any class order (the summary's "Unlock 2 h…" is `act-sheet confirm`).
    let opening = regex::Regex::new(r#"<details\s+class="[^"]*\bconfirm\b"#).unwrap();
    let mut confirms = 0;
    for path in files {
        let text = std::fs::read_to_string(&path).unwrap();
        let mut from = 0;
        while let Some(found) = opening.find_at(&text, from) {
            let start = found.start();
            let end = start + text[start..].find("</details>").unwrap();
            let block = &text[start..end];
            let cancel = block
                .find("{% include \"partials/confirm_cancel.html\" %}")
                .unwrap_or_else(|| panic!("{}: a confirm without its Cancel", path.display()));
            assert!(
                cancel < block.rfind("</form>").unwrap(),
                "{}",
                path.display()
            );
            confirms += 1;
            from = end;
        }
    }
    assert!(confirms >= 32, "{confirms} confirms");
    let head = std::fs::read_to_string("templates/partials/head.html").unwrap();
    assert!(head.contains("<script src=\"/static/confirm.js?v=4\" defer></script>"));
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _) = app.enrolled_device("phone").await;
    let page = device_page(id, Section::Advanced);
    let html = app.get_page(&page, &cookie).await.text();
    const CANCEL: &str = "<button type=\"button\" class=\"button-cancel\" data-confirm-cancel hidden>Cancel</button>";
    assert!(html.contains(CANCEL), "{html}");
    let nb = app
        .get_page(&format!("{page}?lang=nb"), &cookie)
        .await
        .text();
    assert!(nb.contains(&CANCEL.replace(">Cancel<", ">Avbryt<")));
}
