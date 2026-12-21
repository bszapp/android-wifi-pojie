package io.github.bszapp.wifitoolbox.service;

import io.github.bszapp.wifitoolbox.contract.terminal.TerminalMcpStatus;

oneway interface ITerminalManagerCallback {
    void onAliveTerminalIdsChanged(long generation, in long[] terminalIds);
    void onTerminalLogRangeChanged(
        long terminalId,
        long generation,
        long oldestAvailableId,
        long latestId,
        int lineCount
    );
    void onTerminalMcpStatusChanged(in TerminalMcpStatus status);
}
