package com.abyss.plugin.linux.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import com.abyss.plugin.linux.asset.ApkMirror
import com.abyss.plugin.linux.asset.Distro
import com.abyss.plugin.linux.asset.PkgCommands
import com.abyss.plugin.linux.asset.PkgOutput
import com.abyss.plugin.linux.probe.EngineProbe
import com.abyss.plugin.linux.runtime.LinuxSessionImpl
import com.abyss.plugin.linux.runtime.PhantomProcessGuard
import com.abyss.plugin.linux.runtime.RuntimeKernel
import com.abyss.plugin.linux.runtime.api.AbyssErrorCodes
import com.abyss.plugin.linux.runtime.api.Diagnostic
import com.abyss.plugin.linux.runtime.api.RuntimeDomain
import com.abyss.plugin.linux.runtime.api.RuntimeInfo
import com.abyss.plugin.linux.runtime.ExecCommandData
import com.abyss.plugin.linux.runtime.IOutputSink
import com.abyss.plugin.linux.session.TerminalEmulator
import com.abyss.plugin.linux.session.TerminalInput
import com.abyss.plugin.linux.session.TerminalSplash
import com.abyss.plugin.linux.shizuku.ShizukuBridge
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * 面板控制器：把 [RuntimeKernel] 的同步调用挪到后台线程，结果写回字段后经主线程
 * 通知 Compose 重组。耗时操作串行（单线程执行器），终端读线程单独一条。
 *
 * 终端数据流：读线程把 PTY 字节流按 UTF-8 解码后喂给 [terminal]（网格缓冲），
 * 界面线程在同一把锁内取快照绘制。终端网格的变更用 [terminalRevision]（Compose 快照
 * 状态）标记 —— 绘制层只在它变化时重绘，其它面板的操作（列目录、装包、拖字号）不再
 * 连带把终端整屏重画一遍。
 *
 * 会话生命周期：面板三个页签共用一条**稳定**的本地会话（固定 id，工作区目录不随
 * 界面关闭 / 旋转而删除）。[close] 只断开终端 PTY，会话与工作区留给下次打开复用；
 * 只有「重置运行环境」才会真正关闭会话。
 */
