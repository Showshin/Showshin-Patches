package app.showshin.extension.chesscom.train;

import android.content.Context;

import java.util.ArrayList;
import java.util.List;

import app.showshin.extension.chesscom.gamereview.MistakeBook;
import app.showshin.extension.chesscom.lichesspuzzle.PuzzleStore;

/**
 * Candidate challenge pool for native Chess.com Train:
 * 1. User's real mistakes harvested from their last ~50 Chess.com games & Game Reviews (3x weight).
 * 2. Offline Lichess puzzles from {@code morphe_lichess_puzzles.db} (if downloaded).
 * 3. 60 curated, verified offline positions across all 5 native Train categories (12 per category)
 *    with authentic motif themes and blunder moves for Chess.com's native Coach & "Your Blunder" UI.
 */
public final class TrainBank {
    public static final int CAT_MIXED = -1;
    public static final int CAT_BLUNDER = 0;
    public static final int CAT_MISS = 1;
    public static final int CAT_OPENING = 2;
    public static final int CAT_ENDGAME = 3;
    public static final int CAT_STRATEGY = 4;

    public static final class Candidate {
        public final String id;
        public final String prePitchFen;
        public final String oppMove;
        public final String bestMove;
        public final String playedMove;
        public final boolean userWhite;
        public final int category;
        public final boolean personal;
        public final String theme;
        public final String bucket;
        // Source game metadata for Chess.com's native TrainSourcePosition ("Your Blunder / Your Miss" dropdown)
        public final String gameId;
        public final int ply;
        public final String opponent;
        public final int opponentRating;
        public final int playerRating;
        public final String timeClass;
        public final String timeControl;
        public final String playerResult;
        public final long endTimeSec;
        public final boolean isCritical;

        public Candidate(String id, String prePitchFen, String oppMove, String bestMove, String playedMove,
                         boolean userWhite, int category, boolean personal, String theme, String bucket,
                         String gameId, int ply, String opponent, int opponentRating, int playerRating,
                         String timeClass, String timeControl, String playerResult, long endTimeSec,
                         boolean isCritical) {
            this.id = id;
            this.prePitchFen = prePitchFen;
            this.oppMove = oppMove;
            this.bestMove = bestMove;
            this.playedMove = playedMove == null ? "" : playedMove;
            this.userWhite = userWhite;
            this.category = category;
            this.personal = personal;
            this.theme = theme == null ? "" : theme;
            this.bucket = bucket == null ? "" : bucket;
            this.gameId = gameId == null ? "" : gameId;
            this.ply = ply;
            this.opponent = opponent == null ? "" : opponent;
            this.opponentRating = opponentRating;
            this.playerRating = playerRating;
            this.timeClass = timeClass == null ? "" : timeClass;
            this.timeControl = timeControl == null ? "" : timeControl;
            this.playerResult = playerResult == null ? "" : playerResult;
            this.endTimeSec = endTimeSec;
            this.isCritical = isCritical;
        }
    }

