import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/**
 * Built-in CPU opponent for both games, written from scratch: minimax
 * with alpha-beta pruning, capture/promotion-first move ordering and
 * time-bounded iterative deepening. No external engine is used; the
 * search plugs straight into the existing rules engines, so every move
 * it can return is drawn from {@code legalMoves()} — mandatory
 * multi-jumps (the chain is searched step by step, with the side to
 * move, not depth parity, deciding who maximises), castling, en
 * passant, promotion and check evasion are therefore legal by
 * construction. The input engine is never mutated: the search works
 * on copies.
 *
 * <p>Tiers (plies are single steps; a checkers chain step is one ply):</p>
 * <ul>
 * <li>EASY: depth 2, material only, seeded score jitter so beginners
 *     can win and games vary.</li>
 * <li>MEDIUM: iterative deepening to depth 4 within 300 ms, material
 *     plus piece-square / advancement scoring.</li>
 * <li>HARD: iterative deepening to depth 6 (chess) or 10 (checkers)
 *     within 600 ms, full positional heuristics. Measured on the
 *     reference machine, chess depth 4 from Kiwipete is ~200 ms and
 *     depth 5 ~1.6 s, so the budget normally completes depth 4 and
 *     keeps the last completed iteration when a deeper one is cut —
 *     a move always comes back well under the 2 s budget.</li>
 * </ul>
 *
 * <p>Search notes: chess nodes apply moves with the engine's unchecked
 * applier, so repetition is not re-adjudicated inside the tree (the
 * real engine still adjudicates every applied move, which is what
 * guarantees games terminate); mate, stalemate, the fifty-move rule
 * and insufficient material are scored in the tree. Checkers nodes go
 * through the full {@code applyMove}, so chain state, crowning and
 * the draw rules are exact in the tree too.</p>
 */
public final class GameAi {
    private GameAi() {
    }

    static final int MATE = 100000;
    private static final int INF = 1000000;

    /** Wall-clock budget per move when the caller does not override it. */
    public static long defaultBudgetMs(CpuDifficulty difficulty) {
        switch (difficulty) {
            case EASY: return 200L;
            case MEDIUM: return 300L;
            default: return 600L;
        }
    }

    public static int maxDepth(boolean chess, CpuDifficulty difficulty) {
        switch (difficulty) {
            case EASY: return 2;
            case MEDIUM: return 4;
            default: return chess ? 6 : 10;
        }
    }

    private static final class SearchTimeout extends RuntimeException {
    }

    /** Mutable per-search state (one instance per chosen move). */
    private static final class Search {
        final Side root;
        final CpuDifficulty difficulty;
        final long deadlineNanos;
        long nodes;

        Search(Side root, CpuDifficulty difficulty, long budgetMs) {
            this.root = root;
            this.difficulty = difficulty;
            this.deadlineNanos = System.nanoTime() + budgetMs * 1000000L;
        }

        void tick() {
            if ((++nodes & 1023L) == 0L && System.nanoTime() > deadlineNanos) {
                throw new SearchTimeout();
            }
        }
    }

    // ------------------------------------------------------------------
    // Chess
    // ------------------------------------------------------------------

    private static final int[] CHESS_VALUE = { 0, 100, 320, 330, 500, 900, 0 };

