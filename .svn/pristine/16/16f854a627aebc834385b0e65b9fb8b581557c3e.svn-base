package com.dgca.bcas.dto.request;

import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.KeyType;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

@Data
public class KeyManagementRequestDTO {

    @NotNull(message = "source is required")
    private KeySource source; // CENTRAL / VENDOR / LOCAL_SERVER

    private String vendorCode; // required only when source = VENDOR

    @NotBlank(message = "keyVersion is required")
    private String keyVersion;

    @NotBlank(message = "algorithm is required")
    private String algorithm; // "RSA"
    
    @NotNull(message = "keyType is required")
    private KeyType keyType;

    @NotBlank(message = "keyValue is required")
    private String keyValue; // paste exactly as printed - already AES-encrypted for PRIVATE, plain Base64 for PUBLIC
}