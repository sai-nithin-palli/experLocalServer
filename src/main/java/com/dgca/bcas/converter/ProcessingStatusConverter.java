package com.dgca.bcas.converter;

import com.dgca.bcas.enums.ProcessingStatus;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

@Converter(autoApply = true)
public class ProcessingStatusConverter implements AttributeConverter<ProcessingStatus, Integer> {

    @Override
    public Integer convertToDatabaseColumn(ProcessingStatus attribute) {
        return attribute == null ? null : attribute.getValue();
    }

    @Override
    public ProcessingStatus convertToEntityAttribute(Integer dbData) {
        return dbData == null ? null : ProcessingStatus.fromValue(dbData);
    }
}
