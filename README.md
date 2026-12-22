# UserSend

An Android LocalSend-style file sharing app with a superpower: **the receiver can use the
app or just a browser**.

- **UserSend → UserSend (app-to-app):** both phones run UserSend on the same Wi-Fi / hotspot.
  The Send tab discovers nearby apps over mDNS/NSD, shows their name/model/version, and
  tapping a device sends the selected files directly to its app. The receiver taps
  **Accept** (or Quick Save accepts automatically). Transfers stream with live progress and
  can be cancelled.
- **UserSend → any browser:** the app also runs a tiny web server. The **Receive** tab shows
  the device name, LAN ID (`#9`), animated paper-plane icon and **Receive via link** with the
  link, QR code and a **pairing code**: four 3-digit numbers, one of them highlighted. Any
  phone, tablet or laptop on the network can open that link in a browser, tap the number
  highlighted on the sender's screen (3 wrong picks block that browser until you unblock it
  in Settings), and then download shared files, stream media, upload files back, and see the
  **UserSend hosts on the network** plus recent activity.

Everything happens over the local network. **No internet is used or required.**

---

## What's implemented (v0.4)

| Feature | Status |
|---|---|
| Embedded HTTP server on-device (default port 5511) | ✅ |
| Server starts automatically when the app opens (no start/stop button on home) | ✅ |
| Three-tab UI: **Receive** / **Send** / **Settings** (Material 3, LocalSend-style layout) | ✅ |
| Animated blue paper-plane icon on the Receive tab | ✅ |
| Receive tab: alias, LAN visual IDs (`#9`), Info card (name / IP / port), History | ✅ |
| Receive via link sheet: link, QR, pairing code, connected devices, activity, shared files | ✅ |
| Browser download + inline media streaming (HTTP Range → seeking works) | ✅ |
| Browser → phone multi-file upload (drag & drop too) | ✅ |
| Pairing-code auth — receiver taps the number highlighted on the sender's phone | ✅ |
| Automatic block after 3 wrong picks; unblock in Settings → Receive | ✅ |
| Connected devices list + disconnect + favourite star (phone app link sheet) | ✅ |
| Recent activity feed (pairing, attempts, transfers, disconnects) | ✅ |
| Web panel tabs: Files / Upload / Hosts / Activity (hosts = UserSend devices on LAN) | ✅ |
| QR code + share link + copy link | ✅ |
| Foreground service (transfers keep running in background) | ✅ |
| Quick Save / Quick Save for Favourites / Require PIN (live, no restart) | ✅ |
| Settings: Theme (System/Light/Dark), Color (System/UserSend/OLED), Language, Animations | ✅ |
| Settings: Save media to gallery, Auto Finish, Save to history, Device name, Port (advanced) | ✅ |
| Receive history (file path, size, time, source; share onward / remove / clear) | ✅ |
| Send tab: File / Media / Paste / Text / Folder / App selection tiles + selection card | ✅ |
| Nearby devices: NSD discovery with TXT identity (alias, model, version, fingerprint) | ✅ |
| Direct app-to-app transfer: prepare-upload, Accept/Decline dialog, tokenised raw uploads | ✅ |
| Quick Save / Quick Save for "Favourites" auto-accept app-to-app transfers (live) | ✅ |
| Direct send progress (speed, ETA, per-file states) + cancel, multi-recipient send, favourites & manual address as targets | ✅ |
| Live receive progress card, incoming Accept/Decline prompt, Receive tab badge | ✅ |
| NSD refresh, manual address, favourites, send modes (single/multiple) | ✅ |
| Internet relay (LocalSend-style long-distance transfers) | 🔜 roadmap |

## Project layout

