import {
  BAND_W,
  BAND_H,
  MAX_CHUNK_BYTES,
  HEADING_REFRESH_DEG,
  HEADING_DEBOUNCE_MS,
  crc32,
  formatCrcHex,
  bytesToBase64,
  base64ToBytes,
  makeEnvelope,
  computeAnchor,
  projectToBand,
  isOutsideSafeBox,
  shortestAngleDelta,
  metersPerPixelAtLat,
  normalizeDeg,
  encodeQuantizedPng,
} from "./protocol.js";

import {
  CruiseSimulator,
  SF_CRUISE_LOOP,
  renderOfflineVectorMap,
} from "./offline-map.js";

// ---- Constants ----
const OPENFREEMAP_STYLES = {
  dark: "https://tiles.openfreemap.org/styles/fiord",
  light: "https://tiles.openfreemap.org/styles/liberty",
};

const BANDWIDTH_PROFILES = [
  { label: "6 KB/s (Weak BLE)", bps: 6 * 1024 },
  { label: "15 KB/s (BLE GATT)", bps: 15 * 1024 },
  { label: "32 KB/s (Fast BLE)", bps: 32 * 1024 },
  { label: "80 KB/s (SPP)", bps: 80 * 1024 },
  { label: "Instant (Local WS)", bps: Infinity },
];

const TURN_ICONS = {
  left: "↰",
  right: "↱",
  straight: "↑",
  uturn: "↶",
  arrive: "⚑",
};

function cardinalFromDeg(deg) {
  const dirs = ["N", "NE", "E", "SE", "S", "SW", "W", "NW"];
  return dirs[Math.round(normalizeDeg(deg) / 45) % 8];
}

function nowTimeStr() {
  const d = new Date();
  const ms = String(d.getMilliseconds()).padStart(3, "0");
  return `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}:${String(d.getSeconds()).padStart(2, "0")}.${ms}`;
}

function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms));
}

// ---- DOM References ----
const dom = {
  wsDot: document.getElementById("ws-dot"),
  wsStatusText: document.getElementById("ws-status-text"),
  headerSource: document.getElementById("header-source"),
  adbCopyBtn: document.getElementById("adb-copy-btn"),
  adbCopyHint: document.getElementById("adb-copy-hint"),

  // Phone Cockpit
  cockpitModeChip: document.getElementById("cockpit-mode-chip"),
  mapEngineChip: document.getElementById("map-engine-chip"),
  btnToggleOffline: document.getElementById("btn-toggle-offline"),
  androidBanner: document.getElementById("android-banner"),
  btnResumePhoneSim: document.getElementById("btn-resume-phonesim"),
  phoneMapLibreEl: document.getElementById("phone-maplibre"),
  phoneFallbackCanvas: document.getElementById("phone-fallback-canvas"),
  hudRoad: document.getElementById("hud-road"),
  hudSpeed: document.getElementById("hud-speed"),
  hudHeading: document.getElementById("hud-heading"),
  hudCardinal: document.getElementById("hud-cardinal"),
  hudCoords: document.getElementById("hud-coords"),
  btnAlwaysOn: document.getElementById("btn-always-on"),
  alwaysOnState: document.getElementById("always-on-state"),
  btnCruiseToggle: document.getElementById("btn-cruise-toggle"),
  cruiseSpeedSlider: document.getElementById("cruise-speed-slider"),
  cruiseSpeedLabel: document.getElementById("cruise-speed-label"),
  btnRouteOff: document.getElementById("btn-route-off"),
  btnRouteOn: document.getElementById("btn-route-on"),
  btnHdgUp: document.getElementById("btn-hdg-up"),
  btnNorthUp: document.getElementById("btn-north-up"),
  btnZoomOut: document.getElementById("btn-zoom-out"),
  btnZoomIn: document.getElementById("btn-zoom-in"),
  phoneZoomLabel: document.getElementById("phone-zoom-label"),
  btnStyleDark: document.getElementById("btn-style-dark"),
  btnStyleLight: document.getElementById("btn-style-light"),
  btnForceSync: document.getElementById("btn-force-sync"),

  // Snapshot stage
  snapshotMapLibreEl: document.getElementById("snapshot-maplibre"),
  snapshotCanvas: document.getElementById("snapshot-canvas"),

  // Band 11 Hardware Simulator
  btnPillGuides: document.getElementById("btn-pill-guides"),
  bandGuides: document.getElementById("band-guides"),
  bandMapA: document.getElementById("band-map-a"),
  bandMapB: document.getElementById("band-map-b"),
  bandStandby: document.getElementById("band-standby"),
  bandStandbyTitle: document.getElementById("band-standby-title"),
  bandStandbySub: document.getElementById("band-standby-sub"),
  bandRider: document.getElementById("band-rider"),
  bandRiderArrow: document.getElementById("band-rider-arrow"),
  bandTurnCard: document.getElementById("band-turn-card"),
  bandTurnIcon: document.getElementById("band-turn-icon"),
  bandTurnDist: document.getElementById("band-turn-dist"),
  bandTurnStreet: document.getElementById("band-turn-street"),
  bandModeBadge: document.getElementById("band-mode-badge"),
  bandConnDot: document.getElementById("band-conn-dot"),
  bandSpeed: document.getElementById("band-speed"),
  bandRoad: document.getElementById("band-road"),
  bandAodBadge: document.getElementById("band-aod-badge"),
  bandXferBar: document.getElementById("band-xfer-bar"),
  bandXferFill: document.getElementById("band-xfer-fill"),
  bandBtnHu: document.getElementById("band-btn-hu"),
  bandBtnAod: document.getElementById("band-btn-aod"),
  bandBufIndicator: document.getElementById("band-buf-indicator"),

  // Inspector
  inspFidChip: document.getElementById("insp-fid-chip"),
  inspLink: document.getElementById("insp-link"),
  inspRtt: document.getElementById("insp-rtt"),
  inspSize: document.getElementById("insp-size"),
  inspChunks: document.getElementById("insp-chunks"),
  inspCrc: document.getElementById("insp-crc"),
  inspCrcStatus: document.getElementById("insp-crc-status"),
  inspReason: document.getElementById("insp-reason"),
  inspXferTime: document.getElementById("insp-xfer-time"),
  inspPxPy: document.getElementById("insp-pxpy"),
  inspSafeStatus: document.getElementById("insp-safe-status"),
  inspAcked: document.getElementById("insp-acked"),
  inspRetries: document.getElementById("insp-retries"),
  bwSlider: document.getElementById("bw-slider"),
  bwLabel: document.getElementById("bw-label"),
  btnDropChunk: document.getElementById("btn-drop-chunk"),
  chkHidePos: document.getElementById("chk-hide-pos"),
  btnSendPing: document.getElementById("btn-send-ping"),
  btnClearLog: document.getElementById("btn-clear-log"),
  logCount: document.getElementById("log-count"),
  packetLog: document.getElementById("packet-log"),
};

// ---- Shared Studio State ----
const cruise = new CruiseSimulator();

