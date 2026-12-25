package com.purebrowser.validation

import android.app.Instrumentation
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import com.purebrowser.App
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** T6: 100,000-row history search timings (title/url substring, no result, suggestions fallback). */
internal class HistorySearchInstrumentation(private val runner: Instrumentation) {
    fun run() {
        val report = JSONObject()
        val result = Bundle()
        var status = -1
        val cleanupErrors = JSONArray()
        try {
            val app = runner.targetContext.applicationContext as App
            app.history.countHistory()
            seed(app)
            report.put("rows", app.history.countHistory())

            val cases = listOf(
                "中文页面", "English page", "path/segment/9999", "zzzz-not-found-zzzz",
                "历史记录 99", "example.test/path/segment/50000", "E", "En", "Eng", "Engl",
            )
            val timings = JSONArray()
            for (query in cases) {
                val samples = ArrayList<Long>()
                var rows = -1
                var firstId = -1L
                repeat(5) { index ->
                    val start = System.nanoTime()
                    val found = app.history.searchHistory(query, 20)
                    samples += (System.nanoTime() - start) / 1_000_000
                    if (index == 0) { rows = found.size; firstId = found.firstOrNull()?.id ?: -1L }
                }
                timings.put(JSONObject().put("query", query).put("rows", rows)
                    .put("firstId", firstId).put("ms", JSONArray(samples)))
            }
            report.put("search", timings)

            // Expected IDs were derived with the production LIKE predicates, ordering and limits
            // against the seeded schema. "En" matches "segment" even in Chinese-title rows.
            // "Eng" only matches English titles, where (id - 1) % 3 != 0.
            val suggestionCases = listOf(
                "history" to emptyList<Long>(),
                "En" to (100_000L downTo 99_981L).toList(),
                "Eng" to (99_999L downTo 99_970L)
                    .filter { (it - 1) % 3L != 0L }
                    .take(20),
                "中文" to List(20) { index -> 100_000L - index * 3L },
                // 35 host-prefix hits fill the first page, so the fallback must not run.
                "suggestion-fast.test" to (10_035L downTo 10_006L).toList(),
                // Prefix: 10037,10036. Substring: 10040,10039,10038,10037,10036.
                // The fallback adds only its three containment rows, after the two prefix rows.
                "suggestion-mixed.test" to listOf(10_037L, 10_036L, 10_040L, 10_039L, 10_038L),
            )
            val suggestions = JSONArray()
            for ((query, expectedIds) in suggestionCases) {
                val samples = ArrayList<Long>()
                var ids = emptyList<Long>()
                repeat(5) { index ->
                    val start = System.nanoTime()
                    val found = app.history.suggestions(query)
                    samples += (System.nanoTime() - start) / 1_000_000
                    ids = found.map { it.id }
                    check(ids == expectedIds) {
                        "Suggestion query '$query' sample ${index + 1}: expected $expectedIds, got $ids"
                    }
                }
                suggestions.put(JSONObject().put("query", query).put("rows", ids.size)
                    .put("ids", JSONArray(ids)).put("ms", JSONArray(samples)))
            }
            report.put("suggestions", suggestions)

            // Rapid keyword replacement: every intermediate query must return its own result
            // set; the last query's top row is the newest matching row.
            // Independently computed from seed(): i in 0..99_999 where i % 3 != 0 (English) and i % 8 == 7.
            // Highest such i is 99_991 (99_991 % 3 == 1, 99_991 % 8 == 7), stored with id = i + 1 = 99_992.
            val rapidSamples = ArrayList<Long>()
            val expectedLast = 99_992L
            var rapidLastRows = -1
            var rapidLastFirstId = -1L
            for (query in listOf("E", "En", "Eng", "Engl", "Engli", "Englis", "English page title 7")) {
                val start = System.nanoTime()
                val found = app.history.searchHistory(query, 20)
                rapidSamples += (System.nanoTime() - start) / 1_000_000
                check(found.isNotEmpty()) { "Query '$query' unexpectedly returned empty results" }
                if (query == "English page title 7") {
                    rapidLastRows = found.size
                    rapidLastFirstId = found.firstOrNull()?.id ?: -1L
                    report.put("rapidLastRows", rapidLastRows)
                    report.put("rapidLastFirstId", rapidLastFirstId)
                }
            }
            report.put("rapidMs", JSONArray(rapidSamples))
            report.put("rapidExpectedLastFirstId", expectedLast)
            check(rapidLastRows == 20) { "Expected 20 rows for rapid last query, got $rapidLastRows" }
            check(rapidLastFirstId == expectedLast) { "Expected newest matching id $expectedLast, got $rapidLastFirstId" }

            // Verify zero-result query returns empty and exact URL query finds its seeded row (i=50000 -> id=50001).
            check(app.history.searchHistory("zzzz-not-found-zzzz", 20).isEmpty()) { "Missing query returned unexpected rows" }
            val exact = app.history.searchHistory("example.test/path/segment/50000", 20)
            check(exact.size == 1 && exact.first().id == 50_001L) { "Exact URL search mismatch: ${exact.map { it.id }}" }

            // Pagination and limit cap: same descending ordering, second page does not repeat the first.
            val page1 = app.history.searchHistory("English page", 10, 0)
            val page2 = app.history.searchHistory("English page", 10, 10)
            check(page1.size == 10 && page2.size == 10) { "Pagination sizes invalid: ${page1.size}, ${page2.size}" }
            check(page1.zipWithNext().all { (a, b) -> a.visitTime >= b.visitTime }) { "page1 not in descending visitTime order" }
            check(page2.zipWithNext().all { (a, b) -> a.visitTime >= b.visitTime }) { "page2 not in descending visitTime order" }
            check(page1.last().visitTime >= page2.first().visitTime) { "page2 precedes page1 in visitTime" }
            check((page1.map { it.id }.toSet() intersect page2.map { it.id }.toSet()).isEmpty()) { "Pagination pages overlap" }
            report.put("page1Ids", JSONArray(page1.map { it.id }))
            report.put("page2Ids", JSONArray(page2.map { it.id }))
            val capped = app.history.searchHistory("English page", 100000)
            check(capped.size == com.purebrowser.data.SqlLike.MAX_RESULTS) {
                "Capped history search size unexpected: ${capped.size} (expected ${com.purebrowser.data.SqlLike.MAX_RESULTS})"
            }
            report.put("cappedCount", capped.size)

        } catch (error: Throwable) {
            status = 0
            report.put("error", error.stackTraceToString())
        } finally {
            try {
                val app = runner.targetContext.applicationContext as App
                app.history.clearAll()
            } catch (error: Throwable) {
                status = 0
                cleanupErrors.put("clearAll: " + error.stackTraceToString())
            }
            if (cleanupErrors.length() > 0) report.put("cleanupErrors", cleanupErrors)
            try {
                val out = File(runner.targetContext.getExternalFilesDir(null), "history-search-result.json")
                out.writeText(report.toString(2), Charsets.UTF_8)
                result.putString("resultFile", out.absolutePath)
            } catch (error: Throwable) {
                status = 0
                report.put(if (report.has("error")) "outputError" else "error", error.stackTraceToString())
            }
            result.putString("historySearch", report.toString())
        }
        runner.finish(status, result)
    }

