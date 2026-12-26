package org.brail.rhinobenchmarks;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.FileReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import picocli.CommandLine;

/**
 * Compare two or more benchmark result files (schema v1 or v2).
 *
 * <p>The first positional file is the <b>baseline</b>; any remaining files are <b>candidate</b>
 * visits. Within each file, results are paired with the other side by benchmark {@code name} and by
 * {@code round} index (v1 files, which have no {@code round}, are treated as a single round 0). The
 * headline per-benchmark number is the median-of-medians delta; the suite headline is the geomean
 * of those deltas.
 *
 * <p>Per benchmark the tool flags REGRESSION (delta &ge; {@code --fail-pct}), IMPROVEMENT (delta
 * &le; -{@code --fail-pct}), NOISY (round spread or within-run CV &gt; {@code --noisy-pct}),
 * UNSTEADY (a trendRatio outside [0.9, 1.1]), and REJECTED (a quality.accepted == false). Across
 * files it reports MISMATCH when provenance diverges (different Rhino jar, canary drift, or gross
 * load difference) — note a Rhino jar mismatch is expected when deliberately comparing two builds.
 * Exit code is nonzero iff any benchmark is a REGRESSION, so the tool can serve as a merge gate.
 */
@CommandLine.Command(
    name = "compare",
    mixinStandardHelpOptions = true,
    version = "0.0.1",
    description =
        "Compare benchmark result files. First file is the baseline, the rest are candidate"
            + " visits. Exits nonzero if any benchmark regresses by --fail-pct or more.")
public class Compare implements Callable<Integer> {

  public static final String REGRESSION = "REGRESSION";
  public static final String IMPROVEMENT = "IMPROVEMENT";
  public static final String NOISY = "NOISY";
  public static final String UNSTEADY = "UNSTEADY";
  public static final String REJECTED = "REJECTED";
  public static final String MISMATCH = "MISMATCH";

  static final List<String> ALL_FLAGS =
      List.of(REGRESSION, IMPROVEMENT, NOISY, UNSTEADY, REJECTED, MISMATCH);

  private static final double TREND_LOW = 0.9;
  private static final double TREND_HIGH = 1.1;
  private static final double CANARY_DRIFT_TOL = 0.05;

  @CommandLine.Option(names = "--json", description = "Write the full analysis as JSON here")
  private String jsonOutput;

  @CommandLine.Option(
      names = "--fail-pct",
      description = "Delta (%) at or beyond which a benchmark is flagged REGRESSION (default 4)",
      defaultValue = "4")
  private double failPct;

  @CommandLine.Option(
      names = "--noisy-pct",
      description = "Spread/CV (%) above which a benchmark is flagged NOISY (default 3)",
      defaultValue = "3")
  private double noisyPct;

  @CommandLine.Parameters(
      index = "0..*",
      paramLabel = "<baseline.json> <candidate.json>...",
      description = "Result files: baseline first, then one or more candidate visits")
  private List<String> files;

  /** Per-benchmark comparison record (also the unit of the --json output). */
  public record BenchmarkDelta(
      String name,
      double baselineMedianOfMedians,
      double candidateMedianOfMedians,
      double deltaPct,
      List<Double> roundDeltaPcts,
      boolean roundSignAgreement,
      List<String> flags) {}

  /** Provenance divergence detected across the compared files. */
  public record Mismatch(List<String> reasons, String detail) {}

  /** Suite-level rollup. */
  public record SuiteSummary(
      double geomeanRatio, double geomeanDeltaPct, int benchmarkCount, Map<String, Integer> flagCounts) {}

  /** The full analysis emitted by {@code --json}. */
  public record Analysis(SuiteSummary suite, Mismatch mismatch, List<BenchmarkDelta> benchmarks) {}

