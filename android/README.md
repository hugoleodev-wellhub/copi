# Copi Android client

Android client for [copi](../README.md) clipboard sync. This directory holds the Gradle skeleton, the
wire-protocol codec, the connection/reconnect logic and the app: a foreground service that puts the PC's
clipboard on the phone, a small settings screen, and a Quick Settings tile and a share target that send text
from the phone to the PC.

## Modules

| Module | What it is |
| --- | --- |
| `:protocol` | Pure Kotlin/JVM library (no Android dependencies): `ClipboardMessage`, `ClipboardContent`, and `ClipboardCodec` (framing + JSON). Tested with plain JUnit. |
| `:sync` | Pure Kotlin/JVM library (plain threads, no coroutines, no Android dependencies, depends on `:protocol`): `SyncSession`, a self-reconnecting connection to the server, plus `Backoff`, `ClientId`, `Endpoint` (parsing the address the user types), `ClipWrite` (what a received message becomes on the clipboard) and `LatestWins` (latest-value-wins hand-off to the main thread). Tested against a fake server on loopback sockets. |
| `:app` | Android application (`com.copi.android`, minSdk 29, compileSdk/targetSdk 36): `SyncService` (foreground service), `MainActivity` (settings and status), `SendTileService` and `SendClipboardActivity` (Quick Settings tile), `ShareActivity` (share target). Plain Android framework views, no AndroidX or other third-party dependencies; depends on `:sync`. |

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

### Sending from the phone to the PC

What works now: text both ways. PC to phone also carries HTML (the HTML keeps its markup, with a plain-text
fallback for apps that only paste text). Phone to PC is **text only**, and images are ignored in both
directions (the screen counts the ones received: "images not supported yet"). Both ways need the sync service
to be running and connected: start it from the app first.

- **Quick Settings tile "Send clipboard".** Swipe down twice to open the Quick Settings panel, tap the pencil
  (edit), and drag **Send clipboard** into the active tiles. Copy some text anywhere, open the panel and tap
  the tile: the panel closes and a "Sent to PC (N characters)" toast confirms (or says what went wrong: "Not
  connected — start copi sync first", "Clipboard is empty", "Clipboard has no text to send", "Clipboard is
  marked sensitive — use Share to send it", "Too large to send", "Couldn't send"). The tile is lit while the sync session is connected and dim otherwise (the subtitle says
  "Connected" or "Not connected"). It does not start the sync service (Android 12+ does not let a
  foreground service start from the background); when not connected, a tap just says so and does not read
  the clipboard at all. Only the clip's own text is sent: a clip that is a file or other URI (say, a text file
  copied in a file manager) is refused as "no text to send", never read.
- **Sensitive clips are refused by the tile.** Password managers mark what they copy as sensitive (the
  `android.content.extra.IS_SENSITIVE` extra, Android 13+). The tile has no confirmation step, so it refuses
  such a clip with "Clipboard is marked sensitive — use Share to send it". Share is not affected: it always
  asks first. Managers that do not set the flag, and Android versions before 13, are not covered.
- **Share target "copi (send to PC)".** In any app, **Share**, then pick **copi (send to PC)**. A small dialog
  shows the first 1000 characters of the text and a summary of the whole text (number of characters and lines,
  how many invisible characters, how much is not shown); **Send** transmits it, **Cancel** (or Back, or
  a tap outside) sends nothing. Only plain text is accepted.
- **Why sharing needs one confirmation tap, on purpose.** A share target has to be visible to other apps, so
  any app on the phone can open it with text of its own. If it sent without asking, a malicious app could
  silently put text on your PC's clipboard, where the next paste would run or send it (paste-jacking). The
  confirmation, with a preview of what would be sent, is what stops that; it costs one extra tap per share.
  The preview **makes invisible and multi-line content visible**: line breaks show as `⏎` (and are
  counted), tabs as `→`, non-ASCII spaces as `·`, and every invisible or format character (zero-width
  characters, text-direction overrides, the "tag" block used to hide ASCII, variation selectors, blank
  fillers, control characters, private-use and unassigned code points, lone surrogates) as `▯`, each counted
  in the summary, including those beyond the 1000 characters shown, so a hidden command on a later line is
  flagged by the line count and "N more characters not shown". Zero-width joiners and emoji-presentation
  selectors inside a normal emoji sequence are left alone (a joiner directly between two emoji, a selector
  directly after one); anywhere else they are marked. **Accepted residual risk:** lookalike letters from
  other scripts (Cyrillic "а" for Latin "a") are ordinary visible characters and are not detected, and a text
  can contain a literal `▯` or `⏎` of its own, so trust the counts in the summary over the markers. The
  preview is a safeguard against hidden content, not a guarantee that text reads the way it was meant.
