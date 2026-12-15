//! Design 161 §8: the Monday screen time report. For every enrolled phone, last week (Monday to Sunday, the phone's
//! dates) is raised as `screen_week` (`parent_events::Phone::screen_week`) once it has at least
//! `screen_time::MIN_COUNTED` counted days - on Monday as soon as Sunday's row is in, or at 12:00 without it (Phone
//! Setup's time); later in the week inbox only. The push: held to 08:00 before it, at once until 23:00, none after
//! ([push_for]). The event's dedup key, the week's Monday, makes a second tick, a restart or a Sunday arriving after
//! the noon raise raise nothing twice.

use chrono::{DateTime, Duration, NaiveTime, TimeZone, Timelike, Utc};

use crate::AppState;
use crate::display_time::Zone;
use crate::i18n::Lang;
use crate::parent_events::Push;
use crate::screen_time::{MIN_COUNTED, days_between, monday_of, week_summary};

/// The job's tick.
const TICK: std::time::Duration = std::time::Duration::from_secs(10 * 60);

/// The task (spawned from `main` only): a pass at start, then every [TICK] and when a phone's days come in.
pub async fn run(state: AppState) {
    loop {
        tick(&state, Utc::now()).await;
        tokio::select! {
            _ = state.screen_week.notified() => {}
            _ = tokio::time::sleep(TICK) => {}
        }
    }
}

/// What a raise does at `now` (Phone Setup's local time) for last week, `sunday_in` Sunday's row stored: `None` waits
/// (Monday before 12:00 without Sunday), else the push (§8's table).
pub fn push_for(zone: &Zone, now: DateTime<Utc>, sunday_in: bool) -> Option<Push> {
    let local = zone.local(now);
    let today = local.date_naive();
    if today != monday_of(today) {
        // A Monday missed (the server down): the inbox only, never a late push.
        return Some(Push::No);
    }
    let hour = local.hour();
    if hour < 12 && !sunday_in {
        return None;
    }
    Some(match hour {
        // 08:00 local; in a DST gap the first quarter hour after it that exists (never a night push).
        0..=7 => (0..=16)
            .find_map(|quarter| {
                let at = today.and_time(NaiveTime::from_hms_opt(8, 0, 0).expect("08:00"))
                    + Duration::minutes(15 * quarter);
                zone.tz().from_local_datetime(&at).earliest()
            })
            .map_or(Push::No, |at| Push::Held(at.with_timezone(&Utc))),
        8..=22 => Push::Now,
        _ => Push::No,
    })
}

/// One pass at `now`: every enrolled phone's last week, raised when due. A failure is logged per phone.
pub async fn tick(state: &AppState, now: DateTime<Utc>) {
    let zone = Zone::load(&state.db, Lang::default()).await;
    let monday = monday_of(zone.today(now)) - Duration::days(7);
    let sunday = monday + Duration::days(6);
    let phones: Vec<i64> = match sqlx::query_scalar(
        "SELECT id FROM devices WHERE enrolled_at IS NOT NULL ORDER BY id",
    )
    .fetch_all(&state.db)
    .await
    {
        Ok(phones) => phones,
        Err(err) => {
            tracing::error!(%err, "can't read the phones for the Monday report");
            return;
        }
    };
    for id in phones {
        let raised: Option<i64> = sqlx::query_scalar(
            "SELECT id FROM parent_events WHERE device_id = ? AND kind = 'screen_week' AND dedup_key = ?",
        )
        .bind(id)
        .bind(monday.format("%Y-%m-%d").to_string())
        .fetch_optional(&state.db)
        .await
        .unwrap_or(None);
        if raised.is_some() {
            continue;
        }
        let (week, previous) = match (
            days_between(&state.db, id, monday, sunday).await,
            days_between(
                &state.db,
                id,
                monday - Duration::days(7),
                monday - Duration::days(1),
            )
            .await,
        ) {
            (Ok(week), Ok(previous)) => (week, previous),
            (Err(err), _) | (_, Err(err)) => {
                tracing::error!(device_id = id, %err, "can't read the phone's screen time week");
                continue;
            }
        };
        if week.len() < MIN_COUNTED {
            continue;
        }
        let Some(push) = push_for(&zone, now, week.iter().any(|d| d.day == sunday)) else {
            continue;
        };
        let Some(mut phone) = crate::parent_events::Phone::load(&state.db, id).await else {
            continue;
        };
        phone.now = now;
        let summary = week_summary(
            &week.iter().map(|d| d.total_s).collect::<Vec<_>>(),
            &previous.iter().map(|d| d.total_s).collect::<Vec<_>>(),
        );
        crate::parent_events::raise_logged(state, &phone.screen_week(monday, &summary, push)).await;
    }
}
