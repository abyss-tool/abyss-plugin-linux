# CHANGELOG · abyss-plugin-linux

> 遵循「一版一条」纪律：每个发布版本一个 `## v*` 条目。

## v0.7.0（2027-01-01）

**面板瘦身 + 终端实用化 + 修复真机首装必败**（HOST_API v3；`minHost` 保持 2，能力描述逐字节不变）。

- **修复（面板不随状态刷新：安装进度、开关、列表停在旧值）**：控制器把后台线程的结果写回普通字段，Compose 看不见这些变化；而 Kotlin 2.0.20 起 Compose 默认开启 strong skipping，参数没有变化的页签会被整段跳过 —— 于是界面只在第一次打开时是对的，之后安装进度不走、开关拨回去、列表不更新（真机上的表现就是「安装像假的」）。现在控制器带一个刷新计数（Compose 快照状态），面板各层（顶栏、页签、列表项、卡片内容）读它来订阅刷新，页签标注为不跳过；提示条改为订阅刷新计数、先清后显，不再因副作用重启而闪烁或重复。本地用与 CI 相同的 Gradle 任务编译并核对过字节码。
- **修复（线上 v0.6.0 真机必现「根文件系统解包失败：Not in GZIP format」）**：发布包里的根文件系统是**未压缩的 tar**（靠 APK 自身压缩），而解包代码一律先按 gzip 解压，任何真机首装都必然失败。现在按文件头自动识别 gzip / 纯 tar（`TarExtractor.extractAuto`），完整性各按各的钉死摘要校验（官方镜像解压后的纯 tar 摘要 `2ba6e0c6…`，与发布包内容逐字节一致）；Shizuku 宿主的部署路径同样修正。用线上发布包里的真实资产在本机验证解包通过。新增单测。
- **修复（真机首次安装根文件系统必败）**：`PayloadInstaller.ensureRootfs()` 在 `TarExtractor` 已关闭级联流之后，又对同一条资产流「读尽补算摘要」—— Android 的 `AssetInputStream` 关闭后再读取直接抛 `IOException`，被吞成「根文件系统解包失败」。JVM 单测用的 `ByteArrayInputStream` 关闭是空操作，所以测试全绿而真机首装必败。现改为**先校验、后解包**（`VerifiedPayload`：资产流完整落到暂存文件并同步算整包 SHA-256，命中钉死摘要才解包）；`TarExtractor` 不再级联关闭调用方的流；ADB shell 宿主的部署同一套助手。新增 `VerifiedPayloadTest`（含模拟 Android 关闭语义的流）。
- **修复（会话随面板关闭而销毁、工作区文件消失）**：面板自用会话改为固定 id，工作区目录稳定；关闭面板只断开终端 PTY，会话与工作区留给下次打开复用；Activity 声明 `configChanges`，旋转 / 折叠屏 / 键盘弹出不再重建（此前每次旋转都会断开终端、删除工作区）。交互 shell 的 `HOME` 指向 `/workspace`（文件页可见的目录）。
- **修复（沙箱内无法启动引擎时终端陷入重连循环）**：`openPtyFd` 先判定宿主是否支持 PTY 再做特性授权（此前先授权会报成「未授予特性」，面板认不出「应降级为单命令模式」）；面板对两种错误码都降级；打开失败且不会自动恢复时显示原因与下一步，不再原地转圈。
- **终端**：实体键盘映射（方向 / Home / End / 翻页 / Tab / Esc / Ctrl / Alt 组合 / F1–F12）；关闭输入法自动纠错与大写锁定；Ctrl 锁存后误触数字 / 空白 / 中文不再崩溃；长按弹菜单（落在网址上：打开 / 复制链接；其它位置：复制整行 / 粘贴 / 复制当前屏幕）；附加键改为固定两行、每键等宽（ESC / - / HOME / ↑ / END / PgUp 与 TAB / Ctrl / Alt / ← / ↓ / → / PgDn，方向键不用横向滑动去找）；音量减键在终端里当 Ctrl 用（按住音量减再按字母，设置里可关）；双指缩放调字号；「清屏」同时让 shell 重绘（发送 Ctrl-L）；网格只在内容变化时重绘（其它面板的操作不再连带重画终端）。新增 `HardwareKeysTest`。
- **启动动画（深渊龙卷）**：打开面板连接终端时播放逐帧 ASCII 动画：实心的漏斗状旋涡（按涡面位置着色，亮带随帧转动，越往下越暗，涡口是亮环包着黑洞）、被吸入的碎屑、向中线收束后一道闪光，字幕行带进度条；落幕后显示静态标志（Tux 企鹅 + ABYSS 字标，按屏幕宽度自动选择并排 / 堆叠 / 迷你字型）。播放期间终端输出先暂存、落幕后按原顺序放出；点终端 / 按键 / 清屏即可跳过，设置里可关闭、可重播。动画全程不滚动屏幕，作图只用 ASCII 可打印字符与 256 色索引（等宽字体缺字时不会错位）。新增 `TerminalSplashTest`。
- **终端视图重做（原生自绘）**：终端画面与输入不再架在 Compose 的透明文本框上，改为纯 Android 的 `TerminalView`：自接输入连接（`TYPE_NULL`，不组词、不纠错、不预测，文本与删除事件直达宿主），实体键盘在视图内映射为终端序列；Paint 按格绘制，宽字符 / 非 ASCII 字符逐个按列定位（回退字体字宽不一致也不错位）；光标闪烁；拖动查看回滚带惯性；程序开启鼠标上报时手势发滚轮事件，备用屏幕（less / man）里发上下方向键；终端输出按帧合并、不再触发 Compose 重组；回滚历史 2000 行；标题栏跟随程序设置的窗口标题；附加键新增 Ctrl-C。终端固定深色底（ANSI 亮色在浅底上无法阅读）。
- **终端应答**：模拟器补齐光标位置 / 状态 / 设备属性 / 窗口尺寸查询的应答（vim、less、zsh 主题靠这些应答定位，没有应答会等到超时），以及焦点事件、鼠标模式、REP、反向制表、不可见 / 删除线属性、序列中途 ESC / CAN 的处理。新增 `TerminalProtocolTest`。
- **输入 / 输出修复**：按住退格只删一个字符（多次退格此前被合并成一次）；Alt+字母按 xterm 惯例发小写；单命令模式下点网格不再弹出键盘、不再把每个字母当成一条命令执行；单命令输出补回车换行（此前逐行右移成阶梯）并按 UTF-8 完整解码分块；会话打不开时停止自动重连并显示原因（此前只弹提示、页签无限重连）。
- **界面按 M3 列表式重做**（对照 Material Design 3 的列表 / 顶部应用栏 / 设置项规范，以及 Termux、Andronix、proot-distro 这类安卓 Linux 应用的通行做法）：底部导航收为「终端 / 软件包 / 文件 / 设置」四页，默认落在终端；设置页不再是层层卡片，而是「分区标题 + 列表项」（系统 / 终端 / 高级 / 关于）：开关用 Switch（整行可点）、单选项在对话框里用单选按钮并把当前值写在列表项上，一句话说得清的设置不再配长说明；状态区只在需要用户处理时出现（安装中显示真实进度、未就绪给出「重试」、受阻给出授权指引），一切正常时不占位置。各页签的操作收进顶栏（终端：清屏 / 重启 Shell、动画播放时「跳过动画」；软件包：更新索引 / 全部升级；设置：刷新），页面里不再各摆一排按钮；软件包页只剩搜索框与「已安装 / 搜索结果 / 套件」分段按钮，列表通栏铺满（此前外层与列表项各留 16dp，文字缩在中间）；文件页改用目录 / 文件图标（不再用表情符号）、路径行带「上一级」与刷新，导入文件 / 新建目录收进右下角的「+」，导入的文件与目录里已有文件同名时先确认再覆盖；空状态统一成居中的一句提示。去掉假进度条（未就绪时恒 35%）与重复的入口；不再向用户展示 `PROOT_USERLAND`、`EXEC · PTY · …`、`HOST_API`、工单号等开发者术语。清理软件包下载缓存按发行版执行（apk cache clean / apt-get clean），结果经提示条反馈；上一个操作还没结束时再次点击不再被悄悄丢弃，而是提示「还在进行」。
- **自检文案诚实化**：自检只能证明「沙箱内引擎没起来」，证明不了原因；不再把「ptrace 被拦」写成既定事实。
- **软件包页**：安装 / 卸载 / 更新 / 升级的输出流式显示在日志区并显示**末尾**几行（结论与报错都在最后）；更新索引 / 全部升级如实报告退出码；卸载需确认；搜索为空时按索引是否已初始化给出准确提示。
- **文件页**：目录清点改用 `stat`（按制表符分隔，名称里的空格不再被拆散）；导出改用截断写（`wt`）。
- **软件包页新增「套件」栏**：常用套件一键安装 / 卸载（Python、Node.js 22、C/C++ 工具链、Git、网络工具、终端增强、Rust、Go、Java 运行时；包名逐一核对自 Alpine 3.22 的 aarch64 源）；**一键部署 OpenCode**（npm 上的 musl 二进制包，不依赖 Node，自动补装其依赖的 `libstdc++`）与 **DeepSeek Harness**（自带 SHA-256 校验的 Node.js 24.24.0 musl 运行时 —— Alpine 3.22 源里的 Node 22 / 23 不满足其 `^24.22.3` 要求）；部署完成后可一键「终端启动」；npm 一键切换国内源 / 恢复官方源；设置页可清理软件包下载缓存。下载源国内镜像在前、官方源在后，网络不稳时可先把安装包导入工作区再部署。部署脚本在同版本 Alpine 3.22 musl 环境里实测通过（opencode 1.19.6、dsh 0.4.0-rc.2，`dsh web` 可启动）。新增 `SuiteCatalogTest`。
- **可选 Linux 发行版（Alpine / Ubuntu）**：设置页新增「Linux 发行版」，可在 Alpine 3.22（随包、apk）与 Ubuntu 24.04 LTS（首次使用时从镜像站下载约 30 MB 基础镜像、apt，支持断点续传与摘要校验）之间切换，切换即重装系统（工作区文件保留）。软件包页的搜索 / 安装 / 卸载 / 更新 / 套件按发行版使用各自的包管理器，Ubuntu 套件的包名逐一核对自 noble 的 arm64 源；一键部署脚本按系统的 C 库自动选择 musl / glibc 构建（Ubuntu 上 Node 取官方构建、国内镜像在前）。安装过程显示真实的阶段与下载百分比（不再是假进度）。Ubuntu 镜像里没有 CA 证书，apt 源默认走 http（apt 仍按 GPG 签名校验索引）。Shizuku 执行方式暂不支持 Ubuntu。新增 `DistroTest`。
- **插件不再是桌面应用**：清单去掉 LAUNCHER 入口，安装后桌面不再多出一个图标，只从宿主内打开（宿主侧配套改动见 Abyss-Tools#536）。
- **稳定性 · 系统子进程限制**：Android 12 起系统会把应用派生的子进程限制在 32 个以内、并杀掉持续占用 CPU 的进程，npm 安装、AI 助手等任务会因此莫名中断。设置页新增「系统子进程限制」：读取系统开关的当前状态；已授权 Shizuku 时一键关闭（按版本执行有序命令 —— Android 12 / 12L 额外停掉 device_config 的云端同步并抬高上限），没有 Shizuku 时给出开发者选项 / 无线调试的手动步骤；多数设备关闭后需重启手机才生效 —— 这期间如实显示「已关闭，重启手机后生效」，重启过才显示「已关闭」（记录关闭时刻的开机计时与墙上时钟，进程被回收也记得）。新增可选的「息屏继续运行」开关（持有部分唤醒锁，默认关闭）。新增 `PhantomProcessGuardTest`。
- **终端网址**：长按终端里的网址（跨自动换行的也能整条识别，句尾标点不混入）弹出「打开链接 / 复制链接 / 复制整行」；DeepSeek Harness 启动后打印的带 token 地址可以直接打开。新增 `TerminalLinksTest`。

