package com.wristweb

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 输入一行文字。有的手表系统键盘全屏盖住，确认键还在圆外，所以收起键盘后这一页仍有居中的确认键，
 * 另外可以粘贴，或者改用自带的英文键盘。
 */
@SuppressLint("ViewConstructor")
internal class InputPage(
    context: Context,
    title: String,
    initial: String,
    private val action: String,
    /** 输入的是网址：粘贴后直接打开，键盘上有网址常用的字 */
    private val address: Boolean = false,
    /** 空着也能提交 */
    private val allowEmpty: Boolean = false,
    /** 说明文字 */
    message: String? = null,
    /** 文字变了以后，在下面补上候选项 */
    private val suggest: (RoundList.(text: String) -> Unit)? = null,
    /** 不为空时有「语音输入」，说完用 [insert] 填进来 */
    onVoice: ((InputPage) -> Unit)? = null,
    private val onCancel: () -> Unit,
    private val onDone: (String) -> Unit,
) : FrameLayout(context), Scrollable {

    private val input = EditText(context)
    private val list = RoundList(context, onCancel)
    private var keyboard: KeyboardPage? = null
    private var fixed = 0

    init {
        setBackgroundColor(Color.BLACK)
        addView(list, LayoutParams(-1, -1))
        input.apply {
            setText(initial)
            hint = title
            textSize = 15f
            setTextColor(Color.WHITE)
            setHintTextColor(Colors.DIM)
            gravity = Gravity.CENTER
            maxLines = 3
            background = GradientDrawable().apply { cornerRadius = dp(26).toFloat(); setColor(Colors.SURFACE) }
            setPadding(dp(16), dp(12), dp(16), dp(12))
            inputType = InputType.TYPE_CLASS_TEXT or if (address) InputType.TYPE_TEXT_VARIATION_URI else 0
            imeOptions = EditorInfo.IME_ACTION_GO
            setSelectAllOnFocus(true)
            setOnEditorActionListener { _, id, event ->
                // 有的输入法发「前往」，有的发回车键（按下和松开各一次）
                val go = id == EditorInfo.IME_ACTION_GO || event?.action == KeyEvent.ACTION_DOWN
                if (go) submit()
                go
            }
        }
        list.title(title)
        if (!message.isNullOrBlank()) list.note(message)
        list.view(input)
        list.view(
            LinearLayout(context).apply {
                gravity = Gravity.CENTER
                addView(button("取消", Colors.SURFACE, Color.WHITE, onCancel))
                addView(button(action, Colors.accent, Colors.onAccent, ::submit))
            },
        )
        list.item(if (address) "粘贴并打开" else "粘贴", icon = R.drawable.ic_content_paste, onClick = ::paste)
        if (onVoice != null) list.item("语音输入", icon = R.drawable.ic_mic) { hideKeyboard(); onVoice(this) }
        list.item("用自带的英文键盘", icon = R.drawable.ic_keyboard, onClick = ::openKeyboard)
        fixed = list.count
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable) = showSuggestions(s.toString())
        })
    }

    private fun dp(value: Int) = context.dp(value)

    private fun button(label: String, color: Int, textColor: Int, onClick: () -> Unit) = context.pill(label, color, textColor, onClick).apply {
        minHeight = dp(40)
        minWidth = dp(76)
    }

    private fun showSuggestions(text: String) {
        val suggest = suggest ?: return
        list.trimTo(fixed)
        list.suggest(text)
    }

    private fun submit() {
        val text = input.text.toString()
        if (text.isBlank() && !allowEmpty) return
        hideKeyboard()
        onDone(text)
    }

    /** 只在用户点的时候读剪贴板 */
    private fun paste() {
        val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return Toast.makeText(context, "剪贴板是空的", Toast.LENGTH_SHORT).show()
        if (address) input.setText(text) else input.text.replace(input.selectionStart.coerceAtLeast(0), input.selectionEnd.coerceAtLeast(0), text)
        if (address) submit()
    }

    /** 换成说的话，不直接提交：识别可能有错 */
    fun insert(text: String) {
        if (text.isEmpty()) return
        input.setText(text)
        input.setSelection(input.length())
    }

    private fun openKeyboard() {
        hideKeyboard()
        val page = KeyboardPage(context, input.text.toString(), address, action, onClose = ::closeKeyboard) { text ->
            input.setText(text)
            submit()
        }
        keyboard = page
        addView(page, LayoutParams(-1, -1))
    }

    private fun closeKeyboard(text: String) {
        keyboard?.let(::removeView)
        keyboard = null
        input.setText(text)
        input.setSelection(input.length())
    }

    /** 自带键盘开着时先收起它。返回 false 表示没有开着 */
    fun closeKeyboard(): Boolean {
        val page = keyboard ?: return false
        closeKeyboard(page.text)
        return true
    }

    private fun hideKeyboard() = context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        input.requestFocus()
        // 弹窗里的窗口要过一会儿才拿到焦点，之前唤不起键盘
        postDelayed({
            if (isAttachedToWindow && keyboard == null) context.getSystemService(InputMethodManager::class.java).showSoftInput(input, 0)
        }, 200)
    }

    override fun scrollBy(px: Int) {
        if (keyboard == null) list.scrollBy(px)
    }
}

