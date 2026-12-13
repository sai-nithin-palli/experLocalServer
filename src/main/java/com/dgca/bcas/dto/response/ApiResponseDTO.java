package com.dgca.bcas.dto.response;

import com.dgca.bcas.constants.ErrorCodes;
import com.fasterxml.jackson.annotation.JsonInclude;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ApiResponseDTO<T> {

    private String status;
    private String errorCode;
    private String errorMessage;
    private String message;
    private T data;

    public static <T> ApiResponseDTO<T> success(String message, T data) {
        return ApiResponseDTO.<T>builder()
                .status("SUCCESS")
                .errorCode(ErrorCodes.REST_API_SUCCESS)
                .errorMessage("")
                .message(message)
                .data(data)
                .build();
    }

    public static <T> ApiResponseDTO<T> success() {
        return ApiResponseDTO.<T>builder()
                .status("SUCCESS")
                .errorCode(ErrorCodes.REST_API_SUCCESS)
                .errorMessage("")
                .build();
    }

    public static <T> ApiResponseDTO<T> failure(String errorCode, String errorMessage) {
        return ApiResponseDTO.<T>builder()
                .status("FAILURE")
                .errorCode(errorCode)
                .errorMessage(errorMessage)
                .build();
    }
}
