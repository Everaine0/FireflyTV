# FireflyTV 设计说明（当前状态）

> 更新：2026-12 ｜ 目标版本：1.2.1（versionCode 10），当前工作树包含架构重做
> 本文只描述**现在代码实际怎么做**。历史故障的复现过程、实测数据和源码核对结论全部在
> [`docs/DEVLOG.md`](DEVLOG.md)，不再在这里重复。

## 1. 目标与边界

FireflyTV 是给老人用的 Android TV 播放器：片源放在家里的 NAS 上，通过 SMB 直接播放。
界面只保留电视上最容易理解的动作，不做内容运营，不做账号体系。

**明确不做**：

- 刮削、海报墙、选集页、进度条/暂停界面；
- 返回键功能、字幕、语音播报（TTS）；
- 联网盘、云端账号、广告、遥测；
- 手机端 App：配置只需要一次性的网页。

**明确要做好的**：

- 打开就在播，回到上次的库、剧、集和位置；
- 方向键/OK 的反馈必须立刻可见；
- NAS 慢、硬盘休眠、直播断流时自己恢复，不让用户面对死页面；
- 出问题时给一句人话，并自动低频重试。

## 2. 使用流程

1. 电视启动 → 已配置则显示开机页并开始在后台连接 NAS。
2. 开机页最少停留 5 秒（从真正绘制到屏幕算起），最多 90 秒；画面准备好后淡出。
3. 进入上次的媒体库：
   - 视频库：回到上次看的剧、集、毫秒位置；
   - 直播库：回到上次的频道。
4. 日常只用三组键：←→ 换库，↑↓ 换剧/换频道，OK 看天气与日历。
5. 整部剧最后一集正常播完 → 剧终页倒计时 10 秒 → 自动从第 1 集重播；OK 立即重播。
6. 设置/信息键双击 → 诊断页；诊断页内再双击 → 配置页（家庭维护）。

## 3. 配置与家庭维护

首次开机没有配置时，电视显示二维码和一行局域网地址。手机/电脑打开后填：

- **NAS（必填）**：地址（建议 IP）、共享文件夹、可选根目录、账号、密码、域；
- **天气（可选）**：心知天气私钥 + 城市名或「纬度:经度」。

保存时电视会分别实测 SMB 和天气；全部通过才落盘并关闭配置服务。配置网页的一次性 token
只放在二维码链接里，保存成功后服务立即关闭。

**维护性重入**：

- 诊断页打开时，再双击「设置 / 信息」键 → 进入配置页；
- 配置页是维护入口时，再双击「设置 / 信息」键 → 取消并返回播放；
- 配置重入**不会清空观看记录**；只有 `pm clear` / 系统「清除应用数据」才会清空。
- 配置页保存后：清空内存与落盘的 NAS 目录缓存、清空旧天气缓存、进入开机页并重新起播。

配置页打开期间，除音量键外所有按键都被吞掉；方向键和 OK 不会穿透去切库或打开天气浮层。
如果电视还没拿到局域网 IP，配置页显示离线说明，并每 1 秒自动重试，IP 就绪后自动启动
配置服务并刷新二维码。

## 4. 按键

| 按键 | 行为 |
| :--- | :--- |
| ← / → | 换媒体库，循环；首次按下立即响应 |
| ↑ / ↓ | 视频库换剧、直播库换频道，循环 |
| OK | 天气 + 时间 + 农历 / 节气 / 节日浮层（纯文字，约 10 秒淡出） |
| 设置 / 信息 双击 | 打开诊断页；诊断页内再双击进入配置页 |
| 诊断页内 OK | 关闭诊断页 |
| 音量 + / - / 静音 | **永远透传给系统**，任何页面都不拦截 |

- 方向键防抖 **800ms**，使用单调时钟；长按连发在 `PlaybackController.handleKey` 里吞掉。
- 配置页：除音量键外全部吞掉；维护性配置页允许设置/信息双击取消。
- 开机页期间方向键被吞掉，避免用户看不见背后却切换了内容。
- 诊断页 30 秒自动关闭；标题带版本号，方便用户报障时读出包版本。

## 5. 媒体库结构

```
\\NAS\media\
├── 电视剧\             ← 视频库：库/剧名/剧集文件
│   └── 水浒传\        → 水浒传01.mkv ...
├── 电影\               ← 视频库，也可以是平铺的：库/电影.mp4（单集）
└── 直播\               ← 含 .m3u / .m3u8 即识别为 IPTV 库
```

