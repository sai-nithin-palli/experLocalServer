package com.dgca.bcas.converter;

import com.dgca.bcas.enums.SyncStatus;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

@Converter(autoApply = true)
public class SyncStatusConverter implements AttributeConverter<SyncStatus, Integer> {

    @Override
    public Integer convertToDatabaseColumn(SyncStatus attribute) {
        return attribute == null ? null : attribute.getValue();
    }

    @Override
    public SyncStatus convertToEntityAttribute(Integer dbData) {
        return dbData == null ? null : SyncStatus.fromValue(dbData);
    }
}
