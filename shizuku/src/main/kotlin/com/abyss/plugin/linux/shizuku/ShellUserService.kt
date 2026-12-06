package com.abyss.plugin.linux.shizuku

import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import com.abyss.plugin.linux.asset.BundledAssets
import com.abyss.plugin.linux.asset.TarExtractor
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import kotlin.concurrent.thread

/**
 * Shizuku 用户服务实现：进程由 Shizuku 服务端以 app_process 拉起并加载本 APK，
 * 身份为 ADB shell（uid 2000）。这里不做任何授权判断 —— 能拿到本 Binder 的
 * 调用方已经过 Shizuku 的权限校验；路径边界是唯一需要自己守住的东西。
 */
class ShellUserService : IShellService.Stub() {

    private val processes = ConcurrentHashMap<Int, java.lang.Process>()

    override fun prepare(
        apkPath: String,
        rootfsSha256: String,
        engineSha256: String,
        repositories: String,
    ): Int = try {
        deploy(apkPath, rootfsSha256, engineSha256, repositories)
        CODE_OK
    } catch (e: SecurityException) {
        CODE_DENIED
    } catch (e: Exception) {
        CODE_FAILED
    }

    override fun run(
        argv: Array<String>,
        env: Array<String>,
        cwd: String,
        pidFile: String,
        stdin: ParcelFileDescriptor,
        stdout: ParcelFileDescriptor,
        stderr: ParcelFileDescriptor,
    ): Int {
        if (argv.isEmpty() || !isInsideBase(pidFile)) return ERR_SPAWN
        // shell 只负责登记进程组首进程的 pid，随后 exec 目标程序 —— 不拼接任何命令文本。
        val command = ArrayList<String>(argv.size + 5)
        command += listOf("setsid", "sh", "-c", "echo \$\$ > \"\$0\"; exec \"\$@\"", pidFile)
        command += argv
        val builder = ProcessBuilder(command)
        builder.environment().clear()
        env.forEach { line ->
            val split = line.indexOf('=')
            if (split > 0) builder.environment()[line.substring(0, split)] = line.substring(split + 1)
        }
        if (cwd.isNotEmpty() && isInsideBase(cwd)) builder.directory(File(cwd))
        val process = try {
            builder.start()
        } catch (e: IOException) {
            return ERR_SPAWN
        }
        val pid = awaitPid(process, File(pidFile)) ?: return ERR_SPAWN
        processes[pid] = process
        thread(name = "abyss-shell-stdin", isDaemon = true) {
            runCatching {
                ParcelFileDescriptor.AutoCloseInputStream(stdin).use { input ->
                    process.outputStream.use { input.copyTo(it, 64 * 1024) }
                }
            }
        }
        thread(name = "abyss-shell-stdout", isDaemon = true) {
            runCatching {
                process.inputStream.use { output ->
                    ParcelFileDescriptor.AutoCloseOutputStream(stdout).use { output.copyTo(it, 64 * 1024) }
                }
            }
        }
        thread(name = "abyss-shell-stderr", isDaemon = true) {
            runCatching {
                process.errorStream.use { output ->
                    ParcelFileDescriptor.AutoCloseOutputStream(stderr).use { output.copyTo(it, 64 * 1024) }
                }
            }
        }
        return pid
    }

    override fun waitFor(pid: Int): Int {
        val process = processes[pid] ?: return -1
        val code = try {
            process.waitFor()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return -1
        }
        processes.remove(pid)
        return code
    }

    override fun kill(pid: Int) {
        processes.remove(pid)?.let { process ->
            runCatching { Os.kill(-pid, OsConstants.SIGKILL) }
            runCatching { process.destroy() }
        }
    }

    override fun mkdir(path: String): Int {
        if (!isInsideBase(path)) return CODE_DENIED
        val dir = File(path)
        return if (dir.isDirectory || dir.mkdirs()) CODE_OK else CODE_FAILED
    }

    override fun remove(path: String): Int {
        if (!isInsideBase(path)) return CODE_DENIED
        val target = File(path)
        return if (!target.exists() || target.deleteRecursively()) CODE_OK else CODE_FAILED
    }

    /** Shizuku 回收本服务时调用：先带走所有子进程，再结束自己。 */
    override fun destroy() {
        processes.keys.toList().forEach { pid -> runCatching { Os.kill(-pid, OsConstants.SIGKILL) } }
        processes.clear()
        Process.killProcess(Process.myPid())
        System.exit(0)
    }

