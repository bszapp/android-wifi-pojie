package io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit

import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionConfig
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionFailureConditions
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedHandshakeAttemptsCondition
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedHandshakeTimeoutCondition
import org.json.JSONArray
import org.json.JSONObject

/** 安全测试模块运行配置与世界布局 JSON 之间的编解码。 */
internal fun defaultSecurityAuditConfiguration(): WorldConfiguration = PskSecurityAuditConfig()

internal fun encodeSecurityAuditConfiguration(configuration: WorldConfiguration): JSONObject? =
    (configuration as? PskSecurityAuditConfig)?.toJson()

internal fun decodeSecurityAuditConfiguration(json: JSONObject): WorldConfiguration =
    json.toPskSecurityAuditConfig()

fun PskSecurityAuditConfig.toJson(): JSONObject = JSONObject().apply {
    put("connectionMethod", connectionMethod.name)
    put("connection", JSONObject().apply {
        put("timeoutMillis", connection.timeoutMillis)
        put("failureFlags", JSONObject().apply {
            put("passwordError", connection.failureFlags.passwordError)
            put("handshakeAttemptsExceeded", connection.failureFlags.handshakeAttemptsExceeded?.let {
                JSONObject().put("maxHandshakeAttempts", it.maxHandshakeAttempts)
            } ?: JSONObject.NULL)
            put("handshakeTimeout", connection.failureFlags.handshakeTimeout?.let {
                JSONObject().put("handshakeStepTimeoutMillis", it.handshakeStepTimeoutMillis)
            } ?: JSONObject.NULL)
        })
    })
    put("cooldownBaseMillis", cooldownBaseMillis)
    put("handshakeTimeoutMillis", handshakeTimeoutMillis)
    put("maxHandshakeAttempts", maxHandshakeAttempts)
    put("macMode", macMode.name)
    put("macChangeThreshold", macChangeThreshold)
    put("selectedInterfaces", JSONArray(selectedInterfaces))
    put("managedSourceBlacklist", JSONArray(managedSourceBlacklist))
    put("detailedLogging", detailedLogging)
}

fun JSONObject.toPskSecurityAuditConfig(): PskSecurityAuditConfig {
    val defaults = PskSecurityAuditConfig()
    val connection = optJSONObject("connection")
    val flags = connection?.optJSONObject("failureFlags")
    val attempts = flags?.optJSONObject("handshakeAttemptsExceeded")
    val timeout = flags?.optJSONObject("handshakeTimeout")
    return defaults.copy(
        connectionMethod = PskSecurityAuditConnectionMethod.entries.firstOrNull {
            it.name == optString("connectionMethod")
        } ?: defaults.connectionMethod,
        connection = ManagedConnectionConfig(
            timeoutMillis = connection?.optLong("timeoutMillis", defaults.connection.timeoutMillis)
                ?: defaults.connection.timeoutMillis,
            failureFlags = ManagedConnectionFailureConditions(
                passwordError = flags?.optBoolean("passwordError", defaults.connection.failureFlags.passwordError)
                    ?: defaults.connection.failureFlags.passwordError,
                handshakeAttemptsExceeded = if (flags?.has("handshakeAttemptsExceeded") == true) {
                    attempts?.let { ManagedHandshakeAttemptsCondition(it.optInt("maxHandshakeAttempts", 1)) }
                } else defaults.connection.failureFlags.handshakeAttemptsExceeded,
                handshakeTimeout = if (flags?.has("handshakeTimeout") == true) {
                    timeout?.let { ManagedHandshakeTimeoutCondition(it.optLong("handshakeStepTimeoutMillis", 1500)) }
                } else defaults.connection.failureFlags.handshakeTimeout,
            ),
        ),
        cooldownBaseMillis = optLong("cooldownBaseMillis", defaults.cooldownBaseMillis),
        handshakeTimeoutMillis = optLong("handshakeTimeoutMillis", defaults.handshakeTimeoutMillis),
        maxHandshakeAttempts = optInt("maxHandshakeAttempts", defaults.maxHandshakeAttempts),
        macMode = PskSecurityAuditMacMode.entries.firstOrNull {
            it.name == optString("macMode")
        } ?: defaults.macMode,
        macChangeThreshold = optInt("macChangeThreshold", defaults.macChangeThreshold),
        selectedInterfaces = optJSONArray("selectedInterfaces")?.let { names ->
            (0 until names.length()).map { names.optString(it) }
                .filter { it.matches(Regex("[A-Za-z0-9_.-]{1,15}")) }.distinct()
        } ?: defaults.selectedInterfaces,
        managedSourceBlacklist = optJSONArray("managedSourceBlacklist")?.let { sources ->
            (0 until sources.length()).map { sources.optString(it) }
                .filter(String::isNotBlank).distinct()
        } ?: defaults.managedSourceBlacklist,
        detailedLogging = optBoolean("detailedLogging", defaults.detailedLogging),
    )
}
