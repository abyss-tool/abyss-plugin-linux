package com.abyss.plugin.linux.runtime

import android.app.Application
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import com.abyss.plugin.linux.asset.ApkMirror
import com.abyss.plugin.linux.asset.BundledAssets
import com.abyss.plugin.linux.asset.Distro
import com.abyss.plugin.linux.asset.UbuntuBase
import com.abyss.plugin.linux.asset.UbuntuMirror
import com.abyss.plugin.linux.domain.proot.ExecRunner
import com.abyss.plugin.linux.domain.proot.ProcessSpawner
import com.abyss.plugin.linux.domain.proot.ProotDomain
import com.abyss.plugin.linux.domain.proot.SandboxSpawner
import com.abyss.plugin.linux.probe.EngineProbe
import com.abyss.plugin.linux.runtime.api.CapabilityDescriptor
import com.abyss.plugin.linux.runtime.api.CapabilityNegotiator
import com.abyss.plugin.linux.runtime.api.CapabilityId
import com.abyss.plugin.linux.runtime.api.Diagnostic
import com.abyss.plugin.linux.runtime.api.DomainInfo
import com.abyss.plugin.linux.runtime.api.DomainDescriptor
import com.abyss.plugin.linux.runtime.api.Feature
import com.abyss.plugin.linux.runtime.api.HostContractActions
import com.abyss.plugin.linux.runtime.api.RuntimeDomain
import com.abyss.plugin.linux.runtime.api.NegotiationPolicy
import com.abyss.plugin.linux.runtime.api.RuntimeInfo
import com.abyss.plugin.linux.runtime.api.SessionSpec
import com.abyss.plugin.linux.runtime.api.ShizukuAuthState
import com.abyss.plugin.linux.shizuku.IShellService
import com.abyss.plugin.linux.shizuku.ShellUserService
import com.abyss.plugin.linux.shizuku.ShizukuBridge
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 运行时内核：载荷安装 → 宿主自检 → 会话表。进程内单例，由前台服务与面板共用。
 */
internal class RuntimeKernel private constructor(private val app: Application) {

    val paths = RuntimePaths(app.filesDir)
    private val installer = PayloadInstaller(app, paths)
    private val prefs = RuntimePrefs(app)
    val identities = CallerIdentities(app)
    private val sessions = ConcurrentHashMap<String, LinuxSessionImpl>()
    private val probeLock = Any()
    private var probe: EngineProbe.Decision? = null

    /** apk 镜像源（持久化）；变更即改写已安装根文件系统的 apk 源。 */
    @Volatile
    var mirror: ApkMirror = prefs.mirror
        // 镜像一旦变更就改写已安装根文件系统的 apk 源。原先的同名函数 setMirror 与属性 setter
        // 在 JVM 层签名相同（编译期冲突），因此把动作并入属性的 setter。
        set(value) {
            field = value
            prefs.mirror = value
            installer.applyRepositories(distro, repositoriesFor(distro))
        }

    /** 当前 Linux 发行版（持久化；Alpine 随包，Ubuntu 首次使用时下载）。 */
    @Volatile
    var distro: Distro = prefs.distro
        private set

    /** 安装进度（阶段文案 + 百分比），面板的安装提示实时显示；null = 没有安装在进行。 */
    @Volatile
    var installProgress: Pair<String, Int>? = null
        private set

    fun setDistro(value: Distro) {
        prefs.distro = value
        distro = value
    }

    /** 当前发行版 + 当前镜像对应的软件源配置文本。 */
    fun repositoriesFor(value: Distro = distro): String = when (value) {
        Distro.ALPINE -> ApkMirror.repositoriesFile(mirror)
        Distro.UBUNTU -> UbuntuBase.sources(UbuntuMirror.forApkMirror(mirror))
    }

    /** 自检时优先使用 Shizuku（默认先试应用沙箱；持久化）。 */
    @Volatile
    var preferShell: Boolean = prefs.preferShell
        set(value) {
            field = value
            prefs.preferShell = value
        }

