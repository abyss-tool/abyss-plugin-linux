package com.abyss.plugin.linux.asset

/**
 * 可选的 Linux 发行版。Alpine 随安装包分发（约 4 MB，apk 管理软件）；Ubuntu 24.04 LTS 在首次
 * 使用时从镜像站下载基础镜像（约 30 MB，apt 管理软件）。两者都跑在同一个 PRoot 引擎上。
 */
enum class Distro(val id: String, val label: String, val pkgTool: String, val blurb: String) {
    ALPINE("alpine", "Alpine 3.22", "apk", "精简，随安装包分发、无需下载；用 apk 管理软件，适合终端工具与脚本"),
    UBUNTU("ubuntu", "Ubuntu 24.04 LTS", "apt", "完整的 Debian 系环境，软件包最全；首次使用需下载约 30 MB 基础镜像，用 apt 管理软件");

    companion object {
        fun fromId(id: String?): Distro = entries.firstOrNull { it.id == id } ?: ALPINE
    }
}

/** Ubuntu arm64 的 apt 镜像（arm64 的包在 ubuntu-ports 仓库，不在 archive）。 */
enum class UbuntuMirror(val id: String, val label: String, val baseUrl: String) {
    ALIYUN("aliyun", "阿里云", "http://mirrors.aliyun.com/ubuntu-ports/"),
    USTC("ustc", "中科大", "http://mirrors.ustc.edu.cn/ubuntu-ports/"),
    TUNA("tuna", "清华 TUNA", "http://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports/"),
    OFFICIAL("official", "官方源", "http://ports.ubuntu.com/ubuntu-ports/");

    companion object {
        fun fromId(id: String?): UbuntuMirror = entries.firstOrNull { it.id == id } ?: ALIYUN

        /** 与 apk 镜像源同一个选择习惯：用户在面板里选的镜像同时作用于两个发行版。 */
        fun forApkMirror(mirror: ApkMirror): UbuntuMirror = when (mirror) {
            ApkMirror.TUNA -> TUNA
            ApkMirror.USTC -> USTC
            ApkMirror.ALIYUN -> ALIYUN
            ApkMirror.OFFICIAL -> OFFICIAL
        }
    }
}

/**
 * Ubuntu 24.04 LTS 基础镜像（ubuntu-base）：文件名与摘要钉死，按镜像站顺序尝试。
 *
 * 为什么用 http 源：ubuntu-base 镜像里没有 CA 证书，首次 `apt-get update` 走 https 会报
 * 「证书不受信任」。apt 会用镜像的 GPG 签名校验索引，http 传输不降低完整性。
 */
object UbuntuBase {
    const val FILE: String = "ubuntu-base-24.04.5-base-arm64.tar.gz"
    const val SHA256: String = "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2"
    const val DOWNLOAD_BYTES: Long = 30_028_293L

    fun downloadUrls(): List<String> = listOf(
        "https://mirrors.aliyun.com/ubuntu-cdimage/ubuntu-base/releases/24.04/release/",
        "https://mirrors.nju.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/",
        "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/",
    ).map { it + FILE }

    /** apt 的 deb822 源配置（Ubuntu 24.04 起用 /etc/apt/sources.list.d/ubuntu.sources）。 */
    fun sources(mirror: UbuntuMirror): String =
        "Types: deb\n" +
            "URIs: ${mirror.baseUrl}\n" +
            "Suites: noble noble-updates noble-security\n" +
            "Components: main universe\n" +
            "Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n"
}

/** 按发行版拼出的软件包管理命令（全部是 argv，不经 shell）。 */
object PkgCommands {
    class Set(
        val env: Map<String, String>,
        val search: (String) -> List<String>,
        val listInstalled: List<String>,
        val update: List<String>,
        val upgrade: List<String>,
        val install: (List<String>) -> List<String>,
        val remove: (List<String>) -> List<String>,
        /** 输出「已安装的包名」行；用于判定套件是否完整安装。 */
        val checkInstalled: (List<String>) -> List<String>,
    )

