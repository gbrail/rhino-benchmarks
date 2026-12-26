package org.brail.rhinobenchmarks;

/**
 * A pure-Java, Rhino-free machine-health probe. A fixed deterministic workload (dependent double
 * arithmetic + modest allocation + a blackholed sink) is calibrated at startup to run for roughly
 * 150-250&nbsp;ms, then measured once at invocation start and once at the end. The drift ratio
 * (end/start) distinguishes "the machine got slower" from "the code got slower".
 */
public final class Canary {

  /** Target wall time for one calibrated run, in nanoseconds (~200 ms). */
  private static final long TARGET_NS = 200_000_000L;

  /** Iterations used for the calibration probe before scaling to the target duration. */
  private static final int PROBE_ITERATIONS = 50_000;

  /**
   * Warmup executed before calibrating so that the probe and every subsequent measurement run the
   * same JIT-compiled code. Without this the probe runs interpreted (~10x slower per iteration) and
   * calibration badly overestimates the iteration count.
   */
  private static final int WARMUP_CALLS = 10;
  private static final int WARMUP_ITERATIONS = 50_000;

  /** Sink that prevents the workload from being eliminated as dead code. */
  private static volatile double blackhole;

  private final int iterations;

  public Canary() {
    this.iterations = calibrate();
  }

  /**
   * Run the calibrated workload once and return the elapsed wall time in nanoseconds.
   */
  public long measure() {
    long start = System.nanoTime();
    run(iterations);
    return System.nanoTime() - start;
  }

  /** The calibrated iteration count (exposed for tests/diagnostics). */
  public int iterations() {
    return iterations;
  }

  private static int calibrate() {
    // Warm up so calibration and all measurements observe the same compiled-code speed.
    for (int i = 0; i < WARMUP_CALLS; i++) {
      run(WARMUP_ITERATIONS);
    }
    long elapsed = measureRaw(PROBE_ITERATIONS);
    if (elapsed <= 0) {
      return PROBE_ITERATIONS;
    }
    long scaled = (long) ((double) PROBE_ITERATIONS * TARGET_NS / elapsed);
    // Clamp to sane bounds so a wildly fast/slow probe cannot produce an unusable workload.
    return (int) Math.max(1_000L, Math.min(scaled, 200_000_000L));
  }

  private static long measureRaw(int n) {
    long start = System.nanoTime();
    run(n);
    return System.nanoTime() - start;
  }

  private static void run(int n) {
    double x = 1.0;
    double acc = 0.0;
    for (int i = 0; i < n; i++) {
      // Dependent double chain: each iteration's value depends on the previous one.
      x = x * 1.000000001 + 0.5;
      acc += x;
      if ((i & 2047) == 0) {
        // Modest allocation (~1 KB every 2048 iterations) to exercise the GC.
        double[] scratch = new double[128];
        scratch[0] = x;
        acc += scratch[0];
      }
    }
    blackhole = acc;
  }
}