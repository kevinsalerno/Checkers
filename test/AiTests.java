import java.util.List;
import java.util.Random;

/**
 * Headless CPU tests (no UI): legality, tactics, full CPU vs CPU
 * games to termination, Hard vs a random-move bot, move timing, and
 * the controller matchup state the Swing setup controls drive.
 * Full-game samples are seeded; Hard search is time-bounded, so the
 * exact moves may vary by machine, but the asserted margins (mate /
 * capture-everything against random) are wide.
 */
public final class AiTests {
    private AiTests() {
    }

    public static int run() {
        TestUtil.reset();
        evaluationSanity();
        chessTactics();
        checkersTactics();
        timingAndFallback();
        cpuVsCpuCompletion();
        hardBeatsRandom();
        controllerMatchups();
        staleSearchDiscarded();
        return TestUtil.report("AiTests");
    }

    private static void evaluationSanity() {
        for (CpuDifficulty d : CpuDifficulty.values()) {
            TestUtil.eq(0, GameAi.evaluateChess(new ChessEngine(), Side.WHITE, d),
                    "ai: chess start evaluates level (" + d + ")");
            TestUtil.eq(0, GameAi.evaluateCheckers(new CheckersEngine(), Side.BLACK, d),
                    "ai: checkers start evaluates level (" + d + ")");
        }
        ChessEngine upQueen = new ChessEngine();
        upQueen.loadFen("4k3/8/8/8/8/8/8/3QK3 w - - 0 1");
        TestUtil.check(GameAi.evaluateChess(upQueen, Side.WHITE, CpuDifficulty.HARD) > 700,
                "ai: extra queen scores as winning");
        TestUtil.check(GameAi.evaluateChess(upQueen, Side.BLACK, CpuDifficulty.HARD) < -700,
                "ai: evaluation flips with root side");
    }

    private static void assertLegalChess(ChessEngine e, ChessMove m, String name) {
        TestUtil.check(m != null && e.legalMoves().contains(m), name + ": " + m);
    }

    private static void chessTactics() {
        // Mate in one (Qxf7#) found by Medium and Hard.
        ChessEngine mate = new ChessEngine();
        mate.loadFen("r1bqkbnr/pppp1ppp/2n5/4p2Q/2B1P3/8/PPPP1PPP/RNB1K1NR w KQkq - 0 1");
        for (CpuDifficulty d : new CpuDifficulty[] {
                CpuDifficulty.MEDIUM, CpuDifficulty.HARD }) {
            ChessMove m = GameAi.chooseChessMove(mate, d, new Random(0L));
            assertLegalChess(mate, m, "ai: mate-in-1 move legal (" + d + ")");
            TestUtil.eq("h5f7", String.valueOf(m), "ai: mate in 1 found (" + d + ")");
        }
        // Input engine is not mutated by searching.
        TestUtil.eq(Side.WHITE, mate.sideToMove(), "ai: search leaves input untouched");

        ChessEngine freeQueen = new ChessEngine();
        freeQueen.loadFen("4k3/8/8/3q4/4P3/8/8/4K3 w - - 0 1");
        TestUtil.eq("e4d5", String.valueOf(
                GameAi.chooseChessMove(freeQueen, CpuDifficulty.HARD, new Random(0L))),
                "ai: hard captures the free queen");

        // In check, only evasions exist and the CPU returns one.
        ChessEngine inCheck = new ChessEngine();
        inCheck.loadFen("4r3/8/8/8/8/8/8/4K2k w - - 0 1");
        ChessMove evasion = GameAi.chooseChessMove(inCheck, CpuDifficulty.HARD, new Random(0L));
        assertLegalChess(inCheck, evasion, "ai: check evasion legal");
        inCheck.applyMove(evasion);
        TestUtil.check(!inCheck.inCheck(Side.WHITE), "ai: check actually evaded");

        // En passant is in the move list and wins the pawn.
        ChessEngine ep = new ChessEngine();
        ep.loadFen("k7/8/4b3/3pP3/8/8/8/4K3 w - d6 0 1"); // pawn blocked, e.p. wins a pawn
        ChessMove epMove = GameAi.chooseChessMove(ep, CpuDifficulty.HARD, new Random(0L));
        assertLegalChess(ep, epMove, "ai: en-passant position legal");
        TestUtil.check(epMove.isEnPassant, "ai: hard takes en passant: " + epMove);

        // Promotion picks the queen.
        ChessEngine promo = new ChessEngine();
        promo.loadFen("8/P7/8/8/8/8/k6K/8 w - - 0 1");
        ChessMove p = GameAi.chooseChessMove(promo, CpuDifficulty.HARD, new Random(0L));
        assertLegalChess(promo, p, "ai: promotion legal");
        TestUtil.eq(ChessPiece.QUEEN, p.promotion, "ai: promotes to queen");

        // Castling position: whatever is chosen is fully legal (rights,
        // through-check bans are the engine's legalMoves).
        ChessEngine castle = new ChessEngine();
        castle.loadFen("r3k2r/pp1pp1pp/8/8/8/8/PP1PP1PP/R3K2R w KQkq - 0 1");
        assertLegalChess(castle,
                GameAi.chooseChessMove(castle, CpuDifficulty.MEDIUM, new Random(0L)),
                "ai: castling position legal");

        // Game over -> null, and EASY is deterministic for a fixed seed.
        ChessEngine mateDone = new ChessEngine();
        for (String mv : new String[] { "f2f3", "e7e5", "g2g4", "d8h4" }) {
            mateDone.applyNotation(mv);
        }
        TestUtil.check(mateDone.isGameOver(), "ai: fool's mate is over");
        TestUtil.check(GameAi.chooseChessMove(mateDone, CpuDifficulty.HARD,
                new Random(0L)) == null, "ai: no move when the game is over");
        ChessMove a = GameAi.chooseChessMove(new ChessEngine(),
                CpuDifficulty.EASY, new Random(99L));
        ChessMove b = GameAi.chooseChessMove(new ChessEngine(),
                CpuDifficulty.EASY, new Random(99L));
        TestUtil.eq(String.valueOf(a), String.valueOf(b),
                "ai: easy is seeded-deterministic");
    }

