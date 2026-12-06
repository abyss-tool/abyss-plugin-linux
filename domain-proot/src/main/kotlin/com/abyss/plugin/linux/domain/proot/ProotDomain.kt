package com.abyss.plugin.linux.domain.proot

/**
 * PRoot 用户态执行域启动编排（LIN-001 §2 —— 纯 Kotlin argv 组装，不拼 shell 字符串）。
 *
 * 启动链路（顺序敏感，LIN-001 §2.2）：
 *  资产检查 → rootfs 解包（canonical 断言）→ 宿主自检（应用沙箱优先，其次
 *  Shizuku uid2000；双失败 → BLOCKED + 恢复指引）→ 建立会话 → READY。
 */
object ProotDomain {

    /** 底座本体量级锚点（LIN-001 §2.1：AAR/原生库约 4MB）。 */
    const val ENGINE_NATIVE_SIZE_MB: Int = 4

    /** rootfs 解包目标（App 私有目录内，PLG-005 FR-005 canonical 断言）。 */
    const val ROOTFS_PARENT_DIR: String = "domains"

    /** 引擎退出时连带终止容器内全部进程，避免会话关闭后残留守护进程。 */
    const val OPTION_KILL_ON_EXIT: String = "--kill-on-exit"

    /** 容器内固定挂载点：设备、进程与内核视图来自宿主（由内核与 SELinux 裁量）。 */
    val SYSTEM_BINDS: List<Bind> = listOf(
        Bind("/dev", "/dev"),
        Bind("/proc", "/proc"),
        Bind("/sys", "/sys"),
    )

    /**
     * PRoot 引擎 argv 组装（argv 数组纪律 —— 无 shell 拼接）。
     *
     * 形态（proot-distro 类 CLI）：
     * ```
     * <engine> --kill-on-exit -r <rootfs> -b /dev:/dev -b /proc:/proc -b /sys:/sys
     *          [-b <host>:<guest>] -0 -w <cwd> -- <command argv>
     * ```
     *
     * @param enginePath 引擎可执行文件绝对路径（随包资产解出后的位置）
     * @param rootfsPath rootfs 解包目录（调用方保证 canonical）
     * @param cwd 容器内初始工作目录（绝对路径）
     * @param binds 附加绑定挂载（白名单源：工作区 / 缓存）
     * @param command 容器内命令 argv（如 ["apk", "--version"]）
     */
    fun launchArgv(
        enginePath: String,
        rootfsPath: String,
        cwd: String,
        binds: List<Bind> = emptyList(),
        command: List<String>,
    ): List<String> {
        require(enginePath.startsWith("/")) { "enginePath 必须是绝对路径 → $enginePath" }
        require(rootfsPath.startsWith("/")) { "rootfsPath 必须是绝对路径 → $rootfsPath" }
        require(cwd.startsWith("/")) { "cwd 必须是容器内绝对路径 → $cwd" }
        require(command.isNotEmpty() && command.none { it.isEmpty() }) { "command argv 不得为空或含空串" }
        val argv = mutableListOf(enginePath, OPTION_KILL_ON_EXIT, "-r", rootfsPath)
        (SYSTEM_BINDS + binds).forEach { argv += listOf("-b", "${it.hostPath}:${it.guestPath}") }
        argv += listOf("-0", "-w", cwd, "--")
        argv += command
        return argv
    }

    /** 绑定挂载（白名单源：工作区 / 缓存 / rootfs 只读）。 */
    data class Bind(
        val hostPath: String,
        val guestPath: String,
        val readOnly: Boolean = true,
    ) {
        init {
            require(hostPath.startsWith("/") && ".." !in hostPath) { "host 路径必须是绝对路径且禁止穿越 → $hostPath" }
            require(guestPath.startsWith("/") && ".." !in guestPath) { "guest 路径必须是绝对路径且禁止穿越 → $guestPath" }
            require(!hostPath.contains(':') && !guestPath.contains(':')) { "绑定路径不得含 ':'（PRoot 以其分隔）" }
        }
    }

    /** 会话环境（PRoot 域 env 透传白名单——PATH/HOME/LANG 级）。 */
    fun sessionEnv(extra: Map<String, String> = emptyMap()): Map<String, String> {
        val env = linkedMapOf(
            "HOME" to "/root",
            "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "LANG" to "C.UTF-8",
        )
        extra.forEach { (k, v) ->
            require(k.length <= 64 && !k.contains(' ') && !k.contains('=')) { "env 键形态非法 → $k" }
            env[k] = v
        }
        return env
    }

    /**
     * 引擎自身的运行开关：应用沙箱无权安装 seccomp 过滤器，PRoot 默认会用它
     * 加速系统调用，这里显式关闭；临时文件改放到调用方给的可写目录。
     */
    fun engineEnv(tmpDir: String): Map<String, String> {
        require(tmpDir.startsWith("/")) { "PROOT_TMP_DIR 必须是绝对路径 → $tmpDir" }
        return mapOf("PROOT_NO_SECCOMP" to "1", "PROOT_TMP_DIR" to tmpDir)
    }

    /** Map 形态的环境变量转为 exec 需要的 `KEY=VALUE` 列表（键已由 [sessionEnv] 校验）。 */
    fun toEnvList(env: Map<String, String>): List<String> = env.entries.map { "${it.key}=${it.value}" }
}
