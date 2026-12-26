'use strict';
/**
 * VoltPulse server - zero external dependencies (Node 22+, uses built-in node:sqlite)
 * Multi-device location tracking: admin dashboard + per-device tracker keys + share links.
 */
const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { exec } = require('child_process');
const { promisify } = require('util');
const execAsync = promisify(exec);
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
const snapshot = require('./snapshot');
const DB_FILE = path.join(DATA_DIR, 'voltpulse.db');
const restored = snapshot.restore(DB_FILE);
const db = new DatabaseSync(DB_FILE);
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
  CREATE TABLE IF NOT EXISTS users (
    id TEXT PRIMARY KEY,
    email TEXT NOT NULL UNIQUE,
    name TEXT,
    password_hash TEXT,
    google_sub TEXT UNIQUE,
    role TEXT NOT NULL DEFAULT 'user',
    premium INTEGER NOT NULL DEFAULT 0,
    banned INTEGER NOT NULL DEFAULT 0,
    created_at INTEGER NOT NULL
  );
  CREATE TABLE IF NOT EXISTS ads (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL,
    title TEXT NOT NULL,
    body TEXT NOT NULL,
    link TEXT,
    status TEXT NOT NULL DEFAULT 'pending_payment',
    fee_paid INTEGER NOT NULL DEFAULT 0,
    payment_claimed INTEGER NOT NULL DEFAULT 0,
    paid_note TEXT,
    reject_reason TEXT,
    created_at INTEGER NOT NULL,
    approved_at INTEGER,
    expires_at INTEGER
  );
