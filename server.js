'use strict';

const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { URL } = require('url');
const { WebSocketServer, WebSocket } = require('ws');

const PORT = Number(process.env.PORT) || 8080;
const HOST = process.env.K_SERVICE ? '0.0.0.0' : '127.0.0.1';

const PUBLIC_DIR = path.join(__dirname, 'public');
const APK_PATH = path.join(__dirname, 'dist', 'MYM-PC-Remote-Support-v1.0.apk');

// Active Android devices keyed by normalized Device ID (digits/letters only)
// deviceId -> {
//   deviceId, pin, requireApproval, ws, info,
//   controllerWs, pendingControllerWs, approved,
//   connectedAt, lastSeen
// }
const devices = new Map();

// Simple per-IP failed PIN rate limiter
const failedAttempts = new Map();
const MAX_FAILS_PER_MIN = 8;

function normalizeId(raw) {
  return String(raw || '').replace(/[^a-zA-Z0-9]/g, '').toUpperCase().slice(0, 16);
}

function safeEqual(a, b) {
  const bufA = Buffer.from(String(a || ''));
  const bufB = Buffer.from(String(b || ''));
  if (bufA.length !== bufB.length) return false;
  return crypto.timingSafeEqual(bufA, bufB);
}

function checkRateLimit(ip) {
  const now = Date.now();
  const entry = failedAttempts.get(ip);
  if (!entry || now - entry.windowStart > 60_000) {
    failedAttempts.set(ip, { count: 0, windowStart: now });
    return true;
  }
  return entry.count < MAX_FAILS_PER_MIN;
}

function recordFailure(ip) {
  const now = Date.now();
  const entry = failedAttempts.get(ip);
  if (!entry || now - entry.windowStart > 60_000) {
    failedAttempts.set(ip, { count: 1, windowStart: now });
  } else {
    entry.count += 1;
  }
}

function sendJson(ws, obj) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    try {
      ws.send(JSON.stringify(obj));
    } catch (_) {
      // Ignore closed socket races
    }
  }
}

function detachController(device, notifyDevice, reason) {
  if (!device) return;
  const ctrl = device.controllerWs || device.pendingControllerWs;
  device.controllerWs = null;
  device.pendingControllerWs = null;
  device.approved = false;
  if (ctrl) {
    ctrl._boundDeviceId = null;
  }
  if (notifyDevice && device.ws && device.ws.readyState === WebSocket.OPEN) {
    sendJson(device.ws, {
      type: 'session_ended',
      reason: reason || 'PC disconnected'
    });
  }
}

const MIME_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon'
};

const server = http.createServer((req, res) => {
  const parsedUrl = new URL(req.url, `http://${req.headers.host || 'localhost'}`);
  const pathname = parsedUrl.pathname;

  // CORS for Windows desktop client connecting from localhost
  res.setHeader('Access-Control-Allow-Origin', '*');
  res.setHeader('Access-Control-Allow-Methods', 'GET, OPTIONS');
  res.setHeader('Access-Control-Allow-Headers', 'Content-Type');
  if (req.method === 'OPTIONS') {
    res.writeHead(204);
    res.end();
    return;
  }

  if (pathname === '/health') {
    let activeSessions = 0;
    for (const d of devices.values()) {
      if (d.approved && d.controllerWs) activeSessions += 1;
    }
    res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
    res.end(JSON.stringify({
      status: 'ok',
      onlineDevices: devices.size,
      activeSessions,
      apkAvailable: fs.existsSync(APK_PATH)
    }));
    return;
  }

  if (pathname === '/download/apk' || pathname === '/download/MYM-PC-Remote-Support-v1.0.apk') {
    if (!fs.existsSync(APK_PATH)) {
      res.writeHead(404, { 'Content-Type': 'application/json; charset=utf-8' });
      res.end(JSON.stringify({ error: 'APK is not bundled yet.' }));
      return;
    }
    const stat = fs.statSync(APK_PATH);
    res.writeHead(200, {
      'Content-Type': 'application/vnd.android.package-archive',
      'Content-Disposition': 'attachment; filename="MYM-PC-Remote-Support-v1.0.apk"',
      'Content-Length': stat.size,
      'Cache-Control': 'no-cache'
    });
    fs.createReadStream(APK_PATH).pipe(res);
    return;
  }

  // Static files from public/
  const relPath = pathname === '/' ? 'index.html' : pathname.replace(/^\/+/, '');
  const fullPath = path.resolve(PUBLIC_DIR, relPath);
  if (!fullPath.startsWith(PUBLIC_DIR) || !fs.existsSync(fullPath) || fs.statSync(fullPath).isDirectory()) {
    res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('Not found');
    return;
  }

  const ext = path.extname(fullPath).toLowerCase();
  res.writeHead(200, {
    'Content-Type': MIME_TYPES[ext] || 'application/octet-stream',
    'Cache-Control': 'no-cache'
  });
  fs.createReadStream(fullPath).pipe(res);
});

