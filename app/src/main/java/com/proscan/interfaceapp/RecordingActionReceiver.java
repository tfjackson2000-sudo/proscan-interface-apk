package com.proscan.interfaceapp;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class RecordingActionReceiver extends BroadcastReceiver {

    public static final String ACT_DELETE_RECORDING = "com.proscan.interfaceapp.ACT_DELETE_RECORDING";
    public static final String EXTRA_FILE_ID = "extra_file_id";
    public static final String EXTRA_START_KEY = "extra_start_key";
    public static final String EXTRA_NAME = "extra_name";
    public static final String EXTRA_HOST = "extra_host";
    public static final String EXTRA_NOTIF_ID = "extra_notif_id";

    private static void addHostCandidate(List<String> list, String hostOrUrl) {
        if (hostOrUrl == null) return;
        String s = hostOrUrl.trim();
        if (s.isEmpty()) return;
        String host = s;
        if (s.contains("://")) {
            try {
                host = new URL(s).getHost();
            } catch (Exception ignored) {
                return;
            }
        }
        if (host != null) {
            host = host.trim();
            if (!host.isEmpty() && !list.contains(host)) {
                list.add(host);
            }
        }
    }

    @Override
    public void onReceive(final Context context, final Intent intent) {
        if (context == null || intent == null) return;
        if (!ACT_DELETE_RECORDING.equals(intent.getAction())) return;

        final String fileId = intent.getStringExtra(EXTRA_FILE_ID) != null ? intent.getStringExtra(EXTRA_FILE_ID).trim() : "";
        final String startKey = intent.getStringExtra(EXTRA_START_KEY) != null ? intent.getStringExtra(EXTRA_START_KEY).trim() : "";
        final String recName = intent.getStringExtra(EXTRA_NAME) != null ? intent.getStringExtra(EXTRA_NAME).trim() : "";
        final String extraHost = intent.getStringExtra(EXTRA_HOST) != null ? intent.getStringExtra(EXTRA_HOST).trim() : "";
        final int notifId = intent.getIntExtra(EXTRA_NOTIF_ID, -1);

        if (notifId > 0) {
            try {
                NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(notifId);
            } catch (Exception ignored) {}
        }

        if (!startKey.isEmpty()) {
            MainActivity.markRecordingDeletedFromNotif(startKey);
        }

        if (fileId.isEmpty() && startKey.isEmpty()) return;

        final Context appCtx = context.getApplicationContext();
        final SharedPreferences prefs = appCtx.getSharedPreferences("proscan_prefs", Context.MODE_PRIVATE);
        final List<String> hosts = new ArrayList<>();
        addHostCandidate(hosts, extraHost);
        addHostCandidate(hosts, prefs.getString("local_url", ""));
        addHostCandidate(hosts, prefs.getString("tailscale_url", ""));

        final PendingResult pr = goAsync();
        new Thread(() -> {
            boolean ok = false;
            try {
                JSONObject reqBody = new JSONObject();
                JSONArray idsArr = new JSONArray();
                if (!fileId.isEmpty()) idsArr.put(fileId);
                reqBody.put("ids", idsArr);
                if (!startKey.isEmpty()) {
                    JSONArray skArr = new JSONArray();
                    skArr.put(startKey);
                    reqBody.put("startKeys", skArr);
                }
                byte[] payload = reqBody.toString().getBytes(StandardCharsets.UTF_8);

                for (String host : hosts) {
                    HttpURLConnection conn = null;
                    try {
                        URL url = new URL("http://" + host + ":5055/api/delete");
                        conn = (HttpURLConnection) url.openConnection();
                        conn.setConnectTimeout(2500);
                        conn.setReadTimeout(3500);
                        conn.setUseCaches(false);
                        conn.setDoOutput(true);
                        conn.setRequestMethod("POST");
                        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                        conn.setRequestProperty("Content-Length", String.valueOf(payload.length));
                        try (OutputStream os = conn.getOutputStream()) {
                            os.write(payload);
                            os.flush();
                        }
                        int code = conn.getResponseCode();
                        if (code >= 200 && code < 300) {
                            StringBuilder sb = new StringBuilder();
                            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                                String line;
                                while ((line = br.readLine()) != null) sb.append(line);
                            } catch (Exception ignored) {}
                            JSONObject resp = sb.length() > 0 ? new JSONObject(sb.toString()) : new JSONObject();
                            JSONArray failedArr = resp.optJSONArray("failed");
                            if (failedArr == null || failedArr.length() == 0) {
                                ok = true;
                                break;
                            }
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (conn != null) {
                            try { conn.disconnect(); } catch (Exception ignored) {}
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                final boolean finalOk = ok;
                new Handler(Looper.getMainLooper()).post(() -> {
                    String msg = finalOk
                            ? (recName.isEmpty() ? "Recording deleted" : "Deleted: " + recName)
                            : "Delete failed — PC unreachable";
                    Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show();
                    if (finalOk) {
                        MainActivity.markArchiveSeenNowStatic(prefs);
                    }
                });
                try { pr.finish(); } catch (Exception ignored) {}
            }
        }).start();
    }
}
