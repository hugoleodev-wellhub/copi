//! Pure, platform-independent logic for `copi-tray`: parsing `launchctl print`
//! output, following the copi log, and deriving the status shown in the menu.
//!
//! Nothing in here touches the GUI, the file system or child processes, so it
//! is fully unit-tested on every platform.

use std::collections::VecDeque;

/// Log line emitted by copi every poll while the clipboard holds an
/// unsupported format. It floods the log, so it is never shown.
const NOISE_MARKER: &str = "Error reading clipboard";

const CONNECTED_PREFIX: &str = "Connected to server at ";
const DISCONNECT_MARKERS: [&str; 4] = [
    "Connection error:",
    "Server closed connection",
    "Connection closed, reconnecting",
    "Error reading from server:",
];
/// Lines a freshly started copi client prints before its first connect
/// attempt. They mark a new process, so any earlier "Connected" is stale.
const STARTUP_MARKERS: [&str; 2] = ["Starting clipboard sync client", "Connecting to server: "];

/// State of the LaunchAgent as reported by `launchctl print`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AgentState {
    /// `launchctl print` failed: the agent is not bootstrapped in the GUI domain.
    NotLoaded,
    /// Loaded and `state = running`.
    Running { pid: Option<u32> },
    /// Loaded but not running (e.g. `state = not running`).
    Stopped { last_exit: Option<String> },
}

/// Parse the stdout of a successful `launchctl print gui/<uid>/<label>`.
///
/// Only top-level keys (exactly one leading tab) are considered: nested
/// dictionaries also contain `state = active` lines that must be ignored.
pub fn parse_launchctl_print(output: &str) -> AgentState {
    let mut state = None;
    let mut pid = None;
    let mut last_exit = None;

    for line in output.lines() {
        let Some(rest) = line.strip_prefix('\t') else {
            continue;
        };
        if rest.starts_with('\t') {
            continue;
        }
        let Some((key, value)) = rest.split_once(" = ") else {
            continue;
        };
        let value = value.trim();
        match key.trim() {
            "state" => state = Some(value.to_string()),
            "pid" => pid = value.parse::<u32>().ok(),
            "last exit code" => last_exit = Some(value.to_string()),
            _ => {}
        }
    }

    match state.as_deref() {
        Some("running") => AgentState::Running { pid },
        _ => AgentState::Stopped { last_exit },
    }
}

/// Last connection-related event seen in the copi log.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Connection {
    Unknown,
    Connected { addr: String },
    Disconnected { reason: String },
}

/// Classify a single log line as a connection event, if it is one.
///
/// Startup lines of a new copi process map to [`Connection::Unknown`]: the
/// previous process's connection no longer says anything about this one.
pub fn connection_event(line: &str) -> Option<Connection> {
    let line = line.trim();
    if STARTUP_MARKERS.iter().any(|m| line.starts_with(m)) {
        return Some(Connection::Unknown);
    }
    if let Some(addr) = line.strip_prefix(CONNECTED_PREFIX) {
        return Some(Connection::Connected {
            addr: addr.trim().to_string(),
        });
    }
    if DISCONNECT_MARKERS.iter().any(|m| line.starts_with(m)) {
        return Some(Connection::Disconnected {
            reason: line.to_string(),
        });
    }
    None
}

/// Incremental follower of the copi log.
///
/// Feed it chunks of the file as they are appended (`ingest`). It keeps the
/// last connection event and a small window of meaningful lines, so a burst of
/// clipboard-error spam never pushes useful information out of view.
#[derive(Debug)]
pub struct LogFollower {
    max_lines: usize,
    pending: String,
    connection: Connection,
    recent: VecDeque<(String, usize)>,
}

impl LogFollower {
    pub fn new(max_lines: usize) -> Self {
        Self {
            max_lines,
            pending: String::new(),
            connection: Connection::Unknown,
            recent: VecDeque::new(),
        }
    }

    /// Forget everything (e.g. the log file was truncated or rotated).
    pub fn reset(&mut self) {
        self.pending.clear();
        self.connection = Connection::Unknown;
        self.recent.clear();
    }

