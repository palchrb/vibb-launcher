//! Calls & Contacts (`/devices/{id}/calls`, design 02-calls.md 3.3, rebuilt in design 31 step 8):
//! the phone's call switches (one form, `/calls/settings`), its contacts (from the global
//! `contacts` address book, one form per contact) and Add Contact. Every write runs in a
//! transaction, answers 500 on a database error (nothing half-written) and nudges the phone. The
//! launcher gets all of this as `PolicyResponse.call_policy` (`device_api::build_policy`). The
//! global default country code is on Settings › Phone Setup (`handlers::settings`).
//!
//! Where the forms return (design 31 §5.1): the switches to their group (`#settings`), a contact's
//! forms to its row, open (`?open=<id>#contact-<id>`),
//! Add Contact to the new row, Remove Contact… to `#contacts`. A refusal renders the page (400)
//! with that form open, what was typed and the reason under the field; a contact that is already
//! gone (a second tap, another tab) returns to `#contacts`, saying so when something wasn't saved.

use std::collections::HashMap;

use askama::Template;
use axum::Form;
use axum::extract::{Multipart, Path, Query, State};
use axum::http::{StatusCode, header};
use axum::response::{Html, IntoResponse, Redirect, Response};
use chrono::{DateTime, Utc};

use crate::AppState;
use crate::display_time::{Zone, parse_db_utc};
use crate::emergency;
use crate::handlers::calls_form::{self, Subs, Way};
use crate::handlers::device_api::device_contacts;
use crate::handlers::device_pages::Note;
use crate::i18n::{Lang, Words, t, t_params};
use crate::lock_glance::ELEMENT_X;
use crate::models::{CHANNEL_MODES, Device, DevicePolicy, MESSAGE_APPS};
use crate::phone;
use crate::photos;
use crate::sms;

/// Parent-facing names for `MESSAGE_APPS`, same order.
const MESSAGE_APP_LABELS: [&str; 4] = ["No message button", "SMS", "Element X", "Signal / Molly"];

/// How long after a change to `calls_mode` or `sms_mode` an older status report counts as "waiting for the
/// phone" rather than as the phone's real state (QA 09 #5).
const ROLES_PENDING_SECS: i64 = 5 * 60;
/// The calls page reloads itself (`static/auto-reload.js`) for this long while it waits.
const ROLES_REFRESH_SECS: i64 = 2 * 60;

/// Design 77 §8.5's path 2 (code QA M1): Google's web form that deregisters a number from RCS chat features, for a
/// phone whose Messages app is already hidden. It texts the number a code - that message is held, so the parent lets
/// its sender in under "Meldinger som venter".
const RCS_FORM_URL: &str = "https://messages.google.com/disable-chat";
const RCS_FORM_LABEL: &str = "messages.google.com/disable-chat";

struct SelectOption {
    value: String,
    label: String,
    selected: bool,
}

fn message_app_options(
    lang: Lang,
    current: Option<&str>,
    with_default: Option<&str>,
) -> Vec<SelectOption> {
    // "No message button" is a word; the others are the apps' names.
    let label_of = |label: &'static str| {
        if label == MESSAGE_APP_LABELS[0] {
            t(lang, "device.calls.no_message_button")
        } else {
            label
        }
    };
    let mut options = Vec::new();
    if let Some(default) = with_default {
        let label = MESSAGE_APPS
            .iter()
            .position(|app| *app == default)
            .map(|i| label_of(MESSAGE_APP_LABELS[i]))
            .unwrap_or(default);
        options.push(SelectOption {
            value: String::new(),
            label: t_params(lang, "device.calls.phone_default", &[("app", label)]),
            selected: current.is_none(),
        });
    }
    for (value, label) in MESSAGE_APPS.iter().zip(MESSAGE_APP_LABELS) {
        options.push(SelectOption {
            value: value.to_string(),
            label: label_of(label).to_string(),
            selected: current == Some(*value),
        });
    }
    options
}

