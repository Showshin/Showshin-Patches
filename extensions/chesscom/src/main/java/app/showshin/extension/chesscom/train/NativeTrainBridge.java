package app.showshin.extension.chesscom.train;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

import app.showshin.extension.chesscom.Utils;

/**
 * Constructs native Chess.com Train domain objects and Wire protobufs via reflection so Chess.com's
 * own {@code TrainHome} stats screen and {@code TrainGameActivity} work seamlessly with zero
 * custom UI. Populates {@code TrainSourcePosition} (opponent, rating, time class, result, and the
 * user's actual blunder/miss move) plus authentic Coach theme enums.
 */
public final class NativeTrainBridge {
    // Patched dynamically by TrainHubPatch to survive R8 renames across Chess.com versions.
    private static String clsAvailability() { return "com.chess.features.train.p"; }
    private static String clsNextItemSuccess() { return "com.chess.features.train.j$a"; }
    private static String clsAccessPro() { return "com.chess.features.train.api.a$b"; }
    private static String clsCtaRetry() { return "com.chess.features.train.ui.t1$a"; }
    private static String clsTrainProgress() { return "com.chess.features.train.f1"; }
    private static String clsStandingLegacy() { return "com.chess.features.train.k$a"; }

    private static final String[] ALL_TRAIN_GAMES = {
        "com.chess.features.train.api.TrainGame$OpeningMistakes",
        "com.chess.features.train.api.TrainGame$RetryBlunders",
        "com.chess.features.train.api.TrainGame$RetryMisses",
        "com.chess.features.train.api.TrainGame$StrategyMistakes",
        "com.chess.features.train.api.TrainGame$EndgameMistakes",
    };

    private static volatile Object emptyByteString;
    private static volatile Object[] cachedTrainGames;
    private static volatile int lastRandomIdx = -1;

    private NativeTrainBridge() {}

    /** True iff {@code cta} is Chess.com's {@code TrainCta.Retry} (not {@code TrainCta.PlayGame}). */
    public static boolean isRetryCta(Object cta) {
        return cta != null && clsCtaRetry().equals(cta.getClass().getName());
    }

    /** Picks a random native {@code TrainGame} across all 5 practice modes, avoiding immediate repeats. */
    public static Object randomTrainGame(Object fallback) {
        try {
            Object[] all = cachedTrainGames;
            if (all == null) {
                java.util.ArrayList<Object> list = new java.util.ArrayList<>(ALL_TRAIN_GAMES.length);
                for (String clsName : ALL_TRAIN_GAMES) {
                    Object s = getSingleton(clsName);
                    if (s != null) list.add(s);
                }
                if (list.isEmpty()) return fallback;
                all = list.toArray();
                cachedTrainGames = all;
            }
            int n = all.length;
            if (n == 1) return all[0];
            int prev = lastRandomIdx;
            int idx = ThreadLocalRandom.current().nextInt(prev >= 0 && prev < n ? n - 1 : n);
            if (prev >= 0 && prev < n && idx >= prev) idx++;
            lastRandomIdx = idx;
            return all[idx];
        } catch (Throwable t) {
            Utils.logError("NativeTrainBridge.randomTrainGame failed", t);
            return fallback;
        }
    }

    /** Builds {@code TrainAccess.Pro(all 5 TrainGames)}. */
    public static Object buildProAccess() {
        try {
            Set<Object> games = new LinkedHashSet<>();
            for (String clsName : ALL_TRAIN_GAMES) addSingleton(games, clsName);
            Class<?> proCls = Class.forName(clsAccessPro());
            Constructor<?> ctor = proCls.getDeclaredConstructor(Set.class);
            ctor.setAccessible(true);
            return ctor.newInstance(games);
        } catch (Throwable t) {
            Utils.logError("NativeTrainBridge.buildProAccess failed", t);
            return null;
        }
    }