    private static void checkersTactics() {
        // Mandatory capture: a jump exists, so the CPU must jump.
        CheckersEngine e = new CheckersEngine();
        e.clearBoard();
        e.setPiece(5, 2, CheckersEngine.WHITE_MAN);
        e.setPiece(6, 5, CheckersEngine.WHITE_MAN);
        e.setPiece(4, 3, CheckersEngine.BLACK_MAN);
        e.setPiece(0, 1, CheckersEngine.BLACK_MAN);
        e.setSideToMove(Side.WHITE);
        CheckersMove m = GameAi.chooseCheckersMove(e, CpuDifficulty.HARD, new Random(0L));
        TestUtil.check(m != null && e.legalMoves().contains(m) && m.isJump(),
                "ai: mandatory jump taken: " + m);

        // King vs man endgame move is legal; finished game gives null.
        CheckersEngine end = new CheckersEngine();
        end.clearBoard();
        end.setPiece(4, 3, CheckersEngine.WHITE_KING);
        end.setPiece(2, 5, CheckersEngine.BLACK_MAN);
        end.setSideToMove(Side.WHITE);
        CheckersMove k = GameAi.chooseCheckersMove(end, CpuDifficulty.HARD, new Random(0L));
        TestUtil.check(k != null && end.legalMoves().contains(k),
                "ai: king endgame move legal: " + k);
    }

    private static void timingAndFallback() {
        ChessEngine kiwipete = new ChessEngine();
        kiwipete.loadFen("r3k2r/p1ppqpb1/bn2pnp1/3PN3/1p2P3/2N2Q1p/PPPBBPPP/R3K2R w KQkq - 0 1");
        for (CpuDifficulty d : CpuDifficulty.values()) {
            long start = System.nanoTime();
            ChessMove m = GameAi.chooseChessMove(kiwipete, d, new Random(1L));
            long ms = (System.nanoTime() - start) / 1000000L;
            assertLegalChess(kiwipete, m, "ai: kiwipete legal (" + d + ")");
            TestUtil.check(ms < 2000L,
                    "ai: chess " + d + " under 2s (was " + ms + "ms)");
        }
        long start = System.nanoTime();
        CheckersMove c = GameAi.chooseCheckersMove(new CheckersEngine(),
                CpuDifficulty.HARD, new Random(1L));
        long ms = (System.nanoTime() - start) / 1000000L;
        TestUtil.check(c != null && ms < 2000L,
                "ai: checkers hard under 2s (was " + ms + "ms)");
        // A 1ms budget still returns a legal move (last completed
        // iteration or the ordered fallback), never null/hangs.
        ChessMove rushed = GameAi.chooseChessMove(kiwipete, CpuDifficulty.HARD,
                new Random(0L), 1L);
        assertLegalChess(kiwipete, rushed, "ai: 1ms budget fallback legal");
        CheckersEngine ck = new CheckersEngine();
        CheckersMove rushedCk = GameAi.chooseCheckersMove(ck, CpuDifficulty.HARD,
                new Random(0L), 1L);
        TestUtil.check(rushedCk != null && ck.legalMoves().contains(rushedCk),
                "ai: checkers 1ms budget fallback legal");
    }

