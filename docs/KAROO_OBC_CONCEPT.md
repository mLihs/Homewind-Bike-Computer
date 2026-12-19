# Step 1 — Karoo 3 as OpenBikeControl controller (direct mode)

> Since 2026-12-19 the OBC code (frames, server, target, announcer) lives in the ride control
> library (`mLihs/homewind-ride-controler-lib`, copied to `karoo3/libs/ride-control`). The file
> names below describe the original app code.

For: a fresh Claude Opus agent working in `mLihs/Homewind-Bike-Computer` (`karoo3/`).
Status: **final**, rev 3, 2026-12-08 (independent review and maintainer decisions incorporated). Part of the 3-step plan in
`claude/VIRTUAL_SHIFTING_CONCEPT.md` (Homewind project on claude.ai, not in this repo):
**1. OBC → Karoo (this file)** · 2. OBC → Homewind (Karoo shifts through Homewind) · 3. Zwift Click → Homewind.
Base: Karoo app 1.1.21 (`1a3486b`), OpenBikeControl protocol `2cfc96d`. Branch: `feature/obc-direct`.

## Goal

The Homewind Karoo app gets a **direct mode for virtual shifting**: the Karoo itself announces an
OpenBikeControl (OBC) controller on the local network. MyWhoosh (and other OBC apps) connect to it,
and the AXS bonus buttons shift gears. Homewind firmware is not involved.

The direct mode stays after step 2 (for Karoo users without a Homewind Touch). In step 2 the app
chooses automatically between "direct" and "via Homewind"; build step 1 so the shift target can be
swapped (see Architecture).

Built **into the Homewind Karoo app**, not as a separate app (maintainer decision 2026-12-08), because
step 2 needs the automatic choice between direct and via Homewind inside one app.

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

## Protocol facts (verified with MyWhoosh 5.7.0, 2026-12-07/08, Mac mock device on port 8686)

- mDNS service `_openbikecontrol._tcp`, TXT: `version=1`, `id=<unique, stable per install>`,
  `name=Homewind Karoo`, `service-uuids=d273f680-d548-419d-b9d1-fa0472345229`,
  `manufacturer=Homewind`, `model=Karoo 3`. Instance name `Homewind Karoo`.
- **Port 47110** (maintainer decision 2026-12-08): IANA user/registered range (1024–49151),
  inside the unassigned block 47101–47556. The mDNS SRV record carries the port and MyWhoosh reads
  it (tested on 8686), so the value only needs to be free. Android's ephemeral range is
  32768–60999: if 47110 is busy, bind port 0 (system-chosen) and announce that; log the bound port.
- MyWhoosh connects as TCP client. It finds the device by itself; the user enables OpenBikeControl
  in MyWhoosh and accepts the device.
- **MyWhoosh holds only one OBC controller** (the one started last wins).
- **No automatic reconnect** after the server restarts or the connection drops: the user reconnects
  in MyWhoosh's setup (also possible mid-ride).
- Device → app:
  - status `02 FF 01` on connect and every 30 s,
  - shift up `01 01 01` (press) then `01 01 00` (release); down `01 02 01` / `01 02 00`.
  - **MyWhoosh shifts on the press**; the release triggers nothing but must be sent (spec).
  - Release 100 ms after the press, as its own write (constant; may become 0 if test `d` shows
    press+release in one TCP segment works).
  - 5 shifts ~120 ms apart all arrive.
- App → device (stream; messages may be split or combined):
  - `0x04` app info: version, len + app id, len + app version, count + button ids. Read all
    lengths from the bytes (declared values can exceed 32; worst case ~770 B).
    MyWhoosh sends `mywhoosh`, `5.7.0`, buttons `01 02 03 10–19 40`. `0x04` is optional in the
    spec: without it, show "App".
  - `0x00`, 1 byte, every 4 s (MyWhoosh keep-alive, not in the spec): skip, count only.
  - `0x03` haptic, 4 bytes: skip.
  - Unknown type: drop the rest of the chunk **and** any buffered partial message, keep the
    connection. Buffer cap ~1 KB, then close.

## Architecture (in `karoo3/`)

New package `io.homewind.karoo.shift`:

