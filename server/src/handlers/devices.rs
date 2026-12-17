use askama::Template;
use axum::extract::{Path, Query, State};
use axum::http::StatusCode;
use axum::response::{Html, IntoResponse, Redirect, Response};
use axum::{Extension, Form};
use serde::Deserialize;

use crate::AppState;
use crate::i18n::{Lang, Words, t, t_count, t_params};
use crate::models::{Device, DevicePolicy, DeviceStatus, InstalledApp, TrackedApp};
use crate::security::{self, CurrentAdmin};

/// One phone on the Devices list (design 31 §3.2): the avatar with the connection dot, the name,
/// the one status line (the user's pick C, 2026-11-01, `phone_status::row`), the screen-time bar
/// and the Attention count.
struct DeviceListRow {
    id: i64,
    name: String,
    /// The avatar's letter and colour class, and the phone's own picture over them (server
    /// round C).
    initial: String,
    avatar: &'static str,
    photo: Option<String>,
    /// The avatar's dot (`phone_status::dot`), saying what `line` leads with.
    dot: &'static str,
    /// "4 min today · 100 %", "No contact · last seen 12 min ago · 100 %", "Offline · last seen
    /// 13:05", "Turned off 21:14 · battery was 3 %".
    line: crate::phone_status::Line,
    /// Today's screen-time bar (its fill), under the line while a limit is set and the line says
    /// the screen time.
    meter: Option<i64>,
    /// Attention rows on the phone's page (the red badge).
    attention: usize,
}

/// The letter tiles' colours on the Apps tab (white text 4.5:1 or more on each). A phone's avatar
/// is vibb's peach since the vibb identity (2026-10-22), grey until it is set up.
pub(crate) const AVATAR_COLOURS: [&str; 6] = [
    "avatar-indigo",
    "avatar-orange",
    "avatar-teal",
    "avatar-green",
    "avatar-pink",
    "avatar-purple",
];

#[derive(Template)]
#[template(path = "devices_list.html")]
struct DevicesListTemplate {
    lang: Lang,
    title: String,
    devices: Vec<DeviceListRow>,
    /// Failed 2FA codes before this sign-in (design 22 §3.2.1), until dismissed; the full text
    /// is on Account.
    login_warning: Option<crate::handlers::auth::WarningRow>,
    /// Failed 2FA codes since this sign-in, and the lock (QA 22 Low 9).
    live_warning: Option<crate::handlers::auth::WarningRow>,
    warning_back: &'static str,
    bell: crate::parent_events::Bell,
    /// A device that may not be showing notifications (design 35 §6).
    push_warning: Option<crate::handlers::auth::WarningRow>,
    /// The first opening's offer (2026-11-01, `partials/push_offer.html`); `None` while push is off on this server.
    push_offer: Option<PushOffer>,
    /// Design 116 §4: the family's one row - the newest backup can't be read, or the backup failed (to `/backups`).
    backup_warning: Option<&'static str>,
}
crate::i18n::words!(DevicesListTemplate);

/// What the first opening's card needs: This Device's key and known endpoints, and whether the card's Turn On just
/// came back (`?notice=push_on`).
struct PushOffer {
    key: String,
    subscribed: String,
    done: bool,
}

pub async fn list_devices(
    State(state): State<AppState>,
    lang: Lang,
    session: tower_sessions::Session,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Query(params): Query<std::collections::HashMap<String, String>>,
) -> Response {
    let devices = sqlx::query_as::<_, Device>("SELECT * FROM devices ORDER BY name")
        .fetch_all(&state.db)
        .await
        .unwrap_or_default();
    let zone = crate::display_time::Zone::load(&state.db, lang).await;
    let now = chrono::Utc::now();
    // Which phones are turned off (design 38 §3.4): one read for the whole list. A failed read is
    // no page, as on the summary: guessing "none is off" would show a turned-off phone as online.
    let offs: std::collections::HashMap<i64, crate::parent_events::OffSince> =
        match crate::parent_events::offs_now(&state.db, None).await {
            Ok(rows) => rows
                .iter()
                .filter_map(|row| Some((row.0, crate::parent_events::off_since_of(row, now)?)))
                .collect(),
            Err(err) => {
                tracing::error!(%err, "can't read the phones' power events");
                return crate::i18n::error(
                    lang,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "error.read_phones",
                );
            }
        };

    let mut rows = Vec::with_capacity(devices.len());
    for device in devices {
        let off = offs.get(&device.id);
        rows.push(list_row(&state, device, off, &zone, now).await);
    }

    Html(
        DevicesListTemplate {
            lang,
            title: t(lang, "nav.devices").to_string(),
            devices: rows,
            login_warning: crate::handlers::auth::login_warning_row(
                crate::handlers::auth::login_warning_of(&session)
                    .await
                    .as_ref(),
                lang,
            ),
            live_warning: crate::handlers::auth::live_warning_row(&admin, &zone, now),
            warning_back: "/devices",
            bell: crate::parent_events::Bell::load(&state.db, admin.id).await,
            push_warning: crate::handlers::notifications::warning_row(&state, admin.id, lang).await,
            push_offer: push_offer(&state, params.get("notice").map(String::as_str)).await,
            backup_warning: match crate::handlers::backups::backup_state(&state.db, &state.data_dir)
                .await
                .0
            {
                Some(
                    crate::handlers::backups::BackupProblem::Check
                    | crate::handlers::backups::BackupProblem::NotVibb
                    | crate::handlers::backups::BackupProblem::Migrate
                    | crate::handlers::backups::BackupProblem::NoRoom,
                ) => Some(t(lang, "devices.warning.backup_check")),
                Some(crate::handlers::backups::BackupProblem::Run) => {
                    Some(t(lang, "devices.warning.backup_run"))
                }
                None => None,
            },
        }
        .render()
        .unwrap(),
    )
    .into_response()
}

/// The first opening's card, with every account's active endpoints as This Device reads them (a browser subscribed for
/// another parent shows no card either); no key, no card. A read error is no card too: the script drops a browser's
/// subscription the list doesn't name.
async fn push_offer(state: &AppState, notice: Option<&str>) -> Option<PushOffer> {
    let key = state.push.key.as_ref()?;
    let known = match crate::push::active_endpoint_hashes(&state.db).await {
        Ok(known) => known,
        Err(err) => {
            tracing::error!(%err, "can't read the notification subscriptions");
            return None;
        }
    };
    Some(PushOffer {
        key: key.public.clone(),
        subscribed: known.join(","),
        done: notice == Some("push_on"),
    })
}

/// A phone's row: one in-memory lookup for the connection, its last report, its rules when one
/// is locking, and the Attention count (about 10 small reads, §3.8); `off` from the list's one
/// read of the power events.
async fn list_row(
    state: &AppState,
    device: Device,
    off: Option<&crate::parent_events::OffSince>,
    zone: &crate::display_time::Zone,
    now: chrono::DateTime<chrono::Utc>,
) -> DeviceListRow {
    let connection = connection_of(state, &device, now);
    let facts = crate::attention::facts(state, &device, connection).await;
    // Only counted: no words needed.
    let attention = crate::attention::items(Lang::En, device.id, &facts).len();
    let (lock, screen_time, battery) = if device.enrolled_at.is_some() {
        time_glance(
            state,
            device.id,
            &connection,
            facts.calls_enforced,
            zone,
            now,
        )
        .await
    } else {
        (None, None, None)
    };
    let held = if device.enrolled_at.is_some() {
        held_of(state, device.id, &connection, now).await
    } else {
        None
    };
    let line = crate::phone_status::row(
        &crate::phone_status::Facts {
            connection: &connection,
            off,
            held,
            lock: lock.as_ref(),
            battery,
            low_latched: device.battery_low_since.is_some(),
            screen: screen_time.as_ref(),
            zone_now: None,
        },
        zone,
        now,
    );
    DeviceListRow {
        initial: initial(&device.name),
        avatar: avatar_class(&device),
        photo: avatar_photo(&device),
        meter: meter_of(screen_time.as_ref(), std::slice::from_ref(&line)),
        id: device.id,
        name: device.name,
        dot: crate::phone_status::dot(&connection, off.is_some() || held.is_some(), now).css(),
        line,
        attention,
    }
}

/// The screen-time bar's fill, while a limit is set and one of the `lines` says the screen time
/// (never a bar beside "Offline · last seen 13:05").
pub(crate) fn meter_of(
    screen: Option<&crate::time_state::ScreenTime>,
    lines: &[crate::phone_status::Line],
) -> Option<i64> {
    let said = lines
        .iter()
        .flatten()
        .any(|part| part.hook == Some("screen-time"));
    screen.filter(|_| said).and_then(|s| s.percent())
}

/// The phones' own avatar colours (design 85 §5.1), in the order they are handed out: each class
/// sets `.avatar`'s `--avatar-bg` in `style.css`, every one under the night letter at 9.7:1 or
/// more. `devices.avatar_tone` is an index into it (migration 0138).
pub(crate) const AVATAR_TONES: [&str; 7] = [
    "tone-peach",
    "tone-sky",
    "tone-butter",
    "tone-lilac",
    "tone-sage",
    "tone-teal",
    "tone-rose",
];

/// The tone a new phone takes, as a scalar subquery for the device's own `INSERT` (design 85 §5.2):
/// the first one no phone has; past [AVATAR_TONES]' length, the one the fewest have (the lowest on a
/// tie). One statement, no read before the write, so two phones added at once can't both take the
/// same free tone.
///
/// A stored tone counts by the class it shows ([avatar_class_of]'s `rem_euclid`), so a value out of
/// range (9) holds butter like a 2.
pub(crate) fn next_tone() -> String {
    let count = AVATAR_TONES.len();
    let tones = (0..count)
        .map(|n| format!("({n})"))
        .collect::<Vec<_>>()
        .join(", ");
    format!(
        "(WITH tones(n) AS (VALUES {tones}) \
         SELECT t.n FROM tones t \
         LEFT JOIN devices d ON ((d.avatar_tone % {count}) + {count}) % {count} = t.n \
         GROUP BY t.n ORDER BY COUNT(d.id), t.n LIMIT 1)"
    )
}

/// The `INSERT` of a new phone by its name (bound once), with its tone ([next_tone]), answering its id.
pub(crate) fn insert_device_sql() -> String {
    format!(
        "INSERT INTO devices (name, avatar_tone) VALUES (?, {}) RETURNING id",
        next_tone()
    )
}

/// A phone's avatar class beside `avatar` (also on the Apps tab): grey until it is set up, else
/// its own tone (design 85 §5.4).
pub(crate) fn avatar_class(device: &Device) -> &'static str {
    avatar_class_of(device.enrolled_at.is_some(), device.avatar_tone)
}

/// The phone's own picture's URL over its letter tile (server round C), `None` without one.
pub(crate) fn avatar_photo(device: &Device) -> Option<String> {
    crate::handlers::device_avatar::src_of(device.avatar_hash.as_deref())
}

/// [avatar_class] from whether the phone is set up and its stored tone (the inbox's rows). A tone
/// out of range (a hand-edited row, a later shorter palette) still maps to one, never a panic.
pub(crate) fn avatar_class_of(enrolled: bool, tone: i64) -> &'static str {
    if enrolled {
        AVATAR_TONES[tone.rem_euclid(AVATAR_TONES.len() as i64) as usize]
    } else {
        "avatar-grey"
    }
}

/// The avatar's letter: the name's first letter or digit, upper-cased when that gives one
/// letter ("ß" stays "ß"); an emoji or a flag is skipped rather than cut in half; "?" for none.
pub(crate) fn initial(name: &str) -> String {
    name.chars()
        .find(|c| c.is_alphanumeric())
        .map(|c| {
            let mut upper = c.to_uppercase();
            match (upper.next(), upper.next()) {
                (Some(u), None) => u.to_string(),
                _ => c.to_string(),
            }
        })
        .unwrap_or_else(|| "?".to_string())
}

/// The phone's small picture on the band of its ten own pages (design 84, O1 c; `band::phone`): the list's and the
/// summary's avatar - the letter, the grey of a phone not set up, the photo - with no status dot. It says whose page
/// this is; the name itself is the back link's spoken word.
pub(crate) struct BandAvatar {
    pub initial: String,
    pub avatar: &'static str,
    pub photo: Option<String>,
}

impl BandAvatar {
    pub(crate) fn of(device: &Device) -> Self {
        BandAvatar {
            initial: initial(&device.name),
            avatar: avatar_class(device),
            photo: avatar_photo(device),
        }
    }
}

/// A phone's connection (design 31 §3.10) from the in-memory stream and last access, and the
/// database's last report (which survives a restart).
pub(crate) fn connection_of(
    state: &AppState,
    device: &Device,
    now: chrono::DateTime<chrono::Utc>,
) -> crate::streams::ConnectionState {
    crate::streams::connection_state(&connection_inputs(state, device), now)
}

/// Design 121 §4.3: the quiet a phone that isn't online chose (`phone_status::held`), from its latest report and the
/// parent's Roaming - read only for such a phone (the Devices list's rows). A failed read is no quiet (logged).
pub(crate) async fn held_of(
    state: &AppState,
    device_id: i64,
    connection: &crate::streams::ConnectionState,
    now: chrono::DateTime<chrono::Utc>,
) -> Option<crate::phone_status::Held> {
    use crate::streams::ConnectionState;
    if !matches!(
        connection,
        ConnectionState::Away { .. } | ConnectionState::Offline { .. }
    ) {
        return None;
    }
    let latest = sqlx::query_as::<_, crate::models::DeviceStatus>(
        "SELECT * FROM device_status WHERE device_id = ? ORDER BY reported_at DESC, id DESC LIMIT 1",
    )
    .bind(device_id)
    .fetch_optional(&state.db)
    .await
    .unwrap_or_else(|err| {
        tracing::error!(device_id, %err, "can't read the last report for the quiet");
        None
    });
    let abroad: Option<String> =
        sqlx::query_scalar("SELECT abroad FROM device_policy WHERE device_id = ?")
            .bind(device_id)
            .fetch_optional(&state.db)
            .await
            .unwrap_or_else(|err| {
                tracing::error!(device_id, %err, "can't read the Roaming choice");
                None
            });
    crate::phone_status::held(
        connection,
        latest.as_ref(),
        abroad.as_deref().unwrap_or("off"),
        now,
    )
}

/// The signals [connection_of] combines (About This Phone also reads the last contact from them).
pub(crate) fn connection_inputs(
    state: &AppState,
    device: &Device,
) -> crate::streams::ConnectionInputs {
    crate::streams::ConnectionInputs {
        enrolled: device.enrolled_at.is_some(),
        has_token: device.token_hash.is_some(),
        stream: state.command_streams.state(device.id),
        last_access: state.limits.last_access(device.id).map(|a| a.at),
        last_seen: device
            .last_seen_at
            .as_deref()
            .and_then(crate::display_time::parse_db_utc),
        started: Some(state.command_streams.started()),
    }
}

/// The lock badge, today's screen time and the battery (design 35 §2.5) from the phone's last
/// report (design 31 §3.10, M4), for the Devices list: one small read, and the rules only while one
/// locks the phone. A failed read is logged and shows none of them.
pub(crate) async fn time_glance(
    state: &AppState,
    device_id: i64,
    connection: &crate::streams::ConnectionState,
    calls_enforced: bool,
    zone: &crate::display_time::Zone,
    now: chrono::DateTime<chrono::Utc>,
) -> (
    Option<crate::time_state::LockBadge>,
    Option<crate::time_state::ScreenTime>,
    Option<crate::phone_status::Battery>,
) {
    type Latest = (String, String, Option<String>, Option<i64>, Option<bool>);
    let latest: Option<Latest> = sqlx::query_as(
        "SELECT reported_at, lock_reason, time_state_json, battery_level, battery_charging \
         FROM device_status WHERE device_id = ? ORDER BY reported_at DESC, id DESC LIMIT 1",
    )
    .bind(device_id)
    .fetch_optional(&state.db)
    .await
    .unwrap_or_else(|err| {
        tracing::error!(device_id, %err, "can't read the last report for the time badge");
        None
    });
    let battery = latest
        .as_ref()
        .and_then(|l| crate::phone_status::Battery::of(l.3, l.4));
    let Some((reported_at, report)) = latest
        .as_ref()
        .and_then(|(at, reason, json, ..)| time_report(at, reason, json.as_deref()))
    else {
        return (None, None, battery);
    };
    // Every effective rule's days (an end is shown only if none locks at it), only while a rule
    // locks the phone. A rule whose days don't read is kept as "always on" (no end).
    let mut rules = Vec::new();
    if report.active_rule_id.is_some() && report.locking() {
        // Design 93 §4.5: the served rows, so a rule turned on now is named and can show its end.
        rules = crate::lock_now::badge_rows(&state.db, device_id, now).await;
    }
    let (lock, screen) = badge_and_screen(
        &report,
        reported_at,
        &rules,
        connection,
        calls_enforced,
        zone,
        now,
    );
    (lock, screen, battery)
}

/// A report's time and its typed `time_state` (or, without one, its lock reason).
pub(crate) fn time_report(
    reported_at: &str,
    lock_reason: &str,
    time_state_json: Option<&str>,
) -> Option<(chrono::DateTime<chrono::Utc>, crate::time_state::TimeReport)> {
    use crate::time_state::TimeReport;
    let reported_at = crate::display_time::parse_db_utc(reported_at)?;
    let report = time_state_json
        .and_then(TimeReport::parse)
        .unwrap_or_else(|| TimeReport::from_lock_reason(lock_reason));
    Some((reported_at, report))
}

/// The badge and the bar from a report and the phone's effective rules (the Devices list's and the
/// summary's header).
pub(crate) fn badge_and_screen(
    report: &crate::time_state::TimeReport,
    reported_at: chrono::DateTime<chrono::Utc>,
    rules: &[crate::time_rules::TimeRuleRow],
    connection: &crate::streams::ConnectionState,
    calls_enforced: bool,
    zone: &crate::display_time::Zone,
    now: chrono::DateTime<chrono::Utc>,
) -> (
    Option<crate::time_state::LockBadge>,
    Option<crate::time_state::ScreenTime>,
) {
    use crate::time_state::{BadgeContext, lock_badge, screen_time};
    (
        lock_badge(
            &report.named_by(rules, zone.lang()),
            &BadgeContext {
                rules: &crate::time_state::rule_days(rules),
                reported_at,
                connection,
                calls_enforced,
            },
            zone,
            now,
        ),
        screen_time(report, zone, now),
    )
}

/// Design 163 D5: the phone's bedtime window starting on `today` (Phone Setup's zone), "21:00"; `None` without a
/// bedtime, on a day without one, or for one that doesn't read.
pub(crate) fn bedtime_today(
    rules: &[crate::time_rules::TimeRuleRow],
    today: chrono::NaiveDate,
) -> Option<String> {
    use chrono::Datelike;
    let bedtime = rules.iter().find(|r| r.bedtime)?;
    bedtime.to_policy().ok()?;
    let days = crate::time_rules::parse_days(&bedtime.days_json).ok()?;
    let window = (*days.get(today.weekday().num_days_from_monday() as usize)?)?;
    Some(format!("{:02}:{:02}", window.start / 60, window.start % 60))
}

/// Design 163 D3, D5: Screen Time's row value - "55 min left today" or "Used up today" while a limit is set (the
/// Quick Actions tile's words, `quick_actions::left_words`), "40 min today" without one; the phone's day in the
/// fallback zone ("… on 13 Oct").
pub(crate) fn screen_row_value(lang: Lang, screen: &crate::time_state::ScreenTime) -> String {
    crate::handlers::quick_actions::left_words(lang, screen).unwrap_or_else(|| screen.words(lang))
}

/// A managed phone (an app list or managed calls) without a Parent PIN: its Settings can't be
/// opened on the phone (the device page's red card, an Attention alarm).
pub(crate) fn managed_without_pin(policy: &DevicePolicy) -> bool {
    (policy.allowlist_json.is_some() || policy.any_channel_managed())
        && policy.override_pin_hash.is_none()
}

/// Design 114 §5.8: the phone has its Parent PIN (each phone's own, `device_policy.override_pin_hash`) - no setup code,
/// QR or typed, is made without it, so no phone enrols without the PIN that opens it offline.
pub(crate) async fn parent_pin_set(db: &sqlx::SqlitePool, id: i64) -> Result<bool, sqlx::Error> {
    sqlx::query_scalar(
        "SELECT EXISTS(SELECT 1 FROM device_policy WHERE device_id = ? AND override_pin_hash IS NOT NULL)",
    )
    .bind(id)
    .fetch_one(db)
    .await
}

/// A phone's name is at most this many characters (it fills a row and a page title).
pub(crate) const MAX_DEVICE_NAME_CHARS: usize = 40;

/// Add Phone, step 1 of 3 (design 31 §3.7): the name.
#[derive(Template)]
#[template(path = "device_add.html")]
struct DeviceAddTemplate {
    lang: Lang,
    title: String,
    /// What was typed, after a refusal.
    name: String,
    error: Option<&'static str>,
    max_name: usize,
}
crate::i18n::words!(DeviceAddTemplate);

fn device_add_page(
    status: StatusCode,
    name: String,
    error: Option<&'static str>,
    lang: Lang,
) -> Response {
    let page = DeviceAddTemplate {
        lang,
        title: t(lang, "devices.list.add").to_string(),
        name,
        error,
        max_name: MAX_DEVICE_NAME_CHARS,
    };
    match page.render() {
        Ok(html) => (status, Html(html)).into_response(),
        Err(err) => {
            tracing::error!(%err, "couldn't render Add Phone");
            StatusCode::INTERNAL_SERVER_ERROR.into_response()
        }
    }
}

pub async fn new_device_form(lang: Lang) -> Response {
    device_add_page(StatusCode::OK, String::new(), None, lang)
}