```
usersend/
├── app/
│   ├── build.gradle.kts
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/web/            # the web UI served to browsers
│       │   ├── index.html
│       │   ├── style.css
│       │   └── app.js
│       ├── java/dev/fiozxr/usersend/
│       │   ├── MainActivity.kt     # Compose + Material 3, 3 tabs (Receive/Send/Settings)
│       │   ├── ServerRuntime.kt    # shared server state (StateFlow)
│       │   ├── UsersendApplication.kt # auto-starts ShareService on app foreground
│       │   ├── SettingsStore.kt    # persisted settings, favourites, send mode
│       │   ├── HistoryStore.kt     # persisted receive history
│       │   ├── net/LanIp.kt        # LAN IPv4 detection (all ranked addresses)
│       │   ├── net/LanProtocol.kt  # app-to-app identity, targets, hosts, version helpers
│       │   ├── net/LanPolicy.kt    # Quick Save / favourites auto-accept policy
│       │   ├── net/LanSender.kt    # app-to-app HTTP client with progress/cancel
│       │   ├── nsd/NsdDiscovery.kt # mDNS/NSD advertise + discover (TXT identity)
│       │   ├── notif/Notifs.kt
│       │   ├── qr/QrCode.kt        # zxing QR generation
│       │   ├── server/TransferStore.kt
│       │   ├── server/ServerPolicy.kt # pairing/upload/auto-finish/LAN-auto-accept hooks
│       │   ├── server/PairingAuth.kt # pairing code, sessions, blocks, activity
│       │   ├── server/IncomingTransfers.kt # pending requests, accept/decline, tokens
│       │   ├── server/HttpServer.kt # NanoHTTPD server (web + /api/lan/* app-to-app)
│       │   ├── service/ShareService.kt # foreground service
│       │   ├── util/GallerySaver.kt # MediaStore copy for received media
│       │   ├── util/TreeWalker.kt  # recursive SAF folder picker walk
│       │   └── ui/  # ReceiveTab, SendTab, SettingsTab, LinkSheet, IncomingDialog,
│       │            #   HomeIcon, Components, theme/
│       └── res/     # drawable-nodpi/ic_home_anim_00..16.png (home icon frames)
└── docs/
    ├── ARCHITECTURE.md  # deep dive: endpoints, security, Android quirks
    └── RELAY.md         # design for the future internet-relay feature
```

## Building & running

1. Install **Android Studio** (Rabbit / 2026.2 or newer).
2. **Open** the `usersend` folder (File → Open).
3. Let Gradle sync (it downloads Gradle 9.9.4 + dependencies; first sync takes a while).
4. Run on a device or emulator (min Android 8.0 / API 26).

> No local Gradle install needed — the wrapper is included. If Android Studio complains
> about a missing wrapper jar, run `gradle wrapper` once (or let the IDE fix it).

### Quick test — app to app

1. Install UserSend on **both** phones and join the **same Wi-Fi** hotspot/network.
2. Phone A: go to **Send**, add files (File / Media / Paste / Text / Folder / App), then tap
   the nearby phone that appears under **Nearby devices** (it shows the other app's alias,
   model and version). For a phone that discovery missed, use **manual sending** (`ip:port`)
   or add it as a favourite.
3. Phone B: an **Incoming transfer** dialog appears (sender name, file count/size, names).
   Tap **Accept**. With Quick Save on (the default), or Quick Save for "Favourites" when A
   is a favourite, it is accepted automatically.
4. Files stream straight into Phone B's receive folder with progress on Phone A; success,
   decline, timeout and connection errors are shown in the transfer dialog. Phone B logs
   the transfer in **History**, the **Activity** feed and a notification.

### Quick test — browser receiver

1. Phone A: open UserSend — the server starts automatically. On **Receive via link** you
   see the link and QR code; the **Pairing code** card shows four 3-digit numbers with one
   highlighted on screen.
2. Phone B (any OS, no app needed): join the **same Wi-Fi** and open Phone A's link in a
   browser (scan the QR or type `http://<phone-a-ip>:5511/`). If NSD works, the app-to-app
   receiver also sees Phone A as a **Hosts** entry in its web panel.
3. On Phone B tap the number that is **highlighted on Phone A's screen**. The code changes
   after every attempt; after 3 wrong picks Phone B is blocked and the phone shows the
   blocked browser under **Settings → Receive**, where you can unblock it. Pairing can be
   disabled entirely with Require PIN.
4. Download files, stream video/audio, upload files back, watch the **Hosts** tab (UserSend
   devices on the same network) and the **Activity** feed. Received files appear in History.

> **Important:** the address shown is the sender's *LAN* IP (e.g. `http://192.168.1.5:5511/`),
> not `127.0.0.1` — loopback only works on the sender itself. If discovery does not find the
> other device, use the manual address button on the Send tab (`ip:port`).

## Beta APK

The signed release build (package `dev.fiozxr.usersend`, version `0.4.0`, versionCode 5,
min Android 8.0 / API 26) is at:

```
dist/UserSend-0.4.0.apk
```

Older builds stay in `dist/` (`0.4.0-beta`, `0.3.0-beta`, `0.2.0-beta`, `0.1.0-beta`). Install
with `adb install dist/UserSend-0.4.0.apk`, or copy it to the phone and open it
(allow "install unknown apps" when prompted). It is signed with the beta keystore in
`signing/usersend-beta.jks`; keep that keystore to sign future updates with the same key.

### What was checked before shipping

