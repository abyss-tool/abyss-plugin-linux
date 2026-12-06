package com.abyss.plugin.linux.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Shizuku 接线（授权检测 + 用户服务绑定）。授权请求必须在主线程发起；
 * [ensureService] 会阻塞等待服务就绪，只能在工作线程调用。
 */
object ShizukuBridge {

    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val PERMISSION_REQUEST_CODE = 7301
    private const val PROCESS_SUFFIX = "abyss_linux"
    private const val SERVICE_TAG = "abyss-linux"
    private const val CONNECT_TIMEOUT_MS = 8_000L

    private val holder = AtomicReference<IShellService?>(null)
    private var boundArgs: Shizuku.UserServiceArgs? = null
    private var boundConnection: ServiceConnection? = null

    fun installed(context: Context): Boolean =
        runCatching { context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0); true }.getOrDefault(false)

    fun running(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun granted(): Boolean =
        runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    /** 弹出授权请求；[onResult] 回到主线程。 */
    fun requestPermission(onResult: (Boolean) -> Unit) {
        // 回调里要把监听器自身移除：局部变量须先声明再赋值（初始化表达式内不能引用自己）。
        lateinit var listener: Shizuku.OnRequestPermissionResultListener
        listener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
            Shizuku.removeRequestPermissionResultListener(listener)
            onResult(grantResult == PackageManager.PERMISSION_GRANTED)
        }
        Shizuku.addRequestPermissionResultListener(listener)
        runCatching { Shizuku.requestPermission(PERMISSION_REQUEST_CODE) }.onFailure {
            Shizuku.removeRequestPermissionResultListener(listener)
            onResult(false)
        }
    }

    /** 返回已连接且存活的服务，未连接时尝试绑定（工作线程调用）。 */
    @Synchronized
    fun ensureService(context: Context): IShellService? {
        holder.get()?.let { live ->
            if (live.asBinder().isBinderAlive) return live
            holder.set(null)
        }
        if (!granted()) return null
        val appContext = context.applicationContext
        val latch = CountDownLatch(1)
        val args = Shizuku.UserServiceArgs(ComponentName(appContext, ShellUserService::class.java))
            .daemon(false)
            .processNameSuffix(PROCESS_SUFFIX)
            .tag(SERVICE_TAG)
            .version(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                holder.set(service?.let { IShellService.Stub.asInterface(it) })
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                holder.set(null)
            }
        }
        runCatching { Shizuku.bindUserService(args, connection) }.onFailure { return null }
        boundArgs = args
        boundConnection = connection
        latch.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        return holder.get()
    }

    @Synchronized
    fun release() {
        val args = boundArgs
        val connection = boundConnection
        boundArgs = null
        boundConnection = null
        holder.set(null)
        if (args != null && connection != null) {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
        }
    }
}
