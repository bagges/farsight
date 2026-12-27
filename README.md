# quest-gopro

Streams the live preview of a GoPro Hero 12 Black directly to a Meta Quest 3/3S. No phone, PC or capture device is involved.

## How it works
1. The Quest joins the GoPro's own Wi-Fi access point (camera IP `10.5.5.9`).
2. The app calls the Open GoPro HTTP API: `GET /gopro/camera/stream/start?port=8554`.
3. The camera sends an MPEG-TS (H.264) stream by UDP to the Quest on port 8554.
4. Media3 ExoPlayer decodes it with small buffers for low latency. A keep-alive request runs every 3 s, and the app reconnects automatically on failure.

## Build and install
```
.\gradlew.bat assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```
Enable Developer Mode on the Quest first. The app appears under Library > Unknown Sources.

## Use
1. On the GoPro: Preferences > Connections > Connect Device > GoPro App. This turns on the camera's Wi-Fi AP. The SSID and password are shown under Connections > Camera Info.
2. On the Quest: Settings > Wi-Fi, join the GoPro network (it has no internet, so confirm staying connected).
3. Open **GoPro Stream**. The status text shows progress, and "Reconnect" restarts the session.

## Limits
- While on the GoPro's Wi-Fi the Quest has no internet.
- The Hero 12 preview stream is H.264 1920x1080 at 30 fps. Only video is played.
- This is a 2D panel app. Use Quest window resizing to make it large.

## Hero 12 stream quirk
The camera's MPEG-TS declares H.264 video (0x1B), AAC audio (0x0F), an unknown stream (0x80)
and an AC-3 stream (0x81) that never carries valid frames. ExoPlayer waits for a format on every
declared track and stalls with "Playback stuck buffering". `GoProTsReaderFactory` therefore reads
only the H.264 stream. Audio is skipped on purpose to keep latency low.

`UdpTsReceiver` accepts an optional capture file that saves the first 4 MB of the stream for
analysis with `ffprobe`.
