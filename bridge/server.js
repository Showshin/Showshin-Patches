/**
 * sf-bridge — high-speed Stockfish UCI over TCP bridge for Showshin's Patches.
 * Runs on any PC (LAN Wi-Fi) or remote Node.js host (Pterodactyl / Altare / VPS) with zero
 * dependencies and zero OS tuning.
 *
 * Protocol:
 *   server: sf-bridge 1 cores 16 batch 1
 *   client: auth <token>
 *   server: auth ok                        (or "auth fail", then connection closes)
 *   ... plain UCI lines in both directions, plus optional WAN batch command:
 *   client: batch <nodes>\t<position 1>\t<position 2>...
 *
 * Host-only optimizations:
 *   1. Pre-warmed & recycled engine pool (SF_SPARES, default 2 on >=8-core hosts, else 1) with
 *      NNUE, default Threads, Hash=64MB, and MultiPV=2 already applied so reviews start in ~1ms.
 *   2. Option & ucinewgame deduplication: skips redundant setoption/ucinewgame calls and answers
 *      warm uci/isready without extra subprocess round-trips while keeping strict option ordering.
 *   3. In-memory LRU eval cache (SF_CACHE_MAX=4096) keyed by exact (position, nodes, multiPv):
 *      serves Fishnet's ~17% chunk-overlap duplicates and repeated openings in <0.1ms.
 *   4. Review UCI output compaction: for node-bounded searches (go nodes / batch), buffers only
 *      the final exact (or fallback bound) info line per MultiPV slot + bestmove into one TCP
 *      write (~95% less traffic & client parsing overhead); live go depth/infinite still streams.
 *   5. WAN chunk batching (batch 1): runs multi-position review chunks back-to-back on the host
 *      with inline cache hits and zero per-move network RTT.
 *
 * Environment (all optional):
 *   SERVER_PORT / PORT / TCP_PORT   port to listen on (default 7892; panels inject SERVER_PORT)
 *   SF_PATH                         explicit path to stockfish binary
 *   SF_CORES                        cores reported in greeting (default: host cores; capped at 8 on panels)
 *   SF_SPARES                       warm spare Stockfish processes to keep ready (default: 2 if >=8 cores else 1; 0 disables)
 *   SF_CACHE_MAX                    max cached node-bounded evaluations in RAM (default 4096; 0 disables)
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
const RECYCLE_TIMEOUT_MS = 5_000;
const MAX_BATCH_POSITIONS = 16;
const MAX_BATCH_NODES = 100_000_000;
const CACHE_MAX = Math.max(0, Number(process.env.SF_CACHE_MAX ?? 4096));

const CORES = (() => {
  const fixed = Number(process.env.SF_CORES || 0);
  if (fixed > 0) return fixed;
  const seen = typeof os.availableParallelism === 'function' ? os.availableParallelism() : os.cpus().length;
  return IS_PANEL ? Math.max(1, Math.min(seen, 8)) : Math.max(1, seen);
})();

// FishnetSearch opens 2 parallel connections for Standard reviews on >=8-core hosts.
const SPARE_COUNT = Math.max(0, Number(process.env.SF_SPARES ?? (CORES >= 8 ? 2 : 1)));
// Matches NetEngine's default autoThreads & AUTO_HASH_MB for the common Standard review path.
const DEFAULT_THREADS = CORES >= 8 ? Math.ceil(Math.min(32, CORES) / 2) : Math.min(32, CORES);
const DEFAULT_HASH_MB = 64;
const DEFAULT_MULTIPV = 2;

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

// In-memory LRU eval cache: Map preserves insertion order, so re-inserting refreshes recency.
const evalCache = new Map();

function cacheGet(key) {
  if (CACHE_MAX <= 0) return null;
  const hit = evalCache.get(key);
  if (hit === undefined) return null;
  evalCache.delete(key);
  evalCache.set(key, hit);
  return hit;
}

function cacheSet(key, payload) {
  if (CACHE_MAX <= 0 || !key || !payload) return;
  if (evalCache.has(key)) evalCache.delete(key);
  else if (evalCache.size >= CACHE_MAX) {
    const oldest = evalCache.keys().next().value;
    if (oldest !== undefined) evalCache.delete(oldest);
  }
  evalCache.set(key, payload);
}

// Warm Stockfish pool. Each wrapper tracks live UCI options so redundant setoption/ucinewgame are skipped.
const spares = [];
let cachedBanner = null;
let warming = 0;

function createEngineWrapper() {
  const proc = spawn(SF_PATH, [], { cwd: path.dirname(SF_PATH) });
  proc.stdout.setEncoding('utf8');
  proc.stderr.setEncoding('utf8');
  proc.stderr.on('data', () => {});
  const wrapper = {
    proc,
    alive: true,
    warm: false,
    threads: 1,
    hash: 16,
    multiPv: 1,
    dirty: false,
    pendingSync: false,
  };
  proc.stdin.on('error', (err) => {
    if (err.code !== 'EPIPE' && err.code !== 'ERR_STREAM_DESTROYED') {
      console.error(`[engine] stdin write failed: ${err.code || err.message}`);
    }
  });
  const markDead = () => {
    wrapper.alive = false;
    const at = spares.indexOf(wrapper);
    if (at >= 0) spares.splice(at, 1);
  };
  proc.on('error', (err) => {
    console.error(`[engine] cannot start ${SF_PATH}: ${err.code || err.message}`);
    markDead();
  });
  proc.on('exit', markDead);
  return wrapper;
}

function terminateEngine(wrapper) {
  if (!wrapper || !wrapper.alive) return;
  wrapper.alive = false;
  try { wrapper.proc.stdin.write('quit\n'); } catch { /* already closed */ }
  setTimeout(() => { try { wrapper.proc.kill(); } catch { /* already gone */ } }, 2_000);
}

