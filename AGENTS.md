# Rhino Benchmarks

This project runs standard JavaScript benchmarks (from the WebKit JetStream
suite) under Rhino. It is the primary tool for measuring the performance
effects of changes to Rhino.

# Useful commands

Bazel is the build system; Bazelisk is the recommended launcher.

1. Build: `bazel build //:benchmarks` (add `//:compare` for the compare tool)
2. Run: `bazel-bin/benchmarks`
3. Test: `bazel test ...`

Build first, then run `bazel-bin/benchmarks` directly rather than using
`bazel run`: running the built binary outside Bazel control keeps Bazel from
touching the runfiles tree while the benchmark JVM is running and reduces
variability between runs. See "Pitfalls" below.

Useful `bazel-bin/benchmarks` options (see `--help`):

* `-j <file>`: write results as JSON (schema v2; always do this when comparing)
* `--name <run>`: label stored in the JSON
* `-1 <test>`: run a single benchmark by name (fast)
* `-l`: list all benchmark names
* `-t <secs>`: timed-window length (default comes from `--profile`)
* `-w <secs>`: maximum warmup time (default from `--profile`, minimum 5)
* `--rounds N`: independent measurement rounds per benchmark (default from profile)
* `--min-iters N`: minimum iterations per accepted window; `0` disables (default from profile)
* `--max-window-mult N`: cap an extended window at N×`-t` (default 4)
* `--expand-targets`: split a benchmark whose script exposes `targets()` into one result per sub-test (see "Expanded targets" below); currently only WSL
* `--target-window <secs>`: per-sub-test window length when expanding (default 1)
* `--profile <name>`: `quick` (default) | `steady` | `protocol` — see below
* `--revision <text>`: stamp a revision label (e.g. the Rhino git commit) into the output
* `--canary-only`: run just the machine-health probe and exit

Profiles are presets of `-w`/`-t`/`--min-iters`/`--rounds`; explicit flags always
override the profile:

* `quick` (default): `-w 15 -t 5 --min-iters 10 --rounds 1` — today's behavior plus the min-iters gate.
* `steady`: `-w 60 -t 60 --min-iters 30` — the reliable channel for slow / compile-bound benchmarks (e.g. box2d).
* `protocol`: `--rounds 3 -w 30 -t 20 --min-iters 20` — the merge-gate discipline for one binary.

To compare two JSON result files: `bazel-bin/compare a.json b.json` (or
`./compare.sh a.json b.json`, or the `//:compare` Bazel target). Each entry
reports `average` nanoseconds per iteration (lower is better) plus `median`,
`p90`, `p95`, `max`, and a `score` (5000 / ms-per-iteration, higher is better).

A full run takes roughly 10-20 minutes depending on the machine.

# Output (JSON schema v2)

`-j out.json` writes a self-describing document. Top level:

* `schemaVersion`: `2`
* `meta`: `timestamp`, `harnessVersion`, `commandLine` (as invoked), `jvm`
  (javaVersion, vmName, maxMemoryBytes, availableProcessors, `cmdline` — the
  full JVM command line including `-XX` flags), `os`, `cpu` (model +
  `loadAvgBefore`/`loadAvgAfter` with `1m`/`5m`/`15m`), `rhino` (version,
  `jarPath`, `jarSizeBytes`, `jarLastModified`, `revision`), and `canary`
  (`startNs`, `endNs`, `driftRatio`).
* `results[]`: `name`, `iterations`, `average`, `averageScore`, `median`,
  `p90`, `p95`, `max`, `round`, `timesNs` (raw per-iteration nanosecond times),
  and `quality` (`warmupSucceeded`, `warmupMillis`, `warmupBatches`,
  `warmupFinalCV`, `warmupBatchDrift`, `windows`, `finalCV`, `accepted`,
  `rejectReason`, `trendRatio`, `gc{collections,millis}`).

Older v1 files (no `schemaVersion`/`meta`, results without `round`/`timesNs`/
`quality`) still deserialize; the new fields default. Compare reads both.

# How the harness measures