/// One contact's row and form (design 80): the four plain choices, the contact's "Avansert" with the one-way
/// switches, the Message button and the Matrix ID, the photo and Remove.
struct ContactView {
    id: i64,
    name: String,
    number: String,
    inbound: bool,
    outbound: bool,
    show_on_home: bool,
    /// Design 77 D3: the texts' switches, independent of the call ones.
    sms_in: bool,
    sms_out: bool,
    mms: bool,
    /// Design 80 D3/D4: each channel's main row - a two-way switch, or "Tilpasset" while its directions differ.
    calls: Way,
    texts: Way,
    /// An emergency number: its texts row is "{kid} kan sende melding til {contact}" (`sms_out` alone), and
    /// "Kan sende melding til" in Avansert shows disabled, with why (QA R2-H1).
    texts_in_refused: bool,
    /// D1: what a switch doesn't do in the phone's present channel modes.
    subs: Subs,
    /// D2: `[contact calls kid, kid calls contact, contact texts kid, kid texts contact]`.
    one_way: [String; 4],
    message_options: Vec<SelectOption>,
    message_address: String,
    /// The Matrix ID as stored when the page was made (`message_address_shown`): a save sending it unchanged keeps
    /// the contact's, whatever another page saved meanwhile.
    address_shown: String,
    /// D2 (M6): the Matrix ID shows while the button opens Element X or one is stored, with its note: "Mangler
    /// Matrix-ID" (orange) or "Brukes når knappen åpner Element X".
    show_matrix: bool,
    matrix_note: Option<(&'static str, bool)>,
    /// D2: the contact's Avansert is drawn open, and what its row says while closed.
    adv_open: bool,
    adv_value: Option<String>,
    /// SHA-256 of the contact's photo (shown via `/contact-photos/{hash}`).
    photo: Option<String>,
    /// Its kept original's SHA-256 and the view the square was cut at (migration 0123): "Adjust crop" opens
    /// `/contact-photos/original/{hash}` there. `None` for a photo stored before it (the square is refined).
    original: Option<(String, String)>,
    initial: String,
    /// The avatar's photo: never for an emergency number (the phone shows the number on its red disc).
    avatar_photo: Option<String>,
    /// The placeholder avatar's colour class (`avatar-c0`..`avatar-c5`, `avatar-c-emergency`): the launcher's rule.
    tone: &'static str,
    /// D6: the row's value ("Anrop og meldinger", "Anrop inn") and its second line ("Melding inn · Hjem").
    summary: String,
    second: Option<String>,
    /// The row's form is open (`?open=`, or a refusal in it).
    open: bool,
    /// A refusal under a field: `message_address` or `photo`, and why.
    error: Option<(&'static str, String)>,
}

/// The launcher's letter-avatar palette (`HomeModel.kt`'s `AVATAR_PALETTE`, in order), picked by
/// `floorMod(contact id, 6)`: the PWA's `.avatar-c0`..`.avatar-c5` in `static/style.css` and the emergency one are
/// the same colours (`tests::calls_simpler::the_avatar_palette_is_the_launchers`). The id is the policy's contact id.
pub(crate) const AVATAR_TONES: [&str; 6] = [
    "avatar-c0",
    "avatar-c1",
    "avatar-c2",
    "avatar-c3",
    "avatar-c4",
    "avatar-c5",
];

/// A contact's avatar class: the emergency red for an emergency number, else the palette's by contact id.
pub(crate) fn avatar_tone(contact_id: i64, emergency: bool) -> &'static str {
    if emergency {
        "avatar-c-emergency"
    } else {
        AVATAR_TONES[contact_id.rem_euclid(AVATAR_TONES.len() as i64) as usize]
    }
}

/// First letter of a name, upper-cased, for the placeholder avatar.
pub(crate) fn initial_of(name: &str) -> String {
    name.trim()
        .chars()
        .next()
        .map(|c| c.to_uppercase().collect())
        .unwrap_or_else(|| "?".to_string())
}

/// What a contact's form shows besides its switches: the closed row, the sub-lines, the Avansert row (design 80 D1,
/// D2, D6). Called again when a refusal redraws the form from what was sent.
impl ContactView {
    fn derive(
        &mut self,
        lang: Lang,
        policy: &DevicePolicy,
        kid: &str,
        app: Option<&str>,
        more: bool,
    ) {
        // N6: an emergency number's texts are `sms_out` alone.
        let texts_pair = if self.texts_in_refused {
            (self.sms_out, self.sms_out)
        } else {
            (self.sms_in, self.sms_out)
        };
        self.calls = Way::of((self.inbound, self.outbound));
        self.texts = Way::of(texts_pair);
        let (summary, second) = calls_form::contact_row(
            lang,
            (self.inbound, self.outbound),
            texts_pair,
            self.show_on_home,
            self.mms,
        );
        self.summary = summary;
        self.second = second;
        self.subs = calls_form::subs(
            lang,
            &policy.calls_mode,
            &policy.sms_mode,
            kid,
            (self.name.as_str(), self.name.as_str()),
            self.outbound,
            texts_pair.0 || texts_pair.1,
        );
        self.one_way =
            calls_form::one_way_labels(lang, kid, (self.name.as_str(), self.name.as_str()));
        let element = app.unwrap_or(&policy.default_message_app) == "element";
        let stored = !self.message_address.is_empty();
        self.show_matrix = element || stored;
        self.matrix_note = if element && !stored {
            Some(("device.calls.matrix_missing", true))
        } else if stored && !element {
            Some(("device.calls.matrix_unused", false))
        } else {
            None
        };
        let custom = self.calls.is_custom() || self.texts.is_custom();
        self.adv_value = if custom {
            Some(t(lang, "device.calls.custom").to_string())
        } else if let Some(app) = app {
            MESSAGE_APPS
                .iter()
                .position(|known| *known == app)
                .map(|i| match i {
                    0 => t(lang, "device.calls.no_message_button").to_string(),
                    _ => MESSAGE_APP_LABELS[i].to_string(),
                })
        } else if stored {
            Some(t(lang, "device.calls.matrix_stored").to_string())
        } else {
            None
        };
        let refused_here = self
            .error
            .as_ref()
            .is_some_and(|(field, _)| *field == "message_address");
        self.adv_open = custom || (element && !stored) || more || refused_here;
    }
}

/// Design 80 D5: Add Contact's switches - the four plain choices and its Avansert's one-way switches, "Kontakten" in
/// the words until the contact has a name.
struct AddView {
    inbound: bool,
    outbound: bool,
    home: bool,
    sms_in: bool,
    sms_out: bool,
    mms: bool,
    calls: Way,
    texts: Way,
    subs: Subs,
    one_way: [String; 4],
    /// Its Avansert is drawn open: a channel is "Tilpasset", or a refused form had it open (`more`).
    adv_open: bool,
    /// The Message button and the Matrix ID, as in a saved contact's Avansert (one form, one save).
    message_options: Vec<SelectOption>,
    message_address: String,
}

impl AddView {
    /// `switches`: `[inbound, outbound, show_on_home, sms_in, sms_out, mms]`.
    fn new(
        lang: Lang,
        policy: &DevicePolicy,
        kid: &str,
        switches: [bool; 6],
        sent: Option<&HashMap<String, String>>,
    ) -> Self {
        let [inbound, outbound, home, sms_in, sms_out, mms] = switches;
        let contact = (
            t(lang, "device.calls.the_contact"),
            t(lang, "device.calls.the_contact_inner"),
        );
        let (calls, texts) = (Way::of((inbound, outbound)), Way::of((sms_in, sms_out)));
        AddView {
            inbound,
            outbound,
            home,
            sms_in,
            sms_out,
            mms,
            calls,
            texts,
            subs: calls_form::subs(
                lang,
                &policy.calls_mode,
                &policy.sms_mode,
                kid,
                contact,
                outbound,
                sms_in || sms_out,
            ),
            one_way: calls_form::one_way_labels(lang, kid, contact),
            adv_open: calls.is_custom()
                || texts.is_custom()
                || sent.is_some_and(|f| f.get("more").is_some_and(|m| m == "1"))
                || sent.is_some_and(|f| {
                    f.get("message_app").is_some_and(|a| !a.is_empty())
                        || f.get("message_address")
                            .is_some_and(|a| !a.trim().is_empty())
                }),
            message_options: message_app_options(
                lang,
                sent.and_then(|f| f.get("message_app"))
                    .map(String::as_str)
                    .filter(|app| !app.is_empty()),
                Some(&policy.default_message_app),
            ),
            message_address: sent
                .and_then(|f| f.get("message_address"))
                .map(|a| a.trim().to_string())
                .unwrap_or_default(),
        }
    }
}

#[derive(Template)]
#[template(path = "device_calls.html")]
struct DeviceCallsTemplate {
    lang: Lang,
    /// The phone's small picture on the band (design 84, `band::phone`).
    who: crate::handlers::devices::BandAvatar,
    title: String,
    device: Device,
    /// Design 77 D2: the two channel rows, calls first.
    channels: Vec<ChannelRow>,
    default_message_options: Vec<SelectOption>,
    contacts: Vec<ContactView>,
    default_country_code: String,
    /// The call report's problems, as orange rows above the groups.
    warnings: Vec<Note>,
    /// Design 114 §5.4: the call filter and the full-screen notifications, at the channels (`#settings`).
    setup_warnings: crate::setup_status::Warnings,
    /// The rest of the report (waiting for the phone, the call-screening role): rows in Settings.
    notes: Vec<Note>,
    /// Reload (`static/auto-reload.js`) while the phone confirms a change.
    auto_refresh: bool,
    /// The Contacts group's line (`?notice=`, a contact that is gone).
    contacts_notice: Option<&'static str>,
    /// Add Contact is open (a refusal), with what was typed and the field's reason.
    add_open: bool,
    add_name: String,
    add_number: String,
    add_error: Option<(&'static str, String)>,
    /// Add Contact's switches (design 77 R2-M1, design 80 D5): all on for a new contact, only "Kontakten kan sende
    /// melding til" for "Opprett kontakt…" from a held message, §14's from a kid's request.
    add: AddView,
    /// Design 77 §14: Add Contact came from the kid's request - its id (sent back as `request`) and the Matrix ID the
    /// kid suggested, shown with its own "Bruk Matrix-ID-en" ([Self::use_matrix], unticked until the parent ticks it);
    /// a family contact's kept name (QA M1) and a short number's cost warning (QA L3).
    add_request: Option<crate::handlers::contact_requests::Prefill>,
    /// From a request: the family contact's name the number in the field already has (kept on save), and whether that
    /// number is a short one (QA M1/L3, judged by the field's number, as the save judges it).
    add_kept: Option<String>,
    add_short: bool,
    use_matrix: bool,
    /// Design 77 §14: the "Forespørsler" card's rows.
    requests: Vec<crate::handlers::contact_requests::RequestView>,
    /// The requests card's line (`?notice=`).
    requests_notice: Option<&'static str>,
    /// Design 77 step 4: "Meldinger som venter", the blocked list, the names, the SMS settings.
    sms: crate::handlers::calls_sms::SmsPage,
    /// The waiting card's line (`?notice=`).
    held_notice: Option<&'static str>,
    /// Design 83: the questions about MMS addresses under it, and the answered ones in "Bildeadresser" at the foot.
    mmsc: crate::handlers::calls_mmsc::MmscPage,
    /// The questions' line (`?notice=`).
    mmsc_notice: Option<&'static str>,
    /// "Bildeadresser" is drawn open (`?mmsc=1`: its forms and an answered question return there).
    mmsc_open: bool,
    /// The names list is full (D17: 50): Add Name is not offered.
    names_full: bool,
    /// Add Name is open (a refusal), with what was typed and why.
    name_add_open: bool,
    name_add_value: String,
    name_add_error: Option<&'static str>,
    /// The family's contacts not on this phone (`id`, "name · number"), for "Add from the family".
    family: Vec<(i64, String)>,
    /// Design 73: the emergency menu's rows, in order.
    emergency: Vec<EmergencyRow>,
    /// Room for another number (at most `emergency::MAX_ENTRIES`).
    emergency_can_add: bool,
    /// The suggestions not on the list yet: `(number, name)`.
    emergency_suggestions: Vec<(&'static str, &'static str)>,
    /// The group's line (`?notice=`): a number kept or already gone.
    emergency_notice: Option<&'static str>,
    /// Add Number is open (a refusal), with what was typed and the field's reason.
    emergency_add_open: bool,
    emergency_add_number: String,
    emergency_add_name: String,
    emergency_add_error: Option<(&'static str, String)>,
    /// Design 77 §8.5's path 2: Google's form that turns a number's chat features off, the RCS line's ⓘ link.
    rcs_form_url: &'static str,
    rcs_form_label: &'static str,
    /// Design 80 D8: the page's Avansert is drawn open (`?advanced=1`, or a refusal or notice inside it).
    advanced_open: bool,
    /// Its row's lines: "Nødmeny: 112, 113", the orange count of menu numbers that follow the call rules,
    /// "Meldingsknapp: SMS · 1 avsendernavn · …".
    adv_emergency: String,
    adv_emergency_warn: Option<String>,
    adv_messages: String,
    /// D7/D8 (M5): SMS is managed, group texts are on and the phone's number is missing - a quiet line under SMS and
    /// an orange one on Avansert's row.
    number_line: bool,
    /// D7 (M4): the RCS step's time under SMS is over - its row "Chatfunksjoner (RCS)" is in Avansert.
    rcs_in_advanced: bool,
    /// The "Meldinger" settings' line (`?notice=`).
    sms_notice: Option<&'static str>,
}
crate::i18n::words!(DeviceCallsTemplate);

impl DeviceCallsTemplate {
    /// Add Contact's name field was refused (its error line describes the field, not the kept-name hint).
    fn name_refused(&self) -> bool {
        self.add_error
            .as_ref()
            .is_some_and(|(field, _)| *field == "name")
    }
}

/// One channel's row (design 77 D2): its form name (`calls_mode`/`sms_mode`), label, the segmented control's three
/// choices and the chosen state's sentence (design 113: read only by the calls ⓘ, no sub-line under the row).
struct ChannelRow {
    name: &'static str,
    label: &'static str,
    options: Vec<Segment>,
    sub: &'static str,
    /// SMS's RCS step (§8.5): "Før du velger Styrt av Vibb: slå av chatfunksjoner i Meldinger" before it is chosen,
    /// "Slå av chatfunksjoner i Meldinger hvis du ikke har gjort det" under it for 14 days (design 80 D7); with an ⓘ
    /// that links Google's form.
    extra: Option<&'static str>,
    /// SMS is managed: the ⓘ leads with Google's form (Messages is hidden then).
    extra_managed: bool,
}

/// One choice of a segmented control (design 77 D2, the look of the phone switcher's segments): a radio, its short
/// label and a quiet note under it (none since design 113 dropped "anbefalt"; the template keeps the slot).
struct Segment {
    value: &'static str,
    label: &'static str,
    note: Option<&'static str>,
    selected: bool,
}

/// D2's three choices and the sentence of `mode` for the calls channel (`sms` false) or SMS.
fn channel_row(lang: Lang, sms: bool, mode: &str, rcs_recent: bool) -> ChannelRow {
    let options = CHANNEL_MODES
        .iter()
        .map(|value| {
            let key = match *value {
                "off" => "device.calls.mode.off",
                "managed" => "device.calls.mode.managed",
                _ => "device.calls.mode.unmanaged",
            };
            Segment {
                value,
                label: t(lang, key),
                note: None,
                selected: *value == mode,
            }
        })
        .collect();
    let (name, label, sub) = match (sms, mode) {
        (false, "managed") => (
            "calls_mode",
            "device.calls.channel.calls",
            "device.calls.channel.calls_managed",
        ),
        (false, "unmanaged") => (
            "calls_mode",
            "device.calls.channel.calls",
            "device.calls.channel.calls_unmanaged",
        ),
        (false, _) => (
            "calls_mode",
            "device.calls.channel.calls",
            "device.calls.channel.calls_off",
        ),
        (true, "managed") => (
            "sms_mode",
            "device.calls.channel.sms",
            "device.calls.channel.sms_managed",
        ),
        (true, "unmanaged") => (
            "sms_mode",
            "device.calls.channel.sms",
            "device.calls.channel.sms_unmanaged",
        ),
        (true, _) => (
            "sms_mode",
            "device.calls.channel.sms",
            "device.calls.channel.sms_off",
        ),
    };
    ChannelRow {
        name,
        label: t(lang, label),
        options,
        sub: t(lang, sub),
        // §8.5 (code QA M1): the step is shown before the switch, while Messages is still visible (SMS "Ikke styrt"
        // or "Av"); design 80 D7 (M4): under it for 14 days after the last
        // channel change ("… hvis du ikke har gjort det", its ⓘ leading with Google's form), then in Avansert.
        extra: match (sms, mode) {
            (false, _) => None,
            (true, "managed") if rcs_recent => Some(t(lang, "device.calls.channel.sms_rcs")),
            (true, "managed") => None,
            (true, _) => Some(t(lang, "device.calls.channel.sms_rcs_before")),
        },
        extra_managed: sms && mode == "managed",
    }
}

/// Design 80 D7 (M4): how long after the last channel change (`roles_changed_at`) the RCS step stays under SMS.
const RCS_ON_VIEW_DAYS: i64 = 14;

/// Whether the RCS step is still on view under SMS: the last channel change is under [RCS_ON_VIEW_DAYS] old.
fn rcs_recent(policy: &DevicePolicy, now: DateTime<Utc>) -> bool {
    policy
        .roles_changed_at
        .as_deref()
        .and_then(parse_db_utc)
        .is_some_and(|changed| now - changed < chrono::Duration::days(RCS_ON_VIEW_DAYS))
}

/// One row of the emergency menu (design 73).
struct EmergencyRow {
    /// `None` for the default 112 nothing has stored yet (alone, so it has no buttons).
    id: Option<i64>,
    number: String,
    /// The parent's name; for an emergency number without one, "Emergency number".
    name: String,
    /// The sub-line's word key, only on a number that isn't an emergency number (orange, design 113); `warn` the same.
    sub: Option<&'static str>,
    warn: bool,
    /// A second line: on a managed phone, a non-emergency number that isn't an outbound phone-book contact (the
    /// phone dims it).
    extra: Option<&'static str>,
    first: bool,
    last: bool,
    removable: bool,
}

impl EmergencyRow {
    fn anchor(&self) -> String {
        match self.id {
            Some(id) => format!("emergency-{id}"),
            None => "emergency-default".to_string(),
        }
    }
}

/// `phone_book`: the outbound contacts' numbers while calls are managed, `None` while they aren't.
fn emergency_rows(
    lang: Lang,
    menu: &[emergency::MenuEntry],
    cc: &str,
    phone_book: Option<&[String]>,
) -> Vec<EmergencyRow> {
    menu.iter()
        .enumerate()
        .map(|(i, e)| {
            let real = emergency::is_emergency(&e.number, cc);
            let name = if e.name.is_empty() && real {
                t(lang, "device.emergency.default_name").to_string()
            } else {
                e.name.clone()
            };
            EmergencyRow {
                id: e.id,
                number: e.number.clone(),
                name,
                sub: (!real).then_some("device.emergency.not_emergency"),
                warn: !real,
                extra: phone_book
                    .filter(|book| !real && !book.contains(&e.number))
                    .map(|_| "device.emergency.not_in_phone_book"),
                first: i == 0,
                last: i + 1 == menu.len(),
                removable: e.id.is_some() && emergency::can_remove(menu, i, cc),
            }
        })
        .collect()
}

/// What a request shows besides the stored state: an open contact, a notice, a refusal.
#[derive(Default)]
pub(super) struct Shown<'a> {
    /// `?open=<contact id>`: that contact's form is open.
    pub(super) open: Option<i64>,
    /// `&more=<contact id>` (design 80 D9): that contact's Avansert was open when its form was saved.
    pub(super) more: Option<i64>,
    /// `?advanced=1` (design 80 D9): the page's Avansert is drawn open - its forms return there.
    pub(super) advanced: bool,
    /// `?notice=` for the "Meldinger" settings in the page's Avansert ("Bruk dette nummeret" on a changed report).
    pub(super) sms_notice: Option<&'static str>,
    /// `?notice=` for the Contacts group.
    pub(super) notice: Option<&'static str>,
    /// A refused Add Contact: the name and number typed, the field and why.
    pub(super) add: Option<(&'a str, &'a str, &'static str, String)>,
    /// What a refused Add Contact sent (its switches are shown again), when it had them.
    pub(super) add_sent: Option<&'a HashMap<String, String>>,
    /// Design 77 "Opprett kontakt…" (`?add_number=`): Add Contact open with the held number, only "Kan sende
    /// melding til" on (R2-M1).
    pub(super) add_held: Option<&'a str>,
    /// Design 77 §14 "Legg til…" (`?request=<id>`): Add Contact open with the kid's request - its name and number,
    /// §14's switches, the Matrix ID behind its unticked "Bruk Matrix-ID-en".
    pub(super) add_request: Option<&'a str>,
    /// `?notice=` for the requests card.
    pub(super) requests_notice: Option<&'static str>,
    /// `?notice=` for "Meldinger som venter".
    pub(super) held_notice: Option<&'static str>,
    /// `?notice=` for the questions about MMS addresses (design 83).
    pub(super) mmsc_notice: Option<&'static str>,
    /// `?mmsc=1`: "Bildeadresser" is drawn open.
    pub(super) mmsc: bool,
    /// A refused SMS settings save.
    pub(super) sms: Option<crate::handlers::calls_sms::SmsRefusal<'a>>,
    /// A refused Add Name: what was typed and why.
    pub(super) name_add: Option<(&'a str, &'static str)>,
    /// A refused contact save or photo.
    pub(super) contact: Option<ContactRefusal<'a>>,
    /// `?notice=` for the emergency menu.
    pub(super) emergency_notice: Option<&'static str>,
    /// A refused Add Number: the number and name typed, the field and why.
    pub(super) emergency_add: Option<(&'a str, &'a str, &'static str, String)>,
}

/// `?notice=` codes for the emergency menu.
fn emergency_notice(lang: Lang, code: &str) -> Option<&'static str> {
    match code {
        "emergency_kept" => Some(t(lang, "device.emergency.kept")),
        "emergency_gone" => Some(t(lang, "device.emergency.gone")),
        _ => None,
    }
}

/// A refused contact save or photo: the contact, the field and why, and the form it sent (`None`
/// for a photo), whose values the row shows again.
pub(super) struct ContactRefusal<'a> {
    id: i64,
    field: &'static str,
    why: String,
    sent: Option<&'a HashMap<String, String>>,
    /// The two channels resolved from what was sent (design 80 D3, L2): the redraw shows them, never the raw pairs.
    pairs: Option<((bool, bool), (bool, bool))>,
}

/// `?notice=` codes for the Contacts group.
fn contacts_notice(lang: Lang, code: &str) -> Option<&'static str> {
    match code {
        "contact_gone" => Some(t(lang, "device.calls.contact_gone")),
        _ => None,
    }
}

pub async fn show_calls(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    let shown = Shown {
        open: query.get("open").and_then(|v| v.parse().ok()),
        more: query.get("more").and_then(|v| v.parse().ok()),
        advanced: query.get("advanced").is_some_and(|v| v == "1"),
        sms_notice: query
            .get("notice")
            .and_then(|code| crate::handlers::calls_sms::settings_notice(lang, code)),
        notice: query
            .get("notice")
            .and_then(|code| contacts_notice(lang, code)),
        emergency_notice: query
            .get("notice")
            .and_then(|code| emergency_notice(lang, code)),
        held_notice: query
            .get("notice")
            .and_then(|code| crate::handlers::calls_sms::notice(lang, code)),
        mmsc_notice: query
            .get("notice")
            .and_then(|code| crate::handlers::calls_mmsc::notice(lang, code)),
        mmsc: query.get("mmsc").is_some_and(|v| v == "1"),
        // Design 77 "Opprett kontakt…": a held number, prefilled (the form's escaping and the link's encoding
        // carry it; the save normalises and checks it as any typed number).
        add_held: query
            .get("add_number")
            .map(|n| n.trim())
            .filter(|n| !n.is_empty() && n.chars().count() <= 32),
        // Design 77 §14 "Legg til…": read from the stored request of this phone, never from the link.
        add_request: query.get("request").map(String::as_str),
        requests_notice: query
            .get("notice")
            .and_then(|code| crate::handlers::contact_requests::notice(lang, code)),
        ..Default::default()
    };
    render(&state, id, StatusCode::OK, shown, lang).await
}

/// The page; a read that fails is a 500, never an empty list (its saves would read as "off").
pub(super) async fn render(
    state: &AppState,
    id: i64,
    status: StatusCode,
    shown: Shown<'_>,
    lang: Lang,
) -> Response {
    match load_page(state, id, shown, lang).await {
        Ok(Some(page)) => (status, Html(page.render().unwrap())).into_response(),
        Ok(None) => crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found"),
        Err(err) => {
            tracing::error!(device_id = id, %err, "can't read the calls page");
            crate::i18n::error(lang, StatusCode::INTERNAL_SERVER_ERROR, "error.read_phone")
        }
    }
}

async fn load_page(
    state: &AppState,
    id: i64,
    shown: Shown<'_>,
    lang: Lang,
) -> Result<Option<DeviceCallsTemplate>, sqlx::Error> {
    let Some(device) = sqlx::query_as::<_, Device>("SELECT * FROM devices WHERE id = ?")
        .bind(id)
        .fetch_optional(&state.db)
        .await?
    else {
        return Ok(None);
    };
    let Some(policy) =
        sqlx::query_as::<_, DevicePolicy>("SELECT * FROM device_policy WHERE device_id = ?")
            .bind(id)
            .fetch_optional(&state.db)
            .await?
    else {
        return Ok(None);
    };
    let default_country_code: String =
        sqlx::query_scalar("SELECT default_country_code FROM call_settings WHERE id = 1")
            .fetch_one(&state.db)
            .await?;
    let latest = sqlx::query_as::<_, crate::models::DeviceStatus>(
        "SELECT * FROM device_status WHERE device_id = ? ORDER BY reported_at DESC, id DESC LIMIT 1",
    )
    .bind(id)
    .fetch_optional(&state.db)
    .await?;
    let setup_warnings = crate::setup_status::page_warnings(
        lang,
        &policy,
        latest.as_ref(),
        &state.integrations.setup(state, id).await,
        "calls",
    );
    let refused = shown.contact.as_ref().map(|r| r.id);
    let menu = emergency::device_menu(&state.db, id).await?;
    let emergency_suggestions = emergency::suggestions(&menu, &default_country_code)
        .into_iter()
        .map(|(number, key)| (number, t(lang, key)))
        .collect();
    let (emergency_add_open, emergency_add_number, emergency_add_name, emergency_add_error) =
        match shown.emergency_add {
            Some((number, name, field, why)) => (
                true,
                number.to_string(),
                name.to_string(),
                Some((field, why)),
            ),
            None => (false, String::new(), String::new(), None),
        };
    let originals: HashMap<i64, (String, String)> = sqlx::query_as::<_, (i64, String, String)>(
        "SELECT c.id, c.photo_original_hash, c.photo_view FROM contacts c \
         JOIN device_contacts dc ON dc.contact_id = c.id \
         WHERE dc.device_id = ? AND c.photo_hash IS NOT NULL \
         AND c.photo_original_hash IS NOT NULL AND c.photo_view IS NOT NULL",
    )
    .bind(id)
    .fetch_all(&state.db)
    .await?
    .into_iter()
    .map(|(contact, hash, view)| (contact, (hash, view)))
    .collect();
    let contacts: Vec<ContactView> = device_contacts(state, id)
        .await?
        .into_iter()
        .map(|c| {
            let texts_in_refused = crate::handlers::calls_sms::texts_in_refused(
                &c.phone_number,
                &default_country_code,
            );
            let mut view = ContactView {
                initial: if texts_in_refused {
                    c.phone_number.clone()
                } else {
                    initial_of(&c.name)
                },
                avatar_photo: c.photo_hash.clone().filter(|_| !texts_in_refused),
                tone: avatar_tone(c.contact_id, texts_in_refused),
                id: c.contact_id,
                summary: String::new(),
                second: None,
                name: c.name,
                number: c.phone_number,
                inbound: c.allow_inbound,
                outbound: c.allow_outbound,
                show_on_home: c.show_on_home,
                sms_in: c.sms_in && !texts_in_refused,
                sms_out: c.sms_out,
                mms: c.mms,
                calls: Way::Off,
                texts: Way::Off,
                texts_in_refused,
                subs: Subs::default(),
                one_way: Default::default(),
                message_options: message_app_options(
                    lang,
                    c.message_app.as_deref(),
                    Some(&policy.default_message_app),
                ),
                address_shown: c.message_address.clone().unwrap_or_default(),
                message_address: c.message_address.unwrap_or_default(),
                show_matrix: false,
                matrix_note: None,
                adv_open: false,
                adv_value: None,
                photo: c.photo_hash,
                original: originals.get(&c.contact_id).cloned(),
                open: shown.open == Some(c.contact_id),
                error: None,
            };
            let mut app = c.message_app;
            let mut more = shown.more == Some(c.contact_id);
            if let Some(refusal) = &shown.contact
                && refusal.id == view.id
            {
                view.open = true;
                view.error = Some((refusal.field, refusal.why.clone()));
                // What the refused form sent, so nothing typed is lost - its channels as the save would resolve
                // them (design 80 L2), never the raw pairs.
                if let Some(sent) = refusal.sent {
                    if let Some(((inbound, outbound), (sms_in, sms_out))) = refusal.pairs {
                        (view.inbound, view.outbound) = (inbound, outbound);
                        (view.sms_in, view.sms_out) = (sms_in && !view.texts_in_refused, sms_out);
                    }
                    view.show_on_home = sent.contains_key("show_on_home");
                    view.mms = sent.contains_key("mms");
                    app = sent
                        .get("message_app")
                        .filter(|a| MESSAGE_APPS.contains(&a.as_str()))
                        .cloned();
                    view.message_options = message_app_options(
                        lang,
                        app.as_deref(),
                        Some(&policy.default_message_app),
                    );
                    if let Some(address) = sent.get("message_address") {
                        view.message_address = address.trim().to_string();
                    }
                    if let Some(address) = sent.get("message_address_shown") {
                        view.address_shown = address.trim().to_string();
                    }
                    more = more || sent.get("more").is_some_and(|m| m == "1");
                }
            }
            view.derive(lang, &policy, &device.name, app.as_deref(), more);
            view
        })
        .collect();
    let family: Vec<(i64, String, String)> = sqlx::query_as(
        "SELECT id, name, phone_number FROM contacts WHERE id NOT IN \
         (SELECT contact_id FROM device_contacts WHERE device_id = ?) ORDER BY name COLLATE NOCASE, id",
    )
    .bind(id)
    .fetch_all(&state.db)
    .await?;
    // Design 80 L6: the phone's own number is never offered as a contact.
    let own_numbers = crate::handlers::calls_sms::phone_numbers(&state.db, id).await?;
    let family = family
        .into_iter()
        .filter(|(_, _, number)| !own_numbers.contains(number))
        .map(|(id, name, number)| (id, format!("{name} · {number}")))
        .collect();
    let report = call_report(state, &policy).await?;
    let (zone, now) = (Zone::load(&state.db, lang).await, Utc::now());
    let (warnings, notes): (Vec<Note>, Vec<Note>) = report
        .findings
        .iter()
        .map(|f| f.note(&zone, now))
        .partition(|note| note.warning);
    // Design 77 §14: "Legg til…"'s request, only while it is this phone's and live. One prefill source wins (QA L1): a
    // held number's link ignores a request; a refused form carries its own `request` or none; else the link's.
    let request_id = match (shown.add_held, shown.add_sent, shown.add.is_some()) {
        (Some(_), _, _) => None,
        (None, Some(sent), _) => sent.get("request").map(String::as_str),
        (None, None, false) => shown.add_request,
        (None, None, true) => None,
    };
    let add_request = match request_id {
        Some(request) => {
            crate::handlers::contact_requests::prefill(&state.db, id, request.trim()).await?
        }
        None => None,
    };
    let (add_open, add_name, add_number, add_error) =
        match (shown.add, shown.add_held, add_request.as_ref()) {
            (Some((name, number, field, why)), _, _) => (
                true,
                name.to_string(),
                number.to_string(),
                Some((field, why)),
            ),
            (None, Some(number), _) => (true, String::new(), number.to_string(), None),
            (None, None, Some(request)) => {
                (true, request.name.clone(), request.number.clone(), None)
            }
            (None, None, None) => (false, String::new(), String::new(), None),
        };
    // R2-M1: a new contact gets every switch on, an allow from a held message "Kan sende melding til" alone, the kid's
    // request §14's; a refusal shows what was sent.
    let add_switches = match (shown.add_sent, shown.add_held, add_request.is_some()) {
        // Design 80 L2: a refusal shows the channels as the save would resolve them.
        (Some(sent), _, _) => {
            // Code QA L5: resolved as the save does - an emergency number by the number sent.
            let emergency = sent
                .get("number")
                .and_then(|raw| phone::normalize(raw, &default_country_code).ok())
                .is_some_and(|number| emergency::is_emergency(&number, &default_country_code));
            // A post the save refused as stale never gets here; all off if one did (fail closed).
            let ((inbound, outbound), (sms_in, sms_out)) =
                calls_form::resolve(sent, None, emergency).unwrap_or_default();
            [
                inbound,
                outbound,
                sent.contains_key("show_on_home"),
                sms_in,
                sms_out,
                sent.contains_key("mms"),
            ]
        }
        (None, Some(_), _) => HELD_ADD_SWITCHES,
        // QA L3, the user (2026-11-09, design 80): a short number may cost money - calls and texts both start off,
        // and the line under the number says the parent chooses ("Barnet kommer ikke til å be om kortnr, men man
        // burde vel bare gjøre det klart at man må velge").
        (None, None, true) if add_request.as_ref().is_some_and(|r| r.short) => [false; 6],
        (None, None, true) => REQUEST_ADD_SWITCHES,
        (None, None, false) => [true; 6],
    };
    // QA M1/L3 follow-up: the kept name's hint and the short number's warning follow the number in the field (the
    // request's at first, what was sent after a refusal) - the save judges that number too.
    let (add_kept, add_short) = match &add_request {
        Some(_) => match phone::normalize(&add_number, &default_country_code) {
            Ok(number) => (
                sqlx::query_scalar::<_, String>("SELECT name FROM contacts WHERE phone_number = ?")
                    .bind(&number)
                    .fetch_optional(&state.db)
                    .await?,
                !number.starts_with('+'),
            ),
            Err(_) => (None, false),
        },
        None => (None, false),
    };
    // "Bruk Matrix-ID-en" starts unticked (R2-M1); a refusal shows what was sent.
    let use_matrix = shown
        .add_sent
        .is_some_and(|sent| sent.contains_key("use_matrix"));
    let requests =
        crate::handlers::contact_requests::load(&state.db, id, &zone, now, &default_country_code)
            .await?;
    let sms_page =
        crate::handlers::calls_sms::load(&state.db, id, &zone, now, &default_country_code).await?;
    let mmsc = crate::handlers::calls_mmsc::load(&state.db, id, &zone, now).await?;
    let mut sms_page = sms_page;
    if let Some(refusal) = &shown.sms {
        // What the refused form sent, so nothing typed is lost.
        for row in &mut sms_page.own_rows {
            if let Some(sent) = refusal.sent.get(&row.field) {
                row.value = sent.trim().to_string();
            }
            if row.field == refusal.field {
                row.error = Some(refusal.why.clone());
            }
        }
        // A refused slot the page didn't draw (a forged or an older page's field): its own field, so the reason shows.
        if !sms_page
            .own_rows
            .iter()
            .any(|row| row.field == refusal.field)
        {
            let slot = if refusal.field == "own_number_2" {
                2
            } else {
                1
            };
            sms_page.own_rows.push(crate::handlers::calls_sms::OwnRow {
                slot,
                field: refusal.field.to_string(),
                label: t_params(
                    lang,
                    "device.sms.settings.own_number",
                    &[("slot", &slot.to_string())],
                ),
                value: refusal
                    .sent
                    .get(refusal.field)
                    .map(|s| s.trim().to_string())
                    .unwrap_or_default(),
                known: None,
                hint: None,
                error: Some(refusal.why.clone()),
                uses: Vec::new(),
                shown: String::new(),
            });
        }
    }
    let names_full = sms_page.names.len() as i64 >= crate::handlers::calls_sms::NAMES_MAX;
    let (name_add_open, name_add_value, name_add_error) = match shown.name_add {
        Some((typed, why)) => (true, typed.to_string(), Some(why)),
        None => (false, String::new(), None),
    };
    let sms_error = shown
        .sms
        .as_ref()
        .map(|refusal| (refusal.field, refusal.why.clone()));
    // Never on a refusal's page (the answer to a POST): a reload would send it again, or lose
    // what was typed (qa-09-code #9).
    let auto_refresh = report.auto_refresh
        && add_error.is_none()
        && refused.is_none()
        && emergency_add_error.is_none()
        && sms_error.is_none()
        && name_add_error.is_none()
        && shown.add_held.is_none()
        && add_request.is_none();

    let phone_book: Vec<String> = contacts
        .iter()
        .filter(|c| c.outbound)
        .map(|c| c.number.clone())
        .collect();
    let emergency_view = emergency_rows(
        lang,
        &menu,
        &default_country_code,
        policy.calls_managed().then_some(phone_book.as_slice()),
    );
    // Design 80 D8: the page's Avansert row names what it holds - the emergency menu always, its numbers that follow
    // the call rules in orange, then the Message button and every value that isn't the default.
    let adv_emergency = t_params(
        lang,
        "device.calls.adv.emergency",
        &[(
            "numbers",
            &menu
                .iter()
                .map(|e| e.number.as_str())
                .collect::<Vec<_>>()
                .join(", "),
        )],
    );
    let not_emergency = emergency_view.iter().filter(|row| row.warn).count() as i64;
    let adv_emergency_warn = (not_emergency > 0).then(|| {
        crate::i18n::t_count(lang, "device.calls.adv.emergency_rules", not_emergency, &[])
    });
    let mut adv_messages = vec![t_params(
        lang,
        "device.calls.adv.message_button",
        &[(
            "app",
            message_app_options(lang, Some(&policy.default_message_app), None)
                .iter()
                .find(|option| option.selected)
                .map_or("", |option| option.label.as_str()),
        )],
    )];
    if !sms_page.names.is_empty() {
        adv_messages.push(crate::i18n::t_count(
            lang,
            "device.calls.adv.names",
            sms_page.names.len() as i64,
            &[],
        ));
    }
    if !sms_page.groups {
        adv_messages.push(t(lang, "device.calls.adv.groups_off").to_string());
    }
    // With group texts off nothing is lost for want of the number, so nothing is said (D7).
    let number_line = policy.sms_mode == "managed" && sms_page.groups && sms_page.number_missing;
    let rcs_recent = rcs_recent(&policy, now);
    let advanced_open = shown.advanced
        || emergency_add_error.is_some()
        || shown.emergency_notice.is_some()
        || sms_error.is_some()
        || name_add_error.is_some()
        || shown.sms_notice.is_some();
    Ok(Some(DeviceCallsTemplate {
        lang,
        who: crate::handlers::devices::BandAvatar::of(&device),
        title: format!("{} - {}", device.name, t(lang, "device.page.calls")),
        channels: vec![
            channel_row(lang, false, &policy.calls_mode, rcs_recent),
            channel_row(lang, true, &policy.sms_mode, rcs_recent),
        ],
        advanced_open,
        adv_emergency,
        adv_emergency_warn,
        adv_messages: adv_messages.join(" · "),
        number_line,
        rcs_in_advanced: policy.sms_mode == "managed" && !rcs_recent,
        sms_notice: shown.sms_notice,
        rcs_form_url: RCS_FORM_URL,
        rcs_form_label: RCS_FORM_LABEL,
        default_message_options: message_app_options(lang, Some(&policy.default_message_app), None),
        contacts,
        default_country_code,
        warnings,
        setup_warnings,
        notes,
        auto_refresh,
        contacts_notice: shown.notice,
        add_open,
        add_name,
        add_number,
        add_error,
        add: AddView::new(lang, &policy, &device.name, add_switches, shown.add_sent),
        add_request,
        add_kept,
        add_short,
        use_matrix,
        requests,
        requests_notice: shown.requests_notice,
        sms: sms_page,
        held_notice: shown.held_notice,
        mmsc,
        mmsc_notice: shown.mmsc_notice,
        mmsc_open: shown.mmsc,
        names_full,
        name_add_open,
        name_add_value,
        name_add_error,
        family,
        emergency: emergency_view,
        emergency_can_add: menu.len() < emergency::MAX_ENTRIES,
        emergency_suggestions,
        emergency_notice: shown.emergency_notice,
        emergency_add_open,
        emergency_add_number,
        emergency_add_name,
        emergency_add_error,
        device,
    }))
}

/// What the calls page and the device page know about a phone's calls, typed (design 31 M5): the
/// Attention rows take [CallProblem]s, the calls page words each [Finding] as a [Note].
pub(crate) struct CallReport {
    /// In the order the page shows them; [Finding::Waiting] is the one that isn't a problem.
    pub findings: Vec<Finding>,
    /// Waiting for the phone to confirm a role change (reload the page).
    pub auto_refresh: bool,
    /// The emergency call has left Attention: a parent has read its inbox event, or 24 h have
    /// passed ([EMERGENCY_ATTENTION_HOURS]). The calls page keeps the finding for 7 days.
    pub emergency_left_attention: bool,
    /// A cleared blocked number leaves Attention after [EMERGENCY_ATTENTION_HOURS]; the calls page keeps it 7 days.
    pub blocked_left_attention: bool,
}

impl CallReport {
    /// What each finding is about (the Attention rows). The calls page reads `findings` itself.
    pub fn problems(&self) -> Vec<CallProblem> {
        self.findings
            .iter()
            .map(Finding::problem)
            .filter(|p| !(self.emergency_left_attention && *p == CallProblem::EmergencyCall))
            .filter(|p| !(self.blocked_left_attention && *p == CallProblem::BlockedCleared))
            .collect()
    }
}

/// How long an emergency call stays in Attention at most (the inbox event's push lives that
/// long, `Kind::EmergencyCall.ttl()`); the calls page keeps it for 7 days.
pub(crate) const EMERGENCY_ATTENTION_HOURS: i64 = 24;

/// One thing the last report says about calls, with what its words need. Nothing a phone sent is
/// shown as visible text except as escaped data behind an ⓘ (a package name, the phone's error).
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) enum Finding {
    EmergencyCall {
        at: DateTime<Utc>,
    },
    CallbackWindow {
        until: DateTime<Utc>,
    },
    CallScreenFailed {
        at: DateTime<Utc>,
    },
    /// The last report predates a change made less than 5 minutes ago.
    Waiting {
        report: Option<DateTime<Utc>>,
    },
    /// The last report predates a change made 5+ minutes ago.
    Unconfirmed {
        changed: Option<DateTime<Utc>>,
        report: Option<DateTime<Utc>>,
    },
    DialerNotAllowed {
        dialer: String,
    },
    MessagesHidden {
        sms_app: String,
    },
    FailClosed,
    NotPhoneApp,
    AnyoneCanCall,
    CallLogUnreadable,
    /// `unreadable`: the copy can't be read; else it couldn't be written.
    RulesAfterRestart {
        unreadable: bool,
    },
    Reported {
        error: String,
    },
    SmsAppAllowed {
        sms_app: String,
    },
    /// Design 77 §7: SMS is "Styrt av Vibb" but Vibb One isn't the SMS app - messages are lost.
    SmsNotOurs,
    /// A hold pool is full (R2-M4): new unknown senders aren't held until `until` (`None`: the server has no held row
    /// of the pool, so it can't say).
    SmsHoldFull {
        until: Option<DateTime<Utc>>,
    },
    /// Messages the phone couldn't show (a parse failure), counted since its install.
    SmsParseFailures {
        count: i64,
    },
    /// This SIM has no MMS server the phone may fetch from (D10): pictures aren't fetched. `can_allow` (design 83
    /// §5): the launcher reports its SIMs, so a contact's picture brings a question the parent can answer.
    MmsUnchecked {
        can_allow: bool,
    },
    /// Pictures in messages need mobile data (D14).
    MmsNoData,
    /// The SIM in `slot` knows another own number (`sim`) than the parent typed (D12).
    OwnNumberMismatch {
        slot: i64,
        sim: String,
    },
    /// SMS "Ikke styrt" and Vibb One still holds the role (code QA L3): it shows every message unfiltered until it
    /// hands it back.
    SmsRoleKept,
    /// Calls "Styrt av Vibb" and no contact may call in: every incoming call is rejected (a new phone's start).
    NoCallers,
    /// SMS "Styrt av Vibb" and no contact may text in, while someone may call (else [Finding::NoCallers] says it).
    NoTexters,
    /// The phone cleared a number from Android's blocked list (`blocked_numbers`), the last at `at`, in the last 7 days.
    BlockedCleared {
        at: DateTime<Utc>,
    },
    /// A channel is managed and Android's blocked list still holds rows the phone should have cleared (a contact's,
    /// an own or an emergency number) and couldn't: `blocked_left`. The kid's own blocks (`blocked_kept`) are never one.
    BlockedLeft {
        count: i64,
    },
}

