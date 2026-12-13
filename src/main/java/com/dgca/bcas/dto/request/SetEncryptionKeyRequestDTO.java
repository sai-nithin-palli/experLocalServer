package com.dgca.bcas.dto.request;

import jakarta.validation.constraints.NotBlank;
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
@ToString(exclude = "keyDetails")
public class SetEncryptionKeyRequestDTO {

    @Builder.Default
    private String serviceName = "setEncryptionKey";

    @Builder.Default
    private String requestIdentifire = "bcasterminal";

    @NotBlank(message = "requestId is required")
    private String requestId;

    @NotBlank(message = "keyDetails is required")
    private String keyDetails;
}
