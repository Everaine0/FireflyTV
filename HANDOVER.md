# HANDOVER：构建、发布与维护记录

最后更新：2026-11-30 ｜ 当前版本 1.1.4（versionCode 8）｜ code commit `7698d69` ｜ tag `v1.1.4`

## 仓库与发布

- Gitea：`http://8.146.238.150:10200/everaine/firefly-tv`，分支 `main`。
- GitHub 镜像：`https://github.com/Everaine0/FireflyTV`（公开）；`main` 与 tags 同步，
  Release `v1.1.4` 提供 `FireflyTV-v1.1.4.apk`：
  `https://github.com/Everaine0/FireflyTV/releases/tag/v1.1.4`。
  推送用 Windows Git Credential Manager 的 Everaine0 账号（token 不进仓库）。
- Release：`v1.1.4`，资产 `FireflyTV-v1.1.4.apk`（24,758,423 B，
  SHA-256 `cd86e43efc79800b990982175f64f6819539f344253cc36d1af1106b0aa6c7e0`）；
  本地留档 `firefly-apk/firefly-tv-1.1.4.apk`（`firefly-apk/` 不入库）。
- 回滚：到 `v1.1.3` 的 Release 下载 `FireflyTV-v1.1.3.apk`（24,758,131 B，
  SHA-256 `81217249916e92f335072cc039eb17d29d70aa4972d11a1a6a81453402c54668`）；
  本版 Release 不再重复上传上一版 APK。
- 包名 `com.firefly.tv`；签名复用 Windows debug keystore
  （证书 SHA-256 `da14fe1d035dff9284bbbbbd91715d98c88aa10064b63fa36245bf67b4186272`）。
  同签名覆盖安装保留配置和观看记录。
- `app/libs/ijkplayer-full-0.8.8.aar` 是本地二进制、不入库；Release APK 内含三个 ABI 的
  `libijk*.so`，本身就是这份内核的可用恢复源。

## 构建（WSL 编辑，Windows 构建）

本机访问不到 services.gradle.org，Gradle 只能用 Windows 缓存里的 8.11.1，所以真正的构建由
Windows 侧跑：

```bash
ANDROID_HOME='D:\AndroidSDK' WIN_ROOT='E:\firefly-build' \
  scripts/win-build.sh testDebugUnitTest assembleRelease
```

脚本会同步 `app/src`、`app/build.gradle.kts`、`app/proguard-rules.pro` 与
`app/libs/ijkplayer-full-0.8.8.aar`，产物回拷到 `build/apk/`。

- Windows 源码树：`E:\firefly-build`
- JDK：`C:\Program Files\Microsoft\jdk-17.0.18.8-hotspot`
- SDK：`D:\AndroidSDK`（build-tools 36.1.0 / platforms 34）
- Gradle：`%USERPROFILE%\.gradle\wrapper\dists\gradle-8.11.1-bin\...`
- 验证结果：293 项单测 0 失败；release 构建正常（缓存热、R8 正常）。
- `scripts/win-build.sh` 在 WSL 侧先建 `build/apk`，否则 `.bat` 的产物回拷会静默失败；
  该脚本有可执行位（755），其余脚本按 README 用 `bash scripts/xxx.sh` 调用。

## 播放内核（自编 AAR）

自编 `libijkffmpeg.so` 的目标：AC-3 / E-AC-3 / MP2 / DTS 解码器 + OpenSSL（https 直播源），
三个 ABI（armeabi-v7a / arm64-v8a / x86），AAR 约 20 MB。

```bash
bash scripts/build-ijkplayer.sh          # 编 FFmpeg + ijkplayer
bash scripts/build-ffmpeg-openssl.sh     # 补 OpenSSL 并重链 libijkffmpeg.so
bash scripts/collect-ijkplayer.sh        # 收集到 build-out/ijkplayer-full
bash scripts/pack-ijkplayer-aar.sh       # 打成 app/libs/ijkplayer-full-0.8.8.aar
```

- 打 AAR 前要把官方四个 AAR 放回 `app/libs/` 根，打完移回 `app/libs/stock-aar/`，
  否则 `fileTree("libs")` 会扫到重复类。