- 视频库顶层：子文件夹和散装视频文件都算「一部剧」；散装文件是单集。
- 剧集路径：
  - 普通结构：`库/剧名/集名`；
  - 多季结构：`库/剧名/季名/集名`，`episodesDetailed` 返回带季目录的集名；
  - 散装文件：集名就是剧名，路径不再多一层。
- 显示名用 `Scanner.displayName` 去掉视频扩展名（`霸王别姬.mp4` → `霸王别姬`）；
  多集剧在 HUD/浮层/诊断页显示 `剧名 · 第 N 集`。
- 后缀不可信时按内容探测（读取文件头）；这是慢路径，只在后缀全不认识时走。
- 落盘缓存：
  - 结构版本 `FF2`，集列表按 `(库, 剧)` 存；
  - 正文在 `filesDir/library_cache.txt`，通过 `library_cache.tmp` + `renameTo` 原子写入；
  - SharedPreferences 只保留缓存 key / epoch，避免每 5 秒的观看记录连带重写整份目录缓存。

## 6. 播放行为

### 6.1 双 SMB 连接

- **元数据连接**：`SmbStore.with(cfg)` 串行处理列库、列剧、列集、配置试连。
- **播放连接**：`SmbRandomAccessSource` 自己持有一个 `SmbClient`，底层共享同一个
  `SMBClient`，但 connection/session/share 与扫描分开。
- 后台扫描失败、重连、`SmbStore.drop()` 不会关闭正在播放的视频句柄。
- `SmbStore.run` 只在 `isSessionGone` 为真时丢弃缓存连接；`OBJECT_NAME_NOT_FOUND`
  这类预期错误不会销毁连接。

### 6.2 起播与探测

- 点播起播优先用 `library_cache` 的剧/集列表，再后台刷新；缓存新鲜（10 分钟）时不重复列集。
- 点播 `probesize` 不低于 **16MB**、`analyzeduration` 3 秒；娘道一类 MPEG-TS/AC-3
  片源必须留足探测窗口，否则会「有画面没声音」。
- 先挂 Surface 再 `prepareAsync`：MediaCodec 解码器在准备阶段创建，没 Surface 会建出
  “收数据不出画面”的假解码器。
- 点播打开 NAS 文件时可能阻塞（硬盘休眠）；引擎在自己的线程里做，界面不卡。
- 直播：HTTP/HLS 设置 `timeout` + `http_persistent=0` + `reconnect=1`；
  RTSP 设置 `rtsp_transport=tcp` + `stimeout`，**绝不设置 `timeout`**；
  UDP 使用 10 秒 `timeout`，由存活看门狗兜底。DNS 缓存关闭。
- 硬解选项统一在 `VideoDecodePolicy`：MediaCodec 优先、软解兜底，保留 Main10 防线、
  解码器禁用名单和 `vdec_type` 真值检查；字幕选项固定为 `0`。

### 6.3 硬件与启动保护

- `VideoDecodePolicy.options` 保留 `mediacodec-all-videos`、`mediacodec-avc`、
  `mediacodec-hevc`、`mediacodec-mpeg2`、`mediacodec-handle-resolution-change`、
  `opensles=0`、`max-fps=61/31`、`overlay-format=_ES2` 等实机验证过的值。
- 起播失败在 90 秒 / 4 次宽限内自动重试；硬解选码后若长时间无首帧，引擎先按数据流动/
  缓存判断是 NAS 慢还是解码器坏，只有后者才退软解并拉黑解码器。
- `BootGate`：最少 5 秒、最多 90 秒；可重试故障先压 5 秒（`BOOT_FAULT_GRACE_MS`），
  同批 5 秒内的多次失败只计一次（`countTransient`）。
- `FlashGate`：换库过渡页最少 500ms、最多 15 秒；用户 retarget 重置计时，
  内部空库跳过只改文字，不重置。
- 开机页遇到直播：只静音，不暂停（暂停可能被服务端掐流）；点播先暂停，READY 时恢复。
- `stallWatchdog` 不再做排队时间减法，只依据 `decodedAnyFrame`、`isOpeningSource`（最多 60 秒）、
  `waitingForHardwareStart` 和 `canFallbackToSoftware`。

### 6.4 播放器选项与诊断真值

