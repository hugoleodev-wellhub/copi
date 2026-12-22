//! `copi-tray`: macOS menu bar app that shows the status of the copi
//! LaunchAgent, lets you restart it and shows its recent logs.
//!
//! It only manages the existing LaunchAgent through `launchctl`; it never runs
//! clipboard sync itself.

// The pure logic is compiled (and tested) everywhere, but only the macOS GUI uses it.
#![cfg_attr(not(target_os = "macos"), allow(dead_code))]

mod status;

#[cfg(target_os = "macos")]
mod app;

use clap::Parser;
use std::path::PathBuf;

const DEFAULT_LABEL: &str = "com.copi.client";

#[derive(Parser, Debug)]
#[command(name = "copi-tray")]
#[command(about = "Menu bar app to monitor and restart the copi LaunchAgent (macOS)")]
struct Cli {
    /// launchd label of the copi LaunchAgent
    #[arg(long, default_value = DEFAULT_LABEL)]
    label: String,

    /// copi log file [default: $HOME/Library/Logs/copi.log]
    #[arg(long)]
    log: Option<PathBuf>,

    /// LaunchAgent plist used by "Start" when the agent is not loaded
    /// [default: $HOME/Library/LaunchAgents/<label>.plist]
    #[arg(long)]
    plist: Option<PathBuf>,

    /// Seconds between status polls
    #[arg(long, default_value_t = 3)]
    interval_secs: u64,
}

/// Resolved configuration.
#[derive(Debug, Clone)]
pub struct Config {
    pub label: String,
    pub log: PathBuf,
    pub plist: PathBuf,
    pub interval_secs: u64,
}

impl Cli {
    fn resolve(self, home: Option<PathBuf>) -> Result<Config, String> {
        let home = || {
            home.clone()
                .ok_or("HOME is not set; pass --log and --plist")
        };
        let log = match self.log {
            Some(p) => p,
            None => home()?.join("Library/Logs/copi.log"),
        };
        let plist = match self.plist {
            Some(p) => p,
            None => home()?
                .join("Library/LaunchAgents")
                .join(format!("{}.plist", self.label)),
        };
        Ok(Config {
            label: self.label,
            log,
            plist,
            interval_secs: self.interval_secs,
        })
    }
}

fn main() {
    let cli = Cli::parse();
    let config = match cli.resolve(std::env::var_os("HOME").map(PathBuf::from)) {
        Ok(c) => c,
        Err(e) => {
            eprintln!("copi-tray: {e}");
            std::process::exit(2);
        }
    };

    #[cfg(target_os = "macos")]
    if let Err(e) = app::run_app(config) {
        eprintln!("copi-tray: {e}");
        std::process::exit(1);
    }

    #[cfg(not(target_os = "macos"))]
    {
        let _ = config;
        eprintln!("copi-tray: only macOS is supported (it manages a launchd LaunchAgent)");
        std::process::exit(1);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn defaults_derive_from_home_and_label() {
        let cli = Cli::parse_from(["copi-tray", "--label", "com.example.copi"]);
        let c = cli.resolve(Some(PathBuf::from("/home/u"))).unwrap();
        assert_eq!(c.log, PathBuf::from("/home/u/Library/Logs/copi.log"));
        assert_eq!(
            c.plist,
            PathBuf::from("/home/u/Library/LaunchAgents/com.example.copi.plist")
        );
        assert_eq!(c.interval_secs, 3);
    }

    #[test]
    fn explicit_paths_do_not_need_home() {
        let cli = Cli::parse_from([
            "copi-tray",
            "--log",
            "/tmp/a.log",
            "--plist",
            "/tmp/a.plist",
        ]);
        let c = cli.resolve(None).unwrap();
        assert_eq!(c.label, DEFAULT_LABEL);
        assert_eq!(c.log, PathBuf::from("/tmp/a.log"));
        assert_eq!(c.plist, PathBuf::from("/tmp/a.plist"));
    }

    #[test]
    fn missing_home_without_paths_is_an_error() {
        let cli = Cli::parse_from(["copi-tray"]);
        assert!(cli.resolve(None).is_err());
    }
}
