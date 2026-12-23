// The entry point, after shim.js and core.min.js. Runs in a Web Worker on devices (no DOM, no network,
// no access to the app) and in Node in the tests.
function ltvSolve(requests, player, preprocessed) {
  const out = preprocessed
    ? jsc.default({ type: 'preprocessed', preprocessed_player: preprocessed, requests })
    : jsc.default({ type: 'player', player, requests, output_preprocessed: true });
  return JSON.stringify(out);
}
