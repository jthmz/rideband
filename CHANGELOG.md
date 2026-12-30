# Changelog

## v0.2.0 — 2026-12-29

**MAXAPACITY Edition + Hardware-Verified Xiaomi Smart Band 11 SPP v2 Stack**

### Highlights
- **MAXAPACITY V4 Race-Team × Tron Neo-Chrome Skin**:
  - Full Voltage Yellow (`#FFEA19`), Tron Cyan (`#1FE0FA`), and Graphite (`#131316`) branding across Android (`MAXAPACITY Nav`), Band 11 Vela `.rpk` (`MAXAPACITY`), custom launcher icon, regenerated Band 11 PNG chevron/icon/backdrop assets, and RideBand Studio simulator.
- **Hardware-Verified Xiaomi Smart Band 11 (`miwear.watch.q66gl`) SPP v2 Protocol**:
  - Step 0 SPP v1 version probe (`BA DC FE ... EF`) → SPP v2 L1 (`A5 A5`, **CRC-16/ARC**, `L1StartReq`, per-DATA `ACK`/`NAK` window).
  - Exact proto2 `ACCOUNT 1/26 & 1/27` mutual auth (`HKDF-SHA256 "miwear-auth"`, AES-128-CCM `CompanionDevice`, post-auth **AES-128-CTR `IV=key`**).
  - Complete `THIRDPARTY_APP` (`20/0` installed list & fingerprint lookup, `20/4` launch app, `20/6 → 20/7` phone app status sync, `20/8 & 20/9` bidirectional Interconnect messaging) and `MASS` (`20/1 + 22/0` + L2 channel-2 `.rpk` sideloading with MD5 & CRC32).
  - **One-Tap Band 11 Setup**: Auto-Detect Bonded Band 11 MAC from Android Bluetooth stack + fixed `XiaomiFit.main.log` `encryptKey` extraction (ignoring `beaconKey`/`irqKey`/`token`).

## v0.1.0 — 2026-12-29

Initial public release of **RideBand** — always-on free-ride map navigation for **Xiaomi Smart Band 11** (`212 × 520` pill AMOLED, HyperOS 4 / Xiaomi Vela) and Android.

### Highlights
- **Always-On Free-Ride Map Mode**: Streams a live GPS + compass map directly to your wrist with **no active route required**. Optional route overlays never gate map streaming.
- **Xiaomi Band 11 Vela QuickApp (`band-app/`)**:
  - `212 × 520` pill-aware AMOLED riding UI with `@system.brightness` (`setKeepScreenOn`), double-buffered `internal://files/map_a.png` / `map_b.png` image swapping, rotated rider chevron, top speed/mode capsule, and bottom `-` / `+` / `HDG` / `AOD` wrist controls.
  - QuickJS-compatible chunked PNG reassembler with IEEE CRC32 validation, selective missing-chunk retry (`MAP_ACK`), 64 KB OOM guard, and tangent-plane anchor projection.
- **Android Companion App (`android-app/`)**:
  - Jetpack Compose OLED rider cockpit with full-bleed MapLibre OpenFreeMap dark/light map, floating live `212:520` Band 11 pill mirror, and one-tap Always-On Ride toggle.
  - Offscreen MapLibre `MapSnapshotter` + 32-color Median-Cut indexed PNG encoder (~6–14 KB per frame) + foreground GPS/compass service.
  - Pluggable Band transports: Direct Xiaomi BT SPP (`0x1101`) / BLE GATT (`0xFE95`) with Mi Fitness log `encryptKey` extractor & `.rpk` sideloader, Interconnect SDK reflection bridge, and WebSocket desktop simulator bridge.
- **Live RideBand Studio Simulator (`simulator/`)**:
  - Zero-dependency Node.js HTTP + RFC 6455 WebSocket server with live MapLibre GL JS (plus offline fallback), pixel-accurate Band 11 hardware bezel, packet-loss retry injector, and `adb reverse` live Android streaming support.
