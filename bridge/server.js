/**
 * sf-bridge v1.3.0 — maximum-performance Stockfish UCI over TCP bridge for Showshin's Patches.
 * Runs on any PC (LAN Wi-Fi) or remote Node.js host (Pterodactyl / Altare / VPS) with zero
 * external dependencies and zero OS tuning.
 *
 * Protocol:
 *   server: sf-bridge 1 cores 6 batch 1
 *   client: auth <token>
 *   server: auth ok                        (or "auth fail", then connection closes)
 *   ... plain UCI lines in both directions, plus optional WAN batch command:
 *   client: batch <nodes>\t<position 1>\t<position 2>...
 *
 * Host-only optimizations:
 *   1. Pre-warmed & recycled engine pool (SF_SPARES) with NNUE, default Threads, Hash=64MB, and
 *      MultiPV=2 already applied so reviews start with near-zero spawn overhead.
 *   2. Option & ucinewgame deduplication + instant warm uci/isready replies with strict ordering.
 *   3. Server-side Lichess Cloud Eval background opening prefetch (SF_CLOUD_EVAL=1): parses the
 *      game's move list from the first chunk and fetches depth 40-65 opening evals from ply 0
 *      forward while Stockfish searches endgames (0% CPU, stop-on-first-404, 65s 429 cooldown).
 *   4. In-memory LRU cache + debounced atomic disk cache (SF_CACHE_MAX / SF_CACHE_FILE): serves
 *      Cloud Eval openings (for any node budget), Fishnet's ~17% chunk-overlap duplicates, and
 *      repeated games in <0.1ms — persisted across host restarts/hibernation.
 *   5. Speculative inter-chunk lookahead (SF_SPECULATE=1): immediately starts searching the next
 *      backward ply during the ~40ms network RTT gap between chunks and promotes it seamlessly
 *      when the next batch arrives (cleanly aborts on mismatch/stop/quit).
 *   6. Review UCI output compaction: collapses node-bounded review searches (go nodes / batch)
 *      to only the final exact (or fallback bound) info per MultiPV slot + bestmove in 1 write.
 *
 * Environment (all optional):
 *   SERVER_PORT / PORT / TCP_PORT   port to listen on (default 7892; panels inject SERVER_PORT)
 *   SF_PATH                         explicit path to stockfish binary
 *   SF_CORES                        cores advertised in greeting (default: host cores; capped at 8 on panels)
 *   SF_SPARES                       warm spare Stockfish processes (default: 2 if >=8 cores else 1; 0 disables)
 *   SF_CACHE_MAX                    max cached evaluations in RAM & disk (default 4096; 0 disables)
 *   SF_CACHE_FILE                   disk cache path (default: cache.json next to server.js; "off" disables)
 *   SF_CLOUD_EVAL                   1 enables Lichess Cloud Eval opening prefetch (default 1; 0 disables)
 *   SF_SPECULATE                    1 enables inter-chunk speculative lookahead (default 1; 0 disables)
 */

'use strict';

const { spawn } = require('child_process');
const crypto = require('crypto');
const fs = require('fs');
const net = require('net');
const os = require('os');
const path = require('path');

const START_FEN = 'rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1';
const IS_PANEL = Boolean(process.env.SERVER_PORT || process.env.PORT);
const TCP_PORT = Number(process.env.SERVER_PORT || process.env.PORT || process.env.TCP_PORT || 7892);
const TOKEN_FILE = path.join(__dirname, 'token.txt');
const AUTH_TIMEOUT_MS = 10_000;
const RECYCLE_TIMEOUT_MS = 5_000;
const MAX_BATCH_POSITIONS = 16;
const MAX_BATCH_NODES = 100_000_000;
const CACHE_MAX = Math.max(0, Number(process.env.SF_CACHE_MAX ?? 4096));
const CACHE_FILE = process.env.SF_CACHE_FILE === 'off'
  ? null
  : (process.env.SF_CACHE_FILE || path.join(__dirname, 'cache.json'));
