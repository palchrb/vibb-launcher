//! What the server keeps about a phone, and for how long (cleanup round 2026-10-06). Principle:
//! collect only what's needed to manage the phone, delete on a schedule, never store
//! notification or message content.

use std::time::Duration;

use sqlx::SqlitePool;

use crate::AppState;

/// While a phone's blocked-domain log is on (it is off by default, `device_policy.dns_log_enabled`),
/// its entries are kept this many days.
pub const DNS_LOG_RETENTION_DAYS: i64 = 7;
/// What a parent can choose for a phone's location history (`device_policy.location_retention_days`).
pub const LOCATION_RETENTION_DAYS: [i64; 4] = [1, 7, 14, 30];
pub const DEFAULT_LOCATION_RETENTION_DAYS: i64 = 7;
/// Status reports (security review P2): every page and check reads a phone's newest report, so
/// the rest go after this many hours. Kept besides: each phone's newest report from before the
/// window - its newest at all while it is silent, and for a phone back after days off the report
/// from before its shutdown, which its power report's "last report" reads however many reports
/// came first (QA L2) - and the newest that reported call enforcement. Two days: the storage
/// budget ([STATUS_ROWS_A_DAY], [replace_over_budget]) counts a rolling 24 hours of them, and a
/// day's slack.
pub const STATUS_HISTORY_HOURS: i64 = 48;
/// Launcher crash reports, counted from when the phone last reported that crash.
pub const CRASH_REPORT_DAYS: i64 = 30;
/// The security log (`security_events`, design 22 QA c): sign-ins, refused requests, enrollments,
/// the parents' changes.
pub const SECURITY_EVENT_DAYS: i64 = 180;
/// The lines a phone's reports write about what the kid's phone did (`security::PhoneLine`,
/// security review P7): kept as long as the phone's own warnings run (an unseen boot's 30 days,
/// `boot_witness::WARN_MS`), never the sign-ins' 180. Its parent-PIN lines go with the PIN events
/// they describe; a Storytel login sent to a phone is about the parent's credential and keeps 180.
pub const PHONE_LOG_DAYS: i64 = 30;
/// A wrong sign-in's typed username is cleared after this (security review P7: a password typed
/// into the name field); the line, its time and address stay.
pub const SIGN_IN_NAME_HOURS: i64 = 24;
/// An extra-time grant (`time_lifts`) goes this many days after it ended, with the inbox's
/// events (security review P6) - well past the summary's 7-day Activity, which lists them.
pub const LIFT_DAYS: i64 = crate::parent_events::EVENT_DAYS;
/// A download's progress (`device_install_progress`) is shown this long after the phone's last
/// word (`devices::view_device`), then pruned (security review P6).
pub const INSTALL_PROGRESS_MINUTES: i64 = 10;
/// A failed install's row (with its reason, upstream review 2026-11-20) is shown and kept this long instead: the
/// parent learns of it later than of a running download.
pub const INSTALL_FAILED_HOURS: i64 = 24;
/// Web Push deliveries (design 35 §2.4).
pub const PUSH_DAYS: i64 = 30;
/// A subscription a push service ended (`gone`, 404/410 or another server key) stays this long - shown on Devices
/// and Getting Notifications until its device sends a new one or the parent removes it -: as long as the security log
/// keeps the `push_subscription_gone` line about it (Push never lost silently, 2026-11-04; 30 days before). A
/// parent's Remove/Turn Off note (`push_removed`) is kept for good.
pub const PUSH_GONE_DAYS: i64 = SECURITY_EVENT_DAYS;
/// The phones' commands (`device_commands`, design 48 §1.6), by when they were asked - except one
/// that may still reach its phone.
pub const COMMAND_DAYS: i64 = 30;
/// The phones whose location is Off: none of their fixes or shutdown positions is kept.
const LOCATION_OFF: &str = "SELECT device_id FROM device_policy WHERE location_mode = 'off'";
/// How often [run_pruning] runs (and once at startup).
const PRUNE_INTERVAL: Duration = Duration::from_secs(60 * 60);

/// A phone's storage budget (security review L4): what one token can add in a rolling day, so a
/// leaked token or a rooted phone can't fill the disk at the device API's rate limit. Far above
/// what a phone sends: reports (every 10 minutes at the shortest location interval, 144 a day,
/// plus every nudge, zone crossing and request - QA L-c), fixes, the blocked-domain log's
/// 10-minute dedup per domain.
pub const STATUS_ROWS_A_DAY: i64 = 500;
/// Distinct crash hashes kept per phone; past it the oldest reported goes.
pub const CRASH_HASHES: i64 = 50;

