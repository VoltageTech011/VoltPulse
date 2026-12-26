'use strict';
/**
 * Keeps the database safe on hosts whose disk is wiped on restart: an encrypted copy is stored
 * with the owner's Voltage assistant and brought back at start-up. Does nothing without VAULT_SECRET.
 */
const fs = require('fs');
const path = require('path');
const zlib = require('zlib');
const crypto = require('crypto');
const { execFileSync } = require('child_process');

const SECRET = process.env.VAULT_SECRET || '';
const URL_ = (process.env.VOLTAGE_URL || 'https://voltage-v1.onrender.com').replace(/\/$/, '') + '/api/vault/voltpulse';
const KEY = crypto.createHash('sha256').update('voltpulse-snapshot|' + SECRET).digest();

function seal(data) {
  const iv = crypto.randomBytes(12);
  const cipher = crypto.createCipheriv('aes-256-gcm', KEY, iv);
  const body = Buffer.concat([cipher.update(zlib.gzipSync(data)), cipher.final()]);
  return Buffer.concat([iv, cipher.getAuthTag(), body]);
}
function unseal(data) {
  const open = crypto.createDecipheriv('aes-256-gcm', KEY, data.subarray(0, 12));
  open.setAuthTag(data.subarray(12, 28));
  return zlib.gunzipSync(Buffer.concat([open.update(data.subarray(28)), open.final()]));
}

async function fetchInto(file) {
  for (let attempt = 1; ; attempt++) {
    try {
      const answer = await fetch(URL_, { headers: { 'x-vault-secret': SECRET }, signal: AbortSignal.timeout(70000) });
      if (answer.status === 404) return console.log('[snapshot] nothing saved yet');
      if (!answer.ok) throw new Error('status ' + answer.status);
      const data = unseal(Buffer.from(await answer.arrayBuffer()));
      for (const extra of ['', '-wal', '-shm']) fs.rmSync(file + extra, { force: true });
      fs.writeFileSync(file, data);
      return console.log(`[snapshot] restored ${data.length} bytes`);
    } catch (error) {
      console.warn(`[snapshot] restore attempt ${attempt} failed: ${error.message}`);
      if (attempt >= 4) throw error;
      await new Promise(r => setTimeout(r, 5000));
    }
  }
}

// Runs before the database is opened. Returns false if the saved copy could not be read,
// in which case nothing is uploaded, so a good copy is never replaced by an empty one.
function restore(file) {
  if (!SECRET) return false;
  try {
    execFileSync(process.execPath, [__filename, 'restore', file], { stdio: 'inherit', timeout: 100000 });
    return true;
  } catch {
    console.error('[snapshot] could not restore; not saving copies this run');
    return false;
  }
}

function keep(db, file, enabled) {
  if (!enabled) return;
  const copy = path.join(path.dirname(file), 'snapshot.tmp');
  let last = '';
  let busy = null;
  const save = () => busy || (busy = (async () => {
    try {
      db.prepare('DELETE FROM points WHERE ts < ?').run(Date.now() - 90 * 86400000);
      fs.rmSync(copy, { force: true });
      db.exec(`VACUUM INTO '${copy.replace(/'/g, "''")}'`);
      const data = fs.readFileSync(copy);
      fs.rmSync(copy, { force: true });
      const hash = crypto.createHash('sha256').update(data).digest('hex');
      if (hash === last) return;
      const answer = await fetch(URL_, {
        method: 'POST', headers: { 'x-vault-secret': SECRET, 'Content-Type': 'application/octet-stream' },
        body: seal(data), signal: AbortSignal.timeout(70000)
      });
      if (!answer.ok) throw new Error('status ' + answer.status);
      last = hash;
    } catch (error) {
      console.warn('[snapshot] save failed:', error.message);
    } finally {
      busy = null;
    }
  })());
  setInterval(save, 60000).unref();
  // Render sends this before stopping the service: take one last copy.
  process.once('SIGTERM', () => {
    setTimeout(() => process.exit(0), 20000).unref();
    Promise.resolve(busy).then(save).finally(() => process.exit(0));
  });
}

if (require.main === module) {
  fetchInto(process.argv[3]).catch(() => process.exit(2));
}

module.exports = { restore, keep, seal, unseal };