/// "10:58 · 3 min ago": a report's time with its age (one of them when they read the same).
fn stamp(zone: &Zone, t: DateTime<Utc>, now: DateTime<Utc>) -> String {
    let (when, ago) = (zone.when(t, now), zone.relative(t, now));
    if when == ago {
        when
    } else {
        format!("{when} · {ago}")
    }
}

impl Finding {
    pub fn problem(&self) -> CallProblem {
        match self {
            Finding::EmergencyCall { .. } => CallProblem::EmergencyCall,
            Finding::CallbackWindow { .. } => CallProblem::CallbackWindow,
            Finding::CallScreenFailed { .. } => CallProblem::CallScreenFailed,
            Finding::Waiting { .. } => CallProblem::Waiting,
            Finding::Unconfirmed { .. } => CallProblem::Unconfirmed,
            Finding::DialerNotAllowed { .. } => CallProblem::DialerNotAllowed,
            Finding::MessagesHidden { .. } => CallProblem::MessagesHidden,
            Finding::FailClosed => CallProblem::FailClosed,
            Finding::NotPhoneApp => CallProblem::NotPhoneApp,
            Finding::AnyoneCanCall => CallProblem::AnyoneCanCall,
            Finding::CallLogUnreadable => CallProblem::CallLogUnreadable,
            Finding::RulesAfterRestart { .. } => CallProblem::RulesAfterRestart,
            Finding::Reported { .. } => CallProblem::Reported,
            Finding::SmsAppAllowed { .. } => CallProblem::SmsAppAllowed,
            Finding::SmsNotOurs => CallProblem::SmsNotOurs,
            Finding::SmsHoldFull { .. } => CallProblem::SmsHoldFull,
            Finding::SmsParseFailures { .. } => CallProblem::SmsParseFailures,
            Finding::MmsUnchecked { .. } => CallProblem::MmsUnchecked,
            Finding::MmsNoData => CallProblem::MmsNoData,
            Finding::OwnNumberMismatch { .. } => CallProblem::OwnNumberMismatch,
            Finding::SmsRoleKept => CallProblem::SmsRoleKept,
            Finding::NoCallers => CallProblem::NoCallers,
            Finding::NoTexters => CallProblem::NoTexters,
            Finding::BlockedCleared { .. } => CallProblem::BlockedCleared,
            Finding::BlockedLeft { .. } => CallProblem::BlockedLeft,
        }
    }

