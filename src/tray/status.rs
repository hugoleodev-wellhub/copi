//! Pure, platform-independent logic for `copi-tray`: parsing `launchctl print`
//! output, following the copi log, and deriving the status shown in the menu.
//!
//! Nothing in here touches the GUI, the file system or child processes, so it
//! is fully unit-tested on every platform.

use std::collections::VecDeque;
use std::io::{self, Read, Seek, SeekFrom};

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
/// last connection event and a small window of meaningful lines. Spam lines
/// are dropped before they reach the window, so once followed they never
/// evict meaningful lines; what the window holds right after a seed still
/// depends on how much of the tail the caller read.
#[derive(Debug)]
pub struct LogFollower {
    max_lines: usize,
    /// Bytes after the last `\n` seen, kept raw so a multi-byte UTF-8
    /// character split across two reads is decoded whole.
    pending: Vec<u8>,
    connection: Connection,
    /// Number of connection events ingested so far.
    events: u64,
    recent: VecDeque<(String, usize)>,
}

impl LogFollower {
    pub fn new(max_lines: usize) -> Self {
        Self {
            max_lines,
            pending: Vec::new(),
            connection: Connection::Unknown,
            events: 0,
            recent: VecDeque::new(),
        }
    }

    /// Forget everything (e.g. the log file was truncated or rotated).
    pub fn reset(&mut self) {
        self.pending.clear();
        self.connection = Connection::Unknown;
        self.recent.clear();
    }

    /// Drop a buffered partial line (the reader skipped ahead in the file, so
    /// its continuation will never arrive).
    pub fn clear_pending(&mut self) {
        self.pending.clear();
    }

