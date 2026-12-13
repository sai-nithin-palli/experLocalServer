package com.dgca.bcas.exception;

import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.jpa.JpaSystemException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.dgca.bcas.constants.ErrorCodes;
import com.dgca.bcas.dto.request.BulkAEPSyncRequestDTO;
import com.dgca.bcas.dto.response.ApiResponseDTO;
import com.dgca.bcas.dto.response.BulkAEPSyncResponseDTO;
import com.dgca.bcas.logging.FlowLoggers;


@RestControllerAdvice
public class GlobalExceptionHandler {
    private static Logger flowLog() {
        return FlowLoggers.current(GlobalExceptionHandler.class);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Object> handleValidationException(MethodArgumentNotValidException ex) {

        String errorMessage = ex.getBindingResult()
                .getFieldErrors()
                .stream()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .collect(Collectors.joining("; "));

        flowLog().warn("Validation failed: {}", errorMessage);

        Object target = ex.getBindingResult().getTarget();
        flowLog().info("Came to handleValidationException");
        if (target instanceof BulkAEPSyncRequestDTO bulkRequest) {
            BulkAEPSyncResponseDTO response = BulkAEPSyncResponseDTO.builder()
                    .requestId(bulkRequest.getRequestId())
                    .status("FAILURE")
                    .errorCode(ErrorCodes.REQUEST_VALIDATION_ERROR)
                    .errorMessage(errorMessage)
                    .build();
            flowLog().info("Came to handleValidationException - BulkAEPSYNC :::: {}", response);
            return ResponseEntity
                    .status(HttpStatus.BAD_REQUEST)
                    .body(response);
        }

        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiResponseDTO.failure(
                        ErrorCodes.REQUEST_VALIDATION_ERROR,
                        errorMessage
                ));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponseDTO<Void>> handleMessageNotReadable(
            HttpMessageNotReadableException ex) {

        flowLog().warn("Malformed request body: {}", ex.getMessage());

        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiResponseDTO.failure(ErrorCodes.MALFORMED_REQUEST,
                        "Request body is malformed or contains invalid data."));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponseDTO<Void>> handleMethodNotAllowed(
            HttpRequestMethodNotSupportedException ex) {

        flowLog().warn("Method not allowed: {}", ex.getMethod());

        return ResponseEntity
                .status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(ApiResponseDTO.failure(ErrorCodes.METHOD_NOT_ALLOWED,
                        "Request method '" + ex.getMethod() + "' is not supported."));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiResponseDTO<Void>> handleDataIntegrityViolation(
            DataIntegrityViolationException ex) {

        flowLog().error("Data integrity violation: {}", ex.getMostSpecificCause().getMessage());

        return ResponseEntity
                .status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(ApiResponseDTO.failure(ErrorCodes.DATABASE_CONSTRAINT_VIOLATION,
                        "A record with the same unique identifier already exists."));
    }
    
    @ExceptionHandler(org.hibernate.exception.ConstraintViolationException.class)
    public ResponseEntity<ApiResponseDTO<Void>> handleHibernateConstraintViolation(
            org.hibernate.exception.ConstraintViolationException ex) {

        flowLog().error("Hibernate constraint violation: {}", ex.getMessage());

        return ResponseEntity
                .status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(ApiResponseDTO.failure(
                		ErrorCodes.DATABASE_CONSTRAINT_VIOLATION,"Database constraint violation occurred."));
    }
    
    @ExceptionHandler(JpaSystemException.class)
    public ResponseEntity<ApiResponseDTO<Void>> handleJpaSystemException(
            JpaSystemException ex) {

        flowLog().error("JPA system exception", ex);

        return ResponseEntity
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResponseDTO.failure(ErrorCodes.JPA_SYSTEM_ERROR, "Persistence layer error occurred."));
    }

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<ApiResponseDTO<Void>> handleResourceNotFoundException(
            ResourceNotFoundException ex) {

        flowLog().warn("Resource not found: {}", ex.getMessage());

        // Propagate the code the thrower chose - callers rely on it to tell causes apart.
        return ResponseEntity
                .status(HttpStatus.NOT_FOUND)
                .body(ApiResponseDTO.failure(ex.getErrorCode(), "The requested resource was not found."));
    }

    @ExceptionHandler(KeyNotProvisionedException.class)
    public ResponseEntity<ApiResponseDTO<Void>> handleKeyNotProvisioned(
            KeyNotProvisionedException ex) {

        flowLog().error("Key not provisioned - peer must push the key version before resending: {}",
                ex.getMessage());

        return ResponseEntity
                .status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(ApiResponseDTO.failure(ex.getErrorCode(),
                        "The required key is not provisioned. Please sync the key and retry."));
    }

    @ExceptionHandler(BadRequestException.class)
    public ResponseEntity<ApiResponseDTO<Void>> handleBadRequestException(
            BadRequestException ex) {

        flowLog().warn("Bad request: {}", ex.getMessage());

        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiResponseDTO.failure(
                        ex.getErrorCode() != null ? ex.getErrorCode() : ErrorCodes.BAD_REQUEST,
                        "The request contains invalid or unsupported data."));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponseDTO<Void>> handleGenericException(Exception ex) {

        flowLog().error("Unexpected error occurred", ex);

        return ResponseEntity
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResponseDTO.failure(  ErrorCodes.INTERNAL_PROCESSING_ERROR,
                		"An unexpected error occurred. Please contact support."));
    }
}