/// Why a (trimmed) phone name is refused, `None` when it is fine: Add Phone's rule and Advanced's rename share it
/// (not empty, at most [MAX_DEVICE_NAME_CHARS] characters; names need not be unique).
pub(crate) fn device_name_refusal(lang: Lang, name: &str) -> Option<&'static str> {
    if name.is_empty() {
        Some(t(lang, "devices.add.name_empty"))
    } else if name.chars().count() > MAX_DEVICE_NAME_CHARS {
        Some(t(lang, "devices.add.name_long"))
    } else {
        None
    }
}

#[derive(Deserialize)]
pub struct CreateDeviceForm {
    #[serde(default)]
    pub(crate) name: String,
}

/// "Next" on Add Phone: the phone is made (no code yet) and the flow goes on to Connect
/// (`/devices/{id}/provision`: the QR code or a setup code). An empty or too long name renders
/// the form again (400) with what was typed and the reason under the field.
pub async fn create_device(
    State(state): State<AppState>,
    lang: Lang,
    Form(form): Form<CreateDeviceForm>,
) -> axum::response::Response {
    let name = form.name.trim();
    let refusal = device_name_refusal(lang, name);
    if let Some(why) = refusal {
        let typed: String = name.chars().take(MAX_DEVICE_NAME_CHARS * 4).collect();
        return device_add_page(StatusCode::BAD_REQUEST, typed, Some(why), lang);
    }
    match insert_device_with_policy(&state, name).await {
        Ok(id) => Redirect::to(&format!("/devices/{id}/provision")).into_response(),
        Err(err) => {
            tracing::error!(?err, "failed to create device");
            crate::i18n::error(
                lang,
                axum::http::StatusCode::INTERNAL_SERVER_ERROR,
                "error.create_device",
            )
        }
    }
}

/// The device row and its `device_policy` row go in one transaction: a device without a policy
/// row can't exist, since `device_api::build_policy` refuses to serve one (500) rather than
/// invent a default.
///
/// No enrollment code yet: Connect makes one ("New Setup Code", shown once) or the setup QR does
/// (design 22 §3.1) - a code made here could never be shown again.
async fn insert_device_with_policy(state: &AppState, name: &str) -> Result<i64, sqlx::Error> {
    let mut tx = state.db.begin().await?;
    let id: i64 = sqlx::query_scalar(&insert_device_sql())
        .bind(name)
        .fetch_one(&mut *tx)
        .await?;

    // Kiosk mode on, with the full always-on feature set, for every device - see
    // `update_policy` and this repo's CLAUDE.md (`kiosk_desired` is no longer admin-configurable).
    // Kid Settings (the Quick Controls screen) starts with Wi-Fi, Bluetooth and brightness on;
    // devices created before 2026-10-06 keep the column default (none). The notification filter
    // (Advanced › Updates & notifications) starts on (2026-10-21, the user: "Varselfilter kan
    // gjerne være på som standard"); phones created before keep what they have - the column
    // default (0, migration 0036) is not changed, so no migration. Android's lock is the only lock
    // (design 132): it takes effect when the Child PIN is set - until then `kid_lock` is null, no
    // lock at all. Calls and SMS start "Styrt" (2026-11-23, the user: "jeg er ok med at
    // default er bare kontakter"): only the contacts the parent adds, the emergency menu always; phones created before
    // keep their modes (0130's column defaults `unmanaged` are not changed, so no migration).
    sqlx::query(
        "INSERT INTO device_policy (device_id, kiosk_desired, lock_task_features, \
         quick_controls_mask, notification_auto_cancel, calls_mode, sms_mode) \
         VALUES (?, 1, ?, ?, 1, ?, ?)",
    )
    .bind(id)
    .bind(DEFAULT_LOCK_TASK_FEATURES)
    .bind(DEFAULT_QUICK_CONTROLS)
    .bind(NEW_PHONE_CHANNEL_MODE)
    .bind(NEW_PHONE_CHANNEL_MODE)
    .execute(&mut *tx)
    .await?;

    // Design 126 C1: "Ads & tracking" on for a new phone - its own override, written only while the list is off for
    // every phone (an override equal to the switch would pin the phone against a later change of it). Phones created
    // before keep what they have.
    let ads: Option<(i64, bool)> = sqlx::query_as(
        "SELECT id, enabled FROM dns_blocklists WHERE name = ? AND url = ? ORDER BY id LIMIT 1",
    )
    .bind(crate::models::SEEDED_ADS_LIST.0)
    .bind(crate::models::SEEDED_ADS_LIST.1)
    .fetch_optional(&mut *tx)
    .await?;
    if let Some(list) = ads_default_override(ads) {
        sqlx::query(
            "INSERT INTO device_blocklist_overrides (device_id, blocklist_id, enabled) VALUES (?, ?, 1)",
        )
        .bind(id)
        .bind(list)
        .execute(&mut *tx)
        .await?;
    }

    // Design 108 (L10): every allowlist writer prunes - a new phone has no registrations, so nothing goes.
    crate::unified_push::prune_disallowed(&mut tx, id).await?;
    tx.commit().await?;
    Ok(id)
}

/// A new phone's `calls_mode` and `sms_mode` ([insert_device_with_policy]): "managed", contacts only.
pub(crate) const NEW_PHONE_CHANNEL_MODE: &str = "managed";

/// Design 126 C1: the blocklist a new phone gets switched on by its own override - the seeded ads list `(id,
/// enabled)` when it exists and is off for every phone; none when it is missing or already on.
pub(crate) fn ads_default_override(list: Option<(i64, bool)>) -> Option<i64> {
    match list {
        Some((id, false)) => Some(id),
        _ => None,
    }
}

#[derive(Template)]
#[template(path = "enroll_code.html")]
struct EnrollCodeTemplate {
    lang: Lang,
    title: String,
    device: Device,
    code: String,
    /// When it stops working (local, `Zone::until`).
    until: String,
    /// The phone is enrolled: using the code cuts the enrolled phone off (recovery).
    enrolled: bool,
    /// The band's back link and its spoken name ([setup_back]).
    back_href: String,
    back_label: String,
    /// Until when typed codes are paused (local), when they are (too many wrong ones this hour).
    paused_until: Option<String>,
}
crate::i18n::words!(EnrollCodeTemplate);

/// Where the two setup pages (the typed code's, the QR code's) go back to, and that page's name (design 84 §2):
/// where the page was opened from - Advanced › Connection for a connected phone, the summary's Connect This Phone
/// group (`#access`) for one not set up yet.
pub(crate) fn setup_back(lang: Lang, device: &Device) -> (String, String) {
    if device.enrolled_at.is_some() {
        (
            format!("/devices/{}/advanced#connection", device.id),
            t(lang, "device.page.advanced").to_string(),
        )
    } else {
        (
            format!("/devices/{}#access", device.id),
            device.name.clone(),
        )
    }
}

/// "New Setup Code" on Connect and Advanced › Connection (design 22 §3.1): a typed code (8
/// characters, 15 minutes), shown on this response only - only its hash is stored, and the page is
/// `no-store`. Replaces any live code. Also the recovery path for an enrolled phone: using the
/// code gives it a new token and retires the old one. While typed codes are paused the code is
/// still made, and the page says from when it works (a setup QR code works at once).
pub async fn regenerate_code(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
) -> Response {
    let device = match sqlx::query_as::<_, Device>("SELECT * FROM devices WHERE id = ?")
        .bind(id)
        .fetch_optional(&state.db)
        .await
    {
        Ok(Some(device)) => device,
        Ok(None) => return StatusCode::NOT_FOUND.into_response(),
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't read the phone for a setup code");
            return StatusCode::INTERNAL_SERVER_ERROR.into_response();
        }
    };
    // Design 114 §5.8: no setup code for a phone without its Parent PIN - back to Connect, which asks for it.
    match parent_pin_set(&state.db, id).await {
        Ok(true) => {}
        Ok(false) => {
            return axum::response::Redirect::to(&format!("/devices/{id}/provision#qr"))
                .into_response();
        }
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't read the phone's Parent PIN");
            return StatusCode::INTERNAL_SERVER_ERROR.into_response();
        }
    }
    // Design 129b D3: without LAUNCHER_SIGNATURE_CHECKSUM no code of either kind is made (no phone could enrol with
    // it): back to Connect, whose setup-code group says the server needs setting up.
    if !crate::device_key::routes::checksum_set(&state) {
        return axum::response::Redirect::to(&format!("/devices/{id}/provision#setup-code"))
            .into_response();
    }
    let kind = crate::enrollment::Kind::Typed;
    let (code, expires_at) = match crate::enrollment::new_code(&state, id, kind).await {
        Ok(made) => made,
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't make an enrollment code");
            return crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.make_code");
        }
    };
    security::record_security_event(
        &state.db,
        "enroll_code_created",
        Some(&admin.username),
        None,
        Some(
            security::Detail::words(
                "security.detail.code_created",
                &[("name", &device.name), ("device", &id.to_string())],
            )
            .with_facts(format!("device {id}")),
        ),
    )
    .await;
    let zone = crate::display_time::Zone::load(&state.db, lang).await;
    let now = chrono::Utc::now();
    let (back_href, back_label) = setup_back(lang, &device);
    let page = EnrollCodeTemplate {
        lang,
        back_href,
        back_label,
        title: t_params(lang, "devices.code.page_title", &[("name", &device.name)]),
        code: crate::enrollment::display(&code),
        until: zone.until_db(&expires_at, now),
        enrolled: device.enrolled_at.is_some(),
        paused_until: state
            .enrollment
            .typed_paused_until(now)
            .map(|until| zone.until(until, now)),
        device,
    };
    match page.render() {
        Ok(html) => (
            [(axum::http::header::CACHE_CONTROL, "no-store")],
            Html(html),
        )
            .into_response(),
        Err(err) => {
            tracing::error!(%err, "couldn't render the setup code page");
            StatusCode::INTERNAL_SERVER_ERROR.into_response()
        }
    }
}

#[derive(Deserialize)]
pub struct RevokeForm {
    #[serde(default)]
    confirm: String,
}

/// "Disconnect Phone" on Advanced › Connection ("Revoke access", design 22 §3.1): the phone's
/// token stops working at once and its open streams end. The phone keeps enforcing what it has and
/// says "access revoked - enroll again"; a new code (above) connects it again. Needs the confirm
/// box (else nothing happens). Back to the Connection group, with the flash in it.
pub async fn revoke_access(
    State(state): State<AppState>,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<RevokeForm>,
) -> Response {
    if form.confirm != "yes" {
        return crate::settings_log::refused(Redirect::to(&format!(
            "/devices/{id}/advanced?notice=revoke_unconfirmed#connection"
        )));
    }
    let revoked = sqlx::query_scalar::<_, String>(
        // Design 129 (code QA H1): nor can a lost enrolment answer be asked for again.
        // Design 129b: nor an exempt one; the exception and the waiting attempts go too.
        "UPDATE devices SET token_hash = NULL, enroll_used_code_hash = NULL, enroll_used_expires_at = NULL, \
         enroll_used_spki_sha256 = NULL, enroll_used_proof_rs = NULL, key_exempt_at = NULL, \
         key_exempt_reason = NULL, key_exempt_by = NULL WHERE id = ? RETURNING name",
    )
    .bind(id)
    .fetch_optional(&state.db)
    .await;
    if let Err(err) = sqlx::query("DELETE FROM enroll_key_attempts WHERE device_id = ?")
        .bind(id)
        .execute(&state.db)
        .await
    {
        tracing::error!(device_id = id, %err, "couldn't forget the phone's enrolment attempts");
    }
    let name = match revoked {
        Ok(Some(name)) => name,
        Ok(None) => return StatusCode::NOT_FOUND.into_response(),
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't revoke the device's access");
            return StatusCode::INTERNAL_SERVER_ERROR.into_response();
        }
    };
    state.tokens.refresh(&state.db, id, None).await;
    // Design 129: the phone's hardware key stops signing with its bearer.
    crate::device_key::remove_keys(&state, id).await;
    state.command_streams.close_device(id);
    security::record_security_event(
        &state.db,
        "access_revoked",
        Some(&admin.username),
        None,
        Some(security::Detail::facts(format!("{name} (device {id})"))),
    )
    .await;
    Redirect::to(&format!(
        "/devices/{id}/advanced?notice=access_revoked#connection"
    ))
    .into_response()
}

/// The command "Leave Tailnet…" queues (security review S-L10; `contracts/core/leave_tailnet.json`).
pub const LEAVE_TAILNET: &str = "leave_tailnet";

/// "Leave Tailnet…" on Advanced › Connection (security review S-L10): queues `leave_tailnet` - the phone stops its
/// tailnet connection and forgets its node (the joined mark, any key, the node state), and reaches this server on
/// its direct address from then on. It waits for the phone however long it takes, like a lock. Behind a ticked box;
/// back to `#connection` with a flash either way.
pub async fn leave_tailnet(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<RevokeForm>,
) -> Response {
    if form.confirm != "yes" {
        return crate::settings_log::refused(Redirect::to(&format!(
            "/devices/{id}/advanced?notice=tailnet_unconfirmed#connection"
        )));
    }
    match crate::handlers::locate::queue_command(&state, id, LEAVE_TAILNET, &admin).await {
        Ok(true) => {
            security::record_security_event(
                &state.db,
                "device_command_queued",
                Some(&admin.username),
                None,
                Some(security::Detail::facts(LEAVE_TAILNET)),
            )
            .await;
            Redirect::to(&format!(
                "/devices/{id}/advanced?notice=tailnet_leave_queued#connection"
            ))
            .into_response()
        }
        Ok(false) => crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found"),
        Err(err) => {
            tracing::error!(device_id = id, %err, "can't queue leave_tailnet");
            crate::i18n::error(
                lang,
                StatusCode::INTERNAL_SERVER_ERROR,
                "error.command_send",
            )
        }
    }
}

/// POST `/devices/{id}/server-tls/{action}` (design 76 R-4): the parent's one-shot on the certificate check - `off`
/// ("Turn off the certificate check", behind its confirm), `watch` ("Turn it on again") or `on` ("Turn the check on
/// now"). At once: stored, its own security event with the parent's name (`server_tls_off` / `server_tls_on`, never
/// the settings log's generic save), for `off` a push to every parent, and an SSE nudge so the phone syncs now.
pub async fn server_tls(
    State(state): State<AppState>,
    lang: Lang,
    Path((id, action)): Path<(i64, String)>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<RevokeForm>,
) -> Response {
    use crate::server_tls::Action;
    let Some(action) = Action::of(&action) else {
        return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found");
    };
    if action == Action::Off && form.confirm != "yes" {
        return crate::settings_log::refused(Redirect::to(&format!(
            "/devices/{id}/advanced?notice=server_tls_unconfirmed#server-tls"
        )));
    }
    let Some(phone) = crate::parent_events::Phone::load(&state.db, id).await else {
        return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found");
    };
    let now = chrono::Utc::now();
    let stored = async {
        let mut tx = state.db.begin().await?;
        let row = crate::server_tls::load(&mut *tx, id).await?;
        // "Turn it on again" is the way back from `off` only (code QA nit): from `watching` or `on` it would restart
        // the window or leave `on` without anyone deciding to.
        if action == Action::Watch && row.state != crate::server_tls::State::Off {
            return Ok(false);
        }
        crate::server_tls::store(
            &mut *tx,
            id,
            &crate::server_tls::by_parent(&row, action, admin.name(), now),
        )
        .await?;
        tx.commit().await?;
        Ok::<_, sqlx::Error>(true)
    };
    match stored.await {
        Ok(true) => {}
        Ok(false) => {
            return crate::settings_log::refused(Redirect::to(&format!(
                "/devices/{id}/advanced?notice=server_tls_unchanged#server-tls"
            )));
        }
        Err(err) => {
            tracing::error!(device_id = id, %err, "can't store the certificate check");
            return crate::i18n::error(
                lang,
                StatusCode::INTERNAL_SERVER_ERROR,
                "error.save_failed",
            );
        }
    }
    security::record_security_event(
        &state.db,
        action.event(),
        Some(&admin.username),
        None,
        Some(
            security::Detail::words(action.sentence(), &[("phone", phone.name.as_str())])
                .with_facts(format!("device {id}")),
        ),
    )
    .await;
    if action == Action::Off {
        crate::parent_events::raise_logged(
            &state,
            &crate::parent_events::server_tls_off(&phone, admin.name(), now),
        )
        .await;
    }
    let _ = state.command_notify.send(id);
    Redirect::to(&format!(
        "/devices/{id}/advanced?notice={}#server-tls",
        action.notice()
    ))
    .into_response()
}

