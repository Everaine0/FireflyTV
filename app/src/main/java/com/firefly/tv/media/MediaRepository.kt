package com.firefly.tv.media

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import com.firefly.tv.core.Config
import com.firefly.tv.net.WeatherClient
import com.firefly.tv.player.PlaybackMode
import com.firefly.tv.smb.SmbStore

/**
 * NAS 扫描 / 目录缓存 / 天气 / 音频探测的 IO 层。
 *
 * 播放器有自己的 `firefly-engine` 线程和独立的 SMB 连接；这里只有一条
 * `firefly-io`，保证扫描、缓存落盘、天气请求不会碰到主线程。
 */
class MediaRepository(private val context: Context) {

    private val ioThread = HandlerThread("firefly-io").apply { start() }
    private val ioHandler = Handler(ioThread.looper)
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var cache: LibraryCache.Snapshot? = null

    /**
     * shutdown() 之后永久为 true。
     *
     * 退出时队列里还排着扫描/天气/音频探测：它们会接着走 SMB，并把结果写回配置
     * 或回调界面（Activity 已经没了）。所有 IO 回调开头都先看它。
     */
    @Volatile
    private var dead = false

    /** 每次列库 +1：旧扫描回来时对不上就丢弃，免得覆盖新结果。 */
    private val libraryScanGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    /** 配置变更代次：旧配置下发出的扫描/列集结果不能再写进新缓存。 */
    private val cacheGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    fun preloadCache() {
        ioHandler.post {
            if (dead) return@post
            if (cache == null) cache = readCache()
        }
    }

    fun currentCache(): LibraryCache.Snapshot? = cache

    fun isCacheFresh(nowWallMs: Long, freshMs: Long = CACHE_FRESH_MS): Boolean {
        val at = cache?.savedAt ?: 0L
        if (at <= 0L || nowWallMs < at) return false
        return nowWallMs - at < freshMs
    }

    fun cacheAgeSec(nowWallMs: Long): Long {
        val at = cache?.savedAt ?: 0L
        if (at <= 0L || nowWallMs < at) return 0L
        return (nowWallMs - at) / 1000L
    }

    /** 配置页保存成功后调用：旧扫描的结果必须作废。 */
    fun clearInMemoryCache() {
        cache = null
        cacheGeneration.incrementAndGet()
        libraryScanGeneration.incrementAndGet()
    }

