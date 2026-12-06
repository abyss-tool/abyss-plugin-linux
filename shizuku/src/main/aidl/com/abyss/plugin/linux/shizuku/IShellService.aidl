package com.abyss.plugin.linux.shizuku;

import android.os.ParcelFileDescriptor;

/**
 * 运行在 Shizuku 服务端（uid 2000）的用户服务：部署引擎与根文件系统，并按
 * argv 派生进程。所有入参都来自本插件进程；路径类参数必须落在
 * /data/local/tmp/abyss-linux 内，其余一律拒绝。
 */
// 方法事务 id 必须全有或全无（aidl 编译器要求）；destroy 固定为 Shizuku 约定的 16777114。
interface IShellService {
    /** 部署引擎与根文件系统（按哈希戳幂等）；返回 ShellUserService.CODE_*。 */
    int prepare(String apkPath, String rootfsSha256, String engineSha256, String repositories) = 1;

    /** 派生进程（setsid 自成进程组）并接线三路管道；返回首进程 pid，≤0 表示失败。 */
    int run(in String[] argv, in String[] env, String cwd, String pidFile,
            in ParcelFileDescriptor stdin, in ParcelFileDescriptor stdout,
            in ParcelFileDescriptor stderr) = 2;

    /** 等待 [run] 返回的 pid 退出，回传退出码；进程未知返回 -1。 */
    int waitFor(int pid) = 3;

    /** 整组终止。 */
    void kill(int pid) = 4;

    /** 在部署目录内创建目录（工作区）。 */
    int mkdir(String path) = 5;

    /** 递归删除部署目录内的路径（工作区回收）。 */
    int remove(String path) = 6;

    void destroy() = 16777114;
}
