'use strict';

/**
 * Built-in CPU opponent for both games, written from scratch: minimax
 * with alpha-beta pruning, capture/promotion-first move ordering and
 * time-bounded iterative deepening. JS mirror of src/GameAi.java (same
 * tiers, budgets and evaluation); no external engine is used. Search
 * plugs straight into the rules engines, so every returned move is
 * drawn from legalMoves() -- mandatory multi-jumps (searched step by
 * step, side to move decides who maximises), castling, en passant,
 * promotion and check evasion are legal by construction. The input
 * engine is never mutated.
 *
 * Tiers: easy depth 2, material only, seeded jitter; medium
 * iterative deepening to depth 4 within 300 ms, + piece-square /
 * advancement; hard to depth 6 (chess) or 10 (checkers) within
 * 600 ms, full positional heuristics, keeping the last completed
 * iteration when a deeper one is cut (well under the 2 s budget).
 * Chess search applies moves unchecked, so repetition is not
 * re-adjudicated in the tree (the real engine adjudicates applied
 * moves, guaranteeing termination); mate/stalemate/fifty-move/
 * insufficient material are scored in the tree.
 */

const chess = require('./rules/chess');
const checkers = require('./rules/checkers');

const DIFFICULTIES = ['easy', 'medium', 'hard'];
const MATE = 100000;
const INF = 1000000;
const CHESS_VALUE = [0, 100, 320, 330, 500, 900, 0];
const MAN_VALUE = 100;
const KING_VALUE = 300;

function defaultBudgetMs(difficulty) {
  return difficulty === 'easy' ? 200 : difficulty === 'medium' ? 300 : 600;
}

function maxDepth(gameType, difficulty) {
  if (difficulty === 'easy') return 2;
  if (difficulty === 'medium') return 4;
  return gameType === 'chess' ? 6 : 10;
}

