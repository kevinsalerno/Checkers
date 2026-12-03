'use strict';

/**
 * Worker-thread entry for one CPU turn. The search runs here, never
 * on the HTTP server's event loop, so other requests stay responsive
 * while the CPU thinks. Receives {gameType, state, difficulty, seed}
 * and posts back {ok, result} or {ok:false, error}; persisting and
 * legality re-validation stay on the main thread.
 */

const { parentPort, workerData } = require('node:worker_threads');
const ai = require('./ai');

try {
  const result = ai.computeCpuTurn(workerData.gameType, workerData.state,
    workerData.difficulty, { seed: workerData.seed });
  parentPort.postMessage({ ok: true, result });
} catch (err) {
  parentPort.postMessage({ ok: false, error: err && err.message ? err.message : String(err) });
}