    // Piece-square tables from White's side, row 0 = rank 8.
    private static final int[][] PST_PAWN = {
        { 0, 0, 0, 0, 0, 0, 0, 0 }, { 50, 50, 50, 50, 50, 50, 50, 50 },
        { 10, 10, 20, 30, 30, 20, 10, 10 }, { 5, 5, 10, 25, 25, 10, 5, 5 },
        { 0, 0, 0, 20, 20, 0, 0, 0 }, { 5, -5, -10, 0, 0, -10, -5, 5 },
        { 5, 10, 10, -20, -20, 10, 10, 5 }, { 0, 0, 0, 0, 0, 0, 0, 0 } };
    private static final int[][] PST_KNIGHT = {
        { -50, -40, -30, -30, -30, -30, -40, -50 },
        { -40, -20, 0, 0, 0, 0, -20, -40 }, { -30, 0, 10, 15, 15, 10, 0, -30 },
        { -30, 5, 15, 20, 20, 15, 5, -30 }, { -30, 0, 15, 20, 20, 15, 0, -30 },
        { -30, 5, 10, 15, 15, 10, 5, -30 }, { -40, -20, 0, 5, 5, 0, -20, -40 },
        { -50, -40, -30, -30, -30, -30, -40, -50 } };
    private static final int[][] PST_BISHOP = {
        { -20, -10, -10, -10, -10, -10, -10, -20 },
        { -10, 0, 0, 0, 0, 0, 0, -10 }, { -10, 0, 5, 10, 10, 5, 0, -10 },
        { -10, 5, 5, 10, 10, 5, 5, -10 }, { -10, 0, 10, 10, 10, 10, 0, -10 },
        { -10, 10, 10, 10, 10, 10, 10, -10 }, { -10, 5, 0, 0, 0, 0, 5, -10 },
        { -20, -10, -10, -10, -10, -10, -10, -20 } };
    private static final int[][] PST_ROOK = {
        { 0, 0, 0, 0, 0, 0, 0, 0 }, { 5, 10, 10, 10, 10, 10, 10, 5 },
        { -5, 0, 0, 0, 0, 0, 0, -5 }, { -5, 0, 0, 0, 0, 0, 0, -5 },
        { -5, 0, 0, 0, 0, 0, 0, -5 }, { -5, 0, 0, 0, 0, 0, 0, -5 },
        { -5, 0, 0, 0, 0, 0, 0, -5 }, { 0, 0, 0, 5, 5, 0, 0, 0 } };
    private static final int[][] PST_QUEEN = {
        { -20, -10, -10, -5, -5, -10, -10, -20 },
        { -10, 0, 0, 0, 0, 0, 0, -10 }, { -10, 0, 5, 5, 5, 5, 0, -10 },
        { -5, 0, 5, 5, 5, 5, 0, -5 }, { 0, 0, 5, 5, 5, 5, 0, -5 },
        { -10, 5, 5, 5, 5, 5, 0, -10 }, { -10, 0, 5, 0, 0, 0, 0, -10 },
        { -20, -10, -10, -5, -5, -10, -10, -20 } };
    private static final int[][] PST_KING_MG = {
        { -30, -40, -40, -50, -50, -40, -40, -30 },
        { -30, -40, -40, -50, -50, -40, -40, -30 },
        { -30, -40, -40, -50, -50, -40, -40, -30 },
        { -30, -40, -40, -50, -50, -40, -40, -30 },
        { -20, -30, -30, -40, -40, -30, -30, -20 },
        { -10, -20, -20, -20, -20, -20, -20, -10 },
        { 20, 20, 0, 0, 0, 0, 20, 20 }, { 20, 30, 10, 0, 0, 10, 30, 20 } };
    private static final int[][] PST_KING_EG = {
        { -50, -40, -30, -20, -20, -30, -40, -50 },
        { -30, -20, -10, 0, 0, -10, -20, -30 },
        { -30, -10, 20, 30, 30, 20, -10, -30 },
        { -30, -10, 30, 40, 40, 30, -10, -30 },
        { -30, -10, 30, 40, 40, 30, -10, -30 },
        { -30, -10, 20, 30, 30, 20, -10, -30 },
        { -30, -30, 0, 0, 0, 0, -30, -30 },
        { -50, -30, -30, -30, -30, -30, -30, -50 } };