/// A phone's connection to this server, for Advanced › Connection and the not-enrolled card
/// (design 22 §3.1, design 31 §3.2): times in the Phone Setup zone.
pub struct AccessCard {
    /// The phone has a working token.
    pub has_token: bool,
    /// While a code is live: "Setup code" or "Setup QR code", and until when ("14:05").
    pub live_code: Option<(&'static str, String)>,
    /// Until when typed codes are paused after too many wrong ones this hour ("14:05").
    pub typed_paused_until: Option<String>,
    /// The flash after Disconnect Phone: the text, and whether it is a refusal.
    pub notice: Option<(&'static str, bool)>,
    /// The last report says the phone is on the tailnet (`tailnet_joined`): "Leave Tailnet…" shows. Set by
    /// Advanced only.
    pub tailnet_joined: bool,
}

impl AccessCard {
    /// How many wrong typed codes in an hour pause them (for the warning's sentence).
    pub fn pause_failures(&self) -> u32 {
        crate::enrollment::TYPED_PAUSE_FAILURES
    }
}

pub(crate) fn access_card(
    state: &AppState,
    device: &Device,
    notice: Option<&str>,
    zone: &crate::display_time::Zone,
    now: chrono::DateTime<chrono::Utc>,
) -> AccessCard {
    let live_code = match (
        &device.enrollment_code_kind,
        &device.enrollment_code_expires_at,
    ) {
        (Some(kind), Some(expires)) => {
            chrono::NaiveDateTime::parse_from_str(expires, "%Y-%m-%d %H:%M:%S")
                .ok()
                .map(|t| t.and_utc())
                .filter(|t| *t > now)
                .map(|t| {
                    (
                        crate::i18n::t(
                            zone.lang(),
                            if kind == "qr" {
                                "devices.access.live_qr"
                            } else {
                                "devices.access.live_code"
                            },
                        ),
                        zone.until(t, now),
                    )
                })
        }
        _ => None,
    };
    AccessCard {
        has_token: device.token_hash.is_some(),
        live_code,
        typed_paused_until: state
            .enrollment
            .typed_paused_until(now)
            .map(|until| zone.until(until, now)),
        notice: notice.and_then(|code| access_notice(zone.lang(), code)),
        tailnet_joined: false,
    }
}

fn access_notice(lang: Lang, code: &str) -> Option<(&'static str, bool)> {
    Some(match code {
        "access_revoked" => (t(lang, "devices.access.disconnected"), false),
        "revoke_unconfirmed" | "tailnet_unconfirmed" => {
            (t(lang, "devices.access.unconfirmed"), true)
        }
        "tailnet_leave_queued" => (t(lang, "devices.access.tailnet_leave_queued"), false),
        _ => return None,
    })
}

/// One row in the unified Apps list - either an app the device has actually reported installed
/// (`status` is `Preinstalled` or `Installed`), or a catalog (`tracked_apps`) app it doesn't have
/// yet (`status` is `NotInstalled`). Replaces what used to be two separate lists/cards ("Allowed
/// apps" from `device_status.installed_apps_json`, "Apps to install" from the full `tracked_apps`
/// catalog) - an app that's both installed *and* in the catalog now gets exactly one row, not two
/// independently-checkable ones telling two different, sometimes-contradictory stories.
///
/// `package_name` can be empty only for a manual-upload catalog app nobody's typed a package name
/// for yet - it can never be matched against a real installed app by name, so it always shows as
/// `NotInstalled` until an admin adds one (see `tracked_apps.rs`).
#[derive(Clone)]
pub(crate) struct UnifiedAppRow {
    pub(crate) package_name: String,
    /// The name the kid sees: this phone's own name, else the catalog's, else the app's own.
    pub(crate) label: String,
    /// The app's own name (the phone's label, a catalog app's name) when `label` differs, for the
    /// row's sub-line - the Apps tab's Katalog does the same (`tracked_apps::catalog_row`).
    pub(crate) own_label: Option<String>,
    pub(crate) tracked_app_id: Option<i64>,
    pub(crate) is_launcher: bool,
    pub(crate) checked: bool,
    /// Precomputed display text rather than a template-side call to `status.label()` - lets a
    /// `NotInstalled` row show live download progress ("Installing 42%") instead of the plain
    /// static label when a fresh `device_install_progress` row exists for it - see `app_rows`.
    pub(crate) status_label: String,
    /// True exactly when `status_label` carries a live percentage - drives Device › Apps'
    /// self-polling reload (there's no push mechanism to this page, so it has to ask again) rather
    /// than the template trying to parse `status_label`'s text back apart.
    pub(crate) is_installing: bool,
    /// True when the device reported a failed install attempt for this app that hasn't cleared yet
    /// (see `device_install_progress.failed`) - a separate flag from `is_installing` so
    /// Device › Apps can style it distinctly rather than parsing `status_label`'s text.
    pub(crate) install_failed: bool,
    /// Precomputed rather than compared in the template (`status == AppRowStatus::NotInstalled`) -
    /// flags a catalog app that's checked but has nothing to actually push yet (no GitHub release
    /// synced, or a manual-upload app nobody's uploaded a build to yet). Selecting it used to
    /// silently do nothing until a release showed up, with no indication why.
    pub(crate) show_no_release_hint: bool,
    /// What the phone's report says about the app's camera and special accesses (design 68), for an installed app.
    pub(crate) access: Option<crate::app_permissions::AppAccess>,
    /// The phone's last report has the app installed and not preinstalled: the lock-screen media switch's apps
    /// (2026-11-04, `app_permissions::lock_media_offered`) - the Permissions are a third-party app's.
    pub(crate) third_party: bool,
}

/// The six parent-facing LockTask features, decoded from/encoded into the
/// raw `lock_task_features` bitmask Android's `setLockTaskFeatures` expects.
/// Not exposing `LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK` (64) - no
/// clear parent-facing meaning.
const LOCK_FEATURE_SYSTEM_INFO: i64 = 1;
const LOCK_FEATURE_NOTIFICATIONS: i64 = 2;
const LOCK_FEATURE_HOME: i64 = 4;
const LOCK_FEATURE_OVERVIEW: i64 = 8;
const LOCK_FEATURE_GLOBAL_ACTIONS: i64 = 16;
const LOCK_FEATURE_KEYGUARD: i64 = 32;

/// None of the six are admin-configurable anymore - see `update_policy`'s doc comment on why each
/// one is always on whenever kiosk mode is - so this is just the one value `lock_task_features`
/// ever takes for a kiosk-mode device. Used both there and in `create_device`, so a newly enrolled
/// device starts with the exact same features a save from the device detail page would produce.
const DEFAULT_LOCK_TASK_FEATURES: i64 = LOCK_FEATURE_SYSTEM_INFO
    | LOCK_FEATURE_HOME
    | LOCK_FEATURE_OVERVIEW
    | LOCK_FEATURE_KEYGUARD
    | LOCK_FEATURE_NOTIFICATIONS
    | LOCK_FEATURE_GLOBAL_ACTIONS;

/// Bits for `quick_controls_mask` - which switches show up on the launcher's kid Settings page
/// (swipe left from Home; the launcher's `ui/kidsettings/KidSettingsActivity`, its
/// `QuickControlFeature`), the kid-facing replacement for Android's native Quick Settings shade.
pub(crate) const QUICK_CONTROL_WIFI: i64 = 1;
pub(crate) const QUICK_CONTROL_BLUETOOTH: i64 = 2;
pub(crate) const QUICK_CONTROL_BRIGHTNESS: i64 = 4;
/// The sound row (design 18): Sound / Silent (vibrate). It only shows the row - the volume keys
/// still change the sound. A launcher before design 18 ignores the bit.
pub(crate) const QUICK_CONTROL_SOUND: i64 = 8;
/// Touch sounds and vibration (design r9 §4): Android's two switches for taps. They need the
/// "Modify system settings" app-op the clock format uses, so the bit is **not** in the default: the
/// parent turns it on after granting it. A launcher before r9 ignores the bit.
pub(crate) const QUICK_CONTROL_TOUCH: i64 = 16;
/// The kid's own Mobildata switch (design 97 §4.3): Off = only Vibb uses mobile data. Set on the Mobilnett page
/// (`group=kid-mobile`), never by the Home Screen form, which keeps it. In a new device's default (D3); an existing
/// phone's mask is not changed. A launcher before design 97 ignores the bit.
pub(crate) const QUICK_CONTROL_MOBILE_DATA: i64 = 32;
/// The kid's own Flymodus switch (design 98 §6.1): shown on the phone once Vibb One is the Digital assistant. Set by
/// the Home Screen form. In a new device's default (D1); an existing phone's mask is not changed.
pub(crate) const QUICK_CONTROL_AIRPLANE: i64 = 64;
/// Snarveier, the kid's quick panel in the shade (design 99 §5.1): its items follow the bits above. Set by the Home
/// Screen form. In a new device's default and set on every existing phone by migration 0148 (D2: Home's flashlight
/// tile goes in the same launcher).
pub(crate) const QUICK_CONTROL_SHORTCUTS: i64 = 128;
/// The kid's Roter skjermen switch (design 157 D2): Android's auto-rotate, written with the "Modify system settings"
/// app-op (`write_settings`, as touch and sound). Set by the Home Screen form. In a new device's default and set on
/// every existing phone by migration 0192 (Q3). A launcher before design 157 ignores the bit.
pub(crate) const QUICK_CONTROL_ROTATE: i64 = 256;
/// A new device's `quick_controls_mask`: every switch on but touch (`insert_device_with_policy`), the kid's Mobildata
/// switch included (design 97 D3), Flymodus (design 98 D1), Snarveier (design 99 D2) and Roter skjermen (design 157 D2).
pub(crate) const DEFAULT_QUICK_CONTROLS: i64 = QUICK_CONTROL_WIFI
    | QUICK_CONTROL_BLUETOOTH
    | QUICK_CONTROL_BRIGHTNESS
    | QUICK_CONTROL_SOUND
    | QUICK_CONTROL_MOBILE_DATA
    | QUICK_CONTROL_AIRPLANE
    | QUICK_CONTROL_SHORTCUTS
    | QUICK_CONTROL_ROTATE;

/// The answer card (design 100 §14.4): the request's id (the form's `request`), its sub-line - the
/// event's own words, "14:02 · Skjermtiden er brukt opp" -, and what its minute buttons do when that
/// isn't what the words suggest (D9, QA R2-M2: decided now): `pauses` - they pause the rules in force;
/// `adds` - asked under a rule that no longer locks, they add screen time (code QA L9). Design 153 §5.5: a group's
/// request has its own card - `anchor` `ask-g{gid}` (screen time's `ask`), the group's current name, and `locked`: the
/// phone's fresh report says a rule or used-up screen time locks it, so the minutes may go unused (the quiet (i)).
struct AskCard {
    anchor: String,
    group: Option<String>,
    request: String,
    sub: String,
    pauses: bool,
    adds: bool,
    locked: bool,
    /// Design 156 §4: the login ask's card (`#ask-login`): "… ber om innlogging", "10 min · Nei".
    login: bool,
}

#[derive(Template)]
#[template(path = "device_detail.html")]
struct DeviceDetailTemplate {
    lang: Lang,
    title: String,
    device: Device,
    /// The header (design 31 §3.2 item 1; the user's pick C, 2026-11-01): the avatar with the
    /// connection's dot, the name and `status`.
    avatar: &'static str,
    initial: String,
    /// The phone's own picture (server round C): the header's avatar is its picker, and a refused
    /// upload's reason (`?avatar=`) is said under it.
    photo: Option<String>,
    avatar_error: Option<String>,
    connection: crate::streams::ConnectionState,
    /// The avatar's dot (`phone_status::dot`), saying what `status` leads with.
    dot: &'static str,
    /// The one line under the picture (`phone_status::header`, joined by `one_line`, design 101): "Online · Test
    /// since 22:19 · 100 %"; "No contact · last seen 12 min ago · 100 %"; "Turned off 21:14 · battery was 3 %" or
    /// "Offline · last seen 13:05" alone.
    status: crate::phone_status::Line,
    /// The Attention rows, the same list the Devices list counts.
    attention: Vec<crate::attention::AttentionItem>,
    /// Design 24b: the quick actions Lock again and Unlock for 2 h…, the foreign-app warning, the
    /// blocked apps with Allow these apps…, the last relock's findings.
    relock: crate::handlers::window_relock::RelockCard,
    /// Activity (design 48): one row to its page, and the commands that can still be cancelled
    /// with Cancel back here (the user's pick B, 2026-11-13).
    activity: crate::handlers::activity::Summary,
    /// Design 93: Quick Actions' three tiles, their sheets and the row while the phone is open for setup.
    qa: crate::handlers::quick_actions::QuickActions,
    /// Design 100 §14.4: the kid's open request for more time - the answer card right after the
    /// header, until a parent answers it or the phone's day ends; a request's push opens `#ask`. Design 153 §5.5: one
    /// card per open request - screen time's first, then each group's (`#ask-g{gid}`), the oldest ask first.
    asks: Vec<AskCard>,
    /// A lift form's or the Regler sheet's flash (`?done=`): the summary group ("quick"), its words
    /// (a rule turned on now's name and end filled in, design 93), refused.
    done: Option<(&'static str, String, bool)>,
    /// A phone not set up without its Parent PIN says so (it has no Attention rows, qa-31-s10-code L1), and gets no
    /// setup code until it is set (design 114 §5.8).
    no_parent_pin: bool,
    /// The lifts End now can still end (`can_end`; the running rule pauses): rows at the end of Quick
    /// actions (Now went, the user 2026-10-20; the Parent PIN's notices are Activity's events, and every
    /// other lift is an Activity row since 2026-11-02).
    lifts: Vec<crate::handlers::lifts::LiftView>,
    /// The not-set-up variant's Connect This Phone group (design 22 §3.1).
    access: AccessCard,
    /// The Sections rows' values.
    calls_value: String,
    /// Design 77 §7: the messages waiting and blocked this week, a row under Calls while either isn't nought, and the
    /// Calls page's anchor it leads to.
    sms_value: Option<(String, &'static str)>,
    apps_value: String,
    music_value: String,
    /// Device › Music or Device › Time shows a warning: the value in orange ("Needs attention").
    music_attention: bool,
    /// Design 163 D5: Lock Times' row - "Bedtime 21:00", else the rule count or "None"; "Needs attention" (orange).
    time_value: String,
    time_attention: bool,
    /// Design 163 D5: Screen Time's row - "55 min left today", "Used up today", "40 min today"; none without a count
    /// for today; "Needs attention" (orange).
    screen_value: Option<String>,
    screen_attention: bool,
    /// Device › Calendar's row (design 69), in the request's language.
    calendar_label: &'static str,
    calendar_value: String,
    lock_value: &'static str,
    home_value: String,
    filter_value: &'static str,
    /// The location settings' mode (Finn's page, also reached from here - the user, 2026-11-19).
    location_value: &'static str,
    /// Device › Mobilnett's row (design 95 rev. 3): its value only when it says something ("Bare Vibb · Roaming på").
    mobile_value: Option<String>,
    /// Design 95 rev. 3: Mobilnett's lines on the summary - only when they say something (the kid's Off, a roaming
    /// warning; mobile data off is the Attention row's, design 113), each leading to the page.
    mobile_lines: Vec<crate::mobile_network::Line>,
    /// Design 98 §6.2: Flymodus' lines - the one an emergency call ended (the role lost is design 114's setup row).
    airplane_lines: Vec<crate::airplane_mode::Line>,
    /// Design 114 §5.2: Device › Oppsett's row value - "3 igjen", "I oppsett" or "Fullført", quiet (the Attention row
    /// says it in orange).
    /// `None` before the phone's first report (code QA M2: nothing has been read yet).
    setup_value: Option<String>,
    about_value: Option<String>,
    /// Design 129b: the phone couldn't prove its key - the line and the confirm (`#key-exception`).
    key_wait: crate::enrol_key::Section,
    /// Design 162 §7.2: the Husk! sheet (`#notes-sheet`).
    notes: crate::parent_notes::Sheet,
}
crate::i18n::words!(DeviceDetailTemplate);

impl DeviceDetailTemplate {
    /// The flash of summary group [group]: a command's (`?notice=`) or a lift's (`?done=`), worded, and
    /// whether it is a refusal.
    fn flash(&self, group: &str) -> Option<(String, bool)> {
        self.relock
            .flash_in(group)
            .map(|key| (t(self.lang, key).to_string(), false))
            .or_else(|| {
                self.done
                    .as_ref()
                    .filter(|(g, _, _)| *g == group)
                    .map(|(_, text, refused)| (text.clone(), *refused))
            })
    }

    /// Access removed: the header says so and links to Advanced › Connection (L2).
    fn disconnected(&self) -> bool {
        matches!(
            self.connection,
            crate::streams::ConnectionState::Disconnected
        )
    }
}

/// The kiosk app block switch, "Block other apps' screens" on Advanced › App screens (handy step
/// 9; the "Play and kiosk" card until design 31 step 3): with it on, kiosk mode
/// stops every screen of an app that isn't allowed - also ones other apps open (Play, Google
/// sign-in sheets). The off switch exists for a phone where it breaks something it shouldn't.
pub async fn update_kiosk_block(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Form(form): Form<std::collections::HashMap<String, String>>,
) -> Response {
    let result = sqlx::query(
        "UPDATE device_policy SET block_activity_start = ?, updated_at = datetime('now') \
         WHERE device_id = ?",
    )
    .bind(form.contains_key("block_activity_start"))
    .bind(id)
    .execute(&state.db)
    .await;
    match result {
        Ok(r) if r.rows_affected() == 0 => {
            crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found")
        }
        Ok(_) => {
            let _ = state.command_notify.send(id);
            // Its group (design 31 §5.1.4): without JS the answer lands on the switch, with JS
            // scroll-restore.js keeps the exact position.
            Redirect::to(&format!("/devices/{id}/advanced#app-screens")).into_response()
        }
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't save the kiosk app block");
            crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.save_failed")
        }
    }
}

/// Advanced › Android Auto (migration 0170): off (the default) the phone hides Android Auto while its apps are
/// managed; on it leaves it to the phone's usual rules. Answered back at its group, so a save never jumps to the top.
pub async fn update_android_auto(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Form(form): Form<std::collections::HashMap<String, String>>,
) -> Response {
    let result = sqlx::query(
        "UPDATE device_policy SET allow_android_auto = ?, updated_at = datetime('now') \
         WHERE device_id = ?",
    )
    .bind(form.contains_key("allow_android_auto"))
    .bind(id)
    .execute(&state.db)
    .await;
    match result {
        Ok(r) if r.rows_affected() == 0 => {
            crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found")
        }
        Ok(_) => {
            let _ = state.command_notify.send(id);
            Redirect::to(&format!("/devices/{id}/advanced#android-auto")).into_response()
        }
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't save the Android Auto switch");
            crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.save_failed")
        }
    }
}

/// Advanced › Startskjerm (design 157 D5, migration 0192): on (the default) Home stays upright; off it turns with the
/// phone when the kid's Roter skjermen is on. Served as `launcher_ui.home_portrait`. Answered back at its group, so a
/// save never jumps to the top.
pub async fn update_orientation(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Form(form): Form<std::collections::HashMap<String, String>>,
) -> Response {
    let result = sqlx::query(
        "UPDATE device_policy SET home_portrait = ?, updated_at = datetime('now') \
         WHERE device_id = ?",
    )
    .bind(form.contains_key("home_portrait"))
    .bind(id)
    .execute(&state.db)
    .await;
    match result {
        Ok(r) if r.rows_affected() == 0 => {
            crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found")
        }
        Ok(_) => {
            let _ = state.command_notify.send(id);
            Redirect::to(&format!("/devices/{id}/advanced#orientation")).into_response()
        }
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't save the home screen's orientation");
            crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.save_failed")
        }
    }
}

/// Lock Screen & PINs' Notifications group (design 25 §3.3; the Apps card's "On the lock screen"
/// before design 31 step 4): with an allowlist the allowed apps (the "Names and icons" set),
/// without one every app the phone reports (QA Low 7: a calls-only phone with a kid PIN still has
/// the lock), and always every ticked package outside that list, so any tick can be removed. Never
/// Play core or the launcher itself. Design 82 D7: while SMS is managed Meldinger's row is the group's first, with or
/// without an allowlist.
pub(crate) async fn lock_screen_card(
    state: &AppState,
    lang: Lang,
    policy: &DevicePolicy,
    latest_status: Option<&DeviceStatus>,
    rows: &AppRows,
) -> crate::lock_glance::LockScreenCard {
    use crate::lock_glance::{self, LockScreenCard};
    let (apps, installed, allowed) = (&rows.apps, &rows.installed, &rows.allowed);
    // The parsed allowlist, when the phone has one: a ticked package outside the list is "not
    // allowed" only when it isn't in it (code QA Low 6).
    let allowlist: Option<std::collections::BTreeSet<String>> = policy
        .allowlist_json
        .is_some()
        .then(|| allowed.iter().cloned().collect());
    let empty_text = lock_glance::empty_text(latest_status.is_some(), allowlist.is_some());
    let launcher =
        |package: &str| crate::handlers::device_api::installed_by_launcher(state, Some(package));
    let notes = || lock_glance::notes(crate::kid_lock::policy_kid_lock(policy).is_some());
    let ticked: std::collections::BTreeMap<String, bool> = match lock_glance::ticked(
        &state.db,
        policy.device_id,
    )
    .await
    {
        Ok(ticked) => ticked.into_iter().collect(),
        Err(err) => {
            tracing::error!(device_id = policy.device_id, %err, "couldn't read the lock screen's apps");
            return LockScreenCard {
                notes: notes(),
                apps: Vec::new(),
                unreadable: true,
                empty_text,
            };
        }
    };
    // Design 82 W1: the parent's name for Meldinger, else the page's word (a failed read is the word).
    let messages_name = match crate::app_display::device_label(
        &state.db,
        policy.device_id,
        crate::builtin::MESSAGES,
    )
    .await
    {
        Ok(name) => name,
        Err(err) => {
            tracing::error!(device_id = policy.device_id, %err, "couldn't read Meldinger's name");
            None
        }
    };
    let messages = (policy.sms_mode == "managed").then(|| {
        lock_glance::messages_row(
            messages_name
                .unwrap_or_else(|| crate::i18n::t(lang, "device.sms.messages").to_string()),
            ticked.get(crate::builtin::MESSAGES).copied(),
        )
    });
    let notes = notes();
    let apps = if policy.allowlist_json.is_some() {
        let listed = apps
            .iter()
            .filter(|a| a.checked && !a.is_launcher && !launcher(&a.package_name))
            .map(|a| (a.package_name.clone(), a.label.clone()));
        lock_glance::card_apps(listed, &ticked, allowlist.as_ref())
    } else {
        let mut listed: Vec<(String, String)> = installed
            .iter()
            .filter(|a| !launcher(&a.package_name))
            .map(|a| (a.package_name.clone(), a.label.clone()))
            .collect();
        listed.sort_by_key(|(_, label)| label.to_lowercase());
        lock_glance::card_apps(listed, &ticked, None)
    };
    let apps = messages.into_iter().chain(apps).collect();
    LockScreenCard {
        notes,
        apps,
        unreadable: false,
        empty_text,
    }
}

/// Whether Device › Apps lists Meldinger's row with nothing stored for it (design 82 D10, W2 - the rule of
/// `device_pages`' Apps page): SMS is managed, or the phone reports threads to read. A failed read counts as not
/// listed: the save then lands on the group, which is always there.
async fn messages_row_listed(db: &sqlx::SqlitePool, device_id: i64) -> bool {
    let managed =
        sqlx::query_scalar::<_, String>("SELECT sms_mode FROM device_policy WHERE device_id = ?")
            .bind(device_id)
            .fetch_optional(db)
            .await
            .ok()
            .flatten()
            .is_some_and(|mode| mode == "managed");
    managed
        || crate::sms::reported_history(db, device_id)
            .await
            .unwrap_or(false)
}

/// `POST /devices/{id}/apps/display` (design 14): this phone's name, icon and colour for one app.
/// `action` "reset" = the phone's row goes (it follows the catalog default, else Vibb style;
/// design 34 P1), "save" (or none) saves the fields, anything else is a 400 (Vibb
/// style with no name on a phone with a catalog default keeps an empty row: Vibb style there). A
/// choice equal to the catalog default, or nothing without a default, keeps no row. Design 127 §2.4: `icon_mode`
/// (Logo · Automatisk · Symbol) wins over `icon`. Refused input: 400, the app's own page with the entered values and
/// the error at the field. Saved: back to the app's page at Vises som (`/devices/{id}/apps/{package}#display`; the
/// list's `#allowed` for Meldinger when the save left its row unlisted, [messages_row_listed]); nudges.
pub async fn save_app_display(
    State(state): State<AppState>,
    lang: crate::i18n::Lang,
    Path(id): Path<i64>,
    Form(form): Form<std::collections::HashMap<String, String>>,
) -> Response {
    use crate::app_display::{DisplayValues, Entered, FieldError};
    let field = |name: &str| form.get(name).map(String::as_str).unwrap_or("");
    let from = form
        .get("from")
        .and_then(|f| crate::handlers::device_pages::AppsFrom::parse(f));
    let package = field("package_name").trim().to_string();
    // Design 82 D1, D9: no installed app has a name under the reserved prefix - the one known key is Meldinger's.
    let builtin = package == crate::builtin::MESSAGES;
    if !crate::app_display::valid_package_name(&package)
        || crate::play::is_play_core(&package)
        || (crate::builtin::is_reserved(&package) && !builtin)
    {
        return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.not_an_app_name");
    }
    let exists: Option<i64> = match sqlx::query_scalar("SELECT id FROM devices WHERE id = ?")
        .bind(id)
        .fetch_optional(&state.db)
        .await
    {
        Ok(found) => found,
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't read the device");
            return crate::i18n::error(
                lang,
                StatusCode::INTERNAL_SERVER_ERROR,
                "error.save_failed",
            );
        }
    };
    if exists.is_none() {
        return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found");
    }
    // Design 109: the managed dialer's row has no form; a stale one is refused before anything is read or validated.
    match dialer_locked(&state, id, &package).await {
        Ok(false) => {}
        Ok(true) => {
            let anchor = app_anchor(&package, None);
            return crate::settings_log::refused(Redirect::to(
                &crate::handlers::device_pages::apps_url(
                    id,
                    &format!("notice=dialer_managed&app={anchor}"),
                    from,
                    &anchor,
                ),
            ));
        }
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't read the calls mode");
            return crate::i18n::error(
                lang,
                StatusCode::INTERNAL_SERVER_ERROR,
                "error.save_failed",
            );
        }
    }
    let default = match crate::app_display::catalog_defaults(&state.db).await {
        Ok(defaults) => defaults.get(&package).cloned(),
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't read the catalog's app names");
            return crate::i18n::error(
                lang,
                StatusCode::INTERNAL_SERVER_ERROR,
                "error.save_failed",
            );
        }
    };
    let stored = match crate::app_display::device_rows(&state.db, id).await {
        Ok(rows) => rows.get(&package).cloned(),
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't read the phone's app names");
            return crate::i18n::error(
                lang,
                StatusCode::INTERNAL_SERVER_ERROR,
                "error.save_failed",
            );
        }
    };
    // Design 127 §2.4: the segmented control's `icon_mode` wins over `icon` (Symbol without a glyph is the stored one,
    // else the catalog's, else the first); Logo and Automatic save no colour. A form without it reads `icon`.
    let mode = form.get("icon_mode").map(String::as_str);
    let fallback = crate::app_display::fallback_glyph(stored.as_ref(), default.as_ref());
    let (icon, color, mode_refused) =
        match crate::app_display::icon_of_form(mode, field("icon"), &fallback) {
            Ok((icon, true)) => (icon, field("color").to_string(), None),
            Ok((icon, false)) => (icon, String::new(), None),
            Err(error) => (
                field("icon").to_string(),
                field("color").to_string(),
                Some(error),
            ),
        };
    let refuse = |error: FieldError| {
        let entered = Entered {
            label: field("label").to_string(),
            icon: icon.clone(),
            color: color.clone(),
            error,
        };
        let state = state.clone();
        let package = package.clone();
        async move {
            let mut response = crate::handlers::app_page::render(
                &state,
                lang,
                id,
                &package,
                from,
                crate::handlers::app_page::Shown {
                    entered: Some(entered),
                    ..Default::default()
                },
            )
            .await;
            // The page, as a refusal; a page that failed to render keeps its own status. An app with no page (not
            // allowed or gone since) has nowhere to show the field: a plain refusal.
            if response.status().is_redirection() {
                return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.not_an_app");
            }
            if response.status() == StatusCode::OK {
                *response.status_mut() = StatusCode::BAD_REQUEST;
            }
            response
        }
    };
    // "reset" deletes the row.
    let reset = match field("action") {
        "reset" => true,
        "" | "save" => false,
        _ => return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.out_of_date"),
    };
    let values = if reset {
        DisplayValues::empty()
    } else if let Some(error) = mode_refused {
        return refuse(error).await;
    } else if builtin && icon.trim() == crate::app_display::OWN {
        // Design 82 D9: a part of Vibb One has no app logo to show.
        return refuse(FieldError {
            field: "icon",
            key: "apps.display.error.icon_builtin",
        })
        .await;
    } else {
        match crate::app_display::validate(field("label"), &icon, &color) {
            Ok(values) => values,
            Err(error) => return refuse(error).await,
        }
    };
    // Design 69 §4.4: "On Home" - only a page that shows the switch says so (`on_home_shown`); an older page keeps
    // the app on Home. Reset puts it back.
    let on_home = reset || !form.contains_key("on_home_shown") || form.contains_key("on_home");
    // Design 154 §3.4: an app off Home by default keeps its row when the parent puts it on Home (no row = off).
    let keep_row = !reset
        && (!on_home
            || crate::app_display::OFF_HOME_BY_DEFAULT.contains(&package.as_str())
            || match &default {
                Some(default) => *default != values,
                None => !values.is_empty(),
            });
    let result = if keep_row {
        let rows: i64 = match sqlx::query_scalar(
            "SELECT COUNT(*) FROM device_app_display WHERE device_id = ? AND package_name != ?",
        )
        .bind(id)
        .bind(&package)
        .fetch_one(&state.db)
        .await
        {
            Ok(rows) => rows,
            Err(err) => {
                tracing::error!(device_id = id, %err, "couldn't count the phone's app names");
                return crate::i18n::error(
                    lang,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "error.save_failed",
                );
            }
        };
        if rows >= crate::app_display::MAX_ROWS_PER_DEVICE {
            return refuse(FieldError {
                field: "label",
                key: "apps.display.error.full",
            })
            .await;
        }
        sqlx::query(
            "INSERT INTO device_app_display (device_id, package_name, label, icon_key, color_key, on_home)              VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(device_id, package_name) DO UPDATE SET              label = excluded.label, icon_key = excluded.icon_key, color_key = excluded.color_key,              on_home = excluded.on_home, updated_at = datetime('now')",
        )
        .bind(id)
        .bind(&package)
        .bind(&values.label)
        .bind(&values.icon)
        .bind(&values.color)
        .bind(on_home)
        .execute(&state.db)
        .await
    } else {
        sqlx::query("DELETE FROM device_app_display WHERE device_id = ? AND package_name = ?")
            .bind(id)
            .bind(&package)
            .execute(&state.db)
            .await
    };
    match result {
        Ok(_) => {
            let _ = state.command_notify.send(id);
            // Design 82's code QA S1: Meldinger's row is listed only while there is a reason for it. A save that
            // took the last one away (Reset, or On Home back on with nothing else chosen) has no page to land on:
            // it lands on the list's group, which is always there - never on an anchor that is gone.
            if builtin && !keep_row && !messages_row_listed(&state.db, id).await {
                return Redirect::to(&crate::handlers::device_pages::apps_url(
                    id, "", from, "allowed",
                ))
                .into_response();
            }
            Redirect::to(&crate::handlers::app_page::page_url(
                id, &package, "", from, "display",
            ))
            .into_response()
        }
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't save the app's name and icon");
            crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.save_failed")
        }
    }
}

