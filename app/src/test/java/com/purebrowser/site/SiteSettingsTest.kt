package com.purebrowser.site

import android.app.Application
import com.purebrowser.core.VideoFit
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SiteSettingsTest {
    @Test fun managedPrivateSitesShowSharedChoicesAndPrivatePermissionsOnly() = runBlocking {
        val normal = SiteSettingsRepository(RuntimeEnvironment.getApplication())
        val ordinary = "https://ordinary.example"
        val shared = "https://shared.example"
        val blocked = "https://blocked.example"
        val local = "https://private.example"
        normal.update(ordinary) { it.copy(camera = SitePermission.ALLOW) }
        normal.update(shared) { it.copy(textZoom = 125, externalApps = SitePermission.ALLOW) }
        normal.update(blocked) { it.copy(downloads = DownloadPermission.BLOCK) }
        val private = normal.privateSession()
        private.update(local) { it.copy(microphone = SitePermission.ALLOW) }
        val displayed = private.managedSites()
        assertEquals(setOf(shared, blocked, local), displayed.keys)
        assertEquals(SiteSettings(textZoom = 125), displayed[shared])
        assertEquals(DownloadPermission.BLOCK, displayed[blocked]?.downloads)
        assertEquals(SitePermission.ALLOW, displayed[local]?.microphone)
        assertEquals(setOf(ordinary, shared, blocked), normal.managedSites().keys)
        normal.update(shared) { it.copy(textZoom = 100) }
        assertFalse(private.managedSites().containsKey(shared))
    }

    @Test fun importingSharedPreferencesDoesNotLeavePrivateDisplayCopiesUsingCapacity() = runBlocking {
        val normal = SiteSettingsRepository(RuntimeEnvironment.getApplication())
        normal.applyImported((0 until 256).associate { index ->
            "https://old$index.test" to { value: SiteSettings -> value.copy(textZoom = 150) }
        })
        val private = normal.privateSession()
        normal.applyImported(emptyMap())
        private.update("https://new.test") { it.copy(textZoom = 160, camera = SitePermission.BLOCK) }
        assertEquals(160, normal.get("https://new.test").textZoom)
        assertEquals(SitePermission.BLOCK, private.get("https://new.test").camera)
        assertEquals(SitePermission.ASK, normal.get("https://new.test").camera)
    }

    @Test fun privateDisplayEditsUseImportedPreferencesAndKeepBothPermissionSets() = runBlocking {
        val normal = SiteSettingsRepository(RuntimeEnvironment.getApplication())
        val url = "https://example.com"
        normal.update(url) { it.copy(camera = SitePermission.ALLOW) }
        val private = normal.privateSession()
        private.update(url) { it.copy(camera = SitePermission.BLOCK) }
        normal.applyImported(mapOf(url to { it.copy(textZoom = 160, images = false, javaScript = false) }))

        assertEquals(160, private.get(url).textZoom)
        private.update(url) { it.copy(videoMirror = true) }

        val publicSettings = normal.get(url)
        assertEquals(160, publicSettings.textZoom)
        assertFalse(publicSettings.images)
        assertFalse(publicSettings.javaScript)
        assertEquals(true, publicSettings.videoMirror)
        assertEquals(SitePermission.ALLOW, publicSettings.camera)
        assertEquals(SitePermission.BLOCK, private.get(url).camera)
        assertEquals(publicSettings, SiteSettingsRepository(RuntimeEnvironment.getApplication()).get(url))
    }

    @Test fun anUnreadableStoreIsKeptInsteadOfBeingResetByTheNextWrite() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("site_settings", android.content.Context.MODE_PRIVATE)
        val corrupt = "{not json"
        assertTrue(prefs.edit().putString("sites", corrupt).commit())
        val repo = SiteSettingsRepository(context)
        // The session runs on defaults, but the bytes the user cannot currently read stay put.
        assertTrue(repo.get("https://example.com").filtering)
        assertTrue(repo.needsRepair.value)
        try {
            repo.update("https://example.com") { it.copy(javaScript = false) }
            fail("A non-persistent change must not report success")
        } catch (_: IllegalStateException) { }
        assertTrue(repo.get("https://example.com").javaScript)
        assertTrue(SiteSettingsRepository(context).get("https://example.com").javaScript)
        assertEquals(corrupt, prefs.getString("sites", null))
        // An explicit repair is available in either browsing mode.
        val private = repo.privateSession()
        assertTrue(private.needsRepair.value)
        private.repair()
        assertFalse(private.needsRepair.value)
        assertFalse(repo.needsRepair.value)
        assertNotEquals(corrupt, prefs.getString("sites", null))
    }

    @Test fun anUnreadableStorePersistsAgainAfterExplicitRepair() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("site_settings", android.content.Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putString("sites", "{not json").commit())
        val repo = SiteSettingsRepository(context)
        repo.repair()
        // The repair restored persistence: a later change reaches disk without another force.
        repo.update("https://example.com") { it.copy(javaScript = false) }
        val saved = prefs.getString("sites", null)
        assertTrue(saved != null && saved.contains("example.com"))
        // And a fresh repository reads the repaired store back.
        assertFalse(SiteSettingsRepository(context).get("https://example.com").javaScript)
    }

    @Test fun clearingPermissionsNeverOverwritesAnUnreadableStore() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("site_settings", android.content.Context.MODE_PRIVATE)
        val corrupt = "{not json"
        assertTrue(prefs.edit().putString("sites", corrupt).commit())
        val repo = SiteSettingsRepository(context)
        try {
            repo.clearPermissions()
            fail("Permission clearing must fail on an unreadable store")
        } catch (_: IllegalStateException) { }
        assertEquals(corrupt, prefs.getString("sites", null))
        assertTrue(repo.needsRepair.value)
        // The user declining the repair keeps the original bytes and the protection.
        assertTrue(SiteSettingsRepository(context).needsRepair.value)
        assertEquals(corrupt, prefs.getString("sites", null))
    }

    @Test fun repairedClearPermissionsOnlyRemovesPermissions() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("site_settings", android.content.Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putString("sites", "{not json").commit())
        val repo = SiteSettingsRepository(context)
        repo.repair()
        repo.update("https://example.com") {
            it.copy(camera = SitePermission.ALLOW, javaScript = false, desktop = true, desktopWidth = 1440, enhancedPlayback = false)
        }
        repo.clearPermissions()
        val restored = SiteSettingsRepository(context)
        assertEquals(SitePermission.ASK, restored.get("https://example.com").camera)
        assertFalse(restored.get("https://example.com").javaScript)
        assertTrue(restored.get("https://example.com").desktop)
        assertEquals(1440, restored.get("https://example.com").desktopWidth)
        assertFalse(restored.get("https://example.com").useEnhancedPlayback(true))
    }

    @Test fun enhancedPlaybackOverridesTheDefaultOnlyForTheSavedOrigin() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val repo = SiteSettingsRepository(context)
        assertTrue(repo.get("https://example.com").useEnhancedPlayback(true))
        assertFalse(repo.get("https://example.com").useEnhancedPlayback(false))
        repo.update("https://example.com/watch") { it.copy(enhancedPlayback = false) }
        repo.update("https://enabled.example") { it.copy(enhancedPlayback = true) }
        val restored = SiteSettingsRepository(context)
        assertFalse(restored.get("https://example.com:443/other").useEnhancedPlayback(true))
        assertTrue(restored.get("https://enabled.example").useEnhancedPlayback(false))
        listOf("http://example.com", "https://example.com:444", "https://www.example.com").forEach {
            assertNull(restored.get(it).enhancedPlayback)
        }
        restored.clearPermissions()
        assertFalse(restored.get("https://example.com").useEnhancedPlayback(true))
        restored.update("https://example.com") { SiteSettings() }
        assertNull(SiteSettingsRepository(context).get("https://example.com").enhancedPlayback)
    }

    @Test fun repairDoesNotEraseAHealthyStoreAndAliasIndexTracksEveryMutation() = runBlocking {
        val repo = SiteSettingsRepository(RuntimeEnvironment.getApplication())
        repo.update("https://m.example.com") { it.copy(desktop = true, desktopWidth = 1280, camera = SitePermission.BLOCK) }
        assertEquals(1280, repo.get("https://www.example.com").desktopWidth)
        assertEquals(SitePermission.ASK, repo.get("https://www.example.com").camera)
        repo.repair()
        assertTrue(repo.get("https://example.com").desktop)
        repo.update("https://example.com") { it.copy(desktopWidth = 1440) }
        assertEquals(1440, repo.get("https://m.example.com").desktopWidth)
        repo.clearPermissions()
        assertTrue(repo.get("https://www.example.com").desktop)
        repo.update("https://www.example.com") { SiteSettings() }
        assertFalse(repo.get("https://example.com").desktop)
        assertFalse(repo.get("https://m.example.com").desktop)
    }

    @Test fun thePlayersPictureShapeBelongsToTheOriginThatChoseIt() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val repo = SiteSettingsRepository(context)
        // Unset is the source's own ratio and an unmirrored picture.
        assertFalse(repo.get("https://example.com").useVideoMirror())
        assertEquals(VideoFit.NATURAL, repo.get("https://example.com").useVideoFit())

        repo.update("https://example.com/watch") { it.copy(videoMirror = true, videoFit = VideoFit.RATIO_3_4) }
        val restored = SiteSettingsRepository(context)
        assertTrue(restored.get("https://example.com/other").useVideoMirror())
        assertEquals(VideoFit.RATIO_3_4, restored.get("https://example.com/other").useVideoFit())
        // Another host, or the same host on another port, keeps its own picture.
        assertEquals(VideoFit.NATURAL, restored.get("https://other.example").useVideoFit())
        assertEquals(VideoFit.NATURAL, restored.get("https://example.com:444").useVideoFit())

        // Clearing permissions or opening a private session is no reason to reshape the picture.
        restored.clearPermissions()
        assertTrue(restored.get("https://example.com").useVideoMirror())
        assertEquals(VideoFit.RATIO_3_4, restored.privateSession().get("https://example.com").useVideoFit())

        // Resetting the site is: the shape goes back to the source's own.
        restored.update("https://example.com") { SiteSettings() }
        assertNull(SiteSettingsRepository(context).get("https://example.com").videoFit)
    }

    @Test fun aStoredPictureShapeThisBuildCannotReadIsIgnoredRatherThanGuessedAt() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("site_settings", android.content.Context.MODE_PRIVATE)
        prefs.edit().putString(
            "sites",
            """{"https://example.com":{"videoFit":"RATIO_9_16","videoMirror":"yes"}}""",
        ).commit()
        val repo = SiteSettingsRepository(context)
        // A ratio this build does not offer and a mirror that is not a boolean both fall back to
        // the source's own picture, and unreadable values do not make the store unhealthy.
        assertFalse(repo.needsRepair.value)
        assertEquals(VideoFit.NATURAL, repo.get("https://example.com").useVideoFit())
        assertFalse(repo.get("https://example.com").useVideoMirror())
    }

    @Test fun privatePlaybackChoicesAreSavedForBothEnvironments() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val repo = SiteSettingsRepository(context)
        repo.update("https://example.com") { it.copy(enhancedPlayback = false) }
        val private = repo.privateSession()
        assertFalse(private.get("https://example.com").useEnhancedPlayback(true))
        private.update("https://example.com") { it.copy(enhancedPlayback = true) }
        assertTrue(private.get("https://example.com").useEnhancedPlayback(false))
        assertTrue(SiteSettingsRepository(context).get("https://example.com").useEnhancedPlayback(false))
    }

    @Test fun originsNormalizeDefaultPortsAndInternationalHostsWithoutSharingGrants() {
        assertEquals("https://example.com", SiteOrigin.of("HTTPS://Example.com:443/path?q=1"))
        assertEquals("http://example.com", SiteOrigin.of("http://example.com:80/"))
        assertEquals("https://example.com:444", SiteOrigin.of("https://example.com:444/"))
        assertEquals("https://xn--bcher-kva.de", SiteOrigin.of("https://bücher.de/read"))
        assertEquals("http://[::1]:8080", SiteOrigin.of("http://[::1]:8080/"))
        listOf("file:///tmp/a", "https://example.com:65536", "https://", "javascript:alert(1)").forEach {
            assertNull(it, SiteOrigin.of(it))
        }
        assertFalse(SiteOrigin.canRequestPermission("http://example.com"))
        assertTrue(SiteOrigin.canRequestPermission("http://127.0.0.1:8000"))
        assertFalse(SiteOrigin.canRequestPermission("http://localhost.example.com"))
    }

    @Test fun savedPermissionsStayWithinTheirOriginAndSurviveRepositoryRecreation() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val repo = SiteSettingsRepository(context)
        repo.update("https://example.com/path") { it.copy(camera = SitePermission.ALLOW, desktop = true, textZoom = 900) }
        val restored = SiteSettingsRepository(context)
        assertEquals(SitePermission.ALLOW, restored.get("https://example.com:443/other").camera)
        assertEquals(200, restored.get("https://example.com").textZoom)
        listOf("http://example.com", "https://sub.example.com", "https://example.com:444").forEach {
            assertEquals(SiteSettings(), restored.get(it))
        }
        restored.update("https://example.com") { SiteSettings() }
        assertTrue(SiteSettingsRepository(context).entries.value.isEmpty())
    }

    @Test fun privatePermissionsNeverChangeNormalPermissionsOrPersist() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val normal = SiteSettingsRepository(context)
        normal.update("https://example.com") { it.copy(camera = SitePermission.ALLOW, microphone = SitePermission.BLOCK, filtering = false) }
        val private = normal.privateSession()
        assertEquals(SitePermission.ASK, private.get("https://example.com").camera)
        assertEquals(SitePermission.BLOCK, private.get("https://example.com").microphone)
        assertFalse(private.get("https://example.com").filtering)
        private.update("https://private.example") { it.copy(location = SitePermission.ALLOW) }
        private.update("https://example.com") { SiteSettings() }
        assertEquals(SitePermission.ASK, SiteSettingsRepository(context).get("https://private.example").location)
        assertEquals(SitePermission.ALLOW, normal.get("https://example.com").camera)
        assertTrue(normal.get("https://example.com").filtering)
        assertFalse(normal.entries.value.containsKey("https://private.example"))
    }

    @Test fun privateDisplayChangesPreservePublicAndPrivatePermissions() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val normal = SiteSettingsRepository(context)
        normal.update("https://example.com") { it.copy(camera = SitePermission.ALLOW, externalApps = SitePermission.BLOCK) }
        val private = normal.privateSession()
        private.update("https://example.com") { it.copy(camera = SitePermission.BLOCK, externalApps = SitePermission.ALLOW,
            textZoom = 140, videoMirror = true) }
        val saved = SiteSettingsRepository(context).get("https://example.com")
        assertEquals(140, saved.textZoom)
        assertEquals(true, saved.videoMirror)
        assertEquals(SitePermission.ALLOW, saved.camera)
        assertEquals(SitePermission.BLOCK, saved.externalApps)
        assertEquals(SitePermission.BLOCK, private.get("https://example.com").camera)
        assertEquals(SitePermission.ALLOW, private.get("https://example.com").externalApps)
    }

    @Test fun concurrentChangesDoNotLoseOtherPermissionsAndClearingPreservesPagePreferences() = runBlocking {
        val repo = SiteSettingsRepository(RuntimeEnvironment.getApplication())
        SiteCapability.entries.map { capability -> async {
            repo.update("https://example.com") { it.withPermission(capability, SitePermission.ALLOW) }
        } }.awaitAll()
        assertTrue(SiteCapability.entries.all { repo.get("https://example.com").permission(it) == SitePermission.ALLOW })
        repo.update("https://example.com") { it.copy(javaScript = false) }
        repo.clearPermissions()
        assertFalse(repo.get("https://example.com").javaScript)
        assertTrue(SiteCapability.entries.all { repo.get("https://example.com").permission(it) == SitePermission.ASK })
    }

    @Test fun aPerSiteUserAgentSurvivesReloadAndBlankOrOversizedValuesAreDropped() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val repo = SiteSettingsRepository(context)
        repo.update("https://ua.example.com") { it.copy(userAgent = "  CustomUA/1.0  ") }
        assertEquals("CustomUA/1.0", repo.get("https://ua.example.com").userAgent)

        val reloaded = SiteSettingsRepository(context)
        assertEquals("CustomUA/1.0", reloaded.get("https://ua.example.com").userAgent)

        reloaded.update("https://ua.example.com") { it.copy(userAgent = "   ") }
        assertEquals(null, reloaded.get("https://ua.example.com").userAgent)

        reloaded.update("https://ua.example.com") { it.copy(userAgent = "x".repeat(513)) }
        assertEquals(null, reloaded.get("https://ua.example.com").userAgent)

        // A pasted line break is not a valid UA; it must not become a silent default either.
        reloaded.update("https://ua.example.com") { it.copy(userAgent = "Line\nBreak") }
        assertEquals(null, reloaded.get("https://ua.example.com").userAgent)
    }

    @Test fun aJsonNullUserAgentIsNotTheStringNull() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("site_settings", android.content.Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putString(
            "sites",
            """{"https://null.example.com":{"userAgent":null}}""",
        ).commit())
        val repo = SiteSettingsRepository(context)
        assertNull(repo.get("https://null.example.com").userAgent)
    }
}
