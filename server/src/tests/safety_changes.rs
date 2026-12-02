//! Privacy review 2026-11-17 M1 and M2: a backup's Download, Upload and Restore ask for the password again, are logged
//! and told to every parent; a parent's change that matters to the kid's safety - an app allowed on a phone, a new
//! contact, the family's own DNS server, location set to Regularly - is told to every parent once per real change.
//! Erase Phone and Remove Phone (2026-12-01) ask for the password again too, are logged and told to every parent.

use axum::body::Body;
use axum::http::{Method, Request, StatusCode, header};

use super::{TestApp, assert_redirect};

const PASSWORD: &str = "correct horse battery staple";

/// The `parent_events` rows of `kind`: `(device_id, params)`.
async fn events(app: &TestApp, kind: &str) -> Vec<(Option<i64>, String)> {
    sqlx::query_as("SELECT device_id, params FROM parent_events WHERE kind = ? ORDER BY id")
        .bind(kind)
        .fetch_all(&app.db)
        .await
        .unwrap()
}

/// The security log's `event_type` rows: `(username, detail)`.
async fn lines(app: &TestApp, event_type: &str) -> Vec<(Option<String>, Option<String>)> {
    sqlx::query_as("SELECT username, detail FROM security_events WHERE event_type = ? ORDER BY id")
        .bind(event_type)
        .fetch_all(&app.db)
        .await
        .unwrap()
}

/// An active push subscription for the signed-in "parent", and the pushes queued so far for `kind`'s events.
async fn subscribe(app: &TestApp) {
    sqlx::query(
        "INSERT INTO push_subscriptions \
         (admin_id, endpoint, p256dh, auth, origin, label, vapid_fp, state, session_epoch) \
         SELECT id, 'https://push.example/1', x'00', x'00', 'https://pwa.example', 'Test', 'fp', 'active', \
         session_epoch FROM admin_users WHERE username = 'parent'",
    )
    .execute(&app.db)
    .await
    .unwrap();
}

async fn pushes(app: &TestApp, kind: &str) -> i64 {
    sqlx::query_scalar(
        "SELECT COUNT(*) FROM push_deliveries d JOIN parent_events e ON e.id = d.event_id WHERE e.kind = ?",
    )
    .bind(kind)
    .fetch_one(&app.db)
    .await
    .unwrap()
}

/// A backup made through Back Up Now: its file name.
async fn backup(app: &TestApp, cookie: &str) -> String {
    let res = app
        .request_form(Method::POST, "/backups/create", Some(cookie), &[])
        .await;
    assert_redirect(&res, "/backups?done=backup", Some("backups"));
    std::fs::read_dir(app.state.data_dir.join("backups"))
        .unwrap()
        .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
        .find(|name| name.starts_with("backup-"))
        .unwrap()
}

/// Upload's multipart form: the file, then the password.
async fn upload(app: &TestApp, cookie: &str, zip: &[u8], password: &str) -> super::TestResponse {
    const BOUNDARY: &str = "sec-round-2-boundary";
    let mut body = format!(
        "--{BOUNDARY}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"b.zip\"\r\n\
         Content-Type: application/zip\r\n\r\n"
    )
    .into_bytes();
    body.extend_from_slice(zip);
    body.extend_from_slice(
        format!(
            "\r\n--{BOUNDARY}\r\nContent-Disposition: form-data; name=\"password\"\r\n\r\n{password}\
             \r\n--{BOUNDARY}\r\nContent-Disposition: form-data; name=\"assertion\"\r\n\r\n\
             \r\n--{BOUNDARY}--\r\n"
        )
        .as_bytes(),
    );
    let request = Request::builder()
        .method(Method::POST)
        .uri("/backups/upload")
        .header(header::COOKIE, cookie)
        .header(
            header::CONTENT_TYPE,
            format!("multipart/form-data; boundary={BOUNDARY}"),
        )
        .body(Body::from(body))
        .unwrap();
    app.send(request).await
}

