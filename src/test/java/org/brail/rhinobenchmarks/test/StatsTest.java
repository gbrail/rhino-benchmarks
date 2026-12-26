package org.brail.rhinobenchmarks.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.brail.rhinobenchmarks.Stats;
import org.junit.jupiter.api.Test;

/** Unit tests for the pure statistics helpers. */
class StatsTest {

  @Test
  void percentileUsesHarnessConvention() {
    long[] s = {10, 20, 30, 40, 50, 60, 70, 80, 90, 100};
    assertEquals(60, Stats.percentile(s, 50)); // ix = 10*50/100 = 5 -> s[5]
    assertEquals(100, Stats.percentile(s, 90)); // ix = 9
    assertEquals(10, Stats.percentile(s, 0)); // ix = 0
    assertEquals(100, Stats.percentile(s, 100)); // clamped to last
  }

  @Test
  void percentileSingleElement() {
    assertEquals(5, Stats.percentile(new long[] {5}, 99));
  }

  @Test
  void medianOddCount() {
    assertEquals(2.0, Stats.median(List.of(1L, 3L, 2L)), 1e-9); // sorts to [1,2,3]
  }

  @Test
  void medianEvenCount() {
    assertEquals(2.5, Stats.median(List.of(1L, 2L, 3L, 4L)), 1e-9);
  }

  @Test
  void medianEmpty() {
    assertEquals(0.0, Stats.median(List.of()), 1e-9);
  }

  @Test
  void medianOfMedians() {
    assertEquals(2.0, Stats.medianOfMedians(List.of(1L, 2L, 3L)), 1e-9);
  }

  @Test
  void geomean() {
    assertEquals(4.0, Stats.geomean(List.of(2.0, 8.0)), 1e-9);
    assertEquals(1.0, Stats.geomean(List.of(1.0, 1.0, 1.0)), 1e-9);
    assertEquals(3.0, Stats.geomean(List.of(3.0)), 1e-9);
  }

  @Test
  void geomeanRejectsNonPositive() {
    assertThrows(IllegalArgumentException.class, () -> Stats.geomean(List.of(1.0, -2.0)));
  }

  @Test
  void mean() {
    assertEquals(2.0, Stats.mean(List.of(1.0, 2.0, 3.0)), 1e-9);
    assertEquals(0.0, Stats.mean(List.of()), 1e-9);
  }

  @Test
  void roundSpread() {
    assertEquals(0.0, Stats.roundSpread(List.of()), 1e-9);
    assertEquals(0.0, Stats.roundSpread(List.of(1.0)), 1e-9);
    assertEquals(0.0, Stats.roundSpread(List.of(5.0, 5.0, 5.0)), 1e-9);
    // [100,200]: (max-min)/|median| = 100/150
    assertEquals(100.0 / 150.0, Stats.roundSpread(List.of(100.0, 200.0)), 1e-9);
  }
}