package io.github.bszapp.wifitoolbox.service;

import android.os.ParcelFileDescriptor;
import android.view.Surface;
import io.github.bszapp.wifitoolbox.service.ICameraPreviewCallback;
import io.github.bszapp.wifitoolbox.contract.container.ContainerOperationRequest;
import io.github.bszapp.wifitoolbox.contract.container.ContainerState;
import io.github.bszapp.wifitoolbox.contract.androidapi.AndroidApiRequest;
import io.github.bszapp.wifitoolbox.contract.androidapi.AndroidApiResponse;
import io.github.bszapp.wifitoolbox.contract.startup.StartupInfo;
import io.github.bszapp.wifitoolbox.service.IMainServiceCallback;
import io.github.bszapp.wifitoolbox.service.IServiceLogCallback;
import io.github.bszapp.wifitoolbox.service.ITerminalManagerCallback;
import io.github.bszapp.wifitoolbox.service.ITaskLogCallback;
import io.github.bszapp.wifitoolbox.service.IContainerSystemCallback;
import io.github.bszapp.wifitoolbox.service.IHashcatCallback;
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatLaunch;
import io.github.bszapp.wifitoolbox.contract.terminal.TerminalMcpConfiguration;
import io.github.bszapp.wifitoolbox.contract.terminal.TerminalMcpStatus;

interface IMainService {
    void initializeStartupInfo(in StartupInfo startupInfo);
    boolean connect();
    boolean isAlive();
    StartupInfo getStartupInfo();
    AndroidApiResponse executeAndroidApi(in AndroidApiRequest request);

    ContainerState getContainerState();
    boolean executeContainerOperation(in ContainerOperationRequest request, in ParcelFileDescriptor archive);
    void interruptContainerOperation(long operationId);
    void registerContainerSystemCallback(IContainerSystemCallback cb);
    void unregisterContainerSystemCallback(IContainerSystemCallback cb);

    long[] getServiceLogRange();
    long[] getSystemWifiLogRange();
    ParcelFileDescriptor getServiceLogs(long fromIdInclusive, long toIdInclusive);
    oneway void clearServiceLogs();
    ParcelFileDescriptor getSystemWifiLogs(long fromIdInclusive, long toIdInclusive);
    oneway void clearSystemWifiLogs();
    void registerServiceLogCallback(IServiceLogCallback cb);
    void unregisterServiceLogCallback(IServiceLogCallback cb);

    long[] getAliveTerminalIds();
    long getAliveTerminalGeneration();
    //TODO:Count？不应该只有日志id的范围吗
    long[] getTerminalLogRange(long terminalId);
    String getTerminalInputPrompt(long terminalId);
    ParcelFileDescriptor getTerminalLogs(long terminalId, long fromIdInclusive, long toIdInclusive);
    void createServiceTerminal();
    oneway void clearTerminalLogs(long terminalId);//TODO:oneway是啥
    oneway void sendTerminalInput(long terminalId, String text);
    oneway void stopTerminal(long terminalId);
    void registerTerminalManagerCallback(ITerminalManagerCallback cb);
    void unregisterTerminalManagerCallback(ITerminalManagerCallback cb);
    TerminalMcpStatus getTerminalMcpStatus();
    TerminalMcpStatus configureTerminalMcp(in TerminalMcpConfiguration configuration);

    long[] getTaskLogRange();
    ParcelFileDescriptor getTaskLogs(long fromIdInclusive, long toIdInclusive);
    oneway void clearTaskLogs();
    void registerTaskLogCallback(ITaskLogCallback cb);
    void unregisterTaskLogCallback(ITaskLogCallback cb);

    void startHashcat(in HashcatLaunch request, in ParcelFileDescriptor inputs);
    String startHashcatSpeedTest(in ParcelFileDescriptor program, String mode, String protocol, String credential);
    boolean pauseHashcat(String taskId);
    void resumeHashcat(in HashcatLaunch request, in ParcelFileDescriptor inputs);
    ParcelFileDescriptor getHashcatTask(String taskId);
    ParcelFileDescriptor getHashcatMemory();
    // UUID 分页，单次最多 64 项，避免历史数量增长占用 Binder 事务。
    String[] getHashcatTaskIds(int offset);
    void registerHashcatCallback(IHashcatCallback cb);
    void unregisterHashcatCallback(IHashcatCallback cb);
    boolean prepareHashcatShutdown();
    ParcelFileDescriptor getHashcatKernelStatus(String programHash);
    void compileHashcatKernels(String programHash, in ParcelFileDescriptor program);
    void clearHashcatKernels();
    long deleteHashcat(String taskId);

    void shutdown();
    void registerCallback(IMainServiceCallback cb);
    void unregisterCallback(IMainServiceCallback cb);

    // 追加在末尾，保持已有事务编号；仅在确认服务版本不旧后调用。
    long getContainerVersionCode();
    // width / height / sensorOrientation；只传 Surface 句柄，不传视频字节。
    int[] getRearCameraConfiguration();
    void startCameraPreview(String sessionId, in Surface preview, in Surface analysis, ICameraPreviewCallback callback);
    void stopCameraPreview(String sessionId);
    @nullable ParcelFileDescriptor getWorldSnapshot(long revision);
    ParcelFileDescriptor patchWorld(in ParcelFileDescriptor patch);
    void worldAction(long module, int action, String argument, String value);
    ParcelFileDescriptor transactWorldModule(long module,
        in ParcelFileDescriptor request, in @nullable ParcelFileDescriptor attachment);
}
