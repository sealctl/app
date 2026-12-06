//! When the phone asks, and how (SPEC.md 9.3 levels of asking, 9.6 confirmation levels).
//!
//! `decide` is the one place both apps take these answers from. It never sees a key: it reads
//! the opened request's public fields and the phone's context.

use std::sync::Arc;

use sealctl_core::{Decision, Place as PlaceKind, RefuseReason, Request, RequestKind};

use crate::day::day_end;
use crate::model::{DayRecord, Hold, PlanApprovalRecord, RememberedAnswer, TrustedPlace};
use crate::prune::answer_live;

/// Two hours, the level 3 delay away from a trusted place.
pub const DELAY_SECS: u32 = 7200;
/// How long after `not_before` an approved plan hands out keys.
pub const PLAN_WINDOW_MS: u64 = 30 * 60 * 1000;
/// How long a wrong number holds a machine's sensitive requests.
pub const HOLD_MS: u64 = 60 * 60 * 1000;

/// How the phone answers.
#[derive(uniffi::Enum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum Asking {
    /// Answered with no tap (`automatic_decision`).
    Automatic,
    /// A notification with actions, or the approval card in the foreground.
    OneTap,
    /// A notification that opens the app: levels 2 and 3, `old_words`, unknown kinds.
    InApp,
    /// `report`: answered with `seal_report_reply`, never shown.
    Silent,
    /// Answered at once with `refuse` and no notification (`held`), or with a notice
    /// (`not_near`, `no_biometrics`).
    Refused,
    /// A later part of an approved plan: answered with `seal_plan_keys_reply`.
    PlanKeys,
}

/// The buttons the card and the notification offer, in order.
#[derive(uniffi::Enum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum ReplyOption {
    /// "Allow for this session" (`Session`, or `Remember` when an agent's first use is merged).
    AllowSession,
    /// "Allow" for `agent` (`Remember`) and `keys` (`Session`).
    Allow,
    /// "Allow once" (`Once`).
    AllowOnce,
    /// "Deny".
    Deny,
    /// Level 2 and 3: confirm with biometrics (and the number, plan, delay before it).
    Confirm,
}

/// What biometrics can do on this phone right now.
#[derive(uniffi::Enum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum Biometrics {
    /// Strong biometrics enrolled and usable.
    Available,
    /// No hardware, none enrolled, or only weak (class 2).
    Unavailable,
    /// Locked out after failed tries.
    LockedOut,
    /// Enrolment changed: the gate key was invalidated.
    Changed,
}

/// The phone's context for one request (SPEC.md 9.1 step 4).
#[derive(uniffi::Record, Debug, Clone)]
pub struct DecideContext {
    /// Unix ms.
    pub now: u64,
    /// The phone's UTC offset now.
    pub utc_offset_secs: i32,
    /// The root can be read (device unlocked).
    pub phone_unlocked: bool,
    /// The relay's `near` flag.
    pub near: bool,
    /// The phone is on Wi-Fi or Ethernet.
    pub on_wifi: bool,
    /// The location access the phone has ([`place_kind`]).
    pub location: LocationAccess,
    /// The trusted place the phone is inside; it counts only with [`LocationAccess::Always`].
    pub current_place: Option<String>,
    /// That place also lifts the level 3 delay ([`place_settled`]).
    pub current_place_settled: bool,
    /// This machine's day record.
    pub day: Option<DayRecord>,
    /// Live answers.
    pub answers: Vec<RememberedAnswer>,
    /// The machine's session is Open by its last status.
    pub session_open: bool,
    /// A hold on this machine.
    pub hold: Option<Hold>,
    /// Biometrics on this phone.
    pub biometrics: Biometrics,
    /// An approved plan of this machine.
    pub plan: Option<PlanApprovalRecord>,
}

/// The outcome of `decide`.
#[derive(uniffi::Record, Debug, Clone, PartialEq)]
pub struct Verdict {
    /// How the phone answers.
    pub asking: Asking,
    /// Confirmation level 1 to 3.
    pub level: u8,
    /// The request kind.
    pub kind: RequestKind,
    /// Buttons, in order.
    pub options: Vec<ReplyOption>,
    /// The decision to seal when `asking` is `Automatic`.
    pub automatic: Option<Decision>,
    /// The refusal when `asking` is `Refused`.
    pub refuse: Option<RefuseReason>,
    /// Where the phone is, for the reply.
    pub place: PlaceKind,
    /// Level 2 and 3: the number match comes first.
    pub needs_number: bool,
    /// Level 2 and 3: biometrics (strong, no device credential).
    pub needs_biometrics: bool,
    /// Level 2 without usable biometrics (or after an enrolment change): two words from the card.
    pub needs_card_words: bool,
    /// The plan or object list is shown.
    pub shows_plan: bool,
    /// Seconds the approval waits (level 3 away from a trusted place).
    pub delay_secs: u32,
    /// An `open` from an agent with no answer: "Allow for this session" also remembers.
    pub agent_first_use: bool,
    /// `open` would answer by itself at the current place (the card's last line).
    pub answers_by_itself_here: bool,
}

