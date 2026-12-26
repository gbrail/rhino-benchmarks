package org.brail.rhinobenchmarks;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.management.ManagementFactory;

/**
 * Best-effort capture of JVM/OS/CPU environment and system load. Every {@code /proc} read is
 * guarded so a missing file yields {@code null} rather than throwing: provenance must never be the
 * reason a benchmark run fails.
 */
public final class EnvInfo {

  private EnvInfo() {}

  public static Meta.Jvm jvm() {
    return new Meta.Jvm(
        System.getProperty("java.version"),
        System.getProperty("java.vm.name"),
        Runtime.getRuntime().maxMemory(),
        Runtime.getRuntime().availableProcessors(),
        cmdline());
  }

  public static Meta.Os os() {
    return new Meta.Os(
        System.getProperty("os.name"),
        System.getProperty("os.version"),
        System.getProperty("os.arch"));
  }

  /** Best-effort CPU model from {@code /proc/cpuinfo}; {@code null} elsewhere. */
  public static String cpuModel() {
    try {
      for (var line : Files.readAllLines(Path.of("/proc/cpuinfo"))) {
        if (line.startsWith("model name")) {
          int ix = line.indexOf(':');
          if (ix >= 0) {
            return line.substring(ix + 1).trim();
          }
        }
      }
    } catch (Exception e) {
      // Best effort.
    }
    return null;
  }

  /** Point-in-time system load averages from {@code /proc/loadavg}; {@code null} elsewhere. */
  public static Meta.Cpu.LoadAvg loadAvg() {
    try {
      var parts = Files.readString(Path.of("/proc/loadavg")).trim().split("\\s+");
      if (parts.length >= 3) {
        return new Meta.Cpu.LoadAvg(
            Double.parseDouble(parts[0]), Double.parseDouble(parts[1]), Double.parseDouble(parts[2]));
      }
    } catch (Exception e) {
      // Best effort.
    }
    return null;
  }

  /** The JVM command line (including flags) from {@code /proc/self/cmdline}; best effort. */
  private static String cmdline() {
    try {
      var raw = new String(Files.readAllBytes(Path.of("/proc/self/cmdline")), StandardCharsets.UTF_8);
      var trimmed = raw.replace('\0', ' ').trim();
      if (!trimmed.isEmpty()) {
        return trimmed;
      }
    } catch (Exception e) {
      // Fall through to the MXBean.
    }
    return String.join(" ", ManagementFactory.getRuntimeMXBean().getInputArguments());
  }
}