    /** Builds {@code TrainAvailability(all 5 TrainItemTypes, Retry(recommendedWay), PRO, false)}. */
    public static Object buildAvailability(int recommendedCategory) {
        try {
            Class<?> itemTypeCls = Class.forName("chesscom.train.v1.TrainItemType");
            Set<Object> types = new LinkedHashSet<>();
            types.add(enumConst(itemTypeCls, "TRAIN_ITEM_TYPE_RETRY_BLUNDER"));
            types.add(enumConst(itemTypeCls, "TRAIN_ITEM_TYPE_RETRY_MISS"));
            types.add(enumConst(itemTypeCls, "TRAIN_ITEM_TYPE_RETRY_OPENING_MISTAKE"));
            types.add(enumConst(itemTypeCls, "TRAIN_ITEM_TYPE_RETRY_ENDGAME_MISTAKE"));
            types.add(enumConst(itemTypeCls, "TRAIN_ITEM_TYPE_RETRY_STRATEGY_MISTAKE"));

            Class<?> wayCls = Class.forName("com.chess.features.train.ui.TrainWayToTrain");
            Object way = enumConst(wayCls, wayNameFor(recommendedCategory));
            Class<?> ctaCls = Class.forName(clsCtaRetry());
            Constructor<?> ctaCtor = ctaCls.getDeclaredConstructor(wayCls);
            ctaCtor.setAccessible(true);
            Object cta = ctaCtor.newInstance(way);

            Class<?> ctxCls = Class.forName("chesscom.train.v1.TrainMembershipContext");
            Object proCtx = enumConst(ctxCls, "TRAIN_MEMBERSHIP_CONTEXT_PRO");

            Class<?> availCls = Class.forName(clsAvailability());
            for (Constructor<?> ctor : availCls.getDeclaredConstructors()) {
                Class<?>[] p = ctor.getParameterTypes();
                if (p.length == 4 && Set.class.isAssignableFrom(p[0])
                    && p[2] == ctxCls && p[3] == boolean.class) {
                    ctor.setAccessible(true);
                    return ctor.newInstance(types, cta, proCtx, Boolean.FALSE);
                }
            }
        } catch (Throwable t) {
            Utils.logError("NativeTrainBridge.buildAvailability failed", t);
        }
        return null;
    }

    /**
     * Builds native {@code TrainProgress(xp, streak, Standing.Legacy(xp), xpDelta, [], false)}
     * so Chess.com renders its own yellow XP bar & flame streak live during Showshin Train sessions.
     */
    public static Object buildProgress(int xp, int streak, int xpDelta) {
        try {
            Class<?> legacyCls = Class.forName(clsStandingLegacy());
            Constructor<?> legCtor = legacyCls.getDeclaredConstructor(int.class);
            legCtor.setAccessible(true);
            Object standing = legCtor.newInstance(xp);

            Class<?> progCls = Class.forName(clsTrainProgress());
            for (Constructor<?> ctor : progCls.getDeclaredConstructors()) {
                Class<?>[] p = ctor.getParameterTypes();
                if (p.length == 6 && p[0] == int.class && p[1] == int.class
                    && p[2].isInstance(standing) && p[3] == int.class
                    && List.class.isAssignableFrom(p[4]) && p[5] == boolean.class) {
                    ctor.setAccessible(true);
                    return ctor.newInstance(
                        xp, streak, standing, xpDelta, Collections.emptyList(), Boolean.FALSE);
                }
            }
        } catch (Throwable t) {
            Utils.log("NativeTrainBridge.buildProgress skipped (" + t.getMessage() + ")");
        }
        return null;
    }