/// `POST /devices/{id}/apps/permissions` (design 68 §4.1, design 127 §3.4): one key of one app's Tilgang - `key` one of
/// `app_permissions::GRANT_KEYS` (`camera`, `location`, `microphone`, `contacts`), `allow=on` allows (an auto-saving
/// switch), its absence denies. Saved: back to the app's own page at Tilgang (`/devices/{id}/apps/{package}#access`),
/// and the phone nudged. Refused there (`?notice=perms`): Play's core or Vibb itself, and a deny the page doesn't offer
/// (the last report doesn't have the app installed, third-party and asking for the key, or it is Vibb music) - an allow
/// is always accepted, so any row can be cleared; `?notice=perms_full` past `app_permissions::MAX_ROWS_PER_DEVICE`. A
/// missing or unknown `key`, another `allow` value or a package outside the grammar (no row has one) is a 400, an
/// unknown phone a 404, a DB error a 500.
pub async fn save_app_permissions(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Form(form): Form<std::collections::HashMap<String, String>>,
) -> Response {
    let Some(key) = form
        .get("key")
        .and_then(|k| crate::app_permissions::grant_key(k))
    else {
        return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.not_access_key");
    };
    let deny = match form.get("allow").map(String::as_str) {
        None => true,
        Some("on") => false,
        Some(_) => {
            return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.not_access_key");
        }
    };
    let target = match perms_target(&state, lang, id, &form, false).await {
        Ok(target) => target,
        Err(response) => return *response,
    };
    if deny {
        let installed = match latest_installed(&state.db, id).await {
            Ok(installed) => installed,
            Err(err) => return perms_save_failed(lang, id, err),
        };
        let offered = !crate::music::MUSIC_PACKAGES.contains(&target.package.as_str())
            && installed.iter().any(|a| {
                a.package_name == target.package
                    && !a.preinstalled
                    && a.access
                        .as_ref()
                        .is_some_and(|access| access.grant(key).is_some())
            });
        if !offered {
            return target.refused("perms");
        }
    }
    match crate::app_permissions::set_denied(&state.db, id, &target.package, key, deny).await {
        Ok(true) => target.saved(&state),
        Ok(false) => target.refused("perms_full"),
        Err(err) => perms_save_failed(lang, id, err),
    }
}

/// `POST /devices/{id}/apps/lock-media` (2026-11-04): one app's "Media player on the lock screen" - the
/// auto-saving checkbox `lock_media=on`, its field missing = off; another value is a 400 - in its Permissions. Saved,
/// refused and failed as [save_app_permissions] (`?notice=lock_media_full` past `app_permissions::MAX_ROWS_PER_DEVICE`);
/// refused at the row for Vibb music too, whose player always shows. On only for an app the page offers it for
/// ([lock_media_offered_apps]; else refused as `perms`), pruning the phone's rows for apps no longer offered; off is
/// always accepted, so any row can be cleared.
pub async fn save_lock_media(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Form(form): Form<std::collections::HashMap<String, String>>,
) -> Response {
    let on = match form.get("lock_media").map(String::as_str) {
        None => false,
        Some("on") => true,
        Some(_) => {
            return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.not_lock_media");
        }
    };
    let target = match perms_target(&state, lang, id, &form, true).await {
        Ok(target) => target,
        Err(response) => return *response,
    };
    let offered = if on {
        match lock_media_offered_apps(&state, id).await {
            Ok(offered) => offered,
            Err(err) => return perms_save_failed(lang, id, err),
        }
    } else {
        Vec::new()
    };
    if on && !offered.contains(&target.package) {
        return target.refused("lock_media");
    }
    match crate::app_permissions::set_lock_media(&state.db, id, &target.package, on, &offered).await
    {
        Ok(true) => target.saved(&state),
        Ok(false) => target.refused("lock_media_full"),
        Err(err) => perms_save_failed(lang, id, err),
    }
}

/// The apps the lock-screen media switch is offered for on this phone, as Device › Apps shows it: allowed (the stored
/// allowlist; none when it is missing or unreadable) and installed and not preinstalled in the last report
/// (`app_permissions::lock_media_offered`).
async fn lock_media_offered_apps(state: &AppState, id: i64) -> Result<Vec<String>, sqlx::Error> {
    let allowlist: Option<Option<String>> =
        sqlx::query_scalar("SELECT allowlist_json FROM device_policy WHERE device_id = ?")
            .bind(id)
            .fetch_optional(&state.db)
            .await?;
    let allowed: std::collections::HashSet<String> = allowlist
        .flatten()
        .and_then(|json| serde_json::from_str::<Vec<String>>(&json).ok())
        .unwrap_or_default()
        .into_iter()
        .collect();
    Ok(latest_installed(&state.db, id)
        .await?
        .into_iter()
        .filter(|a| {
            allowed.contains(&a.package_name)
                && crate::app_permissions::lock_media_offered(
                    &a.package_name,
                    false,
                    !a.preinstalled,
                )
        })
        .map(|a| a.package_name)
        .collect())
}

/// The app a Permissions form saves for (design 68 §4.1), checked: its package in the grammar, a known phone, not
/// Play's core or Vibb (nor Vibb music with [music_refused]).
struct PermsTarget {
    id: i64,
    package: String,
    from: Option<crate::handlers::device_pages::AppsFrom>,
    /// The page's group the form is in (design 127): `access` (Tilgang) or `lock-screen` (Låseskjerm).
    group: &'static str,
}

impl PermsTarget {
    /// Back to the app's page at the form's group, with the phone nudged.
    fn saved(&self, state: &AppState) -> Response {
        let _ = state.command_notify.send(self.id);
        Redirect::to(&crate::handlers::app_page::page_url(
            self.id,
            &self.package,
            "",
            self.from,
            self.group,
        ))
        .into_response()
    }

    /// Refused at the form's group on the app's page (`?notice=<code>`; the list's row when the app has no page).
    /// The lock screen's refusal of an app it can't change says so in its own group (`lock_media`).
    fn refused(&self, code: &str) -> Response {
        let code = if self.group == "lock-screen" && code == "perms" {
            "lock_media"
        } else {
            code
        };
        crate::settings_log::refused(Redirect::to(&crate::handlers::app_page::page_url(
            self.id,
            &self.package,
            &format!("notice={code}"),
            self.from,
            self.group,
        )))
    }

    /// Refused at the app's row on the list (`?notice=<code>&app=app-<package>`): an app with no page of its own (the
    /// managed dialer).
    fn refused_on_list(&self, code: &str) -> Response {
        let anchor = app_anchor(&self.package, None);
        crate::settings_log::refused(Redirect::to(&crate::handlers::device_pages::apps_url(
            self.id,
            &format!("notice={code}&app={anchor}"),
            self.from,
            &anchor,
        )))
    }
}

fn perms_save_failed(lang: Lang, id: i64, err: sqlx::Error) -> Response {
    tracing::error!(device_id = id, %err, "couldn't save an app's permissions");
    crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.save_failed")
}

async fn perms_target(
    state: &AppState,
    lang: Lang,
    id: i64,
    form: &std::collections::HashMap<String, String>,
    music_refused: bool,
) -> Result<PermsTarget, Box<Response>> {
    let package = form
        .get("package_name")
        .map(|p| p.trim())
        .unwrap_or("")
        .to_string();
    let from = form
        .get("from")
        .and_then(|f| crate::handlers::device_pages::AppsFrom::parse(f));
    // No row has a name outside the grammar (the launcher's `isValidPackageName`, stricter than the status intake's),
    // so there is no row to return to (no page sends one).
    // Design 82 D1: a reserved name is Vibb One's own, never an installed app with permissions.
    if !crate::app_display::valid_package_name(&package) || crate::builtin::is_reserved(&package) {
        return Err(Box::new(crate::i18n::error(
            lang,
            StatusCode::BAD_REQUEST,
            "error.not_an_app",
        )));
    }
    match sqlx::query_scalar::<_, i64>("SELECT id FROM devices WHERE id = ?")
        .bind(id)
        .fetch_optional(&state.db)
        .await
    {
        Ok(Some(_)) => {}
        Ok(None) => {
            return Err(Box::new(crate::i18n::error(
                lang,
                StatusCode::NOT_FOUND,
                "error.device_not_found",
            )));
        }
        Err(err) => return Err(Box::new(perms_save_failed(lang, id, err))),
    }
    let vibb = match sqlx::query_scalar::<_, i64>(
        "SELECT COUNT(*) FROM tracked_apps WHERE is_launcher = 1 AND package_name = ?",
    )
    .bind(&package)
    .fetch_one(&state.db)
    .await
    {
        Ok(count) => count > 0 || package.starts_with("me.vibb.launcher"),
        Err(err) => return Err(Box::new(perms_save_failed(lang, id, err))),
    };
    let group = if music_refused {
        "lock-screen"
    } else {
        "access"
    };
    let target = PermsTarget {
        id,
        package,
        from,
        group,
    };
    let music = music_refused && crate::music::MUSIC_PACKAGES.contains(&target.package.as_str());
    if crate::play::is_play_core(&target.package) || vibb || music {
        return Err(Box::new(target.refused("perms")));
    }
    // Design 109: the managed dialer's row has no Permissions.
    match dialer_locked(state, id, &target.package).await {
        Ok(false) => {}
        Ok(true) => return Err(Box::new(target.refused_on_list("dialer_managed"))),
        Err(err) => return Err(Box::new(perms_save_failed(lang, id, err))),
    }
    Ok(target)
}

/// "Download on Wi-Fi only" on Device › Apps (design 13; design 31 step 6): catalog apps download
/// on an unmetered network only, the launcher's own update after 3 days on any non-roaming one. An
/// auto-saving form, so a missing checkbox is off; back to its group at the bottom of the page
/// (`#downloads`: without JS a redirect without one would land at the top of a long list); 404 for
/// an unknown device; nudges the phone.
pub async fn update_app_updates(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Form(form): Form<std::collections::HashMap<String, String>>,
) -> Response {
    let from = form
        .get("from")
        .and_then(|f| crate::handlers::device_pages::AppsFrom::parse(f));
    let result = sqlx::query(
        "UPDATE device_policy SET app_updates_wifi_only = ?, updated_at = datetime('now') \
         WHERE device_id = ?",
    )
    .bind(form.contains_key("app_updates_wifi_only"))
    .bind(id)
    .execute(&state.db)
    .await;
    match result {
        Ok(r) if r.rows_affected() == 0 => {
            crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found")
        }
        Ok(_) => {
            let _ = state.command_notify.send(id);
            Redirect::to(&crate::handlers::device_pages::apps_url(
                id,
                "",
                from,
                "downloads",
            ))
            .into_response()
        }
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't save the app update switch");
            crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.save_failed")
        }
    }
}

/// Advanced › Updates & notifications (handy step 11; the "Launcher updates and notifications"
/// card until design 31 step 3): the update fence (other Home apps paused while the launcher
/// installs its own update), the notification auto-cancel rule and the boot cover (design 16b).
/// One auto-saving form, so a missing checkbox is off; 404 for an unknown device; nudges; back to
/// its group, Advanced's `#updates` (a save never jumps, §5.1.4).
pub async fn update_kiosk_escapes(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Form(form): Form<std::collections::HashMap<String, String>>,
) -> Response {
    let result = sqlx::query(
        "UPDATE device_policy SET update_fence = ?, notification_auto_cancel = ?, boot_cover = ?, \
         updated_at = datetime('now') WHERE device_id = ?",
    )
    .bind(form.contains_key("update_fence"))
    .bind(form.contains_key("notification_auto_cancel"))
    .bind(form.contains_key("boot_cover"))
    .bind(id)
    .execute(&state.db)
    .await;
    match result {
        Ok(r) if r.rows_affected() == 0 => {
            crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found")
        }
        Ok(_) => {
            let _ = state.command_notify.send(id);
            // Its group (design 31 §5.1.4; the browser pass of 2026-10-14: without one a save
            // without JS landed at the top, the switches out of view).
            Redirect::to(&format!("/devices/{id}/advanced#updates")).into_response()
        }
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't save the kiosk escape switches");
            crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.save_failed")
        }
    }
}

pub async fn view_device(
    State(state): State<AppState>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    lang: crate::i18n::Lang,
    Path(id): Path<i64>,
    ceremony: crate::passkeys::Ceremony,
    Query(query): Query<std::collections::HashMap<String, String>>,
) -> impl IntoResponse {
    // Design 163 D6: an old Monday-report link (a stored event, a delivered push) lands on Screen Time's week; the
    // browser keeps the request's `#screen-week` across the redirect.
    if let Some(week) = query.get("st_week") {
        let mut to = form_urlencoded::Serializer::new(String::new());
        to.append_pair("st_week", week);
        if let Some(day) = query.get("st_day") {
            to.append_pair("st_day", day);
        }
        return Redirect::to(&format!("/devices/{id}/screen-time?{}", to.finish())).into_response();
    }
    let passkey = (
        crate::passkeys::has_here(&state.db, admin.id, &ceremony).await,
        admin.passkey_only,
    );
    render_device(&state, admin.id, lang, id, &query, passkey).await
}

/// The Apps list a phone's pages build on: one row per app the phone reports and per catalog app
/// it doesn't have, the launcher first; the parsed allowlist (a corrupt one reads as empty and is
/// flagged), what the phone reports installed, and its downloads. Device › Apps shows them (design
/// 31 step 6), Lock Screen & PINs lists its Notifications from them (step 4) and the device page
/// counts them. A DB error is the caller's to report, never fewer rows: a catalog app that didn't
/// load would read as gone, a selection that didn't load as "not allowed".
pub(crate) struct AppRows {
    pub(crate) apps: Vec<UnifiedAppRow>,
    pub(crate) installed: Vec<InstalledApp>,
    pub(crate) allowed: std::collections::HashSet<String>,
    pub(crate) allowlist_corrupt: bool,
    pub(crate) downloads: Option<crate::app_downloads::AppDownloads>,
}

/// A phone's `device_install_progress` row for one app, as Device › Apps reads it.
struct InstallRow {
    percent: i64,
    failed: bool,
    /// The failure's code (`install_failure`), worded on the row.
    reason: Option<String>,
    /// Reported within `retention::INSTALL_PROGRESS_MINUTES`.
    fresh: bool,
}

