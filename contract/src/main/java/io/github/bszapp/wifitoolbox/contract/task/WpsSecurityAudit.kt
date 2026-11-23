package io.github.bszapp.wifitoolbox.contract.task

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * # PIN漏洞检测
 *
 * 评估弱 PIN、随机数缺陷（pixie dust）漏洞与本次批量 PIN 尝试的实际结果。
 * PIN记录与弱密码记录归属同一个漏洞检测任务，共用排队与网卡窗口。
 * 同一网络可创建不同类型的独立记录，各记录分别保存阶段和运行状态。
 *
 * ## 三阶段状态机
 *
 * 每个网络按下列顺序推进，进度写入 [AuditRecord.Wps] 并随历史持久化，可断点续跑：
 *
 * 1. [WpsSecurityAuditPhase.FAIRY_DUST]：先用 `12345670` 发起一次握手抓取 WPS 握手数据，
 *    由 Service 在 chroot 中调用 `/bin/pixiewps` 现场计算漏洞 PIN，再用该 PIN 发起第二次
 *    握手。历史只保存整体阶段；握手数据与临时计算出的 PIN 仅存在于运行内存。
 *    最终结果由 PIN、密码及发现阶段记录，不保存额外的漏洞判定。
 * 2. [WpsSecurityAuditPhase.FIRST_HALF]：`0000`~`9999` 逐个尝试前四位（占位后三位为 `000`
 *    并按七位 PIN 规则补校验位）；收到 M5 即表示前半段正确，记录后进入第三阶段。
 * 3. [WpsSecurityAuditPhase.SECOND_HALF]：已知前四位后逐个尝试后三位（同样补校验位），
 *    取到密码即完成。
 *
 * 任意阶段取得密码即结束该网络。未取得密码时只记录本次实际事件。
 *
 * 单次 PIN 尝试的结果按"是否走完 M3/M4"分两类，两者互斥：NACK 一出现会话即终止，
 * 所以有 NACK 就必然没到 M3/M4，走完 M3/M4 就必然没有 NACK。
 *
 * - **错误**（结果已知，直接推进游标，不重试不冷却）：走完 M3/M4 却没有 M5，
 *   说明 AP 校验了我们 M4 里的前半段并判了不通过——就是这个 PIN 不对。
 * - **异常**（结果未知，按 [WpsSecurityAuditConfig.retryCount] / [WpsSecurityAuditConfig.cooldownBaseMillis]
 *   重试同一个 PIN 并指数冷却，用尽后假装已试完再推进）：还没走到 M3 就结束的握手，
 *   典型是收到 M2 后被 NACK（路由器防护已开启）、未关联、超时、supplicant 拒绝命令、脚本异常。
 *
 * [WpsSecurityAuditConfig.retryCount] 为 6 表示无限重试：防护期内握手一直进不去 M3，
 * 就一直重试同一个 PIN，直到防护解除、握手重新走完 M3/M4，那一次的"错误"才把游标推到下一个。
 *
 * 脚本会把 NACK 的具体原因（前/后半段不匹配、CONFIG_ERROR）随结果回传，仅用于日志与展示，
 * 不参与游标推进判断。MAC 策略复用 [PskSecurityAuditMacMode]。
 *
 * 字典内容不涉及本任务；凭据与弱密码检测历史使用同一数据源，按
 * [AuditRecordKind] 区分。
 */
enum class WpsSecurityAuditPhase { FAIRY_DUST, FIRST_HALF, SECOND_HALF, DONE }

/**
 * 一次握手捕获到的WPS关键数据，全部为大写hex字符串，由managed_connect.py通过FIFO结果回传。
 * [essid] 为空表示脚本尚未解析到，仅影响展示，不参与 pixiewps 计算。
 */
@Parcelize
data class WpsHandshake(
    val pke: String,
    val pkr: String,
    val eNonce: String,
    val authKey: String,
    val eHash1: String,
    val eHash2: String,
    val essid: String = "",
) : Parcelable {
    val complete: Boolean
        get() = pke.isNotEmpty() && pkr.isNotEmpty() && eNonce.isNotEmpty() &&
            authKey.isNotEmpty() && eHash1.isNotEmpty() && eHash2.isNotEmpty()
}

@Parcelize
data class WpsSecurityAuditConfig(
    /** 复用弱密码检测的 MAC 策略；WPS 走网卡通道，任何策略都会实际改写本机 MAC。 */
    val macMode: PskSecurityAuditMacMode = PskSecurityAuditMacMode.DEVICE,
    val macChangeThreshold: Int = 1,
    /** 超时/异常的重试次数；6 表示无限，与弱密码检测一致。 */
    val retryCount: Int = 6,
    val cooldownBaseMillis: Long = 1000,
    /** 单次尝试最大用时，到点中断本次尝试（不论走到哪一步）并按一次异常处理；范围同弱密码检测。 */
    val attemptTimeoutMillis: Long = 5000,
    val detailedLogging: Boolean = false,
    /** 旧版单网卡设置保留读取；新任务使用统一调度配置的selectedInterfaces。 */
    val interfaceName: String = "wlan0",
) : Parcelable

/** 统一漏洞检测运行行为以弱密码调度配置为来源，PIN保留自身专属状态。 */
fun WpsSecurityAuditConfig.withSharedAuditBehavior(config: PskSecurityAuditConfig) = copy(
    macMode = config.macMode,
    macChangeThreshold = config.macChangeThreshold,
    retryCount = config.retryCount,
    cooldownBaseMillis = config.cooldownBaseMillis,
    attemptTimeoutMillis = config.connection.timeoutMillis,
    detailedLogging = config.detailedLogging,
)

@Parcelize
data class WpsSecurityAuditTarget(
    val ssid: String,
    val mac: String? = null,
    /** 手动选择的起始阶段，或从历史记录恢复的阶段。 */
    val resumePhase: WpsSecurityAuditPhase = WpsSecurityAuditPhase.FAIRY_DUST,
    val resumeFirstHalf: String? = null,
    val resumeFirstHalfIndex: Int = 0,
    val resumeSecondHalfIndex: Int = 0,
) : Parcelable

/** 隐藏名称按明确选择的接入点区分，禁止用空名称猜测目标。 */
fun wpsAuditTargetKey(ssid: String, mac: String?): String =
    if (ssid.isEmpty()) "bssid:${requireNotNull(mac).lowercase()}" else "ssid:$ssid"

@Parcelize
data class WpsSecurityAuditTaskInput(
    val config: WpsSecurityAuditConfig,
    val targets: List<WpsSecurityAuditTarget>,
    /** 与弱密码记录共用的网卡选择及调度配置。 */
    val schedulerConfig: PskSecurityAuditConfig = PskSecurityAuditConfig(),
) : Parcelable
