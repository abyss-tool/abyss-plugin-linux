// ILinuxSession.aidl —— 消费方唯一可持有的会话句柄（DC-101 §4）。
//
// 不变式：
//  - 所有方法携带 SessionGrant；服务端每次校验签名/包名/nonce/
//    expiry/sessionId 五元组（DC-101 §4 不变式）；
//  - exec 在会话内串行；并发第二个返回 E_CONCURRENT_LIMIT；
//  - 输出单流上限 1MB，truncated 如实回传；
//  - 任何方法失败返回带 code 的 Diagnostic（经 RuntimeSessionData/
//    ExecResultData 携带），不抛异常穿透 UI。
package com.abyss.plugin.linux.runtime;

import android.os.ParcelFileDescriptor;
import com.abyss.plugin.linux.runtime.RuntimeSessionData;
import com.abyss.plugin.linux.runtime.ExecCommandData;
import com.abyss.plugin.linux.runtime.ExecResultData;
import com.abyss.plugin.linux.runtime.SessionGrantData;
import com.abyss.plugin.linux.runtime.PtyHandleData;
import com.abyss.plugin.linux.runtime.ILinuxSessionCallback;
import com.abyss.plugin.linux.runtime.IOutputSink;
import com.abyss.plugin.linux.runtime.ProcessStatusData;

interface ILinuxSession {
    RuntimeSessionData getState();

    /** argv 数组命令（禁止 shell 字符串拼接 —— 从根上消除注入面）。 */
    ExecResultData exec(in ExecCommandData cmd, in SessionGrantData grant, in IOutputSink sink);


    /**
     * v1 增补（向后兼容，DC-101 §5）：PTY 主侧以 ParcelFileDescriptor 回传。
     * PtyHandleData.fd 是 Int，无法跨进程传递 —— 消费方（宿主终端）需要直接
     * 读写主侧 fd 才能获得逐键响应，故主侧 fd 经 PFD 传递；ptyId 语义同上。
     *
     * v2 修订：返回值改为 PtyHandleData（ptyId + 主端 PFD）。此前只回传
     * PFD 导致消费方拿不到 ptyId，无法调用 resizePty / closePty —— 窗口
     * 尺寸打开后无法调整（终端页已知缺口）。fd 字段保留但恒为 -1（占位，
     * 实际描述符在 masterPfd 字段经 PFD 通道传递）。
     */
    PtyHandleData openPtyFd(int cols, int rows, in SessionGrantData grant);

    /** v1 增补：PTY 窗口尺寸同步（TIOCSWINSZ，SIGWINCH 送达前台进程组）。 */
    void resizePty(String ptyId, int cols, int rows, in SessionGrantData grant);

    /** v1 增补：关闭 PTY 并回收其进程组（终端页面退出时调用）。 */
    void closePty(String ptyId, in SessionGrantData grant);

    /** 工作区文件写入（relativePath 白名单 + canonical 断言）。 */
    void writeFile(String relativePath, in ParcelFileDescriptor pfd, in SessionGrantData grant);

    /** 工作区文件读取（ParcelFileDescriptor 回传消费方进程）。 */
    ParcelFileDescriptor readFile(String relativePath, in SessionGrantData grant);

    void registerCallback(ILinuxSessionCallback cb);

    /** CLOSING → CLOSED：终止进程树、回收 PTY/VNC、清理工作区、撤销 grant。 */
    void close(String reason, in SessionGrantData grant);

    /**
     * v0.6 增补（向后兼容：追加在末尾，既有事务号不变）：常驻服务进程
     * （SERVICE_LIFECYCLE 在 PRoot 域的落地）。与 exec 的区别 —— 不占用会话的
     * 串行 exec 槽位、不设超时、不随单次调用返回；进程自成进程组，直到
     * stopProcess / 会话关闭才终止。stdin 立即关闭（服务不读标准输入）。
     * 持有 EXEC 特性即可调用（常驻进程是 EXEC 原语的延伸）。
     * 返回进程句柄（仅在本会话内有效）。
     */
    String startProcess(in ExecCommandData cmd, in SessionGrantData grant);

    /** v0.6 增补：常驻进程状态（运行中 / 退出码 / 日志尾部）；未知句柄返回 null。 */
    @nullable ProcessStatusData getProcess(String handle, in SessionGrantData grant);

    /** v0.6 增补：终止常驻进程（整组 SIGKILL），幂等；未知句柄静默忽略。 */
    void stopProcess(String handle, in SessionGrantData grant);

    /** v0.6 增补：本会话全部常驻进程的句柄（含已退出但尚未清理的）。 */
    List<String> listProcesses(in SessionGrantData grant);
}
