//! Design 161 (`docs/design/161-screen-time-history.md`): screen time history - each local day's unlocked screen-on
//! time the phone counted from Android's usage events, total, per app (its 20 longest) and per app group, kept
//! [KEEP_WEEKS] weeks (`screen_time_days`, migration 0194), with today so far on the newest status row
//! (`device_status.screen_today_json`, the heartbeat field `screen_today`). The contract is
//! `contracts/core/screen_time.json`.
//!
//! - [check] reads one posted day: refused only for its own fields ([Reason]) - a date outside
//!   `[today - PAST_DAYS, today + FUTURE_DAYS]` in Phone Setup's zone, a total outside `0..=TOTAL_S_MAX`, the apps'
//!   seconds above the total; a bad entry is folded into `other_s`, never the day refused (§5).
//! - [intake] stores the days a `POST /api/devices/screen-time` carries and answers each (`handlers::screen_time`).
//! - [sanitize_today] is the report's `screen_today` through the same checks (one that fails is dropped).
//! - [week_summary] is D16's week (the contract's `weeks` vectors); [card] the summary's Skjermtid card (§7.1).

use std::collections::{BTreeMap, HashMap, HashSet};

use chrono::{Datelike, Duration, NaiveDate, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sqlx::SqlitePool;

use crate::display_time::Zone;
use crate::i18n::{Lang, t, t_params};

/// At most this many days in one post (D12).
pub const MAX_DAYS: usize = 8;
/// The post's body cap (§5: eight worst-case days of about 11.5 KB fit with room); a 413 above.
pub const BODY_LIMIT: usize = 96 * 1024;
/// A day spans at most 39 hours (D5).
pub const TOTAL_S_MAX: i64 = 39 * 3600;
/// A day's top apps (D14).
pub const APPS_MAX: usize = 20;
/// An app's least time in the list (D14).
pub const APP_MIN_S: i64 = 60;
/// A label's longest, in characters.
pub const LABEL_CHARS: usize = 60;
/// A posted day at most this many days before the server's today (Phone Setup's zone).
pub const PAST_DAYS: i64 = 13;
/// ... and at most this many after it (a phone's date is at most a zone apart).
pub const FUTURE_DAYS: i64 = 1;
/// Retention: the days of this many whole weeks before the current one are kept (§6).
pub const KEEP_WEEKS: i64 = 12;
/// D16: a week's change is shown only when both weeks have at least this many counted days; the Monday report needs
/// as many (D19).
pub const MIN_COUNTED: usize = 3;
/// D3's keys for Vibb One's own screens, each worded by the reader (`device.screen_week.vibb.*`).
pub const VIBB_SCREENS: [&str; 4] = ["vibb:home", "vibb:messages", "vibb:phone", "vibb:calendar"];

/// Why a day was refused (the answer's `reason`).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Reason {
    TooOld,
    Future,
    Invalid,
}

impl Reason {
    pub fn wire(self) -> &'static str {
        match self {
            Reason::TooOld => "too_old",
            Reason::Future => "future",
            Reason::Invalid => "invalid",
        }
    }
}

/// One app of a day: its package or D3 key, the phone's label (none for a key) and its seconds.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct App {
    pub pkg: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub label: Option<String>,
    pub s: i64,
}

/// One group of a day: its id, its seconds, and (stored) its name at intake.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Group {
    pub id: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    pub s: i64,
}

/// A day as checked and folded.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Day {
    pub day: NaiveDate,
    pub total_s: i64,
    pub groups: Vec<Group>,
    pub apps: Vec<App>,
    pub other_s: i64,
}

impl Day {
    /// The wire form (`ScreenDay`), names left out.
    pub fn json(&self) -> Value {
        json!({
            "day": self.day.format("%Y-%m-%d").to_string(),
            "total_s": self.total_s,
            "groups": self.groups.iter().map(|g| json!({"id": g.id, "s": g.s})).collect::<Vec<_>>(),
            "apps": self.apps,
            "other_s": self.other_s,
        })
    }
}

/// An Android package name ([crate::handlers::device_api::is_package_name]) or one of [VIBB_SCREENS].
fn app_key_ok(pkg: &str) -> bool {
    VIBB_SCREENS.contains(&pkg)
        || (!pkg.starts_with("vibb:") && crate::handlers::device_api::is_package_name(pkg))
}

