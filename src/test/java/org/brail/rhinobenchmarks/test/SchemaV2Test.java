package org.brail.rhinobenchmarks.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import org.brail.rhinobenchmarks.BenchmarkDriver;
import org.brail.rhinobenchmarks.Canary;
import org.brail.rhinobenchmarks.EnvInfo;
import org.brail.rhinobenchmarks.Meta;
import org.brail.rhinobenchmarks.Quality;
import org.brail.rhinobenchmarks.RhinoProvenance;
import org.junit.jupiter.api.Test;

/**
 * JSON schema behavior: v2 round-trips losslessly, v1 documents still deserialize (with the new
 * fields defaulting), and a real end-to-end driver run produces a well-formed v2 document.
 */
class SchemaV2Test {

  private static ObjectMapper lenientMapper() {
    var mapper = new ObjectMapper();
    mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    return mapper;
  }

  @Test
  void v2RoundTripPreservesFields() throws Exception {
    var mapper = new ObjectMapper();
    var q =
        new Quality(true, 100, 2, 0.02, 0.01, 1, 0.02, true, null, 1.0, new Quality.Gc(1, 5));
    var r =
        new BenchmarkDriver.Result(
            "x", 10, 1000, 5.0, 1000, 1100, 1200, 1300, 0, List.of(1000L, 1001L), q);
    var meta =
        new Meta(
            "ts",
            "hv",
            List.of("arg1"),
            new Meta.Jvm("jv", "vm", 1L, 2, "cmd"),
            new Meta.Os("n", "v", "a"),
            new Meta.Cpu(
                "m", new Meta.Cpu.LoadAvg(1, 2, 3), new Meta.Cpu.LoadAvg(4, 5, 6)),
            new Meta.Rhino("rv", "/p", 10, 20, "rev"),
            new Meta.Canary(100, 101, 1.01));
    var doc = new BenchmarkDriver.Results(2, "run", meta, List.of(r));

    var json = mapper.writeValueAsString(doc);
    var back = lenientMapper().readValue(json, BenchmarkDriver.Results.class);

    assertEquals(2, back.schemaVersion());
    assertEquals("run", back.name());
    assertEquals("ts", back.meta().timestamp());
    assertEquals("/p", back.meta().rhino().jarPath());
    assertEquals(1.0, back.meta().cpu().loadAvgBefore().m1(), 1e-9);
    assertEquals(6.0, back.meta().cpu().loadAvgAfter().m15(), 1e-9);
    assertEquals(1, back.results().size());
    var br = back.results().get(0);
    assertEquals("x", br.name());
    assertEquals(0, br.round());
    assertEquals(1000, br.median());
    assertEquals(List.of(1000L, 1001L), br.timesNs());
    assertNotNull(br.quality());
    assertEquals(1, br.quality().gc().collections());
    assertEquals(5, br.quality().gc().millis());
  }

  @Test
  void v1DocumentStillDeserializes() throws Exception {
    String v1 =
        """
        {"name":"old","results":[{"name":"b","iterations":5,"average":100,"averageScore":50.0,\
        "median":100,"p90":100,"p95":100,"max":100}]}""";
    var back = lenientMapper().readValue(v1, BenchmarkDriver.Results.class);
    assertEquals(0, back.schemaVersion()); // absent => v1
    assertNull(back.meta());
    assertEquals("old", back.name());
    assertEquals(1, back.results().size());
    var r = back.results().get(0);
    assertEquals("b", r.name());
    assertEquals(100, r.median());
    assertEquals(0, r.round()); // missing => default
    assertNull(r.quality()); // missing => null
  }

  @Test
  void endToEndDriverRunProducesV2() throws Exception {
    var driver = new BenchmarkDriver();
    driver.loadFile("simple-hash-map", "./simple/hash-map.js");
    var cfg =
        new BenchmarkDriver.MeasurementConfig(
            Duration.ZERO, Duration.ofSeconds(1), Duration.ofSeconds(1), 2, 4, 2, false,
            Duration.ofSeconds(1));
    driver.runOne("simple-hash-map", cfg);

    var results = driver.results();
    assertEquals(2, results.size(), "expected one result per round");
    assertEquals(0, results.get(0).round());
    assertEquals(1, results.get(1).round());
    for (var r : results) {
      assertEquals("simple-hash-map", r.name());
      assertTrue(r.iterations() >= 1);
      assertFalse(r.timesNs().isEmpty(), "raw times must be retained");
      assertNotNull(r.quality(), "quality must be populated");
    }

    // Assemble meta the way Main does, then round-trip the whole document.
    var canary = new Canary();
    long cs = canary.measure();
    long ce = canary.measure();
    var meta =
        new Meta(
            OffsetDateTime.now().toString(),
            "test",
            List.of("e2e"),
            EnvInfo.jvm(),
            EnvInfo.os(),
            new Meta.Cpu(EnvInfo.cpuModel(), EnvInfo.loadAvg(), EnvInfo.loadAvg()),
            RhinoProvenance.capture("e2e-rev"),
            new Meta.Canary(cs, ce, cs > 0 ? (double) ce / cs : 0));
    var doc = new BenchmarkDriver.Results(2, "e2e", meta, results);

    var mapper = new ObjectMapper();
    var back = lenientMapper().readValue(mapper.writeValueAsString(doc), BenchmarkDriver.Results.class);
    assertEquals(2, back.schemaVersion());
    assertEquals(2, back.results().size());
    assertNotNull(back.meta().rhino().jarPath());
    assertFalse(back.meta().rhino().jarPath().isEmpty());
    assertEquals("e2e-rev", back.meta().rhino().revision());
  }
}