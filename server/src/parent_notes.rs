//! Design 162: "Husk!" - the parents' notes on the kid's phone (`parent_notes`, `parent_note_ticks`, migration 0195).
//!
//! A note belongs to one phone (D1): a one-off on a date (the phone's local date) or weekly on 1-7 weekdays (D2), its
//! text the calendar's cleaning at 1-40 code points (D3), at most 5 a day and 30 in all per phone at the add (D4). The
//! phone gets them in the policy's `parent_notes` (D7) and posts the kid's ticks to `POST
//! /api/devices/parent-notes/ticks` (D9, `handlers::parent_notes::ticks`); the PWA's Quick Actions tile and sheet read
//! them back (§7). "Today" is the phone's (D5: its reported zone, else Phone Setup's). The wire is pinned by
//! `contracts/core/parent_notes.json`. Nothing here logs a note's text (§6, privacy): ids and counts only.

use std::collections::HashMap;

use chrono::{DateTime, Datelike, Duration, NaiveDate, Timelike, Utc, Weekday};
use serde_json::{Value, json};
use sqlx::SqlitePool;

use crate::display_time::{Zone, parse_db_utc};
use crate::i18n::{Lang, t, t_params};

/// D3: a note's text, in code points after the cleaning.
pub const TEXT_MAX: usize = 40;
/// D4: the notes due on one day, at the add.
pub const DAY_MAX: usize = 5;
/// D4: a phone's notes (one-offs from its today on, and weekly ones), at the add.
pub const PHONE_MAX: usize = 30;
/// §5: ticks in one post.
pub const TICKS_MAX: usize = 20;
/// §5: the tick route's body, in bytes (a 413 above, the route's layer).
pub const BODY_LIMIT: usize = 4096;
/// D6: a note of today shows on the phone from this local minute (06:00) to midnight; the tile's tint too.
pub const FROM_MINUTE: u32 = 360;

/// One stored note.
#[derive(Clone, Debug, PartialEq, Eq, sqlx::FromRow)]
pub struct Note {
    pub id: i64,
    pub text: String,
    /// A one-off's date, `YYYY-MM-DD`; `None` for a weekly note.
    pub day: Option<String>,
    /// A weekly note's days: bit 0 Monday .. bit 6 Sunday; 0 for a one-off.
    pub weekdays: i64,
}

/// The bit of `day` in [Note::weekdays].
pub fn weekday_bit(day: Weekday) -> i64 {
    1 << day.num_days_from_monday()
}

impl Note {
    /// A one-off's date (`None` for a weekly note, or a stored date that doesn't read).
    pub fn date(&self) -> Option<NaiveDate> {
        self.day
            .as_deref()
            .and_then(|d| NaiveDate::parse_from_str(d, "%Y-%m-%d").ok())
    }

    pub fn weekly(&self) -> bool {
        self.day.is_none()
    }

    /// The note is due on `date` (D5): a one-off on its date, a weekly note on its weekdays.
    pub fn due_on(&self, date: NaiveDate) -> bool {
        match &self.day {
            Some(_) => self.date() == Some(date),
            None => self.weekdays & weekday_bit(date.weekday()) != 0,
        }
    }

    /// A weekly note's ISO weekdays (1 = Monday), ascending.
    pub fn iso_days(&self) -> Vec<u32> {
        (0..7)
            .filter(|bit| self.weekdays & (1 << bit) != 0)
            .map(|bit| bit + 1)
            .collect()
    }

    /// The note as the policy and the contract carry it (§5).
    pub fn wire(&self) -> Value {
        json!({
            "id": self.id,
            "text": self.text,
            "date": self.day,
            "days": self.iso_days(),
        })
    }
}

/// A note to add: a one-off's date or a weekly note's days (D2).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum NewNote {
    On(NaiveDate),
    Weekly(i64),
}

/// Why an add is refused for one phone (D4, §7.4).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CapRefusal {
    /// The phone has `DAY_MAX` notes on a day the new one falls on.
    DayFull,
    /// The phone has `PHONE_MAX` notes.
    Full,
}

impl CapRefusal {
    /// The `?done=` code.
    pub fn code(self) -> &'static str {
        match self {
            CapRefusal::DayFull => "notes_day_full",
            CapRefusal::Full => "notes_full",
        }
    }
}