    /** 息屏时保持 CPU 运行（持久化，默认关）：开启即持有部分唤醒锁，关闭即释放。 */
    @Volatile
    var keepAwake: Boolean = prefs.keepAwake
        set(value) {
            field = value
            prefs.keepAwake = value
            applyWakeLock()
        }

    init {
        applyWakeLock()
    }

    /** 音量减键在终端里当 Ctrl 用（持久化，默认开）。 */
    @Volatile
    var volumeDownAsCtrl: Boolean = prefs.volumeDownAsCtrl
        set(value) {
            field = value
            prefs.volumeDownAsCtrl = value
        }

    /**
     * 子进程限制已关闭、但还在等重启生效。进程被系统回收后依然记得（持久化），
     * 重启过一次就自动视为已生效（判定见 [PhantomProcessGuard.rebootPendingSince]）。
     */
    var phantomRebootPending: Boolean
        get() = PhantomProcessGuard.rebootPendingSince(
            remedyUptimeMs = prefs.phantomRemedyUptimeMs,
            remedyWallMs = prefs.phantomRemedyWallMs,
            nowUptimeMs = SystemClock.elapsedRealtime(),
            nowWallMs = System.currentTimeMillis(),
            remedyBootCount = prefs.phantomRemedyBootCount,
            nowBootCount = bootCount(),
        )
        set(value) {
            if (value) {
                prefs.phantomRemedyUptimeMs = SystemClock.elapsedRealtime()
                prefs.phantomRemedyWallMs = System.currentTimeMillis()
                prefs.phantomRemedyBootCount = bootCount()
            } else {
                prefs.phantomRemedyUptimeMs = 0L
                prefs.phantomRemedyWallMs = 0L
                prefs.phantomRemedyBootCount = -1
            }
        }

