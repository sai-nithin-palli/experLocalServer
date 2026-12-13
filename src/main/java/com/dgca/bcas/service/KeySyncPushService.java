package com.dgca.bcas.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.dgca.bcas.constants.ErrorCodes;
import com.dgca.bcas.dto.request.DecryptedKeyDetailsDTO;
import com.dgca.bcas.dto.request.SetEncryptionKeyRequestDTO;
import com.dgca.bcas.entity.master.KeyManagement;
import com.dgca.bcas.entity.sync.KeySyncOutbox;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.KeyType;
import com.dgca.bcas.exception.KeyNotProvisionedException;
import com.dgca.bcas.repository.KeyManagementRepository;
import com.dgca.bcas.security.AesEncryptionService;
import com.dgca.bcas.security.KeyCipherService;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class KeySyncPushService {

    private static final String NA_VENDOR_CODE = "NA";
    private static final String REQUEST_ID_PREFIX = "KEYSYNC-";

    private final KeyManagementRepository keyManagementRepository;
    private final KeyCipherService keyCipherService;
    private final AesEncryptionService aesEncryptionService;
    private final ObjectMapper objectMapper;
    private final com.dgca.bcas.security.KeyStoreManager keyStoreManager;

    @Value("${central.server.set-encryption-key.url}")
    private String centralSetEncryptionKeyApi;

    @Value("${device.set-encryption-key.url}")
    private String deviceSetEncryptionKeyApi;

    public String resolveUrl(KeySource destination) {
        return destination == KeySource.CENTRAL
                ? centralSetEncryptionKeyApi
                : deviceSetEncryptionKeyApi;
    }

    @Transactional(readOnly = true)
    public KeyManagement resolveTransportSecret(KeySource destination, String vendorCode) {

        String resolvedVendorCode = destination == KeySource.VENDOR ? vendorCode : NA_VENDOR_CODE;

        return keyManagementRepository
                .findFirstBySourceAndVendorCodeAndKeyTypeOrderByKeyIdDesc(
                        destination, resolvedVendorCode, KeyType.SECRET)
                .orElseThrow(() -> new KeyNotProvisionedException(
                        ErrorCodes.UNKNOWN_SECRET_KEY_VERSION,
                        "No transport SECRET key for destination=" + destination
                                + ", vendorCode=" + resolvedVendorCode
                                + "; seed one via /addKey before key sync can run"));
    }

    public SetEncryptionKeyRequestDTO buildRequest(KeySyncOutbox outbox, KeyManagement transportSecret) {

        KeyManagement key = outbox.getKey();

        String rawPayloadKey = keyStoreManager.isEnabled()
                ? keyStoreManager.get(keyStoreManager.buildAlias(key.getSource(), key.getVendorCode(), key.getKeyType(), key.getKeyVersion()))
                : keyCipherService.decrypt(key.getKeyValue());

        DecryptedKeyDetailsDTO keyDetails = DecryptedKeyDetailsDTO.builder()
                .keyVersion(key.getKeyVersion())
                .keyType(key.getKeyType())
                .encryptionType(key.getAlgorithm())
                .key(rawPayloadKey)
                .build();

        try {
            String rawTransportSecret = keyStoreManager.isEnabled()
                    ? keyStoreManager.get(keyStoreManager.buildAlias(transportSecret.getSource(), transportSecret.getVendorCode(), transportSecret.getKeyType(), transportSecret.getKeyVersion()))
                    : keyCipherService.decrypt(transportSecret.getKeyValue());

            String encrypted = aesEncryptionService.encryptWithKey(
                    objectMapper.writeValueAsString(keyDetails),
                    rawTransportSecret);

            return SetEncryptionKeyRequestDTO.builder()
                    .serviceName("setEncryptionKey")
                    .requestIdentifire("bcasterminal")
                    .requestId(REQUEST_ID_PREFIX + outbox.getSyncId())
                    .keyDetails(encrypted)
                    .build();

        } catch (Exception ex) {
            // Never let key material reach the message or the logs.
            throw new IllegalStateException(
                    "Failed to build setEncryptionKey envelope for syncId=" + outbox.getSyncId(), ex);
        }
    }
}
