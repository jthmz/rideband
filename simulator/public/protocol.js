// RideBand v1 Wire Protocol Helpers, Projection Math, IEEE CRC32, and Indexed PNG Encoder

export const PROTOCOL_VERSION = 1;
export const BAND_W = 212;
export const BAND_H = 520;
export const MAX_CHUNK_BYTES = 2400;

export const SAFE_BOX = {
  minX: 44,
  maxX: 168,
  minY: 120,
  maxY: 410,
};

export const HEADING_REFRESH_DEG = 22;
export const HEADING_DEBOUNCE_MS = 2500;

// ---- IEEE 802.3 CRC32 (polynomial 0xEDB88320) ----
const CRC32_TABLE = new Uint32Array(256);
for (let i = 0; i < 256; i++) {
  let c = i;
  for (let j = 0; j < 8; j++) {
    c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
  }
  CRC32_TABLE[i] = c >>> 0;
}

export function crc32(bytes) {
  let crc = 0xffffffff;
  for (let i = 0; i < bytes.length; i++) {
    crc = CRC32_TABLE[(crc ^ bytes[i]) & 0xff] ^ (crc >>> 8);
  }
  return (crc ^ 0xffffffff) >>> 0;
}

export function formatCrcHex(crcVal) {
  return "0x" + (crcVal >>> 0).toString(16).toUpperCase().padStart(8, "0");
}

// ---- Base64 Helpers ----
export function bytesToBase64(bytes) {
  let bin = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    const sub = bytes.subarray(i, i + chunk);
    bin += String.fromCharCode.apply(null, sub);
  }
  return btoa(bin);
}

export function base64ToBytes(b64) {
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) {
    out[i] = bin.charCodeAt(i);
  }
  return out;
}

// ---- Envelope Builder ----
export function makeEnvelope(type, seq, payload) {
  return {
    v: PROTOCOL_VERSION,
    t: type,
    seq,
    ts: Date.now(),
    p: payload,
  };
}

// ---- Geometry & Anchor Projection (Exact protocol-v1.md formulas) ----
export function normalizeDeg(deg) {
  return ((deg % 360) + 360) % 360;
}

export function shortestAngleDelta(a, b) {
  let d = ((a - b) % 360 + 540) % 360 - 180;
  return d;
}

/**
 * Meters per CSS pixel in MapLibre GL JS (512px tile scale) at given latitude & zoom.
 */
export function metersPerPixelAtLat(lat, zoom) {
  const earthCirc = 40075016.68557849;
  const latRad = (lat * Math.PI) / 180;
  return (earthCirc * Math.cos(latRad)) / (512 * Math.pow(2, zoom));
}

/**
 * Given rider (lat, lon), map bearing, mpp, and Heading-Up flag, compute the geographic
 * center (lat0, lon0) of the 212x520 snapshot so the rider lands at (rx, ry).
 * Heading-Up: (106, 340) -> 80px ahead of rider; North-Up: (106, 260) -> centered.
 */
export function computeAnchor(riderLat, riderLon, hdg, zoom, hu, mppOverride = null) {
  const bearing = hu ? normalizeDeg(hdg) : 0;
  const rx = BAND_W / 2; // 106
  const ry = hu ? 340 : BAND_H / 2; // 340 in Heading-Up, 260 in North-Up
  const mpp = mppOverride ?? metersPerPixelAtLat(riderLat, zoom);

  const forwardPx = ry - BAND_H / 2; // +80px ahead in Heading-Up, 0 in North-Up
  const forwardMeters = forwardPx * mpp;
  const theta = (bearing * Math.PI) / 180;
  const dNorth = forwardMeters * Math.cos(theta);
  const dEast = forwardMeters * Math.sin(theta);
  const cosLat = Math.cos((riderLat * Math.PI) / 180);

  const lat = riderLat + dNorth / 111320.0;
  const lon = riderLon + dEast / (111320.0 * Math.max(0.01, cosLat));

  return {
    lat: Number(lat.toFixed(6)),
    lon: Number(lon.toFixed(6)),
    mpp: Number(mpp.toFixed(4)),
    bearing: Number(bearing.toFixed(1)),
    rx,
    ry,
    zoom,
    hu,
  };
}

