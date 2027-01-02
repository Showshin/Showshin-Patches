package app.showshin.extension.chesscom.train;

import android.content.Context;
import android.content.SharedPreferences;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;

import app.showshin.extension.chesscom.Features;
import app.showshin.extension.chesscom.Utils;
import app.showshin.extension.chesscom.settings.Strings;

/**
 * Unlocks Chess.com's native Train screen and feeds weighted-random forgetting-curve challenges
 * directly into Chess.com's native {@code TrainGameActivity} when the account's real (unspoofed)
 * Chess.com subscription is not Diamond/Staff (or when forced in Settings).
 */
public final class TrainHub {
    public static final int MODE_AUTO = 0;
    public static final int MODE_ALWAYS_SHOWSHIN = 1;
    public static final int MODE_NATIVE = 2;

    static final String ITEM_PREFIX = "showshin:";

    /** Chess.com PremiumStatus.intVal values from com.chess.entities.PremiumStatus. */
    private static final int TIER_UNKNOWN = -1;
    private static final int TIER_BASIC = 0;
    private static final int TIER_GOLD = 1;
    private static final int TIER_PLATINUM = 2;
    private static final int TIER_DIAMOND = 3;
    private static final int TIER_STAFF = 4;
    private static final int TIER_NO_ADS = 5;

    private static final String KEY_MODE = "train_hub_mode";
    private static final long TIER_CACHE_MS = 30_000L;

    private static volatile WeakReference<Object> lastSessionHolder = new WeakReference<>(null);
    private static volatile WeakReference<Object> lastTrainHomeVm = new WeakReference<>(null);
    private static volatile Method cachedLoadPersonalityMethod;
    private static final Object PERSONALITY_LOCK = new Object();
    private static String cachedServerUser = "";
    private static boolean serverPersonalityFetched;
    private static float cachedServerClockPct = -1f;
    private static Object cachedServerPersonality;
    private static Object lastLocalPersonality;
    private static final Object[] LOCAL_BUILT_RING = new Object[4];
    private static int localBuiltCursor;
    private static boolean radarDirty = true;
    private static volatile android.os.Handler mainHandler;
    private static volatile int cachedRealTier = TIER_UNKNOWN;
    private static volatile long lastTierCheckMs;
    private static final java.util.Map<Class<?>, Field> STORE_FIELDS = new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile Method cachedGetSession;
    private static volatile Method cachedPremiumGetter;

    private TrainHub() {}

    public static boolean enabled() {
        return Features.trainHubPatched() && Features.isEnabled(Features.TRAIN_HUB);
    }

    public static int mode() {
        SharedPreferences prefs = Features.preferences();
        int m = prefs == null ? MODE_AUTO : prefs.getInt(KEY_MODE, MODE_AUTO);
        return (m < MODE_AUTO || m > MODE_NATIVE) ? MODE_AUTO : m;
    }

    public static void setMode(int mode) {
        SharedPreferences prefs = Features.preferences();
        if (prefs != null) prefs.edit().putInt(KEY_MODE, mode).apply();
    }

    /** Called at the end of HomeViewModel.<init> on every app launch. */
    public static void onHomeCreated(Object homeVm) {
        if (homeVm == null) return;
        lastSessionHolder = new WeakReference<>(homeVm);
        lastTierCheckMs = 0L;
        refreshRealTier(homeVm);
        if (isActive(homeVm)) {
            Context ctx = Utils.context();
            if (ctx != null) {
                mainHandler().postDelayed(() -> RecentGamesHarvester.triggerAsync(ctx, false), 6_000L);
            }
        }
    }

    private static android.os.Handler mainHandler() {
        android.os.Handler h = mainHandler;
        if (h == null) {
            h = new android.os.Handler(android.os.Looper.getMainLooper());
            mainHandler = h;
        }
        return h;
    }

    /** Marks cached local radar response dirty so the next Train Hub load recomputes fresh scores. */
    public static void invalidateRadar() {
        synchronized (PERSONALITY_LOCK) {
            radarDirty = true;
        }
    }

