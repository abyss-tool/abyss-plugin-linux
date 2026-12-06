package com.abyss.plugin.linux.shizuku

import android.os.ParcelFileDescriptor
import com.abyss.plugin.linux.domain.proot.PipesProcess
import com.abyss.plugin.linux.domain.proot.ProcessSpawner
import com.abyss.plugin.linux.domain.proot.PtyProcess
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * ADB shell 上下文的派生宿主：经 [IShellService] 派生进程，三路 stdio 用
 * Binder 传递的管道接回本进程。该宿主拿不到应用的原生库，所以不支持 PTY。
 */
class ShellSpawner(private val service: IShellService) : ProcessSpawner {

    override val id: String = ID
    override val supportsPty: Boolean = false
    private val counter = AtomicInteger()

    override fun spawnPipes(argv: List<String>, env: List<String>, cwd: String?): PipesProcess {
        val pidFile = "${ShellUserService.SHELL_BASE}/run/pid-${counter.incrementAndGet()}"
        val stdin = ParcelFileDescriptor.createPipe()
        val stdout = ParcelFileDescriptor.createPipe()
        val stderr = ParcelFileDescriptor.createPipe()
        try {
            val pid = service.run(
                argv.toTypedArray(),
                env.toTypedArray(),
                cwd ?: "",
                pidFile,
                stdin[0],
                stdout[1],
                stderr[1],
            )
            if (pid <= 0) throw IOException("Shell 宿主派生进程失败（code=$pid）")
            return PipesProcess(
                pid = pid,
                stdin = stdin[1],
                stdout = stdout[0],
                stderr = stderr[0],
                handle = pidFile,
            )
        } finally {
            closeQuietly(stdin[0])
            closeQuietly(stdout[1])
            closeQuietly(stderr[1])
        }
    }

    override fun spawnPty(argv: List<String>, env: List<String>, cwd: String?, cols: Int, rows: Int): PtyProcess =
        throw UnsupportedOperationException("E_PTY_UNSUPPORTED")

    override fun resizePty(masterFd: Int, cols: Int, rows: Int) = Unit

    /** 用户服务只回传退出码；转成 waitpid 状态字交给统一的解码逻辑。 */
    override fun waitFor(pid: Int): Int {
        val code = service.waitFor(pid)
        return if (code < 0) -1 else (code and 0xff) shl 8
    }

    override fun killGroup(pgid: Int) {
        service.kill(pgid)
    }

    private fun closeQuietly(descriptor: ParcelFileDescriptor) {
        runCatching { descriptor.close() }
    }

    companion object {
        const val ID = "uid2000"
    }
}
