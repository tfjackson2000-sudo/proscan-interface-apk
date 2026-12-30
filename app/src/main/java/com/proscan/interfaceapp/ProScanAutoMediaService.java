package com.proscan.interfaceapp;

import android.content.SharedPreferences;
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

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native Android Auto MediaBrowserService (zero external dependencies).
 * Provides 3 car-friendly browsable tabs:
 *   1. Radio Stations (saved Broadcast Radio stations with Auto-Duck)
 *   2. Scanner & Profiles (Hold/Resume, Scan, L/O, Audio mute, DSP/NR, Bank Profiles)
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

    private static volatile ProScanAutoMediaService sInstance = null;

    private MediaSession session;
    private SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExec = Executors.newSingleThreadExecutor();

    private String lastTitle = "ProScan Interface";
    private String lastSubtitle = "UBCD260DN Scanner & Priority Radio";
    private boolean lastPlaying = false;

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
            inst.updateSessionDisplay(title, subtitle, playing);
        });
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
        } else if (MainActivity.isScannerSoundOn()) {
            updateSessionDisplay("UBCD260DN Live Scanner", "Scanner Audio Active", true);
        } else {
            updateSessionDisplay("ProScan Interface", "Pick a Radio Station, Scanner Control, or Recording", false);
        }
    }

    @Override
    public void onDestroy() {
        sInstance = null;
        stopArchivePlayback(false);
        try {
            if (session != null) {
                session.setActive(false);
                session.release();
                session = null;
            }
        } catch (Exception ignored) {}
        try { bgExec.shutdownNow(); } catch (Exception ignored) {}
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
            tabs.add(makeBrowsable(TAB_SCANNER, "Scanner", "Live Controls & Bank Profiles", R.drawable.ic_auto_scanner));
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
            boolean connected = MainActivity.isScannerConnectedStatic();
            boolean sndOn = MainActivity.isScannerSoundOn();
            boolean duckOn = MainActivity.PriorityRadioEngine.isAutoDuckEnabled(prefs);
            int dspMode = prefs.getInt("scanner_dsp_mode", prefs.getBoolean("scanner_dsp_on", true) ? 1 : 0);
            int eqPct = prefs.getInt("dsp_eq_pct", 75);
            int nrPct = prefs.getInt("nr_strength_pct", 55);
            String dspSummary = describeDspMode(dspMode, eqPct, nrPct);

            items.add(makePlayable("scan:toggle_scanner_audio",
                    "Scanner Audio: " + (sndOn ? "ON" : "OFF"),
                    connected ? "Tap to toggle live scanner audio" : "Open ProScan on phone to connect live audio",
                    R.drawable.ic_auto_scanner));
            items.add(makePlayable("scan:scanner_hold",
                    "Hold / Resume Channel",
                    "Locks onto or releases current frequency",
                    R.drawable.ic_auto_scanner));
            items.add(makePlayable("scan:scanner_scan",
                    "Resume Scan",
                    "Send SCAN command to UBCD260DN",
                    R.drawable.ic_auto_scanner));
            items.add(makePlayable("scan:scanner_lo",
                    "Lock Out Channel (L/O)",
                    "Temporarily lock out noisy frequency",
                    R.drawable.ic_auto_scanner));
            items.add(makePlayable("scan:cycle_dsp",
                    "DSP / NR: " + dspSummary,
                    "Tap to cycle OFF / EQ / NR / EQ+NR",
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
                    "Restart live scanner stream if silent",
                    R.drawable.ic_auto_scanner));

            // Add saved Bank Profiles directly underneath
            try {
                String rawBp = prefs.getString("bank_profiles_json", "");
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
                                items.add(makePlayable(
                                        "profile:" + csv.toString() + "|" + pName,
                                        "Bank Profile: " + pName,
                                        "Banks " + csv.toString().replace(",", " "),
                                        R.drawable.ic_auto_scanner
                                ));
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}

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

    private String resolveTranscriberBaseUrl() {
        String[] candidates = new String[]{
                MainActivity.getActiveServerUrlStatic(prefs),
                prefs.getString("local_url", ""),
                prefs.getString("tailscale_url", "")
        };
        for (String cand : candidates) {
            if (cand == null || cand.trim().isEmpty()) continue;
            try {
                URL u = new URL(cand.trim());
                String host = u.getHost();
                if (host == null || host.isEmpty()) continue;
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
                updateSessionDisplay(lastTitle, lastSubtitle, MainActivity.isScannerSoundOn());
            }
        }
    }

    private void playRadioStation(final String url, final String name) {
        stopArchivePlayback(false);
        MainActivity.PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
        MainActivity.PriorityRadioEngine.startStation(
                getApplicationContext(),
                prefs,
                url,
                name,
                () -> mainHandler.post(() -> {
                    updateSessionDisplay("Radio: " + name, "Auto-Duck Active • ProScan", true);
                    AudioKeepAliveService.updateNotificationState(
                            getApplicationContext(),
                            "Radio: " + name,
                            "Auto-Duck Active • Android Auto",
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
                    MainActivity.isScannerSoundOn() ? "Mute Scanner" : "Unmute Scanner",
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
                        "Auto-Duck Active • ProScan", true);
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
                MainActivity.executeAutoScannerAction(ProScanAutoMediaService.this, "toggle_scanner_audio");
                updateSessionDisplay(lastTitle, MainActivity.isScannerSoundOn() ? "Scanner Audio ON" : "Scanner Audio OFF",
                        MainActivity.isScannerSoundOn());
            }
        }

        @Override
        public void onStop() {
            stopArchivePlayback(false);
            MainActivity.PriorityRadioEngine.stopStation();
            updateSessionDisplay("ProScan Stopped", "Tap any station, control, or recording", false);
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
                        MainActivity.isScannerSoundOn() ? "Scanner Audio Active" : "Idle",
                        MainActivity.isScannerSoundOn());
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
                boolean ok = MainActivity.applyBankProfileFromAuto(csv, name);
                updateSessionDisplay(
                        ok ? ("Profile: " + name) : "Scanner Not Open on Phone",
                        ok ? ("Switching to Banks " + csv.replace(",", " ")) : "Open ProScan on phone to switch banks",
                        lastPlaying
                );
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
                boolean ok = MainActivity.executeAutoScannerAction(ProScanAutoMediaService.this, act);
                if (!ok) {
                    updateSessionDisplay("Open ProScan on Phone", "Live scanner control requires app connected", lastPlaying);
                } else {
                    String nice = act.replace("_", " ").toUpperCase(Locale.ROOT);
                    updateSessionDisplay("Scanner: " + nice, lastSubtitle, lastPlaying);
                }
                mainHandler.postDelayed(() -> notifyChildrenChanged(TAB_SCANNER), 400L);
            }
        }

        @Override
        public void onCustomAction(String action, Bundle extras) {
            if (CUSTOM_HOLD.equals(action)) {
                boolean ok = MainActivity.executeAutoScannerAction(ProScanAutoMediaService.this, "scanner_hold");
                if (!ok) updateSessionDisplay("Open ProScan on Phone", "Scanner not connected", lastPlaying);
            } else if (CUSTOM_SCANNER_AUDIO.equals(action)) {
                MainActivity.executeAutoScannerAction(ProScanAutoMediaService.this, "toggle_scanner_audio");
                mainHandler.postDelayed(() -> {
                    updateSessionDisplay(lastTitle, MainActivity.isScannerSoundOn() ? "Scanner Audio ON" : "Scanner Audio OFF", lastPlaying);
                    notifyChildrenChanged(TAB_SCANNER);
                }, 250L);
            } else if (CUSTOM_TS_R5.equals(action)) {
                toggleTalksportAnd5LiveFallback();
                notifyChildrenChanged(TAB_RADIO);
            } else if (CUSTOM_CYCLE_DSP.equals(action)) {
                MainActivity.executeAutoScannerAction(ProScanAutoMediaService.this, "cycle_dsp");
                mainHandler.postDelayed(() -> notifyChildrenChanged(TAB_SCANNER), 350L);
            }
        }
    }
}
