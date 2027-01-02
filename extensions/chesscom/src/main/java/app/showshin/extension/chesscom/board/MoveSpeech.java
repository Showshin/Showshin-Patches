package app.showshin.extension.chesscom.board;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.view.MotionEvent;
import android.view.View;

import java.util.Arrays;
import java.util.Locale;

import app.showshin.extension.chesscom.Features;
import app.showshin.extension.chesscom.Utils;
import app.showshin.extension.chesscom.gamereview.BoardUtil;
import app.showshin.extension.chesscom.lichesspuzzle.San;

/**
 * Built-in Android Text-to-Speech announcer for chess moves and tapped square coordinates.
 * Works offline with zero external libraries.
 */
public final class MoveSpeech {
    private static final String SPEAK_MOVES = "move_speech_moves";
    private static final String SPEAK_TAP = "move_speech_tap";
    private static final String RATE = "move_speech_rate";

    public static final float[] RATES = {0.85f, 1.0f, 1.25f, 1.5f};
    public static final String[] RATE_NAMES = {"0.85x", "1x", "1.25x", "1.5x"};

    /** Short debounce on move updates so fast Game Review scrubbing only reads where you stop. */
    private static final long MOVE_DEBOUNCE_MS = 120L;
    /** Avoid double-speaking when tapping a square to make a pawn move (e.g. "E 4" then "E 4"). */
    private static final long DEDUP_MS = 650L;
    /** Drop queued first utterance if TTS engine takes too long to initialize. */
    private static final long INIT_PENDING_TTL_MS = 2_000L;

    private static final Object STATE_LOCK = new Object();

    private static Handler main;
    private static TextToSpeech tts;
    private static boolean ttsInitializing;
    private static boolean ttsReady;
    private static boolean ttsUnavailable;
    private static String pendingText;
    private static long pendingAt;
    private static Runnable pendingMove;

    private static int lastActivityId;
    private static String lastFen;
    private static char[] lastBoard;
    private static int lastPly = -1;

    private static String lastSpoken;
    private static long lastSpokenAt;

    private MoveSpeech() {}

    private static Handler main() {
        if (main == null) main = new Handler(Looper.getMainLooper());
        return main;
    }

    public static boolean enabled() {
        return Features.moveSpeechPatched() && Features.isEnabled(Features.MOVE_SPEECH);
    }

    public static boolean movesEnabled() {
        return enabled() && speakMoves();
    }

    public static boolean tapEnabled() {
        return enabled() && speakTap();
    }

    public static boolean speakMoves() {
        SharedPreferences prefs = Features.preferences();
        return prefs == null || prefs.getBoolean(SPEAK_MOVES, true);
    }

    public static void setSpeakMoves(boolean on) {
        SharedPreferences prefs = Features.preferences();
        if (prefs != null) prefs.edit().putBoolean(SPEAK_MOVES, on).apply();
        if (!on) resetPosition();
    }

    public static boolean speakTap() {
        SharedPreferences prefs = Features.preferences();
        return prefs == null || prefs.getBoolean(SPEAK_TAP, true);
    }

    public static void setSpeakTap(boolean on) {
        SharedPreferences prefs = Features.preferences();
        if (prefs != null) prefs.edit().putBoolean(SPEAK_TAP, on).apply();
    }

    public static int rateIndex() {
        SharedPreferences prefs = Features.preferences();
        int idx = prefs == null ? 1 : prefs.getInt(RATE, 1);
        return Math.max(0, Math.min(RATES.length - 1, idx));
    }

    public static void setRateIndex(int index) {
        int clamped = Math.max(0, Math.min(RATES.length - 1, index));
        SharedPreferences prefs = Features.preferences();
        if (prefs != null) prefs.edit().putInt(RATE, clamped).apply();
        main().post(() -> {
            if (tts != null && ttsReady) tts.setSpeechRate(RATES[clamped]);
        });
    }

    public static void stop() {
        resetPosition();
        main().post(() -> {
            if (pendingMove != null) {
                main().removeCallbacks(pendingMove);
                pendingMove = null;
            }
            pendingText = null;
            if (tts != null && ttsReady) {
                try {
                    tts.stop();
                } catch (Throwable ignored) {}
            }
        });
    }

    private static void resetPosition() {
        synchronized (STATE_LOCK) {
            lastActivityId = 0;
            lastFen = null;
            lastBoard = null;
            lastPly = -1;
        }
    }

    /** Speaks a sample line so the user can verify voice and speed in settings. */
    public static void testVoice() {
        String sample = speakMoves() ? "Knight takes F 3, check" : "E 4";
        speak(sample, false);
    }