const CLOUD_EVAL_ENABLED = process.env.SF_CLOUD_EVAL !== '0' && typeof fetch === 'function';
const CLOUD_MIN_DEPTH = 20;
const CLOUD_TIMEOUT_MS = 3_000;
const CLOUD_COOLDOWN_MS = 65_000;
const SPECULATE_ENABLED = process.env.SF_SPECULATE !== '0';

const CORES = (() => {
  const fixed = Number(process.env.SF_CORES || 0);
  if (fixed > 0) return fixed;
  const seen = typeof os.availableParallelism === 'function' ? os.availableParallelism() : os.cpus().length;
  return IS_PANEL ? Math.max(1, Math.min(seen, 8)) : Math.max(1, seen);
})();

const SPARE_COUNT = Math.max(0, Number(process.env.SF_SPARES ?? (CORES >= 8 ? 2 : 1)));
const DEFAULT_THREADS = CORES >= 8 ? Math.ceil(Math.min(32, CORES) / 2) : Math.min(32, CORES);
const DEFAULT_HASH_MB = 64;
const DEFAULT_MULTIPV = 2;

// ---------------------------------------------------------------------------
// Minimal verified UCI -> FEN stepper + Lichess Cloud Eval helpers
// ---------------------------------------------------------------------------

function createBoardFromStart() {
  const board = new Array(64).fill('');
  const back = ['r', 'n', 'b', 'q', 'k', 'b', 'n', 'r'];
  for (let f = 0; f < 8; f++) {
    board[f] = back[f].toUpperCase();
    board[8 + f] = 'P';
    board[48 + f] = 'p';
    board[56 + f] = back[f];
  }
  return { board, turn: 'w', castling: 'KQkq', ep: '-', halfmove: 0, fullmove: 1 };
}

function sqIndex(uci, off) {
  const f = uci.charCodeAt(off) - 97;
  const r = uci.charCodeAt(off + 1) - 49;
  return (f >= 0 && f < 8 && r >= 0 && r < 8) ? r * 8 + f : -1;
}

function sqName(idx) {
  return String.fromCharCode(97 + (idx & 7)) + String.fromCharCode(49 + (idx >> 3));
}

function boardToFen(st) {
  let placement = '';
  for (let r = 7; r >= 0; r--) {
    let empty = 0;
    for (let f = 0; f < 8; f++) {
      const p = st.board[r * 8 + f];
      if (!p) {
        empty++;
      } else {
        if (empty) { placement += empty; empty = 0; }
        placement += p;
      }
    }
    if (empty) placement += empty;
    if (r > 0) placement += '/';
  }
  return `${placement} ${st.turn} ${st.castling || '-'} ${st.ep} ${st.halfmove} ${st.fullmove}`;
}

function stripCastling(castling, chars) {
  let out = '';
  for (let i = 0; i < castling.length; i++) {
    if (!chars.includes(castling[i])) out += castling[i];
  }
  return out;
}

