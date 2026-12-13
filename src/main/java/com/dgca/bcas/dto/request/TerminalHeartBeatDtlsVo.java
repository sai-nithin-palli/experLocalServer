package com.dgca.bcas.dto.request;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Plain terminal heartbeat details; serialized to JSON and encrypted into
 * TerminalHeartBeatRequestDTO.terminalHeartBeatDtlsVo before it is sent to Central.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TerminalHeartBeatDtlsVo {

    private String terminalCode;

    private String airportCode;

    // yyyy-MM-dd HH:mm:ss, local server time when the heartbeat is built
    private String serverTime;
}