/// A label without control and format characters (Unicode Cc, Cf: the bidi marks among them), cut to [LABEL_CHARS];
/// `None` when nothing is left.
pub fn clean_label(raw: &str) -> Option<String> {
    let kept: String = raw
        .chars()
        .filter(|c| !c.is_control() && !crate::security::is_format_char(*c))
        .collect();
    let cut = crate::audit::clip(kept.trim(), LABEL_CHARS)
        .trim()
        .to_string();
    (!cut.is_empty()).then_some(cut)
}

/// §5's checks for one posted day, `today` the server's date in Phone Setup's zone, `phone_groups` the ids of this
/// phone's groups now. A refusal is for the day's own fields only; every bad entry is folded into `other_s`.
pub fn check(value: &Value, today: NaiveDate, phone_groups: &[i64]) -> Result<Day, Reason> {
    let day = value
        .get("day")
        .and_then(Value::as_str)
        .filter(|d| d.len() == 10)
        .and_then(|d| NaiveDate::parse_from_str(d, "%Y-%m-%d").ok())
        .ok_or(Reason::Invalid)?;
    if day < today - Duration::days(PAST_DAYS) {
        return Err(Reason::TooOld);
    }
    if day > today + Duration::days(FUTURE_DAYS) {
        return Err(Reason::Future);
    }
    let total_s = value
        .get("total_s")
        .and_then(Value::as_i64)
        .filter(|s| (0..=TOTAL_S_MAX).contains(s))
        .ok_or(Reason::Invalid)?;
    let entries: &[Value] = value
        .get("apps")
        .and_then(Value::as_array)
        .map_or(&[], Vec::as_slice);
    let mut apps: Vec<App> = Vec::new();
    let mut seen: HashSet<&str> = HashSet::new();
    for entry in entries {
        let Some(pkg) = entry.get("pkg").and_then(Value::as_str) else {
            continue;
        };
        let Some(s) = entry.get("s").and_then(Value::as_i64) else {
            continue;
        };
        // A repeated package is folded even when the first was (a duplicate never takes the slot).
        let first = seen.insert(pkg);
        if !first
            || !app_key_ok(pkg)
            || !(APP_MIN_S..=total_s).contains(&s)
            || apps.len() >= APPS_MAX
        {
            continue;
        }
        let label = if pkg.starts_with("vibb:") {
            None
        } else {
            entry
                .get("label")
                .and_then(Value::as_str)
                .and_then(clean_label)
        };
        apps.push(App {
            pkg: pkg.to_string(),
            label,
            s,
        });
    }
    let mut groups: Vec<Group> = Vec::new();
    for entry in value
        .get("groups")
        .and_then(Value::as_array)
        .map_or(&[][..], Vec::as_slice)
    {
        let (Some(id), Some(s)) = (
            entry.get("id").and_then(Value::as_i64),
            entry.get("s").and_then(Value::as_i64),
        ) else {
            continue;
        };
        if groups.len() >= crate::app_groups::MAX_REPORTED
            || !(0..=total_s).contains(&s)
            || !phone_groups.contains(&id)
            || groups.iter().any(|g| g.id == id)
        {
            continue;
        }
        groups.push(Group { id, name: None, s });
    }
    // Only the kept entries count against the total: a folded one (a duplicate, not a package, under a minute) never
    // refuses the day.
    let listed = apps.iter().map(|a| a.s).fold(0i64, i64::saturating_add);
    if listed > total_s {
        return Err(Reason::Invalid);
    }
    let other_s = total_s - listed;
    Ok(Day {
        day,
        total_s,
        groups,
        apps,
        other_s,
    })
}

/// The report's `screen_today` (D25), through [check]: the stored JSON, `None` when it fails (the report is kept).
pub fn sanitize_today(value: &Value, today: NaiveDate, phone_groups: &[i64]) -> Option<String> {
    check(value, today, phone_groups)
        .ok()
        .map(|day| day.json().to_string())
}

/// The server's today in Phone Setup's zone.
pub async fn server_today(db: &SqlitePool) -> NaiveDate {
    Zone::load(db, Lang::default()).await.today(Utc::now())
}

/// The ids and names of the phone's groups now (a read error: none, so every group entry is dropped).
async fn phone_groups(db: &SqlitePool, device_id: i64) -> Vec<(i64, String)> {
    match crate::app_groups::of_device(db, device_id).await {
        Ok(rows) => rows.into_iter().map(|g| (g.id, g.name)).collect(),
        Err(err) => {
            tracing::error!(device_id, %err, "can't read the phone's groups for its screen time");
            Vec::new()
        }
    }
}

