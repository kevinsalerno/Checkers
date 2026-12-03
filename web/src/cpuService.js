'use strict';

/**
 * Runs CPU turns in a fresh worker thread per move (spawn cost is
 * tens of ms against a several-hundred-ms search, and a crashed or
 * stuck worker can simply be terminated). One in-flight turn per
 * game: a concurrent request for the same game gets 409 instead of
 * racing the first search to the database.
 */

const path = require('node:path');
const { Worker } = require('node:worker_threads');

const WORKER_FILE = path.join(__dirname, 'aiWorker.js');
const TURN_TIMEOUT_MS = 15000;
const inFlight = new Map(); // gameId -> Promise

function runCpuTurn(gameId, payload) {
  if (inFlight.has(gameId)) {
    const err = new Error('CPU is already thinking about this game');
    err.status = 409;
    throw err;
  }
  const promise = new Promise((resolve, reject) => {
    const worker = new Worker(WORKER_FILE, { workerData: payload });
    let settled = false;
    const finish = (fn, value) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      worker.terminate();
      fn(value);
    };
    const timer = setTimeout(() => {
      const err = new Error('CPU turn timed out');
      err.status = 500;
      finish(reject, err);
    }, TURN_TIMEOUT_MS);
    if (typeof timer.unref === 'function') timer.unref();
    worker.once('message', (msg) => {
      if (msg && msg.ok) finish(resolve, msg.result);
      else {
        const err = new Error(`CPU worker failed: ${(msg && msg.error) || 'unknown'}`);
        err.status = 500;
        finish(reject, err);
      }
    });
    worker.once('error', (err) => finish(reject, err));
    worker.once('exit', (code) => {
      if (code !== 0) {
        const err = new Error(`CPU worker exited with code ${code}`);
        err.status = 500;
        finish(reject, err);
      }
    });
  });
  inFlight.set(gameId, promise);
  const clear = () => {
    if (inFlight.get(gameId) === promise) inFlight.delete(gameId);
  };
  promise.then(clear, clear);
  return promise;
}

module.exports = { runCpuTurn, inFlight };
