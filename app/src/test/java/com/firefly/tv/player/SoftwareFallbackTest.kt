package com.firefly.tv.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「能不能退回软解重播」的判据。
 *
 * 判错的代价很具体：直播起播超时被误判成硬解坏了 -> 每换一个台都白退一次软解并累加
 * hardFailures，最后这台电视整个运行期都不再尝试硬解（4K H.265 直接变幻灯片）。
 */
class SoftwareFallbackTest {

    private fun allowed(
        kind: PlaybackMode.Kind = PlaybackMode.Kind.ON_DEMAND,
        usingHardware: Boolean = true,
        decoderSelected: Boolean = true,
        hasRequest: Boolean = true,
        ioStarved: Boolean = false,
    ): Boolean = softwareFallbackAllowed(kind, usingHardware, decoderSelected, hasRequest, ioStarved)

    @Test
    fun `点播硬解选中且读取正常时可以退回软解`() {
        assertTrue(allowed())
    }

    @Test
    fun `直播永远不降级`() {
        // 直播的起播超时通常是频道/网络问题，退软解救不了，还会把实时流越拉越远
        assertFalse(allowed(kind = PlaybackMode.Kind.LIVE))
    }

    @Test
    fun `没在硬解或没选到解码器时不降级`() {
        assertFalse(allowed(usingHardware = false))
        assertFalse(allowed(decoderSelected = false))
        // 两个同时不成立也不行
        assertFalse(allowed(usingHardware = false, decoderSelected = false))
    }

    @Test
    fun `没有可重放的请求时不降级`() {
        // 软解重播需要重新打开字节源；没有 lastRequest 就没有东西可重播
        assertFalse(allowed(hasRequest = false))
    }

    @Test
    fun `读取慢时交给界面层原样重试`() {
        assertFalse(allowed(ioStarved = true))
    }
}