/**
 * Exact Geo -> Band Pixel projection from protocol-v1.md.
 */
export function projectToBand(anchor, lat, lon, hdg = 0, w = BAND_W, h = BAND_H) {
  const dyNorth = (lat - anchor.lat) * 111320.0;
  const dxEast =
    (lon - anchor.lon) * 111320.0 * Math.cos((anchor.lat * Math.PI) / 180);
  const theta = (anchor.bearing * Math.PI) / 180;
  const cosT = Math.cos(theta);
  const sinT = Math.sin(theta);

  const xMap = dxEast * cosT - dyNorth * sinT;
  const yMap = -(dxEast * sinT + dyNorth * cosT);

  const px = w / 2 + xMap / anchor.mpp;
  const py = h / 2 + yMap / anchor.mpp;
  const arrowDeg = normalizeDeg(hdg - anchor.bearing);

  return { px, py, arrowDeg };
}

export function isOutsideSafeBox(px, py) {
  return (
    px < SAFE_BOX.minX ||
    px > SAFE_BOX.maxX ||
    py < SAFE_BOX.minY ||
    py > SAFE_BOX.maxY
  );
}

export function bearingBetween(lat1, lon1, lat2, lon2) {
  const cosLat = Math.cos((((lat1 + lat2) * 0.5) * Math.PI) / 180);
  const dEast = (lon2 - lon1) * 111320.0 * cosLat;
  const dNorth = (lat2 - lat1) * 111320.0;
  return normalizeDeg((Math.atan2(dEast, dNorth) * 180) / Math.PI);
}

export function distanceMeters(lat1, lon1, lat2, lon2) {
  const cosLat = Math.cos((((lat1 + lat2) * 0.5) * Math.PI) / 180);
  const dEast = (lon2 - lon1) * 111320.0 * cosLat;
  const dNorth = (lat2 - lat1) * 111320.0;
  return Math.hypot(dEast, dNorth);
}

// ---- Fast Median-Cut Quantizer + Compact Indexed PNG (Color Type 3) ----

