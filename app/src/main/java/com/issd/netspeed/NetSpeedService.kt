package com.issd.netspeed

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView

/**
 * 前台服务：每秒采样总网速（TrafficStats，逐物理网卡累加以排除 VPN 虚拟网卡），
 * 每 2 秒采样各 UID 累计流量
 * （NetworkStatsManager，需要「使用情况访问」权限），用 10 秒滑动窗口求平均后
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

        /** 各 UID 累计值的查询间隔（系统约 7~8 秒才刷新一次，没必要更密） */
        private const val QUERY_INTERVAL_MS = 1500L

        /** 求平均用的窗口：系统粒度 ~7s，再短数字会在 0 和双倍之间跳 */
        private const val AVG_WINDOW_MS = 10_000L

        /** 快照保留时长，超过即丢弃 */
        private const val MAX_SNAP_MS = 60_000L

        /** 低于该速率不上榜（B/s） */
        private const val MIN_BPS = 512.0

        /** 逐 UID 统计相对整机总量的入库延迟（实测约 4 秒），算残差时要回退这么久 */
        private const val NS_LAG_MS = 4000L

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

    /** 一次 UID 累计值快照 */
    private class Snap(
        val ts: Long,
        val totals: UsageSource.Totals,
        val totalRx: Long,
        val totalTx: Long
    )

    /** 整机累计量的历史点，用于给残差做「延迟对齐」 */
    private class TotalPoint(val ts: Long, val rx: Long, val tx: Long)

    private val snaps = ArrayDeque<Snap>()
    private val totals = ArrayDeque<TotalPoint>()
    private var lastQueryAt = 0L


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
            snaps.clear()
            lastQueryAt = 0L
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

    /** 每秒一次：总速率走 TrafficStats（即时），各应用速率走 NetworkStats 滑窗平均 */
    private fun sample() {
        val now = System.currentTimeMillis()
        val rx = TrafficStatsHelper.totalRx()
        val tx = TrafficStatsHelper.totalTx()
        if (lastTs == 0L) {
            lastTs = now; lastRx = rx; lastTx = tx
            return
        }
        val dt = (now - lastTs).coerceAtLeast(200) / 1000.0
        val totalRxBps = (rx - lastRx).coerceAtLeast(0) / dt
        val totalTxBps = (tx - lastTx).coerceAtLeast(0) / dt

        totals.addLast(TotalPoint(now, rx, tx))
        while (totals.isNotEmpty() && now - totals.first().ts > MAX_SNAP_MS) totals.removeFirst()

        maybeQueryUsage(now, rx, tx)
        val apps = buildRanking()

        lastTs = now; lastRx = rx; lastTx = tx
        val s = NetSample(totalRxBps, totalTxBps, apps, now)
        NetRepo.publish(s)
        updateOverlay(s)
    }

    /** 每 QUERY_INTERVAL_MS 拉一次全 UID 累计值，只保留最近 60 秒的快照 */
    private fun maybeQueryUsage(now: Long, totalRx: Long, totalTx: Long) {
        if (now - lastQueryAt < QUERY_INTERVAL_MS) return
        if (!UsageSource.hasAccess(this)) return
        lastQueryAt = now
        val t = UsageSource.query(this) ?: return
        snaps.addLast(Snap(now, t, totalRx, totalTx))
        while (snaps.isNotEmpty() && now - snaps.first().ts > MAX_SNAP_MS) {
            snaps.removeFirst()
        }
    }

    /**
     * 逐应用速率：最新快照 − 约 10 秒前的快照，除以时间跨度。
     * 系统约每 7~8 秒才把各 UID 计数刷进统计库（阶梯状），窗口必须覆盖至少一个刷新块，
     * 窗口更短会出现整行消失或低报（6 秒 / 8 秒窗口实测均如此）。
     */
    private fun buildRanking(): List<AppSpeed> {
        val apps = ArrayList<AppSpeed>()
        val latest = snaps.lastOrNull() ?: return apps
        val base = snaps.minByOrNull {
            kotlin.math.abs((latest.ts - it.ts) - AVG_WINDOW_MS)
        } ?: return apps
        val span = (latest.ts - base.ts) / 1000.0
        if (span < 6.0) return apps

        var sumRx = 0.0
        var sumTx = 0.0
        val uids = HashSet<Int>(latest.totals.rx.size + base.totals.rx.size)
        uids.addAll(latest.totals.rx.keys)
        uids.addAll(base.totals.rx.keys)
        for (uid in uids) {
            val dRx = (latest.totals.rx[uid] ?: 0L) - (base.totals.rx[uid] ?: 0L)
            val dTx = (latest.totals.tx[uid] ?: 0L) - (base.totals.tx[uid] ?: 0L)
            if (dRx <= 0L && dTx <= 0L) continue
            val rxBps = dRx.coerceAtLeast(0L) / span
            val txBps = dTx.coerceAtLeast(0L) / span
            // 残差要把所有有流量的 UID 都减掉，哪怕它太小没上榜
            sumRx += rxBps
            sumTx += txBps
            if (rxBps < MIN_BPS && txBps < MIN_BPS) continue
            val info = NetRepo.uidInfo[uid]
            apps.add(
                AppSpeed(uid, info?.label ?: "UID $uid", info?.pkg, info?.icon, rxBps, txBps)
            )
        }

        // NetworkStats 的逐 UID 数据比总量晚约 4 秒入库，直接相减会凭空多出「其他」，
        // 把总量也回退同样延迟，两边的时间窗才对得上。
        // VPN 开启时系统 migrateTun 已把应用流量迁回真实 UID（开销留在 VPN 自己名下），
        // 总量又只统计物理网卡，所以残差此时 ≈ root/kernel 流量 + VPN 封装开销，不会再虚高
        val tLatest = latest.ts - NS_LAG_MS
        val tBase = base.ts - NS_LAG_MS
        val totalAvgRx = (totalAt(tLatest, true) - totalAt(tBase, true)).coerceAtLeast(0L) / span
        val totalAvgTx = (totalAt(tLatest, false) - totalAt(tBase, false)).coerceAtLeast(0L) / span
        val otherRx = (totalAvgRx - sumRx).coerceAtLeast(0.0)
        val otherTx = (totalAvgTx - sumTx).coerceAtLeast(0.0)
        if (otherRx > 2048 || otherTx > 2048) {
            apps.add(AppSpeed(-1, "其他（无法归属）", "vpn·kernel", null, otherRx, otherTx))
        }
        apps.sortByDescending { it.totalBps }
        return apps
    }

    override fun onSample(s: NetSample) {
        // 主界面排行走这个回调；服务自身不消费
    }

    /** 取某个时刻最接近的整机累计值（历史点每秒一个，线性扫即可） */
    private fun totalAt(target: Long, rx: Boolean): Long {
        var best: TotalPoint? = null
        var bestDiff = Long.MAX_VALUE
        for (p in totals) {
            val d = if (p.ts > target) p.ts - target else target - p.ts
            if (d < bestDiff) {
                bestDiff = d
                best = p
            }
        }
        val p = best ?: return if (rx) lastRx else lastTx
        return if (rx) p.rx else p.tx
    }

    // ---------- 悬浮窗 ----------

    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var overlayPopup: android.widget.LinearLayout? = null
    private val popupRows = ArrayList<TextView>(3)
    private var popupUntil = 0L

    private fun showOverlay() {
        if (overlayShown || !Settings.canDrawOverlays(this)) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager

        // 主行：总速率
        val tv = TextView(this)
        tv.background = getDrawable(R.drawable.overlay_bg)
        tv.setTextColor(0xFFFFFFFF.toInt())
        tv.textSize = 13f
        tv.setPadding(18, 10, 18, 10)
        tv.text = "↓ 0 B/s   ↑ 0 B/s"

        // 点击展开的 Top3 面板
        val popup = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = getDrawable(R.drawable.overlay_bg)
            setPadding(16, 12, 16, 12)
            visibility = View.GONE
        }

        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(tv)
            addView(popup)
        }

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

        // 拖动 + 点击（位移小于阈值视为点击，展开/收起 Top3）
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        var moved = false
        container.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = p.x; startY = p.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (moved || dx * dx + dy * dy > 144) moved = true
                    if (moved) {
                        p.x = startX + dx.toInt()
                        p.y = startY + dy.toInt()
                        wm.updateViewLayout(v, p)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) togglePopup()
                    true
                }
                else -> false
            }
        }
        wm.addView(container, p)
        // 默认停靠右下角（测量到宽高后再定位），避免压住界面元素
        container.post {
            val dm = resources.displayMetrics
            p.x = (dm.widthPixels - container.width - 24).coerceAtLeast(0)
            p.y = (dm.heightPixels - container.height - 160).coerceAtLeast(0)
            wm.updateViewLayout(container, p)
        }
        overlayView = container
        overlayParams = p
        overlayPopup = popup
        overlayShown = true
    }

    /** 点击悬浮球：展开/收起 Top3 面板（6 秒无操作自动收起） */
    private fun togglePopup() {
        val popup = overlayPopup ?: return
        if (popup.visibility == View.VISIBLE) {
            popup.visibility = View.GONE
            popupUntil = 0L
        } else {
            popup.visibility = View.VISIBLE
            popupUntil = System.currentTimeMillis() + 6000L
        }
        // 悬浮窗是 WRAP_CONTENT，内容尺寸变了必须重新 update，否则新内容会被裁掉
        val v = overlayView ?: return
        val p = overlayParams ?: return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        try {
            wm.updateViewLayout(v, p)
        } catch (_: Exception) {
        }
        // 展开后如果超出屏幕底部，整体上移，别让 Top3 被裁掉
        if (popup.visibility == View.VISIBLE) {
            v.post {
                val dm = resources.displayMetrics
                val maxY = dm.heightPixels - v.height - 100
                if (p.y > maxY) {
                    p.y = maxY.coerceAtLeast(0)
                    try {
                        wm.updateViewLayout(v, p)
                    } catch (_: Exception) {
                    }
                }
            }
        }
        android.util.Log.d("NetSpeed", "togglePopup -> ${if (popup.visibility == View.VISIBLE) "show" else "hide"}")
    }

    private fun updateOverlay(s: NetSample) {
        (overlayView as? android.widget.LinearLayout)?.let { root ->
            val tv = root.getChildAt(0) as? TextView ?: return
            tv.text = "↓ ${NetRepo.fmt(s.totalRxBps)}   ↑ ${NetRepo.fmt(s.totalTxBps)}"
        }
        val popup = overlayPopup ?: return
        if (popup.visibility != View.VISIBLE) return
        if (System.currentTimeMillis() > popupUntil) {
            popup.visibility = View.GONE
            return
        }
        val top3 = s.apps.filter { it.uid >= 0 }.take(3)
        while (popupRows.size < 3) {
            val row = TextView(this)
            row.setTextColor(0xFFFFFFFF.toInt())
            row.textSize = 11f
            popup.addView(
                row,
                android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 8 }
            )
            popupRows.add(row)
        }
        if (top3.isEmpty()) {
            popupRows[0].visibility = View.VISIBLE
            popupRows[0].text = "暂无应用流量"
            for (i in 1 until popupRows.size) popupRows[i].visibility = View.GONE
            return
        }
        popupRows.forEachIndexed { i, row ->
            if (i < top3.size) {
                val a = top3[i]
                row.visibility = View.VISIBLE
                row.text = "${i + 1}. ${a.label.take(8)}  ↓${NetRepo.fmtCompact(a.rxBps)} ↑${NetRepo.fmtCompact(a.txBps)}"
            } else {
                row.visibility = View.GONE
            }
        }
    }

    private fun hideOverlay() {
        if (!overlayShown) return
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(overlayView)
        } catch (_: Exception) {
        }
        overlayView = null
        overlayParams = null
        overlayPopup = null
        popupRows.clear()
        overlayShown = false
    }
}

