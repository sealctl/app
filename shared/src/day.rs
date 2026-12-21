//! A machine's day (24 hours from its first approval), and dates in the phone's local time, for
//! which the phone passes its current UTC offset.

const DAY: i64 = 24 * 60 * 60_000;
/// How long a machine's day lasts from its first approval (SPEC.md 9.3).
pub const DAY_MS: u64 = DAY as u64;

/// The end of a machine's day that began at `first_approval`: exactly 24 hours later, whatever
/// the clock on the wall, the time zone or daylight saving time do meanwhile.
#[uniffi::export]
pub fn day_end(first_approval: u64) -> u64 {
    first_approval.saturating_add(DAY_MS)
}

/// `YYYY-MM-DD` of a Unix ms time at a UTC offset.
#[uniffi::export]
pub fn local_date(time: u64, utc_offset_secs: i32) -> String {
    let days = (time as i64 + i64::from(utc_offset_secs) * 1000).div_euclid(DAY);
    let (y, m, d) = civil_from_days(days);
    format!("{y:04}-{m:02}-{d:02}")
}

/// `YYYY-MM` of a Unix ms time at a UTC offset.
pub fn local_month(time: u64, utc_offset_secs: i32) -> String {
    local_date(time, utc_offset_secs)[..7].to_owned()
}

/// Days since 1970-01-01 to (year, month, day); Howard Hinnant's algorithm.
fn civil_from_days(z: i64) -> (i64, u32, u32) {
    let z = z + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    (if m <= 2 { y + 1 } else { y }, m, d)
}

/// Days since 1970-01-01 of a `YYYY-MM-DD` date.
pub fn days_from_civil(date: &str) -> Option<i64> {
    let mut it = date.split('-');
    let y: i64 = it.next()?.parse().ok()?;
    let m: i64 = it.next()?.parse().ok()?;
    let d: i64 = it.next()?.parse().ok()?;
    if !(1..=12).contains(&m) || !(1..=31).contains(&d) {
        return None;
    }
    let y = if m <= 2 { y - 1 } else { y };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let mp = if m > 2 { m - 3 } else { m + 9 };
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    Some(era * 146_097 + doe - 719_468)
}

/// The date `days` after `date` (`YYYY-MM-DD`).
#[uniffi::export]
pub fn add_days(date: String, days: i64) -> String {
    match days_from_civil(&date) {
        Some(n) => {
            let (y, m, d) = civil_from_days(n + days);
            format!("{y:04}-{m:02}-{d:02}")
        }
        None => date,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // 2026-11-21T09:02:00Z
    const T: u64 = 1_795_251_720_000;

    #[test]
    fn dates() {
        assert_eq!(local_date(T, 0), "2026-11-21");
        assert_eq!(local_date(T, -10 * 3600), "2026-11-20");
        assert_eq!(local_date(0, 0), "1970-01-01");
        assert_eq!(add_days("2026-11-21".into(), 365), "2027-11-21");
        assert_eq!(add_days("2028-02-28".into(), 1), "2028-02-29");
        assert_eq!(local_month(T, 0), "2026-11");
    }

    #[test]
    fn a_day_ends_exactly_24_hours_after_its_first_approval() {
        // At every minute of the clock, 02:00 included.
        for m in 0..24 * 60 {
            let t = T + m * 60_000;
            assert_eq!(day_end(t), t + 24 * 3_600_000);
        }
    }
}