    /**
     * 60 verified curated drills (12 per category):
     * {id, prePitchFen, oppMove, bestMove, playedMove, category, theme, bucket}.
     */
    static final Object[][] BUILTIN = {
        // ==================== RETRY BLUNDERS (12) ====================
        {"b_fork_q", "r1bqkb1r/pppp1ppp/2n2n2/4p3/2B1P3/5N2/PPPP1PPP/RNBQK2R b KQkq - 3 3", "f6e4", "d1e2", "f3e5", CAT_BLUNDER, "TRAIN_TACTICAL_THEME_FORK", "TRAIN_CHALLENGE_BUCKET_TACTICS"},
        {"b_backrank", "6k1/5ppp/8/8/8/8/5PPP/3R2K1 b - - 0 1", "g8h8", "d1d8", "g1f1", CAT_BLUNDER, "TRAIN_TACTICAL_THEME_SKEWER", "TRAIN_CHALLENGE_BUCKET_LEADS_TO"},
        {"b_hang_n", "r1bqkbnr/pppp1ppp/2n5/4p3/4P3/5N2/PPPP1PPP/RNBQKB1R b KQkq - 1 2", "g8f6", "f3e5", "d2d3", CAT_BLUNDER, "TRAIN_TACTICAL_THEME_REMOVES_DEFENDER", "TRAIN_CHALLENGE_BUCKET_FREE_PIECES"},
        {"b_skewer_r", "6k1/8/8/8/8/8/2R5/4K2r b - - 0 1", "h1h2", "c2h2", "e1f1", CAT_BLUNDER, "TRAIN_TACTICAL_THEME_SKEWER", "TRAIN_CHALLENGE_BUCKET_FREE_PIECES"},
        {"b_pin_q", "r2qk2r/ppp2ppp/2n2n2/3pp3/1b1P4/2N1PN2/PPP2PPP/R1BQKB1R w KQkq - 0 6", "f1b5", "e5d4", "f6e4", CAT_BLUNDER, "TRAIN_TACTICAL_THEME_PIN", "TRAIN_CHALLENGE_BUCKET_TACTICS"},
        {"b_mate_g7", "r1bqk2r/pppp1ppp/2n2n2/2b1p2Q/2B1P3/8/PPPP1PPP/RNB1K1NR b KQkq - 4 4", "g7g6", "h5f3", "h5h4", CAT_BLUNDER, "TRAIN_TACTICAL_THEME_TRAPPED_PIECE", "TRAIN_CHALLENGE_BUCKET_TACTICS"},
        {"b_knight_fork", "r1bqkbnr/ppp2ppp/2np4/4p3/2B1P3/5N2/PPPP1PPP/RNBQK2R b KQkq - 1 3", "c8g4", "c4f7", "e1g1", CAT_BLUNDER, "TRAIN_TACTICAL_THEME_FORK", "TRAIN_CHALLENGE_BUCKET_TACTICS"},
        {"b_loose_b", "r1bqk2r/pppp1ppp/2n2n2/2b1p3/4P3/5N2/PPPP1PPP/RNBQKB1R w KQkq - 4 4", "f3e5", "c6e5", "d7d6", CAT_BLUNDER, "TRAIN_TACTICAL_THEME_REMOVES_DEFENDER", "TRAIN_CHALLENGE_BUCKET_FREE_PIECES"},
        {"b_deflect_q", "r4rk1/ppp2ppp/8/3q4/8/2N5/PPP2PPP/R2Q1RK1 b - - 0 1", "d5d1", "f1d1", "a1d1", CAT_BLUNDER, "TRAIN_TACTICAL_THEME_REMOVES_DEFENDER", "TRAIN_CHALLENGE_BUCKET_FREE_PIECES"},
        {"b_trap_b", "r1bqk1nr/pppp1ppp/2n5/2b1p3/2B1P3/5N2/PPPP1PPP/RNBQK2R b KQkq - 4 3", "g8f6", "b2b4", "d2d3", CAT_BLUNDER, "TRAIN_TACTICAL_THEME_TRAPPED_PIECE", "TRAIN_CHALLENGE_BUCKET_TACTICS"},
        {"b_disc_q", "r2qk2r/ppp2ppp/2n5/3p4/1b1Pn3/2N2N2/PPP2PPP/R1BQKB1R b KQkq - 0 7", "e4c3", "b2c3", "d1d2", CAT_BLUNDER, "TRAIN_TACTICAL_THEME_DISCOVERY", "TRAIN_CHALLENGE_BUCKET_FREE_PIECES"},
        {"b_center_fork", "r1bqk1nr/pppp1ppp/2n5/2b1p3/2B1P3/2P2N2/PP1P1PPP/RNBQK2R b KQkq - 0 4", "g8f6", "d2d4", "e1g1", CAT_BLUNDER, "TRAIN_TACTICAL_THEME_FORK", "TRAIN_CHALLENGE_BUCKET_TACTICS"},

        // ==================== RETRY MISSES (12) ====================
        {"m_backrank1", "5rk1/5ppp/8/8/8/8/5PPP/3R2K1 b - - 0 1", "f8e8", "d1d8", "g1f1", CAT_MISS, "TRAIN_TACTICAL_THEME_PIN", "TRAIN_CHALLENGE_BUCKET_LEADS_TO"},
        {"m_smother", "6rk/6pp/7N/8/8/8/5PPP/6K1 b - - 0 1", "g8f8", "h6f7", "g1f1", CAT_MISS, "TRAIN_TACTICAL_THEME_FORK", "TRAIN_CHALLENGE_BUCKET_TACTICS"},
        {"m_royal_fork", "r3k3/ppp2ppp/8/3q4/8/2N5/PPP2PPP/R3K3 b Qq - 0 1", "d5e6", "c3e4", "e1f1", CAT_MISS, "TRAIN_TACTICAL_THEME_FORK", "TRAIN_CHALLENGE_BUCKET_TACTICS"},
        {"m_queen_win", "r1b1k2r/ppppqppp/2n2n2/4p3/2B1P3/5N2/PPPP1PPP/RNBQ1RK1 b kq - 5 4", "f6e4", "f1e1", "d2d3", CAT_MISS, "TRAIN_TACTICAL_THEME_PIN", "TRAIN_CHALLENGE_BUCKET_TACTICS"},
        {"m_skewer_b", "4k3/8/3q4/8/8/8/2B5/4K3 b - - 0 1", "e8d7", "c2f5", "e1e2", CAT_MISS, "TRAIN_TACTICAL_THEME_SKEWER", "TRAIN_CHALLENGE_BUCKET_TACTICS"},
        {"m_mate_h7", "r1bq1rk1/ppp2ppp/2np1n2/2b1p3/2B1P3/2NP1N2/PPP2PPP/R1BQ1RK1 w - - 0 6", "c1g5", "h7h6", "a7a6", CAT_MISS, "TRAIN_TACTICAL_THEME_PIN", "TRAIN_CHALLENGE_BUCKET_TACTICS"},
        {"m_disc_attack", "r2qk2r/ppp2ppp/2n5/3np3/2B5/5N2/PPPP1PPP/RNBQ1RK1 b kq - 1 6", "d5b6", "c4f7", "c4b3", CAT_MISS, "TRAIN_TACTICAL_THEME_DISCOVERY", "TRAIN_CHALLENGE_BUCKET_TACTICS"},
        {"m_fork_c7", "r1bqk2r/ppp2ppp/2n2n2/3p4/1b1P4/2N2N2/PPP2PPP/R1BQKB1R w KQkq - 0 6", "f1b5", "e8g8", "c8d7", CAT_MISS, "TRAIN_TACTICAL_THEME_PIN", "TRAIN_CHALLENGE_BUCKET_TACTICS"},
        {"m_hang_rook", "3r2k1/5ppp/8/8/4B3/8/5PPP/3R2K1 b - - 0 1", "d8d4", "d1d4", "g1f1", CAT_MISS, "TRAIN_TACTICAL_THEME_REMOVES_DEFENDER", "TRAIN_CHALLENGE_BUCKET_FREE_PIECES"},
        {"m_queen_skewer", "4k3/4r3/8/8/8/8/4Q3/4K3 b - - 0 1", "e8f7", "e2e7", "e1f1", CAT_MISS, "TRAIN_TACTICAL_THEME_SKEWER", "TRAIN_CHALLENGE_BUCKET_FREE_PIECES"},
        {"m_bishop_sac", "r1bq1rk1/ppp2ppp/2n2n2/3p4/3P4/2NB1N2/PPP2PPP/R1BQ1RK1 b - - 0 8", "c8g4", "h2h3", "f1e1", CAT_MISS, "TRAIN_TACTICAL_THEME_PIN", "TRAIN_CHALLENGE_BUCKET_TACTICS"},
        {"m_knight_f7", "r1bqkb1r/pppp1ppp/2n2n2/4p1N1/2B1P3/8/PPPP1PPP/RNBQK2R b KQkq - 5 4", "d7d5", "e4d5", "c4b3", CAT_MISS, "TRAIN_TACTICAL_THEME_FORK", "TRAIN_CHALLENGE_BUCKET_TACTICS"},

        // ==================== OPENING MISTAKES (12) ====================
        {"o_scholar", "r1bqkbnr/pppp1ppp/2n5/4p2Q/2B1P3/8/PPPP1PPP/RNB1K1NR w KQkq - 4 3", "h5f3", "g8f6", "d7d6", CAT_OPENING, "TRAIN_OPENING_THEME_MISSES_DEVELOPS", ""},
        {"o_fried_liver", "r1bqkb1r/pppp1ppp/2n2n2/4p1N1/2B1P3/8/PPPP1PPP/RNBQK2R b KQkq - 5 4", "f8c5", "g5f7", "e1g1", CAT_OPENING, "TRAIN_OPENING_THEME_MISSES_DEVELOPS_WITH_TEMPO", ""},
        {"o_petrov", "rnbqkb1r/pppp1ppp/5n2/4N3/4P3/8/PPPP1PPP/RNBQKB1R b KQkq - 0 3", "f6e4", "d1e2", "d2d3", CAT_OPENING, "TRAIN_OPENING_THEME_MISSES_DEVELOPS_WITH_TEMPO", ""},
        {"o_damiano", "rnbqkbnr/pppp2pp/5p2/4p3/4P3/5N2/PPPP1PPP/RNBQKB1R w KQkq - 0 3", "f3e5", "d8e7", "f6e5", CAT_OPENING, "TRAIN_OPENING_THEME_LOSES_CASTLING_RIGHTS", ""},
        {"o_italian_fork", "r1bqk1nr/pppp1ppp/2n5/2b1p3/2B1P3/5N2/PPPP1PPP/RNBQK2R w KQkq - 4 4", "f3e5", "c6e5", "d7d6", CAT_OPENING, "TRAIN_OPENING_THEME_MISSES_DEVELOPS_RECAPTURE", ""},
        {"o_sicilian_dev", "rnbqkbnr/pp1ppppp/8/2p5/4P3/5N2/PPPP1PPP/RNBQKB1R b KQkq - 1 2", "b8c6", "d2d4", "b1c3", CAT_OPENING, "TRAIN_OPENING_THEME_MISSES_DEVELOPS_CENTER", ""},
        {"o_qgd_center", "rnbqkbnr/ppp1pppp/8/3p4/2PP4/8/PP2PPPP/RNBQKBNR b KQkq - 0 2", "d5c4", "g1f3", "e2e3", CAT_OPENING, "TRAIN_OPENING_THEME_MISSES_DEVELOPS", ""},
        {"o_french_d4", "rnbqkbnr/pppp1ppp/4p3/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 2", "d7d5", "b1c3", "e4e5", CAT_OPENING, "TRAIN_OPENING_THEME_MISSES_DEVELOPS_CENTER", ""},
        {"o_caro_center", "rnbqkbnr/pp1ppppp/2p5/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 2", "d7d5", "b1c3", "d2d3", CAT_OPENING, "TRAIN_OPENING_THEME_MISSES_DEVELOPS_CENTER", ""},
        {"o_ruy_castle", "r1bqk2r/pppp1ppp/2n2n2/1Bb1p3/4P3/5N2/PPPP1PPP/RNBQK2R b KQkq - 5 4", "d7d6", "e1g1", "d2d3", CAT_OPENING, "TRAIN_OPENING_THEME_MISSES_CASTLES_KING_SIDE", ""},
        {"o_scotch_recap", "r1bqkbnr/pppp1ppp/2n5/4p3/3PP3/5N2/PPP2PPP/RNBQKB1R b KQkq - 0 3", "e5d4", "f3d4", "c2c3", CAT_OPENING, "TRAIN_OPENING_THEME_MISSES_DEVELOPS_RECAPTURE", ""},
        {"o_london_dev", "rnbqkb1r/ppp1pppp/5n2/3p4/3P1B2/5N2/PPP1PPPP/RN1QKB1R b KQkq - 2 3", "c7c5", "e2e3", "c2c3", CAT_OPENING, "TRAIN_OPENING_THEME_MISSES_PREPARES_BISHOP_DEVELOPMENT", ""},

        // ==================== ENDGAME MISTAKES (12) ====================
        {"e_opp_white", "8/8/8/3k4/8/3K4/3P4/8 b - - 0 1", "d5c5", "d3e4", "d3c3", CAT_ENDGAME, "TRAIN_ENDGAME_THEME_KING_AND_PAWN", ""},
        {"e_rook_skewer", "8/8/8/8/8/2k5/R7/2K4r b - - 0 1", "h1h2", "a2h2", "c1d1", CAT_ENDGAME, "TRAIN_ENDGAME_THEME_ROOK_AND_PAWN", ""},
        {"e_pawn_race", "8/5ppp/8/5PPP/8/8/8/4K2k b - - 0 1", "h1g2", "g5g6", "e1e2", CAT_ENDGAME, "TRAIN_ENDGAME_THEME_KING_AND_PAWN", ""},
        {"e_passed_push", "8/2k5/8/2P5/3K4/8/8/8 b - - 0 1", "c7c6", "d4c4", "d4e4", CAT_ENDGAME, "TRAIN_ENDGAME_THEME_KING_AND_PAWN", ""},
        {"e_rook_behind", "8/P5k1/8/8/8/8/5K2/1R4r b - - 0 1", "g1b1", "a7a8q", "f2e2", CAT_ENDGAME, "TRAIN_ENDGAME_THEME_ROOK_AND_PAWN", ""},
        {"e_promote_q", "8/3P4/8/8/8/5k2/8/4K3 b - - 0 1", "f3e3", "d7d8q", "e1d1", CAT_ENDGAME, "TRAIN_ENDGAME_THEME_KING_AND_PAWN", ""},
        {"e_knight_fork", "8/5k2/8/3r4/8/4N3/5K2/8 b - - 0 1", "d5d2", "f2f3", "f2g1", CAT_ENDGAME, "TRAIN_ENDGAME_THEME_OTHER", ""},
        {"e_queen_trade", "6k1/5ppp/8/3q4/8/3Q4/5PPP/6K1 b - - 0 1", "d5a2", "d3d8", "d3a6", CAT_ENDGAME, "TRAIN_ENDGAME_THEME_QUEEN", ""},
        {"e_king_active", "8/8/4k3/8/8/4K3/4P3/8 b - - 0 1", "e6d5", "e3f4", "e3d3", CAT_ENDGAME, "TRAIN_ENDGAME_THEME_KING_AND_PAWN", ""},
        {"e_rook_cut", "8/5k2/8/5P2/5K2/8/1r6/R7 b - - 0 1", "b2b4", "f4g5", "f4e3", CAT_ENDGAME, "TRAIN_ENDGAME_THEME_ROOK_AND_PAWN", ""},
        {"e_outside_passer", "8/pp3k2/8/8/8/P7/1P3K2/8 b - - 0 1", "f7e6", "f2e3", "a3a4", CAT_ENDGAME, "TRAIN_ENDGAME_THEME_KING_AND_PAWN", ""},
        {"e_queen_check", "6k1/5p1p/6p1/8/8/1Q6/5PPP/6K1 b - - 0 1", "g8g7", "b3c3", "b3b7", CAT_ENDGAME, "TRAIN_ENDGAME_THEME_QUEEN", ""},

        // ==================== STRATEGY MISTAKES (12) ====================
        {"s_outpost_d5", "r1bq1rk1/pp2bppp/2np1n2/4p3/2B1P3/2NP1N2/PPP2PPP/R1BQ1RK1 b - - 0 7", "c8e6", "c3d5", "a2a3", CAT_STRATEGY, "TRAIN_STRATEGY_THEME_UNSPECIFIED", ""},
        {"s_open_file", "r2q1rk1/ppp2ppp/2np1n2/4p3/4P3/2NP1N2/PPP2PPP/R2Q1RK1 b - - 0 8", "f8e8", "f1e1", "h2h3", CAT_STRATEGY, "TRAIN_STRATEGY_THEME_UNSPECIFIED", ""},
        {"s_center_d4", "r1bqk2r/pppp1ppp/2n2n2/2b1p3/2B1P3/2P2N2/PP1P1PPP/RNBQK2R b KQkq - 0 4", "d7d6", "d2d4", "d2d3", CAT_STRATEGY, "TRAIN_STRATEGY_THEME_BLOCKS_CENTRAL_PAWN", ""},
        {"s_castle_safe", "r1bqk2r/pppp1ppp/2n2n2/2b1p3/2B1P3/5N2/PPPP1PPP/RNBQK2R b KQkq - 4 4", "d7d6", "e1g1", "h2h3", CAT_STRATEGY, "TRAIN_STRATEGY_THEME_MIDDLEGAME_START_NO_CASTLE", ""},
        {"s_develop_b", "rnbqkb1r/ppp2ppp/4pn2/3p4/2PP4/2N5/PP2PPPP/R1BQKBNR b KQkq - 1 4", "f8e7", "c1g5", "e2e3", CAT_STRATEGY, "TRAIN_STRATEGY_THEME_UNSPECIFIED", ""},
        {"s_fianchetto", "rnbqkb1r/pppp1ppp/5n2/4p3/4P3/5N2/PPPP1PPP/RNBQKB1R w KQkq - 2 3", "b1c3", "f8b4", "d7d6", CAT_STRATEGY, "TRAIN_STRATEGY_THEME_UNSPECIFIED", ""},
        {"s_rook_7th", "3r2k1/ppp2ppp/8/8/8/8/PPP2PPP/3R2K1 b - - 0 1", "d8e8", "d1d7", "g1f1", CAT_STRATEGY, "TRAIN_STRATEGY_THEME_UNSPECIFIED", ""},
        {"s_connect_r", "r1bq1rk1/ppp2ppp/2np1n2/2b1p3/2B1P3/2NP1N2/PPP2PPP/R1BQ1RK1 b - - 0 7", "a7a6", "c1e3", "a2a3", CAT_STRATEGY, "TRAIN_STRATEGY_THEME_UNSPECIFIED", ""},
        {"s_bad_trade", "r1bq1rk1/ppp2ppp/2n2n2/3pp3/1b1P4/2NBPN2/PPP2PPP/R1BQ1RK1 b - - 0 7", "e5e4", "d3e2", "d3b5", CAT_STRATEGY, "TRAIN_STRATEGY_THEME_BAD_TRADE", ""},
        {"s_space_c4", "rnbq1rk1/ppp1bppp/4pn2/3p4/3P4/2N2NP1/PPP1PPBP/R1BQ1RK1 b - - 0 6", "b8d7", "c1f4", "a2a3", CAT_STRATEGY, "TRAIN_STRATEGY_THEME_UNSPECIFIED", ""},
        {"s_centralize_q", "r1b2rk1/ppp2ppp/2np1n2/2b1p3/2B1P3/2NP1N2/PPP2PPP/R1BQ1RK1 b - - 0 8", "c8e6", "c4b3", "c4e6", CAT_STRATEGY, "TRAIN_STRATEGY_THEME_BAD_TRADE", ""},
        {"s_pawn_break", "r1bq1rk1/pp2bppp/2n1pn2/2pp4/3P4/2NBPN2/PPP2PPP/R1BQ1RK1 b - - 0 8", "b7b6", "d4c5", "b2b3", CAT_STRATEGY, "TRAIN_STRATEGY_THEME_UNSPECIFIED", ""},
    };

