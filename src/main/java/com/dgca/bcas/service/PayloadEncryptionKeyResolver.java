package com.dgca.bcas.service;

import com.dgca.bcas.constants.ErrorCodes;
import com.dgca.bcas.entity.master.KeyManagement;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.KeyType;
import com.dgca.bcas.exception.KeyNotProvisionedException;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.repository.KeyManagementRepository;
import com.dgca.bcas.constants.SecurityConstants;
import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class PayloadEncryptionKeyResolver {

    private static Logger flowLog() {
        return FlowLoggers.current(PayloadEncryptionKeyResolver.class);
    }

    private final KeyManagementRepository keyManagementRepository;

    @Transactional(readOnly = true)
    public KeyManagement resolve(
            KeySource source,
            String verifiedVendorCode,
            String secretKeyVersion
    ) {
        validateSource(source);
        validateSecretKeyVersion(secretKeyVersion);

        String vendorCode = resolveVendorCode(
                source,
                verifiedVendorCode
        );

        return keyManagementRepository
                .findBySourceAndVendorCodeAndKeyVersionAndKeyType(
                        source,
                        vendorCode,
                        secretKeyVersion,
                        KeyType.SECRET
                )
                
                .orElseThrow(() -> {
                    flowLog().error("Payload encryption key missing: secretKeyVersion={}, source={}, vendorCode={}",
                            secretKeyVersion, source, vendorCode);
                    return new KeyNotProvisionedException(
                            ErrorCodes.UNKNOWN_SECRET_KEY_VERSION,
                            "The specified encryption key version is not provisioned. Please provision the key and resend.");
                });
    }

    private String resolveVendorCode(
            KeySource source,
            String verifiedVendorCode
    ) {
        if (source == KeySource.CENTRAL) {
            return SecurityConstants.NA_VENDOR_CODE;
        }

        if (source == KeySource.VENDOR) {
            if (verifiedVendorCode == null
                    || verifiedVendorCode.isBlank()) {
                throw new IllegalArgumentException(
                        "Verified vendor code is required "
                                + "for a vendor request"
                );
            }

            return verifiedVendorCode.trim();
        }

        throw new IllegalArgumentException(
                "Payload encryption key cannot be resolved "
                        + "for source " + source
        );
    }

    private void validateSource(KeySource source) {
        if (source == null) {
            throw new IllegalArgumentException(
                    "Verified key source is required"
            );
        }
    }

    private void validateSecretKeyVersion(
            String secretKeyVersion
    ) {
        if (secretKeyVersion == null
                || secretKeyVersion.isBlank()) {
            throw new IllegalArgumentException(
                    "X-Secret-Key-Version header is required"
            );
        }

        if (!secretKeyVersion.matches(
                "[A-Za-z0-9._-]{1,100}"
        )) {
            throw new IllegalArgumentException(
                    "X-Secret-Key-Version header is invalid"
            );
        }
    }
}