> 说明：QEMU / UML 域仍是声明能力；设备上的实际运行表现（ptrace 策略、Shizuku 授权、PTY 交互、`apk` 网络）仍需真机验证，CI 只覆盖编译与 JVM 单元测试。

## v0.6.0（2026-12-26）

**面板全面完善 + 常驻服务进程原语（SERVICE_LIFECYCLE 在 PRoot 域落地）+ 修复「会话打不开」缺陷**（HOST_API v3；`minHost` 保持 2，v1 能力描述逐字节不变）。

- **修复（安装 → 打开会话即失败）**：`RuntimeKernel.descriptor()` 构造 v3 能力描述符时漏传 `features` 全集（缺省空集），而描述符构造器要求全集必含 `EXEC` —— 此前**每次 `openSession` 都在构造期抛 `IllegalArgumentException`**，面板终端 / 软件包 / 文件与消费方（应用构建器）的会话全部打不开。现按「各域声明特性的并集」填充全集，与 `plugin.json` / 夹具口径一致。
- **真·终端模拟器**：`:session` 新增 `TerminalEmulator`（VT100 / xterm 常用子集：光标移动、擦除、行 / 列增删、滚动区域、备用屏幕、SGR 加粗 / 下划线 / 反色 / 256 色 / 真彩色、宽字符、OSC 标题）与 `TerminalInput`（方向键 / Home / End / 翻页 / Ctrl 组合键 / 括号粘贴）。面板终端改为按网格逐行绘制的终端视图：字号随设置、行列数按实际宽度自动计算并同步 PTY 尺寸（`resizePty`）、附加按键栏（ESC / Tab / Ctrl / 方向键 / 翻页等）、软键盘直接输入、Ctrl 锁存组合、粘贴。此前只是「剥掉转义序列的纯文本」。
- **常驻服务进程**：`ILinuxSession` 追加 `startProcess / getProcess / stopProcess / listProcesses`（追加在 `close` 之后，既有事务号不变）与 `ProcessStatusData`。常驻进程不占用会话的串行 exec 槽位、不设超时、自成进程组，关闭会话时整组回收；每个进程保留有界日志尾部。`linux-runtime-v2` 描述符中 PRoot 域的 `SERVICE_LIFECYCLE` 由「规划中」转为「已实现」。持有 `EXEC` 特性即可调用。
- **软件包面板**：结构化的搜索结果与已安装列表（名称 / 版本 / 描述分离），新增「更新索引」（`apk update`）与「全部升级」（`apk upgrade`），安装 / 卸载有进度与结论。
- **文件面板**：新增重命名、删除、属性查看、文本预览、多文件导入、目录打包导出（tar.gz），面包屑路径与排序。
- **状态面板**：存储占用（根文件系统 / 工作区）、终端字号设置、M3 大标题栏与更清晰的状态卡片。
- **单测**：`TerminalEmulatorTest` 覆盖换行滚动、擦除、颜色、光标、备用屏幕、宽字符与缩放等 30 项。

