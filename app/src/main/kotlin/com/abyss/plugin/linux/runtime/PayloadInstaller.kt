package com.abyss.plugin.linux.runtime

import android.content.Context
import com.abyss.plugin.linux.asset.BundledAssets
import com.abyss.plugin.linux.asset.Distro
import com.abyss.plugin.linux.asset.UbuntuBase
import com.abyss.plugin.linux.asset.TarExtractor
import com.abyss.plugin.linux.asset.VerifiedPayload
import com.abyss.plugin.linux.domain.proot.ProotDomain
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** 根文件系统标记文件的内容：发行版 + 镜像摘要，二者任一变化都视为需要重装。 */
private fun rootfsStampOf(distro: Distro): String = when (distro) {
    Distro.ALPINE -> "${distro.id}:${BundledAssets.ROOTFS_SHA256}"
    Distro.UBUNTU -> "${distro.id}:${UbuntuBase.SHA256}"
}

/** 软件源配置文件在容器内的路径。 */
private fun repositoriesPath(distro: Distro): String = when (distro) {
    Distro.ALPINE -> "etc/apk/repositories"
    Distro.UBUNTU -> "etc/apt/sources.list.d/ubuntu.sources"
}

/** 应用私有目录内的运行时布局（filesDir 下）。 */
internal class RuntimePaths(private val base: File) {
    val engine: File = File(base, "engine/proot")
    private val engineStamp: File = File(base, "engine/.installed")
    val rootfs: File = File(base, "${ProotDomain.ROOTFS_PARENT_DIR}/proot/rootfs")
    private val rootfsStamp: File = File(rootfs, ".abyss-rootfs")
    val work: File = File(base, "work")
    val cache: File = File(base, "cache")
    val prootTmp: File = File(cache, "proot-tmp")

    val engineInstalled: Boolean
        get() = engine.isFile && engine.canExecute() && engineStamp.isFile

    /** 根文件系统是否已是该发行版（标记文件记录发行版与镜像摘要）。 */
    fun rootfsInstalled(distro: Distro): Boolean {
        val stamp = if (rootfsStamp.isFile) rootfsStamp.readText().trim() else return false
        // 旧版标记只写摘要：对 Alpine 仍然认可，避免升级后无谓地重装一次
        return stamp == rootfsStampOf(distro) || (distro == Distro.ALPINE && stamp == BundledAssets.ROOTFS_SHA256)
    }

    /**
     * 重置：删除已解包的引擎、根文件系统、会话工作区与探测临时目录。
     * 下次启动由 [PayloadInstaller] 重新解包并逐字节校验；不动用户的面板设置。
     *
     * @param keepWorkspace 保留会话工作区（换发行版时用：用户导入与编辑的文件随新系统继续可用）
     */
    fun reset(keepWorkspace: Boolean = false) {
        val targets = mutableListOf(File(base, "engine"), File(base, ProotDomain.ROOTFS_PARENT_DIR), prootTmp)
        if (!keepWorkspace) targets += work
        targets.forEach { it.deleteRecursively() }
    }
}

/**
 * 安装引擎与根文件系统到应用私有目录：Alpine 随 APK 分发（解包前校验整包摘要）；Ubuntu 在首次使用时
 * 从镜像站下载基础镜像（支持断点续传，校验钉死的摘要后才解包）。
 */
internal class PayloadInstaller(private val context: Context, private val paths: RuntimePaths) {

    sealed class Install {
        data object Ready : Install()
        data class Failed(val code: String, val message: String) : Install()
    }

