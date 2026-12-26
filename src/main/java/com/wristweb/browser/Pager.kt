package com.wristweb.browser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import com.wristweb.dp
import kotlin.math.abs

/** 左右滑动的几页，底部有圆点。在第一页继续右滑时调用 [onExit] */
@SuppressLint("ViewConstructor")
internal class Pager(context: Context, private val pages: List<View>, index: Int, private val onPage: (Int) -> Unit, private val onExit: () -> Unit) :
    FrameLayout(context) {

    private val config = ViewConfiguration.get(context)
    private val slop = config.scaledTouchSlop
    private val dots = Paint(Paint.ANTI_ALIAS_FLAG)
    private var velocity: VelocityTracker? = null
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0f
    private var dragging = false
    private var index = index

    /** 当前位置，两页之间是小数 */
    private var at = index.toFloat()
        set(value) {
            field = value
            place()
        }
    private var settling: android.animation.ValueAnimator? = null

    val current get() = pages[index]

    init {
        setBackgroundColor(Color.BLACK)
        pages.forEach { addView(it, LayoutParams(-1, -1)) }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        place()
    }

    private fun place() {
        pages.forEachIndexed { i, page ->
            page.translationX = (i - at) * width
            page.visibility = if (abs(i - at) < 1) VISIBLE else INVISIBLE
        }
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val gap = context.dp(10)
        val y = height - context.dp(8).toFloat()
        val start = width / 2f - gap * (pages.size - 1) / 2f
        // 列表滚到底部时圆点仍然看得清
        dots.color = Color.BLACK
        canvas.drawRoundRect(start - gap, y - gap * 0.6f, width - start + gap, y + gap * 0.6f, gap.toFloat(), gap.toFloat(), dots)
        for (i in pages.indices) {
            dots.color = if (i == index) Color.WHITE else 0xFF6A6A70.toInt()
            canvas.drawCircle(start + i * gap, y, context.dp(3).toFloat(), dots)
        }
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> begin(event)
            MotionEvent.ACTION_MOVE -> drag(event)
        }
        return dragging
    }

    private fun begin(event: MotionEvent) {
        settling?.cancel()
        velocity?.recycle()
        velocity = VelocityTracker.obtain().apply { addMovement(event) }
        downX = event.x
        downY = event.y
        downAt = at
        dragging = false
    }

    private fun drag(event: MotionEvent) {
        velocity?.addMovement(event)
        val dx = event.x - downX
        if (!dragging && abs(dx) > slop && abs(dx) > 1.5f * abs(event.y - downY)) dragging = true
        // 两头拖不动，但第一页要能右滑退出
        if (dragging) at = (downAt - dx / width).coerceIn(-0.3f, pages.size - 1f)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> drag(event)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // 画面卡住时中间的移动会被跳过，要以抬手的位置为准
                if (event.actionMasked == MotionEvent.ACTION_UP) drag(event)
                val speed = velocity?.run { computeCurrentVelocity(1000); xVelocity } ?: 0f
                velocity?.recycle()
                velocity = null
                dragging = false
                val flick = abs(speed) > config.scaledMinimumFlingVelocity * 4
                val target = when {
                    flick -> if (speed < 0) kotlin.math.ceil(at).toInt() else kotlin.math.floor(at).toInt()
                    else -> Math.round(at)
                }
                if (target < 0 || at < -0.2f) onExit()
                settle(target.coerceIn(pages.indices))
            }
        }
        return true
    }

    private fun settle(target: Int) {
        if (index != target) {
            index = target
            onPage(target)
        }
        settling = android.animation.ValueAnimator.ofFloat(at, target.toFloat()).apply {
            duration = 180
            addUpdateListener { at = it.animatedValue as Float }
            start()
        }
    }
}
