//! Design 157 (screen rotation): Advanced › Startskjerm's "Always upright" (`launcher_ui.home_portrait`, migration
//! 0192) and the kid's Roter skjermen switch (bit 256 of `quick_controls_mask`), which needs "Modify system settings"
//! as the touch and Sound bits do.

use axum::http::{Method, StatusCode};
use serde_json::json;

use super::{Section, TestApp, device_page};
use crate::handlers::devices::QUICK_CONTROL_ROTATE;

/// The switch's saves, off then on: each lands on `#orientation`, nudges the phone and reaches the policy; an unknown
/// phone is a 404.
#[tokio::test]
async fn the_upright_switch_saves_and_reaches_the_policy() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("phone").await;
    let advanced = device_page(id, Section::Advanced);
    assert_eq!(
        app.policy(&token).await["launcher_ui"]["home_portrait"],
        json!(true)
    );
    let mut nudges = app.state.command_notify.subscribe();
    for (form, on) in [(&[][..], false), (&[("home_portrait", "on")][..], true)] {
        let res = app
            .request_form(
                Method::POST,
                &format!("/devices/{id}/orientation"),
                Some(&cookie),
                form,
            )
            .await;
        super::assert_redirect(&res, &advanced, Some("orientation"));
        app.assert_lands(&res, &cookie).await;
        assert_eq!(nudges.try_recv().ok(), Some(id));
        assert_eq!(
            app.policy(&token).await["launcher_ui"]["home_portrait"],
            json!(on)
        );
        let html = app.get_page(&advanced, &cookie).await.text();
        assert_eq!(super::input_checked(&html, "home_portrait", "on"), Some(on));
    }
    let res = app
        .request_form(
            Method::POST,
            "/devices/9999/orientation",
            Some(&cookie),
            &[("home_portrait", "on")],
        )
        .await;
    assert_eq!(res.status, StatusCode::NOT_FOUND);
}

/// Home Screen's Roter skjermen row: the quick form sets and clears bit 256 and keeps the Mobilnett page's bit 32.
#[tokio::test]
async fn the_rotate_bit_saves_with_the_quick_controls() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("phone").await;
    let home = device_page(id, Section::Home);
    sqlx::query("UPDATE device_policy SET quick_controls_mask = 32 WHERE device_id = ?")
        .bind(id)
        .execute(&app.db)
        .await
        .unwrap();
    for (rotate, mask) in [(true, 1 | 32 | 256), (false, 1 | 32)] {
        let mut fields = vec![("section", "quick"), ("quick_control_wifi", "on")];
        if rotate {
            fields.push(("quick_control_rotate", "on"));
        }
        let res = app
            .request_form(
                Method::POST,
                &format!("/devices/{id}/policy"),
                Some(&cookie),
                &fields,
            )
            .await;
        super::assert_redirect(&res, &home, Some("quick-controls"));
        assert_eq!(app.policy(&token).await["quick_controls_mask"], json!(mask));
        let html = app.get_page(&home, &cookie).await.text();
        assert_eq!(
            super::input_checked(&html, "quick_control_rotate", "on"),
            Some(rotate)
        );
    }
}

/// The rotate bit alone needs "Modify system settings".
#[test]
fn the_rotate_bit_needs_write_settings() {
    let policy = crate::models::DevicePolicy {
        quick_controls_mask: QUICK_CONTROL_ROTATE,
        clock_format: "system".to_string(),
        ..Default::default()
    };
    assert!(crate::airplane_mode::write_settings_needed(&policy));
}

/// With bit 256 alone (no touch, no sound, the phone's clock) and the grant missing, Home Screen says the
/// `write_settings` step once, at `#quick-controls`.
#[tokio::test]
async fn the_rotate_bit_warns_at_the_quick_controls() {
    let app = TestApp::new().await;
    let cookie = app.admin_cookie().await;
    let (id, token) = app.enrolled_device("phone").await;
    sqlx::query(
        "UPDATE device_policy SET quick_controls_mask = ?, clock_format = 'system' WHERE device_id = ?",
    )
    .bind(QUICK_CONTROL_ROTATE)
    .bind(id)
    .execute(&app.db)
    .await
    .unwrap();
    app.post_status(&token, json!({ "write_settings_granted": false }))
        .await;
    let html = app
        .get_page(&device_page(id, Section::Home), &cookie)
        .await
        .text();
    let warning = "data-setup-warning=\"write_settings\"";
    let at = html.find(warning).expect("the warning");
    let section = &html[html[..at].rfind("<section").unwrap()..at];
    assert!(section.contains("id=\"quick-controls\""), "{section}");
    assert_eq!(html.matches(warning).count(), 1, "said once");
}
