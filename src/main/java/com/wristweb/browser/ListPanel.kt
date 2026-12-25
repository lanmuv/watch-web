package com.wristweb.browser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.wristweb.Colors
import com.wristweb.dp
import kotlin.math.abs

/** 圆屏上的一页列表，右滑返回 */
@SuppressLint("ViewConstructor")
internal class ListPanel(context: Context, private val onBack: () -> Unit) : ScrollView(context) {

    private val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val slop = ViewConfiguration.get(context).scaledPagingTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var swiping = false

    init {
        setBackgroundColor(Color.BLACK)
        isVerticalScrollBarEnabled = false
        val metrics = resources.displayMetrics
        // 第一项和最后一项能滚到圆的中部，不被边缘切掉
        list.setPadding((metrics.widthPixels * 0.09f).toInt(), (metrics.heightPixels * 0.1f).toInt(), (metrics.widthPixels * 0.09f).toInt(), (metrics.heightPixels * 0.3f).toInt())
        addView(list)
    }

    fun title(text: String) = label(text, 16f, Color.WHITE)
    fun section(text: String) = label(text, 12f, Colors.ACCENT)

    private fun label(text: String, size: Float, color: Int) = list.addView(
        TextView(context).apply {
            this.text = text
            textSize = size
            gravity = Gravity.CENTER
            setTextColor(color)
            setPadding(0, context.dp(4), 0, context.dp(4))
        },
    )

    fun item(title: String, subtitle: String? = null, accent: Boolean = false, onClick: () -> Unit) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = context.dp(22).toFloat()
                setColor(if (accent) Colors.ACCENT else Colors.SURFACE)
            }
            setPadding(context.dp(14), context.dp(9), context.dp(14), context.dp(9))
            // 系统画的焦点框是方的
            defaultFocusHighlightEnabled = false
            setOnClickListener { onClick() }
        }
        row.addView(line(title, 14f, if (accent) Color.BLACK else Color.WHITE))
        if (!subtitle.isNullOrEmpty()) row.addView(line(subtitle, 11f, Colors.DIM))
        list.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(5) })
    }

    private fun line(text: String, size: Float, color: Int) = TextView(context).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                swiping = false
            }
            MotionEvent.ACTION_MOVE -> if (startsSwipe(event)) return true
        }
        return super.onInterceptTouchEvent(event)
    }

    private fun startsSwipe(event: MotionEvent): Boolean {
        val dx = event.rawX - downX
        if (dx > slop && dx > 2 * abs(event.rawY - downY)) swiping = true
        return swiping
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 手指落在空白处时没有子项接收，拖动从这里开始
        if (!swiping && !(event.actionMasked == MotionEvent.ACTION_MOVE && startsSwipe(event))) return super.onTouchEvent(event)
        val dx = (event.rawX - downX).coerceAtLeast(0f)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> translationX = dx
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                swiping = false
                translationX = 0f
                if (event.actionMasked == MotionEvent.ACTION_UP && dx > width * 0.3f) onBack()
            }
        }
        return true
    }
}
