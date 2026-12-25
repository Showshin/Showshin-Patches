/**
 * sf-bridge — lets Showshin's Patches on your phone run Game Review on Stockfish running on your
 * PC (LAN Wi-Fi) or a Node.js host (Pterodactyl / Altare / VPS).
 *
 * Protocol: plain UCI over raw TCP with one greeting + token auth + optional chunk batching:
 *
 *   server: sf-bridge 1 cores 12 batch 1
 *   client: auth <token>
 *   server: auth ok                        (or "auth fail", then connection closes)
 *   ... plain UCI lines in both directions, plus optional WAN batch command:
 *   client: batch <nodes>\t<position 1>\t<position 2>...
 *   server: streams each position's UCI info + bestmove back-to-back with zero per-move RTT.
 *
 * Optimizations:
 *   - Pre-warms spare Stockfish process(es) with NNUE already loaded in RAM (0ms spawn latency).
 *   - Replies to "uci" instantly from cached banner on warm engines without duplicating uciok,
 *     while still letting setoption/isready execute in strict order before readyok.
 *   - Supports "batch 1" so WAN hosts (100-250ms ping) search 6-position review chunks in 1 RTT.
 *   - Auto-detects Windows/Linux/macOS Stockfish binaries and fixes +x / noexec mounts on panels.
 *
 *   node server.js          (Node 18+; zero dependencies)
 *
 * Environment (all optional):
 *   SERVER_PORT / PORT / TCP_PORT   port to listen on (default 7892; panels inject SERVER_PORT)
 *   SF_PATH                         explicit path to stockfish binary
 *   SF_CORES                        cores reported in greeting (default: host cores; capped at 8 on panels)
 *   SF_SPARES                       warm spare Stockfish processes to keep ready (default 1; 0 disables)
 */

'use strict';

const { spawn } = require('child_process');
const crypto = require('crypto');
const fs = require('fs');
const net = require('net');
const os = require('os');
const path = require('path');

const IS_PANEL = Boolean(process.env.SERVER_PORT || process.env.PORT);
const TCP_PORT = Number(process.env.SERVER_PORT || process.env.PORT || process.env.TCP_PORT || 7892);
const TOKEN_FILE = path.join(__dirname, 'token.txt');
const AUTH_TIMEOUT_MS = 10_000;
const SPARE_COUNT = Math.max(0, Number(process.env.SF_SPARES ?? 1));
const MAX_BATCH_POSITIONS = 16;
const MAX_BATCH_NODES = 100_000_000;

const CORES = (() => {
  const fixed = Number(process.env.SF_CORES || 0);
  if (fixed > 0) return fixed;
  const seen = typeof os.availableParallelism === 'function' ? os.availableParallelism() : os.cpus().length;
  return IS_PANEL ? Math.max(1, Math.min(seen, 8)) : Math.max(1, seen);
})();

function resolveStockfish() {
  if (process.env.SF_PATH) return process.env.SF_PATH;
  const candidates = process.platform === 'win32'
    ? [
        path.join(__dirname, 'stockfish.exe'),
        path.join(__dirname, 'stockfish', 'stockfish.exe'),
      ]
    : [
        path.join(__dirname, 'stockfish', 'stockfish-linux-x86-64-universal'),
        path.join(__dirname, 'stockfish'),
        path.join(__dirname, 'stockfish', 'stockfish'),
      ];
  for (const candidate of candidates) {
    if (fs.existsSync(candidate) && fs.statSync(candidate).isFile()) return candidate;
  }
  return candidates[0];
}

let SF_PATH = resolveStockfish();
if (!fs.existsSync(SF_PATH) || !fs.statSync(SF_PATH).isFile()) {
  console.error(`No Stockfish binary found at ${SF_PATH}.`);
  console.error('Place Stockfish next to server.js (see README.md), or set SF_PATH.');
  process.exit(1);
}

// Panel file managers often strip +x on upload or mount volumes noexec.
function ensureExecutable() {
  if (process.platform === 'win32') return;
  try {
    fs.accessSync(SF_PATH, fs.constants.X_OK);
    return;
  } catch { /* not executable yet */ }
  try {
    fs.chmodSync(SF_PATH, 0o755);
    fs.accessSync(SF_PATH, fs.constants.X_OK);
    console.log(`[setup] made ${SF_PATH} executable`);
    return;
  } catch { /* chmod blocked: likely a noexec mount */ }
  const copy = path.join(os.tmpdir(), 'stockfish-bridge');
  fs.copyFileSync(SF_PATH, copy);
  fs.chmodSync(copy, 0o755);
  SF_PATH = copy;
  console.log(`[setup] running executable copy at ${copy}`);
}

ensureExecutable();