/// Download: a POST with the password again. A wrong one answers the page with this backup's Download open and the
/// reason, sends nothing, logs and tells nothing; the right one sends the zip, logs `backup_downloaded` with the parent
/// and tells every parent (no switch). The old GET link is gone.
#[tokio::test]
async fn a_download_asks_for_the_password_and_is_told() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    subscribe(&app).await;
    let file = backup(&app, &cookie).await;
    let url = format!("/backups/{file}/download");

    let page = app.get_page("/backups", &cookie).await.text();
    super::settings_pages::check_forms("/backups", &page);
    assert!(
        page.contains(&format!("action=\"{url}#backups\"")),
        "{page}"
    );
    assert!(!page.contains(&format!("href=\"{url}\"")), "{page}");
    // Code QA L1: the form is cleared after it is sent (static/backups.js).
    assert!(page.contains(&format!(
        "action=\"{url}#backups\" class=\"confirm-body\" data-download>"
    )));
    assert!(
        page.contains("<script src=\"/static/backups.js?v=1\" defer data-swap-ready></script>")
    );

    let res = app.get_page(&url, &cookie).await;
    assert_eq!(res.status, StatusCode::METHOD_NOT_ALLOWED);

    let res = app
        .request_form(Method::POST, &url, Some(&cookie), &[("password", "not it")])
        .await;
    assert_eq!(res.status, StatusCode::BAD_REQUEST);
    let html = res.text();
    let item = super::settings_pages::part(
        &html,
        &format!("data-backup=\"{file}\""),
        "</details>\n            </details>",
    );
    assert!(item.contains("Wrong password."), "{item}");
    assert!(
        item.starts_with(&format!("data-backup=\"{file}\" open")),
        "{item}"
    );
    assert!(lines(&app, "backup_downloaded").await.is_empty());
    assert!(events(&app, "backup_downloaded").await.is_empty());

    let res = app
        .request_form(Method::POST, &url, Some(&cookie), &[("password", PASSWORD)])
        .await;
    assert_eq!(res.status, StatusCode::OK);
    assert_eq!(
        res.headers
            .get(header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok()),
        Some("application/zip")
    );
    assert_eq!(
        lines(&app, "backup_downloaded").await,
        [(Some("parent".to_string()), Some(file.clone()))]
    );
    let told = events(&app, "backup_downloaded").await;
    assert_eq!(told.len(), 1, "{told:?}");
    assert_eq!(told[0].0, None, "no phone");
    assert!(told[0].1.contains("\"parent\":\"parent\""), "{told:?}");
    assert_eq!(pushes(&app, "backup_downloaded").await, 1, "pushed");
    assert_eq!(
        crate::parent_events::Kind::BackupDownloaded.switch(),
        None,
        "every parent, no switch"
    );
}

/// Upload: the password too, checked once the form is read; a wrong one keeps nothing and says so under it, the right
/// one keeps the file and logs `backup_uploaded`.
#[tokio::test]
async fn an_upload_asks_for_the_password_and_is_logged() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let file = backup(&app, &cookie).await;
    let zip = std::fs::read(app.state.data_dir.join("backups").join(&file)).unwrap();
    let count = || {
        std::fs::read_dir(app.state.data_dir.join("backups"))
            .unwrap()
            .count()
    };

    let res = upload(&app, &cookie, &zip, "not it").await;
    assert_eq!(res.status, StatusCode::BAD_REQUEST);
    let html = res.text();
    let group = super::settings_pages::part(&html, "<section id=\"upload\"", "</section>");
    assert!(group.contains("Wrong password."), "{group}");
    assert!(
        group.contains("<details class=\"disclosure cell\" open>"),
        "{group}"
    );
    assert_eq!(count(), 1);
    assert!(lines(&app, "backup_uploaded").await.is_empty());

    let res = upload(&app, &cookie, &zip, PASSWORD).await;
    assert_redirect(&res, "/backups?done=upload", Some("upload"));
    assert_eq!(count(), 2);
    let logged = lines(&app, "backup_uploaded").await;
    assert_eq!(logged.len(), 1, "{logged:?}");
    assert_eq!(logged[0].0.as_deref(), Some("parent"));
}