/// The ids of the phone's groups, for [sanitize_today] at a report.
pub async fn group_ids(db: &SqlitePool, device_id: i64) -> Vec<i64> {
    phone_groups(db, device_id)
        .await
        .into_iter()
        .map(|(id, _)| id)
        .collect()
}

/// Stores `days` (each [check]ed; a resent day replaces), the answer's `days` in their order. `Err` on a DB error
/// (the caller answers 500: the phone keeps the days for the next sync).
pub async fn intake(
    db: &SqlitePool,
    device_id: i64,
    days: &[Value],
    today: NaiveDate,
) -> Result<Vec<Value>, sqlx::Error> {
    let groups = phone_groups(db, device_id).await;
    let ids: Vec<i64> = groups.iter().map(|(id, _)| *id).collect();
    let names: HashMap<i64, &str> = groups.iter().map(|(id, n)| (*id, n.as_str())).collect();
    let mut answers = Vec::with_capacity(days.len());
    for value in days {
        let label = value
            .get("day")
            .and_then(Value::as_str)
            .map(|d| crate::audit::clip(d, 10).to_string())
            .unwrap_or_default();
        match check(value, today, &ids) {
            Ok(mut day) => {
                for group in &mut day.groups {
                    group.name = names.get(&group.id).map(|n| n.to_string());
                }
                sqlx::query(
                    "INSERT INTO screen_time_days (device_id, day, total_s, groups_json, apps_json, other_s) \
                     VALUES (?, ?, ?, ?, ?, ?) \
                     ON CONFLICT (device_id, day) DO UPDATE SET total_s = excluded.total_s, \
                     groups_json = excluded.groups_json, apps_json = excluded.apps_json, \
                     other_s = excluded.other_s, received_at = datetime('now')",
                )
                .bind(device_id)
                .bind(day.day.format("%Y-%m-%d").to_string())
                .bind(day.total_s)
                .bind(serde_json::to_string(&day.groups).expect("groups serialize"))
                .bind(serde_json::to_string(&day.apps).expect("apps serialize"))
                .bind(day.other_s)
                .execute(db)
                .await?;
                answers.push(json!({"day": label, "stored": true}));
            }
            Err(reason) => {
                answers.push(json!({"day": label, "stored": false, "reason": reason.wire()}))
            }
        }
    }
    Ok(answers)
}

/// D16's week: the average over the counted days (floored), their total, how many, the change against the week
/// before's average (a whole per cent, half away from zero; only when both weeks have [MIN_COUNTED] days and the
/// week before isn't nought) and whether only today is known (no counted day yet).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Week {
    pub avg_s: Option<i64>,
    pub total_s: i64,
    pub counted: usize,
    pub change_pct: Option<i64>,
    pub today_only: bool,
}

/// [Week] from the counted days' totals and the week before's.
pub fn week_summary(days: &[i64], previous: &[i64]) -> Week {
    let total_s: i64 = days.iter().sum();
    let counted = days.len();
    let avg_s = (counted > 0).then(|| total_s / counted as i64);
    let prev_avg =
        (!previous.is_empty()).then(|| previous.iter().sum::<i64>() / previous.len() as i64);
    let change_pct = match (avg_s, prev_avg) {
        (Some(avg), Some(prev))
            if counted >= MIN_COUNTED && previous.len() >= MIN_COUNTED && prev > 0 =>
        {
            let diff = avg - prev;
            let pct = (diff.abs() * 200 + prev) / (2 * prev);
            Some(if diff < 0 { -pct } else { pct })
        }
        _ => None,
    };
    Week {
        avg_s,
        total_s,
        counted,
        change_pct,
        today_only: counted == 0,
    }
}

/// D27: a status row this recent still stands for today on the card.
pub const TODAY_FRESH_HOURS: i64 = 2;

/// A stored day, as the card and the job read it.
#[derive(Clone, Debug)]
pub struct StoredDay {
    pub day: NaiveDate,
    pub total_s: i64,
    pub groups: Vec<Group>,
    pub apps: Vec<App>,
}

