package com.abyss.plugin.linux.domain.proot

import android.os.ParcelFileDescriptor

/** 管道派生的子进程：三路 fd 已交给 ParcelFileDescriptor 托管，关闭即释放。 */
class PipesProcess(
    val pid: Int,
    val stdin: ParcelFileDescriptor,
    val stdout: ParcelFileDescriptor,
    val stderr: ParcelFileDescriptor,
    /** 宿主侧回收句柄（uid2000 宿主记录 pid 文件路径）。 */
    val handle: String = "",
) {
    /** 子进程经 setsid 自成进程组，回收时整组终止。 */
    val pgid: Int get() = pid
}

/** PTY 派生的子进程：master 端由调用方读写，从端已作为子进程的控制终端。 */
class PtyProcess(
    val pid: Int,
    val master: ParcelFileDescriptor,
    val cols: Int,
    val rows: Int,
) {
    val pgid: Int get() = pid
}

/**
 * 进程派生抽象（执行宿主无关）。两类宿主都保证子进程自成进程组：
 * 应用沙箱经原生助手 [SandboxSpawner]，ADB shell 上下文经 Shizuku 用户服务。
 */
interface ProcessSpawner {
    /** 宿主标识：app_sandbox / uid2000。 */
    val id: String

    /** uid2000 宿主拿不到应用的原生库，没有 PTY 助手可用。 */
    val supportsPty: Boolean

    fun spawnPipes(argv: List<String>, env: List<String>, cwd: String?): PipesProcess

    fun spawnPty(argv: List<String>, env: List<String>, cwd: String?, cols: Int, rows: Int): PtyProcess

    fun resizePty(masterFd: Int, cols: Int, rows: Int)

    /** 返回 waitpid 原始状态字；进程已不在时返回 -1。 */
    fun waitFor(pid: Int): Int

    fun killGroup(pgid: Int)
}
