# Rhino Benchmarks

This project runs standard JavaScript benchmarks (from the WebKit JetStream
suite) under Rhino. It is the primary tool for measuring the performance
effects of changes to Rhino.

# Useful commands

Bazel is the build system; Bazelisk is the recommended launcher.

1. Build: `bazel build //:benchmarks`
2. Run: `bazel-bin/benchmarks`
3. Test: `bazel test ...`

Build first, then run `bazel-bin/benchmarks` directly rather than using
`bazel run`: running the built binary outside Bazel control keeps Bazel from
touching the runfiles tree while the benchmark JVM is running and reduces
variability between runs. See "Pitfalls" below.

Useful `bazel-bin/benchmarks` options (see `--help`):

* `-j <file>`: write results as JSON (always do this when comparing runs)
* `--name <run>`: label stored in the JSON
* `-1 <test>`: run a single benchmark by name (fast, ~15-60 s)
* `-l`: list all benchmark names
* `-t <secs>`: timed-window length (default 5)
* `-w <secs>`: maximum warmup time (default 15, minimum 5)

To compare two JSON result files: `./compare.sh a.json b.json` (or the
`//:compare` Bazel target). Each entry reports `average` nanoseconds per
iteration (lower is better) plus `median`, `p90`, `p95`, `max`, and a
`score` (5000 / ms-per-iteration, higher is better). Compute deltas on
`average`.

A full run takes roughly 10-20 minutes depending on the machine.

# How the harness measures

Per benchmark: warm up (5-15 s) until consecutive batches stabilize, then run
for the timed window (default 5 s) collecting per-iteration times; if the
variance exceeds 0.1 the whole window is retried (up to 5 times). Scripts run
in compiled mode (`EvaluationMethod.Compiler` is Rhino's default). `Math.random`
is seeded constant. Slow benchmarks (WSL is ~35-45 s per iteration) yield only
one sample per window.

# Measuring a change (recommended method)

Full-suite numbers are noisy enough that a single A/B full run cannot
attribute effects. Observed run-to-run noise between two identical-state full
runs: total score ±~0.7%, but individual benchmarks can swing 10-50%+.

1. Run the full suite for the baseline state and the modified state, saving
   JSON (`-j`). Screen consecutive deltas at roughly ±5%.
2. Re-run every candidate benchmark **in isolation** (`-1 <test>`) for both
   states, alternating parent/child, 2-4 rounds per candidate.
3. Treat an effect as real only when the repeated isolated runs are
   consistent (nearly all cross-sample differences agree in sign) and clearly
   outside the ~±3% isolated-run noise floor. Borderline effects get more
   rounds. Judge slow benchmarks (WSL) on repeated isolated runs, since each
   window holds a single iteration.

# Benchmarking different Rhino states

MODULE.bazel points the `rhino` module at `../rhino` via
`local_path_override`. To benchmark another checkout, branch, or commit
without editing MODULE.bazel, pass an override on the command line:

    bazel build --override_module=rhino=/path/to/rhino-checkout //:benchmarks

Git worktrees of specific commits work well for this. After building, sanity
check which Rhino you will actually run: the binary loads
`bazel-bin/benchmarks.runfiles/_main/../rhino+/rhino/librhino.jar`; disassemble
a marker class from it (e.g. `javap -p` on a class your change touched) to
confirm the state before starting a long run.

# Pitfalls

* **Never build while a benchmark is running.** Each `bazel build` swaps the
  runfiles tree, including `librhino.jar`; a swap mid-run can mix classes from
  two Rhino states inside one JVM and silently corrupt the measurement. Build
  all the states you need first, then run benchmarks back-to-back. (If you
  must interleave, verify the live process's jar via `/proc/<pid>/fd`.)
* **Sandboxed turbine failures (Bazel 9.x).** Building `@rhino//rhino` can
  intermittently fail with `NoSuchFileException` on `module-info.java` in the
  turbine (header-jar) step even though the file exists. Workaround: add
  `--spawn_strategy=local` to the build.
* **Keep the machine quiet.** Results are sensitive to CPU load and frequency;
  avoid other heavy work on the box during runs.
* **Don't trust single full-suite deltas** — see the measurement method above.

# Building

Benchmark sources live in the `JetStream` submodule in their original form.
Bazel rules preprocess them with Babel (config in `bazel/`) to cover syntax
Rhino doesn't handle, e.g. certain `const` forms, rest parameters, and
classes. Compressed payloads (`.js.z`) are copied through untransformed. To
add a benchmark, copy its source into the appropriate `JetStream` directory
and register it in `StandardBenchmarks.java`. Every benchmark script must
define a `Benchmark` constructor whose prototype exposes `runIteration`
(returning either directly or a Promise).
