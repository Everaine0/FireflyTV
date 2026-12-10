package com.firefly.tv.ui

/**
 * 方向键防抖：老人容易连按，而每一次换库都可能是一轮 SMB 列目录。
 *
 * 规则：第一次按下立刻放行，之后 [WINDOW_MS] 内的后续方向键忽略。
 * 长按连发（repeatCount > 0）已经在 PlaybackController.handleKey 里单独吞掉，这里只处理首次按下。
 * OK、设置/信息键不走这里。
 *
 * ## 窗口为什么是 800ms
 *
 * 原来取 400ms，是和上下翻页的 0.4 秒动画对齐。但老人实测仍会连按两下：第一次按下后
 * 画面要等 SMB 列目录/过渡页，他们以为没按上，第二次往往在 0.5~0.7 秒才到 —— 400ms
 * 拦不住，于是连切两个库/两部剧。调到 0.8 秒，把这种慢一拍的第二次按键也挡在里面；
 * 翻页动画 0.4 秒结束后仍有一小段保护，又不至于让故意连按的人觉得按键失灵。
 *
 * 时间用单调时钟传入，避免系统时间调整造成误判。
 */
class KeyGuard(private val windowMs: Long = WINDOW_MS) {

    private var lastAt: Long? = null

    /** @return true = 这次按键放行；false = 还在防抖窗口内，忽略 */
    fun allow(now: Long): Boolean {
        val last = lastAt
        // now < last 只可能发生在时钟回拨/测试里：按一次新的处理，不把用户永久锁住
        if (last != null && now >= last && now - last < windowMs) return false
        lastAt = now
        return true
    }

    companion object {
        /**
         * 800ms：老人遥控器实测的第二次按键常落在 0.5~0.7 秒（见类注释）。
         * 再长会让故意换剧的人觉得按键不跟手，所以停在 0.8 秒。
         */
        const val WINDOW_MS = 800L
    }
}
