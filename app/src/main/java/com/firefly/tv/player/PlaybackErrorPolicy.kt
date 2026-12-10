package com.firefly.tv.player

/**
 * 播放错误该交给谁处理。纯函数，方便在 JVM 上钉住顺序和边界。
 *
 * 这里的判定顺序是**功能性**的，不是随手排的：
 *  1. 直播断流先于硬解兜底 —— HTTP 403/404 或 RTSP 错误绝不能拉黑电视的硬解；
 *  2. 只有真的选中了 MediaCodec（`codecSelected`）才算硬解失败 —— SMB 读取失败、
 *     容器解复用失败发生在选码之前，退软解救不了；
 *  3. I/O 错误不是「视频坏了」—— 只提示重试，不跳下一集。
 */
object PlaybackErrorPolicy {

    sealed class Action {
        /** 直播断流：按退避自动重连，不碰硬解计数器。 */
        object LiveRetry : Action()

        /** 硬解解码器出错/卡死：拉黑当前解码器，用软解重播同一份内容。 */
        object FallbackToSoftware : Action()

        /** 报给界面层。fatal=true 表示这一集彻底没救，应跳下一集。 */
        data class ReportError(val message: String, val fatal: Boolean) : Action()
    }

    // Android/ijkplayer 的 IMediaPlayer 错误码。这里写死数值，让纯 JVM 单测
    // 不依赖 android.jar 的常量是否被 mock。
    const val MEDIA_ERROR_IO = -1004
    const val MEDIA_ERROR_MALFORMED = -1007
    const val MEDIA_ERROR_UNSUPPORTED = -1010
    const val MEDIA_ERROR_TIMED_OUT = -110

    fun isIoError(what: Int, extra: Int): Boolean =
        what == MEDIA_ERROR_IO ||
            extra == MEDIA_ERROR_IO ||
            extra == MEDIA_ERROR_TIMED_OUT

    fun decide(
        kind: PlaybackMode.Kind,
        liveReconnect: Boolean,
        hasLiveUrl: Boolean,
        usingHardware: Boolean,
        codecSelected: Boolean,
        what: Int,
        extra: Int,
    ): Action {
        // 1) 直播断流必须排在最前面：直播源返回 403/404 或 RTSP 握手失败时，
        //    ijkplayer 同样会报 -10000。若先走硬解兜底，就会把一台好好的电视
        //    的硬件解码器拉黑并累计 hardFailures —— 用户切回点播就莫名其妙变幻灯片。
        if (kind == PlaybackMode.Kind.LIVE && liveReconnect && hasLiveUrl) {
            return Action.LiveRetry
        }

        val io = isIoError(what, extra)

        // 2) 只有真的交给 MediaCodec 之后发生的非 I/O 错误，才可能是硬解的问题。
        //    起播阶段 SMB 打不开、容器解不出流时 decoderPath 还是 NOT_ASKED，
        //    这时退软解只是白等一次。
        if (usingHardware && codecSelected && !io) {
            return Action.FallbackToSoftware
        }

        // 3) 网络/读取中断：给一句「正在重试」，fatal=false，交给界面层宽限重试。
        if (io) {
            return Action.ReportError("NAS 读取中断，正在重试", fatal = false)
        }

        // 4) 明确的格式/能力问题：这一集没救，跳下一集。
        if (what == MEDIA_ERROR_UNSUPPORTED || what == MEDIA_ERROR_MALFORMED) {
            return Action.ReportError("这个视频无法播放", fatal = true)
        }

        // 5) 其它错误：先按可重试处理，别动不动就跳集。
        return Action.ReportError("这个视频无法播放", fatal = false)
    }
}
