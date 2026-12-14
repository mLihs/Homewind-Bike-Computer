# Homewind Karoo — fan control on the Karoo 3, no Homewind hardware

> **Current state at a glance (2026-12-13; later decisions below override earlier sections):**
> - **When fans run:** only while a ride is recorded (paused counts). An open Homewind field or the settings screen shows status but never starts the fans. Ride end: cool-down, then off. The "Homewind start/stop" field / bonus action stops them at once; every new ride starts with control on.
> - **FTP:** from the Karoo profile by default, or a manual value (100..500 W) in the settings. Same for the HR range: "Use from Karoo" or "Manual".
> - **Hybrid available:** a heart rate sensor and a power meter (or trainer) saved and enabled on the Karoo, switched on in the ride profile, and FTP > 0; silent power during a ride → runs as Smart.
>
> **Names (decision 2026-12-13):** the mode described here is called **Homewind Karoo** (until then: "Homewind Light"); the mode with a Homewind device is **Homewind Companion**. This text was renamed throughout. Identifiers keep the old word: branch `feature/homewind-light`, package `light`, prefs keys `light_*`, field type id `homewind-light-settings`, log tag `HomewindLight`.

For: a fresh Claude Opus agent working in `mLihs/Homewind-Bike-Computer` (`karoo3/`).
Status: **final**, rev 4, 2026-12-12 (two independent reviews and maintainer decisions incorporated).
Base: Karoo app 1.6.2 (`9ed9be5`), karoo-ext `3cc9537`, Homewind firmware `main` (SmartMiFanAsync 3.0.0,
DysonFanAsync 0.3.0, FanCommon 1.0.0). Branch: `feature/homewind-light`.

## Goal

The Homewind Karoo app gets a second operating mode, **Homewind Karoo**: the Karoo itself controls
up to 4 Xiaomi or Dyson fans over Wi-Fi, following heart rate (and power in Hybrid), with no ESP32
Homewind in the setup.

- Input: the sensors paired on the Karoo, read through karoo-ext streams. No scanning.
- Logic: the Homewind fan modes Pure, Smart, Hybrid with plus/minus, ported from the Homewind
  firmware to Kotlin.
- Output: the Homewind fan drivers, ported from SmartMiFanAsync 3.0.0 (Xiaomi miIO over UDP) and
  DysonFanAsync 0.3.0 (local MQTT), both on FanCommon.
- Setup: brand, fan slots, cloud login and test in the app's settings. No web UI.
- Wi-Fi: as today in the app (`WifiWatcher`, field text *Wi-Fi off*, tap opens `WifiActivity`).

**Out of scope:** sensor relay (BLE peripheral), trainer proxy, Zwift Click emulation, Touch,
firmware changes. Virtual Shifting and Steering stay as they are and work in both modes.

## How it fits the app

**Demo mode** shows the pattern: `demoLoop` feeds a simulated `HomewindState` into the same
`FieldState`, and the fields render it unchanged. It is not a ready hook, though:
- `startLoop()` checks `Prefs.demoMode` only once, when the loop starts.
- `demoAction()` only takes a `DemoRide`.
- `HomewindActions.step()` / `cycleMode()` go to HTTP via `liveHost()` unless `demo()` is true.

So the hook has to be built (work package 4):
- A `LocalSource` interface (`tick`, `step(dir)`, `cycleMode()`, `stop()`), implemented by
  `DemoRide` and by the new `LightEngine`.
- `startLoop()` picks one source: Demo, Light or device (`connectLoop` + `sampleLoop`).
  `HomewindActions` branches on the active local source instead of `demo()`.
- Switching mode in the settings calls `reconnect()`. **Demo wins** over Light (demo is for photos
  and needs no fans).
- Light writes History samples itself, like `demoLoop` does, so both graphs work.
- `Link` today has no value for Light states (*No fans*, *No HR*), and `demoLoop` always sets
  `CONNECTED`/fresh. Add these as new `Link` values with their texts in `Display.kt`.

Fan fields, graphs and the bonus actions `plus`, `minus`, `mode` then render without changes.

**`KarooSystemService`:** today only `HomewindExtension` holds one (private). The engine gets the
extension's instance passed in (no second connection); its stream consumers and the `UserProfile`
consumer are removed in `stop()` and on `releaseAll()`.

**Shared connection state:** `HomewindExtension` re-adds its consumers inside the `connect`
callback. The engine's consumers must be re-added there too, or they are lost after a reconnect.
Publish the connection state and the latest `UserProfile` as process-wide `StateFlow`s, so the
engine and the settings screen (initial HR range, FTP hint) can read them.

Facts from karoo-ext (`3cc9537`) the design relies on:
- `DataType.Type.HEART_RATE`, `POWER`, `CADENCE` as streams (`addConsumer` with
  `OnStreamState.StartStreaming`).
