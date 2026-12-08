# Step 1 — Karoo 3 as OpenBikeControl controller (direct mode)

For: a fresh Claude Opus agent working in `mLihs/Homewind-Bike-Computer` (`karoo3/`).
Status: concept, 2026-12-08. Part of the 3-step plan in `claude/VIRTUAL_SHIFTING_CONCEPT.md`
(Homewind project on claude.ai, not in this repo):
**1. OBC → Karoo (this file)** · 2. OBC → Homewind (Karoo shifts through Homewind) · 3. Zwift Click → Homewind.
Base: Karoo app 1.1.21 (`1a3486b`), OpenBikeControl protocol `2cfc96d`.

## Goal

The Homewind Karoo app gets a **direct mode for virtual shifting**: the Karoo itself announces an
OpenBikeControl (OBC) controller on the local network. MyWhoosh (and other OBC apps) connect to it,
and the AXS buttons shift gears via two new bonus actions. Homewind firmware is not involved.

This direct mode stays as a feature after step 2 (for Karoo users without a Homewind Touch).
In step 2 the app gets an automatic choice between "direct" and "via Homewind"; build step 1 so
that the shift target can be swapped later (one small interface, see Architecture).

Out of scope: Homewind firmware, Karoo → Homewind shifting, Zwift, steering, direct gear set,
hold-to-repeat.

## Clean room (binding)

- Allowed sources: the OBC specification repo (github.com/OpenBikeControl/openbikecontrol-protocol,
  MIT: `PROTOCOL.md`, `MDNS.md`; `examples/python` may be read to understand behaviour, not copied),
  the facts in this file, the Karoo app's own code, Android and karoo-ext documentation.
- **Forbidden:** opening, cloning, searching or fetching BikeControl
  (github.com/OpenBikeControl/bikecontrol), Swift Click or any other OBC / virtual-shifting
  implementation, and GitHub code search for OBC identifiers. If it happens by accident: stop, say
  so in the report, another agent writes the affected part.
- Every new source file starts with:
  `// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.`
  Commit messages of this feature repeat it.
- Before handover a separate reviewer agent (the only one allowed to read BikeControl) compares the
  new code with BikeControl's OBC files and reports only "no match" or locations.

## Protocol facts (verified with MyWhoosh 5.7.0, 2026-12-07/08, Mac mock device)

- mDNS service `_openbikecontrol._tcp`, TXT: `version=1`, `id=<unique, stable per install>`,
  `name=Homewind Karoo`, `service-uuids=d273f680-d548-419d-b9d1-fa0472345229`,
  `manufacturer=Homewind`, `model=Karoo 3`. Instance name `Homewind Karoo`.
  MyWhoosh resolves the device by hostname: keep the announced host unique per device.
- TCP port **36867** (OBC default); if busy, bind another and announce the bound port.
- MyWhoosh connects as TCP client. It finds the device by itself; the user enables OpenBikeControl
  in MyWhoosh and accepts the device.
- **MyWhoosh holds only one OBC controller** (the one started last wins). One client slot; a new
  connection replaces the old one.
- **No automatic reconnect** after the server restarts: the user reconnects in MyWhoosh's setup
  (also possible mid-ride).
- Device → app:
  - status `02 FF 01` on connect and every 30 s,
  - shift up `01 01 01` (press) then `01 01 00` (release); down `01 02 01` / `01 02 00`.
  - **MyWhoosh shifts on the press**; the release triggers nothing but must be sent (spec).
  - Send the release 100 ms after the press, as its own write (constant; may become 0 if test `d`
    shows press+release in one TCP segment works).
  - 5 shifts ~120 ms apart all arrive.
- App → device (parse as a stream; messages may be split or combined):
  - `0x04` app info: version, len + app id, len + app version, count + button ids (≤ 324 B).
    MyWhoosh sends `mywhoosh`, `5.7.0`, buttons `01 02 03 10–19 40`.
  - `0x00`, 1 byte, every 4 s (keep-alive, not in the spec): skip silently.
  - `0x03` haptic, 4 bytes: skip.
  - unknown type: drop the rest of the chunk, keep the connection.

## Architecture (in `karoo3/`)

- New package `io.homewind.karoo.shift`:
  - `ObcFrames` (pure Kotlin): encode press/release/status, streaming parser for app → device.
    Unit tests in `app/src/test` (split chunks, combined messages, max lengths, `0x00`, unknown type).
  - `ObcServer`: `ServerSocket` on a background thread/coroutine, `TCP_NODELAY`, one client,
    status timer, clean close. NSD registration via `NsdManager` (take a Wi-Fi multicast lock only
    if registration needs it on the Karoo).
  - `ShiftTarget` interface (`shift(dir)`, `state: StateFlow<ShiftState>`); `DirectObcTarget`
    implements it with `ObcServer`. Step 2 adds `HomewindTarget`.
  - `ShiftController`: queue (max 4), drops shifts older than 1.5 s, one shift at a time.
- `extension_info.xml`: bonus actions `shift_up`, `shift_down` (display names "Shift Up",
  "Shift Down"); `HomewindExtension.onBonusAction` routes them to `ShiftController`.
- Server lifetime: runs while the switch is on and the extension service runs; stops when the
  switch is turned off.
- `SettingsActivity`: switch **"Virtual Shifting (direct)"**, default off, stored in `Prefs`;
  one help line: "For MyWhoosh and other OpenBikeControl apps. In the app, enable OpenBikeControl
  and accept Homewind Karoo."
- No HTTP to Homewind in this step.

## State and display

| State | Meaning | Field text |
|---|---|---|
| `off` | switch off | `Off` |
| `waiting` | server running, no app since start | `No App` |
| `app` | app connected | app id, e.g. `MyWhoosh` |
| `lost` | app was connected, now gone | `Reconnect` |
| `nowifi` | Karoo not on Wi-Fi | `Wi-Fi off` (reuse the existing Wi-Fi handling) |

- New data field **"Shift"** (`homewind-shift`), same look as the existing fields (icon top left,
  title in capitals top right, value bottom right, Homewind Touch colours); value = state text,
  small shift counter.
- InRideAlert once on `app` → `lost` ("Shifting lost — reconnect in your app").
- Shift without app → alert "No app connected", max one per 10 s; the shift is dropped.
- Log every RX/TX with timestamps to logcat (tag `HomewindShift`) and, when a debug switch is on,
  to a file in the app's external files dir.

## Work packages

1. `ObcFrames` + unit tests.
2. `ObcServer` + NSD + `DirectObcTarget`; test against the Mac test tool's counterpart: run
   `examples/python/mdns_trainer_app.py` from the spec repo on the Mac as the "app" side.
3. Bonus actions, `ShiftController`, settings switch.
4. Data field "Shift", alerts, logging.
5. Maintainer test on the Karoo with MyWhoosh: single shifts, 5 quick shifts, reconnect after
   switch off/on, Wi-Fi drop, 30-min ride; network check (Karoo on 5 GHz, MyWhoosh device on
   another band, with and without the FRITZ!Repeater).
6. Independent code review, then clean-room check, then hand over.

Build as in `karoo3/README.md` ("Build and install"). **No version bump or release without the
maintainer.** Deliver on a separate branch (e.g. `feature/obc-direct`), never on `main`.

## Open points (ask the maintainer, recommendation first)

- Field name "Shift" or "Gears"? (Recommend: "Shift".)
- Show the shift counter in the field? (Recommend: yes, small, resets per ride.)
- Should the switch also appear in the field's tap action? (Recommend: no, settings only.)

## Report format

What was done, build result, test results with logs, review and clean-room results, open points,
next step. Short.
