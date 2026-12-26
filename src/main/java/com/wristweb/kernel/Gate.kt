package com.wristweb.kernel

/**
 * 等一件启动时才做的事。做成之后来的人直接放行；失败或者等得太久，就带着原因放掉正在等的人，之后来的人重新等。
 * 都在主线程使用。
 */
internal class Gate(private val late: String, private val waiting: Replies<String?>) {
    constructor(late: String, timeout: Long) : this(late, Replies(timeout))

    var opened = false
        private set

    /** [onFail] 和 [block] 只会执行其中一个，而且只执行一次 */
    fun pass(onFail: (reason: String) -> Unit, block: () -> Unit) {
        if (opened) return block()
        waiting.add(late) { reason -> if (reason == null) block() else onFail(reason) }
    }

    fun open() {
        opened = true
        waiting.failAll(null)
    }

    fun fail(reason: String) {
        opened = false
        waiting.failAll(reason)
    }

    /** 以后来的人要重新等，已经在等的接着等 */
    fun close() {
        opened = false
    }
}
