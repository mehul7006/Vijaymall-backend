package com.vijay.mall.update;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What a release says about its installer. It travels as {@code update.json}: {@code {"payload": base64(JSON), "signature": base64}}, signed on
 * the build PC with the private key whose public half is inside this program. The installer runs with full rights on the shop's PCs, so a
 * release that is not signed with that key is never downloaded, let alone run, even if someone gets into the GitHub account.
 *
 * @param version the release, digits and dots
 * @param file name of the installer in the release
 * @param size its size in bytes
 * @param sha256 its SHA-256, lower-case hex
 * @param notes what changed, plain text for the admin
 */
public record UpdateManifest(String version, String file, long size, String sha256, String notes) {
  private static final long MAX_SIZE = 2_000_000_000L;

  /** A release that cannot be trusted or read; the message can be shown to the admin. */
  public static class Invalid extends Exception {
    private static final long serialVersionUID = 1L;

    /** Creates it with a plain explanation. */
    public Invalid(String message) { super(message); }
  }

  /**
   * Checks the signature and reads the content.
   * @throws Invalid when it is not signed with {@code key} or a field makes no sense
   */
  public static UpdateManifest read(String updateJson, PublicKey key, JsonMapper json) throws Invalid {
    try {
      JsonNode n = json.readTree(updateJson);
      byte[] payload = Base64.getDecoder().decode(n.path("payload").asString(""));
      Signature s = Signature.getInstance("SHA256withRSA");
      s.initVerify(key);
      s.update(payload);
      if (payload.length == 0 || !s.verify(Base64.getDecoder().decode(n.path("signature").asString("")))) {
        throw new Invalid("The release is not signed by the maker of this program, so it was refused.");
      }
      JsonNode p = json.readTree(new String(payload, StandardCharsets.UTF_8));
      UpdateManifest m = new UpdateManifest(p.path("version").asString(""), p.path("file").asString(""), p.path("size").asLong(0),
          p.path("sha256").asString(""), p.path("notes").asString(""));
      // the names become part of an address and of nothing else, but a signed mistake should still not travel further
      if (!m.version.matches("\\d{1,6}(\\.\\d{1,6}){1,3}") || !m.file.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,120}\\.exe") || m.size <= 0 || m.size > MAX_SIZE
          || !m.sha256.matches("[0-9a-f]{64}")) {
        throw new Invalid("The release file update.json is not complete.");
      }
      return m;
    } catch (JacksonException | IllegalArgumentException | GeneralSecurityException e) {
      throw new Invalid("The release file update.json could not be read.");
    }
  }

  /** Reads an RSA public key from PEM text. */
  public static PublicKey publicKey(String pem) {
    try {
      byte[] der = Base64.getMimeDecoder().decode(pem.replaceAll("-----[A-Z ]+-----", ""));
      return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("update-public-key.pem is not a public key", e);
    }
  }
}