    /// Process newly appended text. A trailing line without `\n` is buffered
    /// until the rest of it arrives.
    pub fn ingest(&mut self, chunk: &str) {
        self.pending.push_str(chunk);
        let Some(last_nl) = self.pending.rfind('\n') else {
            return;
        };
        let complete: String = self.pending.drain(..=last_nl).collect();
        for line in complete.lines() {
            self.ingest_line(line);
        }
    }

    fn ingest_line(&mut self, line: &str) {
        let line = line.trim_end();
        if line.trim().is_empty() || line.contains(NOISE_MARKER) {
            return;
        }
        if let Some(event) = connection_event(line) {
            self.connection = event;
        }
        match self.recent.back_mut() {
            Some((last, count)) if last == line => *count += 1,
            _ => {
                self.recent.push_back((line.to_string(), 1));
                while self.recent.len() > self.max_lines {
                    self.recent.pop_front();
                }
            }
        }
    }

    /// Forget only the connection state, keeping the recent-lines window
    /// (e.g. the copi process was replaced).
    pub fn reset_connection(&mut self) {
        self.connection = Connection::Unknown;
    }

    pub fn connection(&self) -> &Connection {
        &self.connection
    }

    /// Meaningful lines, oldest first, duplicates collapsed as `line (xN)`
    /// and each truncated to `width` characters.
    pub fn recent_lines(&self, width: usize) -> Vec<String> {
        self.recent
            .iter()
            .map(|(line, count)| {
                let line = truncate(line, width);
                if *count > 1 {
                    format!("{line} (x{count})")
                } else {
                    line
                }
            })
            .collect()
    }
}

/// Truncate to at most `width` characters (not bytes), adding an ellipsis.
pub fn truncate(s: &str, width: usize) -> String {
    if s.chars().count() <= width {
        return s.to_string();
    }
    let keep = width.saturating_sub(1);
    let mut out: String = s.chars().take(keep).collect();
    out.push('…');
    out
}

/// Where to start reading a file of `len` bytes so at most `max` bytes are read.
pub fn tail_offset(len: u64, max: u64) -> u64 {
    len.saturating_sub(max)
}

/// Drop the first (probably partial) line of a chunk that was read from the
/// middle of a file.
pub fn skip_partial_first_line(chunk: &str) -> &str {
    match chunk.find('\n') {
        Some(i) => &chunk[i + 1..],
        None => "",
    }
}

/// Detects that the copi process behind the LaunchAgent was replaced
/// (restart, crash respawn), so a connection seen in the log belongs to a
/// process that no longer exists.
///
/// A restart always yields a new PID, so the PID is the signal. A poll where
/// the agent is not running does not reset by itself: `launchctl print` can
/// fail transiently while the same process keeps running, and a false reset
/// would stick until the next connection event, which a stable connection
/// never logs. Whatever is not running is shown as stopped anyway.
#[derive(Debug, Default)]
pub struct RestartTracker {
    last_pid: Option<u32>,
    was_running: Option<bool>,
}

impl RestartTracker {
    /// Record the latest agent state. Returns `true` when the process changed
    /// since the previous observation and the connection state must be reset.
    pub fn observe(&mut self, agent: &AgentState) -> bool {
        let AgentState::Running { pid } = agent else {
            self.was_running = Some(false);
            return false;
        };
        let restarted = match (self.last_pid, *pid) {
            (Some(prev), Some(cur)) => prev != cur,
            // No PID to compare: only a stopped -> running transition counts.
            _ => self.was_running == Some(false),
        };
        self.was_running = Some(true);
        if pid.is_some() {
            self.last_pid = *pid;
        }
        restarted
    }
}

/// Overall health shown in the tray.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Health {
    Connected,
    Reconnecting,
    /// Running but the log has no connection event yet.
    Starting,
    Stopped,
    NotLoaded,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Status {
    pub health: Health,
    pub pid: Option<u32>,
    /// Extra context: server address, disconnect reason or last exit code.
    pub detail: Option<String>,
}

impl Status {
    pub fn is_running(&self) -> bool {
        matches!(
            self.health,
            Health::Connected | Health::Reconnecting | Health::Starting
        )
    }

    /// Text for the (disabled) status menu item.
    pub fn label(&self) -> String {
        let name = match self.health {
            Health::Connected => "Connected",
            Health::Reconnecting => "Disconnected (reconnecting)",
            Health::Starting => "Running",
            Health::Stopped => "Stopped",
            Health::NotLoaded => "Not loaded",
        };
        match self.pid {
            Some(pid) => format!("● {name} — PID {pid}"),
            None => format!("● {name}"),
        }
    }