/// What `decide` reads from a request; the opened `Request` or a test's own.
#[derive(Debug, Clone, Default)]
pub struct RequestFacts {
    /// Kind.
    pub kind: Option<RequestKind>,
    /// `Request::level()`.
    pub level: u8,
    /// `match` was set.
    pub has_match: bool,
    /// Machine key.
    pub machine: String,
    /// Agent uses: (agent, repository id, names).
    pub uses: Vec<(String, String, Vec<String>)>,
    /// Plan hash of an `unseal`.
    pub plan_hash: Option<String>,
    /// The request is part `i` of `n` with `i < n` (acknowledged without asking).
    pub plan_part_pending: bool,
    /// The request asks for keys.
    pub has_keys: bool,
}

impl RequestFacts {
    /// Facts of an opened request.
    pub fn of(request: &Request) -> Self {
        let plan = request.plan();
        Self {
            kind: Some(request.kind()),
            level: request.level(),
            has_match: request.has_match(),
            machine: request.machine(),
            uses: request
                .uses()
                .into_iter()
                .map(|u| (u.agent, u.repository, u.names))
                .collect(),
            plan_hash: plan.as_ref().map(|p| p.hash.clone()),
            plan_part_pending: plan
                .as_ref()
                .is_some_and(|p| !p.complete && p.part.zip(p.parts).is_some_and(|(i, n)| i < n)),
            has_keys: !request.items().is_empty(),
        }
    }
}

/// The location access the phone has (SPEC.md 9.4, 11.9).
#[derive(uniffi::Enum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum LocationAccess {
    /// Not given, or not asked yet.
    Off,
    /// Only while the app is in use (iPhone "While Using the App"; Android without "Allow all
    /// the time"). The phone cannot notice leaving a place, so places do not count.
    WhileInUse,
    /// Always: places are monitored in the background and leaving one is noticed.
    Always,
}

/// The place kind for a reply (SPEC.md 9.4). A phone that cannot notice leaving a place does not
/// know where it is: without location access Always the kind is `none`, as without location at
/// all, never `other` (a 10-minute allowance for being somewhere unknown) and never `trusted`
/// from a place it may have left unseen.
#[uniffi::export]
pub fn place_kind(location: LocationAccess, current_place: Option<String>) -> PlaceKind {
    match (location, current_place) {
        (LocationAccess::Off | LocationAccess::WhileInUse, _) => PlaceKind::NoLocation,
        (LocationAccess::Always, Some(_)) => PlaceKind::Trusted,
        (LocationAccess::Always, None) => PlaceKind::Other,
    }
}

/// How long a newly trusted place waits before it lifts the level 3 delay (SPEC.md 9.6): the
/// same two hours as the delay itself, announced to every paired computer, which can cancel it.
/// Someone holding the unlocked phone cannot trust "here" and skip the wait unseen.
pub const PLACE_SETTLE_MS: u64 = 2 * 3_600_000;

/// The earlier name of [`PLACE_SETTLE_MS`].
pub const MANUAL_PLACE_SETTLE_MS: u64 = PLACE_SETTLE_MS;

/// Whether a trusted place also lifts the level 3 delay at `now`. A place whose trusting was
/// announced (`trust_id`) does once the relay confirmed nobody cancelled it (`trusted_at`), which
/// it can only do two hours after the announcement. A place trusted before announcements: a
/// learned one at once, one added by hand two hours after it was added. Every other comfort of a
/// place starts at once. A place added by hand with `created` 0 was added while the clock was
/// stale and its two hours have not started (the store stamps it once the clock is fresh, 8.1).
#[uniffi::export]
pub fn place_settled(place: TrustedPlace, now: u64) -> bool {
    if place.deleted {
        return false;
    }
    if place.trust_id.is_some() {
        return place.trusted_at != 0;
    }
    !place.manual || (place.created != 0 && now >= place.created.saturating_add(PLACE_SETTLE_MS))
}

/// When a trusted place starts to lift the level 3 delay, Unix ms, for its row and the delay
/// screen: the end of its announcement's two hours, or two hours after a hand-added place was
/// added. 0 when it already does, or when the time is not known yet.
#[uniffi::export]
pub fn place_settles_at(place: TrustedPlace) -> u64 {
    if place.trust_id.is_some() {
        return if place.trusted_at != 0 {
            0
        } else {
            place.trust_from
        };
    }
    if place.manual && place.created != 0 {
        place.created.saturating_add(PLACE_SETTLE_MS)
    } else {
        0
    }
}

