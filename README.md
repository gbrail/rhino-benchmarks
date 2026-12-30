# Rhino Benchmarks

This repository contains a set of benchmarks for Rhino. The benchmarks themselves
come from the [WebKit](https://github.com/WebKit/JetStream) benchmark suite, with a wrapper to run them and account for the variability of everything on the JVM.

## Building and running

Bazel is the build system (Bazelisk is the recommended launcher). Build, then run
the binary directly — not via `bazel run`, which keeps Bazel from touching the
runfiles tree while the measuring JVM is live:

    bazel build //:benchmarks //:compare
    bazel-bin/benchmarks                  # run the full suite
    bazel-bin/benchmarks -l               # list benchmark names
    bazel-bin/benchmarks -1 octane-box2d  # run a single benchmark

(`./run.sh` is a thin wrapper that builds then runs with the same flags.)

Write results to JSON (schema v2):

    bazel-bin/benchmarks -j results.json --name myrun

Measurement **profiles** preset warmup / window / min-iters / rounds; explicit
flags always override the profile:

    bazel-bin/benchmarks --profile quick     # default: -w 15 -t 5 --min-iters 10 --rounds 1
    bazel-bin/benchmarks --profile steady    # slow / compile-bound: -w 60 -t 60 --min-iters 30
    bazel-bin/benchmarks --profile protocol  # merge-gate: --rounds 3 -w 30 -t 20 --min-iters 20

Run `bazel-bin/benchmarks --help` for every option (`--rounds`, `--min-iters`,
`--max-window-mult`, `--revision`, `--canary-only`, `--expand-targets`,
`--target-window`, …) and `bazel-bin/compare --help` for the compare tool.

WSL is a large suite (~285 tests in one iteration). `--expand-targets` measures
each test individually — one shared warmup, then a `--target-window` per test —
and the results roll up hierarchically so the suite stays readable:

    bazel-bin/benchmarks -1 WSL --expand-targets --target-window 0.5 -j wsl.json

## Comparing results

    bazel-bin/compare baseline.json candidate.json
    # or: ./compare.sh baseline.json candidate.json

The first file is the baseline; the rest are candidate visits. Compare pairs
results by benchmark name and round, reports per-round paired deltas with a
sign-agreement test, the median-of-medians delta per benchmark, and a suite-level
geomean. Expanded groups (e.g. `WSL/<test>`) roll up: the suite geomean counts
each group once, the table shows one group row by default, and `--show-subtests`
prints the per-test rows. It flags `REGRESSION` / `IMPROVEMENT` / `NOISY` /
`UNSTEADY` / `REJECTED` / `MISMATCH`, and exits nonzero if any benchmark
regresses by `--fail-pct` (default 4) or more, so it can gate a merge.
`--json out.json` writes the full analysis; stdout is a compact table. See
**AGENTS.md** for the recommended measurement methodology.

## Output format (schema v2)

Each JSON document is self-describing:

* `schemaVersion` — `2`.
* `meta` — timestamp, the JVM command line (including `-XX` flags), OS/CPU model
  and load averages, the Rhino jar fingerprint (`jarPath`, size, mtime, version,
  and your `--revision`), and a machine-health `canary` drift ratio.
* `results[]` — per-benchmark aggregates (`average`, `median`, `p90`, `p95`,
  `max`, `score`), the `round` index, the raw per-iteration `timesNs`, and a
  `quality` block (warmup stats, final CV, trend ratio, acceptance, GC).

Older v1 result files (no `schemaVersion`/`meta`) still read; compare handles
both. AGENTS.md documents the full schema.

## Benchmarking different Rhino states

The checked-in `MODULE.bazel` pulls Rhino from GitHub (a pinned mozilla/rhino
commit). To run against another checkout, branch, or commit without editing it:

    bazel build --override_module=rhino=/path/to/rhino-checkout //:benchmarks //:compare

Git worktrees of specific commits work well. Every run records `meta.rhino` and
your `--revision`, so you can confirm which Rhino produced a result from the
output instead of disassembling the runfiles jar.

## Legacy (gradle)

`run-other.sh`, `build.gradle`, and `settings.gradle` are a legacy gradle path
for running against an arbitrary Rhino JAR. Bazel is the primary build system;
the gradle files remain functional but are deprecated.

## Updating Benchmarks

Benchmarks are kept in their original form in the top-level directories
(SunSpider, Octane, etc.). Bazel runs Babel over them automatically at build
time (see the rules in the "bazel" directory). To add new benchmarks from
JetStream, copy their sources into the appropriate directory and load them in
StandardBenchmarks.java.

## Benchmark Selection

Benchmarks are processed using Babel to cover things Rhino doesn't do, mainly
certain forms of const, rest parameters, and classes.

The benchmarks selected give fairly reproducable results and work with Rhino
1.9.0. Over time other benchmarks may be added.

## Benchmark Requirements

Consistent with the JetStream benchmark, all the benchmarks must have the
following:

* A constructor named Benchmark
* The constructor must have a function on the prototype called runIteration
* runIteration may simply run the benchmark and return
* Alternately, runIteration may return a Promise. In this case, the framework will wait for it to be resolved before considering the benchmark complete.