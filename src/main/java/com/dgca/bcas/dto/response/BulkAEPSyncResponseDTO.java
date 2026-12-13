package com.dgca.bcas.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
//@JsonInclude(JsonInclude.Include.NON_NULL)
public class BulkAEPSyncResponseDTO {

	private String requestId;
    private String status;
    private String errorCode;
    private String errorMessage;
}