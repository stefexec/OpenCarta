<div align="center">
  <img src="fastlane/metadata/android/en-US/images/icon.png" alt="OpenCarta Icon" width="112" height="112" />
  <h1>OpenCarta</h1>
  <p>
    <strong>Open-source native Android &amp; Web Bluetooth controller for the Focus V Carta Sport and Carta 2</strong>
  </p>
  <p>
    <a href="https://github.com/stefexec/OpenCarta/releases/latest">
      <img src="https://img.shields.io/github/v/release/stefexec/OpenCarta?style=for-the-badge&color=F4A024" alt="Latest Release" />
    </a>
    <a href="LICENSE">
      <img src="https://img.shields.io/badge/License-GPL--3.0--or--later-blue?style=for-the-badge" alt="License: GPL-3.0-or-later" />
    </a>
    <img src="https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Android 8.0+" />
    <img src="https://img.shields.io/badge/Bluetooth-BLE%20GATT-0082FC?style=for-the-badge&logo=bluetooth&logoColor=white" alt="BLE GATT" />
  </p>
  <p>
    <a href="#-download">Download</a> •
    <a href="#-screenshots">Screenshots</a> •
    <a href="#-features">Features</a> •
    <a href="#-privacy--permissions">Privacy</a> •
    <a href="#-building-from-source">Build</a> •
    <a href="#-contributing">Contributing</a> •
    <a href="PROTOCOL.md">BLE Protocol Docs</a>
  </p>
</div>

---

No account. No telemetry. No cloud lock-in. OpenCarta talks to your **Focus V Carta Sport** or **Carta 2** directly over Bluetooth Low Energy. It is built from scratch with Kotlin & Jetpack Compose, ships with a zero-install Web Bluetooth version, and documents the full reverse-engineered GATT protocol.