/**
 * 整机累计流量。注意两个坑：
 *
 * 1. TrafficStats 的 **按 UID** 接口从 Android 7 起只对调用者自己有效，
 *    其它 UID 返回 UNSUPPORTED(-1)，因此逐应用统计必须走 UsageSource。
 *
 * 2. getTotalRxBytes/getTotalTxBytes 是「所有接口相加」。开了 VPN 后，
 *    同一份流量会在 tun0（应用侧）和 wlan0（VPN 封装后）各记一次，
 *    总速率直接翻倍、「其他」虚高。所以 API 31+ 改为逐接口累加，
 *    排除 tun/tap 等虚拟网卡，只统计物理网卡；
 *    Android 12 以下的设备回退 getTotal*（该区间无法完美处理 VPN，但占比极小）。
 */
object TrafficStatsHelper {

    /** 视为虚拟/内部、不计入总量的接口名前缀（tun/tap 是 VPN，gre/sit/vti/ip6tnl 等是隧道桩，lo 是环回） */
    private val VIRTUAL_IFACE = Regex("^(tun|tap|utun|ip6tnl|ip6gre|clat|v4-|lo|dummy|gre|gretap|erspan|sit|vti|ifb|hwsim).*")

    /** 枚举「UP 状态」的接口名。注意：应用进程读不了 /sys/class/net（SELinux），
     *  必须走 NetworkInterface；失败返回空表，由调用方兜底 */
    private fun ifaces(): List<String> {
        return try {
            val en = java.net.NetworkInterface.getNetworkInterfaces()
            val out = ArrayList<String>(8)
            if (en != null) {
                while (en.hasMoreElements()) {
                    val ni = en.nextElement()
                    try {
                        if (ni.isUp && !VIRTUAL_IFACE.containsMatchIn(ni.name)) out.add(ni.name)
                    } catch (_: Exception) {
                    }
                }
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun totalRx(): Long = sumPhysical(true)
    fun totalTx(): Long = sumPhysical(false)

    private fun sumPhysical(rx: Boolean): Long {
        if (Build.VERSION.SDK_INT < 31) {
            return if (rx) android.net.TrafficStats.getTotalRxBytes()
            else android.net.TrafficStats.getTotalTxBytes()
        }
        var sum = 0L
        var anyValid = false
        for (name in ifaces()) {
            val v = if (rx) android.net.TrafficStats.getRxBytes(name)
            else android.net.TrafficStats.getTxBytes(name)
            if (v > 0) {
                sum += v
                anyValid = true
            }
        }
        // 枚举失败或系统不认任何接口时退回 getTotal*：宁可在 VPN 下双算，也不能显示 0
        if (!anyValid) {
            return if (rx) android.net.TrafficStats.getTotalRxBytes()
            else android.net.TrafficStats.getTotalTxBytes()
        }
        return sum
    }

    fun delta(cur: Long, prev: Long): Long = (cur - prev).coerceAtLeast(0)
}
