package com.dgca.bcas.security;

import java.security.PrivateKey;

public record OwnKeyDetails(PrivateKey privateKey, String keyVersion) {
}