const state = {
  alwaysOn: true,
  routeActive: false,
  headingUp: true,
  zoom: 16,
  darkStyle: true,
  forceOfflineVector: false,
  mapLibreAvailable: false,
  mapLibreLoaded: false,
  snapshotMapReady: false,

  // Link & Source tracking
  externalAndroidActive: false,
  externalAndroidLastTs: 0,
  localSentFingerprints: new Set(),

  // Bandwidth & fault injection
  bwProfileIdx: 3, // 80 KB/s SPP default
  dropNextChunkArmed: false,
  hidePosInLog: false,
  totalLoggedPackets: 0,

  // Phone streaming state
  phoneSeq: 1,
  nextFid: 1,
  inFlightFrame: null, // { fid, chunksB64, crc, bytes, anchor, reason, startedAt, rawChunksCount }
  lastAckedAnchor: null,
  lastHeadingRefreshAt: 0,
  snapshotBusy: false,
  pendingRefreshReason: null,
  pendingPingTs: new Map(),

  // Band 11 simulator state
  bandSeq: 1,
  bandKeepOn: true,
  bandActiveBuf: "a",
  bandBlobUrls: { a: null, b: null },
  bandAnchor: null,
  bandRxFrame: null, // { fid, bytes, chunksTotal, chunks: Array, anchor, startedAt }
  bandLastPos: null,
  bandAckedCount: 0,
  bandRetryCount: 0,
};

// ---- WebSocket URL ----
function wsUrl(role) {
  const proto = location.protocol === "https:" ? "wss:" : "ws:";
  return `${proto}//${location.host}/ws?role=${encodeURIComponent(role)}`;
}

// ---- Packet Logger ----
function summarizePacket(env) {
  const p = env.p || {};
  switch (env.t) {
    case "HELLO":
      return `role=${p.role} app=${p.app} maxChunk=${p.maxChunk}`;
    case "HELLO_ACK":
      return `${p.model} ${p.w}×${p.h} z=${p.zoom} hu=${p.hu} aod=${p.keepOn}`;
    case "MAP_BEGIN":
      return `fid=${p.fid} ${p.bytes}B (${p.chunks} chunks) z=${p.anchor?.zoom} brg=${p.anchor?.bearing}°`;
    case "MAP_CHUNK":
      return `fid=${p.fid} chunk ${p.i + 1}/${p.n} (${p.d ? p.d.length : 0} b64 chars)`;
    case "MAP_END":
      return `fid=${p.fid} crc=${formatCrcHex(p.crc)}`;
    case "MAP_ACK":
      return p.ok
        ? `fid=${p.fid} OK ✓`
        : `fid=${p.fid} RETRY missing=[${(p.missing || []).join(",")}]${p.err ? " " + p.err : ""}`;
    case "POS":
      return `${p.spd}km/h ${Math.round(p.hdg)}° ${p.road || ""} [${p.mode}]`;
    case "CMD":
      return `cmd=${p.cmd}`;
    case "PING":
    case "PONG":
      return `nonce=${p.nonce}`;
    default:
      return JSON.stringify(p).slice(0, 64);
  }
}

function logPacket(dir, env, rawByteLen = 0, customNote = null) {
  state.totalLoggedPackets++;
  dom.logCount.textContent = `${state.totalLoggedPackets} pkts`;

  if (state.hidePosInLog && env.t === "POS") return;

  const row = document.createElement("div");
  row.className = "pkt-row";

  const dirClass = dir === "DROP" ? "drop" : dir === "B→P" ? "b2p" : "p2b";
  const summary = customNote || summarizePacket(env);

  // Truncate huge base64 chunk in expandable JSON viewer for readability
  const prettyEnv =
    env.t === "MAP_CHUNK" && env.p?.d && env.p.d.length > 80
      ? { ...env, p: { ...env.p, d: `${env.p.d.slice(0, 48)}… [${env.p.d.length} chars]` } }
      : env;

  row.innerHTML = `
    <div class="pkt-row-main">
      <span class="pkt-time">${nowTimeStr()}</span>
      <span class="pkt-dir ${dirClass}">${dir}</span>
      <span class="pkt-type">${env.t}</span>
      <span class="pkt-summary">${escapeHtml(summary)}</span>
      <span class="pkt-size">${rawByteLen ? rawByteLen + "B" : ""}</span>
    </div>
    <pre class="pkt-json">${escapeHtml(JSON.stringify(prettyEnv, null, 2))}</pre>
  `;

  row.addEventListener("click", () => row.classList.toggle("expanded"));

  const shouldStickBottom =
    dom.packetLog.scrollHeight - dom.packetLog.scrollTop - dom.packetLog.clientHeight < 48;
  dom.packetLog.appendChild(row);

  while (dom.packetLog.children.length > 180) {
    dom.packetLog.removeChild(dom.packetLog.firstChild);
  }
  if (shouldStickBottom) {
    dom.packetLog.scrollTop = dom.packetLog.scrollHeight;
  }
}

function escapeHtml(s) {
  return String(s)
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;");
}

// ---- Dual Real WebSocket Connections (Phone Sim <-> Server <-> Band 11 Sim) ----
let phoneWs = null;
let bandWs = null;

function updateWsIndicator() {
  const pOpen = phoneWs && phoneWs.readyState === WebSocket.OPEN;
  const bOpen = bandWs && bandWs.readyState === WebSocket.OPEN;
  if (pOpen && bOpen) {
    dom.wsDot.className = "dot dot-emerald";
    dom.wsStatusText.textContent = "WS Live · /ws";
  } else {
    dom.wsDot.className = "dot dot-warn";
    dom.wsStatusText.textContent = "Reconnecting /ws…";
  }
}

function sendFromPhone(type, payload) {
  if (!phoneWs || phoneWs.readyState !== WebSocket.OPEN) return null;
  const env = makeEnvelope(type, state.phoneSeq++, payload);
  const json = JSON.stringify(env);

  // Track fingerprint so Band can distinguish local Phone Sim vs External Android
  const fp = `${env.t}:${env.seq}:${env.ts}`;
  state.localSentFingerprints.add(fp);
  if (state.localSentFingerprints.size > 400) {
    const first = state.localSentFingerprints.values().next().value;
    state.localSentFingerprints.delete(first);
  }

  phoneWs.send(json);
  logPacket("P→B", env, json.length);
  return env;
}

function sendFromBand(type, payload) {
  if (!bandWs || bandWs.readyState !== WebSocket.OPEN) return null;
  const env = makeEnvelope(type, state.bandSeq++, payload);
  const json = JSON.stringify(env);
  bandWs.send(json);
  logPacket("B→P", env, json.length);
  return env;
}