/// Why a level 3 action on the phone waits two hours (SPEC.md 11.23), recorded when it starts
/// so its delay screen gives the real reason.
#[derive(uniffi::Enum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum DelayReason {
    /// No wait: at a trusted place that lifts it.
    None,
    /// Location is Always, and the phone is not inside a trusted place.
    Away,
    /// Inside a trusted place that does not lift the wait yet (trusted under two hours ago, not
    /// yet confirmed, or the clock can't be checked).
    Unsettled,
    /// Trusted places exist, but location is not "Allow all the time" (or not given), so they
    /// count for nothing.
    NoAlways,
    /// No trusted places at all.
    PlacesOff,
}

impl DelayReason {
    /// The code kept with a delayed action ([`crate::model::DelayedAction::reason`]).
    pub fn code(self) -> &'static str {
        match self {
            DelayReason::None => "",
            DelayReason::Away => "away",
            DelayReason::Unsettled => "unsettled",
            DelayReason::NoAlways => "no_always",
            DelayReason::PlacesOff => "places_off",
        }
    }
}

/// The code of a [`DelayReason`], as kept with a delayed action.
#[uniffi::export]
pub fn delay_reason_code(reason: DelayReason) -> String {
    reason.code().to_owned()
}

/// The reason for a level 3 wait from where the phone is: `location` access, the trusted place it
/// is inside (`here`, if any), whether that place lifts the wait now (`settled`), and whether any
/// trusted place exists.
#[uniffi::export]
pub fn delay_reason(
    location: LocationAccess,
    here: Option<TrustedPlace>,
    settled: bool,
    any_places: bool,
) -> DelayReason {
    match (location, here) {
        (LocationAccess::Always, Some(_)) if settled => DelayReason::None,
        (LocationAccess::Always, Some(_)) => DelayReason::Unsettled,
        _ if !any_places => DelayReason::PlacesOff,
        (LocationAccess::Always, None) => DelayReason::Away,
        _ => DelayReason::NoAlways,
    }
}

/// Whether every agent use has a live answer at `now` (not removed, within its 90 days).
/// A use that names no key has none.
fn uses_answered(
    uses: &[(String, String, Vec<String>)],
    answers: &[RememberedAnswer],
    now: u64,
) -> bool {
    uses.iter().all(|(agent, repo, names)| {
        !names.is_empty()
            && names.iter().all(|n| {
                answers.iter().any(|a| {
                    answer_live(a, now)
                        && &a.agent == agent
                        && &a.repo_id == repo
                        && &a.key_name == n
                })
            })
    })
}

/// How far the phone's clock may read before a day's first approval and the day still count:
/// small corrections of the clock, not a clock set back.
pub const DAY_CLOCK_BACK_MS: u64 = 5 * 60 * 1000;

/// The day record is current: not ended. It ends at the first of: its recorded end (02:00 by
/// the UTC offset at the first approval, or 24 hours), and 02:00 by the offset the phone has
/// now, so a change of daylight saving time or of time zone never makes the day run past
/// 02:00 on the phone's clock. A clock that reads earlier than the first approval (set back)
/// ends it too.
pub fn day_active(day: &DayRecord, now: u64, utc_offset_secs: i32) -> bool {
    let by_offset_now = day_end(day.first_approval, utc_offset_secs);
    let ends = if day.ends > 0 {
        day.ends.min(by_offset_now)
    } else {
        by_offset_now
    };
    now < ends && now.saturating_add(DAY_CLOCK_BACK_MS) >= day.first_approval
}

/// Decides one opened request.
#[uniffi::export]
pub fn decide(request: Arc<Request>, ctx: DecideContext) -> Verdict {
    decide_facts(&RequestFacts::of(&request), &ctx)
}

fn verdict(kind: RequestKind, level: u8, place: PlaceKind) -> Verdict {
    Verdict {
        asking: Asking::OneTap,
        level,
        kind,
        options: Vec::new(),
        automatic: None,
        refuse: None,
        place,
        needs_number: false,
        needs_biometrics: false,
        needs_card_words: false,
        shows_plan: false,
        delay_secs: 0,
        agent_first_use: false,
        answers_by_itself_here: false,
    }
}

