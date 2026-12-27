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
import com.wristweb.kernel.Engine
import com.wristweb.kernel.main
import org.mozilla.geckoview.WebResponse
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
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
        DownloadService.start(app)
        response.setReadTimeoutMillis(30_000)
        thread(name = "download") {
            val part = File(unfinished(folder(app)), name)
            val error = runCatching {
                val validator = validator(response.uri, response.headers, total)
                receive(job, part, body, resume = validator?.let { tag -> { from -> resume(app, response.uri, tag, from) } })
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

    /**
     * 写到 [part]。中途断了就用 [resume] 从断开的地方接着要，接不上时抛出最初的原因。
     * 连着几次都没有进展才放弃。
     */
    fun receive(job: Job, part: File, first: InputStream, pause: Long = 2000, resume: ((from: Long) -> InputStream)?) {
        var input = first
        var failures = 0
        part.outputStream().use { output ->
            while (true) {
                val before = job.done
                val error = try {
                    input.use { copy(job, it, output) }
                    if (job.total <= 0 || job.done >= job.total) return
                    IOException("网络断了")
                } catch (e: IOException) {
                    e
                }
                if (job.cancelled || resume == null || job.done >= job.total) throw error
                if (job.done > before) failures = 0
                // 重新连接也可能失败，和断开一样算
                while (true) {
                    if (++failures > RETRIES) throw error
                    Thread.sleep(pause * failures)
                    if (job.cancelled) throw IOException("已取消")
                    input = try {
                        resume(job.done)
                    } catch (e: Changed) {
                        throw e
                    } catch (e: IOException) {
                        continue
                    }
                    break
                }
            }
        }
    }

    private fun copy(job: Job, input: InputStream, output: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (job.cancelled) throw IOException("已取消")
            if (n < 0) return
            output.write(buffer, 0, n)
            job.done += n
        }
    }

    /** 服务器上的文件变了，或者它不支持接着下，再试也没有用 */
    class Changed : IOException("网络断了，这个网站不支持接着下载")

    /** 能接着下的文件的版本标识。没有的话接上去的可能是另一个版本，宁可不接 */
    fun validator(url: String, headers: Map<String, String>, total: Long): String? {
        if (total <= 0 || !url.startsWith("http", true) || header(headers, "accept-ranges")?.trim()?.equals("bytes", true) != true) return null
        return header(headers, "etag")?.takeUnless { it.startsWith("W/") } ?: header(headers, "last-modified")
    }

    private fun resume(context: Context, url: String, validator: String, from: Long): InputStream {
        val reply = CompletableFuture<WebResponse>()
        main.post {
            runCatching {
                Engine.fetch(context, url, mapOf("Range" to "bytes=$from-", "If-Range" to validator, "Accept-Encoding" to "identity"))
                    .accept({ if (it == null) reply.completeExceptionally(IOException("没有答复")) else reply.complete(it) }, { reply.completeExceptionally(IOException(it)) })
            }.onFailure { reply.completeExceptionally(IOException(it)) }
        }
        val response = try {
            reply.get(40, TimeUnit.SECONDS)
        } catch (e: Exception) {
            reply.thenAccept { it.body?.close() }
            throw IOException(e)
        }
        val body = response.body
        if (response.statusCode != 206 || body == null || Updater.rangeStart(header(response.headers, "content-range")) != from) {
            body?.close()
            // 服务器暂时出错可以再试
            if (response.statusCode >= 500) throw IOException("服务器返回 ${response.statusCode}")
            throw Changed()
        }
        response.setReadTimeoutMillis(30_000)
        return body
    }

    private const val RETRIES = 5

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
