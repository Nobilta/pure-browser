package com.purebrowser.core

import android.app.Application
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.Profile
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.purebrowser.site.SiteSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * Third-party cookie acceptance is per WebView on the WebView's bound profile. apply()
 * runs before profile binding and must not resolve or lock the profile; applySiteSettings()
 * runs after binding and applies the site/global choice through the profile's manager.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class,
    shadows = [WebViewConfigCookieTest.Features::class, WebViewConfigCookieTest.Compat::class])
class WebViewConfigCookieTest {
    @Implements(WebViewFeature::class, isInAndroidSdk = false)
    class Features {
        companion object {
            var multiProfile = true
            @JvmStatic @Implementation fun isFeatureSupported(feature: String) = when (feature) {
                WebViewFeature.MULTI_PROFILE -> multiProfile
                else -> false
            }
        }
    }

    @Implements(WebViewCompat::class, isInAndroidSdk = false)
    class Compat {
        companion object {
            val profileCalls = mutableListOf<WebView>()
            val managers = mutableMapOf<WebView, FakeCookieManager>()
            @JvmStatic @Implementation fun getProfile(webView: WebView): Profile {
                profileCalls += webView
                val manager = managers[webView] ?: error("Unbound WebView: getProfile creates/locks the default profile")
                return java.lang.reflect.Proxy.newProxyInstance(
                    Profile::class.java.classLoader, arrayOf(Profile::class.java),
                ) { _, method, _ ->
                    when (method.name) {
                        "getCookieManager" -> manager
                        "getName" -> "test"
                        "toString" -> "FakeProfile"
                        else -> error("unused: ${method.name}")
                    }
                } as Profile
            }
        }
    }

    class FakeCookieManager : CookieManager() {
        val thirdParty = mutableMapOf<WebView, Boolean>()
        val accepted = mutableListOf<Boolean>()
        var thirdPartyWrites = 0
        override fun setAcceptThirdPartyCookies(webView: WebView, accept: Boolean) {
            thirdPartyWrites++
            thirdParty[webView] = accept
        }
        override fun acceptThirdPartyCookies(webView: WebView): Boolean = thirdParty[webView] ?: false
        override fun setAcceptCookie(accept: Boolean) { accepted += accept }
        override fun acceptCookie(): Boolean = accepted.lastOrNull() ?: true
        override fun setCookie(url: String, value: String) {}
        override fun setCookie(url: String, value: String, callback: android.webkit.ValueCallback<Boolean>?) {}
        override fun getCookie(url: String): String? = null
        override fun removeSessionCookie() {}
        override fun removeSessionCookies(callback: android.webkit.ValueCallback<Boolean>?) {}
        override fun removeAllCookie() {}
        override fun removeAllCookies(callback: android.webkit.ValueCallback<Boolean>?) {}
        override fun hasCookies(): Boolean = false
        override fun removeExpiredCookie() {}
        override fun flush() {}
    }

    @Test fun applyDoesNotResolveOrLockTheProfileBeforeBinding() {
        Compat.profileCalls.clear()
        Compat.managers.clear()
        val view = WebView(RuntimeEnvironment.getApplication())
        try {
            WebViewConfig.apply(view)
            assertTrue("apply() resolved the profile before binding: ${Compat.profileCalls.size}", Compat.profileCalls.isEmpty())
        } finally { view.destroy() }
    }

    @Test fun thirdPartyPolicyFollowsTheBoundProfileAndEachWebViewKeepsItsOwnChoice() {
        Compat.profileCalls.clear()
        Compat.managers.clear()
        val normal = WebView(RuntimeEnvironment.getApplication())
        val privateView = WebView(RuntimeEnvironment.getApplication())
        val oldView = WebView(RuntimeEnvironment.getApplication())
        try {
            val normalManager = FakeCookieManager().also { Compat.managers[normal] = it }
            val privateManager = FakeCookieManager().also { Compat.managers[privateView] = it }
            val oldManager = FakeCookieManager().also { Compat.managers[oldView] = it }
            WebViewConfig.apply(normal)
            WebViewConfig.apply(privateView)
            WebViewConfig.apply(oldView)

            // Site allows third-party cookies, global switch off.
            WebViewConfig.applySiteSettings(privateView, SiteSettings(thirdPartyCookies = true), blockThirdPartyCookies = false)
            WebViewConfig.applySiteSettings(normal, SiteSettings(thirdPartyCookies = true), blockThirdPartyCookies = false)
            assertTrue(privateManager.acceptThirdPartyCookies(privateView))
            assertTrue(normalManager.acceptThirdPartyCookies(normal))
            assertEquals(0, oldManager.thirdPartyWrites)
            assertEquals(listOf(true), privateManager.accepted)

            // Global switch blocks both modes; site allow cannot override it.
            WebViewConfig.applySiteSettings(privateView, SiteSettings(thirdPartyCookies = true), blockThirdPartyCookies = true)
            WebViewConfig.applySiteSettings(normal, SiteSettings(thirdPartyCookies = true), blockThirdPartyCookies = true)
            assertFalse(privateManager.acceptThirdPartyCookies(privateView))
            assertFalse(normalManager.acceptThirdPartyCookies(normal))

            // Site choice off; the per-WebView policies stay independent.
            WebViewConfig.applySiteSettings(normal, SiteSettings(thirdPartyCookies = false), blockThirdPartyCookies = false)
            assertFalse(normalManager.acceptThirdPartyCookies(normal))
            assertFalse(privateManager.acceptThirdPartyCookies(privateView))

            // A profile's manager only ever sees WebViews of that profile.
            assertTrue(privateManager.thirdParty.keys.all { it === privateView })
            assertTrue(normalManager.thirdParty.keys.all { it === normal })
            assertSame(privateManager, WebViewConfig.cookiesFor(privateView))
        } finally {
            normal.destroy(); privateView.destroy(); oldView.destroy()
        }
    }

    @Test fun legacyProviderWithoutProfilesStillAppliesThePerWebViewPolicy() {
        Features.multiProfile = false
        Compat.profileCalls.clear()
        Compat.managers.clear()
        val view = WebView(RuntimeEnvironment.getApplication())
        try {
            WebViewConfig.apply(view)
            WebViewConfig.applySiteSettings(view, SiteSettings(thirdPartyCookies = false), blockThirdPartyCookies = false)
            assertTrue(Compat.profileCalls.isEmpty())
            assertSame(CookieManager.getInstance(), WebViewConfig.cookiesFor(view))
            assertFalse(CookieManager.getInstance().acceptThirdPartyCookies(view))
        } finally {
            Features.multiProfile = true
            view.destroy()
        }
    }
}
