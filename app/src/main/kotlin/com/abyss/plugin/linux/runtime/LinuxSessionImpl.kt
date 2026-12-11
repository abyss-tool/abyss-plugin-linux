package com.abyss.plugin.linux.runtime

import android.os.ParcelFileDescriptor
import android.os.RemoteCallbackList
import com.abyss.plugin.linux.domain.proot.ExecRunner
import com.abyss.plugin.linux.domain.proot.OutputSink
import com.abyss.plugin.linux.domain.proot.ProotDomain
import com.abyss.plugin.linux.domain.proot.PtyProcess
import com.abyss.plugin.linux.runtime.api.Diagnostic
import com.abyss.plugin.linux.runtime.api.ExecResult
import com.abyss.plugin.linux.runtime.api.PtyHandle
import com.abyss.plugin.linux.runtime.api.Feature
import com.abyss.plugin.linux.runtime.api.RuntimeDomain
import com.abyss.plugin.linux.runtime.api.RuntimeSession
import com.abyss.plugin.linux.runtime.api.SessionSpec
import com.abyss.plugin.linux.runtime.api.SessionState
import com.abyss.plugin.linux.session.CallerIdentity
import com.abyss.plugin.linux.session.GrantCheck
import com.abyss.plugin.linux.session.GrantVerifier
import com.abyss.plugin.linux.session.SessionGate
import com.abyss.plugin.linux.session.SessionPins
import com.abyss.plugin.linux.session.WorkspaceGuard
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * 一个 Linux 会话的 Binder 实现。不变式：
 *  - 每个方法都重新校验 grant 与调用方身份（driver / 宿主 / 本进程）；
 *  - exec 串行，第二个并发请求返回 E_CONCURRENT_LIMIT；
 *  - READY ⇄ BUSY ⇄ CLOSED 状态变化经回调如实通知；
 *  - 关闭时整组终止 PTY 进程并回收工作区。
 */
