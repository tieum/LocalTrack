#!/usr/bin/env python3
"""Fetch Tile UUID + auth key for every tile on your Tile account.

Prints values ready to paste into LocalTrack's Add form (see
docs/adding-tiles.md). Labels/Pods are skipped: the cloud returns no details
for them, and LocalTrack treats them as detect-only anyway.

This uses the UNOFFICIAL Tile cloud API through pytile
(https://github.com/bachya/pytile). It is not affiliated with or endorsed by
Tile or Life360, and the API may change or stop working at any time.

Usage:
    pip install pytile
    python tools/fetch_tile_keys.py                      # prompts for credentials
    TILE_EMAIL=you@example.com TILE_PASSWORD=... python tools/fetch_tile_keys.py

Credentials are sent only to production.tile-api.com (via pytile) and are never
stored or printed. Treat the output as secrets: an auth key lets anyone ring
your tile, so don't paste it into chats, issues, or screenshots.
"""

from __future__ import annotations

import asyncio
import getpass
import os
import sys

try:
    from aiohttp import ClientSession
    from pytile import async_login
    from pytile.errors import InvalidAuthError, RequestError
except ImportError:
    sys.exit("pytile is required:  pip install pytile")


async def main() -> int:
    email = os.environ.get("TILE_EMAIL") or input("Tile account email: ")
    password = os.environ.get("TILE_PASSWORD") or getpass.getpass(
        "Tile account password: "
    )

    async with ClientSession() as session:
        try:
            api = await async_login(email, password, session)
            tiles = await api.async_get_tiles()
        except InvalidAuthError:
            print("Invalid credentials.", file=sys.stderr)
            return 1
        except RequestError as err:
            print(f"Tile cloud request failed: {err}", file=sys.stderr)
            return 1

    if not tiles:
        print("No tiles found on this account.")
        return 0

    rows = []
    for tile in tiles.values():
        # pytile's Tile object doesn't expose auth_key yet; the raw cloud
        # response (tiles/{uuid} details) carries it.
        result = tile._tile_data.get("result", {})  # noqa: SLF001
        auth_key = result.get("auth_key") or "(none — cloud returned no key)"
        rows.append((tile.name, tile.uuid, auth_key))

    name_width = max(len(name) for name, _, _ in rows)
    print()
    print(f"{'Name'.ljust(name_width)}  {'Tile UUID':<16}  Auth key")
    for name, uuid, auth_key in sorted(rows):
        print(f"{name.ljust(name_width)}  {uuid:<16}  {auth_key}")
    print(
        "\nPaste into LocalTrack's Add form: Tile UUID -> 'Tile UUID' field,\n"
        "auth key -> 'Auth key' field. Expected TDT is not available from the\n"
        "cloud — see docs/adding-tiles.md."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(asyncio.run(main()))