function applyUciMove(st, uci) {
  if (!uci || uci.length < 4) return false;
  const from = sqIndex(uci, 0);
  const to = sqIndex(uci, 2);
  if (from < 0 || to < 0) return false;
  let piece = st.board[from];
  if (!piece) return false;
  const target = st.board[to];
  const isPawn = piece === 'P' || piece === 'p';
  const fromFile = from & 7, fromRank = from >> 3;
  const toFile = to & 7, toRank = to >> 3;

  st.board[from] = '';

  // En passant capture
  if (isPawn && fromFile !== toFile && !target) {
    const capSq = fromRank * 8 + toFile;
    st.board[capSq] = '';
  }

  // Castling rook move (supports both standard e1g1 and Chess960 e1h1 inputs)
  let dest = to;
  if (piece === 'K' && from === 4) {
    if (to === 6 || to === 7) { st.board[7] = ''; st.board[5] = 'R'; dest = 6; }
    else if (to === 2 || to === 0) { st.board[0] = ''; st.board[3] = 'R'; dest = 2; }
  } else if (piece === 'k' && from === 60) {
    if (to === 62 || to === 63) { st.board[63] = ''; st.board[61] = 'r'; dest = 62; }
    else if (to === 58 || to === 56) { st.board[56] = ''; st.board[59] = 'r'; dest = 58; }
  }

  // Promotion
  if (isPawn && uci.length >= 5) {
    const promo = uci[4].toLowerCase();
    piece = piece === 'P' ? promo.toUpperCase() : promo;
  }

  st.board[dest] = piece;

  // Castling rights updates
  if (from === 4) st.castling = stripCastling(st.castling, 'KQ');
  if (from === 60) st.castling = stripCastling(st.castling, 'kq');
  if (from === 7 || dest === 7) st.castling = stripCastling(st.castling, 'K');
  if (from === 0 || dest === 0) st.castling = stripCastling(st.castling, 'Q');
  if (from === 63 || dest === 63) st.castling = stripCastling(st.castling, 'k');
  if (from === 56 || dest === 56) st.castling = stripCastling(st.castling, 'q');

  // En passant target square
  st.ep = '-';
  if (isPawn && Math.abs(toRank - fromRank) === 2) {
    st.ep = sqName(((fromRank + toRank) >> 1) * 8 + fromFile);
  }

  // Clocks & turn
  st.halfmove = (isPawn || target) ? 0 : st.halfmove + 1;
  if (st.turn === 'b') st.fullmove++;
  st.turn = st.turn === 'w' ? 'b' : 'w';
  return true;
}

function normalizeCastlingUci(board, move) {
  if (!move || move.length !== 4) return move;
  const from = sqIndex(move, 0);
  if (from < 0) return move;
  const piece = board[from];
  if (piece === 'K' && from === 4) {
    if (move === 'e1h1') return 'e1g1';
    if (move === 'e1a1') return 'e1c1';
  } else if (piece === 'k' && from === 60) {
    if (move === 'e8h8') return 'e8g8';
    if (move === 'e8a8') return 'e8c8';
  }
  return move;
}

function cloneBoardState(st) {
  return {
    board: st.board.slice(),
    turn: st.turn,
    castling: st.castling,
    ep: st.ep,
    halfmove: st.halfmove,
    fullmove: st.fullmove,
  };
}

/**
 * Converts a Lichess Cloud Eval JSON object into exact UCI info + bestmove lines in side-to-move
 * perspective (Lichess returns White-perspective cp/mate; UCI expects side-to-move perspective).
 */
function formatCloudEvalAsUci(json, boardState, requiredLines) {
  if (!json || typeof json.depth !== 'number' || json.depth < CLOUD_MIN_DEPTH) return null;
  if (!Array.isArray(json.pvs) || json.pvs.length < requiredLines) return null;
  const sign = boardState.turn === 'w' ? 1 : -1;
  const depth = json.depth;
  const nodes = Number(json.knodes || 0) * 1000;
  let out = '';
  let bestMove = null;

  for (let i = 0; i < requiredLines; i++) {
    const pvObj = json.pvs[i];
    if (!pvObj || typeof pvObj.moves !== 'string') return null;
    const rawMoves = pvObj.moves.trim().split(/\s+/).filter(Boolean);
    if (rawMoves.length === 0) return null;

    // Normalize any Chess960 castling UCI along the full PV
    const tmp = cloneBoardState(boardState);
    const normMoves = [];
    for (const raw of rawMoves) {
      const m = normalizeCastlingUci(tmp.board, raw);
      normMoves.push(m);
      applyUciMove(tmp, m);
    }

    let scorePart;
    if (typeof pvObj.mate === 'number' && pvObj.mate !== 0) {
      scorePart = `mate ${pvObj.mate * sign}`;
    } else if (typeof pvObj.cp === 'number') {
      scorePart = `cp ${pvObj.cp * sign}`;
    } else {
      return null;
    }
    if (i === 0) bestMove = normMoves[0];
    out += `info depth ${depth} seldepth ${depth} multipv ${i + 1} score ${scorePart} nodes ${nodes} pv ${normMoves.join(' ')}\n`;
  }
  if (!bestMove) return null;
  return out + `bestmove ${bestMove}\n`;
}

