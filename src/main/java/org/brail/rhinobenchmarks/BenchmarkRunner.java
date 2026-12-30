package org.brail.rhinobenchmarks;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import org.mozilla.javascript.Callable;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.ContextFactory;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.LambdaFunction;
import org.mozilla.javascript.NativeArray;
import org.mozilla.javascript.NativeConsole;
import org.mozilla.javascript.NativePromise;
import org.mozilla.javascript.ScriptRuntime;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;
import org.mozilla.javascript.VarScope;

public class BenchmarkRunner {
  private static final ContextFactory CONTEXT_FACTORY = new BenchmarkContextFactory();

  private final List<String> files;

  @SuppressWarnings("unused")
  public static volatile Object blackhole;

  private static final int WARMUP_BATCH = 5;
  private static final int MAX_RERUNS = 5;
  // 100 milliseconds
  private static final long QUICK_BENCHMARK = 100 * 1000000;

  private record RunArgs(VarScope scope, Scriptable thisObj, Callable run) {}

  /** A named run-target exposed by a multi-target benchmark script (e.g. one WSL test). */
  record Target(String name, Callable run) {}

  /**
   * One measurement produced by {@link #run}. {@code targetName} is {@code null} for a normal
   * (monolithic) benchmark; otherwise it names the sub-target measured, which the driver reports as
   * {@code <benchmark>/<targetName>}.
   */
  public record NamedMeasurement(String targetName, int round, Measurement measurement) {}

  /**
   * The result of one benchmark round: the accepted (or final) window's raw per-iteration
   * nanosecond times plus the measurement quality record describing how they were produced.
   */
  public record Measurement(List<Long> times, Quality quality) {}

  /** Statistics collected during the warmup phase. */
  record WarmupStats(
      boolean succeeded, long millis, int batches, double finalCV, double batchDrift) {}

  private BenchmarkRunner(List<String> files) {
    this.files = files;
  }

  public static BenchmarkRunner load(Path path) throws BenchmarkException, IOException {
    return load(List.of(path.toString()));
  }

  public static BenchmarkRunner load(List<String> fileNames)
      throws BenchmarkException, IOException {
    var names = fileNames.stream().map(BenchmarkRunner::resourceName).toList();
    for (var n : names) {
      if (BenchmarkRunner.class.getClassLoader().getResource(n) == null) {
        throw new IOException("Not found: " + n);
      }
    }
    return new BenchmarkRunner(names);
  }

  /** Convert a file name like "./SunSpider/3d-cube.js" into a classpath resource name. */
  private static String resourceName(String fileName) {
    return Path.of(fileName).normalize().toString().replace('\\', '/');
  }

  private static void loadFile(Context cx, VarScope scope, String name) throws IOException {
    try (var in = BenchmarkRunner.class.getClassLoader().getResourceAsStream(name)) {
      if (in == null) {
        throw new IOException("Not found: " + name);
      }
      Reader rdr;
      if (name.endsWith(".z")) {
        Inflater inflater = new Inflater();
        rdr = new InputStreamReader(new InflaterInputStream(in, inflater), StandardCharsets.UTF_8);
      } else {
        rdr = new InputStreamReader(in, StandardCharsets.UTF_8);
      }
      cx.evaluateReader(scope, rdr, Path.of(name).getFileName().toString(), 1, null);
    }
  }

