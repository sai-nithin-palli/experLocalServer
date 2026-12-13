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
public class DeviceRegisterRequestDTO 
{
  	@NotBlank(message = "vendorId must not be blank")
    private String vendorId;   

 	@NotBlank(message = "requestId must not be blank")
    private String requestId;   
 	
	 @NotBlank(message = "Devices list must not be null or empty")
     private String devices;

   
}