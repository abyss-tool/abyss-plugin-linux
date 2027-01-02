package com.abyss.plugin.linux.asset

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Comparator
import java.util.zip.GZIPInputStream

/**
 * 根文件系统安全解包器（LIN-003，纯 JVM，只依赖 java.io / java.nio.file）。
 *
 * 只落地四类条目：普通文件、目录、指向根内的符号链接、硬链接（按普通文件复制）。
 * 设备节点 / FIFO / 套接字一律跳过（容器内的 /dev 由 PRoot 绑定宿主提供），GNU 稀疏
 * 文件就地拒绝。任何试图写出目标目录的路径都抛 [UnsafeEntryException]，调用方丢弃
 * 整个临时目录，不会留下半套根文件系统。
 */
object TarExtractor {

    class UnsafeEntryException(message: String) : IOException(message)

    data class Stats(
        val files: Int,
        val dirs: Int,
        val symlinks: Int,
        val hardlinks: Int,
        val skipped: Int,
        val bytes: Long,
    )

    const val DEFAULT_MAX_ENTRIES = 100_000
    const val DEFAULT_MAX_BYTES = 1024L * 1024 * 1024

    private const val BLOCK = 512
    private const val TYPE_REGULAR_ALT = '\u0000'
    private const val TYPE_HARDLINK = '1'
    private const val TYPE_SYMLINK = '2'
    private const val TYPE_DIR = '5'
    private const val TYPE_CONTIGUOUS = '7'
    private const val TYPE_LONG_NAME = 'L'
    private const val TYPE_LONG_LINK = 'K'
    private const val TYPE_SPARSE = 'S'
    private const val TYPE_PAX = 'x'
    private const val TYPE_GLOBAL = 'g'

    private const val MODE_READ = 0x100
    private const val MODE_WRITE = 0x80
    private const val MODE_EXEC = 0x40

    /**
     * 把 gzip 压缩的 tar 流解到 [targetDir]。整包哈希由调用方另行计算
     * （见 [VerifiedPayload.stage]：先校验后解包），本函数只负责"解出来的东西不许跑出 [targetDir]"。
     *
     * 流的归属：[input] 属于调用方 —— 这里只关闭 gzip 解压器自身，**不**级联关闭 [input]
     * （Android 的 AssetInputStream 关闭后再读会抛异常，调用方可能还要在同一条流上收尾）。
     */
    /**
     * 按文件头自动识别归档形态并解包：gzip 压缩流（`1f 8b`）走 gzip，否则按 POSIX tar
     * （第 257 字节起是 `ustar`）直接读；两者都不是 → IOException。
     *
     * 线上发布包里的根文件系统曾是**未压缩的 tar**（由 APK 自身压缩），而这里原先一律先按
     * gzip 解压，真机首装必然报「Not in GZIP format」—— 形态由构建 / 发布管线决定，解包端
     * 必须两种都认，完整性另由整包摘要把关。
     */
    fun extractAuto(
        input: InputStream,
        targetDir: File,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        maxBytes: Long = DEFAULT_MAX_BYTES,
    ): Stats {
        if (!targetDir.isDirectory && !targetDir.mkdirs()) {
            throw IOException("无法创建解包目录：$targetDir")
        }
        val pushback = java.io.PushbackInputStream(input, TAR_MAGIC_OFFSET + TAR_MAGIC.size)
        val head = ByteArray(TAR_MAGIC_OFFSET + TAR_MAGIC.size)
        var filled = 0
        while (filled < head.size) {
            val count = pushback.read(head, filled, head.size - filled)
            if (count < 0) break
            filled += count
        }
        pushback.unread(head, 0, filled)
        val isGzip = filled >= 2 && head[0] == GZIP_MAGIC[0] && head[1] == GZIP_MAGIC[1]
        val isTar = filled >= head.size && head.copyOfRange(TAR_MAGIC_OFFSET, head.size).contentEquals(TAR_MAGIC)
        return when {
            isGzip -> extractGzip(pushback, targetDir, maxEntries, maxBytes)
            isTar -> read(pushback, targetDir.canonicalFile, maxEntries, maxBytes)
            else -> throw IOException("无法识别的归档格式（既不是 gzip 也不是 tar）")
        }
    }

    fun extractGzip(
        input: InputStream,
        targetDir: File,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        maxBytes: Long = DEFAULT_MAX_BYTES,
    ): Stats {
        if (!targetDir.isDirectory && !targetDir.mkdirs()) {
            throw IOException("无法创建解包目录：$targetDir")
        }
        val root = targetDir.canonicalFile
        val gzip = GZIPInputStream(NonClosingInputStream(input), 64 * 1024)
        try {
            return read(gzip, root, maxEntries, maxBytes)
        } finally {
            runCatching { gzip.close() }
        }
    }

    /** 只透传读取、忽略 close 的包装：让 gzip 解压器能释放自身而不关掉调用方的流。 */
    private class NonClosingInputStream(input: InputStream) : java.io.FilterInputStream(input) {
        override fun close() = Unit
    }

