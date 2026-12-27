package com.wristweb

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout

/** 弹窗样子的网页，例如腕上阅读的段评：从底部弹出，上面还看得到正文。点上面空着的地方、往下拖都能关 */
class SheetActivity : PageActivity() {

    override val sheet get() = true
    private var above: View? = null

    internal override fun onFrame(root: FrameLayout, frame: WebFrame) {
        val top = (resources.displayMetrics.heightPixels * TOP).toInt()
        frame.layoutParams = FrameLayout.LayoutParams(-1, -1).apply { topMargin = top }
        val handle = View(this).apply { contentDescription = "关闭弹窗" }
        drag(handle, frame, top)
        // 盖住空着的地方和把手，把手那一条单独做太窄，按不准
        root.addView(handle, FrameLayout.LayoutParams(-1, top + dp(16)))
        above = handle
    }

    internal override fun onFullScreen(on: Boolean) {
        super.onFullScreen(on)
        above?.let { bar ->
            bar.visibility = if (on) View.GONE else View.VISIBLE
            val frame = (bar.parent as FrameLayout).getChildAt(0)
            (frame.layoutParams as FrameLayout.LayoutParams).topMargin = if (on) 0 else (resources.displayMetrics.heightPixels * TOP).toInt()
            frame.requestLayout()
        }
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, R.anim.sheet_down)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun drag(handle: View, frame: WebFrame, top: Int) {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var from = 0f
        handle.setOnClickListener { finish() }
        handle.setOnTouchListener { view, event ->
            val moved = event.rawY - from
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> from = event.rawY
                MotionEvent.ACTION_MOVE -> frame.translationY = maxOf(0f, moved - slop)
                MotionEvent.ACTION_UP -> when {
                    moved > frame.height * CLOSE_AT -> finish()
                    moved < slop && event.y < top -> view.performClick()
                    else -> frame.animate().translationY(0f).setDuration(150)
                }
                MotionEvent.ACTION_CANCEL -> frame.animate().translationY(0f).setDuration(150)
            }
            true
        }
    }

    private companion object {
        /** 上面留给对方页面的高度比例，和腕上阅读里等待时的占位一样 */
        const val TOP = 0.18f
        const val CLOSE_AT = 0.2f
    }
}
