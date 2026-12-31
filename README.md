# LocalTrack

Local-only presence tracking and two-way ringing for Tile BLE trackers. No cloud, no
accounts: the app scans for your own tiles on the phone, records presence locally, and
rings in both directions — phone → tile and tile button → phone.

<img src="docs/screenshot.png" alt="LocalTrack main screen" width="360">

## Features

- **Presence detection** — matches advertisements against registered tiles, including
  modern v2 tiles whose advertised ID rotates through 8641 HMAC-derived values (the app
  computes the candidates itself from the tile's auth key + cloud UUID).
- **Phone → tile ring** — full GATT session with the tile; the BLE MAC is auto-learned
  from advertisements, no static address needed.
- **Tile button → phone ring** — subscribes to the tile's TDT characteristic; a press
  rings the phone until you hit **Stop** on the notification (no auto-timeout).
- **Last-known position only** — the map shows a single dot for your current location;
  historical points are never kept, so there's no track to leak.
- **Always-on, boot-surviving** — foreground service started at boot; requires
  "Allow all the time" location permission so scanning keeps working after reboots.

## Adding tiles

See **[docs/adding-tiles.md](docs/adding-tiles.md)** — it explains every field of the
Add form (Private ID, auth key, Tile UUID, Expected TDT), where each value comes from,
and what each combination unlocks.

## Build

Requirements: JDK 17+, Android SDK (set `sdk.dir` in `local.properties`).

```
.\gradlew.bat assembleDebug
```

The debug APK lands in `app/build/outputs/apk/debug/app-debug.apk`. The current build
marker is shown on the in-app Diagnostics screen.

## Permissions

- **Location (all the time)** — BLE scanning on modern Android; required for the
  boot-time chain to work. Only the latest fix is stored, as a single point.
- **Nearby devices / Bluetooth** — scanning and GATT.
- **Foreground service** — keeps detection alive; promoted with retry logic.
- **Internet** — present but currently unused (all processing is local).

## Docs

- [`docs/adding-tiles.md`](docs/adding-tiles.md) — how to register tiles.
- [`docs/protocol-notes.md`](docs/protocol-notes.md) — reverse-engineering notes on the
  Tile BLE protocol (identifier rotation, GATT layout), based on the public USENIX
  Security 2026 paper and APK analysis.

## Disclaimer

Personal project, provided as-is. It only works with tiles you own and whose secrets you
obtained from your own Tile account. Reverse-engineering notes are for interoperability
with your own devices.

---
*This project was developed with AI assistance: OpenCode (Qwen4 35B A3B UD).*