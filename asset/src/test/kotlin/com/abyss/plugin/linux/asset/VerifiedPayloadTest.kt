package com.abyss.plugin.linux.asset

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.zip.GZIPOutputStream

/**
 * 先校验后解包（[VerifiedPayload]）的回归测试。
 *
 * 关键夹具 [AndroidLikeInputStream]：模拟 Android `AssetInputStream` 的行为 —— close 之后再
 * read 抛 IOException。旧实现「解包 → 对同一条已关闭的流读尽补算摘要」在这个夹具上必败，
 * 这正是真机首装必败而 JVM 单测全绿的差异所在（ByteArrayInputStream 的 close 是空操作）。
 */
class VerifiedPayloadTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class AndroidLikeInputStream(private val data: ByteArray) : InputStream() {
        private var pos = 0
        var closed = false
            private set

        override fun read(): Int {
            ensureOpen()
            return if (pos >= data.size) -1 else data[pos++].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            ensureOpen()
            if (pos >= data.size) return -1
            val count = minOf(len, data.size - pos)
            System.arraycopy(data, pos, b, off, count)
            pos += count
            return count
        }

        override fun close() {
            closed = true
        }

        private fun ensureOpen() {
            if (closed) throw IOException("AssetInputStream has been closed")
        }
    }

    /** 构造一个最小 tar.gz（一个目录 + 一个可执行文件）。 */
    private fun sampleTarGz(): ByteArray {
        val tar = TarBuilder().apply {
            entry("bin", type = '5')
            entry("bin/tool", content = "#!/bin/sh\n".toByteArray(), mode = 0b111101101)
        }.finish()
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(tar) }
        return bos.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        return digest.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `stage 命中摘要时落盘且不关闭调用方的流`() {
        val payload = sampleTarGz()
        val source = AndroidLikeInputStream(payload)
        val target = File(tmp.newFolder(), "rootfs.tar.gz")

        val ok = VerifiedPayload.stage(source, target, sha256(payload))

        assertTrue(ok)
        assertTrue(target.isFile)
        assertArrayEquals(payload, target.readBytes())
        assertFalse("流的关闭责任在调用方", source.closed)
    }

    @Test
    fun `stage 摘要不符时删除暂存并拒绝`() {
        val payload = sampleTarGz()
        val target = File(tmp.newFolder(), "rootfs.tar.gz")

        val ok = VerifiedPayload.stage(AndroidLikeInputStream(payload), target, "0".repeat(64))

        assertFalse(ok)
        assertFalse(target.exists())
    }

    @Test
    fun `stage 之后的解包不再触碰已关闭的资产流`() {
        val payload = sampleTarGz()
        val source = AndroidLikeInputStream(payload)
        val target = File(tmp.newFolder(), "rootfs.tar.gz")
        val root = tmp.newFolder("root")

        // 新顺序：先校验落盘 → 从暂存文件解包。资产流在解包期间根本不参与。
        assertTrue(VerifiedPayload.stage(source, target, sha256(payload)))
        source.close() // 调用方按 use{} 语义关闭资产流
        TarExtractor.extractGzip(target.inputStream(), root)

        assertTrue(File(root, "bin/tool").canExecute())
        assertTrue("暂存文件解包后仍由调用方决定去留", target.isFile)
    }

    @Test
    fun `Android 语义流关闭后再读必抛（缺陷成因钉死）`() {
        val source = AndroidLikeInputStream(sampleTarGz())

        // 旧实现在这里已经把资产流关掉（解包器级联 close），随后「读尽补算摘要」的 read 必抛
        source.close()
        assertThrows(IOException::class.java) { source.read() }
    }

    @Test
    fun `extractGzip 不再级联关闭调用方的流`() {
        val payload = sampleTarGz()
        val source = AndroidLikeInputStream(payload)
        val root = tmp.newFolder("root")

        TarExtractor.extractGzip(source, root)

        assertFalse("调用方的流必须保持打开", source.closed)
    }

    @Test
    fun `copyAndHash 对分段流也能算出完整摘要`() {
        val payload = sampleTarGz()
        // 分三段供给，模拟 AssetInputStream 的短读
        val split = SequenceInputStream(
            java.util.Collections.enumeration(
                payload.toList().chunked(1_000).map { ByteArrayInputStream(it.toByteArray()) },
            ),
        )
        val target = File(tmp.newFolder(), "blob")

        val actual = VerifiedPayload.copyAndHash(split, target)

        assertEquals(sha256(payload), actual)
        assertArrayEquals(payload, target.readBytes())
    }

    @Test
    fun `sha256Hex 与 copyAndHash 口径一致`() {
        val payload = sampleTarGz()
        val target = File(tmp.newFolder(), "blob")
        VerifiedPayload.stage(ByteArrayInputStream(payload), target, sha256(payload))

        assertEquals(VerifiedPayload.copyAndHash(ByteArrayInputStream(payload), File(tmp.newFolder(), "b2")), VerifiedPayload.sha256Hex(target))
    }


    @Test
    fun `同一内容的两种打包形态各按各的摘要通过 其它内容拒绝`() {
        val target = tmp.newFolder("stage").resolve("payload.bin")
        val payload = "rootfs-bytes".toByteArray()
        val acceptable = setOf(sha256Of(payload), "0".repeat(64))
        val hit = VerifiedPayload.stageAny(ByteArrayInputStream(payload), target, acceptable)
        assertEquals(sha256Of(payload), hit)
        val other = VerifiedPayload.stageAny(ByteArrayInputStream("something-else".toByteArray()), target, acceptable)
        assertNull(other)
        assertFalse(target.exists())
    }

    private fun sha256Of(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

}

/** 测试用 tar 构造器（与 TarExtractorTest 同款，独立复制以免测试类相互依赖）。 */
private class TarBuilder {
    private val out = ByteArrayOutputStream()

    fun entry(name: String, content: ByteArray = ByteArray(0), type: Char = '0', mode: Int = 0x1A4, link: String = ""): TarBuilder {
        val header = ByteArray(512)
        fun put(offset: Int, length: Int, value: String) {
            val bytes = value.toByteArray(Charsets.US_ASCII)
            System.arraycopy(bytes, 0, header, offset, minOf(length, bytes.size))
        }
        put(0, 100, name)
        put(100, 8, "%07o".format(mode))
        put(108, 8, "0000000")
        put(116, 8, "0000000")
        put(124, 12, "%011o".format(content.size))
        put(136, 12, "00000000000")
        header[156] = type.code.toByte()
        put(257, 6, "ustar")
        header[257 + 6] = 0
        put(257 + 7, 2, "00")
        if (link.isNotEmpty()) put(157, 100, link)
        var sum = 0
        for (index in header.indices) sum += if (index in 148..155) ' '.code else header[index].toInt() and 0xff
        put(148, 8, "%06o".format(sum))
        header[154] = 0
        header[155] = ' '.code.toByte()
        out.write(header)
        out.write(content)
        val pad = (512 - content.size % 512) % 512
        out.write(ByteArray(pad))
        return this
    }

    fun finish(): ByteArray {
        out.write(ByteArray(1024))
        return out.toByteArray()
    }
}