/// The phone's stored days in `[from, to]`, oldest first; a row whose JSON doesn't read keeps its total.
pub async fn days_between(
    db: &SqlitePool,
    device_id: i64,
    from: NaiveDate,
    to: NaiveDate,
) -> Result<Vec<StoredDay>, sqlx::Error> {
    let rows: Vec<(String, i64, String, String)> = sqlx::query_as(
        "SELECT day, total_s, groups_json, apps_json FROM screen_time_days \
         WHERE device_id = ? AND day >= ? AND day <= ? ORDER BY day",
    )
    .bind(device_id)
    .bind(from.format("%Y-%m-%d").to_string())
    .bind(to.format("%Y-%m-%d").to_string())
    .fetch_all(db)
    .await?;
    Ok(rows
        .into_iter()
        .filter_map(|(day, total_s, groups, apps)| {
            Some(StoredDay {
                day: NaiveDate::parse_from_str(&day, "%Y-%m-%d").ok()?,
                total_s,
                groups: serde_json::from_str(&groups).unwrap_or_default(),
                apps: serde_json::from_str(&apps).unwrap_or_default(),
            })
        })
        .collect())
}

/// The Monday of `day`'s ISO week.
pub fn monday_of(day: NaiveDate) -> NaiveDate {
    day - Duration::days(day.weekday().num_days_from_monday() as i64)
}

/// A duration in seconds as the pages say it (minutes floored): "1 t 42 min", "42 min", "0 min".
pub fn words_of(lang: Lang, seconds: i64) -> String {
    crate::display_time::duration(lang, seconds.max(0) / 60)
}

/// D3's key in the reader's language.
fn vibb_word(lang: Lang, key: &str) -> String {
    let word = match key {
        "vibb:messages" => "device.screen_week.vibb.messages",
        "vibb:phone" => "device.screen_week.vibb.phone",
        "vibb:calendar" => "device.screen_week.vibb.calendar",
        _ => "device.screen_week.vibb.home",
    };
    t(lang, word).to_string()
}

/// The full weekday's name ("Onsdag"), Monday 1.
fn weekday_word(lang: Lang, day: NaiveDate) -> String {
    let key = match day.weekday().number_from_monday() {
        1 => "device.screen_week.weekday.1",
        2 => "device.screen_week.weekday.2",
        3 => "device.screen_week.weekday.3",
        4 => "device.screen_week.weekday.4",
        5 => "device.screen_week.weekday.5",
        6 => "device.screen_week.weekday.6",
        _ => "device.screen_week.weekday.7",
    };
    t(lang, key).to_string()
}

/// The bar's letter under it ("M", "T", "O" ...).
fn letter_word(lang: Lang, day: NaiveDate) -> &'static str {
    let key = match day.weekday().number_from_monday() {
        1 => "device.screen_week.letter.1",
        2 => "device.screen_week.letter.2",
        3 => "device.screen_week.letter.3",
        4 => "device.screen_week.letter.4",
        5 => "device.screen_week.letter.5",
        6 => "device.screen_week.letter.6",
        _ => "device.screen_week.letter.7",
    };
    t(lang, key)
}

/// "Onsdag 9. des." / "Wednesday 9 Dec".
fn day_words(zone: &Zone, day: NaiveDate, today: NaiveDate) -> String {
    let lang = zone.lang();
    format!("{} {}", weekday_word(lang, day), zone.date_of(day, today))
}

/// The change part of a totals line ("12 % mindre enn uka før", "Som uka før").
pub fn change_words(lang: Lang, pct: i64) -> String {
    match pct {
        0 => t(lang, "device.screen_week.same").to_string(),
        p if p < 0 => t_params(
            lang,
            "device.screen_week.less",
            &[("pct", &(-p).to_string())],
        ),
        p => t_params(lang, "device.screen_week.more", &[("pct", &p.to_string())]),
    }
}

/// One stacked part of a bar: its tone (`st-tone-1`..`3`, `st-tone-other`) and its share of the tallest bar, in per
/// cent.
pub struct Segment {
    pub tone: &'static str,
    pub pct: u32,
}

/// One day's bar (§7.1).
pub struct Bar {
    pub letter: &'static str,
    /// The tap's link (a past or today's day); `None` for a future day.
    pub href: Option<String>,
    pub aria: String,
    /// A past day without a row: "–".
    pub missing: bool,
    pub segments: Vec<Segment>,
    /// The tapped day.
    pub selected: bool,
    /// Another day is tapped.
    pub dimmed: bool,
}

/// One list row: a group's or an app's name and time; an app's logo (or its letter).
pub struct Row {
    pub name: String,
    pub time: String,
    pub letter: String,
    pub logo: Option<String>,
}

