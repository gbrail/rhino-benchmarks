package org.brail.rhinobenchmarks;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.ImplementationVersion;

/**
 * Identifies the Rhino actually being run: the jar that supplies {@code org.mozilla.javascript.
* Context}, its size and modification time, {@code Context.VERSION}, and an optional caller-supplied
 * revision string. This automates the "disassemble the runfiles jar to see which Rhino you have"
 * pitfall by recording the fingerprint in every run's JSON.
 */
public final class RhinoProvenance {

  private RhinoProvenance() {}

  /**
   * Capture Rhino provenance.
   *
   * @param revision caller-supplied revision label (e.g. a git commit), or {@code null}
   */
  public static Meta.Rhino capture(String revision) {
    String version = ImplementationVersion.get();
    String jarPath = null;
    long size = 0;
    long lastModified = 0;
    try {
      var codeSource = Context.class.getProtectionDomain().getCodeSource();
      if (codeSource != null) {
        URL location = codeSource.getLocation();
        if (location != null && "file".equals(location.getProtocol())) {
          Path jar = Path.of(location.toURI());
          jarPath = jar.toString();
          size = Files.size(jar);
          lastModified = Files.getLastModifiedTime(jar).toMillis();
        } else if (location != null) {
          jarPath = location.toString();
        }
      }
    } catch (Exception e) {
      // Best-effort provenance; never fail a run over it.
    }
    return new Meta.Rhino(version, jarPath, size, lastModified, revision);
  }
}