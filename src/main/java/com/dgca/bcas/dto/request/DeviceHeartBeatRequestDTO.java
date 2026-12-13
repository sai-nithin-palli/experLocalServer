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
public class DeviceHeartBeatRequestDTO {

    @NotBlank(message = "Vendor Id is required")
    private String vendorId;

    @NotBlank(message = "Request identifier is required")
    @jakarta.validation.constraints.Pattern(regexp = "^bcasterminal$", message = "requestIdentifire must be bcasterminal")
    private String requestIdentifire;

    @NotBlank(message = "Service name is required")
    @jakarta.validation.constraints.Pattern(regexp = "^syncDeviceHeartBeat$", message = "serviceName must be syncDeviceHeartBeat")
    private String serviceName;

    @NotBlank(message = "heartBeatDetails is required")
    private String heartBeatDetails;

}