const wss = new WebSocketServer({
  noServer: true,
  maxPayload: 10 * 1024 * 1024 // 10MB max frame
});

server.on('upgrade', (req, socket, head) => {
  const parsedUrl = new URL(req.url, `http://${req.headers.host || 'localhost'}`);
  if (parsedUrl.pathname !== '/ws') {
    socket.destroy();
    return;
  }
  const role = parsedUrl.searchParams.get('role');
  if (role !== 'device' && role !== 'controller') {
    socket.destroy();
    return;
  }
  wss.handleUpgrade(req, socket, head, (ws) => {
    ws._role = role;
    ws._isAlive = true;
    ws._clientIp = (req.headers['x-forwarded-for'] || req.socket.remoteAddress || '').split(',')[0].trim();
    wss.emit('connection', ws, req);
  });
});

wss.on('connection', (ws) => {
  ws.on('pong', () => {
    ws._isAlive = true;
  });

  if (ws._role === 'device') {
    handleDeviceSocket(ws);
  } else {
    handleControllerSocket(ws);
  }
});

function handleDeviceSocket(ws) {
  ws.on('message', (data, isBinary) => {
    ws._isAlive = true;

    // Binary frames = JPEG screen frames from Android MediaProjection
    if (isBinary) {
      const deviceId = ws._deviceId;
      if (!deviceId) return;
      const device = devices.get(deviceId);
      if (!device || !device.approved || !device.controllerWs) return;
      const ctrl = device.controllerWs;
      if (ctrl.readyState === WebSocket.OPEN && ctrl.bufferedAmount < 512 * 1024) {
        try {
          ctrl.send(data, { binary: true });
        } catch (_) {
          // Drop frame on transient send failure
        }
      }
      return;
    }

    let msg;
    try {
      msg = JSON.parse(data.toString('utf8'));
    } catch (_) {
      return;
    }

    const type = msg.type;
    if (type === 'ping') {
      sendJson(ws, { type: 'pong', ts: msg.ts || Date.now() });
      return;
    }

    if (type === 'register') {
      const deviceId = normalizeId(msg.deviceId);
      const pin = String(msg.pin || '').trim();
      if (deviceId.length < 6 || pin.length < 4) {
        sendJson(ws, { type: 'error', message: 'Invalid Device ID or PIN.' });
        return;
      }

      // If an older socket existed for the same deviceId, replace cleanly
      const existing = devices.get(deviceId);
      if (existing && existing.ws !== ws) {
        if (existing.controllerWs) {
          sendJson(existing.controllerWs, {
            type: 'peer_disconnected',
            reason: 'ဖုန်းပြန်လည်ချိတ်ဆက်နေပါသည် (Device reconnected)'
          });
        }
        detachController(existing, false);
        try {
          existing.ws.terminate();
        } catch (_) {}
      }

      const info = {
        deviceId,
        deviceName: String(msg.deviceName || 'Android Device').slice(0, 80),
        androidVersion: String(msg.androidVersion || ''),
        sdkInt: Number(msg.sdkInt || 0),
        screenWidth: Number(msg.screenWidth || 0),
        screenHeight: Number(msg.screenHeight || 0),
        battery: Number(msg.battery ?? -1),
        charging: Boolean(msg.charging),
        accessibilityEnabled: Boolean(msg.accessibilityEnabled),
        projectionActive: Boolean(msg.projectionActive)
      };

      ws._deviceId = deviceId;
      devices.set(deviceId, {
        deviceId,
        pin,
        requireApproval: msg.requireApproval !== false,
        ws,
        info,
        controllerWs: null,
        pendingControllerWs: null,
        approved: false,
        connectedAt: Date.now(),
        lastSeen: Date.now()
      });

      sendJson(ws, { type: 'registered', deviceId, serverTime: Date.now() });
      return;
    }

    const device = ws._deviceId ? devices.get(ws._deviceId) : null;
    if (!device) return;
    device.lastSeen = Date.now();

    if (type === 'update_pin') {
      const pin = String(msg.pin || '').trim();
      if (pin.length >= 4) {
        device.pin = pin;
        device.requireApproval = msg.requireApproval !== false;
        sendJson(ws, { type: 'pin_updated' });
      }
      return;
    }

    if (type === 'status_update') {
      Object.assign(device.info, {
        screenWidth: msg.screenWidth ?? device.info.screenWidth,
        screenHeight: msg.screenHeight ?? device.info.screenHeight,
        battery: msg.battery ?? device.info.battery,
        charging: msg.charging ?? device.info.charging,
        accessibilityEnabled: msg.accessibilityEnabled ?? device.info.accessibilityEnabled,
        projectionActive: msg.projectionActive ?? device.info.projectionActive
      });
      if (device.approved && device.controllerWs) {
        sendJson(device.controllerWs, { type: 'status_update', info: device.info });
      }
      return;
    }

    if (type === 'approval_response') {
      const pending = device.pendingControllerWs;
      if (!pending || pending.readyState !== WebSocket.OPEN) {
        device.pendingControllerWs = null;
        return;
      }
      if (msg.accepted) {
        device.controllerWs = pending;
        device.pendingControllerWs = null;
        device.approved = true;
        sendJson(pending, {
          type: 'connected',
          deviceInfo: device.info
        });
      } else {
        device.pendingControllerWs = null;
        pending._boundDeviceId = null;
        sendJson(pending, {
          type: 'rejected',
          message: 'ဖုန်းပိုင်ရှင်မှ ချိတ်ဆက်ခွင့် ငြင်းပယ်လိုက်ပါသည် (Connection declined on phone)'
        });
      }
      return;
    }

    if (type === 'end_session') {
      const ctrl = device.controllerWs || device.pendingControllerWs;
      detachController(device, false);
      if (ctrl) {
        sendJson(ctrl, {
          type: 'peer_disconnected',
          reason: 'ဖုန်းဘက်မှ ချိတ်ဆက်မှုကို ရပ်တန့်လိုက်ပါသည် (Stopped by phone owner)'
        });
      }
      return;
    }

    // Forward approved device responses to PC controller
    const forwardTypes = new Set([
      'device_info',
      'installed_apps',
      'clipboard_data',
      'toast',
      'latency_pong',
      'frame_meta'
    ]);
    if (forwardTypes.has(type) && device.approved && device.controllerWs) {
      sendJson(device.controllerWs, msg);
    }
  });

  ws.on('close', () => {
    const deviceId = ws._deviceId;
    if (!deviceId) return;
    const device = devices.get(deviceId);
    if (device && device.ws === ws) {
      const ctrl = device.controllerWs || device.pendingControllerWs;
      if (ctrl) {
        ctrl._boundDeviceId = null;
        sendJson(ctrl, {
          type: 'peer_disconnected',
          reason: 'ဖုန်း အင်တာနက်ပြတ်တောက်သွားပါသည် (Phone went offline)'
        });
      }
      devices.delete(deviceId);
    }
  });
}