pub(crate) async fn app_rows(
    state: &AppState,
    id: i64,
    policy: &DevicePolicy,
    latest: Option<&DeviceStatus>,
    lang: Lang,
) -> Result<AppRows, sqlx::Error> {
    // A corrupt stored allowlist is shown as a warning, not silently as "nothing allowed" -
    // `build_policy` answers the phone with a 500 for it.
    let parsed_allowlist = policy
        .allowlist_json
        .as_deref()
        .map(serde_json::from_str::<Vec<String>>)
        .transpose();
    let allowlist_corrupt = parsed_allowlist.is_err();
    let installed: Vec<InstalledApp> = latest.map(DeviceStatus::installed_apps).unwrap_or_default();
    // Design 149 §4: a package the phone has but not installed for its user is allowed only on the parent's tick.
    let ticks = crate::system_apps::ticks(policy);
    let allowed = crate::system_apps::allowed_on_phone(
        &parsed_allowlist.ok().flatten().unwrap_or_default(),
        &ticks,
        &installed,
    );

    let all_tracked = sqlx::query_as::<_, TrackedApp>("SELECT * FROM tracked_apps ORDER BY name")
        .fetch_all(&state.db)
        .await?;
    let selected_app_ids: std::collections::HashSet<i64> =
        sqlx::query_scalar("SELECT tracked_app_id FROM device_tracked_apps WHERE device_id = ?")
            .bind(id)
            .fetch_all(&state.db)
            .await?
            .into_iter()
            .collect();

    // Fresh (not stale) download-progress rows for this device. The 10-minute window matches the
    // client's own in-flight-attempt timeout (TrackedAppUpdateState) for consistency - long enough
    // to cover a slow download, short enough that an abandoned attempt's last-reported percentage
    // doesn't linger looking "in progress" forever. A failed install's row, with its reason
    // (upstream review 2026-11-20), is shown for a day: past the 10 minutes only when the phone
    // reports nothing newer about the app. Older rows are pruned (`retention::INSTALL_PROGRESS_MINUTES`,
    // `INSTALL_FAILED_HOURS`).
    let install_progress: std::collections::HashMap<i64, InstallRow> =
        sqlx::query_as::<_, (i64, i64, bool, Option<String>, bool)>(
            "SELECT tracked_app_id, percent, failed, reason, \
             updated_at > datetime('now', '-' || ? || ' minutes') FROM device_install_progress \
             WHERE device_id = ? AND (updated_at > datetime('now', '-' || ? || ' minutes') \
             OR (failed = 1 AND updated_at > datetime('now', '-' || ? || ' hours')))",
        )
        .bind(crate::retention::INSTALL_PROGRESS_MINUTES)
        .bind(id)
        .bind(crate::retention::INSTALL_PROGRESS_MINUTES)
        .bind(crate::retention::INSTALL_FAILED_HOURS)
        .fetch_all(&state.db)
        .await?
        .into_iter()
        .map(|(tracked_app_id, percent, failed, reason, fresh)| {
            (
                tracked_app_id,
                InstallRow {
                    percent,
                    failed,
                    reason,
                    fresh,
                },
            )
        })
        .collect();
    let failed_label = |row: &InstallRow| match row.reason.as_deref() {
        Some(reason) => t_params(
            lang,
            "device.apps.install_failed_because",
            &[("reason", &crate::install_failure::words(lang, reason))],
        ),
        None => crate::i18n::t(lang, "device.apps.install_failed").to_string(),
    };

    // What the phone said about its downloads (design 13): waiting for Wi-Fi since when, how far.
    // A fresh progress row above still wins for the live percentage - but not over a release the
    // phone refused (security review M10): its reason beats "Install failed".
    let zone = crate::display_time::Zone::load(&state.db, lang).await;
    let now = chrono::Utc::now();
    let downloads =
        crate::app_downloads::parse(latest.and_then(|s| s.app_downloads_json.as_deref()));
    let download_of = |tracked_app_id: i64| {
        downloads
            .as_ref()
            .and_then(|d| d.entry(tracked_app_id))
            .filter(|e| {
                crate::app_downloads::refused(e)
                    || !install_progress
                        .get(&tracked_app_id)
                        .is_some_and(|row| row.fresh)
            })
    };

    // The name the kid sees and the app's own when it differs: this phone's name, else the
    // catalog's (by package; a catalog app without one by its row), else the app's own.
    let own_names = crate::app_display::device_rows(&state.db, id).await?;
    let catalog_names = crate::app_display::catalog_defaults(&state.db).await?;
    let shown = |package: &str, catalog: Option<&str>, own: &str| {
        let name = [own_names.get(package), catalog_names.get(package)]
            .into_iter()
            .flatten()
            .find_map(|values| values.label.clone())
            .or_else(|| {
                catalog
                    .map(str::trim)
                    .filter(|l| !l.is_empty())
                    .map(str::to_string)
            })
            .unwrap_or_else(|| own.to_string());
        let own_label = (name != own).then(|| own.to_string());
        (name, own_label)
    };

    let mut apps: Vec<UnifiedAppRow> = Vec::new();
    let mut seen_packages: std::collections::HashSet<String> = std::collections::HashSet::new();

    // First pass: every app the device actually reports installed (preinstalled or otherwise),
    // matched against the catalog by package name where possible so an app that's both installed
    // *and* trackable still gets exactly one row.
    for app in installed
        .iter()
        .filter(|a| !crate::play::is_play_core(&a.package_name))
    {
        let tracked_match = all_tracked
            .iter()
            .find(|t| !t.package_name.is_empty() && t.package_name == app.package_name);
        let update = tracked_match.and_then(|t| download_of(t.id));
        let ours = !app.preinstalled && app.installer.as_deref() != Some(crate::play::PLAY_STORE);
        // An update that failed to install (upstream review 2026-11-20): while the phone still has
        // an older version than the catalog's release and reports nothing newer about it.
        let failed_update = tracked_match
            .filter(|_| ours && update.is_none())
            .filter(|t| {
                matches!((app.version_code, t.latest_release_version_code),
                    (Some(have), Some(release)) if have < release)
            })
            .and_then(|t| install_progress.get(&t.id))
            .filter(|row| row.failed);
        let (label, own_label) = shown(&app.package_name, None, &app.label);
        let checked = allowed.contains(&app.package_name);
        // Design 149 §4: a package the phone has but not installed for its user - off, on until the phone installs it,
        // or its last sync's try failed (orange).
        let missing = app
            .not_installed
            .then_some(match (checked, app.enable_failed) {
                (false, _) => ("device.apps.not_installed", false),
                (true, false) => ("device.apps.setting_up", false),
                (true, true) => ("device.apps.install_failed", true),
            });
        apps.push(UnifiedAppRow {
            // Design 113: an installed app says nothing (preinstalled, from Play or plain); an update that waits,
            // was refused or failed keeps its line.
            status_label: match (missing, failed_update, update) {
                (Some((key, _)), _, _) => t(lang, key).to_string(),
                (None, Some(row), _) => failed_label(row),
                (None, None, Some(update)) if ours => {
                    crate::app_downloads::update_label(update, &zone, now)
                }
                _ => String::new(),
            },
            is_installing: false,
            // An update the phone refused (security review M10) shows like a failed install.
            install_failed: missing.is_some_and(|(_, failed)| failed)
                || failed_update.is_some()
                || update.is_some_and(crate::app_downloads::refused),
            checked,
            tracked_app_id: tracked_match.map(|t| t.id),
            show_no_release_hint: false,
            package_name: app.package_name.clone(),
            label,
            own_label,
            is_launcher: false,
            access: app.access.clone(),
            third_party: !app.preinstalled,
        });
        seen_packages.insert(app.package_name.clone());
    }

    // Second pass: catalog apps not currently installed (including manual-upload apps with no
    // package name typed yet, which can never match an installed app by name) - the launcher's
    // own row is handled separately below, it never belongs here.
    for t in &all_tracked {
        if t.is_launcher || crate::play::is_play_core(&t.package_name) {
            continue;
        }
        if !t.package_name.is_empty() && seen_packages.contains(&t.package_name) {
            continue;
        }
        let has_release = t.latest_release_tag.is_some();
        let progress = install_progress.get(&t.id);
        let (status_label, is_installing, install_failed) = match (progress, download_of(t.id)) {
            (_, Some(download)) if crate::app_downloads::refused(download) => (
                crate::app_downloads::new_app_label(download, &zone, now),
                false,
                true,
            ),
            // A failure past the 10 minutes only while the phone reports no download of the app.
            (Some(row), download) if row.failed && (row.fresh || download.is_none()) => {
                (failed_label(row), false, true)
            }
            (Some(row), _) if !row.failed => (
                t_params(
                    lang,
                    "device.apps.installing",
                    &[("percent", &row.percent.to_string())],
                ),
                true,
                false,
            ),
            (_, Some(download)) => (
                crate::app_downloads::new_app_label(download, &zone, now),
                false,
                false,
            ),
            (_, None) => (
                crate::i18n::t(lang, "device.apps.not_installed").to_string(),
                false,
                false,
            ),
        };
        let (label, own_label) = shown(&t.package_name, t.display_label.as_deref(), &t.name);
        apps.push(UnifiedAppRow {
            status_label,
            is_installing,
            install_failed,
            checked: selected_app_ids.contains(&t.id),
            tracked_app_id: Some(t.id),
            show_no_release_hint: !has_release,
            package_name: t.package_name.clone(),
            label,
            own_label,
            is_launcher: false,
            access: None,
            third_party: false,
        });
    }

    apps.sort_by_key(|a| a.label.to_lowercase());

    // The launcher's own row is pinned first rather than sorted alphabetically with everything
    // else - it's not really "one app among many" the way the rest of this list is, it's the
    // thing enforcing the rest of this list, so calling that out up top reads better than letting
    // it land wherever its name happens to sort.
    if let Some(launcher) = all_tracked.iter().find(|t| t.is_launcher) {
        apps.insert(
            0,
            UnifiedAppRow {
                // The launcher row never shows a percentage: its download line always.
                status_label: downloads
                    .as_ref()
                    .and_then(|d| d.entry(launcher.id))
                    .map(|e| crate::app_downloads::launcher_label(e, &zone, now))
                    .unwrap_or_else(|| t(lang, "device.apps.installed").to_string()),
                is_installing: false,
                install_failed: false,
                checked: true,
                tracked_app_id: Some(launcher.id),
                show_no_release_hint: false,
                package_name: launcher.package_name.clone(),
                label: launcher.name.clone(),
                own_label: None,
                is_launcher: true,
                access: None,
                third_party: false,
            },
        );
    }

    Ok(AppRows {
        apps,
        installed,
        allowed,
        allowlist_corrupt,
        downloads,
    })
}

/// The answer cards for the phone's open requests (design 100 §14.4, design 153 §5.5), none without one: screen time's
/// first, its buttons pausing the rules when a rule locks now (the fresh report's word, else the ask's:
/// `time_answers::need`); then one per group's open request (`time_answers::open_group_requests`, the group's current
/// name), `locked` while the fresh report says the phone is locked. Each sub-line is the event's own words (`told_as`).
async fn ask_cards(
    state: &AppState,
    device: &Device,
    zone: &crate::display_time::Zone,
    now: chrono::DateTime<chrono::Utc>,
) -> Result<Vec<AskCard>, sqlx::Error> {
    use crate::time_answers::Target;
    if device.enrolled_at.is_none() {
        return Ok(Vec::new());
    }
    let day_start = crate::time_answers::phone_day_start(&state.db, device.id, now).await?;
    let mut conn = state.db.acquire().await?;
    let screen =
        crate::time_answers::open_request(&mut conn, device.id, day_start, Target::Screen).await?;
    let groups = crate::time_answers::open_group_requests(&mut conn, device.id, day_start).await?;
    let login =
        crate::time_answers::open_request(&mut conn, device.id, day_start, Target::Login).await?;
    drop(conn);
    // Design 156 §4: the login ask's card only while the role is on with sites and the kid's asks on (L4, D14).
    let login = match login {
        Some(open) => {
            let policy = sqlx::query_as::<_, crate::models::DevicePolicy>(
                "SELECT * FROM device_policy WHERE device_id = ?",
            )
            .bind(device.id)
            .fetch_optional(&state.db)
            .await?;
            let shown = match policy {
                Some(policy) => crate::logins::browser_policy(&state.db, &policy)
                    .await?
                    .is_some_and(|b| b.asks && !b.hosts.is_empty()),
                None => false,
            };
            shown.then_some(open)
        }
        None => None,
    };
    if screen.is_none() && groups.is_empty() && login.is_none() {
        return Ok(Vec::new());
    }
    let fresh = crate::time_answers::fresh_report(state, device, zone, now).await?;
    let sub = |open: &crate::time_answers::OpenRequest| {
        let params = open
            .params
            .as_ref()
            .and_then(|p| serde_json::to_string(p).ok());
        crate::parent_events::told_as(
            crate::parent_events::Form::Inbox,
            crate::parent_events::Kind::ExtraTimeRequest.wire(),
            String::new(),
            zone.clock(open.at),
            params.as_deref(),
            zone,
            now,
        )
        .1
    };
    let mut cards = Vec::new();
    if let Some(open) = screen {
        let asked = open.params.as_ref().map(|p| p.state.as_str());
        let pauses = matches!(
            crate::time_answers::need(fresh.as_ref(), asked, zone, now),
            crate::time_answers::Need::Rules { .. }
        );
        let adds = !pauses && asked == Some("rule");
        cards.push(AskCard {
            anchor: "ask".to_string(),
            group: None,
            sub: sub(&open),
            request: open.id,
            pauses,
            adds,
            locked: false,
            login: false,
        });
    }
    // QA M3: a yes while the phone is locked adds minutes that count only if it opens again today.
    let locked = fresh.as_ref().is_some_and(|report| {
        matches!(
            crate::parent_events::TimeAsk::of(report, zone, now),
            crate::parent_events::TimeAsk::Rule(_) | crate::parent_events::TimeAsk::UsedUp
        )
    });
    for (gid, name, open) in groups {
        cards.push(AskCard {
            anchor: format!("ask-g{gid}"),
            group: Some(name),
            sub: sub(&open),
            request: open.id,
            pauses: false,
            adds: false,
            locked,
            login: false,
        });
    }
    // Design 156 §4: the login ask's card last - its sub-line the clock, its buttons "10 min · Nei".
    if let Some(open) = login {
        cards.push(AskCard {
            anchor: "ask-login".to_string(),
            group: None,
            sub: zone.clock(open.at),
            request: open.id,
            pauses: false,
            adds: false,
            locked: false,
            login: true,
        });
    }
    Ok(cards)
}