`);
// ---------- migration: devices gain an owner ----------
{
  const cols = db.prepare("PRAGMA table_info(devices)").all().map(c => c.name);
  if (!cols.includes('user_id')) db.exec('ALTER TABLE devices ADD COLUMN user_id TEXT');
}
// ---------- migration: users gain a WhatsApp SOS link ----------
{
  const cols = db.prepare("PRAGMA table_info(users)").all().map(c => c.name);
  if (!cols.includes('wa_phone')) db.exec('ALTER TABLE users ADD COLUMN wa_phone TEXT');
  if (!cols.includes('wa_contact')) db.exec('ALTER TABLE users ADD COLUMN wa_contact TEXT');
}
// ---------- password hashing (built-in scrypt, zero deps) ----------
const hashPassword = pw => {
  const salt = crypto.randomBytes(16).toString('hex');
  const hash = crypto.scryptSync(String(pw), salt, 64).toString('hex');
  return `${salt}:${hash}`;
};
const verifyPassword = (pw, stored) => {
  if (!stored || !stored.includes(':')) return false;
  const [salt, hash] = stored.split(':');
  const check = crypto.scryptSync(String(pw), salt, 64).toString('hex');
  return check.length === hash.length && crypto.timingSafeEqual(Buffer.from(check), Buffer.from(hash));
};
const ADMIN_EMAIL = (process.env.ADMIN_EMAIL || 'odunayoayinla23@gmail.com').toLowerCase();

// Bump these whenever a new Android build is published, so installed apps can prompt
// their own user to update. versionCode must match android/app/build.gradle's versionCode.
const APP_LATEST = {
  versionCode: 9,
  versionName: '1.5.2',
  apkUrl: 'https://github.com/VoltageTech011/VoltPulse/releases/download/tracker-latest/app-debug.apk',
  notes: 'The server URL on the home screen is now a tap-to-open button instead of an editable ' +
    'text field (there is only ever one server, so there was nothing to type).'
};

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
  listDevicesByUser: db.prepare('SELECT id,name,color,icon,speed_alert_kmh,low_batt_pct,created_at FROM devices WHERE user_id=? ORDER BY created_at ASC'),
  insertDeviceOwned: db.prepare('INSERT INTO devices (id,name,key_hash,color,icon,speed_alert_kmh,low_batt_pct,created_at,user_id) VALUES (?,?,?,?,?,?,?,?,?)'),

  getUserByEmail: db.prepare('SELECT * FROM users WHERE email=?'),
  getUserByGoogleSub: db.prepare('SELECT * FROM users WHERE google_sub=?'),
  getUserById: db.prepare('SELECT * FROM users WHERE id=?'),
  insertUser: db.prepare('INSERT INTO users (id,email,name,password_hash,google_sub,role,premium,banned,created_at) VALUES (?,?,?,?,?,?,?,?,?)'),
  listUsersWithDeviceCount: db.prepare(`
    SELECT u.id,u.email,u.name,u.role,u.premium,u.banned,u.created_at,
      (SELECT COUNT(*) FROM devices d WHERE d.user_id=u.id) AS device_count
    FROM users u ORDER BY u.created_at ASC`),
  setUserPremium: db.prepare('UPDATE users SET premium=? WHERE id=?'),
  setUserBanned: db.prepare('UPDATE users SET banned=? WHERE id=?'),
  setUserWaPhone: db.prepare('UPDATE users SET wa_phone=? WHERE id=?'),
  setUserWaContact: db.prepare('UPDATE users SET wa_contact=? WHERE id=?'),

  insertAd: db.prepare('INSERT INTO ads (id,user_id,title,body,link,status,fee_paid,created_at,approved_at,expires_at) VALUES (?,?,?,?,?,?,?,?,?,?)'),
  getAd: db.prepare('SELECT * FROM ads WHERE id=?'),
  listAdsByUser: db.prepare('SELECT * FROM ads WHERE user_id=? ORDER BY created_at DESC'),
  listActiveAds: db.prepare("SELECT id,title,body,link,expires_at FROM ads WHERE status='approved' AND expires_at > ? ORDER BY approved_at DESC LIMIT 20"),
  listPendingAds: db.prepare(`
    SELECT ads.*, users.email AS user_email FROM ads JOIN users ON users.id = ads.user_id
    WHERE ads.payment_claimed=1 AND ads.status='pending_payment' ORDER BY ads.created_at ASC`),
  markAdPaid: db.prepare('UPDATE ads SET payment_claimed=1, paid_note=? WHERE id=?'),
  approveAd: db.prepare('UPDATE ads SET status=?, approved_at=?, expires_at=? WHERE id=?'),
  rejectAd: db.prepare('UPDATE ads SET status=?, reject_reason=? WHERE id=?'),
};

// ---------- crypto helpers ----------
const sha256 = s => crypto.createHash('sha256').update(String(s)).digest('hex');
// Voltage (the owner's WhatsApp assistant) keeps the location of one linked phone.
// Nothing about any other device leaves this server: Voltage is first asked whether it
// knows the key's fingerprint, and only that phone's positions are passed on.
const VOLTAGE_URL = (process.env.VOLTAGE_URL || 'https://voltage-v1.onrender.com').replace(/\/$/, '');
const voltageLinks = new Map(); // fingerprint -> { linked, until, sent }
async function forwardToVoltage(key, point, sos) {
  try {
    if (!String(key).startsWith('vp_') || !point) return;
    const hash = crypto.createHash('sha256').update(String(key)).digest('hex');
    let link = voltageLinks.get(hash);
    if (!link || link.until < Date.now()) {
      const answer = await fetch(`${VOLTAGE_URL}/api/phone/linked?h=${hash}`, { signal: AbortSignal.timeout(70000) });
      if (!answer.ok) return;
      const linked = !!(await answer.json()).linked;
      link = { linked, until: Date.now() + (linked ? 300000 : 60000), sent: link?.sent || 0 };
      if (voltageLinks.size > 1000) voltageLinks.clear();
      voltageLinks.set(hash, link);
    }
    if (!link.linked || (!sos && Date.now() - link.sent < 30000)) return;
    link.sent = Date.now();
    const { lat, lng, ts, acc, batt } = point;
    await fetch(`${VOLTAGE_URL}/api/phone`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', 'x-device-key': key },
      body: JSON.stringify({ lat, lng, ts, acc, batt, sos }), signal: AbortSignal.timeout(70000)
    });
  } catch (error) {
    console.warn('[voltage] could not pass on a position:', error.message);
  }
}

function findDeviceByKey(key) {
  if (!key) return null;
  const keyHash = sha256(key);
  const devices = q.listDevices.all();
  for (const d of devices) { const full = q.getDevice.get(d.id); if (full && safeEq(full.key_hash, keyHash)) return full; }
  return null;
}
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

// ---------- bootstrap a site-admin account from ADMIN_PASSWORD so existing access keeps working ----------
{
  const existing = q.getUserByEmail.get(ADMIN_EMAIL);
  if (!existing) {
    const id = newId();
    q.insertUser.run(id, ADMIN_EMAIL, 'Admin', hashPassword(ADMIN_PASSWORD), null, 'admin', 1, 0, Date.now());
    db.prepare('UPDATE devices SET user_id=? WHERE user_id IS NULL').run(id);
  } else if (existing.role !== 'admin') {
    db.prepare('UPDATE users SET role=? WHERE id=?').run('admin', existing.id);
  }
}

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
const clients = new Map(); // deviceId -> Set(res); a userId key = that account listening to all of their devices
function broadcast(deviceId, event, data, ownerId) {
  const msg = `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`;
  for (const key of ownerId ? [deviceId, ownerId] : [deviceId]) {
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
  for (const set of waClients.values()) for (const c of set) c.write(': ping\n\n');
}, 20000);

// ---------- WhatsApp SOS (via Baileys) ----------
// Best-effort and fully optional: if the @whiskeysockets/baileys package isn't installed, or a
// socket fails to connect, every function below degrades to a no-op rather than crashing the
// server — the rest of VoltPulse (tracking, the dashboard, AI) never depends on this working.
// Each account's own auth session lives under DATA_DIR/wa-auth/<userId>, which persists across
// idle sleep/wake on Render's free tier but is wiped on a fresh deploy (new container) — that just
// means a re-scan of the QR code next time, same tradeoff as everything else under DATA_DIR.
const waClients = new Map();   // userId -> Set(res), a dedicated SSE channel for QR/status updates
const waSocks = new Map();     // userId -> { sock, status: 'connecting'|'connected'|'disconnected', phone }
const WA_AUTH_ROOT = path.join(DATA_DIR, 'wa-auth');
let waLibPromise = null;
// This service's Render build step doesn't run `npm install` (the core server is deliberately
// zero-dependency). Rather than require a dashboard change, install this one optional dependency
// lazily, the first time someone actually tries to use WhatsApp SOS — it lands in this app's own
// folder, survives idle sleep/wake same as everything else under here, and just needs reinstalling
// after a fresh deploy (same tradeoff as the rest of what's local to this container).
async function ensureBaileysInstalled() {
  try { require.resolve('@whiskeysockets/baileys'); return true; } catch (_) {}
  try {
    console.log('WhatsApp SOS: installing @whiskeysockets/baileys (first use since this container started)...');
    await execAsync('npm install @whiskeysockets/baileys@^6.7.9 --no-save --no-audit --no-fund --omit=dev', { cwd: __dirname, timeout: 120000 });
    return true;
  } catch (e) {
    console.error('WhatsApp SOS: could not install @whiskeysockets/baileys at runtime —', e.message);
    return false;
  }
}
function loadWaLib() {
  if (!waLibPromise) {
    waLibPromise = ensureBaileysInstalled().then(ok => {
      if (!ok) return null;
      return import('@whiskeysockets/baileys').then(mod => {
        const makeWASocket = mod.makeWASocket || mod.default;
        if (typeof makeWASocket !== 'function') throw new Error('unexpected baileys export shape');
        return { makeWASocket, useMultiFileAuthState: mod.useMultiFileAuthState, DisconnectReason: mod.DisconnectReason };
      });
    }).catch(e => {
      console.error('WhatsApp SOS unavailable (baileys failed to load):', e.message);
      return null;
    });
  }
  return waLibPromise;
}
function silentLogger() {
  const noop = () => {};
  const l = { trace: noop, debug: noop, info: noop, warn: noop, error: noop, fatal: noop, level: 'silent' };
  l.child = () => silentLogger();
  return l;
}
function waBroadcast(userId, event, data) {
  const set = waClients.get(userId);
  if (!set) return;
  const msg = `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`;
  for (const c of set) c.write(msg);
}
function waStatus(userId) {
  const s = waSocks.get(userId);
  return s ? { status: s.status, phone: s.phone || null } : { status: 'disconnected', phone: null };
}
async function startWaSock(userId) {
  const lib = await loadWaLib();
  if (!lib) { waBroadcast(userId, 'wa_status', { status: 'unavailable', phone: null }); return; }
  const existing = waSocks.get(userId);
  if (existing && (existing.status === 'connecting' || existing.status === 'connected')) return;
  const entry = { sock: null, status: 'connecting', phone: null };
  waSocks.set(userId, entry);
  waBroadcast(userId, 'wa_status', { status: 'connecting', phone: null });
  try {
    const authDir = path.join(WA_AUTH_ROOT, userId);
    fs.mkdirSync(authDir, { recursive: true });
    const { state, saveCreds } = await lib.useMultiFileAuthState(authDir);
    const sock = lib.makeWASocket({ auth: state, logger: silentLogger(), printQRInTerminal: false });
    entry.sock = sock;
    sock.ev.on('creds.update', saveCreds);
    sock.ev.on('connection.update', (u) => {
      if (u.qr) waBroadcast(userId, 'wa_qr', { qr: u.qr });
      if (u.connection === 'open') {
        entry.status = 'connected';
        entry.phone = (sock.user && sock.user.id ? sock.user.id.split(':')[0].split('@')[0] : null);
        q.setUserWaPhone.run(entry.phone, userId);
        waBroadcast(userId, 'wa_status', { status: 'connected', phone: entry.phone });
      } else if (u.connection === 'close') {
        const code = u.lastDisconnect?.error?.output?.statusCode;
        const loggedOut = lib.DisconnectReason && code === lib.DisconnectReason.loggedOut;
        entry.status = 'disconnected';
        waBroadcast(userId, 'wa_status', { status: 'disconnected', phone: entry.phone });
        if (loggedOut) {
          waSocks.delete(userId);
          q.setUserWaPhone.run(null, userId);
          fs.rmSync(authDir, { recursive: true, force: true });
        } else {
          // transient drop (network blip, server woke from idle) — reconnect quietly in the background
          waSocks.delete(userId);
          setTimeout(() => { startWaSock(userId).catch(() => {}); }, 4000);
        }
      }
    });
  } catch (e) {
    console.error('WhatsApp connect failed for', userId, e.message);
    entry.status = 'disconnected';
    waBroadcast(userId, 'wa_status', { status: 'disconnected', phone: null });
  }
}
function stopWaSock(userId) {
  const entry = waSocks.get(userId);
  try { entry?.sock?.logout?.(); } catch (_) {}
  try { entry?.sock?.end?.(new Error('user disconnected')); } catch (_) {}
  waSocks.delete(userId);
  q.setUserWaPhone.run(null, userId);
  fs.rmSync(path.join(WA_AUTH_ROOT, userId), { recursive: true, force: true });
  waBroadcast(userId, 'wa_status', { status: 'disconnected', phone: null });
}
async function sendWaAlert(userId, deviceName, point) {
  try {
    const u = q.getUserById.get(userId);
    if (!u || !u.wa_contact) return;
    const entry = waSocks.get(userId);
    if (!entry || entry.status !== 'connected' || !entry.sock) return;
    const jid = `${u.wa_contact}@s.whatsapp.net`;
    const mapsUrl = point ? `https://maps.google.com/?q=${point.lat},${point.lng}` : null;
    const text = `\u{1F6A8} SOS from ${deviceName} via VoltPulse` + (mapsUrl ? `\n${mapsUrl}` : '\n(no location fix yet)');
    await entry.sock.sendMessage(jid, { text });
    if (point) await entry.sock.sendMessage(jid, { location: { degreesLatitude: point.lat, degreesLongitude: point.lng } });
  } catch (e) {
    console.error('WhatsApp SOS send failed:', e.message);
  }
}
// Reconnect any account that was previously linked (its auth folder survived an idle sleep/wake).
try {
  if (fs.existsSync(WA_AUTH_ROOT)) {
    for (const userId of fs.readdirSync(WA_AUTH_ROOT)) {
      startWaSock(userId).catch(() => {});
    }
  }
} catch (_) {}

