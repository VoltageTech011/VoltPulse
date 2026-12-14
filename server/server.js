'use strict';
/**
 * VoltPulse server - zero external dependencies (Node 22+, uses built-in node:sqlite)
 * Multi-device location tracking: admin dashboard + per-device tracker keys + share links.
 */
const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { DatabaseSync } = require('node:sqlite');

const PORT = process.env.PORT || 3000;
const ADMIN_PASSWORD = process.env.ADMIN_PASSWORD;
if (!ADMIN_PASSWORD) {
  console.error('Set ADMIN_PASSWORD environment variable.');
  process.exit(1);
}
const SESSION_SECRET = process.env.SESSION_SECRET ||
  crypto.createHash('sha256').update(ADMIN_PASSWORD + '|voltpulse').digest('hex');
const DATA_DIR = process.env.DATA_DIR || path.join(__dirname, 'data');
fs.mkdirSync(DATA_DIR, { recursive: true });
const WEB_DIR = process.env.WEB_DIR || path.join(__dirname, '..', 'web');

// ---------- database ----------
const db = new DatabaseSync(path.join(DATA_DIR, 'voltpulse.db'));
db.exec(`
  CREATE TABLE IF NOT EXISTS devices (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    key_hash TEXT NOT NULL,
    color TEXT DEFAULT '#ffd400',
    icon TEXT DEFAULT 'smartphone',
    speed_alert_kmh REAL,
    low_batt_pct INTEGER DEFAULT 15,
    created_at INTEGER NOT NULL
  );
  CREATE TABLE IF NOT EXISTS points (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id TEXT NOT NULL,
    lat REAL NOT NULL, lng REAL NOT NULL, ts INTEGER NOT NULL,
    acc REAL, spd REAL, hdg REAL, alt REAL, batt REAL, chg INTEGER
  );
  CREATE INDEX IF NOT EXISTS idx_points_device_ts ON points(device_id, ts);
  CREATE TABLE IF NOT EXISTS geofences (
    id TEXT PRIMARY KEY,
    device_id TEXT NOT NULL,
    name TEXT NOT NULL,
    lat REAL NOT NULL, lng REAL NOT NULL, radius REAL NOT NULL,
    created_at INTEGER NOT NULL
  );
  CREATE TABLE IF NOT EXISTS events (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id TEXT NOT NULL,
    type TEXT NOT NULL,
    message TEXT NOT NULL,
    ts INTEGER NOT NULL
  );
`);

const q = {
  insertDevice: db.prepare('INSERT INTO devices (id,name,key_hash,color,icon,speed_alert_kmh,low_batt_pct,created_at) VALUES (?,?,?,?,?,?,?,?)'),
  listDevices: db.prepare('SELECT id,name,color,icon,speed_alert_kmh,low_batt_pct,created_at FROM devices ORDER BY created_at ASC'),
  getDevice: db.prepare('SELECT * FROM devices WHERE id = ?'),
  updateDevice: db.prepare('UPDATE devices SET name=?, color=?, icon=?, speed_alert_kmh=?, low_batt_pct=? WHERE id=?'),
  deleteDevice: db.prepare('DELETE FROM devices WHERE id=?'),
  deletePointsFor: db.prepare('DELETE FROM points WHERE device_id=?'),
  deleteGeofencesFor: db.prepare('DELETE FROM geofences WHERE device_id=?'),
  insertPoint: db.prepare(`INSERT INTO points (device_id,lat,lng,ts,acc,spd,hdg,alt,batt,chg) VALUES (?,?,?,?,?,?,?,?,?,?)`),
  lastPoint: db.prepare('SELECT * FROM points WHERE device_id=? ORDER BY ts DESC LIMIT 1'),
  historyPoints: db.prepare('SELECT * FROM points WHERE device_id=? AND ts>=? AND ts<=? ORDER BY ts ASC LIMIT ?'),
  allPointsRange: db.prepare('SELECT * FROM points WHERE device_id=? AND ts>=? AND ts<=? ORDER BY ts ASC'),
  clearHistory: db.prepare('DELETE FROM points WHERE device_id=?'),
  insertGeofence: db.prepare('INSERT INTO geofences (id,device_id,name,lat,lng,radius,created_at) VALUES (?,?,?,?,?,?,?)'),
  listGeofences: db.prepare('SELECT * FROM geofences WHERE device_id=? ORDER BY created_at ASC'),
  deleteGeofence: db.prepare('DELETE FROM geofences WHERE id=? AND device_id=?'),
  insertEvent: db.prepare('INSERT INTO events (device_id,type,message,ts) VALUES (?,?,?,?)'),
  listEvents: db.prepare('SELECT * FROM events WHERE device_id=? ORDER BY ts DESC LIMIT ?'),
};

