package com.purebrowser.text

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 34], application = android.app.Application::class)
class IncomingDocumentTest {
    @Test fun unverifiedHtmlNeedsAFreshSelectionAndCannotReuseAnotherGrant() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val html = Uri.parse("content://documents.test/page.html")
            val file = Uri.parse("file:///Download/page.htm")
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(html, "text/html")
            assertFalse(activity.acceptsIncomingDocument(view, html))
            assertTrue(activity.canReselectHtml(view, html))
            assertTrue(activity.canReselectHtml(Intent(Intent.ACTION_VIEW, file), file))
            assertFalse(activity.canReselectHtml(Intent(Intent.ACTION_SEND, html), html))
            assertFalse(activity.canReselectHtml(view, file))
            val internal = Uri.parse("content://${activity.packageName}.updates/page.html")
            assertFalse(activity.canReselectHtml(Intent(Intent.ACTION_VIEW, internal), internal))
            assertFalse(activity.canReselectHtml(Intent(Intent.ACTION_VIEW).setDataAndType(html, "text/plain"), html))
        }
    }

    @Test fun streamMustBeAmongTheUrisActuallyGrantedByTheIntent() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val secret = Uri.parse("content://documents.test/secret")
            val decoy = Uri.parse("content://documents.test/decoy")
            val intent = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, secret)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri("decoy", decoy) }
            assertFalse(activity.acceptsIncomingDocument(intent, secret))
            intent.clipData = ClipData.newRawUri("document", secret)
            assertTrue(activity.acceptsIncomingDocument(intent, secret))
            intent.flags = 0
            assertFalse(activity.acceptsIncomingDocument(intent, secret))
            val internal = activity.textDocumentIntent(secret, "text/html")
            assertTrue(activity.acceptsIncomingDocument(internal, secret))
            assertFalse(activity.packageManager.getActivityInfo(internal.component!!, 0).exported)
        }
    }

    @Test fun mixedCaseContentSchemeUsesCanonicalUrisForAuthorization() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val mixed = Uri.parse("CoNtEnT://documents.test/document")
            val canonical = mixed.normalizeScheme()
            val decoy = Uri.parse("content://documents.test/decoy")
            for (candidate in listOf(mixed, canonical, Uri.parse("CONTENT://documents.test/document"))) {
                val dataIntent = Intent(Intent.ACTION_VIEW, canonical)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                assertTrue(activity.acceptsIncomingDocument(dataIntent, candidate))
                val clipIntent = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, candidate)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .apply { clipData = ClipData.newRawUri("document", mixed) }
                assertTrue(activity.acceptsIncomingDocument(clipIntent, candidate))
                val wrongSource = Intent(Intent.ACTION_VIEW, decoy)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                assertFalse(activity.acceptsIncomingDocument(wrongSource, candidate))
            }
            val internal = activity.textDocumentIntent(mixed, "text/plain")
            assertEquals(canonical, internal.data)
            assertTrue(activity.acceptsIncomingDocument(internal, mixed))
            val file = Uri.parse("FiLe:///document")
            val fileIntent = Intent(Intent.ACTION_VIEW, file).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            assertFalse(activity.acceptsIncomingDocument(fileIntent, file))
        }
    }

    @Test fun migrationHandoffIsNeverAViewerDocument() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            for (authority in listOf(
                "com.mybrowser.migration",
                "com.purebrowser.migration",
                "${activity.packageName}.migration",
                "${activity.packageName.uppercase()}.MIGRATION",
            )) {
                for (scheme in listOf("content", "CONTENT")) {
                    val uri = Uri.parse("$scheme://$authority/backup")
                    val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    assertFalse(activity.acceptsIncomingDocument(intent, uri))
                }
            }
        }
    }
}
