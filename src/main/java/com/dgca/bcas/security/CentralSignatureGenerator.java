package com.dgca.bcas.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;

import org.springframework.stereotype.Component;

@Component
public class CentralSignatureGenerator {

    public String generateSignature(
            String payload,
            String base64PrivateKey) throws GeneralSecurityException {

        byte[] keyBytes = Base64.getDecoder().decode(base64PrivateKey);

        PrivateKey privateKey =
                KeyFactory.getInstance("RSA")
                        .generatePrivate(
                                new PKCS8EncodedKeySpec(keyBytes));

        Signature signature =
                Signature.getInstance("SHA256withRSA");

        signature.initSign(privateKey);

        signature.update(
                payload.getBytes(StandardCharsets.UTF_8));

        return Base64.getEncoder()
                .encodeToString(signature.sign());
    }
}