/// Restore in the container: the typed name and the password; a wrong password asks nothing. The right one tells every
/// parent from this database before the restart; the next start writes the line, with who asked, and the inbox's
/// event (not pushed again) into the restored one.
#[tokio::test]
async fn a_restore_asks_for_the_password_and_is_told_in_both_databases() {
    let app = TestApp::with_env(&[("DEPLOY_KIND", "docker")]).await;
    let cookie = app.admin_cookie().await;
    subscribe(&app).await;
    let file = backup(&app, &cookie).await;
    let url = format!("/backups/{file}/restore");
    let marker = app.state.data_dir.join(crate::startup::RESTORE_REQUEST);

    let res = app
        .request_form(
            Method::POST,
            &url,
            Some(&cookie),
            &[("confirm_filename", file.as_str()), ("password", "not it")],
        )
        .await;
    assert_eq!(res.status, StatusCode::BAD_REQUEST);
    assert!(res.text().contains("Wrong password."));
    assert!(!marker.exists(), "nothing asked");
    assert!(events(&app, "backup_restored").await.is_empty());

    let res = app
        .request_form(
            Method::POST,
            &url,
            Some(&cookie),
            &[("confirm_filename", file.as_str()), ("password", PASSWORD)],
        )
        .await;
    assert_redirect(&res, "/backups?done=restore", Some("backups"));
    assert!(marker.exists());
    let told = events(&app, "backup_restored").await;
    assert_eq!(told.len(), 1, "{told:?}");
    assert_eq!(
        pushes(&app, "backup_restored").await,
        1,
        "pushed before the restart"
    );

    let key = |app: &TestApp| {
        let db = app.db.clone();
        async move {
            sqlx::query_scalar::<_, String>(
                "SELECT dedup_key FROM parent_events WHERE kind = 'backup_restored'",
            )
            .fetch_one(&db)
            .await
            .unwrap()
        }
    };
    let pushed_key = key(&app).await;
    // The marker's fourth line: when it was asked (code QA L5).
    let marker_text = std::fs::read_to_string(&marker).unwrap();
    let asked_at = marker_text
        .lines()
        .nth(3)
        .and_then(|ms| ms.parse::<i64>().ok())
        .and_then(chrono::DateTime::from_timestamp_millis);
    assert!(asked_at.is_some(), "{marker_text}");

    // The next start, in the restored database (here the same one, emptied of the event and its push first).
    sqlx::query("DELETE FROM push_deliveries; DELETE FROM parent_events")
        .execute(&app.db)
        .await
        .unwrap();
    let restore = crate::startup::AppliedRestore {
        filename: file.clone(),
        prerestore_dir: app.state.data_dir.join("backups/prerestore-x"),
        by: Some(("parent".to_string(), "Mamma".to_string())),
        asked_at,
    };
    crate::startup::record_restore(&app.db, &restore).await;
    let logged = lines(&app, "backup_restored").await;
    assert_eq!(logged.len(), 1, "{logged:?}");
    assert_eq!(logged[0].0.as_deref(), Some("parent"));
    let told = events(&app, "backup_restored").await;
    assert_eq!(told.len(), 1, "{told:?}");
    assert!(told[0].1.contains("\"parent\":\"Mamma\""), "{told:?}");
    assert_eq!(
        key(&app).await,
        pushed_key,
        "the same key and time as the one pushed"
    );
    assert_eq!(
        pushes(&app, "backup_restored").await,
        0,
        "pushed from the database it replaced, not again"
    );
}

