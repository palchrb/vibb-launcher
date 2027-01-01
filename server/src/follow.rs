//! Design 167: Følg - a parent's live location for 10, 30 or 60 minutes. One session a phone at a time
//! (`location_follows`, migration 0197), served in the policy as `location_policy.follow {id, until_ms}` while it is
//! live and the mode isn't Off ([policy_follow]); the phone's fixes come in small batches through
//! `POST /api/devices/follow` (`handlers::follow::batch`), whose answer says whether the session is still on. The
//! session is state, not a command (D1): a missed nudge or a restart still converges at the next sync. Its fixes are
//! ordinary `device_locations` rows (through `zones::intake`, so Off stores none and the zones are judged as usual);
//! the rows themselves (no coordinates) go with the phone's location history and at Off's erase (`retention::prune`).
//! The Locate page's row and its `follow.json` poll read [state] and [View].

use chrono::{DateTime, Duration, Utc};
use serde::Serialize;

use crate::display_time::{Zone, parse_db_utc};
use crate::i18n::{Lang, t, t_params};
use crate::zones::instant;

/// The lengths a parent picks, in minutes (D12: no extend; a new session after the end).
pub const FOLLOW_MINUTES: [i64; 3] = [10, 30, 60];

/// The server takes a batch's fixes captured this long before the start and after the end (D7).
pub const WINDOW_SLACK_MINUTES: i64 = 1;

/// After the end, late fixes of the window are taken this long; then `over` with nothing stored (D7).
pub const LATE_HOURS: i64 = 24;

/// A batch's body at most (413 above), and its fixes at most (400 above).
pub const BODY_LIMIT: usize = 8 * 1024;
pub const MAX_FIXES: usize = 20;

/// No batch, or no fresh fix, for this long is worth a word (four batches, §4).
const QUIET_MINUTES: i64 = 2;

/// A `location_follows` row.
#[derive(sqlx::FromRow, Clone, Debug)]
pub struct Session {
    pub id: i64,
    pub started_at: String,
    pub until_at: String,
    pub ended_at: Option<String>,
    pub phone_seen_at: Option<String>,
}

impl Session {
    fn started(&self) -> Option<DateTime<Utc>> {
        parse_db_utc(&self.started_at)
    }

    pub fn until(&self) -> Option<DateTime<Utc>> {
        parse_db_utc(&self.until_at)
    }

    /// Live at `now`: not ended early and before its end by time.
    pub fn live(&self, now: DateTime<Utc>) -> bool {
        self.ended_at.is_none() && self.until().is_some_and(|until| until > now)
    }

    /// When it ended or ends: an early end, else the end by time.
    pub fn end(&self) -> Option<DateTime<Utc>> {
        let until = self.until()?;
        Some(
            self.ended_at
                .as_deref()
                .and_then(parse_db_utc)
                .map_or(until, |ended| ended.min(until)),
        )
    }

    /// The window a fix must be captured in ([WINDOW_SLACK_MINUTES] each side), as stored instants.
    pub fn window(&self) -> Option<(String, String)> {
        let slack = Duration::minutes(WINDOW_SLACK_MINUTES);
        Some((
            instant(self.started()? - slack),
            instant(self.end()? + slack),
        ))
    }
}

const SESSION_COLUMNS: &str = "id, started_at, until_at, ended_at, phone_seen_at";

/// The phone's live session at `now`, if any.
pub async fn live<'e, E: sqlx::SqliteExecutor<'e>>(
    db: E,
    device_id: i64,
    now: DateTime<Utc>,
) -> Result<Option<Session>, sqlx::Error> {
    sqlx::query_as::<_, Session>(&format!(
        "SELECT {SESSION_COLUMNS} FROM location_follows \
         WHERE device_id = ? AND ended_at IS NULL AND until_at > ? ORDER BY id DESC LIMIT 1"
    ))
    .bind(device_id)
    .bind(instant(now))
    .fetch_optional(db)
    .await
}

