package com.dgca.bcas.converter;

import com.dgca.bcas.enums.SyncType;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

@Converter(autoApply = true)
public class SyncTypeConverter implements AttributeConverter<SyncType, Integer> {

    @Override
    public Integer convertToDatabaseColumn(SyncType attribute) {
        return attribute == null ? null : attribute.getValue();
    }

    @Override
    public SyncType convertToEntityAttribute(Integer dbData) {
        return dbData == null ? null : SyncType.fromValue(dbData);
    }
}
