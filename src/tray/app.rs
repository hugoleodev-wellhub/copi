//! macOS GUI glue for `copi-tray`: tray icon, menu, background poller and
//! `launchctl` actions. All decisions live in [`crate::status`]; this module
//! only performs I/O and updates widgets.

use crate::status::{
    circle_icon_rgba, derive_status, last_connection_event, parse_launchctl_print, plan_read,
    skip_partial_first_line, truncate, AgentState, FilePos, LogFollower, ReadPlan, RestartTracker,
    Status,
};
use crate::Config;
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::mpsc;
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};
use tao::event::{Event, StartCause};
use tao::event_loop::{ControlFlow, EventLoopBuilder, EventLoopProxy};
use tao::platform::macos::{ActivationPolicy, EventLoopExtMacOS};
use tray_icon::menu::{Menu, MenuEvent, MenuItem, PredefinedMenuItem, Submenu};
use tray_icon::{Icon, TrayIcon, TrayIconBuilder};

/// How many meaningful log lines the "Recent logs" submenu shows.
const RECENT_LINES: usize = 15;
/// Max characters per log line in the submenu.
const LINE_WIDTH: usize = 80;
/// On the first read (and after a large jump) only this much of the log tail
/// is scanned. Later polls read only the bytes appended since the last poll.
const SEED_BYTES: u64 = 512 * 1024;
/// When the seeded tail has no connection event, scan back at most this much
/// of the log for one (clipboard-error spam can fill the tail for hours).
const BACKSCAN_CAP: u64 = 16 * 1024 * 1024;
/// Action errors stay visible in the status item for this long.
const ERROR_TTL: Duration = Duration::from_secs(30);
const ICON_SIZE: u32 = 32;

#[derive(Debug, Clone)]
struct Snapshot {
    status: Status,
    lines: Vec<String>,
    log_note: Option<String>,
}

#[derive(Debug)]
enum UserEvent {
    Snapshot(Snapshot),
    Menu(MenuEvent),
    ActionFailed(String),
    ActionOk,
}

#[derive(Debug, Clone)]
struct Launchd {
    uid: String,
    label: String,
    plist: PathBuf,
}

impl Launchd {
    fn domain(&self) -> String {
        format!("gui/{}", self.uid)
    }

    fn target(&self) -> String {
        format!("gui/{}/{}", self.uid, self.label)
    }

    fn query(&self) -> AgentState {
        match Command::new("launchctl")
            .args(["print", &self.target()])
            .output()
        {
            Ok(out) if out.status.success() => {
                parse_launchctl_print(&String::from_utf8_lossy(&out.stdout))
            }
            _ => AgentState::NotLoaded,
        }
    }

    fn restart(&self) -> Result<(), String> {
        run("launchctl", &["kickstart", "-k", &self.target()])
    }

    fn start(&self, current: &AgentState) -> Result<(), String> {
        if *current == AgentState::NotLoaded {
            if !self.plist.exists() {
                return Err(format!("plist not found: {}", self.plist.display()));
            }
            let plist = self.plist.to_string_lossy();
            return run("launchctl", &["bootstrap", &self.domain(), &plist]);
        }
        run("launchctl", &["kickstart", &self.target()])
    }
}

/// Run a command to completion; map failure to a short message.
fn run(program: &str, args: &[&str]) -> Result<(), String> {
    let out = Command::new(program)
        .args(args)
        .output()
        .map_err(|e| format!("{program}: {e}"))?;
    if out.status.success() {
        return Ok(());
    }
    let stderr = String::from_utf8_lossy(&out.stderr);
    let msg = stderr.lines().find(|l| !l.trim().is_empty()).unwrap_or("");
    Err(format!(
        "{program} {} failed ({}): {}",
        args.first().unwrap_or(&""),
        out.status.code().map_or("signal".into(), |c| c.to_string()),
        msg.trim()
    ))
}

/// Follows the copi log incrementally. Offset and rotation decisions live in
/// [`plan_read`]; this only performs the reads.
struct LogReader {
    path: PathBuf,
    pos: Option<FilePos>,
    follower: LogFollower,
}

impl LogReader {
    fn new(path: PathBuf) -> Self {
        Self {
            path,
            pos: None,
            follower: LogFollower::new(RECENT_LINES),
        }
    }

