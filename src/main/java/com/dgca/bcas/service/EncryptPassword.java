package com.dgca.bcas.service;

import org.jasypt.util.text.AES256TextEncryptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Offline helper: produces the ENC(...) value for application.properties.
 * Usage: java ... EncryptPassword <jasyptMasterKey> <valueToEncrypt>
 */
public final class EncryptPassword {

    private static final Logger log = LoggerFactory.getLogger(EncryptPassword.class);

    private EncryptPassword() {
    }

    public static void main(String[] args) {
        if (args.length != 2) {
            log.error("Usage: EncryptPassword <jasyptMasterKey> <valueToEncrypt>");
            return;
        }

        AES256TextEncryptor encryptor = new AES256TextEncryptor();
        encryptor.setPassword(args[0]);

        String encrypted = encryptor.encrypt(args[1]);
        log.info("Encrypted Value: ENC({})", encrypted);
    }
}