/// M2: each change is told once - a second save of the same choice tells nothing.
#[tokio::test]
async fn a_safety_change_is_told_once_per_real_change() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, _token) = app.enrolled_device("Emma").await;

    // An app allowed on the phone; allowing it again changes nothing.
    for _ in 0..2 {
        let res = app
            .request_form(
                Method::POST,
                &format!("/devices/{id}/apps/toggle"),
                Some(&cookie),
                &[("package_name", "com.example.game"), ("selected", "on")],
            )
            .await;
        assert_eq!(res.status, StatusCode::SEE_OTHER, "{}", res.text());
    }
    let told = events(&app, "app_added").await;
    assert_eq!(told.len(), 1, "{told:?}");
    assert_eq!(told[0].0, Some(id));
    assert!(
        told[0].1.contains("\"what\":\"com.example.game\""),
        "{told:?}"
    );

    // A new contact on the phone; the same number again adds no row.
    for _ in 0..2 {
        let mut fields = vec![("name", "Ola"), ("number", "+4791234567")];
        fields.extend(super::ADD_CONTACT_ALL_ON);
        let res = app
            .request_form(
                Method::POST,
                &format!("/devices/{id}/contacts"),
                Some(&cookie),
                &fields,
            )
            .await;
        assert_eq!(res.status, StatusCode::SEE_OTHER, "{}", res.text());
    }
    let told = events(&app, "contact_added").await;
    assert_eq!(told.len(), 1, "{told:?}");
    assert!(told[0].1.contains("\"what\":\"Ola\""), "{told:?}");

    // The family's own DNS server; the same pair saved again tells nothing, and the address is never in the event.
    let custom = [
        ("custom_server", "https://dns.example/dns-query/abc123"),
        ("custom_backup", "1.1.1.3"),
    ];
    for _ in 0..2 {
        let res = app
            .request_form(Method::POST, "/dns/upstream/custom", Some(&cookie), &custom)
            .await;
        assert_eq!(res.status, StatusCode::SEE_OTHER, "{}", res.text());
    }
    let told = events(&app, "custom_dns_set").await;
    assert_eq!(told.len(), 1, "{told:?}");
    assert_eq!(told[0].0, None);
    assert!(!told[0].1.contains("dns.example"), "{told:?}");

    // Location set to Regularly; again (another interval) and On Request tell nothing.
    for (mode, minutes) in [
        ("interval", Some("30")),
        ("interval", Some("60")),
        ("on_request", None),
    ] {
        let mut fields = vec![("mode", mode)];
        if let Some(minutes) = minutes {
            fields.push(("interval_minutes", minutes));
        }
        let res = app
            .request_form(
                Method::POST,
                &format!("/devices/{id}/location-policy"),
                Some(&cookie),
                &fields,
            )
            .await;
        assert_eq!(res.status, StatusCode::SEE_OTHER, "{}", res.text());
    }
    let told = events(&app, "location_regular").await;
    assert_eq!(told.len(), 1, "{told:?}");

    // Every one is pushed to every parent: none has a switch.
    for kind in [
        crate::parent_events::Kind::AppAdded,
        crate::parent_events::Kind::ContactAdded,
        crate::parent_events::Kind::CustomDnsSet,
        crate::parent_events::Kind::LocationRegular,
    ] {
        assert_eq!(kind.switch(), None, "{kind:?}");
    }
    // The inbox words them in the parent's language.
    let words = super::told_events(&app, id, crate::i18n::Lang::En).await;
    assert!(
        words
            .iter()
            .any(|(_, title, _)| title == "parent set Location to Regularly on Emma's phone"),
        "{words:?}"
    );
}

/// Code QA M1: a parent's change is never dropped at a phone's hourly budget of events - 21 apps allowed in a row give
/// 21 rows, the last pushed like the first.
#[tokio::test]
async fn a_parents_changes_are_never_past_a_phones_budget() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    subscribe(&app).await;
    let (id, _token) = app.enrolled_device("Emma").await;
    let n = crate::parent_events::EVENTS_AN_HOUR + 1;
    for i in 0..n {
        let package = format!("com.example.app{i}");
        let res = app
            .request_form(
                Method::POST,
                &format!("/devices/{id}/apps/toggle"),
                Some(&cookie),
                &[("package_name", package.as_str()), ("selected", "on")],
            )
            .await;
        assert_eq!(res.status, StatusCode::SEE_OTHER, "{}", res.text());
    }
    assert_eq!(events(&app, "app_added").await.len() as i64, n);
    assert_eq!(pushes(&app, "app_added").await, n);
}

