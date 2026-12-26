package org.brail.rhinobenchmarks.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.brail.rhinobenchmarks.MeasurementPolicy;
import org.brail.rhinobenchmarks.Quality;
import org.junit.jupiter.api.Test;

/** Unit tests for the pure measurement-gate logic. */
class MeasurementPolicyTest {

  @Test
  void stableWindowIsAccepted() {
    var times = List.of(100L, 101L, 99L, 100L, 101L, 99L, 100L, 100L);
    Quality q = MeasurementPolicy.evaluate(times, 0, 1);
    assertTrue(q.accepted());
    assertNull(q.rejectReason());
    assertTrue(q.finalCV() <= MeasurementPolicy.GOOD_VARIANCE);
    assertEquals(1, q.windows());
  }

  @Test
  void highVarianceIsRejected() {
    var times = List.of(100L, 200L, 100L, 200L, 100L, 200L, 100L, 200L);
    Quality q = MeasurementPolicy.evaluate(times, 0, 1);
    assertFalse(q.accepted());
    assertEquals("high-variance", q.rejectReason());
  }

  @Test
  void tooFewIterationsIsRejected() {
    // Stable, but only two iterations against a min-iters gate of 10.
    var times = List.of(100L, 101L);
    Quality q = MeasurementPolicy.evaluate(times, 10, 1);
    assertFalse(q.accepted());
    assertEquals("too-few-iters", q.rejectReason());
  }

  @Test
  void minItersSatisfiedIsAccepted() {
    var times =
        List.of(100L, 101L, 99L, 100L, 101L, 99L, 100L, 100L, 99L, 101L, 100L, 100L, 98L, 102L,
            100L);
    Quality q = MeasurementPolicy.evaluate(times, 10, 1);
    assertTrue(q.accepted());
    assertNull(q.rejectReason());
  }

  @Test
  void minItersZeroDisablesGate() {
    var times = List.of(100L, 101L);
    Quality q = MeasurementPolicy.evaluate(times, 0, 1);
    assertTrue(q.accepted());
  }

  @Test
  void highVarianceWinsOverItersReason() {
    // Both gates fail; the CV failure is the reported reason.
    var times = List.of(100L, 200L, 100L, 200L);
    Quality q = MeasurementPolicy.evaluate(times, 10, 1);
    assertFalse(q.accepted());
    assertEquals("high-variance", q.rejectReason());
  }

  @Test
  void trendRatioRising() {
    var times = List.of(100L, 100L, 100L, 200L, 200L, 200L);
    assertEquals(2.0, MeasurementPolicy.trendRatio(times), 1e-9);
  }

  @Test
  void trendRatioFalling() {
    var times = List.of(200L, 200L, 200L, 100L, 100L, 100L);
    assertEquals(0.5, MeasurementPolicy.trendRatio(times), 1e-9);
  }

  @Test
  void trendRatioStable() {
    var times = List.of(100L, 100L, 100L, 100L, 100L, 100L);
    assertEquals(1.0, MeasurementPolicy.trendRatio(times), 1e-9);
  }

  @Test
  void trendRatioTooFewSamples() {
    assertEquals(1.0, MeasurementPolicy.trendRatio(List.of(100L)), 1e-9);
    assertEquals(1.0, MeasurementPolicy.trendRatio(List.of()), 1e-9);
  }

  @Test
  void windowsAreRecorded() {
    var times = List.of(100L, 100L, 100L);
    Quality q = MeasurementPolicy.evaluate(times, 0, 3);
    assertEquals(3, q.windows());
  }
}