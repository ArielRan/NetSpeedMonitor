# NetSpeedMonitor · 网速监控

安卓实时网速悬浮窗 + 逐应用速率排行。**零第三方依赖**，APK 不到 1 MB，全部在本机计算，不联网、不上报。

<p align="center">
  <img src="docs/screenshot-main.png" width="300" alt="主界面：总网速、App 实时排行、右下角悬浮窗"/>
</p>

## 功能

- **总网速悬浮窗**：右下角半透明浮层，实时显示 `↓ / ↑`；可拖动，切到桌面/游戏后继续刷新
- **App 实时速率排行**：按 UID 归因，列出每个应用的收/发速率，按速率降序，含图标与应用名
- **「系统及其他」条目**：把无法归因到具体应用的流量（系统升级、下载管理器、radio 等）以残差形式单列，保证"总量 = 各条目之和"能对得上
- **控制中心磁贴**：下拉面板一格开关，激活时副标题直接显示实时速率（形如 `↓92K ↑93K`）
- **一键测试流量**：内置下载按钮，验证采样链路是否正常

## 下载安装

从 [Releases](https://github.com/ArielRan/NetSpeedMonitor/releases) 下载 APK 安装；也可以按下方"构建"一节自行编译。

| 系统要求 | 说明 |
|---|---|
| Android 8.0（API 26）及以上 | `minSdk 26` |
| 悬浮窗权限 | 首次点"显示悬浮窗"会跳系统授权页 |
| 通知权限（Android 13+） | 前台服务常驻通知需要 |

> 统计依赖系统公开 API `TrafficStats`，**不需要 root，不需要 Shizuku，也不申请"使用情况访问"权限**。

## 截图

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

项目刻意不引入 androidx / Compose / 协程：界面用 framework 的 `ListView`，采样循环用 `Handler.postDelayed`，监听用自建 `CopyOnWriteArrayList`。因此没有依赖解析风险，包体也压到了 0.8 MB。

## 实现要点

### 采样：累计计数器求差

`TrafficStats.getTotalRxBytes()` 读全局累计字节，`getUidRxBytes(uid)` 读单应用累计字节；每秒采样一次，差值 ÷ 间隔 = 速率。计数器回退（重启、重置）时差值钳到 0。

### 归因：UID 映射

用 `PackageManager` 枚举已安装应用，建 `uid → (名称, 包名, 图标)` 映射。共享 UID 的多个包合并成一条，名字后标"等 N 个包"。

### 系统流量：为什么是"残差"而不是拆分

这是本项目最需要说清的一点。

- `TrafficStats` **只对 `uid >= 10000` 的应用返回有效值**。实测 Android 14：`getUidRxBytes(1000)` 与 `(1001)` 均返回 `-1`（`UNSUPPORTED`），而系统自己的 `dumpsys netstats` 里却有 `{uid=1000, package=android}` 记录 —— 系统记了，API 层不给。
- `NetworkStatsManager` + "使用情况访问"权限能查系统 UID，但它的统计粒度是**按小时聚合的桶**，秒级窗口查不到数据，拿来算实时速率只会跳变，因此没有采用。

所以系统级流量（OTA 升级、DownloadManager、radio 协议栈）用残差体现：

```
系统及其他 = 总速率 − Σ已归因应用速率
```

> 想精确拆到具体系统组件，只能 root 后读 eBPF/qtaguid，或用 `VpnService` 抓包按 `getConnectionOwnerUid` 归属——复杂度高一个量级，不在本项目范围内。

### 前台服务

`foregroundServiceType="dataSync|specialUse"`。`dataSync` 在 Android 15（targetSdk 35）上有累计 6 小时上限，常驻监控会被系统静默掐掉；`specialUse` 无时长限制，需在 manifest 用 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` 声明用途。

持有 `SYSTEM_ALERT_WINDOW` 权限时，系统会豁免"后台启动前台服务"限制（日志中可见 `code:SYSTEM_ALERT_WINDOW_PERMISSION`），磁贴因此可以直接拉起监控。

### 悬浮窗

`WindowManager` + `TYPE_APPLICATION_OVERLAY`。注意 Android 11+ 默认会按系统栏做 inset，需 `fitInsetsTypes = 0`，坐标才是屏幕绝对坐标，否则悬浮窗会被状态栏高度顶下去、压住界面控件。

### 磁贴

`TileService` + `BIND_QUICK_SETTINGS_TILE`，参考 [v2rayNG](https://github.com/2dust/v2rayNG) 的 `QSTileService` 做法：`onStartListening()` 同步状态并订阅数据，`onClick()` 切换服务，副标题用 `tile.subtitle`（API 29+）。

磁贴副标题空间很窄，`↓ 82 B/s ↑ 82 KB/s` 会被截断成 `↓ 82 B/s ↑ 82…`，所以单独做了紧凑格式（`82B / 12K / 1.2M`）。另外 QS 紧凑布局（通知列表那屏）本来就不渲染副标题，完整展开才可见——这不是 App 的 bug。

App 无法静默把磁贴塞进控制中心，Android 13+ 走 `StatusBarManager.requestAddTileService()` 弹系统请求，其余版本需用户手动拖入。

## 权限

| 权限 | 用途 |
|---|---|
| `INTERNET` | 仅"测试流量"按钮下载测试数据；监控本身不联网 |
| `SYSTEM_ALERT_WINDOW` | 悬浮窗 |
| `FOREGROUND_SERVICE` / `..._DATA_SYNC` / `..._SPECIAL_USE` | 后台持续采样 |
| `POST_NOTIFICATIONS` | 前台服务常驻通知 |

无网络请求、无统计 SDK、不上传任何数据。

## 已知限制

- 系统 UID（system / radio / OTA）无法拆分为具体组件，只能汇总为"系统及其他"
- 共享 UID 的多个包合并为一条，无法分别计量
- 只统计实时速率，暂不支持历史用量统计（按天/按周）
- 未区分 WiFi 与移动数据
- 部分国产 ROM 需手动把 App 加入电池优化白名单，否则后台采样会被杀

## 许可证

[GPL-3.0](LICENSE)。

## 致谢

- [v2rayNG](https://github.com/2dust/v2rayNG) —— 快捷设置磁贴的实现参考