    private fun read(input: InputStream, root: File, maxEntries: Int, maxBytes: Long): Stats {
        val header = ByteArray(BLOCK)
        var files = 0
        var dirs = 0
        var symlinks = 0
        var hardlinks = 0
        var skipped = 0
        var bytes = 0L
        var entries = 0
        var longName: String? = null
        var longLink: String? = null
        var paxPath: String? = null
        var paxLink: String? = null
        while (readBlock(input, header)) {
            if (isZeroBlock(header)) break
            val size = parseNumber(header, 124, 12)
            val type = header[156].toInt().and(0xff).toChar()
            if (size < 0 || size > maxBytes) throw UnsafeEntryException("条目大小非法：$size")
            when (type) {
                TYPE_LONG_NAME -> longName = readPayload(input, size)
                TYPE_LONG_LINK -> longLink = readPayload(input, size)
                TYPE_PAX -> {
                    val parsed = readPax(readBytes(input, size))
                    paxPath = parsed.first
                    paxLink = parsed.second
                }
                TYPE_GLOBAL -> skip(input, padded(size))
                else -> {
                    entries++
                    if (entries > maxEntries) throw UnsafeEntryException("条目数超过上限 $maxEntries")
                    val name = longName ?: paxPath ?: headerName(header)
                    val link = longLink ?: paxLink ?: field(header, 157, 100)
                    longName = null
                    longLink = null
                    paxPath = null
                    paxLink = null
                    var consumed = 0L
                    when (type) {
                        TYPE_DIR -> {
                            val dir = resolve(root, null, name)
                            if (!dir.isDirectory && !dir.mkdirs()) {
                                throw UnsafeEntryException("无法创建目录：$name")
                            }
                            dirs++
                        }
                        TYPE_REGULAR_ALT, '0', TYPE_CONTIGUOUS -> {
                            bytes += size
                            if (bytes > maxBytes) throw UnsafeEntryException("解包总字节数超过上限 $maxBytes")
                            writeFile(input, root, resolve(root, null, name), size, parseNumber(header, 100, 8).toInt())
                            consumed = size
                            files++
                        }
                        TYPE_SYMLINK -> {
                            createSymlink(root, resolve(root, null, name), link)
                            symlinks++
                        }
                        TYPE_HARDLINK -> {
                            copyHardlink(root, resolve(root, null, link), resolve(root, null, name), parseNumber(header, 100, 8).toInt())
                            hardlinks++
                        }
                        TYPE_SPARSE -> throw UnsafeEntryException("稀疏文件条目不受支持：$name")
                        else -> skipped++
                    }
                    skip(input, padded(size) - consumed)
                }
            }
        }
        return Stats(files, dirs, symlinks, hardlinks, skipped, bytes)
    }

    private fun writeFile(input: InputStream, root: File, target: File, size: Long, mode: Int) {
        val parent = target.parentFile
        if (parent == null || (!parent.isDirectory && !parent.mkdirs())) {
            throw UnsafeEntryException("无法创建父目录：$target")
        }
        val tmp = File(parent, ".abyss-${target.name}.part")
        try {
            tmp.outputStream().buffered(64 * 1024).use { out -> copyExactly(input, out, size) }
            deleteRecursively(target)
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            applyMode(target, mode)
            if (!target.canonicalFile.toPath().startsWith(root.toPath())) {
                throw UnsafeEntryException("文件落到了根目录之外：$target")
            }
        } finally {
            Files.deleteIfExists(tmp.toPath())
        }
    }

    private fun createSymlink(root: File, link: File, rawTarget: String) {
        if (rawTarget.isEmpty()) throw UnsafeEntryException("符号链接目标为空：$link")
        val parent = link.parentFile ?: root
        if (!parent.isDirectory && !parent.mkdirs()) throw UnsafeEntryException("无法创建父目录：$link")
        val rootTarget = resolve(root, parent, rawTarget)
        deleteRecursively(link)
        Files.createSymbolicLink(link.toPath(), parent.toPath().relativize(rootTarget.toPath()))
    }

    private fun copyHardlink(root: File, source: File, target: File, mode: Int) {
        if (!source.isFile) throw UnsafeEntryException("硬链接源不存在：$source")
        val parent = target.parentFile
        if (parent == null || (!parent.isDirectory && !parent.mkdirs())) {
            throw UnsafeEntryException("无法创建父目录：$target")
        }
        deleteRecursively(target)
        Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        applyMode(target, mode)
        if (!target.canonicalFile.toPath().startsWith(root.toPath())) {
            throw UnsafeEntryException("文件落到了根目录之外：$target")
        }
    }

    /** 相对路径以 [parent] 为基准；绝对路径按 chroot 语义落到根内。 */
    private fun resolve(root: File, parent: File?, raw: String): File {
        val base = if (parent == null || raw.startsWith("/")) emptyList() else segmentsOf(root, parent)
        return File(root, normalizeSegments(base, raw).joinToString("/"))
    }

    private fun segmentsOf(root: File, dir: File): List<String> {
        val relative = root.toPath().relativize(dir.toPath())
        return (0 until relative.nameCount).map { relative.getName(it).toString() }
    }