  private RunArgs initialize(Context cx) throws BenchmarkException, IOException {
    var scope = makeScope(cx);
    for (var p : files) {
      loadFile(cx, scope, p);
    }

    Object benchmarkObj = ScriptableObject.getProperty(scope, "Benchmark");
    if (!(benchmarkObj instanceof Function cons)) {
      throw new BenchmarkException("Script did not create \"Benchmark\" object");
    }
    Object benchmark = cons.construct(cx, scope, ScriptRuntime.emptyArgs);
    if (!(benchmark instanceof Scriptable bo)) {
      throw new BenchmarkException("Benchmark constructor didn't construct");
    }
    Function runFunc;
    Object runObj = ScriptableObject.getProperty(bo, "runIteration");
    if (runObj instanceof Function f) {
      runFunc = f;
    } else {
      runObj = ScriptableObject.getProperty(bo, "run");
      if (runObj instanceof Function f) {
        runFunc = f;
      } else {
        throw new BenchmarkException(
            "Benchmark object did not have a \"runIteration\" or a \"run\" method but " + runObj);
      }
    }

    return new RunArgs(scope, bo, runFunc);
  }

  private static VarScope makeScope(Context cx) {
    var scope = cx.initStandardObjects();
    NativeConsole.init(
        scope,
        false,
        (NativeConsole.ConsolePrinter)
            (cx1, scope1, level, args, stack) -> {
              if (args.length == 1) {
                System.out.println(args[0].toString());
              } else {
                System.out.println(
                    String.join(", ", Stream.of(args).map(Object::toString).toArray(String[]::new)));
              }
            });
    Performance.init(cx, scope);
    setRandom(scope);
    return scope;
  }

  /** Replace "math.random" with a generator with a constant seed. */
  private static void setRandom(VarScope scope) {
    Object mathObj = ScriptableObject.getProperty(scope, "Math");
    assert mathObj instanceof Scriptable;
    Scriptable math = (Scriptable) mathObj;
    var rand = new Random(0);
    var randomFunc = new LambdaFunction(scope, 1, (lcx, ls, lthis, largs) -> rand.nextDouble());
    ScriptableObject.defineProperty(math, "random", randomFunc, 0);
  }

  public long dryRun() throws IOException, BenchmarkException {
    try (var cx = CONTEXT_FACTORY.enterContext()) {
      var a = initialize(cx);
      return runOnce(cx, a);
    }
  }

  /**
   * Measure this benchmark according to {@code cfg}.
   *
   * <p>If the script exposes {@code targets()} and {@code cfg.expandTargets()} is set, this is a
   * <b>multi-target</b> measurement: the whole workload is warmed up once (a shared warmup, since
   * the targets exercise common machinery), then each target gets its own short timed window. One
   * {@link NamedMeasurement} is returned per target (round 0). Otherwise this is a normal
   * measurement: {@code cfg.rounds()} independent rounds, each a fresh warmup plus a timed window,
   * one {@link NamedMeasurement} per round with a {@code null} target name.
   */
  public List<NamedMeasurement> run(BenchmarkDriver.MeasurementConfig cfg)
      throws IOException, BenchmarkException {
    try (var cx = CONTEXT_FACTORY.enterContext()) {
      var a = initialize(cx);
      List<Target> targets = discoverTargets(cx, a);
      var out = new ArrayList<NamedMeasurement>();
      if (cfg.expandTargets() && !targets.isEmpty()) {
        WarmupStats warmup = warmUp(cx, a, cfg.warmupMin(), cfg.warmupMax());
        Duration targetMaxWindow = cfg.targetWindow().multipliedBy(cfg.maxWindowMult());
        for (Target t : targets) {
          var tArgs = new RunArgs(a.scope(), a.thisObj(), t.run());
          Measurement m =
              measureWindow(
                  cx, tArgs, cfg.targetWindow(), cfg.minIters(), targetMaxWindow, warmup);
          out.add(new NamedMeasurement(t.name(), 0, m));
        }
      } else {
        Duration maxWindow = cfg.windowDuration().multipliedBy(cfg.maxWindowMult());
        for (int round = 0; round < cfg.rounds(); round++) {
          WarmupStats warmup = warmUp(cx, a, cfg.warmupMin(), cfg.warmupMax());
          Measurement m =
              measureWindow(cx, a, cfg.windowDuration(), cfg.minIters(), maxWindow, warmup);
          out.add(new NamedMeasurement(null, round, m));
        }
      }
      return out;
    }
  }

