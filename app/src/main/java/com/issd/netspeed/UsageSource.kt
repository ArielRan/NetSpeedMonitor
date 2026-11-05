package com.issd.netspeed

import android.app.AppOpsManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.Process
import java.util.Calendar

/**
 * 按 UID 的累计流量读取，基于 NetworkStatsManager。
 *
 * 为什么不用 TrafficStats：从 Android 7.0 起，TrafficStats.getUidRxBytes(uid)
 * 只对「调用者自己的 UID」返回值，其它 UID 一律返回 UNSUPPORTED(-1)。
 * 想拿到别的应用的数据，只能用 NetworkStatsManager + 「使用情况访问」权限。
 *
 * 已知特性：系统底层约每 7~8 秒才把 netd 的计数刷进统计库，
 * 所以这里的累计值呈「阶梯状」增长，必须配合滑动窗口取平均，不能直接求 1 秒瞬时值。
 */
object UsageSource {

    /** 一次全量快照：uid -> 累计收发字节（当天 0 点至今） */
    class Totals(
        val rx: HashMap<Int, Long>,
        val tx: HashMap<Int, Long>
    )

    /** 是否已获得「使用情况访问」权限（appops GET_USAGE_STATS） */
    fun hasAccess(ctx: Context): Boolean = try {
        val ops = ctx.getSystemService(AppOpsManager::class.java)
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            ops.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName
            )
        }
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) {
        false
    }

    /** 当天 0 点：固定起点可保证窗口内累计值单调递增，不会因桶滑出而倒退 */
    private fun dayStart(): Long {
        val c = Calendar.getInstance()
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    /**
     * 读取所有 UID 的累计流量（移动 + WiFi 合并）。
     * 无权限或查询失败返回 null。
     */
    fun query(ctx: Context): Totals? = try {
        val nsm = ctx.getSystemService(NetworkStatsManager::class.java)
        val end = System.currentTimeMillis()
        val start = dayStart()
        val rx = HashMap<Int, Long>(256)
        val tx = HashMap<Int, Long>(256)
        val b = NetworkStats.Bucket()
        for (type in intArrayOf(ConnectivityManager.TYPE_MOBILE, ConnectivityManager.TYPE_WIFI)) {
            val st = nsm.querySummary(type, null, start, end)
            if (st != null) {
                while (st.hasNextBucket()) {
                    st.getNextBucket(b)
                    val uid = b.uid
                    if (uid <= 0) continue
                    rx[uid] = (rx[uid] ?: 0L) + b.rxBytes
                    tx[uid] = (tx[uid] ?: 0L) + b.txBytes
                }
                st.close()
            }
        }
        Totals(rx, tx)
    } catch (e: Exception) {
        android.util.Log.w("NetSpeed", "usage query failed: ${e.javaClass.simpleName} ${e.message}")
        null
    }
}
