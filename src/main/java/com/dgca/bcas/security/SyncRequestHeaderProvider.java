package com.dgca.bcas.security;

import static com.dgca.bcas.constants.HttpHeaderConstants.SECRET_KEY_VERSION;

import org.springframework.stereotype.Component;

import com.dgca.bcas.constants.SecurityConstants;
import com.dgca.bcas.enums.KeySource;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class SyncRequestHeaderProvider {

    private final HttpServletRequest httpServletRequest;
    
    public String getSecretKeyVersion() {
        return normalize(
                httpServletRequest.getHeader(
                        SECRET_KEY_VERSION
                )
        );
    }

    private String normalize(String value) {
        if (value == null) {
            return null;
        }

        String normalizedValue = value.trim();

        return normalizedValue.isEmpty()
                ? null
                : normalizedValue;
    }
    
    public KeySource getVerifiedKeySource() {
        Object value = httpServletRequest.getAttribute(
                SecurityConstants.VERIFIED_KEY_SOURCE
        );

        if (value instanceof KeySource keySource) {
            return keySource;
        }

        throw new IllegalStateException(
                "Verified key source is missing"
        );
    }
    
    public String getVerifiedVendorCode() {
        Object value = httpServletRequest.getAttribute(
                SecurityConstants.VERIFIED_VENDOR_CODE
        );

        if (value == null) {
            return null;
        }

        String vendorCode = value.toString().trim();

        return vendorCode.isEmpty() ? null : vendorCode;
    }
}