| 项 | 当前值 / 行为 |
| :--- | :--- |
| 点播缓冲 | `packet-buffering=0`，`max-buffer-size=15MB` |
| 点播探测 | `probesize >= 16MB`，`analyzeduration=3s` |
| 直播 HLS | `timeout`（微秒）+ `http_persistent=0` + `reconnect=1` |
| 直播 RTSP | `rtsp_transport=tcp` + `stimeout`；禁止 `timeout` |
| 直播 UDP | `timeout=10s`；无连接，靠看门狗 |
| DNS | `dns_cache_timeout=0`、`dns_cache_clear=1` |
| 字幕 | `subtitle=0`，完全不显示 |
| 解码真值 | `getVideoDecoder()`：1=软解 / 2=MediaCodec |
| 诊断页 | 双击设置/信息打开；12 行上限；1Hz 刷新；30 秒自动关闭 |

- 丢帧显示是**比例**（0..1），不是每秒帧数；`PlaybackVerdict` 用它判断瓶颈在解码还是送显。
- 硬解静默回落软解时拉黑当前解码器，下次自动换下一个候选；`Main10` 没有声明支持时直接拒绝硬解。
- 播放中存活看门狗只看直播的 `BUFFERING_START` 与输出帧率；点播没有可信的“悄悄死掉”判据，
  不用错误的 0 帧率去打断正常播放。

### 6.5 观看记录

- 每部剧一条记录：`(库, 剧, 集, 毫秒, 写入时间)`；直播不记进度，只记频道号。
- 播放中每 5 秒写一次；换剧/换库/退到后台立即写。
- 只认 `Spot`（真正交给播放器的那一集）；`playEpisodeNow` 才认领，排队等 Surface 时不认领。
- 进度问不出来（≤0）时不写，保留上一次的好记录；自动连播用 `autoAdvanceResumeMs`，
  不用 0 覆盖下一集的续播点。
- 进入剧终页时立即把该剧记录重置为 `episode=0, posMs=0`；倒计时期间关电视或换台
  也不会把用户困在最后一集结尾。

## 7. 新架构分层

```
MainActivity（Activity 壳）
  ├─ ScreenHost             SurfaceView + 全部覆盖页，固定 z-order
  ├─ PlaybackController     导航/观看记录/天气/看门狗/配置服务/诊断页
  ├─ MediaRepository        firefly-io：扫描、缓存、天气、音频探测
  └─ IjkPlaybackEngine      firefly-engine：单线程 Actor
```

- **MainActivity**：只负责窗口、SurfaceHolder 回调、音频焦点、按键转交、生命周期委托。
- **ScreenHost**：拥有 `SurfaceView` 和 8 个覆盖页，顺序固定为
  `SurfaceView < ConfigScreen < SwitchFlash < Overlay < Hud < ShowEnd < Fault < Boot < Diag`。
- **MediaRepository**：一条 `firefly-io` 线程；缓存、列库/列剧/列集/频道、天气、音频探测
  都在这里。列库有 generation，旧扫描结果不会覆盖新结果。
- **PlaybackController**：所有播放编排在主线程；延迟任务全部是命名字段，统一由
  `scheduleSession` / `scheduleLifecycle` 管理。`sessionGen` 在起播、换库、进配置、
  剧终重播时递增，旧任务醒来会自行退出。
- **IjkPlaybackEngine**：一条 `firefly-engine` `HandlerThread`；起播、释放、看门狗、重连
  全部串行。`playGen` 防止旧播放器的迟到回调作用到新播放上。对外查询方法只读
  `@Volatile player` 并包 `runCatching`，主线程诊断不会死锁。
- **PlaybackErrorPolicy**：纯函数决定直播重连 / 硬解回退 / 报错；直播错误优先于硬解兜底，
  只有 `codecSelected == true` 的非 I/O 错误才退软解。
- **时钟**：超时、防抖、看门狗、倒计时、HUD、剧终页、启动宽限、`onNewIntent` 节流
  全部用 `SystemClock.elapsedRealtime()`。`System.currentTimeMillis()` 只用于落盘记录、
  天气缓存和屏幕日期。
- **SurfaceView 不变量**：只用 `SurfaceView`，不设 `PixelFormat`、不固定尺寸；
  配置页只是盖在它上面，关闭配置后必须重新 `attach` 正在使用的 Surface。
- **UiScale 不变量**：界面尺寸按逻辑分辨率与 density 校正；每次显示都允许 `ui.refresh()`
  重建字号/间距。4K 电视上不靠裸 dp/sp。

### 7.1 页面关系

- 配置页、过渡页、天气浮层、HUD、剧终页、故障页、开机页、诊断页都是覆盖在 SurfaceView 上的普通 View；
- 视频层始终是 `SurfaceView`，不参与位移/翻页；过渡页只覆盖它，不重建它；
- 页面互斥由 `ScreenHost` 统一处理：故障页会收起浮层/剧终页/过渡页/诊断页；
  剧终页会收起浮层/HUD；配置页打开时其余页面先收起；