/**
 * Canonicalizes a UCI position line so "position fen <START_FEN> moves ..." and
 * "position startpos moves ..." share the same cache keys.
 */
function canonicalPosition(posLine) {
  if (!posLine) return '';
  const trimmed = posLine.trim();
  if (trimmed === `position fen ${START_FEN}`) return 'position startpos';
  const startPrefix = `position fen ${START_FEN} moves `;
  if (trimmed.startsWith(startPrefix)) {
    return 'position startpos moves ' + trimmed.slice(startPrefix.length);
  }
  return trimmed;
}

/** Parses a position line into { prefix, moves[] } for standard-start games (null otherwise). */
function parseStandardGamePosition(posLine) {
  const canon = canonicalPosition(posLine);
  if (canon === 'position startpos') return { prefix: 'position startpos', moves: [] };
  if (canon.startsWith('position startpos moves ')) {
    const moves = canon.slice('position startpos moves '.length).trim().split(/\s+/).filter(Boolean);
    return { prefix: 'position startpos', moves };
  }
  return null;
}

function buildCanonicalPosition(moves, ply) {
  return ply <= 0 ? 'position startpos' : 'position startpos moves ' + moves.slice(0, ply).join(' ');
}

// ---------------------------------------------------------------------------
// Persistent LRU cache (cloudCache for any budget + evalCache per node budget)
// ---------------------------------------------------------------------------

const cloudCache = new Map(); // key: `${canonPos}\t${multiPv}` -> UCI payload (depth 20-65)
const evalCache = new Map();  // key: `${canonPos}\t${nodes}\t${multiPv}` -> UCI payload
let cacheDirty = false;
let cacheSaveTimer = null;

function lruGet(map, key) {
  if (CACHE_MAX <= 0) return null;
  const hit = map.get(key);
  if (hit === undefined) return null;
  map.delete(key);
  map.set(key, hit);
  return hit;
}

function lruSet(map, key, val, maxEntries) {
  if (maxEntries <= 0 || !key || !val) return;
  if (map.has(key)) map.delete(key);
  else if (map.size >= maxEntries) {
    const oldest = map.keys().next().value;
    if (oldest !== undefined) map.delete(oldest);
  }
  map.set(key, val);
  scheduleCacheSave();
}

function lookupCachedEval(posLine, nodes, multiPv) {
  if (CACHE_MAX <= 0) return null;
  const canon = canonicalPosition(posLine);
  const cloudHit = lruGet(cloudCache, `${canon}\t${multiPv}`);
  if (cloudHit) return cloudHit;
  return lruGet(evalCache, `${canon}\t${nodes}\t${multiPv}`);
}

function storeEvalCache(posLine, nodes, multiPv, payload) {
  if (CACHE_MAX <= 0 || !payload) return;
  const canon = canonicalPosition(posLine);
  lruSet(evalCache, `${canon}\t${nodes}\t${multiPv}`, payload, CACHE_MAX);
}

function storeCloudCache(canonPos, multiPv, payload) {
  if (CACHE_MAX <= 0 || !payload) return;
  lruSet(cloudCache, `${canonPos}\t${multiPv}`, payload, CACHE_MAX);
}

