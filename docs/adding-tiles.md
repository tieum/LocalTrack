# Adding tiles to LocalTrack

LocalTrack does not sync with the Tile cloud automatically — you register each tile
manually in the app. This page explains what to enter and where the values come from.

## The Add form

On the main screen, scroll to the **Add** section. Fields:

| Field | Required | Where it comes from |
|---|---|---|
| **Name** | no (defaults to "Tile N") | Whatever you want to call it ("Keys", "Wallet"…) |
| **Private ID** | **yes** | The BLE identifier seen in advertisements (see below) |
| **Auth key** | optional — unlocks ringing | Tile cloud, field `auth_key` (see below) |
| **Tile UUID** | optional — unlocks v2 matching | Tile cloud, field `tile_uuid` |
| **Expected TDT** | optional — unlocks tile-button → phone ring | The tile's TDT value (see below) |

Tap **Add**. IDs are normalized to uppercase hex without separators; the Private ID must
be at least 8 hex characters. Secrets are accepted in **hex or base64**.

Re-adding an entry with the same Private ID or Tile UUID replaces it, and **blank secret
fields keep the previously stored values** — so pasting just the ID again never wipes an
existing auth key. The learned MAC address also survives re-registration.

## Where the values come from

### Private ID

Every activated Tile advertises a 128-bit identifier in the service data of its
`0xFEED` advertisement (byte 0 = version, byte 1 = flags, bytes 2–9 = the privateId).
Any observed value works as the registration key.

- **Old-style tiles** advertise a static ID — that value is the real identity and is all
  you need for presence detection.
- **Modern (v2) tiles** rotate the advertised ID through 8641 HMAC-derived values on a
  ~90-day cycle. The advertised value still works as a store key, but matching is then
  done from `authKey` + `tile_uuid` (the app computes all 8641 candidate identities
  itself), so *any* observed privateId is fine.

### Auth key and Tile UUID

Both come from the Tile cloud REST API. With a session for your Tile account, fetch the
tile resource (`GET …/tiles/{tile_uuid}` — the response entry `TileResourceEntry` carries
`auth_key`). The app expects:

- `auth_key` → **Auth key** (16 bytes, base64 or hex)
- `tile_uuid` → **Tile UUID** (hex; this is *not* the BLE MAC and not the privateId)

The auth key + tile UUID pair unlocks:

- **v2 presence detection** — the scanner precomputes every rotating identity and matches
  advertisements against them, so a modern tile shows up even though its advertised ID
  keeps changing.
- **Phone → tile ringing** — the app opens a GATT session and sends the ring command.
  The BLE MAC is *not* known in advance: it is auto-learned from advertisements once the
  tile is in range. Until then, ringing that tile is refused with a notification.

### Expected TDT

Optional. Needed only for **tile-button → phone ring** (pressing the button on the tile
makes the phone ring). When set, the app subscribes to the tile's TDT characteristic
during the GATT session and reacts to button-press events. You can add it later via the
tile's **Edit** dialog; blank fields keep old values.

## Bulk-fetch keys from the Tile cloud

If you have several tiles, `tools/fetch_tile_keys.py` logs in to the Tile cloud
and prints every tile's **name, Tile UUID and auth key** in a table ready to
paste into the Add form:

```
pip install pytile
python tools/fetch_tile_keys.py        # prompts for email/password
# or: TILE_EMAIL=you@example.com TILE_PASSWORD=... python tools/fetch_tile_keys.py
```

Notes:

- Uses the **unofficial** Tile cloud API via [pytile](https://github.com/bachya/pytile);
  it may break without notice and is not affiliated with Tile/Life360.
- Credentials go only to `production.tile-api.com` and are never stored or printed.
- Labels/Pods are skipped (the cloud returns no details for them; LocalTrack
  treats them as detect-only anyway).
- **The output contains real auth keys — treat it like a password.** Don't paste
  it into chats, issues, or screenshots.
- Expected TDT is *not* available from the cloud; add it later via the Edit dialog.

## What each combination gives you

| You entered | Result |
|---|---|
| Private ID only | Presence detection for old-style (static-ID) tiles only |
| + Auth key + Tile UUID | v2 rotating-ID matching, phone → tile ring (once MAC is learned) |
| + Expected TDT | Full two-way: tile button press also rings the phone |

## Labels and Pods

Tile **Labels/Pods** have cloud UUIDs that start with `p!`. They are detected like any
other tile but **cannot be rung** — the ring path refuses them.

## Editing and removing

Tap a registered tile in the list to open its **Edit** dialog (rename, set/clear Expected
TDT). Removal deletes the entry including its learned MAC. The Diagnostics screen shows
each tile with its key masked and whether a TDT is configured (`tdt ✓` / `tdt ✗`).