> 说明：QEMU / UML 域仍是声明能力；设备上的实际运行表现（ptrace 策略、Shizuku 授权、PTY 交互、`apk` 网络、常驻进程）需真机验证，CI 只覆盖编译与 JVM 单元测试。

## v0.5.0（2026-12-21）

**Abyss Substratum（深渊基岩）M0：v3 契约族落地 —— 能力描述符 / 协商 / 扩展点 / 常驻子态 / 错误码分级，并修复「安装 → 启动 → 运行」走查缺陷**（HOST_API v3；`minHost` 保持 2，v1 能力描述逐字节不变）。

- **能力描述符（FR-001）**：`:runtime-api` 新增 `CapabilityDescriptor` / `DomainDescriptor`（注册表式执行域）与 `CapabilityDescriptorParser`。`plugin.json` 在保留 `capabilities["linux-runtime-v1"]` 的同时新增 `capabilities["linux-runtime-v2"]`（`hostApi = 3`），`provides` 同时声明 `linux-runtime-v1`（稳定）与 `linux-runtime-v2`（预览）。QEMU / UML 两个尚未随版本提供的域以 `implemented = false` 如实标注，`plannedFeatures` 标出规划中特性，不再把声明能力伪装成可用能力。
- **协商替代硬拒（FR-005）**：`CapabilityNegotiator` 给出放行 / 降级 / 预览档 / 拒绝四种结论；降级必附可用能力清单（`X_NEG_HOST_API_DEGRADED`），未提供特性点名拒绝（`E_FEATURE_UNSUPPORTED` / `E_DOMAIN_UNAVAILABLE`）。`RuntimeKernel.openSession` 改经协商器裁决，QEMU 沿用 `E_VM_TCG_UNAVAILABLE`，消费方按码路由不受影响。
- **扩展点契约（FR-002）**：`ExtensionPointType` 十类白名单封顶、`ExtensionDeclaration` / `SlotDescriptor`（六个槽位，含非界面扩展点专用的 `service` 槽）。本插件以 `plugin.json.extensions[]` 声明五个扩展点（环境状态 / 交互终端 / 软件包 / 文件 / 关于与许可），面板 `MainActivity` 支持 `ACTION_EXTENSION_OPEN` + `extensionId` 直接打开对应面板。
- **常驻子态（FR-004）**：`ResidentMeta` / `PortRule`（仅回环 + 高位端口）/ `BackoffPolicy`（15s ×2 封顶 300s）。常驻是 READY 的可逆子态，顶层状态恒为 10 态；`SessionGate` 新增 `ENTER_RESIDENT` / `EXIT_RESIDENT` / `RESTORE` 三个操作（仅 READY 放行），`:session` 新增 `ResidencyEngine`（有界重启，耗尽报 `X_RES_RESTART_EXHAUSTED` 并停止自动重启）。单测以 10 态 × 13 操作 = 130 格逐格断言门禁矩阵。
- **错误码分级（FR-006）**：`AbyssErrorCodes` 新增 `E_DOMAIN_UNAVAILABLE` 与 `X_EXT_*` / `X_NEG_*` / `X_RES_*` 三组分级码（共 14 条），v1 稳定档 43 条原样保留。
- **执行域**：`RuntimeDomain` 增 `UML_GUEST`（`guest-uml`），`Feature` 增 `RESIDENT_SESSION` / `REAL_KERNEL` / `PRIVATE_NETSTACK` / `SERVICE_LIFECYCLE`；QEMU 冷启动预期统一为 180000ms（收口此前 20000 与 180000 并存的口径矛盾）。
- **面板**：新增「软件包」页签（`apk` 搜索 / 安装 / 卸载 / 已安装列表）与「文件」页签（工作区浏览、经系统文档选择器导入导出、新建目录）。终端、软件包、文件三个面板共用同一个本地会话工作区；状态页新增「重置环境」。终端在新输出到达时自动滚到底部，自检占用后台线程时自动重试连接。
- **修复（安装 → 启动 → 运行走查）**：
  - 镜像源、「优先使用 Shizuku」、「保留会话工作区」三项设置改为持久化（此前只存在内存里，进程被回收后全部回到默认值）。
  - 移除未登记错误码 `E_PTY_FAILED`（违反 DC-102「错误码必须登记」），改用 `E_RUNTIME_UNAVAILABLE`。