function connectSockets() {
  // 1) Phone Cockpit Socket
  phoneWs = new WebSocket(wsUrl("phone-sim"));
  phoneWs.onopen = () => {
    updateWsIndicator();
    if (!state.externalAndroidActive) {
      sendFromPhone("HELLO", {
        role: "phone",
        app: "rideband",
        ver: "1.0.0",
        maxChunk: MAX_CHUNK_BYTES,
        modes: ["free", "route"],
      });
    }
  };
  phoneWs.onmessage = (ev) => {
    try {
      const env = JSON.parse(ev.data);
      handlePhoneIncoming(env);
    } catch {
      // ignore malformed frames
    }
  };
  phoneWs.onclose = () => {
    updateWsIndicator();
    setTimeout(connectSockets, 1500);
  };

  // 2) Band 11 Hardware Simulator Socket
  bandWs = new WebSocket(wsUrl("band-sim"));
  bandWs.onopen = () => {
    updateWsIndicator();
  };
  bandWs.onmessage = (ev) => {
    try {
      const env = JSON.parse(ev.data);
      handleBandIncoming(env, ev.data.length);
    } catch {
      // ignore malformed frames
    }
  };
  bandWs.onclose = () => {
    updateWsIndicator();
  };
}

// ---- External Android Detection ----
function setExternalAndroidMode(active) {
  if (state.externalAndroidActive === active) return;
  state.externalAndroidActive = active;
  dom.androidBanner.classList.toggle("hidden", !active);
  dom.headerSource.textContent = active ? "External Android" : "Phone Sim";
  dom.inspLink.textContent = active ? "External Android" : "Phone Sim";
  dom.inspLink.className = active ? "insp-val voltage" : "insp-val cyan";
}

// ---- PHONE-SIDE MESSAGE HANDLER (receives Band -> Phone messages) ----
function handlePhoneIncoming(env) {
  if (!env || env.v !== 1) return;

  if (env.t === "HELLO_ACK") {
    if (!state.externalAndroidActive && state.alwaysOn && !state.lastAckedAnchor) {
      requestSnapshot("startup");
    }
    return;
  }

  if (env.t === "PONG") {
    const sentAt = state.pendingPingTs.get(env.p?.nonce);
    if (sentAt) {
      const rtt = Math.max(1, Math.round(performance.now() - sentAt));
      dom.inspRtt.textContent = `RTT: ${rtt} ms`;
      state.pendingPingTs.delete(env.p.nonce);
    }
    return;
  }

  if (env.t === "MAP_ACK") {
    const p = env.p || {};
    const cur = state.inFlightFrame;
    if (!cur || cur.fid !== p.fid) return;

    if (p.ok) {
      state.lastAckedAnchor = cur.anchor;
      state.inFlightFrame = null;
      if (state.pendingRefreshReason) {
        const nextReason = state.pendingRefreshReason;
        state.pendingRefreshReason = null;
        requestSnapshot(nextReason);
      }
    } else if (Array.isArray(p.missing) && p.missing.length > 0) {
      // Selective chunk retransmission!
      retransmitMissingChunks(cur, p.missing);
    } else if (p.err === "crc_mismatch") {
      // Full retransmit on CRC mismatch
      const all = Array.from({ length: cur.chunksB64.length }, (_, i) => i);
      retransmitMissingChunks(cur, all);
    }
    return;
  }

  if (env.t === "CMD") {
    if (state.externalAndroidActive) return; // Let physical Android handle CMD
    const cmd = env.p?.cmd;
    switch (cmd) {
      case "zoom_in":
        setZoom(Math.min(18, state.zoom + 1), "zoom_change");
        break;
      case "zoom_out":
        setZoom(Math.max(13, state.zoom - 1), "zoom_change");
        break;
      case "toggle_heading":
        setHeadingUp(!state.headingUp, "orientation_change");
        break;
      case "toggle_keep_on":
        setAlwaysOn(!state.alwaysOn);
        break;
      case "refresh_map":
        if (!state.alwaysOn) setAlwaysOn(true);
        requestSnapshot("manual");
        break;
    }
  }
}

// ---- BAND 11 SIMULATOR MESSAGE HANDLER (exact RideBand v1 Band logic) ----
function handleBandIncoming(env, rawBytesLen) {
  if (!env || env.v !== 1) return;

  // Detect whether this Phone->Band packet originated from an External Android device
  const phoneToBandTypes = new Set(["HELLO", "MAP_BEGIN", "MAP_CHUNK", "MAP_END", "POS", "PING"]);
  if (phoneToBandTypes.has(env.t)) {
    const fp = `${env.t}:${env.seq}:${env.ts}`;
    if (!state.localSentFingerprints.has(fp)) {
      state.externalAndroidLastTs = Date.now();
      setExternalAndroidMode(true);
      logPacket("P→B", env, rawBytesLen);
    }
  }

  switch (env.t) {
    case "HELLO": {
      sendFromBand("HELLO_ACK", {
        ok: true,
        model: "xiaomi_band_11",
        w: BAND_W,
        h: BAND_H,
        keepOn: state.bandKeepOn,
        zoom: state.zoom,
        hu: state.headingUp,
      });
      break;
    }

    case "PING": {
      sendFromBand("PONG", { nonce: env.p?.nonce ?? 0 });
      break;
    }

    case "MAP_BEGIN": {
      const p = env.p || {};
      state.bandRxFrame = {
        fid: p.fid,
        fmt: p.fmt || "png",
        bytes: p.bytes || 0,
        chunksTotal: p.chunks || 0,
        w: p.w || BAND_W,
        h: p.h || BAND_H,
        anchor: p.anchor,
        chunks: new Array(p.chunks || 0).fill(null),
        receivedCount: 0,
        startedAt: performance.now(),
      };
      dom.inspFidChip.textContent = `FID #${p.fid}`;
      dom.bandXferBar.classList.add("visible");
      dom.bandXferFill.style.width = "6%";
      if (p.anchor) {
        dom.bandBtnHu.textContent = p.anchor.hu ? "HDG" : "N-UP";
        dom.bandBtnHu.classList.toggle("active", !!p.anchor.hu);
      }
      break;
    }

    case "MAP_CHUNK": {
      const p = env.p || {};
      const rx = state.bandRxFrame;
      if (!rx || rx.fid !== p.fid) return;
      if (typeof p.i === "number" && p.i >= 0 && p.i < rx.chunksTotal) {
        if (rx.chunks[p.i] === null) {
          rx.receivedCount++;
        }
        rx.chunks[p.i] = p.d;
        const pct = Math.min(100, Math.round((rx.receivedCount / Math.max(1, rx.chunksTotal)) * 100));
        dom.bandXferFill.style.width = `${pct}%`;
      }
      break;
    }

    case "MAP_END": {
      const p = env.p || {};
      const rx = state.bandRxFrame;
      if (!rx || rx.fid !== p.fid) return;

      const missing = [];
      for (let i = 0; i < rx.chunksTotal; i++) {
        if (rx.chunks[i] === null) missing.push(i);
      }

      if (missing.length > 0) {
        state.bandRetryCount++;
        dom.inspRetries.textContent = `Retries: ${state.bandRetryCount}`;
        dom.inspCrcStatus.textContent = `Missing [${missing.join(",")}] → Retry`;
        dom.inspCrcStatus.className = "insp-sub amber";
        sendFromBand("MAP_ACK", { fid: rx.fid, ok: false, missing });
        return;
      }

      // Reassemble raw PNG bytes from Base64 chunks
      const decodedParts = rx.chunks.map((b64) => base64ToBytes(b64));
      const totalLen = decodedParts.reduce((s, a) => s + a.length, 0);
      const rawPng = new Uint8Array(totalLen);
      let off = 0;
      for (const part of decodedParts) {
        rawPng.set(part, off);
        off += part.length;
      }

      // Verify IEEE 802.3 CRC32
      const computedCrc = crc32(rawPng);
      const expectedCrc = (p.crc >>> 0);
      dom.inspCrc.textContent = formatCrcHex(computedCrc);

      if (computedCrc !== expectedCrc) {
        state.bandRetryCount++;
        dom.inspRetries.textContent = `Retries: ${state.bandRetryCount}`;
        dom.inspCrcStatus.textContent = `CRC MISMATCH (exp ${formatCrcHex(expectedCrc)})`;
        dom.inspCrcStatus.className = "insp-sub rose";
        sendFromBand("MAP_ACK", {
          fid: rx.fid,
          ok: false,
          missing: [],
          err: "crc_mismatch",
        });
        return;
      }

      // Valid PNG frame! Double-buffer swap just like Vela QuickApp map_a.png / map_b.png
      const xferMs = Math.max(1, Math.round(performance.now() - rx.startedAt));
      applyBandMapFrame(rawPng, rx.anchor, rx.chunksTotal, xferMs);
      state.bandAckedCount++;
      dom.inspAcked.textContent = String(state.bandAckedCount);
      dom.inspCrcStatus.textContent = "IEEE CRC32 VERIFIED ✓";
      dom.inspCrcStatus.className = "insp-sub emerald";
      dom.inspSize.textContent = `${(rawPng.length / 1024).toFixed(2)} KB`;
      dom.inspChunks.textContent = `${rx.chunksTotal} × ${MAX_CHUNK_BYTES.toLocaleString()} B chunks`;
      dom.inspXferTime.textContent = `Transfer: ${xferMs} ms`;
      dom.bandXferFill.style.width = "100%";
      setTimeout(() => dom.bandXferBar.classList.remove("visible"), 260);

      sendFromBand("MAP_ACK", { fid: rx.fid, ok: true, missing: [] });
      state.bandRxFrame = null;
      break;
    }

    case "POS": {
      const p = env.p || {};
      state.bandLastPos = p;
      updateBandHudFromPos(p);
      break;
    }
  }
}

