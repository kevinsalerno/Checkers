'use strict';

/**
 * Headless CPU tests (no browser): AI legality/tactics/timing, full
 * CPU vs CPU games to termination, Hard vs a random-move bot, the
 * persisted matchup API (worker-thread CPU turns, seats, save/resume,
 * history/ELO, guards, concurrency) and the DB migration.
 * Full-game samples are seeded; Hard search is time-bounded, so exact
 * moves may vary by machine, but the asserted margins are wide.
 */

const { test, before, after } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const ai = require('../src/ai');
const db = require('../src/db');
const { ChessEngine, moveToString } = require('../src/rules/chess');
const { CheckersEngine } = require('../src/rules/checkers');
const { createApp } = require('../src/server');

function isLegalCheckers(engine, move) {
  return !!move && engine.legalMoves().some((m) => m.fromRow === move.fromRow
    && m.fromCol === move.fromCol && m.toRow === move.toRow && m.toCol === move.toCol);
}

function assertLegalChess(engine, move, name) {
  assert.ok(move && engine.legalMoves().some((m) => m.fromRow === move.fromRow
    && m.fromCol === move.fromCol && m.toRow === move.toRow && m.toCol === move.toCol
    && m.promotion === move.promotion), `${name}: ${move && moveToString(move)}`);
}

test('ai: evaluation sanity and tactics', () => {
  for (const d of ai.DIFFICULTIES) {
    assert.equal(ai.evaluateChess(new ChessEngine(), 'white', d), 0);
    assert.equal(ai.evaluateCheckers(new CheckersEngine(), 'black', d), 0);
  }
  const mate = new ChessEngine();
  mate.loadFen('r1bqkbnr/pppp1ppp/2n5/4p2Q/2B1P3/8/PPPP1PPP/RNB1K1NR w KQkq - 0 1');
  for (const d of ['medium', 'hard']) {
    const m = ai.chooseChessMove(mate, d, { rng: ai.mulberry32(0) });
    assertLegalChess(mate, m, `mate-in-1 ${d}`);
    assert.equal(moveToString(m), 'h5f7', `mate in 1 (${d})`);
  }
  assert.equal(mate.sideToMove(), 'w', 'search leaves input untouched');

  const inCheck = new ChessEngine();
  inCheck.loadFen('4r3/8/8/8/8/8/8/4K2k w - - 0 1');
  const evasion = ai.chooseChessMove(inCheck, 'hard', {});
  assertLegalChess(inCheck, evasion, 'check evasion');
  inCheck.applyMove(evasion);
  assert.equal(inCheck.inCheck('w'), false, 'check actually evaded');

  // Pawn blocked by the bishop: en passant is the pawn-winning move.
  const ep = new ChessEngine();
  ep.loadFen('k7/8/4b3/3pP3/8/8/8/4K3 w - d6 0 1');
  const epMove = ai.chooseChessMove(ep, 'hard', {});
  assertLegalChess(ep, epMove, 'en passant');
  assert.equal(epMove.isEnPassant, true, `hard takes en passant: ${moveToString(epMove)}`);

  const promo = new ChessEngine();
  promo.loadFen('8/P7/8/8/8/8/k6K/8 w - - 0 1');
  const p = ai.chooseChessMove(promo, 'hard', {});
  assertLegalChess(promo, p, 'promotion');
  assert.equal(p.promotion, 5, 'promotes to queen');

  const over = new ChessEngine();
  for (const mv of ['f2f3', 'e7e5', 'g2g4', 'd8h4']) over.applyNotation(mv);
  assert.equal(ai.chooseChessMove(over, 'hard', {}), null, 'no move when over');

  const e = new CheckersEngine();
  e.clearBoard();
  e.setPiece(5, 2, 1); // white man c3
  e.setPiece(6, 5, 1);
  e.setPiece(4, 3, 3); // black man d4: jump is mandatory
  e.setPiece(0, 1, 3);
  e.setSideToMove('white');
  const jump = ai.chooseCheckersMove(e, 'hard', {});
  assert.ok(jump && jump.capRow >= 0, `mandatory jump taken: ${JSON.stringify(jump)}`);

  // One CPU turn completes a whole multi-jump chain.
  const chain = new CheckersEngine();
  chain.clearBoard();
  chain.setPiece(5, 2, 1);
  chain.setPiece(4, 3, 3);
  chain.setPiece(2, 5, 3);
  chain.setPiece(0, 1, 3);
  chain.setSideToMove('white');
  const turn = ai.computeCpuTurn('checkers', chain.serialize(), 'hard', { seed: 1 });
  assert.equal(turn.notations.length, 2, `chain in one turn: ${turn.notations}`);
  assert.equal(turn.from, 'c3');
  assert.equal(turn.to, 'g7');
  assert.equal(turn.capture, true);
});