/// D4: whether one phone with `notes` (all of its notes) can take `new`, its today `today`. The phone's notes are its
/// one-offs from today on and its weekly ones; a day's are the notes due on it - for a weekly note, each chosen
/// weekday's weekly notes.
pub fn cap_check(notes: &[Note], new: NewNote, today: NaiveDate) -> Option<CapRefusal> {
    let live = notes
        .iter()
        .filter(|n| n.weekly() || n.date().is_some_and(|d| d >= today))
        .count();
    if live >= PHONE_MAX {
        return Some(CapRefusal::Full);
    }
    let day_full = match new {
        NewNote::On(date) => notes.iter().filter(|n| n.due_on(date)).count() >= DAY_MAX,
        NewNote::Weekly(days) => (0..7).filter(|bit| days & (1 << bit) != 0).any(|bit| {
            notes
                .iter()
                .filter(|n| n.weekly() && n.weekdays & (1 << bit) != 0)
                .count()
                >= DAY_MAX
        }),
    };
    day_full.then_some(CapRefusal::DayFull)
}

/// The policy's `parent_notes` (D7, §5): `{"notes": [...]}`, the one-offs dated from `today` - 1 on and the weekly
/// notes, in id order.
pub fn policy_value(notes: &[Note], today: NaiveDate) -> Value {
    let from = today - Duration::days(1);
    let mut kept: Vec<&Note> = notes
        .iter()
        .filter(|n| n.weekly() || n.date().is_some_and(|d| d >= from))
        .collect();
    kept.sort_by_key(|n| n.id);
    json!({ "notes": kept.into_iter().map(Note::wire).collect::<Vec<_>>() })
}

/// Every note of `device_id`, id order.
pub async fn of_device(db: &SqlitePool, device_id: i64) -> Result<Vec<Note>, sqlx::Error> {
    sqlx::query_as::<_, Note>(
        "SELECT id, text, day, weekdays FROM parent_notes WHERE device_id = ? ORDER BY id",
    )
    .bind(device_id)
    .fetch_all(db)
    .await
}

/// The phone's zone (D5: its reported zone, else Phone Setup's), worded in `lang`.
pub async fn phone_zone(db: &SqlitePool, device_id: i64, lang: Lang) -> Result<Zone, sqlx::Error> {
    let setup = Zone::load(db, lang).await;
    let report = crate::time_answers::latest_report(db, device_id).await?;
    Ok(
        crate::handlers::device_api::phone_zone(report.as_ref().map(|(_, r)| r), &setup)
            .in_lang(lang),
    )
}

/// The policy's `parent_notes` for `device_id` (D7); a read error fails the policy, as `calendar` does.
pub async fn policy(
    db: &SqlitePool,
    device_id: i64,
    now: DateTime<Utc>,
) -> Result<Value, sqlx::Error> {
    let today = crate::time_answers::phone_today(db, device_id, now).await?;
    Ok(policy_value(&of_device(db, device_id).await?, today))
}

// ---- the kid's ticks (D9, D10, §5) ----------------------------------------------------------------

/// Why a posted tick isn't stored (§5).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TickRefusal {
    /// No such note of this phone (removed since, D12).
    Gone,
    /// The note isn't due that day.
    NotDue,
    /// The day is outside the phone's today - 1 to today + 1.
    Stale,
    /// A note, day, ticked or `at_ms` that doesn't read.
    Invalid,
}

impl TickRefusal {
    pub fn wire(self) -> &'static str {
        match self {
            TickRefusal::Gone => "gone",
            TickRefusal::NotDue => "not_due",
            TickRefusal::Stale => "stale",
            TickRefusal::Invalid => "invalid",
        }
    }
}

/// One posted tick.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Tick {
    pub note: i64,
    pub day: NaiveDate,
    pub ticked: bool,
    pub at_ms: i64,
}