    /// Read whatever was appended since the last call. Returns a note for the
    /// UI when the log cannot be read.
    fn poll(&mut self) -> Option<String> {
        let mut file = match File::open(&self.path) {
            Ok(f) => f,
            Err(e) => {
                self.follower.reset();
                self.pos = None;
                return Some(format!("cannot read {}: {e}", self.path.display()));
            }
        };
        let (len, inode) = match file.metadata() {
            Ok(m) => (m.len(), m.ino()),
            Err(e) => return Some(format!("cannot stat log: {e}")),
        };

        let (from, seed_floor) = match plan_read(self.pos, len, inode, SEED_BYTES) {
            ReadPlan::Continue { from } => (from, None),
            ReadPlan::Seed { from, floor } => {
                self.follower.clear_pending();
                (from, Some(floor))
            }
            ReadPlan::ResetAndSeed { from } => {
                self.follower.reset();
                (from, Some(0))
            }
        };

        let mut buf = Vec::new();
        if from < len {
            if let Err(e) = file
                .seek(SeekFrom::Start(from))
                .and_then(|_| file.by_ref().take(len - from).read_to_end(&mut buf))
            {
                return Some(format!("cannot read log: {e}"));
            }
        }

        match seed_floor {
            None => self.follower.ingest(&buf),
            Some(floor) => {
                let body = if from > 0 {
                    skip_partial_first_line(&buf)
                } else {
                    &buf[..]
                };
                // First byte of the first complete line we ingest.
                let boundary = from + (buf.len() - body.len()) as u64;
                let events = self.follower.connection_events();
                self.follower.ingest(body);
                if self.follower.connection_events() == events && boundary > floor {
                    match last_connection_event(
                        &mut file,
                        boundary,
                        floor,
                        SEED_BYTES,
                        BACKSCAN_CAP,
                    ) {
                        Ok(Some(found)) => self.follower.set_connection(found),
                        Ok(None) => {}
                        Err(e) => return Some(format!("cannot scan log: {e}")),
                    }
                }
            }
        }
        self.pos = Some(FilePos { offset: len, inode });
        None
    }
}

/// Background loop: query launchd + log, push a snapshot to the UI thread.
/// Wakes up early when the UI asks for a refresh (after an action).
fn spawn_poller(
    launchd: Launchd,
    log: PathBuf,
    interval: Duration,
    proxy: EventLoopProxy<UserEvent>,
    refresh: mpsc::Receiver<()>,
) {
    thread::spawn(move || {
        let mut reader = LogReader::new(log);
        let mut restarts = RestartTracker::default();
        loop {
            let agent = launchd.query();
            // A new copi process makes any logged connection stale. Reset
            // before reading the log so the new process's lines win.
            if restarts.observe(&agent) {
                reader.follower.reset_connection();
            }
            let log_note = reader.poll();
            let snapshot = Snapshot {
                status: derive_status(&agent, reader.follower.connection()),
                lines: reader.follower.recent_lines(LINE_WIDTH),
                log_note,
            };
            if proxy.send_event(UserEvent::Snapshot(snapshot)).is_err() {
                return; // event loop gone
            }
            match refresh.recv_timeout(interval) {
                Ok(()) | Err(mpsc::RecvTimeoutError::Timeout) => {}
                Err(mpsc::RecvTimeoutError::Disconnected) => return,
            }
        }
    });
}

fn icon_for(status: &Status) -> Option<Icon> {
    Icon::from_rgba(
        circle_icon_rgba(ICON_SIZE, status.color()),
        ICON_SIZE,
        ICON_SIZE,
    )
    .ok()
}

struct Ui {
    tray: TrayIcon,
    status_item: MenuItem,
    restart_item: MenuItem,
    start_item: MenuItem,
    console_item: MenuItem,
    quit_item: MenuItem,
    logs_menu: Submenu,
    log_items: Vec<MenuItem>,
    shown_lines: Option<Vec<String>>,
    last: Option<Snapshot>,
    error: Option<(String, Instant)>,
}

impl Ui {
    fn build() -> Result<Self, String> {
        let status_item = MenuItem::new("● Checking…", false, None);
        let restart_item = MenuItem::new("Restart copi", false, None);
        let start_item = MenuItem::new("Start copi", false, None);
        let logs_menu = Submenu::new("Recent logs", true);
        let console_item = MenuItem::new("Open logs in Console", true, None);
        let quit_item = MenuItem::new("Quit copi-tray", true, None);

        let menu = Menu::new();
        menu.append_items(&[
            &status_item,
            &PredefinedMenuItem::separator(),
            &restart_item,
            &start_item,
            &PredefinedMenuItem::separator(),
            &logs_menu,
            &console_item,
            &PredefinedMenuItem::separator(),
            &quit_item,
        ])
        .map_err(|e| e.to_string())?;

        let initial = Status {
            health: crate::status::Health::NotLoaded,
            pid: None,
            detail: None,
        };
        let mut builder = TrayIconBuilder::new()
            .with_menu(Box::new(menu))
            .with_tooltip("copi: checking…");
        if let Some(icon) = icon_for(&initial) {
            builder = builder.with_icon(icon);
        }
        let tray = builder.build().map_err(|e| e.to_string())?;

        Ok(Self {
            tray,
            status_item,
            restart_item,
            start_item,
            console_item,
            quit_item,
            logs_menu,
            log_items: Vec::new(),
            shown_lines: None,
            last: None,
            error: None,
        })
    }

