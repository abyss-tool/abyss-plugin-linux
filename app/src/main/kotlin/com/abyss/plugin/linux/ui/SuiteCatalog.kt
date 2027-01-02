package com.abyss.plugin.linux.ui

import com.abyss.plugin.linux.asset.Distro
import com.abyss.plugin.linux.asset.PkgCommands
import com.abyss.plugin.linux.asset.PkgOutput

/** 容器里执行的脚本（POSIX sh，busybox ash 可用；每段都自带 PATH / HOME，不依赖登录环境）。 */
private object Scripts {
        internal val SCRIPT_PREAMBLE: String = """
            export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            export HOME="${'$'}{HOME:-/workspace}"
        """.trimIndent() + "\n"

        internal val SCRIPT_TOOLS: String = """
            apk add --no-progress curl xz libstdc++
        """.trimIndent()

        internal val OPENCODE_INSTALL: String = """
            set -eu
            arch=${'$'}(uname -m)
            case "${'$'}arch" in
              aarch64|arm64) arch=arm64 ;;
              x86_64) arch=x64 ;;
              *) echo "暂不支持当前 CPU 架构：${'$'}arch"; exit 1 ;;
            esac
            # musl（Alpine）与 glibc（Ubuntu / Debian）各有一种构建，按系统的 C 库选择
            if ls /lib/ld-musl-*.so.1 >/dev/null 2>&1; then libc=-musl; else libc=; fi
            pkg="opencode-linux-${'$'}arch${'$'}libc"
            ver=${'$'}(curl -fsSL --connect-timeout 15 --max-time 40 https://registry.npmmirror.com/opencode-ai/latest 2>/dev/null | sed -n 's/.*"version":"\([^"]*\)".*/\1/p' | head -n 1)
            [ -n "${'$'}ver" ] || ver=1.19.6
            tgz=/tmp/opencode-install.tgz
            imported=${'$'}(ls "${'$'}HOME"/${'$'}pkg-*.tgz 2>/dev/null | head -n 1)
            if [ -n "${'$'}imported" ]; then
              echo "使用工作区里的安装包：${'$'}imported"
              cp -f "${'$'}imported" "${'$'}tgz"
            else
              got=""
              for base in https://registry.npmmirror.com https://registry.npmjs.org; do
                url="${'$'}base/${'$'}pkg/-/${'$'}pkg-${'$'}ver.tgz"
                echo "下载 ${'$'}url"
                if curl -fsSL --connect-timeout 20 --retry 2 --max-time 1800 -o "${'$'}tgz" "${'$'}url" && tar -tzf "${'$'}tgz" >/dev/null 2>&1; then
                  got=1
                  break
                fi
                echo "这个源没有下载成功，换下一个源……"
              done
              [ -n "${'$'}got" ] || { echo "下载失败。可以把 ${'$'}pkg-${'$'}ver.tgz 导入工作区（文件页）后重试"; exit 1; }
            fi
            rm -rf /tmp/opencode-x && mkdir -p /tmp/opencode-x
            tar -xzf "${'$'}tgz" -C /tmp/opencode-x
            install -m 755 /tmp/opencode-x/package/bin/opencode /usr/local/bin/opencode
            rm -rf /tmp/opencode-x "${'$'}tgz"
            echo "已安装 opencode ${'$'}(opencode --version 2>/dev/null)"
        """.trimIndent()