/// [`decide`] on facts; the rules of SPEC.md 9.3 and 9.6.
pub fn decide_facts(f: &RequestFacts, ctx: &DecideContext) -> Verdict {
    use ReplyOption::*;
    let kind = f.kind.unwrap_or(RequestKind::Unknown);
    let place = place_kind(ctx.location, ctx.current_place.clone());
    // The trusted place the phone is inside, when that counts.
    let here = ctx
        .current_place
        .as_ref()
        .filter(|_| place == PlaceKind::Trusted);
    let level = f.level.clamp(1, 3);
    let mut v = verdict(kind, level, place);
    let near = ctx.near && ctx.on_wifi;

    if kind == RequestKind::Report {
        v.asking = Asking::Silent;
        v.level = 1;
        return v;
    }
    if kind == RequestKind::Unknown {
        v.asking = Asking::InApp;
        v.level = 3;
        v.options = vec![Deny];
        return v;
    }

    // A later request of an approved plan (same machine and hash) is answered without asking.
    if kind == RequestKind::Unseal {
        if let (Some(plan), Some(hash)) = (&ctx.plan, &f.plan_hash) {
            if plan.machine == f.machine
                && &plan.plan_hash == hash
                && plan.state != "cancelled"
                && ctx.now >= plan.not_before
                && ctx.now <= plan.not_before + PLAN_WINDOW_MS
            {
                v.asking = Asking::PlanKeys;
                return v;
            }
        }
        if f.plan_part_pending {
            // A part other than the last: acknowledged, the whole plan is shown with the last part.
            v.asking = Asking::Silent;
            return v;
        }
    }

    if level == 1 {
        match kind {
            RequestKind::Open => {
                v.options = vec![AllowSession, AllowOnce, Deny];
                let answered = uses_answered(&f.uses, &ctx.answers, ctx.now);
                v.agent_first_use = !answered;
                let day_here = ctx.day.as_ref().is_some_and(|d| {
                    day_active(d, ctx.now, ctx.utc_offset_secs)
                        && d.place_id.is_some()
                        && d.place_id.as_ref() == here
                });
                let auto = day_here && near && ctx.phone_unlocked && answered;
                v.answers_by_itself_here = here.is_some() && answered;
                if auto {
                    v.asking = Asking::Automatic;
                    v.automatic = Some(Decision::Session { place });
                }
            }
            RequestKind::Agent => {
                v.options = vec![Allow, AllowOnce, Deny];
                v.agent_first_use = true;
                // An answer covers the named keys only; any other keys follow the `keys` rule.
                if uses_answered(&f.uses, &ctx.answers, ctx.now)
                    && !f.uses.is_empty()
                    && (!f.has_keys || ctx.session_open)
                {
                    v.asking = Asking::Automatic;
                    v.agent_first_use = false;
                    v.automatic = Some(Decision::Session { place });
                }
            }
            // Allow once stays first: the key's own approval is the reason it asks. Allow for this
            // session keeps it on the machine until the lock (sealctl 0.7.4; an older CLI uses it once).
            RequestKind::Own => v.options = vec![AllowOnce, AllowSession, Deny],
            RequestKind::Keys => {
                v.options = vec![Allow, Deny];
                if ctx.phone_unlocked && ctx.session_open {
                    v.asking = Asking::Automatic;
                    v.automatic = Some(Decision::Session { place });
                }
            }
            // A machine cannot lower a level; these kinds are level 2 by the core.
            _ => {
                v.level = 2;
                return sensitive(v, f, ctx, near);
            }
        }
        // The phone must be unlocked to hand out keys automatically; a locked phone asks.
        if v.asking == Asking::Automatic && f.has_keys && !ctx.phone_unlocked {
            v.asking = Asking::OneTap;
            v.automatic = None;
        }
        return v;
    }
    sensitive(v, f, ctx, near)
}

/// Levels 2 and 3 (SPEC.md 9.6).
fn sensitive(mut v: Verdict, f: &RequestFacts, ctx: &DecideContext, near: bool) -> Verdict {
    v.asking = Asking::InApp;
    v.options = vec![ReplyOption::Confirm, ReplyOption::Deny];
    v.shows_plan = true;
    v.needs_biometrics = true;
    if ctx.hold.as_ref().is_some_and(|h| ctx.now < h.until) {
        return refuse(v, RefuseReason::Held);
    }
    if v.kind == RequestKind::OldWords {
        // The old words are typed (11.15): Face ID or the passcode first, as for restore.
        v.needs_biometrics = false;
        return v;
    }
    match ctx.biometrics {
        Biometrics::Available => {}
        Biometrics::Changed => v.needs_card_words = true,
        Biometrics::Unavailable | Biometrics::LockedOut => {
            if v.level >= 3 {
                return refuse(v, RefuseReason::NoBiometrics);
            }
            v.needs_card_words = true;
            v.needs_biometrics = false;
        }
    }
    if v.level >= 3 {
        if !f.has_match {
            return refuse(v, RefuseReason::NotNear);
        }
        v.needs_number = true;
        if v.place != PlaceKind::Trusted || !ctx.current_place_settled {
            v.delay_secs = DELAY_SECS;
        }
    } else if !near {
        if f.has_match {
            v.needs_number = true;
        } else {
            return refuse(v, RefuseReason::NotNear);
        }
    }
    v
}

fn refuse(mut v: Verdict, err: RefuseReason) -> Verdict {
    v.asking = Asking::Refused;
    v.refuse = Some(err);
    v.options = Vec::new();
    v
}

#[cfg(test)]
mod tests {
    use super::*;

    const NOW: u64 = 1_795_251_720_000;

    fn ctx() -> DecideContext {
        DecideContext {
            now: NOW,
            utc_offset_secs: 0,
            phone_unlocked: true,
            near: true,
            on_wifi: true,
            location: LocationAccess::Always,
            current_place: Some("desk".into()),
            current_place_settled: true,
            day: Some(DayRecord {
                machine: "m".into(),
                first_approval: NOW - 3_600_000,
                place_id: Some("desk".into()),
                ends: 0,
            }),
            answers: vec![answer("claude", "OPENAI_API_KEY", "github.com/acme/shop")],
            session_open: true,
            hold: None,
            biometrics: Biometrics::Available,
            plan: None,
        }
    }

