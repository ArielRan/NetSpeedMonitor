package com.issd.netspeed

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * 快捷设置磁贴（控制中心），参考 v2rayNG 的 QSTileService：
 * - onStartListening 时同步当前运行状态，并订阅采样回调（同一进程内直接监听 NetRepo）
 * - onClick 切换监控开关
 * - API 29+ 用 subtitle 显示实时速率，未运行时提示点击开始
 */
class NetTileService : TileService(), NetRepo.Listener {

    private val main = Handler(Looper.getMainLooper())
    private var listening = false
    private var last: NetSample? = null

    override fun onStartListening() {
        super.onStartListening()
        listening = true
        NetRepo.addListener(this)
        updateTile()
    }

    override fun onStopListening() {
        if (listening) {
            NetRepo.removeListener(this)
            listening = false
        }
        super.onStopListening()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val ctx = applicationContext
        if (NetSpeedService.isRunning) {
            ctx.startService(
                Intent(ctx, NetSpeedService::class.java).setAction(NetSpeedService.ACTION_STOP)
            )
        } else if (!android.provider.Settings.canDrawOverlays(ctx)) {
            // 没有悬浮窗权限：直接打开 App 引导授权，否则点了也看不到东西
            openApp()
        } else {
            val i = Intent(ctx, NetSpeedService::class.java).setAction(NetSpeedService.ACTION_START)
            try {
                ctx.startForegroundService(i)
                // 磁贴语义是「一键开关悬浮窗」，顺手把悬浮窗打开
                ctx.startService(
                    Intent(ctx, NetSpeedService::class.java).setAction(NetSpeedService.ACTION_OVERLAY_ON)
                )
            } catch (e: Exception) {
                // 极端情况下后台启动前台服务被拒：退回打开主界面让用户手动开启
                openApp()
            }
        }
        main.postDelayed({ updateTile() }, 400)
    }

    private fun openApp() {
        val ui = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(
                    this, 0, ui,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(ui)
        }
    }

    override fun onSample(s: NetSample) {
        last = s
        main.post { updateTile() }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val running = NetSpeedService.isRunning
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) {
            val s = last
            tile.subtitle = when {
                !running -> "点击开始监控"
                s != null -> "↓${NetRepo.fmtCompact(s.totalRxBps)} ↑${NetRepo.fmtCompact(s.totalTxBps)}"
                else -> "监控中…"
            }
        }
        tile.updateTile()
    }
}
