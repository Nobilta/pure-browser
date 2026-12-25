package com.purebrowser.validation;

import android.app.Activity;
import android.content.Intent;
import android.content.ClipData;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;

/** Separate test UID; uses only platform classes because it runs without the target classloader. */
public final class DocumentSenderActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Uri uri = Uri.parse(getIntent().getStringExtra("uri"));
        boolean grant = getIntent().getBooleanExtra("grant", false);
        if (!grant && checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                == PackageManager.PERMISSION_GRANTED) throw new IllegalStateException("Sender already owns document");
        String target = getIntent().getStringExtra("target");
        String activity = getIntent().getStringExtra("activity");
        String mime = getIntent().getStringExtra("mime");
        if (mime == null) mime = activity.equals("MainActivity") ? "text/html" : "text/plain";
        String action = getIntent().getStringExtra("action");
        Intent outgoing = new Intent("SEND".equals(action) ? Intent.ACTION_SEND : Intent.ACTION_VIEW)
                .setClassName(target, "com.purebrowser." + activity).setDataAndType(uri, mime);
        if (grant) {
            if (!"com.purebrowser.validation.documents".equals(uri.getAuthority()))
                throw new IllegalArgumentException("Only test-owned fixtures can be granted");
            outgoing.setClipData(ClipData.newRawUri("Fixture document", uri));
            outgoing.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        if (getIntent().getBooleanExtra("decoy", false)) {
            if (!Intent.ACTION_SEND.equals(outgoing.getAction())) throw new IllegalArgumentException("Decoy needs SEND");
            outgoing.setDataAndType(null, mime);
            outgoing.setClipData(ClipData.newRawUri("Unrelated grant", Uri.parse("content://com.purebrowser.validation.documents/decoy.txt")));
            outgoing.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        if (Intent.ACTION_SEND.equals(outgoing.getAction())) outgoing.putExtra(Intent.EXTRA_STREAM, uri);
        startActivity(outgoing);
        finish();
    }
}
