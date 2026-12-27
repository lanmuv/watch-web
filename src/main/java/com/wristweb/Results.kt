package com.wristweb

import android.app.Activity
import android.content.Intent

/** 打开别的应用的页面并等它的结果，网页选文件和语音输入都用它 */
internal class Results(private val activity: Activity) {
    private val waiting = HashMap<Int, (Intent?) -> Unit>()
    private var next = 100

    /** 打不开时返回 false。[onDone] 收到的是 null 表示用户取消了 */
    @Suppress("DEPRECATION")
    fun start(intent: Intent, onDone: (Intent?) -> Unit): Boolean {
        val code = next++
        waiting[code] = onDone
        val opened = runCatching { activity.startActivityForResult(intent, code) }.isSuccess
        if (!opened) waiting -= code
        return opened
    }

    fun deliver(code: Int, result: Int, data: Intent?) {
        waiting.remove(code)?.invoke(data.takeIf { result == Activity.RESULT_OK })
    }
}