- `UserProfile` carries `ftp`, `maxHr`, `restingHr`, `heartRateZones`, `powerZones`.
- There is no effect to keep Wi-Fi on (karoo-ext issue #103, open). Wi-Fi stays a user step.

## Operating mode

- Settings: one choice at the top, **"Fans controlled by"**: `Homewind Companion` (today) or
  `This Karoo (Homewind Karoo)`. Default: `Homewind Companion` for existing installs; for a fresh
  install with no Homewind saved, the setup screen offers both.
- **Never both.** In Light, `connectLoop` and `sampleLoop` do not run (no device connection); the
  runtime loop itself runs with `LightEngine` as its source. In device mode the engine never starts.
- Setup hint in Light: "If a Homewind Companion controls the same fans, turn it off or remove the fans
  there. Two controllers fight over the fan speed."
- Fields that only exist with a device (Apps, Sensors, sensor cards, speed) show *Homewind Companion*
  in Light, like today's *Set up* text. They are not hidden (field picker stays the same).

## Engine lifetime

*(Superseded for fan control by decision C of 2026-12-12 afternoon: fans are controlled only while a
ride is recorded. The rule below still decides when the engine runs to show status.)*

Same rule as the device connection today: the engine runs while **Light is on AND (ride recording
or paused, OR a Homewind field / the settings screen is open)**, and stops 10 s after the last need
ends. Fans are only sent commands while Wi-Fi is up.

Stop and restart (maintainer decision 2026-12-12: cool-down, then off):
- Pause: the engine keeps running on the last valid values; Smart and Hybrid cool down as usual.
- **Stop ramp** (ride end, 10 s after the last field closed): the firmware has no stop ramp, so it is
  new. The engine holds an extra need key `stopping` and stays alive through the ramp: fall at the
  set cool-down's rate (`fanFallRatePerMin`, 30/25/20/15/10 % per minute; Pure has no fall rate and
  uses cool-down 0 = 20 %/min) down to the fan minimum, then "off". Maximum 5 min, then "off".
  95 % → 25 % takes about 2.5–7 min. A ride starting during the ramp ends it and normal control
  takes over.
- **Off at once** (no ramp): `onDestroy`, Light switched off, Demo switched on.
- **Process death or service kill:** no stop command can be sent, the fans stay at their last speed.
  A persisted flag `light_engine_active` is set when the engine starts and cleared after a clean
  stop. On the next service start, only if the flag is set: wait for the first `RideState`; if
  recording, take over normally, otherwise send "off" once and clear the flag. A normal Karoo boot
  with Light on sends nothing. Document the limit in the README.
- **Wi-Fi down when "off" is due** (stop, ramp end, HR fail-safe): queue a pending "off" and send it
  when Wi-Fi comes back; keep the `light_engine_active` flag set until it went out. Document it.
- HR lost: same fail-safe as Homewind (ported as is).
- **Bonus action or field tap while no engine runs:** only change the stored setting (range, mode);
  do not start the engine for it (unlike `runDemo`, which acquires and releases).

## Fan logic (port)

- Source (Martin's own code, Homewind firmware): `src/core/FanBlend.h` (pure, host-tested in
  `tests/fan_blend_test.cpp`), `FanHRAdapter`, `HeartRateSettings` (limits 50/200),
  `FanModeSettings`, `docs/FAN_POWER_HR_CONCEPT.md`, `tools/fan_blend_sim.py`. Port the
  behaviour **unchanged**: modes, HR range with limits 50/200 bpm, plus/minus = shift range ±5 bpm
  with fixed span, Hybrid rules (blocked without power source or HR span < 30 bpm; power stale →
  behaves like Smart), cool-down XS…XL, update interval, minimum fan speed, power filter and heat
  memory, HR fail-safe.
- `HeartRateSettings` rules apply to every change: limits 50..200, `MIN_GAP` 10 (max − min ≥ 10),
  same validation as `requestMin` / `requestMax`.
- Pure Kotlin in `io.homewind.karoo.light.logic`, no Android types, injectable clock.
- **Parity tests:** port the cases from `tests/fan_blend_test.cpp`, and generate golden traces
  (HR/power in, fan % out) from the host-built C++ (or `fan_blend_sim.py`) and replay them in Kotlin
  unit tests. `DemoRide` can drive an end-to-end test.
- Power input: raw `POWER` stream; the Homewind filter does the smoothing. Hybrid counts as
  "configured" when the power stream is not `NotAvailable` and FTP > 0.

Settings in Light (stored in `Prefs`, each with a process-wide `StateFlow` like `virtualShifting`):

| Setting | Default |
|---|---|
| Mode | Pure |
| HR min / max | from the Karoo profile HR zones (decision 2026-12-12): zone 2 start / zone 4 end, read **once** when Light is first set up (later profile changes do not move the range; a "Take from Karoo profile" button reads them again). Zones missing or invalid → firmware defaults 80/160. Clamp to 50..200, enforce `MIN_GAP` 10. Span < 30 → the setup shows that Hybrid is blocked. Then editable and shifted by plus/minus |
| FTP (Hybrid) | *(Revised by decision F, 2026-12-12 afternoon: Karoo profile value by default, or a manual value 100..500 W.)* Original: **only** the Karoo profile `ftp`, read live, no own value (decision 2026-12-12). Clamped to the firmware range 100..500 W (`kFanFtpMinW`/`kFanFtpMaxW`, used for the `maxW` clamp in `FanBlend`); the setup shows the value actually used. If it is 0: Hybrid is blocked (like no power source) and the setup shows "Set FTP in your Karoo profile" |
| Cool-down | `cooldown` 0 (firmware range −2..+2, shown as XS…XL) |

Not a setting: the update interval is the firmware constant `FANHR_UPDATE_INTERVAL_MS` (3000 ms);
port it as a constant.

The agent completes this table from the firmware's fan settings and stops for Martin's decision if
a setting has no obvious default.

## Fan drivers (port)

