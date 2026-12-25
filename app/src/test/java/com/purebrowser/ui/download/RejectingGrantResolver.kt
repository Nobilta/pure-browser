package com.purebrowser.ui.download

import android.net.Uri
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver

/** Simulates a provider that refuses the persisted grant for a chosen folder. */
@Implements(value = android.content.ContentResolver::class)
class RejectingGrantResolver : ShadowContentResolver() {
    @Implementation
    protected override fun takePersistableUriPermission(uri: Uri, modeFlags: Int) {
        val filter = rejectedUris
        if (filter == null || uri in filter) {
            throw SecurityException("Grant rejected")
        }
        super.takePersistableUriPermission(uri, modeFlags)
    }

    companion object {
        @Volatile var rejectedUris: Set<Uri>? = null
    }
}
