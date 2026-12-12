package com.vijay.mall.update;

import java.time.Instant;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.stereotype.Component;

/** The release this server was built as, from {@code META-INF/build-info.properties}. A build without the release script is {@code 0.0.0-dev}. */
@Component
public class AppVersion {
  static final String DEV = "0.0.0-dev";
  private final String version;
  private final Instant builtAt;

  /** Reads the build information; an IDE run without it counts as a development build. */
  public AppVersion(ObjectProvider<BuildProperties> build) {
    BuildProperties b = build.getIfAvailable();
    String v = b == null ? null : b.get("release");
    this.version = v == null || v.isBlank() ? DEV : v.trim();
    this.builtAt = b == null ? null : b.getTime();
  }

  /** For example {@code 1.2.0}. */
  public String version() { return version; }

  /** When it was built, or null when unknown. */
  public Instant builtAt() { return builtAt; }

  /**
   * Compares two dotted versions by number (1.10.0 is newer than 1.9.0). Missing parts count as 0 and anything after a {@code -} is ignored.
   * @return negative, zero or positive as {@code a} is older than, the same as or newer than {@code b}
   */
  public static int compare(String a, String b) {
    long[] x = parts(a);
    long[] y = parts(b);
    for (int i = 0; i < Math.max(x.length, y.length); i++) {
      int c = Long.compare(i < x.length ? x[i] : 0, i < y.length ? y[i] : 0);
      if (c != 0) return c;
    }
    return 0;
  }

  private static long[] parts(String v) {
    String core = v.split("-", 2)[0];
    String[] p = core.split("\\.");
    long[] out = new long[p.length];
    for (int i = 0; i < p.length; i++) out[i] = p[i].matches("\\d{1,9}") ? Long.parseLong(p[i]) : 0;
    return out;
  }
}