/// The phone's newest session, live or not.
pub async fn newest(db: &sqlx::SqlitePool, device_id: i64) -> Result<Option<Session>, sqlx::Error> {
    sqlx::query_as::<_, Session>(&format!(
        "SELECT {SESSION_COLUMNS} FROM location_follows WHERE device_id = ? ORDER BY id DESC LIMIT 1"
    ))
    .bind(device_id)
    .fetch_optional(db)
    .await
}

/// One of the phone's sessions by id (a batch names it); `None` for another phone's or an unknown one.
pub async fn of_device(
    db: &sqlx::SqlitePool,
    device_id: i64,
    id: i64,
) -> Result<Option<Session>, sqlx::Error> {
    sqlx::query_as::<_, Session>(&format!(
        "SELECT {SESSION_COLUMNS} FROM location_follows WHERE id = ? AND device_id = ?"
    ))
    .bind(id)
    .bind(device_id)
    .fetch_optional(db)
    .await
}

/// `location_policy.follow` (§3): absent (never `null`) unless a session is live and the mode isn't Off.
#[derive(Serialize, Clone, Debug, PartialEq, Eq)]
pub struct PolicyFollow {
    pub id: i64,
    pub until_ms: i64,
}

/// The policy's piece for the phone under `mode` at `now`.
pub async fn policy_follow(
    db: &sqlx::SqlitePool,
    device_id: i64,
    mode: &str,
    now: DateTime<Utc>,
) -> Result<Option<PolicyFollow>, sqlx::Error> {
    if mode == "off" {
        return Ok(None);
    }
    Ok(live(db, device_id, now).await?.and_then(|s| {
        s.until().map(|until| PolicyFollow {
            id: s.id,
            until_ms: until.timestamp_millis(),
        })
    }))
}

/// A start's outcome: a new session, or the live one it found (D12: two presses, one session).
pub enum Started {
    New(Session),
    Live,
}

/// Starts a session of `minutes` for the phone, in one conditional statement: while one is live nothing is inserted.
pub async fn start(
    db: &sqlx::SqlitePool,
    device_id: i64,
    minutes: i64,
    admin_id: i64,
    now: DateTime<Utc>,
) -> Result<Started, sqlx::Error> {
    let started = instant(now);
    let until = instant(now + Duration::minutes(minutes));
    let id: Option<i64> = sqlx::query_scalar(
        "INSERT INTO location_follows (device_id, started_at, until_at, admin_id) \
         SELECT ?1, ?2, ?3, ?4 WHERE NOT EXISTS (SELECT 1 FROM location_follows \
           WHERE device_id = ?1 AND ended_at IS NULL AND until_at > ?2) \
         RETURNING id",
    )
    .bind(device_id)
    .bind(&started)
    .bind(&until)
    .bind(admin_id)
    .fetch_optional(db)
    .await?;
    Ok(match id {
        Some(id) => Started::New(Session {
            id,
            started_at: started,
            until_at: until,
            ended_at: None,
            phone_seen_at: None,
        }),
        None => Started::Live,
    })
}

/// Ends the phone's live session early for `reason` (`stopped` by `admin_id`, or `location_off`); `Ok(false)` when
/// none was live.
pub async fn end_live(
    db: &sqlx::SqlitePool,
    device_id: i64,
    reason: &str,
    admin_id: Option<i64>,
    now: DateTime<Utc>,
) -> Result<bool, sqlx::Error> {
    let now = instant(now);
    let done = sqlx::query(
        "UPDATE location_follows SET ended_at = ?1, end_reason = ?2, stopped_by = ?3 \
         WHERE device_id = ?4 AND ended_at IS NULL AND until_at > ?1",
    )
    .bind(&now)
    .bind(reason)
    .bind(admin_id)
    .bind(device_id)
    .execute(db)
    .await?;
    Ok(done.rows_affected() > 0)
}

/// A batch came for a live session at `now`: the phone is there (and, with `searching`, has no fix).
pub async fn mark_seen(
    db: &sqlx::SqlitePool,
    id: i64,
    searching: bool,
    now: DateTime<Utc>,
) -> Result<(), sqlx::Error> {
    let now = instant(now);
    sqlx::query(
        "UPDATE location_follows SET phone_seen_at = ?1, \
         searching_at = CASE WHEN ?2 THEN ?1 ELSE searching_at END WHERE id = ?3",
    )
    .bind(&now)
    .bind(searching)
    .bind(id)
    .execute(db)
    .await?;
    Ok(())
}

