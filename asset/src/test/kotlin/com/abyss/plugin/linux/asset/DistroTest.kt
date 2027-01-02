package com.abyss.plugin.linux.asset

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 发行版模型：软件包管理命令的形态与两种包管理器输出的解析。 */
class DistroTest {

    @Test
    fun `未知或缺失的发行版回退 Alpine`() {
        assertEquals(Distro.ALPINE, Distro.fromId(null))
        assertEquals(Distro.ALPINE, Distro.fromId("debian"))
        assertEquals(Distro.UBUNTU, Distro.fromId("ubuntu"))
    }

    @Test
    fun `apk 命令不带环境变量 apt 命令带非交互前端`() {
        val apk = PkgCommands.of(Distro.ALPINE)
        assertEquals(listOf("apk", "add", "--no-progress", "curl"), apk.install(listOf("curl")))
        assertEquals(listOf("apk", "info", "-e", "curl", "jq"), apk.checkInstalled(listOf("curl", "jq")))
        assertTrue(apk.env.isEmpty())

        val apt = PkgCommands.of(Distro.UBUNTU)
        assertEquals("noninteractive", apt.env["DEBIAN_FRONTEND"])
        assertEquals(listOf("apt-get", "install", "-y", "--no-install-recommends", "curl"), apt.install(listOf("curl")))
        assertEquals(listOf("apt-get", "remove", "-y", "curl"), apt.remove(listOf("curl")))
        // 格式串里的 ${...} 原样传给 dpkg-query（argv 不经 shell）
        assertEquals(listOf("dpkg-query", "-W", "-f=\${Package} \${Status}\n", "curl"), apt.checkInstalled(listOf("curl")))
    }

    @Test
    fun `解析 apt-cache 与 apk 的搜索输出`() {
        val apt = PkgOutput.parseSearch("ripgrep - Recursively searches directories\njq - lightweight JSON\n\n", Distro.UBUNTU)
        assertEquals(listOf("ripgrep", "jq"), apt.map { it.name })
        assertEquals("Recursively searches directories", apt[0].description)

        val apk = PkgOutput.parseSearch("curl-8.14.1-r4\npy3-pip-25.1.1-r0\n", Distro.ALPINE)
        assertEquals(listOf("curl" to "8.14.1-r4", "py3-pip" to "25.1.1-r0"), apk.map { it.name to it.version })
    }

    @Test
    fun `解析已安装列表与套件完整性检查`() {
        val installed = PkgOutput.parseInstalled("bash\t5.2.21-2ubuntu4\tGNU Bourne Again SHell\njq\t1.7.1-3ubuntu0.24.04.4\tJSON\n", Distro.UBUNTU)
        assertEquals("5.2.21-2ubuntu4", installed[0].version)
        assertEquals("JSON", installed[1].description)

        // dpkg-query 对未安装的包也输出一行（状态 not-installed），只有 ok installed 算已安装
        val check = "bash install ok installed\njq unknown ok not-installed\ncurl install ok installed\n"
        assertEquals(setOf("bash", "curl"), PkgOutput.parseInstalledCheck(check, Distro.UBUNTU))
        assertEquals(setOf("bash", "curl"), PkgOutput.parseInstalledCheck("bash\ncurl\n", Distro.ALPINE))
    }

    @Test
    fun `Ubuntu 源配置指向 ubuntu-ports 并用镜像的签名密钥`() {
        val text = UbuntuBase.sources(UbuntuMirror.ALIYUN)
        assertTrue(text.contains("URIs: http://mirrors.aliyun.com/ubuntu-ports/"))
        assertTrue(text.contains("Suites: noble noble-updates noble-security"))
        assertTrue(text.contains("Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg"))
        assertEquals(UbuntuMirror.TUNA, UbuntuMirror.forApkMirror(ApkMirror.TUNA))
        assertTrue(UbuntuBase.downloadUrls().all { it.endsWith(UbuntuBase.FILE) })
    }
}
