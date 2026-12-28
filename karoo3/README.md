# Homewind for Karoo

Karoo 3 extension for [Homewind](https://homewind.io), the fan controller for indoor cyclists: it turns the Xiaomi or Dyson fan you already own into a training fan that follows your heart rate or power. The extension shows Homewind's fan state in Karoo data fields and changes fan speed and fan mode from the Karoo, from SRAM AXS bonus buttons or Wireless Blips.

**Status: 1.9.0.** Two modes: Homewind Companion (a Homewind device; uses Homewind **2.2**'s state API, works with 2.0 and 2.1 over the WebSocket) and Homewind Karoo (the Karoo controls Xiaomi or Dyson fans itself).

Karoo 3 only. Karoo and Homewind must be in the same Wi-Fi. Install, requirements and FAQ for riders: [main README](../README.md#homewind-for-karoo-3).

**Wi-Fi in the ride app:** the Karoo turns Wi-Fi off when you open the ride app. Turn it on there in the Quick Settings (swipe down); it then stays on while recording (tested 2026-11-21). The field shows *Wi-Fi off* until it is on and connects within seconds after.

## Virtual Shifting (direct)

New in 1.2.0, works without a Homewind. The Karoo itself announces an OpenBikeControl controller on the Wi-Fi, so MyWhoosh and other OpenBikeControl apps shift gears from AXS bonus buttons, Blips or the "Virtual Shifting" field (+/−). Plain shift paddles cannot trigger it.

1. Homewind Karoo mode in use; in its tile turn on **Virtual Ride Control** (default off).
2. Open the ride app, turn Wi-Fi on, then in MyWhoosh enable OpenBikeControl and accept **Homewind Karoo**.
3. Map **Shift Up** / **Shift Down** to bonus buttons, or put the **Virtual Shifting** field on a page.

**When the server runs** (1.8.0): while Virtual Shifting is on and
- a Karoo ride is recording or paused, or the Homewind settings are open (for pairing); it stops 10 s after the ride ends;
- with **Control without recording (indoor)** on (default off), also while a Homewind field is on screen or an app is connected. A connected app keeps it running even on the Karoo home screen (a ride page without a Homewind field stops the field views); to stop it, close the app or turn Virtual Shifting off. That is for riding in front of the Karoo's play button while MyWhoosh or Zwift records the ride (the Karoo has no indoor mode without recording, and a second recording would double the ride in Strava).

The Virtual Shifting field shows "Starts with the ride" while it waits for a recording. Order without the indoor option: start the ride on the Karoo, then connect in MyWhoosh or Zwift (pairing in the settings works too, but the server stops 10 s after you leave them, and the app does not reconnect by itself).

MyWhoosh holds one controller at a time and does not reconnect by itself: after a Wi-Fi drop the field shows *Reconnect*; connect again in MyWhoosh's setup. Details: [`docs/KAROO_OBC_CONCEPT.md`](../docs/KAROO_OBC_CONCEPT.md).

### Steering field (1.6.0)

MyWhoosh 5.7.0 steers with steer left / right (0x18 / 0x19); it takes **no junction turn** over OpenBikeControl with any key (measured with the ESP32, 2026-12-20). It lists navigation and camera keys in its app info but does not act on them yet. The **Steering** field has:

- **◀ / ▶** at the sides: a tap steers left / right **3 × 500 ms** with 200 ms pauses (1.7.5). A new tap ends the running presses after the current one and starts 3 in the tapped direction. The bar has priority. (Up to 1.7.4: one press of 800 ms, what BikeControl sends for a tap.)
- **ON / OFF** in the middle: steering with the Karoo (same switch as in the settings).
- Below it the bar angle, or why steering waits; **tap the angle to set straight**.

Karoo fields only take taps: the field gets the finished tap, not press and release (the press colour on the key is drawn by the Karoo itself). So a key cannot stay pressed while the finger is on it; ON / OFF and set straight are separate tap areas.

Up to 1.7.4, keys at the same place in two fields could run each other's action (Shift − ran Steering ◀ when both fields were on one page). Since 1.7.5 every field key has its own PendingIntent (`ui/FieldKeys.kt`).

## Brake sensor (1.10.0, beta)

The Homewind brake sensor (XIAO ESP32-S3, an OpenBikeControl button device with only the brake, `0x1A`) connects to the Karoo over Bluetooth LE. Switch **Brake sensor** in the settings under Virtual Ride Control, Homewind Karoo mode only.

- Search by service UUID, checked by the model number `Brake Sensor`; the sensor used last is connected by its address. The Karoo is asked to turn Bluetooth on (`RequestBluetooth`).
- Zwift: both paddles inward, on from 10 %, off below 6 %; the brake has priority over steering, a turned bar steers again afterwards. OpenBikeControl: strength 1..100 %, only to apps that list the button.
- The sensor sends nothing while the brake is held steady, so its state is read every second then; without an answer for 1.5 s, or when the connection ends, the brake is released.
- App targets SDK 28: scanning needs `BLUETOOTH_SCAN` (runtime, "Nearby devices"), declared `neverForLocation`, so neither the location permission nor location turned on should be needed (to be confirmed on the Karoo). Connecting to a known sensor needs no question.
- The Karoo's own sensor list (`scansDevices`): `BrakeDevice.scan()` offers sensors by name, `connect()` passes on status and value (data type `homewind-brake`). The connection stays with `BrakeLink`; the Karoo's request keeps it up too, but the brake goes out only in Homewind Karoo mode while ride control is needed. The first sensor added there turns the switch on.
- Files: `shift/BrakeProtocol.kt`, `BrakeLink.kt`, `BrakeRuntime.kt`, `BrakeDevice.kt`; the held brake is `setBrake()` in the ride control library.

### Bar and turn fields (1.10.0)

`shift/BarFields.kt`. The Karoo takes one drawing per second from an extension, so a drawing carries the frames in between.

- **Brake bar**: from the left, 0..100 %; glides: each drawing carries the values since the last one as 100 ms frames the Karoo plays itself (`BarPlayback`, `ViewFlipper`), so it runs up to a second behind the lever; the app gets the brake at once. Tap: values every 0.2 (default) / 0.5 / 1 s, the highest within a step; the same setting is in the Homewind settings and counts for the steering bar too. With Zwift the bar is grey below 10 % (Zwift does not brake yet); also grey without an app or in Companion mode.
- **Steering bar**: from the middle, full at 25° (display only, steering itself is full at 12°), green while it steers, glides like the brake bar. Tap: set straight; second tap within 0.4 s: steering off; tap while off: on; the cell lights up for each (`BarTap`). Fields know no long press.
- **Turn left / right**: Zwift: arrow buttons of a Zwift Ride (`nav`); OpenBikeControl and Companion: as the steer key, MyWhoosh takes no junctions.

## Steering with the Karoo (1.4.0)

The Karoo's motion sensor (gyroscope + accelerometer, no magnetometer) measures the bar angle and presses the OpenBikeControl steer key (0x18 left, 0x19 right). OBC steer keys are on/off only, so since 1.7.5 **a stronger angle steers faster**: the key is pressed part of every 400 ms period (pulse width).

| Bar angle | Steer key |
|---|---|
| under 4° (or back under 3°) | not pressed |
| 4° | pressed 100 of 400 ms (slow turn) |
| 8° | pressed 250 of 400 ms |
| about 12° and more | held (full turn) |

Up to 1.7.4 the key was held from 10° until the bar was back under 7°. Switch **Steering** in the settings, under Virtual Ride Control; it runs only while Virtual Ride Control is on and an app is connected.

- Straight is where the bar is when the app connects; **Set straight** resets it.
- While no key is held, inside ±4° for 3 s, straight follows the bar slowly (5 s time constant). That catches sensor drift (measured <1° in 7 min) and a trainer that turns on the mat in standing efforts (measured ~2°). A very slow turn-in (about 1°/s) therefore needs more bar before it steers; a normal turn-in does not.
- A key held while the bar does not move (±1°) for 8 s counts as an offset: that position becomes straight.
- Since 1.7.6 the app hands the angle to the ride control library as a strength (`steer(dir, strength)`, 0 at 4°, 1 at 12°, sent in 20 steps; held from about 11.8°); the library's `ObcTarget` does the pulses (and a Zwift target would use a paddle value instead).
- **All values** (angles, pulse, field keys) are in `app/src/main/kotlin/io/homewind/karoo/shift/SteerTuning.kt`; change them there only.
- The sensor measures turning in the room, not against the frame: on a rocker plate or with a front wheel stuck on a rubber mat the whole bike turns with it. A turntable under the front wheel helps.
- Zwift: steering works over Wi-Fi since 1.8.0 (see Zwift below); Zwift steers at one speed.

## Zwift (1.8.0)

Virtual Shifting and steering also work with Zwift, over Wi-Fi (WFTNP, the network path of the
ride control library's `ZwiftTarget`). One ride app at a time: Homewind settings → below
"Virtual Ride Control" (Homewind Karoo mode): "MyWhoosh" (and other OpenBikeControl apps) or "Zwift". A change
stops the old one (keys released) and starts the new one.

- The Karoo announces itself as **"Homewind Karoo XXXX"** (`_wahoo-fitness-tnp._tcp`, port 36866,
  XXXX from the Karoo's own address). The identity (address, serial, MAC text) is created once and
  kept in the app's settings: Zwift remembers the device by it.
- In Zwift: pair "Homewind Karoo XXXX" **as trainer** first, then select it **under Controls**,
  then set the trainer slot back to your real trainer. Restart Zwift if the Karoo does not appear. After every Zwift restart, pick the Karoo as trainer again before the controls come back (measured 2026-12-20).
- Shifting, the steer keys and steering with the bar work as with MyWhoosh. Zwift steers the same
  with any strength (measured with the ESP32), so a stronger bar angle makes no difference there.
- The trainer service sends 0 W / 0 rpm; it only opens the door for the controller. Set the
  trainer slot back to your real trainer, or the ride shows 0 W. (Measured on the Karoo with 0 W,
  2026-12-20: Zwift offers and connects the controller.)
- Measured on a Karoo 3 (2026-12-20, 1.8.0 betas): the service name is accepted; pairing,
  shifting, steer keys and bar, Wi-Fi off/on, a change of ride app and a 30 min ride work.

## Through Homewind (Companion, 1.9.0)

With a Homewind that runs **Virtual Ride Control** (firmware with the `rc*` keys in `GET /api/v1/state`), Homewind is the controller for MyWhoosh (OpenBikeControl) or Zwift, and in **Homewind Companion** mode the Karoo only sends to it (hand-over `KAROO_COMPANION_RIDE_CONTROL.md`, package 4; firmware docs `docs/RIDE_CONTROL_COMPANION.md` in the Homewind repo are binding):

- **The Karoo's own OBC / Zwift server runs only in Homewind Karoo mode** (maintainer 2026-12-21). In **Homewind Companion** mode (Homewind address saved) ride control always goes through Homewind; the ride app choice (MyWhoosh / Zwift) is hidden there, Homewind's protocol counts. Homewind without Virtual Ride Control (no `rc` keys, or the session call answers 404) or with it off: nothing runs, the settings say "Needs a Homewind update" or "Off on Homewind". Companion mode without a saved address: nothing runs ("Connect a Homewind first").
- While ride control is needed (same rule as direct mode: recorded or paused ride, settings open, or "Control without recording"), the app polls Homewind's state every second and keeps the session. A silent Homewind (measured 2026-12-21: up to ~25 s, same session afterwards) shows "Homewind not reachable"; `rc=nowifi` shows "Homewind: no Wi-Fi".
- Session: `POST /api/v1/action/ridecontrol/session` (`X-Homewind: 1`) → token and UDP port; never faster than every 2 s, `Retry-After` honoured. A session another live companion holds (`rc_sess=0`, `rc_comp=1`) is not taken back: the Karoo waits until the other is silent for 3 s. The token is never logged.
- UDP, 16 bytes little endian: keep-alive at 4 Hz with the bar angle, steer packet when the angle moved by 1° (up to 10 Hz, only with `rc=app`; the hand-over allows 0.5° and 20 Hz, less keeps Homewind's Wi-Fi free), shift and turn events 3 times 30 ms apart with the same id. The angle is the Karoo's bar angle (0.1°, right positive, after its own straight / recentre logic); Homewind does strength, thresholds and smoothing. A field key tap is one turn event (Homewind chooses the duration); not while the bar is turned 3° or more.
- The ride app choice (MyWhoosh / Zwift) on the Karoo does not matter then: Homewind's protocol counts. The settings show "Through Homewind", "Homewind uses its Touch" (input Touch) or "Homewind: no Wi-Fi".
- Code: `shift/CompanionProtocol.kt` (packet, parsing, rules; tests), `shift/CompanionLink.kt` (poll, session, UDP), `shift/CompanionTarget.kt` (RideTarget for the switch).

## The two modes: Homewind Companion and Homewind Karoo

Names since 2026-12-13: **Homewind Companion** is the mode with a Homewind device (ESP32) on your Wi-Fi; **Homewind Karoo** is the mode in which this Karoo controls the fans itself (before: "Homewind" and "Homewind Light"). Identifiers in the app did not change, so installs and ride pages keep their fields.

The start screen **Homewind** has one tile per mode, each with an icon and a status badge (Companion: Connected / Not reachable / Wi-Fi off / Not set up; Karoo: Controlling fans / Ready / No fans set up). The mode in use is framed green. **A tap on the tile in use opens its page. A tap on the other tile asks "Use <mode>?"** (popup, 1.9.0): what the switch does, then **Use this mode**, **Open settings** (the page, without switching) or Cancel; Companion without a device offers **Set up Homewind** first. That popup is the only way to switch (never both; leaving Homewind Karoo switches its fans off at once). The mode pages are plain settings pages, same build for both: title, status line with a dot and "In use", then section cards (Karoo: Fans with ON / OFF, Fan control, Sensors; Companion: Homewind device first, with its state and "In use" (instead of a status line), "Web interface" (QR full screen) and "Change device", then Fan control); one ⓘ per card. Layout drafted first in the design canvas "Homewind Karoo app – settings pages". **Virtual Ride Control** is part of the tile in use (1.9.0): below that tile, in the same green frame, one main switch (Prefs.virtualShifting: shifting and, with Steering on, steering), then the status badge, the ride app choice (Homewind Karoo only; in Companion Homewind's protocol counts and the status says which), Steering with Set straight, and Control without recording (indoor). The other tile shows no Virtual Ride Control. Look: one green frame around the tile in use and its Virtual Ride Control part (thin grey dividers inside, no second frame); the other tile is a plain card with space between; in a tile the status badge sits on its own line below the name. Below the tiles: **Diagnosis & Demo**.

**Texts on the Karoo (since 2026-12-13).** The pages show values, status lines, why something is disabled, and errors; one line each. Explanations are in info overlays: tap a heading with the ⓘ at its right (Homewind, Virtual Ride Control, Diagnosis & Demo, the page titles Homewind Karoo and Homewind Companion, Fan control, Setup HR, Setup FTP, Sensors, Homewind Device, Connect Homewind, Fan Setup). Warnings with consequences come as a confirm at the moment of the action: **Use this mode** (the other mode's fans go off; two controllers fight over the same fans) and the brand switch in Fan Setup (deletes the other brand's fans). The ride page behind the field **Homewind settings** has no explanations at all.

Both pages have the same controls: **Mode** (Pure | Smart | Hybrid), **Cooldown** (XS S M L XL), a card **Heart rate · HR min · HR max** and a card **FTP**. The cards open **Setup HR** and **Setup FTP**: *From Karoo* or *Manual* with − / value / + (heart rate in 5 bpm steps, 50 to 200, at least 10 apart; FTP in 5 W steps, 100 to 500). *From Karoo* for heart rate copies the Karoo profile once: start of zone 2 = min, end of zone 4 = max (else 80 to 160). Hybrid is shown disabled with the reason below it when it cannot be chosen (no heart rate sensor, no power source, no FTP, HR range under 30 bpm). On the Homewind Karoo page this goes by what is **saved** in the Karoo's sensor list (enabled heart rate sensor, enabled power meter or trainer), not by what is connected: sensors only connect in a ride. In a ride, Hybrid runs as Smart while the power meter does not deliver.

**Page Homewind Companion.** The values are read from the device and every change is sent to it at once (`fanmode/set`, `heartrate/setmin`, `heartrate/setmax`); the Karoo keeps no copy. If the device does not answer the page says so and shows no values. While Homewind Karoo is in use the page only shows the device's values; switch the mode on the start screen first. *From Karoo* copies the Karoo profile's values into the device once (again with *Take from profile again*); a value set in the device's web UI or on its touch display is overwritten by that. The device's state API does not report the cooldown: the row shows a selection only after you set one here. At the top: the card **Homewind Device** with its state, **Web interface** (QR code full screen) and **Change device**, which opens **Connect Homewind** (Search, IP address, found devices; tap = connect). Without a device set up, the Companion tile leads there (in Homewind Karoo mode the popup comes first).

**Page Homewind Karoo** (released in 1.7.0). The Karoo controls up to four Xiaomi or Dyson fans over Wi-Fi from the heart rate and power sensors paired on the Karoo; no ESP32 is needed. Concept and deviations: [`docs/KAROO_LIGHT_CONCEPT.md`](../docs/KAROO_LIGHT_CONCEPT.md). Under the title a status line says what happens (*Controlling fans · 62 %*, *Ready – starts with your ride*, *Wi-Fi off*, *No HR*, *No fans set up*, *Fans switched off*, *Fans not reachable*). Then the card **Fans** with the **Fans ON / Fans OFF** switch and each fan with a dot and its state (*Running*, *Off*, *Not reachable*, *Switched off in setup*; a tap opens that fan), then **Fan control**, then **Sensors** (read-only: the Karoo's saved heart rate sensor, power meter and, if there is one, cadence sensor by name, *connected* in a ride, else *saved*, or *none saved – add it in the Karoo sensor settings*; sensors are added in the Karoo's sensor settings and must also be switched on in the ride profile you use with Homewind, which this list cannot show). **Setup fans** in the Fans card opens **Fan Setup**:

- Choose the brand (Xiaomi | Dyson) and add up to four fans. Every add, edit, remove and on/off is saved at once; there is no Save button. A change during a ride leaves the other fans running; only a removed or switched-off fan gets an OFF. Only switching the brand asks first, because it deletes the other brand's fans.
- Xiaomi: the Karoo shows a QR code, scan it with the Mi Home app (if Mi Home on Android says it cannot read the code, scan it with the phone camera and log in in the browser); the Karoo then reads your fans and their tokens. Or add by hand (IP address and 32-character token).
- Dyson: e-mail, then the code Dyson mails you and your Dyson password; the Karoo then reads your fans. Or add by hand (serial, product type, local credential). Hot+Cool models: turn the heating off in the Dyson app first.

FTP on this page follows the Karoo profile unless you choose *Manual*.

**In a ride** the field **Homewind settings** opens the page of the mode in use without its cards (no fan list, no device); in Homewind Karoo **Fans ON / Fans OFF** is at the top; **Close** returns to the ride and changes apply at once. Fields and bonus buttons work the same in both modes. In Homewind Karoo the fields for a device's sensors, apps, trainer and speed show *Companion only*.

**When the fans run.** Only while a ride is being recorded, including while it is paused. An open Homewind field or the Homewind Karoo page shows the status but does not start the fans; **Test** in the fan setup works at any time. When the ride ends the fans cool down to their minimum and switch off.

**Start/stop of fan control.** One switch, as the field **Homewind start/stop** (one tap; type id still `homewind-fans-switch`; earlier names "Homewind fan · on off" and "Homewind control") and the bonus action **Homewind start/stop** (id `fans_toggle`). The field is a play/stop control: ▶ green *Running* (fans are controlled) or *Ready* (starts with the ride), ■ orange *Stopped*. On the Homewind Karoo page the same switch is **Fans ON / Fans OFF**. OFF: the fans go off at once and stay off. ON: normal control (during a ride). **Every new ride starts with ON**, whatever the switch was before, so it cannot be forgotten. An OFF set during a ride holds for that ride, also if the app is restarted in between. Outside a ride the bonus action's alert says *(applies in a ride)*; the alerts are *Control started* and *Control stopped: fans off*. In Homewind Companion the field and the action show *Needs Homewind firmware* and do nothing.

What the fields can show in this mode: *Wi-Fi off* (tap to turn it on), *No fans* (none set up), *No HR* (no heart rate, fans off; check that the sensor is on in your ride profile), an orange dot per fan that does not answer. If all fans stop answering during a recording, one alert appears.

**Never both.** If a Homewind Companion drives the same fans, remove them there. Two controllers fight over the fan speed.

**Limits**

- **Wi-Fi is your step.** The Karoo turns Wi-Fi off when a ride starts and no app can keep it on (karoo-ext issue #103). Tap a field that says *Wi-Fi off*. The fans only get commands while Wi-Fi is on; a command that was due meanwhile (including "off") is sent when Wi-Fi is back.
- **Stop.** When the ride ends the fans cool down to their minimum at the cool-down's rate, at most 5 minutes, and then switch off. The control switch (stop), switching to Homewind Companion, demo mode on, or the Karoo ending the extension switches them off at once.
- **Process kill.** If the Karoo kills the app while fans run, no "off" can be sent: the fans keep their last speed until the extension starts again. On that start it switches them off, unless a ride is being recorded (then it takes over).
- **A fan that does not answer at the stop** keeps getting the "off" for up to 15 minutes (as long as the app lives), and again at the next start. After switching to Homewind Companion one "off" is always sent; only the retries end once the device is connected.
- **Sensors.** A sensor is lost when the Karoo says so (searching, not available) or, as a backstop, when its stream has delivered nothing for 30 s (heart rate: fans off; power: Hybrid runs as Smart).
- **Unofficial cloud interfaces.** The Xiaomi and Dyson logins use interfaces the makers do not document; they can change or stop working. Each user logs in on their own Karoo, there is no Homewind server in between. Passwords, login codes and session tokens are not stored or logged. The fan keys (miIO token, Dyson credential) are stored on the Karoo, encrypted with a key in the Android Keystore. In a ride the Karoo talks to the fans directly on the local network (Xiaomi: miIO over UDP 54321; Dyson: the fan's MQTT broker on TCP 1883, no TLS).
- A fan that changes its IP address is searched on the network (Xiaomi: broadcast, Dyson: mDNS). The search may not cross Wi-Fi bands or a repeater; then use **Test** in the fan setup ("Find again") or enter the address.
- Xiaomi Smart Standing Fan 2 Lite (`dmaker.fan.1c`) is not supported. Dyson: types 438, 527, 358 (520 untested); the Link models are not supported.
- Sensor relay, trainer proxy and Zwift Click emulation need a Homewind Companion.

Third-party notices for this mode: [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md).

## Data fields

Find them in the profile editor: tap a field → filter **Extensions** → Homewind. The previews in the field picker show animated example data (a ride building up and easing off), without connecting to Homewind. Look as the Karoo's own fields (icon top left, title in capitals top right, value bottom right), colours from the Homewind Touch.

**Fan**

| Field | Content |
| --- | --- |
| **Homewind fan · numeric** | FAN · mode, fan dots, fan speed in % (green while running) |
| **Homewind fan · zone colour** | Whole tile in 10 % step colours from the Homewind palette, white text |
| **Homewind fan control** | Wide: minus, mode (tap to switch), fan speed, fan dots, plus; bottom line "HR 80–160 · FTP 250" (FTP only in Hybrid), so every plus/minus tap shows the new range. In low cells the dots are left out |
| **Homewind start/stop** | Homewind Karoo: play/stop of fan control, one tap. ▶ green *Running* (in a ride) or *Ready*, ■ orange *Stopped* (fans off at once, they stay off). Every ride starts with control on. Homewind Companion: *Needs Homewind firmware*. Type id `homewind-fans-switch`. |
| **Homewind settings** | Shows mode and HR range; a tap opens the compact settings of the mode in use (mode, cooldown, heart rate, FTP). Type id `homewind-light-settings`. |
| **Homewind fan · minus plus** | The two keys |
| **Homewind fan · mode** | MODE; tap switches Pure → Smart → Hybrid |
| **Homewind fan · plain number** | Fan speed as a plain Karoo number field |

Fan dots, Touch colours: green = fan runs in the control, white = connected but off, orange = not reachable or in error, dark grey = no fan in this slot.

**Graphs** (last 10 minutes, newest on the right; one sample every 2 s while the Karoo is connected)

| Field | Content |
| --- | --- |
| **Homewind graph · fan and HR** | Fan speed as green area, heart rate as pink line |
| **Homewind graph · zones** | Fan speed as bars in the 10 % step colours, heart rate as white line |

Step colours (Homewind palette, cadence blue → HR pink): 0 % `#0E7FA3`, 10 % `#27739C`, 20 % `#406695`, 30 % `#595A8F`, 40 % `#724D88`, 50 % `#8C4181`, 60 % `#A5347A`, 70 % `#BE2874`, 80 % `#D71B6D`, 90 % and up `#F00F66`.

Both draw Homewind's HR range (HR min/max, where the fan ramps from minimum to maximum) as faint dashed lines; the header shows the current fan speed and heart rate. The history lives in memory only and starts when a Homewind field is on screen or a ride is recording.

**Apps and trainer**

| Field | Content |
| --- | --- |
| **Homewind apps** | *Homewind.io*, the mode and badges in Touch colours (green = connected/ready, orange = lost, grey = not yet). **Companion:** connected app (by name when ride control knows it, else the count) and trainer, badges **APP** and **Trainer** (hidden without a mirrored trainer), from 240 dp width the trainer speed; tap: full-screen QR code to the web UI. **Homewind Karoo:** the same look; the app connected to Virtual Ride Control (or why it is off), speed and trainer from the Karoo (trainer = an enabled Karoo sensor with power and speed); tap: Homewind settings. |

**Sensors** (what Homewind relays; value in the sensor colour: HR pink, power violet, cadence blue, speed yellow; grey when disconnected)

| Field | Content |
| --- | --- |
| **Homewind sensors** | One line per set-up sensor: icon, source name, value |
| **Homewind sensor · HR / power / cadence / speed** | One sensor as a card |

Speed is the trainer's speed (km/h, one decimal) and needs Homewind 2.2 (`speed=` in `/api/v1/state`) and a mirrored trainer. Otherwise the speed card shows *Homewind 2.2* or *No trainer*. Speed is not in the Sensors field (three rows fit, a fourth is cut off); it has its own card and sits in the wide Apps field. Power source: power meter while it delivers, otherwise the trainer. Cadence source: cadence sensor, else power meter (once it sent cadence), else trainer (Touch concept rules).

Field texts when there is no data: *Set up* (no address), *Wi-Fi off* (Karoo Wi-Fi off), *Offline* (no answer), *Busy* (Homewind answers 503: update, maintenance or the fan setup of Homewind 3.0), *Web UI full* (two browsers already connected, see "Limits"). Below it the observed error in plain text (0.4.1, see `docs/HOMEWIND_DISCOVERY.md`):

| Error | Text |
| --- | --- |
| Wi-Fi not connected / `ENETUNREACH` | Karoo not connected to Wi-Fi |
| `EHOSTUNREACH` | Homewind not reachable (EHOSTUNREACH) — retried after 1 s, up to 3 times |
| `ECONNREFUSED` | Connection refused (ECONNREFUSED) – IP may belong to another device |
| timeout | Homewind not answering (timeout) |
| 503 | Homewind busy (update or maintenance) |
| 503 with `"error":"fan_setup"` (Homewind 3.0) | Fan setup running – fans and sensors off |

Every failure is logged (`adb logcat -s HomewindHttp HomewindField`): kind, errno, Wi-Fi state, IP, step and the exception chain. HTTP and WebSocket are bound to the Wi-Fi network.

**Rule for field texts:** no `%` in display names or descriptions followed by more text. The Karoo sideload installer failed with "Unknown error" on 0.2.1, the first version with such a text.

## Bonus actions

Map them on the Karoo: Sensors → your AXS groupset → Configure Controls → Karoo Action → Homewind.

| Action | Effect |
| --- | --- |
| **Homewind +** | More wind: HR min and HR max −5 bpm |
| **Homewind −** | Less wind: HR min and HR max +5 bpm |
| **Homewind mode** | Pure → Smart → Hybrid → Pure. Hybrid is skipped when Homewind does not allow it (no power source, HR span < 30 bpm) |
| **Homewind start/stop** | Homewind Karoo: stops fan control (fans off at once, they stay off) and starts it again; every ride starts with control on. Same switch as the field **Homewind start/stop**. Homewind Companion: *Needs Homewind firmware* |

Plus and minus behave like the Touch: the span stays the same, nothing happens at the limits 50 and 200 bpm, the fan speed in % is the feedback.

Which buttons can carry Karoo actions: bonus buttons on SRAM RED AXS and Force AXS shifters (short and long press), AXS Wireless Blips (short press only). Plain shift paddles cannot. Without these, use the **Homewind fan control** field.

## Setup

1. Install the APK on the Karoo: share the APK link from the [latest release](https://github.com/mLihs/Homewind-Bike-Computer/releases/latest) to the Hammerhead Companion app (or build it yourself, see "Build and install").
2. Open **Homewind** in the Karoo's app list.
3. Tap the tile **Homewind Companion**. Without a device set up this opens **Connect Homewind**: **Search** finds Homewind with mDNS (`homewind-xxxxxxxx`). Tap the entry: it is tested and saved in one step. If nothing is found (some routers block multicast), type the IP address and tap **Test and save**. The Homewind web UI or the router shows the address; a fixed IP in the router helps. A new address that does not answer is not saved.
4. The page **Homewind Companion** then shows *Connected · name* or why not (*Wi-Fi off*, *Device not reachable*, busy), the device's mode, cooldown, heart rate range and FTP, and in the card **Homewind Device** **Web interface** (QR code, scan it with a phone) and **Change device** (opens Connect Homewind again). The tile badge on the start screen is checked every time the start screen opens.
5. If Homewind Karoo was in use, tap the Companion tile on the start screen and **Use this mode** in the popup.
6. Optional: **Diagnosis & Demo → Live test** (bottom of the start screen, Companion in use) opens the same connection as the data fields for 12 s and shows the interface (state API or WebSocket), what arrives (mode, fan %, HR range, fans) or the error.
   **Demo mode** (switch under Diagnosis & Demo): all Homewind fields show a simulated Zwift ride instead of Homewind, for demos and photos. No Homewind or Wi-Fi needed. The ride is a 10-minute loop that starts at tempo (no warm-up): 4 × 40/20 s intervals, a 15 s sprint, recovery and a threshold climb. Power drives heart rate (with a lag) and the fan (by mode: Pure and Smart follow heart rate, Smart eases off slowly, Hybrid also follows power). The graphs start with the last 10 minutes filled. Plus, minus and mode act on the simulation. While it is on, an orange banner at the top of the start screen says so; the fields themselves show no "demo" label. Virtual Shifting is not simulated.
7. Add a Homewind field to a ride profile and/or map the bonus actions.

The extension connects only while a Homewind field is on screen or a ride is recording, and disconnects 10 s after the last of them is gone (page swipes do not reconnect). A bonus action without a connection opens it for that action.

## How it talks to Homewind

Homewind 2.2 has a state endpoint; the extension uses it when present and falls back to the WebSocket for 2.0/2.1 (`/api/v1/state` answers 404 there). The setup screen's live test shows which one is in use.

| Purpose | Homewind 2.2 | Homewind 2.0 / 2.1 (fallback) |
| --- | --- | --- |
| State | `GET /api/v1/state` every 2.5 s, `key=value` lines (see `core/StateParser.kt`); no WebSocket slot | WebSocket `ws://<host>/ws` (frames 0x02, 0x03, 0x06, 0x07, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10) plus `telemetry/refresh?client_id=` once as second client |
| Plus / minus | `POST /api/v1/action/fan/step?dir=up\|down`; `up` = more wind (range −5), as on the Touch. 409 `ERR:limit_min`/`ERR:limit_max`: key inactive, no message; other 409 (maintenance): "Busy" | `heartrate/setmin` and `setmax` (lowering sets min first, raising max first) |
| Mode | `POST /api/v1/action/fanmode/cycle`; Homewind skips a blocked Hybrid, then the next state shows `mode` and `effective` | `fanmode/set?mode=`; on 409 for Hybrid the extension sets Pure |
| Connection test | `GET /api/v1/system/info` | same |

All POSTs send `X-Homewind: 1` (Homewind's CSRF check; without it 403). The orange "was connected" badges are computed in the extension from consecutive polls; a drop shorter than one poll interval is not seen.

**Not released yet:** Karoo polling plus two browsers on the WebSocket at the same time is cleared only after the heap test (gate G7, `docs/HEAP_BENCHMARK.md` in the Homewind repo).

## Limits with Homewind 2.0 / 2.1

- **Takes a browser slot.** Homewind 2.0 has no HTTP read for fan mode, fan speed or the HR range; only the WebSocket carries them. Homewind allows two WebSocket clients (`HW_WEBSOCKET_MAX_CLIENTS = 2`). While the Karoo is connected, only one browser fits: a second browser gets "max clients reached" (seen in the first test). If two browsers were there first, the Karoo shows *Web UI full* and tries again after 5 s, then every 30 s.
- **Two NVS writes per tap.** 2.0 writes HR min and max separately and at once. Homewind 2.1 brings the shift request with a 3 s write debounce.
- **Minus acts with delay in Smart and Hybrid.** 2.0 keeps the cool-down brake; the one-time hold release comes with 2.1.
- **Fan dots by order, not by slot.** `FANS_SNAPSHOT` lists configured fans without gaps. With an empty slot in the middle the dots shift left.
- **Limit state derived.** Without `limit=` the extension greys out a key from the HR range and the 50/200 bpm limits.

## Troubleshooting

- **mDNS search is not always reliable** (the search holds a multicast lock). Entering the IP always works; give Homewind a fixed IP in the router.
- **"Offline", `EHOSTUNREACH`, search finds nothing:** the Karoo got no ARP answer from Homewind. Seen with a FRITZ!Repeater in Wi-Fi bridge mode (Karoo on 5 GHz at one access point, Homewind on 2.4 GHz at the other): unplugging the repeater fixed it at once (2026-11-22). Check in the FRITZ!Box under Home Network → Mesh which access point each device uses; a repeater on a LAN bridge (cable) or Mesh Steering off helps. The setup test and the fields retry `EHOSTUNREACH` three times after 1 s.
- **"Wi-Fi off":** tap the field: the app turns Wi-Fi on itself (it targets Android 9 for that, see `targetSdk` in `app/build.gradle.kts`). If Wi-Fi is on but not connected, or the Karoo refuses, the Wi-Fi panel opens instead.
- **"Web UI full":** only with Homewind 2.0/2.1 (WebSocket); close a browser tab.

## Later

- Device ID matching (`device_id` in `system/info`, Homewind 2.2) to tell two Homewinds apart and update a changed IP.
- Router DNS step (`homewind-xxxxxxxx`) and a subnet sweep button when mDNS finds nothing.
- Gratuitous ARP in Homewind if the measurement confirms missed ARP (feature request 6).

## Build and install

Requirements: JDK 17, Android SDK (Android Studio or command line tools).

karoo-ext is not on Maven Central. Two ways:

**A. Without a GitHub token (local Maven):**
```sh
git clone --branch 1.1.9 https://github.com/hammerheadnav/karoo-ext
cd karoo-ext && ./gradlew :lib:publishToMavenLocal
```

**B. GitHub Packages:** a GitHub token with `read:packages`, in `~/.gradle/gradle.properties`:
```
gpr.user=<github user>
gpr.key=<token>
```

Build (in `karoo3/`):
```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
# app/build/outputs/apk/debug/app-debug.apk
```

Install: `adb install -r app/build/outputs/apk/debug/app-debug.apk` (Karoo via USB-C, developer mode), or sideload through the Hammerhead Companion app.

## Test checklist (first ride)

1. Setup: search finds Homewind; IP entry works; *Test and save* shows name and version.
2. Fields: mode, %, dots match the Homewind web UI. Switch a fan off in the web UI → its dot turns white.
3. Plus/minus (field and AXS): range moves by 5 bpm in the web UI; % follows; at 50/200 nothing happens.
4. Mode: Pure → Smart → Hybrid; without a power source Hybrid is skipped.
5. Browser slots: Karoo + one browser works; with two browsers open the Karoo shows *Web UI full*, and connects within 30 s after one closes.
6. Reconnect: switch Homewind off and on → *Offline*, then back without a Karoo restart.
7. Ride end: after stopping the ride and leaving the ride screen the Karoo disconnects within 10 s (web UI can take a second browser again).
8. **Heap on the XIAO** (no PSRAM): ride with HR, trainer mirror, Zwift, Karoo connected and one browser. Measure as in Homewind `docs/HEAP_BENCHMARK.md` and compare with the 2026-11-20 rows.

## Test checklist (Homewind Karoo and the new screens, before a release)

On the Karoo with real fans. Log: `adb logcat -s HomewindLight HomewindField HomewindExtension`.

1. **Companion mode unchanged** (Homewind Companion in use): short ride with a Homewind device; fields, plus/minus/mode as in 1.6.2; Virtual Shifting and Steering through Homewind (firmware with Virtual Ride Control).
2. **Setup Xiaomi:** Homewind Karoo › Setup fans › Xiaomi › add from account (QR with Mi Home); the fan is saved and tested at once. Add one by hand. Rename, switch one fan off, remove, replace: each is stored without a Save button (close and reopen the screen to check). Wrong token → *Key rejected* or *No answer*, nothing switched.
3. **Setup Dyson (TP09):** e-mail code login, add, test (finds the address by mDNS). Wrong code → message, second try works. Switch brand → asks first, then the other brand's fans are gone.
4. **Ride 60 min** in Pure, Smart and Hybrid: fan follows HR; Hybrid reacts to power before HR; Smart/Hybrid cool down slowly. Plus, minus, mode from bonus buttons and from the fields; limits at 50/200 bpm; Hybrid is skipped without power sensor or FTP.
5. **Wi-Fi off at ride start:** fields say *Wi-Fi off*; tap → Wi-Fi on → fans start within seconds.
6. **HR strap off mid-ride:** fans off within 5 s (Hybrid: only when pedalling stops), field *No HR*; strap on → fans back.
7. **A fan unplugged mid-ride:** orange dot within about a minute, the other fan keeps running; all fans unplugged → one alert. Plug in → fan gets the current speed within 15 to 60 s.
8. **Fan IP change** (router): fan is found again, new address stored (check after an app restart).
9. **Pause** the ride: fans keep running on the sensors. **End** the ride and leave the ride screen: fans cool down to 25 %, then off (at most 5 min). Start a ride during the cool-down: normal control takes over.
10. **Process death:** `adb shell am force-stop io.homewind.karoo` while fans run → fans keep running. Reopen (not recording) → fans switch off once. Same during a recording → fans are taken over, no "off".
11. **Wi-Fi off when "off" is due** (turn Wi-Fi off, end the ride): the fans switch off when Wi-Fi comes back.
12. **Bands:** Karoo on 5 GHz, fans on 2.4 GHz, with and without the repeater: control works; note whether "Find again" finds a fan across bands.
13. **Hot+Cool** (if available): heating off in the Dyson app before the ride.
14. **Switch back:** tap the tile Homewind Companion, **Use this mode** in the popup: fans switch off at once, the Companion tile is framed, device fields are back, the tile badge shows Connected / Not reachable.
15. **Stream rate:** hold a steady heart rate and ERG power for a few minutes and read the log lines `stream … interval: n intervals, min … avg … max …` (one per minute and stream, tag `HomewindLight`). They show whether the Karoo delivers an event while the value does not change. The fans must keep running throughout. Sensor loss is taken from the Karoo's stream state; `STREAM_STALE_MS` in `LightEngine` (30 s without any event) is only a backstop and may be lowered once the measured maximum interval is known.
16. **After the cool-down:** stay on the bike with a high heart rate after the ride ended; when the fans are off they stay off (no second start, no second cool-down).
17. **Fan unreachable at the stop:** unplug one fan's Wi-Fi (or block it) at ride end, bring it back within 15 minutes: it switches off.

18. **Ride-only control:** outside a ride, open a page with Homewind fields and the Homewind Karoo page with a high heart rate: the fans stay off, the tile says *Ready*, the page *Ready – starts with your ride*. Start recording: fans start, tile says *Controlling fans*. Pause: fans keep running.
19. **Homewind start/stop:** the field shows ▶ *Running* in a ride and ▶ *Ready* outside one; tap the field in a ride → ■ *Stopped*, → fans off at once and they stay off; tap again → back. Same with the bonus button. Leave it OFF, end the ride, start a new one → it is ON again. In Homewind Companion the field shows *Needs Homewind firmware*.
20. **Homewind settings field:** tap it in a ride → compact page of the mode in use (Fans ON / OFF, no fan list or device); change mode, cooldown, HR range, FTP → fans follow at once; Close returns to the ride. In Homewind Companion the same field sets the device.
21. **Manual FTP:** set a manual FTP different from the Karoo profile; Hybrid uses it (control field shows it); back to *From Karoo*.

22. **Tiles:** the tile in use opens its page; the other tile asks first. Only **Use this mode** in the popup moves the green frame. With no device saved the Companion tile opens Connect Homewind (from Homewind Karoo mode through the popup's **Set up Homewind**); after a successful connect the Companion page opens.
23. **Companion page sets the device:** change Mode, Cooldown, Min/Max HR (5 bpm steps, stops at 50/200 and at a gap of 10) and FTP (5 W steps, 100..500); each shows in the device's web UI within a few seconds, and a change made in the web UI shows on the Karoo page within about 2 s. Hybrid without a power sensor on the device: shown disabled with the reason.
24. **From Karoo (Companion):** Setup HR › From Karoo copies zone 2 start / zone 4 end into the device, Setup FTP › From Karoo the profile FTP; the note about overwriting is in the ⓘ info of Setup HR and Setup FTP. With FTP 0 in the Karoo profile: *No FTP in your Karoo profile*, the device keeps its value.
25. **Companion offline:** switch the device off: the page says *Device not reachable* and shows no values within a few seconds; a change that was on its way shows *Device not reachable. Nothing changed.* Wi-Fi off on the Karoo: *Wi-Fi off*.
26. **Karoo page:** status line through *No fans set up*, *Ready – starts with your ride*, *Controlling fans · n %*, *Wi-Fi off*, *No HR*, *Fans switched off*; fan dots *Running* / *Off* / *Not reachable* (unplug one); tap a fan → its page in Fan Setup, back → Fan Setup → back → Karoo page.
27. **Overlays:** Setup HR and Setup FTP open from the cards; Close and the back key return to the page, not out of it. Check that − / + and the segmented buttons are easy to hit with gloves.
28. **Hint texts:** read every page once on the Karoo for clipped or overlong texts.
29. **Hybrid and saved sensors:** outside a ride, with heart rate strap and power meter saved on the Karoo: the Sensors section names both as *saved*, Hybrid can be chosen. Disable the power meter in the Karoo sensor list: *No power meter saved on the Karoo*, Hybrid disabled. In a ride with the power meter asleep: Hybrid stays selected and runs as Smart; the section says *connected* for what delivers.
30. **Ride profile:** switch the heart rate sensor off in the ride profile you ride with (it stays saved on the Karoo): the Sensors section still says *saved*, in the ride the page says *No HR* with the pointer to the ride profile and the fans stay off. Same with the power meter: Hybrid runs as Smart. Switch them on again in the profile.
31. **Info overlays and confirm:** every heading with ⓘ opens its info (whole row tappable), Close and the back key return to the page. **Use this mode** asks first and names what happens; Cancel changes nothing. The ride page (field Homewind settings) shows no ⓘ and no explanation texts.

## Project layout

```
app/src/main/kotlin/io/homewind/karoo/
├── core/                 # plain Kotlin, unit tested: frame parser, plus/minus, mode cycle, display rules, history
├── net/
│   ├── HomewindHttp.kt   # OkHttp client (bound to Wi-Fi), POST, setup test, failure logging
│   └── WifiWatcher.kt    # Wi-Fi state for the process
├── fields/
│   ├── FieldLifecycle.kt # view lifecycle: connection hold, redraw on change, at most 1/s, error isolation
│   ├── FanFields.kt      # fan tiles, keys, mode, plain number field
│   ├── SensorFields.kt   # sensors, HR, power, cadence, apps
│   ├── GraphField.kt     # graphs
│   └── SensorsRenderer.kt # Sensors field drawn as a bitmap (shared baseline)
├── ui/                   # Glance building blocks and colours; FieldKeys.kt: every field key (own PendingIntent each)
├── light/                # Homewind Karoo: the Karoo controls the fans (self-contained, own dispatcher)
│   ├── logic/            # plain Kotlin: FanBlend, FanControl (Pure/Smart/Hybrid, command stage, fail-safe), HR range rules, stop ramp
│   ├── fan/              # plain Kotlin: FanDriver, slots and retries; miio/ (Xiaomi, UDP), dyson/ (MQTT 3.1.1 client, STATE-SET)
│   ├── setup/            # cloud logins (Xiaomi QR, Dyson e-mail code), encrypted fan store, Fans screen
│   ├── LightEngine.kt    # one tick per second: sensors → logic → driver → HomewindState
│   └── LightRuntime.kt   # engine lifetime, Karoo streams and profile, OFF that is still owed, alerts
├── HomewindExtension.kt  # KarooExtension: data types, bonus actions, ride state, alerts
├── HomewindRuntime.kt    # one source per loop: Homewind Companion (state API / WebSocket), demo ride or Homewind Karoo; shared state, graph history
├── HomewindActions.kt    # plus, minus, mode: over HTTP, or on the local source (demo, Light)
├── GraphRenderer.kt      # graph bitmap
├── SettingsActivity.kt   # setup screen on the Karoo
├── Discovery.kt          # mDNS search
└── Prefs.kt
```