/// An upload whose database the migrations don't make is refused and deleted at once, with a security-log line
/// naming the code.
#[tokio::test]
async fn an_upload_the_migrations_dont_make_is_refused() {
    use std::io::Write;
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let made = tempfile::tempdir().unwrap();
    let file = made.path().join("kidphone.db");
    let db = crate::connect_db(&format!("sqlite://{}", file.display())).await;
    sqlx::query("CREATE TABLE notes (body TEXT)")
        .execute(&db)
        .await
        .unwrap();
    sqlx::query("PRAGMA wal_checkpoint(TRUNCATE)")
        .execute(&db)
        .await
        .unwrap();
    db.close().await;
    let zip_path = made.path().join("upload.zip");
    let mut zip = zip::ZipWriter::new(std::fs::File::create(&zip_path).unwrap());
    zip.start_file("kidphone.db", zip::write::SimpleFileOptions::default())
        .unwrap();
    zip.write_all(&std::fs::read(&file).unwrap()).unwrap();
    zip.finish().unwrap();
    let res = upload(&app, &cookie, &std::fs::read(&zip_path).unwrap(), PASSWORD).await;
    assert_eq!(res.status, StatusCode::BAD_REQUEST);
    assert!(res.text().contains("Not a Vibb backup"), "{}", res.text());
    let kept = std::fs::read_dir(app.state.data_dir.join("backups"))
        .map(|entries| entries.filter_map(Result::ok).count())
        .unwrap_or(0);
    assert_eq!(kept, 0);
    assert!(lines(&app, "backup_uploaded").await.is_empty());
    let logged = lines(&app, "backup_upload_refused").await;
    assert_eq!(logged.len(), 1, "{logged:?}");
    assert!(
        logged[0].1.as_deref().is_some_and(|d| d.contains("schema")),
        "{logged:?}"
    );
}

/// Erase Phone (2026-12-01): the right name and the password again (or a passkey). A wrong or missing password answers
/// Find Phone (400) with the confirm open and the reason under its field, queues nothing, logs and tells nothing; the
/// right one queues the erase, logs `device_wipe_queued` with the parent and tells every parent at once (no switch).
#[tokio::test]
async fn an_erase_asks_for_the_password_and_is_told() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    subscribe(&app).await;
    let (id, _) = app.enrolled_device("Anna").await;
    let wipes = || async {
        sqlx::query_scalar::<_, i64>(
            "SELECT COUNT(*) FROM device_commands WHERE device_id = ? AND command = 'wipe'",
        )
        .bind(id)
        .fetch_one(&app.db)
        .await
        .unwrap()
    };
    let url = format!("/devices/{id}/command/wipe");

    let page = app
        .get_page(&format!("/devices/{id}/find"), &cookie)
        .await
        .text();
    let form = super::settings_pages::part(&page, &format!("action=\"{url}#erase\""), "</form>");
    assert!(form.contains("name=\"password\""), "{form}");

    for sent in [
        &[("confirm_name", "Anna")][..],
        &[("confirm_name", "Anna"), ("password", "not it")][..],
    ] {
        let res = app
            .request_form(Method::POST, &url, Some(&cookie), sent)
            .await;
        assert_eq!(res.status, StatusCode::BAD_REQUEST, "{sent:?}");
        let html = res.text();
        let confirm = super::settings_pages::part(
            &html,
            "<details class=\"confirm cell\" id=\"erase\"",
            "</details>",
        );
        assert!(confirm.contains("id=\"erase\" open>"), "{confirm}");
        assert!(confirm.contains("Wrong password."), "{confirm}");
        // The name matched: it stays typed.
        assert!(
            confirm.contains("name=\"confirm_name\" value=\"Anna\""),
            "{confirm}"
        );
    }
    // A wrong name is not kept.
    let res = app
        .request_form(
            Method::POST,
            &url,
            Some(&cookie),
            &[("confirm_name", "Ann")],
        )
        .await;
    assert_eq!(res.status, StatusCode::BAD_REQUEST);
    assert!(!res.text().contains("value=\"Ann\""));
    assert_eq!(wipes().await, 0, "nothing queued");
    assert!(lines(&app, "device_wipe_queued").await.is_empty());
    assert!(events(&app, "erase_sent").await.is_empty());

    let res = app
        .request_form(
            Method::POST,
            &url,
            Some(&cookie),
            &[("confirm_name", "Anna"), ("password", PASSWORD)],
        )
        .await;
    assert_redirect(&res, &format!("/devices/{id}/find"), Some("actions"));
    assert_eq!(wipes().await, 1);
    assert_eq!(
        lines(&app, "device_wipe_queued").await,
        [(Some("parent".to_string()), Some("Anna".to_string()))]
    );
    let told = events(&app, "erase_sent").await;
    assert_eq!(told.len(), 1, "{told:?}");
    assert_eq!(told[0].0, Some(id));
    assert!(told[0].1.contains("\"phone\":\"Anna\""), "{told:?}");
    assert_eq!(pushes(&app, "erase_sent").await, 1, "pushed");
    assert_eq!(crate::parent_events::Kind::EraseSent.switch(), None);
}