    /** 词法归一：处理 `.` 与 `..`，越出根目录即拒绝。 */
    private fun normalizeSegments(base: List<String>, raw: String): List<String> {
        if (raw.indexOf('\u0000') >= 0 || raw.indexOf('\\') >= 0) {
            throw UnsafeEntryException("路径含非法字符：$raw")
        }
        val out = ArrayList<String>(base)
        for (part in raw.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> {
                    if (out.isEmpty()) throw UnsafeEntryException("路径越出根目录：$raw")
                    out.removeAt(out.size - 1)
                }
                else -> out.add(part)
            }
        }
        return out
    }

    /** 不跟随符号链接的递归删除（只用于本次解包的临时目录内）。 */
    private fun deleteRecursively(file: File) {
        if (!Files.exists(file.toPath())) return
        Files.walk(file.toPath()).use { stream ->
            stream.sorted(Comparator.reverseOrder<Path>()).forEach { Files.deleteIfExists(it) }
        }
    }

    private fun applyMode(file: File, mode: Int) {
        val bits = mode and 0x1ff
        file.setReadable(bits and MODE_READ != 0, false)
        file.setWritable(bits and MODE_WRITE != 0, false)
        file.setExecutable(bits and MODE_EXEC != 0, false)
    }

    private fun copyExactly(input: InputStream, out: OutputStream, size: Long) {
        var remaining = size
        val buffer = ByteArray(64 * 1024)
        while (remaining > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (n < 0) throw UnsafeEntryException("归档数据截断")
            out.write(buffer, 0, n)
            remaining -= n
        }
    }

    private fun skip(input: InputStream, count: Long) {
        var remaining = count
        while (remaining > 0) {
            val n = input.skip(remaining)
            if (n > 0) {
                remaining -= n
            } else if (input.read() < 0) {
                throw UnsafeEntryException("归档数据截断")
            } else {
                remaining -= 1
            }
        }
    }

    private fun readPayload(input: InputStream, size: Long): String =
        String(readBytes(input, size), Charsets.UTF_8).trimEnd('\u0000')

    private fun readBytes(input: InputStream, size: Long): ByteArray {
        val data = ByteArray(size.toInt())
        var offset = 0
        while (offset < data.size) {
            val n = input.read(data, offset, data.size - offset)
            if (n < 0) throw UnsafeEntryException("归档数据截断")
            offset += n
        }
        return data
    }

    private fun readBlock(input: InputStream, block: ByteArray): Boolean {
        var offset = 0
        while (offset < block.size) {
            val n = input.read(block, offset, block.size - offset)
            if (n < 0) {
                if (offset == 0) return false
                throw UnsafeEntryException("归档头部截断")
            }
            offset += n
        }
        return true
    }

    private fun isZeroBlock(block: ByteArray): Boolean = block.all { it.toInt() == 0 }

    private fun padded(size: Long): Long = (size + BLOCK - 1) / BLOCK * BLOCK

    /** 八进制字段；GNU base-256（首字节最高位置位）用于超大数值。 */
    private fun parseNumber(header: ByteArray, offset: Int, length: Int): Long {
        if (header[offset].toInt() and 0x80 != 0) {
            var value = 0L
            for (i in 1 until length) value = (value shl 8) or (header[offset + i].toLong() and 0xff)
            return value
        }
        var end = offset
        while (end < offset + length) {
            val c = header[end].toInt() and 0xff
            if (c == 0 || c == 32 || c == 10) break
            end++
        }
        if (end == offset) return 0L
        return String(header, offset, end - offset, Charsets.US_ASCII).trim().toLong(8)
    }

    private fun field(header: ByteArray, offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && header[end].toInt() != 0) end++
        return String(header, offset, end - offset, Charsets.UTF_8)
    }

    private fun headerName(header: ByteArray): String {
        val name = field(header, 0, 100)
        val prefix = if (field(header, 257, 6).startsWith("ustar")) field(header, 345, 155) else ""
        return if (prefix.isEmpty()) name else "$prefix/$name"
    }

    /** pax 扩展头只取 path / linkpath 两个键；长度按字节计，不能按字符计。 */
    private fun readPax(payload: ByteArray): Pair<String?, String?> {
        var path: String? = null
        var link: String? = null
        var pos = 0
        while (pos < payload.size) {
            var space = pos
            while (space < payload.size && payload[space] != ' '.code.toByte()) space++
            if (space >= payload.size) break
            val length = String(payload, pos, space - pos, Charsets.US_ASCII).trim().toIntOrNull() ?: break
            if (length <= 0 || pos + length > payload.size) break
            val record = String(payload, space + 1, pos + length - space - 1, Charsets.UTF_8).trimEnd('\n')
            val eq = record.indexOf('=')
            if (eq > 0) {
                when (record.substring(0, eq)) {
                    "path" -> path = record.substring(eq + 1)
                    "linkpath" -> link = record.substring(eq + 1)
                }
            }
            pos += length
        }
        return path to link
    }

    private val GZIP_MAGIC = byteArrayOf(0x1f.toByte(), 0x8b.toByte())
    private const val TAR_MAGIC_OFFSET = 257
    private val TAR_MAGIC = "ustar".toByteArray(Charsets.US_ASCII)
}
