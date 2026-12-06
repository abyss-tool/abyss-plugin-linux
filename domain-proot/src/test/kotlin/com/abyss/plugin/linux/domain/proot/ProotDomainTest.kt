package com.abyss.plugin.linux.domain.proot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ProotDomainTest {

    private val engine = "/data/user/0/com.abyss.plugin.linux/files/engine/proot"
    private val rootfs = "/data/user/0/com.abyss.plugin.linux/files/domains/proot/rootfs"

    @Test
    fun `启动 argv 以真实引擎路径开头且无 shell 拼接`() {
        val argv = ProotDomain.launchArgv(
            enginePath = engine,
            rootfsPath = rootfs,
            cwd = "/workspace/build-1000",
            binds = listOf(ProotDomain.Bind("/data/user/0/com.abyss.plugin.linux/files/work/s-1", "/workspace")),
            command = listOf("apk", "--version"),
        )
        assertEquals(engine, argv.first())
        assertEquals(ProotDomain.OPTION_KILL_ON_EXIT, argv[1])
        assertEquals(listOf("-r", rootfs), argv.subList(2, 4))
        assertTrue(argv.containsAll(listOf("/dev:/dev", "/proc:/proc", "/sys:/sys")))
        assertTrue(argv.contains("/data/user/0/com.abyss.plugin.linux/files/work/s-1:/workspace"))
        assertTrue(argv.contains("-0"))
        assertEquals(listOf("-w", "/workspace/build-1000", "--"), argv.subList(argv.size - 5, argv.size - 2))
        assertEquals(listOf("apk", "--version"), argv.takeLast(2))
        assertTrue(argv.none { it.contains("; ") || it == "|&" || it.contains("$(") })
    }

    @Test
    fun `系统挂载点始终绑定且顺序稳定`() {
        val argv = ProotDomain.launchArgv(engine, rootfs, cwd = "/", command = listOf("ls"))
        assertEquals(listOf("-b", "/dev:/dev", "-b", "/proc:/proc", "-b", "/sys:/sys"), argv.subList(4, 10))
    }

    @Test
    fun `绑定挂载形态与穿越拒绝`() {
        ProotDomain.Bind(hostPath = "/cache", guestPath = "/cache", readOnly = true)
        for (bad in listOf(
            { ProotDomain.Bind(hostPath = "/cache", guestPath = "/../escape") },
            { ProotDomain.Bind(hostPath = "cache", guestPath = "/cache") },
            { ProotDomain.Bind(hostPath = "/a:b", guestPath = "/cache") },
        )) {
            try {
                bad()
                fail("非法绑定必须被拒绝")
            } catch (expected: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun `空参数与相对路径 fail-closed`() {
        for (bad in listOf(
            { ProotDomain.launchArgv(enginePath = "", rootfsPath = rootfs, cwd = "/w", command = listOf("ls")) },
            { ProotDomain.launchArgv(engine, rootfsPath = "relative", cwd = "/w", command = listOf("ls")) },
            { ProotDomain.launchArgv(engine, rootfsPath = rootfs, cwd = "workspace", command = listOf("ls")) },
            { ProotDomain.launchArgv(engine, rootfsPath = rootfs, cwd = "/w", command = emptyList()) },
            { ProotDomain.launchArgv(engine, rootfsPath = rootfs, cwd = "/w", command = listOf("ls", "")) },
        )) {
            try {
                bad()
                fail("非法参数必须被拒绝")
            } catch (expected: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun `会话环境透传白名单与非法键拒绝`() {
        val env = ProotDomain.sessionEnv(mapOf("GRADLE_OPTS" to "-Xmx2048m"))
        assertEquals("/root", env["HOME"])
        assertEquals("-Xmx2048m", env["GRADLE_OPTS"])
        for (bad in listOf(mapOf("BAD KEY" to "x"), mapOf("A=B" to "x"))) {
            try {
                ProotDomain.sessionEnv(bad)
                fail("非法 env 键必须被拒绝：$bad")
            } catch (expected: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun `引擎环境关闭 seccomp 并指定临时目录`() {
        val env = ProotDomain.engineEnv("/data/user/0/com.abyss.plugin.linux/cache/proot-tmp")
        assertEquals("1", env["PROOT_NO_SECCOMP"])
        assertEquals("/data/user/0/com.abyss.plugin.linux/cache/proot-tmp", env["PROOT_TMP_DIR"])
        assertEquals(
            listOf("A=1", "B=2"),
            ProotDomain.toEnvList(linkedMapOf("A" to "1", "B" to "2")),
        )
        try {
            ProotDomain.engineEnv("relative")
            fail("相对临时目录必须被拒绝")
        } catch (expected: IllegalArgumentException) {
        }
    }
}
