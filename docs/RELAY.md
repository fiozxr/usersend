# Internet Relay — design for long-distance transfers

LocalSend-style transfers *between different networks* (no shared Wi-Fi) require a
public intermediary because both devices are usually behind NATs. This document sketches
a minimal, implementable design.

## Problem

- Devices on different networks cannot reach each other directly.
- Options: (a) public relay that forwards encrypted bytes, (b) P2P hole punching
  (STUN/ICE — more complex, less reliable on mobile networks).

**Recommendation: start with (a): a simple relay server.** It's the shortest path to a
working demo and is what many open-source send tools effectively do.

## Relay service (MVP)

A small server you deploy (Node.js, Go, or Rust):

- **Signaling over WebSocket** (`wss://relay.example.com/`):
  - `{type:"hello", deviceId, deviceName}` → server registers the device.
  - `{type:"offer", to, token}` → forward to the target device (WebRTC-style offer
    or just a "pull me" signal).
- **Data path over HTTPS**:
  - `POST /v1/relay/{toDeviceId}` — sender streams encrypted file bytes.
  - `GET /v1/relay/{fromDeviceId}/{transferId}` — receiver pulls them.
  - Transfers are identified by a short code shown to the receiver (like LocalSend's
    4-digit code) — optional hygiene, avoids "who is asking".

### Security

- **End-to-end encryption** with a pairing secret: derive a shared key from the pairing
  code (e.g. X25519 keys exchanged during signaling + the code as confirmation). The
  relay only ever sees ciphertext.
- Rate limits, size caps, and transfer expiry (TTL) on the server.
- The server can be **stateless** (files spooled to disk/object storage with TTL).

### App integration

- Add a third "Online" tab (or extend Receive): paste/scan the pairing code, then send
  files the same way as local mode, but routed through the relay.
- Reuse the entire existing `UserSendServer` download/stream model: the *local* phone
  serves the file; the relay merely proxies the stream — so seeking/streaming keeps
  working with zero extra client work.

## Work breakdown

1. Relay server: WebSocket signaling + HTTPS data spool (1–2 days).
2. App: pairing-code UI + relay client (HTTP streaming) (2–3 days).
3. E2EE (X25519 + ChaCha20-Poly1305 or AES-GCM) (2 days).
4. Hardening: auth, rate limits, TLS, cleanup jobs (1 day).
5. App-to-app LAN push (using existing NSD discovery) can ship before the relay
   and uses the same "transfer session" abstraction.

## Alternatives

- **Wi-Fi Direct / hotspot handoff:** sender invites receiver to join a fresh hotspot —
  no relay, but intrusive UX and flaky on many OEMs.
- **Full WebRTC/ICE:** true P2P without relay costs, but significant complexity and
  still needs a signaling server.