/** Spawns and warms spare engines with NNUE + default Threads/Hash/MultiPV already configured. */
function prewarm() {
  while (spares.length + warming < SPARE_COUNT) {
    warming++;
    const wrapper = createEngineWrapper();
    let buf = '';
    let banner = '';
    let step = 0;
    let settled = false;

    const finish = (ok) => {
      if (settled) return;
      settled = true;
      warming--;
      wrapper.proc.stdout.off('data', onData);
      wrapper.proc.off('error', onFail);
      wrapper.proc.off('exit', onFail);
      if (ok && wrapper.alive && spares.length < SPARE_COUNT) {
        wrapper.warm = true;
        wrapper.dirty = false;
        wrapper.pendingSync = false;
        spares.push(wrapper);
        console.log(`[spare] warm engine ready (${spares.length}/${SPARE_COUNT}, ${wrapper.threads}t, ${wrapper.hash}MB)`);
      } else if (ok) {
        terminateEngine(wrapper);
      }
    };

    const onFail = () => finish(false);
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
        wrapper.threads = DEFAULT_THREADS;
        wrapper.hash = DEFAULT_HASH_MB;
        wrapper.multiPv = DEFAULT_MULTIPV;
        wrapper.proc.stdin.write(
          `setoption name Threads value ${DEFAULT_THREADS}\n` +
          `setoption name Hash value ${DEFAULT_HASH_MB}\n` +
          `setoption name MultiPV value ${DEFAULT_MULTIPV}\n` +
          'isready\n'
        );
      } else if (step === 1 && buf.includes('readyok')) {
        step = 2;
        buf = '';
        wrapper.proc.stdin.write('position startpos\ngo nodes 2\n');
      } else if (step === 2 && buf.includes('bestmove')) {
        step = 3;
        buf = '';
        wrapper.proc.stdin.write('ucinewgame\nisready\n');
      } else if (step === 3 && buf.includes('readyok')) {
        finish(true);
      }
    };

    wrapper.proc.on('error', onFail);
    wrapper.proc.on('exit', onFail);
    wrapper.proc.stdout.on('data', onData);
    wrapper.proc.stdin.write('uci\n');
  }
}