function applyBandMapFrame(pngBytes, anchor, chunksCount, xferMs) {
  const blob = new Blob([pngBytes], { type: "image/png" });
  const nextUrl = URL.createObjectURL(blob);

  const nextBuf = state.bandActiveBuf === "a" ? "b" : "a";
  const nextImg = nextBuf === "a" ? dom.bandMapA : dom.bandMapB;
  const prevImg = nextBuf === "a" ? dom.bandMapB : dom.bandMapA;

  nextImg.onload = () => {
    nextImg.classList.add("active");
    prevImg.classList.remove("active");
    dom.bandStandby.classList.add("hidden");

    // Revoke previous slot's old object URL cleanly
    if (state.bandBlobUrls[nextBuf]) {
      URL.revokeObjectURL(state.bandBlobUrls[nextBuf]);
    }
    state.bandBlobUrls[nextBuf] = nextUrl;
    state.bandActiveBuf = nextBuf;
    dom.bandBufIndicator.textContent = `Buffer: map_${nextBuf}.png`;

    state.bandAnchor = anchor;
    if (state.bandLastPos) {
      updateBandRiderProjection(state.bandLastPos);
    } else if (anchor) {
      setBandRiderTransform(anchor.rx ?? 106, anchor.ry ?? 340, 0);
    }
  };
  nextImg.src = nextUrl;
}

function updateBandHudFromPos(pos) {
  dom.bandSpeed.textContent = String(Math.round(pos.spd ?? 0));
  dom.bandRoad.textContent = pos.road || "Free Ride";

  if (pos.mode === "route" && pos.turn) {
    dom.bandTurnCard.classList.remove("hidden");
    if (dom.bandModeBadge) dom.bandModeBadge.classList.add("hidden");
    dom.bandTurnIcon.textContent = TURN_ICONS[pos.turn.icon] || "↑";
    dom.bandTurnDist.textContent = `${pos.turn.dist}m`;
    dom.bandTurnStreet.textContent = pos.turn.text || pos.road || "";
  } else {
    dom.bandTurnCard.classList.add("hidden");
    if (dom.bandModeBadge) {
      dom.bandModeBadge.classList.remove("hidden");
      dom.bandModeBadge.textContent = pos.mode === "route" ? "ROUTE" : "FREE RIDE";
    }
  }

  updateBandRiderProjection(pos);
}

function updateBandRiderProjection(pos) {
  if (!state.bandAnchor) return;
  const { px, py, arrowDeg } = projectToBand(
    state.bandAnchor,
    pos.lat,
    pos.lon,
    pos.hdg,
    BAND_W,
    BAND_H
  );

  // Clamp visual marker gently inside pill screen bounds so it never disappears off-edge
  const clampedX = Math.max(16, Math.min(BAND_W - 16, px));
  const clampedY = Math.max(40, Math.min(BAND_H - 40, py));
  setBandRiderTransform(clampedX, clampedY, arrowDeg);

  const outside = isOutsideSafeBox(px, py);
  dom.inspPxPy.textContent = `(${Math.round(px)}, ${Math.round(py)})`;
  dom.inspSafeStatus.textContent = outside
    ? "Outside Safe Box → Refresh"
    : "Inside Safe Box";
  dom.inspSafeStatus.className = outside ? "insp-sub amber" : "insp-sub emerald";
}

function setBandRiderTransform(px, py, arrowDeg) {
  dom.bandRider.style.transform = `translate(${px.toFixed(1)}px, ${py.toFixed(1)}px)`;
  dom.bandRiderArrow.style.transform = `rotate(${arrowDeg.toFixed(1)}deg)`;
}

// ---- MAPLIBRE GL JS + OFFLINE VECTOR MAP ENGINES ----
let phoneMap = null;
let phoneRiderMarker = null;
let phoneRiderArrowEl = null;
let snapshotMap = null;
let mapLibreFallbackTimer = null;

function createPhoneRiderMarkerEl() {
  const el = document.createElement("div");
  el.className = "phone-rider-marker";
  el.innerHTML = `
    <div class="halo"></div>
    <svg class="phone-arrow" viewBox="0 0 28 28" width="28" height="28">
      <path d="M14 2.5L24 21.5L14 17L4 21.5L14 2.5Z" fill="#FFEA19" stroke="#0B0B14" stroke-width="2.2" stroke-linejoin="round"/>
      <path d="M14 19.2L20.2 23.2L18.6 25.4L14 22.3L9.4 25.4L7.8 23.2L14 19.2Z" fill="#1FE0FA" stroke="#0B0B14" stroke-width="1.2" stroke-linejoin="round"/>
    </svg>
  `;
  phoneRiderArrowEl = el.querySelector(".phone-arrow");
  return el;
}

