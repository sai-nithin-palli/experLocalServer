package com.dgca.bcas.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** syncAirportDetails request: received from Central and forwarded unchanged to the device vendor. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AirportSyncRequestDTO {

    @NotBlank(message = "requestId must not be blank")
    private String requestId;

    // Encrypted JSON of airportCode, airportName and airportIndex
    @NotBlank(message = "airportDetails must not be blank")
    private String airportDetails;

    @NotBlank(message = "serviceName must not be blank")
    @Pattern(regexp = "^syncAirportDetails$", message = "serviceName must be syncAirportDetails")
    private String serviceName;

    // Spelled "requestIdentifire" as in the contract - this is the JSON key, do not correct the spelling
    @NotBlank(message = "requestIdentifire must not be blank")
    @Pattern(regexp = "^bcasterminal$", message = "requestIdentifire must be bcasterminal")
    private String requestIdentifire;
}
