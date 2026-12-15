<p align="center">
  <img src="docs/images/logo.png" width="128" alt="MotoDeck">
</p>

<h1 align="center">MotoDeck</h1>

<p align="center"><a href="README.md">简体中文</a> · <strong>English</strong></p>

<p align="center">Run Android navigation apps on a motorcycle or e-bike dashboard. Lock your phone and keep the map on the dashboard. No root required.</p>

<p align="center">
  <a href="https://github.com/zhanxin-xu/MotoDeck/releases"><img src="https://img.shields.io/github/downloads/zhanxin-xu/MotoDeck/total?label=Release%20downloads&amp;color=0e8874" alt="Total GitHub release asset downloads"></a>
</p>

<p align="center">
  <a href="https://github.com/zhanxin-xu/MotoDeck/releases/latest">Download APK</a> ·
  <a href="#getting-started">Setup</a> ·
  <a href="#vehicle-compatibility">Compatibility</a> ·
  <a href="https://github.com/zhanxin-xu/MotoDeck/issues/new?template=vehicle-report.yml">Report a ride test</a>
</p>

> **Preview** · Requires Android 14 or later. Phone testing so far covers a Xiaomi 17 Pro running Android 17 and HyperOS 4. Most vehicle profiles are experimental.

## On the dashboard

<p align="center">
  <img src="docs/images/kove-450rr.gif" width="504" alt="A Kove 450RR dashboard showing a light map and a dark navigation view with gear and speed on the right">
  <br>
  <sub>Kove 450RR, first-generation Isle of Man edition · Two clips from December 9, 2026 · Map details and mileage blurred</sub>
</p>

[Tested on a real motorcycle](docs/validation/m2-real-bike-450rr.md). MotoDeck keeps navigation visible on the dashboard [while the phone is locked](docs/validation/vd-poc.md).

## Why a separate display?

Riders can use motorcycle and e-bike routing in the mobile version of Amap (高德地图), including voice guidance. MotoDeck runs the app on a second Android display, so the phone screen can show something else or stay off. You can also preview an action camera feed or switch apps from the phone while parked.

<p align="center">
  <img src="docs/images/demo.gif" width="300" alt="Switching between Amap, DJI Mimo and Baidu Maps in the MotoDeck phone preview">
  <br>
  <sub>Phone preview · Switching apps with Quick Apps (快捷应用)</sub>
</p>

## Getting started

1. Check the [vehicle profiles](docs/vehicles/README.md) and the [release notes](https://github.com/zhanxin-xu/MotoDeck/releases). Download the latest `.apk`. The matching `.sha256` file lets you verify it. The badge counts downloads of all release assets, including checksums and repeat downloads.
2. Park the vehicle, connect your phone to a trusted Wi-Fi network and allow MotoDeck notifications. Follow the [illustrated pairing guide](docs/guide/pairing.md) to pair MotoDeck with Android's wireless debugging service on the same phone. Enter the pairing code in the MotoDeck notification.
3. Select your vehicle or dashboard profile, follow the connection prompts and choose an app under **快捷应用** (Quick Apps). Confirm that the dashboard shows the app before setting off.

The background service needs Wi-Fi at startup. Keep either USB debugging or wireless debugging enabled during projection. Some banking apps warn when debugging is enabled. Review the [security guidance](SECURITY.md) before pairing. Only interact with the phone and dashboard while parked.

## Vehicle compatibility

The catalog lists 42 vehicle profiles and three generic profiles across six protocol families. A profile marked **实验** (experimental) still needs testing on the vehicle.

| Vehicle | Evidence |
| --- | --- |
| Kove 450RR, first-generation Isle of Man edition | The [initial MotoDeck test](docs/validation/m2-real-bike-450rr.md) covered pairing, streaming and stopping. A [follow-up test](docs/validation/easyride-450rr.md) confirmed that the generic EasyRide profile also worked on this bike. |
| Kove 450RR, second-generation Isle of Man edition | An [owner confirmed it worked](docs/validation/kove-450rr-man-island-2-owner.md). The report did not include a build number, logs or individual test steps. |
| Kove 450R, 2024 | The [documented rider test](docs/validation/kove-450r-2024-rider.md) used CarWithin. The current MotoDeck EasyRide profile still needs testing on this model. |

For compatible dashboards, see [亿连骑行通用 (EasyRide)](docs/vehicles/easyride.md) or [思骑出行通用 (ThinkerRide)](docs/vehicles/thinkerride.md). Dashboards paired through the 乐骑机车 (Leqi) app, such as the 2025 TARO 荣250, can try [乐骑机车通用](docs/vehicles/leqi.md), which has not been tested on a vehicle yet. The [full catalog](docs/vehicles/README.md) lists connection methods, display settings and test status.

**Tried it on your bike?** [Share your results](https://github.com/zhanxin-xu/MotoDeck/issues/new?template=vehicle-report.yml) even if everything worked. If setup failed, tell us the last step that worked. Remove locations, device identifiers and pairing details from anything you post.

## How it works

Android's `app_process` starts a helper with shell privileges. It creates a trusted virtual display for the selected app. MotoDeck scales the frames to the dashboard resolution, encodes them and sends them using the dashboard's protocol. This works without a vendor car app or a separate Shizuku installation.

## Build and contribute

Use JDK 21 and Android SDK Platform 37. From the repository root, run the following in a POSIX shell or Git Bash.

```sh
cd android
./gradlew :app:assembleDebug :app:testDebugUnitTest :daemon:testDebugUnitTest
```

The unit tests run without a phone or motorcycle. The following guides are in Chinese.

- [Android project](android/README.md) · [Architecture](docs/whitepaper.md) · [Proof of concept](poc/README.md)
- [Test records](docs/validation/README.md) · [Contributing](CONTRIBUTING.md) · [Report a security issue privately](SECURITY.md)

## License and credits

MotoDeck is licensed under [AGPL-3.0-only](LICENSE). MotoDeck implements its own virtual display, background service and user interface. Parts of the dashboard protocols and vehicle settings come from [CarWithin](https://github.com/xmz28/CarWithin) by xmz28. CarWithin's ThinkerRide implementation draws on [MOTO-HUB](https://github.com/vincenzobpt/MOTO-HUB) by Vincenzo Buonomano. See the [third-party notices](THIRD_PARTY_NOTICES.md) for file-level attribution.

MotoDeck is independent of these projects, scrcpy, Shizuku and the phone and vehicle manufacturers.

Copyright © 2026 XuZhanXin and MotoDeck contributors
