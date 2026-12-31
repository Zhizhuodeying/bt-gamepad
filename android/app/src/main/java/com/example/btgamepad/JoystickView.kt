package com.example.btgamepad

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/**
 * 一个极简虚拟摇杆：把触摸位置归一化成 (-1..1, -1..1) 回调出去。
 * 它只负责「采集输入」，转换成 HID 报文是 GamepadState 的事。
 */
class JoystickView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onChange: ((Float, Float) -> Unit)? = null

    private var px = 0f
    private var py = 0f

    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = 0xFF8FCBEA.toInt()
    }
    private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x223C5A78
    }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFF7B8CE.toInt()
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = 0x448FCBEA
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f - 14f

        canvas.drawCircle(cx, cy, r, innerPaint)
        canvas.drawCircle(cx, cy, r, basePaint)
        canvas.drawLine(cx - r, cy, cx + r, cy, crossPaint)
        canvas.drawLine(cx, cy - r, cx, cy + r, crossPaint)
        canvas.drawCircle(cx + px * r, cy + py * r, r * 0.34f, knobPaint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val cx = width / 2f
        val cy = height / 2f
        val r = (min(width, height) / 2f - 14f).coerceAtLeast(1f)

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                var dx = (e.x - cx) / r
                var dy = (e.y - cy) / r
                val len = hypot(dx, dy)
                if (len > 1f) {
                    dx /= len
                    dy /= len
                }
                px = dx
                py = dy
                onChange?.invoke(px, py)
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                px = 0f
                py = 0f
                onChange?.invoke(0f, 0f)
                invalidate()
            }
        }
        return true
    }
}
