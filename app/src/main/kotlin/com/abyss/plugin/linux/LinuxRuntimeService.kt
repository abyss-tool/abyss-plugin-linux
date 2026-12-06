package com.abyss.plugin.linux

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.abyss.plugin.linux.runtime.HostCallerGuard
import com.abyss.plugin.linux.runtime.LinuxRuntimeBinder
import com.abyss.plugin.linux.runtime.RuntimeKernel
import com.abyss.plugin.linux.ui.MainActivity

/**
 * Linux 运行时的前台服务：承载 [RuntimeKernel]，并向宿主暴露运行时 Binder。
 * 仅当 action 精确匹配时才返回 Binder，其余绑定一律返回 null。
 */
class LinuxRuntimeService : Service() {

    private lateinit var kernel: RuntimeKernel
    private lateinit var runtime: IBinder

    override fun onCreate() {
        super.onCreate()
        kernel = RuntimeKernel.get(this)
        runtime = LinuxRuntimeBinder(kernel, HostCallerGuard(packageManager))
        // targetSdk 28 不受 Android 12+ 的后台启动限制；万一系统仍拒绝，服务退化为普通绑定服务。
        runCatching { startForeground(NOTIFICATION_ID, buildNotification()) }
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.action != ACTION_LINUX_RUNTIME) return null
        return runtime
    }

    override fun onUnbind(intent: Intent?): Boolean {
        // 每次重新绑定都回到 onBind 重新校验 action，不保留旧连接。
        return false
    }

    override fun onDestroy() {
        kernel.shutdown()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Linux 运行环境", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_linux_stat)
            .setContentTitle("Linux 运行环境运行中")
            .setContentText("会话与终端由前台服务托管")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val ACTION_LINUX_RUNTIME = "com.abyss.tools.plugin.action.LINUX_RUNTIME"
        private const val CHANNEL_ID = "abyss_linux_runtime"
        private const val NOTIFICATION_ID = 7301
    }
}
