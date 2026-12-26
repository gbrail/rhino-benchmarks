package org.brail.rhinobenchmarks.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.brail.rhinobenchmarks.Canary;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;
import org.brail.rhinobenchmarks.Main;

/** The machine-health canary must complete, be repeatable, and the CLI probe must exit cleanly. */
class CanaryTest {

  @Test
  void canaryCompletesAndIsRepeatable() {
    var canary = new Canary();
    assertTrue(canary.iterations() > 0, "canary should calibrate to a positive iteration count");

    long first = canary.measure();
    assertTrue(first > 0, "canary measurement must be positive");

    long[] samples = new long[5];
    for (int i = 0; i < samples.length; i++) {
      samples[i] = canary.measure();
    }
    double mean = Arrays.stream(samples).average().orElse(0);
    double variance =
        Arrays.stream(samples).mapToDouble(v -> Math.pow(v - mean, 2)).average().orElse(0);
    double cv = mean > 0 ? Math.sqrt(variance) / mean : 0;
    // Warm (post-calibration) measurements should be fairly consistent; allow generous jitter.
    assertTrue(cv < 0.5, "canary measurements too variable: cv=" + cv);
  }

  @Test
  void canaryOnlyCliExitsZero() {
    int exit = new CommandLine(new Main()).execute("--canary-only");
    assertEquals(0, exit);
  }
}