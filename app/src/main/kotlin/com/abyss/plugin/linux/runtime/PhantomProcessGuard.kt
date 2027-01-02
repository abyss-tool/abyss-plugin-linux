package com.abyss.plugin.linux.runtime

/**
 * Android 12 起的「幻影进程」管理：系统会把应用派生的子进程视作幻影进程，全机超过
 * 32 个、或某个进程持续占用 CPU 时直接杀掉（无提示，表现为任务莫名中断）。容器里
 * 跑 npm 安装、AI 助手这类会派生大量进程的任务，首先撞上的就是它。
 *
 * 关闭方式（均为公开、可逆的系统开关）：
 *  - 全版本：`settings put global settings_enable_monitor_phantom_procs false`；
 *  - Android 14 起另有开发者选项「停用子进程限制」（Disable child process
 *    restrictions）开关，作用相同；
 *  - Android 12 / 12L 还要先把 device_config 的云端同步停掉并抬高上限，否则开机几分钟后
 *    会被同步回默认值。
 * 多数设备需要重启才生效。
 */
internal object PhantomProcessGuard {

    const val SETTING_KEY: String = "settings_enable_monitor_phantom_procs"

    /** 系统是否在限制子进程。 */
    enum class State { RESTRICTING, DISABLED, UNKNOWN }

    /** 这套机制从 Android 12（API 31）开始存在；更早的系统不适用。 */
    const val MIN_SDK: Int = 31

    /** Android 14（API 34）起开发者选项里有对应开关。 */
    const val DEVELOPER_OPTION_SDK: Int = 34

    /** Android 12 / 12L（API 31 / 32）需要先处理 device_config 的同步。 */
    const val DEVICE_CONFIG_MAX_SDK: Int = 32

    fun applicable(sdk: Int): Boolean = sdk >= MIN_SDK

    /** 读取开关的命令（`settings get global …` 的原始输出 → [stateOf]）。 */
    fun checkArgv(): List<String> = listOf("/system/bin/settings", "get", "global", SETTING_KEY)

    /**
     * 关闭限制要执行的命令，按顺序。
     *
     * @param sdk 设备的 Android 版本（Build.VERSION.SDK_INT）
     */
    fun remedyCommands(sdk: Int): List<List<String>> {
        val commands = ArrayList<List<String>>()
        if (sdk in MIN_SDK..DEVICE_CONFIG_MAX_SDK) {
            commands += listOf("/system/bin/device_config", "set_sync_disabled_for_tests", "persistent")
            commands += listOf("/system/bin/device_config", "put", "activity_manager", "max_phantom_processes", "2147483647")
        }
        commands += listOf("/system/bin/settings", "put", "global", SETTING_KEY, "false")
        return commands
    }

    /**
     * `settings get global settings_enable_monitor_phantom_procs` 的输出 → 状态。
     * 没有设置过时输出 `null`，此时系统按默认行为限制（= RESTRICTING）；其它认不出的输出 → UNKNOWN。
     */
    fun stateOf(raw: String): State = when (raw.trim().lowercase()) {
        "0", "false" -> State.DISABLED
        "1", "true", "null", "" -> State.RESTRICTING
        else -> State.UNKNOWN
    }

    /** 开机计时与墙上时钟的正常漂移上限；超过它就说明中间重启过。 */
    const val REBOOT_SLACK_MS: Long = 30_000L

    /**
     * 「已关闭、等待重启生效」是否仍然成立。
     *
     * 首选开机次数（[android.provider.Settings.Global.BOOT_COUNT]，每重启一次 +1）：关闭时与此刻
     * 相同就是还没重启。没有开机次数时退回时间比对：关闭时记下开机计时
     * （[android.os.SystemClock.elapsedRealtime]，重启归零）与墙上时钟，两者此刻相对记录值的增量
     * 在没重启时几乎相等，重启过则墙上时钟多走出一段关机时间（手动改时间超过 [REBOOT_SLACK_MS]
     * 会误判，所以只作后备）。没有记录（任一为 0）→ 不存在待生效的变更。
     */
    fun rebootPendingSince(
        remedyUptimeMs: Long,
        remedyWallMs: Long,
        nowUptimeMs: Long,
        nowWallMs: Long,
        remedyBootCount: Int = -1,
        nowBootCount: Int = -1,
    ): Boolean {
        if (remedyBootCount > 0 && nowBootCount > 0) return remedyBootCount == nowBootCount
        if (remedyUptimeMs <= 0L || remedyWallMs <= 0L) return false
        val wallDelta = nowWallMs - remedyWallMs
        val uptimeDelta = nowUptimeMs - remedyUptimeMs
        return wallDelta - uptimeDelta <= REBOOT_SLACK_MS
    }

    /** 面板上的手动操作说明（没有 Shizuku 时给用户照着做）。 */
    fun manualSteps(sdk: Int): List<String> {
        val steps = ArrayList<String>()
        if (sdk >= DEVELOPER_OPTION_SDK) {
            steps += "Android 14 及以上：设置 → 系统 → 开发者选项，打开「停用子进程限制」（Disable child process restrictions），然后重启手机。"
        }
        if (sdk in MIN_SDK..DEVELOPER_OPTION_SDK - 1) {
            steps += "Android 12 ～ 13：用电脑 adb 或「无线调试」依次执行下面几条命令，然后重启手机。"
        } else if (sdk >= DEVELOPER_OPTION_SDK) {
            steps += "没有开发者选项开关的机型，也可以用电脑 adb 或「无线调试」执行下面这条命令，然后重启手机。"
        }
        remedyCommands(sdk).forEach { steps += it.joinToString(" ") }
        return steps
    }
}
