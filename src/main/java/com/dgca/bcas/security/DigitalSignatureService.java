package com.dgca.bcas.security;

import com.dgca.bcas.logging.FlowLoggers;

import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.Signature;
import java.util.Base64;

import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class DigitalSignatureService
{
    private static Logger flowLog() {
        return FlowLoggers.current(DigitalSignatureService.class);
    }

    @Value("${signature.algorithm:SHA256withRSA}")
    private String signingAlgorithm;

    public String sign(String payload, PrivateKey privateKey) {
        try {
            Signature signature = Signature.getInstance(signingAlgorithm);
            signature.initSign(privateKey);
            signature.update(payload.getBytes(StandardCharsets.UTF_8));

            String signedValue = Base64.getEncoder().encodeToString(signature.sign());
            flowLog().info("[DigitalSignatureService] Signed outbound request. payloadBytes={}",
                    payload.getBytes(StandardCharsets.UTF_8).length);

            return signedValue;

        } catch (Exception ex) {
            throw new IllegalStateException("Failed to sign payload", ex);
        }
    }
}