/// The append-only tables with a daily budget per phone: past it, a phone's new rows are not
/// stored that day (logged).
#[derive(Clone, Copy, Debug)]
pub enum Budget {
    Locations,
    DnsEvents,
    PinEvents,
}

impl Budget {
    fn rows_a_day(self) -> i64 {
        match self {
            Budget::Locations => 3_000,
            Budget::DnsEvents => 10_000,
            Budget::PinEvents => 500,
        }
    }

    fn count_sql(self) -> &'static str {
        match self {
            Budget::Locations => {
                "SELECT COUNT(*) FROM device_locations \
                 WHERE device_id = ? AND received_at > datetime('now', '-1 day')"
            }
            Budget::DnsEvents => {
                "SELECT COUNT(*) FROM device_dns_events \
                 WHERE device_id = ? AND received_at > datetime('now', '-1 day')"
            }
            Budget::PinEvents => {
                "SELECT COUNT(*) FROM device_pin_events \
                 WHERE device_id = ? AND received_at > datetime('now', '-1 day')"
            }
        }
    }

    /// How many rows `device_id` may still add today; past the budget, logged. A count that can't
    /// be read is logged and drops nothing (QA nit: a passing database error never costs a
    /// phone its fixes).
    pub async fn left_today(self, conn: &mut sqlx::SqliteConnection, device_id: i64) -> usize {
        let today: i64 = match sqlx::query_scalar(self.count_sql())
            .bind(device_id)
            .fetch_one(&mut *conn)
            .await
        {
            Ok(today) => today,
            Err(err) => {
                tracing::error!(device_id, table = ?self, %err, "can't count a phone's rows today");
                return usize::MAX;
            }
        };
        let left = (self.rows_a_day() - today).max(0);
        if left == 0 {
            tracing::warn!(device_id, table = ?self, "a phone's daily storage budget is spent");
        }
        usize::try_from(left).unwrap_or(0)
    }
}

/// Past [STATUS_ROWS_A_DAY] reports in a rolling day, a new report replaces the one before it
/// (`previous_id`, just read) instead of adding to the history - so the newest report is always
/// the latest and a phone's day holds at most the budget plus one. Called after the new report is
/// inserted, so `previous_id` is never the phone's newest. A failure is logged: the row stays.
pub async fn replace_over_budget(db: &SqlitePool, device_id: i64, previous_id: i64) {
    let result = sqlx::query(
        "DELETE FROM device_status WHERE id = ?1 AND device_id = ?2 \
           AND reported_at > datetime('now', '-1 day') \
           AND (SELECT COUNT(*) FROM device_status \
                WHERE device_id = ?2 AND reported_at > datetime('now', '-1 day')) > ?3",
    )
    .bind(previous_id)
    .bind(device_id)
    .bind(STATUS_ROWS_A_DAY)
    .execute(db)
    .await;
    if let Err(err) = result {
        tracing::error!(device_id, %err, "can't keep a phone's status history within its budget");
    }
}

