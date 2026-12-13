package com.dgca.bcas.dto.response;


import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SetEncryptionKeyResponseDTO {
    private String requestId;
    private String status;
    private String errorCode;
    private String errorMessage;
}