// ---------- geofence state (in-memory, resets on restart) ----------
const geoState = new Map(); // `${deviceId}:${geofenceId}` -> boolean inside

function checkGeofences(deviceId, p, dev) {
  const fences = q.listGeofences.all(deviceId);
  for (const f of fences) {
    const inside = dist({ lat: f.lat, lng: f.lng }, p) <= f.radius;
    const key = deviceId + ':' + f.id;
    const was = geoState.get(key);
    if (was !== undefined && was !== inside) {
      const msg = `${inside ? 'Entered' : 'Left'} "${f.name}"`;
      q.insertEvent.run(deviceId, inside ? 'enter' : 'exit', msg, p.ts);
      broadcast(deviceId, 'alert', { deviceId, message: msg, ts: p.ts }, dev.user_id);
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
      broadcast(deviceId, 'alert', { deviceId, message: msg, ts: p.ts }, dev.user_id);
    }
    battState.set(deviceId, below);
  }
  if (p.spd != null && dev.speed_alert_kmh) {
    const kmh = p.spd * 3.6;
    const last = lastSpeedAlert.get(deviceId) || 0;
    if (kmh > dev.speed_alert_kmh && p.ts - last > 120000) {
      const msg = `Speed alert: ${Math.round(kmh)} km/h`;
      q.insertEvent.run(deviceId, 'speed', msg, p.ts);
      broadcast(deviceId, 'alert', { deviceId, message: msg, ts: p.ts }, dev.user_id);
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
// ---------- lightweight AI: rule-based anomaly detection (in-memory, best-effort, resets on restart) ----------
const hourHistogram = new Map(); // deviceId -> [24 counts]
const totalPointsSeen = new Map(); // deviceId -> count
function checkAnomaly(deviceId, p, prev, dev) {
  const hour = new Date(p.ts).getHours();
  let hist = hourHistogram.get(deviceId);
  if (!hist) { hist = new Array(24).fill(0); hourHistogram.set(deviceId, hist); }
  const total = totalPointsSeen.get(deviceId) || 0;

  if (prev) {
    const dtSec = Math.max(1, (p.ts - prev.ts) / 1000);
    const metersMoved = dist(prev, p);
    const impliedKmh = (metersMoved / dtSec) * 3.6;
    if (impliedKmh > 400 && metersMoved > 500) {
      const msg = `Unusual jump detected (~${Math.round(impliedKmh)} km/h implied between fixes)`;
      q.insertEvent.run(deviceId, 'anomaly', msg, p.ts);
      broadcast(deviceId, 'alert', { deviceId, message: msg, ts: p.ts }, dev.user_id);
    }
  }
  const moving = prev ? dist(prev, p) > 50 : false;
  if (moving && total > 300 && hist[hour] === 0) {
    const msg = `Unusual activity at ${String(hour).padStart(2, '0')}:00 — this device has never moved at this hour before`;
    q.insertEvent.run(deviceId, 'anomaly', msg, p.ts);
    broadcast(deviceId, 'alert', { deviceId, message: msg, ts: p.ts }, dev.user_id);
  }
  hist[hour]++;
  totalPointsSeen.set(deviceId, total + 1);
}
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
      checkGeofences(deviceId, p, dev);
      checkAlerts(deviceId, p, dev);
      checkAnomaly(deviceId, p, prev, dev);
    }
    broadcast(deviceId, 'point', { deviceId, ...p, chg: p.chg == null ? null : !!p.chg }, dev.user_id);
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

// ---------- AI: rule-based plain-English daily summary (no API key needed) ----------
function aiDailySummary(deviceId, dayStr) {
  const day = /^\d{4}-\d{2}-\d{2}$/.test(dayStr || '') ? dayStr : new Date().toISOString().slice(0, 10);
  const from = new Date(day + 'T00:00:00Z').getTime();
  const to = from + 86400000;
  const pts = q.allPointsRange.all(deviceId, from, to);
  if (pts.length < 2) return { day, summary: pts.length ? 'Only one location fix was logged this day — not enough data for a summary.' : 'No location data was logged on this day.', stats: null };

  let distance = 0, maxSpeed = 0;
  for (let i = 1; i < pts.length; i++) { distance += dist(pts[i - 1], pts[i]); if (pts[i].spd) maxSpeed = Math.max(maxSpeed, pts[i].spd); }
  const km = distance / 1000;

  // simple dwell-cluster detection: bucket points to a ~100m grid, find the bucket with the most time coverage
  const bucketOf = p => `${Math.round(p.lat * 1000)}:${Math.round(p.lng * 1000)}`;
  const dwell = new Map();
  for (let i = 0; i < pts.length - 1; i++) {
    const b = bucketOf(pts[i]);
    dwell.set(b, (dwell.get(b) || 0) + (pts[i + 1].ts - pts[i].ts));
  }
  let topBucket = null, topMs = 0;
  for (const [b, ms] of dwell) if (ms > topMs) { topMs = ms; topBucket = b; }
  const dwellHours = topMs / 3600000;

  const startT = new Date(pts[0].ts).toISOString().slice(11, 16);
  const endT = new Date(pts[pts.length - 1].ts).toISOString().slice(11, 16);
  const battStart = pts[0].batt, battEnd = pts[pts.length - 1].batt;
  const battDrop = (battStart != null && battEnd != null) ? battStart - battEnd : null;

  const parts = [];
  parts.push(km >= 0.1
    ? `Moved about ${km.toFixed(1)} km between ${startT} and ${endT} UTC.`
    : `Stayed essentially in one place between ${startT} and ${endT} UTC.`);
  if (maxSpeed * 3.6 >= 15) parts.push(`Reached a top speed of ${Math.round(maxSpeed * 3.6)} km/h.`);
  if (topBucket && dwellHours >= 1) parts.push(`Spent roughly ${dwellHours.toFixed(1)}h at one main spot.`);
  if (battDrop != null && battDrop > 0) parts.push(`Battery dropped ${battDrop}% over the day.`);

  return { day, summary: parts.join(' '), stats: { distanceKm: +km.toFixed(2), maxSpeedKmh: +(maxSpeed * 3.6).toFixed(1), dwellHours: +dwellHours.toFixed(1), points: pts.length, battDrop } };
}

// ---------- AI: optional LLM chat ----------
// Uses GROQ_API_KEY if set (free tier, OpenAI-compatible endpoint), otherwise falls back to
// ANTHROPIC_API_KEY if that's set instead. Neither is required for the app to work — without
// either, aiDailySummary()'s rule-based summary above still works fine.
const SYSTEM_PROMPT = 'You are VoltPulse’s on-device location assistant. Answer the question ONLY using the JSON location data provided below — never invent places, times or events that are not in it. If the data does not contain the answer, say so plainly. Keep answers short and conversational.\n\nDATA:\n';

async function aiChat(deviceId, question) {
  if (!question) return { ok: false, message: 'Ask a question about this device’s recent activity.' };
  const groqKey = process.env.GROQ_API_KEY;
  const anthropicKey = process.env.ANTHROPIC_API_KEY;
  if (!groqKey && !anthropicKey) {
    return { ok: false, message: 'AI chat isn’t configured yet — add a (free) GROQ_API_KEY, or an ANTHROPIC_API_KEY, environment variable in Render to turn this on.' };
  }

  const since = Date.now() - 7 * 86400000;
  const pts = q.allPointsRange.all(deviceId, since, Date.now() + 1).slice(-500);
  const events = q.listEvents.all(deviceId, 20);
  const stats = computeStats(deviceId, since, Date.now() + 1);
  const context = {
    statsLast7Days: stats,
    recentEvents: events.map(e => ({ type: e.type, message: e.message, at: new Date(e.ts).toISOString() })),
    recentFixes: pts.slice(-50).map(p => ({ lat: +p.lat.toFixed(4), lng: +p.lng.toFixed(4), at: new Date(p.ts).toISOString(), speedKmh: p.spd != null ? +(p.spd * 3.6).toFixed(1) : null, battery: p.batt })),
  };

  if (groqKey) {
    try {
      const r = await fetch('https://api.groq.com/openai/v1/chat/completions', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + groqKey },
        body: JSON.stringify({
          model: 'llama-3.3-70b-versatile',
          max_tokens: 400,
          messages: [
            { role: 'system', content: SYSTEM_PROMPT + JSON.stringify(context) },
            { role: 'user', content: question },
          ],
        }),
      });
      if (!r.ok) return { ok: false, message: `AI chat request failed (HTTP ${r.status}).` };
      const data = await r.json();
      const text = (data.choices && data.choices[0] && data.choices[0].message && data.choices[0].message.content || '').trim();
      return { ok: true, answer: text || 'No answer was returned.' };
    } catch (e) {
      return { ok: false, message: 'AI chat request failed: ' + e.message };
    }
  }

  try {
    const r = await fetch('https://api.anthropic.com/v1/messages', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'x-api-key': anthropicKey, 'anthropic-version': '2023-06-01' },
      body: JSON.stringify({
        model: 'claude-haiku-4-5',
        max_tokens: 400,
        system: SYSTEM_PROMPT + JSON.stringify(context),
        messages: [{ role: 'user', content: question }],
      }),
    });
    if (!r.ok) return { ok: false, message: `AI chat request failed (HTTP ${r.status}).` };
    const data = await r.json();
    const text = (data.content || []).map(c => c.text || '').join('').trim();
    return { ok: true, answer: text || 'No answer was returned.' };
  } catch (e) {
    return { ok: false, message: 'AI chat request failed: ' + e.message };
  }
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
    if (p === '/api/config') return json(res, 200, { googleClientId: process.env.GOOGLE_CLIENT_ID || null });
    if (p === '/api/app/version') return json(res, 200, APP_LATEST);
    if (p === '/api/speedtest') {
      // A fixed-size public blob the app can time-download to estimate throughput. Not sensitive,
      // not personal — just enough bytes to measure a connection.
      const buf = crypto.randomBytes(262144);
      res.writeHead(200, { 'Content-Type': 'application/octet-stream', 'Cache-Control': 'no-store' });
      return res.end(buf);
    }

    // ---- tracker ingest (device pushes its own location) ----
    if (p === '/api/ping' && req.method === 'POST') {
      const key = req.headers['x-device-key'] || '';
      const keyHash = sha256(key);
      const devices = q.listDevices.all();
      let dev = null;
      for (const d of devices) { const full = q.getDevice.get(d.id); if (full && safeEq(full.key_hash, keyHash)) { dev = full; break; } }
      const b = await body(req);
      const list = Array.isArray(b.points) ? b.points.slice(0, 200) : [b];
      // Passed on even if this server has restarted and forgotten the device.
      forwardToVoltage(key, list[list.length - 1], b.sos === true);
      if (!dev) return json(res, 401, { error: 'bad device key' });
      const n = ingest(dev, list);
      if (b.sos === true) {
        const ts = Date.now();
        q.insertEvent.run(dev.id, 'sos', 'SOS triggered from the tracker', ts);
        broadcast(dev.id, 'alert', { deviceId: dev.id, message: 'SOS triggered', ts, urgent: true }, dev.user_id);
        if (dev.user_id) {
          const point = lastStoredByDevice.get(dev.id) || null;
          sendWaAlert(dev.user_id, dev.name, point).catch(() => {});
        }
      }
      return json(res, 200, { ok: true, n, device: dev.name });
    }

    // ---- device-key-scoped read access (for the Android app's own in-app features) ----
    // A device key already fully authorizes acting as that device (it can push fake location
    // data under /api/ping), so letting the same key read that SAME device's own stats/history/
    // AI summary back is not a new trust boundary — it's strictly less than what the key can
    // already do, and it never exposes any OTHER device's data.
    if (p === '/api/device/stats') {
      const dev = findDeviceByKey(url.searchParams.get('key') || '');
      if (!dev) return json(res, 401, { error: 'bad device key' });
      const range = Math.min(+url.searchParams.get('range') || 7 * 86400000, 90 * 86400000);
      return json(res, 200, computeStats(dev.id, Date.now() - range, Date.now() + 1));
    }
    if (p === '/api/device/events') {
      const dev = findDeviceByKey(url.searchParams.get('key') || '');
      if (!dev) return json(res, 401, { error: 'bad device key' });
      return json(res, 200, { events: q.listEvents.all(dev.id, 20) });
    }
    if (p === '/api/device/summary') {
      const dev = findDeviceByKey(url.searchParams.get('key') || '');
      if (!dev) return json(res, 401, { error: 'bad device key' });
      return json(res, 200, aiDailySummary(dev.id, url.searchParams.get('day')));
    }
    if (p === '/api/device/chat' && req.method === 'POST') {
      const b = await body(req);
      const dev = findDeviceByKey((b.key || '').toString());
      if (!dev) return json(res, 401, { error: 'bad device key' });
      const answer = await aiChat(dev.id, (b.question || '').toString().slice(0, 500));
      return json(res, 200, answer);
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
      const at = url.searchParams;
      const stamp = Number(at.get('timestamp'));
      forwardToVoltage(key, { lat: at.get('lat'), lng: at.get('lon'), ts: stamp ? (stamp < 1e12 ? stamp * 1000 : stamp) : Date.now(), acc: at.get('accuracy'), batt: at.get('batt') }, false);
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

    // ---- accounts: register / login / Google sign-in ----
    if (p === '/api/auth/register' && req.method === 'POST') {
      const ip = ipOf(req);
      if (limited(ip)) return json(res, 429, { error: 'Too many attempts. Try again in 10 minutes.' });
      const b = await body(req);
      const email = (b.email || '').toString().trim().toLowerCase();
      const pw = (b.password || '').toString();
      if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) return json(res, 400, { error: 'Enter a valid email' });
      if (pw.length < 8) return json(res, 400, { error: 'Password must be at least 8 characters' });
      if (q.getUserByEmail.get(email)) return json(res, 409, { error: 'An account with that email already exists' });
      const id = newId();
      q.insertUser.run(id, email, (b.name || '').toString().slice(0, 60) || null, hashPassword(pw), null, 'user', 0, 0, Date.now());
      const tok = sign({ role: 'user', userId: id, exp: Date.now() + 30 * 86400000 });
      res.setHeader('Set-Cookie', `vp=${tok}; HttpOnly; SameSite=Lax; Path=/; Max-Age=2592000${isHttps(req) ? '; Secure' : ''}`);
      return json(res, 200, { ok: true });
    }
    if (p === '/api/auth/login' && req.method === 'POST') {
      const ip = ipOf(req);
      if (limited(ip)) return json(res, 429, { error: 'Too many attempts. Try again in 10 minutes.' });
      const b = await body(req);
      const email = (b.email || '').toString().trim().toLowerCase();
      const u = q.getUserByEmail.get(email);
      if (!u || !verifyPassword(b.password || '', u.password_hash)) return json(res, 401, { error: 'Wrong email or password' });
      if (u.banned) return json(res, 403, { error: 'This account has been suspended.' });
      const tok = sign({ role: 'user', userId: u.id, exp: Date.now() + 30 * 86400000 });
      res.setHeader('Set-Cookie', `vp=${tok}; HttpOnly; SameSite=Lax; Path=/; Max-Age=2592000${isHttps(req) ? '; Secure' : ''}`);
      return json(res, 200, { ok: true });
    }
    if (p === '/api/auth/google' && req.method === 'POST') {
      const clientId = process.env.GOOGLE_CLIENT_ID;
      if (!clientId) return json(res, 501, { error: 'Google sign-in is not configured on this server yet.' });
      const b = await body(req);
      let info;
      try {
        const r = await fetch(`https://oauth2.googleapis.com/tokeninfo?id_token=${encodeURIComponent(b.idToken || '')}`);
        if (!r.ok) throw new Error('bad token');
        info = await r.json();
      } catch { return json(res, 401, { error: 'Could not verify Google sign-in' }); }
      if (info.aud !== clientId) return json(res, 401, { error: 'Google sign-in was issued for a different app' });
      const sub = info.sub, email = (info.email || '').toLowerCase();
      let u = q.getUserByGoogleSub.get(sub) || (email && q.getUserByEmail.get(email));
      if (!u) {
        const id = newId();
        q.insertUser.run(id, email || `${sub}@google.local`, info.name || null, null, sub, 'user', 0, 0, Date.now());
        u = q.getUserById.get(id);
      } else if (!u.google_sub) {
        db.prepare('UPDATE users SET google_sub=? WHERE id=?').run(sub, u.id);
      }
      if (u.banned) return json(res, 403, { error: 'This account has been suspended.' });
      const tok = sign({ role: 'user', userId: u.id, exp: Date.now() + 30 * 86400000 });
      res.setHeader('Set-Cookie', `vp=${tok}; HttpOnly; SameSite=Lax; Path=/; Max-Age=2592000${isHttps(req) ? '; Secure' : ''}`);
      return json(res, 200, { ok: true });
    }
    // deprecated: logs into the bootstrap site-admin account directly with ADMIN_PASSWORD
    if (p === '/api/login' && req.method === 'POST') {
      const ip = ipOf(req);
      if (limited(ip)) return json(res, 429, { error: 'Too many attempts. Try again in 10 minutes.' });
      const b = await body(req);
      if (!safeEq(b.password || '', ADMIN_PASSWORD)) return json(res, 401, { error: 'Wrong password' });
      const admin = q.getUserByEmail.get(ADMIN_EMAIL);
      const tok = sign({ role: 'user', userId: admin.id, exp: Date.now() + 30 * 86400000 });
      res.setHeader('Set-Cookie', `vp=${tok}; HttpOnly; SameSite=Lax; Path=/; Max-Age=2592000${isHttps(req) ? '; Secure' : ''}`);
      return json(res, 200, { ok: true });
    }
    if (p === '/api/logout') {
      res.setHeader('Set-Cookie', 'vp=; HttpOnly; Path=/; Max-Age=0');
      return json(res, 200, { ok: true });
    }
    if (p === '/api/ads/active' && req.method === 'GET') {
      return json(res, 200, { ads: q.listActiveAds.all(Date.now()) });
    }

    // ---- everything below requires a session (an account, or a device-scoped share link) ----
    if (p.startsWith('/api/')) {
      const sess = sessionOf(req, url);
      if (!sess) return json(res, 401, { error: 'unauthorized' });
      const isOwner = sess.role === 'user';
      const me = isOwner ? q.getUserById.get(sess.userId) : null;
      if (isOwner && (!me || me.banned)) return json(res, 403, { error: 'This account has been suspended.' });
      const isSiteAdmin = !!(me && me.role === 'admin');
      const scopedDevice = sess.role === 'share' ? sess.deviceId : null;

      if (p === '/api/me' && req.method === 'GET') {
        if (!isOwner) return json(res, 200, { role: 'share' });
        return json(res, 200, { email: me.email, name: me.name, premium: !!me.premium, isSiteAdmin, role: 'user' });
      }

      const deviceParam = url.searchParams.get('device');
      const effectiveDevice = isOwner ? deviceParam : scopedDevice;
      const ownsDevice = d => !!d && isOwner && d.user_id === sess.userId;

      if (p === '/api/devices' && req.method === 'GET') {
        if (isOwner) return json(res, 200, { devices: q.listDevicesByUser.all(sess.userId), role: 'admin' });
        const d = q.getDevice.get(scopedDevice);
        return json(res, 200, { devices: d ? [{ id: d.id, name: d.name, color: d.color, icon: d.icon }] : [], role: 'share' });
      }

      const ICON_IDS = ['smartphone', 'truck', 'bike', 'watch', 'key', 'briefcase'];

      if (p === '/api/devices/add' && req.method === 'POST') {
        if (!isOwner) return json(res, 403, { error: 'sign in required' });
        const b = await body(req);
        const name = (b.name || 'My Device').toString().slice(0, 40);
        const color = /^#[0-9a-f]{6}$/i.test(b.color || '') ? b.color : '#ffd400';
        const icon = ICON_IDS.includes(b.icon) ? b.icon : 'smartphone';
        const speedAlertKmh = b.speedAlertKmh ? Math.max(5, +b.speedAlertKmh) : null;
        const lowBattPct = b.lowBattPct != null ? Math.max(0, Math.min(100, +b.lowBattPct)) : 15;
        const id = newId(), key = newKey();
        q.insertDeviceOwned.run(id, name, sha256(key), color, icon, speedAlertKmh, lowBattPct, Date.now(), sess.userId);
        return json(res, 200, { id, name, color, icon, key });
      }

      if (p === '/api/devices/update' && req.method === 'POST') {
        const b = await body(req);
        const d = q.getDevice.get(b.id);
        if (!ownsDevice(d)) return json(res, 403, { error: 'forbidden' });
        const name = (b.name || d.name).toString().slice(0, 40);
        const color = /^#[0-9a-f]{6}$/i.test(b.color || '') ? b.color : d.color;
        const icon = ICON_IDS.includes(b.icon) ? b.icon : d.icon;
        const speedAlertKmh = b.speedAlertKmh !== undefined ? (b.speedAlertKmh ? Math.max(5, +b.speedAlertKmh) : null) : d.speed_alert_kmh;
        const lowBattPct = b.lowBattPct !== undefined ? Math.max(0, Math.min(100, +b.lowBattPct)) : d.low_batt_pct;
        q.updateDevice.run(name, color, icon, speedAlertKmh, lowBattPct, b.id);
        return json(res, 200, { ok: true });
      }

      if (p === '/api/ring' && req.method === 'POST') {
        if (!ownsDevice(q.getDevice.get(effectiveDevice))) return json(res, 403, { error: 'forbidden' });
        const delivered = sendRing(effectiveDevice);
        return json(res, 200, { ok: true, delivered });
      }

      if (p === '/api/devices/rotate-key' && req.method === 'POST') {
        const b = await body(req);
        const d = q.getDevice.get(b.id);
        if (!ownsDevice(d)) return json(res, 403, { error: 'forbidden' });
        const key = newKey();
        db.prepare('UPDATE devices SET key_hash=? WHERE id=?').run(sha256(key), b.id);
        return json(res, 200, { key });
      }

      if (p === '/api/devices/delete' && req.method === 'POST') {
        const b = await body(req);
        if (!ownsDevice(q.getDevice.get(b.id))) return json(res, 403, { error: 'forbidden' });
        q.deletePointsFor.run(b.id); q.deleteGeofencesFor.run(b.id); q.deleteDevice.run(b.id);
        lastStoredByDevice.delete(b.id);
        return json(res, 200, { ok: true });
      }

      // ---- ads marketplace ----
      if (p === '/api/ads/mine' && req.method === 'GET') {
        if (!isOwner) return json(res, 403, { error: 'sign in required' });
        return json(res, 200, { ads: q.listAdsByUser.all(sess.userId) });
      }
      if (p === '/api/ads' && req.method === 'POST') {
        if (!isOwner) return json(res, 403, { error: 'sign in required' });
        const b = await body(req);
        const title = (b.title || '').toString().trim().slice(0, 80);
        const adBody = (b.body || '').toString().trim().slice(0, 500);
        const link = (b.link || '').toString().trim().slice(0, 300) || null;
        if (!title || !adBody) return json(res, 400, { error: 'title and body required' });
        const id = newId(), now = Date.now();
        if (me.premium) {
          q.insertAd.run(id, sess.userId, title, adBody, link, 'approved', 1, now, now, now + 7 * 86400000);
        } else {
          q.insertAd.run(id, sess.userId, title, adBody, link, 'pending_payment', 0, now, null, null);
        }
        return json(res, 200, { id, status: me.premium ? 'approved' : 'pending_payment' });
      }
      if (p.match(/^\/api\/ads\/[^/]+\/mark-paid$/) && req.method === 'POST') {
        if (!isOwner) return json(res, 403, { error: 'sign in required' });
        const id = p.split('/')[3];
        const ad = q.getAd.get(id);
        if (!ad || ad.user_id !== sess.userId) return json(res, 404, { error: 'not found' });
        const b = await body(req);
        q.markAdPaid.run((b.note || '').toString().slice(0, 200), id);
        return json(res, 200, { ok: true });
      }

      // ---- AI: rule-based summary + anomaly feed + optional LLM chat ----
      if (p === '/api/ai/summary' && req.method === 'GET') {
        if (!ownsDevice(q.getDevice.get(effectiveDevice))) return json(res, 403, { error: 'forbidden' });
        return json(res, 200, aiDailySummary(effectiveDevice, url.searchParams.get('day')));
      }
      if (p === '/api/ai/chat' && req.method === 'POST') {
        if (!ownsDevice(q.getDevice.get(effectiveDevice))) return json(res, 403, { error: 'forbidden' });
        const b = await body(req);
        const answer = await aiChat(effectiveDevice, (b.question || '').toString().slice(0, 500));
        return json(res, 200, answer);
      }

      // ---- WhatsApp SOS: account-level (not device-scoped), own WhatsApp account via Baileys ----
      if (p === '/api/wa/stream' && req.method === 'GET') {
        if (!isOwner) return json(res, 403, { error: 'forbidden' });
        res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache, no-transform', 'Connection': 'keep-alive', 'X-Accel-Buffering': 'no' });
        res.write(`event: wa_status\ndata: ${JSON.stringify(waStatus(sess.userId))}\n\n`);
        if (!waClients.has(sess.userId)) waClients.set(sess.userId, new Set());
        waClients.get(sess.userId).add(res);
        req.on('close', () => waClients.get(sess.userId)?.delete(res));
        return;
      }
      if (p === '/api/wa/status' && req.method === 'GET') {
        if (!isOwner) return json(res, 403, { error: 'forbidden' });
        return json(res, 200, { ...waStatus(sess.userId), contact: me.wa_contact || null });
      }
      if (p === '/api/wa/connect' && req.method === 'POST') {
        if (!isOwner) return json(res, 403, { error: 'forbidden' });
        startWaSock(sess.userId).catch(() => {});
        return json(res, 200, { status: 'connecting' });
      }
      if (p === '/api/wa/disconnect' && req.method === 'POST') {
        if (!isOwner) return json(res, 403, { error: 'forbidden' });
        stopWaSock(sess.userId);
        return json(res, 200, { ok: true });
      }
      if (p === '/api/wa/contact' && req.method === 'POST') {
        if (!isOwner) return json(res, 403, { error: 'forbidden' });
        const b = await body(req);
        const digits = (b.phone || '').toString().replace(/[^0-9]/g, '').slice(0, 15);
        if (digits.length < 8) return json(res, 400, { error: 'Enter a full phone number, digits only (country code first, no +)' });
        q.setUserWaContact.run(digits, sess.userId);
        return json(res, 200, { ok: true, contact: digits });
      }

      // ---- site admin: account + ads moderation (no location data) ----
      if (p === '/api/admin/accounts' && req.method === 'GET') {
        if (!isSiteAdmin) return json(res, 403, { error: 'admin only' });
        return json(res, 200, { accounts: q.listUsersWithDeviceCount.all() });
      }
      if (p.match(/^\/api\/admin\/accounts\/[^/]+\/premium$/) && req.method === 'POST') {
        if (!isSiteAdmin) return json(res, 403, { error: 'admin only' });
        const b = await body(req);
        q.setUserPremium.run(b.premium ? 1 : 0, p.split('/')[4]);
        return json(res, 200, { ok: true });
      }
      if (p.match(/^\/api\/admin\/accounts\/[^/]+\/ban$/) && req.method === 'POST') {
        if (!isSiteAdmin) return json(res, 403, { error: 'admin only' });
        const b = await body(req);
        q.setUserBanned.run(b.banned ? 1 : 0, p.split('/')[4]);
        return json(res, 200, { ok: true });
      }
      if (p === '/api/admin/ads' && req.method === 'GET') {
        if (!isSiteAdmin) return json(res, 403, { error: 'admin only' });
        return json(res, 200, { ads: q.listPendingAds.all() });
      }
      if (p.match(/^\/api\/admin\/ads\/[^/]+\/approve$/) && req.method === 'POST') {
        if (!isSiteAdmin) return json(res, 403, { error: 'admin only' });
        const now = Date.now();
        q.approveAd.run('approved', now, now + 7 * 86400000, p.split('/')[4]);
        return json(res, 200, { ok: true });
      }
      if (p.match(/^\/api\/admin\/ads\/[^/]+\/reject$/) && req.method === 'POST') {
        if (!isSiteAdmin) return json(res, 403, { error: 'admin only' });
        const b = await body(req);
        q.rejectAd.run('rejected', (b.reason || '').toString().slice(0, 200), p.split('/')[4]);
        return json(res, 200, { ok: true });
      }

      if (!effectiveDevice) return json(res, 400, { error: 'device required' });
      if (!isOwner && scopedDevice !== effectiveDevice) return json(res, 403, { error: 'forbidden' });
      if (isOwner && !ownsDevice(q.getDevice.get(effectiveDevice))) return json(res, 403, { error: 'forbidden' });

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
        if (!isOwner) return json(res, 403, { error: 'forbidden' });
        const b = await body(req);
        const id = newId();
        q.insertGeofence.run(id, effectiveDevice, (b.name || 'Zone').slice(0, 40), +b.lat, +b.lng, Math.max(20, +b.radius || 100), Date.now());
        return json(res, 200, { ok: true, id });
      }
      if (p === '/api/geofences' && req.method === 'DELETE') {
        if (!isOwner) return json(res, 403, { error: 'forbidden' });
        const b = await body(req);
        q.deleteGeofence.run(b.id, effectiveDevice);
        return json(res, 200, { ok: true });
      }

      if (p === '/api/stream') {
        res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache, no-transform', 'Connection': 'keep-alive', 'X-Accel-Buffering': 'no' });
        const last = q.lastPoint.get(effectiveDevice);
        res.write(`event: hello\ndata: ${JSON.stringify({ last: last ? rowToPoint(last) : null })}\n\n`);
        const key = isOwner && !deviceParam ? sess.userId : effectiveDevice;
        if (!clients.has(key)) clients.set(key, new Set());
        clients.get(key).add(res);
        req.on('close', () => clients.get(key)?.delete(res));
        return;
      }

      if (p === '/api/share' && req.method === 'POST') {
        if (!isOwner) return json(res, 403, { error: 'forbidden' });
        const b = await body(req);
        const hours = Math.min(Math.max(+b.hours || 24, 1), 24 * 30);
        const tok = sign({ role: 'share', deviceId: effectiveDevice, exp: Date.now() + hours * 3600000 });
        const origin = `${isHttps(req) ? 'https' : 'http'}://${req.headers.host}`;
        return json(res, 200, { url: `${origin}/?t=${tok}`, hours });
      }

      if (p === '/api/history' && req.method === 'DELETE') {
        if (!isOwner) return json(res, 403, { error: 'forbidden' });
        q.clearHistory.run(effectiveDevice);
        lastStoredByDevice.delete(effectiveDevice);
        return json(res, 200, { ok: true });
      }

      return json(res, 404, { error: 'not found' });
    }

    // ---- static (clean routes) ----
    if (p === '/' || p === '/index.html') return serveStatic(res, 'index.html');
    if (p === '/admin' || p === '/admin.html') return serveStatic(res, 'admin.html');
    if (p === '/track' || p === '/track.html') return serveStatic(res, 'track.html');
    if (['/manifest.webmanifest', '/sw.js', '/icon.svg', '/icons.js'].includes(p)) return serveStatic(res, p.slice(1));
    res.writeHead(404); res.end('Not found');
  } catch (e) {
    if (!res.headersSent) json(res, 400, { error: 'bad request' });
  }
});

snapshot.keep(db, DB_FILE, restored);
server.listen(PORT, () => console.log(`VoltPulse running on :${PORT}`));