let TOKEN;
if (fs.existsSync(TOKEN_FILE)) {
  TOKEN = fs.readFileSync(TOKEN_FILE, 'utf8').trim();
} else {
  TOKEN = crypto.randomBytes(16).toString('hex');
  fs.writeFileSync(TOKEN_FILE, TOKEN, 'utf8');
}
const TOKEN_BUF = Buffer.from(TOKEN, 'utf8');

function validToken(candidate) {
  const buf = Buffer.from(candidate, 'utf8');
  return buf.length === TOKEN_BUF.length && crypto.timingSafeEqual(buf, TOKEN_BUF);
}

const spares = [];
let cachedBanner = null;
let warming = 0;

function spawnEngine() {
  const engine = spawn(SF_PATH, [], { cwd: path.dirname(SF_PATH) });
  engine.stdin.on('error', (err) => {
    if (err.code !== 'EPIPE' && err.code !== 'ERR_STREAM_DESTROYED') {
      console.error(`[engine] stdin write failed: ${err.code || err.message}`);
    }
  });
  engine.stderr.setEncoding('utf8');
  engine.stderr.on('data', () => {});
  engine.on('error', (err) => {
    console.error(`[engine] cannot start ${SF_PATH}: ${err.code || err.message}`);
    const at = spares.indexOf(engine);
    if (at >= 0) spares.splice(at, 1);
  });
  engine.on('exit', () => {
    const at = spares.indexOf(engine);
    if (at >= 0) spares.splice(at, 1);
  });
  return engine;
}

/** Keeps SPARE_COUNT Stockfish processes spawned with NNUE already loaded in memory. */
function prewarm() {
  if (spares.length + warming >= SPARE_COUNT) return;
  warming++;
  const engine = spawnEngine();
  engine.stdout.setEncoding('utf8');
  let buf = '';
  let banner = '';
  let step = 0;
  let settled = false;

  const finishWarm = (ready) => {
    if (settled) return;
    settled = true;
    warming--;
    engine.stdout.off('data', onData);
    if (ready) {
      spares.push(engine);
      console.log(`[spare] warm engine ready (${spares.length}/${SPARE_COUNT})`);
      prewarm();
    }
  };

  const onData = (chunk) => {
    if (step === 0) banner += chunk;
    buf += chunk;
    if (step === 0 && buf.includes('uciok')) {
      step = 1;
      buf = '';
      if (!cachedBanner) {
        const end = banner.indexOf('uciok');
        const nl = banner.indexOf('\n', end);
        cachedBanner = nl >= 0 ? banner.slice(0, nl + 1) : banner.slice(0, end + 5) + '\n';
      }
      engine.stdin.write('isready\n');
    } else if (step === 1 && buf.includes('readyok')) {
      step = 2;
      buf = '';
      engine.stdin.write('position startpos\ngo nodes 2\n');
    } else if (step === 2 && buf.includes('bestmove')) {
      finishWarm(true);
    }
  };

  engine.on('error', () => finishWarm(false));
  engine.on('exit', () => finishWarm(false));
  engine.stdout.on('data', onData);
  engine.stdin.write('uci\n');
}

function parseBatch(line) {
  const parts = line.split('\t');
  if (parts.length < 2) return null;
  const header = /^batch\s+(\d+)$/.exec(parts[0].trim());
  if (!header) return null;
  const nodes = Number(header[1]);
  if (!Number.isSafeInteger(nodes) || nodes <= 0 || nodes > MAX_BATCH_NODES) return null;
  const positions = parts.slice(1);
  if (positions.length === 0 || positions.length > MAX_BATCH_POSITIONS) return null;
  for (const pos of positions) {
    if (!pos.startsWith('position ') || pos.includes('\n') || pos.includes('\r')) return null;
  }
  return { nodes, positions };
}