// ---------- crypto helpers ----------
const sha256 = s => crypto.createHash('sha256').update(String(s)).digest('hex');
const safeEq = (a, b) => {
  const h = s => crypto.createHash('sha256').update(String(s)).digest();
  const ha = h(a), hb = h(b);
  return ha.length === hb.length && crypto.timingSafeEqual(ha, hb);
};
const b64u = s => Buffer.from(s).toString('base64url');
const sign = payload => {
  const body = b64u(JSON.stringify(payload));
  return body + '.' + crypto.createHmac('sha256', SESSION_SECRET).update(body).digest('base64url');
};
const verify = tok => {
  if (!tok || typeof tok !== 'string' || !tok.includes('.')) return null;
  const [body, mac] = tok.split('.');
  const good = crypto.createHmac('sha256', SESSION_SECRET).update(body).digest('base64url');
  if (mac.length !== good.length || !crypto.timingSafeEqual(Buffer.from(mac), Buffer.from(good))) return null;
  try {
    const p = JSON.parse(Buffer.from(body, 'base64url').toString());
    return p.exp > Date.now() ? p : null;
  } catch { return null; }
};
const newId = () => crypto.randomBytes(9).toString('base64url');
const newKey = () => 'vp_' + crypto.randomBytes(20).toString('base64url');

