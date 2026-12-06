import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

// :domain-proot —— PRoot 引擎启动编排 / 进程派生助手（原生库）。
// 原生库 libabyss_linux_pty（进程组派生 + PTY / 管道 stdio）随 APK 分发；
// PRoot 引擎本体由 tools/build_engine.sh 构建后经 :app 的 assets 入包。
android {
    namespace = "com.abyss.plugin.linux.domain.proot"
    compileSdk = 36
    ndkVersion = "27.3.13750724"

    defaultConfig {
        minSdk = 26
        // 引擎与根文件系统均为 aarch64，原生库只出 arm64-v8a。
        ndk {
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                // libc++ 静态链接：不向 APK 引入 libc++_shared.so（少一个 16KB
                // 对齐面），原生库自包含。
                arguments += listOf("-DANDROID_STL=c++_static")
                cFlags += "-D_FILE_OFFSET_BITS=64"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.5"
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
    api(project(":runtime-api"))
    implementation(project(":session"))
    testImplementation(libs.junit)
}