/** Recycles a healthy engine back into the warm pool (resetting hash asynchronously off-path). */
function recycleEngine(wrapper, wasBusy) {
  if (!wrapper || !wrapper.alive || SPARE_COUNT <= 0 || spares.length + warming >= SPARE_COUNT) {
    terminateEngine(wrapper);
    prewarm();
    return;
  }
  if (!wasBusy && !wrapper.dirty && !wrapper.pendingSync && wrapper.warm) {
    spares.push(wrapper);
    return;
  }
  warming++;
  let buf = '';
  let settled = false;
  const finish = (ok) => {
    if (settled) return;
    settled = true;
    clearTimeout(timer);
    warming--;
    wrapper.proc.stdout.off('data', onData);
    wrapper.proc.off('error', onFail);
    wrapper.proc.off('exit', onFail);
    if (ok && wrapper.alive && spares.length < SPARE_COUNT) {
      wrapper.warm = true;
      wrapper.dirty = false;
      wrapper.pendingSync = false;
      spares.push(wrapper);
    } else {
      terminateEngine(wrapper);
      prewarm();
    }
  };
  const onFail = () => finish(false);
  const onData = (chunk) => {
    buf += chunk;
    if (buf.includes('readyok')) finish(true);
  };
  const timer = setTimeout(() => finish(false), RECYCLE_TIMEOUT_MS);
  wrapper.proc.on('error', onFail);
  wrapper.proc.on('exit', onFail);
  wrapper.proc.stdout.on('data', onData);
  try {
    wrapper.proc.stdin.write((wasBusy ? 'stop\n' : '') + (wrapper.dirty ? 'ucinewgame\n' : '') + 'isready\n');
  } catch {
    finish(false);
  }
}

function parseSetOption(line) {
  const m = /^setoption\s+name\s+(Threads|Hash|MultiPV)\s+value\s+(\d+)$/i.exec(line.trim());
  if (!m) return null;
  return { name: m[1].toLowerCase(), value: Number(m[2]) };
}