    fn apply(&mut self, snapshot: Snapshot) {
        let status = &snapshot.status;
        let prev_health = self.last.as_ref().map(|s| s.status.health);
        if prev_health != Some(status.health) {
            let _ = self.tray.set_icon(icon_for(status));
        }
        let _ = self.tray.set_tooltip(Some(status.tooltip()));
        self.restart_item.set_enabled(status.is_running());
        self.start_item.set_enabled(!status.is_running());

        let mut lines = snapshot.lines.clone();
        if let Some(note) = &snapshot.log_note {
            lines.push(truncate(note, LINE_WIDTH));
        }
        if lines.is_empty() {
            lines.push("(no log lines yet)".into());
        }
        // Only rebuild the submenu when it changed, to avoid flicker.
        if self.shown_lines.as_ref() != Some(&lines) {
            for item in self.log_items.drain(..) {
                let _ = self.logs_menu.remove(&item);
            }
            for line in &lines {
                let item = MenuItem::new(line, false, None);
                let _ = self.logs_menu.append(&item);
                self.log_items.push(item);
            }
            self.shown_lines = Some(lines);
        }

        self.last = Some(snapshot);
        self.render_status();
    }

    fn render_status(&mut self) {
        if matches!(&self.error, Some((_, at)) if at.elapsed() > ERROR_TTL) {
            self.error = None;
        }
        let label = self
            .last
            .as_ref()
            .map_or_else(|| "● Checking…".to_string(), |s| s.status.label());
        let text = match &self.error {
            Some((err, _)) => truncate(&format!("{label} — {err}"), 100),
            None => label,
        };
        self.status_item.set_text(text);
    }

    fn current_agent(&self) -> AgentState {
        match self.last.as_ref().map(|s| s.status.health) {
            Some(crate::status::Health::NotLoaded) | None => AgentState::NotLoaded,
            Some(_) => AgentState::Stopped { last_exit: None },
        }
    }
}

/// Run a launchctl action off the UI thread, then trigger a refresh.
fn spawn_action<F>(proxy: &EventLoopProxy<UserEvent>, refresh: &mpsc::Sender<()>, action: F)
where
    F: FnOnce() -> Result<(), String> + Send + 'static,
{
    let proxy = proxy.clone();
    let refresh = refresh.clone();
    thread::spawn(move || {
        let event = match action() {
            Ok(()) => UserEvent::ActionOk,
            Err(e) => UserEvent::ActionFailed(e),
        };
        let _ = proxy.send_event(event);
        let _ = refresh.send(());
    });
}

fn open_in_console(log: &Path) -> Result<(), String> {
    if !log.exists() {
        return Err(format!("log not found: {}", log.display()));
    }
    let log = log.to_string_lossy();
    run("open", &["-a", "Console", &log])
}

fn current_uid() -> Result<String, String> {
    let out = Command::new("id")
        .arg("-u")
        .output()
        .map_err(|e| format!("id -u: {e}"))?;
    let uid = String::from_utf8_lossy(&out.stdout).trim().to_string();
    if !out.status.success() || uid.parse::<u32>().is_err() {
        return Err(format!("id -u returned {uid:?}"));
    }
    Ok(uid)
}

