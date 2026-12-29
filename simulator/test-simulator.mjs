import assert from "node:assert/strict";
import crypto from "node:crypto";
import net from "node:net";
import { Duplex } from "node:stream";

import { createRideBandServer } from "./server.mjs";
import {
  BAND_W,
  BAND_H,
  MAX_CHUNK_BYTES,
  crc32,
  computeAnchor,
  projectToBand,
  makeEnvelope,
  encodeQuantizedPng,
} from "./public/protocol.js";

const WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

/**
 * Create a connected pair of raw byte-stream Duplex sockets that behave like a TCP socket pair.
 * Used as fallback only when OS sandbox blocks loopback connect() with EPERM.
 */
function createLoopbackStreamPair() {
  let a, b;

  const makeEnd = (getPeer) => {
    const d = new Duplex({
      read() {},
      write(chunk, encoding, cb) {
        const peer = getPeer();
        if (peer && !peer.destroyed) {
          peer.push(Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk, encoding));
        }
        cb();
      },
      final(cb) {
        const peer = getPeer();
        if (peer && !peer.destroyed) {
          peer.push(null);
        }
        cb();
      },
    });
    d.setNoDelay = () => d;
    d.setTimeout = () => d;
    d.setKeepAlive = () => d;
    d.ref = () => d;
    d.unref = () => d;
    d.remoteAddress = "127.0.0.1";
    d.remotePort = 0;
    d.localAddress = "127.0.0.1";
    d.localPort = 0;
    return d;
  };

  a = makeEnd(() => b);
  b = makeEnd(() => a);
  return [a, b];
}

/**
 * Open a raw byte socket to the running http.Server (real TCP first, in-process stream pair if EPERM).
 */
function makeConnector(server, port) {
  let useStreamPair = false;

  async function probe() {
    return new Promise((resolve) => {
      const sock = net.createConnection({ host: "127.0.0.1", port });
      sock.once("connect", () => {
        sock.destroy();
        resolve("tcp");
      });
      sock.once("error", (err) => {
        sock.destroy();
        if (err && err.code === "EPERM") {
          useStreamPair = true;
          resolve("in-process-stream");
        } else {
          resolve("tcp");
        }
      });
    });
  }

  function openSocket() {
    if (!useStreamPair) {
      return new Promise((resolve, reject) => {
        const sock = net.createConnection({ host: "127.0.0.1", port }, () => resolve(sock));
        sock.once("error", reject);
      });
    }
    const [clientSock, serverSock] = createLoopbackStreamPair();
    server.emit("connection", serverSock);
    return Promise.resolve(clientSock);
  }

  return { probe, openSocket };
}

/**
 * Raw HTTP/1.1 GET over any socket opened by connector (works over TCP and Duplex stream pair).
 */
async function rawHttpGet(connector, port, reqPath) {
  const sock = await connector.openSocket();
  return new Promise((resolve, reject) => {
    const chunks = [];
    sock.on("data", (c) => chunks.push(c));
    sock.on("error", reject);
    sock.on("end", () => {
      const raw = Buffer.concat(chunks);
      const sep = raw.indexOf("\r\n\r\n");
      if (sep === -1) {
        reject(new Error("Malformed HTTP response"));
        return;
      }
      const headLines = raw.subarray(0, sep).toString("utf8").split("\r\n");
      const status = Number(headLines[0].split(" ")[1]);
      const headers = {};
      for (let i = 1; i < headLines.length; i++) {
        const idx = headLines[i].indexOf(":");
        if (idx > 0) {
          headers[headLines[i].slice(0, idx).trim().toLowerCase()] = headLines[i]
            .slice(idx + 1)
            .trim();
        }
      }
      let bodyBuf = raw.subarray(sep + 4);
      if (headers["transfer-encoding"] === "chunked") {
        bodyBuf = decodeChunked(bodyBuf);
      }
      resolve({ status, headers, body: bodyBuf.toString("utf8") });
    });

    sock.write(
      [
        `GET ${reqPath} HTTP/1.1`,
        `Host: 127.0.0.1:${port}`,
        "Connection: close",
        "\r\n",
      ].join("\r\n")
    );
  });
}

