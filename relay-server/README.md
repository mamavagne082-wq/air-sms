# AM Air sms — Real-Time Relay & User Directory Server

Lightweight Node.js (`express` + `ws`) signaling and relay server for **AM Air sms**.

## Features
- Live WebSocket registration by `canonicalPeerId`, `@username`, and `userId`.
- Instant delivery for `TEXT`, `DELIVERY_ACK`, `READ_RECEIPT`, `FOLLOW_EVENT`, `FRIEND_REQUEST`, and WebRTC `CALL_*` signals.
- Automatic offline queue for temporarily disconnected/backgrounded phones.
- Privacy-safe `GET /api/users` directory (never stores or returns Gmail/phone).

## Quick Deploy (Render / Railway / botkeep.cloud)
```bash
npm install
npm start
```
Then set `CUSTOM_RELAY_WS_URL` / `CUSTOM_RELAY_HTTP_URL` inside `OnlineTransport.kt` to your deployed `wss://` & `https://` URL (or leave empty to use the built-in shared TLS 8883 cluster + retained directory).
