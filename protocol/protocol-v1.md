# RideBand v1 Wire Protocol & Architecture Spec

Clean-room always-on map streaming protocol for **Xiaomi Smart Band 11** (`212 × 520` pill AMOLED, HyperOS 4 / Xiaomi Vela QuickApp `.rpk`) and **Android Companion App** (Kotlin + Jetpack Compose + MapLibre Native).

## Design Goals
1. **Always-On Free-Ride First**: Map rendering and streaming work immediately from GPS + heading with **zero active route required**. Optional route overlays are additive and never gate map display.
2. **Band 11 Pill Geometry (`212 × 520`)**: Top and bottom 56px caps are heavily rounded by the pill bezel. Safe interactive HUD widgets sit inside `y = [48..472]` with generous horizontal inset near the caps; the map raster fills edge-to-edge `212 × 520`.
3. **Zero `<canvas>` Dependency**: Vela wearable QuickApps omit `<canvas>`. Phone renders map snapshots offscreen via MapLibre, quantizes to compact indexed PNG (target 6–14 KB), chunks over Interconnect/BLE, and the Band writes double-buffered `internal://files/map_a.png` / `map_b.png` via `@system.file` for flicker-free `<image>` swaps.
4. **Smooth Local Tracking Between Map Frames**: Between map image refreshes, the phone streams tiny `POS` packets (~95 bytes, 1–2 Hz). The Band projects `(lat, lon)` onto the cached `MapAnchor` locally and moves the rider marker smoothly without re-downloading images until coverage/heading thresholds trigger a fresh snapshot.

---

## Envelope Format

All messages are UTF-8 JSON objects:

```json
{
  "v": 1,
  "t": "POS",
  "seq": 42,
  "ts": 1735497600000,
  "p": {}
}
```

| Field | Type | Description |
|---|---|---|
| `v` | int | Protocol version (`1`) |
| `t` | string | Message type (`HELLO`, `HELLO_ACK`, `MAP_BEGIN`, `MAP_CHUNK`, `MAP_END`, `MAP_ACK`, `POS`, `CMD`, `PING`, `PONG`) |
| `seq` | int | Monotonic per-sender sequence number |
| `ts` | long | Epoch milliseconds |
| `p` | object | Message-specific payload |

---

## Message Payloads

### 1. `HELLO` (Phone → Band)
```json
{
  "role": "phone",
  "app": "rideband",
  "ver": "1.0.0",
  "maxChunk": 2400,
  "modes": ["free", "route"]
}
```

### 2. `HELLO_ACK` (Band → Phone)
```json
{
  "ok": true,
  "model": "xiaomi_band_11",
  "w": 212,
  "h": 520,
  "keepOn": true,
  "zoom": 16,
  "hu": true
}
```

### 3. `MAP_BEGIN` (Phone → Band)
Starts a new chunked raster frame (`fid` = monotonic frame ID).
```json
{
  "fid": 7,
  "fmt": "png",
  "bytes": 9840,
  "chunks": 5,
  "w": 212,
  "h": 520,
  "anchor": {
    "lat": 37.774929,
    "lon": -122.419416,
    "mpp": 1.1943,
    "bearing": 42.0,
    "rx": 106,
    "ry": 340,
    "zoom": 16,
    "hu": true
  }
}
```
- `anchor.lat`, `anchor.lon`: Geographic center of the rendered `w × h` map image.
- `anchor.mpp`: Meters per pixel at `anchor.lat` for this snapshot zoom.
- `anchor.bearing`: Map rotation clockwise from north in degrees (`0` = North-Up; rider heading in Heading-Up mode).
- `anchor.rx`, `anchor.ry`: Ideal rider anchor pixel when frame was rendered (`(106, 340)` in Heading-Up riding mode for forward look-ahead; `(106, 260)` in North-Up mode).
- `anchor.zoom`: Integer zoom level (`13`–`18`, default `16`).
- `anchor.hu`: `true` = Heading-Up, `false` = North-Up.

### 4. `MAP_CHUNK` (Phone → Band)
```json
{
  "fid": 7,
  "i": 0,
  "n": 5,
  "d": "<standard base64 of <=2400 raw bytes>"
}
```

### 5. `MAP_END` (Phone → Band)
```json
{
  "fid": 7,
  "crc": 3189245102
}
```
- `crc`: Unsigned 32-bit CRC32 (IEEE 802.3 polynomial `0xEDB88320`) of the reassembled raw PNG bytes.

