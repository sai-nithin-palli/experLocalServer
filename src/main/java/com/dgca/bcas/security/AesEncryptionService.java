package com.dgca.bcas.security;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class AesEncryptionService implements KeyCipherService{

    private static final String AES_ALGORITHM = "AES";
    private static final String AES_TRANSFORMATION = "AES/GCM/NoPadding";

    private static final int GCM_TAG_LENGTH = 128;
    private static final int IV_LENGTH = 12;

    private final String keyCipherSecret;

    private final SecureRandom secureRandom = new SecureRandom();

    public AesEncryptionService(
            @Value("${bcas.key-cipher.secret}") String keyCipherSecret) {

        if (keyCipherSecret == null
                || keyCipherSecret.getBytes(StandardCharsets.UTF_8).length != 32) {
            throw new IllegalStateException(
                    "bcas.key-cipher.secret must be exactly 32 bytes (AES-256)");
        }
        this.keyCipherSecret = keyCipherSecret;
    }

    public String encrypt(String plainText) {
        try {
            if (plainText == null) {
                return null;
            }

            byte[] iv = new byte[IV_LENGTH];
            secureRandom.nextBytes(iv);

            SecretKeySpec secretKeySpec = new SecretKeySpec(
                    keyCipherSecret.getBytes(StandardCharsets.UTF_8),
                    AES_ALGORITHM
            );

            Cipher cipher = Cipher.getInstance(AES_TRANSFORMATION);
            GCMParameterSpec gcmParameterSpec = new GCMParameterSpec(GCM_TAG_LENGTH, iv);

            cipher.init(Cipher.ENCRYPT_MODE, secretKeySpec, gcmParameterSpec);

            byte[] encryptedBytes = cipher.doFinal(plainText.getBytes(StandardCharsets.UTF_8));

            byte[] encryptedDataWithIv = new byte[IV_LENGTH + encryptedBytes.length];

            System.arraycopy(iv, 0, encryptedDataWithIv, 0, IV_LENGTH);
            System.arraycopy(encryptedBytes, 0, encryptedDataWithIv, IV_LENGTH, encryptedBytes.length);

            return Base64.getEncoder().encodeToString(encryptedDataWithIv);

        } catch (Exception ex) {
            throw new RuntimeException("Error occurred while encrypting data", ex);
        }
    }

    public String decrypt(String encryptedText) {
        try {
            if (encryptedText == null) {
                return null;
            }

            byte[] encryptedDataWithIv = Base64.getDecoder().decode(encryptedText);

            byte[] iv = new byte[IV_LENGTH];
            byte[] encryptedBytes = new byte[encryptedDataWithIv.length - IV_LENGTH];

            System.arraycopy(encryptedDataWithIv, 0, iv, 0, IV_LENGTH);
            System.arraycopy(encryptedDataWithIv, IV_LENGTH, encryptedBytes, 0, encryptedBytes.length);

            SecretKeySpec secretKeySpec = new SecretKeySpec(
                    keyCipherSecret.getBytes(StandardCharsets.UTF_8),
                    AES_ALGORITHM
            );

            Cipher cipher = Cipher.getInstance(AES_TRANSFORMATION);
            GCMParameterSpec gcmParameterSpec = new GCMParameterSpec(GCM_TAG_LENGTH, iv);

            cipher.init(Cipher.DECRYPT_MODE, secretKeySpec, gcmParameterSpec);

            byte[] decryptedBytes = cipher.doFinal(encryptedBytes);

            return new String(decryptedBytes, StandardCharsets.UTF_8);

        } catch (Exception ex) {
            throw new RuntimeException("Error occurred while decrypting data", ex);
        }
    }
    public String encryptWithKey(
            String plainText,
            String secretKey) {

        try {
            byte[] decodedSecretKey =
                    Base64.getDecoder().decode(secretKey);

            if (decodedSecretKey.length != 32) {
                throw new IllegalArgumentException(
                        "Invalid AES key length. Expected 32 bytes, got "
                                + decodedSecretKey.length
                );
            }

            byte[] iv = new byte[IV_LENGTH];
            secureRandom.nextBytes(iv);

            SecretKeySpec secretKeySpec =
                    new SecretKeySpec(
                            decodedSecretKey,
                            AES_ALGORITHM
                    );

            Cipher cipher =
                    Cipher.getInstance(AES_TRANSFORMATION);

            GCMParameterSpec gcmParameterSpec =
                    new GCMParameterSpec(
                            GCM_TAG_LENGTH,
                            iv
                    );

            cipher.init(
                    Cipher.ENCRYPT_MODE,
                    secretKeySpec,
                    gcmParameterSpec
            );

            byte[] encryptedBytes =
                    cipher.doFinal(
                            plainText.getBytes(StandardCharsets.UTF_8)
                    );

            byte[] encryptedDataWithIv =
                    new byte[IV_LENGTH + encryptedBytes.length];

            System.arraycopy(
                    iv,
                    0,
                    encryptedDataWithIv,
                    0,
                    IV_LENGTH
            );

            System.arraycopy(
                    encryptedBytes,
                    0,
                    encryptedDataWithIv,
                    IV_LENGTH,
                    encryptedBytes.length
            );

            return Base64.getEncoder()
                    .encodeToString(encryptedDataWithIv);

        } catch (Exception ex) {
            throw new RuntimeException(
                    "Error occurred while encrypting data using supplied key",
                    ex
            );
        }
    }
    
    public String decryptWithKey(String encryptedText, String secretKey) {
        try {
            if (encryptedText == null || encryptedText.isBlank()) {
                throw new IllegalArgumentException(
                        "Encrypted text must not be null or blank"
                );
            }

            if (secretKey == null || secretKey.isBlank()) {
                throw new IllegalArgumentException(
                        "Secret key must not be null or blank"
                );
            }

            byte[] combinedData = Base64.getDecoder().decode(encryptedText);

            if (combinedData.length <= IV_LENGTH) {
                throw new IllegalArgumentException(
                        "Invalid encrypted payload: IV or ciphertext is missing"
                );
            }

            byte[] iv = Arrays.copyOfRange(
                    combinedData,
                    0,
                    IV_LENGTH
            );

            byte[] cipherText = Arrays.copyOfRange(
                    combinedData,
                    IV_LENGTH,
                    combinedData.length
            );

            byte[] decodedSecretKey =
                    Base64.getDecoder().decode(secretKey);

            if (decodedSecretKey.length != 32) {
                throw new IllegalArgumentException(
                        "Invalid AES key length. Expected a 32-byte AES-256 key"
                );
            }

            SecretKeySpec secretKeySpec =
                    new SecretKeySpec(decodedSecretKey, AES_ALGORITHM);

            GCMParameterSpec gcmParameterSpec =
                    new GCMParameterSpec(GCM_TAG_LENGTH, iv);

            Cipher cipher = Cipher.getInstance(AES_TRANSFORMATION);

            cipher.init(
                    Cipher.DECRYPT_MODE,
                    secretKeySpec,
                    gcmParameterSpec
            );

            byte[] decryptedBytes = cipher.doFinal(cipherText);

            return new String(decryptedBytes, StandardCharsets.UTF_8);

        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException(
                    "Unable to decrypt data using the supplied secret key",
                    ex
            );
        }
    }
    
}