/** Deterministic seeded RNG (easy jitter + tests). */
function mulberry32(seed) {
  let a = (seed >>> 0) || 1;
  return function rng() {
    a |= 0; a = (a + 0x6D2B79F5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

class SearchTimeout extends Error {}

function makeSearch(root, difficulty, budgetMs) {
  return {
    root, difficulty,
    deadline: Date.now() + budgetMs,
    nodes: 0,
    tick() {
      this.nodes++;
      if ((this.nodes & 1023) === 0 && Date.now() > this.deadline) {
        throw new SearchTimeout();
      }
    },
  };
}

// Piece-square tables from White's side, row 0 = rank 8 (same as GameAi.java).

const PST_PAWN = [
  [0, 0, 0, 0, 0, 0, 0, 0],
  [50, 50, 50, 50, 50, 50, 50, 50],
  [10, 10, 20, 30, 30, 20, 10, 10],
  [5, 5, 10, 25, 25, 10, 5, 5],
  [0, 0, 0, 20, 20, 0, 0, 0],
  [5, -5, -10, 0, 0, -10, -5, 5],
  [5, 10, 10, -20, -20, 10, 10, 5],
  [0, 0, 0, 0, 0, 0, 0, 0],
];
const PST_KNIGHT = [
  [-50, -40, -30, -30, -30, -30, -40, -50],
  [-40, -20, 0, 0, 0, 0, -20, -40],
  [-30, 0, 10, 15, 15, 10, 0, -30],
  [-30, 5, 15, 20, 20, 15, 5, -30],
  [-30, 0, 15, 20, 20, 15, 0, -30],
  [-30, 5, 10, 15, 15, 10, 5, -30],
  [-40, -20, 0, 5, 5, 0, -20, -40],
  [-50, -40, -30, -30, -30, -30, -40, -50],
];
const PST_BISHOP = [
  [-20, -10, -10, -10, -10, -10, -10, -20],
  [-10, 0, 0, 0, 0, 0, 0, -10],
  [-10, 0, 5, 10, 10, 5, 0, -10],
  [-10, 5, 5, 10, 10, 5, 5, -10],
  [-10, 0, 10, 10, 10, 10, 0, -10],
  [-10, 10, 10, 10, 10, 10, 10, -10],
  [-10, 5, 0, 0, 0, 0, 5, -10],
  [-20, -10, -10, -10, -10, -10, -10, -20],
];
const PST_ROOK = [
  [0, 0, 0, 0, 0, 0, 0, 0],
  [5, 10, 10, 10, 10, 10, 10, 5],
  [-5, 0, 0, 0, 0, 0, 0, -5],
  [-5, 0, 0, 0, 0, 0, 0, -5],
  [-5, 0, 0, 0, 0, 0, 0, -5],
  [-5, 0, 0, 0, 0, 0, 0, -5],
  [-5, 0, 0, 0, 0, 0, 0, -5],
  [0, 0, 0, 5, 5, 0, 0, 0],
];
const PST_QUEEN = [
  [-20, -10, -10, -5, -5, -10, -10, -20],
  [-10, 0, 0, 0, 0, 0, 0, -10],
  [-10, 0, 5, 5, 5, 5, 0, -10],
  [-5, 0, 5, 5, 5, 5, 0, -5],
  [0, 0, 5, 5, 5, 5, 0, -5],
  [-10, 5, 5, 5, 5, 5, 0, -10],
  [-10, 0, 5, 0, 0, 0, 0, -10],
  [-20, -10, -10, -5, -5, -10, -10, -20],
];
const PST_KING_MG = [
  [-30, -40, -40, -50, -50, -40, -40, -30],
  [-30, -40, -40, -50, -50, -40, -40, -30],
  [-30, -40, -40, -50, -50, -40, -40, -30],
  [-30, -40, -40, -50, -50, -40, -40, -30],
  [-20, -30, -30, -40, -40, -30, -30, -20],
  [-10, -20, -20, -20, -20, -20, -20, -10],
  [20, 20, 0, 0, 0, 0, 20, 20],
  [20, 30, 10, 0, 0, 10, 30, 20],
];
const PST_KING_EG = [
  [-50, -40, -30, -20, -20, -30, -40, -50],
  [-30, -20, -10, 0, 0, -10, -20, -30],
  [-30, -10, 20, 30, 30, 20, -10, -30],
  [-30, -10, 30, 40, 40, 30, -10, -30],
  [-30, -10, 30, 40, 40, 30, -10, -30],
  [-30, -10, 20, 30, 30, 20, -10, -30],
  [-30, -30, 0, 0, 0, 0, -30, -30],
  [-50, -30, -30, -30, -30, -30, -30, -50],
];

// ---------------- chess ----------------

function chessSide(engine) {
  return engine.sideToMove() === 'w' ? 'white' : 'black';
}

function pst(type, side, row, col, endgame) {
  const r = side === 'white' ? row : 7 - row;
  switch (type) {
    case chess.PAWN: return PST_PAWN[r][col];
    case chess.KNIGHT: return PST_KNIGHT[r][col];
    case chess.BISHOP: return PST_BISHOP[r][col];
    case chess.ROOK: return PST_ROOK[r][col];
    case chess.QUEEN: return PST_QUEEN[r][col];
    case chess.KING: return endgame ? PST_KING_EG[r][col] : PST_KING_MG[r][col];
    default: return 0;
  }
}

/** Chosen legal chess move, or null when no legal move exists. */
function chooseChessMove(engine, difficulty, opts = {}) {
  const legal = engine.legalMoves();
  if (legal.length === 0) return null;
  if (legal.length === 1) return legal[0];
  const search = makeSearch(chessSide(engine), difficulty,
    opts.budgetMs > 0 ? opts.budgetMs : defaultBudgetMs(difficulty));
  const rng = opts.rng || mulberry32(0);
  let best = null;
  for (let depth = 1; depth <= maxDepth('chess', difficulty); depth++) {
    try {
      best = chessRoot(engine, legal, depth, search, rng);
    } catch (err) {
      if (err instanceof SearchTimeout) break; // last completed iteration
      throw err;
    }
  }
  return best || orderChess(engine, legal)[0];
}

// Search copies drop the repetition table: the tree never re-adjudicates
// repetition (the real engine does, on applied moves), and cloning a
// game-length table for every legal-move probe dominated the search.
function searchCopy(engine) {
  const copy = engine.copy();
  copy.counts = Object.create(null);
  return copy;
}

function chessRoot(engine, legal, depth, search, rng) {
  let alpha = -INF;
  let best = null;
  let bestScore = -Infinity;
  for (const move of orderChess(engine, legal)) {
    const next = searchCopy(engine);
    next._applyUnchecked(move);
    // Easy compares exact scores before jitter: full window.
    const window = search.difficulty === 'easy' ? -INF : alpha;
    let score = chessSearch(next, depth - 1, 1, window, INF, search);
    alpha = Math.max(alpha, score);
    if (search.difficulty === 'easy') score += Math.floor(rng() * 161) - 80;
    if (score > bestScore) { bestScore = score; best = move; }
  }
  return best;
}

function chessSearch(engine, depth, ply, alpha, beta, search) {
  search.tick();
  const legal = engine.legalMoves();
  if (legal.length === 0) {
    if (!engine.inCheck()) return 0; // stalemate
    return chessSide(engine) === search.root ? -MATE + ply : MATE - ply;
  }
  if (engine.halfmoveClock() >= 100 || engine.insufficientMaterial()) return 0;
  if (depth === 0) return evaluateChess(engine, search.root, search.difficulty);
  const maximise = chessSide(engine) === search.root;
  let best = maximise ? -INF : INF;
  for (const move of orderChess(engine, legal)) {
    const next = searchCopy(engine);
    next._applyUnchecked(move);
    const score = chessSearch(next, depth - 1, ply + 1, alpha, beta, search);
    if (maximise) { best = Math.max(best, score); alpha = Math.max(alpha, score); }
    else { best = Math.min(best, score); beta = Math.min(beta, score); }
    if (beta <= alpha) break; // alpha-beta cutoff
  }
  return best;
}

/** Captures (MVV-LVA) and promotions first, then developing quiets. */
function orderChess(engine, moves) {
  return moves.slice().sort((a, b) => chessMoveScore(engine, b) - chessMoveScore(engine, a));
}

function chessMoveScore(engine, move) {
  let score = 0;
  const captured = engine.pieceAt(move.toRow, move.toCol);
  if (captured !== chess.EMPTY) {
    score += 10000 + CHESS_VALUE[chess.typeOf(captured)] * 10
      - CHESS_VALUE[chess.typeOf(engine.pieceAt(move.fromRow, move.fromCol))];
  } else if (move.isEnPassant) {
    score += 10000 + CHESS_VALUE[chess.PAWN] * 10;
  }
  if (move.promotion !== chess.EMPTY) score += 9000 + CHESS_VALUE[move.promotion];
  if (move.isCastling) score += 500;
  const piece = engine.pieceAt(move.fromRow, move.fromCol);
  if (piece !== chess.EMPTY) {
    const side = chess.sideOfPiece(piece) === 'w' ? 'white' : 'black';
    const type = chess.typeOf(piece);
    score += pst(type, side, move.toRow, move.toCol, false)
      - pst(type, side, move.fromRow, move.fromCol, false);
  }
  return score;
}

/**
 * Static score in centipawns from root's point of view ('white' /
 * 'black'). Easy: material only. Medium: + piece-square tables.
 * Hard: + bishop pair, pawn structure, rook files, king shield,
 * endgame king table and mop-up when well ahead.
 */
function evaluateChess(engine, root, difficulty) {
  const positional = difficulty !== 'easy';
  const full = difficulty === 'hard';
  let nonPawnMaterial = 0;
  let queenOnBoard = false;
  for (let r = 0; r < 8; r++) {
    for (let c = 0; c < 8; c++) {
      const type = chess.typeOf(engine.pieceAt(r, c));
      if (type === chess.QUEEN) queenOnBoard = true;
      if (type !== chess.EMPTY && type !== chess.PAWN && type !== chess.KING) {
        nonPawnMaterial += CHESS_VALUE[type];
      }
    }
  }
  const endgame = !queenOnBoard || nonPawnMaterial <= 2600;
  let score = 0; // White minus Black
  let materialDiff = 0;
  const bishops = [0, 0];
  const pawnsByFile = [new Array(8).fill(0), new Array(8).fill(0)];
  const kingAt = [[-1, -1], [-1, -1]];
  const pawnSquares = [];
  const rookSquares = [];
  for (let r = 0; r < 8; r++) {
    for (let c = 0; c < 8; c++) {
      const piece = engine.pieceAt(r, c);
      if (piece === chess.EMPTY) continue;
      const side = chess.sideOfPiece(piece) === 'w' ? 'white' : 'black';
      const sign = side === 'white' ? 1 : -1;
      const idx = side === 'white' ? 0 : 1;
      const type = chess.typeOf(piece);
      let value = CHESS_VALUE[type];
      if (positional) value += pst(type, side, r, c, endgame);
      score += sign * value;
      materialDiff += sign * CHESS_VALUE[type];
      if (type === chess.BISHOP) bishops[idx]++;
      else if (type === chess.PAWN) { pawnsByFile[idx][c]++; pawnSquares.push([r, c, idx]); }
      else if (type === chess.ROOK) rookSquares.push([r, c, idx]);
      else if (type === chess.KING) kingAt[idx] = [r, c];
    }
  }
  if (full) {
    for (let idx = 0; idx < 2; idx++) {
      const sign = idx === 0 ? 1 : -1;
      if (bishops[idx] >= 2) score += sign * 30;
      for (let c = 0; c < 8; c++) {
        if (pawnsByFile[idx][c] > 1) score -= sign * 12 * (pawnsByFile[idx][c] - 1);
        const neighbour = (c > 0 && pawnsByFile[idx][c - 1] > 0)
          || (c < 7 && pawnsByFile[idx][c + 1] > 0);
        if (pawnsByFile[idx][c] > 0 && !neighbour) score -= sign * 10 * pawnsByFile[idx][c];
      }
    }
    const passedBonus = [0, 5, 10, 20, 35, 60, 100, 0];
    for (const [r, c, idx] of pawnSquares) {
      let passed = true;
      for (const [er, ec, eidx] of pawnSquares) {
        if (eidx === idx || Math.abs(ec - c) > 1) continue;
        if (idx === 0 ? er < r : er > r) passed = false;
      }
      if (passed) {
        const progress = idx === 0 ? 6 - r : r - 1;
        if (progress >= 0 && progress < passedBonus.length) {
          score += (idx === 0 ? 1 : -1) * passedBonus[progress];
        }
      }
    }
    for (const [, c, idx] of rookSquares) {
      const ownPawn = pawnsByFile[idx][c] > 0;
      const enemyPawn = pawnsByFile[1 - idx][c] > 0;
      if (!ownPawn) score += (idx === 0 ? 1 : -1) * (enemyPawn ? 8 : 15);
    }
    if (!endgame) {
      for (let idx = 0; idx < 2; idx++) {
        const [kr, kc] = kingAt[idx];
        if (kr < 0) continue;
        const front = idx === 0 ? kr - 1 : kr + 1;
        let shield = 0;
        for (let dc = -1; dc <= 1; dc++) {
          const c = kc + dc;
          if (chess.inBounds(front, c)
              && engine.pieceAt(front, c)
                === chess.pieceOf(chess.PAWN, idx === 0 ? 'w' : 'b')) shield++;
        }
        score += (idx === 0 ? 1 : -1) * shield * 10;
      }
    } else if (Math.abs(materialDiff) >= 500 && kingAt[0][0] >= 0 && kingAt[1][0] >= 0) {
      const loser = materialDiff > 0 ? 1 : 0;
      const [lr, lc] = kingAt[loser];
      const edgeDistance = Math.max(Math.abs(2 * lr - 7), Math.abs(2 * lc - 7));
      const kingDistance = Math.abs(kingAt[0][0] - kingAt[1][0])
        + Math.abs(kingAt[0][1] - kingAt[1][1]);
      score += (materialDiff > 0 ? 1 : -1) * (edgeDistance * 10 + (14 - kingDistance) * 5);
    }
  }
  const out = root === 'white' ? score : -score;
  return out === 0 ? 0 : out;
}

// ---------------- checkers ----------------

/** Chosen legal checkers step, or null when the game is over. */
function chooseCheckersMove(engine, difficulty, opts = {}) {
  const legal = engine.legalMoves();
  if (legal.length === 0) return null;
  if (legal.length === 1) return legal[0];
  const search = makeSearch(engine.sideToMove(), difficulty,
    opts.budgetMs > 0 ? opts.budgetMs : defaultBudgetMs(difficulty));
  const rng = opts.rng || mulberry32(0);
  let best = null;
  for (let depth = 1; depth <= maxDepth('checkers', difficulty); depth++) {
    try {
      best = checkersRoot(engine, legal, depth, search, rng);
    } catch (err) {
      if (err instanceof SearchTimeout) break;
      throw err;
    }
  }
  return best || orderCheckers(engine, legal)[0];
}

function checkersRoot(engine, legal, depth, search, rng) {
  let alpha = -INF;
  let best = null;
  let bestScore = -Infinity;
  for (const move of orderCheckers(engine, legal)) {
    const next = engine.copy();
    next.applyStep(move);
    const window = search.difficulty === 'easy' ? -INF : alpha;
    let score = checkersSearch(next, depth - 1, 1, window, INF, search);
    alpha = Math.max(alpha, score);
    if (search.difficulty === 'easy') score += Math.floor(rng() * 121) - 60;
    if (score > bestScore) { bestScore = score; best = move; }
  }
  return best;
}

function checkersSearch(engine, depth, ply, alpha, beta, search) {
  search.tick();
  if (engine.isGameOver()) {
    const outcome = engine.result();
    if (outcome === 'DRAW') return 0;
    const winner = outcome === 'WHITE_WINS' ? 'white' : 'black';
    return winner === search.root ? MATE - ply : -MATE + ply;
  }
  if (depth === 0) return evaluateCheckers(engine, search.root, search.difficulty);
  const legal = engine.legalMoves();
  if (legal.length === 0) {
    return engine.sideToMove() === search.root ? -MATE + ply : MATE - ply;
  }
  // Mid-chain the same side moves again: side to move, not parity.
  const maximise = engine.sideToMove() === search.root;
  let best = maximise ? -INF : INF;
  for (const move of orderCheckers(engine, legal)) {
    const next = engine.copy();
    next.applyStep(move);
    const score = checkersSearch(next, depth - 1, ply + 1, alpha, beta, search);
    if (maximise) { best = Math.max(best, score); alpha = Math.max(alpha, score); }
    else { best = Math.min(best, score); beta = Math.min(beta, score); }
    if (beta <= alpha) break;
  }
  return best;
}

/** Jumps first (king captures first), then crowning and advancing. */
function orderCheckers(engine, moves) {
  return moves.slice().sort((a, b) => checkersMoveScore(engine, b) - checkersMoveScore(engine, a));
}

function checkersMoveScore(engine, move) {
  let score = 0;
  if (move.capRow >= 0) {
    const captured = engine.pieceAt(move.capRow, move.capCol);
    score += 10000 + (checkers.isKing(captured) ? KING_VALUE : MAN_VALUE);
  }
  const piece = engine.pieceAt(move.fromRow, move.fromCol);
  if (!checkers.isKing(piece) && (move.toRow === 0 || move.toRow === 7)) score += 9000;
  if (piece !== checkers.EMPTY && move.capRow < 0) {
    const side = checkers.sideOf(piece);
    const progress = side === 'white' ? 6 - move.toRow : move.toRow - 1;
    score += Math.max(0, progress) * 10;
    if (move.toRow >= 2 && move.toRow <= 5 && move.toCol >= 2 && move.toCol <= 5) score += 15;
  }
  return score;
}

/**
 * Static score from root's point of view. Easy: material (king =
 * three men). Medium: + advancement and centre. Hard: + back-row
 * defence, promotion proximity, king centralisation, mobility.
 */
function evaluateCheckers(engine, root, difficulty) {
  const positional = difficulty !== 'easy';
  const full = difficulty === 'hard';
  let score = 0; // White minus Black
  for (let r = 0; r < 8; r++) {
    for (let c = 0; c < 8; c++) {
      const piece = engine.pieceAt(r, c);
      if (piece === checkers.EMPTY) continue;
      const side = checkers.sideOf(piece);
      const sign = side === 'white' ? 1 : -1;
      const king = checkers.isKing(piece);
      let value = king ? KING_VALUE : MAN_VALUE;
      if (positional) {
        const centre = r >= 2 && r <= 5 && c >= 2 && c <= 5;
        if (king) {
          if (centre) value += 12;
        } else {
          const progress = side === 'white' ? 6 - r : r - 1;
          value += Math.max(0, progress) * 6;
          if (centre) value += 6;
          if (full) {
            if ((side === 'white' && r === 7) || (side === 'black' && r === 0)) value += 8;
            if (progress >= 5) value += 12;
          }
        }
        if (full) value += mobility(engine, r, c, piece) * 2;
      }
      score += sign * value;
    }
  }
  const out = root === 'white' ? score : -score;
  return out === 0 ? 0 : out;
}

function mobility(engine, row, col, piece) {
  let count = 0;
  const fwd = checkers.sideOf(piece) === 'white' ? -1 : 1;
  const dirs = checkers.isKing(piece)
    ? [[-1, -1], [-1, 1], [1, -1], [1, 1]]
    : [[fwd, -1], [fwd, 1]];
  for (const [dr, dc] of dirs) {
    const r = row + dr;
    const c = col + dc;
    if (checkers.inBounds(r, c) && engine.pieceAt(r, c) === checkers.EMPTY) count++;
  }
  return count;
}

// ---------------- whole CPU turn (worker entry logic) ----------------

/**
 * Computes one full CPU turn from a serialized engine state without
 * persisting anything: returns {side, moves, notations, capture,
 * check, from, to} (squares algebraic), or null when the game is
 * over. A checkers chain is completed step by step in this turn.
 * The caller re-applies `moves` through the validating engine, so a
 * stale snapshot can never write an illegal move.
 */
function computeCpuTurn(gameType, state, difficulty, opts = {}) {
  const rng = opts.rng || mulberry32(opts.seed == null ? (Math.random() * 0xffffffff) : opts.seed);
  const turnOpts = { rng, budgetMs: opts.budgetMs };
  if (gameType === 'chess') {
    const engine = chess.ChessEngine.deserialize(state);
    if (engine.isGameOver()) return null;
    const side = chessSide(engine);
    const move = chooseChessMove(engine, difficulty, turnOpts);
    if (!move) return null;
    const capture = engine.isCapture(move);
    engine.applyMove(move);
    return {
      side,
      moves: [move],
      notations: [chess.moveToString(move)],
      capture,
      check: engine.inCheck(),
      from: chess.squareName(move.fromRow, move.fromCol),
      to: chess.squareName(move.toRow, move.toCol),
    };
  }
  const engine = checkers.CheckersEngine.deserialize(state);
  if (engine.isGameOver()) return null;
  const side = engine.sideToMove();
  const moves = [];
  const notations = [];
  let capture = false;
  let from = null;
  let to = null;
  while (moves.length < 32 && !engine.isGameOver() && engine.sideToMove() === side) {
    const step = chooseCheckersMove(engine, difficulty, turnOpts);
    if (!step) break;
    if (!from) from = checkers.squareName(step.fromRow, step.fromCol);
    capture = capture || step.capRow >= 0;
    engine.applyStep(step);
    moves.push(step);
    notations.push(checkers.CheckersEngine.notationFor(step));
    to = checkers.squareName(step.toRow, step.toCol);
  }
  if (moves.length === 0) return null;
  return { side, moves, notations, capture, check: false, from, to };
}

module.exports = {
  DIFFICULTIES,
  defaultBudgetMs,
  maxDepth,
  mulberry32,
  chooseChessMove,
  chooseCheckersMove,
  evaluateChess,
  evaluateCheckers,
  computeCpuTurn,
};