- 配置页关闭后 SurfaceView 仍在，播放器必须重新 attach 有效 Surface，不能假设
  `surfaceCreated` 会再回调一次。

## 8. 故障处理与低频自愈

- 起播失败：`StartupGrace` 90 秒、4 次，退避 3/8/15/20 秒。
- 空库 / 空剧：故障页 `retry=false`，60 秒后再试一次（`EMPTY_RETRY_MS`），
  家里补了文件或 NAS 恢复后自动恢复；开机页仍会看到 `retryable=false` 并按规则让位。
- 直播断流：引擎自己退避重连（2 秒起、最多 10 秒），界面显示「信号中断，正在重连…」。
- 看门狗：起播 25 秒判卡死；正在打开 NAS 文件最多宽限 60 秒；硬解等待交给引擎看门狗。
- 故障页重试：10 秒一次；开机页期间可重试故障按批计数，不一次顶掉开机页。
- 配置重入取消：维护性配置页再次双击设置/信息键会关闭配置服务并返回播放。

| 现象 | 判据 | 自动动作 |
| :--- | :--- | :--- |
| 首次打开慢 | `isOpeningSource` / NAS 文件仍在打开 | 宽限到 60 秒，不判解码器坏 |
| 硬解选码后无首帧 | 引擎硬解看门狗 + 数据是否在涨 | 先宽限；确认不是读取慢才退软解 |
| 起播失败但没出过画面 | `StartupGrace` | 90 秒内最多 4 次重试 |
| 播到一半无事件 | 界面层 `stallWatchdog` | 25 秒判卡死；有帧则按已出画面处理 |
| 直播断流 | `LiveStall` + `BUFFERING_START` | 引擎退避重连，界面显示重连提示 |
| 空库/空剧 | 故障页 `retry=false` | 60 秒低频重试，NAS 恢复后自愈 |
| 配置页忘记关 | 设置/信息双击取消 | 关闭 HTTP 服务并重新起播 |

## 9. 已知限制与待真机确认

- 真机 4K HEVC 性能：目标机 MT5520 的 HEVC 解码块约 150 Mpx/秒，4K HEVC 约 18 帧/秒；
  4K H.264 可满帧。换设备后以诊断页「解码」与「结论」两行为准。
- 真机方向键 800ms 防抖的最优值、老人实际按键间隔仍需观察。
- 真机长虹「设置/信息」键 keyCode 仍需确认（已移除 `CATEGORY_HOME` 主屏抢占，避免锁死其他应用）。
- 长按 Home / 返回键在部分电视固件上的行为未逐一验证。
- 4K 面板的逻辑分辨率/density 组合因机型而异，以诊断页「屏幕」行为准。
- 插桩测试需要真实 NAS、直播源与天气 Key；未配置 `local.properties` 时自动跳过。
- 天气接口、https 直播源在 Android 5.1 真机 TLS 握手需最终确认。

## 10. 构建与验证现状

```bash
ANDROID_HOME='D:\AndroidSDK' WIN_ROOT='E:\firefly-build' \
  scripts/win-build.sh testDebugUnitTest assembleDebug assembleDebugAndroidTest assembleRelease
```

- 当前工作树：**322 项单元测试，0 失败**；debug、androidTest、release（R8）均能构建。
- 单元测试覆盖：农历/节气/除夕、缓存、扫描、导航、按键、开机页/过渡页/剧终页门控、
  起播宽限、硬件选码/错误策略、moov、观看记录、天气策略、UI 缩放、播放错误策略、
  按键透传与标题/天气缓存策略。
- 插桩测试需要真实 NAS / 直播源 / 天气 Key，未配置时自动跳过；本轮没有在目标电视上执行。

## 11. 相关文档

- [`docs/DEVLOG.md`](DEVLOG.md)：所有历史硬件/启动/播放故障的复现、实测和根因；
- [`HANDOVER.md`](../HANDOVER.md)：构建、发布、回滚、内核恢复与维护注意事项；
- [`RESEARCH-4K-TV-SCALING.md`](RESEARCH-4K-TV-SCALING.md)：4K UI 缩放调研；
- [`research/ijkplayer-0.8.8-mediacodec-mtk-report.md`](research/ijkplayer-0.8.8-mediacodec-mtk-report.md)：
  ijkplayer 硬解通路逐行核对。
