# Architecture

## Overview

```
┌─────────────── sender phone (UserSend app) ───────────────┐
│  UsersendApplication: starts ShareService on foreground   │
│  ShareService (foreground)                                │
│  └─ UserSendServer (NanoHTTPD) port 5511 (fallback any)   │
│       ├─ GET /  → web app shell + assets (public)         │
│       ├─ /api/auth/* → pairing code + session (public)    │
│       ├─ GET /api/files, /api/sessions, /api/hosts, ...   │
│       ├─ GET /f/{id}, /stream/{id} (paired, Range)        │
│       ├─ POST /api/upload (paired/policy, multipart)      │
│       └─ /api/lan/* → app-to-app (info/prepare/upload/…)  │
│  ServerPolicy: Require PIN, Quick Save, Auto Finish,      │
│                autoAcceptLan hooks                         │
│  PairingAuth: code, sessions, blocks, activity feed       │
│  IncomingTransfers: pending requests, accept/decline,     │
│                     upload sessions + single-use tokens   │
│  TransferStore: shared URIs/text/local files + uploads    │
│  SettingsStore + HistoryStore (SharedPreferences)         │
│  NsdDiscovery: advertise (with TXT identity) + discover   │
└───────────────────────────────────────────────────────────┘
        │                                      ▲
        │ Wi-Fi / hotspot (192.168.x.x)        │ same network
        ▼                                      │
┌──── receiver: another UserSend app ────┐  ┌─ receiver: any browser ────────────┐
│ NsdDiscovery finds sender → LanSender  │  │ Opens http://<sender-ip>:<port>/   │
│ POST /api/lan/prepare-upload → prompt  │  │ Taps highlighted number → cookie   │
│ Accept/Decline or Quick Save → tokens  │  │ Tabs: Files / Upload / Hosts /     │
│ POST /api/lan/upload raw per-file body │  │       Activity (Hosts = UserSend   │
│ progress + cancel + result dialog      │  │       devices on the network)      │
└────────────────────────────────────────┘  └────────────────────────────────────┘
```

- The server binds to `0.0.0.0` so any device on the LAN can reach it.
- `127.0.0.1:5511` in the original idea is *loopback*; the app detects and displays the
  actual LAN addresses (`LanIp.findAll()`, Wi-Fi/hotspot ranked first), and the QR/link
  encodes the reachable URL.
- **Auto-start:** `UsersendApplication` registers `ActivityLifecycleCallbacks`; when
  `MainActivity` comes to the foreground and `ServerRuntime.state.value.running` is false,
  it calls `ShareService.start(context)` using the port from `SettingsStore`. The Receive
  tab has no start/stop control; Settings → Network → Server still offers restart/stop
  (and start if offline).
- **App UI (Compose M3):** bottom navigation with **Receive** (`ReceiveTab`: animated
  paper-plane icon, alias, `#` visual LAN IDs, Info card, History, "Receive via link" ->
  `LinkSheet`), **Send** (`SendTab`: File/Media/Paste/Text/Folder/App tiles, selection card,
  NSD nearby devices with alias/model/version, direct app-to-app send with progress dialog,
  manual address, favourites, single/multiple send modes — tapping a peer with files
  selected sends directly, with no selection it opens the browser-panel dialog), and
  **Settings** (`SettingsTab`: General/Receive/Network/Other sections, blocked-browser
  unblock rows, advanced checkbox). `App()` also observes
  `UsersendApplication.incoming.pendingRequests` and shows the global
  `IncomingTransferDialog` Accept/Decline prompt. Theme follows `ThemeMode`
  (System/Light/Dark) and `ColorMode` (System/OLED/UserSend).

## HTTP API

Public (no session needed):

| Method | Path | Purpose |
|---|---|---|
| GET | `/`, `/index.html` | Web app shell (contains no user data) |
| GET | `/style.css`, `/app.js` | Static assets |
| GET | `/api/auth/challenge` | `{challengeId, options:[4 × "NNN"], device, blocked}` — the answer is never sent; `blocked` reflects the calling IP (open access when Require PIN is off) |
| GET | `/api/auth/status` | `{paired, device, you?, sessionCount?}` for the calling browser |
| POST | `/api/auth/pair` | `{challengeId, choice}` → session token + HttpOnly cookie, or 401 (wrong, `attemptsLeft`) / 409 stale / 429 blocked (`blocked:true`) / 400 |
| POST | `/api/auth/logout` | Ends this browser's session and clears the cookie |
| GET | `/api/lan/info` | Public app-to-app identity `{alias, deviceModel, version, fingerprint, protocol, port}` |
| POST | `/api/lan/prepare-upload` | App-to-app transfer request `{info, files:[{id,fileName,size,mime}]}`; blocks up to 120 s for Accept/Decline unless auto-accepted; returns `{sessionId, tokens:{fileId:token}}` or 403 `{declined:true}` / 408 `{timeout:true}` / 400 |
| POST | `/api/lan/upload` | Raw binary upload with `X-UserSend-Transfer`, `X-UserSend-File`, `X-UserSend-Token`, `Content-Length` = announced size |
| POST | `/api/lan/cancel` | `X-UserSend-Transfer: <sessionId>` cancels remaining upload tokens (best effort) |

