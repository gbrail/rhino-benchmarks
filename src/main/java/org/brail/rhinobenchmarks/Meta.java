package org.brail.rhinobenchmarks;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Provenance and environment metadata attached to every schema-v2 run. Answers "which Rhino, which
 * JVM, which machine, and was the machine stable during the run?" without external inspection
 * (e.g. disassembling the runfiles jar).
 */
public record Meta(
    String timestamp,
    String harnessVersion,
    List<String> commandLine,
    Jvm jvm,
    Os os,
    Cpu cpu,
    Rhino rhino,
    Canary canary) {

  public record Jvm(
      String javaVersion,
      String vmName,
      long maxMemoryBytes,
      int availableProcessors,
      String cmdline) {}

  public record Os(String name, String version, String arch) {}

  public record Cpu(String model, LoadAvg loadAvgBefore, LoadAvg loadAvgAfter) {
    /** System load averages (Linux {@code /proc/loadavg}); absent on platforms without it. */
    public record LoadAvg(
        @JsonProperty("1m") double m1,
        @JsonProperty("5m") double m5,
        @JsonProperty("15m") double m15) {}
  }

  public record Rhino(
      String version, String jarPath, long jarSizeBytes, long jarLastModified, String revision) {}

  /** Machine-health canary: elapsed nanos at run start and end, and their drift ratio. */
  public record Canary(long startNs, long endNs, double driftRatio) {}
}