# b2.opendvrip

View live cameras, search recordings and configure a compatible DVR, NVR or IP camera from Android. The app connects directly to the recorder using DVRIP (Sofia) over TCP. It needs no cloud account, relay or device ID and includes no ads or analytics.

**Android 10+ · H.264 video · Default TCP port 34567 · Early release 0.1.0**

[Download the signed APK](https://github.com/bboldi/b2.opendvrip/releases/download/v0.1.0/b2.opendvrip-0.1.0.apk) · [SHA-256 checksum](https://github.com/bboldi/b2.opendvrip/releases/download/v0.1.0/b2.opendvrip-0.1.0.apk.sha256) · [Release notes](https://github.com/bboldi/b2.opendvrip/releases/tag/v0.1.0)

## Get connected

1. Open the signed `b2.opendvrip-0.1.0.apk` on your phone and follow the Android installation prompt. If you're building from source, see [Build and test](#build-and-test).
2. Join the recorder's local network or connect to it through a VPN.
3. Enter the recorder's IP address or hostname without `http://`, its DVRIP port, and your recorder username and password. Tap **Connect**.
4. Tap a camera in **Live** to enlarge it. Pinch to zoom up to 5×, drag to pan, or double-tap to zoom in and back out.

The app remembers one recorder. Use **Menu → Connection** to change it. **Forget saved login** removes the credentials from this phone and keeps saved pictures and clips.

> **Keep the DVRIP port off the public internet.** The app uses plain TCP. Video, configuration data and the recorder's login hash travel without transport encryption. The saved connection is encrypted on the phone using a key held in Android Keystore.

## Watching and saving footage

| Screen | What you can do |
| --- | --- |
| **Live** | Watch the camera grid, switch between **Full quality** and **Lower bandwidth**, take a snapshot or record live video. Compatible devices also support audio, talk and motorized pan, tilt and zoom (PTZ). |
| **Recordings** | Select a camera and time range using the **recorder's local clock**. Search videos or pictures, play back a recording, seek through it or save a clip. |
| **Saved** | View, share or delete local copies, even while disconnected. From the connection screen, tap **Saved on this phone**. |

MP4 videos go to `Movies/b2.opendvrip/` and JPEG pictures to `Pictures/b2.opendvrip/`. A clip can start slightly early so it begins on a decodable frame. A filename ending in `_PARTIAL.mp4` means the export is incomplete. Check it before relying on it.

The microphone permission is for talking to the recorder speaker. Notifications show export progress and completion.

## Recorder setup

Open **Menu → Recorder setup**. Select a section to load its current values. For camera settings, choose the camera at the top of the form. **Alarm inputs** has its own input selector.

- **Cameras & events** covers video streams, recording schedules, motion detection and alarm inputs.
- **Connections** covers network addresses, Wi-Fi and email.
- **Recorder** covers general settings, clock display and locale, plus read-only system and storage information.

Review edits with **Apply changes** and confirm with **Save**. Changing network settings can disconnect the app. The recorder clock, restart and factory reset have separate controls. A factory reset can erase the recorder's configuration.

### Draw a motion detection area

1. Open **Motion detection**, select a camera and tap **Edit motion area**. Green cells with a dot detect motion. Gray cells are ignored. The camera's **Enabled** switch controls detection for the entire area.
2. Compare the grid with the recorder's own motion screen. If the device doesn't report its grid size, enter the number of columns and rows. Tap the dimensions to adjust them or flip the layout horizontally or vertically. The phone remembers manual adjustments per camera until you save a new connection.
3. Tap a cell to toggle it or drag to paint several cells. **Cancel** discards the grid edits. **Done** returns to the settings form.
4. Once the pattern matches what you want, tap **Apply changes → Save** to write it to the recorder.

## Compatibility and troubleshooting

- **Can't connect?** Check the address, DVRIP port and account permissions. The app needs direct network access to the device. It doesn't discover cameras or use a vendor's cloud login.
- **The grid works but an enlarged camera doesn't?** The grid uses the preview stream (`Extra1`). Enlarging a camera requests the main stream. Try **Lower bandwidth** and check that both streams use H.264. H.265/HEVC decoding isn't supported.
- **Missing recordings?** Compare the recorder's clock with your search times and check the selected camera and media type.
- **Missing controls or rejected settings?** Firmware varies across devices. Audio, talk, PTZ and settings support depend on the recorder and account. Configuring motion detection doesn't enable phone alerts.

For compatibility reports, include the device model, firmware, Android version, stream codec and steps to reproduce. Remove credentials, addresses, serial numbers and private footage before sharing anything.

## Build and test

Install JDK 17, Android SDK Platform 36 and Build Tools 36.0.0. Set `ANDROID_HOME` to the SDK directory or set `sdk.dir` in an untracked `local.properties` file. Run the included Gradle wrapper from the repository root. On Windows use `gradlew.bat`.

```sh
./gradlew :app:assembleDebug
./gradlew :protocol:test :app:testDebugUnitTest :app:lintDebug
```

The installable debug APK is `app/build/outputs/apk/debug/app-debug.apk`. The JVM tests use fixtures and simulated streams, so they run without a recorder or phone.

For distribution, run `./gradlew :app:assembleRelease`. This produces `app/build/outputs/apk/release/app-release-unsigned.apk`. [Sign the APK](https://developer.android.com/studio/publish/app-signing) with your own private release key and [verify it with apksigner](https://developer.android.com/tools/apksigner) before sharing it. Keep the key outside the repository and back it up. Updates require the same signing identity. Debug and release builds share the package ID `com.b2ss.b2.opendvrip` and normally have different signatures.

### Optional recorder checks

These checks **read real footage and save a ten-second clip to the phone**. Use a test device with the debug app installed and a saved login. The recorder needs at least two channels, working previews on every channel and a recording of at least ten seconds on camera 2 within the last hour.

```sh
./gradlew :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -e recorderChecks true com.b2ss.b2.opendvrip.test/com.b2ss.b2.opendvrip.checks.UiChecks
```

## Repository layout

| Path | Contents |
| --- | --- |
| [app/src/main](app/src/main) | Android UI, recorder settings, motion grid, playback, audio, local storage and MP4 export |
| [protocol/src/main](protocol/src/main) | Kotlin/JVM DVRIP client, TCP framing, login, session handling and media parsing |
| [app/src/test](app/src/test) and [protocol/src/test](protocol/src/test) | Local tests for settings, streams, exports and protocol behavior |
| [app/src/androidTest](app/src/androidTest) | Opt-in device checks for connection, live video, rotation, playback and export |
| [gradle/wrapper](gradle/wrapper) | Gradle wrapper used by both modules |

DVRIP control messages use a 20-byte binary header followed by JSON. Media packets carry encoded frames. The protocol implementation draws on packet captures and prior work including [python-dvr](https://github.com/NeiroNx/python-dvr).

## License

[MIT](https://opensource.org/license/mit). See the [third-party notices](app/src/main/assets/licenses/NOTICE) and [Apache License 2.0](app/src/main/assets/licenses/APACHE-2.0.txt) for bundled libraries.

This is an independent project. Use it only with devices you own or have permission to access.