- **The tile is less protected than Share.** It sends whatever is on the clipboard
  at the moment of the tap, with no confirmation and no preview; the confirmation exists only for Share. The
  tile itself is not reachable by other apps, but any app can write the clipboard from the background on
  Android 10+ (see below), so a malicious app can plant text right before you tap. That risk is accepted for
  an explicit tap; the "Sent to PC (N characters)" toast is there so a length you did not expect gets noticed.
  Use Share when the text matters.
- **Limit.** A message can be at most 10,000,000 bytes on the wire (the protocol limit); a text whose
  character count alone is over that is refused up front with "Too large to send", without being copied. A
  share also passes through an Android IPC call with a smaller buffer (around 1 MB), so very long text may
  never reach the share dialog. The clipboard the tile reads travels over the same kind of IPC, so it has a
  similar limit; neither was tried beyond the sizes listed under "What was verified". A text whose character
  count is under the limit but whose UTF-8 form is over it (for example 4 million euro signs) is also
  reported as "Too large to send".
- **A message sent from the phone does not come back to it.** The server broadcasts every message to all
  clients, the sender included, and the app drops those carrying its own client id (the tile and the share
  target use the same id as the running service).

Things to know:

- **Not encrypted.** The protocol is plain TCP with no authentication, like the rest of copi. Use it only over
  Tailscale or another private network, and never expose the server port to the internet.
- **Clipboard limits.** Android 10+ lets apps write the clipboard from the background but not read it (see
  below), which is why PC to phone needs no special permission. The size of a clip you can write is not
  documented and depends on the device: the system passes it through an IPC call (Binder) with a limited
  buffer, so a large text (around a megabyte, sometimes less) can be refused. The app then keeps running and
  the status line says "N clips couldn't be copied (too large?)"; the count resets when sync stops. Clips are
  also coalesced: if several arrive while the phone is busy, only the newest is written. Frames close to the
  protocol's 10 MB maximum can also exceed a small device's memory; the connection is then dropped
  ("frame too large for this device") and re-opened.
- **It keeps reconnecting.** The service never gives up while it runs: a dead server, a lost network or a
  half-open connection is retried with a growing delay (1 s up to 60 s). Some events skip the wait and
  reconnect at once (see "The `:sync` module" below): the default network becoming available or being lost
  (Wi-Fi to cellular, coming back online), a VPN (such as Tailscale) coming up or going down, and tapping Start
  while the phone is offline (the first network that appears counts).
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
  settings, so no other app can point the clipboard sync at its own server. The only components other apps can
  reach are the share dialog (which always asks first), the system-only Quick Settings binding and the launcher
  activity; the activity the tile opens is not exported.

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
  cached), 10 s connect timeout per address, `TCP_NODELAY` and keep-alive on.
