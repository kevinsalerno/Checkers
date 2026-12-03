# Checkers & Chess Hub — full-stack web port

A complete end-to-end web application for the Checkers & Chess suite:
register and sign in, play Checkers (American/English draughts) and Chess
in the browser against a friend live, a built-in CPU opponent, or as a
CPU vs CPU spectator, save in-progress games and resume them later from
any device, and track ELO plus match history.

Rules are enforced server-side by JS ports of the desktop engines
(`src/CheckersEngine.java`, `src/ChessEngine.java`): mandatory captures
and complete multi-jump chains in Checkers (black moves first); full
chess move generation with pins, castling, en passant, promotion,
check/checkmate/stalemate, fifty-move rule, threefold repetition and
insufficient material.

## Layout

- `package.json` — `npm start` runs the server, `npm test` runs the suite.
  Zero dependencies: Node.js standard library only (`node:http` for the
  REST API + static files, hand-rolled RFC 6455 WebSockets, `node:sqlite`
  for persistence, `node:crypto` for scrypt passwords and signed tokens).
- `src/index.js` — entry point; serves **synchronously in the foreground**.
- `src/server.js` — REST API (`/api/...`) and static file serving.
- `src/realtime.js` — live multiplayer hub (`/ws`): join, validated
  moves, state broadcasts to the room.
- `src/db.js` — SQLite schema and queries (`users`, `active_games`,
  `matches`).
- `src/auth.js` — scrypt password hashes, HS256 signed session tokens.
- `src/game.js` — engine hydration, move validation, public state views,
  finishing (history + ELO).
- `src/elo.js` — standard ELO update, K-factor 32.
- `src/ai.js` — from-scratch CPU opponent (JS mirror of `src/GameAi.java`):
  minimax + alpha-beta, capture/promotion-first ordering, iterative
  deepening; Easy depth 2 with seeded jitter, Medium to depth 4 in
  300 ms, Hard to depth 6 (chess) / 10 (checkers) in 600 ms with full
  positional heuristics. `src/aiWorker.js` + `src/cpuService.js` run
  each CPU turn in a worker thread, single-flight per game, so the
  server event loop never blocks on a search.
- `src/rules/checkers.js`, `src/rules/chess.js` — the rules engines.
- `public/` — browser client (`index.html`, `styles.css`, `app.js`):
  auth, dashboard (profile/ELO, past matches, active games, game-type +
  matchup setup: Player 1 vs Player 2 local, Player 1 vs CPU with side
  and difficulty, CPU vs CPU spectator), DOM boards with click-to-move,
  legal-move hints, last-move highlight, "CPU is thinking..." indicator,
  spectator pace (0.5s/1.0s/2.0s) and Pause/Resume, synthesised
  move/capture/check/win/draw sounds, promotion picker, Save & Quit.
- `tests/` — maintained suite, run with `npm test`:
  `rules.test.js` (20 engine tests incl. perft), `api.test.js` (8
  end-to-end tests: auth, CRUD, save/resume, history+ELO, live sockets),
  `ai.test.js` (10 CPU tests; full seeded games make `npm test` take
  about a minute).
- `data/` — SQLite file lives here at runtime (git-ignored).

## Build and run from a blank checkout

Requirements: Node.js 22.5+ (for the built-in `node:sqlite`), no browser
needed for the backend tests.

```sh
cd web
npm start
```

Then open **http://localhost:3000** in your own browser. The server runs
in the foreground; stop it with Ctrl-C. No install step is needed
(`npm install` is a harmless no-op — there is nothing to fetch).

> You will see one `ExperimentalWarning: SQLite is an experimental
> feature` line on startup. It is benign: the database API used here
> (`node:sqlite`) is stable in practice and the full test suite covers
> every query the app makes.

Use `PORT=4000 npm start` or `HUB_DB=/path/to/file.sqlite` to change the
port or database location. `HUB_JWT_SECRET` sets the token signing key
(default is a dev-only value).

## REST API (JSON; `Authorization: Bearer <token>` after login)