    fun ensureEngine(): Install {
        if (paths.engineInstalled) return Install.Ready
        return try {
            paths.engine.parentFile?.mkdirs()
            val staging = File(paths.engine.parentFile, "proot.new")
            context.assets.open(BundledAssets.ENGINE_ASSET).use { input ->
                staging.outputStream().use { input.copyTo(it, 64 * 1024) }
            }
            paths.engine.delete()
            if (!staging.renameTo(paths.engine)) {
                staging.delete()
                return Install.Failed("E_ASSET_FORMAT", "引擎落盘失败")
            }
            if (!paths.engine.setExecutable(true, false)) {
                // chmod 失败只说明存储权限异常；execve 被系统拦截（W^X / SELinux）由随后的沙箱自检如实报告。
                return Install.Failed("E_MOUNT_DENIED", "引擎文件无法标记为可执行（存储权限异常）")
            }
            File(paths.engine.parentFile, ".installed").writeText(BundledAssets.ENGINE_VERSION)
            Install.Ready
        } catch (e: Exception) {
            Install.Failed("E_ASSET_FORMAT", "引擎解包失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * 根文件系统安装：**先校验、后解包**。资产流先完整落到暂存文件并同步算整包 SHA-256
     * （[VerifiedPayload.stage]），命中钉死摘要后才从暂存文件解包 —— 未命中时解包根本不会开始。
     *
     * 此前是「边解包边算摘要」，解包后再对同一条资产流读尽补算：`TarExtractor` 已在 finally
     * 关闭级联流，Android 的 `AssetInputStream` 关闭后再 read 必抛 IOException，整包校验被
     * 吞成「根文件系统解包失败」—— 真机首装必败而 JVM 单测全绿（ByteArrayInputStream 的
     * close 是空操作）。回归测试见 `asset/.../VerifiedPayloadTest`。
     */
    fun ensureRootfs(
        distro: Distro,
        repositories: String,
        onProgress: (stage: String, percent: Int) -> Unit = { _, _ -> },
    ): Install {
        if (paths.rootfsInstalled(distro)) return Install.Ready
        onProgress(if (distro == Distro.ALPINE) "正在解包 Alpine" else "正在下载 Ubuntu 基础镜像", 0)
        val staging = File(paths.rootfs.parentFile, "rootfs.new-${System.currentTimeMillis()}")
        val stagedArchive = File(paths.cache, "rootfs-download.tar.gz")
        try {
            paths.rootfs.parentFile?.mkdirs()
            staging.deleteRecursively()
            if (!staging.mkdirs()) return Install.Failed("E_ASSET_FORMAT", "无法创建根文件系统暂存目录")
            if (distro == Distro.ALPINE) {
                val name = BundledAssets.resolveRootfsFileName(context.assets.list("rootfs").orEmpty().toList())
                    ?: return Install.Failed("E_ASSET_INDEX_BAD", "APK 内找不到根文件系统资产")
                val verified = context.assets.open("rootfs/$name").use { input ->
                    VerifiedPayload.stageAny(input, stagedArchive, BundledAssets.ROOTFS_DIGESTS) != null
                }
                if (!verified) {
                    stagedArchive.delete()
                    return Install.Failed("E_ASSET_WHOLE_HASH", "根文件系统整包哈希不符，已拒绝安装（APK 可能已损坏，请重装插件）")
                }
                onProgress("正在解包 Alpine", 50)
            } else {
                if (!downloadUbuntu(stagedArchive, onProgress)) {
                    return Install.Failed(
                        "E_ASSET_DOWNLOAD",
                        "Ubuntu 基础镜像下载失败：请检查网络后点「重试」（已下载的部分会保留并续传）",
                    )
                }
                onProgress("正在解包 Ubuntu", 96)
            }
            FileInputStream(stagedArchive).use { archive -> TarExtractor.extractAuto(archive, staging) }
            writeText(File(staging, repositoriesPath(distro)), repositories)
            val resolv = File(staging, "etc/resolv.conf")
            // Ubuntu 镜像里的 resolv.conf 是空文件，Alpine 没有；为空 / 不存在都写入公共解析器
            if (!resolv.exists() || resolv.length() == 0L) {
                writeText(resolv, RESOLV_CONF)
            }
            paths.rootfs.deleteRecursively()
            if (!staging.renameTo(paths.rootfs)) {
                return Install.Failed("E_ASSET_FORMAT", "根文件系统落盘失败")
            }
            File(paths.rootfs, ".abyss-rootfs").writeText(rootfsStampOf(distro))
            return Install.Ready
        } catch (e: TarExtractor.UnsafeEntryException) {
            return Install.Failed("E_ASSET_FORMAT", "根文件系统含越界条目：${e.message}")
        } catch (e: Exception) {
            return Install.Failed("E_ASSET_FORMAT", "根文件系统解包失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            staging.deleteRecursively()
            stagedArchive.delete()
        }
    }

    /** 镜像切换后改写已安装根文件系统的软件源（未安装时由安装流程写入）。 */
    fun applyRepositories(distro: Distro, repositories: String) {
        if (!paths.rootfs.isDirectory) return
        writeText(File(paths.rootfs, repositoriesPath(distro)), repositories)
    }

    /**
     * 下载 Ubuntu 基础镜像：按镜像站顺序尝试，断点续传（Range），下载完成校验钉死的 SHA-256。
     * 失败时保留已下载的部分，下次继续。
     */
    private fun downloadUbuntu(target: File, onProgress: (String, Int) -> Unit): Boolean {
        val partial = File(target.path + ".part")
        target.delete()
        for (url in UbuntuBase.downloadUrls()) {
            try {
                val have = if (partial.isFile) partial.length() else 0L
                val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                    if (have > 0) setRequestProperty("Range", "bytes=$have-")
                }
                val code = try {
                    connection.responseCode
                } catch (e: IOException) {
                    connection.disconnect()
                    continue
                }
                if (code == 416 && have > 0) {
                    // 本地的残留与服务器对不上：丢弃后从这台镜像重新下载
                    partial.delete()
                    connection.disconnect()
                    continue
                }
                if (code != 200 && code != 206) {
                    connection.disconnect()
                    continue
                }
                val append = code == 206 && have > 0
                if (!append) partial.delete()
                val remaining = connection.contentLengthLong
                val total = if (append) have + remaining else remaining
                var done = if (append) have else 0L
                connection.inputStream.use { input ->
                    FileOutputStream(partial, append).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            done += count
                            if (total > 0) onProgress("正在下载 Ubuntu 基础镜像", (done * 95 / total).toInt().coerceIn(0, 95))
                        }
                    }
                }
                connection.disconnect()
                if (VerifiedPayload.sha256Hex(partial) == UbuntuBase.SHA256) {
                    if (partial.renameTo(target)) return true
                } else {
                    partial.delete()
                }
            } catch (e: IOException) {
                // 换下一个镜像站；已下载的部分留给续传
            }
        }
        return false
    }

    /** 已安装引擎的 sha256；交给 Shell 宿主在部署后复核。 */
    fun engineSha256(): String = VerifiedPayload.sha256Hex(paths.engine)

    private fun writeText(target: File, text: String) {
        target.parentFile?.mkdirs() ?: return
        target.writeText(text)
    }

    companion object {
        /** 容器内的 DNS：Android 没有 /etc/resolv.conf，给一个公共解析器兜底。 */
        const val RESOLV_CONF = "nameserver 223.5.5.5\nnameserver 1.1.1.1\n"
    }
}