- `ObcFrames` (pure Kotlin): encode press/release/status; streaming parser. Unit tests.
- `ObcServer`: `ServerSocket` on 47110 (fallback: port 0), client sockets with `TCP_NODELAY`
  and a read timeout. **All socket I/O on one dedicated dispatcher/actor** (never on the binder
  thread of `onBonusAction` or the main thread), so status, press and release writes never
  interleave.
  - **Up to 2 clients**, every frame goes to all (spec: multiple connections). State `app` if any
    client sent `0x04` (or any client is connected → "App").
  - **RX watchdog:** once a `0x00` keep-alive was seen from a client, no RX for ~12 s → close it
    (half-open connections after Wi-Fi drops or when MyWhoosh switches controller).
  - Close all clients when `WifiWatcher.up` goes false.
  - Accept only site-local / link-local peers; rate-limit accepts (e.g. max 5 per 10 s).
  - If a client goes away between press and release, do not send the release to a new client.
- `NsdAnnouncer` behind an interface (so `ObcServer` is testable on the JVM with loopback sockets):
  - new `RegistrationListener` per registration; unregister before re-registering;
  - log the name returned in `onServiceRegistered` (Android may rename to "Homewind Karoo (2)");
  - the app cannot choose the mDNS hostname on Android 12 (`setHost` is ignored); verify on the
    Mac with `dns-sd -B _openbikecontrol._tcp` and `dns-sd -L "Homewind Karoo" _openbikecontrol._tcp`;
  - hold a Wi-Fi multicast lock while the server runs (permission exists; pattern in
    `Discovery.kt`); no re-registration needed after a Wi-Fi change (wildcard socket stays valid).
- `ShiftTarget` (swap point for step 2):
  ```kotlin
  interface ShiftTarget {
      val state: StateFlow<ShiftState>
      fun start()
      fun stop()
      suspend fun shift(dir: ShiftDir): ShiftResult   // Sent, NoApp, Off, Failed
  }
  ```
  `DirectObcTarget` implements it with `ObcServer` + `NsdAnnouncer`; the 100 ms press→release
  sequence lives here (OBC-specific). Step 2 adds `HomewindTarget`; `stop()` lets direct mode stop
  announcing when "via Homewind" is chosen.
- `ShiftController`: queue (max 4), drops shifts older than 1.5 s, one shift at a time, injectable
  clock; turns `ShiftResult` into alerts.
- `extension_info.xml`: bonus actions `shift_up`, `shift_down` ("Shift Up", "Shift Down");
  `HomewindExtension.onBonusAction` only enqueues.
- Settings: `SettingsActivity` switch **"Virtual Shifting (direct)"**, default off. `Prefs` gets a
  process-wide `StateFlow` for it (today `Prefs` has no listener), so the running service reacts.
  Help line: "For MyWhoosh and other OpenBikeControl apps. Enable OpenBikeControl in the app and
  accept Homewind Karoo. Works with AXS bonus buttons and Blips, not with the plain shift paddles."
- No HTTP to Homewind in this step.

### Usable without Homewind

Direct mode must work for users who never set up a Homewind: the settings switch, the server and the
"Virtual Shifting" field must not depend on a stored or connected Homewind host. Test it explicitly
with a fresh install and no Homewind configured.

### Isolation from the fan/sensor features

A fault in the OBC part must not affect the existing fields and actions: OBC runs on its own
dispatcher with a `SupervisorJob` and its own exception handler; nothing of it starts while the
switch is off; `onBonusAction` only enqueues. The package `shift` stays self-contained, so it could
later be moved to its own app.

### Server lifetime

The KarooExtension service is bound by the Karoo system and lives beyond rides. The server runs only
while **switch on AND Wi-Fi up AND (ride recording or paused, OR the Shift field / settings screen is
open)**. Stop in `onDestroy` and when any condition ends. (Maintainer decision 2026-12-08.)
Any visible Homewind field keeps the server running (switch on), not only the Shift field, and a
connected app keeps it running without any other user; when the last need ends, it stops after a
10 s grace. (Maintainer decision 2026-12-08.)

## Ride start and Wi-Fi

The Karoo turns Wi-Fi off when the ride app opens (README "Wi-Fi in the ride app"). A pairing made
before the ride dies, and MyWhoosh does not reconnect by itself. Documented order:
**open the ride app → turn Wi-Fi on → connect in MyWhoosh.**
The field shows `Wi-Fi off` (tap opens WifiActivity), and an alert comes on `nowifi` while recording.

## State and display