/// The summary's Skjermtid card (§7.1).
pub struct Card {
    pub week_label: String,
    pub prev_href: Option<String>,
    pub next_href: Option<String>,
    /// The big number: the average, today's total ("i dag"), or "–".
    pub big: String,
    /// The word beside it: "om dagen" or "i dag" (empty with "–").
    pub big_sub: String,
    /// The grey line: the totals and the change, or the tapped day.
    pub line: Option<String>,
    pub bars: Vec<Bar>,
    /// The dashed average line's height, in per cent of the tallest bar.
    pub avg_pct: Option<u32>,
    pub legend: Vec<(String, &'static str)>,
    pub groups: Vec<Row>,
    pub apps: Vec<Row>,
    /// The phone has sent nothing yet: "Ingen data ennå", no bars.
    pub empty: bool,
}

/// The card's tones, in rank order.
const TONES: [&str; 3] = ["st-tone-1", "st-tone-2", "st-tone-3"];

/// What the card is built from.
pub struct CardInputs<'a> {
    pub device_id: i64,
    pub lang: Lang,
    pub zone: &'a Zone,
    /// The server's today (Phone Setup's zone).
    pub today: NaiveDate,
    /// `?st_week=`, `?st_day=`.
    pub st_week: Option<&'a str>,
    pub st_day: Option<&'a str>,
    /// The newest status row's `screen_today_json`.
    pub screen_today: Option<&'a str>,
    /// That row came recently ([TODAY_FRESH_HOURS]): its running value still stands for today.
    pub screen_today_fresh: bool,
    /// The phone's enrolment date in Phone Setup's zone.
    pub enrolled: Option<NaiveDate>,
    /// The parent's own names for the phone's apps.
    pub own_names: &'a BTreeMap<String, String>,
    /// The phone's logos, package -> URL.
    pub logos: &'a HashMap<String, String>,
}

