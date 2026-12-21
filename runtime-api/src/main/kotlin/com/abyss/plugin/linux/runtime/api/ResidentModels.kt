package com.abyss.plugin.linux.runtime.api

import kotlinx.serialization.Serializable

/**
 * 常驻会话元数据（FR-004 · LIN-007 —— 常驻是 READY 的**可逆子态**，不新增顶层状态）。
 *
 * 不变式（对现状 10 态状态机的最小增量，AC-005）：
 *  - I-1 READY 可带 `resident != null`；BUSY 不消除 resident；
 *  - I-2 RESTORE 为瞬态子态（快照 / 唤醒恢复），失败回落 DEGRADED；
 *  - I-3 退出常驻 → `resident = null`，状态仍为 READY；
 *  - I-4 grant TTL ≤ 300s 不变；常驻靠心跳重签（复用不延长，不引入第二套会话引擎）。
 *
 * 平台硬约束如实告知：免 Root 下不承诺 7×24 常驻（phantom process killer、
 * FGS 超时回调、厂商省电策略都可能终止常驻进程）。
 */
@Serializable
data class ResidentMeta(
    val enteredAtEpochMs: Long,
    val restartCount: Int = 0,
    val maxRestart: Int = MAX_RESTART,
    /** 常驻会话已绑定的端口规则（仅回环 + 高位端口）。 */
    val boundPorts: List<PortRule> = emptyList(),
    /** 前台服务类型（合规声明）：`specialUse` / `connectedDevice`。 */
    val fgsType: String = FGS_SPECIAL_USE,
    val backoff: BackoffPolicy = BackoffPolicy(),
) {
    init {
        require(enteredAtEpochMs >= 0) { "enteredAtEpochMs 不得为负 → $enteredAtEpochMs" }
        require(restartCount in 0..maxRestart) { "restartCount 应在 0..$maxRestart → $restartCount" }
        require(maxRestart in 0..MAX_RESTART_LIMIT) { "maxRestart 应在 0..$MAX_RESTART_LIMIT → $maxRestart（有界重启，禁止无限重试）" }
        require(fgsType == FGS_SPECIAL_USE || fgsType == FGS_CONNECTED_DEVICE) {
            "fgsType 应为 specialUse / connectedDevice → $fgsType（FGS 类型化合规声明）"
        }
        require(boundPorts.size <= MAX_BOUND_PORTS) { "常驻会话绑定端口上限 $MAX_BOUND_PORTS → ${boundPorts.size}" }
    }

    /** 重启次数是否已用尽（耗尽后停止自动重启，报 `X_RES_RESTART_EXHAUSTED`）。 */
    val exhausted: Boolean get() = restartCount >= maxRestart

    fun restartedAt(nowEpochMs: Long): ResidentMeta = copy(enteredAtEpochMs = nowEpochMs, restartCount = restartCount + 1)

    companion object {
        const val MAX_RESTART: Int = 5
        const val MAX_RESTART_LIMIT: Int = 10
        const val MAX_BOUND_PORTS: Int = 16
        const val FGS_SPECIAL_USE: String = "specialUse"
        const val FGS_CONNECTED_DEVICE: String = "connectedDevice"
    }
}

/**
 * 端口转发规则（LIN-007 / SRV-100）。
 *
 * 安全边界：只允许绑定回环地址（VNC / 控制台 / 服务端口一律不得暴露到局域网或公网，
 * SEC-T14 / AC-011 / AC-013）；宿主侧端口只开放高位端口（<1024 的低端口在免 Root
 * 下不可用，如实说明而不是静默失败）。
 */
@Serializable
data class PortRule(
    val guestPort: Int,
    val hostPort: Int,
    val protocol: String = PROTOCOL_TCP,
    val bindAddress: String = LOOPBACK,
) {
    init {
        require(guestPort in 1..65535) { "guestPort 应在 1..65535 → $guestPort" }
        require(hostPort in MIN_HOST_PORT..65535) {
            "hostPort 应在 $MIN_HOST_PORT..65535 → $hostPort（免 Root 下低端口不可用）"
        }
        require(protocol == PROTOCOL_TCP || protocol == PROTOCOL_UDP) { "protocol 应为 tcp / udp → $protocol" }
        require(bindAddress == LOOPBACK) { "bindAddress 只允许 $LOOPBACK → $bindAddress（端口不得对外暴露）" }
    }

    companion object {
        const val LOOPBACK: String = "127.0.0.1"
        const val MIN_HOST_PORT: Int = 1024
        const val PROTOCOL_TCP: String = "tcp"
        const val PROTOCOL_UDP: String = "udp"
    }
}

/**
 * 有界重启退避策略（AC-006）：15s 起、每次 ×2、封顶 300s；配合 [ResidentMeta.maxRestart]
 * 保证「连续退出 5 次后停止自动重启」，绝不无限重试。
 */
@Serializable
data class BackoffPolicy(
    val initialMs: Long = DEFAULT_INITIAL_MS,
    val multiplier: Double = DEFAULT_MULTIPLIER,
    val maxMs: Long = DEFAULT_MAX_MS,
) {
    init {
        require(initialMs > 0) { "initialMs 应为正数 → $initialMs" }
        require(multiplier >= 1.0) { "multiplier 应 ≥ 1.0 → $multiplier（退避必须单调不减）" }
        require(maxMs >= initialMs) { "maxMs 应 ≥ initialMs → $maxMs < $initialMs" }
    }

    /** 第 [restartIndex] 次重启（从 0 起）前应等待的毫秒数（封顶 [maxMs]，防乘法溢出）。 */
    fun delayMs(restartIndex: Int): Long {
        require(restartIndex >= 0) { "restartIndex 不得为负 → $restartIndex" }
        var delay = initialMs
        repeat(restartIndex) {
            delay = if (delay >= maxMs) maxMs else minOf(maxMs, (delay * multiplier).toLong().coerceAtLeast(delay))
        }
        return delay.coerceAtMost(maxMs)
    }

    companion object {
        const val DEFAULT_INITIAL_MS: Long = 15_000
        const val DEFAULT_MULTIPLIER: Double = 2.0
        const val DEFAULT_MAX_MS: Long = 300_000
    }
}
