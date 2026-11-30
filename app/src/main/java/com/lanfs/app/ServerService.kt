package com.lanfs.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.lanfs.R
import com.lanfs.server.FileRoutes
import com.lanfs.server.HttpServer
import com.lanfs.thumb.BitmapThumbnailer
import com.lanfs.thumb.ThumbnailCache
import java.io.File
import java.net.BindException

/**
 * Hosts the HTTP server while it runs. It is a foreground service only so the
 * server keeps answering when the app is in the background or the screen is off;
 * it never restarts itself (START_NOT_STICKY) and is stopped only by the user.
 */
class ServerService : Service() {

    private var server: HttpServer? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        if (server != null) return START_NOT_STICKY

        val prefs = Prefs(this)
        val port = prefs.port
        // Must enter the foreground promptly after startForegroundService().
        goForeground("正在启动…")

        val storage = StorageAccess.open(this, prefs).getOrElse { return fail(it.message ?: "存储不可用") }
        val ips = NetUtil.lanIPv4()
        if (ips.isEmpty()) return fail("没有可用的局域网 IPv4 地址，请先连接 Wi-Fi 或开启热点")

        val thumbs = ThumbnailCache(storage, File(cacheDir, "thumbs"), BitmapThumbnailer(), maxEdge = 320)
        val previews = ThumbnailCache(storage, File(cacheDir, "previews"), BitmapThumbnailer(quality = 88), maxEdge = 2048, concurrency = 1)
        val http = HttpServer(port, FileRoutes(storage, thumbs, previews))
        try {
            http.start()
        } catch (e: BindException) {
            return fail("端口 $port 已被占用，请更换端口后重试")
        } catch (e: Exception) {
            return fail("启动失败：${e.message ?: e.javaClass.simpleName}")
        }
        server = http
        acquireLocks()

        val urls = ips.map { "http://$it:$port" }
        ServerState.set(ServerState.Status.Running(urls, storage.rootLabel))
        goForeground(urls.first())
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopServer()
        if (ServerState.status is ServerState.Status.Running) ServerState.set(ServerState.Status.Stopped)
        super.onDestroy()
    }

    private fun fail(message: String): Int {
        stopServer()
        ServerState.set(ServerState.Status.Failed(message))
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        return START_NOT_STICKY
    }

    private fun shutdown() {
        stopServer()
        ServerState.set(ServerState.Status.Stopped)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopServer() {
        server?.stop()
        server = null
        wifiLock?.takeIf { it.isHeld }?.release()
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock = null
        wakeLock = null
    }

    /** Keep Wi-Fi and CPU awake while serving; released as soon as the user stops. */
    private fun acquireLocks() {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "lanfs:wifi").apply { setReferenceCounted(false); acquire() }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lanfs:server").apply { setReferenceCounted(false); acquire() }
    }

    private fun goForeground(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "文件服务", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ServerService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("LanFS 文件服务运行中")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    companion object {
        private const val CHANNEL = "server"
        private const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "com.lanfs.STOP"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, ServerService::class.java))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, ServerService::class.java).setAction(ACTION_STOP))
        }
    }
}
