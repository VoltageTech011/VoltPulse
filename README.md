# ⚡ VoltPulse

Live location tracking for devices you own, with real accounts, an ads marketplace, and built-in AI insights.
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

## Voltage assistant link

The owner can link one phone to their Voltage WhatsApp assistant (`.phonelink <device key>`). Only that phone's positions are passed on, to `VOLTAGE_URL`.

## Keeping data on free hosting

Set `VAULT_SECRET` (32+ random characters) here and on the Voltage assistant. An encrypted copy of the database is then stored there every minute and restored after a restart.

## Features

- **Real accounts** — sign up with email/password, or Google Sign-In if the server owner has configured it. Each account only ever sees its own devices.
- **Device dashboard** at `/` — add/rename/recolor your own devices, regenerate a device's key, switch between devices on one map (this replaces the old shared-admin-password dashboard)
- **Separate staff admin page** at `/admin` — for the site operator only, not for everyday device management. Shows account list + device *counts* (never location/track data), lets staff grant premium or ban an account, and reviews/approves ad submissions.
- **Ads marketplace** — any account can submit a short ad to run for ₦1,500/week; mark it paid (manual bank transfer + reference note) and staff approve it from `/admin`. Premium accounts post ads free, auto-approved. Approved ads rotate in a banner on the live dashboard.
- **AI insights** — a plain-English daily trip summary and a chat box to ask questions about your own device's history, scoped strictly to that device's data (see "AI features" below for what runs with/without an API key).
- **Anomaly detection** — flags implausible "teleport" jumps and movement at an hour your device has never moved at before, logged as events and pushed live.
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

## Accounts & the bootstrap admin

On first boot, VoltPulse creates one "site admin" account from `ADMIN_EMAIL` (default `admin@voltpulse.local`) + `ADMIN_PASSWORD`, and any devices that already existed (from before this update) are automatically assigned to it — nothing is lost in the upgrade. From there:

- Anyone can register their own account from `/` and add their own devices — those devices belong to *that* account only, and the bootstrap admin cannot see or read their location data.
- The bootstrap admin's own account is also the one staff account that can sign in to `/admin`. You can promote other accounts to site-admin-level access directly in the database if needed, but normal account upgrades (premium, ban) are done from the `/admin` UI itself, not by editing accounts.json or similar — there's no such file; it's all in SQLite.
- `/admin` never shows anyone's location history — only device *counts* per account, for moderation (spotting abuse) and the ads queue.

## AI features

No external AI service is required for the core features — they're rule-based and run entirely on your own server:

- **Daily trip summary** (`/api/ai/summary`) — computes distance, top speed, a "spent the most time around here" cluster, and battery drop for a day, and writes it up in a plain-English paragraph.
- **Anomaly detection** — runs on every incoming point: flags a physically-implausible jump ("teleported" faster than ~400 km/h) and flags movement at an hour-of-day your device has never moved at before (needs some history built up first before it starts judging "unusual").

One feature **does** call an external AI model, and is off until you turn it on:

- **Ask-a-question chat** (`/api/ai/chat`) — lets you ask free-form questions about one of your devices' recent history. This calls a free Groq API by default (set `GROQ_API_KEY`), or Anthropic's if you set `ANTHROPIC_API_KEY` instead. Without it, the endpoint replies with a plain "AI chat isn't configured yet" message instead of failing. The chat is answered only from that device's own stored data (last ~7 days of stats/events/points) — it's not given access to anything else.

## Run locally

```bash
cp .env.example .env   # edit ADMIN_PASSWORD, and optionally ADMIN_EMAIL / GOOGLE_CLIENT_ID / GROQ_API_KEY (or ANTHROPIC_API_KEY)
npm start
```
Open `http://localhost:3000`, register your own account (or log in with `ADMIN_EMAIL`/`ADMIN_PASSWORD` for the staff account), then add your first device from the dashboard and grab its device key.

## Deploy to Render