/// The card, from the phone's stored days.
pub async fn card(db: &SqlitePool, inputs: CardInputs<'_>) -> Result<Card, sqlx::Error> {
    let CardInputs {
        device_id,
        lang,
        zone,
        today,
        st_week,
        st_day,
        screen_today,
        screen_today_fresh,
        enrolled,
        own_names,
        logos,
    } = inputs;
    let this_monday = monday_of(today);
    let oldest: Option<String> =
        sqlx::query_scalar("SELECT MIN(day) FROM screen_time_days WHERE device_id = ?")
            .bind(device_id)
            .fetch_one(db)
            .await?;
    let oldest = oldest.and_then(|d| NaiveDate::parse_from_str(&d, "%Y-%m-%d").ok());
    let today_day: Option<StoredDay> = screen_today
        .and_then(|json| serde_json::from_str::<Value>(json).ok())
        .and_then(|v| {
            Some(StoredDay {
                day: NaiveDate::parse_from_str(v.get("day")?.as_str()?, "%Y-%m-%d").ok()?,
                total_s: v.get("total_s")?.as_i64()?,
                groups: serde_json::from_value(v.get("groups")?.clone()).unwrap_or_default(),
                apps: serde_json::from_value(v.get("apps")?.clone()).unwrap_or_default(),
            })
        })
        // D27: the running value is today's only - a fresh row, its date today give or take a zone. A phone silent
        // since an earlier day has no "today" (its partial day is never a bar or in the lists).
        .filter(|d| screen_today_fresh && (d.day - today).num_days().abs() <= 1);
    let monday = st_week
        .and_then(|w| NaiveDate::parse_from_str(w, "%Y-%m-%d").ok())
        .map(monday_of)
        .filter(|m| *m <= this_monday)
        .unwrap_or(this_monday);
    let sunday = monday + Duration::days(6);
    let rows = days_between(db, device_id, monday, sunday).await?;
    let previous = days_between(
        db,
        device_id,
        monday - Duration::days(7),
        monday - Duration::days(1),
    )
    .await?;
    let empty = oldest.is_none() && today_day.is_none();
    let floor = [oldest.map(monday_of), enrolled.map(monday_of)]
        .into_iter()
        .flatten()
        .max();
    let base = format!("/devices/{device_id}/screen-time");
    let week_href = |m: NaiveDate| format!("{base}?st_week={}#screen-week", m.format("%Y-%m-%d"));
    let prev_href = match (oldest, floor) {
        (Some(_), Some(floor)) if monday > floor => Some(week_href(monday - Duration::days(7))),
        _ => None,
    };
    let next_href = (monday < this_monday).then(|| week_href(monday + Duration::days(7)));
    let week_label = if monday == this_monday {
        t(lang, "device.screen_week.this_week").to_string()
    } else if monday == this_monday - Duration::days(7) {
        t(lang, "device.screen_week.last_week").to_string()
    } else {
        format!(
            "{}\u{2013}{}",
            zone.date_of(monday, today),
            zone.date_of(sunday, today)
        )
    };
    // Each day of the week: its row, else today's running value for its own date (D27).
    let by_day: BTreeMap<NaiveDate, (&StoredDay, bool)> = rows
        .iter()
        .map(|d| (d.day, (d, true)))
        .chain(
            today_day
                .iter()
                .filter(|d| d.day >= monday && d.day <= sunday)
                .filter(|d| !rows.iter().any(|r| r.day == d.day))
                .map(|d| (d.day, (d, false))),
        )
        .collect();
    let week = week_summary(
        &rows.iter().map(|d| d.total_s).collect::<Vec<_>>(),
        &previous.iter().map(|d| d.total_s).collect::<Vec<_>>(),
    );
    // The week's three largest groups, by their names (a group stored under one id keeps one tone).
    let mut group_sums: BTreeMap<i64, (String, i64)> = BTreeMap::new();
    for (day, _) in by_day.values() {
        for g in &day.groups {
            let entry = group_sums
                .entry(g.id)
                .or_insert_with(|| (g.name.clone().unwrap_or_default(), 0));
            entry.1 += g.s;
            if entry.0.is_empty()
                && let Some(name) = &g.name
            {
                entry.0 = name.clone();
            }
        }
    }
    // A group only in today's running value (or one whose rows lack the name) is named by the phone's groups now.
    let current: HashMap<i64, String> = crate::app_groups::of_device(db, device_id)
        .await?
        .into_iter()
        .map(|g| (g.id, g.name))
        .collect();
    let mut ranked: Vec<(i64, String, i64)> = group_sums
        .into_iter()
        .map(|(id, (name, s))| {
            let name = if name.is_empty() {
                current.get(&id).cloned().unwrap_or_default()
            } else {
                name
            };
            (id, name, s)
        })
        .collect();
    ranked.sort_by(|a, b| b.2.cmp(&a.2).then(a.0.cmp(&b.0)));
    let top: Vec<(i64, String)> = ranked
        .iter()
        .take(3)
        .map(|(id, name, _)| (*id, name.clone()))
        .collect();
    let has_groups = !ranked.is_empty();
    let selected = st_day
        .and_then(|d| NaiveDate::parse_from_str(d, "%Y-%m-%d").ok())
        .filter(|d| by_day.contains_key(d));
    let tallest = by_day
        .values()
        .map(|(d, _)| d.total_s)
        .chain(week.avg_s)
        .max()
        .unwrap_or(0)
        .max(1);
    let pct = |s: i64| ((s.max(0) * 100 + tallest / 2) / tallest).clamp(0, 100) as u32;
    let mut bars = Vec::with_capacity(7);
    for offset in 0..7 {
        let day = monday + Duration::days(offset);
        let letter = letter_word(lang, day);
        let words = day_words(zone, day, today);
        let link = |on: bool| {
            if on {
                format!("{base}?st_week={}#screen-week", monday.format("%Y-%m-%d"))
            } else {
                format!(
                    "{base}?st_week={}&st_day={}#screen-week",
                    monday.format("%Y-%m-%d"),
                    day.format("%Y-%m-%d")
                )
            }
        };
        match by_day.get(&day) {
            Some((d, _)) => {
                let mut segments = Vec::new();
                if has_groups {
                    let mut rest = d.total_s;
                    for (rank, (id, _)) in top.iter().enumerate() {
                        let s = d
                            .groups
                            .iter()
                            .filter(|g| g.id == *id)
                            .map(|g| g.s)
                            .sum::<i64>()
                            .min(rest);
                        rest -= s;
                        if s > 0 {
                            segments.push(Segment {
                                tone: TONES[rank],
                                pct: pct(s),
                            });
                        }
                    }
                    if rest > 0 {
                        segments.push(Segment {
                            tone: "st-tone-other",
                            pct: pct(rest),
                        });
                    }
                } else if d.total_s > 0 {
                    segments.push(Segment {
                        tone: TONES[0],
                        pct: pct(d.total_s),
                    });
                }
                let is_selected = selected == Some(day);
                bars.push(Bar {
                    letter,
                    href: Some(link(is_selected)),
                    aria: format!("{words}: {}", words_of(lang, d.total_s)),
                    missing: false,
                    segments,
                    selected: is_selected,
                    dimmed: selected.is_some() && !is_selected,
                });
            }
            None if day <= today => bars.push(Bar {
                letter,
                href: None,
                aria: format!("{words}: {}", t(lang, "device.screen_week.missing_spoken")),
                missing: day < today,
                segments: Vec::new(),
                selected: false,
                dimmed: selected.is_some(),
            }),
            None => bars.push(Bar {
                letter,
                href: None,
                aria: words,
                missing: false,
                segments: Vec::new(),
                selected: false,
                dimmed: selected.is_some(),
            }),
        }
    }
    let today_s = by_day
        .values()
        .find(|(_, counted)| !*counted)
        .map(|(d, _)| d.total_s);
    let (big, big_sub) = match (week.avg_s, today_s) {
        (Some(avg), _) => (
            words_of(lang, avg),
            t(lang, "device.screen_week.avg").to_string(),
        ),
        (None, Some(s)) => (
            words_of(lang, s),
            t(lang, "device.screen_week.today_only").to_string(),
        ),
        (None, None) => ("\u{2013}".to_string(), String::new()),
    };
    let line = match selected.and_then(|d| by_day.get(&d).map(|(s, _)| (d, s.total_s))) {
        Some((day, s)) => Some(t_params(
            lang,
            "device.screen_week.day",
            &[
                ("day", &day_words(zone, day, today)),
                ("time", &words_of(lang, s)),
            ],
        )),
        None if week.counted > 0 => {
            let total = t_params(
                lang,
                "device.screen_week.total",
                &[("time", &words_of(lang, week.total_s))],
            );
            Some(match week.change_pct {
                Some(p) => format!("{total} \u{b7} {}", change_words(lang, p)),
                None => total,
            })
        }
        None => None,
    };
    // The lists: the tapped day's, else the week's (today's running value included).
    let listed: Vec<&StoredDay> = match selected {
        Some(day) => by_day.get(&day).map(|(d, _)| *d).into_iter().collect(),
        None => by_day.values().map(|(d, _)| *d).collect(),
    };
    let listed_total: i64 = listed.iter().map(|d| d.total_s).sum();
    let mut group_rows: Vec<(String, i64)> = Vec::new();
    for (id, name, _) in &ranked {
        let s: i64 = listed
            .iter()
            .flat_map(|d| d.groups.iter())
            .filter(|g| g.id == *id)
            .map(|g| g.s)
            .sum();
        if s > 0 {
            group_rows.push((name.clone(), s));
        }
    }
    let grouped: i64 = group_rows.iter().map(|(_, s)| *s).sum();
    let mut groups: Vec<Row> = group_rows
        .into_iter()
        .map(|(name, s)| Row {
            letter: String::new(),
            name,
            time: words_of(lang, s),
            logo: None,
        })
        .collect();
    if has_groups && listed_total > grouped {
        groups.push(Row {
            name: t(lang, "device.screen_week.rest").to_string(),
            time: words_of(lang, listed_total - grouped),
            letter: String::new(),
            logo: None,
        });
    }
    let mut app_sums: BTreeMap<&str, (i64, Option<&str>)> = BTreeMap::new();
    for app in listed.iter().flat_map(|d| d.apps.iter()) {
        let entry = app_sums.entry(app.pkg.as_str()).or_insert((0, None));
        entry.0 += app.s;
        if entry.1.is_none() {
            entry.1 = app.label.as_deref();
        }
    }
    let mut app_list: Vec<(&str, i64, Option<&str>)> = app_sums
        .into_iter()
        .map(|(pkg, (s, label))| (pkg, s, label))
        .collect();
    app_list.sort_by(|a, b| b.1.cmp(&a.1).then(a.0.cmp(b.0)));
    let apps: Vec<Row> = app_list
        .into_iter()
        .take(5)
        .map(|(pkg, s, label)| {
            let name = if pkg.starts_with("vibb:") {
                vibb_word(lang, pkg)
            } else {
                own_names
                    .get(pkg)
                    .cloned()
                    .or_else(|| label.map(str::to_string))
                    .unwrap_or_else(|| pkg.to_string())
            };
            Row {
                letter: name
                    .chars()
                    .next()
                    .map(|c| c.to_uppercase().to_string())
                    .unwrap_or_default(),
                logo: logos.get(pkg).cloned(),
                name,
                time: words_of(lang, s),
            }
        })
        .collect();
    let mut legend: Vec<(String, &'static str)> = top
        .iter()
        .enumerate()
        .map(|(rank, (_, name))| (name.clone(), TONES[rank]))
        .collect();
    if has_groups {
        legend.push((
            t(lang, "device.screen_week.rest").to_string(),
            "st-tone-other",
        ));
    }
    Ok(Card {
        week_label,
        prev_href,
        next_href,
        big,
        big_sub,
        line,
        avg_pct: week.avg_s.filter(|a| *a > 0).map(pct),
        bars,
        legend,
        groups,
        apps,
        empty,
    })
}

/// Retention (§6): the days before the Monday of the week [KEEP_WEEKS] weeks before the current one (Phone Setup's
/// zone).
pub async fn prune(db: &SqlitePool) -> Result<sqlx::sqlite::SqliteQueryResult, sqlx::Error> {
    let cut = monday_of(server_today(db).await) - Duration::days(7 * KEEP_WEEKS);
    sqlx::query("DELETE FROM screen_time_days WHERE day < ?")
        .bind(cut.format("%Y-%m-%d").to_string())
        .execute(db)
        .await
}

#[cfg(test)]
mod tests {
    use super::*;

    fn contract() -> Value {
        let text =
            std::fs::read_to_string(crate::contracts::path("core/screen_time.json")).unwrap();
        serde_json::from_str(&text).unwrap()
    }

    fn today() -> NaiveDate {
        NaiveDate::from_ymd_opt(2026, 12, 15).unwrap()
    }

    fn with_offset(case: &Value) -> Value {
        let mut day = case["day"].clone();
        if let Some(offset) = case["offset_days"].as_i64() {
            day["day"] = json!(
                (today() + Duration::days(offset))
                    .format("%Y-%m-%d")
                    .to_string()
            );
        }
        day
    }

    /// Every `refusals` row is refused for its reason; the contract's own days are taken.
    #[test]
    fn refusals() {
        let c = contract();
        for case in c["refusals"].as_array().unwrap() {
            let got = check(&with_offset(case), today(), &[]).map(|_| ());
            assert_eq!(
                got.map_err(Reason::wire),
                Err(case["reason"].as_str().unwrap()),
                "{}",
                case["case"]
            );
        }
        let day = check(
            &c["day"],
            NaiveDate::from_ymd_opt(2026, 12, 15).unwrap(),
            &[3],
        )
        .unwrap();
        assert_eq!(day.json(), c["day"]);
        let worst = check(
            &c["limits"]["worst_day"],
            today(),
            &(1..=50).collect::<Vec<_>>(),
        )
        .unwrap();
        assert_eq!(worst.json(), c["limits"]["worst_day"]);
        assert_eq!(c["limits"]["body_bytes"], BODY_LIMIT);
        assert_eq!(c["limits"]["total_s_max"], TOTAL_S_MAX);
        assert_eq!(c["limits"]["max_days"], MAX_DAYS);
        let keys: Vec<&str> = c["vibb_screens"]
            .as_array()
            .unwrap()
            .iter()
            .map(|s| s["key"].as_str().unwrap())
            .collect();
        assert_eq!(keys, VIBB_SCREENS);
        for screen in c["vibb_screens"].as_array().unwrap() {
            let key = screen["key"].as_str().unwrap();
            assert_eq!(vibb_word(Lang::Nb, key), screen["nb"].as_str().unwrap());
            assert_eq!(vibb_word(Lang::En, key), screen["en"].as_str().unwrap());
        }
    }

    /// Every `folds` row: a duplicate package, a bad entry, past 20, a bidi label, the groups - folded, never refused.
    #[test]
    fn folds() {
        for case in contract()["folds"].as_array().unwrap() {
            let groups: Vec<i64> = case["phone_groups"]
                .as_array()
                .unwrap()
                .iter()
                .map(|g| g.as_i64().unwrap())
                .collect();
            let day = check(
                &with_offset(&json!({"day": case["in"], "offset_days": -1})),
                today(),
                &groups,
            )
            .unwrap_or_else(|r| panic!("{}: {r:?}", case["case"]));
            let mut got = day.json();
            got.as_object_mut().unwrap().remove("day");
            assert_eq!(got, case["out"], "{}", case["case"]);
        }
    }

    /// D16's vectors.
    #[test]
    fn weeks() {
        for case in contract()["weeks"].as_array().unwrap() {
            let ints = |v: &Value| {
                v.as_array()
                    .unwrap()
                    .iter()
                    .map(|x| x.as_i64().unwrap())
                    .collect::<Vec<_>>()
            };
            let week = week_summary(&ints(&case["days"]), &ints(&case["previous"]));
            let out = &case["out"];
            assert_eq!(
                json!({"avg_s": week.avg_s, "total_s": week.total_s, "counted": week.counted,
                       "change_pct": week.change_pct, "today_only": week.today_only}),
                *out,
                "{}",
                case["case"]
            );
        }
    }
}