        internal val NODE24_INSTALL: String = """
            set -eu
            ver=24.24.0
            dir=/opt/node-v24
            if [ -x "${'$'}dir/bin/node" ] && [ "${'$'}("${'$'}dir/bin/node" --version 2>/dev/null)" = "v${'$'}ver" ]; then
              echo "Node.js ${'$'}ver 已安装"
              exit 0
            fi
            case "${'$'}(uname -m)" in
              aarch64|arm64) narch=arm64 ;;
              x86_64) narch=x64 ;;
              *) echo "暂不支持当前 CPU 架构：${'$'}(uname -m)"; exit 1 ;;
            esac
            if ls /lib/ld-musl-*.so.1 >/dev/null 2>&1; then
              # musl（Alpine）：unofficial-builds 的 musl 构建，摘要取自其 SHASUMS256.txt
              libc=-musl
              case "${'$'}narch" in arm64) sha=3f0a3885bf3c93db5500486815ea373998a29321d3db85dd87e332509deff91a ;; x64) sha=4888cb3193f23165ccbc6d2fbd9f606d63cd4f82bc664a6646641b885f7b87ff ;; esac
            else
              # glibc（Ubuntu / Debian）：Node 官方构建，国内镜像在前
              libc=
              case "${'$'}narch" in arm64) sha=1d72b6c0f94bed300f455af7a57c373b1b899cf6768c51176b336a200db5de31 ;; x64) sha=e18f625c59096773a08eabc889e41a9b44a265478ca3ad36441b66f8216dde17 ;; esac
            fi
            file="node-v${'$'}ver-linux-${'$'}narch${'$'}libc.tar.xz"
            tgz=/tmp/node24.tar.xz
            imported=${'$'}(ls "${'$'}HOME"/node-v*-linux-${'$'}narch${'$'}libc.tar.xz 2>/dev/null | head -n 1)
            if [ -n "${'$'}imported" ]; then
              echo "使用工作区里的安装包：${'$'}imported"
              cp -f "${'$'}imported" "${'$'}tgz"
            else
              got=""
              for base in "https://npmmirror.com/mirrors/node/v${'$'}ver/" "https://nodejs.org/dist/v${'$'}ver/" "https://unofficial-builds.nodejs.org/download/release/v${'$'}ver/"; do
                url="${'$'}base${'$'}file"
                echo "下载 ${'$'}url"
                if curl -fsSL --connect-timeout 20 --retry 2 --max-time 1800 -o "${'$'}tgz" "${'$'}url" && echo "${'$'}sha  ${'$'}tgz" | sha256sum -c - >/dev/null 2>&1; then got=1; break; fi
                echo "这个源没有下载成功，换下一个源……"
              done
              [ -n "${'$'}got" ] || { echo "下载失败。可以把 ${'$'}file 导入工作区（文件页）后重试"; exit 1; }
            fi
            echo "${'$'}sha  ${'$'}tgz" | sha256sum -c - >/dev/null 2>&1 || { echo "安装包校验不符（不是官方的 ${'$'}file），已拒绝安装"; rm -f "${'$'}tgz"; exit 1; }
            rm -rf /tmp/node24-x "${'$'}dir.new" && mkdir -p /tmp/node24-x
            # 官方包里的文件属于 uid 1000；普通用户解包时无法改属主，GNU tar 需显式跳过
            if tar --version 2>/dev/null | grep -q GNU; then own=--no-same-owner; else own=; fi
            tar ${'$'}own -xJf "${'$'}tgz" -C /tmp/node24-x
            mv "/tmp/node24-x/node-v${'$'}ver-linux-${'$'}narch${'$'}libc" "${'$'}dir.new"
            rm -rf "${'$'}dir" && mv "${'$'}dir.new" "${'$'}dir"
            rm -rf /tmp/node24-x "${'$'}tgz"
            for b in node npm npx corepack; do ln -sfn "${'$'}dir/bin/${'$'}b" "/usr/local/bin/${'$'}b"; done
            mkdir -p /etc/profile.d
            echo "export PATH=\"${'$'}dir/bin:\${'$'}PATH\"" > /etc/profile.d/node24.sh
            echo "已安装 Node.js ${'$'}("${'$'}dir/bin/node" --version)"
        """.trimIndent()

        internal val TOOLS_UBUNTU: String = """
            export HOME=/root
            export DEBIAN_FRONTEND=noninteractive
            apt-get update
            apt-get install -y --no-install-recommends curl xz-utils libstdc++6 ca-certificates
        """.trimIndent()

        internal val DSH_INSTALL: String = """
            set -eu
            dir=/opt/node-v24
            [ -x "${'$'}dir/bin/npm" ] || { echo "缺少 Node.js 运行时，请重新部署"; exit 1; }
            got=""
            for base in https://registry.npmmirror.com https://registry.npmjs.org; do
              echo "安装 @deepseek-ai/dsh（源：${'$'}base）"
              if "${'$'}dir/bin/npm" install -g --prefix "${'$'}dir" @deepseek-ai/dsh --registry "${'$'}base" --no-fund --no-audit --loglevel=error; then
                got=1
                break
              fi
              echo "这个源没有安装成功，换下一个源……"
            done
            [ -n "${'$'}got" ] || { echo "安装失败：请检查网络后重试"; exit 1; }
            ln -sfn "${'$'}dir/bin/dsh" /usr/local/bin/dsh
            echo "已安装 DeepSeek Harness ${'$'}(dsh --version 2>/dev/null)"
        """.trimIndent()

        internal val OPENCODE_CHECK: String = """
            command -v opencode >/dev/null 2>&1 && opencode --version 2>/dev/null
        """.trimIndent()

