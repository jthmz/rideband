# Changelog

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
