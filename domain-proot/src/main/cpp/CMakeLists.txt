cmake_minimum_required(VERSION 3.22.1)

# libabyss_linux_pty：进程派生助手（setsid 进程组 + PTY / 管道 stdio）。
# 16KB 页对齐（N-CMP-003）：NDK r27 尚未默认，显式链接选项钉死。
project(abyss_linux_pty CXX)

add_library(abyss_linux_pty SHARED spawn_helper.cpp)

target_compile_options(abyss_linux_pty PRIVATE -Wall -Wextra -fvisibility=hidden)
target_link_options(abyss_linux_pty PRIVATE
        -Wl,-z,max-page-size=16384
        -Wl,-z,common-page-size=16384)
