package com.dgca.bcas.service;

import java.util.Locale;

import org.springframework.stereotype.Service;

import com.dgca.bcas.constants.ErrorCodes;
import com.dgca.bcas.entity.master.KeyManagement;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.KeyType;
import com.dgca.bcas.exception.ResourceNotFoundException;
import com.dgca.bcas.repository.KeyManagementRepository;
import com.dgca.bcas.security.AesEncryptionService;
import com.dgca.bcas.constants.SecurityConstants;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class KeyDetailsDecryptionService {

    private final KeyManagementRepository keyManagementRepository;
    private final AesEncryptionService aesEncryptionService;
    private final com.dgca.bcas.security.KeyStoreManager keyStoreManager;

    public String decryptKeyDetails(
            String encryptedKeyDetails,
            String secretKeyVersion,
            KeySource source,
            String verifiedVendorCode) {

        String vendorCode = source == KeySource.VENDOR
                ? verifiedVendorCode.trim().toUpperCase(Locale.ROOT)
                : SecurityConstants.NA_VENDOR_CODE;

        String keyVersion = secretKeyVersion;

        KeyManagement secretKey = keyManagementRepository
                .findBySourceAndVendorCodeAndKeyVersionAndKeyType(
                        source,
                        vendorCode,
                        keyVersion,
                        KeyType.SECRET
                )
                .orElseThrow(() -> new ResourceNotFoundException(
                        ErrorCodes.RESOURCE_NOT_FOUND,
                        "Transport secret key not found"
                ));

        String decryptedSecretKey = keyStoreManager.isEnabled()
                ? keyStoreManager.get(keyStoreManager.buildAlias(secretKey.getSource(), secretKey.getVendorCode(), secretKey.getKeyType(), secretKey.getKeyVersion()))
                : aesEncryptionService.decrypt(secretKey.getKeyValue());

        return aesEncryptionService.decryptWithKey(
                encryptedKeyDetails,
                decryptedSecretKey
        );
    }
}