    fn answer(agent: &str, key: &str, repo: &str) -> RememberedAnswer {
        RememberedAnswer {
            agent: agent.into(),
            key_name: key.into(),
            repo_id: repo.into(),
            created: NOW - 86_400_000,
            last_used: NOW - 3_600_000,
            ..RememberedAnswer::default()
        }
    }

    fn facts(kind: RequestKind, level: u8) -> RequestFacts {
        RequestFacts {
            kind: Some(kind),
            level,
            machine: "m".into(),
            has_keys: true,
            ..RequestFacts::default()
        }
    }

    fn with_use(mut f: RequestFacts, key: &str) -> RequestFacts {
        f.uses = vec![(
            "claude".into(),
            "github.com/acme/shop".into(),
            vec![key.into()],
        )];
        f
    }

    #[test]
    fn without_location_always_a_place_counts_for_nothing() {
        // Location only while the app is in use: the phone cannot notice leaving, so a place it
        // last knew does not answer by itself, and the reply carries `none` (1 hour), never
        // `other` (10 minutes) and never `trusted`.
        let f = with_use(facts(RequestKind::Open, 1), "OPENAI_API_KEY");
        let mut c = ctx();
        c.location = LocationAccess::WhileInUse;
        let v = decide_facts(&f, &c);
        assert_eq!(
            (v.asking, v.place, v.answers_by_itself_here),
            (Asking::OneTap, PlaceKind::NoLocation, false)
        );
        // The same with no place known: `none`, as with location off.
        c.current_place = None;
        assert_eq!(decide_facts(&f, &c).place, PlaceKind::NoLocation);
        c.location = LocationAccess::Off;
        assert_eq!(decide_facts(&f, &c).place, PlaceKind::NoLocation);
        // With Always, away from every place is `other`.
        c.location = LocationAccess::Always;
        assert_eq!(decide_facts(&f, &c).place, PlaceKind::Other);
        // An agent's remembered answer and an Open session still answer by themselves, with
        // the `none` place kind.
        let mut c = ctx();
        c.location = LocationAccess::WhileInUse;
        let v = decide_facts(
            &with_use(facts(RequestKind::Agent, 1), "OPENAI_API_KEY"),
            &c,
        );
        assert_eq!(
            (v.asking, v.automatic),
            (
                Asking::Automatic,
                Some(Decision::Session {
                    place: PlaceKind::NoLocation
                })
            )
        );
    }

    #[test]
    fn open_automatic_only_when_every_condition_holds() {
        let f = with_use(facts(RequestKind::Open, 1), "OPENAI_API_KEY");
        let v = decide_facts(&f, &ctx());
        assert_eq!(v.asking, Asking::Automatic);
        assert_eq!(
            v.automatic,
            Some(Decision::Session {
                place: PlaceKind::Trusted
            })
        );

        type Breaker = Box<dyn Fn(&mut DecideContext)>;
        let breakers: Vec<Breaker> = vec![
            Box::new(|c| c.day = None),
            Box::new(|c| c.day.as_mut().unwrap().place_id = Some("home".into())),
            Box::new(|c| c.day.as_mut().unwrap().first_approval = NOW - 15 * 3_600_000),
            Box::new(|c| c.current_place = None),
            Box::new(|c| c.near = false),
            Box::new(|c| c.on_wifi = false),
            Box::new(|c| c.phone_unlocked = false),
            Box::new(|c| c.answers.clear()),
        ];
        for b in breakers {
            let mut c = ctx();
            b(&mut c);
            let v = decide_facts(&f, &c);
            assert_eq!(v.asking, Asking::OneTap);
            assert_eq!(
                v.options,
                vec![
                    ReplyOption::AllowSession,
                    ReplyOption::AllowOnce,
                    ReplyOption::Deny
                ]
            );
        }
    }

    /// 2026-11-21T00:00:00Z.
    const MIDNIGHT: u64 = 1_795_219_200_000;
    const H: u64 = 3_600_000;

    fn day_at(first_approval: u64, utc_offset_secs: i32) -> DayRecord {
        DayRecord {
            machine: "m".into(),
            first_approval,
            place_id: Some("desk".into()),
            ends: day_end(first_approval, utc_offset_secs),
        }
    }

