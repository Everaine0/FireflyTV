package com.firefly.tv.ui

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 按键透传与纯显示策略的回归测试。
 *
 * 音量键是最容易误伤的一条：一旦被应用吞掉，老人按遥控器音量没反应，
 * 会以为电视坏了。其余策略（标题、天气缓存）都在主线程路径上，没有网络就没法复现。
 */
class PlaybackPolicyTest {

    @Test
    fun `音量键永远交给系统`() {
        assertTrue(PlaybackController.isVolumeKey(KeyEvent.KEYCODE_VOLUME_UP))
        assertTrue(PlaybackController.isVolumeKey(KeyEvent.KEYCODE_VOLUME_DOWN))
        assertTrue(PlaybackController.isVolumeKey(KeyEvent.KEYCODE_VOLUME_MUTE))

        // 这些是应用自己的键，不能因为音量判断写错而被顺手放过去
        val appKeys = intArrayOf(
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_HOME,
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_INFO,
        )
        for (key in appKeys) {
            assertFalse("keyCode=$key 不能被当成音量键", PlaybackController.isVolumeKey(key))
        }
    }

    @Test
    fun `静音键也属于音量键`() {
        // 有些遥控器的系统静音走 KEYCODE_MUTE，和 KEYCODE_VOLUME_MUTE 不是同一个值；
        // 只认后者的话，老人按静音键会被应用吃掉，以为电视坏了。
        assertTrue(PlaybackController.isVolumeKey(KeyEvent.KEYCODE_MUTE))
        assertTrue(PlaybackController.isVolumeKey(KeyEvent.KEYCODE_VOLUME_MUTE))
    }

    @Test
    fun `直播重连提示只在直播且不在配置页时上屏`() {
        assertTrue(PlaybackController.shouldShowLiveRetry(configShowing = false, live = true))
        // 配置页盖着：提示不能穿透到维护页面上
        assertFalse(PlaybackController.shouldShowLiveRetry(configShowing = true, live = true))
        // 已经不是直播了（切走）：迟到的重连提示必须丢掉
        assertFalse(PlaybackController.shouldShowLiveRetry(configShowing = false, live = false))
        assertFalse(PlaybackController.shouldShowLiveRetry(configShowing = true, live = false))
    }

    @Test
    fun `起播超时文案区分直播与点播`() {
        // 直播不能叫用户「换下一个」，那听起来像应用自己在换台
        assertEquals("这个频道暂时看不了，正在重试", PlaybackController.stallFaultMessage(live = true))
        assertEquals("这个视频打不开，正在换下一个", PlaybackController.stallFaultMessage(live = false))
    }

    @Test
    fun `方向键与设置信息键分类正确`() {
        for (key in intArrayOf(
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
        )) {
            assertTrue(PlaybackController.isDirectionKey(key))
        }
        assertFalse(PlaybackController.isDirectionKey(KeyEvent.KEYCODE_DPAD_CENTER))
        assertFalse(PlaybackController.isDirectionKey(KeyEvent.KEYCODE_VOLUME_UP))

        assertTrue(PlaybackController.isSettingsInfoKey(KeyEvent.KEYCODE_INFO))
        assertTrue(PlaybackController.isSettingsInfoKey(KeyEvent.KEYCODE_MENU))
        assertTrue(PlaybackController.isSettingsInfoKey(176))
        assertFalse(PlaybackController.isSettingsInfoKey(KeyEvent.KEYCODE_BACK))
        assertFalse(PlaybackController.isSettingsInfoKey(KeyEvent.KEYCODE_HOME))
    }

    @Test
    fun `显示标题会去掉视频后缀并只在多集时加集号`() {
        assertEquals("霸王别姬", PlaybackController.formatDisplayTitle("霸王别姬.mp4", 0, 1))
        assertEquals("猫和老鼠", PlaybackController.formatDisplayTitle("猫和老鼠.mkv", 3, 1))
        assertEquals("电视剧", PlaybackController.formatDisplayTitle("电视剧", 0, 1))
        assertEquals("剧名 · 第 3 集", PlaybackController.formatDisplayTitle("剧名", 2, 10))
        assertEquals("合集 · 第 1 集", PlaybackController.formatDisplayTitle("合集.mp4", 0, 3))
    }

    @Test
    fun `天气缓存超过六小时就当没有`() {
        val now = 1_800_000_000_000L
        assertTrue(PlaybackController.isWeatherFreshEnoughToDisplay(now, now - 1_000L))
        assertTrue(
            PlaybackController.isWeatherFreshEnoughToDisplay(
                now,
                now - PlaybackController.MAX_WEATHER_DISPLAY_AGE_MS + 1L,
            ),
        )
        assertFalse(
            PlaybackController.isWeatherFreshEnoughToDisplay(
                now,
                now - PlaybackController.MAX_WEATHER_DISPLAY_AGE_MS,
            ),
        )
        assertFalse(
            PlaybackController.isWeatherFreshEnoughToDisplay(
                now,
                now - PlaybackController.MAX_WEATHER_DISPLAY_AGE_MS - 1L,
            ),
        )
    }

    @Test
    fun `天气缓存时间为零负数或时钟回拨时不显示`() {
        val now = 1_800_000_000_000L
        assertFalse(PlaybackController.isWeatherFreshEnoughToDisplay(now, 0L))
        assertFalse(PlaybackController.isWeatherFreshEnoughToDisplay(now, -1L))
        // 系统时间往回拨：不能把未来时间戳当成“永远新鲜”
        assertFalse(PlaybackController.isWeatherFreshEnoughToDisplay(now, now + 1L))
    }
}
