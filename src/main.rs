mod modules;

use anyhow::Result;
use clap::{Parser, Subcommand};
use modules::clipboard::ClipboardMonitor;
use modules::reconnect::{
    format_remaining, Action, ReconnectDeadline, RECONNECT_TIMEOUT, RETRY_INTERVAL,
};
use modules::sync::{ClipboardContent, ClipboardMessage, SyncClient, SyncServer};
use std::net::SocketAddr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Instant;
use tokio::sync::{broadcast, mpsc};

#[derive(Parser)]
#[command(name = "copi")]
#[command(about = "A cross-platform clipboard synchronization tool", long_about = None)]
struct Cli {
    #[command(subcommand)]
    command: Commands,
}

#[derive(Subcommand)]
enum Commands {
    Server {
        #[arg(short, long, default_value = "0.0.0.0:9527")]
        addr: SocketAddr,

        /// 只转发模式：不访问剪贴板，仅在客户端之间转发数据（适用于无图形界面的服务器）
        #[arg(short, long)]
        relay_only: bool,
    },
    Client {
        #[arg(short, long)]
        server: SocketAddr,

        #[arg(short, long, default_value = "0.0.0.0:9528")]
        listen: SocketAddr,
    },
}

#[tokio::main]
async fn main() -> Result<()> {
    let cli = Cli::parse();

    match cli.command {
        Commands::Server { addr, relay_only } => {
            run_server(addr, relay_only).await?;
        }
        Commands::Client { server, listen } => {
            run_client(server, listen).await?;
        }
    }

    Ok(())
}

async fn run_server(addr: SocketAddr, relay_only: bool) -> Result<()> {
    println!("Starting clipboard sync server...");
    println!("Platform: {}", std::env::consts::OS);

    if relay_only {
        println!("Running in relay-only mode (no clipboard access)");
    }

    let (tx, mut rx) = mpsc::unbounded_channel();
    let (broadcast_tx, _) = broadcast::channel::<ClipboardMessage>(100);

    let server = SyncServer::new(addr, tx.clone(), broadcast_tx.clone());

    let server_handle = tokio::spawn(async move {
        if let Err(e) = server.start().await {
            eprintln!("Server error: {}", e);
        }
    });

    if relay_only {
        // 只转发模式：只接收来自客户端的消息并转发，不访问剪贴板
        let receive_handle = tokio::spawn(async move {
            while let Some(message) = rx.recv().await {
                match &message.content {
                    ClipboardContent::Text(text) => {
                        println!("Received clipboard content from client: text ({} bytes), relaying to other clients...", text.len());
                    }
                    ClipboardContent::Image { width, height, .. } => {
                        println!("Received clipboard content from client: image ({}x{}), relaying to other clients...", width, height);
                    }
                    ClipboardContent::Html { html, .. } => {
                        println!("Received clipboard content from client: html ({} bytes), relaying to other clients...", html.len());
                    }
                }
                // 在只转发模式下，通过 broadcast 发送给其他客户端（保留 client_id）
                if let Err(e) = broadcast_tx.send(message) {
                    eprintln!("Failed to broadcast: {}", e);
                }
            }
        });

        tokio::try_join!(server_handle, receive_handle)?;
    } else {
        // 正常模式：访问剪贴板
        // 统一的剪贴板管理任务，避免重复广播
        let clipboard_handle = tokio::spawn(async move {
            let mut clipboard = match ClipboardMonitor::new() {
                Ok(c) => c,
                Err(e) => {
                    eprintln!("Failed to create clipboard monitor: {}", e);
                    return;
                }
            };

            let (local_tx, mut local_rx) = mpsc::unbounded_channel();

            // 剪贴板监控任务
            let monitor_handle = {
                let local_tx = local_tx.clone();
                tokio::spawn(async move {
                    loop {
                        tokio::time::sleep(tokio::time::Duration::from_millis(500)).await;
                        if let Err(e) = local_tx.send(()) {
                            eprintln!("Monitor channel closed: {}", e);
                            break;
                        }
                    }
                })
            };

            loop {
                tokio::select! {
                    // 检查本地剪贴板变化
                    Some(_) = local_rx.recv() => {
                        if let Ok(Some(content)) = clipboard.get_clipboard_content() {
                            match &content {
                                ClipboardContent::Text(text) => {
                                    println!("Server clipboard changed: text ({} bytes), broadcasting to clients...", text.len());
                                }
                                ClipboardContent::Image { width, height, .. } => {
                                    println!("Server clipboard changed: image ({}x{}), broadcasting to clients...", width, height);
                                }
                                ClipboardContent::Html { html, .. } => {
                                    println!("Server clipboard changed: html ({} bytes), broadcasting to clients...", html.len());
                                }
                            }
                            let message = ClipboardMessage {
                                content,
                                timestamp: std::time::SystemTime::now()
                                    .duration_since(std::time::UNIX_EPOCH)
                                    .unwrap()
                                    .as_secs(),
                                client_id: None, // 服务器本地的剪贴板变化没有 client_id
                            };
                            if let Err(e) = broadcast_tx.send(message) {
                                eprintln!("Failed to broadcast: {}", e);
                            }
                        }
                    }
                    // 接收来自客户端的消息
                    Some(message) = rx.recv() => {
                        match &message.content {
                            ClipboardContent::Text(text) => {
                                println!(
                                    "Received clipboard content from client: text ({} bytes)",
                                    text.len()
                                );
                            }
                            ClipboardContent::Image { width, height, .. } => {
                                println!(
                                    "Received clipboard content from client: image ({}x{})",
                                    width, height
                                );
                            }
                            ClipboardContent::Html { html, .. } => {
                                println!(
                                    "Received clipboard content from client: html ({} bytes)",
                                    html.len()
                                );
                            }
                        }
                        // 更新服务器剪贴板（会同时更新 hash）
                        if let Err(e) = clipboard.set_clipboard_content(&message.content) {
                            eprintln!("Failed to set server clipboard: {}", e);
                        }
                    }
                    else => break,
                }
            }

            monitor_handle.abort();
        });

        tokio::try_join!(server_handle, clipboard_handle)?;
    }

    Ok(())
}

