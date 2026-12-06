package com.abyss.plugin.linux.runtime

import android.os.IBinder
import com.abyss.plugin.linux.asset.BundledAssets
import com.abyss.plugin.linux.runtime.api.Diagnostic
import com.abyss.plugin.linux.runtime.api.RuntimeDomain
import com.abyss.plugin.linux.session.GrantCheck
import com.abyss.plugin.linux.session.GrantVerifier

/**
 * 宿主可见的运行时入口。openSession 只对深渊工具主壳与本进程开放（门 1），
 * 且必须携带宿主签发的有效 grant（门 2）；grant 的 callerPackage 即会话的 driver。
 */
internal class LinuxRuntimeBinder(
    private val kernel: RuntimeKernel,
    private val guard: HostCallerGuard,
) : ILinuxRuntime.Stub() {

    override fun getRuntimeInfo(): RuntimeInfoData = kernel.snapshot().toData()

    override fun openSession(spec: SessionSpecData?, grant: SessionGrantData?): IBinder {
        guard.requireTrustedCaller()
        val caller = kernel.identities.current()
        when (val entry = GrantVerifier.checkRuntimeEntry(caller)) {
            is GrantCheck.Denied -> throw SecurityException("[${entry.code}] ${entry.reason}")
            GrantCheck.Allowed -> Unit
        }
        val sessionSpec = spec?.toModel() ?: throw IllegalArgumentException("[E_CAPABILITY_MISMATCH] spec 不得为空")
        val sessionGrant = grant?.toModel() ?: throw SecurityException("[E_GRANT_INVALID] openSession 必须携带宿主签发的 grant")
        when (val check = GrantVerifier.checkOpen(sessionGrant, System.currentTimeMillis())) {
            is GrantCheck.Denied -> throw SecurityException("[${check.code}] ${check.reason}")
            GrantCheck.Allowed -> Unit
        }
        val requestedRootfs = sessionSpec.rootfsId
        if (!requestedRootfs.isNullOrBlank() && requestedRootfs != BundledAssets.ROOTFS_ID) {
            throw IllegalStateException(
                Diagnostic.of(
                    code = "E_DEP_VERSION",
                    domain = RuntimeDomain.PROOT_USERLAND,
                    action = "请求的根文件系统 $requestedRootfs 与随包版本不一致",
                ).machineHint,
            )
        }
        return kernel.openSession(
            spec = sessionSpec,
            driverPackage = sessionGrant.callerPackage,
            driverSigner = sessionGrant.callerSignerSha256,
            sessionId = sessionGrant.sessionId,
        )
    }

    override fun ping(): Int = PING

    companion object {
        const val PING: Int = 0x4C58_3032
    }
}
