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
 * visits. Results are paired by benchmark name and round index. A benchmark whose name contains
 * {@code /} (e.g. {@code WSL/literalBool}, produced by {@code --expand-targets}) belongs to the
 * group named by its prefix; groups are rolled up so the suite-level geomean counts each group once
 * (WSL is one vote, not 285), while per-leaf deltas and flags remain available for attribution.
 *
 * <p>The table shows one row per group by default (expanded groups annotated with their sub-test
 * count, regression count, and worst sub-test); {@code --show-subtests} expands the leaf rows. The
 * full per-leaf and per-group detail is always in {@code --json}.
 *
 * <p>Per leaf the tool flags REGRESSION (delta &ge; {@code --fail-pct}), IMPROVEMENT (delta &le;
 * -{@code --fail-pct}), NOISY (round spread or within-run CV &gt; {@code --noisy-pct}), UNSTEADY
 * (trendRatio outside [0.9, 1.1]), and REJECTED (quality.accepted == false). Across files it reports
 * MISMATCH when provenance diverges. Exit code is nonzero iff any leaf is a REGRESSION, so the tool
 * works as a merge gate ("no ≥4% loss anywhere").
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

  @CommandLine.Option(
      names = "--show-subtests",
      description = "Print per-sub-test rows for expanded groups in the table")
  private boolean showSubtests;

  @CommandLine.Parameters(
      index = "0..*",
      paramLabel = "<baseline.json> <candidate.json>...",
      description = "Result files: baseline first, then one or more candidate visits")
  private List<String> files;

  /** Per-leaf (per-benchmark or per-sub-test) comparison record. */
  public record BenchmarkDelta(
      String name,
      double baselineMedianOfMedians,
      double candidateMedianOfMedians,
      double deltaPct,
      List<Double> roundDeltaPcts,
      boolean roundSignAgreement,
      List<String> flags) {}

  /** Roll-up of all leaves sharing a top-level group (e.g. all {@code WSL/*} sub-tests). */
  public record GroupDelta(
      String name,
      boolean expanded,
      int leafCount,
      double baselineMedianOfGeomean,
      double candidateMedianOfGeomean,
      double geomeanDeltaPct,
      int regressedCount,
      int improvedCount,
      String worstLeafName,
      double worstLeafDeltaPct,
      List<String> flags) {}

  /** Provenance divergence detected across the compared files. */
  public record Mismatch(List<String> reasons, String detail) {}

  /** Suite-level rollup. The geomean counts each group once. */
  public record SuiteSummary(
      double geomeanRatio,
      double geomeanDeltaPct,
      int groupCount,
      int leafCount,
      Map<String, Integer> flagCounts) {}

  /** The full analysis emitted by {@code --json}. */
  public record Analysis(
      SuiteSummary suite, Mismatch mismatch, List<GroupDelta> groups, List<BenchmarkDelta> leaves) {}

  @Override
  public Integer call() throws IOException {
    if (files == null || files.size() < 2) {
      System.out.println(
          "Usage: compare [--json out.json] [--fail-pct N] [--noisy-pct N] [--show-subtests]"
              + " <baseline.json> <candidate.json> [...]");
      return 2;
    }

    var parsed = new ArrayList<BenchmarkDriver.Results>();
    for (var f : files) {
      parsed.add(readResults(f));
    }

    Analysis analysis = analyze(parsed, failPct, noisyPct);
    printTable(analysis, showSubtests);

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

    var leaves = new ArrayList<BenchmarkDelta>();
    for (var e : baseline.entrySet()) {
      var cand = candidate.get(e.getKey());
      if (cand == null || cand.isEmpty()) {
        continue; // Benchmark not present on the candidate side; nothing to compare.
      }
      leaves.add(analyzeDelta(e.getKey(), e.getValue(), cand, failPct, noisyPct));
    }

    var groups = rollUpGroups(leaves, failPct);

    // Hierarchical suite geomean: one vote per group (a group's ratio is the geomean of its
    // leaves' ratios), so an expanded WSL group counts once rather than 285 times.
    var groupRatios = new ArrayList<Double>();
    for (var g : groups) {
      if (g.baselineMedianOfGeomean() > 0 && g.candidateMedianOfGeomean() > 0) {
        groupRatios.add(g.candidateMedianOfGeomean() / g.baselineMedianOfGeomean());
      }
    }
    double geomeanRatio = groupRatios.isEmpty() ? 1.0 : Stats.geomean(groupRatios);
    double geomeanDeltaPct = (geomeanRatio - 1.0) * 100.0;

    var flagCounts = new LinkedHashMap<String, Integer>();
    for (var flag : ALL_FLAGS) {
      flagCounts.put(flag, 0);
    }
    for (var l : leaves) {
      for (var flag : l.flags()) {
        flagCounts.merge(flag, 1, Integer::sum);
      }
    }
    Mismatch mismatch = detectMismatch(files);
    if (mismatch != null) {
      flagCounts.merge(MISMATCH, 1, Integer::sum);
    }

    var suite =
        new SuiteSummary(geomeanRatio, geomeanDeltaPct, groups.size(), leaves.size(), flagCounts);
    return new Analysis(suite, mismatch, groups, leaves);
  }

  /** Roll per-leaf deltas up into per-group deltas (geomean of leaf ratios; WSL is one vote). */
  static List<GroupDelta> rollUpGroups(List<BenchmarkDelta> leaves, double failPct) {
    var byGroup = new LinkedHashMap<String, List<BenchmarkDelta>>();
    for (var l : leaves) {
      byGroup.computeIfAbsent(groupOf(l.name()), k -> new ArrayList<>()).add(l);
    }
    var groups = new ArrayList<GroupDelta>();
    for (var e : byGroup.entrySet()) {
      var members = e.getValue();
      boolean expanded = members.stream().anyMatch(m -> m.name().indexOf('/') >= 0);
      var baseTimes = new ArrayList<Double>();
      var candTimes = new ArrayList<Double>();
      for (var m : members) {
        if (m.baselineMedianOfMedians() > 0) {
          baseTimes.add(m.baselineMedianOfMedians());
        }
        if (m.candidateMedianOfMedians() > 0) {
          candTimes.add(m.candidateMedianOfMedians());
        }
      }
      double baseGeo = baseTimes.isEmpty() ? 0 : Stats.geomean(baseTimes);
      double candGeo = candTimes.isEmpty() ? 0 : Stats.geomean(candTimes);
      double groupDeltaPct = baseGeo > 0 ? (candGeo / baseGeo - 1.0) * 100.0 : 0.0;
      int regressed = 0;
      int improved = 0;
      BenchmarkDelta worst = null;
      for (var m : members) {
        if (m.flags().contains(REGRESSION)) {
          regressed++;
        }
        if (m.flags().contains(IMPROVEMENT)) {
          improved++;
        }
        if (worst == null || m.deltaPct() > worst.deltaPct()) {
          worst = m;
        }
      }
      var gflags = new ArrayList<String>();
      if (groupDeltaPct >= failPct) {
        gflags.add(REGRESSION);
      } else if (groupDeltaPct <= -failPct) {
        gflags.add(IMPROVEMENT);
      }
      groups.add(
          new GroupDelta(
              e.getKey(),
              expanded,
              members.size(),
              baseGeo,
              candGeo,
              groupDeltaPct,
              regressed,
              improved,
              worst == null ? null : worst.name(),
              worst == null ? 0 : worst.deltaPct(),
              gflags));
    }
    return groups;
  }

  /** The top-level group of a name: the part before {@code /}, or the name itself. */
  static String groupOf(String name) {
    int ix = name.indexOf('/');
    return ix < 0 ? name : name.substring(0, ix);
  }

  /** The sub-test part of a name (after the last {@code /}), or the name itself. */
  static String subName(String name) {
    int ix = name.lastIndexOf('/');
    return ix < 0 ? name : name.substring(ix + 1);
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

    return new BenchmarkDelta(name, baseMoM, candMoM, deltaPct, roundDeltaPcts, signAgreement, flags);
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
    if (loads.size() > 1) {
      double min = loads.stream().mapToDouble(Double::doubleValue).min().orElse(0);
      double max = loads.stream().mapToDouble(Double::doubleValue).max().orElse(0);
      if (min > 0 && max / min > 2.0) {
        reasons.add("load");
        detail.append(String.format("load-average differs >2x across files [%.2f..%.2f]. ", min, max));
      }
    }
    if (reasons.isEmpty()) {
      return null;
    }
    return new Mismatch(reasons, detail.toString().trim());
  }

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

  private static void printTable(Analysis analysis, boolean showSubtests) {
    var groups = new ArrayList<>(analysis.groups());
    groups.sort(Comparator.comparingDouble(GroupDelta::geomeanDeltaPct).reversed());
    System.out.printf(
        "%-28s %13s %13s %9s  %s%n", "Benchmark/Group", "Baseline", "Candidate", "Delta%", "Flags/Notes");
    for (var g : groups) {
      String note;
      if (g.expanded()) {
        note =
            String.format(
                "[%d tests | %d regressed | worst: %s %+.1f%%]",
                g.leafCount(),
                g.regressedCount(),
                subName(g.worstLeafName()),
                g.worstLeafDeltaPct());
        if (!g.flags().isEmpty()) {
          note = String.join(",", g.flags()) + " " + note;
        }
      } else {
        note = String.join(",", g.flags());
      }
      System.out.printf(
          "%-28s %13s %13s %+8.2f%%  %s%n",
          g.name(),
          g.baselineMedianOfGeomean() > 0 ? Utils.formatNanos((long) g.baselineMedianOfGeomean()) : "-",
          g.candidateMedianOfGeomean() > 0 ? Utils.formatNanos((long) g.candidateMedianOfGeomean()) : "-",
          g.geomeanDeltaPct(),
          note);
      if (showSubtests && g.expanded()) {
        var subs = new ArrayList<BenchmarkDelta>();
        for (var l : analysis.leaves()) {
          if (groupOf(l.name()).equals(g.name())) {
            subs.add(l);
          }
        }
        subs.sort(Comparator.comparingDouble(BenchmarkDelta::deltaPct).reversed());
        for (var s : subs) {
          System.out.printf(
              "    %-24s %13s %13s %+8.2f%%  %s%n",
              subName(s.name()),
              Utils.formatNanos((long) s.baselineMedianOfMedians()),
              Utils.formatNanos((long) s.candidateMedianOfMedians()),
              s.deltaPct(),
              String.join(",", s.flags()));
        }
      }
    }
    System.out.println();
    var suite = analysis.suite();
    System.out.printf(
        "Suite geomean delta: %+.2f%%  (%d groups, %d leaves)%n",
        suite.geomeanDeltaPct(), suite.groupCount(), suite.leafCount());
    var counts = suite.flagCounts();
    System.out.printf(
        "leaf flags: REGRESSION=%d IMPROVEMENT=%d NOISY=%d UNSTEADY=%d REJECTED=%d MISMATCH=%d%n",
        counts.getOrDefault(REGRESSION, 0),
        counts.getOrDefault(IMPROVEMENT, 0),
        counts.getOrDefault(NOISY, 0),
        counts.getOrDefault(UNSTEADY, 0),
        counts.getOrDefault(REJECTED, 0),
        counts.getOrDefault(MISMATCH, 0));
    if (analysis.mismatch() != null) {
      var m = analysis.mismatch();
      System.out.println("MISMATCH: " + String.join(", ", m.reasons()) + " — " + m.detail());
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