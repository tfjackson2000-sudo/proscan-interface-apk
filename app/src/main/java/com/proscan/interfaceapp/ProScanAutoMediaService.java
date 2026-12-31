package com.proscan.interfaceapp;

import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.browse.MediaBrowser;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.media.MediaBrowserService;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Native Android Auto MediaBrowserService (zero external dependencies).
 * Talks directly to the ProScan Web Server (:5000) and PC Transcriber (:5055)
 * even when MainActivity is not open on the phone (e.g. phone locked in pocket).
 *
 * Provides 3 car-friendly browsable tabs:
 *   1. Radio Stations (saved Broadcast Radio stations with Auto-Duck)
 *   2. Scanner & Profiles (Direct Live Audio, Hold/Resume, Scan, L/O, DSP/NR, Bank Profiles)
 *   3. Recent Recordings (streams recent MP3 calls from PC transcriber :5055)
 */
public class ProScanAutoMediaService extends MediaBrowserService {

    private static final String ROOT_ID = "__PROSCAN_AUTO_ROOT__";
    private static final String TAB_RADIO = "__TAB_RADIO__";
    private static final String TAB_SCANNER = "__TAB_SCANNER__";
    private static final String TAB_ARCHIVE = "__TAB_ARCHIVE__";

    private static final String CUSTOM_HOLD = "com.proscan.auto.HOLD";
    private static final String CUSTOM_SCANNER_AUDIO = "com.proscan.auto.SCANNER_AUDIO";
    private static final String CUSTOM_TS_R5 = "com.proscan.auto.TS_R5";
    private static final String CUSTOM_CYCLE_DSP = "com.proscan.auto.CYCLE_DSP";

    private static final String CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED";
    private static final String CONTENT_STYLE_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT";
    private static final String CONTENT_STYLE_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT";
    private static final int CONTENT_STYLE_LIST = 1;