/// Rows [prune] deleted, per table.
#[derive(Debug, Default, PartialEq, Eq)]
pub struct Pruned {
    pub dns_events: u64,
    pub locations: u64,
    pub status_reports: u64,
    pub crashes: u64,
    pub security_events: u64,
    pub pin_events: u64,
    pub parent_events: u64,
    /// Push deliveries and turned-off subscriptions (design 35 §2.4).
    pub push_rows: u64,
    /// The phones' commands (design 48 §1.6).
    pub commands: u64,
    /// Ended extra-time grants, expired IP bans and stale download progress (security review P6).
    pub lifts: u64,
    pub bans: u64,
    pub install_progress: u64,
    /// The weather's cells nobody asked for (design 75 §3.1).
    pub weather: u64,
    /// The held and blocked senders a phone posted (design 77 D16), a blocked one `sms::HELD_KEEP_DAYS` after its `at`, any other row `sms::HELD_DECIDED_KEEP_DAYS` (its 24-hour window is long over).
    pub sms_held: u64,
    /// The kid's requests for a new contact (design 77 §14), 30 days after the server got them.
    pub contact_requests: u64,
    /// The pictures of the kid's requests no longer live (Calls & Contacts tidied (6)), forgotten on the row.
    pub contact_request_photos: u64,
    /// The unanswered questions about an MMS address (design 83 §4), `mmsc_hosts::OPEN_DAYS` after a report last
    /// named them.
    pub mmsc_hosts: u64,
    /// The heartbeat's kept bodies past `status_heartbeat::MAX_AGE_HOURS` (design 95 §3.5, code QA L2).
    pub report_bases: u64,
    /// App push (design 108 §3.6): expired queue rows, an unseen phone's registrations (tombstoned) and the
    /// tombstones past 30 days (`unified_push::store::prune`).
    pub app_push: u64,
    /// Design 116: an integration's rows with neither a success nor a failure in 30 days.
    pub integration_health: u64,
    /// Design 161 §6: the phones' counted days of screen time before the Monday 12 weeks before the current week's.
    pub screen_time_days: u64,
    /// Design 162 D13: the parents' one-off notes and the kid's ticks before UTC's date - 3 days.
    pub parent_notes: u64,
    /// Design 167 D16: Følg's sessions, with the phone's location history and at Off's erase.
    pub location_follows: u64,
    /// The tables whose statement failed in this pass (logged; security review L9): every other
    /// table was pruned all the same.
    pub failed: Vec<&'static str>,
}

/// One statement's rows, or 0 with the table noted in `failed` and the error logged - a busy or
/// broken table never keeps the pass from the others (security review L9).
fn rows(
    failed: &mut Vec<&'static str>,
    table: &'static str,
    done: Result<sqlx::sqlite::SqliteQueryResult, sqlx::Error>,
) -> u64 {
    match done {
        Ok(done) => done.rows_affected(),
        Err(err) => {
            tracing::error!(table, %err, "pruning a table failed; the pass goes on");
            if !failed.contains(&table) {
                failed.push(table);
            }
            0
        }
    }
}