    #[test]
    fn day_ends_at_two_by_the_clock_on_the_wall_after_daylight_saving_starts() {
        // A zone that moves its clocks from 00:00 (UTC-4) to 01:00 (UTC-3), as Santiago does.
        // First approval at 20:00 UTC-4; the wall shows 02:00 at 05:00 UTC.
        let day = day_at(MIDNIGHT, -4 * 3600);
        assert!(day_active(&day, MIDNIGHT + 5 * H - 1, -3 * 3600));
        assert!(!day_active(&day, MIDNIGHT + 5 * H + 30 * 60_000, -3 * 3600));
        // Without the change, the day runs to 02:00 UTC-4 as before.
        assert!(day_active(&day, MIDNIGHT + 6 * H - 1, -4 * 3600));
        assert!(!day_active(&day, MIDNIGHT + 6 * H, -4 * 3600));
    }

    #[test]
    fn day_ends_at_two_where_the_phone_is_now() {
        // First approval at 19:30 in UTC-5; the phone is now in UTC+1, where it is 03:30.
        let day = day_at(MIDNIGHT + 30 * 60_000, -5 * 3600);
        assert!(!day_active(&day, MIDNIGHT + 2 * H + 30 * 60_000, 3600));
        // Going west, the day still ends by the old zone's 02:00 (or 24 hours): first approval
        // at 10:00 UTC+1 ends at 02:00 UTC+1, 01:00 UTC, though it is only 20:00 in UTC-5.
        let day = day_at(MIDNIGHT + 9 * H, 3600);
        assert!(day_active(&day, MIDNIGHT + 25 * H - 1, -5 * 3600));
        assert!(!day_active(&day, MIDNIGHT + 25 * H, -5 * 3600));
    }

    #[test]
    fn a_clock_set_back_does_not_stretch_the_day() {
        let day = day_at(MIDNIGHT + 9 * H, 0);
        assert!(day_active(&day, MIDNIGHT + 9 * H, 0));
        // The phone's clock now reads two hours before the day's first approval.
        assert!(!day_active(&day, MIDNIGHT + 7 * H, 0));
        let f = with_use(facts(RequestKind::Open, 1), "OPENAI_API_KEY");
        let mut c = ctx();
        c.day = Some(DayRecord {
            first_approval: NOW + 2 * H,
            ends: NOW + 24 * H,
            ..c.day.unwrap()
        });
        assert_eq!(decide_facts(&f, &c).asking, Asking::OneTap);
    }

    #[test]
    fn an_answer_past_its_lifetime_answers_nothing_before_it_is_pruned() {
        let mut c = ctx();
        c.answers[0].created = NOW - 200 * 86_400_000;
        c.answers[0].last_used = NOW - 91 * 86_400_000;
        let v = decide_facts(
            &with_use(facts(RequestKind::Agent, 1), "OPENAI_API_KEY"),
            &c,
        );
        assert_eq!((v.asking, v.agent_first_use), (Asking::OneTap, true));
        let v = decide_facts(&with_use(facts(RequestKind::Open, 1), "OPENAI_API_KEY"), &c);
        assert_eq!((v.asking, v.agent_first_use), (Asking::OneTap, true));
        // Used 89 days ago: still answers.
        c.answers[0].last_used = NOW - 89 * 86_400_000;
        let v = decide_facts(
            &with_use(facts(RequestKind::Agent, 1), "OPENAI_API_KEY"),
            &c,
        );
        assert_eq!(v.asking, Asking::Automatic);
    }

    #[test]
    fn open_from_agent_without_answer_is_first_use() {
        let f = with_use(facts(RequestKind::Open, 1), "AWS_KEY");
        let v = decide_facts(&f, &ctx());
        assert_eq!(v.asking, Asking::OneTap);
        assert!(v.agent_first_use);
    }

    #[test]
    fn agent_own_keys() {
        let v = decide_facts(
            &with_use(facts(RequestKind::Agent, 1), "OPENAI_API_KEY"),
            &ctx(),
        );
        assert_eq!(v.asking, Asking::Automatic);
        let v = decide_facts(&with_use(facts(RequestKind::Agent, 1), "OTHER"), &ctx());
        assert_eq!((v.asking, v.agent_first_use), (Asking::OneTap, true));
        // A use that names no key is not an answered one.
        let mut f = facts(RequestKind::Agent, 1);
        f.uses = vec![("claude".into(), "github.com/acme/shop".into(), vec![])];
        assert_eq!(decide_facts(&f, &ctx()).asking, Asking::OneTap);
        f.has_keys = false;
        assert_eq!(decide_facts(&f, &ctx()).asking, Asking::OneTap);
        // Keys on an answered `agent` need an Open session, as `keys` does.
        let mut c = ctx();
        c.session_open = false;
        let f = with_use(facts(RequestKind::Agent, 1), "OPENAI_API_KEY");
        assert_eq!(decide_facts(&f, &c).asking, Asking::OneTap);
        let mut f = f;
        f.has_keys = false;
        assert_eq!(decide_facts(&f, &c).asking, Asking::Automatic);
        assert_eq!(
            v.options,
            vec![
                ReplyOption::Allow,
                ReplyOption::AllowOnce,
                ReplyOption::Deny
            ]
        );

        let v = decide_facts(&facts(RequestKind::Own, 1), &ctx());
        assert_eq!(
            (v.asking, v.options.clone()),
            (
                Asking::OneTap,
                vec![
                    ReplyOption::AllowOnce,
                    ReplyOption::AllowSession,
                    ReplyOption::Deny
                ]
            )
        );

        let v = decide_facts(&facts(RequestKind::Keys, 1), &ctx());
        assert_eq!(v.asking, Asking::Automatic);
        let mut c = ctx();
        c.session_open = false;
        assert_eq!(
            decide_facts(&facts(RequestKind::Keys, 1), &c).asking,
            Asking::OneTap
        );
        let mut c = ctx();
        c.phone_unlocked = false;
        assert_eq!(
            decide_facts(&facts(RequestKind::Keys, 1), &c).asking,
            Asking::OneTap
        );
    }

