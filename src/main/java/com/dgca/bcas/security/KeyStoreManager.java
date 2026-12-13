package com.dgca.bcas.security;

import java.io.*;
import java.nio.file.*;
import java.security.KeyStore;
import java.util.Base64;
import javax.crypto.spec.SecretKeySpec;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.KeyType;
import com.dgca.bcas.logging.FlowLoggers;
import java.util.Locale;

@Component
public class KeyStoreManager {
    private static Logger flowLog() {
        return FlowLoggers.current(KeyStoreManager.class);
    }

    private static final String STORE_TYPE = "JCEKS";

    @Value("${bcas.keystore.path}")
    private String keystorePath;

    @Value("${bcas.keystore.password}")
    private String keystorePassword;

    @Value("${bcas.keystore.enabled:true}")
    private boolean enabled;

    public boolean isEnabled() {
        return enabled;
    }

    @PostConstruct
    void validateOnStartup() {
        if (!enabled) {
            flowLog().info("Keystore is DISABLED; keys will be stored AES-encrypted in the database.");
            return;
        }
        File file = new File(keystorePath);
        if (!file.exists()) {
            throw new IllegalStateException(
                    "Keystore is enabled but the file does not exist: " + file.getAbsolutePath()
                            + ". Create it externally before starting the application.");
        }
        flowLog().info("Keystore validated at startup: path={}", file.getAbsolutePath());
    }

    /*
     * Writes one key into the JCEKS store under the given alias, replacing any
     * existing entry with that alias.
     *
     * Every key type - PUBLIC, SECRET, KEK, PRIVATE - is stored the same way:
     * as a SecretKeyEntry wrapping the raw bytes. JCEKS has no public-key
     * entry, and the peers never send certificates, so this is the only way to
     * hold a bare public key without fabricating an X.509 wrapper.
     *
     * synchronized because the store is a whole-file read/modify/write and
     * Tomcat can deliver two /setEncryptionKey calls at once. Single instance,
     * so an in-process lock is sufficient.
     */
    public synchronized void put(String alias, String base64KeyMaterial) {
        if (!enabled) {
            return;
        }
        char[] password = keystorePassword.toCharArray();
        try {
            File file = new File(keystorePath);
            KeyStore keyStore = KeyStore.getInstance(STORE_TYPE);

            if (!file.exists()) {
                throw new IllegalStateException(
                        "Keystore file not found: " + file.getAbsolutePath());
            }
            try (InputStream in = new FileInputStream(file)) {
                keyStore.load(in, password);
            }

            keyStore.setEntry(
                    alias,
                    new KeyStore.SecretKeyEntry(
                            new SecretKeySpec(
                                    Base64.getDecoder().decode(base64KeyMaterial), "RAW")),
                    new KeyStore.PasswordProtection(password));

            /*
             * Write to a temp file and move it into place. A crash midway
             * through KeyStore.store() would otherwise leave a truncated file
             * and lose EVERY key, not just this one.
             */
            File temp = new File(keystorePath + ".tmp");
            try (OutputStream out = new FileOutputStream(temp)) {
                keyStore.store(out, password);
            }
            Files.move(temp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);

            flowLog().info("Key written to keystore. alias={}", alias);

        } catch (Exception ex) {
            throw new IllegalStateException(
                    "Failed to write key to keystore: alias=" + alias, ex);
        }
    }

    public String get(String alias) {
        if (!enabled) {
            return null;
        }
        char[] password = keystorePassword.toCharArray();
        try {
            File file = new File(keystorePath);
            if (!file.exists()) {
                return null;
            }
            KeyStore keyStore = KeyStore.getInstance(STORE_TYPE);
            try (InputStream in = new FileInputStream(file)) {
                keyStore.load(in, password);
            }
            KeyStore.SecretKeyEntry entry = (KeyStore.SecretKeyEntry) keyStore.getEntry(
                    alias, new KeyStore.PasswordProtection(password));
            if (entry == null) {
                return null;
            }
            return Base64.getEncoder().encodeToString(entry.getSecretKey().getEncoded());
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to read key from keystore: alias=" + alias, ex);
        }
    }

    public String buildAlias(KeySource source, String vendorCode, KeyType keyType, String keyVersion) {
        return (source.name() + "_" + vendorCode + "_" + keyType.name() + "_" + keyVersion).toLowerCase(Locale.ROOT);
    }
}
