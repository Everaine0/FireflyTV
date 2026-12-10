package com.firefly.tv.player

import com.firefly.tv.player.PlaybackErrorPolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 错误处理顺序的回归测试。
 *
 * 这里的每一条都对应一个真实会发生的场景；顺序错一步，用户看到的不是「重连中」
 * 而是「电视的硬解被永久关掉」或「一集被跳过」。
 */
class PlaybackErrorPolicyTest {

    private fun decide(
        kind: PlaybackMode.Kind = PlaybackMode.Kind.ON_DEMAND,
        liveReconnect: Boolean = false,
        hasLiveUrl: Boolean = false,
        usingHardware: Boolean = true,
        codecSelected: Boolean = true,
        what: Int = -10000,
        extra: Int = 0,
    ): Action = PlaybackErrorPolicy.decide(
        kind = kind,
        liveReconnect = liveReconnect,
        hasLiveUrl = hasLiveUrl,
        usingHardware = usingHardware,
        codecSelected = codecSelected,
        what = what,
        extra = extra,
    )

    @Test
    fun `直播错误必须先重连_不能碰硬解`() {
        // 最典型的直播源故障：HTTP 403/404 或 RTSP 握手失败，ijk 统一报 -10000。
        // 如果先走硬解兜底，会把好好的电视硬件解码器拉黑并累计 hardFailures。
        assertEquals(
            Action.LiveRetry,
            decide(
                kind = PlaybackMode.Kind.LIVE,
                liveReconnect = true,
                hasLiveUrl = true,
                usingHardware = true,
                codecSelected = true,
                what = -10000,
                extra = 0,
            ),
        )
    }

    @Test
    fun `选码之前的点播错误不许退软解`() {
        // SMB 读失败 / 容器解不出来时，MediaCodec 根本还没被问过。
        // 这时退软解不仅救不了，还会让下一次起播白等。
        assertEquals(
            Action.ReportError("这个视频无法播放", fatal = false),
            decide(
                usingHardware = true,
                codecSelected = false,
                what = -10000,
                extra = 0,
            ),
        )
    }

    @Test
    fun `点播的IO和超时只提示重试_不许退软解`() {
        // 网络抖动被当成硬解故障，是「硬解第一次误判就永久变幻灯片」的根因。
        assertEquals(
            Action.ReportError("NAS 读取中断，正在重试", fatal = false),
            decide(
                usingHardware = true,
                codecSelected = true,
                what = PlaybackErrorPolicy.MEDIA_ERROR_IO,
                extra = 0,
            ),
        )
        assertEquals(
            Action.ReportError("NAS 读取中断，正在重试", fatal = false),
            decide(
                usingHardware = true,
                codecSelected = true,
                what = -10000,
                extra = PlaybackErrorPolicy.MEDIA_ERROR_TIMED_OUT,
            ),
        )
    }

    @Test
    fun `点播解码器报错且选码成功才退软解`() {
        assertEquals(
            Action.FallbackToSoftware,
            decide(
                usingHardware = true,
                codecSelected = true,
                what = -10000,
                extra = 0,
            ),
        )
    }

    @Test
    fun `不支持的格式是致命错误`() {
        assertEquals(
            Action.ReportError("这个视频无法播放", fatal = true),
            decide(
                usingHardware = false,
                codecSelected = false,
                what = PlaybackErrorPolicy.MEDIA_ERROR_UNSUPPORTED,
                extra = 0,
            ),
        )
        assertEquals(
            Action.ReportError("这个视频无法播放", fatal = true),
            decide(
                usingHardware = false,
                codecSelected = false,
                what = PlaybackErrorPolicy.MEDIA_ERROR_MALFORMED,
                extra = 0,
            ),
        )
    }

    @Test
    fun `错误码常量与IMediaPlayer一致`() {
        // 这些值是 ijkplayer / Android IMediaPlayer 的公开契约；
        // 写错了会让 IO 被当成致命错误，直接跳下一集。
        assertEquals(-1004, PlaybackErrorPolicy.MEDIA_ERROR_IO)
        assertEquals(-1007, PlaybackErrorPolicy.MEDIA_ERROR_MALFORMED)
        assertEquals(-1010, PlaybackErrorPolicy.MEDIA_ERROR_UNSUPPORTED)
        assertEquals(-110, PlaybackErrorPolicy.MEDIA_ERROR_TIMED_OUT)
    }
}
