# RideBand — Always-On Map Navigation for Xiaomi Smart Band 11

Clean-room companion Android app, Xiaomi Smart Band 11 Vela QuickApp (`.rpk`), and live desktop Band 11 simulator built for **always-on free-ride mapping** — **no active route required**.

## Why RideBand?
- **Always-On Free-Ride First**: Streams a live GPS + heading map straight to your wrist the moment you tap **Start Always-On Map**, with zero destination or route required. Optional routes overlay on top without ever gating map display.
- **Built for Band 11 (`212 × 520` Pill AMOLED, HyperOS 4 / Vela)**:
  - Keeps display awake via `@system.brightness` (`setKeepScreenOn`)
  - Works around Vela's lack of `<canvas>` by rendering offscreen MapLibre frames on Android, quantizing to compact 32-color indexed PNGs (~6–14 KB), transferring in 2,400-byte Base64 chunks with IEEE CRC32 + selective retry, and double-buffering `internal://files/map_a.png` / `map_b.png` via `@system.file`.
  - Smoothly glides and rotates the rider chevron locally at 1–2 Hz using lightweight `POS` updates (~95 B) projected onto the cached `MapAnchor`, only pushing a new map image when you near the edge of coverage, turn >22° in Heading-Up mode, or change zoom.
- **Pluggable Xiaomi Band 11 Connection**:
  1. **Direct Bluetooth (SPP `0x1101` / BLE `0xFE95`)** — imports your band's MAC + 16-byte `encryptKey` from Mi Fitness logs (`XiaomiFit.main.log` or `.zip`), runs HMAC-SHA256 / AES-128-CCM session auth, sends `WearPacket(THIRDPARTY_APP)` messages, and supports direct `.rpk` sideloading (`WearPacket(MASS)`).
  2. **Interconnect SDK Bridge** — drop-in reflection bridge for Notify for Xiaomi (`xms-wearable-lib`) or Mi Fitness (`com.xiaomi.xms.wearable`).
  3. **Live Desktop Simulator Bridge** — streams real Android MapLibre snapshots over WebSocket (`adb reverse tcp:8765 tcp:8765`) onto the pixel-accurate `212 × 520` Band 11 desktop simulator.

---

## Project Layout

| Directory | Description |
|---|---|
| `protocol/` | `protocol-v1.md` — RideBand v1 JSON envelope, chunked PNG transfer, CRC32 ACK, and tangent-plane anchor projection spec |
| `band-app/` | Xiaomi Smart Band 11 Vela QuickApp (`.rpk` source, `designWidth: 212`, `@system.interconnect` / `file` / `brightness` / `vibrator`) |
| `android-app/` | Native Kotlin + Jetpack Compose + MapLibre Android companion app (`com.rideband.nav`) |
| `simulator/` | Zero-dependency Node.js + MapLibre GL JS interactive RideBand Studio (`http://127.0.0.1:8765`) |

---

## Quick Start

### 1. Launch the Live Band 11 + Cockpit Simulator (Works Immediately)
```bash
cd simulator
npm test   # verify HTTP, WebSocket, PNG quantization, chunk retry & CRC32
npm start  # opens http://127.0.0.1:8765
```
Open `http://127.0.0.1:8765` to ride in Free-Ride Mode (no route), toggle Optional Route overlay, test Band 11 wrist buttons (`-` / `+` / `HDG` / `AOD` / `SYNC`), and inject packet loss to verify selective chunk retry.

### 2. Test & Build the Band 11 Vela QuickApp (`.rpk`)
```bash
cd band-app
npm test                 # runs 19 protocol & anchor projection unit tests

# To compile a signed .rpk for Xiaomi Smart Band 11:
npm i -g aiot-toolkit
aiot build               # outputs dist/com.rideband.nav.debug.rpk
```
Sideload the `.rpk` onto your Band 11 using **RideBand Android Direct BT**, **AstroBox** (`astrobox-cli install`), or **Notify for Xiaomi**.

### 3. Build & Install the Android Companion App (Pixel 4a)
Requires JDK 17 + Android SDK (`compileSdk 35`):
```bash
# Example macOS setup if not installed yet:
brew install openjdk@17 gradle
brew install --cask android-commandlinetools

cd android-app
gradle assembleDebug
adb -s 15151JEC209222 install -r app/build/outputs/apk/debug/app-debug.apk

# Optional: bridge Pixel 4a live to desktop Band 11 simulator
adb -s 15151JEC209222 reverse tcp:8765 tcp:8765
```

### Connecting to a Physical Xiaomi Smart Band 11 (Direct BT)
1. Pair your Band 11 once in Mi Fitness.
2. In Mi Fitness: **Profile → About → tap the logo 10 times** to export logs (`Download/wearablelog/*.zip`).
3. Force-stop Mi Fitness (so only RideBand holds the Bluetooth control channel).
4. In RideBand Android, tap the **Band status chip → Direct Bluetooth → Import Mi Fitness Log** to auto-fill your Band's MAC and 32-hex `encryptKey`, then tap **Connect Band 11**.
