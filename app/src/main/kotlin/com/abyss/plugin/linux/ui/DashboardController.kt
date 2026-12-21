package com.abyss.plugin.linux.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import com.abyss.plugin.linux.asset.ApkMirror
import com.abyss.plugin.linux.probe.EngineProbe
import com.abyss.plugin.linux.runtime.LinuxSessionImpl
import com.abyss.plugin.linux.runtime.RuntimeKernel
import com.abyss.plugin.linux.runtime.api.AbyssErrorCodes
import com.abyss.plugin.linux.runtime.api.Diagnostic
import com.abyss.plugin.linux.runtime.api.RuntimeDomain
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
    private val context: Context,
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
    private var local: LinuxSessionImpl? = null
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
     * 面板自用的本地会话（以插件自己为 driver）：终端 / 软件包 / 文件三个面板**共用同一个
     * 会话工作区**，这样在「文件」面板导入的文件会立刻出现在终端的 /workspace 里。
     * 会话关闭后（如重置环境）下次调用重新打开。
     */
    private fun localSession(): LinuxSessionImpl {
        local?.let { if (!it.isClosed) return it }
        val opened = kernel.openLocalSession()
        local = opened
        return opened
    }

    /** 重置运行环境（关闭会话 + 删除已解包载荷），随后重新安装并自检。 */
    fun resetEnvironment() = launch {
        closeTerminal()
        closeLocalSession()
        kernel.resetEnvironment()
        decision = null
        message = "已清除运行环境，正在重新安装内置组件"
        // 与 prepare() 同一套收尾，但不能调用 prepare() —— 它经 launch 进入，而本次任务正占用着
        // 唯一的后台线程（busy=true），再次 launch 会被直接忽略。
        kernel.prepare()?.let { return@launch fail(it.message) }
        decision = kernel.decideHost(force = true)
        message = decision?.humanMessage.orEmpty()
        info = kernel.snapshot()
    }

    /** 本地会话里一条 argv 命令的执行结果（软件包 / 文件面板用）。 */
    internal class LocalExec(val exitCode: Int, val output: String, val truncated: Boolean)

    private fun execLocal(argv: List<String>, timeoutSec: Int, cwd: String = ""): LocalExec {
        val session = localSession()
        val text = StringBuilder()
        val cmd = ExecCommandData(
            argv = argv,
            cwd = cwd,
            env = emptyMap(),
            timeoutSec = timeoutSec,
            stage = "",
            workdirRelative = "",
        )
        val sink = object : IOutputSink.Stub() {
            override fun onChunk(chunk: ByteArray?, isError: Boolean) {
                if (chunk != null && !isError) text.append(String(chunk, Charsets.UTF_8))
            }

            override fun onResult(result: com.abyss.plugin.linux.runtime.ExecResultData?) {
                // 终局以 exec 的返回值为准；此处不重复消费。
            }
        }
        val outcome = session.exec(cmd, null, sink)
        return LocalExec(outcome.exitCode, text.toString(), outcome.truncated)
    }

    /**
     * 打开本地终端：宿主支持 PTY 时走交互式主端；不支持（如 Shizuku 壳身份）时
     * 降级为「一次性 exec」管道模式 —— 每条命令一次 exec、输出照常入缓冲，
     * 而不是把终端整个关掉（降级前：面板终端在壳宿主下直接打不开）。
     */
    fun startTerminal() = launch {
        closeTerminal()
        buffer.clear()
        val session = localSession()
        try {
            val handle = session.openPtyFd(TERMINAL_COLS, TERMINAL_ROWS, null)
            val master = handle.masterPfd
                ?: throw IllegalStateException(
                    Diagnostic.of("E_RUNTIME_UNAVAILABLE", RuntimeDomain.PROOT_USERLAND, "运行时未返回终端描述符").machineHint,
                )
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
        val session = local ?: return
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
        // 只断开终端，不关闭共享的本地会话（软件包 / 文件面板仍在使用同一工作区）。
    }

    /** 面板退出时关闭共享的本地会话（按「保留会话工作区」设置决定是否清理工作区）。 */
    fun closeLocalSession() {
        local?.shutdown("面板关闭")
        local = null
    }

    fun close() {
        closeTerminal()
        closeLocalSession()
        executor.shutdownNow()
    }

    // ── 软件包面板（WORKSPACE_PANEL · apk 可视化包管理）────────────────────
    /** apk search 的结果行（`包名-版本 描述`），由 [searchPackages] 写入。 */
    @Volatile
    var packageResults: List<String> = emptyList()
        private set

    /** apk info 列出的已安装包名。 */
    @Volatile
    var installedPackages: List<String> = emptyList()
        private set

    @Volatile
    var packageBusy: Boolean = false
        private set

    /** 最近一次包操作的输出尾部（安装 / 卸载进度与人话结论）。 */
    @Volatile
    var packageLog: String = ""
        private set

    fun searchPackages(term: String) = launchPackage {
        if (term.isBlank()) return@launchPackage
        val result = execLocal(listOf("apk", "search", "--no-progress", term), timeoutSec = PKG_TIMEOUT_SEC)
        packageResults = result.output.lineSequence().filter { it.isNotBlank() }.take(MAX_PACKAGE_ROWS).toList()
        if (result.exitCode != 0) packageLog = "搜索失败（退出码 ${result.exitCode}）"
    }

    fun refreshInstalledPackages() = launchPackage {
        val result = execLocal(listOf("apk", "info"), timeoutSec = PKG_TIMEOUT_SEC)
        installedPackages = result.output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.sorted().toList()
    }

    fun installPackage(name: String) = launchPackage {
        val result = execLocal(listOf("apk", "add", "--no-progress", name), timeoutSec = PKG_INSTALL_TIMEOUT_SEC)
        packageLog = result.output.takeLast(MAX_LOG_CHARS).ifBlank { "apk add $name → 退出码 ${result.exitCode}" }
        val installed = execLocal(listOf("apk", "info"), timeoutSec = PKG_TIMEOUT_SEC)
        installedPackages = installed.output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.sorted().toList()
    }

    fun uninstallPackage(name: String) = launchPackage {
        val result = execLocal(listOf("apk", "del", "--no-progress", name), timeoutSec = PKG_INSTALL_TIMEOUT_SEC)
        packageLog = result.output.takeLast(MAX_LOG_CHARS).ifBlank { "apk del $name → 退出码 ${result.exitCode}" }
        val installed = execLocal(listOf("apk", "info"), timeoutSec = PKG_TIMEOUT_SEC)
        installedPackages = installed.output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.sorted().toList()
    }

    private fun launchPackage(block: () -> Unit) {
        if (packageBusy) return
        packageBusy = true
        notifyChanged()
        executor.execute {
            try {
                block()
            } catch (e: RuntimeException) {
                packageLog = "操作失败：${humanize(e)}"
            } finally {
                packageBusy = false
                notifyChanged()
            }
        }
    }

    // ── 文件面板（FILE_SYSTEM · 工作区文件浏览与导入导出）─────────────────
    /** 工作区内相对路径（空 = 工作区根）。 */
    @Volatile
    var fileCwd: String = ""
        private set

    /** 当前目录条目：isDirectory → 条目名（相对 [fileCwd]）。 */
    @Volatile
    var fileEntries: List<Pair<Boolean, String>> = emptyList()
        private set

    @Volatile
    var fileBusy: Boolean = false
        private set

    @Volatile
    var fileLog: String = ""
        private set

    fun openDirectory(relative: String) = launchFile { listDirectory(relative) }

    /** 列举目录（在后台线程上直接调用；不可与 launchFile 嵌套 —— 忙碌标志会让嵌套调用被忽略）。 */
    private fun listDirectory(relative: String) {
        val target = normalizeRelative(relative)
        val result = execLocal(listOf("/bin/ls", "-1Ap", "--color=never", "."), timeoutSec = FILE_TIMEOUT_SEC, cwd = target)
        if (result.exitCode != 0) {
            fileLog = "无法读取目录 /${target}"
            return
        }
        fileCwd = target
        fileEntries = result.output.lineSequence().filter { it.isNotBlank() }
            .map { line -> Pair(line.endsWith("/"), line.removeSuffix("/")) }
            .sortedWith(compareBy({ !it.first }, { it.second.lowercase() }))
            .toList()
    }

    /** 导入：把系统文档选择器选中的文件写入当前目录（经会话 writeFile + canonical 断言）。 */
    fun importFile(uri: android.net.Uri, displayName: String) = launchFile {
        val session = localSession()
        val resolver = context.contentResolver
        val target = joinRelative(fileCwd, sanitizeSegment(displayName.ifBlank { "import-${System.currentTimeMillis()}" }))
        val pfd = resolver.openFileDescriptor(uri, "r")
        if (pfd == null) {
            fileLog = "无法读取所选文件"
            return@launchFile
        }
        pfd.use { session.writeFile(target, it, null) }
        fileLog = "已导入 /$target"
        listDirectory(fileCwd)
    }

    /** 导出：把工作区内文件写到系统文档选择器选定的位置（经会话 readFile）。 */
    fun exportFile(relative: String, uri: android.net.Uri) = launchFile {
        val session = localSession()
        val resolver = context.contentResolver
        val source = session.readFile(relative, null)
        val sink = resolver.openFileDescriptor(uri, "w")
        if (sink == null) {
            fileLog = "无法写入所选位置"
            return@launchFile
        }
        sink.use { output ->
            ParcelFileDescriptor.AutoCloseInputStream(source).use { input ->
                ParcelFileDescriptor.AutoCloseOutputStream(output).use { stream -> input.copyTo(stream, 64 * 1024) }
            }
        }
        fileLog = "已导出 /$relative"
    }

    fun createDirectory(name: String) = launchFile {
        val segment = sanitizeSegment(name)
        val dir = joinRelative(fileCwd, segment)
        val result = execLocal(listOf("/bin/mkdir", "-p", segment), timeoutSec = FILE_TIMEOUT_SEC, cwd = fileCwd)
        fileLog = if (result.exitCode == 0) "已创建目录 /$dir" else "创建目录失败（退出码 ${result.exitCode}）"
        listDirectory(fileCwd)
    }

    private fun launchFile(block: () -> Unit) {
        if (fileBusy) return
        fileBusy = true
        notifyChanged()
        executor.execute {
            try {
                block()
            } catch (e: RuntimeException) {
                fileLog = "操作失败：${humanize(e)}"
            } finally {
                fileBusy = false
                notifyChanged()
            }
        }
    }

    private fun normalizeRelative(raw: String): String =
        raw.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")

    private fun joinRelative(base: String, child: String): String =
        if (base.isBlank()) child else "$base/$child"

    private fun sanitizeSegment(name: String): String =
        name.substringAfterLast('/').replace(Regex("[\\r\\n\\t]"), "").trim().take(120).ifBlank { "file" }

    /** 把带错误码前缀的异常文案翻成人话（错误码只进日志，UI 直出人话）。 */
    private fun humanize(e: RuntimeException): String {
        val message = e.message ?: return e.javaClass.simpleName
        val code = Regex("^\\[([A-Z_]+)]\\s*").find(message)?.groupValues?.get(1)
        return if (code != null) AbyssErrorCodes.hintFor(code) else message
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
        const val PKG_TIMEOUT_SEC = 60
        const val PKG_INSTALL_TIMEOUT_SEC = 600
        const val FILE_TIMEOUT_SEC = 60
        const val MAX_PACKAGE_ROWS = 60
        const val MAX_LOG_CHARS = 2000
    }
}