    /// Process newly appended bytes. A trailing line without `\n` is buffered
    /// until the rest of it arrives.
    pub fn ingest<B: AsRef<[u8]>>(&mut self, chunk: B) {
        self.pending.extend_from_slice(chunk.as_ref());
        let Some(last_nl) = self.pending.iter().rposition(|&b| b == b'\n') else {
            return;
        };
        let complete: Vec<u8> = self.pending.drain(..=last_nl).collect();
        for line in String::from_utf8_lossy(&complete).lines() {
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
            self.events += 1;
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

    /// Set the connection state found outside the followed range (see
    /// [`last_connection_event`]).
    pub fn set_connection(&mut self, connection: Connection) {
        self.connection = connection;
    }

    /// Count of connection events ingested; compare before/after an
    /// `ingest` to know whether a chunk contained one.
    pub fn connection_events(&self) -> u64 {
        self.events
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
pub fn skip_partial_first_line(chunk: &[u8]) -> &[u8] {
    match chunk.iter().position(|&b| b == b'\n') {
        Some(i) => &chunk[i + 1..],
        None => &[],
    }
}

/// Where the log reader stopped last time, and which file that was.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FilePos {
    pub offset: u64,
    /// File identity (inode); a new one means the log was rotated/replaced.
    pub inode: u64,
}

/// What the log reader should do on this poll.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ReadPlan {
    /// Read `from..len` and ingest it as-is: plain appended data.
    Continue { from: u64 },
    /// Read the tail from `from` (mid-line, skip the partial first line) and
    /// keep the follower's state. Bytes between `floor` and `from` were not
    /// read: scan them backward if the tail has no connection event.
    Seed { from: u64, floor: u64 },
    /// The file is a different one or shrank: forget everything, then seed
    /// from `from`, scanning back to the start of the file if needed.
    ResetAndSeed { from: u64 },
}

/// Decide how to read the log given where the last poll stopped (`prev`), the
/// current file length and inode, and how much tail to read when seeding.
pub fn plan_read(prev: Option<FilePos>, len: u64, inode: u64, seed: u64) -> ReadPlan {
    let from = tail_offset(len, seed);
    match prev {
        None => ReadPlan::Seed { from, floor: 0 },
        Some(p) if p.inode != inode || len < p.offset => ReadPlan::ResetAndSeed { from },
        Some(p) if len - p.offset > seed => ReadPlan::Seed {
            from,
            floor: p.offset,
        },
        Some(p) => ReadPlan::Continue { from: p.offset },
    }
}

/// Find the last connection event in `floor..end` of `r`, reading backward in
/// `step`-byte chunks and at most `cap` bytes in total.
///
/// `end` must sit on a line boundary (just after a `\n`, or at the end of
/// the data). A line cut by `floor` or by the cap is not considered.
pub fn last_connection_event<R: Read + Seek>(
    r: &mut R,
    end: u64,
    floor: u64,
    step: u64,
    cap: u64,
) -> io::Result<Option<Connection>> {
    let limit = floor.max(end.saturating_sub(cap));
    let step = step.max(1);
    let mut pos = end;
    // Start of the earliest line seen so far, still waiting for its head.
    let mut carry: Vec<u8> = Vec::new();
    while pos > limit {
        let start = pos.saturating_sub(step).max(limit);
        let mut buf = vec![0; (pos - start) as usize];
        r.seek(SeekFrom::Start(start))?;
        r.read_exact(&mut buf)?;
        buf.extend_from_slice(&carry);
        // Unless we reached the true start of the file, the bytes before the
        // first `\n` may be the tail of a longer line: keep them for later.
        let (head, complete) = if start == 0 {
            (Vec::new(), &buf[..])
        } else {
            match buf.iter().position(|&b| b == b'\n') {
                Some(i) => (buf[..i].to_vec(), &buf[i + 1..]),
                None => (buf.clone(), &buf[..0]),
            }
        };
        let text = String::from_utf8_lossy(complete);
        if let Some(event) = text.lines().rev().find_map(connection_event) {
            return Ok(Some(event));
        }
        carry = head;
        pos = start;
    }
    Ok(None)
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
            f.ingest(format!("line {i}\n"));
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
        assert_eq!(
            skip_partial_first_line(b"tial\nfull line\n"),
            b"full line\n"
        );
        assert_eq!(skip_partial_first_line(b"no newline"), b"");
    }

    fn pos(offset: u64, inode: u64) -> Option<FilePos> {
        Some(FilePos { offset, inode })
    }

    #[test]
    fn plan_first_read_seeds_from_tail() {
        assert_eq!(
            plan_read(None, 100, 7, 64),
            ReadPlan::Seed { from: 36, floor: 0 }
        );
        assert_eq!(
            plan_read(None, 10, 7, 64),
            ReadPlan::Seed { from: 0, floor: 0 }
        );
    }

    #[test]
    fn plan_normal_append_continues() {
        assert_eq!(
            plan_read(pos(100, 7), 150, 7, 64),
            ReadPlan::Continue { from: 100 }
        );
        assert_eq!(
            plan_read(pos(100, 7), 100, 7, 64),
            ReadPlan::Continue { from: 100 }
        );
    }

    #[test]
    fn plan_truncation_resets() {
        assert_eq!(
            plan_read(pos(100, 7), 40, 7, 64),
            ReadPlan::ResetAndSeed { from: 0 }
        );
    }

    #[test]
    fn plan_regrow_after_rotation_resets_via_inode() {
        // Rotated to a new file that already grew past the old offset.
        assert_eq!(
            plan_read(pos(100, 7), 500, 8, 64),
            ReadPlan::ResetAndSeed { from: 436 }
        );
        assert_eq!(
            plan_read(pos(100, 7), 120, 8, 64),
            ReadPlan::ResetAndSeed { from: 56 }
        );
    }

    #[test]
    fn plan_big_jump_seeds_and_scans_back_to_old_offset() {
        assert_eq!(
            plan_read(pos(100, 7), 1000, 7, 64),
            ReadPlan::Seed {
                from: 936,
                floor: 100
            }
        );
    }

    #[test]
    fn follower_decodes_utf8_split_across_chunks() {
        let mut f = LogFollower::new(15);
        let line = "Received clipboard from server: café ✓\n".as_bytes();
        let split = line.iter().position(|&b| b == 0xE2).unwrap() + 1; // inside ✓
        f.ingest(&line[..split]);
        assert!(f.recent_lines(80).is_empty());
        f.ingest(&line[split..]);
        assert_eq!(
            f.recent_lines(80),
            vec!["Received clipboard from server: café ✓".to_string()]
        );
    }

    #[test]
    fn clear_pending_drops_the_partial_line() {
        let mut f = LogFollower::new(15);
        f.ingest("Connected to ser");
        f.clear_pending();
        f.ingest("Received clipboard from server: x\n");
        assert_eq!(
            f.recent_lines(80),
            vec!["Received clipboard from server: x".to_string()]
        );
        assert_eq!(f.connection(), &Connection::Unknown);
    }

    #[test]
    fn follower_counts_connection_events() {
        let mut f = LogFollower::new(15);
        f.ingest("Error reading clipboard: x\n");
        assert_eq!(f.connection_events(), 0);
        f.ingest("Connected to server at a:1\nServer closed connection\n");
        assert_eq!(f.connection_events(), 2);
    }

    fn spam(n: usize) -> String {
        "Error reading clipboard: Failed to get clipboard content: x\n".repeat(n)
    }

    #[test]
    fn backward_scan_finds_connected_far_behind_spam() {
        let data = format!(
            "Starting clipboard sync client...\nConnected to server at 10.0.0.2:9527\n{}",
            spam(200)
        );
        let end = data.len() as u64;
        // Small steps so the Connected line straddles chunk boundaries.
        for step in [7, 16, 61, 4096] {
            let mut r = io::Cursor::new(data.as_bytes());
            assert_eq!(
                last_connection_event(&mut r, end, 0, step, u64::MAX).unwrap(),
                Some(Connection::Connected {
                    addr: "10.0.0.2:9527".into()
                }),
                "step {step}"
            );
        }
    }

    #[test]
    fn backward_scan_returns_latest_event_including_restart() {
        let data = format!(
            "Connected to server at a:1\n{}Starting clipboard sync client...\n{}",
            spam(10),
            spam(10)
        );
        let mut r = io::Cursor::new(data.as_bytes());
        assert_eq!(
            last_connection_event(&mut r, data.len() as u64, 0, 32, u64::MAX).unwrap(),
            Some(Connection::Unknown)
        );
    }

    #[test]
    fn backward_scan_respects_floor_and_cap() {
        let head = "Connected to server at a:1\n";
        let data = format!("{head}{}", spam(100));
        let end = data.len() as u64;
        let mut r = io::Cursor::new(data.as_bytes());
        // Floor after the Connected line: not found.
        assert_eq!(
            last_connection_event(&mut r, end, head.len() as u64, 64, u64::MAX).unwrap(),
            None
        );
        // Cap too small to reach it: not found.
        assert_eq!(
            last_connection_event(&mut r, end, 0, 64, end - 5).unwrap(),
            None
        );
        // Cap just large enough: found.
        assert!(last_connection_event(&mut r, end, 0, 64, end)
            .unwrap()
            .is_some());
        // Nothing to scan.
        assert_eq!(last_connection_event(&mut r, 0, 0, 64, end).unwrap(), None);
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
