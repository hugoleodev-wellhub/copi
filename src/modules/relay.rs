use super::sync::{ClipboardContent, ClipboardMessage};
use anyhow::Result;
use tokio::sync::broadcast;

/// Short human-readable summary of a clipboard payload for log lines, e.g.
/// `text (5 bytes)`, `image (2x3)` or `html (12 bytes)`. The clipboard data
/// itself is never logged.
pub fn describe_content(content: &ClipboardContent) -> String {
    match content {
        ClipboardContent::Text(text) => format!("text ({} bytes)", text.len()),
        ClipboardContent::Image { width, height, .. } => {
            format!("image ({}x{})", width, height)
        }
        ClipboardContent::Html { html, .. } => format!("html ({} bytes)", html.len()),
    }
}

/// Handle a clipboard update received from a client when the server runs in
/// normal (non-relay-only) mode.
///
/// 1. The message is broadcast to every connected client first, unchanged
///    (`client_id` and `timestamp` are kept: clients drop their own echo by
///    `client_id`).
/// 2. Only then is it handed to `apply_to_clipboard` to update the server
///    machine's own clipboard.
///
/// The order matters: applying to the clipboard can fail (e.g. a server
/// without a display), and that must never stop the other clients from getting
/// the update. Neither step's failure is propagated; both are logged.
///
/// No loop: `ClipboardMonitor::set_clipboard_content` records the hash of what
/// it wrote, so the server's own monitor does not broadcast it a second time.
pub fn forward_client_message(
    message: ClipboardMessage,
    broadcast_tx: &broadcast::Sender<ClipboardMessage>,
    apply_to_clipboard: impl FnOnce(&ClipboardContent) -> Result<()>,
) {
    // Keep what we need for step 2, the message itself moves into the channel.
    let content = message.content.clone();

    // `send` only fails when there are no receivers at all. That is not an
    // error for the server (e.g. the sender already disconnected), so it is a
    // plain notice and not an "error" line.
    if broadcast_tx.send(message).is_err() {
        println!("No clients connected, nothing to forward");
    }

    if let Err(e) = apply_to_clipboard(&content) {
        eprintln!("Failed to set server clipboard: {}", e);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::modules::sync::{read_message, write_message, SyncServer};
    use std::cell::RefCell;
    use std::net::SocketAddr;
    use std::sync::{Arc, Mutex};
    use std::time::Duration;
    use tokio::net::TcpStream;
    use tokio::sync::mpsc;
    use tokio::time::{sleep, timeout};

    // No real clipboard anywhere: the clipboard side is always a fake closure.

    fn text(s: &str) -> ClipboardContent {
        ClipboardContent::Text(s.to_string())
    }

    fn msg(content: ClipboardContent, timestamp: u64, client_id: Option<&str>) -> ClipboardMessage {
        ClipboardMessage {
            content,
            timestamp,
            client_id: client_id.map(str::to_string),
        }
    }

    // `ClipboardMessage` has no `PartialEq`; compare the wire form instead.
    fn json(m: &ClipboardMessage) -> String {
        serde_json::to_string(m).unwrap()
    }

    fn samples() -> Vec<ClipboardMessage> {
        vec![
            msg(text("hello"), 100, Some("macos-1")),
            msg(
                ClipboardContent::Html {
                    html: "<b>hi</b>".into(),
                    text: "hi".into(),
                },
                101,
                Some("android-2"),
            ),
            msg(
                ClipboardContent::Image {
                    data: "iVBORw0KGgo=".into(),
                    width: 2,
                    height: 3,
                },
                102,
                Some("macos-1"),
            ),
            // server-originated message
            msg(text("from the server"), 103, None),
        ]
    }

    #[test]
    fn describe_content_keeps_the_log_wording() {
        assert_eq!(describe_content(&text("hello")), "text (5 bytes)");
        assert_eq!(
            describe_content(&ClipboardContent::Image {
                data: String::new(),
                width: 4,
                height: 5
            }),
            "image (4x5)"
        );
        assert_eq!(
            describe_content(&ClipboardContent::Html {
                html: "<p>x</p>".into(),
                text: "x".into()
            }),
            "html (8 bytes)"
        );
    }

    #[test]
    fn broadcasts_unchanged_to_every_subscriber_including_the_sender() {
        for original in samples() {
            let (tx, _keep) = broadcast::channel::<ClipboardMessage>(16);
            // 3 "connected clients"; the first one is the sender's own handler.
            let mut rxs = [tx.subscribe(), tx.subscribe(), tx.subscribe()];

            forward_client_message(original.clone(), &tx, |_| Ok(()));

            for rx in rxs.iter_mut() {
                let got = rx.try_recv().expect("every client gets the message");
                assert_eq!(json(&got), json(&original));
                assert_eq!(got.client_id, original.client_id);
                assert_eq!(got.timestamp, original.timestamp);
                assert!(rx.try_recv().is_err(), "delivered exactly once");
            }
        }
    }

    #[test]
    fn broadcast_happens_before_the_clipboard_is_touched() {
        let (tx, _keep) = broadcast::channel::<ClipboardMessage>(16);
        let mut rx = tx.subscribe();
        let original = msg(text("order"), 7, Some("macos-1"));
        let order: RefCell<Vec<&'static str>> = RefCell::new(Vec::new());
        let received_before_apply = RefCell::new(None);
        let applied = RefCell::new(None);

        forward_client_message(original.clone(), &tx, |content| {
            order.borrow_mut().push("clipboard");
            // The message must already be waiting in the channel here.
            *received_before_apply.borrow_mut() = Some(rx.try_recv().is_ok());
            *applied.borrow_mut() = Some(content.clone());
            Ok(())
        });
        order.borrow_mut().push("returned");

        assert_eq!(*received_before_apply.borrow(), Some(true));
        assert_eq!(*order.borrow(), vec!["clipboard", "returned"]);
        // The closure receives the message content.
        assert_eq!(
            serde_json::to_string(applied.borrow().as_ref().unwrap()).unwrap(),
            serde_json::to_string(&original.content).unwrap()
        );
    }

    #[test]
    fn clipboard_failure_does_not_undo_or_skip_the_broadcast() {
        let (tx, _keep) = broadcast::channel::<ClipboardMessage>(16);
        let mut rx = tx.subscribe();
        let original = msg(text("no display"), 8, Some("android-2"));
        let called = RefCell::new(false);

        // Returns normally even though the clipboard fails (no panic).
        forward_client_message(original.clone(), &tx, |_| {
            *called.borrow_mut() = true;
            anyhow::bail!("Clipboard not initialized")
        });

        assert!(*called.borrow());
        let got = rx
            .try_recv()
            .expect("broadcast happened before the failure");
        assert_eq!(json(&got), json(&original));
    }

    #[test]
    fn zero_subscribers_does_not_panic_and_still_applies_to_the_clipboard() {
        let (tx, rx) = broadcast::channel::<ClipboardMessage>(16);
        drop(rx);
        assert_eq!(tx.receiver_count(), 0);
        let called = RefCell::new(0);

        forward_client_message(msg(text("alone"), 9, Some("x")), &tx, |_| {
            *called.borrow_mut() += 1;
            Ok(())
        });

        assert_eq!(*called.borrow(), 1);
    }

    #[test]
    fn server_originated_and_client_messages_both_pass_through_untouched() {
        // Covered per variant by the fan-out test; this pins the client_id
        // handling explicitly.
        let (tx, _keep) = broadcast::channel::<ClipboardMessage>(16);
        let mut rx = tx.subscribe();

        forward_client_message(msg(text("a"), 1, None), &tx, |_| Ok(()));
        forward_client_message(msg(text("b"), 2, Some("macos-1")), &tx, |_| Ok(()));

        assert_eq!(rx.try_recv().unwrap().client_id, None);
        assert_eq!(rx.try_recv().unwrap().client_id.as_deref(), Some("macos-1"));
    }

    // ---- real SyncServer over loopback, fake clipboard ----

    async fn connect_with_retry(
        addr: SocketAddr,
    ) -> (
        tokio::net::tcp::OwnedReadHalf,
        tokio::net::tcp::OwnedWriteHalf,
    ) {
        for _ in 0..100 {
            if let Ok(stream) = TcpStream::connect(addr).await {
                return stream.into_split();
            }
            sleep(Duration::from_millis(20)).await;
        }
        panic!("could not connect to the test server at {}", addr);
    }

    #[tokio::test]
    async fn server_fans_out_a_client_message_to_the_other_client_and_echoes_to_the_sender() {
        // A free port: bind port 0, read it, release it. There is a small
        // window before the server rebinds it; `connect_with_retry` covers the
        // server's start-up, not a port theft (unlikely on loopback).
        let probe = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = probe.local_addr().unwrap();
        drop(probe);

        // Same wiring as run_server's normal mode, with a fake clipboard.
        let (tx, mut rx) = mpsc::unbounded_channel();
        let (broadcast_tx, _) = broadcast::channel::<ClipboardMessage>(100);
        let server = SyncServer::new(addr, tx, broadcast_tx.clone());
        let server_task = tokio::spawn(async move {
            let _ = server.start().await;
        });

        let applied: Arc<Mutex<Vec<String>>> = Arc::new(Mutex::new(Vec::new()));
        let applied_in_loop = applied.clone();
        let broadcast_for_loop = broadcast_tx.clone();
        let loop_task = tokio::spawn(async move {
            while let Some(message) = rx.recv().await {
                let applied = applied_in_loop.clone();
                forward_client_message(message, &broadcast_for_loop, move |content| {
                    applied.lock().unwrap().push(describe_content(content));
                    Ok(())
                });
            }
        });

        let (mut read_a, mut write_a) = connect_with_retry(addr).await;
        let (mut read_b, _write_b) = connect_with_retry(addr).await;

        // Wait until the server has subscribed both connections, otherwise the
        // message could be sent before B is listening.
        timeout(Duration::from_secs(5), async {
            while broadcast_tx.receiver_count() < 2 {
                sleep(Duration::from_millis(10)).await;
            }
        })
        .await
        .expect("both clients subscribed");

        let sent = msg(text("from A"), 1234, Some("client-a"));
        write_message(&mut write_a, &sent).await.unwrap();

        let got_b: ClipboardMessage = timeout(Duration::from_secs(5), read_message(&mut read_b))
            .await
            .expect("B receives in time")
            .unwrap();
        assert_eq!(json(&got_b), json(&sent));
        assert_eq!(got_b.client_id.as_deref(), Some("client-a"));

        // A gets its own echo back (clients drop it by client_id).
        let got_a: ClipboardMessage = timeout(Duration::from_secs(5), read_message(&mut read_a))
            .await
            .expect("A receives its echo in time")
            .unwrap();
        assert_eq!(json(&got_a), json(&sent));

        // The fake server clipboard was applied exactly once.
        assert_eq!(*applied.lock().unwrap(), vec!["text (6 bytes)".to_string()]);

        server_task.abort();
        loop_task.abort();
    }
}