    private fun seed(app: App) {
        val file = app.getDatabasePath("browser.db")
        val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            db.beginTransaction()
            try {
                db.delete("history", null, null)
                val visit = ContentValues()
                for (i in 0 until 100_000) {
                    visit.clear()
                    visit.put("id", i + 1L)
                    when (i) {
                        // Keep the 100,000-row fixture size while providing 35 fast-path prefixes.
                        in 10_000..10_034 -> {
                            visit.put("title", "Suggestion fast path $i")
                            visit.put("url", "https://suggestion-fast.test/$i")
                            visit.put("host", "suggestion-fast.test")
                        }
                        in 10_035..10_036 -> {
                            visit.put("title", "Suggestion mixed prefix $i")
                            visit.put("url", "https://suggestion-mixed.test/$i")
                            visit.put("host", "suggestion-mixed.test")
                        }
                        // These URLs contain the mixed query, but neither their hosts nor URLs start with it.
                        in 10_037..10_039 -> {
                            visit.put("title", "Suggestion mixed body $i")
                            visit.put("url", "https://contain$i.test/path/$i?next=suggestion-mixed.test")
                            visit.put("host", "contain$i.test")
                        }
                        else -> {
                            visit.put("title", "历史记录 $i ${if (i % 3 == 0) "中文页面 标题" else "English page title"} ${i % 8}")
                            visit.put("url", "https://site${i % 1000}.example.test/path/segment/$i?q=" + "中".repeat(i % 40))
                            visit.put("host", "site${i % 1000}.example.test")
                        }
                    }
                    visit.put("visit_time", 1_700_000_000_000L + i * 1000L)
                    visit.put("visit_count", 1 + i % 7)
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
}