    /**
     * Chosen legal chess move, or null when the game is over / no legal
     * move exists. {@code rng} only affects EASY (may be null there for
     * a fixed default); {@code budgetMs <= 0} uses the tier default.
     */
    public static ChessMove chooseChessMove(ChessEngine engine,
            CpuDifficulty difficulty, Random rng, long budgetMs) {
        List<ChessMove> legal = engine.legalMoves();
        if (legal.isEmpty()) {
            return null;
        }
        if (legal.size() == 1) {
            return legal.get(0);
        }
        Search search = new Search(engine.sideToMove(), difficulty,
                budgetMs > 0 ? budgetMs : defaultBudgetMs(difficulty));
        Random random = rng == null ? new Random(0L) : rng;
        ChessMove best = null;
        for (int depth = 1; depth <= maxDepth(true, difficulty); depth++) {
            try {
                best = chessRoot(engine, legal, depth, search, random);
            } catch (SearchTimeout timeout) {
                break; // keep the last completed iteration
            }
        }
        return best == null ? orderChess(engine, legal).get(0) : best;
    }

    public static ChessMove chooseChessMove(ChessEngine engine,
            CpuDifficulty difficulty, Random rng) {
        return chooseChessMove(engine, difficulty, rng, 0L);
    }

    private static ChessMove chessRoot(ChessEngine engine, List<ChessMove> legal,
            int depth, Search search, Random rng) {
        int alpha = -INF;
        ChessMove best = null;
        int bestScore = Integer.MIN_VALUE;
        for (ChessMove move : orderChess(engine, legal)) {
            ChessEngine next = engine.copy();
            next.applyUnchecked(move);
            // EASY compares exact scores before jittering, so it searches
            // each root move with a full window.
            int window = search.difficulty == CpuDifficulty.EASY ? -INF : alpha;
            int score = chessSearch(next, depth - 1, 1, window, INF, search);
            alpha = Math.max(alpha, score);
            if (search.difficulty == CpuDifficulty.EASY) {
                score += rng.nextInt(161) - 80; // slight, seeded randomness
            }
            if (score > bestScore) {
                bestScore = score;
                best = move;
            }
        }
        return best;
    }

    private static int chessSearch(ChessEngine engine, int depth, int ply,
            int alpha, int beta, Search search) {
        search.tick();
        List<ChessMove> legal = engine.legalMoves();
        if (legal.isEmpty()) {
            if (!engine.inCheck()) {
                return 0; // stalemate
            }
            // Prefer fast mates, delay being mated.
            return engine.sideToMove() == search.root
                    ? -MATE + ply : MATE - ply;
        }
        if (engine.halfmoveClock() >= 100 || engine.insufficientMaterial()) {
            return 0;
        }
        if (depth == 0) {
            return evaluateChess(engine, search.root, search.difficulty);
        }
        boolean maximise = engine.sideToMove() == search.root;
        int best = maximise ? -INF : INF;
        for (ChessMove move : orderChess(engine, legal)) {
            ChessEngine next = engine.copy();
            next.applyUnchecked(move);
            int score = chessSearch(next, depth - 1, ply + 1, alpha, beta, search);
            if (maximise) {
                best = Math.max(best, score);
                alpha = Math.max(alpha, score);
            } else {
                best = Math.min(best, score);
                beta = Math.min(beta, score);
            }
            if (beta <= alpha) {
                break; // alpha-beta cutoff
            }
        }
        return best;
    }

    /** Captures (MVV-LVA) and promotions first, then castling. */
    private static List<ChessMove> orderChess(final ChessEngine engine,
            List<ChessMove> moves) {
        List<ChessMove> ordered = new ArrayList<ChessMove>(moves);
        Collections.sort(ordered, new Comparator<ChessMove>() {
            @Override
            public int compare(ChessMove a, ChessMove b) {
                return chessMoveScore(engine, b) - chessMoveScore(engine, a);
            }
        });
        return ordered;
    }