- **Several addresses**: a name can resolve to more than one address (`InetAddress.getAllByName`), say IPv6
  first while the server only listens on IPv4 (the default bind of `copi server`). Each cycle tries the
  addresses in the resolver's order, at most 4, until one connects, and `Connected` shows the one that did.
  The cycle has a budget of twice the connect timeout (20 s), counted from the first attempt: each attempt
  gets the connect timeout or what is left of the budget, whichever is smaller, and no attempt starts once it
  is spent. A refused address costs almost nothing, one that never answers costs up to 10 s, and dead addresses
  can never stall a cycle for more than 20 s. When none connects, the reason is the last failure's and the
  backoff applies; the next cycle resolves again.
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
- **`nudge()`**: aborts the current attempt or connection (also the rest of a multi-address sequence) and
  reconnects immediately with a fresh backoff; this is how a half-open connection on a dead network is
  noticed. `SyncService` calls it for these events, decided by `NetworkEventGate` (pure logic, unit-tested):

  | Event | Nudges? |
  | --- | --- |
  | default network available, none existed when sync started (started offline) | yes, the first one |
  | default network available, one existed when sync started | the first is the platform's replay of the current network and is ignored; later ones (Wi-Fi to cellular, back online) nudge |
  | default network lost | yes |
  | VPN available / lost (a second callback for the VPN transport) | yes; the replay of a VPN that was already up when sync started is ignored, a VPN that comes up later nudges |
  | the same kind again within 1 s of its last nudge | no (debounce per kind; kinds are independent, so a burst of 50 events costs at most one nudge per kind per second) |

  The default-network callback can already see a VPN that becomes the default network; the VPN callback
  covers one that does not, which matters because the server address is usually a Tailscale one. Both use
  `ACCESS_NETWORK_STATE`, already declared: no new permission. The Android reference does not say whether an
  already-present network is replayed as `onAvailable` on registration; the app records what existed at
  registration and ignores only that one event. If the guess is wrong, that event is a genuine one (see
  "Not verified" below).
- **`send(message)`**: phone to PC direction, thread-safe, one frame at a time. Returns `Sent`,
  `NotConnected` (nothing is queued), `TooLarge` (the encoded message exceeds the frame limit; the connection
  is untouched) or `Failed` (another framing problem, or the write failed and the connection is dropped). It
  has no write timeout, so call it off the UI thread. A message whose strings alone are longer than the frame
  limit is rejected by the codec before any copy is made (`MessageTooLargeException`, so `TooLarge`), so a
  huge text cannot run the process out of memory.
