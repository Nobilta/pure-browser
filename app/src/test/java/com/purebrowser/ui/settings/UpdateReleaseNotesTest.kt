package com.purebrowser.ui.settings

import androidx.compose.material3.Typography
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.*
import org.junit.Test

class UpdateReleaseNotesTest {
    private fun render(text: String, onLink: (String) -> Unit = {}) = releaseNotesText(
        text, "https://example.com/releases/", Typography(), Color.Blue, Color.LightGray, onLink,
    )

    @Test fun releaseHeadingsNestedListsAndInlineStylesAreRenderedWithoutMarkdownMarkers() {
        val rendered = render("""
            ## 本次更新

            3. **视频**增强
               - 支持 *横屏* 和 `1.5x`
            4. 修复翻译

            > 保留原有设置
        """.trimIndent())
        assertEquals(listOf("本次更新", "3. 视频增强", "• 支持 横屏 和 1.5x", "4. 修复翻译", "│ 保留原有设置"),
            rendered.map { it.text.text })
        fun stylesAt(value: String) = rendered.single { value in it.text.text }.text.let { text -> text.spanStyles.filter {
            it.start <= text.text.indexOf(value) && it.end >= text.text.indexOf(value) + value.length
        }.map { it.item } }
        assertTrue(stylesAt("视频").any { it.fontWeight == FontWeight.Bold })
        assertTrue(stylesAt("横屏").any { it.fontStyle == FontStyle.Italic })
        assertTrue(stylesAt("1.5x").any { it.fontFamily == FontFamily.Monospace })
        assertTrue(rendered.flatMap { it.text.paragraphStyles }.any { it.item.textIndent!!.restLine.value == 32f })
        assertTrue(stylesAt("本次更新").any { it.fontSize == Typography().titleMedium.fontSize })
    }

    @Test fun codeAndPlainNotesKeepTheirTextAndLineBreaks() {
        val rendered = render("""
            普通说明

            ```kotlin
            val version = "**literal**"
            println(version)
            ```

            最后一行${"  "}
            不丢失
        """.trimIndent())
        assertEquals("val version = \"**literal**\"\nprintln(version)", rendered[1].text.text)
        assertEquals("最后一行\n不丢失", rendered.last().text.text)
        assertEquals("纯文本说明 😀", render("纯文本说明 😀").single().text.text)
    }

    @Test fun webLinksUseTheExistingActionWhileHtmlImagesAndOtherSchemesStayInert() {
        var opened: String? = null
        val rendered = render("[详情](../docs) [外部](https://example.org/notes) " +
            "[无效](https://bad[host) [脚本](javascript:alert) [文件](file:///secret) ![图片说明](https://example.org/image.png)\n\n" +
            "<script>alert(1)</script>") { opened = it }
        val links = rendered.flatMap { it.text.getLinkAnnotations(0, it.text.length) }
        assertEquals(listOf("https://example.com/docs", "https://example.org/notes"),
            links.map { (it.item as LinkAnnotation.Url).url })
        val link = links.first().item
        link.linkInteractionListener!!.onClick(link)
        assertEquals("https://example.com/docs", opened)
        assertTrue(rendered.any { "图片说明" in it.text.text })
        assertTrue(rendered.any { "<script>alert(1)</script>" in it.text.text })
    }
    @Test fun detailsRetainTheirSummaryMarkdownAndBreaks() {
        val rendered = render("<details><summary>Changes</summary>First<br/>Second</details>\n\n`<br>`")
        assertEquals(listOf("Changes\nFirst\nSecond", "<br>"), rendered.map { it.text.text })
    }

    @Test fun emptyLinksInvalidBasesAndQuotedListContinuationsStayReadable() {
        val result = releaseNotesText("[empty]() [](https://example.com) [valid](https://example.com)",
            "not a valid URI", Typography(), Color.Blue, Color.LightGray, {})
        assertEquals(1, result.flatMap { it.text.getLinkAnnotations(0, it.text.length) }.size)
        val quoted = render("- > first\n  >\n  > second")
        assertEquals(listOf("│ • first", "│ second"), quoted.map { it.text.text })
        assertEquals(16f, quoted.last().text.paragraphStyles.single().item.textIndent!!.firstLine.value)
    }

}
