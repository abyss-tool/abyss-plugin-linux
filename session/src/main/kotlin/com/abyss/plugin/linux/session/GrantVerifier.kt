package com.abyss.plugin.linux.session

import com.abyss.plugin.linux.runtime.api.CapabilityId
import com.abyss.plugin.linux.runtime.api.HostCallerTrust
import com.abyss.plugin.linux.runtime.api.SessionGrant

/**
 * 调用方身份（Android 侧由 `Binder.getCallingUid()` 反查 PackageManager 组装；
 * 本模块只做纯 JVM 判定 —— uid → 包集合 → 当前签名者摘要集）。
 *
 * @property isLocal 与运行时同进程（插件自带看板的本地调用，不跨 Binder）。
 */
data class CallerIdentity(
    val uid: Int,
    val packages: List<String> = emptyList(),
    /** 当前签名者证书 SHA-256（64 位 hex，大小写不限）。 */
    val signerSha256: Set<String> = emptySet(),
    val isLocal: Boolean = false,
)

/** 授权校验结论：放行，或携带 DC-102 错误码与人话原因的拒绝。 */
sealed class GrantCheck {
    data object Allowed : GrantCheck()

    data class Denied(val code: String, val reason: String) : GrantCheck()
}

/**
 * 会话钉扎信息（openSession 时由宿主签发的 grant 确定，整个会话生命周期不变）。
 *
 * [driverPackage] / [driverSignerSha256] 即 grant 的 callerPackage /
 * callerSignerSha256 —— 宿主为「实际使用本会话的一方」背书：可以是消费方插件
 * （应用构建器），也可以是宿主自己（内置终端）。
 */
data class SessionPins(
    val sessionId: String,
    val driverPackage: String,
    val driverSignerSha256: String,
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId 不得为空" }
        require(driverPackage.isNotBlank()) { "driverPackage 不得为空" }
        require(SIGNER.matches(driverSignerSha256)) { "driverSignerSha256 应为 64 位 hex → $driverSignerSha256" }
    }

    companion object {
        private val SIGNER = Regex("^[0-9a-fA-F]{64}$")
    }
}

/**
 * 会话授权校验器（ARC-102 §4 五元组 + ARC-104 §6 G-1 —— 纯 JVM）。
 *
 * 三道门：
 *  1. [checkRuntimeEntry] —— 运行时入口（getRuntimeInfo / openSession / ping）：
 *     仅宿主（包集合恰为宿主 + 发布者指纹命中）或本进程可调；
 *  2. [checkOpen] —— openSession 携带的 grant：能力匹配、未过期、签发时间不晚于
 *     当前时钟（留 60s 时钟偏差）；
 *  3. [checkSession] —— 会话方法（exec / PTY / 文件 / close）：grant 必须属于本
 *     会话且与 [SessionPins] 完全一致，调用方为本进程、宿主或 grant 钉定的
 *     driver（包名一致 + 当前签名者摘要命中）—— 其余一律 `E_DIRECT_BIND_DENIED`。
 *
 * 为什么 driver 校验以 Binder 身份为准而不是只看 grant：grant 是宿主签发的
 * 数据，转交给第三方后内容不变；而 Binder 调用方的 uid 无法伪造。把 grant 的
 * driver 字段与实际调用方身份逐项比对，等于把「谁能用这个会话」钉死在签发时
 * 宿主背书的那一个应用上。
 */
object GrantVerifier {

    /** 允许的时钟偏差（宿主与插件进程取自同一系统时钟，偏差只来自调用延迟）。 */
    const val CLOCK_SKEW_MS: Long = 60_000

    fun isHost(caller: CallerIdentity): Boolean =
        HostCallerTrust.isTrustedHost(caller.packages, caller.signerSha256)

    /** 门 1：运行时入口只对宿主 / 本进程开放。 */
    fun checkRuntimeEntry(caller: CallerIdentity): GrantCheck = when {
        caller.isLocal -> GrantCheck.Allowed
        isHost(caller) -> GrantCheck.Allowed
        else -> GrantCheck.Denied(
            code = "E_DIRECT_BIND_DENIED",
            reason = "运行时入口仅对深渊工具主壳开放（调用方 uid=${caller.uid}）",
        )
    }

    /** 门 2：openSession 的 grant 形态与时效。 */
    fun checkOpen(grant: SessionGrant, nowEpochMs: Long): GrantCheck {
        grantNotUsable(grant, nowEpochMs)?.let { return it }
        return GrantCheck.Allowed
    }

    /** 门 3：会话方法 —— grant 归属 + 调用方身份 = driver / 宿主 / 本进程。 */
    fun checkSession(
        grant: SessionGrant,
        pins: SessionPins,
        caller: CallerIdentity,
        nowEpochMs: Long,
    ): GrantCheck {
        grantNotUsable(grant, nowEpochMs)?.let { return it }
        if (grant.sessionId != pins.sessionId) {
            return GrantCheck.Denied("E_GRANT_INVALID", "grant 不属于本会话（sessionId 不一致）")
        }
        if (grant.callerPackage != pins.driverPackage ||
            !grant.callerSignerSha256.equals(pins.driverSignerSha256, ignoreCase = true)
        ) {
            return GrantCheck.Denied("E_GRANT_INVALID", "grant 的 driver 与会话签发时的 driver 不一致")
        }
        return when {
            caller.isLocal -> GrantCheck.Allowed
            isHost(caller) -> GrantCheck.Allowed
            isDriver(caller, pins) -> GrantCheck.Allowed
            else -> GrantCheck.Denied(
                code = "E_DIRECT_BIND_DENIED",
                reason = "调用方不是本会话的 driver（uid=${caller.uid}，包=${caller.packages}）",
            )
        }
    }

    /** grant 基本可用性：能力 / 时效 / 时钟倒流。 */
    private fun grantNotUsable(grant: SessionGrant, nowEpochMs: Long): GrantCheck.Denied? = when {
        grant.capability !in CapabilityId.REGISTERED ->
            GrantCheck.Denied(
                "E_CAPABILITY_MISMATCH",
                "grant 能力不是已注册的 Linux 运行时能力（${CapabilityId.REGISTERED.joinToString { it.value }}）",
            )
        grant.isExpired(nowEpochMs) ->
            GrantCheck.Denied("E_GRANT_EXPIRED", "grant 已过期（TTL ≤ ${SessionGrant.TTL_MAX_SEC}s），请向宿主重新申领")
        grant.issuedAtEpochMs > nowEpochMs + CLOCK_SKEW_MS ->
            GrantCheck.Denied("E_GRANT_INVALID", "grant 签发时间晚于当前时钟")
        else -> null
    }

    private fun isDriver(caller: CallerIdentity, pins: SessionPins): Boolean =
        caller.packages.size == 1 &&
            caller.packages.first() == pins.driverPackage &&
            caller.signerSha256.any { it.equals(pins.driverSignerSha256, ignoreCase = true) }
}