    /// The calls page's words (§4.2): the problem's short title and one or two sentences, local
    /// times, an expert detail (an adb command, a package name, the phone's own error) behind the
    /// ⓘ only; the sentence sits behind the ⓘ too, except where it is the news (design 113 D1 P1:
    /// it shows as the note's `sub`). Everything but [Finding::Waiting] is a warning.
    pub fn note(&self, zone: &Zone, now: DateTime<Utc>) -> Note {
        let lang = zone.lang();
        let say = |key: &str| t(lang, key).to_string();
        let package = |package: &str| {
            Some(t_params(
                lang,
                "device.calls.finding.package",
                &[("package", package)],
            ))
        };
        let (detail, fix): (String, Option<String>) = match self {
            Finding::EmergencyCall { at } => (
                t_params(
                    lang,
                    "device.calls.finding.emergency_call",
                    &[("at", &zone.when(*at, now))],
                ),
                None,
            ),
            Finding::CallbackWindow { until } => (
                t_params(
                    lang,
                    "device.calls.finding.callback",
                    &[("until", &zone.until(*until, now))],
                ),
                None,
            ),
            Finding::CallScreenFailed { at } => (
                t_params(
                    lang,
                    "device.calls.finding.screen_failed",
                    &[("at", &zone.when(*at, now))],
                ),
                Some(say("device.calls.finding.screen_failed_fix")),
            ),
            Finding::Waiting { report } => (
                match report {
                    Some(at) => t_params(
                        lang,
                        "device.calls.finding.waiting_at",
                        &[("at", &stamp(zone, *at, now))],
                    ),
                    None => say("device.calls.finding.waiting"),
                },
                None,
            ),
            Finding::Unconfirmed { changed, report } => (
                {
                    let changed = changed.map_or(String::new(), |at| {
                        t_params(
                            lang,
                            "device.calls.finding.changed_at",
                            &[("at", &zone.when(at, now))],
                        )
                    });
                    let report =
                        report.map_or(String::new(), |at| format!(" ({})", stamp(zone, at, now)));
                    t_params(
                        lang,
                        "device.calls.finding.unconfirmed",
                        &[("changed", &changed), ("report", &report)],
                    )
                },
                None,
            ),
            Finding::DialerNotAllowed { dialer } => (
                say("device.calls.finding.dialer_not_allowed"),
                package(dialer),
            ),
            Finding::MessagesHidden { sms_app } => (
                say("device.calls.finding.messages_hidden"),
                package(sms_app),
            ),
            Finding::FailClosed => (say("device.calls.finding.fail_closed"), None),
            Finding::NotPhoneApp => (say("device.calls.finding.not_phone_app"), None),
            Finding::AnyoneCanCall => (say("device.calls.finding.anyone_can_call"), None),
            Finding::CallLogUnreadable => (say("device.calls.finding.call_log"), None),
            Finding::RulesAfterRestart { unreadable } => (
                say(if *unreadable {
                    "device.calls.finding.restart_unreadable"
                } else {
                    "device.calls.finding.restart_unsaved"
                }),
                None,
            ),
            Finding::Reported { error } => (
                say("device.calls.finding.reported"),
                Some(t_params(
                    lang,
                    "device.calls.finding.reported_fix",
                    &[("error", error)],
                )),
            ),
            Finding::SmsAppAllowed { sms_app } => (
                say("device.calls.finding.sms_app_allowed"),
                package(sms_app),
            ),
            Finding::SmsNotOurs => (say("device.calls.finding.sms_not_ours"), None),
            Finding::SmsHoldFull { until: Some(until) } => (
                t_params(
                    lang,
                    "device.calls.finding.hold_full_until",
                    &[("until", &zone.until(*until, now))],
                ),
                None,
            ),
            Finding::SmsHoldFull { until: None } => {
                (say("device.calls.finding.hold_full_day"), None)
            }
            Finding::SmsParseFailures { count } => (
                crate::i18n::t_count(lang, "device.calls.finding.parse_failures", *count, &[]),
                None,
            ),
            Finding::MmsUnchecked { can_allow } => {
                let mut text = say("device.calls.finding.mms_unchecked");
                if *can_allow {
                    text.push(' ');
                    text.push_str(t(lang, "device.calls.finding.mms_unchecked_allow"));
                }
                (text, None)
            }
            Finding::MmsNoData => (say("device.calls.finding.mms_no_data"), None),
            Finding::OwnNumberMismatch { slot, sim } => (
                t_params(
                    lang,
                    "device.calls.finding.own_number",
                    &[("slot", &slot.to_string()), ("number", sim)],
                ),
                None,
            ),
            Finding::SmsRoleKept => (say("device.calls.finding.sms_role_kept"), None),
            Finding::NoCallers | Finding::NoTexters => {
                (say("device.calls.finding.no_contacts"), None)
            }
            Finding::BlockedCleared { .. } => (say("device.calls.finding.blocked_cleared"), None),
            Finding::BlockedLeft { count } => (
                crate::i18n::t_count(lang, "device.calls.finding.blocked_left", *count, &[]),
                None,
            ),
        };
        // Where the sentence is the news, it shows under the title (a KEEP: the emergency call,
        // the call-back window, a call that couldn't show) and only the fix stays behind the ⓘ
        // (design 113 D1 P1, QA M5).
        let visible = matches!(
            self,
            Finding::EmergencyCall { .. }
                | Finding::CallbackWindow { .. }
                | Finding::CallScreenFailed { .. }
        );
        let (sub, detail) = if visible {
            (Some(detail), None)
        } else if let Finding::BlockedCleared { at } = self {
            // When it happened is the news; what happened stays behind the ⓘ.
            (Some(stamp(zone, *at, now)), Some(detail))
        } else {
            (None, Some(detail))
        };
        Note {
            warning: self.problem().needs_attention(),
            title: self.problem().title(lang).to_string(),
            value: None,
            sub,
            detail,
            fix,
        }
    }
}

/// How far the latest status report can be trusted after the parent changed `calls_managed`
/// (B1, QA 09 #5). Pure, unit-tested.
#[derive(Debug, PartialEq, Eq)]
pub(crate) enum RoleReport {
    /// The report is newer than the change (or nothing changed): its warnings are real - also
    /// when it disagrees with what the page says (that is a warning, never "waiting").
    Current,
    /// Older than a change made less than 5 minutes ago: role warnings are replaced by "waiting".
    Pending,
    /// Older than a change made 5+ minutes ago: the real warnings, plus "not confirmed".
    Unconfirmed,
}

pub(crate) fn role_report(
    reported_at: DateTime<Utc>,
    roles_changed_at: Option<DateTime<Utc>>,
    now: DateTime<Utc>,
) -> RoleReport {
    match roles_changed_at {
        Some(changed) if reported_at < changed => {
            if (now - changed).num_seconds() < ROLES_PENDING_SECS {
                RoleReport::Pending
            } else {
                RoleReport::Unconfirmed
            }
        }
        _ => RoleReport::Current,
    }
}

/// What the parent should know about this phone's calls, from its latest status report: the
/// launcher can't enforce calls (or stopped reporting that it can, QA #22), the dialer,
/// call-redirection or call-screening role isn't ours (security review L7: without the dialer and
/// the screening role nothing filters incoming calls), an error, the fail-closed state, an
/// allowlisted Messages app while SMS is off (QA #8), an unreadable call log (QA step 2 #7), and
/// recent emergency calls / an open callback window (QA #2). Right after the parent changed
/// `calls_managed`, a report from before the change shows "waiting" instead of the role findings -
/// for at most 5 minutes; after that the real findings plus "not confirmed", and a newer report
/// that still disagrees is always a finding (B1, QA 09 #5).
/// Emergency calls are reported whether or not calls are managed now.
pub(crate) async fn call_report(
    state: &AppState,
    policy: &DevicePolicy,
) -> Result<CallReport, sqlx::Error> {
    let mut report = CallReport {
        findings: Vec::new(),
        auto_refresh: false,
        emergency_left_attention: false,
        blocked_left_attention: false,
    };
    // A managed channel no contact can reach yet (a new phone's start): said once, calls first - from the stored
    // contacts, with or without a report.
    if policy.calls_mode == "managed" || policy.sms_mode == "managed" {
        let (callers, texters): (bool, bool) = sqlx::query_as(
            "SELECT EXISTS(SELECT 1 FROM device_contacts WHERE device_id = ?1 AND allow_inbound = 1), \
                    EXISTS(SELECT 1 FROM device_contacts WHERE device_id = ?1 AND sms_in = 1)",
        )
        .bind(policy.device_id)
        .fetch_one(&state.db)
        .await?;
        if policy.calls_mode == "managed" && !callers {
            report.findings.push(Finding::NoCallers);
        } else if policy.sms_mode == "managed" && !texters {
            report.findings.push(Finding::NoTexters);
        }
    }
    // `call_state`, the report's time, `sms_state` (design 77) and its apps (design 149).
    type Latest = (Option<String>, String, Option<String>, Option<String>);
    let latest: Option<Latest> = sqlx::query_as(
        "SELECT call_state_json, reported_at, sms_state_json, installed_apps_json FROM device_status \
         WHERE device_id = ? ORDER BY reported_at DESC, id DESC LIMIT 1",
    )
    .bind(policy.device_id)
    .fetch_optional(&state.db)
    .await?;
    let Some((call_state_json, reported_at, sms_state_json, installed_json)) = latest else {
        return Ok(report);
    };
    let call_state: serde_json::Value = call_state_json
        .as_deref()
        .and_then(|json| serde_json::from_str(json).ok())
        .unwrap_or_default();
    let flag = |key: &str| call_state.get(key).and_then(serde_json::Value::as_bool);
    let text = |key: &str| {
        call_state
            .get(key)
            .and_then(serde_json::Value::as_str)
            .map(str::to_string)
    };
    let findings = &mut report.findings;
    let now = Utc::now();
    if let Some(at) = text("last_emergency_call_at").and_then(|t| parse_time(&t))
        && now - at < chrono::Duration::days(7)
    {
        findings.push(Finding::EmergencyCall { at });
        // Out of Attention after a day, or once any parent has read this call's inbox event
        // (its dedup key is the call's instant, `parent_events::Builder::emergency_call`). No
        // event (the switch is off, a clamped clock) = the day alone.
        report.emergency_left_attention = now - at
            >= chrono::Duration::hours(EMERGENCY_ATTENTION_HOURS)
            || crate::parent_events::emergency_call_read(&state.db, policy.device_id, at).await?;
    }
    // Android's blocked list (`blocked_numbers`): a number cleared in the last 7 days, whatever the modes now.
    if let Some(at) = text("blocked_cleared_at").and_then(|t| parse_time(&t))
        && now - at < chrono::Duration::days(7)
    {
        findings.push(Finding::BlockedCleared { at });
        report.blocked_left_attention =
            now - at >= chrono::Duration::hours(EMERGENCY_ATTENTION_HOURS);
    }
    if let Some(until) = text("callback_window_until").and_then(|t| parse_time(&t))
        && until > now
    {
        findings.push(Finding::CallbackWindow { until });
    }
    // Handy's lock (step 10, QA 10 #8): the in-call screen didn't come up over the lock for a
    // ringing call - the kid may not have been able to answer.
    if let Some(at) = text("in_call_ui_failed_at").and_then(|t| parse_time(&t))
        && now - at < chrono::Duration::days(7)
    {
        findings.push(Finding::CallScreenFailed { at });
    }

    let reported = parse_db_utc(&reported_at);
    let changed = policy.roles_changed_at.as_deref().and_then(parse_db_utc);
    let roles = reported
        .map(|r| role_report(r, changed, now))
        .unwrap_or(RoleReport::Current);
    match roles {
        RoleReport::Pending => {
            findings.push(Finding::Waiting { report: reported });
            report.auto_refresh =
                changed.is_some_and(|c| (now - c).num_seconds() < ROLES_REFRESH_SECS);
        }
        RoleReport::Unconfirmed => findings.push(Finding::Unconfirmed {
            changed,
            report: reported,
        }),
        RoleReport::Current => {}
    }

    // A new phone starts with only the safe defaults allowed (security review M10); the parent may
    // also have unchecked the phone or SMS app. Say what that costs (QA of the security wave,
    // Medium 3): while calls aren't managed the launcher restricts outgoing calls unless the
    // system dialer is allowed, and it hides an SMS app that isn't.
    // Design 149 §4: allowed as the phone has it - not a copy it has but not for its user, unless ticked.
    let allowlist = policy
        .allowlist_json
        .as_deref()
        .and_then(|json| serde_json::from_str::<Vec<String>>(json).ok())
        .map(|list| {
            let installed: Vec<crate::models::InstalledApp> = installed_json
                .as_deref()
                .and_then(|json| serde_json::from_str(json).ok())
                .unwrap_or_default();
            crate::system_apps::allowed_on_phone(
                &list,
                &crate::system_apps::ticks(policy),
                &installed,
            )
        });
    if let Some(allowed) = &allowlist {
        if !policy.calls_managed()
            && let Some(dialer) = text("system_dialer")
            && !allowed.contains(&dialer)
        {
            findings.push(Finding::DialerNotAllowed { dialer });
        }
        // Design 77: only while SMS isn't restricted - restricted, the launcher suspends every SMS app but its own.
        if policy.sms_mode == "unmanaged"
            && let Some(sms_app) = text("default_sms_package")
            && !allowed.contains(&sms_app)
        {
            findings.push(Finding::MessagesHidden { sms_app });
        }
    }
    // Design 77 §7: what the engine's `sms_state` says.
    if let Some(sms_state) = sms_state_json
        .as_deref()
        .and_then(|json| serde_json::from_str::<serde_json::Value>(json).ok())
    {
        sms_findings(
            state,
            policy,
            &sms_state,
            roles == RoleReport::Pending,
            findings,
        )
        .await?;
    }
    // Android's blocked list still holds rows the rule clears while a channel is managed: the phone couldn't clear them.
    // `blocked_kept` (the kid's own blocks) is never read here.
    if roles != RoleReport::Pending
        && (policy.calls_managed() || policy.sms_mode == "managed")
        && flag("blocked_readable") == Some(true)
        && let Some(left) = call_state
            .get("blocked_left")
            .and_then(serde_json::Value::as_i64)
        && left > 0
    {
        findings.push(Finding::BlockedLeft { count: left });
    }
    // Design 77 D2: the role, screening and call-log findings are the calls channel's (the launcher reports
    // `call_state.state` for calls alone, and hands the dialer role back while only SMS is managed).
    if !policy.calls_managed() {
        // Design 114b (code QA M1): with the call roles granted early (`call_filter_early`) an unmanaged phone's
        // screening and redirection still run - if its rules can't be read they fail closed, so say it here too.
        if roles != RoleReport::Pending
            && text("state").as_deref() == Some("fail_closed")
            && (flag("screening_role_held") == Some(true)
                || flag("redirection_role_held") == Some(true))
        {
            findings.push(Finding::FailClosed);
        }
        return Ok(report);
    }
    if roles == RoleReport::Pending {
        // The role and call-log state in this report predates the change.
        return Ok(report);
    }
    if text("state").as_deref() == Some("fail_closed") {
        findings.push(Finding::FailClosed);
    }
    // Security review L7: Telecom binds one screening service besides the carrier's - the
    // call-screening role's holder, else the default phone app's (CallsManager
    // .setUpCallFilterGraph). Without either role nothing screens incoming calls; with another app
    // holding the screening role, that app screens them instead of the launcher. A launcher from
    // before the wave doesn't report the screening role (`None`).
    let screening = flag("screening_role_held");
    if flag("dialer_role_held") == Some(false) {
        findings.push(if screening == Some(true) {
            Finding::NotPhoneApp
        } else {
            Finding::AnyoneCanCall
        });
    }
    // Design 114: the call-screening and call-redirection roles while Vibb is the phone app are the setup step
    // `call_filter`, said once - its line at the page's #settings and Device › Oppsett's row.
    if flag("call_log_readable") == Some(false) {
        findings.push(Finding::CallLogUnreadable);
    }
    match text("boot_policy").as_deref() {
        Some("write_failed") => findings.push(Finding::RulesAfterRestart { unreadable: false }),
        Some("unreadable") => findings.push(Finding::RulesAfterRestart { unreadable: true }),
        _ => {}
    }
    if let Some(error) = text("last_error") {
        findings.push(Finding::Reported { error });
    }
    if policy.sms_managed()
        && let Some(sms_app) = text("default_sms_package")
        && allowlist
            .as_ref()
            .is_some_and(|list| list.contains(&sms_app))
    {
        findings.push(Finding::SmsAppAllowed { sms_app });
    }
    Ok(report)
}

/// Design 77 §7's findings from the phone's `sms_state` (`sms::sanitize_state`'s known keys): while SMS is "Styrt av
/// Vibb" - the SMS role isn't ours (messages are lost; not while a change is pending, design 09 B1), a hold pool is
/// full (until the earliest held row of it ends, R2-M4), messages that couldn't be shown, MMS that can't be checked
/// on this SIM or fetched without mobile data, a SIM's own number that differs from the parent's (D12); while SMS is
/// "Ikke styrt" - Vibb One still holds the role (code QA L3: it hands it back at its next apply).
async fn sms_findings(
    state: &AppState,
    policy: &DevicePolicy,
    sms_state: &serde_json::Value,
    pending: bool,
    findings: &mut Vec<Finding>,
) -> Result<(), sqlx::Error> {
    let flag = |key: &str| sms_state.get(key).and_then(serde_json::Value::as_bool);
    let role_held = flag("role_held");
    match policy.sms_mode.as_str() {
        "managed" => {}
        "unmanaged" => {
            if !pending && role_held == Some(true) {
                findings.push(Finding::SmsRoleKept);
            }
            return Ok(());
        }
        _ => return Ok(()),
    }
    if !pending && role_held == Some(false) {
        findings.push(Finding::SmsNotOurs);
    }
    let full = |pool: &str| {
        sms_state
            .get("hold_full")
            .and_then(|full| full.get(pool))
            .and_then(serde_json::Value::as_bool)
            == Some(true)
    };
    let (numbers, names) = (full("numbers"), full("names"));
    if numbers || names {
        let until = crate::handlers::calls_sms::hold_full_until(
            &state.db,
            policy.device_id,
            numbers,
            names,
            Utc::now(),
        )
        .await?;
        findings.push(Finding::SmsHoldFull { until });
    }
    if let Some(count) = sms_state
        .get("parse_failures")
        .and_then(serde_json::Value::as_i64)
        .filter(|n| *n > 0)
    {
        findings.push(Finding::SmsParseFailures { count });
    }
    if flag("mmsc_known") == Some(false) {
        findings.push(Finding::MmsUnchecked {
            can_allow: sms_state.get("sim_operators").is_some(),
        });
    }
    if flag("mms_data_allowed") == Some(false) {
        findings.push(Finding::MmsNoData);
    }
    let stored: Vec<sms::OwnNumber> = sqlx::query_as(
        "SELECT slot, number FROM device_own_numbers WHERE device_id = ? ORDER BY slot",
    )
    .bind(policy.device_id)
    .fetch_all(&state.db)
    .await?;
    for reported in sms_state
        .get("own_numbers")
        .and_then(serde_json::Value::as_array)
        .into_iter()
        .flatten()
    {
        let (Some(slot), Some(number)) = (
            reported.get("slot").and_then(serde_json::Value::as_i64),
            reported.get("number").and_then(serde_json::Value::as_str),
        ) else {
            continue;
        };
        if stored
            .iter()
            .any(|own| own.slot == slot && own.number != number)
        {
            findings.push(Finding::OwnNumberMismatch {
                slot,
                sim: number.to_string(),
            });
        }
    }
    Ok(())
}