    private static int chessMoveScore(ChessEngine engine, ChessMove move) {
        int score = 0;
        int captured = engine.pieceAt(move.toRow, move.toCol);
        if (captured != ChessPiece.EMPTY) {
            score += 10000 + CHESS_VALUE[ChessPiece.typeOf(captured)] * 10
                    - CHESS_VALUE[ChessPiece.typeOf(
                            engine.pieceAt(move.fromRow, move.fromCol))];
        } else if (move.isEnPassant) {
            score += 10000 + CHESS_VALUE[ChessPiece.PAWN] * 10;
        }
        if (move.promotion != ChessPiece.EMPTY) {
            score += 9000 + CHESS_VALUE[move.promotion];
        }
        if (move.isCastling) {
            score += 500;
        }
        // Quiets: developing / centralising moves first, which is what
        // makes alpha-beta prune instead of scanning in board order.
        int piece = engine.pieceAt(move.fromRow, move.fromCol);
        if (piece != ChessPiece.EMPTY) {
            Side side = ChessPiece.sideOf(piece);
            int type = ChessPiece.typeOf(piece);
            score += pst(type, side, move.toRow, move.toCol, false)
                    - pst(type, side, move.fromRow, move.fromCol, false);
        }
        return score;
    }

    private static int pst(int type, Side side, int row, int col, boolean endgame) {
        int r = side == Side.WHITE ? row : 7 - row;
        switch (type) {
            case ChessPiece.PAWN: return PST_PAWN[r][col];
            case ChessPiece.KNIGHT: return PST_KNIGHT[r][col];
            case ChessPiece.BISHOP: return PST_BISHOP[r][col];
            case ChessPiece.ROOK: return PST_ROOK[r][col];
            case ChessPiece.QUEEN: return PST_QUEEN[r][col];
            case ChessPiece.KING:
                return endgame ? PST_KING_EG[r][col] : PST_KING_MG[r][col];
            default: return 0;
        }
    }

