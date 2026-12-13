// com.dgca.bcas.converter.KeySourceConverter
package com.dgca.bcas.converter;

import com.dgca.bcas.enums.KeySource;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

@Converter(autoApply = true)
public class KeySourceConverter implements AttributeConverter<KeySource, String> {

    @Override
    public String convertToDatabaseColumn(KeySource attribute) {
        return attribute == null ? null : attribute.name();
    }

    @Override
    public KeySource convertToEntityAttribute(String dbData) {
        return dbData == null ? null : KeySource.valueOf(dbData);
    }
}