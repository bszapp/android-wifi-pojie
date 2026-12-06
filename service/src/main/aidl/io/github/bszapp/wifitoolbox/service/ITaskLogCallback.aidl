package io.github.bszapp.wifitoolbox.service;

oneway interface ITaskLogCallback {
    void onTaskLogRangeChanged(
        long generation,
        long oldestAvailableId,
        long latestId,
        int lineCount
    );
}
