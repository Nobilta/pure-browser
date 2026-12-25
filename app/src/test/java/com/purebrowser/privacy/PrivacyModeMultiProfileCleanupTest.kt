package com.purebrowser.privacy

import android.app.Application
import android.os.Looper
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.chromium.support_lib_boundary.ProfileBoundaryInterface
import org.chromium.support_lib_boundary.ProfileStoreBoundaryInterface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.InvocationHandler

/**
 * Multi-profile incognito exit cleanup through the production PrivacyMode and IncognitoProfile
 * objects. The installed multi-profile lookups and deletions are driven by a boundary store, so a
 * failing lookup keeps the cleanup barrier failed with navigation blocked, and a later explicit
 * retry completes. A profile that cannot be deleted yet is reported as a cleanup failure and the
 * next session uses a different name.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class,
    shadows = [PrivacyModeMultiProfileCleanupTest.MultiProfile::class,
        PrivacyModeMultiProfileCleanupTest.Storage::class, PrivacyModeMultiProfileCleanupTest.ProfileCompat::class])
class PrivacyModeMultiProfileCleanupTest {
    @Implements(WebViewFeature::class, isInAndroidSdk = false)
    class MultiProfile {
        companion object {
            @JvmStatic @Implementation fun isFeatureSupported(feature: String) =
                feature == WebViewFeature.MULTI_PROFILE || feature == WebViewFeature.MULTI_PROCESS ||
                    feature == WebViewFeature.DELETE_BROWSING_DATA
        }
    }

    @Implements(androidx.webkit.WebStorageCompat::class, isInAndroidSdk = false)
    class Storage {
        companion object {
            var cleared = mutableListOf<android.webkit.WebStorage>()
            @JvmStatic @Implementation fun deleteBrowsingData(storage: android.webkit.WebStorage, done: Runnable) {
                cleared += storage
                done.run()
            }
            @JvmStatic @Implementation fun deleteBrowsingDataForSite(
                storage: android.webkit.WebStorage, site: String, done: Runnable,
            ): String {
                cleared += storage
                done.run()
                return site
            }
        }
    }

    /** Attaching a profile in Robolectric has no real WebView provider; record the requested name. */
    @Implements(androidx.webkit.WebViewCompat::class, isInAndroidSdk = false)
    class ProfileCompat {
        companion object {
            @JvmStatic @Implementation fun setProfile(view: android.webkit.WebView, name: String) { attached += name }
            @JvmStatic @Implementation fun isMultiProcessEnabled() = true
            val attached = mutableListOf<String>()
        }
    }

    private class FakeProfileStore : ProfileStoreBoundaryInterface {
        val profiles = mutableMapOf<String, InvocationHandler>()
        val deleted = mutableListOf<String>()
        var failLookup = false
        var failDelete = false

        override fun getOrCreateProfile(profileName: String): InvocationHandler = profiles.getValue(profileName)
        override fun getProfile(profileName: String): InvocationHandler? {
            if (failLookup) throw IllegalStateException("Private profile unavailable")
            return profiles[profileName]
        }
        override fun getAllProfileNames(): MutableList<String> = profiles.keys.toMutableList()
        override fun deleteProfile(profileName: String): Boolean {
            if (failDelete) throw IllegalStateException("Profile is loaded")
            profiles.remove(profileName)
            deleted += profileName
            return true
        }
    }

    private class TestCookieManager : android.webkit.CookieManager() {
        var value: String? = null
        var failRead = false
        override fun getCookie(url: String): String? {
            if (failRead) throw IllegalStateException("Cookie read failed")
            return value
        }
        override fun setAcceptCookie(accept: Boolean) {}
        override fun acceptCookie() = true
        override fun setAcceptThirdPartyCookies(webView: android.webkit.WebView, accept: Boolean) {}
        override fun acceptThirdPartyCookies(webView: android.webkit.WebView) = false
        override fun setCookie(url: String, value: String) {}
        override fun setCookie(url: String, value: String, callback: android.webkit.ValueCallback<Boolean>?) {}
        override fun removeSessionCookie() {}
        override fun removeSessionCookies(callback: android.webkit.ValueCallback<Boolean>?) {}
        override fun removeAllCookie() {}
        override fun removeAllCookies(callback: android.webkit.ValueCallback<Boolean>?) {}
        override fun hasCookies() = value != null
        override fun removeExpiredCookie() {}
        override fun flush() {}
    }

    private val fake = FakeProfileStore()
    private lateinit var features: MutableSet<String>
    private lateinit var app: Application

    @Before fun installProfileStore() {
        app = RuntimeEnvironment.getApplication()
        val holder = Class.forName("androidx.webkit.internal.ApiFeature\$LAZY_HOLDER")
        @Suppress("UNCHECKED_CAST")
        features = ReflectionHelpers.getStaticField<MutableSet<String>>(holder, "WEBVIEW_APK_FEATURES")
        features += "MULTI_PROFILE"
        features += "MULTI_PROCESS"
        val impl = Class.forName("androidx.webkit.internal.ProfileStoreImpl")
        val instance = impl.getDeclaredConstructor(ProfileStoreBoundaryInterface::class.java)
            .apply { isAccessible = true }.newInstance(fake)
        ReflectionHelpers.setStaticField(impl, "sInstance", instance)
        // Each test starts without an active private session name.
        val registry = ReflectionHelpers.getField<IncognitoSessionRegistry>(IncognitoProfile, "sessions")
        registry.end()
        fake.failLookup = false
        fake.failDelete = false
        fake.profiles.clear()
        fake.deleted.clear()
        Storage.cleared.clear()
        ProfileCompat.attached.clear()
    }

    @After fun restoreProfileStore() {
        val registry = ReflectionHelpers.getField<IncognitoSessionRegistry>(IncognitoProfile, "sessions")
        fake.failDelete = false
        fake.failLookup = false
        registry.end()
        val impl = Class.forName("androidx.webkit.internal.ProfileStoreImpl")
        ReflectionHelpers.setStaticField(impl, "sInstance", null)
        features -= "MULTI_PROFILE"
        features -= "MULTI_PROCESS"
    }

    private fun settle(mode: PrivacyMode) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (mode.isTransitioning && System.nanoTime() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun enterWithProfile(
        mode: PrivacyMode,
        cookieManager: android.webkit.CookieManager = android.webkit.CookieManager.getInstance(),
    ): String {
        mode.enter()
        assertTrue(mode.isIncognito && mode.hasRealIsolation)
        val registry = ReflectionHelpers.getField<IncognitoSessionRegistry>(IncognitoProfile, "sessions")
        val name = requireNotNull(ReflectionHelpers.getField<String?>(registry, "activeName"))
        val handler = InvocationHandler { _, method, _ ->
            when (method.name) {
                "getName" -> name
                "getCookieManager" -> cookieManager
                "getWebStorage" -> android.webkit.WebStorage.getInstance()
                else -> throw UnsupportedOperationException(method.name)
            }
        }
        fake.profiles[name] = handler
        return name
    }

    @Test fun isolatedCookieReadsDistinguishEmptyFromFailureAndCanBeRetried() {
        val cookies = TestCookieManager()
        val mode = PrivacyMode(app)
        val name = enterWithProfile(mode, cookies)
        val url = "https://private.example/image.png"
        // A real profile answering null is a successful anonymous request, not an error.
        assertEquals(Result.success(null), mode.cookiesFor(url))
        cookies.value = "private=1"
        assertEquals("private=1", mode.cookiesFor(url).getOrThrow())

        // ProfileStoreImpl caches successful Profile lookups; clear only the test cache so the
        // next lookup reaches the failing provider boundary.
        ReflectionHelpers.getField<MutableMap<String, Any?>>(
            androidx.webkit.ProfileStore.getInstance(), "mProfileCache").clear()
        fake.failLookup = true
        assertTrue(mode.cookiesFor(url).isFailure)
        fake.failLookup = false
        cookies.failRead = true
        assertTrue(mode.cookiesFor(url).isFailure)
        cookies.failRead = false
        assertEquals("private=1", mode.cookiesFor(url).getOrThrow())

        ReflectionHelpers.getField<MutableMap<String, Any?>>(
            androidx.webkit.ProfileStore.getInstance(), "mProfileCache").clear()
        fake.profiles.remove(name)
        assertTrue(mode.cookiesFor(url).isFailure)
    }

    @Test fun failedLookupLeavesBarrierFailedUntilRetryCompletes() {
        val mode = PrivacyMode(app)
        val name = enterWithProfile(mode)
        fake.failLookup = true
        mode.exit(wipeSharedStorage = false)
        settle(mode)
        assertEquals(PrivacyCleanupBarrier.State.FAILED, mode.cleanupState.value)
        assertTrue(mode.isTransitioning)
        assertFalse(mode.isIncognito)
        assertTrue(fake.deleted.isEmpty())

        // Navigation stays blocked while the barrier is failed.
        var ready = false
        val navigation = Thread {
            runBlocking { withTimeout(200) { mode.awaitReady() }; ready = true }
        }
        navigation.start()
        navigation.join(1_000)
        assertFalse(ready)

        // The retry is the production retry path; the store now answers and deletion completes.
        fake.failLookup = false
        mode.retryCleanup()
        settle(mode)
        assertEquals(PrivacyCleanupBarrier.State.READY, mode.cleanupState.value)
        assertFalse(mode.isTransitioning)
        assertTrue(mode.lastCleanupSucceeded)
        assertEquals(listOf(name), fake.deleted)
        assertFalse(name in fake.profiles)
    }

    @Test fun loadedProfileKeepsItsNameRetiredAndTheNextSessionUsesANewOne() {
        val mode = PrivacyMode(app)
        val first = enterWithProfile(mode)
        fake.failDelete = true
        mode.exit(wipeSharedStorage = false)
        settle(mode)
        // Complete deletion still erased the private browsing data, so the exit reports success;
        // the loaded profile remains for a later process and its name is never reused.
        assertEquals(PrivacyCleanupBarrier.State.READY, mode.cleanupState.value)
        assertTrue(mode.lastCleanupSucceeded)
        assertTrue(first in fake.profiles)
        assertTrue(fake.deleted.isEmpty())

        fake.failDelete = false
        val second = enterWithProfile(mode)
        assertNotEquals(first, second)
        // Preparing the new session removes stale private profiles left by an earlier process.
        assertFalse(first in fake.profiles)
        assertEquals(listOf(first), fake.deleted)
        mode.exit(wipeSharedStorage = false)
        settle(mode)
        assertTrue(mode.lastCleanupSucceeded)
        assertEquals(listOf(first, second), fake.deleted)
        assertFalse(second in fake.profiles)
    }
}