| State | Meaning | Field text |
|---|---|---|
| `off` | switch off | `Off` |
| `nowifi` | Karoo not on Wi-Fi | `Wi-Fi off` (tap → WifiActivity) |
| `waiting` | server running, no app since start | `No App` |
| `app` | app connected | cleaned app id (printable, ≤ 32 chars; `mywhoosh` → `MyWhoosh`), or `App` |
| `lost` | app was connected, now gone | `Reconnect` |

- New data field **"Virtual Shifting"** (`homewind-shift`; check the title fits small field
  sizes, shorten only if it is cut) as its **own `DataTypeImpl`** (maintainer decision 2026-12-08), not
  `HomewindGraphicField`: that base class acquires a Homewind connection (`FieldLifecycle.kt` ~68)
  and shows Homewind's "Set up"/"Offline" block when Homewind is not connected (~109), which is
  wrong in direct mode. Reuse only `Card`, `Rounded`, the colours and the render throttle
  (`MIN_RENDER_MS`); same look as the other fields.
  - **Content: state text plus two tap keys "+" (Shift Up) and "−" (Shift Down)**, like the
    existing Keys field (`KeysField`, `FanFields.kt` ~116); no counter (OBC delivers no gear
    number). Maintainer decision 2026-12-08.
  - Own `ActionCallback`s `ShiftUpAction` / `ShiftDownAction` that only enqueue into
    `ShiftController` — not the existing `TapAction` base (`TapActions.kt`), which calls
    `HomewindRuntime.attach` and would pull in a Homewind connection.
  - Keys disabled look (no tap effect) while the state is not `app`; a tap then shows the
    "No app connected" alert like a bonus action.
  - Same behaviour as the AXS bonus actions `shift_up` / `shift_down` (one path, one queue).
- Alerts with their own InRideAlert id `homewind-shift` (fan alerts use `homewind`):
  - once on `app` → `lost`: "Shifting lost — reconnect in your app" (rate-limited if it flaps),
  - on `nowifi` while recording,
  - shift without app: "No app connected", max one per 10 s; the shift is dropped.
- Logging: RX/TX with timestamps to logcat (tag `HomewindShift`) and, with a debug switch, to a file
  in the app's external files dir. Keep-alives only counted.

## Work packages

1. `ObcFrames` + unit tests (split/combined messages, max lengths, `0x00`, unknown type, buffer cap).
2. `ObcServer` + `NsdAnnouncer` + `DirectObcTarget`; JVM tests with loopback sockets (2 clients,
   watchdog, split writes, peer filter). Add `kotlinx-coroutines-test` for `ShiftController`.
3. Bonus actions, `ShiftController`, settings switch with `StateFlow`, server lifetime.
4. "Virtual Shifting" field, alerts, logging.
5. Smoke test from the Mac: `dns-sd -B/-L`, then `examples/python/mdns_trainer_app.py` from the spec
   repo (connect, `0x04`, single frames only — its reader mis-parses combined frames).
6. Maintainer test on the Karoo with MyWhoosh (acceptance): single shifts, 5 quick shifts, ride
   start with Wi-Fi off → on → connect, switch off/on, Wi-Fi drop, another controller chosen in
   MyWhoosh, process death, 30-min ride; network check (Karoo on 5 GHz, MyWhoosh device on another
   band, with and without the FRITZ!Repeater).
7. Independent code review, then clean-room check, then hand over.

Build as in `karoo3/README.md` ("Build and install"). Permissions: nothing new needed (INTERNET,
ACCESS_WIFI_STATE, CHANGE_WIFI_MULTICAST_STATE exist); no foreground service needed.
**No version bump or release without the maintainer.** Work on `feature/obc-direct`, never on `main`.

## Decisions (2026-12-08)

- Inside the Homewind Karoo app, usable without Homewind, isolated from the fan/sensor features.
- Port 47110 (IANA registered range, unassigned block 47101–47556), fallback system-chosen port.
- Own "Virtual Shifting" field (not `HomewindGraphicField`).
- OBC server only around rides and while the field/settings are open.
- No restriction to known Wi-Fi networks; peer filter: local network only.
- Field shows state plus "+"/"−" tap keys, no counter (OBC returns no gear number).
- **Max 2 client slots** (maintainer decision 2026-12-08; the OBC server on the Karoo accepts
  at most two app connections at once, so MyWhoosh can reconnect immediately while an old, dead
  connection is not yet cleaned up by the watchdog).

## Report format

What was done, build result, test results with logs, review and clean-room results, open points,
next step. Short.