  /**
   * If the benchmark script exposes a {@code targets()} method returning an array of
   * {@code {name, run}} objects, enumerate them. Returns an empty list otherwise (the common case),
   * so callers fall back to monolithic measurement. Never throws: a broken or absent {@code
   * targets()} just means "no targets".
   */
  private static List<Target> discoverTargets(Context cx, RunArgs a) {
    Object targetsObj = ScriptableObject.getProperty(a.thisObj(), "targets");
    if (!(targetsObj instanceof Function f)) {
      return List.of();
    }
    Object result;
    try {
      result = f.call(cx, a.scope(), a.thisObj(), ScriptRuntime.emptyArgs);
    } catch (RuntimeException e) {
      return List.of();
    }
    if (!(result instanceof NativeArray na)) {
      return List.of();
    }
    var targets = new ArrayList<Target>();
    for (int i = 0; i < na.size(); i++) {
      Object elem = na.get(i);
      if (!(elem instanceof Scriptable e)) {
        continue;
      }
      Object nameObj = ScriptableObject.getProperty(e, "name");
      Object runObj = ScriptableObject.getProperty(e, "run");
      if (nameObj instanceof String name && runObj instanceof Callable run) {
        targets.add(new Target(name, run));
      }
    }
    return targets;
  }

  /**
   * Run timed windows for one run-target until a window is stable (or the retry cap is reached),
   * extending a stable window that is short on iterations. Returns the raw times plus quality.
   */
  private Measurement measureWindow(
      Context cx,
      RunArgs a,
      Duration windowDuration,
      int minIters,
      Duration maxWindow,
      WarmupStats warmup) {
    List<Long> times = null;
    int windows = 0;
    Quality.Gc gcBefore = null;
    Quality.Gc gcAfter = null;
    for (int i = 0; i < MAX_RERUNS; i++) {
      gcBefore = sampleGc();
      long windowStart = System.currentTimeMillis();
      times = new ArrayList<>();
      long end = windowStart + windowDuration.toMillis();
      while (System.currentTimeMillis() < end) {
        times.add(runOnce(cx, a));
      }
      windows = i + 1;
      double cv = Utils.calculateVariance(times);
      if (cv <= MeasurementPolicy.GOOD_VARIANCE) {
        // Stable window. If short on iterations, extend it (up to maxWindow) to satisfy the
        // min-iters gate; the data is kept either way and quality records the outcome.
        if (minIters > 0 && times.size() < minIters) {
          long extendEnd = windowStart + maxWindow.toMillis();
          while (times.size() < minIters && System.currentTimeMillis() < extendEnd) {
            times.add(runOnce(cx, a));
          }
        }
        gcAfter = sampleGc();
        break;
      }
      if (i < (MAX_RERUNS - 1)) {
        System.out.printf("Re-running because variance is %.2f\n", cv);
      }
    }
    if (gcAfter == null) {
      // Exhausted the retries without a stable window; keep the last window's data.
      gcAfter = sampleGc();
      System.out.printf("WARNING: Too much variance: %.2f\n", Utils.calculateVariance(times));
    }
    Quality quality = buildQuality(warmup, times, minIters, windows, gcBefore, gcAfter);
    return new Measurement(times, quality);
  }

  private static Quality buildQuality(
      WarmupStats warmup,
      List<Long> times,
      int minIters,
      int windows,
      Quality.Gc before,
      Quality.Gc after) {
    Quality wq = MeasurementPolicy.evaluate(times, minIters, windows);
    long collections = Math.max(0, after.collections() - before.collections());
    long gcMillis = Math.max(0, after.millis() - before.millis());
    return new Quality(
        warmup.succeeded(),
        warmup.millis(),
        warmup.batches(),
        warmup.finalCV(),
        warmup.batchDrift(),
        wq.windows(),
        wq.finalCV(),
        wq.accepted(),
        wq.rejectReason(),
        wq.trendRatio(),
        new Quality.Gc(collections, gcMillis));
  }