    private static final String[] BANK_ORDER = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "0"};
    private static final Map<String, String> BANK_BUTTONS = new LinkedHashMap<>();
    private static final Map<String, int[]> BANK_LCD_BOXES = new LinkedHashMap<>();
    static {
        BANK_BUTTONS.put("1", "ScannerButton6");
        BANK_BUTTONS.put("2", "ScannerButton10");
        BANK_BUTTONS.put("3", "ScannerButton14");
        BANK_BUTTONS.put("4", "ScannerButton7");
        BANK_BUTTONS.put("5", "ScannerButton11");
        BANK_BUTTONS.put("6", "ScannerButton15");
        BANK_BUTTONS.put("7", "ScannerButton8");
        BANK_BUTTONS.put("8", "ScannerButton12");
        BANK_BUTTONS.put("9", "ScannerButton16");
        BANK_BUTTONS.put("0", "ScannerButton13");

        BANK_LCD_BOXES.put("1", new int[]{58, 70});
        BANK_LCD_BOXES.put("2", new int[]{75, 87});
        BANK_LCD_BOXES.put("3", new int[]{92, 104});
        BANK_LCD_BOXES.put("4", new int[]{108, 120});
        BANK_LCD_BOXES.put("5", new int[]{126, 138});
        BANK_LCD_BOXES.put("6", new int[]{143, 155});
        BANK_LCD_BOXES.put("7", new int[]{160, 172});
        BANK_LCD_BOXES.put("8", new int[]{177, 189});
        BANK_LCD_BOXES.put("9", new int[]{194, 206});
        BANK_LCD_BOXES.put("0", new int[]{211, 223});
    }

    private static final int[] LCD_ALL_Y = {99, 100, 101, 102, 103, 104, 105, 106, 107, 108, 109};
    private static final int[] LCD_TB_Y = {99, 100, 101, 102, 103, 106, 107, 108, 109};
    private static final int[] LCD_MID_Y = {104, 105};

    private static volatile ProScanAutoMediaService sInstance = null;

    private MediaSession session;
    private SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExec = Executors.newSingleThreadExecutor();
    private final ExecutorService cmdExec = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService rxPollExec = Executors.newSingleThreadScheduledExecutor();

    private String lastTitle = "ProScan Interface";
    private String lastSubtitle = "UBCD260DN Scanner & Priority Radio";
    private boolean lastPlaying = false;

    // Direct ProScan HTTP session cache
    private volatile String cachedProScanBaseUrl = "";
    private volatile long cachedProScanUrlMs = 0L;
    private volatile String loggedInBaseUrl = "";
    private volatile long lastLoginMs = 0L;
    private volatile String proscanCookieHeader = "";
    private volatile boolean bankProfileBusy = false;

    // Direct Headless Live Scanner Audio + Live RX Metadata / Auto-Duck
    private volatile boolean headlessScannerAudioOn = false;
    private MediaPlayer headlessScannerPlayer = null;
    private ScheduledFuture<?> rxPollFuture = null;
    private volatile boolean headlessRxActive = false;
    private volatile long headlessRxStartMs = 0L;
    private volatile String headlessLastChannel = "";
    private int headlessReconnectGeneration = 0;

    private static final class RadioEntry {
        final String name;
        final String url;
        RadioEntry(String name, String url) { this.name = name; this.url = url; }
    }

    private static final class ArchiveEntry {
        final String fileId;
        final String title;
        final String subtitle;
        final String playUrl;
        ArchiveEntry(String fileId, String title, String subtitle, String playUrl) {
            this.fileId = fileId;
            this.title = title;
            this.subtitle = subtitle;
            this.playUrl = playUrl;
        }
    }

    private static final class LcdBankSnapshot {
        final boolean ok;
        final String metadata;
        final Map<String, String> states;
        LcdBankSnapshot(boolean ok, String metadata, Map<String, String> states) {
            this.ok = ok;
            this.metadata = metadata != null ? metadata : "";
            this.states = states;
        }
    }

    private final List<ArchiveEntry> cachedRecordings = new ArrayList<>();
    private MediaPlayer archivePlayer = null;
    private int activeArchiveIdx = -1;
    private boolean playingArchiveMode = false;

    public static void syncExternalMetadata(final String title, final String subtitle, final boolean playing) {
        final ProScanAutoMediaService inst = sInstance;
        if (inst == null) return;
        inst.mainHandler.post(() -> {
            if (inst.playingArchiveMode && inst.archivePlayer != null) {
                try {
                    if (inst.archivePlayer.isPlaying()) return;
                } catch (Exception ignored) {}
            }
            if (inst.headlessScannerAudioOn && !MainActivity.isScannerConnectedStatic()) {
                return;
            }
            inst.updateSessionDisplay(title, subtitle, playing);
        });
    }

    /**
     * Called by MainActivity when its WebView scanner audio connects so we never play duplicate audio.
     */
    public static void stopHeadlessScannerAudioIfMainActive() {
        final ProScanAutoMediaService inst = sInstance;
        if (inst == null || !inst.headlessScannerAudioOn) return;
        inst.mainHandler.post(() -> inst.stopHeadlessScannerAudio(false));
    }

    private boolean isEffectiveScannerSoundOn() {
        return MainActivity.isScannerSoundOn() || headlessScannerAudioOn;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        prefs = getSharedPreferences("proscan_prefs", MODE_PRIVATE);

        session = new MediaSession(this, "ProScanAutoSession");
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setCallback(new AutoSessionCallback());
        session.setActive(true);
        setSessionToken(session.getSessionToken());

        boolean radPlaying = MainActivity.PriorityRadioEngine.isRadioPlaying();
        String radName = MainActivity.PriorityRadioEngine.getActiveStationName();
        if (radPlaying && radName != null && !radName.isEmpty()) {
            updateSessionDisplay("Radio: " + radName, "Auto-Duck Active • ProScan", true);
        } else if (isEffectiveScannerSoundOn()) {
            updateSessionDisplay("UBCD260DN Live Scanner", "Scanner Audio Active", true);
        } else {
            updateSessionDisplay("ProScan Interface", "Direct ProScan Control Ready", false);
        }
    }

    @Override
    public void onDestroy() {
        sInstance = null;
        stopHeadlessScannerAudio(false);
        stopArchivePlayback(false);
        try {
            if (session != null) {
                session.setActive(false);
                session.release();
                session = null;
            }
        } catch (Exception ignored) {}
        try { bgExec.shutdownNow(); } catch (Exception ignored) {}
        try { cmdExec.shutdownNow(); } catch (Exception ignored) {}
        try { rxPollExec.shutdownNow(); } catch (Exception ignored) {}
        super.onDestroy();
    }

    @Override
    public BrowserRoot onGetRoot(String clientPackageName, int clientUid, Bundle rootHints) {
        Bundle extras = new Bundle();
        extras.putBoolean(CONTENT_STYLE_SUPPORTED, true);
        extras.putInt(CONTENT_STYLE_BROWSABLE_HINT, CONTENT_STYLE_LIST);
        extras.putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_LIST);
        return new BrowserRoot(ROOT_ID, extras);
    }

    private Uri resIconUri(int resId) {
        return Uri.parse("android.resource://" + getPackageName() + "/" + resId);
    }

    @Override
    public void onLoadChildren(final String parentId, final Result<List<MediaBrowser.MediaItem>> result) {
        if (ROOT_ID.equals(parentId)) {
            List<MediaBrowser.MediaItem> tabs = new ArrayList<>();
            tabs.add(makeBrowsable(TAB_RADIO, "Radio", "Saved Broadcast Radio Stations", R.drawable.ic_auto_radio));
            tabs.add(makeBrowsable(TAB_SCANNER, "Scanner", "Direct ProScan Controls & Bank Profiles", R.drawable.ic_auto_scanner));
            tabs.add(makeBrowsable(TAB_ARCHIVE, "Recordings", "Recent Transcribed Calls", R.drawable.ic_auto_archive));
            result.sendResult(tabs);
            return;
        }

        if (TAB_RADIO.equals(parentId)) {
            List<MediaBrowser.MediaItem> items = new ArrayList<>();
            String curUrl = MainActivity.PriorityRadioEngine.getActiveStationUrl();
            boolean isPlaying = MainActivity.PriorityRadioEngine.isRadioPlaying();

            items.add(makePlayable("radio_action:ts_r5", "talkSPORT / BBC Radio 5 Live",
                    "Quick toggle between talkSPORT & 5 Live", R.drawable.ic_auto_radio));

            if (isPlaying) {
                items.add(makePlayable("radio_action:stop", "Stop Broadcast Radio",
                        "Currently playing: " + MainActivity.PriorityRadioEngine.getActiveStationName(),
                        R.drawable.ic_auto_radio));
            }

            List<RadioEntry> stations = loadSavedRadioStations();
            for (int i = 0; i < stations.size(); i++) {
                RadioEntry st = stations.get(i);
                boolean active = isPlaying && curUrl != null && curUrl.equalsIgnoreCase(st.url);
                items.add(makePlayable(
                        "radio_idx:" + i,
                        (active ? "▶ " : "") + st.name,
                        active ? "Playing now (Auto-Duck ready)" : "Tap to stream with Scanner Auto-Duck",
                        R.drawable.ic_auto_radio
                ));
            }
            result.sendResult(items);
            return;
        }

        if (TAB_SCANNER.equals(parentId)) {
            List<MediaBrowser.MediaItem> items = new ArrayList<>();
            boolean appOpen = MainActivity.isScannerConnectedStatic();
            boolean sndOn = isEffectiveScannerSoundOn();
            boolean duckOn = MainActivity.PriorityRadioEngine.isAutoDuckEnabled(prefs);
            int dspMode = prefs.getInt("scanner_dsp_mode", prefs.getBoolean("scanner_dsp_on", true) ? 1 : 0);
            int eqPct = prefs.getInt("dsp_eq_pct", 75);
            int nrPct = prefs.getInt("nr_strength_pct", 55);
            String dspSummary = describeDspMode(dspMode, eqPct, nrPct);

            items.add(makePlayable("scan:toggle_scanner_audio",
                    "Scanner Audio: " + (sndOn ? "ON" : "OFF"),
                    appOpen ? "Live via ProScan App (with NR/EQ)"
                            : (headlessScannerAudioOn ? "Streaming direct from ProScan • Tap to mute" : "Tap to stream direct from ProScan server"),
                    R.drawable.ic_auto_scanner));
            items.add(makePlayable("scan:scanner_hold",
                    "Hold / Resume Channel",
                    "Direct to ProScan • Locks or releases frequency",
                    R.drawable.ic_auto_scanner));
            items.add(makePlayable("scan:scanner_scan",
                    "Resume Scan",
                    "Direct to ProScan • Send SCAN to UBCD260DN",
                    R.drawable.ic_auto_scanner));
            items.add(makePlayable("scan:scanner_lo",
                    "Lock Out Channel (L/O)",
                    "Direct to ProScan • Temporarily lock out frequency",
                    R.drawable.ic_auto_scanner));
            items.add(makePlayable("scan:cycle_dsp",
                    "DSP / NR: " + dspSummary,
                    appOpen ? "Tap to cycle OFF / EQ / NR / EQ+NR" : "Saved preference (applies when phone app is open)",
                    R.drawable.ic_auto_scanner));
            items.add(makePlayable("scan:toggle_dsp_all_off",
                    "DSP & NR: All OFF / Restore",
                    "Quickly mute/restore all audio filtering",
                    R.drawable.ic_auto_scanner));
            items.add(makePlayable("scan:toggle_duck",
                    "Radio Auto-Duck: " + (duckOn ? "ON" : "OFF"),
                    "Automatically mutes radio when scanner receives",
                    R.drawable.ic_auto_scanner));
            items.add(makePlayable("scan:reconnect_audio",
                    "Reconnect / Kick Audio",
                    "Re-probe Wi-Fi / Tailscale and restart scanner audio",
                    R.drawable.ic_auto_scanner));

            // Add saved Bank Profiles (falls back to shared storage or built-in defaults)
            for (String[] prof : loadBankProfiles()) {
                items.add(makePlayable(
                        "profile:" + prof[1] + "|" + prof[0],
                        "Bank Profile: " + prof[0],
                        "Banks " + prof[1].replace(",", " ") + " • Direct ProScan",
                        R.drawable.ic_auto_scanner
                ));
            }

            result.sendResult(items);
            return;
        }

        if (TAB_ARCHIVE.equals(parentId)) {
            result.detach();
            bgExec.execute(() -> {
                List<MediaBrowser.MediaItem> items = fetchRecentRecordingsItems();
                mainHandler.post(() -> {
                    try { result.sendResult(items); } catch (Exception ignored) {}
                });
            });
            return;
        }

        result.sendResult(new ArrayList<>());
    }

    private List<String[]> loadBankProfiles() {
        List<String[]> out = new ArrayList<>();
        try {
            String rawBp = prefs.getString("bank_profiles_json", "");
            if (rawBp == null || rawBp.trim().isEmpty()) {
                JSONObject shared = new JSONObject(prefs.getString("shared_web_storage", "{}"));
                rawBp = shared.optString("proscan_bank_profiles_v1", "");
            }
            if (rawBp != null && !rawBp.trim().isEmpty()) {
                JSONObject bpObj = new JSONObject(rawBp);
                JSONArray ps = bpObj.optJSONArray("profiles");
                if (ps != null) {
                    for (int i = 0; i < ps.length(); i++) {
                        JSONObject p = ps.optJSONObject(i);
                        if (p == null) continue;
                        String pName = p.optString("name", "").trim();
                        JSONArray bArr = p.optJSONArray("banks");
                        if (pName.isEmpty() || bArr == null) continue;
                        StringBuilder csv = new StringBuilder();
                        for (int j = 0; j < bArr.length(); j++) {
                            String b = bArr.optString(j, "").trim();
                            if (!b.isEmpty()) {
                                if (csv.length() > 0) csv.append(",");
                                csv.append(b);
                            }
                        }
                        if (csv.length() > 0) {
                            out.add(new String[]{pName, csv.toString()});
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        if (out.isEmpty()) {
            out.add(new String[]{"LISTENING", "1,2,4,5,8,9,0"});
            out.add(new String[]{"AWAY / REC", "6,7,8,9,0"});
            out.add(new String[]{"ALL BANKS", "1,2,3,4,5,6,7,8,9,0"});
            out.add(new String[]{"AIRBAND", "1"});
        }
        return out;
    }

    private MediaBrowser.MediaItem makeBrowsable(String id, String title, String subtitle, int iconRes) {
        MediaDescription desc = new MediaDescription.Builder()
                .setMediaId(id)
                .setTitle(title)
                .setSubtitle(subtitle)
                .setIconUri(resIconUri(iconRes))
                .build();
        return new MediaBrowser.MediaItem(desc, MediaBrowser.MediaItem.FLAG_BROWSABLE);
    }

    private MediaBrowser.MediaItem makePlayable(String id, String title, String subtitle, int iconRes) {
        MediaDescription desc = new MediaDescription.Builder()
                .setMediaId(id)
                .setTitle(title)
                .setSubtitle(subtitle)
                .setIconUri(resIconUri(iconRes))
                .build();
        return new MediaBrowser.MediaItem(desc, MediaBrowser.MediaItem.FLAG_PLAYABLE);
    }

    private String describeDspMode(int mode, int eqPct, int nrPct) {
        boolean eqOn = (mode & 1) == 1 && eqPct > 0;
        boolean nrOn = (mode >> 1) > 0 && nrPct > 0;
        if (eqOn && nrOn) return "EQ+NR " + nrPct + "%";
        if (nrOn) return "NR " + nrPct + "%";
        if (eqOn) return "EQ " + eqPct + "%";
        return "OFF";
    }

    private List<RadioEntry> loadSavedRadioStations() {
        List<RadioEntry> out = new ArrayList<>();
        try {
            String raw = prefs.getString("radio_stations_json", "[]");
            if (raw == null || raw.trim().length() <= 2) {
                JSONObject shared = new JSONObject(prefs.getString("shared_web_storage", "{}"));
                String fromShared = shared.optString("proscan_radio_stations_v3", "[]");
                if (fromShared != null && fromShared.trim().startsWith("[")) raw = fromShared;
            }
            if (raw != null && raw.trim().startsWith("[")) {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String nm = o.optString("name", "").trim();
                    String ur = o.optString("url", "").trim();
                    if (!nm.isEmpty() && !ur.isEmpty()) {
                        out.add(new RadioEntry(nm, ur));
                    }
                }
            }
        } catch (Exception ignored) {}
        if (out.isEmpty()) {
            out.add(new RadioEntry("talkSPORT", "https://radio.talksport.com/stream"));
            out.add(new RadioEntry("BBC Radio 5 Live", "https://as-hls-ww-live.akamaized.net/pool_89021708/live/ww/bbc_radio_five_live/bbc_radio_five_live.isml/bbc_radio_five_live-audio%3d96000.norewind.m3u8"));
        }
        return out;
    }

    // ==================== DIRECT PROSCAN HTTP ENGINE ====================

    private String normalizeBaseUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) {
            s = "http://" + s;
        }
        try {
            URL u = new URL(s);
            String host = u.getHost();
            if (host == null || host.isEmpty()) return "";
            int port = u.getPort();
            String proto = u.getProtocol();
            return proto + "://" + host + (port > 0 ? (":" + port) : "");
        } catch (Exception e) {
            while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
            return s;
        }
    }

    private String resolveProScanBaseUrl(boolean forceReprobe) {
        long now = System.currentTimeMillis();
        if (!forceReprobe && !cachedProScanBaseUrl.isEmpty() && (now - cachedProScanUrlMs) < 180_000L) {
            return cachedProScanBaseUrl;
        }
        List<String> candidates = new ArrayList<>();
        String[] rawList = new String[]{
                MainActivity.getActiveServerUrlStatic(prefs),
                prefs.getString("local_url", ""),
                prefs.getString("tailscale_url", "")
        };
        for (String r : rawList) {
            String norm = normalizeBaseUrl(r);
            if (!norm.isEmpty() && !candidates.contains(norm)) {
                candidates.add(norm);
            }
        }
        for (String base : candidates) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(base + "/r_u-1&,M=0,,,,md=0").openConnection();
                c.setConnectTimeout(1800);
                c.setReadTimeout(2000);
                c.setRequestMethod("GET");
                if (c.getResponseCode() == 200) {
                    cachedProScanBaseUrl = base;
                    cachedProScanUrlMs = System.currentTimeMillis();
                    return base;
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return "";
    }

    private boolean ensureProScanLoggedIn(String base, boolean force) {
        if (base == null || base.isEmpty()) return false;
        String pw = prefs.getString("proscan_login_password", "");
        if (pw == null || pw.trim().isEmpty()) {
            return true;
        }
        long now = System.currentTimeMillis();
        if (!force && base.equals(loggedInBaseUrl) && (now - lastLoginMs) < 12 * 60 * 1000L) {
            return true;
        }
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(base + "/").openConnection();
            conn.setConnectTimeout(2200);
            conn.setReadTimeout(2500);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("x-custom-header", "password=" + pw.trim() + "&login=Log In");
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(0);
            try (OutputStream os = conn.getOutputStream()) {
                os.flush();
            }
            int code = conn.getResponseCode();
            Map<String, List<String>> hdrs = conn.getHeaderFields();
            if (hdrs != null) {
                List<String> cookies = null;
                for (Map.Entry<String, List<String>> e : hdrs.entrySet()) {
                    if (e.getKey() != null && e.getKey().equalsIgnoreCase("Set-Cookie")) {
                        cookies = e.getValue();
                        break;
                    }
                }
                if (cookies != null && !cookies.isEmpty()) {
                    StringBuilder cb = new StringBuilder();
                    for (String ck : cookies) {
                        if (ck == null) continue;
                        String pair = ck.split(";")[0].trim();
                        if (!pair.isEmpty()) {
                            if (cb.length() > 0) cb.append("; ");
                            cb.append(pair);
                        }
                    }
                    if (cb.length() > 0) proscanCookieHeader = cb.toString();
                }
            }
            String body = "";
            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                body = sb.toString().trim();
            } catch (Exception ignored) {}
            if (code == 200 && !"Incorrect Password".equalsIgnoreCase(body)) {
                loggedInBaseUrl = base;
                lastLoginMs = System.currentTimeMillis();
                return true;
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return false;
    }

    private String httpGetString(String urlStr, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestMethod("GET");
            if (!proscanCookieHeader.isEmpty()) {
                conn.setRequestProperty("Cookie", proscanCookieHeader);
            }
            if (conn.getResponseCode() == 200) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] buf = new char[4096];
                    int n;
                    while ((n = br.read(buf)) != -1) {
                        sb.append(buf, 0, n);
                    }
                }
                return sb.toString();
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private String parseProScanMetadataLine(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String[] lines = raw.split("\\r?\\n");
        String infoLine = "";
        for (String ln : lines) {
            if (ln != null && ln.contains(",")) {
                infoLine = ln;
                break;
            }
        }
        if (infoLine.isEmpty()) return "";
        int c1 = infoLine.indexOf(',');
        if (c1 < 0) return "";
        int c2 = infoLine.indexOf(',', c1 + 1);
        if (c2 < 0) return "";
        int stIdx = infoLine.indexOf(",ST=", c2 + 1);
        if (stIdx > c2) {
            return infoLine.substring(c2 + 1, stIdx).trim();
        }
        int c3 = infoLine.indexOf(',', c2 + 1);
        if (c3 > c2) {
            return infoLine.substring(c2 + 1, c3).trim();
        }
        return infoLine.substring(c2 + 1).trim();
    }

    private boolean isMetadataReceiving(String meta) {
        if (meta == null) return false;
        String m = meta.trim();
        if (m.isEmpty()) return false;
        String low = m.toLowerCase(Locale.ROOT);
        if (low.equals("scanning") || low.equals("scanner not connected") || low.equals("not connected")
                || low.equals("nothing to scan") || low.equals("id scan") || low.equals("id search")
                || low.equals("searching") || low.startsWith("search")) {
            return false;
        }
        return true;
    }

    private boolean sendProScanButtonDirect(String base, String buttonId) {
        if (base == null || base.isEmpty() || buttonId == null || buttonId.isEmpty()) return false;
        ensureProScanLoggedIn(base, false);
        String r1 = httpGetString(base + "/?control=" + buttonId + ",mousedown", 2200);
        try { Thread.sleep(70L); } catch (InterruptedException ignored) {}
        String r2 = httpGetString(base + "/?control=" + buttonId + ",mouseup", 2200);
        return r1 != null || r2 != null;
    }

    private void executeDirectButtonAsync(final String buttonId, final String friendlyLabel) {
        cmdExec.execute(() -> {
            String base = resolveProScanBaseUrl(false);
            if (base.isEmpty()) base = resolveProScanBaseUrl(true);
            if (base.isEmpty()) {
                mainHandler.post(() -> updateSessionDisplay("ProScan Server Offline",
                        "Check Wi-Fi / Tailscale connection", lastPlaying));
                return;
            }
            boolean ok = sendProScanButtonDirect(base, buttonId);
            if (!ok) {
                base = resolveProScanBaseUrl(true);
                if (!base.isEmpty()) {
                    ensureProScanLoggedIn(base, true);
                    ok = sendProScanButtonDirect(base, buttonId);
                }
            }
            final boolean finalOk = ok;
            mainHandler.post(() -> {
                if (finalOk) {
                    updateSessionDisplay("Scanner: " + friendlyLabel,
                            headlessScannerAudioOn ? "Sent directly to ProScan • Audio ON" : "Sent directly to ProScan",
                            isEffectiveScannerSoundOn() || MainActivity.PriorityRadioEngine.isRadioPlaying());
                } else {
                    updateSessionDisplay("ProScan Command Failed",
                            "Check server & remote login password", lastPlaying);
                }
                notifyChildrenChanged(TAB_SCANNER);
            });
        });
    }

    // ==================== DIRECT HEADLESS BANK PROFILE SWITCHING ====================

    private static double lumAt(Bitmap bmp, int w, int h, int x, int y) {
        double sx = w / 281.0;
        double sy = h / 119.0;
        int rx = Math.max(0, Math.min(w - 1, (int) Math.round(x * sx)));
        int ry = Math.max(0, Math.min(h - 1, (int) Math.round(y * sy)));
        int px = bmp.getPixel(rx, ry);
        return (Color.red(px) * 299 + Color.green(px) * 587 + Color.blue(px) * 114) / 1000.0;
    }

    private static int countInk(Bitmap bmp, int w, int h, double bgLum, int x0, int x1, int[] yRows) {
        int c = 0;
        for (int yy : yRows) {
            for (int xx = x0; xx <= x1; xx++) {
                if (Math.abs(lumAt(bmp, w, h, xx, yy) - bgLum) > 40.0) {
                    c++;
                }
            }
        }
        return c;
    }

    private LcdBankSnapshot readLcdBanksOnceDirect(String base) {
        String raw = httpGetString(base + "/r_u-2&,M=0,,,,md=0", 3200);
        if (raw == null || raw.isEmpty()) return new LcdBankSnapshot(false, "", null);
        String meta = parseProScanMetadataLine(raw);
        String[] lines = raw.split("\\r?\\n");
        // Find LCD PNG (index 3 in ProScan r_u-2: [0] empty, [1] meta, [2] panel, [3] LCD, [4] freq)
        String lcdB64 = (lines.length > 3 && lines[3] != null && lines[3].length() > 100) ? lines[3].trim() : "";
        if (lcdB64.isEmpty()) return new LcdBankSnapshot(false, meta, null);

        Bitmap bmp = null;
        try {
            byte[] bytes = Base64.decode(lcdB64, Base64.DEFAULT);
            bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (bmp == null) return new LcdBankSnapshot(false, meta, null);
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            if (w < 60 || h < 40) return new LcdBankSnapshot(false, meta, null);

            double bgLum = lumAt(bmp, w, h, 10, 112);
            if (countInk(bmp, w, h, bgLum, 8, 17, LCD_ALL_Y) < 15
                    || countInk(bmp, w, h, bgLum, 23, 32, LCD_ALL_Y) < 15
                    || countInk(bmp, w, h, bgLum, 38, 48, LCD_ALL_Y) < 15) {
                return new LcdBankSnapshot(false, meta, null);
            }

            Map<String, String> states = new HashMap<>();
            for (String bk : BANK_ORDER) {
                int[] box = BANK_LCD_BOXES.get(bk);
                int tb = countInk(bmp, w, h, bgLum, box[0], box[1], LCD_TB_Y);
                int md = countInk(bmp, w, h, bgLum, box[0], box[1], LCD_MID_Y);
                if (tb >= 10) states.put(bk, "ON");
                else if (md >= 4) states.put(bk, "OFF");
                else states.put(bk, "BLINK");
            }
            return new LcdBankSnapshot(true, meta, states);
        } catch (Exception e) {
            return new LcdBankSnapshot(false, meta, null);
        } finally {
            if (bmp != null) {
                try { bmp.recycle(); } catch (Exception ignored) {}
            }
        }
    }

    private void ensureScanningModeDirect(String base) {
        LcdBankSnapshot s0 = readLcdBanksOnceDirect(base);
        if (!s0.ok || isMetadataReceiving(s0.metadata)) {
            sendProScanButtonDirect(base, "ScannerButton18"); // SCAN
            try { Thread.sleep(520L); } catch (InterruptedException ignored) {}
        }
    }

    private Map<String, Boolean> readLiveBanksStableDirect(String base) {
        Map<String, Boolean> seenOn = new LinkedHashMap<>();
        for (String bk : BANK_ORDER) seenOn.put(bk, false);
        int okCount = 0;
        for (int i = 0; i < 8; i++) {
            LcdBankSnapshot s = readLcdBanksOnceDirect(base);
            if (s.ok && s.states != null) {
                okCount++;
                for (String bk : BANK_ORDER) {
                    if ("ON".equals(s.states.get(bk))) seenOn.put(bk, true);
                }
            }
            if (i < 7) {
                try { Thread.sleep(190L); } catch (InterruptedException ignored) {}
            }
        }
        return okCount > 0 ? seenOn : null;
    }

    private boolean waitBankFlipConfirmedDirect(String base, String bk, boolean wantOn) {
        if (wantOn) {
            try { Thread.sleep(280L); } catch (InterruptedException ignored) {}
            for (int p = 0; p < 11; p++) {
                LcdBankSnapshot s = readLcdBanksOnceDirect(base);
                if (s.ok && s.states != null && "ON".equals(s.states.get(bk))) return true;
                try { Thread.sleep(180L); } catch (InterruptedException ignored) {}
            }
            return false;
        } else {
            try { Thread.sleep(420L); } catch (InterruptedException ignored) {}
            for (int p = 0; p < 8; p++) {
                LcdBankSnapshot s = readLcdBanksOnceDirect(base);
                if (s.ok && s.states != null && "ON".equals(s.states.get(bk))) return false;
                try { Thread.sleep(185L); } catch (InterruptedException ignored) {}
            }
            return true;
        }
    }

    private void applyBankProfileDirectAsync(final String banksCsv, final String profileName) {
        if (bankProfileBusy) {
            updateSessionDisplay("Profile Busy", "Wait for bank switch to finish", lastPlaying);
            return;
        }
        final Set<String> targetSet = new HashSet<>();
        for (String part : banksCsv.split(",")) {
            String t = part.trim();
            if (BANK_BUTTONS.containsKey(t)) targetSet.add(t);
        }
        if (targetSet.isEmpty()) return;

        bankProfileBusy = true;
        updateSessionDisplay("Profile: " + profileName, "Reading scanner LCD...", lastPlaying);

        cmdExec.execute(() -> {
            try {
                String base = resolveProScanBaseUrl(false);
                if (base.isEmpty()) base = resolveProScanBaseUrl(true);
                if (base.isEmpty()) {
                    mainHandler.post(() -> updateSessionDisplay("ProScan Server Offline",
                            "Check Wi-Fi / Tailscale", lastPlaying));
                    return;
                }
                ensureProScanLoggedIn(base, false);

                String finalActiveStr = "";
                for (int pass = 0; pass < 2; pass++) {
                    ensureScanningModeDirect(base);
                    Map<String, Boolean> curMap = readLiveBanksStableDirect(base);
                    if (curMap == null) {
                        mainHandler.post(() -> updateSessionDisplay("Profile: " + profileName,
                                "Scanner LCD not ready (check connection)", lastPlaying));
                        return;
                    }
                    List<String> turnOn = new ArrayList<>();
                    List<String> turnOff = new ArrayList<>();
                    for (String bk : BANK_ORDER) {
                        boolean cur = Boolean.TRUE.equals(curMap.get(bk));
                        boolean des = targetSet.contains(bk);
                        if (!cur && des) turnOn.add(bk);
                        else if (cur && !des) turnOff.add(bk);
                    }
                    if (turnOn.isEmpty() && turnOff.isEmpty()) {
                        StringBuilder sb = new StringBuilder();
                        for (String bk : BANK_ORDER) if (Boolean.TRUE.equals(curMap.get(bk))) sb.append(bk);
                        finalActiveStr = sb.toString();
                        break;
                    }

                    // Always turn desired banks ON first before turning old banks OFF
                    List<String[]> ops = new ArrayList<>();
                    for (String bk : turnOn) ops.add(new String[]{bk, "1"});
                    for (String bk : turnOff) ops.add(new String[]{bk, "0"});

                    for (int i = 0; i < ops.size(); i++) {
                        final String bk = ops.get(i)[0];
                        final boolean wantOn = "1".equals(ops.get(i)[1]);
                        final String btn = BANK_BUTTONS.get(bk);
                        final int stepNum = i + 1;
                        final int totalSteps = ops.size();
                        for (int retry = 0; retry < 3; retry++) {
                            ensureScanningModeDirect(base);
                            sendProScanButtonDirect(base, btn);
                            mainHandler.post(() -> updateSessionDisplay(
                                    "Profile: " + profileName,
                                    (wantOn ? "+B" : "-B") + bk + " (" + stepNum + "/" + totalSteps + ")",
                                    lastPlaying
                            ));
                            if (waitBankFlipConfirmedDirect(base, bk, wantOn)) {
                                break;
                            }
                        }
                    }
                    if (pass == 0) {
                        try { Thread.sleep(450L); } catch (InterruptedException ignored) {}
                    } else {
                        Map<String, Boolean> fin = readLiveBanksStableDirect(base);
                        if (fin != null) {
                            StringBuilder sb = new StringBuilder();
                            for (String bk : BANK_ORDER) if (Boolean.TRUE.equals(fin.get(bk))) sb.append(bk);
                            finalActiveStr = sb.toString();
                        }
                    }
                }

                if (finalActiveStr.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (String bk : BANK_ORDER) if (targetSet.contains(bk)) sb.append(bk);
                    finalActiveStr = sb.toString();
                }
                final String resultBanks = finalActiveStr;
                mainHandler.post(() -> updateSessionDisplay(
                        "Profile: " + profileName + " ✓",
                        "Active Banks: " + resultBanks,
                        isEffectiveScannerSoundOn() || MainActivity.PriorityRadioEngine.isRadioPlaying()
                ));
            } catch (Exception e) {
                mainHandler.post(() -> updateSessionDisplay("Profile Error", profileName, lastPlaying));
            } finally {
                bankProfileBusy = false;
            }
        });
    }

    // ==================== DIRECT HEADLESS SCANNER AUDIO + AUTO-DUCK ====================

    private void startHeadlessScannerAudio(final boolean forceReprobe) {
        stopArchivePlayback(false);
        headlessScannerAudioOn = true;
        final int gen = ++headlessReconnectGeneration;

        updateSessionDisplay("Connecting Scanner...", "Direct to ProScan Server", true);
        AudioKeepAliveService.updateNotificationState(
                getApplicationContext(),
                "UBCD260DN Live Scanner",
                "Connecting direct via Android Auto...",
                true,
                MainActivity.PriorityRadioEngine.isAutoDuckEnabled(prefs)
        );
        notifyChildrenChanged(TAB_SCANNER);

        cmdExec.execute(() -> {
            String base = resolveProScanBaseUrl(forceReprobe);
            if (base.isEmpty()) base = resolveProScanBaseUrl(true);
            if (!headlessScannerAudioOn || gen != headlessReconnectGeneration) return;
            if (base.isEmpty()) {
                mainHandler.post(() -> {
                    headlessScannerAudioOn = false;
                    updateSessionDisplay("ProScan Server Offline",
                            "Check Wi-Fi / Tailscale", MainActivity.PriorityRadioEngine.isRadioPlaying());
                    notifyChildrenChanged(TAB_SCANNER);
                });
                return;
            }

            final String streamUrl = base + "/HTMLAudioPlayerstream";
            final String activeBase = base;
            mainHandler.post(() -> {
                if (!headlessScannerAudioOn || gen != headlessReconnectGeneration) return;
                releaseHeadlessPlayerOnly();
                try {
                    MediaPlayer mp = new MediaPlayer();
                    if (Build.VERSION.SDK_INT >= 21) {
                        mp.setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build());
                    } else {
                        mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
                    }
                    mp.setDataSource(streamUrl);
                    mp.setOnPreparedListener(p -> {
                        if (!headlessScannerAudioOn || gen != headlessReconnectGeneration) {
                            try { p.release(); } catch (Exception ignored) {}
                            return;
                        }
                        try {
                            p.start();
                            startRxMetadataPoller(activeBase);
                            String title = MainActivity.PriorityRadioEngine.isRadioPlaying()
                                    ? ("Radio: " + MainActivity.PriorityRadioEngine.getActiveStationName())
                                    : "UBCD260DN Scanning";
                            String sub = MainActivity.PriorityRadioEngine.isRadioPlaying()
                                    ? "Auto-Duck Active • Direct Scanner ON"
                                    : "Live Scanner Audio • ProScan Direct";
                            updateSessionDisplay(title, sub, true);
                            AudioKeepAliveService.updateNotificationState(
                                    getApplicationContext(),
                                    title,
                                    sub,
                                    true,
                                    MainActivity.PriorityRadioEngine.isAutoDuckEnabled(prefs)
                            );
                            notifyChildrenChanged(TAB_SCANNER);
                        } catch (Exception ignored) {}
                    });
                    mp.setOnErrorListener((p, what, extra) -> {
                        if (headlessScannerAudioOn && gen == headlessReconnectGeneration) {
                            scheduleHeadlessReconnect(gen);
                        }
                        return true;
                    });
                    mp.setOnCompletionListener(p -> {
                        if (headlessScannerAudioOn && gen == headlessReconnectGeneration) {
                            scheduleHeadlessReconnect(gen);
                        }
                    });
                    headlessScannerPlayer = mp;
                    mp.prepareAsync();
                } catch (Exception e) {
                    scheduleHeadlessReconnect(gen);
                }
            });
        });
    }

    private void scheduleHeadlessReconnect(final int gen) {
        releaseHeadlessPlayerOnly();
        mainHandler.postDelayed(() -> {
            if (headlessScannerAudioOn && gen == headlessReconnectGeneration && !MainActivity.isScannerConnectedStatic()) {
                startHeadlessScannerAudio(true);
            }
        }, 2500L);
    }

    private void releaseHeadlessPlayerOnly() {
        MediaPlayer mp = headlessScannerPlayer;
        headlessScannerPlayer = null;
        if (mp != null) {
            try { if (mp.isPlaying()) mp.stop(); } catch (Exception ignored) {}
            try { mp.release(); } catch (Exception ignored) {}
        }
    }

    private void stopHeadlessScannerAudio(boolean updateUi) {
        headlessScannerAudioOn = false;
        headlessReconnectGeneration++;
        stopRxMetadataPoller();
        releaseHeadlessPlayerOnly();
        if (headlessRxActive) {
            headlessRxActive = false;
            MainActivity.PriorityRadioEngine.onScannerRxStateChanged(prefs, false, false, 0);
        }
        headlessLastChannel = "";
        if (updateUi) {
            boolean radOn = MainActivity.PriorityRadioEngine.isRadioPlaying();
            updateSessionDisplay(
                    radOn ? ("Radio: " + MainActivity.PriorityRadioEngine.getActiveStationName()) : "Scanner Audio OFF",
                    radOn ? "Broadcast Radio Only" : "Direct ProScan Ready",
                    radOn
            );
            notifyChildrenChanged(TAB_SCANNER);
        }
    }

    private void startRxMetadataPoller(final String base) {
        stopRxMetadataPoller();
        rxPollFuture = rxPollExec.scheduleWithFixedDelay(() -> {
            if (!headlessScannerAudioOn || MainActivity.isScannerConnectedStatic()) return;
            try {
                String raw = httpGetString(base + "/r_u-1&,M=0,,,,md=0", 1600);
                if (raw == null || raw.isEmpty()) return;
                String meta = parseProScanMetadataLine(raw);
                boolean rxNow = isMetadataReceiving(meta);

                if (rxNow) {
                    if (!headlessRxActive) {
                        headlessRxActive = true;
                        headlessRxStartMs = System.currentTimeMillis();
                        MainActivity.PriorityRadioEngine.onScannerRxStateChanged(prefs, true, false, 0);
                    }
                    if (!meta.equals(headlessLastChannel)) {
                        headlessLastChannel = meta;
                        final String chTitle = meta;
                        mainHandler.post(() -> {
                            if (!headlessScannerAudioOn) return;
                            String sub = MainActivity.PriorityRadioEngine.isRadioPlaying()
                                    ? "Live RX • Radio Auto-Ducked"
                                    : "Live Scanner RX • ProScan Direct";
                            updateSessionDisplay(chTitle, sub, true);
                            AudioKeepAliveService.updateNotificationState(
                                    getApplicationContext(),
                                    "RX: " + chTitle,
                                    sub,
                                    true,
                                    MainActivity.PriorityRadioEngine.isAutoDuckEnabled(prefs)
                            );
                        });
                    }
                } else if (headlessRxActive) {
                    headlessRxActive = false;
                    int dur = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, System.currentTimeMillis() - headlessRxStartMs));
                    headlessLastChannel = "";
                    MainActivity.PriorityRadioEngine.onScannerRxStateChanged(prefs, false, false, dur);
                    mainHandler.post(() -> {
                        if (!headlessScannerAudioOn) return;
                        boolean radOn = MainActivity.PriorityRadioEngine.isRadioPlaying();
                        String title = radOn
                                ? ("Radio: " + MainActivity.PriorityRadioEngine.getActiveStationName())
                                : "UBCD260DN Scanning";
                        String sub = radOn
                                ? "Auto-Duck Active • Direct Scanner ON"
                                : "Live Scanner Audio • ProScan Direct";
                        updateSessionDisplay(title, sub, true);
                    });
                }
            } catch (Exception ignored) {}
        }, 300L, 450L, TimeUnit.MILLISECONDS);
    }

    private void stopRxMetadataPoller() {
        ScheduledFuture<?> f = rxPollFuture;
        rxPollFuture = null;
        if (f != null) {
            try { f.cancel(true); } catch (Exception ignored) {}
        }
    }

    // ==================== ARCHIVE RECORDINGS (:5055) ====================

    private String resolveTranscriberBaseUrl() {
        String[] candidates = new String[]{
                cachedProScanBaseUrl,
                MainActivity.getActiveServerUrlStatic(prefs),
                prefs.getString("local_url", ""),
                prefs.getString("tailscale_url", "")
        };
        Set<String> triedHosts = new HashSet<>();
        for (String cand : candidates) {
            String norm = normalizeBaseUrl(cand);
            if (norm.isEmpty()) continue;
            try {
                URL u = new URL(norm);
                String host = u.getHost();
                if (host == null || host.isEmpty() || triedHosts.contains(host)) continue;
                triedHosts.add(host);
                String base = "http://" + host + ":5055";
                HttpURLConnection c = (HttpURLConnection) new URL(base + "/api/recordings").openConnection();
                c.setConnectTimeout(2200);
                c.setReadTimeout(2200);
                c.setRequestMethod("GET");
                int code = c.getResponseCode();
                c.disconnect();
                if (code == 200) return base;
            } catch (Exception ignored) {}
        }
        return "";
    }

    private List<MediaBrowser.MediaItem> fetchRecentRecordingsItems() {
        List<MediaBrowser.MediaItem> items = new ArrayList<>();
        String base = resolveTranscriberBaseUrl();
        if (base.isEmpty()) {
            items.add(makePlayable("archive_err:offline", "PC Transcriber Offline",
                    "Check Wi-Fi / Tailscale and PC script on port 5055", R.drawable.ic_auto_archive));
            return items;
        }
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(base + "/api/recordings").openConnection();
            conn.setConnectTimeout(3500);
            conn.setReadTimeout(4500);
            if (conn.getResponseCode() == 200) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                JSONArray arr = new JSONArray(sb.toString());
                synchronized (cachedRecordings) {
                    cachedRecordings.clear();
                    int limit = Math.min(35, arr.length());
                    for (int i = 0; i < limit; i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        String fileId = o.optString("fileId", "").trim();
                        if (fileId.isEmpty()) continue;
                        String name = o.optString("name", "").trim();
                        String freq = o.optString("freq", "").trim();
                        String timeStr = o.optString("timeStr", "").trim();
                        String dur = o.optString("dur", "").trim();
                        String transcript = o.optString("transcript", "").trim();
                        String title = !name.isEmpty()
                                ? (!freq.isEmpty() ? (name + " (" + freq + ")") : name)
                                : (!freq.isEmpty() ? freq : fileId);
                        StringBuilder sub = new StringBuilder();
                        if (!timeStr.isEmpty()) sub.append(timeStr);
                        if (!dur.isEmpty()) {
                            if (sub.length() > 0) sub.append(" • ");
                            sub.append(dur);
                        }
                        if (!transcript.isEmpty()) {
                            if (sub.length() > 0) sub.append(" — ");
                            sub.append(transcript.length() > 75 ? transcript.substring(0, 72) + "..." : transcript);
                        }
                        String playUrl = base + "/api/play?id=" + URLEncoder.encode(fileId, "UTF-8");
                        ArchiveEntry entry = new ArchiveEntry(fileId, title, sub.toString(), playUrl);
                        int idx = cachedRecordings.size();
                        cachedRecordings.add(entry);
                        items.add(makePlayable("archive_idx:" + idx, entry.title, entry.subtitle, R.drawable.ic_auto_archive));
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        if (items.isEmpty()) {
            items.add(makePlayable("archive_err:empty", "No Recent Recordings",
                    "New recordings will appear here automatically", R.drawable.ic_auto_archive));
        }
        return items;
    }

    private void playArchiveEntryAt(final int idx) {
        final ArchiveEntry target;
        synchronized (cachedRecordings) {
            if (idx < 0 || idx >= cachedRecordings.size()) return;
            target = cachedRecordings.get(idx);
        }
        stopArchivePlayback(false);
        activeArchiveIdx = idx;
        playingArchiveMode = true;
        MainActivity.PriorityRadioEngine.onTtsSpeechStateChanged(prefs, true);
        updateSessionDisplay(target.title, target.subtitle.isEmpty() ? "Playing Recording..." : target.subtitle, true);

        bgExec.execute(() -> {
            try {
                MediaPlayer mp = new MediaPlayer();
                if (Build.VERSION.SDK_INT >= 21) {
                    mp.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build());
                } else {
                    mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
                }
                mp.setDataSource(target.playUrl);
                mp.setOnPreparedListener(p -> {
                    try {
                        p.start();
                        mainHandler.post(() -> updateSessionDisplay(target.title, target.subtitle, true));
                    } catch (Exception ignored) {}
                });
                mp.setOnCompletionListener(p -> mainHandler.post(() -> stopArchivePlayback(true)));
                mp.setOnErrorListener((p, w, ex) -> {
                    mainHandler.post(() -> {
                        stopArchivePlayback(true);
                        updateSessionDisplay("Playback Error", target.title, false);
                    });
                    return true;
                });
                archivePlayer = mp;
                mp.prepareAsync();
            } catch (Exception e) {
                mainHandler.post(() -> stopArchivePlayback(true));
            }
        });
    }

    private void stopArchivePlayback(boolean restoreRadioDuck) {
        playingArchiveMode = false;
        MediaPlayer mp = archivePlayer;
        archivePlayer = null;
        if (mp != null) {
            try { if (mp.isPlaying()) mp.stop(); } catch (Exception ignored) {}
            try { mp.release(); } catch (Exception ignored) {}
        }
        if (restoreRadioDuck) {
            MainActivity.PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
            if (MainActivity.PriorityRadioEngine.isRadioPlaying()) {
                updateSessionDisplay("Radio: " + MainActivity.PriorityRadioEngine.getActiveStationName(),
                        "Auto-Duck Active • ProScan", true);
            } else {
                updateSessionDisplay(lastTitle, lastSubtitle, isEffectiveScannerSoundOn());
            }
        }
    }

    // ==================== RADIO + DSP HELPERS ====================

    private void playRadioStation(final String url, final String name) {
        stopArchivePlayback(false);
        MainActivity.PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
        MainActivity.PriorityRadioEngine.startStation(
                getApplicationContext(),
                prefs,
                url,
                name,
                () -> mainHandler.post(() -> {
                    String sub = headlessScannerAudioOn ? "Auto-Duck Active • Direct Scanner ON" : "Auto-Duck Active • ProScan";
                    updateSessionDisplay("Radio: " + name, sub, true);
                    AudioKeepAliveService.updateNotificationState(
                            getApplicationContext(),
                            "Radio: " + name,
                            sub,
                            true,
                            MainActivity.PriorityRadioEngine.isAutoDuckEnabled(prefs)
                    );
                }),
                () -> mainHandler.post(() -> updateSessionDisplay("Stream Error", name, false))
        );
        MainActivity.PriorityRadioEngine.notifyStationChanged(url, name, true, "android_auto");
        MainActivity.announceRadioStationIfVoiceOn(name);
        updateSessionDisplay("Radio: " + name, "Connecting...", true);
    }

    private void cycleRadioStation(int delta) {
        List<RadioEntry> stations = loadSavedRadioStations();
        if (stations.isEmpty()) return;
        String curUrl = MainActivity.PriorityRadioEngine.getActiveStationUrl();
        if (curUrl == null || curUrl.isEmpty()) curUrl = prefs.getString("last_radio_url", "");
        int curIdx = -1;
        for (int i = 0; i < stations.size(); i++) {
            if (stations.get(i).url.equalsIgnoreCase(curUrl)) {
                curIdx = i;
                break;
            }
        }
        int nextIdx = (curIdx == -1) ? 0 : ((curIdx + delta + stations.size()) % stations.size());
        RadioEntry next = stations.get(nextIdx);
        playRadioStation(next.url, next.name);
    }

    private void toggleTalksportAnd5LiveFallback() {
        if (MainActivity.executeAutoScannerAction(this, "toggle_ts_r5")) {
            return;
        }
        List<RadioEntry> stations = loadSavedRadioStations();
        RadioEntry ts = null, r5 = null;
        for (RadioEntry s : stations) {
            String n = s.name.toLowerCase(Locale.ROOT);
            String u = s.url.toLowerCase(Locale.ROOT);
            if (ts == null && !n.contains("2") && (n.contains("talksport") || u.contains("talksport"))) ts = s;
            if (r5 == null && !n.contains("extra") && (n.contains("5 live") || n.contains("radio 5") || u.contains("five_live"))) r5 = s;
        }
        String curName = MainActivity.PriorityRadioEngine.getActiveStationName().toLowerCase(Locale.ROOT);
        boolean onTs = MainActivity.PriorityRadioEngine.isRadioPlaying() && curName.contains("talksport") && !curName.contains("2");
        RadioEntry pick = onTs ? (r5 != null ? r5 : ts) : (ts != null ? ts : r5);
        if (pick != null) playRadioStation(pick.url, pick.name);
    }

    private void cycleDspPreferenceHeadless() {
        int cur = prefs.getInt("scanner_dsp_mode", prefs.getBoolean("scanner_dsp_on", true) ? 1 : 0);
        boolean curEq = (cur & 1) == 1;
        boolean curNr = (cur >> 1) > 0;
        int nrPct = prefs.getInt("nr_strength_pct", 55);
        int eqPct = prefs.getInt("dsp_eq_pct", 75);
        int nrLvl = nrPct >= 75 ? 2 : 1;
        int nxt = (!curEq && !curNr) ? 1 : ((curEq && !curNr) ? (nrLvl << 1) : ((!curEq && curNr) ? ((nrLvl << 1) | 1) : 0));
        prefs.edit().putInt("scanner_dsp_mode", nxt).putBoolean("scanner_dsp_on", nxt > 0).apply();
        updateSessionDisplay("DSP / NR: " + describeDspMode(nxt, eqPct, nrPct),
                "Saved (applies when phone app is open)", lastPlaying);
        notifyChildrenChanged(TAB_SCANNER);
    }

    private void toggleDspAllOffHeadless() {
        int cur = prefs.getInt("scanner_dsp_mode", prefs.getBoolean("scanner_dsp_on", true) ? 1 : 0);
        int nrPct = prefs.getInt("nr_strength_pct", 55);
        int eqPct = prefs.getInt("dsp_eq_pct", 75);
        int nxt;
        if (cur > 0) {
            prefs.edit().putInt("last_active_dsp_mode", cur).putInt("scanner_dsp_mode", 0).putBoolean("scanner_dsp_on", false).apply();
            nxt = 0;
        } else {
            int saved = prefs.getInt("last_active_dsp_mode", 0);
            int fb = ((nrPct > 0 ? ((nrPct >= 75 ? 2 : 1) << 1) : 0) | (eqPct > 0 ? 1 : 0));
            nxt = saved > 0 ? saved : (fb > 0 ? fb : 1);
            prefs.edit().putInt("scanner_dsp_mode", nxt).putBoolean("scanner_dsp_on", nxt > 0).apply();
        }
        updateSessionDisplay("DSP / NR: " + describeDspMode(nxt, eqPct, nrPct),
                "Saved (applies when phone app is open)", lastPlaying);
        notifyChildrenChanged(TAB_SCANNER);
    }

    private void toggleScannerAudioSmart() {
        if (MainActivity.isScannerConnectedStatic()) {
            MainActivity.executeAutoScannerAction(this, "toggle_scanner_audio");
            mainHandler.postDelayed(() -> {
                updateSessionDisplay(lastTitle,
                        MainActivity.isScannerSoundOn() ? "Scanner Audio ON" : "Scanner Audio OFF",
                        MainActivity.isScannerSoundOn() || MainActivity.PriorityRadioEngine.isRadioPlaying());
                notifyChildrenChanged(TAB_SCANNER);
            }, 250L);
        } else {
            if (headlessScannerAudioOn) {
                stopHeadlessScannerAudio(true);
            } else {
                startHeadlessScannerAudio(false);
            }
        }
    }

    private void updateSessionDisplay(String title, String subtitle, boolean playing) {
        if (session == null) return;
        if (title != null && !title.trim().isEmpty()) lastTitle = title.trim();
        if (subtitle != null && !subtitle.trim().isEmpty()) lastSubtitle = subtitle.trim();
        lastPlaying = playing;
        try {
            session.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, lastTitle)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, lastSubtitle)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, "ProScan UBCD260DN")
                    .build());

            long actions = PlaybackState.ACTION_PLAY
                    | PlaybackState.ACTION_PAUSE
                    | PlaybackState.ACTION_PLAY_PAUSE
                    | PlaybackState.ACTION_STOP
                    | PlaybackState.ACTION_SKIP_TO_NEXT
                    | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    | PlaybackState.ACTION_PLAY_FROM_MEDIA_ID;

            PlaybackState.Builder psb = new PlaybackState.Builder()
                    .setActions(actions)
                    .setState(lastPlaying ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                            PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                            lastPlaying ? 1.0f : 0.0f);

            psb.addCustomAction(new PlaybackState.CustomAction.Builder(
                    CUSTOM_HOLD,
                    "Hold / Resume",
                    android.R.drawable.ic_media_pause
            ).build());

            psb.addCustomAction(new PlaybackState.CustomAction.Builder(
                    CUSTOM_SCANNER_AUDIO,
                    isEffectiveScannerSoundOn() ? "Mute Scanner" : "Unmute Scanner",
                    android.R.drawable.ic_lock_silent_mode_off
            ).build());

            psb.addCustomAction(new PlaybackState.CustomAction.Builder(
                    CUSTOM_TS_R5,
                    "TS / 5 Live",
                    android.R.drawable.ic_menu_revert
            ).build());

            psb.addCustomAction(new PlaybackState.CustomAction.Builder(
                    CUSTOM_CYCLE_DSP,
                    "Cycle DSP/NR",
                    android.R.drawable.ic_menu_manage
            ).build());

            session.setPlaybackState(psb.build());
        } catch (Exception ignored) {}
    }

    private final class AutoSessionCallback extends MediaSession.Callback {

        @Override
        public void onPlay() {
            if (playingArchiveMode && archivePlayer != null) {
                try {
                    archivePlayer.start();
                    updateSessionDisplay(lastTitle, lastSubtitle, true);
                    return;
                } catch (Exception ignored) {}
            }
            if (MainActivity.PriorityRadioEngine.isRadioPlaying()) {
                updateSessionDisplay("Radio: " + MainActivity.PriorityRadioEngine.getActiveStationName(),
                        headlessScannerAudioOn ? "Auto-Duck Active • Direct Scanner ON" : "Auto-Duck Active • ProScan", true);
                return;
            }
            String lastUrl = MainActivity.PriorityRadioEngine.getActiveStationUrl();
            String lastName = MainActivity.PriorityRadioEngine.getActiveStationName();
            if (lastUrl == null || lastUrl.isEmpty()) {
                lastUrl = prefs.getString("last_radio_url", "");
                lastName = prefs.getString("last_radio_name", "");
            }
            if (lastUrl != null && !lastUrl.isEmpty()) {
                playRadioStation(lastUrl, (lastName != null && !lastName.isEmpty()) ? lastName : "Broadcast Radio");
            } else {
                List<RadioEntry> st = loadSavedRadioStations();
                if (!st.isEmpty()) playRadioStation(st.get(0).url, st.get(0).name);
            }
        }

        @Override
        public void onPause() {
            if (playingArchiveMode && archivePlayer != null) {
                try {
                    if (archivePlayer.isPlaying()) archivePlayer.pause();
                    MainActivity.PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
                    updateSessionDisplay(lastTitle, "Paused • Recording", false);
                    return;
                } catch (Exception ignored) {}
            }
            if (MainActivity.PriorityRadioEngine.isRadioPlaying()) {
                MainActivity.PriorityRadioEngine.togglePause(prefs);
                MainActivity.PriorityRadioEngine.notifyStationChanged(
                        MainActivity.PriorityRadioEngine.getActiveStationUrl(),
                        MainActivity.PriorityRadioEngine.getActiveStationName(),
                        false,
                        "android_auto_pause"
                );
                updateSessionDisplay("Radio Paused", MainActivity.PriorityRadioEngine.getActiveStationName(), false);
            } else {
                toggleScannerAudioSmart();
            }
        }

        @Override
        public void onStop() {
            stopArchivePlayback(false);
            stopHeadlessScannerAudio(false);
            MainActivity.PriorityRadioEngine.stopStation();
            updateSessionDisplay("ProScan Stopped", "Tap any station, control, or recording", false);
            notifyChildrenChanged(TAB_SCANNER);
            notifyChildrenChanged(TAB_RADIO);
        }

        @Override
        public void onSkipToNext() {
            if (playingArchiveMode) {
                synchronized (cachedRecordings) {
                    if (!cachedRecordings.isEmpty()) {
                        int nxt = (activeArchiveIdx + 1) % cachedRecordings.size();
                        playArchiveEntryAt(nxt);
                        return;
                    }
                }
            }
            cycleRadioStation(1);
        }

        @Override
        public void onSkipToPrevious() {
            if (playingArchiveMode) {
                synchronized (cachedRecordings) {
                    if (!cachedRecordings.isEmpty()) {
                        int prv = (activeArchiveIdx - 1 + cachedRecordings.size()) % cachedRecordings.size();
                        playArchiveEntryAt(prv);
                        return;
                    }
                }
            }
            cycleRadioStation(-1);
        }

        @Override
        public void onPlayFromMediaId(String mediaId, Bundle extras) {
            if (mediaId == null) return;

            if (mediaId.startsWith("radio_idx:")) {
                try {
                    int idx = Integer.parseInt(mediaId.substring("radio_idx:".length()));
                    List<RadioEntry> st = loadSavedRadioStations();
                    if (idx >= 0 && idx < st.size()) {
                        playRadioStation(st.get(idx).url, st.get(idx).name);
                        notifyChildrenChanged(TAB_RADIO);
                    }
                } catch (Exception ignored) {}
                return;
            }

            if ("radio_action:ts_r5".equals(mediaId)) {
                toggleTalksportAnd5LiveFallback();
                notifyChildrenChanged(TAB_RADIO);
                return;
            }

            if ("radio_action:stop".equals(mediaId)) {
                stopArchivePlayback(false);
                MainActivity.PriorityRadioEngine.stopStation();
                updateSessionDisplay("Broadcast Radio Stopped",
                        isEffectiveScannerSoundOn() ? "Scanner Audio Active" : "Idle",
                        isEffectiveScannerSoundOn());
                notifyChildrenChanged(TAB_RADIO);
                return;
            }

            if (mediaId.startsWith("archive_idx:")) {
                try {
                    int idx = Integer.parseInt(mediaId.substring("archive_idx:".length()));
                    playArchiveEntryAt(idx);
                } catch (Exception ignored) {}
                return;
            }

            if (mediaId.startsWith("profile:")) {
                String payload = mediaId.substring("profile:".length());
                int bar = payload.indexOf('|');
                String csv = bar > 0 ? payload.substring(0, bar) : payload;
                String name = (bar > 0 && bar + 1 < payload.length()) ? payload.substring(bar + 1) : "Profile";
                if (MainActivity.applyBankProfileFromAuto(csv, name)) {
                    updateSessionDisplay("Profile: " + name,
                            "Switching to Banks " + csv.replace(",", " "), lastPlaying);
                } else {
                    applyBankProfileDirectAsync(csv, name);
                }
                return;
            }

            if (mediaId.startsWith("scan:")) {
                String act = mediaId.substring("scan:".length());
                if ("toggle_duck".equals(act)) {
                    boolean next = MainActivity.PriorityRadioEngine.toggleAutoDuck(prefs);
                    MainActivity.executeAutoScannerAction(ProScanAutoMediaService.this, "sync_duck_ui");
                    updateSessionDisplay("Auto-Duck: " + (next ? "ON" : "OFF"), lastSubtitle, lastPlaying);
                    notifyChildrenChanged(TAB_SCANNER);
                    return;
                }
                if ("toggle_scanner_audio".equals(act)) {
                    toggleScannerAudioSmart();
                    return;
                }
                if ("reconnect_audio".equals(act)) {
                    if (MainActivity.executeAutoScannerAction(ProScanAutoMediaService.this, act)) {
                        updateSessionDisplay("Reconnecting Scanner...", "ProScan App", true);
                    } else {
                        startHeadlessScannerAudio(true);
                    }
                    return;
                }
                if ("scanner_hold".equals(act)) {
                    if (MainActivity.executeAutoScannerAction(ProScanAutoMediaService.this, act)) {
                        updateSessionDisplay("Scanner: HOLD / RESUME", lastSubtitle, lastPlaying);
                    } else {
                        executeDirectButtonAsync("ScannerButton19", "HOLD / RESUME");
                    }
                    return;
                }
                if ("scanner_scan".equals(act)) {
                    if (MainActivity.executeAutoScannerAction(ProScanAutoMediaService.this, act)) {
                        updateSessionDisplay("Scanner: SCAN", lastSubtitle, lastPlaying);
                    } else {
                        executeDirectButtonAsync("ScannerButton18", "SCAN");
                    }
                    return;
                }
                if ("scanner_lo".equals(act)) {
                    if (MainActivity.executeAutoScannerAction(ProScanAutoMediaService.this, act)) {
                        updateSessionDisplay("Scanner: LOCK OUT (L/O)", lastSubtitle, lastPlaying);
                    } else {
                        executeDirectButtonAsync("ScannerButton5", "LOCK OUT (L/O)");
                    }
                    return;
                }
                if ("cycle_dsp".equals(act)) {
                    if (!MainActivity.executeAutoScannerAction(ProScanAutoMediaService.this, act)) {
                        cycleDspPreferenceHeadless();
                    } else {
                        mainHandler.postDelayed(() -> notifyChildrenChanged(TAB_SCANNER), 350L);
                    }
                    return;
                }
                if ("toggle_dsp_all_off".equals(act)) {
                    if (!MainActivity.executeAutoScannerAction(ProScanAutoMediaService.this, act)) {
                        toggleDspAllOffHeadless();
                    } else {
                        mainHandler.postDelayed(() -> notifyChildrenChanged(TAB_SCANNER), 350L);
                    }
                }
            }
        }

        @Override
        public void onCustomAction(String action, Bundle extras) {
            if (CUSTOM_HOLD.equals(action)) {
                if (MainActivity.executeAutoScannerAction(ProScanAutoMediaService.this, "scanner_hold")) {
                    updateSessionDisplay("Scanner: HOLD / RESUME", lastSubtitle, lastPlaying);
                } else {
                    executeDirectButtonAsync("ScannerButton19", "HOLD / RESUME");
                }
            } else if (CUSTOM_SCANNER_AUDIO.equals(action)) {
                toggleScannerAudioSmart();
            } else if (CUSTOM_TS_R5.equals(action)) {
                toggleTalksportAnd5LiveFallback();
                notifyChildrenChanged(TAB_RADIO);
            } else if (CUSTOM_CYCLE_DSP.equals(action)) {
                if (!MainActivity.executeAutoScannerAction(ProScanAutoMediaService.this, "cycle_dsp")) {
                    cycleDspPreferenceHeadless();
                } else {
                    mainHandler.postDelayed(() -> notifyChildrenChanged(TAB_SCANNER), 350L);
                }
            }
        }
    }
}
