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

    const val ID = "id"
    const val URL = "url"
    const val HTML = "html"
    const val HEADERS = "headers"
    const val USER_AGENT = "ua"
    const val COOKIES = "cookies"
    const val COOKIE_DOMAIN = "cookieDomain"
    const val JS = "js"
    const val DELAY = "delay"
    /** 毫秒。网页过这么久还没加载完就直接执行脚本，不填则一直等到加载完 */
    const val MAX_WAIT = "maxWait"
    const val SOURCE_REGEX = "sourceRegex"
    const val OVERRIDE_REGEX = "overrideRegex"
    const val TITLE = "title"
    const val BODY = "body"
    const val ERROR = "error"
    const val REDIRECTED = "redirected"
    /** PendingIntent，只能用一次 */
    const val PAGE = "page"

    /** 内部使用：[PAGE] 打开的是哪个请求 */
    const val TOKEN = "token"
}

/** 网页源码可能有几兆，超过进程间一次能传的大小，所以放进共享内存 */
internal fun Bundle.putText(key: String, text: String?) {
    val bytes = text?.toByteArray() ?: return
    val memory = SharedMemory.create(null, bytes.size + 1)
    val buffer = memory.mapReadWrite()
    buffer.put(bytes)
    SharedMemory.unmap(buffer)
    memory.setProtect(OsConstants.PROT_READ)
    putParcelable(key, memory)
}

@Suppress("DEPRECATION")
internal fun Bundle.takeText(key: String): String? {
    classLoader = SharedMemory::class.java.classLoader
    val memory = getParcelable<SharedMemory>(key) ?: return null
    return memory.use {
        val buffer = it.mapReadOnly()
        val bytes = ByteArray(it.size - 1)
        buffer.get(bytes)
        SharedMemory.unmap(buffer)
        String(bytes)
    }
}
