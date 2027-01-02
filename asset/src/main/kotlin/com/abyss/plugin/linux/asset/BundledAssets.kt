package com.abyss.plugin.linux.asset

/**
 * 随 APK 分发的引擎与根文件系统清单。数值与 assets/index.json、tools/build_engine.sh
 * 同源；运行期只认整包 sha256，条目名按前缀定位（见 [resolveRootfsFileName]）。
 */
object BundledAssets {
    const val ENGINE_NAME = "proot"
    const val ENGINE_VERSION = "5.5.0"
    const val ENGINE_ASSET = "engine/$ENGINE_NAME"

    const val ROOTFS_ID = "alpine-minirootfs-3.22.8-aarch64"
    const val ROOTFS_VERSION = "3.22.8"
    const val ROOTFS_FILE = "$ROOTFS_ID.tar.gz"
    const val ROOTFS_ASSET = "rootfs/$ROOTFS_FILE"
    const val ROOTFS_SHA256 = "36091efacd083c1cf5a8c837272530bff4fc72db1fbfdef559f52de0d890bca4"

    /**
     * 同一根文件系统的**纯 tar** 形态摘要（官方 tar.gz 解压后的逐字节内容）。发布管线曾以
     * 未压缩 tar 入包（靠 APK 自身压缩），解包端两种形态都认，完整性各按各的摘要把关。
     */
    const val ROOTFS_TAR_SHA256 = "2ba6e0c6091bbf5f0d106ec673cfd4cd0fa5911f75f632ea149b3a81e4dad65d"

    /** 随包根文件系统可接受的整包摘要（gzip 与纯 tar 两种形态）。 */
    val ROOTFS_DIGESTS: Set<String> = setOf(ROOTFS_SHA256, ROOTFS_TAR_SHA256)
    const val ROOTFS_BYTES = 3_971_704L
    const val APK_BRANCH = ApkMirror.DEFAULT_BRANCH

    /**
     * AGP 打包时可能改写 assets 条目名（实测会剥掉末段 .gz），所以先用完整名，
     * 退而按"根文件系统 id 开头且含 tar"的唯一文件名定位。
     */
    fun resolveRootfsFileName(fileNames: List<String>): String? =
        fileNames.firstOrNull { it == ROOTFS_FILE }
            ?: fileNames.filter { it.startsWith(ROOTFS_ID) && it.contains("tar") }.minOrNull()
}