/** 自带的英文键盘：每一行按所在高度的弦长排，不会被圆边挡住 */
@SuppressLint("ViewConstructor")
private class KeyboardPage(
    context: Context,
    initial: String,
    private val address: Boolean,
    private val action: String,
    private val onClose: (String) -> Unit,
    private val onDone: (String) -> Unit,
) : FrameLayout(context) {

    var text = initial
        private set(value) {
            field = value
            show()
        }

    private enum class Mode { LOWER, UPPER, SYMBOLS }
    private var mode = Mode.LOWER

    private val size = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
    private val preview = TextView(context).apply {
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        // 网址长时看得到正在输入的末尾
        ellipsize = TextUtils.TruncateAt.START
        isSingleLine = true
        background = shape(Colors.SURFACE, 12)
        setPadding(context.dp(8), 0, context.dp(8), 0)
    }
    private val keys = FrameLayout(context)

    init {
        setBackgroundColor(Color.BLACK)
        isClickable = true
        val top = size * 0.11f
        addView(preview, LayoutParams(chord(top).toInt(), (size * 0.13f).toInt(), Gravity.CENTER_HORIZONTAL).apply { topMargin = top.toInt() })
        addView(keys, LayoutParams(-1, -1))
        show()
        build()
    }

    private fun show() {
        preview.text = if (text.isEmpty()) "输入网址或文字" else "$text▏"
    }

    private fun shape(color: Int, corner: Int) = GradientDrawable().apply { cornerRadius = context.dp(corner).toFloat(); setColor(color) }

    /** 离顶部 [y] 处能用的宽度 */
    private fun chord(y: Float): Float {
        val r = size / 2f
        val away = abs(y - r)
        return 2 * sqrt((r * r - away * away).coerceAtLeast(0f)) * 0.92f
    }

    private class Key(val label: String, val weight: Float = 1f, val color: Int = Colors.SURFACE, val name: String = label, val long: (() -> Unit)? = null, val tap: () -> Unit)

    private fun letters(line: String) = line.map { c ->
        Key(c.toString()) {
            text += c
            if (mode == Mode.UPPER) switchTo(Mode.LOWER)
        }
    }

    private fun insert(label: String, value: String = label, weight: Float = 1f, name: String = label) = Key(label, weight, DARK, name) { text += value }

    private fun switchTo(next: Mode) {
        mode = next
        build()
    }

    private fun build() {
        keys.removeAllViews()
        val lines = when (mode) {
            Mode.LOWER -> listOf("1234567890", "qwertyuiop", "asdfghjkl", "zxcvbnm")
            Mode.UPPER -> listOf("1234567890", "QWERTYUIOP", "ASDFGHJKL", "ZXCVBNM")
            Mode.SYMBOLS -> listOf("1234567890", "!@#$%^&*()", "~+=[]{}|\\", ";'\"<>?,")
        }
        val shift = Key("⇧", 1.4f, if (mode == Mode.UPPER) Colors.accent else DARK, "大写") { switchTo(if (mode == Mode.UPPER) Mode.LOWER else Mode.UPPER) }
        val delete = Key("⌫", 1.4f, DARK, "删除", long = { text = "" }) { text = text.dropLast(1) }
        val symbols = Key(if (mode == Mode.SYMBOLS) "abc" else "#+=", 1.4f, DARK, "切换符号") { switchTo(if (mode == Mode.SYMBOLS) Mode.LOWER else Mode.SYMBOLS) }
        val extra = if (address) listOf(insert("www.", weight = 1.5f), insert(".com", weight = 1.5f)) else listOf(insert("空格", " ", 2f))
        val rows = listOf(
            letters(lines[0]),
            letters(lines[1]),
            letters(lines[2]),
            listOf(shift) + letters(lines[3]) + delete,
            listOf(symbols) + ".-_/:".map { insert(it.toString()) } + extra,
            listOf(
                Key("收起", 1f, DARK) { onClose(text) },
                Key(action, 1.2f, Colors.accent) { if (text.isNotBlank()) onDone(text) },
            ),
        )
        val height = size * 0.105f
        rows.forEachIndexed { i, row ->
            val top = size * 0.26f + height * i
            // 取离圆心更远的那条边，整行都在圆内
            val width = chord(if (top + height / 2 > size / 2f) top + height else top)
            val line = LinearLayout(context)
            row.forEach { line.addView(cell(it), LinearLayout.LayoutParams(0, -1, it.weight).apply { setMargins(1, 2, 1, 2) }) }
            keys.addView(line, LayoutParams(width.toInt(), height.toInt(), Gravity.CENTER_HORIZONTAL).apply { topMargin = top.toInt() })
        }
    }

    private fun cell(key: Key): View = TextView(context).apply {
        text = key.label
        contentDescription = key.name
        gravity = Gravity.CENTER
        textSize = if (key.label.length > 1) 11f else 14f
        maxLines = 1
        setTextColor(if (key.color == Colors.accent) Colors.onAccent else Color.WHITE)
        background = shape(key.color, 6)
        setOnClickListener { key.tap() }
        key.long?.let { action -> setOnLongClickListener { action(); true } }
    }

    private companion object {
        const val DARK = 0xFF3A3942.toInt()
    }
}
