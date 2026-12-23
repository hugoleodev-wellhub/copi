# Copi Android client

Android client for [copi](../README.md) clipboard sync. This directory currently holds the Gradle
skeleton, the wire-protocol codec, the connection/reconnect logic and the app that receives the PC's
clipboard on the phone (foreground service and a small settings screen); the Quick Settings tile and the
share target (phone to PC) land in a follow-up PR.

## Modules

| Module | What it is |
| --- | --- |
| `:protocol` | Pure Kotlin/JVM library (no Android dependencies): `ClipboardMessage`, `ClipboardContent`, and `ClipboardCodec` (framing + JSON). Tested with plain JUnit. |
| `:sync` | Pure Kotlin/JVM library (plain threads, no coroutines, no Android dependencies, depends on `:protocol`): `SyncSession`, a self-reconnecting connection to the server, plus `Backoff`, `ClientId`, `Endpoint` (parsing the address the user types), `ClipWrite` (what a received message becomes on the clipboard) and `LatestWins` (latest-value-wins hand-off to the main thread). Tested against a fake server on loopback sockets. |
| `:app` | Android application (`com.copi.android`, minSdk 29, compileSdk/targetSdk 36): `SyncService` (foreground service), `MainActivity` (settings and status). Plain Android framework views, no AndroidX or other third-party dependencies; depends on `:sync`. |

## Build and test

