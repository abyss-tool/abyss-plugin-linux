package com.abyss.plugin.linux.runtime.api

import com.abyss.plugin.linux.runtime.api.Feature.EXEC
import com.abyss.plugin.linux.runtime.api.Feature.RESIDENT_SESSION
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 常驻子态模型与有界退避（FR-004 · AC-005 I-1~I-4 · AC-006）。 */
class ResidentModelsTest {

    @Test
    fun `退避时间表 15s 翻倍封顶 300s`() {
        val policy = BackoffPolicy()
        assertEquals(listOf(15_000L, 30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L),
            (0..6).map { policy.delayMs(it) })
    }

    @Test
    fun `退避策略形态校验`() {
        try {
            BackoffPolicy(initialMs = 0)
            fail("initialMs 必须为正")
        } catch (expected: IllegalArgumentException) {
        }
        try {
            BackoffPolicy(multiplier = 0.5)
            fail("退避必须单调不减")
        } catch (expected: IllegalArgumentException) {
        }
        try {
            BackoffPolicy(initialMs = 1000, maxMs = 500)
            fail("maxMs 不得小于 initialMs")
        } catch (expected: IllegalArgumentException) {
        }
    }

    @Test
    fun `端口规则只允许回环与高位端口`() {
        val rule = PortRule(guestPort = 80, hostPort = 8080)
        assertEquals(PortRule.LOOPBACK, rule.bindAddress)
        listOf(
            { PortRule(80, 80) }, // 低端口
            { PortRule(80, 8080, bindAddress = "0.0.0.0") }, // 对外暴露
            { PortRule(70000, 8080) },
            { PortRule(80, 8080, protocol = "sctp") },
        ).forEach { build ->
            try {
                build()
                fail("畸形端口规则应被拒绝")
            } catch (expected: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun `常驻元数据有界重启`() {
        val meta = ResidentMeta(enteredAtEpochMs = 1_000L)
        assertFalse(meta.exhausted)
        var current = meta
        repeat(ResidentMeta.MAX_RESTART) { current = current.restartedAt(2_000L) }
        assertEquals(ResidentMeta.MAX_RESTART, current.restartCount)
        assertTrue(current.exhausted)
        try {
            current.restartedAt(3_000L)
            fail("超出 maxRestart 的重启应被拒绝")
        } catch (expected: IllegalArgumentException) {
        }
        try {
            ResidentMeta(1_000L, fgsType = "dataSync")
            fail("FGS 类型须为合规声明值")
        } catch (expected: IllegalArgumentException) {
        }
    }

    @Test
    fun `RuntimeSession - READY 可带常驻 BUSY 不消除 其余状态不得携带`() {
        val resident = ResidentMeta(enteredAtEpochMs = 1_000L)
        val features = setOf(EXEC, RESIDENT_SESSION)
        assertTrue(RuntimeSession("s", RuntimeDomain.PROOT_USERLAND, SessionState.READY, grantedFeatures = features, resident = resident).resident != null)
        assertTrue(RuntimeSession("s", RuntimeDomain.PROOT_USERLAND, SessionState.BUSY, grantedFeatures = features, resident = resident).resident != null)
        listOf(SessionState.UNINITIALIZED, SessionState.PROBING, SessionState.DEGRADED, SessionState.UNAVAILABLE, SessionState.CLOSING, SessionState.CLOSED)
            .forEach { state ->
                try {
                    RuntimeSession("s", RuntimeDomain.PROOT_USERLAND, state, grantedFeatures = features, resident = resident)
                    fail("状态 $state 不得携带常驻标记")
                } catch (expected: IllegalArgumentException) {
                    assertTrue(expected.message!!.contains("AC-005"))
                }
            }
        try {
            RuntimeSession("s", RuntimeDomain.PROOT_USERLAND, SessionState.READY, grantedFeatures = setOf(EXEC), resident = resident)
            fail("未授予 RESIDENT_SESSION 的会话不得标记常驻")
        } catch (expected: IllegalArgumentException) {
        }
        // 临时会话（resident=null）在 10 态下语义不变
        assertEquals(null, RuntimeSession("s", RuntimeDomain.PROOT_USERLAND, SessionState.READY, grantedFeatures = setOf(EXEC)).resident)
    }
}
