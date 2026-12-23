<p align="center">
  <img src="karoo3/store/icon.png" width="96" alt="Homewind">
</p>

# Homewind Bike Computer

Bike computer apps for [Homewind](https://homewind.io) ([GitHub](https://github.com/mLihs/Homewind)).

Homewind turns the Xiaomi or Dyson fan you already own into a training fan: your fan follows your effort, by heart rate and power. The apps here bring it to the bike computer: see your wind as data fields and change it from the bars.

| Folder | Device | Status |
| --- | --- | --- |
| [`karoo3/`](karoo3/) | Hammerhead Karoo 3 (karoo-ext extension) | 1.9.0 |

Planned: Garmin (Connect IQ).

## Homewind for Karoo 3

<p align="center">
  <img src="karoo3/store/preview1.jpg" width="240" alt="Homewind data fields on the Karoo">
  <img src="karoo3/store/preview-fan-control.jpg" width="240" alt="Xiaomi and Dyson fans">
  <img src="karoo3/store/preview-ride-control.jpg" width="240" alt="Virtual Ride Control: shifting and steering">
  <img src="karoo3/store/preview3.jpg" width="240" alt="More at hwnd.app">
</p>

**Two ways to run it**

- **Homewind Companion:** a Homewind device on your Wi-Fi controls the fans; the Karoo shows its state and changes its settings.
- **Homewind Karoo:** the Karoo controls up to four Xiaomi or Dyson fans itself, from the heart rate and power sensors paired on the Karoo. No extra device.

**Features**

- **See your wind.** Fan speed, mode and the state of every fan in fields that look like the Karoo's own, in Homewind colours.
- **Change it on the go.** Plus and minus shift your heart rate range by 5 bpm; a third button switches Pure → Smart → Hybrid. From the touch screen, SRAM AXS bonus buttons or Wireless Blips.
- **Three modes.** Pure follows your heart rate, Smart falls slowly after hard efforts, Hybrid adds power so the fan reacts before your heart rate does.
- **Watch the ride.** Graphs of fan speed and heart rate over the last 10 minutes, plus sensor, app and trainer fields (Companion).
- **Fan setup on the Karoo** (Homewind Karoo): Xiaomi login by QR code, Dyson login by e-mail code, or add fans by hand. Fans run only while a ride records and cool down at the end.
- **Virtual Shifting and steering** for MyWhoosh, Zwift and other OpenBikeControl apps: shift from AXS bonus buttons or Blips, steer by turning the bar or with the Steering field. In Homewind Karoo mode the Karoo is the controller; in Homewind Companion mode it works through a Homewind with Virtual Ride Control.
- **Demo mode** with a simulated ride, for photos and trying the fields without fans.

**What you need**

- Hammerhead Karoo 3. Older Karoo models are not supported.
- Homewind Companion: Homewind firmware 2.2 or later (2.0/2.1 work, but use one of Homewind's two browser connections). Shifting and steering through Homewind need firmware 3.1.0 or later (Virtual Ride Control).
- Homewind Karoo: Xiaomi or Dyson fans on your Wi-Fi and a heart rate sensor paired on the Karoo (power meter or trainer for Hybrid).
- Karoo on the same Wi-Fi. The Karoo turns Wi-Fi off when a ride starts: tap a field that says *Wi-Fi off* to turn it back on.

**Set it up**

1. **Install.** On your phone, open the [latest release](https://github.com/mLihs/Homewind-Bike-Computer/releases/latest), copy the link to the APK and share it to the Hammerhead Companion app. Updates then appear in the Karoo's Extension Library.
2. **Choose a mode.** Open Homewind on the Karoo. *Homewind Companion*: search for your device (`homewind-xxxxxxxx`) or type its IP address. *Homewind Karoo*: open *Setup fans* and add your Xiaomi or Dyson fans.
3. **Add fields.** Profile editor → tap a field → Extensions → Homewind.
4. **Map buttons** (optional). Sensors → your AXS groupset → Configure Controls → Karoo Action → Homewind.
5. **Ride.** Turn Wi-Fi on in the ride app. The fields connect within seconds.

**FAQ**

- **Offline, or the search finds nothing:** usually a Wi-Fi repeater between Karoo and Homewind or the fans. Connect the repeater by cable or check which access point each device uses. A fixed IP address in the router helps.
- **Wi-Fi off:** the ride app turned Wi-Fi off; tap the field to turn it on.
- **Both modes at once?** No. Use one controller for the same fans, or they fight over the speed.

More at [homewind.io](https://homewind.io).

All fields, buttons and technical details: [`karoo3/README.md`](karoo3/README.md).

Hammerhead, Karoo and SRAM AXS belong to their owners. Homewind is an independent project.

## Development

### Updates on the Karoo

The app declares an update manifest (`io.hammerhead.karooext.MANIFEST_URL`): `https://github.com/mLihs/Homewind-Bike-Computer/releases/download/karoo3-latest/manifest.json`. Every signed release rewrites it (release `karoo3-latest`, a fixed channel so other releases in this repo do not interfere), including the icon and the carousel images for the Extension Library (`iconUrl`, `screenshotUrls` → `karoo3/store/` on `main`; replace the files there to change them without a release; which images and their order is set in `karoo3.yml`; the drawn ones come from `karoo3/store/src/gen.py`). The Karoo compares `latestVersionCode` with the installed `versionCode` and offers the update in its Extension Library.

### Builds and releases

GitHub Actions builds and tests the Karoo APK on every push to `main` that touches `karoo3/`.

**Release:** raise `versionName` and `versionCode` in `karoo3/app/build.gradle.kts` and push. `versionCode` = (major × 10000 + minor × 100 + patch) × 100 (1.7.4 → 1070400; the last two digits are for betas); the workflow stops if they do not match. If there is no tag `karoo3-v<versionName>` yet, the workflow creates it and a GitHub release with `homewind-karoo3-v<version>.apk`. Pushes without a new version only build.

**Signing:** with the repository secrets below the release APK is signed with a fixed key, so new versions install over old ones. Signing happens only for pushes to `main`; pull requests and other branches build the debug APK as an artifact. Without the secrets nothing is released.

**Hardening:** actions are pinned to commit hashes, karoo-ext is checked against its reviewed commit, the workflow is read-only by default, and the release runs in its own job that has write access but never sees the signing key.

| Secret | Content |
| --- | --- |
| `KAROO_KEYSTORE_BASE64` | the keystore file, base64 |
| `KAROO_KEYSTORE_PASSWORD` | keystore password |
| `KAROO_KEY_ALIAS` | key alias |
| `KAROO_KEY_PASSWORD` | key password |

Create the key once (keep the file and passwords safe, never commit them):
```sh
keytool -genkeypair -v -keystore homewind-karoo.jks -alias homewind -keyalg RSA -keysize 4096 -validity 10000
base64 -i homewind-karoo.jks | pbcopy   # macOS: copies the value for KAROO_KEYSTORE_BASE64
```
Add the four secrets under Settings → Secrets and variables → Actions.

## License

Homewind License (PU + CU): free for private, non-commercial use; commercial use needs a separate license. See [LICENSE](LICENSE).

Third-party parts keep their own licenses: karoo-ext (Apache-2.0, built from source in CI), OkHttp, Jetpack Glance, AndroidX Core, Kotlin coroutines, ZXing (QR code) and the Gradle wrapper (all Apache-2.0).
