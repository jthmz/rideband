import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const PUBLIC_DIR = path.join(__dirname, "public");

const WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
const MAX_PAYLOAD_BYTES = 512 * 1024; // Supports frames well above 256 KB

const MIME_TYPES = {
  ".html": "text/html; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".js": "application/javascript; charset=utf-8",
  ".mjs": "application/javascript; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".jpg": "image/jpeg",
  ".jpeg": "image/jpeg",
  ".webp": "image/webp",
  ".ico": "image/x-icon",
  ".woff2": "font/woff2",
};

/**
 * Encode a server->client RFC 6455 WebSocket frame (unmasked).
 * @param {number} opcode
 * @param {Buffer|string} payload
 * @returns {Buffer}
 */
export function encodeWsFrame(opcode, payload = Buffer.alloc(0)) {
  const data = Buffer.isBuffer(payload) ? payload : Buffer.from(payload, "utf8");
  const len = data.length;
  let header;

  if (len < 126) {
    header = Buffer.alloc(2);
    header[0] = 0x80 | (opcode & 0x0f);
    header[1] = len;
  } else if (len < 65536) {
    header = Buffer.alloc(4);
    header[0] = 0x80 | (opcode & 0x0f);
    header[1] = 126;
    header.writeUInt16BE(len, 2);
  } else {
    header = Buffer.alloc(10);
    header[0] = 0x80 | (opcode & 0x0f);
    header[1] = 127;
    header.writeBigUInt64BE(BigInt(len), 2);
  }

  return Buffer.concat([header, data]);
}

/**
 * Stateful RFC 6455 WebSocket connection wrapper over a Node net.Socket.
 */
class WsConnection {
  constructor(socket, id, role = "unknown") {
    this.socket = socket;
    this.id = id;
    this.role = role;
    this.closed = false;
    this.buffer = Buffer.alloc(0);
    this.fragOpcode = null;
    this.fragChunks = [];
    this.fragTotal = 0;
  }

  sendText(text) {
    if (this.closed || this.socket.destroyed) return false;
    try {
      this.socket.write(encodeWsFrame(0x1, text));
      return true;
    } catch {
      this.destroy();
      return false;
    }
  }

  sendBinary(buf) {
    if (this.closed || this.socket.destroyed) return false;
    try {
      this.socket.write(encodeWsFrame(0x2, buf));
      return true;
    } catch {
      this.destroy();
      return false;
    }
  }

  sendPong(payload = Buffer.alloc(0)) {
    if (this.closed || this.socket.destroyed) return;
    try {
      this.socket.write(encodeWsFrame(0xA, payload));
    } catch {
      this.destroy();
    }
  }

  sendPing(payload = Buffer.alloc(0)) {
    if (this.closed || this.socket.destroyed) return;
    try {
      this.socket.write(encodeWsFrame(0x9, payload));
    } catch {
      this.destroy();
    }
  }

  close(code = 1000, reason = "") {
    if (this.closed) return;
    this.closed = true;
    if (!this.socket.destroyed) {
      const reasonBuf = Buffer.from(reason, "utf8");
      const body = Buffer.alloc(2 + reasonBuf.length);
      body.writeUInt16BE(code, 0);
      reasonBuf.copy(body, 2);
      try {
        this.socket.write(encodeWsFrame(0x8, body));
      } catch {
        // ignore write errors during close
      }
      this.socket.end();
    }
  }

  destroy() {
    this.closed = true;
    if (!this.socket.destroyed) {
      this.socket.destroy();
    }
  }

