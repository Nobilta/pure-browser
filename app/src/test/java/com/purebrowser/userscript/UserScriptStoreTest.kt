package com.purebrowser.userscript

import android.app.Application
import android.content.Context
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UserScriptStoreTest {
    private lateinit var context: Context
    private lateinit var store: UserScriptStore
    private val source = "// ==UserScript==\n// @name Test\n// @namespace tests\n// @match *://*/*\n// @grant GM_getValue\n// @grant GM_setValue\n// @grant GM_deleteValue\n// ==/UserScript==\n"

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "userscripts").deleteRecursively()
        store = UserScriptStore(context)
    }

    @Test fun installPersistsSourceAndSettings() = runBlocking {
        val largeSource = source + "/*" + "x".repeat(1024 * 1024 + 1) + "*/"
        val script = store.install(largeSource, "https://example.com/test.user.js")
        store.setEnabled(script.metadata.id, false)
        val reopened = UserScriptStore(context).also { it.initialize() }.scripts.value.single()
        assertEquals(largeSource, reopened.source)
        assertEquals("https://example.com/test.user.js", reopened.sourceUrl)
        assertFalse(reopened.enabled)
    }

    @Test fun aSingleScriptCanUseTheLibraryBudgetAndOverflowPreservesIt() = runBlocking {
        val fullSource = source + "//" + "x".repeat(UserScriptStore.MAX_TOTAL_BYTES - source.toByteArray().size - 2)
        val script = store.install(fullSource, null)
        assertEquals(UserScriptStore.MAX_TOTAL_BYTES, script.source.toByteArray().size)
        try {
            store.install(fullSource + "x", null)
            fail("The library budget must still apply to replacements")
        } catch (_: IllegalArgumentException) {
            assertEquals(script, store.scripts.value.single())
        }
        val reopened = UserScriptStore(context).also { it.initialize() }
        assertFalse(reopened.loadFailed)
        assertEquals(script, reopened.scripts.value.single())
    }

    @Test fun escapedManifestCannotExceedTheReloadLimit() = runBlocking {
        // Valid JS comments can contain C0 characters; JSON expands each one to six bytes.
        fun comment(length: Int) = "/*" + "\u0001".repeat(length) + "*/"
        // Reach the same near-limit manifest in one write instead of rewriting it six times.
        store.install(source + comment(3_600_000), null)
        val previous = store.scripts.value
        try {
            store.install(source.replace("@name Test", "@name Overflow") + comment(600_000), null)
            fail("An unreadable manifest must not replace the saved library")
        } catch (_: IllegalArgumentException) {
            assertEquals(previous, store.scripts.value)
        }
        val reopened = UserScriptStore(context).also { it.initialize() }
        assertFalse(reopened.loadFailed)
        assertEquals(previous, reopened.scripts.value)
    }

    @Test fun queuedPrivateWriteCannotEnterTheNextSession() = runBlocking {
        val id = store.install(source, null).metadata.id
        store.beginPrivateSession()
        val mutexField = UserScriptStore::class.java.getDeclaredField("mutex").apply { isAccessible = true }
        val mutex = mutexField.get(store) as Mutex
        mutex.lock()
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            store.changeValue(id, "set", "oldSession", "secret", session = store.privateSession)
        }
        store.endPrivateSession()
        store.beginPrivateSession()
        mutex.unlock()
        assertFalse(pending.await())
        assertEquals("{}", store.valuesFor(id, private = true))
        assertFalse(File(context.filesDir, "userscripts/$id.values.json").exists())
    }

    @Test fun replacementPreservesValuesAndEnableState() = runBlocking {
        val script = store.install(source, null)
        assertTrue(store.changeValue(script.metadata.id, "set", "count", 17))
        store.setEnabled(script.metadata.id, false)
        val replacement = source + "/*" + "汉😀".repeat(180_000) + "*/\nconsole.log('version two');"
        store.install(replacement, null)
        val reopened = UserScriptStore(context).also { it.initialize() }.scripts.value.single()
        assertEquals(replacement, reopened.source)
        assertEquals(17, JSONObject(reopened.values).getInt("count"))
        assertFalse(reopened.enabled)
    }

    @Test fun removingInAPrivateSessionDropsItsValues() = runBlocking {
        val script = store.install(source, null)
        store.beginPrivateSession()
        assertTrue(store.changeValue(script.metadata.id, "set", "count", 41, session = store.privateSession))
        assertEquals(41, JSONObject(store.valuesFor(script.metadata.id, private = true)).getInt("count"))
        store.remove(script.metadata.id)
        // The script is gone, so the session map must not still hold state for its id: reinstalling
        // the same script in this session starts from nothing.
        assertEquals("{}", store.valuesFor(script.metadata.id, private = true))
        store.endPrivateSession()
    }

    @Test fun disableAndPermissionRevocationStopWrites() = runBlocking {
        val id = store.install(source, null).metadata.id
        store.setEnabled(id, false)
        assertFalse(store.changeValue(id, "set", "secret", "bad"))
        store.setEnabled(id, true)
        store.install(source.replace("// @grant GM_setValue\n", ""), null)
        assertFalse(store.changeValue(id, "set", "secret", "bad"))
        assertEquals("{}", store.scripts.value.single().values)
    }

    @Test fun valuesAreIsolatedAndRemovalClearsThem() = runBlocking {
        val first = store.install(source, null).metadata.id
        val other = store.install(source.replace("@name Test", "@name Other"), null).metadata.id
        assertTrue(store.changeValue(first, "set", "answer", 42))
        assertEquals("{}", store.scripts.value.find { it.metadata.id == other }!!.values)
        store.remove(first)
        assertEquals("{}", store.install(source, null).values)
    }

    @Test fun unsupportedScriptsCannotBeEnabled() = runBlocking {
        val script = store.install(source.replace("GM_getValue", "GM_webRequest"), null)
        assertFalse(script.enabled)
        store.setEnabled(script.metadata.id, true)
        assertFalse(store.scripts.value.single().enabled)
    }

    @Test fun bulkWritesAreAtomicAndHonorTheirOwnGrants() = runBlocking {
        val id = store.install(source.replace("// ==/UserScript==", "// @grant GM_setValues\n// @grant GM_deleteValues\n// ==/UserScript=="), null).metadata.id
        assertTrue(store.changeValue(id, "setMany", "", JSONObject().put("one", 1).put("two", JSONObject.NULL)))
        assertFalse(store.changeValue(id, "setMany", "", JSONObject().put("one", 9).put("x".repeat(257), 2)))
        val saved = JSONObject(store.valuesFor(id, false))
        assertEquals(1, saved.getInt("one")); assertTrue(saved.isNull("two")); assertEquals(2, saved.length())
        assertTrue(store.changeValue(id, "deleteMany", "", org.json.JSONArray().put("one").put("one")))
        assertFalse(JSONObject(store.valuesFor(id, false)).has("one"))
        store.install(source, null)
        assertFalse(store.changeValue(id, "setMany", "", JSONObject().put("one", 2)))
    }

    @Test fun changeEventsRetainOwnerAndSessionForCrossDocumentIsolation() = runBlocking {
        val id = store.install(source, null).metadata.id
        val owner = Any()
        val events = mutableListOf<UserScriptStore.ValueChange>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            store.changes.collect { events += it }
        }
        try {
            assertTrue(store.changeValue(id, "set", "key", "normal", owner = owner))
            store.beginPrivateSession()
            val session = store.privateSession
            assertTrue(store.changeValue(id, "set", "key", "private", session = session, owner = owner))
            kotlinx.coroutines.yield()
            assertEquals(2, events.size)
            assertNull(events[0].session); assertSame(session, events[1].session)
            assertSame(owner, events[0].owner); assertSame(owner, events[1].owner)
            assertEquals("normal", events[0].value); assertEquals("private", events[1].value)
            assertNull(events[1].old)
        } finally { collector.cancel() }
    }

    @Test fun commitSequencesAdvancePerAtomicCommitAndBatchSharesOneSequence() = runBlocking {
        store.initialize()
        val id = store.install(source.replace("// ==/UserScript==", "// @grant GM_setValues\n// ==/UserScript=="), null).metadata.id
        val events = mutableListOf<UserScriptStore.ValueChange>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            store.changes.collect { events += it }
        }
        try {
            val first = store.changeValueCommit(id, "set", "count", 9)
            assertEquals(1L, first)
            // Boolean API stays compatible for callers that do not need the sequence.
            assertTrue(store.changeValue(id, "set", "count", 10))
            val batch = store.changeValueCommit(id, "setMany", "", JSONObject().put("a", 1).put("b", 2))
            assertEquals(3L, batch)
            assertEquals(0L, store.changeValueCommit(id, "other", "count", 1))
            assertEquals(0L, store.changeValueCommit(id, "set", "tooBig", "x".repeat(UserScriptStore.MAX_VALUES_BYTES)))
            assertFalse(store.changeValue(id, "set", "k".repeat(257), 1))

            store.beginPrivateSession()
            val session = store.privateSession
            val privateSeq = store.changeValueCommit(id, "set", "count", 77, session = session)
            assertEquals(4L, privateSeq)
            assertEquals(10, JSONObject(store.valuesFor(id, false)).getInt("count"))
            assertEquals(77, JSONObject(store.valuesFor(id, true)).getInt("count"))

            kotlinx.coroutines.withTimeout(5_000) { while (events.size < 5) kotlinx.coroutines.yield() }
            assertEquals(listOf(1L, 2L, 3L, 3L, 4L), events.map { it.commitSeq })
            val batchEvents = events.filter { it.key == "a" || it.key == "b" }
            assertEquals(2, batchEvents.size)
            assertTrue(batchEvents.all { it.commitSeq == batch })
            assertSame(session, events.last().session)
        } finally { collector.cancel() }
    }

    @Test fun storageLimitsPreservePreviousValues() = runBlocking {
        val id = store.install(source, null).metadata.id
        assertTrue(store.changeValue(id, "set", "okay", "kept"))
        assertFalse(store.changeValue(id, "set", "large", "x".repeat(UserScriptStore.MAX_VALUES_BYTES)))
        assertFalse(store.changeValue(id, "set", "k".repeat(257), "bad"))
        assertFalse(store.changeValue(id, "other", "okay", "bad"))
        assertEquals("kept", JSONObject(store.scripts.value.single().values).getString("okay"))
    }

    @Test fun corruptManifestIsPreservedAndNotOverwritten() = runBlocking {
        val file = File(context.filesDir, "userscripts/scripts.json")
        file.parentFile!!.mkdirs()
        file.writeText("{ damaged")
        store.initialize()
        assertTrue(store.loadFailed)
        assertTrue(runCatching { store.install(source, null) }.isFailure)
        assertEquals("{ damaged", file.readText())
    }

    @Test fun corruptValuesArePreservedAndNotTreatedAsEmptyStorage() = runBlocking {
        val id = store.install(source, null).metadata.id
        assertTrue(store.changeValue(id, "set", "saved", "original"))
        val file = File(context.filesDir, "userscripts/$id.values.json")
        val original = file.readText()
        file.writeText("{ damaged")

        val reopened = UserScriptStore(context).also { it.initialize() }
        assertFalse(reopened.changeValue(id, "set", "next", "replacement"))
        assertTrue(reopened.loadFailed)
        assertTrue(runCatching { reopened.install(source, null) }.isFailure)
        assertEquals("{ damaged", file.readText())

        file.writeText(original)
        val recovered = UserScriptStore(context).also { it.initialize() }
        assertFalse(recovered.loadFailed)
        assertEquals("original", JSONObject(recovered.valuesFor(id, private = false)).getString("saved"))
    }

    @Test fun valuesRecoverFromAnAtomicBackupWhenTheMainFileIsMissing() = runBlocking {
        val id = store.install(source, null).metadata.id
        assertTrue(store.changeValue(id, "set", "saved", "original"))
        val file = File(context.filesDir, "userscripts/$id.values.json")
        assertTrue(file.renameTo(File(file.path + ".bak")))

        val reopened = UserScriptStore(context).also { it.initialize() }
        assertFalse(reopened.loadFailed)
        assertEquals("original", JSONObject(reopened.valuesFor(id, private = false)).getString("saved"))
    }

    @Test fun privateWritesStayInMemoryAndNeverTouchTheFile() = runBlocking {
        val id = store.install(source, null).metadata.id
        // A private session's write is accepted, but it must not reach the saved values: the whole
        // point is that the next normal session cannot read what a script wrote while private.
        assertTrue(store.changeValue(id, "set", "seen", "private", session = store.privateSession))
        assertEquals("private", JSONObject(store.valuesFor(id, private = true)).getString("seen"))
        assertEquals("{ }".replace(" ", ""), store.valuesFor(id, private = false))
        assertFalse(File(context.filesDir, "userscripts/$id.values.json").exists())
        // Reopening the store must not resurrect it either.
        val reopened = UserScriptStore(context).also { it.initialize() }
        assertEquals("{}", reopened.valuesFor(id, private = false))
        assertEquals("{}", reopened.valuesFor(id, private = true))
    }

    @Test fun endingAPrivateSessionDropsItsValues() = runBlocking {
        val id = store.install(source, null).metadata.id
        assertTrue(store.changeValue(id, "set", "token", "abc", session = store.privateSession))
        store.endPrivateSession()
        assertEquals("{}", store.valuesFor(id, private = true))
        // And the normal values were never involved in the first place.
        assertTrue(store.changeValue(id, "set", "kept", "normal"))
        assertTrue(store.changeValue(id, "set", "gone", "private", session = store.privateSession))
        store.beginPrivateSession()
        assertEquals("normal", JSONObject(store.valuesFor(id, private = false)).getString("kept"))
        assertEquals("{}", store.valuesFor(id, private = true))
    }

    @Test fun aPrivateWriteAnnouncesThatInjectedValuesChanged() = runBlocking {
        val id = store.install(source, null).metadata.id
        val before = store.programs.value
        // The runtime caches one injected program per script and only rebuilds when its inputs
        // change. A private write changes the values but leaves every script equal, so the store has
        // to raise its own signal or the next document keeps the value from before the write.
        assertTrue(store.changeValue(id, "set", "seen", "private", session = store.privateSession))
        assertEquals(before + 1, store.programs.value)
        // Starting or ending a session changes them too, in the direction of "nothing is stored".
        store.endPrivateSession()
        assertEquals(before + 2, store.programs.value)
        store.beginPrivateSession()
        assertEquals(before + 3, store.programs.value)
        // A normal write changes the script list itself, which the runtime already watches.
        val listed = store.programs.value
        assertTrue(store.changeValue(id, "set", "saved", 1))
        assertEquals(listed, store.programs.value)
    }

    @Test fun privateWritesRespectTheSameGrantsAndLimits() = runBlocking {
        val id = store.install(source, null).metadata.id
        store.setEnabled(id, false)
        assertFalse(store.changeValue(id, "set", "k", "v", session = store.privateSession))
        store.setEnabled(id, true)
        assertFalse(store.changeValue(id, "set", "k".repeat(257), "v", session = store.privateSession))
        assertFalse(store.changeValue(id, "set", "large", "x".repeat(UserScriptStore.MAX_VALUES_BYTES), session = store.privateSession))
        store.install(source.replace("// @grant GM_setValue\n", ""), null)
        assertFalse(store.changeValue(id, "set", "k", "v", session = store.privateSession))
    }

    @Test fun prototypeKeysAreOrdinaryJsonData() = runBlocking {
        val id = store.install(source, null).metadata.id
        assertTrue(store.changeValue(id, "set", "__proto__", JSONObject().put("safe", true)))
        assertTrue(JSONObject(store.scripts.value.single().values).getJSONObject("__proto__").getBoolean("safe"))
        assertTrue(store.changeValue(id, "delete", "__proto__", null))
        assertEquals("{}", store.scripts.value.single().values)
    }

    @Test fun thePrivateMapIsTheOnlyThingAPrivateWriteTouches() = runBlocking {
        val script = store.install(source, null)
        val id = script.metadata.id
        assertTrue(store.changeValue(id, "set", "count", 3))
        store.beginPrivateSession()
        // The session starts from nothing, not from the saved value, and the write lands only in
        // the session map: the file and the script object the next normal session would read are
        // both untouched, which is the boundary the whole change is about.
        assertEquals("{}", store.valuesFor(id, private = true))
        assertTrue(store.changeValue(id, "set", "count", 7, session = store.privateSession))
        assertEquals(7, JSONObject(store.valuesFor(id, private = true)).getInt("count"))
        assertEquals(3, JSONObject(store.valuesFor(id, private = false)).getInt("count"))
    }

    @Test fun replacingTheSameScriptIdKeepsPrivateValuesOnlyForTheCurrentPrivateSession() = runBlocking {
        val script = store.install(source, null)
        val id = script.metadata.id
        store.beginPrivateSession()
        assertTrue(store.changeValue(id, "set", "privateOnly", "session-secret", session = store.privateSession))
        val replacement = source + "// replacement body\n"
        val replaced = store.install(replacement, null)
        // Same @name and @namespace keeps the identity, so the session's private values still
        // belong to this script while the session lasts, and only to the in-memory session map.
        assertEquals(id, replaced.metadata.id)
        assertEquals(replacement, replaced.source)
        assertEquals("session-secret", JSONObject(store.valuesFor(id, private = true)).getString("privateOnly"))
        assertEquals("{}", store.valuesFor(id, private = false))
        assertEquals("{}", store.scripts.value.single().values)
        assertFalse(File(context.filesDir, "userscripts/$id.values.json").exists())
        // Ending the session drops them and a later normal read is untouched.
        store.endPrivateSession()
        assertEquals("{}", store.valuesFor(id, private = true))
        val reopened = UserScriptStore(context).also { it.initialize() }.scripts.value.single()
        assertEquals(replacement, reopened.source)
        assertEquals("{}", reopened.values)
    }

    @Test fun aReplacementUnderANewIdentityCannotReadTheOldScriptsPrivateValues() = runBlocking {
        val original = store.install(source, null)
        val oldId = original.metadata.id
        store.beginPrivateSession()
        assertTrue(store.changeValue(oldId, "set", "privateOnly", "session-secret", session = store.privateSession))
        val renamed = store.install(source.replace("@name Test", "@name Renamed"), null)
        assertNotEquals(oldId, renamed.metadata.id)
        assertEquals("{}", store.valuesFor(renamed.metadata.id, private = true))
        // The old script is a separate installed entry and keeps its own session value.
        assertEquals("session-secret", JSONObject(store.valuesFor(oldId, private = true)).getString("privateOnly"))
        // Removing the old identity in the private session discards its session values.
        store.remove(oldId)
        assertEquals("{}", store.valuesFor(oldId, private = true))
        store.endPrivateSession()
    }

    @Test fun aPrivateValueDoesNotSurviveTheSession() = runBlocking {
        val script = store.install(source, null)
        val id = script.metadata.id
        store.beginPrivateSession()
        assertTrue(store.changeValue(id, "set", "count", 7, session = store.privateSession))
        assertEquals("""{"count":7}""", JSONObject(store.valuesFor(id, private = true)).getInt("count").let { """{"count":$it}""" })
        store.endPrivateSession()
        assertTrue(store.valuesFor(id, private = true).contains("{}"))
        // And the normal session's own value is untouched by any of it.
        assertTrue(store.changeValue(id, "set", "count", 3))
        assertTrue(store.valuesFor(id, private = false).contains("3"))
    }

}
