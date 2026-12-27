const express = require('express');
const http = require('http');
const cors = require('cors');
const { WebSocketServer, WebSocket } = require('ws');

const PORT = process.env.PORT || 3000;
const app = express();
app.use(cors());
app.use(express.json({ limit: '16mb' }));

const server = http.createServer(app);
const wss = new WebSocketServer({ server, path: '/ws' });

// Live sockets indexed by canonicalPeerId, lowercased @username, and 6-digit userId
const activeSockets = new Map();
// Offline message / FOLLOW_EVENT queue keyed by target token
const offlineQueues = new Map();
// Public privacy-safe user directory (NEVER stores or returns email/phone)
const userDirectory = new Map();

function normToken(raw) {
  return String(raw || '').trim().toLowerCase().replace(/^@/, '');
}

function registerSocketTokens(ws, tokens) {
  tokens.map(normToken).filter(Boolean).forEach((t) => {
    activeSockets.set(t, ws);
  });
}

function unregisterSocket(ws) {
  for (const [key, sock] of activeSockets.entries()) {
    if (sock === ws) activeSockets.delete(key);
  }
}

function queueOffline(targetKey, payloadStr) {
  const k = normToken(targetKey);
  if (!k || k === '*') return;
  if (!offlineQueues.has(k)) offlineQueues.set(k, []);
  const list = offlineQueues.get(k);
  if (list.length >= 200) list.shift();
  list.push(payloadStr);
}

function flushOfflineQueue(ws, tokens) {
  tokens.map(normToken).filter(Boolean).forEach((t) => {
    const q = offlineQueues.get(t);
    if (q && q.length && ws.readyState === WebSocket.OPEN) {
      while (q.length) {
        const msg = q.shift();
        ws.send(msg);
      }
      offlineQueues.delete(t);
    }
  });
}

function upsertPublicUser(info) {
  const username = normToken(info.username);
  if (!username) return;
  userDirectory.set(username, {
    deviceId: String(info.deviceId || ''),
    username,
    userId: String(info.userId || ''),
    name: String(info.name || username).slice(0, 32),
    bio: String(info.bio || '').slice(0, 80),
    publicKey: String(info.publicKey || ''),
    lastSeen: Date.now()
  });
}

// Health check
app.get('/health', (_req, res) => {
  res.json({ ok: true, users: userDirectory.size, online: activeSockets.size });
});

// Privacy-safe public user directory for Instagram-style Follow / Discover People
app.get('/api/users', (_req, res) => {
  const users = Array.from(userDirectory.values())
    .sort((a, b) => b.lastSeen - a.lastSeen)
    .slice(0, 200);
  res.json({ users });
});

app.post('/api/register', (req, res) => {
  upsertPublicUser(req.body || {});
  res.json({ success: true });
});

// HTTP relay fallback for packets
app.post('/api/relay', (req, res) => {
  const packet = req.body;
  if (!packet || !packet.receiverId) {
    return res.status(400).json({ success: false, error: 'Missing receiverId' });
  }
  const raw = JSON.stringify(packet);
  const delivered = routePacket(packet, raw, null);
  res.json({ success: true, deliveredNow: delivered });
});

function routePacket(packet, rawJson, senderWs) {
  const receiver = normToken(packet.receiverId);
  if (receiver === '*') {
    let count = 0;
    const seen = new Set();
    for (const sock of activeSockets.values()) {
      if (sock !== senderWs && !seen.has(sock) && sock.readyState === WebSocket.OPEN) {
        seen.add(sock);
        sock.send(rawJson);
        count++;
      }
    }
    return count > 0;
  }

  const targetSock = activeSockets.get(receiver);
  if (targetSock && targetSock.readyState === WebSocket.OPEN) {
    targetSock.send(rawJson);
    return true;
  }
  queueOffline(receiver, rawJson);
  return false;
}

wss.on('connection', (ws, req) => {
  const urlObj = new URL(req.url, `http://${req.headers.host}`);
  const tokens = [
    urlObj.searchParams.get('peerId'),
    urlObj.searchParams.get('username'),
    urlObj.searchParams.get('userId')
  ].filter(Boolean);

  registerSocketTokens(ws, tokens);
  flushOfflineQueue(ws, tokens);

  ws.isAlive = true;
  ws.on('pong', () => { ws.isAlive = true; });

  ws.on('message', (data) => {
    const text = data.toString('utf8');
    let msg;
    try { msg = JSON.parse(text); } catch { return; }

    if (msg.type === 'PING') {
      ws.send(JSON.stringify({ type: 'PONG', ts: Date.now() }));
      return;
    }

    if (msg.type === 'REGISTER') {
      const regTokens = [msg.deviceId, msg.username, msg.userId, msg.handleHash].filter(Boolean);
      registerSocketTokens(ws, regTokens);
      upsertPublicUser(msg);
      flushOfflineQueue(ws, regTokens);
      return;
    }

    if (msg.receiverId) {
      routePacket(msg, text, ws);
    }
  });

  ws.on('close', () => unregisterSocket(ws));
});

// 25s heartbeat to prune dead sockets
setInterval(() => {
  wss.clients.forEach((ws) => {
    if (ws.isAlive === false) return ws.terminate();
    ws.isAlive = false;
    ws.ping();
  });
}, 25000);

server.listen(PORT, () => {
  console.log(`AM Air sms relay-server listening on port ${PORT}`);
});
