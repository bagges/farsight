<p align="center">
  <img src="docs/logo.png" width="160" alt="Farsight logo">
</p>

<h1 align="center">Farsight</h1>

<p align="center">
  Live view from your GoPro Hero 12 Black, straight into your Meta Quest 3 / 3S.<br>
  No phone, no PC, no capture card in between.
</p>

<p align="center">
  <a href="https://github.com/bagges/quest-gopro/actions/workflows/build.yml"><img src="https://img.shields.io/github/actions/workflow/status/bagges/quest-gopro/build.yml?branch=main&label=build&logo=githubactions&logoColor=white" alt="Build"></a>
  <a href="https://github.com/bagges/quest-gopro/releases/latest"><img src="https://img.shields.io/github/v/release/bagges/quest-gopro?logo=android&logoColor=white&color=22D3EE" alt="Latest release"></a>
  <a href="https://github.com/bagges/quest-gopro/releases"><img src="https://img.shields.io/github/downloads/bagges/quest-gopro/total?color=A855F7" alt="Downloads"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0-blue" alt="License: GPL-3.0"></a>
  <br>
  <img src="https://img.shields.io/badge/Meta%20Quest-3%20%7C%203S-1C1E20?logo=meta&logoColor=white" alt="Meta Quest 3 | 3S">
  <img src="https://img.shields.io/badge/GoPro-Hero%2012%20Black-00A8E1" alt="GoPro Hero 12 Black">
  <img src="https://img.shields.io/badge/Kotlin-1.9-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin">
  <img src="https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white" alt="Android 10+">
</p>

---

## Features

- **Direct connection.** The Quest joins the camera's own Wi-Fi. Nothing sits between camera and headset.
- **Low latency.** Frames go straight from the network to the hardware decoder and are shown as soon as they are decoded. There is no playback buffer.
- **Self-healing.** If the stream or the Wi-Fi drops, the app reconnects on its own.
- **Live stats.** The status line shows frame rate, decode time, dropped frames and packet loss.

## Requirements

