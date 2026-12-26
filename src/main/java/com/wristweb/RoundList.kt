package com.wristweb

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.sqrt

/** 表冠能滚动的页面 */
internal interface Scrollable {
    fun scrollBy(px: Int)
}

/** 圆屏上的一页列表：靠近上下边缘的卡片跟着圆弧缩小，右边是弧形的滚动条。[onSwipeBack] 不为空时可以右滑返回 */
@SuppressLint("ViewConstructor")
internal class RoundList(context: Context, private val onSwipeBack: (() -> Unit)?) : FrameLayout(context), Scrollable {

    private val list = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
    }
    private val scroller = object : ScrollView(context) {
        override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
            super.onScrollChanged(l, t, oldl, oldt)
            shape()
        }
    }
    private val slop = ViewConfiguration.get(context).scaledPagingTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var swiping = false
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = context.dp(4).toFloat()
    }

    /** 重新生成列表后要回到原来的位置，这时还没有排版 */
    var startAt = 0
    val position get() = scroller.scrollY

    /** 每一项的标题最多几行 */
    var titleLines = 1

    /** 排版后把这一项放到屏幕中间 */
    private var centered: View? = null

    init {
        setBackgroundColor(Color.BLACK)
        val metrics = resources.displayMetrics
        val side = (metrics.widthPixels * 0.055f).toInt()
        // 第一项在时间下面，最后一项能滚到圆的中部
        list.setPadding(side, (metrics.heightPixels * 0.17f).toInt(), side, (metrics.heightPixels * 0.36f).toInt())
        scroller.isVerticalScrollBarEnabled = false
        scroller.addView(list)
        addView(scroller, LayoutParams(-1, -1))
    }

    private var touching = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        touching = event.actionMasked != MotionEvent.ACTION_UP && event.actionMasked != MotionEvent.ACTION_CANCEL
        return super.dispatchTouchEvent(event)
    }

    /** 显示着的时候每秒执行一次，直到返回 false */
    fun everySecond(update: () -> Boolean) {
        postDelayed({ if (isShown && update()) everySecond(update) }, 1000)
    }

    /** 一秒后还在显示就执行，手指按着时先等等 */
    fun later(refresh: () -> Unit) {
        postDelayed({ if (isShown) if (touching) later(refresh) else refresh() }, 1000)
    }

    override fun scrollBy(px: Int) = scroller.scrollBy(0, px)

    // ---- 内容 ----

    fun title(text: String) = label(text, 16f, Color.WHITE, bold = true)
    fun section(text: String) = label(text, 12f, Colors.accent)
    fun note(text: String) = label(text, 12f, Colors.DIM)

    /** 放一个自己做的控件，宽度占满一行 */
    fun view(view: View) = list.addView(view, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(6) })

    val count get() = list.childCount

    /** 只留前面 [count] 项，后面的重新添加 */
    fun trimTo(count: Int) {
        if (list.childCount > count) list.removeViews(count, list.childCount - count)
    }

    /** 打开时让刚添加的这一项在屏幕中间 */
    fun centerLast() {
        centered = list.getChildAt(list.childCount - 1)
    }

    private fun label(text: String, size: Float, color: Int, bold: Boolean = false) {
        val view = TextView(context).apply {
            this.text = text
            textSize = size
            gravity = Gravity.CENTER
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setPadding(context.dp(8), context.dp(5), context.dp(8), context.dp(6))
        }
        list.addView(view, LinearLayout.LayoutParams(-2, -2))
    }

    enum class Style { PLAIN, ACCENT, BUTTON }

    fun item(
        title: String,
        subtitle: String? = null,
        icon: Int = 0,
        style: Style = Style.PLAIN,
        onLongClick: (() -> Unit)? = null,
        onClick: () -> Unit,
    ) {
        row(title, subtitle, icon, style, onLongClick, onClick)
    }

    /** 第二行的字会变的一项，返回那一行 */
    fun progressItem(title: String, subtitle: String, icon: Int, onClick: () -> Unit) =
        requireNotNull(row(title, subtitle, icon, Style.PLAIN, null, onClick))

    private fun row(
        title: String,
        subtitle: String?,
        icon: Int,
        style: Style,
        onLongClick: (() -> Unit)?,
        onClick: () -> Unit,
    ): TextView? {
        val text = if (style == Style.ACCENT) Colors.onAccent else Color.WHITE
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(50)
            background = GradientDrawable().apply {
                cornerRadius = context.dp(26).toFloat()
                setColor(
                    when (style) {
                        Style.PLAIN -> Colors.SURFACE
                        Style.ACCENT -> Colors.accent
                        Style.BUTTON -> Colors.theme.button
                    },
                )
            }
            setPadding(context.dp(18), context.dp(7), context.dp(18), context.dp(7))
            // 系统画的焦点框是方的
            defaultFocusHighlightEnabled = false
            setOnClickListener { onClick() }
            if (onLongClick != null) setOnLongClickListener { onLongClick(); true }
        }
        if (icon != 0) {
            val image = ImageView(context).apply {
                setImageResource(icon)
                setColorFilter(if (style == Style.PLAIN) Colors.accent else text)
            }
            row.addView(image, LinearLayout.LayoutParams(context.dp(20), context.dp(20)).apply { marginEnd = context.dp(14) })
        }
        val lines = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        lines.addView(
            line(title, 14f, text).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = titleLines
                if (icon == 0 && subtitle.isNullOrEmpty()) gravity = Gravity.CENTER
            },
        )
        val second = if (subtitle.isNullOrEmpty()) null else line(subtitle, 11f, if (style == Style.PLAIN) Colors.DIM else text)
        second?.let(lines::addView)
        row.addView(lines, LinearLayout.LayoutParams(0, -2, 1f))
        list.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(6) })
        return second
    }

    private fun line(text: String, size: Float, color: Int) = TextView(context).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    // ---- 圆屏效果 ----

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (startAt > 0) {
            scroller.scrollTo(0, startAt)
            startAt = 0
        }
        centered?.let {
            centered = null
            scroller.scrollTo(0, (it.top + it.bottom - height) / 2)
        }
        shape()
    }

    /** 每一行缩到所在高度能放下的宽度 */
    private fun shape() {
        val radius = height / 2f
        for (i in 0 until list.childCount) {
            val row = list.getChildAt(i)
            val middle = (row.top + row.bottom) / 2f - scroller.scrollY - radius
            if (abs(middle) > radius + row.height || row.width == 0) continue
            val edge = (abs(middle) + row.height * 0.22f).coerceAtMost(radius)
            val room = 2 * sqrt(radius * radius - edge * edge)
            val scale = (room * 0.97f / row.width).coerceIn(0.7f, 1f)
            row.pivotX = row.width / 2f
            row.pivotY = if (middle > 0) 0f else row.height.toFloat()
            row.scaleX = scale
            row.scaleY = scale
        }
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val total = list.height
        if (total <= height || height == 0) return
        val inset = context.dp(4).toFloat()
        val sweep = BAR_DEGREES * height / total
        val start = -BAR_DEGREES / 2 + (BAR_DEGREES - sweep) * scroller.scrollY / (total - height)
        barPaint.color = 0xFF3A3A40.toInt()
        canvas.drawArc(inset, inset, width - inset, height - inset, -BAR_DEGREES / 2, BAR_DEGREES, false, barPaint)
        barPaint.color = 0xFFD8D8DC.toInt()
        canvas.drawArc(inset, inset, width - inset, height - inset, start, sweep, false, barPaint)
    }

    // ---- 右滑返回 ----

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                swiping = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downX
                if (onSwipeBack != null && dx > slop && dx > 2 * abs(event.rawY - downY)) swiping = true
            }
        }
        return swiping
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!swiping) return false
        val dx = (event.rawX - downX).coerceAtLeast(0f)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> translationX = dx
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                swiping = false
                translationX = 0f
                if (event.actionMasked == MotionEvent.ACTION_UP && dx > width * 0.3f) onSwipeBack?.invoke()
            }
        }
        return true
    }

    private companion object {
        /** 滚动条占多大一段弧 */
        const val BAR_DEGREES = 36f
    }
}

/** 盖在最上面的时间，下面垫黑，列表滚上来时不会和它叠在一起 */
internal class Clock(context: Context) : TextView(context) {
    private val shade = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.BLACK, Color.BLACK, Color.BLACK, Color.TRANSPARENT))
    private val tick = object : Runnable {
        override fun run() {
            // 不用系统的完整格式，「上午」太占地方
            val pattern = if (android.text.format.DateFormat.is24HourFormat(context)) "HH:mm" else "h:mm"
            text = android.text.format.DateFormat.format(pattern, System.currentTimeMillis())
            postDelayed(this, 60_000 - System.currentTimeMillis() % 60_000)
        }
    }

    init {
        textSize = 13f
        setTextColor(0xFFD0D0D4.toInt())
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(0, context.dp(5), 0, 0)
        background = shade
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        tick.run()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }
}