/// The row's state (§4), pure: `none` without a session, `over` once it isn't live; then by the last batch and the
/// newest fix (`fix`, with whether it lies in the session's window).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum State {
    /// No batch yet, under [QUIET_MINUTES] since the start.
    Waiting,
    /// No batch yet, [QUIET_MINUTES] or more.
    NoAnswer,
    /// Batches, no fix of the session yet, under [QUIET_MINUTES] since the start.
    Searching,
    /// A fix and a batch, both under [QUIET_MINUTES] old.
    Live,
    /// Else: the newest fix or the last batch [QUIET_MINUTES] old or more.
    Stale,
    Over,
    None,
}

impl State {
    pub fn wire(self) -> &'static str {
        match self {
            State::Waiting => "waiting",
            State::NoAnswer => "no_answer",
            State::Searching => "searching",
            State::Live => "live",
            State::Stale => "stale",
            State::Over => "over",
            State::None => "none",
        }
    }

    /// The row is drawn in its live form.
    pub fn running(self) -> bool {
        !matches!(self, State::Over | State::None)
    }
}

/// The state of `session` at `now`, with the phone's newest fix (`fix`: its time and whether it is in the window).
pub fn state(
    session: Option<&Session>,
    fix: Option<(DateTime<Utc>, bool)>,
    now: DateTime<Utc>,
) -> State {
    let Some(session) = session else {
        return State::None;
    };
    if !session.live(now) {
        return State::Over;
    }
    let quiet = Duration::minutes(QUIET_MINUTES);
    let early = session
        .started()
        .is_none_or(|started| now - started < quiet);
    let Some(seen) = session.phone_seen_at.as_deref().and_then(parse_db_utc) else {
        return if early {
            State::Waiting
        } else {
            State::NoAnswer
        };
    };
    match fix.filter(|(_, in_window)| *in_window) {
        None if early => State::Searching,
        Some((at, _)) if now - at < quiet && now - seen < quiet => State::Live,
        _ => State::Stale,
    }
}

/// The row's words (§7) for `state`: `left` the time left ("24 min left"), `line` the state's own line (empty while
/// live), `orange` when it is something wrong. Every word the server's, in the reader's language.
#[derive(Serialize, Clone, Debug, PartialEq, Eq)]
pub struct View {
    pub state: &'static str,
    pub line: String,
    pub orange: bool,
    pub left: String,
}

/// "24 min left", "Under 1 min left" - the minutes rounded, so a fresh 30 min reads as 30.
pub fn left_words(lang: Lang, until: DateTime<Utc>, now: DateTime<Utc>) -> String {
    let seconds = (until - now).num_seconds();
    if seconds < 60 {
        return t(lang, "locate.follow.left_under").to_string();
    }
    let minutes = ((seconds + 30) / 60).max(1);
    t_params(lang, "locate.follow.left", &[("n", &minutes.to_string())])
}

