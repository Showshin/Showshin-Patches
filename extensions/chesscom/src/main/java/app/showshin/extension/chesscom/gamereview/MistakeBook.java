package app.showshin.extension.chesscom.gamereview;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import app.showshin.extension.chesscom.Utils;
import app.showshin.extension.chesscom.lichesspuzzle.San;
import app.showshin.extension.chesscom.train.TrainHub;

/**
 * Local Mistake Book populated automatically from Local/PC/Lichess Game Reviews and
 * {@link app.showshin.extension.chesscom.train.RecentGamesHarvester} (last ~30 Chess.com games).
 * Stores full {@code TrainSourcePosition} metadata (opponent, ratings, time class, result,
 * timestamp, played blunder move, and inferred Coach motif theme) for Chess.com's native Train UI.
 */
public final class MistakeBook {
    public static final int PHASE_OPENING = 0;
    public static final int PHASE_MIDDLEGAME = 1;
    public static final int PHASE_ENDGAME = 2;

    private static final String FILE_NAME = "morphe_mistakes.json";
    private static final int MAX_ENTRIES = 500;
    private static final String START_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
    private static final Object LOCK = new Object();
    private static final java.util.concurrent.ExecutorService IO_WORKER =
        java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "morphe-mistakebook-io");
            t.setDaemon(true);
            return t;
        });

    private static volatile boolean scannedOldReviews;
    private static List<Entry> cache;

    public static final class Entry {
        public String id;
        public String prePitchFen;
        public String fen;
        public String oppMove;
        public String playedUci;
        public String playedSan;
        public String bestUci;
        public String bestSan;
        public String mark; // "blunder", "miss", "strategy"
        public int phase;
        public String reason;
        public String gameId;
        public int ply;
        public String opponent;
        public int opponentRating;
        public int playerRating;
        public String timeClass; // "bullet", "blitz", "rapid", "daily"
        public String timeControl; // e.g. "60", "180+2", "600", "1/86400"
        public String playerResult; // "win", "lose", "draw"
        public long endTimeSec;
        public boolean isCritical;
        public String theme; // inferred motif enum name
        public String bucket; // inferred tactical bucket enum name
        public String date;
        public String playerName;
        public boolean userWhite;
        public int streak;
        public long dueAt;
        public long createdAt;
    }

    private MistakeBook() {}

    /** Ingests mistakes from a newly finished review (with full FEN & LAN arrays already in memory). */
    public static void ingestReview(Context context, String[] fens, String[] playedLans, ReviewData data) {
        if (context == null || data == null || data.plies == null || data.marks == null
            || fens == null || playedLans == null) return;
        try {
            int n = Math.min(data.plies.length, Math.min(data.marks.length, Math.min(playedLans.length, fens.length - 1)));
            if (n <= 0) return;

            String myUser = TrainHub.chesscomUsername(context);
            Boolean onlyWhite = resolveUserSide(myUser, data.white, data.black);
            int[] div = LichessMath.division(fens);
            int openEnd = div[0];
            int endStart = div[1];
            boolean whiteStarts = fens[0] != null && !fens[0].contains(" b ");

            List<Entry> extracted = new ArrayList<>();
            long now = System.currentTimeMillis();
            for (int i = 1; i < n; i++) {
                String mark = data.marks[i];
                int phase = (openEnd < 0 || i < openEnd) ? PHASE_OPENING
                    : (endStart >= 0 && i >= endStart ? PHASE_ENDGAME : PHASE_MIDDLEGAME);
                boolean isStrategy = "mistake".equals(mark) && phase == PHASE_MIDDLEGAME;
                if (!"blunder".equals(mark) && !"miss".equals(mark) && !isStrategy) continue;

                boolean moveWhite = (i % 2 == 0) == whiteStarts;
                if (onlyWhite != null && onlyWhite != moveWhite) continue;

                ReviewData.Ply ply = data.plies[i];
                if (ply == null || ply.bestMove == null || ply.bestMove.length() < 4) continue;
                String fenBefore = fens[i];
                String prePitch = fens[i - 1];
                String oppMove = playedLans[i - 1];
                if (fenBefore == null || prePitch == null || oppMove == null || oppMove.length() < 4) continue;

                char[] boardBefore = BoardUtil.parseBoard(fenBefore);
                if (boardBefore == null) continue;
                String bestUci = BoardUtil.normalizeCastling(boardBefore, ply.bestMove);
                String bestSan = cleanSan(San.movetext(fenBefore, bestUci));
                if (bestSan == null || bestSan.isEmpty()) continue;

                String playedUci = playedLans[i] == null ? "" : BoardUtil.normalizeCastling(boardBefore, playedLans[i]);
                String playedSan = playedUci.length() >= 4 ? cleanSan(San.movetext(fenBefore, playedUci)) : "";
                if (playedSan == null) playedSan = playedUci;
                if (bestUci.equals(playedUci)) continue;

                Entry e = new Entry();
                e.id = hashId(fenBefore + "|" + bestUci);
                e.prePitchFen = prePitch;
                e.fen = fenBefore;
                e.oppMove = oppMove;
                e.playedUci = playedUci;
                e.playedSan = playedSan;
                e.bestUci = bestUci;
                e.bestSan = bestSan;
                e.mark = isStrategy ? "strategy" : mark;
                e.phase = phase;
                e.ply = i + 1;
                e.reason = buildReason(ply, moveWhite, e.mark, playedSan);
                e.userWhite = moveWhite;
                e.playerName = moveWhite ? nonNull(data.white) : nonNull(data.black);
                e.opponent = moveWhite ? nonNull(data.black) : nonNull(data.white);
                e.date = nonNull(data.date);
                e.endTimeSec = now / 1000L;
                e.createdAt = now;
                inferTheme(e, boardBefore);
                extracted.add(e);
            }
            if (!extracted.isEmpty()) mergeEntries(context, extracted);
        } catch (Throwable t) {
            Utils.logError("MistakeBook ingest failed", t);
        }
    }

    /** Public entry point for {@code RecentGamesHarvester} to persist harvested mistakes. */
    public static void addHarvested(Context context, List<Entry> entries) {
        if (context == null || entries == null || entries.isEmpty()) return;
        for (Entry e : entries) {
            if (e.id == null || e.id.isEmpty()) e.id = hashId(e.fen + "|" + e.bestUci);
            if (e.theme == null || e.theme.isEmpty()) {
                char[] b = BoardUtil.parseBoard(e.fen);
                if (b != null) inferTheme(e, b);
            }
        }
        mergeEntries(context, entries);
    }

    /** Infers Chess.com native Coach theme & bucket from the board position and best/played move. */
    public static void inferTheme(Entry e, char[] board) {
        if (e == null || board == null || e.bestUci == null || e.bestUci.length() < 4) return;
        int from = BoardUtil.square(e.bestUci, 0);
        int to = BoardUtil.square(e.bestUci, 2);
        if (from < 0 || to < 0) return;
        char mover = Character.toLowerCase(board[from]);
        char target = board[to];
        boolean isCapture = target != '.';

        if (e.phase == PHASE_OPENING) {
            if (mover == 'k' && Math.abs((from % 8) - (to % 8)) == 2) {
                e.theme = (to % 8) > 4
                    ? "TRAIN_OPENING_THEME_MISSES_CASTLES_KING_SIDE"
                    : "TRAIN_OPENING_THEME_MISSES_CASTLES_QUEEN_SIDE";
            } else if (mover == 'p' && (to % 8 == 3 || to % 8 == 4)) {
                e.theme = "TRAIN_OPENING_THEME_MISSES_DEVELOPS_CENTER";
            } else if (mover == 'n' || mover == 'b') {
                e.theme = "TRAIN_OPENING_THEME_MISSES_DEVELOPS";
            } else {
                e.theme = "TRAIN_OPENING_THEME_MISSES_DEVELOPS_OPENING";
            }
            return;
        }

        if (e.phase == PHASE_ENDGAME) {
            boolean hasQ = false, hasR = false, hasMinor = false;
            for (char c : board) {
                char lc = Character.toLowerCase(c);
                if (lc == 'q') hasQ = true;
                else if (lc == 'r') hasR = true;
                else if (lc == 'b' || lc == 'n') hasMinor = true;
            }
            if (hasQ) e.theme = "TRAIN_ENDGAME_THEME_QUEEN";
            else if (hasR && !hasMinor) e.theme = "TRAIN_ENDGAME_THEME_ROOK_AND_PAWN";
            else if (!hasR && !hasMinor) e.theme = "TRAIN_ENDGAME_THEME_KING_AND_PAWN";
            else e.theme = "TRAIN_ENDGAME_THEME_OTHER";
            return;
        }

        if ("strategy".equals(e.mark)) {
            if (mover == 'k' && Math.abs((from % 8) - (to % 8)) == 2) {
                e.theme = "TRAIN_STRATEGY_THEME_MIDDLEGAME_START_NO_CASTLE";
            } else if (isCapture) {
                e.theme = "TRAIN_STRATEGY_THEME_BAD_TRADE";
            } else {
                e.theme = "TRAIN_STRATEGY_THEME_UNSPECIFIED";
            }
            return;
        }

        // Tactical (Blunder / Miss)
        if (isCapture) {
            e.bucket = "TRAIN_CHALLENGE_BUCKET_FREE_PIECES";
            e.theme = mover == 'n' ? "TRAIN_TACTICAL_THEME_FORK" : "TRAIN_TACTICAL_THEME_REMOVES_DEFENDER";
        } else if (mover == 'n') {
            e.bucket = "TRAIN_CHALLENGE_BUCKET_TACTICS";
            e.theme = "TRAIN_TACTICAL_THEME_FORK";
        } else if (mover == 'b' || mover == 'r' || mover == 'q') {
            e.bucket = "TRAIN_CHALLENGE_BUCKET_TACTICS";
            e.theme = mover == 'r' ? "TRAIN_TACTICAL_THEME_SKEWER" : "TRAIN_TACTICAL_THEME_PIN";
        } else {
            e.bucket = "TRAIN_CHALLENGE_BUCKET_LEADS_TO";
            e.theme = "TRAIN_TACTICAL_THEME_DISCOVERY";
        }
    }

    /** One-time background scan of existing saved reviews so returning users get mistakes right away. */
    public static void scanSavedReviewsIfNeeded(Context context) {
        if (context == null || scannedOldReviews) return;
        scannedOldReviews = true;
        try {
            File[] files = SavedReviews.reviewFiles(context);
            if (files == null || files.length == 0) return;
            int limit = Math.min(files.length, 40);
            for (int f = 0; f < limit; f++) {
                ReviewData data = SavedReviews.loadFile(files[f]);
                if (data == null || data.sans == null || data.marks == null || data.plies == null) continue;
                List<String> ucis = reconstructUcis(data.sans);
                if (ucis.size() < 2) continue;
                int m = Math.min(ucis.size(), Math.min(data.plies.length, data.marks.length));
                String[] fens = new String[m + 1];
                String[] lans = new String[m];
                fens[0] = START_FEN;
                boolean valid = true;
                for (int i = 0; i < m; i++) {
                    lans[i] = ucis.get(i);
                    fens[i + 1] = BoardUtil.fenAfterMove(fens[i], lans[i]);
                    if (fens[i + 1] == null) {
                        valid = false;
                        break;
                    }
                }
                if (valid) ingestReview(context, fens, lans, data);
            }
        } catch (Throwable t) {
            Utils.logError("MistakeBook scan failed", t);
        }
    }

    private static List<String> reconstructUcis(String[] moves) {
        if (moves == null || moves.length == 0) return Collections.emptyList();
        boolean looksUci = moves[0] != null && moves[0].matches("[a-h][1-8][a-h][1-8][qrbn]?");
        if (looksUci) return Arrays.asList(moves);
        return San.uci(START_FEN, Arrays.asList(moves));
    }

    public static int countForUser(Context context) {
        if (context == null) return 0;
        String myUser = TrainHub.chesscomUsername(context);
        int count = 0;
        for (Entry e : loadAll(context)) {
            if (e.prePitchFen == null || e.prePitchFen.isEmpty()) continue;
            if (!myUser.isEmpty() && e.playerName != null && !e.playerName.isEmpty()
                && !e.playerName.equalsIgnoreCase(myUser)) continue;
            count++;
        }
        return count;
    }

    public static void clear(Context context) {
        if (context == null) return;
        synchronized (LOCK) {
            cache = new ArrayList<>();
        }
        final Context app = context.getApplicationContext();
        IO_WORKER.execute(() -> {
            File f = file(app);
            if (f != null) f.delete();
        });
        TrainHub.invalidateRadar();
    }

    private static Boolean resolveUserSide(String myUser, String white, String black) {
        if (myUser == null || myUser.isEmpty()) return null;
        if (white != null && white.equalsIgnoreCase(myUser)) return Boolean.TRUE;
        if (black != null && black.equalsIgnoreCase(myUser)) return Boolean.FALSE;
        return null;
    }

    private static String buildReason(ReviewData.Ply ply, boolean moveWhite, String mark, String playedSan) {
        int sign = moveWhite ? 1 : -1;
        int mateBefore = ply.mateBefore * sign;
        int mateAfter = ply.mateAfter * sign;
        if (mateBefore > 0 && mateAfter <= 0) {
            return "Missed a forced checkmate in " + mateBefore + " (played " + playedSan + ").";
        }
        if (mateAfter < 0 && mateBefore >= 0) {
            return "Allowed checkmate in " + (-mateAfter) + " (played " + playedSan + ").";
        }
        float before = ply.scoreBefore * sign;
        float after = ply.scoreAfter * sign;
        float drop = Math.max(0f, before - after);
        if ("miss".equals(mark)) {
            return String.format(Locale.US, "Missed a winning tactic after %s (-%.1f).", playedSan, drop);
        }
        return String.format(Locale.US, "Blundered %s (eval dropped %.1f pawns).", playedSan, drop);
    }

    private static String cleanSan(String movetext) {
        if (movetext == null) return null;
        String s = movetext.trim();
        int sp = s.lastIndexOf(' ');
        if (sp >= 0 && sp + 1 < s.length()) s = s.substring(sp + 1);
        int dots = s.indexOf("...");
        if (dots >= 0 && dots + 3 < s.length()) s = s.substring(dots + 3);
        return s;
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    static String hashId(String input) {
        try {
            byte[] dig = MessageDigest.getInstance("SHA-1").digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) sb.append(String.format(Locale.ROOT, "%02x", dig[i]));
            return sb.toString();
        } catch (Throwable ignored) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private static void mergeEntries(Context context, List<Entry> added) {
        String payload;
        synchronized (LOCK) {
            Map<String, Entry> byId = new LinkedHashMap<>();
            List<Entry> existing = loadAll(context);
            Map<String, Entry> oldMap = new LinkedHashMap<>();
            for (Entry e : existing) oldMap.put(e.id, e);
            for (Entry e : added) {
                Entry prev = oldMap.get(e.id);
                if (prev != null) {
                    e.streak = prev.streak;
                    e.dueAt = prev.dueAt;
                    // Preserve harvested game metadata when local Game Review re-ingests the same mistake.
                    if ((e.gameId == null || e.gameId.isEmpty()) && prev.gameId != null && !prev.gameId.isEmpty()) {
                        e.gameId = prev.gameId;
                    }
                    if ((e.timeClass == null || e.timeClass.isEmpty()) && prev.timeClass != null && !prev.timeClass.isEmpty()) {
                        e.timeClass = prev.timeClass;
                    }
                    if ((e.timeControl == null || e.timeControl.isEmpty()) && prev.timeControl != null && !prev.timeControl.isEmpty()) {
                        e.timeControl = prev.timeControl;
                    }
                    if ((e.playerResult == null || e.playerResult.isEmpty()) && prev.playerResult != null && !prev.playerResult.isEmpty()) {
                        e.playerResult = prev.playerResult;
                    }
                    if (e.opponentRating <= 0 && prev.opponentRating > 0) e.opponentRating = prev.opponentRating;
                    if (e.playerRating <= 0 && prev.playerRating > 0) e.playerRating = prev.playerRating;
                    if (e.endTimeSec <= 0 && prev.endTimeSec > 0) e.endTimeSec = prev.endTimeSec;
                }
                byId.put(e.id, e);
            }
            for (Entry e : existing) {
                if (!byId.containsKey(e.id)) byId.put(e.id, e);
            }
            List<Entry> merged = new ArrayList<>(byId.values());
            if (merged.size() > MAX_ENTRIES) merged = new ArrayList<>(merged.subList(0, MAX_ENTRIES));
            cache = merged;
            payload = serialize(merged);
        }
        if (payload != null && context != null) {
            final Context app = context.getApplicationContext();
            IO_WORKER.execute(() -> writePayload(app, payload));
        }
        TrainHub.invalidateRadar();
    }

    public static List<Entry> loadAll(Context context) {
        synchronized (LOCK) {
            if (cache != null) return new ArrayList<>(cache);
            List<Entry> out = new ArrayList<>();
            File f = file(context);
            if (f == null || !f.isFile()) {
                cache = out;
                return new ArrayList<>(out);
            }
            try (InputStream in = new FileInputStream(f)) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                JSONArray arr = new JSONArray(new String(bos.toByteArray(), StandardCharsets.UTF_8));
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    Entry e = new Entry();
                    e.id = o.optString("id");
                    e.prePitchFen = o.optString("prePitchFen");
                    e.fen = o.optString("fen");
                    e.oppMove = o.optString("oppMove");
                    e.playedUci = o.optString("playedUci");
                    e.playedSan = o.optString("playedSan");
                    e.bestUci = o.optString("bestUci");
                    e.bestSan = o.optString("bestSan");
                    e.mark = o.optString("mark", "blunder");
                    e.phase = o.optInt("phase", PHASE_MIDDLEGAME);
                    e.reason = o.optString("reason");
                    e.gameId = o.optString("gameId");
                    e.ply = o.optInt("ply", 0);
                    e.opponent = o.optString("opponent");
                    e.opponentRating = o.optInt("opponentRating", 0);
                    e.playerRating = o.optInt("playerRating", 0);
                    e.timeClass = o.optString("timeClass");
                    e.timeControl = o.optString("timeControl");
                    e.playerResult = o.optString("playerResult");
                    e.endTimeSec = o.optLong("endTimeSec", 0L);
                    e.isCritical = o.optBoolean("isCritical", false);
                    e.theme = o.optString("theme");
                    e.bucket = o.optString("bucket");
                    e.date = o.optString("date");
                    e.playerName = o.optString("playerName");
                    e.userWhite = o.optBoolean("userWhite", true);
                    e.streak = o.optInt("streak", 0);
                    e.dueAt = o.optLong("dueAt", 0L);
                    e.createdAt = o.optLong("createdAt", 0L);
                    if (!e.fen.isEmpty() && !e.bestUci.isEmpty()) out.add(e);
                }
            } catch (Throwable t) {
                Utils.logError("MistakeBook read failed", t);
            }
            cache = out;
            return new ArrayList<>(out);
        }
    }

    private static String serialize(List<Entry> list) {
        try {
            JSONArray arr = new JSONArray();
            for (Entry e : list) {
                JSONObject o = new JSONObject();
                o.put("id", e.id);
                o.put("prePitchFen", nonNull(e.prePitchFen));
                o.put("fen", e.fen);
                o.put("oppMove", nonNull(e.oppMove));
                o.put("playedUci", nonNull(e.playedUci));
                o.put("playedSan", nonNull(e.playedSan));
                o.put("bestUci", e.bestUci);
                o.put("bestSan", nonNull(e.bestSan));
                o.put("mark", nonNull(e.mark));
                o.put("phase", e.phase);
                o.put("reason", nonNull(e.reason));
                o.put("gameId", nonNull(e.gameId));
                o.put("ply", e.ply);
                o.put("opponent", nonNull(e.opponent));
                o.put("opponentRating", e.opponentRating);
                o.put("playerRating", e.playerRating);
                o.put("timeClass", nonNull(e.timeClass));
                o.put("timeControl", nonNull(e.timeControl));
                o.put("playerResult", nonNull(e.playerResult));
                o.put("endTimeSec", e.endTimeSec);
                o.put("isCritical", e.isCritical);
                o.put("theme", nonNull(e.theme));
                o.put("bucket", nonNull(e.bucket));
                o.put("date", nonNull(e.date));
                o.put("playerName", nonNull(e.playerName));
                o.put("userWhite", e.userWhite);
                o.put("streak", e.streak);
                o.put("dueAt", e.dueAt);
                o.put("createdAt", e.createdAt);
                arr.put(o);
            }
            return arr.toString();
        } catch (Throwable t) {
            Utils.logError("MistakeBook serialize failed", t);
            return null;
        }
    }

    private static void writePayload(Context context, String payload) {
        File f = file(context);
        if (f == null || payload == null) return;
        File tmp = new File(f.getPath() + ".tmp");
        try {
            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write(payload.getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(f)) tmp.delete();
        } catch (Throwable t) {
            Utils.logError("MistakeBook save failed", t);
            tmp.delete();
        }
    }

    private static File file(Context context) {
        return context == null ? null : new File(context.getFilesDir(), FILE_NAME);
    }
}