function buildMedianCutPalette(rgba, maxColors = 64) {
  // 5-5-5 bit color histogram (32,768 buckets)
  const hist = new Uint32Array(32768);
  const rSum = new Float64Array(32768);
  const gSum = new Float64Array(32768);
  const bSum = new Float64Array(32768);

  const pixelCount = rgba.length >>> 2;
  for (let i = 0; i < pixelCount; i++) {
    const o = i << 2;
    const r = rgba[o];
    const g = rgba[o + 1];
    const b = rgba[o + 2];
    const idx = ((r >> 3) << 10) | ((g >> 3) << 5) | (b >> 3);
    hist[idx]++;
    rSum[idx] += r;
    gSum[idx] += g;
    bSum[idx] += b;
  }

  const entries = [];
  for (let idx = 0; idx < 32768; idx++) {
    const count = hist[idx];
    if (count > 0) {
      entries.push({
        idx,
        count,
        r: rSum[idx] / count,
        g: gSum[idx] / count,
        b: bSum[idx] / count,
      });
    }
  }

  if (entries.length === 0) {
    return { palette: [[10, 14, 20]], lut: new Uint8Array(32768) };
  }

  const makeBox = (items) => {
    let minR = 255, maxR = 0, minG = 255, maxG = 0, minB = 255, maxB = 0;
    let total = 0;
    for (let i = 0; i < items.length; i++) {
      const e = items[i];
      if (e.r < minR) minR = e.r;
      if (e.r > maxR) maxR = e.r;
      if (e.g < minG) minG = e.g;
      if (e.g > maxG) maxG = e.g;
      if (e.b < minB) minB = e.b;
      if (e.b > maxB) maxB = e.b;
      total += e.count;
    }
    const rRange = maxR - minR;
    const gRange = maxG - minG;
    const bRange = maxB - minB;
    const maxRange = Math.max(rRange, gRange, bRange);
    return { items, total, rRange, gRange, bRange, maxRange };
  };

  const boxes = [makeBox(entries)];
  while (boxes.length < maxColors) {
    // Pick splittable box with largest (maxRange * sqrt(total)) priority
    let bestIdx = -1;
    let bestScore = -1;
    for (let i = 0; i < boxes.length; i++) {
      const bx = boxes[i];
      if (bx.items.length < 2 || bx.maxRange < 2) continue;
      const score = bx.maxRange * Math.sqrt(bx.total);
      if (score > bestScore) {
        bestScore = score;
        bestIdx = i;
      }
    }
    if (bestIdx === -1) break;

    const target = boxes.splice(bestIdx, 1)[0];
    const items = target.items;
    if (target.rRange >= target.gRange && target.rRange >= target.bRange) {
      items.sort((a, b) => a.r - b.r);
    } else if (target.gRange >= target.bRange) {
      items.sort((a, b) => a.g - b.g);
    } else {
      items.sort((a, b) => a.b - b.b);
    }

    const half = target.total / 2;
    let acc = 0;
    let split = 1;
    for (let i = 0; i < items.length - 1; i++) {
      acc += items[i].count;
      if (acc >= half) {
        split = i + 1;
        break;
      }
    }
    boxes.push(makeBox(items.slice(0, split)));
    boxes.push(makeBox(items.slice(split)));
  }

  // Average color per box, then sort palette by luminance for better deflate compression
  const palette = boxes.map((bx) => {
    let rs = 0, gs = 0, bs = 0, tot = 0;
    for (const e of bx.items) {
      rs += e.r * e.count;
      gs += e.g * e.count;
      bs += e.b * e.count;
      tot += e.count;
    }
    return [
      Math.round(rs / tot),
      Math.round(gs / tot),
      Math.round(bs / tot),
    ];
  });

  palette.sort((a, b) => (a[0] * 299 + a[1] * 587 + a[2] * 114) - (b[0] * 299 + b[1] * 587 + b[2] * 114));

  // Build 15-bit LUT for every occupied histogram bucket
  const lut = new Uint8Array(32768);
  const pLen = palette.length;
  for (let i = 0; i < entries.length; i++) {
    const e = entries[i];
    let bestP = 0;
    let bestDist = Infinity;
    for (let p = 0; p < pLen; p++) {
      const dr = e.r - palette[p][0];
      const dg = e.g - palette[p][1];
      const db = e.b - palette[p][2];
      const d = dr * dr * 2 + dg * dg * 4 + db * db;
      if (d < bestDist) {
        bestDist = d;
        bestP = p;
      }
    }
    lut[e.idx] = bestP;
  }

  return { palette, lut };
}

function adler32(bytes) {
  let a = 1;
  let b = 0;
  for (let i = 0; i < bytes.length; i++) {
    a = (a + bytes[i]) % 65521;
    b = (b + a) % 65521;
  }
  return ((b << 16) | a) >>> 0;
}

function zlibStoreFallback(raw) {
  // Valid RFC 1950 zlib wrapper with stored deflate blocks (used only if CompressionStream unavailable)
  const blocks = [];
  const maxBlock = 65535;
  for (let off = 0; off < raw.length; off += maxBlock) {
    const len = Math.min(maxBlock, raw.length - off);
    const isFinal = off + len >= raw.length ? 1 : 0;
    const hdr = new Uint8Array(5);
    hdr[0] = isFinal;
    hdr[1] = len & 0xff;
    hdr[2] = (len >> 8) & 0xff;
    const nlen = ~len & 0xffff;
    hdr[3] = nlen & 0xff;
    hdr[4] = (nlen >> 8) & 0xff;
    blocks.push(hdr, raw.subarray(off, off + len));
  }
  const total = 2 + blocks.reduce((s, b) => s + b.length, 0) + 4;
  const out = new Uint8Array(total);
  out[0] = 0x78;
  out[1] = 0x01;
  let pos = 2;
  for (const b of blocks) {
    out.set(b, pos);
    pos += b.length;
  }
  const adl = adler32(raw);
  out[pos] = (adl >>> 24) & 0xff;
  out[pos + 1] = (adl >>> 16) & 0xff;
  out[pos + 2] = (adl >>> 8) & 0xff;
  out[pos + 3] = adl & 0xff;
  return out;
}