/// The phone's summary (design 31 §3.2, step 10). The phone, its settings and its last report are a
/// 500 on a DB error, as are the lifts (Today would read as "nothing today"); a Sections row whose
/// read fails says "Couldn't read" (logged).
async fn render_device(
    state: &AppState,
    admin_id: i64,
    lang: crate::i18n::Lang,
    id: i64,
    query: &std::collections::HashMap<String, String>,
    passkey: (bool, bool),
) -> Response {
    use crate::handlers::device_pages::{load_device, load_latest, load_policy};
    let device = match load_device(state, id).await {
        Ok(device) => device,
        Err((status, key)) => return crate::i18n::error(lang, status, key),
    };
    let mut key_wait =
        crate::enrol_key::section(state, lang, id, &device.name, "summary", query).await;
    (key_wait.passkey, key_wait.passkey_only) = passkey;
    let policy = match load_policy(state, id).await {
        Ok(policy) => policy,
        Err((status, key)) => return crate::i18n::error(lang, status, key),
    };
    let latest = match load_latest(state, id).await {
        Ok(latest) => latest,
        Err(err) => {
            tracing::error!(device_id = id, %err, "can't read the last report");
            return crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.read_phone");
        }
    };
    let zone = crate::display_time::Zone::load(&state.db, lang).await;
    let now = chrono::Utc::now();
    let lifts = match crate::handlers::lifts::today(&state.db, id, latest.as_ref(), &zone, now)
        .await
    {
        // Only what End now can still end: an ended lift (or added screen time) is history, in
        // the security log (Device › Time Rules' Recent went on 2026-11-01).
        Ok(lifts) => lifts.into_iter().filter(|l| l.can_end).collect::<Vec<_>>(),
        Err(err) => {
            tracing::error!(device_id = id, %err, "can't read the lifts");
            return crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.read_phone");
        }
    };
    // Design 38 §3.4: "Turned off 21:14 · battery was 3 %" while the newest `phone_off` is later
    // than the newest `phone_on` and than every status report (`parent_events::offs_now`, the
    // Devices list's read).
    let power_off = match crate::parent_events::offs_now(&state.db, Some(id)).await {
        Ok(offs) => offs
            .first()
            .and_then(|row| crate::parent_events::off_since_of(row, now)),
        Err(err) => {
            tracing::error!(device_id = id, %err, "can't read the phone's power events");
            return crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.read_phone");
        }
    };

    // Design 64 §3.5: "Home since 15:42" (two zones: "Home · Garden since 15:42", the newest
    // arrival's time).
    let zone_now = match async {
        let zones = crate::zones::list(&state.db, id).await?;
        let (newest, mode, interval) = crate::zones::freshness_inputs(&state.db, id).await?;
        Ok::<_, sqlx::Error>((zones, crate::zones::fresh(newest, &mode, interval, now)))
    }
    .await
    {
        Ok((zones, fresh)) => zone_now(&zones, fresh),
        Err(err) => {
            tracing::error!(device_id = id, %err, "can't read the phone's zones");
            return crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.read_phone");
        }
    };

    // The Apps row (design 31 step 6): the switches on under Device › Apps, the launcher not
    // counted - the number the Apps tab shows.
    let rows = app_rows(state, id, &policy, latest.as_ref(), lang)
        .await
        .map_err(|err| tracing::error!(device_id = id, %err, "can't read the phone's apps"))
        .ok();
    let unreadable = || t(lang, "device.summary.value.unreadable").to_string();
    let apps_value = match &rows {
        Some(rows) if !rows.allowlist_corrupt => t_count(
            lang,
            "device.summary.value.apps",
            rows.apps
                .iter()
                .filter(|a| a.checked && !a.is_launcher)
                .count() as i64,
            &[],
        ),
        // The stored list is corrupt; a failed read says so (qa-31-s6-code N2).
        Some(_) => t(lang, "device.summary.value.list_unreadable").to_string(),
        None => unreadable(),
    };

    // The Calls & Contacts row: "8 contacts" while calls are managed; a failed read says so,
    // never "0 contacts". The call report's findings feed Attention; a report that can't be read
    // says so on the row, so an empty Attention never reads as "all good" (qa-31-s8-code N4).
    let contact_count: Option<i64> = if policy.any_channel_managed() {
        sqlx::query_scalar("SELECT COUNT(*) FROM device_contacts WHERE device_id = ?")
            .bind(id)
            .fetch_one(&state.db)
            .await
            .map_err(|err| tracing::error!(device_id = id, %err, "can't count the contacts"))
            .ok()
    } else {
        None
    };
    let call_problems = crate::handlers::calls::call_report(state, &policy)
        .await
        .map(|report| report.problems())
        .map_err(|err| tracing::error!(device_id = id, %err, "failed to read the call report"))
        .ok();
    let calls_value = match (policy.any_channel_managed(), contact_count) {
        _ if call_problems.is_none() => unreadable(),
        (false, _) => t(lang, "device.summary.value.not_managed").to_string(),
        (true, None) => unreadable(),
        (true, Some(n)) => t_count(lang, "device.summary.value.contacts", n, &[]),
    };
    let call_problems = call_problems.unwrap_or_default();
    // Design 77 §7: "2 meldinger venter · 3 blokkert denne uken", a row of its own while either isn't nought.
    let sms_value = crate::handlers::calls_sms::summary_value(&state.db, id, lang, now)
        .await
        .map_err(|err| tracing::error!(device_id = id, %err, "can't count the held messages"))
        .ok()
        .flatten();

    // The phone's effective rules: the Time row and the schedule's lines in Quick Actions (the on- and pause lists
    // are design 123's scopes, below; the badge and the Do Not Disturb row read the served rows).
    let time_rules = crate::time_rules::effective_rule_rows(&state.db, id)
        .await
        .map_err(|err| tracing::error!(device_id = id, %err, "can't read the phone's rules"));
    let dnd_is_rules_own = crate::attention::dnd_is_rules_own(
        &state.db,
        id,
        latest.as_ref(),
        &crate::lock_now::badge_rows(&state.db, id, now).await,
    )
    .await;
    let relock = crate::handlers::window_relock::card(
        &state.db,
        id,
        latest.as_ref(),
        query.get("notice").map(String::as_str),
        &zone,
        now,
        // Whether each blocked app is allowed under Apps (QA of cmd-expiry, Low 3).
        rows.as_ref()
            .filter(|rows| policy.allowlist_json.is_some() && !rows.allowlist_corrupt)
            .map(|rows| &rows.allowed),
    )
    .await;
    // Without the catalog's pins or the answers it would offer an imposter or an answered Allow
    // (qa-31-s10-code L4).
    let relock = match relock {
        Ok(relock) => relock,
        Err(err) => {
            tracing::error!(device_id = id, %err, "can't read the relock parts");
            return crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.read_phone");
        }
    };
    // The Music row (design 31 step 7): the entries switched on for this phone.
    let music_ticked = crate::handlers::music::ticked_entries(&state.db, id).await;
    if let Err(err) = &music_ticked {
        tracing::error!(device_id = id, %err, "can't read the phone's music");
    }

    // The Spotify account it plays as (qa-26c-merge2-code L3): the badge's rows read it too.
    let spotify_account =
        match crate::handlers::music::spotify_account_warnings(state, &policy).await {
            Ok(warnings) => warnings,
            Err(err) => {
                tracing::error!(device_id = id, %err, "can't read the phone's Spotify account");
                Default::default()
            }
        };

    // Design 108c: the app push rows, from the same function the Devices list reads.
    let app_push = crate::unified_push::health::attention(
        state,
        id,
        latest.as_ref().map(|st| st.reported_at.as_str()),
        now,
    )
    .await
    .unwrap_or_else(|err| {
        tracing::error!(device_id = id, %err, "can't read the phone's app push state");
        Default::default()
    });
    let last_phone_on_ms = crate::parent_events::last_phone_on_ms(&state.db, id)
        .await
        .unwrap_or_else(|err| {
            tracing::error!(device_id = id, %err, "can't read the phone's last start");
            None
        });
    // Design 116: the outside services failing behind this phone's features.
    let integrations = crate::integration_health::for_device(&state.db, id, now)
        .await
        .unwrap_or_else(|err| {
            tracing::error!(device_id = id, %err, "can't read the integrations' health");
            Vec::new()
        });
    // Design 114 §2.6: the integrations' setup steps (design 110's map steps), for the badge and Oppsett's value.
    let setup_part = state.integrations.setup(state, id).await;
    // Design 132 §4.5: the Child PIN on its way keeps the no-Android-PIN alarm quiet.
    let pin_on_its_way = crate::kid_lock::pin_on_its_way(&state.db, id).await;
    // The same rows the Devices list counts, from the parts built above (not read twice).
    let connection = connection_of(state, &device, now);
    let facts = crate::attention::facts_of(
        &crate::attention::Sources {
            device: &device,
            policy: &policy,
            latest: latest.as_ref(),
            relock: &relock,
            call_problems: &call_problems,
            dnd_is_rules_own,
            connection,
            music_ticked: music_ticked.as_deref().unwrap_or(&[]),
            spotify_account,
            app_push: &app_push,
            last_phone_on_ms,
            integrations: &integrations,
            setup_part: &setup_part,
            pin_on_its_way,
        },
        now.timestamp_millis(),
    );
    let attention = crate::attention::items(lang, id, &facts);
    // "Needs attention" while Device › Music shows a warning (qa-31-s7-code M1).
    let needs_attention = || t(lang, "device.summary.value.needs_attention").to_string();
    let (music_value, music_attention) = match &music_ticked {
        Err(_) => (unreadable(), false),
        Ok(_) if facts.music.any() => (needs_attention(), true),
        Ok(ticked) if ticked.is_empty() => (t(lang, "device.about.none").to_string(), false),
        Ok(ticked) => (
            t_count(lang, "device.summary.value.music", ticked.len() as i64, &[]),
            false,
        ),
    };
    // Design 163 D5: Lock Times' row - "Needs attention" while that page shows a warning (the phone's clock) or a rule
    // in force doesn't read (the phone gets a 500 for its settings until it is saved again, qa-31-s9-code N5); else
    // tonight's bedtime, else the rules in force (each has its own switch since 0115) or "None".
    let (time_value, time_attention) = match &time_rules {
        Err(_) => (unreadable(), false),
        Ok(rules) if facts.clock.is_some() || rules.iter().any(|r| r.to_policy().is_err()) => {
            (needs_attention(), true)
        }
        Ok(rules) => match bedtime_today(rules, zone.today(now)) {
            Some(at) => (
                t_params(lang, "device.summary.value.bedtime", &[("at", &at)]),
                false,
            ),
            None if rules.is_empty() => (t(lang, "device.about.none").to_string(), false),
            None => (
                t_count(lang, "device.time.rule_count", rules.len() as i64, &[]),
                false,
            ),
        },
    };
    // The header (§3.2 item 1, §3.10; the user's pick C, 2026-11-01): the first fact that holds
    // (`phone_status`), the lock only while a rule locks, today's bar only for today's report.
    let (lock, screen_time, report_fresh) = match latest
        .as_ref()
        .and_then(|s| time_report(&s.reported_at, &s.lock_reason, s.time_state_json.as_deref()))
    {
        Some((reported_at, report)) if device.enrolled_at.is_some() => {
            // Design 93 §4.5: the badge reads the served rows (a rule turned on now among them).
            let served = crate::lock_now::badge_rows(&state.db, id, now).await;
            let (badge, screen) = badge_and_screen(
                &report,
                reported_at,
                &served,
                &connection,
                facts.calls_enforced,
                &zone,
                now,
            );
            let fresh =
                crate::time_state::report_is_fresh(&report, &connection, reported_at, &zone, now);
            (badge, screen, fresh)
        }
        _ => (None, None, false),
    };
    // Design 163 D5: Screen Time's row - "Needs attention" for that page's warnings (the record unreadable, storage
    // full) or an own limit in force that doesn't read; else D3's one number: what is left while a limit is set, what
    // is used without one; nothing without a count for today.
    let (screen_value, screen_attention) = if facts.ledger_unreadable
        || facts.storage_full
        || (policy.custom_schedule_enabled
            && crate::time_rules::parse_budget(&policy.daily_budget_json).is_err())
    {
        (Some(needs_attention()), true)
    } else {
        (
            screen_time.as_ref().map(|st| screen_row_value(lang, st)),
            false,
        )
    };
    let off = power_off.as_ref().filter(|_| device.enrolled_at.is_some());
    // Design 121 §4.3: flight mode through Vibb's switch, Roaming Av abroad - grey, never "No contact".
    let held = latest
        .as_ref()
        .filter(|_| device.enrolled_at.is_some())
        .and_then(|s| crate::phone_status::held(&connection, Some(s), &policy.abroad, now));
    let dot = crate::phone_status::dot(&connection, off.is_some() || held.is_some(), now).css();
    let header_facts = crate::phone_status::Facts {
        connection: &connection,
        off,
        held,
        lock: lock.as_ref(),
        battery: latest
            .as_ref()
            .and_then(|s| crate::phone_status::Battery::of(s.battery_level, s.battery_charging)),
        low_latched: device.battery_low_since.is_some(),
        screen: screen_time.as_ref(),
        zone_now: zone_now
            .as_ref()
            .map(|(names, since)| (names.as_str(), *since)),
    };
    // Design 94 §6.2: "Roamer i Sverige" last on the second line, while the phone is in touch.
    let status = crate::phone_status::with_roaming(
        crate::phone_status::header(&header_facts, &zone, now),
        &header_facts,
        &zone,
        now,
        latest
            .as_ref()
            .and_then(|s| crate::mobile_network::summary_roaming(lang, s, &policy)),
    );
    // Design 98 §6.2: "Flymodus på siden 21:03" in place of "not heard from" (last on the second line while in touch).
    let status = crate::phone_status::with_airplane(
        status,
        &header_facts,
        &zone,
        now,
        latest
            .as_ref()
            .filter(|_| device.enrolled_at.is_some())
            .and_then(|s| crate::airplane_mode::on_since(s, now)),
    );
    let airplane = latest.as_ref().and_then(crate::airplane_mode::report);
    let airplane_lines = crate::airplane_mode::summary_lines(&zone, now, airplane.as_ref());
    let setup_value = setup_value(
        lang,
        &policy,
        latest.as_ref(),
        &setup_part,
        now.timestamp_millis(),
    );
    let status = crate::phone_status::one_line(status);

    // Activity (design 48); a failed read is no page, never a history that isn't true.
    let activity = match crate::handlers::activity::rows(
        state,
        admin_id,
        id,
        query.get("cancel").map(String::as_str),
        &zone,
        now,
    )
    .await
    {
        Ok(activity) => crate::handlers::activity::Summary::of(activity, lang),
        Err(err) => {
            tracing::error!(device_id = id, %err, "can't read the phone's activity");
            return crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.read_phone");
        }
    };
    let asks = match ask_cards(state, &device, &zone, now).await {
        Ok(asks) => asks,
        Err(err) => {
            tracing::error!(device_id = id, %err, "can't read the request for more time");
            return crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.read_phone");
        }
    };
    // Design 93: a rule turned on now's flash names its rule and end (the newest on-lock's).
    let newest_lock = match crate::lock_now::newest(&state.db, id).await {
        Ok(lock) => lock,
        Err(err) => {
            tracing::error!(device_id = id, %err, "can't read the rule turned on now");
            return crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.read_phone");
        }
    };
    // Design 100 §14.4: "Mamma has already answered" names who did.
    let answerer = if query.get("done").map(String::as_str) == Some("answered_already") {
        let request = query
            .get("request")
            .map(String::as_str)
            .filter(|r| crate::handlers::device_api::time_request_id_ok(r));
        crate::time_answers::last_answerer(&state.db, id, request)
            .await
            .unwrap_or_default()
    } else {
        String::new()
    };
    // Design 123 §3.1: the on-list is the phone's scope, the pause list the pausable rules.
    // A read that fails leaves both lists empty (logged): the sheet then says "Ingen regler", the page still shows.
    let scopes = crate::lock_now::rule_scopes(&state.db, id, now)
        .await
        .unwrap_or_else(|err| {
            tracing::error!(device_id = id, %err, "can't read the phone's rules");
            crate::lock_now::RuleScopes {
                phone: Vec::new(),
                pausable: Vec::new(),
            }
        });
    let done = query
        .get("done")
        .and_then(|code| crate::handlers::lifts::done_flash(code))
        .map(|(group, key, refused)| {
            let (mut rule, at) = newest_lock.as_ref().map_or_else(Default::default, |l| {
                (
                    crate::time_rules::shown_name(lang, &l.rule_name),
                    crate::lock_now::end_words(lang, l.end_minute),
                )
            });
            // Design 123 §3.4: a pause refused names the rule the sheet posted.
            if key == "device.summary.flash.pause_not_in_force" {
                rule = query
                    .get("rule")
                    .and_then(|r| scopes.phone.iter().find(|row| row.id.to_string() == *r))
                    .map(|row| crate::time_rules::shown_name(lang, &row.name))
                    .unwrap_or_default();
            }
            let text = t_params(
                lang,
                key,
                &[
                    ("rule", &rule),
                    ("at", &at),
                    ("name", &device.name),
                    ("parent", &answerer),
                ],
            );
            (crate::handlers::lifts::summary_group(group), text, refused)
        });
    // Design 162 §7: the Husk! tile and sheet; a read error is the page's 500, as the quick actions'.
    let (notes_tile, notes) = match crate::parent_notes::sheet(&state.db, id, lang, query, now)
        .await
    {
        Ok(notes) => notes,
        Err(err) => {
            tracing::error!(device_id = id, %err, "can't read the parent notes");
            return crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.read_phone");
        }
    };
    // Design 93: a refusal from the Regler sheet shows in the sheet it reopens; otherwise in Today's group.
    let refusal = done
        .as_ref()
        .filter(|(_, _, refused)| *refused)
        .map(|(_, text, _)| text.clone());
    let qa = match crate::handlers::quick_actions::build(
        &state.db,
        crate::handlers::quick_actions::Inputs {
            device_id: id,
            latest: latest.as_ref(),
            rules: time_rules.as_deref().unwrap_or(&[]),
            on_rules: &scopes.phone,
            pause_rules: &scopes.pausable,
            query,
            // Design 101 §4.1: a fresh report that says no rule locks (the screen-time lock is none).
            // A rule list that couldn't be read says nothing (fail closed).
            no_rule_now: report_fresh
                && time_rules.is_ok()
                && lock
                    .as_ref()
                    .is_none_or(|b| b.name_key == Some("devices.status.lock.screen_time")),
            rule_in_force: lock
                .as_ref()
                .filter(|b| {
                    b.at_last_report.is_none()
                        && b.name_key != Some("devices.status.lock.screen_time")
                })
                .map(|b| {
                    b.name_key
                        .map(|key| t(lang, key).to_string())
                        .unwrap_or_else(|| b.name.clone())
                }),
            screen: screen_time.as_ref(),
            refusal,
            zone: &zone,
            now,
            notes: notes_tile,
        },
    )
    .await
    {
        Ok(qa) => qa,
        Err(err) => {
            tracing::error!(device_id = id, %err, "can't read the quick actions");
            return crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.read_phone");
        }
    };
    let done = if qa.sheet_flash.is_some() { None } else { done };
    Html(
        DeviceDetailTemplate {
            notes,
            key_wait,
            lang,
            title: device.name.clone(),
            avatar: avatar_class(&device),
            initial: initial(&device.name),
            photo: avatar_photo(&device),
            avatar_error: crate::handlers::device_avatar::error_text(
                query.get("avatar").map(String::as_str),
                lang,
            ),
            connection,
            dot,
            status,
            attention,
            qa,
            asks,
            done,
            lifts,
            // Design 114 §5.8: an un-enrolled phone says so whenever its PIN is unset (it gets no setup code).
            no_parent_pin: if device.enrolled_at.is_none() {
                policy.override_pin_hash.is_none()
            } else {
                managed_without_pin(&policy)
            },
            relock,
            activity,
            access: access_card(
                state,
                &device,
                query.get("notice").map(String::as_str),
                &zone,
                now,
            ),
            about_value: latest
                .as_ref()
                .and_then(|s| s.app_version.as_deref())
                .filter(|v| !v.is_empty())
                .map(|v| {
                    t_params(
                        lang,
                        "device.summary.value.about",
                        &[("version", crate::handlers::device_pages::short_version(v))],
                    )
                }),
            calls_value,
            sms_value,
            apps_value,
            music_value,
            music_attention,
            time_value,
            time_attention,
            screen_value,
            screen_attention,
            calendar_label: crate::i18n::t(lang, "calendar.summary.label"),
            calendar_value: crate::handlers::calendar::summary_value(state, lang, id).await,
            lock_value: t(
                lang,
                if crate::kid_lock::policy_kid_lock(&policy).is_none() {
                    "device.summary.value.pin_off"
                } else {
                    // Design 132: Android's lock is the only lock, so no word for which.
                    "device.summary.value.pin_on"
                },
            ),
            home_value: t_count(lang, "device.summary.value.home", policy.home_columns, &[]),
            filter_value: t(
                lang,
                if policy.vpn_filter_enabled {
                    "common.on"
                } else {
                    "common.off"
                },
            ),
            location_value: t(
                lang,
                match policy.location_mode.as_str() {
                    "off" => "common.off",
                    "interval" => "locate.settings.interval",
                    _ => "locate.settings.on_request",
                },
            ),
            mobile_value: crate::mobile_network::row_value(
                lang,
                &device.name,
                &policy,
                latest.as_ref(),
            ),
            mobile_lines: crate::mobile_network::summary_lines(
                lang,
                &device.name,
                &policy,
                latest.as_ref(),
            ),
            airplane_lines,
            setup_value,
            device,
        }
        .render()
        .unwrap(),
    )
    .into_response()
}

/// Device › Oppsett's row value on the summary (design 114 §5.2): "I oppsett" during the hold, "{n} igjen" while
/// required steps are left, else "Fullført"; no value before the first report (code QA M2). Quiet: the Attention row
/// is the orange one.
fn setup_value(
    lang: Lang,
    policy: &DevicePolicy,
    latest: Option<&crate::models::DeviceStatus>,
    part: &crate::integrations::SetupPart,
    now_ms: i64,
) -> Option<String> {
    let latest = latest?;
    if crate::setup_status::in_hold(latest, now_ms) {
        return Some(t(lang, "setup.value.hold").to_string());
    }
    let (missing, _) = crate::setup_status::state_of(policy, Some(latest), part, &[]);
    Some(match crate::setup_status::count(&missing) {
        0 => t(lang, "setup.value.done").to_string(),
        n => t_count(
            lang,
            "setup.value.left",
            i64::try_from(n).unwrap_or(i64::MAX),
            &[],
        ),
    })
}

/// Where an app's row is on Device › Apps (design 31 step 6): `app-<package>` - the anchor the
/// blocked apps, the Apps tab and the saves link to -, or `catalog-<id>` for a catalog app without
/// a package (or with an older catalog's free-text one). The page's ids and [toggle_app]'s
/// redirect both come from here.
pub(crate) fn app_anchor(package: &str, tracked_app_id: Option<i64>) -> String {
    match tracked_app_id {
        _ if crate::handlers::device_api::is_package_name(package) => format!("app-{package}"),
        Some(id) => format!("catalog-{id}"),
        // No row has this: the status intake drops unnamed apps and `toggle_app` refuses such a
        // post. Not a group's id either, so it can never duplicate one (qa-31-s6-code N3).
        None => "apps".to_string(),
    }
}

/// The reason under a refused switch's row (`?notice=<code>&app=<row>`, design 31 step 6);
/// `None` for a code this page doesn't know.
pub(crate) fn toggle_refusal(lang: Lang, code: &str) -> Option<&'static str> {
    match code {
        "from_play" => Some(t(lang, "device.apps.refused_play")),
        "not_an_app" => Some(t(lang, "device.apps.refused_changed")),
        "dialer_managed" => Some(t(lang, "device.apps.refused_dialer")),
        "perms" => Some(t(lang, "apps.perms.refused")),
        "perms_full" => Some(t(lang, "apps.perms.full")),
        "lock_media_full" => Some(t(lang, "apps.perms.lock_media_full")),
        "lock_media" => Some(t(lang, "apps.lock_screen.refused")),
        _ => None,
    }
}

/// One app's switch on Device › Apps (and the music app's on Device › Music): its own
/// auto-saving form, so a parent never has to find a Save button.
///
/// Takes `package_name` and `tracked_app_id` (each optional): a row may be a catalog app with no
/// package yet, an app the phone reports that the catalog doesn't have, or both
/// (`UnifiedAppRow`).
///
/// On: adds the `device_tracked_apps` row for a catalog app (so it is pushed and kept up to
/// date), allows the package, and cancels an uninstall an earlier "off" queued (the catalog app's
/// own package too). Off: removes both and queues a silent uninstall
/// (`device_pending_uninstalls`) when the phone's last report has the package installed and not
/// preinstalled (a preinstalled app can only be hidden).
///
/// Where it returns (§5.1): `back=music` to Device › Music (`/devices/{id}/music#music-app`, its group; a refusal
/// to `?music_notice=<code>#music-app`, the reason in that group); `back=app` (design 127 §2.3) to the app's own
/// page at its head while it stays allowed, a refusal there too (`?notice=<code>#app-head`); anything else, and the
/// page's Tillatt turned off, to the app's row on Device › Apps (`#app-<package>`): the row moves between Allowed and
/// Not allowed, and the fragment finds it again, with or without JS.
///
/// The package must be a package name (the status intake's rule; it goes into the allowlist), or
/// exactly what the catalog row the post names stores - an older catalog's free text stays
/// switchable (qa-31-s6-code L4). Refused, nothing written: such a package that no longer matches
/// its catalog row (back to the row with `?notice=not_an_app`), turning on a catalog app whose
/// package the phone has from the Play Store (one source per package: `?notice=from_play`); a
/// post naming nothing or another package, Play's core or Vibb itself - by its catalog id or its
/// package (L3) - is a 400 (no page sends one), an unknown phone a 404. A catalog app deleted since
/// the page loaded changes nothing and returns to the group the tap came from (N1). A DB error is
/// a 500.
pub async fn toggle_app(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<std::collections::HashMap<String, String>>,
) -> Response {
    let checked = form.contains_key("selected");
    let package_name = form
        .get("package_name")
        .map(|p| p.trim())
        .unwrap_or("")
        .to_string();
    let tracked_app_id: Option<i64> = form.get("tracked_app_id").and_then(|s| s.parse().ok());

    // Play Store/services/GSF are never the parent's to allow or remove (handy step 7): the
    // launcher keeps them installed, unhidden and out of the kiosk whatever the allowlist says.
    if crate::play::is_play_core(&package_name) {
        return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.play_core");
    }
    // Design 82 D1: a reserved name (Vibb One's built-ins) is never allowed or removed.
    if (package_name.is_empty() && tracked_app_id.is_none())
        || crate::builtin::is_reserved(&package_name)
    {
        return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.not_an_app");
    }
    let failed = |err: sqlx::Error| {
        tracing::error!(device_id = id, package_name, %err, "couldn't change an app");
        crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.change_app")
    };
    match sqlx::query_scalar::<_, i64>("SELECT id FROM devices WHERE id = ?")
        .bind(id)
        .fetch_optional(&state.db)
        .await
    {
        Ok(Some(_)) => {}
        Ok(None) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found");
        }
        Err(err) => return failed(err),
    }
    // Vibb is on every phone and never switched: its row has no switch, and a post naming it by
    // its catalog id or its package is refused (qa-31-s6-code L3).
    match sqlx::query_scalar::<_, i64>(
        "SELECT COUNT(*) FROM tracked_apps WHERE is_launcher = 1 \
         AND (id = ? OR (package_name != '' AND package_name = ?))",
    )
    .bind(tracked_app_id)
    .bind(&package_name)
    .fetch_one(&state.db)
    .await
    {
        Ok(0) => {}
        Ok(_) => {
            return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.launcher_always_on");
        }
        Err(err) => return failed(err),
    }
    // Opened from the Apps tab: every way back to Device › Apps keeps it.
    let from = form
        .get("from")
        .and_then(|f| crate::handlers::device_pages::AppsFrom::parse(f));
    let page = |params: &str, fragment: &str| {
        crate::handlers::device_pages::apps_url(id, params, from, fragment)
    };
    // Device › Music's switch (`back=music`) returns there: the page on a save, its group with the
    // reason on a refusal (design 31 step 7).
    let music = form.get("back").map(String::as_str) == Some("music");
    // Design 127 §2.3: the app's own page's Tillatt (`back=app`) returns there, at its head - on a save that leaves it
    // allowed, and with a refusal's reason; off lands on the list at the row (the page is gone).
    let app_page = form.get("back").map(String::as_str) == Some("app")
        && crate::app_display::valid_package_name(&package_name);
    let refused = |code: &str, anchor: &str| {
        crate::settings_log::refused(Redirect::to(&if music {
            format!("/devices/{id}/music?music_notice={code}#music-app")
        } else if app_page {
            crate::handlers::app_page::page_url(
                id,
                &package_name,
                &format!("notice={code}"),
                from,
                "app-head",
            )
        } else {
            page(&format!("notice={code}&app={anchor}"), anchor)
        }))
    };
    // The catalog app's own package: an uninstall queued for it is cancelled too, and an older
    // catalog's free-text package is accepted only as exactly this.
    let catalog_package = match tracked_app_id {
        Some(tid) => {
            match sqlx::query_scalar::<_, String>(
                "SELECT package_name FROM tracked_apps WHERE id = ?",
            )
            .bind(tid)
            .fetch_optional(&state.db)
            .await
            {
                Ok(Some(package)) => Some(package).filter(|p| !p.is_empty()),
                // Removed from the catalog since the page loaded (a second tab, a double tap):
                // back to the group the tap came from, never the top of the page.
                Ok(None) => {
                    let to = match (music, checked) {
                        (true, _) => format!("/devices/{id}/music#music-app"),
                        (false, true) => page("", "not-allowed"),
                        (false, false) => page("", "allowed"),
                    };
                    return Redirect::to(&to).into_response();
                }
                Err(err) => return failed(err),
            }
        }
        None => None,
    };
    let anchor = app_anchor(&package_name, tracked_app_id);
    if !package_name.is_empty()
        && !crate::handlers::device_api::is_package_name(&package_name)
        && catalog_package.as_deref() != Some(package_name.as_str())
    {
        if tracked_app_id.is_none() {
            return crate::i18n::error(lang, StatusCode::BAD_REQUEST, "error.not_an_app");
        }
        return refused("not_an_app", &anchor);
    }
    // Design 109: while calls are managed the system dialer's row is a link; a stale form can't change it.
    if !package_name.is_empty() {
        match dialer_locked(&state, id, &package_name).await {
            Ok(false) => {}
            Ok(true) => return refused("dialer_managed", &anchor),
            Err(err) => return failed(err),
        }
    }
    let installed = match latest_installed(&state.db, id).await {
        Ok(installed) => installed,
        Err(err) => return failed(err),
    };

    if checked {
        // One source per package: Vibb can't update a Play-installed copy from the catalog
        // (another signature, Android 14's update ownership).
        if let Some(catalog) = &catalog_package
            && installed.iter().any(|a| {
                a.package_name == *catalog
                    && a.installer.as_deref() == Some(crate::play::PLAY_STORE)
            })
        {
            return refused("from_play", &anchor);
        }
        // Privacy review 2026-11-17 M2: a catalog app ticked for the phone (it installs) or a package newly allowed is
        // told to every parent - once per real change, never for a switch already on.
        let mut added = false;
        if let Some(tid) = tracked_app_id {
            match sqlx::query(
                "INSERT OR IGNORE INTO device_tracked_apps (device_id, tracked_app_id) VALUES (?, ?)",
            )
            .bind(id)
            .bind(tid)
            .execute(&state.db)
            .await
            {
                Ok(done) => added |= done.rows_affected() > 0,
                Err(err) => return failed(err),
            }
        }
        // On again before the phone synced: the uninstall the "off" queued is off too - else the
        // next sync would still remove the app ("deleted by your administrator").
        for package in [Some(&package_name), catalog_package.as_ref()]
            .into_iter()
            .flatten()
            .filter(|p| !p.is_empty())
        {
            if let Err(err) = sqlx::query(
                "DELETE FROM device_pending_uninstalls WHERE device_id = ? AND package_name = ?",
            )
            .bind(id)
            .bind(package)
            .execute(&state.db)
            .await
            {
                return failed(err);
            }
        }
        if !package_name.is_empty() {
            match parent_toggle(&state, id, &package_name, true).await {
                // Code QA L3: a tick recorded for a package already on the list is news only when the phone didn't
                // have it (`not_installed`, so it wasn't allowed on the phone) - not a stale tab's second "on".
                Ok((listed, ticked)) => {
                    added |= listed
                        || (ticked
                            && installed
                                .iter()
                                .any(|a| a.package_name == package_name && a.not_installed))
                }
                Err(err) => return allowlist_error_response(lang, id, &package_name, err),
            }
        }
        if added {
            app_added_event(
                &state,
                id,
                &admin,
                &package_name,
                tracked_app_id,
                &installed,
            )
            .await;
        }
    } else {
        if let Some(tid) = tracked_app_id
            && let Err(err) = sqlx::query(
                "DELETE FROM device_tracked_apps WHERE device_id = ? AND tracked_app_id = ?",
            )
            .bind(id)
            .bind(tid)
            .execute(&state.db)
            .await
        {
            return failed(err);
        }
        if !package_name.is_empty() {
            if let Err(err) = parent_toggle(&state, id, &package_name, false).await {
                return allowlist_error_response(lang, id, &package_name, err);
            }
            let removable = installed
                .iter()
                .any(|a| a.package_name == package_name && !a.preinstalled);
            if removable
                && let Err(err) = sqlx::query(
                    "INSERT OR IGNORE INTO device_pending_uninstalls (device_id, package_name) \
                     VALUES (?, ?)",
                )
                .bind(id)
                .bind(&package_name)
                .execute(&state.db)
                .await
            {
                return failed(err);
            }
        }
    }

    let _ = state.command_notify.send(id);
    if music {
        return Redirect::to(&format!("/devices/{id}/music#music-app")).into_response();
    }
    if app_page && checked {
        return Redirect::to(&crate::handlers::app_page::page_url(
            id,
            &package_name,
            "",
            from,
            "app-head",
        ))
        .into_response();
    }
    Redirect::to(&page("", &anchor)).into_response()
}

