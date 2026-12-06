// spawn_helper.cpp —— Linux 运行时的进程派生助手（libabyss_linux_pty.so）。
//
// 职责（LIN-001 §2.2 / LIN-004 §5.3）：
//  - 以新会话（setsid）派生子进程，使其成为进程组组长 —— 会话回收时
//    kill(-pgid, SIGKILL) 可整组回收 PRoot 与其 tracee，不残留孤儿；
//  - 两种 stdio 形态：PTY（交互式终端，TIOCSWINSZ 同步窗口尺寸）与
//    管道（exec 流式输出）；
//  - 派生后只保留 stdio 三个描述符：Binder / socket 等宿主描述符不得
//    泄漏给来宾进程；
//  - 任一派生步骤失败都经状态管道回报阶段码 + errno（如 W^X 策略下
//    execve 的 EACCES），父进程转成 IOException。
//
// 子进程 fork 之后只调用 async-signal-safe 函数：execve 的 argv / envp
// 直接复用父进程 fork 前构造好的缓冲区（写时复制保证可读），不做分配。
#include <jni.h>

#include <cerrno>
#include <csignal>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include <fcntl.h>
#include <sys/ioctl.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

namespace {

// 状态管道回报：阶段码 + errno。父进程读到 EOF 即 exec 成功。
constexpr unsigned char kStageSlaveOpen = 's';
constexpr unsigned char kStageSetsid = 'i';
constexpr unsigned char kStageChdir = 'd';
constexpr unsigned char kStageExec = 'e';

void throw_errno(JNIEnv* env, const char* what, int err) {
    jclass cls = env->FindClass("java/io/IOException");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        cls = env->FindClass("java/lang/RuntimeException");
    }
    char message[256];
    snprintf(message, sizeof(message), "%s: %s", what, strerror(err));
    env->ThrowNew(cls, message);
}

std::string to_std_string(JNIEnv* env, jstring value) {
    if (value == nullptr) {
        return std::string();
    }
    const char* chars = env->GetStringUTFChars(value, nullptr);
    std::string out(chars != nullptr ? chars : "");
    if (chars != nullptr) {
        env->ReleaseStringUTFChars(value, chars);
    }
    return out;
}

std::vector<std::string> to_strings(JNIEnv* env, jobjectArray array) {
    std::vector<std::string> out;
    if (array == nullptr) {
        return out;
    }
    const jsize count = env->GetArrayLength(array);
    out.reserve(static_cast<size_t>(count));
    for (jsize i = 0; i < count; ++i) {
        auto item = static_cast<jstring>(env->GetObjectArrayElement(array, i));
        out.push_back(to_std_string(env, item));
        env->DeleteLocalRef(item);
    }
    return out;
}

// 以 '\0' 结尾的 C 字符串数组（末尾置空指针），缓冲区由 fork 前的调用方持有。
std::vector<char*> c_strings(const std::vector<std::string>& items) {
    std::vector<char*> out;
    out.reserve(items.size() + 1);
    for (const auto& item : items) {
        out.push_back(const_cast<char*>(item.c_str()));
    }
    out.push_back(nullptr);
    return out;
}

void report_failure(int status_fd, unsigned char stage, int err) {
    const unsigned char report[2] = {stage, static_cast<unsigned char>(err)};
    (void)!write(status_fd, report, sizeof(report));
}

// 关闭除 stdio 与 keep 之外的全部描述符：close_range（Linux 5.9+）一次
// 完成，旧内核退化为逐个关闭（未打开的 fd 返回 EBADF，无副作用）。
void close_except(int keep) {
    if (syscall(__NR_close_range, 3U, static_cast<unsigned int>(keep - 1), 0U) != 0) {
        for (int fd = 3; fd < keep; ++fd) {
            close(fd);
        }
    }
    if (syscall(__NR_close_range, static_cast<unsigned int>(keep + 1), ~0U, 0U) != 0) {
        for (int fd = keep + 1; fd < 4096; ++fd) {
            close(fd);
        }
    }
}

struct SpawnRequest {
    const std::vector<char*>* argv;
    const std::vector<char*>* envp;
    std::string cwd;
};