Paired (session via `usersend_session` cookie or `X-UserSend-Session` header; otherwise
`403` JSON with `pairing: true`). When **Require PIN** is off, unpaired requests get an
in-memory open session (`you.id == "open"`, not stored in `/api/sessions`):

| Method | Path | Purpose |
|---|---|---|
| GET | `/api/me` | `{device, serverTime, you, sessionCount}` — `you.favourite` reflects the star |
| GET | `/api/sessions` | `{items:[{id,label,ip,connectedAt,lastSeenAt,requests,current,favourite}]}` |
| DELETE | `/api/sessions/{id}` | Disconnect any device (own id also clears the cookie) |
| GET | `/api/activity` | `{items:[{id,at,kind,text}]}` newest first (max 50) |
| GET | `/api/hosts` | `{items:[{alias,host,port,deviceModel,version,current}]}` — this host plus nearby UserSend hosts discovered over NSD (own duplicate filtered). The web panel's **Hosts** tab uses this; connected browser sessions are no longer displayed there |
| GET | `/api/files` | `{items:[{id,name,size,mime}], device}` |
| GET | `/f/{id}` | Download, `Content-Disposition: attachment` |
| GET | `/stream/{id}` | Inline media stream, `Content-Disposition: inline` |
| POST | `/api/upload` | Multipart/form-data; saves to uploads dir. If Quick Save blocks the device → `403 {error, paused:true}` after draining the body |
| DELETE | `/f/{id}` | Remove a shared file |

JSON responses carry `Cache-Control: no-store`. `401` also carries a `WWW-Authenticate`
header (RFC 9110) and the freshly rotated challenge. `429` means the client IP is blocked
after 3 wrong picks (`blocked:true`, no `Retry-After` — it stays blocked until unblocked in
Settings).

### App-to-app LAN protocol

- **Discovery:** `NsdDiscovery` advertises `_usersend._tcp` with TXT attributes `alias`,
  `deviceModel`, `version`, `fingerprint` (stable random 16-hex id persisted in
  `SettingsStore.deviceId`) and `protocol=1` (`LAN_PROTOCOL`). Resolved peers expose the
  same fields; service name is `<alias>-UserSend`. Own service name and own fingerprint are
  skipped. Older/no-TXT peers resolve with `protocol=0` and the service-name alias; they
  still appear in the Send tab and fall back to the browser panel if direct send fails.
- **Prepare:** sender `LanSender` POSTs JSON with its `LanPeerInfo` + file list (file ids
  `[A-Za-z0-9_-]{1,64}`, max 500 files, 2 MB JSON, `protocol` must equal 1). The receiver
  cleans filenames immediately, builds an `IncomingRequest` and either accepts immediately
  (`ServerPolicy.autoAcceptLan` — Quick Save accepts any sender; Quick Save for Favourites
  accepts senders whose `http://ip:port/` is in Settings favourites) or registers it in
  `IncomingTransfers.requestApproval`, which publishes it through `pendingRequests`
  (`StateFlow`) and blocks the HTTP worker up to 120 s. `App()` shows the Accept/Decline
  dialog (the Receive nav item carries a pending badge); a notification is posted when the
  app is not in the foreground. Accept creates an upload session (10-minute TTL) and one
  single-use random token per file. Each session is also tracked as a `ReceiveProgress`
  entry (`activeReceives` StateFlow): the HTTP upload loop reports streamed bytes every
  ~256 KiB, saved files increment `filesDone`, and the entry becomes `done` (or `failed`
  on error/cancel) so the Receive tab can show a live progress card with dismiss.
- **Upload:** each file is POSTed as a raw body with exact `Content-Length` and its token
  headers. The server validates the token (constant-time compare, consumed before reading),
  checks size against the announced metadata, streams into a `.part` temp file in the
  uploads dir and atomically renames it to a sanitized, collision-safe name (`name_1.ext`).
  It then runs the same post-upload path as browser uploads: `uploadsTick`, activity log
  (`received <name> via UserSend app`), `policy.onUploaded` (history + gallery), and a
  notification unless Auto Finish is on. Declined prepare → 403 `{declined:true}`; no
  upload tokens are issued. Errors set `Connection: close`; the HTTP handler-reads-body flag
  keeps keep-alive framing intact for successful requests.