  /** Cumulative GC collections/time across all collectors; deltas are taken around a window. */
  private static Quality.Gc sampleGc() {
    long collections = 0;
    long millis = 0;
    for (var bean : ManagementFactory.getGarbageCollectorMXBeans()) {
      long c = bean.getCollectionCount();
      long t = bean.getCollectionTime();
      if (c >= 0) {
        collections += c;
      }
      if (t >= 0) {
        millis += t;
      }
    }
    return new Quality.Gc(collections, millis);
  }

  private long runOnce(Context cx, RunArgs r) {
    long nanoStart = System.nanoTime();
    Object result = r.run.call(cx, r.scope, r.thisObj, ScriptRuntime.emptyArgs);
    long nanoEnd = System.nanoTime();
    if (result instanceof NativePromise p) {
      waitForPromise(cx, r, p);
      nanoEnd = System.nanoTime();
    }
    blackhole = result;
    return nanoEnd - nanoStart;
  }

  private void waitForPromise(Context cx, RunArgs r, NativePromise p) {
    var wrapper = new PromiseWrapper(p);
    var resolved = new AtomicBoolean();
    wrapper.then(
        cx,
        r.scope,
        (lcx, ls, v) -> resolved.set(true),
        (lcx, ls, e) -> {
          throw new RuntimeException("Unexpected promise rejection: " + e);
        });
    cx.processMicrotasks();
    if (!resolved.get()) {
      System.out.println("WARNING: Promise was never resolved");
    }
  }

  private WarmupStats warmUp(Context cx, RunArgs r, Duration warmupMin, Duration warmupMax) {
    long start = System.currentTimeMillis();
    long endMin = start + warmupMin.toMillis();
    long end = start + warmupMax.toMillis();
    List<Long> previousBatch = null;
    int batches = 0;
    double finalCV = 0;
    double batchDrift = 0;
    boolean succeeded = false;

    long firstTime = runOnce(cx, r);
    int warmupBatch = WARMUP_BATCH;
    // Larger batches for faster benchmarks
    if (firstTime < QUICK_BENCHMARK) {
      warmupBatch *= 10;
    }
    while (System.currentTimeMillis() < end) {
      var batch = new ArrayList<Long>(warmupBatch);
      for (int j = 0; j < warmupBatch; j++) {
        batch.add(runOnce(cx, r));
      }
      batches++;
      double batchVariance = Utils.calculateVariance(batch);
      finalCV = batchVariance;
      if (previousBatch != null) {
        double avg = Utils.average(batch);
        double lastAvg = Utils.average(previousBatch);
        batchDrift = lastAvg == 0 ? 0 : Math.abs(avg - lastAvg) / lastAvg;
      }
      if (batchVariance <= MeasurementPolicy.GOOD_VARIANCE
          && previousBatch != null
          && System.currentTimeMillis() > endMin
          && batchDrift <= MeasurementPolicy.GOOD_VARIANCE) {
        // This batch and the last are stable and close: we are likely warmed up.
        succeeded = true;
        break;
      }
      previousBatch = batch;
    }
    if (!succeeded) {
      System.out.printf(
          "Never got to <%.2f in %d seconds\n",
          MeasurementPolicy.GOOD_VARIANCE, warmupMax.toSeconds());
    }
    long millis = System.currentTimeMillis() - start;
    return new WarmupStats(succeeded, millis, batches, finalCV, batchDrift);
  }

  private static class BenchmarkContextFactory extends ContextFactory {
    @Override
    protected void onContextCreated(Context cx) {
      cx.setLanguageVersion(Context.VERSION_ECMASCRIPT);
      // cx.setGeneratingDebug(true);
      // cx.setInterpretedMode(false);
      super.onContextCreated(cx);
    }
  }
}