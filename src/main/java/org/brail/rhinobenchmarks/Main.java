package org.brail.rhinobenchmarks;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine;

@CommandLine.Command(
    name = "rhino-benchmark",
    mixinStandardHelpOptions = true,
    version = "0.0.1",
    description =
        "Run the Rhino benchmark suite. Measurement profiles preset -w/-t/--min-iters/--rounds:"
            + " quick (default: w=15 t=5 min-iters=10 rounds=1), steady (w=60 t=60 min-iters=30),"
            + " protocol (rounds=3 w=30 t=20 min-iters=20). Explicit flags always override the profile.")
public class Main implements Callable<Integer> {
  /** JSON schema version emitted by this harness. */
  static final int SCHEMA_VERSION = 2;

  /** Harness version label. Build-time stamping is a future enhancement; 'dev' is the fallback. */
  static final String HARNESS_VERSION = "dev";

  private static final int MIN_WARMUP = 5;
  private static final int DEFAULT_MAX_WINDOW_MULT = 4;
  private static final double DEFAULT_TARGET_WINDOW = 1.0;

  @CommandLine.Option(names = {"--name"}, description = "A name to put on the output")
  private String runName;

  @CommandLine.Option(names = {"-f", "--file"}, description = "Run just this single file")
  private String testFileName;

  @CommandLine.Option(names = {"-1", "--test"}, description = "Run the single test with the specified name")
  private String singleTest;

  @CommandLine.Option(names = {"-n", "--dry-run"}, description = "Just dry run each benchmark")
  private boolean dryRun;

  @CommandLine.Option(names = {"-j", "--json"}, description = "Output JSON results to this file")
  private String jsonOutput;

  @CommandLine.Option(
      names = {"-w", "--warmup"},
      description = "Maximum warmup time in seconds (default comes from --profile)")
  private Integer maxWarmup;

  @CommandLine.Option(
      names = {"-t", "--run-time"},
      description = "Timed-window length in seconds (default comes from --profile)")
  private Integer runTime;

  @CommandLine.Option(names = {"-l", "--list-tests"}, description = "List all the tests and then exit")
  private boolean listTests;

  @CommandLine.Option(
      names = {"--revision"},
      description = "Revision label stamped into the output (e.g. the Rhino git commit under test)")
  private String revision;

  @CommandLine.Option(
      names = {"--rounds"},
      description = "Independent measurement rounds per benchmark (default comes from --profile)")
  private Integer roundsOpt;

  @CommandLine.Option(
      names = {"--min-iters"},
      description = "Minimum iterations per accepted window; 0 disables (default comes from --profile)")
  private Integer minItersOpt;

  @CommandLine.Option(
      names = {"--max-window-mult"},
      description = "Extended-window cap as a multiple of -t (default 4)")
  private Integer maxWindowMultOpt;

  @CommandLine.Option(
      names = {"--expand-targets"},
      description =
          "Expand benchmarks whose script exposes targets() into one result per target"
              + " (e.g. WSL's individual tests). Off by default; the whole workload is warmed up"
              + " once, then each target gets its own --target-window.")
  private boolean expandTargets;

  @CommandLine.Option(
      names = {"--target-window"},
      description = "Per-target timed-window length in seconds when expanding targets (default 1)")
  private Double targetWindowSecs;

  @CommandLine.Option(
      names = {"--canary-only"},
      description = "Run just the machine-health canary probe and exit")
  private boolean canaryOnly;

  @CommandLine.Option(
      names = {"--profile"},
      description = "Measurement profile: quick (default), steady, or protocol")
  private String profile;

  /** The raw arguments as invoked, captured for the output's commandLine provenance. */
  private List<String> argv = List.of();

