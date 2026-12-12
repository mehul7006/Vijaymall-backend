import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Release signing, run with the plain JDK (no build needed):
 *   java SignRelease.java genkey <private.pem> <public.pem>            once, ever
 *   java SignRelease.java csharp <public.pem> <UpdateKey.cs>          the public key for the desktop program
 *   java SignRelease.java sign <private.pem> <Setup.exe> <version> <notes.txt> <update.json>
 * Shop PCs only install what this key signed. Lose the private key and no shop can be updated automatically again; leak it and anyone can
 * run programs on them. It never belongs in a repository.
 */
public class SignRelease {
  public static void main(String[] a) throws Exception {
    if (a.length == 3 && a[0].equals("genkey")) genkey(Path.of(a[1]), Path.of(a[2]));
    else if (a.length == 6 && a[0].equals("sign")) sign(Path.of(a[1]), Path.of(a[2]), a[3], Path.of(a[4]), Path.of(a[5]));
    else if (a.length == 3 && a[0].equals("csharp")) csharp(Path.of(a[1]), Path.of(a[2]));
    else { System.err.println("usage: genkey <private> <public> | csharp <public> <UpdateKey.cs> | sign <private> <setup.exe> <version> <notes> <update.json>"); System.exit(2); }
  }

  static void genkey(Path priv, Path pub) throws Exception {
    if (Files.exists(priv)) throw new IllegalStateException(priv + " already exists: it is never overwritten");
    KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
    g.initialize(3072);
    KeyPair k = g.generateKeyPair();
    Files.createDirectories(priv.toAbsolutePath().getParent());
    Files.writeString(priv, pem("PRIVATE KEY", k.getPrivate().getEncoded()));
    Files.writeString(pub, pem("PUBLIC KEY", k.getPublic().getEncoded()));
    System.out.println("Private key: " + priv + "  (keep a backup in a safe place)");
  }

  /** The public key as C# source, in the XML form .NET Framework reads. */
  static void csharp(Path pub, Path out) throws Exception {
    byte[] der = Base64.getMimeDecoder().decode(Files.readString(pub).replaceAll("-----[A-Z ]+-----", ""));
    var k = (java.security.interfaces.RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new java.security.spec.X509EncodedKeySpec(der));
    Files.writeString(out, "// Made by build-desktop.ps1 from update-public-key.pem. Do not edit.\nnamespace VijaySuperMall\n{\n  static class UpdateKey\n  {\n"
        + "    public const string Xml = \"<RSAKeyValue><Modulus>" + unsigned(k.getModulus()) + "</Modulus><Exponent>" + unsigned(k.getPublicExponent())
        + "</Exponent></RSAKeyValue>\";\n  }\n}\n");
  }

  static String unsigned(java.math.BigInteger n) {
    byte[] b = n.toByteArray();
    return Base64.getEncoder().encodeToString(b[0] == 0 && b.length > 1 ? java.util.Arrays.copyOfRange(b, 1, b.length) : b);
  }

  static String pem(String kind, byte[] der) {
    return "-----BEGIN " + kind + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(der) + "\n-----END " + kind + "-----\n";
  }

  static void sign(Path priv, Path setup, String version, Path notes, Path out) throws Exception {
    byte[] der = Base64.getMimeDecoder().decode(Files.readString(priv).replaceAll("-----[A-Z ]+-----", ""));
    PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
    MessageDigest sha = MessageDigest.getInstance("SHA-256");
    try (InputStream in = new DigestInputStream(Files.newInputStream(setup), sha)) { in.transferTo(java.io.OutputStream.nullOutputStream()); }
    String text = Files.exists(notes) ? Files.readString(notes).strip() : "";
    byte[] payload = ("{\"version\":" + q(version) + ",\"file\":" + q(setup.getFileName().toString()) + ",\"size\":" + Files.size(setup)
        + ",\"sha256\":" + q(HexFormat.of().formatHex(sha.digest())) + ",\"notes\":" + q(text) + "}").getBytes(StandardCharsets.UTF_8);
    Signature s = Signature.getInstance("SHA256withRSA");
    s.initSign(key);
    s.update(payload);
    Base64.Encoder b = Base64.getEncoder();
    Files.writeString(out, "{\"payload\":\"" + b.encodeToString(payload) + "\",\"signature\":\"" + b.encodeToString(s.sign()) + "\"}\n");
    System.out.println("Signed " + out);
  }

  /** A JSON string. */
  static String q(String s) {
    StringBuilder b = new StringBuilder("\"");
    for (char c : s.toCharArray()) {
      if (c == '"' || c == '\\') b.append('\\').append(c);
      else if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
      else b.append(c);
    }
    return b.append('"').toString();
  }
}