    private static void cpuVsCpuCompletion() {
        ChessEngine chess = new ChessEngine();
        Random ai = new Random(42L);
        int ply = 0;
        boolean allLegal = true;
        while (!chess.isGameOver() && ply < 1000) {
            ChessMove m = GameAi.chooseChessMove(chess, CpuDifficulty.EASY, ai);
            if (m == null || !chess.legalMoves().contains(m)) {
                allLegal = false;
                break;
            }
            chess.applyMove(m);
            ply++;
        }
        TestUtil.check(allLegal, "ai: CPU vs CPU chess every move legal");
        TestUtil.check(chess.isGameOver(),
                "ai: CPU vs CPU chess terminates (" + chess.outcome() + " "
                        + chess.outcomeReason() + ", " + ply + " ply)");

        CheckersEngine checkers = new CheckersEngine();
        Random ai2 = new Random(42L);
        ply = 0;
        allLegal = true;
        while (!checkers.isGameOver() && ply < 2000) {
            CheckersMove m = GameAi.chooseCheckersMove(checkers,
                    CpuDifficulty.MEDIUM, ai2);
            if (m == null || !checkers.legalMoves().contains(m)) {
                allLegal = false;
                break;
            }
            checkers.applyMove(m);
            ply++;
        }
        TestUtil.check(allLegal, "ai: CPU vs CPU checkers every step legal");
        TestUtil.check(checkers.isGameOver(),
                "ai: CPU vs CPU checkers terminates (" + checkers.outcome() + " "
                        + checkers.outcomeReason() + ", " + ply + " ply)");
    }

    private static void hardBeatsRandom() {
        for (Side hardSide : new Side[] { Side.WHITE, Side.BLACK }) {
            ChessEngine e = new ChessEngine();
            Random rnd = new Random(hardSide == Side.WHITE ? 42L : 7L);
            Random ai = new Random(43L);
            long maxMoveMs = 0;
            int ply = 0;
            while (!e.isGameOver() && ply < 1000) {
                if (e.sideToMove() == hardSide) {
                    long s = System.nanoTime();
                    ChessMove m = GameAi.chooseChessMove(e, CpuDifficulty.HARD, ai);
                    maxMoveMs = Math.max(maxMoveMs, (System.nanoTime() - s) / 1000000L);
                    e.applyMove(m);
                } else {
                    List<ChessMove> legal = e.legalMoves();
                    e.applyMove(legal.get(rnd.nextInt(legal.size())));
                }
                ply++;
            }
            TestUtil.eq(hardSide == Side.WHITE
                            ? ChessEngine.Outcome.WHITE_WINS
                            : ChessEngine.Outcome.BLACK_WINS,
                    e.outcome(),
                    "ai: hard chess (" + hardSide + ") beats random, " + ply
                            + " ply, " + e.outcomeReason());
            TestUtil.check(maxMoveMs < 2000L,
                    "ai: hard chess slowest move under 2s (" + maxMoveMs + "ms)");
        }
        int hardWins = 0;
        for (int i = 0; i < 4; i++) {
            Side hardSide = i % 2 == 0 ? Side.BLACK : Side.WHITE;
            CheckersEngine e = new CheckersEngine();
            Random rnd = new Random(100L + i);
            Random ai = new Random(101L + i);
            int ply = 0;
            while (!e.isGameOver() && ply < 2000) {
                if (e.sideToMove() == hardSide) {
                    e.applyMove(GameAi.chooseCheckersMove(e, CpuDifficulty.HARD, ai));
                } else {
                    List<CheckersMove> legal = e.legalMoves();
                    e.applyMove(legal.get(rnd.nextInt(legal.size())));
                }
                ply++;
            }
            if (e.outcome() == (hardSide == Side.WHITE
                    ? CheckersEngine.Outcome.WHITE_WINS
                    : CheckersEngine.Outcome.BLACK_WINS)) {
                hardWins++;
            }
        }
        TestUtil.eq(4, hardWins, "ai: hard checkers beats random 4/4 (both sides)");
    }