async function zlibDeflate(raw) {
  if (typeof CompressionStream !== "undefined") {
    const cs = new CompressionStream("deflate");
    const writer = cs.writable.getWriter();
    writer.write(raw);
    writer.close();
    const reader = cs.readable.getReader();
    const chunks = [];
    let total = 0;
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      chunks.push(value);
      total += value.length;
    }
    const out = new Uint8Array(total);
    let offset = 0;
    for (const c of chunks) {
      out.set(c, offset);
      offset += c.length;
    }
    return out;
  }
  return zlibStoreFallback(raw);
}

function makePngChunk(typeStr, data) {
  const len = data.length;
  const chunk = new Uint8Array(12 + len);
  const view = new DataView(chunk.buffer);
  view.setUint32(0, len, false);
  chunk[4] = typeStr.charCodeAt(0);
  chunk[5] = typeStr.charCodeAt(1);
  chunk[6] = typeStr.charCodeAt(2);
  chunk[7] = typeStr.charCodeAt(3);
  chunk.set(data, 8);
  const crcVal = crc32(chunk.subarray(4, 8 + len));
  view.setUint32(8 + len, crcVal, false);
  return chunk;
}

/**
 * Quantize RGBA ImageData into a compact indexed PNG (64-color PLTE + zlib IDAT).
 * Typical 212x520 map size: 6 - 14 KB!
 * @param {Uint8ClampedArray|Uint8Array} rgba
 * @param {number} width
 * @param {number} height
 * @param {number} maxColors
 * @returns {Promise<{bytes: Uint8Array, colors: number}>}
 */
export async function encodeQuantizedPng(rgba, width, height, maxColors = 64) {
  const { palette, lut } = buildMedianCutPalette(rgba, maxColors);

  // Build PNG scanlines (filter type 0 = None per row, ideal for palette indices)
  const stride = width + 1;
  const raw = new Uint8Array(stride * height);
  let src = 0;
  for (let y = 0; y < height; y++) {
    const rowOff = y * stride;
    raw[rowOff] = 0; // Filter None
    for (let x = 0; x < width; x++) {
      const r = rgba[src];
      const g = rgba[src + 1];
      const b = rgba[src + 2];
      src += 4;
      const key = ((r >> 3) << 10) | ((g >> 3) << 5) | (b >> 3);
      raw[rowOff + 1 + x] = lut[key];
    }
  }

  const compressed = await zlibDeflate(raw);

  // PNG Signature
  const sig = new Uint8Array([137, 80, 78, 71, 13, 10, 26, 10]);

  // IHDR (width, height, bitDepth=8, colorType=3 indexed, compression=0, filter=0, interlace=0)
  const ihdrData = new Uint8Array(13);
  const ihdrView = new DataView(ihdrData.buffer);
  ihdrView.setUint32(0, width, false);
  ihdrView.setUint32(4, height, false);
  ihdrData[8] = 8; // bit depth
  ihdrData[9] = 3; // indexed color
  ihdrData[10] = 0;
  ihdrData[11] = 0;
  ihdrData[12] = 0;
  const ihdr = makePngChunk("IHDR", ihdrData);

  // PLTE
  const plteData = new Uint8Array(palette.length * 3);
  for (let i = 0; i < palette.length; i++) {
    plteData[i * 3] = palette[i][0];
    plteData[i * 3 + 1] = palette[i][1];
    plteData[i * 3 + 2] = palette[i][2];
  }
  const plte = makePngChunk("PLTE", plteData);

  // IDAT
  const idat = makePngChunk("IDAT", compressed);

  // IEND
  const iend = makePngChunk("IEND", new Uint8Array(0));

  const out = new Uint8Array(sig.length + ihdr.length + plte.length + idat.length + iend.length);
  let off = 0;
  for (const part of [sig, ihdr, plte, idat, iend]) {
    out.set(part, off);
    off += part.length;
  }

  return { bytes: out, colors: palette.length };
}