function decodeChunked(buf) {
  const parts = [];
  let off = 0;
  while (off < buf.length) {
    const crlf = buf.indexOf("\r\n", off);
    if (crlf === -1) break;
    const size = parseInt(buf.subarray(off, crlf).toString("ascii").trim(), 16);
    if (!Number.isFinite(size) || size === 0) break;
    const start = crlf + 2;
    parts.push(buf.subarray(start, start + size));
    off = start + size + 2;
  }
  return Buffer.concat(parts);
}

/**
 * Minimal raw RFC 6455 WebSocket client (masked client->server frames).
 */
class RawWsClient {
  constructor(connector, port, reqPath) {
    this.connector = connector;
    this.port = port;
    this.reqPath = reqPath;
    this.socket = null;
    this.buf = Buffer.alloc(0);
    this.queue = [];
    this.waiters = [];
  }

  async connect() {
    const sock = await this.connector.openSocket();
    this.socket = sock;

    return new Promise((resolve, reject) => {
      const key = crypto.randomBytes(16).toString("base64");
      const expectedAccept = crypto
        .createHash("sha1")
        .update(key + WS_GUID)
        .digest("base64");

      let upgraded = false;
      let headerBuf = Buffer.alloc(0);

      sock.on("data", (chunk) => {
        if (!upgraded) {
          headerBuf = Buffer.concat([headerBuf, chunk]);
          const sepIdx = headerBuf.indexOf("\r\n\r\n");
          if (sepIdx === -1) return;

          const headerStr = headerBuf.subarray(0, sepIdx).toString("utf8");
          const leftover = headerBuf.subarray(sepIdx + 4);
          if (!headerStr.startsWith("HTTP/1.1 101")) {
            reject(new Error(`WebSocket upgrade failed: ${headerStr}`));
            return;
          }
          if (!headerStr.includes(`Sec-WebSocket-Accept: ${expectedAccept}`)) {
            reject(new Error("Invalid Sec-WebSocket-Accept header"));
            return;
          }
          upgraded = true;
          if (leftover.length > 0) this._feed(leftover);
          resolve();
          return;
        }
        this._feed(chunk);
      });

      sock.on("error", reject);

      const req = [
        `GET ${this.reqPath} HTTP/1.1`,
        `Host: 127.0.0.1:${this.port}`,
        "Upgrade: websocket",
        "Connection: Upgrade",
        `Sec-WebSocket-Key: ${key}`,
        "Sec-WebSocket-Version: 13",
        "\r\n",
      ].join("\r\n");
      sock.write(req);
    });
  }

  _feed(chunk) {
    this.buf = this.buf.length === 0 ? chunk : Buffer.concat([this.buf, chunk]);
    while (this.buf.length >= 2) {
      const opcode = this.buf[0] & 0x0f;
      const masked = (this.buf[1] & 0x80) !== 0;
      let len = this.buf[1] & 0x7f;
      let off = 2;
      if (len === 126) {
        if (this.buf.length < 4) return;
        len = this.buf.readUInt16BE(2);
        off = 4;
      } else if (len === 127) {
        if (this.buf.length < 10) return;
        len = Number(this.buf.readBigUInt64BE(2));
        off = 10;
      }
      const maskLen = masked ? 4 : 0;
      if (this.buf.length < off + maskLen + len) return;

      const payload = Buffer.allocUnsafe(len);
      if (masked) {
        const key = this.buf.subarray(off, off + 4);
        off += 4;
        this.buf.copy(payload, 0, off, off + len);
        for (let i = 0; i < len; i++) payload[i] ^= key[i & 3];
      } else {
        this.buf.copy(payload, 0, off, off + len);
      }
      this.buf = this.buf.subarray(off + len);

      const frame = { opcode, payload };
      if (this.waiters.length > 0) {
        this.waiters.shift()(frame);
      } else {
        this.queue.push(frame);
      }
    }
  }

  sendFrame(opcode, payloadBuf) {
    const data = Buffer.isBuffer(payloadBuf) ? payloadBuf : Buffer.from(payloadBuf, "utf8");
    const len = data.length;
    const maskKey = crypto.randomBytes(4);
    let header;

    if (len < 126) {
      header = Buffer.alloc(2);
      header[0] = 0x80 | opcode;
      header[1] = 0x80 | len;
    } else if (len < 65536) {
      header = Buffer.alloc(4);
      header[0] = 0x80 | opcode;
      header[1] = 0x80 | 126;
      header.writeUInt16BE(len, 2);
    } else {
      header = Buffer.alloc(10);
      header[0] = 0x80 | opcode;
      header[1] = 0x80 | 127;
      header.writeBigUInt64BE(BigInt(len), 2);
    }

    const maskedPayload = Buffer.allocUnsafe(len);
    for (let i = 0; i < len; i++) {
      maskedPayload[i] = data[i] ^ maskKey[i & 3];
    }
    this.socket.write(Buffer.concat([header, maskKey, maskedPayload]));
  }

