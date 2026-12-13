package com.dgca.bcas.service;


import org.slf4j.Logger;
import org.springframework.stereotype.Service;
import com.dgca.bcas.constants.ErrorCodes;
import com.dgca.bcas.dto.request.DecryptedKeyDetailsDTO;
import com.dgca.bcas.dto.request.SetEncryptionKeyRequestDTO;
import com.dgca.bcas.dto.response.SetEncryptionKeyResponseDTO;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.KeyType;
import com.dgca.bcas.exception.BadRequestException;
import com.dgca.bcas.exception.KeyNotProvisionedException;
import com.dgca.bcas.exception.ResourceNotFoundException;
import com.dgca.bcas.logging.FlowLoggers;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.dgca.bcas.security.SyncRequestHeaderProvider;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class SetEncryptionKeyService {
	private static final Logger keySyncLogger = FlowLoggers.keySync(SetEncryptionKeyService.class);

	private final KeyDetailsDecryptionService keyDetailsDecryptionService;
	private final KeyRotationStorageService keyRotationStorageService;
	private final ObjectMapper objectMapper;
	private final Validator validator;
	private final SyncRequestHeaderProvider syncRequestHeaderProvider;

    public SetEncryptionKeyResponseDTO process(SetEncryptionKeyRequestDTO request) {
        String secretKeyVersion = syncRequestHeaderProvider.getSecretKeyVersion();
        KeySource verifiedSource = syncRequestHeaderProvider.getVerifiedKeySource();
        String verifiedVendorCode = syncRequestHeaderProvider.getVerifiedVendorCode();

        String decryptedJson = decryptKeyDetails(request, secretKeyVersion, verifiedSource, verifiedVendorCode);

        DecryptedKeyDetailsDTO keyDetails = readKeyDetails(decryptedJson);

        if (verifiedSource == KeySource.VENDOR
                && keyDetails.getKeyType() != KeyType.Ven_Public) {
            throw new BadRequestException(ErrorCodes.REQUEST_VALIDATION_ERROR,
                    "Vendor source is only permitted to push PUBLIC keys");
        }

        String validationMessage = validator.validate(keyDetails)
                .stream()
                .map(ConstraintViolation::getMessage)
                .findFirst()
                .orElse(null);

        if (validationMessage != null) {
            throw new BadRequestException(ErrorCodes.REQUEST_VALIDATION_ERROR, validationMessage);
        }

        keyRotationStorageService.storeKey(keyDetails, verifiedSource, verifiedVendorCode);

        return SetEncryptionKeyResponseDTO.builder()
                .requestId(request.getRequestId())
                .status("SUCCESS")
                .errorCode(ErrorCodes.REST_API_SUCCESS)
                .errorMessage("")
                .build();
    }

    private String decryptKeyDetails(SetEncryptionKeyRequestDTO request, String secretKeyVersion,
            KeySource verifiedSource, String verifiedVendorCode) {
        try {
            return keyDetailsDecryptionService.decryptKeyDetails(
                    request.getKeyDetails(), secretKeyVersion, verifiedSource, verifiedVendorCode);

        } catch (ResourceNotFoundException ex) {
            keySyncLogger.error("Transport secret key missing: secretKeyVersion={}, source={}",
                    secretKeyVersion, verifiedSource);
            throw new KeyNotProvisionedException(ErrorCodes.UNKNOWN_SECRET_KEY_VERSION,
                    "Required transport encryption key is not provisioned. Please sync the key and retry.");

        } catch (Exception ex) {
            keySyncLogger.error("Unable to decrypt keyDetails. requestId={}, source={}, secretKeyVersion={}",
                    request.getRequestId(), verifiedSource, secretKeyVersion, ex);
            throw new BadRequestException(ErrorCodes.KEY_DECRYPTION_FAILED,
                    "Unable to decrypt key details. Please verify the encryption payload and credentials.");
        }
    }

    private DecryptedKeyDetailsDTO readKeyDetails(String decryptedJson) {
        try {
            return objectMapper.readValue(decryptedJson, DecryptedKeyDetailsDTO.class);
        } catch (Exception ex) {
            throw new BadRequestException(ErrorCodes.MALFORMED_REQUEST,
                    "Decrypted keyDetails is not a valid key envelope");
        }
    }
}
