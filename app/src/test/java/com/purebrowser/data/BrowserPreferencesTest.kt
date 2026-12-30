package com.purebrowser.data

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.purebrowser.core.PlaybackSpeed
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BrowserPreferencesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    @Before fun clear() { context.getSharedPreferences("browser_preferences", Context.MODE_PRIVATE).edit().clear().commit() }

    @Test fun damagedClearScopePausesDeletionWithoutLosingOtherPreferences() {
        val prefs = context.getSharedPreferences("browser_preferences", Context.MODE_PRIVATE)
        val repository = BrowserPreferencesRepository(context)
        for (raw in listOf("{", "{}", """{"types":["OLD"],"historyPeriod":"ALL"}""")) {
            prefs.edit().putString("clear_scope", raw).putBoolean("clear_on_exit", true)
                .putBoolean("bottom_address_bar", true).commit()
            val value = repository.load()
            assertTrue(repository.clearScopeDamaged)
            assertFalse(value.clearOnExit)
            assertTrue(value.clearScope.types.isEmpty())
            assertTrue(value.bottomAddressBar)
        }
        prefs.edit().remove("clear_scope").commit()
        assertFalse(repository.clearScopeDamaged)
        assertEquals(com.purebrowser.privacy.ClearDataRequest(), repository.load().clearScope)
    }

    @Test fun savingUnrelatedPreferencesPreservesDamagedClearScopeUntilExplicitRecovery() {
        val prefs = context.getSharedPreferences("browser_preferences", Context.MODE_PRIVATE)
        val repository = BrowserPreferencesRepository(context)
        prefs.edit().putString("clear_scope", "{corrupt").putBoolean("clear_on_exit", true).commit()
        val loaded = repository.load()
        assertTrue(repository.clearScopeDamaged)
        assertFalse(loaded.clearOnExit)

        // Saving unrelated settings via saveChanged and update must not overwrite the damaged raw value.
        repository.saveChanged(loaded, loaded.copy(theme = ThemeMode.DARK))
        assertTrue(repository.clearScopeDamaged)
        assertEquals("{corrupt", prefs.getString("clear_scope", null))
        assertEquals(ThemeMode.DARK, repository.load().theme)
        assertFalse(repository.load().clearOnExit)

        repository.update({ it.copy(bottomAddressBar = true) })
        assertTrue(repository.clearScopeDamaged)
        assertEquals("{corrupt", prefs.getString("clear_scope", null))
        assertTrue(repository.load().bottomAddressBar)
        assertFalse(repository.load().clearOnExit)

        // Explicit recovery replaces clear_scope cleanly.
        val recoveredScope = com.purebrowser.privacy.ClearDataRequest(setOf(com.purebrowser.privacy.ClearDataType.COOKIES))
        repository.saveChanged(repository.load(), repository.load().copy(clearScope = recoveredScope, clearOnExit = true))
        assertFalse(repository.clearScopeDamaged)
        assertTrue(repository.load().clearOnExit)
        assertEquals(recoveredScope, repository.load().clearScope)
    }

    @Test fun secureDnsIsOptInAndSurvivesIndependentPreferenceUpdates() {
        val repository = BrowserPreferencesRepository(context)
        val base = repository.load()
        assertFalse(base.secureDns.enabled)
        val dns = com.purebrowser.network.SecureDnsSettings(true, com.purebrowser.network.SecureDnsProvider.ALIYUN)
        repository.saveChanged(base, base.copy(secureDns = dns), confirmed = true)
        repository.saveChanged(base, base.copy(theme = ThemeMode.DARK), confirmed = true)
        assertEquals(dns, BrowserPreferencesRepository(context).load().secureDns)
        assertEquals(ThemeMode.DARK, repository.load().theme)
    }

    @Test fun changingDnsTogglePreservesAnImportedProvider() {
        val context = RuntimeEnvironment.getApplication()
        val repository = BrowserPreferencesRepository(context)
        val base = repository.load()
        val imported = base.secureDns.copy(provider = com.purebrowser.network.SecureDnsProvider.CUSTOM,
            customUrl = "https://resolver.example/dns-query", customBootstrap = "192.0.2.1",
            scope = com.purebrowser.network.SecureDnsScope.EXCLUDE, domains = "example.com\nservice.lan")
        repository.save(base.copy(secureDns = imported))
        repository.saveChanged(base, base.copy(secureDns = base.secureDns.copy(enabled = !base.secureDns.enabled)))
        assertEquals(imported.copy(enabled = !base.secureDns.enabled), repository.load().secureDns)
    }

    @Test fun settingsSurviveRepositoryRecreation() {
        val selected = BrowserPreferences(ThemeMode.DARK, VideoPreferences(
            verticalGestures = false, boostRate = 3f, preferredSpeed = 1.5f,
        ))
        BrowserPreferencesRepository(context).save(selected)
        assertEquals(selected, BrowserPreferencesRepository(context).load())
    }

    @Test fun privacyOptionsPreserveConcurrentChangesAndSurviveRestart() {
        val repository = BrowserPreferencesRepository(context)
        val base = repository.load()
        assertFalse(base.clearOnExit)
        assertFalse(base.blockThirdPartyCookies)
        repository.saveChanged(base, base.copy(clearOnExit = true))
        repository.saveChanged(base, base.copy(blockThirdPartyCookies = true))
        assertEquals(base.copy(clearOnExit = true, blockThirdPartyCookies = true),
            BrowserPreferencesRepository(context).load())
    }

    @Test fun cleanupScopeSurvivesRestartAndUnrelatedChangesAndEmptySelectionDisablesExit() {
        val repository = BrowserPreferencesRepository(context)
        val base = repository.load()
        val scope = com.purebrowser.privacy.ClearDataRequest(setOf(com.purebrowser.privacy.ClearDataType.COOKIES),
            com.purebrowser.privacy.HistoryPeriod.DAY)
        repository.saveChanged(base, base.copy(clearScope = scope, clearOnExit = true))
        repository.saveChanged(base, base.copy(theme = ThemeMode.LIGHT))
        assertEquals(scope, BrowserPreferencesRepository(context).load().clearScope)
        val empty = repository.update({ it.copy(clearScope = scope.copy(types = emptySet())) })
        assertFalse(empty.clearOnExit)
        assertEquals(empty, repository.load())
    }

    @Test fun invalidSpeedSelectionsFallBackToSupportedValues() {
        val saved = BrowserPreferencesRepository(context).save(BrowserPreferences(video = VideoPreferences(
            boostRate = Float.NaN, preferredSpeed = 100f,
        )))
        assertEquals(2f, saved.video.boostRate, 0f)
        assertEquals(1f, saved.video.preferredSpeed, 0f)
        assertEquals(saved, BrowserPreferencesRepository(context).load())
    }

    @Test fun aMigrationReadMapsAnExplicitlyDisabledRememberSwitchToNormalSpeed() {
        val prefs = context.getSharedPreferences("browser_preferences", Context.MODE_PRIVATE)
        val repository = BrowserPreferencesRepository(context)
        // The old release kept the chosen speed after the switch went off and never applied it, so
        // the exported value is the normal one; only the exported value changes.
        for (saved in listOf(1.5f, 0.8f, 2f)) {
            prefs.edit().putBoolean("video_remember_speed", false).putFloat("video_speed", saved).commit()
            assertEquals(PlaybackSpeed.DEFAULT, repository.loadForMigration().video.preferredSpeed, 0f)
            assertEquals(saved, repository.load().video.preferredSpeed, 0f)
        }
        // A switch that is on, absent or not a saved boolean says nothing about the saved speed.
        prefs.edit().putBoolean("video_remember_speed", true).putFloat("video_speed", 1.5f).commit()
        assertEquals(1.5f, repository.loadForMigration().video.preferredSpeed, 0f)
        prefs.edit().remove("video_remember_speed").commit()
        assertEquals(1.5f, repository.loadForMigration().video.preferredSpeed, 0f)
        prefs.edit().putString("video_remember_speed", "false").commit()
        assertEquals(1.5f, repository.loadForMigration().video.preferredSpeed, 0f)
        // An off switch without a usable saved speed keeps the existing fallback.
        prefs.edit().putBoolean("video_remember_speed", false).remove("video_speed").commit()
        assertEquals(PlaybackSpeed.DEFAULT, repository.loadForMigration().video.preferredSpeed, 0f)
        prefs.edit().putFloat("video_speed", 100f).commit()
        assertEquals(PlaybackSpeed.DEFAULT, repository.loadForMigration().video.preferredSpeed, 0f)
    }

    @Test fun unknownThemeFromLaterVersionDoesNotPreventStartup() {
        context.getSharedPreferences("browser_preferences", Context.MODE_PRIVATE).edit().putString("theme", "FUTURE_THEME").commit()
        assertEquals(ThemeMode.SYSTEM, BrowserPreferencesRepository(context).load().theme)
    }

    @Test fun startupUpdateChecksStayOnUntilTheUserTurnsThemOff() {
        assertTrue(BrowserPreferencesRepository(context).load().autoCheckUpdates)
        BrowserPreferencesRepository(context).save(BrowserPreferences(autoCheckUpdates = false))
        assertFalse(BrowserPreferencesRepository(context).load().autoCheckUpdates)
    }

    @Test fun addressBarDefaultsToTopAndPreservesAnExplicitBottomPreference() {
        assertFalse(BrowserPreferences().bottomAddressBar)
        assertFalse(BrowserPreferencesRepository(context).load().bottomAddressBar)
        BrowserPreferencesRepository(context).save(BrowserPreferences(bottomAddressBar = true))
        assertTrue(BrowserPreferencesRepository(context).load().bottomAddressBar)
    }

    @Test fun fixedTopBarIsOptInAndSurvivesUnrelatedPreferenceChanges() {
        val repository = BrowserPreferencesRepository(context)
        val before = repository.load()
        assertFalse(before.fixedTopBar)
        repository.saveChanged(before, before.copy(fixedTopBar = true))
        repository.saveChanged(before, before.copy(bottomAddressBar = true))
        val restored = BrowserPreferencesRepository(context).load()
        assertTrue(restored.fixedTopBar)
        assertTrue(restored.bottomAddressBar)
    }

    @Test fun pullToRefreshIsOptInSurvivesRestartAndKeepsConcurrentChanges() {
        val repository = BrowserPreferencesRepository(context)
        val before = repository.load()
        assertFalse("A fresh install must not pull to refresh", before.pullToRefresh)
        // A preference file written before the switch existed has no key and stays off.
        context.getSharedPreferences("browser_preferences", Context.MODE_PRIVATE)
            .edit().putBoolean("bottom_address_bar", true).commit()
        assertFalse(BrowserPreferencesRepository(context).load().pullToRefresh)
        repository.saveChanged(before, before.copy(pullToRefresh = true))
        repository.saveChanged(before, before.copy(theme = ThemeMode.DARK))
        val enabled = BrowserPreferencesRepository(context).load()
        assertTrue(enabled.pullToRefresh)
        assertEquals(ThemeMode.DARK, enabled.theme)
        assertTrue(enabled.bottomAddressBar)
        repository.save(repository.load().copy(pullToRefresh = false))
        assertFalse(BrowserPreferencesRepository(context).load().pullToRefresh)
    }

    @Test fun incognitoWishDefaultsOffSurvivesRecreationAndRoundTripsThroughBothWriters() {
        assertFalse(BrowserPreferencesRepository(context).load().incognitoEnabled)
        // saveIncognitoEnabled is the mode-switch path: it must report a confirmed write.
        assertTrue(BrowserPreferencesRepository(context).saveIncognitoEnabled(true))
        assertTrue(BrowserPreferencesRepository(context).load().incognitoEnabled)
        // A full save() through other settings keeps the persisted wish when the caller
        // copies the current in-memory preferences, as the settings UI does.
        val repository = BrowserPreferencesRepository(context)
        repository.save(repository.load().copy(bottomAddressBar = true))
        assertTrue(BrowserPreferencesRepository(context).load().incognitoEnabled)
        assertTrue(repository.saveIncognitoEnabled(false))
        assertFalse(BrowserPreferencesRepository(context).load().incognitoEnabled)
    }

    @Test fun aUiChangeCannotRevertAFieldCommittedByASettingsImport() {
        val repository = BrowserPreferencesRepository(context)
        val base = repository.load()
        // Simulate the import committing the theme while the sheet still holds `base`.
        repository.update({ it.copy(theme = ThemeMode.DARK) }, confirmed = true)
        val merged = repository.saveChanged(base, base.copy(bottomAddressBar = true))
        assertEquals(ThemeMode.DARK, merged.theme)
        assertTrue(merged.bottomAddressBar)
        assertEquals(ThemeMode.DARK, repository.load().theme)
        assertTrue(repository.load().bottomAddressBar)
    }

    @Test fun searchSuggestionsDefaultOnAndPrivateDefaultsOff() {
        val defaults = BrowserPreferencesRepository(context).load()
        assertTrue(defaults.bookmarkSuggestionsEnabled)
        assertTrue(defaults.historySuggestionsEnabled)
        assertTrue(defaults.searchSuggestionsEnabled)
        assertFalse(defaults.privateSearchSuggestionsEnabled)
        val repository = BrowserPreferencesRepository(context)
        repository.save(
            repository.load().copy(
                bookmarkSuggestionsEnabled = false,
                historySuggestionsEnabled = false,
                searchSuggestionsEnabled = false,
                privateSearchSuggestionsEnabled = true,
            ),
        )
        val reloaded = BrowserPreferencesRepository(context).load()
        assertFalse(reloaded.bookmarkSuggestionsEnabled)
        assertFalse(reloaded.historySuggestionsEnabled)
        assertFalse(reloaded.searchSuggestionsEnabled)
        assertTrue(reloaded.privateSearchSuggestionsEnabled)
    }

    @Test fun normalAndPrivateSuggestionSwitchesAreIndependent() {
        val preferences = BrowserPreferences(
            searchSuggestionsEnabled = false,
            privateSearchSuggestionsEnabled = true,
        )
        assertFalse(preferences.onlineSuggestionsEnabled(isIncognito = false))
        assertTrue(preferences.onlineSuggestionsEnabled(isIncognito = true))
        assertTrue(preferences.copy(searchSuggestionsEnabled = true).onlineSuggestionsEnabled(false))
        assertFalse(preferences.copy(privateSearchSuggestionsEnabled = false).onlineSuggestionsEnabled(true))
    }

    @Test fun failedFullscreenExitStaysEffectiveAfterAnotherPreferenceSave() {
        val repository = BrowserPreferencesRepository(context)
        assertTrue(repository.saveBrowserFullscreenEnabled(true))
        val session = FullscreenPreferenceState()
        session.request(false)
        val before = session.effective(repository.load())
        assertFalse(before.browserFullscreenEnabled)

        val written = repository.saveChanged(before, before.copy(bottomAddressBar = true))

        assertTrue(written.browserFullscreenEnabled)
        assertFalse(session.effective(written).browserFullscreenEnabled)
    }

    @Test fun fullscreenPreferenceRoundTripsAndReportsItsWrite() {
        val repository = BrowserPreferencesRepository(context)
        assertFalse(repository.load().browserFullscreenEnabled)
        assertTrue(repository.saveBrowserFullscreenEnabled(true))
        assertTrue(repository.load().browserFullscreenEnabled)
        assertTrue(repository.saveBrowserFullscreenEnabled(false))
        assertFalse(repository.load().browserFullscreenEnabled)
        // The whole-preference save carries the field as well.
        repository.save(BrowserPreferences(browserFullscreenEnabled = true))
        assertTrue(repository.load().browserFullscreenEnabled)
    }

    @Test fun uiReadsThePreviousSnapshotWhileChangeListenersAwaitTheDiskResult() = runBlocking {
        val actual = context.getSharedPreferences("browser_preferences", Context.MODE_PRIVATE)
        val reader = BrowserPreferencesRepository(context)
        val before = reader.load()
        val target = before.copy(incognitoEnabled = true, secureDns = before.secureDns.copy(enabled = true))
        for (succeed in listOf(false, true)) {
            val published = CountDownLatch(1)
            val finish = CountDownLatch(1)
            val slow = object : SharedPreferences by actual {
                override fun edit(): SharedPreferences.Editor {
                    val editor = actual.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun commit(): Boolean {
                            // Android changes its memory first, even when the disk write fails.
                            editor.apply()
                            if (published.count == 0L) return true // rollback
                            published.countDown()
                            check(finish.await(5, TimeUnit.SECONDS))
                            return succeed
                        }
                    }
                }
            }
            val writer = BrowserPreferencesRepository(object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = slow
            })
            val pool = Executors.newSingleThreadExecutor()
            try {
                val saving = pool.submit<Boolean> { runCatching { writer.save(target, confirmed = true) }.isSuccess }
                assertTrue(published.await(5, TimeUnit.SECONDS))
                assertTrue(actual.getBoolean("incognito_enabled", false))
                assertEquals(before, reader.load())
                assertFalse(saving.isDone)
                val change = async(start = CoroutineStart.UNDISPATCHED) { reader.loadAfterChange() }
                assertFalse(change.isCompleted)
                finish.countDown()
                assertEquals(succeed, saving.get(5, TimeUnit.SECONDS))
                val expected = if (succeed) target else before
                assertEquals(expected, change.await())
                assertEquals(expected, reader.load())
            } finally {
                finish.countDown()
                pool.shutdownNow()
            }
        }
    }

    @Test fun failedIncognitoCommitRestoresTheValueSeenByRepositoryReloads() {
        val actual = context.getSharedPreferences("browser_preferences", Context.MODE_PRIVATE)
        val failing = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                object : SharedPreferences by actual {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = actual.edit()
                        return Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader,
                            arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
                            if (method.name == "commit") {
                                editor.apply()
                                false
                            } else {
                                val result = method.invoke(editor, *(args ?: emptyArray()))
                                if (result is SharedPreferences.Editor) proxy else result
                            }
                        } as SharedPreferences.Editor
                    }
                }
        }
        assertFalse(BrowserPreferencesRepository(failing).saveIncognitoEnabled(true))
        assertFalse(BrowserPreferencesRepository(context).load().incognitoEnabled)
    }

    @Test fun failedFullscreenCommitRestoresTheValueSeenByRepositoryReloads() {
        val actual = context.getSharedPreferences("browser_preferences", Context.MODE_PRIVATE)
        val failing = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                object : SharedPreferences by actual {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = actual.edit()
                        return Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader,
                            arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
                            if (method.name == "commit") {
                                // Android publishes to memory even when writing to disk fails.
                                editor.apply()
                                false
                            } else {
                                val result = method.invoke(editor, *(args ?: emptyArray()))
                                if (result is SharedPreferences.Editor) proxy else result
                            }
                        } as SharedPreferences.Editor
                    }
                }
        }
        val repository = BrowserPreferencesRepository(failing)
        assertFalse(repository.saveBrowserFullscreenEnabled(true))
        assertFalse(BrowserPreferencesRepository(context).load().browserFullscreenEnabled)
        actual.edit().putBoolean("browser_fullscreen_enabled", true).commit()
        assertFalse(repository.saveBrowserFullscreenEnabled(false))
        assertTrue(BrowserPreferencesRepository(context).load().browserFullscreenEnabled)
    }
}
