# Release notes (Homewind for Karoo 3)

One section per version, newest first. The release workflow puts the section of the released
version into the GitHub release and, as plain text, into the update manifest (`releaseNotes`,
shown on the Karoo). Keep each section short; lines start with "- ".

## 1.10.0

- Brake sensor (beta, Homewind Karoo mode): brake in the ride app with the Homewind brake sensor over Bluetooth. Turn it on in the Homewind settings under Virtual Ride Control. Android asks once for "Nearby devices". You can also add the sensor in the Karoo's own Sensors list; the field "Brake" shows its value.
- New field "Turn left / right" with two arrows for junctions in Zwift.
- "Homewind apps" field: nothing is cut off any more in a full-width row; it names the connected app and works in Homewind Karoo mode too.
- "Calibrate" in the settings: pull the brake once as hard as 100 % should be (needs brake sensor software 1.1.0).
- "Forget sensor" in the settings to change to another brake sensor.
- Zwift only knows brake on and off, so a light pull brakes in short pulses. How hard Zwift brakes is set there ("Braking Sensitivity"). Other apps get the brake strength if they support an OpenBikeControl brake (MyWhoosh does not yet). If the sensor is lost, the brake is released.

## 1.9.0

- You shift or steer in MyWhoosh or Zwift without a Homewind device? After this update open the Homewind settings, tap "Homewind Karoo" and choose "Use this mode". Otherwise shifting stays off.
- With a Homewind device: shift and steer through it. Connect MyWhoosh or Zwift to Homewind, not to the Karoo. Needs Homewind 3.1.0 or later with Virtual Ride Control turned on and, on the Touch, the input set to Karoo Companion; update Homewind first.
- New start screen: a tap on the other tile switches the mode, after a question. Virtual Ride Control is part of the tile in use, with one main switch and Steering below it.
- When a shift does not go through because shifting is off, the alert says why; the Virtual Shifting field shows the most common reasons.
- Shifting and steering no longer stop while you are on a settings page, in the fan setup or at the QR code.

## 1.8.2

- Extension Library: new description and images for Fan Control and Virtual Ride Control. The app itself is unchanged.

## 1.8.1

- Settings: Virtual Shifting, the ride app, Control without recording and Steering are now their own section "Virtual Ride Control" on a grey card (was "Extras"); the connection and steering status are coloured badges as on the start tiles.
- Zwift and Steering with the Karoo are no longer beta. With Zwift chosen, the settings show how the Karoo appears in Zwift (name in bold) and the steps after every Zwift start.

## 1.8.0

- Zwift (beta): Virtual Shifting and steering also in Zwift, over Wi-Fi. Choose the ride app in the Homewind settings; in Zwift pair "Homewind Karoo XXXX" as trainer, then under Controls, then set your real trainer again.
- Virtual Shifting now runs only during a recorded ride (and in the settings for pairing). New setting **Control without recording (indoor)**: turn it on to shift and steer without recording on the Karoo, as before.
- Texts: no more promise of junction turns from the steer keys (MyWhoosh takes none over OpenBikeControl).

## 1.7.7

- Texts: steering with the bar (starts at about 4°, the further you turn the faster, full from about 12°) and the steer keys (one tap = 3 short presses) in the info screen and the field description.
- Steering with the bar runs fully in Homewind's ride control library (since 1.7.6); a steer press that did not go out is sent again.

## 1.7.6

- Steering with the bar now runs fully in Homewind's ride control library; it feels the same as in 1.7.5.
- A steer press that did not go out is sent again.

## 1.7.5

- Virtual Shifting and steering now run on Homewind's ride control library.
- Steering with the bar: starts at about 4°, the further you turn the faster it steers, full from about 12°.
- Steer keys ◀ ▶ on the field: one tap gives 3 short presses; a new tap restarts in its direction.
- Fixed: with the Shift and Steering fields on one page, Shift − could run Steering ◀ (also the fan keys could mix up).
