package com.dgca.bcas.dto.request;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

/** Terminal heartbeat sent from the local server to Central (syncTerminalHeartBeat). */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@ToString(exclude = "terminalHeartBeatDtlsVo")
public class TerminalHeartBeatRequestDTO {

    // Encrypted JSON of TerminalHeartBeatDtlsVo
    private String terminalHeartBeatDtlsVo;

    // Spelled "requestIdentifire" as in the Central contract - this is the JSON key, do not correct the spelling
    @Builder.Default
    private String requestIdentifire = "bcasterminal";

    @Builder.Default
    private String serviceName = "syncTerminalHeartBeat";
}
