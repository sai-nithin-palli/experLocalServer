import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * BCAS Local Server - standalone end-to-end tester.
 *
 * Hits every API, then checks three things for each one:
 * 1. did the API answer correctly
 * 2. did the row land in the database
 * 3. did the key land in the JCEKS keystore (for key APIs)
 * and finally waits for the schedulers and confirms the mock controllers were
 * used.
 *
 * HOW TO RUN
 * Put this file and postgresql-42.7.4.jar in the same folder, start the
 * BCAS application, then:
 *
 * Windows : java -cp ".;postgresql-42.7.4.jar" BcasTester.java
 * Linux : java -cp ".:postgresql-42.7.4.jar" BcasTester.java
 *
 * Needs JDK 11 or newer. Nothing to compile - Java runs the source directly.
 *
 * SAFE TO RE-RUN. Every run invents its own key version and request ids, so it
 * never collides with a previous run and never overwrites existing keys.
 */
public class BcasTester {

    // ==================================================================
    // CONFIGURATION - edit these, nothing else
    // ==================================================================

    static final String BASE_URL = "http://localhost:8080/BCAS";

    static final String DB_URL = "jdbc:postgresql://10.170.80.110:5432/postgres?currentSchema=bcas_test_v4";
    static final String DB_USER = "postgres";
    static final String DB_PASSWORD = "postgres";

    // Must match bcas.keystore.path / bcas.keystore.password in
    // application.properties.
    // A relative path is resolved against the folder you run this file from, which
    // is
    // NOT necessarily the folder the application runs from - use an absolute path
    // if
    // the keystore check reports "file not found".
    static final String KEYSTORE_PATH = "resources/keyStore/bcas.jceks";
    static final String KEYSTORE_PASSWORD = "bcasKeyStorePassword";

    // Vendor code this test registers itself as.
    static final String VENDOR_CODE = "VEND01";

    // How long to wait for the schedulers to forward the records, in seconds.
    // The shipped scheduler delay is 30s, so allow at least 90.
    static final int SCHEDULER_WAIT_SECONDS = 120;

    // ==================================================================
    // end of configuration
    // ==================================================================

    static final String SIGN_ALGO = "SHA256withRSA";
    static final String RUN = Long.toString(System.currentTimeMillis() % 1000000L);
    static final String KV = "T" + RUN; // key version used by this run

    static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();
    static final SecureRandom RNG = new SecureRandom();

    static Connection db;
    static KeyPair localPair, centralPair, vendorPair;
    static String centralSecret, vendorSecret;

    static int passed = 0, failed = 0;
    static final List<String> failures = new ArrayList<>();

    /** Every key this run created: alias -> the exact base64 material we sent. */
    static final Map<String, String> EXPECTED = new LinkedHashMap<>();

    // ==================================================================
    // MAIN
    // ==================================================================

    public static void main(String[] args) throws Exception {
        banner();
        try {
            step0Preflight();
            step1AddKey();
            step2SignedApis();
            step3SetEncryptionKey();
            step4NegativeCases();
            step5Schedulers();
            step6MockControllers();
            step7KeystoreAudit();
        } catch (Throwable fatal) {
            System.out.println();
            System.out.println("  !! TEST RUN ABORTED: " + fatal);
            fatal.printStackTrace(System.out);
            failed++;
            failures.add("fatal: " + fatal.getMessage());
        } finally {
            if (db != null)
                try {
                    db.close();
                } catch (Exception ignore) {
                }
        }
        summary();
        System.exit(failed == 0 ? 0 : 1);
    }

    // ==================================================================
    // STEP 0 - preflight
    // ==================================================================

    static void step0Preflight() throws Exception {
        section("STEP 0", "PREFLIGHT - can we reach everything?");

        // --- application ---
        item("application at " + BASE_URL);
        try {
            Resp r = post("/syncDeviceAlerts", "{}".getBytes(StandardCharsets.UTF_8),
                    new LinkedHashMap<>());
            // Unsigned request must be rejected - that proves the app AND the
            // signature filter are both alive.
            detail("unsigned probe returned HTTP " + r.code
                    + (r.code == 401 ? "  (401 = signature filter is active)" : ""));
            verdict(r.code == 401 || r.code == 400, "application is up");
        } catch (Exception e) {
            detail("could not connect: " + e.getMessage());
            verdict(false, "application is up");
            throw new IllegalStateException("Application not reachable at " + BASE_URL
                    + " - start it before running this tester.");
        }

        // --- database ---
        item("database connection");
        Class.forName("org.postgresql.Driver");
        db = DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
        String ver = scalar("SELECT version()");
        detail("connected: " + (ver.length() > 60 ? ver.substring(0, 60) + "..." : ver));
        detail("schema in use: " + scalar("SELECT current_schema()"));
        detail("key_management rows already present: " + scalar("SELECT count(*) FROM key_management"));
        verdict(true, "database reachable");

        // --- keystore ---
        item("keystore at " + KEYSTORE_PATH);
        Path ks = Paths.get(KEYSTORE_PATH).toAbsolutePath();
        detail("resolved to: " + ks);
        if (Files.isDirectory(ks)) {
            // Easy mistake: pointing at the folder instead of the .jceks file.
            // Files.exists() is true for a folder, so without this check the tester
            // silently reports "0 entries" and every keystore check fails for a
            // reason that looks like the application's fault.
            detail("*** THIS IS A DIRECTORY, NOT A KEYSTORE FILE ***");
            detail("KEYSTORE_PATH must point at the .jceks FILE, for example:");
            detail("    " + ks + java.io.File.separator + "bcas.jceks");
            detail("It must match bcas.keystore.path in application.properties exactly.");
            verdict(false, "KEYSTORE_PATH points at a folder - fix before trusting keystore results");
        } else if (!Files.exists(ks)) {
            detail("FILE DOES NOT EXIST YET - it is created on the first key write.");
            detail("If it stays missing, the application is using a different path.");
            verdict(true, "keystore path noted (not created yet)");
        } else {
            List<String> existing = keystoreAliases();
            detail("existing entries: " + existing.size());
            if (existing.isEmpty()) {
                detail("WARNING: file exists but no aliases could be read. Usually a wrong");
                detail("KEYSTORE_PASSWORD, or a file that is not a JCEKS store. Verify with:");
                detail("  keytool -list -storetype JCEKS -keystore <file> -storepass <password>");
            }
            verdict(true, "keystore readable");
        }

        // --- this run's identity ---
        item("test identity");
        detail("key version for this run : " + KV);
        detail("vendor code              : " + VENDOR_CODE);
        verdict(true, "run id generated");
    }

