package com.issd.netspeed

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : Activity() {

    private lateinit var tvTotal: TextView
    private lateinit var btnToggle: Button
    private lateinit var btnOverlay: Button
    private lateinit var btnTest: Button
    private lateinit var listApps: ListView
    private val adapter = AppAdapter()

    private val listener = object : NetRepo.Listener {
        override fun onSample(s: NetSample) {
            runOnUiThread {
                tvTotal.text = "总网速：↓ ${NetRepo.fmt(s.totalRxBps)}   ↑ ${NetRepo.fmt(s.totalTxBps)}"
                adapter.submit(s.apps)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        tvTotal = findViewById(R.id.tvTotal)
        btnToggle = findViewById(R.id.btnToggle)
        btnOverlay = findViewById(R.id.btnOverlay)
        btnTest = findViewById(R.id.btnTest)
        listApps = findViewById(R.id.listApps)
        listApps.adapter = adapter
        listApps.emptyView = findViewById(R.id.tvEmpty)

        // 后台构建 uid -> 应用信息 映射
        Thread { NetRepo.buildUidMap(packageManager) }.start()

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        btnToggle.setOnClickListener {
            if (NetSpeedService.isRunning) {
                startService(intent(NetSpeedService.ACTION_STOP))
                btnToggle.text = "启动监控"
            } else {
                startForegroundService(intent(NetSpeedService.ACTION_START))
                btnToggle.text = "停止监控"
            }
        }

        btnOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请先授予“显示在其他应用上层”权限", Toast.LENGTH_LONG).show()
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
                return@setOnClickListener
            }
            if (NetSpeedService.overlayShown) {
                startService(intent(NetSpeedService.ACTION_OVERLAY_OFF))
                btnOverlay.text = "显示悬浮窗"
            } else {
                if (!NetSpeedService.isRunning) {
                    startForegroundService(intent(NetSpeedService.ACTION_START))
                    btnToggle.text = "停止监控"
                }
                startService(intent(NetSpeedService.ACTION_OVERLAY_ON))
                btnOverlay.text = "隐藏悬浮窗"
            }
        }

        btnTest.setOnClickListener {
            Toast.makeText(this, "正在下载约 8MB 测试流量（计入本应用）…", Toast.LENGTH_SHORT).show()
            Thread { downloadTestTraffic() }.start()
        }

        // 一键把磁贴加到下拉控制中心（API 33+ 支持主动请求）
        val tvAddTile = findViewById<TextView>(R.id.tvAddTile)
        if (Build.VERSION.SDK_INT >= 33) {
            tvAddTile.visibility = View.VISIBLE
            tvAddTile.setOnClickListener { requestAddTile() }
        }
    }

    private fun requestAddTile() {
        if (Build.VERSION.SDK_INT < 33) return
        val sbm = getSystemService(StatusBarManager::class.java) ?: return
        sbm.requestAddTileService(
            ComponentName(this, NetTileService::class.java),
            getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.ic_tile_speed),
            mainExecutor
        ) { result ->
            val msg = when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "已添加到控制中心"
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "已经在控制中心了"
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> "未添加，可在下拉面板手动编辑"
                else -> "请求已提交"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 测试流量地址。**本机环回放最前**：有 adb reverse / 本地测试服务时秒连，
     * 没有时真机上也是毫秒级 connection refused，直接落到真实外网地址。
     * 曾经把外网放第一位，结果无外网设备会卡在 DNS 解析上几十秒（DNS 不受 connectTimeout 约束）。
     */
    private val testUrls = listOf(
        "http://127.0.0.1:8080/test.bin",
        "https://dldir1.qq.com/weixin/Windows/WeChatSetup.exe",
        "http://10.0.2.2:8080/test.bin"
    )

    private fun intent(action: String) = Intent(this, NetSpeedService::class.java).setAction(action)

    override fun onResume() {
        super.onResume()
        // 每次回到前台刷新一次（新装/卸载应用后能及时反映）
        Thread { NetRepo.buildUidMap(packageManager) }.start()
        NetRepo.addListener(listener)
        btnOverlay.text = if (NetSpeedService.overlayShown) "隐藏悬浮窗" else "显示悬浮窗"
        btnToggle.text = if (NetSpeedService.isRunning) "停止监控" else "启动监控"
    }

    override fun onPause() {
        super.onPause()
        NetRepo.removeListener(listener)
    }

    /** 下载 8MB 数据（读完即弃），为本应用产生真实流量用于验证排行 */
    private fun downloadTestTraffic() {
        var lastError = "无可用地址"
        for (url in testUrls) {
            try {
                val local = url.contains("127.0.0.1") || url.contains("10.0.2.2")
                val conn = URL(url).openConnection() as HttpURLConnection
                // 本机地址失败要走得快，别让用户等：环回/宿主机映射连不上就是没有本地服务
                conn.connectTimeout = if (local) 1500 else 5000
                conn.readTimeout = 15000
                conn.requestMethod = "GET"
                conn.setRequestProperty("Range", "bytes=0-8388607")
                var total = 0
                var sincePause = 0
                conn.inputStream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (total < 8 * 1024 * 1024) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        sincePause += n
                        // 本地环回太快（毫秒级传完），限速到 ~3MB/s 才能观察到速率变化
                        if (local && sincePause >= 128 * 1024) {
                            sincePause = 0
                            Thread.sleep(40)
                        }
                    }
                }
                conn.disconnect()
                if (total > 0) {
                    val mb = total / 1024 / 1024
                    runOnUiThread {
                        Toast.makeText(this, "测试流量完成（${mb}MB）", Toast.LENGTH_SHORT).show()
                    }
                    return
                }
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
            }
        }
        runOnUiThread {
            Toast.makeText(this, "下载失败：$lastError", Toast.LENGTH_SHORT).show()
        }
    }

    private inner class AppAdapter : BaseAdapter() {
        private var items: List<AppSpeed> = emptyList()

        fun submit(list: List<AppSpeed>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = items[position].uid.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.item_app_speed, parent, false)
            val item = items[position]
            val icon = v.findViewById<ImageView>(R.id.ivIcon)
            val label = v.findViewById<TextView>(R.id.tvLabel)
            val detail = v.findViewById<TextView>(R.id.tvDetail)
            val speed = v.findViewById<TextView>(R.id.tvSpeed)
            item.icon?.let { icon.setImageDrawable(it) } ?: icon.setImageResource(android.R.drawable.sym_def_app_icon)
            label.text = item.label
            detail.text = if (item.uid < 0) {
                "系统级流量 · 无法按应用拆分"
            } else buildString {
                append("UID ")
                append(item.uid)
                item.pkg?.let { append(" · "); append(it) }
            }
            speed.text = "↓ ${NetRepo.fmt(item.rxBps)}\n↑ ${NetRepo.fmt(item.txBps)}"
            return v
        }
    }
}
