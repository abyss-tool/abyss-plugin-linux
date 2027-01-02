package com.abyss.plugin.linux.runtime

import android.content.Context
import com.abyss.plugin.linux.asset.BundledAssets
import com.abyss.plugin.linux.asset.TarExtractor
import com.abyss.plugin.linux.asset.VerifiedPayload
import com.abyss.plugin.linux.domain.proot.ProotDomain
import java.io.File
import java.io.FileInputStream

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

    val rootfsInstalled: Boolean
        get() = rootfsStamp.isFile && rootfsStamp.readText().trim() == BundledAssets.ROOTFS_SHA256

    /**
     * 重置：删除已解包的引擎、根文件系统、会话工作区与探测临时目录。
     * 下次启动由 [PayloadInstaller] 重新解包并逐字节校验；不动用户的面板设置。
     */
    fun reset() {
        listOf(File(base, "engine"), File(base, ProotDomain.ROOTFS_PARENT_DIR), work, prootTmp).forEach {
            it.deleteRecursively()
        }
    }
}

/** 把随 APK 分发的引擎与根文件系统解到应用私有目录；根文件系统落盘前校验整包 sha256。 */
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
    fun ensureRootfs(repositories: String): Install {
        if (paths.rootfsInstalled) return Install.Ready
        val staging = File(paths.rootfs.parentFile, "rootfs.new-${System.currentTimeMillis()}")
        val stagedArchive = File(paths.cache, "rootfs-download.tar.gz")
        try {
            paths.rootfs.parentFile?.mkdirs()
            staging.deleteRecursively()
            if (!staging.mkdirs()) return Install.Failed("E_ASSET_FORMAT", "无法创建根文件系统暂存目录")
            val name = BundledAssets.resolveRootfsFileName(context.assets.list("rootfs").orEmpty().toList())
                ?: return Install.Failed("E_ASSET_INDEX_BAD", "APK 内找不到根文件系统资产")
            val verified = context.assets.open("rootfs/$name").use { input ->
                VerifiedPayload.stageAny(input, stagedArchive, BundledAssets.ROOTFS_DIGESTS) != null
            }
            if (!verified) {
                stagedArchive.delete()
                return Install.Failed("E_ASSET_WHOLE_HASH", "根文件系统整包哈希不符，已拒绝安装（APK 可能已损坏，请重装插件）")
            }
            FileInputStream(stagedArchive).use { archive -> TarExtractor.extractAuto(archive, staging) }
            writeText(File(staging, "etc/apk/repositories"), repositories)
            if (!File(staging, "etc/resolv.conf").exists()) {
                writeText(File(staging, "etc/resolv.conf"), RESOLV_CONF)
            }
            paths.rootfs.deleteRecursively()
            if (!staging.renameTo(paths.rootfs)) {
                return Install.Failed("E_ASSET_FORMAT", "根文件系统落盘失败")
            }
            File(paths.rootfs, ".abyss-rootfs").writeText(BundledAssets.ROOTFS_SHA256)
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

    /** 镜像切换后改写已安装根文件系统的 apk 源（未安装时由安装流程写入）。 */
    fun applyRepositories(repositories: String) {
        writeText(File(paths.rootfs, "etc/apk/repositories"), repositories)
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