        internal val DSH_CHECK: String = """
            command -v dsh >/dev/null 2>&1 && dsh --version 2>/dev/null
        """.trimIndent()

        internal val OPENCODE_UNINSTALL: String = """
            rm -f /usr/local/bin/opencode
            echo "已卸载 opencode（配置与会话记录保留）"
        """.trimIndent()

        internal val DSH_UNINSTALL: String = """
            rm -f /usr/local/bin/dsh
            if [ -x /opt/node-v24/bin/npm ]; then /opt/node-v24/bin/npm uninstall -g --prefix /opt/node-v24 @deepseek-ai/dsh --loglevel=error; fi
            echo "已卸载 DeepSeek Harness（Node.js 运行时保留）"
        """.trimIndent()

        internal val NPM_REGISTRY_MIRROR: String = """
            export HOME=/workspace
            command -v npm >/dev/null 2>&1 || { echo "还没有安装 npm（先装「Node.js」套件）"; exit 1; }
            npm config set registry https://registry.npmmirror.com
            echo "npm 源已切换为国内镜像（npmmirror）"
        """.trimIndent()

        internal val NPM_REGISTRY_OFFICIAL: String = """
            export HOME=/workspace
            command -v npm >/dev/null 2>&1 || { echo "还没有安装 npm（先装「Node.js」套件）"; exit 1; }
            npm config set registry https://registry.npmjs.org
            echo "npm 源已切换为官方源"
        """.trimIndent()

        internal val APT_CACHE_CLEAN: String = """
            apt-get clean
        """.trimIndent()

        internal val APK_CACHE_CLEAN: String = """
            apk cache clean
        """.trimIndent()
}


/**
 * 套件目录：若干 apk 包按用途打成一组，一键安装 / 卸载。
 *
 * 包名全部来自 Alpine v3.22（aarch64）的 main / community 源，体积为下载体积的近似值
 * （aarch64 源里的包大小之和，不含依赖展开后的零头）。
 */
internal class AppSuite(
    val id: String,
    val name: String,
    val summary: String,
    val packages: List<String>,
    val size: String,
)

internal object SuiteCatalog {

    val suites: List<AppSuite> = listOf(
        AppSuite(
            id = "python",
            name = "Python 开发",
            summary = "python3、pip 与虚拟环境（venv / virtualenv）",
            packages = listOf("python3", "py3-pip", "py3-virtualenv"),
            size = "约 16 MB",
        ),
        AppSuite(
            id = "node",
            name = "Node.js 22",
            summary = "Alpine 源里的 LTS 版本，含 npm / npx",
            packages = listOf("nodejs", "npm"),
            size = "约 21 MB",
        ),
        AppSuite(
            id = "cbuild",
            name = "C / C++ 工具链",
            summary = "gcc、g++、make、binutils 与 musl 头文件（编译原生扩展需要）",
            packages = listOf("build-base"),
            size = "约 72 MB",
        ),
        AppSuite(
            id = "git",
            name = "Git",
            summary = "git 与 Git LFS",
            packages = listOf("git", "git-lfs"),
            size = "约 8 MB",
        ),
        AppSuite(
            id = "net",
            name = "网络工具",
            summary = "curl、wget、ssh 客户端、rsync、jq、dig",
            packages = listOf("curl", "wget", "openssh-client-default", "rsync", "jq", "bind-tools", "ca-certificates"),
            size = "约 2 MB",
        ),
        AppSuite(
            id = "shell",
            name = "终端增强",
            summary = "bash、tmux、neovim、htop、fastfetch 与 rg / fd / fzf / bat",
            packages = listOf("bash", "bash-completion", "tmux", "htop", "neovim", "fastfetch", "ripgrep", "fd", "fzf", "bat"),
            size = "约 22 MB",
        ),
        AppSuite(
            id = "rust",
            name = "Rust",
            summary = "rustc 与 cargo（安装后占用约 280 MB）",
            packages = listOf("rust", "cargo"),
            size = "约 78 MB",
        ),
        AppSuite(
            id = "go",
            name = "Go",
            summary = "Go 编译器（会连带安装 gcc 与 binutils）",
            packages = listOf("go"),
            size = "约 130 MB",
        ),
        AppSuite(
            id = "java",
            name = "Java 运行时",
            summary = "OpenJDK 21（无图形界面，安装后占用约 196 MB）",
            packages = listOf("openjdk21-jre-headless"),
            size = "约 64 MB",
        ),
    )