test('ai: timing under 2s and tiny-budget fallback', () => {
  const kiwipete = new ChessEngine();
  kiwipete.loadFen('r3k2r/p1ppqpb1/bn2pnp1/3PN3/1p2P3/2N2Q1p/PPPBBPPP/R3K2R w KQkq - 0 1');
  for (const d of ai.DIFFICULTIES) {
    const s = Date.now();
    const m = ai.chooseChessMove(kiwipete, d, { rng: ai.mulberry32(1) });
    assertLegalChess(kiwipete, m, `kiwipete ${d}`);
    assert.ok(Date.now() - s < 2000, `chess ${d} under 2s (was ${Date.now() - s}ms)`);
  }
  assertLegalChess(kiwipete, ai.chooseChessMove(kiwipete, 'hard', { budgetMs: 1 }),
    '1ms budget fallback');
  const ck = new CheckersEngine();
  const rushed = ai.chooseCheckersMove(ck, 'hard', { budgetMs: 1 });
  assert.ok(isLegalCheckers(ck, rushed), 'checkers 1ms fallback legal');
});

test('ai: CPU vs CPU games terminate, every move legal', () => {
  const chess = new ChessEngine();
  const rng = ai.mulberry32(42);
  let ply = 0;
  while (!chess.isGameOver() && ply < 1000) {
    const m = ai.chooseChessMove(chess, 'easy', { rng });
    assertLegalChess(chess, m, `cpu-vs-cpu chess ply ${ply}`);
    chess.applyMove(m);
    ply++;
  }
  assert.ok(chess.isGameOver(), `chess terminates: ${chess.result()} ${chess.resultReason()} ${ply} ply`);

  const checkers = new CheckersEngine();
  const rng2 = ai.mulberry32(42);
  ply = 0;
  while (!checkers.isGameOver() && ply < 2000) {
    const m = ai.chooseCheckersMove(checkers, 'medium', { rng: rng2 });
    assert.ok(isLegalCheckers(checkers, m), `cpu-vs-cpu checkers ply ${ply}`);
    checkers.applyStep(m);
    ply++;
  }
  assert.ok(checkers.isGameOver(),
    `checkers terminates: ${checkers.result()} ${checkers.resultReason()} ${ply} ply`);
});

test('ai: hard beats a random-move bot (both sides, both games)', () => {
  for (const hardSide of ['white', 'black']) {
    const e = new ChessEngine();
    const rnd = ai.mulberry32(hardSide === 'white' ? 42 : 7);
    let ply = 0;
    let maxMs = 0;
    while (!e.isGameOver() && ply < 1000) {
      const side = e.sideToMove() === 'w' ? 'white' : 'black';
      if (side === hardSide) {
        const s = Date.now();
        e.applyMove(ai.chooseChessMove(e, 'hard', {}));
        maxMs = Math.max(maxMs, Date.now() - s);
      } else {
        const legal = e.legalMoves();
        e.applyMove(legal[Math.floor(rnd() * legal.length)]);
      }
      ply++;
    }
    assert.equal(e.result(), hardSide === 'white' ? 'WHITE_WINS' : 'BLACK_WINS',
      `hard chess (${hardSide}) vs random: ${e.result()} ${e.resultReason()} ${ply} ply`);
    assert.ok(maxMs < 2000, `hard chess slowest move under 2s (${maxMs}ms)`);
  }
  for (const [hardSide, seed] of [['black', 100], ['white', 101]]) {
    const e = new CheckersEngine();
    const rnd = ai.mulberry32(seed);
    let ply = 0;
    while (!e.isGameOver() && ply < 2000) {
      if (e.sideToMove() === hardSide) {
        e.applyStep(ai.chooseCheckersMove(e, 'hard', {}));
      } else {
        const legal = e.legalMoves();
        e.applyStep(legal[Math.floor(rnd() * legal.length)]);
      }
      ply++;
    }
    assert.equal(e.result(), hardSide === 'white' ? 'WHITE_WINS' : 'BLACK_WINS',
      `hard checkers (${hardSide}) vs random: ${e.result()} ${ply} ply`);
  }
});

