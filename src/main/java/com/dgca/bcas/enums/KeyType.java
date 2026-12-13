package com.dgca.bcas.enums;

import com.fasterxml.jackson.annotation.JsonCreator;

// Constant names are an external contract: stored as-is in key_management.key_type and exchanged
// in setEncryptionKey keyDetails with Central and vendors, so they cannot follow the UPPER_CASE convention.
@SuppressWarnings("java:S115")
public enum KeyType {
    PUBLIC,
    SECRET,
    KEK,
    PRIVATE,
    Loc_Private,
    Cen_Public,
    Loc_Public,
    Ven_Public;

    @JsonCreator
    public static KeyType fromString(String value) {
        if (value == null) {
            return null;
        }
        for (KeyType type : KeyType.values()) {
            if (type.name().equalsIgnoreCase(value.trim())) {
                return type;
            }
        }
        return KeyType.valueOf(value.trim());
    }
}