- **Sender:** `LanSender.send` spools unknown-size items to cache, sends prepare (buffered
  mode so decline/timeout JSON bodies are readable), then uploads files sequentially with
  64 KB chunks, reporting progress `(sent, total, filesDone, filesTotal)` plus per-file
  `(index, name, sentInFile, size)`, checking
  `isCancelled`, and calling `/api/lan/cancel` on failure/cancel; results map to
  `Sent` / `Declined` / `TimedOut` / `Failed` / `Cancelled`. The Send tab shows a progress
  dialog with percentage, speed, ETA, per-file states and Cancel (screen kept on);
  multiple-recipient mode sends to each selected target sequentially and lists per-target
  results. Temp spool files are always deleted.

### Streaming / Range requests

Both `/f/` and `/stream/` support HTTP Range (`bytes=start-end`, `bytes=start-`,
`bytes=-suffix`) and respond with `206 Partial Content` + `Content-Range`, so browser
video/audio **seeking works**. Files with unknown size (some content providers) fall back
to a chunked response without seeking.

### Uploads

The request body is spooled to a temp file, then parsed from disk (binary-safe multipart
scan). Each part is written to the uploads directory with a sanitized, collision-proof
filename. Before saving, `ServerPolicy.allowUpload(session)` gates the upload: when Quick
Save is off and the session is neither favourite (with Quick Save for "Favourites" on), the
server consumes the body and answers `403` with `{error, paused:true}` (the web panel shows
"paused" and keeps the session, unlike a real 403 pairing loss). After saving,
`ServerPolicy.onUploaded(files, session)` records history entries (with absolute paths when
Save to history is on) and copies media into the gallery via MediaStore when enabled. A
notification is posted when uploads complete unless Auto Finish is on. Malformed multipart
bodies (missing terminator, truncated parts) are rejected with `400` and leave no files
behind; an empty multipart body (`--boundary--`) succeeds with `files: []`.

**Keep-alive framing:** NanoHTTPD exposes the raw socket stream, so the server reads
exactly `Content-Length` bytes and never closes `session.inputStream` (closing it closes
the socket before the response is sent). Requests that carry an unread body on other
routes (e.g. a rejected anonymous upload) have their body drained — or the connection is
closed — so the next request on the same connection parses correctly. Early upload errors
are only returned after the spooled body has been consumed.

### Auth (code pairing)

`server/PairingAuth.kt` replaces the old per-install token entirely — there is no secret in
the link, QR, or NSD record.

- **Challenge:** one global challenge = `challengeId` (8 hex) + four distinct random 3-digit
  numbers (100–999) + hidden `answerIndex`. The phone UI (`LinkSheet` → `PairingCodeCard`) shows all four with
  the answer highlighted; HTTP only ever exposes the four numbers. The code rotates after
  every wrong pick and every successful pairing, so a seen or guessed code never works
  twice.
- **Pairing:** `POST /api/auth/pair` with `{challengeId, choice}`. Wrong choice → `401`
  (`attemptsLeft`, new challenge). Old `challengeId` → `409` (`stale`, current challenge; no
  penalty). After **3 wrong picks** from one IP the client is blocked: the second wrong pick
  reports `attemptsLeft:1`, the third returns `429 {blocked:true}`; while blocked even the
  right number (or a stale challenge) returns `429 {blocked:true}` and no session is
  created. Non-3-digit or non-JSON input → `400` with no rotation/penalty. Blocked clients
  are listed in `PairingAuth.Snapshot.blocked` (`{ip,label,blockedAt}`) and shown as
  **Settings → Receive → Blocked devices** with Unblock / Unblock all
  (`PairingAuth.unblock(ip)` / `unblockAll()`); the block lasts until then. The web pairing
  screen disables the numbers and explains how to unblock when the challenge reports
  `blocked`.
- **Sessions:** success creates a session with a public `id` (8 hex, shown in the devices
  list) and a separate secret `token` (32 hex). The token is returned in the JSON body and
  as `usersend_session=<token>; Path=/; HttpOnly; SameSite=Lax; Max-Age=43200`. Requests
  authenticate with the cookie (downloads, `<video>`, `<img>`) or the
  `X-UserSend-Session` header (web UI API calls). A header that is present but wrong does
  not fall back to the cookie. Session tokens are compared in constant time and never
  appear in session/activity JSON. At most 32 sessions are kept (oldest dropped).
- **State:** `PairingAuth` keeps everything in memory and exposes a
  `StateFlow<Snapshot>` (challenge, sessions, activity, blocked) that Compose observes; `ShareService`
  creates a fresh `PairingAuth` per server start/restart and puts it in
  `ServerRuntime.ServerInfo.auth`, clearing it on stop. Stopping or restarting the server
  ends all sessions and resets the code. `ShareService` wires a `ServerPolicy` that reads
  `SettingsStore` live: `requirePin`, `quickSave`, `quickSaveFavourites`, `autoFinish`, and
  the upload/history/gallery side effects.