/// Privacy review 2026-11-17 M2: tells every parent `admin` allowed an app on phone `id` - by the catalog's name, else
/// the phone's label, else the package (a read error words it by the package).
async fn app_added_event(
    state: &AppState,
    id: i64,
    admin: &crate::models::AdminUser,
    package_name: &str,
    tracked_app_id: Option<i64>,
    installed: &[InstalledApp],
) {
    let catalog: Option<String> = match tracked_app_id {
        Some(tid) => sqlx::query_scalar("SELECT name FROM tracked_apps WHERE id = ?")
            .bind(tid)
            .fetch_optional(&state.db)
            .await
            .ok()
            .flatten(),
        None => None,
    };
    let app = catalog
        .filter(|name| !name.trim().is_empty())
        .or_else(|| {
            installed
                .iter()
                .find(|a| a.package_name == package_name)
                .map(|a| a.label.clone())
                .filter(|label| !label.trim().is_empty())
        })
        .unwrap_or_else(|| package_name.to_string());
    let Ok(Some(phone)) = sqlx::query_scalar::<_, String>("SELECT name FROM devices WHERE id = ?")
        .bind(id)
        .fetch_optional(&state.db)
        .await
    else {
        return;
    };
    let key = match tracked_app_id {
        Some(tid) if package_name.is_empty() => format!("catalog-{tid}"),
        _ => package_name.to_string(),
    };
    let told =
        crate::parent_events::app_added(id, &phone, admin.name(), &key, &app, chrono::Utc::now());
    crate::parent_events::raise_logged(state, &told).await;
}

fn allowlist_error_response(
    lang: Lang,
    device_id: i64,
    package_name: &str,
    err: AllowlistError,
) -> axum::response::Response {
    // What went wrong is the log's (`err`); the page says what it means.
    tracing::error!(device_id, package_name, %err, "failed to change allowlist");
    crate::i18n::error(
        lang,
        axum::http::StatusCode::INTERNAL_SERVER_ERROR,
        "error.change_allowed_apps",
    )
}

/// The apps the phone's last report lists installed (none before its first report): where each
/// came from (a Play copy can't also come from the catalog) and whether it is preinstalled (it can
/// only be hidden, never uninstalled).
pub(crate) async fn latest_installed(
    db: &sqlx::SqlitePool,
    device_id: i64,
) -> Result<Vec<InstalledApp>, sqlx::Error> {
    let json: Option<Option<String>> = sqlx::query_scalar(
        "SELECT installed_apps_json FROM device_status WHERE device_id = ? \
         ORDER BY reported_at DESC, id DESC LIMIT 1",
    )
    .bind(device_id)
    .fetch_optional(db)
    .await?;
    Ok(json
        .flatten()
        .as_deref()
        .and_then(|j| serde_json::from_str(j).ok())
        .unwrap_or_default())
}

/// Why [add_to_allowlist]/[parent_toggle] couldn't change the allowlist. Neither ever
/// guesses: a read error or a stored allowlist that isn't valid JSON leaves the row untouched and
/// is reported, instead of being treated as an empty list (which used to silently overwrite a
/// corrupt list on add, and silently keep an "unchecked" app allowed on remove).
#[derive(Debug)]
pub(crate) enum AllowlistError {
    Db(sqlx::Error),
    MissingPolicyRow,
    Corrupt(serde_json::Error),
}

impl std::fmt::Display for AllowlistError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            AllowlistError::Db(err) => write!(f, "database error: {err}"),
            AllowlistError::MissingPolicyRow => write!(f, "no device_policy row"),
            AllowlistError::Corrupt(err) => write!(f, "stored allowlist is not valid JSON: {err}"),
        }
    }
}

impl From<sqlx::Error> for AllowlistError {
    fn from(err: sqlx::Error) -> Self {
        AllowlistError::Db(err)
    }
}

/// Whether `package` is the phone's reported system dialer while calls are managed by Vibb (design 109): then its row
/// on Device › Apps is a link to the Calls page and a post that would change it is refused. One read of the policy's
/// `calls_mode` and the last report's `call_state_json`; false for a phone with no report or no policy row.
pub(crate) async fn dialer_locked(
    state: &AppState,
    device_id: i64,
    package: &str,
) -> Result<bool, sqlx::Error> {
    let mode: Option<String> =
        sqlx::query_scalar("SELECT calls_mode FROM device_policy WHERE device_id = ?")
            .bind(device_id)
            .fetch_optional(&state.db)
            .await?;
    if mode.as_deref() == Some("unmanaged") || mode.is_none() {
        return Ok(false);
    }
    let call_state: Option<Option<String>> = sqlx::query_scalar(
        "SELECT call_state_json FROM device_status WHERE device_id = ? \
         ORDER BY reported_at DESC, id DESC LIMIT 1",
    )
    .bind(device_id)
    .fetch_optional(&state.db)
    .await?;
    let call_state: Option<serde_json::Value> = call_state
        .flatten()
        .and_then(|json| serde_json::from_str(&json).ok());
    Ok(crate::handlers::device_api::system_dialer(call_state.as_ref()).as_deref() == Some(package))
}

/// Read-modify-write of one device's allowlist in a single transaction, so a concurrent writer
/// (another toggle, the heartbeat bootstrap) can't be lost in between. `edit` returns whether it
/// changed anything; nothing is written if not. A `NULL` allowlist (unmanaged) starts as empty.
/// `BEGIN IMMEDIATE`: it reads then writes, so two toggles can't both read the old list.
async fn edit_allowlist(
    state: &AppState,
    device_id: i64,
    edit: impl FnOnce(&mut Vec<String>) -> bool,
) -> Result<bool, AllowlistError> {
    let mut changed = false;
    let mut tx = state.db.begin_with("BEGIN IMMEDIATE").await?;
    let pruned = edit_allowlist_in(&mut tx, device_id, true, |packages| {
        changed = edit(packages);
        changed
    })
    .await?;
    tx.commit().await?;
    if pruned > 0 {
        let _ = state.command_notify.send(device_id);
    }
    Ok(changed)
}

/// [edit_allowlist] on a connection already in a transaction (design 109: `calls::save_settings` re-adds the dialer
/// in its own). With `null_starts_empty` false a `NULL` allowlist (apps not managed) is left `NULL`: adding would start
/// managing the apps with one app. Returns how many push registrations the write pruned (the caller nudges after its commit).
pub(crate) async fn edit_allowlist_in(
    conn: &mut sqlx::SqliteConnection,
    device_id: i64,
    null_starts_empty: bool,
    edit: impl FnOnce(&mut Vec<String>) -> bool,
) -> Result<u64, AllowlistError> {
    let current: Option<Option<String>> =
        sqlx::query_scalar("SELECT allowlist_json FROM device_policy WHERE device_id = ?")
            .bind(device_id)
            .fetch_optional(&mut *conn)
            .await?;
    let current = current.ok_or(AllowlistError::MissingPolicyRow)?;
    let mut packages: Vec<String> = match current.as_deref() {
        Some(json) => serde_json::from_str(json).map_err(AllowlistError::Corrupt)?,
        None if null_starts_empty => Vec::new(),
        None => return Ok(0),
    };
    if !edit(&mut packages) {
        return Ok(0);
    }
    let json = serde_json::to_string(&packages).expect("a list of strings always serializes");
    sqlx::query(
        "UPDATE device_policy SET allowlist_json = ?, updated_at = datetime('now') \
         WHERE device_id = ?",
    )
    .bind(&json)
    .bind(device_id)
    .execute(&mut *conn)
    .await?;
    // Design 108 (L10, R1-SR M2): an app that left the list loses its push registrations, on this same connection
    // (inside the caller's transaction, before its commit); the caller nudges the phone after the commit when any went.
    let pruned = crate::unified_push::prune_disallowed(&mut *conn, device_id).await?;
    Ok(pruned)
}

/// Adds one package to a device's allowlist if it isn't already there (`true`: it wasn't). Used by the catalog's
/// auto-allow (`device_api::allow_installed_catalog_apps`), never as the parent's tick ([parent_toggle]). `updated_at` is bumped like every other
/// `device_policy` write, so the "changed since last sync" nudge story stays consistent even though
/// this isn't going through the normal `update_policy` form save.
pub(crate) async fn add_to_allowlist(
    state: &AppState,
    device_id: i64,
    package_name: &str,
) -> Result<bool, AllowlistError> {
    edit_allowlist(state, device_id, |packages| {
        if packages.iter().any(|p| p == package_name) {
            return false;
        }
        packages.push(package_name.to_string());
        true
    })
    .await
}

/// The parent's switch for one package ([toggle_app]): on adds it to the allowlist and records the parent's tick
/// (design 149 §2: the phone installs a system app it has but not for its user only on this tick), off removes both -
/// in one `BEGIN IMMEDIATE` transaction, so nothing is written unless both are. Returns whether the allowlist and
/// whether the ticks changed.
pub(crate) async fn parent_toggle(
    state: &AppState,
    device_id: i64,
    package_name: &str,
    on: bool,
) -> Result<(bool, bool), AllowlistError> {
    let mut listed = false;
    let mut tx = state.db.begin_with("BEGIN IMMEDIATE").await?;
    let pruned = edit_allowlist_in(&mut tx, device_id, true, |packages| {
        let had = packages.iter().any(|p| p == package_name);
        if on && !had {
            packages.push(package_name.to_string());
        } else if !on {
            packages.retain(|p| p != package_name);
        }
        listed = had != on;
        listed
    })
    .await?;
    let ticked = crate::system_apps::set_parent_tick(&mut tx, device_id, package_name, on).await?;
    tx.commit().await?;
    if pruned > 0 {
        let _ = state.command_notify.send(device_id);
    }
    Ok((listed, ticked))
}

/// The quick controls (Home Screen) and the web filter switch (Web Filter). Since design 31 step 5
/// the two live on two pages, so the form says which part it carries (§5.6, H1): `section=quick`
/// writes only the quick controls and returns to their group, `/devices/{id}/home#quick-controls`,
/// `section=filter` only the filter and returns to `/devices/{id}/filter#filter` (§5.1.4). A
/// missing or unknown section is a 400. Unticked = off, as every checkbox. 404 for an unknown phone, 500
/// on a DB error (nothing written either way); nudges the phone. `Form<HashMap<...>>` is safe:
/// nothing here is a repeated-name checkbox group.
pub async fn update_policy(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Form(fields): Form<std::collections::HashMap<String, String>>,
) -> axum::response::Response {
    let (quick, filter, back) = match fields.get("section").map(String::as_str) {
        Some("quick") => (true, false, format!("/devices/{id}/home#quick-controls")),
        Some("filter") => (false, true, format!("/devices/{id}/filter#filter")),
        _ => {
            return crate::i18n::error(
                lang,
                axum::http::StatusCode::BAD_REQUEST,
                "error.unknown_section",
            );
        }
    };
    // Home, status bar info, recents, notifications, and the power button menu don't let a kid
    // reach anything outside the pinned/allowed app set - Home just re-navigates within it,
    // recents only lists apps already in it, status bar info is read-only, notifications can only
    // come from allowed apps, and the power button menu just offers power off/restart/etc, not
    // app access. None of these are real restrictions, just navigation/system convenience, so
    // they're always on rather than admin-configurable - previously notifications and the power
    // button menu had their own checkboxes, but there was never a real reason for a parent to want
    // either one off while kiosk mode is on, so those were removed (see device_detail.html).
    //
    // Keyguard is also forced on unconditionally, for a very different reason: a real device got
    // stuck at boot after GrapheneOS's own auto-reboot-after-inactivity feature re-locked storage
    // (Before First Unlock/FBE) while this bit was off. LOCK_TASK_FEATURE_KEYGUARD is disabled by
    // default in lock-task mode, and that suppression is a DevicePolicyManager-level setting
    // enforced by system_server itself - it keeps applying even before the device is decrypted,
    // when this app's own process can't run at all (its components aren't resolvable pre-unlock).
    // With keyguard off and this app the exclusive enforced Home app, there was no lock screen to
    // enter a PIN into *and* no launcher available either - a total deadlock recoverable only via
    // hardware-level recovery mode. Forcing this bit on guarantees Android's own (already
    // direct-boot-aware) keyguard can always come up after any reboot, regardless of kiosk
    // config. The real tradeoff: every kiosk-mode device now also requires a PIN to resume from
    // sleep, not just after a reboot - Android doesn't expose those as separate bits.
    let lock_task_features: i64 = DEFAULT_LOCK_TASK_FEATURES;

    let mut quick_controls_mask: i64 = 0;
    if fields.contains_key("quick_control_wifi") {
        quick_controls_mask |= QUICK_CONTROL_WIFI;
    }
    if fields.contains_key("quick_control_bluetooth") {
        quick_controls_mask |= QUICK_CONTROL_BLUETOOTH;
    }
    if fields.contains_key("quick_control_brightness") {
        quick_controls_mask |= QUICK_CONTROL_BRIGHTNESS;
    }
    if fields.contains_key("quick_control_sound") {
        quick_controls_mask |= QUICK_CONTROL_SOUND;
    }
    if fields.contains_key("quick_control_touch") {
        quick_controls_mask |= QUICK_CONTROL_TOUCH;
    }
    if fields.contains_key("quick_control_airplane") {
        quick_controls_mask |= QUICK_CONTROL_AIRPLANE;
    }
    if fields.contains_key("quick_control_shortcuts") {
        quick_controls_mask |= QUICK_CONTROL_SHORTCUTS;
    }
    if fields.contains_key("quick_control_rotate") {
        quick_controls_mask |= QUICK_CONTROL_ROTATE;
    }

    // Security review S-L5: pairing any Bluetooth device, not only headphones and speakers (a quick-controls field).
    let bluetooth_any_device = fields.contains_key("bluetooth_any_device");
    let vpn_filter_enabled = fields.contains_key("vpn_filter_enabled");

    // The parent PIN has its own card and save since design 24 (`handlers::parent_pin`): this
    // form's SQL never touches it. A part the form didn't carry binds NULL and keeps its value.
    let result = sqlx::query(
        "UPDATE device_policy SET kiosk_desired = 1, lock_task_features = ?, \
         quick_controls_mask = COALESCE((quick_controls_mask & ?) | ?, quick_controls_mask), \
         bluetooth_any_device = COALESCE(?, bluetooth_any_device), \
         vpn_filter_enabled = COALESCE(?, vpn_filter_enabled), updated_at = datetime('now') \
         WHERE device_id = ?",
    )
    .bind(lock_task_features)
    // Design 97 §5: bit 32 (the kid's Mobildata switch) is the Mobilnett page's; this form keeps it.
    .bind(QUICK_CONTROL_MOBILE_DATA)
    .bind(quick.then_some(quick_controls_mask))
    .bind(quick.then_some(bluetooth_any_device))
    .bind(filter.then_some(vpn_filter_enabled))
    .bind(id)
    .execute(&state.db)
    .await;
    match result {
        Ok(done) if done.rows_affected() == 0 => crate::i18n::error(
            lang,
            axum::http::StatusCode::NOT_FOUND,
            "error.device_not_found",
        ),
        Ok(_) => {
            // Nudges the device to re-sync at once over its SSE connection rather than waiting
            // out the background poll - the nudge carries no data, the device just re-fetches
            // /api/devices/policy, the same dispatch path as a scheduled sync.
            let _ = state.command_notify.send(id);
            Redirect::to(&back).into_response()
        }
        Err(err) => {
            tracing::error!(device_id = id, %err, "failed to save the policy form");
            crate::i18n::error(
                lang,
                axum::http::StatusCode::INTERNAL_SERVER_ERROR,
                "error.save_failed_log",
            )
        }
    }
}

