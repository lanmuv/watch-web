package com.wristweb.browser

import android.content.Context
import android.os.Build
import com.wristweb.Lifetime
import com.wristweb.kernel.main
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

/** 更新浏览器自己。安装包约 90 MB，断了接着下；系统安装时会核对签名和现在的一样 */
internal object Updater {
    private const val BASE = "https://mumu.cn-nb2.rains3.com/wristweb/"

    class Release(val code: Long, val name: String, val notes: String, val apk: String, val sha256: String, val size: Long)

    /** 正在下载时的百分比 */
    @Volatile var progress: Int? = null
        private set

    fun version(context: Context): Pair<Long, String> =
        context.packageManager.getPackageInfo(context.packageName, 0).let { it.longVersionCode to it.versionName.orEmpty() }

    fun parse(json: String, abis: List<String>): Release {
        val root = JSONObject(json)
        val files = root.getJSONObject("files")
        val file = files.getJSONObject(abis.firstOrNull(files::has) ?: throw IOException("没有适合这块手表的安装包"))
        val apk = file.getString("apk")
        require(Regex("[\\w.-]+\\.apk").matches(apk)) { "安装包名字不对" }
        return Release(root.getLong("versionCode"), root.getString("versionName"), root.optString("notes"), apk, file.getString("sha256"), file.getLong("size"))
    }

    fun check(onResult: (Result<Release>) -> Unit) = background(onResult) {
        connect(BASE + "web.json").run { inputStream.use { it.reader().readText() } }.let { parse(it, Build.SUPPORTED_ABIS.toList()) }
    }

    fun download(context: Context, release: Release, onResult: (Result<File>) -> Unit) {
        if (progress != null) return
        progress = 0
        val folder = File(context.cacheDir, "update").apply { mkdirs() }
        val file = File(folder, release.apk)
        val part = File(folder, "${release.sha256}.part")
        folder.listFiles().orEmpty().filter { it != file && it != part }.forEach { it.delete() }
        val app = context.applicationContext
        Lifetime.hold(this)
        background<File>({ progress = null; Lifetime.release(app, this); onResult(it) }) {
            if (file.exists() && digest(file) == release.sha256) return@background file
            var failures = 0
            while (part.length() < release.size) {
                val before = part.length()
                try {
                    fetch(release, part)
                } catch (e: IOException) {
                    // 有进展就一直续传，连着几次一点没下到才放弃
                    failures = if (part.length() > before) 0 else failures + 1
                    if (failures >= 4) throw e
                    Thread.sleep(2000)
                }
            }
            if (digest(part) != release.sha256) {
                part.delete()
                throw IOException("安装包校验不对，已删除，请重新下载")
            }
            if (!part.renameTo(file)) throw IOException("存不下来")
            file
        }
    }

    private fun fetch(release: Release, part: File) {
        val connection = connect(BASE + release.apk, from = part.length())
        // 服务器不支持续传时会从头给
        val append = connection.responseCode == HttpURLConnection.HTTP_PARTIAL
        connection.inputStream.use { input ->
            java.io.FileOutputStream(part, append).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    output.write(buffer, 0, n)
                    progress = (part.length() * 100 / release.size).toInt()
                }
            }
        }
    }

    private fun connect(url: String, from: Long = 0) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 15_000
        if (from > 0) setRequestProperty("Range", "bytes=$from-")
        if (responseCode !in 200..299) throw IOException("服务器返回 $responseCode")
    }

    private fun digest(file: File): String {
        val sha = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                sha.update(buffer, 0, n)
            }
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }

    private fun <T> background(onResult: (Result<T>) -> Unit, work: () -> T) {
        thread(name = "update") {
            val result = runCatching(work)
            main.post { onResult(result) }
        }
    }
}