- **门禁与迁移**：新增 `tools/extension_point_lint.py`（扩展声明 schema / 类型与槽位白名单）、`tools/capability_compat.py`（v1 描述冻结基线 + v2 描述符夹具镜像 + 未知键前向兼容）、`tools/migrate_v3.py`（plugin.json v2 ⇄ v3，幂等且可反向，非缺省增量拒绝回滚）、`tools/apk_size_gate.py`（APK ≤ 300MB 与逐组件体积清单），全部带 `--self-test` 并接入 CI；契约夹具落 `tools/tests/fixtures/`。

> 说明：QEMU 完整系统域与 UML 真内核域仍是声明能力，打开会分别返回 `E_VM_TCG_UNAVAILABLE` 与 `E_DOMAIN_UNAVAILABLE`；常驻会话、端口转发、快照的引擎实现留待 M1。设备上的实际运行表现（ptrace 策略、Shizuku 授权、PTY、`apk` 网络）需真机验证，CI 只覆盖编译与 JVM 单元测试。

## v0.4.0（2026-12-06）

**M1 运行链路打通：随包载荷 → 宿主自检 → 可用会话 → 面板终端**（HOST_API v2，能力 id 仍为 `linux-runtime-v1`）。

- **随包载荷**：PRoot 引擎（版本见 `assets/engine/VERSION`）与 Alpine 3.22.8 aarch64 根文件系统直接打进 APK（`assets/engine/proot`、`assets/rootfs/alpine-minirootfs-3.22.8-aarch64.tar.gz`）。首次启动由 `TarExtractor` 安全解包：条目数与总字节上限、路径穿越与软链逃逸拒绝、稀疏文件拒绝、设备与管道文件跳过；整包 sha256 逐字节校验通过后才落盘。
- **双执行宿主**：应用沙箱优先（原生助手 `libabyss_linux_pty` 提供 PTY 与管道派生）；沙箱内 ptrace 被 ROM 拦截时改由 Shizuku 用户服务（uid 2000）在 `/data/local/tmp/abyss-linux` 部署同一份载荷并代为派生进程。两条路径的结论由 `EngineProbe` 给出带错误码的人话提示，不再把失败吞成「运行时不可用」。
- **会话实现**：`LinuxSessionImpl` 落地 `exec` / `openPtyFd` / `resizePty` / `closePty` / `writeFile` / `readFile`；每个入口都重新校验 grant 与调用方身份（driver 包名 + 签名摘要 + 会话钉扎）；同一会话 exec 串行，并发请求返回 `E_CONCURRENT_LIMIT`；状态变化经回调通知；关闭时整组终止进程并回收工作区（可设置为保留）。
- **运行时入口**：`LinuxRuntimeService` 改为前台服务，只响应 `com.abyss.tools.plugin.action.LINUX_RUNTIME`；`openSession` 仅对深渊工具主壳开放，且必须携带宿主签发的 grant，grant 中的调用方即会话的 driver。
- **Material 3 面板**：状态 / 终端 / 关于三个页签——内置组件状态、执行宿主与自检结论、Shizuku 授权、apk 镜像源切换（官方 / 清华 TUNA / 中科大 / 阿里云）、「优先使用 Shizuku」与「保留会话工作区」开关，以及一个直接读写 PTY 的交互终端（发送命令、Ctrl-C、清屏、重连）。
- **契约**：`ILinuxSession` 去掉 `openPty()`，改为直接返回 `ParcelFileDescriptor` 的 `openPtyFd(cols, rows, grant)`，其余方法签名不变。
- **CI**：APK 载荷清单检查同时接受 `.tar` 与 `.tar.gz` 形态的根文件系统条目。