/// A posted tick, checked against the phone's notes ([Note]s by id) and its `today` (§5): `invalid`, then `gone`, then
/// `stale`, then `not_due`.
pub fn check_tick(
    tick: &Value,
    notes: &HashMap<i64, &Note>,
    today: NaiveDate,
) -> Result<Tick, TickRefusal> {
    let note = tick
        .get("note")
        .and_then(Value::as_i64)
        .filter(|n| *n > 0)
        .ok_or(TickRefusal::Invalid)?;
    let day = tick
        .get("day")
        .and_then(Value::as_str)
        .and_then(|d| NaiveDate::parse_from_str(d, "%Y-%m-%d").ok())
        .ok_or(TickRefusal::Invalid)?;
    let ticked = tick
        .get("ticked")
        .and_then(Value::as_bool)
        .ok_or(TickRefusal::Invalid)?;
    let at_ms = tick
        .get("at_ms")
        .and_then(Value::as_i64)
        .filter(|at| *at > 0)
        .ok_or(TickRefusal::Invalid)?;
    let stored = notes.get(&note).ok_or(TickRefusal::Gone)?;
    if (day - today).num_days().abs() > 1 {
        return Err(TickRefusal::Stale);
    }
    if !stored.due_on(day) {
        return Err(TickRefusal::NotDue);
    }
    Ok(Tick {
        note,
        day,
        ticked,
        at_ms,
    })
}

/// The ticks' intake (§5): each posted tick checked, a good one stored last-writer-wins by `at_ms` (D9: the same or an
/// older change changes nothing, and is answered stored all the same), in one `BEGIN IMMEDIATE`. One answer per tick,
/// in its order.
pub async fn intake(
    db: &SqlitePool,
    device_id: i64,
    ticks: &[Value],
    today: NaiveDate,
) -> Result<Vec<Value>, sqlx::Error> {
    let mut tx = db.begin_with("BEGIN IMMEDIATE").await?;
    let notes: Vec<Note> = sqlx::query_as::<_, Note>(
        "SELECT id, text, day, weekdays FROM parent_notes WHERE device_id = ?",
    )
    .bind(device_id)
    .fetch_all(&mut *tx)
    .await?;
    let by_id: HashMap<i64, &Note> = notes.iter().map(|n| (n.id, n)).collect();
    let mut answers = Vec::with_capacity(ticks.len());
    for posted in ticks {
        let mut answer = json!({
            "note": posted.get("note").cloned().unwrap_or(Value::Null),
            "day": posted.get("day").cloned().unwrap_or(Value::Null),
        });
        match check_tick(posted, &by_id, today) {
            Ok(tick) => {
                sqlx::query(
                    "INSERT INTO parent_note_ticks (note_id, day, ticked, at_ms) VALUES (?, ?, ?, ?) \
                     ON CONFLICT (note_id, day) DO UPDATE SET ticked = excluded.ticked, \
                     at_ms = excluded.at_ms, received_at = datetime('now') \
                     WHERE excluded.at_ms > parent_note_ticks.at_ms",
                )
                .bind(tick.note)
                .bind(tick.day.format("%Y-%m-%d").to_string())
                .bind(tick.ticked)
                .bind(tick.at_ms)
                .execute(&mut *tx)
                .await?;
                answer["stored"] = json!(true);
            }
            Err(why) => {
                answer["stored"] = json!(false);
                answer["reason"] = json!(why.wire());
            }
        }
        answers.push(answer);
    }
    tx.commit().await?;
    Ok(answers)
}

/// D13: the one-offs and the ticks before UTC's date - 3 days (the margin covers any zone's "today - 1"); a weekly
/// note stays until removed.
pub async fn prune(db: &SqlitePool) -> Result<sqlx::sqlite::SqliteQueryResult, sqlx::Error> {
    let mut tx = db.begin().await?;
    let ticks = sqlx::query("DELETE FROM parent_note_ticks WHERE day < date('now', '-3 days')")
        .execute(&mut *tx)
        .await?;
    let notes = sqlx::query(
        "DELETE FROM parent_notes WHERE day IS NOT NULL AND day < date('now', '-3 days')",
    )
    .execute(&mut *tx)
    .await?;
    tx.commit().await?;
    let mut done = ticks;
    done.extend([notes]);
    Ok(done)
}

// ---- the PWA (§7) ---------------------------------------------------------------------------------

/// The weekdays' lowercase full names in "Hver ..." (§10), Monday first.
const WEEKDAY_KEYS: [&str; 7] = [
    "device.parent_notes.weekday.1",
    "device.parent_notes.weekday.2",
    "device.parent_notes.weekday.3",
    "device.parent_notes.weekday.4",
    "device.parent_notes.weekday.5",
    "device.parent_notes.weekday.6",
    "device.parent_notes.weekday.7",
];

