package com.wristweb

import android.os.Bundle
import android.os.SharedMemory
import android.system.OsConstants

/**
 * 与调用方（见 [Client]）之间的约定。它们的 WebEngine.kt 里各有同样的一份，改动时一起改；
 * 旧的内核配不上新的调用方时，调高那边的 MIN_VERSION。
 */
internal object Protocol {
    /** 请求：在后台打开网页并取回结果 / 显示出来让用户操作 / 取消 */
    const val RENDER = 1
    const val OPEN = 2
    const val CANCEL = 3
    /** 答复 */
    const val RESULT = 10
    /** OPEN 已收到，用附带的 [PAGE] 打开网页 */
    const val READY = 11
    /** [CLEAR_COOKIES] 已经照做，对方不用再提 */
    const val COOKIES_CLEARED = 12

    const val ID = "id"
    const val URL = "url"
    const val HTML = "html"
    const val HEADERS = "headers"
    const val USER_AGENT = "ua"
    /** 答复里空字符串表示没有 Cookie，不填表示没有读到 */
    const val COOKIES = "cookies"
    const val COOKIE_DOMAIN = "cookieDomain"
    /** 字符串列表：对方已经清掉登录的域名，打开网页前这里也要清掉 */
    const val CLEAR_COOKIES = "clearCookies"
    const val JS = "js"
    /** 网页自己的脚本能不能运行，不填是能 */
    const val SCRIPTS = "scripts"
    /** 点「完成」时要不要网页源码，不填是要。取源码要传几份几兆的数据 */
    const val NEED_BODY = "needBody"
    const val DELAY = "delay"
    /** 毫秒。网页过这么久还没加载完就直接执行脚本，不填则一直等到加载完 */
    const val MAX_WAIT = "maxWait"
    const val SOURCE_REGEX = "sourceRegex"
    const val OVERRIDE_REGEX = "overrideRegex"
    const val TITLE = "title"
    /** 从底部弹出，盖住对方页面的一部分，像对话框一样；不填是整屏打开。只看不交回结果 */
    const val SHEET = "sheet"
    const val BODY = "body"
    const val ERROR = "error"
    const val REDIRECTED = "redirected"
    /** PendingIntent，只能用一次 */
    const val PAGE = "page"

    /** 内部使用：[PAGE] 打开的是哪个请求 */
    const val TOKEN = "token"
}

/** 网页源码可能有几兆，超过进程间一次能传的大小，所以放进共享内存。发出去以后要 [closeTexts] */
internal fun Bundle.putText(key: String, text: String?) {
    val bytes = text?.toByteArray() ?: return
    val memory = SharedMemory.create(null, bytes.size + 1)
    putParcelable(key, memory)
    val buffer = memory.mapReadWrite()
    try {
        buffer.put(bytes)
    } finally {
        SharedMemory.unmap(buffer)
    }
    memory.setProtect(OsConstants.PROT_READ)
}

/** 对方收到的是另一份句柄，自己这份不关的话要等垃圾回收 */
@Suppress("DEPRECATION")
internal fun Bundle.closeTexts() = keySet().toList().forEach { (get(it) as? SharedMemory)?.close() }

@Suppress("DEPRECATION")
internal fun Bundle.takeText(key: String): String? {
    classLoader = SharedMemory::class.java.classLoader
    val memory = getParcelable<SharedMemory>(key) ?: return null
    return memory.use {
        val buffer = it.mapReadOnly()
        try {
            String(ByteArray(it.size - 1).also(buffer::get))
        } finally {
            SharedMemory.unmap(buffer)
        }
    }
}
