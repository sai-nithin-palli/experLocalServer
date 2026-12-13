package com.dgca.bcas.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AccessLogCentralSyncResponse {
	
    private String requestId;

    private String status;

    private String errorMessage;
    
    private String errorCode;


}
