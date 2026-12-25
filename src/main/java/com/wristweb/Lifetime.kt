package com.wristweb

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import com.wristweb.kernel.main

/** 内核常驻要占两百多兆内存，没有人用了就整个退出 */
internal object Lifetime {
    private val users = HashSet<Any>()
    private var quit: Runnable? = null

    fun hold(user: Any) {
        users += user
        quit?.let(main::removeCallbacks)
        quit = null
    }

    fun release(context: Context, user: Any, delay: Long = 15_000) {
        if (!users.remove(user) || users.isNotEmpty()) return
        val app = context.applicationContext
        quit = Runnable { exit(app) }.also { main.postDelayed(it, delay) }
    }

    private fun exit(context: Context) {
        // 渲染、崩溃上报等子进程不会跟着主进程退出
        val own = Process.myPid()
        context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
            .map { it.pid }.filter { it != own }.forEach(Process::killProcess)
        Process.killProcess(own)
    }
}
