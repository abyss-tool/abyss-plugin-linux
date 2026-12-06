package com.abyss.plugin.linux.domain.proot

import android.os.ParcelFileDescriptor
import com.abyss.plugin.linux.session.ExitStatus
import com.abyss.plugin.linux.session.OutputLimiter
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** 一次受控执行的结果；运行时契约 ExecResult 由 app 层据此组装。 */
data class RunResult(
    val exitCode: Int,
    val signal: String?,
    val truncated: Boolean,
    val stdoutDigest: String,
    val stderrSummary: String,
    val durationMs: Long,
    val timedOut: Boolean,
    /** 派生阶段就失败时的原因（errno 文本），此时没有进程被拉起。 */
    val spawnError: String? = null,
) {
    val spawnFailed: Boolean get() = spawnError != null
}

/** 流式输出回调；实现方必须非阻塞（跨进程时走 oneway AIDL）。 */
interface OutputSink {
    fun onChunk(chunk: ByteArray, isError: Boolean)
}

/**
 * 一次 exec 的完整生命周期：派生 → 关闭 stdin → 双路读取（每路限流）→ 超时整组终止。
 * 读线程与等待线程都是守护线程，调用方所在的 Binder 线程只阻塞到超时上限。
 */
class ExecRunner(private val spawner: ProcessSpawner) {

    fun run(
        argv: List<String>,
        env: List<String>,
        cwd: String?,
        timeoutSec: Int,
        maxOutputBytes: Long,
        sink: OutputSink? = null,
    ): RunResult {
        val startedAt = System.currentTimeMillis()
        val process = try {
            spawner.spawnPipes(argv, env, cwd)
        } catch (e: Exception) {
            return RunResult(
                exitCode = -1,
                signal = null,
                truncated = false,
                stdoutDigest = "",
                stderrSummary = "",
                durationMs = 0,
                timedOut = false,
                spawnError = e.message ?: e.javaClass.simpleName,
            )
        }
        val stdout = OutputLimiter(maxOutputBytes)
        val stderr = OutputLimiter(maxOutputBytes)
        val status = AtomicInteger(Int.MIN_VALUE)
        val waiter = thread(name = "linux-exec-wait", isDaemon = true) {
            status.set(runCatching { spawner.waitFor(process.pid) }.getOrDefault(-1))
        }
        runCatching { ParcelFileDescriptor.AutoCloseOutputStream(process.stdin).close() }
        val stdoutReader = pump(process.stdout, stdout, isError = false, sink = sink)
        val stderrReader = pump(process.stderr, stderr, isError = true, sink = sink)

        waiter.join(timeoutSec * 1000L)
        val timedOut = waiter.isAlive
        if (timedOut) {
            runCatching { spawner.killGroup(process.pgid) }
            waiter.join(5_000)
        }
        stdoutReader.join(5_000)
        stderrReader.join(5_000)

        val raw = status.get()
        val decoded = when {
            timedOut -> ExitStatus.Result(-1, TIMEOUT_SIGNAL)
            raw == Int.MIN_VALUE -> ExitStatus.Result(-1, "UNKNOWN")
            else -> ExitStatus.decode(raw)
        }
        return RunResult(
            exitCode = decoded.exitCode,
            signal = decoded.signal,
            truncated = stdout.truncated || stderr.truncated,
            stdoutDigest = stdout.digestHex(),
            stderrSummary = stderr.summary(),
            durationMs = System.currentTimeMillis() - startedAt,
            timedOut = timedOut,
        )
    }

    private fun pump(
        source: ParcelFileDescriptor,
        limiter: OutputLimiter,
        isError: Boolean,
        sink: OutputSink?,
    ): Thread = thread(name = if (isError) "linux-exec-err" else "linux-exec-out", isDaemon = true) {
        ParcelFileDescriptor.AutoCloseInputStream(source).use { stream ->
            val buffer = ByteArray(CHUNK_BYTES)
            while (true) {
                val count = try {
                    stream.read(buffer)
                } catch (e: IOException) {
                    break
                }
                if (count < 0) break
                val piece = limiter.accept(buffer, count) ?: continue
                sink?.let { runCatching { it.onChunk(piece, isError) } }
            }
        }
    }

    companion object {
        const val CHUNK_BYTES = 16 * 1024
        const val TIMEOUT_SIGNAL = "TIMEOUT"
    }
}