    /**
     * Ubuntu 24.04 的套件（包名逐一核对自 noble 的 arm64 源）。Ubuntu 源里没有 fastfetch；
     * fd-find / bat 装好后命令名是 fdfind / batcat。
     */
    val ubuntuSuites: List<AppSuite> = listOf(
        AppSuite("python", "Python 开发", "python3、pip 与虚拟环境（venv）", listOf("python3", "python3-pip", "python3-venv"), "约 20 MB"),
        AppSuite("node", "Node.js 18", "Ubuntu 源里的 LTS 版本，含 npm / npx", listOf("nodejs", "npm"), "约 30 MB"),
        AppSuite("cbuild", "C / C++ 工具链", "gcc、g++、make 与 libc 头文件（编译原生扩展需要）", listOf("build-essential"), "约 90 MB"),
        AppSuite("git", "Git", "git 与 Git LFS", listOf("git", "git-lfs"), "约 15 MB"),
        AppSuite("net", "网络工具", "curl、wget、ssh 客户端、rsync、jq、dig 与 CA 证书", listOf("curl", "wget", "openssh-client", "rsync", "jq", "bind9-dnsutils", "ca-certificates"), "约 5 MB"),
        AppSuite("shell", "终端增强", "bash 补全、tmux、neovim、htop 与 rg / fd / fzf / bat", listOf("bash-completion", "tmux", "htop", "neovim", "ripgrep", "fd-find", "fzf", "bat"), "约 25 MB"),
        AppSuite("rust", "Rust", "rustc 与 cargo", listOf("rustc", "cargo"), "约 120 MB"),
        AppSuite("go", "Go", "Go 编译器与工具链", listOf("golang-go"), "约 150 MB"),
        AppSuite("java", "Java 运行时", "OpenJDK 21（无图形界面）", listOf("openjdk-21-jre-headless"), "约 180 MB"),
    )

    fun forDistro(distro: Distro): List<AppSuite> = when (distro) {
        Distro.ALPINE -> suites
        Distro.UBUNTU -> ubuntuSuites
    }

    fun byId(id: String, distro: Distro = Distro.ALPINE): AppSuite? = forDistro(distro).firstOrNull { it.id == id }

    /**
     * 从 `apk info -e <pkg...>` 的输出判定哪些套件已完整安装。
     * apk 对每个**已安装**的包名输出一行；套件里的包全部在输出里才算已装。
     */
    fun installedSuiteIds(
        checkOutput: String,
        distro: Distro = Distro.ALPINE,
        suites: List<AppSuite> = forDistro(distro),
    ): Set<String> {
        val installed = PkgOutput.parseInstalledCheck(checkOutput, distro)
        return suites.filter { suite -> suite.packages.all { it in installed } }.map { it.id }.toSet()
    }

    /** 一次查询全部套件里的包是否已安装（argv，不经 shell；只列出已安装的包）。 */
    fun checkArgv(distro: Distro = Distro.ALPINE): List<String> =
        PkgCommands.of(distro).checkInstalled(forDistro(distro).flatMap { it.packages }.distinct())

    /** 清理 apk 下载缓存（/var/cache/apk 里的 .apk 文件），不改动已安装的软件。 */
    fun cacheCleanScript(distro: Distro): String =
        Scripts.SCRIPT_PREAMBLE + if (distro == Distro.ALPINE) Scripts.APK_CACHE_CLEAN else Scripts.APT_CACHE_CLEAN
}

/**
 * 一键部署方案里的一步：一段在容器里以 sh 执行的脚本（非 0 退出码即失败并停止）。
 */
internal class DeployStep(val label: String, val script: String)

/**
 * 一键部署方案：需要「下载 + 解压 + 安装」多个步骤的软件（这里是 AI 编程助手）。
 *
 * [checkScript] 已安装时输出版本号并以 0 退出；[launchCommand] 是「在终端启动」时发送的命令；
 * [uninstallScript] 只移除程序本体，用户配置与会话记录保留。
 */
internal class DeployRecipe(
    val id: String,
    val name: String,
    val summary: String,
    val usage: String,
    val size: String,
    val tools: String,
    val toolsUbuntu: String,
    val body: List<DeployStep>,
    val checkScript: String,
    val launchCommand: String,
    val uninstallScript: String,
)

internal object DeployCatalog {

    /** DeepSeek Harness 对 Node.js 的版本要求：`^24.22.3 || >=26.13.1`（取自其 package.json 的 engines）。 */
    const val DSH_NODE_MIN = "24.22.3"

