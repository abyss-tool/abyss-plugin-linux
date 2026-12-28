import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// 运行时载荷目录：tools/build_engine.sh 的产物（PRoot 引擎 + Alpine 最小根文件
// 系统 + 许可文本）。目录整体并入 assets 源集 —— 载荷随 APK 分发，安装后
// 首次启动解包到应用私有目录，运行期不依赖任何网络下载。
val engineAssetsDir = rootProject.file("build/engine/assets")

// 载荷清单缺失即构建失败（fail-closed）：绝不产出「装了却不能跑」的 APK。
val enginePayloadFiles = listOf(
    "engine/proot",
    "engine/VERSION",
    "rootfs/alpine-minirootfs-3.22.8-aarch64.tar.gz",
)

val verifyEnginePayload by tasks.registering {
    description = "校验 tools/build_engine.sh 的运行时载荷已就位"
    doLast {
        val missing = enginePayloadFiles.filterNot { engineAssetsDir.resolve(it).isFile }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "运行时载荷缺失：$missing —— 先执行 bash tools/build_engine.sh",
            )
        }
    }
}

tasks.named("preBuild") { dependsOn(verifyEnginePayload) }

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.abyss.plugin.linux"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.abyss.plugin.linux"
        minSdk = 26
        // targetSdk 钉 28（与主壳同款纪律）：Linux 引擎是 Termux 血统的
        // 执行类应用 —— untrusted_app_29+ 域的 W^X 强制会击杀 PRoot 的
        // execve。本项目经 GitHub Releases 侧载分发，不受 Play 政策约束
        //（详见主仓 docs/ANDROID_COMPAT.md / N-CMP-001 / SEC-007）。
        targetSdk = 28
        versionCode = 5
        versionName = "0.6.0"
    }

    // ── AIDL 契约编译：单一事实源在 :runtime-api/src/main/aidl ──────────
    // 本模块只编译不拷贝（DC-101 FR-006 / AC-004：ILinuxRuntime.aidl 在
    // 组织内仅存在于 :runtime-api）。宿主与构建器未来以 compileOnly
    // 构件消费同一目录。
    sourceSets.getByName("main").aidl.srcDir("../runtime-api/src/main/aidl")

    // 运行时载荷（PRoot / Alpine rootfs / 许可文本）并入 assets 源集。
    sourceSets.getByName("main").assets.srcDir(engineAssetsDir)

    buildFeatures {
        aidl = true
        compose = true
    }

    // ── 发布签名（M1 接入 secrets 后生效；本仓 skeleton 期不持有材料）──
    // CI：GitHub Actions secrets（ABYSS_KEYSTORE_B64 解码临时文件 + 口令
    // 环境变量）；材料缺失时 release 降级为未签名产物，编译门禁照常。
    val releaseKeystoreFile = (project.findProperty("abyssKeystoreFile") as String?)
        ?: System.getenv("ABYSS_KEYSTORE_FILE")
    val releaseStorePassword = (project.findProperty("abyssKeystorePassword") as String?)
        ?: System.getenv("ABYSS_KEYSTORE_PASSWORD")
    val releaseKeyAlias = (project.findProperty("abyssKeyAlias") as String?)
        ?: System.getenv("ABYSS_KEY_ALIAS") ?: "meng411722"
    val releaseKeyPassword = (project.findProperty("abyssKeyPassword") as String?)
        ?: System.getenv("ABYSS_KEY_PASSWORD")
    val releaseSigningReady = releaseKeystoreFile != null && file(releaseKeystoreFile).exists() &&
        !releaseStorePassword.isNullOrBlank() && !releaseKeyPassword.isNullOrBlank()

    signingConfigs {
        if (releaseSigningReady) {
            create("release") {
                storeFile = file(releaseKeystoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                // keystore 为 PKCS12(python cryptography 产,30 年自签)
                storeType = "PKCS12"
                // minSdk 26：v2/v3 全覆盖，v1 关闭（与主仓同款决策，评审 #14）
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            signingConfig = if (releaseSigningReady) signingConfigs.getByName("release") else null
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    lint {
        // targetSdk=28 是刻意工程决策（W^X）；侧载渠道语义不适用，显式关闭
        disable += "ExpiredTargetSdkVersion"
    }

    // 16KB page size（Android 15 起部分设备强制）：原生库（PTY 派生助手）
    // 由 NDK r27 默认 16KB 对齐，APK 内按 N-CMP-003 以 useLegacyPackaging=false
    // 页对齐打包（LIN-001 C-7：CI 以 zipalign -P 16 门禁复核）。
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }


    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":runtime-api"))
    // 原生库 libabyss_linux_pty（进程组派生 + PTY / 管道 stdio）随 APK 入包。
    implementation(project(":domain-proot"))
    // 会话内核依赖的纯 JVM 模块与 Shizuku 用户服务模块。
    implementation(project(":session"))
    implementation(project(":asset"))
    implementation(project(":probe"))
    implementation(project(":shizuku"))
    // Material 3 面板（Compose BOM 与主仓同线）。
    implementation(platform(libs.compose.bom))
    // N-APR-001：外观契约镜像（abyss-appearance-v1）序列化。
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation(libs.compose.material3)
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    // 看板导航与状态卡片用到的少量图标（Home / Build / Info / Lock / Refresh / Settings）。
    implementation(libs.compose.material.icons.core)
    implementation(libs.activity.compose)
    implementation(libs.androidx.core.ktx)
    testImplementation(libs.junit)
}
