package app.showshin.extension.chesscom.train;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import app.showshin.extension.chesscom.Features;
import app.showshin.extension.chesscom.Utils;

/**
 * FSRS v5 (Difficulty–Stability–Retrievability) spaced-repetition selector & local XP/streak
 * tracker for native Chess.com Train.
 *
 * <p>Uses FSRS v5's power-law forgetting curve {@code R(t) = (1 + t / (9 * S))^-1}, independent
 * item Difficulty {@code D in [1..10]} with mean reversion (preventing SM-2 ease-hell), and
 * retrievability-weighted stability gains on recall vs post-lapse recovery on failure. Combined
 * with a 3x priority boost for mistakes from the user's own last 50 games, recency boost, and a
 * 5-item anti-repeat window.</p>
 */
public final class TrainMemory {
    private static final String FILE_NAME = "morphe_train_memory.json";
    private static final String KEY_XP = "train_local_xp";
    private static final String KEY_STREAK = "train_local_streak";
    private static final double DAY_MS = 86_400_000.0;
    private static final int MAX_RECORDS = 2000;
    private static final int RECENT_WINDOW = 5;
    private static final Object LOCK = new Object();

    // FSRS v5 default parameters (DSR model)
    private static final double W0_AGAIN = 0.40255;
    private static final double W2_GOOD = 3.173;
    private static final double W4_D0 = 7.1949;
    private static final double W5_D_SLOPE = 0.5345;
    private static final double W6_D_DELTA = 1.4604;
    private static final double W7_MEAN_REV = 0.0046;
    private static final double W8_S_EXP = 1.54575;
    private static final double W9_S_DECAY = 0.1192;
    private static final double W10_R_SCALE = 1.01925;
    private static final double W11_F_BASE = 1.9395;
    private static final double W12_F_D = 0.11;
    private static final double W13_F_S = 0.29605;
    private static final double W14_F_R = 2.2698;