/// Lock Screen & PINs' Child PIN (handy step 10; design 31 step 4; design 132: the PIN of Android's lock): set or
/// change the kid's PIN. A PIN must be 4-6 digits, needs an override PIN and must not be the override PIN
/// (`kid_lock::decide_kid_pin`); without the key file it can't be kept (`save_not_kept`); a refused save writes
/// nothing and says why. Removing it is refused (`not_removed`, design 132 Q1 (a)). The first PIN also blocks safe
/// mode (decision after QA review: safe mode skips Vibb's policies) - the parent can switch that off again in
/// Advanced › Restrictions. 404 for an unknown device, 500 on a DB error; security event `kid_pin_changed`; nudges
/// the phone. Every outcome redirects to `/devices/{id}/lock?notice=<code>#child-pin` (the flash in its group).
pub async fn update_kid_lock(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
    Form(form): Form<std::collections::HashMap<String, String>>,
) -> Response {
    let current =
        match sqlx::query_as::<_, DevicePolicy>("SELECT * FROM device_policy WHERE device_id = ?")
            .bind(id)
            .fetch_optional(&state.db)
            .await
        {
            Ok(Some(policy)) => policy,
            Ok(None) => {
                return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found");
            }
            Err(err) => {
                tracing::error!(device_id = id, %err, "can't read the policy for the kid lock");
                return crate::i18n::error(
                    lang,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "error.save_failed_log",
                );
            }
        };
    let back = |code: &str| {
        Redirect::to(&format!("/devices/{id}/lock?notice={code}#child-pin")).into_response()
    };

    // Design 132 Q1 (a): the Child PIN is changed, never removed - Android's PIN stays once the phone has had one. A
    // post from a page before it is refused with nothing written.
    if form.contains_key("clear_kid_pin") {
        return crate::settings_log::refused(back("not_removed"));
    }
    // Design 132 §4.2: without the key file the PIN can't be kept, so it could never reach Android's lock - refused,
    // nothing written (the server log said why at the start).
    let Some(key) = state.kid_pin_key.as_deref() else {
        return crate::settings_log::refused(back("save_not_kept"));
    };
    let (result, code) = {
        let new_pin = crate::kid_pin::KidPin::new(
            form.get("new_kid_pin")
                .map(|p| p.trim().to_string())
                .unwrap_or_default(),
        );
        let checked = new_pin.clone();
        let override_hash = current.override_pin_hash.clone();
        let override_salt = current.override_pin_salt.clone();
        // Two PBKDF2 runs: off the async workers.
        let decided = tokio::task::spawn_blocking(move || {
            crate::kid_lock::decide_kid_pin(
                checked.as_str(),
                override_hash.as_deref(),
                override_salt.as_deref(),
            )
        })
        .await;
        let (hash, salt, length) = match decided {
            Ok(Ok(new)) => new,
            Ok(Err(refusal)) => return crate::settings_log::refused(back(refusal.code())),
            Err(err) => {
                tracing::error!(device_id = id, %err, "kid PIN hashing failed");
                return crate::i18n::error(
                    lang,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "error.save_failed_log",
                );
            }
        };
        // The first kid PIN turns the safe-boot block on; later changes leave the switch alone.
        let first = current.kid_pin_hash.is_none();
        let block_safe_boot = first || current.hardening.disallow_safe_boot;
        // Design 59 §2.1: sealed for this phone's row.
        let sealed = crate::kid_pin::seal(key, id, &new_pin);
        // Only while the override PIN still exists: a parallel "remove unlock code" can't leave a
        // kid PIN without its parent code (qa-10-code #9); zero rows = refused. When the switch
        // goes on is kept for the unseen-boots advice (QA 24b Low 12). The PIN and rev the phone
        // last confirmed are kept over any number of saves (`prev`, both keyed on prev_rev being
        // unset, so a legacy PIN with no sealed copy stays "an earlier PIN" - qa-59-revision M-2;
        // SET reads the row as it was), and the phone gets the new PIN as a command in the same
        // transaction.
        let result = async {
            let mut tx = state.db.begin().await?;
            let saved = sqlx::query(
                "UPDATE device_policy SET kid_pin_hash = ?, kid_pin_salt = ?, kid_pin_length = ?, \
                 kid_pin_prev_sealed = CASE WHEN kid_pin_prev_rev IS NULL THEN kid_pin_sealed \
                 ELSE kid_pin_prev_sealed END, \
                 kid_pin_prev_rev = CASE WHEN kid_pin_prev_rev IS NULL THEN kid_pin_rev \
                 ELSE kid_pin_prev_rev END, \
                 kid_pin_sealed = ?, kid_pin_rev = kid_pin_rev + 1, \
                 disallow_safe_boot_set_at_ms = CASE WHEN ? AND NOT disallow_safe_boot THEN ? \
                 ELSE disallow_safe_boot_set_at_ms END, \
                 disallow_safe_boot = ?, updated_at = datetime('now') \
                 WHERE device_id = ? AND override_pin_hash IS NOT NULL",
            )
            .bind(&hash)
            .bind(&salt)
            .bind(length)
            .bind(&sealed)
            .bind(block_safe_boot)
            .bind(chrono::Utc::now().timestamp_millis())
            .bind(block_safe_boot)
            .bind(id)
            .execute(&mut *tx)
            .await?
            .rows_affected()
                > 0;
            if saved {
                crate::kid_lock::queue_pin_command(&mut *tx, id, None, Some(admin.id)).await?;
            }
            tx.commit().await?;
            Ok::<bool, sqlx::Error>(saved)
        }
        .await;
        let result = match result {
            Ok(false) => {
                return crate::settings_log::refused(back(
                    crate::kid_lock::KidPinRefusal::NeedsOverride.code(),
                ));
            }
            Ok(true) => Ok(()),
            Err(err) => Err(err),
        };
        let code = if first && !current.hardening.disallow_safe_boot {
            "saved_safe_boot"
        } else {
            "saved"
        };
        (result, code)
    };
    if let Err(err) = result {
        tracing::error!(device_id = id, %err, "failed to save the kid PIN");
        return crate::i18n::error(
            lang,
            StatusCode::INTERNAL_SERVER_ERROR,
            "error.save_failed_log",
        );
    }
    security::record_security_event(
        &state.db,
        "kid_pin_changed",
        Some(&admin.username),
        None,
        Some(security::Detail::facts(format!("device {id}"))),
    )
    .await;
    let _ = state.command_notify.send(id);
    back(code)
}

/// Design 59 §2.3, "Send the Child PIN again": the queue rule as after a save (a `set_kid_pin`
/// when a copy is kept, the phone can take it and none waits). Back to
/// the Child PIN group with `pin_sent`, `pin_not_kept` (no copy: set it again) or `pin_not_sent`;
/// a queued one is logged (`kid_pin_sent`) and nudges the phone. 404 for an unknown phone, 500 on
/// a DB error.
pub async fn send_kid_pin(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Extension(CurrentAdmin(admin)): Extension<CurrentAdmin>,
) -> Response {
    let back = |code: &str| {
        Redirect::to(&format!("/devices/{id}/lock?notice={code}#child-pin")).into_response()
    };
    let failed = |err: sqlx::Error| {
        tracing::error!(device_id = id, %err, "couldn't send the Child PIN again");
        crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.send_failed")
    };
    let kept: Option<bool> = match sqlx::query_scalar(
        "SELECT kid_pin_sealed IS NOT NULL FROM device_policy WHERE device_id = ?",
    )
    .bind(id)
    .fetch_optional(&state.db)
    .await
    {
        Ok(kept) => kept,
        Err(err) => return failed(err),
    };
    match kept {
        None => return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found"),
        Some(false) => return back("pin_not_kept"),
        Some(true) => {}
    }
    match crate::kid_lock::queue_pin_command(&state.db, id, None, Some(admin.id)).await {
        Ok(true) => {}
        Ok(false) => return back("pin_not_sent"),
        Err(err) => return failed(err),
    }
    security::record_security_event(
        &state.db,
        "kid_pin_sent",
        Some(&admin.username),
        None,
        Some(security::Detail::facts(format!("device {id}"))),
    )
    .await;
    let _ = state.command_notify.send(id);
    back("pin_sent")
}

/// Advanced › Restrictions (the "Phone hardening" card until design 31 step 3): one
/// auto-submitting form with every switch, so a missing checkbox really means "off" (same pattern
/// as the calls switches). 404 for an unknown device, 500 (nothing written) on a DB error; nudges
/// the phone like every other policy change.
pub async fn update_hardening(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Form(form): Form<std::collections::HashMap<String, String>>,
) -> axum::response::Response {
    let on = |key: &str| form.contains_key(key);
    // When "Block safe mode" goes on (QA 24b Low 12: the unseen-boots advice); off clears it.
    // SET reads the old values, so `disallow_safe_boot` in the CASE is the switch before the save.
    let result = sqlx::query(
        "UPDATE device_policy SET \
         disallow_safe_boot_set_at_ms = CASE WHEN NOT ? THEN NULL \
         WHEN NOT disallow_safe_boot THEN ? ELSE disallow_safe_boot_set_at_ms END, \
         disallow_factory_reset = ?, disallow_add_user = ?, \
         disallow_modify_accounts = ?, disallow_config_vpn = ?, disallow_usb_file_transfer = ?, \
         disallow_debugging_features = ?, disallow_safe_boot = ?, lock_location = ?, \
         disallow_airplane_mode = ?, disallow_config_locale = ?, \
         disallow_screen_capture = ?, disallow_config_credentials = ?, \
         updated_at = datetime('now') WHERE device_id = ?",
    )
    .bind(on("disallow_safe_boot"))
    .bind(chrono::Utc::now().timestamp_millis())
    .bind(on("disallow_factory_reset"))
    .bind(on("disallow_add_user"))
    .bind(on("disallow_modify_accounts"))
    .bind(on("disallow_config_vpn"))
    .bind(on("disallow_usb_file_transfer"))
    .bind(on("disallow_debugging_features"))
    .bind(on("disallow_safe_boot"))
    .bind(on("lock_location"))
    .bind(on("disallow_airplane_mode"))
    .bind(on("disallow_config_locale"))
    .bind(on("disallow_screen_capture"))
    .bind(on("disallow_config_credentials"))
    .bind(id)
    .execute(&state.db)
    .await;
    match result {
        Ok(done) if done.rows_affected() == 0 => crate::i18n::error(
            lang,
            axum::http::StatusCode::NOT_FOUND,
            "error.device_not_found",
        ),
        Ok(_) => {
            let _ = state.command_notify.send(id);
            // Its group (design 31 §5.1.4); scroll-restore.js keeps the exact position.
            Redirect::to(&format!("/devices/{id}/advanced#restrictions")).into_response()
        }
        Err(err) => {
            tracing::error!(device_id = id, %err, "failed to save hardening switches");
            crate::i18n::error(
                lang,
                axum::http::StatusCode::INTERNAL_SERVER_ERROR,
                "error.save_failed_log",
            )
        }
    }
}

/// Home Screen's language ("system", "nb", "en"), apps per row (3 or 4) and the phone's clock
/// format ("system", "24", "12"; design 34 P12): one auto-saving form (design 31 §5.6); an unknown
/// or missing clock format is a 400 and nothing is written. Back to its group,
/// `/devices/{id}/home#layout` (§5.1.4).
pub async fn update_launcher_ui(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Form(form): Form<std::collections::HashMap<String, String>>,
) -> axum::response::Response {
    let language = form.get("language").map(String::as_str).unwrap_or("system");
    let columns = form
        .get("home_columns")
        .and_then(|c| c.parse::<i64>().ok())
        .unwrap_or(3);
    let clock_format = form.get("clock_format").map(String::as_str).unwrap_or("");
    if !crate::models::LAUNCHER_LANGUAGES.contains(&language)
        || !(columns == 3 || columns == 4)
        || !crate::models::CLOCK_FORMATS.contains(&clock_format)
    {
        return crate::i18n::error(
            lang,
            axum::http::StatusCode::BAD_REQUEST,
            "error.unknown_launcher_ui",
        );
    }
    let result = sqlx::query(
        "UPDATE device_policy SET launcher_language = ?, home_columns = ?, \
         clock_format = ?, updated_at = datetime('now') \
         WHERE device_id = ?",
    )
    .bind(language)
    .bind(columns)
    .bind(clock_format)
    .bind(id)
    .execute(&state.db)
    .await;
    match result {
        Ok(done) if done.rows_affected() == 0 => crate::i18n::error(
            lang,
            axum::http::StatusCode::NOT_FOUND,
            "error.device_not_found",
        ),
        Ok(_) => {
            let _ = state.command_notify.send(id);
            Redirect::to(&format!("/devices/{id}/home#layout")).into_response()
        }
        Err(err) => {
            tracing::error!(device_id = id, %err, "failed to save launcher settings");
            crate::i18n::error(
                lang,
                axum::http::StatusCode::INTERNAL_SERVER_ERROR,
                "error.save_failed_log",
            )
        }
    }
}

/// Lock Screen & PINs' "Turn off after" (migrations/0032; design 31 step 4): one auto-saving
/// select. Only a value from `SCREEN_TIMEOUTS` is accepted; anything else is a 400 and nothing is
/// written. Back to its group, `/devices/{id}/lock#screen` (§5.1.4).
pub async fn update_screen_timeout(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Form(form): Form<std::collections::HashMap<String, String>>,
) -> axum::response::Response {
    let Some(seconds) = form
        .get("screen_timeout_seconds")
        .and_then(|s| s.parse::<i64>().ok())
        .filter(|s| crate::models::SCREEN_TIMEOUTS.iter().any(|(v, _)| v == s))
    else {
        return crate::i18n::error(
            lang,
            axum::http::StatusCode::BAD_REQUEST,
            "error.unknown_timeout",
        );
    };
    let result = sqlx::query(
        "UPDATE device_policy SET screen_timeout_seconds = ?, updated_at = datetime('now') \
         WHERE device_id = ?",
    )
    .bind(seconds)
    .bind(id)
    .execute(&state.db)
    .await;
    match result {
        Ok(done) if done.rows_affected() == 0 => crate::i18n::error(
            lang,
            axum::http::StatusCode::NOT_FOUND,
            "error.device_not_found",
        ),
        Ok(_) => {
            let _ = state.command_notify.send(id);
            Redirect::to(&format!("/devices/{id}/lock#screen")).into_response()
        }
        Err(err) => {
            tracing::error!(device_id = id, %err, "failed to save the screen timeout");
            crate::i18n::error(
                lang,
                axum::http::StatusCode::INTERNAL_SERVER_ERROR,
                "error.save_failed_log",
            )
        }
    }
}

/// Remove Phone… (`POST /devices/{id}/delete`, Advanced's `#remove`): the password again (or a passkey), as Show Child
/// PIN and Erase Phone do (`admin_auth::confirm`; three wrong in a row end the sessions). 404 for an unknown phone,
/// before any password is checked; a refusal renders Advanced (400) with the confirm open and the reason under the
/// field. Removed: the phone's rows, token, streams and files go, `device_removed` is logged with the phone's name and
/// every parent is told at once ([crate::parent_events::phone_removed]), then the phone list. Only the request whose
/// `DELETE` took the row logs and tells: a second Remove at the same time is a 404, a failed one a 500 - neither tells.
pub async fn delete_device(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    who: crate::admin_auth::Who,
    Form(form): Form<std::collections::HashMap<String, String>>,
) -> Response {
    use crate::admin_auth::Confirmed;
    let name: Option<String> = match sqlx::query_scalar("SELECT name FROM devices WHERE id = ?")
        .bind(id)
        .fetch_optional(&state.db)
        .await
    {
        Ok(name) => name,
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't read the phone to remove");
            return crate::i18n::error(
                lang,
                StatusCode::INTERNAL_SERVER_ERROR,
                "error.save_failed_log",
            );
        }
    };
    let Some(name) = name else {
        return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found");
    };
    let field = |key: &str| form.get(key).map(String::as_str).unwrap_or_default();
    match crate::admin_auth::confirm(&state, &who, field("password"), field("assertion"), lang)
        .await
    {
        Confirmed::Yes => {}
        Confirmed::Answer(answer) => return answer,
        Confirmed::No(why) => {
            return crate::handlers::device_pages::advanced_page(
                &state,
                lang,
                id,
                &std::collections::HashMap::new(),
                StatusCode::BAD_REQUEST,
                crate::handlers::device_pages::Refusal::Delete(why),
                &who,
            )
            .await;
        }
    }
    // Design 87: the logos its rows name, read before the rows go with it.
    let logos = crate::app_logos::hashes_of(&state.db, id).await;
    // The row and the phone's own security-log lines in one transaction
    // (`security::delete_phone_lines`); the parents' lines about the phone stay.
    // Whether this request removed the row: a second Remove at the same time finds it gone and tells nothing.
    let deleted = async {
        let mut tx = state.db.begin().await?;
        let removed = sqlx::query("DELETE FROM devices WHERE id = ?")
            .bind(id)
            .execute(&mut *tx)
            .await?
            .rows_affected()
            == 1;
        if !removed {
            return Ok(false);
        }
        crate::security::delete_phone_lines(&mut tx, id).await?;
        tx.commit().await?;
        Ok::<_, sqlx::Error>(true)
    }
    .await;
    match deleted {
        Ok(true) => {}
        Ok(false) => {
            return crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found");
        }
        Err(err) => {
            tracing::error!(device_id = id, %err, "couldn't delete the phone");
            return crate::i18n::error(
                lang,
                StatusCode::INTERNAL_SERVER_ERROR,
                "error.save_failed_log",
            );
        }
    }
    // The parent's line names the phone and stays (`security::delete_phone_lines` takes only the phone's own).
    security::record_security_event(
        &state.db,
        "device_removed",
        Some(&who.admin.username),
        None,
        Some(security::Detail::facts(name.as_str())),
    )
    .await;
    let told = crate::parent_events::phone_removed(id, &name, who.admin.name(), chrono::Utc::now());
    crate::parent_events::raise_logged(&state, &told).await;
    // Its token stops working and its open command streams end (design 22 QA d: auth is checked
    // only when a stream opens).
    state.tokens.refresh(&state.db, id, None).await;
    // Design 129: its keys went with the row (ON DELETE CASCADE); the index follows.
    state.device_keys.index.refresh(&state.db, id).await;
    state.device_keys.forget_device(id);
    state.command_streams.close_device(id);
    state.limits.forget_device(id);
    // Once more now that its token and streams are gone: a request already past the token check
    // may have written a line after the transaction.
    if let Ok(mut conn) = state.db.acquire().await {
        crate::security::delete_phone_lines(&mut conn, id)
            .await
            .ok();
    }
    // device_contacts rows went with the device (ON DELETE CASCADE); drop address-book entries
    // no other device has.
    sqlx::query(
        "DELETE FROM contacts WHERE NOT EXISTS \
         (SELECT 1 FROM device_contacts WHERE contact_id = contacts.id)",
    )
    .execute(&state.db)
    .await
    .ok();
    crate::photos::prune(&state).await;
    // Its own picture went with its row (server round C).
    crate::photos::DEVICE_AVATARS
        .prune(&state.db, &state.avatar_dir)
        .await;
    crate::app_logos::prune_hashes(&state, &logos).await;
    // Design 125 A5: the Apple cache goes when no phone left has its switch on.
    state
        .integrations
        .prune(&state, crate::integrations::Prune::DeviceDeleted)
        .await;

    Redirect::to("/devices").into_response()
}

/// The summary's zones (design 64 §3.5): the zones the phone is in now ([Zone::here_now]: inside,
/// nothing pending, the newest fix `fresh` - code QA Q-1, Q-2), their names ("Home · Garden") and
/// the latest `side_since` among them, which the header words as "Home since 15:42"
/// (`phone_status`); `None` otherwise (a stale phone's summary says nothing; its Locate row says
/// when it was last seen there).
///
/// [Zone::here_now]: crate::zones::Zone::here_now
pub(crate) fn zone_now(
    zones: &[crate::zones::Zone],
    fresh: bool,
) -> Option<(String, Option<chrono::DateTime<chrono::Utc>>)> {
    let here: Vec<&crate::zones::Zone> = zones.iter().filter(|z| z.here_now(fresh)).collect();
    if here.is_empty() {
        return None;
    }
    let names = here
        .iter()
        .map(|z| z.name.as_str())
        .collect::<Vec<_>>()
        .join(" · ");
    let since = here
        .iter()
        .filter_map(|z| z.side_since.as_deref())
        .filter_map(crate::display_time::parse_db_utc)
        .max();
    Some((names, since))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Design 163 D5: Lock Times' row reads the bedtime window starting today (school nights Sunday-Thursday, free
    /// nights Friday and Saturday); none on a day without one or for a bedtime that doesn't read.
    #[test]
    fn tonights_bedtime() {
        let bedtime = |days: &str| crate::time_rules::TimeRuleRow {
            id: 1,
            device_id: Some(1),
            name: "Bedtime".into(),
            kind: "bedtime".into(),
            calls_allowed: true,
            exempt_apps_json: "[]".into(),
            days_json: days.into(),
            sort_order: 0,
            bedtime: true,
            calendar_allowed: false,
            silent: false,
        };
        let school_only = bedtime(
            r#"[{"start":1260,"end":420},{"start":1260,"end":420},{"start":1260,"end":420},{"start":1260,"end":420},null,null,{"start":1260,"end":420}]"#,
        );
        let day = |s: &str| chrono::NaiveDate::parse_from_str(s, "%Y-%m-%d").unwrap();
        // 2026-11-16 is a Monday, 2026-11-20 a Friday.
        assert_eq!(
            bedtime_today(std::slice::from_ref(&school_only), day("2026-11-16")).as_deref(),
            Some("21:00")
        );
        assert_eq!(bedtime_today(&[school_only], day("2026-11-20")), None);
        assert_eq!(
            bedtime_today(&[bedtime("not json")], day("2026-11-16")),
            None
        );
        assert_eq!(bedtime_today(&[], day("2026-11-16")), None);
    }

    /// Design 163 D3, D5: Screen Time's row - left with a limit, used up, used without one, the phone's day in the
    /// fallback zone.
    #[test]
    fn the_screen_time_row() {
        let st = |used, budget, day: Option<&str>| crate::time_state::ScreenTime {
            used,
            budget,
            day: day.map(str::to_string),
        };
        let en = Lang::En;
        assert_eq!(
            screen_row_value(en, &st(35, Some(90), None)),
            "55\u{a0}min left today"
        );
        assert_eq!(
            screen_row_value(en, &st(90, Some(90), None)),
            "Used up today"
        );
        assert_eq!(
            screen_row_value(en, &st(40, None, None)),
            "40\u{a0}min today"
        );
        assert_eq!(
            screen_row_value(en, &st(40, None, Some("13 Oct"))),
            "40\u{a0}min on 13 Oct"
        );
        assert_eq!(
            screen_row_value(Lang::Nb, &st(35, Some(90), None)),
            "55\u{a0}min igjen i dag"
        );
        // Code QA L2: a limit in the fallback zone names the phone's day too.
        assert_eq!(
            screen_row_value(en, &st(35, Some(90), Some("13 Oct"))),
            "55\u{a0}min left on 13 Oct"
        );
        assert_eq!(
            screen_row_value(en, &st(90, Some(90), Some("13 Oct"))),
            "Used up on 13 Oct"
        );
    }

    #[test]
    fn the_avatar_letter_is_one_letter() {
        assert_eq!(initial("anna"), "A");
        assert_eq!(initial("  émil"), "É");
        // "ß" upper-cases to two letters: kept as it is.
        assert_eq!(initial("ßara"), "ß");
        // An emoji or a flag is skipped, never cut in half.
        assert_eq!(initial("🇳🇴 Nora"), "N");
        assert_eq!(initial("👩‍👧 Ella"), "E");
        assert_eq!(initial("2 phones"), "2");
        assert_eq!(initial("🦄"), "?");
        assert_eq!(initial(""), "?");
    }

    #[test]
    fn a_new_phone_gets_the_ads_list_only_while_it_is_off_for_every_phone() {
        assert_eq!(ads_default_override(Some((3, false))), Some(3));
        assert_eq!(ads_default_override(Some((3, true))), None);
        assert_eq!(ads_default_override(None), None);
    }
}