    /** Re-reads the real unspoofed Chess.com subscription tier from SessionStore.getSession(). */
    public static int refreshRealTier(Object holder) {
        if (holder != null) lastSessionHolder = new WeakReference<>(holder);
        else holder = lastSessionHolder.get();
        if (holder == null) return cachedRealTier;
        long now = android.os.SystemClock.uptimeMillis();
        if (cachedRealTier != TIER_UNKNOWN && lastTierCheckMs > 0 && now - lastTierCheckMs < TIER_CACHE_MS) {
            return cachedRealTier;
        }
        try {
            Object store = findSessionStore(holder);
            if (store == null) return cachedRealTier;
            Method getSess = cachedGetSession;
            if (getSess == null || !getSess.getDeclaringClass().isInstance(store)) {
                getSess = store.getClass().getMethod("getSession");
                cachedGetSession = getSess;
            }
            Object session = getSess.invoke(store);
            if (session == null) {
                cachedRealTier = TIER_BASIC;
                lastTierCheckMs = now;
                return cachedRealTier;
            }
            Method premGetter = cachedPremiumGetter;
            if (premGetter == null || !premGetter.getDeclaringClass().isInstance(session)) {
                for (Method m : session.getClass().getMethods()) {
                    if (m.getParameterTypes().length == 0
                        && (m.getReturnType() == int.class || m.getReturnType() == Integer.class)
                        && m.getName().toLowerCase(Locale.ROOT).contains("premium_status")) {
                        premGetter = m;
                        cachedPremiumGetter = m;
                        break;
                    }
                }
            }
            if (premGetter != null) {
                Object val = premGetter.invoke(session);
                if (val instanceof Number) {
                    int prev = cachedRealTier;
                    cachedRealTier = ((Number) val).intValue();
                    lastTierCheckMs = now;
                    if (prev != cachedRealTier) {
                        Utils.log("TrainHub: real Chess.com tier=" + realPlanName() + " (" + cachedRealTier + ")");
                    }
                    return cachedRealTier;
                }
            }
        } catch (Throwable t) {
            Utils.logError("TrainHub tier check failed", t);
        }
        return cachedRealTier;
    }

