package com.abyss.plugin.linux.runtime

import android.app.Application
import android.content.Context
import com.abyss.plugin.linux.asset.ApkMirror
import com.abyss.plugin.linux.asset.BundledAssets
import com.abyss.plugin.linux.domain.proot.ExecRunner
import com.abyss.plugin.linux.domain.proot.ProcessSpawner
import com.abyss.plugin.linux.domain.proot.ProotDomain
import com.abyss.plugin.linux.domain.proot.SandboxSpawner
import com.abyss.plugin.linux.probe.EngineProbe
import com.abyss.plugin.linux.runtime.api.Diagnostic
import com.abyss.plugin.linux.runtime.api.DomainInfo
import com.abyss.plugin.linux.runtime.api.Feature
import com.abyss.plugin.linux.runtime.api.RuntimeDomain
import com.abyss.plugin.linux.runtime.api.RuntimeInfo
import com.abyss.plugin.linux.runtime.api.SessionSpec
import com.abyss.plugin.linux.runtime.api.ShizukuAuthState
import com.abyss.plugin.linux.shizuku.IShellService
import com.abyss.plugin.linux.shizuku.ShellUserService
import com.abyss.plugin.linux.shizuku.ShizukuBridge
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 运行时内核：载荷安装 → 宿主自检 → 会话表。进程内单例，由前台服务与面板共用。
 */
internal class RuntimeKernel private constructor(private val app: Application) {

    val paths = RuntimePaths(app.filesDir)
    private val installer = PayloadInstaller(app, paths)
    val identities = CallerIdentities(app)
    private val sessions = ConcurrentHashMap<String, LinuxSessionImpl>()
    private val probeLock = Any()
    private var probe: EngineProbe.Decision? = null

    @Volatile
    var mirror: ApkMirror = ApkMirror.OFFICIAL
        // 镜像一旦变更就改写已安装根文件系统的 apk 源。原先的同名函数 setMirror 与属性 setter
        // 在 JVM 层签名相同（编译期冲突），因此把动作并入属性的 setter。
        set(value) {
            field = value
            installer.applyRepositories(ApkMirror.repositoriesFile(value))
        }

    /** 自检时优先使用 Shizuku（默认先试应用沙箱）。 */
    @Volatile
    var preferShell: Boolean = false

    /** 会话关闭后是否保留工作区文件。 */
    @Volatile
    var keepWorkspace: Boolean = false

    val pluginVersion: String by lazy {
        runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull() ?: "0.0.0"
    }

    class Failure(val code: String, val message: String)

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
            ),
            assetsReady = paths.engineInstalled && paths.rootfsInstalled,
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
        val rootfs = installer.ensureRootfs(ApkMirror.repositoriesFile(mirror))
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

    fun openSession(
        spec: SessionSpec,
        driverPackage: String,
        driverSigner: String,
        sessionId: String,
    ): LinuxSessionImpl {
        if (spec.preferredDomain != RuntimeDomain.PROOT_USERLAND) {
            throw IllegalStateException(
                Diagnostic.of(
                    code = "E_VM_TCG_UNAVAILABLE",
                    domain = spec.preferredDomain,
                    action = "QEMU 完整系统域尚未随本版本提供，请使用 PRoot 用户态域",
                ).machineHint,
            )
        }
        val unsupported = spec.requestedFeatures - SUPPORTED_FEATURES
        if (unsupported.isNotEmpty()) {
            throw IllegalStateException(
                Diagnostic.of(
                    code = "E_FEATURE_UNSUPPORTED",
                    domain = RuntimeDomain.PROOT_USERLAND,
                    action = "本版本不支持的特性：${unsupported.joinToString { it.id }}",
                ).machineHint,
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
                if (!keepWorkspace) host.releaseWorkspace(sessionId)
            },
        )
        sessions[sessionId] = session
        return session
    }

    /** 面板自带终端用：以插件自己为 driver，每次打开一个新会话。 */
    fun openLocalSession(): LinuxSessionImpl {
        val driver = identities.ownDriver()
        return openSession(
            spec = SessionSpec(requestedFeatures = SUPPORTED_FEATURES),
            driverPackage = driver.first,
            driverSigner = driver.second,
            sessionId = "local-" + UUID.randomUUID().toString().substring(0, 8),
        )
    }

    fun shutdown() {
        sessions.values.toList().forEach { it.shutdown("服务停止") }
        ShizukuBridge.release()
    }

    companion object {
        const val HOST_API = 2
        const val PROBE_TIMEOUT_SEC = 20
        const val PROOT_COLD_START_MS = 8000
        const val QEMU_COLD_START_MS = 20_000
        val SUPPORTED_FEATURES: Set<Feature> = setOf(Feature.EXEC, Feature.PTY, Feature.FILE_IO, Feature.PKG_INSTALL)

        private val GRANTED: ShizukuAuthState =
            ShizukuAuthState.entries.firstOrNull { it.id == "GRANTED" } ?: ShizukuAuthState.entries.last()

        @Volatile
        private var instance: RuntimeKernel? = null

        fun get(context: Context): RuntimeKernel = instance ?: synchronized(this) {
            instance ?: RuntimeKernel(context.applicationContext as Application).also { instance = it }
        }
    }
}
