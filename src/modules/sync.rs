use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};
use std::future::Future;
use std::net::SocketAddr;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::tcp::{OwnedReadHalf, OwnedWriteHalf};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{broadcast, mpsc};

/// Upper bound for one TCP connect attempt. Without it an unanswered SYN
/// (e.g. an offline Tailscale peer) blocks for the OS default (~75s on macOS),
/// which would let the reconnect deadline fire well after it was reached.
pub const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);

/// Await a connect future for at most `limit`, turning a timeout into an error
/// (`connect timed out after 10s`) and passing the connect's own error through.
async fn with_connect_timeout<T>(
    limit: Duration,
    connect: impl Future<Output = std::io::Result<T>>,
) -> Result<T> {
    match tokio::time::timeout(limit, connect).await {
        Ok(result) => Ok(result?),
        Err(_) => anyhow::bail!("connect timed out after {:?}", limit),
    }
}

#[derive(Serialize, Deserialize, Debug, Clone)]
pub enum ClipboardContent {
    Text(String),
    Image {
        // PNG format, base64 encoded
        data: String,
        width: u32,
        height: u32,
    },
    Html {
        // HTML content
        html: String,
        // Plain text fallback
        #[serde(default)]
        text: String,
    },
}

#[derive(Serialize, Deserialize, Debug, Clone)]
pub struct ClipboardMessage {
    pub content: ClipboardContent,
    pub timestamp: u64,
    #[serde(default)]
    pub client_id: Option<String>,
}

// Helper functions for length-prefixed message protocol
pub(crate) async fn read_message<T: for<'de> Deserialize<'de>>(
    reader: &mut OwnedReadHalf,
) -> Result<T> {
    // Read 4-byte length prefix (big-endian)
    let mut len_bytes = [0u8; 4];
    reader
        .read_exact(&mut len_bytes)
        .await
        .context("Failed to read message length")?;
    let len = u32::from_be_bytes(len_bytes) as usize;

    // Validate message length
    if len == 0 || len > 10_000_000 {
        // Max 10MB
        anyhow::bail!("Invalid message length: {}", len);
    }

    // Read message data
    let mut buffer = vec![0u8; len];
    reader
        .read_exact(&mut buffer)
        .await
        .context("Failed to read message data")?;

    // Deserialize JSON
    serde_json::from_slice(&buffer).context("Failed to deserialize message")
}

pub(crate) async fn write_message<T: Serialize>(
    writer: &mut OwnedWriteHalf,
    message: &T,
) -> Result<()> {
    // Serialize to JSON
    let data = serde_json::to_vec(message).context("Failed to serialize message")?;

    // Write length prefix (4 bytes, big-endian)
    let len = data.len() as u32;
    writer
        .write_all(&len.to_be_bytes())
        .await
        .context("Failed to write length prefix")?;

    // Write message data
    writer
        .write_all(&data)
        .await
        .context("Failed to write message data")?;

    writer.flush().await.context("Failed to flush")?;

    Ok(())
}

pub struct SyncServer {
    addr: SocketAddr,
    tx: mpsc::UnboundedSender<ClipboardMessage>,
    broadcast_tx: broadcast::Sender<ClipboardMessage>,
}

impl SyncServer {
    pub fn new(
        addr: SocketAddr,
        tx: mpsc::UnboundedSender<ClipboardMessage>,
        broadcast_tx: broadcast::Sender<ClipboardMessage>,
    ) -> Self {
        Self {
            addr,
            tx,
            broadcast_tx,
        }
    }

    pub async fn start(&self) -> Result<()> {
        let listener = TcpListener::bind(self.addr).await?;
        println!("Server listening on {}", self.addr);

        loop {
            let (socket, addr) = listener.accept().await?;
            println!("New connection from {}", addr);

            let tx = self.tx.clone();
            let broadcast_rx = self.broadcast_tx.subscribe();
            tokio::spawn(async move {
                if let Err(e) = Self::handle_client(socket, tx, broadcast_rx).await {
                    eprintln!("Error handling client {}: {}", addr, e);
                }
            });
        }
    }