function loadDiskCache() {
  if (!CACHE_FILE || CACHE_MAX <= 0 || !fs.existsSync(CACHE_FILE)) return;
  try {
    const raw = JSON.parse(fs.readFileSync(CACHE_FILE, 'utf8'));
    if (Array.isArray(raw.cloud)) {
      for (const [k, v] of raw.cloud.slice(-CACHE_MAX)) {
        if (typeof k === 'string' && typeof v === 'string') cloudCache.set(k, v);
      }
    }
    if (Array.isArray(raw.evals)) {
      for (const [k, v] of raw.evals.slice(-CACHE_MAX)) {
        if (typeof k === 'string' && typeof v === 'string') evalCache.set(k, v);
      }
    }
    if (cloudCache.size || evalCache.size) {
      console.log(`[cache] loaded ${cloudCache.size} cloud + ${evalCache.size} eval entries from ${CACHE_FILE}`);
    }
  } catch (err) {
    console.error(`[cache] ignoring unreadable cache file: ${err.message}`);
  }
}

function flushDiskCacheSync() {
  if (!CACHE_FILE || !cacheDirty || CACHE_MAX <= 0) return;
  cacheDirty = false;
  if (cacheSaveTimer) { clearTimeout(cacheSaveTimer); cacheSaveTimer = null; }
  try {
    const tmp = `${CACHE_FILE}.tmp`;
    const data = JSON.stringify({
      cloud: Array.from(cloudCache.entries()),
      evals: Array.from(evalCache.entries()),
    });
    fs.writeFileSync(tmp, data, 'utf8');
    fs.renameSync(tmp, CACHE_FILE);
  } catch (err) {
    console.error(`[cache] save failed: ${err.message}`);
  }
}

function scheduleCacheSave() {
  if (!CACHE_FILE || CACHE_MAX <= 0) return;
  cacheDirty = true;
  if (cacheSaveTimer) return;
  cacheSaveTimer = setTimeout(() => {
    cacheSaveTimer = null;
    flushDiskCacheSync();
  }, 5_000);
  if (typeof cacheSaveTimer.unref === 'function') cacheSaveTimer.unref();
}

// ---------------------------------------------------------------------------
// Sequential Lichess Cloud Eval background opening prefetch (0% host CPU)
// ---------------------------------------------------------------------------

let cloudBlockedUntil = 0;
let activeCloudPrefetch = false;

function startCloudPrefetch(moves, multiPv) {
  if (!CLOUD_EVAL_ENABLED || activeCloudPrefetch || !moves || moves.length === 0) return;
  if (Date.now() < cloudBlockedUntil) return;
  const lines = Math.max(1, multiPv);
  activeCloudPrefetch = true;

  (async () => {
    let hits = 0;
    try {
      const st = createBoardFromStart();
      for (let ply = 0; ply <= moves.length; ply++) {
        if (Date.now() < cloudBlockedUntil) break;
        const canon = buildCanonicalPosition(moves, ply);
        if (!cloudCache.has(`${canon}\t${lines}`)) {
          const fen = boardToFen(st);
          const url = `https://lichess.org/api/cloud-eval?fen=${encodeURIComponent(fen)}&multiPv=${lines}`;
          const ctrl = new AbortController();
          const timer = setTimeout(() => ctrl.abort(), CLOUD_TIMEOUT_MS);
          let res;
          try {
            res = await fetch(url, {
              signal: ctrl.signal,
              headers: { Accept: 'application/json', 'User-Agent': "Showshin's Patches" },
            });
          } finally {
            clearTimeout(timer);
          }
          if (res.status === 429) {
            cloudBlockedUntil = Date.now() + CLOUD_COOLDOWN_MS;
            console.log('[cloud] rate-limited (429); cooling down for 65s');
            break;
          }
          if (!res.ok) break; // Stop immediately on first 404 (out of opening theory)
          const json = await res.json();
          const uciPayload = formatCloudEvalAsUci(json, st, lines);
          if (!uciPayload) break;
          storeCloudCache(canon, lines, uciPayload);
          hits++;
        }
        if (ply < moves.length && !applyUciMove(st, moves[ply])) break;
      }
      if (hits > 0) console.log(`[cloud] prefetched ${hits} opening plies (multiPv=${lines})`);
    } catch {
      // Offline or transient timeout: stop quietly without affecting Stockfish.
    } finally {
      activeCloudPrefetch = false;
    }
  })();
}