> 说明：QEMU 完整系统域仍是声明能力；本版本打开 QEMU 会话会返回 `E_VM_TCG_UNAVAILABLE`，请使用 PRoot 用户态域。设备上的实际运行表现（ptrace 策略、Shizuku 授权、PTY）需在真机验证，CI 只覆盖编译与 JVM 单元测试。

## v0.2.0（2026-11-22）

**M0 契约与骨架首版落地**（HOST_API v2）。

- **新建仓库**：按 `ADDING_PLUGINS.md` 7 步接入插件中心；`plugin.json` v2 形态 —— `minHost=2`、`provides=[linux-runtime-v1]`（since 0.2.0 / stable）、`capabilities` 能力描述（双执行域 / arm64 / 限额 / 授权中介）、`assetChannel` 指向 `abyss-asset-v1` 大资产通道。
- **Shizuku 统一授权**：本插件为全生态唯一 `shizuku.ownAuth` 持有方（原应用构建器与虚拟机插件的两次授权收敛为一次）。
- **资产契约**：`assets/index.json`（`abyss-asset-v1` schema 定稿，首个资产随 M1 发布管线入库）；`tools/validate_assets.py` CI 门禁（字段完整性 / 64 位 sha256 / 分卷连续性 / URL 域白名单 / minPlugin 语义 / 模板许可纪律）。
- **Gradle 多模块骨架**：`:app`（插件 APK · `LinuxRuntimeService` 骨架 + AIDL 契约编译）与 `:runtime-api`（纯 JVM 契约模型：RuntimeDomain / SessionState / Feature / SessionSpec / ExecCommand / SessionGrant / RuntimeInfo / 统一错误码表 / 能力描述 JSON 解析，全部可 `./gradlew test` 纯 JVM 单测）。AIDL 单一事实源位于 `:runtime-api/src/main/aidl`，`:app` 经 sourceSet 引用编译，禁止拷贝（DC-101 AC-004）。
- **CI**：`plugin-ci.yml`（validate_plugin + validate_assets + Gradle assembleDebug/Release + 单测 + apksigner 指纹门禁可选步）。
- **架构文档**：`docs/ARCHITECTURE.md` 承接自应用构建器仓迁入的「底座层」章节并扩写双执行域与模块地图（ADR-100 D-1/D-2）。