- **JVM/Robolectric feature tests** (`./gradlew :app:testDebugUnitTest`): real HTTP
  server + sockets for pairing-code flow (challenge, wrong pick → rotated code, stale 409,
  3 wrong picks → 429 blocked with no retry timer, challenge reports block, unblock /
  unblockAll, cookie/header sessions, logout, revoke), session list (phone link sheet and
  API), activity feed, anonymous 403 on every protected route, file list, download headers
  (ASCII + UTF-8 filenames), inline streaming and Range/416, chunked fallback,
  multi-file/unicode/1.5 MB binary uploads, filename sanitization/collisions, malformed
  uploads, keep-alive framing, notifications, `uploadsTick`, busy-port fallback, QR code,
  NSD advertise/discover with public TXT identity and peer metadata, `/api/hosts` listing
  (own host + nearby hosts, own duplicate filtered), `ShareService` auto-start/restart and
  pairing flow, settings persistence/history/Quick Save policy, and UI helpers.
- **New in v0.4 (app-to-app LAN protocol, `LanTransferTest`)**: public `/api/lan/info`,
  `prepare-upload` blocking until Accept/Decline or auto-accept, protocol/id validation,
  `IncomingTransfers` timeout + single-use token + session TTL, tokenised raw uploads
  (wrong token/file/session, size mismatch, collisions, activity, history/gallery hook),
  Quick Save / favourites auto-accept policy, `/api/hosts`, and `LanSender` end-to-end
  streaming text/local/unknown-size files to a real server with progress plus receiver
  decline.
- **Web UI checks**: `node --check` syntax check on `app.js`; the old v0.2/v0.3 Node DOM
  harness is no longer present in this workspace, so the v0.4 web changes (Hosts tab,
  blocked-pairing state, no connected-devices list) were verified by HTTP/asset tests and
  embedded-asset hash checks rather than a browser harness.
- **Signed release APK inspection**: `apksigner verify`, `aapt2 dump badging`, asset and
  dex inspection. Not verified on a physical device/emulator (none available here) — real
  Wi-Fi/hotspot NSD discovery, two-phone transfers, OEM mDNS quirks and the dialogs need a
  hands-on test.

## Security notes

- The link alone is **not** enough: a browser must pair by picking the number highlighted on
  the sender's phone (Require PIN is on by default). There is no token in the link, QR code,
  or NSD advertisement.
- Settings → Receive → **Require PIN** can be turned off (with a confirmation warning):
  anyone on the same network then gets an anonymous open session that is not stored in the
  devices list.
- **Quick Save** (on by default) auto-accepts app-to-app transfers and accepts browser
  uploads from any paired browser. When it is off, browser uploads get `403 {paused:true}`
  unless the device is a favourite and **Quick Save for "Favourites"** is on; app-to-app
  transfers always prompt Accept/Decline unless the sender's `ip:port` is a favourite and
  **Quick Save for "Favourites"** is on. All settings apply live.
- The four 3-digit numbers rotate after every attempt and after every successful pairing.
  **3 wrong picks** from one IP block that browser automatically (permanent until you
  unblock it in **Settings → Receive → Blocked devices**; no lockout timer).
- App-to-app LAN endpoints (`/api/lan/*`) do not use browser pairing: the receiver's
  Accept/Decline (or Quick Save policy) authorises the transfer, then each announced file
  gets a single-use random token bound to the upload session (10-minute TTL). NSD TXT
  records carry only public identity (alias, model, app version, random device fingerprint,
  protocol version) — never pairing codes or session tokens.
- Pairing creates an in-memory session (HttpOnly `usersend_session` cookie +
  `X-UserSend-Session` header for clients). Stopping sharing ends every session and resets
  the code. Anyone who is already paired can access shared files while sharing is active —
  disconnect unwanted devices from the phone's link sheet.
- Traffic is local, plain HTTP (cleartext). It never leaves your Wi-Fi/hotspot.
- Uploads land in the app's external files dir (`Android/data/dev.fiozxr.usersend/files/uploads`).
  If **Save media to gallery** is on, images/videos are additionally copied to
  `Pictures/UserSend` / `Movies/UserSend` via MediaStore.
- Settings, favourites, receive history and the device alias are stored locally in
  SharedPreferences (`usersend_settings`, `usersend_history`); nothing is sent anywhere.

## Roadmap

- Internet relay for long-distance transfers (see `docs/RELAY.md`).
- Receiving *from* the app via a shared link (open link → prompt to download into storage).
- Transfer queue/history on the Send tab, per-file expiry, bandwidth limiting, and
  translating the UI (Language is stored; only English strings exist today).

## Bugs & contributions

Found a bug or have an idea? **Open an issue anytime:**
[github.com/fiozxr/usersend/issues](https://github.com/fiozxr/usersend/issues/new)
— please include what happened, the app version (Settings → About), your Android
version and phone model, and whether both devices were on the same Wi-Fi.

**Pull requests are welcome too** — see [CONTRIBUTING.md](CONTRIBUTING.md) for how to
build, test and what to include. The signed APK for the latest stable release is on the
[Releases](https://github.com/fiozxr/usersend/releases) page.
