package com.abyss.plugin.linux.ui

import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import com.abyss.plugin.linux.asset.ApkMirror
import com.abyss.plugin.linux.probe.EngineProbe
import com.abyss.plugin.linux.runtime.LinuxSessionImpl
import com.abyss.plugin.linux.runtime.RuntimeKernel
import com.abyss.plugin.linux.runtime.api.RuntimeInfo
import com.abyss.plugin.linux.runtime.ExecCommandData
import com.abyss.plugin.linux.runtime.IOutputSink
import com.abyss.plugin.linux.session.AnsiTextBuffer
import com.abyss.plugin.linux.shizuku.ShizukuBridge
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * 面板控制器：把 [RuntimeKernel] 的同步调用挪到后台线程，结果写回字段后经主线程
 * 通知 Compose 重组。所有耗时操作串行，终端读线程单独一条。
 */
internal class DashboardController(
    private val kernel: RuntimeKernel,
    private val onUpdate: () -> Unit,
) {

    @Volatile
    var info: RuntimeInfo = kernel.snapshot()
        private set

    @Volatile
    var message: String = ""
        private set

    @Volatile
    var busy: Boolean = false
        private set

    @Volatile
    var mirror: ApkMirror = kernel.mirror
        private set

    @Volatile
    var preferShell: Boolean = kernel.preferShell
        private set

    @Volatile
    var keepWorkspace: Boolean = kernel.keepWorkspace
        private set

    @Volatile
    var decision: EngineProbe.Decision? = null
        private set

    @Volatile
    var terminalReady: Boolean = false
        private set

    /** 降级模式：当前宿主不支持 PTY，每条命令走一次 exec（无逐键交互）。 */
    @Volatile
    var terminalPiped: Boolean = false
        private set

    @Volatile
    var terminalText: String = ""
        private set

    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val buffer = AnsiTextBuffer()
    private var terminal: LinuxSessionImpl? = null
    @Volatile private var terminalPtyId: String? = null
    private var terminalMaster: ParcelFileDescriptor? = null

    fun clearMessage() {
        message = ""
    }

    fun refresh() {
        info = kernel.snapshot()
        notifyChanged()
    }

    /** 安装内置组件并做一次宿主自检。 */
    fun prepare() = launch {
        kernel.prepare()?.let { return@launch fail(it.message) }
        decision = kernel.decideHost(force = true)
        message = decision?.humanMessage.orEmpty()
        info = kernel.snapshot()
    }

    fun reprobe() = launch {
        decision = kernel.decideHost(force = true)
        message = decision?.humanMessage.orEmpty()
    }

    fun setMirror(next: ApkMirror) {
        mirror = next
        kernel.mirror = next
        message = "apk 镜像已切换为${next.label}，下次安装软件包时生效"
        notifyChanged()
    }

    fun setPreferShell(value: Boolean) {
        preferShell = value
        kernel.preferShell = value
        reprobe()
    }

    fun setKeepWorkspace(value: Boolean) {
        keepWorkspace = value
        kernel.keepWorkspace = value
        notifyChanged()
    }

    /** Shizuku 授权请求；回调回到主线程后重新自检。 */
    fun requestShizuku() {
        ShizukuBridge.requestPermission { granted ->
            message = if (granted) "已获得 Shizuku 授权，正在重新自检" else "未获得 Shizuku 授权"
            reprobe()
        }
    }

    /**
     * 打开本地终端：宿主支持 PTY 时走交互式主端；不支持（如 Shizuku 壳身份）时
     * 降级为「一次性 exec」管道模式 —— 每条命令一次 exec、输出照常入缓冲，
     * 而不是把终端整个关掉（降级前：面板终端在壳宿主下直接打不开）。
     */
    fun startTerminal() = launch {
        closeTerminal()
        val session = kernel.openLocalSession()
        terminal = session
        buffer.clear()
        try {
            val handle = session.openPtyFd(TERMINAL_COLS, TERMINAL_ROWS, null)
            val master = handle.masterPfd
                ?: throw IllegalStateException("[E_PTY_FAILED] 运行时未返回终端描述符")
            terminalPtyId = handle.ptyId
            terminalMaster = master
            terminalPiped = false
            terminalReady = true
            terminalText = "正在连接 Alpine 容器……\n"
            notifyChanged()
            thread(name = "abyss-terminal-reader", isDaemon = true) {
                val input = ParcelFileDescriptor.AutoCloseInputStream(master)
                val chunk = ByteArray(READ_CHUNK_BYTES)
                try {
                    while (true) {
                        val count = input.read(chunk)
                        if (count < 0) break
                        pushText(String(chunk, 0, count, Charsets.UTF_8))
                    }
                } catch (e: IOException) {
                    // 会话关闭后管道断开属于正常收尾。
                }
            }
        } catch (e: RuntimeException) {
            val piped = e.message?.contains("E_PTY_UNSUPPORTED") == true
            if (!piped) throw e
            terminalPiped = true
            terminalReady = true
            terminalText =
                "当前执行宿主不支持交互终端 —— 已降级为单命令模式（逐条执行，无逐键交互与 Ctrl-C）。\n"
            notifyChanged()
        }
    }

    fun sendCommand(text: String) {
        if (text.isBlank()) return
        if (terminalPiped) {
            execPiped(text)
            return
        }
        write((text + "\n").toByteArray(Charsets.UTF_8))
    }

    /** 降级模式：一条命令一次 exec，输出与退出码照常入缓冲（同进程 sink 直接回调）。 */
    private fun execPiped(command: String) {
        val session = terminal ?: return
        pushText("\$ $command\n")
        executor.execute {
            try {
                val cmd = ExecCommandData(
                    argv = listOf("/bin/sh", "-c", command),
                    cwd = "",
                    env = emptyMap(),
                    timeoutSec = PIPED_TIMEOUT_SEC,
                    stage = "",
                    workdirRelative = "",
                )
                val sink = object : IOutputSink.Stub() {
                    override fun onChunk(chunk: ByteArray?, isError: Boolean) {
                        if (chunk != null && !isError) pushText(String(chunk, Charsets.UTF_8))
                    }

                    override fun onResult(result: com.abyss.plugin.linux.runtime.ExecResultData?) {
                        // 终局以 exec 的返回值为准；此处不重复消费。
                    }
                }
                val outcome = session.exec(cmd, null, sink)
                pushText("[退出码 ${outcome.exitCode}]\n")
            } catch (e: RuntimeException) {
                pushText("命令执行失败：${e.message}\n")
            }
        }
    }

    fun sendInterrupt() {
        if (terminalPiped) return
        write(byteArrayOf(3))
    }

    fun clearTerminal() {
        buffer.clear()
        terminalText = ""
        notifyChanged()
    }

    fun closeTerminal() {
        terminalReady = false
        terminalPiped = false
        terminalPtyId = null
        terminalMaster = null
        terminal?.shutdown("面板终端关闭")
        terminal = null
    }

    fun close() {
        closeTerminal()
        executor.shutdownNow()
    }

    private fun write(bytes: ByteArray) {
        val master = terminalMaster ?: return
        try {
            Os.write(master.fileDescriptor, bytes, 0, bytes.size)
        } catch (e: ErrnoException) {
            fail("终端写入失败：${e.message}")
        }
    }

    private fun pushText(text: String) {
        buffer.append(text)
        terminalText = buffer.text()
        notifyChanged()
    }

    private fun launch(block: () -> Unit) {
        if (busy) return
        busy = true
        notifyChanged()
        executor.execute {
            try {
                block()
            } catch (e: RuntimeException) {
                fail(e.message ?: e.javaClass.simpleName)
            } finally {
                busy = false
                notifyChanged()
            }
        }
    }

    private fun fail(text: String) {
        message = text
        info = kernel.snapshot()
    }

    private fun notifyChanged() {
        main.post(onUpdate)
    }

    companion object {
        const val TERMINAL_COLS = 96
        const val TERMINAL_ROWS = 32
        /** 降级（exec 单命令）模式的单条命令超时。 */
        const val PIPED_TIMEOUT_SEC = 120
        const val READ_CHUNK_BYTES = 4096
    }
}