/// The view of `state` for `session`, the newest fix's time `fix` and the reader's `zone`.
pub fn view(
    state: State,
    session: Option<&Session>,
    fix: Option<DateTime<Utc>>,
    zone: &Zone,
    now: DateTime<Utc>,
) -> View {
    let lang = zone.lang();
    let left = match (state.running(), session.and_then(Session::until)) {
        (true, Some(until)) => left_words(lang, until, now),
        _ => String::new(),
    };
    let (line, orange) = match state {
        State::Waiting => (t(lang, "locate.follow.waiting").to_string(), false),
        State::Searching => (t(lang, "locate.follow.searching").to_string(), false),
        State::NoAnswer => (t(lang, "locate.follow.no_answer").to_string(), true),
        State::Stale => match fix {
            Some(at) => (
                t_params(lang, "locate.follow.last", &[("time", &zone.clock(at))]),
                true,
            ),
            None => (t(lang, "locate.follow.searching").to_string(), true),
        },
        State::Live | State::Over | State::None => (String::new(), false),
    };
    View {
        state: state.wire(),
        line,
        orange,
        left,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn at(text: &str) -> DateTime<Utc> {
        parse_db_utc(text).unwrap()
    }

    fn session(seen: Option<&str>) -> Session {
        Session {
            id: 41,
            started_at: "2027-01-01T12:00:00.000Z".into(),
            until_at: "2027-01-01T12:30:00.000Z".into(),
            ended_at: None,
            phone_seen_at: seen.map(str::to_string),
        }
    }

    /// Each state at its edge (§4): the 2 min are four batches.
    #[test]
    fn the_states_at_their_edges() {
        let s = session(None);
        assert_eq!(state(None, None, at("2027-01-01T12:01:00Z")), State::None);
        assert_eq!(
            state(Some(&s), None, at("2027-01-01T12:01:59Z")),
            State::Waiting
        );
        assert_eq!(
            state(Some(&s), None, at("2027-01-01T12:02:00Z")),
            State::NoAnswer
        );
        let seen = session(Some("2027-01-01T12:00:40.000Z"));
        assert_eq!(
            state(Some(&seen), None, at("2027-01-01T12:01:00Z")),
            State::Searching
        );
        // A fix from before the session isn't one of it: still searching, then stale with it.
        let before = Some((at("2027-01-01T11:00:00Z"), false));
        assert_eq!(
            state(Some(&seen), before, at("2027-01-01T12:01:00Z")),
            State::Searching
        );
        assert_eq!(
            state(Some(&seen), before, at("2027-01-01T12:02:00Z")),
            State::Stale
        );
        let fix = Some((at("2027-01-01T12:00:35Z"), true));
        assert_eq!(
            state(Some(&seen), fix, at("2027-01-01T12:02:34Z")),
            State::Live
        );
        // The fix 2 min old, or the last batch.
        assert_eq!(
            state(Some(&seen), fix, at("2027-01-01T12:02:35Z")),
            State::Stale
        );
        let newer = Some((at("2027-01-01T12:02:30Z"), true));
        assert_eq!(
            state(Some(&seen), newer, at("2027-01-01T12:02:40Z")),
            State::Stale
        );
        assert_eq!(
            state(Some(&seen), newer, at("2027-01-01T12:30:00Z")),
            State::Over
        );
        let mut stopped = seen.clone();
        stopped.ended_at = Some("2027-01-01T12:05:00.000Z".into());
        assert_eq!(
            state(Some(&stopped), newer, at("2027-01-01T12:04:00Z")),
            State::Over
        );
        assert_eq!(stopped.end(), Some(at("2027-01-01T12:05:00Z")));
        assert_eq!(
            stopped.window(),
            Some((
                "2027-01-01T11:59:00.000Z".to_string(),
                "2027-01-01T12:06:00.000Z".to_string()
            ))
        );
    }

    #[test]
    fn the_words() {
        let zone = Zone::from_setting("UTC").in_lang(Lang::En);
        let s = session(Some("2027-01-01T12:00:40.000Z"));
        let now = at("2027-01-01T12:06:00Z");
        let stale = view(
            State::Stale,
            Some(&s),
            Some(at("2027-01-01T12:02:00Z")),
            &zone,
            now,
        );
        assert_eq!(stale.left, "24 min left");
        assert!(stale.orange);
        assert_eq!(stale.line, "Last position 12:02");
        assert_eq!(view(State::Live, Some(&s), None, &zone, now).line, "");
        assert_eq!(
            left_words(
                Lang::En,
                at("2027-01-01T12:30:00Z"),
                at("2027-01-01T12:29:01Z")
            ),
            "Under 1 min left"
        );
        assert_eq!(
            left_words(
                Lang::En,
                at("2027-01-01T12:30:00Z"),
                at("2027-01-01T12:00:00.5Z")
            ),
            "30 min left"
        );
        assert_eq!(view(State::Over, Some(&s), None, &zone, now).left, "");
    }
}