    fun of(distro: Distro): Set = when (distro) {
        Distro.ALPINE -> Set(
            env = emptyMap(),
            search = { term -> listOf("apk", "search", "-v", "--no-progress", term) },
            listInstalled = listOf("apk", "info", "-v"),
            update = listOf("apk", "update", "--no-progress"),
            upgrade = listOf("apk", "upgrade", "--no-progress"),
            install = { names -> listOf("apk", "add", "--no-progress") + names },
            remove = { names -> listOf("apk", "del", "--no-progress") + names },
            checkInstalled = { names -> listOf("apk", "info", "-e") + names },
        )
        Distro.UBUNTU -> Set(
            env = mapOf("DEBIAN_FRONTEND" to "noninteractive"),
            search = { term -> listOf("apt-cache", "search", "--names-and-description", term) },
            listInstalled = listOf("dpkg-query", "-W", "-f=\${Package}\t\${Version}\t\${binary:Summary}\n"),
            update = listOf("apt-get", "update"),
            upgrade = listOf("apt-get", "upgrade", "-y", "--no-install-recommends"),
            install = { names -> listOf("apt-get", "install", "-y", "--no-install-recommends") + names },
            remove = { names -> listOf("apt-get", "remove", "-y") + names },
            checkInstalled = { names -> listOf("dpkg-query", "-W", "-f=\${Package} \${Status}\n") + names },
        )
    }
}

/** 解析两种包管理器的输出（纯函数，便于单测）。 */
object PkgOutput {

    class Row(val name: String, val version: String, val description: String)

    /**
     * 搜索结果：apk 是 `name-version` 每行一个；apt-cache 是 `name - 描述`（不含版本号）。
     * 认不出的行跳过。
     */
    fun parseSearch(output: String, distro: Distro): List<Row> =
        output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull { line ->
            when (distro) {
                Distro.ALPINE -> splitNameVersion(line)?.let { Row(it.first, it.second, "") }
                Distro.UBUNTU -> {
                    val sep = line.indexOf(" - ")
                    val name = if (sep > 0) line.substring(0, sep) else line.substringBefore(' ')
                    val valid = name.isNotEmpty() && name.none { it.isWhitespace() }
                    if (valid) Row(name, "", if (sep > 0) line.substring(sep + 3) else "") else null
                }
            }
        }.toList()

    /** 已安装列表：apk `info -v` 是 `name-version`；dpkg-query 是 `name<TAB>version<TAB>description`。 */
    fun parseInstalled(output: String, distro: Distro): List<Row> =
        output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull { line ->
            when (distro) {
                Distro.ALPINE -> splitNameVersion(line)?.let { Row(it.first, it.second, "") }
                Distro.UBUNTU -> line.split('\t').takeIf { it.size >= 2 }?.let { Row(it[0], it[1], it.getOrElse(2) { "" }) }
            }
        }.toList()

    /** 套件完整性检查的输出里真正「已安装」的包名：apk 只列出已安装的；dpkg-query 每行带状态。 */
    fun parseInstalledCheck(output: String, distro: Distro): Set<String> =
        output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull { line ->
            when (distro) {
                Distro.ALPINE -> line
                Distro.UBUNTU -> line.takeIf { it.endsWith("install ok installed") }?.substringBefore(' ')
            }
        }.toSet()

    /**
     * apk 的 `name-version` 拆分：版本号以数字开头（如 `curl-8.14.1-r4`），所以从右往左找
     * 第一个「后面跟数字的连字符」；包名或版本内部的连字符不受影响。拆不出 → null。
     */
    fun splitNameVersion(token: String): Pair<String, String>? {
        var index = token.length - 2
        while (index > 0) {
            if (token[index] == '-' && token[index + 1].isDigit()) {
                return token.substring(0, index) to token.substring(index + 1)
            }
            index--
        }
        return null
    }
}