const cookies = req => Object.fromEntries((req.headers.cookie || '').split(';').map(c => c.trim().split('=')).filter(x => x[0]));
const sessionOf = (req, url) => verify(cookies(req).vp) || verify(url.searchParams.get('t'));
const json = (res, code, obj) => {
  res.writeHead(code, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
  res.end(JSON.stringify(obj));
};
const body = req => new Promise((resolve, reject) => {
  let s = '';
  req.on('data', c => { s += c; if (s.length > 300000) { reject(new Error('too large')); req.destroy(); } });
  req.on('end', () => { try { resolve(s ? JSON.parse(s) : {}); } catch (e) { reject(e); } });
  req.on('error', reject);
});
const dist = (a, b) => {
  const R = 6371000, r = x => x * Math.PI / 180;
  const dLat = r(b.lat - a.lat), dLng = r(b.lng - a.lng);
  const h = Math.sin(dLat / 2) ** 2 + Math.cos(r(a.lat)) * Math.cos(r(b.lat)) * Math.sin(dLng / 2) ** 2;
  return 2 * R * Math.asin(Math.sqrt(h));
};
const isHttps = req => req.socket.encrypted || (req.headers['x-forwarded-proto'] || '').split(',')[0] === 'https';
const ipOf = req => (req.headers['x-forwarded-for'] || '').split(',')[0].trim() || req.socket.remoteAddress;
const rowToPoint = r => ({ lat: r.lat, lng: r.lng, ts: r.ts, acc: r.acc, spd: r.spd, hdg: r.hdg, alt: r.alt, batt: r.batt, chg: r.chg == null ? null : !!r.chg });

// ---------- SSE ----------
const clients = new Map(); // deviceId -> Set(res); '*' key = admin listening to all
function broadcast(deviceId, event, data) {
  const msg = `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`;
  for (const key of [deviceId, '*']) {
    const set = clients.get(key);
    if (set) for (const c of set) c.write(msg);
  }
}
// device-key-authenticated channel, used by the tracker page/app itself (no session) e.g. for "ring my phone"
const ringWaiters = new Map(); // deviceId -> Set(res)
function sendRing(deviceId) {
  const set = ringWaiters.get(deviceId);
  if (!set || !set.size) return false;
  for (const c of set) c.write(`event: ring\ndata: {}\n\n`);
  return true;
}
setInterval(() => {
  for (const set of clients.values()) for (const c of set) c.write(': ping\n\n');
  for (const set of ringWaiters.values()) for (const c of set) c.write(': ping\n\n');
}, 20000);

// ---------- geofence state (in-memory, resets on restart) ----------
const geoState = new Map(); // `${deviceId}:${geofenceId}` -> boolean inside

function checkGeofences(deviceId, p) {
  const fences = q.listGeofences.all(deviceId);
  for (const f of fences) {
    const inside = dist({ lat: f.lat, lng: f.lng }, p) <= f.radius;
    const key = deviceId + ':' + f.id;
    const was = geoState.get(key);
    if (was !== undefined && was !== inside) {
      const msg = `${inside ? 'Entered' : 'Left'} "${f.name}"`;
      q.insertEvent.run(deviceId, inside ? 'enter' : 'exit', msg, p.ts);
      broadcast(deviceId, 'alert', { deviceId, message: msg, ts: p.ts });
    }
    geoState.set(key, inside);
  }
}

// ---------- low battery + speed alerts ----------
const battState = new Map(); // deviceId -> boolean belowThreshold
const lastSpeedAlert = new Map(); // deviceId -> ts
function checkAlerts(deviceId, p, dev) {
  if (p.batt != null && dev.low_batt_pct) {
    const below = p.batt <= dev.low_batt_pct;
    const was = battState.get(deviceId);
    if (was !== undefined && was === false && below) {
      const msg = `Low battery: ${p.batt}%`;
      q.insertEvent.run(deviceId, 'battery', msg, p.ts);
      broadcast(deviceId, 'alert', { deviceId, message: msg, ts: p.ts });
    }
    battState.set(deviceId, below);
  }
  if (p.spd != null && dev.speed_alert_kmh) {
    const kmh = p.spd * 3.6;
    const last = lastSpeedAlert.get(deviceId) || 0;
    if (kmh > dev.speed_alert_kmh && p.ts - last > 120000) {
      const msg = `Speed alert: ${Math.round(kmh)} km/h`;
      q.insertEvent.run(deviceId, 'speed', msg, p.ts);
      broadcast(deviceId, 'alert', { deviceId, message: msg, ts: p.ts });
      lastSpeedAlert.set(deviceId, p.ts);
    }
  }
}

// ---------- ingest ----------
function clean(p) {
  if (!p || typeof p !== 'object') return null;
  const n = v => (v === null || v === undefined || v === '') ? null : (Number.isFinite(+v) ? +v : null);
  const lat = n(p.lat), lng = n(p.lng);
  if (lat === null || lng === null || Math.abs(lat) > 90 || Math.abs(lng) > 180) return null;
  const now = Date.now();
  let ts = n(p.ts);
  if (ts === null || ts > now + 60000) ts = now;
  if (ts < now - 30 * 86400000) return null;
  return { lat, lng, ts, acc: n(p.acc), spd: n(p.spd), hdg: n(p.hdg), alt: n(p.alt), batt: n(p.batt), chg: p.chg === true ? 1 : p.chg === false ? 0 : null };
}
const lastStoredByDevice = new Map();
function ingest(dev, list) {
  const deviceId = dev.id;
  const items = list.map(clean).filter(Boolean).sort((a, b) => a.ts - b.ts);
  let n = 0;
  for (const p of items) {
    const prev = lastStoredByDevice.get(deviceId);
    const keep = !prev || p.ts < prev.ts || dist(prev, p) >= 3 || p.ts - prev.ts >= 10000;
    if (keep) {
      q.insertPoint.run(deviceId, p.lat, p.lng, p.ts, p.acc, p.spd, p.hdg, p.alt, p.batt, p.chg);
      if (!prev || p.ts >= prev.ts) lastStoredByDevice.set(deviceId, p);
      n++;
      checkGeofences(deviceId, p);
      checkAlerts(deviceId, p, dev);
    }
    broadcast(deviceId, 'point', { deviceId, ...p, chg: p.chg == null ? null : !!p.chg });
  }
  return n;
}
// warm lastStoredByDevice from DB on boot
for (const d of q.listDevices.all()) {
  const last = q.lastPoint.get(d.id);
  if (last) lastStoredByDevice.set(d.id, rowToPoint(last));
}

// ---------- rate limiting ----------
const attempts = new Map();
const limited = ip => {
  const now = Date.now(), a = attempts.get(ip);
  if (!a || a.reset < now) { attempts.set(ip, { n: 1, reset: now + 600000 }); return false; }
  a.n++;
  return a.n > 8;
};

// ---------- stats + badges ----------
function computeStats(deviceId, from, to) {
  const pts = q.allPointsRange.all(deviceId, from, to);
  let distance = 0, maxSpeed = 0;
  const days = new Set();
  for (let i = 0; i < pts.length; i++) {
    if (i > 0) distance += dist(pts[i - 1], pts[i]);
    if (pts[i].spd) maxSpeed = Math.max(maxSpeed, pts[i].spd);
    days.add(new Date(pts[i].ts).toISOString().slice(0, 10));
  }
  const km = distance / 1000;
  const badges = [];
  if (km >= 1) badges.push({ icon: 'route', label: '1km+ moved' });
  if (km >= 10) badges.push({ icon: 'route', label: '10km+ moved' });
  if (km >= 100) badges.push({ icon: 'trend', label: '100km+ moved' });
  if (maxSpeed * 3.6 >= 80) badges.push({ icon: 'bolt', label: 'Speed demon (80+ km/h)' });
  if (days.size >= 7) badges.push({ icon: 'calendar', label: '7-day streak' });
  if (pts.length >= 1000) badges.push({ icon: 'pin', label: '1000+ points logged' });
  return { distanceKm: +km.toFixed(2), maxSpeedKmh: +(maxSpeed * 3.6).toFixed(1), activeDays: days.size, points: pts.length, badges };
}

// ---------- static ----------
const MIME = { '.html': 'text/html; charset=utf-8', '.js': 'application/javascript', '.json': 'application/json', '.webmanifest': 'application/manifest+json', '.svg': 'image/svg+xml', '.css': 'text/css' };
function serveStatic(res, file) {
  const full = path.join(WEB_DIR, file);
  if (!full.startsWith(WEB_DIR)) { res.writeHead(403); return res.end(); }
  fs.readFile(full, (err, data) => {
    if (err) { res.writeHead(404); return res.end('missing ' + file); }
    res.writeHead(200, { 'Content-Type': MIME[path.extname(file)] || 'application/octet-stream', 'Cache-Control': 'no-cache' });
    res.end(data);
  });
}

const server = http.createServer(async (req, res) => {
  try {
    const url = new URL(req.url, 'http://x');
    const p = url.pathname;
    res.setHeader('X-Content-Type-Options', 'nosniff');
    res.setHeader('Referrer-Policy', 'no-referrer');

    if (p === '/health') return json(res, 200, { ok: true });

    // ---- tracker ingest (device pushes its own location) ----
    if (p === '/api/ping' && req.method === 'POST') {
      const key = req.headers['x-device-key'] || '';
      const keyHash = sha256(key);
      const devices = q.listDevices.all();
      let dev = null;
      for (const d of devices) { const full = q.getDevice.get(d.id); if (full && safeEq(full.key_hash, keyHash)) { dev = full; break; } }
      if (!dev) return json(res, 401, { error: 'bad device key' });
      const b = await body(req);
      const list = Array.isArray(b.points) ? b.points.slice(0, 200) : [b];
      const n = ingest(dev, list);
      if (b.sos === true) {
        const ts = Date.now();
        q.insertEvent.run(dev.id, 'sos', 'SOS triggered from the tracker', ts);
        broadcast(dev.id, 'alert', { deviceId: dev.id, message: 'SOS triggered', ts, urgent: true });
      }
      return json(res, 200, { ok: true, n, device: dev.name });
    }

    // ---- "ring my phone": the tracker page (authenticated by device key) waits here for a ring ----
    if (p === '/api/ring-wait') {
      const key = url.searchParams.get('key') || '';
      const keyHash = sha256(key);
      const devices = q.listDevices.all();
      let dev = null;
      for (const d of devices) { const full = q.getDevice.get(d.id); if (full && safeEq(full.key_hash, keyHash)) { dev = full; break; } }
      if (!dev) { res.writeHead(401); return res.end('bad device key'); }
      res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache, no-transform', 'Connection': 'keep-alive', 'X-Accel-Buffering': 'no' });
      res.write(`event: hello\ndata: {}\n\n`);
      if (!ringWaiters.has(dev.id)) ringWaiters.set(dev.id, new Set());
      ringWaiters.get(dev.id).add(res);
      req.on('close', () => ringWaiters.get(dev.id)?.delete(res));
      return;
    }

    // ---- Traccar / OsmAnd protocol ingest ----
    if (p === '/api/osmand') {
      const key = url.searchParams.get('key') || '';
      const keyHash = sha256(key);
      const devices = q.listDevices.all();
      let dev = null;
      for (const d of devices) { const full = q.getDevice.get(d.id); if (full && safeEq(full.key_hash, keyHash)) { dev = full; break; } }
      if (!dev) { res.writeHead(401); return res.end('bad key'); }
      const qs = url.searchParams;
      let ts = qs.get('timestamp');
      if (ts && /^\d+$/.test(ts)) ts = +ts < 1e12 ? +ts * 1000 : +ts;
      else if (ts) ts = Date.parse(ts) || Date.now();
      else ts = Date.now();
      const knots = qs.get('speed');
      ingest(dev, [{
        lat: qs.get('lat'), lng: qs.get('lon'), ts,
        acc: qs.get('accuracy') || qs.get('hdop'),
        spd: knots !== null ? +knots * 0.514444 : null,
        hdg: qs.get('bearing') || qs.get('heading'),
        alt: qs.get('altitude'), batt: qs.get('batt'), chg: null
      }]);
      res.writeHead(200); return res.end('OK');
    }

    if (p === '/api/login' && req.method === 'POST') {
      const ip = ipOf(req);
      if (limited(ip)) return json(res, 429, { error: 'Too many attempts. Try again in 10 minutes.' });
      const b = await body(req);
      if (!safeEq(b.password || '', ADMIN_PASSWORD)) return json(res, 401, { error: 'Wrong password' });
      const exp = Date.now() + 30 * 86400000;
      const tok = sign({ role: 'admin', exp });
      res.setHeader('Set-Cookie', `vp=${tok}; HttpOnly; SameSite=Lax; Path=/; Max-Age=2592000${isHttps(req) ? '; Secure' : ''}`);
      return json(res, 200, { ok: true });
    }
    if (p === '/api/logout') {
      res.setHeader('Set-Cookie', 'vp=; HttpOnly; Path=/; Max-Age=0');
      return json(res, 200, { ok: true });
    }

    // ---- everything below requires a session (admin or device-scoped share) ----
    if (p.startsWith('/api/')) {
      const sess = sessionOf(req, url);
      if (!sess) return json(res, 401, { error: 'unauthorized' });
      const isAdmin = sess.role === 'admin';
      const scopedDevice = sess.role === 'share' ? sess.deviceId : null;

      const deviceParam = url.searchParams.get('device');
      const effectiveDevice = isAdmin ? deviceParam : scopedDevice;

      if (p === '/api/devices' && req.method === 'GET') {
        if (isAdmin) return json(res, 200, { devices: q.listDevices.all(), role: 'admin' });
        const d = q.getDevice.get(scopedDevice);
        return json(res, 200, { devices: d ? [{ id: d.id, name: d.name, color: d.color, icon: d.icon }] : [], role: 'share' });
      }

      const ICON_IDS = ['smartphone', 'truck', 'bike', 'watch', 'key', 'briefcase'];

      if (p === '/api/devices/add' && req.method === 'POST') {
        if (!isAdmin) return json(res, 403, { error: 'admin only' });
        const b = await body(req);
        const name = (b.name || 'My Device').toString().slice(0, 40);
        const color = /^#[0-9a-f]{6}$/i.test(b.color || '') ? b.color : '#ffd400';
        const icon = ICON_IDS.includes(b.icon) ? b.icon : 'smartphone';
        const speedAlertKmh = b.speedAlertKmh ? Math.max(5, +b.speedAlertKmh) : null;
        const lowBattPct = b.lowBattPct != null ? Math.max(0, Math.min(100, +b.lowBattPct)) : 15;
        const id = newId(), key = newKey();
        q.insertDevice.run(id, name, sha256(key), color, icon, speedAlertKmh, lowBattPct, Date.now());
        return json(res, 200, { id, name, color, icon, key });
      }

      if (p === '/api/devices/update' && req.method === 'POST') {
        if (!isAdmin) return json(res, 403, { error: 'admin only' });
        const b = await body(req);
        const d = q.getDevice.get(b.id);
        if (!d) return json(res, 404, { error: 'not found' });
        const name = (b.name || d.name).toString().slice(0, 40);
        const color = /^#[0-9a-f]{6}$/i.test(b.color || '') ? b.color : d.color;
        const icon = ICON_IDS.includes(b.icon) ? b.icon : d.icon;
        const speedAlertKmh = b.speedAlertKmh !== undefined ? (b.speedAlertKmh ? Math.max(5, +b.speedAlertKmh) : null) : d.speed_alert_kmh;
        const lowBattPct = b.lowBattPct !== undefined ? Math.max(0, Math.min(100, +b.lowBattPct)) : d.low_batt_pct;
        q.updateDevice.run(name, color, icon, speedAlertKmh, lowBattPct, b.id);
        return json(res, 200, { ok: true });
      }

      if (p === '/api/ring' && req.method === 'POST') {
        if (!isAdmin) return json(res, 403, { error: 'admin only' });
        const delivered = sendRing(effectiveDevice);
        return json(res, 200, { ok: true, delivered });
      }

      if (p === '/api/devices/rotate-key' && req.method === 'POST') {
        if (!isAdmin) return json(res, 403, { error: 'admin only' });
        const b = await body(req);
        const d = q.getDevice.get(b.id);
        if (!d) return json(res, 404, { error: 'not found' });
        const key = newKey();
        db.prepare('UPDATE devices SET key_hash=? WHERE id=?').run(sha256(key), b.id);
        return json(res, 200, { key });
      }

      if (p === '/api/devices/delete' && req.method === 'POST') {
        if (!isAdmin) return json(res, 403, { error: 'admin only' });
        const b = await body(req);
        q.deletePointsFor.run(b.id); q.deleteGeofencesFor.run(b.id); q.deleteDevice.run(b.id);
        lastStoredByDevice.delete(b.id);
        return json(res, 200, { ok: true });
      }

      if (!effectiveDevice) return json(res, 400, { error: 'device required' });
      if (!isAdmin && scopedDevice !== effectiveDevice) return json(res, 403, { error: 'forbidden' });

      if (p === '/api/last') {
        const row = q.lastPoint.get(effectiveDevice);
        return json(res, 200, { last: row ? rowToPoint(row) : null });
      }

      if (p === '/api/history') {
        const from = +url.searchParams.get('from') || 0;
        const to = +url.searchParams.get('to') || Date.now() + 1;
        const limit = Math.min(+url.searchParams.get('limit') || 5000, 20000);
        const rows = q.historyPoints.all(effectiveDevice, from, to, limit);
        return json(res, 200, { points: rows.map(rowToPoint) });
      }

      if (p === '/api/gpx') {
        const from = +url.searchParams.get('from') || 0;
        const to = +url.searchParams.get('to') || Date.now() + 1;
        const rows = q.allPointsRange.all(effectiveDevice, from, to);
        const trk = rows.map(x => `<trkpt lat="${x.lat}" lon="${x.lng}">${x.alt != null ? `<ele>${x.alt}</ele>` : ''}<time>${new Date(x.ts).toISOString()}</time></trkpt>`).join('');
        res.writeHead(200, { 'Content-Type': 'application/gpx+xml', 'Content-Disposition': 'attachment; filename="voltpulse-track.gpx"' });
        return res.end(`<?xml version="1.0" encoding="UTF-8"?><gpx version="1.1" creator="VoltPulse" xmlns="http://www.topografix.com/GPX/1/1"><trk><name>VoltPulse</name><trkseg>${trk}</trkseg></trk></gpx>`);
      }

      if (p === '/api/stats') {
        const range = Math.min(+url.searchParams.get('range') || 7 * 86400000, 90 * 86400000);
        return json(res, 200, computeStats(effectiveDevice, Date.now() - range, Date.now() + 1));
      }

      if (p === '/api/events') {
        return json(res, 200, { events: q.listEvents.all(effectiveDevice, 50) });
      }

      if (p === '/api/geofences' && req.method === 'GET') {
        return json(res, 200, { geofences: q.listGeofences.all(effectiveDevice) });
      }
      if (p === '/api/geofences' && req.method === 'POST') {
        if (!isAdmin) return json(res, 403, { error: 'admin only' });
        const b = await body(req);
        const id = newId();
        q.insertGeofence.run(id, effectiveDevice, (b.name || 'Zone').slice(0, 40), +b.lat, +b.lng, Math.max(20, +b.radius || 100), Date.now());
        return json(res, 200, { ok: true, id });
      }
      if (p === '/api/geofences' && req.method === 'DELETE') {
        if (!isAdmin) return json(res, 403, { error: 'admin only' });
        const b = await body(req);
        q.deleteGeofence.run(b.id, effectiveDevice);
        return json(res, 200, { ok: true });
      }

      if (p === '/api/stream') {
        res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache, no-transform', 'Connection': 'keep-alive', 'X-Accel-Buffering': 'no' });
        const last = q.lastPoint.get(effectiveDevice);
        res.write(`event: hello\ndata: ${JSON.stringify({ last: last ? rowToPoint(last) : null })}\n\n`);
        const key = isAdmin && !deviceParam ? '*' : effectiveDevice;
        if (!clients.has(key)) clients.set(key, new Set());
        clients.get(key).add(res);
        req.on('close', () => clients.get(key)?.delete(res));
        return;
      }

      if (p === '/api/share' && req.method === 'POST') {
        if (!isAdmin) return json(res, 403, { error: 'admin only' });
        const b = await body(req);
        const hours = Math.min(Math.max(+b.hours || 24, 1), 24 * 30);
        const tok = sign({ role: 'share', deviceId: effectiveDevice, exp: Date.now() + hours * 3600000 });
        const origin = `${isHttps(req) ? 'https' : 'http'}://${req.headers.host}`;
        return json(res, 200, { url: `${origin}/?t=${tok}`, hours });
      }

      if (p === '/api/history' && req.method === 'DELETE') {
        if (!isAdmin) return json(res, 403, { error: 'admin only' });
        q.clearHistory.run(effectiveDevice);
        lastStoredByDevice.delete(effectiveDevice);
        return json(res, 200, { ok: true });
      }

      return json(res, 404, { error: 'not found' });
    }

    // ---- static (clean routes) ----
    if (p === '/' || p === '/index.html' || p === '/admin') return serveStatic(res, 'index.html');
    if (p === '/track' || p === '/track.html') return serveStatic(res, 'track.html');
    if (['/manifest.webmanifest', '/sw.js', '/icon.svg', '/icons.js'].includes(p)) return serveStatic(res, p.slice(1));
    res.writeHead(404); res.end('Not found');
  } catch (e) {
    if (!res.headersSent) json(res, 400, { error: 'bad request' });
  }
});

server.listen(PORT, () => console.log(`VoltPulse running on :${PORT}`));
