package app.showshin.extension.chesscom.board;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import app.showshin.extension.chesscom.Utils;
import app.showshin.extension.chesscom.stockfish.Analysis;

/**
 * Shared board position dispatcher for v1 and v2 boards. Extracts the normalized 6-field FEN once
 * and fans out to Stockfish live analysis and spoken move announcements.
 */
public final class BoardPosition {
    private static Method fenGetter;
    private static Class<?> stateClass;
    private static Field statePositionField;

    private BoardPosition() {}

    /** The position's FEN getter (an obfuscated interface method); set by boardPositionCorePatch. */
    private static String fenMethod() {
        return "";
    }

    /** The 4.10.23+ v1 board state keeps the position in its first field. */
    public static void onBoardState(Object state) {
        if (state == null) return;
        try {
            Class<?> cls = state.getClass();
            Field f = statePositionField;
            if (f == null || stateClass != cls) {
                f = cls.getField("a");
                stateClass = cls;
                statePositionField = f;
            }
            onPosition(f.get(state));
        } catch (Throwable throwable) {
            Utils.logError("board state position", throwable);
        }
    }

    /** Called whenever a v1 or v2 board receives a new position object. */
    public static void onPosition(Object position) {
        if (position == null) return;
        boolean wantAnalysis = Analysis.enabled();
        boolean wantSpeech = MoveSpeech.movesEnabled();
        if (!wantAnalysis && !wantSpeech) return;
        String fen = fen(position);
        if (fen == null) return;
        if (wantAnalysis) Analysis.onFen(fen);
        if (wantSpeech) MoveSpeech.onFen(fen);
    }

    /** The position as a FEN with all six fields, or null. */
    private static String fen(Object position) {
        try {
            if (fenGetter == null) fenGetter = findFenGetter(position.getClass());
            if (fenGetter == null) return null;
            Object value = fenGetter.invoke(position);
            if (!(value instanceof String)) return null;
            String[] fields = ((String) value).trim().split(" +");
            if (fields.length != 6 || fields[0].split("/", -1).length != 8) return null;
            StringBuilder fen = new StringBuilder(fields[0]);
            for (int i = 1; i < fields.length; i++) fen.append(' ').append(fields[i]);
            return fen.toString();
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static Method findFenGetter(Class<?> type) {
        String name = fenMethod();
        if (name.isEmpty()) return null;
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Class<?> implemented : c.getInterfaces()) {
                try {
                    Method method = implemented.getMethod(name);
                    if (method.getReturnType() == String.class) return method;
                } catch (NoSuchMethodException ignored) {
                    // Not this interface.
                }
            }
        }
        return null;
    }
}