- Meta Quest 3 or 3S with [Developer Mode](#1-enable-developer-mode-on-the-quest) enabled
- GoPro Hero 12 Black (other models with the Open GoPro HTTP API may work, but are untested)
- A PC or Mac with [ADB](https://developer.android.com/tools/releases/platform-tools) or [SideQuest](https://sidequestvr.com/) for the one-time install

## Installation

### 1. Enable Developer Mode on the Quest

1. Sign in at [developer.oculus.com](https://developer.oculus.com/) with the Meta account used on the headset and create an organization (any name works).
2. In the **Meta Horizon** app on your phone: **Menu → Devices → your Quest → Headset Settings → Developer Mode → On**.
3. Restart the headset.
4. Connect the Quest to your computer with a USB-C cable, put it on and accept **Allow USB debugging** (tick *Always allow from this computer*).

### 2. Install the app

Download `farsight-<version>.apk` from the [latest release](https://github.com/bagges/quest-gopro/releases/latest).

**With ADB:**

```sh
adb install -r farsight-<version>.apk
```

**With SideQuest:** drag the APK onto the SideQuest window while the Quest is connected.

The app then shows up on the Quest under **Library → Unknown Sources**.

## Usage

1. **Turn on the camera's Wi-Fi.** On the GoPro go to **Preferences → Connections**, switch **Wireless Connections** on, then open **Connect Device → GoPro App**. Keep the camera on this screen until the Quest is connected.
2. **Join the camera's network on the Quest.** Go to **Settings → Wi-Fi** and pick the GoPro network (e.g. `GP12345678`). The name and password are shown on the camera under **Connections → Camera Info**. The network has no internet access; confirm that you want to stay connected.
3. **Start Farsight.** The video appears after a second or two. **Reconnect** restarts the session.

The top-left status line tells you what is happening:

| Status | Meaning |
| --- | --- |
| `Suche GoPro unter 10.5.5.9 …` | The camera does not answer. Check that the Quest is on the GoPro Wi-Fi. Its IP should start with `10.5.5.` |
| `Kamera lehnt Stream ab: HTTP …` | The camera is reachable but refused to start the preview. Wake the camera and close any menu on it. |
| `Warte auf Video … 0 UDP-Pakete` | The stream was started but no data arrives. Press **Reconnect**. |
| `Live 30 fps, Empfang→Bild … ms` | Streaming. The milliseconds are the time from receiving a frame to showing it on the Quest. |

## Troubleshooting

- **The GoPro network does not show up.** Set **Connections → Wi-Fi Band** to **2.4 GHz** and open **Connect Device → GoPro App** again. The access point is only active while the camera is in pairing mode or already paired.
- **"Connect Device" is missing.** Switch **Wireless Connections** on first. If that does not help, use **Connections → Reset Connections**.
- **No internet on the Quest.** That is expected while it is connected to the camera. Switch back to your home Wi-Fi when you are done.
- **The image stutters.** Keep the camera within a few meters of the headset, and avoid walls between them. The status line shows packet loss.

## Limitations

- Video only. The camera's audio is skipped on purpose because it would add latency.
- The preview stream is 1920×1080 at 30 fps, which is the camera's preview quality, not the recording quality.
- Flat 2D window. Resize it with the Quest window controls.

## How it works

```
GoPro Hero 12  ──Wi-Fi AP 10.5.5.9──▶  Quest 3/3S
   │  HTTP :8080  /gopro/camera/stream/start?port=8554
   └─ UDP :8554   MPEG-TS (H.264)  ──▶  TsDemuxer ─▶ MediaCodec ─▶ SurfaceView
```

1. `GoProClient` talks to the camera through the [Open GoPro](https://gopro.github.io/OpenGoPro/) HTTP API and sends a keep-alive every 2 s.
2. `UdpTsReceiver` receives the MPEG-TS datagrams on port 8554.
3. `TsDemuxer` extracts the H.264 stream. The camera sends exactly one frame per PES packet, so a frame is complete as soon as the next one starts. A gap in the TS continuity counter means a lost packet. The damaged frame is then dropped and decoding resumes at the next keyframe (every 10 frames).
4. `VideoDecoder` feeds the frames to the hardware decoder in low-latency mode and renders each frame as soon as it is decoded. If the decoder falls behind, the backlog is thrown away instead of growing the delay.
5. A low-latency Wi-Fi lock keeps the Quest's Wi-Fi out of power-save mode, which would otherwise deliver packets in delayed bursts.

**Why not ExoPlayer?** The Hero 12 stream declares four tracks: H.264 video, AAC audio, an unknown stream (`0x80`) and an AC-3 stream (`0x81`) that never carries valid frames. ExoPlayer waits for every declared track and stalls. Its playback buffer also adds latency.

## Building from source

Requirements: JDK 17+ and the Android SDK (platform 34).

```sh
./gradlew assembleDebug          # Windows: .\gradlew.bat assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Tests

`TsDemuxerTest` checks the demuxer against a real camera recording. It runs only if `GOPRO_CAPTURE` points to such a file, and is skipped otherwise:

```sh
GOPRO_CAPTURE=/path/to/capture.ts ./gradlew testDebugUnitTest
```

To record a capture, pass a file to the `captureFile` parameter of `UdpTsReceiver`. It saves the first 4 MB of the stream. Then pull it with `adb pull /sdcard/Android/data/dev.questgopro/files/capture.ts`.

### Releases

The [GitHub Actions workflow](.github/workflows/build.yml) runs the tests on every push and pull request. The APK is built only for releases: pushing a tag like `v1.0.0` builds it and publishes a GitHub release with the APK attached.

Release APKs are signed with the key from these repository secrets:

| Secret | Content |
| --- | --- |
| `SIGNING_KEYSTORE_BASE64` | The keystore file, base64-encoded |
| `SIGNING_STORE_PASSWORD` | Keystore password |
| `SIGNING_KEY_ALIAS` | Key alias |
| `SIGNING_KEY_PASSWORD` | Key password |

Create a key once and keep it safe. Android refuses updates signed with a different key.

```sh
keytool -genkeypair -v -keystore release.jks -alias farsight -keyalg RSA -keysize 4096 -validity 10000
base64 -w0 release.jks   # PowerShell: [Convert]::ToBase64String([IO.File]::ReadAllBytes("release.jks"))
```

Without these secrets, the workflow signs with a temporary debug key. Those APKs install fine, but each build has a different key, so you have to uninstall the previous version first.

## License

Copyright © 2026 Markus Backes

Farsight is free software, licensed under the [GNU General Public License v3.0 or later](LICENSE). You may use, share and modify it. If you distribute it or a modified version, you must keep the copyright and license notices, which name the original author, and publish your full source code under the same license.

## Disclaimer

This is an independent project. It is not affiliated with, endorsed by or sponsored by GoPro, Inc. or Meta Platforms, Inc. GoPro and HERO are trademarks of GoPro, Inc. Meta Quest is a trademark of Meta Platforms, Inc.
