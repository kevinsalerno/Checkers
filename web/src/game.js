'use strict';

/**
 * Game orchestration shared by the REST API and the WebSocket layer:
 * hydrate engines from stored rows, apply validated moves, build the
 * public state view, and finalize finished games (match history + ELO).
 */

const checkers = require('./rules/checkers');
const chess = require('./rules/chess');
const db = require('./db');
const elo = require('./elo');

const GAME_TYPES = ['checkers', 'chess'];
const MODES = ['p1_vs_p2', 'p1_vs_cpu', 'cpu_vs_cpu'];
const DIFFICULTIES = ['easy', 'medium', 'hard'];

function badRequest(message) {
  const err = new Error(message);
  err.status = 400;
  return err;
}

/**
 * Validates matchup setup from a create-game body. Defaults preserve
 * the original behaviour: no mode means local player-vs-player, a CPU
 * game defaults to medium and (for p1_vs_cpu) the first-moving side.
 */
function validateSetup(body, gameType) {
  const mode = body.mode === undefined ? 'p1_vs_p2' : body.mode;
  if (!MODES.includes(mode)) {
    throw badRequest(`mode must be one of: ${MODES.join(', ')}`);
  }
  if (body.difficulty !== undefined && !DIFFICULTIES.includes(body.difficulty)) {
    throw badRequest(`difficulty must be one of: ${DIFFICULTIES.join(', ')}`);
  }
  if (body.side !== undefined && !['white', 'black'].includes(body.side)) {
    throw badRequest("side must be 'white' or 'black'");
  }
  const isCpu = mode !== 'p1_vs_p2';
  return {
    mode,
    human_side: mode === 'p1_vs_cpu' ? (body.side || creatorSeat(gameType)) : null,
    cpu_difficulty: isCpu ? (body.difficulty || 'medium') : null,
  };
}

function cpuLabel(difficulty) {
  return `CPU (${difficulty ? difficulty[0].toUpperCase() + difficulty.slice(1) : 'Medium'})`;
}

/** Is this seat played by the CPU in this row? */
function isCpuSeat(row, seat) {
  if (row.mode === 'cpu_vs_cpu') return true;
  return row.mode === 'p1_vs_cpu' && seat !== row.human_side;
}

function isCpuTurn(row, engine) {
  if (engine.isGameOver() || row.mode === 'p1_vs_p2' || !row.mode) return false;
  if (row.mode === 'cpu_vs_cpu') return true;
  return sideToMoveOf(row.game_type, engine) !== row.human_side;
}

/** Seat of the creator: the side that moves first in each game. */
function creatorSeat(gameType) {
  return gameType === 'chess' ? 'white' : 'black';
}

function engineFor(gameType) {
  return gameType === 'chess' ? chess : checkers;
}

function newEngineState(gameType) {
  const E = engineFor(gameType).CheckersEngine || engineFor(gameType).ChessEngine;
  return new E().serialize();
}

function hydrate(row) {
  const E = engineFor(row.game_type);
  return row.game_type === 'chess'
    ? chess.ChessEngine.deserialize(JSON.parse(row.state))
    : checkers.CheckersEngine.deserialize(JSON.parse(row.state));
}

function moveList(row) {
  try {
    const m = JSON.parse(row.moves || '[]');
    return Array.isArray(m) ? m : [];
  } catch {
    return [];
  }
}

/** Which engine side ('white'/'black' or 'w'/'b') is to move, normalized. */
function sideToMoveOf(gameType, engine) {
  if (gameType === 'chess') return engine.sideToMove() === 'w' ? 'white' : 'black';
  return engine.sideToMove();
}

/** User id holding a seat, or null (CPU seat). Creator holds the creator seat. */
function seatHolder(row, seat) {
  if (row.mode === 'cpu_vs_cpu') return null;
  if (row.mode === 'p1_vs_cpu') return seat === row.human_side ? row.owner_id : null;
  const creator = creatorSeat(row.game_type);
  if (seat === creator) return row.owner_id;
  return row.opponent_id;
}

/** Display name for a seat: username, CPU label, or null (open seat). */
function seatName(row, seat, username) {
  if (isCpuSeat(row, seat)) return cpuLabel(row.cpu_difficulty);
  return username || null;
}

/** Winner label for a finished match row, CPU seats included. */
function winnerName(row, outcome, username) {
  if (outcome === 'DRAW') return null;
  const seat = outcome === 'WHITE_WINS' ? 'white' : 'black';
  if (!isCpuSeat(row, seat)) return username || null;
  return row.mode === 'cpu_vs_cpu'
    ? `${seat === 'white' ? 'White' : 'Black'} ${cpuLabel(row.cpu_difficulty)}`
    : cpuLabel(row.cpu_difficulty);
}