function addRouteLayerToMap(map) {
  if (!map || !map.isStyleLoaded()) return;
  const geo = cruise.getRouteGeoJson();
  if (!map.getSource("rideband-route")) {
    map.addSource("rideband-route", { type: "geojson", data: geo });
    map.addLayer({
      id: "rideband-route-glow",
      type: "line",
      source: "rideband-route",
      layout: {
        "line-cap": "round",
        "line-join": "round",
        visibility: state.routeActive ? "visible" : "none",
      },
      paint: {
        "line-color": "#1FE0FA",
        "line-width": 12,
        "line-opacity": 0.3,
      },
    });
    map.addLayer({
      id: "rideband-route-line",
      type: "line",
      source: "rideband-route",
      layout: {
        "line-cap": "round",
        "line-join": "round",
        visibility: state.routeActive ? "visible" : "none",
      },
      paint: {
        "line-color": "#1FE0FA",
        "line-width": 4.5,
        "line-opacity": 0.96,
      },
    });
  } else {
    const vis = state.routeActive ? "visible" : "none";
    if (map.getLayer("rideband-route-glow")) {
      map.setLayoutProperty("rideband-route-glow", "visibility", vis);
    }
    if (map.getLayer("rideband-route-line")) {
      map.setLayoutProperty("rideband-route-line", "visibility", vis);
    }
  }
}

function activateOfflineVectorFallback(reasonLabel = "Offline Vector Map") {
  state.forceOfflineVector = true;
  dom.phoneMapLibreEl.classList.add("hidden");
  dom.phoneFallbackCanvas.classList.remove("hidden");
  dom.mapEngineChip.textContent = reasonLabel;
  dom.mapEngineChip.className = "chip chip-cyan";
  dom.btnToggleOffline.classList.add("active");
  dom.btnToggleOffline.textContent = "Tile Mode";
  renderPhoneFallbackCanvas();
}

function activateMapLibreMode() {
  if (!state.mapLibreAvailable || !phoneMap) {
    activateOfflineVectorFallback("Offline Vector (No WebGL)");
    return;
  }
  state.forceOfflineVector = false;
  dom.phoneFallbackCanvas.classList.add("hidden");
  dom.phoneMapLibreEl.classList.remove("hidden");
  dom.mapEngineChip.textContent = state.darkStyle
    ? "MapLibre · OpenFreeMap Fiord"
    : "MapLibre · OpenFreeMap Liberty";
  dom.mapEngineChip.className = "chip chip-emerald";
  dom.btnToggleOffline.classList.remove("active");
  dom.btnToggleOffline.textContent = "Vector Mode";
  phoneMap.resize();
}

function initMaps() {
  const initialStyle = state.darkStyle ? OPENFREEMAP_STYLES.dark : OPENFREEMAP_STYLES.light;
  const rider = cruise.getState();

  // Always prep fallback canvas immediately so the cockpit is never blank
  resizePhoneFallbackCanvas();
  renderPhoneFallbackCanvas();

  if (typeof window.maplibregl === "undefined") {
    activateOfflineVectorFallback("Offline Vector Map");
    return;
  }

  // Timeout guard if OpenFreeMap is blocked/offline
  mapLibreFallbackTimer = setTimeout(() => {
    if (!state.mapLibreLoaded) {
      activateOfflineVectorFallback("Offline Vector (Tiles Offline)");
    }
  }, 5500);

  try {
    phoneMap = new window.maplibregl.Map({
      container: dom.phoneMapLibreEl,
      style: initialStyle,
      center: [rider.lon, rider.lat],
      zoom: state.zoom,
      bearing: state.headingUp ? rider.hdg : 0,
      pitch: 0,
      preserveDrawingBuffer: true,
      attributionControl: { compact: true },
    });

    phoneRiderMarker = new window.maplibregl.Marker({
      element: createPhoneRiderMarkerEl(),
      anchor: "center",
    })
      .setLngLat([rider.lon, rider.lat])
      .addTo(phoneMap);

    phoneMap.on("load", () => {
      clearTimeout(mapLibreFallbackTimer);
      state.mapLibreAvailable = true;
      state.mapLibreLoaded = true;
      addRouteLayerToMap(phoneMap);
      if (!state.forceOfflineVector) {
        activateMapLibreMode();
      }
    });

    phoneMap.on("style.load", () => {
      addRouteLayerToMap(phoneMap);
    });

    phoneMap.on("error", () => {
      if (!state.mapLibreLoaded) {
        clearTimeout(mapLibreFallbackTimer);
        activateOfflineVectorFallback("Offline Vector (Fallback)");
      }
    });

    // Click anywhere on MapLibre map to teleport & ride!
    phoneMap.on("click", (ev) => {
      if (state.externalAndroidActive) return;
      cruise.teleport(ev.lngLat.lat, ev.lngLat.lng);
      syncPhoneVisuals();
      if (state.alwaysOn) {
        requestSnapshot("teleport");
      }
    });

    // Dedicated offscreen 212x520 MapLibre snapshotter (pixelRatio: 1, crisp upright labels!)
    snapshotMap = new window.maplibregl.Map({
      container: dom.snapshotMapLibreEl,
      style: initialStyle,
      center: [rider.lon, rider.lat],
      zoom: state.zoom,
      bearing: state.headingUp ? rider.hdg : 0,
      pitch: 0,
      pixelRatio: 1,
      interactive: false,
      fadeDuration: 0,
      preserveDrawingBuffer: true,
      attributionControl: false,
    });

    snapshotMap.on("load", () => {
      state.snapshotMapReady = true;
      addRouteLayerToMap(snapshotMap);
      if (!state.externalAndroidActive && state.alwaysOn && !state.forceOfflineVector) {
        requestSnapshot("startup");
      }
    });

    snapshotMap.on("style.load", () => {
      addRouteLayerToMap(snapshotMap);
    });
  } catch {
    clearTimeout(mapLibreFallbackTimer);
    activateOfflineVectorFallback("Offline Vector (Canvas)");
  }
}

function resizePhoneFallbackCanvas() {
  const rect = dom.phoneFallbackCanvas.parentElement.getBoundingClientRect();
  const dpr = Math.min(window.devicePixelRatio || 1, 2);
  const w = Math.max(320, Math.round(rect.width));
  const h = Math.max(260, Math.round(rect.height));
  if (dom.phoneFallbackCanvas.width !== w * dpr || dom.phoneFallbackCanvas.height !== h * dpr) {
    dom.phoneFallbackCanvas.width = w * dpr;
    dom.phoneFallbackCanvas.height = h * dpr;
  }
}