    /** Builds {@code NextTrainItemResult.Item(TrainItem, TrainProgress, isFreeview=false, PRO)}. */
    public static Object buildNextItemResult(TrainBank.Candidate c, int xp, int streak) {
        if (c == null) return null;
        try {
            Object bs = emptyBytes();
            Object pitchMove = buildMove(c.oppMove, bs);
            Object correctMove = buildMove(c.bestMove, bs);
            if (pitchMove == null || correctMove == null) return null;

            Class<?> colorCls = Class.forName("chesscom.chess.v1.Color");
            Object userColor = enumConst(colorCls, c.userWhite ? "COLOR_WHITE" : "COLOR_BLACK");
            Object challenge = buildChallenge(c, correctMove, bs);
            if (challenge == null) return null;

            Object source = buildSourcePosition(c, bs);

            Class<?> itemCls = Class.forName("chesscom.train_gateway.v1.TrainItem");
            Class<?> moveCls = Class.forName("chesscom.chess.v1.Move");
            Class<?> srcCls = Class.forName("chesscom.train_gateway.v1.TrainSourcePosition");
            Class<?> chalCls = Class.forName("chesscom.train.v1.TrainChallenge");
            Class<?> bsCls = bs.getClass();

            Constructor<?> itemCtor = itemCls.getDeclaredConstructor(
                String.class, String.class, colorCls, moveCls, srcCls, chalCls, bsCls);
            itemCtor.setAccessible(true);
            Object trainItem = itemCtor.newInstance(
                TrainHub.ITEM_PREFIX + c.id, c.prePitchFen, userColor, pitchMove, source, challenge, bs);

            Class<?> ctxCls = Class.forName("chesscom.train.v1.TrainMembershipContext");
            Object proCtx = enumConst(ctxCls, "TRAIN_MEMBERSHIP_CONTEXT_PRO");

            Object progress = buildProgress(xp, streak, 0);
            Class<?> resCls = Class.forName(clsNextItemSuccess());
            for (Constructor<?> ctor : resCls.getDeclaredConstructors()) {
                Class<?>[] p = ctor.getParameterTypes();
                if (p.length == 4 && p[0] == itemCls && p[2] == boolean.class && p[3] == ctxCls) {
                    ctor.setAccessible(true);
                    Object safeProgress = (progress != null && p[1].isInstance(progress)) ? progress : null;
                    return ctor.newInstance(trainItem, safeProgress, Boolean.FALSE, proCtx);
                }
            }
        } catch (Throwable t) {
            Utils.logError("NativeTrainBridge.buildNextItemResult failed", t);
        }
        return null;
    }

    /** Extracts server clock percentile from {@code GetChessPersonalityResponse}, or -1 if absent. */
    public static float extractServerClockPercentile(Object serverResponse) {
        if (serverResponse == null) return -1f;
        try {
            Object profile = serverResponse.getClass().getMethod("getProfile").invoke(serverResponse);
            if (profile == null) return -1f;
            Object clock = profile.getClass().getMethod("getClock").invoke(profile);
            if (clock == null) return -1f;
            Object pct = clock.getClass().getMethod("getPercentile").invoke(clock);
            if (pct instanceof Number) {
                float v = ((Number) pct).floatValue();
                if (!Float.isNaN(v) && v >= 0f && v <= 100f) return v;
            }
        } catch (Throwable ignored) {}
        return -1f;
    }

    /** Extracts server {@code ChessPersonality} enum if valid (not UNSPECIFIED), else null. */
    public static Object extractServerPersonality(Object serverResponse) {
        if (serverResponse == null) return null;
        try {
            Object profile = serverResponse.getClass().getMethod("getProfile").invoke(serverResponse);
            if (profile == null) return null;
            Object pers = profile.getClass().getMethod("getPersonality").invoke(profile);
            if (pers != null && !pers.toString().contains("UNSPECIFIED")) return pers;
        } catch (Throwable ignored) {}
        return null;
    }

    private static final class PersReflect {
        final Class<?> persCls;
        final Constructor<?> skillCtor;
        final Constructor<?> profCtor;
        final Constructor<?> respCtor;
        final Object bucketBad;
        final Object bucketAvg;
        final Object bucketGood;