/// One pruning pass:
/// - blocked domains older than [DNS_LOG_RETENTION_DAYS], and every entry of a phone whose log
///   is off (the server drops those at the door too);
/// - locations older than the phone's `location_retention_days` (by the server's receive time, or
///   the phone's last re-send of it as still current, `resent_at`), except each phone's newest fix:
///   its last known position, which Locate shows with its age (the owner's decision on M1 of round
///   S3); and every fix of a phone whose location is Off, the newest too (security review P1; the
///   location policy's Off save runs the pass at once);
/// - status reports older than [STATUS_HISTORY_HOURS], except each phone's newest one of them;
/// - crash reports not reported again for [CRASH_REPORT_DAYS];
/// - security log entries older than [SECURITY_EVENT_DAYS], a phone's own lines after their
///   `security::PhoneLine::keep_days`, and a wrong sign-in's typed username after
///   [SIGN_IN_NAME_HOURS];
/// - the phones' parent-PIN events after `parent_pin::PIN_EVENT_DAYS` (by when they arrived);
/// - a zone's arrivals and departures with the phone's location history (`location_retention_days`,
///   by when they were stored; design 64 decision 6), and a roaming notice, which names the country (design 97 §6);
/// - the parent's events after `parent_events::EVENT_DAYS`, push deliveries after [PUSH_DAYS] (design 35 §2.4),
///   subscriptions a push service ended after [PUSH_GONE_DAYS] (a parent's Remove notes stay);
/// - commands asked more than [COMMAND_DAYS] ago, except one the phone may still get: never
///   delivered nor cancelled, and not an expiring kind (`models::EXPIRING_COMMANDS` - those are
///   past their hour) - a lost phone that comes back weeks later must still be wiped or locked
///   (the policy's pop, `device_api::build_policy`). A delivered one is long past its re-delivery
///   window; an acknowledged or cancelled one is done (design 48 §1.6);
/// - extra-time grants [LIFT_DAYS] after they ended (and the answers to requests for more time, design 100), IP
///   bans once they expired, a download's progress after [INSTALL_PROGRESS_MINUTES] (a failed install's after [INSTALL_FAILED_HOURS]; nothing reads them later; security review P6);
/// - a weather cell no phone asked for in `weather_cache::CELL_HOURS` (or the longest `location_retention_days` of any
///   phone, when that is shorter: code QA L3; design 75 §3.1; by age only - Location Off's erase is
///   `update_location_policy`'s);
/// - a blocked sender `sms::HELD_KEEP_DAYS` after the phone received it, any other held row `sms::HELD_DECIDED_KEEP_DAYS` (design 77 §7; the card lists only what waits);
/// - an unanswered question about an MMS address `mmsc_hosts::OPEN_DAYS` after a report last named it (design 83 §4;
///   an answered one stays: it is the parent's setting);
/// - a heartbeat's kept body past `status_heartbeat::MAX_AGE_HOURS`, never expanded again (design 95 §3.5);
/// - an integration's health row with neither a success nor a failure in 30 days (design 116 §2.1);
/// - a phone's counted day of screen time before the Monday of the week `screen_time::KEEP_WEEKS` weeks before the
///   current one, in Phone Setup's zone (design 161 §6);
/// - a Følg session once its end by time is older than the phone's location history, and at once under Off (design
///   167 D16).
///
/// Each statement runs on its own: one that fails is logged and named in [Pruned::failed], and the
/// rest of the pass goes on (security review L9).
pub async fn prune(db: &SqlitePool) -> Pruned {
    let mut failed = Vec::new();
    let failed = &mut failed;
    let dns = rows(
        failed,
        "device_dns_events",
        sqlx::query(
            "DELETE FROM device_dns_events \
         WHERE received_at < datetime('now', '-' || ? || ' days') \
            OR device_id NOT IN (SELECT device_id FROM device_policy WHERE dns_log_enabled = 1)",
        )
        .bind(DNS_LOG_RETENTION_DAYS)
        .execute(db)
        .await,
    );
    // A fix dated in the future (stored before the intake refused them - QA of the security wave,
    // Low 3) would be "the newest" for its whole window, so it goes first.
    let future = rows(
        failed,
        "device_locations",
        sqlx::query(
            "DELETE FROM device_locations \
         WHERE captured_at > strftime('%Y-%m-%dT%H:%M:%fZ', 'now', '+5 minutes')",
        )
        .execute(db)
        .await,
    );
    let locations = future
        + rows(
            failed,
            "device_locations",
            sqlx::query(&format!(
                "DELETE FROM device_locations WHERE device_id IN ({LOCATION_OFF}) \
            OR (MAX(received_at, COALESCE(datetime(resent_at), received_at)) \
               < datetime('now', '-' || MAX(1, COALESCE( \
                 (SELECT p.location_retention_days FROM device_policy p \
                  WHERE p.device_id = device_locations.device_id), ?)) || ' days') \
           AND id NOT IN (SELECT id FROM (SELECT id, ROW_NUMBER() OVER ( \
                 PARTITION BY device_id ORDER BY captured_at DESC, id DESC) AS newest \
               FROM device_locations) WHERE newest = 1))",
            ))
            .bind(DEFAULT_LOCATION_RETENTION_DAYS)
            .execute(db)
            .await,
        );
    // Each phone's newest report is kept: the newest from before the window (every newer one is
    // inside it), so a phone that stopped reporting keeps its last word.
    let status_reports = rows(
        failed,
        "device_status",
        sqlx::query(
            "DELETE FROM device_status \
         WHERE reported_at < datetime('now', '-' || ?1 || ' hours') \
           AND id NOT IN (SELECT MAX(id) FROM device_status \
                          WHERE reported_at < datetime('now', '-' || ?1 || ' hours') \
                          GROUP BY device_id)",
        )
        .bind(STATUS_HISTORY_HOURS)
        .execute(db)
        .await,
    );
    let crashes = rows(
        failed,
        "device_crashes",
        sqlx::query(
            "DELETE FROM device_crashes WHERE reported_at < datetime('now', '-' || ? || ' days')",
        )
        .bind(CRASH_REPORT_DAYS)
        .execute(db)
        .await,
    );
    let mut security = rows(
        failed,
        "security_events",
        sqlx::query(
            "DELETE FROM security_events WHERE created_at < datetime('now', '-' || ? || ' days')",
        )
        .bind(SECURITY_EVENT_DAYS)
        .execute(db)
        .await,
    );
    // A phone's own lines go with what they describe (security review P7): one statement per
    // window shorter than the log's.
    let mut windows: Vec<i64> = crate::security::PhoneLine::ALL
        .iter()
        .map(|kind| kind.keep_days())
        .filter(|days| *days < SECURITY_EVENT_DAYS)
        .collect();
    windows.sort_unstable();
    windows.dedup();
    for days in windows {
        let kinds: Vec<&str> = crate::security::PhoneLine::ALL
            .iter()
            .filter(|kind| kind.keep_days() == days)
            .map(|kind| kind.wire())
            .collect();
        let sql = format!(
            "DELETE FROM security_events WHERE created_at < datetime('now', '-' || ? || ' days') \
               AND event_type IN ({})",
            vec!["?"; kinds.len()].join(", ")
        );
        let query = kinds
            .iter()
            .fold(sqlx::query(&sql).bind(days), |query, kind| {
                query.bind(*kind)
            });
        security += rows(failed, "security_events", query.execute(db).await);
    }
    // A signed-out passkey options call counts for the ban's window only (design 74 D1.4).
    security += rows(
        failed,
        "security_events",
        sqlx::query(
            "DELETE FROM security_events WHERE event_type = 'passkey_started' \
               AND created_at < datetime('now', '-1 day')",
        )
        .execute(db)
        .await,
    );
    rows(
        failed,
        "security_events",
        sqlx::query(
            "UPDATE security_events SET username = NULL WHERE event_type = 'login_failed' \
               AND username IS NOT NULL AND created_at < datetime('now', '-' || ? || ' hours')",
        )
        .bind(SIGN_IN_NAME_HOURS)
        .execute(db)
        .await,
    );
    let pins = rows(failed, "device_pin_events", sqlx::query(
        "DELETE FROM device_pin_events WHERE received_at < datetime('now', '-' || ? || ' days')",
    )
    .bind(crate::parent_pin::PIN_EVENT_DAYS)
    .execute(db)
    .await);
    // A zone's arrivals and departures are location records (design 64 decision 6): they go
    // with the phone's location history, not after the inbox's 90 days - and so does a roaming
    // notice, which names the country (design 97 §6, Q97-M5).
    let zone_rows = rows(
        failed,
        "parent_events",
        sqlx::query(
            "DELETE FROM parent_events WHERE kind IN (?, ?, ?) \
           AND created_at < datetime('now', '-' || MAX(1, COALESCE( \
                 (SELECT p.location_retention_days FROM device_policy p \
                  WHERE p.device_id = parent_events.device_id), ?)) || ' days')",
        )
        .bind(crate::parent_events::Kind::ZoneArrived.wire())
        .bind(crate::parent_events::Kind::ZoneLeft.wire())
        .bind(crate::parent_events::Kind::RoamingStarted.wire())
        .bind(DEFAULT_LOCATION_RETENTION_DAYS)
        .execute(db)
        .await,
    );
    // The shutdown's last position (2026-10-25) in a `phone_off`'s parameters goes with the
    // location history too, and at once while the phone's location is Off; the event itself
    // stays its 90 days with its other parameters - its words (design 70 §4) - and only
    // `location` is removed. The detail of a row from before design 70 said the position: gone
    // with it.
    rows(
        failed,
        "parent_events",
        sqlx::query(&format!(
            "UPDATE parent_events SET params = json_remove(params, '$.location'), detail = NULL \
           WHERE kind = ? AND json_type(params, '$.location') IS NOT NULL \
           AND (device_id IN ({LOCATION_OFF}) \
                OR created_at < datetime('now', '-' || MAX(1, COALESCE( \
                 (SELECT p.location_retention_days FROM device_policy p \
                  WHERE p.device_id = parent_events.device_id), ?)) || ' days'))",
        ))
        .bind(crate::parent_events::Kind::PhoneOff.wire())
        .bind(DEFAULT_LOCATION_RETENTION_DAYS)
        .execute(db)
        .await,
    );
    let inbox = zone_rows
        + rows(
            failed,
            "parent_events",
            sqlx::query(
                "DELETE FROM parent_events WHERE created_at < datetime('now', '-' || ? || ' days')",
            )
            .bind(crate::parent_events::EVENT_DAYS)
            .execute(db)
            .await,
        );
    let deliveries = rows(
        failed,
        "push_deliveries",
        sqlx::query(
            "DELETE FROM push_deliveries WHERE created_at < datetime('now', '-' || ? || ' days')",
        )
        .bind(PUSH_DAYS)
        .execute(db)
        .await,
    );
    let gone = rows(failed, "push_subscriptions", sqlx::query(
        "DELETE FROM push_subscriptions \
         WHERE state = 'gone' AND COALESCE(gone_at, created_at) < datetime('now', '-' || ? || ' days')",
    )
    .bind(PUSH_GONE_DAYS)
    .execute(db)
    .await);
    // `push_removed` is never pruned (review M-1): a parent's Remove or Turn Off holds until a tap turns that
    // browser on again - an expiry would bring it back silently. Its rows come only from those taps.
    let expiring = crate::models::EXPIRING_COMMANDS;
    let sql = format!(
        "DELETE FROM device_commands WHERE requested_at < datetime('now', '-' || ? || ' days') \
           AND (acknowledged_at IS NOT NULL OR cancelled_at IS NOT NULL \
                OR delivered_at IS NOT NULL OR command IN ({}))",
        vec!["?"; expiring.len()].join(", ")
    );
    let commands = sqlx::query(&sql);
    let commands = rows(
        failed,
        "device_commands",
        expiring
            .iter()
            .fold(commands.bind(COMMAND_DAYS), |query, kind| query.bind(*kind))
            .execute(db)
            .await,
    );
    let lifts = rows(
        failed,
        "time_lifts",
        sqlx::query(
            "DELETE FROM time_lifts WHERE expires_at < datetime('now', '-' || ? || ' days')",
        )
        .bind(LIFT_DAYS)
        .execute(db)
        .await,
    ) + rows(
        failed,
        "login_grants",
        // Design 156 §6: the login mode's grants go with the lifts.
        sqlx::query(
            "DELETE FROM login_grants WHERE until_at < datetime('now', '-' || ? || ' days')",
        )
        .bind(LIFT_DAYS)
        .execute(db)
        .await,
    ) + rows(
        failed,
        "time_lock_now",
        // Design 93 §3: a rule turned on now goes with the lifts.
        sqlx::query(
            "DELETE FROM time_lock_now WHERE ends_at < datetime('now', '-' || ? || ' days')",
        )
        .bind(LIFT_DAYS)
        .execute(db)
        .await,
    ) + rows(
        failed,
        "time_request_answers",
        // Design 100 §14.4: an answer to a request for more time goes with the lifts and the events.
        sqlx::query(
            "DELETE FROM time_request_answers \
             WHERE answered_at < datetime('now', '-' || ? || ' days')",
        )
        .bind(LIFT_DAYS)
        .execute(db)
        .await,
    );
    let bans = rows(
        failed,
        "banned_ips",
        sqlx::query("DELETE FROM banned_ips WHERE banned_until <= datetime('now')")
            .execute(db)
            .await,
    );
    // Design 129 §5.2: the addresses a phone's bearer came from, for 30 days; expired key challenges.
    let _addresses = rows(
        failed,
        "device_addresses",
        sqlx::query(
            "DELETE FROM device_addresses WHERE last_seen < datetime('now', '-' || ? || ' days')",
        )
        .bind(crate::device_key::ADDRESS_DAYS)
        .execute(db)
        .await,
    );
    let _challenges = rows(
        failed,
        "device_key_challenges",
        sqlx::query("DELETE FROM device_key_challenges WHERE expires_at <= datetime('now')")
            .execute(db)
            .await,
    );
    // Design 129b D4: a waiting attempt whose code is no longer the phone's live code is dead (a used one is kept for a
    // lost answer until its `keep_until`).
    let _attempts = rows(
        failed,
        "enroll_key_attempts",
        sqlx::query(crate::enrol_key::SWEEP_SQL).execute(db).await,
    );
    let install_progress = rows(
        failed,
        "device_install_progress",
        sqlx::query(
            "DELETE FROM device_install_progress \
             WHERE (failed = 0 AND updated_at <= datetime('now', '-' || ? || ' minutes')) \
             OR updated_at <= datetime('now', '-' || ? || ' hours')",
        )
        .bind(INSTALL_PROGRESS_MINUTES)
        .bind(INSTALL_FAILED_HOURS)
        .execute(db)
        .await,
    );
    let weather = rows(
        failed,
        "weather_cells",
        sqlx::query(
            "DELETE FROM weather_cells WHERE datetime(asked_at) < datetime('now', '-' || \
             MIN(?1, 24 * MAX(1, COALESCE((SELECT MAX(location_retention_days) FROM device_policy), ?2))) \
             || ' hours')",
        )
        .bind(crate::weather_cache::CELL_HOURS)
        .bind(DEFAULT_LOCATION_RETENTION_DAYS)
        .execute(db)
        .await,
    );
    let sms_held = rows(
        failed,
        "device_sms_held",
        sqlx::query("DELETE FROM device_sms_held WHERE at < ? OR (at < ? AND state != 'blocked')")
            .bind(
                chrono::Utc::now().timestamp_millis()
                    - crate::sms::HELD_KEEP_DAYS * 24 * 60 * 60 * 1000,
            )
            .bind(
                chrono::Utc::now().timestamp_millis()
                    - crate::sms::HELD_DECIDED_KEEP_DAYS * 24 * 60 * 60 * 1000,
            )
            .execute(db)
            .await,
    );
    // Design 77 §14: the kid's requests for a new contact, 30 days after the server got them.
    let contact_requests = rows(
        failed,
        "device_contact_requests",
        sqlx::query("DELETE FROM device_contact_requests WHERE received_at < ?")
            .bind(
                chrono::Utc::now().timestamp_millis()
                    - crate::handlers::contact_requests::KEEP_DAYS * 24 * 60 * 60 * 1000,
            )
            .execute(db)
            .await,
    );
    // Calls & Contacts tidied (6): a request no longer live (lapsed 7 days after the ask, or decided by a path that
    // didn't clear it) forgets its picture; `run_pruning` then deletes the files nobody names.
    let contact_request_photos = rows(
        failed,
        "device_contact_requests",
        sqlx::query(
            "UPDATE device_contact_requests SET photo_hash = NULL, photo_original_hash = NULL, photo_view = NULL \
             WHERE photo_hash IS NOT NULL AND (state <> 'open' OR asked_at <= ?)",
        )
        .bind(crate::handlers::contact_requests::live_since(
            chrono::Utc::now(),
        ))
        .execute(db)
        .await,
    );
    // Design 83 §4: a question nobody answered, 30 days after the phone last reported its picture.
    let mmsc_hosts = rows(
        failed,
        "device_mmsc_hosts",
        sqlx::query("DELETE FROM device_mmsc_hosts WHERE state = 'open' AND reported_at < ?")
            .bind(
                chrono::Utc::now().timestamp_millis()
                    - crate::mmsc_hosts::OPEN_DAYS * 24 * 60 * 60 * 1000,
            )
            .execute(db)
            .await,
    );
    // Design 95 §3.5: a kept body no heartbeat can use any more.
    let report_bases = rows(
        failed,
        "device_report_base",
        crate::status_heartbeat::prune(db).await,
    );
    // Design 108: app push's expired queue rows, a phone unseen 30 days, old tombstones.
    let app_push =
        match crate::unified_push::store::prune(db, chrono::Utc::now().timestamp_millis()).await {
            Ok(rows) => rows,
            Err(err) => {
                tracing::error!(%err, "couldn't prune app push's rows");
                failed.push("up_messages");
                0
            }
        };
    // Design 116 §2.1: an integration's health rows nobody wrote to in 30 days.
    let integration_health = rows(
        failed,
        "integration_health",
        crate::integration_health::prune(db).await,
    );
    // Design 161 §6: the screen time history's 12 whole weeks.
    let screen_time_days = rows(
        failed,
        "screen_time_days",
        crate::screen_time::prune(db).await,
    );
    // Design 162 D13: the notes' one-offs and ticks, about two days past their day.
    let parent_notes = rows(failed, "parent_notes", crate::parent_notes::prune(db).await);
    // Design 167 D16: Følg's sessions (who followed, when, how long) go with the phone's location history, and at
    // once while its location is Off.
    let location_follows = rows(
        failed,
        "location_follows",
        sqlx::query(&format!(
            "DELETE FROM location_follows WHERE device_id IN ({LOCATION_OFF}) \
             OR until_at < strftime('%Y-%m-%dT%H:%M:%fZ', 'now', '-' || MAX(1, COALESCE( \
                 (SELECT p.location_retention_days FROM device_policy p \
                  WHERE p.device_id = location_follows.device_id), ?)) || ' days')",
        ))
        .bind(DEFAULT_LOCATION_RETENTION_DAYS)
        .execute(db)
        .await,
    );
    // (No local is named `*_events`: `admin::every_written_event_has_a_label` reads the table names
    // next to such a `let` as event ids.)
    Pruned {
        dns_events: dns,
        locations,
        status_reports,
        crashes,
        security_events: security,
        pin_events: pins,
        parent_events: inbox,
        push_rows: deliveries + gone,
        commands,
        lifts,
        bans,
        install_progress,
        weather,
        sms_held,
        contact_requests,
        contact_request_photos,
        mmsc_hosts,
        report_bases,
        app_push,
        integration_health,
        screen_time_days,
        parent_notes,
        location_follows,
        failed: std::mem::take(failed),
    }
}