internal class LinuxSessionImpl(
    val id: String,
    private val spec: SessionSpec,
    private val host: RuntimeHost,
    private val workspaceDir: String,
    val driverPackage: String,
    driverSigner: String,
    private val grantedFeatures: Set<Feature>,
    private val caller: () -> CallerIdentity,
    private val onClosed: () -> Unit,
) : ILinuxSession.Stub() {

    private class PtyEntry(val process: PtyProcess, val master: ParcelFileDescriptor)

    private val pins = SessionPins(sessionId = id, driverPackage = driverPackage, driverSignerSha256 = driverSigner)
    private val state = AtomicReference<SessionState>(SessionState.READY)
    private val busy = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val createdAt = System.currentTimeMillis()
    private val callbacks = RemoteCallbackList<ILinuxSessionCallback>()
    private val ptys = ConcurrentHashMap<String, PtyEntry>()

    val isClosed: Boolean get() = closed.get()

    override fun getState(): RuntimeSessionData = snapshot().toData()

    override fun exec(cmd: ExecCommandData?, grant: SessionGrantData?, sink: IOutputSink?): ExecResultData {
        val command = cmd?.toModel() ?: throw IllegalArgumentException("cmd 不得为空")
        authorize(grant, Feature.EXEC)
        requireState(SessionGate.Op.EXEC)
        if (!busy.compareAndSet(false, true)) {
            throw IllegalStateException(
                Diagnostic.of("E_CONCURRENT_LIMIT", RuntimeDomain.PROOT_USERLAND, "同一会话同时只允许一个 exec").machineHint,
            )
        }
        setState(SessionState.BUSY)
        try {
            val relative = command.workdirRelative.ifBlank { command.cwd }
            val argv = ProotDomain.launchArgv(
                enginePath = host.enginePath,
                rootfsPath = host.rootfsPath,
                cwd = guestCwd(relative),
                binds = listOf(ProotDomain.Bind(workspaceDir, WORKSPACE_GUEST, readOnly = false)),
                command = command.argv,
            )
            val env = ProotDomain.toEnvList(
                ProotDomain.sessionEnv(spec.env + command.env) + ProotDomain.engineEnv(host.prootTmpDir()),
            )
            val adapter = if (sink == null) {
                null
            } else {
                object : OutputSink {
                    override fun onChunk(chunk: ByteArray, isError: Boolean) {
                        runCatching { sink.onChunk(chunk, isError) }
                    }
                }
            }
            val result = ExecRunner(host.spawner).run(
                argv = argv,
                env = env,
                cwd = workspaceDir,
                timeoutSec = command.timeoutSec,
                maxOutputBytes = spec.limits.maxOutputBytes.toLong(),
                sink = adapter,
            )
            return ExecResult(
                exitCode = result.exitCode,
                truncated = result.truncated,
                stdoutDigest = result.stdoutDigest,
                stderrSummary = if (result.spawnFailed) "派生失败：${result.spawnError}" else result.stderrSummary,
                durationMs = result.durationMs,
                stage = command.stage,
                signal = result.signal,
            ).toData()
        } finally {
            setState(if (closed.get()) SessionState.CLOSED else SessionState.READY)
            busy.set(false)
        }
    }

    override fun openPtyFd(cols: Int, rows: Int, grant: SessionGrantData?): PtyHandleData {
        authorize(grant, Feature.PTY)
        requireState(SessionGate.Op.PTY)
        if (!host.supportsPty) {
            throw IllegalStateException(
                Diagnostic.of("E_PTY_UNSUPPORTED", RuntimeDomain.PROOT_USERLAND, "当前执行宿主不支持交互终端").machineHint,
            )
        }
        if (closed.get()) throw IllegalStateException("[E_SESSION_CLOSED] 会话已关闭")
        val argv = ProotDomain.launchArgv(
            enginePath = host.enginePath,
            rootfsPath = host.rootfsPath,
            cwd = WORKSPACE_GUEST,
            binds = listOf(ProotDomain.Bind(workspaceDir, WORKSPACE_GUEST, readOnly = false)),
            command = listOf("/bin/sh"),
        )
        val env = ProotDomain.toEnvList(
            ProotDomain.sessionEnv(
                mapOf(
                    "TERM" to "xterm-256color",
                    "PS1" to "\\$ ",
                ),
            ) + ProotDomain.engineEnv(host.prootTmpDir()),
        )
        val process = host.spawner.spawnPty(argv, env, workspaceDir, cols, rows)
        val ptyId = process.pid.toString()
        ptys[ptyId] = PtyEntry(process, process.master)
        // v2 修订：ptyId 随主端 PFD 一并回传 —— 消费方凭它才能调 resizePty / closePty
        //（此前只回 PFD，窗口尺寸打开后无法调整，终端页已知缺口）。
        return PtyHandle(ptyId, cols, rows).toData(master = process.master)
    }

    override fun resizePty(ptyId: String?, cols: Int, rows: Int, grant: SessionGrantData?) {
        authorize(grant, Feature.PTY)
        val entry = ptys[ptyId ?: ""] ?: throw IllegalStateException("[E_SESSION_CLOSED] 终端已关闭")
        host.spawner.resizePty(entry.master.fd, cols, rows)
    }

    override fun closePty(ptyId: String?, grant: SessionGrantData?) {
        authorize(grant, Feature.PTY)
        closePtyEntry(ptyId ?: "")
    }

    override fun writeFile(relativePath: String?, pfd: ParcelFileDescriptor?, grant: SessionGrantData?) {
        authorize(grant, Feature.FILE_IO)
        if (relativePath == null || pfd == null) throw IllegalArgumentException("[E_PATH_TRAVERSAL] 路径与文件不得为空")
        host.writeFile(workspaceDir, relativePath, ParcelFileDescriptor.AutoCloseInputStream(pfd))
    }

    override fun readFile(relativePath: String?, grant: SessionGrantData?): ParcelFileDescriptor {
        authorize(grant, Feature.FILE_IO)
        val path = relativePath ?: throw IllegalArgumentException("[E_PATH_TRAVERSAL] 路径不得为空")
        return host.readFile(workspaceDir, path)
    }

    override fun registerCallback(cb: ILinuxSessionCallback?) {
        cb?.let { callbacks.register(it) }
    }

    override fun close(reason: String?, grant: SessionGrantData?) {
        authorizeGrant(grant)
        shutdown(reason ?: "closed")
    }

    /** 幂等关闭：先终止进程组，再通知回调与内核回收工作区。 */
    fun shutdown(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        setState(SessionState.CLOSING)
        ptys.keys.toList().forEach { closePtyEntry(it) }
        setState(SessionState.CLOSED)
        // beginBroadcast() 返回本次广播的回调个数；没有注册回调时不进入广播。
        if (callbacks.beginBroadcast() > 0) {
            try {
                val count = callbacks.registeredCallbackCount
                for (index in 0 until count) {
                    runCatching { callbacks.getBroadcastItem(index).onClosed(reason) }
                }
            } finally {
                callbacks.finishBroadcast()
            }
        }
        onClosed()
    }

    private fun closePtyEntry(ptyId: String) {
        val entry = ptys.remove(ptyId) ?: return
        runCatching { host.spawner.killGroup(entry.process.pgid) }
        // 读线程要等从端关闭后才会从 read 返回，master 延后回收；同一 PFD 重复 close 是空操作。
        thread(name = "abyss-pty-reap", isDaemon = true) {
            Thread.sleep(PTY_REAP_DELAY_MS)
            runCatching { entry.master.close() }
        }
    }

    /** 状态门禁：拒绝时回执带错误码前缀，宿主可按码路由。 */
    private fun requireState(op: SessionGate.Op) {
        SessionGate.check(state.get(), op)?.let { code ->
            throw IllegalStateException(
                Diagnostic.of(code, RuntimeDomain.PROOT_USERLAND, "当前会话状态不允许 ${op.id}").machineHint,
            )
        }
    }

    private fun authorize(grant: SessionGrantData?, feature: Feature) {
        if (feature !in grantedFeatures) {
            throw IllegalStateException(
                Diagnostic.of("E_FEATURE_UNSUPPORTED", RuntimeDomain.PROOT_USERLAND, "本会话未授予特性 ${feature.id}").machineHint,
            )
        }
        authorizeGrant(grant)
    }

    /** 本进程可不带 grant；其余调用方必须携带与本会话匹配的有效 grant。 */
    private fun authorizeGrant(grant: SessionGrantData?) {
        val who = caller()
        if (who.isLocal && grant == null) return
        val model = try {
            grant?.toModel()
        } catch (e: IllegalArgumentException) {
            null
        } ?: throw SecurityException("[E_GRANT_INVALID] 会话方法必须携带宿主签发的有效 grant")
        when (val check = GrantVerifier.checkSession(model, pins, who, System.currentTimeMillis())) {
            is GrantCheck.Denied -> throw SecurityException("[${check.code}] ${check.reason}")
            GrantCheck.Allowed -> Unit
        }
    }

    /** 容器内工作目录：空 → /workspace；相对路径先在工作区落成目录。 */
    private fun guestCwd(relative: String): String {
        if (relative.isBlank()) return WORKSPACE_GUEST
        WorkspaceGuard(File(workspaceDir)).resolve(relative).mkdirs()
        return WORKSPACE_GUEST + "/" + relative.trim('/').replace(File.separatorChar, '/')
    }

    private fun snapshot(): RuntimeSession = RuntimeSession(
        id = id,
        domain = RuntimeDomain.PROOT_USERLAND,
        state = state.get(),
        spec = spec,
        createdAt = createdAt,
        refCount = 1,
        grantedFeatures = grantedFeatures,
    )

    private fun setState(next: SessionState) {
        state.set(next)
        // beginBroadcast() 返回本次广播的回调个数；没有注册回调时不进入广播。
        if (callbacks.beginBroadcast() > 0) {
            try {
                val count = callbacks.registeredCallbackCount
                for (index in 0 until count) {
                    runCatching { callbacks.getBroadcastItem(index).onStateChanged(snapshot().toData()) }
                }
            } finally {
                callbacks.finishBroadcast()
            }
        }
    }

    companion object {
        const val WORKSPACE_GUEST = "/workspace"
        const val PTY_REAP_DELAY_MS = 3_000L
    }
}