pub fn run_app(config: Config) -> Result<(), String> {
    let launchd = Launchd {
        uid: current_uid()?,
        label: config.label.clone(),
        plist: config.plist.clone(),
    };
    let log_path = config.log.clone();

    let mut event_loop = EventLoopBuilder::<UserEvent>::with_user_event().build();
    // Menu bar only: no Dock icon, no app switcher entry.
    event_loop.set_activation_policy(ActivationPolicy::Accessory);

    let proxy = event_loop.create_proxy();
    {
        let proxy = proxy.clone();
        MenuEvent::set_event_handler(Some(Arc::new(move |e| {
            let _ = proxy.send_event(UserEvent::Menu(e));
        })));
    }

    let (refresh_tx, refresh_rx) = mpsc::channel();
    let mut poller = Some((refresh_rx, log_path.clone()));
    let mut ui: Option<Ui> = None;
    let interval = Duration::from_secs(config.interval_secs.max(1));

    event_loop.run(move |event, _, control_flow| {
        *control_flow = ControlFlow::Wait;
        match event {
            // macOS requires the tray to be created once the loop is running.
            Event::NewEvents(StartCause::Init) => {
                match Ui::build() {
                    Ok(built) => ui = Some(built),
                    Err(e) => {
                        eprintln!("copi-tray: failed to create tray icon: {e}");
                        *control_flow = ControlFlow::Exit;
                        return;
                    }
                }
                if let Some((rx, log)) = poller.take() {
                    spawn_poller(launchd.clone(), log, interval, proxy.clone(), rx);
                }
            }
            Event::UserEvent(UserEvent::Snapshot(s)) => {
                if let Some(ui) = ui.as_mut() {
                    ui.apply(s);
                }
            }
            Event::UserEvent(UserEvent::ActionFailed(err)) => {
                eprintln!("copi-tray: {err}");
                if let Some(ui) = ui.as_mut() {
                    ui.error = Some((err, Instant::now()));
                    ui.render_status();
                }
            }
            Event::UserEvent(UserEvent::ActionOk) => {
                if let Some(ui) = ui.as_mut() {
                    ui.error = None;
                    ui.render_status();
                }
            }
            Event::UserEvent(UserEvent::Menu(e)) => {
                let Some(ui) = ui.as_mut() else { return };
                if e.id == *ui.quit_item.id() {
                    *control_flow = ControlFlow::Exit;
                } else if e.id == *ui.restart_item.id() {
                    ui.status_item.set_text("● Restarting…");
                    let l = launchd.clone();
                    spawn_action(&proxy, &refresh_tx, move || l.restart());
                } else if e.id == *ui.start_item.id() {
                    ui.status_item.set_text("● Starting…");
                    let l = launchd.clone();
                    let agent = ui.current_agent();
                    spawn_action(&proxy, &refresh_tx, move || l.start(&agent));
                } else if e.id == *ui.console_item.id() {
                    if let Err(err) = open_in_console(&log_path) {
                        ui.error = Some((err, Instant::now()));
                        ui.render_status();
                    }
                }
            }
            _ => {}
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::status::Connection;
    use std::fs::{self, OpenOptions};
    use std::io::Write;

    fn temp_log(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("copi-tray-test-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let path = dir.join(name);
        let _ = fs::remove_file(&path);
        path
    }

    fn append(path: &Path, text: &str) {
        let mut f = OpenOptions::new()
            .create(true)
            .append(true)
            .open(path)
            .unwrap();
        f.write_all(text.as_bytes()).unwrap();
    }

    fn spam_bytes(min: u64) -> String {
        let line = "Error reading clipboard: Failed to get clipboard content: x\n";
        line.repeat((min as usize / line.len()) + 1)
    }

    #[test]
    fn seed_finds_connected_line_older_than_the_tail() {
        let path = temp_log("seed.log");
        append(&path, "Connected to server at a:1\n");
        append(&path, &spam_bytes(SEED_BYTES * 2));
        let mut r = LogReader::new(path.clone());
        assert_eq!(r.poll(), None);
        assert_eq!(
            r.follower.connection(),
            &Connection::Connected { addr: "a:1".into() }
        );
        let _ = fs::remove_file(path);
    }

    #[test]
    fn rotation_resets_even_when_new_file_is_longer() {
        let path = temp_log("rotate.log");
        append(&path, "Connected to server at a:1\n");
        let mut r = LogReader::new(path.clone());
        r.poll();
        assert!(matches!(
            r.follower.connection(),
            Connection::Connected { .. }
        ));

        let rotated = path.with_extension("log.0");
        fs::rename(&path, &rotated).unwrap();
        append(&path, "Starting clipboard sync client...\n");
        append(&path, "Received clipboard from server: x\n");
        assert_eq!(r.poll(), None);
        assert_eq!(r.follower.connection(), &Connection::Unknown);
        assert_eq!(
            r.follower.recent_lines(80),
            vec![
                "Starting clipboard sync client...".to_string(),
                "Received clipboard from server: x".into()
            ]
        );
        let _ = fs::remove_file(path);
        let _ = fs::remove_file(rotated);
    }

    #[test]
    fn big_jump_drops_partial_line_and_scans_skipped_range() {
        let path = temp_log("jump.log");
        append(&path, "Connected to ser");
        let mut r = LogReader::new(path.clone());
        r.poll();
        append(&path, "ver at a:1\nServer closed connection\n");
        append(&path, &spam_bytes(SEED_BYTES * 2));
        r.poll();
        assert!(
            matches!(r.follower.connection(), Connection::Disconnected { .. }),
            "{:?}",
            r.follower.connection()
        );
        assert!(r.follower.recent_lines(80).is_empty());
        let _ = fs::remove_file(path);
    }
}