- `build-ffmpeg-openssl.sh` 必须先删旧 `config.h`，否则 `do-compile-ffmpeg.sh` 复用旧配置，
  `--enable-openssl` 永远不生效（症状：编译秒过、https 报 Protocol not found）。脚本已修。
- 检查 OpenSSL 要看 `android/contrib/ffmpeg-<abi>/config.h` 的 `CONFIG_OPENSSL 1`，
  不要用 `find build/ffmpeg-<abi> -name config.h`：会先撞上 toolchain 的 sysroot config。
- 自检：三个 ABI 的 `libijkffmpeg.so` 里 `SSL_connect|OPENSSL_init` 各 3 个；
  `ff_ac3_decoder`、`ff_mp2_decoder`、`ff_dca_decoder` 都在。release APK 的
  `lib/x86/libijkffmpeg.so` 同。

### 源码下载慢时的做法（2026-11-21 实际用了这条）

GitHub 全量 clone `Bilibili/FFmpeg` 太慢（十几分钟还没完），改用 codeload tarball：

1. 下载 tag tarball：`https://codeload.github.com/Bilibili/FFmpeg/tar.gz/refs/tags/ff3.4--ijk0.8.7--20180103--001`
   （libyuv/soundtouch 用 `refs/heads/ijk-r0.2.1-dev` / `ijk-r0.1.2-dev`；
   OpenSSL 用 `refs/tags/OpenSSL_1_0_2n`）。
2. 解压到 `build/ijkbuild/ijkplayer/extra/ffmpeg`（或 openssl/libyuv/soundtouch），
   `git init` + commit + 打同名 tag。
3. 临时改 `build/ijkbuild/ijkplayer/tools/pull-repo-base.sh`（目录已存在就跳过全量 fetch）、
   `tools/pull-repo-ref.sh`（从本地 base clone 而不是远端）、
   `init-android.sh` / `init-android-openssl.sh`（只保留三个 ABI）。
   这些是 build tree 里的临时改动，不在仓库；网络正常时不必改。

### AAR 丢了怎么恢复

1. **从 Release APK 取**（最快）：`unzip -o app-release.apk 'lib/*'`，得到三个 ABI 的
   `libijk*.so`，按 `build-out/ijkplayer-full/<abi>/` 放好，再跑 `pack-ijkplayer-aar.sh`。
2. **全量重编**：上面的四步。
3. 不要从 AVD 的 userdata 里取：之前那个 UI-only 包 `lib/` 是空的，
   先 `unzip -l base.apk | grep lib/` 确认再谈恢复。

## 测试与验证

- 单测：`testDebugUnitTest` 293 项，0 失败（2026-11-30）。
- Release APK：`versionCode 8 / versionName 1.1.4`，minSdk 21 / targetSdk 34，
  native-code 三个 ABI，debug 签名；安装到 AVD API 22/x86 验证过开机页行为。
- 模拟器实测（AVD，NAS 指向不可达地址）：
  - 1.1.2（基线）：开机页约 8 秒后被故障页顶掉，随后「故障页 → 纯黑 10 秒 → 故障页」循环；
  - 1.1.3：开机页一直留着，状态行写「连接超时，检查地址和网络」，连续 3 次重试失败
    （约 50 秒）后才交给故障页；故障页在后续重试期间**保持可见**，不再黑屏；
  - 1.1.4：开机页撑到 55.4 秒（3 批失败 + 5 秒缓冲）才交给故障页；诊断页新增的
    「故障」行显示「连接超时，检查地址和网络」；同批失败（长睡 NAS 同时超时三条）
    由 `BootGateTest` 的 3 项 `countTransient` 测试钉住，模拟器造不出同时超时；
  - 断网（`ifconfig eth0 down`，等 ConnectivityService 掉网）后重启：开机页显示
    「正在等待网络连接…」，不产生「连接超时」假故障；`ifconfig eth0 up` 后约 2 秒
    自动变成「网络已连接，正在打开 NAS…」并继续起播。
- 发布资产核对（2026-12-01）：Gitea/GitHub 的 `v1.0.2`–`v1.1.4` 每个 Release
  只剩一个 `FireflyTV-v<版本>.apk`；上一版回滚包已删，回滚链接指向对应历史 Release
  （全部 HTTP 200）；新补的 GitHub 资产 SHA-256 与本地一致。