对齐规格：`ADR-100` / `SRS-102` / `ARC-100` / `ARC-101` / `DC-100` / `DC-101` / `DC-102` / `ENG-100` / `LIN-003`（契约部分）。

## v0.3.0（2026-11-28）

> 深挖第三轮加固（G-1 门禁修正 + 工具链门禁三源钉一 + M1 纯 JVM 模块批次）。

**M0 阻塞项 G-1 收口（ARC-104 §6，2026-11-28）：exported 服务的调用方签名硬门禁**

- `:runtime-api` 新增 `HostCallerTrust`（纯 JVM）：调用方可信 = uid 包集合**恰为**宿主包 `com.abyss.tools` ∧ 签名证书 SHA-256 命中宿主发布者指纹（与主仓 `PublisherSignatures.PINNED_SHA256` 同一常量，冒号 / 大小写形态归一化）；共享 uid 多包、第三方包、空签名、非法形态一律不可信（fail-closed，不读 Intent extras、不接受自报包名）
- `:app` 新增 `HostCallerGuard`：`Binder.getCallingUid()` → `getPackagesForUid` → `SigningInfo`（API 28+，`GET_SIGNATURES` 双标志兜底 26/27）→ 摘要比对；`LinuxRuntimeBinder` 的 `ping` / `getRuntimeInfo` / `openSession` 每个入口先 `requireTrustedCaller()`，第三方调用抛 `E_DIRECT_BIND_DENIED`（人话提示 + AILD 传播通道与 openSession 一致）；guard 未接线时 fail-closed 拒绝
- 校验点在 AIDL 方法体而非 `onBind`：onBind 由 system_server 转发，`Binder.getCallingUid()` 取到的是系统 uid；onBind 保留 action 校验
- 不采用 Manifest `android:permission` 指向宿主声明的 signature 级权限作为主门禁（自定义权限名无归属保证，存在 permission squatting 风险）；进程内签名校验不依赖安装顺序，后续可与该层叠加
- 单测：`HostCallerTrustTest` 7 例（宿主指纹命中 / 冒号形态等价 / 共享 uid / 第三方直连 / 指纹不符 / 空与非法形态 / 证书摘要互逆）

