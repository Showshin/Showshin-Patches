package app.showshin.extension.chesscom.train;

import android.content.Context;
import android.os.Process;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import app.showshin.extension.chesscom.Utils;
import app.showshin.extension.chesscom.gamereview.BoardUtil;
import app.showshin.extension.chesscom.gamereview.GameReview;
import app.showshin.extension.chesscom.gamereview.LichessMath;
import app.showshin.extension.chesscom.gamereview.MistakeBook;
import app.showshin.extension.chesscom.lichesspuzzle.San;
import app.showshin.extension.chesscom.misc.Network;
import app.showshin.extension.chesscom.settings.Strings;
import app.showshin.extension.chesscom.stockfish.Engine;

/**
 * Background harvester that fetches up to the user's last 50 standard Chess.com games (looking
 * back up to 12 archive months) and runs a 2-stage Stockfish 19 Lite filter across up to 2
 * parallel low-priority workers:
 * 1. Pass 1 (20k nodes, MultiPV=1): quickly finds candidate mistake plies (drop >= 1.15 pawns or mate swing).
 * 2. Pass 2 (50k nodes, MultiPV=2 on candidates only): enforces Lichess/Aimchess uniqueness gap
 *    (>= 1.10 pawns for Blunder/Miss, >= 0.65 for Opening/Endgame/Strategy) so only crisp,
 *    unambiguous positions enter {@link MistakeBook}.
 */
public final class RecentGamesHarvester {
    private static final String START_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
    private static final String DONE_FILE = "morphe_train_harvested.json";
    private static final int MAX_GAMES = 50;
    private static final int MAX_MONTHS = 12;
    private static final int MAX_DONE_HISTORY = 300;
    private static final long PASS1_NODES = 20_000L;
    private static final long PASS2_NODES = 50_000L;
    private static final long MIN_COOLDOWN_MS = 10 * 60_000L;

    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static final class RecentIdsCache {
        final String user;
        final Set<String> ids;

        RecentIdsCache(String user, Set<String> ids) {
            this.user = user;
            this.ids = ids;
        }
    }

    private static final Object DONE_LOCK = new Object();
    private static Set<String> cachedDoneIds;
    private static volatile RecentIdsCache recentIdsCache;
    private static volatile long lastCompletedMs;
    private static final AtomicInteger SCANNED_THIS_RUN = new AtomicInteger(0);
    private static volatile int targetThisRun;
    private static volatile String lastStatus = "";

    private RecentGamesHarvester() {}

    /** Starts a background scan if not already running and cooldown elapsed (unless {@code force}). */
    public static void triggerAsync(Context context, boolean force) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        long now = System.currentTimeMillis();
        if (!force && lastCompletedMs > 0 && now - lastCompletedMs < MIN_COOLDOWN_MS) return;
        if (!RUNNING.compareAndSet(false, true)) return;
        SCANNED_THIS_RUN.set(0);
        targetThisRun = 0;