    private static final Random RNG = new Random();
    private static final Deque<String> RECENT_IDS = new ArrayDeque<>();
    private static final ExecutorService IO_WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "morphe-train-mem-io");
        t.setDaemon(true);
        return t;
    });
    private static Map<String, Record> cache;

    public static final class Record {
        /** Memory stability in days (time until R drops from 100% to 90%). */
        public double stabilityDays = 0.5;
        /** Inherent item difficulty in [1.0, 10.0]. */
        public double difficulty = 5.0;
        public long lastSeenMs;
        public int streak;
        public int lapses;
        public int attempts;
    }

    private TrainMemory() {}

    /** Local XP shown in Chess.com's native Train progress bar. */
    public static int xp() {
        SharedPreferences p = Features.preferences();
        return p == null ? 0 : Math.max(0, p.getInt(KEY_XP, 0));
    }

    /** Local consecutive solve streak shown on Chess.com's native flame badge. */
    public static int streak() {
        SharedPreferences p = Features.preferences();
        return p == null ? 0 : Math.max(0, p.getInt(KEY_STREAK, 0));
    }

    /** Updates local XP & streak on a completed move and returns the XP delta earned. */
    public static int updateProgress(boolean correct) {
        SharedPreferences p = Features.preferences();
        if (p == null) return 0;
        int curXp = Math.max(0, p.getInt(KEY_XP, 0));
        int curStreak = Math.max(0, p.getInt(KEY_STREAK, 0));
        int delta;
        if (correct) {
            curStreak++;
            delta = 15 + Math.min(curStreak * 2, 10);
            curXp += delta;
        } else {
            curStreak = 0;
            delta = 0;
        }
        p.edit().putInt(KEY_XP, curXp).putInt(KEY_STREAK, curStreak).apply();
        return delta;
    }

    /**
     * Picks the next challenge for {@code category} using weighted-random FSRS v5 sampling,
     * avoiding immediate repeats across the recent window.
     */
    public static TrainBank.Candidate pickNext(Context context, int category, String previousItemId) {
        List<TrainBank.Candidate> pool = TrainBank.candidates(context, category);
        if (pool.isEmpty()) return null;

        String prevRaw = stripPrefix(previousItemId);
        Map<String, Record> mem = load(context);
        long now = System.currentTimeMillis();

        List<TrainBank.Candidate> filtered = new ArrayList<>(pool.size());
        synchronized (LOCK) {
            for (TrainBank.Candidate c : pool) {
                if (c.id.equals(prevRaw)) continue;
                if (RECENT_IDS.contains(c.id)) continue;
                filtered.add(c);
            }
        }
        if (filtered.isEmpty()) {
            for (TrainBank.Candidate c : pool) {
                if (!c.id.equals(prevRaw)) filtered.add(c);
            }
        }
        if (filtered.isEmpty()) filtered = pool;

        TrainBank.Candidate picked = weightedPick(filtered, mem, now, RNG);
        if (picked != null) {
            synchronized (LOCK) {
                RECENT_IDS.addLast(picked.id);
                while (RECENT_IDS.size() > RECENT_WINDOW) RECENT_IDS.removeFirst();
            }
        }
        return picked;
    }

    /** Pure weighted-random roulette selection (package-visible for JVM self-checks). */
    static TrainBank.Candidate weightedPick(List<TrainBank.Candidate> candidates,
                                            Map<String, Record> mem, long nowMs, Random rng) {
        if (candidates == null || candidates.isEmpty()) return null;
        double[] weights = new double[candidates.size()];
        double total = 0.0;
        for (int i = 0; i < candidates.size(); i++) {
            TrainBank.Candidate c = candidates.get(i);
            double w = weightFor(mem == null ? null : mem.get(c.id), c.personal, c.endTimeSec, nowMs);
            weights[i] = w;
            total += w;
        }
        if (total <= 0.0) return candidates.get(rng.nextInt(candidates.size()));
        double target = rng.nextDouble() * total;
        double acc = 0.0;
        for (int i = 0; i < candidates.size(); i++) {
            acc += weights[i];
            if (acc >= target) return candidates.get(i);
        }
        return candidates.get(candidates.size() - 1);
    }

    /** FSRS v5 power-law retrievability: R(t) = (1 + t / (9 * S))^-1. */
    static double retrievability(double elapsedDays, double stabilityDays) {
        double s = Math.max(0.05, stabilityDays);
        double t = Math.max(0.0, elapsedDays);
        return 1.0 / (1.0 + t / (9.0 * s));
    }

    /**
     * FSRS v5 sampling weight:
     * - Unseen items get a healthy baseline (1.35) so fresh mistakes mix in immediately.
     * - Seen items are weighted by forgetting probability (1 - R(t)), FSRS Difficulty D, and lapses.
     * - Personal mistakes from the user's last 50 games get a 3.0x boost + up to 1.35x recency boost.
     */
    static double weightFor(Record r, boolean personal, long gameEndTimeSec, long nowMs) {
        double base;
        if (r == null || r.attempts <= 0) {
            base = 1.35;
        } else {
            double elapsedDays = Math.max(0.0, (nowMs - r.lastSeenMs) / DAY_MS);
            double ret = retrievability(elapsedDays, r.stabilityDays);
            double forgetting = 1.0 - ret;
            double diffFactor = 0.7 + 0.12 * clamp(r.difficulty, 1.0, 10.0); // 0.82 .. 1.90
            double lapseBoost = 1.0 + 0.55 * Math.min(r.lapses, 5);
            double masteryDamp = 1.0 / (1.0 + 0.45 * Math.max(0, r.streak));
            base = (0.12 + 3.2 * forgetting) * diffFactor * lapseBoost * masteryDamp;
            // Failed on last attempt: keep high urgency so the user retries it soon.
            if (r.streak == 0 && r.lapses > 0) base = Math.max(base, 2.0 * diffFactor * lapseBoost);
        }
        if (personal) {
            base *= 3.0;
            if (gameEndTimeSec > 0) {
                double ageDays = Math.max(0.0, (nowMs / 1000.0 - gameEndTimeSec) / 86_400.0);
                if (ageDays < 14.0) {
                    base *= (1.0 + 0.35 * (1.0 - ageDays / 14.0));
                }
            }
        }
        return base;
    }

    /** Updates FSRS v5 DSR state + local XP/streak after the user completes or fails an item. */
    public static int recordOutcome(Context context, String itemId, boolean correct) {
        int xpDelta = updateProgress(correct);
        String rawId = stripPrefix(itemId);
        if (rawId == null || rawId.isEmpty()) return xpDelta;
        long now = System.currentTimeMillis();

        String payload;
        synchronized (LOCK) {
            Map<String, Record> mem = load(context);
            Record r = mem.get(rawId);
            if (r == null) {
                r = new Record();
                mem.put(rawId, r);
            }
            applyOutcome(r, correct, now);
            trimIfNeeded(mem);
            payload = serialize(mem);
        }
        if (payload != null && context != null) {
            final Context app = context.getApplicationContext();
            IO_WORKER.execute(() -> writePayload(app, payload));
        }
        return xpDelta;
    }

    /** Pure FSRS v5 DSR update (G = 3 Good on correct, G = 1 Again on fail; package-visible for tests). */
    static void applyOutcome(Record r, boolean correct, long nowMs) {
        int grade = correct ? 3 : 1;
        if (r.attempts <= 0) {
            // First review: initialize D0 and S0 per FSRS v5
            r.difficulty = clamp(W4_D0 - (grade - 3) * W5_D_SLOPE, 1.0, 10.0);
            r.stabilityDays = correct ? W2_GOOD : W0_AGAIN;
        } else {
            double elapsedDays = Math.max(0.001, (nowMs - r.lastSeenMs) / DAY_MS);
            double ret = retrievability(elapsedDays, r.stabilityDays);

            // Difficulty update with mean reversion toward D0(4)
            double d0Easy = clamp(W4_D0 - W5_D_SLOPE, 1.0, 10.0);
            double dNext = r.difficulty - W6_D_DELTA * (grade - 3);
            r.difficulty = clamp(W7_MEAN_REV * d0Easy + (1.0 - W7_MEAN_REV) * dNext, 1.0, 10.0);

            if (correct) {
                // FSRS v5 recall stability growth: rewarded more when R is lower (close to forgetting)
                double factor = Math.exp(W8_S_EXP)
                    * (11.0 - r.difficulty)
                    * Math.pow(Math.max(0.1, r.stabilityDays), -W9_S_DECAY)
                    * (Math.exp(W10_R_SCALE * (1.0 - ret)) - 1.0);
                r.stabilityDays = clamp(r.stabilityDays * (1.0 + Math.max(0.05, factor)), 0.1, 365.0);
            } else {
                // FSRS v5 post-lapse stability
                double sf = W11_F_BASE
                    * Math.pow(r.difficulty, -W12_F_D)
                    * (Math.pow(r.stabilityDays + 1.0, W13_F_S) - 1.0)
                    * Math.exp(W14_F_R * (1.0 - ret));
                r.stabilityDays = clamp(Math.min(sf, r.stabilityDays * 0.5), 0.1, 30.0);
            }
        }
        r.attempts++;
        r.lastSeenMs = nowMs;
        if (correct) {
            r.streak++;
        } else {
            r.streak = 0;
            r.lapses++;
        }
    }

    /** Returns the Train category with highest forgetting urgency for Chess.com's primary CTA card. */
    public static int mostUrgentCategory(Context context) {
        Map<String, Record> mem = load(context);
        long now = System.currentTimeMillis();
        int bestCat = TrainBank.CAT_BLUNDER;
        double bestScore = -1.0;
        for (int cat = 0; cat <= TrainBank.CAT_STRATEGY; cat++) {
            List<TrainBank.Candidate> list = TrainBank.candidates(context, cat, false);
            if (list.isEmpty()) continue;
            double sum = 0.0;
            for (TrainBank.Candidate c : list) {
                sum += weightFor(mem.get(c.id), c.personal, c.endTimeSec, now);
            }
            double avg = sum / list.size();
            if (avg > bestScore) {
                bestScore = avg;
                bestCat = cat;
            }
        }
        return bestCat;
    }

    public static void clear(Context context) {
        synchronized (LOCK) {
            cache = new HashMap<>();
            RECENT_IDS.clear();
            File f = file(context);
            if (f != null) f.delete();
        }
        SharedPreferences p = Features.preferences();
        if (p != null) p.edit().remove(KEY_XP).remove(KEY_STREAK).apply();
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static String stripPrefix(String itemId) {
        if (itemId == null) return "";
        return itemId.startsWith(TrainHub.ITEM_PREFIX)
            ? itemId.substring(TrainHub.ITEM_PREFIX.length())
            : itemId;
    }

    private static void trimIfNeeded(Map<String, Record> mem) {
        if (mem.size() <= MAX_RECORDS) return;
        String oldestKey = null;
        long oldestMs = Long.MAX_VALUE;
        for (Map.Entry<String, Record> e : mem.entrySet()) {
            if (e.getValue().lastSeenMs < oldestMs) {
                oldestMs = e.getValue().lastSeenMs;
                oldestKey = e.getKey();
            }
        }
        if (oldestKey != null) mem.remove(oldestKey);
    }

    private static Map<String, Record> load(Context context) {
        synchronized (LOCK) {
            if (cache != null) return cache;
            Map<String, Record> map = new HashMap<>();
            File f = file(context);
            if (f != null && f.isFile()) {
                try (InputStream in = new FileInputStream(f)) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                    JSONObject root = new JSONObject(new String(bos.toByteArray(), StandardCharsets.UTF_8));
                    Iterator<String> keys = root.keys();
                    while (keys.hasNext()) {
                        String k = keys.next();
                        JSONObject o = root.optJSONObject(k);
                        if (o == null) continue;
                        Record r = new Record();
                        boolean v2 = o.optInt("v", 1) >= 2;
                        double rawS = o.optDouble("s", v2 ? 0.5 : 4.0);
                        r.stabilityDays = v2 ? rawS : clamp(rawS / 24.0, 0.1, 30.0);
                        r.difficulty = clamp(o.optDouble("d", 5.0), 1.0, 10.0);
                        r.lastSeenMs = o.optLong("t", 0L);
                        r.streak = o.optInt("st", 0);
                        r.lapses = o.optInt("l", 0);
                        r.attempts = o.optInt("a", 0);
                        map.put(k, r);
                    }
                } catch (Throwable t) {
                    Utils.logError("TrainMemory read failed", t);
                }
            }
            cache = map;
            return cache;
        }
    }

    private static String serialize(Map<String, Record> mem) {
        try {
            JSONObject root = new JSONObject();
            for (Map.Entry<String, Record> e : mem.entrySet()) {
                Record r = e.getValue();
                JSONObject o = new JSONObject();
                o.put("v", 2);
                o.put("s", r.stabilityDays);
                o.put("d", r.difficulty);
                o.put("t", r.lastSeenMs);
                o.put("st", r.streak);
                o.put("l", r.lapses);
                o.put("a", r.attempts);
                root.put(e.getKey(), o);
            }
            return root.toString();
        } catch (Throwable t) {
            Utils.logError("TrainMemory serialize failed", t);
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
            Utils.logError("TrainMemory save failed", t);
            tmp.delete();
        }
    }

    private static File file(Context context) {
        return context == null ? null : new File(context.getFilesDir(), FILE_NAME);
    }
}
