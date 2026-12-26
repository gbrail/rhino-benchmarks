package org.brail.rhinobenchmarks;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.TreeMap;
import org.mozilla.javascript.RhinoException;

/** This class loads all the benchmarks and runs them. */
public class BenchmarkDriver {
  private final HashMap<String, BenchmarkRunner> benchmarks = new HashMap<>();
  private final ArrayList<Result> allResults = new ArrayList<>();

  /**
   * The full measurement protocol for one invocation: how long to warm up, how long each timed
   * window is, the minimum-iteration gate, the maximum length of an extended window, and how many
   * independent rounds (fresh warmup + window each) to run per benchmark.
   */
  public record MeasurementConfig(
      Duration warmupMin,
      Duration warmupMax,
      Duration windowDuration,
      int minIters,
      Duration maxWindow,
      int rounds) {}

  /**
   * Load a single JavaScript source file. It will be run in its own isolated scope and with its own
   * Context.
   */
  public void loadFile(String name, String fileName) throws IOException, BenchmarkException {
    try {
      var runner = BenchmarkRunner.load(Path.of(fileName));
      benchmarks.put(name, runner);
    } catch (BenchmarkException | RhinoException | IllegalStateException e) {
      System.out.println("WARNING: Skipping " + fileName + ": " + e);
      e.printStackTrace(System.out);
    }
  }

  /**
   * Load a list of source files. The files will all be executed in the order specified in the same
   * scope and with the same context, so they may all refer to each other. Whatever the value of the
   * "Benchmark" property is when all is * complete will be used to start the benchmark.
   */
  public void loadCollection(String start, List<String> fileNames)
      throws IOException, BenchmarkException {
    try {
      var runner = BenchmarkRunner.load(fileNames);
      benchmarks.put(start, runner);
    } catch (BenchmarkException | RhinoException e) {
      System.out.println("WARNING: Skipping directory " + start + ": " + e);
    }
  }

  /** Run each benchmark's "runIteration" method once. */
  public void dryRunAll() throws BenchmarkException, IOException {
    for (var e : benchmarks.entrySet()) {
      System.out.print(e.getKey() + "...");
      e.getValue().dryRun();
      System.out.println("OK");
    }
  }

  public void dryRunOne(String name) throws BenchmarkException, IOException {
    var test = benchmarks.get(name);
    if (test == null) {
      throw new IllegalArgumentException("No benchmark named " + name);
    }
    test.dryRun();
  }

  /** Run every benchmark under the given measurement config. */
  public void runAll(MeasurementConfig cfg) throws BenchmarkException, IOException {
    for (var e : benchmarks.entrySet()) {
      runBenchmark(e.getKey(), e.getValue(), cfg);
    }
  }

  /** Run just one benchmark under the given measurement config. */
  public void runOne(String name, MeasurementConfig cfg) throws BenchmarkException, IOException {
    var test = benchmarks.get(name);
    if (test == null) {
      System.out.println("No benchmark named \"" + name + "\"");
      return;
    }
    runBenchmark(name, test, cfg);
  }

  private void runBenchmark(String name, BenchmarkRunner runner, MeasurementConfig cfg)
      throws BenchmarkException, IOException {
    System.out.println(name + "...");
    for (int round = 0; round < cfg.rounds(); round++) {
      var m =
          runner.run(
              cfg.warmupMin(),
              cfg.warmupMax(),
              cfg.windowDuration(),
              cfg.minIters(),
              cfg.maxWindow());
      var result = makeResult(name, round, m.times(), m.quality());
      result.print();
      allResults.add(result);
    }
  }

  public Collection<String> testNames() {
    return benchmarks.keySet();
  }

  public BenchmarkRunner runner(String testName) {
    return benchmarks.get(testName);
  }

  public List<Result> results() {
    return allResults;
  }

  /**
   * Print a compact summary: one line per benchmark round, plus a median-of-medians line for
   * benchmarks that ran more than one round. Rejected results are flagged inline.
   */
  public void summarizeResults(PrintStream out) {
    var byName = new TreeMap<String, List<Result>>();
    for (var r : allResults) {
      byName.computeIfAbsent(r.name(), k -> new ArrayList<>()).add(r);
    }
    for (var e : byName.entrySet()) {
      var rounds = e.getValue();
      rounds.sort(Comparator.comparingInt(Result::round));
      boolean multi = rounds.size() > 1;
      for (var r : rounds) {
        String suffix =
            (r.quality() != null && !r.quality().accepted())
                ? "  [REJECTED: " + r.quality().rejectReason() + "]"
                : "";
        out.printf(
            "%s%s:\t%s\tscore: %.2f%s\n",
            r.name(),
            multi ? "[r" + r.round() + "]" : "",
            Utils.formatNanos(r.average()),
            score(r.average()),
            suffix);
      }
      if (multi) {
        var medians = rounds.stream().map(Result::median).toList();
        double mom = Stats.medianOfMedians(medians);
        out.printf(
            "%s[median-of-medians]:\t%s\tscore: %.2f\n",
            e.getKey(), Utils.formatNanos((long) mom), score((long) mom));
      }
    }
  }

  private static Result makeResult(String name, int round, List<Long> timings, Quality quality) {
    long[] allTimings = new long[timings.size()];
    long totalTime = 0;
    for (int i = 0; i < timings.size(); i++) {
      allTimings[i] = timings.get(i);
      totalTime += allTimings[i];
    }
    Arrays.sort(allTimings);
    long average = totalTime / allTimings.length;
    return new Result(
        name,
        allTimings.length,
        average,
        score(average),
        Stats.percentile(allTimings, 50),
        Stats.percentile(allTimings, 90),
        Stats.percentile(allTimings, 95),
        allTimings[allTimings.length - 1],
        round,
        timings,
        quality);
  }

  private static double score(long average) {
    return 5000.0 / ((double) average / 1000000.0);
  }

  public record Result(
      String name,
      int iterations,
      long average,
      double averageScore,
      long median,
      long p90,
      long p95,
      long max,
      int round,
      List<Long> timesNs,
      Quality quality)
      implements Comparable<Result> {
    public void print() {
      System.out.println("  Name:       " + name);
      System.out.println("  Round:      " + round);
      System.out.println("  Iterations: " + iterations);
      System.out.println("  Average:    " + Utils.formatNanos(average));
      System.out.println("  Score:      " + String.format("%.2f", averageScore));
      System.out.println("  Median:     " + Utils.formatNanos(median));
      System.out.println("  P90:        " + Utils.formatNanos(p90));
      System.out.println("  P95:        " + Utils.formatNanos(p95));
      System.out.println("  Max:        " + Utils.formatNanos(max));
      if (quality != null && !quality.accepted()) {
        System.out.println("  Quality:    REJECTED (" + quality.rejectReason() + ")");
      }
    }

    @Override
    public int compareTo(Result r) {
      int c = name.compareTo(r.name);
      if (c != 0) {
        return c;
      }
      return Integer.compare(round, r.round);
    }
  }

  /**
   * Top-level JSON document. {@code schemaVersion} is 2 for runs produced by this harness; v1 files
   * (no schemaVersion, no meta) still deserialize, with the new fields defaulting.
   */
  public record Results(int schemaVersion, String name, Meta meta, List<Result> results) {}
}