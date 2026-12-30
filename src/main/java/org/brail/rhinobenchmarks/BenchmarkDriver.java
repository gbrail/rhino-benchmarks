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
   * window is, the minimum-iteration gate, the extended-window multiplier, how many independent
   * rounds (fresh warmup + window each) to run per benchmark, whether to expand multi-target
   * benchmarks into per-target results, and the per-target window length used when expanding.
   */
  public record MeasurementConfig(
      Duration warmupMin,
      Duration warmupMax,
      Duration windowDuration,
      int minIters,
      int maxWindowMult,
      int rounds,
      boolean expandTargets,
      Duration targetWindow) {}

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
    for (var nm : runner.run(cfg)) {
      boolean isSubtest = nm.targetName() != null;
      String resultName = isSubtest ? name + "/" + nm.targetName() : name;
      var m = nm.measurement();
      var result = makeResult(resultName, nm.round(), m.times(), m.quality());
      // Sub-test detail blocks would flood stdout (hundreds per expanded group); the collapsed
      // group summary in summarizeResults plus the JSON carry that detail instead.
      if (!isSubtest) {
        result.print();
      }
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
   * Print a compact summary. Normal benchmarks get one line per round plus a median-of-medians line
   * when they ran multiple rounds. A benchmark expanded into sub-tests (names containing {@code /},
   * e.g. {@code WSL/...}) collapses to a single group line instead of flooding stdout with hundreds
   * of entries; the per-sub-test detail lives in the JSON.
   */
  public void summarizeResults(PrintStream out) {
    var byGroup = new TreeMap<String, List<Result>>();
    for (var r : allResults) {
      byGroup.computeIfAbsent(groupOf(r.name()), k -> new ArrayList<>()).add(r);
    }
    for (var e : byGroup.entrySet()) {
      var results = e.getValue();
      if (isExpanded(results)) {
        out.println(groupSummaryLine(e.getKey(), results));
      } else {
        printBenchmarkSummary(out, e.getKey(), results);
      }
    }
  }

  /** The top-level group of a result name: the part before {@code /}, or the name itself. */
  private static String groupOf(String name) {
    int ix = name.indexOf('/');
    return ix < 0 ? name : name.substring(0, ix);
  }

  /** The sub-test part of a name (after the last {@code /}), or the name itself. */
  private static String subName(String name) {
    int ix = name.lastIndexOf('/');
    return ix < 0 ? name : name.substring(ix + 1);
  }

  private static boolean isExpanded(List<Result> results) {
    for (var r : results) {
      if (r.name().indexOf('/') >= 0) {
        return true;
      }
    }
    return false;
  }

  /** One digestible line summarizing an expanded group of sub-tests. */
  private static String groupSummaryLine(String group, List<Result> results) {
    int rejected = 0;
    var scores = new ArrayList<Double>();
    Result slowest = null;
    for (var r : results) {
      if (r.quality() != null && !r.quality().accepted()) {
        rejected++;
      }
      if (r.averageScore() > 0) {
        scores.add(r.averageScore());
      }
      if (slowest == null || r.average() > slowest.average()) {
        slowest = r;
      }
    }
    double geomeanScore = scores.isEmpty() ? 0 : Stats.geomean(scores);
    var sb = new StringBuilder();
    sb.append(String.format("%s: %d tests, %d rejected, geomean score %.2f", group, results.size(), rejected, geomeanScore));
    if (slowest != null) {
      sb.append(String.format(", slowest: %s (%s)", subName(slowest.name()), Utils.formatNanos(slowest.average())));
    }
    return sb.toString();
  }

  private static void printBenchmarkSummary(PrintStream out, String group, List<Result> results) {
    var rounds = new ArrayList<>(results);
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
          group, Utils.formatNanos((long) mom), score((long) mom));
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