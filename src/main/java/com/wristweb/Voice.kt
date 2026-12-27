package com.wristweb

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent

/** 语音输入。浏览器自己不录音，交给腕上AI（用它里面设好的识别服务），没装的话找系统自带的 */
internal object Voice {
    private const val AI = "com.wristai"

    private fun intent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH)

    /** 没有能用的返回 null */
    fun find(activity: Activity): Intent? = listOf(intent().setPackage(AI), intent()).firstOrNull { it.resolveActivity(activity.packageManager) != null }

    /** 识别出来的字，去掉句末的标点：搜索和网址里用不到 */
    fun text(result: Intent?): String =
        clean(result?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty())

    fun clean(text: String) = text.trim().trimEnd('。', '，', '.', ',', '！', '？', '!', '?').trim()
}
