package com.wristweb

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import com.wristweb.browser.Downloads
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.PromptDelegate
import org.mozilla.geckoview.GeckoSession.PromptDelegate.PromptResponse

/** 网页的提示、确认、输入和下拉选择。系统对话框的首尾几项会落到圆外，所以用整屏的圆屏列表显示 */
internal class Prompts(private val activity: Activity, private val results: Results? = null) : PromptDelegate {

    /** [build] 里调用参数给出答复，答复后自动关闭；直接退出算取消 */
    private fun show(prompt: PromptDelegate.BasePrompt, build: (close: () -> Unit, answer: (PromptResponse) -> Unit) -> View): GeckoResult<PromptResponse> {
        val result = GeckoResult<PromptResponse>()
        if (activity.isFinishing || activity.isDestroyed) return result.apply { complete(prompt.dismiss()) }
        val dialog = PageDialog(activity)
        val answer = { response: PromptResponse ->
            result.complete(response)
            dialog.dismiss()
        }
        dialog.setContentView(build(dialog::dismiss, answer))
        dialog.setOnDismissListener { if (!prompt.isComplete) result.complete(prompt.dismiss()) }
        dialog.show()
        return result
    }

    private fun showList(prompt: PromptDelegate.BasePrompt, title: String?, fill: RoundList.(answer: (PromptResponse) -> Unit) -> Unit) =
        show(prompt) { close, answer ->
            RoundList(activity, close).apply {
                titleLines = 4
                title(title?.ifBlank { null } ?: "网页提示")
                fill(answer)
            }
        }

    override fun onAlertPrompt(session: GeckoSession, prompt: PromptDelegate.AlertPrompt) = showList(prompt, prompt.title) { answer ->
        prompt.message?.let(::note)
        item("知道了", style = RoundList.Style.ACCENT) { answer(prompt.dismiss()) }
    }

    override fun onButtonPrompt(session: GeckoSession, prompt: PromptDelegate.ButtonPrompt) = showList(prompt, prompt.title) { answer ->
        prompt.message?.let(::note)
        item("确定", style = RoundList.Style.ACCENT) { answer(prompt.confirm(PromptDelegate.ButtonPrompt.Type.POSITIVE)) }
        item("取消") { answer(prompt.confirm(PromptDelegate.ButtonPrompt.Type.NEGATIVE)) }
    }

    override fun onTextPrompt(session: GeckoSession, prompt: PromptDelegate.TextPrompt) = show(prompt) { close, answer ->
        InputPage(
            activity,
            title = prompt.title?.ifBlank { null } ?: "网页要求输入",
            initial = prompt.defaultValue.orEmpty(),
            action = "确定",
            allowEmpty = true,
            message = prompt.message,
            onCancel = close,
        ) { answer(prompt.confirm(it)) }
    }

    /** 网页要上传文件：从下载过的文件里选，或者交给系统的文件选择器 */
    override fun onFilePrompt(session: GeckoSession, prompt: PromptDelegate.FilePrompt): GeckoResult<PromptResponse> {
        val multiple = prompt.type == PromptDelegate.FilePrompt.Type.MULTIPLE
        val types = prompt.mimeTypes.orEmpty().filter { it.isNotBlank() }
        val system = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(types.singleOrNull()?.takeIf { '/' in it } ?: "*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
        types.filter { '/' in it }.takeIf { it.size > 1 }?.let { system.putExtra(Intent.EXTRA_MIME_TYPES, it.toTypedArray()) }
        val files = Downloads.files(activity).filter { Uploads.accepts(types, it.name, Downloads.mime(it)) }
        return showList(prompt, "选择要上传的文件") { answer ->
            // 有些手表放了一个只会退出的空壳顶替文件管理器
            val target = system.resolveActivity(activity.packageManager)
            if (results != null && target != null && !target.packageName.endsWith(".frameworkpackagestubs")) {
                item("从手表里选", "照片和其他文件", R.drawable.ic_folder, RoundList.Style.BUTTON) {
                    val opened = results.start(system) { data ->
                        val picked = Uploads.uris(data)
                        if (picked.isEmpty()) return@start
                        note("正在读取…")
                        Uploads.copy(activity, picked) { copies ->
                            if (prompt.isComplete) return@copy
                            if (copies.isEmpty()) Toast.makeText(activity, "这个文件读不出来", Toast.LENGTH_LONG).show()
                            else answer(prompt.confirm(activity, copies.toTypedArray()))
                        }
                    }
                    if (!opened) Toast.makeText(activity, "手表的文件选择器打不开", Toast.LENGTH_LONG).show()
                }
            }
            if (files.isNotEmpty()) section("浏览器下载的文件")
            files.take(50).forEach { file ->
                item(file.name, Downloads.size(file.length()), R.drawable.ic_cloud_download) { answer(prompt.confirm(activity, Uri.fromFile(file))) }
            }
            if (count <= 1) note("手表上没有文件选择器，浏览器里也没有下载过合适的文件")
            item("取消") { answer(prompt.dismiss()) }
        }
    }

    override fun onChoicePrompt(session: GeckoSession, prompt: PromptDelegate.ChoicePrompt): GeckoResult<PromptResponse> {
        val multiple = prompt.type == PromptDelegate.ChoicePrompt.Type.MULTIPLE
        val picked = LinkedHashSet<PromptDelegate.ChoicePrompt.Choice>()

        // 分组下拉框的选项在里面一层
        fun RoundList.choices(all: Array<PromptDelegate.ChoicePrompt.Choice>, draw: RoundList.(PromptDelegate.ChoicePrompt.Choice) -> Unit): Unit = all.forEach { choice ->
            val inner = choice.items
            when {
                inner != null -> {
                    if (choice.label.isNotBlank()) section(choice.label)
                    choices(inner, draw)
                }
                !choice.disabled && !choice.separator -> draw(choice)
            }
        }

        return showList(prompt, prompt.title?.ifBlank { null } ?: if (multiple) "可以选几项" else "选一项") { answer ->
            prompt.message?.takeIf { it.isNotBlank() }?.let(::note)
            if (!multiple) {
                choices(prompt.choices) { choice ->
                    item(choice.label, style = if (choice.selected) RoundList.Style.ACCENT else RoundList.Style.PLAIN) { answer(prompt.confirm(choice)) }
                    if (choice.selected) centerLast()
                }
                return@showList
            }
            val start = count
            choices(prompt.choices) { if (it.selected) picked += it }
            fun fill() {
                choices(prompt.choices) { choice ->
                    val on = choice in picked
                    item(if (on) "✓ ${choice.label}" else choice.label, style = if (on) RoundList.Style.BUTTON else RoundList.Style.PLAIN) {
                        if (!picked.remove(choice)) picked += choice
                        startAt = position
                        trimTo(start)
                        fill()
                    }
                }
                item("完成", style = RoundList.Style.ACCENT) { answer(prompt.confirm(picked.toTypedArray())) }
            }
            fill()
        }
    }
}

/** 整屏的弹窗，表冠能滚动 */
internal class PageDialog(activity: Activity) : Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen) {
    private var page: View? = null

    override fun setContentView(view: View) {
        page = view
        super.setContentView(view)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if ((page as? InputPage)?.closeKeyboard() == true) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent) = Crown.scroll(context, event)?.let(::scroll) ?: super.dispatchGenericMotionEvent(event)

    override fun dispatchKeyEvent(event: KeyEvent) = Crown.scroll(context, event)?.let(::scroll) ?: super.dispatchKeyEvent(event)

    private fun scroll(px: Float): Boolean {
        (page as? Scrollable)?.scrollBy(Crown.whole(px))
        return true
    }
}