    /** Called from ChessBoardView.onTouchEvent when Arrows drawing is not active. */
    public static void onBoardTouch(View board, MotionEvent event) {
        if (board == null || event == null || !tapEnabled()) return;
        if (event.getActionMasked() != MotionEvent.ACTION_DOWN || !board.isShown()) return;
        int square = BoardViews.squareAt(board, event.getX(), event.getY());
        if (square == Board.NONE) return;
        speak(squareSpoken(square), false);
    }

    /** Called on every v1/v2 board position update when Speak moves is active. */
    public static void onFen(String fen) {
        if (fen == null || !movesEnabled()) return;
        Activity activity = Utils.topActivity();
        if (activity == null) return;
        int actId = System.identityHashCode(activity);
        char[] currBoard = BoardUtil.parseBoard(fen);
        if (currBoard == null) return;
        int currPly = fenPly(fen);

        String prevFen;
        char[] prevBoard;
        int prevPly;
        synchronized (STATE_LOCK) {
            if (actId != lastActivityId || lastFen == null || lastBoard == null) {
                lastActivityId = actId;
                lastFen = fen;
                lastBoard = currBoard;
                lastPly = currPly;
                return;
            }
            if (fen.equals(lastFen)) return;
            prevFen = lastFen;
            prevBoard = lastBoard;
            prevPly = lastPly;
            lastFen = fen;
            lastBoard = currBoard;
            lastPly = currPly;
        }

        // Only announce a single forward ply; debounce BEFORE SAN move generation so fast scrubbing skips intermediate plies.
        if (prevPly < 0 || currPly != prevPly + 1) return;
        if (ttsUnavailable) return;
        final String pFen = prevFen;
        final char[] pBoard = prevBoard;
        final char[] cBoard = currBoard;
        main().post(() -> {
            if (pendingMove != null) {
                main().removeCallbacks(pendingMove);
                pendingMove = null;
            }
            pendingMove = () -> {
                pendingMove = null;
                String spoken = detectSpokenMove(pFen, pBoard, cBoard);
                if (spoken != null && !spoken.isEmpty()) deliver(spoken);
            };
            main().postDelayed(pendingMove, MOVE_DEBOUNCE_MS);
        });
    }

    /** Computes natural spoken English for a single legal transition between two positions, or null. */
    static String detectSpokenMove(String prevFen, char[] prevBoard, char[] currBoard) {
        String rawUci = BoardUtil.coordinate(prevBoard, currBoard);
        if (rawUci == null) return null;
        String uci = BoardUtil.normalizeCastling(prevBoard, rawUci);
        char[] applied = prevBoard.clone();
        BoardUtil.apply(applied, uci);
        if (!Arrays.equals(applied, currBoard)) return null;
        String movetext = San.movetext(prevFen, uci);
        if (movetext == null) return null;
        String san = stripMoveNumber(movetext);
        return sanToSpeech(san);
    }

    private static String stripMoveNumber(String movetext) {
        String s = movetext.trim();
        int space = s.lastIndexOf(' ');
        if (space >= 0 && space + 1 < s.length()) s = s.substring(space + 1);
        int dots = s.indexOf("...");
        if (dots >= 0 && dots + 3 < s.length()) s = s.substring(dots + 3);
        return s;
    }

    /** Uppercase file + space + rank ("E 4", "A 1") so Android TTS reads each letter distinctly. */
    static String squareSpoken(int square) {
        if (square < 0 || square > 63) return "";
        char file = (char) ('A' + (square % 8));
        char rank = (char) ('1' + (square / 8));
        return file + " " + rank;
    }