    private fun awaitPid(process: java.lang.Process, pidFile: File): Int? {
        val deadline = System.currentTimeMillis() + PID_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val pid = runCatching { pidFile.readText().trim().toIntOrNull() }.getOrNull()
            if (pid != null && pid > 0) return pid
            val exited = runCatching { process.exitValue() }.isSuccess
            if (exited) return null
            try {
                Thread.sleep(10)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return null
    }

    private fun deploy(apkPath: String, rootfsSha256: String, engineSha256: String, repositories: String) {
        val base = File(SHELL_BASE)
        val engineDir = File(base, "engine")
        val engine = File(engineDir, BundledAssets.ENGINE_NAME)
        val rootfs = File(base, "rootfs")
        val stamp = File(base, "deploy.stamp")
        val stampText = "$engineSha256:$rootfsSha256"
        if (stamp.isFile && stamp.readText() == stampText && engine.canExecute() && File(rootfs, "bin/sh").exists()) {
            return
        }
        if (!base.isDirectory && !base.mkdirs()) throw IOException("无法创建 $SHELL_BASE")
        if (!engineDir.isDirectory && !engineDir.mkdirs()) throw IOException("无法创建引擎目录")
        ZipFile(apkPath).use { zip ->
            val engineEntry = zip.getEntry("assets/${BundledAssets.ENGINE_ASSET}")
                ?: throw IOException("APK 内缺少引擎资产")
            val engineTmp = File(engineDir, "proot.new")
            copyEntry(zip, engineEntry, engineTmp)
            if (sha256(engineTmp) != engineSha256) {
                engineTmp.delete()
                throw SecurityException("引擎哈希不符")
            }
            if (!engineTmp.renameTo(engine)) {
                engineTmp.delete()
                throw IOException("引擎落盘失败")
            }
            engine.setExecutable(true, false)

            val rootfsName = BundledAssets.resolveRootfsFileName(rootfsEntryNames(zip))
                ?: throw IOException("APK 内缺少根文件系统资产")
            val rootfsEntry = zip.getEntry("assets/rootfs/$rootfsName") ?: throw IOException("APK 内缺少根文件系统资产")
            val staging = File(base, "rootfs.new")
            staging.deleteRecursively()
            if (!staging.mkdirs()) throw IOException("无法创建根文件系统暂存目录")
            val digest = MessageDigest.getInstance("SHA-256")
            zip.getInputStream(rootfsEntry).use { input ->
                TarExtractor.extractGzip(DigestInputStream(input, digest), staging)
            }
            if (digest.digest().joinToString("") { "%02x".format(it) } != rootfsSha256) {
                staging.deleteRecursively()
                throw SecurityException("根文件系统整包哈希不符")
            }
            writeText(File(staging, "etc/apk/repositories"), repositories)
            if (!File(staging, "etc/resolv.conf").exists()) {
                writeText(File(staging, "etc/resolv.conf"), RESOLV_CONF)
            }
            rootfs.deleteRecursively()
            if (!staging.renameTo(rootfs)) throw IOException("根文件系统落盘失败")
        }
        stamp.writeText(stampText)
    }

    private fun rootfsEntryNames(zip: ZipFile): List<String> =
        zip.entries().asSequence()
            .map { it.name }
            .filter { it.startsWith("assets/rootfs/") && !it.endsWith("/") }
            .map { it.removePrefix("assets/rootfs/") }
            .toList()

    private fun copyEntry(zip: ZipFile, entry: java.util.zip.ZipEntry, target: File) {
        zip.getInputStream(entry).use { input ->
            target.outputStream().use { input.copyTo(it, 64 * 1024) }
        }
    }

    private fun writeText(target: File, text: String) {
        target.parentFile?.mkdirs()
        target.writeText(text)
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** 只接受部署目录内部的路径（canonical 之后判断，符号链接绕不过去）。 */
    private fun isInsideBase(path: String): Boolean {
        if (path.isEmpty()) return false
        val canonical = runCatching { File(path).canonicalPath }.getOrDefault("") 
        return canonical.startsWith("$SHELL_BASE/")
    }

    companion object {
        const val SHELL_BASE = "/data/local/tmp/abyss-linux"
        const val CODE_OK = 0
        const val CODE_FAILED = 1
        const val CODE_DENIED = 2
        const val ERR_SPAWN = -1
        const val PID_TIMEOUT_MS = 3_000L
        const val RESOLV_CONF = "nameserver 223.5.5.5\nnameserver 1.1.1.1\n"

        /** 未使用的管道端统一接到 /dev/null，AIDL 参数因此可以保持非空。 */
        fun devNull(): ParcelFileDescriptor =
            ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_READ_WRITE)
    }
}
