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
public class AccessLogDTO
{
		@NotBlank(message = "vendorId must not be blank")
	    private String vendorId;   
	
	 	@NotBlank(message = "requestId must not be blank")
	    private String requestId;       
	 	
	 	@NotBlank(message = "requestIdentifire must not be blank")
	    @jakarta.validation.constraints.Pattern(regexp = "^bcasterminal$", message = "requestIdentifire must be bcasterminal")
        private String requestIdentifire;       
	 	
	 	@NotBlank(message = "serviceName must not be blank")
	    @jakarta.validation.constraints.Pattern(regexp = "^syncDeviceAccessLogs$", message = "serviceName must be syncDeviceAccessLogs")
        private String serviceName;
	 	
	    @NotBlank(message = "Logs must not be null or empty")
	    private String logs;

}