package com.dgca.bcas.dto.request;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SetDeviceKeyCentralRequest
{
	private Long syncId;
	private SetDeviceKeySyncStatusRequestDTO payload;

}
