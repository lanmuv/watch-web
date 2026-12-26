package com.wristweb.browser

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.wristweb.Lifetime
import com.wristweb.kernel.main
import org.mozilla.geckoview.WebResponse
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** 网页里下载的文件，放在应用自己的下载目录 */
internal object Downloads {

    class Job(val name: String, val total: Long) {
        @Volatile var done = 0L
        @Volatile var cancelled = false
        val progress get() = if (total > 0) "${done * 100 / total}% · ${size(total)}" else size(done)
    }

    /** 正在下载的 */
    val running = CopyOnWriteArrayList<Job>()

    private fun folder(context: Context) =
        (context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(context.filesDir, "Download")).apply { mkdirs() }

    /** 没下完的放在旁边另一个文件夹：网站给的文件名什么样都有，不能靠名字分辨下没下完 */
    private fun unfinished(folder: File) = File(folder.parentFile, "downloading").apply { mkdirs() }

    fun files(context: Context) = files(folder(context))

    fun files(folder: File) = folder.listFiles { f -> f.isFile }.orEmpty().sortedByDescending { it.lastModified() }

    /** 上次没下完就退出时留下的 */
    fun cleanUp(context: Context) {
        if (running.isEmpty()) cleanUp(folder(context))
    }

    fun cleanUp(folder: File) = unfinished(folder).listFiles().orEmpty().forEach { it.delete() }

    fun length(response: WebResponse) = header(response.headers, "content-length")?.toLongOrNull() ?: -1

    /** [onDone] 在主线程调用，参数是出错原因，成功时为 null */
    fun start(context: Context, response: WebResponse, onDone: (name: String, error: String?) -> Unit) {
        val app = context.applicationContext
        val body = response.body ?: return onDone("", "服务器没有给出内容")
        val name = free(folder(app), fileName(response.uri, response.headers), running.map { it.name })
        // 内容压缩过时，声明的长度是压缩后的，对不上
        val total = if (header(response.headers, "content-encoding") == null) length(response) else -1
        val job = Job(name, total)
        running += job
        Lifetime.hold(job)
        response.setReadTimeoutMillis(30_000)
        thread(name = "download") {
            val part = File(unfinished(folder(app)), name)
            val error = runCatching {
                body.use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (job.cancelled) throw IOException("已取消")
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            job.done += n
                        }
                    }
                }
                if (total > 0 && job.done < total) throw IOException("网络断了")
                if (!part.renameTo(File(folder(app), name))) throw IOException("存不下来")
            }.exceptionOrNull()
            if (error != null) part.delete()
            main.post {
                running -= job
                Lifetime.release(app, job)
                onDone(name, error?.let { it.message ?: "下载失败" })
            }
        }
    }

    private fun header(headers: Map<String, String>, name: String) = headers.entries.find { it.key.equals(name, true) }?.value

    /** 服务器给的名字优先，其次是网址的最后一段。名字是网站给的，去掉路径和不能用的字符 */
    fun fileName(url: String, headers: Map<String, String>): String {
        val disposition = header(headers, "content-disposition").orEmpty()
        val encoded = Regex("filename\\*\\s*=\\s*([^']*)'[^']*'([^;]+)", RegexOption.IGNORE_CASE).find(disposition)
            ?.let { m -> runCatching { URLDecoder.decode(m.groupValues[2].trim().replace("+", "%2B"), m.groupValues[1].ifEmpty { "UTF-8" }) }.getOrNull() }
        val plain = Regex("filename\\s*=\\s*(\"([^\"]*)\"|[^;]+)", RegexOption.IGNORE_CASE).find(disposition)
            ?.let { it.groupValues[2].ifEmpty { it.groupValues[1].trim() } }
        val last = url.takeUnless { it.startsWith("data:") || it.startsWith("blob:") }.orEmpty()
            .substringBefore('#').substringBefore('?').substringAfter("://").substringAfter('/', "").substringAfterLast('/')
            .let { runCatching { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrDefault(it) }
        val name = listOfNotNull(encoded, plain, last).map(::clean).firstOrNull { it.isNotEmpty() } ?: "下载"
        if (name.substringAfterLast('.', "").length in 1..5) return name
        val type = header(headers, "content-type").orEmpty().substringBefore(';').trim().lowercase()
        return EXTENSIONS[type]?.let { "$name.$it" } ?: name
    }

    private fun clean(name: String) =
        name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\u0000-\\u001f:*?\"<>|]"), "_").trim().trimStart('.').takeLast(100)

    /** 重名时加上序号 */
    private fun free(folder: File, name: String, taken: List<String>): String {
        val stem = name.substringBeforeLast('.', name)
        val extension = name.removePrefix(stem)
        return generateSequence(0) { it + 1 }.map { if (it == 0) name else "$stem ($it)$extension" }
            .first { it !in taken && !File(folder, it).exists() }
    }

    fun size(bytes: Long) = when {
        bytes >= 1 shl 20 -> "%.1f MB".format(bytes / 1048576.0)
        else -> "${(bytes + 1023) / 1024} KB"
    }

    fun mime(file: File) = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"

    /** 交给别的应用打开，没有能打开的返回 false */
    fun openWith(activity: Activity, file: File) = runCatching {
        activity.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(FileProvider.getUriForFile(activity, "${activity.packageName}.files", file), mime(file))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
        )
    }.isSuccess

    /** 调起系统安装器。没有「安装未知应用」权限时先去授权页并返回 false；有的手表没有这一页，直接交给安装器 */
    fun install(activity: Activity, file: File): Boolean {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            val page = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            if (runCatching { activity.startActivity(page) }.isSuccess) return false
        }
        return openWith(activity, file)
    }

    private val EXTENSIONS = mapOf(
        "application/pdf" to "pdf", "application/zip" to "zip", "application/vnd.android.package-archive" to "apk",
        "image/jpeg" to "jpg", "image/png" to "png", "image/webp" to "webp", "image/gif" to "gif",
        "audio/mpeg" to "mp3", "video/mp4" to "mp4", "text/plain" to "txt", "application/json" to "json",
    )
}