// ---------- persisted matchup API ----------

let base;
let app;
let tokenA;
let tokenB;

before(async () => {
  app = createApp(db.openDb(':memory:'));
  await new Promise((resolve) => app.server.listen(0, '127.0.0.1', resolve));
  base = `http://127.0.0.1:${app.server.address().port}`;
  for (const [name, set] of [['cpu_alice', (t) => { tokenA = t; }],
    ['cpu_bob', (t) => { tokenB = t; }]]) {
    const r = await api('POST', '/api/register', null, { username: name, password: 'secret1' });
    assert.equal(r.status, 201);
    set(r.data.token);
  }
});

after(async () => {
  app.close();
  await new Promise((resolve) => app.server.close(resolve));
});

async function api(method, route, token, body) {
  // Connection: close -- the synchronous AI games above block this
  // process far past the server keep-alive timeout, so a pooled
  // socket would be dead on reuse (fetch failed).
  const headers = { 'Content-Type': 'application/json', Connection: 'close' };
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(`${base}${route}`, {
    method, headers, body: body === undefined ? undefined : JSON.stringify(body),
  });
  let data = null;
  try { data = await res.json(); } catch { /* empty */ }
  return { status: res.status, data };
}

test('api: matchup setup validation and defaults', async () => {
  for (const body of [
    { game_type: 'chess', mode: 'cpu_vs_human' },
    { game_type: 'chess', mode: 'p1_vs_cpu', difficulty: 'grandmaster' },
    { game_type: 'chess', mode: 'p1_vs_cpu', side: 'red' },
  ]) {
    const r = await api('POST', '/api/games', tokenA, body);
    assert.equal(r.status, 400, JSON.stringify(body));
  }
  // No mode: original local player-vs-player.
  let r = await api('POST', '/api/games', tokenA, { game_type: 'chess' });
  assert.equal(r.data.game.mode, 'p1_vs_p2');
  assert.equal(r.data.game.cpu_turn, false);
  const pvp = r.data.game.id;
  r = await api('POST', `/api/games/${pvp}/cpu-move`, tokenA);
  assert.equal(r.status, 409, 'cpu-move on a local game');
  // CPU defaults: medium, first-moving side (checkers = black).
  r = await api('POST', '/api/games', tokenA, { game_type: 'checkers', mode: 'p1_vs_cpu' });
  assert.equal(r.data.game.cpu_difficulty, 'medium');
  assert.equal(r.data.game.human_side, 'black');
  assert.equal(r.data.game.cpu_turn, false, 'human (black) moves first');
  r = await api('POST', `/api/games/${r.data.game.id}/cpu-move`, tokenA);
  assert.equal(r.status, 409, 'cpu-move on the human turn');
});

