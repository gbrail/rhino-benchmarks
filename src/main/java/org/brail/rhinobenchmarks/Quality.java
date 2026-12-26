package org.brail.rhinobenchmarks;

/**
 * Quality metadata for a single benchmark measurement window. Serialized alongside each result so
 * that an unstable or rejected run is distinguishable from a clean one in the JSON (the stdout
 * warnings are no longer the only record). All fields are additive with respect to schema v1.
 *
 * @param warmupSucceeded whether warmup reached the stability gate before {@code warmupMax}
 * @param warmupMillis wall-clock milliseconds spent warming up
 * @param warmupBatches number of warmup batches executed
 * @param warmupFinalCV coefficient of variation of the last warmup batch
 * @param warmupBatchDrift relative average change between the last two warmup batches
 * @param windows number of timed-window attempts made to produce the accepted data
 * @param finalCV coefficient of variation of the final (accepted or last) window
 * @param accepted whether the window passed both the CV gate and the min-iters gate
 * @param rejectReason {@code null} when accepted; otherwise "high-variance" or "too-few-iters"
 * @param trendRatio mean(second half) / mean(first half); catches "still compiling"/deceleration
 * @param gc garbage-collection activity sampled around the accepted window
 */
public record Quality(
    boolean warmupSucceeded,
    long warmupMillis,
    int warmupBatches,
    double warmupFinalCV,
    double warmupBatchDrift,
    int windows,
    double finalCV,
    boolean accepted,
    String rejectReason,
    double trendRatio,
    Gc gc) {

  /** Garbage-collection activity (deltas) recorded around the accepted window. */
  public record Gc(long collections, long millis) {}

  /**
   * A quality record carrying only the window-oriented fields; warmup and GC details are filled in
   * by the caller once known. Used by {@link MeasurementPolicy#evaluate}.
   */
  public static Quality windowOnly(
      int windows, double finalCV, boolean accepted, String rejectReason, double trendRatio) {
    return new Quality(
        false, 0L, 0, 0.0, 0.0, windows, finalCV, accepted, rejectReason, trendRatio, new Gc(0, 0));
  }
}