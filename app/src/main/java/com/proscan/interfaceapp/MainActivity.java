package com.proscan.interfaceapp;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.UiModeManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.graphics.drawable.RippleDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.ToneGenerator;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

public class MainActivity extends Activity implements SensorEventListener {

    private static final int REQ_LOAD_JSON = 901;
    private volatile boolean pendingApkInstallAfterPerm = false;
    private static WebView sMainWebViewRef = null;
    private static volatile MainActivity sActiveMainInstance = null;
    private static volatile boolean sScannerPowerOn = false;
    private static volatile boolean sScannerSoundOn = false;
    private static final java.util.Set<String> sDeletedNotifStartKeys =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    public static void markRecordingDeletedFromNotif(String startKey) {
        if (startKey == null || startKey.trim().isEmpty()) return;
        synchronized (sDeletedNotifStartKeys) {
            if (sDeletedNotifStartKeys.size() > 200) sDeletedNotifStartKeys.clear();
            sDeletedNotifStartKeys.add(startKey.trim());
        }
    }

    public static boolean isScannerPowerOn() { return sScannerPowerOn; }
    public static boolean isScannerSoundOn() { return sScannerSoundOn; }
    public static boolean isScannerConnectedStatic() {
        return sActiveMainInstance != null && sMainWebViewRef != null;
    }

    public static String getActiveServerUrlStatic(SharedPreferences sp) {
        MainActivity inst = sActiveMainInstance;
        if (inst != null && inst.activeServerUrl != null && !inst.activeServerUrl.trim().isEmpty()) {
            return inst.activeServerUrl.trim();
        }
        if (sp != null) {
            String loc = sp.getString("local_url", "");
            if (loc != null && !loc.trim().isEmpty()) return loc.trim();
            String ts = sp.getString("tailscale_url", "");
            if (ts != null && !ts.trim().isEmpty()) return ts.trim();
        }
        return "";
    }

    public static boolean applyBankProfileFromAuto(final String banksCsv, final String profileName) {
        final MainActivity inst = sActiveMainInstance;
        if (inst == null || sMainWebViewRef == null || banksCsv == null || banksCsv.trim().isEmpty()) {
            return false;
        }
        inst.mainHandler.post(() -> inst.applyBankProfileInWebView(inst, banksCsv, profileName));
        return true;
    }

    public static boolean executeAutoScannerAction(final Context ctx, final String actionId) {
        final MainActivity inst = sActiveMainInstance;
        if (inst == null || actionId == null) return false;
        inst.mainHandler.post(() -> {
            try {
                if ("toggle_scanner_audio".equals(actionId)) {
                    inst.toggleScannerAudioFromBt();
                } else if ("toggle_ts_r5".equals(actionId)) {
                    inst.toggleTalksportAndRadio5();
                } else if ("sync_duck_ui".equals(actionId)) {
                    boolean next = PriorityRadioEngine.isAutoDuckEnabled(inst.prefs);
                    if (inst.webView != null) {
                        inst.webView.evaluateJavascript(
                                "try{window.__simpleAutoDuckOn=" + next + ";if(window.__syncPowerAndMuteUi)window.__syncPowerAndMuteUi();}catch(e){}",
                                null
                        );
                    }
                    inst.syncMediaNotificationNow();
                } else if ("cycle_dsp".equals(actionId)) {
                    if (inst.webView != null) {
                        inst.webView.evaluateJavascript(
                                "try{var cur=window.__scannerDspMode||0;var curEq=(cur&1)===1,curNr=(cur>>1)>0;" +
                                "var nrOnLvl=((parseInt(window.__nrStrengthPct,10)||55)>=75)?2:1;" +
                                "var nxt=(!curEq&&!curNr)?1:((curEq&&!curNr)?(nrOnLvl<<1):((!curEq&&curNr)?((nrOnLvl<<1)|1):0));" +
                                "if(window.__applyScannerDspState)window.__applyScannerDspState(nxt,true);}catch(e){}",
                                null
                        );
                    }
                } else if ("toggle_dsp_all_off".equals(actionId)) {
                    if (inst.webView != null) {
                        inst.webView.evaluateJavascript(
                                "try{var curM=window.__scannerDspMode||0;if(curM>0){window.__lastActiveDspMode=curM;" +
                                "localStorage.setItem('proscan_last_active_dsp_mode_v1',String(curM));" +
                                "if(window.__applyScannerDspState)window.__applyScannerDspState(0,false);" +
                                "if(typeof showDisplayHud==='function')showDisplayHud('DSP & NR: ALL OFF',1400);}else{" +
                                "var eqP=parseInt(window.__dspEqPct,10)||0,nrP=parseInt(window.__nrStrengthPct,10)||0;" +
                                "var fb=((nrP>0?((nrP>=75?2:1)<<1):0)|(eqP>0?1:0))||1;" +
                                "var rm=(window.__lastActiveDspMode>0)?window.__lastActiveDspMode:fb;" +
                                "if(window.__applyScannerDspState)window.__applyScannerDspState(rm,true);}}catch(e){}",
                                null
                        );
                    }
                } else {
                    inst.executeMappedMediaAction(actionId);
                }
            } catch (Exception ignored) {}
        });
        return true;
    }

    public static boolean toggleScannerPowerFromExternal() {
        final boolean next = !(sScannerPowerOn || sScannerSoundOn);
        sScannerPowerOn = next;
        sScannerSoundOn = next;
        final WebView wv = sMainWebViewRef;
        if (wv != null) {
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    wv.evaluateJavascript("try{if(window.__setScannerPowerState)window.__setScannerPowerState(" + next + ");}catch(e){}", null);
                } catch (Exception ignored) {}
            });
        }
        return next;
    }

    public static boolean toggleScannerSoundFromExternal() {
        final boolean next = !sScannerSoundOn;
        sScannerSoundOn = next;
        if (next) sScannerPowerOn = true;
        final WebView wv = sMainWebViewRef;
        if (wv != null) {
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    wv.evaluateJavascript("try{if(window.__setScannerAudioState)window.__setScannerAudioState(" + next + ");if(window.__syncPowerAndMuteUi)window.__syncPowerAndMuteUi();}catch(e){}", null);
                } catch (Exception ignored) {}
            });
        }
        return next;
    }

    public static void announceRadioStationIfVoiceOn(final String stationName) {
        final MainActivity inst = sActiveMainInstance;
        if (inst == null || stationName == null || stationName.trim().isEmpty()) return;
        if (inst.prefs == null || !inst.prefs.getBoolean("voice_readout_on", false)) return;
        final String clean = stationName.trim();
        inst.mainHandler.post(() -> inst.speakPriorityAnnouncement(clean));
    }

    private void speakPriorityAnnouncement(final String cleanText) {
        if (cleanText == null || cleanText.isEmpty()) return;
        PriorityRadioEngine.onTtsSpeechStateChanged(prefs, true);
        if (ttsInitFailed) {
            speakViaServerTtsFallback(cleanText, true);
            return;
        }
        if (tts == null || !ttsReady) {
            initTTS();
            mainHandler.postDelayed(() -> speakPriorityDirect(cleanText), 900L);
            return;
        }
        speakPriorityDirect(cleanText);
    }

    private void speakPriorityDirect(final String cleanText) {
        final String uttId = "proscan_radio_tts_" + System.currentTimeMillis();
        activeTtsUtteranceId = uttId;
        activeTtsFallbackText = cleanText;
        activeTtsFallbackToggle = true;
        int result = TextToSpeech.ERROR;
        try {
            if (tts != null && ttsReady) {
                if (Build.VERSION.SDK_INT >= 21) {
                    Bundle params = new Bundle();
                    params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, getSavedTtsVolume(prefs));
                    params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC);
                    result = tts.speak(cleanText, TextToSpeech.QUEUE_FLUSH, params, uttId);
                } else {
                    result = tts.speak(cleanText, TextToSpeech.QUEUE_FLUSH, null);
                }
            }
        } catch (Exception e) {
            result = TextToSpeech.ERROR;
        }
        if (result != TextToSpeech.SUCCESS) {
            speakViaServerTtsFallback(cleanText, true);
        } else {
            mainHandler.postDelayed(() -> {
                if (uttId.equals(activeTtsUtteranceId) && (tts == null || !tts.isSpeaking())) {
                    PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
                }
            }, 4200L);
        }
    }

    public static void markArchiveSeenNowStatic(SharedPreferences sp) {
        /* Badge now reflects total remaining Archive recordings until deleted — refresh immediately */
        MainActivity inst = sActiveMainInstance;
        if (inst != null) {
            inst.checkConnectionHealthAsync(true);
        }
    }

    public static void openToolsMenuFromExternal(final Activity host) {
        final MainActivity inst = sActiveMainInstance;
        if (inst != null && host != null) {
            host.runOnUiThread(() -> inst.showPresetsBackupMenuOn(host));
        }
    }

    public static void openAudioSlidersFromExternal(final Activity host) {
        final MainActivity inst = sActiveMainInstance;
        if (inst != null && host != null) {
            host.runOnUiThread(() -> inst.showTtsVoicePickerDialogOn(host));
        }
    }

    public static boolean disconnectTailscaleIfUsedStatic() {
        MainActivity inst = sActiveMainInstance;
        if (inst != null) {
            try {
                boolean shouldDisconnect = (inst.usedTailscaleThisSession || "TAILSCALE".equals(inst.getConnectionModeLabel())) && inst.isVpnActive();
                if (shouldDisconnect) {
                    inst.sendTailscaleDisconnectBroadcast();
                    return true;
                }
            } catch (Exception ignored) {}
        }
        return false;
    }

    public static final class PriorityRadioEngine {
        public interface StationChangeListener {
            void onStationChanged(String url, String name, boolean playing, String reason);
        }

        private static volatile StationChangeListener stationChangeListener = null;
        private static final Map<String, String> lastFiredRoutineKeys = new HashMap<>();
        private static volatile long lastRoutineCheckMs = 0L;

        public static void setStationChangeListener(StationChangeListener listener) {
            stationChangeListener = listener;
        }

        public static void clearRoutineFireHistory() {
            synchronized (PriorityRadioEngine.class) {
                lastFiredRoutineKeys.clear();
                lastRoutineCheckMs = 0L;
            }
        }

        public static void notifyStationChanged(final String url, final String name, final boolean playing, final String reason) {
            final StationChangeListener l = stationChangeListener;
            if (l != null) {
                handler.post(() -> {
                    try { l.onStationChanged(url != null ? url : "", name != null ? name : "", playing, reason != null ? reason : ""); } catch (Exception ignored) {}
                });
            }
        }

        private static boolean stationMatchesCondition(String activeUrl, String activeName, String condUrl, String condName) {
            String cu = condUrl != null ? condUrl.trim() : "";
            String cn = condName != null ? condName.trim() : "";
            if (cu.isEmpty() && cn.isEmpty()) return true;
            String au = activeUrl != null ? activeUrl.trim() : "";
            String an = activeName != null ? activeName.trim() : "";
            if (!cu.isEmpty() && au.equalsIgnoreCase(cu)) return true;
            if (!cn.isEmpty() && an.equalsIgnoreCase(cn)) return true;
            if (!cn.isEmpty() && !an.isEmpty() && an.toLowerCase(Locale.ROOT).contains(cn.toLowerCase(Locale.ROOT))) return true;
            return false;
        }

        private static void checkRadioRoutinesLocked(long nowMs) {
            if (nowMs - lastRoutineCheckMs < 5000L) return;
            lastRoutineCheckMs = nowMs;
            if (cachedPrefs == null || !userRequestedPlay || activeStationUrl == null || activeStationUrl.isEmpty()) return;
            String raw = cachedPrefs.getString("radio_routines_json", "");
            if (raw == null || raw.trim().length() < 3) return;
            try {
                JSONArray arr = new JSONArray(raw);
                if (arr.length() == 0) return;
                Calendar cal = Calendar.getInstance();
                int dow = cal.get(Calendar.DAY_OF_WEEK);
                int hour = cal.get(Calendar.HOUR_OF_DAY);
                int minute = cal.get(Calendar.MINUTE);
                String fireKey = cal.get(Calendar.YEAR) + "-" + cal.get(Calendar.DAY_OF_YEAR) + "-" + hour + "-" + minute;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject r = arr.optJSONObject(i);
                    if (r == null || !r.optBoolean("enabled", true)) continue;
                    if (r.optInt("hour", -1) != hour || r.optInt("minute", -1) != minute) continue;
                    JSONArray days = r.optJSONArray("days");
                    boolean dayMatch = false;
                    if (days != null) {
                        for (int d = 0; d < days.length(); d++) {
                            if (days.optInt(d, -1) == dow) {
                                dayMatch = true;
                                break;
                            }
                        }
                    }
                    if (!dayMatch) continue;
                    String condUrl = r.optString("ifStationUrl", "");
                    String condName = r.optString("ifStationName", "");
                    if (!stationMatchesCondition(activeStationUrl, activeStationName, condUrl, condName)) continue;
                    String rid = r.optString("id", "idx_" + i);
                    if (fireKey.equals(lastFiredRoutineKeys.get(rid))) continue;
                    lastFiredRoutineKeys.put(rid, fireKey);
                    final String action = r.optString("action", "switch");
                    final String toUrl = r.optString("toStationUrl", "").trim();
                    final String toName = r.optString("toStationName", "RADIO").trim();
                    if ("stop".equalsIgnoreCase(action)) {
                        handler.post(() -> {
                            stopStation();
                            notifyStationChanged("", "", false, "routine_stop");
                            if (cachedAppContext != null) {
                                Toast.makeText(cachedAppContext, "Radio Routine: Stopped radio", Toast.LENGTH_SHORT).show();
                            }
                        });
                    } else if (!toUrl.isEmpty() && !toUrl.equalsIgnoreCase(activeStationUrl)) {
                        handler.post(() -> {
                            if (cachedAppContext != null) {
                                startStation(cachedAppContext, cachedPrefs, toUrl, toName, () -> notifyStationChanged(toUrl, toName, true, "routine_switch"), null);
                                notifyStationChanged(toUrl, toName, true, "routine_switch");
                                Toast.makeText(cachedAppContext, "Radio Routine: Switched to " + toName, Toast.LENGTH_SHORT).show();
                            }
                        });
                    }
                    break;
                }
            } catch (Exception ignored) {}
        }

        private static MediaPlayer radioPlayer = null;
        private static Context cachedAppContext = null;
        private static volatile boolean isWebFallbackPlaying = false;
        private static volatile boolean userRequestedPlay = false;
        private static volatile long lastReconnectAttemptMs = 0L;
        private static String activeStationUrl = "";
        private static String activeStationName = "";
        private static int activeSessionId = 0;
        private static volatile boolean isPlaying = false;
        private static volatile boolean isScannerRxActive = false;
        private static volatile boolean isTtsSpeaking = false;
        private static volatile boolean isWaitingForPendingTts = false;
        private static volatile boolean isExternalFocusDucked = false;
        private static volatile boolean isExternalFocusPaused = false;
        private static volatile boolean sessionTtsAllowed = false;
        private static volatile boolean lastVoiceReadoutEnabled = false;
        private static volatile long lastRxHeartbeatMs = 0L;
        private static volatile long lastTtsStartMs = 0L;
        private static volatile boolean restoreScheduled = false;
        private static final Handler handler = new Handler(Looper.getMainLooper());
        private static final ExecutorService radioExecutor = Executors.newSingleThreadExecutor();

        private static final Runnable restoreVolumeRunnable = new Runnable() {
            @Override
            public void run() {
                synchronized (PriorityRadioEngine.class) {
                    restoreScheduled = false;
                    if (!isPlaying) return;
                    if (isScannerRxActive || isTtsSpeaking || isWaitingForPendingTts) return;
                    applyCurrentVolumeLocked(cachedPrefs);
                }
            }
        };

        private static final Runnable clearPendingTtsWaitRunnable = new Runnable() {
            @Override
            public void run() {
                synchronized (PriorityRadioEngine.class) {
                    isWaitingForPendingTts = false;
                    sessionTtsAllowed = false;
                    if (!isScannerRxActive && !isTtsSpeaking) {
                        scheduleRestoreLocked(120L);
                    }
                }
            }
        };

        private static final Runnable duckWatchdogRunnable = new Runnable() {
            @Override
            public void run() {
                synchronized (PriorityRadioEngine.class) {
                    if (userRequestedPlay && !activeStationUrl.isEmpty()) {
                        long now = System.currentTimeMillis();
                        if (isScannerRxActive && (now - lastRxHeartbeatMs > 1800L)) {
                            onScannerRxStateChanged(cachedPrefs, false, lastVoiceReadoutEnabled, 1000);
                        }
                        if (isTtsSpeaking && (now - lastTtsStartMs > 8000L)) {
                            isTtsSpeaking = false;
                            sessionTtsAllowed = false;
                            if (!isScannerRxActive && !isWaitingForPendingTts && !restoreScheduled) {
                                scheduleRestoreLocked(250L);
                            }
                        }
                        if (isPlaying && !isScannerRxActive && !isTtsSpeaking && !isWaitingForPendingTts && !restoreScheduled) {
                            applyCurrentVolumeLocked(cachedPrefs);
                        }
                        checkRadioRoutinesLocked(now);
                        if (isPlaying && !isWebFallbackPlaying && radioPlayer != null) {
                            boolean mpPlaying = false;
                            try { mpPlaying = radioPlayer.isPlaying(); } catch (Exception ignored) {}
                            if (!mpPlaying && (now - lastReconnectAttemptMs > 10000L) && cachedAppContext != null) {
                                lastReconnectAttemptMs = now;
                                final String retryUrl = activeStationUrl;
                                final String retryName = activeStationName;
                                handler.postDelayed(() -> {
                                    if (userRequestedPlay && !retryUrl.isEmpty()) {
                                        startStation(cachedAppContext, cachedPrefs, retryUrl, retryName, null, null);
                                    }
                                }, 1500);
                            }
                        } else if (!isPlaying && (now - lastReconnectAttemptMs > 12000L) && cachedAppContext != null) {
                            lastReconnectAttemptMs = now;
                            final String retryUrl = activeStationUrl;
                            final String retryName = activeStationName;
                            handler.postDelayed(() -> {
                                if (userRequestedPlay && !isPlaying && !retryUrl.isEmpty()) {
                                    startStation(cachedAppContext, cachedPrefs, retryUrl, retryName, null, null);
                                }
                            }, 1500);
                        } else if (isPlaying && isWebFallbackPlaying && sMainWebViewRef != null && (now - lastReconnectAttemptMs > 10000L)) {
                            lastReconnectAttemptMs = now;
                            sMainWebViewRef.evaluateJavascript(
                                    "try{var r=window.__mainBgRadio;if(r){var ct=r.currentTime,nowM=Date.now();if(typeof ct==='number'&&!isNaN(ct)&&ct!==window.__mainBgRadioLastCt&&!r.paused){window.__mainBgRadioLastCt=ct;window.__mainBgRadioLastAdvMs=nowM;}var stalled=(r.paused||r.ended||r.readyState<2||(nowM-(window.__mainBgRadioLastAdvMs||nowM)>12000));if(stalled&&window.__mainBgRadioBaseUrl){window.__mainBgRadioLastAdvMs=nowM;var bu=window.__mainBgRadioBaseUrl;var sep=bu.indexOf('?')===-1?'?':'&';r.pause();r.src=bu+sep+'_t='+nowM;r.load();r.play().catch(function(){});}}}catch(e){}",
                                    null
                            );
                        }
                        handler.postDelayed(this, 500);
                    }
                }
            }
        };

        private static SharedPreferences cachedPrefs = null;

        private static void requestRadioAudioFocus(Context ctx) {
            isExternalFocusDucked = false;
            isExternalFocusPaused = false;
            MainActivity.requestSharedAppAudioFocus(ctx != null ? ctx : cachedAppContext);
        }

        private static void abandonRadioAudioFocus() {
            MainActivity.abandonSharedAppAudioFocusIfIdle();
        }

        public static boolean isScannerCurrentlyReceiving() {
            if (isScannerRxActive && (System.currentTimeMillis() - lastRxHeartbeatMs > 1800L)) {
                onScannerRxStateChanged(cachedPrefs, false, lastVoiceReadoutEnabled, 1000);
            }
            return isScannerRxActive;
        }

        public static boolean canSpeakForActiveSession() {
            synchronized (PriorityRadioEngine.class) {
                return sessionTtsAllowed && !isScannerRxActive;
            }
        }

        public static boolean isRadioPlayingWithAutoDuck(SharedPreferences prefs) {
            return isRadioPlaying() && isAutoDuckEnabled(prefs);
        }

        public static boolean isAutoDuckEnabled(SharedPreferences prefs) {
            return true;
        }

        public static boolean toggleAutoDuck(SharedPreferences prefs) {
            if (prefs != null) cachedPrefs = prefs;
            boolean next = !isAutoDuckEnabled(cachedPrefs);
            if (cachedPrefs != null) {
                cachedPrefs.edit().putBoolean("simple_auto_duck_on", next).apply();
            }
            synchronized (PriorityRadioEngine.class) {
                handler.removeCallbacks(restoreVolumeRunnable);
                restoreScheduled = false;
                applyCurrentVolumeLocked(cachedPrefs);
            }
            return next;
        }

        public static int getRadioVolumePct(SharedPreferences prefs) {
            if (prefs != null) cachedPrefs = prefs;
            return cachedPrefs != null ? cachedPrefs.getInt("radio_independent_vol_pct", 50) : 50;
        }

        public static void setRadioVolumePct(SharedPreferences prefs, int pct) {
            if (prefs != null) cachedPrefs = prefs;
            int clamped = Math.max(0, Math.min(100, pct));
            if (cachedPrefs != null) {
                cachedPrefs.edit().putInt("radio_independent_vol_pct", clamped).apply();
            }
            synchronized (PriorityRadioEngine.class) {
                applyCurrentVolumeLocked(cachedPrefs);
            }
        }

        public static float getUserRadioVolumeScalar(SharedPreferences prefs) {
            int pct = getRadioVolumePct(prefs);
            return Math.max(0f, Math.min(1f, pct / 100f));
        }

        private static synchronized void applyCurrentVolumeLocked(SharedPreferences prefs) {
            if (!isPlaying) return;
            boolean ducked = isAutoDuckEnabled(prefs) && (isScannerRxActive || isTtsSpeaking || isWaitingForPendingTts);
            final float target;
            if (isExternalFocusPaused || ducked) {
                target = 0.0f;
            } else if (isExternalFocusDucked) {
                target = getUserRadioVolumeScalar(prefs) * 0.15f;
            } else {
                target = getUserRadioVolumeScalar(prefs);
            }
            if (radioPlayer != null) {
                try { radioPlayer.setVolume(target, target); } catch (Exception ignored) {}
            }
            if (isWebFallbackPlaying && sMainWebViewRef != null) {
                handler.post(() -> {
                    try {
                        if (sMainWebViewRef != null) {
                            sMainWebViewRef.evaluateJavascript(
                                    "try{if(window.__mainBgRadio){window.__mainBgRadio.volume=" + target + ";window.__mainBgRadio.muted=" + (target <= 0.001f) + ";}}catch(e){}",
                                    null
                            );
                        }
                    } catch (Exception ignored) {}
                });
            }
        }

        private static synchronized void scheduleRestoreLocked(long delayMs) {
            handler.removeCallbacks(restoreVolumeRunnable);
            restoreScheduled = false;
            if (!isScannerRxActive && !isTtsSpeaking && !isWaitingForPendingTts) {
                restoreScheduled = true;
                handler.postDelayed(restoreVolumeRunnable, Math.max(0L, delayMs));
            }
        }

        public static void onScannerRxStateChanged(final SharedPreferences prefs, final boolean rxActive, final boolean voiceReadoutEnabled, final int rxDurationMs) {
            if (prefs != null) cachedPrefs = prefs;
            synchronized (PriorityRadioEngine.class) {
                lastVoiceReadoutEnabled = voiceReadoutEnabled;
                if (rxActive) {
                    lastRxHeartbeatMs = System.currentTimeMillis();
                    isScannerRxActive = true;
                    isWaitingForPendingTts = false;
                    isTtsSpeaking = false;
                    sessionTtsAllowed = voiceReadoutEnabled;
                    restoreScheduled = false;
                    handler.removeCallbacks(restoreVolumeRunnable);
                    handler.removeCallbacks(clearPendingTtsWaitRunnable);
                    applyCurrentVolumeLocked(cachedPrefs);
                } else {
                    if (isScannerRxActive) {
                        isScannerRxActive = false;
                        handler.removeCallbacks(restoreVolumeRunnable);
                        restoreScheduled = false;
                        if (voiceReadoutEnabled) {
                            isWaitingForPendingTts = true;
                            sessionTtsAllowed = true;
                            applyCurrentVolumeLocked(cachedPrefs);
                            handler.removeCallbacks(clearPendingTtsWaitRunnable);
                            long waitMs = (rxDurationMs > 0 && rxDurationMs < 500) ? 2400L : 6000L;
                            handler.postDelayed(clearPendingTtsWaitRunnable, waitMs);
                        } else {
                            isWaitingForPendingTts = false;
                            sessionTtsAllowed = false;
                            scheduleRestoreLocked(650L);
                        }
                    } else if (!isTtsSpeaking && !isWaitingForPendingTts && !restoreScheduled) {
                        scheduleRestoreLocked(450L);
                    }
                }
            }
        }

        public static void onScannerRxStateChanged(final SharedPreferences prefs, final boolean rxActive, final boolean voiceReadoutEnabled) {
            onScannerRxStateChanged(prefs, rxActive, voiceReadoutEnabled, 1500);
        }

        public static void cancelPendingTtsWait(final SharedPreferences prefs) {
            if (prefs != null) cachedPrefs = prefs;
            synchronized (PriorityRadioEngine.class) {
                handler.removeCallbacks(clearPendingTtsWaitRunnable);
                isWaitingForPendingTts = false;
                sessionTtsAllowed = false;
                if (!isScannerRxActive && !isTtsSpeaking) {
                    scheduleRestoreLocked(450L);
                }
            }
        }

        public static void notifyScannerRx(final SharedPreferences prefs, final boolean rxActive, final boolean voiceReadoutEnabled) {
            onScannerRxStateChanged(prefs, rxActive, voiceReadoutEnabled, 1500);
        }

        public static void notifyScannerRx(final SharedPreferences prefs, final boolean rxActive) {
            onScannerRxStateChanged(prefs, rxActive, false, 1500);
        }

        public static void onTtsSpeechStateChanged(final SharedPreferences prefs, final boolean speaking) {
            if (prefs != null) cachedPrefs = prefs;
            synchronized (PriorityRadioEngine.class) {
                handler.removeCallbacks(clearPendingTtsWaitRunnable);
                isWaitingForPendingTts = false;
                if (speaking) {
                    sessionTtsAllowed = false;
                    lastTtsStartMs = System.currentTimeMillis();
                    isTtsSpeaking = true;
                    restoreScheduled = false;
                    handler.removeCallbacks(restoreVolumeRunnable);
                    applyCurrentVolumeLocked(cachedPrefs);
                } else {
                    isTtsSpeaking = false;
                    if (!isScannerRxActive) {
                        scheduleRestoreLocked(450L);
                    }
                }
            }
        }

        public static void notifyTtsSpeaking(final SharedPreferences prefs, final boolean speaking) {
            onTtsSpeechStateChanged(prefs, speaking);
        }

        public static synchronized boolean isRadioPlaying() {
            try {
                if (isWebFallbackPlaying && isPlaying) return true;
                return isPlaying && radioPlayer != null && radioPlayer.isPlaying();
            } catch (Exception e) {
                return false;
            }
        }

        public static boolean isUserRequestedPlay() {
            return userRequestedPlay && activeStationUrl != null && !activeStationUrl.isEmpty();
        }

        public static void recoverAfterInterruption(final Context context, final SharedPreferences prefs) {
            if (context != null) cachedAppContext = context.getApplicationContext();
            if (prefs != null) cachedPrefs = prefs;
            synchronized (PriorityRadioEngine.class) {
                if (!userRequestedPlay || activeStationUrl == null || activeStationUrl.isEmpty()) return;
                if (isWebFallbackPlaying && sMainWebViewRef != null) {
                    applyCurrentVolumeLocked(cachedPrefs);
                    handler.post(() -> {
                        try {
                            if (sMainWebViewRef != null) {
                                sMainWebViewRef.evaluateJavascript(
                                        "try{var r=window.__mainBgRadio;if(r&&(r.paused||r.ended||r.readyState<2||(Date.now()-(window.__mainBgRadioLastAdvMs||Date.now())>10000))){var bu=window.__mainBgRadioBaseUrl||r.src||'';if(bu){var sep=bu.indexOf('?')===-1?'?':'&';r.pause();r.src=bu+sep+'_t='+Date.now();}r.load();r.play().catch(function(){});window.__mainBgRadioLastAdvMs=Date.now();}}catch(e){}",
                                        null
                                );
                            }
                        } catch (Exception ignored) {}
                    });
                    return;
                }
                boolean mpPlaying = false;
                try { mpPlaying = (radioPlayer != null && radioPlayer.isPlaying()); } catch (Exception ignored) {}
                if (mpPlaying) {
                    applyCurrentVolumeLocked(cachedPrefs);
                } else if (cachedAppContext != null) {
                    long now = System.currentTimeMillis();
                    if (now - lastReconnectAttemptMs > 4000L) {
                        lastReconnectAttemptMs = now;
                        final String retryUrl = activeStationUrl;
                        final String retryName = activeStationName;
                        handler.postDelayed(() -> {
                            if (userRequestedPlay && !retryUrl.isEmpty()) {
                                startStation(cachedAppContext, cachedPrefs, retryUrl, retryName, null, null);
                            }
                        }, 600);
                    }
                }
            }
        }

        public static synchronized String getActiveStationUrl() {
            return activeStationUrl != null ? activeStationUrl : "";
        }

        public static synchronized String getActiveStationName() {
            return activeStationName != null ? activeStationName : "";
        }

        public static synchronized int getAudioSessionId() {
            return activeSessionId;
        }

        private static boolean isHlsStreamUrl(String url) {
            if (url == null) return false;
            String low = url.toLowerCase(Locale.ROOT);
            return low.contains(".m3u8") || low.contains("/hls/") || low.contains(".isml/");
        }

        private static void scheduleNativeMediaRetry(final String retryUrl, final String retryName, final long delayMs) {
            synchronized (PriorityRadioEngine.class) {
                isPlaying = false;
                isWebFallbackPlaying = false;
                if (radioPlayer != null) {
                    try { radioPlayer.reset(); radioPlayer.release(); } catch (Exception ignored) {}
                    radioPlayer = null;
                }
                lastReconnectAttemptMs = System.currentTimeMillis();
                handler.removeCallbacks(duckWatchdogRunnable);
                if (userRequestedPlay && retryUrl != null && !retryUrl.isEmpty()) {
                    handler.postDelayed(duckWatchdogRunnable, 500);
                }
            }
            handler.postDelayed(() -> {
                if (userRequestedPlay && retryUrl != null && retryUrl.equals(activeStationUrl) && cachedAppContext != null) {
                    startStation(cachedAppContext, cachedPrefs, retryUrl, retryName, null, null);
                }
            }, delayMs);
        }

        private static void startPersistentMainWebFallback(final String streamUrl, final Runnable onStarted, final Runnable onError) {
            if (sMainWebViewRef == null) {
                if (onError != null) onError.run();
                return;
            }
            handler.post(() -> {
                synchronized (PriorityRadioEngine.class) {
                    stopStationInternalOnly();
                    isWebFallbackPlaying = true;
                    isPlaying = true;
                    userRequestedPlay = true;
                    lastReconnectAttemptMs = System.currentTimeMillis();
                    float initVol = (isAutoDuckEnabled(cachedPrefs) && (isScannerRxActive || isTtsSpeaking || isWaitingForPendingTts))
                            ? 0.0f : getUserRadioVolumeScalar(cachedPrefs);
                    String safeUrl = JSONObject.quote(streamUrl);
                    String js = "try{" +
                            "window.__mainBgRadioBaseUrl=" + safeUrl + ";" +
                            "window.__mainBgRadioLastCt=-1;" +
                            "window.__mainBgRadioLastAdvMs=Date.now();" +
                            "if(!window.__mainBgRadio){" +
                            "  window.__mainBgRadio=new Audio();" +
                            "  window.__mainBgRadio.addEventListener('error',function(){setTimeout(function(){var r=window.__mainBgRadio,bu=window.__mainBgRadioBaseUrl;if(r&&bu&&r.src){var sep=bu.indexOf('?')===-1?'?':'&';r.src=bu+sep+'_t='+Date.now();r.load();r.play().catch(function(){});}},3500);});" +
                            "  window.__mainBgRadio.addEventListener('ended',function(){setTimeout(function(){var r=window.__mainBgRadio,bu=window.__mainBgRadioBaseUrl;if(r&&bu&&r.src){var sep=bu.indexOf('?')===-1?'?':'&';r.src=bu+sep+'_t='+Date.now();r.load();r.play().catch(function(){});}},2500);});" +
                            "}" +
                            "window.__mainBgRadio.pause();" +
                            "var sep0=(" + safeUrl + ".indexOf('?')===-1?'?':'&');" +
                            "window.__mainBgRadio.src=" + safeUrl + "+sep0+'_t='+Date.now();" +
                            "window.__mainBgRadio.volume=" + initVol + ";" +
                            "window.__mainBgRadio.muted=" + (initVol <= 0.001f) + ";" +
                            "window.__mainBgRadio.play().catch(function(){});" +
                            "}catch(e){}";
                    sMainWebViewRef.evaluateJavascript(js, null);
                    handler.removeCallbacks(duckWatchdogRunnable);
                    handler.postDelayed(duckWatchdogRunnable, 500);
                    syncLockScreenMetadata(cachedAppContext, cachedPrefs, true, null);
                }
                if (onStarted != null) onStarted.run();
            });
        }

        public static void syncLockScreenMetadata(Context ctx, SharedPreferences prefs, boolean scannerOn, String netLabel) {
            if (ctx != null) cachedAppContext = ctx.getApplicationContext();
            if (prefs != null) cachedPrefs = prefs;
            Context c = cachedAppContext;
            if (c == null) return;
            boolean radioOn = isRadioPlaying() || userRequestedPlay;
            boolean duckOn = isAutoDuckEnabled(cachedPrefs);
            if (!radioOn && !scannerOn) return;
            String title;
            if (radioOn && activeStationName != null && !activeStationName.trim().isEmpty()) {
                title = activeStationName.trim();
            } else if (scannerOn) {
                title = "ProScan Live Scanner";
            } else {
                title = "ProScan Interface";
            }
            StringBuilder sub = new StringBuilder();
            if (radioOn && scannerOn) sub.append("Radio + Scanner");
            else if (radioOn) sub.append("Broadcast Radio");
            else sub.append("Scanner Audio");
            if (netLabel != null && !netLabel.isEmpty()) sub.append(" • ").append(netLabel);
            AudioKeepAliveService.updateNotificationState(c, title, sub.toString(), isRadioPlaying() || scannerOn, duckOn);
        }

        public static void startStation(final Context context, final SharedPreferences prefs, final String streamUrl, final String stationName, final Runnable onStarted, final Runnable onError) {
            if (context != null) cachedAppContext = context.getApplicationContext();
            if (prefs != null) cachedPrefs = prefs;
            stopStationInternalOnly();
            requestRadioAudioFocus(cachedAppContext);
            activeStationUrl = streamUrl != null ? streamUrl.trim() : "";
            activeStationName = stationName != null ? stationName : "RADIO";
            if (cachedPrefs != null && !activeStationUrl.isEmpty()) {
                cachedPrefs.edit()
                        .putString("last_radio_url", activeStationUrl)
                        .putString("last_radio_name", activeStationName)
                        .apply();
            }
            userRequestedPlay = true;
            lastReconnectAttemptMs = System.currentTimeMillis();
            handler.removeCallbacks(duckWatchdogRunnable);
            handler.postDelayed(duckWatchdogRunnable, 500);
            syncLockScreenMetadata(cachedAppContext, cachedPrefs, true, null);
            final String lowerUrl = activeStationUrl.toLowerCase(Locale.ROOT);
            if (sMainWebViewRef != null && (lowerUrl.contains("talksport") || lowerUrl.contains("audioxi") || lowerUrl.contains("sharp-stream"))) {
                startPersistentMainWebFallback(activeStationUrl, onStarted, onError);
                return;
            }
            final String reqUrl = activeStationUrl;
            final String reqName = activeStationName;
            radioExecutor.execute(() -> {
                final String resolved = resolveRedirectsStatic(reqUrl);
                handler.post(() -> {
                    if (!userRequestedPlay || !reqUrl.equals(activeStationUrl)) return;
                    try {
                        stopStationInternalOnly();
                        userRequestedPlay = true;
                        handler.removeCallbacks(duckWatchdogRunnable);
                        handler.postDelayed(duckWatchdogRunnable, 500);
                        radioPlayer = new MediaPlayer();
                        if (cachedAppContext != null) {
                            radioPlayer.setWakeMode(cachedAppContext, PowerManager.PARTIAL_WAKE_LOCK);
                        }
                        if (Build.VERSION.SDK_INT >= 21) {
                            radioPlayer.setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                    .build());
                        }
                        Map<String, String> headers = new HashMap<>();
                        headers.put("User-Agent", "Mozilla/5.0 (Linux; Android 14) Chrome/124.0.0.0 Mobile");
                        radioPlayer.setDataSource(cachedAppContext, Uri.parse(resolved), headers);
                        radioPlayer.setOnPreparedListener(mp -> {
                            synchronized (PriorityRadioEngine.class) {
                                isPlaying = true;
                                isWebFallbackPlaying = false;
                                activeSessionId = mp.getAudioSessionId();
                                applyCurrentVolumeLocked(cachedPrefs);
                                mp.start();
                                handler.removeCallbacks(duckWatchdogRunnable);
                                handler.postDelayed(duckWatchdogRunnable, 500);
                                syncLockScreenMetadata(cachedAppContext, cachedPrefs, true, null);
                            }
                            if (onStarted != null) onStarted.run();
                        });
                        radioPlayer.setOnCompletionListener(mp -> {
                            if (userRequestedPlay && reqUrl.equals(activeStationUrl) && cachedAppContext != null) {
                                scheduleNativeMediaRetry(reqUrl, reqName, 2500L);
                            }
                        });
                        radioPlayer.setOnErrorListener((mp, what, extra) -> {
                            if (sMainWebViewRef != null && !isHlsStreamUrl(reqUrl) && !isHlsStreamUrl(resolved)) {
                                startPersistentMainWebFallback(reqUrl, onStarted, onError);
                            } else {
                                if (onError != null) onError.run();
                                scheduleNativeMediaRetry(reqUrl, reqName, 4500L);
                            }
                            return true;
                        });
                        radioPlayer.prepareAsync();
                    } catch (Exception e) {
                        if (sMainWebViewRef != null && !isHlsStreamUrl(reqUrl) && !isHlsStreamUrl(resolved)) {
                            startPersistentMainWebFallback(reqUrl, onStarted, onError);
                        } else {
                            if (onError != null) onError.run();
                            scheduleNativeMediaRetry(reqUrl, reqName, 4500L);
                        }
                    }
                });
            });
        }

        public static synchronized void togglePause(SharedPreferences prefs) {
            if (prefs != null) cachedPrefs = prefs;
            if (isWebFallbackPlaying && sMainWebViewRef != null) {
                if (isPlaying) {
                    isPlaying = false;
                    userRequestedPlay = false;
                    handler.post(() -> sMainWebViewRef.evaluateJavascript("try{if(window.__mainBgRadio)window.__mainBgRadio.pause();}catch(e){}", null));
                } else {
                    isPlaying = true;
                    userRequestedPlay = true;
                    applyCurrentVolumeLocked(cachedPrefs);
                    handler.post(() -> sMainWebViewRef.evaluateJavascript("try{if(window.__mainBgRadio)window.__mainBgRadio.play();}catch(e){}", null));
                    handler.removeCallbacks(duckWatchdogRunnable);
                    handler.postDelayed(duckWatchdogRunnable, 500);
                }
                return;
            }
            if (radioPlayer == null) return;
            try {
                if (radioPlayer.isPlaying()) {
                    radioPlayer.pause();
                    isPlaying = false;
                    userRequestedPlay = false;
                } else {
                    isPlaying = true;
                    userRequestedPlay = true;
                    applyCurrentVolumeLocked(cachedPrefs);
                    radioPlayer.start();
                    handler.removeCallbacks(duckWatchdogRunnable);
                    handler.postDelayed(duckWatchdogRunnable, 500);
                }
            } catch (Exception ignored) {}
        }

        private static synchronized void stopStationInternalOnly() {
            handler.removeCallbacks(restoreVolumeRunnable);
            handler.removeCallbacks(clearPendingTtsWaitRunnable);
            handler.removeCallbacks(duckWatchdogRunnable);
            restoreScheduled = false;
            isPlaying = false;
            activeSessionId = 0;
            if (isWebFallbackPlaying && sMainWebViewRef != null) {
                isWebFallbackPlaying = false;
                handler.post(() -> {
                    try {
                        if (sMainWebViewRef != null) {
                            sMainWebViewRef.evaluateJavascript(
                                    "try{if(window.__mainBgRadio){window.__mainBgRadio.pause();window.__mainBgRadio.removeAttribute('src');window.__mainBgRadio.load();}}catch(e){}",
                                    null
                            );
                        }
                    } catch (Exception ignored) {}
                });
            }
            isWebFallbackPlaying = false;
            if (radioPlayer != null) {
                try { if (radioPlayer.isPlaying()) radioPlayer.stop(); } catch (Exception ignored) {}
                try { radioPlayer.reset(); radioPlayer.release(); } catch (Exception ignored) {}
                radioPlayer = null;
            }
        }

        public static void setExternalFocusDuck(final boolean ducked) {
            synchronized (PriorityRadioEngine.class) {
                isExternalFocusDucked = ducked;
                applyCurrentVolumeLocked(cachedPrefs);
            }
        }

        public static void setExternalFocusTransientMute(final boolean muted) {
            synchronized (PriorityRadioEngine.class) {
                isExternalFocusPaused = muted;
                applyCurrentVolumeLocked(cachedPrefs);
            }
        }

        public static synchronized void pauseForAudioFocusLoss() {
            isExternalFocusDucked = false;
            isExternalFocusPaused = false;
            userRequestedPlay = false;
            stopStationInternalOnly();
            abandonRadioAudioFocus();
        }

        public static synchronized void stopStation() {
            isExternalFocusDucked = false;
            isExternalFocusPaused = false;
            userRequestedPlay = false;
            activeStationUrl = "";
            activeStationName = "";
            stopStationInternalOnly();
            abandonRadioAudioFocus();
        }

        private static String resolveRedirectsStatic(String urlStr) {
            String current = urlStr;
            for (int hop = 0; hop < 6; hop++) {
                try {
                    HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
                    conn.setInstanceFollowRedirects(false);
                    conn.setConnectTimeout(5000);
                    conn.setReadTimeout(5000);
                    conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) Chrome/124.0.0.0 Mobile");
                    int code = conn.getResponseCode();
                    if (code >= 300 && code < 400) {
                        String loc = conn.getHeaderField("Location");
                        conn.disconnect();
                        if (loc == null || loc.isEmpty()) break;
                        current = new URL(new URL(current), loc).toString();
                    } else {
                        conn.disconnect();
                        break;
                    }
                } catch (Exception e) {
                    break;
                }
            }
            return current;
        }
    }
    private FrameLayout rootContainer;
    private LinearLayout connOverlay;
    private TextView connStatusText;
    private TextView connDetailText;
    private ProgressBar connSpinner;
    private LinearLayout connActionBox;
    private Button connOpenTailscaleBtn;
    private volatile boolean waitingForTailscaleReturn = false;
    private volatile boolean usedTailscaleThisSession = false;
    private volatile boolean isOfflineOverlayVisible = false;
    private volatile int connectAttemptSeq = 0;
    private WebView webView;
    private SharedPreferences prefs;
    private AudioManager audioManager;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback = null;
    private volatile boolean pendingAutoResumeScannerAudio = false;
    private volatile long lastAudioRecoveryMs = 0L;
    private volatile boolean transcriberOnline = false;
    private volatile boolean recorderAlertActive = false;
    private volatile String recorderAlertMsg = "";
    private volatile int unreadArchiveCount = 0;
    private volatile String cachedBankNamesJson = "{}";
    private volatile String cachedChannelBanksJson = "{}";
    private volatile String cachedFreqBanksJson = "{}";
    private static final String DEFAULT_DSP_EQ_BANKS_CSV = "1,2,3,4,5,6,7,8,9,0";
    private static final String DEFAULT_DSP_NR_BANKS_CSV = "1,2,3,4,5,8,9,0";
    private volatile long lastConnHealthCheckMs = 0L;
    private volatile boolean pendingOpenArchiveFromNotif = false;
    private final Map<String, String> notifiedRecTranscripts = new HashMap<>();
    private int btTapCount = 0;
    private long lastBtTapEventMs = 0L;
    private boolean globalAppMuted = false;
    private boolean scannerMutedFromBt = false;
    private boolean preMuteRadioPlaying = false;
    private boolean preMuteScannerSoundOn = false;
    private String preMuteRadioUrl = "";
    private String preMuteRadioName = "";
    private final Runnable btTapFlushRunnable = new Runnable() {
        @Override
        public void run() {
            int count = btTapCount;
            btTapCount = 0;
            if (count == 1) {
                globalAppMuted = false;
                toggleTalksportAndRadio5();
            } else if (count >= 2) {
                toggleScannerAudioFromBt();
            }
        }
    };
    private SensorManager sensorManager;
    private Sensor tiltSensor;
    private float smoothTiltX = 0f;
    private float smoothTiltY = 0f;
    private long lastTiltPushMs = 0L;

    private AudioFocusRequest scannerAudioFocusReq = null;
    private PowerManager.WakeLock scannerCpuLock = null;
    private WifiManager.WifiLock scannerWifiLock = null;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ExecutorService logPollExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean nativeLogPollInFlight = false;
    private volatile long lastNativeLogPollMs = 0L;
    private volatile long lastRxEndedMs = 0L;
    private volatile String lastFastHistoryEtag = "";
    private volatile long fastHistoryBackoffUntilMs = 0L;
    private volatile long postRxPollDeadlineMs = 0L;
    private final Runnable postRxPollLoopRunnable = new Runnable() {
        @Override
        public void run() {
            long now = System.currentTimeMillis();
            if (now >= postRxPollDeadlineMs || PriorityRadioEngine.isScannerCurrentlyReceiving()) {
                postRxPollDeadlineMs = 0L;
                return;
            }
            pollHistoryLogNatively();
            if (System.currentTimeMillis() < postRxPollDeadlineMs) {
                mainHandler.postDelayed(this, 350L);
            }
        }
    };

    private void stopPostRxPollLoop() {
        postRxPollDeadlineMs = 0L;
        mainHandler.removeCallbacks(postRxPollLoopRunnable);
    }

    private void startPostRxPollLoop(long durationMs) {
        stopPostRxPollLoop();
        postRxPollDeadlineMs = System.currentTimeMillis() + Math.max(400L, durationMs);
        mainHandler.postDelayed(postRxPollLoopRunnable, 240L);
    }

    private boolean userWakeLockEnabled = false;
    private boolean scannerAudioConnected = false;
    private boolean bgAudioModeEnabled = false;
    private boolean bedroomLampOn = false;
    private volatile boolean phoneLaunchAllApplied = false;
    private volatile boolean exitingAppNow = false;
    private volatile boolean phoneAwayRevertTriggered = false;
    private String activeServerUrl = "";
    private TextToSpeech tts = null;
    private volatile boolean ttsReady = false;
    private volatile boolean ttsInitFailed = false;
    private volatile String activeTtsUtteranceId = "";
    private volatile String activeTtsFallbackText = "";
    private volatile boolean activeTtsFallbackToggle = false;
    private MediaPlayer serverTtsPlayer = null;

    private String lastSpokenText = "";
    private long lastSpokenTimestamp = 0;

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event == null || event.values == null || event.values.length < 2 || webView == null) return;
        long now = System.currentTimeMillis();
        if (now - lastTiltPushMs < 33) return;
        lastTiltPushMs = now;
        float rawX = Math.max(-7f, Math.min(7f, event.values[0])) / 7f;
        float rawY = Math.max(-7f, Math.min(7f, event.values[1] - 4.5f)) / 7f;
        smoothTiltX += (rawX - smoothTiltX) * 0.28f;
        smoothTiltY += (rawY - smoothTiltY) * 0.28f;

        int deg = Math.round(125f - smoothTiltX * 38f + smoothTiltY * 22f);
        int posPct = Math.round(38f + smoothTiltX * 28f - smoothTiltY * 20f);
        int bx = Math.round(-smoothTiltX * 24f);
        int by = Math.round(smoothTiltY * 20f);

        int shineX = Math.max(8, Math.min(92, Math.round(50f - smoothTiltX * 42f)));
        int shineY = Math.max(5, Math.min(88, Math.round(28f + smoothTiltY * 36f)));
        int rimAng = Math.round(135f - smoothTiltX * 50f + smoothTiltY * 35f);
        String btnHlX = String.format(Locale.US, "%.2fpx", -smoothTiltX * 1.6f);
        String btnHlY = String.format(Locale.US, "%.2fpx", 1.0f + smoothTiltY * 0.9f);

        webView.evaluateJavascript(
                "try{var r=document.documentElement.style;" +
                "r.setProperty('--gloss-deg','" + deg + "deg');" +
                "r.setProperty('--gloss-pos','" + posPct + "%');" +
                "r.setProperty('--tilt-x','" + bx + "px');" +
                "r.setProperty('--tilt-y','" + by + "px');" +
                "r.setProperty('--shine-x','" + shineX + "%');" +
                "r.setProperty('--shine-y','" + shineY + "%');" +
                "r.setProperty('--rim-ang','" + rimAng + "deg');" +
                "r.setProperty('--btn-hl-x','" + btnHlX + "');" +
                "r.setProperty('--btn-hl-y','" + btnHlY + "');}catch(e){}",
                null
        );
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    private String buildFastHistoryUrl(String cleanBase) {
        try {
            URL u = new URL(cleanBase);
            String host = u.getHost();
            if (host != null && !host.isEmpty()) {
                return "http://" + host + ":5055/api/history";
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void deliverHistoryLinesToWebView(List<String> tailLines) {
        if (tailLines == null || tailLines.isEmpty()) return;
        StringBuilder sb = new StringBuilder();
        for (String l : tailLines) {
            sb.append(l).append("\n");
        }
        final String quotedLog = JSONObject.quote(sb.toString());
        mainHandler.post(() -> {
            if (webView != null) {
                webView.evaluateJavascript("if(window.__onNativeHistoryLogText)window.__onNativeHistoryLogText(" + quotedLog + ");", null);
            }
        });
    }

    private void pollHistoryLogNatively() {
        long now = System.currentTimeMillis();
        if (nativeLogPollInFlight) return;
        if (PriorityRadioEngine.isScannerCurrentlyReceiving()) return;
        if (now - lastRxEndedMs < 150L) return;
        if (now - lastNativeLogPollMs < 200L) return;

        String base = activeServerUrl;
        if ((base == null || base.isEmpty()) && webView != null) {
            base = webView.getUrl();
        }
        if (base == null || base.isEmpty()) return;
        final String cleanBase = base.replaceAll("/+$", "");
        nativeLogPollInFlight = true;
        lastNativeLogPollMs = now;
        logPollExecutor.execute(() -> {
            HttpURLConnection conn = null;
            try {
                // 1. Try fast tail endpoint on port 5055 (~4 KB + ETag 304 — instant over Tailscale & Wi-Fi!)
                String fastUrlStr = buildFastHistoryUrl(cleanBase);
                if (fastUrlStr != null && System.currentTimeMillis() >= fastHistoryBackoffUntilMs) {
                    HttpURLConnection fastConn = null;
                    try {
                        URL fastUrl = new URL(fastUrlStr);
                        fastConn = (HttpURLConnection) fastUrl.openConnection();
                        fastConn.setConnectTimeout(1800);
                        fastConn.setReadTimeout(2200);
                        fastConn.setUseCaches(false);
                        fastConn.setRequestMethod("GET");
                        fastConn.setRequestProperty("Cache-Control", "no-cache");
                        String etag = lastFastHistoryEtag;
                        if (etag != null && !etag.isEmpty()) {
                            fastConn.setRequestProperty("If-None-Match", etag);
                        }
                        int fastCode = fastConn.getResponseCode();
                        if (fastCode == 304) {
                            mainHandler.post(() -> {
                                if (webView != null) {
                                    webView.evaluateJavascript("if(window.__replayCachedHistoryIfBlank)window.__replayCachedHistoryIfBlank();", null);
                                }
                            });
                            return;
                        }
                        if (fastCode == 200) {
                            String newEtag = fastConn.getHeaderField("ETag");
                            if (newEtag != null && !newEtag.trim().isEmpty()) {
                                lastFastHistoryEtag = newEtag.trim();
                            }
                            BufferedReader reader = new BufferedReader(new InputStreamReader(fastConn.getInputStream(), StandardCharsets.UTF_8));
                            List<String> tailLines = new LinkedList<>();
                            int idx = 0;
                            String line;
                            while ((line = reader.readLine()) != null) {
                                String trimmed = line.trim();
                                if ((trimmed.contains(",") || trimmed.contains("\t"))
                                        && !trimmed.toLowerCase(Locale.ROOT).startsWith("frequency")) {
                                    idx++;
                                    if (trimmed.contains("00:00:00") || trimmed.contains("00:00:01")) {
                                        continue;
                                    }
                                    tailLines.add(idx + "\t" + trimmed);
                                    if (tailLines.size() > 160) {
                                        tailLines.remove(0);
                                    }
                                }
                            }
                            reader.close();
                            deliverHistoryLinesToWebView(tailLines);
                            return;
                        }
                        fastHistoryBackoffUntilMs = System.currentTimeMillis() + 30000L;
                    } catch (Exception ignored) {
                        fastHistoryBackoffUntilMs = System.currentTimeMillis() + 30000L;
                    } finally {
                        if (fastConn != null) {
                            try { fastConn.disconnect(); } catch (Exception ignored) {}
                        }
                    }
                }

                // 2. Fallback: ProScan /History Log.txt (with Range tail request, gzip, keep-alive & generous Tailscale timeout)
                URL url = new URL(cleanBase + "/History%20Log.txt");
                conn = (HttpURLConnection) url.openConnection();
                boolean isTailscale = cleanBase.contains("100.");
                conn.setConnectTimeout(isTailscale ? 6000 : 4000);
                conn.setReadTimeout(isTailscale ? 10000 : 5000);
                conn.setUseCaches(false);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate");
                conn.setRequestProperty("Pragma", "no-cache");
                conn.setRequestProperty("Accept-Encoding", "gzip");
                conn.setRequestProperty("Range", "bytes=-65536");
                String cookie = CookieManager.getInstance().getCookie(cleanBase);
                if (cookie != null && !cookie.isEmpty()) {
                    conn.setRequestProperty("Cookie", cookie);
                }
                int code = conn.getResponseCode();
                if (code == 200 || code == 206) {
                    InputStream rawIn = conn.getInputStream();
                    String enc = conn.getContentEncoding();
                    if (enc != null && enc.toLowerCase(Locale.ROOT).contains("gzip")) {
                        rawIn = new GZIPInputStream(rawIn);
                    }
                    BufferedReader reader = new BufferedReader(new InputStreamReader(rawIn, StandardCharsets.UTF_8));
                    if (code == 206) {
                        reader.readLine(); // Discard partial first line on byte-range tail
                    }
                    List<String> tailLines = new LinkedList<>();
                    int totalValidLines = 0;
                    String line;
                    while ((line = reader.readLine()) != null) {
                        String trimmed = line.trim();
                        if ((trimmed.contains(",") || trimmed.contains("\t"))
                                && !trimmed.toLowerCase(Locale.ROOT).startsWith("frequency")) {
                            totalValidLines++;
                            if (trimmed.contains("00:00:00") || trimmed.contains("00:00:01")) {
                                continue;
                            }
                            tailLines.add(totalValidLines + "\t" + trimmed);
                            if (tailLines.size() > 160) {
                                tailLines.remove(0);
                            }
                        }
                    }
                    reader.close();
                    deliverHistoryLinesToWebView(tailLines);
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Exception ignored) {}
                }
                nativeLogPollInFlight = false;
            }
        });
    }

    // Single shared app-wide AudioFocus manager (prevents internal listeners from stealing focus from each other!)
    private static AudioManager sSharedAudioManager = null;
    private static AudioFocusRequest sSharedAudioFocusReq = null;
    private static final Handler sSharedFocusHandler = new Handler(Looper.getMainLooper());
    private static final AudioManager.OnAudioFocusChangeListener sSharedAudioFocusListener = new AudioManager.OnAudioFocusChangeListener() {
        @Override
        public void onAudioFocusChange(int focusChange) {
            if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                String prevUrl = PriorityRadioEngine.getActiveStationUrl();
                String prevName = PriorityRadioEngine.getActiveStationName();
                PriorityRadioEngine.pauseForAudioFocusLoss();
                PriorityRadioEngine.notifyStationChanged(prevUrl, prevName, false, "shared_audiofocus_loss");
                ProScanAutoMediaService.onSharedAppAudioFocusChange(focusChange);
                MainActivity inst = sActiveMainInstance;
                if (inst != null) {
                    inst.syncMediaNotificationNow();
                } else if (PriorityRadioEngine.cachedAppContext != null) {
                    AudioKeepAliveService.updateNotificationState(
                            PriorityRadioEngine.cachedAppContext,
                            prevName.isEmpty() ? "ProScan Paused" : ("Paused: " + prevName),
                            "Stopped (Spotify / Other Audio)",
                            false,
                            PriorityRadioEngine.isAutoDuckEnabled(null)
                    );
                }
                abandonSharedAppAudioFocusForce();
            } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                PriorityRadioEngine.setExternalFocusTransientMute(true);
                ProScanAutoMediaService.onSharedAppAudioFocusChange(focusChange);
            } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                PriorityRadioEngine.setExternalFocusDuck(true);
                ProScanAutoMediaService.onSharedAppAudioFocusChange(focusChange);
            } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
                PriorityRadioEngine.setExternalFocusDuck(false);
                PriorityRadioEngine.setExternalFocusTransientMute(false);
                ProScanAutoMediaService.onSharedAppAudioFocusChange(focusChange);
                MainActivity inst = sActiveMainInstance;
                if (inst != null) {
                    inst.recoverAudioAfterInterruption("focus_gain");
                }
            }
        }
    };

    public static synchronized boolean requestSharedAppAudioFocus(Context ctx) {
        try {
            if (ctx != null && sSharedAudioManager == null) {
                sSharedAudioManager = (AudioManager) ctx.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
            }
            if (sSharedAudioManager == null) return true;
            int res;
            if (Build.VERSION.SDK_INT >= 26) {
                if (sSharedAudioFocusReq == null) {
                    sSharedAudioFocusReq = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                    .build())
                            .setAcceptsDelayedFocusGain(true)
                            .setWillPauseWhenDucked(false)
                            .setOnAudioFocusChangeListener(sSharedAudioFocusListener, sSharedFocusHandler)
                            .build();
                }
                res = sSharedAudioManager.requestAudioFocus(sSharedAudioFocusReq);
            } else {
                res = sSharedAudioManager.requestAudioFocus(sSharedAudioFocusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
            return res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        } catch (Exception ignored) {
            return true;
        }
    }

    public static synchronized void abandonSharedAppAudioFocusForce() {
        try {
            if (sSharedAudioManager != null) {
                if (Build.VERSION.SDK_INT >= 26 && sSharedAudioFocusReq != null) {
                    sSharedAudioManager.abandonAudioFocusRequest(sSharedAudioFocusReq);
                } else {
                    sSharedAudioManager.abandonAudioFocus(sSharedAudioFocusListener);
                }
            }
        } catch (Exception ignored) {}
    }

    public static synchronized void abandonSharedAppAudioFocusIfIdle() {
        boolean anyActive = PriorityRadioEngine.isRadioPlaying()
                || PriorityRadioEngine.isUserRequestedPlay()
                || sScannerSoundOn
                || ProScanAutoMediaService.isAnyAutoAudioActive();
        if (!anyActive) {
            abandonSharedAppAudioFocusForce();
        }
    }

    private void recoverAudioAfterInterruption(final String reason) {
        mainHandler.post(() -> {
            boolean wantScanner = scannerAudioConnected;
            boolean wantRadio = PriorityRadioEngine.isUserRequestedPlay();
            if (!wantScanner && !wantRadio) return;
            long now = System.currentTimeMillis();
            if (now - lastAudioRecoveryMs < 1200L) return;
            lastAudioRecoveryMs = now;
            setBgServiceRunning(true);
            if (wantRadio) {
                PriorityRadioEngine.recoverAfterInterruption(MainActivity.this, prefs);
            }
            if (wantScanner && webView != null) {
                final String safeReason = JSONObject.quote(reason != null ? reason : "auto");
                Runnable kickScannerJs = () -> {
                    if (webView != null && scannerAudioConnected) {
                        webView.evaluateJavascript(
                                "try{if(window.__recoverScannerAudioPipeline)window.__recoverScannerAudioPipeline(" + safeReason + ");}catch(e){}",
                                null
                        );
                    }
                };
                kickScannerJs.run();
                mainHandler.postDelayed(kickScannerJs, 1400L);
            }
        });
    }

    private synchronized void acquireScannerWakeAndWifiLocks() {
        try {
            requestSharedAppAudioFocus(this);
            if (scannerCpuLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    scannerCpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "proscan:main_scanner_cpu");
                    scannerCpuLock.setReferenceCounted(false);
                }
            }
            if (scannerCpuLock != null && !scannerCpuLock.isHeld()) {
                scannerCpuLock.acquire();
            }
            if (scannerWifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    int mode = Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    scannerWifiLock = wm.createWifiLock(mode, "proscan:main_scanner_wifi");
                    scannerWifiLock.setReferenceCounted(false);
                }
            }
            if (scannerWifiLock != null && !scannerWifiLock.isHeld()) {
                scannerWifiLock.acquire();
            }
        } catch (Exception ignored) {}
    }

    private synchronized void releaseScannerWakeAndWifiLocks() {
        if (PriorityRadioEngine.isRadioPlaying()) return;
        try {
            if (scannerCpuLock != null && scannerCpuLock.isHeld()) scannerCpuLock.release();
            if (scannerWifiLock != null && scannerWifiLock.isHeld()) scannerWifiLock.release();
        } catch (Exception ignored) {}
    }

    private void triggerAlexaWebhook(final boolean turnOn) {
        final String offUrl = prefs.getString("alexa_lamp_off_url", "").trim();
        final String onUrl = prefs.getString("alexa_lamp_on_url", "").trim();
        if (offUrl.isEmpty() && onUrl.isEmpty()) {
            showAlexaLampSetupDialog();
            return;
        }
        final String targetUrl;
        final String actionLabel;
        if (!offUrl.isEmpty() && !onUrl.isEmpty()) {
            bedroomLampOn = turnOn;
            targetUrl = bedroomLampOn ? onUrl : offUrl;
            actionLabel = bedroomLampOn ? "BEDROOM LIGHTS: ON" : "BEDROOM LIGHTS: OFF";
        } else {
            bedroomLampOn = !bedroomLampOn;
            targetUrl = !offUrl.isEmpty() ? offUrl : onUrl;
            actionLabel = "BEDROOM LIGHTS: TRIGGERED";
        }
        if (webView != null) {
            webView.evaluateJavascript(
                    "if(typeof showDisplayHud==='function')showDisplayHud('" + actionLabel + "',1500);",
                    null
            );
        }
        Toast.makeText(this, actionLabel, Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(targetUrl).openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(6000);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("Cache-Control", "no-cache");
                int code = conn.getResponseCode();
                conn.disconnect();
                if (code < 200 || code >= 400) {
                    mainHandler.post(() -> Toast.makeText(MainActivity.this, "Routine HTTP " + code, Toast.LENGTH_SHORT).show());
                }
            } catch (Exception e) {
                mainHandler.post(() -> Toast.makeText(MainActivity.this, "Routine failed: " + e.getMessage(), Toast.LENGTH_SHORT).show());
            }
        });
    }

    private void showAlexaLampSetupDialog() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (18 * getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad, pad, pad);

        TextView l1 = new TextView(this);
        l1.setText("Lights Toggle / OFF Alexa Routine URL (Virtual Buttons / Voice Monkey):");
        layout.addView(l1);
        final EditText offInput = new EditText(this);
        offInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        offInput.setHint("https://api.virtualbuttons.com/v1?...");
        offInput.setText(prefs.getString("alexa_lamp_off_url", ""));
        layout.addView(offInput);

        TextView l2 = new TextView(this);
        l2.setText("\nSecond Routine URL (Optional - leave blank for single toggle URL):");
        layout.addView(l2);
        final EditText onInput = new EditText(this);
        onInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        onInput.setHint("Optional second routine URL");
        onInput.setText(prefs.getString("alexa_lamp_on_url", ""));
        layout.addView(onInput);

        new AlertDialog.Builder(this)
                .setTitle("Smart Button Control")
                .setView(layout)
                .setPositiveButton("Save", (d, w) -> {
                    prefs.edit()
                            .putString("alexa_lamp_off_url", offInput.getText().toString().trim())
                            .putString("alexa_lamp_on_url", onInput.getText().toString().trim())
                            .apply();
                    saveBackupJsonToDownloads(prefs.getString("shared_web_storage", "{}"), false);
                    Toast.makeText(MainActivity.this, "Smart Control Routine Saved & Backed Up!", Toast.LENGTH_SHORT).show();
                })
                .setNeutralButton("Test Now", (d, w) -> {
                    prefs.edit()
                            .putString("alexa_lamp_off_url", offInput.getText().toString().trim())
                            .putString("alexa_lamp_on_url", onInput.getText().toString().trim())
                            .apply();
                    saveBackupJsonToDownloads(prefs.getString("shared_web_storage", "{}"), false);
                    triggerAlexaWebhook(false);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    public static float getSavedTtsVolume(SharedPreferences sp) {
        int pct = (sp != null) ? sp.getInt("tts_volume_pct", 55) : 55;
        pct = Math.max(10, Math.min(100, pct));
        return pct / 100.0f;
    }

    public static void applySavedTtsVoiceToEngine(TextToSpeech engine, SharedPreferences sp) {
        if (engine == null) return;
        try {
            float rate = (sp != null) ? sp.getFloat("tts_speech_rate", 1.05f) : 1.05f;
            if (rate < 0.5f || rate > 2.0f) rate = 1.05f;
            engine.setSpeechRate(rate);
            String savedName = (sp != null) ? sp.getString("tts_voice_name", "").trim() : "";
            boolean applied = false;
            if (!savedName.isEmpty() && Build.VERSION.SDK_INT >= 21) {
                java.util.Set<Voice> voices = engine.getVoices();
                if (voices != null) {
                    for (Voice v : voices) {
                        if (v != null && savedName.equals(v.getName())) {
                            engine.setVoice(v);
                            applied = true;
                            break;
                        }
                    }
                }
            }
            if (!applied) {
                int r = engine.setLanguage(Locale.UK);
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    r = engine.setLanguage(Locale.US);
                }
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    r = engine.setLanguage(Locale.ENGLISH);
                }
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    engine.setLanguage(Locale.getDefault());
                }
            }
        } catch (Exception ignored) {
            try { engine.setLanguage(Locale.getDefault()); } catch (Exception ignored2) {}
        }
    }

    private synchronized void stopServerTtsPlayer() {
        if (serverTtsPlayer != null) {
            try { serverTtsPlayer.stop(); } catch (Exception ignored) {}
            try { serverTtsPlayer.reset(); } catch (Exception ignored) {}
            try { serverTtsPlayer.release(); } catch (Exception ignored) {}
            serverTtsPlayer = null;
        }
    }

    private void speakViaServerTtsFallback(final String cleanText, final boolean isToggleConfirm) {
        if (cleanText == null || cleanText.trim().isEmpty()) {
            PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
            return;
        }
        if (!isToggleConfirm && PriorityRadioEngine.isScannerCurrentlyReceiving()) {
            PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
            return;
        }
        final String hostIp = resolveStatsApiHost();
        if (hostIp == null || hostIp.isEmpty()) {
            PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
            return;
        }
        final float rate = (prefs != null) ? prefs.getFloat("tts_speech_rate", 1.05f) : 1.05f;
        final int sapiRate = Math.max(-4, Math.min(5, Math.round((rate - 1.0f) * 6.0f)));
        final float vol = getSavedTtsVolume(prefs);
        final String ttsUrl;
        try {
            ttsUrl = "http://" + hostIp + ":5055/api/tts?text="
                    + java.net.URLEncoder.encode(cleanText.trim(), "UTF-8")
                    + "&rate=" + sapiRate;
        } catch (Exception e) {
            PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
            return;
        }
        mainHandler.post(() -> {
            if (!isToggleConfirm && PriorityRadioEngine.isScannerCurrentlyReceiving()) {
                PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
                return;
            }
            stopServerTtsPlayer();
            final String fbId = "proscan_server_tts_" + System.currentTimeMillis();
            activeTtsUtteranceId = fbId;
            try {
                final MediaPlayer mp = new MediaPlayer();
                serverTtsPlayer = mp;
                if (Build.VERSION.SDK_INT >= 21) {
                    mp.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build());
                } else {
                    mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
                }
                mp.setVolume(vol, vol);
                mp.setOnPreparedListener(player -> {
                    if (player != serverTtsPlayer) {
                        try { player.release(); } catch (Exception ignored) {}
                        return;
                    }
                    if (!isToggleConfirm && PriorityRadioEngine.isScannerCurrentlyReceiving()) {
                        stopServerTtsPlayer();
                        PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
                        return;
                    }
                    try {
                        player.start();
                    } catch (Exception e) {
                        stopServerTtsPlayer();
                        PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
                    }
                });
                mp.setOnCompletionListener(player -> {
                    if (player == serverTtsPlayer) stopServerTtsPlayer();
                    if (fbId.equals(activeTtsUtteranceId)) {
                        PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
                    }
                });
                mp.setOnErrorListener((player, what, extra) -> {
                    if (player == serverTtsPlayer) stopServerTtsPlayer();
                    if (fbId.equals(activeTtsUtteranceId)) {
                        PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
                    }
                    return true;
                });
                mp.setDataSource(ttsUrl);
                mp.prepareAsync();
                mainHandler.postDelayed(() -> {
                    if (fbId.equals(activeTtsUtteranceId) && serverTtsPlayer == mp) {
                        try {
                            if (!mp.isPlaying()) {
                                stopServerTtsPlayer();
                                PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
                            }
                        } catch (Exception ignored) {}
                    }
                }, 6500L);
            } catch (Exception e) {
                stopServerTtsPlayer();
                PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
            }
        });
    }

    private synchronized void initTTS() {
        initTTSWithEngine(null, 0);
    }

    private synchronized void initTTSWithEngine(final String explicitEnginePkg, final int fallbackIdx) {
        try {
            if (tts != null) {
                try { tts.stop(); tts.shutdown(); } catch (Exception ignored) {}
                tts = null;
            }
            ttsReady = false;
            if (explicitEnginePkg == null && fallbackIdx == 0) {
                ttsInitFailed = false;
            }
            TextToSpeech.OnInitListener listener = status -> {
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    applySavedTtsVoiceToEngine(tts, prefs);
                    if (Build.VERSION.SDK_INT >= 21) {
                        tts.setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build());
                    }
                    tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                        @Override
                        public void onStart(String utteranceId) {
                            PriorityRadioEngine.onTtsSpeechStateChanged(prefs, true);
                        }

                        @Override
                        public void onDone(String utteranceId) {
                            if (utteranceId == null || utteranceId.equals(activeTtsUtteranceId)) {
                                PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
                            }
                        }

                        @Override
                        public void onError(String utteranceId) {
                            if (utteranceId == null || utteranceId.equals(activeTtsUtteranceId)) {
                                final String fbText = activeTtsFallbackText;
                                final boolean fbToggle = activeTtsFallbackToggle;
                                if (fbText != null && !fbText.isEmpty() && isTelevisionDevice()) {
                                    ttsInitFailed = true;
                                    speakViaServerTtsFallback(fbText, fbToggle);
                                } else {
                                    PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
                                }
                            }
                        }

                        @Override
                        public void onStop(String utteranceId, boolean interrupted) {
                            if (utteranceId == null || utteranceId.equals(activeTtsUtteranceId)) {
                                PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
                            }
                        }
                    });
                    ttsReady = true;
                    ttsInitFailed = false;
                } else {
                    // Default TTS failed — discover installed engines (e.g. Amazon IVONA / Fire OS TTS / Pico / Google)
                    try {
                        java.util.List<android.content.pm.ResolveInfo> services = getPackageManager()
                                .queryIntentServices(new Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0);
                        java.util.List<String> pkgs = new java.util.ArrayList<>();
                        if (services != null) {
                            for (android.content.pm.ResolveInfo ri : services) {
                                if (ri != null && ri.serviceInfo != null && ri.serviceInfo.packageName != null) {
                                    String pkg = ri.serviceInfo.packageName;
                                    if (!pkgs.contains(pkg)) pkgs.add(pkg);
                                }
                            }
                        }
                        if (fallbackIdx < pkgs.size()) {
                            final String nextPkg = pkgs.get(fallbackIdx);
                            mainHandler.post(() -> initTTSWithEngine(nextPkg, fallbackIdx + 1));
                            return;
                        }
                    } catch (Exception ignored) {}
                    ttsReady = false;
                    ttsInitFailed = true;
                }
            };
            if (explicitEnginePkg != null && !explicitEnginePkg.isEmpty()) {
                tts = new TextToSpeech(getApplicationContext(), listener, explicitEnginePkg);
            } else {
                tts = new TextToSpeech(getApplicationContext(), listener);
            }
        } catch (Exception ignored) {
            ttsReady = false;
            ttsInitFailed = true;
        }
    }

    private void forceStopScannerOnHeadphoneDisconnect() {
        scannerAudioConnected = false;
        globalAppMuted = false;
        scannerMutedFromBt = false;
        PriorityRadioEngine.stopStation();
        setBgServiceRunning(false);
        releaseScannerWakeAndWifiLocks();
        Runnable stopJs = () -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "try{if(window.__stopScannerAudioFromBt)window.__stopScannerAudioFromBt();" +
                        "var p=document.getElementById('audio_player');if(p){p.pause();}" +
                        "isConnected=false;if(typeof isDisplayOn!=='undefined'&&isDisplayOn){window.__scannerMuted=true;}else{window.__scannerMuted=false;}" +
                        "if(window.__syncPowerAndMuteUi)window.__syncPowerAndMuteUi();" +
                        "window.__voiceReadoutEnabled=false;window.__vOn=false;var vb=document.getElementById('btn-voice-toggle');if(vb)vb.classList.remove('active');}catch(e){}",
                        null
                );
            }
        };
        mainHandler.post(stopJs);
        mainHandler.postDelayed(stopJs, 200);
        mainHandler.postDelayed(stopJs, 500);
        mainHandler.post(() -> Toast.makeText(MainActivity.this, "Headphones disconnected — Audio stopped", Toast.LENGTH_SHORT).show());
    }

    private final BroadcastReceiver noisyAudioReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            if (isInitialStickyBroadcast()) return;
            String act = intent.getAction();
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(act)
                    || (Intent.ACTION_HEADSET_PLUG.equals(act) && intent.getIntExtra("state", -1) == 0)) {
                forceStopScannerOnHeadphoneDisconnect();
            }
        }
    };

    private boolean hasExternalHeadphoneOutput() {
        try {
            if (audioManager != null && Build.VERSION.SDK_INT >= 23) {
                AudioDeviceInfo[] outs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                if (outs != null) {
                    for (AudioDeviceInfo dev : outs) {
                        int t = dev.getType();
                        if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                                || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                                || t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                                || t == AudioDeviceInfo.TYPE_USB_HEADSET
                                || t == 26
                                || t == 27) {
                            return true;
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private final Runnable debouncedBtDisconnectCheck = new Runnable() {
        @Override
        public void run() {
            if (!hasExternalHeadphoneOutput()) {
                forceStopScannerOnHeadphoneDisconnect();
            } else {
                recoverAudioAfterInterruption("bt_still_connected");
            }
        }
    };

    private final AudioDeviceCallback btDeviceCallback = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
            if (addedDevices == null) return;
            for (AudioDeviceInfo dev : addedDevices) {
                int t = dev.getType();
                if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                        || t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                        || t == AudioDeviceInfo.TYPE_USB_HEADSET
                        || t == 26
                        || t == 27) {
                    mainHandler.removeCallbacks(debouncedBtDisconnectCheck);
                    if (scannerAudioConnected || PriorityRadioEngine.isUserRequestedPlay()) {
                        mainHandler.postDelayed(() -> recoverAudioAfterInterruption("bt_reconnected"), 600L);
                    }
                    break;
                }
            }
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
            if (removedDevices == null) return;
            // Ignore TYPE_BLUETOOTH_SCO (hands-free call profile) which drops/renegotiates overnight without disconnecting media A2DP
            boolean mediaHeadphoneRemoved = false;
            for (AudioDeviceInfo dev : removedDevices) {
                int t = dev.getType();
                if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                        || t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                        || t == AudioDeviceInfo.TYPE_USB_HEADSET
                        || t == 26
                        || t == 27) {
                    mediaHeadphoneRemoved = true;
                    break;
                }
            }
            if (!mediaHeadphoneRemoved) return;
            if (hasExternalHeadphoneOutput()) {
                // Another headphone/earbud output is still active — keep playing and gently kick audio sink
                recoverAudioAfterInterruption("bt_partial_change");
                return;
            }
            // Brief 1.5s debounce so transient overnight BT glitches don't kill playback
            mainHandler.removeCallbacks(debouncedBtDisconnectCheck);
            mainHandler.postDelayed(debouncedBtDisconnectCheck, 1500L);
        }
    };

    private int injectorTickCount = 0;

    private final Runnable periodicInjector = new Runnable() {
        @Override
        public void run() {
            int tick = injectorTickCount++;
            if (webView != null) {
                if ((tick % 25) == 0) {
                    webView.evaluateJavascript(
                            "(document.getElementById('btn-audio-toggle')&&document.getElementById('btn-audio-toggle').__vlcUnifiedHooked&&window.__bgTickSquelchAndLog&&window.__crossIpSynced)?'1':'0'",
                            val -> {
                                if (!"\"1\"".equals(val)) {
                                    injectEnhancements();
                                }
                            }
                    );
                }
                if (scannerAudioConnected || PriorityRadioEngine.isRadioPlaying()) {
                    webView.evaluateJavascript(
                            "try{if(window.__bgTickSquelchAndLog)window.__bgTickSquelchAndLog();}catch(e){}",
                            null
                    );
                }
            }
            if ((tick % 120) == 0) {
                checkConnectionHealthAsync(false);
            }
            mainHandler.postDelayed(this, 150);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hideSystemUI();

        if (Build.VERSION.SDK_INT >= 33) {
            try {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS", "android.permission.RECORD_AUDIO"}, 101);
            } catch (Exception ignored) {}
        } else if (Build.VERSION.SDK_INT >= 23) {
            try {
                requestPermissions(new String[]{"android.permission.RECORD_AUDIO"}, 101);
            } catch (Exception ignored) {}
        }

        try {
            AudioKeepAliveService.setMediaControlListener(this::handleMediaControlAction);
        } catch (Exception ignored) {}

        try {
            IntentFilter f = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            f.addAction(Intent.ACTION_HEADSET_PLUG);
            registerReceiver(noisyAudioReceiver, f);
        } catch (Exception ignored) {}

        try {
            audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (audioManager != null && Build.VERSION.SDK_INT >= 23) {
                audioManager.registerAudioDeviceCallback(btDeviceCallback, mainHandler);
            }
        } catch (Exception ignored) {}

        try {
            sensorManager = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
            if (sensorManager != null) {
                tiltSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY);
                if (tiltSensor == null) {
                    tiltSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                }
            }
        } catch (Exception ignored) {}

        prefs = getSharedPreferences("proscan_prefs", MODE_PRIVATE);

        initTTS();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        rootContainer = root;

        webView = createConfiguredWebView();
        sActiveMainInstance = this;
        sScannerPowerOn = false;
        sScannerSoundOn = false;
        sMainWebViewRef = webView;
        root.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
        ));

        buildConnectionOverlay(root);
        setContentView(root);

        try {
            connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (connectivityManager != null && Build.VERSION.SDK_INT >= 24) {
                networkCallback = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(Network network) {
                        if (isOfflineOverlayVisible) {
                            mainHandler.postDelayed(() -> {
                                if (isOfflineOverlayVisible) {
                                    String loc = prefs.getString("local_url", "");
                                    String ts = prefs.getString("tailscale_url", "");
                                    if (!loc.isEmpty() || !ts.isEmpty()) {
                                        connectSmart(loc, ts);
                                    }
                                }
                            }, 1000L);
                        } else if (scannerAudioConnected || PriorityRadioEngine.isUserRequestedPlay()) {
                            mainHandler.postDelayed(() -> recoverAudioAfterInterruption("network_available"), 1800L);
                        }
                    }
                };
                connectivityManager.registerDefaultNetworkCallback(networkCallback);
            }
        } catch (Exception ignored) {}

        userWakeLockEnabled = isTelevisionDevice() || prefs.getBoolean("wake_lock_on", true);
        if (userWakeLockEnabled) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            webView.setKeepScreenOn(true);
        }

        String localUrl = prefs.getString("local_url", "");
        String tailscaleUrl = prefs.getString("tailscale_url", "");

        if (getIntent() != null && getIntent().getBooleanExtra("open_archive", false)) {
            pendingOpenArchiveFromNotif = true;
        }

        if (localUrl.isEmpty() && tailscaleUrl.isEmpty()) {
            showSetupDialog(true);
        } else {
            connectSmart(localUrl, tailscaleUrl);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra("open_archive", false)) {
            openPlayerActivityMode("archive");
        }
    }

    private void maybeConsumePendingArchiveLaunch() {
        if (pendingOpenArchiveFromNotif) {
            pendingOpenArchiveFromNotif = false;
            mainHandler.postDelayed(() -> openPlayerActivityMode("archive"), 250L);
        }
    }
    private String getNativeBatteryStatus() {
        try {
            IntentFilter ifilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent b = registerReceiver(null, ifilter);
            if (b != null) {
                int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                int status = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;
                if (level >= 0 && scale > 0) {
                    int pct = Math.round((level * 100f) / scale);
                    return (charging ? "⚡" : "") + pct + "%";
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    private String getConnectionModeLabel() {
        String base = activeServerUrl;
        if ((base == null || base.isEmpty()) && webView != null) {
            try { base = webView.getUrl(); } catch (Exception ignored) {}
        }
        if (base == null || base.isEmpty()) return "OFFLINE";
        return base.contains("100.") ? "TAILSCALE" : "LOCAL";
    }

    private void syncMediaNotificationNow() {
        if (scannerAudioConnected || PriorityRadioEngine.isRadioPlaying() || bgAudioModeEnabled) {
            PriorityRadioEngine.syncLockScreenMetadata(MainActivity.this, prefs, scannerAudioConnected, getConnectionModeLabel());
        }
        if (webView != null) {
            mainHandler.post(() -> {
                if (webView != null) {
                    webView.evaluateJavascript("try{if(window.__updateScannerRadioHud)window.__updateScannerRadioHud();}catch(e){}", null);
                }
            });
        }
    }

    private void checkConnectionHealthAsync(final boolean force) {
        long now = System.currentTimeMillis();
        if (!force && (now - lastConnHealthCheckMs < 18000L)) return;
        lastConnHealthCheckMs = now;
        String base = activeServerUrl;
        if ((base == null || base.isEmpty()) && webView != null) {
            try { base = webView.getUrl(); } catch (Exception ignored) {}
        }
        final String cleanBase = (base != null) ? base.replaceAll("/+$", "") : "";
        final String mode = getConnectionModeLabel();
        if (cleanBase.isEmpty()) {
            transcriberOnline = false;
            pushConnectionHudToWebView(mode, false);
            return;
        }
        executor.execute(() -> {
            boolean aiOk = false;
            boolean recAlert = false;
            String recMsg = "";
            int unreadRecs = unreadArchiveCount;
            String bankJson = cachedBankNamesJson;
            String chBanksJson = cachedChannelBanksJson;
            String fqBanksJson = cachedFreqBanksJson;
            JSONArray latestRecs = null;
            String statusHost = "";
            HttpURLConnection c = null;
            try {
                URL u = new URL(cleanBase);
                String host = u.getHost();
                if (host != null && !host.isEmpty()) {
                    statusHost = host;
                    URL pingUrl = new URL("http://" + host + ":5055/api/status");
                    c = (HttpURLConnection) pingUrl.openConnection();
                    c.setConnectTimeout(1800);
                    c.setReadTimeout(2200);
                    c.setUseCaches(false);
                    c.setRequestMethod("GET");
                    int code = c.getResponseCode();
                    if (code >= 200 && code < 400) {
                        aiOk = true;
                        try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                            StringBuilder sb = new StringBuilder();
                            String line;
                            while ((line = br.readLine()) != null) sb.append(line);
                            JSONObject jo = new JSONObject(sb.toString());
                            recAlert = jo.optBoolean("recordingAlert", false);
                            recMsg = jo.optString("recordingAlertMsg", "");
                            JSONObject bn = jo.optJSONObject("bankNames");
                            if (bn != null && bn.length() > 0) bankJson = bn.toString();
                            JSONObject cb = jo.optJSONObject("channelBanks");
                            if (cb != null && cb.length() > 0) chBanksJson = cb.toString();
                            JSONObject fb = jo.optJSONObject("freqBanks");
                            if (fb != null && fb.length() > 0) fqBanksJson = fb.toString();
                            latestRecs = jo.optJSONArray("latestRecs");
                            int rc = jo.optInt("recCount", -1);
                            if (rc >= 0) {
                                unreadRecs = rc;
                            } else {
                                JSONArray mtimes = jo.optJSONArray("recMtimes");
                                if (mtimes != null) {
                                    unreadRecs = mtimes.length();
                                }
                            }
                        } catch (Exception ignored) {}
                    } else if (code == 404) {
                        // Older transcriber without /api/status — fall back to /api/known-freqs
                        c.disconnect();
                        URL fbUrl = new URL("http://" + host + ":5055/api/known-freqs");
                        c = (HttpURLConnection) fbUrl.openConnection();
                        c.setConnectTimeout(1800);
                        c.setReadTimeout(2000);
                        c.setUseCaches(false);
                        c.setRequestMethod("GET");
                        int fbCode = c.getResponseCode();
                        aiOk = (fbCode >= 200 && fbCode < 400);
                    }
                }
            } catch (Exception ignored) {
                aiOk = false;
            } finally {
                if (c != null) {
                    try { c.disconnect(); } catch (Exception ignored) {}
                }
            }
            transcriberOnline = aiOk;
            unreadArchiveCount = unreadRecs;
            cachedBankNamesJson = bankJson;
            cachedChannelBanksJson = chBanksJson;
            cachedFreqBanksJson = fqBanksJson;
            final boolean finalAiOk = aiOk;
            final boolean finalRecAlert = recAlert;
            final String finalRecMsg = recMsg;
            final int finalUnread = unreadRecs;
            final String finalBankJson = bankJson;
            final String finalChBanksJson = chBanksJson;
            final String finalFqBanksJson = fqBanksJson;
            final JSONArray finalLatestRecs = latestRecs;
            final String finalStatusHost = statusHost;
            mainHandler.post(() -> {
                pushConnectionHudToWebView(mode, finalAiOk);
                handleRecorderAlertState(finalRecAlert, finalRecMsg);
                // In-app new-recording notifications disabled (handled via ntfy on PC)
                if (webView != null) {
                    webView.evaluateJavascript(
                            "try{if(window.__updateArchiveBadge)window.__updateArchiveBadge(" + finalUnread + ");" +
                            "if(window.__applyApkBankLabels)window.__applyApkBankLabels(" + JSONObject.quote(finalBankJson) + ");" +
                            "if(window.__setDspBankLookup)window.__setDspBankLookup(" + JSONObject.quote(finalChBanksJson) + "," + JSONObject.quote(finalFqBanksJson) + ");}catch(e){}",
                            null
                    );
                }
                syncMediaNotificationNow();
            });
        });
    }

    private void handleRecorderAlertState(final boolean active, final String msg) {
        boolean prevActive = recorderAlertActive;
        String prevMsg = recorderAlertMsg;
        recorderAlertActive = active;
        recorderAlertMsg = msg != null ? msg : "";
        if (webView != null) {
            String safeMsg = JSONObject.quote(recorderAlertMsg);
            webView.evaluateJavascript(
                    "try{if(window.__updateScannerRecAlert)window.__updateScannerRecAlert(" + active + "," + safeMsg + ");}catch(e){}",
                    null
            );
        }
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (!active) {
                nm.cancel(9055);
                return;
            }
            if (!prevActive || !recorderAlertMsg.equals(prevMsg)) {
                final String chId = "proscan_recorder_alerts";
                if (Build.VERSION.SDK_INT >= 26) {
                    NotificationChannel ch = new NotificationChannel(chId, "ProScan Recorder Alerts", NotificationManager.IMPORTANCE_HIGH);
                    ch.setDescription("Alerts if ProScan recording stops on PC");
                    nm.createNotificationChannel(ch);
                }
                Intent openIntent = new Intent(this, MainActivity.class);
                openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                int pFlags = Build.VERSION.SDK_INT >= 23
                        ? (PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)
                        : PendingIntent.FLAG_UPDATE_CURRENT;
                PendingIntent pi = PendingIntent.getActivity(this, 9055, openIntent, pFlags);
                Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                        ? new Notification.Builder(this, chId)
                        : new Notification.Builder(this);
                nb.setContentTitle("ProScan Recorder Stopped")
                        .setContentText(recorderAlertMsg.isEmpty() ? "Check ProScan on PC and restart recording" : recorderAlertMsg)
                        .setSmallIcon(android.R.drawable.stat_sys_warning)
                        .setAutoCancel(true)
                        .setContentIntent(pi);
                nm.notify(9055, nb.build());
            }
        } catch (Exception ignored) {}
    }

    private void handleNewRecordingNotifications(final JSONArray latestRecs, final String apiHost) {
        if (latestRecs == null || latestRecs.length() == 0 || prefs == null) return;
        try {
            long lastNotifiedTs = prefs.getLong("last_notified_rec_ts", 0L);
            long nowSec = System.currentTimeMillis() / 1000L;
            if (lastNotifiedTs <= 0L) {
                long baseline = nowSec;
                for (int i = 0; i < latestRecs.length(); i++) {
                    JSONObject r = latestRecs.optJSONObject(i);
                    if (r != null) {
                        long mt = r.optLong("mtime", 0L);
                        if (mt > baseline) baseline = mt;
                    }
                }
                prefs.edit().putLong("last_notified_rec_ts", baseline).apply();
                return;
            }

            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;

            final String chId = "proscan_new_recordings";
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(chId, "New Scanner Recordings", NotificationManager.IMPORTANCE_DEFAULT);
                ch.setDescription("Notifies when a new ProScan recording is saved, with quick Delete action");
                nm.createNotificationChannel(ch);
            }

            int pFlags = Build.VERSION.SDK_INT >= 23
                    ? (PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)
                    : PendingIntent.FLAG_UPDATE_CURRENT;

            long maxSeenTs = lastNotifiedTs;
            if (notifiedRecTranscripts.size() > 120) {
                notifiedRecTranscripts.clear();
            }

            // Process oldest-to-newest so multiple recordings appear in chronological order
            for (int i = latestRecs.length() - 1; i >= 0; i--) {
                JSONObject r = latestRecs.optJSONObject(i);
                if (r == null) continue;
                String fileId = r.optString("fileId", "").trim();
                String startKey = r.optString("startKey", "").trim();
                if (startKey.isEmpty()) startKey = fileId;
                if (startKey.isEmpty()) continue;
                if (sDeletedNotifStartKeys.contains(startKey)) continue;

                long mt = r.optLong("mtime", 0L);
                String transcript = r.optString("transcript", "").trim();
                boolean alreadyNotified = notifiedRecTranscripts.containsKey(startKey);
                String prevTranscript = alreadyNotified ? notifiedRecTranscripts.get(startKey) : null;
                boolean isTranscriptUpdate = alreadyNotified && !transcript.isEmpty() && !transcript.equals(prevTranscript);
                boolean isBrandNew = !alreadyNotified && mt > lastNotifiedTs;
                if (!isBrandNew && !isTranscriptUpdate) continue;

                String name = r.optString("name", "").trim();
                String freq = r.optString("freq", "").trim();
                String dur = r.optString("dur", "").trim();
                String timeStr = r.optString("timeStr", "").trim();

                int notifId = 9100 + ((startKey.hashCode() & 0x7fffffff) % 500);

                StringBuilder titleSb = new StringBuilder();
                if (!name.isEmpty()) titleSb.append(name);
                if (!freq.isEmpty()) {
                    if (titleSb.length() > 0) titleSb.append(" (").append(freq).append(")");
                    else titleSb.append(freq);
                }
                if (titleSb.length() == 0) titleSb.append("New Recording");
                if (!dur.isEmpty()) titleSb.append(" • ").append(dur);
                String title = titleSb.toString();

                String bodyText = !transcript.isEmpty()
                        ? ("\"" + transcript + "\"")
                        : (timeStr.isEmpty() ? "New scanner recording saved" : ("Recorded at " + timeStr));

                Intent openIntent = new Intent(this, MainActivity.class);
                openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                openIntent.putExtra("open_archive", true);
                PendingIntent openPi = PendingIntent.getActivity(this, notifId + 1000, openIntent, pFlags);

                Intent deleteIntent = new Intent(this, RecordingActionReceiver.class);
                deleteIntent.setAction(RecordingActionReceiver.ACT_DELETE_RECORDING);
                deleteIntent.putExtra(RecordingActionReceiver.EXTRA_FILE_ID, fileId);
                deleteIntent.putExtra(RecordingActionReceiver.EXTRA_START_KEY, startKey);
                deleteIntent.putExtra(RecordingActionReceiver.EXTRA_NAME, name.isEmpty() ? freq : name);
                deleteIntent.putExtra(RecordingActionReceiver.EXTRA_HOST, apiHost != null ? apiHost : "");
                deleteIntent.putExtra(RecordingActionReceiver.EXTRA_NOTIF_ID, notifId);
                PendingIntent deletePi = PendingIntent.getBroadcast(this, notifId, deleteIntent, pFlags);

                Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                        ? new Notification.Builder(this, chId)
                        : new Notification.Builder(this);
                nb.setContentTitle(title)
                        .setContentText(bodyText)
                        .setStyle(new Notification.BigTextStyle().bigText(bodyText))
                        .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                        .setAutoCancel(true)
                        .setOnlyAlertOnce(true)
                        .setShowWhen(true)
                        .setWhen(mt > 0L ? (mt * 1000L) : System.currentTimeMillis())
                        .setContentIntent(openPi)
                        .addAction(new Notification.Action.Builder(
                                Icon.createWithResource(this, android.R.drawable.ic_menu_delete),
                                "DELETE",
                                deletePi
                        ).build())
                        .addAction(new Notification.Action.Builder(
                                Icon.createWithResource(this, android.R.drawable.ic_media_play),
                                "ARCHIVE",
                                openPi
                        ).build());

                nm.notify(notifId, nb.build());
                notifiedRecTranscripts.put(startKey, transcript);
                if (mt > maxSeenTs) maxSeenTs = mt;
            }

            if (maxSeenTs > lastNotifiedTs) {
                prefs.edit().putLong("last_notified_rec_ts", maxSeenTs).apply();
            }
        } catch (Exception ignored) {}
    }

    private void pushConnectionHudToWebView(final String mode, final boolean aiOk) {
        if (webView == null) return;
        final String qMode = JSONObject.quote(mode != null ? mode : "LOCAL");
        webView.evaluateJavascript(
                "try{if(window.__updateScannerConnHud)window.__updateScannerConnHud(" + qMode + "," + aiOk + ");}catch(e){}",
                null
        );
    }

    private void manualReconnectAudio() {
        mainHandler.post(() -> {
            setBgServiceRunning(scannerAudioConnected || PriorityRadioEngine.isUserRequestedPlay() || bgAudioModeEnabled);
            if (PriorityRadioEngine.isUserRequestedPlay()) {
                PriorityRadioEngine.recoverAfterInterruption(MainActivity.this, prefs);
            }
            if (webView != null) {
                webView.evaluateJavascript(
                        "try{" +
                        "if(typeof isConnected!=='undefined' && isConnected){" +
                        "  if(window.__reconnectScannerAudioStream)window.__reconnectScannerAudioStream('manual_kick');" +
                        "  else if(window.__recoverScannerAudioPipeline)window.__recoverScannerAudioPipeline('manual_kick');" +
                        "} else if(window.__bounceAudioContextOutput){window.__bounceAudioContextOutput();}" +
                        "if(typeof showDisplayHud==='function')showDisplayHud('AUDIO RECONNECTED',1500);" +
                        "}catch(e){}",
                        null
                );
            }
            checkConnectionHealthAsync(true);
            syncMediaNotificationNow();
            Toast.makeText(MainActivity.this, "Audio Reconnected", Toast.LENGTH_SHORT).show();
        });
    }

    private void playBtTapBeep(final int toneType, final int durationMs) {
        try {
            final ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_MUSIC, 45);
            tg.startTone(toneType, durationMs);
            mainHandler.postDelayed(() -> {
                try { tg.release(); } catch (Exception ignored) {}
            }, durationMs + 180L);
        } catch (Exception ignored) {}
    }

    private void handleMediaControlAction(final String action) {
        if (action == null) return;
        mainHandler.post(() -> {
            if (AudioKeepAliveService.ACT_BT_TAP.equals(action)) {
                long now = System.currentTimeMillis();
                if (now - lastBtTapEventMs < 250L) return;
                lastBtTapEventMs = now;
                btTapCount++;
                mainHandler.removeCallbacks(btTapFlushRunnable);
                if (btTapCount >= 2) {
                    playBtTapBeep(ToneGenerator.TONE_PROP_ACK, 120);
                    btTapFlushRunnable.run();
                } else {
                    playBtTapBeep(ToneGenerator.TONE_PROP_BEEP, 65);
                    mainHandler.postDelayed(btTapFlushRunnable, 3000L);
                }
            } else if (AudioKeepAliveService.ACT_TOGGLE_DUCK.equals(action)) {
                globalAppMuted = false;
                toggleTalksportAndRadio5();
            } else if (AudioKeepAliveService.ACT_RECONNECT.equals(action)) {
                executeMappedMediaAction("reconnect_audio");
            } else if (AudioKeepAliveService.ACT_PAUSE_STOP.equals(action)) {
                PriorityRadioEngine.pauseForAudioFocusLoss();
                PriorityRadioEngine.notifyStationChanged(
                        PriorityRadioEngine.getActiveStationUrl(),
                        PriorityRadioEngine.getActiveStationName(),
                        false,
                        "notif_pause"
                );
                ProScanAutoMediaService.stopAllAudioFromExternal();
                syncMediaNotificationNow();
            } else if (AudioKeepAliveService.ACT_PLAY_PAUSE.equals(action)) {
                globalAppMuted = false;
                executeMappedMediaAction("radio_play_pause");
            } else if (AudioKeepAliveService.ACT_NEXT.equals(action)) {
                globalAppMuted = false;
                executeMappedMediaAction("next_station");
            } else if (AudioKeepAliveService.ACT_PREV.equals(action)) {
                globalAppMuted = false;
                executeMappedMediaAction("prev_station");
            }
        });
    }

    private void toggleScannerAudioFromBt() {
        try {
            boolean nextSound = !(scannerAudioConnected || sScannerSoundOn);
            globalAppMuted = false;
            scannerMutedFromBt = !nextSound;
            sScannerSoundOn = nextSound;
            if (nextSound) {
                sScannerPowerOn = true;
            } else {
                scannerAudioConnected = false;
                PriorityRadioEngine.onScannerRxStateChanged(prefs, false, false);
            }
            if (webView != null) {
                webView.evaluateJavascript(
                        "try{" +
                        "window.__scannerMuted=" + (!nextSound) + ";" +
                        "if(window.__setScannerAudioState)window.__setScannerAudioState(" + nextSound + ");" +
                        "if(window.__syncPowerAndMuteUi)window.__syncPowerAndMuteUi();" +
                        "if(typeof showDisplayHud==='function')showDisplayHud('SCANNER AUDIO: " + (nextSound ? "ON" : "OFF") + "',1400);" +
                        "}catch(e){}",
                        null
                );
            }
            setBgServiceRunning(true);
            mainHandler.postDelayed(this::syncMediaNotificationNow, 250L);
            if (prefs != null && prefs.getBoolean("voice_readout_on", false)) {
                speakPriorityAnnouncement(nextSound ? "Scanner audio on" : "Scanner audio off");
            }
            Toast.makeText(this, nextSound ? "Scanner Audio: ON" : "Scanner Audio: OFF", Toast.LENGTH_SHORT).show();
        } catch (Exception ignored) {}
    }

    private void toggleGlobalAppMute() {
        try {
            if (!globalAppMuted) {
                preMuteRadioPlaying = PriorityRadioEngine.isRadioPlaying();
                preMuteRadioUrl = PriorityRadioEngine.getActiveStationUrl();
                preMuteRadioName = PriorityRadioEngine.getActiveStationName();
                preMuteScannerSoundOn = scannerAudioConnected || sScannerSoundOn;
                if (!preMuteRadioPlaying && !preMuteScannerSoundOn) {
                    Toast.makeText(this, "Nothing playing", Toast.LENGTH_SHORT).show();
                    return;
                }
                globalAppMuted = true;
                if (preMuteRadioPlaying) {
                    PriorityRadioEngine.togglePause(prefs);
                    PriorityRadioEngine.notifyStationChanged(preMuteRadioUrl, preMuteRadioName, false, "bt_mute");
                }
                if (preMuteScannerSoundOn) {
                    sScannerSoundOn = false;
                    if (webView != null) {
                        webView.evaluateJavascript("try{if(window.__setScannerAudioState)window.__setScannerAudioState(false);if(window.__syncPowerAndMuteUi)window.__syncPowerAndMuteUi();if(typeof showDisplayHud==='function')showDisplayHud('APP MUTED',1400);}catch(e){}", null);
                    }
                }
                setBgServiceRunning(true);
                AudioKeepAliveService.updateNotificationState(MainActivity.this, "ProScan • Muted", "2× FreeBuds tap to unmute", false, true);
                if (prefs != null && prefs.getBoolean("voice_readout_on", false)) {
                    speakPriorityAnnouncement("App muted");
                }
                Toast.makeText(this, "App Muted", Toast.LENGTH_SHORT).show();
            } else {
                globalAppMuted = false;
                if (preMuteRadioPlaying) {
                    if (!PriorityRadioEngine.isRadioPlaying()) {
                        String curUrl = PriorityRadioEngine.getActiveStationUrl();
                        if (curUrl != null && !curUrl.isEmpty()) {
                            PriorityRadioEngine.togglePause(prefs);
                            PriorityRadioEngine.notifyStationChanged(curUrl, PriorityRadioEngine.getActiveStationName(), true, "bt_unmute");
                        } else if (preMuteRadioUrl != null && !preMuteRadioUrl.isEmpty()) {
                            PriorityRadioEngine.startStation(MainActivity.this, prefs, preMuteRadioUrl, preMuteRadioName,
                                    () -> mainHandler.post(this::syncMediaNotificationNow), null);
                            PriorityRadioEngine.notifyStationChanged(preMuteRadioUrl, preMuteRadioName, true, "bt_unmute");
                        }
                    }
                }
                if (preMuteScannerSoundOn) {
                    sScannerSoundOn = true;
                    sScannerPowerOn = true;
                    if (webView != null) {
                        webView.evaluateJavascript("try{if(window.__setScannerAudioState)window.__setScannerAudioState(true);if(window.__syncPowerAndMuteUi)window.__syncPowerAndMuteUi();if(typeof showDisplayHud==='function')showDisplayHud('APP UNMUTED',1400);}catch(e){}", null);
                    }
                }
                syncMediaNotificationNow();
                if (prefs != null && prefs.getBoolean("voice_readout_on", false)) {
                    speakPriorityAnnouncement("App unmuted");
                }
                Toast.makeText(this, "App Unmuted", Toast.LENGTH_SHORT).show();
            }
        } catch (Exception ignored) {}
    }

    private boolean isMainTalksportMatch(String name, String url) {
        String n = name != null ? name.toLowerCase(Locale.ROOT) : "";
        String u = url != null ? url.toLowerCase(Locale.ROOT) : "";
        if (n.contains("2") || u.contains("talksport2") || u.contains("talksport_2")) return false;
        return n.contains("talksport") || n.contains("talk sport") || u.contains("talksport");
    }

    private boolean isMainRadio5LiveMatch(String name, String url) {
        String n = name != null ? name.toLowerCase(Locale.ROOT) : "";
        String u = url != null ? url.toLowerCase(Locale.ROOT) : "";
        if (n.contains("extra") || u.contains("extra")) return false;
        return n.contains("5 live") || n.contains("radio 5") || n.contains("5live") || n.contains("five live")
                || u.contains("five_live") || u.contains("5live");
    }

    private void toggleTalksportAndRadio5() {
        try {
            boolean radioPlaying = PriorityRadioEngine.isRadioPlaying();
            String curName = radioPlaying ? PriorityRadioEngine.getActiveStationName() : "";
            String curUrl = radioPlaying ? PriorityRadioEngine.getActiveStationUrl() : "";
            boolean onMainTalksport = radioPlaying && isMainTalksportMatch(curName, curUrl);

            String raw = prefs.getString("radio_stations_json", "[]");
            if (raw == null || raw.trim().length() <= 2) {
                try {
                    JSONObject shared = new JSONObject(prefs.getString("shared_web_storage", "{}"));
                    String fromShared = shared.optString("proscan_radio_stations_v3", "[]");
                    if (fromShared != null && fromShared.trim().startsWith("[")) raw = fromShared;
                } catch (Exception ignored) {}
            }
            if (raw == null || !raw.trim().startsWith("[")) return;

            JSONArray arr = new JSONArray(raw);
            String tsUrl = "", tsName = "";
            String r5Url = "", r5Name = "";
            for (int i = 0; i < arr.length(); i++) {
                JSONObject s = arr.optJSONObject(i);
                if (s == null) continue;
                String nm = s.optString("name", "").trim();
                String ur = s.optString("url", "").trim();
                if (nm.isEmpty() || ur.isEmpty()) continue;
                if (tsUrl.isEmpty() && isMainTalksportMatch(nm, ur)) {
                    tsUrl = ur;
                    tsName = nm;
                }
                if (r5Url.isEmpty() && isMainRadio5LiveMatch(nm, ur)) {
                    r5Url = ur;
                    r5Name = nm;
                }
            }

            String targetUrl = onMainTalksport ? r5Url : tsUrl;
            String targetName = onMainTalksport ? r5Name : tsName;
            if (targetUrl.isEmpty()) return;

            setBgServiceRunning(true);
            PriorityRadioEngine.startStation(MainActivity.this, prefs, targetUrl, targetName,
                    () -> mainHandler.post(this::syncMediaNotificationNow), null);
            PriorityRadioEngine.notifyStationChanged(targetUrl, targetName, true, "bt_double_tap");
            syncMediaNotificationNow();
            announceRadioStationIfVoiceOn(targetName);
            Toast.makeText(this, "Radio: " + targetName, Toast.LENGTH_SHORT).show();
            if (webView != null) {
                String safeHud = JSONObject.quote("RADIO: " + targetName.toUpperCase(Locale.ROOT));
                webView.evaluateJavascript("try{if(typeof showDisplayHud==='function')showDisplayHud(" + safeHud + ",1400);}catch(e){}", null);
            }
        } catch (Exception ignored) {}
    }

    private void cycleSavedRadioStation(int delta) {
        try {
            String raw = prefs.getString("radio_stations_json", "[]");
            if (raw == null || !raw.trim().startsWith("[")) {
                Toast.makeText(this, "No radio stations saved yet", Toast.LENGTH_SHORT).show();
                return;
            }
            JSONArray arr = new JSONArray(raw);
            if (arr.length() == 0) {
                Toast.makeText(this, "No radio stations saved yet", Toast.LENGTH_SHORT).show();
                return;
            }
            String curUrl = PriorityRadioEngine.getActiveStationUrl();
            if (curUrl == null || curUrl.isEmpty()) {
                curUrl = prefs.getString("last_radio_url", "");
            }
            int curIdx = -1;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject s = arr.optJSONObject(i);
                if (s != null && curUrl.equalsIgnoreCase(s.optString("url", ""))) {
                    curIdx = i;
                    break;
                }
            }
            int nextIdx = curIdx < 0
                    ? 0
                    : ((curIdx + delta) % arr.length() + arr.length()) % arr.length();
            JSONObject target = arr.optJSONObject(nextIdx);
            if (target == null) return;
            String url = target.optString("url", "").trim();
            String name = target.optString("name", "RADIO").trim();
            if (url.isEmpty()) return;
            setBgServiceRunning(true);
            PriorityRadioEngine.startStation(MainActivity.this, prefs, url, name,
                    () -> mainHandler.post(this::syncMediaNotificationNow), null);
            PriorityRadioEngine.notifyStationChanged(url, name, true, "media_skip");
            syncMediaNotificationNow();
            announceRadioStationIfVoiceOn(name);
            Toast.makeText(this, "Radio: " + name, Toast.LENGTH_SHORT).show();
        } catch (Exception ignored) {}
    }

    private void executeMappedMediaAction(final String mapped) {
        if (mapped == null) return;
        switch (mapped) {
            case "radio_play_pause": {
                String curUrl = PriorityRadioEngine.getActiveStationUrl();
                if (curUrl != null && !curUrl.isEmpty()) {
                    PriorityRadioEngine.togglePause(prefs);
                    boolean playingNow = PriorityRadioEngine.isRadioPlaying();
                    PriorityRadioEngine.notifyStationChanged(curUrl, PriorityRadioEngine.getActiveStationName(), playingNow, "media_toggle");
                    syncMediaNotificationNow();
                } else {
                    String lastUrl = prefs.getString("last_radio_url", "").trim();
                    String lastName = prefs.getString("last_radio_name", "RADIO").trim();
                    if (!lastUrl.isEmpty()) {
                        setBgServiceRunning(true);
                        PriorityRadioEngine.startStation(MainActivity.this, prefs, lastUrl, lastName,
                                () -> mainHandler.post(this::syncMediaNotificationNow), null);
                        PriorityRadioEngine.notifyStationChanged(lastUrl, lastName, true, "media_play");
                        syncMediaNotificationNow();
                        announceRadioStationIfVoiceOn(lastName);
                        Toast.makeText(this, "Radio: " + lastName, Toast.LENGTH_SHORT).show();
                    } else {
                        cycleSavedRadioStation(0);
                    }
                }
                break;
            }
            case "toggle_scanner_audio": {
                final boolean nextScanner = !scannerAudioConnected;
                if (webView != null) {
                    webView.evaluateJavascript(
                            "try{" +
                            "var nxt=!(typeof isConnected!=='undefined'&&isConnected);" +
                            "window.__scannerMuted=!nxt;" +
                            "if(window.__setScannerAudioState)window.__setScannerAudioState(nxt);" +
                            "if(window.__syncPowerAndMuteUi)window.__syncPowerAndMuteUi();" +
                            "if(typeof showDisplayHud==='function')showDisplayHud('SCANNER AUDIO: '+(nxt?'ON':'OFF'),1400);" +
                            "}catch(e){}",
                            null
                    );
                }
                mainHandler.postDelayed(this::syncMediaNotificationNow, 250L);
                Toast.makeText(this, nextScanner ? "Scanner Audio: ON" : "Scanner Audio: OFF", Toast.LENGTH_SHORT).show();
                break;
            }
            case "next_station":
                cycleSavedRadioStation(1);
                break;
            case "prev_station":
                cycleSavedRadioStation(-1);
                break;
            case "toggle_duck": {
                boolean next = PriorityRadioEngine.toggleAutoDuck(prefs);
                if (webView != null) {
                    webView.evaluateJavascript(
                            "try{window.__simpleAutoDuckOn=" + next + ";" +
                            "if(window.__syncPowerAndMuteUi)window.__syncPowerAndMuteUi();" +
                            "if(typeof showDisplayHud==='function')showDisplayHud('RADIO AUTO-DUCK: '+(" + next + "?'ON':'OFF'),1500);}catch(e){}",
                            null
                    );
                }
                syncMediaNotificationNow();
                Toast.makeText(this, next ? "Radio Auto-Duck: ON" : "Radio Auto-Duck: OFF", Toast.LENGTH_SHORT).show();
                break;
            }
            case "scanner_hold":
                if (webView != null) {
                    webView.evaluateJavascript("try{if(typeof triggerScannerElement==='function')triggerScannerElement('LowerButton');if(typeof showDisplayHud==='function')showDisplayHud('BT: HOLD / RESUME',1200);}catch(e){}", null);
                }
                break;
            case "scanner_lo":
                if (webView != null) {
                    webView.evaluateJavascript("try{if(typeof triggerScannerElement==='function')triggerScannerElement('ScannerButton5');if(typeof showDisplayHud==='function')showDisplayHud('BT: LOCK OUT (L/O)',1200);}catch(e){}", null);
                }
                break;
            case "scanner_scan":
                if (webView != null) {
                    webView.evaluateJavascript("try{if(typeof triggerScannerElement==='function')triggerScannerElement('UpperButton');if(typeof showDisplayHud==='function')showDisplayHud('BT: SCAN',1200);}catch(e){}", null);
                }
                break;
            case "reconnect_audio":
                manualReconnectAudio();
                break;
            default:
                break;
        }
    }

    private void showBluetoothButtonConfigDialog() {
        final String[] actionIds = new String[]{
                "radio_play_pause",
                "toggle_scanner_audio",
                "reconnect_audio",
                "next_station",
                "prev_station",
                "toggle_duck",
                "scanner_hold",
                "scanner_lo",
                "scanner_scan"
        };
        final String[] actionLabels = new String[]{
                "Toggle Radio ON / OFF",
                "Toggle Scanner Audio ON / OFF",
                "Reconnect / Kick Audio",
                "Next Radio Station",
                "Previous Radio Station",
                "Toggle Radio Auto-Duck (ON/OFF)",
                "Scanner: Hold / Resume",
                "Scanner: Lock Out (L/O)",
                "Scanner: Scan"
        };

        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        ScrollView sv = new ScrollView(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(pad, pad, pad, pad);
        sv.addView(layout);

        TextView hint = new TextView(this);
        hint.setText("Huawei FreeBuds SE 2 (no Huawei app needed!):\nUse your default earbud Double-Tap 1x, 2x, or 3x in a row (within ~1.2s between double-taps).\n");
        hint.setTextSize(12f);
        layout.addView(hint);

        ArrayAdapter<String> adp = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, actionLabels);

        TextView l1 = new TextView(this); l1.setText("1x Double-Tap (Play/Pause):");
        layout.addView(l1);
        final Spinner spTap1 = new Spinner(this); spTap1.setAdapter(adp);
        layout.addView(spTap1);

        TextView l2 = new TextView(this); l2.setText("\n2x Double-Taps (back-to-back):");
        layout.addView(l2);
        final Spinner spTap2 = new Spinner(this); spTap2.setAdapter(adp);
        layout.addView(spTap2);

        TextView l3 = new TextView(this); l3.setText("\n3x Double-Taps (back-to-back):");
        layout.addView(l3);
        final Spinner spTap3 = new Spinner(this); spTap3.setAdapter(adp);
        layout.addView(spTap3);

        TextView l4 = new TextView(this); l4.setText("\nLock-Screen Next Button:");
        layout.addView(l4);
        final Spinner spNext = new Spinner(this); spNext.setAdapter(adp);
        layout.addView(spNext);

        TextView l5 = new TextView(this); l5.setText("\nLock-Screen Previous Button:");
        layout.addView(l5);
        final Spinner spPrev = new Spinner(this); spPrev.setAdapter(adp);
        layout.addView(spPrev);

        String cur1 = prefs.getString("bt_tap_1", "radio_play_pause");
        String cur2 = prefs.getString("bt_tap_2", "toggle_scanner_audio");
        String cur3 = prefs.getString("bt_tap_3", "reconnect_audio");
        String curNext = prefs.getString("bt_action_next", "next_station");
        String curPrev = prefs.getString("bt_action_prev", "prev_station");
        for (int i = 0; i < actionIds.length; i++) {
            if (actionIds[i].equals(cur1)) spTap1.setSelection(i);
            if (actionIds[i].equals(cur2)) spTap2.setSelection(i);
            if (actionIds[i].equals(cur3)) spTap3.setSelection(i);
            if (actionIds[i].equals(curNext)) spNext.setSelection(i);
            if (actionIds[i].equals(curPrev)) spPrev.setSelection(i);
        }

        new AlertDialog.Builder(this)
                .setTitle("Bluetooth Earbuds & Lock Screen")
                .setView(sv)
                .setPositiveButton("Save", (d, w) -> {
                    prefs.edit()
                            .putString("bt_tap_1", actionIds[Math.max(0, spTap1.getSelectedItemPosition())])
                            .putString("bt_tap_2", actionIds[Math.max(0, spTap2.getSelectedItemPosition())])
                            .putString("bt_tap_3", actionIds[Math.max(0, spTap3.getSelectedItemPosition())])
                            .putString("bt_action_next", actionIds[Math.max(0, spNext.getSelectedItemPosition())])
                            .putString("bt_action_prev", actionIds[Math.max(0, spPrev.getSelectedItemPosition())])
                            .apply();
                    Toast.makeText(MainActivity.this, "Earbud & Lock-Screen controls saved!", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void checkForApkUpdate() {
        Toast.makeText(this, "Checking GitHub Releases...", Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            String installedVer = "1.0.0";
            int installedBuild = 0;
            try {
                PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                if (pi != null && pi.versionName != null) {
                    installedVer = pi.versionName;
                    Matcher im = Pattern.compile("(\\d+)\\s*$").matcher(installedVer);
                    if (im.find()) installedBuild = Integer.parseInt(im.group(1));
                }
            } catch (Exception ignored) {}

            HttpURLConnection conn = null;
            try {
                URL apiUrl = new URL("https://api.github.com/repos/tfjackson2000-sudo/proscan-interface-apk/releases/tags/latest-apk");
                conn = (HttpURLConnection) apiUrl.openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(7000);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "ProScan-Interface-APK");
                int code = conn.getResponseCode();
                if (code != 200) {
                    final int fCode = code;
                    mainHandler.post(() -> Toast.makeText(MainActivity.this, "Update check failed (HTTP " + fCode + ")", Toast.LENGTH_LONG).show());
                    return;
                }
                BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();

                JSONObject rel = new JSONObject(sb.toString());
                String body = rel.optString("body", "");
                String remoteVer = "Latest";
                int remoteBuild = -1;
                Matcher rm = Pattern.compile("Version\\s+([0-9]+\\.[0-9]+\\.([0-9]+))").matcher(body);
                if (rm.find()) {
                    remoteVer = rm.group(1);
                    remoteBuild = Integer.parseInt(rm.group(2));
                }
                String downloadUrl = "https://github.com/tfjackson2000-sudo/proscan-interface-apk/releases/download/latest-apk/ProScan-Interface.apk";
                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.optJSONObject(i);
                        if (a != null) {
                            String aName = a.optString("name", "").toLowerCase(Locale.ROOT);
                            if (aName.equals("proscan-interface.apk")) {
                                String dl = a.optString("browser_download_url", "");
                                if (!dl.isEmpty()) {
                                    downloadUrl = dl;
                                    break;
                                }
                            }
                        }
                    }
                }
                final String fInstalled = installedVer;
                final String fRemote = remoteVer;
                final boolean hasNewer = (remoteBuild > 0 && remoteBuild > installedBuild);
                final String fUrl = downloadUrl;
                mainHandler.post(() -> {
                    AlertDialog.Builder dlg = new AlertDialog.Builder(MainActivity.this);
                    if (hasNewer) {
                        dlg.setTitle("Update Available: v" + fRemote)
                                .setMessage("A newer ProScan APK is ready.\n\nInstalled: v" + fInstalled + "\nLatest on GitHub: v" + fRemote + "\n\nTap Download & Install to update inside the app.")
                                .setPositiveButton("Download & Install", (d, w) -> downloadAndInstallApkInApp(fUrl, fRemote))
                                .setNegativeButton("Later", null);
                    } else {
                        dlg.setTitle("Up to Date (v" + fInstalled + ")")
                                .setMessage("You already have the latest release.\n\nInstalled: v" + fInstalled + "\nGitHub Release: v" + fRemote)
                                .setPositiveButton("OK", null)
                                .setNeutralButton("Re-download & Install", (d, w) -> downloadAndInstallApkInApp(fUrl, fRemote));
                    }
                    dlg.show();
                });
            } catch (Exception e) {
                mainHandler.post(() -> Toast.makeText(MainActivity.this, "Update check error: " + e.getMessage(), Toast.LENGTH_LONG).show());
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Exception ignored) {}
                }
            }
        });
    }

    private void downloadAndInstallApkInApp(final String downloadUrl, final String versionLabel) {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        int pad = (int) (18 * getResources().getDisplayMetrics().density);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad / 2);

        final TextView statusTv = new TextView(this);
        statusTv.setText("Connecting to GitHub...");
        statusTv.setTextSize(14f);
        box.addView(statusTv);

        final ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(0);
        bar.setIndeterminate(true);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        barLp.topMargin = (int) (12 * getResources().getDisplayMetrics().density);
        bar.setLayoutParams(barLp);
        box.addView(bar);

        final AlertDialog progDlg = new AlertDialog.Builder(this)
                .setTitle("Downloading ProScan" + (versionLabel != null && !versionLabel.isEmpty() ? (" v" + versionLabel) : ""))
                .setView(box)
                .setCancelable(false)
                .setNegativeButton("Cancel", (d, w) -> cancelled.set(true))
                .create();
        progDlg.show();

        new Thread(() -> {
            File tmpFile = new File(getCacheDir(), ApkUpdateProvider.APK_FILENAME + ".tmp");
            File finalFile = ApkUpdateProvider.getApkFile(MainActivity.this);
            HttpURLConnection conn = null;
            try {
                if (tmpFile.exists()) tmpFile.delete();
                String curUrl = downloadUrl;
                int code = -1;
                for (int hop = 0; hop < 6; hop++) {
                    if (cancelled.get()) return;
                    conn = (HttpURLConnection) new URL(curUrl).openConnection();
                    conn.setConnectTimeout(12000);
                    conn.setReadTimeout(20000);
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestProperty("User-Agent", "ProScan-Interface-APK");
                    code = conn.getResponseCode();
                    if (code == HttpURLConnection.HTTP_MOVED_PERM
                            || code == HttpURLConnection.HTTP_MOVED_TEMP
                            || code == HttpURLConnection.HTTP_SEE_OTHER
                            || code == 307 || code == 308) {
                        String loc = conn.getHeaderField("Location");
                        conn.disconnect();
                        conn = null;
                        if (loc == null || loc.trim().isEmpty()) break;
                        curUrl = new URL(new URL(curUrl), loc.trim()).toString();
                    } else {
                        break;
                    }
                }
                if (cancelled.get()) return;
                if (conn == null || code != HttpURLConnection.HTTP_OK) {
                    throw new Exception("HTTP " + code);
                }

                final long totalBytes = conn.getContentLengthLong();
                mainHandler.post(() -> {
                    bar.setIndeterminate(totalBytes <= 0);
                    statusTv.setText(totalBytes > 0
                            ? String.format(Locale.US, "0%% • 0.0 / %.1f MB", totalBytes / (1024.0 * 1024.0))
                            : "Downloading APK...");
                });

                byte[] buf = new byte[16384];
                long readBytes = 0L;
                long lastUiMs = 0L;
                byte[] header = new byte[4];
                int headerLen = 0;
                try (InputStream is = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(tmpFile)) {
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        if (cancelled.get()) {
                            return;
                        }
                        if (headerLen < 4) {
                            int copy = Math.min(4 - headerLen, n);
                            System.arraycopy(buf, 0, header, headerLen, copy);
                            headerLen += copy;
                        }
                        fos.write(buf, 0, n);
                        readBytes += n;
                        long now = System.currentTimeMillis();
                        if (now - lastUiMs >= 65L) {
                            lastUiMs = now;
                            final long curRead = readBytes;
                            mainHandler.post(() -> {
                                if (totalBytes > 0) {
                                    int pct = (int) Math.min(100L, (curRead * 100L) / totalBytes);
                                    bar.setIndeterminate(false);
                                    bar.setProgress(pct);
                                    statusTv.setText(String.format(Locale.US, "%d%% • %.2f / %.2f MB",
                                            pct, curRead / (1024.0 * 1024.0), totalBytes / (1024.0 * 1024.0)));
                                } else {
                                    statusTv.setText(String.format(Locale.US, "%.2f MB downloaded...", curRead / (1024.0 * 1024.0)));
                                }
                            });
                        }
                    }
                    fos.flush();
                }

                if (cancelled.get()) return;
                // Verify valid APK/ZIP magic bytes ("PK\x03\x04") and minimum size
                if (readBytes < 50_000L || headerLen < 4
                        || header[0] != 0x50 || header[1] != 0x4B || header[2] != 0x03 || header[3] != 0x04) {
                    throw new Exception("Downloaded file is not a valid APK");
                }
                if (finalFile.exists()) finalFile.delete();
                if (!tmpFile.renameTo(finalFile)) {
                    throw new Exception("Could not save APK file");
                }

                mainHandler.post(() -> {
                    bar.setIndeterminate(false);
                    bar.setProgress(100);
                    statusTv.setText("Download complete • Launching installer...");
                    try { progDlg.dismiss(); } catch (Exception ignored) {}
                    launchPendingApkInstaller();
                });
            } catch (Exception e) {
                if (tmpFile.exists()) tmpFile.delete();
                if (cancelled.get()) {
                    mainHandler.post(() -> Toast.makeText(MainActivity.this, "Update download cancelled", Toast.LENGTH_SHORT).show());
                    return;
                }
                final String errMsg = e.getMessage() != null ? e.getMessage() : "Download failed";
                mainHandler.post(() -> {
                    try { progDlg.dismiss(); } catch (Exception ignored) {}
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("Download Failed")
                            .setMessage("Could not download update in-app (" + errMsg + ").\n\nYou can retry or open the link in your browser.")
                            .setPositiveButton("Retry", (d, w) -> downloadAndInstallApkInApp(downloadUrl, versionLabel))
                            .setNeutralButton("Open in Browser", (d, w) -> {
                                try {
                                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl)));
                                } catch (Exception ignored) {}
                            })
                            .setNegativeButton("Cancel", null)
                            .show();
                });
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Exception ignored) {}
                }
                if (cancelled.get() && tmpFile.exists()) {
                    tmpFile.delete();
                }
            }
        }, "ProScanApkUpdater").start();
    }

    private void launchPendingApkInstaller() {
        File apkFile = ApkUpdateProvider.getApkFile(this);
        if (!apkFile.exists() || apkFile.length() < 50_000L) {
            Toast.makeText(this, "Downloaded APK not found", Toast.LENGTH_SHORT).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            pendingApkInstallAfterPerm = true;
            new AlertDialog.Builder(this)
                    .setTitle("Allow App Installs")
                    .setMessage("To install updates directly inside ProScan, enable \"Allow from this source\" on the next screen, then press Back.")
                    .setPositiveButton("Open Settings", (d, w) -> {
                        try {
                            Intent permIntent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + getPackageName()));
                            startActivity(permIntent);
                        } catch (Exception e) {
                            pendingApkInstallAfterPerm = false;
                            Toast.makeText(MainActivity.this, "Could not open install settings", Toast.LENGTH_SHORT).show();
                        }
                    })
                    .setNegativeButton("Cancel", (d, w) -> pendingApkInstallAfterPerm = false)
                    .show();
            return;
        }
        pendingApkInstallAfterPerm = false;
        try {
            Uri apkUri = ApkUpdateProvider.getApkUri();
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(apkUri, "application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(install);
        } catch (Exception e) {
            Toast.makeText(this, "Could not launch installer: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void setBgServiceRunning(boolean enable) {
        bgAudioModeEnabled = enable;
        Intent svc = new Intent(this, AudioKeepAliveService.class);
        try {
            if (enable || scannerAudioConnected || PriorityRadioEngine.isRadioPlaying() || globalAppMuted || scannerMutedFromBt) {
                acquireScannerWakeAndWifiLocks();
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
                else startService(svc);
                mainHandler.postDelayed(this::syncMediaNotificationNow, 250L);
            } else {
                releaseScannerWakeAndWifiLocks();
                stopService(svc);
            }
        } catch (Exception ignored) {}
    }

    private void saveBackupJsonToDownloads(String webStorageJson, boolean showToast) {
        try {
            JSONObject root = new JSONObject();
            root.put("local_url", prefs.getString("local_url", ""));
            root.put("tailscale_url", prefs.getString("tailscale_url", ""));
            root.put("proscan_login_password", prefs.getString("proscan_login_password", ""));
            root.put("alexa_lamp_off_url", prefs.getString("alexa_lamp_off_url", ""));
            root.put("alexa_lamp_on_url", prefs.getString("alexa_lamp_on_url", ""));
            root.put("wake_lock_on", prefs.getBoolean("wake_lock_on", true));
            root.put("simple_auto_duck_on", prefs.getBoolean("simple_auto_duck_on", true));
            root.put("radio_independent_vol_pct", prefs.getInt("radio_independent_vol_pct", 50));
            root.put("clarity_filter_on", prefs.getBoolean("clarity_filter_on", false));
            root.put("voice_readout_on", prefs.getBoolean("voice_readout_on", false));
            root.put("sig_meter_style", prefs.getInt("sig_meter_style", 0));
            root.put("scanner_lite_on", prefs.getBoolean("scanner_lite_on", false));
            int dspModePref = prefs.contains("scanner_dsp_mode")
                    ? Math.max(0, Math.min(5, prefs.getInt("scanner_dsp_mode", 1)))
                    : (prefs.getBoolean("scanner_dsp_on", true) ? 1 : 0);
            root.put("scanner_dsp_on", dspModePref > 0);
            root.put("scanner_dsp_mode", dspModePref);
            int arcDeckPref = prefs.getInt("archive_deck_idx", 0);
            int radDeckPref = prefs.getInt("radio_deck_idx", arcDeckPref);
            root.put("archive_deck_idx", arcDeckPref);
            root.put("radio_deck_idx", radDeckPref);
            root.put("bt_tap_1", prefs.getString("bt_tap_1", "radio_play_pause"));
            root.put("bt_tap_2", prefs.getString("bt_tap_2", "toggle_scanner_audio"));
            root.put("bt_tap_3", prefs.getString("bt_tap_3", "reconnect_audio"));
            root.put("bt_action_next", prefs.getString("bt_action_next", "next_station"));
            root.put("bt_action_prev", prefs.getString("bt_action_prev", "prev_station"));
            root.put("tts_voice_name", prefs.getString("tts_voice_name", ""));
            root.put("tts_speech_rate", (double) prefs.getFloat("tts_speech_rate", 1.0f));
            root.put("tts_volume_pct", Math.max(10, Math.min(100, prefs.getInt("tts_volume_pct", 55))));
            root.put("nr_strength_pct", Math.max(0, Math.min(100, prefs.getInt("nr_strength_pct", 55))));
            root.put("dsp_eq_pct", Math.max(0, Math.min(100, prefs.getInt("dsp_eq_pct", 75))));
            root.put("dsp_eq_banks_csv", prefs.getString("dsp_eq_banks_csv", DEFAULT_DSP_EQ_BANKS_CSV));
            root.put("dsp_nr_banks_csv", prefs.getString("dsp_nr_banks_csv", DEFAULT_DSP_NR_BANKS_CSV));
            root.put("last_skin_id", prefs.getString("last_skin_id", ""));
            root.put("last_radio_name", prefs.getString("last_radio_name", ""));
            root.put("last_radio_url", prefs.getString("last_radio_url", ""));

            JSONObject ws = (webStorageJson != null && !webStorageJson.trim().isEmpty())
                    ? new JSONObject(webStorageJson) : new JSONObject();
            String bankProfilesJson = prefs.getString("bank_profiles_json", "");
            if (!bankProfilesJson.isEmpty()) {
                root.put("bank_profiles_json", bankProfilesJson);
                ws.put("proscan_bank_profiles_v1", bankProfilesJson);
            } else if (ws.has("proscan_bank_profiles_v1")) {
                String wsBp = ws.optString("proscan_bank_profiles_v1", "");
                if (!wsBp.isEmpty()) root.put("bank_profiles_json", wsBp);
            }
            String rad = prefs.getString("radio_stations_json", "");
            if (!rad.isEmpty() && !ws.has("proscan_radio_stations_v3")) {
                ws.put("proscan_radio_stations_v3", rad);
            }
            String routinesJson = prefs.getString("radio_routines_json", "");
            if (!routinesJson.isEmpty()) {
                root.put("radio_routines_json", routinesJson);
                ws.put("proscan_radio_routines_v1", routinesJson);
            }
            String nativePresets = prefs.getString("saved_presets_json", "");
            long nativePresetsTs = prefs.getLong("saved_presets_ts", 0L);
            String incomingPresets = ws.optString("proscan_theme_presets_v1", "");
            long incomingPresetsTs = 0L;
            try { incomingPresetsTs = Long.parseLong(ws.optString("proscan_presets_ts_v1", "0")); } catch (Exception ignored) {}
            if (!incomingPresets.isEmpty() && !"{}".equals(incomingPresets.trim())
                    && (incomingPresetsTs >= nativePresetsTs || nativePresets.isEmpty() || "{}".equals(nativePresets.trim()))) {
                nativePresets = incomingPresets;
                nativePresetsTs = incomingPresetsTs > 0L ? incomingPresetsTs : System.currentTimeMillis();
            }
            if (!nativePresets.isEmpty() && !"{}".equals(nativePresets.trim())) {
                ws.put("proscan_theme_presets_v1", nativePresets);
                ws.put("proscan_presets_ts_v1", String.valueOf(nativePresetsTs));
                root.put("saved_presets_json", nativePresets);
                root.put("saved_presets_ts", nativePresetsTs);
            }
            ws.put("proscan_voice_readout_v1", String.valueOf(prefs.getBoolean("voice_readout_on", false)));
            ws.put("proscan_sig_meter_style_v1", String.valueOf(prefs.getInt("sig_meter_style", 0)));
            ws.put("proscan_scanner_lite_v1", String.valueOf(prefs.getBoolean("scanner_lite_on", false)));
            int dspModeWs = prefs.contains("scanner_dsp_mode")
                    ? Math.max(0, Math.min(5, prefs.getInt("scanner_dsp_mode", 1)))
                    : (prefs.getBoolean("scanner_dsp_on", true) ? 1 : 0);
            ws.put("proscan_scanner_dsp_v1", String.valueOf(dspModeWs > 0));
            ws.put("proscan_scanner_dsp_mode_v1", String.valueOf(dspModeWs));
            ws.put("proscan_nr_strength_pct_v1", String.valueOf(Math.max(0, Math.min(100, prefs.getInt("nr_strength_pct", 55)))));
            ws.put("proscan_dsp_eq_pct_v1", String.valueOf(Math.max(0, Math.min(100, prefs.getInt("dsp_eq_pct", 75)))));
            ws.put("proscan_dsp_eq_banks_v1", prefs.getString("dsp_eq_banks_csv", DEFAULT_DSP_EQ_BANKS_CSV));
            ws.put("proscan_dsp_nr_banks_v1", prefs.getString("dsp_nr_banks_csv", DEFAULT_DSP_NR_BANKS_CSV));
            ws.put("proscan_deck_idx", String.valueOf(arcDeckPref));
            ws.put("proscan_archive_deck_idx", String.valueOf(arcDeckPref));
            ws.put("proscan_radio_deck_idx", String.valueOf(radDeckPref));
            root.put("web_storage", ws);
            byte[] bytes = root.toString(2).getBytes(StandardCharsets.UTF_8);

            SharedPreferences.Editor saveEd = prefs.edit()
                    .putString("shared_web_storage", ws.toString())
                    .putString("last_backup_json", root.toString());
            if (!nativePresets.isEmpty() && !"{}".equals(nativePresets.trim())) {
                saveEd.putString("saved_presets_json", nativePresets);
                saveEd.putLong("saved_presets_ts", nativePresetsTs);
            }
            saveEd.apply();

            boolean written = false;
            if (Build.VERSION.SDK_INT >= 29) {
                Uri collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
                try {
                    Cursor c = getContentResolver().query(
                            collection,
                            new String[]{MediaStore.MediaColumns._ID},
                            MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?",
                            new String[]{"proscan_presets_backup%"},
                            null
                    );
                    if (c != null) {
                        while (c.moveToNext()) {
                            long id = c.getLong(0);
                            Uri delUri = ContentUris.withAppendedId(collection, id);
                            try { getContentResolver().delete(delUri, null, null); } catch (Exception ignored) {}
                        }
                        c.close();
                    }
                } catch (Exception ignored) {}

                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, "proscan_presets_backup.json");
                values.put(MediaStore.MediaColumns.MIME_TYPE, "application/json");
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                values.put(MediaStore.MediaColumns.IS_PENDING, 1);

                Uri uri = getContentResolver().insert(collection, values);
                if (uri != null) {
                    OutputStream os = getContentResolver().openOutputStream(uri, "w");
                    if (os != null) {
                        os.write(bytes);
                        os.close();
                        written = true;
                    }
                    values.clear();
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    getContentResolver().update(uri, values, null, null);
                }
            }

            if (!written) {
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                if (!dir.exists()) dir.mkdirs();
                File file = new File(dir, "proscan_presets_backup.json");
                if (file.exists()) file.delete();
                FileOutputStream fos = new FileOutputStream(file);
                fos.write(bytes);
                fos.close();
            }

            if (showToast) {
                Toast.makeText(this, "Saved IPs, Password, Lamp & Presets to Downloads/proscan_presets_backup.json", Toast.LENGTH_SHORT).show();
            }
        } catch (Exception e) {
            if (showToast) {
                Toast.makeText(this, "Backup error: " + e.getMessage(), Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void restoreFromJsonString(String jsonStr) {
        try {
            JSONObject root = new JSONObject(jsonStr);
            String loc = root.optString("local_url", "");
            String ts = root.optString("tailscale_url", "");
            String lampOff = root.optString("alexa_lamp_off_url", "");
            String lampOn = root.optString("alexa_lamp_on_url", "");
            JSONObject webStorage = root.optJSONObject("web_storage");

            SharedPreferences.Editor ed = prefs.edit();
            if (!loc.isEmpty() || !ts.isEmpty()) {
                ed.putString("local_url", loc).putString("tailscale_url", ts);
            }
            if (root.has("alexa_lamp_off_url") || root.has("alexa_lamp_on_url")) {
                ed.putString("alexa_lamp_off_url", lampOff).putString("alexa_lamp_on_url", lampOn);
            }
            if (root.has("proscan_login_password")) {
                ed.putString("proscan_login_password", root.optString("proscan_login_password", ""));
            }
            if (root.has("wake_lock_on")) {
                userWakeLockEnabled = isTelevisionDevice() || root.optBoolean("wake_lock_on", true);
                ed.putBoolean("wake_lock_on", userWakeLockEnabled);
                if (userWakeLockEnabled) {
                    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    if (webView != null) webView.setKeepScreenOn(true);
                } else {
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    if (webView != null) webView.setKeepScreenOn(false);
                }
            }
            if (root.has("simple_auto_duck_on")) {
                ed.putBoolean("simple_auto_duck_on", root.optBoolean("simple_auto_duck_on", true));
            }
            if (root.has("radio_independent_vol_pct")) {
                int rVol = Math.max(0, Math.min(100, root.optInt("radio_independent_vol_pct", 50)));
                ed.putInt("radio_independent_vol_pct", rVol);
                PriorityRadioEngine.setRadioVolumePct(prefs, rVol);
            }
            if (root.has("clarity_filter_on")) {
                ed.putBoolean("clarity_filter_on", root.optBoolean("clarity_filter_on", false));
            }
            if (root.has("voice_readout_on")) {
                ed.putBoolean("voice_readout_on", root.optBoolean("voice_readout_on", false));
            } else if (webStorage != null && webStorage.has("proscan_voice_readout_v1")) {
                ed.putBoolean("voice_readout_on", "true".equals(webStorage.optString("proscan_voice_readout_v1", "false")));
            }
            if (root.has("sig_meter_style")) {
                ed.putInt("sig_meter_style", root.optInt("sig_meter_style", 0));
            } else if (webStorage != null && webStorage.has("proscan_sig_meter_style_v1")) {
                try { ed.putInt("sig_meter_style", Integer.parseInt(webStorage.optString("proscan_sig_meter_style_v1", "0"))); } catch (Exception ignored) {}
            }
            if (root.has("scanner_lite_on")) {
                ed.putBoolean("scanner_lite_on", root.optBoolean("scanner_lite_on", false));
            } else if (webStorage != null && webStorage.has("proscan_scanner_lite_v1")) {
                ed.putBoolean("scanner_lite_on", "true".equals(webStorage.optString("proscan_scanner_lite_v1", "false")));
            }
            if (root.has("scanner_dsp_mode")) {
                int dm = Math.max(0, Math.min(5, root.optInt("scanner_dsp_mode", 1)));
                ed.putInt("scanner_dsp_mode", dm);
                ed.putBoolean("scanner_dsp_on", dm > 0);
            } else if (webStorage != null && webStorage.has("proscan_scanner_dsp_mode_v1")) {
                try {
                    int dm = Math.max(0, Math.min(5, Integer.parseInt(webStorage.optString("proscan_scanner_dsp_mode_v1", "1"))));
                    ed.putInt("scanner_dsp_mode", dm);
                    ed.putBoolean("scanner_dsp_on", dm > 0);
                } catch (Exception ignored) {}
            } else if (root.has("scanner_dsp_on")) {
                boolean dOn = root.optBoolean("scanner_dsp_on", true);
                ed.putBoolean("scanner_dsp_on", dOn);
                ed.putInt("scanner_dsp_mode", dOn ? 1 : 0);
            } else if (webStorage != null && webStorage.has("proscan_scanner_dsp_v1")) {
                boolean dOn = !"false".equals(webStorage.optString("proscan_scanner_dsp_v1", "true"));
                ed.putBoolean("scanner_dsp_on", dOn);
                ed.putInt("scanner_dsp_mode", dOn ? 1 : 0);
            }
            if (root.has("archive_deck_idx")) {
                ed.putInt("archive_deck_idx", root.optInt("archive_deck_idx", 0));
            } else if (webStorage != null && webStorage.has("proscan_archive_deck_idx")) {
                try { ed.putInt("archive_deck_idx", Integer.parseInt(webStorage.optString("proscan_archive_deck_idx", "0"))); } catch (Exception ignored) {}
            } else if (webStorage != null && webStorage.has("proscan_deck_idx")) {
                try { ed.putInt("archive_deck_idx", Integer.parseInt(webStorage.optString("proscan_deck_idx", "0"))); } catch (Exception ignored) {}
            }
            if (root.has("radio_deck_idx")) {
                ed.putInt("radio_deck_idx", root.optInt("radio_deck_idx", 0));
            } else if (webStorage != null && webStorage.has("proscan_radio_deck_idx")) {
                try { ed.putInt("radio_deck_idx", Integer.parseInt(webStorage.optString("proscan_radio_deck_idx", "0"))); } catch (Exception ignored) {}
            } else if (root.has("archive_deck_idx")) {
                ed.putInt("radio_deck_idx", root.optInt("archive_deck_idx", 0));
            }
            if (root.has("bt_tap_1")) ed.putString("bt_tap_1", root.optString("bt_tap_1", "radio_play_pause"));
            if (root.has("bt_tap_2")) ed.putString("bt_tap_2", root.optString("bt_tap_2", "toggle_scanner_audio"));
            if (root.has("bt_tap_3")) ed.putString("bt_tap_3", root.optString("bt_tap_3", "reconnect_audio"));
            if (root.has("bt_action_next")) ed.putString("bt_action_next", root.optString("bt_action_next", "next_station"));
            if (root.has("bt_action_prev")) ed.putString("bt_action_prev", root.optString("bt_action_prev", "prev_station"));
            if (root.has("tts_voice_name")) ed.putString("tts_voice_name", root.optString("tts_voice_name", ""));
            if (root.has("tts_speech_rate")) ed.putFloat("tts_speech_rate", (float) root.optDouble("tts_speech_rate", 1.0));
            if (root.has("tts_volume_pct")) ed.putInt("tts_volume_pct", Math.max(10, Math.min(100, root.optInt("tts_volume_pct", 55))));
            if (root.has("nr_strength_pct")) {
                ed.putInt("nr_strength_pct", Math.max(0, Math.min(100, root.optInt("nr_strength_pct", 55))));
            } else if (webStorage != null && webStorage.has("proscan_nr_strength_pct_v1")) {
                try { ed.putInt("nr_strength_pct", Math.max(0, Math.min(100, Integer.parseInt(webStorage.optString("proscan_nr_strength_pct_v1", "55"))))); } catch (Exception ignored) {}
            }
            if (root.has("dsp_eq_pct")) {
                ed.putInt("dsp_eq_pct", Math.max(0, Math.min(100, root.optInt("dsp_eq_pct", 75))));
            } else if (webStorage != null && webStorage.has("proscan_dsp_eq_pct_v1")) {
                try { ed.putInt("dsp_eq_pct", Math.max(0, Math.min(100, Integer.parseInt(webStorage.optString("proscan_dsp_eq_pct_v1", "75"))))); } catch (Exception ignored) {}
            }
            if (root.has("dsp_eq_banks_csv")) {
                ed.putString("dsp_eq_banks_csv", root.optString("dsp_eq_banks_csv", DEFAULT_DSP_EQ_BANKS_CSV));
            } else if (webStorage != null && webStorage.has("proscan_dsp_eq_banks_v1")) {
                ed.putString("dsp_eq_banks_csv", webStorage.optString("proscan_dsp_eq_banks_v1", DEFAULT_DSP_EQ_BANKS_CSV));
            }
            if (root.has("dsp_nr_banks_csv")) {
                ed.putString("dsp_nr_banks_csv", root.optString("dsp_nr_banks_csv", DEFAULT_DSP_NR_BANKS_CSV));
            } else if (webStorage != null && webStorage.has("proscan_dsp_nr_banks_v1")) {
                ed.putString("dsp_nr_banks_csv", webStorage.optString("proscan_dsp_nr_banks_v1", DEFAULT_DSP_NR_BANKS_CSV));
            }
            if (root.has("last_skin_id")) {
                String sk = root.optString("last_skin_id", "");
                if (!sk.isEmpty()) ed.putString("last_skin_id", sk);
            }
            if (root.has("last_radio_name")) ed.putString("last_radio_name", root.optString("last_radio_name", ""));
            if (root.has("last_radio_url")) ed.putString("last_radio_url", root.optString("last_radio_url", ""));
            String restoredBankProfiles = root.optString("bank_profiles_json", "");
            if (restoredBankProfiles.isEmpty() && webStorage != null) {
                restoredBankProfiles = webStorage.optString("proscan_bank_profiles_v1", "");
            }
            if (!restoredBankProfiles.isEmpty()) {
                ed.putString("bank_profiles_json", restoredBankProfiles);
                if (webStorage != null) webStorage.put("proscan_bank_profiles_v1", restoredBankProfiles);
            }
            String restoredPresets = root.optString("saved_presets_json", "");
            if ((restoredPresets.isEmpty() || "{}".equals(restoredPresets.trim())) && webStorage != null) {
                restoredPresets = webStorage.optString("proscan_theme_presets_v1", "");
            }
            if (!restoredPresets.isEmpty() && !"{}".equals(restoredPresets.trim())) {
                long restoreTs = System.currentTimeMillis();
                ed.putString("saved_presets_json", restoredPresets);
                ed.putLong("saved_presets_ts", restoreTs);
                if (webStorage != null) {
                    webStorage.put("proscan_theme_presets_v1", restoredPresets);
                    webStorage.put("proscan_presets_ts_v1", String.valueOf(restoreTs));
                }
            }
            if (webStorage != null) {
                if (webStorage.has("proscan_radio_stations_v3")) {
                    ed.putString("radio_stations_json", webStorage.optString("proscan_radio_stations_v3", ""));
                }
                if (root.has("radio_routines_json")) {
                    ed.putString("radio_routines_json", root.optString("radio_routines_json", "[]"));
                } else if (webStorage.has("proscan_radio_routines_v1")) {
                    ed.putString("radio_routines_json", webStorage.optString("proscan_radio_routines_v1", "[]"));
                }
                ed.putString("shared_web_storage", webStorage.toString()).putString("last_backup_json", root.toString());
            } else if (root.has("radio_routines_json")) {
                ed.putString("radio_routines_json", root.optString("radio_routines_json", "[]"));
            }
            ed.putBoolean("pending_backup_restore", true);
            ed.apply();
            applySavedTtsVoiceToEngine(tts, prefs);
            PlayerActivity.refreshTtsVoiceFromPrefsStatic();
            if (!restoredBankProfiles.isEmpty()) {
                syncBankProfilesToWebView(restoredBankProfiles);
            }

            Toast.makeText(this, "All Settings, Presets, Lamp & IPs Restored! Loading...", Toast.LENGTH_SHORT).show();
            String activeLoc = prefs.getString("local_url", "");
            String activeTs = prefs.getString("tailscale_url", "");
            if (!activeLoc.isEmpty() || !activeTs.isEmpty()) {
                connectSmart(activeLoc, activeTs);
            }
        } catch (Exception e) {
            Toast.makeText(this, "Invalid backup JSON file", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_LOAD_JSON && resultCode == RESULT_OK && data != null && data.getData() != null) {
            try {
                InputStream is = getContentResolver().openInputStream(data.getData());
                if (is != null) {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) sb.append(line);
                    reader.close();
                    restoreFromJsonString(sb.toString());
                }
            } catch (Exception e) {
                Toast.makeText(this, "Failed to read backup file", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void openPlayerActivityMode(final String mode) {
        mainHandler.post(() -> {
            String base = activeServerUrl;
            if (base == null || base.isEmpty()) base = webView != null ? webView.getUrl() : "";
            if ((base == null || base.isEmpty()) && prefs != null) {
                base = prefs.getString("local_url", "");
                if (base == null || base.isEmpty()) base = prefs.getString("tailscale_url", "");
            }
            Intent i = new Intent(MainActivity.this, PlayerActivity.class);
            i.putExtra("server_url", base != null ? base : "");
            i.putExtra("start_mode", mode);
            startActivity(i);
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
        });
    }

    public class WebAppBridge {
        @JavascriptInterface
        public String getBatteryStatus() {
            return getNativeBatteryStatus();
        }

        @JavascriptInterface
        public String getConnectionMode() {
            return getConnectionModeLabel();
        }

        @JavascriptInterface
        public boolean isTranscriberOnline() {
            return transcriberOnline;
        }

        @JavascriptInterface
        public void requestConnectionHealthCheck() {
            checkConnectionHealthAsync(false);
        }

        @JavascriptInterface
        public void reconnectAudioNow() {
            manualReconnectAudio();
        }

        @JavascriptInterface
        public void openBluetoothControls() {
            mainHandler.post(() -> showBluetoothButtonConfigDialog());
        }

        @JavascriptInterface
        public void checkAppUpdate() {
            mainHandler.post(() -> checkForApkUpdate());
        }

        @JavascriptInterface
        public void requestNativeLogPoll() {
            pollHistoryLogNatively();
        }

        @JavascriptInterface
        public void requestFreshNativeLogPoll() {
            lastFastHistoryEtag = "";
            lastNativeLogPollMs = 0L;
            pollHistoryLogNatively();
        }

        @JavascriptInterface
        public void triggerBedroomLamp(final boolean turnOn) {
            mainHandler.post(() -> triggerAlexaWebhook(turnOn));
        }

        @JavascriptInterface
        public void openLampSetup() {
            mainHandler.post(() -> showAlexaLampSetupDialog());
        }

        @JavascriptInterface
        public void openAppSettings() {
            mainHandler.post(() -> showSetupDialog(false));
        }

        @JavascriptInterface
        public void setKeepScreenOn(final boolean keepOn) {
            mainHandler.post(() -> {
                userWakeLockEnabled = keepOn;
                prefs.edit().putBoolean("wake_lock_on", keepOn).apply();
                if (keepOn) {
                    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    webView.setKeepScreenOn(true);
                    Toast.makeText(MainActivity.this, "Screen Wake: ON (All Modes)", Toast.LENGTH_SHORT).show();
                } else {
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    webView.setKeepScreenOn(false);
                    Toast.makeText(MainActivity.this, "Screen Wake: OFF", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void setScannerAudioConnected(final boolean connected) {
            sScannerSoundOn = connected;
            if (connected) {
                sScannerPowerOn = true;
                ProScanAutoMediaService.stopHeadlessScannerAudioIfMainActive();
            }
            if (!connected) {
                PriorityRadioEngine.onScannerRxStateChanged(prefs, false, false);
            }
            mainHandler.post(() -> {
                scannerAudioConnected = connected;
                setBgServiceRunning(connected || bgAudioModeEnabled);
            });
        }

        @JavascriptInterface
        public void syncScannerState(final boolean powerOn, final boolean soundOn) {
            sScannerPowerOn = powerOn;
            sScannerSoundOn = soundOn;
            if (soundOn) {
                ProScanAutoMediaService.stopHeadlessScannerAudioIfMainActive();
            }
            if (powerOn && !phoneLaunchAllApplied && !exitingAppNow && !isTelevisionDevice()) {
                phoneLaunchAllApplied = true;
                mainHandler.postDelayed(() -> {
                    if (exitingAppNow || !sScannerPowerOn || isTelevisionDevice()) return;
                    String[] allProf = ProScanAutoMediaService.findAllBanksProfileStatic(prefs);
                    applyBankProfileInWebView(MainActivity.this, allProf[1], allProf[0]);
                }, 1200L);
            }
        }

        @JavascriptInterface
        public void setBackgroundAudioMode(final boolean enabled) {
            mainHandler.post(() -> {
                setBgServiceRunning(enabled);
            });
        }

        @JavascriptInterface
        public boolean isAutoDuckOn() {
            return PriorityRadioEngine.isAutoDuckEnabled(prefs);
        }

        @JavascriptInterface
        public boolean toggleSimpleAutoDuck() {
            final boolean nextState = PriorityRadioEngine.toggleAutoDuck(prefs);
            mainHandler.post(() -> {
                syncMediaNotificationNow();
                Toast.makeText(MainActivity.this,
                        nextState ? "Radio Auto-Duck: ON (Mutes on Scanner Hit)" : "Radio Auto-Duck: OFF",
                        Toast.LENGTH_SHORT).show();
            });
            return nextState;
        }

        @JavascriptInterface
        public void notifyScannerRx(final boolean rxActive, final boolean voiceReadoutEnabled) {
            notifyScannerRxWithDuration(rxActive, voiceReadoutEnabled, 1500);
        }

        @JavascriptInterface
        public void notifyScannerRxWithDuration(final boolean rxActive, final boolean voiceReadoutEnabled, final int rxDurationMs) {
            PriorityRadioEngine.onScannerRxStateChanged(prefs, rxActive, voiceReadoutEnabled, rxDurationMs);
            if (rxActive) {
                mainHandler.post(() -> {
                    stopPostRxPollLoop();
                    try {
                        if (tts != null && tts.isSpeaking()) {
                            tts.stop();
                        }
                    } catch (Exception ignored) {}
                    stopServerTtsPlayer();
                });
            } else {
                lastRxEndedMs = System.currentTimeMillis();
                final long pollWindowMs = voiceReadoutEnabled
                        ? ((rxDurationMs > 0 && rxDurationMs < 500) ? 2000L : 5600L)
                        : 2600L;
                mainHandler.post(() -> startPostRxPollLoop(pollWindowMs));
            }
        }

        @JavascriptInterface
        public void cancelPendingRadioTts() {
            mainHandler.post(() -> {
                stopPostRxPollLoop();
                PriorityRadioEngine.cancelPendingTtsWait(prefs);
            });
        }

        @JavascriptInterface
        public boolean isRadioPlayingWithAutoDuck() {
            return PriorityRadioEngine.isRadioPlayingWithAutoDuck(prefs);
        }

        @JavascriptInterface
        public void speakChannel(final String text) {
            if (text == null || text.trim().isEmpty()) return;
            mainHandler.post(() -> {
                final String cleanText = text.trim();
                final boolean isToggleConfirm = cleanText.equalsIgnoreCase("Voice readout on");

                if (!isToggleConfirm && PriorityRadioEngine.isScannerCurrentlyReceiving()) {
                    return;
                }

                // Strict No-Late-Re-Duck rule: once radio has resumed, never duck it again for a late log hit
                if (!isToggleConfirm
                        && PriorityRadioEngine.isRadioPlayingWithAutoDuck(prefs)
                        && !PriorityRadioEngine.canSpeakForActiveSession()) {
                    return;
                }

                long now = System.currentTimeMillis();
                if (!isToggleConfirm
                        && cleanText.equalsIgnoreCase(lastSpokenText)
                        && (now - lastSpokenTimestamp < 1200L)) {
                    if (tts == null || !tts.isSpeaking()) {
                        PriorityRadioEngine.cancelPendingTtsWait(prefs);
                    }
                    return;
                }
                lastSpokenText = cleanText;
                lastSpokenTimestamp = now;
                stopPostRxPollLoop();

                PriorityRadioEngine.onTtsSpeechStateChanged(prefs, true);

                if (ttsInitFailed) {
                    speakViaServerTtsFallback(cleanText, isToggleConfirm);
                    return;
                }
                if (tts == null || !ttsReady) {
                    initTTS();
                    mainHandler.postDelayed(() -> speakDirect(cleanText, isToggleConfirm), 900);
                    return;
                }
                speakDirect(cleanText, isToggleConfirm);
            });
        }

        private void speakDirect(String cleanText, boolean isToggleConfirm) {
            if (!isToggleConfirm && PriorityRadioEngine.isScannerCurrentlyReceiving()) {
                PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
                return;
            }
            if (ttsInitFailed || tts == null || !ttsReady) {
                speakViaServerTtsFallback(cleanText, isToggleConfirm);
                return;
            }
            stopServerTtsPlayer();
            int result = TextToSpeech.ERROR;
            final String uttId = "proscan_tts_" + System.currentTimeMillis();
            activeTtsUtteranceId = uttId;
            activeTtsFallbackText = cleanText;
            activeTtsFallbackToggle = isToggleConfirm;
            try {
                if (Build.VERSION.SDK_INT >= 21) {
                    Bundle params = new Bundle();
                    params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, getSavedTtsVolume(prefs));
                    params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC);
                    result = tts.speak(cleanText, TextToSpeech.QUEUE_FLUSH, params, uttId);
                } else {
                    result = tts.speak(cleanText, TextToSpeech.QUEUE_FLUSH, null);
                }
            } catch (Exception e) {
                result = TextToSpeech.ERROR;
            }

            mainHandler.postDelayed(() -> {
                if (uttId.equals(activeTtsUtteranceId) && (tts == null || !tts.isSpeaking())) {
                    PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false);
                }
            }, 4200);

            if (result != TextToSpeech.SUCCESS) {
                speakViaServerTtsFallback(cleanText, isToggleConfirm);
            }
        }

        @JavascriptInterface
        public void setVoiceReadoutPref(final boolean enabled) {
            prefs.edit().putBoolean("voice_readout_on", enabled).apply();
        }

        @JavascriptInterface
        public void setSigMeterStylePref(final int style) {
            prefs.edit().putInt("sig_meter_style", ((style % 5) + 5) % 5).apply();
        }

        @JavascriptInterface
        public void setScannerLitePref(final boolean enabled) {
            prefs.edit().putBoolean("scanner_lite_on", enabled).apply();
        }

        @JavascriptInterface
        public void setScannerDspPref(final boolean enabled) {
            prefs.edit().putBoolean("scanner_dsp_on", enabled).putInt("scanner_dsp_mode", enabled ? 1 : 0).apply();
        }

        @JavascriptInterface
        public void setScannerDspModePref(final int mode) {
            final int clamped = Math.max(0, Math.min(5, mode));
            SharedPreferences.Editor ed = prefs.edit().putInt("scanner_dsp_mode", clamped).putBoolean("scanner_dsp_on", clamped > 0);
            int nrLvl = clamped >> 1;
            if (nrLvl > 0 && prefs.getInt("nr_strength_pct", 55) == 0) {
                ed.putInt("nr_strength_pct", nrLvl == 2 ? 100 : 55);
            }
            ed.apply();
            mainHandler.post(() -> saveBackupJsonToDownloads(prefs.getString("shared_web_storage", "{}"), false));
        }

        @JavascriptInterface
        public void setScannerAudioSlidersPref(final int eqPct, final int nrPct, final String nrBanksCsv, final String eqBanksCsv) {
            final int cEq = Math.max(0, Math.min(100, eqPct));
            final int cNr = Math.max(0, Math.min(100, nrPct));
            final String safeNrBanks = (nrBanksCsv != null) ? nrBanksCsv.trim() : DEFAULT_DSP_NR_BANKS_CSV;
            final String safeEqBanks = (eqBanksCsv != null) ? eqBanksCsv.trim() : DEFAULT_DSP_EQ_BANKS_CSV;
            prefs.edit()
                    .putInt("dsp_eq_pct", cEq)
                    .putInt("nr_strength_pct", cNr)
                    .putString("dsp_nr_banks_csv", safeNrBanks)
                    .putString("dsp_eq_banks_csv", safeEqBanks)
                    .apply();
            mainHandler.post(() -> saveBackupJsonToDownloads(prefs.getString("shared_web_storage", "{}"), false));
        }

        @JavascriptInterface
        public void setLastSkinPref(final String fullSkinId) {
            if (fullSkinId != null && !fullSkinId.trim().isEmpty()) {
                prefs.edit().putString("last_skin_id", fullSkinId.trim()).apply();
            }
        }

        @JavascriptInterface
        public void clearPendingBackupRestore() {
            prefs.edit().putBoolean("pending_backup_restore", false).apply();
        }

        @JavascriptInterface
        public void syncActiveThemeInMemory(final String webStorageJson) {
            try {
                JSONObject ws = (webStorageJson != null && webStorageJson.length() > 2)
                        ? new JSONObject(webStorageJson) : new JSONObject();
                SharedPreferences.Editor ed = prefs.edit();
                if (ws.has("proscan_voice_readout_v1")) {
                    ed.putBoolean("voice_readout_on", "true".equals(ws.optString("proscan_voice_readout_v1", "false")));
                }
                if (ws.has("proscan_sig_meter_style_v1")) {
                    try { ed.putInt("sig_meter_style", Integer.parseInt(ws.optString("proscan_sig_meter_style_v1", "0"))); } catch (Exception ignored) {}
                }
                if (ws.has("proscan_scanner_lite_v1")) {
                    ed.putBoolean("scanner_lite_on", "true".equals(ws.optString("proscan_scanner_lite_v1", "false")));
                }
                if (ws.has("proscan_scanner_dsp_mode_v1")) {
                    try {
                        int dm = Math.max(0, Math.min(5, Integer.parseInt(ws.optString("proscan_scanner_dsp_mode_v1", "1"))));
                        ed.putInt("scanner_dsp_mode", dm);
                        ed.putBoolean("scanner_dsp_on", dm > 0);
                    } catch (Exception ignored) {}
                } else if (ws.has("proscan_scanner_dsp_v1")) {
                    boolean dOn = !"false".equals(ws.optString("proscan_scanner_dsp_v1", "true"));
                    ed.putBoolean("scanner_dsp_on", dOn);
                    ed.putInt("scanner_dsp_mode", dOn ? 1 : 0);
                }
                int arcDeckPref = prefs.getInt("archive_deck_idx", 0);
                int radDeckPref = prefs.getInt("radio_deck_idx", arcDeckPref);
                ws.put("proscan_deck_idx", String.valueOf(arcDeckPref));
                ws.put("proscan_archive_deck_idx", String.valueOf(arcDeckPref));
                ws.put("proscan_radio_deck_idx", String.valueOf(radDeckPref));
                String rad = prefs.getString("radio_stations_json", "");
                if (!rad.isEmpty() && !ws.has("proscan_radio_stations_v3")) {
                    ws.put("proscan_radio_stations_v3", rad);
                }
                String nativePresets = prefs.getString("saved_presets_json", "");
                long nativePresetsTs = prefs.getLong("saved_presets_ts", 0L);
                String inPresets = ws.optString("proscan_theme_presets_v1", "");
                long inPresetsTs = 0L;
                try { inPresetsTs = Long.parseLong(ws.optString("proscan_presets_ts_v1", "0")); } catch (Exception ignored) {}
                if (!inPresets.isEmpty() && !"{}".equals(inPresets.trim())
                        && (inPresetsTs > nativePresetsTs || nativePresets.isEmpty() || "{}".equals(nativePresets.trim()))) {
                    long effectiveTs = inPresetsTs > 0L ? inPresetsTs : System.currentTimeMillis();
                    ed.putString("saved_presets_json", inPresets);
                    ed.putLong("saved_presets_ts", effectiveTs);
                    ws.put("proscan_theme_presets_v1", inPresets);
                    ws.put("proscan_presets_ts_v1", String.valueOf(effectiveTs));
                    nativePresets = inPresets;
                    nativePresetsTs = effectiveTs;
                } else if (!nativePresets.isEmpty() && !"{}".equals(nativePresets.trim())) {
                    ws.put("proscan_theme_presets_v1", nativePresets);
                    ws.put("proscan_presets_ts_v1", String.valueOf(nativePresetsTs));
                }
                ed.putString("shared_web_storage", ws.toString());

                JSONObject root = new JSONObject();
                root.put("local_url", prefs.getString("local_url", ""));
                root.put("tailscale_url", prefs.getString("tailscale_url", ""));
                root.put("proscan_login_password", prefs.getString("proscan_login_password", ""));
                root.put("alexa_lamp_off_url", prefs.getString("alexa_lamp_off_url", ""));
                root.put("alexa_lamp_on_url", prefs.getString("alexa_lamp_on_url", ""));
                root.put("wake_lock_on", prefs.getBoolean("wake_lock_on", true));
                root.put("simple_auto_duck_on", prefs.getBoolean("simple_auto_duck_on", true));
                root.put("radio_independent_vol_pct", prefs.getInt("radio_independent_vol_pct", 50));
                root.put("clarity_filter_on", prefs.getBoolean("clarity_filter_on", false));
                root.put("voice_readout_on", prefs.getBoolean("voice_readout_on", false));
                root.put("sig_meter_style", prefs.getInt("sig_meter_style", 0));
                root.put("scanner_lite_on", prefs.getBoolean("scanner_lite_on", false));
                int syncDspMode = prefs.contains("scanner_dsp_mode")
                        ? Math.max(0, Math.min(5, prefs.getInt("scanner_dsp_mode", 1)))
                        : (prefs.getBoolean("scanner_dsp_on", true) ? 1 : 0);
                root.put("scanner_dsp_on", syncDspMode > 0);
                root.put("scanner_dsp_mode", syncDspMode);
                root.put("archive_deck_idx", arcDeckPref);
                root.put("radio_deck_idx", radDeckPref);
                String curRoutines = prefs.getString("radio_routines_json", "");
                if (!curRoutines.isEmpty()) {
                    root.put("radio_routines_json", curRoutines);
                    ws.put("proscan_radio_routines_v1", curRoutines);
                }
                if (!nativePresets.isEmpty() && !"{}".equals(nativePresets.trim())) {
                    root.put("saved_presets_json", nativePresets);
                    root.put("saved_presets_ts", nativePresetsTs);
                }
                root.put("web_storage", ws);
                ed.putString("last_backup_json", root.toString()).apply();
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void saveProScanLoginPassword(final String pw) {
            if (pw == null) return;
            final String cleanPw = pw.trim();
            prefs.edit().putString("proscan_login_password", cleanPw).apply();
            mainHandler.post(() -> saveBackupJsonToDownloads(prefs.getString("shared_web_storage", "{}"), false));
        }

        @JavascriptInterface
        public void saveNativePresets(final String presetsJson, final long ts) {
            if (presetsJson == null || presetsJson.trim().isEmpty()) return;
            long effectiveTs = ts > 0L ? ts : System.currentTimeMillis();
            try {
                SharedPreferences.Editor ed = prefs.edit();
                ed.putString("saved_presets_json", presetsJson);
                ed.putLong("saved_presets_ts", effectiveTs);
                String curShared = prefs.getString("shared_web_storage", "{}");
                JSONObject ws = (curShared != null && curShared.length() > 2) ? new JSONObject(curShared) : new JSONObject();
                ws.put("proscan_theme_presets_v1", presetsJson);
                ws.put("proscan_presets_ts_v1", String.valueOf(effectiveTs));
                ed.putString("shared_web_storage", ws.toString());
                ed.apply();
            } catch (Exception ignored) {
                prefs.edit().putString("saved_presets_json", presetsJson).putLong("saved_presets_ts", effectiveTs).apply();
            }
        }

        @JavascriptInterface
        public void openArchivePlayer() {
            openPlayerActivityMode("archive");
        }

        @JavascriptInterface
        public void openBroadcastRadio() { openPlayerActivityMode("radio"); }

        @JavascriptInterface
        public void autoSavePresetsJson(final String webStorageJson, final boolean notifyUser) {
            mainHandler.post(() -> {
                if (webStorageJson != null && webStorageJson.length() > 10) {
                    try {
                        JSONObject ws = new JSONObject(webStorageJson);
                        String pJson = ws.optString("proscan_theme_presets_v1", "");
                        long pTs = 0L;
                        try { pTs = Long.parseLong(ws.optString("proscan_presets_ts_v1", "0")); } catch (Exception ignored) {}
                        SharedPreferences.Editor ed = prefs.edit().putString("shared_web_storage", webStorageJson);
                        if (!pJson.isEmpty() && !"{}".equals(pJson.trim())) {
                            ed.putString("saved_presets_json", pJson);
                            ed.putLong("saved_presets_ts", pTs > 0L ? pTs : System.currentTimeMillis());
                        }
                        ed.apply();
                    } catch (Exception ignored) {
                        prefs.edit().putString("shared_web_storage", webStorageJson).apply();
                    }
                }
                saveBackupJsonToDownloads(webStorageJson, notifyUser);
            });
        }

        @JavascriptInterface
        public void showSystemBars() {
            mainHandler.post(() -> {
                showBothSystemBarsNow();
                mainHandler.postDelayed(() -> hideSystemUI(), 4500);
            });
        }

        @JavascriptInterface
        public void minimizeApp() { mainHandler.post(() -> moveTaskToBack(true)); }

        @JavascriptInterface
        public boolean isRadioCurrentlyPlaying() {
            return PriorityRadioEngine.isRadioPlaying();
        }

        @JavascriptInterface
        public String getActiveRadioTitle() {
            if (!PriorityRadioEngine.isRadioPlaying()) return "";
            String nm = PriorityRadioEngine.getActiveStationName();
            return nm != null ? nm.trim() : "";
        }

        @JavascriptInterface
        public void confirmPowerOff() {
            mainHandler.post(() -> {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("Power Off ProScan?")
                        .setMessage("Stop audio and close the app?")
                        .setPositiveButton("Power Off", (d, w) -> {
                            if (webView != null) {
                                webView.evaluateJavascript("if(window.__performScannerPowerOff)window.__performScannerPowerOff();else if(window.AndroidApp)window.AndroidApp.exitApp();", null);
                            } else {
                                closeAndExitApp();
                            }
                        })
                        .setNeutralButton("Minimize", (d, w) -> moveTaskToBack(true))
                        .setNegativeButton("Cancel", null)
                        .show();
            });
        }

        @JavascriptInterface
        public void openToolsMenu() {
            mainHandler.post(() -> showPresetsBackupMenu());
        }

        @JavascriptInterface
        public void openAudioSlidersMenu() {
            mainHandler.post(() -> showTtsVoicePickerDialogOn(MainActivity.this));
        }

        @JavascriptInterface
        public void exitApp() { mainHandler.post(() -> closeAndExitApp()); }

        @JavascriptInterface
        public boolean isTvDevice() { return isTelevisionDevice(); }

        @JavascriptInterface
        public void openNativeLoginDialog() {
            mainHandler.post(() -> showNativeProScanLoginDialog());
        }
    }

    private void showNativeProScanLoginDialog() {
        int pad = (int) (18 * getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, pad / 2);

        final EditText pwEt = new EditText(this);
        pwEt.setHint("Enter ProScan password");
        pwEt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pwEt.setSingleLine(true);
        String savedPw = prefs != null ? prefs.getString("proscan_login_password", "") : "";
        if (savedPw != null && !savedPw.isEmpty()) {
            pwEt.setText(savedPw);
            pwEt.setSelection(savedPw.length());
        }
        box.addView(pwEt);

        new AlertDialog.Builder(this)
                .setTitle("ProScan Login")
                .setMessage("Enter your ProScan remote control password (saved automatically for future launches):")
                .setView(box)
                .setPositiveButton("Log In", (d, w) -> {
                    String val = pwEt.getText() != null ? pwEt.getText().toString().trim() : "";
                    if (val.isEmpty()) {
                        Toast.makeText(MainActivity.this, "Password cannot be empty", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (prefs != null) {
                        prefs.edit().putString("proscan_login_password", val).apply();
                    }
                    if (webView != null) {
                        String qPw = JSONObject.quote(val);
                        webView.evaluateJavascript(
                                "(function(){try{"
                                        + "var lp=document.getElementById('proscan-login-panel');if(lp)lp.hidden=true;"
                                        + "window.__savedProscanLoginPw=" + qPw + ";"
                                        + "var ai1=document.getElementById('input1'),ai2=document.getElementById('input2');"
                                        + "if(ai1&&ai2){"
                                        + "  ai1.value=" + qPw + ";"
                                        + "  ai1.dispatchEvent(new Event('input',{bubbles:true}));"
                                        + "  ai1.dispatchEvent(new Event('change',{bubbles:true}));"
                                        + "  ai2.click();"
                                        + "} else {"
                                        + "  var pIn=document.getElementById('proscan-password'),fEl=document.getElementById('proscan-login-form');"
                                        + "  if(pIn)pIn.value=" + qPw + ";"
                                        + "  if(fEl)fEl.dispatchEvent(new Event('submit',{bubbles:true,cancelable:true}));"
                                        + "}"
                                        + "}catch(e){}})();",
                                null
                        );
                    }
                })
                .setNegativeButton("Cancel", (d, w) -> {
                    if (webView != null) {
                        webView.evaluateJavascript("try{var lp=document.getElementById('proscan-login-panel');if(lp)lp.hidden=true;}catch(e){}", null);
                    }
                })
                .show();
    }

    private void showBothSystemBarsNow() {
        try {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            );
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController ic = getWindow().getInsetsController();
                if (ic != null) ic.show(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
            }
        } catch (Exception ignored) {}
    }

    private void closeAndExitApp() {
        if (exitingAppNow) return;
        exitingAppNow = true;
        scannerAudioConnected = false;
        globalAppMuted = false;
        AudioKeepAliveService.setMediaControlListener(null);
        mainHandler.removeCallbacks(periodicInjector);
        mainHandler.removeCallbacks(debouncedBtDisconnectCheck);
        mainHandler.removeCallbacks(btTapFlushRunnable);
        PriorityRadioEngine.stopStation();
        setBgServiceRunning(false);
        releaseScannerWakeAndWifiLocks();
        try { if (sensorManager != null) sensorManager.unregisterListener(this); } catch (Exception ignored) {}
        try { unregisterReceiver(noisyAudioReceiver); } catch (Exception ignored) {}
        try {
            if (connectivityManager != null && networkCallback != null && Build.VERSION.SDK_INT >= 24) {
                connectivityManager.unregisterNetworkCallback(networkCallback);
                networkCallback = null;
            }
        } catch (Exception ignored) {}
        try {
            if (audioManager != null && Build.VERSION.SDK_INT >= 23) {
                audioManager.unregisterAudioDeviceCallback(btDeviceCallback);
            }
        } catch (Exception ignored) {}
        try { if (tts != null) { tts.stop(); tts.shutdown(); } } catch (Exception ignored) {}
        stopServerTtsPlayer();
        stopPostRxPollLoop();
        final boolean shouldDisconnectTs = (usedTailscaleThisSession || "TAILSCALE".equals(getConnectionModeLabel())) && isVpnActive();
        final String exitBaseUrl = activeServerUrl;
        try { if (webView != null) { webView.loadUrl("about:blank"); webView.stopLoading(); webView.destroy(); webView = null; } } catch (Exception ignored) {}

        final Runnable finishNow = () -> {
            if (shouldDisconnectTs) {
                sendTailscaleDisconnectBroadcast();
                mainHandler.postDelayed(() -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) finishAndRemoveTask();
                    else finish();
                    System.exit(0);
                }, 250L);
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) finishAndRemoveTask();
                else finish();
                System.exit(0);
            }
        };

        // On phone, revert scanner to Away Scan BEFORE disconnecting Tailscale / exiting process
        if (!isTelevisionDevice() && !phoneAwayRevertTriggered) {
            phoneAwayRevertTriggered = true;
            try { Toast.makeText(MainActivity.this, "Reverting to Away Scan & exiting...", Toast.LENGTH_SHORT).show(); } catch (Exception ignored) {}
            final boolean[] done = {false};
            final Runnable safeFinish = () -> {
                if (done[0]) return;
                done[0] = true;
                finishNow.run();
            };
            mainHandler.postDelayed(safeFinish, 9000L);
            final Context appCtx = getApplicationContext();
            new Thread(() -> {
                try {
                    ProScanAutoMediaService.switchToAwayProfileDirectBlocking(appCtx, prefs, exitBaseUrl);
                } catch (Exception ignored) {}
                mainHandler.post(safeFinish);
            }, "ProScanPhoneExitAway").start();
        } else {
            finishNow.run();
        }
    }

    private WebView createConfiguredWebView() {
        WebView wv = new WebView(this) {
            @Override
            public void setKeepScreenOn(boolean keepScreenOn) {
                super.setKeepScreenOn(userWakeLockEnabled);
            }

            @Override
            protected void onWindowVisibilityChanged(int visibility) {
                super.onWindowVisibilityChanged(View.VISIBLE);
            }

            @Override
            public void onWindowFocusChanged(boolean hasWindowFocus) {
                super.onWindowFocusChanged(true);
            }

            @Override
            public void onPause() {
            }

            @Override
            public void pauseTimers() {
            }
        };
        wv.setKeepScreenOn(userWakeLockEnabled);
        webView = wv;
        setupWebView();
        return wv;
    }

    private void recoverWebViewAfterRendererGone() {
        try {
            if (scannerAudioConnected) {
                pendingAutoResumeScannerAudio = true;
            }
            if (rootContainer != null && webView != null) {
                rootContainer.removeView(webView);
                try { webView.destroy(); } catch (Exception ignored) {}
            }
            webView = createConfiguredWebView();
            sActiveMainInstance = this;
        sScannerPowerOn = false;
        sScannerSoundOn = false;
        sMainWebViewRef = webView;
            if (rootContainer != null) {
                rootContainer.addView(webView, new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                ));
            }
            String urlToLoad = activeServerUrl;
            if (urlToLoad == null || urlToLoad.isEmpty()) {
                urlToLoad = prefs.getString("local_url", "");
                if (urlToLoad.isEmpty()) urlToLoad = prefs.getString("tailscale_url", "");
            }
            if (urlToLoad != null && !urlToLoad.isEmpty()) {
                webView.loadUrl(normalizeUrl(urlToLoad));
            }
        } catch (Exception ignored) {}
    }

    private void setupWebView() {
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);

        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);

        webView.addJavascriptInterface(new WebAppBridge(), "AndroidApp");
        webView.setBackgroundColor(Color.BLACK);
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) { return false; }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                lastFastHistoryEtag = "";
                fastHistoryBackoffUntilMs = 0L;
                injectEnhancements();
                mainHandler.postDelayed(() -> injectEnhancements(), 400);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (url != null && !url.startsWith("about:") && !url.startsWith("chrome-error:")) {
                    hideConnectionOverlay();
                }
                injectEnhancements();
                pollHistoryLogNatively();
                checkConnectionHealthAsync(true);
                if (pendingAutoResumeScannerAudio) {
                    pendingAutoResumeScannerAudio = false;
                    mainHandler.postDelayed(() -> {
                        if (webView != null) {
                            webView.evaluateJavascript("try{if(window.__setScannerAudioState)window.__setScannerAudioState(true);}catch(e){}", null);
                        }
                    }, 900L);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request != null && request.isForMainFrame()) {
                    mainHandler.post(() -> showConnectionOverlayOffline(
                            "Could not reach ProScan server",
                            "Away from home? Tap 'Open Tailscale & Connect' to switch VPN on — ProScan will connect automatically when you come back — or open Radio / Archive offline.",
                            !prefs.getString("tailscale_url", "").isEmpty()
                    ));
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                mainHandler.post(() -> recoverWebViewAfterRendererGone());
                return true;
            }
        });

        mainHandler.removeCallbacks(periodicInjector);
        mainHandler.postDelayed(periodicInjector, 200);
    }
    private void injectEnhancements() {
        String sharedStorage = prefs.getString("shared_web_storage", "");
        String safeShared = JSONObject.quote(sharedStorage);
        String nativePresetsJson = prefs.getString("saved_presets_json", "");
        String safeNativePresets = JSONObject.quote(nativePresetsJson);
        long nativePresetsTs = prefs.getLong("saved_presets_ts", 0L);
        String safeLoginPw = JSONObject.quote(prefs.getString("proscan_login_password", ""));
        boolean wakePref = prefs.getBoolean("wake_lock_on", true);
        boolean pendingRestorePref = prefs.getBoolean("pending_backup_restore", false);
        boolean voicePref = prefs.getBoolean("voice_readout_on", false);
        int meterPref = prefs.getInt("sig_meter_style", -1);
        boolean isTv = isTelevisionDevice();
        int litePref = prefs.contains("scanner_lite_on")
                ? (prefs.getBoolean("scanner_lite_on", false) ? 1 : 0)
                : (isTv ? 1 : -1);
        int dspModePref = prefs.contains("scanner_dsp_mode")
                ? Math.max(0, Math.min(5, prefs.getInt("scanner_dsp_mode", 1)))
                : (prefs.contains("scanner_dsp_on") ? (prefs.getBoolean("scanner_dsp_on", true) ? 1 : 0) : -1);
        int eqPctPref = Math.max(0, Math.min(100, prefs.getInt("dsp_eq_pct", 75)));
        int nrPctPref = Math.max(0, Math.min(100, prefs.getInt("nr_strength_pct", 55)));
        String dspEqBanksPref = prefs.getString("dsp_eq_banks_csv", DEFAULT_DSP_EQ_BANKS_CSV);
        String dspBanksPref = prefs.getString("dsp_nr_banks_csv", DEFAULT_DSP_NR_BANKS_CSV);
        String safeNativeLastSkin = JSONObject.quote(prefs.getString("last_skin_id", ""));

        StringBuilder js = new StringBuilder();
        js.append("(function() {\n");
        js.append("  try {\n");
        if (isTv) {
            js.append("    document.documentElement.setAttribute('data-tv-device', 'true');\n");
        }
        js.append("    try {\n");
        js.append("      Object.defineProperty(document, 'visibilityState', { get: function() { return 'visible'; }, configurable: true });\n");
        js.append("      Object.defineProperty(document, 'hidden', { get: function() { return false; }, configurable: true });\n");
        js.append("    } catch(e) {}\n");

        /* Register Pure Black, Shiny Black, Matte Black & Gunmetal Ice, and Alternate EVERY Skin: Normal -> Full Screen -> Next Skin! */
        js.append("    try {\n");
        js.append("      if (typeof skins !== 'undefined' && Array.isArray(skins) && !window.__fsAlternatingSkinsHooked) {\n");
        js.append("        window.__fsAlternatingSkinsHooked = true;\n");
        js.append("        var extraBlackSkins = [\n");
        js.append("          { id: 'pure-black',   name: 'PURE BLACK' },\n");
        js.append("          { id: 'shiny-black',  name: 'SHINY BLACK' },\n");
        js.append("          { id: 'matte-black',  name: 'MATTE BLACK' },\n");
        js.append("          { id: 'gunmetal-ice', name: 'GUNMETAL ICE' }\n");
        js.append("        ];\n");
        js.append("        var baseSkins = [];\n");
        js.append("        for (var i = 0; i < skins.length; i++) {\n");
        js.append("          var sid = String(skins[i].id || '').replace(/^fs-/, '');\n");
        js.append("          var sname = String(skins[i].name || '').replace(/^FS:\\s*/i, '').replace(/\\s*•\\s*FULL$/i, '');\n");
        js.append("          if (sid === 'arctic-silver' || sid === 'stealth-gold') continue;\n");
        js.append("          if (!baseSkins.some(function(b){ return b.id === sid; })) {\n");
        js.append("            baseSkins.push({ id: sid, name: sname });\n");
        js.append("          }\n");
        js.append("        }\n");
        js.append("        extraBlackSkins.forEach(function(eb) {\n");
        js.append("          if (!baseSkins.some(function(b){ return b.id === eb.id; })) baseSkins.push(eb);\n");
        js.append("        });\n");
        js.append("        var pairedSkins = [];\n");
        js.append("        baseSkins.forEach(function(bs) {\n");
        js.append("          pairedSkins.push({ id: bs.id, name: bs.name });\n");
        js.append("          pairedSkins.push({ id: 'fs-' + bs.id, name: bs.name + ' • FULL' });\n");
        js.append("        });\n");
        js.append("        skins.length = 0;\n");
        js.append("        pairedSkins.forEach(function(ps){ skins.push(ps); });\n");
        js.append("        if (typeof applySkin === 'function' && !window.__origApplySkinWrapped) {\n");
        js.append("          window.__origApplySkinWrapped = true;\n");
        js.append("          var origApplySkin = window.applySkin;\n");
        js.append("          window.applySkin = function(idx) {\n");
        js.append("            origApplySkin(idx);\n");
        js.append("            var curAttr = document.documentElement.getAttribute('data-skin') || '';\n");
        js.append("            var isFs = curAttr.indexOf('fs-') === 0;\n");
        js.append("            if (isFs) {\n");
        js.append("              var cleanId = curAttr.slice(3);\n");
        js.append("              document.documentElement.setAttribute('data-skin', cleanId);\n");
        js.append("              document.documentElement.setAttribute('data-fullscreen-skin', 'true');\n");
        js.append("              localStorage.setItem('proscan_fullscreen_skin_v1', 'true');\n");
        js.append("            } else {\n");
        js.append("              document.documentElement.setAttribute('data-fullscreen-skin', 'false');\n");
        js.append("              localStorage.setItem('proscan_fullscreen_skin_v1', 'false');\n");
        js.append("            }\n");
        js.append("            var activeClean = document.documentElement.getAttribute('data-skin') || '';\n");
        js.append("            var fullPersistedId = activeClean ? (isFs ? ('fs-' + activeClean) : activeClean) : '';\n");
        js.append("            localStorage.setItem('proscan_active_skin_id_v1', activeClean);\n");
        js.append("            if (!window.__restoringLastLook && window.__crossIpSynced && fullPersistedId && window.AndroidApp && window.AndroidApp.setLastSkinPref) {\n");
        js.append("              window.AndroidApp.setLastSkinPref(fullPersistedId);\n");
        js.append("            }\n");
        js.append("            if (window.__scheduleSaveLastLook) window.__scheduleSaveLastLook();\n");
        js.append("          };\n");
        js.append("        }\n");
        js.append("      }\n");
        js.append("    } catch(e) {}\n");

        js.append("    var existingSt = document.getElementById('proscan-v10-upgrade-css');\n");
        js.append("    if (document.head && !existingSt) {\n");
        js.append("      var st = document.createElement('style');\n");
        js.append("      st.id = 'proscan-v10-upgrade-css';\n");
        js.append("      st.textContent = '' +\n");
        js.append("        'html{--gloss-deg:125deg;--gloss-pos:38%;--tilt-x:0px;--tilt-y:0px;--shine-x:50%;--shine-y:28%;--rim-ang:135deg;--btn-hl-x:0px;--btn-hl-y:1px;}' +\n");
        js.append("        '#device-wrapper{width:95%!important;max-height:94dvh!important;transition:opacity 0.18s ease!important;}' +\n");
        js.append("        '#device-wrapper.flipping-out{opacity:0!important;}' +\n");
        js.append("        '#custom-scanner-ui{padding:16px 16px!important;gap:8px!important;position:relative!important;}' +\n");

        /* Realistic Directional Skin/Chassis Specular Sheen & Rim Catchlight */
        js.append("        '#custom-scanner-ui::after{content:\"\"!important;position:absolute!important;inset:0!important;pointer-events:none!important;z-index:25!important;border-radius:inherit!important;' +\n");
        js.append("          'background:radial-gradient(ellipse 68% 42% at var(--shine-x,50%) var(--shine-y,28%),rgba(255,255,255,0.16) 0%,rgba(255,255,255,0.06) 38%,transparent 72%),' +\n");
        js.append("          'linear-gradient(var(--rim-ang,135deg),rgba(255,255,255,0.14) 0%,transparent 28%,transparent 72%,rgba(255,255,255,0.07) 100%)!important;' +\n");
        js.append("          'box-shadow:inset var(--btn-hl-x,0px) var(--btn-hl-y,1px) 1.5px rgba(255,255,255,0.28),inset calc(var(--btn-hl-x,0px) * -1) -1px 2px rgba(0,0,0,0.65)!important;}' +\n");

        /* Tilt-Reactive Top/Side Bevel Catchlight on Physical Keypad Buttons */
        js.append("        '.btn{position:relative!important;overflow:hidden!important;}' +\n");
        js.append("        '.btn::after{content:\"\"!important;position:absolute!important;inset:0!important;border-radius:inherit!important;pointer-events:none!important;' +\n");
        js.append("          'background:radial-gradient(circle at var(--shine-x,50%) 0%,rgba(255,255,255,0.20) 0%,transparent 68%)!important;' +\n");
        js.append("          'box-shadow:inset var(--btn-hl-x,0px) var(--btn-hl-y,1px) 0.8px rgba(255,255,255,0.32)!important;}' +\n");

        /* FULL-SCREEN MODE FOR ANY SKIN (html[data-fullscreen-skin="true"] or html[data-skin^="fs-"]) */
        js.append("        'html[data-fullscreen-skin=\"true\"], html[data-fullscreen-skin=\"true\"] body, html[data-skin^=\"fs-\"], html[data-skin^=\"fs-\"] body{background:#000000!important;}' +\n");
        js.append("        'html[data-fullscreen-skin=\"true\"] #device-wrapper, html[data-skin^=\"fs-\"] #device-wrapper{width:100vw!important;max-width:100vw!important;height:100dvh!important;max-height:100dvh!important;margin:0!important;padding:0!important;border-radius:0!important;box-shadow:none!important;}' +\n");
        js.append("        'html[data-fullscreen-skin=\"true\"] #device-wrapper::before, html[data-skin^=\"fs-\"] #device-wrapper::before{display:none!important;}' +\n");
        js.append("        'html[data-fullscreen-skin=\"true\"] #custom-scanner-ui, html[data-skin^=\"fs-\"] #custom-scanner-ui{width:100%!important;height:100%!important;border:none!important;border-radius:0!important;box-shadow:none!important;padding:24px 20px!important;justify-content:space-between!important;}' +\n");
        js.append("        'html[data-fullscreen-skin=\"true\"] #custom-scanner-ui::after, html[data-skin^=\"fs-\"] #custom-scanner-ui::after{box-shadow:none!important;border-radius:0!important;}' +\n");

        /* 1. PURE BLACK (True AMOLED #000000 Seamless Bezel + Crisp Dark Glass Buttons) */
        js.append("        'html[data-skin=\"pure-black\"], html[data-skin=\"fs-pure-black\"]{--ui-bg:#000000!important;--btn-bg:linear-gradient(180deg,#15171c 0%,#090a0d 55%,#030405 100%)!important;--btn-color:#f1f5f9!important;--btn-active-color:#38bdf8!important;--btn-border:1px solid rgba(255,255,255,0.22)!important;--btn-radius:8px!important;--btn-shadow:0 3px 0 #000000,0 4px 8px rgba(0,0,0,0.95),inset 0 1px 1px rgba(255,255,255,0.22)!important;--toggle-color:#94a3b8!important;}' +\n");
        js.append("        'html[data-skin=\"pure-black\"] #custom-scanner-ui::after, html[data-skin=\"fs-pure-black\"] #custom-scanner-ui::after{background:radial-gradient(ellipse 60% 35% at var(--shine-x,50%) var(--shine-y,28%),rgba(255,255,255,0.07) 0%,transparent 65%)!important;}' +\n");

        /* 2. SHINY BLACK (Piano-Black Obsidian Gloss + High-Reflection Specular Sheen) */
        js.append("        'html[data-skin=\"shiny-black\"], html[data-skin=\"fs-shiny-black\"]{--ui-bg:radial-gradient(circle at var(--shine-x,50%) var(--shine-y,24%),#1a1e26 0%,#07080b 48%,#000000 100%)!important;--btn-bg:linear-gradient(180deg,#282d38 0%,#101318 48%,#040507 52%,#0c0e12 100%)!important;--btn-color:#ffffff!important;--btn-active-color:#38bdf8!important;--btn-border:1px solid rgba(255,255,255,0.42)!important;--btn-radius:8px!important;--btn-shadow:0 3px 0 #050608,0 5px 10px rgba(0,0,0,0.95),inset 0 1.5px 1px rgba(255,255,255,0.55)!important;--toggle-color:#e2e8f0!important;}' +\n");
        js.append("        'html[data-skin=\"shiny-black\"] #custom-scanner-ui::after, html[data-skin=\"fs-shiny-black\"] #custom-scanner-ui::after{background:radial-gradient(ellipse 65% 38% at var(--shine-x,50%) var(--shine-y,28%),rgba(255,255,255,0.22) 0%,rgba(255,255,255,0.08) 34%,transparent 68%),linear-gradient(var(--rim-ang,135deg),rgba(255,255,255,0.16) 0%,transparent 25%,transparent 75%,rgba(255,255,255,0.08) 100%)!important;}' +\n");

        /* 3. MATTE BLACK (Stealth Satin Carbon-Black + Tactical Matte Buttons) */
        js.append("        'html[data-skin=\"matte-black\"], html[data-skin=\"fs-matte-black\"]{--ui-bg:#07080a!important;--btn-bg:linear-gradient(180deg,#1e2128 0%,#14161b 100%)!important;--btn-color:#cbd5e1!important;--btn-active-color:#22c55e!important;--btn-border:1px solid #2a2e39!important;--btn-radius:6px!important;--btn-shadow:0 2px 0 #030405,0 3px 5px rgba(0,0,0,0.85),inset 0 1px 0 rgba(255,255,255,0.10)!important;--toggle-color:#94a3b8!important;}' +\n");
        js.append("        'html[data-skin=\"matte-black\"] #custom-scanner-ui::after, html[data-skin=\"fs-matte-black\"] #custom-scanner-ui::after{background:radial-gradient(ellipse 75% 45% at var(--shine-x,50%) var(--shine-y,28%),rgba(255,255,255,0.05) 0%,transparent 70%)!important;}' +\n");

        /* 4. GUNMETAL ICE (Obsidian Black Chassis + Cool Ice-Blue Metallic Buttons) */
        js.append("        'html[data-skin=\"gunmetal-ice\"], html[data-skin=\"fs-gunmetal-ice\"]{--ui-bg:#000000!important;--btn-bg:linear-gradient(180deg,#1e293b 0%,#0f172a 55%,#060b14 100%)!important;--btn-color:#7dd3fc!important;--btn-active-color:#ffffff!important;--btn-border:1px solid rgba(56,189,248,0.65)!important;--btn-radius:7px!important;--btn-shadow:0 3px 0 #0369a1,0 4px 8px rgba(0,0,0,0.95),inset 0 1px 1px rgba(186,230,253,0.45)!important;--toggle-color:#7dd3fc!important;}' +\n");
        js.append("        'html[data-skin=\"gunmetal-ice\"] #custom-scanner-ui::after, html[data-skin=\"fs-gunmetal-ice\"] #custom-scanner-ui::after{background:radial-gradient(ellipse 65% 38% at var(--shine-x,50%) var(--shine-y,28%),rgba(56,189,248,0.11) 0%,transparent 68%)!important;}' +\n");

        js.append("        '.scanner-display{height:325px!important;position:relative!important;overflow:hidden!important;transition:height 0.22s ease!important;}' +\n");

        /* Subtle Curved Corner Glass Reflections (No Center Glare Stripe!) */
        js.append("        'html[data-disp-tex=\"glass\"] .scanner-display::after{content:\"\"!important;position:absolute!important;inset:0!important;pointer-events:none!important;z-index:18!important;border-radius:inherit!important;opacity:1!important;' +\n");
        js.append("          'background:radial-gradient(ellipse 36% 26% at calc(11% + var(--tilt-x,0px) * 0.45) calc(12% + var(--tilt-y,0px) * 0.45),rgba(255,255,255,0.24) 0%,rgba(255,255,255,0.11) 42%,rgba(255,255,255,0.02) 68%,transparent 78%),' +\n");
        js.append("          'radial-gradient(ellipse 30% 22% at calc(89% + var(--tilt-x,0px) * 0.35) calc(88% + var(--tilt-y,0px) * 0.35),rgba(255,255,255,0.15) 0%,rgba(255,255,255,0.06) 45%,transparent 74%),' +\n");
        js.append("          'radial-gradient(circle at center,transparent 74%,rgba(0,0,0,0.22) 100%)!important;' +\n");
        js.append("          'box-shadow:inset var(--btn-hl-x,0px) var(--btn-hl-y,1px) 1.5px rgba(255,255,255,0.34),inset 0 0 10px rgba(255,255,255,0.04)!important;}' +\n");

        /* Battery HUD Follows All Bad Contact / Glitch Animations Alongside Clock & Log! */
        js.append("        'html:is([data-disp-tex=\"glitch\"],[data-disp-tex=\"cracked-glitch\"]):is(.bc-blur,.bc-blur-blink,.bc-deep-blur) #scanner-bat-hud:not(.disconnected){filter:blur(2.4px)!important;}' +\n");
        js.append("        'html:is([data-disp-tex=\"glitch\"],[data-disp-tex=\"cracked-glitch\"]):is(.bc-fuzzy,.bc-flicker) #scanner-bat-hud:not(.disconnected){filter:blur(1.2px)!important;}' +\n");
        js.append("        'html:is([data-disp-tex=\"glitch\"],[data-disp-tex=\"cracked-glitch\"]).bc-wobble #scanner-bat-hud:not(.disconnected){animation:bcWobS 0.46s steps(2,end) forwards!important;}' +\n");
        js.append("        'html:is([data-disp-tex=\"glitch\"],[data-disp-tex=\"cracked-glitch\"]):is(.bc-flicker,.bc-fast-blink,.bc-blur-blink) #scanner-bat-hud:not(.disconnected){animation:bcFlkM 0.62s steps(1,end) forwards!important;}' +\n");
        js.append("        'html:is([data-disp-tex=\"glitch\"],[data-disp-tex=\"cracked-glitch\"]):is(.bc-wavy,.bc-wavy-blink) #scanner-bat-hud:not(.disconnected){animation:bcWavS 0.82s ease-in-out forwards!important;}' +\n");

        /* Log FX Keyframes Built Directly Into Mobile CSS */
        js.append("        '@keyframes logFxBlock{0%{background:var(--log-text);color:var(--display-bg);font-weight:900}55%{background:var(--log-text);color:var(--display-bg);font-weight:900}100%{background:transparent;color:var(--log-text)}}' +\n");
        js.append("        '@keyframes logFxScroll{0%{opacity:0;transform:translateY(-100%)}100%{opacity:1;transform:translateY(0)}}' +\n");
        js.append("        '@keyframes logFxFlap{0%{transform:perspective(300px) rotateX(-88deg);opacity:0}60%{transform:perspective(300px) rotateX(14deg);opacity:1}100%{transform:perspective(300px) rotateX(0deg);opacity:1}}' +\n");
        js.append("        '@keyframes logFxType{0%{clip-path:inset(0 100% 0 0)}100%{clip-path:inset(0 0 0 0)}}' +\n");
        js.append("        '@keyframes logFxGlow{0%{text-shadow:0 0 12px var(--log-text),0 0 22px var(--log-text);background:rgba(255,255,255,.18)}100%{text-shadow:none;background:transparent}}' +\n");
        js.append("        'html[data-log-fx=\"fx-block\"] #mini-log-table tbody tr.new-log-row td{animation:logFxBlock 1.6s ease-out forwards!important;}' +\n");
        js.append("        'html[data-log-fx=\"fx-scroll\"] #mini-log-table tbody tr.new-log-row{animation:logFxScroll 0.42s cubic-bezier(0.22,1,0.36,1) forwards!important;}' +\n");
        js.append("        'html[data-log-fx=\"fx-flap\"] #mini-log-table tbody tr.new-log-row{transform-origin:top center;animation:logFxFlap 0.55s ease-out forwards!important;}' +\n");
        js.append("        'html[data-log-fx=\"fx-type\"] #mini-log-table tbody tr.new-log-row{animation:logFxType 0.65s steps(24,end) forwards!important;}' +\n");
        js.append("        'html[data-log-fx=\"fx-glow\"] #mini-log-table tbody tr.new-log-row td{animation:logFxGlow 1.9s ease-out forwards!important;}' +\n");

        js.append("        '.top-controls-container{height:40px!important;display:grid!important;grid-template-columns:1fr auto 1fr!important;align-items:center!important;}' +\n");
        js.append("        '.top-leds-left{justify-self:start!important;display:inline-flex!important;gap:8px!important;padding:0!important;align-items:center!important;}' +\n");
        js.append("        '#brand-logo-slot{justify-self:center!important;display:inline-flex!important;align-items:center!important;justify-content:center!important;gap:8px!important;}' +\n");
        js.append("        '.top-leds-right{justify-self:end!important;display:inline-flex!important;gap:8px!important;padding:0!important;align-items:center!important;}' +\n");
        js.append("        '.top-right-group{height:34px!important;}' +\n");
        js.append("        '.top-right-group .btn{font-size:11px!important;}' +\n");
        js.append("        '.top-right-group{grid-template-columns:repeat(3,minmax(0,1fr))!important;}' +\n");
        js.append("        '.scanner-nav-6{display:grid!important;grid-template-columns:repeat(6,minmax(0,1fr))!important;gap:4px!important;height:32px!important;}' +\n");
        js.append("        '.scanner-nav-6 .btn{font-size:8.5px!important;letter-spacing:-0.3px!important;padding:2px 1px!important;white-space:nowrap!important;}' +\n");
        js.append("        '.essential-controls{grid-auto-rows:33px!important;gap:6px!important;}' +\n");
        js.append("        '.essential-controls > .btn{font-size:11.5px!important;}' +\n");
        js.append("        '.essential-controls .scroll-btn{font-size:9px!important;}' +\n");
        js.append("        '.numpad{grid-auto-rows:34px!important;gap:6px!important;}' +\n");
        js.append("        '.numpad .btn{font-size:15.5px!important;font-weight:900!important;}' +\n");
        js.append("        '.numpad .btn[data-preset-slot]{display:flex!important;flex-direction:column!important;align-items:center!important;justify-content:center!important;line-height:1!important;gap:1px!important;padding:1px 2px!important;}' +\n");
        js.append("        '.num-digit{font-size:13.5px!important;font-weight:900!important;line-height:1!important;pointer-events:none!important;}' +\n");
        js.append("        '.num-bank{font-size:6px!important;font-weight:800!important;letter-spacing:0.3px!important;opacity:0.65!important;line-height:1!important;text-transform:uppercase!important;white-space:nowrap!important;overflow:hidden!important;max-width:94%!important;text-overflow:ellipsis!important;pointer-events:none!important;}' +\n");
        js.append("        'html[data-scanner-lite=\"true\"] .num-digit{font-size:15.5px!important;}' +\n");
        js.append("        'html[data-scanner-lite=\"true\"] .num-bank{font-size:7px!important;opacity:0.72!important;}' +\n");
        js.append("        '#btn-open-player-app{position:relative!important;overflow:visible!important;}' +\n");
        js.append("        '#btn-open-player-app .arc-badge{position:absolute!important;top:-5px!important;right:-4px!important;min-width:15px!important;height:15px!important;padding:0 3.5px!important;border-radius:999px!important;background:#ef4444!important;border:1px solid #fecaca!important;color:#ffffff!important;font-size:8.5px!important;font-weight:900!important;line-height:13px!important;display:inline-flex!important;align-items:center!important;justify-content:center!important;box-shadow:0 0 7px rgba(239,68,68,0.85)!important;pointer-events:none!important;z-index:12!important;}' +\n");
        js.append("        'html.tv-off .scanner-display, .scanner-display.tv-shutting-down{background:#000000!important;border-color:#0a0a0a!important;box-shadow:inset 0 0 24px #000000!important;filter:brightness(1)!important;transition:none!important;}' +\n");
        js.append("        'html.tv-off .scanner-display #custom-imgd, html.tv-off .scanner-display #custom-imgf, html.tv-off .scanner-display .log-wrapper, html.tv-off .scanner-display #display-clock-hud, html.tv-off .scanner-display #scanner-bat-hud, html.tv-off .scanner-display #display-font-hud, .scanner-display.tv-shutting-down #custom-imgd, .scanner-display.tv-shutting-down #custom-imgf, .scanner-display.tv-shutting-down .log-wrapper, .scanner-display.tv-shutting-down #display-clock-hud, .scanner-display.tv-shutting-down #scanner-bat-hud, .scanner-display.tv-shutting-down #display-font-hud{opacity:0!important;visibility:hidden!important;animation:none!important;transition:none!important;}' +\n");
        js.append("        'html[data-skin=\"whiteline\"]{--ui-bg:radial-gradient(circle at 50% 12%,#26292e 0%,#121417 65%,#070809 100%)!important;--btn-bg:linear-gradient(180deg,#2e3238 0%,#181a1e 55%,#0d0e11 100%)!important;--btn-color:#ffffff!important;--btn-active-color:#38bdf8!important;--btn-border:1px solid rgba(255,255,255,0.75)!important;--btn-radius:7px!important;--btn-shadow:0 3px 0 #94a3b8,0 4px 6px rgba(0,0,0,0.85),inset 0 1px 1px rgba(255,255,255,0.45)!important;--btn-shadow-active:0 0 0 #94a3b8,inset 0 2px 5px rgba(0,0,0,0.9)!important;--btn-active-transform:translateY(2px)!important;}' +\n");
        js.append("        'html[data-skin=\"whiteline\"] .btn:active{background:linear-gradient(180deg,#181a1e 0%,#0d0e11 100%)!important;color:#38bdf8!important;}' +\n");
        js.append("        'html[data-skin=\"tron\"]{--ui-bg:radial-gradient(circle at 50% 12%,#0c2e36 0%,#06161a 65%,#02080a 100%)!important;--btn-bg:linear-gradient(180deg,#103c47 0%,#071f26 55%,#031014 100%)!important;--btn-color:#00ffff!important;--btn-active-color:#ffffff!important;--btn-border:1px solid #00ffff!important;--btn-radius:7px!important;--btn-shadow:0 3px 0 #008b8b,0 4px 7px rgba(0,0,0,0.85),inset 0 1px 1px rgba(180,255,255,0.45)!important;--btn-shadow-active:0 0 0 #008b8b,inset 0 2px 5px rgba(0,0,0,0.9)!important;--btn-active-transform:translateY(2px)!important;}' +\n");
        js.append("        'html[data-skin=\"tron\"] .btn:active{background:linear-gradient(180deg,#071f26 0%,#031014 100%)!important;color:#ffffff!important;box-shadow:0 0 12px rgba(0,255,255,0.5),inset 0 2px 5px rgba(0,0,0,0.9)!important;}' +\n");
        js.append("        'html[data-skin=\"neongreen\"]{--ui-bg:radial-gradient(circle at 50% 12%,#11330d 0%,#081906 65%,#030a02 100%)!important;--btn-bg:linear-gradient(180deg,#184212 0%,#0b2108 55%,#051104 100%)!important;--btn-color:#39ff14!important;--btn-active-color:#ffffff!important;--btn-border:1px solid #39ff14!important;--btn-radius:7px!important;--btn-shadow:0 3px 0 #1b8a08,0 4px 7px rgba(0,0,0,0.85),inset 0 1px 1px rgba(190,255,180,0.45)!important;--btn-shadow-active:0 0 0 #1b8a08,inset 0 2px 5px rgba(0,0,0,0.9)!important;--btn-active-transform:translateY(2px)!important;}' +\n");
        js.append("        'html[data-skin=\"neongreen\"] .btn:active{background:linear-gradient(180deg,#0b2108 0%,#051104 100%)!important;color:#ffffff!important;box-shadow:0 0 12px rgba(57,255,20,0.5),inset 0 2px 5px rgba(0,0,0,0.9)!important;}' +\n");
        js.append("        'html[data-skin=\"amber\"]{--ui-bg:radial-gradient(circle at 50% 12%,#332406 0%,#1a1203 65%,#0a0701 100%)!important;--btn-bg:linear-gradient(180deg,#422f08 0%,#211704 55%,#120c02 100%)!important;--btn-color:#ffb000!important;--btn-active-color:#ffffff!important;--btn-border:1px solid #ffb000!important;--btn-radius:7px!important;--btn-shadow:0 3px 0 #996900,0 4px 7px rgba(0,0,0,0.85),inset 0 1px 1px rgba(255,230,170,0.45)!important;--btn-shadow-active:0 0 0 #996900,inset 0 2px 5px rgba(0,0,0,0.9)!important;--btn-active-transform:translateY(2px)!important;}' +\n");
        js.append("        'html[data-skin=\"amber\"] .btn:active{background:linear-gradient(180deg,#211704 0%,#120c02 100%)!important;color:#ffffff!important;box-shadow:0 0 12px rgba(255,176,0,0.5),inset 0 2px 5px rgba(0,0,0,0.9)!important;}' +\n");
        js.append("        'html[data-scanner-lite=\"true\"] .scanner-display{height:470px!important;}' +\n");
        js.append("        'html[data-scanner-lite=\"true\"][data-fullscreen-skin=\"true\"] .scanner-display, html[data-scanner-lite=\"true\"][data-skin^=\"fs-\"] .scanner-display{flex:1 1 auto!important;height:auto!important;min-height:360px!important;}' +\n");
        js.append("        'html[data-scanner-lite=\"true\"] .buttons-box, html[data-scanner-lite=\"true\"] .top-btn-wrapper, html[data-scanner-lite=\"true\"] .keypads-wrapper{gap:7px!important;}' +\n");
        js.append("        'html[data-scanner-lite=\"true\"] .top-right-group{height:40px!important;gap:7px!important;}' +\n");
        js.append("        'html[data-scanner-lite=\"true\"] .top-right-group .btn{font-size:12px!important;}' +\n");
        js.append("        'html[data-scanner-lite=\"true\"] .scanner-nav-6{grid-template-columns:repeat(3,minmax(0,1fr))!important;height:40px!important;gap:7px!important;}' +\n");
        js.append("        'html[data-scanner-lite=\"true\"] .scanner-nav-6 .btn{font-size:12px!important;font-weight:900!important;letter-spacing:0.5px!important;}' +\n");
        js.append("        '#btn-scanner-dsp.nr-med, #btn-lite-dsp.nr-med{border-color:#38bdf8!important;color:#e0f2fe!important;box-shadow:0 0 8px rgba(56,189,248,0.45)!important;}' +\n");
        js.append("        '#btn-scanner-dsp.nr-max, #btn-lite-dsp.nr-max{border-color:#10b981!important;color:#d1fae5!important;box-shadow:0 0 10px rgba(16,185,129,0.55)!important;}' +\n");
        js.append("        '#btn-scanner-dsp.dsp-bank-byp, #btn-lite-dsp.dsp-bank-byp{opacity:0.55!important;border-style:dashed!important;}' +\n");
        js.append("        '#btn-lite-dsp{display:none!important;}' +\n");
        js.append("        'html[data-scanner-lite=\"true\"] #proscan-login-open, html[data-scanner-lite=\"true\"] #btn-brand-open, html[data-scanner-lite=\"true\"] #btn-scanner-dsp, html[data-scanner-lite=\"true\"] .essential-controls .lo-btn{display:none!important;}' +\n");
        js.append("        'html[data-scanner-lite=\"true\"] #btn-lite-dsp{display:flex!important;}' +\n");
        js.append("        'html[data-scanner-lite=\"true\"] .essential-controls > *:nth-child(n+5){display:none!important;}' +\n");
        js.append("        'html[data-scanner-lite=\"true\"] .essential-controls{grid-template-columns:repeat(3,minmax(0,1fr))!important;grid-auto-rows:44px!important;gap:7px!important;}' +\n");
        js.append("        'html[data-scanner-lite=\"true\"] .essential-controls > .btn{font-size:13px!important;font-weight:900!important;letter-spacing:0.5px!important;}' +\n");
        js.append("        'html[data-scanner-lite=\"true\"] .numpad > *:nth-child(10), html[data-scanner-lite=\"true\"] .numpad > *:nth-child(12){display:none!important;}' +\n");
        js.append("        'html[data-scanner-lite=\"true\"] .numpad{grid-template-columns:repeat(5,minmax(0,1fr))!important;grid-auto-rows:44px!important;gap:7px!important;}' +\n");
        js.append("        'html[data-scanner-lite=\"true\"] .numpad .btn{font-size:17px!important;font-weight:900!important;}' +\n");
        js.append("        '@media (orientation: landscape) and (max-height: 540px){' +\n");
        js.append("          '#device-wrapper{width:96vw!important;max-width:96vw!important;height:94dvh!important;max-height:94dvh!important;}' +\n");
        js.append("          '#custom-scanner-ui{display:grid!important;grid-template-columns:1.08fr 1fr!important;grid-template-rows:auto 1fr!important;gap:6px 12px!important;padding:10px 14px!important;height:100%!important;overflow:hidden!important;}' +\n");
        js.append("          '.scanner-display, html[data-scanner-lite=\"true\"] .scanner-display{grid-column:1!important;grid-row:1 / span 2!important;height:100%!important;min-height:0!important;}' +\n");
        js.append("          '#custom-imgd{max-height:92px!important;}' +\n");
        js.append("          '.top-controls-container{grid-column:2!important;grid-row:1!important;height:34px!important;}' +\n");
        js.append("          '.buttons-box{grid-column:2!important;grid-row:2!important;height:100%!important;min-height:0!important;padding:6px!important;gap:5px!important;justify-content:space-between!important;}' +\n");
        js.append("          '.top-btn-wrapper{gap:4px!important;}' +\n");
        js.append("          '.top-right-group, html[data-scanner-lite=\"true\"] .top-right-group{height:26px!important;}' +\n");
        js.append("          '.scanner-nav-6{height:25px!important;gap:3px!important;}' +\n");
        js.append("          'html[data-scanner-lite=\"true\"] .scanner-nav-6{height:30px!important;gap:5px!important;}' +\n");
        js.append("          'html[data-scanner-lite=\"true\"] .scanner-nav-6 .btn{font-size:10px!important;}' +\n");
        js.append("          '.keypads-wrapper{flex-direction:row!important;gap:6px!important;flex:1!important;min-height:0!important;}' +\n");
        js.append("          'html[data-scanner-lite=\"true\"] .keypads-wrapper{flex-direction:column!important;gap:5px!important;}' +\n");
        js.append("          '.keypad-half{flex:1!important;height:100%!important;}' +\n");
        js.append("          'html[data-scanner-lite=\"true\"] .keypad-half:first-child{flex:0 0 34px!important;height:34px!important;}' +\n");
        js.append("          'html[data-scanner-lite=\"true\"] .keypad-half:last-child{flex:1 1 auto!important;height:auto!important;}' +\n");
        js.append("          '.essential-controls, .numpad, html[data-scanner-lite=\"true\"] .essential-controls, html[data-scanner-lite=\"true\"] .numpad{height:100%!important;grid-auto-rows:1fr!important;gap:4px!important;}' +\n");
        js.append("          'html[data-scanner-lite=\"true\"] .numpad{grid-template-columns:repeat(5,minmax(0,1fr))!important;gap:5px!important;}' +\n");
        js.append("          '.essential-controls > .btn, html[data-scanner-lite=\"true\"] .essential-controls > .btn{font-size:9px!important;letter-spacing:0!important;}' +\n");
        js.append("          '.essential-controls .scroll-btn, .essential-controls .split-btn-group .btn, html[data-scanner-lite=\"true\"] .essential-controls .scroll-btn{font-size:7.5px!important;}' +\n");
        js.append("          '.numpad .btn, html[data-scanner-lite=\"true\"] .numpad .btn{font-size:13px!important;}' +\n");
        js.append("        '}' +\n");
        /* Firestick / TV-only balanced button sizing (Lite + Non-Lite) & clean zero-effect display */
        js.append("        'html[data-tv-device=\"true\"] .scanner-display::before, html[data-tv-device=\"true\"] .scanner-display::after, html[data-tv-device=\"true\"] #custom-scanner-ui::after{display:none!important;opacity:0!important;content:none!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"] #btn-wake-toggle, html[data-tv-device=\"true\"] #btn-hardware-min, html[data-tv-device=\"true\"] #scanner-bat-hud{display:none!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"] .scanner-display{filter:none!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"] #custom-scanner-ui{display:grid!important;grid-template-columns:1.08fr 1fr!important;grid-template-rows:auto 1fr!important;gap:6px 12px!important;padding:10px 14px!important;height:100%!important;overflow:hidden!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"] .scanner-display, html[data-tv-device=\"true\"][data-scanner-lite=\"true\"] .scanner-display, html[data-tv-device=\"true\"][data-scanner-lite=\"true\"][data-fullscreen-skin=\"true\"] .scanner-display, html[data-tv-device=\"true\"][data-scanner-lite=\"true\"][data-skin^=\"fs-\"] .scanner-display{grid-column:1!important;grid-row:1 / span 2!important;height:100%!important;min-height:0!important;flex:none!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"] .top-controls-container{grid-column:2!important;grid-row:1!important;height:36px!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"] .buttons-box{grid-column:2!important;grid-row:2!important;height:100%!important;min-height:0!important;display:flex!important;flex-direction:column!important;gap:8px!important;padding:8px!important;justify-content:stretch!important;}' +\n");
        /* Firestick LITE mode: 5 perfectly equal rows (POWER/SOUND/TOOLS, ARCHIVE/RADIO/LITE, HOLD/DSP/SCAN, 1..5, 6..0) */
        js.append("        'html[data-tv-device=\"true\"][data-scanner-lite=\"true\"] .top-btn-wrapper{flex:2 1 0!important;display:flex!important;flex-direction:column!important;gap:8px!important;min-height:0!important;height:auto!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"][data-scanner-lite=\"true\"] .top-right-group{flex:1 1 0!important;height:auto!important;min-height:0!important;gap:8px!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"][data-scanner-lite=\"true\"] .scanner-nav-6{flex:1 1 0!important;height:auto!important;min-height:0!important;gap:8px!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"][data-scanner-lite=\"true\"] .keypads-wrapper{flex:3 1 0!important;flex-direction:column!important;gap:8px!important;min-height:0!important;height:auto!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"][data-scanner-lite=\"true\"] .keypad-half:first-child{flex:1 1 0!important;height:auto!important;min-height:0!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"][data-scanner-lite=\"true\"] .keypad-half:last-child{flex:2 1 0!important;height:auto!important;min-height:0!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"][data-scanner-lite=\"true\"] .essential-controls, html[data-tv-device=\"true\"][data-scanner-lite=\"true\"] .numpad{height:100%!important;grid-auto-rows:1fr!important;gap:8px!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"][data-scanner-lite=\"true\"] .top-right-group .btn, html[data-tv-device=\"true\"][data-scanner-lite=\"true\"] .scanner-nav-6 .btn, html[data-tv-device=\"true\"][data-scanner-lite=\"true\"] .essential-controls > .btn{font-size:13px!important;font-weight:900!important;letter-spacing:0.4px!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"][data-scanner-lite=\"true\"] .numpad .btn{font-size:14px!important;font-weight:900!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"][data-scanner-lite=\"true\"] .num-digit{font-size:16px!important;line-height:1.05!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"][data-scanner-lite=\"true\"] .num-bank{font-size:8.5px!important;margin-top:2px!important;opacity:0.92!important;}' +\n");
        /* Firestick NON-LITE mode: 6 perfectly equal rows (2 top rows + 4 keypad rows) */
        js.append("        'html[data-tv-device=\"true\"]:not([data-scanner-lite=\"true\"]) .top-btn-wrapper{flex:2 1 0!important;display:flex!important;flex-direction:column!important;gap:6px!important;min-height:0!important;height:auto!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"]:not([data-scanner-lite=\"true\"]) .top-right-group{flex:1 1 0!important;height:auto!important;min-height:0!important;gap:6px!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"]:not([data-scanner-lite=\"true\"]) .scanner-nav-6{flex:1 1 0!important;height:auto!important;min-height:0!important;gap:5px!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"]:not([data-scanner-lite=\"true\"]) .keypads-wrapper{flex:4 1 0!important;flex-direction:row!important;gap:7px!important;min-height:0!important;height:auto!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"]:not([data-scanner-lite=\"true\"]) .keypad-half{flex:1 1 0!important;height:100%!important;min-height:0!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"]:not([data-scanner-lite=\"true\"]) .essential-controls, html[data-tv-device=\"true\"]:not([data-scanner-lite=\"true\"]) .numpad{height:100%!important;grid-auto-rows:1fr!important;gap:6px!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"]:not([data-scanner-lite=\"true\"]) .essential-controls .split-btn-group, html[data-tv-device=\"true\"]:not([data-scanner-lite=\"true\"]) .essential-controls .split-btn-group .btn{height:100%!important;min-height:0!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"]:not([data-scanner-lite=\"true\"]) .top-right-group .btn, html[data-tv-device=\"true\"]:not([data-scanner-lite=\"true\"]) .scanner-nav-6 .btn, html[data-tv-device=\"true\"]:not([data-scanner-lite=\"true\"]) .essential-controls > .btn{font-size:10.5px!important;font-weight:800!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"]:not([data-scanner-lite=\"true\"]) .numpad .btn{font-size:11.5px!important;font-weight:800!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"]:not([data-scanner-lite=\"true\"]) .num-digit{font-size:13px!important;line-height:1.0!important;}' +\n");
        js.append("        'html[data-tv-device=\"true\"]:not([data-scanner-lite=\"true\"]) .num-bank{font-size:7px!important;margin-top:1px!important;}' +\n");
        js.append("        '.buttons-box{border:1px solid rgba(0,0,0,0.48)!important;border-radius:12px!important;padding:8px!important;gap:8px!important;background:rgba(0,0,0,0.22)!important;box-shadow:inset 0 2px 6px rgba(0,0,0,0.75),0 1px 0 rgba(255,255,255,0.09)!important;}' +\n");
        js.append("        '.scanner-display .log-container{display:flex!important;flex-direction:column!important;overflow:hidden!important;}' +\n");
        js.append("        '#mini-log-table{display:flex!important;flex-direction:column!important;height:100%!important;width:100%!important;}' +\n");
        js.append("        '#mini-log-table thead{flex:0 0 auto!important;display:table!important;width:100%!important;table-layout:fixed!important;background:transparent!important;}' +\n");
        js.append("        '#mini-log-table thead th{background:transparent!important;position:static!important;}' +\n");
        js.append("        '#mini-log-table tbody{flex:1 1 auto!important;display:block!important;overflow-y:auto!important;overflow-x:hidden!important;width:100%!important;scrollbar-width:thin!important;scrollbar-color:var(--log-header-text) transparent!important;}' +\n");
        js.append("        '#mini-log-table tbody::-webkit-scrollbar{width:4px!important;}' +\n");
        js.append("        '#mini-log-table tbody::-webkit-scrollbar-thumb{background:var(--log-header-text)!important;border-radius:2px!important;}' +\n");
        js.append("        '#mini-log-table tbody tr{display:table!important;width:100%!important;table-layout:fixed!important;cursor:pointer;}' +\n");
        js.append("        '#mini-log-table tbody tr:active{background:rgba(255,255,255,0.15)!important;}' +\n");
        js.append("        '.freq-hit-badge, #mini-log-table .freq-hit-badge, #mini-log-table td:nth-child(5) .freq-hit-badge, #mini-log-table td:nth-child(5) span[class*=\"hit\"], #mini-log-table td:nth-child(5) span[class*=\"badge\"]{display:none!important;visibility:hidden!important;width:0!important;height:0!important;padding:0!important;margin:0!important;border:none!important;overflow:hidden!important;font-size:0!important;}' +\n");
        js.append("        '#mini-log-table th,#mini-log-table td{padding:3.5px 2px 3.5px 4px!important;}' +\n");
        js.append("        '#mini-log-table th:nth-child(1),#mini-log-table td:nth-child(1){width:19%!important;}' +\n");
        js.append("        '#mini-log-table th:nth-child(2),#mini-log-table td:nth-child(2){width:20%!important;}' +\n");
        js.append("        '#mini-log-table th:nth-child(3),#mini-log-table td:nth-child(3){width:13%!important;}' +\n");
        js.append("        '#mini-log-table th:nth-child(4),#mini-log-table td:nth-child(4){width:14%!important;}' +\n");
        js.append("        '#mini-log-table th:nth-child(5),#mini-log-table td:nth-child(5){width:34%!important;}' +\n");
        js.append("        '#btn-wake-toggle, #btn-voice-toggle, #btn-hardware-min, #btn-hardware-exit{display:inline-flex!important;flex-direction:column!important;align-items:center!important;justify-content:center!important;gap:2px!important;background:transparent!important;border:none!important;padding:0!important;margin:0 1px!important;cursor:pointer!important;touch-action:manipulation!important;box-shadow:none!important;}' +\n");
        js.append("        '#btn-wake-toggle > *:not(.sq-hw-cap):not(.sq-hw-lbl), #btn-voice-toggle > *:not(.sq-hw-cap):not(.sq-hw-lbl){display:none!important;}' +\n");
        js.append("        '.sq-hw-cap{width:28px!important;height:22px!important;border-radius:5px!important;background:linear-gradient(180deg,#262a30 0%,#14171a 100%)!important;border:1.5px solid #090a0c!important;box-shadow:0 2px 4px rgba(0,0,0,0.85),inset var(--btn-hl-x,0px) var(--btn-hl-y,1px) 1px rgba(255,255,255,0.28)!important;display:flex!important;align-items:center!important;justify-content:center!important;transition:all 0.2s ease!important;position:relative!important;}' +\n");
        js.append("        '.sq-hw-cap::after{content:\"\"!important;width:12px!important;height:4px!important;border-radius:2px!important;background:#334155!important;box-shadow:inset 0 1px 2px rgba(0,0,0,0.8)!important;transition:all 0.2s ease!important;}' +\n");
        js.append("        '.sq-hw-lbl{font-family:\"JetBrains Mono\",monospace!important;font-size:7px!important;font-weight:900!important;letter-spacing:0.4px!important;color:var(--toggle-color,#94a3b8)!important;line-height:1!important;}' +\n");
        js.append("        '#btn-wake-toggle:active .sq-hw-cap, #btn-voice-toggle:active .sq-hw-cap, #btn-hardware-min:active .sq-hw-cap, #btn-hardware-exit:active .sq-hw-cap{transform:translateY(1.5px)!important;}' +\n");
        js.append("        '#btn-wake-toggle.active .sq-hw-cap{background:linear-gradient(180deg,#10b981 0%,#047857 100%)!important;border-color:#6ee7b7!important;box-shadow:0 0 10px rgba(16,185,129,0.85),0 0 18px rgba(16,185,129,0.45),inset 0 1px 2px rgba(255,255,255,0.65)!important;}' +\n");
        js.append("        '#btn-wake-toggle.active .sq-hw-cap::after{background:#ecfdf5!important;box-shadow:0 0 6px #ffffff!important;}' +\n");
        js.append("        '#btn-voice-toggle.active .sq-hw-cap{background:linear-gradient(180deg,#0ea5e9 0%,#0369a1 100%)!important;border-color:#7dd3fc!important;box-shadow:0 0 10px rgba(14,165,233,0.85),0 0 18px rgba(14,165,233,0.45),inset 0 1px 2px rgba(255,255,255,0.65)!important;}' +\n");
        js.append("        '#btn-voice-toggle.active .sq-hw-cap::after{background:#f0f9ff!important;box-shadow:0 0 6px #ffffff!important;}' +\n");
        js.append("        '#btn-hardware-min.active .sq-hw-cap{background:linear-gradient(180deg,#f59e0b 0%,#b45309 100%)!important;border-color:#fcd34d!important;box-shadow:0 0 9px rgba(245,158,11,0.8),0 0 16px rgba(245,158,11,0.4),inset 0 1px 2px rgba(255,255,255,0.65)!important;}' +\n");
        js.append("        '#btn-hardware-min.active .sq-hw-cap::after{background:#fffbeb!important;box-shadow:0 0 6px #ffffff!important;}' +\n");
        js.append("        '#btn-hardware-exit.active .sq-hw-cap{background:linear-gradient(180deg,#ef4444 0%,#b91c1c 100%)!important;border-color:#fca5a5!important;box-shadow:0 0 10px rgba(239,68,68,0.85),0 0 18px rgba(239,68,68,0.45),inset 0 1px 2px rgba(255,255,255,0.6)!important;}' +\n");
        js.append("        '#btn-hardware-exit.active .sq-hw-cap::after{background:#fef2f2!important;box-shadow:0 0 6px #ffffff!important;}' +\n");
        js.append("        '#sig-meter-host{display:inline-flex;align-items:center;justify-content:center;width:118px;height:23px;background:rgba(6,8,12,0.82);border:1px solid rgba(255,255,255,0.16);border-radius:5px;padding:2px 5px;box-shadow:inset 0 2px 4px rgba(0,0,0,0.9),0 1px 0 rgba(255,255,255,0.1);position:relative;overflow:hidden;pointer-events:auto;cursor:pointer;}' +\n");
        js.append("        '.sm-mode{display:none;width:100%;height:100%;align-items:center;justify-content:space-between;}' +\n");
        js.append("        '.sm-mode.active{display:flex;}' +\n");
        js.append("        '.sm-lbl{font-family:\"JetBrains Mono\",monospace;font-size:7.5px;font-weight:900;color:#38bdf8;letter-spacing:0.3px;margin-right:3px;flex-shrink:0;}' +\n");
        js.append("        '.sm-bar-wrap{display:flex;align-items:center;gap:2px;flex:1;height:11px;justify-content:space-between;}' +\n");
        js.append("        '.sm-seg{flex:1;height:100%;border-radius:1px;background:#1e293b;transition:background 0.04s linear;}' +\n");
        js.append("        '.sm-vu-wrap{width:100%;height:100%;background:linear-gradient(90deg,#fef9c3 0%,#fde047 68%,#f59e0b 100%);border-radius:3px;position:relative;overflow:hidden;border:1px solid #000;box-shadow:inset 0 1px 3px rgba(0,0,0,0.45);}' +\n");
        js.append("        '.sm-vu-wrap::after{content:\"\";position:absolute;left:4px;right:4px;bottom:1px;height:5px;border-bottom:1.5px solid #0f172a;background:repeating-linear-gradient(90deg,#0f172a 0px,#0f172a 2px,transparent 2px,transparent 8px);opacity:0.9;z-index:1;pointer-events:none;}' +\n");
        js.append("        '.sm-vu-scale{position:absolute;top:1px;left:4px;right:4px;font-family:monospace;font-size:6.5px;font-weight:900;color:#0f172a;display:flex;justify-content:space-between;line-height:1;z-index:2;pointer-events:none;}' +\n");
        js.append("        '#sm-vu-needle{position:absolute;top:0;bottom:0;left:3px;width:2.5px;background:#dc2626;border-radius:1px;box-shadow:0 0 4px rgba(220,38,38,0.9),1px 0 2px rgba(0,0,0,0.6);transition:left 0.14s ease-out;z-index:3;}' +\n");
        js.append("        '.sm-spec-wrap{display:flex;align-items:flex-end;justify-content:space-between;gap:2px;width:100%;height:15px;padding-top:1px;}' +\n");
        js.append("        '.sm-spec-bar{flex:1;height:2px;background:linear-gradient(180deg,#ef4444 0%,#facc15 35%,#22c55e 100%);border-radius:1px 1px 0 0;transition:height 0.04s linear;}' +\n");
        js.append("        '#sm-scope-canvas{width:100%;height:16px;display:block;}' +\n");
        js.append("        '.sm-dig-wrap{display:flex;align-items:center;justify-content:space-between;width:100%;gap:4px;font-family:\"JetBrains Mono\",monospace;}' +\n");
        js.append("        '#sm-dig-txt{font-size:8.5px;font-weight:900;color:#39ff14;min-width:46px;text-align:left;letter-spacing:-0.3px;}' +\n");
        js.append("        '.sm-peak-track{flex:1;height:8px;background:#0f172a;border:1px solid #334155;border-radius:4px;overflow:hidden;position:relative;}' +\n");
        js.append("        '#sm-peak-fill{height:100%;width:0%;background:linear-gradient(90deg,#22c55e 0%,#facc15 65%,#ef4444 100%);transition:width 0.14s ease-out;}' +\n");
        js.append("        '#display-clock-hud{position:absolute!important;top:6px!important;left:10px!important;right:auto!important;z-index:3!important;}' +\n");
        js.append("        '#scanner-bat-hud{position:absolute!important;top:6px!important;right:9px!important;left:auto!important;z-index:3!important;font-family:\"JetBrains Mono\",monospace!important;font-size:10px!important;font-weight:700!important;letter-spacing:0.8px!important;color:var(--log-text)!important;opacity:0.88;pointer-events:none;display:inline-flex!important;align-items:center!important;line-height:1;transition:opacity 0.3s ease,color 0.3s ease;}' +\n");
        js.append("        '#scanner-bat-hud *{font-family:inherit!important;font-size:inherit!important;font-weight:inherit!important;letter-spacing:inherit!important;line-height:inherit!important;}' +\n");
        js.append("        '#scanner-bat-txt{color:inherit!important;}' +\n");
        js.append("        '#scanner-bat-hud.disconnected{opacity:0!important;}' +\n");
        js.append("        '#scanner-conn-hud{position:absolute!important;top:6px!important;left:50%!important;transform:translateX(-50%)!important;z-index:4!important;display:inline-flex!important;align-items:center!important;padding:0 4px!important;margin:0!important;border:none!important;border-radius:0!important;background:transparent!important;box-shadow:none!important;font-family:\"JetBrains Mono\",monospace!important;font-size:10px!important;font-weight:700!important;letter-spacing:0.8px!important;color:var(--log-text)!important;opacity:0.88;pointer-events:auto!important;cursor:pointer!important;line-height:1!important;transition:opacity 0.3s ease,color 0.3s ease!important;}' +\n");
        js.append("        '#scanner-conn-hud:active{opacity:0.45!important;}' +\n");
        js.append("        '#scanner-conn-hud.disconnected{opacity:0!important;pointer-events:none!important;}' +\n");
        js.append("        '#scanner-conn-txt{color:inherit!important;font-family:inherit!important;font-size:inherit!important;font-weight:inherit!important;letter-spacing:inherit!important;line-height:inherit!important;}' +\n");
        js.append("        'html.tv-off .scanner-display #scanner-conn-hud, .scanner-display.tv-shutting-down #scanner-conn-hud{opacity:0!important;visibility:hidden!important;}' +\n");
        js.append("        '#scanner-radio-hud{display:none!important;align-items:center!important;justify-content:center!important;width:100%!important;flex:0 0 auto!important;padding:3px 6px 1px!important;margin:2px 0 0!important;border:none!important;border-top:1px solid var(--log-cell-border,rgba(0,0,0,0.22))!important;border-radius:0!important;background:transparent!important;box-shadow:none!important;font-family:\"JetBrains Mono\",monospace!important;font-size:10px!important;font-weight:800!important;letter-spacing:0.7px!important;color:var(--log-text)!important;opacity:0.9!important;cursor:pointer!important;pointer-events:auto!important;line-height:1.15!important;white-space:nowrap!important;overflow:hidden!important;text-overflow:ellipsis!important;}' +\n");
        js.append("        '#scanner-radio-hud.active{display:flex!important;}' +\n");
        js.append("        '#scanner-radio-hud:active{opacity:0.45!important;}' +\n");
        js.append("        '#scanner-radio-hud.disconnected, html.tv-off .scanner-display #scanner-radio-hud, .scanner-display.tv-shutting-down #scanner-radio-hud{display:none!important;}' +\n");
        js.append("        '#scanner-radio-txt{color:inherit!important;font-family:inherit!important;font-size:inherit!important;font-weight:inherit!important;letter-spacing:inherit!important;line-height:inherit!important;overflow:hidden!important;text-overflow:ellipsis!important;white-space:nowrap!important;}' +\n");
        js.append("        '#scanner-rec-alert-hud{display:none!important;position:absolute!important;bottom:22px!important;left:8px!important;right:8px!important;z-index:25!important;padding:5px 8px!important;border-radius:6px!important;background:rgba(153,27,27,0.95)!important;border:1.5px solid #fca5a5!important;color:#ffffff!important;font-family:\"JetBrains Mono\",monospace!important;font-size:9.5px!important;font-weight:900!important;letter-spacing:0.4px!important;text-align:center!important;box-shadow:0 4px 12px rgba(0,0,0,0.75)!important;cursor:pointer!important;}' +\n");
        js.append("        '#scanner-rec-alert-hud.active{display:block!important;}' +\n");
        js.append("        '.bat-icon-box{display:inline-block;width:13px;height:8px;border:1.4px solid currentColor;border-radius:2px;padding:1px;position:relative;vertical-align:middle;margin-right:4px;box-sizing:border-box;flex-shrink:0;}' +\n");
        js.append("        '.bat-icon-box::after{content:\"\";position:absolute;right:-3px;top:1px;width:1.5px;height:3px;background:currentColor;border-radius:0 1px 1px 0;}' +\n");
        js.append("        '.bat-icon-fill{display:block;height:100%;background:currentColor;width:80%;transition:width 0.3s ease;}';\n");
        js.append("      document.head.appendChild(st);\n");
        js.append("    } else if (existingSt && document.head.lastElementChild !== existingSt) {\n");
        js.append("      document.head.appendChild(existingSt);\n");
        js.append("    }\n");

        /* Always Clear Web_Server_User_HTML.htm's Duplicate logInterval Timer! */
        js.append("    try { if (typeof logInterval !== 'undefined') clearInterval(logInterval); } catch(e) {}\n");
        js.append("    try { if (typeof rxHoldTimeout !== 'undefined') clearTimeout(rxHoldTimeout); } catch(e) {}\n");
        js.append("    try { if (typeof rxPostLogTimeout !== 'undefined') clearTimeout(rxPostLogTimeout); } catch(e) {}\n");

        /* Global Native TTS Helper + <=1s Filter + Top-Row-Only Animation */
        js.append("    if (!window.__reliableLogAndSquelchHooked) {\n");
        js.append("      window.__reliableLogAndSquelchHooked = true;\n");
        js.append("      window.__lastRenderedIdsSig = '';\n");
        js.append("      window.__lastTopRowId = '';\n");
        js.append("      window.__lastSpokenRowKey = '';\n");
        js.append("      window.__rxTtsWaitTimer = null;\n");
        js.append("      window.__lastRealAudioMs = 0;\n");
        js.append("      window.__voiceEnergyFrames = 0;\n");

        /* Intercept Web_Server_User_HTML.htm's fetch('History Log.txt') so it can NEVER overwrite the log! */
        js.append("      if (window.fetch && !window.__fetchInterceptedForLog) {\n");
        js.append("        window.__fetchInterceptedForLog = true;\n");
        js.append("        var origFetch = window.fetch.bind(window);\n");
        js.append("        window.fetch = function(resource, init) {\n");
        js.append("          var urlStr = (typeof resource === 'string') ? resource : (resource && resource.url ? resource.url : '');\n");
        js.append("          if (urlStr.indexOf('History Log.txt') !== -1 || urlStr.indexOf('History%20Log.txt') !== -1) {\n");
        js.append("            if (window.AndroidApp && window.AndroidApp.requestNativeLogPoll) {\n");
        js.append("              window.AndroidApp.requestNativeLogPoll();\n");
        js.append("            }\n");
        js.append("            return new Promise(function() {});\n");
        js.append("          }\n");
        js.append("          return origFetch(resource, init);\n");
        js.append("        };\n");
        js.append("      }\n");

        /* Unified Single-Session RX -> WAIT_FOR_LOG -> TTS -> RADIO State Machine */
        js.append("      window.__rxTtsSession = { active:false, rxActive:false, rxStartWall:0, totalRxMs:0, waitTimer:null, settleTimer:null, freqs:{}, freqCount:0, channelName:'', clash:false, spoken:false };\n");
        js.append("      window.__clearRxTtsTimers = function() {\n");
        js.append("        var s = window.__rxTtsSession;\n");
        js.append("        clearTimeout(s.waitTimer); s.waitTimer = null;\n");
        js.append("        clearTimeout(s.settleTimer); s.settleTimer = null;\n");
        js.append("        clearTimeout(window.__rxTtsWaitTimer); window.__rxTtsWaitTimer = null;\n");
        js.append("      };\n");
        js.append("      window.__closeRxTtsSession = function() {\n");
        js.append("        window.__clearRxTtsTimers();\n");
        js.append("        var s = window.__rxTtsSession;\n");
        js.append("        s.active = false; s.rxActive = false; s.rxStartWall = 0; s.totalRxMs = 0;\n");
        js.append("        s.freqs = {}; s.freqCount = 0; s.channelName = ''; s.clash = false; s.spoken = false;\n");
        js.append("      };\n");
        js.append("      window.__trySpeakRxSession = function() {\n");
        js.append("        var s = window.__rxTtsSession;\n");
        js.append("        if (!s.active || s.rxActive || s.spoken) return;\n");
        js.append("        if (!(window.__voiceReadoutEnabled || window.__vOn)) {\n");
        js.append("          window.__closeRxTtsSession();\n");
        js.append("          return;\n");
        js.append("        }\n");
        js.append("        if (s.clash || s.freqCount > 1) {\n");
        js.append("          window.__closeRxTtsSession();\n");
        js.append("          if (window.AndroidApp && window.AndroidApp.cancelPendingRadioTts) window.AndroidApp.cancelPendingRadioTts();\n");
        js.append("          return;\n");
        js.append("        }\n");
        js.append("        if (s.freqCount === 1 && s.channelName) {\n");
        js.append("          clearTimeout(s.settleTimer);\n");
        js.append("          s.settleTimer = setTimeout(function() {\n");
        js.append("            var cur = window.__rxTtsSession;\n");
        js.append("            var rxEl = document.getElementById('rx-led');\n");
        js.append("            var rxLit = Boolean((rxEl && rxEl.classList.contains('active')) || window.__lastNotifiedRxState);\n");
        js.append("            if (!cur.active || cur.rxActive || rxLit || cur.spoken) return;\n");
        js.append("            if (cur.clash || cur.freqCount > 1) {\n");
        js.append("              window.__closeRxTtsSession();\n");
        js.append("              if (window.AndroidApp && window.AndroidApp.cancelPendingRadioTts) window.AndroidApp.cancelPendingRadioTts();\n");
        js.append("              return;\n");
        js.append("            }\n");
        js.append("            if ((window.__voiceReadoutEnabled || window.__vOn) && cur.channelName) {\n");
        js.append("              var speakName = cur.channelName;\n");
        js.append("              cur.spoken = true;\n");
        js.append("              window.__closeRxTtsSession();\n");
        js.append("              if (window.AndroidApp && window.AndroidApp.speakChannel) window.AndroidApp.speakChannel(speakName);\n");
        js.append("            }\n");
        js.append("          }, 220);\n");
        js.append("        }\n");
        js.append("      };\n");
        js.append("      window.__speakTextAfterRx = function(txt, immediate) {\n");
        js.append("        if (!window.AndroidApp || !txt) return;\n");
        js.append("        var clean = String(txt).trim();\n");
        js.append("        if (!clean) return;\n");
        js.append("        if (immediate) {\n");
        js.append("          window.AndroidApp.speakChannel(clean);\n");
        js.append("          return;\n");
        js.append("        }\n");
        js.append("        var rxEl = document.getElementById('rx-led');\n");
        js.append("        if ((rxEl && rxEl.classList.contains('active')) || window.__lastNotifiedRxState) return;\n");
        js.append("        if (window.__voiceReadoutEnabled || window.__vOn) window.AndroidApp.speakChannel(clean);\n");
        js.append("      };\n");

        js.append("      window.__lastHistoryTextCache = '';\n");
        js.append("      window.__replayCachedHistoryIfBlank = function() {\n");
        js.append("        if (!isDisplayOn) return;\n");
        js.append("        var tb = document.getElementById('mini-log-data');\n");
        js.append("        var isBlank = Boolean(tb && !tb.querySelector('tr[data-line-key]'));\n");
        js.append("        if (!isBlank) return;\n");
        js.append("        if (window.__lastHistoryTextCache) {\n");
        js.append("          window.__lastRenderedIdsSig = '';\n");
        js.append("          window.__onNativeHistoryLogText(window.__lastHistoryTextCache);\n");
        js.append("        } else if (window.AndroidApp && window.AndroidApp.requestFreshNativeLogPoll) {\n");
        js.append("          window.AndroidApp.requestFreshNativeLogPoll();\n");
        js.append("        }\n");
        js.append("      };\n");
        js.append("      window.__onNativeHistoryLogText = function(text) {\n");
        js.append("        isLogFetchInFlight = false;\n");
        js.append("        if (!text || text.toLowerCase().indexOf('<html') !== -1) return;\n");
        js.append("        window.__lastHistoryTextCache = text;\n");
        js.append("        var rawLines = text.trim().split('\\n').filter(function(l) { return (l.indexOf(',') !== -1 || l.indexOf('\\t') !== -1) && !l.trim().toLowerCase().startsWith('frequency'); });\n");
        js.append("        if (!rawLines.length) return;\n");
        js.append("        var counts = {}, validRows = [];\n");
        js.append("        for (var k = 0; k < rawLines.length; k++) {\n");
        js.append("          var rawL = rawLines[k], tabIdx = rawL.indexOf('\\t');\n");
        js.append("          var lNum = String(k + 1), dLine = rawL;\n");
        js.append("          if (tabIdx > 0 && /^\\d+$/.test(rawL.slice(0, tabIdx))) {\n");
        js.append("            lNum = rawL.slice(0, tabIdx);\n");
        js.append("            dLine = rawL.slice(tabIdx + 1);\n");
        js.append("          }\n");
        js.append("          var p = dLine.split(',');\n");
        js.append("          if (p.length < 5) continue;\n");
        js.append("          var fq = (p[0] || '---').trim(), tn = (p[1] || '').trim(), nm = (p[p.length - 1] || '---').trim(), du = '---', tr = '---';\n");
        js.append("          if (!fq || fq === '---') continue;\n");
        js.append("          for (var j = 0; j < p.length; j++) {\n");
        js.append("            var v = p[j].trim();\n");
        js.append("            if (/^\\d{2}:\\d{2}:\\d{2}$/.test(v)) du = v;\n");
        js.append("            else if (/^\\d{1,4}[\\/\\-]\\d{1,2}[\\/\\-]\\d{1,4}\\s+\\d{1,2}:\\d{2}(:\\d{2})?$/.test(v)) tr = v;\n");
        js.append("          }\n");
        js.append("          if (du.indexOf('00:') === 0) du = du.slice(3);\n");
        js.append("          var durSec = 0, dp = du.split(':');\n");
        js.append("          if (dp.length === 2) durSec = (parseInt(dp[0], 10) || 0) * 60 + (parseInt(dp[1], 10) || 0);\n");
        js.append("          else if (dp.length === 3) durSec = (parseInt(dp[0], 10) || 0) * 3600 + (parseInt(dp[1], 10) || 0) * 60 + (parseInt(dp[2], 10) || 0);\n");
        js.append("          if (durSec <= 1 || (durSec <= 2 && /^CC\\d/i.test(tn))) continue;\n");
        js.append("          counts[fq] = (counts[fq] || 0) + 1;\n");
        js.append("          var tp = tr.split(' '), tm = tp.length > 1 ? tp[tp.length - 1] : tr;\n");
        js.append("          validRows.push({\n");
        js.append("            lineKey: tr + '|' + fq + '|' + nm,\n");
        js.append("            tm: tm, fq: fq, tn: tn, du: du, nm: nm, hit: counts[fq]\n");
        js.append("          });\n");
        js.append("        }\n");
        js.append("        if (!validRows.length) return;\n");
        js.append("        var topRowObj = validRows[validRows.length - 1];\n");
        js.append("        var prevTopId = window.__lastTopRowId || '';\n");
        js.append("        var newRows = [];\n");
        js.append("        if (!isFirstLoad && prevTopId !== '' && topRowObj.lineKey !== prevTopId) {\n");
        js.append("          var foundPrev = false;\n");
        js.append("          for (var ni = validRows.length - 1; ni >= 0 && newRows.length < 12; ni--) {\n");
        js.append("            if (validRows[ni].lineKey === prevTopId) { foundPrev = true; break; }\n");
        js.append("            newRows.unshift(validRows[ni]);\n");
        js.append("          }\n");
        js.append("          if (!foundPrev) newRows = [topRowObj];\n");
        js.append("        }\n");
        js.append("        var isNewTopHit = newRows.length > 0;\n");
        js.append("        window.__lastTopRowId = topRowObj.lineKey;\n");
        js.append("        var html = '', idsSig = '', added = 0;\n");
        js.append("        for (var i = validRows.length - 1; i >= 0 && added < 25; i--) {\n");
        js.append("          var r = validRows[i];\n");
        js.append("          var showFxClass = (added === 0 && isNewTopHit);\n");
        js.append("          idsSig += r.lineKey + '|' + r.du + ';';\n");
        js.append("          html += '<tr class=\"' + (showFxClass ? 'new-log-row' : '') + '\" data-line-key=\"' + r.lineKey + '\"><td title=\"' + r.tm + '\">' + r.tm + '</td><td title=\"' + r.fq + '\">' + r.fq + '</td><td title=\"' + r.tn + '\">' + r.tn + '</td><td title=\"' + r.du + '\">' + r.du + '</td><td title=\"(Hit #' + r.hit + ') ' + r.nm + '\" data-hit-count=\"' + r.hit + '\"><span class=\"freq-hit-badge\" style=\"display:none\">×' + r.hit + '</span>' + r.nm + '</td></tr>';\n");
        js.append("          added++;\n");
        js.append("        }\n");
        js.append("        if (html && isDisplayOn) {\n");
        js.append("          var tb = document.getElementById('mini-log-data');\n");
        js.append("          if (tb && (isNewTopHit || window.__lastRenderedIdsSig !== idsSig || !tb.querySelector('tr[data-line-key]'))) {\n");
        js.append("            window.__lastRenderedIdsSig = idsSig;\n");
        js.append("            tb.innerHTML = html;\n");
        js.append("          }\n");
        js.append("        }\n");
        js.append("        if (isNewTopHit) {\n");
        js.append("          if (typeof triggerLogLight === 'function') triggerLogLight();\n");
        js.append("          if (window.__voiceReadoutEnabled || window.__vOn) {\n");
        js.append("            var sess = window.__rxTtsSession;\n");
        js.append("            if (sess.active) {\n");
        js.append("              for (var m = 0; m < newRows.length; m++) {\n");
        js.append("                var nr = newRows[m];\n");
        js.append("                var fKey = (nr.fq && nr.fq !== '---') ? nr.fq : nr.nm;\n");
        js.append("                var cName = (nr.nm && nr.nm !== '---') ? nr.nm : nr.fq;\n");
        js.append("                if (fKey && !sess.freqs[fKey]) { sess.freqs[fKey] = true; sess.freqCount++; }\n");
        js.append("                if (cName) sess.channelName = cName;\n");
        js.append("              }\n");
        js.append("              if (sess.freqCount > 1) sess.clash = true;\n");
        js.append("              if (!sess.rxActive) window.__trySpeakRxSession();\n");
        js.append("            } else {\n");
        js.append("              var radioDucking = Boolean(window.AndroidApp && window.AndroidApp.isRadioPlayingWithAutoDuck && window.AndroidApp.isRadioPlayingWithAutoDuck());\n");
        js.append("              if (!radioDucking) {\n");
        js.append("                var uniqFreqs = {}, uCount = 0, lastNm = '';\n");
        js.append("                for (var u = 0; u < newRows.length; u++) {\n");
        js.append("                  var ur = newRows[u];\n");
        js.append("                  var uFk = (ur.fq && ur.fq !== '---') ? ur.fq : ur.nm;\n");
        js.append("                  if (uFk && !uniqFreqs[uFk]) { uniqFreqs[uFk] = true; uCount++; }\n");
        js.append("                  lastNm = (ur.nm && ur.nm !== '---') ? ur.nm : ur.fq;\n");
        js.append("                }\n");
        js.append("                if (uCount === 1 && lastNm && topRowObj.lineKey !== window.__lastSpokenRowKey) {\n");
        js.append("                  window.__lastSpokenRowKey = topRowObj.lineKey;\n");
        js.append("                  window.__speakTextAfterRx(lastNm, false);\n");
        js.append("                }\n");
        js.append("              }\n");
        js.append("            }\n");
        js.append("          }\n");
        js.append("        }\n");
        js.append("        isFirstLoad = false;\n");
        js.append("      };\n");

        js.append("      window.updateMiniLog = function() {\n");
        js.append("        try { if (typeof logInterval !== 'undefined') clearInterval(logInterval); } catch(e) {}\n");
        js.append("        if (typeof isDisplayOn !== 'undefined' && !isDisplayOn && (typeof isConnected === 'undefined' || !isConnected)) return;\n");
        js.append("        if (window.AndroidApp && window.AndroidApp.requestNativeLogPoll) {\n");
        js.append("          window.AndroidApp.requestNativeLogPoll();\n");
        js.append("        }\n");
        js.append("      };\n");

        js.append("      window.detectAudio = function() {};\n");
        js.append("      window.__lastLogPollMs = 0;\n");
        js.append("      window.__lastActiveRxPushMs = 0;\n");
        js.append("      window.__bgTickSquelchAndLog = function() {\n");
        js.append("        var nowWall = Date.now();\n");
        js.append("        var led = document.getElementById('rx-led');\n");
        js.append("        var isRxCurrentlyLit = Boolean(led && led.classList.contains('active'));\n");
        js.append("        if ((isDisplayOn || isConnected) && !isRxCurrentlyLit && (nowWall - window.__lastLogPollMs >= 3000)) {\n");
        js.append("          window.__lastLogPollMs = nowWall;\n");
        js.append("          window.updateMiniLog();\n");
        js.append("        }\n");
        js.append("        var activeAn = window.analyser || (typeof analyser !== 'undefined' ? analyser : null);\n");
        js.append("        if (typeof isConnected === 'undefined' || !isConnected || !activeAn || typeof dataArray === 'undefined' || !dataArray) {\n");
        js.append("          if (led && led.classList.contains('active')) led.classList.remove('active');\n");
        js.append("          window.__voiceEnergyFrames = 0;\n");
        js.append("          if (window.__lastNotifiedRxState) {\n");
        js.append("            window.__lastNotifiedRxState = false;\n");
        js.append("            window.__closeRxTtsSession();\n");
        js.append("            if (window.AndroidApp && window.AndroidApp.notifyScannerRxWithDuration) {\n");
        js.append("              window.AndroidApp.notifyScannerRxWithDuration(false, false, 0);\n");
        js.append("            } else if (window.AndroidApp && window.AndroidApp.notifyScannerRx) {\n");
        js.append("              window.AndroidApp.notifyScannerRx(false, false);\n");
        js.append("            }\n");
        js.append("          }\n");
        js.append("          return;\n");
        js.append("        }\n");
        js.append("        if (window.audioContext && window.audioContext.state === 'suspended') {\n");
        js.append("          try { window.audioContext.resume(); } catch(e) {}\n");
        js.append("        }\n");
        js.append("        activeAn.getByteTimeDomainData(dataArray);\n");
        js.append("        var maxDev = 0, sumSq = 0;\n");
        js.append("        for (var i = 0; i < dataArray.length; i++) {\n");
        js.append("          var d = Math.abs(dataArray[i] - 128);\n");
        js.append("          if (d > maxDev) maxDev = d;\n");
        js.append("          sumSq += d * d;\n");
        js.append("        }\n");
        js.append("        var rms = Math.sqrt(sumSq / dataArray.length);\n");
        js.append("        var now = performance.now();\n");
        js.append("        if (maxDev >= 4 && rms >= 1.2) {\n");
        js.append("          window.__voiceEnergyFrames = (window.__voiceEnergyFrames || 0) + 1;\n");
        js.append("          var isKey = (now - lastScannerKeyTime) < 2200;\n");
        js.append("          if (rxSignalStartTime === 0) rxSignalStartTime = now;\n");
        js.append("          rxLastActiveTime = now;\n");
        js.append("          var reqMs = isKey ? 320 : 120;\n");
        js.append("          if ((now - rxSignalStartTime) >= reqMs && window.__voiceEnergyFrames >= 3) {\n");
        js.append("            window.__lastRealAudioMs = nowWall;\n");
        js.append("            if (led && !led.classList.contains('active')) led.classList.add('active');\n");
        js.append("            var vOn = Boolean(window.__voiceReadoutEnabled || window.__vOn);\n");
        js.append("            if (!window.__lastNotifiedRxState) {\n");
        js.append("              window.__lastNotifiedRxState = true;\n");
        js.append("              window.__lastActiveRxPushMs = nowWall;\n");
        js.append("              var sOn = window.__rxTtsSession;\n");
        js.append("              window.__clearRxTtsTimers();\n");
        js.append("              if (!sOn.active) {\n");
        js.append("                sOn.active = true; sOn.totalRxMs = 0; sOn.freqs = {}; sOn.freqCount = 0; sOn.channelName = ''; sOn.clash = false;\n");
        js.append("              }\n");
        js.append("              sOn.rxActive = true; sOn.rxStartWall = nowWall; sOn.spoken = false;\n");
        js.append("              if (window.AndroidApp && window.AndroidApp.notifyScannerRxWithDuration) {\n");
        js.append("                window.AndroidApp.notifyScannerRxWithDuration(true, vOn, 0);\n");
        js.append("              } else if (window.AndroidApp && window.AndroidApp.notifyScannerRx) {\n");
        js.append("                window.AndroidApp.notifyScannerRx(true, vOn);\n");
        js.append("              }\n");
        js.append("            } else if (nowWall - window.__lastActiveRxPushMs > 350) {\n");
        js.append("              window.__lastActiveRxPushMs = nowWall;\n");
        js.append("              if (window.AndroidApp && window.AndroidApp.notifyScannerRxWithDuration) {\n");
        js.append("                window.AndroidApp.notifyScannerRxWithDuration(true, vOn, 0);\n");
        js.append("              } else if (window.AndroidApp && window.AndroidApp.notifyScannerRx) {\n");
        js.append("                window.AndroidApp.notifyScannerRx(true, vOn);\n");
        js.append("              }\n");
        js.append("            }\n");
        js.append("          }\n");
        js.append("        } else {\n");
        js.append("          var silentMs = rxLastActiveTime > 0 ? (now - rxLastActiveTime) : 99999;\n");
        js.append("          if (silentMs > 160) { rxSignalStartTime = 0; window.__voiceEnergyFrames = 0; }\n");
        js.append("          if (silentMs >= 360) {\n");
        js.append("            if (led && led.classList.contains('active')) led.classList.remove('active');\n");
        js.append("            if (window.__lastNotifiedRxState) {\n");
        js.append("              window.__lastNotifiedRxState = false;\n");
        js.append("              window.__lastRealAudioMs = nowWall;\n");
        js.append("              window.__lastLogPollMs = nowWall;\n");
        js.append("              var vEnd = Boolean(window.__voiceReadoutEnabled || window.__vOn);\n");
        js.append("              var sOff = window.__rxTtsSession;\n");
        js.append("              var burstMs = sOff.rxStartWall > 0 ? Math.max(0, nowWall - sOff.rxStartWall) : 1500;\n");
        js.append("              sOff.totalRxMs = (sOff.totalRxMs || 0) + burstMs;\n");
        js.append("              var rxDurMs = sOff.totalRxMs;\n");
        js.append("              sOff.rxActive = false;\n");
        js.append("              if (window.AndroidApp && window.AndroidApp.notifyScannerRxWithDuration) {\n");
        js.append("                window.AndroidApp.notifyScannerRxWithDuration(false, vEnd, rxDurMs);\n");
        js.append("              } else if (window.AndroidApp && window.AndroidApp.notifyScannerRx) {\n");
        js.append("                window.AndroidApp.notifyScannerRx(false, vEnd);\n");
        js.append("              }\n");
        js.append("              if (!vEnd) {\n");
        js.append("                window.__closeRxTtsSession();\n");
        js.append("              } else if (sOff.clash || sOff.freqCount > 1) {\n");
        js.append("                window.__closeRxTtsSession();\n");
        js.append("                if (window.AndroidApp && window.AndroidApp.cancelPendingRadioTts) window.AndroidApp.cancelPendingRadioTts();\n");
        js.append("              } else {\n");
        js.append("                var wMs = (rxDurMs > 0 && rxDurMs < 500) ? 2000 : 5500;\n");
        js.append("                clearTimeout(sOff.waitTimer);\n");
        js.append("                sOff.waitTimer = setTimeout(function() { window.__closeRxTtsSession(); }, wMs);\n");
        js.append("                if (sOff.freqCount === 1) window.__trySpeakRxSession();\n");
        js.append("              }\n");
        js.append("            }\n");
        js.append("          }\n");
        js.append("        }\n");
        js.append("      };\n");
        js.append("      setInterval(window.__bgTickSquelchAndLog, 45);\n");
        js.append("    }\n");
        /* Symmetrical Center Slot: [ RX ] — [ S-METER ] — [ LOG ] */
        js.append("    var bSlot = document.getElementById('brand-logo-slot');\n");
        js.append("    if (bSlot && !document.getElementById('sig-meter-host')) {\n");
        js.append("      window.renderCustomBrand = function() {};\n");
        js.append("      var mShortNames = ['BAR', 'VU', 'EQ', 'SCP', 'dB'];\n");
        js.append("      var mHudNames   = ['S-BAR', 'VU DIAL', 'SPECTRUM', 'SCOPE', 'PEAK dB'];\n");
        js.append("      var nativeMeterPref = ").append(meterPref).append(";\n");
        js.append("      window.__sigMeterStyle = (nativeMeterPref >= 0) ? nativeMeterPref : (parseInt(localStorage.getItem('proscan_sig_meter_style_v1') || '0', 10) || 0);\n");
        js.append("      var segHtml = ''; for (var s=0; s<12; s++) segHtml += '<div class=\"sm-seg\"></div>';\n");
        js.append("      var specHtml = ''; for (var sp=0; sp<10; sp++) specHtml += '<div class=\"sm-spec-bar\"></div>';\n");
        js.append("      bSlot.innerHTML = '<div id=\"sig-meter-host\" title=\"Tap to cycle Signal Meter style\">' +\n");
        js.append("        '<div class=\"sm-mode\" id=\"sm-mode-0\"><span class=\"sm-lbl\">S</span><div class=\"sm-bar-wrap\" id=\"sm-led-bars\">' + segHtml + '</div></div>' +\n");
        js.append("        '<div class=\"sm-mode\" id=\"sm-mode-1\"><div class=\"sm-vu-wrap\"><div class=\"sm-vu-scale\"><span>S1</span><span>3</span><span>5</span><span>7</span><span>9</span><span style=\"color:#dc2626;\">+30</span></div><div id=\"sm-vu-needle\"></div></div></div>' +\n");
        js.append("        '<div class=\"sm-mode\" id=\"sm-mode-2\"><span class=\"sm-lbl\">EQ</span><div class=\"sm-spec-wrap\" id=\"sm-spec-bars\">' + specHtml + '</div></div>' +\n");
        js.append("        '<div class=\"sm-mode\" id=\"sm-mode-3\"><canvas id=\"sm-scope-canvas\" width=\"114\" height=\"16\"></canvas></div>' +\n");
        js.append("        '<div class=\"sm-mode\" id=\"sm-mode-4\"><div class=\"sm-dig-wrap\"><span id=\"sm-dig-txt\">S0 -98dB</span><div class=\"sm-peak-track\"><div id=\"sm-peak-fill\"></div></div></div></div>' +\n");
        js.append("      '</div>';\n");

        js.append("      var rxEl = document.getElementById('rx-led');\n");
        js.append("      var logEl = document.getElementById('log-led');\n");
        js.append("      var mHost = document.getElementById('sig-meter-host');\n");
        js.append("      if (rxEl && rxEl.parentNode && mHost) bSlot.insertBefore(rxEl.parentNode, mHost);\n");
        js.append("      if (logEl && logEl.parentNode && mHost) bSlot.appendChild(logEl.parentNode);\n");

        js.append("      window.__applySigMeterStyle = function(idx, showHudMsg) {\n");
        js.append("        window.__sigMeterStyle = ((idx % 5) + 5) % 5;\n");
        js.append("        localStorage.setItem('proscan_sig_meter_style_v1', String(window.__sigMeterStyle));\n");
        js.append("        if (window.AndroidApp && window.AndroidApp.setSigMeterStylePref) window.AndroidApp.setSigMeterStylePref(window.__sigMeterStyle);\n");
        js.append("        for (var m = 0; m < 5; m++) {\n");
        js.append("          var el = document.getElementById('sm-mode-' + m);\n");
        js.append("          if (el) el.classList.toggle('active', m === window.__sigMeterStyle);\n");
        js.append("        }\n");
        js.append("        var mBtn = document.getElementById('btn-brand-open');\n");
        js.append("        if (mBtn) mBtn.innerText = 'MTR: ' + mShortNames[window.__sigMeterStyle];\n");
        js.append("        if (showHudMsg && typeof showDisplayHud === 'function') {\n");
        js.append("          showDisplayHud('SIGNAL METER: ' + mHudNames[window.__sigMeterStyle], 1300);\n");
        js.append("        }\n");
        js.append("        if (window.__scheduleSaveLastLook) window.__scheduleSaveLastLook();\n");
        js.append("      };\n");

        js.append("      window.handleBrandCornerTap = function() {\n");
        js.append("        if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("        var bp = document.getElementById('proscan-brand-panel');\n");
        js.append("        if (bp) bp.hidden = true;\n");
        js.append("        window.__applySigMeterStyle((window.__sigMeterStyle || 0) + 1, true);\n");
        js.append("      };\n");

        js.append("      if (mHost) mHost.addEventListener('click', window.handleBrandCornerTap);\n");
        js.append("      window.__applySigMeterStyle(window.__sigMeterStyle, false);\n");

        js.append("      var smCarrierLvl = 0, smAudioLvl = 0, smAdaptiveMax = 14.0, smPhase = 0;\n");
        js.append("      function renderLiveScannerSignalMeter() {\n");
        js.append("        requestAnimationFrame(renderLiveScannerSignalMeter);\n");
        js.append("        var rawAud = 0;\n");
        js.append("        var rxLedEl = document.getElementById('rx-led');\n");
        js.append("        var isRxVoiceActive = Boolean(rxLedEl && rxLedEl.classList.contains('active'));\n");
        js.append("        var activeAn = window.analyser || (typeof analyser !== 'undefined' ? analyser : null);\n");
        js.append("        if (isRxVoiceActive && typeof isConnected !== 'undefined' && isConnected && activeAn && typeof dataArray !== 'undefined' && dataArray) {\n");
        js.append("          try {\n");
        js.append("            activeAn.getByteTimeDomainData(dataArray);\n");
        js.append("            var sumSq = 0, peak = 0;\n");
        js.append("            for (var i = 0; i < dataArray.length; i++) {\n");
        js.append("              var d = Math.abs(dataArray[i] - 128);\n");
        js.append("              if (d > peak) peak = d;\n");
        js.append("              sumSq += d * d;\n");
        js.append("            }\n");
        js.append("            var rms = Math.sqrt(sumSq / dataArray.length);\n");
        js.append("            var combined = (rms * 0.65) + (peak * 0.35);\n");
        js.append("            if (peak > 2 && combined > 1.5) {\n");
        js.append("              if (combined > smAdaptiveMax) smAdaptiveMax = combined;\n");
        js.append("              else smAdaptiveMax = Math.max(12.0, smAdaptiveMax * 0.9992);\n");
        js.append("              var noiseFloor = 1.4;\n");
        js.append("              var norm = (combined - noiseFloor) / Math.max(4.0, (smAdaptiveMax * 0.82) - noiseFloor);\n");
        js.append("              norm = Math.max(0, Math.min(1.0, norm));\n");
        js.append("              rawAud = Math.min(0.98, Math.pow(norm, 0.72));\n");
        js.append("            }\n");
        js.append("          } catch(e) {}\n");
        js.append("        }\n");
        js.append("        var targetCarrier = isRxVoiceActive ? Math.min(0.94, 0.82 + rawAud * 0.12 + Math.sin(smPhase * 0.4) * 0.015) : 0;\n");
        js.append("        smCarrierLvl += (targetCarrier - smCarrierLvl) * (targetCarrier > smCarrierLvl ? 0.16 : 0.10);\n");
        js.append("        if (smCarrierLvl < 0.01) smCarrierLvl = 0;\n");
        js.append("        smAudioLvl += (rawAud - smAudioLvl) * (rawAud > smAudioLvl ? 0.42 : 0.22);\n");
        js.append("        if (smAudioLvl < 0.015) smAudioLvl = 0;\n");

        js.append("        var stIdx = window.__sigMeterStyle || 0;\n");
        js.append("        if (stIdx === 0) {\n");
        js.append("          var activeSegs = smCarrierLvl < 0.03 ? 0 : Math.min(12, Math.ceil(smCarrierLvl * 12));\n");
        js.append("          var segs = document.querySelectorAll('#sm-led-bars .sm-seg');\n");
        js.append("          for (var k = 0; k < segs.length; k++) {\n");
        js.append("            if (k < activeSegs) {\n");
        js.append("              var col = k >= 9 ? '#ef4444' : (k >= 6 ? '#facc15' : '#22c55e');\n");
        js.append("              segs[k].style.background = col;\n");
        js.append("              segs[k].style.boxShadow = '0 0 4px ' + col;\n");
        js.append("            } else {\n");
        js.append("              segs[k].style.background = '#1e293b';\n");
        js.append("              segs[k].style.boxShadow = 'none';\n");
        js.append("            }\n");
        js.append("          }\n");
        js.append("        } else if (stIdx === 1) {\n");
        js.append("          var ndl = document.getElementById('sm-vu-needle');\n");
        js.append("          if (ndl) {\n");
        js.append("            var pct = Math.min(100, Math.max(0, smCarrierLvl * 100));\n");
        js.append("            ndl.style.left = 'calc(3px + ' + (pct * 0.92).toFixed(1) + '%)';\n");
        js.append("          }\n");
        js.append("        } else if (stIdx === 2) {\n");
        js.append("          var bars = document.querySelectorAll('#sm-spec-bars .sm-spec-bar');\n");
        js.append("          var hasFreq = (typeof isConnected !== 'undefined' && isConnected && activeAn && typeof freqArray !== 'undefined' && freqArray);\n");
        js.append("          if (hasFreq) { try { activeAn.getByteFrequencyData(freqArray); } catch(e) {} }\n");
        js.append("          for (var b = 0; b < bars.length; b++) {\n");
        js.append("            var h = 2;\n");
        js.append("            if (smAudioLvl >= 0.03) {\n");
        js.append("              var bell = Math.sin(((b + 1) / 11) * Math.PI);\n");
        js.append("              var wv = 0.55 + 0.45 * Math.sin(b * 0.8 + smPhase) * Math.cos(b * 0.4 - smPhase * 0.7);\n");
        js.append("              var binBoost = 0;\n");
        js.append("              if (hasFreq) {\n");
        js.append("                var bin = Math.min(freqArray.length - 1, 2 + b * 5);\n");
        js.append("                binBoost = (freqArray[bin] / 255.0) * 6.0;\n");
        js.append("              }\n");
        js.append("              h = Math.max(2, Math.min(15, Math.round(bell * wv * smAudioLvl * 16 + binBoost)));\n");
        js.append("            }\n");
        js.append("            bars[b].style.height = h + 'px';\n");
        js.append("          }\n");
        js.append("        } else if (stIdx === 3) {\n");
        js.append("          var cv = document.getElementById('sm-scope-canvas');\n");
        js.append("          if (cv) {\n");
        js.append("            var c = cv.getContext('2d');\n");
        js.append("            var W = cv.width, H = cv.height;\n");
        js.append("            c.clearRect(0, 0, W, H);\n");
        js.append("            c.strokeStyle = smAudioLvl >= 0.03 ? '#39ff14' : '#334155';\n");
        js.append("            c.lineWidth = 1.4;\n");
        js.append("            c.beginPath();\n");
        js.append("            for (var x = 0; x < W; x += 2) {\n");
        js.append("              var env = Math.sin((x / W) * Math.PI);\n");
        js.append("              var y = (H / 2) + Math.sin(x * 0.14 + smPhase) * Math.cos(x * 0.06 - smPhase * 0.5) * env * (smAudioLvl * (H * 0.48));\n");
        js.append("              if (x === 0) c.moveTo(x, y); else c.lineTo(x, y);\n");
        js.append("            }\n");
        js.append("            c.stroke();\n");
        js.append("          }\n");
        js.append("        } else if (stIdx === 4) {\n");
        js.append("          var dTxt = document.getElementById('sm-dig-txt');\n");
        js.append("          var pFill = document.getElementById('sm-peak-fill');\n");
        js.append("          if (dTxt) {\n");
        js.append("            if (smCarrierLvl < 0.03) {\n");
        js.append("              dTxt.innerText = 'S0 -98dB';\n");
        js.append("              dTxt.style.color = '#64748b';\n");
        js.append("            } else {\n");
        js.append("              var sUnit = Math.min(9, Math.max(1, Math.round(smCarrierLvl * 10)));\n");
        js.append("              var dbVal = -92 + Math.round(smCarrierLvl * 58);\n");
        js.append("              var plusStr = smCarrierLvl > 0.80 ? ('S9+' + Math.round((smCarrierLvl - 0.78) * 140)) : ('S' + sUnit + ' ' + dbVal + 'dB');\n");
        js.append("              dTxt.innerText = plusStr;\n");
        js.append("              dTxt.style.color = smCarrierLvl > 0.76 ? '#facc15' : '#39ff14';\n");
        js.append("            }\n");
        js.append("          }\n");
        js.append("          if (pFill) pFill.style.width = Math.min(100, Math.round(smCarrierLvl * 100)) + '%';\n");
        js.append("        }\n");
        js.append("        smPhase += isRxVoiceActive ? (0.14 + smAudioLvl * 0.28) : 0.02;\n");
        js.append("      }\n");
        js.append("      renderLiveScannerSignalMeter();\n");
        js.append("    }\n");

        js.append("    var oldGuideBtn = document.getElementById('btn-manual-open');\n");
        js.append("    if (oldGuideBtn) {\n");
        js.append("      var freshLiteBtn = document.createElement('button');\n");
        js.append("      freshLiteBtn.id = 'btn-lite-mode-custom';\n");
        js.append("      freshLiteBtn.className = 'btn';\n");
        js.append("      freshLiteBtn.type = 'button';\n");
        js.append("      oldGuideBtn.parentNode.replaceChild(freshLiteBtn, oldGuideBtn);\n");
        js.append("      var nativeLitePref = ").append(litePref).append(";\n");
        js.append("      window.__scannerLiteMode = (nativeLitePref >= 0) ? (nativeLitePref === 1) : (localStorage.getItem('proscan_scanner_lite_v1') === 'true');\n");
        js.append("      window.__applyScannerLiteMode = function(active, showHudMsg) {\n");
        js.append("        window.__scannerLiteMode = Boolean(active);\n");
        js.append("        localStorage.setItem('proscan_scanner_lite_v1', String(window.__scannerLiteMode));\n");
        js.append("        if (window.AndroidApp && window.AndroidApp.setScannerLitePref) window.AndroidApp.setScannerLitePref(window.__scannerLiteMode);\n");
        js.append("        document.documentElement.setAttribute('data-scanner-lite', window.__scannerLiteMode ? 'true' : 'false');\n");
        js.append("        var lb = document.getElementById('btn-lite-mode-custom');\n");
        js.append("        if (lb) {\n");
        js.append("          lb.classList.toggle('active', window.__scannerLiteMode);\n");
        js.append("          lb.innerText = window.__scannerLiteMode ? 'LITE OFF' : 'LITE: OFF';\n");
        js.append("        }\n");
        js.append("        if (showHudMsg && typeof showDisplayHud === 'function') {\n");
        js.append("          showDisplayHud('SCANNER LITE MODE: ' + (window.__scannerLiteMode ? 'ON' : 'OFF'), 1300);\n");
        js.append("        }\n");
        js.append("        if (window.__scheduleSaveLastLook) window.__scheduleSaveLastLook();\n");
        js.append("      };\n");
        js.append("      window.__applyScannerLiteMode(window.__scannerLiteMode, false);\n");
        js.append("      var liteLastClickMs = 0;\n");
        js.append("      freshLiteBtn.addEventListener('click', function(ev) {\n");
        js.append("        ev.preventDefault(); ev.stopPropagation(); ev.stopImmediatePropagation();\n");
        js.append("        var now = Date.now();\n");
        js.append("        if (now - liteLastClickMs < 280) return;\n");
        js.append("        liteLastClickMs = now;\n");
        js.append("        if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("        window.__applyScannerLiteMode(!window.__scannerLiteMode, true);\n");
        js.append("      }, true);\n");
        js.append("      freshLiteBtn.addEventListener('contextmenu', function(ev) {\n");
        js.append("        ev.preventDefault(); ev.stopPropagation(); ev.stopImmediatePropagation();\n");
        js.append("        liteLastClickMs = Date.now();\n");
        js.append("        if (navigator.vibrate) navigator.vibrate(35);\n");
        js.append("        if (window.AndroidApp && window.AndroidApp.openToolsMenu) window.AndroidApp.openToolsMenu();\n");
        js.append("        return false;\n");
        js.append("      }, true);\n");
        js.append("    }\n");

        js.append("    var dispBox = document.querySelector('.scanner-display');\n");
        js.append("    if (dispBox) {\n");
        js.append("      var batEl = document.getElementById('scanner-bat-hud');\n");
        js.append("      if (!batEl) {\n");
        js.append("        batEl = document.createElement('div');\n");
        js.append("        batEl.id = 'scanner-bat-hud';\n");
        js.append("        batEl.innerHTML = '<span class=\"bat-icon-box\"><span class=\"bat-icon-fill\" id=\"scanner-bat-fill\"></span></span><span id=\"scanner-bat-txt\">--%</span>';\n");
        js.append("        dispBox.appendChild(batEl);\n");
        js.append("      }\n");
        js.append("      window.__updateScannerBatteryHud = function() {\n");
        js.append("        try {\n");
        js.append("          var cEl = document.getElementById('display-clock-hud');\n");
        js.append("          var bEl = document.getElementById('scanner-bat-hud');\n");
        js.append("          if (bEl) {\n");
        js.append("            var isOff = cEl ? cEl.classList.contains('disconnected') : (typeof isDisplayOn !== 'undefined' && !isDisplayOn);\n");
        js.append("            bEl.classList.toggle('disconnected', Boolean(isOff));\n");
        js.append("          }\n");
        js.append("          if (window.AndroidApp && typeof window.AndroidApp.getBatteryStatus === 'function') {\n");
        js.append("            var bStr = window.AndroidApp.getBatteryStatus() || '';\n");
        js.append("            var bTxt = document.getElementById('scanner-bat-txt');\n");
        js.append("            var bFill = document.getElementById('scanner-bat-fill');\n");
        js.append("            if (bTxt && bStr) bTxt.innerText = bStr;\n");
        js.append("            if (bFill && bStr) {\n");
        js.append("              var num = parseInt(bStr.replace(/[^0-9]/g, ''), 10) || 0;\n");
        js.append("              bFill.style.width = Math.max(8, Math.min(100, num)) + '%';\n");
        js.append("            }\n");
        js.append("          }\n");
        js.append("        } catch(e) {}\n");
        js.append("      };\n");
        js.append("      window.__updateScannerBatteryHud();\n");
        js.append("      var connEl = document.getElementById('scanner-conn-hud');\n");
        js.append("      if (!connEl) {\n");
        js.append("        connEl = document.createElement('button');\n");
        js.append("        connEl.id = 'scanner-conn-hud'; connEl.type = 'button';\n");
        js.append("        connEl.title = 'Tap to reconnect audio';\n");
        js.append("        connEl.innerHTML = '<span id=\"scanner-conn-txt\">LOCAL</span>';\n");
        js.append("        connEl.addEventListener('click', function(ev) {\n");
        js.append("          ev.stopPropagation();\n");
        js.append("          if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("          if (typeof showDisplayHud === 'function') showDisplayHud('RECONNECTING AUDIO...', 1300);\n");
        js.append("          if (window.AndroidApp && window.AndroidApp.reconnectAudioNow) window.AndroidApp.reconnectAudioNow();\n");
        js.append("        });\n");
        js.append("        dispBox.appendChild(connEl);\n");
        js.append("      }\n");
        js.append("      window.__updateScannerConnHud = function(mode, aiOk) {\n");
        js.append("        try {\n");
        js.append("          var cEl = document.getElementById('display-clock-hud');\n");
        js.append("          var pill = document.getElementById('scanner-conn-hud');\n");
        js.append("          if (!pill) return;\n");
        js.append("          var isOff = cEl ? cEl.classList.contains('disconnected') : (typeof isDisplayOn !== 'undefined' && !isDisplayOn);\n");
        js.append("          pill.classList.toggle('disconnected', Boolean(isOff));\n");
        js.append("          var m = mode || (window.AndroidApp && window.AndroidApp.getConnectionMode ? window.AndroidApp.getConnectionMode() : 'LOCAL');\n");
        js.append("          var ai = (typeof aiOk === 'boolean') ? aiOk : Boolean(window.AndroidApp && window.AndroidApp.isTranscriberOnline && window.AndroidApp.isTranscriberOnline());\n");
        js.append("          var txt = document.getElementById('scanner-conn-txt');\n");
        js.append("          if (txt) txt.innerText = m + (ai ? ' • AI' : ' • NO AI');\n");
        js.append("        } catch(e) {}\n");
        js.append("      };\n");
        js.append("      window.__updateScannerConnHud();\n");
        js.append("      var radioHudEl = document.getElementById('scanner-radio-hud');\n");
        js.append("      if (!radioHudEl) {\n");
        js.append("        radioHudEl = document.createElement('button');\n");
        js.append("        radioHudEl.id = 'scanner-radio-hud'; radioHudEl.type = 'button';\n");
        js.append("        radioHudEl.title = 'Tap to open Radio';\n");
        js.append("        radioHudEl.innerHTML = '<span id=\"scanner-radio-txt\"></span>';\n");
        js.append("        radioHudEl.addEventListener('click', function(ev) {\n");
        js.append("          ev.stopPropagation();\n");
        js.append("          if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("          if (window.__syncThemeInMem) window.__syncThemeInMem();\n");
        js.append("          var wrap = document.getElementById('device-wrapper'); if (wrap) wrap.classList.add('flipping-out');\n");
        js.append("          setTimeout(function() { if (window.AndroidApp && window.AndroidApp.openBroadcastRadio) window.AndroidApp.openBroadcastRadio(); }, 160);\n");
        js.append("        });\n");
        js.append("        dispBox.appendChild(radioHudEl);\n");
        js.append("      }\n");
        js.append("      window.__updateScannerRadioHud = function() {\n");
        js.append("        try {\n");
        js.append("          var cEl = document.getElementById('display-clock-hud');\n");
        js.append("          var rEl = document.getElementById('scanner-radio-hud');\n");
        js.append("          if (!rEl) return;\n");
        js.append("          var isOff = cEl ? cEl.classList.contains('disconnected') : (typeof isDisplayOn !== 'undefined' && !isDisplayOn);\n");
        js.append("          var title = (window.AndroidApp && typeof window.AndroidApp.getActiveRadioTitle === 'function') ? String(window.AndroidApp.getActiveRadioTitle() || '').trim() : '';\n");
        js.append("          var show = Boolean(!isOff && title);\n");
        js.append("          rEl.classList.toggle('disconnected', Boolean(isOff));\n");
        js.append("          rEl.classList.toggle('active', show);\n");
        js.append("          var tSpan = document.getElementById('scanner-radio-txt');\n");
        js.append("          if (tSpan && show) tSpan.innerText = '\\u266A RADIO: ' + title.toUpperCase();\n");
        js.append("        } catch(e) {}\n");
        js.append("      };\n");
        js.append("      window.__updateScannerRadioHud();\n");
        js.append("      var recAlertEl = document.getElementById('scanner-rec-alert-hud');\n");
        js.append("      if (!recAlertEl) {\n");
        js.append("        recAlertEl = document.createElement('div');\n");
        js.append("        recAlertEl.id = 'scanner-rec-alert-hud';\n");
        js.append("        recAlertEl.addEventListener('click', function(ev) { ev.stopPropagation(); recAlertEl.classList.remove('active'); });\n");
        js.append("        dispBox.appendChild(recAlertEl);\n");
        js.append("      }\n");
        js.append("      window.__updateScannerRecAlert = function(active, msg) {\n");
        js.append("        var el = document.getElementById('scanner-rec-alert-hud');\n");
        js.append("        if (!el) return;\n");
        js.append("        if (active) {\n");
        js.append("          el.innerText = '\\u26A0 RECORDER STOPPED — ' + (msg || 'CHECK PROSCAN ON PC');\n");
        js.append("          el.classList.add('active');\n");
        js.append("        } else {\n");
        js.append("          el.classList.remove('active');\n");
        js.append("        }\n");
        js.append("      };\n");
        js.append("      if (!window.__scannerBatTimerInstalled) {\n");
        js.append("        window.__scannerBatTimerInstalled = true;\n");
        js.append("        setInterval(window.__updateScannerBatteryHud, 10000);\n");
        js.append("        setInterval(function() { if (window.__updateScannerRadioHud) window.__updateScannerRadioHud(); }, 2500);\n");
        js.append("        setInterval(function() {\n");
        js.append("          if (window.__updateScannerConnHud) window.__updateScannerConnHud();\n");
        js.append("          if (window.AndroidApp && window.AndroidApp.requestConnectionHealthCheck) window.AndroidApp.requestConnectionHealthCheck();\n");
        js.append("        }, 25000);\n");
        js.append("        var clkObsTarget = document.getElementById('display-clock-hud');\n");
        js.append("        if (clkObsTarget && typeof MutationObserver !== 'undefined') {\n");
        js.append("          new MutationObserver(function() {\n");
        js.append("            window.__updateScannerBatteryHud();\n");
        js.append("            if (window.__updateScannerConnHud) window.__updateScannerConnHud();\n");
        js.append("            if (window.__updateScannerRadioHud) window.__updateScannerRadioHud();\n");
        js.append("          }).observe(clkObsTarget, { attributes: true, attributeFilter: ['class'] });\n");
        js.append("        }\n");
        js.append("      }\n");
        js.append("    }\n");

        js.append("    window.__stripHitBadgesFromLog = function() {\n");
        js.append("      document.querySelectorAll('#mini-log-data tr').forEach(function(tr) {\n");
        js.append("        if (tr.children.length < 5) return;\n");
        js.append("        var nameTd = tr.children[4];\n");
        js.append("        nameTd.querySelectorAll('*').forEach(function(el) {\n");
        js.append("          var t = (el.innerText || el.textContent || '').trim();\n");
        js.append("          if (el.classList.contains('freq-hit-badge') || /^[×xX]\\s*\\d+$/.test(t)) {\n");
        js.append("            var num = t.replace(/[^0-9]/g, '');\n");
        js.append("            if (num) nameTd.setAttribute('data-hit-count', num);\n");
        js.append("            el.style.setProperty('display', 'none', 'important');\n");
        js.append("          }\n");
        js.append("        });\n");
        js.append("      });\n");
        js.append("    };\n");
        js.append("    window.__stripHitBadgesFromLog();\n");

        js.append("    window.__syncThemeInMem = function() {\n");
        js.append("      try {\n");
        js.append("        var dump = {};\n");
        js.append("        for (var i = 0; i < localStorage.length; i++) {\n");
        js.append("          var k = localStorage.key(i);\n");
        js.append("          if (k && k.indexOf('proscan_') === 0) dump[k] = localStorage.getItem(k);\n");
        js.append("        }\n");
        js.append("        if (window.AndroidApp && window.AndroidApp.syncActiveThemeInMemory) window.AndroidApp.syncActiveThemeInMemory(JSON.stringify(dump));\n");
        js.append("      } catch (e) {}\n");
        js.append("    };\n");

        js.append("    window.__saveLastLookTimer = null;\n");
        js.append("    window.__scheduleSaveLastLook = function() {\n");
        js.append("      if (!window.__crossIpSynced || window.__restoringLastLook || typeof captureCurrentThemeSnapshot !== 'function') return;\n");
        js.append("      clearTimeout(window.__saveLastLookTimer);\n");
        js.append("      window.__saveLastLookTimer = setTimeout(function() {\n");
        js.append("        if (!window.__crossIpSynced || window.__restoringLastLook) return;\n");
        js.append("        try {\n");
        js.append("          var snap = captureCurrentThemeSnapshot();\n");
        js.append("          localStorage.setItem('proscan_last_look_v1', JSON.stringify(snap));\n");
        js.append("          localStorage.setItem('proscan_last_look_ts_v1', String(Date.now()));\n");
        js.append("          if (window.__syncThemeInMem) window.__syncThemeInMem();\n");
        js.append("        } catch(e) {}\n");
        js.append("      }, 80);\n");
        js.append("    };\n");

        js.append("    if (!window.__lastLookHooksInstalled && typeof applySkin === 'function') {\n");
        js.append("      window.__lastLookHooksInstalled = true;\n");
        js.append("      if (typeof window.captureCurrentThemeSnapshot === 'function') {\n");
        js.append("        var origCaptureSnap = window.captureCurrentThemeSnapshot;\n");
        js.append("        window.captureCurrentThemeSnapshot = function() {\n");
        js.append("          var snap = origCaptureSnap.apply(this, arguments) || {};\n");
        js.append("          snap.sigMeterStyle = (typeof window.__sigMeterStyle === 'number') ? window.__sigMeterStyle : (parseInt(localStorage.getItem('proscan_sig_meter_style_v1')||'0',10)||0);\n");
        js.append("          snap.liteMode = Boolean(window.__scannerLiteMode);\n");
        js.append("          snap.scannerDspMode = (typeof window.__scannerDspMode === 'number') ? window.__scannerDspMode : (window.__scannerDspOn ? 1 : 0);\n");
        js.append("          snap.scannerDsp = snap.scannerDspMode > 0;\n");
        js.append("          snap.voiceOn = Boolean(window.__voiceReadoutEnabled || window.__vOn);\n");
        js.append("          return snap;\n");
        js.append("        };\n");
        js.append("      }\n");
        js.append("      if (typeof window.applyThemeSnapshot === 'function') {\n");
        js.append("        var origApplySnap = window.applyThemeSnapshot;\n");
        js.append("        window.applyThemeSnapshot = function(snap) {\n");
        js.append("          var prevRestore = Boolean(window.__restoringLastLook);\n");
        js.append("          window.__restoringLastLook = true;\n");
        js.append("          var res = origApplySnap.apply(this, arguments);\n");
        js.append("          if (snap) {\n");
        js.append("            if (typeof snap.sigMeterStyle === 'number' && typeof window.__applySigMeterStyle === 'function') window.__applySigMeterStyle(snap.sigMeterStyle, false);\n");
        js.append("            if (typeof snap.liteMode === 'boolean' && typeof window.__applyScannerLiteMode === 'function') window.__applyScannerLiteMode(snap.liteMode, false);\n");
        js.append("            if (typeof snap.scannerDspMode === 'number' && typeof window.__applyScannerDspState === 'function') window.__applyScannerDspState(snap.scannerDspMode, false);\n");
        js.append("            else if (typeof snap.scannerDsp === 'boolean' && typeof window.__applyScannerDspState === 'function') window.__applyScannerDspState(snap.scannerDsp ? 1 : 0, false);\n");
        js.append("            if (typeof snap.voiceOn === 'boolean' && typeof window.__setVoiceReadoutState === 'function') window.__setVoiceReadoutState(snap.voiceOn, false, true);\n");
        js.append("          }\n");
        js.append("          window.__restoringLastLook = prevRestore;\n");
        js.append("          if (!window.__restoringLastLook && window.__crossIpSynced && typeof skins !== 'undefined' && typeof currentSkinIndex === 'number' && skins[currentSkinIndex] && window.AndroidApp && window.AndroidApp.setLastSkinPref) {\n");
        js.append("            window.AndroidApp.setLastSkinPref(skins[currentSkinIndex].id);\n");
        js.append("          }\n");
        js.append("          if (window.__scheduleSaveLastLook) window.__scheduleSaveLastLook();\n");
        js.append("          return res;\n");
        js.append("        };\n");
        js.append("      }\n");
        js.append("      ['applyDisplay','applyDisplayFont','applyDispTxtColor','applyLogTxtColor','applyLogFx','applyBg','applyBrightness','renderCustomBrand'].forEach(function(fnName) {\n");
        js.append("        if (typeof window[fnName] === 'function') {\n");
        js.append("          var origFn = window[fnName];\n");
        js.append("          window[fnName] = function() {\n");
        js.append("            var res = origFn.apply(this, arguments);\n");
        js.append("            if (window.__scheduleSaveLastLook) window.__scheduleSaveLastLook();\n");
        js.append("            return res;\n");
        js.append("          };\n");
        js.append("        }\n");
        js.append("      });\n");
        js.append("    }\n");

        /* No-Jump FAV 0-9 Long Press: Hold 0.5s -> Release to Load, Keep Holding 2.2s -> Overwrite (Never Shifts Button Under Finger!) */
        js.append("    if (!window.__noJumpPresetsHooked && typeof window.getSavedPresets === 'function' && typeof window.savePresetToSlot === 'function') {\n");
        js.append("      window.__noJumpPresetsHooked = true;\n");
        js.append("      document.querySelectorAll('.numpad .btn[data-preset-slot]').forEach(function(oldBtn) {\n");
        js.append("        var btn = oldBtn.cloneNode(true);\n");
        js.append("        btn.style.touchAction = 'none';\n");
        js.append("        btn.style.webkitUserSelect = 'none';\n");
        js.append("        btn.style.userSelect = 'none';\n");
        js.append("        oldBtn.parentNode.replaceChild(btn, oldBtn);\n");
        js.append("        var slot = btn.getAttribute('data-preset-slot');\n");
        js.append("        var scannerTarget = btn.getAttribute('data-scanner-btn');\n");
        js.append("        var armTimer = null, saveTimer = null, armedToLoad = false, overwritten = false, preSnap = null;\n");
        js.append("        function clr() { clearTimeout(armTimer); clearTimeout(saveTimer); armTimer = null; saveTimer = null; }\n");
        js.append("        btn.addEventListener('pointerdown', function(e) {\n");
        js.append("          if (e.type === 'mousedown' && e.button !== 0) return;\n");
        js.append("          try { if (btn.setPointerCapture && e.pointerId !== undefined) btn.setPointerCapture(e.pointerId); } catch(err) {}\n");
        js.append("          clr(); armedToLoad = false; overwritten = false;\n");
        js.append("          preSnap = captureCurrentThemeSnapshot();\n");
        js.append("          armTimer = setTimeout(function() {\n");
        js.append("            armTimer = null;\n");
        js.append("            if (navigator.vibrate) navigator.vibrate(35);\n");
        js.append("            var presets = getSavedPresets();\n");
        js.append("            if (!presets[slot]) {\n");
        js.append("              overwritten = true;\n");
        js.append("              savePresetToSlot(slot, preSnap);\n");
        js.append("              if (typeof showDisplayHud === 'function') showDisplayHud('FAV ' + slot + ': SAVED', 1600);\n");
        js.append("            } else {\n");
        js.append("              armedToLoad = true;\n");
        js.append("              if (typeof showDisplayHud === 'function') showDisplayHud('FAV ' + slot + ': RELEASE=LOAD • HOLD=SAVE', 1900);\n");
        js.append("              saveTimer = setTimeout(function() {\n");
        js.append("                saveTimer = null; armedToLoad = false; overwritten = true;\n");
        js.append("                if (navigator.vibrate) navigator.vibrate([45, 60, 45]);\n");
        js.append("                savePresetToSlot(slot, preSnap);\n");
        js.append("                if (typeof showDisplayHud === 'function') showDisplayHud('FAV ' + slot + ': OVERWRITTEN!', 1800);\n");
        js.append("              }, 1700);\n");
        js.append("            }\n");
        js.append("          }, 500);\n");
        js.append("        });\n");
        js.append("        btn.addEventListener('pointerup', function() {\n");
        js.append("          var wasShort = armTimer !== null;\n");
        js.append("          var shouldLoad = armedToLoad && !overwritten;\n");
        js.append("          clr(); armedToLoad = false;\n");
        js.append("          if (shouldLoad) {\n");
        js.append("            var p = getSavedPresets();\n");
        js.append("            if (p[slot]) {\n");
        js.append("              applyThemeSnapshot(p[slot]);\n");
        js.append("              if (typeof showDisplayHud === 'function') showDisplayHud('FAV ' + slot + ': LOADED', 1600);\n");
        js.append("            }\n");
        js.append("          } else if (wasShort && !overwritten && scannerTarget && typeof triggerScannerElement === 'function') {\n");
        js.append("            triggerScannerElement(scannerTarget);\n");
        js.append("          }\n");
        js.append("        });\n");
        js.append("        btn.addEventListener('pointercancel', function() { clr(); armedToLoad = false; });\n");
        js.append("        btn.addEventListener('contextmenu', function(e) { e.preventDefault(); });\n");
        js.append("      });\n");
        js.append("      window.__applyApkBankLabels = function(jsonOrObj) {\n");
        js.append("        try {\n");
        js.append("          var defs = {'1':'AIR','2':'POOR','3':'HAM','4':'MAR','5':'CLR','6':'SU','7':'DMR','8':'PMR','9':'MISC','0':'REC'};\n");
        js.append("          var parsed = (typeof jsonOrObj === 'string' && jsonOrObj.length > 2) ? JSON.parse(jsonOrObj) : (jsonOrObj && typeof jsonOrObj === 'object' ? jsonOrObj : null);\n");
        js.append("          if (parsed) {\n");
        js.append("            Object.keys(parsed).forEach(function(k) {\n");
        js.append("              var s = String(parsed[k] || '').trim().toUpperCase();\n");
        js.append("              if (!s) return;\n");
        js.append("              if (s.indexOf('POOR') === 0) s = 'POOR';\n");
        js.append("              else if (s.indexOf('MARINE') === 0) s = 'MAR';\n");
        js.append("              else if (s.indexOf('RECORD') === 0) s = 'REC';\n");
        js.append("              else if (s.indexOf('CLEAR') === 0) s = 'CLR';\n");
        js.append("              else s = s.slice(0, 5);\n");
        js.append("              defs[k] = s;\n");
        js.append("            });\n");
        js.append("          }\n");
        js.append("          document.querySelectorAll('.numpad .btn[data-preset-slot]').forEach(function(b) {\n");
        js.append("            var sl = b.getAttribute('data-preset-slot');\n");
        js.append("            if (sl === null) return;\n");
        js.append("            var lbl = defs[sl] || '';\n");
        js.append("            b.innerHTML = '<span class=\"num-digit\">' + sl + '</span>' + (lbl ? '<span class=\"num-bank\">' + lbl + '</span>' : '');\n");
        js.append("          });\n");
        js.append("        } catch(e) {}\n");
        js.append("      };\n");
        js.append("      window.__applyApkBankLabels(").append(JSONObject.quote(cachedBankNamesJson)).append(");\n");
        js.append("    }\n");

        /* Theme/skin restore moved to end of injectEnhancements() so #btn-scanner-dsp and #btn-voice-toggle already exist on first pass */

        js.append("    var dw = document.getElementById('device-wrapper');\n");
        js.append("    if (dw) dw.classList.remove('flipping-out');\n");

        js.append("    document.querySelectorAll('video').forEach(function(v) {\n");
        js.append("      try { v.pause(); v.srcObject = null; v.removeAttribute('src'); v.load(); v.remove(); } catch(e) {}\n");
        js.append("    });\n");
        js.append("    window.prepareWakeLockMedia = function() {};\n");
        js.append("    window.requestScreenWake = function() { if (window.AndroidApp) window.AndroidApp.setKeepScreenOn(true); };\n");
        js.append("    window.releaseScreenWake = function() { if (window.AndroidApp) window.AndroidApp.setKeepScreenOn(false); };\n");

        js.append("    var wBtn = document.getElementById('btn-wake-toggle');\n");
        js.append("    if (wBtn) {\n");
        js.append("      if (!wBtn.querySelector('.sq-hw-cap')) {\n");
        js.append("        wBtn.innerHTML = '<div class=\"sq-hw-cap\"></div><span class=\"sq-hw-lbl\">WAKE</span>';\n");
        js.append("      }\n");
        js.append("      if (!wBtn.__wakeSyncedOnce) {\n");
        js.append("        wBtn.__wakeSyncedOnce = true;\n");
        js.append("        isWakeLockActive = ").append(wakePref).append(";\n");
        js.append("      }\n");
        js.append("      wBtn.classList.toggle('active', isWakeLockActive);\n");
        js.append("      wBtn.setAttribute('aria-pressed', isWakeLockActive ? 'true' : 'false');\n");
        js.append("    }\n");
        js.append("    window.toggleWakeLock = function() {\n");
        js.append("      var btn = document.getElementById('btn-wake-toggle');\n");
        js.append("      isWakeLockActive = !isWakeLockActive;\n");
        js.append("      if (btn) { btn.classList.toggle('active', isWakeLockActive); btn.setAttribute('aria-pressed', isWakeLockActive ? 'true' : 'false'); }\n");
        js.append("      if (window.AndroidApp) window.AndroidApp.setKeepScreenOn(isWakeLockActive);\n");
        js.append("    };\n");

        js.append("    if (!window.__presetAutoBackupHooked && typeof window.savePresetToSlot === 'function') {\n");
        js.append("      window.__presetAutoBackupHooked = true;\n");
        js.append("      window.__exportAllProscanStorage = function(notify) {\n");
        js.append("        try {\n");
        js.append("          var dump = {};\n");
        js.append("          for (var i = 0; i < localStorage.length; i++) {\n");
        js.append("            var k = localStorage.key(i);\n");
        js.append("            if (k && k.indexOf('proscan_') === 0) dump[k] = localStorage.getItem(k);\n");
        js.append("          }\n");
        js.append("          if (window.AndroidApp && window.AndroidApp.autoSavePresetsJson) window.AndroidApp.autoSavePresetsJson(JSON.stringify(dump), Boolean(notify));\n");
        js.append("        } catch (e) {}\n");
        js.append("      };\n");
        js.append("      var origSave = window.savePresetToSlot;\n");
        js.append("      window.savePresetToSlot = function(slot, snap) {\n");
        js.append("        origSave(slot, snap);\n");
        js.append("        var nowTs = Date.now();\n");
        js.append("        var rawPresets = localStorage.getItem('proscan_theme_presets_v1') || '{}';\n");
        js.append("        localStorage.setItem('proscan_presets_ts_v1', String(nowTs));\n");
        js.append("        localStorage.setItem('proscan_last_look_ts_v1', String(nowTs));\n");
        js.append("        if (window.AndroidApp && window.AndroidApp.saveNativePresets) {\n");
        js.append("          window.AndroidApp.saveNativePresets(rawPresets, nowTs);\n");
        js.append("        }\n");
        js.append("        window.__exportAllProscanStorage(false);\n");
        js.append("      };\n");
        js.append("    }\n");
        js.append("    var loginBtn = document.getElementById('proscan-login-open');\n");
        js.append("    var logoutBtn = document.getElementById('proscan-logout-button');\n");
        js.append("    if (loginBtn && logoutBtn && !loginBtn.__mergedAuthHooked) {\n");
        js.append("      var rowParent = loginBtn.parentNode;\n");
        js.append("      if (rowParent) rowParent.className = 'scanner-nav-6';\n");
        js.append("      var newAuthBtn = loginBtn.cloneNode(true);\n");
        js.append("      newAuthBtn.__mergedAuthHooked = true;\n");
        js.append("      rowParent.replaceChild(newAuthBtn, loginBtn);\n");
        js.append("      function isSuperUserLoggedIn() { return (document.body.innerText || '').indexOf('Logged In: Super User') !== -1; }\n");
        js.append("      function syncAuthBtnLabel() { newAuthBtn.textContent = isSuperUserLoggedIn() ? 'LOG OUT' : 'LOG IN'; }\n");
        js.append("      syncAuthBtnLabel(); setInterval(syncAuthBtnLabel, 1000);\n");
        js.append("      window.__savedProscanLoginPw = ").append(safeLoginPw).append(";\n");
        js.append("      var loginFormEl = document.getElementById('proscan-login-form');\n");
        js.append("      if (loginFormEl && !loginFormEl.__pwSaveHooked) {\n");
        js.append("        loginFormEl.__pwSaveHooked = true;\n");
        js.append("        loginFormEl.addEventListener('submit', function() {\n");
        js.append("          var pwInput = document.getElementById('proscan-password');\n");
        js.append("          var val = pwInput ? String(pwInput.value || '').trim() : '';\n");
        js.append("          if (val) {\n");
        js.append("            window.__savedProscanLoginPw = val;\n");
        js.append("            if (window.AndroidApp && window.AndroidApp.saveProScanLoginPassword) window.AndroidApp.saveProScanLoginPassword(val);\n");
        js.append("          }\n");
        js.append("        }, true);\n");
        js.append("      }\n");
        js.append("      newAuthBtn.addEventListener('click', function() {\n");
        js.append("        if (isSuperUserLoggedIn()) {\n");
        js.append("          try { sessionStorage.setItem('proscan_autologin_tried', '1'); } catch(e) {}\n");
        js.append("          var origOut = document.getElementById('input3'); if (origOut) origOut.click();\n");
        js.append("          var p = document.getElementById('proscan-login-panel'); if (p) p.hidden = true;\n");
        js.append("        } else {\n");
        js.append("          if (window.AndroidApp && window.AndroidApp.isTvDevice && window.AndroidApp.isTvDevice() && window.AndroidApp.openNativeLoginDialog) {\n");
        js.append("            window.AndroidApp.openNativeLoginDialog();\n");
        js.append("          } else {\n");
        js.append("            var p = document.getElementById('proscan-login-panel'); var pw = document.getElementById('proscan-password');\n");
        js.append("            if (pw && !pw.value && window.__savedProscanLoginPw) pw.value = window.__savedProscanLoginPw;\n");
        js.append("            if (p) p.hidden = false; if (pw) pw.focus();\n");
        js.append("          }\n");
        js.append("        }\n");
        js.append("      });\n");
        js.append("      try {\n");
        js.append("        if (window.__savedProscanLoginPw && !isSuperUserLoggedIn() && !sessionStorage.getItem('proscan_autologin_tried')) {\n");
        js.append("          var ai1 = document.getElementById('input1'), ai2 = document.getElementById('input2');\n");
        js.append("          if (ai1 && ai2) {\n");
        js.append("            sessionStorage.setItem('proscan_autologin_tried', '1');\n");
        js.append("            ai1.value = window.__savedProscanLoginPw;\n");
        js.append("            ai1.dispatchEvent(new Event('input', { bubbles: true }));\n");
        js.append("            ai1.dispatchEvent(new Event('change', { bubbles: true }));\n");
        js.append("            ai2.click();\n");
        js.append("          }\n");
        js.append("        }\n");
        js.append("      } catch(e) {}\n");
        js.append("      var archiveBtn = logoutBtn.cloneNode(true);\n");
        js.append("      archiveBtn.id = 'btn-open-player-app'; archiveBtn.textContent = 'ARCHIVE';\n");
        js.append("      window.__updateArchiveBadge = function(cnt) {\n");
        js.append("        var ab = document.getElementById('btn-open-player-app');\n");
        js.append("        if (!ab) return;\n");
        js.append("        var n = parseInt(cnt, 10) || 0;\n");
        js.append("        ab.innerHTML = n > 0 ? ('ARCHIVE<span class=\"arc-badge\">' + (n > 99 ? '99+' : n) + '</span>') : 'ARCHIVE';\n");
        js.append("      };\n");
        js.append("      window.__updateArchiveBadge(").append(unreadArchiveCount).append(");\n");
        js.append("      var radioBtn = logoutBtn.cloneNode(true);\n");
        js.append("      radioBtn.id = 'btn-open-radio-app'; radioBtn.textContent = 'RADIO';\n");
        js.append("      rowParent.replaceChild(archiveBtn, logoutBtn);\n");
        js.append("      rowParent.insertBefore(radioBtn, archiveBtn.nextSibling);\n");
        js.append("      archiveBtn.addEventListener('click', function() {\n");
        js.append("        if (navigator.vibrate) navigator.vibrate(25);\n");
        js.append("        if (window.__syncThemeInMem) window.__syncThemeInMem();\n");
        js.append("        var wrap = document.getElementById('device-wrapper'); if (wrap) wrap.classList.add('flipping-out');\n");
        js.append("        setTimeout(function() { if (window.AndroidApp) window.AndroidApp.openArchivePlayer(); }, 160);\n");
        js.append("      });\n");
        js.append("      radioBtn.addEventListener('click', function() {\n");
        js.append("        if (navigator.vibrate) navigator.vibrate(25);\n");
        js.append("        if (window.__syncThemeInMem) window.__syncThemeInMem();\n");
        js.append("        var wrap = document.getElementById('device-wrapper'); if (wrap) wrap.classList.add('flipping-out');\n");
        js.append("        setTimeout(function() { if (window.AndroidApp) window.AndroidApp.openBroadcastRadio(); }, 160);\n");
        js.append("      });\n");

        js.append("      var nativeDspModePref = ").append(dspModePref).append(";\n");
        js.append("      var lsDspModeRaw = localStorage.getItem('proscan_scanner_dsp_mode_v1');\n");
        js.append("      var initDspModeVal = (nativeDspModePref >= 0) ? nativeDspModePref : ((lsDspModeRaw !== null && lsDspModeRaw !== '') ? (parseInt(lsDspModeRaw, 10) || 0) : (localStorage.getItem('proscan_scanner_dsp_v1') === 'false' ? 0 : 1));\n");
        js.append("      window.__scannerDspMode = Math.max(0, Math.min(5, initDspModeVal));\n");
        js.append("      window.__scannerDspOn = window.__scannerDspMode > 0;\n");
        js.append("      window.__dspEqPct = ").append(eqPctPref).append(";\n");
        js.append("      window.__nrStrengthPct = ").append(nrPctPref).append(";\n");
        js.append("      window.__dspEqBanksCsv = ").append(JSONObject.quote(dspEqBanksPref)).append(";\n");
        js.append("      window.__dspNrBanksCsv = ").append(JSONObject.quote(dspBanksPref)).append(";\n");
        js.append("      window.__dspChannelBanks = {};\n");
        js.append("      window.__dspFreqBanks = {};\n");
        js.append("      window.__dspEqBankBypassed = false;\n");
        js.append("      window.__dspNrBankBypassed = false;\n");
        js.append("      window.__dspActiveBankSlot = '';\n");
        js.append("      window.__getEffectiveNrPct = function() {\n");
        js.append("        if (window.__dspNrBankBypassed) return 0;\n");
        js.append("        var nrLvl = (window.__scannerDspMode || 0) >> 1;\n");
        js.append("        if (nrLvl <= 0) return 0;\n");
        js.append("        var p = Math.max(0, Math.min(100, parseInt(window.__nrStrengthPct, 10) || 0));\n");
        js.append("        return p > 0 ? p : (nrLvl === 2 ? 100 : 55);\n");
        js.append("      };\n");
        js.append("      window.__setDspBankLookup = function(chJson, fqJson) {\n");
        js.append("        try {\n");
        js.append("          var cObj = (typeof chJson === 'string') ? JSON.parse(chJson || '{}') : (chJson || {});\n");
        js.append("          var fObj = (typeof fqJson === 'string') ? JSON.parse(fqJson || '{}') : (fqJson || {});\n");
        js.append("          if (cObj && Object.keys(cObj).length > 0) window.__dspChannelBanks = cObj;\n");
        js.append("          if (fObj && Object.keys(fObj).length > 0) window.__dspFreqBanks = fObj;\n");
        js.append("          if (window.__refreshDspBankAutoBypass) window.__refreshDspBankAutoBypass();\n");
        js.append("        } catch(e) {}\n");
        js.append("      };\n");
        js.append("      window.__setDspBankLookup(").append(JSONObject.quote(cachedChannelBanksJson)).append(",").append(JSONObject.quote(cachedFreqBanksJson)).append(");\n");
        js.append("      if (!window.__createSpectralNrNode) {\n");
        js.append("        window.__createSpectralNrNode = function(ctx, getPctFn) {\n");
        js.append("          var N = 512, H = 256, BINS = 257;\n");
        js.append("          var rev = new Uint16Array(N);\n");
        js.append("          for (var i = 0; i < N; i++) { var r = 0, x = i; for (var b = 0; b < 9; b++) { r = (r << 1) | (x & 1); x >>= 1; } rev[i] = r; }\n");
        js.append("          var twR = new Float32Array(H), twI = new Float32Array(H), win = new Float32Array(N);\n");
        js.append("          for (var k = 0; k < H; k++) { var ang = -2 * Math.PI * k / N; twR[k] = Math.cos(ang); twI[k] = Math.sin(ang); }\n");
        js.append("          for (var wi = 0; wi < N; wi++) { win[wi] = Math.sin(Math.PI * (wi + 0.5) / N); }\n");
        js.append("          function fft(re, im, inv) {\n");
        js.append("            for (var i = 0; i < N; i++) { var j = rev[i]; if (j > i) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; } }\n");
        js.append("            for (var size = 2; size <= N; size <<= 1) {\n");
        js.append("              var half = size >> 1, step = N / size;\n");
        js.append("              for (var s = 0; s < N; s += size) {\n");
        js.append("                for (var m = 0, twIdx = 0; m < half; m++, twIdx += step) {\n");
        js.append("                  var wr = twR[twIdx], wiVal = inv ? -twI[twIdx] : twI[twIdx];\n");
        js.append("                  var p1 = s + m, p2 = p1 + half;\n");
        js.append("                  var tr = wr * re[p2] - wiVal * im[p2], ti = wr * im[p2] + wiVal * re[p2];\n");
        js.append("                  re[p2] = re[p1] - tr; im[p2] = im[p1] - ti; re[p1] += tr; im[p1] += ti;\n");
        js.append("                }\n");
        js.append("              }\n");
        js.append("            }\n");
        js.append("            if (inv) { var sc = 1 / N; for (var i2 = 0; i2 < N; i2++) { re[i2] *= sc; im[i2] *= sc; } }\n");
        js.append("          }\n");
        js.append("          var inBuf = new Float32Array(N), outOv = new Float32Array(H);\n");
        js.append("          var re = new Float32Array(N), im = new Float32Array(N);\n");
        js.append("          var noiseP = new Float32Array(BINS), prevOutP = new Float32Array(BINS);\n");
        js.append("          var gainArr = new Float32Array(BINS), smGain = new Float32Array(BINS);\n");
        js.append("          for (var gi = 0; gi < BINS; gi++) { noiseP[gi] = 1e-5; smGain[gi] = 1.0; }\n");
        js.append("          var silentF = 99, learnF = 0, prevActive = false, xfadeOn = 0;\n");
        js.append("          var devEnv = 0.01, prevP1 = 0.0, prevP2 = 0.0, vadEnv = 0.0;\n");
        js.append("          var proc = ctx.createScriptProcessor(2048, 1, 1);\n");
        js.append("          proc.onaudioprocess = function(ev) {\n");
        js.append("            var inp = ev.inputBuffer.getChannelData(0), out = ev.outputBuffer.getChannelData(0);\n");
        js.append("            var pct = getPctFn ? getPctFn() : 0;\n");
        js.append("            if (pct <= 0) {\n");
        js.append("              out.set(inp);\n");
        js.append("              if (prevActive) {\n");
        js.append("                var xf = Math.min(64, out.length, H);\n");
        js.append("                for (var xi = 0; xi < xf; xi++) { var a = xi / xf; out[xi] = outOv[xi] * (1 - a) + inp[xi] * a; }\n");
        js.append("                outOv.fill(0);\n");
        js.append("              }\n");
        js.append("              if (inp.length >= N) inBuf.set(inp.subarray(inp.length - N));\n");
        js.append("              if (inp.length >= 2) { prevP2 = inp[inp.length - 2]; prevP1 = inp[inp.length - 1]; }\n");
        js.append("              silentF = 99; prevActive = false; vadEnv = 0.0;\n");
        js.append("              return;\n");
        js.append("            }\n");
        js.append("            if (!prevActive) { learnF = 6; outOv.fill(0); xfadeOn = 64; vadEnv = 0.0; }\n");
        js.append("            prevActive = true;\n");
        js.append("            var s = Math.max(0.05, Math.min(1.0, pct / 100.0));\n");
        js.append("            var overSub = 0.70 + 1.55 * s;\n");
        js.append("            var gFloor = 0.20 * Math.pow(0.14, s);\n");
        js.append("            var alpha = 0.94 + 0.03 * s;\n");
        js.append("            var gateFloor = 0.40 - 0.32 * s;\n");
        js.append("            var sr = ctx.sampleRate || 48000;\n");
        js.append("            var vLo = Math.max(1, Math.floor(300 * N / sr));\n");
        js.append("            var vHi = Math.min(BINS - 2, Math.ceil(3300 * N / sr));\n");
        js.append("            var hfCutBin = Math.min(BINS - 1, Math.floor(3400 * N / sr));\n");
        js.append("            var silThresh = Math.max(18, Math.round(0.35 * sr / H));\n");
        js.append("            var vadRel = Math.exp(-H / (0.14 * sr));\n");
        js.append("            for (var off = 0; off < inp.length; off += H) {\n");
        js.append("              inBuf.copyWithin(0, H);\n");
        js.append("              for (var c = 0; c < H; c++) {\n");
        js.append("                var cur = inp[off + c];\n");
        js.append("                var mid = 0.5 * (prevP2 + cur);\n");
        js.append("                var dev = Math.abs(prevP1 - mid);\n");
        js.append("                if (dev < devEnv * 4.0) devEnv = 0.992 * devEnv + 0.008 * dev;\n");
        js.append("                var res = ((prevP1 - prevP2) * (prevP1 - cur) > 0 && dev > Math.max(0.14, devEnv * 6.5)) ? mid : prevP1;\n");
        js.append("                inBuf[H + c] = res;\n");
        js.append("                prevP2 = res; prevP1 = cur;\n");
        js.append("              }\n");
        js.append("              var fp = 0;\n");
        js.append("              for (var s0 = 0; s0 < N; s0++) { var v0 = inBuf[s0]; fp += v0 * v0; }\n");
        js.append("              fp /= N;\n");
        js.append("              if (fp < 1e-8) {\n");
        js.append("                silentF++;\n");
        js.append("                vadEnv *= vadRel;\n");
        js.append("                for (var z = 0; z < H; z++) { out[off + z] = outOv[z]; outOv[z] = 0; }\n");
        js.append("                continue;\n");
        js.append("              }\n");
        js.append("              if (silentF >= silThresh) { learnF = 6; }\n");
        js.append("              silentF = 0;\n");
        js.append("              for (var w0 = 0; w0 < N; w0++) { re[w0] = inBuf[w0] * win[w0]; im[w0] = 0; }\n");
        js.append("              fft(re, im, false);\n");
        js.append("              var t1 = 0, t2 = 0, t3 = 0, t4 = 0;\n");
        js.append("              for (var k = 0; k < BINS; k++) {\n");
        js.append("                var P = re[k] * re[k] + im[k] * im[k];\n");
        js.append("                if (learnF > 0) { noiseP[k] = (learnF === 6) ? P : (0.7 * noiseP[k] + 0.3 * P); }\n");
        js.append("                else if (P < noiseP[k]) { noiseP[k] = 0.92 * noiseP[k] + 0.08 * P; }\n");
        js.append("                else if (P < 1.9 * noiseP[k]) { noiseP[k] = 0.995 * noiseP[k] + 0.005 * P; }\n");
        js.append("                else { noiseP[k] = 0.9996 * noiseP[k] + 0.0004 * P; }\n");
        js.append("                var np = noiseP[k] * 1.50 + 1e-10;\n");
        js.append("                var postSnr = P / np;\n");
        js.append("                if (k >= vLo && k <= vHi) {\n");
        js.append("                  if (postSnr > t1) { t4 = t3; t3 = t2; t2 = t1; t1 = postSnr; }\n");
        js.append("                  else if (postSnr > t2) { t4 = t3; t3 = t2; t2 = postSnr; }\n");
        js.append("                  else if (postSnr > t3) { t4 = t3; t3 = postSnr; }\n");
        js.append("                  else if (postSnr > t4) { t4 = postSnr; }\n");
        js.append("                }\n");
        js.append("                var priorSnr = alpha * (prevOutP[k] / np) + (1 - alpha) * Math.max(0, postSnr - 1.0);\n");
        js.append("                var gw = priorSnr / (priorSnr + overSub);\n");
        js.append("                var g = Math.pow(gw > 0 ? gw : 0, 0.78);\n");
        js.append("                if (k >= hfCutBin) g *= (1.0 - 0.65 * s);\n");
        js.append("                var gfMin = (k >= hfCutBin) ? (gFloor * 0.65) : gFloor;\n");
        js.append("                if (g < gfMin) g = gfMin; else if (g > 1.0) g = 1.0;\n");
        js.append("                gainArr[k] = g;\n");
        js.append("              }\n");
        js.append("              if (learnF > 0) learnF--;\n");
        js.append("              var top4Snr = 0.25 * (t1 + t2 + t3 + t4);\n");
        js.append("              var vadTarget = Math.max(0, Math.min(1, (top4Snr - 2.1) / 2.4));\n");
        js.append("              vadEnv = (vadTarget > vadEnv) ? (0.55 * vadEnv + 0.45 * vadTarget) : (vadRel * vadEnv + (1 - vadRel) * vadTarget);\n");
        js.append("              var vadScale = gateFloor + (1 - gateFloor) * vadEnv;\n");
        js.append("              for (var k2 = 0; k2 < BINS; k2++) {\n");
        js.append("                var gf;\n");
        js.append("                if (k2 >= 2 && k2 < BINS - 2) gf = 0.10 * gainArr[k2 - 2] + 0.20 * gainArr[k2 - 1] + 0.40 * gainArr[k2] + 0.20 * gainArr[k2 + 1] + 0.10 * gainArr[k2 + 2];\n");
        js.append("                else if (k2 === 1 || k2 === BINS - 2) gf = 0.25 * gainArr[k2 - 1] + 0.50 * gainArr[k2] + 0.25 * gainArr[k2 + 1];\n");
        js.append("                else gf = gainArr[k2];\n");
        js.append("                var tg = gf * vadScale;\n");
        js.append("                var fl = gFloor * 0.65;\n");
        js.append("                if (tg < fl) tg = fl; else if (tg > 1.0) tg = 1.0;\n");
        js.append("                var sg = (tg > smGain[k2]) ? (0.55 * smGain[k2] + 0.45 * tg) : (0.85 * smGain[k2] + 0.15 * tg);\n");
        js.append("                smGain[k2] = sg;\n");
        js.append("                re[k2] *= sg; im[k2] *= sg;\n");
        js.append("                prevOutP[k2] = re[k2] * re[k2] + im[k2] * im[k2];\n");
        js.append("                if (k2 > 0 && k2 < H) { re[N - k2] = re[k2]; im[N - k2] = -im[k2]; }\n");
        js.append("              }\n");
        js.append("              fft(re, im, true);\n");
        js.append("              for (var oi = 0; oi < H; oi++) {\n");
        js.append("                var sample = outOv[oi] + re[oi] * win[oi];\n");
        js.append("                if (xfadeOn > 0) { var w = (64 - xfadeOn) / 64; sample = inp[off + oi] * (1 - w) + sample * w; xfadeOn--; }\n");
        js.append("                out[off + oi] = (sample > 1 ? 1 : (sample < -1 ? -1 : sample));\n");
        js.append("                outOv[oi] = re[H + oi] * win[H + oi];\n");
        js.append("              }\n");
        js.append("            }\n");
        js.append("          };\n");
        js.append("          return proc;\n");
        js.append("        };\n");
        js.append("      }\n");
        js.append("      window.__applyScannerDspRouting = function() {\n");
        js.append("        if (!window.audioContext || !window.source || !window.analyser) return;\n");
        js.append("        if (!window.__dspNodes) {\n");
        js.append("          try {\n");
        js.append("            var ctx = window.audioContext;\n");
        js.append("            var hp = ctx.createBiquadFilter(); hp.type = 'highpass';\n");
        js.append("            var lp = ctx.createBiquadFilter(); lp.type = 'lowpass';\n");
        js.append("            var nr = window.__createSpectralNrNode(ctx, function(){ return window.__getEffectiveNrPct ? window.__getEffectiveNrPct() : 0; });\n");
        js.append("            var peak = ctx.createBiquadFilter(); peak.type = 'peaking';\n");
        js.append("            var comp = ctx.createDynamicsCompressor();\n");
        js.append("            comp.knee.value = 8; comp.attack.value = 0.002; comp.release.value = 0.20;\n");
        js.append("            hp.connect(lp); lp.connect(nr); nr.connect(peak); peak.connect(comp);\n");
        js.append("            window.source.disconnect();\n");
        js.append("            window.source.connect(hp);\n");
        js.append("            comp.connect(window.analyser);\n");
        js.append("            window.__dspNodes = { hp: hp, lp: lp, nr: nr, peak: peak, comp: comp };\n");
        js.append("          } catch(e) {}\n");
        js.append("        }\n");
        js.append("        if (window.__dspNodes) {\n");
        js.append("          try {\n");
        js.append("            var m = window.__scannerDspMode || 0;\n");
        js.append("            var eqOn = !window.__dspEqBankBypassed && ((m & 1) === 1);\n");
        js.append("            var eqPct = eqOn ? Math.max(0, Math.min(100, parseInt(window.__dspEqPct, 10) || 0)) : 0;\n");
        js.append("            var e = eqPct / 100.0;\n");
        js.append("            window.__dspNodes.hp.frequency.value = e > 0 ? (40 + 300 * e) : 35;\n");
        js.append("            window.__dspNodes.lp.frequency.value = e > 0 ? (16000 - 12500 * Math.sqrt(e)) : 16000;\n");
        js.append("            window.__dspNodes.peak.frequency.value = 2150;\n");
        js.append("            window.__dspNodes.peak.Q.value = 1.1;\n");
        js.append("            window.__dspNodes.peak.gain.value = 10.0 * e;\n");
        js.append("            window.__dspNodes.comp.threshold.value = -26.0 * e;\n");
        js.append("            window.__dspNodes.comp.ratio.value = 1.0 + 5.5 * e;\n");
        js.append("          } catch(e) {}\n");
        js.append("        }\n");
        js.append("      };\n");

        js.append("      var dspBtn = document.createElement('button');\n");
        js.append("      dspBtn.id = 'btn-scanner-dsp'; dspBtn.className = 'btn'; dspBtn.type = 'button';\n");
        js.append("      var liteDspBtn = document.getElementById('btn-lite-dsp');\n");
        js.append("      if (!liteDspBtn) {\n");
        js.append("        var essBox = document.querySelector('.essential-controls');\n");
        js.append("        var loBtnEl = essBox ? essBox.querySelector('.lo-btn') : null;\n");
        js.append("        if (essBox) {\n");
        js.append("          liteDspBtn = document.createElement('button');\n");
        js.append("          liteDspBtn.id = 'btn-lite-dsp'; liteDspBtn.className = 'btn'; liteDspBtn.type = 'button';\n");
        js.append("          if (loBtnEl && loBtnEl.nextSibling) essBox.insertBefore(liteDspBtn, loBtnEl.nextSibling);\n");
        js.append("          else essBox.appendChild(liteDspBtn);\n");
        js.append("        }\n");
        js.append("      }\n");
        js.append("      function syncDspBtnUi(mode) {\n");
        js.append("        var eqOn = ((mode & 1) === 1) && ((parseInt(window.__dspEqPct, 10) || 0) > 0);\n");
        js.append("        var nrLvl = mode >> 1;\n");
        js.append("        var nrPct = (nrLvl > 0) ? Math.max(0, Math.min(100, parseInt(window.__nrStrengthPct, 10) || 0)) : 0;\n");
        js.append("        if (nrLvl > 0 && nrPct === 0) nrPct = (nrLvl === 2 ? 100 : 55);\n");
        js.append("        var effEq = eqOn && !window.__dspEqBankBypassed;\n");
        js.append("        var effNr = (nrPct > 0) && !window.__dspNrBankBypassed;\n");
        js.append("        var anyByp = (eqOn && !effEq) || (nrPct > 0 && !effNr);\n");
        js.append("        var allByp = (eqOn || nrPct > 0) && !effEq && !effNr;\n");
        js.append("        var lbl = 'DSP: OFF';\n");
        js.append("        if (effEq && effNr) lbl = 'EQ+NR ' + nrPct;\n");
        js.append("        else if (effNr) lbl = (nrPct >= 100 ? 'NR: MAX' : ('NR: ' + nrPct + '%'));\n");
        js.append("        else if (effEq) lbl = 'DSP: EQ';\n");
        js.append("        else if (allByp) {\n");
        js.append("          if (eqOn && nrPct > 0) lbl = 'EQ+NR ' + nrPct;\n");
        js.append("          else if (nrPct > 0) lbl = (nrPct >= 100 ? 'NR: MAX' : ('NR: ' + nrPct + '%'));\n");
        js.append("          else if (eqOn) lbl = 'DSP: EQ';\n");
        js.append("        }\n");
        js.append("        [dspBtn, liteDspBtn].forEach(function(b) {\n");
        js.append("          if (!b) return;\n");
        js.append("          b.classList.toggle('active', eqOn || nrPct > 0);\n");
        js.append("          b.classList.toggle('nr-med', effNr && nrPct < 75);\n");
        js.append("          b.classList.toggle('nr-max', effNr && nrPct >= 75);\n");
        js.append("          b.classList.toggle('dsp-bank-byp', allByp);\n");
        js.append("          b.innerText = anyByp ? (lbl + '*') : lbl;\n");
        js.append("        });\n");
        js.append("      }\n");
        js.append("      window.__refreshDspBankAutoBypass = function() {\n");
        js.append("        try {\n");
        js.append("          var mEl = document.getElementById('metadata_span');\n");
        js.append("          var sEl = document.getElementById('span8');\n");
        js.append("          var raw = ((mEl && mEl.textContent) ? mEl.textContent : '') || ((sEl && sEl.textContent) ? sEl.textContent : '');\n");
        js.append("          raw = String(raw || '').trim();\n");
        js.append("          var slot = '';\n");
        js.append("          if (raw && raw.toLowerCase() !== 'scanning') {\n");
        js.append("            var k = raw.toLowerCase();\n");
        js.append("            if (window.__dspChannelBanks && window.__dspChannelBanks[k]) slot = window.__dspChannelBanks[k];\n");
        js.append("            if (!slot) {\n");
        js.append("              var fm = raw.match(/\\b(\\d{2,3}\\.\\d{3,4})\\b/);\n");
        js.append("              if (fm) {\n");
        js.append("                var fKey = parseFloat(fm[1]).toFixed(4);\n");
        js.append("                if (window.__dspFreqBanks && window.__dspFreqBanks[fKey]) slot = window.__dspFreqBanks[fKey];\n");
        js.append("              }\n");
        js.append("            }\n");
        js.append("          }\n");
        js.append("          window.__dspActiveBankSlot = slot;\n");
        js.append("          var eqAllowed = String(window.__dspEqBanksCsv || '').split(',').map(function(x){ return x.trim(); }).filter(Boolean);\n");
        js.append("          var nrAllowed = String(window.__dspNrBanksCsv || '').split(',').map(function(x){ return x.trim(); }).filter(Boolean);\n");
        js.append("          var nextEqByp = Boolean(slot && eqAllowed.indexOf(slot) === -1);\n");
        js.append("          var nextNrByp = Boolean(slot && nrAllowed.indexOf(slot) === -1);\n");
        js.append("          if (nextEqByp !== Boolean(window.__dspEqBankBypassed) || nextNrByp !== Boolean(window.__dspNrBankBypassed)) {\n");
        js.append("            window.__dspEqBankBypassed = nextEqByp;\n");
        js.append("            window.__dspNrBankBypassed = nextNrByp;\n");
        js.append("            window.__applyScannerDspRouting();\n");
        js.append("            syncDspBtnUi(window.__scannerDspMode || 0);\n");
        js.append("          }\n");
        js.append("        } catch(e) {}\n");
        js.append("      };\n");
        js.append("      if (!window.__dspBankWatcherInit) {\n");
        js.append("        window.__dspBankWatcherInit = true;\n");
        js.append("        setInterval(function(){ if (window.__refreshDspBankAutoBypass) window.__refreshDspBankAutoBypass(); }, 350);\n");
        js.append("        ['metadata_span', 'span8'].forEach(function(id){\n");
        js.append("          var el = document.getElementById(id);\n");
        js.append("          if (el) { try { new MutationObserver(function(){ window.__refreshDspBankAutoBypass(); }).observe(el, { childList:true, characterData:true, subtree:true }); } catch(e) {} }\n");
        js.append("        });\n");
        js.append("      }\n");
        js.append("      window.__applyScannerAudioSliders = function(eqPct, nrPct, nrBanksCsv, showHud, eqBanksCsv) {\n");
        js.append("        var eP = Math.max(0, Math.min(100, parseInt(eqPct, 10) || 0));\n");
        js.append("        var nP = Math.max(0, Math.min(100, parseInt(nrPct, 10) || 0));\n");
        js.append("        window.__dspEqPct = eP;\n");
        js.append("        window.__nrStrengthPct = nP;\n");
        js.append("        if (typeof nrBanksCsv === 'string') window.__dspNrBanksCsv = nrBanksCsv;\n");
        js.append("        if (typeof eqBanksCsv === 'string') window.__dspEqBanksCsv = eqBanksCsv;\n");
        js.append("        var nrLvl = (nP <= 0) ? 0 : (nP >= 75 ? 2 : 1);\n");
        js.append("        var m = (nrLvl << 1) | (eP > 0 ? 1 : 0);\n");
        js.append("        window.__scannerDspMode = m;\n");
        js.append("        window.__scannerDspOn = m > 0;\n");
        js.append("        if (m > 0) { window.__lastActiveDspMode = m; localStorage.setItem('proscan_last_active_dsp_mode_v1', String(m)); }\n");
        js.append("        localStorage.setItem('proscan_scanner_dsp_mode_v1', String(m));\n");
        js.append("        localStorage.setItem('proscan_scanner_dsp_v1', String(m > 0));\n");
        js.append("        localStorage.setItem('proscan_dsp_eq_pct_v1', String(eP));\n");
        js.append("        localStorage.setItem('proscan_nr_strength_pct_v1', String(nP));\n");
        js.append("        localStorage.setItem('proscan_dsp_eq_banks_v1', String(window.__dspEqBanksCsv || ''));\n");
        js.append("        localStorage.setItem('proscan_dsp_nr_banks_v1', String(window.__dspNrBanksCsv || ''));\n");
        js.append("        if (window.__refreshDspBankAutoBypass) window.__refreshDspBankAutoBypass();\n");
        js.append("        syncDspBtnUi(m);\n");
        js.append("        window.__applyScannerDspRouting();\n");
        js.append("        if (showHud && typeof showDisplayHud === 'function') {\n");
        js.append("          showDisplayHud('EQ: ' + eP + '% | NR: ' + nP + '%', 1400);\n");
        js.append("        }\n");
        js.append("      };\n");
        js.append("      window.__lastActiveDspMode = parseInt(localStorage.getItem('proscan_last_active_dsp_mode_v1') || '0', 10) || (window.__scannerDspMode > 0 ? window.__scannerDspMode : 0);\n");
        js.append("      window.__applyScannerDspState = function(modeOrBool, showHudMsg) {\n");
        js.append("        var m = (typeof modeOrBool === 'boolean') ? (modeOrBool ? 1 : 0) : (parseInt(modeOrBool, 10) || 0);\n");
        js.append("        m = Math.max(0, Math.min(5, m));\n");
        js.append("        if ((m & 1) === 1 && (parseInt(window.__dspEqPct, 10) || 0) === 0) window.__dspEqPct = 75;\n");
        js.append("        var nrLvl = m >> 1;\n");
        js.append("        if (nrLvl > 0 && (parseInt(window.__nrStrengthPct, 10) || 0) === 0) window.__nrStrengthPct = (nrLvl === 2 ? 100 : 55);\n");
        js.append("        window.__scannerDspMode = m;\n");
        js.append("        window.__scannerDspOn = m > 0;\n");
        js.append("        if (m > 0) { window.__lastActiveDspMode = m; localStorage.setItem('proscan_last_active_dsp_mode_v1', String(m)); }\n");
        js.append("        localStorage.setItem('proscan_scanner_dsp_mode_v1', String(m));\n");
        js.append("        localStorage.setItem('proscan_scanner_dsp_v1', String(m > 0));\n");
        js.append("        localStorage.setItem('proscan_dsp_eq_pct_v1', String(window.__dspEqPct));\n");
        js.append("        localStorage.setItem('proscan_nr_strength_pct_v1', String(window.__nrStrengthPct));\n");
        js.append("        if (window.AndroidApp && window.AndroidApp.setScannerDspModePref) window.AndroidApp.setScannerDspModePref(m);\n");
        js.append("        else if (window.AndroidApp && window.AndroidApp.setScannerDspPref) window.AndroidApp.setScannerDspPref(m > 0);\n");
        js.append("        if (window.AndroidApp && window.AndroidApp.setScannerAudioSlidersPref) window.AndroidApp.setScannerAudioSlidersPref(window.__dspEqPct, window.__nrStrengthPct, window.__dspNrBanksCsv, window.__dspEqBanksCsv);\n");
        js.append("        syncDspBtnUi(m);\n");
        js.append("        window.__applyScannerDspRouting();\n");
        js.append("        if (showHudMsg && typeof showDisplayHud === 'function') {\n");
        js.append("          var eTxt = ((m & 1) === 1) ? (window.__dspEqPct + '%') : 'OFF';\n");
        js.append("          var nTxt = (nrLvl > 0) ? (window.__nrStrengthPct + '%') : 'OFF';\n");
        js.append("          showDisplayHud('EQ: ' + eTxt + ' | NR: ' + nTxt, 1500);\n");
        js.append("        }\n");
        js.append("        if (window.__scheduleSaveLastLook) window.__scheduleSaveLastLook();\n");
        js.append("      };\n");
        js.append("      syncDspBtnUi(window.__scannerDspMode);\n");
        js.append("      function bindDspBtnEvents(btnEl) {\n");
        js.append("        if (!btnEl || btnEl.__dspEventsBound) return;\n");
        js.append("        btnEl.__dspEventsBound = true;\n");
        js.append("        var hT = null, tapT = null, longF = false;\n");
        js.append("        btnEl.addEventListener('pointerdown', function(ev) {\n");
        js.append("          if (ev.type === 'mousedown' && ev.button !== 0) return;\n");
        js.append("          clearTimeout(hT); longF = false;\n");
        js.append("          hT = setTimeout(function() {\n");
        js.append("            hT = null; longF = true; clearTimeout(tapT); tapT = null;\n");
        js.append("            if (navigator.vibrate) navigator.vibrate(35);\n");
        js.append("            if (window.AndroidApp && window.AndroidApp.openAudioSlidersMenu) window.AndroidApp.openAudioSlidersMenu();\n");
        js.append("            else if (window.AndroidApp && window.AndroidApp.openToolsMenu) window.AndroidApp.openToolsMenu();\n");
        js.append("          }, 500);\n");
        js.append("        });\n");
        js.append("        btnEl.addEventListener('pointerup', function() {\n");
        js.append("          var wasTap = hT !== null; clearTimeout(hT); hT = null;\n");
        js.append("          if (wasTap && !longF) {\n");
        js.append("            if (tapT !== null) {\n");
        js.append("              clearTimeout(tapT); tapT = null;\n");
        js.append("              if (navigator.vibrate) navigator.vibrate([18, 45, 18]);\n");
        js.append("              var curM = window.__scannerDspMode || 0;\n");
        js.append("              if (curM > 0) {\n");
        js.append("                window.__lastActiveDspMode = curM;\n");
        js.append("                localStorage.setItem('proscan_last_active_dsp_mode_v1', String(curM));\n");
        js.append("                window.__applyScannerDspState(0, false);\n");
        js.append("                if (typeof showDisplayHud === 'function') showDisplayHud('DSP & NR: ALL OFF (2x tap to restore)', 1600);\n");
        js.append("              } else {\n");
        js.append("                var eqP = parseInt(window.__dspEqPct, 10) || 0;\n");
        js.append("                var nrP = parseInt(window.__nrStrengthPct, 10) || 0;\n");
        js.append("                var fallbackM = ((nrP > 0 ? ((nrP >= 75 ? 2 : 1) << 1) : 0) | (eqP > 0 ? 1 : 0)) || 1;\n");
        js.append("                var restoreM = (window.__lastActiveDspMode > 0) ? window.__lastActiveDspMode : fallbackM;\n");
        js.append("                window.__applyScannerDspState(restoreM, true);\n");
        js.append("              }\n");
        js.append("            } else {\n");
        js.append("              tapT = setTimeout(function() {\n");
        js.append("                tapT = null;\n");
        js.append("                if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("                var cur = window.__scannerDspMode || 0;\n");
        js.append("                var curEq = (cur & 1) === 1, curNr = (cur >> 1) > 0;\n");
        js.append("                var nrOnLvl = ((parseInt(window.__nrStrengthPct, 10) || 55) >= 75) ? 2 : 1;\n");
        js.append("                var nxt = 0;\n");
        js.append("                if (!curEq && !curNr) nxt = 1;\n");
        js.append("                else if (curEq && !curNr) nxt = (nrOnLvl << 1);\n");
        js.append("                else if (!curEq && curNr) nxt = (nrOnLvl << 1) | 1;\n");
        js.append("                else nxt = 0;\n");
        js.append("                window.__applyScannerDspState(nxt, true);\n");
        js.append("              }, 260);\n");
        js.append("            }\n");
        js.append("          }\n");
        js.append("        });\n");
        js.append("        btnEl.addEventListener('pointerleave', function() { clearTimeout(hT); hT = null; });\n");
        js.append("        btnEl.addEventListener('pointercancel', function() { clearTimeout(hT); hT = null; });\n");
        js.append("        btnEl.addEventListener('contextmenu', function(e) { e.preventDefault(); });\n");
        js.append("      }\n");
        js.append("      bindDspBtnEvents(dspBtn);\n");
        js.append("      bindDspBtnEvents(liteDspBtn);\n");
        js.append("      rowParent.appendChild(dspBtn);\n");
        js.append("    }\n");

        /* Always Hook #btn-voice-toggle (Even if Web_Server_User_HTML.htm Created It First!) */
        js.append("    var ledsLeft = document.querySelector('.top-leds-left');\n");
        js.append("    if (ledsLeft) {\n");
        js.append("      var existingVBtn = document.getElementById('btn-voice-toggle');\n");
        js.append("      if (!existingVBtn) {\n");
        js.append("        existingVBtn = document.createElement('button');\n");
        js.append("        existingVBtn.id = 'btn-voice-toggle'; existingVBtn.type = 'button';\n");
        js.append("        ledsLeft.appendChild(existingVBtn);\n");
        js.append("      }\n");
        js.append("      if (!existingVBtn.__nativeVoiceHooked) {\n");
        js.append("        var freshVBtn = existingVBtn.cloneNode(false);\n");
        js.append("        freshVBtn.id = 'btn-voice-toggle'; freshVBtn.type = 'button';\n");
        js.append("        freshVBtn.innerHTML = '<div class=\"sq-hw-cap\"></div><span class=\"sq-hw-lbl\">VOICE</span>';\n");
        js.append("        freshVBtn.__nativeVoiceHooked = true;\n");
        js.append("        existingVBtn.parentNode.replaceChild(freshVBtn, existingVBtn);\n");
        js.append("        var savedVoiceInit = ").append(voicePref).append(" || (localStorage.getItem('proscan_voice_readout_v1') === 'true');\n");
        js.append("        window.__voiceReadoutEnabled = Boolean(savedVoiceInit);\n");
        js.append("        window.__vOn = window.__voiceReadoutEnabled;\n");
        js.append("        freshVBtn.classList.toggle('active', window.__voiceReadoutEnabled);\n");

        js.append("        window.__setVoiceReadoutState = function(enable, showHud, persistPref) {\n");
        js.append("          window.__voiceReadoutEnabled = Boolean(enable);\n");
        js.append("          window.__vOn = window.__voiceReadoutEnabled;\n");
        js.append("          var vb = document.getElementById('btn-voice-toggle');\n");
        js.append("          if (vb) vb.classList.toggle('active', window.__voiceReadoutEnabled);\n");
        js.append("          if (persistPref) {\n");
        js.append("            localStorage.setItem('proscan_voice_readout_v1', String(window.__voiceReadoutEnabled));\n");
        js.append("            if (window.AndroidApp && window.AndroidApp.setVoiceReadoutPref) window.AndroidApp.setVoiceReadoutPref(window.__voiceReadoutEnabled);\n");
        js.append("            if (window.__scheduleSaveLastLook) window.__scheduleSaveLastLook();\n");
        js.append("          }\n");
        js.append("          if (!window.__voiceReadoutEnabled) {\n");
        js.append("            if (window.__closeRxTtsSession) window.__closeRxTtsSession();\n");
        js.append("            if (window.AndroidApp && window.AndroidApp.cancelPendingRadioTts) window.AndroidApp.cancelPendingRadioTts();\n");
        js.append("          }\n");
        js.append("          if (showHud && typeof showDisplayHud === 'function') {\n");
        js.append("            showDisplayHud('VOICE READOUT: ' + (window.__voiceReadoutEnabled ? 'ON' : 'OFF'), 1400);\n");
        js.append("          }\n");
        js.append("        };\n");

        js.append("        freshVBtn.addEventListener('click', function() {\n");
        js.append("          if (navigator.vibrate) navigator.vibrate(25);\n");
        js.append("          window.__setVoiceReadoutState(!window.__voiceReadoutEnabled, true, true);\n");
        js.append("          if (window.__voiceReadoutEnabled) {\n");
        js.append("            window.__speakTextAfterRx('Voice readout on', true);\n");
        js.append("          }\n");
        js.append("        });\n");
        js.append("      }\n");
        js.append("    }\n");

        /* Anti-Drift Scanner Audio Buffer Catch-Up */
        js.append("    if (!window.__audioBufferCatchupHooked) {\n");
        js.append("      window.__audioBufferCatchupHooked = true;\n");
        js.append("      setInterval(function() {\n");
        js.append("        try {\n");
        js.append("          var p = document.getElementById('audio_player'), rx = document.getElementById('rx-led');\n");
        js.append("          var rxLit = Boolean(rx && rx.classList.contains('active'));\n");
        js.append("          if (p && !p.paused) {\n");
        js.append("            if (p.buffered && p.buffered.length > 0) {\n");
        js.append("              var end = p.buffered.end(p.buffered.length - 1);\n");
        js.append("              var lag = end - p.currentTime;\n");
        js.append("              if (!rxLit && lag > 0.9) {\n");
        js.append("                p.currentTime = end - 0.15;\n");
        js.append("                p.playbackRate = 1.0;\n");
        js.append("              } else if (lag > 0.45) {\n");
        js.append("                p.playbackRate = 1.06;\n");
        js.append("              } else {\n");
        js.append("                p.playbackRate = 1.0;\n");
        js.append("              }\n");
        js.append("            }\n");
        js.append("          }\n");
        js.append("        } catch(e) {}\n");
        js.append("      }, 3000);\n");
        js.append("    }\n");

        js.append("    var logTb = document.getElementById('mini-log-data');\n");
        js.append("    if (logTb && !logTb.__hitHudHooked) {\n");
        js.append("      logTb.__hitHudHooked = true;\n");
        js.append("      logTb.addEventListener('click', function(e) {\n");
        js.append("        var tr = e.target.closest('tr'); if (!tr || tr.children.length < 5) return;\n");
        js.append("        var fqText = (tr.children[1].textContent || '').trim();\n");
        js.append("        var nameTd = tr.children[4]; var badge = nameTd.querySelector('.freq-hit-badge');\n");
        js.append("        var hitsText = nameTd.getAttribute('data-hit-count') || (badge ? (badge.textContent || '').replace(/[^0-9]/g, '') : '') || '1';\n");
        js.append("        var rawTitle = nameTd.getAttribute('title') || nameTd.innerText || '';\n");
        js.append("        var closeParen = rawTitle.indexOf(')');\n");
        js.append("        var cleanName = (closeParen !== -1 ? rawTitle.slice(closeParen + 1) : rawTitle).trim();\n");
        js.append("        if (navigator.vibrate) navigator.vibrate(15);\n");
        js.append("        if (fqText && location.hostname) {\n");
        js.append("          fetch('http://' + location.hostname + ':5055/api/hit-stats?freq=' + encodeURIComponent(fqText), { cache: 'no-store' })\n");
        js.append("            .then(function(r) { return r.ok ? r.json() : null; })\n");
        js.append("            .then(function(d) {\n");
        js.append("              if (d && typeof d.all === 'number' && typeof showDisplayHud === 'function') {\n");
        js.append("                showDisplayHud(cleanName + ' • TODAY: ' + d.today + ' | ALL: ' + d.all, 2800);\n");
        js.append("              } else if (typeof showDisplayHud === 'function') {\n");
        js.append("                showDisplayHud(cleanName + ' • HITS: ' + hitsText, 2200);\n");
        js.append("              }\n");
        js.append("            }).catch(function() {\n");
        js.append("              if (typeof showDisplayHud === 'function') showDisplayHud(cleanName + ' • HITS: ' + hitsText, 2200);\n");
        js.append("            });\n");
        js.append("        } else if (typeof showDisplayHud === 'function') {\n");
        js.append("          showDisplayHud(cleanName + ' • HITS: ' + hitsText, 2200);\n");
        js.append("        }\n");
        js.append("      });\n");
        js.append("    }\n");

        js.append("    var oldAudioBtn = document.getElementById('btn-audio-toggle');\n");
        js.append("    var oldDispBtn = document.getElementById('btn-disp-toggle');\n");
        js.append("    if (oldAudioBtn && !oldAudioBtn.__vlcUnifiedHooked) {\n");
        js.append("      var aBtn = oldAudioBtn.cloneNode(true); aBtn.__vlcUnifiedHooked = true;\n");
        js.append("      oldAudioBtn.parentNode.replaceChild(aBtn, oldAudioBtn);\n");
        js.append("      var mBtn = null;\n");
        js.append("      if (oldDispBtn) {\n");
        js.append("        mBtn = oldDispBtn.cloneNode(true);\n");
        js.append("        mBtn.removeAttribute('onclick');\n");
        js.append("        mBtn.__vlcMuteHooked = true;\n");
        js.append("        oldDispBtn.parentNode.replaceChild(mBtn, oldDispBtn);\n");
        js.append("      }\n");
        js.append("      window.__simpleAutoDuckOn = (window.AndroidApp && window.AndroidApp.isAutoDuckOn) ? window.AndroidApp.isAutoDuckOn() : true;\n");
        js.append("      window.__scannerMuted = false;\n");
        js.append("      function renderAudioLabel() {\n");
        js.append("        var isOn = Boolean((typeof isDisplayOn !== 'undefined' && isDisplayOn) || (typeof isConnected !== 'undefined' && isConnected));\n");
        js.append("        var soundOn = Boolean(typeof isConnected !== 'undefined' && isConnected);\n");
        js.append("        aBtn.classList.toggle('active', isOn);\n");
        js.append("        aBtn.innerHTML = '<span class=\"inline-led\" id=\"audio-inline-led\"></span> POWER';\n");
        js.append("        if (mBtn) {\n");
        js.append("          mBtn.classList.toggle('active', soundOn);\n");
        js.append("          mBtn.innerHTML = '<span class=\"inline-led\" id=\"disp-inline-led\"></span> SOUND';\n");
        js.append("        }\n");
        js.append("        if (window.AndroidApp && window.AndroidApp.syncScannerState) window.AndroidApp.syncScannerState(isOn, soundOn);\n");
        js.append("      }\n");
        js.append("      window.__syncPowerAndMuteUi = renderAudioLabel;\n");
        js.append("      if (typeof window.toggleDisplay === 'function' && !window.__apkToggleDispWrapped) {\n");
        js.append("        window.__apkToggleDispWrapped = true;\n");
        js.append("        var origToggleDisp = window.toggleDisplay;\n");
        js.append("        window.toggleDisplay = function() {\n");
        js.append("          var r = origToggleDisp.apply(this, arguments);\n");
        js.append("          if (typeof isDisplayOn !== 'undefined' && isDisplayOn) {\n");
        js.append("            window.__lastRenderedIdsSig = '';\n");
        js.append("            if (window.__replayCachedHistoryIfBlank) window.__replayCachedHistoryIfBlank();\n");
        js.append("          }\n");
        js.append("          renderAudioLabel();\n");
        js.append("          return r;\n");
        js.append("        };\n");
        js.append("      }\n");
        js.append("      window.__setScannerAudioState = function(play) {\n");
        js.append("        var player = document.getElementById('audio_player');\n");
        js.append("        if (play) {\n");
        js.append("          isConnected = true;\n");
        js.append("          if (player) {\n");
        js.append("            player.setAttribute('playsinline', '');\n");
        js.append("            player.muted = false;\n");
        js.append("            player.volume = 1.0;\n");
        js.append("            if (player.paused) player.play().catch(function(){});\n");
        js.append("            if (typeof setupAudioDetection === 'function') setupAudioDetection();\n");
        js.append("            if (window.audioContext && (window.audioContext.state === 'suspended' || window.audioContext.state === 'interrupted')) { try { window.audioContext.resume().catch(function(){}); } catch(e){} }\n");
        js.append("            if (window.__applyScannerDspRouting) setTimeout(function(){ if (isConnected) window.__applyScannerDspRouting(); }, 300);\n");
        js.append("          }\n");
        js.append("          if (localStorage.getItem('proscan_voice_readout_v1') === 'true' && window.__setVoiceReadoutState) window.__setVoiceReadoutState(true, false, false);\n");
        js.append("          if (window.AndroidApp && window.AndroidApp.setScannerAudioConnected) window.AndroidApp.setScannerAudioConnected(true);\n");
        js.append("          if (window.AndroidApp) window.AndroidApp.setBackgroundAudioMode(true);\n");
        js.append("        } else {\n");
        js.append("          isConnected = false;\n");
        js.append("          if (player) {\n");
        js.append("            player.muted = true;\n");
        js.append("            player.volume = 0;\n");
        js.append("            try { player.pause(); } catch(e) {}\n");
        js.append("          }\n");
        js.append("          if (window.audioContext && window.audioContext.state === 'running' && typeof window.audioContext.suspend === 'function') { try { window.audioContext.suspend().catch(function(){}); } catch(e){} }\n");
        js.append("          if (window.__setVoiceReadoutState) window.__setVoiceReadoutState(false, false, false);\n");
        js.append("          if (window.AndroidApp && window.AndroidApp.setScannerAudioConnected) window.AndroidApp.setScannerAudioConnected(false);\n");
        js.append("          if (window.AndroidApp) window.AndroidApp.setBackgroundAudioMode(false);\n");
        js.append("        }\n");
        js.append("        renderAudioLabel();\n");
        js.append("        if (window.__syncPwrGlowState) window.__syncPwrGlowState();\n");
        js.append("      };\n");
        js.append("      window.__setScannerPowerState = function(turnOn) {\n");
        js.append("        if (turnOn) {\n");
        js.append("          window.__scannerMuted = false;\n");
        js.append("          if (typeof isDisplayOn !== 'undefined' && !isDisplayOn && typeof toggleDisplay === 'function') toggleDisplay();\n");
        js.append("          window.__setScannerAudioState(true);\n");
        js.append("        } else {\n");
        js.append("          window.__scannerMuted = false;\n");
        js.append("          window.__setScannerAudioState(false);\n");
        js.append("          if (typeof isDisplayOn !== 'undefined' && isDisplayOn && typeof toggleDisplay === 'function') toggleDisplay();\n");
        js.append("        }\n");
        js.append("        renderAudioLabel();\n");
        js.append("      };\n");
        js.append("      window.__toggleScannerMute = function() {\n");
        js.append("        var nextSound = !(typeof isConnected !== 'undefined' && isConnected);\n");
        js.append("        window.__scannerMuted = !nextSound;\n");
        js.append("        window.__setScannerAudioState(nextSound);\n");
        js.append("        if (typeof showDisplayHud === 'function') showDisplayHud('SCANNER SOUND: ' + (nextSound ? 'ON' : 'OFF'), 1200);\n");
        js.append("        renderAudioLabel();\n");
        js.append("      };\n");
        js.append("      window.__lastAudioCtxBounceMs = 0;\n");
        js.append("      window.__lastStreamReconnectMs = 0;\n");
        js.append("      window.__scannerAudioSawInterruption = false;\n");
        js.append("      window.__bounceAudioContextOutput = function() {\n");
        js.append("        try {\n");
        js.append("          var p = document.getElementById('audio_player');\n");
        js.append("          if (p) { p.muted = false; if (p.volume < 0.99) p.volume = 1.0; }\n");
        js.append("          if (typeof setupAudioDetection === 'function' && !window.audioContext) setupAudioDetection();\n");
        js.append("          if (window.__applyScannerDspRouting) window.__applyScannerDspRouting();\n");
        js.append("          if (window.audioContext && window.analyser) {\n");
        js.append("            try { window.analyser.connect(window.audioContext.destination); } catch(e) {}\n");
        js.append("          }\n");
        js.append("          if (window.audioContext) {\n");
        js.append("            var nowB = Date.now();\n");
        js.append("            if (nowB - (window.__lastAudioCtxBounceMs || 0) > 2200) {\n");
        js.append("              window.__lastAudioCtxBounceMs = nowB;\n");
        js.append("              if (window.audioContext.state === 'suspended' || window.audioContext.state === 'interrupted') {\n");
        js.append("                window.audioContext.resume().catch(function(){});\n");
        js.append("              } else if (typeof window.audioContext.suspend === 'function') {\n");
        js.append("                window.audioContext.suspend().then(function() {\n");
        js.append("                  if (window.audioContext) return window.audioContext.resume();\n");
        js.append("                }).catch(function() {\n");
        js.append("                  try { if (window.audioContext) window.audioContext.resume(); } catch(e) {}\n");
        js.append("                });\n");
        js.append("              }\n");
        js.append("            }\n");
        js.append("          }\n");
        js.append("        } catch(e) {}\n");
        js.append("      };\n");
        js.append("      window.__reconnectScannerAudioStream = function(reason) {\n");
        js.append("        try {\n");
        js.append("          if (typeof isConnected === 'undefined' || !isConnected) return;\n");
        js.append("          var nowR = Date.now();\n");
        js.append("          if (nowR - (window.__lastStreamReconnectMs || 0) < 4000) return;\n");
        js.append("          window.__lastStreamReconnectMs = nowR;\n");
        js.append("          var p = document.getElementById('audio_player');\n");
        js.append("          if (!p) return;\n");
        js.append("          var rawSrc = window.__scannerStreamBaseUrl || p.currentSrc || p.src || '';\n");
        js.append("          if (!rawSrc) {\n");
        js.append("            var srcEl = p.querySelector('source');\n");
        js.append("            if (srcEl && srcEl.src) rawSrc = srcEl.src;\n");
        js.append("          }\n");
        js.append("          if (rawSrc) {\n");
        js.append("            var cleanBaseSrc = rawSrc.split('?')[0];\n");
        js.append("            window.__scannerStreamBaseUrl = cleanBaseSrc;\n");
        js.append("            p.pause();\n");
        js.append("            p.removeAttribute('src');\n");
        js.append("            p.load();\n");
        js.append("            setTimeout(function() {\n");
        js.append("              try {\n");
        js.append("                if (typeof isConnected === 'undefined' || !isConnected) return;\n");
        js.append("                p.src = cleanBaseSrc;\n");
        js.append("                p.muted = false; p.volume = 1.0;\n");
        js.append("                p.load();\n");
        js.append("                p.play().catch(function(){});\n");
        js.append("              } catch(e) {}\n");
        js.append("            }, 120);\n");
        js.append("          } else {\n");
        js.append("            p.muted = false; p.volume = 1.0;\n");
        js.append("            p.load();\n");
        js.append("            p.play().catch(function(){});\n");
        js.append("          }\n");
        js.append("          setTimeout(function() { if (window.__bounceAudioContextOutput) window.__bounceAudioContextOutput(); }, 650);\n");
        js.append("        } catch(e) {}\n");
        js.append("      };\n");
        js.append("      window.__recoverScannerAudioPipeline = function(reason) {\n");
        js.append("        try {\n");
        js.append("          if (typeof isConnected === 'undefined' || !isConnected) return;\n");
        js.append("          var p = document.getElementById('audio_player');\n");
        js.append("          if (!p) return;\n");
        js.append("          p.muted = false; if (p.volume < 0.99) p.volume = 1.0;\n");
        js.append("          window.__bounceAudioContextOutput();\n");
        js.append("          if (p.paused || p.ended || p.error || p.readyState < 2) {\n");
        js.append("            window.__reconnectScannerAudioStream(reason || 'recover');\n");
        js.append("          }\n");
        js.append("        } catch(e) {}\n");
        js.append("      };\n");
        js.append("      (function hookPlayerRecoveryEvents() {\n");
        js.append("        var p = document.getElementById('audio_player');\n");
        js.append("        if (!p || p.__recoveryEventsHooked) return;\n");
        js.append("        p.__recoveryEventsHooked = true;\n");
        js.append("        var markInt = function() { if (typeof isConnected !== 'undefined' && isConnected) window.__scannerAudioSawInterruption = true; };\n");
        js.append("        p.addEventListener('pause', markInt);\n");
        js.append("        p.addEventListener('stalled', markInt);\n");
        js.append("        p.addEventListener('error', function() {\n");
        js.append("          markInt();\n");
        js.append("          setTimeout(function() { if (window.__reconnectScannerAudioStream) window.__reconnectScannerAudioStream('media_error'); }, 1800);\n");
        js.append("        });\n");
        js.append("        p.addEventListener('ended', function() {\n");
        js.append("          markInt();\n");
        js.append("          setTimeout(function() { if (window.__reconnectScannerAudioStream) window.__reconnectScannerAudioStream('media_ended'); }, 1200);\n");
        js.append("        });\n");
        js.append("        p.addEventListener('play', function() {\n");
        js.append("          if (typeof isConnected === 'undefined' || !isConnected) {\n");
        js.append("            p.muted = true; p.volume = 0; try { p.pause(); } catch(e) {}\n");
        js.append("          }\n");
        js.append("        });\n");
        js.append("        p.addEventListener('playing', function() {\n");
        js.append("          try {\n");
        js.append("            if (typeof isConnected === 'undefined' || !isConnected) {\n");
        js.append("              p.muted = true; p.volume = 0; try { p.pause(); } catch(e) {}\n");
        js.append("              return;\n");
        js.append("            }\n");
        js.append("            if (!window.__scannerStreamBaseUrl && (p.currentSrc || p.src)) {\n");
        js.append("              window.__scannerStreamBaseUrl = (p.currentSrc || p.src);\n");
        js.append("            }\n");
        js.append("            if (typeof isConnected !== 'undefined' && isConnected && window.__scannerAudioSawInterruption) {\n");
        js.append("              window.__scannerAudioSawInterruption = false;\n");
        js.append("              setTimeout(function() { if (window.__bounceAudioContextOutput) window.__bounceAudioContextOutput(); }, 350);\n");
        js.append("            }\n");
        js.append("          } catch(e) {}\n");
        js.append("        });\n");
        js.append("      })();\n");
        js.append("      renderAudioLabel();\n");
        js.append("      var __wdLastCt = -1, __wdLastAdvMs = Date.now(), __wdPausedTicks = 0;\n");
        js.append("      setInterval(function() {\n");
        js.append("        if (typeof isConnected !== 'undefined' && isConnected) {\n");
        js.append("          var p = document.getElementById('audio_player');\n");
        js.append("          if (p) {\n");
        js.append("            p.muted = false; if (p.volume < 0.99) p.volume = 1.0;\n");
        js.append("            if (p.paused) {\n");
        js.append("              __wdPausedTicks++;\n");
        js.append("              try { p.play().catch(function(){}); } catch(e){}\n");
        js.append("              if (__wdPausedTicks >= 2 && window.__reconnectScannerAudioStream) {\n");
        js.append("                __wdPausedTicks = 0;\n");
        js.append("                window.__reconnectScannerAudioStream('paused_stuck');\n");
        js.append("              }\n");
        js.append("            } else {\n");
        js.append("              __wdPausedTicks = 0;\n");
        js.append("              var ct = p.currentTime;\n");
        js.append("              if (typeof ct === 'number' && !isNaN(ct) && ct !== __wdLastCt) {\n");
        js.append("                __wdLastCt = ct;\n");
        js.append("                __wdLastAdvMs = Date.now();\n");
        js.append("              } else if (Date.now() - __wdLastAdvMs > 9000) {\n");
        js.append("                __wdLastAdvMs = Date.now();\n");
        js.append("                if (window.__reconnectScannerAudioStream) window.__reconnectScannerAudioStream('stalled_9s');\n");
        js.append("              }\n");
        js.append("            }\n");
        js.append("          }\n");
        js.append("          if (window.audioContext && (window.audioContext.state === 'suspended' || window.audioContext.state === 'interrupted')) { try { window.audioContext.resume(); } catch(e){} }\n");
        js.append("        } else {\n");
        js.append("          __wdPausedTicks = 0; __wdLastAdvMs = Date.now();\n");
        js.append("          var pOff = document.getElementById('audio_player');\n");
        js.append("          if (pOff && (!pOff.paused || !pOff.muted || pOff.volume > 0)) {\n");
        js.append("            pOff.muted = true; pOff.volume = 0; try { pOff.pause(); } catch(e) {}\n");
        js.append("          }\n");
        js.append("        }\n");
        js.append("      }, 2500);\n");
        js.append("      window.__stopScannerAudioFromBt = function() { window.__scannerMuted = Boolean(typeof isDisplayOn !== 'undefined' && isDisplayOn); window.__setScannerAudioState(false); };\n");
        js.append("      var aTimer = null, aLong = false;\n");
        js.append("      aBtn.addEventListener('pointerdown', function() {\n");
        js.append("        clearTimeout(aTimer); aLong = false;\n");
        js.append("        aTimer = setTimeout(function() {\n");
        js.append("          aTimer = null; aLong = true; if (navigator.vibrate) navigator.vibrate(35);\n");
        js.append("          if (typeof toggleDisplay === 'function') toggleDisplay();\n");
        js.append("          if (typeof showDisplayHud === 'function') showDisplayHud((typeof isDisplayOn !== 'undefined' && isDisplayOn) ? 'DISPLAY: ON' : 'DISPLAY: OFF (AUDIO ONLY)', 1400);\n");
        js.append("        }, 500);\n");
        js.append("      });\n");
        js.append("      aBtn.addEventListener('pointerup', function() {\n");
        js.append("        var wasActive = aTimer !== null; clearTimeout(aTimer); aTimer = null;\n");
        js.append("        if (wasActive && !aLong) {\n");
        js.append("          if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("          var anyOn = Boolean((typeof isDisplayOn !== 'undefined' && isDisplayOn) || (typeof isConnected !== 'undefined' && isConnected));\n");
        js.append("          window.__setScannerPowerState(!anyOn);\n");
        js.append("        }\n");
        js.append("      });\n");
        js.append("      aBtn.addEventListener('pointerleave', function() { clearTimeout(aTimer); aTimer = null; });\n");
        js.append("      aBtn.addEventListener('pointercancel', function() { clearTimeout(aTimer); aTimer = null; });\n");
        js.append("      if (mBtn) {\n");
        js.append("        mBtn.addEventListener('click', function() {\n");
        js.append("          if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("          window.__toggleScannerMute();\n");
        js.append("        });\n");
        js.append("      }\n");
        js.append("      if (aBtn.parentNode && !document.getElementById('btn-tools-open')) {\n");
        js.append("        var toolsBtn = document.createElement('button');\n");
        js.append("        toolsBtn.id = 'btn-tools-open'; toolsBtn.className = 'btn'; toolsBtn.type = 'button';\n");
        js.append("        toolsBtn.title = 'Tap: Tools Menu | Hold: Smart Control';\n");
        js.append("        toolsBtn.innerText = 'TOOLS';\n");
        js.append("        window.__scannerLampState = false;\n");
        js.append("        var tlTimer = null, tlLong = false;\n");
        js.append("        toolsBtn.addEventListener('pointerdown', function() {\n");
        js.append("          clearTimeout(tlTimer); tlLong = false;\n");
        js.append("          tlTimer = setTimeout(function() {\n");
        js.append("            tlTimer = null; tlLong = true;\n");
        js.append("            if (navigator.vibrate) navigator.vibrate(40);\n");
        js.append("            window.__scannerLampState = !window.__scannerLampState;\n");
        js.append("            if (window.AndroidApp && window.AndroidApp.triggerBedroomLamp) {\n");
        js.append("              window.AndroidApp.triggerBedroomLamp(window.__scannerLampState);\n");
        js.append("            }\n");
        js.append("          }, 500);\n");
        js.append("        });\n");
        js.append("        toolsBtn.addEventListener('pointerup', function() {\n");
        js.append("          var wasTap = tlTimer !== null; clearTimeout(tlTimer); tlTimer = null;\n");
        js.append("          if (wasTap && !tlLong) {\n");
        js.append("            if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("            if (window.AndroidApp && window.AndroidApp.openToolsMenu) window.AndroidApp.openToolsMenu();\n");
        js.append("          }\n");
        js.append("        });\n");
        js.append("        toolsBtn.addEventListener('pointerleave', function() { clearTimeout(tlTimer); tlTimer = null; });\n");
        js.append("        toolsBtn.addEventListener('pointercancel', function() { clearTimeout(tlTimer); tlTimer = null; });\n");
        js.append("        toolsBtn.addEventListener('contextmenu', function(ev) { ev.preventDefault(); });\n");
        js.append("        aBtn.parentNode.appendChild(toolsBtn);\n");
        js.append("      }\n");
        js.append("    }\n");

        /* Top LEDs Right: MIN + EXIT (Symmetrical 2 + 2 with WAKE + VOICE on Left) */
        js.append("    var ledsRight = document.querySelector('.top-leds-right');\n");
        js.append("    if (ledsRight && !document.getElementById('btn-hardware-exit')) {\n");
        js.append("      var minBtn = document.createElement('button');\n");
        js.append("      minBtn.id = 'btn-hardware-min'; minBtn.type = 'button';\n");
        js.append("      minBtn.title = 'Tap: Minimize App (Keep Audio Running)';\n");
        js.append("      minBtn.innerHTML = '<div class=\"sq-hw-cap\"></div><span class=\"sq-hw-lbl\">MIN</span>';\n");
        js.append("      minBtn.classList.add('active');\n");
        js.append("      ledsRight.appendChild(minBtn);\n");
        js.append("      minBtn.addEventListener('click', function() {\n");
        js.append("        if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("        if (window.AndroidApp && window.AndroidApp.minimizeApp) window.AndroidApp.minimizeApp();\n");
        js.append("      });\n");

        js.append("      var exitBtn = document.createElement('button');\n");
        js.append("      exitBtn.id = 'btn-hardware-exit'; exitBtn.type = 'button';\n");
        js.append("      exitBtn.title = 'Tap: Clean Exit App';\n");
        js.append("      exitBtn.innerHTML = '<div class=\"sq-hw-cap\"></div><span class=\"sq-hw-lbl\">EXIT</span>';\n");
        js.append("      exitBtn.classList.add('active');\n");
        js.append("      ledsRight.appendChild(exitBtn);\n");
        js.append("      window.__syncPwrGlowState = function() {\n");
        js.append("        exitBtn.classList.add('active');\n");
        js.append("      };\n");
        js.append("      window.__syncPwrGlowState();\n");

        js.append("      window.__performScannerPowerOff = function() {\n");
        js.append("        var wasDisplayOn = Boolean(typeof isDisplayOn !== 'undefined' && isDisplayOn);\n");
        js.append("        if (window.__setScannerAudioState) window.__setScannerAudioState(false);\n");
        js.append("        isDisplayOn = false;\n");
        js.append("        window.__scannerMuted = false;\n");
        js.append("        if (window.__syncPowerAndMuteUi) window.__syncPowerAndMuteUi();\n");
        js.append("        if (!wasDisplayOn) {\n");
        js.append("          if (navigator.vibrate) navigator.vibrate(25);\n");
        js.append("          if (window.AndroidApp) window.AndroidApp.exitApp();\n");
        js.append("          return;\n");
        js.append("        }\n");
        js.append("        if (navigator.vibrate) navigator.vibrate([45, 60, 55]);\n");
        js.append("        var dispEl = document.querySelector('.scanner-display');\n");
        js.append("        var logWrap = document.querySelector('.log-wrapper');\n");
        js.append("        var imgD = document.getElementById('custom-imgd'); if (imgD) imgD.classList.add('disconnected');\n");
        js.append("        var imgF = document.getElementById('custom-imgf'); if (imgF) imgF.classList.add('disconnected');\n");
        js.append("        var clk = document.getElementById('display-clock-hud'); if (clk) clk.classList.add('disconnected');\n");
        js.append("        var bat = document.getElementById('scanner-bat-hud'); if (bat) bat.classList.add('disconnected');\n");
        js.append("        var conn = document.getElementById('scanner-conn-hud'); if (conn) conn.classList.add('disconnected');\n");
        js.append("        var rHud = document.getElementById('scanner-radio-hud'); if (rHud) rHud.classList.add('disconnected');\n");
        js.append("        document.documentElement.classList.add('tv-off', 'tv-shutting-down');\n");
        js.append("        if (dispEl) dispEl.classList.add('tv-shutting-down');\n");
        js.append("        if (logWrap) logWrap.classList.add('tv-shutting-down');\n");
        js.append("        setTimeout(function() { if (window.AndroidApp) window.AndroidApp.exitApp(); }, 720);\n");
        js.append("      };\n");

        js.append("      exitBtn.addEventListener('click', function() {\n");
        js.append("        window.__performScannerPowerOff();\n");
        js.append("      });\n");
        js.append("    }\n");
        js.append("    if (!window.__crossIpSynced && typeof applySkin === 'function' && window.__fsAlternatingSkinsHooked && document.getElementById('btn-voice-toggle') && document.getElementById('btn-scanner-dsp')) {\n");
        js.append("      window.__crossIpSynced = true;\n");
        js.append("      window.__restoringLastLook = true;\n");
        js.append("      var __restoredTargetSkinIdx = -1;\n");
        js.append("      try {\n");
        js.append("        var forceBackupRestore = ").append(pendingRestorePref).append(";\n");
        js.append("        var sharedRaw = ").append(safeShared).append(";\n");
        js.append("        var sharedObj = (sharedRaw && sharedRaw.length > 2) ? JSON.parse(sharedRaw) : {};\n");
        js.append("        var nativeLastSkinId = ").append(safeNativeLastSkin).append(";\n");
        js.append("        var nativePresetsRaw = ").append(safeNativePresets).append(";\n");
        js.append("        var nativePresetsTs = ").append(nativePresetsTs).append(";\n");
        js.append("        var localPresets = localStorage.getItem('proscan_theme_presets_v1') || '';\n");
        js.append("        var localPresetsTs = parseInt(localStorage.getItem('proscan_presets_ts_v1') || '0', 10) || 0;\n");
        js.append("        var sharedPresetsRaw = (nativePresetsRaw && nativePresetsRaw.length > 2 && nativePresetsRaw !== '{}') ? nativePresetsRaw : (sharedObj['proscan_theme_presets_v1'] || '');\n");
        js.append("        var sharedPresetsTs = Math.max(nativePresetsTs || 0, parseInt(sharedObj['proscan_presets_ts_v1'] || '0', 10) || 0);\n");
        js.append("        var localTs = parseInt(localStorage.getItem('proscan_last_look_ts_v1') || '0', 10) || 0;\n");
        js.append("        var sharedTs = parseInt(sharedObj['proscan_last_look_ts_v1'] || '0', 10) || 0;\n");
        js.append("        if (forceBackupRestore) {\n");
        js.append("          Object.keys(sharedObj).forEach(function(k){ localStorage.setItem(k, sharedObj[k]); });\n");
        js.append("          if (sharedPresetsRaw && sharedPresetsRaw !== '{}') {\n");
        js.append("            localStorage.setItem('proscan_theme_presets_v1', sharedPresetsRaw);\n");
        js.append("            localStorage.setItem('proscan_presets_ts_v1', String(sharedPresetsTs || Date.now()));\n");
        js.append("          }\n");
        js.append("        } else {\n");
        js.append("          if ((!localPresets || localPresets === '{}') && sharedPresetsRaw && sharedPresetsRaw !== '{}') {\n");
        js.append("            Object.keys(sharedObj).forEach(function(k){ localStorage.setItem(k, sharedObj[k]); });\n");
        js.append("            localStorage.setItem('proscan_theme_presets_v1', sharedPresetsRaw);\n");
        js.append("            localStorage.setItem('proscan_presets_ts_v1', String(sharedPresetsTs || Date.now()));\n");
        js.append("          } else if (sharedPresetsRaw && sharedPresetsRaw !== '{}' && (sharedPresetsTs >= localPresetsTs || (sharedPresetsTs === 0 && sharedTs > localTs))) {\n");
        js.append("            localStorage.setItem('proscan_theme_presets_v1', sharedPresetsRaw);\n");
        js.append("            if (sharedPresetsTs > 0) localStorage.setItem('proscan_presets_ts_v1', String(sharedPresetsTs));\n");
        js.append("          } else if (localPresets && localPresets !== '{}' && localPresetsTs > sharedPresetsTs) {\n");
        js.append("            if (window.AndroidApp && window.AndroidApp.saveNativePresets) window.AndroidApp.saveNativePresets(localPresets, localPresetsTs);\n");
        js.append("          }\n");
        js.append("        }\n");
        js.append("        if (forceBackupRestore && window.AndroidApp && window.AndroidApp.clearPendingBackupRestore) window.AndroidApp.clearPendingBackupRestore();\n");
        js.append("        var chosenLookRaw = null;\n");
        js.append("        if ((forceBackupRestore || sharedTs > localTs) && sharedObj['proscan_last_look_v1']) {\n");
        js.append("          chosenLookRaw = sharedObj['proscan_last_look_v1'];\n");
        js.append("          localStorage.setItem('proscan_last_look_v1', chosenLookRaw);\n");
        js.append("          if (sharedTs > 0) localStorage.setItem('proscan_last_look_ts_v1', String(sharedTs));\n");
        js.append("        } else if (localStorage.getItem('proscan_last_look_v1')) {\n");
        js.append("          chosenLookRaw = localStorage.getItem('proscan_last_look_v1');\n");
        js.append("        } else if (sharedObj['proscan_last_look_v1']) {\n");
        js.append("          chosenLookRaw = sharedObj['proscan_last_look_v1'];\n");
        js.append("          localStorage.setItem('proscan_last_look_v1', chosenLookRaw);\n");
        js.append("        }\n");
        js.append("        var snapObj = null;\n");
        js.append("        if (chosenLookRaw) { try { snapObj = JSON.parse(chosenLookRaw); } catch(e) {} }\n");
        js.append("        if (snapObj && typeof applyThemeSnapshot === 'function') {\n");
        js.append("          var fsFlag = (localStorage.getItem('proscan_fullscreen_skin_v1') || sharedObj['proscan_fullscreen_skin_v1']) === 'true';\n");
        js.append("          if (!forceBackupRestore && nativeLastSkinId && skins.some(function(s){ return s.id === nativeLastSkinId; })) {\n");
        js.append("            snapObj.skinId = nativeLastSkinId;\n");
        js.append("          } else if (snapObj.skinId && snapObj.skinId.indexOf('fs-') !== 0 && fsFlag && skins.some(function(s){ return s.id === 'fs-' + snapObj.skinId; })) {\n");
        js.append("            snapObj.skinId = 'fs-' + snapObj.skinId;\n");
        js.append("          }\n");
        js.append("          __restoredTargetSkinIdx = skins.findIndex(function(s){ return s.id === snapObj.skinId; });\n");
        js.append("          applyThemeSnapshot(snapObj);\n");
        js.append("        } else {\n");
        js.append("          var migSkinId = localStorage.getItem('proscan_active_skin_id_v1') || sharedObj['proscan_active_skin_id_v1'] || '';\n");
        js.append("          var migFs = (localStorage.getItem('proscan_fullscreen_skin_v1') || sharedObj['proscan_fullscreen_skin_v1']) === 'true';\n");
        js.append("          var fullSid = (!forceBackupRestore && nativeLastSkinId) ? nativeLastSkinId : (migSkinId ? (migFs ? ('fs-' + migSkinId) : migSkinId) : '');\n");
        js.append("          var foundIdx = fullSid ? skins.findIndex(function(s){ return s.id === fullSid; }) : -1;\n");
        js.append("          if (foundIdx !== -1) { __restoredTargetSkinIdx = foundIdx; window.applySkin(foundIdx); }\n");
        js.append("          else { __restoredTargetSkinIdx = parseInt(localStorage.getItem('proscan_skin_index')||'0',10)||0; window.applySkin(__restoredTargetSkinIdx); }\n");
        js.append("        }\n");
        js.append("        var initMeter = ").append(meterPref).append(";\n");
        js.append("        if (initMeter >= 0 && typeof window.__applySigMeterStyle === 'function') window.__applySigMeterStyle(initMeter, false);\n");
        js.append("        var initLite = ").append(litePref).append(";\n");
        js.append("        if (initLite >= 0 && typeof window.__applyScannerLiteMode === 'function') window.__applyScannerLiteMode(initLite === 1, false);\n");
        js.append("        var initDspMode = ").append(dspModePref).append(";\n");
        js.append("        if (initDspMode >= 0 && typeof window.__applyScannerDspState === 'function') window.__applyScannerDspState(initDspMode, false);\n");
        js.append("        var initVoice = ").append(voicePref).append(";\n");
        js.append("        if (typeof window.__setVoiceReadoutState === 'function') window.__setVoiceReadoutState(initVoice, false, false);\n");
        if (isTv) {
            js.append("        if (typeof stopBadContactGlitches === 'function') stopBadContactGlitches();\n");
            js.append("        if (typeof displayTextures !== 'undefined' && typeof applyDisplayFont === 'function') {\n");
            js.append("          var cleanTexIdx = displayTextures.findIndex(function(t){ return t.id === 'clean'; });\n");
            js.append("          if (cleanTexIdx !== -1) applyDisplayFont(cleanTexIdx, false);\n");
            js.append("        }\n");
            js.append("        if (typeof logTransitions !== 'undefined' && typeof applyLogFx === 'function') {\n");
            js.append("          var fxOffIdx = logTransitions.findIndex(function(t){ return t.id === 'fx-none'; });\n");
            js.append("          if (fxOffIdx !== -1) applyLogFx(fxOffIdx);\n");
            js.append("        }\n");
            js.append("        if (!localStorage.getItem('proscan_tv_defaults_v1')) {\n");
            js.append("          localStorage.setItem('proscan_tv_defaults_v1', '1');\n");
            js.append("          if (typeof skins !== 'undefined') {\n");
            js.append("            var tvSkinIdx = skins.findIndex(function(s){ return s.id === 'fs-gunmetal-ice'; });\n");
            js.append("            if (tvSkinIdx !== -1) { __restoredTargetSkinIdx = tvSkinIdx; window.applySkin(tvSkinIdx); }\n");
            js.append("          }\n");
            js.append("          if (typeof displays !== 'undefined' && typeof applyDisplay === 'function') {\n");
            js.append("            var tvDispIdx = displays.findIndex(function(d){ return d.id === 'disp-oled-brt'; });\n");
            js.append("            if (tvDispIdx !== -1) applyDisplay(tvDispIdx);\n");
            js.append("          }\n");
            js.append("          if (typeof backgrounds !== 'undefined' && typeof applyBg === 'function') {\n");
            js.append("            var tvBgIdx = backgrounds.findIndex(function(b){ return b.id === 'bg-pitch'; });\n");
            js.append("            if (tvBgIdx !== -1) applyBg(tvBgIdx);\n");
            js.append("          }\n");
            js.append("          if (typeof logTextColors !== 'undefined' && typeof applyLogTxtColor === 'function') {\n");
            js.append("            var tvLogIdx = logTextColors.findIndex(function(c){ return c.id === 'ltxt-auto'; });\n");
            js.append("            if (tvLogIdx !== -1) applyLogTxtColor(tvLogIdx, false);\n");
            js.append("          }\n");
            js.append("          if (typeof window.__applyScannerLiteMode === 'function') window.__applyScannerLiteMode(true, true);\n");
            js.append("          if (window.AndroidApp && window.AndroidApp.setLastSkinPref) window.AndroidApp.setLastSkinPref('fs-gunmetal-ice');\n");
            js.append("          if (typeof captureCurrentThemeSnapshot === 'function') {\n");
            js.append("            try {\n");
            js.append("              localStorage.setItem('proscan_last_look_v1', JSON.stringify(captureCurrentThemeSnapshot()));\n");
            js.append("              localStorage.setItem('proscan_last_look_ts_v1', String(Date.now()));\n");
            js.append("            } catch(e) {}\n");
            js.append("          }\n");
            js.append("        }\n");
        }
        js.append("      } catch(e) {}\n");
        js.append("      window.__restoringLastLook = false;\n");
        js.append("      if (__restoredTargetSkinIdx >= 0 && !window.__postLoadSkinGuard) {\n");
        js.append("        window.__postLoadSkinGuard = true;\n");
        js.append("        window.addEventListener('load', function() {\n");
        js.append("          setTimeout(function() {\n");
        js.append("            try {\n");
        js.append("              window.__restoringLastLook = true;\n");
        js.append("              window.applySkin(__restoredTargetSkinIdx);\n");
        js.append("              window.__restoringLastLook = false;\n");
        js.append("            } catch(e) {}\n");
        js.append("          }, 60);\n");
        js.append("        });\n");
        js.append("      }\n");
        js.append("      window.__syncThemeInMem();\n");
        js.append("    }\n");
        js.append("  } catch (e) {}\n");
        js.append("})();");

        webView.evaluateJavascript(js.toString(), null);
        if (isTelevisionDevice()) {
            mainHandler.postDelayed(() -> dispatchJsRemoteKey("init"), 650L);
        }
    }

    private String normalizeUrl(String raw) {
        if (raw == null) return "";
        String u = raw.trim();
        if (u.isEmpty()) return "";
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://" + u;
        return u;
    }

    private String resolveActiveSkinBaseId() {
        String sid = prefs != null ? prefs.getString("last_skin_id", "") : "";
        if (sid == null || sid.trim().isEmpty()) {
            try {
                String sharedRaw = prefs != null ? prefs.getString("shared_web_storage", "{}") : "{}";
                JSONObject shared = new JSONObject(sharedRaw);
                String llRaw = shared.optString("proscan_last_look_v1", "");
                if (!llRaw.isEmpty()) {
                    JSONObject ll = new JSONObject(llRaw);
                    sid = ll.optString("skin", "");
                }
            } catch (Exception ignored) {}
        }
        if (sid == null) sid = "";
        sid = sid.trim().toLowerCase(Locale.US);
        if (sid.startsWith("fs-")) sid = sid.substring(3);
        return sid;
    }

    /**
     * Returns [0:panelTop, 1:panelBot, 2:panelBorder, 3:btnTop, 4:btnBot, 5:btnBorder,
     *          6:titleColor, 7:subColor, 8:accentColor, 9:inputBg, 10:rippleColor]
     */
    private int[] getActiveSkinPalette(String baseId) {
        if ("pure-black".equals(baseId)) {
            return new int[]{
                    Color.parseColor("#08090C"), Color.parseColor("#000000"), Color.parseColor("#38FFFFFF"),
                    Color.parseColor("#181B22"), Color.parseColor("#08090C"), Color.parseColor("#38FFFFFF"),
                    Color.parseColor("#F1F5F9"), Color.parseColor("#94A3B8"), Color.parseColor("#38BDF8"),
                    Color.parseColor("#0C0E13"), Color.parseColor("#3338BDF8")
            };
        } else if ("shiny-black".equals(baseId)) {
            return new int[]{
                    Color.parseColor("#181C24"), Color.parseColor("#020305"), Color.parseColor("#66FFFFFF"),
                    Color.parseColor("#262B36"), Color.parseColor("#0B0D12"), Color.parseColor("#59FFFFFF"),
                    Color.parseColor("#FFFFFF"), Color.parseColor("#CBD5E1"), Color.parseColor("#38BDF8"),
                    Color.parseColor("#0E1117"), Color.parseColor("#4038BDF8")
            };
        } else if ("matte-black".equals(baseId)) {
            return new int[]{
                    Color.parseColor("#111318"), Color.parseColor("#07080A"), Color.parseColor("#2BFFFFFF"),
                    Color.parseColor("#1E2128"), Color.parseColor("#121418"), Color.parseColor("#2BFFFFFF"),
                    Color.parseColor("#E2E8F0"), Color.parseColor("#94A3B8"), Color.parseColor("#38BDF8"),
                    Color.parseColor("#0D0F13"), Color.parseColor("#3338BDF8")
            };
        } else if ("gunmetal-ice".equals(baseId)) {
            return new int[]{
                    Color.parseColor("#111827"), Color.parseColor("#030712"), Color.parseColor("#8038BDF8"),
                    Color.parseColor("#1E293B"), Color.parseColor("#0F172A"), Color.parseColor("#6638BDF8"),
                    Color.parseColor("#E0F2FE"), Color.parseColor("#93C5FD"), Color.parseColor("#38BDF8"),
                    Color.parseColor("#0B1220"), Color.parseColor("#4038BDF8")
            };
        } else if ("tron".equals(baseId)) {
            return new int[]{
                    Color.parseColor("#0B2A32"), Color.parseColor("#030C0F"), Color.parseColor("#FF00FFFF"),
                    Color.parseColor("#103C47"), Color.parseColor("#061A20"), Color.parseColor("#B300FFFF"),
                    Color.parseColor("#E0FFFF"), Color.parseColor("#67E8F9"), Color.parseColor("#00FFFF"),
                    Color.parseColor("#041418"), Color.parseColor("#4000FFFF")
            };
        } else if ("neongreen".equals(baseId)) {
            return new int[]{
                    Color.parseColor("#102E0C"), Color.parseColor("#040B03"), Color.parseColor("#FF39FF14"),
                    Color.parseColor("#184212"), Color.parseColor("#0A1F07"), Color.parseColor("#B339FF14"),
                    Color.parseColor("#DCFFCE"), Color.parseColor("#86EFAC"), Color.parseColor("#39FF14"),
                    Color.parseColor("#061404"), Color.parseColor("#4039FF14")
            };
        } else if ("amber".equals(baseId)) {
            return new int[]{
                    Color.parseColor("#2E2005"), Color.parseColor("#0C0801"), Color.parseColor("#FFFFB000"),
                    Color.parseColor("#422F08"), Color.parseColor("#1D1403"), Color.parseColor("#B3FFB000"),
                    Color.parseColor("#FEF3C7"), Color.parseColor("#FCD34D"), Color.parseColor("#FFB000"),
                    Color.parseColor("#160F02"), Color.parseColor("#40FFB000")
            };
        } else if ("whiteline".equals(baseId)) {
            return new int[]{
                    Color.parseColor("#202328"), Color.parseColor("#090A0C"), Color.parseColor("#B3FFFFFF"),
                    Color.parseColor("#2E3238"), Color.parseColor("#14161A"), Color.parseColor("#99FFFFFF"),
                    Color.parseColor("#FFFFFF"), Color.parseColor("#CBD5E1"), Color.parseColor("#38BDF8"),
                    Color.parseColor("#101216"), Color.parseColor("#38FFFFFF")
            };
        } else if ("red".equals(baseId)) {
            return new int[]{
                    Color.parseColor("#2B0D11"), Color.parseColor("#110406"), Color.parseColor("#99EF4444"),
                    Color.parseColor("#3F141A"), Color.parseColor("#1E080B"), Color.parseColor("#80EF4444"),
                    Color.parseColor("#FEE2E2"), Color.parseColor("#FCA5A5"), Color.parseColor("#F87171"),
                    Color.parseColor("#190609"), Color.parseColor("#40EF4444")
            };
        } else if ("blue".equals(baseId) || "nokia".equals(baseId)) {
            return new int[]{
                    Color.parseColor("#102040"), Color.parseColor("#060D1D"), Color.parseColor("#8060A5FA"),
                    Color.parseColor("#182E59"), Color.parseColor("#0D1B36"), Color.parseColor("#6660A5FA"),
                    Color.parseColor("#EFF6FF"), Color.parseColor("#93C5FD"), Color.parseColor("#60A5FA"),
                    Color.parseColor("#09142A"), Color.parseColor("#4060A5FA")
            };
        } else if ("armycamo".equals(baseId) || "milspec".equals(baseId) || "green".equals(baseId)) {
            return new int[]{
                    Color.parseColor("#1B2618"), Color.parseColor("#0B1109"), Color.parseColor("#8084CC16"),
                    Color.parseColor("#273723"), Color.parseColor("#141E12"), Color.parseColor("#6684CC16"),
                    Color.parseColor("#ECFCCB"), Color.parseColor("#BEF264"), Color.parseColor("#84CC16"),
                    Color.parseColor("#10180E"), Color.parseColor("#4084CC16")
            };
        } else if ("desertcamo".equals(baseId) || "wood".equals(baseId) || "copper".equals(baseId)) {
            return new int[]{
                    Color.parseColor("#2B2015"), Color.parseColor("#120D08"), Color.parseColor("#80F59E0B"),
                    Color.parseColor("#3E2E1E"), Color.parseColor("#20170F"), Color.parseColor("#66F59E0B"),
                    Color.parseColor("#FEF3C7"), Color.parseColor("#FCD34D"), Color.parseColor("#F59E0B"),
                    Color.parseColor("#1A130C"), Color.parseColor("#40F59E0B")
            };
        } else if ("yellow".equals(baseId) || "neublackyellow".equals(baseId)) {
            return new int[]{
                    Color.parseColor("#1C1A10"), Color.parseColor("#09090B"), Color.parseColor("#99FACC15"),
                    Color.parseColor("#2A2616"), Color.parseColor("#14130D"), Color.parseColor("#80FACC15"),
                    Color.parseColor("#FEF9C3"), Color.parseColor("#FDE047"), Color.parseColor("#FACC15"),
                    Color.parseColor("#11100A"), Color.parseColor("#40FACC15")
            };
        }
        return new int[]{
                Color.parseColor("#161A22"), Color.parseColor("#080A0E"), Color.parseColor("#4D94A3B8"),
                Color.parseColor("#222834"), Color.parseColor("#11151C"), Color.parseColor("#4594A3B8"),
                Color.parseColor("#F1F5F9"), Color.parseColor("#94A3B8"), Color.parseColor("#38BDF8"),
                Color.parseColor("#0D1016"), Color.parseColor("#3338BDF8")
        };
    }

    private LinearLayout createThemedTile(Activity ctx, String title, String subtitle, int[] pal, View.OnClickListener onClick) {
        float d = ctx.getResources().getDisplayMetrics().density;
        LinearLayout tile = new LinearLayout(ctx);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_VERTICAL);
        int padH = (int) (11 * d);
        int padV = (int) (11 * d);
        tile.setPadding(padH, padV, padH, padV);
        tile.setMinimumHeight((int) (60 * d));
        tile.setClickable(true);
        tile.setFocusable(true);

        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{pal[3], pal[4]});
        bg.setCornerRadius(10 * d);
        bg.setStroke((int) Math.max(1, 1.2f * d), pal[5]);
        if (Build.VERSION.SDK_INT >= 21) {
            tile.setBackground(new RippleDrawable(ColorStateList.valueOf(pal[10]), bg, null));
            tile.setElevation(2 * d);
        } else {
            tile.setBackground(bg);
        }

        TextView tvTitle = new TextView(ctx);
        tvTitle.setText(title);
        tvTitle.setTextColor(pal[6]);
        tvTitle.setTextSize(11.5f);
        tvTitle.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        if (Build.VERSION.SDK_INT >= 21) tvTitle.setLetterSpacing(0.04f);
        tvTitle.setSingleLine(true);
        tile.addView(tvTitle);

        TextView tvSub = new TextView(ctx);
        tvSub.setText(subtitle);
        tvSub.setTextColor(pal[7]);
        tvSub.setTextSize(9.5f);
        tvSub.setTypeface(Typeface.SANS_SERIF, Typeface.NORMAL);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = (int) (3 * d);
        tile.addView(tvSub, subLp);

        tile.setOnClickListener(onClick);
        return tile;
    }

    private Button createThemedActionButton(Activity ctx, String label, int bgTop, int bgBot, int borderColor, int textColor, int rippleColor) {
        float d = ctx.getResources().getDisplayMetrics().density;
        Button b = new Button(ctx);
        b.setText(label);
        b.setAllCaps(true);
        b.setTextColor(textColor);
        b.setTextSize(11.5f);
        b.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        if (Build.VERSION.SDK_INT >= 21) b.setLetterSpacing(0.06f);
        b.setMinimumHeight((int) (42 * d));
        b.setMinHeight((int) (42 * d));
        b.setPadding((int) (10 * d), (int) (8 * d), (int) (10 * d), (int) (8 * d));
        GradientDrawable gd = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{bgTop, bgBot});
        gd.setCornerRadius(9 * d);
        gd.setStroke((int) Math.max(1, 1.2f * d), borderColor);
        if (Build.VERSION.SDK_INT >= 21) {
            b.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), gd, null));
            b.setStateListAnimator(null);
        } else {
            b.setBackground(gd);
        }
        return b;
    }

    private Button createThemedActionButton(String label, int bgTop, int bgBot, int borderColor, int textColor, int rippleColor) {
        return createThemedActionButton(this, label, bgTop, bgBot, borderColor, textColor, rippleColor);
    }

    private Dialog createThemedModalDialog(Activity ctx, LinearLayout contentCard, boolean cancelable) {
        float d = ctx.getResources().getDisplayMetrics().density;
        Dialog dialog = new Dialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(cancelable);
        dialog.setCanceledOnTouchOutside(cancelable);

        ScrollView sv = new ScrollView(ctx);
        sv.setFillViewport(false);
        sv.addView(contentCard);
        dialog.setContentView(sv);

        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            win.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = win.getAttributes();
            lp.dimAmount = 0.74f;
            int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
            lp.width = Math.min((int) (screenW * 0.92f), (int) (420 * d));
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            win.setAttributes(lp);
        }
        return dialog;
    }

    private Dialog createThemedModalDialog(LinearLayout contentCard, boolean cancelable) {
        return createThemedModalDialog(this, contentCard, cancelable);
    }

    private LinearLayout createThemedCardShell(Activity ctx, String headerTitle, String badgeText, int[] pal) {
        float d = ctx.getResources().getDisplayMetrics().density;
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (14 * d);
        card.setPadding(pad, pad, pad, pad);

        GradientDrawable cardBg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{pal[0], pal[1]});
        cardBg.setCornerRadius(16 * d);
        cardBg.setStroke((int) Math.max(2, 1.5f * d), pal[2]);
        card.setBackground(cardBg);

        LinearLayout headerRow = new LinearLayout(ctx);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView hTitle = new TextView(ctx);
        hTitle.setText(headerTitle);
        hTitle.setTextColor(pal[8]);
        hTitle.setTextSize(12.5f);
        hTitle.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        if (Build.VERSION.SDK_INT >= 21) hTitle.setLetterSpacing(0.08f);
        headerRow.addView(hTitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        if (badgeText != null && !badgeText.isEmpty()) {
            TextView badge = new TextView(ctx);
            badge.setText(badgeText.toUpperCase(Locale.US));
            badge.setTextColor(pal[7]);
            badge.setTextSize(9f);
            badge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            badge.setPadding((int) (7 * d), (int) (3 * d), (int) (7 * d), (int) (3 * d));
            GradientDrawable bdg = new GradientDrawable();
            bdg.setColor(pal[9]);
            bdg.setCornerRadius(6 * d);
            bdg.setStroke((int) Math.max(1, 1 * d), pal[5]);
            badge.setBackground(bdg);
            headerRow.addView(badge);
        }
        card.addView(headerRow);

        View divider = new View(ctx);
        divider.setBackgroundColor(pal[5]);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) Math.max(1, 1 * d));
        divLp.topMargin = (int) (10 * d);
        divLp.bottomMargin = (int) (12 * d);
        card.addView(divider, divLp);

        return card;
    }

    private LinearLayout createThemedCardShell(String headerTitle, String badgeText, int[] pal) {
        return createThemedCardShell(this, headerTitle, badgeText, pal);
    }

    private void showPresetsBackupMenu() {
        showPresetsBackupMenuOn(this);
    }

    private static final String[] FAST_BANK_ORDER = new String[]{"1","2","3","4","5","6","7","8","9","0"};

    private JSONObject getDefaultBankProfilesState() {
        JSONObject root = new JSONObject();
        try {
            JSONArray arr = new JSONArray();
            arr.put(makeBankProfileObj("listening", "LISTENING", new String[]{"1","2","4","5","8","9","0"}));
            arr.put(makeBankProfileObj("away", "AWAY / REC", new String[]{"6","7","8","9","0"}));
            arr.put(makeBankProfileObj("all", "ALL BANKS", new String[]{"1","2","3","4","5","6","7","8","9","0"}));
            arr.put(makeBankProfileObj("airband", "AIRBAND", new String[]{"1"}));
            root.put("profiles", arr);
            JSONArray qp = new JSONArray();
            qp.put("listening");
            qp.put("away");
            root.put("quickPair", qp);
        } catch (Exception ignored) {}
        return root;
    }

    private JSONObject makeBankProfileObj(String id, String name, String[] banks) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("name", name);
            JSONArray ba = new JSONArray();
            for (String b : banks) ba.put(b);
            o.put("banks", ba);
        } catch (Exception ignored) {}
        return o;
    }

    private JSONObject loadBankProfilesState() {
        try {
            String raw = (prefs != null) ? prefs.getString("bank_profiles_json", "") : "";
            if (raw != null && !raw.trim().isEmpty()) {
                JSONObject jo = new JSONObject(raw);
                JSONArray ps = jo.optJSONArray("profiles");
                if (ps != null && ps.length() > 0) return jo;
            }
        } catch (Exception ignored) {}
        return getDefaultBankProfilesState();
    }

    private void saveBankProfilesState(JSONObject state) {
        if (state == null) return;
        String js = state.toString();
        if (prefs != null) {
            prefs.edit().putString("bank_profiles_json", js).apply();
            saveBackupJsonToDownloads(prefs.getString("shared_web_storage", "{}"), false);
        }
        syncBankProfilesToWebView(js);
    }

    private void syncBankProfilesToWebView(final String jsonStr) {
        final WebView wv = (webView != null) ? webView : sMainWebViewRef;
        if (wv == null || jsonStr == null) return;
        final String qJson = JSONObject.quote(jsonStr);
        mainHandler.post(() -> {
            try {
                wv.evaluateJavascript(
                        "try{localStorage.setItem('proscan_bank_profiles_v1'," + qJson + ");if(window.__setBankProfilesState)window.__setBankProfilesState(" + qJson + ");}catch(e){}",
                        null
                );
            } catch (Exception ignored) {}
        });
    }

    private void applyBankProfileInWebView(final Activity host, final String banksCsv, final String profileName) {
        final WebView wv = (webView != null) ? webView : sMainWebViewRef;
        if (wv == null) {
            Toast.makeText(host != null ? host : this, "Scanner not connected yet", Toast.LENGTH_SHORT).show();
            return;
        }
        final String qBanks = JSONObject.quote(banksCsv);
        final String qName = JSONObject.quote(profileName != null ? profileName : "");
        mainHandler.post(() -> {
            try {
                wv.evaluateJavascript(
                        "try{if(window.__applyBankProfile)window.__applyBankProfile(" + qBanks + ".split(',')," + qName + ");}catch(e){}",
                        null
                );
            } catch (Exception ignored) {}
        });
        Toast.makeText(host != null ? host : this, "Applying " + profileName + " (" + banksCsv + ")", Toast.LENGTH_SHORT).show();
    }

    private void flipQuickBankProfileInWebView(final Activity host) {
        final WebView wv = (webView != null) ? webView : sMainWebViewRef;
        if (wv == null) {
            Toast.makeText(host != null ? host : this, "Scanner not connected yet", Toast.LENGTH_SHORT).show();
            return;
        }
        syncBankProfilesToWebView(loadBankProfilesState().toString());
        mainHandler.post(() -> {
            try {
                wv.evaluateJavascript("try{if(window.__flipQuickBankProfile)window.__flipQuickBankProfile();}catch(e){}", null);
            } catch (Exception ignored) {}
        });
        Toast.makeText(host != null ? host : this, "Flipping Quick Bank Profile...", Toast.LENGTH_SHORT).show();
    }

    private Map<String, String> resolveBankShortLabels() {
        final Map<String, String> labels = new HashMap<>();
        labels.put("1", "AIR"); labels.put("2", "POOR"); labels.put("3", "HAM");
        labels.put("4", "MAR"); labels.put("5", "CLR"); labels.put("6", "SU");
        labels.put("7", "DMR"); labels.put("8", "PMR"); labels.put("9", "MISC"); labels.put("0", "REC");
        try {
            JSONObject bn = new JSONObject(cachedBankNamesJson != null ? cachedBankNamesJson : "{}");
            for (String bk : FAST_BANK_ORDER) {
                String raw = bn.optString(bk, "").trim().toUpperCase(Locale.ROOT);
                if (!raw.isEmpty()) {
                    if (raw.startsWith("POOR")) labels.put(bk, "POOR");
                    else if (raw.startsWith("MARINE")) labels.put(bk, "MAR");
                    else if (raw.startsWith("RECORD")) labels.put(bk, "REC");
                    else if (raw.startsWith("CLEAR")) labels.put(bk, "CLR");
                    else labels.put(bk, raw.length() > 5 ? raw.substring(0, 5) : raw);
                }
            }
        } catch (Exception ignored) {}
        return labels;
    }

    private void showBankProfilesDialogOn(final Activity host) {
        final String skinBase = resolveActiveSkinBaseId();
        final int[] pal = getActiveSkinPalette(skinBase);
        final float d = host.getResources().getDisplayMetrics().density;
        final int gap = (int) (7 * d);

        final JSONObject state = loadBankProfilesState();
        final JSONArray profiles = state.optJSONArray("profiles");
        final java.util.Set<String> quickSet = new java.util.HashSet<>();
        JSONArray qpArr = state.optJSONArray("quickPair");
        if (qpArr != null) {
            for (int i = 0; i < qpArr.length(); i++) quickSet.add(qpArr.optString(i, ""));
        }

        LinearLayout card = createThemedCardShell(host, "SMART BANK PROFILES", "READS LIVE LCD", pal);
        final Dialog dialog = createThemedModalDialog(host, card, true);

        TextView hint = new TextView(host);
        hint.setText("Tap a profile to sync live scanner banks. Hold SCAN on keypad to flip your 2 SCAN FLIP profiles.");
        hint.setTextColor(pal[7]);
        hint.setTextSize(10.5f);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hintLp.bottomMargin = (int) (8 * d);
        card.addView(hint, hintLp);

        ScrollView scroll = new ScrollView(host);
        LinearLayout listBox = new LinearLayout(host);
        listBox.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listBox);

        if (profiles != null) {
            for (int i = 0; i < profiles.length(); i++) {
                final JSONObject prof = profiles.optJSONObject(i);
                if (prof == null) continue;
                final String pId = prof.optString("id", "p_" + i);
                final String pName = prof.optString("name", "PROFILE");
                final JSONArray bArr = prof.optJSONArray("banks");
                StringBuilder bCsv = new StringBuilder();
                StringBuilder bSpaced = new StringBuilder();
                if (bArr != null) {
                    for (int j = 0; j < bArr.length(); j++) {
                        String bk = bArr.optString(j, "").trim();
                        if (bk.isEmpty()) continue;
                        if (bCsv.length() > 0) { bCsv.append(","); bSpaced.append(" "); }
                        bCsv.append(bk);
                        bSpaced.append(bk);
                    }
                }
                final String finalCsv = bCsv.toString();
                final boolean isQuick = quickSet.contains(pId);

                LinearLayout row = new LinearLayout(host);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding((int) (10 * d), (int) (8 * d), (int) (8 * d), (int) (8 * d));
                GradientDrawable rbg = new GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM, new int[]{pal[3], pal[4]});
                rbg.setCornerRadius(9 * d);
                rbg.setStroke((int) Math.max(1, (isQuick ? 1.4f : 1.0f) * d), isQuick ? pal[8] : pal[5]);
                row.setBackground(rbg);

                LinearLayout infoCol = new LinearLayout(host);
                infoCol.setOrientation(LinearLayout.VERTICAL);
                infoCol.setClickable(true);
                infoCol.setFocusable(true);
                infoCol.setOnClickListener(v -> {
                    dialog.dismiss();
                    applyBankProfileInWebView(host, finalCsv, pName);
                });

                TextView tvName = new TextView(host);
                tvName.setText(isQuick ? (pName + "  [SCAN]") : pName);
                tvName.setTextColor(isQuick ? pal[8] : pal[6]);
                tvName.setTextSize(12f);
                tvName.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                infoCol.addView(tvName);

                TextView tvBanks = new TextView(host);
                tvBanks.setText("Banks: " + bSpaced.toString());
                tvBanks.setTextColor(pal[7]);
                tvBanks.setTextSize(10.5f);
                tvBanks.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
                infoCol.addView(tvBanks);

                LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                row.addView(infoCol, infoLp);

                Button editBtn = createThemedActionButton(host, "EDIT", pal[3], pal[4], pal[5], pal[7], pal[10]);
                editBtn.setPadding((int) (10 * d), (int) (6 * d), (int) (10 * d), (int) (6 * d));
                editBtn.setMinimumWidth(0);
                editBtn.setMinWidth(0);
                editBtn.setMinimumHeight(0);
                editBtn.setMinHeight(0);
                editBtn.setTextSize(10f);
                editBtn.setOnClickListener(v -> {
                    dialog.dismiss();
                    showEditBankProfileDialogOn(host, pId);
                });
                LinearLayout.LayoutParams edLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                edLp.leftMargin = (int) (8 * d);
                row.addView(editBtn, edLp);

                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                rowLp.bottomMargin = gap;
                listBox.addView(row, rowLp);
            }
        }

        int maxScrollH = (int) (host.getResources().getDisplayMetrics().heightPixels * 0.44f);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        if (profiles != null && profiles.length() > 4) scrollLp.height = maxScrollH;
        card.addView(scroll, scrollLp);

        LinearLayout footer = new LinearLayout(host);
        footer.setOrientation(LinearLayout.HORIZONTAL);

        Button addBtn = createThemedActionButton(host, "+ NEW PROFILE", pal[3], pal[4], pal[8], pal[8], pal[10]);
        addBtn.setOnClickListener(v -> {
            dialog.dismiss();
            showEditBankProfileDialogOn(host, null);
        });
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f);
        addLp.rightMargin = gap / 2;
        footer.addView(addBtn, addLp);

        Button closeBtn = createThemedActionButton(host, "CLOSE", pal[3], pal[4], pal[5], pal[7], pal[10]);
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams clsLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f);
        clsLp.leftMargin = gap / 2;
        footer.addView(closeBtn, clsLp);

        LinearLayout.LayoutParams footLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        footLp.topMargin = (int) (4 * d);
        card.addView(footer, footLp);

        dialog.show();
    }

    private void showEditBankProfileDialogOn(final Activity host, final String editProfileId) {
        final String skinBase = resolveActiveSkinBaseId();
        final int[] pal = getActiveSkinPalette(skinBase);
        final float d = host.getResources().getDisplayMetrics().density;
        final int gap = (int) (6 * d);

        final JSONObject state = loadBankProfilesState();
        final JSONArray profiles = state.optJSONArray("profiles") != null ? state.optJSONArray("profiles") : new JSONArray();
        JSONObject existing = null;
        int existingIdx = -1;
        if (editProfileId != null) {
            for (int i = 0; i < profiles.length(); i++) {
                JSONObject p = profiles.optJSONObject(i);
                if (p != null && editProfileId.equals(p.optString("id"))) {
                    existing = p;
                    existingIdx = i;
                    break;
                }
            }
        }
        final boolean isNew = (existing == null);
        final String targetId = isNew ? ("p_" + System.currentTimeMillis()) : editProfileId;
        final int finalExistingIdx = existingIdx;

        LinearLayout card = createThemedCardShell(host, isNew ? "NEW BANK PROFILE" : "EDIT BANK PROFILE", "SELECT BANKS", pal);
        final Dialog dialog = createThemedModalDialog(host, card, true);

        final EditText nameInput = new EditText(host);
        nameInput.setHint("Profile name (e.g. NIGHT / LOCAL)");
        nameInput.setText(isNew ? "" : existing.optString("name", ""));
        nameInput.setTextColor(pal[6]);
        nameInput.setHintTextColor(pal[7]);
        nameInput.setTextSize(13f);
        nameInput.setSingleLine(true);
        nameInput.setPadding((int) (10 * d), (int) (8 * d), (int) (10 * d), (int) (8 * d));
        GradientDrawable inBg = new GradientDrawable();
        inBg.setColor(pal[9]);
        inBg.setCornerRadius(8 * d);
        inBg.setStroke((int) Math.max(1, d), pal[5]);
        nameInput.setBackground(inBg);
        LinearLayout.LayoutParams inLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        inLp.bottomMargin = (int) (8 * d);
        card.addView(nameInput, inLp);

        final Map<String, String> labels = resolveBankShortLabels();
        final java.util.Set<String> selected = new java.util.HashSet<>();
        if (existing != null && existing.optJSONArray("banks") != null) {
            JSONArray ba = existing.optJSONArray("banks");
            for (int i = 0; i < ba.length(); i++) selected.add(ba.optString(i, "").trim());
        } else {
            selected.add("1"); selected.add("2"); selected.add("4"); selected.add("5");
            selected.add("8"); selected.add("9"); selected.add("0");
        }

        final Runnable[] styleUpdaters = new Runnable[FAST_BANK_ORDER.length];
        for (int rowIdx = 0; rowIdx < 2; rowIdx++) {
            LinearLayout row = new LinearLayout(host);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int col = 0; col < 5; col++) {
                final int idx = rowIdx * 5 + col;
                final String bk = FAST_BANK_ORDER[idx];
                final TextView chip = new TextView(host);
                chip.setGravity(Gravity.CENTER);
                chip.setText(bk + "\n" + labels.get(bk));
                chip.setTextSize(10.5f);
                chip.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                chip.setPadding((int) (4 * d), (int) (8 * d), (int) (4 * d), (int) (8 * d));
                chip.setClickable(true);
                chip.setFocusable(true);
                styleUpdaters[idx] = () -> {
                    boolean on = selected.contains(bk);
                    GradientDrawable bg = new GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            on ? new int[]{pal[10], pal[3]} : new int[]{pal[3], pal[4]}
                    );
                    bg.setCornerRadius(8 * d);
                    bg.setStroke((int) Math.max(1, (on ? 1.8f : 1.0f) * d), on ? pal[8] : pal[5]);
                    chip.setBackground(bg);
                    chip.setTextColor(on ? pal[8] : pal[7]);
                };
                styleUpdaters[idx].run();
                chip.setOnClickListener(v -> {
                    if (selected.contains(bk)) selected.remove(bk);
                    else selected.add(bk);
                    styleUpdaters[idx].run();
                });
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                if (col > 0) clp.leftMargin = gap / 2;
                if (col < 4) clp.rightMargin = gap / 2;
                row.addView(chip, clp);
            }
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = gap;
            card.addView(row, rlp);
        }

        boolean inQuickPair = false;
        JSONArray qpArr = state.optJSONArray("quickPair");
        if (qpArr != null) {
            for (int i = 0; i < qpArr.length(); i++) {
                if (targetId.equals(qpArr.optString(i, ""))) inQuickPair = true;
            }
        }
        final android.widget.CheckBox quickCb = new android.widget.CheckBox(host);
        quickCb.setText("Include in Long-Press SCAN flip pair");
        quickCb.setTextColor(pal[6]);
        quickCb.setTextSize(11f);
        quickCb.setChecked(inQuickPair);
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cbLp.bottomMargin = (int) (6 * d);
        card.addView(quickCb, cbLp);

        final java.util.concurrent.Callable<String[]> saveDraft = () -> {
            java.util.List<String> bks = new java.util.ArrayList<>();
            for (String bk : FAST_BANK_ORDER) {
                if (selected.contains(bk)) bks.add(bk);
            }
            if (bks.isEmpty()) return null;
            String nm = nameInput.getText().toString().trim().toUpperCase(Locale.ROOT);
            if (nm.isEmpty()) {
                StringBuilder nb = new StringBuilder("BANKS ");
                for (String b : bks) nb.append(b);
                nm = nb.toString();
            }
            if (nm.length() > 22) nm = nm.substring(0, 22);
            JSONObject obj = makeBankProfileObj(targetId, nm, bks.toArray(new String[0]));
            if (finalExistingIdx >= 0) profiles.put(finalExistingIdx, obj);
            else profiles.put(obj);
            state.put("profiles", profiles);
            if (quickCb.isChecked()) {
                JSONArray curQp = state.optJSONArray("quickPair");
                String first = (curQp != null && curQp.length() > 0) ? curQp.optString(0, "") : "";
                String second = (curQp != null && curQp.length() > 1) ? curQp.optString(1, "") : "";
                if (!targetId.equals(first) && !targetId.equals(second)) {
                    JSONArray newQp = new JSONArray();
                    if (!first.isEmpty()) newQp.put(first);
                    newQp.put(targetId);
                    state.put("quickPair", newQp);
                }
            }
            saveBankProfilesState(state);
            StringBuilder csv = new StringBuilder();
            for (int i = 0; i < bks.size(); i++) {
                if (i > 0) csv.append(",");
                csv.append(bks.get(i));
            }
            return new String[]{csv.toString(), nm};
        };

        LinearLayout btnRow = new LinearLayout(host);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        Button applyBtn = createThemedActionButton(host, "SAVE & APPLY", pal[3], pal[4], pal[8], pal[8], pal[10]);
        applyBtn.setOnClickListener(v -> {
            String[] res = null;
            try { res = saveDraft.call(); } catch (Exception ignored) {}
            if (res == null) { Toast.makeText(host, "Select at least 1 bank", Toast.LENGTH_SHORT).show(); return; }
            dialog.dismiss();
            applyBankProfileInWebView(host, res[0], res[1]);
        });
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.25f);
        lp1.rightMargin = gap / 2;
        btnRow.addView(applyBtn, lp1);

        Button saveBtn = createThemedActionButton(host, "SAVE", pal[3], pal[4], pal[5], pal[6], pal[10]);
        saveBtn.setOnClickListener(v -> {
            String[] res = null;
            try { res = saveDraft.call(); } catch (Exception ignored) {}
            if (res == null) { Toast.makeText(host, "Select at least 1 bank", Toast.LENGTH_SHORT).show(); return; }
            dialog.dismiss();
            showBankProfilesDialogOn(host);
        });
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f);
        lp2.leftMargin = gap / 2;
        lp2.rightMargin = gap / 2;
        btnRow.addView(saveBtn, lp2);

        if (!isNew && profiles.length() > 1) {
            Button delBtn = createThemedActionButton(host, "DEL", pal[3], pal[4], Color.parseColor("#88EF4444"), Color.parseColor("#FCA5A5"), pal[10]);
            delBtn.setOnClickListener(v -> {
                try {
                    JSONArray next = new JSONArray();
                    for (int i = 0; i < profiles.length(); i++) {
                        JSONObject p = profiles.optJSONObject(i);
                        if (p != null && !targetId.equals(p.optString("id"))) next.put(p);
                    }
                    state.put("profiles", next);
                    JSONArray nqp = new JSONArray();
                    if (qpArr != null) {
                        for (int i = 0; i < qpArr.length(); i++) {
                            String id = qpArr.optString(i, "");
                            if (!targetId.equals(id)) nqp.put(id);
                        }
                    }
                    state.put("quickPair", nqp);
                    saveBankProfilesState(state);
                } catch (Exception ignored) {}
                dialog.dismiss();
                showBankProfilesDialogOn(host);
            });
            LinearLayout.LayoutParams lpDel = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.65f);
            lpDel.leftMargin = gap / 2;
            btnRow.addView(delBtn, lpDel);
        } else {
            Button cancelBtn = createThemedActionButton(host, "BACK", pal[3], pal[4], pal[5], pal[7], pal[10]);
            cancelBtn.setOnClickListener(v -> { dialog.dismiss(); showBankProfilesDialogOn(host); });
            LinearLayout.LayoutParams lpBack = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.7f);
            lpBack.leftMargin = gap / 2;
            btnRow.addView(cancelBtn, lpBack);
        }

        LinearLayout.LayoutParams btnRowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        btnRowLp.topMargin = (int) (4 * d);
        card.addView(btnRow, btnRowLp);

        dialog.show();
    }

    private static int ttsCountryPriority(String country) {
        if (country == null) return 6;
        String c = country.toUpperCase(Locale.ROOT);
        if ("GB".equals(c) || "UK".equals(c)) return 0;
        if ("IE".equals(c)) return 1;
        if ("AU".equals(c)) return 2;
        if ("US".equals(c)) return 3;
        if ("CA".equals(c)) return 4;
        if ("IN".equals(c)) return 5;
        return 6;
    }

    private static String ttsCountryShortLabel(Locale loc) {
        if (loc == null) return "EN";
        String c = loc.getCountry();
        if (c == null || c.trim().isEmpty()) return "EN";
        String cu = c.toUpperCase(Locale.ROOT);
        if ("GB".equals(cu)) return "UK";
        return cu;
    }

    private void previewTtsVoiceNow(final Voice voiceObj, final float rate, final int volPct) {
        if (tts == null || !ttsReady) return;
        try {
            tts.setSpeechRate(rate);
            if (voiceObj != null && Build.VERSION.SDK_INT >= 21) {
                tts.setVoice(voiceObj);
            } else {
                tts.setLanguage(Locale.UK);
            }
            float vol = Math.max(0.10f, Math.min(1.0f, volPct / 100.0f));
            String sample = "Cardiff Airport, 119.1500, signal clear.";
            if (Build.VERSION.SDK_INT >= 21) {
                Bundle params = new Bundle();
                params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, vol);
                tts.speak(sample, TextToSpeech.QUEUE_FLUSH, params, "proscan_voice_preview_" + System.currentTimeMillis());
            } else {
                tts.speak(sample, TextToSpeech.QUEUE_FLUSH, null);
            }
        } catch (Exception ignored) {}
    }

    private void syncAudioSlidersToWebView(final int eqPct, final int nrPct, final String nrBanksCsv, final String eqBanksCsv, final boolean showHud) {
        PlayerActivity.applyLiveAudioSlidersStatic(eqPct, nrPct);
        final WebView wv = (webView != null) ? webView : sMainWebViewRef;
        if (wv == null) return;
        final String qNrBanks = JSONObject.quote(nrBanksCsv != null ? nrBanksCsv : DEFAULT_DSP_NR_BANKS_CSV);
        final String qEqBanks = JSONObject.quote(eqBanksCsv != null ? eqBanksCsv : DEFAULT_DSP_EQ_BANKS_CSV);
        mainHandler.post(() -> {
            try {
                wv.evaluateJavascript(
                        "try{if(window.__applyScannerAudioSliders)window.__applyScannerAudioSliders("
                                + eqPct + "," + nrPct + "," + qNrBanks + "," + showHud + "," + qEqBanks + ");}catch(e){}",
                        null
                );
            } catch (Exception ignored) {}
        });
    }

    private void showTtsVoicePickerDialogOn(final Activity host) {
        final boolean ttsAvail = (tts != null && ttsReady);
        if (!ttsAvail) initTTS();
        final String skinBase = resolveActiveSkinBaseId();
        final int[] pal = getActiveSkinPalette(skinBase);
        final float d = host.getResources().getDisplayMetrics().density;
        final int gap = (int) (6 * d);

        final java.util.List<Voice> enVoices = new java.util.ArrayList<>();
        try {
            if (ttsAvail && Build.VERSION.SDK_INT >= 21 && tts.getVoices() != null) {
                for (Voice v : tts.getVoices()) {
                    if (v == null || v.getLocale() == null) continue;
                    if (!"en".equalsIgnoreCase(v.getLocale().getLanguage())) continue;
                    java.util.Set<String> feats = v.getFeatures();
                    if (feats != null && feats.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue;
                    enVoices.add(v);
                }
            }
        } catch (Exception ignored) {}

        java.util.Collections.sort(enVoices, (a, b) -> {
            int pa = ttsCountryPriority(a.getLocale().getCountry());
            int pb = ttsCountryPriority(b.getLocale().getCountry());
            if (pa != pb) return Integer.compare(pa, pb);
            int qa = a.getQuality();
            int qb = b.getQuality();
            if (qa != qb) return Integer.compare(qb, qa);
            if (a.isNetworkConnectionRequired() != b.isNetworkConnectionRequired()) {
                return a.isNetworkConnectionRequired() ? 1 : -1;
            }
            return a.getName().compareToIgnoreCase(b.getName());
        });

        LinearLayout card = createThemedCardShell(host, "AUDIO, NR & VOICE", "LIVE DSP", pal);
        final Dialog dialog = createThemedModalDialog(host, card, true);

        final int initDspMode = prefs != null ? prefs.getInt("scanner_dsp_mode", prefs.getBoolean("scanner_dsp_on", true) ? 1 : 0) : 1;
        final int origEqPct = ((initDspMode & 1) == 1) ? Math.max(0, Math.min(100, prefs != null ? prefs.getInt("dsp_eq_pct", 75) : 75)) : 0;
        final int origNrLvl = initDspMode >> 1;
        final int origNrPct = (origNrLvl > 0) ? Math.max(0, Math.min(100, prefs != null ? prefs.getInt("nr_strength_pct", origNrLvl == 2 ? 100 : 55) : 55)) : 0;
        final String origEqBanksCsv = prefs != null ? prefs.getString("dsp_eq_banks_csv", DEFAULT_DSP_EQ_BANKS_CSV) : DEFAULT_DSP_EQ_BANKS_CSV;
        final String origNrBanksCsv = prefs != null ? prefs.getString("dsp_nr_banks_csv", DEFAULT_DSP_NR_BANKS_CSV) : DEFAULT_DSP_NR_BANKS_CSV;
        final int origTtsVol = Math.max(10, Math.min(100, prefs != null ? prefs.getInt("tts_volume_pct", 55) : 55));
        final int origRadioVol = Math.max(0, Math.min(100, PriorityRadioEngine.getRadioVolumePct(prefs)));

        final int[] curEqPct = new int[]{origEqPct};
        final int[] curNrPct = new int[]{origNrPct};
        final int[] curTtsVol = new int[]{origTtsVol};
        final int[] curRadioVol = new int[]{origRadioVol};
        final java.util.Set<String> enabledEqBanks = new java.util.LinkedHashSet<>();
        for (String tok : origEqBanksCsv.split(",")) {
            String t = tok.trim();
            if (!t.isEmpty()) enabledEqBanks.add(t);
        }
        final java.util.Set<String> enabledNrBanks = new java.util.LinkedHashSet<>();
        for (String tok : origNrBanksCsv.split(",")) {
            String t = tok.trim();
            if (!t.isEmpty()) enabledNrBanks.add(t);
        }

        final String[] selectedVoiceName = new String[]{prefs != null ? prefs.getString("tts_voice_name", "").trim() : ""};
        final Voice[] selectedVoiceObj = new Voice[]{null};
        for (Voice v : enVoices) {
            if (selectedVoiceName[0].equals(v.getName())) {
                selectedVoiceObj[0] = v;
                break;
            }
        }
        final float[] selectedRate = new float[]{prefs != null ? prefs.getFloat("tts_speech_rate", 1.05f) : 1.05f};
        final boolean[] savedChoice = new boolean[]{false};

        final java.util.concurrent.Callable<String> buildEqBanksCsv = () -> {
            StringBuilder sb = new StringBuilder();
            for (String bk : FAST_BANK_ORDER) {
                if (enabledEqBanks.contains(bk)) {
                    if (sb.length() > 0) sb.append(",");
                    sb.append(bk);
                }
            }
            return sb.toString();
        };
        final java.util.concurrent.Callable<String> buildNrBanksCsv = () -> {
            StringBuilder sb = new StringBuilder();
            for (String bk : FAST_BANK_ORDER) {
                if (enabledNrBanks.contains(bk)) {
                    if (sb.length() > 0) sb.append(",");
                    sb.append(bk);
                }
            }
            return sb.toString();
        };

        ScrollView mainScroll = new ScrollView(host);
        LinearLayout body = new LinearLayout(host);
        body.setOrientation(LinearLayout.VERTICAL);
        mainScroll.addView(body);

        final Map<String, String> shortBankLbls = resolveBankShortLabels();

        // --- 1. DSP EQ BOOST SLIDER + DSP EQ BANKS ---
        final TextView eqLbl = new TextView(host);
        eqLbl.setText("DSP VOICE EQ BOOST: " + (curEqPct[0] > 0 ? (curEqPct[0] + "%") : "OFF"));
        eqLbl.setTextColor(pal[8]);
        eqLbl.setTextSize(10.5f);
        eqLbl.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        body.addView(eqLbl);

        SeekBar eqSeek = new SeekBar(host);
        eqSeek.setMax(100);
        eqSeek.setProgress(curEqPct[0]);
        eqSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                curEqPct[0] = progress;
                eqLbl.setText("DSP VOICE EQ BOOST: " + (progress > 0 ? (progress + "%") : "OFF"));
                if (fromUser) {
                    try { syncAudioSlidersToWebView(curEqPct[0], curNrPct[0], buildNrBanksCsv.call(), buildEqBanksCsv.call(), false); } catch (Exception ignored) {}
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        LinearLayout.LayoutParams skLp1 = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        skLp1.bottomMargin = (int) (4 * d);
        body.addView(eqSeek, skLp1);

        TextView eqBkLbl = new TextView(host);
        eqBkLbl.setText("DSP EQ BANKS (unticked = EQ bypassed):");
        eqBkLbl.setTextColor(pal[7]);
        eqBkLbl.setTextSize(9.5f);
        LinearLayout.LayoutParams eqBkLblLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        eqBkLblLp.bottomMargin = (int) (4 * d);
        body.addView(eqBkLbl, eqBkLblLp);

        final TextView[] eqBankChips = new TextView[FAST_BANK_ORDER.length];
        final Runnable updateEqBankChips = () -> {
            for (int i = 0; i < FAST_BANK_ORDER.length; i++) {
                boolean active = enabledEqBanks.contains(FAST_BANK_ORDER[i]);
                GradientDrawable bg = new GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        active ? new int[]{pal[10], pal[3]} : new int[]{pal[3], pal[4]}
                );
                bg.setCornerRadius(6 * d);
                bg.setStroke((int) Math.max(1, (active ? 1.6f : 1.0f) * d), active ? pal[8] : pal[5]);
                eqBankChips[i].setBackground(bg);
                eqBankChips[i].setTextColor(active ? pal[8] : pal[7]);
            }
        };
        for (int rowIdx = 0; rowIdx < 2; rowIdx++) {
            LinearLayout bRow = new LinearLayout(host);
            bRow.setOrientation(LinearLayout.HORIZONTAL);
            for (int colIdx = 0; colIdx < 5; colIdx++) {
                final int idx = rowIdx * 5 + colIdx;
                final String bk = FAST_BANK_ORDER[idx];
                String sLbl = shortBankLbls.containsKey(bk) ? shortBankLbls.get(bk) : "";
                TextView chip = new TextView(host);
                chip.setGravity(Gravity.CENTER);
                chip.setText(bk + "\n" + sLbl);
                chip.setTextSize(9.0f);
                chip.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                chip.setPadding((int) (2 * d), (int) (4 * d), (int) (2 * d), (int) (4 * d));
                chip.setClickable(true);
                chip.setFocusable(true);
                chip.setOnClickListener(v -> {
                    if (enabledEqBanks.contains(bk)) enabledEqBanks.remove(bk);
                    else enabledEqBanks.add(bk);
                    updateEqBankChips.run();
                    try { syncAudioSlidersToWebView(curEqPct[0], curNrPct[0], buildNrBanksCsv.call(), buildEqBanksCsv.call(), false); } catch (Exception ignored) {}
                });
                eqBankChips[idx] = chip;
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                if (colIdx > 0) clp.leftMargin = gap / 2;
                if (colIdx < 4) clp.rightMargin = gap / 2;
                bRow.addView(chip, clp);
            }
            LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            brLp.bottomMargin = (rowIdx == 0) ? (gap / 2) : (int) (9 * d);
            body.addView(bRow, brLp);
        }
        updateEqBankChips.run();

        // --- 2. SPECTRAL NR STRENGTH SLIDER + NR BANKS ---
        final TextView nrLbl = new TextView(host);
        nrLbl.setText("NOISE REDUCTION (NR): " + (curNrPct[0] > 0 ? (curNrPct[0] + "%") : "OFF"));
        nrLbl.setTextColor(pal[8]);
        nrLbl.setTextSize(10.5f);
        nrLbl.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        body.addView(nrLbl);

        SeekBar nrSeek = new SeekBar(host);
        nrSeek.setMax(100);
        nrSeek.setProgress(curNrPct[0]);
        nrSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                curNrPct[0] = progress;
                nrLbl.setText("NOISE REDUCTION (NR): " + (progress > 0 ? (progress + "%") : "OFF"));
                if (fromUser) {
                    try { syncAudioSlidersToWebView(curEqPct[0], curNrPct[0], buildNrBanksCsv.call(), buildEqBanksCsv.call(), false); } catch (Exception ignored) {}
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        LinearLayout.LayoutParams skLp2 = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        skLp2.bottomMargin = (int) (4 * d);
        body.addView(nrSeek, skLp2);

        TextView bkLbl = new TextView(host);
        bkLbl.setText("NR BANKS (unticked = NR bypassed, e.g. Digital):");
        bkLbl.setTextColor(pal[7]);
        bkLbl.setTextSize(9.5f);
        LinearLayout.LayoutParams bkLblLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bkLblLp.bottomMargin = (int) (4 * d);
        body.addView(bkLbl, bkLblLp);

        final TextView[] nrBankChips = new TextView[FAST_BANK_ORDER.length];
        final Runnable updateNrBankChips = () -> {
            for (int i = 0; i < FAST_BANK_ORDER.length; i++) {
                boolean active = enabledNrBanks.contains(FAST_BANK_ORDER[i]);
                GradientDrawable bg = new GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        active ? new int[]{pal[10], pal[3]} : new int[]{pal[3], pal[4]}
                );
                bg.setCornerRadius(6 * d);
                bg.setStroke((int) Math.max(1, (active ? 1.6f : 1.0f) * d), active ? pal[8] : pal[5]);
                nrBankChips[i].setBackground(bg);
                nrBankChips[i].setTextColor(active ? pal[8] : pal[7]);
            }
        };
        for (int rowIdx = 0; rowIdx < 2; rowIdx++) {
            LinearLayout bRow = new LinearLayout(host);
            bRow.setOrientation(LinearLayout.HORIZONTAL);
            for (int colIdx = 0; colIdx < 5; colIdx++) {
                final int idx = rowIdx * 5 + colIdx;
                final String bk = FAST_BANK_ORDER[idx];
                String sLbl = shortBankLbls.containsKey(bk) ? shortBankLbls.get(bk) : "";
                TextView chip = new TextView(host);
                chip.setGravity(Gravity.CENTER);
                chip.setText(bk + "\n" + sLbl);
                chip.setTextSize(9.0f);
                chip.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                chip.setPadding((int) (2 * d), (int) (4 * d), (int) (2 * d), (int) (4 * d));
                chip.setClickable(true);
                chip.setFocusable(true);
                chip.setOnClickListener(v -> {
                    if (enabledNrBanks.contains(bk)) enabledNrBanks.remove(bk);
                    else enabledNrBanks.add(bk);
                    updateNrBankChips.run();
                    try { syncAudioSlidersToWebView(curEqPct[0], curNrPct[0], buildNrBanksCsv.call(), buildEqBanksCsv.call(), false); } catch (Exception ignored) {}
                });
                nrBankChips[idx] = chip;
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                if (colIdx > 0) clp.leftMargin = gap / 2;
                if (colIdx < 4) clp.rightMargin = gap / 2;
                bRow.addView(chip, clp);
            }
            LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            brLp.bottomMargin = (rowIdx == 0) ? (gap / 2) : (int) (10 * d);
            body.addView(bRow, brLp);
        }
        updateNrBankChips.run();

        // --- 4. BROADCAST RADIO VOLUME SLIDER ---
        final TextView radVolLbl = new TextView(host);
        radVolLbl.setText("BROADCAST RADIO VOLUME: " + (curRadioVol[0] > 0 ? (curRadioVol[0] + "%") : "MUTE"));
        radVolLbl.setTextColor(pal[8]);
        radVolLbl.setTextSize(10.5f);
        radVolLbl.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        body.addView(radVolLbl);

        SeekBar radVolSeek = new SeekBar(host);
        radVolSeek.setMax(100);
        radVolSeek.setProgress(curRadioVol[0]);
        radVolSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                curRadioVol[0] = progress;
                radVolLbl.setText("BROADCAST RADIO VOLUME: " + (progress > 0 ? (progress + "%") : "MUTE"));
                if (fromUser) {
                    PriorityRadioEngine.setRadioVolumePct(prefs, progress);
                    PlayerActivity.syncRadioVolumeStatic(progress);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        LinearLayout.LayoutParams skLpRad = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        skLpRad.bottomMargin = (int) (7 * d);
        body.addView(radVolSeek, skLpRad);

        // --- 5. TTS VOLUME SLIDER ---
        final TextView volLbl = new TextView(host);
        volLbl.setText("TTS VOICE VOLUME: " + curTtsVol[0] + "%");
        volLbl.setTextColor(pal[8]);
        volLbl.setTextSize(10.5f);
        volLbl.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        body.addView(volLbl);

        SeekBar volSeek = new SeekBar(host);
        volSeek.setMax(90);
        volSeek.setProgress(Math.max(0, curTtsVol[0] - 10));
        volSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                curTtsVol[0] = 10 + progress;
                volLbl.setText("TTS VOICE VOLUME: " + curTtsVol[0] + "%");
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {
                previewTtsVoiceNow(selectedVoiceObj[0], selectedRate[0], curTtsVol[0]);
            }
        });
        LinearLayout.LayoutParams skLp3 = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        skLp3.bottomMargin = (int) (8 * d);
        body.addView(volSeek, skLp3);

        // --- 5. TTS SPEED & VOICE PICKER ---
        TextView speedLbl = new TextView(host);
        speedLbl.setText("TTS SPEED & VOICE (" + enVoices.size() + " voices — tap to preview):");
        speedLbl.setTextColor(pal[7]);
        speedLbl.setTextSize(10f);
        LinearLayout.LayoutParams slLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slLp.bottomMargin = (int) (5 * d);
        body.addView(speedLbl, slLp);

        final float[] rates = new float[]{0.85f, 1.0f, 1.05f, 1.2f, 1.35f};
        final TextView[] rateChips = new TextView[rates.length];
        LinearLayout speedRow = new LinearLayout(host);
        speedRow.setOrientation(LinearLayout.HORIZONTAL);
        final Runnable updateSpeedChips = () -> {
            for (int i = 0; i < rates.length; i++) {
                boolean active = Math.abs(selectedRate[0] - rates[i]) < 0.03f;
                GradientDrawable bg = new GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        active ? new int[]{pal[10], pal[3]} : new int[]{pal[3], pal[4]}
                );
                bg.setCornerRadius(7 * d);
                bg.setStroke((int) Math.max(1, (active ? 1.6f : 1.0f) * d), active ? pal[8] : pal[5]);
                rateChips[i].setBackground(bg);
                rateChips[i].setTextColor(active ? pal[8] : pal[7]);
            }
        };
        for (int i = 0; i < rates.length; i++) {
            final float rVal = rates[i];
            TextView rc = new TextView(host);
            rc.setGravity(Gravity.CENTER);
            rc.setText(String.format(Locale.US, "%.2fx", rVal).replace("0x", "x"));
            rc.setTextSize(10.5f);
            rc.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            rc.setPadding((int) (4 * d), (int) (6 * d), (int) (4 * d), (int) (6 * d));
            rc.setClickable(true);
            rc.setFocusable(true);
            rc.setOnClickListener(v -> {
                selectedRate[0] = rVal;
                updateSpeedChips.run();
                previewTtsVoiceNow(selectedVoiceObj[0], selectedRate[0], curTtsVol[0]);
            });
            rateChips[i] = rc;
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) rlp.leftMargin = gap / 2;
            if (i < rates.length - 1) rlp.rightMargin = gap / 2;
            speedRow.addView(rc, rlp);
        }
        updateSpeedChips.run();
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        srLp.bottomMargin = (int) (8 * d);
        body.addView(speedRow, srLp);

        LinearLayout listBox = new LinearLayout(host);
        listBox.setOrientation(LinearLayout.VERTICAL);

        final java.util.List<LinearLayout> rowViews = new java.util.ArrayList<>();
        final java.util.List<TextView> titleViews = new java.util.ArrayList<>();
        final java.util.List<String> rowVoiceNames = new java.util.ArrayList<>();

        final Runnable updateRowSelection = () -> {
            for (int i = 0; i < rowViews.size(); i++) {
                boolean active = selectedVoiceName[0].equals(rowVoiceNames.get(i));
                GradientDrawable bg = new GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        active ? new int[]{pal[10], pal[3]} : new int[]{pal[3], pal[4]}
                );
                bg.setCornerRadius(8 * d);
                bg.setStroke((int) Math.max(1, (active ? 1.7f : 1.0f) * d), active ? pal[8] : pal[5]);
                rowViews.get(i).setBackground(bg);
                titleViews.get(i).setTextColor(active ? pal[8] : pal[6]);
            }
        };

        // Row 0: System Default (UK)
        {
            LinearLayout defRow = new LinearLayout(host);
            defRow.setOrientation(LinearLayout.VERTICAL);
            defRow.setPadding((int) (10 * d), (int) (7 * d), (int) (10 * d), (int) (7 * d));
            defRow.setClickable(true);
            defRow.setFocusable(true);
            TextView tvT = new TextView(host);
            tvT.setText("SYSTEM DEFAULT (UK)");
            tvT.setTextSize(11f);
            tvT.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            defRow.addView(tvT);
            TextView tvS = new TextView(host);
            tvS.setText("Uses Pixel Accessibility default UK voice");
            tvS.setTextColor(pal[7]);
            tvS.setTextSize(9.5f);
            defRow.addView(tvS);
            defRow.setOnClickListener(v -> {
                selectedVoiceName[0] = "";
                selectedVoiceObj[0] = null;
                updateRowSelection.run();
                previewTtsVoiceNow(null, selectedRate[0], curTtsVol[0]);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = gap;
            listBox.addView(defRow, lp);
            rowViews.add(defRow);
            titleViews.add(tvT);
            rowVoiceNames.add("");
        }

        Map<String, Integer> countryCounter = new HashMap<>();
        for (final Voice voice : enVoices) {
            String cLbl = ttsCountryShortLabel(voice.getLocale());
            int num = (countryCounter.containsKey(cLbl) ? countryCounter.get(cLbl) : 0) + 1;
            countryCounter.put(cLbl, num);
            boolean isHd = voice.getQuality() >= Voice.QUALITY_HIGH;
            boolean isNet = voice.isNetworkConnectionRequired();
            String vName = voice.getName();
            String shortTag = vName;
            String[] parts = vName.split("-");
            if (parts.length >= 4) {
                shortTag = parts[parts.length - 2];
                if ("x".equalsIgnoreCase(shortTag) && parts.length >= 2) shortTag = parts[parts.length - 1];
            }
            String title = cLbl + " • Voice " + num + (isHd ? " (HD)" : "");
            String sub = voice.getLocale().toLanguageTag() + " • " + shortTag + " • " + (isNet ? "Online" : "Offline");

            LinearLayout vRow = new LinearLayout(host);
            vRow.setOrientation(LinearLayout.VERTICAL);
            vRow.setPadding((int) (10 * d), (int) (7 * d), (int) (10 * d), (int) (7 * d));
            vRow.setClickable(true);
            vRow.setFocusable(true);
            TextView tvT = new TextView(host);
            tvT.setText(title);
            tvT.setTextSize(11f);
            tvT.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            vRow.addView(tvT);
            TextView tvS = new TextView(host);
            tvS.setText(sub);
            tvS.setTextColor(pal[7]);
            tvS.setTextSize(9.5f);
            vRow.addView(tvS);
            vRow.setOnClickListener(v -> {
                selectedVoiceName[0] = vName;
                selectedVoiceObj[0] = voice;
                updateRowSelection.run();
                previewTtsVoiceNow(voice, selectedRate[0], curTtsVol[0]);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = gap;
            listBox.addView(vRow, lp);
            rowViews.add(vRow);
            titleViews.add(tvT);
            rowVoiceNames.add(vName);
        }
        updateRowSelection.run();
        body.addView(listBox);

        int maxScrollH = (int) (host.getResources().getDisplayMetrics().heightPixels * 0.56f);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, maxScrollH);
        card.addView(mainScroll, scrollLp);

        LinearLayout footer = new LinearLayout(host);
        footer.setOrientation(LinearLayout.HORIZONTAL);

        Button saveBtn = createThemedActionButton(host, "SAVE AUDIO", pal[3], pal[4], pal[8], pal[8], pal[10]);
        saveBtn.setOnClickListener(v -> {
            savedChoice[0] = true;
            String eqBanksCsv = DEFAULT_DSP_EQ_BANKS_CSV;
            String nrBanksCsv = DEFAULT_DSP_NR_BANKS_CSV;
            try { eqBanksCsv = buildEqBanksCsv.call(); } catch (Exception ignored) {}
            try { nrBanksCsv = buildNrBanksCsv.call(); } catch (Exception ignored) {}
            int nrLvl = (curNrPct[0] <= 0) ? 0 : (curNrPct[0] >= 75 ? 2 : 1);
            int mode = (nrLvl << 1) | (curEqPct[0] > 0 ? 1 : 0);
            if (prefs != null) {
                PriorityRadioEngine.setRadioVolumePct(prefs, curRadioVol[0]);
                PlayerActivity.syncRadioVolumeStatic(curRadioVol[0]);
                prefs.edit()
                        .putString("tts_voice_name", selectedVoiceName[0])
                        .putFloat("tts_speech_rate", selectedRate[0])
                        .putInt("tts_volume_pct", curTtsVol[0])
                        .putInt("dsp_eq_pct", curEqPct[0])
                        .putInt("nr_strength_pct", curNrPct[0])
                        .putString("dsp_eq_banks_csv", eqBanksCsv)
                        .putString("dsp_nr_banks_csv", nrBanksCsv)
                        .putInt("scanner_dsp_mode", mode)
                        .putInt("archive_dsp_mode", mode)
                        .putBoolean("scanner_dsp_on", mode > 0)
                        .putBoolean("clarity_filter_on", mode > 0)
                        .apply();
                saveBackupJsonToDownloads(prefs.getString("shared_web_storage", "{}"), false);
            }
            syncAudioSlidersToWebView(curEqPct[0], curNrPct[0], nrBanksCsv, eqBanksCsv, true);
            applySavedTtsVoiceToEngine(tts, prefs);
            PlayerActivity.refreshTtsVoiceFromPrefsStatic();
            dialog.dismiss();
            Toast.makeText(host, "Audio, NR & Voice saved", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f);
        sLp.rightMargin = gap / 2;
        footer.addView(saveBtn, sLp);

        Button closeBtn = createThemedActionButton(host, "CLOSE", pal[3], pal[4], pal[5], pal[7], pal[10]);
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f);
        cLp.leftMargin = gap / 2;
        footer.addView(closeBtn, cLp);

        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        fLp.topMargin = (int) (8 * d);
        card.addView(footer, fLp);

        dialog.setOnDismissListener(dObj -> {
            if (!savedChoice[0]) {
                applySavedTtsVoiceToEngine(tts, prefs);
                syncAudioSlidersToWebView(origEqPct, origNrPct, origNrBanksCsv, origEqBanksCsv, false);
                PriorityRadioEngine.setRadioVolumePct(prefs, origRadioVol);
                PlayerActivity.syncRadioVolumeStatic(origRadioVol);
            }
        });

        dialog.show();
    }

    private void showPresetsBackupMenuOn(final Activity host) {
        final boolean isExternal = (host != this);
        final String skinBase = resolveActiveSkinBaseId();
        final int[] pal = getActiveSkinPalette(skinBase);
        final float d = host.getResources().getDisplayMetrics().density;
        final String badge = skinBase.isEmpty() ? "TOOLS" : skinBase.replace('-', ' ');

        LinearLayout card = createThemedCardShell(host, "APP TOOLS & BACKUPS", badge, pal);
        final Dialog dialog = createThemedModalDialog(host, card, true);

        String[][] items = new String[][]{
                {"SCANNER STATS", "Hits, hours & silent"},
                {"RECONNECT", "Refresh live stream"},
                {"SWAP RADIO", "talkSPORT / Radio 5"},
                {"CHECK UPDATE", "Latest GitHub APK"},
                {"SAVE BACKUP", "Export JSON presets"},
                {"LOAD BACKUP", "Restore JSON file"},
                {"SERVER URLS", "Wi-Fi & Tailscale"},
                {"SMART CONTROL", "Smart button setup"}
        };

        View.OnClickListener[] actions = new View.OnClickListener[]{
                v -> { dialog.dismiss(); showScannerStatsDialogOn(host); },
                v -> { dialog.dismiss(); manualReconnectAudio(); },
                v -> { dialog.dismiss(); toggleTalksportAndRadio5(); },
                v -> {
                    dialog.dismiss();
                    if (isExternal) { host.finish(); mainHandler.postDelayed(this::checkForApkUpdate, 200L); }
                    else checkForApkUpdate();
                },
                v -> {
                    dialog.dismiss();
                    saveBackupJsonToDownloads(prefs.getString("shared_web_storage", "{}"), true);
                    if (webView != null) webView.evaluateJavascript("if(window.__exportAllProscanStorage)window.__exportAllProscanStorage(false);", null);
                },
                v -> {
                    dialog.dismiss();
                    Runnable pick = () -> {
                        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("*/*");
                        startActivityForResult(intent, REQ_LOAD_JSON);
                    };
                    if (isExternal) { host.finish(); mainHandler.postDelayed(pick, 200L); }
                    else pick.run();
                },
                v -> {
                    dialog.dismiss();
                    if (isExternal) { host.finish(); mainHandler.postDelayed(() -> showSetupDialog(false), 200L); }
                    else showSetupDialog(false);
                },
                v -> {
                    dialog.dismiss();
                    if (isExternal) { host.finish(); mainHandler.postDelayed(this::showAlexaLampSetupDialog, 200L); }
                    else showAlexaLampSetupDialog();
                }
        };

        int gap = (int) (8 * d);
        for (int i = 0; i < items.length; i += 2) {
            LinearLayout row = new LinearLayout(host);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout leftTile = createThemedTile(host, items[i][0], items[i][1], pal, actions[i]);
            LinearLayout.LayoutParams lpL = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lpL.rightMargin = gap / 2;
            row.addView(leftTile, lpL);

            if (i + 1 < items.length) {
                LinearLayout rightTile = createThemedTile(host, items[i + 1][0], items[i + 1][1], pal, actions[i + 1]);
                LinearLayout.LayoutParams lpR = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                lpR.leftMargin = gap / 2;
                row.addView(rightTile, lpR);
            }
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rowLp.bottomMargin = gap;
            card.addView(row, rowLp);
        }

        LinearLayout footerRow = new LinearLayout(host);
        footerRow.setOrientation(LinearLayout.HORIZONTAL);

        Button fastBtn = createThemedActionButton(host, "PROFILES", pal[3], pal[4], pal[5], pal[8], pal[10]);
        fastBtn.setOnClickListener(v -> {
            dialog.dismiss();
            showBankProfilesDialogOn(host);
        });
        fastBtn.setOnLongClickListener(v -> {
            dialog.dismiss();
            flipQuickBankProfileInWebView(host);
            return true;
        });
        LinearLayout.LayoutParams fastLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.05f);
        fastLp.rightMargin = gap / 2;
        footerRow.addView(fastBtn, fastLp);

        Button voiceBtn = createThemedActionButton(host, "AUDIO", pal[3], pal[4], pal[5], pal[8], pal[10]);
        voiceBtn.setOnClickListener(v -> {
            dialog.dismiss();
            showTtsVoicePickerDialogOn(host);
        });
        LinearLayout.LayoutParams voiceLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.95f);
        voiceLp.leftMargin = gap / 2;
        voiceLp.rightMargin = gap / 2;
        footerRow.addView(voiceBtn, voiceLp);

        Button closeBtn = createThemedActionButton(host, "CLOSE", pal[3], pal[4], pal[5], pal[7], pal[10]);
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f);
        closeLp.leftMargin = gap / 2;
        footerRow.addView(closeBtn, closeLp);

        LinearLayout.LayoutParams footerLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        footerLp.topMargin = (int) (4 * d);
        card.addView(footerRow, footerLp);

        dialog.show();
    }

    private String formatStatsDuration(int totalSec) {
        if (totalSec < 0) totalSec = 0;
        int h = totalSec / 3600;
        int m = (totalSec % 3600) / 60;
        int s = totalSec % 60;
        if (h > 0) return h + "h " + m + "m";
        if (m > 0) return m + "m " + s + "s";
        return s + "s";
    }

    private String resolveStatsApiHost() {
        String[] candidates = new String[]{
                activeServerUrl,
                webView != null ? webView.getUrl() : "",
                prefs != null ? prefs.getString("local_url", "") : "",
                prefs != null ? prefs.getString("tailscale_url", "") : ""
        };
        for (String cand : candidates) {
            if (cand == null || cand.trim().isEmpty()) continue;
            try {
                String h = new URL(cand.trim()).getHost();
                if (h != null && !h.isEmpty()) return h;
            } catch (Exception ignored) {}
        }
        return "";
    }

    private Button makeStatsPillBtn(Activity ctx, String label, float d, int[] pal, boolean active) {
        Button b = new Button(ctx);
        b.setText(label);
        b.setAllCaps(true);
        b.setTextSize(9.5f);
        b.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        b.setMinimumHeight((int) (30 * d));
        b.setMinHeight((int) (30 * d));
        b.setMinimumWidth(0);
        b.setMinWidth(0);
        b.setPadding((int) (6 * d), (int) (4 * d), (int) (6 * d), (int) (4 * d));
        styleStatsPillBtn(b, d, pal, active);
        return b;
    }

    private void styleStatsPillBtn(Button b, float d, int[] pal, boolean active) {
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(7 * d);
        if (active) {
            gd.setColor(pal[8]);
            gd.setStroke((int) Math.max(1, 1.2f * d), Color.WHITE);
            b.setTextColor(Color.parseColor("#041018"));
        } else {
            gd.setColor(pal[9]);
            gd.setStroke((int) Math.max(1, 1 * d), pal[5]);
            b.setTextColor(pal[7]);
        }
        b.setBackground(gd);
    }

    private LinearLayout makeStatsBox(Activity ctx, float d, int[] pal, int padH, int padV) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding((int) (padH * d), (int) (padV * d), (int) (padH * d), (int) (padV * d));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(pal[9]);
        gd.setCornerRadius(9 * d);
        gd.setStroke((int) Math.max(1, 1 * d), pal[5]);
        box.setBackground(gd);
        return box;
    }

    private TextView makeStatsSectionHeader(Activity ctx, String text, float d, int[] pal) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(pal[8]);
        tv.setTextSize(10f);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        if (Build.VERSION.SDK_INT >= 21) tv.setLetterSpacing(0.06f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = (int) (8 * d);
        lp.bottomMargin = (int) (4 * d);
        tv.setLayoutParams(lp);
        return tv;
    }

    private void showScannerStatsDialogOn(final Activity host) {
        final String skinBase = resolveActiveSkinBaseId();
        final int[] pal = getActiveSkinPalette(skinBase);
        final float d = host.getResources().getDisplayMetrics().density;
        final int screenH = host.getResources().getDisplayMetrics().heightPixels;

        LinearLayout card = createThemedCardShell(host, "SCANNER STATS", "7 DAYS", pal);
        final Dialog dialog = createThemedModalDialog(host, card, true);

        final TextView spanTv = new TextView(host);
        spanTv.setText("Loading from PC helper (:5055)...");
        spanTv.setTextColor(pal[7]);
        spanTv.setTextSize(9.5f);
        spanTv.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        LinearLayout.LayoutParams spanLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        spanLp.bottomMargin = (int) (8 * d);
        card.addView(spanTv, spanLp);

        // Range pills: TODAY | 7 DAYS | ALL TIME
        final int[] rangeVals = new int[]{1, 7, 0};
        final String[] rangeLabels = new String[]{"TODAY", "7 DAYS", "ALL TIME"};
        final Button[] rangeBtns = new Button[3];
        LinearLayout rangeRow = new LinearLayout(host);
        rangeRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < 3; i++) {
            rangeBtns[i] = makeStatsPillBtn(host, rangeLabels[i], d, pal, rangeVals[i] == 7);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = (int) (5 * d);
            rangeRow.addView(rangeBtns[i], lp);
        }
        LinearLayout.LayoutParams rRowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rRowLp.bottomMargin = (int) (6 * d);
        card.addView(rangeRow, rRowLp);

        // Tab pills: SUMMARY | TOP | HOURS | NOISY | SILENT
        final String[] tabKeys = new String[]{"summary", "top", "hours", "noisy", "silent"};
        final String[] tabLabels = new String[]{"SUM", "TOP", "HRS", "NOISY", "QUIET"};
        final Button[] tabBtns = new Button[5];
        LinearLayout tabRow = new LinearLayout(host);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < 5; i++) {
            tabBtns[i] = makeStatsPillBtn(host, tabLabels[i], d, pal, i == 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = (int) (3 * d);
            tabRow.addView(tabBtns[i], lp);
        }
        LinearLayout.LayoutParams tRowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tRowLp.bottomMargin = (int) (8 * d);
        card.addView(tabRow, tRowLp);

        ScrollView scroll = new ScrollView(host);
        scroll.setVerticalScrollBarEnabled(true);
        final LinearLayout body = new LinearLayout(host);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max((int) (260 * d), (int) (screenH * 0.54f)));
        card.addView(scroll, scLp);

        Button closeBtn = createThemedActionButton(host, "CLOSE", pal[3], pal[4], pal[5], pal[7], pal[10]);
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        closeLp.topMargin = (int) (10 * d);
        card.addView(closeBtn, closeLp);

        final int[] curDays = new int[]{7};
        final String[] curTab = new String[]{"summary"};
        final JSONObject[] curJson = new JSONObject[]{null};
        final int[] reqSeq = new int[]{0};

        final Runnable renderBody = () -> {
            body.removeAllViews();
            JSONObject data = curJson[0];
            if (data == null) {
                TextView loading = new TextView(host);
                loading.setText("Fetching scanner statistics...");
                loading.setTextColor(pal[7]);
                loading.setTextSize(11f);
                loading.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
                loading.setGravity(Gravity.CENTER);
                loading.setPadding(0, (int) (36 * d), 0, (int) (36 * d));
                body.addView(loading);
                return;
            }
            JSONObject sm = data.optJSONObject("summary");
            if (sm == null) sm = new JSONObject();
            String span = data.optString("rangeLabel", "") + "  //  " + data.optString("dateSpan", "");
            spanTv.setText(span);
            double spanHrs = data.optDouble("spanHours", 24.0);
            int daysSeen = data.optInt("daysSeen", 1);
            String spanWords = data.optInt("days", 7) == 1
                    ? (spanHrs + "h today")
                    : (daysSeen + " days (" + Math.round(spanHrs) + "h)");
            String pkHrStr = String.format(Locale.US, "%02d:00", sm.optInt("peakHour", 0));

            // 2x2 Plain-English Headline KPI Strip
            String[][] kpis = new String[][]{
                    {String.format(Locale.US, "%,d", sm.optInt("realHits", 0)), "VOICE CALLS",
                     formatStatsDuration(sm.optInt("realSec", 0)), "VOICE AIRTIME"},
                    {sm.optInt("hitDbCount", 0) + " / " + sm.optInt("activeDbCount", 0), "CHANNELS HEARD",
                     pkHrStr, "BUSIEST HR (" + sm.optInt("peakHourHits", 0) + ")"}
            };
            for (int r = 0; r < 2; r++) {
                LinearLayout kRow = new LinearLayout(host);
                kRow.setOrientation(LinearLayout.HORIZONTAL);
                for (int c = 0; c < 2; c++) {
                    LinearLayout kBox = makeStatsBox(host, d, pal, 8, 6);
                    kBox.setGravity(Gravity.CENTER);
                    TextView kv = new TextView(host);
                    kv.setText(kpis[r][c * 2]);
                    kv.setTextColor(pal[8]);
                    kv.setTextSize(13.5f);
                    kv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                    kv.setGravity(Gravity.CENTER);
                    kBox.addView(kv);
                    TextView kl = new TextView(host);
                    kl.setText(kpis[r][c * 2 + 1]);
                    kl.setTextColor(pal[7]);
                    kl.setTextSize(8.2f);
                    kl.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                    kl.setGravity(Gravity.CENTER);
                    kBox.addView(kl);
                    LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                    if (c == 1) klp.leftMargin = (int) (6 * d);
                    kRow.addView(kBox, klp);
                }
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                rlp.bottomMargin = (int) (6 * d);
                body.addView(kRow, rlp);
            }

            if ("summary".equals(curTab[0])) {
                body.addView(makeStatsSectionHeader(host, "HEADLINE HIGHLIGHTS", d, pal));
                JSONArray tops = data.optJSONArray("topFreqs");
                JSONObject top1 = (tops != null && tops.length() > 0) ? tops.optJSONObject(0) : null;
                JSONArray blocks = data.optJSONArray("timeBlocks");
                JSONObject bestBlk = null;
                if (blocks != null) {
                    for (int i = 0; i < blocks.length(); i++) {
                        JSONObject b = blocks.optJSONObject(i);
                        if (b != null && (bestBlk == null || b.optInt("real", 0) > bestBlk.optInt("real", 0))) bestBlk = b;
                    }
                }
                JSONArray banks = data.optJSONArray("banks");
                JSONObject bestBank = null;
                if (banks != null) {
                    for (int i = 0; i < banks.length(); i++) {
                        JSONObject b = banks.optJSONObject(i);
                        if (b != null && (bestBank == null || b.optInt("real", 0) > bestBank.optInt("real", 0))) bestBank = b;
                    }
                }
                JSONArray noisyArr = data.optJSONArray("noisy");
                JSONObject noisy1 = (noisyArr != null && noisyArr.length() > 0) ? noisyArr.optJSONObject(0) : null;

                String[][] hlCards = new String[][]{
                        {"#1 MOST ACTIVE CHANNEL",
                         top1 != null ? (top1.optString("name", "") + " (" + top1.optString("freq", "") + ")") : "None yet",
                         top1 != null ? (String.format(Locale.US, "%,d calls (%d >=5s) • %s • peaks %02d:00",
                                 top1.optInt("real", 0), top1.optInt("long5", 0),
                                 formatStatsDuration(top1.optInt("realSec", 0)), top1.optInt("peakHr", 0))) : ""},
                        {"BUSIEST TIME OF DAY",
                         bestBlk != null ? (bestBlk.optString("label", "") + " (" + bestBlk.optString("span", "") + ")") : "None yet",
                         bestBlk != null ? (String.format(Locale.US, "%,d calls • top: %s (%d)",
                                 bestBlk.optInt("real", 0), bestBlk.optString("topName", ""), bestBlk.optInt("topHits", 0))) : ""},
                        {"BUSIEST BANK",
                         bestBank != null ? ("Bank " + bestBank.optString("slot", "") + " — " + bestBank.optString("name", "")) : "None yet",
                         bestBank != null ? (String.format(Locale.US, "%,d calls across %d/%d active channels",
                                 bestBank.optInt("real", 0), bestBank.optInt("channelsHit", 0), bestBank.optInt("channelsActive", 0))) : ""},
                        {"BIGGEST BRIEF-STOP DRAIN",
                         noisy1 != null ? (noisy1.optString("name", "") + " (" + noisy1.optString("freq", "") + ")") : "None flagged",
                         noisy1 != null ? (String.format(Locale.US, "%,d tiny ~%.1fs stops (~%.1fm over %s) vs %d voice calls",
                                 noisy1.optInt("dead", 0), noisy1.optDouble("avgStopSec", 1.0),
                                 noisy1.optDouble("wastedMin", 0.0), spanWords, noisy1.optInt("real", 0))) : "Scan loop is running clean!"}
                };
                for (int i = 0; i < hlCards.length; i++) {
                    LinearLayout hb = makeStatsBox(host, d, pal, 9, 7);
                    TextView hl = new TextView(host);
                    hl.setText(hlCards[i][0]);
                    hl.setTextColor(pal[8]);
                    hl.setTextSize(8.8f);
                    hl.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                    hb.addView(hl);

                    TextView hm = new TextView(host);
                    hm.setText(hlCards[i][1]);
                    hm.setTextColor(i == 3 && noisy1 != null ? Color.parseColor("#fca5a5") : pal[6]);
                    hm.setTextSize(11.5f);
                    hm.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                    hb.addView(hm);

                    if (!hlCards[i][2].isEmpty()) {
                        TextView hs = new TextView(host);
                        hs.setText(hlCards[i][2]);
                        hs.setTextColor(pal[7]);
                        hs.setTextSize(9.2f);
                        hs.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
                        hb.addView(hs);
                    }
                    LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    hlp.bottomMargin = (int) (6 * d);
                    body.addView(hb, hlp);
                }
            } else if ("top".equals(curTab[0])) {
                body.addView(makeStatsSectionHeader(host, "TOP HITTING FREQUENCIES", d, pal));
                JSONArray tops = data.optJSONArray("topFreqs");
                if (tops == null || tops.length() == 0) {
                    TextView em = new TextView(host);
                    em.setText("No hits recorded in this range.");
                    em.setTextColor(pal[7]);
                    em.setTextSize(10.5f);
                    body.addView(em);
                } else {
                    for (int i = 0; i < tops.length(); i++) {
                        JSONObject item = tops.optJSONObject(i);
                        if (item == null) continue;
                        LinearLayout row = makeStatsBox(host, d, pal, 9, 6);
                        LinearLayout topLine = new LinearLayout(host);
                        topLine.setOrientation(LinearLayout.HORIZONTAL);
                        topLine.setGravity(Gravity.CENTER_VERTICAL);
                        TextView nmTv = new TextView(host);
                        String recTag = item.optBoolean("rec", false) ? " [REC]" : "";
                        nmTv.setText((i + 1) + ". " + item.optString("name", "") + recTag);
                        nmTv.setTextColor(pal[6]);
                        nmTv.setTextSize(11f);
                        nmTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                        nmTv.setSingleLine(true);
                        nmTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                        topLine.addView(nmTv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

                        TextView cntTv = new TextView(host);
                        cntTv.setText(item.optInt("real", 0) + " hits");
                        cntTv.setTextColor(pal[8]);
                        cntTv.setTextSize(11f);
                        cntTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                        topLine.addView(cntTv);
                        row.addView(topLine);

                        TextView subTv = new TextView(host);
                        String pk = String.format(Locale.US, "%02d:00", item.optInt("peakHr", 0));
                        subTv.setText(item.optString("freq", "") + "  •  " + item.optString("bank", "")
                                + "  •  >=5s: " + item.optInt("long5", 0)
                                + "  •  " + formatStatsDuration(item.optInt("realSec", 0))
                                + "  •  Peak " + pk);
                        subTv.setTextColor(pal[7]);
                        subTv.setTextSize(9f);
                        subTv.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
                        row.addView(subTv);

                        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                        lp.bottomMargin = (int) (5 * d);
                        body.addView(row, lp);
                    }
                }

                body.addView(makeStatsSectionHeader(host, "ACTIVITY BY BANK", d, pal));
                JSONArray banks = data.optJSONArray("banks");
                if (banks != null) {
                    int maxBank = 1;
                    for (int i = 0; i < banks.length(); i++) {
                        JSONObject b = banks.optJSONObject(i);
                        if (b != null && b.optInt("real", 0) > maxBank) maxBank = b.optInt("real", 0);
                    }
                    LinearLayout bCard = makeStatsBox(host, d, pal, 9, 7);
                    for (int i = 0; i < banks.length(); i++) {
                        JSONObject b = banks.optJSONObject(i);
                        if (b == null) continue;
                        int realB = b.optInt("real", 0);
                        LinearLayout brow = new LinearLayout(host);
                        brow.setOrientation(LinearLayout.HORIZONTAL);
                        brow.setGravity(Gravity.CENTER_VERTICAL);
                        TextView bl = new TextView(host);
                        bl.setText(b.optString("slot", "") + " " + b.optString("name", ""));
                        bl.setTextColor(pal[6]);
                        bl.setTextSize(9.5f);
                        bl.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                        brow.addView(bl, new LinearLayout.LayoutParams((int) (66 * d), LinearLayout.LayoutParams.WRAP_CONTENT));

                        FrameLayout track = new FrameLayout(host);
                        GradientDrawable trBg = new GradientDrawable();
                        trBg.setColor(Color.parseColor("#18202c"));
                        trBg.setCornerRadius(3 * d);
                        track.setBackground(trBg);
                        View fill = new View(host);
                        GradientDrawable flBg = new GradientDrawable();
                        flBg.setColor(pal[8]);
                        flBg.setCornerRadius(3 * d);
                        fill.setBackground(flBg);
                        float frac = Math.max(realB > 0 ? 0.04f : 0f, realB / (float) maxBank);
                        LinearLayout fillWrap = new LinearLayout(host);
                        fillWrap.setOrientation(LinearLayout.HORIZONTAL);
                        fillWrap.addView(fill, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, frac));
                        if (frac < 1f) fillWrap.addView(new View(host), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f - frac));
                        track.addView(fillWrap, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
                        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(0, (int) (8 * d), 1f);
                        trLp.leftMargin = (int) (4 * d);
                        trLp.rightMargin = (int) (6 * d);
                        brow.addView(track, trLp);

                        TextView br = new TextView(host);
                        br.setText(realB + " (" + b.optInt("channelsHit", 0) + "/" + b.optInt("channelsActive", 0) + ")");
                        br.setTextColor(pal[7]);
                        br.setTextSize(9f);
                        br.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
                        br.setGravity(Gravity.END);
                        brow.addView(br, new LinearLayout.LayoutParams((int) (82 * d), LinearLayout.LayoutParams.WRAP_CONTENT));

                        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                        if (i > 0) rowLp.topMargin = (int) (5 * d);
                        bCard.addView(brow, rowLp);
                    }
                    body.addView(bCard);
                }
            } else if ("hours".equals(curTab[0])) {
                int pkHr = sm.optInt("peakHour", 0);
                int pkHits = sm.optInt("peakHourHits", 0);
                body.addView(makeStatsSectionHeader(host,
                        String.format(Locale.US, "24-HOUR ACTIVITY (PEAK %02d:00 // %d HITS)", pkHr, pkHits), d, pal));
                JSONArray hrs = data.optJSONArray("hourly");
                int maxH = 1;
                if (hrs != null) {
                    for (int h = 0; h < hrs.length(); h++) {
                        int v = hrs.optInt(h, 0);
                        if (v > maxH) maxH = v;
                    }
                }
                LinearLayout chartBox = makeStatsBox(host, d, pal, 6, 8);
                LinearLayout barsRow = new LinearLayout(host);
                barsRow.setOrientation(LinearLayout.HORIZONTAL);
                barsRow.setGravity(Gravity.BOTTOM);
                int barAreaH = (int) (96 * d);
                for (int h = 0; h < 24; h++) {
                    int v = (hrs != null && h < hrs.length()) ? hrs.optInt(h, 0) : 0;
                    int bh = Math.max((int) (2 * d), Math.round((v / (float) maxH) * barAreaH));
                    View bar = new View(host);
                    GradientDrawable bgd = new GradientDrawable();
                    bgd.setCornerRadius(2 * d);
                    bgd.setColor(v > 0 && v == maxH ? Color.parseColor("#4ade80") : pal[8]);
                    bar.setBackground(bgd);
                    LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, bh, 1f);
                    blp.leftMargin = (int) (1 * d);
                    blp.rightMargin = (int) (1 * d);
                    barsRow.addView(bar, blp);
                }
                chartBox.addView(barsRow, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, barAreaH));

                LinearLayout lblRow = new LinearLayout(host);
                lblRow.setOrientation(LinearLayout.HORIZONTAL);
                for (int h = 0; h < 24; h += 3) {
                    TextView hl = new TextView(host);
                    hl.setText(String.format(Locale.US, "%02d", h));
                    hl.setTextColor(pal[7]);
                    hl.setTextSize(8f);
                    hl.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
                    lblRow.addView(hl, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                }
                LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                llp.topMargin = (int) (4 * d);
                chartBox.addView(lblRow, llp);
                body.addView(chartBox);

                body.addView(makeStatsSectionHeader(host, "TOP CHANNEL BY TIME OF DAY", d, pal));
                JSONArray blocks = data.optJSONArray("timeBlocks");
                if (blocks != null) {
                    for (int i = 0; i < blocks.length(); i++) {
                        JSONObject blk = blocks.optJSONObject(i);
                        if (blk == null) continue;
                        LinearLayout bBox = makeStatsBox(host, d, pal, 9, 7);
                        LinearLayout bTop = new LinearLayout(host);
                        bTop.setOrientation(LinearLayout.HORIZONTAL);
                        TextView bL = new TextView(host);
                        bL.setText(blk.optString("label", "") + " (" + blk.optString("span", "") + ")");
                        bL.setTextColor(pal[8]);
                        bL.setTextSize(10.5f);
                        bL.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                        bTop.addView(bL, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                        TextView bR = new TextView(host);
                        bR.setText(blk.optInt("real", 0) + " hits");
                        bR.setTextColor(pal[6]);
                        bR.setTextSize(10.5f);
                        bR.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                        bTop.addView(bR);
                        bBox.addView(bTop);

                        TextView bSub = new TextView(host);
                        String tf = blk.optString("topFreq", "");
                        bSub.setText("Top: " + blk.optString("topName", "None")
                                + (tf.isEmpty() ? "" : " (" + tf + ", " + blk.optInt("topHits", 0) + " hits)"));
                        bSub.setTextColor(pal[7]);
                        bSub.setTextSize(9.5f);
                        bSub.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
                        bBox.addView(bSub);

                        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                        lp.bottomMargin = (int) (5 * d);
                        body.addView(bBox, lp);
                    }
                }
            } else if ("noisy".equals(curTab[0])) {
                JSONArray tips = data.optJSONArray("tips");
                if (tips != null && tips.length() > 0) {
                    body.addView(makeStatsSectionHeader(host, "DATABASE TUNING TIPS", d, pal));
                    for (int i = 0; i < tips.length(); i++) {
                        TextView tTv = new TextView(host);
                        tTv.setText("• " + tips.optString(i, ""));
                        tTv.setTextColor(Color.parseColor("#fde68a"));
                        tTv.setTextSize(9.5f);
                        tTv.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
                        tTv.setPadding((int) (8 * d), (int) (6 * d), (int) (8 * d), (int) (6 * d));
                        GradientDrawable tgd = new GradientDrawable();
                        tgd.setColor(Color.parseColor("#29200a"));
                        tgd.setCornerRadius(7 * d);
                        tgd.setStroke((int) Math.max(1, 1 * d), Color.parseColor("#b45309"));
                        tTv.setBackground(tgd);
                        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                        tlp.bottomMargin = (int) (5 * d);
                        body.addView(tTv, tlp);
                    }
                }
                body.addView(makeStatsSectionHeader(host, "FREQUENT BRIEF IDLE STOPS", d, pal));
                TextView noteTv = new TextView(host);
                noteTv.setText("Brief ~1-2s idle/DMR bursts (not continuous silence). Total time = all tiny stops added up over " + spanWords + ".");
                noteTv.setTextColor(pal[7]);
                noteTv.setTextSize(9f);
                noteTv.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
                noteTv.setPadding((int) (8 * d), (int) (5 * d), (int) (8 * d), (int) (5 * d));
                LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                noteLp.bottomMargin = (int) (6 * d);
                body.addView(noteTv, noteLp);
                JSONArray noisy = data.optJSONArray("noisy");
                if (noisy == null || noisy.length() == 0) {
                    TextView em = new TextView(host);
                    em.setText("No noisy channels flagged in this timeframe.");
                    em.setTextColor(pal[7]);
                    em.setTextSize(10.5f);
                    body.addView(em);
                } else {
                    for (int i = 0; i < noisy.length(); i++) {
                        JSONObject item = noisy.optJSONObject(i);
                        if (item == null) continue;
                        LinearLayout nBox = makeStatsBox(host, d, pal, 9, 6);
                        LinearLayout topL = new LinearLayout(host);
                        topL.setOrientation(LinearLayout.HORIZONTAL);
                        TextView nm = new TextView(host);
                        nm.setText("CH" + item.optString("ch", "") + " " + item.optString("name", ""));
                        nm.setTextColor(pal[6]);
                        nm.setTextSize(10.5f);
                        nm.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                        nm.setSingleLine(true);
                        nm.setEllipsize(android.text.TextUtils.TruncateAt.END);
                        topL.addView(nm, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

                        TextView pct = new TextView(host);
                        pct.setText(String.format(Locale.US, "%,d stops", item.optInt("dead", 0)));
                        pct.setTextColor(Color.parseColor("#f87171"));
                        pct.setTextSize(10.5f);
                        pct.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                        topL.addView(pct);
                        nBox.addView(topL);

                        TextView sub = new TextView(host);
                        sub.setText(String.format(Locale.US, "%s • %s • ~%.1fs each (~%.1fm over %s)\nVoice calls: %d (%d >=5s)",
                                item.optString("freq", ""), item.optString("bank", ""),
                                item.optDouble("avgStopSec", 1.0), item.optDouble("wastedMin", 0.0), spanWords,
                                item.optInt("real", 0), item.optInt("long5", 0)));
                        sub.setTextColor(pal[7]);
                        sub.setTextSize(9f);
                        sub.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
                        nBox.addView(sub);

                        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                        nlp.bottomMargin = (int) (5 * d);
                        body.addView(nBox, nlp);
                    }
                }
            } else {
                body.addView(makeStatsSectionHeader(host, "SILENT ACTIVE CHANNELS (0 REAL HITS)", d, pal));
                JSONArray silent = data.optJSONArray("silent");
                if (silent == null || silent.length() == 0) {
                    TextView em = new TextView(host);
                    em.setText("Every active channel received at least 1 hit in this range!");
                    em.setTextColor(pal[7]);
                    em.setTextSize(10.5f);
                    body.addView(em);
                } else {
                    for (int i = 0; i < silent.length(); i++) {
                        JSONObject grp = silent.optJSONObject(i);
                        if (grp == null) continue;
                        LinearLayout gBox = makeStatsBox(host, d, pal, 9, 7);
                        TextView gh = new TextView(host);
                        gh.setText(grp.optString("bank", "") + "  —  " + grp.optInt("count", 0) + " silent");
                        gh.setTextColor(pal[8]);
                        gh.setTextSize(10.5f);
                        gh.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                        gBox.addView(gh);

                        JSONArray chs = grp.optJSONArray("channels");
                        StringBuilder sb = new StringBuilder();
                        if (chs != null) {
                            for (int j = 0; j < chs.length(); j++) {
                                JSONObject ch = chs.optJSONObject(j);
                                if (ch == null) continue;
                                if (j > 0) sb.append("\n");
                                sb.append("CH").append(ch.optString("ch", ""))
                                  .append(" ").append(ch.optString("name", ""))
                                  .append(" (").append(ch.optString("freq", "")).append(")");
                                int dd = ch.optInt("dead", 0);
                                if (dd > 0) sb.append(" [").append(dd).append(" dead]");
                            }
                        }
                        TextView listTv = new TextView(host);
                        listTv.setText(sb.toString());
                        listTv.setTextColor(pal[7]);
                        listTv.setTextSize(9.2f);
                        listTv.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
                        listTv.setLineSpacing(2 * d, 1.0f);
                        LinearLayout.LayoutParams ltvLp = new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                        ltvLp.topMargin = (int) (4 * d);
                        gBox.addView(listTv, ltvLp);

                        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                        glp.bottomMargin = (int) (6 * d);
                        body.addView(gBox, glp);
                    }
                }
            }
            scroll.scrollTo(0, 0);
        };

        final Runnable fetchStats = () -> {
            final int mySeq = ++reqSeq[0];
            final int daysArg = curDays[0];
            curJson[0] = null;
            spanTv.setText("Loading " + (daysArg == 1 ? "TODAY" : (daysArg == 7 ? "7 DAYS" : "ALL TIME")) + " stats...");
            renderBody.run();
            final String hostIp = resolveStatsApiHost();
            if (hostIp.isEmpty()) {
                spanTv.setText("No server URL configured.");
                return;
            }
            executor.execute(() -> {
                HttpURLConnection c = null;
                try {
                    URL u = new URL("http://" + hostIp + ":5055/api/stats?days=" + daysArg);
                    c = (HttpURLConnection) u.openConnection();
                    c.setConnectTimeout(3500);
                    c.setReadTimeout(daysArg == 0 ? 12000 : 6500);
                    c.setUseCaches(false);
                    c.setRequestMethod("GET");
                    int code = c.getResponseCode();
                    if (code >= 200 && code < 400) {
                        StringBuilder sb = new StringBuilder();
                        try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                            String ln;
                            while ((ln = br.readLine()) != null) sb.append(ln);
                        }
                        final JSONObject parsed = new JSONObject(sb.toString());
                        mainHandler.post(() -> {
                            if (mySeq != reqSeq[0] || !dialog.isShowing()) return;
                            curJson[0] = parsed;
                            renderBody.run();
                        });
                    } else {
                        final int fc = code;
                        mainHandler.post(() -> {
                            if (mySeq != reqSeq[0] || !dialog.isShowing()) return;
                            spanTv.setText("Stats server returned HTTP " + fc);
                        });
                    }
                } catch (Exception ex) {
                    final String em = ex.getMessage() != null ? ex.getMessage() : "Unreachable";
                    mainHandler.post(() -> {
                        if (mySeq != reqSeq[0] || !dialog.isShowing()) return;
                        spanTv.setText("Could not reach :5055/api/stats (" + em + ")");
                    });
                } finally {
                    if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
                }
            });
        };

        for (int i = 0; i < 3; i++) {
            final int idx = i;
            rangeBtns[i].setOnClickListener(v -> {
                curDays[0] = rangeVals[idx];
                for (int j = 0; j < 3; j++) styleStatsPillBtn(rangeBtns[j], d, pal, j == idx);
                fetchStats.run();
            });
        }
        for (int i = 0; i < 5; i++) {
            final int idx = i;
            tabBtns[i].setOnClickListener(v -> {
                curTab[0] = tabKeys[idx];
                for (int j = 0; j < 5; j++) styleStatsPillBtn(tabBtns[j], d, pal, j == idx);
                renderBody.run();
            });
        }

        dialog.show();
        fetchStats.run();
    }

    private void showSetupDialog(boolean isFirstRun) {
        final String skinBase = resolveActiveSkinBaseId();
        final int[] pal = getActiveSkinPalette(skinBase);
        final float d = getResources().getDisplayMetrics().density;

        LinearLayout card = createThemedCardShell("CONNECTION SETUP", "NETWORK", pal);
        final Dialog dialog = createThemedModalDialog(card, !isFirstRun);

        TextView label1 = new TextView(this);
        label1.setText("LOCAL WI-FI URL");
        label1.setTextColor(pal[7]);
        label1.setTextSize(10f);
        label1.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        card.addView(label1);

        EditText localInput = new EditText(this);
        localInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        localInput.setHint("http://192.168.1.31:5000");
        localInput.setHintTextColor(pal[7]);
        localInput.setTextColor(pal[6]);
        localInput.setTextSize(13f);
        localInput.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        localInput.setSingleLine(true);
        localInput.setPadding((int) (12 * d), (int) (10 * d), (int) (12 * d), (int) (10 * d));
        GradientDrawable inBg1 = new GradientDrawable();
        inBg1.setColor(pal[9]);
        inBg1.setCornerRadius(8 * d);
        inBg1.setStroke((int) Math.max(1, 1.2f * d), pal[5]);
        localInput.setBackground(inBg1);
        localInput.setText(prefs.getString("local_url", ""));
        LinearLayout.LayoutParams inLp1 = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        inLp1.topMargin = (int) (5 * d);
        inLp1.bottomMargin = (int) (12 * d);
        card.addView(localInput, inLp1);

        TextView label2 = new TextView(this);
        label2.setText("TAILSCALE URL");
        label2.setTextColor(pal[7]);
        label2.setTextSize(10f);
        label2.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        card.addView(label2);

        EditText tsInput = new EditText(this);
        tsInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        tsInput.setHint("http://100.85.223.120:5000");
        tsInput.setHintTextColor(pal[7]);
        tsInput.setTextColor(pal[6]);
        tsInput.setTextSize(13f);
        tsInput.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        tsInput.setSingleLine(true);
        tsInput.setPadding((int) (12 * d), (int) (10 * d), (int) (12 * d), (int) (10 * d));
        GradientDrawable inBg2 = new GradientDrawable();
        inBg2.setColor(pal[9]);
        inBg2.setCornerRadius(8 * d);
        inBg2.setStroke((int) Math.max(1, 1.2f * d), pal[5]);
        tsInput.setBackground(inBg2);
        tsInput.setText(prefs.getString("tailscale_url", ""));
        LinearLayout.LayoutParams inLp2 = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        inLp2.topMargin = (int) (5 * d);
        inLp2.bottomMargin = (int) (14 * d);
        card.addView(tsInput, inLp2);

        Button saveBtn = createThemedActionButton("SAVE & CONNECT", pal[3], pal[4], pal[8], pal[8], pal[10]);
        saveBtn.setOnClickListener(v -> {
            String loc = normalizeUrl(localInput.getText().toString());
            String ts = normalizeUrl(tsInput.getText().toString());
            if (loc.isEmpty() && ts.isEmpty()) {
                Toast.makeText(this, "Please enter at least one URL", Toast.LENGTH_LONG).show();
                return;
            }
            dialog.dismiss();
            prefs.edit().putString("local_url", loc).putString("tailscale_url", ts).apply();
            connectSmart(loc, ts);
        });
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        saveLp.bottomMargin = (int) (8 * d);
        card.addView(saveBtn, saveLp);

        LinearLayout bottomRow = new LinearLayout(this);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        Button toolsBtn = createThemedActionButton("TOOLS & JSON", pal[3], pal[4], pal[5], pal[6], pal[10]);
        toolsBtn.setOnClickListener(v -> { dialog.dismiss(); showPresetsBackupMenu(); });
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        if (!isFirstRun) tLp.rightMargin = (int) (4 * d);
        bottomRow.addView(toolsBtn, tLp);

        if (!isFirstRun) {
            Button cancelBtn = createThemedActionButton("CANCEL", pal[3], pal[4], pal[5], pal[7], pal[10]);
            cancelBtn.setOnClickListener(v -> dialog.dismiss());
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            cLp.leftMargin = (int) (4 * d);
            bottomRow.addView(cancelBtn, cLp);
        }
        card.addView(bottomRow);

        dialog.show();
    }

    private Button makeOverlayButton(String label, int bgColor, int strokeColor, int textColor) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setAllCaps(true);
        btn.setTextColor(textColor);
        btn.setTextSize(12.5f);
        btn.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        float d = getResources().getDisplayMetrics().density;
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        gd.setCornerRadius(8 * d);
        gd.setStroke((int) Math.max(1, 1.5f * d), strokeColor);
        btn.setBackground(gd);
        int ph = (int) (14 * d);
        int pv = (int) (11 * d);
        btn.setPadding(ph, pv, ph, pv);
        btn.setFocusable(true);
        btn.setOnFocusChangeListener((v, hasFocus) -> {
            GradientDrawable cur = new GradientDrawable();
            cur.setColor(hasFocus ? Color.parseColor("#0C4A6E") : bgColor);
            cur.setCornerRadius(8 * d);
            cur.setStroke((int) Math.max(2, (hasFocus ? 3.5f : 1.5f) * d),
                    hasFocus ? Color.parseColor("#FACC15") : strokeColor);
            v.setBackground(cur);
            v.setScaleX(hasFocus ? 1.04f : 1.0f);
            v.setScaleY(hasFocus ? 1.04f : 1.0f);
        });
        return btn;
    }

    private void buildConnectionOverlay(FrameLayout root) {
        float d = getResources().getDisplayMetrics().density;
        connOverlay = new LinearLayout(this);
        connOverlay.setOrientation(LinearLayout.VERTICAL);
        connOverlay.setGravity(Gravity.CENTER);
        connOverlay.setBackgroundColor(Color.parseColor("#05070B"));
        int pad = (int) (26 * d);
        connOverlay.setPadding(pad, pad, pad, pad);
        connOverlay.setClickable(true);
        connOverlay.setFocusable(true);

        TextView title = new TextView(this);
        title.setText("PROSCAN // UBCD260DN");
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setTextSize(17f);
        title.setTextColor(Color.parseColor("#38BDF8"));
        title.setGravity(Gravity.CENTER);
        connOverlay.addView(title);

        connSpinner = new ProgressBar(this);
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams((int) (40 * d), (int) (40 * d));
        spLp.topMargin = (int) (18 * d);
        connOverlay.addView(connSpinner, spLp);

        connStatusText = new TextView(this);
        connStatusText.setText("Checking connection...");
        connStatusText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        connStatusText.setTextSize(13.5f);
        connStatusText.setTextColor(Color.parseColor("#F1F5F9"));
        connStatusText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = (int) (14 * d);
        connOverlay.addView(connStatusText, stLp);

        connDetailText = new TextView(this);
        connDetailText.setText("");
        connDetailText.setTypeface(Typeface.SANS_SERIF, Typeface.NORMAL);
        connDetailText.setTextSize(12.5f);
        connDetailText.setTextColor(Color.parseColor("#94A3B8"));
        connDetailText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams dtLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dtLp.topMargin = (int) (8 * d);
        connOverlay.addView(connDetailText, dtLp);

        connActionBox = new LinearLayout(this);
        connActionBox.setOrientation(LinearLayout.VERTICAL);
        connActionBox.setGravity(Gravity.CENTER_HORIZONTAL);
        connActionBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams abLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        abLp.topMargin = (int) (22 * d);
        connOverlay.addView(connActionBox, abLp);

        connOpenTailscaleBtn = makeOverlayButton("OPEN TAILSCALE & CONNECT", Color.parseColor("#0369A1"), Color.parseColor("#38BDF8"), Color.WHITE);
        connOpenTailscaleBtn.setOnClickListener(v -> openTailscaleAppForConnect());
        LinearLayout.LayoutParams fullBtnLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        fullBtnLp.bottomMargin = (int) (10 * d);
        connActionBox.addView(connOpenTailscaleBtn, fullBtnLp);

        Button retryBtn = makeOverlayButton("RETRY CONNECTION", Color.parseColor("#111827"), Color.parseColor("#475569"), Color.parseColor("#E2E8F0"));
        retryBtn.setOnClickListener(v -> {
            String loc = prefs.getString("local_url", "");
            String ts = prefs.getString("tailscale_url", "");
            connectSmart(loc, ts);
        });
        LinearLayout.LayoutParams retryLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        retryLp.bottomMargin = (int) (10 * d);
        connActionBox.addView(retryBtn, retryLp);

        LinearLayout offlineRow = new LinearLayout(this);
        offlineRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = (int) (10 * d);

        Button radBtn = makeOverlayButton("OPEN RADIO", Color.parseColor("#0F172A"), Color.parseColor("#22C55E"), Color.parseColor("#86EFAC"));
        radBtn.setOnClickListener(v -> openPlayerActivityMode("radio"));
        LinearLayout.LayoutParams halfL = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        halfL.rightMargin = (int) (5 * d);
        offlineRow.addView(radBtn, halfL);

        Button arcBtn = makeOverlayButton("OPEN ARCHIVE", Color.parseColor("#0F172A"), Color.parseColor("#F59E0B"), Color.parseColor("#FDE68A"));
        arcBtn.setOnClickListener(v -> openPlayerActivityMode("archive"));
        LinearLayout.LayoutParams halfR = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        halfR.leftMargin = (int) (5 * d);
        offlineRow.addView(arcBtn, halfR);
        connActionBox.addView(offlineRow, rowLp);

        Button setupBtn = makeOverlayButton("CONNECTION SETUP", Color.parseColor("#0B0F17"), Color.parseColor("#334155"), Color.parseColor("#94A3B8"));
        setupBtn.setOnClickListener(v -> showSetupDialog(false));
        connActionBox.addView(setupBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        root.addView(connOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
        ));
    }

    private void showConnectionOverlayProgress(final String status, final String detail) {
        mainHandler.post(() -> {
            if (connOverlay == null) return;
            isOfflineOverlayVisible = false;
            connOverlay.setVisibility(View.VISIBLE);
            connOverlay.bringToFront();
            if (connSpinner != null) connSpinner.setVisibility(View.VISIBLE);
            if (connStatusText != null) connStatusText.setText(status != null ? status : "Connecting...");
            if (connDetailText != null) {
                connDetailText.setText(detail != null ? detail : "");
                connDetailText.setVisibility((detail != null && !detail.isEmpty()) ? View.VISIBLE : View.GONE);
            }
            if (connActionBox != null) connActionBox.setVisibility(View.GONE);
        });
    }

    private void showConnectionOverlayOffline(final String status, final String detail, final boolean showTailscaleBtn) {
        mainHandler.post(() -> {
            if (connOverlay == null) return;
            isOfflineOverlayVisible = true;
            connOverlay.setVisibility(View.VISIBLE);
            connOverlay.bringToFront();
            if (connSpinner != null) connSpinner.setVisibility(View.GONE);
            if (connStatusText != null) connStatusText.setText(status != null ? status : "Scanner Offline");
            if (connDetailText != null) {
                connDetailText.setText(detail != null ? detail : "");
                connDetailText.setVisibility(View.VISIBLE);
            }
            if (connOpenTailscaleBtn != null) {
                connOpenTailscaleBtn.setVisibility(showTailscaleBtn ? View.VISIBLE : View.GONE);
            }
            if (connActionBox != null) connActionBox.setVisibility(View.VISIBLE);
        });
    }

    private void hideConnectionOverlay() {
        mainHandler.post(() -> {
            isOfflineOverlayVisible = false;
            waitingForTailscaleReturn = false;
            if (connOverlay != null) connOverlay.setVisibility(View.GONE);
        });
    }

    private boolean isVpnActive() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    for (Network net : cm.getAllNetworks()) {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                            return true;
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private boolean sendTailscaleConnectBroadcast() {
        try {
            usedTailscaleThisSession = true;
            Intent i = new Intent("com.tailscale.ipn.CONNECT_VPN");
            i.setComponent(new ComponentName("com.tailscale.ipn", "com.tailscale.ipn.IPNReceiver"));
            i.setPackage("com.tailscale.ipn");
            sendBroadcast(i);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean sendTailscaleDisconnectBroadcast() {
        try {
            Intent i = new Intent("com.tailscale.ipn.DISCONNECT_VPN");
            i.setComponent(new ComponentName("com.tailscale.ipn", "com.tailscale.ipn.IPNReceiver"));
            i.setPackage("com.tailscale.ipn");
            sendBroadcast(i);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void openTailscaleAppForConnect() {
        waitingForTailscaleReturn = true;
        sendTailscaleConnectBroadcast();
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage("com.tailscale.ipn");
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(launch);
                Toast.makeText(this, "Turn Tailscale ON, then switch back to ProScan", Toast.LENGTH_LONG).show();
                return;
            }
        } catch (Exception ignored) {}
        Toast.makeText(this, "Tailscale app not found — please install or enable Tailscale", Toast.LENGTH_LONG).show();
    }

    private Network findActiveWifiNetwork() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    for (Network net : cm.getAllNetworks()) {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                            return net;
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void connectSmart(final String localUrl, final String tailscaleUrl) {
        final int myAttempt = ++connectAttemptSeq;
        if (!localUrl.isEmpty() && tailscaleUrl.isEmpty()) {
            showConnectionOverlayProgress("Connecting via Local Wi-Fi...", localUrl);
            activeServerUrl = localUrl;
            webView.loadUrl(localUrl);
            maybeConsumePendingArchiveLaunch();
            return;
        }
        if (localUrl.isEmpty() && !tailscaleUrl.isEmpty()) {
            showConnectionOverlayProgress("Checking Tailscale...", tailscaleUrl);
        } else {
            showConnectionOverlayProgress("Checking Local Wi-Fi...", "Will switch to Tailscale automatically if away from home");
        }

        executor.execute(() -> {
            if (myAttempt != connectAttemptSeq) return;
            Network wifiNet = findActiveWifiNetwork();

            // 1. Only probe Local LAN IP when actually on Wi-Fi (saves ~5s on 4G/5G mobile data!)
            if (wifiNet != null && !localUrl.isEmpty()) {
                showConnectionOverlayProgress("Checking Local Wi-Fi...", localUrl);
                if (isUrlReachable(localUrl, 1500, wifiNet)) {
                    if (myAttempt != connectAttemptSeq) return;
                    mainHandler.post(() -> {
                        activeServerUrl = localUrl;
                        showConnectionOverlayProgress("Connected via Local Wi-Fi", "Loading scanner interface...");
                        webView.loadUrl(localUrl);
                        maybeConsumePendingArchiveLaunch();
                    });
                    return;
                }
            }

            // 2. Local failed or on mobile data -> try Tailscale (auto-starting VPN if currently OFF!)
            if (!tailscaleUrl.isEmpty()) {
                boolean vpnAlreadyOn = isVpnActive();
                if (vpnAlreadyOn) {
                    showConnectionOverlayProgress("Connecting via Tailscale...", tailscaleUrl);
                    if (isUrlReachable(tailscaleUrl, 2400, null)) {
                        if (myAttempt != connectAttemptSeq) return;
                        mainHandler.post(() -> {
                            activeServerUrl = tailscaleUrl;
                            showConnectionOverlayProgress("Connected via Tailscale", "Loading scanner interface...");
                            webView.loadUrl(tailscaleUrl);
                            maybeConsumePendingArchiveLaunch();
                        });
                        return;
                    }
                } else {
                    showConnectionOverlayProgress("Starting Tailscale VPN...", "Away from home — sending connect signal to Tailscale");
                    sendTailscaleConnectBroadcast();
                    long deadline = System.currentTimeMillis() + 6500L;
                    while (System.currentTimeMillis() < deadline) {
                        if (myAttempt != connectAttemptSeq) return;
                        try { Thread.sleep(750L); } catch (InterruptedException ignored) { break; }
                        if (isVpnActive()) {
                            showConnectionOverlayProgress("Tailscale Active — Connecting...", tailscaleUrl);
                            if (isUrlReachable(tailscaleUrl, 2200, null)) {
                                if (myAttempt != connectAttemptSeq) return;
                                mainHandler.post(() -> {
                                    activeServerUrl = tailscaleUrl;
                                    showConnectionOverlayProgress("Connected via Tailscale", "Loading scanner interface...");
                                    webView.loadUrl(tailscaleUrl);
                                    maybeConsumePendingArchiveLaunch();
                                });
                                return;
                            }
                        }
                    }
                }
            }

            if (myAttempt != connectAttemptSeq) return;
            boolean vpnNow = isVpnActive();
            if (!tailscaleUrl.isEmpty() && !vpnNow) {
                showConnectionOverlayOffline(
                        "Tailscale VPN Not Active",
                        "Away from home and Tailscale did not start in the background.\n\nTap 'Open Tailscale & Connect' below — ProScan will automatically connect as soon as you switch back — or open Radio / Archive offline.",
                        true
                );
            } else {
                showConnectionOverlayOffline(
                        "Scanner Server Unreachable",
                        "Could not reach ProScan on Local Wi-Fi or Tailscale.\nCheck that your PC & ProScan Web Server are running, or open Radio / Archive offline.",
                        !tailscaleUrl.isEmpty()
                );
            }
        });
    }

    private boolean isUrlReachable(String urlStr, int timeoutMs, Network boundNetwork) {
        try {
            URL u = new URL(urlStr);
            HttpURLConnection conn = (boundNetwork != null && Build.VERSION.SDK_INT >= 21)
                    ? (HttpURLConnection) boundNetwork.openConnection(u)
                    : (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setUseCaches(false);
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            conn.disconnect();
            if (code >= 200 && code < 500) return true;
        } catch (Exception ignored) {}

        Socket sock = null;
        try {
            URL u = new URL(urlStr);
            String host = u.getHost();
            int port = u.getPort() != -1 ? u.getPort() : (u.getProtocol().equalsIgnoreCase("https") ? 443 : 80);
            sock = (boundNetwork != null && Build.VERSION.SDK_INT >= 21)
                    ? boundNetwork.getSocketFactory().createSocket()
                    : new Socket();
            sock.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (sock != null) {
                try { sock.close(); } catch (Exception ignored) {}
            }
        }
    }

    private void hideSystemUI() {
        try {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
            );
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController ic = getWindow().getInsetsController();
                if (ic != null) {
                    ic.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    ic.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            }
        } catch (Exception ignored) {}
    }

    @Override
    protected void onResume() {
        super.onResume();
        try {
            if (sensorManager != null && tiltSensor != null) {
                sensorManager.registerListener(this, tiltSensor, SensorManager.SENSOR_DELAY_GAME);
            }
        } catch (Exception ignored) {}
        if (pendingApkInstallAfterPerm && Build.VERSION.SDK_INT >= 26 && getPackageManager().canRequestPackageInstalls()) {
            pendingApkInstallAfterPerm = false;
            mainHandler.postDelayed(this::launchPendingApkInstaller, 200L);
        }
        if (waitingForTailscaleReturn || (isOfflineOverlayVisible && isVpnActive())) {
            waitingForTailscaleReturn = false;
            String loc = prefs.getString("local_url", "");
            String ts = prefs.getString("tailscale_url", "");
            if (!loc.isEmpty() || !ts.isEmpty()) {
                connectSmart(loc, ts);
            }
        }
        if (webView != null) {
            webView.onResume();
            webView.resumeTimers();
            int resumedMeter = prefs.getInt("sig_meter_style", -1);
            boolean resumedWake = prefs.getBoolean("wake_lock_on", true);
            boolean resumedVoice = prefs.getBoolean("voice_readout_on", false);
            webView.evaluateJavascript(
                    "try{" +
                    "var dw=document.getElementById('device-wrapper');if(dw)dw.classList.remove('flipping-out');" +
                    (resumedMeter >= 0 ? "if(window.__applySigMeterStyle && window.__sigMeterStyle!==" + resumedMeter + "){window.__restoringLastLook=true;window.__applySigMeterStyle(" + resumedMeter + ",false);window.__restoringLastLook=false;}" : "") +
                    "var wb=document.getElementById('btn-wake-toggle');if(wb){isWakeLockActive=" + resumedWake + ";wb.classList.toggle('active'," + resumedWake + ");}" +
                    "if(window.__setVoiceReadoutState){window.__setVoiceReadoutState(" + resumedVoice + ",false,false);}" +
                    "if(window.__updateScannerBatteryHud)window.__updateScannerBatteryHud();" +
                    "if(window.__updateScannerConnHud)window.__updateScannerConnHud();" +
                    "if(window.__updateScannerRadioHud)window.__updateScannerRadioHud();" +
                    "if(window.__updateArchiveBadge)window.__updateArchiveBadge(" + unreadArchiveCount + ");" +
                    "if(window.__setBankProfilesState)window.__setBankProfilesState(" + JSONObject.quote(loadBankProfilesState().toString()) + ");" +
                    "}catch(e){}",
                    null
            );
            checkConnectionHealthAsync(true);
        }
    }

    @Override
    protected void onPause() {
        try {
            if (sensorManager != null) sensorManager.unregisterListener(this);
        } catch (Exception ignored) {}
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (!isTelevisionDevice() && !phoneAwayRevertTriggered && phoneLaunchAllApplied) {
            phoneAwayRevertTriggered = true;
            ProScanAutoMediaService.triggerAwayRevertAsync(getApplicationContext(), prefs, activeServerUrl);
        }
        AudioKeepAliveService.setMediaControlListener(null);
        mainHandler.removeCallbacks(periodicInjector);
        mainHandler.removeCallbacks(debouncedBtDisconnectCheck);
        mainHandler.removeCallbacks(btTapFlushRunnable);
        try { if (sensorManager != null) sensorManager.unregisterListener(this); } catch (Exception ignored) {}
        try { unregisterReceiver(noisyAudioReceiver); } catch (Exception ignored) {}
        try {
            if (connectivityManager != null && networkCallback != null && Build.VERSION.SDK_INT >= 24) {
                connectivityManager.unregisterNetworkCallback(networkCallback);
                networkCallback = null;
            }
        } catch (Exception ignored) {}
        try {
            if (audioManager != null && Build.VERSION.SDK_INT >= 23) {
                audioManager.unregisterAudioDeviceCallback(btDeviceCallback);
            }
        } catch (Exception ignored) {}
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUI();
    }

    private boolean isTelevisionDevice() {
        try {
            UiModeManager um = (UiModeManager) getSystemService(UI_MODE_SERVICE);
            if (um != null && um.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION) {
                return true;
            }
        } catch (Exception ignored) {}
        try {
            PackageManager pm = getPackageManager();
            if (pm != null && (pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
                    || pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
                    || pm.hasSystemFeature("amazon.hardware.fire_tv"))) {
                return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private String buildTvRemoteNavInstallJs() {
        return "(function(){"
                + "if(typeof window.__onTvRemoteKey==='function')return;"
                + "function ensureRing(){"
                + "  var host=document.body||document.documentElement;"
                + "  if(!host)return null;"
                + "  var ring=document.getElementById('tv-focus-ring');"
                + "  if(!ring){"
                + "    ring=document.createElement('div');"
                + "    ring.id='tv-focus-ring';"
                + "    ring.style.cssText='position:fixed;display:none;pointer-events:none;z-index:2147483647;border:4px solid #38bdf8;border-radius:10px;box-shadow:0 0 22px rgba(56,189,248,0.98),inset 0 0 0 2px #facc15;transition:all 80ms ease-out;box-sizing:border-box;';"
                + "    var lbl=document.createElement('div');"
                + "    lbl.id='tv-focus-lbl';"
                + "    lbl.style.cssText='position:absolute;left:50%;top:-26px;transform:translateX(-50%);background:#0284c7;color:#fff;font:900 12px/1.2 sans-serif;padding:3px 9px;border-radius:6px;white-space:nowrap;border:1.5px solid #facc15;box-shadow:0 4px 12px rgba(0,0,0,0.85);';"
                + "    ring.appendChild(lbl);"
                + "    host.appendChild(ring);"
                + "  }"
                + "  return ring;"
                + "}"
                + "window.__tvFocusEl=null;"
                + "function syncRing(el,flash){"
                + "  var rEl=ensureRing();"
                + "  var lEl=document.getElementById('tv-focus-lbl');"
                + "  if(!rEl)return;"
                + "  if(!el){rEl.style.display='none';return;}"
                + "  var r=el.getBoundingClientRect();"
                + "  if(r.width<6||r.height<6){rEl.style.display='none';return;}"
                + "  rEl.style.display='block';"
                + "  rEl.style.left=(r.left-3)+'px';"
                + "  rEl.style.top=(r.top-3)+'px';"
                + "  rEl.style.width=(r.width+6)+'px';"
                + "  rEl.style.height=(r.height+6)+'px';"
                + "  rEl.style.borderColor=flash?'#22c55e':'#38bdf8';"
                + "  if(lEl){"
                + "    var t=(el.innerText||el.value||el.title||el.id||'BUTTON').replace(/\\s+/g,' ').trim().slice(0,22);"
                + "    lEl.textContent='▶ '+(t||'SELECT');"
                + "    lEl.style.top=(r.top<36)?(r.height+8)+'px':'-26px';"
                + "  }"
                + "}"
                + "window.addEventListener('scroll',function(){if(window.__tvFocusEl)syncRing(window.__tvFocusEl,false);},true);"
                + "window.addEventListener('resize',function(){if(window.__tvFocusEl)syncRing(window.__tvFocusEl,false);});"
                + "window.__onTvRemoteKey=function(act){"
                + "  try{"
                + "    var sel='button,input[type=\"button\"],input[type=\"submit\"],input[type=\"password\"],input[type=\"text\"],[role=\"button\"],.btn';"
                + "    function collectVis(container){"
                + "      if(!container)return [];"
                + "      var arr=Array.prototype.slice.call(container.querySelectorAll(sel));"
                + "      return arr.filter(function(el){"
                + "        if(!el||el.disabled)return false;"
                + "        var cs=getComputedStyle(el);"
                + "        if(cs.display==='none'||cs.visibility==='hidden'||parseFloat(cs.opacity)<0.05)return false;"
                + "        var r=el.getBoundingClientRect();"
                + "        return r.width>8&&r.height>8&&r.bottom>0&&r.right>0;"
                + "      });"
                + "    }"
                + "    var modalIds=['proscan-login-panel','proscan-brand-panel','proscan-manual-panel'];"
                + "    var activeModal=null;"
                + "    for(var mi=0;mi<modalIds.length;mi++){"
                + "      var me=document.getElementById(modalIds[mi]);"
                + "      if(me&&!me.hidden){"
                + "        var mcs=getComputedStyle(me),mr=me.getBoundingClientRect();"
                + "        if(mcs.display!=='none'&&mcs.visibility!=='hidden'&&mr.width>20&&mr.height>20){activeModal=me;break;}"
                + "      }"
                + "    }"
                + "    if(activeModal&&activeModal.id==='proscan-login-panel'&&act!=='init'&&window.AndroidApp&&window.AndroidApp.openNativeLoginDialog){"
                + "      activeModal.hidden=true;window.AndroidApp.openNativeLoginDialog();return;"
                + "    }"
                + "    var vis=activeModal?collectVis(activeModal):[];"
                + "    if(!vis.length)vis=collectVis(document.getElementById('custom-scanner-ui')||document.body);"
                + "    if(!vis.length)vis=collectVis(document.body);"
                + "    if(!vis.length)return;"
                + "    var cur=window.__tvFocusEl;"
                + "    if(!cur||vis.indexOf(cur)===-1)cur=null;"
                + "    function pickDefault(){"
                + "      var pref=['btn-audio-toggle','btn-scan-main','btn-tools-open'];"
                + "      for(var k=0;k<pref.length;k++){var pe=document.getElementById(pref[k]);if(pe&&vis.indexOf(pe)!==-1)return pe;}"
                + "      return vis[0];"
                + "    }"
                + "    function setFocus(el){"
                + "      window.__tvFocusEl=el;"
                + "      if(el){try{el.scrollIntoView({block:'nearest',inline:'nearest'});}catch(e){} syncRing(el,false);}"
                + "    }"
                + "    if(act==='init'){if(!cur)setFocus(pickDefault());else syncRing(cur,false);return;}"
                + "    if(act==='ok'){"
                + "      if(!cur){setFocus(pickDefault());return;}"
                + "      syncRing(cur,true);"
                + "      setTimeout(function(){syncRing(cur,false);},200);"
                + "      var r=cur.getBoundingClientRect(),cx=r.left+r.width/2,cy=r.top+r.height/2;"
                + "      try{"
                + "        if(typeof PointerEvent==='function'){"
                + "          cur.dispatchEvent(new PointerEvent('pointerdown',{bubbles:true,cancelable:true,pointerId:1,button:0,buttons:1,clientX:cx,clientY:cy}));"
                + "          setTimeout(function(){"
                + "            try{cur.dispatchEvent(new PointerEvent('pointerup',{bubbles:true,cancelable:true,pointerId:1,button:0,buttons:0,clientX:cx,clientY:cy}));}catch(e){}"
                + "            try{cur.click();}catch(e){}"
                + "          },40);"
                + "        }else{cur.click();}"
                + "      }catch(e){try{cur.click();}catch(e2){}}"
                + "      return;"
                + "    }"
                + "    if(!cur){setFocus(pickDefault());return;}"
                + "    var cr=cur.getBoundingClientRect(),cx=cr.left+cr.width/2,cy=cr.top+cr.height/2;"
                + "    var best=null,bestScore=1e12;"
                + "    for(var i=0;i<vis.length;i++){"
                + "      var el=vis[i];if(el===cur)continue;"
                + "      var r=el.getBoundingClientRect(),ex=r.left+r.width/2,ey=r.top+r.height/2;"
                + "      var dx=ex-cx,dy=ey-cy,primary=0,cross=0;"
                + "      if(act==='right'){if(dx<=6)continue;primary=dx;cross=Math.abs(dy);}"
                + "      else if(act==='left'){if(dx>=-6)continue;primary=-dx;cross=Math.abs(dy);}"
                + "      else if(act==='down'){if(dy<=6)continue;primary=dy;cross=Math.abs(dx);}"
                + "      else if(act==='up'){if(dy>=-6)continue;primary=-dy;cross=Math.abs(dx);}"
                + "      else continue;"
                + "      var sc=primary+cross*2.4;"
                + "      if(sc<bestScore){bestScore=sc;best=el;}"
                + "    }"
                + "    if(!best){"
                + "      var idx=vis.indexOf(cur),step=(act==='right'||act==='down')?1:-1;"
                + "      best=vis[(idx+step+vis.length)%vis.length];"
                + "    }"
                + "    if(best)setFocus(best);"
                + "  }catch(e){}"
                + "};"
                + "})();";
    }

    private void dispatchJsRemoteKey(final String action) {
        if (webView == null) return;
        final String js = buildTvRemoteNavInstallJs()
                + "try{if(typeof window.__onTvRemoteKey==='function')window.__onTvRemoteKey("
                + JSONObject.quote(action) + ");}catch(e){}";
        webView.evaluateJavascript(js, null);
    }

    private void showTvMenuOrExitDialog() {
        new AlertDialog.Builder(this)
                .setTitle("ProScan Interface (Fire TV)")
                .setMessage("Choose an option:")
                .setPositiveButton("Exit ProScan", (d, w) -> closeAndExitApp())
                .setNeutralButton("Tools Menu", (d, w) -> showPresetsBackupMenu())
                .setNegativeButton("Cancel", null)
                .show();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event != null) {
            int code = event.getKeyCode();
            int action = event.getAction();
            boolean isDpadOrNav = (code == KeyEvent.KEYCODE_DPAD_LEFT
                    || code == KeyEvent.KEYCODE_DPAD_RIGHT
                    || code == KeyEvent.KEYCODE_DPAD_UP
                    || code == KeyEvent.KEYCODE_DPAD_DOWN
                    || code == KeyEvent.KEYCODE_DPAD_CENTER
                    || (code == KeyEvent.KEYCODE_ENTER && isTelevisionDevice()));
            boolean isMediaShortcut = (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                    || code == KeyEvent.KEYCODE_MEDIA_PLAY
                    || code == KeyEvent.KEYCODE_MEDIA_PAUSE
                    || code == KeyEvent.KEYCODE_MENU
                    || code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                    || code == KeyEvent.KEYCODE_MEDIA_REWIND);

            if (code == KeyEvent.KEYCODE_MENU) {
                if (action == KeyEvent.ACTION_DOWN) showPresetsBackupMenu();
                return true;
            }
            if (!isOfflineOverlayVisible && (isDpadOrNav || isMediaShortcut)) {
                if (action == KeyEvent.ACTION_UP) {
                    return true;
                }
                if (action == KeyEvent.ACTION_DOWN) {
                    if (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                            || code == KeyEvent.KEYCODE_MEDIA_PLAY
                            || code == KeyEvent.KEYCODE_MEDIA_PAUSE) {
                        toggleScannerAudioFromBt();
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_MENU) {
                        showPresetsBackupMenu();
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) {
                        executeMappedMediaAction("scanner_hold");
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_MEDIA_REWIND) {
                        executeMappedMediaAction("scanner_scan");
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT) { dispatchJsRemoteKey("left"); return true; }
                    if (code == KeyEvent.KEYCODE_DPAD_RIGHT) { dispatchJsRemoteKey("right"); return true; }
                    if (code == KeyEvent.KEYCODE_DPAD_UP) { dispatchJsRemoteKey("up"); return true; }
                    if (code == KeyEvent.KEYCODE_DPAD_DOWN) { dispatchJsRemoteKey("down"); return true; }
                    if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
                        dispatchJsRemoteKey("ok");
                        return true;
                    }
                }
            }
            if (action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_BACK && isTelevisionDevice()) {
                if (isOfflineOverlayVisible) {
                    showTvMenuOrExitDialog();
                    return true;
                }
                if (webView != null) {
                    webView.evaluateJavascript(
                            "(function(){var ids=['proscan-login-panel','proscan-brand-panel','proscan-manual-panel'];" +
                            "for(var i=0;i<ids.length;i++){var el=document.getElementById(ids[i]);if(el&&!el.hidden){el.hidden=true;return 'closed';}}return 'open';})();",
                            val -> {
                                if (val == null || !val.contains("closed")) {
                                    showTvMenuOrExitDialog();
                                }
                            }
                    );
                    return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void onBackPressed() {
        if (isTelevisionDevice()) {
            showTvMenuOrExitDialog();
        } else {
            showSetupDialog(false);
        }
    }
}
