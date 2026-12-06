package com.abyss.plugin.linux.asset

/**
 * apk 仓库镜像策略（LIN-005）。只收录长期稳定的公共镜像基地址，具体分支由
 * [repositoriesFile] 拼接；包完整性仍由 apk 的索引签名校验，镜像只影响下载来源。
 */
enum class ApkMirror(val id: String, val baseUrl: String, val label: String) {
    OFFICIAL("official", "https://dl-cdn.alpinelinux.org/alpine", "官方源"),
    TUNA("tuna", "https://mirrors.tuna.tsinghua.edu.cn/alpine", "清华 TUNA"),
    USTC("ustc", "https://mirrors.ustc.edu.cn/alpine", "中科大"),
    ALIYUN("aliyun", "https://mirrors.aliyun.com/alpine", "阿里云");

    companion object {
        const val DEFAULT_BRANCH = "v3.22"

        fun fromId(id: String?): ApkMirror = entries.firstOrNull { it.id == id } ?: OFFICIAL

        /** /etc/apk/repositories 的内容：main 必选，community 跟随同一镜像。 */
        fun repositoriesFile(mirror: ApkMirror, branch: String = DEFAULT_BRANCH): String =
            "${mirror.baseUrl}/$branch/main\n${mirror.baseUrl}/$branch/community\n"
    }
}