/// What a [Finding] is about (design 31 M5): the Attention row's short title comes from
/// this, never from the warning's first sentence (package names, 40 words).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CallProblem {
    /// An emergency call in the last 7 days (its Attention row: until read, 24 h at most).
    EmergencyCall,
    /// The emergency services' callback window is open.
    CallbackWindow,
    /// The in-call screen couldn't come up over the lock.
    CallScreenFailed,
    /// Waiting for the phone to confirm a change (not a problem).
    Waiting,
    /// The phone hasn't confirmed a change made 5+ minutes ago.
    Unconfirmed,
    /// Calls unmanaged and the phone app isn't allowed: emergency calls only.
    DialerNotAllowed,
    /// The SMS app isn't allowed, so the phone hides it.
    MessagesHidden,
    /// The phone can't read its call rules: emergency calls only.
    FailClosed,
    /// Not the phone app, but incoming calls are still screened.
    NotPhoneApp,
    /// Not the phone app and nothing screens incoming calls.
    AnyoneCanCall,
    /// The call log can't be read (no emergency callback).
    CallLogUnreadable,
    /// The call rules for right after a restart couldn't be saved or read.
    RulesAfterRestart,
    /// The phone reported an error.
    Reported,
    /// SMS is off but the Messages app is allowed.
    SmsAppAllowed,
    /// Design 77 §7: SMS managed but Vibb One isn't the SMS app - messages are lost.
    SmsNotOurs,
    /// The waiting list is full (R2-M4).
    SmsHoldFull,
    /// Messages couldn't be shown (not an Attention row: a count since the install).
    SmsParseFailures,
    /// MMS can't be checked on this SIM (not an Attention row: a server release fixes it, D10).
    MmsUnchecked,
    /// Pictures need mobile data (not an Attention row: the phone's own data setting, D14).
    MmsNoData,
    /// A SIM's number differs from the one typed (D12).
    OwnNumberMismatch,
    /// SMS not managed but Vibb One still the SMS app (not an Attention row: it hands the role back itself).
    SmsRoleKept,
    /// Calls managed and no contact may call in.
    NoCallers,
    /// SMS managed and no contact may text in.
    NoTexters,
    /// A number blocked in Android's settings was cleared (its Attention row: 24 h).
    BlockedCleared,
    /// Numbers are blocked in Android's settings and the phone couldn't clear them.
    BlockedLeft,
}

impl CallProblem {
    /// The Attention row's title and the Calls page's warning: at most 8 words, no package names.
    pub fn title(self, lang: Lang) -> &'static str {
        t(
            lang,
            match self {
                CallProblem::EmergencyCall => "device.calls.problem.emergency_call",
                CallProblem::CallbackWindow => "device.calls.problem.callback",
                CallProblem::CallScreenFailed => "device.calls.problem.screen_failed",
                CallProblem::Waiting => "device.calls.problem.waiting",
                CallProblem::Unconfirmed => "device.calls.problem.unconfirmed",
                CallProblem::DialerNotAllowed => "device.calls.problem.dialer_not_allowed",
                CallProblem::MessagesHidden => "device.calls.problem.messages_hidden",
                CallProblem::FailClosed => "device.calls.problem.fail_closed",
                CallProblem::NotPhoneApp => "device.calls.problem.not_phone_app",
                CallProblem::AnyoneCanCall => "device.calls.problem.anyone_can_call",
                CallProblem::CallLogUnreadable => "device.calls.problem.call_log",
                CallProblem::RulesAfterRestart => "device.calls.problem.restart",
                CallProblem::Reported => "device.calls.problem.reported",
                CallProblem::SmsAppAllowed => "device.calls.problem.sms_app_allowed",
                CallProblem::SmsNotOurs => "device.calls.problem.sms_not_ours",
                CallProblem::SmsHoldFull => "device.calls.problem.hold_full",
                CallProblem::SmsParseFailures => "device.calls.problem.parse_failures",
                CallProblem::MmsUnchecked => "device.calls.problem.mms_unchecked",
                CallProblem::MmsNoData => "device.calls.problem.mms_no_data",
                CallProblem::OwnNumberMismatch => "device.calls.problem.own_number",
                CallProblem::SmsRoleKept => "device.calls.problem.sms_role_kept",
                CallProblem::NoCallers => "device.calls.problem.no_callers",
                CallProblem::NoTexters => "device.calls.problem.no_texters",
                CallProblem::BlockedCleared => "device.calls.problem.blocked_cleared",
                CallProblem::BlockedLeft => "device.calls.problem.blocked_left",
            },
        )
    }

    /// Something to look at (everything but `Waiting`, and design 77's states a row on the page tells enough of:
    /// the parse failures' count, the MMS server list, mobile data, the role a phone hands back itself).
    pub fn needs_attention(self) -> bool {
        !matches!(
            self,
            CallProblem::Waiting
                | CallProblem::SmsParseFailures
                | CallProblem::MmsUnchecked
                | CallProblem::MmsNoData
                | CallProblem::SmsRoleKept
                // SMS off and the Messages app ticked are both the parent's choices, and the phone hides the app
                // anyway: a quiet row, never a warning (2026-11-18).
                | CallProblem::SmsAppAllowed
        )
    }

    /// Every kind, for the tests.
    #[cfg(test)]
    pub(crate) const ALL: [CallProblem; 25] = [
        CallProblem::EmergencyCall,
        CallProblem::CallbackWindow,
        CallProblem::CallScreenFailed,
        CallProblem::Waiting,
        CallProblem::Unconfirmed,
        CallProblem::DialerNotAllowed,
        CallProblem::MessagesHidden,
        CallProblem::FailClosed,
        CallProblem::NotPhoneApp,
        CallProblem::AnyoneCanCall,
        CallProblem::CallLogUnreadable,
        CallProblem::RulesAfterRestart,
        CallProblem::Reported,
        CallProblem::SmsAppAllowed,
        CallProblem::SmsNotOurs,
        CallProblem::SmsHoldFull,
        CallProblem::SmsParseFailures,
        CallProblem::MmsUnchecked,
        CallProblem::MmsNoData,
        CallProblem::OwnNumberMismatch,
        CallProblem::SmsRoleKept,
        CallProblem::NoCallers,
        CallProblem::NoTexters,
        CallProblem::BlockedCleared,
        CallProblem::BlockedLeft,
    ];
}

pub(crate) fn parse_time(value: &str) -> Option<DateTime<Utc>> {
    DateTime::parse_from_rfc3339(value)
        .ok()
        .map(|t| t.with_timezone(&Utc))
}

pub(super) fn db_error(lang: Lang, device_id: i64, err: sqlx::Error) -> Response {
    tracing::error!(device_id, %err, "calls page database error");
    crate::i18n::error(
        lang,
        StatusCode::INTERNAL_SERVER_ERROR,
        "error.save_failed_log",
    )
}

pub(super) fn not_found(lang: Lang) -> Response {
    crate::i18n::error(lang, StatusCode::NOT_FOUND, "error.device_not_found")
}

/// Nudges the phone and returns to `to` (a path on its calls page).
pub(super) fn saved(state: &AppState, id: i64, to: String) -> Response {
    // No receivers just means no phone is connected right now; it syncs on its next poll.
    let _ = state.command_notify.send(id);
    Redirect::to(&to).into_response()
}

/// A contact's row, its form open: where its saves return.
fn contact_row(id: i64, contact_id: i64) -> String {
    format!("/devices/{id}/calls?open={contact_id}#contact-{contact_id}")
}

/// The Contacts group, for a contact that is gone: `gone` says nothing was saved (a refusal,
/// [crate::settings_log::Refused]).
fn contacts_group(id: i64, gone: bool) -> Response {
    let notice = if gone { "?notice=contact_gone" } else { "" };
    let back = Redirect::to(&format!("/devices/{id}/calls{notice}#contacts"));
    if gone {
        crate::settings_log::refused(back)
    } else {
        back.into_response()
    }
}

fn bad_request(lang: Lang, key: &str) -> Response {
    crate::i18n::error(lang, StatusCode::BAD_REQUEST, key)
}

/// Whether the phone exists (`None`: it doesn't) and has this contact.
async fn contact_on_device(
    state: &AppState,
    id: i64,
    contact_id: i64,
) -> Result<Option<bool>, sqlx::Error> {
    let (device, contact): (bool, bool) = sqlx::query_as(
        "SELECT EXISTS(SELECT 1 FROM device_policy WHERE device_id = ?1), \
         EXISTS(SELECT 1 FROM device_contacts WHERE device_id = ?1 AND contact_id = ?2)",
    )
    .bind(id)
    .bind(contact_id)
    .fetch_one(&state.db)
    .await?;
    Ok(device.then_some(contact))
}

/// One form with every switch, so a missing checkbox really means "off". Back to its group,
/// `#settings` (§5.1.4: without JS the answer lands on the form, with JS scroll-restore keeps the
/// exact place).
pub async fn save_settings(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Form(form): Form<HashMap<String, String>>,
) -> Response {
    // Design 80 D8 (design 31 §5.6): the page splits this form in two, each with its section marker, and a post
    // writes only its section - `button` the phone's default Message button (in the page's Avansert), `channels` the
    // two modes. A missing or unknown marker is refused (code QA N2).
    let section = form.get("section").map(String::as_str).unwrap_or("");
    if section != "button" && section != "channels" {
        return bad_request(lang, "error.unknown_section");
    }
    if section == "button" {
        let Some(default_message_app) = form
            .get("default_message_app")
            .map(String::as_str)
            .filter(|app| MESSAGE_APPS.contains(app))
        else {
            return bad_request(lang, "error.unknown_message_app");
        };
        let result = sqlx::query(
            "UPDATE device_policy SET default_message_app = ?, updated_at = datetime('now') \
             WHERE device_id = ?",
        )
        .bind(default_message_app)
        .bind(id)
        .execute(&state.db)
        .await;
        return match result {
            Ok(done) if done.rows_affected() == 0 => not_found(lang),
            Ok(_) => saved(
                &state,
                id,
                format!("/devices/{id}/calls?advanced=1#message-button"),
            ),
            Err(err) => db_error(lang, id, err),
        };
    }
    // Design 77 D2: each channel's state; a missing or unknown one is refused, never guessed.
    let mode = |key: &str| {
        form.get(key)
            .map(String::as_str)
            .filter(|mode| CHANNEL_MODES.contains(mode))
    };
    let (Some(calls_mode), Some(sms_mode)) = (mode("calls_mode"), mode("sms_mode")) else {
        return bad_request(lang, "error.unknown_channel_mode");
    };
    let result = async {
        // BEGIN IMMEDIATE: it reads the stored mode before it writes (design 109).
        let mut tx = state.db.begin_with("BEGIN IMMEDIATE").await?;
        let was: Option<(String, String)> =
            sqlx::query_as("SELECT calls_mode, sms_mode FROM device_policy WHERE device_id = ?")
                .bind(id)
                .fetch_optional(&mut *tx)
                .await?;
        let was_managed = was.as_ref().map(|(calls, _)| calls.clone());
        let sms_was_managed = was.as_ref().is_some_and(|(_, sms)| sms != "unmanaged");
        // A change to either mode stamps roles_changed_at: reports from before it may still
        // show the old role state (B1).
        let updated = sqlx::query(
            "UPDATE device_policy SET \
             roles_changed_at = CASE WHEN calls_mode != ?1 OR sms_mode != ?2 THEN datetime('now') \
                                     ELSE roles_changed_at END, \
             calls_mode = ?1, sms_mode = ?2, updated_at = datetime('now') WHERE device_id = ?3",
        )
        .bind(calls_mode)
        .bind(sms_mode)
        .bind(id)
        .execute(&mut *tx)
        .await?
        .rows_affected();
        // Design 109: from managed (or off) to unmanaged the Phone app is the kid's again, so it is put back on the
        // allowlist if it is missing - the Apps page showed it as a link while calls were managed. A NULL allowlist
        // stays NULL (apps not managed), an unreadable one stays as it is, no report or no dialer adds nothing.
        // The same for SMS: a phone whose first list left its SMS apps out while SMS was managed gets them back.
        let mut pruned = 0;
        let calls_back =
            calls_mode == "unmanaged" && was_managed.is_some_and(|mode| mode != "unmanaged");
        let sms_back = sms_mode == "unmanaged" && sms_was_managed;
        if updated > 0 && (calls_back || sms_back) {
            type Latest = (Option<String>, Option<String>);
            let latest: Option<Latest> = sqlx::query_as(
                "SELECT call_state_json, installed_apps_json FROM device_status WHERE device_id = ? \
                 ORDER BY reported_at DESC, id DESC LIMIT 1",
            )
            .bind(id)
            .fetch_optional(&mut *tx)
            .await?;
            let (call_state, installed) = latest.unwrap_or_default();
            let parse = |json: Option<String>| -> Option<serde_json::Value> {
                json.and_then(|json| serde_json::from_str(&json).ok())
            };
            let (call_state, installed) = (parse(call_state), parse(installed));
            let mut back = Vec::new();
            if calls_back
                && let Some(dialer) =
                    crate::handlers::device_api::system_dialer(call_state.as_ref())
            {
                back.push(dialer);
            }
            if sms_back {
                back.extend(crate::handlers::device_api::sms_apps_to_restore(
                    &state,
                    call_state.as_ref(),
                    installed.as_ref(),
                ));
            }
            if !back.is_empty() {
                match crate::handlers::devices::edit_allowlist_in(&mut tx, id, false, |packages| {
                    let before = packages.len();
                    for package in &back {
                        if !packages.contains(package) {
                            packages.push(package.clone());
                        }
                    }
                    packages.len() > before
                })
                .await
                {
                    Ok(n) => pruned = n,
                    Err(crate::handlers::devices::AllowlistError::Db(err)) => return Err(err),
                    Err(err) => {
                        tracing::warn!(device_id = id, %err, "left the allowlist as it was");
                    }
                }
            }
        }
        tx.commit().await?;
        if pruned > 0 {
            let _ = state.command_notify.send(id);
        }
        Ok::<_, sqlx::Error>(updated)
    }
    .await;
    match result {
        Ok(0) => not_found(lang),
        Ok(_) => saved(&state, id, format!("/devices/{id}/calls#settings")),
        Err(err) => db_error(lang, id, err),
    }
}

/// Add Contact's switches are `[inbound, outbound, show_on_home, sms_in, sms_out, mms]` (design 77 R2-M1).
/// "Opprett kontakt…" from a held message (D16, R2-M1): an allow grants exactly one thing, this sender's texts.
const HELD_ADD_SWITCHES: [bool; 6] = [false, false, false, true, false, false];
/// "Legg til…" from the kid's request (§14, R2-M1's named defaults): the kid asked to call and text this person - "Kan
/// ringe", "I telefonboken" and both ways of texting on; "På Hjem-skjermen" and pictures off.
const REQUEST_ADD_SWITCHES: [bool; 6] = [true, true, false, true, true, false];

