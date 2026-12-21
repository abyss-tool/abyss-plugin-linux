package com.abyss.plugin.linux.session

import com.abyss.plugin.linux.runtime.api.SessionGate
import com.abyss.plugin.linux.runtime.api.SessionGate.Op
import com.abyss.plugin.linux.runtime.api.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 状态 × 操作门禁全矩阵（AC-005：10 态 × 13 Op = 130 格逐格断言）。
 *
 * 期望表是规格表的手工誊写（ARC-101 §2 + FR-004 常驻三操作），实现若与规格漂移，
 * 对应格立即红灯。顶层状态集合恒为 10 态 —— 常驻是 READY 的子态，不新增顶层状态。
 */
class SessionGateMatrixTest {

    private val ops: List<Op> = Op.entries.toList()

    /** 规格：每个状态下允许的操作集合（未列出的操作一律拒绝）。 */
    private val allowed: Map<SessionState, Set<Op>> = mapOf(
        SessionState.UNINITIALIZED to setOf(Op.PROGRESS_QUERY, Op.STATE_QUERY),
        SessionState.ASSET_CHECKING to setOf(Op.PROGRESS_QUERY, Op.CANCEL_DOWNLOAD, Op.STATE_QUERY),
        SessionState.ASSET_DOWNLOADING to setOf(Op.PROGRESS_QUERY, Op.CANCEL_DOWNLOAD, Op.STATE_QUERY),
        SessionState.PROBING to setOf(Op.PROGRESS_QUERY, Op.STATE_QUERY),
        SessionState.DEGRADED to setOf(Op.PROGRESS_QUERY, Op.STATE_QUERY, Op.DEGRADE_GUIDE, Op.CLOSE),
        SessionState.READY to setOf(
            Op.EXEC, Op.PTY, Op.FILE_IN, Op.FILE_OUT, Op.PROGRESS_QUERY, Op.STATE_QUERY, Op.CLOSE,
            Op.ENTER_RESIDENT, Op.EXIT_RESIDENT, Op.RESTORE,
        ),
        SessionState.BUSY to setOf(Op.PROGRESS_QUERY, Op.STATE_QUERY, Op.CLOSE),
        SessionState.UNAVAILABLE to setOf(Op.PROGRESS_QUERY, Op.STATE_QUERY, Op.CLOSE),
        SessionState.CLOSING to setOf(Op.STATE_QUERY),
        SessionState.CLOSED to setOf(Op.STATE_QUERY),
    )

    @Test
    fun `矩阵规模 10 态 × 13 操作`() {
        assertEquals(10, SessionState.entries.size)
        assertEquals(13, ops.size)
        assertEquals(130, SessionState.entries.size * ops.size)
        assertEquals(SessionState.entries.toSet(), allowed.keys)
    }

    @Test
    fun `130 格逐格断言`() {
        var allowedCells = 0
        var deniedCells = 0
        SessionState.entries.forEach { state ->
            ops.forEach { op ->
                val expected = op in allowed.getValue(state)
                val actual = SessionGate.check(state, op)
                if (expected) {
                    allowedCells++
                    assertTrue("状态 ${state.id} 应允许 ${op.id}，实际拒绝码 $actual", actual == null)
                } else {
                    deniedCells++
                    assertTrue("状态 ${state.id} 应拒绝 ${op.id}", actual != null && actual.isNotEmpty())
                }
            }
        }
        assertEquals(32, allowedCells)
        assertEquals(98, deniedCells)
    }

    @Test
    fun `拒绝码按状态归类`() {
        SessionState.entries.forEach { state ->
            ops.forEach { op ->
                val code = SessionGate.check(state, op) ?: return@forEach
                val expected = when {
                    state == SessionState.CLOSED || state == SessionState.CLOSING -> "E_SESSION_CLOSED"
                    state == SessionState.BUSY && op == Op.EXEC -> "E_CONCURRENT_LIMIT"
                    state == SessionState.UNAVAILABLE -> "E_RUNTIME_UNAVAILABLE"
                    op in SessionGate.RESIDENT_OPS -> "X_RES_NOT_RESIDENT"
                    else -> "E_SESSION_CLOSED"
                }
                assertEquals("状态 ${state.id} × ${op.id}", expected, code)
            }
        }
    }

    @Test
    fun `常驻三操作仅在 READY 放行`() {
        SessionGate.RESIDENT_OPS.forEach { op ->
            assertEquals(null, SessionGate.check(SessionState.READY, op))
            SessionState.entries.filter { it != SessionState.READY }.forEach { state ->
                assertTrue("状态 ${state.id} 不得放行 ${op.id}", SessionGate.check(state, op) != null)
            }
        }
        // BUSY 不消除常驻，但进入 / 退出 / 恢复须等任务结束
        assertEquals("X_RES_NOT_RESIDENT", SessionGate.check(SessionState.BUSY, Op.ENTER_RESIDENT))
        assertEquals("X_RES_NOT_RESIDENT", SessionGate.check(SessionState.BUSY, Op.EXIT_RESIDENT))
        assertEquals("X_RES_NOT_RESIDENT", SessionGate.check(SessionState.DEGRADED, Op.RESTORE))
    }

    @Test
    fun `require 抛带错误码的 IllegalSessionOperation（fail-closed 不吞异常）`() {
        try {
            SessionGate.require(SessionState.CLOSED, Op.EXEC)
            fail("CLOSED 态 exec 必须被拒绝")
        } catch (expected: IllegalSessionOperation) {
            assertEquals("E_SESSION_CLOSED", expected.code)
        }
        try {
            SessionGate.require(SessionState.PROBING, Op.ENTER_RESIDENT)
            fail("非 READY 态进入常驻必须被拒绝")
        } catch (expected: IllegalSessionOperation) {
            assertEquals("X_RES_NOT_RESIDENT", expected.code)
        }
    }
}
