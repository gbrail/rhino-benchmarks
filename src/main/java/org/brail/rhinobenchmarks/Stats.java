package org.brail.rhinobenchmarks;

import java.util.ArrayList;
import java.util.List;

/** Pure statistical helpers shared by the harness and the compare tool. */
public final class Stats {

  private Stats() {}

  /**
   * Percentile of a sorted array using the harness index convention ({@code ix = len*pct/100}),
   * clamped to the last element.
   */
  public static long percentile(long[] sorted, int pct) {
    if (sorted.length == 0) {
      throw new IllegalArgumentException("percentile of empty array");
    }
    int ix = Math.min((sorted.length * pct) / 100, sorted.length - 1);
    return sorted[ix];
  }

  /** Median of the given values (mean of the two central values for an even count). */
  public static double median(List<Long> values) {
    return medianDoubles(toDoubles(values));
  }

  /** Median of a list of per-round medians: the headline per-benchmark statistic across rounds. */
  public static double medianOfMedians(List<Long> roundMedians) {
    return median(roundMedians);
  }

  /** Arithmetic mean. */
  public static double mean(List<Double> values) {
    if (values.isEmpty()) {
      return 0.0;
    }
    double sum = 0;
    for (var v : values) {
      sum += v;
    }
    return sum / values.size();
  }

  /**
   * Geometric mean of positive values, {@code exp(mean(ln(values)))}. Used to aggregate
   * per-benchmark deltas into a single suite-level headline number.
   */
  public static double geomean(List<Double> values) {
    if (values.isEmpty()) {
      return 0.0;
    }
    double sumLog = 0;
    for (var v : values) {
      if (v <= 0) {
        throw new IllegalArgumentException("geomean requires positive values, got " + v);
      }
      sumLog += Math.log(v);
    }
    return Math.exp(sumLog / values.size());
  }

  /**
   * Relative spread {@code (max - min) / |median|} of a list of values, expressing round-to-round
   * variability as a ratio comparable to a percentage threshold. Returns 0 for fewer than two
   * values.
   */
  public static double roundSpread(List<Double> values) {
    if (values.size() < 2) {
      return 0.0;
    }
    double min = Double.MAX_VALUE;
    double max = -Double.MAX_VALUE;
    for (var v : values) {
      min = Math.min(min, v);
      max = Math.max(max, v);
    }
    double med = Math.abs(medianDoubles(values));
    return med == 0 ? 0.0 : (max - min) / med;
  }

  private static double medianDoubles(List<Double> values) {
    if (values.isEmpty()) {
      return 0.0;
    }
    var sorted = new ArrayList<>(values);
    sorted.sort(Double::compare);
    int n = sorted.size();
    return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2.0;
  }

  private static List<Double> toDoubles(List<Long> values) {
    var out = new ArrayList<Double>(values.size());
    for (var v : values) {
      out.add(v.doubleValue());
    }
    return out;
  }
}