package com.firefly.tv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.firefly.tv.media.Scanner
import kotlin.math.min

/**
 * 剧终页：整部剧的最后一集播完后，代替「直接跳下一部剧」的全屏页。
 *
 * 页面只说三件事，且全部用大字：本剧已经播完、还有几秒从头重播、按 OK 可以立刻重播。
 * 原因：
 *  - 老人不按任何键也要能继续看下去，所以有倒计时，而且到点自动重播；
 *  - 「重头播放」要让老人知道接下来会回到第 1 集，否则会以为电视坏了/在乱跳；
 *  - OK 是最熟悉的键，想马上看就按它，不必等。
 *
 * 视觉沿用故障页/过渡页的暖色体系：近黑深蓝底 + 琥珀色强调。全屏不透明：
 * 播放器已经停在文件结尾，背后没有值得保留的画面。所有尺寸走 [Ui]，
 * 4K 电视上按 dp 写会缩成一小块（见 [UiScale]）。
 */
class ShowEndScreen(context: Context) : FrameLayout(context) {

    private val ui = Ui(context)

    private val showNameView = TextView(context)
    private val title = TextView(context)
    private val countdown = TextView(context)
    private val hint = TextView(context)
    private val total = TextView(context)
    private val bar = CountdownBar(context)

    /** 上一次写出的秒数：只在这一秒数变化时才做一次数字脉冲，别每 100ms 都动。 */
    private var lastSeconds = -1

    /** 脉冲动画的代次：取消/收屏后，旧动画的收尾动作不能再把数字拉起来。 */
    private var pulseSeq = 0

    init {
        visibility = GONE
        build()
    }

    /**
     * 盖上整屏。
     *
     * @param name 剧名（空时只显示标题）
     * @param episodeCount 整部剧的集数；单集会隐藏「共 N 集」那一行
     * @param secondsLeft 第一秒就显示正确的数字（由 [ShowEndGate] 算好）
     * @param remaining 进度条剩余比例（1 → 0）
     */
    fun show(name: String, episodeCount: Int, secondsLeft: Int, remaining: Float) {
        // 电视可能中途切过显示模式：每次显示都按当时的 metrics 重排（见 [Ui]）
        if (ui.refresh()) build()
        val display = Scanner.displayName(name)
        showNameView.text = if (display.isBlank()) "" else "《$display》"
        showNameView.visibility = if (display.isBlank()) GONE else VISIBLE
        title.text = if (episodeCount <= 1) TITLE_SINGLE else TITLE
        total.text = "共 $episodeCount 集"
        total.visibility = if (episodeCount > 1) VISIBLE else GONE

        animate().cancel()
        countdown.animate().cancel()
        countdown.scaleX = 1f
        countdown.scaleY = 1f
        alpha = 0f
        visibility = VISIBLE
        animate().alpha(1f).setDuration(FADE_IN_MS).start()
        lastSeconds = -1
        render(secondsLeft, remaining)
    }

    /**
     * 更新倒计时与进度条。
     *
     * 由 PlaybackController 的 endTick 每 100ms 调一次；秒数没变时只重绘进度条，
     * 不重建 Spannable，也不触发数字脉冲。
     */
    fun render(secondsLeft: Int, remaining: Float) {
        bar.remaining = remaining
        if (secondsLeft == lastSeconds) return
        lastSeconds = secondsLeft
        countdown.text = countdownText(secondsLeft)
        pulse()
    }

    fun isShowing(): Boolean = visibility == VISIBLE

    /** 收屏：停掉动画，不触发任何回调（倒计时的回调由调用方撤）。 */
    fun stop() {
        pulseSeq++
        animate().cancel()
        countdown.animate().cancel()
        countdown.scaleX = 1f
        countdown.scaleY = 1f
        alpha = 1f
        visibility = GONE
    }

