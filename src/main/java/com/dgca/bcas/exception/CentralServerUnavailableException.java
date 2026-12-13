package com.dgca.bcas.exception;

public class CentralServerUnavailableException extends RuntimeException {
	
    public CentralServerUnavailableException(String message) {
        super(message);
    }

    public CentralServerUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }

}
