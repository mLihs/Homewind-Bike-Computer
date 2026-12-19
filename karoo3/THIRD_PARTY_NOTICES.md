# Third-party notices (Homewind for Karoo)

Homewind's own code is under [LICENSE](../LICENSE). Homewind Light (the Karoo controls the fans) was ported from Homewind's own firmware and libraries (Homewind firmware `src/core` and `src/fansetup`, SmartMiFanAsync 3.0.0, DysonFanAsync 0.3.0, FanCommon 1.0.0). Two parts of that code have a lineage that is carried along here.

## Code adapted into Homewind

### Xiaomi-cloud-tokens-extractor

The Xiaomi QR login in the fan setup (`light/setup/XiaomiCloud.kt`) is a port of the Homewind firmware's `src/fansetup/FsXiaomi.*`, which follows `xiaomi_cloud.py` of the Xiaomi-cloud-tokens-extractor step by step.

- Source: https://github.com/PiotrMachowski/Xiaomi-cloud-tokens-extractor
- License: MIT

```
MIT License

Copyright (c) 2020 Piotr Machowski

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## Thanks

The Dyson login and the local Dyson MQTT control in the Homewind firmware and in DysonFanAsync were written from the behaviour documented by these projects (no code copied): [opendyson](https://github.com/libdyson-wg/opendyson), [libdyson-rest](https://github.com/cmgrayb/libdyson-rest), [libdyson-neon](https://github.com/libdyson-wg/libdyson-neon), [libpurecool](https://github.com/CharlesBlonde/libpurecool) and the Tasmota Dyson notes. The Karoo port (`light/setup/DysonCloud.kt`, `light/fan/dyson/`) was made from the Homewind code only; none of these projects was opened for it.

Virtual Shifting and Steering speak the OpenBikeControl protocol (https://github.com/OpenBikeControl/openbikecontrol-protocol, MIT). They were written from the specification and Homewind's own captures; no OpenBikeControl or BikeControl code is included. The OBC code is in Homewind's ride control library (`libs/ride-control`), written the same way.

## Libraries in the app

Unchanged by Homewind Light: karoo-ext (Apache-2.0), OkHttp and Okio (Apache-2.0), kotlinx.coroutines (Apache-2.0), AndroidX Glance and Core (Apache-2.0), ZXing core (Apache-2.0). The MQTT client of Homewind Light is Homewind's own (ported from the firmware's `mqtt_min.h`); no MQTT library is used.