  @Override
  public Integer call() throws IOException {
    if (files == null || files.size() < 2) {
      System.out.println(
          "Usage: compare [--json out.json] [--fail-pct N] [--noisy-pct N]"
              + " <baseline.json> <candidate.json> [...]");
      return 2;
    }

    var parsed = new ArrayList<BenchmarkDriver.Results>();
    for (var f : files) {
      parsed.add(readResults(f));
    }

    Analysis analysis = analyze(parsed, failPct, noisyPct);
    printTable(analysis);

    if (jsonOutput != null) {
      var mapper = new ObjectMapper();
      Files.writeString(Path.of(jsonOutput), mapper.writeValueAsString(analysis));
    }

    return analysis.suite().flagCounts().getOrDefault(REGRESSION, 0) > 0 ? 1 : 0;
  }

  /**
   * The comparison core, free of CLI/IO so it can be unit-tested. {@code files[0]} is the baseline;
   * the rest are candidate visits.
   */
  public static Analysis analyze(
      List<BenchmarkDriver.Results> files, double failPct, double noisyPct) {
    var baseline = indexBy(files.getFirst());
    var candidate = new LinkedHashMap<String, List<BenchmarkDriver.Result>>();
    for (int i = 1; i < files.size(); i++) {
      for (var e : indexBy(files.get(i)).entrySet()) {
        candidate.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).addAll(e.getValue());
      }
    }

    var deltas = new ArrayList<BenchmarkDelta>();
    var ratios = new ArrayList<Double>();
    var flagCounts = new LinkedHashMap<String, Integer>();
    for (var flag : ALL_FLAGS) {
      flagCounts.put(flag, 0);
    }

    for (var e : baseline.entrySet()) {
      var cand = candidate.get(e.getKey());
      if (cand == null || cand.isEmpty()) {
        continue; // Benchmark not present on the candidate side; nothing to compare.
      }
      BenchmarkDelta d = analyzeDelta(e.getKey(), e.getValue(), cand, failPct, noisyPct);
      deltas.add(d);
      if (d.baselineMedianOfMedians() > 0 && d.candidateMedianOfMedians() > 0) {
        ratios.add(d.candidateMedianOfMedians() / d.baselineMedianOfMedians());
      }
      for (var flag : d.flags()) {
        flagCounts.merge(flag, 1, Integer::sum);
      }
    }

    Mismatch mismatch = detectMismatch(files);
    if (mismatch != null) {
      flagCounts.merge(MISMATCH, 1, Integer::sum);
    }

