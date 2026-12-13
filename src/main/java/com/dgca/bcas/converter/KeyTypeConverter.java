// com.dgca.bcas.converter.KeyTypeConverter
package com.dgca.bcas.converter;

import com.dgca.bcas.enums.KeyType;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

@Converter(autoApply = true)
public class KeyTypeConverter implements AttributeConverter<KeyType, String> {

    @Override
    public String convertToDatabaseColumn(KeyType attribute) {
        return attribute == null ? null : attribute.name();
    }

    @Override
    public KeyType convertToEntityAttribute(String dbData) {
        return dbData == null ? null : KeyType.fromString(dbData);
    }
}