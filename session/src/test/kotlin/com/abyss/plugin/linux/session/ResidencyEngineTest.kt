package com.abyss.plugin.linux.session

import com.abyss.plugin.linux.runtime.api.BackoffPolicy
import com.abyss.plugin.linux.runtime.api.PortRule
import com.abyss.plugin.linux.runtime.api.ResidentMeta
import com.abyss.plugin.linux.runtime.api.RuntimeDomain
import com.abyss.plugin.linux.runtime.api.RuntimeSession
import com.abyss.plugin.linux.runtime.api.SessionState
import com.abyss.plugin.linux.runtime.api.Feature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 常驻子态引擎（FR-004 · AC-005 常驻为 READY 子态 · AC-006 有界重启与退避）。 */
class ResidencyEngineTest {

    private val engine = ResidencyEngine()

    @Test
    fun `进入与退出常驻 - 顶层状态始终 READY`() {
        var state = SessionState.READY
        val meta = engine.enter("s1", state, nowEpochMs = 1_000)
        assertTrue(engine.isResident("s1"))
        assertEquals(0, meta.restartCount)
        // 幂等：重复进入不重置计数
        assertTrue(engine.enter("s1", state, nowEpochMs = 2_000) === engine.meta("s1"))
        state = SessionState.READY
        val removed = engine.exit("s1", state)
        assertEquals(meta, removed)
        assertFalse(engine.isResident("s1"))
        assertEquals(SessionState.READY, state)
        assertNull(engine.exit("s1", state))
    }

    @Test
    fun `非 READY 态不得进入或退出常驻（经 SessionGate 门禁）`() {
        listOf(SessionState.BUSY, SessionState.DEGRADED, SessionState.PROBING).forEach { state ->
            try {
                engine.enter("s1", state, 1_000)
                fail("状态 ${state.id} 不得进入常驻")
            } catch (expected: IllegalSessionOperation) {
                assertEquals("X_RES_NOT_RESIDENT", expected.code)
            }
        }
        // 终态的拒绝码沿用会话语义（CLOSED 上任何操作都是 E_SESSION_CLOSED），不另起常驻码。
        try {
            engine.enter("s1", SessionState.CLOSED, 1_000)
            fail("CLOSED 态不得进入常驻")
        } catch (expected: IllegalSessionOperation) {
            assertEquals("E_SESSION_CLOSED", expected.code)
        }
        assertFalse(engine.isResident("s1"))
    }

    @Test
    fun `有界重启 - 前五次按退避重启 第六次耗尽并停止`() {
        engine.enter("s1", SessionState.READY, nowEpochMs = 0)
        val delays = mutableListOf<Long>()
        repeat(ResidentMeta.MAX_RESTART) { index ->
            val decision = engine.onUnexpectedExit("s1", nowEpochMs = 10_000L * (index + 1))
            assertTrue("第 ${index + 1} 次退出应重启，实际 $decision", decision is ResidencyEngine.Decision.Restart)
            decision as ResidencyEngine.Decision.Restart
            delays += decision.delayMs
            assertEquals(index + 1, decision.meta.restartCount)
        }
        assertEquals(listOf(15_000L, 30_000L, 60_000L, 120_000L, 240_000L), delays)
        val sixth = engine.onUnexpectedExit("s1", nowEpochMs = 99_000)
        assertTrue(sixth is ResidencyEngine.Decision.Exhausted)
        sixth as ResidencyEngine.Decision.Exhausted
        assertEquals("X_RES_RESTART_EXHAUSTED", sixth.code)
        assertEquals(ResidentMeta.MAX_RESTART, sixth.meta.restartCount)
        // 耗尽后不再常驻：后续退出按非常驻处理（绝不无限重试）
        assertFalse(engine.isResident("s1"))
        assertEquals(ResidencyEngine.Decision.NotResident, engine.onUnexpectedExit("s1", 100_000))
    }

    @Test
    fun `非常驻会话的退出不做任何重启`() {
        assertEquals(ResidencyEngine.Decision.NotResident, engine.onUnexpectedExit("none", 1))
        assertEquals(ResidencyEngine.Decision.NotResident, engine.restoreFinished("none", SessionState.READY, success = true))
    }

    @Test
    fun `RESTORE 成功回到 READY 加常驻 失败回落并撤销常驻`() {
        engine.enter("s2", SessionState.READY, 1_000)
        val ok = engine.restoreFinished("s2", SessionState.READY, success = true)
        assertTrue(ok is ResidencyEngine.Decision.Restored)
        assertTrue(engine.isResident("s2"))
        val failed = engine.restoreFinished("s2", SessionState.READY, success = false)
        assertTrue(failed is ResidencyEngine.Decision.RestoreFailed)
        assertEquals("X_RES_RESTORE_FAILED", (failed as ResidencyEngine.Decision.RestoreFailed).code)
        assertFalse(engine.isResident("s2"))
    }

    @Test
    fun `常驻会话快照携带 RESIDENT_SESSION 且 BUSY 不消除`() {
        val meta = engine.enter("s3", SessionState.READY, 1_000, boundPorts = listOf(PortRule(80, 8080)))
        val features = setOf(Feature.EXEC, Feature.RESIDENT_SESSION)
        val busy = RuntimeSession("s3", RuntimeDomain.PROOT_USERLAND, SessionState.BUSY, grantedFeatures = features, resident = meta)
        assertEquals(meta, busy.resident)
        assertEquals(listOf(PortRule(80, 8080)), busy.resident!!.boundPorts)
        engine.clearAll()
        assertFalse(engine.isResident("s3"))
    }

    @Test
    fun `自定义退避策略`() {
        val fast = ResidencyEngine(backoff = BackoffPolicy(initialMs = 1_000, multiplier = 3.0, maxMs = 10_000))
        fast.enter("s4", SessionState.READY, 0)
        assertEquals(1_000L, (fast.onUnexpectedExit("s4", 1) as ResidencyEngine.Decision.Restart).delayMs)
        assertEquals(3_000L, (fast.onUnexpectedExit("s4", 2) as ResidencyEngine.Decision.Restart).delayMs)
        assertEquals(9_000L, (fast.onUnexpectedExit("s4", 3) as ResidencyEngine.Decision.Restart).delayMs)
        assertEquals(10_000L, (fast.onUnexpectedExit("s4", 4) as ResidencyEngine.Decision.Restart).delayMs)
    }
}