> [!NOTE]
> **Tested devices:** Focus V **Carta Sport** and **Carta 2**. Other Carta models may work if they use the same protocol. Please [open an issue](https://github.com/stefexec/OpenCarta/issues) with a packet log if you try one.

## 📥 Download

| Channel | Notes |
| :--- | :--- |
| [**GitHub Releases**](https://github.com/stefexec/OpenCarta/releases/latest) | Signed APK. Recommended. Works great with [Obtainium](https://github.com/ImranR98/Obtainium) for automatic updates. |
| **F-Droid** | The first submission ([`fdroiddata!57055`](https://gitlab.com/fdroid/fdroiddata/-/merge_requests/57055)) was closed under F-Droid's 3-month maintenance policy and will be resubmitted once eligible. |
| [**Web app**](index.html) | No install: open `index.html` in a Chromium-based browser (see [Web Bluetooth](#web-bluetooth-app)). |

## 📱 Screenshots

<table>
  <tr>
    <td align="center"><img src="fastlane/metadata/android/en-US/images/phoneScreenshots/1.jpg" width="180" alt="Device Connect" /><br/><sub>Connect</sub></td>
    <td align="center"><img src="fastlane/metadata/android/en-US/images/phoneScreenshots/2.jpg" width="180" alt="Sesh Control" /><br/><sub>Sesh control</sub></td>
    <td align="center"><img src="fastlane/metadata/android/en-US/images/phoneScreenshots/3.jpg" width="180" alt="Curve Studio" /><br/><sub>Curve Studio</sub></td>
    <td align="center"><img src="fastlane/metadata/android/en-US/images/phoneScreenshots/4.jpg" width="180" alt="Presets &amp; LEDs" /><br/><sub>Presets &amp; LEDs</sub></td>
    <td align="center"><img src="fastlane/metadata/android/en-US/images/phoneScreenshots/5.jpg" width="180" alt="Achievements &amp; Settings" /><br/><sub>Badges &amp; settings</sub></td>
  </tr>
</table>

## ✨ Features

### 🔥 Sesh control & live telemetry
- Live atomizer temperature, target, remaining time, heat-up / sesh phase, battery % and charging state (`0x99`, ~2 Hz).
- **Start / Stop** with one tap. Start is blocked while no atomizer is attached.
- **Live temperature & timer sliders** apply instantly as a manual session (slot `0`), without touching your saved presets.
- Physical button actions (double-press **+10 s boost**, single-press abort) are tracked correctly.
- Idle auto-off countdown with progress bar under the device graphic.

### 📈 Curve Studio
- Changes the target temperature **during** a session, e.g. for quartz-banger cooling curves or ramps (verified on-device).
- 5 built-in profiles: *Quartz Banger Cooling Curve*, *Live Rosin Terpene Ladder*, *Cold-Start Smooth Ramp*, *Live Resin / BHO Flavor → Cloud*, *Flash Melt → Mellow Finish*.
- Drag-and-drop breakpoint editor, **Smooth** or **Stepped** interpolation, range generator, custom saved curves.
- Live graph of target vs. actual atomizer temperature.

### 🎛 Presets
- Edit all 5 **concentrate** presets (150–340 °C / 300–650 °F, 10–120 s) and **dry-herb** presets (100–240 °C / 212–450 °F, 30–240 s).
- Saved straight to the Carta's flash with the same command as the official app (`0x66`). The device converts the °C/°F tables itself.
- Presets are cached locally, so they show up instantly before the device has synced.

### 🌈 LEDs
- 5 LED slots, each with 5 RGB colour stops and an animation: **Rotate**, **Pulse**, **Fade**, **Sparkle** or **Static**.
- LEDs on/off (stealth mode) and slot switching.

### ⚙️ Device settings
- °C / °F, vibration strength (20–100 %), Low Power Mode, LED and sleep timeouts (1–15 min).
- Rename the device (up to 29 bytes, Unicode-safe), resync the clock, **Power Off**.
- **BLE packet inspector:** live TX/RX log with decoded labels plus a raw-hex sender for protocol research.

### 🏆 Stats, history & badges
- **Session history** from live sessions plus the device's own offline log (`0xfa`/`0xfc`), synced once per connection. Device timestamps (UTC) are converted to your local time, and sessions the app saw live are never counted twice.
- Optional **calendar** tab with daily counts, monthly stats, peak day, average temperature and duration.
- 23 badges: milestones (*First Flight* → *3000 Dab Elite*, *710 Club*), habits (*Wake & Bake*, *Night Owl*, streaks), style (*Terp Connoisseur*, *Lava Walker*, *Curve Master*) and more.
- **Plays nice with the official app:** OpenCarta syncs the clock in UTC like the official app and **never** clears the device's session log (`0xfd`), so your history stays intact there.

### 🌐 Web Bluetooth app
`index.html` runs in Chrome / Edge / Brave / Opera on desktop and Android. It covers live telemetry, session control, presets, LED editor, timeouts, rename, Power Off, the packet log and the full Curve Studio.

### 📖 Protocol documentation
[`PROTOCOL.md`](PROTOCOL.md) documents the GATT services, framing, every known command and notification with captured example frames, the remaining unknown bytes, and practical implementation notes.

## 🚧 Known gaps

| Area | Status |
| :--- | :--- |
| **Dry-herb sessions** | Herb preset tables (`0x44`/`0x55`) can be edited and are preserved, but no live dry-herb session has been captured yet, so there is no herb start/mode switch. |
| **Handshake metadata** (`0xce`, `0x82`) | Received on connect, not decoded yet. |
| **Fault bits** | Only "atomizer attached" (`0x99` byte 2, bit `0x40`) is known. Short/overheat bits, `0x99` byte 4 high nibble, `0xfc` flags and scan-response byte 18 are still unknown. |
| **OTA / counter reset** | Telink OTA and counter/factory reset are not implemented. |

Got a Carta and a few minutes? See [Contributing](#-contributing). New captures are the fastest way to close these gaps.

## 🔒 Privacy & permissions

- **Everything stays on your phone.** No internet permission, no analytics, no accounts. History, curves and badges live in local app storage.
- **Android 12+:** asks for *Nearby devices* (`BLUETOOTH_SCAN` with `neverForLocation`, `BLUETOOTH_CONNECT`).
- **Android 8–11:** Android requires *Location* for BLE scans. OpenCarta never reads or stores your location.

## ⚠️ Disclaimer

OpenCarta is an independent community project. It is **not affiliated with, endorsed by or supported by Focus V**. "Carta" is a trademark of its owner and is used here only to describe compatibility. The protocol was reverse-engineered from the official app's Bluetooth traffic for interoperability. You use this software at your own risk, so keep an eye on your device while heating, as you would with the official app.

## 🛠 Building from source

### Android app

Requirements: Android SDK (API 35) and **JDK 17 or 21**. Gradle 8.14 does not run on newer JDKs yet.

```bash
cd android
./gradlew assembleDebug          # debug APK -> app/build/outputs/apk/debug/
./gradlew testDebugUnitTest      # unit tests (protocol encoder/decoder, history sync)
./gradlew assembleRelease        # minified, unsigned release APK
```

If your default JDK is newer, point Gradle at an older one, e.g. on Arch Linux:

```bash
JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew assembleDebug
```

### Web Bluetooth app

Web Bluetooth needs a secure context (`https://` or `http://localhost`):

```bash
python3 -m http.server 8000
```

Open <http://localhost:8000> in a Chromium-based browser and click **Connect Carta**. On Linux, enable `chrome://flags/#enable-experimental-web-platform-features` if no devices show up.

### Project layout

```text
android/app/src/main/java/dev/gurk/opencarta/
├── OpenCartaApp.kt            # Application: owns BLE manager + repositories (survives Activity recreation)
├── MainActivity.kt            # Permissions, navigation, Compose root
├── ble/
│   ├── CartaProtocol.kt       # UUIDs, state model, packet builders (CartaPackets)
│   ├── CartaParser.kt         # Pure notification decoder (0x99, 0xaa, 0x22–0x55, 0xe6–0xea, 0xd2, 0xfc, ...)
│   └── CartaBleManager.kt     # Scan, connect, paced write queue, handshake, state updates
├── data/                      # Curves, session history + device sync, achievements (SharedPreferences)
└── ui/                        # Jetpack Compose screens & components
android/app/src/test/          # JVM unit tests using captured packets from PROTOCOL.md
index.html                     # Standalone Web Bluetooth app
PROTOCOL.md                    # Reverse-engineered BLE protocol reference
```

## 🤝 Contributing

Bug reports, captures and pull requests are welcome.

**Capturing new protocol data** (no root needed):
1. Enable *Developer options* → **Enable Bluetooth HCI snoop log** on an Android phone and toggle Bluetooth off and on.
2. Do the action in the official app that you want to decode (e.g. a dry-herb session), and note the time and what you did.
3. Pull the log with `adb bugreport` (the file is `FS/data/misc/bluetooth/logs/btsnoop_hci.log` inside the zip) and open it in Wireshark, filtered on `btatt`.
4. Open an issue with the relevant frames. Please **remove your MAC address and serial number** before posting.

You can also use OpenCarta's built-in **packet inspector** to send raw hex and watch the device's answers.

**Code:** Run `./gradlew testDebugUnitTest` before opening a PR. If you decode a new packet, add a test with the captured bytes in `android/app/src/test/` and document it in `PROTOCOL.md`.

## 📄 License

Licensed under the [**GNU General Public License v3.0 or later**](LICENSE) (`GPL-3.0-or-later`).
