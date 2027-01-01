package io.github.bszapp.wifitoolbox.contract.hashcat

import org.json.JSONArray
import org.json.JSONObject

enum class HashcatKernelState { NOT_COMPILED, COMPILING, READY, FAILED }

data class HashcatKernelMissingEvent(
    val taskId: String,
    val reason: String,
)

data class HashcatKernelStep(
    val id: String,
    val label: String,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val detail: String? = null,
) {
    val isPending: Boolean get() = startedAt == null && finishedAt == null
    val isRunning: Boolean get() = startedAt != null && finishedAt == null
    val isFinished: Boolean get() = finishedAt != null

    fun toJson() = JSONObject()
        .put("id", id)
        .put("label", label)
        .put("startedAt", startedAt ?: JSONObject.NULL)
        .put("finishedAt", finishedAt ?: JSONObject.NULL)
        .put("detail", detail ?: JSONObject.NULL)

    companion object {
        fun fromJson(json: JSONObject) = HashcatKernelStep(
            id = json.getString("id"),
            label = json.getString("label"),
            startedAt = if (json.isNull("startedAt")) null else json.getLong("startedAt"),
            finishedAt = if (json.isNull("finishedAt")) null else json.getLong("finishedAt"),
            detail = if (json.isNull("detail")) null else json.getString("detail"),
        )
    }
}

/** 服务负责设备内核缓存及完成记录；App 只镜像，不以用户同意状态代替编译结果。 */
data class HashcatKernelSnapshot(
    val state: HashcatKernelState = HashcatKernelState.NOT_COMPILED,
    val stage: String = "内核暂未编译",
    val steps: List<HashcatKernelStep> = emptyList(),
    val error: String? = null,
    val revision: Long = 0,
) {
    val completedSteps: Int get() = steps.count { it.isFinished }
    val totalSteps: Int get() = steps.size
    val progressFraction: Float?
        get() = if (steps.isEmpty()) null else (completedSteps.toFloat() / steps.size).coerceIn(0f, 1f)
    fun toJson() = JSONObject().put("state", state.name).put("stage", stage)
        .put("steps", JSONArray().apply { steps.forEach { put(it.toJson()) } }).put("error", error).put("revision", revision)

    companion object {
        fun fromJson(json: JSONObject) = HashcatKernelSnapshot(
            HashcatKernelState.valueOf(json.getString("state")), json.getString("stage"),
            json.getJSONArray("steps").let { array -> List(array.length()) { HashcatKernelStep.fromJson(array.getJSONObject(it)) } },
            if (json.isNull("error")) null else json.getString("error"),
            json.optLong("revision"),
        )
    }
}