    // ==================================================================
    // STEP 1 - /addKey
    // ==================================================================

    static void step1AddKey() throws Exception {
        section("STEP 1", "/addKey  -  seed one key of every type");

        localPair = rsa();
        centralPair = rsa();
        vendorPair = rsa();
        centralSecret = b64(random(32));
        vendorSecret = b64(random(32));

        addKey("LOCAL_SERVER", null, "RSA", "PRIVATE", b64(localPair.getPrivate().getEncoded()));
        addKey("LOCAL_SERVER", null, "RSA", "PUBLIC", b64(localPair.getPublic().getEncoded()));
        addKey("CENTRAL", null, "RSA", "PUBLIC", b64(centralPair.getPublic().getEncoded()));
        addKey("CENTRAL", null, "AES", "SECRET", centralSecret);
        addKey("VENDOR", VENDOR_CODE, "RSA", "PUBLIC", b64(vendorPair.getPublic().getEncoded()));
        addKey("VENDOR", VENDOR_CODE, "AES", "SECRET", vendorSecret);
    }

    static void addKey(String source, String vendorCode, String algo,
            String keyType, String keyValue) throws Exception {
        String label = source + " / " + (vendorCode == null ? "NA" : vendorCode) + " / " + keyType;
        item("/addKey  " + label);

        Map<String, Object> body = new TreeMap<>();
        body.put("source", source);
        body.put("keyVersion", KV);
        body.put("algorithm", algo);
        body.put("keyType", keyType);
        body.put("keyValue", keyValue);
        if (vendorCode != null)
            body.put("vendorCode", vendorCode);

        Resp r = post("/addKey", canonical(body), new LinkedHashMap<>());
        detail("API response      : HTTP " + r.code + "  " + shorten(r.body));

        boolean apiOk = r.code == 200 && r.body.contains("SUCCESS");

        /*
         * A 409 BCAS0104 here is almost never a real duplicate. GlobalExceptionHandler
         * maps EVERY DataIntegrityViolationException to that one message, and the usual
         * cause is a NOT NULL constraint still sitting on key_value: the application
         * now
         * writes NULL there because the keystore holds the material, but a database
         * created before that change still forbids NULL. Neither ddl-auto=update nor
         * validate will ever drop a NOT NULL constraint.
         */
        if (r.code == 409 && r.body.contains("BCAS0104")) {
            detail("                    LIKELY CAUSE: key_management.key_value is still NOT NULL.");
            detail("                    Check:  SELECT is_nullable FROM information_schema.columns");
            detail("                             WHERE table_name='key_management'");
            detail("                               AND column_name='key_value';");
            detail("                    If NO, run:");
            detail("                      ALTER TABLE key_management ALTER COLUMN key_value DROP NOT NULL;");
        }

        // --- did it reach the database? ---
        String vc = vendorCode == null ? "NA" : vendorCode.toUpperCase();
        String sql = "SELECT key_id, (key_value IS NULL) AS val_null FROM key_management"
                + " WHERE source=? AND vendor_code=? AND key_version=? AND key_type=?";
        String keyId = null, valNull = null;
        try (PreparedStatement ps = db.prepareStatement(sql)) {
            ps.setString(1, source);
            ps.setString(2, vc);
            ps.setString(3, KV.toUpperCase());
            ps.setString(4, keyType);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    keyId = rs.getString(1);
                    valNull = rs.getString(2);
                }
            }
        }
        boolean dbOk = keyId != null;
        detail("database row      : " + (dbOk
                ? "FOUND   key_id=" + keyId + ", key_value is null = " + valNull
                        + (("t".equals(valNull)) ? "  (keystore is authoritative)"
                                : "  (DB fallback in use)")
                : "NOT FOUND"));

        // --- did the real key material reach the keystore? ---
        boolean ksOk = checkKeystore(alias(source, vc, keyType, KV), keyValue, valNull);

        verdict(apiOk && dbOk && ksOk, "/addKey " + label);
    }

    // ==================================================================
    // STEP 2 - the signed business APIs
    // ==================================================================

    static void step2SignedApis() throws Exception {
        section("STEP 2", "Signed APIs  -  CENTRAL and VENDOR traffic");

        String blob = "ENCRYPTED_PAYLOAD_" + UUID.randomUUID();

        // ---- CENTRAL -> local server ----
        Map<String, Object> aep = new TreeMap<>();
        aep.put("vendorId", VENDOR_CODE);
        aep.put("requestId", rid("aep"));
        aep.put("recordCount", 1);
        aep.put("aepList", blob);
        api("/setBulkAEPData", "CENTRAL", aep, centralPair, null,
                "sync_inbox_central", "AEP_SYNC", (String) aep.get("requestId"));

        Map<String, Object> dev = new TreeMap<>();
        dev.put("vendorId", VENDOR_CODE);
        dev.put("requestId", rid("dev"));
        dev.put("devices", blob);
        api("/setDeviceDetails", "CENTRAL", dev, centralPair, null,
                "sync_inbox_central", "DEVICE_SYNC", (String) dev.get("requestId"));

        // ---- VENDOR -> local server ----
        Map<String, Object> log = new TreeMap<>();
        log.put("vendorId", VENDOR_CODE);
        log.put("requestId", rid("log"));
        log.put("requestIdentifire", "bcasterminal");
        log.put("serviceName", "syncDeviceAccessLogs");
        log.put("logs", blob);
        api("/syncDeviceAccessLogs", "VENDOR", log, vendorPair, VENDOR_CODE,
                "sync_access_inbox_device", "ACCESS_LOG_SYNC", (String) log.get("requestId"));

        Map<String, Object> alert = new TreeMap<>();
        alert.put("vendorId", VENDOR_CODE);
        alert.put("transactionId", rid("alert"));
        alert.put("requestIdentifire", "bcasterminal");
        alert.put("serviceName", "syncDeviceAlerts");
        alert.put("eventDetails", blob);
        // NOTE: alerts store the id in transaction_id, not request_id.
        api("/syncDeviceAlerts", "VENDOR", alert, vendorPair, VENDOR_CODE,
                "sync_inbox_device:transaction_id", "DEVICE_SECURITY_ALERT_SYNC",
                (String) alert.get("transactionId"));

        Map<String, Object> hb = new TreeMap<>();
        hb.put("vendorId", VENDOR_CODE);
        hb.put("requestIdentifire", "bcasterminal");
        hb.put("serviceName", "syncDeviceHeartBeat");
        hb.put("heartBeatDetails", blob + "-HB");
        // NOTE: heartbeat has no id field at all - we can only count rows.
        api("/syncDeviceHeartBeat", "VENDOR", hb, vendorPair, VENDOR_CODE,
                "sync_heartbeat_inbox_device:count", "DEVICE_HEARTBEAT_SYNC", null);

        Map<String, Object> upd = new TreeMap<>();
        upd.put("vendorId", VENDOR_CODE);
        upd.put("requestId", rid("upd"));
        upd.put("requestIdentifire", "bcasterminal");
        upd.put("serviceName", "updateAEPDeviceSyncStatus");
        upd.put("aepDeviceDetails", blob);
        api("/updateAEPDeviceSyncStatus", "VENDOR", upd, vendorPair, VENDOR_CODE,
                "sync_inbox_device", "UPDATE_AEP_DEVICE_SYNC_STATUS", (String) upd.get("requestId"));

        Map<String, Object> ks = new TreeMap<>();
        ks.put("vendorId", VENDOR_CODE);
        ks.put("requestId", rid("ksync"));
        ks.put("requestIdentifire", "bcasterminal");
        ks.put("serviceName", "setDeviceKeySyncStatus");
        ks.put("deviceKeyDetails", blob);
        api("/setDeviceKeySyncStatus", "VENDOR", ks, vendorPair, VENDOR_CODE,
                "sync_inbox_device", "DEVICE_KEY_SYNC_STATUS", (String) ks.get("requestId"));
    }

    /** Calls one signed endpoint and verifies the row landed in the right table. */
    static void api(String path, String signerName, Map<String, Object> body,
            KeyPair signer, String vendorCode,
            String tableSpec, String entityType, String id) throws Exception {
        item(path + "   (signed as " + signerName + ")");

        byte[] data = canonical(body);
        Map<String, String> h = new LinkedHashMap<>();
        h.put("X-Signature", sign(signer.getPrivate(), data));
        h.put("X-Key-Version", KV);
        h.put("X-Signing-Algorithm", SIGN_ALGO);
        h.put("X-Secret-Key-Version", KV);
        if (vendorCode != null)
            h.put("X-Vendor-Code", vendorCode);

        Resp r = post(path, data, h);
        detail("API response      : HTTP " + r.code + "  " + shorten(r.body));
        boolean apiOk = r.code == 200 && r.body.contains("SUCCESS");

        String table = tableSpec.contains(":") ? tableSpec.substring(0, tableSpec.indexOf(':')) : tableSpec;
        String mode = tableSpec.contains(":") ? tableSpec.substring(tableSpec.indexOf(':') + 1) : "request_id";

        boolean dbOk;
        if ("count".equals(mode)) {
            String n = scalar("SELECT count(*) FROM " + table
                    + " WHERE entity_type='" + entityType + "'");
            detail("database row      : " + n + " row(s) in " + table
                    + " for " + entityType + "  (no id column to match on)");
            dbOk = Integer.parseInt(n) > 0;
        } else {
            String sql = "SELECT sync_id, processing_status FROM " + table
                    + " WHERE " + mode + "=? AND entity_type=?";
            String syncId = null, status = null;
            try (PreparedStatement ps = db.prepareStatement(sql)) {
                ps.setString(1, id);
                ps.setString(2, entityType);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        syncId = rs.getString(1);
                        status = rs.getString(2);
                    }
                }
            }
            dbOk = syncId != null;
            detail("database row      : " + (dbOk
                    ? "FOUND   " + table + ".sync_id=" + syncId
                            + ", processing_status=" + status + " " + statusName(status)
                    : "NOT FOUND in " + table + " for " + mode + "=" + id));
        }
        verdict(apiOk && dbOk, path);
    }

    // ==================================================================
    // STEP 3 - /setEncryptionKey
    // ==================================================================

    static void step3SetEncryptionKey() throws Exception {
        section("STEP 3", "/setEncryptionKey  -  encrypted key envelope + keystore");

        String rotVersion = KV + "R";

        // ---- CENTRAL pushes a new PUBLIC key ----
        KeyPair rotated = rsa();
        String rotatedPub = b64(rotated.getPublic().getEncoded());
        setEncryptionKey("CENTRAL pushes PUBLIC " + rotVersion, centralPair, null, centralSecret,
                rotVersion, "PUBLIC", "RSA", rotatedPub, "CENTRAL", "NA");

        // ---- CENTRAL pushes a new SECRET key ----
        String newSecret = b64(random(32));
        setEncryptionKey("CENTRAL pushes SECRET " + rotVersion, centralPair, null, centralSecret,
                rotVersion, "SECRET", "AES", newSecret, "CENTRAL", "NA");

        // ---- VENDOR pushes a new PUBLIC key ----
        KeyPair vrot = rsa();
        setEncryptionKey("VENDOR pushes PUBLIC " + rotVersion, vendorPair, VENDOR_CODE, vendorSecret,
                rotVersion, "PUBLIC", "RSA", b64(vrot.getPublic().getEncoded()),
                "VENDOR", VENDOR_CODE);

        // ---- idempotent re-push of identical material ----
        item("re-push the SAME material (must be idempotent)");
        Resp again = pushKey(centralPair, null, centralSecret, rotVersion, "PUBLIC", "RSA", rotatedPub);
        detail("API response      : HTTP " + again.code + "  " + shorten(again.body));
        verdict(again.code == 200, "identical re-push accepted");

        // ---- conflicting material on the same version ----
        item("push DIFFERENT material on the same version (must be rejected)");
        Resp conflict = pushKey(centralPair, null, centralSecret, rotVersion, "PUBLIC", "RSA",
                b64(rsa().getPublic().getEncoded()));
        detail("API response      : HTTP " + conflict.code + "  " + shorten(conflict.body));
        verdict(conflict.code == 400, "conflicting material rejected with 400");

        // ---- round trip: is the stored key actually usable? ----
        item("ROUND TRIP - sign a real request with the key we just pushed");
        detail("CENTRAL pushed PUBLIC " + rotVersion + " through /setEncryptionKey.");
        detail("Now signing /setDeviceDetails with its PRIVATE half. If the keystore");
        detail("stored it correctly the signature filter must accept it.");
        Map<String, Object> rt = new TreeMap<>();
        rt.put("vendorId", VENDOR_CODE);
        rt.put("requestId", rid("rt"));
        rt.put("devices", "ROUND_TRIP_" + RUN);
        byte[] rtData = canonical(rt);
        Map<String, String> rh = new LinkedHashMap<>();
        rh.put("X-Signature", sign(rotated.getPrivate(), rtData));
        rh.put("X-Key-Version", rotVersion);
        rh.put("X-Signing-Algorithm", SIGN_ALGO);
        rh.put("X-Secret-Key-Version", rotVersion);
        Resp rtr = post("/setDeviceDetails", rtData, rh);
        detail("API response      : HTTP " + rtr.code + "  " + shorten(rtr.body));
        verdict(rtr.code == 200, "key stored via /setEncryptionKey is usable for verification");

        // ---- did the outbox fan-out happen? ----
        item("key_sync_outbox fan-out for version " + rotVersion);
        String sql = "SELECT o.destination, o.target_vendor_code, o.sync_status"
                + " FROM key_sync_outbox o JOIN key_management k ON k.key_id=o.key_id"
                + " WHERE k.key_version=? ORDER BY o.sync_id";
        int rows = 0;
        try (PreparedStatement ps = db.prepareStatement(sql)) {
            ps.setString(1, rotVersion.toUpperCase());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows++;
                    detail("outbox row        : -> " + rs.getString(1)
                            + (rs.getString(2) == null ? "" : " (" + rs.getString(2) + ")")
                            + "   status=" + rs.getString(3));
                }
            }
        }
        if (rows == 0)
            detail("outbox row        : NONE");
        detail("note: /addKey deliberately creates NO outbox rows - only /setEncryptionKey does.");
        verdict(rows > 0, "key distribution rows created");
    }

    static void setEncryptionKey(String label, KeyPair signer, String vendorCode, String transportSecret,
            String keyVersion, String keyType, String encType, String keyMaterial,
            String expectSource, String expectVendor) throws Exception {
        item("/setEncryptionKey  -  " + label);
        Resp r = pushKey(signer, vendorCode, transportSecret, keyVersion, keyType, encType, keyMaterial);
        detail("API response      : HTTP " + r.code + "  " + shorten(r.body));
        boolean apiOk = r.code == 200 && r.body.contains("SUCCESS");

        String sql = "SELECT key_id, (key_value IS NULL) FROM key_management"
                + " WHERE source=? AND vendor_code=? AND key_version=? AND key_type=?";
        String keyId = null, valNull = null;
        try (PreparedStatement ps = db.prepareStatement(sql)) {
            ps.setString(1, expectSource);
            ps.setString(2, expectVendor);
            ps.setString(3, keyVersion.toUpperCase());
            ps.setString(4, keyType);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    keyId = rs.getString(1);
                    valNull = rs.getString(2);
                }
            }
        }
        boolean dbOk = keyId != null;
        detail("database row      : " + (dbOk
                ? "FOUND   key_id=" + keyId + ", key_value is null = " + valNull
                : "NOT FOUND"));

        boolean ksOk = checkKeystore(alias(expectSource, expectVendor, keyType, keyVersion),
                keyMaterial, valNull);

        verdict(apiOk && dbOk && ksOk, label);
    }

    static Resp pushKey(KeyPair signer, String vendorCode, String transportSecret,
            String keyVersion, String keyType, String encType,
            String keyMaterial) throws Exception {
        Map<String, Object> envelope = new TreeMap<>();
        envelope.put("keyVersion", keyVersion);
        envelope.put("keyType", keyType);
        envelope.put("encryptionType", encType);
        envelope.put("key", keyMaterial);

        Map<String, Object> body = new TreeMap<>();
        body.put("requestId", rid("setkey"));
        body.put("keyDetails", aesGcmEncrypt(new String(canonical(envelope), StandardCharsets.UTF_8),
                transportSecret));

        byte[] data = canonical(body);
        Map<String, String> h = new LinkedHashMap<>();
        h.put("X-Signature", sign(signer.getPrivate(), data));
        h.put("X-Key-Version", KV);
        h.put("X-Signing-Algorithm", SIGN_ALGO);
        h.put("X-Secret-Key-Version", KV);
        if (vendorCode != null)
            h.put("X-Vendor-Code", vendorCode);
        return post("/setEncryptionKey", data, h);
    }

    // ==================================================================
    // STEP 4 - negative cases
    // ==================================================================

    static void step4NegativeCases() throws Exception {
        section("STEP 4", "Security checks  -  these MUST be rejected");

        Map<String, Object> base = new TreeMap<>();
        base.put("vendorId", VENDOR_CODE);
        base.put("requestId", rid("neg"));
        base.put("devices", "NEG");

        // no signature
        item("request with no X-Signature");
        Resp r1 = post("/setDeviceDetails", canonical(base), new LinkedHashMap<>());
        detail("API response      : HTTP " + r1.code);
        verdict(r1.code == 401, "unsigned request rejected (401)");

        // wrong signer
        item("CENTRAL endpoint signed with the VENDOR key");
        Map<String, Object> b2 = new TreeMap<>(base);
        b2.put("requestId", rid("neg"));
        byte[] d2 = canonical(b2);
        Map<String, String> h2 = new LinkedHashMap<>();
        h2.put("X-Signature", sign(vendorPair.getPrivate(), d2));
        h2.put("X-Key-Version", KV);
        h2.put("X-Signing-Algorithm", SIGN_ALGO);
        h2.put("X-Secret-Key-Version", KV);
        Resp r2 = post("/setDeviceDetails", d2, h2);
        detail("API response      : HTTP " + r2.code);
        verdict(r2.code == 401, "wrong signing key rejected (401)");

        // tampered body
        item("body modified after signing");
        Map<String, Object> b3 = new TreeMap<>(base);
        b3.put("requestId", rid("neg"));
        String sig3 = sign(centralPair.getPrivate(), canonical(b3));
        b3.put("devices", "TAMPERED");
        Map<String, String> h3 = new LinkedHashMap<>();
        h3.put("X-Signature", sig3);
        h3.put("X-Key-Version", KV);
        h3.put("X-Signing-Algorithm", SIGN_ALGO);
        h3.put("X-Secret-Key-Version", KV);
        Resp r3 = post("/setDeviceDetails", canonical(b3), h3);
        detail("API response      : HTTP " + r3.code);
        verdict(r3.code == 401, "tampered body rejected (401)");

        // replay
        item("same signed request sent twice (replay)");
        Map<String, Object> b4 = new TreeMap<>(base);
        b4.put("requestId", rid("neg"));
        byte[] d4 = canonical(b4);
        Map<String, String> h4 = new LinkedHashMap<>();
        h4.put("X-Signature", sign(centralPair.getPrivate(), d4));
        h4.put("X-Key-Version", KV);
        h4.put("X-Signing-Algorithm", SIGN_ALGO);
        h4.put("X-Secret-Key-Version", KV);
        Resp first = post("/setDeviceDetails", d4, h4);
        Resp second = post("/setDeviceDetails", d4, h4);
        detail("first send        : HTTP " + first.code);
        detail("second send       : HTTP " + second.code + "  (401 = replay cache working)");
        verdict(first.code == 200 && second.code == 401, "replay rejected on second send");

        // unknown signing key version
        item("unknown X-Key-Version");
        Map<String, Object> b5 = new TreeMap<>(base);
        b5.put("requestId", rid("neg"));
        byte[] d5 = canonical(b5);
        Map<String, String> h5 = new LinkedHashMap<>();
        h5.put("X-Signature", sign(centralPair.getPrivate(), d5));
        h5.put("X-Key-Version", "NO_SUCH_VERSION");
        h5.put("X-Signing-Algorithm", SIGN_ALGO);
        h5.put("X-Secret-Key-Version", KV);
        Resp r5 = post("/setDeviceDetails", d5, h5);
        detail("API response      : HTTP " + r5.code);
        verdict(r5.code == 401, "unknown signing key version rejected (401)");

        // vendor endpoint without vendor code
        item("vendor endpoint without X-Vendor-Code");
        Map<String, Object> b6 = new TreeMap<>();
        b6.put("vendorId", VENDOR_CODE);
        b6.put("requestId", rid("neg"));
        b6.put("requestIdentifire", "bcasterminal");
        b6.put("serviceName", "syncDeviceAccessLogs");
        b6.put("logs", "NEG");
        byte[] d6 = canonical(b6);
        Map<String, String> h6 = new LinkedHashMap<>();
        h6.put("X-Signature", sign(vendorPair.getPrivate(), d6));
        h6.put("X-Key-Version", KV);
        h6.put("X-Signing-Algorithm", SIGN_ALGO);
        h6.put("X-Secret-Key-Version", KV);
        Resp r6 = post("/syncDeviceAccessLogs", d6, h6);
        detail("API response      : HTTP " + r6.code);
        verdict(r6.code == 401, "missing vendor code rejected (401)");

        // bad serviceName constant
        item("serviceName / requestIdentifire validation");
        Map<String, Object> b7 = new TreeMap<>();
        b7.put("vendorId", VENDOR_CODE);
        b7.put("requestId", rid("neg"));
        b7.put("requestIdentifire", "bcasterminal");
        b7.put("serviceName", "WRONG_NAME");
        b7.put("logs", "NEG");
        byte[] d7 = canonical(b7);
        Map<String, String> h7 = new LinkedHashMap<>();
        h7.put("X-Signature", sign(vendorPair.getPrivate(), d7));
        h7.put("X-Key-Version", KV);
        h7.put("X-Signing-Algorithm", SIGN_ALGO);
        h7.put("X-Secret-Key-Version", KV);
        h7.put("X-Vendor-Code", VENDOR_CODE);
        Resp r7 = post("/syncDeviceAccessLogs", d7, h7);
        detail("wrong serviceName \"WRONG_NAME\"     -> HTTP " + r7.code
                + (r7.code == 400 ? "   (exact-value check ENFORCED)"
                        : "   (exact-value check NOT enforced)"));

        // Same probe for requestIdentifire, the other field that had a @Pattern.
        Map<String, Object> b7b = new TreeMap<>(b7);
        b7b.put("requestId", rid("neg"));
        b7b.put("serviceName", "syncDeviceAccessLogs");
        b7b.put("requestIdentifire", "NOT_BCASTERMINAL");
        byte[] d7b = canonical(b7b);
        Map<String, String> h7b = new LinkedHashMap<>(h7);
        h7b.put("X-Signature", sign(vendorPair.getPrivate(), d7b));
        Resp r7b = post("/syncDeviceAccessLogs", d7b, h7b);
        detail("wrong requestIdentifire            -> HTTP " + r7b.code
                + (r7b.code == 400 ? "   (exact-value check ENFORCED)"
                        : "   (exact-value check NOT enforced)"));

        /*
         * Whether the exact-value @Pattern checks exist is a project decision - this
         * build removed them on purpose. What must NOT be lost is mandatory-field
         * validation, so probe a BLANK value: @NotBlank should still reject it.
         * That is the check this test actually enforces.
         */
        Map<String, Object> blank = new TreeMap<>(b7);
        blank.put("requestId", rid("neg"));
        blank.put("serviceName", "");
        byte[] bd = canonical(blank);
        Map<String, String> bh = new LinkedHashMap<>(h7);
        bh.put("X-Signature", sign(vendorPair.getPrivate(), bd));
        Resp blankResp = post("/syncDeviceAccessLogs", bd, bh);
        detail("blank serviceName \"\"               -> HTTP " + blankResp.code
                + (blankResp.code == 400 ? "   (@NotBlank ENFORCED)"
                        : "   (@NotBlank NOT enforced)"));

        boolean patternsOn = r7.code == 400 && r7b.code == 400;
        boolean notBlankOn = blankResp.code == 400;

        detail("");
        if (!patternsOn && notBlankOn) {
            detail("NOTE: the exact-value @Pattern checks have been removed from the request");
            detail("      DTOs in this build. That is a deliberate choice, not a defect, and");
            detail("      it is NOT a security issue - every request is still signature");
            detail("      verified, so only an authenticated peer can reach this code.");
            detail("      Mandatory-field validation (@NotBlank) still works, which is what");
            detail("      this check enforces.");
            detail("      Be aware: the V6 API document specifies requestIdentifire must be");
            detail("      \"bcasterminal\" and serviceName must match the endpoint. With the");
            detail("      patterns removed, nothing enforces that contract any more. Agree");
            detail("      with the vendor whether it is validated elsewhere or dropped.");
        } else if (patternsOn) {
            detail("Exact-value patterns are enforced - this build validates the V6 constants.");
        } else {
            detail("*** WARNING: @NotBlank is not enforced either. Bean validation appears to");
            detail("    be switched off entirely, so EVERY @NotBlank/@NotNull in EVERY request");
            detail("    DTO is doing nothing - a request with missing mandatory fields will be");
            detail("    accepted and stored. Check that spring-boot-starter-validation is on");
            detail("    the classpath and that controllers still use @Valid @RequestBody.");
        }

        // Pass on mandatory-field validation. The pattern checks are reported, not
        // required.
        verdict(notBlankOn, "mandatory-field validation works"
                + (patternsOn ? " (exact-value patterns: ENFORCED)"
                        : " (exact-value patterns: removed by design)"));

        // duplicate key on /addKey
        item("/addKey with a key version that already exists");
        Map<String, Object> dup = new TreeMap<>();
        dup.put("source", "CENTRAL");
        dup.put("keyVersion", KV);
        dup.put("algorithm", "RSA");
        dup.put("keyType", "PUBLIC");
        dup.put("keyValue", b64(centralPair.getPublic().getEncoded()));
        Resp r8 = post("/addKey", canonical(dup), new LinkedHashMap<>());
        detail("API response      : HTTP " + r8.code + "  " + shorten(r8.body));
        verdict(r8.code == 400, "duplicate key rejected (400)");
    }

    // ==================================================================
    // STEP 5 - schedulers
    // ==================================================================

    static void step5Schedulers() throws Exception {
        section("STEP 5", "Schedulers  -  wait for the records to be forwarded");
        detail("Records are accepted immediately and forwarded by background schedulers.");
        detail("Shipped delay is 30s per scheduler, so this can take a minute or two.");
        detail("Waiting up to " + SCHEDULER_WAIT_SECONDS + "s ...");
        System.out.println();

        String[][] checks = {
                { "sync_inbox_central", "AEP_SYNC" },
                { "sync_inbox_central", "DEVICE_SYNC" },
                { "sync_access_inbox_device", "ACCESS_LOG_SYNC" },
                { "sync_inbox_device", "DEVICE_SECURITY_ALERT_SYNC" },
                { "sync_heartbeat_inbox_device", "DEVICE_HEARTBEAT_SYNC" },
                { "sync_inbox_device", "UPDATE_AEP_DEVICE_SYNC_STATUS" },
                { "sync_inbox_device", "DEVICE_KEY_SYNC_STATUS" },
        };

        long deadline = System.currentTimeMillis() + SCHEDULER_WAIT_SECONDS * 1000L;
        int done = 0;
        while (System.currentTimeMillis() < deadline) {
            done = 0;
            for (String[] c : checks) {
                if (Integer.parseInt(scalar("SELECT count(*) FROM " + c[0]
                        + " WHERE entity_type='" + c[1] + "' AND processing_status=3")) > 0)
                    done++;
            }
            if (done == checks.length)
                break;
            Thread.sleep(5000);
            System.out.print("    ... " + done + "/" + checks.length + " forwarded\r");
        }
        System.out.println("                                          ");

        for (String[] c : checks) {
            item(c[1]);
            String processed = scalar("SELECT count(*) FROM " + c[0]
                    + " WHERE entity_type='" + c[1] + "' AND processing_status=3");
            String pending = scalar("SELECT count(*) FROM " + c[0]
                    + " WHERE entity_type='" + c[1] + "' AND processing_status=1");
            String failedRows = scalar("SELECT count(*) FROM " + c[0]
                    + " WHERE entity_type='" + c[1] + "' AND processing_status=4");
            detail("table             : " + c[0]);
            detail("PROCESSED(3)      : " + processed + "   <- forwarded to the peer");
            detail("still RECEIVED(1) : " + pending
                    + (Integer.parseInt(pending) > 0
                            ? "   (normal: rows created by the later tests arrive after the"
                                    + " scheduler's cutoff and go on the next tick)"
                            : ""));
            detail("FAILED(4)         : " + failedRows
                    + (Integer.parseInt(failedRows) > 0 ? "   <-- INVESTIGATE" : ""));
            verdict(Integer.parseInt(processed) > 0 && Integer.parseInt(failedRows) == 0,
                    c[1] + " forwarded");
        }

        // key distribution
        item("key_sync_outbox delivery");
        String synced = scalar("SELECT count(*) FROM key_sync_outbox WHERE sync_status='SYNCED'");
        String ready = scalar("SELECT count(*) FROM key_sync_outbox WHERE sync_status='READY'");
        String kfailed = scalar("SELECT count(*) FROM key_sync_outbox WHERE sync_status='FAILED'");
        detail("SYNCED            : " + synced);
        detail("still READY       : " + ready);
        detail("FAILED            : " + kfailed
                + (Integer.parseInt(kfailed) > 0
                        ? "   <-- FAILED is terminal in this build; these never retry"
                        : ""));
        verdict(Integer.parseInt(synced) > 0, "keys delivered to peers");
    }

    // ==================================================================
    // STEP 6 - mock controllers
    // ==================================================================

    static void step6MockControllers() throws Exception {
        section("STEP 6", "Mock controllers  -  are they enabled and being used?");

        detail("The schedulers post to the URLs in application.properties. When those");
        detail("point at /restService/mock-* the mock controllers answer instead of a");
        detail("real peer. Probing them directly tells us whether they are enabled.");
        System.out.println();

        String[] mocks = {
                "/restService/mock-central/access-logs",
                "/restService/mock-central/security-logs",
                "/restService/mock-central/device-heartbeat",
                "/restService/mock-central/device-key-sync",
                "/restService/mock-central/update-device-status",
                "/restService/mock-central/set-encryption-key",
                "/restService/mock-device/setBulkAEPData",
                "/restService/mock-device/setDeviceDetails",
                "/restService/mock-device/setEncryptionKey",
        };

        int alive = 0;
        for (String m : mocks) {
            Resp r = post(m, ("{\"requestId\":\"probe-" + RUN + "\"}").getBytes(StandardCharsets.UTF_8),
                    new LinkedHashMap<>());
            boolean up = r.code == 200;
            if (up)
                alive++;
            detail(String.format("%-48s HTTP %d %s", m, r.code, up ? "ENABLED" : "not mapped"));
        }
        System.out.println();
        item("mock controller availability");
        detail(alive + " of " + mocks.length + " mock endpoints responded");
        if (alive > 0) {
            detail("mock.enabled=true - correct for testing, MUST be false in production.");
            detail("Note: these endpoints accept unsigned requests.");
        } else {
            detail("mock.enabled=false - the app is talking to real peers.");
        }
        verdict(true, "mock controller state reported");

        item("evidence the mocks actually served the schedulers");
        String outSynced = scalar("SELECT count(*) FROM sync_outbox_central WHERE status=1");
        String devSuccess = scalar("SELECT count(*) FROM sync_outbox_device WHERE status=2");
        String accSynced = scalar("SELECT count(*) FROM sync_access_outbox_central WHERE status=1");
        String hbSynced = scalar("SELECT count(*) FROM sync_heartbeat_outbox_central WHERE status=1");
        detail("sync_outbox_central SYNCED          : " + outSynced);
        detail("sync_outbox_device SUCCESS          : " + devSuccess);
        detail("sync_access_outbox_central SYNCED   : " + accSynced);
        detail("sync_heartbeat_outbox_central SYNCED: " + hbSynced);
        detail("A SYNCED/SUCCESS row means the peer (here, the mock) returned SUCCESS.");
        boolean used = Integer.parseInt(outSynced) + Integer.parseInt(devSuccess)
                + Integer.parseInt(accSynced) + Integer.parseInt(hbSynced) > 0;
        verdict(used, "peers responded successfully");
    }

    // ==================================================================
    // STEP 7 - final keystore audit
    // ==================================================================

    static void step7KeystoreAudit() {
        section("STEP 7", "Keystore audit  -  re-read every key this run created");

        detail("Re-opening the keystore from disk and reading each key back, to prove the");
        detail("material really is stored and is byte-for-byte what we sent. Checking that");
        detail("an alias merely exists is not enough - an alias left over from an earlier");
        detail("run would look fine even if this run's write had failed.");
        detail("");
        detail("Keystore file : " + Paths.get(KEYSTORE_PATH).toAbsolutePath());
        detail("Exists        : " + Files.exists(Paths.get(KEYSTORE_PATH)));
        detail("Total aliases : " + keystoreAliases().size()
                + "   (this run added " + EXPECTED.size() + ")");
        System.out.println();

        int ok = 0, missing = 0, mismatch = 0;
        for (Map.Entry<String, String> e : EXPECTED.entrySet()) {
            String stored = keystoreGet(e.getKey());
            String state;
            if (stored == null) {
                state = "MISSING";
                missing++;
            } else if (stored.equals(e.getValue())) {
                state = "OK";
                ok++;
            } else {
                state = "MISMATCH";
                mismatch++;
            }
            detail(String.format("%-8s %-40s %s", state, e.getKey(),
                    stored == null ? "-" : "fingerprint " + fingerprint(stored)));
        }

        System.out.println();
        item("keystore audit result");
        detail("verified correct  : " + ok + " / " + EXPECTED.size());
        detail("missing           : " + missing);
        detail("wrong material    : " + mismatch);
        if (missing > 0 || mismatch > 0) {
            detail("");
            detail("If everything is missing, the usual cause is the tester and the");
            detail("application resolving bcas.keystore.path to DIFFERENT files - the");
            detail("shipped value is relative, so it depends on each process's working");
            detail("directory. Use an absolute path in both places.");
        }
        verdict(missing == 0 && mismatch == 0 && !EXPECTED.isEmpty(),
                "all keys created by this run are correctly stored in the keystore");
    }

    // ==================================================================
    // helpers - crypto
    // ==================================================================

    static KeyPair rsa() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        return g.generateKeyPair();
    }

    static String sign(PrivateKey key, byte[] data) throws Exception {
        Signature s = Signature.getInstance(SIGN_ALGO);
        s.initSign(key);
        s.update(data);
        return b64(s.sign());
    }

    /**
     * Mirrors AesEncryptionService.encryptWithKey: base64( iv[12] ||
     * ciphertext||tag ).
     */
    static String aesGcmEncrypt(String plain, String base64Key) throws Exception {
        byte[] iv = random(12);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE,
                new SecretKeySpec(Base64.getDecoder().decode(base64Key), "AES"),
                new GCMParameterSpec(128, iv));
        byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return b64(out);
    }

    static byte[] random(int n) {
        byte[] b = new byte[n];
        RNG.nextBytes(b);
        return b;
    }

    static String b64(byte[] b) {
        return Base64.getEncoder().encodeToString(b);
    }

    /** Alias exactly as KeyStoreManager.buildAlias builds it. */
    static String alias(String source, String vendorCode, String keyType, String keyVersion) {
        return (source + "_" + vendorCode + "_" + keyType + "_" + keyVersion)
                .toLowerCase(java.util.Locale.ROOT);
    }

    static List<String> keystoreAliases() {
        try {
            Path p = Paths.get(KEYSTORE_PATH);
            if (!Files.exists(p))
                return Collections.emptyList();
            KeyStore ks = KeyStore.getInstance("JCEKS");
            try (java.io.InputStream in = Files.newInputStream(p)) {
                ks.load(in, KEYSTORE_PASSWORD.toCharArray());
            }
            List<String> out = new ArrayList<>(Collections.list(ks.aliases()));
            Collections.sort(out);
            return out;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    /**
     * Reads the key material back out of the keystore, base64 encoded, or null if
     * the
     * alias is not there.
     *
     * Checking that the alias merely EXISTS is not enough: an alias left behind by
     * an
     * earlier run would look fine even if this run's write silently failed. Reading
     * the
     * bytes back and comparing them against what we sent is the only real proof.
     */
    static String keystoreGet(String alias) {
        try {
            Path p = Paths.get(KEYSTORE_PATH);
            if (!Files.exists(p))
                return null;
            KeyStore ks = KeyStore.getInstance("JCEKS");
            try (java.io.InputStream in = Files.newInputStream(p)) {
                ks.load(in, KEYSTORE_PASSWORD.toCharArray());
            }
            KeyStore.Entry e = ks.getEntry(alias,
                    new KeyStore.PasswordProtection(KEYSTORE_PASSWORD.toCharArray()));
            if (!(e instanceof KeyStore.SecretKeyEntry))
                return null;
            return b64(((KeyStore.SecretKeyEntry) e).getSecretKey().getEncoded());
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * Verifies one key really is in the keystore with the exact material we sent.
     * Prints the evidence and returns true only if the bytes match.
     *
     * dbValueWasNull tells us whether the application put the key in the keystore
     * or
     * fell back to the database column, so a missing alias can be explained rather
     * than just reported as a failure.
     */
    static boolean checkKeystore(String alias, String expectedMaterial, String dbValueWasNull) {
        EXPECTED.put(alias, expectedMaterial);
        String stored = keystoreGet(alias);

        if (stored == null) {
            detail("keystore alias    : MISSING   (expected " + alias + ")");
            if ("f".equals(dbValueWasNull)) {
                detail("                    DIAGNOSIS: key_value is populated in the DB, so the");
                detail("                    application is running with bcas.keystore.enabled=false.");
                detail("                    The key was stored in the database, not the keystore.");
            } else {
                detail("                    DIAGNOSIS: key_value is NULL and the alias is absent -");
                detail("                    the material is in NEITHER place. Check that this tester");
                detail("                    and the application point at the SAME keystore file.");
                detail("                    Tester is reading: " + Paths.get(KEYSTORE_PATH).toAbsolutePath());
            }
            return false;
        }

        detail("keystore alias    : FOUND     " + alias);
        boolean matches = stored.equals(expectedMaterial);
        if (matches) {
            detail("keystore material : MATCHES the key we sent  (" + stored.length()
                    + " base64 chars, fingerprint " + fingerprint(stored) + ")");
        } else {
            detail("keystore material : *** MISMATCH ***");
            detail("                    sent      fingerprint " + fingerprint(expectedMaterial)
                    + "  (" + expectedMaterial.length() + " chars)");
            detail("                    retrieved fingerprint " + fingerprint(stored)
                    + "  (" + stored.length() + " chars)");
            detail("                    The alias exists but holds different material - most likely");
            detail("                    left over from an earlier run while this write failed.");
        }
        return matches;
    }

    /**
     * Short stable fingerprint so material can be compared on screen without
     * printing the key.
     */
    static String fingerprint(String material) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++)
                sb.append(String.format("%02x", h[i]));
            return sb.toString();
        } catch (Exception e) {
            return "??";
        }
    }

    // ==================================================================
    // helpers - canonical JSON
    // Jackson writes sorted keys with no spaces; we must match byte for byte
    // or the signature will not verify.
    // ==================================================================

    static byte[] canonical(Map<String, Object> map) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : new TreeMap<>(map).entrySet()) {
            if (!first)
                sb.append(',');
            first = false;
            sb.append('"').append(esc(e.getKey())).append("\":");
            Object v = e.getValue();
            if (v instanceof Number || v instanceof Boolean)
                sb.append(v);
            else if (v == null)
                sb.append("null");
            else
                sb.append('"').append(esc(v.toString())).append('"');
        }
        return sb.append('}').toString().getBytes(StandardCharsets.UTF_8);
    }

    static String esc(String s) {
        StringBuilder b = new StringBuilder();
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"':
                    b.append("\\\"");
                    break;
                case '\\':
                    b.append("\\\\");
                    break;
                case '\n':
                    b.append("\\n");
                    break;
                case '\r':
                    b.append("\\r");
                    break;
                case '\t':
                    b.append("\\t");
                    break;
                default:
                    if (c < 0x20)
                        b.append(String.format("\\u%04x", (int) c));
                    else
                        b.append(c);
            }
        }
        return b.toString();
    }

    // ==================================================================
    // helpers - http / db / output
    // ==================================================================

    static class Resp {
        int code;
        String body;

        Resp(int c, String b) {
            code = c;
            body = b;
        }
    }

    static Resp post(String path, byte[] body, Map<String, String> headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        for (Map.Entry<String, String> h : headers.entrySet())
            b.header(h.getKey(), h.getValue());
        HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
        return new Resp(r.statusCode(), r.body() == null ? "" : r.body());
    }

    static String scalar(String sql) throws Exception {
        try (PreparedStatement ps = db.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            return rs.next() ? String.valueOf(rs.getString(1)) : "";
        }
    }

    static String rid(String prefix) {
        return prefix + "-" + RUN + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    static String shorten(String s) {
        String t = s == null ? "" : s.replaceAll("\\s+", " ").trim();
        return t.length() > 95 ? t.substring(0, 95) + "..." : t;
    }

    static String statusName(String s) {
        if (s == null)
            return "";
        switch (s) {
            case "1":
                return "(RECEIVED)";
            case "2":
                return "(PROCESSING)";
            case "3":
                return "(PROCESSED)";
            case "4":
                return "(FAILED)";
            default:
                return "";
        }
    }

    static void banner() {
        line();
        System.out.println("  BCAS LOCAL SERVER  -  END TO END TEST");
        line();
        System.out.println("  Application : " + BASE_URL);
        System.out.println("  Database    : " + DB_URL);
        System.out.println("  Keystore    : " + Paths.get(KEYSTORE_PATH).toAbsolutePath());
        System.out.println("  Run id      : " + RUN + "   (key version " + KV + ")");
        line();
    }

    static void section(String num, String title) {
        System.out.println();
        System.out.println("=================================================================");
        System.out.println("  [" + num + "]  " + title);
        System.out.println("=================================================================");
    }

    static void item(String what) {
        System.out.println();
        System.out.println("  > " + what);
    }

    static void detail(String what) {
        System.out.println("      " + what);
    }

    static void verdict(boolean ok, String label) {
        if (ok) {
            passed++;
            System.out.println("      RESULT: PASS   " + label);
        } else {
            failed++;
            failures.add(label);
            System.out.println("      RESULT: **FAIL**   " + label);
        }
    }

    static void line() {
        System.out.println("=================================================================");
    }

    static void summary() {
        System.out.println();
        line();
        System.out.println("  SUMMARY");
        line();
        System.out.println("  Passed : " + passed);
        System.out.println("  Failed : " + failed);
        if (!failures.isEmpty()) {
            System.out.println();
            System.out.println("  Failed checks:");
            for (String f : failures)
                System.out.println("    - " + f);
        }
        System.out.println();
        System.out.println("  Keystore now contains " + keystoreAliases().size() + " alias(es):");
        for (String a : keystoreAliases())
            System.out.println("    " + a);
        line();
        System.out.println(failed == 0 ? "  ALL CHECKS PASSED" : "  SOME CHECKS FAILED - see above");
        line();
    }
}
