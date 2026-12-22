//! Reconnect deadline for `copi client`.
//!
//! Pure time bookkeeping with an injected clock (`Instant` values are passed
//! in), so every decision is unit-testable without sleeping.

use std::time::{Duration, Instant};

/// How long the client keeps trying to reach the server, counted from the
/// client start or from the last time a connection ended, before giving up.
pub const RECONNECT_TIMEOUT: Duration = Duration::from_secs(300);

/// Tracks how long the client has been continuously failing to connect.
///
/// The clock starts at construction (client start, so the very first connect
/// attempt is covered) and is restarted with [`reset`](Self::reset) whenever a
/// connection was established.
#[derive(Debug, Clone, Copy)]
pub struct ReconnectDeadline {
    timeout: Duration,
    since: Instant,
}

impl ReconnectDeadline {
    pub fn new(timeout: Duration, now: Instant) -> Self {
        Self {
            timeout,
            since: now,
        }
    }

    /// Restart the clock: a connection worked, so a fresh `timeout` starts at `now`.
    pub fn reset(&mut self, now: Instant) {
        self.since = now;
    }

    /// Time left before giving up; zero once the deadline has been reached.
    pub fn remaining(&self, now: Instant) -> Duration {
        self.timeout
            .saturating_sub(now.saturating_duration_since(self.since))
    }

    /// True once `timeout` has fully elapsed. The boundary is inclusive:
    /// exactly `timeout` of continuous failure already means "give up".
    pub fn expired(&self, now: Instant) -> bool {
        self.remaining(now).is_zero()
    }
}

/// Compact human form of a duration for log lines: `3m12s`, `45s`.
pub fn format_remaining(d: Duration) -> String {
    let secs = d.as_secs();
    if secs >= 60 {
        format!("{}m{:02}s", secs / 60, secs % 60)
    } else {
        format!("{}s", secs)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const T: Duration = Duration::from_secs(300);

    fn at(t0: Instant, secs: u64) -> Instant {
        t0 + Duration::from_secs(secs)
    }

    #[test]
    fn not_expired_before_timeout() {
        let t0 = Instant::now();
        let d = ReconnectDeadline::new(T, t0);
        assert!(!d.expired(t0));
        assert!(!d.expired(at(t0, 299)));
        assert_eq!(d.remaining(at(t0, 100)), Duration::from_secs(200));
    }

    #[test]
    fn expires_exactly_at_boundary() {
        let t0 = Instant::now();
        let d = ReconnectDeadline::new(T, t0);
        assert!(!d.expired(t0 + T - Duration::from_nanos(1)));
        // Inclusive: exactly `timeout` elapsed gives up.
        assert!(d.expired(t0 + T));
        assert_eq!(d.remaining(t0 + T), Duration::ZERO);
    }

    #[test]
    fn gives_up_past_deadline() {
        let t0 = Instant::now();
        let d = ReconnectDeadline::new(T, t0);
        assert!(d.expired(at(t0, 301)));
        assert!(d.expired(at(t0, 10_000)));
        assert_eq!(d.remaining(at(t0, 10_000)), Duration::ZERO);
    }

    #[test]
    fn never_connected_counts_from_client_start() {
        // No reset ever happens: the clock is the one started at construction.
        let start = Instant::now();
        let d = ReconnectDeadline::new(T, start);
        assert!(!d.expired(at(start, 299)));
        assert!(d.expired(at(start, 300)));
    }

    #[test]
    fn success_resets_the_clock() {
        // Connected at t0, connection ended and failures began at t1.
        // The deadline is t1 + 300s, not t0 + 300s.
        let t0 = Instant::now();
        let t1 = at(t0, 1000);
        let mut d = ReconnectDeadline::new(T, t0);
        assert!(
            d.expired(t1),
            "without a reset the old clock would be long expired"
        );
        d.reset(t1);
        assert!(!d.expired(at(t1, 299)));
        assert!(d.expired(at(t1, 300)));
        assert_eq!(d.remaining(at(t1, 60)), Duration::from_secs(240));
    }

    #[test]
    fn clock_going_backwards_does_not_panic() {
        let t0 = Instant::now();
        let d = ReconnectDeadline::new(T, at(t0, 10));
        assert_eq!(d.remaining(t0), T);
        assert!(!d.expired(t0));
    }

    #[test]
    fn formats_remaining_time() {
        assert_eq!(format_remaining(Duration::from_secs(300)), "5m00s");
        assert_eq!(format_remaining(Duration::from_secs(192)), "3m12s");
        assert_eq!(format_remaining(Duration::from_secs(60)), "1m00s");
        assert_eq!(format_remaining(Duration::from_secs(45)), "45s");
        assert_eq!(format_remaining(Duration::ZERO), "0s");
    }
}
