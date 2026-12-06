package com.abyss.plugin.linux.domain.proot

import android.os.ParcelFileDescriptor

/** libabyss_linux_pty.so 的入口；JNI 签名见 domain-proot/src/main/cpp/spawn_helper.cpp。 */
object NativeSpawn {
    @JvmStatic
    external fun spawnPty(argv: Array<String>, envp: Array<String>, cwd: String?, cols: Int, rows: Int): IntArray

    @JvmStatic
    external fun spawnPipes(argv: Array<String>, envp: Array<String>, cwd: String?): IntArray

    @JvmStatic
    external fun resize(fd: Int, cols: Int, rows: Int)

    /** waitpid 的原始状态字，由 [com.abyss.plugin.linux.session.ExitStatus.decode] 解读。 */
    @JvmStatic
    external fun waitFor(pid: Int): Int

    @JvmStatic
    external fun kill(pid: Int, sig: Int)

    @JvmStatic
    external fun killGroup(pgid: Int, sig: Int)

    fun load() {
        System.loadLibrary("abyss_linux_pty")
    }
}

/** 应用沙箱内的派生宿主：原生助手 fork + setsid，支持 PTY。 */
class SandboxSpawner : ProcessSpawner {

    override val id: String = ID
    override val supportsPty: Boolean = true

    override fun spawnPipes(argv: List<String>, env: List<String>, cwd: String?): PipesProcess {
        NativeSpawn.load()
        val fds = NativeSpawn.spawnPipes(argv.toTypedArray(), env.toTypedArray(), cwd)
        return PipesProcess(
            pid = fds[3],
            stdin = ParcelFileDescriptor.adoptFd(fds[0]),
            stdout = ParcelFileDescriptor.adoptFd(fds[1]),
            stderr = ParcelFileDescriptor.adoptFd(fds[2]),
        )
    }

    override fun spawnPty(argv: List<String>, env: List<String>, cwd: String?, cols: Int, rows: Int): PtyProcess {
        NativeSpawn.load()
        val fds = NativeSpawn.spawnPty(argv.toTypedArray(), env.toTypedArray(), cwd, cols, rows)
        return PtyProcess(
            pid = fds[1],
            master = ParcelFileDescriptor.adoptFd(fds[0]),
            cols = cols,
            rows = rows,
        )
    }

    override fun resizePty(masterFd: Int, cols: Int, rows: Int) {
        NativeSpawn.resize(masterFd, cols, rows)
    }

    override fun waitFor(pid: Int): Int = NativeSpawn.waitFor(pid)

    override fun killGroup(pgid: Int) {
        NativeSpawn.killGroup(pgid, SIGKILL)
    }

    companion object {
        const val ID = "app_sandbox"
        private const val SIGKILL = 9

        /** 原生库能否加载；不能加载时该宿主整体不可用（而不是等到派生时才崩）。 */
        fun available(): Boolean = runCatching { NativeSpawn.load() }.isSuccess
    }
}