// 子进程收尾：关闭多余描述符 → chdir → execve。
[[noreturn]] void child_exec(const SpawnRequest& request, int status_fd) {
    close_except(status_fd);
    if (chdir(request.cwd.c_str()) != 0) {
        report_failure(status_fd, kStageChdir, errno);
        _exit(127);
    }
    execve((*request.argv)[0], request.argv->data(), request.envp->data());
    report_failure(status_fd, kStageExec, errno);
    _exit(127);
}

// 子进程切新会话（进程组组长），失败如实回报。
bool child_setsid(int status_fd) {
    if (setsid() == static_cast<pid_t>(-1)) {
        report_failure(status_fd, kStageSetsid, errno);
        _exit(127);
    }
    return true;
}

// 父进程收尾：读取状态管道（EOF = exec 成功，描述符已被 CLOEXEC 关闭）。
jintArray finish_spawn(JNIEnv* env, std::vector<jint> fds, pid_t pid, int status_read, int status_write) {
    close(status_write);
    unsigned char report[2] = {0, 0};
    ssize_t n = 0;
    do {
        n = read(status_read, report, sizeof(report));
    } while (n < 0 && errno == EINTR);
    close(status_read);
    if (n > 0) {
        int status = 0;
        waitpid(pid, &status, 0);
        for (int fd : fds) {
            close(fd);
        }
        const char* what = report[0] == kStageChdir ? "chdir failed"
                          : report[0] == kStageSetsid ? "setsid failed"
                          : report[0] == kStageSlaveOpen ? "open pty slave failed"
                                                        : "execve failed";
        throw_errno(env, what, report[1]);
        return nullptr;
    }
    fds.push_back(static_cast<jint>(pid));
    jintArray result = env->NewIntArray(static_cast<jsize>(fds.size()));
    if (result != nullptr) {
        env->SetIntArrayRegion(result, 0, static_cast<jsize>(fds.size()), fds.data());
    }
    return result;
}

int create_status_pipe(int out[2]) {
    return pipe2(out, O_CLOEXEC);
}

}  // namespace

