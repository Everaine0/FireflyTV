package com.firefly.tv.ui

/**
 * 「整部剧播完了」之后的剧终页倒计时（纯逻辑，便于单元测试）。
 *
 * ## 什么时候算「整部剧播完」
 *
 * 只有**最后一集正常播完**时才轮到它（[isLastEpisode]）。中间任何一集播完仍然自动连播
 * 下一集 —— 老人追剧时不该每集都停十秒。集列表为空也不算剧终：那是「没列到剧集」的
 * 故障，不能当成结局反复重播。
 *
 * ## 为什么是 10 秒
 *
 * 页面要同时说清两件事：本剧播完、几秒后从头重播。老人把两行字读两遍大约 8 秒；
 * 再短会误以为电视要关机，再长会以为电视坏了。到点自动从第 1 集重播，
 * 不需要任何操作也能继续看下去。
 */
class ShowEndGate(private val totalMs: Long = DEFAULT_TOTAL_MS) {

    var shownAt = 0L
        private set

    /** 开始一次新的剧终页。 */
    fun show(now: Long) {
        shownAt = now
    }

    fun elapsedMs(now: Long): Long = (now - shownAt).coerceAtLeast(0L)

    fun remainingMs(now: Long): Long = (totalMs - elapsedMs(now)).coerceAtLeast(0L)

    /**
     * 页面上写的秒数：**向上取整**。
     *
     * 刚出现是 10、最后一秒是 1，到 0 的那一刻才重播。向下取整会在 9.9 秒就写出 0，
     * 老人还没看清画面就跳走了。
     */
    fun secondsLeft(now: Long): Int = ((remainingMs(now) + 999L) / 1000L).toInt()

    /** 到点没到点。到点由调用方负责重播，本类不持定时器。 */
    fun isDone(now: Long): Boolean = elapsedMs(now) >= totalMs

    /** 进度条还剩多少：1 = 刚开始，0 = 该重播了。 */
    fun remainingFraction(now: Long): Float =
        if (totalMs <= 0L) 0f else remainingMs(now).toFloat() / totalMs

    companion object {
        /** 10 秒的依据见类注释。 */
        const val DEFAULT_TOTAL_MS = 10_000L

        /**
         * 这一集是不是整部剧的最后一集。
         *
         * 空集列表返回 false：那是故障，不是结局（见类注释）。
         */
        fun isLastEpisode(index: Int, count: Int): Boolean = count > 0 && index >= count - 1
    }
}
