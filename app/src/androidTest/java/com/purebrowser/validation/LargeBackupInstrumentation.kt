package com.purebrowser.validation

import android.app.ActivityManager
import android.app.Instrumentation
import android.content.ContentValues
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.webkit.WebView
import com.purebrowser.App
import com.purebrowser.backup.EncryptedBackup
import com.purebrowser.backup.SettingsBackupCodec
import com.purebrowser.data.ImportedHistory
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * T0 fixture: 20,000 bookmarks and 100,000 history rows, measuring encrypted export, import
 * preview and restore. The sampler records app-process PSS and RSS every 50 ms; these are peak
 * samples, not exact high-water marks.
 */
internal class LargeBackupInstrumentation(private val runner: Instrumentation) {
    private val bookmarks = 20_000
    private val history = 100_000

    fun run() {
        val result = Bundle()
        val report = JSONObject()
        val cleanupErrors = JSONArray()
        report.put("cleanupErrors", cleanupErrors)
        var status = -1
        try {
            val app = runner.targetContext.applicationContext as App
            report.put("sdk", Build.VERSION.SDK_INT)
            report.put("abi", Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
            report.put("webview", WebView.getCurrentWebViewPackage()?.versionName.orEmpty())
            report.put("package", runner.targetContext.packageName)
            report.put("bookmarksFixture", bookmarks)
            report.put("historyFixture", history)

            // Create the schema through the app helper before opening a second connection.
            app.bookmarks.countBookmarks()
            app.history.countHistory()
            main { app.prepareWebEngine() }
            val sampler = Sampler()
            sampler.start()
            try {
                val seedStart = System.nanoTime()
                sampler.phase = 0
                seed(app)
                report.put("seedMs", ms(seedStart))
                report.put("seeded", checksums(app))
                check(app.bookmarks.countBookmarks() == bookmarks) { "Seeding bookmarks failed" }
                check(app.history.countHistory() == history) { "Seeding history failed" }

                sampler.phase = 1
                var start = System.nanoTime()
                val tabsFixture = JSONArray()
                    .put(JSONObject().put("id", "big-tab-0").put("url", "https://site0.example.test/path/segment/0")
                        .put("title", "标签 0").put("group", "组甲"))
                    .put(JSONObject().put("id", "big-tab-1").put("url", "https://site1.example.test/path/segment/1")
                        .put("title", "标签 1").put("group", "组甲"))
                    .put(JSONObject().put("id", "big-tab-2").put("url", "https://site2.example.test/path/segment/2")
                        .put("title", "标签 2").put("group", "组乙"))
                    .put(JSONObject().put("id", "big-tab-3").put("url", "https://site3.example.test/path/segment/3")
                        .put("title", "标签 3").put("group", ""))
                    .put(JSONObject().put("id", "big-tab-4").put("url", "https://site4.example.test/path/segment/4")
                        .put("title", "标签 4").put("group", "组乙"))
                val tabsBundle = android.os.Bundle().apply { putString("tabs", tabsFixture.toString()); putInt("current", 2) }
                report.put("tabsFixture", tabsFixture)
                report.put("tabsFixtureCurrent", 2)
                val export = runBlocking { app.settingsTransfer.collectMigration("benchmark", tabsBundle) }
                report.put("collectMs", ms(start))
                report.put("missingGroups", JSONArray(export.backup.missingGroups))

                val file = File(runner.targetContext.getExternalFilesDir(null), "t0-large-export.json")
                sampler.phase = 2
                start = System.nanoTime()
                FileOutputStream(file).use { out ->
                    EncryptedBackup.encode(export, PASSWORD.toCharArray(), out)
                }
                val encryptMs = ms(start)
                report.put("encryptMs", encryptMs)
                report.put("exportTotalMs", report.getLong("collectMs") + encryptMs)
                report.put("fileBytes", file.length())

                sampler.phase = 3
                start = System.nanoTime()
                // decode() opens the file once to authenticate and again to verify and parse.
                val decoded = EncryptedBackup.decode({ FileInputStream(file) }, PASSWORD.toCharArray())
                report.put("decodeMs", ms(start))
                report.put("decodedGroups", decoded.settings.toString().length)
                check(decoded.missingGroups.isEmpty())
                check(decoded.passwords != null)

                sampler.phase = 4
                start = System.nanoTime()
                val preview = runBlocking { app.settingsTransfer.preview(decoded) }
                report.put("previewMs", ms(start))
                report.put("previewGroups", JSONArray(preview.groups))
                report.put("previewBookmarks", preview.bookmarksMerge?.first ?: -1)
                report.put("previewHistory", preview.historyMerge?.first ?: -1)
                report.put("importPreviewTotalMs", report.getLong("decodeMs") + report.getLong("previewMs"))

                // Clear live DB and tabs before apply() so post-restore assertions cannot pass on stale seeded data.
                clearSeededData(app)
                check(app.bookmarks.countBookmarks() == 0 && app.history.countHistory() == 0) {
                    "Pre-apply cleanup failed to empty seeded fixture"
                }

                sampler.phase = 5
                start = System.nanoTime()
                val prepared = runBlocking { app.passwords.prepareImport(requireNotNull(decoded.passwords)) }
                val applied = runBlocking { app.settingsTransfer.apply(decoded, prepared) }
                report.put("applyMs", ms(start))
                report.put("applied", JSONArray(applied.applied))
                report.put("failed", JSONArray(applied.failed))
                report.put("unmigrated", JSONArray(applied.unmigrated))
                report.put("importedBookmarks", applied.importedBookmarks)
                report.put("importedHistory", applied.importedHistory)

                sampler.phase = 6
                val restoredChecksums = checksums(app)
                report.put("restored", restoredChecksums)
                val restoredBookmarks = app.bookmarks.countBookmarks()
                val restoredHistory = app.history.countHistory()
                report.put("restoredCounts", JSONObject().put("bookmarks", restoredBookmarks)
                    .put("history", restoredHistory))
                val tabsPrefs = app.getSharedPreferences("normal_tabs", android.content.Context.MODE_PRIVATE)
                val restoredTabs = tabsPrefs.getString("tabs", "").orEmpty()
                val restoredCurrent = tabsPrefs.getInt("current", -1)
                val tabsMatch = restoredTabs.isNotEmpty() && JSONArray(restoredTabs).toString() == tabsFixture.toString()
                report.put("restoredTabs", restoredTabs)
                report.put("restoredTabsCurrent", restoredCurrent)
                report.put("restoredTabsMatch", tabsMatch)
                sampler.phase = -1

                // Independent post-restore verification: measurements do not hide silent corruption.
                check(applied.failed.isEmpty()) { "Backup apply failed groups: ${applied.failed}" }
                check(applied.unmigrated.isEmpty()) { "Backup apply left unmigrated groups: ${applied.unmigrated}" }
                check(restoredBookmarks == bookmarks) { "Restored bookmarks $restoredBookmarks != $bookmarks" }
                check(restoredHistory == history) { "Restored history $restoredHistory != $history" }
                check(restoredChecksums.toString() == report.getJSONObject("seeded").toString()) {
                    "Restored checksums diverged from seeded fixture"
                }
                check(tabsMatch && restoredCurrent == 2) {
                    "Restored tabs mismatch: match=$tabsMatch current=$restoredCurrent"
                }
            } finally {
                sampler.stop()
                report.put("samples", sampler.samplesJson())
                report.put("peaks", sampler.peaksJson())
                runCatching { clearSeededData(app) }
                    .onFailure { cleanupErrors.put("seeded data: ${it.stackTraceToString()}") }
                runCatching {
                    val file = File(runner.targetContext.getExternalFilesDir(null), "t0-large-export.json")
                    if (file.exists() && !file.delete()) error("Failed to delete ${file.absolutePath}")
                }.onFailure { cleanupErrors.put("export file: ${it.stackTraceToString()}") }
            }
            runner.sendStatus(0, Bundle().apply { putString("msg", "large backup measurement complete") })
        } catch (error: Throwable) {
            status = 0
            report.put("error", error.stackTraceToString())
        }
        if (cleanupErrors.length() > 0) status = 0
        // Write only after cleanup so the report includes both the original failure and every
        // cleanup failure; neither one replaces the other.
        try {
            val out = File(runner.targetContext.getExternalFilesDir(null), "t0-large-backup-result.json")
            out.writeText(report.toString(2), Charsets.UTF_8)
            result.putString("largeBackup", report.toString())
            result.putString("resultFile", out.absolutePath)
        } catch (error: Throwable) {
            status = 0
            report.put(if (report.has("error")) "outputError" else "error", error.stackTraceToString())
            result.putString("largeBackup", report.toString())
        }
        runner.finish(status, result)
    }

    private fun main(action: () -> Unit) = runner.runOnMainSync { action() }

    private fun ms(start: Long): Long = (System.nanoTime() - start) / 1_000_000

    private fun clearSeededData(app: App) {
        val file = app.applicationContext.getDatabasePath("browser.db")
        if (file.isFile) {
            val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                file.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
            )
            try {
                db.beginTransaction()
                try {
                    db.delete("bookmarks", null, null)
                    db.delete("history", null, null)
                    db.delete("bookmark_folders", null, null)
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            } finally {
                db.close()
            }
        }
        check(app.getSharedPreferences("normal_tabs", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()) { "Failed to clear restored normal_tabs preferences" }
    }

    /** Writes the fixture directly; the bookmark import entry point caps batches at 5,000 rows. */
    private fun seed(app: App) {
        val context = app.applicationContext
        val file = context.getDatabasePath("browser.db")
        val db = android.database.sqlite.SQLiteDatabase.openDatabase(file.path, null,
            android.database.sqlite.SQLiteDatabase.OPEN_READWRITE)
        try {
            db.beginTransaction()
            try {
                db.delete("bookmarks", null, null)
                db.delete("history", null, null)
                db.delete("bookmark_folders", null, null)
                val folder = ContentValues()
                for ((id, parent, title, position) in listOf(
                    FolderRow(1L, 0L, "迁移目录甲", 0L),
                    FolderRow(2L, 1L, "子目录乙", 0L),
                    FolderRow(3L, 1L, "子目录丙", 1L),
                    FolderRow(4L, 0L, "迁移目录丁", 1L),
                )) {
                    folder.clear()
                    folder.put("id", id); folder.put("parent_id", parent)
                    folder.put("title", title); folder.put("position", position)
                    db.insertOrThrow("bookmark_folders", null, folder)
                }
                val bookmark = ContentValues()
                for (i in 0 until bookmarks) {
                    bookmark.clear()
                    val url = "https://bookmark${i % 500}.example.test/article/$i?q=中文$i"
                    bookmark.put("id", i + 1L)
                    bookmark.put("title", "书签 ${i}_${"长标题".repeat(4)} bookmark-${i % 97}")
                    bookmark.put("url", url)
                    bookmark.putNull("favicon_url")
                    bookmark.put("created_at", 1_700_000_000_000L + i)
                    bookmark.put("folder_id", when {
                        i < 8 -> 1L
                        i in 1000..1007 -> 2L
                        i in 2000..2007 -> 3L
                        i in 3000..3007 -> 4L
                        else -> 0L
                    })
                    bookmark.put("position", i.toLong() * -1)
                    bookmark.put("host", "bookmark${i % 500}.example.test")
                    db.insertOrThrow("bookmarks", null, bookmark)
                }
                val visit = ContentValues()
                for (i in 0 until history) {
                    visit.clear()
                    visit.put("id", i + 1L)
                    visit.put("title", "历史记录 $i ${if (i % 3 == 0) "中文页面 标题" else "English page title"} ${i % 8}")
                    visit.put("url", "https://site${i % 1000}.example.test/path/segment/$i?q=" + "中".repeat(i % 40))
                    visit.put("visit_time", 1_700_000_000_000L + i * 1000L)
                    visit.put("visit_count", 1 + i % 7)
                    visit.put("host", "site${i % 1000}.example.test")
                    db.insertOrThrow("history", null, visit)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } finally {
            db.close()
        }
    }

    private fun checksums(app: App): JSONObject {
        val db = android.database.sqlite.SQLiteDatabase.openDatabase(
            app.getDatabasePath("browser.db").path, null,
            android.database.sqlite.SQLiteDatabase.OPEN_READONLY)
        try {
            fun row(sql: String): JSONObject = db.rawQuery(sql, null).use { cursor ->
                cursor.moveToFirst()
                JSONObject().put("rows", cursor.getLong(0))
                    .put("idSum", cursor.getLong(1))
                    .put("firstUrl", cursor.getString(2).orEmpty())
                    .put("lastUrl", cursor.getString(3).orEmpty())
                    .put("titleLength", cursor.getLong(4))
                    .put("urlLength", cursor.getLong(5))
            }
            return JSONObject()
                .put("bookmarks", row("SELECT COUNT(*), COALESCE(SUM(id),0), " +
                    "(SELECT url FROM bookmarks ORDER BY id LIMIT 1), (SELECT url FROM bookmarks ORDER BY id DESC LIMIT 1), " +
                    "COALESCE(SUM(LENGTH(title)),0), COALESCE(SUM(LENGTH(url)),0) FROM bookmarks"))
                .put("history", row("SELECT COUNT(*), COALESCE(SUM(id),0), " +
                    "(SELECT url FROM history ORDER BY id LIMIT 1), (SELECT url FROM history ORDER BY id DESC LIMIT 1), " +
                    "COALESCE(SUM(LENGTH(title)),0), COALESCE(SUM(LENGTH(url)),0) FROM history"))
                .put("folders", db.rawQuery("SELECT id,parent_id,title,position FROM bookmark_folders " +
                    "ORDER BY parent_id, position, id", null).use { c ->
                        JSONArray().also { out ->
                            while (c.moveToNext()) out.put(JSONArray().put(c.getLong(0)).put(c.getLong(1))
                                .put(c.getString(2)).put(c.getLong(3)))
                        }
                    })
                .put("folderAssignments", db.rawQuery("SELECT folder_id, COUNT(*), COALESCE(SUM(position),0) " +
                    "FROM bookmarks GROUP BY folder_id ORDER BY folder_id", null).use { c ->
                        JSONArray().also { out ->
                            while (c.moveToNext()) out.put(JSONArray().put(c.getLong(0)).put(c.getLong(1)).put(c.getLong(2)))
                        }
                    })
        } finally {
            db.close()
        }
    }

    private inner class Sampler {
        @Volatile var phase = -1
        private val running = AtomicBoolean(true)
        private val samples = ArrayList<LongArray>()
        private val lock = Any()
        private var worker: Thread? = null

        fun start() {
            worker = thread(name = "backup-memory-sampler", isDaemon = true) {
                while (running.get()) {
                    val sample = longArrayOf(
                        System.nanoTime(), phase.toLong(), pss(), rss(),
                    )
                    synchronized(lock) { samples.add(sample) }
                    try { Thread.sleep(50) } catch (_: InterruptedException) { break }
                }
            }
        }

        fun stop() {
            running.set(false)
            worker?.join(2000)
        }

        fun samplesJson(): JSONArray = synchronized(lock) {
            JSONArray().apply { samples.forEach { s -> put(JSONArray().put(s[0] / 1_000_000).put(s[1]).put(s[2]).put(s[3])) } }
        }

        fun peaksJson(): JSONArray = synchronized(lock) {
            JSONArray().apply {
                for (p in 0..6) {
                    val rows = samples.filter { it[1] == p.toLong() }
                    put(JSONObject().put("phase", p)
                        .put("samples", rows.size)
                        .put("pssKb", rows.maxOfOrNull { it[2] } ?: JSONObject.NULL)
                        .put("rssKb", rows.maxOfOrNull { it[3] } ?: JSONObject.NULL))
                }
            }
        }

        private fun pss(): Long = try {
            val manager = runner.targetContext.getSystemService(ActivityManager::class.java)
            manager.getProcessMemoryInfo(intArrayOf(Process.myPid())).firstOrNull()?.totalPss?.toLong() ?: -1
        } catch (_: Exception) { -1L }

        private fun rss(): Long = try {
            File("/proc/self/status").readLines().firstOrNull { it.startsWith("VmRSS:") }
                ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull() ?: -1L
        } catch (_: Exception) { -1L }
    }

    private data class FolderRow(val id: Long, val parent: Long, val title: String, val position: Long)

    private companion object {
        const val PASSWORD = "t0-large-backup"
    }
}