/**
 * Can this user move `seat` now? Solo games (no opponent yet): the owner
 * may move either side (pass-and-play practice). Once an opponent joins,
 * each side is locked to its player.
 */
function canMoveSeat(row, userId, seat) {
  if (row.mode === 'cpu_vs_cpu') return false; // spectators never move
  if (row.mode === 'p1_vs_cpu') {
    return seat === row.human_side && row.owner_id === userId;
  }
  if (row.opponent_id == null) return row.owner_id === userId;
  return seatHolder(row, seat) === userId;
}

/**
 * Apply a {from, to, promotion} move. Returns {engine, notation}.
 * Throws with status 400 on illegal input, 409 on wrong turn / finished.
 */
function applyPlayerMove(row, userId, { from, to, promotion }) {
  const gameType = row.game_type;
  const engine = hydrate(row);
  if (engine.isGameOver()) {
    const err = new Error('Game is already finished');
    err.status = 409;
    throw err;
  }
  const side = sideToMoveOf(gameType, engine);
  if (!canMoveSeat(row, userId, side)) {
    const err = new Error(`Not your move: ${side} is to play`);
    err.status = 409;
    throw err;
  }
  let notation;
  let lastMove;
  try {
    if (gameType === 'chess') {
      const promo = promotion ? String(promotion).toLowerCase() : '';
      const text = `${from}${to}${promo}`;
      const move = engine.parseCoordinate(text);
      const capture = engine.isCapture(move);
      engine.applyMove(move);
      notation = chess.moveToString(move);
      lastMove = { from, to, side, notation, capture, check: engine.inCheck() };
    } else {
      if (promotion) {
        const err = new Error('Checkers moves take no promotion piece');
        err.status = 400;
        throw err;
      }
      const step = engine.parseSingleStep(`${from}-${to}`);
      engine.applyStep(step);
      notation = checkers.CheckersEngine.notationFor(step);
      lastMove = { from, to, side, notation, capture: step.capRow >= 0, check: false };
    }
  } catch (err) {
    if (err.status == null) {
      const wrap = new Error(`Illegal move: ${err.message}`);
      wrap.status = 400;
      throw wrap;
    }
    throw err;
  }
  return { engine, notation, lastMove };
}

/**
 * Client-safe snapshot: full board, turn, outcome and players, but no
 * password hashes or internal repetition tables beyond the state blob.
 */
function publicState(dbHandle, row, engine = null) {
  const eng = engine || hydrate(row);
  const gameType = row.game_type;
  const moves = moveList(row);
  const owner = db.findUserById(dbHandle, row.owner_id);
  const opp = row.opponent_id == null
    ? null : db.findUserById(dbHandle, row.opponent_id);
  const usernameOf = (seat) => {
    const id = seatHolder(row, seat);
    if (id == null) return null;
    if (owner && id === owner.id) return owner.username;
    if (opp && id === opp.id) return opp.username;
    return (db.findUserById(dbHandle, id) || {}).username || null;
  };
  const names = {
    white: seatName(row, 'white', usernameOf('white')),
    black: seatName(row, 'black', usernameOf('black')),
  };
  let lastMove = null;
  try { lastMove = row.last_move ? JSON.parse(row.last_move) : null; } catch { lastMove = null; }
  const view = {
    id: row.id,
    game_type: gameType,
    status: row.status,
    board: eng.board.map((r) => r.slice()),
    // Full engine snapshot (position, turn, clocks, repetition counts,
    // checkers chain). No secrets inside — the client sends this blob
    // back verbatim for Save & Quit, and resumes from it on any device.
    state: eng.serialize(),
    side_to_move: sideToMoveOf(gameType, eng),
    outcome: eng.result(),
    reason: eng.resultReason(),
    moves,
    moves_count: moves.length,
    white: names.white || null,
    black: names.black || null,
    has_opponent: row.opponent_id != null,
    mode: row.mode || 'p1_vs_p2',
    human_side: row.human_side || null,
    cpu_difficulty: row.cpu_difficulty || null,
    cpu_turn: isCpuTurn(row, eng),
    last_move: lastMove,
    created_at: row.created_at,
    updated_at: row.updated_at,
  };
  if (gameType === 'chess') {
    view.fen = eng.toFen();
    view.in_check = eng.inCheck();
    view.halfmove = eng.halfmoveClock();
  } else {
    view.chain = eng.chainPos();
  }
  return view;
}

/**
 * Re-applies worker-computed CPU moves through the validating engine
 * on the stored position, recomputing notation/capture/check here so
 * nothing the worker claims is trusted. Throws on any illegal move.
 */