    /// Multi-line tooltip for the tray icon.
    pub fn tooltip(&self) -> String {
        let mut t = format!("copi: {}", self.label().trim_start_matches("● "));
        if let Some(detail) = &self.detail {
            t.push('\n');
            t.push_str(detail);
        }
        t
    }

    /// RGBA colour of the tray dot.
    pub fn color(&self) -> [u8; 4] {
        match self.health {
            Health::Connected => [0x34, 0xC7, 0x59, 0xFF],
            Health::Reconnecting | Health::Starting => [0xFF, 0xCC, 0x00, 0xFF],
            Health::Stopped => [0xFF, 0x3B, 0x30, 0xFF],
            Health::NotLoaded => [0x8E, 0x8E, 0x93, 0xFF],
        }
    }
}

/// Combine the agent state and the last connection event into a status.
pub fn derive_status(agent: &AgentState, connection: &Connection) -> Status {
    match agent {
        AgentState::NotLoaded => Status {
            health: Health::NotLoaded,
            pid: None,
            detail: None,
        },
        AgentState::Stopped { last_exit } => Status {
            health: Health::Stopped,
            pid: None,
            detail: last_exit.as_ref().map(|c| format!("last exit code: {c}")),
        },
        AgentState::Running { pid } => {
            let (health, detail) = match connection {
                Connection::Connected { addr } => (Health::Connected, Some(addr.clone())),
                Connection::Disconnected { reason } => {
                    (Health::Reconnecting, Some(truncate(reason, 80)))
                }
                Connection::Unknown => (Health::Starting, None),
            };
            Status {
                health,
                pid: *pid,
                detail,
            }
        }
    }
}

/// Square RGBA image of `size`×`size` pixels with a filled, anti-aliased
/// circle of `color` on a transparent background.
pub fn circle_icon_rgba(size: u32, color: [u8; 4]) -> Vec<u8> {
    let mut buf = Vec::with_capacity((size * size * 4) as usize);
    let c = size as f32 / 2.0;
    let r = c - 1.0;
    for y in 0..size {
        for x in 0..size {
            let dx = x as f32 + 0.5 - c;
            let dy = y as f32 + 0.5 - c;
            let dist = (dx * dx + dy * dy).sqrt();
            // 1px soft edge.
            let coverage = (r - dist + 0.5).clamp(0.0, 1.0);
            let alpha = (color[3] as f32 * coverage).round() as u8;
            buf.extend_from_slice(&[color[0], color[1], color[2], alpha]);
        }
    }
    buf
}

#[cfg(test)]
mod tests {
    use super::*;

    const PRINT_RUNNING: &str = "gui/501/com.copi.client = {
\tactive count = 1
\tpath = /Users/someone/Library/LaunchAgents/com.copi.client.plist
\ttype = LaunchAgent
\tstate = running

\tprogram = /usr/local/bin/copi
\targuments = {
\t\t/usr/local/bin/copi
\t\tclient
\t}

\tpid = 1937
\timmediate reason = speculative
\tlast exit code = (never exited)

\tspawn type = daemon (3)
\tendpoints = {
\t\tstate = active
\t}
\tjob state = running
}
";

    const PRINT_NOT_RUNNING: &str = "gui/501/com.copi.client = {
\tactive count = 0
\tpath = /Users/someone/Library/LaunchAgents/com.copi.client.plist
\ttype = LaunchAgent
\tstate = not running