- **`SendPolicy`, `ClipTextDecision`, `OutgoingMessage` and `Preview`**: the pure decisions behind the tile
  and share target: is this text sendable and what does a `SendResult` mean for the user; what the tile does
  with the clipboard's first item (raw text only, never a URI, refuse sensitive clips); the text message the
  phone sends (the session's own client id and a seconds timestamp, which echo suppression depends on); and
  the `PreviewResult` the share dialog shows (code-point based excerpt with markers and counts).
- **`stop()`**: idempotent, closes the socket, then waits up to 2 s for the worker thread (a DNS lookup
  cannot be interrupted, so it may still be finishing; the thread is a daemon and exits when it returns),
  delivers `Stopped` exactly once and nothing after it. Call it off the main thread, as the app does.
- **`LatestWins`**: a small thread-safe hand-off that keeps only the newest value and schedules at most one
  drain at a time, used by the app so a burst of clips never queues up on the main thread.
- **Privacy**: clipboard content only reaches `onMessage`. States, results and logs carry exception
  types and fixed text only.

## Android clipboard limits

Since Android 10 (API 29, hence `minSdk` 29) apps in the background cannot read the clipboard, only the app
in focus (or the default keyboard) can. So phone to PC sync cannot watch the clipboard: the user triggers it
explicitly, with the Quick Settings tile or the share target. A tile cannot read the clipboard itself either,
so tapping it opens a transparent, non-exported activity (`SendClipboardActivity`) that reads the clipboard
once its window has focus (only when sync is connected), sends it, shows the toast and closes at once (no animation, not in Recents). Writing
the clipboard is allowed without focus, so PC to phone sync needs no special permission; the foreground service
only keeps the socket alive.

## The app

- **Foreground service type `specialUse`.** Sync holds one connection open for as long as the user wants,
  possibly days. `dataSync` would be the usual choice, but Android 15 limits it to about 6 hours per 24 and
  then requires the service to stop. `specialUse` has no such timeout; its justification is declared in the
  manifest (`PROPERTY_SPECIAL_USE_FGS_SUBTYPE`), and Google Play would review it, which is irrelevant for a
  sideloaded app. If the app is ever published on Play, revisit this.
- **Permissions**: `INTERNET`, `ACCESS_NETWORK_STATE` (the default-network and VPN callbacks), `FOREGROUND_SERVICE`,
  `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS` (Android 13+, runtime).
- **Process-wide seam**: `SyncHub` holds the running `SyncSession` together with its client id; the tile and
  the share target call `SyncHub.sendText(text)` (returns `NotConnected` when the service is off), which
  builds the message with `OutgoingMessage.text`. It blocks
  on the socket, so `ClipSender` runs it on a short-lived worker thread and reports the outcome as a toast.
  Anything that goes wrong while sending, including running out of memory for a very large text, ends as
  "Couldn't send" rather than a crash.
- **Tile to activity**: `SendTileService` opens `SendClipboardActivity` with `startActivityAndCollapse(PendingIntent)`
  on Android 14+ and `startActivityAndCollapse(Intent)` on Android 10 to 13, asking to unlock first when the
  device is locked.
- Clipboard content is never logged, shown in a toast or kept; debug logs carry only the kind and length of what
  was read, written or sent.
- **What was verified, and what was not.** The first version of both entry points was exercised end to end on
  one Android 17 (API 37) emulator against a relay-only copi server: the tile (clipboard text arrives on the
  PC, the tile follows the connection, "Not connected" and "Clipboard is empty" are reported), the share
  dialog (Cancel sends nothing, Send does, via the system share chooser too), text of about 700,000 characters
  through the tile, 95,000 characters through the share, reconnecting after the server restarts, Stop from the
  notification, and that the tile's activity cannot be started from outside. The later changes (code-point
  preview with markers and summary, the tile not reading the clipboard while disconnected, the character
  count in the toast) were re-checked the same way on a throwaway emulator.

  The reconnect triggers were exercised on a throwaway Android 17 (API 37) emulator against a relay-only server:
  starting sync while offline and then restoring the network reconnects within a fraction of a second of the
  network coming back (the version before this change waited out the backoff, 5 to 9 s in the same runs); a
  network blip while connected reconnects at once and clips flow again; and a real VPN (a minimal throwaway
  `VpnService` app, not Tailscale) coming up and going down was reported by the VPN callback and reconnected.

  **Not verified (reconnect triggers):** a real Tailscale client, or any VPN other than that test app; whether
  a given vendor's ROM delivers the callbacks the same way; Android versions below 17 (in particular whether the
  platform replays an existing network to a new callback the same way); a host name that really resolves to an IPv6 and an
  IPv4 address on a device (the multi-address fallback is covered by JVM tests, one of them with real
  `::1`/`127.0.0.1` loopback sockets, and could not be exercised on the emulator: its host is IPv4 only).

  The replay handling rests on a behaviour observed on API 37 (a newly registered callback is immediately
  given the current network), which Android's documentation does not state. It is a guess about the platform,
  and a wrong guess costs a real event: if no replay arrives, the first genuine event is the one ignored (one
  missed nudge; the backoff still applies). Two cases that were not tried: a VPN that does
  not apply to this app (work-profile or per-app VPN) may be counted as present at registration while no replay
  of it arrives, so the first real VPN-up event is ignored as if it were the replay; and a captive-portal or
  no-internet network as the default network at start counts as "a network existed" (the app does not check
  that it has working internet), so its replay is ignored and the move to a working network is the next event (which does nudge).

  **Not verified:** Android versions below 17 (the API 29 to 33 `Intent` overload of
  `startActivityAndCollapse` is untested); real devices; vendor-modified Quick Settings; the first clipboard
  read on OEM devices (some may ask for or restrict clipboard access); a clipboard or share of several
  megabytes (Android's own limit on IPC size stops those before they reach the app; the 10 MB protocol limit
  is covered by unit tests only); the lock-screen path of the tile; tapjack protection with a real overlay
  (`filterTouchesWhenObscured` on the dialog buttons is set but was never tried against an overlaying app);
  screen rotation while the share dialog is open; the sensitive flag (no way to set it from `adb`; the
  decision is covered by `:sync` unit tests, the extra's key was checked against the SDK's `android.jar`);
  URI-backed clips (likewise only in `:sync` unit tests of the pure decision, never with a real file
  manager).