### 6. `MAP_ACK` (Band → Phone)
```json
{
  "fid": 7,
  "ok": true,
  "missing": []
}
```
- If any chunks were dropped, `ok` is `false` and `missing` lists missing zero-based chunk indices (e.g. `[2, 4]`). Phone retransmits only those chunks and re-sends `MAP_END`.
- If CRC mismatches after all chunks arrive, `ok` is `false`, `missing` is `[]`, and `err` is `"crc_mismatch"`.

### 7. `POS` (Phone → Band, 1–2 Hz)
```json
{
  "lat": 37.775102,
  "lon": -122.419210,
  "hdg": 44.5,
  "spd": 26.4,
  "acc": 4.0,
  "road": "Market St",
  "mode": "free",
  "turn": null
}
```
- `spd`: Speed in km/h.
- `hdg`: Rider course/compass heading in degrees `[0, 360)`.
- `mode`: `"free"` (no route) or `"route"` (optional route overlay active).
- `turn`: `null` in Free-Ride mode, or `{ "icon": "left"|"right"|"straight"|"uturn"|"arrive", "dist": 120, "text": "Oak St" }` when an optional route is active.

### 8. `CMD` (Band → Phone)
```json
{ "cmd": "zoom_in" }
{ "cmd": "zoom_out" }
{ "cmd": "toggle_heading" }
{ "cmd": "toggle_keep_on" }
{ "cmd": "refresh_map" }
```

### 9. `PING` / `PONG`
```json
{ "nonce": 10293 }
```

---

## Anchor Projection Math (Geo → Band Pixel)

Given cached `anchor` (`lat0`, `lon0`, `mpp`, `bearing`, `w=212`, `h=520`) and current GPS `(lat, lon)`:

1. Local tangent-plane offset in meters:
   - `dy_north = (lat - lat0) * 111320.0`
   - `dx_east  = (lon - lon0) * 111320.0 * cos(lat0 * PI / 180)`
2. Rotate by map bearing `theta = bearing * PI / 180` (screen Y points down, map bearing is clockwise from North):
   - `x_map =  dx_east * cos(theta) - dy_north * sin(theta)`
   - `y_map = -(dx_east * sin(theta) + dy_north * cos(theta))`
3. Convert meters to pixels relative to image center `(w / 2, h / 2)`:
   - `px = (w / 2) + (x_map / mpp)`
   - `py = (h / 2) + (y_map / mpp)`
4. Relative rider arrow angle on screen:
   - `arrowDeg = ((hdg - bearing) % 360 + 360) % 360`

## Map Refresh Triggers (Phone-Side Policy)
The phone renders and pushes a new map frame ONLY when:
1. No frame has been ACKed yet (startup or reconnect).
2. Rider pixel `(px, py)` drifts outside the safe inner box (`px < 44 || px > 168 || py < 120 || py > 410`).
3. In Heading-Up mode (`hu == true`), `|shortestAngleDelta(hdg, anchor.bearing)| > 22°` (debounced by min 2.5s interval).
4. User changed zoom, toggled Heading-Up/North-Up, toggled route overlay, or tapped `refresh_map`.

---

## Transport Backends (Android)
1. **Direct Xiaomi Bluetooth Transport (SPP RFCOMM `0x1101` + BLE GATT `0xFE95` / `0x0051` / `0x0052`)**:
   - Imports 16-byte `encryptKey` + `mac` from Mi Fitness log export (`XiaomiFit.main.log`) or manual hex entry.
   - Performs Xiaomi HMAC-SHA256 challenge + AES-CCM session encryption and wraps JSON envelopes inside `WearPacket(type=THIRDPARTY_APP(20))` frames; supports `.rpk` sideloading via `WearPacket(type=MASS(22))`.
2. **Interconnect SDK Bridge (`com.xiaomi.xms.wearable` / Notify `xms-wearable-lib`)**:
   - Uses `Wearable.getNodeApi` / `MessageApi` when Notify for Xiaomi or patched Mi Fitness is present.
3. **Local Simulator WebSocket Bridge (`ws://localhost:8765/ws`)**:
   - Streams identical `RideBand v1` JSON envelopes between Android (via `adb reverse tcp:8765 tcp:8765`) or Browser Cockpit and the `212 × 520` Band 11 Simulator.
