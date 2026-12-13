package com.dgca.bcas.dto.request;

import com.dgca.bcas.enums.KeyType;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@ToString(exclude = "key")
public class DecryptedKeyDetailsDTO {

    @NotBlank(message = "keyVersion is required")
    private String keyVersion;

    @NotBlank(message = "encryptionType is required")
    private String encryptionType;

    @NotNull(message = "keyType is required")
    private KeyType keyType;

    @NotBlank(message = "key is required")
    private String key;
}