- 截图：`docs/images/boot.png`（1.1.2 版式，1.1.3 视觉未变）、`docs/images/switch.png`（换库过渡页）。
  AVD 1920×1080/density 320；配置用 `scripts/push-prefs.sh` + `build/tmp/fake-prefs.xml`
  （gitignored）。过渡页截图是在 debug 预览里隐藏 SurfaceView 后拍的：模拟器软件渲染下
  独立 surface 会盖住普通 View；**release 包没有预览代码**，真实电视上视频层和过渡层正常叠加。
- 未验证：插桩测试（需要真实 NAS + `local.properties`）、真机 4K 帧率、中文 TTS、
  长虹设置键 keyCode、主屏抢占、https 直播源真机网络。相关结论见 `docs/DESIGN.md` §10 与风险清单。

## 模拟器

```bash
cd /mnt/d/AndroidSDK/emulator
./emulator.exe -avd firefly_tv -no-window -no-audio -no-snapshot-save -gpu swiftshader_indirect
/mnt/d/AndroidSDK/platform-tools/adb.exe devices
```

AVD：`firefly_tv`（API 22 / x86 / 1920×1080 / density 320）。安装：
`adb install -r build/apk/app-release.apk`。真实 NAS 不可达时，fake prefs 用
192.0.2.1 可稳定触发故障页；开机页和换库过渡页不依赖 NAS。

## 发布流程

1. `git push origin main`；`git tag -a v1.1.4 -m ... && git push origin v1.1.4`。
2. Gitea API：`POST /api/v1/repos/everaine/firefly-tv/releases`（token 只从
   `~/.git-credentials` 读，不写进仓库/不打印），body 含安装、覆盖、回滚、未验证项。
3. 上传资产：文件名固定为 `FireflyTV-v<版本>.apk`；每个 Release **只放本版本 APK**，
   不再上传上一版回滚包。回滚说明链接到上一版 Release（历史版本各自独立发布）。
   记录 SHA-256。
4. Release 页面：`http://8.146.238.150:10200/everaine/firefly-tv/releases/tag/v1.1.4`。
   GitHub 同步建同一个 tag 的 Release，资产命名与 Gitea 一致。

## 回滚

- 回滚资产：`firefly-apk/firefly-tv-1.1.3.apk`（1.1.3 / versionCode 7，SHA-256 `81217249916e92f335072cc039eb17d29d70aa4972d11a1a6a81453402c54668`）；Gitea/GitHub 的 `v1.1.3` Release 提供同名版本化资产 `FireflyTV-v1.1.3.apk`。
- 从 tag `v1.1.3` 重建：同一份 AAR、同一把 debug keystore，`versionCode 7`。
- 1.1.4 覆盖 1.1.3 是升级；回滚到 1.1.3 是降级，电视 U 盘安装需要先卸载
  （会清配置和观看记录），或用 adb `install -d`。所以回滚前先保留 1.1.3 的 APK，再决定。
- 不要换签名：换签名会 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，卸载会丢配置和记录。

## 已知坑（按重要性）

- 旧 UI-only 包没有 native 库，不能当内核来源。
- `win-build.sh` 只同步 `app/src`、`app/build.gradle.kts`、`proguard-rules.pro`、AAR；
  改 settings/root gradle 时要手动同步过去。
- FFmpeg 全量 clone 慢，见「源码下载慢」。
- `pack-ijkplayer-aar.sh` 固定从 `app/libs/` 根找官方 AAR；打完后移回 `stock-aar/`。
- R8 会报 `MediaCodecChoice.kt` 的 unused param warning，无影响。
- 过渡页在模拟器截图时会被 SurfaceView 盖住；只是预览环境问题，真实电视上视频层与过渡层正常叠加。
- **开机页最短 5 秒必须从首次 `dispatchDraw` 算**，不能从 `show()` 算：onCreate 到窗口出画
  可能差几秒，按调用时刻计会让用户看到的动画短一截（1.1.2 及以前的实测反馈「2 秒就没了」）。