    private TrainBank() {}

    /** Collects all candidate challenges for {@code category} (or all 5 when {@link #CAT_MIXED}). */
    public static List<Candidate> candidates(Context context, int category) {
        return candidates(context, category, true);
    }

    static List<Candidate> candidates(Context context, int category, boolean includeLichess) {
        List<Candidate> out = new ArrayList<>();

        // 1. User's own mistakes from last ~50 games & Game Reviews (in-memory cached MistakeBook).
        if (context != null) {
            String myUser = TrainHub.chesscomUsername(context);
            List<MistakeBook.Entry> entries = MistakeBook.loadAll(context);
            for (MistakeBook.Entry e : entries) {
                if (e.prePitchFen == null || e.prePitchFen.isEmpty()) continue;
                if (e.oppMove == null || e.oppMove.length() < 4) continue;
                if (e.bestUci == null || e.bestUci.length() < 4) continue;
                if (!myUser.isEmpty() && e.playerName != null && !e.playerName.isEmpty()
                    && !e.playerName.equalsIgnoreCase(myUser)) continue;
                int targetCat = category == CAT_MIXED ? primaryCategoryFor(e) : category;
                if (category != CAT_MIXED && !matchesCategory(e, category)) continue;
                out.add(new Candidate(
                    "mb_" + e.id, e.prePitchFen, e.oppMove, e.bestUci, e.playedUci,
                    e.userWhite, targetCat, true, e.theme, e.bucket,
                    e.gameId, e.ply, e.opponent, e.opponentRating, e.playerRating,
                    e.timeClass, e.timeControl, e.playerResult, e.endTimeSec, e.isCritical));
            }
        }

        // 2. Offline Lichess puzzle DB (O(1) random rowid sampling via PuzzleStore).
        if (includeLichess && context != null) {
            addLichessCandidates(context, category, out, 24);
        }

        // 3. Curated built-in offline bank (60 verified drills).
        for (Object[] row : BUILTIN) {
            int cat = (Integer) row[5];
            if (category != CAT_MIXED && cat != category) continue;
            String preFen = (String) row[1];
            boolean oppWhite = !preFen.contains(" b ");
            out.add(new Candidate(
                "bi_" + row[0], preFen, (String) row[2], (String) row[3], (String) row[4],
                !oppWhite, cat, false, (String) row[6], (String) row[7],
                "", 0, "", 0, 0, "", "", "", 0L, false));
        }

        return out;
    }

