package com.issd.netspeed

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.content.pm.ServiceInfo

/**
 * 前台服务：每秒采样 TrafficStats，计算总网速与各 UID 速率，
 * 发布到 NetRepo（主界面排行）并更新悬浮窗。
 */
class NetSpeedService : Service(), NetRepo.Listener {

    companion object {
        const val ACTION_START = "com.issd.netspeed.START"
        const val ACTION_STOP = "com.issd.netspeed.STOP"
        const val ACTION_OVERLAY_ON = "com.issd.netspeed.OVERLAY_ON"
        const val ACTION_OVERLAY_OFF = "com.issd.netspeed.OVERLAY_OFF"
        private const val CHANNEL_ID = "netspeed_monitor"
        private const val NOTIF_ID = 1
        private const val INTERVAL_MS = 1000L

        @Volatile
        var isRunning = false
            private set

        @Volatile
        var overlayShown = false
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private var lastTs = 0L
    private var lastRx = 0L
    private var lastTx = 0L
    private val lastUidRx = HashMap<Int, Long>()
    private val lastUidTx = HashMap<Int, Long>()

    private val sampleTask = object : Runnable {
        override fun run() {
            sample()
            handler.postDelayed(this, INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_OVERLAY_ON -> {
                showOverlay()
                return START_STICKY
            }
            ACTION_OVERLAY_OFF -> {
                hideOverlay()
                return START_STICKY
            }
        }
        startForegroundWithNotification()
        NetRepo.addListener(this)
        // 若主界面没打开过（如被系统重启拉起），这里自行建立 uid 映射
        if (NetRepo.uidInfo.isEmpty()) {
            Thread { NetRepo.buildUidMap(packageManager) }.start()
        }
        if (!isRunning) {
            isRunning = true
            lastTs = 0L
            handler.post(sampleTask)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        handler.removeCallbacks(sampleTask)
        NetRepo.removeListener(this)
        hideOverlay()
        super.onDestroy()
    }

    private fun startForegroundWithNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "网速监控", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("网速监控运行中")
            .setContentText("正在采样总网速与各应用速率")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            // Android 14+：specialUse 无时长限制（dataSync 在 Android 15 上限 6 小时）
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    /** 核心采样：读累计字节，差值除以时间得到速率 */
    private fun sample() {
        val now = System.currentTimeMillis()
        val rx = TrafficStatsHelper.totalRx()
        val tx = TrafficStatsHelper.totalTx()
        if (lastTs == 0L) {
            lastTs = now; lastRx = rx; lastTx = tx
            lastUidRx.clear(); lastUidTx.clear()
            android.util.Log.d(
                "NetSpeed",
                "首帧基线 total=$rx" +
                    " uid1000raw=${android.net.TrafficStats.getUidRxBytes(1000)}/${android.net.TrafficStats.getUidTxBytes(1000)}" +
                    " uid1001raw=${android.net.TrafficStats.getUidRxBytes(1001)}/${android.net.TrafficStats.getUidTxBytes(1001)}" +
                    " selfraw=${android.net.TrafficStats.getUidRxBytes(android.os.Process.myUid())}"
            )
            for ((uid, _) in NetRepo.uidInfo) {
                lastUidRx[uid] = TrafficStatsHelper.uidRx(uid)
                lastUidTx[uid] = TrafficStatsHelper.uidTx(uid)
            }
            return
        }
        val dt = (now - lastTs).coerceAtLeast(200) / 1000.0
        val totalRxBps = (rx - lastRx).coerceAtLeast(0) / dt
        val totalTxBps = (tx - lastTx).coerceAtLeast(0) / dt

        val apps = ArrayList<AppSpeed>()
        for ((uid, entry) in NetRepo.uidInfo) {
            val curRx = TrafficStatsHelper.uidRx(uid)
            val curTx = TrafficStatsHelper.uidTx(uid)
            val prevRx = lastUidRx[uid] ?: 0L
            val prevTx = lastUidTx[uid] ?: 0L
            val dRx = TrafficStatsHelper.delta(curRx, prevRx) / dt
            val dTx = TrafficStatsHelper.delta(curTx, prevTx) / dt
            if (dRx > 0.5 || dTx > 0.5) {
                apps.add(AppSpeed(uid, entry.label, entry.pkg, entry.icon, dRx, dTx))
            }
            lastUidRx[uid] = curRx
            lastUidTx[uid] = curTx
        }
        // 残差法兜底：系统 UID（system/radio 等，系统升级、系统下载走这里）的
        // TrafficStats 计数不可用（返回 -1），用「总速率 - 已归因应用速率」得到系统及其他
        val attributedRx = apps.sumOf { it.rxBps }
        val attributedTx = apps.sumOf { it.txBps }
        val otherRx = (totalRxBps - attributedRx).coerceAtLeast(0.0)
        val otherTx = (totalTxBps - attributedTx).coerceAtLeast(0.0)
        if (otherRx > 1024 || otherTx > 1024) {
            apps.add(
                AppSpeed(-1, "系统及其他（含系统升级）", null, null, otherRx, otherTx)
            )
        }
        apps.sortByDescending { it.totalBps }
        lastTs = now; lastRx = rx; lastTx = tx

        val s = NetSample(totalRxBps, totalTxBps, apps, now)
        NetRepo.publish(s)
        updateOverlay(s)
    }

    override fun onSample(s: NetSample) {
        // 主界面排行走这个回调；服务自身不消费
    }

    // ---------- 悬浮窗 ----------

    private var overlayView: TextView? = null
    private var overlayParams: WindowManager.LayoutParams? = null

    private fun showOverlay() {
        if (overlayShown || !Settings.canDrawOverlays(this)) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val tv = TextView(this)
        tv.background = getDrawable(R.drawable.overlay_bg)
        tv.setTextColor(0xFFFFFFFF.toInt())
        tv.textSize = 13f
        tv.setPadding(18, 10, 18, 10)
        tv.text = "↓ 0 B/s   ↑ 0 B/s"
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        p.gravity = Gravity.TOP or Gravity.START
        p.x = 0
        p.y = 0
        // 默认必须让窗口不受系统栏 inset 影响，否则 y 会被状态栏高度顶下去
        if (Build.VERSION.SDK_INT >= 30) p.fitInsetsTypes = 0

        // 拖动
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        tv.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = p.x; startY = p.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    p.x = startX + (e.rawX - downX).toInt()
                    p.y = startY + (e.rawY - downY).toInt()
                    wm.updateViewLayout(v, p)
                    true
                }
                else -> false
            }
        }
        wm.addView(tv, p)
        // 默认停靠右下角（测量到宽高后再定位），避免压住界面元素
        tv.post {
            val dm = resources.displayMetrics
            p.x = (dm.widthPixels - tv.width - 24).coerceAtLeast(0)
            p.y = (dm.heightPixels - tv.height - 160).coerceAtLeast(0)
            wm.updateViewLayout(tv, p)
        }
        overlayView = tv
        overlayParams = p
        overlayShown = true
    }

    private fun updateOverlay(s: NetSample) {
        overlayView?.text = "↓ ${NetRepo.fmt(s.totalRxBps)}   ↑ ${NetRepo.fmt(s.totalTxBps)}"
    }

    private fun hideOverlay() {
        if (!overlayShown) return
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(overlayView)
        } catch (_: Exception) {
        }
        overlayView = null
        overlayParams = null
        overlayShown = false
    }
}

/**
 * TrafficStats 封装。注意：部分设备/UID 计数器可能返回 UNSUPPORTED(-1)，
 * 统一按 0 处理，差值时做非负钳制。
 */
object TrafficStatsHelper {
    fun totalRx(): Long = android.net.TrafficStats.getTotalRxBytes()
    fun totalTx(): Long = android.net.TrafficStats.getTotalTxBytes()
    fun uidRx(uid: Int): Long = android.net.TrafficStats.getUidRxBytes(uid).takeIf { it >= 0 } ?: 0L
    fun uidTx(uid: Int): Long = android.net.TrafficStats.getUidTxBytes(uid).takeIf { it >= 0 } ?: 0L
    fun delta(cur: Long, prev: Long): Long = (cur - prev).coerceAtLeast(0)
}