    double geomeanRatio = ratios.isEmpty() ? 1.0 : Stats.geomean(ratios);
    double geomeanDeltaPct = (geomeanRatio - 1.0) * 100.0;
    var suite = new SuiteSummary(geomeanRatio, geomeanDeltaPct, deltas.size(), flagCounts);
    return new Analysis(suite, mismatch, deltas);
  }

  static BenchmarkDelta analyzeDelta(
      String name,
      List<BenchmarkDriver.Result> baselineEntries,
      List<BenchmarkDriver.Result> candidateEntries,
      double failPct,
      double noisyPct) {
    var baselineMedians = baselineEntries.stream().map(BenchmarkDriver.Result::median).toList();
    var candidateMedians = candidateEntries.stream().map(BenchmarkDriver.Result::median).toList();
    double baseMoM = Stats.medianOfMedians(baselineMedians);
    double candMoM = Stats.medianOfMedians(candidateMedians);
    double deltaPct = baseMoM > 0 ? (candMoM - baseMoM) / baseMoM * 100.0 : 0.0;

    // Pair by round index for per-round deltas and the sign-agreement test.
    var baseByRound = groupByRound(baselineEntries);
    var candByRound = groupByRound(candidateEntries);
    var roundDeltaPcts = new ArrayList<Double>();
    var rounds = new TreeMap<Integer, Boolean>();
    baseByRound.keySet().forEach(r -> rounds.put(r, Boolean.TRUE));
    candByRound.keySet().forEach(r -> rounds.put(r, Boolean.TRUE));
    for (var r : rounds.keySet()) {
      var b = baseByRound.get(r);
      var c = candByRound.get(r);
      if (b != null && c != null && !b.isEmpty() && !c.isEmpty()) {
        double bm = Stats.medianOfMedians(b);
        double cm = Stats.medianOfMedians(c);
        if (bm > 0) {
          roundDeltaPcts.add((cm - bm) / bm * 100.0);
        }
      }
    }
    boolean signAgreement = roundSignAgreement(roundDeltaPcts);

    var flags = new ArrayList<String>();
    if (deltaPct >= failPct) {
      flags.add(REGRESSION);
    } else if (deltaPct <= -failPct) {
      flags.add(IMPROVEMENT);
    }
    if (isNoisy(candidateMedians, candidateEntries, noisyPct)
        || isNoisy(baselineMedians, baselineEntries, noisyPct)) {
      flags.add(NOISY);
    }
    if (isUnsteady(baselineEntries) || isUnsteady(candidateEntries)) {
      flags.add(UNSTEADY);
    }
    if (isRejected(baselineEntries) || isRejected(candidateEntries)) {
      flags.add(REJECTED);
    }

    return new BenchmarkDelta(
        name, baseMoM, candMoM, deltaPct, roundDeltaPcts, signAgreement, flags);
  }

  private static Map<String, List<BenchmarkDriver.Result>> indexBy(BenchmarkDriver.Results r) {
    var map = new LinkedHashMap<String, List<BenchmarkDriver.Result>>();
    if (r == null || r.results() == null) {
      return map;
    }
    for (var result : r.results()) {
      map.computeIfAbsent(result.name(), k -> new ArrayList<>()).add(result);
    }
    return map;
  }

  private static Map<Integer, List<Long>> groupByRound(List<BenchmarkDriver.Result> entries) {
    var map = new TreeMap<Integer, List<Long>>();
    for (var e : entries) {
      int round = e.round(); // v1 files deserialize round as 0.
      map.computeIfAbsent(round, k -> new ArrayList<>()).add(e.median());
    }
    return map;
  }

  static boolean roundSignAgreement(List<Double> deltas) {
    if (deltas.size() <= 1) {
      return true;
    }
    boolean anyPositive = false;
    boolean anyNegative = false;
    for (var d : deltas) {
      if (d > 0) {
        anyPositive = true;
      } else if (d < 0) {
        anyNegative = true;
      }
    }
    return !(anyPositive && anyNegative);
  }

  private static boolean isNoisy(
      List<Long> medians, List<BenchmarkDriver.Result> entries, double noisyPct) {
    var asDoubles = new ArrayList<Double>(medians.size());
    for (var m : medians) {
      asDoubles.add(m.doubleValue());
    }
    if (Stats.roundSpread(asDoubles) * 100.0 > noisyPct) {
      return true;
    }
    for (var e : entries) {
      Quality q = e.quality();
      if (q != null && q.finalCV() * 100.0 > noisyPct) {
        return true;
      }
    }
    return false;
  }

  private static boolean isUnsteady(List<BenchmarkDriver.Result> entries) {
    for (var e : entries) {
      Quality q = e.quality();
      if (q != null) {
        double t = q.trendRatio();
        if (t < TREND_LOW || t > TREND_HIGH) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean isRejected(List<BenchmarkDriver.Result> entries) {
    for (var e : entries) {
      Quality q = e.quality();
      if (q != null && !q.accepted()) {
        return true;
      }
    }
    return false;
  }

  /** Compare provenance across all files; returns null when comparable (or when meta is absent). */
  static Mismatch detectMismatch(List<BenchmarkDriver.Results> parsed) {
    var reasons = new ArrayList<String>();
    var detail = new StringBuilder();
    var jarPaths = new TreeMap<String, Boolean>();
    var drifts = new ArrayList<Double>();
    var loads = new ArrayList<Double>();
    boolean anyMeta = false;
    for (var r : parsed) {
      Meta meta = r.meta();
      if (meta == null) {
        continue; // v1 file; no provenance to compare.
      }
      anyMeta = true;
      Meta.Rhino rhino = meta.rhino();
      if (rhino != null && rhino.jarPath() != null) {
        jarPaths.put(rhino.jarPath(), Boolean.TRUE);
      }
      Meta.Canary canary = meta.canary();
      if (canary != null && canary.startNs() > 0) {
        drifts.add(canary.driftRatio());
      }
      Meta.Cpu cpu = meta.cpu();
      if (cpu != null) {
        Double rep = representativeLoad(cpu);
        if (rep != null) {
          loads.add(rep);
        }
      }
    }
    if (!anyMeta) {
      return null; // All v1; nothing to check.
    }
    if (jarPaths.size() > 1) {
      reasons.add("rhino-jar");
      detail.append("distinct Rhino jars: ").append(String.join(", ", jarPaths.keySet())).append(". ");
    }
    if (!drifts.isEmpty()) {
      double min = drifts.stream().mapToDouble(Double::doubleValue).min().orElse(0);
      double max = drifts.stream().mapToDouble(Double::doubleValue).max().orElse(0);
      boolean unstable = drifts.stream().anyMatch(d -> d < 0.9 || d > 1.1);
      boolean divergent = drifts.size() > 1 && (max - min) > CANARY_DRIFT_TOL;
      if (unstable || divergent) {
        reasons.add("canary-drift");
        detail.append(String.format("canary driftRatio range [%.3f, %.3f]. ", min, max));
      }
    }
    // Load average is point-in-time and noisy; only flag a gross (>2x) divergence between files.
    if (loads.size() > 1) {
      double min = loads.stream().mapToDouble(Double::doubleValue).min().orElse(0);
      double max = loads.stream().mapToDouble(Double::doubleValue).max().orElse(0);
      if (min > 0 && max / min > 2.0) {
        reasons.add("load");
        detail.append(
            String.format("load-average differs >2x across files [%.2f..%.2f]. ", min, max));
      }
    }
    if (reasons.isEmpty()) {
      return null;
    }
    return new Mismatch(reasons, detail.toString().trim());
  }

  /** A single representative 1-minute load value for a file (max of the before/after readings). */
  private static Double representativeLoad(Meta.Cpu cpu) {
    Double before = cpu.loadAvgBefore() != null ? cpu.loadAvgBefore().m1() : null;
    Double after = cpu.loadAvgAfter() != null ? cpu.loadAvgAfter().m1() : null;
    if (before == null && after == null) {
      return null;
    }
    if (before == null) {
      return after;
    }
    if (after == null) {
      return before;
    }
    return Math.max(before, after);
  }

  private static void printTable(Analysis analysis) {
    var deltas = new ArrayList<>(analysis.benchmarks());
    deltas.sort(Comparator.comparingDouble(BenchmarkDelta::deltaPct).reversed());
    System.out.printf(
        "%-28s %14s %14s %9s  %s%n", "Benchmark", "Baseline", "Candidate", "Delta%", "Flags");
    for (var d : deltas) {
      System.out.printf(
          "%-28s %14s %14s %+8.2f%%  %s%n",
          d.name(),
          Utils.formatNanos((long) d.baselineMedianOfMedians()),
          Utils.formatNanos((long) d.candidateMedianOfMedians()),
          d.deltaPct(),
          String.join(",", d.flags()));
    }
    System.out.println();
    var suite = analysis.suite();
    System.out.printf(
        "Suite geomean delta: %+.2f%%  (%d benchmarks)%n",
        suite.geomeanDeltaPct(), suite.benchmarkCount());
    var counts = suite.flagCounts();
    System.out.printf(
        "REGRESSION=%d IMPROVEMENT=%d NOISY=%d UNSTEADY=%d REJECTED=%d MISMATCH=%d%n",
        counts.getOrDefault(REGRESSION, 0),
        counts.getOrDefault(IMPROVEMENT, 0),
        counts.getOrDefault(NOISY, 0),
        counts.getOrDefault(UNSTEADY, 0),
        counts.getOrDefault(REJECTED, 0),
        counts.getOrDefault(MISMATCH, 0));
    if (analysis.mismatch() != null) {
      var m = analysis.mismatch();
      System.out.println(
          "MISMATCH: " + String.join(", ", m.reasons()) + " — " + m.detail());
    }
  }

  private static BenchmarkDriver.Results readResults(String fileName) throws IOException {
    var mapper = new ObjectMapper();
    mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    try (var rdr = new FileReader(fileName, StandardCharsets.UTF_8)) {
      return mapper.readValue(rdr, BenchmarkDriver.Results.class);
    }
  }

  public static void main(String... args) {
    int exitCode = new CommandLine(new Compare()).execute(args);
    System.exit(exitCode);
  }
}