internal class DashboardController(
    private val kernel: RuntimeKernel,
    private val context: Context,
) : TerminalViewHost {

    /**
     * 刷新计数（Compose 快照状态）。本类的字段都是普通字段，Compose 看不见它们的变化；
     * 界面各层读一下这个计数，[notifyChanged] 之后对应的作用域才会重组。
     * （只把一个没用到的 Int 参数传给页签是不够的：没用到的参数不参与 Compose 的跳过判断。）
     */
    val revision = mutableIntStateOf(0)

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
    var splashEnabled: Boolean = kernel.splashEnabled
        private set

    @Volatile
    var decision: EngineProbe.Decision? = null
        private set

    /** 存储占用（近似值，字节）：根文件系统（不含工作区）/ 会话工作区。 */
    class StorageUsage(val rootfsBytes: Long, val workspaceBytes: Long)

    @Volatile
    var storage: StorageUsage = StorageUsage(0, 0)
        private set

    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val utf8 = Utf8Chunker()
    private var local: LinuxSessionImpl? = null
    private var terminalPtyId: String? = null
    private var terminalMaster: ParcelFileDescriptor? = null
    private var terminalGeneration = 0
    private val splashLock = Any()
    private var splashHolding = false
    private val held = StringBuilder()
    private var splashPlayed = false
    private var splashCols = 0
    private var splashRows = 0
    private val notifyScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    private val notifyRunnable = Runnable {
        notifyScheduled.set(false)
        revision.intValue++
    }

    // ── 终端 ───────────────────────────────────────────────────────────

    /** 终端网格（写入：读线程；读取：界面线程 —— 两边都以 [terminal] 为锁）。 */
    val terminal = TerminalEmulator(TERMINAL_COLS, TERMINAL_ROWS, maxScrollback = MAX_SCROLLBACK_LINES)

    init {
        // 程序对终端的查询（光标位置 / 设备属性 / 窗口尺寸）由模拟器给出应答，这里写回 PTY
        terminal.onResponse = { text -> write(text.toByteArray(Charsets.UTF_8)) }
    }

    /**
     * 网格内容代数：每批新输出 / 清屏 / 缩放 +1。递增按帧合并 —— 输出再快，主线程每个
     * 消息循环最多处理一次，终端视图随之最多重绘一次（此前每读到一块字节就重绘一遍）。
     */
    val terminalRevision = mutableLongStateOf(0L)
    private val terminalListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    private val framePosted = java.util.concurrent.atomic.AtomicBoolean(false)
    private var lastTitle = ""
    private val frameRunnable = Runnable {
        framePosted.set(false)
        terminalRevision.longValue += 1L
        terminalListeners.forEach { it() }
        // 程序改了窗口标题（如 shell 显示当前目录）：标题栏要跟着变，需要一次界面刷新
        val title = terminal.title
        if (title != lastTitle) {
            lastTitle = title
            notifyChanged()
        }
    }

    @Volatile
    var terminalReady: Boolean = false
        private set

    /** 降级模式：当前宿主不支持 PTY，每条命令走一次 exec（无逐键交互）。 */
    @Volatile
    var terminalPiped: Boolean = false
        private set

    /** 终端打开失败且不会自动重试的原因（人话；空 = 无）。重置环境 / 重新检测后清空。 */
    @Volatile
    var terminalError: String? = null
        private set

    /** 启动动画正在播放：终端输出先暂存，动画落幕后按原顺序放出。 */
    @Volatile
    override var splashPlaying: Boolean = false
        private set

    @Volatile
    var fontSizeSp: Float = kernel.fontSizeSp
        private set

    fun clearMessage() {
        message = ""
    }

    // ── TerminalViewHost（原生终端视图的宿主）────────────────────────

    override val emulator: TerminalEmulator get() = terminal

    override fun addTerminalListener(listener: () -> Unit) {
        terminalListeners += listener
    }

    override fun removeTerminalListener(listener: () -> Unit) {
        terminalListeners -= listener
    }

    override fun onFontScale(factor: Float) {
        setFontSize(fontSizeSp * factor)
    }

    override fun onLineCopied(text: String) {
        val manager = context.getSystemService(ClipboardManager::class.java) ?: return
        manager.setPrimaryClip(ClipData.newPlainText("terminal", text))
        postMessage("已复制本行")
    }

    /** 界面层主动发一条一次性提示（经面板 snackbar 显示）。 */
    fun postMessage(text: String) {
        message = text
        notifyChanged()
    }

    fun refresh() {
        info = kernel.snapshot()
        notifyChanged()
    }

    /** 安装内置组件并做一次宿主自检。 */
    fun prepare() = launch {
        installing = true
        installFailure = null
        val failure = try {
            kernel.prepare()
        } finally {
            installing = false
        }
        failure?.let {
            installFailure = it.code to it.message
            return@launch fail(it.message)
        }
        decision = kernel.decideHost(force = true)
        terminalError = null
        message = ""
        info = kernel.snapshot()
        refreshStorage()
    }

    fun reprobe() = launch {
        decision = kernel.decideHost(force = true)
        terminalError = null
        message = ""
        info = kernel.snapshot()
    }

    /** 当前 Linux 发行版（Alpine / Ubuntu）。 */
    val distro: Distro get() = kernel.distro

    /** 当前发行版的软件包管理命令。 */
    private val commands: PkgCommands.Set get() = PkgCommands.of(distro)

    /** 安装进度（阶段文案 + 百分比）；null = 没有安装在进行。 */
    val installProgress: Pair<String, Int>? get() = kernel.installProgress

    /** 是否正在安装 / 重装系统（区别于刷新、重新检测等其它忙碌状态）。 */
    @Volatile
    var installing: Boolean = false
        private set

    /** 最近一次安装失败的原因（用于给出准确的下一步）；null = 无。 */
    @Volatile
    var installFailure: Pair<String, String>? = null
        private set

    /**
     * 切换 Linux 发行版：清除现有运行环境并按新发行版重新安装（工作区文件保留在会话目录里，
     * 随新系统一起继续可用；容器内已安装的软件会被清空）。
     */
    fun switchDistro(target: Distro) = launch {
        if (target == Distro.UBUNTU && decision?.level == EngineProbe.Level.SHELL) {
            return@launch fail("当前设备只能通过 Shizuku 运行 Linux 引擎，这种执行方式暂不支持 Ubuntu；已保留现有的 ${distro.label}")
        }
        closeTerminal()
        closeLocalSession()
        kernel.setDistro(target)
        // 只换系统、不动工作区：用户导入与编辑的文件随新系统继续可用
        kernel.resetEnvironment(keepWorkspace = true)
        resetListsForDistro()
        decision = null
        terminalError = null
        installing = true
        installFailure = null
        message = "正在安装 ${target.label}"
        val switchFailure = try {
            kernel.prepare()
        } finally {
            installing = false
        }
        switchFailure?.let {
            installFailure = it.code to it.message
            return@launch fail(it.message)
        }
        decision = kernel.decideHost(force = true)
        message = ""
        info = kernel.snapshot()
        refreshStorage()
        startTerminal()
    }

    /** 顶栏「刷新」：重读状态与存储占用；自检结论缺失时顺带重做一次自检。 */
    fun refreshAll() = launch {
        if (decision == null) decision = kernel.decideHost(force = true)
        info = kernel.snapshot()
        refreshStorage()
    }

    fun setMirror(next: ApkMirror) {
        mirror = next
        kernel.mirror = next
        message = "软件源已切换为${next.label}，下次安装软件包时生效"
        notifyChanged()
    }

    /**
     * 「优先使用 Shizuku」：执行宿主在会话建立时就钉死，切换偏好后必须关掉当前会话，
     * 下次用到时才会在新宿主上重开（否则开关拨了、终端仍跑在旧宿主上）。
     */
    fun setPreferShell(value: Boolean) = launch {
        preferShell = value
        kernel.preferShell = value
        closeTerminal()
        closeLocalSession()
        decision = kernel.decideHost(force = true)
        terminalError = null
        message = decision?.humanMessage.orEmpty()
        info = kernel.snapshot()
    }

    fun setKeepWorkspace(value: Boolean) {
        keepWorkspace = value
        kernel.keepWorkspace = value
        notifyChanged()
    }

    fun setFontSize(value: Float) {
        val next = value.coerceIn(MIN_FONT_SP, MAX_FONT_SP)
        if (next == fontSizeSp) return
        fontSizeSp = next
        kernel.fontSizeSp = next
        notifyChanged()
    }

    /** 设置页开关：是否在打开面板时播放启动动画。 */
    fun setSplashEnabled(value: Boolean) {
        splashEnabled = value
        kernel.splashEnabled = value
        postMessage(if (value) "下次打开面板时播放启动动画" else "已关闭启动动画")
    }

    // ── 系统子进程限制（幻影进程管理）与息屏续跑 ─────────────────────────

    @Volatile
    var keepAwake: Boolean = kernel.keepAwake
        private set

    /** 音量减键在终端里当 Ctrl 用（默认开）。 */
    @Volatile
    var volumeDownAsCtrl: Boolean = kernel.volumeDownAsCtrl
        private set

    fun setVolumeDownAsCtrl(value: Boolean) {
        kernel.volumeDownAsCtrl = value
        volumeDownAsCtrl = kernel.volumeDownAsCtrl
        postMessage(if (value) "音量减键 = Ctrl（终端内）" else "音量减键恢复为调节音量")
    }

    /** 息屏时保持 CPU 运行：开关即持有 / 释放部分唤醒锁（只保持 CPU，不点亮屏幕）。 */
    fun setKeepAwake(value: Boolean) {
        kernel.keepAwake = value
        keepAwake = kernel.keepAwake
        postMessage(if (value) "息屏时继续运行（更耗电）" else "息屏后系统可休眠")
    }

    /** 设备的 Android 版本号（Build.VERSION.SDK_INT），决定子进程限制的处理方式。 */
    val sdkInt: Int get() = Build.VERSION.SDK_INT

    /** 这台设备是否存在子进程限制（Android 12 起）。 */
    val phantomApplicable: Boolean get() = PhantomProcessGuard.applicable(Build.VERSION.SDK_INT)

    /** 子进程限制的当前状态；null = 还没检测。 */
    @Volatile
    var phantomState: PhantomProcessGuard.State? = null
        private set

    /** 正在检测 / 正在关闭子进程限制。 */
    @Volatile
    var phantomBusy: Boolean = false
        private set

    /** Shizuku 是否已授权（一键关闭需要它提供的 shell 身份）。 */
    @Volatile
    var shizukuGranted: Boolean = ShizukuBridge.granted()
        private set

    /** 子进程限制已关闭、还在等重启生效（此时界面不能显示成「已关闭」）。 */
    @Volatile
    var phantomRebootPending: Boolean = kernel.phantomRebootPending
        private set

    /** 没有 Shizuku 时的手动关闭步骤（随 Android 版本变化）。 */
    fun phantomManualSteps(): List<String> = PhantomProcessGuard.manualSteps(sdkInt)

    /** 检测子进程限制是否在生效（经 Shizuku 读系统开关；没授权时状态为未知）。 */
    fun refreshPhantomState() {
        if (!phantomApplicable || phantomBusy) return
        launchQuiet {
            shizukuGranted = ShizukuBridge.granted()
            // 重启过之后「等待重启」自然结束
            phantomRebootPending = kernel.phantomRebootPending
            val raw = kernel.runShellCommand(PhantomProcessGuard.checkArgv())
            phantomState = raw?.let { PhantomProcessGuard.stateOf(it) } ?: PhantomProcessGuard.State.UNKNOWN
        }
    }

    /** 一键关闭子进程限制（需 Shizuku 授权）；失败时给出原因，面板同时提供手动步骤。 */
    fun applyPhantomRemedy() {
        if (phantomBusy) return
        launchQuiet {
            shizukuGranted = ShizukuBridge.granted()
            val failed = PhantomProcessGuard.remedyCommands(Build.VERSION.SDK_INT).firstOrNull { command ->
                kernel.runShellCommand(command) == null
            }
            if (failed == null) {
                phantomState = PhantomProcessGuard.State.DISABLED
                kernel.phantomRebootPending = true
                phantomRebootPending = true
                postMessage("已关闭系统的子进程限制，重启手机后生效")
            } else {
                phantomState = PhantomProcessGuard.State.UNKNOWN
                postMessage("执行失败：请确认 Shizuku 正在运行并已授权，或点开这一行按手动步骤操作")
            }
        }
    }

    /** 授予 Shizuku 后重新检测（回调里先刷新授权状态，再读系统开关）。 */
    fun requestShizukuForPhantom() {
        ShizukuBridge.requestPermission { granted ->
            shizukuGranted = granted
            refreshPhantomState()
        }
    }

    /** 后台执行一段短任务并置 [phantomBusy]（不占用面板的主忙碌标志）。 */
    private fun launchQuiet(block: () -> Unit) {
        if (phantomBusy) return
        phantomBusy = true
        notifyChanged()
        executor.execute {
            try {
                runCatching { block() }
            } finally {
                phantomBusy = false
                notifyChanged()
            }
        }
    }

    /** 重播启动动画：在当前终端上原地播放，播放期间的输出照常暂存、落幕后放出。 */
    fun replaySplash() {
        if (splashPlaying || !terminalReady) return
        if (!TerminalSplash.fits(terminal.cols, terminal.rows)) {
            postMessage("终端窗口太小，放不下启动动画")
            return
        }
        beginSplash(terminalGeneration)
    }

    /** 立即结束启动动画（点按终端 / 按键 / 清屏时触发）；没在播放时什么也不做。 */
    override fun skipSplash() {
        synchronized(splashLock) { if (!splashHolding) return }
        finishSplash(terminalGeneration)
    }

    /**
     * 启动动画：独立线程逐帧写入终端网格（不占用 [executor]，装包 / 列目录等操作不受影响）。
     * 帧与「是否仍在播放」的判断都在 [splashLock] 内完成，结束（[finishSplash]）走同一把锁，
     * 所以跳过之后不会再有迟到的帧盖到静态标志上。
     */
    private fun beginSplash(generation: Int) {
        synchronized(splashLock) {
            held.setLength(0)
            splashHolding = true
        }
        splashPlaying = true
        synchronized(terminal) {
            splashCols = terminal.cols
            splashRows = terminal.rows
            terminal.feed(TerminalSplash.begin(TerminalSplash.Layout(terminal.cols, terminal.rows), terminal.cursorRow, terminal.rows))
        }
        bumpTerminal()
        scheduleNotify()
        thread(name = "abyss-terminal-splash", isDaemon = true) {
            try {
                var index = 0
                while (index < TerminalSplash.FRAME_COUNT) {
                    if (generation != terminalGeneration) break
                    var resized = false
                    synchronized(splashLock) {
                        if (!splashHolding) return@thread
                        synchronized(terminal) {
                            // 网格行列变了（开场时界面刚算出真实尺寸，或播放途中旋转 / 改字号）：
                            // 原地重画会错位，清屏后把动画区挪到屏幕顶部。刚开始播的从头重放，已播大半的直接落幕。
                            if (terminal.cols != splashCols || terminal.rows != splashRows) {
                                terminal.feed("${TerminalSplash.ESC}[H${TerminalSplash.ESC}[2J${TerminalSplash.ESC}7")
                                splashCols = terminal.cols
                                splashRows = terminal.rows
                                if (index < SPLASH_RESIZE_RESTART_FRAMES) index = -1 else resized = true
                            } else {
                                terminal.feed(TerminalSplash.restore() + TerminalSplash.frame(TerminalSplash.Layout(terminal.cols, terminal.rows), index))
                            }
                        }
                    }
                    if (resized) break
                    bumpTerminal()
                    scheduleNotify()
                    index++
                    Thread.sleep(TerminalSplash.FRAME_INTERVAL_MS)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                finishSplash(generation)
            }
        }
    }

    /** 落幕：写下静态标志（Tux + ABYSS），再按原顺序放出动画期间暂存的终端输出。 */
    private fun finishSplash(generation: Int, banner: Boolean = true) {
        val buffered = synchronized(splashLock) {
            if (!splashHolding) return
            splashHolding = false
            if (banner && generation == terminalGeneration && TerminalSplash.fits(terminal.cols, terminal.rows)) {
                synchronized(terminal) {
                    val layout = TerminalSplash.Layout(terminal.cols, terminal.rows)
                    terminal.feed(TerminalSplash.end(layout, "${distro.label} · $SPLASH_SUBTITLE") + TerminalSplash.newline())
                }
            }
            val text = held.toString()
            held.setLength(0)
            text
        }
        splashPlaying = false
        appendTerminal(buffered, generation)
        bumpTerminal()
        scheduleNotify()
    }

    /** Shizuku 授权请求；回调回到主线程后重新自检。 */
    fun requestShizuku() {
        ShizukuBridge.requestPermission { granted ->
            message = if (granted) "已获得 Shizuku 授权，正在重新自检" else "未获得 Shizuku 授权"
            reprobe()
        }
    }

    /** 重置运行环境（关闭会话 + 删除已解包载荷与工作区），随后重新安装并自检。 */
    fun resetEnvironment() = launch {
        closeTerminal()
        closeLocalSession()
        kernel.resetEnvironment()
        resetListsForDistro()
        decision = null
        terminalError = null
        installing = true
        installFailure = null
        message = "已清除系统，正在重新安装"
        val failure = kernel.prepare()
        installing = false
        failure?.let {
            installFailure = it.code to it.message
            return@launch fail(it.message)
        }
        decision = kernel.decideHost(force = true)
        message = decision?.humanMessage.orEmpty()
        info = kernel.snapshot()
        refreshStorage()
    }

    /** 存储占用：在后台线程上直接调用。 */
    private fun refreshStorage() {
        val result = execLocal(
            listOf("du", "-sk", "/usr", "/etc", "/root", "/var", "/opt", "/home", WORKSPACE_GUEST),
            timeoutSec = FILE_TIMEOUT_SEC,
        )
        if (result.exitCode != 0) return
        var rootfs = 0L
        var workspace = 0L
        result.output.lineSequence().forEach { line ->
            val columns = line.split(Regex("\\s+"), limit = 2)
            if (columns.size == 2) {
                val kib = columns[0].toLongOrNull() ?: return@forEach
                if (columns[1] == WORKSPACE_GUEST) workspace += kib else rootfs += kib
            }
        }
        storage = StorageUsage(rootfs * 1024, workspace * 1024)
        notifyChanged()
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

    /** 重置运行环境时关闭共享的本地会话。 */
    fun closeLocalSession() {
        local?.shutdown("面板重置")
        local = null
    }

    /** 界面关闭：只断开终端 PTY 并停掉本控制器的后台线程；会话与工作区保留，下次打开面板直接复用。 */
    fun close() {
        closeTerminal()
        executor.shutdownNow()
    }

    /** 本地会话里一条 argv 命令的执行结果（标准输出与标准错误分开收集）。 */
    internal class LocalExec(val exitCode: Int, val output: String, val error: String, val truncated: Boolean)

    /**
     * 执行一条 argv 命令。[onChunk] 若非空，输出分块实时回调（面板日志用它做流式显示），
     * 同时仍完整累积到返回值里。
     */
    private fun execLocal(
        argv: List<String>,
        timeoutSec: Int,
        cwd: String = "",
        env: Map<String, String> = emptyMap(),
        onChunk: ((String, Boolean) -> Unit)? = null,
    ): LocalExec {
        val session = localSession()
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val cmd = ExecCommandData(
            argv = argv,
            cwd = cwd,
            env = env,
            timeoutSec = timeoutSec,
            stage = "",
            workdirRelative = "",
        )
        val sink = object : IOutputSink.Stub() {
            override fun onChunk(chunk: ByteArray?, isError: Boolean) {
                if (chunk == null) return
                val text = String(chunk, Charsets.UTF_8)
                if (isError) stderr.append(text) else stdout.append(text)
                onChunk?.invoke(text, isError)
            }

            override fun onResult(result: com.abyss.plugin.linux.runtime.ExecResultData?) {
                // 终局以 exec 的返回值为准；此处不重复消费。
            }
        }
        val outcome = session.exec(cmd, null, sink)
        return LocalExec(outcome.exitCode, stdout.toString(), stderr.toString(), outcome.truncated)
    }

    /**
     * 打开本地终端：宿主支持 PTY 时走交互式主端；不支持（如 Shizuku 壳身份）时
     * 降级为「一次性 exec」管道模式 —— 每条命令一次 exec、输出照常进终端网格，
     * 而不是把终端整个关掉。
     */
    fun startTerminal() = launch {
        closeTerminal()
        synchronized(terminal) { terminal.reset() }
        terminalError = null
        // 启动动画只在本次打开面板后的第一次连接时播放；「重启 Shell」「重试」不再重复
        val withSplash = !splashPlayed && kernel.splashEnabled && TerminalSplash.fits(terminal.cols, terminal.rows)
        splashPlayed = true
        val generation = ++terminalGeneration
        if (withSplash) beginSplash(generation)
        try {
            val session = localSession()
            val handle = session.openPtyFd(terminal.cols, terminal.rows, null)
            val master = handle.masterPfd
                ?: throw IllegalStateException(
                    Diagnostic.of("E_RUNTIME_UNAVAILABLE", RuntimeDomain.PROOT_USERLAND, "运行时未返回终端描述符").machineHint,
                )
            terminalPtyId = handle.ptyId
            terminalMaster = master
            terminalPiped = false
            terminalReady = true
            bumpTerminal()
            thread(name = "abyss-terminal-reader", isDaemon = true) {
                val input = ParcelFileDescriptor.AutoCloseInputStream(master)
                val chunk = ByteArray(READ_CHUNK_BYTES)
                try {
                    while (true) {
                        val count = input.read(chunk)
                        if (count < 0) break
                        val text = utf8.push(chunk, count)
                        if (text.isNotEmpty()) emit(text, generation)
                    }
                } catch (e: IOException) {
                    // 会话关闭后管道断开属于正常收尾。
                }
                if (generation == terminalGeneration) {
                    emit("\r\n[终端已断开]\r\n", generation)
                    terminalReady = false
                    scheduleNotify()
                }
            }
        } catch (e: RuntimeException) {
            val reason = humanize(e)
            val session = local
            if (isPtyUnsupported(e) && session != null) {
                terminalPiped = true
                terminalReady = true
                emit("当前执行方式不支持交互终端 —— 已降级为单命令模式（逐条执行，无逐键交互与 Ctrl-C）。\r\n", generation)
                bumpTerminal()
            } else {
                // 不是「宿主不支持 PTY」的失败（含会话打不开）：如实记下原因并停止自动重试，
                // 面板给出重试按钮 —— 此前会话打开失败只弹提示，页签会无限重连。
                terminalError = reason
                terminalReady = false
                finishSplash(generation, banner = false)
            }
        }
        notifyChanged()
    }

    /** 「宿主不支持 PTY」的两种写法：运行时回执 E_PTY_UNSUPPORTED，或特性协商层面的 E_FEATURE_UNSUPPORTED。 */
    private fun isPtyUnsupported(e: RuntimeException): Boolean {
        val text = e.message ?: return false
        return text.contains("E_PTY_UNSUPPORTED") || text.contains("E_FEATURE_UNSUPPORTED")
    }

    /**
     * 终端输出的唯一入口：启动动画播放期间先暂存（否则提示符会插进画面中间），
     * 动画落幕后按原顺序一并放出。暂存超过上限时立即停止暂存，宁可画面被打断也不吃内存。
     */
    private fun emit(text: String, generation: Int) {
        if (text.isEmpty() || generation != terminalGeneration) return
        val pass = synchronized(splashLock) {
            if (!splashHolding) true
            else if (held.length + text.length > HELD_LIMIT_CHARS) {
                splashHolding = false
                true
            } else {
                held.append(text)
                false
            }
        }
        if (pass) appendTerminal(text, generation)
    }

    private fun appendTerminal(text: String, generation: Int) {
        if (generation != terminalGeneration) return
        synchronized(terminal) { terminal.feed(text) }
        bumpTerminal()
    }

    private fun bumpTerminal() {
        if (framePosted.compareAndSet(false, true)) main.post(frameRunnable)
    }

    private fun scheduleNotify() {
        if (notifyScheduled.compareAndSet(false, true)) main.postDelayed(notifyRunnable, NOTIFY_INTERVAL_MS)
    }

    /** 界面算出实际行列数后同步 PTY 窗口尺寸。 */
    override fun resizeTerminal(cols: Int, rows: Int) {
        if (cols < 2 || rows < 2) return
        synchronized(terminal) {
            if (terminal.cols == cols && terminal.rows == rows) return
            terminal.resize(cols, rows)
        }
        bumpTerminal()
        val id = terminalPtyId ?: return
        val session = local ?: return
        runCatching { session.resizePty(id, cols, rows, null) }
        scheduleNotify()
    }

    /** 软键盘 / 附加按键输入：直接写入 PTY（交互模式）或整行执行（降级模式）。 */
    override fun sendText(text: String) {
        if (text.isEmpty()) return
        if (splashPlaying) skipSplash()
        if (terminalPiped) {
            execPiped(text)
            return
        }
        write(TerminalInput.sanitized(text).toByteArray(Charsets.UTF_8))
    }

    /** 附加按键：以转义序列形式发送（交互模式）；降级模式下只处理回车 / Ctrl-C。 */
    override fun sendKey(sequence: String) {
        if (splashPlaying) skipSplash()
        if (terminalPiped) {
            if (sequence == TerminalInput.ENTER) execPiped("")
            return
        }
        write(sequence.toByteArray(Charsets.UTF_8))
    }

    override fun paste(text: String) {
        val clean = text.trimEnd('\n')
        if (clean.isEmpty()) return
        if (splashPlaying) skipSplash()
        if (terminalPiped) {
            clean.lineSequence().filter { it.isNotBlank() }.forEach { execPiped(it) }
            return
        }
        write(TerminalInput.paste(terminal, clean).toByteArray(Charsets.UTF_8))
    }

    /**
     * 清屏：交互模式下向 shell 发送 Ctrl-L（form feed）让它自己重绘提示符，再清空本地网格
     * （含回滚历史）—— 此前只清界面，shell 的屏幕状态与显示不一致。
     */
    fun clearTerminal() {
        if (splashPlaying) skipSplash()
        if (!terminalPiped && terminalReady) runCatching { write(TerminalInput.CTRL_L.toByteArray(Charsets.UTF_8)) }
        synchronized(terminal) { terminal.clearAll() }
        bumpTerminal()
        notifyChanged()
    }

    /** 降级模式：一条命令一次 exec，输出与退出码照常进终端网格。 */
    private fun execPiped(command: String) {
        val session = local ?: return
        val script = command.trimEnd('\n').trimEnd('\r')
        emit("\$ $script\r\n", terminalGeneration)
        scheduleNotify()
        executor.execute {
            // 每条命令一个解码器：输出分块到达时多字节字符可能被切断，不能按块各自解码
            val utf8 = Utf8Chunker()
            try {
                val cmd = ExecCommandData(
                    argv = listOf("/bin/sh", "-c", script),
                    cwd = "",
                    env = emptyMap(),
                    timeoutSec = PIPED_TIMEOUT_SEC,
                    stage = "",
                    workdirRelative = "",
                )
                val sink = object : IOutputSink.Stub() {
                    override fun onChunk(chunk: ByteArray?, isError: Boolean) {
                        if (chunk == null) return
                        // exec 的输出不经过 PTY 行规程，程序写出的是裸换行：终端里只下移不回行首，
                        // 会逐行右移成阶梯 —— 这里补成回车换行。
                        val text = utf8.push(chunk, chunk.size).replace("\r\n", "\n").replace("\n", "\r\n")
                        emit(text, terminalGeneration)
                    }

                    override fun onResult(result: com.abyss.plugin.linux.runtime.ExecResultData?) {
                        // 终局以 exec 的返回值为准；此处不重复消费。
                    }
                }
                val outcome = session.exec(cmd, null, sink)
                emit("[退出码 ${outcome.exitCode}]\r\n", terminalGeneration)
            } catch (e: RuntimeException) {
                emit("命令执行失败：${humanize(e)}\r\n", terminalGeneration)
            }
        }
    }

    private fun closeTerminal() {
        terminalGeneration++
        terminalReady = false
        terminalPiped = false
        val id = terminalPtyId
        val session = local
        terminalPtyId = null
        terminalMaster = null
        // 动画随之作废：暂存的输出不再放出，动画线程下一轮检查后自行退出
        synchronized(splashLock) {
            splashHolding = false
            held.setLength(0)
        }
        splashPlaying = false
        // 只断开终端，不关闭共享的本地会话（软件包 / 文件面板仍在使用同一工作区）。
        if (id != null && session != null) runCatching { session.closePty(id, null) }
    }

    // ── 软件包面板（WORKSPACE_PANEL · apk 可视化包管理）────────────────────

    /** 一条软件包记录：`name-version` 拆成名称 / 版本，描述取自 `apk search -v`。 */
    class PackageRow(val name: String, val version: String, val description: String, val installed: Boolean)

    @Volatile
    var packageResults: List<PackageRow> = emptyList()
        private set

    @Volatile
    var installedPackages: List<PackageRow> = emptyList()
        private set

    @Volatile
    var packageBusy: Boolean = false
        private set

    /** 正在执行的包操作名（安装 X / 卸载 X …），空 = 空闲。 */
    @Volatile
    var packageAction: String = ""
        private set

    /** 最近一次包操作的输出尾部（安装 / 卸载进度与人话结论，流式更新）。 */
    @Volatile
    var packageLog: String = ""
        private set

    /** 索引是否已初始化过（apk update 成功一次即 true；搜索为空时据此给出准确提示）。 */
    @Volatile
    var packageIndexReady: Boolean = false
        private set

    fun searchPackages(term: String) = launchPackage("搜索") {
        if (term.isBlank()) return@launchPackage
        val result = execLocal(PkgCommands.of(distro).search(term.trim()), timeoutSec = PKG_TIMEOUT_SEC)
        val installed = installedNames()
        packageResults = PkgOutput.parseSearch(result.output, distro)
            .map { PackageRow(it.name, it.version, it.description, installed = it.name in installed) }
            .take(MAX_PACKAGE_ROWS)
        if (result.exitCode != 0) {
            packageLog = "搜索失败（退出码 ${result.exitCode}）：${result.error.takeLast(MAX_LOG_CHARS)}"
        } else if (packageResults.isEmpty() && !packageIndexReady) {
            packageLog = "没有匹配的软件包 —— 软件包索引可能还没下载，请先点「更新索引」。"
        }
    }

    fun refreshInstalledPackages() = launchPackage("读取已安装列表") {
        installedPackages = listInstalled()
    }

    /** 更新软件包索引（apk update）——搜索 / 安装前建议先做一次。 */
    fun updateIndex() = launchPackage("更新索引") {
        val result = execLocal(
            commands.update,
            env = commands.env,
            timeoutSec = PKG_INSTALL_TIMEOUT_SEC,
            onChunk = { text, _ -> appendPackageLog(text) },
        )
        if (result.exitCode == 0) {
            packageIndexReady = true
            if (packageLog.isBlank()) packageLog = "索引已是最新"
        } else {
            packageLog = "更新索引失败（退出码 ${result.exitCode}）：${(result.error + result.output).trim().takeLast(MAX_LOG_CHARS)}"
        }
        installedPackages = listInstalled()
    }

    /** 升级全部已安装软件包（apk upgrade）。 */
    fun upgradeAll() = launchPackage("全部升级") {
        val result = execLocal(
            commands.upgrade,
            env = commands.env,
            timeoutSec = PKG_INSTALL_TIMEOUT_SEC,
            onChunk = { text, _ -> appendPackageLog(text) },
        )
        if (result.exitCode == 0) {
            if (packageLog.isBlank()) packageLog = "没有可升级的软件包"
        } else {
            packageLog = "升级失败（退出码 ${result.exitCode}）：${(result.error + result.output).trim().takeLast(MAX_LOG_CHARS)}"
        }
        installedPackages = listInstalled()
    }

    fun installPackage(name: String) = launchPackage("安装 $name") {
        val result = execLocal(
            commands.install(listOf(name)),
            env = commands.env,
            timeoutSec = PKG_INSTALL_TIMEOUT_SEC,
            onChunk = { text, _ -> appendPackageLog(text) },
        )
        packageLog = if (result.exitCode == 0) {
            if (packageLog.isBlank()) "已安装 $name" else packageLog
        } else {
            "安装 $name 失败（退出码 ${result.exitCode}）：${(result.error + result.output).trim().takeLast(MAX_LOG_CHARS)}"
        }
        installedPackages = listInstalled()
        refreshStorage()
    }

    fun uninstallPackage(name: String) = launchPackage("卸载 $name") {
        val result = execLocal(
            commands.remove(listOf(name)),
            env = commands.env,
            timeoutSec = PKG_INSTALL_TIMEOUT_SEC,
            onChunk = { text, _ -> appendPackageLog(text) },
        )
        packageLog = if (result.exitCode == 0) {
            "已卸载 $name"
        } else {
            "卸载 $name 失败（退出码 ${result.exitCode}）：${(result.error + result.output).trim().takeLast(MAX_LOG_CHARS)}"
        }
        installedPackages = listInstalled()
        refreshStorage()
    }

    private fun appendPackageLog(text: String) {
        packageLog = (packageLog + text).takeLast(MAX_LOG_CHARS)
        notifyChanged()
    }

    private fun installedNames(): Set<String> = installedPackages.map { it.name }.toSet()

    /** 在后台线程上直接调用（不可与 launchPackage 嵌套）。 */
    private fun listInstalled(): List<PackageRow> {
        val result = execLocal(commands.listInstalled, timeoutSec = PKG_TIMEOUT_SEC)
        if (result.exitCode != 0) return emptyList()
        return PkgOutput.parseInstalled(result.output, distro)
            .map { PackageRow(it.name, it.version, it.description, installed = true) }
            .sortedBy { it.name }
            .toList()
    }

    private fun launchPackage(action: String, block: () -> Unit) {
        if (packageBusy) {
            // 不悄悄丢掉这次点击：告诉用户上一个操作还没结束
            postMessage("「${packageAction.ifBlank { "上一个操作" }}」还在进行，等它结束再试")
            return
        }
        packageBusy = true
        packageAction = action
        packageLog = ""
        notifyChanged()
        executor.execute {
            try {
                block()
            } catch (e: RuntimeException) {
                packageLog = "${action}失败：${humanize(e)}"
            } finally {
                packageBusy = false
                packageAction = ""
                notifyChanged()
            }
        }
    }

    // ── 套件与一键部署（软件包页第三栏）──────────────────────────────────

    /** 已完整安装（套件里每个包都在）的套件 id。 */
    @Volatile
    var installedSuiteIds: Set<String> = emptySet()
        private set

    /** 已部署的方案 id → 版本号；没部署的不在表里。 */
    @Volatile
    var deployedVersions: Map<String, String> = emptyMap()
        private set

    /**
     * 静默刷新套件 / 部署状态（不占用日志区、不置忙）。一次 `apk info -e` 查全部套件的包，
     * 再逐个运行方案的版本检查；任一步出错都按「未知 = 未安装」处理，不弹错误。
     */
    fun refreshCatalog() {
        if (executor.isShutdown) return
        executor.execute {
            runCatching {
                val probe = execLocal(SuiteCatalog.checkArgv(distro), env = commands.env, timeoutSec = PKG_TIMEOUT_SEC)
                installedSuiteIds = SuiteCatalog.installedSuiteIds(probe.output, distro)
                val versions = mutableMapOf<String, String>()
                for (recipe in DeployCatalog.recipes) {
                    val check = execLocal(listOf("/bin/sh", "-c", recipe.checkScript), timeoutSec = PKG_TIMEOUT_SEC)
                    val version = check.output.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }
                    if (check.exitCode == 0 && version != null) versions[recipe.id] = version
                }
                deployedVersions = versions
            }
            notifyChanged()
        }
    }

    fun installSuite(suite: AppSuite) = launchPackage("安装${suite.name}") {
        val result = execLocal(
            commands.install(suite.packages),
            env = commands.env,
            timeoutSec = PKG_INSTALL_TIMEOUT_SEC,
            onChunk = { text, _ -> appendPackageLog(text) },
        )
        packageLog = if (result.exitCode == 0) {
            if (packageLog.isBlank()) "已安装${suite.name}" else packageLog
        } else {
            "安装${suite.name}失败（退出码 ${result.exitCode}）：${(result.error + result.output).trim().takeLast(MAX_LOG_CHARS)}"
        }
        installedPackages = listInstalled()
        refreshStorage()
        refreshCatalog()
    }

    /** 卸载套件只移除套件里点名的包；被其它软件依赖的包 apk 会自动保留。 */
    fun uninstallSuite(suite: AppSuite) = launchPackage("卸载${suite.name}") {
        val result = execLocal(
            commands.remove(suite.packages),
            env = commands.env,
            timeoutSec = PKG_INSTALL_TIMEOUT_SEC,
            onChunk = { text, _ -> appendPackageLog(text) },
        )
        packageLog = if (result.exitCode == 0) {
            "已卸载${suite.name}"
        } else {
            "卸载${suite.name}失败（退出码 ${result.exitCode}）：${(result.error + result.output).trim().takeLast(MAX_LOG_CHARS)}"
        }
        installedPackages = listInstalled()
        refreshStorage()
        refreshCatalog()
    }

    /** 按方案逐步部署：任一步非 0 退出即停止，并指明是第几步、哪一步失败。 */
    fun deploy(recipe: DeployRecipe) = launchPackage("部署${recipe.name}") {
        for ((index, step) in DeployCatalog.steps(recipe, distro).withIndex()) {
            packageAction = "部署${recipe.name} · ${step.label}"
            notifyChanged()
            val result = execLocal(
                listOf("/bin/sh", "-c", step.script),
                timeoutSec = DEPLOY_TIMEOUT_SEC,
                onChunk = { text, _ -> appendPackageLog(text) },
            )
            if (result.exitCode != 0) {
                packageLog = "第 ${index + 1} 步「${step.label}」失败（退出码 ${result.exitCode}）：" +
                    (result.error + result.output).trim().takeLast(MAX_LOG_CHARS)
                refreshCatalog()
                return@launchPackage
            }
        }
        packageLog = (packageLog.trimEnd() + "\n部署完成：${recipe.name}").takeLast(MAX_LOG_CHARS)
        installedPackages = listInstalled()
        refreshStorage()
        refreshCatalog()
    }

    fun undeploy(recipe: DeployRecipe) = launchPackage("卸载${recipe.name}") {
        val result = execLocal(
            listOf("/bin/sh", "-c", recipe.uninstallScript),
            timeoutSec = PKG_INSTALL_TIMEOUT_SEC,
            onChunk = { text, _ -> appendPackageLog(text) },
        )
        if (result.exitCode != 0) {
            packageLog = "卸载${recipe.name}失败（退出码 ${result.exitCode}）：${(result.error + result.output).trim().takeLast(MAX_LOG_CHARS)}"
        }
        refreshStorage()
        refreshCatalog()
    }

    /** 在容器里跑一段脚本并把输出流进日志区（清理缓存 / 切换 npm 源等小动作）。 */
    /**
     * 在容器里跑一段脚本（软件包页显示日志）。[notify] = true 时结果同时经面板提示条反馈
     * （设置页里触发的操作看不到软件包页的日志）。
     */
    fun runScript(
        action: String,
        script: String,
        doneText: String,
        env: Map<String, String> = emptyMap(),
        notify: Boolean = false,
    ) = launchPackage(action) {
        val result = try {
            execLocal(
                listOf("/bin/sh", "-c", script),
                timeoutSec = PKG_INSTALL_TIMEOUT_SEC,
                env = env,
                onChunk = { text, _ -> appendPackageLog(text) },
            )
        } catch (e: RuntimeException) {
            // 设置页看不到软件包页的日志：异常也要经提示条告知
            packageLog = "${action}失败：${humanize(e)}"
            if (notify) postMessage(packageLog.take(160))
            return@launchPackage
        }
        packageLog = if (result.exitCode == 0) {
            if (packageLog.isBlank()) doneText else packageLog
        } else {
            "${action}失败（退出码 ${result.exitCode}）：${(result.error + result.output).trim().takeLast(MAX_LOG_CHARS)}"
        }
        if (result.exitCode == 0) refreshStorage()
        if (notify) {
            postMessage(if (result.exitCode == 0) doneText else packageLog.lineSequence().lastOrNull().orEmpty().take(160))
        }
    }

    /** 清理当前发行版的软件包下载缓存（apk cache clean / apt-get clean），不动已安装的软件。 */
    fun cleanPackageCache() =
        runScript(
            action = "清理下载缓存",
            script = SuiteCatalog.cacheCleanScript(distro),
            doneText = "已清理软件包下载缓存",
            env = commands.env,
            notify = true,
        )

    /** 切换 npm 源（国内镜像 / 官方源）；没装 npm 时脚本会给出提示。 */
    fun setNpmRegistry(mirror: Boolean) = runScript(
        "切换 npm 源",
        DeployCatalog.npmRegistryScript(mirror),
        if (mirror) "npm 源已切换为国内镜像" else "npm 源已切换为官方源",
    )

    /**
     * 在终端里启动已部署的程序：终端就绪时发送启动命令并返回 true；终端没连上（未打开 /
     * 连接失败）时返回 false，由界面提示用户先去终端页处理。
     */
    fun launchInTerminal(command: String): Boolean {
        if (!terminalReady) return false
        postMessage("已在终端发送：$command")
        sendText("$command\n")
        return true
    }

    // ── 文件面板（FILE_SYSTEM · 工作区文件浏览与导入导出）─────────────────

    class FileEntry(val name: String, val isDirectory: Boolean, val sizeBytes: Long)

    /** 条目属性（属性对话框用）。 */
    class FileStat(val name: String, val isDirectory: Boolean, val sizeBytes: Long, val isLink: Boolean, val permission: String)

    /** 工作区内相对路径（空 = 工作区根）。 */
    @Volatile
    var fileCwd: String = ""
        private set

    @Volatile
    var fileEntries: List<FileEntry> = emptyList()
        private set

    @Volatile
    var fileBusy: Boolean = false
        private set

    @Volatile
    var fileLog: String = ""
        private set

    /** 最近一次预览的文本文件（空 = 无预览）。 */
    @Volatile
    var preview: Pair<String, String>? = null
        private set

    fun openDirectory(relative: String) = launchFile { listDirectory(relative) }

    /** 列举目录（在后台线程上直接调用；不可与 launchFile 嵌套）。 */
    private fun listDirectory(relative: String) {
        val target = normalizeRelative(relative)
        val result = execLocal(LISTING_ARGV, timeoutSec = FILE_TIMEOUT_SEC, cwd = target)
        if (result.exitCode != 0) {
            fileLog = "无法读取目录 /${target}"
            return
        }
        fileCwd = target
        fileEntries = parseListing(result.output)
    }

    fun importFiles(uris: List<Uri>, names: List<String>) = launchFile {
        val session = localSession()
        val resolver = context.contentResolver
        var imported = 0
        uris.forEachIndexed { index, uri ->
            val displayName = names.getOrNull(index).orEmpty()
            val target = joinRelative(fileCwd, sanitizeFileName(displayName.ifBlank { "import-${System.currentTimeMillis()}-$index" }))
            val pfd = resolver.openFileDescriptor(uri, "r")
            if (pfd == null) {
                fileLog = "无法读取所选文件"
                return@forEachIndexed
            }
            pfd.use { session.writeFile(target, it, null) }
            imported++
        }
        fileLog = "已导入 $imported 个文件到 /$fileCwd"
        listDirectory(fileCwd)
        refreshStorage()
    }

    fun exportFile(relative: String, uri: Uri) = launchFile {
        val session = localSession()
        val resolver = context.contentResolver
        val source = session.readFile(relative, null)
        // "wt"：截断写。部分文档提供者对 "w" 不保证截断，导出到已存在的同名文件会残留旧尾部。
        val sink = resolver.openFileDescriptor(uri, "wt")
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

    /** 目录打包导出：在工作区内生成 tar.gz 再经系统文档选择器写出。 */
    fun exportDirectory(relative: String, uri: Uri) = launchFile {
        val name = relative.substringAfterLast('/')
        val parent = normalizeRelative(relative.substringBeforeLast('/', ""))
        val archive = ".abyss-export-${System.currentTimeMillis()}.tar.gz"
        val pack = execLocal(listOf("/bin/tar", "-czf", archive, name), timeoutSec = PKG_INSTALL_TIMEOUT_SEC, cwd = parent)
        if (pack.exitCode != 0) {
            fileLog = "打包失败：${pack.error.takeLast(MAX_LOG_CHARS)}"
            return@launchFile
        }
        try {
            val archiveRelative = joinRelative(parent, archive)
            val source = localSession().readFile(archiveRelative, null)
            val sink = context.contentResolver.openFileDescriptor(uri, "wt")
            if (sink == null) {
                fileLog = "无法写入所选位置"
                return@launchFile
            }
            sink.use { output ->
                ParcelFileDescriptor.AutoCloseInputStream(source).use { input ->
                    ParcelFileDescriptor.AutoCloseOutputStream(output).use { stream -> input.copyTo(stream, 64 * 1024) }
                }
            }
            fileLog = "已导出 /$relative（$name.tar.gz）"
        } finally {
            execLocal(listOf("/bin/rm", "-f", archive), timeoutSec = FILE_TIMEOUT_SEC, cwd = parent)
        }
    }

    fun createDirectory(name: String) = launchFile {
        val segment = sanitizeFileName(name)
        val dir = joinRelative(fileCwd, segment)
        val result = execLocal(listOf("/bin/mkdir", "-p", segment), timeoutSec = FILE_TIMEOUT_SEC, cwd = fileCwd)
        fileLog = if (result.exitCode == 0) "已创建目录 /$dir" else "创建目录失败（退出码 ${result.exitCode}）"
        listDirectory(fileCwd)
    }

    fun deleteEntry(entry: FileEntry) = launchFile {
        val result = execLocal(listOf("/bin/rm", "-rf", "--", entry.name), timeoutSec = FILE_TIMEOUT_SEC, cwd = fileCwd)
        fileLog = if (result.exitCode == 0) "已删除 /${joinRelative(fileCwd, entry.name)}" else "删除失败（退出码 ${result.exitCode}）"
        listDirectory(fileCwd)
        refreshStorage()
    }

    fun renameEntry(entry: FileEntry, newName: String) = launchFile {
        val target = sanitizeFileName(newName)
        if (target == entry.name) return@launchFile
        val result = execLocal(listOf("/bin/mv", "--", entry.name, target), timeoutSec = FILE_TIMEOUT_SEC, cwd = fileCwd)
        fileLog = if (result.exitCode == 0) "已重命名为 $target" else "重命名失败（退出码 ${result.exitCode}）"
        listDirectory(fileCwd)
    }

    /** 属性对话框的数据（空 = 不显示）。 */
    @Volatile
    var fileStat: FileStat? = null
        private set

    fun statEntry(entry: FileEntry) = launchFile {
        val result = execLocal(listOf("/bin/ls", "-ldp", "--color=never", entry.name), timeoutSec = FILE_TIMEOUT_SEC, cwd = fileCwd)
        val permission = result.output.lineSequence().firstOrNull { it.isNotBlank() }?.substringBefore(' ').orEmpty()
        fileStat = if (result.exitCode == 0 && permission.isNotEmpty()) {
            FileStat(entry.name, entry.isDirectory, entry.sizeBytes, permission.startsWith("l"), permission)
        } else {
            null
        }
    }

    fun dismissStat() {
        fileStat = null
        notifyChanged()
    }

    /** 文本预览：最多读取 256KB，按 UTF-8 解码；二进制内容以替代字符呈现。 */
    fun previewText(entry: FileEntry) = launchFile {
        val relative = joinRelative(fileCwd, entry.name)
        val source = localSession().readFile(relative, null)
        val bytes = ParcelFileDescriptor.AutoCloseInputStream(source).use { input ->
            val buffer = ByteArray(MAX_PREVIEW_BYTES)
            var filled = 0
            while (filled < buffer.size) {
                val count = input.read(buffer, filled, buffer.size - filled)
                if (count < 0) break
                filled += count
            }
            buffer.copyOf(filled)
        }
        val text = String(bytes, Charsets.UTF_8).replace("\r\n", "\n")
        preview = entry.name to text
    }

    fun dismissPreview() {
        preview = null
        notifyChanged()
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

    /** 导入时的文件名清洗（界面判断「同名文件」时要用同一规则）。 */
    fun sanitizeFileName(name: String): String =
        name.substringAfterLast('/').replace(Regex("[\\r\\n\\t]"), "").trim().take(120).ifBlank { "file" }

    /** 把带错误码前缀的异常文案翻成人话（错误码只进日志，UI 直出人话）。 */
    private fun humanize(e: RuntimeException): String {
        val message = e.message ?: return e.javaClass.simpleName
        val code = Regex("^\\[([A-Z_]+)]\\s*").find(message)?.groupValues?.get(1)
        if (code == "E_DISTRO_HOST_UNSUPPORTED") {
            return "当前设备只能通过 Shizuku 运行 Linux 引擎，这种执行方式暂不支持 Ubuntu；请在设置里切回 Alpine"
        }
        return if (code != null) AbyssErrorCodes.hintFor(code) else message
    }

    /** 换了发行版：上一套系统里读到的软件包、套件、部署状态与目录全部作废。 */
    private fun resetListsForDistro() {
        packageResults = emptyList()
        installedPackages = emptyList()
        packageIndexReady = false
        packageLog = ""
        installedSuiteIds = emptySet()
        deployedVersions = emptyMap()
        fileEntries = emptyList()
        fileCwd = ""
        fileLog = ""
        preview = null
    }

    private fun write(bytes: ByteArray) {
        val master = terminalMaster ?: return
        try {
            Os.write(master.fileDescriptor, bytes, 0, bytes.size)
        } catch (e: ErrnoException) {
            fail("终端写入失败：${e.message}")
        }
    }

    private val progressTicker = object : Runnable {
        override fun run() {
            if (!busy) return
            revision.intValue++
            main.postDelayed(this, PROGRESS_TICK_MS)
        }
    }

    private fun launch(block: () -> Unit) {
        if (busy) {
            // 不悄悄丢掉这次操作（开关看起来会自己弹回去）：说明上一个操作还没结束
            postMessage("上一个操作还没结束，等它完成再试")
            return
        }
        busy = true
        notifyChanged()
        // 安装期间按固定节奏刷新界面，让下载 / 解包进度实时可见
        main.postDelayed(progressTicker, PROGRESS_TICK_MS)
        executor.execute {
            try {
                block()
            } catch (e: RuntimeException) {
                fail(humanize(e))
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
        main.post { revision.intValue++ }
    }

    companion object {
        const val TERMINAL_COLS = 96
        const val TERMINAL_ROWS = 32
        const val NOTIFY_INTERVAL_MS = 16L
        const val PROGRESS_TICK_MS = 400L
        const val WORKSPACE_GUEST = "/workspace"

        /** 降级（exec 单命令）模式的单条命令超时。 */
        const val PIPED_TIMEOUT_SEC = 120

        /** 回滚历史行数上限（此前 500 行，稍长的输出就翻不回去）。 */
        const val MAX_SCROLLBACK_LINES = 2000

        /** 启动动画落幕后静态标志下方的一行说明。 */
        const val SPLASH_SUBTITLE = "终端已就绪"

        /** 启动动画开始后的前几帧内遇到尺寸变化视为「尺寸刚定下来」，从头重放而不是直接落幕。 */
        const val SPLASH_RESIZE_RESTART_FRAMES = 6

        /** 启动动画期间最多暂存的输出量（字符）；超过即停止暂存、直接写出。 */
        const val HELD_LIMIT_CHARS = 256 * 1024
        const val READ_CHUNK_BYTES = 4096
        const val PKG_TIMEOUT_SEC = 60
        const val PKG_INSTALL_TIMEOUT_SEC = 600

        /** 部署步骤（下载 + 解压 + npm 安装）的上限，取运行时允许的最大 exec 超时。 */
        const val DEPLOY_TIMEOUT_SEC = 1800
        const val FILE_TIMEOUT_SEC = 60
        const val MAX_PACKAGE_ROWS = 80
        const val MAX_LOG_CHARS = 2000
        const val MAX_PREVIEW_BYTES = 256 * 1024
        const val MIN_FONT_SP = 8f
        const val MAX_FONT_SP = 20f

        /**
         * 目录清点脚本（在目标目录内以 /bin/sh 执行；无 shell 拼接 —— 脚本是常量，目录经 cwd 指定）。
         * 每行 `类型 \t 字节数 \t 名称`：类型 d=目录 / l=符号链接 / f=文件。
         *
         * 为什么不再解析 `ls -l`：ls 的输出是给人看的，日期列数随 busybox / coreutils 而变，名称里的
         * 连续空格会被按空白切分拆散。这里按制表符分隔，名称里的空格原样保留。
         */
        val LISTING_ARGV: List<String> = listOf(
            "/bin/sh",
            "-c",
            "for f in .[!.]* ..?* *; do " +
                "[ -e \"\$f\" ] || [ -L \"\$f\" ] || continue; " +
                "if [ -L \"\$f\" ]; then t=l; elif [ -d \"\$f\" ]; then t=d; else t=f; fi; " +
                "s=\$(stat -c %s \"\$f\" 2>/dev/null) || s=0; " +
                "printf '%s\\t%s\\t%s\\n' \"\$t\" \"\$s\" \"\$f\"; " +
                "done",
        )

        /**
         * `apk search -v` 的每一行：`名字-版本 描述…`（描述可能带括号或以「 - 」起头）。
         * 首个空白分隔的词是 `名字-版本`，其余一律当描述。
         */
        fun parseSearch(output: String, installed: Set<String> = emptySet()): List<PackageRow> =
            output.lineSequence().filter { it.isNotBlank() }.mapNotNull { line ->
                val token = line.trim().substringBefore(' ')
                if (token.isEmpty()) return@mapNotNull null
                val (name, version) = splitNameVersion(token)
                if (name.isEmpty() || version.isEmpty()) return@mapNotNull null
                val description = line.trim().substringAfter(' ', "").trim()
                    .removePrefix("-").trim()
                    .removeSurrounding("(", ")")
                    .trim()
                PackageRow(name, version, description, installed.contains(name))
            }.toList()

        /** `名字-版本`：从右往左找到第一个「`-` 后紧跟数字」的位置作为分界（`-rN` 是版本的一部分）。 */
        fun splitNameVersion(token: String): Pair<String, String> {
            var index = token.length - 1
            while (index > 0) {
                if (token[index] == '-' && index + 1 < token.length && token[index + 1].isDigit()) {
                    return token.substring(0, index) to token.substring(index + 1)
                }
                index--
            }
            return token to ""
        }

        /** [LISTING_ARGV] 的输出：每行 `类型 \t 字节数 \t 名称`。目录在前，名称不分大小写排序。 */
        fun parseListing(output: String): List<FileEntry> = output.lineSequence().filter { it.isNotBlank() }.mapNotNull { line ->
            val first = line.indexOf('\t')
            if (first <= 0) return@mapNotNull null
            val second = line.indexOf('\t', first + 1)
            if (second < 0) return@mapNotNull null
            val type = line.substring(0, first)
            val size = line.substring(first + 1, second).toLongOrNull() ?: 0L
            val name = line.substring(second + 1)
            if (name.isEmpty() || name == "." || name == "..") return@mapNotNull null
            FileEntry(name, type == "d", size)
        }.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
            .toList()

        /**
         * UTF-8 分块解码：PTY 读线程按 4KB 切片读取，多字节字符可能被切断；
         * 末尾不完整的字节序列留到下一次拼接后再解码。
         */
        private class Utf8Chunker {
            private var pending = ByteArray(0)

            fun push(chunk: ByteArray, count: Int): String {
                val buffer = ByteArray(pending.size + count)
                pending.copyInto(buffer)
                chunk.copyInto(buffer, pending.size, 0, count)
                val hold = incompleteTail(buffer)
                val text = String(buffer, 0, buffer.size - hold, Charsets.UTF_8)
                pending = if (hold > 0) buffer.copyOfRange(buffer.size - hold, buffer.size) else ByteArray(0)
                return text
            }

            /** 返回末尾不完整 UTF-8 序列的字节数（0 = 完整）。 */
            private fun incompleteTail(buffer: ByteArray): Int {
                var index = buffer.size - 1
                var continuations = 0
                while (index >= 0 && buffer[index].toInt() and 0xC0 == 0x80) {
                    continuations++
                    index--
                    if (continuations >= 3) return 0
                }
                if (index < 0) return if (continuations == 0) 0 else continuations
                val lead = buffer[index].toInt() and 0xFF
                val expected = when {
                    lead and 0xE0 == 0xC0 -> 1
                    lead and 0xF0 == 0xE0 -> 2
                    lead and 0xF8 == 0xF0 -> 3
                    else -> 0
                }
                return if (expected > continuations) continuations + 1 else 0
            }
        }
    }
}