        PersReflect(Class<?> bsCls) throws Exception {
            this.persCls = Class.forName("chesscom.stats.v1.ChessPersonality");
            Class<?> skillCls = Class.forName("chesscom.stats.v1.ChessPersonalitySkill");
            Class<?> bucketCls = Class.forName("chesscom.stats.v1.ChessPersonalitySkillBucket");
            Class<?> profCls = Class.forName("chesscom.stats.v1.ChessPersonalityProfile");
            Class<?> respCls = Class.forName("chesscom.stats.v1.GetChessPersonalityResponse");

            Constructor<?> sCtor = skillCls.getDeclaredConstructor(float.class, bucketCls, bsCls);
            sCtor.setAccessible(true);
            // Verified constructor order: (personality, openings, tactics, strategy, endgames, clock, unknownFields)
            Constructor<?> pCtor = profCls.getDeclaredConstructor(
                persCls, skillCls, skillCls, skillCls, skillCls, skillCls, bsCls);
            pCtor.setAccessible(true);
            Constructor<?> rCtor = respCls.getDeclaredConstructor(boolean.class, profCls, bsCls);
            rCtor.setAccessible(true);

            this.skillCtor = sCtor;
            this.profCtor = pCtor;
            this.respCtor = rCtor;
            this.bucketGood = enumConst(bucketCls, "CHESS_PERSONALITY_SKILL_BUCKET_GOOD");
            this.bucketAvg = enumConst(bucketCls, "CHESS_PERSONALITY_SKILL_BUCKET_AVERAGE");
            this.bucketBad = enumConst(bucketCls, "CHESS_PERSONALITY_SKILL_BUCKET_BAD");
        }
    }

    private static volatile PersReflect persReflect;

    /**
     * Builds native {@code GetChessPersonalityResponse} with our 5 live radar scores
     * {@code [openings, tactics, strategy, endgames, clock]} so Chess.com renders its own native
     * Chess Personality radar chart directly from 50-game history + Showshin Train practice.
     */
    public static Object buildPersonalityResponse(Object serverPersonality, float[] scores) {
        if (scores == null || scores.length < 5) return null;
        try {
            Object bs = emptyBytes();
            PersReflect ref = persReflect;
            if (ref == null) {
                ref = new PersReflect(bs.getClass());
                persReflect = ref;
            }

            Object pers = (serverPersonality != null && ref.persCls.isInstance(serverPersonality))
                ? serverPersonality
                : enumOrDefault(ref.persCls, derivePersonalityName(scores), "CHESS_PERSONALITY_GRAPPLER");

            Object[] skills = new Object[5];
            for (int i = 0; i < 5; i++) {
                float pct = Math.max(0f, Math.min(100f, scores[i]));
                Object bucket = pct >= 65f ? ref.bucketGood
                    : (pct >= 38f ? ref.bucketAvg : ref.bucketBad);
                skills[i] = ref.skillCtor.newInstance(pct, bucket, bs);
            }

            Object profile = ref.profCtor.newInstance(
                pers, skills[0], skills[1], skills[2], skills[3], skills[4], bs);
            return ref.respCtor.newInstance(Boolean.TRUE, profile, bs);
        } catch (Throwable t) {
            Utils.logError("NativeTrainBridge.buildPersonalityResponse failed", t);
            return null;
        }
    }

    static String derivePersonalityName(float[] s) {
        if (s[0] >= 78f && s[1] >= 78f && s[2] >= 78f && s[3] >= 78f) return "CHESS_PERSONALITY_MACHINE";
        int top = 0;
        float min = s[0], max = s[0];
        for (int i = 1; i < 5; i++) {
            if (s[i] > s[top]) top = i;
            if (s[i] < min) min = s[i];
            if (s[i] > max) max = s[i];
        }
        if (max - min < 6f) return "CHESS_PERSONALITY_GRAPPLER";
        switch (top) {
            case 1: return s[0] >= 65f ? "CHESS_PERSONALITY_ASSASSIN" : "CHESS_PERSONALITY_MAGICIAN";
            case 2: return s[3] >= 65f ? "CHESS_PERSONALITY_ANACONDA" : "CHESS_PERSONALITY_MASTERMIND";
            case 3: return "CHESS_PERSONALITY_TECHNICIAN";
            case 0: return "CHESS_PERSONALITY_PROFESSOR";
            default: return "CHESS_PERSONALITY_SWINDLER";
        }
    }

