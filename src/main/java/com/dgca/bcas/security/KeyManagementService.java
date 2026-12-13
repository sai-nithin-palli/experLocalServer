package com.dgca.bcas.security;

import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.springframework.data.domain.PageRequest;

import org.springframework.stereotype.Service;

import com.dgca.bcas.constants.ErrorCodes;
import com.dgca.bcas.entity.master.KeyManagement;
import com.dgca.bcas.entity.sync.KeySyncOutbox;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.KeySyncStatus;
import com.dgca.bcas.enums.KeyType;
import com.dgca.bcas.exception.ResourceNotFoundException;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.repository.KeyManagementRepository;
import com.dgca.bcas.repository.KeySyncOutboxRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class KeyManagementService {
    private static Logger flowLog() {
        return FlowLoggers.current(KeyManagementService.class);
    }

    private static final String NA_VENDOR_CODE = "NA";
    private static final String KEY_ALGORITHM = "RSA";

    private final KeyManagementRepository keyManagementRepository;
    private final KeySyncOutboxRepository keySyncOutboxRepository;
    private final KeyCipherService keyCipherService;
    private final com.dgca.bcas.security.KeyStoreManager keyStoreManager;

    // A given source+vendorCode+version's key never changes - cache forever, no eviction.
    private final ConcurrentHashMap<String, PublicKey> publicKeyCache = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<KeySource, OwnKeyDetails> destinationSigningKeyCache = new ConcurrentHashMap<>();

    public PublicKey getVerificationPublicKey(KeySource source, String vendorCode, String keyVersion) {

        String resolvedVendorCode = (source == KeySource.VENDOR) ? vendorCode : NA_VENDOR_CODE;
        String cacheKey = source.name() + ":" + resolvedVendorCode + ":" + keyVersion;

        PublicKey cached = publicKeyCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        KeyType expectedPublicType = resolvePublicKeyType(source);

        KeyManagement row = keyManagementRepository
                .findBySourceAndVendorCodeAndKeyVersionAndKeyType(
                        source, resolvedVendorCode, keyVersion, expectedPublicType)
                .orElseThrow(() -> {
                    flowLog().error("Signing key missing: expectedType={}, source={}, vendorCode={}, keyVersion={}",
                            expectedPublicType, source, resolvedVendorCode, keyVersion);
                    return new ResourceNotFoundException(
                            ErrorCodes.UNKNOWN_SIGNING_KEY_VERSION,
                            "Requested signing key version is not provisioned or active.");
                });

        String rawPublicKey = keyStoreManager.isEnabled()
                ? keyStoreManager.get(keyStoreManager.buildAlias(row.getSource(), row.getVendorCode(), row.getKeyType(), row.getKeyVersion()))
                : keyCipherService.decrypt(row.getKeyValue());
        PublicKey publicKey = decodePublicKey(rawPublicKey);

        flowLog().info("Loaded verification PUBLIC key. source={}, vendorCode={}, keyVersion={}",
                row.getSource(), row.getVendorCode(), row.getKeyVersion());

        publicKeyCache.putIfAbsent(cacheKey, publicKey);
        return publicKeyCache.get(cacheKey);
    }

    public OwnKeyDetails getHighestSyncedPrivateKey(KeySource destination) {
        OwnKeyDetails cached = destinationSigningKeyCache.get(destination);
        if (cached != null) {
            return cached;
        }
        return loadHighestSyncedPrivateKey(destination);
    }

    private synchronized OwnKeyDetails loadHighestSyncedPrivateKey(KeySource destination) {
        OwnKeyDetails cached = destinationSigningKeyCache.get(destination);
        if (cached != null) {
            return cached;
        }

        List<KeySyncOutbox> syncedOutbox = keySyncOutboxRepository.findLatestSyncedForDestination(
                KeySource.LOCAL_SERVER, KeyType.Loc_Public, destination, KeySyncStatus.SYNCED,
                PageRequest.of(0, 1));

        KeyManagement row = null;
        if (!syncedOutbox.isEmpty()) {
            String syncedVersion = syncedOutbox.get(0).getKey().getKeyVersion();
            row = keyManagementRepository
                    .findBySourceAndVendorCodeAndKeyVersionAndKeyType(
                            KeySource.LOCAL_SERVER, NA_VENDOR_CODE, syncedVersion, KeyType.Loc_Private)
                    .orElse(null);
            if (row != null) {
                flowLog().info("Found synced key version {} for destination {} from KeySyncOutbox (syncId={})",
                        syncedVersion, destination, syncedOutbox.get(0).getSyncId());
            }
        }

        if (row == null) {
            flowLog().warn("No LOCAL_SERVER PRIVATE key found explicitly synced to destination {}. Falling back to latest active key.", destination);
            row = keyManagementRepository
                    .findFirstBySourceAndVendorCodeAndKeyTypeOrderByKeyIdDesc(
                            KeySource.LOCAL_SERVER, NA_VENDOR_CODE, KeyType.Loc_Private)
                    .orElseThrow(() -> new ResourceNotFoundException(
                            ErrorCodes.RESOURCE_NOT_FOUND, "No LOCAL_SERVER PRIVATE key configured"));
        }

        String rawPrivateKey = keyStoreManager.isEnabled()
                ? keyStoreManager.get(keyStoreManager.buildAlias(row.getSource(), row.getVendorCode(), row.getKeyType(), row.getKeyVersion()))
                : keyCipherService.decrypt(row.getKeyValue());
        PrivateKey privateKey = decodePrivateKey(rawPrivateKey);
        flowLog().info("Loaded LOCAL_SERVER signing key for destination {}. keyVersion={}", destination, row.getKeyVersion());

        OwnKeyDetails details = new OwnKeyDetails(privateKey, row.getKeyVersion());
        destinationSigningKeyCache.put(destination, details);
        return details;
    }

    // Called whenever a LOCAL_SERVER PRIVATE key is stored, so rotation needs no restart.
    public void evictOwnPrivateKey() {
        destinationSigningKeyCache.clear();
        flowLog().info("Cached LOCAL_SERVER signing key evicted");
    }

    public void evictHighestSyncedKeyCache(KeySource destination) {
        if (destination != null) {
            destinationSigningKeyCache.remove(destination);
            flowLog().info("Cached LOCAL_SERVER signing key for destination {} evicted", destination);
        }
    }

    public boolean hasSyncedSigningKey(KeySource destination) {
        return !keySyncOutboxRepository.findLatestSyncedForDestination(
                KeySource.LOCAL_SERVER, KeyType.Loc_Public, destination, KeySyncStatus.SYNCED,
                PageRequest.of(0, 1)).isEmpty();
    }

    private KeyType resolvePublicKeyType(KeySource source) {
        if (source == KeySource.CENTRAL) {
            return KeyType.Cen_Public;
        } else if (source == KeySource.VENDOR) {
            return KeyType.Ven_Public;
        } else if (source == KeySource.LOCAL_SERVER) {
            return KeyType.Loc_Public;
        }
        throw new IllegalArgumentException("Unknown KeySource: " + source);
    }

    private PublicKey decodePublicKey(String base64Value) {
        try {
            X509EncodedKeySpec spec = new X509EncodedKeySpec(Base64.getDecoder().decode(base64Value));
            return KeyFactory.getInstance(KEY_ALGORITHM).generatePublic(spec);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to decode public key", ex);
        }
    }

    private PrivateKey decodePrivateKey(String base64Value) {
        try {
            PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64Value));
            return KeyFactory.getInstance(KEY_ALGORITHM).generatePrivate(spec);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to decode private key", ex);
        }
    }
}
