package com.wristweb

import android.content.Context

/** 界面配色，浏览器和给别的应用显示的网页共用 */
internal object Colors {
    /** [button] 上面放白字，[accent] 上面放 [onAccent] */
    class Theme(val name: String, val accent: Int, val onAccent: Int, val button: Int)

    val THEMES = listOf(
        Theme("薰衣草", 0xFFB0BCF2.toInt(), 0xFF17264F.toInt(), 0xFF3F4F7F.toInt()),
        Theme("暖橙", 0xFFFFB27A.toInt(), 0xFF3A1E05.toInt(), 0xFF6B4424.toInt()),
        Theme("薄荷", 0xFF9BD9B8.toInt(), 0xFF0B3321.toInt(), 0xFF2C5A45.toInt()),
        Theme("樱粉", 0xFFF4B3C8.toInt(), 0xFF431424.toInt(), 0xFF6E3C4E.toInt()),
        Theme("天蓝", 0xFF9CCBF5.toInt(), 0xFF06304F.toInt(), 0xFF2C5475.toInt()),
        // 和腕上阅读的蓝色强调色一样
        Theme("晴蓝", 0xFF8AB8FF.toInt(), 0xFF0A2550.toInt(), 0xFF2B4C86.toInt()),
    )
    const val SURFACE = 0xFF25242B.toInt()
    const val DIM = 0xFFA3A2AD.toInt()

    var theme = THEMES[0]
        private set
    val accent get() = theme.accent
    val onAccent get() = theme.onAccent

    private fun store(context: Context) = context.getSharedPreferences("look", Context.MODE_PRIVATE)

    fun load(context: Context) {
        val name = store(context).getString("theme", null)
        theme = THEMES.find { it.name == name } ?: THEMES[0]
    }

    fun choose(context: Context, choice: Theme) {
        theme = choice
        store(context).edit().putString("theme", choice.name).apply()
    }
}
