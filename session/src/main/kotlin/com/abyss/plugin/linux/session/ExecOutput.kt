package com.abyss.plugin.linux.session

import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * 输出限流器（SHL-001/003 —— 单流 1MB 上限，truncated 如实标注）。
 *
 * 职责：
 *  - [accept] 返回「应转发给消费方」的片段；超出 [capBytes] 的部分只计数、
 *    不转发，并把 [truncated] 置真（不静默丢弃，结果里如实回传）；
 *  - 对已接受的全部字节计算 SHA-256（[digestHex]，审计与产物预览用）；
 *  - 保留末尾若干字节用于人话摘要（[summary]，stderr 浓缩，全量不跨进程回传）。
 */
class OutputLimiter(
    private val capBytes: Long,
    private val tailBytes: Int = DEFAULT_TAIL_BYTES,
) {
    init {
        require(capBytes > 0) { "capBytes 必须为正 → $capBytes" }
    }

    private val digest = MessageDigest.getInstance("SHA-256")
    private val tail = ByteArrayOutputStream()
    private var truncatedFlag = false
    private var skippedBytes = 0L

    /** 已接受（将转发）的字节数。 */
    var accepted: Long = 0
        private set

    /** 是否有输出因超限而未转发。 */
    val truncated: Boolean get() = truncatedFlag

    /** 未转发的字节数（诊断用）。 */
    val skipped: Long get() = skippedBytes

    /**
     * 喂入一段输出；返回应转发的片段（本段全部超限时返回 null）。
     * 跨过上限的那一段只转发到上限为止。
     */
    fun accept(buffer: ByteArray, count: Int): ByteArray? {
        require(count in 0..buffer.size) { "count 越界 → $count / ${buffer.size}" }
        if (count == 0) return null
        val remaining = capBytes - accepted
        if (remaining <= 0) {
            truncatedFlag = true
            skippedBytes += count
            return null
        }
        val taken = minOf(count.toLong(), remaining).toInt()
        val piece = buffer.copyOf(taken)
        digest.update(piece)
        appendTail(piece)
        accepted += taken
        if (taken < count) {
            truncatedFlag = true
            skippedBytes += count - taken
        }
        return piece
    }

    /** 已接受字节的 SHA-256（小写 hex）；无输出时为空串的摘要。 */
    fun digestHex(): String = digest.digest().joinToString("") { "%02x".format(it) }

    /** 人话摘要：末尾内容，按行截取，最长 [maxChars] 个字符。 */
    fun summary(maxChars: Int = DEFAULT_SUMMARY_CHARS): String {
        val text = tail.toString("UTF-8")
        if (text.isBlank()) return ""
        val cleaned = text.trim()
        if (cleaned.length <= maxChars) return cleaned
        return "…" + cleaned.takeLast(maxChars)
    }

    private fun appendTail(piece: ByteArray) {
        if (tail.size() > tailBytes) {
            // 只保留末尾窗口：丢弃前半，避免长输出在内存里无限增长
            val keep = tail.toByteArray().copyOfRange(tail.size() - tailBytes, tail.size())
            tail.reset()
            tail.write(keep)
        }
        tail.write(piece)
    }

    companion object {
        const val DEFAULT_TAIL_BYTES: Int = 4 * 1024
        const val DEFAULT_SUMMARY_CHARS: Int = 400
    }
}

/**
 * waitpid 状态字解码（纯 JVM —— 原生助手返回的是原始 status，不在此处解码）。
 *
 *   WIFEXITED(status)  = (status & 0x7f) == 0        WEXITSTATUS = (status >> 8) & 0xff
 *   WIFSIGNALED(status)= status & 0x7f 非 0 且非 0x7f  WTERMSIG   = status & 0x7f
 */
object ExitStatus {

    data class Result(val exitCode: Int, val signal: String?) {
        companion object {
            val SUCCESS = Result(0, null)
        }
    }

    private val SIGNAL_NAMES: Map<Int, String> = mapOf(
        1 to "HUP", 2 to "INT", 3 to "QUIT", 4 to "ILL", 5 to "TRAP", 6 to "ABRT",
        7 to "BUS", 8 to "FPE", 9 to "KILL", 10 to "USR1", 11 to "SEGV", 12 to "USR2",
        13 to "PIPE", 14 to "ALRM", 15 to "TERM", 16 to "STKFLT", 17 to "CHLD",
        18 to "CONT", 19 to "STOP", 20 to "TSTP", 21 to "TTIN", 22 to "TTOU",
    )

    /** 信号编号 → 名称（未知信号返回 "SIG<n>"）。 */
    fun signalName(signal: Int): String = SIGNAL_NAMES[signal] ?: "SIG$signal"

    /**
     * 解码 waitpid 原始状态；[raw] < 0 表示进程已不存在 / 等待失败（如实映射为 -1）。
     * 被信号终止时 exitCode = 128 + 信号编号（与 shell 约定一致），并携带 signal 名。
     */
    fun decode(raw: Int): Result {
        if (raw < 0) return Result(-1, null)
        val low = raw and 0x7f
        if (low == 0) return Result((raw shr 8) and 0xff, null)
        if (low == 0x7f) return Result(-1, "STOPPED") // stopped（未终止）：调用方按未退出处理
        return Result(128 + low, signalName(low))
    }

    /** 由退出码构造（无信号信息；Shizuku 用户服务只回传 exit code）。 */
    fun ofExitCode(code: Int): Result = Result(code, null)
}
