# NetSpeedMonitor · 网速监控

安卓实时网速悬浮窗 + 逐应用速率排行。**零第三方依赖**，APK 不到 1 MB，全部在本机计算，不联网、不上报。

<p align="center">
  <img src="docs/screenshot-main.png" width="300" alt="主界面：总网速、App 速率排行、右下角悬浮窗"/>
</p>

## 功能

- **总网速悬浮窗**：右下角半透明浮层，实时显示 `↓ / ↑`；可拖动，切到桌面/游戏后继续刷新
- **悬浮球点击看前三**：点一下悬浮球，就地弹出当前速率前三名（`1. Chrome ↓240K ↑1K`），6 秒无操作自动收起
- **App 速率排行**：按 UID 归因到具体应用（图标 + 名称 + 包名），按速率降序
- **「其他（无法归属）」条目**：兜住 VPN、内核等确实无法归属到某个应用的流量
- **控制中心磁贴**：下拉面板一格开关，激活时副标题直接显示实时速率（形如 `↓92K ↑93K`）
- **一键测试流量**：内置下载按钮，验证采样链路是否正常

## 下载安装

从 [Releases](https://github.com/ArielRan/NetSpeedMonitor/releases) 下载 APK 安装；也可以按下方"构建"一节自行编译。

| 要求 | 说明 |
|---|---|
| Android 8.0（API 26）及以上 | `minSdk 26` |
| **「使用情况访问」权限** | **必需**。系统设置 → 特殊应用权限 → 使用情况访问 → 允许"网速监控"。没有它只能看到总网速，看不到各应用 |
| 悬浮窗权限 | 首次点"显示悬浮窗"会跳系统授权页 |
| 通知权限（Android 13+） | 前台服务常驻通知需要 |

> 不需要 root，不需要 Shizuku。但**需要「使用情况访问」**——这是 Android 自 7.0 起对逐应用流量数据的硬性门槛，没有绕过的办法。

## 截图

点悬浮球就地展开前三名：

<p align="center">
  <img src="docs/screenshot-popup.png" width="300" alt="悬浮球展开显示 Top3"/>
</p>

控制中心磁贴，激活时副标题直接显示实时速率（`↓114K ↑114K`）：

<p align="center">
  <img src="docs/screenshot-tile.png" width="300" alt="控制中心磁贴"/>
</p>

## 构建

要求：JDK 17、Android SDK（compileSdk 35）。

```bash
git clone https://github.com/ArielRan/NetSpeedMonitor.git
cd NetSpeedMonitor
./gradlew assembleDebug        # Windows 用 gradlew.bat assembleDebug
```

APK 输出在 `app/build/outputs/apk/debug/`。

要出正式包（`assembleRelease`）需要签名材料：在项目根目录放 `key.properties`（storeFile / storePassword / keyAlias / keyPassword），
两者都已加入 `.gitignore`。**没有这个文件时会自动回退 debug 签名**，所以 clone 下来不配签名也能直接构建。

项目刻意不引入 androidx / Compose / 协程：界面用 framework 的 `ListView`，采样循环用 `Handler.postDelayed`，监听用自建 `CopyOnWriteArrayList`。因此没有依赖解析风险，包体也压到了 0.6 MB。

## 实现要点

### 两套数据源，各管一段

| 数据 | 来源 | 说明 |
|---|---|---|
| 整机实时速率 | `TrafficStats.getRxBytes(ifaceName)`（API 31+ 逐物理网卡累加） | 1 秒采样，差值 ÷ 间隔，即时可用；排除 tun/tap 等虚拟接口，**开 VPN 不会双算** |
| 逐应用速率 | `NetworkStatsManager.querySummary()` | 需要「使用情况访问」权限，约 7~8 秒才刷新一次 |

**为什么逐应用不能用 `TrafficStats`**：从 Android 7.0 起，`getUidRxBytes(uid)` **只对调用者自己的 UID 返回值**，其它 UID 一律返回 `UNSUPPORTED(-1)`。这不是"系统应用受限"，是对所有第三方应用一视同仁的隐私限制。官方文档原话：

> Starting in `Build.VERSION_CODES.N` this will only report traffic statistics for the calling UID. It will return `UNSUPPORTED` for all other UIDs for privacy reasons.

早期版本本项目用 `TrafficStats` 逐 UID 采样，结果在真机上"抖音在跑、排行却一条不显示，全进了系统及其他"——原因就是这个。

### 精度：为什么逐应用做不到 1 秒级

`NetworkStatsManager` 的逐 UID 计数不是实时的：内核（eBPF）在实时记账，但系统服务 NetworkStatsService 大约每 **7~8 秒**才把这些计数刷进可查询的统计库（实测每次跳变 2451 KB，正好等于 7.6 s × 320 KB/s 的稳定下载）。查询本身很快（几十毫秒），**查得更勤、只查前几名都不会让数据变新**。

因此排行这里每 1.5 秒拉一次全 UID 累计值，保留 60 秒快照，用「最新快照 − 约 10 秒前的快照」求速率。窗口不能再短：实测 6 秒窗口下，某一行会间歇性整条消失（窗口里没赶上入库块），8 秒窗口则稳定低报约 25%。

> 想要真正的逐应用 1 秒实时，只有两条路：`VpnService` 抓包按 `getConnectionOwnerUid` 自行归属（无需 root，但要实现用户态 TCP/IP 转发），或 root 读 eBPF。前者是后续版本的方向。

### 残差的延迟对齐

`其他 = 总速率 − Σ已归因速率`。但逐 UID 数据比总量晚约 4 秒入库，直接相减会凭空多出大量"其他"（实测能虚高到占比 48%）。因此计算残差时把总量也回退 4 秒，取历史点对齐时间窗，误差降到 1% 以内。

### 归因：UID 映射

用 `PackageManager.getInstalledPackages()` 建 `uid → (名称, 包名, 图标)` 映射，共享 UID 的多个包合并成一条并标"等 N 个包"。

注意 Android 11+ 的**包可见性限制**：不声明 `QUERY_ALL_PACKAGES` 时只能看到自己，排行里会全是 `UID 10194` 这种裸编号。本项目已声明该权限。

### 前台服务

`foregroundServiceType="dataSync|specialUse"`。`dataSync` 在 Android 15（targetSdk 35）上有累计 6 小时上限，常驻监控会被系统静默掐掉；`specialUse` 无时长限制，需在 manifest 用 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` 声明用途。

持有 `SYSTEM_ALERT_WINDOW` 权限时，系统会豁免"后台启动前台服务"限制（日志中可见 `code:SYSTEM_ALERT_WINDOW_PERMISSION`），磁贴因此可以直接拉起监控。

### 状态栏与 edge-to-edge

targetSdk 35 在 Android 15 上强制 edge-to-edge，内容会画到状态栏底下（表现为标题被状态栏压住）。本项目主动调用 `setDecorFitsSystemWindows(false)`，再用 `OnApplyWindowInsetsListener` 把顶部占位视图高度设为状态栏 inset、给根布局加底部导航栏 padding，各版本表现一致。

坑：`layoutParams.apply { height = top }` 后赋回同一个对象**不会触发** `requestLayout`，必须 new 一个 `LayoutParams`，否则占位高度永远是 0。

### 悬浮窗

`WindowManager` + `TYPE_APPLICATION_OVERLAY`。注意 Android 11+ 默认会按系统栏做 inset，需 `fitInsetsTypes = 0`，坐标才是屏幕绝对坐标，否则悬浮窗会被状态栏高度顶下去、压住界面控件。

### 磁贴

`TileService` + `BIND_QUICK_SETTINGS_TILE`，参考 [v2rayNG](https://github.com/2dust/v2rayNG) 的 `QSTileService` 做法：`onStartListening()` 同步状态并订阅数据，`onClick()` 切换服务，副标题用 `tile.subtitle`（API 29+）。

磁贴副标题空间很窄，`↓ 82 B/s ↑ 82 KB/s` 会被截断成 `↓ 82 B/s ↑ 82…`，所以单独做了紧凑格式（`82B / 12K / 1.2M`）。另外 QS 紧凑布局（通知列表那屏）本来就不渲染副标题，完整展开才可见——这不是 App 的 bug。

App 无法静默把磁贴塞进控制中心，Android 13+ 走 `StatusBarManager.requestAddTileService()` 弹系统请求，其余版本需用户手动拖入。

## 权限

| 权限 | 用途 |
|---|---|
| `PACKAGE_USAGE_STATS`（使用情况访问） | 读取其它应用的流量统计，逐应用排行的前提 |
| `QUERY_ALL_PACKAGES` | 把 UID 映射成应用名与图标（Android 11+ 包可见性） |
| `SYSTEM_ALERT_WINDOW` | 悬浮窗 |
| `FOREGROUND_SERVICE` / `..._DATA_SYNC` / `..._SPECIAL_USE` | 后台持续采样 |
| `POST_NOTIFICATIONS` | 前台服务常驻通知 |
| `INTERNET` | 仅"测试流量"按钮下载测试数据；监控本身不联网 |

无网络请求、无统计 SDK、不上传任何数据。

## 已知限制

- 逐应用速率是**近 10 秒平均**，不是 1 秒瞬时值——受系统统计刷新粒度限制（约 7~8 秒）
- 走 `127.0.0.1` 环回接口的流量不进系统统计，会落到"其他"
- 共享 UID 的多个包合并为一条，无法分别计量
- 只统计实时速率，暂不支持历史用量（按天/按周）
- 未区分 WiFi 与移动数据
- 部分国产 ROM 需手动把 App 加入电池优化白名单，否则后台采样会被杀

## 许可证

[GPL-3.0](LICENSE)。

## 致谢

- [v2rayNG](https://github.com/2dust/v2rayNG) —— 快捷设置磁贴的实现参考
