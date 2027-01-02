package com.abyss.plugin.linux.asset

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

class TarExtractorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `自动识别 gzip 与纯 tar 两种形态 线上发布包曾是纯 tar`() {
        val tar = TarBuilder().apply {
            entry("etc", type = '5')
            entry("etc/hostname", content = "abyss\n".toByteArray())
        }.finish()
        val gzRoot = tmp.newFolder("gz")
        val plainRoot = tmp.newFolder("plain")
        val gz = TarExtractor.extractAuto(gzip(tar), gzRoot)
        val plain = TarExtractor.extractAuto(ByteArrayInputStream(tar), plainRoot)
        assertEquals(gz.files, plain.files)
        assertEquals("abyss\n", File(plainRoot, "etc/hostname").readText())
        assertEquals("abyss\n", File(gzRoot, "etc/hostname").readText())
    }

    @Test
    fun `既不是 gzip 也不是 tar 的内容拒绝解包`() {
        assertThrows(java.io.IOException::class.java) {
            TarExtractor.extractAuto(ByteArrayInputStream("<html>Not Found</html>".toByteArray()), tmp.newFolder("x"))
        }
    }

    @Test
    fun `普通文件 目录 符号链接与可执行位`() {
        val tar = TarBuilder().apply {
            entry("etc", type = '5')
            entry("etc/hostname", content = "abyss\n".toByteArray())
            entry("usr/bin/tool", content = "#!/bin/sh\n".toByteArray(), mode = 0b111101101)
            entry("bin", type = '2', link = "usr/bin")
            entry("etc/absolute", type = '2', link = "/usr/bin/tool")
        }.finish()
        val root = tmp.newFolder("root")
        val stats = TarExtractor.extractGzip(gzip(tar), root)
        assertEquals(2, stats.files)
        assertEquals(1, stats.dirs)
        assertEquals(2, stats.symlinks)
        assertEquals(0, stats.skipped)
        assertEquals("abyss\n", File(root, "etc/hostname").readText())
        assertTrue(File(root, "usr/bin/tool").canExecute())
        assertFalse(File(root, "etc/hostname").canExecute())
        assertTrue(Files.isSymbolicLink(File(root, "bin").toPath()))
        assertEquals("usr/bin", Files.readSymbolicLink(File(root, "bin").toPath()).toString())
        assertEquals("../usr/bin/tool", Files.readSymbolicLink(File(root, "etc/absolute").toPath()).toString())
    }

    @Test
    fun `经自身符号链接目录落地的文件仍在根内`() {
        val tar = TarBuilder().apply {
            entry("usr/lib", type = '5')
            entry("lib", type = '2', link = "usr/lib")
            entry("lib/libdemo.so", content = "elf".toByteArray())
        }.finish()
        val root = tmp.newFolder("root")
        val stats = TarExtractor.extractGzip(gzip(tar), root)
        assertEquals(1, stats.files)
        assertEquals("elf", File(root, "usr/lib/libdemo.so").readText())
        assertTrue(File(root, "lib/libdemo.so").isFile)
    }

    @Test
    fun `硬链接按普通文件复制`() {
        val tar = TarBuilder().apply {
            entry("usr/bin/real", content = "same".toByteArray())
            entry("usr/bin/alias", type = '1', link = "usr/bin/real")
        }.finish()
        val root = tmp.newFolder("root")
        val stats = TarExtractor.extractGzip(gzip(tar), root)
        assertEquals(1, stats.hardlinks)
        assertEquals("same", File(root, "usr/bin/alias").readText())
        assertFalse(Files.isSymbolicLink(File(root, "usr/bin/alias").toPath()))
    }

    @Test
    fun `路径穿越被拒绝且不落盘`() {
        for (name in listOf("../evil", "etc/../../evil", "/etc/../../../evil")) {
            val tar = TarBuilder().apply { entry(name, content = "x".toByteArray()) }.finish()
            val root = tmp.newFolder("root-${name.length}")
            assertThrows(TarExtractor.UnsafeEntryException::class.java) {
                TarExtractor.extractGzip(gzip(tar), root)
            }
            assertFalse(File(tmp.root, "evil").exists())
        }
    }

    @Test
    fun `越出根目录的符号链接被拒绝`() {
        val tar = TarBuilder().apply { entry("etc/escape", type = '2', link = "../../etc") }.finish()
        val root = tmp.newFolder("root")
        assertThrows(TarExtractor.UnsafeEntryException::class.java) {
            TarExtractor.extractGzip(gzip(tar), root)
        }
        assertFalse(Files.isSymbolicLink(File(root, "etc/escape").toPath()))
    }

    @Test
    fun `稀疏文件被拒绝`() {
        val tar = TarBuilder().apply { entry("big", type = 'S') }.finish()
        val root = tmp.newFolder("root")
        assertThrows(TarExtractor.UnsafeEntryException::class.java) {
            TarExtractor.extractGzip(gzip(tar), root)
        }
    }

    @Test
    fun `设备节点被跳过而不是创建`() {
        val tar = TarBuilder().apply { entry("dev/null", type = '3') }.finish()
        val root = tmp.newFolder("root")
        val stats = TarExtractor.extractGzip(gzip(tar), root)
        assertEquals(1, stats.skipped)
        assertFalse(File(root, "dev/null").exists())
    }

    @Test
    fun `解包总量超过上限时失败`() {
        val tar = TarBuilder().apply {
            entry("a", content = ByteArray(2048))
            entry("b", content = ByteArray(2048))
        }.finish()
        // 恰好等于上限不算「超过」（与单条目判断 size > maxBytes 同一边界语义），必须整包落地
        TarExtractor.extractGzip(gzip(tar), tmp.newFolder("root-at-limit"), maxBytes = 4096)
        val root = tmp.newFolder("root")
        var thrown = false
        try {
            TarExtractor.extractGzip(gzip(tar), root, maxBytes = 4095)
        } catch (expected: TarExtractor.UnsafeEntryException) {
            thrown = true
        }
        assertTrue("超过 maxBytes 必须失败", thrown)
    }

    /** 被测入口接收 InputStream（生产调用方传入 Asset 流或摘要流），这里把压缩结果包回流。 */
    private fun gzip(tar: ByteArray): InputStream {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(tar) }
        return ByteArrayInputStream(bos.toByteArray())
    }

    /** 测试用最小 tar 写入器：ustar 头 + 数据 + 两个零块。 */
    private class TarBuilder {
        private val out = ByteArrayOutputStream()

        fun entry(
            name: String,
            type: Char = '0',
            content: ByteArray = ByteArray(0),
            link: String = "",
            mode: Int = 0b110100110,
        ): TarBuilder {
            val header = ByteArray(512)
            put(header, 0, 100, name)
            octal(header, 100, 8, mode.toLong())
            octal(header, 108, 8, 0)
            octal(header, 116, 8, 0)
            octal(header, 124, 12, content.size.toLong())
            octal(header, 136, 12, 0)
            for (i in 148..155) header[i] = ' '.code.toByte()
            header[156] = type.code.toByte()
            put(header, 157, 100, link)
            put(header, 257, 6, "ustar")
            header[263] = '0'.code.toByte()
            header[264] = '0'.code.toByte()
            var sum = 0
            for (b in header) sum += b.toInt() and 0xff
            octal(header, 148, 7, sum.toLong())
            header[155] = ' '.code.toByte()
            out.write(header)
            out.write(content)
            out.write(ByteArray((512 - content.size % 512) % 512))
            return this
        }

        fun finish(): ByteArray {
            out.write(ByteArray(1024))
            return out.toByteArray()
        }

        private fun put(b: ByteArray, offset: Int, length: Int, value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            System.arraycopy(bytes, 0, b, offset, minOf(length, bytes.size))
        }

        private fun octal(b: ByteArray, offset: Int, length: Int, value: Long) {
            put(b, offset, length - 1, value.toString(8).padStart(length - 1, '0'))
            b[offset + length - 1] = 0
        }
    }
}
