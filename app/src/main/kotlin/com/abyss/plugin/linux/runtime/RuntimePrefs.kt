package com.abyss.plugin.linux.runtime

import android.content.Context
import android.content.SharedPreferences
import com.abyss.plugin.linux.asset.ApkMirror

/**
 * 面板设置的持久化载体（SharedPreferences）。
 *
 * 修复「安装 → 启动 → 运行」走查发现的缺陷：镜像源 / 优先 Shizuku / 保留工作区
 * 三个开关原先只存在于 [RuntimeKernel] 的内存字段里，进程被系统回收后全部
 * 回到默认值 —— 用户明明切到了清华源，下次打开又变回官方源。
 *
 * 只存镜像源 / 执行宿主偏好 / 工作区保留 / 终端字号 / 启动动画五类原子的用户偏好，不存任何会话数据与命令正文（SEC-009 数据最小化）。
 */
internal class RuntimePrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    /** apk 镜像源（按 [ApkMirror.id] 持久化；未知值回退官方源，不猜）。 */
    var mirror: ApkMirror
        get() = ApkMirror.entries.firstOrNull { it.id == prefs.getString(KEY_MIRROR, null) } ?: ApkMirror.OFFICIAL
        set(value) {
            prefs.edit().putString(KEY_MIRROR, value.id).apply()
        }

    /** 自检时优先使用 Shizuku（ADB shell 身份，不支持交互终端）。 */
    var preferShell: Boolean
        get() = prefs.getBoolean(KEY_PREFER_SHELL, false)
        set(value) {
            prefs.edit().putBoolean(KEY_PREFER_SHELL, value).apply()
        }

    /** 会话关闭后保留工作区文件。 */
    var keepWorkspace: Boolean
        get() = prefs.getBoolean(KEY_KEEP_WORKSPACE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_KEEP_WORKSPACE, value).apply()
        }

    /** 终端字号（sp；面板「设置」可调，重开面板不丢）。 */
    var fontSizeSp: Float
        get() = prefs.getFloat(KEY_FONT_SIZE, DEFAULT_FONT_SIZE_SP)
        set(value) {
            prefs.edit().putFloat(KEY_FONT_SIZE, value).apply()
        }

    /** 打开面板时播放「深渊龙卷」启动动画（默认开；设置里可关）。 */
    var splashEnabled: Boolean
        get() = prefs.getBoolean(KEY_SPLASH, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SPLASH, value).apply()
        }

    /** 息屏时保持 CPU 运行（下载 / 安装期间任务不暂停；更耗电，默认关）。 */
    var keepAwake: Boolean
        get() = prefs.getBoolean(KEY_KEEP_AWAKE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_KEEP_AWAKE, value).apply()
        }

    /** 当前 Linux 发行版（按 [com.abyss.plugin.linux.asset.Distro.id] 持久化；未知值回退 Alpine）。 */
    var distro: com.abyss.plugin.linux.asset.Distro
        get() = com.abyss.plugin.linux.asset.Distro.fromId(prefs.getString(KEY_DISTRO, null))
        set(value) {
            prefs.edit().putString(KEY_DISTRO, value.id).apply()
        }

    /** 音量减键在终端里当 Ctrl 用（默认开）。 */
    var volumeDownAsCtrl: Boolean
        get() = prefs.getBoolean(KEY_VOLUME_CTRL, true)
        set(value) {
            prefs.edit().putBoolean(KEY_VOLUME_CTRL, value).apply()
        }

    /** 关闭子进程限制的时刻（开机计时 / 墙上时钟，毫秒；0 = 没有待重启生效的变更）。 */
    var phantomRemedyUptimeMs: Long
        get() = prefs.getLong(KEY_PHANTOM_REMEDY_UPTIME, 0L)
        set(value) {
            prefs.edit().putLong(KEY_PHANTOM_REMEDY_UPTIME, value).apply()
        }

    var phantomRemedyWallMs: Long
        get() = prefs.getLong(KEY_PHANTOM_REMEDY_WALL, 0L)
        set(value) {
            prefs.edit().putLong(KEY_PHANTOM_REMEDY_WALL, value).apply()
        }

    /** 关闭子进程限制时的开机次数（Settings.Global.BOOT_COUNT；-1 = 没有记录）。 */
    var phantomRemedyBootCount: Int
        get() = prefs.getInt(KEY_PHANTOM_REMEDY_BOOT, -1)
        set(value) {
            prefs.edit().putInt(KEY_PHANTOM_REMEDY_BOOT, value).apply()
        }

    companion object {
        const val FILE_NAME: String = "abyss_linux_runtime"
        const val KEY_MIRROR: String = "mirror"
        const val KEY_PREFER_SHELL: String = "prefer_shell"
        const val KEY_KEEP_WORKSPACE: String = "keep_workspace"
        const val KEY_FONT_SIZE: String = "font_size_sp"
        const val KEY_SPLASH: String = "splash_enabled"
        const val KEY_KEEP_AWAKE: String = "keep_awake"
        const val KEY_DISTRO: String = "distro"
        const val KEY_VOLUME_CTRL: String = "volume_down_ctrl"
        const val KEY_PHANTOM_REMEDY_UPTIME: String = "phantom_remedy_uptime_ms"
        const val KEY_PHANTOM_REMEDY_WALL: String = "phantom_remedy_wall_ms"
        const val KEY_PHANTOM_REMEDY_BOOT: String = "phantom_remedy_boot_count"
        const val DEFAULT_FONT_SIZE_SP: Float = 13f
    }
}
