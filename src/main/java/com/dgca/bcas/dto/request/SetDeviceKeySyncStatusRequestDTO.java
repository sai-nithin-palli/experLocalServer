package com.dgca.bcas.dto.request;

import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SetDeviceKeySyncStatusRequestDTO {

    @NotBlank(message = "Vendor Id is required")
    private String vendorId;

    @NotBlank(message = "Request Id is required")
    private String requestId;

    @NotBlank(message = "Request Identifier is required")
    @jakarta.validation.constraints.Pattern(regexp = "^bcasterminal$", message = "requestIdentifire must be bcasterminal")
    private String requestIdentifire;

    @NotBlank(message = "Service Name is required")
    @jakarta.validation.constraints.Pattern(regexp = "^setDeviceKeySyncStatus$", message = "serviceName must be setDeviceKeySyncStatus")
    private String serviceName;

    @NotBlank(message = "deviceKeyDetails is required")
    private String deviceKeyDetails;
    
}