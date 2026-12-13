package com.dgca.bcas.converter;

import com.dgca.bcas.enums.StorageType;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

@Converter(autoApply = true)
public class StorageTypeConverter implements AttributeConverter<StorageType, Integer> {

    @Override
    public Integer convertToDatabaseColumn(StorageType attribute) {
        return attribute == null ? null : attribute.getValue();
    }

    @Override
    public StorageType convertToEntityAttribute(Integer dbData) {
        return dbData == null ? null : StorageType.fromValue(dbData);
    }
}
