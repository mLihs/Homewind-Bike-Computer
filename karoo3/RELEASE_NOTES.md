# Release notes (Homewind for Karoo 3)

One section per version, newest first. The release workflow puts the section of the released
version into the GitHub release and, as plain text, into the update manifest (`releaseNotes`,
shown on the Karoo). Keep each section short; lines start with "- ".

## 1.9.0

- Homewind Companion: the Karoo shifts and steers through Homewind (Homewind is the controller for MyWhoosh or Zwift; needs Homewind with Virtual Ride Control). The Karoo is the controller itself only in Homewind Karoo mode; in Companion mode the ride app choice is hidden.
- Settings: Virtual Ride Control is now part of the tile of the mode in use, with one main switch (Virtual Ride Control) and Steering below it.
- Settings redesigned: you switch the mode on the start screen (tap the other tile, it asks first); the mode pages are tidy cards, the same build for both.
- If you shift and steer in MyWhoosh or Zwift without a Homewind device: tap **Homewind Karoo** on the start screen and choose "Use this mode"; in Homewind Companion mode the Karoo no longer acts as the controller itself.

## 1.8.2

- Extension Library: new description (Fan Control, Virtual Ride Control) and two new images. The app itself is unchanged.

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
