package com.purebrowser.validation

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.purebrowser.MainActivity
import com.purebrowser.R
import com.purebrowser.ui.settings.UpdatePanel
import com.purebrowser.ui.theme.PureBrowserTheme
import com.purebrowser.update.UpdateRepository
import java.io.File

/** Exercises the actual dialog without depending on a newer public release or downloading an APK. */
internal class UpdatePanelInstrumentation(private val runner: Instrumentation) {
    fun run() {
        val result = Bundle()
        var code = -1
        var activity: MainActivity? = null
        try {
            val screen = runner.startActivitySync(Intent(runner.targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = screen
            val release = UpdateRepository.Release(versionName = "99.0.0", notes = """
                ## 本次更新

                1. **视频优化**：支持 *横屏* 和 `1.5x`。
                   - 调整亮度与音量
                   - 保留原有设置
                2. 翻译体验改进

                > 更新后保留浏览器数据。

                ```text
                **这里保留代码原文**
                version = 99.0.0
                ```

                [查看详情](https://example.com/releases)

            """.trimIndent() + "\n\n" + List(12) { "- 改进 ${it + 1}：普通说明随系统字号换行。" }.joinToString("\n") +
                "\n\n最后一段：阅读完成。", name = "test.apk", size = 1024,
                sha256 = "0".repeat(64), source = UpdateRepository.github)
            var visible by mutableStateOf(true)
            runner.runOnMainSync {
                screen.setContent { PureBrowserTheme { if (visible) UpdatePanel(offered = release) { visible = false } } }
            }
            fun nodes(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> = listOf(node) +
                (0 until node.childCount).flatMap { index -> node.getChild(index)?.let(::nodes).orEmpty() }
            fun current() = runner.uiAutomation.rootInActiveWindow?.let(::nodes).orEmpty()
            fun waitFor(label: String): AccessibilityNodeInfo {
                repeat(40) {
                    current().firstOrNull { it.text?.toString() == label }?.let { return it }
                    Thread.sleep(100)
                }
                error("Missing dialog text: $label")
            }
            waitFor(screen.getString(R.string.update_title))
            Thread.sleep(400) // Let the existing dialog entrance finish before screenshots.
            val text = current().joinToString("\n") { it.text?.toString().orEmpty() }
            check("本次更新" in text && "视频优化" in text && "## 本次更新" !in text && "**视频优化**" !in text)
            val folder = File(screen.filesDir, "update-panel-validation").apply { mkdirs() }
            fun screenshot(name: String) {
                val bitmap = checkNotNull(runner.uiAutomation.takeScreenshot())
                File(folder, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
            screenshot("top.png")
            repeat(30) {
                val scroll = current().firstOrNull { it.isScrollable }
                if (scroll?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true) Thread.sleep(100)
            }
            waitFor(screen.getString(R.string.project_releases_link, "CNB"))
            waitFor(screen.getString(R.string.project_releases_link, "GitHub"))
            check(current().any { it.text?.contains("最后一段：阅读完成。") == true })
            waitFor(screen.getString(R.string.update_download))
            screenshot("bottom.png")
            var close = waitFor(screen.getString(R.string.ui_close))
            while (!close.isClickable) close = checkNotNull(close.parent)
            check(close.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            runner.waitForIdleSync()
            runner.runOnMainSync { check(!visible) { "Close did not dismiss the update panel" } }
            result.putString("checks", "Markdown rendered; full notes scroll; download and close reachable; close dismisses")
            result.putString("screenshots", folder.absolutePath)

        } catch (error: Throwable) {
            result.putString("failure", error.stackTraceToString())
            code = 0
        } finally {
            activity?.let { screen -> runner.runOnMainSync { screen.finish() } }
        }
        runner.finish(code, result)
    }
}