Package `io.homewind.karoo.light.fan`, interface:

```kotlin
interface FanDriver {
    val dots: StateFlow<List<FanDot>>        // ON, OFF, ERROR, EMPTY per slot
    suspend fun apply(targetPct: Int, on: Boolean)   // all configured slots
    suspend fun test(slot: Int): FanTestResult
    fun stop()
}
```

**Port sources:** SmartMiFanAsync, DysonFanAsync and FanCommon are separate libraries (firmware
`library.properties` `depends`), not inside the firmware repo. Port from the versions the firmware
requires: github.com/mLihs/SmartMiFanAsync ≥ 3.0.0, DysonFanAsync ≥ 0.3.0, FanCommon ≥ 1.0.0. If a
repo or tag is not reachable, stop and ask Martin for it.

**Engine and setup at the same time:** all fan I/O goes through one driver instance on one
dispatcher. A slot "Test" in the setup is serialised through it; "Save" pauses the engine, writes,
reloads the driver with the new list and resumes.

**Xiaomi (miIO):**
- Port from SmartMiFanAsync 3.0.0 with FanCommon: handshake with configurable TTL (60 s), AES-128-CBC with the
  token-derived key/IV (javax.crypto), the model catalog and property mapping (supported models as
  in Homewind; Smart Standing Fan 2 Lite not supported), device error replies reported, not fatal.
- Fixed 4 slots, slot index = stored index, no compaction on remove.
- UDP sockets bound to the Wi-Fi network with `network.bindSocket(DatagramSocket)`. `WifiWatcher`
  does not expose its `Network` today; add an accessor. Commands only on change or as keep-alive
  at the firmware's interval.

**Dyson (local MQTT, port 1883, no TLS):**
- Port from DysonFanAsync 0.3.0: CONNECT with serial/credential, topics from the product type,
  the fan commands Homewind sends.
- Minimal MQTT 3.1.1 client ported from `tools/dyson_probe/mqtt_min.h` with the cases from
  `tests/dyson_mqtt_min_test.cpp`. A third-party MQTT library needs Martin's approval and a licence check first.
- Hot+Cool models: the heating must be off in the Dyson app beforehand (no Hot+Cool test device).
  Say so in the setup and the README.

**Finding the fan:**
- Stored IP first.
- Dyson: then mDNS `_dyson_mqtt._tcp` via NSD (multicast lock pattern from `Discovery.kt`).
- Xiaomi: then a miIO hello to the broadcast address (hold the multicast lock). May not cross bands or the repeater; if it
  fails, the fan shows ERROR and the setup offers "Find again" (cloud list carries `localip`).
- A found new IP is saved.

## Fan setup in the app

New screen **Fans** (from Settings, only in Light). Same rules as `FAN_SETUP_MODE_CONCEPT.md`
(Homewind project), adapted to Android:

- Brand: Xiaomi or Dyson. Switching brand removes the stored fans on save (one reset action,
  no separate "Fan Reset").
- 4 slots: name, model, IP or "free"; remove, replace, add from account, add by hand, edit, test.
  Everything is a draft until **Save**; Save writes brand and list in one commit.
- **Xiaomi login: QR only.** The Karoo shows the QR from the Xiaomi login URL, the user scans it with
  Mi Home on the phone, the app long-polls. Region list: "Automatic" first (all 8 regions, Europe
  first), then single regions. Keep only models from the fan catalog.
- **Dyson login:** e-mail → code by mail → code and password → device list. Only devices with a
  fan function; the user never has to know the product type (taken from the cloud).
  Never call `/v2/authorize/iot-credentials`.
- Port the login and crypto from the shipped firmware code `src/fansetup/Fs*` (RC4 with 1024-byte
  drop, SHA-1 signature, Dyson AES-256-CBC with lenient padding), with the vectors from `FsSelfTest`
  and `tools/fan_setup_host` as Kotlin unit tests. `tools/fan_setup_proto` is the older prototype.
- **HTTPS only for the clouds:** `network_security_config.xml` allows cleartext for the whole app
  (`base-config`, needed for Homewind on the LAN). Add a `domain-config` with cleartext off for the
  Xiaomi and Dyson cloud hosts, and use a separate OkHttp client for the clouds with
  `followSslRedirects(false)` and redirects followed by hand (collect all `Set-Cookie`).
- **Never stored or logged:** password, mail code, `ssecurity`, `serviceToken`, `passToken`, cookies,
  Dyson bearer. Best effort to keep them short-lived: OkHttp and JSON bodies use `String`, so they
  cannot be reliably zeroed; drop all references after save or cancel.
- **Stored:** what Homewind stores per fan (token / credential, type, IP, name, model, on/off).
  `allowBackup=false` is already set for the whole app. Tokens and credentials are encrypted with
  an Android Keystore AES-GCM key before they go into app-private storage; never in logs (length
  and first/last 4 characters only).
- Text input on the Karoo works but is slow; the Dyson password field gets a show/hide toggle.
- UI language English, like all Homewind UI.
- Legal note in the setup and README: both cloud interfaces are unofficial; each user logs in
  themselves, there is no Homewind server in between.

## State and display

`LightEngine` fills `HomewindState`:

| Field | Source |
|---|---|
| `mode`, `effective` | engine (effective = Smart when Hybrid is blocked or power stale) |
| `hrMin`, `hrMax`, `limit` (`HrLimit?`) | settings, limits 50/200 |
| `heartRate` | HR stream |
| `targetOn`, `targetPct` | engine |
| `ftpW` | manual FTP if set, else `UserProfile.ftp` |
| `cooldown` | settings |
| `fans`, `fansKnown` | driver dots |

Field texts in Light: *Wi-Fi off* (as today), *No fans* (none set up), *No HR* (HR stream not
streaming), fan dot ERROR per unreachable fan. Alerts: own InRideAlert id `homewind-light`, once
when all fans become unreachable during a recording (rate-limited).

Logging: tag `HomewindLight`, commands and replies with timestamps, no secrets.

## Isolation

- Package `io.homewind.karoo.light` stays self-contained (logic, fan, setup), on its own dispatcher
  with `SupervisorJob`. Nothing of it starts while Light is off.
- Device mode, Virtual Shifting and Steering must behave exactly as in 1.6.2 when Light is off.
  Regression check: existing unit tests plus a short ride in device mode.

## Work packages

1. **Logic port** (`light.logic`) with parity tests. No Android, no network.
2. **Xiaomi driver** with unit tests (packet encode/decode, handshake, TTL) and a fake fan on the
   JVM (UDP loopback); `tools/miio_fake` in the firmware repo is the reference. Then on hardware:
   Martin's Xiaomi fans.
3. **Dyson driver** with the MQTT client, fake broker test (reference `tools/dyson_fake_broker`),
   then on the TP09.
4. **Engine + `HomewindRuntime` hook**: Light as second source next to device and demo; bonus actions;
   lifetime rule; streams and `UserProfile`.
5. **Fan setup screen**: first a click dummy with sample data for Martin's approval of flow and
   texts, then cloud login port with tests, then slots and save.
6. **Fields and alerts** in Light (texts, dots, *Homewind Companion* on device-only fields).
7. **Maintainer test on the Karoo** (acceptance): setup with both brands, 60-min ride in Pure, Smart,
   Hybrid; plus/minus/mode from bonus buttons and fields; Wi-Fi off at ride start → on; a fan
   unplugged mid-ride; fan IP change; process death; Karoo on 5 GHz with fans on 2.4 GHz, with and
   without the FRITZ!Repeater; switch back to device mode.
8. **Independent code review** (bugs, security), then hand over.

Build as in `karoo3/README.md`. Permissions already in the manifest are enough (INTERNET,
ACCESS_NETWORK_STATE, ACCESS_WIFI_STATE, CHANGE_WIFI_STATE, CHANGE_WIFI_MULTICAST_STATE). **No version bump or release without
Martin.** Work on `feature/homewind-light`, never on `main`.

## Clean room

Only Martin's own code (Homewind firmware incl. `src/fansetup`, SmartMiFanAsync, DysonFanAsync,
FanCommon, this app), Android and karoo-ext documentation and this file. Do not open or copy python-miio,
libdyson, opendyson, libdyson-rest or any other fan-control implementation. If it happens by
accident: stop and say so in the report.

Lineage: `FsDyson.h` and the firmware's `THIRD_PARTY_NOTICES.md` state that the Dyson login and
MQTT were written from the behaviour documented by opendyson and libdyson-rest. Carry that notice
into the app's notices (README / about screen) with the port.

## Decisions (2026-12-12)

1. UI name: **Homewind Karoo**.
2. Every stop: cool-down to the fan minimum, then off.
3. HR range: initial values from the Karoo profile HR zones.
4. FTP: only from the Karoo profile, no own setting. *(Revised 2026-12-12 afternoon, decision F: manual value possible.)*
5. Built into the existing Homewind Karoo app, not a separate app. Confirmed after a separate check
   (2026-12-12): field and bonus-action ids contain the extension id (`TYPE_EXT::<extensionId>::<typeId>`),
   so only one app keeps field layouts and button mappings when a user moves from Light to a
   Homewind Companion; only one app can guarantee one fan controller and one OBC announcer; one release
   pipeline instead of two. Device-only settings are hidden while Light is on.
6. Licence: same PU/CU model as Homewind.

## Report format

What was done, build result, test results with logs (no secrets), review and clean-room result,
open points, next step. Short.

---

## Implementation notes and deviations (2026-12-12, work packages 1–6)

State: implemented on `feature/homewind-light` (draft PR, not released). Work packages 7 (maintainer test on the Karoo) and 8 (independent review) are open. Port sources: Homewind firmware 3.0.10 `a9da9bf`, SmartMiFanAsync 3.0.0 `1572594`, DysonFanAsync 0.3.0 `288d45a`, FanCommon 1.0.0 `f340003`; karoo-ext 1.1.9 `26e1d1c` (the version CI builds against; `UserProfile` and the streams used exist there).

Where the code differs from the text above, and why:

**Interfaces**

1. `FanDriver.apply(targetPct, on, force)` returns `Boolean` (every set-up fan acknowledged) and takes `force` (fail-safe OFF is sent even when it repeats the last command). `FanDriver.retryNow()` was added (Wi-Fi is back). Needed for "keep the flag set until the OFF went out".
2. `LocalSource` has `state()` and `link()` besides `tick`, `step`, `cycleMode`, `stop`: the fields need the state right after a key press, and Light needs its own link texts.
3. `FieldState.light` marks Homewind Karoo for the fields; device-only fields are marked with `deviceOnly` in the field base class. On these fields *Wi-Fi off* still wins over *Homewind Companion* (the tap target).
4. Per fan there is a "Use this fan" switch (the stored on/off of Homewind).