function parseGoNodes(line) {
  const m = /^go\s+nodes\s+(\d+)$/.exec(line.trim());
  if (!m) return 0;
  const nodes = Number(m[1]);
  return Number.isSafeInteger(nodes) && nodes > 0 ? nodes : 0;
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

/** Extracts multipv index (default 1) and whether an info line is a fail-high/low bound. */
function parseInfoSlot(line) {
  const m = / multipv (\d+)/.exec(line);
  const pv = m ? Number(m[1]) : 1;
  const bound = line.includes(' lowerbound') || line.includes(' upperbound');
  return { pv, bound };
}

function buildCompactPayload(exactLines, anyLines, multiPv, bestmoveLine) {
  let out = '';
  const limit = Math.max(1, multiPv);
  for (let pv = 1; pv <= limit; pv++) {
    const info = exactLines[pv] || anyLines[pv];
    if (info) out += info;
  }
  return out + bestmoveLine;
}

const uciServer = net.createServer((socket) => {
  const remote = `${socket.remoteAddress}:${socket.remotePort}`;
  console.log(`[tcp] ${remote} connected, waiting for auth`);
  socket.setEncoding('utf8');
  socket.setNoDelay(true);
  socket.write(`sf-bridge 1 cores ${CORES} batch 1\n`);

  let authed = false;
  let wrapper = null;
  let warmBannerPending = false;
  let buffer = '';
  let closing = false;
  let busy = false;
  let stopped = false;

  // Tracks current search state for output compaction & LRU caching.
  let lastPosition = null;
  let freshGame = false;
  let compactSearch = false; // true for node-bounded review searches (go nodes / batch)
  let activeCacheKey = null;
  let exactLines = [];
  let anyLines = [];
  let batchNodes = 0;
  let batchQueue = [];

  let stdoutHandler = null;
  let exitHandler = null;
  let errorHandler = null;

  const authTimer = setTimeout(() => {
    if (!authed) {
      console.log(`[tcp] ${remote} did not authenticate in 10 s`);
      socket.destroy();
    }
  }, AUTH_TIMEOUT_MS);

  const resetSearchState = () => {
    busy = false;
    stopped = false;
    compactSearch = false;
    activeCacheKey = null;
    exactLines = [];
    anyLines = [];
  };

  const feedNextBatch = () => {
    while (wrapper && wrapper.alive && batchQueue.length > 0) {
      const pos = batchQueue.shift();
      lastPosition = pos;
      const key = `${pos}\t${batchNodes}\t${wrapper.multiPv}`;
      const cached = cacheGet(key);
      if (cached) {
        if (!socket.destroyed && socket.writable) socket.write(cached);
        continue;
      }
      busy = true;
      stopped = false;
      compactSearch = true;
      activeCacheKey = key;
      exactLines = [];
      anyLines = [];
      wrapper.dirty = true;
      wrapper.pendingSync = true;
      wrapper.proc.stdin.write(`${pos}\ngo nodes ${batchNodes}\n`);
      return;
    }
  };

  const attachEngine = () => {
    const spare = spares.pop();
    wrapper = spare || createEngineWrapper();
    warmBannerPending = Boolean(wrapper.warm && cachedBanner);
    prewarm();

    let out = '';
    stdoutHandler = (chunk) => {
      out += chunk;
      let idx;
      while ((idx = out.indexOf('\n')) >= 0) {
        const line = out.slice(0, idx + 1);
        out = out.slice(idx + 1);

        if (line.startsWith('readyok')) {
          if (wrapper) wrapper.pendingSync = false;
          if (!socket.destroyed && socket.writable) socket.write(line);
          continue;
        }

        if (busy) {
          if (line.startsWith('bestmove')) {
            const payload = compactSearch
              ? buildCompactPayload(exactLines, anyLines, wrapper ? wrapper.multiPv : 1, line)
              : line;
            if (compactSearch && activeCacheKey && !stopped) {
              cacheSet(activeCacheKey, payload);
            }
            if (wrapper) wrapper.pendingSync = false;
            resetSearchState();
            if (!socket.destroyed && socket.writable) socket.write(payload);
            if (batchQueue.length > 0) feedNextBatch();
            continue;
          }
          if (line.startsWith('info ')) {
            // Engine.java discards info string / currmove / lines without " score ".
            if (line.startsWith('info string') || !line.includes(' score ')) continue;
            if (compactSearch) {
              const { pv, bound } = parseInfoSlot(line);
              if (pv >= 1 && pv <= (wrapper ? wrapper.multiPv : 1)) {
                anyLines[pv] = line;
                if (!bound) exactLines[pv] = line;
              }
              continue;
            }
          }
        }

        if (!socket.destroyed && socket.writable) socket.write(line);
      }
    };

    errorHandler = (err) => {
      console.error(`[engine] ${remote}: ${err.code || err.message}`);
      detachEngine(false);
      if (!socket.destroyed && socket.writable) {
        socket.write(`info string bridge: cannot start stockfish (${err.code || 'error'})\n`);
        socket.end();
      }
    };

    exitHandler = (code) => {
      detachEngine(false);
      if (!socket.destroyed && socket.writable) {
        socket.write(`info string bridge: stockfish exited (code ${code})\n`);
        socket.end();
      }
    };

    wrapper.proc.stdout.on('data', stdoutHandler);
    wrapper.proc.on('error', errorHandler);
    wrapper.proc.on('exit', exitHandler);
  };

  const detachEngine = (recycle) => {
    const current = wrapper;
    wrapper = null;
    const wasBusy = busy;
    batchQueue = [];
    resetSearchState();
    if (!current) return;
    if (stdoutHandler) current.proc.stdout.off('data', stdoutHandler);
    if (errorHandler) current.proc.off('error', errorHandler);
    if (exitHandler) current.proc.off('exit', exitHandler);
    stdoutHandler = errorHandler = exitHandler = null;
    if (recycle && current.alive) recycleEngine(current, wasBusy);
    else {
      terminateEngine(current);
      prewarm();
    }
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
          attachEngine();
        } else {
          socket.write('auth fail\n');
          socket.end();
          console.log(`[tcp] ${remote} — wrong token`);
        }
        continue;
      }
      if (!wrapper || !wrapper.alive) continue;

      if (warmBannerPending && line === 'uci') {
        warmBannerPending = false;
        if (!socket.destroyed && socket.writable) socket.write(cachedBanner);
        continue;
      }

      if (line === 'isready') {
        if (!busy && !wrapper.pendingSync && wrapper.warm) {
          if (!socket.destroyed && socket.writable) socket.write('readyok\n');
        } else {
          wrapper.proc.stdin.write('isready\n');
        }
        continue;
      }

      if (line === 'ucinewgame') {
        freshGame = true;
        if (wrapper.dirty) {
          wrapper.dirty = false;
          wrapper.pendingSync = true;
          wrapper.proc.stdin.write('ucinewgame\n');
        }
        continue;
      }

      if (line.startsWith('setoption ')) {
        const opt = parseSetOption(line);
        if (opt) {
          if (opt.name === 'threads') {
            if (wrapper.threads === opt.value) continue;
            wrapper.threads = opt.value;
          } else if (opt.name === 'hash') {
            if (wrapper.hash === opt.value) continue;
            wrapper.hash = opt.value;
          } else if (opt.name === 'multipv') {
            if (wrapper.multiPv === opt.value) continue;
            wrapper.multiPv = opt.value;
          }
        }
        wrapper.pendingSync = true;
        wrapper.proc.stdin.write(line + '\n');
        continue;
      }

      if (line.startsWith('position ')) {
        lastPosition = line;
        // Defer writing position until go arrives so cache hits never touch Stockfish stdin.
        continue;
      }

      if (line.startsWith('batch ')) {
        freshGame = false;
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

      if (line.startsWith('go ')) {
        // Explicit ucinewgame before a standalone go (e.g. BridgeBenchmark) must measure Stockfish, not RAM cache.
        const skipCache = freshGame;
        freshGame = false;
        const nodes = parseGoNodes(line);
        if (nodes > 0 && lastPosition) {
          const key = skipCache ? null : `${lastPosition}\t${nodes}\t${wrapper.multiPv}`;
          const cached = key ? cacheGet(key) : null;
          if (cached) {
            if (!socket.destroyed && socket.writable) socket.write(cached);
            continue;
          }
          busy = true;
          stopped = false;
          compactSearch = true;
          activeCacheKey = key;
          exactLines = [];
          anyLines = [];
          wrapper.dirty = true;
          wrapper.pendingSync = true;
          wrapper.proc.stdin.write(`${lastPosition}\n${line}\n`);
          continue;
        }
        // Live analysis (go depth / go infinite / go movetime): stream score lines without caching.
        busy = true;
        stopped = false;
        compactSearch = false;
        activeCacheKey = null;
        wrapper.dirty = true;
        wrapper.pendingSync = true;
        if (lastPosition) wrapper.proc.stdin.write(`${lastPosition}\n`);
        wrapper.proc.stdin.write(`${line}\n`);
        continue;
      }

      if (line === 'stop') {
        stopped = true;
        batchQueue = [];
        if (busy) wrapper.proc.stdin.write('stop\n');
        continue;
      }

      if (line === 'quit') {
        // Client is done cleanly; recycle the warm engine instead of killing it.
        shutdown(true);
        socket.end();
        return;
      }

      wrapper.proc.stdin.write(line + '\n');
    }
  });

  const shutdown = (cleanQuit = false) => {
    if (closing) return;
    closing = true;
    clearTimeout(authTimer);
    // Recycle healthy engines both on clean quit and normal client disconnect.
    detachEngine(true);
    console.log(`[tcp] ${remote} disconnected${cleanQuit ? ' (recycled)' : ''}`);
  };

  socket.on('close', () => shutdown(false));
  socket.on('error', () => shutdown(false));
});