const uciServer = net.createServer((socket) => {
  const remote = `${socket.remoteAddress}:${socket.remotePort}`;
  console.log(`[tcp] ${remote} connected, waiting for auth`);
  socket.setEncoding('utf8');
  socket.setNoDelay(true);
  socket.write(`sf-bridge 1 cores ${CORES} batch 1\n`);

  let authed = false;
  let engine = null;
  let warmBannerPending = false;
  let buffer = '';
  let closing = false;
  // Queued follow-up positions for an active "batch" command; fed locally on each bestmove.
  let batchNodes = 0;
  let batchQueue = [];

  const authTimer = setTimeout(() => {
    if (!authed) {
      console.log(`[tcp] ${remote} did not authenticate in 10 s`);
      socket.destroy();
    }
  }, AUTH_TIMEOUT_MS);

  const feedNextBatch = () => {
    if (!engine || batchQueue.length === 0) return;
    const pos = batchQueue.shift();
    engine.stdin.write(`${pos}\ngo nodes ${batchNodes}\n`);
  };

  const startEngine = () => {
    const spare = spares.pop();
    warmBannerPending = Boolean(spare && cachedBanner);
    engine = spare || spawnEngine();
    prewarm();
    engine.stdout.setEncoding('utf8');
    let out = '';
    engine.stdout.on('data', (chunk) => {
      out += chunk;
      let idx;
      while ((idx = out.indexOf('\n')) >= 0) {
        const line = out.slice(0, idx + 1);
        out = out.slice(idx + 1);
        if (!socket.destroyed && socket.writable) socket.write(line);
        if (line.startsWith('bestmove') && batchQueue.length > 0) {
          feedNextBatch();
        }
      }
    });
    engine.on('error', (err) => {
      console.error(`[engine] ${remote}: ${err.code || err.message}`);
      engine = null;
      batchQueue = [];
      if (!socket.destroyed && socket.writable) {
        socket.write(`info string bridge: cannot start stockfish (${err.code || 'error'})\n`);
        socket.end();
      }
    });
    engine.on('exit', (code) => {
      engine = null;
      batchQueue = [];
      if (!socket.destroyed && socket.writable) {
        socket.write(`info string bridge: stockfish exited (code ${code})\n`);
        socket.end();
      }
    });
  };

  socket.on('data', (chunk) => {
    buffer += chunk;
    let idx;
    while ((idx = buffer.indexOf('\n')) >= 0) {
      const line = buffer.slice(0, idx).replace(/\r$/, '');
      buffer = buffer.slice(idx + 1);

      if (!authed) {
        const match = /^auth\s+(\S+)$/.exec(line.trim());
        if (match && validToken(match[1])) {
          authed = true;
          clearTimeout(authTimer);
          // Acknowledge immediately so NetEngine measures true transport RTT before Stockfish runs.
          socket.write('auth ok\n');
          console.log(`[tcp] ${remote} authenticated`);
          startEngine();
        } else {
          socket.write('auth fail\n');
          socket.end();
          console.log(`[tcp] ${remote} — wrong token`);
        }
        continue;
      }
      if (!engine) continue;

      // On a pre-warmed engine, answer the first "uci" from the cached banner so we avoid
      // re-running uci while still letting subsequent setoption + isready run in exact order.
      if (warmBannerPending && line === 'uci') {
        warmBannerPending = false;
        if (!socket.destroyed && socket.writable) socket.write(cachedBanner);
        continue;
      }

      if (line.startsWith('batch ')) {
        const parsed = parseBatch(line);
        if (!parsed) {
          socket.write('info string bridge: invalid batch command\n');
          continue;
        }
        batchNodes = parsed.nodes;
        batchQueue = parsed.positions;
        feedNextBatch();
        continue;
      }

      if (line === 'stop' || line === 'quit') {
        batchQueue = [];
      }
      engine.stdin.write(line + '\n');
    }
  });

  const shutdown = () => {
    if (closing) return;
    closing = true;
    clearTimeout(authTimer);
    batchQueue = [];
    const dying = engine;
    engine = null;
    if (dying) {
      try { dying.stdin.write('quit\n'); } catch { /* already closed */ }
      setTimeout(() => { try { dying.kill(); } catch { /* already gone */ } }, 2_000);
    }
    console.log(`[tcp] ${remote} disconnected`);
  };

  socket.on('close', shutdown);
  socket.on('error', shutdown);
});

uciServer.listen(TCP_PORT, () => {
  const addresses = [];
  for (const name of Object.keys(os.networkInterfaces())) {
    for (const iface of os.networkInterfaces()[name] || []) {
      if (iface.family === 'IPv4' && !iface.internal) addresses.push(iface.address);
    }
  }
  console.log(`sf-bridge: UCI over TCP on port ${TCP_PORT} (batch 1)`);
  if (IS_PANEL) {
    console.log(`  panel address:   <node IP>:${TCP_PORT}`);
  } else {
    for (const address of addresses) {
      console.log(`  on your network: ${address}:${TCP_PORT}  (the address the phone wants)`);
    }
  }
  console.log(`  engine:          ${SF_PATH}`);
  console.log(`  cores:           ${CORES}${process.env.SF_CORES ? ' (SF_CORES)' : IS_PANEL ? ' (capped at 8)' : ''}`);
  console.log(`  spares:          ${SPARE_COUNT}`);
  console.log(`  token:           ${TOKEN.slice(0, 8)}...${TOKEN.slice(-6)}   (whole one in ${TOKEN_FILE})`);
  console.log('Waiting for the phone. Ctrl+C to stop.');
  prewarm();
});