\tprogram = /usr/local/bin/copi
\trequestor = {
\t\tstate = active
\t}
\truns = 3
\tlast exit code = 1
}
";

    const LOG_SAMPLE: &str = "\
Starting clipboard sync client...
Connection error: Connection refused (os error 61), retrying in 5s...
Connected to server at 10.0.0.2:9527
Error reading clipboard: Failed to get clipboard content: The clipboard contents were not available.
Error reading clipboard: Failed to get clipboard content: The clipboard contents were not available.
Local clipboard changed, sending to server: text (12 bytes)
Error reading clipboard: Failed to get clipboard content: The clipboard contents were not available.
Local clipboard changed, sending to server: text (12 bytes)
Received clipboard from server: text (5 bytes)
Error reading clipboard: Failed to get clipboard content: The clipboard contents were not available.
";

    #[test]
    fn parses_running_agent_and_ignores_nested_state() {
        assert_eq!(
            parse_launchctl_print(PRINT_RUNNING),
            AgentState::Running { pid: Some(1937) }
        );
    }

    #[test]
    fn parses_not_running_agent() {
        assert_eq!(
            parse_launchctl_print(PRINT_NOT_RUNNING),
            AgentState::Stopped {
                last_exit: Some("1".into())
            }
        );
    }

    #[test]
    fn empty_print_output_is_stopped() {
        assert_eq!(
            parse_launchctl_print(""),
            AgentState::Stopped { last_exit: None }
        );
    }

    #[test]
    fn classifies_connection_events() {
        assert_eq!(
            connection_event("Connected to server at 10.0.0.2:9527"),
            Some(Connection::Connected {
                addr: "10.0.0.2:9527".into()
            })
        );
        for line in [
            "Connection error: refused, retrying in 5s...",
            "Server closed connection",
            "Connection closed, reconnecting...",
            "Error reading from server: broken pipe",
        ] {
            assert!(
                matches!(
                    connection_event(line),
                    Some(Connection::Disconnected { .. })
                ),
                "{line}"
            );
        }
        assert_eq!(connection_event("Received clipboard from server: x"), None);
        assert_eq!(
            connection_event("Starting clipboard sync client..."),
            Some(Connection::Unknown)
        );
        assert_eq!(
            connection_event("Connecting to server: 10.0.0.2:9527"),
            Some(Connection::Unknown)
        );
    }

    #[test]
    fn restart_lines_clear_a_stale_connection() {
        let mut f = LogFollower::new(15);
        f.ingest(
            "Connected to server at a:1\nStarting clipboard sync client...\nConnecting to server: a:1\n",
        );
        assert_eq!(f.connection(), &Connection::Unknown);
        let s = derive_status(&AgentState::Running { pid: Some(42) }, f.connection());
        assert_eq!(s.health, Health::Starting);
        assert_eq!(s.label(), "● Running — PID 42");
        assert_eq!(s.color(), [0xFF, 0xCC, 0x00, 0xFF]);
    }

    #[test]
    fn reset_connection_keeps_recent_lines() {
        let mut f = LogFollower::new(15);
        f.ingest("Connected to server at a:1\nReceived clipboard from server: x\n");
        f.reset_connection();
        assert_eq!(f.connection(), &Connection::Unknown);
        assert_eq!(f.recent_lines(80).len(), 2);
    }

    #[test]
    fn restart_tracker_flags_pid_changes_only() {
        let running = |pid| AgentState::Running { pid: Some(pid) };
        let stopped = AgentState::Stopped { last_exit: None };
        let mut t = RestartTracker::default();
        assert!(!t.observe(&running(10)), "first observation keeps the seed");
        assert!(!t.observe(&running(10)));
        assert!(t.observe(&running(11)), "kickstart -k / crash respawn");
        assert!(!t.observe(&running(11)));
        // Transient launchctl failure, same process afterwards: no reset.
        assert!(!t.observe(&AgentState::NotLoaded));
        assert!(!t.observe(&running(11)));
        // Stopped, then started again with a new PID.
        assert!(!t.observe(&stopped));
        assert!(t.observe(&running(12)));
        // Missing PID after a stop still counts as a restart.
        let mut t = RestartTracker::default();
        assert!(!t.observe(&stopped));
        assert!(t.observe(&AgentState::Running { pid: None }));
        assert!(!t.observe(&AgentState::Running { pid: None }));
        assert!(
            !t.observe(&running(5)),
            "PID becoming known is not a restart"
        );
    }

    #[test]
    fn follower_filters_spam_and_collapses_duplicates() {
        let mut f = LogFollower::new(15);
        f.ingest(LOG_SAMPLE);
        assert_eq!(
            f.recent_lines(80),
            vec![
                "Starting clipboard sync client...".to_string(),
                "Connection error: Connection refused (os error 61), retrying in 5s...".into(),
                "Connected to server at 10.0.0.2:9527".into(),
                "Local clipboard changed, sending to server: text (12 bytes) (x2)".into(),
                "Received clipboard from server: text (5 bytes)".into(),
            ]
        );
        assert_eq!(
            f.connection(),
            &Connection::Connected {
                addr: "10.0.0.2:9527".into()
            }
        );
    }

    #[test]
    fn follower_keeps_connection_across_spam_only_chunks() {
        let mut f = LogFollower::new(15);
        f.ingest("Connected to server at 10.0.0.2:9527\n");
        for _ in 0..1000 {
            f.ingest("Error reading clipboard: Failed to get clipboard content: x\n");
        }
        assert!(matches!(f.connection(), Connection::Connected { .. }));
        assert_eq!(f.recent_lines(80).len(), 1);
    }

    #[test]
    fn follower_buffers_partial_lines() {
        let mut f = LogFollower::new(15);
        f.ingest("Connected to ser");
        assert_eq!(f.connection(), &Connection::Unknown);
        f.ingest("ver at 1.2.3.4:9527\nServer closed");
        assert!(matches!(f.connection(), Connection::Connected { .. }));
        f.ingest(" connection\n");
        assert!(matches!(f.connection(), Connection::Disconnected { .. }));
    }

    #[test]
    fn follower_caps_window_and_resets() {
        let mut f = LogFollower::new(3);
        for i in 0..10 {
            f.ingest(&format!("line {i}\n"));
        }
        assert_eq!(f.recent_lines(80), vec!["line 7", "line 8", "line 9"]);
        f.reset();
        assert!(f.recent_lines(80).is_empty());
        assert_eq!(f.connection(), &Connection::Unknown);
    }

    #[test]
    fn truncates_by_chars() {
        assert_eq!(truncate("short", 80), "short");
        assert_eq!(truncate("abcdef", 4), "abc…");
        assert_eq!(truncate("áéíóú", 3), "áé…");
    }

    #[test]
    fn tail_helpers() {
        assert_eq!(tail_offset(100, 64), 36);
        assert_eq!(tail_offset(10, 64), 0);
        assert_eq!(skip_partial_first_line("tial\nfull line\n"), "full line\n");
        assert_eq!(skip_partial_first_line("no newline"), "");
    }

    #[test]
    fn derives_status_for_each_case() {
        let connected = Connection::Connected {
            addr: "10.0.0.2:9527".into(),
        };
        let running = AgentState::Running { pid: Some(1937) };

        let s = derive_status(&running, &connected);
        assert_eq!(s.health, Health::Connected);
        assert_eq!(s.label(), "● Connected — PID 1937");
        assert!(s.is_running());
        assert!(s.tooltip().contains("10.0.0.2:9527"));

        let s = derive_status(
            &running,
            &Connection::Disconnected {
                reason: "Server closed connection".into(),
            },
        );
        assert_eq!(s.health, Health::Reconnecting);

        let s = derive_status(&running, &Connection::Unknown);
        assert_eq!(s.health, Health::Starting);

        let s = derive_status(
            &AgentState::Stopped {
                last_exit: Some("1".into()),
            },
            &connected,
        );
        assert_eq!(s.health, Health::Stopped);
        assert_eq!(s.label(), "● Stopped");
        assert!(!s.is_running());

        let s = derive_status(&AgentState::NotLoaded, &connected);
        assert_eq!(s.health, Health::NotLoaded);
        assert_eq!(s.label(), "● Not loaded");
    }

    #[test]
    fn colors_differ_per_health() {
        let mk = |health| Status {
            health,
            pid: None,
            detail: None,
        };
        let colors = [
            mk(Health::Connected).color(),
            mk(Health::Reconnecting).color(),
            mk(Health::Stopped).color(),
            mk(Health::NotLoaded).color(),
        ];
        for i in 0..colors.len() {
            for j in i + 1..colors.len() {
                assert_ne!(colors[i], colors[j]);
            }
        }
    }

    #[test]
    fn circle_icon_has_opaque_center_and_transparent_corner() {
        let size = 32;
        let rgba = circle_icon_rgba(size, [10, 20, 30, 255]);
        assert_eq!(rgba.len(), (size * size * 4) as usize);
        let px = |x: u32, y: u32| {
            let i = ((y * size + x) * 4) as usize;
            [rgba[i], rgba[i + 1], rgba[i + 2], rgba[i + 3]]
        };
        assert_eq!(px(16, 16), [10, 20, 30, 255]);
        assert_eq!(px(0, 0)[3], 0);
    }
}
