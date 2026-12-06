package com.abyss.plugin.linux.asset

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorPolicyTest {

    @Test
    fun `仓库文件包含 main 与 community 且逐行换行`() {
        val text = ApkMirror.repositoriesFile(ApkMirror.TUNA, "v3.22")
        assertEquals(
            "https://mirrors.tuna.tsinghua.edu.cn/alpine/v3.22/main\n" +
                "https://mirrors.tuna.tsinghua.edu.cn/alpine/v3.22/community\n",
            text,
        )
    }

    @Test
    fun `未知镜像回退官方源`() {
        assertEquals(ApkMirror.OFFICIAL, ApkMirror.fromId("nope"))
        assertEquals(ApkMirror.OFFICIAL, ApkMirror.fromId(null))
        assertEquals(ApkMirror.USTC, ApkMirror.fromId("ustc"))
    }

    @Test
    fun `镜像基地址全部为 https 且不带末尾斜杠`() {
        ApkMirror.entries.forEach {
            assertTrue(it.id, it.baseUrl.startsWith("https://"))
            assertTrue(it.id, !it.baseUrl.endsWith("/"))
        }
    }

    @Test
    fun `根文件系统条目按前缀定位不依赖打包后的扩展名`() {
        assertEquals(
            "alpine-minirootfs-3.22.8-aarch64.tar.gz",
            BundledAssets.resolveRootfsFileName(listOf("alpine-minirootfs-3.22.8-aarch64.tar.gz")),
        )
        assertEquals(
            "alpine-minirootfs-3.22.8-aarch64.tar",
            BundledAssets.resolveRootfsFileName(listOf("alpine-minirootfs-3.22.8-aarch64.tar")),
        )
        assertNull(BundledAssets.resolveRootfsFileName(listOf("README.md")))
        assertNull(BundledAssets.resolveRootfsFileName(emptyList()))
    }
}
