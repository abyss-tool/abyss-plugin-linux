package com.abyss.plugin.linux.runtime

import android.os.ParcelFileDescriptor
import com.abyss.plugin.linux.domain.proot.ProcessSpawner
import com.abyss.plugin.linux.domain.proot.ProotDomain
import com.abyss.plugin.linux.domain.proot.SandboxSpawner
import com.abyss.plugin.linux.session.WorkspaceGuard
import com.abyss.plugin.linux.shizuku.IShellService
import com.abyss.plugin.linux.shizuku.ShellSpawner
import com.abyss.plugin.linux.shizuku.ShellUserService
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * 执行宿主：会话在哪个身份、哪一份部署上运行。两类宿主对会话层暴露同一组能力，
 * 差别只在路径与文件读写方式。
 */
internal interface RuntimeHost {
    val id: String
    val spawner: ProcessSpawner
    val enginePath: String
    val rootfsPath: String
    val supportsPty: Boolean get() = spawner.supportsPty

    /** 建立会话工作区并返回其宿主路径（绑定到容器内 /workspace）。 */
    fun prepareWorkspace(sessionId: String): String
    fun releaseWorkspace(sessionId: String)
    fun writeFile(workspaceDir: String, relativePath: String, input: InputStream)
    fun readFile(workspaceDir: String, relativePath: String): ParcelFileDescriptor
    fun prootTmpDir(): String
}

internal val SESSION_ID_PATTERN: Regex = Regex("[A-Za-z0-9_-]{1,64}")

internal fun targetUnder(workspaceDir: String, relativePath: String): File =
    WorkspaceGuard(File(workspaceDir)).resolve(relativePath)

/** 应用沙箱宿主：引擎、根文件系统与工作区都在应用私有目录，文件直接读写。 */
internal class SandboxRuntimeHost(private val paths: RuntimePaths) : RuntimeHost {

    override val id: String = SandboxSpawner.ID
    override val spawner: ProcessSpawner = SandboxSpawner()
    override val enginePath: String = paths.engine.absolutePath
    override val rootfsPath: String = paths.rootfs.absolutePath

    override fun prepareWorkspace(sessionId: String): String {
        require(SESSION_ID_PATTERN.matches(sessionId)) { "sessionId 形态非法 → $sessionId" }
        return File(paths.work, sessionId).apply { mkdirs() }.absolutePath
    }

    override fun releaseWorkspace(sessionId: String) {
        if (SESSION_ID_PATTERN.matches(sessionId)) File(paths.work, sessionId).deleteRecursively()
    }

    override fun writeFile(workspaceDir: String, relativePath: String, input: InputStream) {
        val target = targetUnder(workspaceDir, relativePath)
        target.parentFile?.mkdirs()
        target.outputStream().use { input.copyTo(it, 64 * 1024) }
    }

    override fun readFile(workspaceDir: String, relativePath: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(targetUnder(workspaceDir, relativePath), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun prootTmpDir(): String = paths.prootTmp.apply { mkdirs() }.absolutePath
}

/** ADB shell 宿主：部署目录在 /data/local/tmp，文件读写都要经用户服务中转。 */
internal class ShellRuntimeHost(private val service: IShellService) : RuntimeHost {

    override val id: String = ShellSpawner.ID
    override val spawner: ProcessSpawner = ShellSpawner(service)
    override val enginePath: String = "${ShellUserService.SHELL_BASE}/engine/proot"
    override val rootfsPath: String = "${ShellUserService.SHELL_BASE}/rootfs"
    private val ioCounter = AtomicInteger()

    override fun prepareWorkspace(sessionId: String): String {
        require(SESSION_ID_PATTERN.matches(sessionId)) { "sessionId 形态非法 → $sessionId" }
        for (dir in listOf("run", "work", "tmp")) {
            service.mkdir("${ShellUserService.SHELL_BASE}/$dir")
        }
        val dir = "${ShellUserService.SHELL_BASE}/work/$sessionId"
        check(service.mkdir(dir) == ShellUserService.CODE_OK) { "[E_MOUNT_DENIED] 无法创建工作区" }
        return dir
    }

    override fun releaseWorkspace(sessionId: String) {
        if (SESSION_ID_PATTERN.matches(sessionId)) {
            service.remove("${ShellUserService.SHELL_BASE}/work/$sessionId")
        }
    }

    override fun writeFile(workspaceDir: String, relativePath: String, input: InputStream) {
        val target = targetUnder(workspaceDir, relativePath)
        target.parentFile?.let { service.mkdir(it.absolutePath) }
        // 目标路径作为参数传给 sh，不拼进命令文本。
        runPiped(listOf("sh", "-c", "cat > \"$0\"", target.absolutePath), stdin = input)
    }

    override fun readFile(workspaceDir: String, relativePath: String): ParcelFileDescriptor {
        val target = targetUnder(workspaceDir, relativePath)
        runPiped(listOf("sh", "-c", "test -f \"$0\"", target.absolutePath))
        val pipe = ParcelFileDescriptor.createPipe()
        val pid = service.run(
            arrayOf("cat", target.absolutePath),
            arrayOf("PATH=/system/bin"),
            "",
            nextPidFile(),
            ShellUserService.devNull(),
            pipe[1],
            ShellUserService.devNull(),
        )
        runCatching { pipe[1].close() }
        if (pid <= 0) {
            runCatching { pipe[0].close() }
            throw IllegalStateException("[E_RUNTIME_UNAVAILABLE] Shell 宿主派生失败")
        }
        return pipe[0]
    }

    override fun prootTmpDir(): String = "${ShellUserService.SHELL_BASE}/tmp"

    /** 跑一条短命令：stdin 来自 [stdin]，退出码非 0 即视为失败。 */
    private fun runPiped(argv: List<String>, stdin: InputStream? = null) {
        val pipe = ParcelFileDescriptor.createPipe()
        val pid = service.run(
            argv.toTypedArray(),
            arrayOf("PATH=/system/bin"),
            "",
            nextPidFile(),
            pipe[0],
            ShellUserService.devNull(),
            ShellUserService.devNull(),
        )
        runCatching { pipe[0].close() }
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { output ->
                stdin?.copyTo(output, 64 * 1024)
            }
        } catch (e: IOException) {
            // 对端提前退出时管道断开，下面的退出码会说明原因。
        }
        if (pid <= 0) throw IllegalStateException("[E_RUNTIME_UNAVAILABLE] Shell 宿主派生失败")
        val code = service.waitFor(pid)
        if (code != 0) {
            throw IllegalStateException("[E_FILE_NOT_FOUND] 文件操作失败（exit=$code）：${argv.last()}")
        }
    }

    private fun nextPidFile(): String =
        "${ShellUserService.SHELL_BASE}/run/pid-io-${ioCounter.incrementAndGet()}"
}