- **开机自启时网络往往比应用晚就绪**：`startPlayback` 先查 `activeNetworkInfo`，没网就
  500ms 轮询等待、不去连 NAS；否则第一次连接必然失败，会被当成故障。
- **开机页显示期间，会自动重试的故障不要 `notifyFault()`**：先写状态行，按批计数
  （`BootGate.countTransient`，5 秒内同批只算 1 次），累计 3 批才让位；让位前还压
  `BOOT_FAULT_GRACE_MS=5s` 等首帧。否则长睡 NAS 的三条 SMB 同时超时会被算成 3 次，
  17.6 秒就把开机页顶掉、故障页闪一下。
- **重试期间不要用 `showFault(null)` 清屏**：它会把原因和提示条一起收掉，重试的十几秒
  屏幕纯黑（模拟器实测过）。让原因留在屏幕上，成功时 `onPrepared`/`onFirstFrame` 自己收。
- 模拟器模拟断网：`adb shell "ifconfig eth0 down"` 后要等约 4 秒 ConnectivityService 才认为
  没有默认网络；直接看 `dumpsys connectivity` 的 `Active default network`。

## 构建缓存清理（2026-11-24）

- 删除：WSL `build/apk`、`build/tmp`；`build/ijkbuild/.../contrib/{build,ffmpeg-*,openssl-*}` 的
  中间产物；Windows `E:\firefly-build\app\build` 与 `E:\firefly-build\.gradle`；
  `%USERPROFILE%\.gradle\caches\8.11.1`、`caches\build-cache-1`、`daemon`、`kotlin-profile`；
  AVD `firefly_tv.avd\snapshots`；Windows `%TEMP%` 中 3 天前的文件。
- 保留：`app/libs/ijkplayer-full-0.8.8.aar`、`app/libs/stock-aar/`、`build-out/`、
  `firefly-apk/`、Gradle wrapper（不能重下）、`modules-2` 依赖缓存、NDK r10e、
  `build/ijkbuild/.../extra` 内核源码、AVD 用户数据。
- 共释放约 10 GB：WSL 3.9 GB、Windows 构建树 0.3 GB、Gradle 缓存 0.8 GB、
  Windows 临时目录 3.0 GB、AVD 快照 2.1 GB。
- 2026-12-02 再次清理：同样删除 WSL `build/apk`、`build/tmp`、Windows 项目
  `app/build`/`.gradle`、Gradle `8.11.1`/`build-cache-1`/`daemon`、AVD 快照、
  Windows `%TEMP%` 中 3 天前的文件。共释放约 **35.7 GB**：Windows Temp 32.9 GB
  （大量 11 月下旬的 `sysseed-edge-*` 测试目录）、AVD 快照 2.0 GB、Gradle 0.7 GB、
  Windows 项目 0.17 GB、WSL 0.02 GB。NDK、内核源码、AAR、`build-out`、`firefly-apk` 均未动。
- 下次重编内核：`bash scripts/build-ijkplayer.sh` 会从 `extra/` 重铺源码并重编；
  AAR 仍在，普通 `win-build.sh` 不受影响，只是第一次构建要重新生成 Gradle 缓存，会慢一些。
- 仍占空间、但**不是缓存**（删前要确认）：`build/ijkbuild/android-ndk-r10e` 3.4 GB、
  AVD `firefly_tv` 用户数据约 14 GB、`genie_test` AVD 6.9 GB、Gradle 8.11.1 发行版 0.9 GB。

## 待确认

- 真机 4K 帧率、中文 TTS、设置键 keyCode、长虹主屏抢占。
- https 直播源在真实网络下的起播。
- 老人实际观感：开机页 1.1.2 左侧遥控器 + 右侧三行提示、开机页 5 秒、过渡页 0.4 秒、400ms 防抖是否需要调参。
- 真机开机自启时网络就绪要多久、开机页实际露脸时长（诊断页有「开机页」和「故障」两行，
  用户复现时直接读这两行）。
- 长时间休眠 NAS 首次打开的真实时序：1.1.4 只在模拟器验证了「3 批失败 + 5 秒缓冲」，
  同批失败（三条 SMB 同时超时）由单测钉住，真机还需要复现一次。
