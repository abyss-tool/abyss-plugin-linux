package com.abyss.plugin.linux.probe

/**
 * 执行宿主自检结论（LIN-001 §2.2 宿主选择）。
 *
 * 选择顺序：应用沙箱自检通过即用沙箱（PTY 助手可用、文件可直接读写、无需额外
 * 授权）；沙箱被 ROM 的 ptrace 策略挡住时退到 Shizuku 的 ADB shell 上下文；两者都
 * 不可用时给出带错误码的恢复指引，而不是把失败吞成"运行时不可用"。
 */
object EngineProbe {

    enum class Level { SANDBOX, SHELL, BLOCKED }

    /** [hostId] 对应 ProcessSpawner 的宿主标识；BLOCKED 时为空串。 */
    data class Decision(
        val level: Level,
        val hostId: String,
        val code: String,
        val humanMessage: String,
    )

    const val HOST_SANDBOX = "app_sandbox"
    const val HOST_SHELL = "uid2000"

    const val CODE_OK = "OK"
    const val CODE_SHIZUKU_NOT_RUNNING = "E_SHIZUKU_NOT_RUNNING"
    const val CODE_SHIZUKU_NOT_GRANTED = "E_SHIZUKU_NOT_GRANTED"
    const val CODE_PTRACE_BLOCKED = "E_PROBE_PTRACE_BLOCKED"

    /**
     * @param sandboxSmokeOk 应用沙箱内"拉起引擎并执行一次 echo"是否成功
     * @param shizukuRunning Shizuku 服务端是否在运行
     * @param shizukuGranted 本插件是否已获得 Shizuku 授权
     *
     * 文案纪律：自检只能证明「沙箱内引擎没起来」，证明不了原因 —— 常见成因有 ROM 限制
     * ptrace（ColorOS / MagicOS）、系统禁止执行应用数据目录内的程序等。这里不再把
     * 「ptrace 被拦」写成既定事实，只陈述观察到的事实与下一步动作。
     */
    fun decide(
        sandboxSmokeOk: Boolean,
        shizukuRunning: Boolean,
        shizukuGranted: Boolean,
    ): Decision = when {
        sandboxSmokeOk -> Decision(
            Level.SANDBOX,
            HOST_SANDBOX,
            CODE_OK,
            "已在应用沙箱内建立 Linux 会话（支持交互终端）",
        )
        shizukuGranted -> Decision(
            Level.SHELL,
            HOST_SHELL,
            CODE_OK,
            "应用沙箱内无法启动 Linux 引擎，已改由 Shizuku 的 ADB shell 身份运行（不支持交互终端，其余功能照常）",
        )
        !shizukuRunning -> Decision(
            Level.BLOCKED,
            "",
            CODE_SHIZUKU_NOT_RUNNING,
            "应用沙箱内无法启动 Linux 引擎，且 Shizuku 未运行：请先启动 Shizuku，再回到这里完成授权",
        )
        else -> Decision(
            Level.BLOCKED,
            "",
            CODE_SHIZUKU_NOT_GRANTED,
            "应用沙箱内无法启动 Linux 引擎：请为本插件完成 Shizuku 授权后重试",
        )
    }

    /** 自检用命令：只依赖容器内的 sh 与 echo，任何根文件系统都带。 */
    fun smokeArgv(enginePath: String, rootfsPath: String, workDir: String): List<String> = listOf(
        enginePath,
        "--kill-on-exit",
        "-r",
        rootfsPath,
        "-b", "/dev:/dev",
        "-b", "/proc:/proc",
        "-b", "/sys:/sys",
        "-0",
        "-w", workDir,
        "--",
        "/bin/sh",
        "-c",
        "echo abyss-ok",
    )

    const val SMOKE_OUTPUT = "abyss-ok"
}