function renderPhoneFallbackCanvas() {
  if (dom.phoneFallbackCanvas.classList.contains("hidden")) return;
  resizePhoneFallbackCanvas();
  const dpr = Math.min(window.devicePixelRatio || 1, 2);
  const rider = cruise.getState();
  const bearing = state.headingUp ? rider.hdg : 0;
  const mpp = metersPerPixelAtLat(rider.lat, state.zoom);

  renderOfflineVectorMap(dom.phoneFallbackCanvas, {
    lat0: rider.lat,
    lon0: rider.lon,
    mpp,
    bearing,
    dark: state.darkStyle,
    routeWaypoints: state.routeActive ? SF_CRUISE_LOOP : null,
    showRider: true,
    rider,
    dpr,
  });
}

// Click-to-teleport on Offline Fallback Canvas
dom.phoneFallbackCanvas.addEventListener("click", (ev) => {
  if (state.externalAndroidActive) return;
  const rect = dom.phoneFallbackCanvas.getBoundingClientRect();
  const cx = ev.clientX - rect.left;
  const cy = ev.clientY - rect.top;
  const rider = cruise.getState();
  const bearing = state.headingUp ? rider.hdg : 0;
  const mpp = metersPerPixelAtLat(rider.lat, state.zoom);

  // Invert projection from click pixel back to (lat, lon)
  const xMap = (cx - rect.width / 2) * mpp;
  const yMap = (cy - rect.height / 2) * mpp;
  const theta = (bearing * Math.PI) / 180;
  const cosT = Math.cos(theta);
  const sinT = Math.sin(theta);
  const dxEast = xMap * cosT - yMap * sinT;
  const dyNorth = -(xMap * sinT + yMap * cosT);

  const newLat = rider.lat + dyNorth / 111320.0;
  const newLon = rider.lon + dxEast / (111320.0 * Math.cos((rider.lat * Math.PI) / 180));
  cruise.teleport(newLat, newLon);
  syncPhoneVisuals();
  if (state.alwaysOn) {
    requestSnapshot("teleport");
  }
});

// ---- SNAPSHOT CAPTURE + QUANTIZED PNG + CHUNKED STREAMING ----
async function captureBandSnapshotRgba(anchor) {
  const ctx = dom.snapshotCanvas.getContext("2d", { willReadFrequently: true });

  // Use real MapLibre GL JS offscreen 212x520 WebGL snapshot when online & enabled
  if (!state.forceOfflineVector && state.snapshotMapReady && snapshotMap && snapshotMap.isStyleLoaded()) {
    try {
      addRouteLayerToMap(snapshotMap);
      await new Promise((resolve) => {
        let settled = false;
        const done = () => {
          if (!settled) {
            settled = true;
            resolve();
          }
        };
        snapshotMap.once("idle", done);
        snapshotMap.jumpTo({
          center: [anchor.lon, anchor.lat],
          zoom: anchor.zoom,
          bearing: anchor.bearing,
          pitch: 0,
        });
        snapshotMap.triggerRepaint();
        // Safety cap so snapshot never stalls on slow tile fetches
        setTimeout(done, 420);
      });

      const glCanvas = snapshotMap.getCanvas();
      ctx.clearRect(0, 0, BAND_W, BAND_H);
      ctx.drawImage(glCanvas, 0, 0, BAND_W, BAND_H);
      const imgData = ctx.getImageData(0, 0, BAND_W, BAND_H);

      // Verify WebGL canvas actually rendered non-blank pixels
      let nonZero = 0;
      for (let i = 0; i < imgData.data.length; i += 64) {
        if (imgData.data[i] + imgData.data[i + 1] + imgData.data[i + 2] > 12) {
          nonZero++;
          if (nonZero > 10) break;
        }
      }
      if (nonZero > 10) {
        return imgData.data;
      }
    } catch {
      // Fall through seamlessly to offline vector renderer
    }
  }

  // Crisp Offline Vector Map 212x520 Snapshot (geo-identical projection!)
  renderOfflineVectorMap(dom.snapshotCanvas, {
    lat0: anchor.lat,
    lon0: anchor.lon,
    mpp: anchor.mpp,
    bearing: anchor.bearing,
    dark: state.darkStyle,
    routeWaypoints: state.routeActive ? SF_CRUISE_LOOP : null,
    showRider: false, // Band renders local POS rider chevron on top!
    dpr: 1,
  });
  return ctx.getImageData(0, 0, BAND_W, BAND_H).data;
}

function chunkDelayMs(rawChunkLen) {
  const profile = BANDWIDTH_PROFILES[state.bwProfileIdx] || BANDWIDTH_PROFILES[3];
  if (!Number.isFinite(profile.bps)) return 0;
  return Math.max(8, Math.round((rawChunkLen / profile.bps) * 1000));
}

async function requestSnapshot(reason = "manual") {
  if (!state.alwaysOn || state.externalAndroidActive) return;
  if (!phoneWs || phoneWs.readyState !== WebSocket.OPEN) return;

  if (state.snapshotBusy || state.inFlightFrame) {
    state.pendingRefreshReason = reason;
    return;
  }

  state.snapshotBusy = true;
  dom.inspReason.textContent = reason;

  try {
    const rider = cruise.getState();
    const anchor = computeAnchor(rider.lat, rider.lon, rider.hdg, state.zoom, state.headingUp);
    const rgba = await captureBandSnapshotRgba(anchor);
    const { bytes: pngBytes } = await encodeQuantizedPng(rgba, BAND_W, BAND_H, 64);

    const frameCrc = crc32(pngBytes);
    const chunksB64 = [];
    const chunkRawLens = [];
    for (let off = 0; off < pngBytes.length; off += MAX_CHUNK_BYTES) {
      const slice = pngBytes.subarray(off, Math.min(pngBytes.length, off + MAX_CHUNK_BYTES));
      chunksB64.push(bytesToBase64(slice));
      chunkRawLens.push(slice.length);
    }

    const fid = state.nextFid++;
    const frameRecord = {
      fid,
      bytes: pngBytes.length,
      crc: frameCrc,
      chunksB64,
      chunkRawLens,
      anchor,
      reason,
      startedAt: performance.now(),
    };
    state.inFlightFrame = frameRecord;
    if (reason === "heading_delta") {
      state.lastHeadingRefreshAt = Date.now();
    }

    // 1. Send MAP_BEGIN
    sendFromPhone("MAP_BEGIN", {
      fid,
      fmt: "png",
      bytes: pngBytes.length,
      chunks: chunksB64.length,
      w: BAND_W,
      h: BAND_H,
      anchor,
    });

    // Optional simulated packet loss test!
    const dropSet = new Set();
    if (state.dropNextChunkArmed && chunksB64.length >= 2) {
      dropSet.add(1);
      if (chunksB64.length >= 4) dropSet.add(3);
      state.dropNextChunkArmed = false;
      dom.btnDropChunk.classList.remove("armed");
      dom.btnDropChunk.textContent = "Drop Next Chunk (Test Retry)";
    }

    // 2. Stream MAP_CHUNK packets with realistic BLE/SPP pacing
    for (let i = 0; i < chunksB64.length; i++) {
      if (state.inFlightFrame?.fid !== fid || !state.alwaysOn || state.externalAndroidActive) {
        return;
      }
      const delay = chunkDelayMs(chunkRawLens[i]);
      if (delay > 0) await sleep(delay);

      if (dropSet.has(i)) {
        logPacket(
          "DROP",
          { v: 1, t: "MAP_CHUNK", seq: 0, ts: Date.now(), p: { fid, i, n: chunksB64.length } },
          chunkRawLens[i],
          `SIMULATED PACKET LOSS: dropped fid=${fid} chunk ${i + 1}/${chunksB64.length}`
        );
        continue;
      }

      sendFromPhone("MAP_CHUNK", {
        fid,
        i,
        n: chunksB64.length,
        d: chunksB64[i],
      });
    }

    // 3. Send MAP_END with IEEE CRC32
    if (state.inFlightFrame?.fid === fid) {
      sendFromPhone("MAP_END", { fid, crc: frameCrc });
    }
  } finally {
    state.snapshotBusy = false;
  }
}

