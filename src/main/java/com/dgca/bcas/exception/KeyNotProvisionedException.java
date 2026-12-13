package com.dgca.bcas.exception;

@SuppressWarnings("serial")
public class KeyNotProvisionedException extends RuntimeException {

    private final String errorCode;

    public KeyNotProvisionedException(String errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public String getErrorCode() {
        return errorCode;
    }
}