This repo includes `render.yaml` (a Render Blueprint) — no Render-specific code is hardcoded anywhere else.

1. Push this repo to GitHub (done for you if you're reading this on GitHub already).
2. In Render: **New → Blueprint**, pick this repo. Render reads `render.yaml` automatically.
3. Set the `ADMIN_PASSWORD` environment variable when prompted (it's marked `sync: false` so Render asks you, rather than storing it in the repo).
4. Optionally also set these — all are optional and the app degrades gracefully if you skip them:
   - `ADMIN_EMAIL` — email for the bootstrap staff admin account (default `admin@voltpulse.local`).
   - `GOOGLE_CLIENT_ID` — enables the "Sign in with Google" button. Create an OAuth client in Google Cloud Console (type "Web application", add your Render URL as an authorized origin) and paste its client ID here. Leave unset and the Google button simply doesn't appear.
   - `GROQ_API_KEY` — enables the AI chat feature (`/api/ai/chat`) using Groq's free-tier API. `ANTHROPIC_API_KEY` works too if you'd rather use Claude (paid). Leave both unset and that endpoint returns a "not configured" message instead of erroring; the rule-based daily summary and anomaly detection work regardless.
5. Deploy.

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
| `/` | GET | — | your own device dashboard (sign in / register here) |
| `/admin` | GET | — | separate staff-only page: account + ads moderation, no location data |
| `/track` | GET | — | the phone tracker page |
| `/api/auth/register` | POST | — | create an account (name, email, password) |
| `/api/auth/login` | POST | — | email/password login |
| `/api/auth/google` | POST | — | Google Sign-In (requires `GOOGLE_CLIENT_ID` to be set; 501 otherwise) |
| `/api/login` | POST | — | deprecated: logs into the bootstrap staff account via `ADMIN_PASSWORD` |
| `/api/logout` | POST | session | sign out |
| `/api/me` | GET | session | current account info (`isSiteAdmin`, premium, banned, etc.) |
| `/api/config` | GET | — | public config, e.g. whether Google Sign-In is available |
| `/api/app/version` | GET | — | latest published Android build info, used by the app's in-app update check |
| `/api/speedtest` | GET | — | a fixed 256KB blob the app times a download of, to estimate connection speed |
| `/api/device/stats`, `/api/device/events`, `/api/device/summary` | GET | device key (query) | the Android app's own in-app stats/history/AI-summary tabs \u2014 read-only, scoped to that one device |
| `/api/device/chat` | POST | device key | the Android app's in-app AI assistant, same scoping as `/api/ai/chat` |
| `/api/ping` | POST | device key | push location points (pass `sos:true` for an SOS ping) |
| `/api/osmand` | GET | device key (query) | Traccar-protocol ingest |
| `/api/ring-wait` | GET (SSE) | device key (query) | tracker page waits here to be "rung" |
| `/api/ring` | POST | owner | ring the device's open tracker page |
| `/api/devices` | GET | session | list devices you own |
| `/api/devices/add` | POST | owner | create device, returns key once |
| `/api/devices/update` | POST | owner | rename/recolor/re-icon, set alert thresholds |
| `/api/devices/rotate-key` | POST | owner | invalidate old key, issue new one |
| `/api/devices/delete` | POST | owner | remove device + its history |
| `/api/last`, `/api/history`, `/api/gpx` | GET | owner | current/past location |
| `/api/stats` | GET | owner | distance, speed, badges |
| `/api/geofences` | GET/POST/DELETE | owner | zones |
| `/api/events` | GET | owner | geofence/battery/speed/SOS/anomaly log |
| `/api/stream` | GET (SSE) | owner | live push |
| `/api/share` | POST | owner | create an expiring view-only link |
| `/api/ai/summary` | GET | owner | plain-English daily trip summary (rule-based, no key needed) |
| `/api/ai/chat` | POST | owner | ask a question about one device's history (needs `GROQ_API_KEY` or `ANTHROPIC_API_KEY`) |
| `/api/ads/active` | GET | — | currently-approved ads, shown in the dashboard banner |
| `/api/ads/mine` | GET | session | your own submitted ads + their status |
| `/api/ads` | POST | session | submit a new ad (₦1,500/week, or free if premium) |
| `/api/ads/:id/mark-paid` | POST | session | mark an ad as paid (bank transfer reference note) |
| `/api/admin/accounts` | GET | site admin | accounts + device counts (no location data) |
| `/api/admin/accounts/:id/premium` | POST | site admin | grant/revoke premium (free ads) |
| `/api/admin/accounts/:id/ban` | POST | site admin | ban/unban an account (kills their session immediately) |
| `/api/admin/ads` | GET | site admin | ads awaiting review |
| `/api/admin/ads/:id/approve` | POST | site admin | approve an ad |
| `/api/admin/ads/:id/reject` | POST | site admin | reject an ad with a reason |

## Android app

`android/` contains a native Android tracker app (Kotlin, foreground service) that's built and compiled via GitHub Actions (`.github/workflows/android.yml`), not in this build environment — this environment has no Android SDK, so every change to `android/` is verified by the real CI build rather than locally. The PWA at `/track` and Traccar Client (above) remain the two other ways to track a phone.

The app is a tabbed, modern UI (matching the website's purple theme, with a dark mode toggle) built around four sections:

- **Home** \u2014 pair by QR code or by pasting the device key/server URL, pick a ping interval, see a small live map of your own position, Start/Stop tracking, and send an SOS. Includes configurable ping intervals, an offline retry queue for when connectivity drops, smart battery mode (automatically slows pings when the battery is low), Wi-Fi-only mode, a fresh-location SOS flow, and notification actions to stop tracking or send an SOS without opening the app.
- **Assistant** \u2014 a chat box (with push-to-talk voice input) that understands a few supported in-app commands directly (\u201cstart tracking\u201d, \u201csend SOS\u201d, \u201cshow my stats\u201d, \u201cdark mode\u201d) and falls back to the AI chat endpoint for open-ended questions about this device's own history.
- **Stats** \u2014 on-device distance/speed/battery stats and recent events, plus this phone's own RAM/storage/battery-health and a live network type + speed estimate. Deliberately does **not** show other apps' processes or usage \u2014 only this device's own hardware diagnostics.
- **Settings** \u2014 dark mode, a fingerprint/PIN app lock, replaying the first-launch tutorial, and a manual "check for updates" button, on top of the in-app update check (see below).

The app only ever acts on itself: it has no camera/microphone access beyond the explicit, user-initiated QR scan and push-to-talk voice input described above, no access to other apps or devices, and no background always-on listening of any kind.

**In-app updates:** every time the app opens, it asks the server's `/api/app/version` for the latest published `versionCode`. If it's newer than the installed build, a dialog offers "Update now" — tapping it downloads the new APK (via Android's DownloadManager, so it's visible in the notification shade) and opens the installer automatically when the download finishes; "Later" dismisses it until the next build. The first time this happens on a phone, Android will also ask the user to allow VoltPulse to install updates ("install unknown apps") — this is normal for apps distributed outside the Play Store. **When you ship a new Android build, remember to bump both `versionCode`/`versionName` in `android/app/build.gradle` and the matching `APP_LATEST` object in `server/server.js`** — that's what tells already-installed apps a new version exists.

## Privacy / safety

- Device keys are secrets — store them like passwords; rotate a key any time from the dashboard.
- Share links are view-only and expire (1 hour–30 days).
- "Clear" in the dashboard permanently erases a device's history.
- No camera, microphone, message, or file access exists anywhere in this codebase — by design.
- `/admin` (staff view) never exposes location/track data — only device counts, for account moderation.
- AI chat (when enabled) only ever sees the one device's own stored stats/events/points — never other devices, never other accounts.