    /** Converts SAN ("Nf3", "exd5+", "O-O", "e8=Q#", "Nbd2") into clear spoken English. */
    static String sanToSpeech(String san) {
        if (san == null || san.isEmpty()) return "";
        String s = san.trim();
        String suffix = "";
        if (s.endsWith("#")) {
            suffix = ", checkmate";
            s = s.substring(0, s.length() - 1);
        } else if (s.endsWith("+")) {
            suffix = ", check";
            s = s.substring(0, s.length() - 1);
        }
        if ("O-O-O".equals(s) || "0-0-0".equals(s)) return "Castles queenside" + suffix;
        if ("O-O".equals(s) || "0-0".equals(s)) return "Castles kingside" + suffix;

        String promo = "";
        int eq = s.indexOf('=');
        if (eq >= 0 && eq + 1 < s.length()) {
            promo = ", promotes to " + pieceName(s.charAt(eq + 1));
            s = s.substring(0, eq);
        }
        if (s.length() < 2) return "";

        StringBuilder out = new StringBuilder();
        int pos = 0;
        char first = s.charAt(0);
        if (first == 'K' || first == 'Q' || first == 'R' || first == 'B' || first == 'N') {
            out.append(pieceName(first));
            pos = 1;
        }

        boolean capture = false;
        int xIdx = s.indexOf('x', pos);
        int destStart = s.length() - 2;
        if (destStart < pos) return "";

        String disambig;
        if (xIdx >= pos && xIdx < destStart) {
            capture = true;
            disambig = s.substring(pos, xIdx);
        } else {
            disambig = s.substring(pos, destStart);
        }

        if (!disambig.isEmpty()) {
            if (out.length() > 0) out.append(' ');
            appendSpaced(out, disambig);
        }
        if (capture) {
            if (out.length() > 0) out.append(' ');
            out.append("takes");
        } else if (!disambig.isEmpty() && pos == 1) {
            out.append(" to");
        }

        if (out.length() > 0) out.append(' ');
        out.append(Character.toUpperCase(s.charAt(destStart)))
            .append(' ')
            .append(s.charAt(destStart + 1));
        out.append(promo).append(suffix);
        return out.toString();
    }

    private static void appendSpaced(StringBuilder out, String text) {
        for (int i = 0; i < text.length(); i++) {
            if (i > 0) out.append(' ');
            char c = text.charAt(i);
            out.append(c >= 'a' && c <= 'h' ? Character.toUpperCase(c) : c);
        }
    }

    private static String pieceName(char piece) {
        switch (Character.toUpperCase(piece)) {
            case 'K': return "King";
            case 'Q': return "Queen";
            case 'R': return "Rook";
            case 'B': return "Bishop";
            case 'N': return "Knight";
            default: return "Pawn";
        }
    }

    private static int fenPly(String fen) {
        String[] fields = fen.split(" +");
        if (fields.length < 6) return -1;
        char side = fields[1].isEmpty() ? 0 : fields[1].charAt(0);
        if (side != 'w' && side != 'b') return -1;
        try {
            int fullMove = Integer.parseInt(fields[5]);
            if (fullMove < 1) return -1;
            return (fullMove - 1) * 2 + (side == 'b' ? 1 : 0);
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static void speak(String text, boolean debounced) {
        if (text == null || text.isEmpty() || ttsUnavailable) return;
        main().post(() -> {
            if (pendingMove != null) {
                main().removeCallbacks(pendingMove);
                pendingMove = null;
            }
            if (debounced) {
                pendingMove = () -> {
                    pendingMove = null;
                    deliver(text);
                };
                main().postDelayed(pendingMove, MOVE_DEBOUNCE_MS);
            } else {
                deliver(text);
            }
        });
    }

    private static void deliver(String text) {
        long now = System.currentTimeMillis();
        if (text.equals(lastSpoken) && now - lastSpokenAt < DEDUP_MS) return;
        lastSpoken = text;
        lastSpokenAt = now;

        if (ttsReady && tts != null) {
            speakOnEngine(text);
            return;
        }
        pendingText = text;
        pendingAt = now;
        if (!ttsInitializing && !ttsUnavailable) initTts();
    }

    private static void initTts() {
        Context context = Utils.context();
        if (context == null) return;
        ttsInitializing = true;
        try {
            tts = new TextToSpeech(context.getApplicationContext(), status -> main().post(() -> {
                ttsInitializing = false;
                if (status != TextToSpeech.SUCCESS || tts == null) {
                    ttsUnavailable = true;
                    pendingText = null;
                    Utils.log("MoveSpeech: Android TTS unavailable (status=" + status + ")");
                    return;
                }
                configureVoice(tts);
                ttsReady = true;
                String queued = pendingText;
                long queuedAt = pendingAt;
                pendingText = null;
                if (queued != null && System.currentTimeMillis() - queuedAt <= INIT_PENDING_TTL_MS) {
                    speakOnEngine(queued);
                }
            }));
        } catch (Throwable t) {
            ttsInitializing = false;
            ttsUnavailable = true;
            pendingText = null;
            Utils.logError("MoveSpeech TTS init failed", t);
        }
    }

    private static void configureVoice(TextToSpeech engine) {
        try {
            int res = engine.setLanguage(Locale.US);
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.setLanguage(Locale.ENGLISH);
            }
            engine.setSpeechRate(RATES[rateIndex()]);
        } catch (Throwable ignored) {}
    }

    private static void speakOnEngine(String text) {
        try {
            tts.setSpeechRate(RATES[rateIndex()]);
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "morphe_speech");
        } catch (Throwable t) {
            Utils.logError("MoveSpeech speak failed", t);
        }
    }
}
