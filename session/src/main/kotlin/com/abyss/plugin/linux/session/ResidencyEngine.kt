package com.abyss.plugin.linux.session

import com.abyss.plugin.linux.runtime.api.BackoffPolicy
import com.abyss.plugin.linux.runtime.api.PortRule
import com.abyss.plugin.linux.runtime.api.ResidentMeta
import com.abyss.plugin.linux.runtime.api.SessionGate
import com.abyss.plugin.linux.runtime.api.SessionState

/**
 * 常驻子态引擎（FR-004 / AC-005 / AC-006 · LIN-007 —— 纯 JVM，零 Android 依赖）。
 *
 * 常驻不是新的顶层状态：它只是 READY 会话上的一枚可逆标记（[ResidentMeta]），
 * 由本引擎按 sessionId 记账。**不引入第二套会话引擎** —— 顶层状态仍由
 * [SessionStateMachine] 的 10 态与 [SessionGate] 的 13 个操作门禁裁定，
 * 本类只在门禁放行（状态 = READY）后维护子态与有界重启计数。
 *
 * 有界重启（AC-006）：常驻进程意外退出 → 按退避策略（15s ×2 封顶 300s）重启，
 * 最多 [ResidentMeta.maxRestart] 次；耗尽后报 `X_RES_RESTART_EXHAUSTED`
 * 并**停止自动重启**（`recoverable=false`，UI 不得给无限重试按钮）。
 */
class ResidencyEngine(
    private val backoff: BackoffPolicy = BackoffPolicy(),
) {

    sealed interface Decision {

        /** 该会话不处于常驻状态（未进入 / 已退出 / 已耗尽）。 */
        data object NotResident : Decision

        /** 应在 [delayMs] 后重启；[meta] 为更新后的常驻元数据（restartCount 已递增）。 */
        data class Restart(val delayMs: Long, val meta: ResidentMeta) : Decision

        /** 重启次数耗尽：停止自动重启，错误码固定为 `X_RES_RESTART_EXHAUSTED`。 */
        data class Exhausted(val meta: ResidentMeta, val code: String = CODE_EXHAUSTED) : Decision

        /** 恢复成功（瞬态 RESTORE 结束，回到 READY + resident）。 */
        data class Restored(val meta: ResidentMeta) : Decision

        /** 恢复失败：回落 DEGRADED，错误码 `X_RES_RESTORE_FAILED`。 */
        data class RestoreFailed(val code: String = CODE_RESTORE_FAILED) : Decision
    }

    private val residents = LinkedHashMap<String, ResidentMeta>()

    fun isResident(sessionId: String): Boolean = residents.containsKey(sessionId)

    fun meta(sessionId: String): ResidentMeta? = residents[sessionId]

    /** 当前所有常驻会话（快照）。 */
    fun snapshot(): Map<String, ResidentMeta> = LinkedHashMap(residents)

    /**
     * 进入常驻（幂等：已在常驻则原样返回）。
     * 调用方须先以 `SessionGate.require(state, Op.ENTER_RESIDENT)` 确认状态为 READY。
     */
    fun enter(
        sessionId: String,
        state: SessionState,
        nowEpochMs: Long,
        boundPorts: List<PortRule> = emptyList(),
        fgsType: String = ResidentMeta.FGS_SPECIAL_USE,
        maxRestart: Int = ResidentMeta.MAX_RESTART,
    ): ResidentMeta {
        SessionGate.require(state, SessionGate.Op.ENTER_RESIDENT)
        residents[sessionId]?.let { return it }
        val meta = ResidentMeta(
            enteredAtEpochMs = nowEpochMs,
            maxRestart = maxRestart,
            boundPorts = boundPorts,
            fgsType = fgsType,
            backoff = backoff,
        )
        residents[sessionId] = meta
        return meta
    }

    /**
     * 退出常驻（I-3）：状态仍是 READY，仅清掉常驻标记。
     * @return 被清除的元数据；会话本就不在常驻则返回 null。
     */
    fun exit(sessionId: String, state: SessionState): ResidentMeta? {
        SessionGate.require(state, SessionGate.Op.EXIT_RESIDENT)
        return residents.remove(sessionId)
    }

    /**
     * 常驻进程意外退出后的裁决。
     *  - `restartCount < maxRestart` → [Decision.Restart]（等待 [Decision.Restart.delayMs] 后重启）；
     *  - 否则 → [Decision.Exhausted]（并移除常驻登记，之后 [isResident] 为 false）。
     * 非常驻会话 → [Decision.NotResident]。
     */
    fun onUnexpectedExit(sessionId: String, nowEpochMs: Long): Decision {
        val current = residents[sessionId] ?: return Decision.NotResident
        if (current.restartCount >= current.maxRestart) {
            residents.remove(sessionId)
            return Decision.Exhausted(current)
        }
        val next = current.restartedAt(nowEpochMs)
        residents[sessionId] = next
        return Decision.Restart(backoff.delayMs(current.restartCount), next)
    }

    /**
     * RESTORE 的收尾（I-2）：成功 → 回到 READY + resident；失败 → 回落 DEGRADED，
     * 并撤销常驻登记（降级档下不假装常驻）。
     */
    fun restoreFinished(sessionId: String, state: SessionState, success: Boolean): Decision {
        SessionGate.require(state, SessionGate.Op.RESTORE)
        val current = residents[sessionId] ?: return Decision.NotResident
        return if (success) {
            Decision.Restored(current)
        } else {
            residents.remove(sessionId)
            Decision.RestoreFailed()
        }
    }

    /** 会话关闭 / 回收时清账。 */
    fun clear(sessionId: String) {
        residents.remove(sessionId)
    }

    fun clearAll() {
        residents.clear()
    }

    companion object {
        const val CODE_EXHAUSTED: String = "X_RES_RESTART_EXHAUSTED"
        const val CODE_RESTORE_FAILED: String = "X_RES_RESTORE_FAILED"
    }
}
