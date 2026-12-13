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
public class AlertSyncRequestDTO
{
    	@NotBlank(message = "vendorId is required")
	    private String vendorId;  
	    
    	@NotBlank(message = "requestIdentifire must not be blank")
	    @jakarta.validation.constraints.Pattern(regexp = "^bcasterminal$", message = "requestIdentifire must be bcasterminal")
        private String requestIdentifire;       
	 	
	 	@NotBlank(message = "serviceName must not be blank")
	    @jakarta.validation.constraints.Pattern(regexp = "^syncDeviceAlerts$", message = "serviceName must be syncDeviceAlerts")
        private String serviceName;   
	 	
	    @NotBlank(message = "transactionId is required")
		private String transactionId;
	    
	    @NotBlank(message = "eventDetails is required")
		private String eventDetails;

}