    /**
     * Static score in centipawns from {@code root}'s point of view.
     * EASY is material only; MEDIUM adds piece-square tables (centre
     * control, development, king placement); HARD adds bishop pair,
     * pawn structure (doubled/isolated/passed), rook files, king pawn
     * shield, an endgame king table and mop-up when well ahead.
     */
    public static int evaluateChess(ChessEngine engine, Side root,
            CpuDifficulty difficulty) {
        boolean positional = difficulty != CpuDifficulty.EASY;
        boolean full = difficulty == CpuDifficulty.HARD;
        int nonPawnMaterial = 0;
        boolean queenOnBoard = false;
        for (int r = 0; r < 8; r++) {
            for (int c = 0; c < 8; c++) {
                int type = ChessPiece.typeOf(engine.pieceAt(r, c));
                if (type == ChessPiece.QUEEN) {
                    queenOnBoard = true;
                }
                if (type != ChessPiece.EMPTY && type != ChessPiece.PAWN
                        && type != ChessPiece.KING) {
                    nonPawnMaterial += CHESS_VALUE[type];
                }
            }
        }
        boolean endgame = !queenOnBoard || nonPawnMaterial <= 2600;
        int score = 0; // from White's point of view, flipped at the end
        int materialDiff = 0; // White minus Black, kings excluded
        int[] bishops = new int[2];
        int[][] pawnsByFile = new int[2][8];
        int[][] kingAt = { { -1, -1 }, { -1, -1 } };
        List<int[]> pawnSquares = new ArrayList<int[]>();
        List<int[]> rookSquares = new ArrayList<int[]>();
        for (int r = 0; r < 8; r++) {
            for (int c = 0; c < 8; c++) {
                int piece = engine.pieceAt(r, c);
                if (piece == ChessPiece.EMPTY) {
                    continue;
                }
                Side side = ChessPiece.sideOf(piece);
                int sign = side == Side.WHITE ? 1 : -1;
                int idx = side == Side.WHITE ? 0 : 1;
                int type = ChessPiece.typeOf(piece);
                int value = CHESS_VALUE[type];
                if (positional) {
                    value += pst(type, side, r, c, endgame);
                }
                score += sign * value;
                materialDiff += sign * CHESS_VALUE[type];
                if (type == ChessPiece.BISHOP) {
                    bishops[idx]++;
                } else if (type == ChessPiece.PAWN) {
                    pawnsByFile[idx][c]++;
                    pawnSquares.add(new int[] { r, c, idx });
                } else if (type == ChessPiece.ROOK) {
                    rookSquares.add(new int[] { r, c, idx });
                } else if (type == ChessPiece.KING) {
                    kingAt[idx][0] = r;
                    kingAt[idx][1] = c;
                }
            }
        }
        if (full) {
            for (int idx = 0; idx < 2; idx++) {
                int sign = idx == 0 ? 1 : -1;
                if (bishops[idx] >= 2) {
                    score += sign * 30;
                }
                for (int c = 0; c < 8; c++) {
                    if (pawnsByFile[idx][c] > 1) {
                        score -= sign * 12 * (pawnsByFile[idx][c] - 1);
                    }
                    boolean neighbour = (c > 0 && pawnsByFile[idx][c - 1] > 0)
                            || (c < 7 && pawnsByFile[idx][c + 1] > 0);
                    if (pawnsByFile[idx][c] > 0 && !neighbour) {
                        score -= sign * 10 * pawnsByFile[idx][c];
                    }
                }
            }
            int[] passedBonus = { 0, 5, 10, 20, 35, 60, 100, 0 };
            for (int[] pawn : pawnSquares) {
                int r = pawn[0];
                int c = pawn[1];
                int idx = pawn[2];
                boolean passed = true;
                for (int[] enemy : pawnSquares) {
                    if (enemy[2] == idx || Math.abs(enemy[1] - c) > 1) {
                        continue;
                    }
                    if (idx == 0 ? enemy[0] < r : enemy[0] > r) {
                        passed = false;
                    }
                }
                if (passed) {
                    int progress = idx == 0 ? 6 - r : r - 1;
                    if (progress >= 0 && progress < passedBonus.length) {
                        score += (idx == 0 ? 1 : -1) * passedBonus[progress];
                    }
                }
            }
            for (int[] rook : rookSquares) {
                boolean ownPawn = pawnsByFile[rook[2]][rook[1]] > 0;
                boolean enemyPawn = pawnsByFile[1 - rook[2]][rook[1]] > 0;
                if (!ownPawn) {
                    score += (rook[2] == 0 ? 1 : -1) * (enemyPawn ? 8 : 15);
                }
            }
            if (!endgame) {
                // King safety: friendly pawns sheltering the king.
                for (int idx = 0; idx < 2; idx++) {
                    int kr = kingAt[idx][0];
                    int kc = kingAt[idx][1];
                    if (kr < 0) {
                        continue;
                    }
                    int front = idx == 0 ? kr - 1 : kr + 1;
                    int shield = 0;
                    for (int dc = -1; dc <= 1; dc++) {
                        int c = kc + dc;
                        if (ChessEngine.inBounds(front, c)
                                && engine.pieceAt(front, c) == ChessPiece.of(
                                        ChessPiece.PAWN,
                                        idx == 0 ? Side.WHITE : Side.BLACK)) {
                            shield++;
                        }
                    }
                    score += (idx == 0 ? 1 : -1) * shield * 10;
                }
            } else if (Math.abs(materialDiff) >= 500
                    && kingAt[0][0] >= 0 && kingAt[1][0] >= 0) {
                // Mop-up: drive the losing king to the edge and bring
                // the winning king close, so a won ending mates instead
                // of shuffling into repetition.
                int loser = materialDiff > 0 ? 1 : 0;
                int lr = kingAt[loser][0];
                int lc = kingAt[loser][1];
                int edgeDistance = Math.max(Math.abs(2 * lr - 7),
                        Math.abs(2 * lc - 7));
                int kingDistance = Math.abs(kingAt[0][0] - kingAt[1][0])
                        + Math.abs(kingAt[0][1] - kingAt[1][1]);
                int bonus = edgeDistance * 10 + (14 - kingDistance) * 5;
                score += (materialDiff > 0 ? 1 : -1) * bonus;
            }
        }
        return root == Side.WHITE ? score : -score;
    }

    // ------------------------------------------------------------------
    // Checkers
    // ------------------------------------------------------------------