  /**
   * Feed incoming TCP bytes and yield complete decoded frames.
   * @param {Buffer} chunk
   * @param {(frame: {opcode: number, payload: Buffer}) => void} onFrame
   */
  feed(chunk, onFrame) {
    this.buffer = this.buffer.length === 0 ? chunk : Buffer.concat([this.buffer, chunk]);

    while (this.buffer.length >= 2) {
      const b0 = this.buffer[0];
      const b1 = this.buffer[1];
      const fin = (b0 & 0x80) !== 0;
      const opcode = b0 & 0x0f;
      const masked = (b1 & 0x80) !== 0;
      let payloadLen = b1 & 0x7f;
      let offset = 2;

      if (payloadLen === 126) {
        if (this.buffer.length < 4) return;
        payloadLen = this.buffer.readUInt16BE(2);
        offset = 4;
      } else if (payloadLen === 127) {
        if (this.buffer.length < 10) return;
        const bigLen = this.buffer.readBigUInt64BE(2);
        if (bigLen > BigInt(MAX_PAYLOAD_BYTES)) {
          this.close(1009, "Message too big");
          return;
        }
        payloadLen = Number(bigLen);
        offset = 10;
      }

      if (payloadLen > MAX_PAYLOAD_BYTES) {
        this.close(1009, "Message too big");
        return;
      }

      const maskLen = masked ? 4 : 0;
      const frameLen = offset + maskLen + payloadLen;
      if (this.buffer.length < frameLen) return;

      let maskKey = null;
      if (masked) {
        maskKey = this.buffer.subarray(offset, offset + 4);
        offset += 4;
      }

      const payload = Buffer.allocUnsafe(payloadLen);
      this.buffer.copy(payload, 0, offset, offset + payloadLen);
      this.buffer = this.buffer.subarray(frameLen);

      if (masked && maskKey) {
        for (let i = 0; i < payloadLen; i++) {
          payload[i] ^= maskKey[i & 3];
        }
      }

      // Control frames (0x8..0xF) may be interleaved with fragmented data frames
      if (opcode >= 0x8) {
        onFrame({ opcode, payload });
        continue;
      }

      if (opcode === 0x0) {
        // Continuation frame
        if (this.fragOpcode === null) {
          this.close(1002, "Unexpected continuation");
          return;
        }
        this.fragTotal += payload.length;
        if (this.fragTotal > MAX_PAYLOAD_BYTES) {
          this.close(1009, "Message too big");
          return;
        }
        this.fragChunks.push(payload);
        if (fin) {
          const full = Buffer.concat(this.fragChunks);
          const op = this.fragOpcode;
          this.fragOpcode = null;
          this.fragChunks = [];
          this.fragTotal = 0;
          onFrame({ opcode: op, payload: full });
        }
      } else if (fin) {
        onFrame({ opcode, payload });
      } else {
        // Start of fragmented message
        this.fragOpcode = opcode;
        this.fragChunks = [payload];
        this.fragTotal = payload.length;
      }
    }
  }
}

/**
 * Create the RideBand Studio HTTP + RFC 6455 WebSocket server.
 */
