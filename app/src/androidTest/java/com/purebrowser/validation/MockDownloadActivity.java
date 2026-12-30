package com.purebrowser.validation;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.widget.TextView;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * External-downloader receiver used only by the androidTest APK. Pure Java so the instrumentation
 * APK needs no Kotlin stdlib. Posts the received Intent fields to the host fixture at port 8895.
 */
public class MockDownloadActivity extends Activity {
    private static final String CALLBACK_URL = "http://127.0.0.1:8895/__external-download";
    private static final String[] EXTRA_KEYS = {
        "com.android.extra.filename", "extra_filename", "android.intent.extra.TITLE",
        "extra_referer", "extra_useragent", "extra_cookies",
        "android.intent.extra.TEXT", "android.intent.extra.SUBJECT",
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView view = new TextView(this);
        view.setText("MockDownload");
        setContentView(view);

        final Intent incoming = getIntent();
        final JSONObject payload = new JSONObject();
        try {
            payload.put("action", incoming.getAction() == null ? "" : incoming.getAction());
            payload.put("type", incoming.getType() == null ? "" : incoming.getType());
            payload.put("data", incoming.getDataString() == null ? "" : incoming.getDataString());
            payload.put("pkg", incoming.getPackage() == null ? "" : incoming.getPackage());
            ComponentName component = incoming.getComponent();
            payload.put("component", component == null ? "" : component.flattenToString());
            if (incoming.hasExtra("headers")) {
                String[] headers = incoming.getStringArrayExtra("headers");
                payload.put("headers", headers == null ? JSONObject.NULL : new JSONArray(headers));
            }
            for (String key : EXTRA_KEYS) {
                if (incoming.hasExtra(key)) {
                    String value = incoming.getStringExtra(key);
                    payload.put(key, value == null ? "" : value);
                }
            }
        } catch (org.json.JSONException e) {
            android.util.Log.e("MockDownload", "Cannot encode received intent", e);
            finish();
            return;
        }

        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection connection = null;
                try {
                    connection = (HttpURLConnection) new URL(CALLBACK_URL).openConnection();
                    connection.setRequestMethod("POST");
                    connection.setConnectTimeout(3000);
                    connection.setReadTimeout(3000);
                    connection.setDoOutput(true);
                    byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
                    connection.setFixedLengthStreamingMode(bytes.length);
                    connection.setRequestProperty("Content-Type", "application/json");
                    OutputStream out = connection.getOutputStream();
                    out.write(bytes);
                    out.close();
                    connection.getInputStream().close();
                } catch (Exception e) {
                    android.util.Log.e("MockDownload", "callback post failed", e);
                } finally {
                    if (connection != null) connection.disconnect();
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            finish();
                        }
                    });
                }
            }
        });
        worker.setDaemon(true);
        worker.start();
    }
}