/// Remove Phone (2026-12-01): the password again (or a passkey). A wrong or missing one answers Advanced (400) with the
/// confirm open and the reason, keeps the phone, logs and tells nothing; the right one removes it, logs
/// `device_removed` with the parent and the phone's name (kept past the phone) and tells every parent at once.
#[tokio::test]
async fn a_removal_asks_for_the_password_and_is_told() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    subscribe(&app).await;
    let (id, _) = app.enrolled_device("Anna").await;
    let phones = || async {
        sqlx::query_scalar::<_, i64>("SELECT COUNT(*) FROM devices WHERE id = ?")
            .bind(id)
            .fetch_one(&app.db)
            .await
            .unwrap()
    };
    let url = format!("/devices/{id}/delete");

    for sent in [&[][..], &[("password", "not it")][..]] {
        let res = app
            .request_form(Method::POST, &url, Some(&cookie), sent)
            .await;
        assert_eq!(res.status, StatusCode::BAD_REQUEST, "{sent:?}");
        let html = res.text();
        let group = super::settings_pages::part(&html, "<section id=\"remove\"", "</section>");
        assert!(
            group.contains("<details class=\"confirm cell\" open>"),
            "{group}"
        );
        assert!(group.contains("Wrong password."), "{group}");
    }
    assert_eq!(phones().await, 1, "still there");
    assert!(lines(&app, "device_removed").await.is_empty());
    assert!(events(&app, "phone_removed").await.is_empty());

    let res = app
        .request_form(Method::POST, &url, Some(&cookie), &[("password", PASSWORD)])
        .await;
    assert_redirect(&res, "/devices", None);
    assert_eq!(phones().await, 0, "removed");
    assert_eq!(
        lines(&app, "device_removed").await,
        [(Some("parent".to_string()), Some("Anna".to_string()))]
    );
    let told = events(&app, "phone_removed").await;
    assert_eq!(told.len(), 1, "{told:?}");
    assert_eq!(told[0].0, None, "no phone row any more");
    assert!(told[0].1.contains("\"phone\":\"Anna\""), "{told:?}");
    assert_eq!(pushes(&app, "phone_removed").await, 1, "pushed");
    assert_eq!(crate::parent_events::Kind::PhoneRemoved.switch(), None);

    // An unknown phone is a 404 before any password is checked.
    let res = app
        .request_form(Method::POST, &url, Some(&cookie), &[("password", PASSWORD)])
        .await;
    assert_eq!(res.status, StatusCode::NOT_FOUND);

    // Code QA L2: two Removes at once - one removes and tells, the other is a 404 and tells nothing.
    let (ola, _) = app.enrolled_device("Ola").await;
    let url = format!("/devices/{ola}/delete");
    let fields = [("password", PASSWORD)];
    let (a, b) = tokio::join!(
        app.request_form(Method::POST, &url, Some(&cookie), &fields),
        app.request_form(Method::POST, &url, Some(&cookie), &fields),
    );
    let mut statuses = [a.status.as_u16(), b.status.as_u16()];
    statuses.sort();
    assert_eq!(statuses, [303, 404]);
    assert_eq!(
        lines(&app, "device_removed").await.len(),
        2,
        "Anna's and Ola's"
    );
    assert_eq!(
        events(&app, "phone_removed").await.len(),
        2,
        "Anna's and Ola's"
    );
}