    async fn handle_client(
        socket: TcpStream,
        tx: mpsc::UnboundedSender<ClipboardMessage>,
        mut broadcast_rx: broadcast::Receiver<ClipboardMessage>,
    ) -> Result<()> {
        let (mut read_half, mut write_half) = socket.into_split();

        // Task to receive messages from client
        let receive_handle = tokio::spawn(async move {
            loop {
                match read_message::<ClipboardMessage>(&mut read_half).await {
                    Ok(message) => {
                        if let Err(e) = tx.send(message) {
                            eprintln!("Failed to send to channel: {}", e);
                            break;
                        }
                    }
                    Err(e) => {
                        if e.to_string().contains("Failed to read message length") {
                            // Connection closed
                            break;
                        }
                        eprintln!("Error reading from client: {}", e);
                        break;
                    }
                }
            }
        });

        // Task to broadcast messages to client
        let broadcast_handle = tokio::spawn(async move {
            loop {
                match broadcast_rx.recv().await {
                    Ok(message) => {
                        if let Err(e) = write_message(&mut write_half, &message).await {
                            eprintln!("Failed to write to client: {}", e);
                            break;
                        }
                    }
                    Err(e) => {
                        eprintln!("Broadcast receive error: {}", e);
                        break;
                    }
                }
            }
        });

        // Wait for either task to complete
        tokio::select! {
            _ = receive_handle => {},
            _ = broadcast_handle => {},
        }

        Ok(())
    }
}

#[derive(Clone)]
pub struct SyncClient {
    addr: SocketAddr,
    client_id: String,
}

impl SyncClient {
    pub fn new(addr: SocketAddr, client_id: String) -> Self {
        Self { addr, client_id }
    }

    pub async fn connect_bidirectional(
        &self,
        tx: mpsc::UnboundedSender<ClipboardMessage>,
        mut rx: broadcast::Receiver<ClipboardContent>,
    ) -> Result<()> {
        let stream = with_connect_timeout(CONNECT_TIMEOUT, TcpStream::connect(self.addr)).await?;
        println!("Connected to server at {}", self.addr);

        let (mut read_half, mut write_half) = stream.into_split();

        // Task to receive messages from server
        let receive_handle = tokio::spawn(async move {
            loop {
                match read_message::<ClipboardMessage>(&mut read_half).await {
                    Ok(message) => {
                        if let Err(e) = tx.send(message) {
                            eprintln!("Failed to send received message: {}", e);
                            break;
                        }
                    }
                    Err(e) => {
                        if e.to_string().contains("Failed to read message length") {
                            println!("Server closed connection");
                            break;
                        }
                        eprintln!("Error reading from server: {}", e);
                        break;
                    }
                }
            }
        });

        // Task to send messages to server
        let client_id = self.client_id.clone();
        let send_handle = tokio::spawn(async move {
            loop {
                match rx.recv().await {
                    Ok(content) => {
                        let message = ClipboardMessage {
                            content,
                            timestamp: std::time::SystemTime::now()
                                .duration_since(std::time::UNIX_EPOCH)
                                .unwrap()
                                .as_secs(),
                            client_id: Some(client_id.clone()),
                        };

                        if let Err(e) = write_message(&mut write_half, &message).await {
                            eprintln!("Failed to send to server: {}", e);
                            break;
                        }
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => {
                        // Skip lagged messages
                        continue;
                    }
                    Err(_) => {
                        break;
                    }
                }
            }
        });

        // Wait for either task to complete
        tokio::select! {
            _ = receive_handle => {},
            _ = send_handle => {},
        }

        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io;

    // The wrapper is tested on futures, not sockets, so no network is needed.
    // The limits are real but tiny (tens of ms).

    #[tokio::test]
    async fn connect_that_never_completes_times_out() {
        let started = std::time::Instant::now();
        let err = with_connect_timeout(
            Duration::from_millis(50),
            std::future::pending::<io::Result<()>>(),
        )
        .await
        .unwrap_err();
        assert_eq!(err.to_string(), "connect timed out after 50ms");
        assert!(started.elapsed() < Duration::from_secs(5));
    }

    #[test]
    fn connect_timeout_is_ten_seconds() {
        assert_eq!(CONNECT_TIMEOUT, Duration::from_secs(10));
        assert_eq!(
            format!("connect timed out after {:?}", CONNECT_TIMEOUT),
            "connect timed out after 10s"
        );
    }

    #[tokio::test]
    async fn successful_connect_passes_through() {
        let v = with_connect_timeout(Duration::from_secs(5), async { io::Result::Ok(7) })
            .await
            .unwrap();
        assert_eq!(v, 7);
    }

    #[tokio::test]
    async fn connect_error_is_passed_through_unchanged() {
        let err = with_connect_timeout(Duration::from_secs(5), async {
            io::Result::<()>::Err(io::Error::from(io::ErrorKind::ConnectionRefused))
        })
        .await
        .unwrap_err();
        let io_err = err.downcast_ref::<io::Error>().expect("io error kept");
        assert_eq!(io_err.kind(), io::ErrorKind::ConnectionRefused);
    }
}