    val recipes: List<DeployRecipe> = listOf(
        DeployRecipe(
            id = "opencode",
            name = "OpenCode",
            summary = "开源的 AI 编程助手，终端界面；自带运行时，不依赖 Node.js",
            usage = "终端里运行 opencode；首次使用运行 opencode auth 登录或填写模型的 API Key",
            size = "约 80 MB",
            tools = Scripts.SCRIPT_PREAMBLE + Scripts.SCRIPT_TOOLS,
            toolsUbuntu = Scripts.SCRIPT_PREAMBLE + Scripts.TOOLS_UBUNTU,
            body = listOf(DeployStep("下载并安装 OpenCode", Scripts.SCRIPT_PREAMBLE + Scripts.OPENCODE_INSTALL)),
            checkScript = Scripts.SCRIPT_PREAMBLE + Scripts.OPENCODE_CHECK,
            launchCommand = "cd /workspace && opencode",
            uninstallScript = Scripts.SCRIPT_PREAMBLE + Scripts.OPENCODE_UNINSTALL,
        ),
        DeployRecipe(
            id = "dsh",
            name = "DeepSeek Harness",
            summary = "DeepSeek 开源的智能体运行时（dsh）：网页界面 + 命令行，需先装 Node.js 24",
            usage = "运行 dsh web --no-open，再用手机浏览器打开 http://127.0.0.1:3080；首次使用在网页「设置」里填写 DeepSeek API Key",
            size = "约 33 MB + npm 包",
            tools = Scripts.SCRIPT_PREAMBLE + Scripts.SCRIPT_TOOLS,
            toolsUbuntu = Scripts.SCRIPT_PREAMBLE + Scripts.TOOLS_UBUNTU,
            body = listOf(
                DeployStep("安装 Node.js 24 运行时", Scripts.SCRIPT_PREAMBLE + Scripts.NODE24_INSTALL),
                DeployStep("安装 DeepSeek Harness", Scripts.SCRIPT_PREAMBLE + Scripts.DSH_INSTALL),
            ),
            checkScript = Scripts.SCRIPT_PREAMBLE + Scripts.DSH_CHECK,
            launchCommand = "cd /workspace && dsh web --no-open",
            uninstallScript = Scripts.SCRIPT_PREAMBLE + Scripts.DSH_UNINSTALL,
        ),
    )

    fun byId(id: String): DeployRecipe? = recipes.firstOrNull { it.id == id }

    /** 按发行版给出部署步骤：第一步装好下载 / 解压工具，其后是各方案自己的步骤。 */
    fun steps(recipe: DeployRecipe, distro: Distro): List<DeployStep> =
        listOf(DeployStep("准备基础工具", if (distro == Distro.ALPINE) recipe.tools else recipe.toolsUbuntu)) + recipe.body

    /** 把 npm 源切换为国内镜像（[mirror] = true）或官方源；写入的是交互 shell 的 ~/.npmrc。 */
    fun npmRegistryScript(mirror: Boolean): String =
        Scripts.SCRIPT_PREAMBLE + if (mirror) Scripts.NPM_REGISTRY_MIRROR else Scripts.NPM_REGISTRY_OFFICIAL

    /**
     * Node.js 版本是否满足 DeepSeek Harness 的要求（`^24.22.3 || >=26.13.1`）：
     * 24.x 需不低于 24.22.3；25.x 不满足；26.x 需不低于 26.13.1；27 及以上满足。
     * 解析不了的版本串一律视为不满足。
     */
    fun nodeSatisfiesDsh(version: String): Boolean {
        val parts = version.trim().removePrefix("v").split("-")[0].split(".")
        if (parts.size < 3) return false
        val nums = parts.map { it.toIntOrNull() ?: return false }
        val (major, minor, patch) = nums
        return when {
            major == 24 -> minor > 22 || (minor == 22 && patch >= 3)
            major > 26 -> true
            major == 26 -> minor > 13 || (minor == 13 && patch >= 1)
            else -> false
        }
    }

    /**
     * 从 npm registry 的 `/latest` 元数据里取版本号（`"version":"x.y.z"`，元数据是紧凑 JSON，
     * 顶层 version 是第一处出现的版本字段）；取不到或不是版本形态 → null。
     */
    fun parseLatestVersion(json: String): String? =
        Regex("\"version\"\\s*:\\s*\"([0-9A-Za-z.+-]+)\"").find(json)?.groupValues?.get(1)

    /** uname -m 的结果 → npm 平台包用的架构名；不支持的架构 → null。 */
    fun npmArch(unameMachine: String): String? = when (unameMachine.trim()) {
        "aarch64", "arm64" -> "arm64"
        "x86_64" -> "x64"
        else -> null
    }
}
