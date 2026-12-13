package com.dgca.bcas.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;

import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.dgca.bcas.constants.SecurityConstants;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.exception.ResourceNotFoundException;
import com.dgca.bcas.logging.FlowLoggers;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@Component
@Order(1)
public class SignatureVerificationFilter extends OncePerRequestFilter {
    private static Logger flowLog() {
        return FlowLoggers.current(SignatureVerificationFilter.class);
    }

    /*
     * Must match KeyManagementController's mapping exactly. getServletPath()
     * excludes the
     * /BCAS context path, so this is the bare mapping - a mismatch here silently
     * disables
     * signature verification on the endpoint.
     */
    private static final String KEY_STORAGE_PATH = "/setEncryptionKey";

    private final KeyManagementService keyManagementService;
    private final SyncEndpointSourceResolver sourceResolver;
    private final ObjectMapper objectMapper;
    private final ObjectWriter canonicalJsonWriter;

    @Value("${signature.algorithm:SHA256withRSA}")
    private String signingAlg;

    public SignatureVerificationFilter(
            KeyManagementService keyManagementService,
            SyncEndpointSourceResolver sourceResolver,
            ObjectMapper objectMapper,
            @Qualifier("canonicalJsonWriter") ObjectWriter canonicalJsonWriter) {

        this.keyManagementService = keyManagementService;
        this.sourceResolver = sourceResolver;
        this.objectMapper = objectMapper;
        this.canonicalJsonWriter = canonicalJsonWriter;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {

        String servletPath = request.getServletPath();
        Optional<KeySource> sourceOpt = sourceResolver.resolve(servletPath);
        boolean keyStorageRequest = KEY_STORAGE_PATH.equals(servletPath);

        if (sourceOpt.isEmpty() && !keyStorageRequest) {
            flowLog().debug("Path is not protected by signature filter: {}", servletPath);
            filterChain.doFilter(request, response);
            return;
        }

        CachedBodyHttpServletRequest wrapped = new CachedBodyHttpServletRequest(request);

        String keyVersion = wrapped.getHeader(SecurityConstants.HEADER_KEY_VERSION);
        String signingAlgorithm = wrapped.getHeader(SecurityConstants.HEADER_SIGNING_ALGORITHM);
        String signatureHeader = wrapped.getHeader(SecurityConstants.HEADER_SIGNATURE);
        String vendorCode = wrapped.getHeader(SecurityConstants.HEADER_VENDOR_CODE);

        KeySource source = sourceOpt.orElseGet(
                () -> hasText(vendorCode) ? KeySource.VENDOR : KeySource.CENTRAL);

        if (!hasText(signatureHeader)) {
            flowLog().warn("Missing X-Signature header, path={}", servletPath);
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Missing X-Signature header");
            return;
        }

        if (!hasText(keyVersion)) {
            flowLog().warn("Missing X-Key-Version header, path={}", servletPath);
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Missing X-Key-Version header");
            return;
        }

        if (source == KeySource.VENDOR && !hasText(vendorCode)) {
            flowLog().warn("Missing X-Vendor-Code header for vendor endpoint, path={}", servletPath);
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Missing X-Vendor-Code header");
            return;
        }

        byte[] body = wrapped.getCachedBody();

        flowLog().info("Verifying signature. path={}, source={}, vendorCode={}, keyVersion={}, bodyBytes={}",
                servletPath, source, vendorCode, keyVersion, body.length);

        try {
            PublicKey publicKey = keyManagementService.getVerificationPublicKey(source, vendorCode, keyVersion);

            if (!hasText(signingAlgorithm)) {
                signingAlgorithm = signingAlg;
            }

            if (!signingAlg.equalsIgnoreCase(signingAlgorithm)) {
                response.sendError(HttpServletResponse.SC_BAD_REQUEST, "Unsupported signing algorithm");
                return;
            }

            byte[] signatureBytes = Base64.getDecoder().decode(signatureHeader);

            // Try canonical JSON first (matches how SignedRestClient signs outbound),
            // then fall back to raw bytes (Postman / direct callers that sign raw JSON).
            if (!verifyWithBytes(publicKey, signingAlgorithm, canonicalBytes(body), signatureBytes)
                    && !verifyWithBytes(publicKey, signingAlgorithm, body, signatureBytes)) {

                flowLog().warn(
                        "Signature verification FAILED (canonical + raw). source={}, vendorCode={}, keyVersion={}",
                        source, vendorCode, keyVersion);
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Invalid signature");
                return;
            }

            flowLog().info("Signature verified. source={}, vendorCode={}", source, vendorCode);

            String verifiedVendorCode = source == KeySource.VENDOR
                    ? vendorCode.trim().toUpperCase(Locale.ROOT)
                    : SecurityConstants.NA_VENDOR_CODE;

            wrapped.setAttribute(SecurityConstants.VERIFIED_KEY_SOURCE, source);
            wrapped.setAttribute(SecurityConstants.VERIFIED_VENDOR_CODE, verifiedVendorCode);

        } catch (ResourceNotFoundException ex) {

            flowLog().error("Signing key version not provisioned: {}", ex.getMessage());
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED,
                    "Unknown signing key version. Please sync the signing key and retry.");
            return;
        } catch (Exception e) {
            flowLog().error("Error verifying signature, path={}", servletPath, e);
            response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Error verifying signature");
            return;
        }

        filterChain.doFilter(wrapped, response);
    }

    /**
     * Verifies a signature against the given bytes.
     * Returns false (instead of throwing) on verification failure so the caller can
     * fall through to the next candidate byte-representation.
     */
    private boolean verifyWithBytes(PublicKey publicKey, String algorithm,
            byte[] data, byte[] signatureBytes) {
        if (data == null || data.length == 0) {
            return false;
        }
        try {
            Signature sig = Signature.getInstance(algorithm);
            sig.initVerify(publicKey);
            sig.update(data);
            return sig.verify(signatureBytes);
        } catch (Exception ex) {
            flowLog().debug("Signature verification attempt failed: {}", ex.getMessage());
            return false;
        }
    }

    /**
     * Returns the canonical JSON representation of the raw body bytes.
     * Canonical = sorted keys, no pretty-print, deterministic output.
     */
    private byte[] canonicalBytes(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            return new byte[0];
        }
        try {
            return canonicalJsonWriter
                    .writeValueAsString(objectMapper.readValue(rawBody, Object.class))
                    .getBytes(StandardCharsets.UTF_8);
        } catch (IOException ex) {
            flowLog().debug("Could not produce canonical JSON, will try raw: {}", ex.getMessage());
            return new byte[0];
        }
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