    private static Object findSessionStore(Object holder) throws Exception {
        Class<?> cls = holder.getClass();
        Field cached = STORE_FIELDS.get(cls);
        if (cached != null) return cached.get(holder);
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if ("com.chess.net.v1.users.SessionStore".equals(f.getType().getName())) {
                    f.setAccessible(true);
                    STORE_FIELDS.put(cls, f);
                    return f.get(holder);
                }
            }
        }
        return null;
    }

    /** True when the account's real server subscription includes native Diamond Train. */
    public static boolean hasRealDiamond(Object holder) {
        int tier = refreshRealTier(holder);
        return tier == TIER_DIAMOND || tier == TIER_STAFF;
    }

    /** Human-readable name of the detected real Chess.com plan. */
    public static String realPlanName() {
        int tier = cachedRealTier;
        if (tier == TIER_UNKNOWN) tier = refreshRealTier(null);
        switch (tier) {
            case TIER_BASIC: return "Free";
            case TIER_NO_ADS: return "No Ads";
            case TIER_GOLD: return "Gold";
            case TIER_PLATINUM: return "Platinum";
            case TIER_DIAMOND: return "Diamond";
            case TIER_STAFF: return "Staff";
            default: return "Free";
        }
    }

    /** Whether Showshin should unlock & power native Train for the current account. */
    public static boolean isActive(Object holder) {
        if (!enabled()) return false;
        int m = mode();
        if (m == MODE_NATIVE) return false;
        if (m == MODE_ALWAYS_SHOWSHIN) return true;
        return !hasRealDiamond(holder);
    }

    /** Keeps the native Train tab from being redirected to Watch on non-experiment accounts. */
    public static boolean keepsTrainRoute(Object tab) {
        if (tab == null || !isActive(null)) return false;
        return tab.getClass().getName().endsWith("$Train");
    }

    /** Hooked at TrainEligibilityImpl.f/c/d: unlocks native Train UI & all 5 modes. */
    public static boolean forceEligible(Object eligibilityImpl) {
        return isActive(eligibilityImpl);
    }

    /** Hooked at TrainRepositoryImpl.getTrainAccess: returns Pro access with all 5 TrainGames. */
    public static Object interceptAccess(Object repo) {
        if (!isActive(repo)) return null;
        return NativeTrainBridge.buildProAccess();
    }

    /** Replaces the long Train Hub Retry CTA button text with a concise localized "Train" label. */
    public static String ctaLabel(Object cta, String original) {
        if (!isActive(null) || !NativeTrainBridge.isRetryCta(cta)) return original;
        return Strings.t("Train");
    }

    /** Picks a random practice mode across all 5 TrainGame modes when tapping the main Train CTA. */
    public static Object randomizeCtaGame(Object original) {
        if (!isActive(null)) return original;
        Object picked = NativeTrainBridge.randomTrainGame(original);
        if (picked != null) {
            Utils.log("TrainHub: random CTA -> " + picked.getClass().getSimpleName());
        }
        return picked != null ? picked : original;
    }

    /** Registers the live {@code TrainHomeViewModel} so radar chart updates live after practice/scans. */
    public static void onTrainHomeVm(Object vm, String loadMethodName) {
        if (vm == null) return;
        lastTrainHomeVm = new WeakReference<>(vm);
        if (loadMethodName != null && !loadMethodName.isEmpty()) {
            Method cur = cachedLoadPersonalityMethod;
            if (cur == null || !cur.getDeclaringClass().isInstance(vm) || !cur.getName().equals(loadMethodName)) {
                try {
                    Method m = vm.getClass().getDeclaredMethod(loadMethodName);
                    m.setAccessible(true);
                    cachedLoadPersonalityMethod = m;
                } catch (Throwable ignored) {}
            }
        }
    }

    /** Triggers a zero-network live radar refresh on the currently open {@code TrainHomeViewModel}. */
    public static void refreshPersonalityIfAttached() {
        synchronized (PERSONALITY_LOCK) {
            radarDirty = true;
        }
        if (!isActive(null)) return;
        Object vm = lastTrainHomeVm.get();
        Method m = cachedLoadPersonalityMethod;
        if (vm == null || m == null) return;
        mainHandler().post(() -> {
            try {
                m.invoke(vm);
            } catch (Throwable ignored) {}
        });
    }

    private static void syncServerPersonalityUserLocked(String user) {
        if (!user.equalsIgnoreCase(cachedServerUser)) {
            cachedServerUser = user;
            serverPersonalityFetched = false;
            cachedServerClockPct = -1f;
            cachedServerPersonality = null;
            lastLocalPersonality = null;
            for (int i = 0; i < LOCAL_BUILT_RING.length; i++) LOCAL_BUILT_RING[i] = null;
            radarDirty = true;
        }
    }

    private static boolean isLocalResponseLocked(Object resp) {
        if (resp == null) return false;
        if (resp == lastLocalPersonality) return true;
        for (Object r : LOCAL_BUILT_RING) {
            if (r == resp) return true;
        }
        return false;
    }

    /**
     * Hooked at the start of {@code TrainStatsServiceImpl$getChessPersonality$2.invokeSuspend}
     * (only when {@code label == 0}): skips redundant network fetches after the first baseline load
     * and returns the cached response in O(1) when neither practice nor game history changed.
     */
    public static Object cachedPersonalityOverride() {
        if (!isActive(null)) return null;
        Context ctx = Utils.context();
        String user = chesscomUsername(ctx);
        synchronized (PERSONALITY_LOCK) {
            syncServerPersonalityUserLocked(user);
            if (!serverPersonalityFetched) return null;
            if (!radarDirty && lastLocalPersonality != null) return lastLocalPersonality;
        }
        return buildLocalPersonality(ctx, user);
    }

    /**
     * Hooked right after server response cast in {@code TrainHomeViewModel$loadChessPersonality$1}:
     * blends 50-game history + Showshin Train practice performance into the 5-axis radar chart.
     * Short-circuits immediately if {@code serverResponse} is already one of our locally-built
     * responses (prevents clock feedback drift, personality lock-in & main-thread rework).
     */
    public static Object interceptPersonality(Object serverResponse) {
        if (!isActive(null)) return serverResponse;
        Context ctx = Utils.context();
        String user = chesscomUsername(ctx);
        synchronized (PERSONALITY_LOCK) {
            if (isLocalResponseLocked(serverResponse)) return serverResponse;
            syncServerPersonalityUserLocked(user);
            if (serverResponse != null) {
                float clk = NativeTrainBridge.extractServerClockPercentile(serverResponse);
                if (clk >= 0f) cachedServerClockPct = clk;
                Object pers = NativeTrainBridge.extractServerPersonality(serverResponse);
                if (pers != null) cachedServerPersonality = pers;
            }
            serverPersonalityFetched = true;
            radarDirty = true;
        }
        Object built = buildLocalPersonality(ctx, user);
        return built != null ? built : serverResponse;
    }

    private static Object buildLocalPersonality(Context ctx, String user) {
        if (ctx == null) return null;
        float clockBaseline;
        Object serverPers;
        synchronized (PERSONALITY_LOCK) {
            // Clear dirty flag before computing so concurrent mutations during compute stay marked dirty.
            radarDirty = false;
            clockBaseline = cachedServerClockPct;
            serverPers = cachedServerPersonality;
        }
        float[] scores = TrainMemory.computeRadarScores(ctx, clockBaseline);
        Utils.log("TrainHub: radar scores O=" + (int) scores[0] + " T=" + (int) scores[1]
            + " S=" + (int) scores[2] + " E=" + (int) scores[3] + " C=" + (int) scores[4]);
        Object resp = NativeTrainBridge.buildPersonalityResponse(serverPers, scores);
        synchronized (PERSONALITY_LOCK) {
            if (resp != null && user.equalsIgnoreCase(cachedServerUser)) {
                lastLocalPersonality = resp;
                LOCAL_BUILT_RING[localBuiltCursor] = resp;
                localBuiltCursor = (localBuiltCursor + 1) % LOCAL_BUILT_RING.length;
            } else if (resp == null) {
                radarDirty = true;
            }
        }
        return resp;
    }

    /** Hooked at TrainRepositoryImpl.getTrainAvailability: unlocks all 5 categories + smart CTA. */
    public static Object interceptAvailability(Object repo) {
        if (!isActive(repo)) return null;
        Context ctx = Utils.context();
        if (ctx != null) RecentGamesHarvester.triggerAsync(ctx, false);
        int recommended = TrainMemory.mostUrgentCategory(ctx);
        return NativeTrainBridge.buildAvailability(recommended);
    }

    /**
     * Hooked at TrainRepositoryImpl.getNextTrainItem: picks a weighted-random forgetting-curve
     * challenge and wraps it in a native {@code TrainItem} for Chess.com's {@code TrainGameActivity}.
     */
    public static Object interceptNextItem(Object repo, Object trainGame, String previousItemId) {
        if (!isActive(repo)) return null;
        Context ctx = Utils.context();
        int category = NativeTrainBridge.categoryFromTrainGame(trainGame);
        TrainBank.Candidate picked = TrainMemory.pickNext(ctx, category, previousItemId);
        if (picked == null) return null;
        Utils.log("TrainHub: picked cat=" + category + " id=" + picked.id
            + " personal=" + picked.personal + " move=" + picked.oppMove + "->" + picked.bestMove);
        return NativeTrainBridge.buildNextItemResult(picked, TrainMemory.xp(), TrainMemory.streak());
    }

    /** True when {@code submitMove} must be handled locally instead of hitting Chess.com's server. */
    public static boolean isSubmitHandled(Object repo, String itemId) {
        boolean isLocalItem = itemId != null && itemId.startsWith(ITEM_PREFIX);
        return isLocalItem || isActive(repo);
    }

    /**
     * Records the move outcome in our FSRS v5 scheduler and returns a live native
     * {@code TrainProgress} object so Chess.com animates the yellow XP bar & flame streak.
     */
    public static Object handleSubmitMove(String itemId, boolean isCorrect) {
        Context ctx = Utils.context();
        int delta = TrainMemory.recordOutcome(ctx, itemId, isCorrect);
        int xp = TrainMemory.xp();
        int streak = TrainMemory.streak();
        Utils.log("TrainHub: recorded id=" + itemId + " correct=" + isCorrect
            + " xp=" + xp + " (+" + delta + ") streak=" + streak);
        refreshPersonalityIfAttached();
        return NativeTrainBridge.buildProgress(xp, streak, delta);
    }

    /** Signed-in Chess.com username from session preferences, or empty string. */
    public static String chesscomUsername(Context context) {
        if (context == null) return "";
        try {
            SharedPreferences sp = context.getSharedPreferences("com.chess.app.session_preferences", Context.MODE_PRIVATE);
            String u = sp.getString("pref_username", "");
            return u == null ? "" : u.trim();
        } catch (Throwable ignored) {
            return "";
        }
    }
}
