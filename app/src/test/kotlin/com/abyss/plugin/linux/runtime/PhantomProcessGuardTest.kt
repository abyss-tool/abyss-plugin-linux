package com.abyss.plugin.linux.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 系统子进程限制（幻影进程管理）的判定与关闭命令：按 Android 版本给出正确且有序的步骤。 */
class PhantomProcessGuardTest {

    @Test
    fun `Android 12 起才存在这一机制`() {
        assertFalse(PhantomProcessGuard.applicable(29))
        assertFalse(PhantomProcessGuard.applicable(30))
        assertTrue(PhantomProcessGuard.applicable(31))
        assertTrue(PhantomProcessGuard.applicable(36))
    }

    @Test
    fun `开关输出转状态 没设置过等于默认的限制中`() {
        assertEquals(PhantomProcessGuard.State.DISABLED, PhantomProcessGuard.stateOf("0"))
        assertEquals(PhantomProcessGuard.State.DISABLED, PhantomProcessGuard.stateOf(" false "))
        assertEquals(PhantomProcessGuard.State.RESTRICTING, PhantomProcessGuard.stateOf("null"))
        assertEquals(PhantomProcessGuard.State.RESTRICTING, PhantomProcessGuard.stateOf("1"))
        assertEquals(PhantomProcessGuard.State.RESTRICTING, PhantomProcessGuard.stateOf(""))
        assertEquals(PhantomProcessGuard.State.UNKNOWN, PhantomProcessGuard.stateOf("Error: permission denied"))
    }

    @Test
    fun `Android 12 与 12L 先停云端同步并抬高上限 再关开关`() {
        val commands = PhantomProcessGuard.remedyCommands(31)
        assertEquals(
            listOf("/system/bin/device_config", "set_sync_disabled_for_tests", "persistent"),
            commands[0],
        )
        assertEquals(
            listOf("/system/bin/device_config", "put", "activity_manager", "max_phantom_processes", "2147483647"),
            commands[1],
        )
        assertEquals(listOf("/system/bin/settings", "put", "global", "settings_enable_monitor_phantom_procs", "false"), commands[2])
        assertEquals(3, PhantomProcessGuard.remedyCommands(32).size)
    }

    @Test
    fun `Android 13 及以上只需要关开关`() {
        val expected = listOf(listOf("/system/bin/settings", "put", "global", "settings_enable_monitor_phantom_procs", "false"))
        assertEquals(expected, PhantomProcessGuard.remedyCommands(33))
        assertEquals(expected, PhantomProcessGuard.remedyCommands(34))
        assertEquals(expected, PhantomProcessGuard.remedyCommands(36))
    }

    @Test
    fun `检测命令与手动步骤随版本变化`() {
        assertEquals(
            listOf("/system/bin/settings", "get", "global", "settings_enable_monitor_phantom_procs"),
            PhantomProcessGuard.checkArgv(),
        )
        val android13 = PhantomProcessGuard.manualSteps(33).joinToString("\n")
        assertTrue(android13.contains("Android 12 ～ 13"))
        assertTrue(android13.contains("settings put global settings_enable_monitor_phantom_procs false"))
        assertFalse(android13.contains("开发者选项"))

        val android14 = PhantomProcessGuard.manualSteps(34).joinToString("\n")
        assertTrue(android14.contains("停用子进程限制"))
        assertTrue(android14.contains("重启手机"))
        assertFalse(android14.contains("device_config"))
    }
}
