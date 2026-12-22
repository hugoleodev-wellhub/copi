//! Reconnect deadline for `copi client`.
//!
//! Pure time bookkeeping with an injected clock (`Instant` values are passed
//! in), so every decision is unit-testable without sleeping.

use std::time::{Duration, Instant};

/// How long the client keeps trying to reach the server, counted from the
/// client start or from the last time a connection ended, before giving up.
pub const RECONNECT_TIMEOUT: Duration = Duration::from_secs(300);

/// Pause between two connection attempts while the server is unreachable.
pub const RETRY_INTERVAL: Duration = Duration::from_secs(5);

/// What the client should do after a failed connection attempt.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Action {
    /// The deadline has been reached: stop trying.
    GiveUp,
    /// Keep trying. `remaining` is the time left before the deadline and
    /// `delay` how long to wait before the next attempt: [`RETRY_INTERVAL`],
    /// shortened so the wait never runs past the deadline.
    Retry {
        remaining: Duration,
        delay: Duration,
    },
}

/// Tracks how long the client has been continuously failing to connect.
///
/// The clock starts at construction (client start, so the very first connect
/// attempt is covered) and is restarted with [`on_success`](Self::on_success)
/// whenever a connection was established.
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

    /// A connection was established: restart the clock, so a fresh `timeout`
    /// starts at `now` (the moment that connection ended).
    pub fn on_success(&mut self, now: Instant) {
        self.since = now;
    }

    /// A connection attempt failed at `now`: give up if the deadline has been
    /// reached, otherwise say how long to wait before the next attempt.
    ///
    /// An attempt in flight is not interrupted by the deadline, so the client
    /// can give up at most one attempt late; that attempt is bounded by the
    /// connect timeout in `SyncClient`.
    pub fn on_failure(&self, now: Instant) -> Action {
        if self.expired(now) {
            Action::GiveUp
        } else {
            let remaining = self.remaining(now);
            Action::Retry {
                remaining,
                delay: remaining.min(RETRY_INTERVAL),
            }
        }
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
            "without on_success the old clock would be long expired"
        );
        d.on_success(t1);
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

    /// Drives a deadline with a scripted sequence of attempt outcomes, one
    /// attempt every `step` seconds (`false` = failed, `true` = connected and
    /// the connection ended right away). Returns the elapsed seconds at which
    /// it gave up, if it did.
    fn run(script: &[bool], step: u64) -> Option<u64> {
        let t0 = Instant::now();
        let mut d = ReconnectDeadline::new(T, t0);
        for (i, ok) in script.iter().enumerate() {
            let now = at(t0, (i as u64 + 1) * step);
            if *ok {
                d.on_success(now);
            } else if d.on_failure(now) == Action::GiveUp {
                return Some((i as u64 + 1) * step);
            }
        }
        None
    }

    #[test]
    fn failure_streak_gives_up_exactly_at_the_boundary() {
        // One failed attempt every 5s: t=5, 10, ... 295 retry, t=300 gives up.
        let fails = vec![false; 100];
        assert_eq!(run(&fails, 5), Some(300));
        // The attempt just before the boundary still retries.
        assert_eq!(run(&fails[..59], 5), None);
        assert_eq!(run(&fails[..60], 5), Some(300));
    }

    #[test]
    fn failure_before_the_boundary_retries_with_remaining_time() {
        let t0 = Instant::now();
        let d = ReconnectDeadline::new(T, t0);
        assert_eq!(
            d.on_failure(at(t0, 60)),
            Action::Retry {
                remaining: Duration::from_secs(240),
                delay: RETRY_INTERVAL
            }
        );
        assert_eq!(d.on_failure(t0 + T), Action::GiveUp);
        assert_eq!(d.on_failure(at(t0, 301)), Action::GiveUp);
    }

    #[test]
    fn retry_delay_never_runs_past_the_deadline() {
        let t0 = Instant::now();
        let d = ReconnectDeadline::new(T, t0);
        // 3s left: wait 3s, not 5s.
        assert_eq!(
            d.on_failure(at(t0, 297)),
            Action::Retry {
                remaining: Duration::from_secs(3),
                delay: Duration::from_secs(3)
            }
        );
        // Exactly the interval left: wait the full interval.
        assert_eq!(
            d.on_failure(at(t0, 295)),
            Action::Retry {
                remaining: RETRY_INTERVAL,
                delay: RETRY_INTERVAL
            }
        );
        // Sub-second remainder: delay is the remainder.
        let now = t0 + T - Duration::from_millis(400);
        assert_eq!(
            d.on_failure(now),
            Action::Retry {
                remaining: Duration::from_millis(400),
                delay: Duration::from_millis(400)
            }
        );
        // Following that delay lands exactly on the deadline, which gives up.
        assert_eq!(
            d.on_failure(now + Duration::from_millis(400)),
            Action::GiveUp
        );
    }

    #[test]
    fn interleaved_successes_keep_retrying() {
        // 50 failures (250s), a connection, 50 failures (250s), ...: every
        // streak is below 300s though the total is far above it.
        let mut script = Vec::new();
        for _ in 0..3 {
            script.extend(vec![false; 50]);
            script.push(true);
        }
        script.extend(vec![false; 50]);
        assert_eq!(run(&script, 5), None);
    }

    #[test]
    fn streak_after_a_success_still_expires() {
        // Same shape, but the final streak is long enough to cross 300s.
        let mut script = vec![false; 50];
        script.push(true);
        script.extend(vec![false; 100]);
        // Success at index 50 (t=255s), reset there; the streak gives up
        // 300s later, at t=555s.
        assert_eq!(run(&script, 5), Some(555));
    }

    #[test]
    fn success_after_an_expired_streak_resets_the_clock() {
        // Attempts are slow (e.g. one every 400s): the deadline is long past
        // when the connection finally works, and that success must clear it.
        let t0 = Instant::now();
        let mut d = ReconnectDeadline::new(T, t0);
        assert_eq!(d.on_failure(at(t0, 400)), Action::GiveUp);
        d.on_success(at(t0, 500));
        assert_eq!(
            d.on_failure(at(t0, 501)),
            Action::Retry {
                remaining: Duration::from_secs(299),
                delay: RETRY_INTERVAL
            }
        );
        assert_eq!(d.on_failure(at(t0, 800)), Action::GiveUp);
    }

    #[test]
    fn never_connected_gives_up_from_construction() {
        // No success ever: counted from construction, not from the first failure.
        let t0 = Instant::now();
        let d = ReconnectDeadline::new(T, t0);
        assert!(matches!(d.on_failure(at(t0, 299)), Action::Retry { .. }));
        assert_eq!(d.on_failure(at(t0, 300)), Action::GiveUp);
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