async fn run_client(server_addr: SocketAddr, _listen_addr: SocketAddr) -> Result<()> {
    println!("Starting clipboard sync client...");
    println!("Platform: {}", std::env::consts::OS);
    println!("Connecting to server: {}", server_addr);

    // Generate unique client ID
    let client_id = format!(
        "{}-{}",
        std::env::consts::OS,
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_micros()
    );
    println!("Client ID: {}", client_id);

    // Channel for sending clipboard content to server (broadcast for reconnection support)
    let (to_server_tx, _) = broadcast::channel::<ClipboardContent>(100);
    // Channel for receiving clipboard content from server
    let (from_server_tx, from_server_rx) = mpsc::unbounded_channel();

    let client = SyncClient::new(server_addr, client_id.clone());

    // Task to maintain connection with server (bidirectional)
    let to_server_for_connection = to_server_tx.clone();
    // Set by the connection task right before it returns for good, so the
    // clipboard task stops trying to send (nobody is listening anymore).
    let gave_up = Arc::new(AtomicBool::new(false));
    let gave_up_for_connection = gave_up.clone();
    // `SyncClient::connect_bidirectional` returns `Err` only when the TCP
    // connect itself fails; once connected it always ends with `Ok(())` (also
    // when the connection later breaks on a read/write error, which is only
    // logged). So `Ok` means "a connection was established", and ends the
    // current failure streak; `Err` is a failed attempt.
    let connection_handle = tokio::spawn(async move {
        // The clock starts now, so the initial connect attempt is covered too.
        let mut deadline = ReconnectDeadline::new(RECONNECT_TIMEOUT, Instant::now());
        loop {
            let to_server_rx = to_server_for_connection.subscribe();
            match client
                .connect_bidirectional(from_server_tx.clone(), to_server_rx)
                .await
            {
                Ok(_) => {
                    // Failures are counted from the moment the connection ended.
                    deadline.on_success(Instant::now());
                    println!("Connection closed, reconnecting...");
                    tokio::time::sleep(RETRY_INTERVAL).await;
                }
                Err(e) => {
                    let now = Instant::now();
                    match deadline.on_failure(now) {
                        Action::GiveUp => {
                            eprintln!("Connection error: {}", e);
                            println!(
                                "Giving up: unable to reach the server for {}s. Restart copi to try again.",
                                RECONNECT_TIMEOUT.as_secs()
                            );
                            // Tell the clipboard task before returning: this
                            // task drops its broadcast receiver, so further
                            // sends would only fail.
                            gave_up_for_connection.store(true, Ordering::Release);
                            // Return normally instead of Err/exit: an Err would
                            // make `try_join!` below tear down the clipboard
                            // task and end the process, which launchd KeepAlive
                            // would immediately restart, defeating the give-up.
                            // With `()` the process stays alive (the clipboard
                            // task keeps running) and just stops connecting.
                            return;
                        }
                        Action::Retry { remaining, delay } => {
                            eprintln!(
                                "Connection error: {}, retrying in {}s ({} left)...",
                                e,
                                // Normally 5s; shorter only for the last wait
                                // before the deadline. Rounded up.
                                delay.as_secs() + u64::from(delay.subsec_nanos() > 0),
                                format_remaining(remaining)
                            );
                            tokio::time::sleep(delay).await;
                        }
                    }
                }
            }
        }
    });

    // Unified clipboard management task
    // This task handles both monitoring local changes and receiving from server
    let client_id_for_clipboard = client_id.clone();
    let mut warned_gave_up = false;
    let clipboard_handle = tokio::spawn(async move {
        let mut clipboard = match ClipboardMonitor::new() {
            Ok(c) => c,
            Err(e) => {
                eprintln!("Failed to create clipboard monitor: {}", e);
                return;
            }
        };

        let (local_tx, mut local_rx) = mpsc::unbounded_channel();
        let mut from_server_rx = from_server_rx;

        // Spawn clipboard monitoring task
        let monitor_handle = {
            let local_tx = local_tx.clone();
            tokio::spawn(async move {
                loop {
                    tokio::time::sleep(tokio::time::Duration::from_millis(500)).await;
                    if let Err(e) = local_tx.send(()) {
                        eprintln!("Monitor channel closed: {}", e);
                        break;
                    }
                }
            })
        };

        loop {
            tokio::select! {
                // Check local clipboard changes
                Some(_) = local_rx.recv() => {
                    if gave_up.load(Ordering::Acquire) {
                        // The connection task is gone for good: sending would
                        // only fail, once per clipboard change.
                        if !warned_gave_up {
                            warned_gave_up = true;
                            println!("Not syncing: client gave up reconnecting; restart copi to resume.");
                        }
                    } else if let Ok(Some(content)) = clipboard.get_clipboard_content() {
                        match &content {
                            ClipboardContent::Text(text) => {
                                println!(
                                    "Local clipboard changed, sending to server: text ({} bytes)",
                                    text.len()
                                );
                            }
                            ClipboardContent::Image { width, height, .. } => {
                                println!(
                                    "Local clipboard changed, sending to server: image ({}x{})",
                                    width, height
                                );
                            }
                            ClipboardContent::Html { html, .. } => {
                                println!(
                                    "Local clipboard changed, sending to server: html ({} bytes)",
                                    html.len()
                                );
                            }
                        }
                        if let Err(e) = to_server_tx.send(content) {
                            eprintln!("Failed to send to server: {}", e);
                        }
                    }
                }
                // Receive from server
                Some(message) = from_server_rx.recv() => {
                    // Skip messages from ourselves
                    if message.client_id.as_ref() == Some(&client_id_for_clipboard) {
                        continue;
                    }

                    match &message.content {
                        ClipboardContent::Text(text) => {
                            println!(
                                "Received clipboard from server: text ({} bytes)",
                                text.len()
                            );
                        }
                        ClipboardContent::Image { width, height, .. } => {
                            println!(
                                "Received clipboard from server: image ({}x{})",
                                width, height
                            );
                        }
                        ClipboardContent::Html { html, .. } => {
                            println!(
                                "Received clipboard from server: html ({} bytes)",
                                html.len()
                            );
                        }
                    }
                    // Update clipboard and hash together
                    if let Err(e) = clipboard.set_clipboard_content(&message.content) {
                        eprintln!("Failed to set clipboard: {}", e);
                    }
                }
                else => break,
            }
        }

        monitor_handle.abort();
    });

    tokio::try_join!(connection_handle, clipboard_handle)?;

    Ok(())
}