async function retransmitMissingChunks(frameRecord, missingIndices) {
  for (const idx of missingIndices) {
    if (state.inFlightFrame?.fid !== frameRecord.fid) return;
    if (idx < 0 || idx >= frameRecord.chunksB64.length) continue;
    const delay = chunkDelayMs(frameRecord.chunkRawLens[idx]);
    if (delay > 0) await sleep(delay);
    sendFromPhone("MAP_CHUNK", {
      fid: frameRecord.fid,
      i: idx,
      n: frameRecord.chunksB64.length,
      d: frameRecord.chunksB64[idx],
    });
  }
  if (state.inFlightFrame?.fid === frameRecord.fid) {
    sendFromPhone("MAP_END", { fid: frameRecord.fid, crc: frameRecord.crc });
  }
}

// ---- SIMULATION LOOP (Smooth Visuals + 2 Hz POS Streaming + Refresh Policy) ----
function syncPhoneVisuals() {
  const rider = cruise.getState();
  dom.hudRoad.textContent = rider.road;
  dom.hudSpeed.textContent = rider.spd.toFixed(1);
  dom.hudHeading.textContent = `${String(Math.round(rider.hdg)).padStart(3, "0")}°`;
  dom.hudCardinal.textContent = cardinalFromDeg(rider.hdg);
  dom.hudCoords.textContent = `${rider.lat.toFixed(4)}, ${rider.lon.toFixed(4)}`;

  if (!state.forceOfflineVector && phoneMap && state.mapLibreLoaded) {
    const mapBearing = state.headingUp ? rider.hdg : 0;
    phoneMap.jumpTo({
      center: [rider.lon, rider.lat],
      zoom: state.zoom,
      bearing: mapBearing,
    });
    if (phoneRiderMarker) {
      phoneRiderMarker.setLngLat([rider.lon, rider.lat]);
    }
    if (phoneRiderArrowEl) {
      const relDeg = normalizeDeg(rider.hdg - mapBearing);
      phoneRiderArrowEl.style.transform = `rotate(${relDeg.toFixed(1)}deg)`;
    }
  } else {
    renderPhoneFallbackCanvas();
  }
}

function evaluateRefreshTriggers(rider) {
  if (!state.alwaysOn || state.externalAndroidActive) return;
  if (state.snapshotBusy || state.inFlightFrame) return;

  if (!state.lastAckedAnchor) {
    requestSnapshot("startup");
    return;
  }

  // Rule 2: Rider pixel drifted outside safe box (44..168, 120..410)
  const { px, py } = projectToBand(
    state.lastAckedAnchor,
    rider.lat,
    rider.lon,
    rider.hdg,
    BAND_W,
    BAND_H
  );
  if (isOutsideSafeBox(px, py)) {
    requestSnapshot("edge_drift");
    return;
  }

  // Rule 3: Heading-Up delta > 22 deg (debounced by 2.5s)
  if (state.headingUp && state.lastAckedAnchor.hu) {
    const hdgDelta = Math.abs(shortestAngleDelta(rider.hdg, state.lastAckedAnchor.bearing));
    if (
      hdgDelta > HEADING_REFRESH_DEG &&
      Date.now() - state.lastHeadingRefreshAt > HEADING_DEBOUNCE_MS
    ) {
      requestSnapshot("heading_delta");
    }
  }
}

// Smooth 10 Hz cockpit motion loop
let lastTickAt = performance.now();
setInterval(() => {
  const now = performance.now();
  const dt = Math.min(0.25, (now - lastTickAt) / 1000);
  lastTickAt = now;

  if (!state.externalAndroidActive) {
    cruise.step(dt);
    syncPhoneVisuals();
  }
}, 100);

// RideBand v1 POS stream at 2 Hz (every 500ms)
setInterval(() => {
  if (state.externalAndroidActive || !state.alwaysOn) return;
  if (!phoneWs || phoneWs.readyState !== WebSocket.OPEN) return;

  const rider = cruise.getState();
  const turn = state.routeActive ? cruise.getUpcomingTurn() : null;

  sendFromPhone("POS", {
    lat: Number(rider.lat.toFixed(6)),
    lon: Number(rider.lon.toFixed(6)),
    hdg: Number(rider.hdg.toFixed(1)),
    spd: rider.spd,
    acc: 4.0,
    road: rider.road,
    mode: state.routeActive ? "route" : "free",
    turn,
  });

  evaluateRefreshTriggers(rider);
}, 500);

// ---- UI STATE SETTERS & EVENT BINDINGS ----
function setAlwaysOn(enabled) {
  state.alwaysOn = enabled;
  state.bandKeepOn = enabled;

  dom.btnAlwaysOn.classList.toggle("active", enabled);
  dom.bandBtnAod.classList.toggle("active", enabled);
  dom.bandAodBadge.classList.toggle("off", !enabled);

  if (enabled) {
    dom.alwaysOnState.textContent = state.routeActive
      ? "ON · ROUTE + ALWAYS-ON MAP"
      : "ON · STREAMING FREE-RIDE";
    if (!state.bandAnchor) {
      dom.bandStandbyTitle.textContent = "AWAITING FRAME";
      dom.bandStandbySub.textContent = "Streaming MAXAPACITY v0.2…";
    } else {
      dom.bandStandby.classList.add("hidden");
    }
    requestSnapshot(state.lastAckedAnchor ? "manual" : "startup");
  } else {
    dom.alwaysOnState.textContent = "OFF · STANDBY";
    dom.bandStandby.classList.remove("hidden");
    dom.bandStandbyTitle.textContent = "RIDE MAP PAUSED";
    dom.bandStandbySub.textContent = "Tap ALWAYS-ON or HUD to sync";
  }
}

