package org.brail.rhinobenchmarks.test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.brail.rhinobenchmarks.EnvInfo;
import org.brail.rhinobenchmarks.RhinoProvenance;
import org.junit.jupiter.api.Test;

/**
 * Provenance capture must never throw (it runs inside every benchmark invocation) and must resolve
 * the Rhino jar actually on the classpath.
 */
class ProvenanceTest {

  @Test
  void envInfoCaptureNeverThrows() {
    assertDoesNotThrow(
        () -> {
          var jvm = EnvInfo.jvm();
          assertNotNull(jvm);
          assertNotNull(jvm.javaVersion());
          assertNotNull(jvm.vmName());
          assertTrue(jvm.maxMemoryBytes() > 0);
          assertTrue(jvm.availableProcessors() > 0);
          assertNotNull(jvm.cmdline());

          var os = EnvInfo.os();
          assertNotNull(os);
          assertNotNull(os.name());

          // cpuModel and loadAvg are Linux-specific; must not throw even if null elsewhere.
          EnvInfo.cpuModel();
          EnvInfo.loadAvg();
        });
  }

  @Test
  void rhinoProvenanceResolvesOwnJar() {
    var rhino = RhinoProvenance.capture("test-revision");
    assertNotNull(rhino);
    // ImplementationVersion.get() always returns something ("Rhino ..." or "Rhino Snapshot").
    assertNotNull(rhino.version());
    // The jar supplying Context.class is on the classpath, so it must resolve to a file path.
    assertNotNull(rhino.jarPath());
    assertTrue(rhino.jarSizeBytes() >= 0);
    assertTrue(rhino.jarLastModified() >= 0);
    assertEquals("test-revision", rhino.revision());
  }

  @Test
  void rhinoProvenanceAllowsNullRevision() {
    var rhino = RhinoProvenance.capture(null);
    assertNotNull(rhino.version());
    assertEquals(null, rhino.revision());
  }
}