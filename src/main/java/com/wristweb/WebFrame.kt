package com.wristweb

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Color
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
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.ScreenLength

internal object Colors {
    const val ACCENT = 0xFFFFB27A.toInt()
    const val SURFACE = 0xFF1E1B18.toInt()
    const val DIM = 0xFFA39C94.toInt()
}

/** 圆屏上的网页画面：网页放在圆里能完整看到的矩形区域，上面是标题，下面是按钮 */
@SuppressLint("ViewConstructor")
internal class WebFrame(context: Context) : FrameLayout(context) {

    private val screen = resources.displayMetrics
    private val bar = (screen.heightPixels * BAR).toInt()
    private val side = (screen.widthPixels * (1 - Engine.VIEW_WIDTH) / 2).toInt()

    val web = GeckoView(context).apply { coverUntilFirstPaint(Color.BLACK) }
    private val message = TextView(context).apply {
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.BLACK)
    }
    val title = TextView(context).apply {
        textSize = 12f
        setTextColor(Colors.DIM)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    val buttons = LinearLayout(context).apply { gravity = Gravity.CENTER }

    init {
        setBackgroundColor(Color.BLACK)
        for (content in listOf(web, message)) addView(content, LayoutParams(-1, -1).apply { setMargins(side, bar, side, bar) })
        addView(title, LayoutParams((screen.widthPixels * 0.5f).toInt(), bar, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        addView(buttons, LayoutParams(-1, bar, Gravity.BOTTOM))
        showOpening()
    }

    private var failed = false

    /** 内核冷启动要好几秒，这时没有画面，不说明会像坏了 */
    private fun showOpening() {
        failed = false
        message.text = "正在打开…"
        message.visibility = VISIBLE
    }

    /** 盖住网页，直到重新加载 */
    fun showError(reason: String) {
        failed = true
        message.text = reason
        message.visibility = VISIBLE
    }

    fun onPageStarted() {
        // 从正常的网页跳走时，新网页画出来之前留着原来的画面
        if (failed) showOpening()
    }

    fun onPageShown() {
        if (!failed) message.visibility = GONE
    }

    /** 视频全屏时让网页占满屏幕 */
    fun setFullScreen(on: Boolean) {
        title.visibility = if (on) GONE else VISIBLE
        buttons.visibility = if (on) GONE else VISIBLE
        web.layoutParams = LayoutParams(-1, -1).apply { if (!on) setMargins(side, bar, side, bar) }
    }

    fun scrollPage(session: GeckoSession, px: Float) =
        session.panZoomController.scrollBy(ScreenLength.zero(), ScreenLength.fromPixels(px.toDouble()))

    private companion object {
        /** 上下各留出的高度比例 */
        const val BAR = 0.15f
    }
}

internal fun Context.dp(value: Int) = (value * resources.displayMetrics.density).toInt()

internal fun Context.pill(label: String, color: Int, textColor: Int, onClick: () -> Unit) = TextView(this).apply {
    text = label
    textSize = 13f
    setTextColor(textColor)
    gravity = Gravity.CENTER
    background = GradientDrawable().apply {
        cornerRadius = dp(40).toFloat()
        setColor(color)
    }
    setPadding(dp(14), dp(3), dp(14), dp(3))
    layoutParams = LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(3), 0, dp(3), dp(3)) }
    setOnClickListener { onClick() }
}

/** 表冠转动要滚动多少像素，不是表冠事件返回 null。有的手表发滚动事件，有的发按键 */
internal object Crown {
    fun scroll(context: Context, event: MotionEvent): Float? {
        if (event.action != MotionEvent.ACTION_SCROLL) return null
        val scroll = event.getAxisValue(MotionEvent.AXIS_SCROLL).takeIf { it != 0f } ?: event.getAxisValue(MotionEvent.AXIS_VSCROLL)
        return -scroll * ViewConfiguration.get(context).scaledVerticalScrollFactor
    }

    /** 松开按键时返回 0 */
    fun scroll(context: Context, event: KeyEvent): Float? {
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_NAVIGATE_NEXT, KeyEvent.KEYCODE_SYSTEM_NAVIGATION_DOWN -> 1
            KeyEvent.KEYCODE_NAVIGATE_PREVIOUS, KeyEvent.KEYCODE_SYSTEM_NAVIGATION_UP -> -1
            else -> return null
        }
        return if (event.action == KeyEvent.ACTION_DOWN) direction * context.dp(48).toFloat() else 0f
    }
}

/** 网页的提示、确认和下拉选择，用系统对话框显示 */
internal class Prompts(private val activity: Activity) : GeckoSession.PromptDelegate {
    private fun <T : GeckoSession.PromptDelegate.BasePrompt> show(
        prompt: T,
        build: android.app.AlertDialog.Builder.(GeckoResult<GeckoSession.PromptDelegate.PromptResponse>) -> Unit,
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        android.app.AlertDialog.Builder(activity)
            .setTitle(prompt.title)
            .apply { build(result) }
            .setOnDismissListener { if (!prompt.isComplete) result.complete(prompt.dismiss()) }
            .show()
        return result
    }

    override fun onAlertPrompt(session: GeckoSession, prompt: GeckoSession.PromptDelegate.AlertPrompt) =
        show(prompt) { setMessage(prompt.message).setPositiveButton("知道了", null) }

    override fun onButtonPrompt(session: GeckoSession, prompt: GeckoSession.PromptDelegate.ButtonPrompt) =
        show(prompt) { result ->
            setMessage(prompt.message)
            setPositiveButton("确定") { _, _ -> result.complete(prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.POSITIVE)) }
            setNegativeButton("取消") { _, _ -> result.complete(prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.NEGATIVE)) }
        }

    override fun onTextPrompt(session: GeckoSession, prompt: GeckoSession.PromptDelegate.TextPrompt) =
        show(prompt) { result ->
            val input = android.widget.EditText(activity).apply { setText(prompt.defaultValue) }
            setMessage(prompt.message)
            setView(input as View)
            setPositiveButton("确定") { _, _ -> result.complete(prompt.confirm(input.text.toString())) }
        }

    override fun onChoicePrompt(session: GeckoSession, prompt: GeckoSession.PromptDelegate.ChoicePrompt) =
        show(prompt) { result ->
            // 分组下拉框的选项在里面一层
            val choices = prompt.choices.flatMap { it.items?.toList() ?: listOf(it) }.filterNot { it.disabled || it.separator }
            val labels = choices.map { it.label }.toTypedArray()
            if (prompt.type == GeckoSession.PromptDelegate.ChoicePrompt.Type.MULTIPLE) {
                val picked = choices.map { it.selected }.toBooleanArray()
                setMultiChoiceItems(labels, picked) { _, i, on -> picked[i] = on }
                setPositiveButton("确定") { _, _ -> result.complete(prompt.confirm(choices.filterIndexed { i, _ -> picked[i] }.toTypedArray())) }
            } else {
                setSingleChoiceItems(labels, choices.indexOfFirst { it.selected }) { dialog, i ->
                    result.complete(prompt.confirm(choices[i]))
                    dialog.dismiss()
                }
            }
        }
}
