package com.dgca.bcas.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;

@Configuration
public class CanonicalJsonConfig {

    @Bean(name = "canonicalJsonWriter")
    public ObjectWriter canonicalJsonWriter() {

        ObjectMapper canonicalMapper =
                JsonMapper.builder()
                        .enable(
                                MapperFeature
                                        .SORT_PROPERTIES_ALPHABETICALLY
                        )
                        .enable(
                                SerializationFeature
                                        .ORDER_MAP_ENTRIES_BY_KEYS
                        )
                        .disable(
                                SerializationFeature.INDENT_OUTPUT
                        )
                        .findAndAddModules()
                        .build();

        return canonicalMapper.writer();
    }
}