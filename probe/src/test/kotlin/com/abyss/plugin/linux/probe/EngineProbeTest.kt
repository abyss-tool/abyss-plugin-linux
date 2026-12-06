package com.abyss.plugin.linux.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineProbeTest {

    @Test
    fun `沙箱自检通过优先使用应用沙箱`() {
        val decision = EngineProbe.decide(sandboxSmokeOk = true, shizukuRunning = true, shizukuGranted = true)
        assertEquals(EngineProbe.Level.SANDBOX, decision.level)
        assertEquals(EngineProbe.HOST_SANDBOX, decision.hostId)
        assertEquals(EngineProbe.CODE_OK, decision.code)
    }

    @Test
    fun `沙箱不可用时已授权则退到 shell 上下文`() {
        val decision = EngineProbe.decide(sandboxSmokeOk = false, shizukuRunning = true, shizukuGranted = true)
        assertEquals(EngineProbe.Level.SHELL, decision.level)
        assertEquals(EngineProbe.HOST_SHELL, decision.hostId)
        assertEquals(EngineProbe.CODE_OK, decision.code)
    }

    @Test
    fun `沙箱不可用且 Shizuku 未运行给出启动指引`() {
        val decision = EngineProbe.decide(sandboxSmokeOk = false, shizukuRunning = false, shizukuGranted = false)
        assertEquals(EngineProbe.Level.BLOCKED, decision.level)
        assertEquals(EngineProbe.CODE_SHIZUKU_NOT_RUNNING, decision.code)
        assertTrue(decision.humanMessage.contains("启动 Shizuku"))
    }

    @Test
    fun `沙箱不可用且未授权给出授权指引`() {
        val decision = EngineProbe.decide(sandboxSmokeOk = false, shizukuRunning = true, shizukuGranted = false)
        assertEquals(EngineProbe.Level.BLOCKED, decision.level)
        assertEquals(EngineProbe.CODE_SHIZUKU_NOT_GRANTED, decision.code)
        assertTrue(decision.humanMessage.contains("授权"))
    }

    @Test
    fun `自检命令是 argv 数组且以固定输出判定`() {
        val argv = EngineProbe.smokeArgv("/engine/proot", "/rootfs", "/workspace")
        assertEquals("/engine/proot", argv.first())
        assertEquals(listOf("/bin/sh", "-c", "echo abyss-ok"), argv.takeLast(3))
        assertTrue(argv.contains("--kill-on-exit"))
        assertEquals("abyss-ok", EngineProbe.SMOKE_OUTPUT)
    }
}