    private static final int MAN_VALUE = 100;
    private static final int KING_VALUE = 300;

    /**
     * Chosen legal checkers step, or null when the game is over. A
     * multi-jump is returned one step at a time (each step is in
     * {@code legalMoves()}, and mid-chain that list holds only the
     * chain continuations); callers apply steps until the turn passes,
     * re-asking here, so a chain is always completed.
     */
    public static CheckersMove chooseCheckersMove(CheckersEngine engine,
            CpuDifficulty difficulty, Random rng, long budgetMs) {
        List<CheckersMove> legal = engine.legalMoves();
        if (legal.isEmpty()) {
            return null;
        }
        if (legal.size() == 1) {
            return legal.get(0);
        }
        Search search = new Search(engine.sideToMove(), difficulty,
                budgetMs > 0 ? budgetMs : defaultBudgetMs(difficulty));
        Random random = rng == null ? new Random(0L) : rng;
        CheckersMove best = null;
        for (int depth = 1; depth <= maxDepth(false, difficulty); depth++) {
            try {
                best = checkersRoot(engine, legal, depth, search, random);
            } catch (SearchTimeout timeout) {
                break;
            }
        }
        return best == null ? orderCheckers(engine, legal).get(0) : best;
    }

    public static CheckersMove chooseCheckersMove(CheckersEngine engine,
            CpuDifficulty difficulty, Random rng) {
        return chooseCheckersMove(engine, difficulty, rng, 0L);
    }

    private static CheckersMove checkersRoot(CheckersEngine engine,
            List<CheckersMove> legal, int depth, Search search, Random rng) {
        int alpha = -INF;
        CheckersMove best = null;
        int bestScore = Integer.MIN_VALUE;
        for (CheckersMove move : orderCheckers(engine, legal)) {
            CheckersEngine next = engine.copy();
            next.applyMove(move);
            int window = search.difficulty == CpuDifficulty.EASY ? -INF : alpha;
            int score = checkersSearch(next, depth - 1, 1, window, INF, search);
            alpha = Math.max(alpha, score);
            if (search.difficulty == CpuDifficulty.EASY) {
                score += rng.nextInt(121) - 60;
            }
            if (score > bestScore) {
                bestScore = score;
                best = move;
            }
        }
        return best;
    }

    private static int checkersSearch(CheckersEngine engine, int depth, int ply,
            int alpha, int beta, Search search) {
        search.tick();
        if (engine.isGameOver()) {
            switch (engine.outcome()) {
                case DRAW:
                    return 0;
                case WHITE_WINS:
                    return search.root == Side.WHITE ? MATE - ply : -MATE + ply;
                case BLACK_WINS:
                    return search.root == Side.BLACK ? MATE - ply : -MATE + ply;
                default:
                    break;
            }
        }
        if (depth == 0) {
            return evaluateCheckers(engine, search.root, search.difficulty);
        }
        List<CheckersMove> legal = engine.legalMoves();
        if (legal.isEmpty()) {
            // No legal move loses (the engine normally flags this first).
            return engine.sideToMove() == search.root ? -MATE + ply : MATE - ply;
        }
        // Mid-chain the same side moves again, so who maximises follows
        // the side to move, never depth parity.
        boolean maximise = engine.sideToMove() == search.root;
        int best = maximise ? -INF : INF;
        for (CheckersMove move : orderCheckers(engine, legal)) {
            CheckersEngine next = engine.copy();
            next.applyMove(move);
            int score = checkersSearch(next, depth - 1, ply + 1, alpha, beta, search);
            if (maximise) {
                best = Math.max(best, score);
                alpha = Math.max(alpha, score);
            } else {
                best = Math.min(best, score);
                beta = Math.min(beta, score);
            }
            if (beta <= alpha) {
                break;
            }
        }
        return best;
    }