    /** Maps a native {@code TrainGame} object to our category int. */
    public static int categoryFromTrainGame(Object trainGame) {
        if (trainGame == null) return TrainBank.CAT_BLUNDER;
        String name = trainGame.getClass().getName();
        if (name.endsWith("RetryMisses")) return TrainBank.CAT_MISS;
        if (name.endsWith("OpeningMistakes")) return TrainBank.CAT_OPENING;
        if (name.endsWith("EndgameMistakes")) return TrainBank.CAT_ENDGAME;
        if (name.endsWith("StrategyMistakes")) return TrainBank.CAT_STRATEGY;
        return TrainBank.CAT_BLUNDER;
    }

    /**
     * Builds {@code TrainSourcePosition} so Chess.com's native "Your Blunder / Your Miss" dropdown
     * shows the user's real game details (opponent, rating, time class, date, and played blunder).
     */
    private static Object buildSourcePosition(TrainBank.Candidate c, Object bs) {
        boolean hasPlayed = c.playedMove != null && c.playedMove.length() >= 4;
        boolean hasOpp = c.opponent != null && !c.opponent.isEmpty();
        if (!hasPlayed && !hasOpp) return null;
        try {
            Object playedMove = hasPlayed ? buildMove(c.playedMove, bs) : null;
            Object oppView = null;
            if (hasOpp) {
                Class<?> pvCls = Class.forName("chesscom.train_gateway.v1.TrainSourcePosition$PlayerView");
                Class<?> bsCls = bs.getClass();
                for (Constructor<?> ctor : pvCls.getDeclaredConstructors()) {
                    Class<?>[] p = ctor.getParameterTypes();
                    if (p.length == 8 && p[0] == String.class && p[1] == String.class
                        && p[2] == int.class && p[7] == bsCls) {
                        ctor.setAccessible(true);
                        oppView = ctor.newInstance("", c.opponent, c.opponentRating, null, null, null, null, bs);
                        break;
                    }
                }
            }

            Class<?> tcCls = Class.forName("chesscom.chess.v1.TimeClass");
            Object timeClass = mapTimeClass(tcCls, c.timeClass);

            Class<?> resCls = Class.forName("chesscom.game_storage.v2.PlayerResult");
            Object playerResult = mapPlayerResult(resCls, c.playerResult);

            Instant endInstant = c.endTimeSec > 0 ? Instant.ofEpochSecond(c.endTimeSec) : null;
            Object timeControl = buildTimeControl(c.timeControl, bs);
            Integer rating = c.playerRating > 0 ? c.playerRating : null;
            String gameId = c.gameId.isEmpty() ? ("local-" + c.id) : c.gameId;

            Class<?> srcCls = Class.forName("chesscom.train_gateway.v1.TrainSourcePosition");
            Class<?> bsCls = bs.getClass();
            for (Constructor<?> ctor : srcCls.getDeclaredConstructors()) {
                Class<?>[] p = ctor.getParameterTypes();
                if (p.length == 10 && p[0] == String.class && p[1] == int.class
                    && p[5] == tcCls && p[7] == resCls && p[9] == bsCls) {
                    ctor.setAccessible(true);
                    Object safeTc = (timeControl != null && p[4].isInstance(timeControl)) ? timeControl : null;
                    return ctor.newInstance(
                        gameId, Math.max(1, c.ply), playedMove, endInstant, safeTc,
                        timeClass, oppView, playerResult, rating, bs);
                }
            }
        } catch (Throwable t) {
            Utils.log("NativeTrainBridge: TrainSourcePosition skipped (" + t.getMessage() + ")");
        }
        return null;
    }

