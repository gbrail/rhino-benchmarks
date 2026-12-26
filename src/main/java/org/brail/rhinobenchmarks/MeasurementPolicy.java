package org.brail.rhinobenchmarks;

import java.util.List;

/**
 * Pure measurement-gate logic, factored out of {@link BenchmarkRunner} so it can be unit-tested
 * against synthetic timing lists. The runner keeps a thin loop around these functions.
 */
public final class MeasurementPolicy {

  /** Coefficient-of-variation threshold (sigma/mu); a window is considered stable at or below it. */
  public static final double GOOD_VARIANCE = 0.1;

  private MeasurementPolicy() {}

  /**
   * Evaluate a timed window's raw per-iteration nanosecond times against the acceptance gates.
   *
   * @param times the (possibly extended) window's per-iteration times
   * @param minIters minimum accepted iterations; values {@code <= 0} disable the gate
   * @param windows how many window attempts were made to produce {@code times}
   * @return a {@link Quality} carrying the window-oriented fields (warmup/GC left at defaults)
   */
  public static Quality evaluate(List<Long> times, int minIters, int windows) {
    double cv = Utils.calculateVariance(times);
    double trend = trendRatio(times);
    boolean cvOk = cv <= GOOD_VARIANCE;
    boolean itersOk = minIters <= 0 || times.size() >= minIters;
    boolean accepted = cvOk && itersOk;
    String rejectReason = null;
    if (!accepted) {
      rejectReason = cvOk ? "too-few-iters" : "high-variance";
    }
    return Quality.windowOnly(windows, cv, accepted, rejectReason, trend);
  }

  /**
   * Mean of the second half of the window divided by the mean of the first half. A value far from
   * 1.0 indicates the benchmark was still warming up (or decelerating) even when its overall CV
   * looks acceptable. Returns {@code 1.0} when there are fewer than two samples to split.
   */
  public static double trendRatio(List<Long> times) {
    int n = times.size();
    if (n < 2) {
      return 1.0;
    }
    int half = n / 2;
    double first = averageRange(times, 0, half);
    double second = averageRange(times, half, n);
    if (first == 0.0) {
      return 1.0;
    }
    return second / first;
  }

  private static double averageRange(List<Long> times, int from, int to) {
    long sum = 0;
    for (int i = from; i < to; i++) {
      sum += times.get(i);
    }
    return (double) sum / (to - from);
  }
}