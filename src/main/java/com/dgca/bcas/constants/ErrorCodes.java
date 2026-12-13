package com.dgca.bcas.constants;

public class ErrorCodes {

	private ErrorCodes() {
	}
	
	public static final String REST_API_SUCCESS = "BCAS0001";
	
	public static final String REQUEST_VALIDATION_ERROR = "BCAS0100";
	public static final String RECORD_COUNT_MISMATCH = "BCAS0101";
	public static final String FAILED_TO_SAVE_PAYLOAD = "BCAS0102";
	public static final String FAILED_TO_CREATE_INBOX_ENTRY = "BCAS0103";
	public static final String DATABASE_CONSTRAINT_VIOLATION = "BCAS0104";
	public static final String INTERNAL_PROCESSING_ERROR = "BCAS0105";
	public static final String MALFORMED_REQUEST = "BCAS0106";
	public static final String JPA_SYSTEM_ERROR = "BCAS0107";
	public static final String RESOURCE_NOT_FOUND = "BCAS0108";
	public static final String BAD_REQUEST = "BCAS0109";
	public static final String METHOD_NOT_ALLOWED = "BCAS0110";
	
	public static final String INVALID_TRANSACTION_TYPE = "BCAS0111";
	public static final String AEP_ALREADY_EXISTS = "BCAS0112";
	public static final String AEP_NOT_FOUND = "BCAS0113";
	public static final String TERMINAL_NOT_FOUND = "BCAS0114";
	public static final String ZONE_NOT_FOUND = "BCAS0115";
	public static final String INVALID_AEP_STATUS = "BCAS0116";

	public static final String UNKNOWN_SIGNING_KEY_VERSION = "BCAS0117";
	public static final String UNKNOWN_SECRET_KEY_VERSION = "BCAS0118";
	public static final String KEY_VERSION_CONFLICT = "BCAS0119";
	public static final String KEY_DECRYPTION_FAILED = "BCAS0120";

}