/// Adds a contact to this device: normalises the number with the default country code, reuses
/// the global contact with that number (renaming it - the name is shared by every device that
/// has it) and attaches it at the end of the list. Its switches are the form's (design 77 R2-M1: the form says
/// `switches`, and a missing one is off - "Opprett kontakt…" sends "Kan sende melding til" alone); a post without
/// the marker is a 400 and writes nothing. "Kan sende melding til" is never stored for an emergency number (R2-H1). The
/// kid's open requests for the number - and the one "Legg til…" came from (`request`) - are answered `added` in the
/// same transaction, and that request's Matrix ID becomes the contact's only with "Bruk Matrix-ID-en" ticked
/// (`use_matrix`; design 77 §14, R2-M1). Back to its row; a refusal renders the page (400) with Add Contact open, what
/// was typed and the reason under its field.
pub async fn add_contact(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    axum::Extension(crate::security::CurrentAdmin(admin)): axum::Extension<
        crate::security::CurrentAdmin,
    >,
    Form(form): Form<HashMap<String, String>>,
) -> Response {
    if let Some(contact_id) = form.get("contact_id") {
        return add_family_contact(&state, lang, id, &admin, contact_id).await;
    }
    // The add form always sends its `switches` marker and both `*_shown` (design 80 D5); without them it is stale.
    if !form.contains_key("switches") || calls_form::resolve(&form, None, false).is_none() {
        return bad_request(lang, "error.out_of_date");
    }
    let name = form.get("name").map(|s| s.trim()).unwrap_or("");
    let raw_number = form.get("number").map(String::as_str).unwrap_or("");
    let state = &state;
    let form = &form;
    let refuse = |field: &'static str, why: String| async move {
        let shown = Shown {
            add: Some((name, raw_number, field, why)),
            add_sent: Some(form),
            ..Default::default()
        };
        render(state, id, StatusCode::BAD_REQUEST, shown, lang).await
    };

    let name_len = name.chars().count();
    if name_len == 0 || name_len > 60 {
        return refuse("name", t(lang, "device.calls.name_refused").into()).await;
    }
    let cc: String =
        match sqlx::query_scalar("SELECT default_country_code FROM call_settings WHERE id = 1")
            .fetch_one(&state.db)
            .await
        {
            Ok(cc) => cc,
            Err(err) => return db_error(lang, id, err),
        };
    let number = match phone::normalize(raw_number, &cc) {
        Ok(number) => number,
        Err(err) => {
            return refuse(
                "number",
                t_params(
                    lang,
                    "device.calls.number_refused",
                    &[("why", t(lang, err.key()))],
                ),
            )
            .await;
        }
    };
    // Design 80 L6: the phone's own number (stored, reported by a SIM or learned) is never a contact - D12's group
    // rule would then never tell "us" from it.
    match crate::handlers::calls_sms::phone_numbers(&state.db, id).await {
        Ok(own) if own.contains(&number) => {
            return refuse("number", t(lang, "device.calls.own_number_refused").into()).await;
        }
        Ok(_) => {}
        Err(err) => return db_error(lang, id, err),
    }
    // Design 80 D3/D5: the form's two-way switches and Avansert resolved to the pairs.
    let Some(((inbound, outbound), (sms_in, sms_out))) =
        calls_form::resolve(form, None, emergency::is_emergency(&number, &cc))
    else {
        return bad_request(lang, "error.out_of_date");
    };
    // The Message button and the Matrix ID are in the add form too (as in a saved contact's Avansert).
    let typed_app = match form.get("message_app").map(String::as_str) {
        None | Some("") => None,
        Some(app) if MESSAGE_APPS.contains(&app) => Some(app),
        Some(_) => return bad_request(lang, "error.unknown_message_app"),
    };
    let typed_address = match form.get("message_address").map(|s| s.trim()) {
        None | Some("") => None,
        Some(mxid) if valid_matrix_id(mxid) => Some(mxid),
        Some(_) => {
            return refuse(
                "message_address",
                t(lang, "device.calls.matrix_refused").into(),
            )
            .await;
        }
    };
    let switches = [
        inbound,
        outbound,
        form.contains_key("show_on_home"),
        sms_in,
        sms_out,
        form.contains_key("mms"),
    ];
    // Design 77 §14 (QA M1): from a kid's live request, a number the family already has keeps its contact's name -
    // judged by the number this form saves, not the one the kid asked for. A different typed name is refused in place,
    // with the kept name in the field and why, never silently ignored; saving again adds the contact under it.
    if let Some(request) = form.get("request").map(|r| r.trim()) {
        // The family contact's name and Matrix ID, and the ID the kid asked with.
        let kept = async {
            let Some(asked) =
                crate::handlers::contact_requests::prefill(&state.db, id, request).await?
            else {
                return Ok::<_, sqlx::Error>(None);
            };
            let family: Option<(String, Option<String>)> =
                sqlx::query_as("SELECT name, message_address FROM contacts WHERE phone_number = ?")
                    .bind(&number)
                    .fetch_optional(&state.db)
                    .await?;
            Ok(family.map(|(kept, kept_id)| (kept, kept_id, asked.matrix_id)))
        }
        .await;
        match kept {
            Ok(Some((kept, _, _))) if kept != name => {
                let why = t_params(lang, "device.requests.kept_refused", &[("contact", &kept)]);
                let shown = Shown {
                    add: Some((kept.as_str(), raw_number, "name", why)),
                    add_sent: Some(form),
                    ..Default::default()
                };
                return render(state, id, StatusCode::BAD_REQUEST, shown, lang).await;
            }
            // Code QA M1: neither does the kid's Matrix ID replace the family's on every phone - refused in place, the
            // kept ID in the field and the tick kept; saving again keeps it, a typed one replaces it.
            Ok(Some((kept, Some(kept_id), Some(asked))))
                if typed_address.is_none()
                    && form.contains_key("use_matrix")
                    && kept_id != asked =>
            {
                let why = t_params(
                    lang,
                    "device.requests.matrix_kept",
                    &[("contact", &kept), ("id", &kept_id)],
                );
                let mut sent = form.clone();
                sent.insert("message_address".to_string(), kept_id);
                let shown = Shown {
                    add: Some((name, raw_number, "message_address", why)),
                    add_sent: Some(&sent),
                    ..Default::default()
                };
                return render(state, id, StatusCode::BAD_REQUEST, shown, lang).await;
            }
            Ok(_) => {}
            Err(err) => return db_error(lang, id, err),
        }
    }

    let result = async {
        // A writer from the start (code QA L3): a request's picture landing between this transaction's first read and
        // its first write would otherwise fail the save (WAL's busy snapshot); now the upload waits and finds the
        // request answered.
        let mut tx = state.db.begin_with("BEGIN IMMEDIATE").await?;
        let device_exists: bool =
            sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM device_policy WHERE device_id = ?)")
                .bind(id)
                .fetch_one(&mut *tx)
                .await?;
        if !device_exists {
            return Ok(None);
        }
        // Design 77 §14: "Legg til…"'s request, read from this phone's stored rows (never the form's words).
        let request = form.get("request").map(|r| r.trim());
        let from_request = match request {
            Some(request) => {
                crate::handlers::contact_requests::from_request(&mut tx, id, request).await?
            }
            None => None,
        };
        // QA M1: from a kid's request an existing family contact keeps its name - the kid's words never rename it on
        // the other phones, and its picture never reaches them either. Otherwise the name is the parent's, as before.
        let rename = if from_request.is_some() {
            "name = contacts.name"
        } else {
            "name = excluded.name"
        };
        let new_to_family: bool =
            sqlx::query_scalar("SELECT NOT EXISTS(SELECT 1 FROM contacts WHERE phone_number = ?)")
                .bind(&number)
                .fetch_one(&mut *tx)
                .await?;
        let contact_id: i64 = sqlx::query_scalar(&format!(
            "INSERT INTO contacts (name, phone_number) VALUES (?, ?) \
             ON CONFLICT(phone_number) DO UPDATE SET {rename} RETURNING id"
        ))
        .bind(name)
        .bind(&number)
        .fetch_one(&mut *tx)
        .await?;
        // Calls & Contacts tidied (6): the request's picture becomes a new contact's photo, as if the parent had
        // uploaded it (the square, the kept original and its view - the files are the request's already). Copied
        // before `mark_added` forgets it on the request, in one transaction, so a prune always sees it named.
        if let Some((hash, original, view)) = from_request
            .as_ref()
            .and_then(|r| r.photo.as_ref())
            .filter(|_| new_to_family)
        {
            sqlx::query(
                "UPDATE contacts SET photo_hash = ?, photo_original_hash = ?, photo_view = ? \
                 WHERE id = ? AND photo_hash IS NULL",
            )
            .bind(hash)
            .bind(original)
            .bind(view)
            .bind(contact_id)
            .execute(&mut *tx)
            .await?;
        }
        let [inbound, outbound, home, sms_in, sms_out, mms] = switches;
        // The number's live requests (and "Legg til…"'s own) are added; the kid's Matrix ID is saved only when the
        // parent ticked "Bruk Matrix-ID-en" (R2-M1), and then the Message button opens Element X with it (design 80
        // M6).
        crate::handlers::contact_requests::mark_added(&mut tx, id, &number, request).await?;
        // The kid's request's Matrix ID, taken with its switch.
        let asked = from_request
            .and_then(|r| r.matrix_id)
            .filter(|_| form.contains_key("use_matrix"));
        // As the edit form: the Message button is what the parent chose (none: the phone's default); the kid's
        // request's Matrix ID taken with its switch sets Element X.
        let message_app = typed_app.or_else(|| asked.is_some().then_some("element"));
        let added = sqlx::query(
            "INSERT OR IGNORE INTO device_contacts (device_id, contact_id, sort_order, allow_inbound, \
             allow_outbound, show_on_home, sms_in, sms_out, mms, message_app) \
             VALUES (?, ?, (SELECT COALESCE(MAX(sort_order) + 1, 0) FROM device_contacts \
                            WHERE device_id = ?), ?, ?, ?, ?, ?, ?, ?)",
        )
        .bind(id)
        .bind(contact_id)
        .bind(id)
        .bind(inbound)
        .bind(outbound)
        .bind(home)
        .bind(sms_in && !emergency::is_emergency(&number, &cc))
        .bind(sms_out)
        .bind(mms)
        .bind(message_app)
        .execute(&mut *tx)
        .await?
        .rows_affected()
            > 0;
        // The Matrix ID is the contact's (migration 0161): a typed one replaces it on every phone; the kid's only fills
        // a contact without one (code QA M1 - one that differs was refused above); none keeps the family's.
        let address_changed = match (typed_address, &asked) {
            (Some(address), _) => set_contact_address(&mut tx, contact_id, Some(address)).await?,
            (None, Some(address)) => {
                sqlx::query(
                    "UPDATE contacts SET message_address = ? WHERE id = ? AND message_address IS NULL",
                )
                .bind(address)
                .bind(contact_id)
                .execute(&mut *tx)
                .await?
                .rows_affected()
                    > 0
            }
            (None, None) => false,
        };
        tx.commit().await?;
        Ok::<_, sqlx::Error>(Some((contact_id, added, address_changed)))
    }
    .await;
    match result {
        Ok(None) => not_found(lang),
        Ok(Some((contact_id, added, address_changed))) => {
            if added {
                contact_added_event(state, id, &admin, contact_id).await;
            }
            if address_changed {
                nudge_contact_phones(state, contact_id).await;
            }
            // An answered request's picture no contact took goes.
            photos::prune(state).await;
            saved(
                state,
                id,
                format!("/devices/{id}/calls#contact-{contact_id}"),
            )
        }
        Err(err) => db_error(lang, id, err),
    }
}

/// Privacy review 2026-11-17 M2: tells every parent `admin` put the contact `contact_id` on phone `id` (Add Contact,
/// from the family, a held message's or the kid's request's add) - once, when the row is new.
async fn contact_added_event(
    state: &AppState,
    id: i64,
    admin: &crate::models::AdminUser,
    contact_id: i64,
) {
    let names: Result<Option<(String, String)>, sqlx::Error> = sqlx::query_as(
        "SELECT d.name, c.name FROM devices d, contacts c WHERE d.id = ? AND c.id = ?",
    )
    .bind(id)
    .bind(contact_id)
    .fetch_optional(&state.db)
    .await;
    let Ok(Some((phone, contact))) = names else {
        return;
    };
    let told = crate::parent_events::contact_added(
        id,
        &phone,
        admin.name(),
        contact_id,
        &contact,
        chrono::Utc::now(),
    );
    crate::parent_events::raise_logged(state, &told).await;
}

/// "Add from the family" (the user, 2026-11-03): puts a contact of the family's address book that another phone has
/// on this one, with every flag on and at the end of the list, as Add Contact does - its name, number and photo are
/// the contact's. Back to its new row; a contact that no longer exists → `?notice=contact_gone#contacts`, one already
/// on this phone → its row, nothing written (both refusals, [crate::settings_log::refused]).
async fn add_family_contact(
    state: &AppState,
    lang: Lang,
    id: i64,
    admin: &crate::models::AdminUser,
    contact_id: &str,
) -> Response {
    let contact_id: i64 = contact_id.trim().parse().unwrap_or(0);
    // Design 80 L6: the list leaves the phone's own number out; a post naming it anyway is refused.
    let own = match crate::handlers::calls_sms::phone_numbers(&state.db, id).await {
        Ok(own) => own,
        Err(err) => return db_error(lang, id, err),
    };
    let result = async {
        let mut tx = state.db.begin().await?;
        let (device, contact): (bool, bool) = sqlx::query_as(
            "SELECT EXISTS(SELECT 1 FROM device_policy WHERE device_id = ?1), \
             EXISTS(SELECT 1 FROM contacts WHERE id = ?2 AND phone_number NOT IN \
                    (SELECT value FROM json_each(?3)))",
        )
        .bind(id)
        .bind(contact_id)
        .bind(serde_json::to_string(&own).expect("strings serialize"))
        .fetch_one(&mut *tx)
        .await?;
        if !device || !contact {
            return Ok::<_, sqlx::Error>((device, contact, false));
        }
        let added = sqlx::query(
            "INSERT OR IGNORE INTO device_contacts (device_id, contact_id, sort_order) \
             VALUES (?1, ?2, (SELECT COALESCE(MAX(sort_order) + 1, 0) FROM device_contacts \
                              WHERE device_id = ?1))",
        )
        .bind(id)
        .bind(contact_id)
        .execute(&mut *tx)
        .await?
        .rows_affected()
            > 0;
        if added {
            // Design 77 §14: the kid's open requests for this number are answered too.
            let number: String =
                sqlx::query_scalar("SELECT phone_number FROM contacts WHERE id = ?")
                    .bind(contact_id)
                    .fetch_one(&mut *tx)
                    .await?;
            crate::handlers::contact_requests::mark_added(&mut tx, id, &number, None).await?;
            // The user, 2026-11-22: the contact's Element X button comes along where Element X can open.
            if element_x_follows(&mut tx, id, contact_id).await? {
                sqlx::query(
                    "UPDATE device_contacts SET message_app = 'element' WHERE device_id = ? AND contact_id = ?",
                )
                .bind(id)
                .bind(contact_id)
                .execute(&mut *tx)
                .await?;
            }
        }
        tx.commit().await?;
        Ok((true, true, added))
    }
    .await;
    match result {
        Ok((false, _, _)) => not_found(lang),
        Ok((true, false, _)) => contacts_group(id, true),
        Ok((true, true, false)) => {
            crate::settings_log::refused(Redirect::to(&contact_row(id, contact_id)))
        }
        Ok((true, true, true)) => {
            contact_added_event(state, id, admin, contact_id).await;
            // An answered request's picture goes (the family contact keeps its own photo).
            photos::prune(state).await;
            saved(
                state,
                id,
                format!("/devices/{id}/calls#contact-{contact_id}"),
            )
        }
        Err(err) => db_error(lang, id, err),
    }
}

/// A Matrix user ID as Element expects it: `@localpart:server`, no whitespace.
/// The Matrix user-ID grammar (spec "User Identifiers"), the same check as the launcher's
/// `isMatrixId`: localpart `a-z 0-9 . _ = - / +`, server a hostname, IPv4 or `[IPv6]` with an
/// optional `:port` - so `?`, `#`, `&` and spaces never end up in the phone's `matrix:` URI
/// (qa-09-code #8).
pub(crate) fn valid_matrix_id(value: &str) -> bool {
    let Some(rest) = value.strip_prefix('@') else {
        return false;
    };
    let Some((local, server)) = rest.split_once(':') else {
        return false;
    };
    let local_ok = !local.is_empty()
        && local
            .chars()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || "._=-/+".contains(c));
    // "[IPv6]" or a host name / IPv4, then an optional ":port".
    let (host_ok, port) = if let Some(v6) = server.strip_prefix('[') {
        let Some((addr, after)) = v6.split_once(']') else {
            return false;
        };
        let port = match after {
            "" => None,
            _ => match after.strip_prefix(':') {
                Some(port) => Some(port),
                None => return false,
            },
        };
        let ok = !addr.is_empty()
            && addr
                .chars()
                .all(|c| c.is_ascii_hexdigit() || c == ':' || c == '.');
        (ok, port)
    } else {
        let (host, port) = match server.split_once(':') {
            Some((host, port)) => (host, Some(port)),
            None => (server, None),
        };
        let ok = !host.is_empty()
            && host
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '-');
        (ok, port)
    };
    let port_ok =
        port.is_none_or(|p| (1..=5).contains(&p.len()) && p.chars().all(|c| c.is_ascii_digit()));
    value.len() <= 255 && local_ok && host_ok && port_ok
}

/// Saves one contact's flags and Message button, scoped to this device, and its Matrix ID, the contact's on every phone
/// (migration 0161). Back to its row, open;
/// a Matrix ID that isn't one renders the page (400) with the row open, what was sent and the
/// reason under the field; a contact that isn't on this phone (removed meanwhile) returns to
/// `#contacts` saying nothing was saved; a `*_shown` the page sends that is missing or unknown is a
/// 400 and writes nothing. An unknown phone is a 404.
pub async fn update_contact(
    State(state): State<AppState>,
    lang: Lang,
    Path((id, contact_id)): Path<(i64, i64)>,
    Form(form): Form<HashMap<String, String>>,
) -> Response {
    let message_app = match form.get("message_app").map(String::as_str) {
        None | Some("") => None,
        Some(app) if MESSAGE_APPS.contains(&app) => Some(app),
        Some(_) => return bad_request(lang, "error.unknown_message_app"),
    };
    // Design 80 D2: the Matrix ID field is drawn only while it is used or stored, so a post without it keeps the
    // stored one (`None`); an empty one removes it. The ID is the contact's on every phone (0161): sent as the page
    // showed it (`message_address_shown`), it is kept too - a stale tab's other change never writes an old ID back.
    let shown_address = form.get("message_address_shown").map(|s| s.trim());
    let message_address = match form.get("message_address").map(|s| s.trim()) {
        None => None,
        Some(sent) if shown_address == Some(sent) => None,
        Some("") => Some(None),
        Some(mxid) if valid_matrix_id(mxid) => Some(Some(mxid)),
        Some(_) => {
            // A contact removed meanwhile (another tab) has no row to open: back to the list,
            // saying nothing was saved (qa-31-s8-code N2).
            let stored = match stored_channels(&state.db, id, contact_id).await {
                Ok(Some(stored)) => stored,
                Ok(None) => return gone(&state, id, contact_id, true, lang).await,
                Err(err) => return db_error(lang, id, err),
            };
            let shown = Shown {
                contact: Some(ContactRefusal {
                    id: contact_id,
                    field: "message_address",
                    why: t(lang, "device.calls.matrix_refused").to_string(),
                    sent: Some(&form),
                    // Design 80 L2: the redraw shows the channels as the save would have stored them.
                    pairs: calls_form::resolve(&form, Some(stored.pairs), stored.emergency),
                }),
                ..Default::default()
            };
            return render(&state, id, StatusCode::BAD_REQUEST, shown, lang).await;
        }
    };

    let result = async {
        let mut tx = state.db.begin().await?;
        let Some(stored) = stored_channels(&mut *tx, id, contact_id).await? else {
            return Ok(Some((0, false)));
        };
        // Design 80 D3: each channel's pair from its two-way switch, its one-way switches and what the page showed
        // (the stale-page guard keeps a split made meanwhile); "Kan sende melding til" is never stored for an
        // emergency number (design 77 R2-H1: its switch is disabled, and the policy never sends it).
        // A `*_shown` missing or unknown (a stale page): refused, nothing written.
        let Some(((inbound, outbound), (sms_in, sms_out))) =
            calls_form::resolve(&form, Some(stored.pairs), stored.emergency)
        else {
            return Ok(None);
        };
        let updated = sqlx::query(
            "UPDATE device_contacts SET allow_inbound = ?, allow_outbound = ?, show_on_home = ?, \
             sms_in = ?, sms_out = ?, mms = ?, message_app = ? \
             WHERE device_id = ? AND contact_id = ?",
        )
        .bind(inbound)
        .bind(outbound)
        .bind(form.contains_key("show_on_home"))
        .bind(sms_in)
        .bind(sms_out)
        .bind(form.contains_key("mms"))
        .bind(message_app)
        .bind(id)
        .bind(contact_id)
        .execute(&mut *tx)
        .await?
        .rows_affected();
        // The Matrix ID is the contact's (migration 0161): this save changes it on every phone that has the contact.
        let address_changed = match message_address {
            Some(address) => set_contact_address(&mut tx, contact_id, address).await?,
            None => false,
        };
        tx.commit().await?;
        Ok::<_, sqlx::Error>(Some((updated, address_changed)))
    }
    .await;
    match result {
        Ok(None) => bad_request(lang, "error.out_of_date"),
        Ok(Some((0, _))) => gone(&state, id, contact_id, true, lang).await,
        // D9: back to the row, its Avansert as it was (`more`, kept in step by static/contact-form.js).
        Ok(Some((_, address_changed))) => {
            if address_changed {
                nudge_contact_phones(&state, contact_id).await;
            }
            let more = form.get("more").is_some_and(|m| m == "1");
            saved(&state, id, contact_return(id, contact_id, more))
        }
        Err(err) => db_error(lang, id, err),
    }
}

