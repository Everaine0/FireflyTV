package com.firefly.tv.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.AudioManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import com.firefly.tv.media.MediaRepository
import com.firefly.tv.player.IjkPlaybackEngine

/**
 * 极薄的 Activity 壳：只负责窗口、Surface 回调、音频焦点、按键转交和生命周期委托。
 *
 * 三层分工：
 *  - [ScreenHost]：SurfaceView + 所有覆盖页，只做显示；
 *  - [MediaRepository]：`firefly-io` 线程上的 NAS 扫描/缓存/天气/音频探测；
 *  - [PlaybackController]：导航、观看记录、看门狗、配置服务和播放器回调。
 *
 * 音量键必须原样交给系统（见 [PlaybackController.handleKey] 的第一条），
 * 所以 `dispatchKeyEvent` 只在 controller 返回 true 时消费事件。
 */
class MainActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var repo: MediaRepository
    private lateinit var engine: IjkPlaybackEngine
    private lateinit var screen: ScreenHost
    private lateinit var controller: PlaybackController

    private var audioManager: AudioManager? = null

    /** 音频焦点决策在 [AudioFocusPolicy] / PlaybackController，Activity 只转交。 */
    private val focusListener by lazy {
        AudioManager.OnAudioFocusChangeListener { focusChange ->
            controller.onAudioFocusChange(focusChange)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))

        screen = ScreenHost(this, this)
        setContentView(screen.root)

        repo = MediaRepository(this)
        engine = IjkPlaybackEngine(this)
        controller = PlaybackController(this, engine, repo, screen)
        engine.setListener(controller)

        requestAudioFocus()
        controller.start()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        controller.surfaceCreated(holder)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        controller.surfaceChanged(holder, format, width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        controller.surfaceDestroyed(holder)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        if (controller.handleKey(event)) true else super.dispatchKeyEvent(event)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        controller.onNewIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        controller.onResume()
    }

    override fun onPause() {
        super.onPause()
        controller.onPause()
    }

    override fun onDestroy() {
        runCatching { controller.destroy() }
        abandonAudioFocus()
        super.onDestroy()
    }

    private fun requestAudioFocus() {
        val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        audioManager = am
        runCatching {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(
                focusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN,
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun abandonAudioFocus() {
        runCatching { audioManager?.abandonAudioFocus(focusListener) }
        audioManager = null
    }
}