- **Open access:** with Require PIN off, `HttpServer` hands unpaired requests an
  `openSession` (`id = "open"`, empty token, favourite flag controlled by
  Quick Save for Favourites) that is never stored or revocable. Turning Require PIN back
  on immediately requires pairing for unpaired requests; already-paired stored sessions
  remain valid. The Settings toggle asks for confirmation first.
- **Favourites:** sessions can be starred from the phone's link sheet
  (`PairingAuth.setFavourite`); session JSON exposes the `favourite` flag. Sessions marked
  favourite are allowed to upload when Quick Save is off and "Quick Save for Favourites"
  is on. The Send tab also keeps a persistent list of favourite device URLs for manual
  reconnects.
- **Activity:** an in-memory ring buffer (100 entries; API returns 50) logs pairing,
  failed picks, blocks, unblocks, downloads, streams (once per opening request, not per seek
  chunk), browser and app-to-app uploads, file removals, disconnects and revocations as
  `{id, at, kind, text}`.
- **Device labels:** derived from the `User-Agent` (`Chrome on Android`,
  `Firefox on Windows`, `Safari on iOS`, `curl`, `okhttp`, …); IP comes from the socket.
- **Online/idle:** the UI treats a session as active when `lastSeenAt` is within 45 s
  (updated on every authenticated request); the phone app ticks every 10 s so labels refresh.

## Android specifics

- **Cleartext:** `android:usesCleartextTraffic="true"` — required for local `http://`.
- **Foreground service:** `type="dataSync"` + `FOREGROUND_SERVICE_DATA_SYNC` permission
  (Android 14+), ongoing notification with a *Stop* action. Server runs here so transfers
  survive the UI being closed.
- **Storage:** shared files are never copied — content URIs from the system picker (or
  recursed SAF folder tree via `TreeWalker`) are streamed live via `ContentResolver` (no
  storage permission needed). Text shares are written to `filesDir/shared_text/`, the App
  tile shares the installed APK via a `file://` URI in the store. Uploads are written to
  `getExternalFilesDir()/uploads`. Received images/videos are copied to MediaStore
  (`Pictures/UserSend`, `Movies/UserSend`) when Save media to gallery is on.
- **Settings & history:** `SettingsStore` persists alias, theme/color, language,
  animations, Quick Save flags, Require PIN, gallery/auto-finish/history flags, advanced,
  port (1024–65535), favourites, send mode and the stable random device fingerprint
  (`device_id`) in `usersend_settings`; `HistoryStore` keeps receive entries with file paths
  in `usersend_history` (max 200).
- **Permissions:** only INTERNET, network state, wifi state, multicast (for NSD),
  foreground-service, and notification permissions. On Android 13+ the notification
  permission is requested at startup.
- **Discovery:** NSD (`_usersend._tcp`). `ShareService` advertises the device as
  `<alias>-UserSend` with HTTP port and public TXT identity (`alias`, `deviceModel`,
  `version`, random `fingerprint`, `protocol=1`) — no pairing codes or tokens. Resolved
  peers carry those fields plus `url = http://host:port/` (used for the browser fallback);
  duplicate announcements replace by service name/fingerprint, own service name and own
  fingerprint are ignored. The Send tab's discovery-only instance uses no TXT record.
  Caveats: mDNS on hotspot-tethered networks can be unreliable (depends on OEM AP routing).
  The **manual connect** field and favourites are the reliable fallback; they accept
  `ip:port` as well as full `http://…` links and become direct-send targets too.

## Port & binding

- Default: `5511`; if busy, falls back to an ephemeral port (shown in the UI).
- The service binds all interfaces; `LanIp.find()` picks the first non-loopback IPv4
  (works on Wi-Fi and hotspot-tethering, where the phone is usually `192.168.43.1`).

## Where features plug in

- **Internet relay:** see `docs/RELAY.md`.
- **Web panel (v0.4):** tabs are Files / Upload / Hosts / Activity. The old connected
  sessions list was removed from the web UI; `/api/sessions` and `/api/sessions/{id}` remain
  for the phone's link sheet (`ConnectedBrowsersCard`) and tests. The pairing screen is a
  glass card with a floating plane, attempt dots and a blocked state (no retry countdown)
  when 3 wrong picks occurred.
- **Receive via link sheet (`ui/link/`):** `LinkSheet` (sheet + ticket-style hero with QR,
  copy/share and perforated divider), `PairingCards` (pairing code, connected browsers,
  activity timeline, pills/section headers) and `SharedFilesCard` (shared file list).
