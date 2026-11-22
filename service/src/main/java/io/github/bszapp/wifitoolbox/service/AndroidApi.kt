@file:Suppress("DEPRECATION")

package io.github.bszapp.wifitoolbox.service

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.wifi.ScanResult
import android.net.wifi.SupplicantState
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Parcelable
import android.os.Process
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.androidapi.AndroidApiAction
import io.github.bszapp.wifitoolbox.contract.androidapi.AndroidApiKeys
import io.github.bszapp.wifitoolbox.contract.androidapi.AndroidApiRequest
import io.github.bszapp.wifitoolbox.contract.androidapi.AndroidApiResponse
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiConfigPatch
import java.lang.reflect.InvocationTargetException

/**
 * service 内唯一负责“单次调用 Android 系统 API”的全能类。
 * MainService 只把 AndroidApiRequest 转交给本类，不关心这里有多少业务动作。
 */
@SuppressLint("PrivateApi")
@Suppress("DEPRECATION")
class AndroidApi(
    internal val callerPackage: String = defaultCallerPackage(),
    private val serviceContext: Context? = null,
) {
    private val sdk = Build.VERSION.SDK_INT
    private val temporaryWifiNetworkLock = Any()
    private var activeTemporaryWifiNetworkRequest: TemporaryWifiNetworkRequest? = null

    /** 直接查询系统安装记录；不依赖 App 传入目录或创建 ActivityThread/Context。 */
    internal fun getApplicationInfo(packageName: String, userId: Int): ApplicationInfo = androidBusinessCall(
        operation = "读取应用安装信息",
        details = "package=$packageName userId=$userId",
        successMessage = { "已读取应用安装信息：package=$packageName userId=$userId" },
    ) {
        systemApi("IPackageManager.getApplicationInfo") {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java).invoke(null, "package") as? IBinder
                ?: error("PackageManager service 不存在")
            val manager = Class.forName("android.content.pm.IPackageManager\$Stub")
                .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                ?: error("IPackageManager.asInterface 返回 null")
            // Android 旧版 flags 为 int，新版为 long；按实际 Binder 接口选择。
            val method = Class.forName("android.content.pm.IPackageManager").methods.single { method ->
                val types = method.parameterTypes
                method.name == "getApplicationInfo" && types.size == 3 &&
                    types[0] == String::class.java && types[2] == Int::class.javaPrimitiveType &&
                    (types[1] == Int::class.javaPrimitiveType || types[1] == Long::class.javaPrimitiveType)
            }
            val result = if (method.parameterTypes[1] == Long::class.javaPrimitiveType) {
                method.invoke(manager, packageName, 0L, userId)
            } else {
                method.invoke(manager, packageName, 0, userId)
            }
            result as? ApplicationInfo
                ?: error("未找到应用安装信息：$packageName userId=$userId")
        }
    }

    fun execute(request: AndroidApiRequest): AndroidApiResponse =
        runCatching {
            when (request.action) {
                AndroidApiAction.WIFI_IS_ENABLED -> booleanResponse(isWifiEnabled())
                AndroidApiAction.WIFI_SET_ENABLED -> {
                    setWifiEnabled(request.arguments.getBoolean(AndroidApiKeys.ENABLED))
                    AndroidApiResponse.success()
                }
                AndroidApiAction.WIFI_GET_SCAN_RESULTS -> {
                    val results = ArrayList(getScanResults())
                    AndroidApiResponse.success(Bundle().apply {
                        putParcelableArrayList(AndroidApiKeys.SCAN_RESULTS, results)
                    })
                }
                AndroidApiAction.WIFI_GET_SAVED_LIST -> AndroidApiResponse.success(Bundle().apply {
                    putByteArray(AndroidApiKeys.SAVED_WIFI_LIST_BYTES, getSavedWifiListBytes())
                })
                AndroidApiAction.WIFI_SAVE_CONFIG -> {
                    val ssid = requireNotNull(request.arguments.getString(AndroidApiKeys.SSID))
                    val password = requireNotNull(request.arguments.getString(AndroidApiKeys.PASSWORD))
                    val expected = request.arguments.getInt(AndroidApiKeys.NETWORK_ID, -1)
                    val current = getSavedWifiList().firstOrNull { it.SSID == quoteWifiValue(ssid) }
                    require((current?.networkId ?: -1) == expected) { "系统配置已更改，请刷新后重试" }
                    booleanResponse((if (password.isEmpty()) saveOpenWifiNetwork(ssid) else saveWifiNetwork(ssid, password)) >= 0)
                }
                AndroidApiAction.WIFI_REMOVE_CONFIG -> booleanResponse(
                    removeWifiNetwork(request.arguments.getInt(AndroidApiKeys.NETWORK_ID)),
                )
                AndroidApiAction.WIFI_UPDATE_CONFIG -> {
                    val networkId = request.arguments.getInt(AndroidApiKeys.NETWORK_ID)
                    val patchBytes = request.arguments.getByteArray(AndroidApiKeys.PATCH_BYTES)
                        ?: throw IllegalArgumentException("缺少 WifiConfigPatch 数据")
                    booleanResponse(updateWifiConfig(networkId, patchBytes))
                }
                AndroidApiAction.WIFI_DISCONNECT_CURRENT -> {
                    val networkId = request.arguments.getInt(AndroidApiKeys.NETWORK_ID)
                    booleanResponse(disconnectCurrentNetwork(networkId))
                }
                else -> throw IllegalArgumentException("未知 AndroidApi action：${request.action}")
            }
        }.getOrElse(AndroidApiResponse::failure)


    fun getScanResults(): List<ScanResult> = androidBusinessCall(
        operation = "获取扫描的 Wi-Fi 列表",
        successMessage = { results ->
            "获取扫描的 Wi-Fi 列表成功：count=${results.size}"
        },
    ) {
        getScanResultsInternal()
    }

    fun getConnectionInfo(): WifiInfo = androidBusinessCall(
        operation = "获取当前 Wi-Fi 连接信息",
        successMessage = { info ->
            "获取当前 Wi-Fi 连接信息成功：networkId=${info.networkId} bssid=${info.bssid}"
        },
    ) {
        getConnectionInfoInternal()
    }

    /** 与已有 Provider Binder 调用采用相同身份，读取 Settings.Global.device_name。 */
    internal fun getDeviceName(): String {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java).invoke(null, "activity") as IBinder
        val manager = Class.forName("android.app.IActivityManager\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        val token = android.os.Binder()
        val authority = "settings"
        val holder = systemApi("getContentProviderExternal(settings)") {
            if (sdk >= 29) manager.javaClass.getMethod(
                "getContentProviderExternal", String::class.java, Int::class.java,
                IBinder::class.java, String::class.java,
            ).invoke(manager, authority, 0, token, callerPackage)
            else manager.javaClass.getMethod(
                "getContentProviderExternal", String::class.java, Int::class.java, IBinder::class.java,
            ).invoke(manager, authority, 0, token)
        } ?: error("Settings Provider 不可用")
        try {
            val provider = holder.javaClass.getField("provider").get(holder)
                ?: error("Settings Provider Binder 为空")
            val args = Bundle().apply { putInt("_user", 0) }
            val result = systemApi("Settings.GET_global(device_name)") {
                when {
                    sdk >= 31 -> provider.javaClass.getMethod(
                        "call", AttributionSource::class.java, String::class.java,
                        String::class.java, String::class.java, Bundle::class.java,
                    ).invoke(provider, AttributionSource.Builder(Process.myUid())
                        .setPackageName(callerPackage).build(), authority, "GET_global", "device_name", args)
                    sdk >= 30 -> provider.javaClass.getMethod(
                        "call", String::class.java, String::class.java, String::class.java,
                        String::class.java, String::class.java, Bundle::class.java,
                    ).invoke(provider, callerPackage, null, authority, "GET_global", "device_name", args)
                    sdk >= 29 -> provider.javaClass.getMethod(
                        "call", String::class.java, String::class.java, String::class.java,
                        String::class.java, Bundle::class.java,
                    ).invoke(provider, callerPackage, authority, "GET_global", "device_name", args)
                    else -> provider.javaClass.getMethod(
                        "call", String::class.java, String::class.java, String::class.java, Bundle::class.java,
                    ).invoke(provider, callerPackage, "GET_global", "device_name", args)
                }
            } as? Bundle ?: error("Settings Provider 返回类型错误")
            return result.getString("value")?.takeIf(String::isNotBlank) ?: Build.MODEL
        } finally {
            systemApi("removeContentProviderExternal(settings)") {
                manager.javaClass.getMethod("removeContentProviderExternal", String::class.java, IBinder::class.java)
                    .invoke(manager, authority, token)
            }
        }
    }

    private fun getConnectionInfoInternal(): WifiInfo {
        val wifiService = getWifiService()
        val clazz = wifiService::class.java
        val raw = systemApi(apiName = "getConnectionInfo") {
            when {
                sdk >= 30 -> clazz.getMethod(
                    "getConnectionInfo",
                    String::class.java,
                    String::class.java,
                ).invoke(wifiService, callerPackage, null)

                sdk >= 28 -> clazz.getMethod(
                    "getConnectionInfo",
                    String::class.java,
                ).invoke(wifiService, callerPackage)

                else -> clazz.getMethod("getConnectionInfo").invoke(wifiService)
            }
        }
        return raw as? WifiInfo
            ?: throw IllegalStateException("getConnectionInfo 返回类型不是 WifiInfo：${raw?.javaClass?.name}")
    }

    private fun getScanResultsInternal(): List<ScanResult> {
        val wifiService = getWifiService()
        val clazz = wifiService::class.java

        val raw = systemApi(
            apiName = "getScanResults",
        ) {
            when {
                sdk >= 35 -> clazz.getMethod(
                    "getScanResults",
                    String::class.java,
                    String::class.java
                ).invoke(wifiService, callerPackage, null)

                sdk >= 30 -> clazz.getMethod(
                    "getScanResults",
                    String::class.java,
                    String::class.java
                ).invoke(wifiService, callerPackage, null)

                else -> clazz.getMethod(
                    "getScanResults",
                    String::class.java
                ).invoke(wifiService, callerPackage)
            }
        } ?: throw IllegalStateException("getScanResults 返回 null")

        return parseScanResultList(raw, "getScanResults")
    }

    fun getSavedWifiListBytes(): ByteArray {
        val list = getSavedWifiList()
        val parcel = Parcel.obtain()
        return try {
            parcel.writeTypedList(list)
            parcel.marshall()
        } finally {
            parcel.recycle()
        }
    }

    fun getSavedWifiList(): List<WifiConfiguration> = androidBusinessCall(
        operation = "获取已保存的 Wi-Fi 列表",
        successMessage = { networks ->
            "获取已保存的 Wi-Fi 列表成功：count=${networks.size}"
        },
    ) {
        getSavedWifiListInternal()
    }

    private fun getSavedWifiListInternal(): List<WifiConfiguration> {
        val raw = try {
            queryPrivilegedConfiguredNetworks()
        } catch (_: SecurityException) {
            return getSavedWifiListFallback()
        }

        val list = parseWifiConfigurationList(
            raw = raw ?: throw IllegalStateException("getPrivilegedConfiguredNetworks 返回 null"),
            apiName = "getPrivilegedConfiguredNetworks"
        )

        return list.distinctBy { it.networkId }
    }

    @SuppressLint("NewApi")
    private fun queryPrivilegedConfiguredNetworks(): Any? {
        val wifiService = getWifiService()
        val clazz = wifiService::class.java

        val callerUser = when (Process.myUid()) {
            0 -> "root"
            1000 -> "system"
            else -> "shell"
        }

        return systemApi(
            apiName = "getPrivilegedConfiguredNetworks",
        ) {
            when {
                sdk >= 33 -> {
                    val attrSource = AttributionSource::class.java
                        .getConstructor(
                            Int::class.java,
                            String::class.java,
                            String::class.java,
                            Set::class.java,
                            AttributionSource::class.java
                        )
                        .newInstance(Process.myUid(), callerPackage, callerPackage, null, null)

                    val bundle = Bundle().apply {
                        putParcelable("EXTRA_PARAM_KEY_ATTRIBUTION_SOURCE", attrSource as Parcelable)
                    }

                    clazz.getMethod(
                        "getPrivilegedConfiguredNetworks",
                        String::class.java,
                        String::class.java,
                        Bundle::class.java
                    ).invoke(wifiService, callerUser, callerPackage, bundle)
                }

                sdk >= 30 -> clazz.getMethod(
                    "getPrivilegedConfiguredNetworks",
                    String::class.java,
                    String::class.java
                ).invoke(wifiService, callerPackage, null)

                sdk >= 28 -> clazz.getMethod(
                    "getPrivilegedConfiguredNetworks",
                    String::class.java
                ).invoke(wifiService, callerPackage)

                else -> clazz.getMethod("getPrivilegedConfiguredNetworks").invoke(wifiService)
            }
        }
    }

    private fun getSavedWifiListFallback(): List<WifiConfiguration> {
        val wifiService = getWifiService()
        val clazz = wifiService::class.java

        val raw = systemApi(
            apiName = "getConfiguredNetworks",
        ) {
            when {
                sdk >= 30 -> clazz.getMethod(
                    "getConfiguredNetworks",
                    String::class.java,
                    String::class.java
                ).invoke(wifiService, callerPackage, null)

                sdk >= 28 -> clazz.getMethod(
                    "getConfiguredNetworks",
                    String::class.java
                ).invoke(wifiService, callerPackage)

                else -> clazz.getMethod("getConfiguredNetworks").invoke(wifiService)
            }
        } ?: throw IllegalStateException("getConfiguredNetworks 返回 null")

        val list = parseWifiConfigurationList(raw, "getConfiguredNetworks")
        return list.distinctBy { it.networkId }
    }

    fun updateWifiConfig(networkId: Int, patchBytes: ByteArray): Boolean =
        androidBusinessCall(
            operation = "更新 Wi-Fi 配置",
            details = "networkId=$networkId",
            successMessage = {
                "更新 Wi-Fi 配置成功：networkId=$networkId"
            },
        ) {
            updateWifiConfigInternal(networkId, patchBytes)
        }

    private fun updateWifiConfigInternal(networkId: Int, patchBytes: ByteArray): Boolean {
        val patch = readWifiConfigPatch(patchBytes)

        patch.enabled?.let { enabled ->
            setNetworkEnabledInternal(networkId, enabled, disableOthers = false)
        }

        patch.autoJoin?.let { autoJoin -> setWifiNetworkAutoJoinInternal(networkId, autoJoin) }

        return true
    }

    fun disconnectCurrentNetwork(networkId: Int): Boolean = androidBusinessCall(
        operation = "断开当前 Wi-Fi 并禁用配置",
        details = "networkId=$networkId",
        successMessage = {
            "断开当前 Wi-Fi 并禁用配置成功：networkId=$networkId"
        },
    ) {
        disconnectCurrentNetworkInternal(networkId)
    }

    private fun disconnectCurrentNetworkInternal(networkId: Int): Boolean {
        require(networkId >= 0) { "当前连接没有有效的 networkId" }
        val wifiService = getWifiService()
        val clazz = wifiService::class.java
        val result = systemApi(apiName = "disconnect") {
            if (sdk >= 28) {
                clazz.getMethod("disconnect", String::class.java)
                    .invoke(wifiService, callerPackage)
            } else {
                clazz.getMethod("disconnect").invoke(wifiService)
            }
        }
        requireBooleanSuccess("disconnect", result)
        setNetworkEnabledInternal(networkId, enabled = false, disableOthers = false)
        return true
    }

    fun connectWifiByNetworkId(networkId: Int): Boolean = androidBusinessCall(
        operation = "发送 enableNetwork 指令",
        details = "networkId=$networkId",
        successMessage = {
            "enableNetwork 指令发送成功：networkId=$networkId"
        },
    ) {
        require(networkId >= 0) { "networkId 必须大于等于 0" }
        setNetworkEnabledInternal(networkId, enabled = true, disableOthers = true)
        true
    }

    private fun setNetworkEnabledInternal(
        networkId: Int,
        enabled: Boolean,
        disableOthers: Boolean,
    ) {
        val wifiService = getWifiService()
        val clazz = wifiService::class.java
        val apiName = if (enabled) "enableNetwork" else "disableNetwork"
        val result = systemApi(apiName = apiName) {
            if (enabled) {
                if (sdk >= 29) {
                    clazz.getMethod(
                        "enableNetwork",
                        Int::class.java,
                        Boolean::class.java,
                        String::class.java,
                    ).invoke(wifiService, networkId, disableOthers, callerPackage)
                } else {
                    clazz.getMethod(
                        "enableNetwork",
                        Int::class.java,
                        Boolean::class.java,
                    ).invoke(wifiService, networkId, disableOthers)
                }
            } else {
                if (sdk >= 29) {
                    clazz.getMethod(
                        "disableNetwork",
                        Int::class.java,
                        String::class.java,
                    ).invoke(wifiService, networkId, callerPackage)
                } else {
                    clazz.getMethod(
                        "disableNetwork",
                        Int::class.java,
                    ).invoke(wifiService, networkId)
                }
            }
        }
        requireBooleanSuccess(apiName, result)
    }

    fun isWifiEnabled(): Boolean = isWifiEnabledInternal()

    private fun isWifiEnabledInternal(): Boolean {
        val wifiService = getWifiService()
        val state = systemApi(
            apiName = "getWifiEnabledState",
        ) {
            wifiService::class.java
                .getMethod("getWifiEnabledState")
                .invoke(wifiService)
        } as? Int ?: throw IllegalStateException("getWifiEnabledState 返回类型不是 Int")

        return state == WifiManager.WIFI_STATE_ENABLED || state == WifiManager.WIFI_STATE_ENABLING
    }

    fun setWifiEnabled(enabled: Boolean) = androidBusinessCall(
        operation = "设置 Wi-Fi 开关",
        details = "enabled=$enabled",
        successMessage = {
            "设置 Wi-Fi 开关成功：enabled=$enabled"
        },
    ) {
        setWifiEnabledInternal(enabled)
    }

    private fun setWifiEnabledInternal(enabled: Boolean) {
        val wifiService = getWifiService()
        val clazz = wifiService::class.java

        val result = systemApi(
            apiName = "setWifiEnabled",
        ) {
            if (sdk >= 29) {
                clazz.getMethod(
                    "setWifiEnabled",
                    String::class.java,
                    Boolean::class.java
                ).invoke(wifiService, callerPackage, enabled)
            } else {
                clazz.getMethod(
                    "setWifiEnabled",
                    Boolean::class.java
                ).invoke(wifiService, enabled)
            }
        }

        requireBooleanSuccess("setWifiEnabled", result)
    }

    fun saveWifiNetwork(ssid: String, password: String): Int = androidBusinessCall(
        operation = "保存 WPA 网络配置并关闭自动加入",
        details = "ssid=$ssid",
        successMessage = { networkId ->
            "保存 WPA 网络配置并关闭自动加入成功：ssid=$ssid networkId=$networkId"
        },
    ) {
        require(ssid.isNotBlank()) { "SSID 不能为空" }
        val quotedSsid = quoteWifiValue(ssid)
        val existing = getSavedWifiListInternal().firstOrNull { it.SSID == quotedSsid }
        val config = existing ?: WifiConfiguration().apply { SSID = quotedSsid }
        config.allowedKeyManagement.clear()
        config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
        config.preSharedKey = if (password.length == 64 && password.all { it.isHexDigit() }) {
            password
        } else {
            quoteWifiValue(password)
        }
        addOrUpdateWifiNetworkInternal(config).also { networkId ->
            setWifiNetworkAutoJoinInternal(networkId, false)
        }
    }

    fun saveOpenWifiNetwork(ssid: String): Int = androidBusinessCall(
        operation = "保存开放网络配置并关闭自动加入",
        details = "ssid=$ssid",
        successMessage = { id -> "保存开放网络配置成功：ssid=$ssid networkId=$id" },
    ) {
        val quoted = quoteWifiValue(ssid)
        val config = getSavedWifiListInternal().firstOrNull { it.SSID == quoted } ?: WifiConfiguration().apply { SSID = quoted }
        config.allowedKeyManagement.clear()
        config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
        config.preSharedKey = null
        addOrUpdateWifiNetworkInternal(config).also { id -> setWifiNetworkAutoJoinInternal(id, false) }
    }

    internal fun requestTemporaryWifiNetwork(
        ssid: String,
        password: String,
        allowRemoveExisting: Boolean = true,
    ): TemporaryWifiNetworkRequest = androidBusinessCall(
        operation = "准备测试连通性 Wi-Fi 配置",
        details = "ssid=$ssid",
        successMessage = { request ->
            "准备测试连通性 Wi-Fi 配置成功：ssid=$ssid " +
                "networkId=${request.networkId} " +
                "removedExistingConfiguration=${request.removedExistingConfiguration}"
        },
    ) {
        require(ssid.isNotBlank()) { "SSID 不能为空" }
        synchronized(temporaryWifiNetworkLock) {
            check(activeTemporaryWifiNetworkRequest == null) {
                "已有测试连通性 Wi-Fi 配置正在使用"
            }

            val quotedSsid = quoteWifiValue(ssid)
            val existingConfiguration = getSavedWifiListInternal()
                .firstOrNull { it.SSID == quotedSsid }
            require(existingConfiguration == null || allowRemoveExisting) { "系统中已有同名配置，请先确认移除" }
            existingConfiguration?.let { existing ->
                check(removeWifiNetworkInternal(existing.networkId)) {
                    "删除原 Wi-Fi 配置失败：networkId=${existing.networkId}"
                }
            }
            val testConfiguration = WifiConfiguration().apply { SSID = quotedSsid }
            applyTestCredentials(testConfiguration, password)

            var testNetworkId: Int? = null
            try {
                val configuredNetworkId = addOrUpdateWifiNetworkInternal(testConfiguration)
                testNetworkId = configuredNetworkId
                setNetworkEnabledInternal(
                    networkId = configuredNetworkId,
                    enabled = true,
                    disableOthers = true,
                )

                lateinit var request: TemporaryWifiNetworkRequest
                request = TemporaryWifiNetworkRequest(
                    networkId = configuredNetworkId,
                    removedExistingConfiguration = existingConfiguration != null,
                ) {
                    try {
                        removeTemporaryWifiNetwork(configuredNetworkId)
                    } finally {
                        synchronized(temporaryWifiNetworkLock) {
                            if (activeTemporaryWifiNetworkRequest === request) {
                                activeTemporaryWifiNetworkRequest = null
                            }
                        }
                    }
                }
                activeTemporaryWifiNetworkRequest = request
                request
            } catch (error: Throwable) {
                testNetworkId?.let { networkId ->
                    runCatching {
                        removeTemporaryWifiNetwork(networkId)
                    }.exceptionOrNull()?.let(error::addSuppressed)
                }
                throw error
            }
        }
    }

    /** 弱密码检测沿用旧版配置更新流程；每轮不删除配置，也不备份、还原密码。 */
    internal fun connectPskSecurityAuditNetwork(
        ssid: String,
        password: String,
        onSubmitting: (networkId: Int) -> Unit,
    ): PskSecurityAuditConnectionSubmission = androidBusinessCall(
        operation = "连接弱密码检测网络",
        details = "ssid=$ssid",
        successMessage = { "连接弱密码检测网络提交返回：ssid=$ssid networkId=${it.networkId} accepted=${it.accepted}" },
    ) {
        val networkId = if (password.isEmpty()) {
            getSavedWifiListInternal().firstOrNull {
                it.SSID == "\"$ssid\"" || it.SSID == ssid
            }?.networkId ?: error("找不到 $ssid 的已保存网络")
        } else {
            val config = WifiConfiguration().apply {
                SSID = "\"$ssid\""
                preSharedKey = "\"$password\""
                allowedKeyManagement = java.util.BitSet().apply { set(WifiConfiguration.KeyMgmt.WPA_PSK) }
            }
            addOrUpdateWifiNetworkInternal(config)
        }
        // 配置准备完毕后才标记本轮提交边界，配置写入期间的旧日志不能属于新一轮。
        val service = getWifiService()
        onSubmitting(networkId)
        val accepted = systemApi("enableNetwork") {
            if (sdk >= 28) service.javaClass.getMethod(
                "enableNetwork", Int::class.java, Boolean::class.java, String::class.java,
            ).invoke(service, networkId, true, callerPackage)
            else service.javaClass.getMethod(
                "enableNetwork", Int::class.java, Boolean::class.java,
            ).invoke(service, networkId, true)
        } as? Boolean ?: error("enableNetwork 返回类型不是 Boolean")
        PskSecurityAuditConnectionSubmission(networkId, accepted)
    }

    /** 对齐旧版高权限断开：先关闭当前配置自动加入，随后断开并保留配置。 */
    internal fun disconnectPskSecurityAuditNetwork() = androidBusinessCall(
        operation = "断开弱密码检测网络并保留配置",
        successMessage = { "弱密码检测断开请求已接受，配置保留；等待实际断开确认" },
    ) {
        val service = getWifiService()
        val info = systemApi("getConnectionInfo") {
            when {
                sdk >= 30 -> service.javaClass.getMethod(
                    "getConnectionInfo", String::class.java, String::class.java,
                ).invoke(service, callerPackage, null)
                sdk >= 26 -> service.javaClass.getMethod("getConnectionInfo", String::class.java)
                    .invoke(service, callerPackage)
                else -> service.javaClass.getMethod("getConnectionInfo").invoke(service)
            }
        } as? WifiInfo
        val networkId = info?.networkId ?: -1
        if (networkId != -1) {
            fun disableNetwork() {
                val disabled = systemApi("disableNetwork") {
                    if (sdk >= 28) service.javaClass.getMethod(
                        "disableNetwork", Int::class.java, String::class.java,
                    ).invoke(service, networkId, callerPackage)
                    else service.javaClass.getMethod("disableNetwork", Int::class.java)
                        .invoke(service, networkId)
                }
                requireBooleanSuccess("disableNetwork", disabled)
            }
            val allowAutojoin = try {
                service.javaClass.getMethod("allowAutojoin", Int::class.java, Boolean::class.java)
            } catch (_: NoSuchMethodException) { null }
            if (allowAutojoin == null) {
                disableNetwork()
            } else {
                try {
                    systemApi("allowAutojoin") { allowAutojoin.invoke(service, networkId, false) }
                } catch (_: Exception) {
                    // 对齐旧版：高权限服务路径回退禁用；Shell 路径忽略自动加入调用异常。
                    if (Process.myUid() == 0 || Process.myUid() == 1000) disableNetwork()
                }
            }
        }
        val disconnected = systemApi("disconnect") {
            if (sdk >= 28) service.javaClass.getMethod("disconnect", String::class.java)
                .invoke(service, callerPackage)
            else service.javaClass.getMethod("disconnect").invoke(service)
        }
        requireBooleanSuccess("disconnect", disconnected)
        Unit
    }

    /** 清理确认只读取真实状态，不产生每次轮询的业务日志。 */
    internal fun readPskSecurityAuditConnectionState(): SupplicantState =
        getConnectionInfoInternal().supplicantState

    /** 仅在弱密码检测网络移出队列时调用；成功的网络配置由调度器保留。 */
    internal fun forgetPskSecurityAuditNetwork(ssid: String): Boolean = androidBusinessCall(
        operation = "遗忘弱密码检测网络",
        details = "ssid=$ssid",
        successMessage = { "遗忘弱密码检测网络已提交：ssid=$ssid found=$it" },
    ) {
        val networkId = getSavedWifiListInternal().firstOrNull {
            it.SSID?.removeSurrounding("\"") == ssid
        }?.networkId ?: return@androidBusinessCall false
        if (sdk <= 29) {
            removeWifiNetworkInternal(networkId)
            true
        } else {
            val service = getWifiService()
            systemApi("forget") {
                val listener = Class.forName("android.net.wifi.IActionListener")
                if (sdk == 30) service.javaClass.getMethod(
                    "forget", Int::class.java, IBinder::class.java, listener, Int::class.java,
                ).invoke(service, networkId, null, null, 0)
                else service.javaClass.getMethod("forget", Int::class.java, listener)
                    .invoke(service, networkId, null)
            }
            true
        }
    }

    fun close() {
        val request = synchronized(temporaryWifiNetworkLock) {
            activeTemporaryWifiNetworkRequest
        }
        request?.close()
    }

    fun disconnectWifi(): Boolean = androidBusinessCall(
        operation = "断开当前 Wi-Fi",
        successMessage = { "断开当前 Wi-Fi 成功" },
    ) {
        val wifiService = getWifiService()
        val clazz = wifiService::class.java
        val result = systemApi(apiName = "disconnect") {
            if (sdk >= 28) {
                clazz.getMethod("disconnect", String::class.java)
                    .invoke(wifiService, callerPackage)
            } else {
                clazz.getMethod("disconnect").invoke(wifiService)
            }
        }
        requireBooleanSuccess("disconnect", result)
        true
    }

    fun removeWifiNetwork(networkId: Int): Boolean = androidBusinessCall(
        operation = "移除 Wi-Fi 配置",
        details = "networkId=$networkId",
        successMessage = { "移除 Wi-Fi 配置成功：networkId=$networkId" },
    ) {
        require(networkId >= 0) { "networkId 必须大于等于 0" }
        check(removeWifiNetworkInternal(networkId)) {
            "removeNetwork 返回 false：networkId=$networkId"
        }
        true
    }

    private fun removeWifiNetworkInternal(networkId: Int): Boolean {
        val wifiService = getWifiService()
        val clazz = wifiService::class.java
        val result = systemApi(apiName = "removeNetwork") {
            if (sdk >= 28) {
                clazz.getMethod(
                    "removeNetwork",
                    Int::class.java,
                    String::class.java,
                ).invoke(wifiService, networkId, callerPackage)
            } else {
                clazz.getMethod(
                    "removeNetwork",
                    Int::class.java,
                ).invoke(wifiService, networkId)
            }
        }
        return result !is Boolean || result
    }

    fun setWifiNetworkAutoJoin(networkId: Int, enabled: Boolean): Boolean = androidBusinessCall(
        operation = "设置 Wi-Fi 自动加入",
        details = "networkId=$networkId enabled=$enabled",
        successMessage = {
            "设置 Wi-Fi 自动加入成功：networkId=$networkId enabled=$enabled"
        },
    ) {
        setWifiNetworkAutoJoinInternal(networkId, enabled)
        true
    }

    private fun addOrUpdateWifiNetworkInternal(config: WifiConfiguration): Int {
        val wifiService = getWifiService()
        val clazz = wifiService::class.java
        val result = systemApi(apiName = "addOrUpdateNetwork") {
            when {
                sdk >= 33 -> clazz.getMethod(
                    "addOrUpdateNetwork",
                    WifiConfiguration::class.java,
                    String::class.java,
                    Bundle::class.java,
                ).invoke(wifiService, config, callerPackage, Bundle())

                sdk >= 28 -> clazz.getMethod(
                    "addOrUpdateNetwork",
                    WifiConfiguration::class.java,
                    String::class.java,
                ).invoke(wifiService, config, callerPackage)

                else -> clazz.getMethod(
                    "addOrUpdateNetwork",
                    WifiConfiguration::class.java,
                ).invoke(wifiService, config)
            }
        }
        return (result as? Int)
            ?.also { require(it >= 0) { "addOrUpdateNetwork 返回 $it" } }
            ?: throw IllegalStateException("addOrUpdateNetwork 返回类型不是 Int：${result?.javaClass?.name}")
    }

    private fun setWifiNetworkAutoJoinInternal(networkId: Int, enabled: Boolean) {
        require(networkId >= 0) { "networkId 必须大于等于 0" }
        val wifiService = getWifiService()
        val clazz = wifiService::class.java
        if (sdk >= 30) {
            systemApi(apiName = "allowAutojoin") {
                clazz.getMethod(
                    "allowAutojoin",
                    Int::class.java,
                    Boolean::class.java,
                ).invoke(wifiService, networkId, enabled)
            }
            return
        }
        val config = getSavedWifiListInternal()
            .firstOrNull { it.networkId == networkId }
            ?: throw IllegalArgumentException("找不到 networkId=$networkId 的 Wi-Fi 配置")
        systemApi(apiName = "WifiConfiguration.allowAutojoin.setBoolean") {
            WifiConfiguration::class.java.getField("allowAutojoin").setBoolean(config, enabled)
        }
        val result = systemApi(apiName = "updateNetwork") {
            clazz.getMethod("updateNetwork", WifiConfiguration::class.java)
                .invoke(wifiService, config)
        }
        requireNonNegativeInt("updateNetwork", result)
    }

    private fun removeTemporaryWifiNetwork(
        testNetworkId: Int,
    ) = androidBusinessCall(
        operation = "清理测试连通性 Wi-Fi 配置",
        details = "networkId=$testNetworkId",
        successMessage = { "清理测试连通性 Wi-Fi 配置成功：已删除测试配置" },
    ) {
        val failures = mutableListOf<Throwable>()

        runCatching { disconnectWifi() }
            .exceptionOrNull()
            ?.let(failures::add)

        runCatching {
            val testConfigurationStillExists = getSavedWifiListInternal()
                .any { it.networkId == testNetworkId }
            if (testConfigurationStillExists) {
                check(removeWifiNetworkInternal(testNetworkId)) {
                    "removeNetwork 返回 false：networkId=$testNetworkId"
                }
            }
        }.exceptionOrNull()?.let(failures::add)

        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    private fun applyTestCredentials(config: WifiConfiguration, password: String) {
        config.allowedKeyManagement.clear()
        if (password.isEmpty()) {
            config.preSharedKey = null
            config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
        } else {
            config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
            config.preSharedKey = if (password.length == 64 && password.all { it.isHexDigit() }) {
                password
            } else {
                quoteWifiValue(password)
            }
        }
    }

    private fun quoteWifiValue(value: String): String =
        "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    private fun readWifiConfigPatch(patchBytes: ByteArray): WifiConfigPatch {
        val parcel = Parcel.obtain()
        return try {
            parcel.unmarshall(patchBytes, 0, patchBytes.size)
            parcel.setDataPosition(0)
            parcel.readParcelable<WifiConfigPatch>(WifiConfigPatch::class.java.classLoader)
                ?: throw IllegalArgumentException("patchBytes 无法解析为 WifiConfigPatch")
        } finally {
            parcel.recycle()
        }
    }

    private fun parseWifiConfigurationList(raw: Any, apiName: String): List<WifiConfiguration> {
        val rawList = when (raw) {
            is List<*> -> raw
            else -> {
                val list = systemApi(
                    apiName = "$apiName.getList",
                ) {
                    raw.javaClass.getMethod("getList").invoke(raw)
                }
                list as? List<*>
                    ?: throw IllegalStateException("$apiName.getList 返回类型不是 List：${list?.javaClass?.name}")
            }
        }

        return rawList.mapIndexed { index, item ->
            item as? WifiConfiguration
                ?: throw IllegalStateException("$apiName 返回第 $index 项不是 WifiConfiguration：$item")
        }
    }

    private fun parseScanResultList(raw: Any, apiName: String): List<ScanResult> {
        val rawList = when (raw) {
            is List<*> -> raw
            else -> {
                val list = systemApi(
                    apiName = "$apiName.getList",
                ) {
                    raw.javaClass.getMethod("getList").invoke(raw)
                }
                list as? List<*>
                    ?: throw IllegalStateException("$apiName.getList 返回类型不是 List：${list?.javaClass?.name}")
            }
        }

        return rawList.mapIndexedNotNull { index, item ->
            val result = item as? ScanResult
                ?: throw IllegalStateException("$apiName 返回第 $index 项不是 ScanResult：$item")
            if (result.BSSID.isNullOrBlank()) {
                null
            } else {
                result
            }
        }
    }

    private fun getWifiService(): Any {
        val binder = systemApi(
            apiName = "ServiceManager.getService",
        ) {
            Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "wifi")
        } as? IBinder
            ?: throw IllegalStateException("Wifi service 不存在")

        return systemApi(
            apiName = "IWifiManager.Stub.asInterface",
        ) {
            Class.forName("android.net.wifi.IWifiManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
        }
            ?: throw IllegalStateException("IWifiManager.asInterface 返回 null")
    }

    private inline fun <T> systemApi(
        apiName: String,
        block: () -> T,
    ): T {
        return try {
            block()
        } catch (e: InvocationTargetException) {
            throw unwrapSystemApiError(apiName, e)
        } catch (e: ReflectiveOperationException) {
            throw IllegalStateException("$apiName 反射调用失败", e)
        }
    }

    private fun unwrapSystemApiError(apiName: String, e: InvocationTargetException): Throwable {
        val target = e.targetException ?: e
        return when (target) {
            is RuntimeException -> target
            is Error -> target
            else -> IllegalStateException("$apiName 调用失败", target)
        }
    }

    private fun requireBooleanSuccess(apiName: String, result: Any?) {
        if (result is Boolean && !result) throw IllegalStateException("$apiName 返回 false")
    }

    private fun requireNonNegativeInt(apiName: String, result: Any?) {
        if (result is Int && result < 0) throw IllegalStateException("$apiName 返回 $result")
    }

    private inline fun <T> androidBusinessCall(
        operation: String,
        details: String? = null,
        successMessage: (T) -> String,
        block: () -> T,
    ): T {
        return try {
            block().also { result ->
                Log.d(TAG, successMessage(result))
            }
        } catch (error: Throwable) {
            val message = if (details == null) {
                "$operation 失败"
            } else {
                "$operation 失败：$details"
            }
            Log.e(TAG, message, error)
            throw error
        }
    }

    private fun booleanResponse(value: Boolean): AndroidApiResponse =
        AndroidApiResponse.success(Bundle().apply { putBoolean(AndroidApiKeys.RESULT, value) })

    companion object {
        private const val TAG = "AndroidApi"

        private fun defaultCallerPackage(): String = when (Process.myUid()) {
            0, 1000 -> "android"
            else -> "com.android.shell"
        }
    }
}

/** 连接请求回执，不代表已经与路由器连接成功。 */
internal data class PskSecurityAuditConnectionSubmission(val networkId: Int, val accepted: Boolean)