function setRouteActive(active) {
  state.routeActive = active;
  dom.btnRouteOff.classList.toggle("active", !active);
  dom.btnRouteOn.classList.toggle("active", active);
  dom.cockpitModeChip.textContent = active ? "OPTIONAL ROUTE ACTIVE" : "FREE-RIDE · NO ROUTE";
  dom.cockpitModeChip.className = active ? "chip chip-cyan" : "chip chip-voltage";
  if (state.alwaysOn) {
    dom.alwaysOnState.textContent = active
      ? "ON · ROUTE + ALWAYS-ON MAP"
      : "ON · STREAMING FREE-RIDE";
  }
  addRouteLayerToMap(phoneMap);
  addRouteLayerToMap(snapshotMap);
  renderPhoneFallbackCanvas();
  requestSnapshot("mode_change");
}

function setHeadingUp(hu, reason = "orientation_change") {
  state.headingUp = hu;
  dom.btnHdgUp.classList.toggle("active", hu);
  dom.btnNorthUp.classList.toggle("active", !hu);
  dom.bandBtnHu.textContent = hu ? "HDG" : "N-UP";
  dom.bandBtnHu.classList.toggle("active", hu);
  syncPhoneVisuals();
  requestSnapshot(reason);
}

function setZoom(z, reason = "zoom_change") {
  const clamped = Math.max(13, Math.min(18, z));
  if (clamped === state.zoom && reason !== "manual") return;
  state.zoom = clamped;
  dom.phoneZoomLabel.textContent = `Z${clamped}`;
  syncPhoneVisuals();
  requestSnapshot(reason);
}

function setMapStyle(dark) {
  if (state.darkStyle === dark) return;
  state.darkStyle = dark;
  dom.btnStyleDark.classList.toggle("active", dark);
  dom.btnStyleLight.classList.toggle("active", !dark);

  const styleUrl = dark ? OPENFREEMAP_STYLES.dark : OPENFREEMAP_STYLES.light;
  if (phoneMap && state.mapLibreAvailable) {
    phoneMap.setStyle(styleUrl);
    if (!state.forceOfflineVector) {
      dom.mapEngineChip.textContent = dark
        ? "MapLibre · OpenFreeMap Fiord"
        : "MapLibre · OpenFreeMap Liberty";
    }
  }
  if (snapshotMap && state.snapshotMapReady) {
    snapshotMap.once("style.load", () => {
      addRouteLayerToMap(snapshotMap);
      requestSnapshot("style_change");
    });
    snapshotMap.setStyle(styleUrl);
  } else {
    renderPhoneFallbackCanvas();
    requestSnapshot("style_change");
  }
}

// Cockpit Control Listeners
dom.btnAlwaysOn.addEventListener("click", () => setAlwaysOn(!state.alwaysOn));

dom.btnCruiseToggle.addEventListener("click", () => {
  cruise.playing = !cruise.playing;
  dom.btnCruiseToggle.textContent = cruise.playing ? "Pause Cruise" : "Resume Cruise";
});

dom.cruiseSpeedSlider.addEventListener("input", () => {
  const val = Number(dom.cruiseSpeedSlider.value);
  cruise.baseSpeedKmh = val;
  dom.cruiseSpeedLabel.textContent = `${val} km/h`;
});

dom.btnRouteOff.addEventListener("click", () => setRouteActive(false));
dom.btnRouteOn.addEventListener("click", () => setRouteActive(true));
dom.btnHdgUp.addEventListener("click", () => setHeadingUp(true));
dom.btnNorthUp.addEventListener("click", () => setHeadingUp(false));
dom.btnZoomOut.addEventListener("click", () => setZoom(state.zoom - 1));
dom.btnZoomIn.addEventListener("click", () => setZoom(state.zoom + 1));
dom.btnStyleDark.addEventListener("click", () => setMapStyle(true));
dom.btnStyleLight.addEventListener("click", () => setMapStyle(false));
dom.btnForceSync.addEventListener("click", () => {
  if (!state.alwaysOn) setAlwaysOn(true);
  else requestSnapshot("manual");
});

dom.btnToggleOffline.addEventListener("click", () => {
  if (state.forceOfflineVector) {
    activateMapLibreMode();
  } else {
    activateOfflineVectorFallback("Offline Vector (Manual)");
  }
  requestSnapshot("style_change");
});

dom.btnResumePhoneSim.addEventListener("click", () => {
  setExternalAndroidMode(false);
  requestSnapshot("manual");
});

// Band 11 On-Wrist Touch Controls -> Sends real RideBand v1 CMD packets over WebSocket!
document.querySelectorAll(".band-btn[data-cmd], .band-tap-sync[data-cmd]").forEach((btn) => {
  btn.addEventListener("click", () => {
    const cmd = btn.getAttribute("data-cmd");
    if (!cmd) return;
    sendFromBand("CMD", { cmd });
  });
});

// Band Pill Geometry Guides Toggle
dom.btnPillGuides.addEventListener("click", () => {
  const hidden = dom.bandGuides.classList.toggle("hidden");
  dom.btnPillGuides.textContent = hidden ? "Guides: Off" : "Guides: On";
  dom.btnPillGuides.classList.toggle("active", !hidden);
});

// Inspector Controls
dom.bwSlider.addEventListener("input", () => {
  state.bwProfileIdx = Number(dom.bwSlider.value);
  dom.bwLabel.textContent = BANDWIDTH_PROFILES[state.bwProfileIdx].label;
});

dom.btnDropChunk.addEventListener("click", () => {
  state.dropNextChunkArmed = !state.dropNextChunkArmed;
  dom.btnDropChunk.classList.toggle("armed", state.dropNextChunkArmed);
  dom.btnDropChunk.textContent = state.dropNextChunkArmed
    ? "Armed! Dropping Chunks on Next Frame…"
    : "Drop Next Chunk (Test Retry)";
  if (state.dropNextChunkArmed && state.alwaysOn && !state.externalAndroidActive) {
    // Trigger a fresh frame right away so the user sees live missing-chunk recovery!
    requestSnapshot("loss_test");
  }
});

dom.chkHidePos.addEventListener("change", () => {
  state.hidePosInLog = dom.chkHidePos.checked;
});

dom.btnSendPing.addEventListener("click", () => {
  const nonce = Math.floor(Math.random() * 90000) + 10000;
  state.pendingPingTs.set(nonce, performance.now());
  sendFromPhone("PING", { nonce });
});

dom.btnClearLog.addEventListener("click", () => {
  dom.packetLog.innerHTML = "";
  state.totalLoggedPackets = 0;
  dom.logCount.textContent = "0 pkts";
});

dom.adbCopyBtn.addEventListener("click", async () => {
  try {
    await navigator.clipboard.writeText("adb reverse tcp:8765 tcp:8765");
    dom.adbCopyHint.textContent = "COPIED!";
    setTimeout(() => {
      dom.adbCopyHint.textContent = "COPY";
    }, 1500);
  } catch {
    dom.adbCopyHint.textContent = "USE CLI";
  }
});

window.addEventListener("resize", () => {
  resizePhoneFallbackCanvas();
  renderPhoneFallbackCanvas();
  if (phoneMap) phoneMap.resize();
});

// ---- Boot RideBand Studio ----
dom.bwLabel.textContent = BANDWIDTH_PROFILES[state.bwProfileIdx].label;
initMaps();
connectSockets();
syncPhoneVisuals();
