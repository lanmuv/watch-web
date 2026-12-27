package com.wristweb.browser

import android.content.Context
import android.os.Build
import com.wristweb.Lifetime
import com.wristweb.kernel.main
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

/** 更新浏览器自己。先从 GitHub Release 取，取不到再用对象存储（流量有限，只作备用），两边是同一个文件。安装包约 90 MB，断了接着下；系统安装时会核对签名和现在的一样 */
internal object Updater {
    private const val GITHUB = "https://github.com/lanmuv/watch-web/releases"
    private const val BACKUP = "https://mumu.cn-nb2.rains3.com/wristweb/"

    fun manifestUrls() = listOf("$GITHUB/latest/download/web.json", BACKUP + "web.json")

    fun apkUrls(release: Release) = listOf("$GITHUB/download/v${release.name}/${release.apk}", BACKUP + release.apk)

    class Release(val code: Long, val name: String, val notes: String, val apk: String, val sha256: String, val size: Long)

    class Progress(val done: Long, val total: Long) {
        override fun toString() = "${done * 100 / total}% · ${Downloads.size(done)} / ${Downloads.size(total)}"
    }

    /** 没有在下载时是 null */
    @Volatile var progress: Progress? = null
        private set

    /** 防止错误的清单把手表存储写满 */
    private const val MAX_SIZE = 200L shl 20

    fun version(context: Context): Pair<Long, String> =
        context.packageManager.getPackageInfo(context.packageName, 0).let { it.longVersionCode to it.versionName.orEmpty() }

    fun parse(json: String, abis: List<String>): Release {
        val root = JSONObject(json)
        val files = root.getJSONObject("files")
        val file = files.getJSONObject(abis.firstOrNull(files::has) ?: throw IOException("没有适合这块手表的安装包"))
        val apk = file.getString("apk")
        require(Regex("[\\w.-]+\\.apk").matches(apk)) { "安装包名字不对" }
        val sha256 = file.getString("sha256").lowercase()
        require(Regex("[0-9a-f]{64}").matches(sha256)) { "更新信息里的校验值不对" }
        val size = file.getLong("size")
        require(size in 1..MAX_SIZE) { "更新信息里的安装包大小不对" }
        return Release(root.getLong("versionCode"), root.getString("versionName"), root.optString("notes"), apk, sha256, size)
    }

    fun check(onResult: (Result<Release>) -> Unit) = background(onResult) {
        firstWorking(manifestUrls()) { url ->
            // 内容不对（比如网络登录页）也换下一个
            parse(connect(url).inputStream.use { it.reader().readText() }, Build.SUPPORTED_ABIS.toList())
        }
    }

    /** 自动检查：每天最多一次。手表的时间被往回调过时 [last] 会在将来，也要查 */
    fun dueForCheck(last: Long, now: Long) = now - last !in 0 until 86_400_000L

    fun download(context: Context, release: Release, onResult: (Result<File>) -> Unit) {
        if (progress != null) return
        progress = Progress(0, release.size)
        val folder = File(context.cacheDir, "update").apply { mkdirs() }
        val file = File(folder, release.apk)
        val part = File(folder, "${release.sha256}.part")
        folder.listFiles().orEmpty().filter { it != file && it != part }.forEach { it.delete() }
        val app = context.applicationContext
        Lifetime.hold(this)
        DownloadService.start(app)
        background<File>({ progress = null; Lifetime.release(app, this); onResult(it) }) {
            if (file.exists() && digest(file) == release.sha256) return@background file
            shortage(release.size, part.length(), folder.usableSpace)?.let { throw IOException(it) }
            val urls = apkUrls(release)
            firstWorking(urls) { url ->
                // 后面还有备用地址时早一点放弃
                fetchAll(part, release.size, { progress = Progress(it, release.size) }, tries = if (url == urls.last()) 4 else 2) { from -> open(url, from) }
            }
            if (digest(part) != release.sha256) {
                part.delete()
                throw IOException("安装包校验不对，已删除，请重新下载")
            }
            if (!part.renameTo(file)) throw IOException("存不下来")
            file
        }
    }

    /** 依次试每个地址，返回第一个成功的结果；都不行时抛出最后一个错误 */
    fun <T> firstWorking(urls: List<String>, block: (String) -> T): T {
        for (url in urls.dropLast(1)) runCatching { block(url) }.onSuccess { return it }
        return block(urls.last())
    }

    /** 空间不够时的说明，够用返回 null。安装时系统还要复制一份并解开，所以要留出几倍的地方 */
    fun shortage(size: Long, done: Long, free: Long): String? {
        val need = size * 4 - done - free
        return if (need > 0) "手表空间不够，还差 ${Downloads.size(need)}" else null
    }

    /** 服务器给的一段内容。[start] 是它从文件的哪里开始 */
    class Piece(val start: Long, val input: InputStream)

    /** 比声明的还长，重试也不会对 */
    class TooLong : Exception("安装包比声明的大，已停止下载")

    /**
     * 下载到 [part] 有 [size] 那么长，已有的部分不重复下。
     * 断开、提前结束、给错位置都接着试；连着几次没有明显进展就放弃，下好的部分留着。
     */
    fun fetchAll(part: File, size: Long, onProgress: (Long) -> Unit, pause: Long = 2000, tries: Int = 4, open: (from: Long) -> Piece) {
        var failures = 0
        // 服务器不支持续传时每次都从头给，只有超过以前的最长长度才算进展
        var best = part.length()
        while (part.length() < size) {
            val error = try {
                fetch(part, size, onProgress, open)
                IOException("服务器没有给完整的安装包")
            } catch (e: IOException) {
                e
            }
            val length = part.length()
            if (length >= size) return
            failures = if (length - best >= MIN_PROGRESS) 0 else failures + 1
            best = maxOf(best, length)
            if (failures >= tries) throw error
            Thread.sleep(pause)
        }
    }

    private fun fetch(part: File, size: Long, onProgress: (Long) -> Unit, open: (Long) -> Piece) {
        val from = part.length()
        val piece = open(from)
        piece.input.use { input ->
            if (piece.start != from && piece.start != 0L) {
                // 接不上，下次从头要
                part.delete()
                throw IOException("服务器给的位置不对")
            }
            var length = piece.start
            FileOutputStream(part, piece.start > 0).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    length += n
                    if (length > size) {
                        part.delete()
                        throw TooLong()
                    }
                    output.write(buffer, 0, n)
                    onProgress(length)
                }
            }
        }
    }

    private fun open(url: String, from: Long): Piece {
        val connection = connect(url, from)
        val start = if (connection.responseCode != HttpURLConnection.HTTP_PARTIAL) 0
        else rangeStart(connection.getHeaderField("Content-Range")) ?: from
        return Piece(start, connection.inputStream)
    }

    fun rangeStart(header: String?) = header?.let { Regex("bytes\\s+(\\d+)-").find(it) }?.groupValues?.get(1)?.toLongOrNull()

    /** 一次连接至少要多下这么多才算有进展 */
    private const val MIN_PROGRESS = 64L * 1024

    private fun connect(url: String, from: Long = 0) = (URL(url).openConnection() as HttpURLConnection).apply {
        // GitHub 的下载服务器有 4 个 IP，连不上时每个都要等满超时。后面还有备用地址，不用等太久
        connectTimeout = if (url.startsWith(GITHUB)) 4_000 else 15_000
        readTimeout = 15_000
        // 压缩过的话长度对不上
        setRequestProperty("Accept-Encoding", "identity")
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