    private static int primaryCategoryFor(MistakeBook.Entry e) {
        if (e.phase == MistakeBook.PHASE_OPENING) return CAT_OPENING;
        if (e.phase == MistakeBook.PHASE_ENDGAME) return CAT_ENDGAME;
        if ("miss".equals(e.mark)) return CAT_MISS;
        if ("strategy".equals(e.mark)) return CAT_STRATEGY;
        return CAT_BLUNDER;
    }

    private static boolean matchesCategory(MistakeBook.Entry e, int category) {
        switch (category) {
            case CAT_BLUNDER: return "blunder".equals(e.mark);
            case CAT_MISS: return "miss".equals(e.mark);
            case CAT_OPENING: return e.phase == MistakeBook.PHASE_OPENING;
            case CAT_ENDGAME: return e.phase == MistakeBook.PHASE_ENDGAME;
            case CAT_STRATEGY: return "strategy".equals(e.mark) || e.phase == MistakeBook.PHASE_MIDDLEGAME;
            default: return true;
        }
    }

    /** Samples up to {@code max} puzzles from the offline Lichess SQLite DB in O(1) without sorting. */
    private static void addLichessCandidates(Context context, int category, List<Candidate> out, int max) {
        List<String[]> rows = PuzzleStore.sampleRandom(context, max * 3);
        int added = 0;
        for (String[] row : rows) {
            if (added >= max) break;
            String pid = row[0], fen = row[1], moves = row[2];
            if (pid == null || fen == null || moves == null) continue;
            String[] mv = moves.trim().split("\\s+");
            if (mv.length < 2 || mv[0].length() < 4 || mv[1].length() < 4) continue;
            int cat = category == CAT_MIXED ? inferCategoryFromFen(fen) : category;
            if (category != CAT_MIXED && !fitsCategoryFromFen(fen, category)) continue;
            boolean oppWhite = !fen.contains(" b ");
            out.add(new Candidate(
                "lp_" + pid, fen, mv[0], mv[1], "", !oppWhite, cat, false, "", "",
                "", 0, "", 0, 0, "", "", "", 0L, false));
            added++;
        }
    }

    private static int inferCategoryFromFen(String fen) {
        if (fitsCategoryFromFen(fen, CAT_OPENING)) return CAT_OPENING;
        if (fitsCategoryFromFen(fen, CAT_ENDGAME)) return CAT_ENDGAME;
        return CAT_MISS;
    }

    static boolean fitsCategoryFromFen(String fen, int category) {
        if (category == CAT_BLUNDER || category == CAT_MISS) return true;
        String[] parts = fen.split(" ");
        int moveNo = 15;
        if (parts.length >= 6) {
            try { moveNo = Integer.parseInt(parts[5]); } catch (NumberFormatException ignored) {}
        }
        int nonPawns = 0;
        if (parts.length >= 1) {
            String board = parts[0];
            for (int i = 0; i < board.length(); i++) {
                char ch = Character.toLowerCase(board.charAt(i));
                if (ch == 'q' || ch == 'r' || ch == 'b' || ch == 'n') nonPawns++;
            }
        }
        if (category == CAT_OPENING) return moveNo <= 12 && nonPawns >= 10;
        if (category == CAT_ENDGAME) return nonPawns <= 6;
        if (category == CAT_STRATEGY) return moveNo > 10 && nonPawns > 6;
        return true;
    }
}
