package com.dgca.bcas.service;

import java.util.Optional;
import org.slf4j.Logger;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.dgca.bcas.constants.ErrorCodes;
import com.dgca.bcas.dto.request.DecryptedKeyDetailsDTO;
import com.dgca.bcas.entity.master.KeyManagement;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.KeyType;

import com.dgca.bcas.exception.BadRequestException;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.repository.KeyManagementRepository;
import com.dgca.bcas.security.KeyCipherService;
import com.dgca.bcas.security.KeyManagementService;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class KeyRotationStorageService {
    private static final Logger keySyncLogger = FlowLoggers.keySync(KeyRotationStorageService.class);

    private static final String NA_VENDOR_CODE = "NA";

    private final KeyManagementRepository keyManagementRepository;
    private final KeyCipherService keyCipherService;
    private final KeySyncOutboxService keySyncOutboxService;
    private final KeyManagementService keyManagementService;
    private final com.dgca.bcas.security.KeyStoreManager keyStoreManager;

    @Transactional
    public KeyManagement storeKey(
            DecryptedKeyDetailsDTO keyDetails,
            KeySource verifiedSource,
            String verifiedVendorCode
    ) {
        String keyVersion = keyDetails.getKeyVersion().trim();
        String vendorCode = resolveVendorCode(verifiedSource, verifiedVendorCode);
        KeyType keyType = keyDetails.getKeyType();
        String rawKeyMaterial = keyDetails.getKey().trim();
        String encryptedKeyValue = keyStoreManager.isEnabled() ? null : keyCipherService.encrypt(rawKeyMaterial);

        Optional<KeyManagement> existing = keyManagementRepository
                .findBySourceAndVendorCodeAndKeyVersionAndKeyType(
                        verifiedSource, vendorCode, keyVersion, keyType);

        if (existing.isPresent()) {
            return handleExisting(existing.get(), rawKeyMaterial, keyVersion, keyType);
        }

        KeyManagement saved = keyManagementRepository.save(
                KeyManagement.builder()
                        .source(verifiedSource)
                        .vendorCode(vendorCode)
                        .keyVersion(keyVersion)
                        .keyType(keyType)
                        .algorithm(keyDetails.getEncryptionType().trim())
                        .keyValue(encryptedKeyValue)
                        .build());

        keyStoreManager.put(
                keyStoreManager.buildAlias(verifiedSource, vendorCode, keyType, keyVersion),
                rawKeyMaterial);
        if (shouldCreateSyncRecords(verifiedSource, keyType)) {
            keySyncOutboxService.createSyncRecords(saved);
        }

        if (verifiedSource == KeySource.LOCAL_SERVER && keyType == KeyType.Loc_Private) {
            keyManagementService.evictOwnPrivateKey();
        }

        keySyncLogger.info("Stored rotated key: source={}, vendorCode={}, keyVersion={}, keyType={}",
                saved.getSource(), saved.getVendorCode(), saved.getKeyVersion(), saved.getKeyType());

        return saved;
    }


    private KeyManagement handleExisting(
            KeyManagement existing, String rawKeyMaterial, String keyVersion, KeyType keyType) {

        if (!sameMaterial(existing, rawKeyMaterial)) {
            keySyncLogger.error("Key version conflict: keyVersion={}, keyType={}, source={}, vendorCode={}",
                    keyVersion, keyType, existing.getSource(), existing.getVendorCode());
            throw new BadRequestException(ErrorCodes.KEY_VERSION_CONFLICT,
                    "Key version " + keyVersion + " already exists with conflicting key data.");
        }

        keySyncLogger.info("Key already provisioned, treating as idempotent: source={}, vendorCode={},"
                        + " keyVersion={}, keyType={}",
                existing.getSource(), existing.getVendorCode(), keyVersion, keyType);

        return existing;
    }

    // Compare the raw material directly against what is in the keystore, or fallback to DB.
    private boolean sameMaterial(KeyManagement existing, String incomingMaterial) {
        if (keyStoreManager.isEnabled()) {
            String alias = keyStoreManager.buildAlias(
                    existing.getSource(), existing.getVendorCode(), existing.getKeyType(), existing.getKeyVersion());
            String storedMaterial = keyStoreManager.get(alias);
            return incomingMaterial.equals(storedMaterial);
        } else {
            return incomingMaterial.equals(keyCipherService.decrypt(existing.getKeyValue()));
        }
    }

    private String resolveVendorCode(
            KeySource source,
            String verifiedVendorCode
    ) {
        if (source != KeySource.VENDOR) {
            return NA_VENDOR_CODE;
        }
        if (verifiedVendorCode == null || verifiedVendorCode.isBlank()) {
            throw new IllegalArgumentException("Verified Vendor code is required");
        }
        return verifiedVendorCode.trim().toUpperCase();
    }

    /**
     * Determines whether an outbox record should be created from /setEncryptionKey:
     * - CENTRAL Cen_Public, SECRET or KEK → push to all vendors
     * - VENDOR Ven_Public → push to Central
     * - LOCAL_SERVER Loc_Public → push to Central and Vendors
     */
    private boolean shouldCreateSyncRecords(KeySource source, KeyType keyType) {
        if (source == KeySource.CENTRAL) {
            return keyType == KeyType.Cen_Public || keyType == KeyType.SECRET || keyType == KeyType.KEK;
        }
        if (source == KeySource.VENDOR) {
            return keyType == KeyType.Ven_Public;
        }
        if (source == KeySource.LOCAL_SERVER) {
            return keyType == KeyType.Loc_Public;
        }
        return false;
    }
}