extern "C" JNIEXPORT jintArray JNICALL
Java_com_abyss_plugin_linux_domain_proot_NativeSpawn_spawnPty(
        JNIEnv* env, jclass, jobjectArray java_argv, jobjectArray java_envp, jstring java_cwd, jint cols, jint rows) {
    const std::vector<std::string> argv_strings = to_strings(env, java_argv);
    const std::vector<std::string> envp_strings = to_strings(env, java_envp);
    if (argv_strings.empty()) {
        throw_errno(env, "argv must not be empty", EINVAL);
        return nullptr;
    }
    const std::vector<char*> argv = c_strings(argv_strings);
    const std::vector<char*> envp = c_strings(envp_strings);
    SpawnRequest request{&argv, &envp, to_std_string(env, java_cwd)};

    const int master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
    if (master < 0) {
        throw_errno(env, "posix_openpt failed", errno);
        return nullptr;
    }
    char slave_name[128];
    if (grantpt(master) != 0 || unlockpt(master) != 0 ||
        ptsname_r(master, slave_name, sizeof(slave_name)) != 0) {
        const int err = errno;
        close(master);
        throw_errno(env, "grantpt failed", err);
        return nullptr;
    }
    // UTF-8 模式 + 关闭软件流控（Ctrl+S 不再锁死终端显示）。
    struct termios tios {};
    if (tcgetattr(master, &tios) == 0) {
        tios.c_iflag |= IUTF8;
        tios.c_iflag &= static_cast<tcflag_t>(~(IXON | IXOFF));
        tcsetattr(master, TCSANOW, &tios);
    }
    struct winsize size {};
    size.ws_col = static_cast<unsigned short>(cols);
    size.ws_row = static_cast<unsigned short>(rows);
    ioctl(master, TIOCSWINSZ, &size);

    int status_pipe[2];
    if (create_status_pipe(status_pipe) != 0) {
        const int err = errno;
        close(master);
        throw_errno(env, "pipe failed", err);
        return nullptr;
    }

    const pid_t pid = fork();
    if (pid < 0) {
        const int err = errno;
        close(master);
        close(status_pipe[0]);
        close(status_pipe[1]);
        throw_errno(env, "fork failed", err);
        return nullptr;
    }
    if (pid == 0) {
        close(status_pipe[0]);
        child_setsid(status_pipe[1]);
        const int slave = open(slave_name, O_RDWR | O_NOCTTY);
        if (slave < 0) {
            report_failure(status_pipe[1], kStageSlaveOpen, errno);
            _exit(127);
        }
        // 新会话尚无控制终端：显式把从侧登记为控制终端（Ctrl-C 等信号才能送达前台进程组）。
        ioctl(slave, TIOCSCTTY, 0);
        dup2(slave, 0);
        dup2(slave, 1);
        dup2(slave, 2);
        if (slave > 2) {
            close(slave);
        }
        child_exec(request, status_pipe[1]);
    }
    return finish_spawn(env, {master}, pid, status_pipe[0], status_pipe[1]);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_abyss_plugin_linux_domain_proot_NativeSpawn_spawnPipes(
        JNIEnv* env, jclass, jobjectArray java_argv, jobjectArray java_envp, jstring java_cwd) {
    const std::vector<std::string> argv_strings = to_strings(env, java_argv);
    const std::vector<std::string> envp_strings = to_strings(env, java_envp);
    if (argv_strings.empty()) {
        throw_errno(env, "argv must not be empty", EINVAL);
        return nullptr;
    }
    const std::vector<char*> argv = c_strings(argv_strings);
    const std::vector<char*> envp = c_strings(envp_strings);
    SpawnRequest request{&argv, &envp, to_std_string(env, java_cwd)};

    int in_pipe[2];
    int out_pipe[2];
    int err_pipe[2];
    int status_pipe[2];
    if (create_status_pipe(in_pipe) != 0 || create_status_pipe(out_pipe) != 0 ||
        create_status_pipe(err_pipe) != 0 || create_status_pipe(status_pipe) != 0) {
        throw_errno(env, "pipe failed", errno);
        return nullptr;
    }

    const pid_t pid = fork();
    if (pid < 0) {
        const int err = errno;
        throw_errno(env, "fork failed", err);
        return nullptr;
    }
    if (pid == 0) {
        close(status_pipe[0]);
        child_setsid(status_pipe[1]);
        dup2(in_pipe[0], 0);
        dup2(out_pipe[1], 1);
        dup2(err_pipe[1], 2);
        child_exec(request, status_pipe[1]);
    }
    close(in_pipe[0]);
    close(out_pipe[1]);
    close(err_pipe[1]);
    return finish_spawn(env, {in_pipe[1], out_pipe[0], err_pipe[0]}, pid, status_pipe[0], status_pipe[1]);
}

extern "C" JNIEXPORT void JNICALL
Java_com_abyss_plugin_linux_domain_proot_NativeSpawn_resize(JNIEnv*, jclass, jint fd, jint cols, jint rows) {
    struct winsize size {};
    size.ws_col = static_cast<unsigned short>(cols);
    size.ws_row = static_cast<unsigned short>(rows);
    ioctl(fd, TIOCSWINSZ, &size);
}

// 返回 waitpid 的原始状态字（Kotlin 侧解码 exit code / signal）。
extern "C" JNIEXPORT jint JNICALL
Java_com_abyss_plugin_linux_domain_proot_NativeSpawn_waitFor(JNIEnv*, jclass, jint pid) {
    int status = 0;
    pid_t result;
    do {
        result = waitpid(pid, &status, 0);
    } while (result < 0 && errno == EINTR);
    return result == pid ? status : -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_abyss_plugin_linux_domain_proot_NativeSpawn_kill(JNIEnv*, jclass, jint pid, jint sig) {
    return kill(pid, sig) == 0 ? 0 : errno;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_abyss_plugin_linux_domain_proot_NativeSpawn_killGroup(JNIEnv*, jclass, jint pgid, jint sig) {
    return kill(-pgid, sig) == 0 ? 0 : errno;
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM*, void*) {
    // 写入已关闭的管道 / PTY 时以 EPIPE / EIO 返回，而非 SIGPIPE 终止插件进程。
    signal(SIGPIPE, SIG_IGN);
    return JNI_VERSION_1_6;
}
