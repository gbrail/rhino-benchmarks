// Exposes the WSL suite's individual tests as measurement targets so the
// rhino-benchmarks harness can run them one at a time with --expand-targets
// instead of as a single monolithic "run all 285 tests" iteration.
//
// This file is loaded into the WSL scope *after* Test.js, so `Benchmark` and
// the `tests` map it defines are already in scope (top-level `let`/`class`
// declarations in a previously-evaluated script are visible here).
//
// It is deliberately written in plain ES5: unlike the JetStream sources, this
// file is NOT Babel-preprocessed (it lives outside JetStream/), so it must
// parse under Rhino's VERSION_ECMASCRIPT directly. No class/let/arrow/template
// syntax here.
//
// Contract (see BenchmarkRunner.discoverTargets): `Benchmark.prototype.targets`
// returns an array of `{ name, run }` objects. The harness warms the whole
// workload up once, then measures each `run` in its own timed window.

Benchmark.prototype.targets = function () {
  var names = [];
  for (var name in tests) {
    names.push(name);
  }
  names.sort();
  var result = [];
  for (var i = 0; i < names.length; i++) {
    var n = names[i];
    result.push({ name: n, run: tests[n] });
  }
  return result;
};