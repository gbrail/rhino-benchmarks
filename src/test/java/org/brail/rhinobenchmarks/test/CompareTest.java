package org.brail.rhinobenchmarks.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.brail.rhinobenchmarks.BenchmarkDriver;
import org.brail.rhinobenchmarks.Compare;
import org.brail.rhinobenchmarks.Meta;
import org.brail.rhinobenchmarks.Quality;
import org.junit.jupiter.api.Test;

/**
 * Drives the pure {@link Compare#analyze} core with synthetic v1/v2 fixtures: pairing by name and
 * round, per-round deltas, every flag, the suite geomean, and v1 compatibility (no false flags).
 */
class CompareTest {

  private static final Quality CLEAN = quality(0.02, true, null, 1.0);

  private static Quality quality(
      double finalCV, boolean accepted, String rejectReason, double trendRatio) {
    return new Quality(
        true, 100, 2, finalCV, 0.01, 1, finalCV, accepted, rejectReason, trendRatio,
        new Quality.Gc(0, 0));
  }

  private static BenchmarkDriver.Result result(String name, long median, int round, Quality q) {
    return new BenchmarkDriver.Result(
        name, 10, median, 0.0, median, median, median, median, round, List.of(median), q);
  }

  /** A v1-style result as it deserializes: round 0, no timesNs, no quality. */
  private static BenchmarkDriver.Result v1Result(String name, long median) {
    return new BenchmarkDriver.Result(
        name, 10, median, 0.0, median, median, median, median, 0, null, null);
  }

  private static BenchmarkDriver.Results results(
      String runName, Meta meta, BenchmarkDriver.Result... rs) {
    return new BenchmarkDriver.Results(2, runName, meta, List.of(rs));
  }

  private static Meta metaWithJar(String jarPath) {
    return new Meta(
        null, null, null, null, null, null, new Meta.Rhino("v", jarPath, 0, 0, null), null);
  }

  private static Meta metaWithCanary(double drift) {
    return new Meta(
        null, null, null, null, null, null, null, new Meta.Canary(100, (long) (100 * drift), drift));
  }

  @Test
  void pairsByNameAndRound() {
    var base = results("b", null, result("x", 100, 0, CLEAN), result("x", 100, 1, CLEAN));
    var cand = results("c", null, result("x", 110, 0, CLEAN), result("x", 110, 1, CLEAN));
    var d = Compare.analyze(List.of(base, cand), 4, 3).leaves().get(0);
    assertEquals("x", d.name());
    assertEquals(10.0, d.deltaPct(), 1e-6);
    assertEquals(2, d.roundDeltaPcts().size());
    assertEquals(10.0, d.roundDeltaPcts().get(0), 1e-6);
    assertEquals(10.0, d.roundDeltaPcts().get(1), 1e-6);
    assertTrue(d.roundSignAgreement());
  }

  @Test
  void signAgreementFalseOnMixedRounds() {
    var base = results("b", null, result("x", 100, 0, CLEAN), result("x", 100, 1, CLEAN));
    var cand =
        results("c", null, result("x", 90, 0, CLEAN), result("x", 110, 1, CLEAN)); // -10%, +10%
    var d = Compare.analyze(List.of(base, cand), 4, 3).leaves().get(0);
    assertFalse(d.roundSignAgreement());
  }

  @Test
  void regressionFlag() {
    var base = results("b", null, result("x", 100, 0, CLEAN));
    var cand = results("c", null, result("x", 110, 0, CLEAN)); // +10%
    var d = Compare.analyze(List.of(base, cand), 4, 3).leaves().get(0);
    assertTrue(d.flags().contains(Compare.REGRESSION));
    assertFalse(d.flags().contains(Compare.IMPROVEMENT));
  }

  @Test
  void improvementFlag() {
    var base = results("b", null, result("x", 100, 0, CLEAN));
    var cand = results("c", null, result("x", 90, 0, CLEAN)); // -10%
    var d = Compare.analyze(List.of(base, cand), 4, 3).leaves().get(0);
    assertTrue(d.flags().contains(Compare.IMPROVEMENT));
    assertFalse(d.flags().contains(Compare.REGRESSION));
  }

  @Test
  void noisyFlagFromWithinRunCV() {
    var noisy = quality(0.05, true, null, 1.0); // CV 5% > noisyPct 3%
    var base = results("b", null, result("x", 100, 0, CLEAN));
    var cand = results("c", null, result("x", 101, 0, noisy));
    var d = Compare.analyze(List.of(base, cand), 4, 3).leaves().get(0);
    assertTrue(d.flags().contains(Compare.NOISY));
  }

  @Test
  void unsteadyFlagFromTrendRatio() {
    var unsteady = quality(0.02, true, null, 1.5); // trend outside [0.9, 1.1]
    var base = results("b", null, result("x", 100, 0, CLEAN));
    var cand = results("c", null, result("x", 101, 0, unsteady));
    var d = Compare.analyze(List.of(base, cand), 4, 3).leaves().get(0);
    assertTrue(d.flags().contains(Compare.UNSTEADY));
  }

  @Test
  void rejectedFlag() {
    var rejected = quality(0.02, false, "too-few-iters", 1.0);
    var base = results("b", null, result("x", 100, 0, CLEAN));
    var cand = results("c", null, result("x", 101, 0, rejected));
    var d = Compare.analyze(List.of(base, cand), 4, 3).leaves().get(0);
    assertTrue(d.flags().contains(Compare.REJECTED));
  }

