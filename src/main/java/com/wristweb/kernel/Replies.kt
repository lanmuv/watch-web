package com.wristweb.kernel

/**
 * 发出去的问题和等着的回调。每个回调只执行一次：收到答复、超时、对方断开，哪个先到算哪个，迟到的答复不理会。
 * 都在主线程使用，[schedule] 过一段时间执行，[cancel] 取消它。
 */
internal class Replies<T>(
    private val timeout: Long,
    private val schedule: (Runnable, Long) -> Unit = { task, delay -> main.postDelayed(task, delay) },
    private val cancel: (Runnable) -> Unit = { main.removeCallbacks(it) },
) {
    private class Waiting<T>(val onReply: (T) -> Unit, val expire: Runnable?)

    private val waiting = HashMap<Int, Waiting<T>>()
    private var nextId = 0

    /** 返回编号。[timeout] 为 0 时一直等 */
    fun add(late: T, timeout: Long = this.timeout, onReply: (T) -> Unit): Int {
        val id = ++nextId
        val expire = if (timeout > 0) Runnable { answer(id, late) } else null
        waiting[id] = Waiting(onReply, expire)
        if (expire != null) schedule(expire, timeout)
        return id
    }

    fun answer(id: Int, reply: T) {
        val target = waiting.remove(id) ?: return
        target.expire?.let(cancel)
        target.onReply(reply)
    }

    fun failAll(reply: T) = waiting.keys.toList().forEach { answer(it, reply) }

    /** 不再需要答复 */
    fun clear() {
        waiting.values.forEach { it.expire?.let(cancel) }
        waiting.clear()
    }
}