**深挖第三轮 G-1 修正（NG-1~NG-9，2026-11-28）**

- `NG-1`：`HostCallerGuard` 签名读取按 `Build.VERSION.SDK_INT >= 28` 分支 —— 旧实现直读 `PackageInfo.signingInfo`（API 28+ 字段），在 minSdk 26/27 的 Android 8.x 上 `getfield` 抛 `NoSuchFieldError` 被 runCatching 吞成空签名集，**合法宿主被全量拒绝**（fail-closed 方向对但把真宿主关在门外）；现 26/27 走 `signatures` 旧字段
- `NG-2`：签名集**只认当前签名者**（apkContentsSigners / signatures）—— 不再以 `hasMultipleSigners()` 为条件并入 `signingCertificateHistory`（语义错位：正确条件是 hasPastSigningCertificates，且多签名者场景 history 恒为 null）；历史 / 轮换证书不参与可信判定，宿主轮换时双方 pin 同步更新
- `NG-3`：Guard 改构造注入（uid→包集合 / 包→摘要集两个查询函数）—— 判定链（uid 反查 → 摘要汇集 → isTrustedHost）可纯 JVM 全量断言；新增 `HostCallerGuardTest` 7 例（第三方 / 共享 uid / 指纹不符 / 多签名者任一命中 / 查询异常 / 未知 uid / 摘要形态锚）
- `NG-4`：异常 message 携 `[E_XXX]` 码前缀（`Diagnostic.machineHint`）—— 跨进程调用方按码路由而非字符串匹配人话；`E_DIRECT_BIND_DENIED` 改抛 `SecurityException`（语义对齐），`E_RUNTIME_UNAVAILABLE` 同步前缀化
- `NG-5`：`LinuxRuntimeService` 版本兜底 `"0.2.0"` 硬编码改诚实 `"0.0.0"` —— 三源漂移面收敛为 CI 钉一
- `NG-6`：`DomainProbe.parseOutcome` 移除 manufacturer 前缀先验否决 —— 旧实现把 ColorOS < 15 的 OPPO/OnePlus/Realme 与未受限荣耀机型整套拒掉（规格语义是「ColorOS 15/16」版本级清单）；探测输出为唯一判定权威，清单降级为 romHint 预警（版本级细化留 M1 T-015 系统属性指纹）；顺手修正 `honhor` 拼写死前缀
- `NG-7`：`LedgerEntry` 增 `type` 字段、`QuotaPolicy` 的「至少保留 1 个可用 rootfs」按种类计数 —— 旧实现数全部 READY 条目，混合资产（rootfs + image/toolchain）下唯一 rootfs 可被 LRU 误回收（数 GB 重下）；新增混合资产回归锚
- `NG-8`：版本三源钉一 —— `make_patch.py` 同步升版 `app/build.gradle.kts versionName`、`validate_plugin.py` 新增 versionName == plugin.json.version 断言（旧实现从不校验 Gradle 侧，APK 与插件中心读到不同版本）
- `NG-9`：`make_patch.py` 对已存在的 `## v<to>` 条目直接 die —— 旧实现静默跳过写入，工作树预填条目让发布 notes 分叉且门禁绿灯