Per benchmark, per round: warm up (batches until batch CV ≤ 0.1 and consecutive-
batch average drift ≤ 0.1, up to `--warmup`) then run the timed window (`-t`)
collecting per-iteration nanosecond times. A window is accepted when CV ≤ 0.1
**and** iterations ≥ `--min-iters`; a stable-but-short window is extended (up to
`--max-window-mult` × `-t`) to try to reach the minimum. Up to 5 window retries
per round (`MAX_RERUNS`). The warmup statistics, final CV, `trendRatio`
(mean of second half / mean of first half — catches "still compiling"), and GC
deltas are recorded in `quality`, and the raw times in `timesNs`, so the JSON is
the source of truth (stdout warnings are no longer the only record). Scripts run
in compiled mode (`EvaluationMethod.Compiler` is Rhino's default). `Math.random`
is seeded constant. A Rhino-free `Canary` machine-health probe is measured once
before the first warmup and once after the last window; `driftRatio = end/start`.

# Expanded targets (WSL per-test)

WSL is a large suite: one `runIteration` executes ~285 named compiler tests, so
an iteration takes tens of seconds, a normal window yields ~1 sample, and a
regression in any one test is invisible in the aggregate. A benchmark script can
opt into per-sub-test measurement by exposing a `targets()` method returning an
array of `{name, run}` objects. WSL's hook lives in
`src/main/resources/wsl-targets.js` (loaded into the WSL scope after `Test.js`;
the JetStream submodule itself is not modified).

Run it with `--expand-targets`:

    bazel-bin/benchmarks -1 WSL --expand-targets --target-window 0.5 -j wsl.json

The harness loads WSL once, warms the whole suite up once (a shared warmup, since
the sub-tests exercise common compiler machinery), then measures each sub-test in
its own `--target-window`. Each becomes a result named `WSL/<test>`. Sub-test
times span ~0.1 ms to ~1.4 s, so choose `--target-window`/`--min-iters` so slow
sub-tests can reach the iteration gate; too-short windows leave them flagged
`too-few-iters`. Note this is a few minutes for the full 285-test suite.

Expanded output stays readable through hierarchical roll-up: the stdout summary
collapses an expanded group to one line (`WSL: 285 tests, N rejected, geomean
score X, slowest: ...`); the JSON keeps every `WSL/<test>` leaf; and `compare`
counts each group once in the suite geomean (WSL is one vote, not 285) and shows
one group row by default. `compare --show-subtests` prints the per-test rows, and
`compare --json` always carries full per-leaf and per-group detail.

# Measuring a change (recommended method)

Full-suite numbers are noisy enough that a single A/B full run cannot attribute
effects. Observed run-to-run noise between two identical-state full runs: total
score ±~0.7%, but individual benchmarks can swing 10-50%+.

Use the `protocol` profile to get the merge-gate discipline from one binary per
state (three external commands for an A/B):

1. Baseline: `bazel build --override_module=rhino=<baseline> //:benchmarks //:compare` then
   `bazel-bin/benchmarks --profile protocol --revision <sha> -j base.json`
2. Candidate: repeat with `--override_module=rhino=<candidate>` and `-j cand.json`
3. Compare: `bazel-bin/compare base.json cand.json` (or `./compare.sh base.json cand.json`)

Compare v2 pairs results by benchmark `name` and `round` index, and reports
per-round paired deltas with a sign-agreement test, the median-of-medians delta
per benchmark, and a suite-level **geomean** of those deltas. Flags:
`REGRESSION` (delta ≥ `--fail-pct`, default 4), `IMPROVEMENT` (≤ -4), `NOISY`
(round spread or within-run CV > `--noisy-pct`, default 3), `UNSTEADY`
(`trendRatio` outside [0.9, 1.1]), `REJECTED` (`quality.accepted == false`), and
`MISMATCH` (provenance divergence across files). It exits nonzero iff any
benchmark is a `REGRESSION`, so it works as a merge gate ("no ≥4% loss
anywhere"). `--json out.json` emits the full analysis; stdout is a compact table.

Treat an effect as real only when repeated isolated runs are consistent (signs
agree across rounds) and clearly outside the ~±3% isolated-run noise floor.
Borderline effects get more rounds. Judge slow benchmarks (WSL) on repeated
isolated runs, since each window holds a single iteration. Always sanity-check
`meta.rhino`, `meta.canary`, and any `MISMATCH` before trusting deltas.

# Benchmarking different Rhino states

The checked-in `MODULE.bazel` pulls `rhino` from GitHub (a pinned commit on
mozilla/rhino `master`). To benchmark another checkout, branch, or commit
without editing `MODULE.bazel`, pass an override on the command line:

    bazel build --override_module=rhino=/path/to/rhino-checkout //:benchmarks //:compare

Git worktrees of specific commits work well for this. Every run now records
`meta.rhino` (version, `jarPath`, size, mtime) and the `--revision` you pass, so
you can confirm which Rhino you actually ran **from the output** instead of
disassembling the runfiles jar. (To benchmark two states back-to-back without
the runfiles swap hazard, build each into its own `--output_base` or copy the
built `benchmarks` + `benchmarks.runfiles` tree aside, e.g. `dist/A`, and run
those directly.)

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
* **Machine-state changes.** `meta.canary.driftRatio`, `meta.cpu.loadAvg*`, and
  compare's `MISMATCH` check now surface these. If the canary drifts or load
  diverges between the runs you are comparing, the deltas may reflect the
  machine, not the code.
* **Tiny samples are flagged, not hidden.** A window with too few iterations
  (e.g. a compile-bound slow mode) is kept but marked `quality.accepted=false,
  rejectReason="too-few-iters"` and flagged `REJECTED` by compare. Don't treat
  rejected data as a clean measurement.

# Building

Benchmark sources live in the `JetStream` submodule in their original form.
Bazel rules preprocess them with Babel (config in `bazel/`) to cover syntax
Rhino doesn't handle, e.g. certain `const` forms, rest parameters, and
classes. Compressed payloads (`.js.z`) are copied through untransformed. To
add a benchmark, copy its source into the appropriate `JetStream` directory
and register it in `StandardBenchmarks.java`. Every benchmark script must
define a `Benchmark` constructor whose prototype exposes `runIteration`
(returning either directly or a Promise).