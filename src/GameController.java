import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Owns game state and selection for one game, with no UI dependency,
 * so the UI (Swing or headless) is a thin view over it.
 *
 * <p>Selection model: clicking one of your movable pieces selects it
 * and exposes its destinations; clicking a destination applies the
 * move. Clicking your own other piece re-selects; clicking elsewhere
 * clears the selection. A mid-chain click may only continue the chain.
 * A chess promotion click returns {@code NEED_PROMOTION} and keeps the
 * pending move until {@link #applyPromotion(int)} is called.</p>
 */
public final class GameController {
    public enum Mode { CHECKERS, CHESS }

    /** Who plays each side. Peer multiplayer is PLAYER_VS_PLAYER plus a localSide. */
    public enum Matchup { PLAYER_VS_PLAYER, PLAYER_VS_CPU, CPU_VS_CPU }

    /** One completed CPU turn (a checkers chain is several steps). */
    public static final class CpuTurnResult {
        public final Side side;
        public final List<String> notations;
        public final boolean wasCapture;
        public final boolean givesCheck;
        public final int fromRow;
        public final int fromCol;
        public final int toRow;
        public final int toCol;

        CpuTurnResult(Side side, List<String> notations, boolean wasCapture,
                boolean givesCheck, int fromRow, int fromCol, int toRow, int toCol) {
            this.side = side;
            this.notations = notations;
            this.wasCapture = wasCapture;
            this.givesCheck = givesCheck;
            this.fromRow = fromRow;
            this.fromCol = fromCol;
            this.toRow = toRow;
            this.toCol = toCol;
        }
    }

    public enum ClickOutcome { SELECTED, MOVED, NEED_PROMOTION, CLEARED, IGNORED, ILLEGAL }

    public static final class ClickResult {
        public final ClickOutcome outcome;
        public final boolean wasCapture;
        public final boolean givesCheck;
        public final String notation;
        public final String error;

        ClickResult(ClickOutcome outcome, boolean wasCapture, boolean givesCheck,
                    String notation, String error) {
            this.outcome = outcome;
            this.wasCapture = wasCapture;
            this.givesCheck = givesCheck;
            this.notation = notation;
            this.error = error;
        }
    }

    public interface ChangeListener {
        void onChange();
    }

    private Mode mode = Mode.CHECKERS;
    private CheckersEngine checkers = new CheckersEngine();
    private ChessEngine chess = new ChessEngine();
    private int selectedRow = -1;
    private int selectedCol = -1;
    private ChessMove pendingPromotion;
    private final List<String> moveHistory = new ArrayList<String>();
    private final List<ChangeListener> listeners = new ArrayList<ChangeListener>();
    /** Null = both sides local; otherwise only this side is local. */
    private Side localSide;
    private boolean localSideIsHost;
    private long[] remainingMs = { 10 * 60 * 1000L, 10 * 60 * 1000L };
    private boolean timeoutOccurred = false;
    private Side timeoutWinner;
    private boolean resigned = false;
    private Side resignWinner;
    private String lastError = "";
    private volatile Matchup matchup = Matchup.PLAYER_VS_PLAYER;
    private volatile Side humanSide;
    private volatile CpuDifficulty cpuDifficulty = CpuDifficulty.MEDIUM;
    private Random cpuRandom = new Random();
    private int lastMoveFromRow = -1;
    private int lastMoveFromCol = -1;
    private int lastMoveToRow = -1;
    private int lastMoveToCol = -1;
    /** Bumped by newGame/configureMatchup so a stale CPU search is discarded. */
    private volatile long gameGeneration = 0;
    private final Object stateLock = new Object();

    public GameController() {
    }

    public void addChangeListener(ChangeListener l) {
        listeners.add(l);
    }

    private void fireChange() {
        for (ChangeListener l : listeners) {
            l.onChange();
        }
    }

    public Mode mode() {
        return mode;
    }

    public CheckersEngine checkers() {
        return checkers;
    }

    public ChessEngine chess() {
        return chess;
    }

    public Side sideToMove() {
        return mode == Mode.CHECKERS ? checkers.sideToMove() : chess.sideToMove();
    }

    public void newGame(Mode newMode) {
        synchronized (stateLock) {
            newGameLocked(newMode);
        }
    }

    private void newGameLocked(Mode newMode) {
        gameGeneration++;
        mode = newMode;
        if (newMode == Mode.CHECKERS) {
            checkers = new CheckersEngine();
        } else {
            chess = new ChessEngine();
        }
        selectedRow = -1;
        selectedCol = -1;
        pendingPromotion = null;
        moveHistory.clear();
        timeoutOccurred = false;
        resigned = false;
        lastError = "";
        lastMoveFromRow = -1;
        lastMoveFromCol = -1;
        lastMoveToRow = -1;
        lastMoveToCol = -1;
        // Keep the configured clock and matchup; do not reset localSide.
        fireChange();
    }

    // ----- Matchup / CPU -----

    /**
     * Selects who plays each side. {@code human} is the human's side in
     * PLAYER_VS_CPU (null defaults to the first-moving side); it is
     * ignored otherwise. Any CPU search already running for the old
     * setup is discarded via the generation counter.
     */
    public void configureMatchup(Matchup newMatchup, Side human,
            CpuDifficulty difficulty) {
        synchronized (stateLock) {
            gameGeneration++;
            matchup = newMatchup == null ? Matchup.PLAYER_VS_PLAYER : newMatchup;
            humanSide = human != null ? human
                    : (mode == Mode.CHECKERS ? Side.BLACK : Side.WHITE);
            if (difficulty != null) {
                cpuDifficulty = difficulty;
            }
            clearSelection();
            pendingPromotion = null;
        }
        fireChange();
    }

    public Matchup matchup() {
        return matchup;
    }

    public Side humanSide() {
        return humanSide;
    }

    public CpuDifficulty cpuDifficulty() {
        return cpuDifficulty;
    }

    /** Seeded randomness for EASY CPU play (tests); null restores a fresh source. */
    public void setCpuRandom(Random random) {
        cpuRandom = random == null ? new Random() : random;
    }

    public boolean isCpuTurn() {
        if (isGameOver()) {
            return false;
        }
        if (matchup == Matchup.CPU_VS_CPU) {
            return true;
        }
        return matchup == Matchup.PLAYER_VS_CPU && sideToMove() != humanSide;
    }

    public boolean isHumanTurn() {
        if (matchup == Matchup.CPU_VS_CPU) {
            return false;
        }
        if (matchup == Matchup.PLAYER_VS_CPU) {
            return sideToMove() == humanSide;
        }
        return localSide == null || localSide == sideToMove();
    }

    public boolean hasLastMove() {
        return lastMoveFromRow >= 0;
    }

    public int lastMoveFromRow() { return lastMoveFromRow; }
    public int lastMoveFromCol() { return lastMoveFromCol; }
    public int lastMoveToRow() { return lastMoveToRow; }
    public int lastMoveToCol() { return lastMoveToCol; }

    private void recordLastMove(int fromRow, int fromCol, int toRow, int toCol) {
        lastMoveFromRow = fromRow;
        lastMoveFromCol = fromCol;
        lastMoveToRow = toRow;
        lastMoveToCol = toCol;
    }

    /**
     * Computes and applies one full CPU turn, or returns null when it
     * is not the CPU's turn, the game ended meanwhile (resign, flag
     * fall), or a new game / matchup superseded the search. The search
     * itself runs on an engine copy outside the state lock, so callers
     * can (and the Swing UI does) run this on a background thread
     * without freezing input or blocking newGame; only the final
     * application is locked and re-validated.
     */
    public CpuTurnResult playCpuTurn(long budgetMs) {
        final long generation;
        final Mode snapshotMode;
        final Side side;
        final CpuDifficulty difficulty;
        final CheckersEngine checkersCopy;
        final ChessEngine chessCopy;
        synchronized (stateLock) {
            if (!isCpuTurn()) {
                return null;
            }
            generation = gameGeneration;
            snapshotMode = mode;
            side = sideToMove();
            difficulty = cpuDifficulty;
            checkersCopy = snapshotMode == Mode.CHECKERS ? checkers.copy() : null;
            chessCopy = snapshotMode == Mode.CHESS ? chess.copy() : null;
        }
        // --- search, unlocked ---
        final List<String> notations = new ArrayList<String>();
        final List<Object> moves = new ArrayList<Object>();
        boolean wasCapture = false;
        boolean givesCheck = false;
        int fromRow = -1, fromCol = -1, toRow = -1, toCol = -1;
        if (snapshotMode == Mode.CHESS) {
            ChessMove move = GameAi.chooseChessMove(chessCopy, difficulty,
                    cpuRandom, budgetMs);
            if (move == null) {
                return null;
            }
            wasCapture = chessCopy.isCapture(move);
            chessCopy.applyMove(move);
            givesCheck = chessCopy.inCheck();
            moves.add(move);
            notations.add(move.toString());
            fromRow = move.fromRow; fromCol = move.fromCol;
            toRow = move.toRow; toCol = move.toCol;
        } else {
            // One step at a time until the turn passes, so a mandatory
            // multi-jump chain is always completed in this turn.
            while (moves.size() < 32 && !checkersCopy.isGameOver()
                    && checkersCopy.sideToMove() == side) {
                CheckersMove step = GameAi.chooseCheckersMove(checkersCopy,
                        difficulty, cpuRandom, budgetMs);
                if (step == null) {
                    break;
                }
                if (moves.isEmpty()) {
                    fromRow = step.fromRow;
                    fromCol = step.fromCol;
                }
                wasCapture = wasCapture || step.isJump();
                checkersCopy.applyMove(step);
                moves.add(step);
                notations.add(step.toString());
                toRow = step.toRow;
                toCol = step.toCol;
            }
            if (moves.isEmpty()) {
                return null;
            }
        }
        // --- apply, locked and re-validated ---
        synchronized (stateLock) {
            if (generation != gameGeneration || mode != snapshotMode
                    || isGameOver() || !isCpuTurn() || sideToMove() != side) {
                return null;
            }
            try {
                for (Object move : moves) {
                    if (snapshotMode == Mode.CHESS) {
                        chess.applyMove((ChessMove) move);
                    } else {
                        checkers.applyMove((CheckersMove) move);
                    }
                }
            } catch (IllegalArgumentException stale) {
                return null; // position changed under the search; discard
            }
            moveHistory.addAll(notations);
            recordLastMove(fromRow, fromCol, toRow, toCol);
            clearSelection();
            pendingPromotion = null;
        }
        fireChange();
        return new CpuTurnResult(side, notations, wasCapture, givesCheck,
                fromRow, fromCol, toRow, toCol);
    }

    public CpuTurnResult playCpuTurn() {
        return playCpuTurn(0L);
    }

    public void setClockMinutes(int minutes) {
        long ms = Math.max(1, minutes) * 60L * 1000L;
        remainingMs[0] = ms;
        remainingMs[1] = ms;
        timeoutOccurred = false;
        fireChange();
    }

    public long remainingMs(Side side) {
        return remainingMs[side == Side.WHITE ? 0 : 1];
    }

    /** Advances the active player's clock; a flag fall ends the game. */
    public void tick(long elapsedMs) {
        // Spectator mode has no player clock: a demonstration game
        // finishes on the board, not on a flag fall.
        if (matchup == Matchup.CPU_VS_CPU) {
            return;
        }
        synchronized (stateLock) {
            tickLocked(elapsedMs);
        }
    }

    private void tickLocked(long elapsedMs) {
        if (isGameOver() || elapsedMs <= 0) {
            return;
        }
        int idx = sideToMove() == Side.WHITE ? 0 : 1;
        remainingMs[idx] -= elapsedMs;
        if (remainingMs[idx] <= 0) {
            remainingMs[idx] = 0;
            timeoutOccurred = true;
            timeoutWinner = sideToMove().opponent();
            fireChange();
        }
    }

    public boolean isGameOver() {
        if (timeoutOccurred || resigned) {
            return true;
        }
        return mode == Mode.CHECKERS ? checkers.isGameOver() : chess.isGameOver();
    }

    public String outcomeText() {
        if (timeoutOccurred) {
            return (timeoutWinner == Side.WHITE ? "White" : "Black")
                    + " wins on time";
        }
        if (resigned) {
            return (resignWinner == Side.WHITE ? "White" : "Black")
                    + " wins by resignation";
        }
        if (mode == Mode.CHECKERS) {
            switch (checkers.outcome()) {
                case WHITE_WINS: return "White wins - " + checkers.outcomeReason();
                case BLACK_WINS: return "Black wins - " + checkers.outcomeReason();
                case DRAW: return "Draw - " + checkers.outcomeReason();
                default: return "In progress";
            }
        }
        switch (chess.outcome()) {
            case WHITE_WINS: return "White wins - " + chess.outcomeReason();
            case BLACK_WINS: return "Black wins - " + chess.outcomeReason();
            case DRAW: return "Draw - " + chess.outcomeReason();
            default: return chess.inCheck() ? "Check" : "In progress";
        }
    }

    public void resign(Side winner) {
        resigned = true;
        resignWinner = winner;
        fireChange();
    }

    public void setLocalSide(Side side, boolean isHost) {
        localSide = side;
        localSideIsHost = isHost;
    }

    public void clearLocalSide() {
        localSide = null;
    }

    public Side localSide() {
        return localSide;
    }

    public boolean isLocalTurn() {
        return isHumanTurn();
    }

    public boolean hasSelection() {
        return selectedRow >= 0;
    }

    public int selectedRow() {
        return selectedRow;
    }

    public int selectedCol() {
        return selectedCol;
    }

    public boolean hasPendingPromotion() {
        return pendingPromotion != null;
    }

    public List<String> moveHistory() {
        return new ArrayList<String>(moveHistory);
    }

    public String lastError() {
        return lastError;
    }

    /** Squares that hold a piece with at least one legal move. */
    public List<int[]> movableSquares() {
        List<int[]> result = new ArrayList<int[]>();
        if (isGameOver() || (matchup != Matchup.PLAYER_VS_PLAYER && !isHumanTurn())) {
            return result;
        }
        if (mode == Mode.CHECKERS) {
            for (CheckersMove m : checkers.legalMoves()) {
                boolean seen = false;
                for (int[] sq : result) {
                    if (sq[0] == m.fromRow && sq[1] == m.fromCol) {
                        seen = true;
                    }
                }
                if (!seen) {
                    result.add(new int[] { m.fromRow, m.fromCol });
                }
            }
        } else {
            for (ChessMove m : chess.legalMoves()) {
                boolean seen = false;
                for (int[] sq : result) {
                    if (sq[0] == m.fromRow && sq[1] == m.fromCol) {
                        seen = true;
                    }
                }
                if (!seen) {
                    result.add(new int[] { m.fromRow, m.fromCol });
                }
            }
        }
        return result;
    }

    /** Legal destinations from the selected square, with capture flags. */
    public List<int[]> selectedDestinations() {
        List<int[]> result = new ArrayList<int[]>();
        if (!hasSelection()) {
            return result;
        }
        if (mode == Mode.CHECKERS) {
            for (CheckersMove m : checkers.legalMovesFor(selectedRow, selectedCol)) {
                result.add(new int[] { m.toRow, m.toCol, m.isJump() ? 1 : 0 });
            }
        } else {
            for (ChessMove m : chess.legalMovesFor(selectedRow, selectedCol)) {
                result.add(new int[] { m.toRow, m.toCol, chess.isCapture(m) ? 1 : 0 });
            }
        }
        return result;
    }

    public boolean isMovable(int row, int col) {
        for (int[] sq : movableSquares()) {
            if (sq[0] == row && sq[1] == col) {
                return true;
            }
        }
        return false;
    }

    private void clearSelection() {
        selectedRow = -1;
        selectedCol = -1;
    }

    /**
     * Applies a move given in engine notation (coordinate/SAN for chess,
     * coordinate or chain notation for checkers). Used by the network
     * peer and the headless harness path. Returns false on illegal input.
     */
    public boolean applyNotation(String notation) {
        lastError = "";
        try {
            if (mode == Mode.CHECKERS) {
                List<CheckersMove> steps = checkers.applyNotation(notation);
                for (CheckersMove step : steps) {
                    moveHistory.add(step.toString());
                }
                if (!steps.isEmpty()) {
                    recordLastMove(steps.get(0).fromRow, steps.get(0).fromCol,
                            steps.get(steps.size() - 1).toRow,
                            steps.get(steps.size() - 1).toCol);
                }
            } else {
                ChessMove move = chess.applyNotation(notation);
                moveHistory.add(move.toString());
                recordLastMove(move.fromRow, move.fromCol, move.toRow, move.toCol);
            }
            clearSelection();
            pendingPromotion = null;
            fireChange();
            return true;
        } catch (IllegalArgumentException e) {
            lastError = e.getMessage();
            return false;
        }
    }

    /**
     * Applies one move received from a network peer. For checkers this
     * is a single step, so a multi-jump chain arrives step by step and
     * may legitimately leave the chain open; the complete-chain rule
     * in {@link #applyNotation} does not apply here.
     */
    public boolean applyRemoteMove(String notation) {
        lastError = "";
        try {
            if (mode == Mode.CHECKERS) {
                CheckersMove step = checkers.parseSingleStep(notation);
                checkers.applyMove(step);
                moveHistory.add(step.toString());
                recordLastMove(step.fromRow, step.fromCol, step.toRow, step.toCol);
            } else {
                ChessMove move = chess.applyNotation(notation);
                moveHistory.add(move.toString());
                recordLastMove(move.fromRow, move.fromCol, move.toRow, move.toCol);
            }
            if (mode != Mode.CHECKERS || !checkers.isChainActive()) {
                clearSelection();
            } else {
                selectedRow = checkers.chainRow();
                selectedCol = checkers.chainCol();
            }
            pendingPromotion = null;
            fireChange();
            return true;
        } catch (IllegalArgumentException e) {
            lastError = e.getMessage();
            return false;
        }
    }

    /** Handles a board click; see the class docs for the selection model. */
    public ClickResult click(int row, int col) {
        lastError = "";
        if (isGameOver() || !isLocalTurn()) {
            return new ClickResult(ClickOutcome.IGNORED, false, false, null, null);
        }
        if (hasPendingPromotion()) {
            return new ClickResult(ClickOutcome.IGNORED, false, false, null, null);
        }
        // Destination click?
        if (hasSelection()) {
            if (mode == Mode.CHECKERS) {
                for (CheckersMove m : checkers.legalMovesFor(selectedRow, selectedCol)) {
                    if (m.toRow == row && m.toCol == col) {
                        return applyCheckersStep(m);
                    }
                }
            } else {
                List<ChessMove> targets = new ArrayList<ChessMove>();
                for (ChessMove m : chess.legalMovesFor(selectedRow, selectedCol)) {
                    if (m.toRow == row && m.toCol == col) {
                        targets.add(m);
                    }
                }
                if (!targets.isEmpty()) {
                    boolean needsPromo = targets.get(0).promotion != ChessPiece.EMPTY;
                    if (needsPromo) {
                        pendingPromotion = targets.get(0);
                        return new ClickResult(ClickOutcome.NEED_PROMOTION,
                                chess.isCapture(targets.get(0)), false, null, null);
                    }
                    return applyChessMove(targets.get(0));
                }
            }
            // Not a destination: fall through to (re)selection.
        }
        if (isMovable(row, col)) {
            selectedRow = row;
            selectedCol = col;
            SoundEffects.playSelect();
            fireChange();
            return new ClickResult(ClickOutcome.SELECTED, false, false, null, null);
        }
        if (hasSelection()) {
            clearSelection();
            fireChange();
            return new ClickResult(ClickOutcome.CLEARED, false, false, null, null);
        }
        return new ClickResult(ClickOutcome.IGNORED, false, false, null, null);
    }

    private ClickResult applyCheckersStep(CheckersMove step) {
        boolean wasJump = step.isJump();
        checkers.applyMove(step);
        moveHistory.add(step.toString());
        recordLastMove(step.fromRow, step.fromCol, step.toRow, step.toCol);
        boolean chainContinues = checkers.isChainActive();
        if (chainContinues) {
            selectedRow = step.toRow;
            selectedCol = step.toCol;
        } else {
            clearSelection();
        }
        fireChange();
        return new ClickResult(ClickOutcome.MOVED, wasJump, false,
                step.toString(), null);
    }

    private ClickResult applyChessMove(ChessMove move) {
        boolean wasCapture = chess.isCapture(move);
        chess.applyMove(move);
        moveHistory.add(move.toString());
        recordLastMove(move.fromRow, move.fromCol, move.toRow, move.toCol);
        boolean givesCheck = chess.inCheck();
        clearSelection();
        fireChange();
        return new ClickResult(ClickOutcome.MOVED, wasCapture, givesCheck,
                move.toString(), null);
    }

    /** Completes a pending promotion with the chosen piece type. */
    public ClickResult applyPromotion(int promotionType) {
        if (pendingPromotion == null) {
            return new ClickResult(ClickOutcome.ILLEGAL, false, false, null,
                    "No promotion is pending");
        }
        ChessMove chosen = null;
        for (ChessMove m : chess.legalMovesFor(
                pendingPromotion.fromRow, pendingPromotion.fromCol)) {
            if (m.toRow == pendingPromotion.toRow
                    && m.toCol == pendingPromotion.toCol
                    && m.promotion == promotionType) {
                chosen = m;
                break;
            }
        }
        pendingPromotion = null;
        if (chosen == null) {
            return new ClickResult(ClickOutcome.ILLEGAL, false, false, null,
                    "That promotion is not legal here");
        }
        return applyChessMove(chosen);
    }

    public void cancelPromotion() {
        pendingPromotion = null;
        clearSelection();
        fireChange();
    }

    public String statusText() {
        if (isGameOver()) {
            return outcomeText();
        }
        StringBuilder sb = new StringBuilder();
        sb.append(sideToMove() == Side.WHITE ? "White" : "Black").append(" to move");
        if (mode == Mode.CHESS && chess.inCheck()) {
            sb.append(" - check");
        }
        if (mode == Mode.CHECKERS && checkers.isChainActive()) {
            sb.append(" - complete the multi-jump");
        }
        if (matchup == Matchup.CPU_VS_CPU) {
            sb.append(" (CPU vs CPU)");
        } else if (matchup == Matchup.PLAYER_VS_CPU && isCpuTurn()) {
            sb.append(" (CPU)");
        } else if (localSide != null && !isLocalTurn()) {
            sb.append(" (waiting for opponent)");
        }
        return sb.toString();
    }
}