- `POST /api/register {username, password}` → 201 `{user, token}`
- `POST /api/login {username, password}` → 200 `{user, token}`
- `GET /api/me` → `{user}` (profile + ELO + W/L/D)
- `POST /api/games {game_type: "checkers"|"chess", mode?, side?,
  difficulty?}` → 201 `{game}` (create; `mode` is `p1_vs_p2` by default,
  `p1_vs_cpu` or `cpu_vs_cpu`, `side` is the human's `white`|`black`,
  `difficulty` is `easy`|`medium`|`hard`. Game views carry `mode`,
  `human_side`, `cpu_difficulty`, `cpu_turn` and `last_move`)
- `GET /api/games` → `{games}` (your active games)
- `GET /api/games/:id` → `{game}` (fetch/resume one record)
- `PUT /api/games/:id {state, moves}` → 200 `{game, saved:true}` (edit:
  Save & Quit for solo practice games only; two-player and CPU games
  persist automatically after every validated move, a CPU position
  cannot be overwritten, and CPU games cannot be joined)
- `POST /api/games/:id/cpu-move` → 200 `{game, finished, cpu_moves,
  last_move}` (one full CPU turn, chain included, searched in a worker
  thread and re-validated on the stored position; 409 for a local game,
  the human's turn, a finished game, a concurrent turn for the same
  game, or a game that changed while thinking)
- `POST /api/games/:id/move {from, to, promotion?}` → 200
  `{game, finished}` (rules-validated move; `finished` set when the game
  ends, at which point the record is archived to match history)
- `GET /api/games/:id/legal?from=e2` → `{from, targets}` (move hints)
- `POST /api/games/:id/join` → join as the opponent (second seat)
- `POST /api/games/:id/resign` → end the game, loss recorded (against
  the CPU the human loses on either turn and ELO is untouched;
  spectator games return 409 — delete them instead)
- `DELETE /api/games/:id` → 204 (delete an abandoned game)
- `GET /api/history?limit=50` → `{matches}` (past matches for the user)

Squares are algebraic (`"e2"`); checkers chains are played one jump at a
time while the engine holds the turn mid-chain.

## Live multiplayer (`/ws?token=<token>`, WebSocket JSON frames)

- `{t:"join", game}` → server replies `{t:"state", game}` to you and
  `{t:"presence", players}` to the room.
- `{t:"move", game, from, to, promotion?}` → the backend validates the
  move against the rules engine (wrong turn or illegal move yields
  `{t:"error", message}` to the sender only) and broadcasts
  `{t:"state", game}` to the room, plus `{t:"finished", ...}` when the
  game ends.
- `{t:"leave", game}` → leave the room.

Moves sent over a dead socket fall back to `POST /api/games/:id/move`,
so play never loses a move to a dropped connection.

## Verification

`npm test` runs 38 tests with the built-in runner — no browser, no
background server (each run boots the app on an ephemeral port against
an in-memory database and shuts it down):

- 20 engine tests: checkers captures/chains/crowning/draws/serialization,
  chess perft 20/400/8902 (startpos) and 97862 (Kiwipete), mate,
  stalemate, castling, en passant, promotion, pins, material, FEN and
  repetition.
- 8 integration tests: the full user journey — register/login, create,
  move, save & resume, history, delete, join, seat-locking, resignation,
  ELO changes, and two live-socket clients playing each other.
- 10 CPU tests: tactics (mate-in-1, check evasion, en passant, promotion,
  mandatory jump, multi-jump in one turn), timing under 2 s plus a 1 ms
  fallback, full CPU vs CPU chess and checkers games terminating with
  every move checked legal, Hard beating a seeded random bot as both
  sides in both games, and the API: setup validation, CPU-first and
  seat locking, persisted resume, spectator checkers played through
  `cpu-move` to archival and history, worker non-blocking (an unrelated
  request answers mid-search) with concurrent-turn 409, and migration
  of a pre-CPU database in place (existing games default to `p1_vs_p2`).

CPU pace/pause/thinking UI is client timer logic over that tested
`cpu-move` path; it was not browser-verified in this headless run.

Visual UI testing is left to the human reviewer: run `npm start`, open
http://localhost:3000, register an account, try Player 1 vs CPU (both
sides) and a CPU vs CPU spectator game (pace + Pause/Resume), and for
two-player play register a second account and join by numeric game ID.