  sendJson(obj) {
    this.sendFrame(0x1, JSON.stringify(obj));
  }

  nextFrame(timeoutMs = 3000) {
    if (this.queue.length > 0) {
      return Promise.resolve(this.queue.shift());
    }
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error("Timed out waiting for WS frame")), timeoutMs);
      this.waiters.push((frame) => {
        clearTimeout(timer);
        resolve(frame);
      });
    });
  }

  async nextJson(timeoutMs = 3000) {
    const frame = await this.nextFrame(timeoutMs);
    assert.equal(frame.opcode, 0x1, `Expected text frame (0x1), got 0x${frame.opcode.toString(16)}`);
    return JSON.parse(frame.payload.toString("utf8"));
  }

  close() {
    if (this.socket && !this.socket.destroyed) {
      try {
        this.sendFrame(0x8, Buffer.from([0x03, 0xe8]));
      } catch {
        // ignore
      }
      this.socket.end();
      this.socket.destroy();
    }
  }
}

async function runTests() {
  const { server, closeAll } = createRideBandServer({ quiet: true });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const { port } = server.address();
  const connector = makeConnector(server, port);
  const transportMode = await connector.probe();
  console.log(`✔ Server listening on ephemeral port ${port} (test transport: ${transportMode})`);

  let phone;
  let band;

  try {
    // 1. Verify GET /
    const rootRes = await rawHttpGet(connector, port, "/");
    assert.equal(rootRes.status, 200);
    assert.match(rootRes.headers["content-type"], /text\/html/);
    assert.ok(rootRes.body.includes("RideBand Studio"));
    assert.ok(rootRes.body.includes("band-screen"));
    console.log("✔ GET / serves RideBand Studio HTML");

    // 2. Verify static assets & path traversal protection
    const cssRes = await rawHttpGet(connector, port, "/styles.css");
    assert.equal(cssRes.status, 200);
    assert.match(cssRes.headers["content-type"], /text\/css/);
    const jsRes = await rawHttpGet(connector, port, "/app.js");
    assert.equal(jsRes.status, 200);
    assert.match(jsRes.headers["content-type"], /javascript/);
    const traversalRes = await rawHttpGet(connector, port, "/%2e%2e/server.mjs");
    assert.ok(traversalRes.status === 403 || traversalRes.status === 404);
    assert.ok(!traversalRes.body.includes("createRideBandServer"));
    console.log("✔ Static assets (/styles.css, /app.js) & path traversal guard verified");

    // 3. Verify GET /api/health (0 clients)
    const health0 = await rawHttpGet(connector, port, "/api/health");
    assert.equal(health0.status, 200);
    const h0 = JSON.parse(health0.body);
    assert.equal(h0.ok, true);
    assert.equal(h0.clients, 0);
    assert.equal(h0.protocol, "rideband-v1");
    console.log("✔ GET /api/health returns { ok: true, clients: 0, protocol: 'rideband-v1' }");

    // 4. Open two raw RFC 6455 WebSocket clients: phone + band
    phone = new RawWsClient(connector, port, "/ws?role=phone");
    band = new RawWsClient(connector, port, "/ws?role=band");
    await Promise.all([phone.connect(), band.connect()]);

    const health2 = JSON.parse((await rawHttpGet(connector, port, "/api/health")).body);
    assert.equal(health2.clients, 2);
    console.log("✔ Two raw RFC 6455 WebSocket clients connected (clients=2)");

    // 5. Verify RFC 6455 Ping -> Pong
    phone.sendFrame(0x9, Buffer.from("rideband-ping"));
    const pongFrame = await phone.nextFrame();
    assert.equal(pongFrame.opcode, 0xA);
    assert.equal(pongFrame.payload.toString("utf8"), "rideband-ping");
    console.log("✔ RFC 6455 WebSocket Ping/Pong control frame verified");

    // 6. Exchange HELLO -> HELLO_ACK
    phone.sendJson(
      makeEnvelope("HELLO", 1, {
        role: "phone",
        app: "rideband",
        ver: "1.0.0",
        maxChunk: MAX_CHUNK_BYTES,
        modes: ["free", "route"],
      })
    );
    const rxHello = await band.nextJson();
    assert.equal(rxHello.v, 1);
    assert.equal(rxHello.t, "HELLO");
    assert.equal(rxHello.p.role, "phone");
    assert.equal(rxHello.p.maxChunk, 2400);

    band.sendJson(
      makeEnvelope("HELLO_ACK", 1, {
        ok: true,
        model: "xiaomi_band_11",
        w: BAND_W,
        h: BAND_H,
        keepOn: true,
        zoom: 16,
        hu: true,
      })
    );
    const rxAck = await phone.nextJson();
    assert.equal(rxAck.t, "HELLO_ACK");
    assert.equal(rxAck.p.model, "xiaomi_band_11");
    assert.equal(rxAck.p.w, 212);
    assert.equal(rxAck.p.h, 520);
    console.log("✔ RideBand v1 HELLO → HELLO_ACK handshake verified");

    // 7. Test real Quantized Indexed PNG encoding (212x520) + Multi-Chunk Transfer + Missing-Chunk Retry + CRC32
    const fakeRgba = new Uint8ClampedArray(BAND_W * BAND_H * 4);
    for (let y = 0; y < BAND_H; y++) {
      for (let x = 0; x < BAND_W; x++) {
        const i = (y * BAND_W + x) * 4;
        const isRoad = (x % 37 < 4) || (y % 41 < 4) || Math.abs(x - y * 0.4) < 5;
        fakeRgba[i] = isRoad ? 100 : 14 + ((x ^ y) & 7);
        fakeRgba[i + 1] = isRoad ? 130 : 22 + ((x + y) & 7);
        fakeRgba[i + 2] = isRoad ? 168 : 34 + ((x * 3) & 7);
        fakeRgba[i + 3] = 255;
      }
    }
    const { bytes: pngBytes, colors } = await encodeQuantizedPng(fakeRgba, BAND_W, BAND_H, 64);
    assert.deepEqual(Array.from(pngBytes.subarray(0, 8)), [137, 80, 78, 71, 13, 10, 26, 10]);
    assert.ok(colors <= 64 && colors >= 2, `Unexpected palette color count: ${colors}`);

    const testPayload = Buffer.concat([
      Buffer.from(pngBytes),
      crypto.randomBytes(Math.max(0, 9840 - pngBytes.length)),
    ]);
    const expectedCrc = crc32(testPayload);
    const totalChunks = Math.ceil(testPayload.length / MAX_CHUNK_BYTES);
    assert.ok(totalChunks >= 4, `Expected >=4 chunks, got ${totalChunks}`);

    const anchor = computeAnchor(37.774929, -122.419416, 42.0, 16, true);
    const fid = 7;

    phone.sendJson(
      makeEnvelope("MAP_BEGIN", 2, {
        fid,
        fmt: "png",
        bytes: testPayload.length,
        chunks: totalChunks,
        w: BAND_W,
        h: BAND_H,
        anchor,
      })
    );

    const chunksB64 = [];
    for (let i = 0; i < totalChunks; i++) {
      const slice = testPayload.subarray(i * MAX_CHUNK_BYTES, (i + 1) * MAX_CHUNK_BYTES);
      const b64 = slice.toString("base64");
      chunksB64.push(b64);
      if (i === 2) continue; // Simulate dropped chunk 2
      phone.sendJson(makeEnvelope("MAP_CHUNK", 3 + i, { fid, i, n: totalChunks, d: b64 }));
    }
    phone.sendJson(makeEnvelope("MAP_END", 20, { fid, crc: expectedCrc }));

    const rxBegin = await band.nextJson();
    assert.equal(rxBegin.t, "MAP_BEGIN");
    assert.equal(rxBegin.p.fid, fid);
    const receivedChunks = new Array(rxBegin.p.chunks).fill(null);

    let rxEnd = null;
    for (let k = 0; k < totalChunks; k++) {
      const msg = await band.nextJson();
      if (msg.t === "MAP_CHUNK") {
        receivedChunks[msg.p.i] = msg.p.d;
      } else if (msg.t === "MAP_END") {
        rxEnd = msg;
      }
    }
    assert.ok(rxEnd && rxEnd.t === "MAP_END");

    const missing = [];
    for (let i = 0; i < receivedChunks.length; i++) {
      if (receivedChunks[i] === null) missing.push(i);
    }
    assert.deepEqual(missing, [2]);

    band.sendJson(makeEnvelope("MAP_ACK", 2, { fid, ok: false, missing }));
    const retryAck = await phone.nextJson();
    assert.equal(retryAck.t, "MAP_ACK");
    assert.equal(retryAck.p.ok, false);
    assert.deepEqual(retryAck.p.missing, [2]);

    phone.sendJson(makeEnvelope("MAP_CHUNK", 21, { fid, i: 2, n: totalChunks, d: chunksB64[2] }));
    phone.sendJson(makeEnvelope("MAP_END", 22, { fid, crc: expectedCrc }));

    const rxRetryChunk = await band.nextJson();
    assert.equal(rxRetryChunk.t, "MAP_CHUNK");
    assert.equal(rxRetryChunk.p.i, 2);
    receivedChunks[2] = rxRetryChunk.p.d;
    const rxEnd2 = await band.nextJson();
    assert.equal(rxEnd2.t, "MAP_END");

    const reassembled = Buffer.concat(receivedChunks.map((b64) => Buffer.from(b64, "base64")));
    assert.equal(reassembled.length, testPayload.length);
    assert.equal(Buffer.compare(reassembled, testPayload), 0);
    assert.equal(crc32(reassembled), rxEnd2.p.crc);

    band.sendJson(makeEnvelope("MAP_ACK", 3, { fid, ok: true, missing: [] }));
    const finalAck = await phone.nextJson();
    assert.equal(finalAck.t, "MAP_ACK");
    assert.equal(finalAck.p.ok, true);
    assert.deepEqual(finalAck.p.missing, []);
    console.log(
      `✔ Multi-chunk MAP_BEGIN/CHUNK/END + missing-chunk retry + IEEE CRC32 verified (${pngBytes.length}B quantized PNG, ${totalChunks} chunks)`
    );

    // 8. Verify >65 KB extended-length WebSocket text frame
    const bigBlob = "A".repeat(72000);
    phone.sendJson({ v: 1, t: "POS", seq: 99, ts: Date.now(), p: { pad: bigBlob } });
    const rxBig = await band.nextJson();
    assert.equal(rxBig.p.pad.length, 72000);
    console.log("✔ Extended-length >65 KB WebSocket frame relay verified (72,000 B)");

    // 9. Verify Band -> Phone CMD and Exact Anchor Projection Math
    band.sendJson(makeEnvelope("CMD", 4, { cmd: "zoom_in" }));
    const rxCmd = await phone.nextJson();
    assert.equal(rxCmd.t, "CMD");
    assert.equal(rxCmd.p.cmd, "zoom_in");

    const projHu = projectToBand(anchor, 37.774929, -122.419416, 42.0);
    assert.ok(Math.abs(projHu.px - 106) < 0.6, `Expected px≈106, got ${projHu.px}`);
    assert.ok(Math.abs(projHu.py - 340) < 0.6, `Expected py≈340, got ${projHu.py}`);
    assert.ok(Math.abs(projHu.arrowDeg) < 0.2, `Expected arrowDeg≈0, got ${projHu.arrowDeg}`);

    const anchorNu = computeAnchor(37.774929, -122.419416, 135.0, 16, false);
    const projNu = projectToBand(anchorNu, 37.774929, -122.419416, 135.0);
    assert.ok(Math.abs(projNu.px - 106) < 0.6);
    assert.ok(Math.abs(projNu.py - 260) < 0.6);
    assert.ok(Math.abs(projNu.arrowDeg - 135) < 0.2);
    console.log("✔ CMD roundtrip & exact protocol-v1.md anchor projection math verified");

    console.log("\nALL RIDEBAND STUDIO SIMULATOR TESTS PASSED (100%)!");
  } finally {
    if (phone) phone.close();
    if (band) band.close();
    await closeAll();
  }
}

runTests().catch((err) => {
  console.error("TEST FAILED:", err);
  process.exit(1);
});