  @Override
  public Integer call() throws IOException {
    // The canary probe is Rhino-free, so it runs before any benchmark loading.
    if (canaryOnly) {
      return runCanaryOnly();
    }

    var driver = new BenchmarkDriver();
    try {
      if (testFileName != null) {
        driver.loadFile(testFileName, testFileName);
      } else {
        StandardBenchmarks.load(driver);
      }
    } catch (BenchmarkException | IOException e) {
      System.out.println("Can't load benchmarks: " + e);
      return 2;
    }

    if (listTests) {
      driver.testNames().stream().sorted().forEach(System.out::println);
      return 0;
    }

    BenchmarkDriver.MeasurementConfig cfg = resolveConfig();
    if (cfg == null) {
      return 2;
    }

    // A measurement run happens unless this is a pure dry run with no single test selected.
    boolean measurement = singleTest != null || !dryRun;
    Meta.Cpu.LoadAvg loadBefore = EnvInfo.loadAvg();
    Canary canary = measurement ? new Canary() : null;
    long canaryStart = 0;
    long canaryEnd = 0;

    try {
      if (canary != null) {
        canaryStart = canary.measure();
      }
      if (singleTest != null) {
        driver.runOne(singleTest, cfg);
      } else if (dryRun) {
        driver.dryRunAll();
      } else {
        driver.runAll(cfg);
      }
    } catch (BenchmarkException | IOException e) {
      System.out.println("Can't load benchmarks: " + e);
      return 2;
    }

    if (canary != null) {
      canaryEnd = canary.measure();
    }
    Meta.Cpu.LoadAvg loadAfter = EnvInfo.loadAvg();
    Meta meta = buildMeta(loadBefore, loadAfter, canaryStart, canaryEnd);

    if (jsonOutput != null) {
      var results = new BenchmarkDriver.Results(SCHEMA_VERSION, runName, meta, driver.results());
      var mapper = new ObjectMapper();
      Files.writeString(Path.of(jsonOutput), mapper.writeValueAsString(results));
    }

    driver.summarizeResults(System.out);
    return 0;
  }

  /** Resolve the measurement config from the profile preset plus explicit flag overrides. */
  private BenchmarkDriver.MeasurementConfig resolveConfig() {
    int w;
    int t;
    int minIters;
    int rounds;
    String p = profile != null ? profile : "quick";
    switch (p) {
      case "quick" -> {
        w = 15;
        t = 5;
        minIters = 10;
        rounds = 1;
      }
      case "steady" -> {
        w = 60;
        t = 60;
        minIters = 30;
        rounds = 1;
      }
      case "protocol" -> {
        w = 30;
        t = 20;
        minIters = 20;
        rounds = 3;
      }
      default -> {
        System.out.println("Unknown profile \"" + p + "\" (expected quick, steady, or protocol)");
        return null;
      }
    }
    // Explicit flags always win over the profile preset.
    if (maxWarmup != null) {
      w = maxWarmup;
    }
    if (runTime != null) {
      t = runTime;
    }
    if (minItersOpt != null) {
      minIters = minItersOpt;
    }
    if (roundsOpt != null) {
      rounds = roundsOpt;
    }
    int maxWindowMult = maxWindowMultOpt != null ? maxWindowMultOpt : DEFAULT_MAX_WINDOW_MULT;
    double twSecs = targetWindowSecs != null ? targetWindowSecs : DEFAULT_TARGET_WINDOW;

    Duration windowDuration = Duration.ofSeconds(Math.max(1, t));
    Duration targetWindow = Duration.ofMillis(Math.max(1, (long) (twSecs * 1000)));
    return new BenchmarkDriver.MeasurementConfig(
        Duration.ofSeconds(MIN_WARMUP),
        Duration.ofSeconds(Math.max(MIN_WARMUP, w)),
        windowDuration,
        minIters,
        Math.max(1, maxWindowMult),
        Math.max(1, rounds),
        expandTargets,
        targetWindow);
  }

  private Meta buildMeta(
      Meta.Cpu.LoadAvg loadBefore,
      Meta.Cpu.LoadAvg loadAfter,
      long canaryStart,
      long canaryEnd) {
    var cpu = new Meta.Cpu(EnvInfo.cpuModel(), loadBefore, loadAfter);
    var rhino = RhinoProvenance.capture(revision);
    double drift = canaryStart > 0 ? (double) canaryEnd / (double) canaryStart : 0.0;
    var canaryInfo = new Meta.Canary(canaryStart, canaryEnd, drift);
    return new Meta(
        OffsetDateTime.now().toString(),
        HARNESS_VERSION,
        argv,
        EnvInfo.jvm(),
        EnvInfo.os(),
        cpu,
        rhino,
        canaryInfo);
  }

  private int runCanaryOnly() {
    var canary = new Canary();
    System.out.println("canary calibrated iterations: " + canary.iterations());
    long first = 0;
    long last = 0;
    for (int i = 0; i < 5; i++) {
      long ns = canary.measure();
      if (i == 0) {
        first = ns;
      }
      last = ns;
      System.out.printf("  measure %d: %.1f ms%n", i + 1, ns / 1_000_000.0);
    }
    double drift = first > 0 ? (double) last / (double) first : 0.0;
    System.out.printf("canary drift (last/first): %.3f%n", drift);
    return 0;
  }

  public static void main(String... args) {
    var main = new Main();
    main.argv = List.of(args);
    int exitCode = new CommandLine(main).execute(args);
    System.exit(exitCode);
  }
}