package com.dgca.bcas.constants;

public final class SecurityConstants {

    public static final String HEADER_SIGNATURE =
            "X-Signature";

    public static final String HEADER_KEY_VERSION =
            "X-Key-Version";

    public static final String HEADER_SIGNING_ALGORITHM =
            "X-Signing-Algorithm";

    public static final String HEADER_VENDOR_CODE =
            "X-Vendor-Code";

    public static final String HEADER_SECRET_KEY_VERSION =
            "X-Secret-Key-Version";

    public static final String HEADER_IV =
            "X-IV";

    public static final String VERIFIED_KEY_SOURCE =
            "VERIFIED_KEY_SOURCE";

    public static final String VERIFIED_VENDOR_CODE =
            "VERIFIED_VENDOR_CODE";

    public static final String SIGNATURE_ALGORITHM =
            "SHA256withRSA";

    public static final String NA_VENDOR_CODE = "NA";

    private SecurityConstants() {
    }
}