    /**
     * 「将在 10 秒后重头播放」，数字放大并染成琥珀色。
     *
     * 用 Spannable 而不是三个 TextView：数字和汉字共享同一行基线与排版，
     * 不会在 4K/不同 density 下错位。
     */
    private fun countdownText(seconds: Int): CharSequence {
        val prefix = "将在 "
        val suffix = " 秒后重头播放"
        val num = seconds.toString()
        val text = SpannableString(prefix + num + suffix)
        val start = prefix.length
        val end = start + num.length
        text.setSpan(RelativeSizeSpan(COUNTDOWN_SCALE), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(ForegroundColorSpan(ACCENT), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return text
    }

    /** 数字每跳一秒轻轻涨缩一次：告诉老人页面还活着，不是在等一个死界面。 */
    private fun pulse() {
        val seq = ++pulseSeq
        countdown.animate().cancel()
        countdown.scaleX = 1f
        countdown.scaleY = 1f
        countdown.animate()
            .scaleX(PULSE_SCALE)
            .scaleY(PULSE_SCALE)
            .setDuration(PULSE_UP_MS)
            .withEndAction {
                // 取消/收屏/重新 show() 之后，旧动画的收尾动作不能再把数字拉起来
                if (!isShowing() || seq != pulseSeq) return@withEndAction
                countdown.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(PULSE_DOWN_MS)
                    .start()
            }
            .start()
    }

    private fun build() {
        // 字段子 View 先离开旧 col（局部容器）：removeAllViews() 不会把字段解下来，
        // 再 addView 到新 col 会抛 "child already has a parent"。
        showNameView.detachFromParent()
        title.detachFromParent()
        countdown.detachFromParent()
        hint.detachFromParent()
        total.detachFromParent()
        bar.detachFromParent()
        removeAllViews()
        background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(BG_TOP, BG_BOTTOM),
        )

        // 中央一团很淡的暖光：静止画面不至于像纯黑故障屏，也把视线收到中间
        addView(GlowView(context), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        ui.text(showNameView, 30f)
        ui.text(title, 58f)
        ui.text(countdown, 36f)
        ui.text(hint, 24f)
        ui.text(total, 22f)

        showNameView.setTextColor(SECONDARY)
        showNameView.includeFontPadding = false
        showNameView.gravity = Gravity.CENTER
        showNameView.maxLines = 1
        showNameView.ellipsize = TextUtils.TruncateAt.END
        showNameView.maxWidth = ui.widthFraction(0.80f)

        title.text = TITLE
        title.setTextColor(Color.WHITE)
        title.setTypeface(Typeface.DEFAULT_BOLD)
        title.includeFontPadding = false
        title.gravity = Gravity.CENTER

        countdown.setTextColor(0xE6FFFFFF.toInt())
        countdown.includeFontPadding = false
        countdown.gravity = Gravity.CENTER
        countdown.maxLines = 1

        hint.text = HINT
        hint.setTextColor(SECONDARY)
        hint.includeFontPadding = false
        hint.gravity = Gravity.CENTER

        total.setTextColor(TERTIARY)
        total.includeFontPadding = false
        total.gravity = Gravity.CENTER

        val accent = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0x00FFD54F, ACCENT, 0x00FFD54F),
            ).apply { cornerRadius = ui.px(3f) }
        }

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        col.addView(accent, LinearLayout.LayoutParams(ui.px(140), ui.px(6)))
        col.addView(showNameView, wrap(top = 28))
        col.addView(title, wrap(top = 12))
        col.addView(countdown, wrap(top = 30))
        col.addView(
            bar,
            LinearLayout.LayoutParams(ui.widthFraction(0.46f), ui.px(8)).apply { topMargin = ui.px(34) },
        )
        col.addView(hint, wrap(top = 22))
        col.addView(total, wrap(top = 10))

        addView(col, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        // 5% 安全边距：电视 overscan 会裁掉贴边内容（和故障页/过渡页一致）
        setPadding(ui.px(54), ui.px(30), ui.px(54), ui.px(30))
    }

    private fun wrap(top: Int = 0) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = ui.px(top) }

    companion object {
        /** 用户要的那句话，原样保留。 */
        const val TITLE = "本剧已经播完"
        const val TITLE_SINGLE = "本片已经播完"
        const val HINT = "按 OK 键立即重播"
    }
}

/** 倒计时进度条：剩余时间从满到空。自己不做动画，由调用方推进 [remaining]。 */
private class CountdownBar(context: Context) : View(context) {

    var remaining = 1f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x24FFFFFF }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT }

    private val trackRect = RectF()
    private val fillRect = RectF()
    private var fillShader: LinearGradient? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fillShader = if (w > 0) {
            LinearGradient(
                0f, 0f, w.toFloat(), 0f,
                intArrayOf(0xFFFFE082.toInt(), ACCENT),
                null,
                Shader.TileMode.CLAMP,
            )
        } else {
            null
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f
        trackRect.set(0f, 0f, w, h)
        canvas.drawRoundRect(trackRect, r, r, track)

        val fw = w * remaining
        if (fw <= 0f) return
        fill.shader = fillShader
        // 宽度小于高度时圆角要跟着收，否则末端会出现方角
        val rr = min(r, fw / 2f)
        fillRect.set(0f, 0f, fw, h)
        canvas.drawRoundRect(fillRect, rr, rr, fill)
    }
}

/** 画面中央的暖色光晕。纯装饰，画一次就够，没有动画。 */
private class GlowView(context: Context) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var glowShader: RadialGradient? = null
    private var glowRadius = 0f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        glowRadius = min(w, h) * GLOW_RADIUS
        glowShader = if (w > 0 && h > 0 && glowRadius > 0f) {
            RadialGradient(
                w / 2f, h / 2f, glowRadius,
                intArrayOf(GLOW_CENTER, GLOW_MIDDLE, 0x00FFD54F),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        } else {
            null
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        paint.shader = glowShader
        canvas.drawCircle(w / 2f, h / 2f, glowRadius, paint)
    }
}

private const val ACCENT = 0xFFFFD54F.toInt()
private const val SECONDARY = 0xB3FFFFFF.toInt()
private const val TERTIARY = 0x80FFFFFF.toInt()
private const val BG_TOP = 0xFF10141F.toInt()
private const val BG_BOTTOM = 0xFF05070C.toInt()
private const val GLOW_CENTER = 0x22FFD54F
private const val GLOW_MIDDLE = 0x0AFFD54F
private const val GLOW_RADIUS = 0.62f
private const val COUNTDOWN_SCALE = 1.9f
private const val PULSE_SCALE = 1.05f
private const val PULSE_UP_MS = 120L
private const val PULSE_DOWN_MS = 200L
private const val FADE_IN_MS = 320L
