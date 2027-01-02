package com.abyss.plugin.linux.asset

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException

/**
 * 随包载荷的「先校验、后解包」助手（LIN-003 整包哈希纪律，纯 JVM）。
 *
 * 为什么要把复制与摘要放在一起：根文件系统资产必须整包命中钉死的 SHA-256 才允许解包。
 * 此前 `PayloadInstaller` 是「边解包边算摘要」，解包结束后再对同一条流读尽补算 —— 但
 * [TarExtractor] 在 finally 里已经关闭了级联流，Android 的 `AssetInputStream` 关闭后再
 * read 会直接抛 IOException，整包校验被吞成「根文件系统解包失败」（JVM 单测用的
 * `ByteArrayInputStream` 关闭是空操作，所以测试全绿而真机首装必败）。
 *
 * 现在的顺序：资产流 → 暂存文件（同步算摘要）→ 摘要命中 → 从暂存文件解包。
 * 未命中时暂存文件立即删除，解包根本不会开始。
 */
object VerifiedPayload {

    /** 摘要不符（fail-closed：调用方不得继续解包）。 */
    class DigestMismatch(val actual: String, val expected: String) :
        IOException("摘要不符：实际 $actual，期望 $expected")

    /**
     * 把 [input] 完整复制到 [target] 并返回小写十六进制 SHA-256。
     * [input] 的关闭责任留在调用方（本函数只读不关）；[target] 已存在则先删除。
     */
    fun copyAndHash(input: InputStream, target: File): String {
        val digest = newDigest()
        target.parentFile?.mkdirs()
        target.delete()
        // 不对 DigestInputStream 调 use{}：它 close 时会级联关闭调用方的流。
        val metered = DigestInputStream(input, digest)
        target.outputStream().buffered(64 * 1024).use { output -> metered.copyTo(output, 64 * 1024) }
        return hex(digest.digest())
    }

    /** 文件整体 SHA-256（小写十六进制）。 */
    fun sha256Hex(file: File): String {
        val digest = newDigest()
        file.inputStream().buffered(64 * 1024).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return hex(digest.digest())
    }

    /**
     * 校验 [source] 并落到 [target]：摘要等于 [expectedSha256]（大小写不敏感）才返回 true，
     * 否则删除 [target] 并返回 false。任何 I/O 异常原样抛出（调用方按安装失败处理）。
     */
    fun stage(source: InputStream, target: File, expectedSha256: String): Boolean {
        val actual = copyAndHash(source, target)
        if (actual.equals(expectedSha256.normalizeDigest(), ignoreCase = true)) return true
        target.delete()
        return false
    }

    /**
     * 与 [stage] 相同，但接受多个等价形态的摘要（例如同一根文件系统的 gzip 与纯 tar 两种
     * 打包）；命中任一即视为完整。返回命中的那个摘要（小写），都不命中则删除 [target] 返回 null。
     */
    fun stageAny(source: InputStream, target: File, acceptableSha256: Set<String>): String? {
        val actual = copyAndHash(source, target)
        val hit = acceptableSha256.firstOrNull { actual.equals(it.normalizeDigest(), ignoreCase = true) }
        if (hit != null) return actual
        target.delete()
        return null
    }

    private fun newDigest(): MessageDigest =
        try {
            MessageDigest.getInstance("SHA-256")
        } catch (e: NoSuchAlgorithmException) {
            throw IllegalStateException("平台缺少 SHA-256 实现", e)
        }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun String.normalizeDigest(): String = lowercase().replace(":", "")
}
