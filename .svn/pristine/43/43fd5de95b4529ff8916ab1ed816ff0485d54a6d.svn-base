package com.dgca.bcas.converter;

import com.dgca.bcas.enums.DeviceSyncStatus;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

@Converter(autoApply = true)
public class DeviceSyncStatusConverter implements AttributeConverter<DeviceSyncStatus, Integer> {

    @Override
    public Integer convertToDatabaseColumn(DeviceSyncStatus attribute) {
        return attribute == null ? null : attribute.getValue();
    }

    @Override
    public DeviceSyncStatus convertToEntityAttribute(Integer dbData) {
        return dbData == null ? null : DeviceSyncStatus.fromValue(dbData);
    }
}