    #[test]
    fn report_unknown_and_place_kinds() {
        assert_eq!(
            decide_facts(&facts(RequestKind::Report, 1), &ctx()).asking,
            Asking::Silent
        );
        let v = decide_facts(&facts(RequestKind::Unknown, 1), &ctx());
        assert_eq!(
            (v.asking, v.level, v.options.clone()),
            (Asking::InApp, 3, vec![ReplyOption::Deny])
        );
        use LocationAccess::*;
        assert_eq!(place_kind(Off, Some("x".into())), PlaceKind::NoLocation);
        assert_eq!(place_kind(Off, None), PlaceKind::NoLocation);
        assert_eq!(place_kind(Always, None), PlaceKind::Other);
        assert_eq!(place_kind(Always, Some("x".into())), PlaceKind::Trusted);
        // Location only while the app is in use: leaving a place goes unnoticed, so the phone
        // does not know where it is. Neither trusted (a place it may have left) nor other.
        assert_eq!(place_kind(WhileInUse, None), PlaceKind::NoLocation);
        assert_eq!(
            place_kind(WhileInUse, Some("x".into())),
            PlaceKind::NoLocation
        );
    }

    #[test]
    fn level_two_proximity() {
        let f = facts(RequestKind::Unseal, 2);
        let v = decide_facts(&f, &ctx());
        assert_eq!(v.asking, Asking::InApp);
        assert!(v.needs_biometrics && !v.needs_number && v.shows_plan);
        assert_eq!(v.delay_secs, 0);

        // Near only counts on Wi-Fi.
        let mut c = ctx();
        c.on_wifi = false;
        let v = decide_facts(&f, &c);
        assert_eq!(v.refuse, Some(RefuseReason::NotNear));
        let mut fm = f.clone();
        fm.has_match = true;
        let v = decide_facts(&fm, &c);
        assert!(v.needs_number);
        assert_eq!(v.asking, Asking::InApp);
    }

    #[test]
    fn hand_added_places_settle_after_two_hours() {
        let learned = TrustedPlace {
            id: "p".into(),
            created: NOW,
            ..TrustedPlace::default()
        };
        assert!(place_settled(learned.clone(), NOW));
        assert_eq!(place_settles_at(learned.clone()), 0);
        let manual = TrustedPlace {
            manual: true,
            ..learned
        };
        assert_eq!(PLACE_SETTLE_MS, 2 * H);
        assert!(!place_settled(manual.clone(), NOW));
        assert!(!place_settled(manual.clone(), NOW + PLACE_SETTLE_MS - 1));
        assert!(place_settled(manual.clone(), NOW + PLACE_SETTLE_MS));
        assert_eq!(place_settles_at(manual.clone()), NOW + 2 * H);
        assert!(!place_settled(
            TrustedPlace {
                deleted: true,
                ..manual
            },
            NOW + 2 * PLACE_SETTLE_MS
        ));
    }

    /// A place whose trusting was announced lifts the wait only once the relay confirmed nobody
    /// cancelled the announcement, however long ago it was added, learned or by hand.
    #[test]
    fn an_announced_place_settles_only_when_confirmed() {
        for manual in [false, true] {
            let p = TrustedPlace {
                id: "p".into(),
                created: NOW,
                manual,
                trust_id: Some("d1".into()),
                trust_from: NOW + 2 * H,
                ..TrustedPlace::default()
            };
            assert!(!place_settled(p.clone(), NOW + 30 * 24 * H));
            assert_eq!(place_settles_at(p.clone()), NOW + 2 * H);
            let confirmed = TrustedPlace {
                trusted_at: NOW + 2 * H + 1,
                ..p
            };
            assert!(place_settled(confirmed.clone(), NOW + 2 * H + 1));
            assert_eq!(place_settles_at(confirmed), 0);
        }
    }