    /**
     * Parses Chess.com public API {@code time_control} strings:
     * <ul>
     *   <li>{@code "60"} -> {@code [0, 60000, 0]} (BaseTimeControl)</li>
     *   <li>{@code "180+2"} -> {@code [0, 180000, 2000]} (BaseTimeControl)</li>
     *   <li>{@code "1/86400"} -> {@code [1, 1, 0]} (DailyTimeControl, days per turn)</li>
     *   <li>{@code "1/259200"} -> {@code [1, 3, 0]} (DailyTimeControl)</li>
     * </ul>
     */
    static long[] parseTimeControl(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        try {
            int slash = s.indexOf('/');
            if (slash > 0) {
                long sec = Long.parseLong(s.substring(slash + 1).trim());
                if (sec <= 0) return null;
                long days = Math.max(1L, Math.round(sec / 86_400.0));
                return new long[]{1L, days, 0L};
            }
            int plus = s.indexOf('+');
            if (plus > 0) {
                long baseSec = Long.parseLong(s.substring(0, plus).trim());
                long incSec = Long.parseLong(s.substring(plus + 1).trim());
                if (baseSec < 0 || incSec < 0) return null;
                return new long[]{0L, baseSec * 1000L, incSec * 1000L};
            }
            long baseSec = Long.parseLong(s);
            if (baseSec <= 0) return null;
            return new long[]{0L, baseSec * 1000L, 0L};
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Object buildTimeControl(String raw, Object bs) {
        long[] parsed = parseTimeControl(raw);
        if (parsed == null) return null;
        try {
            Class<?> bsCls = bs.getClass();
            Class<?> baseCls = Class.forName("chesscom.chess.v1.BaseTimeControl");
            Class<?> dailyCls = Class.forName("chesscom.chess.v1.DailyTimeControl");
            Object base = null;
            Object daily = null;
            if (parsed[0] == 1L) {
                Constructor<?> dc = dailyCls.getDeclaredConstructor(int.class, bsCls);
                dc.setAccessible(true);
                daily = dc.newInstance((int) parsed[1], bs);
            } else {
                Constructor<?> bc = baseCls.getDeclaredConstructor(long.class, long.class, bsCls);
                bc.setAccessible(true);
                base = bc.newInstance(parsed[1], parsed[2], bs);
            }
            Class<?> tcCls = Class.forName("chesscom.chess.v1.TimeControl");
            for (Constructor<?> ctor : tcCls.getDeclaredConstructors()) {
                Class<?>[] p = ctor.getParameterTypes();
                if (p.length == 5 && p[0] == baseCls && p[1] == dailyCls && p[4] == bsCls) {
                    ctor.setAccessible(true);
                    return ctor.newInstance(base, daily, null, null, bs);
                }
            }
        } catch (Throwable t) {
            Utils.log("NativeTrainBridge: TimeControl skipped (" + t.getMessage() + ")");
        }
        return null;
    }

    private static Object mapTimeClass(Class<?> tcCls, String raw) {
        if (raw != null) {
            String s = raw.toLowerCase(Locale.US);
            if ("bullet".equals(s)) return enumOrDefault(tcCls, "TIME_CLASS_BULLET", "TIME_CLASS_UNSPECIFIED");
            if ("blitz".equals(s)) return enumOrDefault(tcCls, "TIME_CLASS_BLITZ", "TIME_CLASS_UNSPECIFIED");
            if ("rapid".equals(s)) return enumOrDefault(tcCls, "TIME_CLASS_RAPID", "TIME_CLASS_UNSPECIFIED");
            if ("daily".equals(s)) return enumOrDefault(tcCls, "TIME_CLASS_DAILY", "TIME_CLASS_UNSPECIFIED");
        }
        return enumConst(tcCls, "TIME_CLASS_UNSPECIFIED");
    }

    private static Object mapPlayerResult(Class<?> resCls, String raw) {
        if ("win".equalsIgnoreCase(raw)) return enumOrDefault(resCls, "PLAYER_RESULT_WIN", "PLAYER_RESULT_UNSPECIFIED");
        if ("draw".equalsIgnoreCase(raw)) return enumOrDefault(resCls, "PLAYER_RESULT_DRAW", "PLAYER_RESULT_UNSPECIFIED");
        if ("lose".equalsIgnoreCase(raw)) return enumOrDefault(resCls, "PLAYER_RESULT_LOSE", "PLAYER_RESULT_UNSPECIFIED");
        return enumConst(resCls, "PLAYER_RESULT_UNSPECIFIED");
    }

    private static Object buildMove(String uci, Object bs) throws Exception {
        if (uci == null || uci.length() < 4) return null;
        String fromSq = "SQUARE_" + uci.substring(0, 2).toUpperCase(Locale.US);
        String toSq = "SQUARE_" + uci.substring(2, 4).toUpperCase(Locale.US);

        Class<?> sqCls = Class.forName("chesscom.chess.v1.Square");
        Object from = enumConst(sqCls, fromSq);
        Object to = enumConst(sqCls, toSq);
        if (from == null || to == null) return null;

        Class<?> promoCls = Class.forName("chesscom.chess.v1.PromotionPieceType");
        Object promo = null;
        if (uci.length() >= 5) {
            switch (Character.toLowerCase(uci.charAt(4))) {
                case 'q': promo = enumConst(promoCls, "PROMOTION_PIECE_TYPE_QUEEN"); break;
                case 'r': promo = enumConst(promoCls, "PROMOTION_PIECE_TYPE_ROOK"); break;
                case 'b': promo = enumConst(promoCls, "PROMOTION_PIECE_TYPE_BISHOP"); break;
                case 'n': promo = enumConst(promoCls, "PROMOTION_PIECE_TYPE_KNIGHT"); break;
                default: break;
            }
        }

        Class<?> moveCls = Class.forName("chesscom.chess.v1.Move");
        Class<?> bsCls = bs.getClass();
        for (Constructor<?> ctor : moveCls.getDeclaredConstructors()) {
            Class<?>[] p = ctor.getParameterTypes();
            if (p.length == 9 && p[0] == sqCls && p[1] == sqCls && p[2] == promoCls && p[8] == bsCls) {
                ctor.setAccessible(true);
                return ctor.newInstance(from, to, promo, null, null, null, null, null, bs);
            }
        }
        return null;
    }

    private static Object buildChallenge(TrainBank.Candidate cand, Object correctMove, Object bs) throws Exception {
        Class<?> moveCls = Class.forName("chesscom.chess.v1.Move");
        Class<?> bsCls = bs.getClass();
        Class<?> missCls = Class.forName("chesscom.train.v1.TrainMissChallenge");
        Class<?> blunderCls = Class.forName("chesscom.train.v1.TrainBlunderChallenge");
        Class<?> openCls = Class.forName("chesscom.train.v1.TrainOpeningMistakeChallenge");
        Class<?> stratCls = Class.forName("chesscom.train.v1.TrainStrategyMistakeChallenge");
        Class<?> endCls = Class.forName("chesscom.train.v1.TrainEndgameMistakeChallenge");

        Object miss = null, blunder = null, opening = null, strategy = null, endgame = null;
        int category = cand.category;
        if (category == TrainBank.CAT_MISS) {
            Class<?> bucketCls = Class.forName("chesscom.train.v1.TrainChallengeBucket");
            Class<?> themeCls = Class.forName("chesscom.train.v1.TrainTacticalTheme");
            Object bucket = enumOrDefault(bucketCls, cand.bucket, "TRAIN_CHALLENGE_BUCKET_TACTICS");
            Object theme = enumOrNull(themeCls, cand.theme);
            Constructor<?> c = missCls.getDeclaredConstructor(
                bucketCls, themeCls, moveCls, boolean.class, bsCls);
            c.setAccessible(true);
            miss = c.newInstance(bucket, theme, correctMove, Boolean.valueOf(cand.isCritical), bs);
        } else if (category == TrainBank.CAT_OPENING) {
            Class<?> themeCls = Class.forName("chesscom.train.v1.TrainOpeningTheme");
            Object theme = enumOrDefault(themeCls, cand.theme, "TRAIN_OPENING_THEME_MISSES_DEVELOPS");
            Constructor<?> c = openCls.getDeclaredConstructor(int.class, themeCls, moveCls, bsCls);
            c.setAccessible(true);
            opening = c.newInstance(0, theme, correctMove, bs);
        } else if (category == TrainBank.CAT_ENDGAME) {
            Class<?> themeCls = Class.forName("chesscom.train.v1.TrainEndgameTheme");
            Object theme = enumOrDefault(themeCls, cand.theme, "TRAIN_ENDGAME_THEME_OTHER");
            Constructor<?> c = endCls.getDeclaredConstructor(themeCls, moveCls, bsCls);
            c.setAccessible(true);
            endgame = c.newInstance(theme, correctMove, bs);
        } else if (category == TrainBank.CAT_STRATEGY) {
            Class<?> posTypeCls = Class.forName("chesscom.train.v1.TrainPositionType");
            Class<?> posAttrCls = Class.forName("chesscom.train.v1.TrainPositionAttribute");
            Class<?> themeCls = Class.forName("chesscom.train.v1.TrainStrategyTheme");
            Object posType = enumConst(posTypeCls, "TRAIN_POSITION_TYPE_SEMI_OPEN");
            Object posAttr = enumConst(posAttrCls, "TRAIN_POSITION_ATTRIBUTE_ACTIVE_PIECE_ADVANTAGE");
            Object theme = enumOrDefault(themeCls, cand.theme, "TRAIN_STRATEGY_THEME_UNSPECIFIED");
            Constructor<?> c = stratCls.getDeclaredConstructor(posTypeCls, posAttrCls, themeCls, moveCls, bsCls);
            c.setAccessible(true);
            strategy = c.newInstance(posType, posAttr, theme, correctMove, bs);
        } else {
            Class<?> bucketCls = Class.forName("chesscom.train.v1.TrainChallengeBucket");
            Class<?> themeCls = Class.forName("chesscom.train.v1.TrainTacticalTheme");
            Object bucket = enumOrDefault(bucketCls, cand.bucket, "TRAIN_CHALLENGE_BUCKET_TACTICS");
            Object theme = enumOrNull(themeCls, cand.theme);
            Constructor<?> c = blunderCls.getDeclaredConstructor(bucketCls, themeCls, moveCls, bsCls);
            c.setAccessible(true);
            blunder = c.newInstance(bucket, theme, correctMove, bs);
        }

        Class<?> chalCls = Class.forName("chesscom.train.v1.TrainChallenge");
        Constructor<?> ctor = chalCls.getDeclaredConstructor(
            missCls, blunderCls, openCls, stratCls, endCls, bsCls);
        ctor.setAccessible(true);
        return ctor.newInstance(miss, blunder, opening, strategy, endgame, bs);
    }

    private static Object emptyBytes() throws Exception {
        if (emptyByteString == null) {
            Class<?> bsCls = Class.forName("okio.ByteString");
            Constructor<?> c = bsCls.getDeclaredConstructor(byte[].class);
            c.setAccessible(true);
            emptyByteString = c.newInstance((Object) new byte[0]);
        }
        return emptyByteString;
    }

    private static Object getSingleton(String className) throws Exception {
        Class<?> c = Class.forName(className);
        for (Field f : c.getDeclaredFields()) {
            if (f.getType() == c) {
                f.setAccessible(true);
                Object v = f.get(null);
                if (v != null) return v;
            }
        }
        return null;
    }

    private static void addSingleton(Set<Object> set, String className) throws Exception {
        Object v = getSingleton(className);
        if (v != null) set.add(v);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object enumConst(Class<?> enumClass, String name) {
        return Enum.valueOf((Class<? extends Enum>) enumClass, name);
    }

    private static Object enumOrDefault(Class<?> enumClass, String name, String fallback) {
        if (name != null && !name.isEmpty()) {
            try { return enumConst(enumClass, name); } catch (Throwable ignored) {}
        }
        return enumConst(enumClass, fallback);
    }

    private static Object enumOrNull(Class<?> enumClass, String name) {
        if (name == null || name.isEmpty()) return null;
        try { return enumConst(enumClass, name); } catch (Throwable ignored) { return null; }
    }

    private static String wayNameFor(int category) {
        switch (category) {
            case TrainBank.CAT_MISS: return "RETRY_MISSES";
            case TrainBank.CAT_OPENING: return "OPENING_MISTAKES";
            case TrainBank.CAT_ENDGAME: return "ENDGAME_MISTAKES";
            case TrainBank.CAT_STRATEGY: return "STRATEGY_MISTAKES";
            default: return "RETRY_BLUNDERS";
        }
    }
}
