package com.dgca.bcas.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

@Data
@NoArgsConstructor
@AllArgsConstructor
@SuperBuilder
public class BulkAEPSyncRequestDTO {

	@NotBlank(message = "VendorId is required")
	private String vendorId;
	
	@NotBlank(message = "RequestId is required")
	private String requestId;
	
	@NotNull(message = "recordCount is required")
	@Positive(message = "recordCount must be greater than 0")
	private Integer recordCount;
	
    @NotBlank(message = "AEP list is required")
    private String aepList;
	
}