uciServer.listen(TCP_PORT, () => {
  const addresses = [];
  for (const name of Object.keys(os.networkInterfaces())) {
    for (const iface of os.networkInterfaces()[name] || []) {
      if (iface.family === 'IPv4' && !iface.internal) addresses.push(iface.address);
    }
  }
  console.log(`sf-bridge: UCI over TCP on port ${TCP_PORT} (batch 1, cache=${CACHE_MAX})`);
  if (IS_PANEL) {
    console.log(`  panel address:   <node IP>:${TCP_PORT}`);
  } else {
    for (const address of addresses) {
      console.log(`  on your network: ${address}:${TCP_PORT}  (the address the phone wants)`);
    }
  }
  console.log(`  engine:          ${SF_PATH}`);
  console.log(`  cores:           ${CORES}${process.env.SF_CORES ? ' (SF_CORES)' : IS_PANEL ? ' (capped at 8)' : ''}`);
  console.log(`  spares:          ${SPARE_COUNT} (pre-configured ${DEFAULT_THREADS}t / ${DEFAULT_HASH_MB}MB / MultiPV ${DEFAULT_MULTIPV})`);
  console.log(`  token:           ${TOKEN.slice(0, 8)}...${TOKEN.slice(-6)}   (whole one in ${TOKEN_FILE})`);
  console.log('Waiting for the phone. Ctrl+C to stop.');
  prewarm();
});

function gracefulExit() {
  uciServer.close();
  while (spares.length > 0) terminateEngine(spares.pop());
  process.exit(0);
}
process.on('SIGINT', gracefulExit);
process.on('SIGTERM', gracefulExit);
