package com.issd.netspeed

import android.content.pm.PackageManager
import android.graphics.drawable.Drawable

/** 单个 UID 的实时速率（字节/秒） */
data class AppSpeed(
    val uid: Int,
    val label: String,
    val pkg: String?,
    val icon: Drawable?,
    val rxBps: Double,
    val txBps: Double
) {
    val totalBps: Double get() = rxBps + txBps
}

/** 一次采样结果 */
data class NetSample(
    val totalRxBps: Double,
    val totalTxBps: Double,
    val apps: List<AppSpeed>,
    val timestamp: Long
)

object NetRepo {
    interface Listener {
        fun onSample(s: NetSample)
    }

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<Listener>()

    /** uid -> (显示名, 包名, 图标)，应用启动时后台构建一次 */
    @Volatile
    var uidInfo: Map<Int, UidEntry> = emptyMap()
        private set

    data class UidEntry(val label: String, val pkg: String?, val icon: Drawable?)

    fun addListener(l: Listener) {
        listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    fun publish(s: NetSample) {
        for (l in listeners) l.onSample(s)
    }

    /** 常见系统共享 UID 的可读名称（这些 UID 不属于任何单一应用） */
    private val systemUidNames = mapOf(
        1000 to "系统服务 (system)",
        1001 to "电话/无线电 (radio)",
        1002 to "蓝牙",
        1003 to "媒体 (media)",
        1013 to "媒体服务",
        1023 to "媒体存储 (media_rw)"
    )

    /**
     * 枚举已安装应用，按 UID 归组（共享 UID 的多个包合并为一个条目）。
     * 包含所有 UID：普通应用（>=10000）各自成条目；uid<10000 的系统共享 UID
     * （system/radio 等，系统升级 OTA、下载管理器走这些 UID）用 systemUidNames 命名。
     * 必须在后台线程调用（loadIcon 较慢）。
     */
    fun buildUidMap(pm: PackageManager) {
        val map = LinkedHashMap<Int, UidEntry>()
        val count = LinkedHashMap<Int, Int>()
        val pkgs = try {
            pm.getInstalledPackages(PackageManager.GET_META_DATA)
        } catch (_: Exception) {
            emptyList()
        }
        for (info in pkgs) {
            val ai = info.applicationInfo ?: continue
            val uid = ai.uid
            count[uid] = (count[uid] ?: 0) + 1
            if (!map.containsKey(uid)) {
                // 系统共享 UID 优先用固定名称，避免取到任意一个成员包的名字
                val sysName = if (uid < 10000) systemUidNames[uid] else null
                val label = sysName ?: try {
                    pm.getApplicationLabel(ai).toString()
                } catch (_: Exception) {
                    info.packageName
                }
                val icon = try {
                    ai.loadIcon(pm)
                } catch (_: Exception) {
                    null
                }
                map[uid] = UidEntry(label, info.packageName, icon)
            }
        }
        // 共享 UID 出现多个包时在名字上标明（仅普通应用）
        for ((uid, entry) in map) {
            val n = count[uid] ?: 1
            if (n > 1 && uid >= 10000) map[uid] = entry.copy(label = "${entry.label} 等${n}个包")
        }
        // 补充没有安装包归属的常见系统 UID，保证 radio 等流量也有归属
        for ((uid, name) in systemUidNames) {
            if (!map.containsKey(uid)) map[uid] = UidEntry(name, null, null)
        }
        uidInfo = map
        android.util.Log.d(
            "NetSpeed",
            "uidMap=${map.size} 含system1000=${map.containsKey(1000)} 含radio1001=${map.containsKey(1001)}"
        )
    }

    /** 速率格式化：B/s -> KB/s -> MB/s -> GB/s */
    fun fmt(bps: Double): String {
        if (bps <= 0) return "0 B/s"
        val kb = bps / 1024.0
        if (kb < 1) return "${bps.toLong()} B/s"
        val mb = kb / 1024.0
        if (mb < 1) return String.format("%.1f KB/s", kb)
        val gb = mb / 1024.0
        if (gb < 1) return String.format("%.2f MB/s", mb)
        return String.format("%.2f GB/s", gb)
    }

    /** 磁贴等窄空间用的紧凑格式：82B / 12K / 1.2M / 3.0G */
    fun fmtCompact(bps: Double): String {
        if (bps <= 0) return "0B"
        val kb = bps / 1024.0
        if (kb < 1) return "${bps.toLong()}B"
        val mb = kb / 1024.0
        if (mb < 1) return String.format("%.0fK", kb)
        val gb = mb / 1024.0
        if (gb < 1) return String.format("%.1fM", mb)
        return String.format("%.1fG", gb)
    }
}
