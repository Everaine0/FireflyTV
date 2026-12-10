package com.firefly.tv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View

/**
 * 一条左右移动的细进度条：只表示“还在动”，不表示百分比。
 *
 * NAS 硬盘唤醒没有可读的进度，写一个假百分比只会误导；所以开机页和换库过渡页
 * 都用这条移动色块，具体在等什么由上面的状态句说明。只在页面可见时由调用方推进
 * [phase]，自己不持定时器。
 */
class PulseBar(context: Context) : View(context) {

    var phase = 0f
        set(value) {
            field = value
            invalidate()
        }

    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TRACK }
    private val segment = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFD54F.toInt() }

    private val trackRect = RectF()
    private val segRect = RectF()
    private val shaderMatrix = Matrix()
    private var segShader: LinearGradient? = null
    private var segWidth = 0f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        segWidth = w * 0.28f
        segShader = if (segWidth > 0f) {
            LinearGradient(
                0f, 0f, segWidth, 0f,
                intArrayOf(0x00FFD54F, 0xFFFFD54F.toInt(), 0xFFFFD54F.toInt(), 0x00FFD54F),
                floatArrayOf(0f, 0.25f, 0.75f, 1f),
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

        if (segWidth <= 0f) return
        val x = (w - segWidth) * phase.coerceIn(0f, 1f)
        val shader = segShader
        if (shader == null) {
            segment.shader = null
        } else {
            // 同一个 shader 跟着色块平移，不再每帧 new LinearGradient
            shaderMatrix.setTranslate(x, 0f)
            shader.setLocalMatrix(shaderMatrix)
            segment.shader = shader
        }
        segRect.set(x, 0f, x + segWidth, h)
        canvas.drawRoundRect(segRect, r, r, segment)
    }

    private companion object {
        const val TRACK = 0x24FFFFFF
    }
}
