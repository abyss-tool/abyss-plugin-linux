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

    @Volatile
    var terminalText: String = ""
        private set

    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val buffer = AnsiTextBuffer()
    private var terminal: LinuxSessionImpl? = null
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
        kernel.setMirror(next)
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

    /** 打开一个带 PTY 的本地会话；当前宿主不支持终端时给出提示。 */
    fun startTerminal() = launch {
        closeTerminal()
        val session = kernel.openLocalSession()
        val master = session.openPtyFd(TERMINAL_COLS, TERMINAL_ROWS, null)
        terminal = session
        terminalMaster = master
        buffer.clear()
        terminalText = "正在连接 Alpine 容器……\n"
        terminalReady = true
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
    }

    fun sendCommand(text: String) {
        if (text.isBlank()) return
        write((text + "\n").toByteArray(Charsets.UTF_8))
    }

    fun sendInterrupt() = write(byteArrayOf(3))

    fun clearTerminal() {
        buffer.clear()
        terminalText = ""
        notifyChanged()
    }

    fun closeTerminal() {
        terminalReady = false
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
        const val READ_CHUNK_BYTES = 4096
    }
}