    /** 开机次数（Android 7.0 起有；个别设备读不到时为 -1）。 */
    private fun bootCount(): Int =
        runCatching { Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT) }.getOrDefault(-1)

    private var wakeLock: PowerManager.WakeLock? = null
    private val shellCommandCounter = AtomicInteger()

    /** 会话关闭后是否保留工作区文件（持久化）。 */
    @Volatile
    var keepWorkspace: Boolean = prefs.keepWorkspace
        set(value) {
            field = value
            prefs.keepWorkspace = value
        }

    /** 终端字号（sp；持久化）。 */
    @Volatile
    var fontSizeSp: Float = prefs.fontSizeSp
        set(value) {
            field = value
            prefs.fontSizeSp = value
        }

    /** 打开面板时播放启动动画。 */
    var splashEnabled: Boolean = prefs.splashEnabled
        set(value) {
            field = value
            prefs.splashEnabled = value
        }

    val pluginVersion: String by lazy {
        runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull() ?: "0.0.0"
    }

    class Failure(val code: String, val message: String)

    /**
     * 本运行时的 v3 能力描述符（`linux-runtime-v2`）：与 `plugin.json` 的
     * `capabilities["linux-runtime-v2"]` 同源。PRoot 域已实现；QEMU / UML 为
     * 「规格已声明、引擎尚未提供」的域（implemented=false），如实展示而非假装可用。
     */
    fun descriptor(): CapabilityDescriptor {
        val domains = listOf(
            DomainDescriptor(
                id = RuntimeDomain.PROOT_USERLAND.id,
                kernel = RuntimeDomain.PROOT_USERLAND.kernel,
                coldStartMs = PROOT_COLD_START_MS,
                features = SUPPORTED_FEATURES,
                plannedFeatures = setOf(Feature.PORT_FORWARD, Feature.RESIDENT_SESSION),
                assets = setOf(BundledAssets.ENGINE_NAME, BundledAssets.ROOTFS_ID),
                implemented = true,
            ),
            DomainDescriptor(
                id = RuntimeDomain.QEMU_VM.id,
                kernel = RuntimeDomain.QEMU_VM.kernel,
                coldStartMs = QEMU_COLD_START_MS,
                features = QEMU_DECLARED_FEATURES,
                assets = setOf("image"),
                residentCapable = true,
                implemented = false,
            ),
            DomainDescriptor(
                id = RuntimeDomain.UML_GUEST.id,
                kernel = RuntimeDomain.UML_GUEST.kernel,
                coldStartMs = UML_COLD_START_MS,
                features = UML_DECLARED_FEATURES,
                assets = setOf("image"),
                residentCapable = true,
                implemented = false,
            ),
        )
        // 能力特性全集 = 各域声明特性（已实现 + 规划中）的并集，必含 EXEC：
        // 描述符构造器以此自检「域没有声明全集之外的特性」—— 此前这里漏传
        // features（缺省空集），每次 openSession 都在构造期抛
        // 「features 必须包含 EXEC」，面板终端 / 软件包 / 文件因此全部打不开。
        val featureUnion: Set<Feature> = domains.flatMap { it.declaredFeatures }.toSet() + setOf(Feature.EXEC)
        return CapabilityDescriptor(
            id = CapabilityId.LINUX_RUNTIME_V2,
            since = "0.5.0",
            stable = false,
            hostApi = HostContractActions.HOST_API_VERSION_V3,
            domains = domains,
            features = featureUnion,
            negotiation = NegotiationPolicy.DEGRADE,
        )
    }

    /** 重置运行环境：关闭全部会话并删除已解包的引擎与根文件系统（下次启动重新解包并校验）。 */
    fun resetEnvironment(keepWorkspace: Boolean = false) {
        sessions.values.toList().forEach { it.shutdown("重置运行环境") }
        paths.reset(keepWorkspace)
        // ADB shell 宿主部署在 /data/local/tmp 的同一份载荷一并清理（不可用时静默跳过：
        // 该目录只在本机沙箱不可用时才会被创建）。
        runCatching { shellService()?.remove(ShellUserService.SHELL_BASE) }
        synchronized(probeLock) { probe = null }
    }

    fun shizukuState(): ShizukuAuthState = when {
        !ShizukuBridge.installed(app) -> ShizukuAuthState.NOT_INSTALLED
        !ShizukuBridge.running() -> ShizukuAuthState.NOT_RUNNING
        !ShizukuBridge.granted() -> ShizukuAuthState.NOT_GRANTED
        else -> GRANTED
    }

    fun snapshot(): RuntimeInfo {
        val proot = RuntimeDomain.PROOT_USERLAND
        val qemu = RuntimeDomain.QEMU_VM
        return RuntimeInfo(
            pluginVersion = pluginVersion,
            hostApi = HOST_API,
            domains = listOf(
                DomainInfo(
                    id = proot,
                    kernel = proot.kernel,
                    coldStartMs = PROOT_COLD_START_MS,
                    features = SUPPORTED_FEATURES,
                    assets = setOf(BundledAssets.ENGINE_NAME, BundledAssets.ROOTFS_ID),
                ),
                DomainInfo(id = qemu, kernel = qemu.kernel, coldStartMs = QEMU_COLD_START_MS),
                DomainInfo(
                    id = RuntimeDomain.UML_GUEST,
                    kernel = RuntimeDomain.UML_GUEST.kernel,
                    coldStartMs = UML_COLD_START_MS,
                ),
            ),
            assetsReady = paths.engineInstalled && paths.rootfsInstalled(distro),
            shizukuState = shizukuState(),
            probeSummary = probe?.let { "${it.level.name}:${it.hostId}:${it.code}" } ?: "NOT_RUN",
            engineVersions = mapOf(
                BundledAssets.ENGINE_NAME to BundledAssets.ENGINE_VERSION,
                "rootfs" to BundledAssets.ROOTFS_VERSION,
            ),
        )
    }

    /** 安装随包载荷；返回 null 表示就绪。 */
    fun prepare(): Failure? = installPayload()

    /** 宿主自检：应用沙箱优先，起不来再退到 Shizuku；结论缓存到进程结束。 */
    fun decideHost(force: Boolean = false): EngineProbe.Decision {
        probe?.let { if (!force) return it }
        synchronized(probeLock) {
            probe?.let { if (!force) return it }
            val decision = runProbe()
            probe = decision
            return decision
        }
    }

    private fun runProbe(): EngineProbe.Decision {
        installPayload()?.let {
            return EngineProbe.Decision(EngineProbe.Level.BLOCKED, "", it.code, it.message)
        }
        val sandboxOk = SandboxSpawner.available() && smoke(SandboxSpawner())
        val running = ShizukuBridge.running()
        val granted = ShizukuBridge.granted()
        var decision = EngineProbe.decide(sandboxOk, running, granted)
        if (preferShell && granted && decision.level == EngineProbe.Level.SANDBOX) {
            decision = EngineProbe.decide(sandboxSmokeOk = false, shizukuRunning = true, shizukuGranted = true)
        }
        return decision
    }

    private fun installPayload(): Failure? {
        val engine = installer.ensureEngine()
        if (engine is PayloadInstaller.Install.Failed) return Failure(engine.code, engine.message)
        val rootfs = installer.ensureRootfs(distro, repositoriesFor()) { stage, percent -> installProgress = stage to percent }
        installProgress = null
        if (rootfs is PayloadInstaller.Install.Failed) return Failure(rootfs.code, rootfs.message)
        return null
    }

    private fun smoke(spawner: ProcessSpawner): Boolean {
        val scratch = File(paths.cache, "probe").apply { mkdirs() }
        val tmpDir = paths.prootTmp.apply { mkdirs() }.absolutePath
        val env = ProotDomain.toEnvList(ProotDomain.sessionEnv() + ProotDomain.engineEnv(tmpDir))
        val result = ExecRunner(spawner).run(
            argv = EngineProbe.smokeArgv(paths.engine.absolutePath, paths.rootfs.absolutePath, "/"),
            env = env,
            cwd = scratch.absolutePath,
            timeoutSec = PROBE_TIMEOUT_SEC,
            maxOutputBytes = 64 * 1024,
        )
        return result.exitCode == 0
    }

    private fun shellService(): IShellService? = ShizukuBridge.ensureService(app)

    private fun hostFor(decision: EngineProbe.Decision): RuntimeHost = when (decision.level) {
        EngineProbe.Level.SANDBOX -> SandboxRuntimeHost(paths)
        EngineProbe.Level.SHELL -> {
            if (distro == Distro.UBUNTU) {
                throw IllegalStateException(
                    Diagnostic.of(
                        code = "E_DISTRO_HOST_UNSUPPORTED",
                        domain = RuntimeDomain.PROOT_USERLAND,
                        action = "当前设备只能通过 Shizuku 启动引擎，而 Shizuku 执行方式暂不支持 Ubuntu；请在设置里切回 Alpine",
                    ).machineHint,
                )
            }
            val service = shellService() ?: throw IllegalStateException(
                Diagnostic.of(
                    code = "E_SHIZUKU_NOT_GRANTED",
                    domain = RuntimeDomain.PROOT_USERLAND,
                    action = "Shizuku 用户服务不可用，请重新授权后重试",
                ).machineHint,
            )
            val code = service.prepare(
                app.applicationInfo.sourceDir,
                BundledAssets.ROOTFS_SHA256,
                installer.engineSha256(),
                ApkMirror.repositoriesFile(mirror),
            )
            if (code != ShellUserService.CODE_OK) {
                throw IllegalStateException(
                    Diagnostic.of(
                        code = if (code == ShellUserService.CODE_DENIED) "E_ARTIFACT_DIGEST" else "E_ASSET_FORMAT",
                        domain = RuntimeDomain.PROOT_USERLAND,
                        action = "Shell 宿主部署载荷失败（code=$code）",
                    ).machineHint,
                )
            }
            ShellRuntimeHost(service)
        }
        EngineProbe.Level.BLOCKED -> throw IllegalStateException(
            Diagnostic.of(decision.code, RuntimeDomain.PROOT_USERLAND, decision.humanMessage).machineHint,
        )
    }

    /**
     * @param keepWorkspaceOnClose 会话关闭后是否保留工作区目录。面板自用会话恒为 true —— 工作区里是
     *   用户导入的文件与编辑的脚本，不随界面关闭 / 旋转而消失；消费方会话沿用 [keepWorkspace] 设置。
     */
    fun openSession(
        spec: SessionSpec,
        driverPackage: String,
        driverSigner: String,
        sessionId: String,
        keepWorkspaceOnClose: Boolean = false,
    ): LinuxSessionImpl {
        // v3 契约族：经能力协商器裁决（域未实现 / 特性未提供 / 宿主 API 不足均给出带码人话），
        // 取代原先散落的两段硬编码判断；QEMU 沿用 v1 时代的错误码，消费方按码路由不受影响。
        val outcome = CapabilityNegotiator.negotiateForDomain(descriptor(), spec.preferredDomain, HOST_API, spec.requestedFeatures)
        if (outcome !is CapabilityNegotiator.Outcome.Full) {
            val rejected = outcome as? CapabilityNegotiator.Outcome.Rejected
            val code = when {
                rejected == null -> "E_FEATURE_UNSUPPORTED"
                spec.preferredDomain == RuntimeDomain.QEMU_VM && rejected.code == "E_DOMAIN_UNAVAILABLE" -> "E_VM_TCG_UNAVAILABLE"
                else -> rejected.code
            }
            val reason = rejected?.reason ?: "当前宿主 API 下无法为该执行域建立会话"
            throw IllegalStateException(
                Diagnostic.of(code = code, domain = spec.preferredDomain, action = reason).machineHint,
            )
        }
        if (!SESSION_ID_PATTERN.matches(sessionId)) throw IllegalArgumentException("sessionId 形态非法 → $sessionId")
        val host = hostFor(decideHost())
        sessions[sessionId]?.let { existing ->
            if (!existing.isClosed) {
                if (existing.driverPackage != driverPackage) {
                    throw IllegalStateException(
                        Diagnostic.of("E_GRANT_INVALID", null, "会话已被其他调用方打开").machineHint,
                    )
                }
                return existing
            }
            sessions.remove(sessionId)
        }
        val granted = LinkedHashSet<Feature>(SUPPORTED_FEATURES)
        if (!host.supportsPty) granted -= Feature.PTY
        val session = LinuxSessionImpl(
            id = sessionId,
            spec = spec,
            host = host,
            workspaceDir = host.prepareWorkspace(sessionId),
            driverPackage = driverPackage,
            driverSigner = driverSigner,
            grantedFeatures = granted,
            caller = { identities.current() },
            onClosed = {
                sessions.remove(sessionId)
                if (!keepWorkspace && !keepWorkspaceOnClose) host.releaseWorkspace(sessionId)
            },
        )
        sessions[sessionId] = session
        return session
    }

    /**
     * 面板自带终端 / 软件包 / 文件页共用的一条本地会话（以插件自己为 driver）。
     *
     * 会话 id 固定为 [LOCAL_SESSION_ID]：同一进程内重复打开直接复用既有会话，工作区目录
     * 也随之稳定（`work/<id>`），用户导入的文件在面板关闭、旋转、重开后仍在原处。
     * 此前每次都 `local-<随机串>`，再叠加「会话关闭即删工作区」，等于每次退出面板都清空文件。
     */
    fun openLocalSession(): LinuxSessionImpl {
        val driver = identities.ownDriver()
        return openSession(
            spec = SessionSpec(requestedFeatures = SUPPORTED_FEATURES),
            driverPackage = driver.first,
            driverSigner = driver.second,
            sessionId = LOCAL_SESSION_ID,
            keepWorkspaceOnClose = true,
        )
    }

    fun shutdown() {
        sessions.values.toList().forEach { it.shutdown("服务停止") }
        releaseWakeLock()
        ShizukuBridge.release()
    }

    /** 按开关持有 / 释放部分唤醒锁（只保持 CPU 运行，不点亮屏幕）。 */
    private fun applyWakeLock() {
        if (!keepAwake) {
            releaseWakeLock()
            return
        }
        val lock = wakeLock ?: app.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AbyssLinux:runtime")
            ?.apply { setReferenceCounted(false) }
            ?.also { wakeLock = it }
            ?: return
        if (!lock.isHeld) lock.acquire()
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wakeLock = null
    }

    /**
     * 以 Shizuku 的 shell 身份执行一条宿主命令并返回标准输出；Shizuku 未授权 / 服务连不上 /
     * 命令失败 → null。阻塞调用，须在工作线程执行。`settings`、`device_config` 这类系统开关
     * 只有 shell 身份能改，所以经这里执行。
     */
    fun runShellCommand(argv: List<String>, timeoutMs: Long = SHELL_COMMAND_TIMEOUT_MS): String? {
        val service = shellService() ?: return null
        val base = ShellUserService.SHELL_BASE
        runCatching { service.mkdir("$base/run") }
        val pipe = ParcelFileDescriptor.createPipe()
        val pid = service.run(
            argv.toTypedArray(),
            arrayOf("PATH=/system/bin"),
            "",
            "$base/run/pid-sys-${shellCommandCounter.incrementAndGet()}",
            ShellUserService.devNull(),
            pipe[1],
            ShellUserService.devNull(),
        )
        runCatching { pipe[1].close() }
        if (pid <= 0) {
            runCatching { pipe[0].close() }
            return null
        }
        val watchdog = Thread {
            runCatching {
                Thread.sleep(timeoutMs)
                service.kill(pid)
            }
        }.apply { isDaemon = true; start() }
        val output = runCatching {
            ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrDefault("")
        val code = runCatching { service.waitFor(pid) }.getOrDefault(-1)
        watchdog.interrupt()
        return if (code == 0) output else null
    }

    companion object {
        const val HOST_API = HostContractActions.RUNTIME_HOST_API

        /** 面板自用本地会话的固定 id（工作区 `work/<id>` 随之稳定，跨面板重开保留）。 */
        const val LOCAL_SESSION_ID = "local-panel"
        const val PROBE_TIMEOUT_SEC = 20

        /** 宿主命令（读 / 改系统开关）的超时：这些命令本身应瞬时返回。 */
        const val SHELL_COMMAND_TIMEOUT_MS: Long = 10_000L
        const val PROOT_COLD_START_MS = 8000

        /** 冷启动预期的单一事实源（收口 v1 时代 `20000 vs 180000` 的口径矛盾，DS §2.3）。 */
        const val QEMU_COLD_START_MS = 180_000
        const val UML_COLD_START_MS = 20_000
        val SUPPORTED_FEATURES: Set<Feature> = setOf(
            Feature.EXEC, Feature.PTY, Feature.FILE_IO, Feature.PKG_INSTALL, Feature.SERVICE_LIFECYCLE,
        )

        /** QEMU 域规格声明的特性（引擎尚未接入，仅用于描述与协商说明）。 */
        val QEMU_DECLARED_FEATURES: Set<Feature> = setOf(
            Feature.EXEC, Feature.PTY, Feature.FILE_IO, Feature.PKG_INSTALL, Feature.PORT_FORWARD,
            Feature.VNC, Feature.SNAPSHOT, Feature.RESIDENT_SESSION, Feature.REAL_KERNEL,
            Feature.PRIVATE_NETSTACK, Feature.SERVICE_LIFECYCLE,
        )

        /** UML 域规格声明的特性（LIN-006：真内核 + 独立网络栈，无快照）。 */
        val UML_DECLARED_FEATURES: Set<Feature> = setOf(
            Feature.EXEC, Feature.PTY, Feature.FILE_IO, Feature.PKG_INSTALL, Feature.PORT_FORWARD,
            Feature.RESIDENT_SESSION, Feature.REAL_KERNEL, Feature.PRIVATE_NETSTACK, Feature.SERVICE_LIFECYCLE,
        )

        private val GRANTED: ShizukuAuthState =
            ShizukuAuthState.entries.firstOrNull { it.id == "GRANTED" } ?: ShizukuAuthState.entries.last()

        @Volatile
        private var instance: RuntimeKernel? = null

        fun get(context: Context): RuntimeKernel = instance ?: synchronized(this) {
            instance ?: RuntimeKernel(context.applicationContext as Application).also { instance = it }
        }
    }
}
