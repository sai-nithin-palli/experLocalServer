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
public class UpdateDeviceStatusRequestDTO
{
	@NotBlank(message = "vendorId must not be blank")
    private String vendorId;   

 	@NotBlank(message = "requestId must not be blank")
    private String requestId;                   
 	
 	@NotBlank(message = "requestIdentifire must not be blank")
    @jakarta.validation.constraints.Pattern(regexp = "^bcasterminal$", message = "requestIdentifire must be bcasterminal")
    private String requestIdentifire;       
 	
 	@NotBlank(message = "serviceName must not be blank")
    @jakarta.validation.constraints.Pattern(regexp = "^updateAEPDeviceSyncStatus$", message = "serviceName must be updateAEPDeviceSyncStatus")
    private String serviceName;       
 	
 	@NotBlank(message = "aepDeviceDetails must not be blank")
    private String aepDeviceDetails; 

}