  @Test
  void mismatchFlagOnJarDivergence() {
    var base = results("b", metaWithJar("/path/A.jar"), result("x", 100, 0, CLEAN));
    var cand = results("c", metaWithJar("/path/B.jar"), result("x", 101, 0, CLEAN));
    var analysis = Compare.analyze(List.of(base, cand), 4, 3);
    assertNotNull(analysis.mismatch());
    assertTrue(analysis.mismatch().reasons().contains("rhino-jar"));
    assertEquals(1, analysis.suite().flagCounts().get(Compare.MISMATCH));
  }

  @Test
  void mismatchFlagOnCanaryDrift() {
    var base = results("b", metaWithJar("/same.jar"), result("x", 100, 0, CLEAN));
    var cand = results("c", metaWithCanary(1.5), result("x", 101, 0, CLEAN)); // drift 1.5 unstable
    var analysis = Compare.analyze(List.of(base, cand), 4, 3);
    assertNotNull(analysis.mismatch());
    assertTrue(analysis.mismatch().reasons().contains("canary-drift"));
  }

  @Test
  void noMismatchWhenProvenanceMatches() {
    var meta = metaWithJar("/same.jar");
    var base = results("b", meta, result("x", 100, 0, CLEAN));
    var cand = results("c", meta, result("x", 101, 0, CLEAN));
    var analysis = Compare.analyze(List.of(base, cand), 4, 3);
    assertNull(analysis.mismatch());
  }

  @Test
  void v1CompatibilityProducesNoFalseFlags() {
    var base = new BenchmarkDriver.Results(0, "b", null, List.of(v1Result("x", 100)));
    var cand = new BenchmarkDriver.Results(0, "c", null, List.of(v1Result("x", 110)));
    var analysis = Compare.analyze(List.of(base, cand), 4, 3);
    var d = analysis.leaves().get(0);
    assertTrue(d.flags().contains(Compare.REGRESSION)); // +10% still detected
    assertFalse(d.flags().contains(Compare.NOISY));
    assertFalse(d.flags().contains(Compare.UNSTEADY));
    assertFalse(d.flags().contains(Compare.REJECTED));
    assertNull(analysis.mismatch()); // no meta -> nothing to mismatch
  }

  @Test
  void geomeanAcrossBenchmarks() {
    var base = results("b", null, result("x", 100, 0, CLEAN), result("y", 100, 0, CLEAN));
    var cand = results("c", null, result("x", 110, 0, CLEAN), result("y", 90, 0, CLEAN));
    // ratios 1.1 and 0.9 -> geomean sqrt(0.99)
    var analysis = Compare.analyze(List.of(base, cand), 1000, 1000);
    assertEquals(2, analysis.suite().leafCount());
    double expected = (Math.sqrt(1.1 * 0.9) - 1.0) * 100.0;
    assertEquals(expected, analysis.suite().geomeanDeltaPct(), 1e-6);
  }

  @Test
  void benchmarkPresentOnOnlyOneSideIsSkipped() {
    var base =
        results("b", null, result("x", 100, 0, CLEAN), result("only-base", 100, 0, CLEAN));
    var cand = results("c", null, result("x", 110, 0, CLEAN));
    var analysis = Compare.analyze(List.of(base, cand), 4, 3);
    assertEquals(1, analysis.suite().leafCount());
  }

  @Test
  void groupRollupTreatsExpandedGroupAsOneVote() {
    // WSL/a +10%, WSL/b -10% => the WSL group is one vote with geomean ratio sqrt(1.1*0.9).
    var base =
        results("b", null, result("WSL/a", 100, 0, CLEAN), result("WSL/b", 100, 0, CLEAN));
    var cand = results("c", null, result("WSL/a", 110, 0, CLEAN), result("WSL/b", 90, 0, CLEAN));
    var analysis = Compare.analyze(List.of(base, cand), 1000, 1000);
    assertEquals(1, analysis.suite().groupCount());
    assertEquals(2, analysis.suite().leafCount());
    var g = analysis.groups().get(0);
    assertEquals("WSL", g.name());
    assertTrue(g.expanded());
    assertEquals(2, g.leafCount());
    double expected = (Math.sqrt(1.1 * 0.9) - 1.0) * 100.0;
    assertEquals(expected, g.geomeanDeltaPct(), 1e-6);
    assertEquals(expected, analysis.suite().geomeanDeltaPct(), 1e-6);
    assertEquals(2, analysis.leaves().size());
  }

  @Test
  void groupRegressionAndWorstLeaf() {
    var base =
        results("b", null, result("WSL/a", 100, 0, CLEAN), result("WSL/b", 100, 0, CLEAN));
    // WSL/a +20% (regression), WSL/b +2% (fine).
    var cand = results("c", null, result("WSL/a", 120, 0, CLEAN), result("WSL/b", 102, 0, CLEAN));
    var analysis = Compare.analyze(List.of(base, cand), 4, 3);
    var g = analysis.groups().get(0);
    assertTrue(g.flags().contains(Compare.REGRESSION)); // group geomean ~+10.6% >= 4%
    assertEquals(1, g.regressedCount());
    assertEquals("WSL/a", g.worstLeafName());
    assertEquals(20.0, g.worstLeafDeltaPct(), 1e-6);
    assertTrue(analysis.suite().flagCounts().get(Compare.REGRESSION) >= 1);
  }

  @Test
  void normalBenchmarksAreSingleLeafGroups() {
    var base = results("b", null, result("octane-box2d", 100, 0, CLEAN));
    var cand = results("c", null, result("octane-box2d", 110, 0, CLEAN));
    var analysis = Compare.analyze(List.of(base, cand), 4, 3);
    assertEquals(1, analysis.suite().groupCount());
    var g = analysis.groups().get(0);
    assertEquals("octane-box2d", g.name());
    assertFalse(g.expanded());
    assertEquals(10.0, g.geomeanDeltaPct(), 1e-6);
  }
}