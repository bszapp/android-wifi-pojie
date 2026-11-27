package io.github.bszapp.wifitoolbox.service;

import android.os.ParcelFileDescriptor;
import android.view.Surface;
import io.github.bszapp.wifitoolbox.service.ICameraPreviewCallback;
import io.github.bszapp.wifitoolbox.contract.container.ContainerOperationRequest;
import io.github.bszapp.wifitoolbox.contract.container.ContainerState;
import io.github.bszapp.wifitoolbox.contract.androidapi.AndroidApiRequest;
import io.github.bszapp.wifitoolbox.contract.androidapi.AndroidApiResponse;
import io.github.bszapp.wifitoolbox.contract.startup.StartupInfo;
import io.github.bszapp.wifitoolbox.contract.task.TaskStartRequest;
import io.github.bszapp.wifitoolbox.contract.task.TaskSnapshot;
import io.github.bszapp.wifitoolbox.contract.task.TaskUpdateRequest;
import io.github.bszapp.wifitoolbox.service.IMainServiceCallback;
import io.github.bszapp.wifitoolbox.service.IServiceLogCallback;
import io.github.bszapp.wifitoolbox.service.ITerminalManagerCallback;
import io.github.bszapp.wifitoolbox.service.ITaskManagerCallback;
import io.github.bszapp.wifitoolbox.service.IContainerSystemCallback;
import io.github.bszapp.wifitoolbox.service.IHashcatCallback;
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatLaunch;
import io.github.bszapp.wifitoolbox.contract.world.WorldConnectionStart;
import io.github.bszapp.wifitoolbox.contract.world.WorldWpsStart;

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

    void refreshSavedWifiNetworks();
    int saveWifiNetwork(String ssid, String password);
    boolean startWifiScan();
    void setWifiMode(int source);//TODO:为什么传这么多信息，服务不知道吗？下同
    void setWifiListDataSource(int source);
    void setMonitorCapture(boolean enabled, int frequencyMhz, boolean hopping);
    void clearMonitorCapture(boolean handshakesOnly);
    void interruptWifiModeSwitch(long operationId);
    void interruptMonitorClear(long operationId);
    void enterMonitorMode(String command);
    ParcelFileDescriptor getMonitorChanges(long sessionGeneration, long afterRevision);
    ParcelFileDescriptor getMonitorCommunicationRange();
    // ranges 为闭区间的起止 ID 对；去重后最多请求 100 条记录。
    ParcelFileDescriptor getMonitorCommunicationRecords(long sessionGeneration, in long[] ranges, String keyword);
    ParcelFileDescriptor searchMonitorCommunications(long sessionGeneration, String keyword, long afterId, long throughId);
    ParcelFileDescriptor getMonitorCommunicationDetail(long sessionGeneration, String bssid, String deviceMac, String recordId, long cursor, String channel);
    void exportMonitorPcap(String requestId, String mode, String bssid, String deviceMac, in String[] subtypeIds);
    void exportMonitorHandshakePcap(String requestId, String bssid, String deviceMac, String handshakeId);
    void exportMonitorDisconnectionPcap(String requestId, String bssid, String deviceMac, String disconnectionId);
    oneway void releaseMonitorPcapExport(String path);

    //TODO:不指定id就stop？
    //TODO:这啥，有用吗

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

    long startTask(in TaskStartRequest request);
    boolean stopTask(long taskId);
    boolean updateTask(long taskId, in TaskUpdateRequest update);
    long getCurrentTaskId();
    TaskSnapshot getTaskSnapshot(long taskId);
    ParcelFileDescriptor getWpsCapturedNetworks(long taskId, int fromIndex);
    long[] getTaskLogRange(long taskId);
    ParcelFileDescriptor getTaskLogs(long taskId, long fromIdInclusive, long toIdInclusive);
    long[] getGlobalTaskLogRange();
    ParcelFileDescriptor getGlobalTaskLogs(long fromIdInclusive, long toIdInclusive);
    oneway void clearTaskLogs();
    void registerTaskManagerCallback(ITaskManagerCallback cb);
    void unregisterTaskManagerCallback(ITaskManagerCallback cb);

    void startHashcat(in HashcatLaunch request, in ParcelFileDescriptor inputs);
    String startHashcatSpeedTest(in ParcelFileDescriptor program);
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
    long deleteHashcat(String taskId);

    ParcelFileDescriptor getWifiStateChunk(IMainServiceCallback cb, long generation, int chunkIndex);
    ParcelFileDescriptor getSavedWifiListChunk(IMainServiceCallback cb, long generation, int chunkIndex);
    ParcelFileDescriptor getWifiModeStateChunk(IMainServiceCallback cb, long generation, int chunkIndex);
    oneway void acknowledgeWifiState(IMainServiceCallback cb, long generation);
    oneway void acknowledgeSavedWifiList(IMainServiceCallback cb, long generation);
    oneway void acknowledgeWifiModeState(IMainServiceCallback cb, long generation);

    void shutdown();
    void registerCallback(IMainServiceCallback cb);
    void unregisterCallback(IMainServiceCallback cb);

    // 追加在末尾，保持已有事务编号；仅在确认服务版本不旧后调用。
    long getContainerVersionCode();
    // 字典只走流，事务编号追加；网络快照按最多 100 项分页。
    long runPskSecurityAudit(in TaskStartRequest request, in ParcelFileDescriptor dictionary);
    long joinPskSecurityAuditPool(in TaskStartRequest request);
    ParcelFileDescriptor getPskSecurityAuditNetworks(long taskId, int fromIndex);
    long[] getPskSecurityAuditTaskIds(int offset);
    // width / height / sensorOrientation；只传 Surface 句柄，不传视频字节。
    int[] getRearCameraConfiguration();
    void startCameraPreview(String sessionId, in Surface preview, in Surface analysis, ICameraPreviewCallback callback);
    void stopCameraPreview(String sessionId);
    void toggleSmartInterfaces();
    // 旧批量顶层任务事务保留编号；新服务拒绝调用，避免创建多个通用任务。
    long[] runPskSecurityAuditGroup(in TaskStartRequest request, in ParcelFileDescriptor dictionary, int taskCount);
    long[] joinPskSecurityAuditPoolGroup(in TaskStartRequest request, int taskCount);
    // 新事务只返回一个顶层弱密码检测任务 ID；taskCount 是内部测试记录数。
    long runPskSecurityAuditRecords(in TaskStartRequest request, in ParcelFileDescriptor dictionary, int taskCount);
    long joinPskSecurityAuditRecords(in TaskStartRequest request, int taskCount);
    void setMonitorFrequency(int frequencyMhz, boolean hopping);
    @nullable ParcelFileDescriptor getWorldSnapshot(String knownWorld, long revision);
    void editWorld(String world, int operation, long first, int firstPort, long second, int secondPort);
    void worldAction(String world, long module, int action, String argument, String value);
    @nullable String requestWorldScan(String world, long module);
    ParcelFileDescriptor getWorldScan(String world, long module);
    ParcelFileDescriptor getWorldManagedInputs(String world, long module);
    ParcelFileDescriptor getWorldCapture(String world, long module);
    long getWorldCaptureNonHandshakeBytes(String world, long module);
    ParcelFileDescriptor exportWorldCapture(String world, long module);
    ParcelFileDescriptor exportWorldCaptureRecord(String world, long module, String bssid, String device, String handshake, String disconnection, in String[] subtypes);
    ParcelFileDescriptor getWorldCaptureRecords(String world, long module, long session, in long[] ranges, String filter);
    ParcelFileDescriptor getWorldRecordUpdates(String world, long module, long after);
    ParcelFileDescriptor searchWorldRecords(String world, long module, long session, String keyword, long after, long through);
    ParcelFileDescriptor getWorldCaptureDetail(String world, long module, long session, String bssid, String mac, String record, long cursor, String channel);
    ParcelFileDescriptor getWorldCaptureChanges(String world, long module, long session, long revision);
    void startWorldConnection(String world, long module, in WorldConnectionStart request);
    ParcelFileDescriptor getWorldTasks(String world, long module);
    void stopWorldTask(String world, long module, long task);
    void startWorldWps(String world, long module, in WorldWpsStart request);
    long runWorldAuditPasswords(String world, long module, in TaskStartRequest request,
        in ParcelFileDescriptor dictionary, int taskCount);
    long joinWorldAuditPasswords(String world, long module, in TaskStartRequest request, int taskCount);
    long runWorldAuditPins(String world, long module, in TaskStartRequest request);
    long getWorldAuditCurrentTaskId(String world, long module);
    long[] getWorldAuditTaskIds(String world, long module, int offset);
    TaskSnapshot getWorldAuditTaskSnapshot(String world, long module, long task);
    ParcelFileDescriptor getWorldAuditRecords(String world, long module, long task, int fromIndex);
    long[] getWorldAuditLogRange(String world, long module, long task);
    ParcelFileDescriptor getWorldAuditLogs(String world, long module, long task,
        long fromIdInclusive, long toIdInclusive);
    boolean stopWorldAuditTask(String world, long module, long task);
    boolean updateWorldAuditTask(String world, long module, long task, in TaskUpdateRequest update);
    ParcelFileDescriptor getWorldTask(String world, long module, long task);
}
