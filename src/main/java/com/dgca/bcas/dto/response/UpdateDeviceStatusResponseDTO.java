package com.dgca.bcas.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UpdateDeviceStatusResponseDTO
{
		 	    private String requestId;
			    private String status;
			    private String errorCode;
			    private String errorMessage;
}
