import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

/**
 * Dumps every entry in the BCAS JCEKS keystore: count, alias names, and the key
 * material itself.
 *
 * keytool can list aliases but has no option to print a SecretKeyEntry's bytes,
 * which is why this exists. Every BCAS key - PUBLIC, PRIVATE, SECRET, KEK - is
 * stored as a SecretKeyEntry holding raw bytes, so one loop covers all of them.
 *
 * RUN
 *   java KeyStoreDump.java                 - aliases + fingerprints (safe to share)
 *   java KeyStoreDump.java -full           - also prints the real key material
 *
 * CAUTION: -full prints private and secret keys in clear text. Use it only on a
 * test keystore, and do not paste that output into tickets, email or chat.
 */
public class KeyStoreDump {

    // ---- edit these two to match application.properties ----
    static final String KEYSTORE_PATH =
            "C:\\BCAS_SEC\\new\\LocalServer_Application\\src\\main\\resources\\keyStore\\bcas.jceks";
    static final String KEYSTORE_PASSWORD = "bcasKeyStorePassword";
    // --------------------------------------------------------

    public static void main(String[] args) throws Exception {
        boolean full = args.length > 0 && args[0].equalsIgnoreCase("-full");
        char[] pw = KEYSTORE_PASSWORD.toCharArray();

        System.out.println("=================================================================");
        System.out.println("  BCAS KEYSTORE DUMP");
        System.out.println("=================================================================");
        System.out.println("  File : " + Paths.get(KEYSTORE_PATH).toAbsolutePath());

        if (!Files.exists(Paths.get(KEYSTORE_PATH))) {
            System.out.println("  *** FILE NOT FOUND ***");
            System.out.println("  Check the path matches bcas.keystore.path in application.properties.");
            return;
        }
        if (Files.isDirectory(Paths.get(KEYSTORE_PATH))) {
            System.out.println("  *** THIS IS A FOLDER, NOT THE .jceks FILE ***");
            return;
        }
        System.out.println("  Size : " + Files.size(Paths.get(KEYSTORE_PATH)) + " bytes");

        KeyStore ks = KeyStore.getInstance("JCEKS");
        try (InputStream in = Files.newInputStream(Paths.get(KEYSTORE_PATH))) {
            ks.load(in, pw);
        }

        List<String> aliases = new ArrayList<>(Collections.list(ks.aliases()));
        Collections.sort(aliases);

        System.out.println("  TOTAL ENTRIES : " + aliases.size());
        System.out.println("=================================================================");
        System.out.println();

        int n = 0;
        for (String alias : aliases) {
            n++;
            System.out.println("  [" + n + "] " + alias);

            // alias format: source_vendorcode_keytype_keyversion
            String[] p = alias.split("_");
            if (p.length >= 4) {
                String keyVersion = p[p.length - 1];
                String keyType = p[p.length - 2];
                String vendorCode = p[p.length - 3];
                StringBuilder src = new StringBuilder();
                for (int i = 0; i < p.length - 3; i++) {
                    if (i > 0) src.append('_');
                    src.append(p[i]);
                }
                System.out.println("       source=" + src + "  vendor=" + vendorCode
                        + "  type=" + keyType + "  version=" + keyVersion);
            }

            KeyStore.Entry e = ks.getEntry(alias, new KeyStore.PasswordProtection(pw));
            if (e instanceof KeyStore.SecretKeyEntry) {
                byte[] raw = ((KeyStore.SecretKeyEntry) e).getSecretKey().getEncoded();
                String b64 = Base64.getEncoder().encodeToString(raw);
                System.out.println("       bytes=" + raw.length
                        + "  base64Chars=" + b64.length()
                        + "  sha256=" + fingerprint(b64));
                if (full) {
                    System.out.println("       key=" + b64);
                }
            } else {
                System.out.println("       (not a SecretKeyEntry: "
                        + (e == null ? "null" : e.getClass().getSimpleName()) + ")");
            }
            System.out.println();
        }

        System.out.println("=================================================================");
        System.out.println("  " + aliases.size() + " entries listed");
        if (!full) {
            System.out.println("  Run with  -full  to print the actual key material.");
        }
        System.out.println("=================================================================");
    }

    static String fingerprint(String material) throws Exception {
        byte[] h = MessageDigest.getInstance("SHA-256").digest(material.getBytes("UTF-8"));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) sb.append(String.format("%02x", h[i]));
        return sb.toString();
    }
}