/// Background task (spawned from `main` only): [prune] at startup and every hour.
pub async fn run_pruning(state: AppState) {
    let mut interval = tokio::time::interval(PRUNE_INTERVAL);
    loop {
        interval.tick().await;
        let pruned = prune(&state.db).await;
        // The integrations' own (design 125 A5: the Apple cache's rows unused two years).
        state
            .integrations
            .prune(&state, crate::integrations::Prune::Sweep)
            .await;
        // Design 87: every app logo no phone names, and a crash's stray temp file.
        crate::app_logos::prune_all(&state).await;
        // A request's picture forgotten (or its row deleted): the files nobody names.
        if pruned.contact_request_photos > 0 || pruned.contact_requests > 0 {
            crate::photos::prune(&state).await;
        }
        if pruned != Pruned::default() {
            tracing::info!(?pruned, "Pruned old data");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Design 108: the hourly pass deletes expired queue rows (a live one stays), the registrations of a phone unseen
    /// for 30 days (their secrets tombstoned) and tombstones past 30 days.
    #[tokio::test]
    async fn up_expired_and_unseen() {
        let dir = tempfile::tempdir().unwrap();
        let db =
            crate::connect_db(&format!("sqlite://{}", dir.path().join("t.db").display())).await;
        let mut ids = Vec::new();
        for (name, seen) in [("Emma", "-31 days"), ("Jack", "-1 days")] {
            let id: i64 = sqlx::query_scalar(
                "INSERT INTO devices (name, last_seen_at) VALUES (?, datetime('now', ?)) RETURNING id",
            )
            .bind(name)
            .bind(seen)
            .fetch_one(&db)
            .await
            .unwrap();
            sqlx::query(
                "INSERT INTO up_registrations (device_id, reg, secret_hash, package) \
                 VALUES (?, ?, ?, 'a.b')",
            )
            .bind(id)
            .bind(format!("{id:032x}"))
            .bind(crate::unified_push::secret_hash(&format!(
                "FakeSecretForRetention{id:05}"
            )))
            .execute(&db)
            .await
            .unwrap();
            ids.push(id);
        }
        let jack_reg: i64 =
            sqlx::query_scalar("SELECT id FROM up_registrations WHERE device_id = ?")
                .bind(ids[1])
                .fetch_one(&db)
                .await
                .unwrap();
        let now = chrono::Utc::now().timestamp_millis();
        for (key, expires) in [("expired", now - 1), ("live", now + 60_000)] {
            sqlx::query(
                "INSERT INTO up_messages (key, registration_id, device_id, body, urgency, \
                 created_at_ms, expires_at_ms) VALUES (?, ?, ?, x'00', 'normal', ?, ?)",
            )
            .bind(key)
            .bind(jack_reg)
            .bind(ids[1])
            .bind(now - 1000)
            .bind(expires)
            .execute(&db)
            .await
            .unwrap();
        }
        sqlx::query("INSERT INTO up_gone (secret_hash, gone_at) VALUES (x'01', datetime('now', '-31 days'))")
            .execute(&db)
            .await
            .unwrap();
        let pruned = prune(&db).await;
        assert!(pruned.failed.is_empty(), "{:?}", pruned.failed);
        let keys: Vec<String> = sqlx::query_scalar("SELECT key FROM up_messages")
            .fetch_all(&db)
            .await
            .unwrap();
        assert_eq!(keys, ["live"]);
        let devices: Vec<i64> = sqlx::query_scalar("SELECT device_id FROM up_registrations")
            .fetch_all(&db)
            .await
            .unwrap();
        assert_eq!(devices, [ids[1]], "Emma's unseen 31 days");
        let tombstones: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM up_gone")
            .fetch_one(&db)
            .await
            .unwrap();
        assert_eq!(tombstones, 1, "Emma's new one; the old one pruned");
        assert_eq!(pruned.app_push, 3);
    }
}