function applyCpuMoves(row, moves) {
  const engine = hydrate(row);
  const side = sideToMoveOf(row.game_type, engine);
  const notations = [];
  let capture = false;
  let check = false;
  let from = null;
  let to = null;
  for (const move of moves) {
    if (row.game_type === 'chess') {
      capture = engine.isCapture(move);
      const legal = engine.applyMove(move);
      notations.push(chess.moveToString(legal));
      check = engine.inCheck();
      from = chess.squareName(legal.fromRow, legal.fromCol);
      to = chess.squareName(legal.toRow, legal.toCol);
    } else {
      const step = engine.applyStep(move);
      capture = capture || step.capRow >= 0;
      notations.push(checkers.CheckersEngine.notationFor(step));
      if (!from) from = checkers.squareName(step.fromRow, step.fromCol);
      to = checkers.squareName(step.toRow, step.toCol);
    }
  }
  return {
    engine,
    notations,
    lastMove: { from, to, side, notation: notations.join(' '), capture, check },
  };
}

/** Legal target squares from one square, as ["e2","e4"] pairs + full moves. */
function legalTargets(row, fromSquare) {
  const gameType = row.game_type;
  const engine = hydrate(row);
  if (isCpuTurn(row, engine)) return []; // no human move exists to hint
  const parse = gameType === 'chess' ? chess.parseSquare : checkers.parseSquare;
  const name = gameType === 'chess' ? chess.squareName : checkers.squareName;
  const [fr, fc] = parse(fromSquare);
  return engine.legalMovesFor(fr, fc).map((m) => ({
    from: name(m.fromRow, m.fromCol),
    to: name(m.toRow, m.toCol),
    promotion: m.promotion || undefined,
  }));
}

/**
 * Persist an engine + appended notation, then finalize when terminal:
 * write match history, update ELOs (two distinct humans only) and
 * remove the finished game from the active table.
 * Returns {row|null, finished} — row is null once archived.
 */
function persistAndMaybeFinish(dbHandle, row, engine, notation, lastMove) {
  const moves = moveList(row);
  if (Array.isArray(notation)) moves.push(...notation);
  else if (notation) moves.push(notation);
  db.saveGameState(dbHandle, row.id, JSON.stringify(engine.serialize()),
    JSON.stringify(moves),
    lastMove === undefined ? undefined : JSON.stringify(lastMove));
  const fresh = db.getGame(dbHandle, row.id);
  if (!engine.isGameOver()) return { row: fresh, finished: null };

  const gameType = row.game_type;
  const outcome = engine.result();
  const whiteId = seatHolder(row, 'white'); // null for a CPU seat
  const blackId = seatHolder(row, 'black');
  let winnerId = null;
  if (outcome === 'WHITE_WINS') winnerId = whiteId;
  else if (outcome === 'BLACK_WINS') winnerId = blackId;

  // ELO only between two distinct humans: CPU games never touch it.
  const distinct = whiteId != null && blackId != null && whiteId !== blackId;
  if (distinct) {
    const w = db.findUserById(dbHandle, whiteId);
    const b = db.findUserById(dbHandle, blackId);
    const scoreW = winnerId == null ? 0.5 : winnerId === whiteId ? 1 : 0;
    const [newW, newB] = elo.updateRatings(w.elo, b.elo, scoreW);
    db.applyElo(dbHandle, whiteId, newW, scoreW === 1 ? 'win' : scoreW === 0 ? 'loss' : 'draw');
    db.applyElo(dbHandle, blackId, newB, scoreW === 0 ? 'win' : scoreW === 1 ? 'loss' : 'draw');
  }
  const matchId = db.recordMatch(dbHandle, {
    game_type: gameType,
    white_id: whiteId,
    black_id: blackId,
    winner_id: winnerId,
    result: outcome,
    reason: engine.resultReason(),
    moves_count: moves.length,
    moves: JSON.stringify(moves),
    owner_id: row.owner_id,
    mode: row.mode || 'p1_vs_p2',
    human_side: row.human_side || null,
    cpu_difficulty: row.cpu_difficulty || null,
  });
  db.deleteGame(dbHandle, row.id);
  return {
    row: null,
    finished: {
      match_id: matchId,
      outcome,
      reason: engine.resultReason(),
      winner: winnerName(row, outcome,
        winnerId == null ? null
          : (db.findUserById(dbHandle, winnerId) || {}).username || null),
      elo_updated: distinct,
    },
  };
}

module.exports = {
  GAME_TYPES,
  MODES,
  DIFFICULTIES,
  validateSetup,
  cpuLabel,
  isCpuSeat,
  isCpuTurn,
  seatName,
  winnerName,
  creatorSeat,
  newEngineState,
  hydrate,
  moveList,
  sideToMoveOf,
  seatHolder,
  canMoveSeat,
  applyPlayerMove,
  applyCpuMoves,
  publicState,
  legalTargets,
  persistAndMaybeFinish,
};
