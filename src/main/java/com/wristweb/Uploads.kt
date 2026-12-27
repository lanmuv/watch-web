package com.wristweb

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.wristweb.kernel.main
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

/** 上传给网页的文件。内核只认得真正的文件路径，所以先复制一份 */
internal object Uploads {
    private const val MAX_BYTES = 200L shl 20

    private fun folder(context: Context) = File(context.cacheDir, "upload")

    /** 网页限定了类型时，[name] 和 [mime] 合不合。[types] 里可能是 image/\*、application/pdf 或者 .epub */
    fun accepts(types: List<String>, name: String, mime: String) = types.isEmpty() || types.any { type ->
        when {
            type == "*/*" -> true
            type.startsWith(".") -> name.endsWith(type, ignoreCase = true)
            type.endsWith("/*") -> mime.startsWith(type.dropLast(1), ignoreCase = true)
            else -> type.equals(mime, ignoreCase = true)
        }
    }

    fun uris(data: Intent?): List<Uri> {
        val clip = data?.clipData
        val many = clip?.let { all -> List(all.itemCount) { all.getItemAt(it).uri } }.orEmpty().filterNotNull()
        return many.ifEmpty { listOfNotNull(data?.data) }
    }

    /** 每次选文件前清掉上一次复制的 */
    fun copy(context: Context, uris: List<Uri>, onDone: (List<Uri>) -> Unit) {
        val app = context.applicationContext
        thread(name = "upload") {
            val root = folder(app)
            // 上一次的可能还在传，只清一小时以前的
            root.listFiles().orEmpty().filter { System.currentTimeMillis() - it.lastModified() > 3_600_000 }.forEach { it.deleteRecursively() }
            val copies = uris.mapIndexedNotNull { i, uri ->
                runCatching {
                    val target = File(root, "${System.currentTimeMillis()}-$i").apply { mkdirs() }.resolve(name(app, uri))
                    app.contentResolver.openInputStream(uri)!!.use { input ->
                        target.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                total += n
                                if (total > MAX_BYTES) throw IOException("文件太大")
                                output.write(buffer, 0, n)
                            }
                        }
                    }
                    Uri.fromFile(target)
                }.getOrNull()
            }
            main.post { onDone(copies) }
        }
    }

    private fun name(context: Context, uri: Uri): String {
        val shown = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
        return safeName(shown ?: uri.lastPathSegment.orEmpty())
    }

    fun safeName(name: String) = name.substringAfterLast('/').replace(Regex("[\\u0000-\\u001f\\\\:*?\"<>|]"), "_").trimStart('.').takeLast(100).ifBlank { "file" }
}