**M1 核心模块落地（PLAN-100 T-012~T-018 的纯 JVM 面）。**

- `:session`：RuntimeSession 状态机（10 状态 + 迁移表 + 状态×操作门禁，ARC-101 §2）、工作区 canonical 断言器（穿越/绝对路径/软链逃逸拒收）、引用计数引擎（60s 延迟回收 + 复用取消回收）
- `:asset`：abyss-asset-v1 契约模型（整像 + 分卷双层 sha256 / 分卷连续性 / 许可必填 / URL 域白名单）、账本（9 状态）、配额 LRU 清理计划（90% 水位 / 引用保护 / ≥1 rootfs 保留 / 审计记录）、断点续传计划
- `:probe`：探测降级决策树（uid2000 / app_sandbox / NEED_SHIZUKU / PLATFORM_BLOCKED 标签，LIN-004 §5.4）+ 已知受限 ROM 清单 + 探测输出 fail-closed 解析（承接自应用构建器 m1-scaffold 的 DegradeChain/BaseProbe 设计，ADR-100 D-3 / ARC-103 M-2 迁出署名）
- `:shizuku`：授权状态机（5 状态转移纪律）+ `LinuxCommands` 指令编排（argv 数组纪律 / `requireSafeToken` 白名单 `[A-Za-z0-9._:-]` 就地拒绝 / `shellQuote` 单引号转义）
- `:domain-proot`：PRoot 启动 argv 组装（-R/-0/-w/-b + argv 命令）+ 会话环境白名单
- `:domain-qemu`：三档位（LOW/MID/HIGH）+ 60% 内存预算 + HIGH 4GB 门槛 + VNC 回环策略 + 快照元数据 + qemu argv 组装（TCG/virt/9p/slirp）

对齐规格：`ARC-101` / `LIN-001~005` / `DC-102` / `PLAN-100 T-012~T-018`。
