package com.wristweb

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.wristweb.kernel.Engine
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.ScreenLength

/** 圆屏上的网页画面：网页放在圆里能完整看到的矩形区域，上面是标题，下面是按钮。[sheet] 是弹窗，上面只有一道把手 */
@SuppressLint("ViewConstructor")
internal class WebFrame(context: Context, private val sheet: Boolean = false) : FrameLayout(context) {

    private val screen = resources.displayMetrics
    private val bar = (screen.heightPixels * BAR).toInt()
    private val head = if (sheet) context.dp(HANDLE) else bar
    private val base = if (sheet) SHEET else Color.BLACK

    val web = GeckoView(context).apply { coverUntilFirstPaint(base) }
    private val message = TextView(context).apply {
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
    }
    private val actions = LinearLayout(context).apply { gravity = Gravity.CENTER }
    private val cover = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(context.dp(12), 0, context.dp(12), 0)
        setBackgroundColor(base)
        addView(message, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(10) })
        addView(actions)
    }
    val title = TextView(context).apply {
        textSize = 12f
        setTextColor(Colors.DIM)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val buttons = LinearLayout(context)
    private val arc = ProgressArc(context)

    /**
     * 平时网页宽一点，四个角会伸到圆外，正文滚到中间就能看全。
     * 贴着角落的按钮滚不过来，打开它以后整个网页都收进圆里。
     */
    var fits = false
        set(value) {
            field = value
            place()
        }
    private var fullScreen = false

    init {
        if (sheet) background = sheetBackground(context) else setBackgroundColor(Color.BLACK)
        addView(web)
        addView(cover)
        place()
        if (sheet) addView(handle(context), LayoutParams(context.dp(32), context.dp(4), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = context.dp(HANDLE - 4) / 2 })
        else addView(title, LayoutParams((screen.widthPixels * 0.5f).toInt(), bar, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        addView(buttons, LayoutParams(-1, bar, Gravity.BOTTOM))
        if (!sheet) addView(arc, LayoutParams(-1, bar))
        showOpening()
    }

    private fun place() {
        val side = (screen.widthPixels * if (fits) BAR else (1 - Engine.VIEW_WIDTH) / 2).toInt()
        val inside = LayoutParams(-1, -1).apply { setMargins(side, head, side, bar) }
        web.layoutParams = if (fullScreen) LayoutParams(-1, -1) else inside
        cover.layoutParams = LayoutParams(inside)
    }

    class BarButton(val label: String, val color: Int, val textColor: Int, val description: String = label, val onClick: () -> Unit)

    /** 底部的按钮。看起来是中间的小胶囊，实际整块底栏平分，都能点 */
    fun setButtons(vararg all: BarButton) {
        buttons.removeAllViews()
        all.forEachIndexed { i, button ->
            val pill = context.pill(button.label, button.color, button.textColor, null)
            val area = FrameLayout(context).apply {
                contentDescription = button.description
                pill.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                val side = when {
                    all.size == 1 || i * 2 == all.size - 1 -> Gravity.CENTER_HORIZONTAL
                    i * 2 < all.size - 1 -> Gravity.END
                    else -> Gravity.START
                }
                addView(pill, LayoutParams(-2, -2, side or Gravity.CENTER_VERTICAL).apply { setMargins(context.dp(3), 0, context.dp(3), context.dp(3)) })
                setOnClickListener { button.onClick() }
            }
            buttons.addView(area, LinearLayout.LayoutParams(0, -1, 1f))
        }
    }

    /** 加载进度，0 到 100；null 表示没有在加载 */
    fun setProgress(percent: Int?) {
        arc.percent = percent
    }

    private var failed = false

    /** 内核冷启动要好几秒，这时没有画面，不说明会像坏了 */
    private fun showOpening() = cover("正在打开…")

    private fun cover(text: String) {
        failed = false
        message.text = text
        actions.removeAllViews()
        cover.visibility = VISIBLE
    }

    /** 盖住网页，直到重新加载。[choices] 是直接能点的处理办法 */
    fun showError(reason: String, vararg choices: Pair<String, () -> Unit>) {
        cover(reason)
        failed = true
        setProgress(null)
        choices.forEachIndexed { i, (label, onClick) ->
            val main = i == 0
            actions.addView(context.pill(label, if (main) Colors.accent else Colors.SURFACE, if (main) Colors.onAccent else Color.WHITE, onClick).apply { minHeight = context.dp(38) })
        }
    }

    fun onPageStarted() {
        // 从正常的网页跳走时，新网页画出来之前留着原来的画面
        if (failed) showOpening()
    }

    fun onPageShown() {
        if (!failed) cover.visibility = GONE
    }

    /** 视频全屏时让网页占满屏幕 */
    fun setFullScreen(on: Boolean) {
        fullScreen = on
        for (view in listOf(title, buttons, arc)) view.visibility = if (on) GONE else VISIBLE
        place()
    }

    fun scrollPage(session: GeckoSession, px: Float) =
        session.panZoomController.scrollBy(ScreenLength.zero(), ScreenLength.fromPixels(px.toDouble()))

    private companion object {
        /** 上下各留出的高度比例 */
        const val BAR = 0.15f

        /** 弹窗把手那一条的高度 */
        const val HANDLE = 16
    }
}

/** 沿着屏幕上边缘的一小段加载进度 */
private class ProgressArc(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = context.dp(2).toFloat()
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    var percent: Int? = null
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val percent = percent ?: return
        val inset = context.dp(3).toFloat()
        // 高度只有上面一条，圆仍按整个屏幕算
        val size = width - inset
        paint.color = 0xFF3A3A40.toInt()
        canvas.drawArc(inset, inset, size, size, -90 - DEGREES / 2, DEGREES, false, paint)
        paint.color = Colors.accent
        canvas.drawArc(inset, inset, size, size, -90 - DEGREES / 2, DEGREES * percent.coerceIn(2, 100) / 100, false, paint)
    }

    private companion object {
        /** 再长就会压到网页的上角 */
        const val DEGREES = 76f
    }
}

/** 弹窗的底色，和腕上阅读里等待时的占位一样，换过来时看不出接缝 */
internal const val SHEET = 0xFF1C1B20.toInt()

internal fun sheetBackground(context: Context) = GradientDrawable().apply {
    val r = context.dp(20).toFloat()
    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
    setColor(SHEET)
}

private fun handle(context: Context) = View(context).apply {
    background = GradientDrawable().apply { cornerRadius = context.dp(2).toFloat(); setColor(0xFF5C5B66.toInt()) }
}

internal fun Context.dp(value: Int) = (value * resources.displayMetrics.density).toInt()

internal fun Context.pill(label: String, color: Int, textColor: Int, onClick: (() -> Unit)?) = TextView(this).apply {
    text = label
    textSize = 13f
    setTextColor(textColor)
    gravity = Gravity.CENTER
    background = GradientDrawable().apply {
        cornerRadius = dp(40).toFloat()
        setColor(color)
    }
    setPadding(dp(14), dp(3), dp(14), dp(3))
    layoutParams = LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(3), dp(2), dp(3), dp(2)) }
    if (onClick != null) setOnClickListener { onClick() }
}