test('api: player vs CPU persists, resumes, seats locked', async () => {
  // Human Black in chess: the CPU (White) moves first.
  let r = await api('POST', '/api/games', tokenA,
    { game_type: 'chess', mode: 'p1_vs_cpu', side: 'black', difficulty: 'easy' });
  assert.equal(r.status, 201);
  const id = r.data.game.id;
  assert.equal(r.data.game.white, 'CPU (Easy)');
  assert.equal(r.data.game.black, 'cpu_alice');
  assert.equal(r.data.game.cpu_turn, true);

  // The human cannot move the CPU seat, get hints for it, be joined,
  // or overwrite the position with Save & Quit PUT.
  r = await api('POST', `/api/games/${id}/move`, tokenA, { from: 'e2', to: 'e4' });
  assert.equal(r.status, 409);
  r = await api('GET', `/api/games/${id}/legal?from=e2`, tokenA);
  assert.deepEqual(r.data.targets, []);
  r = await api('POST', `/api/games/${id}/join`, tokenB);
  assert.equal(r.status, 409, 'CPU games cannot be joined');
  r = await api('GET', `/api/games/${id}`, tokenB);
  assert.equal(r.status, 403);

  r = await api('POST', `/api/games/${id}/cpu-move`, tokenA);
  assert.equal(r.status, 200, JSON.stringify(r.data));
  assert.equal(r.data.cpu_moves.length, 1);
  assert.equal(r.data.game.side_to_move, 'black');
  assert.equal(r.data.game.cpu_turn, false);
  assert.equal(r.data.game.last_move.side, 'white');
  assert.ok(r.data.game.last_move.from && r.data.game.last_move.to);

  // Human reply (e7e5 is legal after any white opening), CPU answers.
  r = await api('POST', `/api/games/${id}/move`, tokenA, { from: 'e7', to: 'e5' });
  assert.equal(r.status, 200, JSON.stringify(r.data));
  assert.equal(r.data.game.cpu_turn, true);
  r = await api('PUT', `/api/games/${id}`, tokenA,
    { state: r.data.game.state, moves: r.data.game.moves });
  assert.equal(r.status, 409, 'CPU position cannot be overwritten');
  r = await api('POST', `/api/games/${id}/cpu-move`, tokenA);
  assert.equal(r.status, 200);
  assert.equal(r.data.game.moves_count, 3);

  // Save & Quit / resume: a fresh fetch is the same persisted game.
  const resumed = await api('GET', `/api/games/${id}`, tokenA);
  assert.equal(resumed.data.game.mode, 'p1_vs_cpu');
  assert.equal(resumed.data.game.human_side, 'black');
  assert.equal(resumed.data.game.cpu_difficulty, 'easy');
  assert.equal(resumed.data.game.moves_count, 3);
  assert.deepEqual(resumed.data.game.moves, r.data.game.moves);
  assert.deepEqual(resumed.data.game.last_move, r.data.game.last_move);
  const list = await api('GET', '/api/games', tokenA);
  assert.ok(list.data.games.some((g) => g.id === id && g.mode === 'p1_vs_cpu'));

  // Resign against the CPU: history records the CPU, ELO untouched.
  const beforeMe = await api('GET', '/api/me', tokenA);
  r = await api('POST', `/api/games/${id}/resign`, tokenA);
  assert.equal(r.status, 200);
  assert.equal(r.data.finished.winner, 'CPU (Easy)');
  assert.equal(r.data.finished.elo_updated, false);
  const afterMe = await api('GET', '/api/me', tokenA);
  assert.equal(afterMe.data.user.elo, beforeMe.data.user.elo);
  const history = await api('GET', '/api/history', tokenA);
  const match = history.data.matches.find((m) => m.mode === 'p1_vs_cpu');
  assert.ok(match, 'CPU match in history');
  assert.equal(match.white, 'CPU (Easy)');
  assert.equal(match.winner, 'CPU (Easy)');
  assert.equal(match.cpu_difficulty, 'easy');
});

test('api: checkers player vs CPU (CPU first as black)', async () => {
  let r = await api('POST', '/api/games', tokenA,
    { game_type: 'checkers', mode: 'p1_vs_cpu', side: 'white', difficulty: 'easy' });
  const id = r.data.game.id;
  assert.equal(r.data.game.cpu_turn, true, 'black (CPU) moves first');
  r = await api('POST', `/api/games/${id}/cpu-move`, tokenA);
  assert.equal(r.status, 200);
  assert.equal(r.data.game.side_to_move, 'white');
  r = await api('POST', `/api/games/${id}/move`, tokenA, { from: 'a3', to: 'b4' });
  assert.equal(r.status, 200, JSON.stringify(r.data));
  r = await api('POST', `/api/games/${id}/cpu-move`, tokenA);
  assert.equal(r.status, 200);
  assert.ok(r.data.cpu_moves.length >= 1);
  assert.equal(r.data.game.side_to_move, 'white');
});

test('api: spectator game runs to completion and archives', async () => {
  let r = await api('POST', '/api/games', tokenA,
    { game_type: 'checkers', mode: 'cpu_vs_cpu', difficulty: 'easy' });
  const id = r.data.game.id;
  assert.equal(r.data.game.white, 'CPU (Easy)');
  assert.equal(r.data.game.cpu_turn, true);
  r = await api('POST', `/api/games/${id}/move`, tokenA, { from: 'b6', to: 'a5' });
  assert.equal(r.status, 409, 'spectators never move');
  r = await api('POST', `/api/games/${id}/resign`, tokenA);
  assert.equal(r.status, 409, 'spectator games cannot be resigned');

  let finished = null;
  let turns = 0;
  const sides = [];
  while (!finished && turns < 400) {
    const resp = await api('POST', `/api/games/${id}/cpu-move`, tokenA);
    assert.equal(resp.status, 200, `spectator turn ${turns}: ${JSON.stringify(resp.data)}`);
    sides.push(resp.data.last_move.side);
    finished = resp.data.finished;
    turns++;
  }
  assert.ok(finished, `spectator checkers finished in ${turns} turns`);
  assert.ok(['WHITE_WINS', 'BLACK_WINS', 'DRAW'].includes(finished.outcome));
  assert.equal(sides[0], 'black');
  assert.equal(sides[1], 'white', 'spectator turns alternate');
  r = await api('GET', `/api/games/${id}`, tokenA);
  assert.equal(r.status, 404, 'finished spectator game archived');
  const history = await api('GET', '/api/history', tokenA);
  assert.ok(history.data.matches.some((m) => m.mode === 'cpu_vs_cpu'),
    'spectator match in owner history');
});