// ---------------------------------------------------------------------------
// UCI parsing & compaction helpers
// ---------------------------------------------------------------------------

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

// Allow unit self-checks to import helpers without starting the TCP listener.
if (process.env.SF_BRIDGE_NO_LISTEN === '1') {
  module.exports = {
    START_FEN,
    createBoardFromStart,
    applyUciMove,
    boardToFen,
    formatCloudEvalAsUci,
    canonicalPosition,
    parseStandardGamePosition,
    buildCanonicalPosition,
    buildCompactPayload,
    parseInfoSlot,
    parseBatch,
  };
  return;
}

// ---------------------------------------------------------------------------
// Stockfish binary resolution, token auth, and warm recycled engine pool
// ---------------------------------------------------------------------------

function resolveStockfish() {
  if (process.env.SF_PATH) return process.env.SF_PATH;
  const candidates = process.platform === 'win32'
    ? [
        path.join(__dirname, 'stockfish.exe'),
        path.join(__dirname, 'stockfish', 'stockfish.exe'),
      ]
    : [
        path.join(__dirname, 'stockfish', 'stockfish-linux-x86-64-universal'),
        path.join(__dirname, 'stockfish', 'stockfish-linux-arm64-universal'),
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
loadDiskCache();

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

// ---------------------------------------------------------------------------
// TCP server with Cloud Eval trigger + Speculative Inter-Chunk Lookahead
// ---------------------------------------------------------------------------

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

  // Active search state (client or speculative)
  let busy = false;
  let stopped = false;
  let compactSearch = false;
  let activePos = null;
  let activeNodes = 0;
  let exactLines = [];
  let anyLines = [];

  // Speculative inter-chunk lookahead state
  let speculative = false;
  let abortingSpec = false;
  let deferredLines = [];

  // Game move list tracked from the client's first long position for Cloud Eval + lookahead
  let trackedMoves = null;
  let cloudStartedForGame = false;
  let lastBatchNodes = 0;
  let lastBatchMinPly = -1;

  let lastPosition = null;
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
    speculative = false;
    compactSearch = false;
    activePos = null;
    activeNodes = 0;
    exactLines = [];
    anyLines = [];
  };

  const trackGameFromPosition = (posLine) => {
    const parsed = parseStandardGamePosition(posLine);
    if (!parsed) return -1;
    if (!trackedMoves || parsed.moves.length > trackedMoves.length) {
      trackedMoves = parsed.moves;
      cloudStartedForGame = false;
    }
    if (!cloudStartedForGame && trackedMoves.length >= 6 && wrapper) {
      cloudStartedForGame = true;
      startCloudPrefetch(trackedMoves, wrapper.multiPv);
    }
    return parsed.moves.length;
  };

  const maybeStartSpeculative = () => {
    if (!SPECULATE_ENABLED || !wrapper || !wrapper.alive || busy || batchQueue.length > 0) return;
    if (!trackedMoves || lastBatchNodes <= 0 || lastBatchMinPly <= 0) return;
    const nextPly = lastBatchMinPly - 1;
    if (nextPly < 0 || nextPly > trackedMoves.length) return;
    const nextPos = buildCanonicalPosition(trackedMoves, nextPly);
    if (lookupCachedEval(nextPos, lastBatchNodes, wrapper.multiPv)) return;

    // Clear TT just as FishnetSearch's next chunk would, then search nextPly during the RTT gap.
    busy = true;
    speculative = true;
    stopped = false;
    compactSearch = true;
    activePos = nextPos;
    activeNodes = lastBatchNodes;
    exactLines = [];
    anyLines = [];
    const clearCmd = wrapper.dirty ? 'ucinewgame\n' : '';
    wrapper.dirty = true;
    wrapper.pendingSync = true;
    wrapper.proc.stdin.write(`${clearCmd}${nextPos}\ngo nodes ${lastBatchNodes}\n`);
  };

  const feedNextBatch = () => {
    while (wrapper && wrapper.alive && batchQueue.length > 0) {
      const pos = batchQueue.shift();
      lastPosition = pos;
      const ply = trackGameFromPosition(pos);
      if (ply >= 0 && (lastBatchMinPly < 0 || ply < lastBatchMinPly)) {
        lastBatchMinPly = ply;
      }

      const cached = lookupCachedEval(pos, batchNodes, wrapper.multiPv);
      if (cached) {
        if (!socket.destroyed && socket.writable) socket.write(cached);
        continue;
      }

      // If a speculative search is already running for this exact position + nodes, promote it!
      if (busy && speculative && activeNodes === batchNodes
        && canonicalPosition(activePos) === canonicalPosition(pos)) {
        speculative = false;
        return;
      }

      // If a non-matching speculative search is running, abort it and re-queue this position.
      if (busy && speculative) {
        batchQueue.unshift(pos);
        abortSpeculative();
        return;
      }

      busy = true;
      speculative = false;
      stopped = false;
      compactSearch = true;
      activePos = pos;
      activeNodes = batchNodes;
      exactLines = [];
      anyLines = [];
      wrapper.dirty = true;
      wrapper.pendingSync = true;
      wrapper.proc.stdin.write(`${pos}\ngo nodes ${batchNodes}\n`);
      return;
    }
    if (!busy && batchQueue.length === 0 && lastBatchNodes > 0) {
      maybeStartSpeculative();
    }
  };

  const abortSpeculative = () => {
    if (!busy || !speculative || abortingSpec) return;
    abortingSpec = true;
    stopped = true;
    if (wrapper && wrapper.alive) {
      try { wrapper.proc.stdin.write('stop\n'); } catch { /* ignore */ }
    }
  };

  const handleClientLine = (line) => {
    if (!wrapper || !wrapper.alive) return;

    if (abortingSpec) {
      deferredLines.push(line);
      return;
    }

    if (warmBannerPending && line === 'uci') {
      warmBannerPending = false;
      if (!socket.destroyed && socket.writable) socket.write(cachedBanner);
      return;
    }

    if (line === 'isready') {
      if (busy && speculative) {
        deferredLines.push(line);
        abortSpeculative();
        return;
      }
      if (!busy && !wrapper.pendingSync && wrapper.warm) {
        if (!socket.destroyed && socket.writable) socket.write('readyok\n');
      } else {
        wrapper.proc.stdin.write('isready\n');
      }
      return;
    }

    if (line === 'ucinewgame') {
      // If speculative search is running, hold ucinewgame: if the next batch promotes it, the
      // speculative search already ran ucinewgame; if it mismatches, we clear after abort.
      if (busy && speculative) return;
      if (wrapper.dirty) {
        wrapper.dirty = false;
        wrapper.pendingSync = true;
        wrapper.proc.stdin.write('ucinewgame\n');
      }
      return;
    }

    if (line.startsWith('setoption ')) {
      const opt = parseSetOption(line);
      if (opt) {
        if (opt.name === 'threads' && wrapper.threads === opt.value) return;
        if (opt.name === 'hash' && wrapper.hash === opt.value) return;
        if (opt.name === 'multipv' && wrapper.multiPv === opt.value) return;
      }
      if (busy && speculative) {
        deferredLines.push(line);
        abortSpeculative();
        return;
      }
      if (opt) {
        if (opt.name === 'threads') wrapper.threads = opt.value;
        else if (opt.name === 'hash') wrapper.hash = opt.value;
        else if (opt.name === 'multipv') wrapper.multiPv = opt.value;
      }
      wrapper.pendingSync = true;
      wrapper.proc.stdin.write(line + '\n');
      return;
    }

    if (line.startsWith('position ')) {
      lastPosition = line;
      trackGameFromPosition(line);
      return;
    }

    if (line.startsWith('batch ')) {
      const parsed = parseBatch(line);
      if (!parsed) {
        socket.write('info string bridge: invalid batch command\n');
        return;
      }
      batchNodes = parsed.nodes;
      lastBatchNodes = parsed.nodes;
      lastBatchMinPly = -1;
      batchQueue = parsed.positions;
      feedNextBatch();
      return;
    }

    if (line.startsWith('go ')) {
      const nodes = parseGoNodes(line);
      if (nodes > 0 && lastPosition) {
        const cached = lookupCachedEval(lastPosition, nodes, wrapper.multiPv);
        if (cached) {
          if (!socket.destroyed && socket.writable) socket.write(cached);
          return;
        }
        if (busy && speculative) {
          if (activeNodes === nodes && canonicalPosition(activePos) === canonicalPosition(lastPosition)) {
            speculative = false;
            return;
          }
          deferredLines.push(line);
          abortSpeculative();
          return;
        }
        busy = true;
        speculative = false;
        stopped = false;
        compactSearch = true;
        activePos = lastPosition;
        activeNodes = nodes;
        exactLines = [];
        anyLines = [];
        wrapper.dirty = true;
        wrapper.pendingSync = true;
        wrapper.proc.stdin.write(`${lastPosition}\n${line}\n`);
        return;
      }
      if (busy && speculative) {
        deferredLines.push(line);
        abortSpeculative();
        return;
      }
      busy = true;
      speculative = false;
      stopped = false;
      compactSearch = false;
      activePos = null;
      activeNodes = 0;
      wrapper.dirty = true;
      wrapper.pendingSync = true;
      if (lastPosition) wrapper.proc.stdin.write(`${lastPosition}\n`);
      wrapper.proc.stdin.write(`${line}\n`);
      return;
    }

    if (line === 'stop') {
      stopped = true;
      batchQueue = [];
      if (busy) wrapper.proc.stdin.write('stop\n');
      return;
    }

    if (line === 'quit') {
      shutdown(true);
      socket.end();
      return;
    }

    if (busy && speculative) {
      deferredLines.push(line);
      abortSpeculative();
      return;
    }
    wrapper.proc.stdin.write(line + '\n');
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
            const wasSpec = speculative;
            const wasAborted = abortingSpec || stopped;
            const payload = compactSearch
              ? buildCompactPayload(exactLines, anyLines, wrapper ? wrapper.multiPv : 1, line)
              : line;
            if (compactSearch && activePos && activeNodes > 0 && !wasAborted && wrapper) {
              storeEvalCache(activePos, activeNodes, wrapper.multiPv, payload);
            }
            if (wrapper) wrapper.pendingSync = false;
            abortingSpec = false;
            resetSearchState();

            if (!wasSpec) {
              if (!socket.destroyed && socket.writable) socket.write(payload);
              if (batchQueue.length > 0) {
                feedNextBatch();
              } else if (!wasAborted) {
                maybeStartSpeculative();
              }
            } else {
              // Speculative search finished (either completed into cache or aborted on mismatch).
              if (deferredLines.length > 0) {
                const replay = deferredLines;
                deferredLines = [];
                for (const l of replay) handleClientLine(l);
              }
              if (!busy && batchQueue.length > 0) {
                feedNextBatch();
              }
            }
            continue;
          }
          if (line.startsWith('info ')) {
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

        if (!speculative && !socket.destroyed && socket.writable) socket.write(line);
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
    deferredLines = [];
    abortingSpec = false;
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
      handleClientLine(line);
    }
  });

  const shutdown = (cleanQuit = false) => {
    if (closing) return;
    closing = true;
    clearTimeout(authTimer);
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
  console.log(`sf-bridge v1.3.0: UCI over TCP on port ${TCP_PORT} (batch 1, cache=${CACHE_MAX}, cloud=${CLOUD_EVAL_ENABLED ? 'on' : 'off'}, spec=${SPECULATE_ENABLED ? 'on' : 'off'})`);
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
  flushDiskCacheSync();
  uciServer.close();
  while (spares.length > 0) terminateEngine(spares.pop());
  process.exit(0);
}
process.on('SIGINT', gracefulExit);
process.on('SIGTERM', gracefulExit);