Needs a JDK 17+ (Android Studio's bundled JBR works) and the Android SDK:

```sh
cd android
echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties   # gitignored
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" \
ANDROID_HOME=~/Library/Android/sdk \
./gradlew :protocol:test :sync:test assembleDebug
```

`./gradlew :protocol:test :sync:test` needs no Android SDK. `./gradlew lint` runs Android lint.

## Install and use

Install the debug build on a phone (USB debugging on, or an emulator) with `./gradlew installDebug`, or open
the `android/` directory in Android Studio and run the `app` configuration.

1. Run the copi server on your PC, bound to its Tailscale address so that only your tailnet can reach it:

   ```sh
   copi server --addr "$(tailscale ip -4):9527"     # add --relay-only on a headless machine
   ```

   `tailscale ip -4` prints the PC's own Tailscale IPv4 address (`100.x.y.z`). **Do not use the default
   `--addr`**: `copi server` listens on `0.0.0.0:9527`, i.e. on every network interface, and the protocol has
   no authentication, so anyone on the same Wi-Fi/LAN could read everything you copy and put clips on every
   connected client's clipboard. The trade-off of binding to the Tailscale address: the server fails to start
   if Tailscale is not up yet (when it runs as a LaunchAgent or service at login, make it retry or start it
   after Tailscale). On the phone use that same IP, or the PC's MagicDNS name, as the server address.

   Once the server is bound to the Tailscale address, **every client must reach it through that address**,
   including the PC's own `copi client`: `127.0.0.1` and the LAN address no longer work. Update any existing
   client command (for example a LaunchAgent or service that runs `copi client --server ...`) to
   `--server <tailscale-ip>:9527`.
2. Open the app, enter `host` or `host:port` in the server field (port 9527 if you leave it out, IPv6 as
   `[addr]:port`) and tap **Start**. On Android 13+ the app asks to show notifications; if you say no, sync
   still runs but its notification (status and Stop button) is hidden, and the app says so.
3. While the service runs, a "copi" notification shows the state (Connecting, Connected to ..., Reconnecting
   in N s: reason). Text and HTML copied on the PC land on the phone's clipboard.
4. To stop, tap **Stop** in the app or in the notification. The address is remembered on the device.

What works now: PC to phone, text and HTML (the HTML keeps its markup, with a plain-text fallback for apps that
only paste text). Images are ignored (the screen counts them: "images not supported yet"). Phone to PC is not
built yet; it comes with the Quick Settings tile and the share target in the next PR.

Things to know:

- **Not encrypted.** The protocol is plain TCP with no authentication, like the rest of copi. Use it only over
  Tailscale or another private network, and never expose the server port to the internet.
- **Clipboard limits.** Android 10+ lets apps write the clipboard from the background but not read it (see
  below), which is why this direction needs no special permission. The size of a clip you can write is not
  documented and depends on the device: the system passes it through an IPC call (Binder) with a limited
  buffer, so a large text (around a megabyte, sometimes less) can be refused. The app then keeps running and
  the status line says "N clips couldn't be copied (too large?)"; the count resets when sync stops. Clips are
  also coalesced: if several arrive while the phone is busy, only the newest is written. Frames close to the
  protocol's 10 MB maximum can also exceed a small device's memory; the connection is then dropped
  ("frame too large for this device") and re-opened.
- **It keeps reconnecting.** The service never gives up while it runs: a dead server, a lost network or a
  half-open connection is retried with a growing delay (1 s up to 60 s), and a change of network triggers an
  immediate retry.
- **Battery / Doze.** The app does not ask for a battery-optimisation exemption, and deep Doze and long
  screen-off periods have not been tested. Expect clips to sometimes arrive late while the screen is off, and
  some vendors' battery savers kill foreground services outright; if the connection keeps dying, exempt Copi in
  the system's battery settings. There are no heartbeats: a connection that sits idle behind a NAT other than
  Tailscale's can go stale without either side noticing, and the app relies on network-change events to
  reconnect, so after a long idle period the first clips may be lost until it does.
- **If Android kills the service** (low memory, a vendor battery saver, a force stop) it is not restarted by
  itself: Android 12+ forbids starting a foreground service from the background, so the service is
  deliberately not sticky. Open the app and tap Start again.
- **No hooks for other apps.** The service is not exported and the address is read only from the app's own
  settings, so no other app can point the clipboard sync at its own server.

## Wire protocol

Same as the Rust server (`src/modules/sync.rs`): TCP, each frame is a 4-byte big-endian length
(1 to 10,000,000) followed by a JSON body in serde's externally-tagged enum encoding:

```json
{"content":{"Text":"hi"},"timestamp":1766400000,"client_id":"android-1"}
```

`content` is `{"Text":"..."}`, `{"Image":{"data":"<base64 png>","width":N,"height":N}}` or
`{"Html":{"html":"...","text":"..."}}` (`text` may be missing). `client_id` may be missing or `null`.
Unknown fields are ignored (skipped without being parsed into memory). The codec is checked against
frames generated by the real Rust types (`protocol/src/test/resources/golden/`).

## The `:sync` module

`SyncSession(SyncConfig(host, port, clientId), listener).start()` keeps one TCP connection to the copi
server alive on its own worker thread and reports through a `SyncListener` (`onMessage`, `onState`).

- **Echo suppression**: the server broadcasts every message to all clients, the sender included. Messages
  whose `client_id` equals ours are dropped, like the Rust client does; messages without one are delivered.
  `ClientId.generate()` makes `android-<16 hex digits>`, purely random (no device identifiers).
- **Connecting**: host resolved on every attempt (Tailscale IP or MagicDNS name, a failed lookup is never
  cached), 10 s connect timeout, `TCP_NODELAY` and keep-alive on.
- **Timeouts**: waiting for a frame has no timeout (an idle server sends nothing, there are no
  heartbeats). Once the first byte of a frame arrives, the whole frame must arrive within 30 s plus 1 s per
  64,000 bytes it announces (`SyncConfig.frameTimeoutMs` and `frameBytesPerSecond`; a 10 MB frame gets about
  186 s, so big images survive a slow link), otherwise the connection is dropped, so a stalled peer cannot
  pin a buffer of up to 10 MB. The deadline is for the whole frame, so a slow trickle cannot stretch it.
- **Memory**: a frame the heap cannot hold (`OutOfMemoryError` while reading or decoding it) drops the
  connection with the reason `frame too large for this device`, and the session reconnects. No other `Error`
  is caught.
- **Reconnecting**: never gives up until `stop()`. Delay 1 s, doubling up to 60 s, shortened by up to
  20% of random jitter. It restarts at 1 s after a connection that lasted 10 s or more, after any frame
  received, and after `nudge()`. EOF, I/O errors and decode errors (`ProtocolException`: the stream may be
  out of sync, so no resync is attempted) all end the connection and lead to a reconnect.
- **`nudge()`**: to be called on "network available" and "network lost" (`SyncService` does). It aborts the current attempt
  or connection and reconnects immediately; this is how a half-open connection on a dead network is
  noticed.
- **`send(message)`**: phone to PC direction, thread-safe, one frame at a time. Returns `Sent`,
  `NotConnected` (nothing is queued) or `Failed`. It has no write timeout, so call it off the UI thread.
- **`stop()`**: idempotent, closes the socket, then waits up to 2 s for the worker thread (a DNS lookup
  cannot be interrupted, so it may still be finishing; the thread is a daemon and exits when it returns),
  delivers `Stopped` exactly once and nothing after it. Call it off the main thread, as the app does.
- **`LatestWins`**: a small thread-safe hand-off that keeps only the newest value and schedules at most one
  drain at a time, used by the app so a burst of clips never queues up on the main thread.
- **Privacy**: clipboard content only reaches `onMessage`. States, results and logs carry exception
  types and fixed text only.

## Android clipboard limits

Since Android 10 (API 29, hence `minSdk` 29) apps in the background cannot read the clipboard, so
phone to PC sync cannot watch it; it will use a Quick Settings tile and a share target that the user
triggers explicitly (planned PR). Writing the clipboard is allowed without focus, so PC to phone sync
needs no special permission; the foreground service only keeps the socket alive.

## The app

- **Foreground service type `specialUse`.** Sync holds one connection open for as long as the user wants,
  possibly days. `dataSync` would be the usual choice, but Android 15 limits it to about 6 hours per 24 and
  then requires the service to stop. `specialUse` has no such timeout; its justification is declared in the
  manifest (`PROPERTY_SPECIAL_USE_FGS_SUBTYPE`), and Google Play would review it, which is irrelevant for a
  sideloaded app. If the app is ever published on Play, revisit this.
- **Permissions**: `INTERNET`, `ACCESS_NETWORK_STATE` (network-change callbacks), `FOREGROUND_SERVICE`,
  `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS` (Android 13+, runtime).
- **Process-wide seam**: `SyncHub` holds the running `SyncSession`; the tile and share target of the next PR
  call `SyncHub.send(message)` (returns `NotConnected` when the service is off; blocking, so off the main
  thread).
- Clipboard content is never logged; debug logs carry only the kind and length of what was written.
