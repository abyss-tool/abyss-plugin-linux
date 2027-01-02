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

    @Test
    fun `有开机次数时只看开机次数 手动改时间不影响`() {
        // 同一次开机内，即使墙上时钟被往前拨了很多，也仍是等待重启
        assertTrue(PhantomProcessGuard.rebootPendingSince(50_000L, 1_000L, 60_000L, 9_000_001_000L, remedyBootCount = 7, nowBootCount = 7))
        // 开机次数变了 = 重启过
        assertFalse(PhantomProcessGuard.rebootPendingSince(50_000L, 1_000L, 10_000L, 2_000L, remedyBootCount = 7, nowBootCount = 8))
        // 任何一边没有开机次数 → 退回时间比对
        assertTrue(PhantomProcessGuard.rebootPendingSince(50_000L, 1_000L, 60_000L, 2_000L, remedyBootCount = -1, nowBootCount = 8))
    }

    @Test
    fun `关闭后没有重启就一直显示等待重启`() {
        // 关闭时：开机 10 小时、墙上时钟 T；稍后（没重启）开机计时与墙上时钟走过同样的时间
        val uptime = 10 * 3_600_000L
        val wall = 1_700_000_000_000L
        assertTrue(PhantomProcessGuard.rebootPendingSince(uptime, wall, uptime + 60_000L, wall + 60_000L))
        assertTrue(PhantomProcessGuard.rebootPendingSince(uptime, wall, uptime + 3 * 86_400_000L, wall + 3 * 86_400_000L))
    }

    @Test
    fun `重启过（开机计时归零）就视为已生效`() {
        val uptime = 10 * 3_600_000L
        val wall = 1_700_000_000_000L
        // 重启后开机 2 分钟、墙上时钟过了 5 分钟
        assertFalse(PhantomProcessGuard.rebootPendingSince(uptime, wall, 120_000L, wall + 300_000L))
        // 重启后用了很久，开机计时超过了关闭时的值：墙上时钟多出的关机时间仍然暴露这次重启
        assertFalse(PhantomProcessGuard.rebootPendingSince(uptime, wall, uptime + 86_400_000L, wall + 86_400_000L + 300_000L))
    }

    @Test
    fun `没有记录或手动改过时间时的边界`() {
        assertFalse(PhantomProcessGuard.rebootPendingSince(0L, 0L, 5_000L, 1L))
        assertFalse(PhantomProcessGuard.rebootPendingSince(5_000L, 0L, 6_000L, 1L))
        // 没重启、系统把墙上时钟往回拨了 1 小时：仍是等待重启
        val uptime = 50_000L
        val wall = 1_700_000_000_000L
        assertTrue(PhantomProcessGuard.rebootPendingSince(uptime, wall, uptime + 1_000L, wall - 3_600_000L))
    }
}
