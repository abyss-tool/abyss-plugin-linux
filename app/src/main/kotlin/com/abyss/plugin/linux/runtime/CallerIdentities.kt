package com.abyss.plugin.linux.runtime

import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Process
import com.abyss.plugin.linux.runtime.api.HostCallerTrust
import com.abyss.plugin.linux.session.CallerIdentity

/** 把 Binder 调用方的 uid 解析成可校验的身份（包名集合 + 签名摘要集合）。 */
internal class CallerIdentities(context: Context) {

    private val packageManager = context.packageManager
    private val ownPackage = context.packageName
    private val ownSigner: String by lazy { signerDigestsOf(ownPackage).firstOrNull().orEmpty() }

    fun current(): CallerIdentity = of(Binder.getCallingUid())

    fun of(uid: Int): CallerIdentity {
        val packages = runCatching { packageManager.getPackagesForUid(uid)?.toList().orEmpty() }.getOrDefault(emptyList())
        val signers = packages.flatMap { signerDigestsOf(it) }.toSet()
        return CallerIdentity(
            uid = uid,
            packages = packages,
            signerSha256 = signers,
            isLocal = uid == Process.myUid(),
        )
    }

    /** 本地面板（自带终端）以插件自己为 driver。 */
    fun ownDriver(): Pair<String, String> = ownPackage to ownSigner

    @Suppress("DEPRECATION")
    private fun signerDigestsOf(pkg: String): List<String> =
        runCatching {
            val info = packageManager.getPackageInfo(
                pkg,
                PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES,
            )
            val current = if (Build.VERSION.SDK_INT >= 28) {
                info.signingInfo?.apkContentsSigners?.map { it.toByteArray() }
            } else {
                null
            }
            val bytes = if (!current.isNullOrEmpty()) current else info.signatures?.map { it.toByteArray() }.orEmpty()
            bytes.map { HostCallerTrust.sha256Hex(it) }
        }.getOrDefault(emptyList())
}