/// The weekday chips' letters ("M T O T F L S"), Monday first.
const DAY_LETTER_KEYS: [&str; 7] = [
    "device.parent_notes.day_letter.1",
    "device.parent_notes.day_letter.2",
    "device.parent_notes.day_letter.3",
    "device.parent_notes.day_letter.4",
    "device.parent_notes.day_letter.5",
    "device.parent_notes.day_letter.6",
    "device.parent_notes.day_letter.7",
];

/// "mandag, tirsdag og torsdag".
fn listed(lang: Lang, items: &[String]) -> String {
    match items {
        [] => String::new(),
        [one] => one.clone(),
        [rest @ .., last] => format!(
            "{} {} {last}",
            rest.join(", "),
            t(lang, "device.parent_notes.and")
        ),
    }
}

/// A weekly note's repeat line (§7.2, §10): "Hver tirsdag", "Hver tirsdag og torsdag", "Hver dag".
pub fn repeat_line(lang: Lang, weekdays: i64) -> String {
    if weekdays & 0x7f == 0x7f {
        return t(lang, "device.parent_notes.every_day").to_string();
    }
    let days: Vec<String> = (0..7)
        .filter(|bit| weekdays & (1 << bit) != 0)
        .map(|bit| t(lang, WEEKDAY_KEYS[bit]).to_string())
        .collect();
    t_params(
        lang,
        "device.parent_notes.every",
        &[("days", &listed(lang, &days))],
    )
}

/// The tile's line and tint (§7.1).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct NotesTile {
    /// "1 av 2 huket av" / "Alt huket av i dag"; none without a note today.
    pub line: Option<String>,
    /// Some left, from 06:00 in the phone's zone (D6).
    pub tint: bool,
}

/// One note in the sheet's lists (§7.2).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SheetRow {
    pub id: i64,
    pub text: String,
    /// "Huket av 07:42" / "Ikke huket av" / "Hver tirsdag" / "I morgen".
    pub sub: String,
    /// Ticked today: the line in green.
    pub ticked: bool,
    /// The row has its × here (D12: a weekly note's is in "Senere" only).
    pub remove: bool,
    /// The ×'s label: "Fjern «Gymtøy»".
    pub remove_label: String,
}

/// The Husk! sheet (§7.2).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Sheet {
    pub today: Vec<SheetRow>,
    pub later: Vec<SheetRow>,
    /// D19: the phone's Kalender is off (`device_policy.calendar_on_home` = 0).
    pub calendar_off: bool,
    /// "Også {phone}": every other enrolled phone.
    pub also: Vec<(i64, String)>,
    /// A refusal's line (§7.4).
    pub flash: Option<String>,
    /// The weekday chips: the value, the letter, the full name (aria).
    pub days: Vec<(u32, String, String)>,
}

/// The tick a note has on a day: ticked, and when ("Huket av 07:42" is `min(at_ms, received)`, D11).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct TickState {
    pub ticked: bool,
    pub at: DateTime<Utc>,
}

/// The tile and the lists, pure: `notes` the phone's, `ticks` today's by note, `today` and `now_minute` the phone's.
pub fn view(
    lang: Lang,
    zone: &Zone,
    notes: &[Note],
    ticks: &HashMap<i64, TickState>,
    today: NaiveDate,
    now_minute: u32,
) -> (NotesTile, Vec<SheetRow>, Vec<SheetRow>) {
    let remove_label = |n: &Note| {
        t_params(
            lang,
            "device.parent_notes.remove",
            &[("text", n.text.as_str())],
        )
    };
    let due: Vec<&Note> = notes.iter().filter(|n| n.due_on(today)).collect();
    let today_rows: Vec<SheetRow> = due
        .iter()
        .map(|n| {
            let tick = ticks.get(&n.id).filter(|tick| tick.ticked);
            let sub = match tick {
                Some(tick) => t_params(
                    lang,
                    "device.parent_notes.ticked_at",
                    &[("at", &zone.clock(tick.at))],
                ),
                None if n.weekly() => repeat_line(lang, n.weekdays),
                None => t(lang, "device.parent_notes.not_ticked").to_string(),
            };
            SheetRow {
                id: n.id,
                text: n.text.clone(),
                sub,
                ticked: tick.is_some(),
                remove: !n.weekly(),
                remove_label: remove_label(n),
            }
        })
        .collect();
    let tomorrow = today + Duration::days(1);
    let mut later: Vec<SheetRow> = notes
        .iter()
        .filter(|n| n.date().is_some_and(|d| d >= tomorrow))
        .map(|n| SheetRow {
            id: n.id,
            text: n.text.clone(),
            sub: t(lang, "device.parent_notes.tomorrow").to_string(),
            ticked: false,
            remove: true,
            remove_label: remove_label(n),
        })
        .collect();
    later.extend(notes.iter().filter(|n| n.weekly()).map(|n| SheetRow {
        id: n.id,
        text: n.text.clone(),
        sub: repeat_line(lang, n.weekdays),
        ticked: false,
        remove: true,
        remove_label: remove_label(n),
    }));
    let done = today_rows.iter().filter(|r| r.ticked).count();
    let tile = if today_rows.is_empty() {
        NotesTile::default()
    } else if done == today_rows.len() {
        NotesTile {
            line: Some(t(lang, "device.parent_notes.line_done").to_string()),
            tint: false,
        }
    } else {
        NotesTile {
            line: Some(t_params(
                lang,
                "device.parent_notes.line_some",
                &[
                    ("done", &done.to_string()),
                    ("all", &today_rows.len().to_string()),
                ],
            )),
            tint: now_minute >= FROM_MINUTE,
        }
    };
    (tile, today_rows, later)
}

