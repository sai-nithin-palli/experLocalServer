package com.dgca.bcas.service;

import org.slf4j.Logger;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.dgca.bcas.constants.ErrorCodes;
import com.dgca.bcas.dto.request.KeyManagementRequestDTO;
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
public class KeyManagementAdminService {
    private static final Logger keySyncLogger = FlowLoggers.keySync(KeyManagementAdminService.class);

    private static final String NA_VENDOR_CODE = "NA";

    private final KeyManagementRepository keyManagementRepository;
    private final KeyCipherService keyCipherService;
    private final KeyManagementService keyManagementService;
    private final com.dgca.bcas.security.KeyStoreManager keyStoreManager;
    private final KeySyncOutboxService keySyncOutboxService;

    @Transactional
    public void saveKey(KeyManagementRequestDTO request) {
        if (request.getSource() == KeySource.VENDOR
                && (request.getVendorCode() == null || request.getVendorCode().isBlank())) {
            throw new BadRequestException(ErrorCodes.BAD_REQUEST, "vendorCode is required when source is VENDOR");
        }
        String vendorCode = (request.getSource() == KeySource.VENDOR)
                ? request.getVendorCode().trim().toUpperCase()
                : NA_VENDOR_CODE;
        String keyVersion = request.getKeyVersion().trim();

        KeyType keyType = request.getKeyType();

        keyManagementRepository.findBySourceAndVendorCodeAndKeyVersionAndKeyType(
                        request.getSource(), vendorCode, keyVersion, keyType)
                .ifPresent(existing -> {
                    throw new BadRequestException(ErrorCodes.KEY_VERSION_CONFLICT,
                            "Key already exists for this source, vendorCode, keyVersion and keyType");
                });

        KeyManagement keyManagement = keyManagementRepository.save(
                KeyManagement.builder()
                        .source(request.getSource())
                        .vendorCode(vendorCode)
                        .keyVersion(keyVersion)
                        .keyType(keyType)
                        .algorithm(request.getAlgorithm().trim())
                        .keyValue(keyStoreManager.isEnabled() ? null : keyCipherService.encrypt(request.getKeyValue().trim()))
                        .build());

        keyStoreManager.put(
                keyStoreManager.buildAlias(
                        request.getSource(), vendorCode, keyType, keyVersion),
                request.getKeyValue().trim());

        if (request.getSource() == KeySource.LOCAL_SERVER && keyType == KeyType.Loc_Private) {
            keyManagementService.evictOwnPrivateKey();
        }

        if (request.getSource() == KeySource.LOCAL_SERVER && keyType == KeyType.Loc_Public) {
            keySyncOutboxService.createSyncRecords(keyManagement);
        }

        keySyncLogger.info("Stored key_management row: source={}, vendorCode={}, keyVersion={}, keyType={}",
                request.getSource(), vendorCode, keyVersion, keyType);
    }
}

