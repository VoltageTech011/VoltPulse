# ⚡ VoltPulse

Live location tracking for devices you own, with a multi-device admin dashboard.
Zero npm dependencies — Node 22+ only, using the built-in `node:sqlite`.

> **Scope, on purpose:** VoltPulse shows where a device is — nothing else. It does **not** access camera, microphone, messages, files, or any other app on the tracked device, and it has no hidden/stealth mode: the tracker page or app always makes it visible that location is being shared. Only add devices you own or have explicit consent to track.

## Architecture

```
 Phone(s)                              Your server (HTTPS)                 Any browser
┌────────────────────┐  POST /api/ping   ┌───────────────────────┐  SSE   ┌──────────────┐
│ track.html (PWA)    │ ────────────────►│ server/server.js      │ ─────► │ index.html   │
│ screen-on tracking   │  x-device-key    │  - sqlite (devices,   │ stream │ admin + view │
├────────────────────┤                    │    points, geofences, │        │ dark/light   │
│ Traccar Client app   │  GET /api/osmand │    events)            │ ◄───── │ stats/badges │
│ background tracking  │ ────────────────►│  - SSE broadcast      │ /api/* │ share links  │
└────────────────────┘  ?key=DEVICE_KEY   └───────────────────────┘        └──────────────┘
```

Each device gets its own **device key** (generated from the admin dashboard) so you can track several phones from one account and tell them apart on the map.

## Features

- **Multi-device admin dashboard** at `/admin` — add/rename/recolor devices, regenerate a device's key, switch between devices on one map
- **Glassmorphic dark/light UI** — blurred glass bubbles, a floating icon dock, no emoji anywhere (a hand-built inline SVG icon set, zero external icon library)
- **Live map** — Leaflet + OpenStreetMap, satellite toggle, auto-follow, pulsing live marker in each device's color
- **Reverse-geocoded address** — shows a real place name instead of raw coordinates (OpenStreetMap Nominatim), with coordinates kept as a subtitle
- **Live weather** at the device's current location (Open-Meteo, no API key)
- **History, trails & trip replay** — 15 min to 7 days, GPX export, scrub through where a device has been with a play/pause + slider
- **Geofences** — draw a zone on the map; get an enter/exit event logged and pushed live
- **Low-battery & speed alerts** — set a battery threshold or a speed limit per device; breaching either logs an event and pushes a live alert
- **Ring my phone** — admin button that makes an open tracker page ring + vibrate loudly, for finding a nearby device
- **SOS button** (on the tracker page) — instantly sends an urgent, flagged location ping
- **Stats & badges** — distance moved, max speed, active-day streak, unlockable badges with a confetti burst + toast when you earn one
- **Live chime** — optional short beep on every incoming live point
- **Dark & light themes** — toggle, remembered per browser
- **Expiring share links** — give someone a view-only link to one device that dies after N hours
- **Two ways to track a phone** — an installable PWA at `/track` (screen-on) and Traccar Client (works with the screen off)

## Run locally

```bash
cp .env.example .env   # edit ADMIN_PASSWORD
npm start
```
Open `http://localhost:3000`, log in with `ADMIN_PASSWORD`, click ⚙️ to add your first device and get its device key.

## Deploy to Render

This repo includes `render.yaml` (a Render Blueprint) — no Render-specific code is hardcoded anywhere else.

1. Push this repo to GitHub (done for you if you're reading this on GitHub already).
2. In Render: **New → Blueprint**, pick this repo. Render reads `render.yaml` automatically.
3. Set the `ADMIN_PASSWORD` environment variable when prompted (it's marked `sync: false` so Render asks you, rather than storing it in the repo).
4. Deploy.

> **Free tier note:** this Blueprint targets Render's free plan, which has no persistent disk and sleeps after 15 minutes idle. That means location history resets on every restart/redeploy, and the first ping after the service has been asleep may be delayed while it wakes up. To keep history permanently and avoid sleep/cold-starts, upgrade the service to the Starter plan and add a small persistent disk mounted at `/data` with `DATA_DIR=/data` set — then history survives restarts.

Geolocation only works over **HTTPS** — Render gives you that automatically.

## Phone setup

**Option A — PWA tracker (quick, screen must stay on):**
1. On the phone, open `https://your-app.onrender.com/track.html` in Chrome.
2. Paste the device key from the admin dashboard (⚙️ → Add device) and the server URL.
3. Tap **Start tracking**, allow location, and add the page to your home screen (⋮ → Add to Home screen).
4. Settings → Apps → Chrome → Battery → **Unrestricted**, and keep the phone plugged in while tracking — Android pauses web pages once the screen turns off, which this mode can't get around.

**Option B — Traccar Client (works with the screen off, recommended for "always on"):**
1. Install **Traccar Client** from the Play Store (free, open-source, no account needed).
2. Server URL: `https://your-app.onrender.com/api/osmand?key=YOUR_DEVICE_KEY`
3. Frequency: 5–10 seconds, accuracy: high.
4. Settings → Battery → remove it from any "sleeping apps" list and set to **Unrestricted**; grant location **"Allow all the time"**.

## API summary

| Endpoint | Method | Who | Purpose |
|---|---|---|---|
| `/admin` | GET | — | the dashboard (same page as `/`) |
| `/track` | GET | — | the phone tracker page |
| `/api/login` | POST | — | admin login |
| `/api/ping` | POST | device key | push location points (pass `sos:true` for an SOS ping) |
| `/api/osmand` | GET | device key (query) | Traccar-protocol ingest |
| `/api/ring-wait` | GET (SSE) | device key (query) | tracker page waits here to be "rung" |
| `/api/ring` | POST | admin | ring the device's open tracker page |
| `/api/devices` | GET | session | list visible devices |
| `/api/devices/add` | POST | admin | create device, returns key once |
| `/api/devices/update` | POST | admin | rename/recolor/re-icon, set alert thresholds |
| `/api/devices/rotate-key` | POST | admin | invalidate old key, issue new one |
| `/api/devices/delete` | POST | admin | remove device + its history |
| `/api/last`, `/api/history`, `/api/gpx` | GET | session | current/past location |
| `/api/stats` | GET | session | distance, speed, badges |
| `/api/geofences` | GET/POST/DELETE | session/admin | zones |
| `/api/events` | GET | session | geofence/battery/speed/SOS log |
| `/api/stream` | GET (SSE) | session | live push |
| `/api/share` | POST | admin | create an expiring view-only link |

## Android: a note on "an app" vs a PWA

This repo ships a tested, working **installable PWA** — it genuinely runs, because I can verify it here. A compiled native `.apk` was deliberately left out: this build environment has no Android SDK and no way to download one, so I'm not willing to hand you a `.apk` I can't compile or run — I'd rather tell you that plainly than ship something untested. Traccar Client (above) is the real, already-published native app that covers the "screen off, always on" case.

## Privacy / safety

- Device keys are secrets — store them like passwords; rotate a key any time from the dashboard.
- Share links are view-only and expire (1 hour–30 days).
- "Clear" in the dashboard permanently erases a device's history.
- No camera, microphone, message, or file access exists anywhere in this codebase — by design.