    private static void controllerMatchups() {
        // Player 1 vs CPU, human White (chess): no CPU turn until the
        // human moves, then the CPU replies and is highlighted.
        GameController c = new GameController();
        c.newGame(GameController.Mode.CHESS);
        c.configureMatchup(GameController.Matchup.PLAYER_VS_CPU, Side.WHITE,
                CpuDifficulty.MEDIUM);
        c.setCpuRandom(new Random(5L));
        TestUtil.check(!c.isCpuTurn() && c.playCpuTurn() == null,
                "matchup: CPU waits for the human");
        c.click(6, 4);
        TestUtil.eq(GameController.ClickOutcome.MOVED, c.click(4, 4).outcome,
                "matchup: human e2e4 applies");
        TestUtil.check(c.isCpuTurn() && c.movableSquares().isEmpty(),
                "matchup: no human guidance on the CPU turn");
        TestUtil.eq(GameController.ClickOutcome.IGNORED, c.click(1, 4).outcome,
                "matchup: clicks ignored on the CPU turn");
        GameController.CpuTurnResult reply = c.playCpuTurn();
        TestUtil.check(reply != null && reply.side == Side.BLACK
                && c.sideToMove() == Side.WHITE,
                "matchup: CPU replies as Black: " + (reply == null ? null : reply.notations));
        TestUtil.check(c.hasLastMove() && c.lastMoveToRow() == reply.toRow
                && c.lastMoveToCol() == reply.toCol,
                "matchup: CPU last move highlighted");

        // Human Black: the CPU (White) moves first.
        GameController first = new GameController();
        first.newGame(GameController.Mode.CHESS);
        first.configureMatchup(GameController.Matchup.PLAYER_VS_CPU, Side.BLACK,
                CpuDifficulty.EASY);
        first.setCpuRandom(new Random(5L));
        GameController.CpuTurnResult opening = first.playCpuTurn();
        TestUtil.check(opening != null && opening.side == Side.WHITE
                && first.sideToMove() == Side.BLACK,
                "matchup: CPU moves first when the human is Black");

        // Checkers multi-jump: one CPU turn completes the whole chain.
        GameController chain = new GameController();
        chain.newGame(GameController.Mode.CHECKERS);
        chain.checkers().clearBoard();
        chain.checkers().setPiece(5, 2, CheckersEngine.WHITE_MAN);
        chain.checkers().setPiece(4, 3, CheckersEngine.BLACK_MAN);
        chain.checkers().setPiece(2, 5, CheckersEngine.BLACK_MAN);
        chain.checkers().setPiece(0, 1, CheckersEngine.BLACK_MAN);
        chain.checkers().setSideToMove(Side.WHITE);
        chain.configureMatchup(GameController.Matchup.PLAYER_VS_CPU, Side.BLACK,
                CpuDifficulty.HARD);
        GameController.CpuTurnResult jumps = chain.playCpuTurn();
        TestUtil.check(jumps != null && jumps.notations.size() == 2 && jumps.wasCapture,
                "matchup: CPU completes the multi-jump in one turn: "
                        + (jumps == null ? null : jumps.notations));
        TestUtil.check(!chain.checkers().isChainActive()
                && chain.sideToMove() == Side.BLACK
                && chain.lastMoveFromRow() == 5 && chain.lastMoveToRow() == 1,
                "matchup: chain closed, origin/destination highlighted");

        // CPU vs CPU spectator: clicks ignored, clock does not run,
        // turns alternate (pace/pause are the UI driver's job).
        GameController spec = new GameController();
        spec.newGame(GameController.Mode.CHESS);
        spec.configureMatchup(GameController.Matchup.CPU_VS_CPU, null,
                CpuDifficulty.EASY);
        spec.setCpuRandom(new Random(3L));
        TestUtil.eq(GameController.ClickOutcome.IGNORED, spec.click(6, 4).outcome,
                "matchup: spectator clicks ignored");
        spec.setClockMinutes(1);
        spec.tick(10 * 60 * 1000L);
        TestUtil.check(!spec.isGameOver(), "matchup: spectator clock does not flag");
        GameController.CpuTurnResult t1 = spec.playCpuTurn();
        GameController.CpuTurnResult t2 = spec.playCpuTurn();
        TestUtil.check(t1 != null && t2 != null && t1.side == Side.WHITE
                && t2.side == Side.BLACK && spec.moveHistory().size() == 2,
                "matchup: spectator turns alternate");

        // Player 1 vs Player 2 is unchanged local pass-and-play.
        GameController local = new GameController();
        local.newGame(GameController.Mode.CHESS);
        local.configureMatchup(GameController.Matchup.PLAYER_VS_PLAYER, null,
                CpuDifficulty.MEDIUM);
        TestUtil.check(!local.isCpuTurn() && local.playCpuTurn() == null
                && !local.movableSquares().isEmpty(),
                "matchup: local game has no CPU turn");
    }

    private static void staleSearchDiscarded() {
        final GameController c = new GameController();
        c.newGame(GameController.Mode.CHESS);
        c.configureMatchup(GameController.Matchup.CPU_VS_CPU, null,
                CpuDifficulty.HARD);
        final GameController.CpuTurnResult[] result =
                new GameController.CpuTurnResult[1];
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                result[0] = c.playCpuTurn();
            }
        });
        worker.start();
        try {
            Thread.sleep(60L); // Hard chess search is still running
            c.newGame(GameController.Mode.CHECKERS); // supersede it
            worker.join(10000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        TestUtil.check(!worker.isAlive(), "matchup: stale CPU worker finishes");
        TestUtil.check(result[0] == null && c.moveHistory().isEmpty()
                && c.mode() == GameController.Mode.CHECKERS,
                "matchup: stale CPU move discarded after new game");
    }
}