/// Sets (or, with `None`, clears) the contact's Matrix ID, the one every phone's Message button uses (migration
/// 0161). `true` when it changed.
async fn set_contact_address(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    contact_id: i64,
    address: Option<&str>,
) -> Result<bool, sqlx::Error> {
    Ok(sqlx::query(
        "UPDATE contacts SET message_address = ?1 WHERE id = ?2 AND message_address IS NOT ?1",
    )
    .bind(address)
    .bind(contact_id)
    .execute(&mut **tx)
    .await?
    .rows_affected()
        > 0)
}

/// Nudges every phone that has the contact: its policy changed with the contact's own data (the Matrix ID).
async fn nudge_contact_phones(state: &AppState, contact_id: i64) {
    match devices_with_contact(state, contact_id).await {
        Ok(devices) => {
            for device in devices {
                let _ = state.command_notify.send(device);
            }
        }
        // They pick it up at their next poll.
        Err(err) => tracing::warn!(contact_id, %err, "couldn't list the contact's phones to nudge"),
    }
}

/// A contact's stored channels on this phone (design 80 D3) and whether its number is an emergency number.
struct StoredContact {
    pairs: ((bool, bool), (bool, bool)),
    emergency: bool,
}

/// [StoredContact] for a contact of this phone, `None` when it isn't on it.
async fn stored_channels(
    db: impl sqlx::SqliteExecutor<'_>,
    id: i64,
    contact_id: i64,
) -> Result<Option<StoredContact>, sqlx::Error> {
    let row: Option<(bool, bool, bool, bool, String, String)> = sqlx::query_as(
        "SELECT dc.allow_inbound, dc.allow_outbound, dc.sms_in, dc.sms_out, c.phone_number, s.default_country_code \
         FROM device_contacts dc JOIN contacts c ON c.id = dc.contact_id, call_settings s \
         WHERE dc.device_id = ? AND dc.contact_id = ? AND s.id = 1",
    )
    .bind(id)
    .bind(contact_id)
    .fetch_optional(db)
    .await?;
    Ok(row.map(
        |(inbound, outbound, sms_in, sms_out, number, cc)| StoredContact {
            pairs: ((inbound, outbound), (sms_in, sms_out)),
            emergency: emergency::is_emergency(&number, &cc),
        },
    ))
}

/// Where a contact's save returns (D9): its row, open, and its Avansert open again when it was.
fn contact_return(id: i64, contact_id: i64, more: bool) -> String {
    if more {
        format!("/devices/{id}/calls?open={contact_id}&more={contact_id}#contact-{contact_id}")
    } else {
        contact_row(id, contact_id)
    }
}

/// A form for a contact that isn't on this phone: an unknown phone is a 404, else back to the
/// Contacts group (`said`: with "nothing was saved"). Nothing was written either way.
async fn gone(state: &AppState, id: i64, contact_id: i64, said: bool, lang: Lang) -> Response {
    match contact_on_device(state, id, contact_id).await {
        Ok(None) => not_found(lang),
        Ok(Some(_)) => crate::settings_log::refused(contacts_group(id, said)),
        Err(err) => db_error(lang, id, err),
    }
}

/// Whether a family contact added to phone `id` gets the Element X button (the user, 2026-11-22): its button opens
/// Element X on another phone, and Element X is allowed on `id` and in its newest installed-apps report. A phone whose
/// own default is Element X keeps following its default (no row of its own).
async fn element_x_follows(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    id: i64,
    contact_id: i64,
) -> Result<bool, sqlx::Error> {
    let elsewhere: bool = sqlx::query_scalar(
        "SELECT EXISTS(SELECT 1 FROM device_contacts dc JOIN device_policy p ON p.device_id = dc.device_id \
         WHERE dc.contact_id = ?2 AND dc.device_id != ?1 \
         AND COALESCE(dc.message_app, p.default_message_app) = 'element')",
    )
    .bind(id)
    .bind(contact_id)
    .fetch_one(&mut **tx)
    .await?;
    if !elsewhere {
        return Ok(false);
    }
    let (default_app, allowlist): (String, Option<String>) = sqlx::query_as(
        "SELECT default_message_app, allowlist_json FROM device_policy WHERE device_id = ?",
    )
    .bind(id)
    .fetch_one(&mut **tx)
    .await?;
    let allowed = allowlist
        .and_then(|json| serde_json::from_str::<Vec<String>>(&json).ok())
        .is_some_and(|apps| apps.iter().any(|app| app == ELEMENT_X));
    if default_app == "element" || !allowed {
        return Ok(false);
    }
    let report: Option<String> = sqlx::query_scalar(
        "SELECT installed_apps_json FROM device_status WHERE device_id = ? \
         AND installed_apps_json IS NOT NULL ORDER BY reported_at DESC, id DESC LIMIT 1",
    )
    .bind(id)
    .fetch_optional(&mut **tx)
    .await?;
    Ok(report
        .and_then(|json| serde_json::from_str::<Vec<crate::models::InstalledApp>>(&json).ok())
        .is_some_and(|apps| {
            apps.iter()
                .any(|app| app.package_name == ELEMENT_X && !app.not_installed)
        }))
}

/// Detaches a contact from this device, and deletes it from the address book once no device has
/// it any more. Back to the Contacts group - also when it was already gone (a second tap).
pub async fn remove_contact(
    State(state): State<AppState>,
    lang: Lang,
    Path((id, contact_id)): Path<(i64, i64)>,
) -> Response {
    let result = async {
        let mut tx = state.db.begin().await?;
        let removed =
            sqlx::query("DELETE FROM device_contacts WHERE device_id = ? AND contact_id = ?")
                .bind(id)
                .bind(contact_id)
                .execute(&mut *tx)
                .await?
                .rows_affected();
        sqlx::query(
            "DELETE FROM contacts WHERE id = ? \
             AND NOT EXISTS (SELECT 1 FROM device_contacts WHERE contact_id = ?)",
        )
        .bind(contact_id)
        .bind(contact_id)
        .execute(&mut *tx)
        .await?;
        tx.commit().await?;
        Ok::<_, sqlx::Error>(removed)
    }
    .await;
    match result {
        Ok(0) => gone(&state, id, contact_id, false, lang).await,
        Ok(_) => {
            // The address-book entry may be gone, and its photo with it.
            photos::prune(&state).await;
            let _ = state.command_notify.send(id);
            contacts_group(id, false)
        }
        Err(err) => db_error(lang, id, err),
    }
}

/// Every device that has this contact - all of them see its photo.
async fn devices_with_contact(state: &AppState, contact_id: i64) -> Result<Vec<i64>, sqlx::Error> {
    sqlx::query_scalar("SELECT device_id FROM device_contacts WHERE contact_id = ?")
        .bind(contact_id)
        .fetch_all(&state.db)
        .await
}

/// A contact's photo as committed: the square the phones get, and the kept original with the view it was cut at.
struct PhotoCommit<'a> {
    hash: &'a str,
    original: &'a str,
    view: &'a str,
}

/// Sets (or, with `None`, clears) a contact's photo with its original and view, prunes files nobody uses any more
/// and nudges every device that has the contact. The caller holds `photos::lock_files()` across its store and this
/// commit ([`photos::prune`] takes it again afterwards).
async fn commit_photo(
    state: &AppState,
    contact_id: i64,
    photo: Option<PhotoCommit<'_>>,
) -> Result<Vec<i64>, sqlx::Error> {
    let mut tx = state.db.begin().await?;
    sqlx::query(
        "UPDATE contacts SET photo_hash = ?, photo_original_hash = ?, photo_view = ? WHERE id = ?",
    )
    .bind(photo.as_ref().map(|p| p.hash))
    .bind(photo.as_ref().map(|p| p.original))
    .bind(photo.as_ref().map(|p| p.view))
    .bind(contact_id)
    .execute(&mut *tx)
    .await?;
    tx.commit().await?;
    devices_with_contact(state, contact_id).await
}

async fn photo_saved(
    state: &AppState,
    id: i64,
    contact_id: i64,
    result: Result<Vec<i64>, sqlx::Error>,
    lang: Lang,
) -> Response {
    match result {
        Ok(devices) => {
            photos::prune(state).await;
            for device in devices {
                let _ = state.command_notify.send(device);
            }
            Redirect::to(&contact_row(id, contact_id)).into_response()
        }
        Err(err) => db_error(lang, id, err),
    }
}

/// A contact's kept original and the view its square was cut at, if it has one.
async fn photo_original(
    state: &AppState,
    contact_id: i64,
) -> Result<Option<(String, Option<String>)>, sqlx::Error> {
    let row = sqlx::query_as::<_, (Option<String>, Option<String>)>(
        "SELECT photo_original_hash, photo_view FROM contacts WHERE id = ? AND photo_hash IS NOT NULL",
    )
    .bind(contact_id)
    .fetch_optional(&state.db)
    .await?;
    Ok(row.and_then(|(hash, view)| hash.map(|hash| (hash, view))))
}

/// Uploads a contact's photo (multipart: the file `photo`, the crop `view` - `x,y,w,h`, `photos::View` - and, for
/// "Adjust crop", `original`). A new file is decoded and kept as a downscaled original without metadata
/// (`photos::process_contact`), and the square is cut from it at `view` (none: cover, centred - an upload without
/// the cropper). No file but `original` (the hash the view was chosen on) re-cuts the square from the kept original
/// (`photos::recut`): an adjust sends only the view. A file that isn't a JPEG/PNG/WebP photo, is too big or can't
/// be decoded, a view outside the photo, not square or too small, or an `original` that is no longer the contact's
/// renders the page (400) with the contact open and the reason under its photo, and nothing changes. The photo
/// belongs to the address-book contact, so every device that has it gets it - only ever the square. Back to the
/// contact's row.
pub async fn upload_photo(
    State(state): State<AppState>,
    lang: Lang,
    Path((id, contact_id)): Path<(i64, i64)>,
    mut multipart: Multipart,
) -> Response {
    match contact_on_device(&state, id, contact_id).await {
        Ok(Some(true)) => {}
        Ok(None) => return not_found(lang),
        Ok(Some(false)) => return contacts_group(id, true),
        Err(err) => return db_error(lang, id, err),
    }
    let photo_error = |message: &str| {
        let state = state.clone();
        let message = message.to_string();
        async move {
            let shown = Shown {
                contact: Some(ContactRefusal {
                    id: contact_id,
                    field: "photo",
                    why: message,
                    sent: None,
                    pairs: None,
                }),
                ..Default::default()
            };
            render(&state, id, StatusCode::BAD_REQUEST, shown, lang).await
        }
    };
    let refusal = |err: photos::ContactPhotoError| match err {
        photos::ContactPhotoError::Photo(err) => err.text(lang),
        photos::ContactPhotoError::View(err) => t(lang, err.key()).to_string(),
    };

    let mut upload = None;
    let mut view_text = String::new();
    let mut original_text = String::new();
    loop {
        match multipart.next_field().await {
            Ok(Some(field)) => {
                let name = field.name().unwrap_or_default().to_string();
                match name.as_str() {
                    "photo" => match field.bytes().await {
                        Ok(bytes) => upload = Some(bytes),
                        Err(_) => {
                            return photo_error(&photos::PhotoError::TooLarge.text(lang)).await;
                        }
                    },
                    "view" | "original" => match field.text().await {
                        // A hash or four numbers: anything longer is neither.
                        Ok(text) if text.len() <= 128 => {
                            let text = text.trim().to_string();
                            if name == "view" {
                                view_text = text;
                            } else {
                                original_text = text;
                            }
                        }
                        _ => return photo_error(t(lang, photos::ViewError::Malformed.key())).await,
                    },
                    _ => {}
                }
            }
            Ok(None) => break,
            Err(_) => return photo_error(&photos::PhotoError::TooLarge.text(lang)).await,
        }
    }
    let view = match view_text.as_str() {
        "" => None,
        text => match photos::View::parse(text) {
            Ok(view) => Some(view),
            Err(err) => return photo_error(t(lang, err.key())).await,
        },
    };
    let upload = upload.filter(|bytes| !bytes.is_empty());

    // "Adjust crop" on a kept original: only the view comes, the square is cut from the original again.
    let Some(bytes) = upload else {
        if original_text.is_empty() {
            return photo_error(&photos::PhotoError::Empty.text(lang)).await;
        }
        let Some(view) = view else {
            return photo_error(t(lang, photos::ViewError::Malformed.key())).await;
        };
        let changed = || photo_error(t(lang, "device.calls.crop.photo_changed"));
        let (original, saved_view) = match photo_original(&state, contact_id).await {
            Ok(Some((original, saved))) if original == original_text => (original, saved),
            Ok(_) => return changed().await,
            Err(err) => return db_error(lang, id, err),
        };
        let Some(path) = photos::path_for(&state.photo_original_dir, &original) else {
            return changed().await;
        };
        let jpeg = match tokio::fs::read(&path).await {
            Ok(jpeg) => jpeg,
            Err(err) => {
                // Lost while the server runs (startup's recovery would have caught it): forget it, as recovery
                // does - the square stays and its adjust refines it again - and say so (QA photo-original L2).
                tracing::warn!(%err, hash = original, "a contact photo's kept original is missing");
                let forgot = {
                    let _files = photos::lock_files().await;
                    photos::CONTACT_ORIGINALS.forget(&state.db, &original).await
                };
                if let Err(err) = forgot {
                    return db_error(lang, id, err);
                }
                return photo_error(t(lang, "device.calls.crop.original_lost")).await;
            }
        };
        let cut = match photos::recut_limited(jpeg, view).await {
            Ok(cut) => cut,
            Err(err) => return photo_error(&refusal(err)).await,
        };
        // The square that is already stored (Save without a move): nothing to commit, no phone to send it to
        // again (QA photo-original L1). Compared as the pixels cut, so the cropper's rounding doesn't count.
        if saved_view.as_deref() == Some(cut.view.as_str()) {
            return Redirect::to(&contact_row(id, contact_id)).into_response();
        }
        let result = {
            let _files = photos::lock_files().await;
            // Replaced or removed meanwhile (another tab): this view was chosen on another picture.
            match photo_original(&state, contact_id).await {
                Ok(Some((now, _))) if now == original => {
                    if let Err(err) = photos::store(&state.photo_dir, &cut.square).await {
                        tracing::error!(%err, "couldn't store a contact photo");
                        return crate::i18n::error(
                            lang,
                            StatusCode::INTERNAL_SERVER_ERROR,
                            "error.save_photo",
                        );
                    }
                    let commit = PhotoCommit {
                        hash: &cut.square.hash,
                        original: &original,
                        view: &cut.view,
                    };
                    Some(commit_photo(&state, contact_id, Some(commit)).await)
                }
                Ok(_) => None,
                Err(err) => Some(Err(err)),
            }
        };
        let Some(result) = result else {
            return changed().await;
        };
        return photo_saved(&state, id, contact_id, result, lang).await;
    };

    let processed = match photos::process_contact_limited(bytes, view).await {
        Ok(processed) => processed,
        Err(err) => return photo_error(&refusal(err)).await,
    };
    let result = {
        let _files = photos::lock_files().await;
        for (dir, photo) in [
            (&state.photo_original_dir, &processed.original),
            (&state.photo_dir, &processed.cut.square),
        ] {
            if let Err(err) = photos::store(dir, photo).await {
                tracing::error!(%err, "couldn't store a contact photo");
                return crate::i18n::error(
                    lang,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "error.save_photo",
                );
            }
        }
        let commit = PhotoCommit {
            hash: &processed.cut.square.hash,
            original: &processed.original.hash,
            view: &processed.cut.view,
        };
        commit_photo(&state, contact_id, Some(commit)).await
    };
    photo_saved(&state, id, contact_id, result, lang).await
}

/// Removes a contact's photo, its original and view (for every device that has the contact). Back to the
/// contact's row.
pub async fn remove_photo(
    State(state): State<AppState>,
    lang: Lang,
    Path((id, contact_id)): Path<(i64, i64)>,
) -> Response {
    match contact_on_device(&state, id, contact_id).await {
        Ok(Some(true)) => {
            let result = {
                let _files = photos::lock_files().await;
                commit_photo(&state, contact_id, None).await
            };
            photo_saved(&state, id, contact_id, result, lang).await
        }
        // Nothing was removed: say so, as for a save (qa-31-s8-code N3).
        Ok(Some(false)) => contacts_group(id, true),
        Ok(None) => not_found(lang),
        Err(err) => db_error(lang, id, err),
    }
}

/// A stored photo for the admin pages (behind the admin session like every page).
pub async fn view_photo(State(state): State<AppState>, Path(hash): Path<String>) -> Response {
    let Some(path) = photos::path_for(&state.photo_dir, &hash) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    jpeg_file(&path, "private, max-age=31536000, immutable").await
}

/// A contact photo's kept original for "Adjust crop" (migration 0123): behind the admin session like every page,
/// and only while a contact with a photo names it (a hash nobody uses any more, waiting for its prune, is a 404).
/// Never on the phones' routes: the device API serves only the square. Not kept in the browser's cache beyond the
/// session: `private, no-store`.
pub async fn view_photo_original(
    State(state): State<AppState>,
    Path(hash): Path<String>,
) -> Response {
    let Some(path) = photos::path_for(&state.photo_original_dir, &hash) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let named: Result<bool, sqlx::Error> = sqlx::query_scalar(
        "SELECT EXISTS (SELECT 1 FROM contacts WHERE photo_original_hash = ? AND photo_hash IS NOT NULL)",
    )
    .bind(&hash)
    .fetch_one(&state.db)
    .await;
    match named {
        Ok(true) => jpeg_file(&path, "private, no-store").await,
        Ok(false) => StatusCode::NOT_FOUND.into_response(),
        Err(err) => {
            tracing::warn!(%err, "couldn't check a contact photo's original");
            StatusCode::INTERNAL_SERVER_ERROR.into_response()
        }
    }
}