export function createRideBandServer({ publicDir = PUBLIC_DIR, quiet = false } = {}) {
  const clients = new Set();
  const startedAt = Date.now();
  let nextClientId = 1;
  let totalMessages = 0;

  const log = (...args) => {
    if (!quiet) console.log("[RideBand]", ...args);
  };

  function getRoleSummary() {
    const roles = {};
    for (const c of clients) {
      roles[c.role] = (roles[c.role] || 0) + 1;
    }
    return roles;
  }

  const server = http.createServer((req, res) => {
    const url = new URL(req.url || "/", `http://${req.headers.host || "127.0.0.1"}`);
    const pathname = decodeURIComponent(url.pathname);

    if (req.method === "GET" && pathname === "/api/health") {
      const body = JSON.stringify({
        ok: true,
        clients: clients.size,
        roles: getRoleSummary(),
        messagesRelayed: totalMessages,
        uptimeMs: Date.now() - startedAt,
        protocol: "rideband-v1",
      });
      res.writeHead(200, {
        "Content-Type": "application/json; charset=utf-8",
        "Cache-Control": "no-store",
        "Access-Control-Allow-Origin": "*",
      });
      res.end(body);
      return;
    }

    if (req.method !== "GET" && req.method !== "HEAD") {
      res.writeHead(405, { "Content-Type": "text/plain; charset=utf-8" });
      res.end("Method Not Allowed");
      return;
    }

    const relPath = pathname === "/" ? "index.html" : pathname.replace(/^\/+/, "");
    const resolvedPublic = path.resolve(publicDir);
    const fullPath = path.resolve(resolvedPublic, relPath);

    if (!fullPath.startsWith(resolvedPublic + path.sep) && fullPath !== resolvedPublic) {
      res.writeHead(403, { "Content-Type": "text/plain; charset=utf-8" });
      res.end("Forbidden");
      return;
    }

    fs.stat(fullPath, (err, stat) => {
      if (err || !stat.isFile()) {
        res.writeHead(404, { "Content-Type": "text/plain; charset=utf-8" });
        res.end("Not Found");
        return;
      }

      const ext = path.extname(fullPath).toLowerCase();
      const mime = MIME_TYPES[ext] || "application/octet-stream";
      res.writeHead(200, {
        "Content-Type": mime,
        "Content-Length": stat.size,
        "Cache-Control": "no-cache",
      });

      if (req.method === "HEAD") {
        res.end();
        return;
      }

      const stream = fs.createReadStream(fullPath);
      stream.on("error", () => {
        if (!res.headersSent) {
          res.writeHead(500, { "Content-Type": "text/plain; charset=utf-8" });
        }
        res.end("Internal Server Error");
      });
      stream.pipe(res);
    });
  });

  server.on("upgrade", (req, socket, head) => {
    const url = new URL(req.url || "/", `http://${req.headers.host || "127.0.0.1"}`);
    if (url.pathname !== "/ws") {
      socket.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n");
      socket.destroy();
      return;
    }

    const upgrade = (req.headers["upgrade"] || "").toLowerCase();
    const key = req.headers["sec-websocket-key"];
    if (upgrade !== "websocket" || !key) {
      socket.write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n");
      socket.destroy();
      return;
    }

    const acceptKey = crypto
      .createHash("sha1")
      .update(key + WS_GUID)
      .digest("base64");

    const responseHeaders = [
      "HTTP/1.1 101 Switching Protocols",
      "Upgrade: websocket",
      "Connection: Upgrade",
      `Sec-WebSocket-Accept: ${acceptKey}`,
      "\r\n",
    ].join("\r\n");

    socket.setNoDelay(true);
    socket.write(responseHeaders);

    const roleParam = url.searchParams.get("role") || "external";
    const client = new WsConnection(socket, nextClientId++, roleParam);
    clients.add(client);
    log(`WS connected #${client.id} (${client.role}) — total clients: ${clients.size}`);

    const handleFrame = ({ opcode, payload }) => {
      if (opcode === 0x8) {
        // Close
        client.close(1000, "Normal closure");
        clients.delete(client);
        return;
      }
      if (opcode === 0x9) {
        // Ping -> Pong
        client.sendPong(payload);
        return;
      }
      if (opcode === 0xA) {
        // Pong
        return;
      }
      if (opcode === 0x1) {
        // Text frame (RideBand v1 JSON envelope)
        const text = payload.toString("utf8");
        totalMessages++;

        // Infer role from RideBand v1 HELLO / HELLO_ACK when unspecified
        if (client.role === "external") {
          try {
            const msg = JSON.parse(text);
            if (msg && msg.v === 1) {
              if (msg.t === "HELLO" && msg.p?.role === "phone") {
                client.role = "android-phone";
              } else if (msg.t === "HELLO_ACK") {
                client.role = "band";
              }
            }
          } catch {
            // Forward non-JSON text untouched
          }
        }

        // Broadcast to every other connected WebSocket client
        for (const peer of clients) {
          if (peer !== client && !peer.closed) {
            peer.sendText(text);
          }
        }
      } else if (opcode === 0x2) {
        // Binary frame broadcast
        for (const peer of clients) {
          if (peer !== client && !peer.closed) {
            peer.sendBinary(payload);
          }
        }
      }
    };

    socket.on("data", (chunk) => {
      client.feed(chunk, handleFrame);
    });

    const cleanup = () => {
      if (clients.delete(client)) {
        log(`WS disconnected #${client.id} (${client.role}) — total clients: ${clients.size}`);
      }
      client.closed = true;
    };

    socket.on("close", cleanup);
    socket.on("end", cleanup);
    socket.on("error", cleanup);

    if (head && head.length > 0) {
      client.feed(head, handleFrame);
    }
  });

  // Periodic WebSocket ping keepalive (every 30s, unref'd so it never blocks shutdown)
  const keepalive = setInterval(() => {
    for (const c of clients) {
      if (!c.closed) c.sendPing();
    }
  }, 30000);
  keepalive.unref();

  const closeAll = () =>
    new Promise((resolve) => {
      clearInterval(keepalive);
      for (const c of clients) {
        c.close(1001, "Server shutting down");
        c.destroy();
      }
      clients.clear();
      server.close(() => resolve());
    });

  return { server, clients, closeAll };
}

// Run directly when executed as main module
const isMain =
  process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);

if (isMain) {
  const port = Number(process.env.PORT || 8765);
  const host = process.env.HOST || "127.0.0.1";
  const { server, closeAll } = createRideBandServer();

  server.listen(port, host, () => {
    console.log("");
    console.log("  ╔══════════════════════════════════════════════════════════╗");
    console.log("  ║          RideBand Studio — Band 11 Web Simulator         ║");
    console.log("  ╠══════════════════════════════════════════════════════════╣");
    console.log(`  ║  Studio UI : http://${host}:${port}`.padEnd(60) + "║");
    console.log(`  ║  WS Bridge : ws://${host}:${port}/ws`.padEnd(60) + "║");
    console.log(`  ║  Health    : http://${host}:${port}/api/health`.padEnd(60) + "║");
    console.log("  ║  Android   : adb reverse tcp:8765 tcp:8765               ║");
    console.log("  ╚══════════════════════════════════════════════════════════╝");
    console.log("");
  });

  const shutdown = async () => {
    await closeAll();
    process.exit(0);
  };
  process.on("SIGINT", shutdown);
  process.on("SIGTERM", shutdown);
}