    /**
     * 先给缓存，再在后台扫 NAS。
     *
     * 有缓存时晚 [SCAN_YIELD_MS] 再扫：NAS 硬盘可能刚被播放器唤醒，
     * 先让片源 `open()` 拿到磁头，扫描晚半秒没有影响。
     */
    fun loadLibraries(
        cfg: Config.Smb,
        onCached: (List<Library>) -> Unit,
        onFresh: (List<Library>, alreadyUsedCache: Boolean) -> Unit,
        onError: (Throwable, alreadyUsedCache: Boolean) -> Unit,
    ) {
        val callGen = cacheGeneration.get()
        ioHandler.post {
            if (dead) return@post
            if (callGen != cacheGeneration.get()) return@post
            if (cache == null) cache = readCache()
            val gen = libraryScanGeneration.incrementAndGet()
            val cachedLibs = cache?.libraries.orEmpty()
            val usedCache = cachedLibs.isNotEmpty()
            if (usedCache) {
                main.post { if (!dead && gen == libraryScanGeneration.get()) onCached(cachedLibs) }
            }

            val scan = Runnable {
                if (dead) return@Runnable
                if (gen != libraryScanGeneration.get()) return@Runnable
                try {
                    val libs = Scanner.libraries(cfg)
                    if (dead || gen != libraryScanGeneration.get() || callGen != cacheGeneration.get()) return@Runnable
                    commitCache(LibraryCache.withLibraries(cache, libs))
                    main.post {
                        if (!dead && gen == libraryScanGeneration.get()) onFresh(libs, usedCache)
                    }
                } catch (t: Throwable) {
                    if (dead || gen != libraryScanGeneration.get()) return@Runnable
                    runCatching { SmbStore.drop() }
                    Log.w(TAG, "列库失败：${t.javaClass.simpleName}: ${t.message}")
                    main.post {
                        if (!dead && gen == libraryScanGeneration.get()) onError(t, usedCache)
                    }
                }
            }
            // 有缓存时在 IO 线程上短暂让位：主线程先用缓存起播，播放器先拿 NAS 磁头。
            // 不用 postDelayed，避免多一个没人取消的延时任务。
            if (usedCache) {
                try {
                    Thread.sleep(SCAN_YIELD_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            scan.run()
        }
    }

    fun loadShows(
        cfg: Config.Smb,
        lib: Library.Video,
        fallbackLibraries: List<Library>,
        onFresh: (List<String>) -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        val callGen = cacheGeneration.get()
        ioHandler.post {
            if (dead) return@post
            if (callGen != cacheGeneration.get()) return@post
            try {
                val list = Scanner.shows(cfg, lib)
                if (dead || callGen != cacheGeneration.get()) return@post
                val base = cache ?: LibraryCache.withLibraries(null, fallbackLibraries)
                commitCache(LibraryCache.withShows(base, lib.name, list))
                main.post { if (!dead) onFresh(list) }
            } catch (t: Throwable) {
                Log.w(TAG, "列剧失败《${lib.name}》：${t.javaClass.simpleName}: ${t.message}")
                main.post { if (!dead) onError(t) }
            }
        }
    }

    fun loadEpisodes(
        cfg: Config.Smb,
        lib: Library.Video,
        show: String,
        onFresh: (Scanner.Episodes) -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        val callGen = cacheGeneration.get()
        ioHandler.post {
            if (dead) return@post
            if (callGen != cacheGeneration.get()) return@post
            try {
                val eps = Scanner.episodesDetailed(cfg, lib, show)
                if (dead || callGen != cacheGeneration.get()) return@post
                val base = cache ?: LibraryCache.withLibraries(null, emptyList())
                commitCache(LibraryCache.withEpisodes(base, lib.name, show, eps.names, eps.byContent))
                main.post { if (!dead) onFresh(eps) }
            } catch (t: Throwable) {
                Log.w(TAG, "列集失败《$show》：${t.javaClass.simpleName}: ${t.message}")
                main.post { if (!dead) onError(t) }
            }
        }
    }

    fun loadChannels(
        cfg: Config.Smb,
        lib: Library.Live,
        onFresh: (List<Library.Channel>) -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        val callGen = cacheGeneration.get()
        ioHandler.post {
            if (dead) return@post
            if (callGen != cacheGeneration.get()) return@post
            try {
                val list = LiveSource.channels(cfg, lib)
                if (dead || callGen != cacheGeneration.get()) return@post
                val base = cache ?: LibraryCache.withLibraries(null, emptyList())
                commitCache(LibraryCache.withChannels(base, lib.name, list))
                main.post { if (!dead) onFresh(list) }
            } catch (t: Throwable) {
                Log.w(TAG, "列频道失败《${lib.name}》：${t.javaClass.simpleName}: ${t.message}")
                main.post { if (!dead) onError(t) }
            }
        }
    }

    /** 起播后读 1MB 判断音频；读不到就静默跳过。 */
    fun checkAudio(cfg: Config.Smb, path: String, onWarning: (String) -> Unit) {
        ioHandler.post {
            if (dead) return@post
            val head = runCatching { SmbStore.with(cfg) { it.head(path, PROBE_BYTES) } }.getOrNull()
                ?: return@post
            val verdict = AudioSupport.probeFor(PlaybackMode.Kind.ON_DEMAND, head)
            Log.i(TAG, "checkAudio head=${head.size}B 判定=${verdict.codec} 提示=${verdict.warning}")
            verdict.warning?.let { warning -> main.post { if (!dead) onWarning(warning) } }
        }
    }

    fun fetchWeather(cfg: Config.Weather, onResult: (WeatherClient.Now?) -> Unit) {
        ioHandler.post {
            if (dead) return@post
            val result = runCatching { WeatherClient.fetch(cfg) }
            if (result.isFailure) {
                Log.w(TAG, "天气获取失败：${result.exceptionOrNull()?.message}")
            }
            main.post { if (!dead) onResult(result.getOrNull()) }
        }
    }

    /** 退出时先排一次 SMB 收尾，再让线程自己退出（不在主线程做网络关闭）。 */
    fun shutdown() {
        dead = true
        main.removeCallbacksAndMessages(null)
        // ⚠️ 用 drop() 而不是 shutdown()：SMBClient 是全进程共享的，
        // Activity 重建（或与 engine.shutdown() 并行）时关掉它会让播放器那条连接也一起废掉。
        ioHandler.post { runCatching { SmbStore.drop() } }
        ioThread.quitSafely()
    }

    private fun readCache(): LibraryCache.Snapshot? {
        val text = Config.loadCache(context) ?: return null
        val snap = runCatching { LibraryCache.parse(text) }.getOrNull() ?: return null
        return snap.takeIf { !it.isEmpty }
    }

    private fun commitCache(snap: LibraryCache.Snapshot) {
        cache = snap
        Config.saveCache(context, LibraryCache.serialize(snap))
    }

    private companion object {
        const val TAG = "FireflyIO"

        /** 与旧实现的目录缓存有效期一致。 */
        const val CACHE_FRESH_MS = 10 * 60 * 1000L

        /** 有缓存时让播放器先抢到 NAS 磁头的短暂让位。 */
        const val SCAN_YIELD_MS = 300L

        /** 起播后音频探测读多少字节。 */
        const val PROBE_BYTES = 1 shl 20
    }
}
