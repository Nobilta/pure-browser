package com.purebrowser.ui.devtools

import android.app.Application
import android.content.res.Configuration
import com.purebrowser.R
import com.purebrowser.devtools.NetworkRequestDetail
import com.purebrowser.devtools.NetworkSource
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NetworkDetailFailureTextTest {
    @Test fun blockedFailureReasonUsesStandaloneFilterRuleTextWithoutLeadingDot() {
        val detail = NetworkRequestDetail(
            id = 1L, documentId = 1L, source = NetworkSource.WEBVIEW,
            url = "https://example.com/ad.js", blocked = true,
        )
        val base = RuntimeEnvironment.getApplication()
        val expected = mapOf(
            Locale.ENGLISH to "Matched a blocking rule",
            Locale.SIMPLIFIED_CHINESE to "命中拦截规则",
            Locale.Builder().setLanguage("zh").setScript("Hant").build() to "命中封鎖規則",
        )
        for ((locale, expectedText) in expected) {
            val config = Configuration(base.resources.configuration).apply { setLocale(locale) }
            val resources = base.createConfigurationContext(config).resources
            val text = requireNotNull(failureText(detail, null, resources))
            assertEquals(expectedText, text)
            assertEquals(resources.getString(R.string.filter_block_match), text)
            assertFalse(text.startsWith("·") || text.startsWith(" ·"))
        }
    }
}