test('api: CPU search is off the event loop and single-flight', async () => {
  const created = await api('POST', '/api/games', tokenA,
    { game_type: 'chess', mode: 'cpu_vs_cpu', difficulty: 'hard' });
  const id = created.data.game.id;
  let settled = false;
  const first = api('POST', `/api/games/${id}/cpu-move`, tokenA)
    .then((r) => { settled = true; return r; });
  await new Promise((resolve) => setTimeout(resolve, 75));
  // While the Hard search runs in the worker: a second turn for the
  // same game is refused, and unrelated requests still answer.
  const second = await api('POST', `/api/games/${id}/cpu-move`, tokenA);
  assert.equal(second.status, 409, 'concurrent CPU turn refused');
  const me = await api('GET', '/api/me', tokenA);
  assert.equal(me.status, 200, 'server responsive during CPU thinking');
  assert.equal(settled, false, 'hard search still running in worker');
  const done = await first;
  assert.equal(done.status, 200);
  assert.equal(done.data.cpu_moves.length, 1);
});

test('db: pre-CPU database migrates in place', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hub-migrate-'));
  const file = path.join(dir, 'old.sqlite');
  try {
    const { DatabaseSync } = require('node:sqlite');
    const old = new DatabaseSync(file);
    old.exec(`
      CREATE TABLE users (id INTEGER PRIMARY KEY AUTOINCREMENT,
        username TEXT NOT NULL UNIQUE, pass_hash TEXT NOT NULL,
        elo INTEGER NOT NULL DEFAULT 1200, wins INTEGER NOT NULL DEFAULT 0,
        losses INTEGER NOT NULL DEFAULT 0, draws INTEGER NOT NULL DEFAULT 0,
        created_at TEXT NOT NULL DEFAULT (datetime('now')));
      CREATE TABLE active_games (id INTEGER PRIMARY KEY AUTOINCREMENT,
        owner_id INTEGER NOT NULL, opponent_id INTEGER, game_type TEXT NOT NULL,
        state TEXT NOT NULL, moves TEXT NOT NULL DEFAULT '[]',
        status TEXT NOT NULL DEFAULT 'active',
        created_at TEXT NOT NULL DEFAULT (datetime('now')),
        updated_at TEXT NOT NULL DEFAULT (datetime('now')));
      CREATE TABLE matches (id INTEGER PRIMARY KEY AUTOINCREMENT,
        game_type TEXT NOT NULL, white_id INTEGER, black_id INTEGER,
        winner_id INTEGER, result TEXT NOT NULL, reason TEXT NOT NULL DEFAULT '',
        moves_count INTEGER NOT NULL DEFAULT 0, moves TEXT NOT NULL DEFAULT '[]',
        played_at TEXT NOT NULL DEFAULT (datetime('now')));
    `);
    old.prepare("INSERT INTO users (username, pass_hash) VALUES ('old', 'x')").run();
    old.prepare(`INSERT INTO active_games (owner_id, game_type, state)
      VALUES (1, 'chess', '{}')`).run();
    old.close();

    const migrated = db.openDb(file);
    const row = db.getGame(migrated, 1);
    assert.equal(row.mode, 'p1_vs_p2', 'existing game defaults to local play');
    assert.equal(row.cpu_difficulty, null);
    const created = db.createGame(migrated, 1, 'chess', '{}',
      { mode: 'p1_vs_cpu', human_side: 'black', cpu_difficulty: 'hard' });
    assert.equal(created.mode, 'p1_vs_cpu');
    migrated.close();
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