    /** Jumps first (king captures before man captures), then crowning. */
    private static List<CheckersMove> orderCheckers(final CheckersEngine engine,
            List<CheckersMove> moves) {
        List<CheckersMove> ordered = new ArrayList<CheckersMove>(moves);
        Collections.sort(ordered, new Comparator<CheckersMove>() {
            @Override
            public int compare(CheckersMove a, CheckersMove b) {
                return checkersMoveScore(engine, b) - checkersMoveScore(engine, a);
            }
        });
        return ordered;
    }

    private static int checkersMoveScore(CheckersEngine engine, CheckersMove move) {
        int score = 0;
        if (move.isJump()) {
            int captured = engine.pieceAt(move.capturedRow, move.capturedCol);
            score += 10000 + (CheckersEngine.isKing(captured) ? KING_VALUE : MAN_VALUE);
        }
        int piece = engine.pieceAt(move.fromRow, move.fromCol);
        if (!CheckersEngine.isKing(piece) && (move.toRow == 0 || move.toRow == 7)) {
            score += 9000;
        }
        if (piece != CheckersEngine.EMPTY && !move.isJump()) {
            Side side = CheckersEngine.sideOf(piece);
            int progress = side == Side.WHITE ? 6 - move.toRow : move.toRow - 1;
            score += Math.max(0, progress) * 10;
            if (move.toRow >= 2 && move.toRow <= 5
                    && move.toCol >= 2 && move.toCol <= 5) {
                score += 15;
            }
        }
        return score;
    }

    /**
     * Static score from {@code root}'s point of view. EASY counts
     * material (king = three men) only; MEDIUM adds piece advancement
     * and centre control; HARD adds back-row defence, promotion
     * proximity, king centralisation and simple mobility.
     */
    public static int evaluateCheckers(CheckersEngine engine, Side root,
            CpuDifficulty difficulty) {
        boolean positional = difficulty != CpuDifficulty.EASY;
        boolean full = difficulty == CpuDifficulty.HARD;
        int score = 0; // White minus Black
        for (int r = 0; r < 8; r++) {
            for (int c = 0; c < 8; c++) {
                int piece = engine.pieceAt(r, c);
                if (piece == CheckersEngine.EMPTY) {
                    continue;
                }
                Side side = CheckersEngine.sideOf(piece);
                int sign = side == Side.WHITE ? 1 : -1;
                boolean king = CheckersEngine.isKing(piece);
                int value = king ? KING_VALUE : MAN_VALUE;
                if (positional) {
                    boolean centre = r >= 2 && r <= 5 && c >= 2 && c <= 5;
                    if (king) {
                        if (centre) {
                            value += 12;
                        }
                    } else {
                        int progress = side == Side.WHITE ? 6 - r : r - 1;
                        value += Math.max(0, progress) * 6;
                        if (centre) {
                            value += 6;
                        }
                        if (full) {
                            if ((side == Side.WHITE && r == 7)
                                    || (side == Side.BLACK && r == 0)) {
                                value += 8; // back-row defence
                            }
                            if (progress >= 5) {
                                value += 12; // about to crown
                            }
                        }
                    }
                    if (full) {
                        value += mobility(engine, r, c, piece) * 2;
                    }
                }
                score += sign * value;
            }
        }
        return root == Side.WHITE ? score : -score;
    }

    /** Empty diagonal steps open to one piece (men: forward only). */
    private static int mobility(CheckersEngine engine, int row, int col, int piece) {
        int count = 0;
        int[][] dirs = CheckersEngine.isKing(piece)
                ? new int[][] { { -1, -1 }, { -1, 1 }, { 1, -1 }, { 1, 1 } }
                : new int[][] { { CheckersEngine.sideOf(piece) == Side.WHITE ? -1 : 1, -1 },
                        { CheckersEngine.sideOf(piece) == Side.WHITE ? -1 : 1, 1 } };
        for (int[] d : dirs) {
            int r = row + d[0];
            int c = col + d[1];
            if (CheckersEngine.inBounds(r, c)
                    && engine.pieceAt(r, c) == CheckersEngine.EMPTY) {
                count++;
            }
        }
        return count;
    }
}