        Thread t = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            try {
                harvest(app, force);
            } catch (Throwable err) {
                Utils.logError("RecentGamesHarvester failed", err);
            } finally {
                lastCompletedMs = System.currentTimeMillis();
                RUNNING.set(false);
            }
        }, "morphe-train-harvester");
        t.setDaemon(true);
        t.start();
    }

    public static boolean isRunning() {
        return RUNNING.get();
    }

    /** Short status line for Settings → Showshin Train. */
    public static String statusLine(Context context) {
        int mistakes = MistakeBook.countForUser(context);
        int scanned = loadDoneIds(context).size();
        if (RUNNING.get()) {
            return targetThisRun > 0
                ? Strings.t("Scanning recent games (%d/%d)… %d mistakes",
                    SCANNED_THIS_RUN.get(), targetThisRun, mistakes)
                : Strings.t("Fetching recent Chess.com games…");
        }
        if (scanned > 0 || mistakes > 0) {
            return Strings.t("%d games scanned · %d personal mistakes ready", scanned, mistakes);
        }
        return Strings.t(lastStatus.isEmpty() ? "Ready to scan your last 50 games." : lastStatus);
    }

    /** Returns the exact set of game IDs from the user's latest 50-game window (empty if not yet fetched). */
    static Set<String> recentGameIds(Context context) {
        String user = TrainHub.chesscomUsername(context);
        RecentIdsCache cached = recentIdsCache;
        if (cached != null && user.equalsIgnoreCase(cached.user)) return cached.ids;
        android.content.SharedPreferences p = app.showshin.extension.chesscom.Features.preferences();
        if (p == null) return Collections.emptySet();
        String savedUser = p.getString("train_hist_user", "");
        if (!user.isEmpty() && !savedUser.isEmpty() && !user.equalsIgnoreCase(savedUser)) {
            return Collections.emptySet();
        }
        String raw = p.getString("train_hist_ids", "");
        if (raw == null || raw.isEmpty()) return Collections.emptySet();
        Set<String> out = new LinkedHashSet<>();
        for (String id : raw.split(",")) {
            if (!id.isEmpty()) out.add(id);
        }
        Set<String> unmod = Collections.unmodifiableSet(out);
        recentIdsCache = new RecentIdsCache(savedUser.isEmpty() ? user : savedUser, unmod);
        return unmod;
    }

    /** Counts how many games in {@code recentIds} have actually finished Stockfish scanning. */
    static int scannedInWindowCount(Context context, Set<String> recentIds) {
        if (context == null || recentIds == null || recentIds.isEmpty()) return 0;
        Set<String> done = loadDoneIds(context);
        if (done.isEmpty()) return 0;
        int n = 0;
        for (String id : recentIds) {
            if (done.contains(id)) n++;
        }
        return n;
    }

    /** Returns persisted 50-game clock/result summary for the current user: [games, timeoutsLost, timeoutsWon, fastGames]. */
    static int[] gameClockStats(Context context) {
        android.content.SharedPreferences p = app.showshin.extension.chesscom.Features.preferences();
        if (p == null) return new int[]{0, 0, 0, 0};
        String user = TrainHub.chesscomUsername(context);
        String savedUser = p.getString("train_hist_user", "");
        if (!user.isEmpty() && !savedUser.isEmpty() && !user.equalsIgnoreCase(savedUser)) {
            return new int[]{0, 0, 0, 0};
        }
        return new int[]{
            p.getInt("train_hist_games", 0),
            p.getInt("train_hist_timeouts_lost", 0),
            p.getInt("train_hist_timeouts_won", 0),
            p.getInt("train_hist_fast_games", 0),
        };
    }

    private static void saveGameClockStats(List<GameItem> recent, String myUser) {
        android.content.SharedPreferences p = app.showshin.extension.chesscom.Features.preferences();
        if (p == null || recent == null || recent.isEmpty()) return;
        int games = 0, toLost = 0, toWon = 0, fast = 0;
        Set<String> ids = new LinkedHashSet<>();
        StringBuilder idBuf = new StringBuilder();
        for (GameItem g : recent) {
            boolean userWhite = g.whiteUser != null && g.whiteUser.equalsIgnoreCase(myUser);
            boolean userBlack = !userWhite && g.blackUser != null && g.blackUser.equalsIgnoreCase(myUser);
            if (!userWhite && !userBlack) continue;
            games++;
            if (g.gameId != null && !g.gameId.isEmpty() && ids.add(g.gameId)) {
                if (idBuf.length() > 0) idBuf.append(',');
                idBuf.append(g.gameId);
            }
            String myRes = userWhite ? g.whiteResult : g.blackResult;
            String oppRes = userWhite ? g.blackResult : g.whiteResult;
            if ("timeout".equals(myRes)) toLost++;
            if ("timeout".equals(oppRes)) toWon++;
            if ("bullet".equals(g.timeClass) || "blitz".equals(g.timeClass)) fast++;
        }
        if (games > 0) {
            String userStr = myUser == null ? "" : myUser;
            recentIdsCache = new RecentIdsCache(userStr, Collections.unmodifiableSet(ids));
            p.edit()
                .putString("train_hist_user", userStr)
                .putString("train_hist_ids", idBuf.toString())
                .putInt("train_hist_games", games)
                .putInt("train_hist_timeouts_lost", toLost)
                .putInt("train_hist_timeouts_won", toWon)
                .putInt("train_hist_fast_games", fast)
                .apply();
            TrainHub.invalidateRadar();
        }
    }

    public static void clearHistory(Context context) {
        if (context == null) return;
        synchronized (DONE_LOCK) {
            cachedDoneIds = new LinkedHashSet<>();
            new File(context.getFilesDir(), DONE_FILE).delete();
        }
        recentIdsCache = null;
        android.content.SharedPreferences p = app.showshin.extension.chesscom.Features.preferences();
        if (p != null) {
            p.edit()
                .remove("train_hist_user")
                .remove("train_hist_ids")
                .remove("train_hist_games")
                .remove("train_hist_timeouts_lost")
                .remove("train_hist_timeouts_won")
                .remove("train_hist_fast_games")
                .apply();
        }
        TrainHub.invalidateRadar();
        lastCompletedMs = 0L;
        lastStatus = "";
    }

    private static void harvest(Context context, boolean force) throws Exception {
        if (!force && GameReview.isLiveMatch(Utils.topActivity())) return;
        String user = TrainHub.chesscomUsername(context);
        if (user.isEmpty()) {
            lastStatus = "Sign in to Chess.com to scan your games.";
            return;
        }
        MistakeBook.scanSavedReviewsIfNeeded(context);

        List<GameItem> recent = fetchRecentGames(user);
        if (recent.isEmpty()) {
            lastStatus = "No recent Chess.com games found.";
            return;
        }
        saveGameClockStats(recent, user);

        Set<String> done = loadDoneIds(context);
        List<GameItem> todo = new ArrayList<>();
        for (GameItem g : recent) {
            if (!force && done.contains(g.gameId)) continue;
            todo.add(g);
            if (todo.size() >= MAX_GAMES) break;
        }
        if (todo.isEmpty()) {
            Utils.log("RecentGamesHarvester: all " + recent.size() + " recent games already scanned ("
                + MistakeBook.countForUser(context) + " personal mistakes ready)");
            TrainHub.refreshPersonalityIfAttached();
            return;
        }

        SCANNED_THIS_RUN.set(0);
        targetThisRun = todo.size();
        AtomicInteger cursor = new AtomicInteger(0);
        AtomicInteger totalAdded = new AtomicInteger(0);
        int workers = Runtime.getRuntime().availableProcessors() >= 4 && todo.size() >= 4 ? 2 : 1;

        List<Thread> pool = new ArrayList<>(workers);
        for (int w = 0; w < workers; w++) {
            final int workerIdx = w;
            Thread wt = new Thread(() -> {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                Engine engine = new Engine(1, 16, true);
                if (!engine.start(context)) {
                    if (workerIdx == 0) {
                        Utils.log("RecentGamesHarvester: Stockfish not available on device");
                        lastStatus = "Stockfish engine unavailable.";
                    }
                    return;
                }
                try {
                    while (!Thread.currentThread().isInterrupted()) {
                        if (!force && GameReview.isLiveMatch(Utils.topActivity())) break;
                        int idx = cursor.getAndIncrement();
                        if (idx >= todo.size()) break;
                        GameItem g = todo.get(idx);
                        List<MistakeBook.Entry> found = analyzeGame(engine, g, user);
                        if (!found.isEmpty()) {
                            MistakeBook.addHarvested(context, found);
                            totalAdded.addAndGet(found.size());
                        }
                        synchronized (DONE_LOCK) {
                            done.add(g.gameId);
                            saveDoneIds(context, done);
                        }
                        SCANNED_THIS_RUN.incrementAndGet();
                    }
                } finally {
                    engine.quit();
                }
            }, "morphe-train-w" + w);
            wt.setDaemon(true);
            wt.start();
            pool.add(wt);
        }
        for (Thread wt : pool) {
            try { wt.join(); } catch (InterruptedException ignored) { break; }
        }

        Utils.log("RecentGamesHarvester: scanned " + SCANNED_THIS_RUN.get() + " new games ("
            + done.size() + " total) for " + user + ", extracted " + totalAdded.get()
            + " new mistakes (" + MistakeBook.countForUser(context) + " total ready)");
        TrainHub.refreshPersonalityIfAttached();
    }

    private static final class GameItem {
        String gameId;
        String pgn;
        String whiteUser;
        String blackUser;
        int whiteRating;
        int blackRating;
        String whiteResult;
        String blackResult;
        String timeClass;
        String timeControl;
        long endTimeSec;
    }

    private static List<GameItem> fetchRecentGames(String username) {
        List<GameItem> out = new ArrayList<>();
        try {
            String archJson = httpGet("https://api.chess.com/pub/player/"
                + username.toLowerCase(Locale.US) + "/games/archives");
            if (archJson == null) return out;
            JSONArray archives = new JSONObject(archJson).optJSONArray("archives");
            if (archives == null || archives.length() == 0) return out;

            int minMonth = Math.max(0, archives.length() - MAX_MONTHS);
            for (int m = archives.length() - 1; m >= minMonth && out.size() < MAX_GAMES; m--) {
                String url = archives.optString(m);
                if (url == null || url.isEmpty()) continue;
                String monthJson = httpGet(url);
                if (monthJson == null) continue;
                JSONArray games = new JSONObject(monthJson).optJSONArray("games");
                if (games == null) continue;
                for (int i = games.length() - 1; i >= 0 && out.size() < MAX_GAMES; i--) {
                    JSONObject obj = games.optJSONObject(i);
                    if (obj == null) continue;
                    if (!"chess".equals(obj.optString("rules", "chess"))) continue;
                    String pgn = obj.optString("pgn");
                    if (pgn == null || pgn.isEmpty()) continue;
                    if (pgn.contains("[SetUp \"1\"]") || pgn.contains("[FEN ")) continue;
                    JSONObject w = obj.optJSONObject("white");
                    JSONObject b = obj.optJSONObject("black");
                    if (w == null || b == null) continue;
                    GameItem item = new GameItem();
                    item.gameId = extractGameId(obj.optString("url"), obj.optLong("end_time", 0L));
                    item.pgn = pgn;
                    item.whiteUser = w.optString("username");
                    item.blackUser = b.optString("username");
                    item.whiteRating = w.optInt("rating", 0);
                    item.blackRating = b.optInt("rating", 0);
                    item.whiteResult = w.optString("result");
                    item.blackResult = b.optString("result");
                    item.timeClass = obj.optString("time_class", "blitz");
                    item.timeControl = obj.optString("time_control", "");
                    item.endTimeSec = obj.optLong("end_time", 0L);
                    out.add(item);
                }
            }
        } catch (Throwable t) {
            Utils.log("RecentGamesHarvester fetch failed: " + t.getMessage());
        }
        return out;
    }

    private static List<MistakeBook.Entry> analyzeGame(Engine engine, GameItem g, String myUser) {
        List<String> sans = extractSanMoves(g.pgn);
        if (sans.size() < 12) return Collections.emptyList();
        List<String> ucis = San.uci(START_FEN, sans);
        if (ucis.size() < 12) return Collections.emptyList();

        int n = Math.min(ucis.size(), 120);
        String[] fens = new String[n + 1];
        fens[0] = START_FEN;
        for (int i = 0; i < n; i++) {
            fens[i + 1] = BoardUtil.fenAfterMove(fens[i], ucis.get(i));
            if (fens[i + 1] == null) {
                n = i;
                break;
            }
        }
        if (n < 12) return Collections.emptyList();
        String[] trimmedFens = new String[n + 1];
        System.arraycopy(fens, 0, trimmedFens, 0, n + 1);
        int[] div = LichessMath.division(trimmedFens);
        int openEnd = div[0];
        int endStart = div[1];

        boolean userWhite = g.whiteUser != null && g.whiteUser.equalsIgnoreCase(myUser);
        if (!userWhite && (g.blackUser == null || !g.blackUser.equalsIgnoreCase(myUser))) {
            return Collections.emptyList();
        }
        String oppName = userWhite ? g.blackUser : g.whiteUser;
        int oppRating = userWhite ? g.blackRating : g.whiteRating;
        int myRating = userWhite ? g.whiteRating : g.blackRating;
        String myRes = mapResult(userWhite ? g.whiteResult : g.blackResult);

        engine.newGame();
        List<MistakeBook.Entry> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        float sign = userWhite ? 1f : -1f;

        for (int i = 4; i < n; i++) {
            boolean moveWhite = (i % 2 == 0);
            if (moveWhite != userWhite) continue;

            char[] boardBefore = BoardUtil.parseBoard(trimmedFens[i]);
            if (boardBefore == null) continue;
            String playedUci = BoardUtil.normalizeCastling(boardBefore, ucis.get(i));
            if (BoardUtil.isForcedMove(boardBefore, trimmedFens[i], playedUci)) continue;

            // Pass 1: fast 20k-node MultiPV=1 screen
            Engine.Result before = engine.analyseGame(START_FEN, null, trimmedFens[i], 0, PASS1_NODES, 1);
            if (before == null || before.moves == null || before.moves.isEmpty()) continue;
            String rawBest = before.moves.get(0);
            if (rawBest == null || rawBest.length() < 4) continue;
            String bestUci = BoardUtil.normalizeCastling(boardBefore, rawBest);
            if (bestUci.equals(playedUci)) continue;

            Engine.Result after = engine.analyseGame(START_FEN, null, trimmedFens[i + 1], 0, PASS1_NODES, 1);
            if (after == null) continue;

            int mateBefore = before.mate * (int) sign;
            int mateAfter = after.mate * (int) sign;
            float evalBefore = clampEval(before.score * sign, mateBefore);
            float evalAfter = clampEval(after.score * sign, mateAfter);
            float drop = evalBefore - evalAfter;

            int phase = (openEnd < 0 || i < openEnd) ? MistakeBook.PHASE_OPENING
                : (endStart >= 0 && i >= endStart ? MistakeBook.PHASE_ENDGAME : MistakeBook.PHASE_MIDDLEGAME);

            String mark = classifyMistake(evalBefore, evalAfter, drop, phase, mateBefore, mateAfter);
            if (mark == null) continue;

            // Pass 2: 50k-node MultiPV=2 uniqueness confirmation (Lichess/Aimchess standard)
            Engine.Result mpv2 = engine.analyseGame(START_FEN, null, trimmedFens[i], 0, PASS2_NODES, 2);
            if (mpv2 == null || mpv2.moves == null || mpv2.moves.isEmpty()) continue;
            String confirmedBest = BoardUtil.normalizeCastling(boardBefore, mpv2.moves.get(0));
            if (confirmedBest.equals(playedUci)) continue;

            int mate2Before = mpv2.mate * (int) sign;
            float bestScore = mpv2.lineScores != null && mpv2.lineScores.length >= 1
                ? clampEval(mpv2.lineScores[0] * sign, mate2Before) : evalBefore;
            float secondScore = mpv2.lineScores != null && mpv2.lineScores.length >= 2
                ? clampEval(mpv2.lineScores[1] * sign, 0) : bestScore - 2.0f;
            float gap = bestScore - secondScore;

            if (!passesUniqueness(mark, phase, gap, mate2Before)) continue;

            String oppMove = ucis.get(i - 1);
            if (oppMove == null || oppMove.length() < 4) continue;
            String bestSan = San.movetext(trimmedFens[i], confirmedBest);
            if (bestSan == null || bestSan.isEmpty()) continue;

            MistakeBook.Entry e = new MistakeBook.Entry();
            e.prePitchFen = trimmedFens[i - 1];
            e.fen = trimmedFens[i];
            e.oppMove = oppMove;
            e.playedUci = playedUci;
            e.playedSan = cleanSan(San.movetext(trimmedFens[i], playedUci));
            e.bestUci = confirmedBest;
            e.bestSan = cleanSan(bestSan);
            e.mark = mark;
            e.phase = phase;
            e.ply = i + 1;
            e.gameId = g.gameId;
            e.userWhite = userWhite;
            e.playerName = myUser;
            e.opponent = oppName == null ? "" : oppName;
            e.opponentRating = oppRating;
            e.playerRating = myRating;
            e.timeClass = g.timeClass == null ? "blitz" : g.timeClass;
            e.timeControl = g.timeControl == null ? "" : g.timeControl;
            e.playerResult = myRes;
            e.endTimeSec = g.endTimeSec;
            e.isCritical = mate2Before > 0 || drop >= 3.5f;
            e.createdAt = now;
            MistakeBook.inferTheme(e, boardBefore);
            out.add(e);
            if (out.size() >= 6) break;
        }
        return out;
    }

    /**
     * Enforces Lichess/Aimchess MultiPV=2 uniqueness so ambiguous multi-solution positions are
     * rejected before entering the training pool (package-visible for JVM self-checks).
     */
    static boolean passesUniqueness(String mark, int phase, float gap, int mateBefore) {
        if (mateBefore > 0 && mateBefore <= 4) return gap >= 0.5f;
        boolean tactical = ("blunder".equals(mark) || "miss".equals(mark))
            && phase == MistakeBook.PHASE_MIDDLEGAME;
        return gap >= (tactical ? 1.10f : 0.65f);
    }

    /** Classifies a real move drop into "miss", "blunder", or "strategy" (package-visible for JVM check). */
    static String classifyMistake(float evalBefore, float evalAfter, float drop, int phase, int mateBefore, int mateAfter) {
        if (drop < 1.15f && !(mateBefore > 0 && mateAfter <= 0) && !(mateAfter < 0 && mateBefore >= 0)) {
            return null;
        }
        if (evalBefore <= -4.5f && mateAfter >= 0) return null;
        if (evalAfter >= 4.5f && mateBefore <= 0) return null;

        if ((mateBefore > 0 && mateAfter <= 0) || (evalBefore >= 2.2f && drop >= 1.8f)) {
            return "miss";
        }
        if ((mateAfter < 0 && mateBefore >= 0) || drop >= 2.0f) {
            return "blunder";
        }
        if (phase == MistakeBook.PHASE_MIDDLEGAME) return "strategy";
        return "blunder";
    }

    private static float clampEval(float score, int mate) {
        if (mate > 0 || score >= 50f) return 15f;
        if (mate < 0 || score <= -50f) return -15f;
        return Math.max(-12f, Math.min(12f, score));
    }

    /** Parses SAN moves from a Chess.com PGN string, stripping headers, clock comments, NAGs & results. */
    static List<String> extractSanMoves(String pgn) {
        List<String> moves = new ArrayList<>();
        if (pgn == null || pgn.isEmpty()) return moves;
        StringBuilder body = new StringBuilder();
        for (String line : pgn.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("[")) continue;
            body.append(trimmed).append(' ');
        }
        String text = body.toString();
        StringBuilder clean = new StringBuilder(text.length());
        int brace = 0, paren = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '{') { brace++; continue; }
            if (c == '}') { if (brace > 0) brace--; continue; }
            if (brace > 0) continue;
            if (c == '(') { paren++; continue; }
            if (c == ')') { if (paren > 0) paren--; continue; }
            if (paren > 0) continue;
            clean.append(c);
        }
        for (String tok : clean.toString().trim().split("\\s+")) {
            if (tok.isEmpty()) continue;
            if (tok.startsWith("$")) continue;
            if (tok.equals("1-0") || tok.equals("0-1") || tok.equals("1/2-1/2") || tok.equals("*")) break;
            int dot = tok.lastIndexOf('.');
            if (dot >= 0) {
                tok = tok.substring(dot + 1);
                if (tok.isEmpty()) continue;
            }
            moves.add(tok);
        }
        return moves;
    }

    private static String extractGameId(String url, long endTime) {
        if (url != null && !url.isEmpty()) {
            int slash = url.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < url.length()) return url.substring(slash + 1);
        }
        return String.valueOf(endTime);
    }

    private static String mapResult(String r) {
        if ("win".equals(r)) return "win";
        if ("agreed".equals(r) || "stalemate".equals(r) || "repetition".equals(r)
            || "insufficient".equals(r) || "50move".equals(r) || "timevsinsufficient".equals(r)) {
            return "draw";
        }
        return "lose";
    }

    private static String cleanSan(String movetext) {
        if (movetext == null) return "";
        String s = movetext.trim();
        int sp = s.lastIndexOf(' ');
        if (sp >= 0 && sp + 1 < s.length()) s = s.substring(sp + 1);
        int dots = s.indexOf("...");
        if (dots >= 0 && dots + 3 < s.length()) s = s.substring(dots + 3);
        return s;
    }

    private static String httpGet(String url) {
        HttpURLConnection conn = null;
        try {
            conn = Network.openConnection(url);
            conn.setConnectTimeout(12_000);
            conn.setReadTimeout(15_000);
            conn.setRequestProperty("User-Agent", "ShowshinPatches/1.0 (Android)");
            conn.setRequestProperty("Accept", "application/json");
            if (conn.getResponseCode() != 200) return null;
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                return new String(bos.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (Throwable t) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static Set<String> loadDoneIds(Context context) {
        synchronized (DONE_LOCK) {
            if (cachedDoneIds != null) return new LinkedHashSet<>(cachedDoneIds);
            Set<String> set = new LinkedHashSet<>();
            if (context == null) return set;
            File f = new File(context.getFilesDir(), DONE_FILE);
            if (f.isFile()) {
                try (InputStream in = new FileInputStream(f)) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                    JSONArray arr = new JSONArray(new String(bos.toByteArray(), StandardCharsets.UTF_8));
                    for (int i = 0; i < arr.length(); i++) {
                        String id = arr.optString(i);
                        if (!id.isEmpty()) set.add(id);
                    }
                } catch (Throwable ignored) {}
            }
            cachedDoneIds = set;
            return new LinkedHashSet<>(set);
        }
    }

    private static void saveDoneIds(Context context, Set<String> ids) {
        if (context == null) return;
        List<String> list = new ArrayList<>(ids);
        if (list.size() > MAX_DONE_HISTORY) {
            list = list.subList(list.size() - MAX_DONE_HISTORY, list.size());
        }
        cachedDoneIds = new LinkedHashSet<>(list);
        File f = new File(context.getFilesDir(), DONE_FILE);
        File tmp = new File(f.getPath() + ".tmp");
        try {
            JSONArray arr = new JSONArray();
            for (String s : list) arr.put(s);
            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write(arr.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(f)) tmp.delete();
        } catch (Throwable ignored) {
            tmp.delete();
        }
    }
}
