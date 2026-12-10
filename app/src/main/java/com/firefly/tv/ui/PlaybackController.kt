package com.firefly.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.WindowManager
import com.firefly.tv.BuildConfig
import com.firefly.tv.config.ConfigServer
import com.firefly.tv.core.Config
import com.firefly.tv.core.Lunar
import com.firefly.tv.media.Library
import com.firefly.tv.media.MediaRepository
import com.firefly.tv.media.Scanner
import com.firefly.tv.media.WatchHistory
import com.firefly.tv.net.WeatherClient
import com.firefly.tv.player.PlaybackEngine
import com.firefly.tv.player.PlaybackMode
import com.firefly.tv.player.PlaybackVerdict
import com.firefly.tv.smb.SmbClient
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 播放编排层：导航、观看记录、天气、配置服务、诊断页和播放器回调都在这里。
 *
 * 所有延迟任务都是命名字段，经 [scheduleSession] / [scheduleLifecycle] 统一管理；
 * 会随「换一集/换库/进配置」失效的任务带 [sessionGen] 代次，旧任务醒来只能自己退出。
 */
class PlaybackController(
    private val context: Context,
    private val engine: PlaybackEngine,
    private val repo: MediaRepository,
    private val screen: ScreenHost,
) : PlaybackEngine.Listener {

    private val main = Handler(Looper.getMainLooper())

    /**
     * Activity 已销毁。
     *
     * 播放器的回调都经主线程 Handler 投递，而 `destroy()` 里也会清一次队列；
     * 两者之间仍有窗口（尤其 400ms 的配置保存回调和引擎线程的回调），
     * 迟到的回调会把已销毁的界面/引擎重新拉起来。所有回调入口先看它。
     */
    private var destroyed = false

    // ---- 单一会话代次 + 命名定时任务 ----
    private var sessionGen: Long = 0L
    private val timerGen = HashMap<Runnable, Long>()

    private fun scheduleSession(task: Runnable, delayMs: Long) {
        timerGen[task] = sessionGen
        main.removeCallbacks(task)
        main.postDelayed(task, delayMs)
    }

    /** HUD/写盘这类生命周期任务不随某一次播放失效。 */
    private fun scheduleLifecycle(task: Runnable, delayMs: Long) {
        timerGen.remove(task)
        main.removeCallbacks(task)
        main.postDelayed(task, delayMs)
    }

    private fun cancel(task: Runnable) {
        timerGen.remove(task)
        main.removeCallbacks(task)
    }

    private fun isLive(task: Runnable): Boolean {
        val gen = timerGen[task] ?: return true
        return gen == sessionGen
    }

    /** 新一次播放/换库/进配置：立刻撤掉旧会话的延时任务，并把代次 +1。 */
    private fun beginSession() {
        sessionGen++
        if (timerGen.isNotEmpty()) {
            for (task in timerGen.keys.toList()) main.removeCallbacks(task)
            timerGen.clear()
        }
        // 开机页 5 秒缓冲期里被上一批 retryTick 触发的 startPlayback 会走到这里：
        // 只撤回调不清原因的话，pendingBootFault 会永远残留，
        // 之后的故障就再也不调度 bootFaultCommit 了（用户看到故障页永远不出现）。
        pendingBootFault = null
    }

    private fun now() = SystemClock.elapsedRealtime()
    private fun wallNow() = System.currentTimeMillis()

    // ---- 当前播放位置 ----
    private var libraries: List<Library> = emptyList()
    private var libIndex = 0
    private var shows: List<String> = emptyList()
    private var episodes: List<String> = emptyList()
    private var channels: List<Library.Channel> = emptyList()
    private var showName: String = ""
    private var episodeIndex = 0
    private var channelIndex = 0
    private var cachedShowsLib: String = ""
    private var cachedShow: String = ""
    private var channelLib: String = ""
    private var emptyShowStreak = 0

    /** 切库异步结果代次：旧结果回来时对不上就丢弃。 */
    private var librarySeq = 0

    /** 列库请求代次：进配置页/重新启动后旧扫描结果必须作废。 */
    private var libraryLoadGen = 0L

    private val hud = SwitchHud()
    private val showEndGate = ShowEndGate()
    private val navGuard = KeyGuard()

    private var currentTitle = ""
    private var audioWarning: String? = null

    private var prepared = false
    private var pausedForBoot = false
    private var mutedForBoot = false
    private var audioStarted = false
    private var gotFirstFrame = false
    private var startedAt = 0L

    // 起播宽限
    private var graceKey = ""
    private var graceAttempts = 0
    private var graceAt = 0L
    private var startRetryFor: String? = null

    // Surface 队列
    private class PendingEpisode(val path: String, val startMs: Long, val show: String, val spot: Spot)
    private class PendingChannel(val name: String, val url: String)
    private var pendingEpisode: PendingEpisode? = null
    private var pendingChannel: PendingChannel? = null
    private var surfaceWaits = 0
    private var surfaceWaitStartedAt = 0L
    private var pendingAudioCheck: String? = null

    // 启动兜底
    private var startupRecover = 0
    private var startupRecoverAt = 0L
    private var handedOff = false

    // 观看记录：只在主线程读写；onCreate 同步读，先于任何写。
    private var history: WatchHistory.Book = WatchHistory.Book.EMPTY
    private var spot: Spot? = null
    private var lastSavedPos = 0L
    private var lastSavedAt = 0L

    private class Spot(val lib: String, val show: String, val episode: Int)

    // 配置服务
    private var configServer: ConfigServer? = null

    // 天气
    private var lastWeather: WeatherClient.Now? = null
    private var lastWeatherOkAt = 0L
    private var lastWeatherTryAt = 0L
    private var weatherGen = 0

    // 诊断
    private var lastDiagTraffic = -1L
    private var lastDiagAt = 0L
    private var lastFaultSeen: String? = null
    private var lastFaultSeenAt = 0L

    // 故障 / 开机页
    private var lastFault: String? = null
    private var lastFaultAt = 0L
    private var waitingForNetwork = false
    private var bootTransientFaults = 0
    private var lastTransientFaultAt = 0L
    private var pendingBootFault: String? = null
    private var pendingBootFaultRetry = false
    private var pendingBootFaultKeepHud = false
    private var pendingBootFaultHeal = false

    private var lastRecoverAt = 0L
    private var lastDiagKeyAt = 0L

    // ================= 生命周期 =================

    fun start() {
        history = loadHistory()
        repo.preloadCache()
        restoreWeatherCache()
        if (!Config.configured(context)) {
            openConfigServer()
        } else {
            enterBoot()
            startPlayback()
            scheduleLifecycle(positionTick, POSITION_INTERVAL_MS)
            scheduleLifecycle(hudTick, HUD_TICK_MS)
        }
    }

    fun surfaceCreated(holder: SurfaceHolder) {
        if (destroyed) return
        engine.attach(holder.surface)
        launchPendingEpisode()
    }

    @Suppress("UNUSED_PARAMETER")
    fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        Log.i(TAG, "Surface 变化：${width}×${height} format=$format")
    }

    @Suppress("UNUSED_PARAMETER")
    fun surfaceDestroyed(holder: SurfaceHolder) {
        engine.detachSurface()
    }

    fun onResume() {
        if (screen.isShowEndShowing()) {
            cancel(endTick)
            scheduleSession(endTick, 0L)
        }
    }

    fun onPause() {
        cancel(endTick)
        saveRecord(force = true)
    }

    fun destroy() {
        destroyed = true
        saveRecord(force = true)
        main.removeCallbacksAndMessages(null)
        timerGen.clear()
        closeConfigServer()
        screen.destroy()
        engine.shutdown()
        repo.shutdown()
    }

    // ================= 按键 =================

    fun handleKey(event: KeyEvent): Boolean {
        // 音量键永远交给系统：开机页/配置页/诊断页也不例外。
        if (isVolumeKey(event.keyCode)) return false

        // 配置页是手机扫码用的，方向键/OK 不能穿透去切库或开天气浮层。
        if (screen.isConfigShowing()) {
            // 维护性重入（不是首次开机配置）允许再双击设置/信息键取消，回到播放。
            if (Config.configured(context) && isSettingsInfoKey(event.keyCode)) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    val at = now()
                    if (lastDiagKeyAt != 0L && at - lastDiagKeyAt <= DIAG_DOUBLE_CLICK_MS) {
                        lastDiagKeyAt = 0L
                        closeConfigServer()
                        cancel(configNetPoll)
                        screen.hideConfig()
                        startPlayback()
                    } else {
                        lastDiagKeyAt = at
                        Log.i(TAG, "配置页：再按一次设置/信息键可取消返回")
                    }
                }
            }
            return true
        }

        if (isSettingsInfoKey(event.keyCode)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val at = now()
                if (lastDiagKeyAt != 0L && at - lastDiagKeyAt <= DIAG_DOUBLE_CLICK_MS) {
                    lastDiagKeyAt = 0L
                    onSettingsDoubleClick()
                } else {
                    lastDiagKeyAt = at
                    Log.i(TAG, "收到设置/信息键（keyCode=${event.keyCode}），再按一次开诊断页")
                }
            }
            return true
        }

        if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) {
            if (event.action == KeyEvent.ACTION_UP) onOkPressed()
            return true
        }

        if (screen.isBootShowing()) return true
        if (event.repeatCount > 0) return true

        return when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> consume(event) { switchLibrary(-1) }
            KeyEvent.KEYCODE_DPAD_RIGHT -> consume(event) { switchLibrary(+1) }
            KeyEvent.KEYCODE_DPAD_UP -> consume(event) { switchShowOrChannel(-1) }
            KeyEvent.KEYCODE_DPAD_DOWN -> consume(event) { switchShowOrChannel(+1) }
            else -> true
        }
    }

    private inline fun consume(event: KeyEvent, action: () -> Unit): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (!navGuard.allow(now())) return true
            action()
        }
        return true
    }

    private fun onSettingsDoubleClick() {
        if (screen.isDiagShowing()) {
            hideDiag()
            openConfigServer()
        } else {
            showDiag()
        }
    }

    private fun onOkPressed() {
        if (screen.isDiagShowing()) {
            hideDiag()
            return
        }
        if (screen.isBootShowing()) return
        if (screen.isShowEndShowing()) {
            replayShowFromStart()
            return
        }
        toggleOverlay()
    }

    // ================= 配置服务 =================

    private fun openConfigServer() {
        beginSession()
        libraryLoadGen++
        librarySeq++
        cancel(retryTick)
        cancel(emptyRetry)
        cancel(emptyShowAdvance)
        cancel(fatalSkip)
        cancel(startRetry)
        cancel(startupWatchdog)
        cancel(stallWatchdog)
        cancel(pendingTimeout)
        cancel(surfacePoll)
        cancel(bootFaultCommit)
        cancel(focusWait)
        stopShowEnd("进入配置页")
        if (screen.isBootShowing()) screen.stopBoot()
        cancelBootFault()
        screen.stopFlash()
        saveRecord(force = true)
        dirtyStopPlayback()
        engine.setMuted(false)
        mutedForBoot = false
        pausedForBoot = false
        lastFault = null
        lastFaultAt = 0L
        screen.hideFault()
        hideOverlay()
        hideDiag()
        hud.dismiss()
        screen.renderHud(null)
        screen.showConfig(null)
        if (!startConfigServerAttempt()) {
            scheduleSession(configNetPoll, CONFIG_NET_POLL_MS)
        }
    }

    /** @return true = HTTP 服务起来了，二维码地址已经显示。 */
    private fun startConfigServerAttempt(): Boolean {
        stopConfigServer()
        val ip = ConfigServer.localIpv4()
        if (ip == null) {
            screen.showConfig(null)
            return false
        }
        val server = ConfigServer(context) { main.post { onConfigured() } }
        configServer = server
        if (!server.start()) {
            configServer = null
            screen.showConfig(null)
            return false
        }
        screen.showConfig("http://$ip:${server.port}/?t=${server.token}")
        return true
    }

    private fun onConfigured() {
        // 配置页已经关掉（用户双击设置键取消、或页面已销毁）时，400ms 后才到的
        // 保存回调不能再把播放链路重新拉起来。
        if (destroyed || !screen.isConfigShowing()) return
        closeConfigServer()
        repo.clearInMemoryCache()
        // 配置页保存时已经删过一次；这里再删一次，挡住「保存前发出的扫描在保存后落盘」
        // 把旧 NAS 的目录写到新配置名下。下一次 startPlayback 会重新扫。
        Config.invalidateCache(context)
        weatherGen++
        lastWeather = null
        lastWeatherOkAt = 0L
        lastWeatherTryAt = 0L
        // 换了城市/私钥就必须重新查，不能先把旧城市的落盘缓存顶上来。
        Config.saveWeatherCache(context, 0L, "")
        ensureSurfaceAttached()
        beginSession()
        enterBoot(fromConfig = true)
        startPlayback()
        scheduleLifecycle(positionTick, POSITION_INTERVAL_MS)
        scheduleLifecycle(hudTick, HUD_TICK_MS)
    }

    private fun stopConfigServer() {
        configServer?.stop()
        configServer = null
    }

    private fun closeConfigServer() {
        stopConfigServer()
        cancel(configNetPoll)
    }

    private val configNetPoll = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            if (!screen.isConfigShowing()) return
            if (startConfigServerAttempt()) return
            scheduleSession(this, CONFIG_NET_POLL_MS)
        }
    }

    // ================= 开机页 =================

    private fun enterBoot(fromConfig: Boolean = false) {
        if (screen.isBootShowing()) return
        stopShowEnd("显示开机页")
        pausedForBoot = false
        mutedForBoot = false
        bootTransientFaults = 0
        lastTransientFaultAt = 0L
        cancelBootFault()
        trace("enterBoot：显示开机页 fromConfig=$fromConfig")
        screen.enterBoot(fromConfig) { reason -> onBootExit(reason) }
    }

    private fun onBootExit(reason: BootGate.Exit) {
        trace("开机页退场：$reason paused=$pausedForBoot muted=$mutedForBoot")
        cancelBootFault()
        bootTransientFaults = 0

        // 无论是什么原因退场，都不能把后续播放永久留在静音状态。
        if (mutedForBoot) {
            mutedForBoot = false
            engine.setMuted(false)
        }

        if (reason == BootGate.Exit.TIMEOUT) {
            val why = when {
                waitingForNetwork -> "网络还没连上，正在等待"
                lastFault != null -> lastFault
                else -> "这台电视还没打开片源，正在重试"
            }
            showFault(why, retry = true)
            pausedForBoot = false
            return
        }
        if (reason == BootGate.Exit.READY) {
            if (pausedForBoot) {
                pausedForBoot = false
                engine.resume()
            }
            if (currentTitle.isNotBlank()) announce(currentTitle)
        } else {
            pausedForBoot = false
        }
    }

    // ================= 播放入口 =================

    private fun startPlayback() {
        cancel(retryTick)
        cancel(emptyRetry)
        cancel(emptyShowAdvance)
        cancel(fatalSkip)
        beginSession()
        stopShowEnd("重新起播")
        handedOff = false

        val cfg = Config.smb(context)
        if (!cfg.ready) {
            openConfigServer()
            return
        }
        if (!networkOnline()) {
            awaitNetwork()
            return
        }
        waitingForNetwork = false

        val showingReason = lastFault != null && now() - lastFaultAt < REASON_KEEP_MS
        if (!showingReason) {
            showFault(null)
            hud.onRestoring(now())
            postHudTick()
        }
        trace("startPlayback：挂启动兜底看门狗（保留原因=$showingReason）")
        armStartupWatchdog()
        val loadGen = ++libraryLoadGen

        repo.loadLibraries(
            cfg = cfg,
            onCached = { cached ->
                if (loadGen == libraryLoadGen && !screen.isConfigShowing()) {
                    libraries = cached
                    restoreSpot(cached)
                }
            },
            onFresh = { libs, alreadyUsedCache ->
                if (loadGen == libraryLoadGen && !screen.isConfigShowing()) {
                    if (libs.isEmpty()) {
                        showFault("NAS 上还没有可以播放的内容，正在重试", retry = true)
                    } else {
                        val wasOn = libraries.getOrNull(libIndex)?.name
                        libraries = libs
                        libIndex = Navigator.libraryIndexAfterRefresh(libs, wasOn)
                        if (!alreadyUsedCache) restoreSpot(libs)
                    }
                }
            },
            onError = { t, alreadyUsedCache ->
                if (loadGen == libraryLoadGen && !screen.isConfigShowing()) {
                    val msg = SmbClient.describe(t)
                    trace("列库失败：${t.javaClass.simpleName} / $msg")
                    if (!alreadyUsedCache) showFault(msg, retry = true) else Log.w(TAG, "后台刷新失败（继续用缓存）：$msg")
                }
            },
        )
    }

    @Suppress("DEPRECATION")
    private fun networkOnline(): Boolean = runCatching {
        val info = (context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? android.net.ConnectivityManager)?.activeNetworkInfo
        info?.isConnected == true
    }.getOrDefault(true)

    private fun awaitNetwork() {
        if (!waitingForNetwork) {
            waitingForNetwork = true
            trace("startPlayback：网络还没就绪，等网络")
        }
        if (screen.isBootShowing()) {
            screen.setBootStatus("正在等待网络连接…")
        } else {
            showFault("网络还没连上，正在等待", retry = true)
        }
        scheduleSession(networkWaitTick, NETWORK_POLL_MS)
    }

    private val networkWaitTick = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            if (!waitingForNetwork) return
            if (!networkOnline()) {
                scheduleSession(this, NETWORK_POLL_MS)
                return
            }
            waitingForNetwork = false
            trace("网络已就绪，继续起播")
            if (screen.isBootShowing()) screen.setBootStatus("网络已连接，正在打开 NAS…")
            startPlayback()
        }
    }

    private fun restoreSpot(libs: List<Library>) {
        if (libs.isEmpty()) {
            Log.w(TAG, "restoreSpot：库列表是空的")
            return
        }
        val wanted = history.lastLib.ifBlank { libs.firstOrNull()?.name.orEmpty() }
        var li = libs.indexOfFirst { it.name == wanted }
        if (li < 0) li = 0
        val lib = libs[li]
        val rec = (lib as? Library.Video)?.let { history.mostRecentIn(it.name) }
        if (rec == null) {
            trace("restoreSpot：${lib.name} 没有记录，从第一项开始")
            selectLibrary(li, resumeShow = "", resumeIndex = 0, resumePos = 0L)
            return
        }
        trace("restoreSpot：${lib.name} 接着看《${rec.show}》第 ${rec.episode + 1} 集 @${rec.resumeMs}ms")
        selectLibrary(li, resumeShow = rec.show, resumeIndex = rec.episode, resumePos = rec.resumeMs)
    }

    // ================= 观看记录 =================

    private fun loadHistory(): WatchHistory.Book {
        val saved = WatchHistory.parse(Config.watchHistoryText(context))
        val legacy = Config.takeLegacySpot(context)
        if (!saved.isEmpty || legacy == null) return saved
        if (legacy.lib.isBlank() || legacy.show.isBlank()) return saved
        Log.i(TAG, "迁移旧版续播记忆：《${legacy.show}》第 ${legacy.index + 1} 集")
        val book = WatchHistory.fromLegacy(legacy.lib, legacy.show, legacy.index, legacy.posMs, wallNow())
        Config.saveWatchHistoryText(context, WatchHistory.serialize(book))
        return book
    }

    private fun saveRecord(force: Boolean) {
        val s = spot ?: return
        val pos = engine.positionMs()
        val nowWall = wallNow()
        if (!WatchHistory.shouldStore(pos, force, nowWall, lastSavedAt, lastSavedPos)) return
        lastSavedPos = pos
        lastSavedAt = nowWall
        history = WatchHistory.with(history, WatchHistory.Record(s.lib, s.show, s.episode, pos, nowWall))
        Config.saveWatchHistoryText(context, WatchHistory.serialize(history))
    }

    private fun rememberLibrary(name: String) {
        history = WatchHistory.withLastLib(history, name)
        Config.saveWatchHistoryText(context, WatchHistory.serialize(history))
    }

    private fun resumeOf(lib: String, show: String): Navigator.Resume {
        val rec = history.find(lib, show) ?: return Navigator.Resume.FIRST
        return Navigator.Resume(rec.episode, rec.resumeMs)
    }

    private fun lastKnownPos(): Long {
        val s = spot ?: Spot(libraries.getOrNull(libIndex)?.name.orEmpty(), showName, episodeIndex)
        if (s.lib.isBlank() || s.show.isBlank()) return 0L
        val rec = history.find(s.lib, s.show) ?: return 0L
        return if (rec.episode == s.episode) rec.resumeMs else 0L
    }

    private class Anchor(val index: Int, val episode: Int, val startMs: Long)

    private fun anchorFor(
        lib: Library.Video,
        list: List<String>,
        resumeShow: String,
        resumeEpisode: Int,
        resumePos: Long,
    ): Anchor {
        val found = list.indexOf(resumeShow)
        if (found >= 0) return Anchor(found, resumeEpisode, resumePos)
        if (resumeShow.isNotBlank()) trace("《$resumeShow》不在《${lib.name}》里 -> 退到第 1 部")
        val at = resumeOf(lib.name, list.firstOrNull().orEmpty())
        return Anchor(0, at.episode, at.positionMs)
    }

    // ================= HUD =================

    private val hudTick = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            if (renderHud()) scheduleLifecycle(this, HUD_TICK_MS)
        }
    }

    private fun renderHud(): Boolean {
        if (screen.isLibraryFlashShowing()) {
            screen.renderHud(null)
            return true
        }
        val state = hud.peek(now())
        if (state == null) {
            screen.renderHud(null)
            return false
        }
        screen.renderHud(state)
        return true
    }

    private fun postHudTick() {
        cancel(hudTick)
        if (renderHud()) scheduleLifecycle(hudTick, HUD_TICK_MS)
    }

    private fun showStarting(title: String) {
        hud.onStarting(title, now())
        postHudTick()
    }

    private fun onContentPicked(title: String) {
        if (!Config.configured(context)) return
        hud.onPlaying(title, now())
        postHudTick()
    }

    private fun announce(title: String) {
        hud.onContentSwitch(title, now())
        postHudTick()
    }

    private fun announceLibrary(name: String) {
        audioWarning = null
        currentTitle = SwitchHud.libraryTitle(name)
        hud.onLibrarySwitch(name, now())
        postHudTick()
    }

    // ================= 库 / 剧 / 集 =================

    private fun selectLibrary(
        index: Int,
        resumeShow: String,
        resumeIndex: Int,
        resumePos: Long,
        dir: Int = 1,
        skipDepth: Int = 0,
        userInitiated: Boolean = false,
    ) {
        if (libraries.isEmpty()) return
        stopShowEnd("换库")
        if (Navigator.skipExhausted(skipDepth, libraries.size)) {
            trace("selectLibrary 跳过 ${skipDepth} 个库仍无内容")
            showFault("${libraries.size} 个媒体库里都没有能播放的视频", retry = false, healEmpty = true)
            return
        }
        libIndex = ((index % libraries.size) + libraries.size) % libraries.size
        trace("selectLibrary idx=$index -> ${libraries[libIndex].name} resume=[$resumeShow]")

        channels = emptyList()
        channelIndex = 0
        shows = emptyList()
        episodes = emptyList()
        showName = ""
        episodeIndex = 0
        spot = null
        handedOff = false
        cachedShow = ""
        cachedShowsLib = ""

        val seq = ++librarySeq
        val lib = libraries[libIndex]
        rememberLibrary(lib.name)
        announceLibrary(lib.name)

        if (userInitiated && !screen.isBootShowing()) {
            if (screen.isLibraryFlashShowing()) screen.retargetLibraryFlash(dir, lib.name)
            else screen.showLibraryFlash(dir, lib.name)
        } else if (screen.isLibraryFlashShowing()) {
            screen.updateLibraryFlashText(lib.name)
        }

        when (lib) {
            is Library.Video -> {
                val cachedShows = repo.currentCache()?.showsOf(lib.name).orEmpty()
                if (cachedShows.isNotEmpty()) {
                    cachedShowsLib = lib.name
                    shows = cachedShows
                    val at = anchorFor(lib, cachedShows, resumeShow, resumeIndex, resumePos)
                    playShow(lib, at.index, at.episode, at.startMs, seq)
                }
                refreshShows(lib, seq, resumeShow, resumeIndex, resumePos, dir, skipDepth)
            }

            is Library.Live -> loadChannels(lib, Config.channel(context), seq)
        }
    }

    private fun refreshShows(
        lib: Library.Video,
        seq: Int,
        resumeShow: String,
        resumeIndex: Int,
        resumePos: Long,
        dir: Int,
        skipDepth: Int,
    ) {
        repo.loadShows(
            cfg = Config.smb(context),
            lib = lib,
            fallbackLibraries = libraries,
            onFresh = { list ->
                if (seq == librarySeq) {
                    if (list.isEmpty()) {
                        trace("refreshShows 《${lib.name}》没有剧，跳过")
                        selectLibrary(libIndex + dir, "", 0, 0L, dir, skipDepth + 1)
                    } else {
                        val firstRun = shows.isEmpty()
                        cachedShowsLib = lib.name
                        shows = list
                        if (firstRun) {
                            val at = anchorFor(lib, list, resumeShow, resumeIndex, resumePos)
                            playShow(lib, at.index, at.episode, at.startMs, seq)
                        }
                    }
                }
            },
            onError = { t ->
                if (seq == librarySeq && shows.isEmpty()) {
                    showFault(SmbClient.describe(t), retry = true)
                }
            },
        )
    }

    private fun switchLibrary(delta: Int) {
        if (libraries.isEmpty()) return
        beginSession()
        trace("switchLibrary delta=$delta from=${libraries.getOrNull(libIndex)?.name}")
        saveRecord(force = true)
        val target = Navigator.horizontal(libIndex, libraries.size, delta)
        val lib = libraries[target]
        val rec = (lib as? Library.Video)?.let { history.mostRecentIn(it.name) }
        selectLibrary(
            target,
            resumeShow = rec?.show.orEmpty(),
            resumeIndex = rec?.episode ?: 0,
            resumePos = rec?.resumeMs ?: 0L,
            dir = if (delta == 0) 1 else delta,
            userInitiated = true,
        )
    }

    private fun switchShowOrChannel(delta: Int, userInitiated: Boolean = true) {
        if (libraries.isEmpty()) return
        stopShowEnd("换剧/换台")
        trace("switchShowOrChannel delta=$delta lib=${libraries.getOrNull(libIndex)?.name}")
        saveRecord(force = true)
        val libNow = libraries.getOrNull(libIndex)
        val action = Navigator.vertical(
            lib = libNow,
            shows = shows,
            channels = channels,
            current = currentContent(),
            delta = delta,
            resume = { show -> resumeOf((libNow as? Library.Video)?.name.orEmpty(), show) },
        )
        when (action) {
            is Navigator.Action.PlayShow -> {
                val lib = libraries.getOrNull(libIndex) as? Library.Video ?: return
                if (userInitiated) screen.showPageFlash(delta)
                shows.getOrNull(action.showIndex)?.let {
                    announce(formatDisplayTitle(it, action.episodeIndex, 0))
                }
                playShow(lib, action.showIndex, action.episodeIndex, action.startMs, librarySeq)
            }

            is Navigator.Action.TuneChannel -> {
                channelIndex = action.channelIndex
                Config.saveChannel(context, channelIndex)
                if (userInitiated) screen.showPageFlash(delta)
                playChannel()
            }

            Navigator.Action.Wait -> Unit
        }
    }

    private fun currentContent(): Navigator.Current = when (libraries.getOrNull(libIndex)) {
        is Library.Video -> if (showName.isEmpty()) Navigator.Current.None else Navigator.Current.Show(showName)
        is Library.Live -> channels.getOrNull(channelIndex)
            ?.let { Navigator.Current.Channel(it.name) } ?: Navigator.Current.None
        null -> Navigator.Current.None
    }

    private fun showsFromCache(lib: Library.Video): List<String>? {
        if (cachedShowsLib == lib.name && shows.isNotEmpty()) return shows
        val cached = repo.currentCache()?.showsOf(lib.name).orEmpty()
        if (cached.isEmpty()) return null
        cachedShowsLib = lib.name
        shows = cached
        return cached
    }

    private fun playShow(lib: Library.Video, showIdx: Int, epIdx: Int, startMs: Long, seq: Int) {
        if (shows.isEmpty()) return
        val wanted = shows[showIdx.coerceIn(0, shows.size - 1)]
        showName = wanted
        // 换到另一部剧时先把上一部的集列表清掉：否则列集失败会静默保留旧集，
        // 屏幕继续放上一部剧，而 HUD 已经写着新剧名。
        if (cachedShow != wanted) {
            episodes = emptyList()
            episodeIndex = 0
            cachedShow = ""
        }
        val cfg = Config.smb(context)

        val cached = repo.currentCache()?.episodesOf(lib.name, wanted)
        if (!cached.isNullOrEmpty()) {
            episodes = cached
            cachedShow = wanted
            episodeIndex = epIdx.coerceIn(0, cached.size - 1)
            trace("playShow 《$wanted》用缓存集列表 ${cached.size} 集")
            playEpisode(startMs)
            if (repo.isCacheFresh(wallNow())) {
                trace("playShow 《$wanted》缓存还新（${repo.cacheAgeSec(wallNow())}s），不刷新")
                return
            }
        }

        repo.loadEpisodes(
            cfg = cfg,
            lib = lib,
            show = wanted,
            onFresh = { eps ->
                if (seq == librarySeq && showName == wanted) {
                    trace("playShow 《$wanted》列到 ${eps.names.size} 集 byContent=${eps.byContent}")
                    if (eps.names.isEmpty()) {
                        emptyShowStreak++
                        if (Navigator.skipExhausted(emptyShowStreak, shows.size)) {
                            emptyShowStreak = 0
                            showFault("《${lib.name}》里没有能播放的视频", retry = false, healEmpty = true)
                        } else {
                            showFault("《$wanted》里没有能播放的视频", retry = false, healEmpty = true)
                            scheduleSession(emptyShowAdvance, EMPTY_SHOW_ADVANCE_MS)
                        }
                    } else if (showName != wanted) {
                        trace("playShow 《$wanted》的集列表回来时已换剧，丢弃")
                    } else if (cachedShow == wanted) {
                        // 正在播这部剧：只更新内存里的集列表，绝不打断播放。
                        val oldEp = episodeIndex
                        episodes = eps.names
                        episodeIndex = episodeIndex.coerceIn(0, eps.names.size - 1)
                        currentTitle = formatDisplayTitle(showName, episodeIndex, eps.names.size)
                        trace("playShow 后台刷新《$wanted》：${eps.names.size} 集，集号 $oldEp → $episodeIndex（不打断）")
                    } else {
                        episodes = eps.names
                        cachedShow = wanted
                        episodeIndex = epIdx.coerceIn(0, eps.names.size - 1)
                        playEpisode(startMs)
                    }
                }
            },
            onError = { t ->
                if (seq == librarySeq && showName == wanted) {
                    trace("playShow 《$wanted》列集失败：${t.message}")
                    if (episodes.isEmpty()) showFault(SmbClient.describe(t), retry = true)
                }
            },
        )
    }

    private val emptyShowAdvance = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            switchShowOrChannel(1, userInitiated = false)
        }
    }

    private fun trace(msg: String) {
        if (DEBUG_TRACE) Log.w(TAG_TRACE, msg)
    }

    private fun contentKind(): AudioFocusPolicy.Content = when (libraries.getOrNull(libIndex)) {
        is Library.Video -> if (episodes.isEmpty()) AudioFocusPolicy.Content.None else AudioFocusPolicy.Content.OnDemand
        is Library.Live -> if (channels.isEmpty()) AudioFocusPolicy.Content.None else AudioFocusPolicy.Content.Live
        null -> AudioFocusPolicy.Content.None
    }

    // ================= 点播起播 =================

    private fun playEpisode(startMs: Long) {
        beginSession()
        cancel(retryTick)
        cancel(emptyRetry)
        cancel(emptyShowAdvance)
        cancel(fatalSkip)
        stopShowEnd("开始播放另一集")
        val lib = libraries.getOrNull(libIndex) as? Library.Video ?: return
        val ep = episodes.getOrNull(episodeIndex) ?: return
        emptyShowStreak = 0
        val path = Scanner.episodePath(lib, showName, ep)
        currentTitle = formatDisplayTitle(showName, episodeIndex, episodes.size)
        announce(currentTitle)
        val s = Spot(lib.name, showName, episodeIndex)
        spot = null
        lastSavedPos = startMs
        lastSavedAt = wallNow()
        history = WatchHistory.with(
            history,
            WatchHistory.Record(s.lib, s.show, s.episode, startMs.coerceAtLeast(0L), lastSavedAt),
        )
        Config.saveWatchHistoryText(context, WatchHistory.serialize(history))
        trace("playEpisode 《$showName》[$ep] startMs=$startMs surface=${screen.surfaceUsable()}")

        if (!screen.surfaceUsable()) {
            pendingEpisode = PendingEpisode(path, startMs, showName, s)
            pendingChannel = null
            surfaceWaits = 0
            surfaceWaitStartedAt = now()
            pendingAudioCheck = null
            // beginSession 会撤掉旧的启动兜底；排队等 Surface 时重新挂上，
            // 否则 Surface 永远不来就再没有东西会重启这条链路。
            armStartupWatchdog()
            scheduleSession(pendingTimeout, SURFACE_WAIT_MS)
            scheduleSession(surfacePoll, SURFACE_POLL_MS)
            return
        }
        playEpisodeNow(path, startMs, s)
        pendingAudioCheck = path
    }

    private fun playEpisodeNow(path: String, startMs: Long, s: Spot) {
        ensureSurfaceAttached()
        spot = s
        handedOff = true
        cancelBootFault()
        if (screen.isBootShowing()) screen.setBootStatus("正在读取片源…")
        if (screen.isLibraryFlashShowing()) screen.setLibraryFlashSubtitle("正在加载…")
        val cfg = Config.smb(context)
        prepared = false
        audioStarted = false
        armStallWatchdog()
        beginStartGrace("ep:$path")
        showStarting(formatDisplayTitle(s.show, s.episode, episodes.size))
        // 引擎自己拥有 firefly-engine 线程，playSmb 只投递，不阻塞这里。
        engine.playSmb(cfg, path, startMs)
    }

    private fun launchPendingEpisode() {
        val e = pendingEpisode
        val c = pendingChannel
        if (e == null && c == null) return
        if (!screen.surfaceUsable()) {
            trace("launchPendingEpisode 仍在等 Surface")
            return
        }
        pendingEpisode = null
        pendingChannel = null
        cancel(pendingTimeout)
        cancel(surfacePoll)
        if (e != null) {
            trace("launchPendingEpisode 起播《${e.show}》startMs=${e.startMs}")
            playEpisodeNow(e.path, e.startMs, e.spot)
            pendingAudioCheck = e.path
            return
        }
        trace("launchPendingEpisode 起播频道《${c!!.name}》")
        playChannelNow(c.name, c.url)
    }

    private val surfacePoll = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            if (pendingEpisode == null && pendingChannel == null) return
            if (screen.surfaceUsable()) launchPendingEpisode()
            else scheduleSession(this, SURFACE_POLL_MS)
        }
    }

    private val pendingTimeout = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            val e = pendingEpisode
            val c = pendingChannel
            if (e == null && c == null) return
            if (screen.surfaceUsable()) {
                launchPendingEpisode()
                return
            }
            val waited = (now() - surfaceWaitStartedAt).coerceAtLeast(0L)
            surfaceWaits++
            Log.w(TAG, "等 Surface 已 ${waited}ms（第 $surfaceWaits 次），继续等并重问")
            if (surfaceWaits == 1) showFault("电视画面正在准备，稍等一下", retry = false)
            val backoff = SURFACE_RETRY_BACKOFF_MS[
                (surfaceWaits - 1).coerceIn(0, SURFACE_RETRY_BACKOFF_MS.size - 1)
            ]
            scheduleSession(this, backoff)
        }
    }

    // ================= 起播宽限 / 看门狗 =================

    private fun beginStartGrace(key: String) {
        cancel(startRetry)
        startRetryFor = null
        if (key == graceKey) return
        graceKey = key
        graceAttempts = 0
        graceAt = now()
    }

    private fun scheduleStartRetry() {
        startRetryFor = graceKey
        scheduleSession(startRetry, StartupGrace.backoffMs(graceAttempts))
    }

    private val startRetry = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            val key = startRetryFor ?: return
            startRetryFor = null
            if (key != graceKey) {
                trace("起播重试：内容已经换成「$graceKey」，作废")
                return
            }
            trace("起播宽限：自动重试《$currentTitle》（第 $graceAttempts 次）")
            replayCurrent(lastKnownPos())
        }
    }

    /** 每次起播/硬解软解重播都重新起算；不再做 queueWait 的减法。 */
    private fun armStallWatchdog() {
        gotFirstFrame = false
        startedAt = now()
        scheduleSession(stallWatchdog, STALL_TIMEOUT_MS)
    }

    private val stallWatchdog = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            if (gotFirstFrame) return
            val waited = (now() - startedAt).coerceAtLeast(0L)
            if (engine.decodedAnyFrame()) {
                gotFirstFrame = true
                Log.w(TAG, "起播 ${waited}ms 没收到渲染事件，但帧率非 0：按已出画面处理")
                trace("stallWatchdog：无渲染事件但帧率非 0，走统一首帧收尾")
                onFirstFrameRendered()
                return
            }
            if (engine.isOpeningSource() && waited < STALL_OPEN_WAIT_MS) {
                trace("stallWatchdog：还在打开 NAS 文件（已等 ${waited}ms）")
                scheduleSession(this, STALL_OPEN_POLL_MS)
                return
            }
            if (engine.waitingForHardwareStart()) {
                trace("stallWatchdog：硬解还在等首帧，交给引擎硬解看门狗")
                scheduleSession(this, STALL_TIMEOUT_MS)
                return
            }
            if (engine.canFallbackToSoftware() && engine.retryInSoftware()) {
                trace("stallWatchdog 卡死 ${waited}ms，先退回软解重播")
                armStallWatchdog()
                return
            }
            Log.w(TAG, "起播 ${waited}ms 还没出首帧，判定卡死，走故障页重试")
            trace("stallWatchdog 卡死 ${waited}ms")
            onError(stallFaultMessage(libraries.getOrNull(libIndex) is Library.Live), fatal = false)
        }
    }

    private fun cancelBootFault() {
        pendingBootFault = null
        cancel(bootFaultCommit)
    }

    private val bootFaultCommit = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            val msg = pendingBootFault ?: return
            val retry = pendingBootFaultRetry
            val keepHud = pendingBootFaultKeepHud
            val heal = pendingBootFaultHeal
            cancelBootFault()
            if (!screen.isBootShowing()) return
            if (gotFirstFrame || engine.isPlaying()) {
                showFault(null)
                return
            }
            screen.notifyBootFault()
            presentFault(msg, retry, keepHud, heal)
        }
    }

    private val startupWatchdog = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            if (engine.isPlaying()) {
                trace("startupWatchdog：其实已经在播了，撤哨")
                startupRecover = 0
                return
            }
            if (screen.isFaultShowing() || screen.isConfigShowing()) return
            if (handedOff) {
                trace("startupWatchdog：内容已经交给播放器")
                return
            }
            val at = now()
            if (at - startupRecoverAt > STARTUP_RECOVER_COOLDOWN_MS) startupRecover = 0
            startupRecover++
            if (startupRecover > MAX_STARTUP_RECOVER) {
                Log.w(TAG, "启动兜底已自动重启 $MAX_STARTUP_RECOVER 次仍没有画面")
                startupRecoverAt = at
                startupRecover = 0
                showFault("这台电视还没打开片源，正在重试", retry = true)
                return
            }
            startupRecoverAt = at
            Log.w(TAG, "启动 ${STARTUP_TIMEOUT_MS}ms 还没画面，自动重启第 $startupRecover 次")
            trace("startupWatchdog 自动重启第 $startupRecover 次")
            pendingEpisode = null
            pendingChannel = null
            startPlayback()
        }
    }

    private fun armStartupWatchdog() {
        scheduleSession(startupWatchdog, STARTUP_TIMEOUT_MS)
    }

    private fun disarmStartupWatchdog() {
        cancel(startupWatchdog)
        startupRecover = 0
    }

    // ================= 直播 =================

    private fun loadChannels(lib: Library.Live, startIndex: Int, seq: Int) {
        if (channelLib == lib.name && channels.isNotEmpty()) {
            channelIndex = startIndex.coerceIn(0, channels.size - 1)
            playChannel()
            return
        }
        val cached = repo.currentCache()?.channels?.get(lib.name)
        if (!cached.isNullOrEmpty()) {
            channels = cached
            channelLib = lib.name
            channelIndex = startIndex.coerceIn(0, cached.size - 1)
            playChannel()
        }
        repo.loadChannels(
            cfg = Config.smb(context),
            lib = lib,
            onFresh = { list ->
                if (seq == librarySeq) {
                    if (list.isEmpty()) {
                        showFault("直播源暂时无法加载", retry = true)
                    } else {
                        val firstRun = channels.isEmpty()
                        channels = list
                        channelLib = lib.name
                        if (firstRun) {
                            channelIndex = startIndex.coerceIn(0, list.size - 1)
                            playChannel()
                        }
                    }
                }
            },
            onError = {
                if (seq == librarySeq && channels.isEmpty()) {
                    showFault("直播源暂时无法加载", retry = true)
                }
            },
        )
    }

    private fun playChannel() {
        beginSession()
        cancel(retryTick)
        cancel(emptyRetry)
        cancel(emptyShowAdvance)
        cancel(fatalSkip)
        stopShowEnd("换直播频道")
        val ch = channels.getOrNull(channelIndex) ?: return
        if (!screen.surfaceUsable()) {
            trace("playChannel 《${ch.name}》Surface 还没好，排队等")
            pendingChannel = PendingChannel(ch.name, ch.url)
            pendingEpisode = null
            surfaceWaits = 0
            surfaceWaitStartedAt = now()
            armStartupWatchdog()
            scheduleSession(pendingTimeout, SURFACE_WAIT_MS)
            scheduleSession(surfacePoll, SURFACE_POLL_MS)
            return
        }
        playChannelNow(ch.name, ch.url)
    }

    private fun playChannelNow(name: String, url: String) {
        ensureSurfaceAttached()
        // 直播在开机页后面必须先静音再起播：等 VIDEO_RENDERING_START 才静音会漏出 200ms 声音。
        if (screen.isBootShowing()) {
            mutedForBoot = true
            engine.setMuted(true)
        }
        handedOff = true
        cancelBootFault()
        if (screen.isBootShowing()) screen.setBootStatus("正在连接频道…")
        if (screen.isLibraryFlashShowing()) screen.setLibraryFlashSubtitle("正在连接频道…")
        spot = null
        currentTitle = name
        announce(name)
        showFault(null)
        prepared = false
        audioStarted = false
        pendingAudioCheck = null
        // 直播也要用**起播**看门狗（会清零 gotFirstFrame 并重新计时）；
        // armStartupWatchdog 在 handedOff=true 时直接短路，等于直播没有超时。
        armStallWatchdog()
        beginStartGrace("live:$url")
        showStarting(name)
        engine.setMode(PlaybackMode.Kind.LIVE)
        // 掉线地址用**本次起播的局部快照**：不能再回主线程集合里按 index 取，
        // 否则引擎日后读到的是「当时切到哪个台」而不是「这次播的是哪个台」。
        engine.setLiveReconnect(true) { url }
        engine.playUrl(url)
    }

    // ================= 播放器回调 =================

    override fun onPrepared(durationMs: Long) {
        if (destroyed) return
        prepared = true
        showFault(null)
        disarmStartupWatchdog()
    }

    override fun onAudioStarted() {
        if (destroyed) return
        audioStarted = true
        Log.i(TAG, "音频已出声（AUDIO_RENDERING_START）")
    }

    override fun onCompletion() {
        if (destroyed) return
        val kind = PlaybackMode.of(libraries.getOrNull(libIndex))
        val dur = engine.durationMs()
        trace("onCompletion lib=${libraries.getOrNull(libIndex)?.name} duration=${dur}ms")
        if (!PlaybackMode.canAutoAdvance(kind, dur)) {
            Log.w(TAG, "时长不可信（${dur}ms），不自动跳集：挂着原因重试")
            trace("onCompletion 时长不可信（${dur}ms）-> 故障页重试")
            showFault("这一集播放异常，正在重试", retry = true)
            return
        }
        onEpisodeFinished()
    }

    private fun onEpisodeFinished() {
        trace("onEpisodeFinished lib=${libraries.getOrNull(libIndex)?.name} show=[$showName] ep=$episodeIndex/${episodes.size}")
        if (!ShowEndGate.isLastEpisode(episodeIndex, episodes.size)) {
            playNextEpisode()
            return
        }
        showShowFinished()
    }

    private fun playNextEpisode(): Boolean {
        if (episodeIndex + 1 >= episodes.size) return false
        val libNow = libraries.getOrNull(libIndex)
        episodeIndex++
        playEpisode(autoAdvanceStartMs(libNow?.name.orEmpty(), showName, episodeIndex))
        return true
    }

    private fun autoAdvanceStartMs(lib: String, show: String, epIndex: Int): Long =
        WatchHistory.autoAdvanceResumeMs(history.find(lib, show), epIndex)

    override fun onError(friendlyMessage: String, fatal: Boolean) {
        if (destroyed) return
        val elapsed = (now() - graceAt).coerceAtLeast(0L)
        if (StartupGrace.shouldRetry(!gotFirstFrame, graceAttempts, elapsed)) {
            graceAttempts++
            Log.w(TAG, "起播失败（$friendlyMessage）但还没出过画面：第 $graceAttempts 次自动重试")
            trace("onError 走起播宽限：$friendlyMessage（第 $graceAttempts 次）")
            cancel(retryTick)
            showFault(null)
            showStarting(currentTitle)
            if (screen.isBootShowing()) screen.setBootStatus("NAS 硬盘还在唤醒，正在重试…")
            if (screen.isLibraryFlashShowing()) screen.setLibraryFlashSubtitle("NAS 硬盘还在唤醒，正在重试…")
            scheduleStartRetry()
            return
        }
        hud.dismiss()
        screen.renderHud(null)
        if (fatal) {
            showFault(friendlyMessage, retry = false)
            fatalSkipMessage = friendlyMessage
            scheduleSession(fatalSkip, 3_000L)
        } else {
            showFault(friendlyMessage, retry = true)
        }
    }

    private var fatalSkipMessage: String? = null

    private val fatalSkip = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            val msg = fatalSkipMessage ?: return
            fatalSkipMessage = null
            val kind = PlaybackMode.of(libraries.getOrNull(libIndex))
            if (PlaybackMode.canAutoAdvance(kind, engine.durationMs())) {
                showFault(null)
                skipBrokenEpisode()
            } else {
                Log.w(TAG, "时长不可信，不自动跳集：改成挂着原因重试")
                showFault(msg, retry = true)
            }
        }
    }

    override fun onFirstFrame() {
        if (destroyed) return
        gotFirstFrame = true
        onFirstFrameRendered()
    }

    private fun onFirstFrameRendered() {
        if (screen.isBootShowing()) {
            val wait = screen.notifyBootFirstFrame()
            if (wait && screen.isBootShowing()) {
                val kind = PlaybackMode.of(libraries.getOrNull(libIndex))
                if (kind == PlaybackMode.Kind.LIVE) {
                    mutedForBoot = true
                    engine.setMuted(true)
                    trace("onFirstFrameRendered：直播留在开机页后面，静音不暂停")
                } else {
                    pausedForBoot = true
                    engine.pause()
                    trace("onFirstFrameRendered：点播留在开机页后面，暂停")
                }
            }
        }
        screen.notifyFlashFirstFrame()
        cancel(stallWatchdog)
        disarmStartupWatchdog()
        showFault(null)
        cancel(startRetry)
        startRetryFor = null
        onContentPicked(currentTitle)
        pendingAudioCheck?.let { path ->
            pendingAudioCheck = null
            repo.checkAudio(Config.smb(context), path) { warning ->
                audioWarning = warning
                Log.i(TAG, "音频提示：$warning")
            }
        }
    }

    override fun onDecoderFallback(reason: String) {
        if (destroyed || screen.isConfigShowing()) return
        Log.w(TAG, "硬解退回软解：$reason")
        trace("onDecoderFallback（$reason）看门狗重新起算")
        armStallWatchdog()
    }

    override fun onLiveRetry(attempt: Int, url: String?) {
        if (destroyed) return
        if (!shouldShowLiveRetry(screen.isConfigShowing(), libraries.getOrNull(libIndex) is Library.Live)) return
        trace("直播重连 第 $attempt 次：$url")
        val text = if (attempt <= LIVE_QUIET_RETRIES) "信号中断，正在重连…" else "这个频道暂时看不了，还在重试…"
        showFault(text, retry = false)
    }

    private fun skipBrokenEpisode() {
        trace("单集损坏跳集 lib=${libraries.getOrNull(libIndex)?.name} show=[$showName] ep=$episodeIndex/${episodes.size}")
        if (playNextEpisode()) return
        val lib = libraries.getOrNull(libIndex) as? Library.Video ?: run {
            playEpisode(0L)
            return
        }
        val cached = showsFromCache(lib)
        if (cached != null) {
            advanceToNextShow(lib, cached)
            return
        }
        val seq = librarySeq
        repo.loadShows(
            cfg = Config.smb(context),
            lib = lib,
            fallbackLibraries = libraries,
            onFresh = { list -> if (seq == librarySeq) advanceToNextShow(lib, list) },
            onError = { if (seq == librarySeq) advanceToNextShow(lib, emptyList()) },
        )
    }

    private fun advanceToNextShow(lib: Library.Video, list: List<String>) {
        if (list.isEmpty()) {
            playEpisode(autoAdvanceStartMs(lib.name, showName, episodeIndex))
            return
        }
        shows = list
        cachedShowsLib = lib.name
        val cur = list.indexOf(showName)
        val next = if (cur < 0) 0 else (cur + 1) % list.size
        val at = resumeOf(lib.name, list[next])
        playShow(lib, next, at.episode, at.positionMs, librarySeq)
    }

    // ================= 剧终页 =================

    private val endTick = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            if (!screen.isShowEndShowing()) return
            val at = now()
            if (showEndGate.isDone(at)) {
                trace("剧终页倒计时结束：《$showName》从第 1 集重播")
                replayShowFromStart()
                return
            }
            screen.renderShowEnd(showEndGate.secondsLeft(at), showEndGate.remainingFraction(at))
            scheduleSession(this, END_TICK_MS)
        }
    }

    private fun showShowFinished() {
        if (screen.isShowEndShowing()) return
        if (episodes.isEmpty()) return
        val lib = libraries.getOrNull(libIndex) as? Library.Video ?: return
        beginSession()
        val atWall = wallNow()
        // 关键：进入剧终页就把记录归零。倒计时期间关电视/换台也不会把用户困在最后一集结尾。
        history = WatchHistory.with(
            history,
            WatchHistory.Record(lib.name, showName, 0, 0L, atWall),
        )
        Config.saveWatchHistoryText(context, WatchHistory.serialize(history))
        spot = null
        lastSavedPos = 0L
        lastSavedAt = atWall

        val at = now()
        showEndGate.show(at)
        screen.showShowEnd(showName, episodes.size, showEndGate.secondsLeft(at), showEndGate.remainingFraction(at))
        hud.dismiss()
        screen.renderHud(null)
        hideOverlay()
        scheduleSession(endTick, END_TICK_MS)
        trace("剧终页：《$showName》全 ${episodes.size} 集播完")
    }

    private fun stopShowEnd(why: String) {
        if (!screen.isShowEndShowing()) return
        cancel(endTick)
        screen.stopShowEnd()
        trace("剧终页收起：$why")
    }

    private fun replayShowFromStart() {
        beginSession()
        stopShowEnd("重头播放")
        if (episodes.isEmpty()) return
        episodeIndex = 0
        playEpisode(0L)
    }

    // ================= 浮层 / 诊断 =================

    private fun toggleOverlay() {
        if (screen.isOverlayShowing()) {
            hideOverlay()
            return
        }
        Log.i(TAG, "开浮层：${ui().describe()}")
        screen.showOverlay(overlayContent())
        maybeRefreshWeather()
        scheduleLifecycle(overlayHide, OVERLAY_MS)
    }

    private fun hideOverlay() {
        cancel(overlayHide)
        screen.hideOverlay()
    }

    private val overlayHide = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            hideOverlay()
        }
    }

    private fun overlayContent(): OverlayScreen.Content {
        val date = Date()
        val zone = TimeZone.getDefault()
        val clock = SimpleDateFormat("HH:mm", Locale.CHINA).format(date)
        val lunar = Lunar.of(date, zone)
        val dateParts = ArrayList<String>(4)
        dateParts += SimpleDateFormat("M月d日", Locale.CHINA).format(date)
        dateParts += lunar.weekday
        dateParts += "农历${lunar.lunarFull}"
        lunar.term?.let { dateParts += it }
        lunar.festival?.let { dateParts += it }

        val nowWall = wallNow()
        val w = lastWeather.takeIf { isWeatherFreshEnoughToDisplay(nowWall, lastWeatherOkAt) }
        val condition = when {
            w != null && w.text.isNotBlank() -> "现在 ${w.text}"
            w != null -> "现在"
            Config.weather(context).ready -> "天气获取中"
            else -> "还没有设置天气"
        }
        return OverlayScreen.Content(
            clock = clock,
            date = dateParts.joinToString("  "),
            condition = condition,
            temp = w?.temp?.takeIf { it.isNotBlank() }?.let { "$it°" }.orEmpty(),
            today = w?.today?.let { "今天 ${it.readable} ${it.range}" }.orEmpty(),
            tomorrow = w?.tomorrow?.let { "明天 ${it.readable} ${it.range}" }.orEmpty(),
            current = currentTitle,
            warning = audioWarning.orEmpty(),
        )
    }

    private fun renderOverlay() {
        if (screen.isOverlayShowing()) screen.updateOverlay(overlayContent())
    }

    private fun maybeRefreshWeather() {
        val cfg = Config.weather(context)
        if (!cfg.ready) return
        val nowWall = wallNow()
        if (!WeatherClient.shouldFetch(nowWall, lastWeatherOkAt, lastWeatherTryAt)) return
        refreshWeather()
    }

    private fun refreshWeather() {
        val cfg = Config.weather(context)
        if (!cfg.ready) return
        lastWeatherTryAt = wallNow()
        val gen = weatherGen
        repo.fetchWeather(cfg) { ok ->
            if (gen != weatherGen) return@fetchWeather
            if (ok == null) {
                trace("天气获取失败")
                return@fetchWeather
            }
            lastWeather = ok
            lastWeatherOkAt = wallNow()
            Config.saveWeatherCache(context, lastWeatherOkAt, ok.encode())
            if (screen.isOverlayShowing()) renderOverlay()
        }
    }

    private fun restoreWeatherCache() {
        val cached = Config.weatherCache(context) ?: return
        val nowWall = wallNow()
        val nowData = WeatherClient.Now.decode(cached.second) ?: return
        lastWeather = nowData
        lastWeatherOkAt = cached.first
        if (!isWeatherFreshEnoughToDisplay(nowWall, cached.first)) {
            trace("天气缓存超过 6 小时，只作为后台刷新前的占位")
        }
    }

    private fun showDiag() {
        hideOverlay()
        hud.dismiss()
        screen.renderHud(null)
        lastDiagTraffic = -1L
        renderDiag()
        scheduleLifecycle(diagTick, DIAG_INTERVAL_MS)
        scheduleLifecycle(diagHide, DIAG_HIDE_MS)
        Log.i(TAG, "诊断页已打开：${engine.diag()}")
    }

    private fun hideDiag() {
        cancel(diagTick)
        cancel(diagHide)
        screen.hideDiag()
    }

    private val diagTick = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            if (!screen.isDiagShowing()) return
            renderDiag()
            scheduleLifecycle(this, DIAG_INTERVAL_MS)
        }
    }

    private val diagHide = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            hideDiag()
        }
    }

    private fun renderDiag() {
        screen.showDiag(
            "播放诊断 v${BuildConfig.VERSION_NAME}",
            diagRows(),
            "OK 键关闭（30 秒后自动关）· 再双击设置键重新配置",
        )
    }

    private fun ui() = Ui(context)

    private fun refreshRateHz(): Float = runCatching {
        @Suppress("DEPRECATION")
        (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
            ?.defaultDisplay?.refreshRate ?: 0f
    }.getOrDefault(0f)

    private fun diagRows(): List<DiagScreen.Line> {
        val d = engine.diag()
        val at = now()
        val dt = at - lastDiagAt
        val readBps = if (lastDiagTraffic >= 0 && lastDiagAt > 0 && dt > 0 && d.trafficBytes >= lastDiagTraffic) {
            (d.trafficBytes - lastDiagTraffic) * 1000 / dt
        } else {
            0L
        }
        lastDiagTraffic = d.trafficBytes
        lastDiagAt = at

        val u = ui()
        val lines = ArrayList<DiagScreen.Line>(12)
        lines += DiagScreen.Line("屏幕", "${u.metricsLine()} @${PlaybackVerdict.one(refreshRateHz())}Hz")

        val size = if (d.videoWidth > 0) "${d.videoWidth}×${d.videoHeight}" else "还没解出画面"
        val codec = d.videoImpl?.trim()?.takeIf { it.isNotEmpty() }?.let { " ${it.uppercase()}" }.orEmpty()
        val srcFps = if (d.sourceFps > 0f) " · 片源 ${PlaybackVerdict.one(d.sourceFps)} 帧/秒" else ""
        lines += DiagScreen.Line("画面", "$size$codec$srcFps → 输出 ${screen.surfaceView.width}×${screen.surfaceView.height}")

        val dec = when (d.decoder) {
            PlaybackEngine.Decoder.HARDWARE -> "硬解 ${d.decoderName ?: d.videoImpl ?: ""}"
            PlaybackEngine.Decoder.SOFTWARE ->
                if (d.requestedHardware && d.codecOffered) "软解（硬解没建成！）" else "软解"

            PlaybackEngine.Decoder.UNKNOWN -> "还没起播"
        }
        lines += DiagScreen.Line(
            "解码",
            dec.trim(),
            warn = d.decoder == PlaybackEngine.Decoder.SOFTWARE && d.requestedHardware && d.codecOffered,
        )

        lines += DiagScreen.Line(
            "帧率",
            "解码 ${PlaybackVerdict.one(d.decodeFps)} · 送显 ${PlaybackVerdict.one(d.outputFps)} · " +
                "丢帧 ${(d.dropRatio * 100).toInt()}%",
            warn = d.sourceFps > 0f && d.outputFps > 0f &&
                d.outputFps < d.sourceFps * PlaybackVerdict.FPS_TOLERANCE,
        )

        val outMpx = d.outputFps * d.videoWidth * d.videoHeight / 1e6
        val srcMpx = d.sourceFps * d.videoWidth * d.videoHeight / 1e6
        if (d.videoWidth > 0 && d.outputFps > 0f) {
            lines += DiagScreen.Line(
                "像素率",
                "送显 ${PlaybackVerdict.one(outMpx.toFloat())} Mpx/秒" +
                    if (d.sourceFps > 0f) "（片源要 ${PlaybackVerdict.one(srcMpx.toFloat())}）" else "",
                warn = d.sourceFps > 0f && outMpx < srcMpx * PlaybackVerdict.FPS_TOLERANCE,
            )
        }

        val need = if (d.bitRateBps > 0) "（要 ${PlaybackVerdict.mb(d.bitRateBps / 8)}）" else ""
        lines += DiagScreen.Line(
            "缓冲",
            "${d.cachedMs} 毫秒 / ${PlaybackVerdict.mb(d.cachedBytes)} MB · " +
                "读 ${PlaybackVerdict.mb(readBps)} MB/秒$need",
        )

        lines += DiagScreen.Line(
            "音频",
            listOfNotNull(d.audioCodec?.takeIf { it.isNotBlank() }, if (audioStarted) "已出声" else "还没出声")
                .joinToString(" · "),
        )

        val verdict = PlaybackVerdict.of(
            PlaybackVerdict.Input(
                playing = prepared,
                decoder = d.decoder,
                requestedHardware = d.requestedHardware,
                codecOffered = d.codecOffered,
                videoWidth = d.videoWidth,
                videoHeight = d.videoHeight,
                videoCodec = d.videoImpl ?: "",
                sourceFps = d.sourceFps,
                decodeFps = d.decodeFps,
                outputFps = d.outputFps,
                dropRatio = d.dropRatio,
                cachedMs = d.cachedMs,
                readBytesPerSec = readBps,
                bitRateBps = d.bitRateBps,
            ),
        )
        lines += DiagScreen.Line("结论", verdict.text, warn = verdict.problem)

        if (d.silentFallbacks > 0 || d.bannedCodecs.isNotEmpty()) {
            lines += DiagScreen.Line(
                "兜底",
                "静默退回软解 ${d.silentFallbacks} 次" +
                    if (d.bannedCodecs.isEmpty()) "" else " · 已禁用 ${d.bannedCodecs.joinToString("、")}",
                warn = true,
            )
        }

        lines += DiagScreen.Line("内容", currentTitle.ifBlank { "—" })

        screen.bootLastExit()?.let { exit ->
            val why = when (exit) {
                BootGate.Exit.READY -> "画面已就绪"
                BootGate.Exit.FAULT -> "让给故障页"
                BootGate.Exit.TIMEOUT -> "等待超时"
            }
            lines += DiagScreen.Line(
                "开机页",
                "${PlaybackVerdict.one(screen.bootLastVisibleMs() / 1000f)} 秒后$why",
            )
        }

        lastFaultSeen?.let { f ->
            val age = ((at - lastFaultSeenAt) / 1000).coerceAtLeast(0)
            lines += DiagScreen.Line("故障", "${age} 秒前 · $f")
        }
        return lines
    }

    // ================= 故障页 =================

    private fun showFault(
        message: String?,
        retry: Boolean = false,
        keepHud: Boolean = false,
        healEmpty: Boolean = false,
    ) {
        cancel(retryTick)
        cancel(emptyRetry)
        lastFault = message
        lastFaultAt = now()

        if (message == null) {
            cancelBootFault()
            cancel(fatalSkip)
            screen.hideFault()
            return
        }
        lastFaultSeen = message
        lastFaultSeenAt = lastFaultAt

        if (screen.isBootShowing()) {
            if (retry) {
                val at = lastFaultAt
                bootTransientFaults = BootGate.countTransient(at, lastTransientFaultAt, bootTransientFaults)
                lastTransientFaultAt = at
            }
            if (!BootGate.yieldsToFault(retry, bootTransientFaults)) {
                holdFaultOnBootPage(message, retry, keepHud)
                return
            }
            val first = pendingBootFault == null
            pendingBootFault = message
            pendingBootFaultRetry = retry
            pendingBootFaultKeepHud = keepHud
            pendingBootFaultHeal = healEmpty
            holdFaultOnBootPage(message, retry, keepHud)
            if (first) scheduleSession(bootFaultCommit, BOOT_FAULT_GRACE_MS)
            return
        }
        presentFault(message, retry, keepHud, healEmpty)
    }

    private fun holdFaultOnBootPage(message: String, retry: Boolean, keepHud: Boolean) {
        screen.hideFault()
        screen.setBootStatus(message)
        hideOverlay()
        if (!keepHud) {
            hud.dismiss()
            screen.renderHud(null)
        }
        hideDiag()
        if (retry) scheduleSession(retryTick, RETRY_MS)
    }

    private fun presentFault(message: String, retry: Boolean, keepHud: Boolean, healEmpty: Boolean) {
        cancel(retryTick)
        stopShowEnd("故障页")
        screen.presentFault(message, keepHud)
        if (retry) {
            scheduleSession(retryTick, RETRY_MS)
        } else if (healEmpty) {
            // 空库/空剧不是永久死路：60 秒后再试一次，家里加了文件就自己恢复。
            scheduleSession(emptyRetry, EMPTY_RETRY_MS)
        }
    }

    private val retryTick = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            startPlayback()
        }
    }

    private val emptyRetry = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            if (!screen.isFaultShowing()) return
            trace("空库重试：60 秒到，再走一遍启动链路")
            startPlayback()
        }
    }

    // ================= 音频焦点 =================

    fun onAudioFocusChange(focusChange: Int) {
        // 维护配置页期间系统提示音不能把画面在背后重新拉起来；页面已销毁也一样。
        if (destroyed || screen.isConfigShowing()) return
        val pos = engine.positionMs().takeIf { WatchHistory.usablePosition(it) } ?: lastKnownPos()
        when (val action = AudioFocusPolicy.decide(contentKind(), focusChange, pos)) {
            is AudioFocusPolicy.Action.Continue -> Unit
            is AudioFocusPolicy.Action.PauseTransient -> {
                engine.pause()
                scheduleSession(focusWait, FOCUS_WAIT_MS)
            }

            is AudioFocusPolicy.Action.StopAndAbandon -> {
                cancel(focusWait)
                engine.stop()
            }

            is AudioFocusPolicy.Action.Replay -> {
                cancel(focusWait)
                replayCurrent(if (action.content == AudioFocusPolicy.Content.OnDemand) pos else 0L)
            }
        }
    }

    private val focusWait = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            Log.w(TAG, "音频焦点 ${FOCUS_WAIT_MS}ms 没回来，自己接着播")
            trace("focusWait 超时：焦点没回来，主动重播")
            replayCurrent(lastKnownPos())
        }
    }

    private fun replayCurrent(resumeMs: Long) {
        // 剧终页在倒计时时，音频焦点回来（系统提示音）不能把最后一集重新开在它背后。
        if (screen.isShowEndShowing()) {
            trace("replayCurrent：剧终页还在，忽略这次重播")
            return
        }
        when (libraries.getOrNull(libIndex)) {
            is Library.Video -> if (episodes.isNotEmpty()) playEpisode(resumeMs)
            is Library.Live -> if (channels.isNotEmpty()) playChannel()
            null -> Unit
        }
    }

    // ================= 复开 / 写盘 =================

    @Suppress("UNUSED_PARAMETER")
    fun onNewIntent(intent: Intent) {
        if (screen.isBootShowing()) {
            trace("onNewIntent：开机页还在，忽略")
            return
        }
        val stuck = Navigator.needsRecovery(
            playing = engine.isPlaying(),
            hasPending = pendingEpisode != null || pendingChannel != null,
            faultVisible = screen.isFaultShowing(),
            configVisible = screen.isConfigShowing(),
        )
        val at = now()
        if (!stuck || (lastRecoverAt != 0L && at - lastRecoverAt < RECOVER_THROTTLE_MS)) {
            trace("onNewIntent：stuck=$stuck，不重跑")
            return
        }
        lastRecoverAt = at
        Log.w(TAG, "再次打开时既没在播也没有待播任务，按卡住了重跑启动链路")
        trace("onNewIntent -> startPlayback（救活）")
        startPlayback()
    }

    private val positionTick = object : Runnable {
        override fun run() {
            if (!isLive(this)) return
            saveRecord(force = false)
            scheduleLifecycle(this, POSITION_INTERVAL_MS)
        }
    }

    /**
     * 配置页只是盖在 SurfaceView 上面，Surface 本身一直有效，`surfaceCreated` 不会再回调。
     * 起播前必须重新 attach，否则播放器拿到 null surface，画面永远出不来。
     */
    private fun ensureSurfaceAttached() {
        screen.surfaceView.holder.surface?.takeIf { it.isValid }?.let { engine.attach(it) }
    }

    private fun dirtyStopPlayback() {
        // 不 detachSurface：SurfaceView 仍在配置页后面，detach 后不会再收到 created。
        engine.release()
    }

    // ================= 纯函数（单测） =================

    companion object {
        const val MAX_WEATHER_DISPLAY_AGE_MS = 6 * 60 * 60 * 1000L

        fun isVolumeKey(keyCode: Int): Boolean =
            keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
                keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
                keyCode == KeyEvent.KEYCODE_VOLUME_MUTE ||
                // 有些遥控器/VOLUME_MUTE 走的是 KEYCODE_MUTE（系统静音），
                // 两者都必须放行，否则老人按静音键会被应用吃掉，以为电视坏了。
                keyCode == KeyEvent.KEYCODE_MUTE

        fun isDirectionKey(keyCode: Int): Boolean =
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                keyCode == KeyEvent.KEYCODE_DPAD_DOWN

        fun isSettingsInfoKey(keyCode: Int): Boolean =
            keyCode == KeyEvent.KEYCODE_INFO ||
                keyCode == KeyEvent.KEYCODE_MENU ||
                keyCode == KEYCODE_SETTINGS

        /** 起播超时的故障文案：直播不能叫用户「换下一个」，那会像在自动换台。 */
        fun stallFaultMessage(live: Boolean): String =
            if (live) "这个频道暂时看不了，正在重试" else "这个视频打不开，正在换下一个"

        /** 直播重连提示能不能上屏：配置页盖着、或已经不直播时都不该再弹。 */
        fun shouldShowLiveRetry(configShowing: Boolean, live: Boolean): Boolean =
            !configShowing && live

        fun formatDisplayTitle(show: String, episodeIndex: Int, episodeCount: Int): String {
            val base = Scanner.displayName(show)
            return if (episodeCount > 1) "$base · 第 ${episodeIndex + 1} 集" else base
        }

        fun isWeatherFreshEnoughToDisplay(
            nowWallMs: Long,
            savedAtWallMs: Long,
            maxAgeMs: Long = MAX_WEATHER_DISPLAY_AGE_MS,
        ): Boolean {
            if (savedAtWallMs <= 0L) return false
            // 系统时间被往回拨时不能把旧天气当“永远新鲜”。
            if (nowWallMs < savedAtWallMs) return false
            return nowWallMs - savedAtWallMs < maxAgeMs
        }

        private const val TAG = "FireflyPlayback"
        private const val TAG_TRACE = "FireflyTrace"
        private const val DEBUG_TRACE = false

        private const val KEYCODE_SETTINGS = 176
        private const val DIAG_DOUBLE_CLICK_MS = 1_000L
        private const val DIAG_INTERVAL_MS = 1_000L
        private const val DIAG_HIDE_MS = 30_000L
        private const val OVERLAY_MS = 10_000L
        private const val RETRY_MS = 10_000L
        private const val EMPTY_RETRY_MS = 60_000L
        private const val EMPTY_SHOW_ADVANCE_MS = 3_000L
        private const val POSITION_INTERVAL_MS = 5_000L
        private const val HUD_TICK_MS = 200L
        private const val END_TICK_MS = 100L
        private const val NETWORK_POLL_MS = 500L
        private const val CONFIG_NET_POLL_MS = 1_000L
        private const val BOOT_FAULT_GRACE_MS = 5_000L
        private const val REASON_KEEP_MS = 60_000L
        private const val SURFACE_WAIT_MS = 8_000L
        private const val SURFACE_POLL_MS = 500L
        private const val STALL_TIMEOUT_MS = 25_000L
        private const val STALL_OPEN_WAIT_MS = 60_000L
        private const val STALL_OPEN_POLL_MS = 3_000L
        private const val STARTUP_TIMEOUT_MS = 40_000L
        private const val MAX_STARTUP_RECOVER = 3
        private const val STARTUP_RECOVER_COOLDOWN_MS = 5 * 60 * 1000L
        private const val RECOVER_THROTTLE_MS = 60_000L
        private const val FOCUS_WAIT_MS = 45_000L
        private const val LIVE_QUIET_RETRIES = 3

        private val SURFACE_RETRY_BACKOFF_MS =
            longArrayOf(3_000L, 6_000L, 10_000L, 15_000L, 20_000L)
    }
}