/// The refusal's words (§7.4) for a `?done=` code, `{phone}` the phone named; `None` for any other code.
pub fn refusal_text(lang: Lang, code: &str, phone: &str) -> Option<String> {
    let key = match code {
        "notes_empty" => "device.parent_notes.refused.empty",
        "notes_days" => "device.parent_notes.refused.days",
        "notes_day_full" => "device.parent_notes.refused.day_full",
        "notes_full" => "device.parent_notes.refused.full",
        _ => return None,
    };
    Some(t_params(lang, key, &[("phone", phone)]))
}

/// The tile and the sheet for the phone's page (§7). `query` is the page's: a refusal's `done` and `phone`.
pub async fn sheet(
    db: &SqlitePool,
    device_id: i64,
    lang: Lang,
    query: &HashMap<String, String>,
    now: DateTime<Utc>,
) -> Result<(NotesTile, Sheet), sqlx::Error> {
    let zone = phone_zone(db, device_id, lang).await?;
    let local = zone.local(now);
    let today = local.date_naive();
    let now_minute = local.hour() * 60 + local.minute();
    let notes = of_device(db, device_id).await?;
    let rows: Vec<(i64, bool, i64, String)> = sqlx::query_as(
        "SELECT t.note_id, t.ticked, t.at_ms, t.received_at FROM parent_note_ticks t \
         JOIN parent_notes n ON n.id = t.note_id WHERE n.device_id = ? AND t.day = ?",
    )
    .bind(device_id)
    .bind(today.format("%Y-%m-%d").to_string())
    .fetch_all(db)
    .await?;
    let ticks: HashMap<i64, TickState> = rows
        .into_iter()
        .filter_map(|(note, ticked, at_ms, received)| {
            let tapped = DateTime::from_timestamp_millis(at_ms)?;
            let at = parse_db_utc(&received).map_or(tapped, |r| tapped.min(r));
            Some((note, TickState { ticked, at }))
        })
        .collect();
    let (tile, today_rows, later) = view(lang, &zone, &notes, &ticks, today, now_minute);
    let calendar_off = sqlx::query_scalar::<_, bool>(
        "SELECT calendar_on_home FROM device_policy WHERE device_id = ?",
    )
    .bind(device_id)
    .fetch_optional(db)
    .await?
    .is_some_and(|on| !on);
    let also: Vec<(i64, String)> = sqlx::query_as(
        "SELECT id, name FROM devices WHERE enrolled_at IS NOT NULL AND id != ? ORDER BY id",
    )
    .bind(device_id)
    .fetch_all(db)
    .await?;
    let flash = match query.get("done") {
        Some(code) if code.starts_with("notes_") => {
            let named = match query.get("phone").and_then(|p| p.parse::<i64>().ok()) {
                Some(phone) => {
                    sqlx::query_scalar::<_, String>("SELECT name FROM devices WHERE id = ?")
                        .bind(phone)
                        .fetch_optional(db)
                        .await?
                }
                None => None,
            };
            refusal_text(lang, code, named.as_deref().unwrap_or_default())
        }
        _ => None,
    };
    let days = (1..=7)
        .map(|d| {
            (
                d,
                t(lang, DAY_LETTER_KEYS[d as usize - 1]).to_string(),
                t(lang, &format!("settings.time_rules.weekday.{d}")).to_string(),
            )
        })
        .collect();
    Ok((
        tile,
        Sheet {
            today: today_rows,
            later,
            calendar_off,
            also,
            flash,
            days,
        },
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn contract() -> Value {
        serde_json::from_str(crate::contracts::contract!("core/parent_notes.json")).unwrap()
    }

    fn date(s: &str) -> NaiveDate {
        NaiveDate::parse_from_str(s, "%Y-%m-%d").unwrap()
    }

    fn one_off(id: i64, day: &str) -> Note {
        Note {
            id,
            text: format!("Lapp {id}"),
            day: Some(day.into()),
            weekdays: 0,
        }
    }

    fn weekly(id: i64, days: &[u32]) -> Note {
        Note {
            id,
            text: format!("Lapp {id}"),
            day: None,
            weekdays: days.iter().map(|d| 1i64 << (d - 1)).sum(),
        }
    }

    /// The contract's notes (`{id, text, date, days}`) as stored rows.
    fn notes_of(value: &Value) -> Vec<Note> {
        value
            .as_array()
            .unwrap()
            .iter()
            .map(|n| Note {
                id: n["id"].as_i64().unwrap(),
                text: n["text"].as_str().unwrap().into(),
                day: n["date"].as_str().map(String::from),
                weekdays: n["days"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|d| 1i64 << (d.as_u64().unwrap() - 1))
                    .sum(),
            })
            .collect()
    }

    /// D3: the calendar's cleaning at 40 code points.
    #[test]
    fn cleaning() {
        assert_eq!(
            crate::calendar::clean("  Gym\u{202E}tøy \n\t i\u{200B}dag ", TEXT_MAX),
            "Gymtøy idag"
        );
        let long = "æ".repeat(41);
        assert_eq!(crate::calendar::clean(&long, TEXT_MAX).chars().count(), 40);
        assert_eq!(crate::calendar::clean("\u{200B}\u{2066}", TEXT_MAX), "");
    }

    /// D5: a one-off on its date, a weekly note on its weekdays (bit 0 Monday).
    #[test]
    fn due_on() {
        // 2026-12-17 is a Thursday.
        let thu = date("2026-12-17");
        assert!(one_off(1, "2026-12-17").due_on(thu));
        assert!(!one_off(1, "2026-12-18").due_on(thu));
        assert!(weekly(2, &[2, 4]).due_on(thu));
        assert!(!weekly(2, &[2, 5]).due_on(thu));
        assert_eq!(weekly(3, &[7, 1]).iso_days(), vec![1, 7]);
        for case in contract()["due"].as_array().unwrap() {
            let notes = notes_of(&case["notes"]);
            let ids: Vec<i64> = notes
                .iter()
                .filter(|n| n.due_on(date(case["date"].as_str().unwrap())))
                .map(|n| n.id)
                .collect();
            let want: Vec<i64> = case["ids"]
                .as_array()
                .unwrap()
                .iter()
                .map(|i| i.as_i64().unwrap())
                .collect();
            assert_eq!(ids, want, "{}", case["case"]);
        }
    }

    /// D4: 5 a day across one-offs and weekly notes, 30 in all, a weekly add against each chosen day.
    #[test]
    fn caps() {
        let thu = date("2026-12-17");
        let mut notes: Vec<Note> = (1..=4).map(|i| one_off(i, "2026-12-17")).collect();
        assert_eq!(cap_check(&notes, NewNote::On(thu), thu), None);
        notes.push(weekly(5, &[4]));
        assert_eq!(
            cap_check(&notes, NewNote::On(thu), thu),
            Some(CapRefusal::DayFull)
        );
        assert_eq!(
            cap_check(&notes, NewNote::On(date("2026-12-18")), thu),
            None
        );
        // A weekly add counts each chosen weekday's weekly notes only.
        let weeklies: Vec<Note> = (1..=5).map(|i| weekly(i, &[2])).collect();
        assert_eq!(
            cap_check(&weeklies, NewNote::Weekly(weekday_bit(Weekday::Tue)), thu),
            Some(CapRefusal::DayFull)
        );
        assert_eq!(
            cap_check(
                &weeklies,
                NewNote::Weekly(weekday_bit(Weekday::Wed) | weekday_bit(Weekday::Thu)),
                thu
            ),
            None
        );
        assert_eq!(
            cap_check(&notes, NewNote::Weekly(weekday_bit(Weekday::Thu)), thu),
            None
        );
        // 30 in all; yesterday's one-offs don't count.
        let mut many: Vec<Note> = (1..=PHONE_MAX as i64)
            .map(|i| one_off(i, "2026-12-24"))
            .collect();
        assert_eq!(
            cap_check(&many, NewNote::On(date("2026-12-31")), thu),
            Some(CapRefusal::Full)
        );
        many[0] = one_off(1, "2026-12-16");
        assert_eq!(cap_check(&many, NewNote::On(date("2026-12-31")), thu), None);
    }

    /// D7: yesterday's one-offs kept, the day before not; weekly notes always; id order.
    #[test]
    fn policy_filter() {
        let thu = date("2026-12-17");
        let notes = vec![
            weekly(9, &[2, 4]),
            one_off(3, "2026-12-15"),
            one_off(4, "2026-12-16"),
            one_off(5, "2026-12-18"),
        ];
        let ids: Vec<i64> = policy_value(&notes, thu)["notes"]
            .as_array()
            .unwrap()
            .iter()
            .map(|n| n["id"].as_i64().unwrap())
            .collect();
        assert_eq!(ids, vec![4, 5, 9]);
        let c = contract();
        let policy = &c["policy"];
        let notes = notes_of(&policy["notes"]);
        assert_eq!(policy_value(&notes, date("2026-12-17")), *policy);
    }

    /// §10: "Hver tirsdag og torsdag" in both languages, "Hver dag" for all seven.
    #[test]
    fn repeat_lines() {
        assert_eq!(repeat_line(Lang::Nb, 0b1010), "Hver tirsdag og torsdag");
        assert_eq!(repeat_line(Lang::En, 0b1010), "Every Tuesday and Thursday");
        assert_eq!(
            repeat_line(Lang::Nb, 0b10101),
            "Hver mandag, onsdag og fredag"
        );
        assert_eq!(repeat_line(Lang::Nb, 0b10), "Hver tirsdag");
        assert_eq!(repeat_line(Lang::Nb, 0x7f), "Hver dag");
        assert_eq!(repeat_line(Lang::En, 0x7f), "Every day");
    }

    /// The contract's `refusals` and `limits`.
    #[test]
    fn the_contract() {
        let c = contract();
        let limits = &c["limits"];
        assert_eq!(limits["text_max"], TEXT_MAX);
        assert_eq!(limits["day_max"], DAY_MAX);
        assert_eq!(limits["phone_max"], PHONE_MAX);
        assert_eq!(limits["ticks_max"], TICKS_MAX);
        assert_eq!(limits["body_max"], BODY_LIMIT);
        assert_eq!(limits["from_minute"], FROM_MINUTE);
        // The worst-case policy: 30 notes of 40 four-byte characters stays under the stated bytes.
        let worst = &limits["worst_case_policy"];
        let text: String = "😀".repeat(TEXT_MAX);
        let notes: Vec<Note> = (1..=PHONE_MAX as i64)
            .map(|id| Note {
                id: 1_000_000 + id,
                text: text.clone(),
                day: None,
                weekdays: 0x7f,
            })
            .collect();
        let bytes = policy_value(&notes, date("2026-12-17")).to_string().len();
        assert!(
            bytes <= worst["bytes_max"].as_u64().unwrap() as usize,
            "{bytes}"
        );
        let refusals = &c["refusals"];
        let today = date(refusals["today"].as_str().unwrap());
        let notes = notes_of(&refusals["notes"]);
        let by_id: HashMap<i64, &Note> = notes.iter().map(|n| (n.id, n)).collect();
        for case in refusals["cases"].as_array().unwrap() {
            let got = check_tick(&case["tick"], &by_id, today).map_err(TickRefusal::wire);
            match case["reason"].as_str() {
                Some(reason) => assert_eq!(got.err(), Some(reason), "{}", case["case"]),
                None => assert!(got.is_ok(), "{}", case["case"]),
            }
        }
        // The post and the answer are the shapes the route takes and gives.
        assert!(c["post"]["ticks"].as_array().unwrap().len() <= TICKS_MAX);
        assert_eq!(
            c["answer"]["ticks"].as_array().unwrap().len(),
            c["post"]["ticks"].as_array().unwrap().len()
        );
    }
}