function handleControllerSocket(ws) {
  ws.on('message', (data, isBinary) => {
    ws._isAlive = true;
    if (isBinary) return;

    let msg;
    try {
      msg = JSON.parse(data.toString('utf8'));
    } catch (_) {
      return;
    }

    const type = msg.type;
    if (type === 'ping') {
      sendJson(ws, { type: 'pong', ts: msg.ts || Date.now() });
      return;
    }

    if (type === 'connect') {
      if (!checkRateLimit(ws._clientIp)) {
        sendJson(ws, {
          type: 'error',
          code: 'RATE_LIMITED',
          message: 'PIN မှားယွင်းမှု များနေပါသည်။ ၁ မိနစ်စောင့်ပြီး ပြန်စမ်းပါ။'
        });
        return;
      }

      // Clean up any previous binding on this controller socket
      if (ws._boundDeviceId) {
        const prev = devices.get(ws._boundDeviceId);
        if (prev && (prev.controllerWs === ws || prev.pendingControllerWs === ws)) {
          detachController(prev, true, 'Controller switched device');
        }
      }

      const deviceId = normalizeId(msg.deviceId);
      const pin = String(msg.pin || '').trim();
      const technicianName = String(msg.technicianName || 'MYM-PC Support').trim().slice(0, 48);

      const device = devices.get(deviceId);
      if (!device || device.ws.readyState !== WebSocket.OPEN) {
        recordFailure(ws._clientIp);
        sendJson(ws, {
          type: 'error',
          code: 'NOT_FOUND',
          message: 'ဤ Device ID ကို အွန်လိုင်းတွင် မတွေ့ပါ။ ဖုန်း App ဖွင့်ထားပြီး အင်တာနက်ရှိမရှိ စစ်ဆေးပါ။'
        });
        return;
      }

      if (!safeEqual(device.pin, pin)) {
        recordFailure(ws._clientIp);
        sendJson(ws, {
          type: 'error',
          code: 'INVALID_PIN',
          message: 'PIN နံပါတ် မှားယွင်းနေပါသည်။ ဖုန်းမျက်နှာပြင်ပေါ်ရှိ PIN ကို ပြန်စစ်ပါ။'
        });
        return;
      }

      if (device.controllerWs || device.pendingControllerWs) {
        sendJson(ws, {
          type: 'error',
          code: 'BUSY',
          message: 'ဤဖုန်းသည် အခြား PC တစ်လုံးနှင့် ချိတ်ဆက်ထားပြီး ဖြစ်ပါသည်။'
        });
        return;
      }

      ws._boundDeviceId = deviceId;

      if (device.requireApproval) {
        device.pendingControllerWs = ws;
        device.approved = false;
        sendJson(ws, {
          type: 'waiting_approval',
          deviceName: device.info.deviceName
        });
        sendJson(device.ws, {
          type: 'control_request',
          technicianName
        });
      } else {
        device.controllerWs = ws;
        device.approved = true;
        sendJson(device.ws, {
          type: 'session_started',
          technicianName
        });
        sendJson(ws, {
          type: 'connected',
          deviceInfo: device.info
        });
      }
      return;
    }

    if (type === 'disconnect') {
      if (ws._boundDeviceId) {
        const device = devices.get(ws._boundDeviceId);
        if (device && (device.controllerWs === ws || device.pendingControllerWs === ws)) {
          detachController(device, true, 'PC closed session');
        }
        ws._boundDeviceId = null;
      }
      sendJson(ws, { type: 'disconnected' });
      return;
    }

    // All control commands require an active, approved session
    if (!ws._boundDeviceId) return;
    const device = devices.get(ws._boundDeviceId);
    if (!device || !device.approved || device.controllerWs !== ws) return;

    const allowedCommands = new Set([
      'tap',
      'long_press',
      'swipe',
      'global_action',
      'type_text',
      'clipboard_set',
      'clipboard_get',
      'set_stream_config',
      'request_frame',
      'get_device_info',
      'get_installed_apps',
      'launch_app',
      'open_app_settings',
      'latency_ping'
    ]);

    if (allowedCommands.has(type)) {
      sendJson(device.ws, msg);
    }
  });

  ws.on('close', () => {
    if (!ws._boundDeviceId) return;
    const device = devices.get(ws._boundDeviceId);
    if (device && (device.controllerWs === ws || device.pendingControllerWs === ws)) {
      detachController(device, true, 'PC disconnected');
    }
    ws._boundDeviceId = null;
  });
}

// Keep-alive heartbeat every 25s
const heartbeat = setInterval(() => {
  for (const ws of wss.clients) {
    if (ws._isAlive === false) {
      ws.terminate();
      continue;
    }
    ws._isAlive = false;
    try {
      ws.ping();
    } catch (_) {}
  }
}, 25_000);

wss.on('close', () => clearInterval(heartbeat));

server.listen(PORT, HOST, () => {
  console.log(`MYM-PC Remote Support Relay running at http://localhost:${PORT}`);
});