/** 表冠转动要滚动多少像素，不是表冠事件返回 null。有的手表发滚动事件，有的发按键 */
internal object Crown {
    private var rest = 0f

    /** 转一格滚多少，[SPEEDS] 里的一个 */
    var speed = 1f
        private set
    var reversed = false
        private set
    val SPEEDS = listOf(0.5f to "慢", 1f to "标准", 1.8f to "快")
    private val factor get() = if (reversed) -speed else speed

    private fun store(context: Context) = context.getSharedPreferences("look", Context.MODE_PRIVATE)

    fun load(context: Context) {
        speed = store(context).getFloat("crownSpeed", 1f)
        reversed = store(context).getBoolean("crownReversed", false)
    }

    fun choose(context: Context, speed: Float = this.speed, reversed: Boolean = this.reversed) {
        this.speed = speed
        this.reversed = reversed
        store(context).edit().putFloat("crownSpeed", speed).putBoolean("crownReversed", reversed).apply()
    }

    /** 列表只能滚整数个像素。转得慢时一次不到一个，攒着和下一次一起滚 */
    fun whole(px: Float): Int {
        val total = rest + px
        rest = total - total.toInt()
        return total.toInt()
    }

    fun scroll(context: Context, event: MotionEvent): Float? {
        if (event.action != MotionEvent.ACTION_SCROLL) return null
        val scroll = event.getAxisValue(MotionEvent.AXIS_SCROLL).takeIf { it != 0f } ?: event.getAxisValue(MotionEvent.AXIS_VSCROLL)
        return -scroll * ViewConfiguration.get(context).scaledVerticalScrollFactor * factor
    }

    /** 松开按键时返回 0 */
    fun scroll(context: Context, event: KeyEvent): Float? {
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_NAVIGATE_NEXT, KeyEvent.KEYCODE_SYSTEM_NAVIGATION_DOWN -> 1
            KeyEvent.KEYCODE_NAVIGATE_PREVIOUS, KeyEvent.KEYCODE_SYSTEM_NAVIGATION_UP -> -1
            else -> return null
        }
        return if (event.action == KeyEvent.ACTION_DOWN) direction * context.dp(48) * factor else 0f
    }
}