async fn jpeg_file(path: &std::path::Path, cache: &'static str) -> Response {
    match tokio::fs::read(path).await {
        Ok(bytes) => (
            [
                (header::CONTENT_TYPE, "image/jpeg"),
                (header::CACHE_CONTROL, cache),
            ],
            bytes,
        )
            .into_response(),
        Err(_) => StatusCode::NOT_FOUND.into_response(),
    }
}

/// The emergency menu's group, with a line (`?notice=`): a refusal for [crate::settings_log].
fn emergency_group(id: i64, notice: &str) -> Response {
    crate::settings_log::refused(Redirect::to(&format!(
        "/devices/{id}/calls?advanced=1&notice={notice}#emergency"
    )))
}

/// Why an Add Number was refused (design 73 §3), checked in its transaction.
enum AddRefusal {
    Full,
    Duplicate,
}

/// POST `/devices/{id}/calls/emergency`: adds a number at the end of the emergency menu (design 73). The number is
/// normalised as a contact's; the name is optional, at most 40 characters. A phone without rows gets its 112 stored
/// first. Back to the new row; a refusal renders the page (400) with Add Number open, what was typed and why.
pub async fn add_emergency(
    State(state): State<AppState>,
    lang: Lang,
    Path(id): Path<i64>,
    Form(form): Form<HashMap<String, String>>,
) -> Response {
    let raw_number = form.get("number").map(String::as_str).unwrap_or("");
    let name = form.get("name").map(|s| s.trim()).unwrap_or("");
    let state = &state;
    let refuse = |field: &'static str, why: String| async move {
        let shown = Shown {
            emergency_add: Some((raw_number, name, field, why)),
            ..Default::default()
        };
        crate::settings_log::refused(render(state, id, StatusCode::BAD_REQUEST, shown, lang).await)
    };
    if name.chars().count() > emergency::MAX_NAME_CHARS {
        return refuse(
            "emergency_name",
            t(lang, "device.emergency.name_refused").into(),
        )
        .await;
    }
    let cc: String =
        match sqlx::query_scalar("SELECT default_country_code FROM call_settings WHERE id = 1")
            .fetch_one(&state.db)
            .await
        {
            Ok(cc) => cc,
            Err(err) => return db_error(lang, id, err),
        };
    let number = match phone::normalize(raw_number, &cc) {
        Ok(number) => number,
        Err(err) => {
            return refuse(
                "emergency_number",
                t_params(
                    lang,
                    "device.calls.number_refused",
                    &[("why", t(lang, err.key()))],
                ),
            )
            .await;
        }
    };
    let result = async {
        let mut tx = state.db.begin().await?;
        let device_exists: bool =
            sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM device_policy WHERE device_id = ?)")
                .bind(id)
                .fetch_one(&mut *tx)
                .await?;
        if !device_exists {
            return Ok(None);
        }
        emergency::store_default(&mut tx, id).await?;
        let numbers: Vec<String> = sqlx::query_scalar(
            "SELECT number FROM device_emergency_numbers WHERE device_id = ?",
        )
        .bind(id)
        .fetch_all(&mut *tx)
        .await?;
        if numbers.contains(&number) {
            return Ok(Some(Err(AddRefusal::Duplicate)));
        }
        if numbers.len() >= emergency::MAX_ENTRIES {
            return Ok(Some(Err(AddRefusal::Full)));
        }
        let entry: i64 = sqlx::query_scalar(
            "INSERT INTO device_emergency_numbers (device_id, number, name, sort_order) \
             VALUES (?, ?, ?, (SELECT COALESCE(MAX(sort_order) + 1, 1) FROM device_emergency_numbers \
                               WHERE device_id = ?)) RETURNING id",
        )
        .bind(id)
        .bind(&number)
        .bind(name)
        .bind(id)
        .fetch_one(&mut *tx)
        .await?;
        tx.commit().await?;
        Ok::<_, sqlx::Error>(Some(Ok(entry)))
    }
    .await;
    match result {
        Ok(None) => not_found(lang),
        Ok(Some(Ok(entry))) => saved(
            state,
            id,
            format!("/devices/{id}/calls?advanced=1#emergency-{entry}"),
        ),
        Ok(Some(Err(AddRefusal::Duplicate))) => {
            refuse(
                "emergency_number",
                t(lang, "device.emergency.duplicate").into(),
            )
            .await
        }
        Ok(Some(Err(AddRefusal::Full))) => {
            refuse("emergency_number", t(lang, "device.emergency.full").into()).await
        }
        Err(err) => db_error(lang, id, err),
    }
}

/// The phone's stored rows in order (numbers only), or `None` when `entry` isn't one of them (already gone, or
/// another phone's).
async fn stored_menu(
    tx: &mut sqlx::SqliteConnection,
    id: i64,
    entry: i64,
) -> Result<Option<Vec<emergency::MenuEntry>>, sqlx::Error> {
    let rows: Vec<(i64, String)> = sqlx::query_as(
        "SELECT id, number FROM device_emergency_numbers WHERE device_id = ? ORDER BY sort_order, id",
    )
    .bind(id)
    .fetch_all(&mut *tx)
    .await?;
    if !rows.iter().any(|(row, _)| *row == entry) {
        return Ok(None);
    }
    Ok(Some(
        rows.into_iter()
            .map(|(row, number)| emergency::MenuEntry {
                id: Some(row),
                number,
                name: String::new(),
            })
            .collect(),
    ))
}

/// POST `/devices/{id}/calls/emergency/{entry}/move`: `dir` `up` or `down` swaps it with its neighbour (as Dagen's
/// title rules); back to `#emergency-<entry>`. A number already gone returns to the group, saying so.
pub async fn move_emergency(
    State(state): State<AppState>,
    lang: Lang,
    Path((id, entry)): Path<(i64, i64)>,
    Form(form): Form<HashMap<String, String>>,
) -> Response {
    let up = match form.get("dir").map(String::as_str) {
        Some("up") => true,
        Some("down") => false,
        _ => return bad_request(lang, "device.emergency.bad_move"),
    };
    let result = async {
        let mut tx = state.db.begin().await?;
        let Some(order) = stored_menu(&mut tx, id, entry).await? else {
            return Ok(false);
        };
        let at = order.iter().position(|e| e.id == Some(entry)).unwrap_or(0);
        let other = if up {
            at.checked_sub(1)
        } else {
            Some(at + 1).filter(|o| *o < order.len())
        };
        if let Some(other) = other {
            let mut ids: Vec<Option<i64>> = order.iter().map(|e| e.id).collect();
            // Renumber in the new order, so equal sort orders can't stall a move.
            ids.swap(at, other);
            for (i, row) in ids.iter().enumerate() {
                sqlx::query("UPDATE device_emergency_numbers SET sort_order = ? WHERE id = ?")
                    .bind(i as i64 + 1)
                    .bind(row)
                    .execute(&mut *tx)
                    .await?;
            }
        }
        tx.commit().await?;
        Ok::<_, sqlx::Error>(true)
    }
    .await;
    match result {
        Ok(true) => saved(
            &state,
            id,
            format!("/devices/{id}/calls?advanced=1#emergency-{entry}"),
        ),
        Ok(false) => emergency_group(id, "emergency_gone"),
        Err(err) => db_error(lang, id, err),
    }
}

/// POST `/devices/{id}/calls/emergency/{entry}/remove`: back to `#emergency`. Refused when it would leave the menu
/// without a number of the fixed list (design 73 §3: never without an emergency number, never empty).
pub async fn remove_emergency(
    State(state): State<AppState>,
    lang: Lang,
    Path((id, entry)): Path<(i64, i64)>,
) -> Response {
    let cc: String =
        match sqlx::query_scalar("SELECT default_country_code FROM call_settings WHERE id = 1")
            .fetch_one(&state.db)
            .await
        {
            Ok(cc) => cc,
            Err(err) => return db_error(lang, id, err),
        };
    let result = async {
        let mut tx = state.db.begin().await?;
        let Some(order) = stored_menu(&mut tx, id, entry).await? else {
            return Ok(Some("emergency_gone"));
        };
        let at = order.iter().position(|e| e.id == Some(entry)).unwrap_or(0);
        if !emergency::can_remove(&order, at, &cc) {
            return Ok(Some("emergency_kept"));
        }
        sqlx::query("DELETE FROM device_emergency_numbers WHERE id = ? AND device_id = ?")
            .bind(entry)
            .bind(id)
            .execute(&mut *tx)
            .await?;
        tx.commit().await?;
        Ok::<_, sqlx::Error>(None)
    }
    .await;
    match result {
        Ok(None) => saved(
            &state,
            id,
            format!("/devices/{id}/calls?advanced=1#emergency"),
        ),
        Ok(Some(notice)) => emergency_group(id, notice),
        Err(err) => db_error(lang, id, err),
    }
}

#[cfg(test)]
mod tests {
    use super::{Finding, RoleReport, role_report, valid_matrix_id};
    use crate::display_time::Zone;
    use chrono::{DateTime, TimeZone, Utc};

    fn t(value: &str) -> DateTime<Utc> {
        chrono::NaiveDateTime::parse_from_str(value, "%Y-%m-%d %H:%M:%S")
            .unwrap()
            .and_utc()
    }

    #[test]
    fn role_report_pending_expires() {
        let changed = t("2026-10-05 10:00:00");
        let older = t("2026-10-05 09:59:00");
        // Nothing changed, or a report newer than the change: current, also if it disagrees.
        assert_eq!(
            role_report(older, None, t("2026-10-05 10:01:00")),
            RoleReport::Current
        );
        assert_eq!(
            role_report(
                t("2026-10-05 10:00:30"),
                Some(changed),
                t("2026-10-05 10:01:00")
            ),
            RoleReport::Current
        );
        assert_eq!(
            role_report(older, Some(changed), t("2026-10-05 10:04:59")),
            RoleReport::Pending
        );
        assert_eq!(
            role_report(older, Some(changed), t("2026-10-05 10:05:00")),
            RoleReport::Unconfirmed
        );
    }

    #[test]
    fn matrix_ids() {
        assert!(valid_matrix_id("@mamma:matrix.org"));
        assert!(valid_matrix_id("@a.b-c:example.org:8448"));
        assert!(valid_matrix_id("@a/b+c=d:[::1]:8448"));
        assert!(valid_matrix_id("@a:[::1]"));
        for bad in [
            "mamma:matrix.org",
            "@:matrix.org",
            "@mamma",
            "@mamma:",
            "@ma mma:x.org",
            "@a:b?action=join&via=x",
            "@a#b:x.org",
            "@a?b:x.org",
            "@Mamma:x.org",
            "@a:x.org/path",
            "@a:x.org:port",
            "@a:[::1]x",
        ] {
            assert!(!valid_matrix_id(bad), "{bad}");
        }
    }

    /// Design 80 D6 (H1, rewritten from design 31's): the closed row names every state in two lines - both channels
    /// alike in one value, a split one by its direction from the kid's side, then the extras.
    #[test]
    fn a_contact_row_says_which_way_calls_go() {
        use crate::handlers::calls_form::contact_row;
        use crate::i18n::Lang;
        let row = |calls, texts, home, mms| contact_row(Lang::En, calls, texts, home, mms);
        let s = |v: &str| v.to_string();
        assert_eq!(
            row((true, true), (true, true), true, true),
            (s("Calls and texts"), Some(s("Home")))
        );
        assert_eq!(
            row((true, true), (true, true), true, false),
            (s("Calls and texts"), Some(s("Home · no pictures")))
        );
        assert_eq!(
            row((true, true), (false, false), false, false),
            (s("Calls only"), None)
        );
        assert_eq!(
            row((false, false), (true, true), true, true),
            (s("Texts only"), None)
        );
        assert_eq!(
            row((false, false), (false, false), true, true),
            (s("No calls or texts"), None)
        );
        // Home only for a contact in the phone book, as the launcher shows it (qa-31-s8-code L2).
        assert_eq!(
            row((true, false), (false, false), true, true),
            (s("Calls in"), Some(s("No texts")))
        );
        // Mormor, migrated from "Bare innkommende": both directions named, "in" from the kid's side.
        assert_eq!(
            row((true, false), (true, false), true, true),
            (s("Calls in"), Some(s("Texts in")))
        );
        assert_eq!(
            row((false, true), (true, true), true, false),
            (
                s("Calls out"),
                Some(s("Texts both ways · Home · no pictures"))
            )
        );
        assert_eq!(
            row((true, true), (false, true), false, true),
            (s("Calls both ways"), Some(s("Texts out")))
        );
        assert_eq!(
            row((false, false), (true, false), false, true),
            (s("No calls"), Some(s("Texts in")))
        );
        assert_eq!(
            contact_row(Lang::Nb, (true, false), (true, false), false, true),
            (s("Anrop inn"), Some(s("Melding inn")))
        );
    }

    /// Every finding's words (design 31 §2.2b, §4.2): the title is the Attention row's, the
    /// sentence has no package name, adb command or raw code - those sit behind the ⓘ - and its
    /// times are local; only "waiting" isn't a warning.
    #[test]
    fn findings_read_as_short_local_notes() {
        let zone = Zone::from_setting("Europe/Oslo");
        // 12:00 UTC = 14:00 in Oslo (summer time).
        let now = Utc.with_ymd_and_hms(2026, 7, 1, 12, 0, 0).unwrap();
        let earlier = Utc.with_ymd_and_hms(2026, 7, 1, 8, 58, 0).unwrap();
        let later = Utc.with_ymd_and_hms(2026, 7, 1, 12, 55, 0).unwrap();
        let package = "com.example.dialer";
        let all = [
            Finding::EmergencyCall { at: earlier },
            Finding::CallbackWindow { until: later },
            Finding::CallScreenFailed { at: earlier },
            Finding::Waiting {
                report: Some(earlier),
            },
            Finding::Unconfirmed {
                changed: Some(earlier),
                report: Some(earlier),
            },
            Finding::DialerNotAllowed {
                dialer: package.to_string(),
            },
            Finding::MessagesHidden {
                sms_app: package.to_string(),
            },
            Finding::FailClosed,
            Finding::NotPhoneApp,
            Finding::AnyoneCanCall,
            Finding::CallLogUnreadable,
            Finding::RulesAfterRestart { unreadable: true },
            Finding::RulesAfterRestart { unreadable: false },
            Finding::Reported {
                error: "setDefaultDialerApplication: IllegalArgumentException".to_string(),
            },
            Finding::SmsAppAllowed {
                sms_app: package.to_string(),
            },
            Finding::SmsNotOurs,
            Finding::SmsHoldFull { until: Some(later) },
            Finding::SmsHoldFull { until: None },
            Finding::SmsParseFailures { count: 2 },
            Finding::MmsUnchecked { can_allow: false },
            Finding::MmsUnchecked { can_allow: true },
            Finding::MmsNoData,
            Finding::OwnNumberMismatch {
                slot: 1,
                sim: "+4790000002".to_string(),
            },
            Finding::SmsRoleKept,
            Finding::NoCallers,
            Finding::NoTexters,
            Finding::BlockedCleared { at: earlier },
            Finding::BlockedLeft { count: 2 },
        ];
        let mut kinds: Vec<_> = all.iter().map(Finding::problem).collect();
        kinds.dedup();
        assert_eq!(kinds, super::CallProblem::ALL, "one finding per problem");
        for finding in &all {
            let note = finding.note(&zone, now);
            assert_eq!(note.title, finding.problem().title(crate::i18n::Lang::En));
            // Waiting, and design 77's rows a parent can't act on, aren't warnings.
            assert_eq!(
                note.warning,
                !matches!(
                    finding,
                    Finding::Waiting { .. }
                        | Finding::SmsParseFailures { .. }
                        | Finding::MmsUnchecked { .. }
                        | Finding::MmsNoData
                        | Finding::SmsRoleKept
                        | Finding::SmsAppAllowed { .. }
                )
            );
            // Design 113 D1 P1: the KEEPs show their sentence under the title (`sub`, at most six
            // words beside the times); every other sentence is behind the ⓘ.
            let visible = matches!(
                finding,
                Finding::EmergencyCall { .. }
                    | Finding::CallbackWindow { .. }
                    | Finding::CallScreenFailed { .. }
            );
            // A cleared blocked number shows its time and keeps what happened behind the ⓘ.
            let timed = matches!(finding, Finding::BlockedCleared { .. });
            assert_eq!(note.sub.is_some(), visible || timed, "{finding:?}");
            assert_eq!(note.detail.is_some(), !visible, "{finding:?}");
            let detail = note.sub.or(note.detail).unwrap();
            assert!(detail.split_whitespace().count() <= 40, "{detail}");
            for raw in [
                package,
                "adb",
                "UTC",
                "role",
                "launcher",
                "Exception",
                "08:58",
                "12:55",
            ] {
                assert!(!detail.contains(raw), "{raw} in {detail}");
            }
        }
        let detail = |f: &Finding| {
            let note = f.note(&zone, now);
            note.sub.or(note.detail).unwrap()
        };
        assert!(detail(&all[0]).contains("(10:58)"), "{}", detail(&all[0]));
        assert!(detail(&all[1]).contains("until 14:55"));
        assert!(
            detail(&all[3]).contains("(10:58 · 3 h ago)"),
            "{}",
            detail(&all[3])
        );
        // True with and without JS, whatever the reload does (qa-31-s8-code L1).
        assert!(detail(&all[3]).ends_with("Reload the page in a minute."));
        assert!(!detail(&all[3]).contains("reloads"));
        assert!(detail(&all[4]).contains("at 10:58"));
        // The expert parts are behind the ⓘ.
        let fix = |f: &Finding| f.note(&zone, now).fix.unwrap_or_default();
        assert!(fix(&all[5]).contains(package));
        assert!(fix(&all[13]).contains("IllegalArgumentException"));
    }
}