**Fan logic**

5. Heart rate, power and cadence are sampled once a second from the latest stream value, not per stream event. The Karoo's stream state decides when a sensor is lost: anything but `Streaming` (Searching, NotAvailable, Idle), or the Karoo system disconnecting, is a loss at once (heart rate: fail-safe; power: stale 3 s later, Hybrid runs as Smart). Event age is a backstop only: a stream that says `Streaming` but has delivered no event for 10 s (`STREAM_STALE_MS`; 30 s until 2026-12-14) counts as lost too. Measured in a 50-minute ride on 2026-12-14: heart rate events every 1.01 to 1.02 s on average with a longest gap of 1.4 s, power and cadence every 1.02 to 1.07 s with a longest gap of 2.4 s (one burst at ride start), so 10 s is more than four times the longest gap seen. The limit is long because karoo-ext 1.1.9 only asks sensor providers to emit at 1 Hz, does not promise consumers an event while the value is unchanged, and `DataPoint` has no timestamp; a steady heart rate or ERG power for many seconds is normal. The interval between stream events is logged once a minute per stream (tag `HomewindLight`, "stream … interval: n intervals, min/avg/max"); the constant may be lowered once the measured interval is known (checklist item 15).
6. Hybrid is also blocked when the HR stream is `NotAvailable` (the firmware's `no_hr_sensor`). Without a running engine (bonus action outside a ride) only FTP and HR span are checked, because the stream states are not known then.
7. The firmware tracks what each fan acknowledged inside `FanHRAdapter`; here the logic keeps one sent state for all fans and the driver brings single fans back to it. The firmware's max-speed latch is not ported (it only suppresses repeats that the single sent state cannot produce).
8. Pure without HR: as in the firmware, the fail-safe is checked every 5 s, so OFF comes within 5 s of the HR loss, and once more 10 s later.
9. Stop ramp: fan minimum 25 % in all modes (Pure too); a speed at or under 25 % goes off at once; steps of 3 points, at most one per 3 s. When the ramp is over the engine stays off (the logic does not run again, whatever the sensors say) and the loop ends at once, without the 10 s grace; only a new need (ride, field, settings) brings normal control back.
10. *No HR* is shown when the logic is in its fail-safe (no heart rate and no Hybrid presence), not for every moment the HR stream is not streaming: in Hybrid the fans keep running while the rider pedals, and the field then keeps showing the fan speed.
11. Golden traces: the `FanBlend` part is the firmware's own `FanBlend.h`, compiled unchanged. The command stage in the generator (`karoo3/tools/light_golden`) is a **hand transcription** of `FanHRAdapter.cpp`, which needs Arduino and cannot be built on a host. So the traces prove parity with the firmware for `FanBlend`; for the command stage they prove that the Kotlin port and a C++ transcription made by the same hand agree. A review of the transcription against `FanHRAdapter.cpp` is still worth doing.

**Drivers**

12. "Keep-alive at the firmware's interval": Xiaomi gets a hello when nothing was exchanged for the handshake TTL (60 s); Dyson gets the MQTT PINGREQ after 25 s without sending (keep-alive 30 s), as DysonFanAsync does. This is also how an unplugged fan is noticed while the speed does not change.
13. Retries: 15 s apart for the first three (the firmware's recovery interval), then every 60 s without end; the firmware stops after three until Wi-Fi returns or a reboot. A ride should get its fan back when it is plugged in again.
14. A connection check from the setup ("Test") of a fan that is not in the saved list (new address or key) uses its own short-lived link, not the engine's driver instance; setup tests and the final OFF are serialised with a mutex. A saved fan is tested through the engine's driver.
15. Fan addresses must be dotted IPv4; nothing in the drivers resolves host names.

**Engine lifetime**

16. `light_engine_active` is set when the engine starts with at least one fan, as specified. In addition, an engine that starts while fans may still run from before (flag set, or a restart after a settings change) switches them off after 5 s if its own logic has no reason to run them. This covers "process death during a recording, HR gone".
17. An OFF that is owed (stop without all fans acknowledging, Wi-Fi down, process death) is retried with backoff (3 s doubling to 30 s) for up to 15 minutes while the process lives. `light_engine_active` is cleared only when every fan acknowledged or that window is over; a process that dies meanwhile retries at its next start. The OFF goes to the list the fans were driven from, so fans removed in the setup meanwhile get it too (kept in memory only: a process death loses the OFF for removed fans). It is dropped once device mode is on and connected to a Homewind, so it cannot switch off fans the device drives by then; the first OFF at the switch always goes out.
18. Save in the fan setup gives the engine a driver for the new list; fans that stay in the list keep running and get the current target again (no OFF round, review 2026-12-12). Only fans that left the list or were switched off in it get an OFF, as an owed one (see 17). Saves in quick succession are merged into one. An address the engine found while the Fans screen was open is kept at Save unless that fan's address was edited there.
19. The alert `homewind-light` appears once per outage and at most every 5 minutes, only while recording.

**Setup**

20. The click dummy is a mode of the real Fans screen ("Fan setup preview (sample data)" in the settings): sample fans, no login, no fan I/O, nothing saved. **The flow and the texts still need the maintainer's approval**; the concept asked for that before the login port.
21. The Dyson login has an "Account country" field (as the Homewind web setup has); the culture is built from the Karoo's language and that country.
22. The Karoo draws the Xiaomi QR code itself from `loginUrl`, so an answer without `loginUrl` is refused (the firmware lets the browser load Xiaomi's QR image).
23. "First set up" for the HR range means: the first time the Karoo profile is read while Light is on and no range is stored. Until then 80/160 is used without being stored.
24. The settings screen keeps the engine running while it is open in Light (the concept's lifetime rule); the Fans screen does the same.

**Notices**

25. The firmware's Xiaomi login follows the Xiaomi-cloud-tokens-extractor (MIT); that notice is carried into `karoo3/THIRD_PARTY_NOTICES.md` together with the Dyson lineage named above.

**Clean room:** ported only from the Homewind firmware, SmartMiFanAsync, DysonFanAsync, FanCommon, this app, and the Android and karoo-ext documentation. No third-party fan-control or OBC implementation was opened, cloned, fetched or searched.

**Not verified:** nothing ran on a Karoo or against a real fan or cloud. Unit tests cover the logic (parity with the firmware), the codecs, the drivers against a fake fan and a fake broker, the engine, and the cloud logins against a fake cloud with the firmware's vectors. The Android parts (settings and Fans screens, Keystore store, NSD, stream consumers, lifetime) are compiled by CI only.

---

## Decisions 2026-12-12 afternoon (after the first test on the Karoo, beta.80)

Martin tested the beta on his Karoo: install, Xiaomi and Dyson setup, fans following heart rate work. These decisions change the concept above; where they differ, they win.

A. **Start screen with two mode tiles.** *(Replaced by the decisions of 2026-12-13 below.)* "Homewind" (a Homewind Companion) and "Homewind Karoo", each with a status badge (Homewind: Connected / Not reachable / Not set up; Light: Controlling fans / Ready / No fans set up). Tapping a tile selects the mode and shows only its settings. "Extras" (Virtual Shifting, Steering) apply to both modes; diagnosis and demo sit low on the page. Mode switching keeps its rules (never both, OFF at once, `reconnect()`). Replaces "Fans controlled by".

B. **Fans screen without draft.** Every add, edit, remove and on/off is saved at once (one commit per action; the engine gets the new list as Save did, including the OFF for removed fans). Only a brand switch that deletes fans asks first. Back just closes. Replaces "Everything is a draft until Save". Implementation: `FanSetupModel`; a save started just before the screen closes still completes.

C. **Fans are controlled only while a ride is recorded** (paused counts). An open Homewind field or the settings screen no longer starts fan control; they show the status only (the engine still runs for that). "Test" in the setup works at any time. When the ride ends, the cool-down runs and the fans go off, also while a field stays open; they stay off until the next ride. Replaces the lifetime rule "ride OR field OR settings screen" for control (it still holds for the status).

D. **One on/off switch for fan control** (no separate pause and stop): data field "Homewind control" (one tap; until 2026-12-14 "Homewind fan · on off") and bonus action "Homewind control: start/stop" (until then "Homewind fans on/off"). OFF = fans off at once, no ramp, and they stay off; ON = normal control during a ride. **The switch is set to ON at every new ride start** (a pause is not a new ride). An OFF set during a ride is stored until that ride ends, so an app restart in the same ride keeps OFF (review 2026-12-12); otherwise the switch is ON after a restart. With a Homewind Companion the field and the action show "Needs Homewind firmware" and do nothing (the firmware command comes later).

E. **Field "Homewind Karoo settings".** *(Replaced by the decisions of 2026-12-13 below.)* One tap on a ride page opens a compact screen with the ride-relevant settings (fan mode, HR range with the 50..200 / gap-10 rules and "Take from Karoo profile", FTP, cool-down); back returns to the ride; changes apply at once. With a Homewind Companion the field shows "Homewind Karoo only". The same controls are used in the app's settings (`LightControls`).

F. **Decision 4 revised: FTP.** The FTP defaults to the Karoo profile's value and can be overridden by a manual value in the Light settings ("From Karoo profile" or "Manual", 100..500 W). Hybrid uses the manual value when one is set, so Hybrid also works without an FTP in the profile.

Implementation notes for these decisions:

- The engine takes the ride state from the extension's `RideState` consumer; ride start, ride end and the switch are handled inside the engine's tick (`LightEngine`). The stop ramp starts at ride end by itself; the runtime's `stopping` key only keeps the engine alive for it when nobody else does.
- Deviations 9, 16 and 24 above read with these rules: the cool-down starts at ride end (not when the last field closes); the takeover check (fans left running from before) also runs outside a ride and then always switches off; the settings and Fans screens keep the engine running for the status only.
- Outside a ride the fields show the fan state with 0 % (not *No HR*).
- Not verified on a Karoo: the new start screen, the two new fields, the compact settings screen and the ride-only rule are compiled by CI and unit-tested where they are plain Kotlin (engine, switch, fan list model, FTP rule).

## Decisions 2026-12-13 (screen flow, Figma file 2Rv258mCL1fUSFMJeo4gbW, node 1520:304)

Martin drew the screen flow; these decisions replace A and E of 2026-12-12 and add to F.

Screens: **A** start "Homewind" (two stacked tiles with badge, Extras, Diagnosis & Demo) · **B** page "Homewind Companion" (Mode, Cooldown, Heart rate card, FTP card, "Homewind Device" with QR, "Setup") · **C** "Connect Homewind" (Search, IP address, found devices, Close) · **D** page "Homewind Karoo" (status line, fans on/off, same controls, "Fans" list, "Setup fans") · **E/F** "Fan Setup" (brand, 4 slots, the existing add/edit flow, Close) · **G** overlays "Setup HR" and "Setup FTP" ("Use from Karoo" | "Manual").

1. A tile only opens its page. The mode in use is framed green; the other page has "Use this mode" at the top (never both, OFF at once, reconnect, as before). No device set up: the Companion tile opens C, and B after a successful connect.
2. In Homewind Companion the Karoo also sets mode, cooldown, HR range and FTP on the device through its existing API (`fanmode/set`, `heartrate/setmin`, `heartrate/setmax`). "Use from Karoo" copies the Karoo profile values into the device once, and again with "Take from profile again"; a note says that values set in the web UI or on the touch display are overwritten. Device offline: a message, no local state.
3. "Use from Karoo" for HR as before: zone 2 start = min, zone 4 end = max, copied once, same fallbacks and clamps.
4. Manual HR: 50..200, gap 10, − / + in 5 bpm steps. Manual FTP: − / + in 5 W steps, 100..500.
5. The fan list on D shows each fan with a status dot; a tap opens that fan in E/F.
6. D has a status line under the title and the fans on/off switch.
7. Hybrid without its preconditions: the button is visibly disabled, the reason is the text below.
8. The ride field opens page D without the Fans section.
9. Names: "Homewind Companion" and "Homewind Karoo" in UI, fields, alerts, README and docs; identifiers unchanged.
10. Hint texts, warnings and empty/error states on every page.

Implementation and what was decided differently:

- Rules without Android are in `core/SettingsRules.kt` (steps, which page a tile opens, status line, fan states, Companion hybrid block, `CompanionSettings` with the call order for the range) and tested in `SettingsRulesTest` against a fake device that clamps like the firmware. Views: `ui/ViewKit`, `SettingsControls` (shared controls and overlays), `SettingsPorts` (`KarooPort`, `CompanionPort`), `ModePage` (pages B and D and the compact ride page), `ConnectActivity`, `SettingsActivity` (start).
- **Order of the two HR calls.** The device clamps each call against the other end, so when the range moves up, max is sent first, else min; with an unknown current range: max, min, max. The result is checked against the device's answer.
- **Companion page reads the device itself** (`GET /api/v1/state` every 2 s while the page is open), in both modes, so the values also show while Homewind Karoo is in use. Firmware before 2.3 (no state API): the page says so and shows no controls.
- **Cooldown of a Companion is not readable** through the state API (only in the WebSocket frame). The row shows no selection until a value was set from the Karoo in this session; then the value the device confirmed. A `cooldown=` line in `/api/v1/state` would close this (firmware, not done here).
- **"Use from Karoo" / "Manual" are not stored for a Companion.** The overlay shows "Use from Karoo" as selected while the device's value equals what the Karoo profile gives, else "Manual". On the Karoo page FTP "Use from Karoo" keeps following the profile (decision F), HR is copied once.
- **Companion page while Homewind Karoo is in use:** the device's values are shown without controls, with "Use this mode to change the device". Nothing is written to the device from there.
- **Quick taps on the Companion page:** changes are sent one after the other; of several that wait for the same thing only the newest is sent (`LatestQueue`). While a value is on its way the page shows it with "Sending…", so taps on − / + add up; afterwards it shows what the device reports. A change that is on its way when the page closes is still sent.
- **Connect Homewind** saves a new address in both modes, but restarts the connection only while Homewind Companion is in use.
- **Virtual Shifting** stays up while the start screen or one of its pages (mode pages, Connect, Fan Setup) is open, as with the single screen of 1.6.2.
- **Fan states:** the driver knows running, off and not reachable; "error" and "unreachable" are one state (*Not reachable*). A fan switched off in the setup shows *Switched off in setup*; while Homewind Karoo is not in use the list says *Not checked yet*.
- **Ride field** (decision 8): renamed "Homewind settings". In Homewind Companion it opens the Companion controls without the device section, instead of saying "Homewind Karoo only", since the Karoo can now set the device.
- **Rider profile in both modes:** the `UserProfile` consumer is registered whenever the Karoo service is connected, not only while the Homewind Karoo engine runs; "Use from Karoo" for a Companion needs it. This is the one thing that now also runs in Companion mode.
- **Name clash:** the OpenBikeControl controller that MyWhoosh lists is also called "Homewind Karoo" (Virtual Shifting, existing). The start screen says "the controller named Homewind Karoo"; renaming the controller would break existing pairings and was not done.
- Not verified on a Karoo: all screens of this round are compiled by CI only; the rules above are unit-tested.

Review of the whole branch, 2026-12-13 (changes to the notes above):

- **Owed OFF and a device that takes over** (deviation 17): the first forced OFF always goes out to the fans the Karoo engine drove, also when the Homewind Companion is already connected (it may not drive the same fans). Only the retries stop then.
- **Owed OFF and an engine start:** the engine takes over the fans of the list it starts with; fans of the owed list it does not drive (removed meanwhile, or no usable fan at all) keep their owed OFF, and without a driver the `light_engine_active` flag stays set until that OFF is through.
- "OFF confirmed" is decided under the engine lock, so an ON queued at the same moment wins. At a ride state the switch is updated before the recording flag. The mode is written with `commit()`.
- Fan Setup: token, credential, code and password fields are not written into the saved instance state.
- Xiaomi login redirects: as in the firmware (`src/fansetup`), followed by hand, HTTPS only, with the hop limit and the domain-scoped cookie jar; no domain list. A domain allowlist (`xiaomi.com` / `mi.com`) was added in this review and reverted the same day (Martin, 2026-12-13): it could block legitimate regional login hosts.

Bug on beta.98 and its fix (Martin, 2026-12-13):

- **Hybrid availability follows the firmware rule** (decision 2026-11-08): Hybrid can be chosen when a heart-rate source and a power source are *configured* and FTP > 0 (and the HR range spans 30 bpm). On the Karoo "configured" is an enabled entry of karoo-ext `SavedDevices` (since 1.1.5) whose `supportedDataTypes` has `TYPE_HEART_RATE_ID`, and one with `TYPE_POWER_ID` (power meter or trainer). Before, the live stream state decided, and streams only run in a ride, so the page said "No heart rate sensor" outside one. A source that delivers right now also counts. Saved list not known yet: not checked.
- At run time nothing changed: a power source that does not deliver makes Hybrid run as Smart; without heart rate the fans are off.
- The page "Homewind Karoo" has a read-only section **Sensors** (heart rate, power, cadence if there is one).
- The `SavedDevices` consumer is registered only while the engine runs or the Homewind Karoo page is open, and removed after.

Texts on the Karoo (Martin, 2026-12-13, evening): on-screen text is cut by moving explanations into info overlays.

- Inline stays, one line each: status lines, why something is disabled (Hybrid reasons, "Check that the sensor is on in your ride profile"), errors.
- Warnings with consequences are confirms at the moment of the action: "Use this mode" (other mode's fans off, two controllers) and the brand switch.
- Everything else is in one reusable info overlay (`ui/Info.kt`: `Info` with all texts, `InfoActivity`), opened by the whole heading row with an ⓘ at its right (`ViewKit.infoRow`, at least 48 dp high). The ⓘ is drawn, not a font glyph.
- The ride page (field "Homewind settings") has no ⓘ and no explanations.
- No text was dropped; `Info` holds what the pages said before.

Field names and titles (Martin, 2026-12-14):

- The switch field is called **Homewind control** (type id `homewind-fans-switch` unchanged) and is drawn as a play/stop control: ▶ green "Running" (fans are controlled) or "Ready" (control on, starts with the ride), ■ orange "Stopped". The icons are drawn vector shapes. The bonus action is **Homewind control: start/stop** (id `fans_toggle` unchanged); its alerts are "Control started" / "Control stopped: fans off". Behaviour is unchanged: one tap, off at once, on again at every ride start; Homewind Companion: "Needs Homewind firmware".
- Field header (Martin, 2026-12-14): the title stays bold "Homewind.io"; directly under it a regular line names the mode in use, "Companion Mode" or "Karoo Mode" (`Display.modeLine`). The Apps field has both lines. The label over a field's connection text ("Wi-Fi off", "Offline", …) has both lines where the cell is at least 84 dp high, else only the mode line (`Display.headerLines`). Demo mode: only "Homewind.io". A first version with the full mode name as title ("Homewind Companion", short form in narrow cells) was replaced by this.
- Note: the field "Homewind fan · control" (minus, mode, speed, plus) keeps its name; it is a different field from "Homewind control".
- **Final names (Martin, 2026-12-14):** the switch field and its bonus action are **Homewind start/stop** (was "Homewind control" / "Homewind control: start/stop"); the wide field with minus, mode, speed and plus is **Homewind fan control** (was "Homewind fan · control"). Card label of the switch: "Start/stop". Type ids and action ids unchanged, so layouts and button mappings are kept.

Log of state transitions (Martin, 2026-12-14): one line per change under the tag `HomewindLight`, never per tick, no secrets.

- `ride: recording started | paused | resumed | recording ended` (Karoo ride state; `… (at start)` for the first state after a service start), and from the engine `ride: started → fan control on | fans stay off (switch OFF)`, `ride: ended → cool-down from 37 % | fans are off`.
- `fans switch: ON | OFF [(outside a ride)]`, `reset to ON (ride start)`, `stays OFF (same ride after a restart)`.
- `mode: Pure → Smart`; `mode: Hybrid runs as Smart (no power data | no FTP | HR range under 30 bpm)` and `mode: Hybrid runs as Hybrid again`.
- `HR: none → fans off (fail-safe)`, `HR: back (140 bpm)`.
- `cool-down: finished → OFF sent | cancelled by a new ride at 30 % | ended by the switch → OFF sent`.
- `OFF owed: queued for n fan(s) | waiting for Wi-Fi | delivered (all fans acknowledged) | given up …`.
- `mode switch: Homewind Karoo in use | Homewind Companion in use` ("Use this mode").
- `Wi-Fi: down → commands wait | up → commands go out again` (as the engine sees it).
- `HR range: 95–155 (was 100–160)`, `FTP: 300 W (was 250 W)`, `cooldown: XL (was M)`; `settings: …` once at engine start.
- In the engine these come from `LightEngine.logChanges` and the ride, ramp and switch branches of `tick`; `FanSwitch` and `RideLog` log their own. Tested through `LightLog.sink`.