    #[test]
    fn the_reason_for_a_wait() {
        let home = TrustedPlace {
            id: "p".into(),
            ..TrustedPlace::default()
        };
        use DelayReason::*;
        use LocationAccess::*;
        assert_eq!(delay_reason(Always, Some(home.clone()), true, true), None);
        assert_eq!(
            delay_reason(Always, Some(home.clone()), false, true),
            Unsettled
        );
        assert_eq!(delay_reason(Always, Option::None, false, true), Away);
        assert_eq!(delay_reason(Always, Option::None, false, false), PlacesOff);
        assert_eq!(
            delay_reason(WhileInUse, Option::None, false, true),
            NoAlways
        );
        assert_eq!(delay_reason(Off, Option::None, false, true), NoAlways);
        assert_eq!(delay_reason(Off, Option::None, false, false), PlacesOff);
    }

    #[test]
    fn rewrap_and_seal_are_level_two() {
        // The core reports these as level 2; a level 1 fact for rewrap is raised.
        let v = decide_facts(&facts(RequestKind::Rewrap, 1), &ctx());
        assert_eq!((v.asking, v.level), (Asking::InApp, 2));
        let v = decide_facts(&facts(RequestKind::Keys, 2), &ctx());
        assert_eq!((v.asking, v.level), (Asking::InApp, 2));
    }

    #[test]
    fn level_three_number_delay_biometrics() {
        let mut f = facts(RequestKind::Unseal, 3);
        // No number: refused not_near even when near.
        assert_eq!(decide_facts(&f, &ctx()).refuse, Some(RefuseReason::NotNear));
        f.has_match = true;
        let v = decide_facts(&f, &ctx());
        assert!(v.needs_number && v.needs_biometrics);
        assert_eq!(v.delay_secs, 0);
        let mut c = ctx();
        c.current_place = None;
        assert_eq!(decide_facts(&f, &c).delay_secs, DELAY_SECS);
        c.location = LocationAccess::Off;
        let v = decide_facts(&f, &c);
        assert_eq!((v.delay_secs, v.place), (DELAY_SECS, PlaceKind::NoLocation));
        // Inside the place but location only while in use: the delay stays.
        let mut c = ctx();
        c.location = LocationAccess::WhileInUse;
        let v = decide_facts(&f, &c);
        assert_eq!((v.delay_secs, v.place), (DELAY_SECS, PlaceKind::NoLocation));
        // a trusted place that has not settled yet (added by hand under 24 hours ago): the place
        // stays trusted for comfort, the delay stays
        let mut c = ctx();
        c.current_place_settled = false;
        let v = decide_facts(&f, &c);
        assert_eq!((v.delay_secs, v.place), (DELAY_SECS, PlaceKind::Trusted));

        for b in [Biometrics::Unavailable, Biometrics::LockedOut] {
            let mut c = ctx();
            c.biometrics = b;
            assert_eq!(
                decide_facts(&f, &c).refuse,
                Some(RefuseReason::NoBiometrics)
            );
            let v2 = decide_facts(&facts(RequestKind::Unseal, 2), &c);
            assert!(v2.needs_card_words && !v2.needs_biometrics && v2.refuse.is_none());
        }
        let mut c = ctx();
        c.biometrics = Biometrics::Changed;
        let v = decide_facts(&f, &c);
        assert!(v.needs_card_words && v.needs_biometrics);
    }

    #[test]
    fn holds_refuse_quietly() {
        let mut c = ctx();
        c.hold = Some(Hold {
            machine: "m".into(),
            until: NOW + 1,
        });
        let v = decide_facts(&facts(RequestKind::Unseal, 2), &c);
        assert_eq!(
            (v.asking, v.refuse),
            (Asking::Refused, Some(RefuseReason::Held))
        );
        // Level 1 is not held.
        assert_eq!(
            decide_facts(&facts(RequestKind::Own, 1), &c).asking,
            Asking::OneTap
        );
        c.hold.as_mut().unwrap().until = NOW;
        assert_eq!(
            decide_facts(&facts(RequestKind::Unseal, 2), &c).asking,
            Asking::InApp
        );
    }

    #[test]
    fn plan_window() {
        let mut f = facts(RequestKind::Unseal, 3);
        f.has_match = true;
        f.plan_hash = Some("h".into());
        let mut c = ctx();
        c.plan = Some(PlanApprovalRecord {
            machine: "m".into(),
            plan_hash: "h".into(),
            not_before: NOW - 1000,
            state: "approved".into(),
            ..PlanApprovalRecord::default()
        });
        assert_eq!(decide_facts(&f, &c).asking, Asking::PlanKeys);
        c.plan.as_mut().unwrap().not_before = NOW - PLAN_WINDOW_MS - 1;
        assert_eq!(decide_facts(&f, &c).asking, Asking::InApp);
        c.plan.as_mut().unwrap().not_before = NOW + 1;
        assert_eq!(decide_facts(&f, &c).asking, Asking::InApp);
        c.plan.as_mut().unwrap().not_before = NOW;
        c.plan.as_mut().unwrap().plan_hash = "other".into();
        assert_eq!(decide_facts(&f, &c).asking, Asking::InApp);
        f.plan_part_pending = true;
        assert_eq!(decide_facts(&f, &c).asking, Asking::Silent);
    }
}
