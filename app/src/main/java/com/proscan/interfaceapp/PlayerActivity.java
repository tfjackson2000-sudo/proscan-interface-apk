package com.proscan.interfaceapp;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.TimePickerDialog;
import android.content.BroadcastReceiver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaPlayer;
import android.media.audiofx.Equalizer;
import android.media.audiofx.Visualizer;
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
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PlayerActivity extends Activity implements SensorEventListener {

    private static final int REQ_LOAD_RADIO_JSON = 902;
    private static volatile PlayerActivity sActivePlayerInstance = null;

    public static void refreshTtsVoiceFromPrefsStatic() {
        PlayerActivity inst = sActivePlayerInstance;
        if (inst != null && inst.tts != null) {
            MainActivity.applySavedTtsVoiceToEngine(inst.tts, inst.prefs);
        }
    }

    public static void syncRadioVolumeStatic(final int pct) {
        final PlayerActivity inst = sActivePlayerInstance;
        if (inst == null) return;
        final int cPct = Math.max(0, Math.min(100, pct));
        inst.mainHandler.post(() -> {
            if (inst.playerWeb != null) {
                inst.playerWeb.evaluateJavascript(
                        "try{window.__radioVolPct=" + cPct + ";if(window.__webRadioAudio)window.__webRadioAudio.volume=" + (cPct / 100.0) + ";if(window.__isBroadcastRadioMode){var sk=document.getElementById('seek-slider');if(sk)sk.value=" + cPct + ";var tt=document.getElementById('time-tot');if(tt)tt.innerText='" + cPct + "%';}}catch(e){}",
                        null
                );
            }
        });
    }

    public static void applyLiveAudioSlidersStatic(final int eqPct, final int nrPct) {
        final PlayerActivity inst = sActivePlayerInstance;
        if (inst == null) return;
        final int cEq = Math.max(0, Math.min(100, eqPct));
        final int cNr = Math.max(0, Math.min(100, nrPct));
        final int nrLvl = (cNr <= 0) ? 0 : (cNr >= 75 ? 2 : 1);
        final int mode = (nrLvl << 1) | (cEq > 0 ? 1 : 0);
        inst.archiveEqPct = cEq;
        inst.archiveNrPct = cNr;
        inst.archiveDspMode = mode;
        if (mode > 0) {
            inst.lastActiveArchiveDspMode = mode;
            if (inst.prefs != null) inst.prefs.edit().putInt("archive_last_active_dsp_mode", mode).apply();
        }
        inst.clarityFilterEnabled = mode > 0;
        inst.mainHandler.post(() -> {
            if (inst.playerWeb != null) {
                inst.playerWeb.evaluateJavascript(
                        "try{if(window.__syncArchiveDspBtn)window.__syncArchiveDspBtn(" + mode + "," + cEq + "," + cNr + ");}catch(e){}",
                        null
                );
            }
        });
    }
    private static final String GDRIVE_ROOT_FOLDER_ID = "1gToQyY6YPOk_3muiQSY5WLy7jTSvXbTv";
    private WebView playerWeb;
    private SharedPreferences prefs;
    private AudioManager audioManager;
    private SensorManager sensorManager;
    private Sensor tiltSensor;
    private float smoothTiltX = 0f;
    private float smoothTiltY = 0f;
    private long lastTiltPushMs = 0L;

    private AudioFocusRequest audioFocusRequest = null;
    private PowerManager.WakeLock cpuWakeLock = null;
    private WifiManager.WifiLock wifiLock = null;
    private boolean wakeLockOn = true;
    private String serverBaseUrl = "";
    private String initialStartMode = "archive";
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ExecutorService audioFetchExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService liveStreamTapExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private TextToSpeech tts = null;
    private boolean ttsReady = false;
    private String lastSpokenCaption = "";
    private long lastSpokenCaptionMs = 0L;
    private MediaPlayer nativePlayer = null;
    private volatile ArchiveDspAudioTrack dspTrackPlayer = null;
    private Equalizer speechEqualizer = null;
    private Visualizer audioVisualizer = null;
    private volatile float liveVisualizerLevel = -1f;
    private volatile long lastVisualizerUpdateMs = 0L;
    private volatile float visAdaptiveMax = 22f;
    private volatile float liveStreamTapLevel = -1f;
    private volatile long lastStreamTapUpdateMs = 0L;
    private volatile boolean clarityFilterEnabled = false;
    private volatile int archiveDspMode = 0;
    private volatile int lastActiveArchiveDspMode = 0;
    private volatile int archiveEqPct = 75;
    private volatile int archiveNrPct = 55;
    private boolean isFetchingDrive = false;
    private boolean isLiveRadioStream = false;
    private String activeLiveRadioUrl = "";
    private volatile int currentStreamReqId = 0;
    private float[] currentEnvelope = new float[0];
    private boolean bedroomLampOn = false;

    private final AudioManager.OnAudioFocusChangeListener focusChangeListener = focusChange -> {
        if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
            if (MainActivity.PriorityRadioEngine.isUserRequestedPlay()) {
                MainActivity.PriorityRadioEngine.recoverAfterInterruption(PlayerActivity.this, prefs);
            }
        }
    };

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event == null || event.values == null || event.values.length < 2 || playerWeb == null) return;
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

        playerWeb.evaluateJavascript(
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
            actionLabel = bedroomLampOn ? "Bedroom Lights: ON" : "Bedroom Lights: OFF";
        } else {
            bedroomLampOn = !bedroomLampOn;
            targetUrl = !offUrl.isEmpty() ? offUrl : onUrl;
            actionLabel = "Bedroom Lights: Triggered";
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
                    mainHandler.post(() -> Toast.makeText(PlayerActivity.this, "Routine HTTP " + code, Toast.LENGTH_SHORT).show());
                }
            } catch (Exception e) {
                mainHandler.post(() -> Toast.makeText(PlayerActivity.this, "Routine failed: " + e.getMessage(), Toast.LENGTH_SHORT).show());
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
                    Toast.makeText(PlayerActivity.this, "Smart Control Saved! Hold TOOLS to trigger.", Toast.LENGTH_SHORT).show();
                })
                .setNeutralButton("Test Now", (d, w) -> {
                    prefs.edit()
                            .putString("alexa_lamp_off_url", offInput.getText().toString().trim())
                            .putString("alexa_lamp_on_url", onInput.getText().toString().trim())
                            .apply();
                    triggerAlexaWebhook(false);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private synchronized void setupEqualizer(int audioSessionId) {
        releaseEqualizer();
        try {
            speechEqualizer = new Equalizer(0, audioSessionId);
            speechEqualizer.setEnabled(clarityFilterEnabled);
            if (clarityFilterEnabled) {
                configureSpeechBands(speechEqualizer);
            }
        } catch (Exception ignored) {}
        setupVisualizer(audioSessionId);
    }

    private synchronized void setupVisualizer(int audioSessionId) {
        releaseVisualizer();
        try {
            visAdaptiveMax = 22f;
            audioVisualizer = new Visualizer(audioSessionId);
            int[] range = Visualizer.getCaptureSizeRange();
            int capSize = range != null && range.length > 0 ? Math.min(256, Math.max(range[0], 128)) : 128;
            audioVisualizer.setCaptureSize(capSize);
            audioVisualizer.setDataCaptureListener(new Visualizer.OnDataCaptureListener() {
                @Override
                public void onWaveFormDataCapture(Visualizer visualizer, byte[] waveform, int samplingRate) {
                    if (waveform == null || waveform.length == 0) return;
                    double sumSq = 0;
                    int peak = 0;
                    for (byte b : waveform) {
                        int centered = (b & 0xFF) - 128;
                        int abs = Math.abs(centered);
                        if (abs > peak) peak = abs;
                        sumSq += centered * centered;
                    }
                    double rms = Math.sqrt(sumSq / waveform.length);
                    float combined = (float) ((rms * 0.65) + (peak * 0.35));
                    if (peak <= 1 && rms < 0.8) {
                        liveVisualizerLevel = 0.02f;
                        lastVisualizerUpdateMs = System.currentTimeMillis();
                        return;
                    }
                    if (combined > visAdaptiveMax) {
                        visAdaptiveMax = combined;
                    } else {
                        visAdaptiveMax = Math.max(14f, visAdaptiveMax * 0.996f);
                    }
                    float noiseFloor = visAdaptiveMax * 0.08f;
                    float norm;
                    if (combined <= noiseFloor) {
                        norm = 0.02f;
                    } else {
                        norm = (combined - noiseFloor) / Math.max(4f, (visAdaptiveMax * 0.88f) - noiseFloor);
                        norm = (float) Math.pow(Math.min(1f, Math.max(0f, norm)), 0.78);
                        norm = Math.min(0.98f, Math.max(0.03f, norm));
                    }
                    liveVisualizerLevel = norm;
                    lastVisualizerUpdateMs = System.currentTimeMillis();
                }

                @Override
                public void onFftDataCapture(Visualizer visualizer, byte[] fft, int samplingRate) {}
            }, Visualizer.getMaxCaptureRate() / 2, true, false);
            audioVisualizer.setEnabled(true);
        } catch (Exception ignored) {
            liveVisualizerLevel = -1f;
        }
    }

    private synchronized void releaseVisualizer() {
        liveVisualizerLevel = -1f;
        lastVisualizerUpdateMs = 0L;
        if (audioVisualizer != null) {
            try { audioVisualizer.setEnabled(false); } catch (Exception ignored) {}
            try { audioVisualizer.release(); } catch (Exception ignored) {}
            audioVisualizer = null;
        }
    }

    private void configureSpeechBands(Equalizer eq) {
        if (eq == null) return;
        try {
            short bands = eq.getNumberOfBands();
            short[] range = eq.getBandLevelRange();
            short minEq = range[0];
            short maxEq = range[1];
            for (short i = 0; i < bands; i++) {
                int hz = eq.getCenterFreq(i) / 1000;
                if (hz < 320) {
                    eq.setBandLevel(i, (short) Math.max(minEq, -700));
                } else if (hz >= 1000 && hz <= 3600) {
                    eq.setBandLevel(i, (short) Math.min(maxEq, 650));
                } else if (hz > 4500) {
                    eq.setBandLevel(i, (short) Math.max(minEq, -600));
                } else {
                    eq.setBandLevel(i, (short) 0);
                }
            }
        } catch (Exception ignored) {}
    }

    private synchronized void releaseEqualizer() {
        releaseVisualizer();
        if (speechEqualizer != null) {
            try { speechEqualizer.release(); } catch (Exception ignored) {}
            speechEqualizer = null;
        }
    }
    private synchronized void acquirePlaybackLocks() {
        try {
            if (audioManager != null) {
                if (Build.VERSION.SDK_INT >= 26) {
                    if (audioFocusRequest == null) {
                        audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                                .setAudioAttributes(new AudioAttributes.Builder()
                                        .setUsage(AudioAttributes.USAGE_MEDIA)
                                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                        .build())
                                .setAcceptsDelayedFocusGain(true)
                                .setWillPauseWhenDucked(false)
                                .setOnAudioFocusChangeListener(focusChangeListener, mainHandler)
                                .build();
                    }
                    audioManager.requestAudioFocus(audioFocusRequest);
                } else {
                    audioManager.requestAudioFocus(focusChangeListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
                }
            }
            if (cpuWakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    cpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "proscan:player_cpu_lock");
                    cpuWakeLock.setReferenceCounted(false);
                }
            }
            if (cpuWakeLock != null && !cpuWakeLock.isHeld()) {
                cpuWakeLock.acquire(12 * 60 * 60 * 1000L);
            }
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    int mode = Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL;
                    wifiLock = wm.createWifiLock(mode, "proscan:player_wifi_lock");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) {
                wifiLock.acquire();
            }
            Intent svc = new Intent(this, AudioKeepAliveService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
        } catch (Exception ignored) {}
    }

    private synchronized void releasePlaybackLocks() {
        if (MainActivity.PriorityRadioEngine.isRadioPlaying()) return;
        try {
            if (audioManager != null) {
                if (Build.VERSION.SDK_INT >= 26 && audioFocusRequest != null) {
                    audioManager.abandonAudioFocusRequest(audioFocusRequest);
                } else {
                    audioManager.abandonAudioFocus(focusChangeListener);
                }
            }
            if (cpuWakeLock != null && cpuWakeLock.isHeld()) cpuWakeLock.release();
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {}
    }

    private void forceStopAllPlayerAudioOnDisconnect() {
        ArchiveDspAudioTrack curTrack = dspTrackPlayer;
        boolean wasPlaying = isLiveRadioStream
                || MainActivity.PriorityRadioEngine.isRadioPlaying()
                || (curTrack != null && curTrack.isPlaying())
                || (nativePlayer != null && nativePlayer.isPlaying());
        MainActivity.PriorityRadioEngine.stopStation();
        stopNativePlayer();
        Runnable killWebAudio = () -> {
            stopNativePlayer();
            if (playerWeb != null) {
                playerWeb.evaluateJavascript(
                        "try{if(window.__stopAllRadioAndNativeAudio)window.__stopAllRadioAndNativeAudio();" +
                        "if(typeof setPlayingUI==='function')setPlayingUI(false);" +
                        "if(typeof renderPlaylist==='function')renderPlaylist();}catch(e){}",
                        null
                );
            }
        };
        mainHandler.post(killWebAudio);
        mainHandler.postDelayed(killWebAudio, 200);
        mainHandler.postDelayed(killWebAudio, 500);
        if (wasPlaying) {
            mainHandler.post(() -> Toast.makeText(PlayerActivity.this, "Headphones disconnected — Stream stopped", Toast.LENGTH_SHORT).show());
        }
    }

    private final BroadcastReceiver noisyAudioReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            if (isInitialStickyBroadcast()) return;
            String act = intent.getAction();
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(act)
                    || (Intent.ACTION_HEADSET_PLUG.equals(act) && intent.getIntExtra("state", -1) == 0)) {
                forceStopAllPlayerAudioOnDisconnect();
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
                forceStopAllPlayerAudioOnDisconnect();
            } else if (MainActivity.PriorityRadioEngine.isUserRequestedPlay()) {
                MainActivity.PriorityRadioEngine.recoverAfterInterruption(PlayerActivity.this, prefs);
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
                    if (MainActivity.PriorityRadioEngine.isUserRequestedPlay()) {
                        mainHandler.postDelayed(() -> MainActivity.PriorityRadioEngine.recoverAfterInterruption(PlayerActivity.this, prefs), 600L);
                    }
                    break;
                }
            }
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
            if (removedDevices == null) return;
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
            if (hasExternalHeadphoneOutput()) return;
            mainHandler.removeCallbacks(debouncedBtDisconnectCheck);
            mainHandler.postDelayed(debouncedBtDisconnectCheck, 1500L);
        }
    };

    private final Runnable progressTicker = new Runnable() {
        @Override
        public void run() {
            try {
                boolean radioRunning = isLiveRadioStream;
                ArchiveDspAudioTrack curTrack = dspTrackPlayer;
                boolean trackRunning = !isLiveRadioStream && curTrack != null && curTrack.isPlaying();
                boolean archiveRunning = trackRunning || (!isLiveRadioStream && nativePlayer != null && nativePlayer.isPlaying());
                if (playerWeb != null && (radioRunning || archiveRunning)) {
                    int sec = 0, tot = 0;
                    float prog = 0.5f, level = 0.04f;
                    long now = System.currentTimeMillis();
                    boolean hasLiveVis = (liveVisualizerLevel >= 0f && (now - lastVisualizerUpdateMs) < 450);
                    boolean hasStreamTap = (liveStreamTapLevel >= 0f && (now - lastStreamTapUpdateMs) < 550);

                    if (radioRunning) {
                        sec = (int) ((now / 1000) % 3600);
                        tot = 3600;
                        prog = (sec % 60) / 60f;
                        if (hasLiveVis && liveVisualizerLevel > 0.025f) {
                            level = liveVisualizerLevel;
                        } else if (hasStreamTap) {
                            level = liveStreamTapLevel;
                        } else if (hasLiveVis) {
                            level = liveVisualizerLevel;
                        }
                    } else {
                        int posMs = trackRunning ? curTrack.getCurrentPositionMs() : (nativePlayer != null ? nativePlayer.getCurrentPosition() : 0);
                        int durMs = Math.max(1, trackRunning ? curTrack.getDurationMs() : (nativePlayer != null ? nativePlayer.getDuration() : 1));
                        sec = posMs / 1000;
                        tot = Math.max(1, durMs / 1000);
                        prog = Math.min(1f, Math.max(0f, (float) posMs / (float) durMs));
                        if (currentEnvelope.length > 0) {
                            float exactIdx = prog * (currentEnvelope.length - 1);
                            int idx0 = Math.min(currentEnvelope.length - 1, Math.max(0, (int) exactIdx));
                            int idx1 = Math.min(currentEnvelope.length - 1, idx0 + 1);
                            float frac = exactIdx - idx0;
                            level = currentEnvelope[idx0] * (1f - frac) + currentEnvelope[idx1] * frac;
                        } else if (hasLiveVis) {
                            level = liveVisualizerLevel;
                        }
                    }
                    playerWeb.evaluateJavascript("if(window.onNativeTelemetry)window.onNativeTelemetry(" + sec + "," + tot + "," + prog + "," + level + ");", null);
                    mainHandler.postDelayed(this, 50);
                }
            } catch (Exception ignored) {}
        }
    };

    private final Runnable autoSyncRunnable = new Runnable() {
        @Override
        public void run() {
            loadLiveGoogleDriveRecordings();
            mainHandler.postDelayed(this, 12000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        hideSystemUI();

        if (Build.VERSION.SDK_INT >= 23) {
            try {
                if (checkSelfPermission("android.permission.RECORD_AUDIO") != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{"android.permission.RECORD_AUDIO"}, 102);
                }
            } catch (Exception ignored) {}
        }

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
        wakeLockOn = prefs.getBoolean("wake_lock_on", true);
        clarityFilterEnabled = prefs.getBoolean("clarity_filter_on", false);
        archiveDspMode = prefs.contains("archive_dsp_mode")
                ? Math.max(0, Math.min(5, prefs.getInt("archive_dsp_mode", 0)))
                : (clarityFilterEnabled ? 1 : 0);
        archiveEqPct = Math.max(0, Math.min(100, prefs.getInt("dsp_eq_pct", 75)));
        archiveNrPct = Math.max(0, Math.min(100, prefs.getInt("nr_strength_pct", 55)));
        lastActiveArchiveDspMode = Math.max(0, Math.min(5, prefs.getInt("archive_last_active_dsp_mode", archiveDspMode)));

        MainActivity.PriorityRadioEngine.setStationChangeListener((url, name, playing, reason) -> {
            isLiveRadioStream = playing;
            activeLiveRadioUrl = playing ? url : "";
            if (playerWeb != null) {
                final String qUrl = JSONObject.quote(url != null ? url : "");
                final String qName = JSONObject.quote(name != null ? name : "");
                final String qReason = JSONObject.quote(reason != null ? reason : "");
                playerWeb.evaluateJavascript(
                        "try{" +
                        "window.__activeRadioUrl=" + qUrl + ";" +
                        "if(Array.isArray(window.__radioStations)){" +
                        "  var rIdx=window.__radioStations.findIndex(function(s){return s && s.url===" + qUrl + ";});" +
                        "  if(rIdx>=0)window.__radioIdx=rIdx;" +
                        "}" +
                        "if(typeof setPlayingUI==='function')setPlayingUI(" + playing + ");" +
                        "var ro=document.getElementById('track-main-readout');" +
                        "if(ro){ro.innerText=" + (playing ? ("'ROUTINE: '+" + qName) : "'ROUTINE: RADIO STOPPED'") + ";}" +
                        "if(typeof renderPlaylist==='function')renderPlaylist();" +
                        "}catch(e){}",
                        null
                );
            }
        });

        serverBaseUrl = getIntent().getStringExtra("server_url");
        if (serverBaseUrl == null) serverBaseUrl = "";
        serverBaseUrl = serverBaseUrl.replaceAll("/+$", "");

        initialStartMode = getIntent().getStringExtra("start_mode");
        if (initialStartMode == null) initialStartMode = "archive";

        sActivePlayerInstance = this;
        try {
            tts = new TextToSpeech(getApplicationContext(), status -> {
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    MainActivity.applySavedTtsVoiceToEngine(tts, prefs);
                    tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                        @Override public void onStart(String utteranceId) { MainActivity.PriorityRadioEngine.onTtsSpeechStateChanged(prefs, true); }
                        @Override public void onDone(String utteranceId) { MainActivity.PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false); }
                        @Override public void onError(String utteranceId) { MainActivity.PriorityRadioEngine.onTtsSpeechStateChanged(prefs, false); }
                    });
                    ttsReady = true;
                }
            });
        } catch (Exception ignored) {}

        playerWeb = new WebView(this) {
            @Override
            public void setKeepScreenOn(boolean keepScreenOn) {
                super.setKeepScreenOn(wakeLockOn);
            }
            @Override
            protected void onWindowVisibilityChanged(int visibility) {
                super.onWindowVisibilityChanged(View.VISIBLE);
            }
        };
        playerWeb.setBackgroundColor(Color.BLACK);
        applyPlayerWakeLock(wakeLockOn);

        WebSettings s = playerWeb.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setAllowFileAccess(true);

        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(playerWeb, true);

        playerWeb.addJavascriptInterface(new PlayerBridge(), "PlayerBridge");
        playerWeb.setWebChromeClient(new WebChromeClient());
        playerWeb.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                injectReactiveDecksAndTheme();
                loadLiveGoogleDriveRecordings();
                mainHandler.removeCallbacks(autoSyncRunnable);
                mainHandler.postDelayed(autoSyncRunnable, 12000);
            }
        });

        setContentView(playerWeb);
        playerWeb.loadUrl("file:///android_asset/player_ui.html");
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
                if (ic != null) {
                    ic.show(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                }
            }
        } catch (Exception ignored) {}
    }

    private void applyPlayerWakeLock(boolean keepOn) {
        wakeLockOn = keepOn;
        if (prefs != null) prefs.edit().putBoolean("wake_lock_on", keepOn).apply();
        if (keepOn) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (playerWeb != null) playerWeb.setKeepScreenOn(true);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (playerWeb != null) playerWeb.setKeepScreenOn(false);
        }
    }

    private void saveRadioStationsJsonToDownloads(String stationsJson, boolean showToast) {
        try {
            prefs.edit().putString("radio_stations_json", stationsJson).apply();
            if (!showToast) return;
            JSONArray arr = new JSONArray(stationsJson);
            byte[] bytes = arr.toString(2).getBytes(StandardCharsets.UTF_8);
            boolean written = false;

            if (Build.VERSION.SDK_INT >= 29) {
                Uri collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);

                try {
                    Cursor c = getContentResolver().query(
                            collection,
                            new String[]{MediaStore.MediaColumns._ID},
                            MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?",
                            new String[]{"proscan_radio_stations%"},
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
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, "proscan_radio_stations.json");
                values.put(MediaStore.MediaColumns.MIME_TYPE, "application/json");
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                values.put(MediaStore.MediaColumns.IS_PENDING, 1);

                Uri targetUri = getContentResolver().insert(collection, values);
                if (targetUri != null) {
                    OutputStream os = getContentResolver().openOutputStream(targetUri, "w");
                    if (os != null) {
                        os.write(bytes);
                        os.close();
                        written = true;
                    }
                    values.clear();
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    getContentResolver().update(targetUri, values, null, null);
                }
            }

            if (!written) {
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                if (!dir.exists()) dir.mkdirs();
                File file = new File(dir, "proscan_radio_stations.json");
                if (file.exists()) file.delete();
                FileOutputStream fos = new FileOutputStream(file);
                fos.write(bytes);
                fos.close();
                written = true;
            }

            if (written) {
                Toast.makeText(this, "Saved to Downloads/proscan_radio_stations.json", Toast.LENGTH_SHORT).show();
            }
        } catch (Exception e) {
            if (showToast) {
                Toast.makeText(this, "Save error: " + e.getMessage(), Toast.LENGTH_SHORT).show();
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_LOAD_RADIO_JSON && resultCode == RESULT_OK && data != null && data.getData() != null) {
            try {
                InputStream is = getContentResolver().openInputStream(data.getData());
                if (is != null) {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) sb.append(line);
                    reader.close();
                    String raw = sb.toString().trim();
                    String stationsArrayStr = raw;
                    if (raw.startsWith("{")) {
                        JSONObject obj = new JSONObject(raw);
                        if (obj.has("web_storage")) {
                            stationsArrayStr = obj.getJSONObject("web_storage").optString("proscan_radio_stations_v3", "");
                        } else if (obj.has("stations")) {
                            stationsArrayStr = obj.optString("stations", "[]");
                        }
                    }
                    JSONArray rawArr = new JSONArray(stationsArrayStr);
                    JSONArray cleanArr = new JSONArray();
                    for (int i = 0; i < rawArr.length(); i++) {
                        JSONObject item = rawArr.optJSONObject(i);
                        if (item != null) {
                            String name = item.optString("name", "").trim();
                            String url = item.optString("url", "").trim();
                            if (!name.isEmpty() && !url.isEmpty()) {
                                JSONObject cleanItem = new JSONObject();
                                cleanItem.put("name", name);
                                cleanItem.put("url", url);
                                cleanArr.put(cleanItem);
                            }
                        }
                    }
                    if (cleanArr.length() > 0) {
                        prefs.edit().putString("radio_stations_json", cleanArr.toString()).apply();
                        final String safeArr = JSONObject.quote(cleanArr.toString());
                        if (playerWeb != null) {
                            playerWeb.evaluateJavascript("if(window.onNativeStationsJsonLoaded)window.onNativeStationsJsonLoaded(" + safeArr + ");", null);
                        }
                        Toast.makeText(this, "Loaded " + cleanArr.length() + " Radio Stations from JSON!", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, "No valid stations found in JSON", Toast.LENGTH_SHORT).show();
                    }
                }
            } catch (Exception e) {
                Toast.makeText(this, "Invalid Radio Stations JSON file", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private int countActiveRadioRoutines() {
        int active = 0;
        try {
            JSONArray arr = new JSONArray(prefs.getString("radio_routines_json", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.optJSONObject(i);
                if (r != null && r.optBoolean("enabled", true)) active++;
            }
        } catch (Exception ignored) {}
        return active;
    }

    private String formatRoutineDaysShort(JSONArray days) {
        if (days == null || days.length() == 0) return "No days";
        boolean[] has = new boolean[8];
        for (int i = 0; i < days.length(); i++) {
            int d = days.optInt(i, -1);
            if (d >= 1 && d <= 7) has[d] = true;
        }
        boolean wkdays = has[Calendar.MONDAY] && has[Calendar.TUESDAY] && has[Calendar.WEDNESDAY]
                && has[Calendar.THURSDAY] && has[Calendar.FRIDAY];
        boolean wkends = has[Calendar.SATURDAY] && has[Calendar.SUNDAY];
        if (wkdays && wkends) return "Every day";
        if (wkdays && !has[Calendar.SATURDAY] && !has[Calendar.SUNDAY]) return "Mon-Fri";
        if (wkends && !has[Calendar.MONDAY] && !has[Calendar.TUESDAY] && !has[Calendar.WEDNESDAY]
                && !has[Calendar.THURSDAY] && !has[Calendar.FRIDAY]) return "Sat-Sun";
        int[] order = new int[]{Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY, Calendar.SATURDAY, Calendar.SUNDAY};
        String[] labels = new String[]{"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < order.length; i++) {
            if (has[order[i]]) {
                if (sb.length() > 0) sb.append(",");
                sb.append(labels[i]);
            }
        }
        return sb.length() > 0 ? sb.toString() : "No days";
    }

    private JSONArray loadSavedRadioStationsArray() {
        try {
            String raw = prefs.getString("radio_stations_json", "[]");
            if (raw != null && raw.trim().startsWith("[")) {
                return new JSONArray(raw);
            }
        } catch (Exception ignored) {}
        return new JSONArray();
    }

    private JSONArray loadRadioRoutinesArray() {
        try {
            String raw = prefs.getString("radio_routines_json", "[]");
            if (raw != null && raw.trim().startsWith("[")) {
                return new JSONArray(raw);
            }
        } catch (Exception ignored) {}
        return new JSONArray();
    }

    private void saveRadioRoutinesArray(JSONArray arr) {
        prefs.edit().putString("radio_routines_json", arr.toString()).apply();
        MainActivity.PriorityRadioEngine.clearRoutineFireHistory();
    }

    private void showRadioRoutinesDialog() {
        final JSONArray routines = loadRadioRoutinesArray();
        final String[] labels = new String[routines.length()];
        for (int i = 0; i < routines.length(); i++) {
            JSONObject r = routines.optJSONObject(i);
            if (r == null) {
                labels[i] = "(Invalid routine)";
                continue;
            }
            boolean en = r.optBoolean("enabled", true);
            String tm = String.format(Locale.UK, "%02d:%02d", r.optInt("hour", 1), r.optInt("minute", 0));
            String daysStr = formatRoutineDaysShort(r.optJSONArray("days"));
            String ifName = r.optString("ifStationName", "").trim();
            String ifDesc = ifName.isEmpty() ? "Any station" : ifName;
            String act = r.optString("action", "switch");
            String toDesc = "stop".equalsIgnoreCase(act)
                    ? "Stop Radio"
                    : r.optString("toStationName", "Station");
            labels[i] = (en ? "ON  " : "OFF ") + tm + " (" + daysStr + ")\nIf " + ifDesc + " -> " + toDesc;
        }

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("Radio Routines (" + routines.length() + ")");

        if (routines.length() == 0) {
            b.setMessage("No routines yet.\n\nTap '+ Add Routine' to automatically switch stations (e.g. talkSPORT -> BBC Radio 5 Live at 01:00 Mon-Fri) or stop radio at a set time.");
        } else {
            b.setItems(labels, (d, which) -> {
                final JSONObject sel = routines.optJSONObject(which);
                if (sel == null) return;
                boolean currentlyOn = sel.optBoolean("enabled", true);
                String[] opts = new String[]{
                        currentlyOn ? "Disable Routine" : "Enable Routine",
                        "Edit Routine",
                        "Delete Routine"
                };
                new AlertDialog.Builder(PlayerActivity.this)
                        .setTitle(labels[which].replace("\n", " | "))
                        .setItems(opts, (d2, actIdx) -> {
                            try {
                                if (actIdx == 0) {
                                    sel.put("enabled", !currentlyOn);
                                    saveRadioRoutinesArray(routines);
                                    Toast.makeText(PlayerActivity.this, !currentlyOn ? "Routine Enabled" : "Routine Disabled", Toast.LENGTH_SHORT).show();
                                    showRadioRoutinesDialog();
                                } else if (actIdx == 1) {
                                    openAddOrEditRoutineDialog(which, sel);
                                } else if (actIdx == 2) {
                                    JSONArray next = new JSONArray();
                                    for (int k = 0; k < routines.length(); k++) {
                                        if (k != which) next.put(routines.opt(k));
                                    }
                                    saveRadioRoutinesArray(next);
                                    Toast.makeText(PlayerActivity.this, "Routine Deleted", Toast.LENGTH_SHORT).show();
                                    showRadioRoutinesDialog();
                                }
                            } catch (Exception ignored) {}
                        })
                        .setNegativeButton("Back", (d2, w2) -> showRadioRoutinesDialog())
                        .show();
            });
        }

        b.setPositiveButton("+ Add Routine", (d, w) -> openAddOrEditRoutineDialog(-1, null));
        b.setNegativeButton("Close", null);
        b.show();
    }

    private void openAddOrEditRoutineDialog(final int editIdx, final JSONObject existing) {
        final JSONArray stations = loadSavedRadioStationsArray();
        final List<String> stNames = new ArrayList<>();
        final List<String> stUrls = new ArrayList<>();
        for (int i = 0; i < stations.length(); i++) {
            JSONObject s = stations.optJSONObject(i);
            if (s == null) continue;
            String n = s.optString("name", "").trim();
            String u = s.optString("url", "").trim();
            if (!n.isEmpty() && !u.isEmpty()) {
                stNames.add(n);
                stUrls.add(u);
            }
        }

        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        ScrollView sv = new ScrollView(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(pad, pad, pad, pad);
        sv.addView(layout);

        final CheckBox enabledCb = new CheckBox(this);
        enabledCb.setText("Routine Active (Enabled)");
        enabledCb.setChecked(existing == null || existing.optBoolean("enabled", true));
        layout.addView(enabledCb);

        final int[] chosenTime = new int[]{
                existing != null ? existing.optInt("hour", 1) : 1,
                existing != null ? existing.optInt("minute", 0) : 0
        };
        final Button timeBtn = new Button(this);
        timeBtn.setText(String.format(Locale.UK, "Time: %02d:%02d  (Tap to change)", chosenTime[0], chosenTime[1]));
        timeBtn.setOnClickListener(v -> {
            new TimePickerDialog(PlayerActivity.this, (view, hourOfDay, minute) -> {
                chosenTime[0] = hourOfDay;
                chosenTime[1] = minute;
                timeBtn.setText(String.format(Locale.UK, "Time: %02d:%02d  (Tap to change)", hourOfDay, minute));
            }, chosenTime[0], chosenTime[1], true).show();
        });
        layout.addView(timeBtn);

        TextView daysHdr = new TextView(this);
        daysHdr.setText("\nDays (morning/date when time hits):");
        layout.addView(daysHdr);

        final int[] dayValues = new int[]{
                Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
                Calendar.THURSDAY, Calendar.FRIDAY, Calendar.SATURDAY, Calendar.SUNDAY
        };
        final String[] dayNames = new String[]{"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};
        final CheckBox[] dayCbs = new CheckBox[7];

        boolean[] initDays = new boolean[]{true, true, true, true, true, false, false}; // Default Mon-Fri
        if (existing != null) {
            initDays = new boolean[7];
            JSONArray dArr = existing.optJSONArray("days");
            if (dArr != null) {
                for (int i = 0; i < dArr.length(); i++) {
                    int dv = dArr.optInt(i, -1);
                    for (int j = 0; j < 7; j++) {
                        if (dayValues[j] == dv) initDays[j] = true;
                    }
                }
            }
        }

        LinearLayout presetRow = new LinearLayout(this);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        Button wkBtn = new Button(this); wkBtn.setText("Weekdays");
        Button weBtn = new Button(this); weBtn.setText("Weekends");
        Button allBtn = new Button(this); allBtn.setText("Every Day");
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        presetRow.addView(wkBtn, btnLp);
        presetRow.addView(weBtn, btnLp);
        presetRow.addView(allBtn, btnLp);
        layout.addView(presetRow);

        LinearLayout dayRow1 = new LinearLayout(this);
        dayRow1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout dayRow2 = new LinearLayout(this);
        dayRow2.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < 7; i++) {
            dayCbs[i] = new CheckBox(this);
            dayCbs[i].setText(dayNames[i]);
            dayCbs[i].setChecked(initDays[i]);
            LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i < 4) dayRow1.addView(dayCbs[i], cbLp);
            else dayRow2.addView(dayCbs[i], cbLp);
        }
        layout.addView(dayRow1);
        layout.addView(dayRow2);

        wkBtn.setOnClickListener(v -> { for (int i = 0; i < 7; i++) dayCbs[i].setChecked(i < 5); });
        weBtn.setOnClickListener(v -> { for (int i = 0; i < 7; i++) dayCbs[i].setChecked(i >= 5); });
        allBtn.setOnClickListener(v -> { for (int i = 0; i < 7; i++) dayCbs[i].setChecked(true); });

        TextView daysNote = new TextView(this);
        daysNote.setText("Tip: 01:00 Mon-Fri triggers on Monday to Friday mornings.");
        daysNote.setTextSize(11f);
        layout.addView(daysNote);

        // Condition: If Playing
        TextView ifHdr = new TextView(this);
        ifHdr.setText("\nOnly if currently playing:");
        layout.addView(ifHdr);

        final List<String> ifLabels = new ArrayList<>();
        final List<String> ifCondNames = new ArrayList<>();
        final List<String> ifCondUrls = new ArrayList<>();
        ifLabels.add("Any playing station");
        ifCondNames.add("");
        ifCondUrls.add("");
        for (int i = 0; i < stNames.size(); i++) {
            ifLabels.add(stNames.get(i));
            ifCondNames.add(stNames.get(i));
            ifCondUrls.add(stUrls.get(i));
        }

        final Spinner ifSpinner = new Spinner(this);
        ArrayAdapter<String> ifAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, ifLabels);
        ifSpinner.setAdapter(ifAdapter);

        int initIfIdx = 0;
        if (existing != null) {
            String exIfUrl = existing.optString("ifStationUrl", "");
            String exIfName = existing.optString("ifStationName", "");
            for (int i = 1; i < ifCondUrls.size(); i++) {
                if ((!exIfUrl.isEmpty() && exIfUrl.equalsIgnoreCase(ifCondUrls.get(i)))
                        || (!exIfName.isEmpty() && exIfName.equalsIgnoreCase(ifCondNames.get(i)))) {
                    initIfIdx = i;
                    break;
                }
            }
        } else {
            // Smart default for new routine: pre-select talkSPORT if present in saved stations
            for (int i = 1; i < ifCondNames.size(); i++) {
                String low = ifCondNames.get(i).toLowerCase(Locale.ROOT);
                if (low.contains("talksport") || low.contains("talk sport")) {
                    initIfIdx = i;
                    break;
                }
            }
        }
        ifSpinner.setSelection(initIfIdx);
        layout.addView(ifSpinner);

        // Action: Then Switch To / Stop Radio
        TextView actHdr = new TextView(this);
        actHdr.setText("\nThen do:");
        layout.addView(actHdr);

        final List<String> actLabels = new ArrayList<>();
        final List<String> actTypes = new ArrayList<>();
        final List<String> actNames = new ArrayList<>();
        final List<String> actUrls = new ArrayList<>();
        for (int i = 0; i < stNames.size(); i++) {
            actLabels.add("Switch to: " + stNames.get(i));
            actTypes.add("switch");
            actNames.add(stNames.get(i));
            actUrls.add(stUrls.get(i));
        }
        actLabels.add("Stop Radio (Sleep)");
        actTypes.add("stop");
        actNames.add("Stop Radio");
        actUrls.add("");

        final Spinner actSpinner = new Spinner(this);
        ArrayAdapter<String> actAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, actLabels);
        actSpinner.setAdapter(actAdapter);

        int initActIdx = actLabels.size() - 1;
        if (existing != null) {
            String exAct = existing.optString("action", "switch");
            if ("stop".equalsIgnoreCase(exAct)) {
                initActIdx = actLabels.size() - 1;
            } else {
                String exToUrl = existing.optString("toStationUrl", "");
                String exToName = existing.optString("toStationName", "");
                for (int i = 0; i < actUrls.size() - 1; i++) {
                    if ((!exToUrl.isEmpty() && exToUrl.equalsIgnoreCase(actUrls.get(i)))
                            || (!exToName.isEmpty() && exToName.equalsIgnoreCase(actNames.get(i)))) {
                        initActIdx = i;
                        break;
                    }
                }
            }
        } else if (stNames.size() > 0) {
            initActIdx = 0;
            // Smart default for new routine: pre-select BBC Radio 5 Live if present
            for (int i = 0; i < stNames.size(); i++) {
                String low = stNames.get(i).toLowerCase(Locale.ROOT);
                if (low.contains("5 live") || low.contains("radio 5") || low.contains("5live")) {
                    initActIdx = i;
                    break;
                }
            }
        }
        actSpinner.setSelection(initActIdx);
        layout.addView(actSpinner);

        AlertDialog.Builder dlg = new AlertDialog.Builder(this)
                .setTitle(editIdx >= 0 ? "Edit Radio Routine" : "New Radio Routine")
                .setView(sv)
                .setPositiveButton("Save Routine", (d, w) -> {
                    try {
                        JSONArray pickedDays = new JSONArray();
                        for (int i = 0; i < 7; i++) {
                            if (dayCbs[i].isChecked()) pickedDays.put(dayValues[i]);
                        }
                        if (pickedDays.length() == 0) {
                            Toast.makeText(PlayerActivity.this, "Select at least one day", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        int ifPos = Math.max(0, ifSpinner.getSelectedItemPosition());
                        int actPos = Math.max(0, actSpinner.getSelectedItemPosition());
                        JSONObject item = new JSONObject();
                        item.put("id", (existing != null && existing.has("id")) ? existing.optString("id") : ("r_" + System.currentTimeMillis()));
                        item.put("enabled", enabledCb.isChecked());
                        item.put("hour", chosenTime[0]);
                        item.put("minute", chosenTime[1]);
                        item.put("days", pickedDays);
                        item.put("ifStationName", ifCondNames.get(ifPos));
                        item.put("ifStationUrl", ifCondUrls.get(ifPos));
                        item.put("action", actTypes.get(actPos));
                        item.put("toStationName", actNames.get(actPos));
                        item.put("toStationUrl", actUrls.get(actPos));

                        JSONArray all = loadRadioRoutinesArray();
                        if (editIdx >= 0 && editIdx < all.length()) {
                            all.put(editIdx, item);
                        } else {
                            all.put(item);
                        }
                        saveRadioRoutinesArray(all);
                        Toast.makeText(PlayerActivity.this, "Radio Routine Saved!", Toast.LENGTH_SHORT).show();
                        showRadioRoutinesDialog();
                    } catch (Exception e) {
                        Toast.makeText(PlayerActivity.this, "Could not save routine", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Cancel", (d, w) -> showRadioRoutinesDialog());

        if (editIdx >= 0) {
            dlg.setNeutralButton("Delete", (d, w) -> {
                JSONArray all = loadRadioRoutinesArray();
                JSONArray next = new JSONArray();
                for (int k = 0; k < all.length(); k++) {
                    if (k != editIdx) next.put(all.opt(k));
                }
                saveRadioRoutinesArray(next);
                Toast.makeText(PlayerActivity.this, "Routine Deleted", Toast.LENGTH_SHORT).show();
                showRadioRoutinesDialog();
            });
        }
        dlg.show();
    }

    private void showStationMenuDialog(final int curIdx, final String curName, final String curUrl) {
        int activeRoutines = countActiveRadioRoutines();
        String routineLabel = activeRoutines > 0
                ? "Radio Routines (" + activeRoutines + " active)"
                : "Radio Routines (Auto-Switch / Sleep)";
        String[] items = new String[]{
                routineLabel,
                "+ Add New Station",
                "Edit Selected (" + (curName != null && !curName.isEmpty() ? curName : "None") + ")",
                "Save Stations JSON to Downloads (proscan_radio_stations.json)",
                "Load Stations JSON from Downloads"
        };
        new AlertDialog.Builder(this)
                .setTitle("Radio Station Manager")
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        showRadioRoutinesDialog();
                    } else if (which == 1) {
                        openAddOrEditStationDialog(-1, "", "");
                    } else if (which == 2) {
                        if (curIdx >= 0 && curName != null && !curName.isEmpty()) {
                            openAddOrEditStationDialog(curIdx, curName, curUrl);
                        } else {
                            openAddOrEditStationDialog(-1, "", "");
                        }
                    } else if (which == 3) {
                        if (playerWeb != null) {
                            playerWeb.evaluateJavascript("if(window.PlayerBridge)window.PlayerBridge.saveStationsJson(JSON.stringify(window.__radioStations), true);", null);
                        }
                    } else if (which == 4) {
                        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("*/*");
                        startActivityForResult(intent, REQ_LOAD_RADIO_JSON);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
    private void injectReactiveDecksAndTheme() {
        String backupJson = prefs.getString("last_backup_json", "");
        String safeBackup = JSONObject.quote(backupJson);
        String savedStationsJson = prefs.getString("radio_stations_json", "");
        String safeStations = JSONObject.quote(savedStationsJson);
        boolean wakePref = prefs.getBoolean("wake_lock_on", true);
        int nativeMeterStyle = prefs.getInt("sig_meter_style", -1);
        int nativeArchiveDeckIdx = prefs.getInt("archive_deck_idx", -1);
        int nativeRadioDeckIdx = prefs.getInt("radio_deck_idx", -1);
        boolean openInRadio = "radio".equalsIgnoreCase(initialStartMode);
        String activeBgRadioUrl = JSONObject.quote(MainActivity.PriorityRadioEngine.getActiveStationUrl());
        boolean isBgRadioPlaying = MainActivity.PriorityRadioEngine.isRadioPlaying();
        int initialRadioVolPct = MainActivity.PriorityRadioEngine.getRadioVolumePct(prefs);

        StringBuilder js = new StringBuilder();
        js.append("(function(){\n");
        js.append("  try {\n");
        js.append("    var raw = ").append(safeBackup).append(";\n");
        js.append("    if (raw) {\n");
        js.append("      var b = JSON.parse(raw);\n");
        js.append("      if (b.web_storage) {\n");
        js.append("        Object.keys(b.web_storage).forEach(function(k){ localStorage.setItem(k, b.web_storage[k]); });\n");
        js.append("        var sIdx = parseInt(localStorage.getItem('proscan_skin_index')||'0',10)||0;\n");
        js.append("        var dIdx = parseInt(localStorage.getItem('proscan_display_index')||'0',10)||0;\n");
        js.append("        var bIdx = parseInt(localStorage.getItem('proscan_bg_index')||'0',10)||0;\n");
        js.append("        var allSkinIds = ['neumorphic','plastic','neublackyellow','whiteline','tron','neongreen','amber','ham','nokia','retro','yellow','blue','green','red','armycamo','desertcamo','metal','silver','carbon','titanium','bakelite','wood','milspec','copper','pure-black','shiny-black','matte-black','gunmetal-ice'];\n");
        js.append("        var activeSkinId = (localStorage.getItem('proscan_active_skin_id_v1') || '').trim();\n");
        js.append("        var fsPref = localStorage.getItem('proscan_fullscreen_skin_v1');\n");
        js.append("        var isFsSkin = (fsPref !== null) ? (fsPref === 'true') : ((sIdx % 2) === 1);\n");
        js.append("        if (activeSkinId.indexOf('fs-') === 0) { activeSkinId = activeSkinId.slice(3); isFsSkin = true; }\n");
        js.append("        if (!activeSkinId) activeSkinId = allSkinIds[Math.floor(sIdx / 2) % allSkinIds.length] || 'neumorphic';\n");
        js.append("        document.documentElement.setAttribute('data-skin', activeSkinId);\n");
        js.append("        document.documentElement.setAttribute('data-fullscreen-skin', isFsSkin ? 'true' : 'false');\n");
        js.append("        if (typeof dispIds !== 'undefined') document.documentElement.setAttribute('data-display', dispIds[dIdx % dispIds.length]);\n");
        js.append("        if (typeof bgIds !== 'undefined') document.documentElement.setAttribute('data-bg', bgIds[bIdx % bgIds.length]);\n");
        js.append("        var texList = ['crt','matrix','lcdgrid','vfd','mesh','glass','clean','cracked','glitch','cracked-glitch'];\n");
        js.append("        var dTexIdx = parseInt(localStorage.getItem('proscan_disp_tex_v1') || '-1', 10);\n");
        js.append("        var dTex = (dTexIdx >= 0 && dTexIdx < texList.length) ? texList[dTexIdx] : localStorage.getItem('proscan_disp_tex');\n");
        js.append("        if (dTex) document.documentElement.setAttribute('data-disp-tex', dTex);\n");
        js.append("      }\n");
        js.append("    }\n");
        js.append("    var nativeSt = ").append(safeStations).append(";\n");
        js.append("    if (nativeSt && nativeSt.length > 2) localStorage.setItem('proscan_radio_stations_v3', nativeSt);\n");
        js.append("  } catch(e) {}\n");

        js.append("  var nameHdr = document.querySelector('.screen-log-header span:last-child');\n");
        js.append("  if (nameHdr) nameHdr.innerText = 'NAME';\n");

        js.append("  var st = document.createElement('style');\n");
        js.append("  st.textContent = '' +\n");
        js.append("    'html{--gloss-deg:125deg;--gloss-pos:38%;--tilt-x:0px;--tilt-y:0px;--shine-x:50%;--shine-y:28%;--rim-ang:135deg;--btn-hl-x:0px;--btn-hl-y:1px;}' +\n");
        js.append("    '@keyframes smoothFadeIn{0%{opacity:0;}100%{opacity:1;}}' +\n");
        js.append("    '@keyframes crtWhiteBeamCollapse{0%{opacity:0;transform:translate(-50%,-50%) scale(1,35);border-radius:0;}16%{opacity:1;transform:translate(-50%,-50%) scale(1,1.4);border-radius:2px;}46%{opacity:1;transform:translate(-50%,-50%) scale(0.92,0.65);border-radius:999px;}76%{opacity:1;transform:translate(-50%,-50%) scale(0.014,1.35);border-radius:50%;}92%{opacity:0.9;transform:translate(-50%,-50%) scale(0.006,0.6);border-radius:50%;}100%{opacity:0;transform:translate(-50%,-50%) scale(0,0);border-radius:50%;}}' +\n");
        js.append("    'html.tv-shutting-down .scanner-display{background:#000000!important;border-color:#0a0a0a!important;box-shadow:inset 0 0 24px #000000!important;transition:none!important;}' +\n");
        js.append("    'html.tv-shutting-down .scanner-display > *{opacity:0!important;visibility:hidden!important;transition:none!important;animation:none!important;}' +\n");
        js.append("    'html.tv-shutting-down .scanner-display::after{content:\"\"!important;position:absolute!important;left:50%!important;top:50%!important;width:96%!important;height:3px!important;background:#fff!important;box-shadow:0 0 8px #fff,0 0 18px rgba(255,255,255,0.95),0 0 32px rgba(200,230,255,0.75)!important;z-index:99!important;pointer-events:none!important;animation:crtWhiteBeamCollapse 0.48s cubic-bezier(0.4,0,0.2,1) forwards!important;}' +\n");
        js.append("    '#device-wrapper{width:95%!important;max-height:94dvh!important;animation:smoothFadeIn 0.25s ease-out forwards;transition:opacity 0.2s ease!important;}' +\n");
        js.append("    '#device-wrapper.fading-out{opacity:0!important;}' +\n");
        js.append("    '#custom-scanner-ui{padding:16px 16px!important;gap:8px!important;position:relative!important;}' +\n");

        /* Realistic Directional Skin/Chassis Specular Sheen & Rim Catchlight */
        js.append("    '#custom-scanner-ui::after{content:\"\"!important;position:absolute!important;inset:0!important;pointer-events:none!important;z-index:25!important;border-radius:inherit!important;' +\n");
        js.append("      'background:radial-gradient(ellipse 68% 42% at var(--shine-x,50%) var(--shine-y,28%),rgba(255,255,255,0.16) 0%,rgba(255,255,255,0.06) 38%,transparent 72%),' +\n");
        js.append("      'linear-gradient(var(--rim-ang,135deg),rgba(255,255,255,0.14) 0%,transparent 28%,transparent 72%,rgba(255,255,255,0.07) 100%)!important;' +\n");
        js.append("      'box-shadow:inset var(--btn-hl-x,0px) var(--btn-hl-y,1px) 1.5px rgba(255,255,255,0.28),inset calc(var(--btn-hl-x,0px) * -1) -1px 2px rgba(0,0,0,0.65)!important;}' +\n");

        /* Tilt-Reactive Top/Side Bevel Catchlight on Physical Keypad Buttons */
        js.append("    '.btn{position:relative!important;overflow:hidden!important;}' +\n");
        js.append("    '.btn::after{content:\"\"!important;position:absolute!important;inset:0!important;border-radius:inherit!important;pointer-events:none!important;' +\n");
        js.append("      'background:radial-gradient(circle at var(--shine-x,50%) 0%,rgba(255,255,255,0.20) 0%,transparent 68%)!important;' +\n");
        js.append("      'box-shadow:inset var(--btn-hl-x,0px) var(--btn-hl-y,1px) 0.8px rgba(255,255,255,0.32)!important;}' +\n");

        /* Subtle Curved Corner Glass Reflections (No Center Glare Stripe!) */
        js.append("    'html[data-disp-tex=\"glass\"] .scanner-display::after{content:\"\"!important;position:absolute!important;inset:0!important;pointer-events:none!important;z-index:18!important;border-radius:inherit!important;opacity:1!important;' +\n");
        js.append("      'background:radial-gradient(ellipse 36% 26% at calc(11% + var(--tilt-x,0px) * 0.45) calc(12% + var(--tilt-y,0px) * 0.45),rgba(255,255,255,0.24) 0%,rgba(255,255,255,0.11) 42%,rgba(255,255,255,0.02) 68%,transparent 78%),' +\n");
        js.append("      'radial-gradient(ellipse 30% 22% at calc(89% + var(--tilt-x,0px) * 0.35) calc(88% + var(--tilt-y,0px) * 0.35),rgba(255,255,255,0.15) 0%,rgba(255,255,255,0.06) 45%,transparent 74%),' +\n");
        js.append("      'radial-gradient(circle at center,transparent 74%,rgba(0,0,0,0.22) 100%)!important;' +\n");
        js.append("      'box-shadow:inset var(--btn-hl-x,0px) var(--btn-hl-y,1px) 1.5px rgba(255,255,255,0.34),inset 0 0 10px rgba(255,255,255,0.04)!important;}' +\n");

        js.append("    'html[data-skin=\"whiteline\"]{--ui-bg:radial-gradient(circle at 50% 12%,#26292e 0%,#121417 65%,#070809 100%)!important;--btn-bg:linear-gradient(180deg,#2e3238 0%,#181a1e 55%,#0d0e11 100%)!important;--btn-color:#ffffff!important;--btn-active-color:#38bdf8!important;--btn-border:1px solid rgba(255,255,255,0.75)!important;--btn-radius:7px!important;--btn-shadow:0 3px 0 #94a3b8,0 4px 6px rgba(0,0,0,0.85),inset 0 1px 1px rgba(255,255,255,0.45)!important;--btn-shadow-active:0 0 0 #94a3b8,inset 0 2px 5px rgba(0,0,0,0.9)!important;--btn-active-transform:translateY(2px)!important;}' +\n");
        js.append("    'html[data-skin=\"tron\"]{--ui-bg:radial-gradient(circle at 50% 12%,#0c2e36 0%,#06161a 65%,#02080a 100%)!important;--btn-bg:linear-gradient(180deg,#103c47 0%,#071f26 55%,#031014 100%)!important;--btn-color:#00ffff!important;--btn-active-color:#ffffff!important;--btn-border:1px solid #00ffff!important;--btn-radius:7px!important;--btn-shadow:0 3px 0 #008b8b,0 4px 7px rgba(0,0,0,0.85),inset 0 1px 1px rgba(180,255,255,0.45)!important;--btn-shadow-active:0 0 0 #008b8b,inset 0 2px 5px rgba(0,0,0,0.9)!important;--btn-active-transform:translateY(2px)!important;}' +\n");
        js.append("    'html[data-skin=\"neongreen\"]{--ui-bg:radial-gradient(circle at 50% 12%,#11330d 0%,#081906 65%,#030a02 100%)!important;--btn-bg:linear-gradient(180deg,#184212 0%,#0b2108 55%,#051104 100%)!important;--btn-color:#39ff14!important;--btn-active-color:#ffffff!important;--btn-border:1px solid #39ff14!important;--btn-radius:7px!important;--btn-shadow:0 3px 0 #1b8a08,0 4px 7px rgba(0,0,0,0.85),inset 0 1px 1px rgba(190,255,180,0.45)!important;--btn-shadow-active:0 0 0 #1b8a08,inset 0 2px 5px rgba(0,0,0,0.9)!important;--btn-active-transform:translateY(2px)!important;}' +\n");
        js.append("    'html[data-skin=\"amber\"]{--ui-bg:radial-gradient(circle at 50% 12%,#332406 0%,#1a1203 65%,#0a0701 100%)!important;--btn-bg:linear-gradient(180deg,#422f08 0%,#211704 55%,#120c02 100%)!important;--btn-color:#ffb000!important;--btn-active-color:#ffffff!important;--btn-border:1px solid #ffb000!important;--btn-radius:7px!important;--btn-shadow:0 3px 0 #996900,0 4px 7px rgba(0,0,0,0.85),inset 0 1px 1px rgba(255,230,170,0.45)!important;--btn-shadow-active:0 0 0 #996900,inset 0 2px 5px rgba(0,0,0,0.9)!important;--btn-active-transform:translateY(2px)!important;}' +\n");

        /* FULL-SCREEN MODE FOR ANY SKIN (Synced with MainActivity) */
        js.append("    'html[data-fullscreen-skin=\"true\"], html[data-fullscreen-skin=\"true\"] body, html[data-skin^=\"fs-\"], html[data-skin^=\"fs-\"] body{background:#000000!important;}' +\n");
        js.append("    'html[data-fullscreen-skin=\"true\"] #device-wrapper, html[data-skin^=\"fs-\"] #device-wrapper{width:100vw!important;max-width:100vw!important;height:100dvh!important;max-height:100dvh!important;margin:0!important;padding:0!important;border-radius:0!important;box-shadow:none!important;}' +\n");
        js.append("    'html[data-fullscreen-skin=\"true\"] #device-wrapper::before, html[data-skin^=\"fs-\"] #device-wrapper::before{display:none!important;}' +\n");
        js.append("    'html[data-fullscreen-skin=\"true\"] #custom-scanner-ui, html[data-skin^=\"fs-\"] #custom-scanner-ui{width:100%!important;height:100%!important;border:none!important;border-radius:0!important;box-shadow:none!important;padding:24px 20px!important;justify-content:space-between!important;}' +\n");
        js.append("    'html[data-fullscreen-skin=\"true\"] #custom-scanner-ui::after, html[data-skin^=\"fs-\"] #custom-scanner-ui::after{box-shadow:none!important;border-radius:0!important;}' +\n");

        /* 4 Extra Stealth Dark Skins (Synced with MainActivity) */
        js.append("    'html[data-skin=\"pure-black\"], html[data-skin=\"fs-pure-black\"]{--ui-bg:#000000!important;--btn-bg:linear-gradient(180deg,#15171c 0%,#090a0d 55%,#030405 100%)!important;--btn-color:#f1f5f9!important;--btn-active-color:#38bdf8!important;--btn-border:1px solid rgba(255,255,255,0.22)!important;--btn-radius:8px!important;--btn-shadow:0 3px 0 #000000,0 4px 8px rgba(0,0,0,0.95),inset 0 1px 1px rgba(255,255,255,0.22)!important;--toggle-color:#94a3b8!important;}' +\n");
        js.append("    'html[data-skin=\"pure-black\"] #custom-scanner-ui::after, html[data-skin=\"fs-pure-black\"] #custom-scanner-ui::after{background:radial-gradient(ellipse 60% 35% at var(--shine-x,50%) var(--shine-y,28%),rgba(255,255,255,0.07) 0%,transparent 65%)!important;}' +\n");
        js.append("    'html[data-skin=\"shiny-black\"], html[data-skin=\"fs-shiny-black\"]{--ui-bg:radial-gradient(circle at var(--shine-x,50%) var(--shine-y,24%),#1a1e26 0%,#07080b 48%,#000000 100%)!important;--btn-bg:linear-gradient(180deg,#282d38 0%,#101318 48%,#040507 52%,#0c0e12 100%)!important;--btn-color:#ffffff!important;--btn-active-color:#38bdf8!important;--btn-border:1px solid rgba(255,255,255,0.42)!important;--btn-radius:8px!important;--btn-shadow:0 3px 0 #050608,0 5px 10px rgba(0,0,0,0.95),inset 0 1.5px 1px rgba(255,255,255,0.55)!important;--toggle-color:#e2e8f0!important;}' +\n");
        js.append("    'html[data-skin=\"shiny-black\"] #custom-scanner-ui::after, html[data-skin=\"fs-shiny-black\"] #custom-scanner-ui::after{background:radial-gradient(ellipse 65% 38% at var(--shine-x,50%) var(--shine-y,28%),rgba(255,255,255,0.22) 0%,rgba(255,255,255,0.08) 34%,transparent 68%),linear-gradient(var(--rim-ang,135deg),rgba(255,255,255,0.16) 0%,transparent 25%,transparent 75%,rgba(255,255,255,0.08) 100%)!important;}' +\n");
        js.append("    'html[data-skin=\"matte-black\"], html[data-skin=\"fs-matte-black\"]{--ui-bg:#07080a!important;--btn-bg:linear-gradient(180deg,#1e2128 0%,#14161b 100%)!important;--btn-color:#cbd5e1!important;--btn-active-color:#22c55e!important;--btn-border:1px solid #2a2e39!important;--btn-radius:6px!important;--btn-shadow:0 2px 0 #030405,0 3px 5px rgba(0,0,0,0.85),inset 0 1px 0 rgba(255,255,255,0.10)!important;--toggle-color:#94a3b8!important;}' +\n");
        js.append("    'html[data-skin=\"matte-black\"] #custom-scanner-ui::after, html[data-skin=\"fs-matte-black\"] #custom-scanner-ui::after{background:radial-gradient(ellipse 75% 45% at var(--shine-x,50%) var(--shine-y,28%),rgba(255,255,255,0.05) 0%,transparent 70%)!important;}' +\n");
        js.append("    'html[data-skin=\"gunmetal-ice\"], html[data-skin=\"fs-gunmetal-ice\"]{--ui-bg:#000000!important;--btn-bg:linear-gradient(180deg,#1e293b 0%,#0f172a 55%,#060b14 100%)!important;--btn-color:#7dd3fc!important;--btn-active-color:#ffffff!important;--btn-border:1px solid rgba(56,189,248,0.65)!important;--btn-radius:7px!important;--btn-shadow:0 3px 0 #0369a1,0 4px 8px rgba(0,0,0,0.95),inset 0 1px 1px rgba(186,230,253,0.45)!important;--toggle-color:#7dd3fc!important;}' +\n");
        js.append("    'html[data-skin=\"gunmetal-ice\"] #custom-scanner-ui::after, html[data-skin=\"fs-gunmetal-ice\"] #custom-scanner-ui::after{background:radial-gradient(ellipse 65% 38% at var(--shine-x,50%) var(--shine-y,28%),rgba(56,189,248,0.11) 0%,transparent 68%)!important;}' +\n");
        js.append("    '.scanner-display{height:345px!important;position:relative!important;overflow:hidden!important;transition:height 0.22s ease!important;}' +\n");
        js.append("    '.top-controls-container{height:40px!important;display:grid!important;grid-template-columns:1fr auto 1fr!important;align-items:center!important;width:100%!important;}' +\n");
        js.append("    '.top-leds-left{justify-self:start!important;display:inline-flex!important;gap:8px!important;padding:0!important;align-items:center!important;}' +\n");
        js.append("    '.top-center-slot{justify-self:center!important;display:inline-flex!important;align-items:center!important;justify-content:center!important;gap:8px!important;}' +\n");
        js.append("    '.top-leds-right{justify-self:end!important;display:inline-flex!important;gap:8px!important;padding:0!important;align-items:center!important;}' +\n");
        js.append("    '.buttons-box{gap:8px!important;padding:9px!important;}#mech-bay{height:216px!important;}' +\n");
        js.append("    '.player-power-row{display:grid!important;grid-template-columns:repeat(3,minmax(0,1fr))!important;gap:6px!important;height:36px!important;width:100%!important;}' +\n");
        js.append("    '.player-power-row .btn{font-size:11.5px!important;font-weight:900!important;letter-spacing:0.6px!important;gap:6px!important;display:inline-flex!important;align-items:center!important;justify-content:center!important;}' +\n");
        js.append("    '.inline-led{width:8px!important;height:8px!important;border-radius:50%!important;background:#ff3333!important;border:1px solid #ff6666!important;box-shadow:0 0 5px #ff3333!important;flex-shrink:0!important;}' +\n");
        js.append("    '.state-btn.active .inline-led{background:#39ff14!important;border:1px solid #7cff66!important;box-shadow:0 0 6px #39ff14!important;}' +\n");
        js.append("    'html[data-deck=\"lite\"] #mech-bay{display:none!important;}' +\n");
        js.append("    'html[data-deck=\"lite\"] .scanner-display{height:530px!important;}' +\n");
        js.append("    'html[data-deck=\"lite\"][data-fullscreen-skin=\"true\"] .scanner-display, html[data-deck=\"lite\"][data-skin^=\"fs-\"] .scanner-display{flex:1 1 auto!important;height:auto!important;min-height:360px!important;}' +\n");
        js.append("    'html[data-deck=\"lite\"] .buttons-box{gap:7px!important;padding:8px!important;}' +\n");
        js.append("    'html[data-deck=\"lite\"] .player-power-row{height:40px!important;gap:7px!important;}' +\n");
        js.append("    'html[data-deck=\"lite\"] .player-power-row .btn{font-size:12px!important;}' +\n");
        js.append("    'html[data-deck=\"lite\"] .btn-row-4{height:44px!important;gap:7px!important;}' +\n");
        js.append("    '@media (orientation: landscape) and (max-height: 540px){' +\n");
        js.append("      '#device-wrapper{width:96vw!important;max-width:96vw!important;height:94dvh!important;max-height:94dvh!important;}' +\n");
        js.append("      '#custom-scanner-ui{display:grid!important;grid-template-columns:1.08fr 1fr!important;grid-template-rows:auto 1fr!important;gap:5px 12px!important;padding:10px 14px!important;height:100%!important;overflow:hidden!important;}' +\n");
        js.append("      '.scanner-display, html[data-deck=\"lite\"] .scanner-display{grid-column:1!important;grid-row:1 / span 2!important;height:100%!important;min-height:0!important;}' +\n");
        js.append("      '.top-controls-container{grid-column:2!important;grid-row:1!important;height:34px!important;}' +\n");
        js.append("      '.buttons-box{grid-column:2!important;grid-row:2!important;height:100%!important;min-height:0!important;padding:6px!important;gap:5px!important;justify-content:space-between!important;}' +\n");
        js.append("      '.player-power-row, html[data-deck=\"lite\"] .player-power-row{height:27px!important;gap:4px!important;}' +\n");
        js.append("      '.player-power-row .btn, html[data-deck=\"lite\"] .player-power-row .btn{font-size:9.5px!important;}' +\n");
        js.append("      '.player-nav-row{height:27px!important;gap:4px!important;}' +\n");
        js.append("      'html[data-deck=\"lite\"] .player-nav-row{height:30px!important;gap:5px!important;}' +\n");
        js.append("      '.player-nav-row .btn{font-size:9.5px!important;}' +\n");
        js.append("      '#mech-bay{flex:1!important;height:auto!important;min-height:110px!important;}' +\n");
        js.append("      '.btn-row-4{height:32px!important;gap:6px!important;}' +\n");
        js.append("      '#btn-play, #btn-stop{font-size:12px!important;}' +\n");
        js.append("      '.filter-row-archive, .archive-del-bar, .radio-crud-bar{height:27px!important;gap:5px!important;}' +\n");
        js.append("    '}' +\n");
        js.append("    '#playlist-box{overflow-y:scroll!important;-webkit-overflow-scrolling:touch!important;touch-action:pan-y!important;overscroll-behavior:contain!important;}' +\n");
        js.append("    '.screen-log-header{grid-template-columns:16px 48px 48px 50px 34px minmax(0,1fr) 22px!important;gap:6px!important;padding:3px 4px!important;font-size:8.5px!important;letter-spacing:-0.2px!important;align-items:center!important;}' +\n");
        js.append("    '.rec-row{grid-template-columns:16px 48px 48px 50px 34px minmax(0,1fr) 22px!important;gap:6px!important;padding:4.5px 4px!important;font-size:9px!important;letter-spacing:-0.25px!important;align-items:center!important;touch-action:pan-y!important;}' +\n");
        js.append("    '.rec-row > span:nth-of-type(-n+4){overflow:visible!important;text-overflow:clip!important;white-space:nowrap!important;}' +\n");
        js.append("    '.rec-chk, #mob-sel-all{width:14px!important;height:14px!important;margin:0!important;accent-color:var(--log-text,#38bdf8)!important;cursor:pointer!important;}' +\n");
        js.append("    '.rec-del-btn{background:#b91c1c!important;border:1px solid #7f1d1d!important;color:#fff!important;border-radius:4px!important;width:22px!important;height:20px!important;display:inline-flex!important;align-items:center!important;justify-content:center!important;font-size:11px!important;font-weight:900!important;padding:0!important;line-height:1!important;cursor:pointer!important;box-shadow:0 1px 2px rgba(0,0,0,0.35)!important;}' +\n");
        js.append("    '.archive-del-bar{display:grid!important;grid-template-columns:1fr 1fr!important;gap:6px!important;height:32px!important;}' +\n");
        js.append("    '.archive-del-bar .btn{font-size:10px!important;font-weight:900!important;letter-spacing:0.2px!important;padding:2px 4px!important;}' +\n");
        js.append("    '#btn-del-sel.has-sel{color:#fca5a5!important;border-color:rgba(239,68,68,0.65)!important;}' +\n");
        js.append("    '#btn-del-sel:disabled, #btn-del-all:disabled{opacity:0.42!important;}' +\n");
        js.append("    '.rec-transcript-sub{grid-column:1 / -1!important;font-size:9px!important;opacity:0.86!important;padding:1px 4px 1px 10px!important;white-space:normal!important;word-break:break-word!important;line-height:1.22!important;font-style:italic!important;border-top:1px dotted rgba(148,163,184,0.22)!important;margin-top:2px!important;}' +\n");
        js.append("    '.rec-row.playing, .rec-row.playing.selected{background:var(--log-text)!important;color:var(--display-bg)!important;font-weight:800!important;border-radius:3px!important;outline:none!important;}' +\n");
        js.append("    '.rec-row.selected:not(.playing){outline:1px dashed var(--log-text,#38bdf8)!important;background:rgba(0,0,0,0.16)!important;color:var(--log-text)!important;font-weight:800!important;}' +\n");
        js.append("    '.radio-grid{display:grid!important;grid-template-columns:repeat(2,minmax(0,1fr))!important;gap:8px!important;padding:8px 6px!important;width:100%!important;}' +\n");
        js.append("    '.radio-tile{min-height:78px!important;padding:7px 8px!important;border:1.5px solid var(--log-cell-border)!important;border-radius:8px!important;background:rgba(0,0,0,0.14)!important;font-family:\"JetBrains Mono\",monospace!important;font-size:11.5px!important;font-weight:800!important;color:var(--log-text)!important;display:flex!important;flex-direction:column!important;align-items:center!important;justify-content:center!important;gap:3px!important;text-align:center!important;cursor:pointer!important;touch-action:pan-y!important;word-break:break-word!important;line-height:1.18!important;box-shadow:inset 0 1px 3px rgba(0,0,0,0.35)!important;transition:transform 0.1s ease,background 0.15s ease!important;}' +\n");
        js.append("    '.rt-name{font-size:11.5px!important;font-weight:900!important;line-height:1.15!important;}' +\n");
        js.append("    '.rt-now{font-size:8.6px!important;font-weight:700!important;opacity:0.9!important;line-height:1.18!important;max-width:100%!important;display:-webkit-box!important;-webkit-line-clamp:2!important;-webkit-box-orient:vertical!important;overflow:hidden!important;}' +\n");
        js.append("    '.rt-next{font-size:8px!important;font-weight:600!important;opacity:0.7!important;line-height:1.15!important;max-width:100%!important;white-space:nowrap!important;overflow:hidden!important;text-overflow:ellipsis!important;}' +\n");
        js.append("    '.radio-tile:active{transform:scale(0.97)!important;}' +\n");
        js.append("    '.radio-tile.playing, .radio-tile.playing.selected{background:var(--log-text)!important;color:var(--display-bg)!important;font-weight:900!important;border-color:var(--log-text)!important;box-shadow:0 0 10px rgba(0,0,0,0.5)!important;outline:none!important;}' +\n");
        js.append("    '.radio-tile.selected:not(.playing){outline:2px dashed var(--log-text,#38bdf8)!important;outline-offset:-2px!important;background:rgba(0,0,0,0.28)!important;color:var(--log-text)!important;font-weight:900!important;}' +\n");
        js.append("    '.disp-top-row{display:grid!important;grid-template-columns:auto 1fr auto!important;align-items:center!important;gap:6px!important;width:100%!important;}' +\n");
        js.append("    '#top-header-center{display:inline-flex!important;align-items:center!important;justify-content:center!important;gap:6px!important;min-width:0!important;overflow:hidden!important;}' +\n");
        js.append("    '#deck-mode-hud{white-space:nowrap!important;overflow:hidden!important;text-overflow:ellipsis!important;font-size:9.5px!important;}' +\n");
        js.append("    '#rec-count-hud{font-family:\"JetBrains Mono\",monospace!important;font-size:9px!important;font-weight:900!important;color:var(--log-header-text)!important;padding:0 5px!important;border:1px solid var(--log-cell-border)!important;border-radius:4px!important;white-space:nowrap!important;flex-shrink:0!important;}' +\n");
        js.append("    '.player-nav-row{display:grid!important;grid-template-columns:repeat(5,minmax(0,1fr))!important;gap:6px!important;height:35px!important;}' +\n");
        js.append("    '.player-nav-row.radio-mode-nav{grid-template-columns:repeat(3,minmax(0,1fr))!important;gap:8px!important;}' +\n");
        js.append("    '.player-nav-row .btn{font-size:11px!important;font-weight:900!important;padding:2px 3px!important;letter-spacing:0.2px!important;}' +\n");
        js.append("    '.btn-row-4{display:grid!important;grid-template-columns:1fr 1fr!important;gap:8px!important;height:44px!important;}' +\n");
        js.append("    '#btn-play, #btn-stop{font-size:14px!important;font-weight:900!important;letter-spacing:0.9px!important;}' +\n");
        js.append("    '#btn-dsp-filter.nr-med{border-color:#38bdf8!important;color:#e0f2fe!important;box-shadow:0 0 8px rgba(56,189,248,0.45)!important;}' +\n");
        js.append("    '#btn-dsp-filter.nr-max{border-color:#10b981!important;color:#d1fae5!important;box-shadow:0 0 10px rgba(16,185,129,0.55)!important;}' +\n");
        js.append("    '#btn-prev, #btn-next{display:none!important;}' +\n");
        js.append("    '.filter-row-archive{display:grid!important;grid-template-columns:1fr 82px 64px!important;gap:5px!important;height:34px!important;}' +\n");
        js.append("    '#search-box{width:100%!important;height:100%!important;font-size:11px!important;}' +\n");
        js.append("    '#btn-filter-unread, #btn-discovery-mode{font-size:10px!important;font-weight:900!important;padding:2px 3px!important;letter-spacing:0.2px!important;}' +\n");
        js.append("    '.disc-card{display:flex;flex-direction:column;gap:3px;padding:6px 7px;border-bottom:1px solid var(--log-cell-border);font-family:\"JetBrains Mono\",monospace;font-size:10.5px;color:var(--log-text);cursor:pointer;text-align:left;}' +\n");
        js.append("    '.disc-card.selected:not(.playing){outline:1px dashed var(--log-text,#38bdf8);background:rgba(0,0,0,0.18);}' +\n");
        js.append("    '.disc-card.playing{background:var(--log-text)!important;color:var(--display-bg)!important;border-radius:4px;}' +\n");
        js.append("    '.disc-top{display:flex;flex-wrap:wrap;align-items:center;gap:4px 6px;}' +\n");
        js.append("    '.disc-freq{font-weight:900;font-size:11.5px;letter-spacing:0.2px;}' +\n");
        js.append("    '.disc-band{font-size:8.5px;font-weight:900;opacity:0.9;padding:1px 4px;border:1px solid var(--log-cell-border);border-radius:3px;}' +\n");
        js.append("    '.disc-meta{font-size:9.5px;opacity:0.88;}' +\n");
        js.append("    '.disc-new-tag{display:inline-block;margin-right:4px;padding:1px 4px;border-radius:3px;font-size:8.5px;font-weight:900;background:#d97706;color:#fff;}' +\n");
        js.append("    '.db-known-tag{display:inline-block;margin-right:4px;padding:1px 4px;border-radius:3px;font-size:8px;font-weight:900;background:var(--log-text,#0f172a);color:var(--display-bg,#f8fafc);opacity:0.9;vertical-align:middle;}' +\n");
        js.append("    '.db-lo-tag{display:inline-block;margin-right:4px;padding:1px 4px;border-radius:3px;font-size:8px;font-weight:900;background:#b91c1c;color:#fff;border:1px solid #7f1d1d;vertical-align:middle;}' +\n");
        js.append("    '.disc-db-excl{margin-top:6px;padding:6px 8px;border-top:1px dashed var(--log-cell-border);font-family:\"JetBrains Mono\",monospace;font-size:9px;opacity:0.9;text-align:left;line-height:1.4;}' +\n");
        js.append("    '.disc-acts{margin-left:auto;display:inline-flex;gap:4px;align-items:center;}' +\n");
        js.append("    '.disc-pill{background:rgba(0,0,0,0.35);color:inherit;border:1px solid var(--log-cell-border);border-radius:4px;padding:2px 6px;font-family:\"JetBrains Mono\",monospace;font-size:9px;font-weight:900;cursor:pointer;}' +\n");
        js.append("    '.disc-tr-list{display:flex;flex-direction:column;gap:2px;padding:2px 4px 1px 6px;border-top:1px dotted rgba(148,163,184,0.28);font-size:9.5px;font-style:italic;opacity:0.9;line-height:1.25;}' +\n");
        js.append("    '.disc-tr-item{white-space:normal;word-break:break-word;}' +\n");
        js.append("    '.disc-footer{padding:8px;text-align:center;font-family:\"JetBrains Mono\",monospace;font-size:9.5px;opacity:0.8;}' +\n");
        js.append("    '.disc-footer button{margin-left:6px;background:rgba(0,0,0,0.35);color:var(--log-text);border:1px solid var(--log-cell-border);border-radius:4px;padding:2px 7px;font-family:inherit;font-size:9px;font-weight:900;}' +\n");
        js.append("    '.radio-crud-bar{display:none;grid-template-columns:2fr 1fr 1fr 1fr!important;gap:6px!important;height:34px!important;}' +\n");
        js.append("    '.radio-crud-bar .btn{font-size:10.5px!important;font-weight:900!important;padding:2px!important;}' +\n");
        js.append("    '#date-select, #btn-refresh, #btn-open-gdrive, #btn-mode-tts, #cont-status-hud, #btn-cc-toggle{display:none!important;}' +\n");
        js.append("    '#btn-player-wake, #btn-player-voice, #btn-player-min, #btn-player-exit{display:inline-flex!important;flex-direction:column!important;align-items:center!important;justify-content:center!important;gap:2px!important;background:transparent!important;border:none!important;padding:0!important;margin:0 1px!important;cursor:pointer!important;touch-action:manipulation!important;box-shadow:none!important;}' +\n");
        js.append("    '.sq-hw-cap{width:28px!important;height:22px!important;border-radius:5px!important;background:linear-gradient(180deg,#262a30 0%,#14171a 100%)!important;border:1.5px solid #090a0c!important;box-shadow:0 2px 4px rgba(0,0,0,0.85),inset var(--btn-hl-x,0px) var(--btn-hl-y,1px) 1px rgba(255,255,255,0.28)!important;display:flex!important;align-items:center!important;justify-content:center!important;transition:all 0.2s ease!important;position:relative!important;}' +\n");
        js.append("    '.sq-hw-cap::after{content:\"\"!important;width:12px!important;height:4px!important;border-radius:2px!important;background:#334155!important;box-shadow:inset 0 1px 2px rgba(0,0,0,0.8)!important;transition:all 0.2s ease!important;}' +\n");
        js.append("    '.sq-hw-lbl{font-family:\"JetBrains Mono\",monospace!important;font-size:7px!important;font-weight:900!important;letter-spacing:0.4px!important;color:var(--toggle-color,#94a3b8)!important;line-height:1!important;}' +\n");
        js.append("    '#btn-player-wake:active .sq-hw-cap, #btn-player-voice:active .sq-hw-cap, #btn-player-min:active .sq-hw-cap, #btn-player-exit:active .sq-hw-cap{transform:translateY(1.5px)!important;}' +\n");
        js.append("    '#btn-player-wake.active .sq-hw-cap{background:linear-gradient(180deg,#10b981 0%,#047857 100%)!important;border-color:#6ee7b7!important;box-shadow:0 0 10px rgba(16,185,129,0.85),0 0 18px rgba(16,185,129,0.45),inset 0 1px 2px rgba(255,255,255,0.65)!important;}' +\n");
        js.append("    '#btn-player-wake.active .sq-hw-cap::after{background:#ecfdf5!important;box-shadow:0 0 6px #ffffff!important;}' +\n");
        js.append("    '#btn-player-voice.active .sq-hw-cap{background:linear-gradient(180deg,#0ea5e9 0%,#0369a1 100%)!important;border-color:#7dd3fc!important;box-shadow:0 0 10px rgba(14,165,233,0.85),0 0 18px rgba(14,165,233,0.45),inset 0 1px 2px rgba(255,255,255,0.65)!important;}' +\n");
        js.append("    '#btn-player-voice.active .sq-hw-cap::after{background:#f0f9ff!important;box-shadow:0 0 6px #ffffff!important;}' +\n");
        js.append("    '#btn-player-min.active .sq-hw-cap{background:linear-gradient(180deg,#f59e0b 0%,#b45309 100%)!important;border-color:#fcd34d!important;box-shadow:0 0 9px rgba(245,158,11,0.8),0 0 16px rgba(245,158,11,0.4),inset 0 1px 2px rgba(255,255,255,0.65)!important;}' +\n");
        js.append("    '#btn-player-min.active .sq-hw-cap::after{background:#fffbeb!important;box-shadow:0 0 6px #ffffff!important;}' +\n");
        js.append("    '#btn-player-exit.active .sq-hw-cap{background:linear-gradient(180deg,#ef4444 0%,#b91c1c 100%)!important;border-color:#fca5a5!important;box-shadow:0 0 10px rgba(239,68,68,0.85),0 0 18px rgba(239,68,68,0.45),inset 0 1px 2px rgba(255,255,255,0.6)!important;}' +\n");
        js.append("    '#btn-player-exit.active .sq-hw-cap::after{background:#fef2f2!important;box-shadow:0 0 6px #ffffff!important;}' +\n");
        js.append("    '.player-led-col{display:inline-flex;flex-direction:column;align-items:center;justify-content:center;gap:2px;}' +\n");
        js.append("    '.player-round-led{width:10px;height:10px;border-radius:50%;background:#1a1a1a;border:2px solid #000;box-shadow:inset 1px 1px 3px rgba(0,0,0,0.8),0 1px 1px rgba(255,255,255,0.1);transition:all 0.15s ease;}' +\n");
        js.append("    '#player-rx-led.active{background:#22c55e!important;border-color:#86efac!important;box-shadow:0 0 8px #22c55e,0 0 14px rgba(34,197,94,0.8),inset 1px 1px 2px #fff!important;}' +\n");
        js.append("    '#player-log-led.active{background:#f59e0b!important;border-color:#fde047!important;box-shadow:0 0 8px #f59e0b,0 0 14px rgba(245,158,11,0.8),inset 1px 1px 2px #fff!important;}' +\n");
        js.append("    '#sig-meter-host{display:inline-flex;align-items:center;justify-content:center;width:118px;height:23px;background:rgba(6,8,12,0.82);border:1px solid rgba(255,255,255,0.16);border-radius:5px;padding:2px 5px;box-shadow:inset 0 2px 4px rgba(0,0,0,0.9),0 1px 0 rgba(255,255,255,0.1);position:relative;overflow:hidden;pointer-events:auto;cursor:pointer;}' +\n");
        js.append("    '.sm-mode{display:none;width:100%;height:100%;align-items:center;justify-content:space-between;}' +\n");
        js.append("    '.sm-mode.active{display:flex;}' +\n");
        js.append("    '.sm-lbl{font-family:\"JetBrains Mono\",monospace;font-size:7.5px;font-weight:900;color:#38bdf8;letter-spacing:0.3px;margin-right:3px;flex-shrink:0;}' +\n");
        js.append("    '.sm-bar-wrap{display:flex;align-items:center;gap:2px;flex:1;height:11px;justify-content:space-between;}' +\n");
        js.append("    '.sm-seg{flex:1;height:100%;border-radius:1px;background:#1e293b;transition:background 0.04s linear;}' +\n");
        js.append("    '.sm-vu-wrap{width:100%;height:100%;background:linear-gradient(90deg,#fef9c3 0%,#fde047 68%,#f59e0b 100%);border-radius:3px;position:relative;overflow:hidden;border:1px solid #000;box-shadow:inset 0 1px 3px rgba(0,0,0,0.45);}' +\n");
        js.append("    '.sm-vu-wrap::after{content:\"\";position:absolute;left:4px;right:4px;bottom:1px;height:5px;border-bottom:1.5px solid #0f172a;background:repeating-linear-gradient(90deg,#0f172a 0px,#0f172a 2px,transparent 2px,transparent 8px);opacity:0.9;z-index:1;pointer-events:none;}' +\n");
        js.append("    '.sm-vu-scale{position:absolute;top:1px;left:4px;right:4px;font-family:monospace;font-size:6.5px;font-weight:900;color:#0f172a;display:flex;justify-content:space-between;line-height:1;z-index:2;pointer-events:none;}' +\n");
        js.append("    '#sm-vu-needle{position:absolute;top:0;bottom:0;left:3px;width:2.5px;background:#dc2626;border-radius:1px;box-shadow:0 0 4px rgba(220,38,38,0.9),1px 0 2px rgba(0,0,0,0.6);transition:left 0.08s ease-out;z-index:3;}' +\n");
        js.append("    '.sm-spec-wrap{display:flex;align-items:flex-end;justify-content:space-between;gap:2px;width:100%;height:15px;padding-top:1px;}' +\n");
        js.append("    '.sm-spec-bar{flex:1;height:2px;background:linear-gradient(180deg,#ef4444 0%,#facc15 35%,#22c55e 100%);border-radius:1px 1px 0 0;transition:height 0.04s linear;}' +\n");
        js.append("    '#sm-scope-canvas{width:100%;height:16px;display:block;}' +\n");
        js.append("    '.sm-dig-wrap{display:flex;align-items:center;justify-content:space-between;width:100%;gap:4px;font-family:\"JetBrains Mono\",monospace;}' +\n");
        js.append("    '#sm-dig-txt{font-size:8.5px;font-weight:900;color:#39ff14;min-width:46px;text-align:left;letter-spacing:-0.3px;}' +\n");
        js.append("    '.sm-peak-track{flex:1;height:8px;background:#0f172a;border:1px solid #334155;border-radius:4px;overflow:hidden;position:relative;}' +\n");
        js.append("    '#sm-peak-fill{height:100%;width:0%;background:linear-gradient(90deg,#22c55e 0%,#facc15 65%,#ef4444 100%);transition:width 0.08s ease-out;}' +\n");
        js.append("    '#deck-vinyl{background:radial-gradient(circle at 46% 54%,#1e2229 0%,#0c0e12 85%)!important;}' +\n");
        js.append("    '.tt-platter{position:absolute!important;left:90px!important;top:38px!important;width:140px!important;height:140px!important;box-shadow:0 8px 20px rgba(0,0,0,0.95),0 0 0 3px #18181b!important;}' +\n");
        js.append("    '.tt-record{width:128px!important;height:128px!important;}' +\n");
        js.append("    '.tt-strobe{position:absolute!important;left:76px!important;top:72px!important;bottom:auto!important;width:9px!important;height:14px!important;border-radius:3px!important;background:linear-gradient(180deg,#ff6600,#cc2200)!important;border:1px solid #ffb380!important;box-shadow:0 0 12px #ff4400,0 0 20px #ff1100!important;z-index:8!important;}' +\n");
        js.append("    '.tt-arm-base{top:34px!important;right:54px!important;width:38px!important;height:38px!important;box-shadow:0 4px 10px #000,inset 0 1px 2px rgba(255,255,255,0.6)!important;z-index:9!important;}' +\n");
        js.append("    '.tt-tonearm{top:50px!important;right:70px!important;height:118px!important;transform-origin:top center!important;transform:rotate(6deg);transition:transform 0.2s linear!important;z-index:10!important;}' +\n");
        js.append("    '.r2r-stage{width:94%!important;height:100%!important;padding:30px 18px 0!important;display:flex!important;justify-content:space-between!important;align-items:flex-start!important;}' +\n");
        js.append("    '.r2r-reel{width:110px!important;height:110px!important;margin-top:0!important;box-shadow:0 6px 14px rgba(0,0,0,0.95)!important;}' +\n");
        js.append("    '.r2r-tape-left{bottom:62px!important;left:56px!important;width:96px!important;transform:rotate(24deg)!important;}' +\n");
        js.append("    '.r2r-tape-right{bottom:62px!important;right:56px!important;width:96px!important;transform:rotate(-24deg)!important;}' +\n");
        js.append("    '.r2r-headblock{bottom:42px!important;width:92px!important;height:28px!important;background:linear-gradient(180deg,#e4e4e7 0%,#71717a 48%,#27272a 100%)!important;border:1px solid #09090b!important;box-shadow:0 4px 10px #000!important;}' +\n");
        js.append("    '.r2r-lower-bridge{position:absolute;bottom:28px;left:12px;right:12px;height:40px;border-radius:6px;background:linear-gradient(180deg,#272b32 0%,#14171c 100%);border:1px solid rgba(255,255,255,0.12);box-shadow:inset 0 2px 5px rgba(0,0,0,0.85),0 2px 6px #000;display:flex;justify-content:space-between;align-items:center;padding:0 10px;z-index:8;pointer-events:none;}' +\n");
        js.append("    '#hack-canvas{width:95%!important;height:152px!important;margin-top:6px!important;border-radius:8px!important;border:1px solid rgba(57,255,20,0.45)!important;box-shadow:inset 0 0 24px rgba(57,255,20,0.22),0 0 12px rgba(0,0,0,0.9)!important;}' +\n");
        js.append("    '.deck-track-badge{position:absolute;top:6px;left:10px;right:10px;z-index:14;display:flex;justify-content:space-between;padding:2px 8px;border-radius:4px;background:rgba(0,0,0,0.78);border:1px solid rgba(255,255,255,0.16);font-family:monospace;font-size:9.5px;font-weight:800;color:#38bdf8;pointer-events:none;}' +\n");
        js.append("    '.hw-side-panel{position:absolute;z-index:11;display:flex;flex-direction:column;gap:5px;align-items:center;}' +\n");
        js.append("    '.hw-pill{padding:2px 6px;border-radius:3px;background:linear-gradient(180deg,#2e343d,#15181c);border:1px solid #08090b;font-family:monospace;font-size:7.5px;font-weight:800;color:#94a3b8;box-shadow:0 1px 2px #000;letter-spacing:0.4px;}' +\n");
        js.append("    '.hw-fader-track{width:12px;height:86px;border-radius:3px;background:repeating-linear-gradient(180deg,#1e293b 0px,#1e293b 1px,#080a0c 1px,#080a0c 7px);border:1px solid #334155;position:relative;box-shadow:inset 0 2px 4px #000;}' +\n");
        js.append("    '.hw-fader-knob{position:absolute;top:36px;left:-3px;width:16px;height:11px;border-radius:2px;background:linear-gradient(180deg,#f8fafc,#94a3b8 45%,#334155 55%,#cbd5e1);border:1px solid #000;box-shadow:0 2px 4px rgba(0,0,0,0.85);}' +\n");
        js.append("    '.hw-vu-dial{width:54px;height:30px;border-radius:5px;background:radial-gradient(circle at 50% 95%,#fef9c3 0%,#fde047 55%,#ca8a04 100%);border:2px solid #090a0c;position:relative;overflow:hidden;box-shadow:inset 0 2px 5px rgba(0,0,0,0.65),0 1px 0 rgba(255,255,255,0.15);}' +\n");
        js.append("    '.hw-vu-dial::before{content:\"dB  -20 -10  0  +3\";position:absolute;top:3px;left:3px;right:3px;font-family:monospace;font-size:5px;font-weight:900;color:#1e293b;text-align:center;letter-spacing:-0.3px;}' +\n");
        js.append("    '.hw-vu-needle{position:absolute;bottom:-2px;left:25px;width:1.8px;height:25px;background:#dc2626;transform-origin:bottom center;transform:rotate(-35deg);transition:transform 0.05s ease-out;box-shadow:0 0 2px rgba(0,0,0,0.5);}' +\n");
        js.append("    '#cd-laser-sled{position:absolute;width:12px;height:12px;border-radius:50%;background:radial-gradient(circle,#ff2222 20%,rgba(255,0,0,0.7) 55%,transparent 100%);box-shadow:0 0 10px #ff0000;z-index:2;pointer-events:none;transition:transform 0.1s linear;}' +\n");
        js.append("    '#reactive-vu-strip{position:absolute;bottom:5px;left:50%;transform:translateX(-50%);display:flex;gap:3px;z-index:12;background:rgba(0,0,0,0.78);padding:3px 7px;border-radius:4px;border:1px solid rgba(255,255,255,0.14);}' +\n");
        js.append("    '.rvu-seg{width:6px;height:5px;border-radius:1px;background:#1e293b;}' +\n");
        js.append("    '#player-bat-hud{display:inline-flex;align-items:center;gap:3px;font-family:\"JetBrains Mono\",monospace;font-size:10px;font-weight:800;color:var(--log-text);}' +\n");
        js.append("    '.bat-icon-box{display:inline-block;width:15px;height:8px;border:1.4px solid currentColor;border-radius:2px;padding:1px;position:relative;vertical-align:middle;margin-right:3px;}' +\n");
        js.append("    '.bat-icon-box::after{content:\"\";position:absolute;right:-3px;top:1.5px;width:1.5px;height:3px;background:currentColor;border-radius:0 1px 1px 0;}' +\n");
        js.append("    '.bat-icon-fill{display:block;height:100%;background:currentColor;width:80%;transition:width 0.3s ease;}';\n");
        js.append("  document.head.appendChild(st);\n");

        js.append("  if (typeof decks !== 'undefined' && !decks.some(function(d){ return d.id === 'lite'; })) {\n");
        js.append("    decks.push({ id: 'lite', btn: 'LITE OFF', hud: 'ARCHIVE // LITE LOG VIEW' });\n");
        js.append("  }\n");
        js.append("  var nativeArchiveDeckPref = ").append(nativeArchiveDeckIdx).append(";\n");
        js.append("  var nativeRadioDeckPref = ").append(nativeRadioDeckIdx).append(";\n");
        js.append("  var savedArchiveDeckIdx = (nativeArchiveDeckPref >= 0) ? nativeArchiveDeckPref : (parseInt(localStorage.getItem('proscan_archive_deck_idx') || localStorage.getItem('proscan_deck_idx') || '0', 10) || 0);\n");
        js.append("  var savedRadioDeckIdx = (nativeRadioDeckPref >= 0) ? nativeRadioDeckPref : (localStorage.getItem('proscan_radio_deck_idx') !== null ? (parseInt(localStorage.getItem('proscan_radio_deck_idx') || '0', 10) || 0) : savedArchiveDeckIdx);\n");
        js.append("  window.__archiveDeckIdx = ((savedArchiveDeckIdx % decks.length) + decks.length) % decks.length;\n");
        js.append("  window.__radioDeckIdx = ((savedRadioDeckIdx % decks.length) + decks.length) % decks.length;\n");
        js.append("  var liteDeckInitIdx = decks.findIndex(function(d){ return d.id === 'lite'; });\n");
        js.append("  window.__prevFullArchiveDeckIdx = (window.__archiveDeckIdx === liteDeckInitIdx) ? 0 : window.__archiveDeckIdx;\n");
        js.append("  window.__prevFullRadioDeckIdx = (window.__radioDeckIdx === liteDeckInitIdx) ? 0 : window.__radioDeckIdx;\n");
        js.append("  window.__syncPlayerLiteBars = function() {\n");
        js.append("    var ds = document.getElementById('date-select');\n");
        js.append("    var fRowEl = ds ? ds.parentNode : null;\n");
        js.append("    var delRowEl = document.getElementById('archive-del-row');\n");
        js.append("    var cRowEl = document.getElementById('radio-crud-row');\n");
        js.append("    var cModeBtn = document.getElementById('btn-mode-cont');\n");
        js.append("    var dspBtnEl = document.getElementById('btn-dsp-filter');\n");
        js.append("    if (window.__isBroadcastRadioMode) {\n");
        js.append("      if (fRowEl) fRowEl.style.setProperty('display', 'none', 'important');\n");
        js.append("      if (delRowEl) delRowEl.style.setProperty('display', 'none', 'important');\n");
        js.append("      if (cRowEl) cRowEl.style.setProperty('display', 'grid', 'important');\n");
        js.append("      if (cModeBtn) cModeBtn.style.display = 'none';\n");
        js.append("      if (dspBtnEl) dspBtnEl.style.display = 'none';\n");
        js.append("    } else {\n");
        js.append("      if (fRowEl) fRowEl.style.setProperty('display', 'grid', 'important');\n");
        js.append("      if (delRowEl) delRowEl.style.setProperty('display', 'grid', 'important');\n");
        js.append("      if (cRowEl) cRowEl.style.setProperty('display', 'none', 'important');\n");
        js.append("      if (cModeBtn) cModeBtn.style.display = 'flex';\n");
        js.append("      if (dspBtnEl) dspBtnEl.style.display = 'flex';\n");
        js.append("    }\n");
        js.append("  };\n");
        js.append("  if (typeof applyDeck === 'function') {\n");
        js.append("    var origApplyDeck = window.applyDeck;\n");
        js.append("    window.applyDeck = function(idx, skipSave) {\n");
        js.append("      origApplyDeck(idx);\n");
        js.append("      var curD = decks[deckIdx];\n");
        js.append("      if (window.__isBroadcastRadioMode) {\n");
        js.append("        var rHud = document.getElementById('deck-mode-hud');\n");
        js.append("        if (rHud) rHud.innerText = (curD && curD.id === 'lite') ? 'BROADCAST // LITE VIEW' : 'BROADCAST // TUNER';\n");
        js.append("        if (!skipSave) {\n");
        js.append("          window.__radioDeckIdx = deckIdx;\n");
        js.append("          if (curD && curD.id !== 'lite') window.__prevFullRadioDeckIdx = deckIdx;\n");
        js.append("          localStorage.setItem('proscan_radio_deck_idx', String(deckIdx));\n");
        js.append("          try { if (window.PlayerBridge && window.PlayerBridge.setRadioDeckPref) window.PlayerBridge.setRadioDeckPref(deckIdx); } catch(e) {}\n");
        js.append("        }\n");
        js.append("      } else {\n");
        js.append("        if (!skipSave) {\n");
        js.append("          window.__archiveDeckIdx = deckIdx;\n");
        js.append("          if (curD && curD.id !== 'lite') window.__prevFullArchiveDeckIdx = deckIdx;\n");
        js.append("          localStorage.setItem('proscan_archive_deck_idx', String(deckIdx));\n");
        js.append("          localStorage.setItem('proscan_deck_idx', String(deckIdx));\n");
        js.append("          try { if (window.PlayerBridge && window.PlayerBridge.setArchiveDeckPref) window.PlayerBridge.setArchiveDeckPref(deckIdx); } catch(e) {}\n");
        js.append("        }\n");
        js.append("      }\n");
        js.append("      if (window.__syncPlayerLiteBars) window.__syncPlayerLiteBars();\n");
        js.append("    };\n");
        js.append("    applyDeck(").append(openInRadio ? "window.__radioDeckIdx" : "window.__archiveDeckIdx").append(", true);\n");
        js.append("  }\n");

        js.append("  var cycDeckBtn = document.getElementById('btn-cycle-deck');\n");
        js.append("  if (cycDeckBtn) {\n");
        js.append("    var newCycBtn = cycDeckBtn.cloneNode(true);\n");
        js.append("    cycDeckBtn.parentNode.replaceChild(newCycBtn, cycDeckBtn);\n");
        js.append("    var dHoldTimer = null, dLongFired = false;\n");
        js.append("    newCycBtn.addEventListener('pointerdown', function() {\n");
        js.append("      clearTimeout(dHoldTimer); dLongFired = false;\n");
        js.append("      dHoldTimer = setTimeout(function() {\n");
        js.append("        dHoldTimer = null; dLongFired = true;\n");
        js.append("        if (navigator.vibrate) navigator.vibrate(35);\n");
        js.append("        var liteIdx = decks.findIndex(function(d){ return d.id === 'lite'; });\n");
        js.append("        if (liteIdx !== -1) {\n");
        js.append("          if (deckIdx === liteIdx) {\n");
        js.append("            var prevIdx = window.__isBroadcastRadioMode ? (window.__prevFullRadioDeckIdx || 0) : (window.__prevFullArchiveDeckIdx || 0);\n");
        js.append("            applyDeck(prevIdx);\n");
        js.append("          } else {\n");
        js.append("            if (window.__isBroadcastRadioMode) window.__prevFullRadioDeckIdx = deckIdx;\n");
        js.append("            else window.__prevFullArchiveDeckIdx = deckIdx;\n");
        js.append("            applyDeck(liteIdx);\n");
        js.append("          }\n");
        js.append("        }\n");
        js.append("      }, 480);\n");
        js.append("    });\n");
        js.append("    newCycBtn.addEventListener('pointerup', function() {\n");
        js.append("      var wasTap = dHoldTimer !== null; clearTimeout(dHoldTimer); dHoldTimer = null;\n");
        js.append("      if (wasTap && !dLongFired) {\n");
        js.append("        if (navigator.vibrate) navigator.vibrate(15);\n");
        js.append("        var liteIdx = decks.findIndex(function(d){ return d.id === 'lite'; });\n");
        js.append("        if (liteIdx !== -1 && deckIdx === liteIdx) {\n");
        js.append("          var prevIdx = window.__isBroadcastRadioMode ? (window.__prevFullRadioDeckIdx || 0) : (window.__prevFullArchiveDeckIdx || 0);\n");
        js.append("          applyDeck(prevIdx);\n");
        js.append("        } else {\n");
        js.append("          applyDeck(deckIdx + 1);\n");
        js.append("        }\n");
        js.append("      }\n");
        js.append("    });\n");
        js.append("    newCycBtn.addEventListener('pointerleave', function() { clearTimeout(dHoldTimer); dHoldTimer = null; });\n");
        js.append("    newCycBtn.addEventListener('pointercancel', function() { clearTimeout(dHoldTimer); dHoldTimer = null; });\n");
        js.append("  }\n");

        js.append("  var pClk = document.getElementById('player-clock-hud');\n");
        js.append("  var recHud = document.getElementById('rec-count-hud');\n");
        js.append("  var modeHudEl = document.getElementById('deck-mode-hud');\n");
        js.append("  if (pClk && !document.getElementById('player-bat-hud')) {\n");
        js.append("    var topBar = pClk.parentNode;\n");
        js.append("    var pBat = document.createElement('span');\n");
        js.append("    pBat.id = 'player-bat-hud';\n");
        js.append("    pBat.innerHTML = '<span class=\"bat-icon-box\"><span class=\"bat-icon-fill\" id=\"player-bat-fill\"></span></span><span id=\"player-bat-txt\">--%</span>';\n");
        js.append("    topBar.insertBefore(pClk, topBar.firstChild);\n");
        js.append("    var centerWrap = document.createElement('div');\n");
        js.append("    centerWrap.id = 'top-header-center';\n");
        js.append("    if (modeHudEl) centerWrap.appendChild(modeHudEl);\n");
        js.append("    if (recHud) centerWrap.appendChild(recHud);\n");
        js.append("    topBar.appendChild(centerWrap);\n");
        js.append("    topBar.appendChild(pBat);\n");
        js.append("    function updatePlayerBattery() {\n");
        js.append("      if (window.PlayerBridge && typeof window.PlayerBridge.getBatteryStatus === 'function') {\n");
        js.append("        var bStr = window.AndroidApp ? window.AndroidApp.getBatteryStatus() : (window.PlayerBridge.getBatteryStatus() || '');\n");
        js.append("        var bTxt = document.getElementById('player-bat-txt');\n");
        js.append("        var bFill = document.getElementById('player-bat-fill');\n");
        js.append("        if (bTxt && bStr) bTxt.innerText = bStr;\n");
        js.append("        if (bFill && bStr) {\n");
        js.append("          var num = parseInt(bStr.replace(/[^0-9]/g, ''), 10) || 0;\n");
        js.append("          bFill.style.width = Math.max(8, Math.min(100, num)) + '%';\n");
        js.append("        }\n");
        js.append("      }\n");
        js.append("    }\n");
        js.append("    updatePlayerBattery();\n");
        js.append("    setInterval(updatePlayerBattery, 10000);\n");
        js.append("  }\n");

        js.append("  var topCtrlBar = document.querySelector('.top-controls-container');\n");
        js.append("  if (topCtrlBar && !document.getElementById('btn-player-wake')) {\n");
        js.append("    topCtrlBar.innerHTML = '' +\n");
        js.append("      '<div class=\"top-leds-left\">' +\n");
        js.append("        '<button id=\"btn-player-wake\" type=\"button\" class=\"' + (").append(wakePref).append(" ? 'active' : '') + '\"><div class=\"sq-hw-cap\"></div><span class=\"sq-hw-lbl\">WAKE</span></button>' +\n");
        js.append("        '<button id=\"btn-player-voice\" type=\"button\"><div class=\"sq-hw-cap\"></div><span class=\"sq-hw-lbl\">VOICE</span></button>' +\n");
        js.append("      '</div>' +\n");
        js.append("      '<div class=\"top-center-slot\">' +\n");
        js.append("        '<div class=\"player-led-col\"><div id=\"player-rx-led\" class=\"player-round-led\"></div><span class=\"sq-hw-lbl\">RX</span></div>' +\n");
        js.append("        '<div id=\"sig-meter-host\" title=\"Tap to cycle Signal Meter style\">' +\n");
        js.append("          '<div class=\"sm-mode\" id=\"sm-mode-0\"><span class=\"sm-lbl\">S</span><div class=\"sm-bar-wrap\" id=\"sm-led-bars\"></div></div>' +\n");
        js.append("          '<div class=\"sm-mode\" id=\"sm-mode-1\"><div class=\"sm-vu-wrap\"><div class=\"sm-vu-scale\"><span>S1</span><span>3</span><span>5</span><span>7</span><span>9</span><span style=\"color:#dc2626;\">+30</span></div><div id=\"sm-vu-needle\"></div></div></div>' +\n");
        js.append("          '<div class=\"sm-mode\" id=\"sm-mode-2\"><span class=\"sm-lbl\">EQ</span><div class=\"sm-spec-wrap\" id=\"sm-spec-bars\"></div></div>' +\n");
        js.append("          '<div class=\"sm-mode\" id=\"sm-mode-3\"><canvas id=\"sm-scope-canvas\" width=\"114\" height=\"16\"></canvas></div>' +\n");
        js.append("          '<div class=\"sm-mode\" id=\"sm-mode-4\"><div class=\"sm-dig-wrap\"><span id=\"sm-dig-txt\">S0 -98dB</span><div class=\"sm-peak-track\"><div id=\"sm-peak-fill\"></div></div></div></div>' +\n");
        js.append("        '</div>' +\n");
        js.append("        '<div class=\"player-led-col\"><div id=\"player-log-led\" class=\"player-round-led\"></div><span class=\"sq-hw-lbl\">LOG</span></div>' +\n");
        js.append("      '</div>' +\n");
        js.append("      '<div class=\"top-leds-right\">' +\n");
        js.append("        '<button id=\"btn-player-min\" type=\"button\" class=\"active\" title=\"Tap: Minimize App (Keep Audio Running)\"><div class=\"sq-hw-cap\"></div><span class=\"sq-hw-lbl\">MIN</span></button>' +\n");
        js.append("        '<button id=\"btn-player-exit\" type=\"button\" class=\"active\" title=\"Tap: Clean Exit App\"><div class=\"sq-hw-cap\"></div><span class=\"sq-hw-lbl\">EXIT</span></button>' +\n");
        js.append("      '</div>';\n");

        js.append("    var ledBarsWrap = document.getElementById('sm-led-bars');\n");
        js.append("    var specBarsWrap = document.getElementById('sm-spec-bars');\n");
        js.append("    if (ledBarsWrap) { var sh = ''; for (var s=0; s<12; s++) sh += '<div class=\"sm-seg\"></div>'; ledBarsWrap.innerHTML = sh; }\n");
        js.append("    if (specBarsWrap) { var sph = ''; for (var sp=0; sp<10; sp++) sph += '<div class=\"sm-spec-bar\"></div>'; specBarsWrap.innerHTML = sph; }\n");

        js.append("    var nativeMeterPref = ").append(nativeMeterStyle).append(";\n");
        js.append("    window.__sigMeterStyle = (nativeMeterPref >= 0) ? nativeMeterPref : (parseInt(localStorage.getItem('proscan_sig_meter_style_v1') || '0', 10) || 0);\n");
        js.append("    window.__applyPlayerSigMeterStyle = function(idx) {\n");
        js.append("      window.__sigMeterStyle = ((idx % 5) + 5) % 5;\n");
        js.append("      localStorage.setItem('proscan_sig_meter_style_v1', String(window.__sigMeterStyle));\n");
        js.append("      try { if (window.PlayerBridge && window.PlayerBridge.setSigMeterStylePref) window.PlayerBridge.setSigMeterStylePref(window.__sigMeterStyle); } catch(e) {}\n");
        js.append("      for (var m = 0; m < 5; m++) {\n");
        js.append("        var el = document.getElementById('sm-mode-' + m);\n");
        js.append("        if (el) el.classList.toggle('active', m === window.__sigMeterStyle);\n");
        js.append("      }\n");
        js.append("    };\n");
        js.append("    window.__applyPlayerSigMeterStyle(window.__sigMeterStyle);\n");
        js.append("    var mHost = document.getElementById('sig-meter-host');\n");
        js.append("    if (mHost) {\n");
        js.append("      mHost.addEventListener('click', function() {\n");
        js.append("        if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("        window.__applyPlayerSigMeterStyle((window.__sigMeterStyle || 0) + 1);\n");
        js.append("      });\n");
        js.append("    }\n");

        js.append("    window.__playerWakeActive = ").append(wakePref).append(";\n");
        js.append("    var wPill = document.getElementById('btn-player-wake');\n");
        js.append("    wPill.addEventListener('click', function() {\n");
        js.append("      window.__playerWakeActive = !window.__playerWakeActive;\n");
        js.append("      wPill.classList.toggle('active', window.__playerWakeActive);\n");
        js.append("      if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("      if (window.PlayerBridge && window.PlayerBridge.setWakeLock) {\n");
        js.append("        window.PlayerBridge.setWakeLock(window.__playerWakeActive);\n");
        js.append("      }\n");
        js.append("    });\n");

        js.append("    var vBtn = document.getElementById('btn-player-voice');\n");
        js.append("    var initVoiceOn = Boolean((window.PlayerBridge && window.PlayerBridge.isVoiceReadoutOn) ? window.PlayerBridge.isVoiceReadoutOn() : (typeof isTts !== 'undefined' && isTts));\n");
        js.append("    if (typeof isTts !== 'undefined') isTts = initVoiceOn; else window.isTts = initVoiceOn;\n");
        js.append("    vBtn.classList.toggle('active', initVoiceOn);\n");
        js.append("    vBtn.addEventListener('click', function() {\n");
        js.append("      if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("      if (typeof isTts !== 'undefined') isTts = !isTts; else window.isTts = !window.isTts;\n");
        js.append("      var nextV = Boolean(typeof isTts !== 'undefined' ? isTts : window.isTts);\n");
        js.append("      vBtn.classList.toggle('active', nextV);\n");
        js.append("      try { localStorage.setItem('proscan_voice_readout_v1', String(nextV)); } catch(e) {}\n");
        js.append("      if (window.PlayerBridge && window.PlayerBridge.setVoiceReadoutOn) window.PlayerBridge.setVoiceReadoutOn(nextV);\n");
        js.append("      if (nextV && window.PlayerBridge && window.PlayerBridge.speakCaption) {\n");
        js.append("        window.PlayerBridge.speakCaption('Voice readout on');\n");
        js.append("      }\n");
        js.append("    });\n");

        js.append("    var minBtn = document.getElementById('btn-player-min');\n");
        js.append("    if (minBtn) {\n");
        js.append("      minBtn.addEventListener('click', function() {\n");
        js.append("        if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("        if (window.PlayerBridge && window.PlayerBridge.minimizeApp) window.PlayerBridge.minimizeApp();\n");
        js.append("      });\n");
        js.append("    }\n");
        js.append("    var exBtn = document.getElementById('btn-player-exit');\n");
        js.append("    window.__performPlayerPowerOff = function() {\n");
        js.append("      exBtn.classList.remove('active');\n");
        js.append("      if (navigator.vibrate) navigator.vibrate([45, 60, 55]);\n");
        js.append("      if (window.__stopAllRadioAndNativeAudio) window.__stopAllRadioAndNativeAudio();\n");
        js.append("      document.documentElement.classList.add('tv-shutting-down');\n");
        js.append("      setTimeout(function() { if (window.PlayerBridge && window.PlayerBridge.exitEntireApp) window.PlayerBridge.exitEntireApp(); }, 720);\n");
        js.append("    };\n");
        js.append("    exBtn.addEventListener('click', function() {\n");
        js.append("      window.__performPlayerPowerOff();\n");
        js.append("    });\n");
        js.append("  }\n");
        /* Live Top S-Meter & RX/LOG LED Animator (Reacts to Both Broadcast Radio & Archive Tracks!) */
        js.append("  var smCarrierLvl = 0, smAudioLvl = 0, smPhase = 0;\n");
        js.append("  function renderPlayerTopSignalMeter() {\n");
        js.append("    requestAnimationFrame(renderPlayerTopSignalMeter);\n");
        js.append("    var rxLed = document.getElementById('player-rx-led');\n");
        js.append("    if (rxLed) rxLed.classList.toggle('active', Boolean(isPlayingNow && window.__audioLevel > 0.025));\n");
        js.append("    var rawAud = isPlayingNow ? Math.max(0, Math.min(0.98, window.__audioLevel || 0)) : 0;\n");
        js.append("    var targetCarrier = isPlayingNow ? Math.min(0.94, 0.78 + rawAud * 0.16 + Math.sin(smPhase * 0.4) * 0.015) : 0;\n");
        js.append("    smCarrierLvl += (targetCarrier - smCarrierLvl) * (targetCarrier > smCarrierLvl ? 0.18 : 0.10);\n");
        js.append("    if (smCarrierLvl < 0.01) smCarrierLvl = 0;\n");
        js.append("    smAudioLvl += (rawAud - smAudioLvl) * (rawAud > smAudioLvl ? 0.42 : 0.22);\n");
        js.append("    if (smAudioLvl < 0.015) smAudioLvl = 0;\n");
        js.append("    var stIdx = window.__sigMeterStyle || 0;\n");
        js.append("    if (stIdx === 0) {\n");
        js.append("      var activeSegs = smCarrierLvl < 0.03 ? 0 : Math.min(12, Math.ceil(smCarrierLvl * 12));\n");
        js.append("      var segs = document.querySelectorAll('#sm-led-bars .sm-seg');\n");
        js.append("      for (var k = 0; k < segs.length; k++) {\n");
        js.append("        if (k < activeSegs) {\n");
        js.append("          var col = k >= 9 ? '#ef4444' : (k >= 6 ? '#facc15' : '#22c55e');\n");
        js.append("          segs[k].style.background = col;\n");
        js.append("          segs[k].style.boxShadow = '0 0 4px ' + col;\n");
        js.append("        } else {\n");
        js.append("          segs[k].style.background = '#1e293b';\n");
        js.append("          segs[k].style.boxShadow = 'none';\n");
        js.append("        }\n");
        js.append("      }\n");
        js.append("    } else if (stIdx === 1) {\n");
        js.append("      var ndl = document.getElementById('sm-vu-needle');\n");
        js.append("      if (ndl) {\n");
        js.append("        var pct = Math.min(100, Math.max(0, (smCarrierLvl * 0.65 + smAudioLvl * 0.35) * 100));\n");
        js.append("        ndl.style.left = 'calc(3px + ' + (pct * 0.92).toFixed(1) + '%)';\n");
        js.append("      }\n");
        js.append("    } else if (stIdx === 2) {\n");
        js.append("      var bars = document.querySelectorAll('#sm-spec-bars .sm-spec-bar');\n");
        js.append("      for (var b = 0; b < bars.length; b++) {\n");
        js.append("        var h = 2;\n");
        js.append("        if (smAudioLvl >= 0.03) {\n");
        js.append("          var bell = Math.sin(((b + 1) / 11) * Math.PI);\n");
        js.append("          var wv = 0.55 + 0.45 * Math.sin(b * 0.8 + smPhase) * Math.cos(b * 0.4 - smPhase * 0.7);\n");
        js.append("          h = Math.max(2, Math.min(15, Math.round(bell * wv * smAudioLvl * 18)));\n");
        js.append("        }\n");
        js.append("        bars[b].style.height = h + 'px';\n");
        js.append("      }\n");
        js.append("    } else if (stIdx === 3) {\n");
        js.append("      var cv = document.getElementById('sm-scope-canvas');\n");
        js.append("      if (cv) {\n");
        js.append("        var c = cv.getContext('2d');\n");
        js.append("        var W = cv.width, H = cv.height;\n");
        js.append("        c.clearRect(0, 0, W, H);\n");
        js.append("        c.strokeStyle = smAudioLvl >= 0.03 ? '#39ff14' : '#334155';\n");
        js.append("        c.lineWidth = 1.4;\n");
        js.append("        c.beginPath();\n");
        js.append("        for (var x = 0; x < W; x += 2) {\n");
        js.append("          var env = Math.sin((x / W) * Math.PI);\n");
        js.append("          var y = (H / 2) + Math.sin(x * 0.14 + smPhase) * Math.cos(x * 0.06 - smPhase * 0.5) * env * (smAudioLvl * (H * 0.48));\n");
        js.append("          if (x === 0) c.moveTo(x, y); else c.lineTo(x, y);\n");
        js.append("        }\n");
        js.append("        c.stroke();\n");
        js.append("      }\n");
        js.append("    } else if (stIdx === 4) {\n");
        js.append("      var dTxt = document.getElementById('sm-dig-txt');\n");
        js.append("      var pFill = document.getElementById('sm-peak-fill');\n");
        js.append("      if (dTxt) {\n");
        js.append("        if (smCarrierLvl < 0.03) {\n");
        js.append("          dTxt.innerText = 'S0 -98dB';\n");
        js.append("          dTxt.style.color = '#64748b';\n");
        js.append("        } else {\n");
        js.append("          var sUnit = Math.min(9, Math.max(1, Math.round(smCarrierLvl * 10)));\n");
        js.append("          var dbVal = -92 + Math.round(smCarrierLvl * 58);\n");
        js.append("          var plusStr = smCarrierLvl > 0.80 ? ('S9+' + Math.round((smCarrierLvl - 0.78) * 140)) : ('S' + sUnit + ' ' + dbVal + 'dB');\n");
        js.append("          dTxt.innerText = plusStr;\n");
        js.append("          dTxt.style.color = smCarrierLvl > 0.76 ? '#facc15' : '#39ff14';\n");
        js.append("        }\n");
        js.append("      }\n");
        js.append("      if (pFill) pFill.style.width = Math.min(100, Math.round(smCarrierLvl * 100)) + '%';\n");
        js.append("    }\n");
        js.append("    smPhase += isPlayingNow ? (0.14 + smAudioLvl * 0.28) : 0.02;\n");
        js.append("  }\n");
        js.append("  renderPlayerTopSignalMeter();\n");

        /* Independent Radio Volume Slider in #seek-slider when in Broadcast Radio Mode */
        js.append("  window.__radioVolPct = ").append(initialRadioVolPct).append(";\n");
        js.append("  var skSlider = document.getElementById('seek-slider');\n");
        js.append("  if (skSlider && !skSlider.__radioVolHooked) {\n");
        js.append("    skSlider.__radioVolHooked = true;\n");
        js.append("    skSlider.addEventListener('input', function() {\n");
        js.append("      if (window.__isBroadcastRadioMode) {\n");
        js.append("        var v = parseInt(this.value, 10) || 0;\n");
        js.append("        window.__radioVolPct = v;\n");
        js.append("        document.getElementById('time-cur').innerText = 'VOL';\n");
        js.append("        document.getElementById('time-tot').innerText = v + '%';\n");
        js.append("        try { if (window.__webRadioAudio) window.__webRadioAudio.volume = v / 100; } catch(e){}\n");
        js.append("        if (window.PlayerBridge && window.PlayerBridge.setRadioVolumePct) {\n");
        js.append("          window.PlayerBridge.setRadioVolumePct(v);\n");
        js.append("        }\n");
        js.append("      }\n");
        js.append("    });\n");
        js.append("    skSlider.addEventListener('change', function() {\n");
        js.append("      if (window.__isBroadcastRadioMode) {\n");
        js.append("        var v = parseInt(this.value, 10) || 0;\n");
        js.append("        window.__radioVolPct = v;\n");
        js.append("        try { if (window.__webRadioAudio) window.__webRadioAudio.volume = v / 100; } catch(e){}\n");
        js.append("        if (window.PlayerBridge && window.PlayerBridge.setRadioVolumePct) {\n");
        js.append("          window.PlayerBridge.setRadioVolumePct(v);\n");
        js.append("        }\n");
        js.append("      }\n");
        js.append("    });\n");
        js.append("  }\n");

        /* Hybrid WebView Audio Engine Fallback for talkSPORT / Audioxi Streams */
        js.append("  window.__webRadioAudio = new Audio();\n");
        js.append("  window.__webRadioFallbackTimer = null;\n");

        js.append("  window.__stopAllRadioAndNativeAudio = function() {\n");
        js.append("    window.__streamLaunchToken = (window.__streamLaunchToken || 0) + 1;\n");
        js.append("    clearTimeout(window.__webRadioFallbackTimer);\n");
        js.append("    try { if (window.__webRadioAudio) { window.__webRadioAudio.pause(); window.__webRadioAudio.removeAttribute('src'); window.__webRadioAudio.load(); } } catch(e){}\n");
        js.append("    window.__audioLevel = 0;\n");
        js.append("    if (typeof setPlayingUI === 'function') setPlayingUI(false);\n");
        js.append("    var arm = document.querySelector('.tt-tonearm');\n");
        js.append("    if (arm) arm.style.transform = 'rotate(6deg)';\n");
        js.append("    ['cd-vu-l','r2r-vu-l','r2r-vu-r'].forEach(function(id){\n");
        js.append("      var ndl = document.getElementById(id);\n");
        js.append("      if (ndl) ndl.style.transform = 'rotate(-35deg)';\n");
        js.append("    });\n");
        js.append("    document.querySelectorAll('#reactive-vu-strip .rvu-seg').forEach(function(seg) {\n");
        js.append("      seg.style.background = '#1e293b'; seg.style.boxShadow = 'none';\n");
        js.append("    });\n");
        js.append("    if (window.PlayerBridge && window.PlayerBridge.stopAudio) {\n");
        js.append("      window.PlayerBridge.stopAudio();\n");
        js.append("    }\n");
        js.append("  };\n");

        js.append("  var origBackBtn = document.getElementById('btn-back-radio');\n");
        js.append("  var origTopRow = origBackBtn ? origBackBtn.parentNode : null;\n");
        js.append("  if (origTopRow && !document.getElementById('btn-switch-radio-archive')) {\n");
        js.append("    if (origTopRow.parentNode && !document.getElementById('player-scanner-power-row')) {\n");
        js.append("      var pwrRow = document.createElement('div');\n");
        js.append("      pwrRow.id = 'player-scanner-power-row';\n");
        js.append("      pwrRow.className = 'player-power-row';\n");
        js.append("      var pPwrBtn = document.createElement('button');\n");
        js.append("      pPwrBtn.id = 'btn-player-scanner-power'; pPwrBtn.className = 'btn state-btn'; pPwrBtn.type = 'button';\n");
        js.append("      pPwrBtn.innerHTML = '<span class=\"inline-led\"></span> POWER';\n");
        js.append("      var pSndBtn = document.createElement('button');\n");
        js.append("      pSndBtn.id = 'btn-player-scanner-sound'; pSndBtn.className = 'btn state-btn'; pSndBtn.type = 'button';\n");
        js.append("      pSndBtn.innerHTML = '<span class=\"inline-led\"></span> SOUND';\n");
        js.append("      var pToolsBtn = document.createElement('button');\n");
        js.append("      pToolsBtn.id = 'btn-player-tools'; pToolsBtn.className = 'btn'; pToolsBtn.type = 'button';\n");
        js.append("      pToolsBtn.title = 'Tap: Tools Menu | Hold: Smart Control';\n");
        js.append("      pToolsBtn.innerText = 'TOOLS';\n");
        js.append("      pwrRow.appendChild(pPwrBtn);\n");
        js.append("      pwrRow.appendChild(pSndBtn);\n");
        js.append("      pwrRow.appendChild(pToolsBtn);\n");
        js.append("      origTopRow.parentNode.insertBefore(pwrRow, origTopRow);\n");
        js.append("      window.__playerLampState = false;\n");
        js.append("      var pTlTimer = null, pTlLong = false;\n");
        js.append("      pToolsBtn.addEventListener('pointerdown', function() {\n");
        js.append("        clearTimeout(pTlTimer); pTlLong = false;\n");
        js.append("        pTlTimer = setTimeout(function() {\n");
        js.append("          pTlTimer = null; pTlLong = true;\n");
        js.append("          if (navigator.vibrate) navigator.vibrate(40);\n");
        js.append("          window.__playerLampState = !window.__playerLampState;\n");
        js.append("          if (window.PlayerBridge && window.PlayerBridge.triggerBedroomLamp) {\n");
        js.append("            window.PlayerBridge.triggerBedroomLamp(window.__playerLampState);\n");
        js.append("          }\n");
        js.append("        }, 500);\n");
        js.append("      });\n");
        js.append("      pToolsBtn.addEventListener('pointerup', function() {\n");
        js.append("        var wasTap = pTlTimer !== null; clearTimeout(pTlTimer); pTlTimer = null;\n");
        js.append("        if (wasTap && !pTlLong) {\n");
        js.append("          if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("          if (window.PlayerBridge && window.PlayerBridge.openToolsMenu) window.PlayerBridge.openToolsMenu();\n");
        js.append("        }\n");
        js.append("      });\n");
        js.append("      pToolsBtn.addEventListener('pointerleave', function() { clearTimeout(pTlTimer); pTlTimer = null; });\n");
        js.append("      pToolsBtn.addEventListener('pointercancel', function() { clearTimeout(pTlTimer); pTlTimer = null; });\n");
        js.append("      pToolsBtn.addEventListener('contextmenu', function(ev) { ev.preventDefault(); });\n");
        js.append("      window.__syncPlayerScannerPowerBtns = function() {\n");
        js.append("        try {\n");
        js.append("          var pOn = Boolean(window.PlayerBridge && window.PlayerBridge.isScannerPowerOn && window.PlayerBridge.isScannerPowerOn());\n");
        js.append("          var sOn = Boolean(window.PlayerBridge && window.PlayerBridge.isScannerSoundOn && window.PlayerBridge.isScannerSoundOn());\n");
        js.append("          pPwrBtn.classList.toggle('active', pOn);\n");
        js.append("          pSndBtn.classList.toggle('active', sOn);\n");
        js.append("        } catch(e) {}\n");
        js.append("      };\n");
        js.append("      window.__syncPlayerScannerPowerBtns();\n");
        js.append("      setInterval(window.__syncPlayerScannerPowerBtns, 800);\n");
        js.append("      pPwrBtn.addEventListener('click', function() {\n");
        js.append("        if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("        if (window.PlayerBridge && window.PlayerBridge.toggleScannerPower) window.PlayerBridge.toggleScannerPower();\n");
        js.append("        window.__syncPlayerScannerPowerBtns();\n");
        js.append("      });\n");
        js.append("      pSndBtn.addEventListener('click', function() {\n");
        js.append("        if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("        if (window.PlayerBridge && window.PlayerBridge.toggleScannerSound) window.PlayerBridge.toggleScannerSound();\n");
        js.append("        window.__syncPlayerScannerPowerBtns();\n");
        js.append("      });\n");
        js.append("    }\n");
        js.append("    origTopRow.className = 'player-nav-row';\n");
        js.append("    var newScannerBtn = origBackBtn.cloneNode(true);\n");
        js.append("    newScannerBtn.innerText = 'SCANNER';\n");
        js.append("    origTopRow.replaceChild(newScannerBtn, origBackBtn);\n");
        js.append("    newScannerBtn.addEventListener('click', function() {\n");
        js.append("      if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("      if (!window.__isBroadcastRadioMode) {\n");
        js.append("        window.__stopAllRadioAndNativeAudio();\n");
        js.append("      }\n");
        js.append("      if (window.markCurrentListAsVisited) window.markCurrentListAsVisited();\n");
        js.append("      var dw = document.getElementById('device-wrapper');\n");
        js.append("      if (dw) dw.classList.add('fading-out');\n");
        js.append("      setTimeout(function() { if (window.PlayerBridge) window.PlayerBridge.closePlayerKeepRadio(); }, 180);\n");
        js.append("    });\n");

        js.append("    var modeSwitchBtn = document.createElement('button');\n");
        js.append("    modeSwitchBtn.id = 'btn-switch-radio-archive';\n");
        js.append("    modeSwitchBtn.className = 'btn';\n");
        js.append("    modeSwitchBtn.type = 'button';\n");
        js.append("    modeSwitchBtn.innerText = 'RADIO';\n");
        js.append("    origTopRow.insertBefore(modeSwitchBtn, newScannerBtn.nextSibling);\n");
        js.append("    modeSwitchBtn.addEventListener('click', function() {\n");
        js.append("      if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("      window.setAppMode(!window.__isBroadcastRadioMode);\n");
        js.append("    });\n");

        js.append("    var oldContBtn = document.getElementById('btn-mode-cont');\n");
        js.append("    if (oldContBtn) {\n");
        js.append("      var cBtn = oldContBtn.cloneNode(true);\n");
        js.append("      cBtn.id = 'btn-mode-cont';\n");
        js.append("      oldContBtn.parentNode.replaceChild(cBtn, oldContBtn);\n");
        js.append("      window.__playModeState = 0;\n");
        js.append("      window.__isLoopMode = false;\n");
        js.append("      cBtn.addEventListener('click', function() {\n");
        js.append("        window.__playModeState = (window.__playModeState + 1) % 3;\n");
        js.append("        isCont = (window.__playModeState === 1);\n");
        js.append("        window.__isLoopMode = (window.__playModeState === 2);\n");
        js.append("        cBtn.classList.toggle('active', window.__playModeState !== 0);\n");
        js.append("        var lbl = window.__playModeState === 0 ? 'CONT: OFF' : (window.__playModeState === 1 ? 'CONT: ON' : 'LOOP: 1');\n");
        js.append("        cBtn.innerText = lbl;\n");
        js.append("      });\n");
        js.append("    }\n");

        js.append("    var dspBtn = document.createElement('button');\n");
        js.append("    dspBtn.id = 'btn-dsp-filter';\n");
        js.append("    dspBtn.className = 'btn';\n");
        js.append("    dspBtn.type = 'button';\n");
        js.append("    window.__syncArchiveDspBtn = function(mode, eqPct, nrPct) {\n");
        js.append("      var m = Math.max(0, Math.min(5, parseInt(mode, 10) || 0));\n");
        js.append("      var eqOn = ((m & 1) === 1) && ((parseInt(eqPct, 10) || 0) > 0);\n");
        js.append("      var nrLvl = m >> 1;\n");
        js.append("      var nP = (nrLvl > 0) ? Math.max(0, Math.min(100, parseInt(nrPct, 10) || 0)) : 0;\n");
        js.append("      if (nrLvl > 0 && nP === 0) nP = (nrLvl === 2 ? 100 : 55);\n");
        js.append("      var lbl = 'DSP: OFF';\n");
        js.append("      if (eqOn && nP > 0) lbl = 'EQ+NR ' + nP;\n");
        js.append("      else if (nP > 0) lbl = (nP >= 100 ? 'NR: MAX' : ('NR: ' + nP + '%'));\n");
        js.append("      else if (eqOn) lbl = 'DSP: EQ';\n");
        js.append("      dspBtn.classList.toggle('active', eqOn || nP > 0);\n");
        js.append("      dspBtn.classList.toggle('nr-med', nP > 0 && nP < 75);\n");
        js.append("      dspBtn.classList.toggle('nr-max', nP >= 75);\n");
        js.append("      dspBtn.innerText = lbl;\n");
        js.append("    };\n");
        js.append("    if (window.PlayerBridge && window.PlayerBridge.getArchiveDspStateCsv) {\n");
        js.append("      var stParts = String(window.PlayerBridge.getArchiveDspStateCsv()).split(',');\n");
        js.append("      window.__syncArchiveDspBtn(stParts[0], stParts[1], stParts[2]);\n");
        js.append("    } else { dspBtn.innerText = 'DSP: OFF'; }\n");
        js.append("    var aDspT = null, aDspTapT = null, aDspLong = false;\n");
        js.append("    dspBtn.addEventListener('pointerdown', function(ev) {\n");
        js.append("      if (ev.type === 'mousedown' && ev.button !== 0) return;\n");
        js.append("      clearTimeout(aDspT); aDspLong = false;\n");
        js.append("      aDspT = setTimeout(function() {\n");
        js.append("        aDspT = null; aDspLong = true; clearTimeout(aDspTapT); aDspTapT = null;\n");
        js.append("        if (navigator.vibrate) navigator.vibrate(35);\n");
        js.append("        if (window.PlayerBridge && window.PlayerBridge.openAudioSlidersMenu) window.PlayerBridge.openAudioSlidersMenu();\n");
        js.append("      }, 500);\n");
        js.append("    });\n");
        js.append("    dspBtn.addEventListener('pointerup', function() {\n");
        js.append("      var wasTap = aDspT !== null; clearTimeout(aDspT); aDspT = null;\n");
        js.append("      if (wasTap && !aDspLong) {\n");
        js.append("        if (aDspTapT !== null) {\n");
        js.append("          clearTimeout(aDspTapT); aDspTapT = null;\n");
        js.append("          if (navigator.vibrate) navigator.vibrate([18, 45, 18]);\n");
        js.append("          if (window.PlayerBridge && window.PlayerBridge.toggleArchiveDspAllOffRestore) {\n");
        js.append("            var pD = String(window.PlayerBridge.toggleArchiveDspAllOffRestore()).split(',');\n");
        js.append("            window.__syncArchiveDspBtn(pD[0], pD[1], pD[2]);\n");
        js.append("          }\n");
        js.append("        } else {\n");
        js.append("          aDspTapT = setTimeout(function() {\n");
        js.append("            aDspTapT = null;\n");
        js.append("            if (navigator.vibrate) navigator.vibrate(25);\n");
        js.append("            if (window.PlayerBridge && window.PlayerBridge.cycleArchiveDspMode) {\n");
        js.append("              var p2 = String(window.PlayerBridge.cycleArchiveDspMode()).split(',');\n");
        js.append("              window.__syncArchiveDspBtn(p2[0], p2[1], p2[2]);\n");
        js.append("            }\n");
        js.append("          }, 260);\n");
        js.append("        }\n");
        js.append("      }\n");
        js.append("    });\n");
        js.append("    dspBtn.addEventListener('pointerleave', function() { clearTimeout(aDspT); aDspT = null; });\n");
        js.append("    dspBtn.addEventListener('pointercancel', function() { clearTimeout(aDspT); aDspT = null; });\n");
        js.append("    dspBtn.addEventListener('contextmenu', function(e) { e.preventDefault(); });\n");
        js.append("    origTopRow.appendChild(dspBtn);\n");

        js.append("    var oldTtsBtn = document.getElementById('btn-mode-tts');\n");
        js.append("    if (oldTtsBtn) oldTtsBtn.remove();\n");
        js.append("  }\n");

        js.append("  window.__archiveFilterMode = 0;\n");
        js.append("  window.__discoveryMode = false;\n");
        js.append("  window.__discoveryFilterMode = 1;\n");
        js.append("  window.__selectedDiscFreq = '';\n");
        js.append("  window.__hiddenDiscFreqs = {};\n");
        js.append("  try { window.__hiddenDiscFreqs = JSON.parse(localStorage.getItem('proscan_hidden_disc_freqs_v1') || '{}'); } catch(e) {}\n");
        js.append("  window.__discoveryLogMap = {};\n");
        js.append("  window.__knownDbFreqs = {};\n");
        js.append("  window.__knownDbLockedOut = {};\n");
        js.append("  window.__knownDbSearchLockedOut = {};\n");
        js.append("  window.__knownDbFreqList = [];\n");
        js.append("  window.__knownDbCount = 0;\n");
        js.append("  window.__knownDbLockedCount = 0;\n");
        js.append("  window.__selectedRecKeys = {};\n");
        js.append("  window.__syncMobileDeleteBar = function() {\n");
        js.append("    var selBtn = document.getElementById('btn-del-sel');\n");
        js.append("    var allBtn = document.getElementById('btn-del-all');\n");
        js.append("    var selAllCb = document.getElementById('mob-sel-all');\n");
        js.append("    if (window.__discoveryMode) {\n");
        js.append("      var hidN = Object.keys(window.__hiddenDiscFreqs || {}).length;\n");
        js.append("      if (selBtn) { selBtn.innerText = 'REFRESH DISCOVERY'; selBtn.disabled = false; selBtn.classList.remove('has-sel'); }\n");
        js.append("      if (allBtn) { allBtn.innerText = hidN ? ('SHOW HIDDEN (' + hidN + ')') : 'NO HIDDEN FREQS'; allBtn.disabled = (hidN === 0); }\n");
        js.append("      return;\n");
        js.append("    }\n");
        js.append("    var selCnt = 0;\n");
        js.append("    for (var i = 0; i < filteredRecs.length; i++) {\n");
        js.append("      var k = filteredRecs[i].fileId || filteredRecs[i].fileName;\n");
        js.append("      if (window.__selectedRecKeys[k]) selCnt++;\n");
        js.append("    }\n");
        js.append("    if (selBtn) { selBtn.innerText = 'DEL SELECTED (' + selCnt + ')'; selBtn.disabled = (selCnt === 0); selBtn.classList.toggle('has-sel', selCnt > 0); }\n");
        js.append("    if (allBtn) { allBtn.innerText = filteredRecs.length ? ('DEL ALL (' + filteredRecs.length + ')') : 'DEL ALL LISTED'; allBtn.disabled = (filteredRecs.length === 0); }\n");
        js.append("    if (selAllCb) {\n");
        js.append("      selAllCb.checked = (filteredRecs.length > 0 && selCnt === filteredRecs.length);\n");
        js.append("      selAllCb.indeterminate = (selCnt > 0 && selCnt < filteredRecs.length);\n");
        js.append("    }\n");
        js.append("  };\n");
        js.append("  window.__requestDeleteRecordings = function(items, promptTitle) {\n");
        js.append("    if (!items || !items.length) return;\n");
        js.append("    var payload = items.map(function(r) {\n");
        js.append("      return { fileId: r.fileId || '', fileName: r.fileName || '', dateStr: r.dateStr || '', relPath: r.relPath || '' };\n");
        js.append("    });\n");
        js.append("    if (window.PlayerBridge && window.PlayerBridge.deleteRecordings) {\n");
        js.append("      window.PlayerBridge.deleteRecordings(JSON.stringify(payload), promptTitle || ('Delete ' + payload.length + ' recording(s)?'));\n");
        js.append("    }\n");
        js.append("  };\n");
        js.append("  window.__onNativeRecordingsDeleted = function(deletedJsonStr, failedCount, errMsg) {\n");
        js.append("    var deletedArr = [];\n");
        js.append("    try { deletedArr = JSON.parse(deletedJsonStr || '[]'); } catch(e) {}\n");
        js.append("    if (deletedArr.length > 0) {\n");
        js.append("      var delMap = {};\n");
        js.append("      if (!window.__deletedDriveIds) window.__deletedDriveIds = {};\n");
        js.append("      deletedArr.forEach(function(it) {\n");
        js.append("        if (it.fileId) { delMap[it.fileId] = true; window.__deletedDriveIds[it.fileId] = true; delete window.__selectedRecKeys[it.fileId]; }\n");
        js.append("        if (it.fileName) { delMap[it.fileName] = true; window.__deletedDriveIds[it.fileName] = true; delete window.__selectedRecKeys[it.fileName]; }\n");
        js.append("      });\n");
        js.append("      try { localStorage.setItem('proscan_deleted_recs_v1', JSON.stringify(window.__deletedDriveIds)); } catch(e) {}\n");
        js.append("      if ((window.__activePlayingFileId && delMap[window.__activePlayingFileId]) || (window.__activePlayingRecordKey && delMap[window.__activePlayingRecordKey])) {\n");
        js.append("        if (window.__stopAllRadioAndNativeAudio) window.__stopAllRadioAndNativeAudio();\n");
        js.append("        if (typeof setPlayingUI === 'function') setPlayingUI(false);\n");
        js.append("        window.__activePlayingFileId = '';\n");
        js.append("        window.__activePlayingRecordKey = '';\n");
        js.append("      }\n");
        js.append("      allRecs = allRecs.filter(function(r) {\n");
        js.append("        var k = r.fileId || r.fileName;\n");
        js.append("        return !delMap[k] && !delMap[r.fileName];\n");
        js.append("      });\n");
        js.append("      var ro = document.getElementById('track-main-readout');\n");
        js.append("      if (ro) ro.innerText = 'DELETED ' + deletedArr.length + ' FILE(S) FROM GDRIVE';\n");
        js.append("      window.renderPlaylist();\n");
        js.append("    } else if (errMsg) {\n");
        js.append("      var ro2 = document.getElementById('track-main-readout');\n");
        js.append("      if (ro2) ro2.innerText = 'DELETE FAILED: ' + String(errMsg).slice(0, 48).toUpperCase();\n");
        js.append("    }\n");
        js.append("  };\n");
        js.append("  window.__syncPlayerFilterBar = function() {\n");
        js.append("    var dBtn = document.getElementById('btn-discovery-mode');\n");
        js.append("    var fBtn = document.getElementById('btn-filter-unread');\n");
        js.append("    var hdrEl = document.querySelector('.screen-log-header');\n");
        js.append("    var delRowEl = document.getElementById('archive-del-row');\n");
        js.append("    if (dBtn) dBtn.classList.toggle('active', Boolean(window.__discoveryMode));\n");
        js.append("    if (delRowEl && !window.__isBroadcastRadioMode) delRowEl.style.setProperty('display', 'grid', 'important');\n");
        js.append("    if (window.__discoveryMode) {\n");
        js.append("      if (fBtn) { fBtn.innerText = (window.__discoveryFilterMode === 2) ? 'VOICE' : 'SEARCH'; fBtn.classList.toggle('active', window.__discoveryFilterMode === 2); }\n");
        js.append("      if (hdrEl && !window.__isBroadcastRadioMode) hdrEl.style.setProperty('display', 'none', 'important');\n");
        js.append("    } else {\n");
        js.append("      if (fBtn) { var lbs = ['ALL', 'NEW', 'UNPLAY']; fBtn.innerText = lbs[window.__archiveFilterMode || 0]; fBtn.classList.toggle('active', (window.__archiveFilterMode || 0) !== 0); }\n");
        js.append("      if (hdrEl && !window.__isBroadcastRadioMode) hdrEl.style.setProperty('display', 'grid', 'important');\n");
        js.append("    }\n");
        js.append("    if (window.__syncMobileDeleteBar) window.__syncMobileDeleteBar();\n");
        js.append("  };\n");
        js.append("  var fRow = document.getElementById('date-select').parentNode;\n");
        js.append("  if (fRow && !document.getElementById('radio-crud-row')) {\n");
        js.append("    fRow.className = 'filter-row-archive';\n");
        js.append("    var sBoxEl = document.getElementById('search-box');\n");
        js.append("    var discBtn = document.getElementById('btn-discovery-mode');\n");
        js.append("    if (!discBtn) {\n");
        js.append("      discBtn = document.createElement('button');\n");
        js.append("      discBtn.id = 'btn-discovery-mode';\n");
        js.append("      discBtn.className = 'btn';\n");
        js.append("      discBtn.type = 'button';\n");
        js.append("      discBtn.innerText = 'DISCOVERY';\n");
        js.append("      if (sBoxEl && sBoxEl.nextSibling) fRow.insertBefore(discBtn, sBoxEl.nextSibling);\n");
        js.append("      else fRow.appendChild(discBtn);\n");
        js.append("    }\n");
        js.append("    var fltBtn = document.getElementById('btn-filter-unread');\n");
        js.append("    if (!fltBtn) {\n");
        js.append("      fltBtn = document.createElement('button');\n");
        js.append("      fltBtn.id = 'btn-filter-unread';\n");
        js.append("      fltBtn.className = 'btn';\n");
        js.append("      fltBtn.type = 'button';\n");
        js.append("      fltBtn.innerText = 'ALL';\n");
        js.append("      if (discBtn && discBtn.nextSibling) {\n");
        js.append("        fRow.insertBefore(fltBtn, discBtn.nextSibling);\n");
        js.append("      } else {\n");
        js.append("        fRow.appendChild(fltBtn);\n");
        js.append("      }\n");
        js.append("    }\n");
        js.append("    discBtn.addEventListener('click', function() {\n");
        js.append("      if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("      window.__discoveryMode = !window.__discoveryMode;\n");
        js.append("      window.__selectedDiscFreq = '';\n");
        js.append("      if (window.__discoveryMode) {\n");
        js.append("        window.__discoveryFilterMode = 1;\n");
        js.append("        if (window.PlayerBridge && window.PlayerBridge.fetchDiscoveryMeta) window.PlayerBridge.fetchDiscoveryMeta();\n");
        js.append("      }\n");
        js.append("      window.__syncPlayerFilterBar();\n");
        js.append("      window.renderPlaylist();\n");
        js.append("    });\n");
        js.append("    fltBtn.addEventListener('click', function() {\n");
        js.append("      if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("      if (window.__discoveryMode) {\n");
        js.append("        window.__discoveryFilterMode = (window.__discoveryFilterMode === 1) ? 2 : 1;\n");
        js.append("      } else {\n");
        js.append("        window.__archiveFilterMode = (window.__archiveFilterMode + 1) % 3;\n");
        js.append("      }\n");
        js.append("      window.__syncPlayerFilterBar();\n");
        js.append("      window.renderPlaylist();\n");
        js.append("    });\n");

        js.append("    var delBar = document.createElement('div');\n");
        js.append("    delBar.id = 'archive-del-row'; delBar.className = 'archive-del-bar';\n");
        js.append("    delBar.innerHTML = '<button class=\"btn\" type=\"button\" id=\"btn-del-sel\" disabled>DEL SELECTED (0)</button><button class=\"btn\" type=\"button\" id=\"btn-del-all\" disabled>DEL ALL LISTED</button>';\n");
        js.append("    fRow.parentNode.appendChild(delBar);\n");
        js.append("    document.getElementById('btn-del-sel').addEventListener('click', function() {\n");
        js.append("      if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("      if (window.__discoveryMode) {\n");
        js.append("        if (window.PlayerBridge && window.PlayerBridge.fetchDiscoveryMeta) window.PlayerBridge.fetchDiscoveryMeta();\n");
        js.append("        if (window.PlayerBridge && window.PlayerBridge.refreshRecordings) window.PlayerBridge.refreshRecordings();\n");
        js.append("        document.getElementById('track-main-readout').innerText = 'REFRESHING DISCOVERY...';\n");
        js.append("        return;\n");
        js.append("      }\n");
        js.append("      var chosen = filteredRecs.filter(function(r){ return Boolean(window.__selectedRecKeys[r.fileId || r.fileName]); });\n");
        js.append("      if (!chosen.length) return;\n");
        js.append("      window.__requestDeleteRecordings(chosen, 'Delete ' + chosen.length + ' selected recording(s)?');\n");
        js.append("    });\n");
        js.append("    document.getElementById('btn-del-all').addEventListener('click', function() {\n");
        js.append("      if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("      if (window.__discoveryMode) {\n");
        js.append("        window.__hiddenDiscFreqs = {};\n");
        js.append("        localStorage.setItem('proscan_hidden_disc_freqs_v1', '{}');\n");
        js.append("        document.getElementById('track-main-readout').innerText = 'RESTORED ALL HIDDEN FREQUENCIES';\n");
        js.append("        window.renderPlaylist();\n");
        js.append("        return;\n");
        js.append("      }\n");
        js.append("      if (!filteredRecs.length) return;\n");
        js.append("      var qVal = (document.getElementById('search-box').value || '').trim();\n");
        js.append("      var lbl = qVal ? ('ALL ' + filteredRecs.length + ' listed recordings matching \"' + qVal + '\"') : ('ALL ' + filteredRecs.length + ' listed recordings');\n");
        js.append("      window.__requestDeleteRecordings(filteredRecs.slice(), 'Delete ' + lbl + '?');\n");
        js.append("    });\n");

        js.append("    var rBar = document.createElement('div');\n");
        js.append("    rBar.id = 'radio-crud-row'; rBar.className = 'radio-crud-bar';\n");
        js.append("    rBar.innerHTML = '<button class=\"btn\" type=\"button\" id=\"btn-rad-edit\">MANAGE</button><button class=\"btn\" type=\"button\" id=\"btn-rad-up\">&#9650; UP</button><button class=\"btn\" type=\"button\" id=\"btn-rad-dn\">&#9660; DN</button><button class=\"btn\" type=\"button\" id=\"btn-rad-del\">DEL</button>';\n");
        js.append("    fRow.parentNode.appendChild(rBar);\n");

        js.append("    document.getElementById('btn-rad-edit').addEventListener('click', function() {\n");
        js.append("      var stObj = (window.__radioIdx >= 0 && window.__radioIdx < window.__radioStations.length) ? window.__radioStations[window.__radioIdx] : {};\n");
        js.append("      if (window.PlayerBridge && window.PlayerBridge.openStationJsonMenu) {\n");
        js.append("        window.PlayerBridge.openStationJsonMenu(window.__radioIdx, stObj.name || '', stObj.url || '');\n");
        js.append("      }\n");
        js.append("    });\n");
        js.append("    document.getElementById('btn-rad-up').addEventListener('click', function() {\n");
        js.append("      var idx = window.__radioIdx;\n");
        js.append("      if (idx <= 0 || idx >= window.__radioStations.length) return;\n");
        js.append("      if (navigator.vibrate) navigator.vibrate(15);\n");
        js.append("      var tmp = window.__radioStations[idx - 1];\n");
        js.append("      window.__radioStations[idx - 1] = window.__radioStations[idx];\n");
        js.append("      window.__radioStations[idx] = tmp;\n");
        js.append("      window.__radioIdx = idx - 1;\n");
        js.append("      window.__saveRadioStations(false);\n");
        js.append("      window.renderPlaylist();\n");
        js.append("    });\n");
        js.append("    document.getElementById('btn-rad-dn').addEventListener('click', function() {\n");
        js.append("      var idx = window.__radioIdx;\n");
        js.append("      if (idx < 0 || idx >= window.__radioStations.length - 1) return;\n");
        js.append("      if (navigator.vibrate) navigator.vibrate(15);\n");
        js.append("      var tmp = window.__radioStations[idx + 1];\n");
        js.append("      window.__radioStations[idx + 1] = window.__radioStations[idx];\n");
        js.append("      window.__radioStations[idx] = tmp;\n");
        js.append("      window.__radioIdx = idx + 1;\n");
        js.append("      window.__saveRadioStations(false);\n");
        js.append("      window.renderPlaylist();\n");
        js.append("    });\n");
        js.append("    document.getElementById('btn-rad-del').addEventListener('click', function() {\n");
        js.append("      if (window.__radioStations.length === 0 || window.__radioIdx < 0 || window.__radioIdx >= window.__radioStations.length) return;\n");
        js.append("      if (navigator.vibrate) navigator.vibrate(25);\n");
        js.append("      window.__radioStations.splice(window.__radioIdx, 1);\n");
        js.append("      if (window.__radioIdx >= window.__radioStations.length) window.__radioIdx = window.__radioStations.length - 1;\n");
        js.append("      window.__saveRadioStations(false);\n");
        js.append("      window.renderPlaylist();\n");
        js.append("      if (window.__radioStations.length > 0 && window.__radioIdx >= 0) {\n");
        js.append("        window.selectRadioStationOnly(window.__radioIdx);\n");
        js.append("      } else {\n");
        js.append("        document.getElementById('track-main-readout').innerText = 'NO STATIONS // TAP MANAGE';\n");
        js.append("      }\n");
        js.append("    });\n");
        js.append("  }\n");
        js.append("  window.__normalizeStationList = function(arr) {\n");
        js.append("    if (!Array.isArray(arr)) return [];\n");
        js.append("    var out = [];\n");
        js.append("    arr.forEach(function(item) {\n");
        js.append("      if (item && item.name && item.url) {\n");
        js.append("        out.push({ name: String(item.name).trim(), url: String(item.url).trim() });\n");
        js.append("      }\n");
        js.append("    });\n");
        js.append("    return out;\n");
        js.append("  };\n");
        js.append("  try {\n");
        js.append("    var savedSt = JSON.parse(localStorage.getItem('proscan_radio_stations_v3') || '[]');\n");
        js.append("    window.__radioStations = window.__normalizeStationList(savedSt);\n");
        js.append("  } catch(e) { window.__radioStations = []; }\n");

        js.append("  window.__saveRadioStations = function(exportToDownloads) {\n");
        js.append("    try {\n");
        js.append("      var sJson = JSON.stringify(window.__radioStations);\n");
        js.append("      localStorage.setItem('proscan_radio_stations_v3', sJson);\n");
        js.append("      if (window.PlayerBridge && window.PlayerBridge.saveStationsJson) {\n");
        js.append("        window.PlayerBridge.saveStationsJson(sJson, Boolean(exportToDownloads));\n");
        js.append("      }\n");
        js.append("    } catch(e) {}\n");
        js.append("  };\n");
        js.append("  window.__saveRadioStations(false);\n");

        js.append("  window.onNativeStationsJsonLoaded = function(jsonStr) {\n");
        js.append("    try {\n");
        js.append("      var arr = window.__normalizeStationList(JSON.parse(jsonStr));\n");
        js.append("      window.__radioStations = arr;\n");
        js.append("      window.__radioIdx = arr.length > 0 ? 0 : -1;\n");
        js.append("      localStorage.setItem('proscan_radio_stations_v3', JSON.stringify(arr));\n");
        js.append("      window.renderPlaylist();\n");
        js.append("      if (arr.length > 0) window.selectRadioStationOnly(0);\n");
        js.append("    } catch(e) {}\n");
        js.append("  };\n");

        js.append("  window.onNativeStationSaved = function(editIdx, name, url) {\n");
        js.append("    try {\n");
        js.append("      var stItem = { name: String(name || '').trim(), url: String(url || '').trim() };\n");
        js.append("      if (!stItem.name || !stItem.url) return;\n");
        js.append("      if (typeof editIdx === 'number' && editIdx >= 0 && editIdx < window.__radioStations.length) {\n");
        js.append("        window.__radioStations[editIdx] = stItem;\n");
        js.append("        window.__radioIdx = editIdx;\n");
        js.append("      } else {\n");
        js.append("        window.__radioStations.push(stItem);\n");
        js.append("        window.__radioIdx = window.__radioStations.length - 1;\n");
        js.append("      }\n");
        js.append("      window.__saveRadioStations(false);\n");
        js.append("      window.renderPlaylist();\n");
        js.append("      window.selectRadioStationOnly(window.__radioIdx);\n");
        js.append("    } catch(e) {}\n");
        js.append("  };\n");

        js.append("  window.__isBroadcastRadioMode = false;\n");
        js.append("  window.__radioIdx = window.__radioStations.length > 0 ? 0 : -1;\n");
        js.append("  window.__activeRadioUrl = ").append(activeBgRadioUrl).append(";\n");

        js.append("  window.__startWebAudioFallback = function(url, token) {\n");
        js.append("    if (token !== window.__streamLaunchToken) return;\n");
        js.append("    try {\n");
        js.append("      if (window.PlayerBridge && window.PlayerBridge.stopAudio) window.PlayerBridge.stopAudio();\n");
        js.append("      var wa = window.__webRadioAudio;\n");
        js.append("      wa.removeAttribute('crossorigin');\n");
        js.append("      wa.src = url;\n");
        js.append("      wa.volume = (window.__radioVolPct !== undefined ? window.__radioVolPct : 50) / 100;\n");
        js.append("      wa.onplaying = function() {\n");
        js.append("        if (token !== window.__streamLaunchToken) return;\n");
        js.append("        clearTimeout(window.__webRadioFallbackTimer);\n");
        js.append("        if (window.PlayerBridge && window.PlayerBridge.setWebStreamActive) window.PlayerBridge.setWebStreamActive(true);\n");
        js.append("        if (window.onNativePlayStarted) window.onNativePlayStarted();\n");
        js.append("      };\n");
        js.append("      wa.play().catch(function(){\n");
        js.append("        if (window.onNativePlayError) window.onNativePlayError('STREAM OFFLINE');\n");
        js.append("      });\n");
        js.append("    } catch(e) {}\n");
        js.append("  };\n");

        js.append("  window.__startHybridLiveStream = function(url, name) {\n");
        js.append("    window.__stopAllRadioAndNativeAudio();\n");
        js.append("    var myToken = window.__streamLaunchToken;\n");
        js.append("    clearTimeout(window.__webRadioFallbackTimer);\n");
        js.append("    window.__webRadioFallbackTimer = setTimeout(function() {\n");
        js.append("      if (myToken === window.__streamLaunchToken && !isPlayingNow) {\n");
        js.append("        window.__startWebAudioFallback(url, myToken);\n");
        js.append("      }\n");
        js.append("    }, 3800);\n");
        js.append("    if (window.PlayerBridge && window.PlayerBridge.playLiveStreamUrlWithName) {\n");
        js.append("      window.PlayerBridge.playLiveStreamUrlWithName(url, name || 'RADIO');\n");
        js.append("    } else if (window.PlayerBridge && window.PlayerBridge.playLiveStreamUrl) {\n");
        js.append("      window.PlayerBridge.playLiveStreamUrl(url);\n");
        js.append("    }\n");
        js.append("  };\n");

        js.append("  window.__seenOnPrevVisit = JSON.parse(localStorage.getItem('proscan_seen_visit_ids_v1') || '{}');\n");
        js.append("  window.__playedDriveIds = JSON.parse(localStorage.getItem('proscan_played_recs_v1') || '{}');\n");

        js.append("  var mb = document.getElementById('mech-bay');\n");
        js.append("  if (mb && !document.getElementById('deck-global-badge')) {\n");
        js.append("    var bdg = document.createElement('div'); bdg.id = 'deck-global-badge'; bdg.className = 'deck-track-badge';\n");
        js.append("    bdg.innerHTML = '<span id=\"badge-ch-name\">READY // SELECT TRACK</span><span id=\"badge-ch-freq\">---.----</span>';\n");
        js.append("    mb.appendChild(bdg);\n");
        js.append("    var vu = document.createElement('div'); vu.id = 'reactive-vu-strip';\n");
        js.append("    var segs = ''; for (var s=0; s<14; s++) segs += '<div class=\"rvu-seg\"></div>';\n");
        js.append("    vu.innerHTML = segs; mb.appendChild(vu);\n");

        js.append("    var cdWell = document.querySelector('.cd-well');\n");
        js.append("    if (cdWell) {\n");
        js.append("      var sled = document.createElement('div'); sled.id = 'cd-laser-sled';\n");
        js.append("      cdWell.appendChild(sled);\n");
        js.append("      var dCd = document.getElementById('deck-cd');\n");
        js.append("      var leftWing = document.createElement('div'); leftWing.className = 'hw-side-panel'; leftWing.style.cssText = 'left:12px;top:36px;';\n");
        js.append("      leftWing.innerHTML = '<div class=\"hw-pill\" style=\"color:#38bdf8;\">MASTER TEMPO</div><div class=\"hw-pill\">JOG: VINYL</div><div class=\"hw-pill\">CUE / LOOP</div><div class=\"hw-vu-dial\"><div class=\"hw-vu-needle\" id=\"cd-vu-l\"></div></div>';\n");
        js.append("      var rightWing = document.createElement('div'); rightWing.className = 'hw-side-panel'; rightWing.style.cssText = 'right:14px;top:36px;';\n");
        js.append("      rightWing.innerHTML = '<div class=\"hw-pill\">TEMPO ±8%</div><div class=\"hw-fader-track\"><div class=\"hw-fader-knob\"></div></div>';\n");
        js.append("      dCd.appendChild(leftWing); dCd.appendChild(rightWing);\n");
        js.append("    }\n");

        js.append("    var dVinyl = document.getElementById('deck-vinyl');\n");
        js.append("    if (dVinyl) {\n");
        js.append("      var ttTopLeft = document.createElement('div'); ttTopLeft.className = 'hw-side-panel'; ttTopLeft.style.cssText = 'left:8px;top:36px;align-items:flex-start;';\n");
        js.append("      ttTopLeft.innerHTML = '<div class=\"hw-pill\" style=\"font-size:6.5px;color:#cbd5e1;padding:2px 5px;\">SL-1200MK2</div><div style=\"display:flex;align-items:center;gap:4px;font-family:monospace;font-size:7px;color:#22c55e;font-weight:800;\"><span style=\"width:6px;height:6px;border-radius:50%;background:#22c55e;box-shadow:0 0 6px #22c55e;display:inline-block;\"></span>QUARTZ</div>';\n");
        js.append("      var ttLeft = document.createElement('div'); ttLeft.className = 'hw-side-panel'; ttLeft.style.cssText = 'left:8px;bottom:24px;align-items:flex-start;background:rgba(0,0,0,0.55);padding:4px 5px;border-radius:5px;border:1px solid rgba(255,255,255,0.1);';\n");
        js.append("      ttLeft.innerHTML = '<div class=\"hw-pill\" style=\"border-color:#38bdf8;color:#f8fafc;padding:2px 4px;font-size:6.5px;\">START/STOP</div><div style=\"display:flex;gap:3px;\"><div class=\"hw-pill\" style=\"color:#ef4444;border-color:#ef4444;font-size:6.5px;padding:1px 4px;\">33</div><div class=\"hw-pill\" style=\"font-size:6.5px;padding:1px 4px;\">45</div></div>';\n");
        js.append("      var ttRight = document.createElement('div'); ttRight.className = 'hw-side-panel'; ttRight.style.cssText = 'right:10px;bottom:26px;';\n");
        js.append("      ttRight.innerHTML = '<div class=\"hw-pill\">PITCH ±8</div><div class=\"hw-fader-track\" style=\"height:84px;\"><div class=\"hw-fader-knob\" style=\"top:36px;\"></div></div>';\n");
        js.append("      dVinyl.appendChild(ttTopLeft); dVinyl.appendChild(ttLeft); dVinyl.appendChild(ttRight);\n");
        js.append("    }\n");

        js.append("    var rStage = document.querySelector('.r2r-stage');\n");
        js.append("    if (rStage) {\n");
        js.append("      var reels = rStage.querySelectorAll('.r2r-reel');\n");
        js.append("      if (reels.length >= 2) { reels[0].id = 'r2r-reel-left'; reels[1].id = 'r2r-reel-right'; }\n");
        js.append("      var bridge = document.createElement('div'); bridge.className = 'r2r-lower-bridge';\n");
        js.append("      bridge.innerHTML = '' +\n");
        js.append("        '<div style=\"display:flex;align-items:center;gap:6px;\">' +\n");
        js.append("          '<div class=\"hw-vu-dial\"><div class=\"hw-vu-needle\" id=\"r2r-vu-l\"></div></div>' +\n");
        js.append("          '<div style=\"font-family:monospace;font-size:7px;font-weight:800;color:#94a3b8;line-height:1.2;\">CH 1<br><span style=\"color:#22c55e;\">BIAS</span></div>' +\n");
        js.append("        '</div>' +\n");
        js.append("        '<div style=\"font-family:monospace;font-size:7.5px;font-weight:900;color:#e2e8f0;letter-spacing:1px;text-align:center;\">NAGRA IV-S<br><span style=\"font-size:6.5px;color:#38bdf8;\">15 IPS // MASTER</span></div>' +\n");
        js.append("        '<div style=\"display:flex;align-items:center;gap:6px;\">' +\n");
        js.append("          '<div style=\"font-family:monospace;font-size:7px;font-weight:800;color:#94a3b8;line-height:1.2;text-align:right;\">CH 2<br><span style=\"color:#facc15;\">PEAK</span></div>' +\n");
        js.append("          '<div class=\"hw-vu-dial\"><div class=\"hw-vu-needle\" id=\"r2r-vu-r\"></div></div>' +\n");
        js.append("        '</div>';\n");
        js.append("      rStage.appendChild(bridge);\n");
        js.append("    }\n");
        js.append("  }\n");

        js.append("  window.__audioLevel = 0;\n");
        js.append("  window.__audioProgress = 0;\n");

        js.append("  window.onNativeTelemetry = function(sec, totSec, prog, level) {\n");
        js.append("    window.__audioProgress = prog || 0;\n");
        js.append("    window.__audioLevel = level || 0;\n");
        js.append("    if (!window.__isBroadcastRadioMode && typeof window.onNativeTimeUpdate === 'function') window.onNativeTimeUpdate(sec, totSec);\n");
        js.append("    if (window.__isBroadcastRadioMode) {\n");
        js.append("      document.getElementById('time-cur').innerText = 'VOL';\n");
        js.append("      document.getElementById('time-tot').innerText = (window.__radioVolPct !== undefined ? window.__radioVolPct : 50) + '%';\n");
        js.append("    }\n");
        js.append("    var arm = document.querySelector('.tt-tonearm');\n");
        js.append("    if (arm) arm.style.transform = 'rotate(' + (20 + window.__audioProgress * 18).toFixed(2) + 'deg)';\n");
        js.append("    var spL = document.querySelector('.c-spool.left'), spR = document.querySelector('.c-spool.right');\n");
        js.append("    if (spL && spR) {\n");
        js.append("      var szL = 64 - (window.__audioProgress * 22), szR = 42 + (window.__audioProgress * 22);\n");
        js.append("      spL.style.width = szL + 'px'; spL.style.height = szL + 'px';\n");
        js.append("      spR.style.width = szR + 'px'; spR.style.height = szR + 'px';\n");
        js.append("    }\n");
        js.append("    var rrL = document.getElementById('r2r-reel-left'), rrR = document.getElementById('r2r-reel-right');\n");
        js.append("    if (rrL && rrR) {\n");
        js.append("      var pL = Math.round(72 - window.__audioProgress * 32), pR = Math.round(40 + window.__audioProgress * 32);\n");
        js.append("      rrL.style.boxShadow = 'inset 0 0 0 ' + (28 - pL/3) + 'px #18181b, 0 6px 14px rgba(0,0,0,0.9)';\n");
        js.append("      rrR.style.boxShadow = 'inset 0 0 0 ' + (28 - pR/3) + 'px #18181b, 0 6px 14px rgba(0,0,0,0.9)';\n");
        js.append("    }\n");
        js.append("    var deg = -35 + (window.__audioLevel * 72);\n");
        js.append("    ['cd-vu-l','r2r-vu-l','r2r-vu-r'].forEach(function(id, i){\n");
        js.append("      var ndl = document.getElementById(id);\n");
        js.append("      if (ndl) {\n");
        js.append("        var chDiff = (window.__audioLevel > 0.05) ? (i % 2 === 0 ? 2.5 : -2.5) : 0;\n");
        js.append("        ndl.style.transform = 'rotate(' + Math.min(38, Math.max(-35, deg + chDiff)).toFixed(1) + 'deg)';\n");
        js.append("      }\n");
        js.append("    });\n");
        js.append("    var sled = document.getElementById('cd-laser-sled');\n");
        js.append("    if (sled) {\n");
        js.append("      var dist = -22 - (window.__audioProgress * 36);\n");
        js.append("      sled.style.transform = 'translateX(' + dist.toFixed(1) + 'px) scale(' + (0.85 + window.__audioLevel*0.65).toFixed(2) + ')';\n");
        js.append("    }\n");
        js.append("    var activeSegs = window.__audioLevel < 0.04 ? 0 : Math.round(window.__audioLevel * 14);\n");
        js.append("    document.querySelectorAll('#reactive-vu-strip .rvu-seg').forEach(function(seg, idx) {\n");
        js.append("      if (idx < activeSegs) {\n");
        js.append("        var col = idx >= 11 ? '#ef4444' : (idx >= 8 ? '#facc15' : '#22c55e');\n");
        js.append("        seg.style.background = col; seg.style.boxShadow = '0 0 5px ' + col;\n");
        js.append("      } else {\n");
        js.append("        seg.style.background = '#1e293b'; seg.style.boxShadow = 'none';\n");
        js.append("      }\n");
        js.append("    });\n");
        js.append("  };\n");
        js.append("  var oldCanvas = document.getElementById('hack-canvas');\n");
        js.append("  if (oldCanvas) {\n");
        js.append("    var hCanvas = oldCanvas.cloneNode(true);\n");
        js.append("    oldCanvas.parentNode.replaceChild(hCanvas, oldCanvas);\n");
        js.append("    var hCtx = hCanvas.getContext('2d'), hPhase = 0, smoothLvl = 0.01;\n");
        js.append("    var barHeights = [], peaks = [];\n");
        js.append("    for (var p=0; p<28; p++) { barHeights.push(2.5); peaks.push(2.5); }\n");
        js.append("    function drawProSigintScope() {\n");
        js.append("      requestAnimationFrame(drawProSigintScope);\n");
        js.append("      if (document.documentElement.getAttribute('data-deck') !== 'hack') return;\n");
        js.append("      var W = hCanvas.width, H = hCanvas.height;\n");
        js.append("      hCtx.clearRect(0, 0, W, H);\n");
        js.append("      var rawTarget = isPlayingNow ? Math.max(0.015, window.__audioLevel * 0.95) : 0.01;\n");
        js.append("      smoothLvl += (rawTarget - smoothLvl) * 0.25;\n");
        js.append("      hCtx.strokeStyle = 'rgba(57,255,20,0.11)'; hCtx.lineWidth = 1;\n");
        js.append("      hCtx.beginPath();\n");
        js.append("      for (var gx = 0; gx < W; gx += 38) { hCtx.moveTo(gx, 0); hCtx.lineTo(gx, H); }\n");
        js.append("      for (var gy = 0; gy < H; gy += 28) { hCtx.moveTo(0, gy); hCtx.lineTo(W, gy); }\n");
        js.append("      hCtx.stroke();\n");
        js.append("      hCtx.fillStyle = '#38bdf8'; hCtx.font = 'bold 8.5px monospace';\n");
        js.append("      var dbm = (isPlayingNow && smoothLvl > 0.04) ? (-88 + Math.round(smoothLvl * 48)) : -98;\n");
        js.append("      hCtx.fillText('RF: ' + dbm + ' dBm  //  BW: 12.5kHz  //  DEMOD: NFM', 8, 12);\n");
        js.append("      hCtx.fillStyle = (isPlayingNow && smoothLvl > 0.04) ? '#39ff14' : '#64748b';\n");
        js.append("      hCtx.fillText((isPlayingNow && smoothLvl > 0.04) ? 'CARRIER: LOCKED' : 'CARRIER: SQUELCH', W - 96, 12);\n");
        js.append("      hCtx.strokeStyle = 'rgba(56,189,248,0.38)'; hCtx.lineWidth = 1.4;\n");
        js.append("      hCtx.beginPath();\n");
        js.append("      for (var x2 = 0; x2 < W; x2 += 3) {\n");
        js.append("        var env2 = Math.sin((x2 / W) * Math.PI);\n");
        js.append("        var y2 = 54 + Math.sin(x2 * 0.045 - hPhase * 0.65) * env2 * (smoothLvl * 28);\n");
        js.append("        if (x2 === 0) hCtx.moveTo(x2, y2); else hCtx.lineTo(x2, y2);\n");
        js.append("      }\n");
        js.append("      hCtx.stroke();\n");
        js.append("      hCtx.strokeStyle = '#39ff14'; hCtx.lineWidth = 2.2;\n");
        js.append("      hCtx.beginPath();\n");
        js.append("      for (var x = 0; x < W; x += 2) {\n");
        js.append("        var env = Math.sin((x / W) * Math.PI);\n");
        js.append("        var w1 = Math.sin(x * 0.04 + hPhase) * Math.cos(x * 0.018 - hPhase * 0.45);\n");
        js.append("        var w2 = Math.sin(x * 0.09 - hPhase * 0.8) * 0.25;\n");
        js.append("        var y = 54 + ((w1 + w2) * env * (smoothLvl * 38));\n");
        js.append("        if (x === 0) hCtx.moveTo(x, y); else hCtx.lineTo(x, y);\n");
        js.append("      }\n");
        js.append("      hCtx.stroke();\n");
        js.append("      var barW = 10, gap = 3, startX = 10, baseY = H - 6;\n");
        js.append("      for (var b = 0; b < 28; b++) {\n");
        js.append("        var bell = Math.sin(((b + 1) / 29) * Math.PI);\n");
        js.append("        var wave = 0.55 + 0.45 * Math.sin(b * 0.42 + hPhase * 0.85) * Math.cos(b * 0.21 - hPhase * 0.5);\n");
        js.append("        var goalH = (isPlayingNow && smoothLvl > 0.04) ? Math.max(3, Math.min(42, bell * wave * smoothLvl * 54)) : 2.5;\n");
        js.append("        barHeights[b] += (goalH - barHeights[b]) * 0.24;\n");
        js.append("        var curH = barHeights[b];\n");
        js.append("        if (curH >= peaks[b]) peaks[b] = curH;\n");
        js.append("        else peaks[b] = Math.max(2.5, peaks[b] - 0.22);\n");
        js.append("        var bx = startX + b * (barW + gap);\n");
        js.append("        var grad = hCtx.createLinearGradient(0, baseY - 42, 0, baseY);\n");
        js.append("        grad.addColorStop(0, '#facc15'); grad.addColorStop(0.4, '#22c55e'); grad.addColorStop(1, '#15803d');\n");
        js.append("        hCtx.fillStyle = grad;\n");
        js.append("        hCtx.fillRect(bx, baseY - curH, barW, curH);\n");
        js.append("        hCtx.fillStyle = 'rgba(56,189,248,0.85)';\n");
        js.append("        hCtx.fillRect(bx, baseY - peaks[b] - 2, barW, 1.5);\n");
        js.append("      }\n");
        js.append("      hPhase += isPlayingNow ? (0.05 + smoothLvl * 0.12) : 0.015;\n");
        js.append("    }\n");
        js.append("    drawProSigintScope();\n");
        js.append("  }\n");

        js.append("  window.selectRadioStationOnly = function(idx) {\n");
        js.append("    if (idx < 0 || idx >= window.__radioStations.length) return;\n");
        js.append("    window.__radioIdx = idx;\n");
        js.append("    var stObj = window.__radioStations[idx];\n");
        js.append("    document.getElementById('track-main-readout').innerText = stObj.name;\n");
        js.append("    document.getElementById('cassette-lbl-left').innerText = stObj.name;\n");
        js.append("    document.getElementById('cassette-lbl-right').innerText = 'RADIO';\n");
        js.append("    var bCh = document.getElementById('badge-ch-name'), bFr = document.getElementById('badge-ch-freq');\n");
        js.append("    if (bCh) bCh.innerText = stObj.name;\n");
        js.append("    if (bFr) bFr.innerText = '';\n");
        js.append("    document.querySelectorAll('.radio-tile').forEach(function(el, i){ el.classList.toggle('selected', i === idx); });\n");
        js.append("  };\n");

        js.append("  window.playRadioStationIndex = function(idx) {\n");
        js.append("    if (idx < 0 || idx >= window.__radioStations.length) return;\n");
        js.append("    window.__stopAllRadioAndNativeAudio();\n");
        js.append("    window.__radioIdx = idx;\n");
        js.append("    var stObj = window.__radioStations[idx];\n");
        js.append("    window.__activeRadioUrl = stObj.url;\n");
        js.append("    document.getElementById('track-main-readout').innerText = stObj.name;\n");
        js.append("    document.getElementById('cassette-lbl-left').innerText = stObj.name;\n");
        js.append("    document.getElementById('cassette-lbl-right').innerText = 'ON AIR';\n");
        js.append("    var bCh = document.getElementById('badge-ch-name'), bFr = document.getElementById('badge-ch-freq');\n");
        js.append("    if (bCh) bCh.innerText = stObj.name;\n");
        js.append("    if (bFr) bFr.innerText = 'ON AIR';\n");
        js.append("    window.renderPlaylist();\n");
        js.append("    window.__startHybridLiveStream(stObj.url, stObj.name);\n");
        js.append("  };\n");

        js.append("  window.setAppMode = function(radioMode, skipAnim) {\n");
        js.append("    var dw = document.getElementById('device-wrapper');\n");
        js.append("    if (dw && !skipAnim) dw.classList.add('fading-out');\n");
        js.append("    setTimeout(function() {\n");
        js.append("      var wasRadio = window.__isBroadcastRadioMode;\n");
        js.append("      window.__isBroadcastRadioMode = Boolean(radioMode);\n");
        js.append("      if (wasRadio !== window.__isBroadcastRadioMode && !skipAnim) {\n");
        js.append("        window.__stopAllRadioAndNativeAudio();\n");
        js.append("        setPlayingUI(false);\n");
        js.append("      }\n");
        js.append("      var swBtn = document.getElementById('btn-switch-radio-archive');\n");
        js.append("      var navRowEl = swBtn ? swBtn.parentNode : document.querySelector('.player-nav-row');\n");
        js.append("      var hdr = document.querySelector('.screen-log-header');\n");
        js.append("      var fRowEl = document.getElementById('date-select').parentNode;\n");
        js.append("      var delRowEl = document.getElementById('archive-del-row');\n");
        js.append("      var cRowEl = document.getElementById('radio-crud-row');\n");
        js.append("      var cModeBtn = document.getElementById('btn-mode-cont');\n");
        js.append("      var dspBtnEl = document.getElementById('btn-dsp-filter');\n");
        js.append("      var skBar = document.getElementById('seek-slider');\n");
        js.append("      if (window.__isBroadcastRadioMode) {\n");
        js.append("        if (navRowEl) navRowEl.classList.add('radio-mode-nav');\n");
        js.append("        if (swBtn) swBtn.innerText = 'ARCHIVE';\n");
        js.append("        if (typeof applyDeck === 'function') applyDeck(typeof window.__radioDeckIdx === 'number' ? window.__radioDeckIdx : deckIdx, true);\n");
        js.append("        else document.getElementById('deck-mode-hud').innerText = 'BROADCAST // TUNER';\n");
        js.append("        if (hdr) hdr.style.setProperty('display', 'none', 'important');\n");
        js.append("        if (fRowEl) fRowEl.style.setProperty('display', 'none', 'important');\n");
        js.append("        if (delRowEl) delRowEl.style.setProperty('display', 'none', 'important');\n");
        js.append("        if (cRowEl) cRowEl.style.setProperty('display', 'grid', 'important');\n");
        js.append("        if (cModeBtn) cModeBtn.style.display = 'none';\n");
        js.append("        if (dspBtnEl) dspBtnEl.style.display = 'none';\n");
        js.append("        if (window.__syncPlayerLiteBars) window.__syncPlayerLiteBars();\n");
        js.append("        if (skBar) {\n");
        js.append("          skBar.min = 0; skBar.max = 100;\n");
        js.append("          skBar.value = window.__radioVolPct !== undefined ? window.__radioVolPct : 50;\n");
        js.append("        }\n");
        js.append("        document.getElementById('time-cur').innerText = 'VOL';\n");
        js.append("        document.getElementById('time-tot').innerText = (window.__radioVolPct !== undefined ? window.__radioVolPct : 50) + '%';\n");
        js.append("        if (").append(isBgRadioPlaying).append(" && window.__activeRadioUrl) {\n");
        js.append("          var activeIdx = window.__radioStations.findIndex(function(s){ return s.url === window.__activeRadioUrl; });\n");
        js.append("          if (activeIdx !== -1) window.__radioIdx = activeIdx;\n");
        js.append("          setPlayingUI(true);\n");
        js.append("        }\n");
        js.append("        window.renderPlaylist();\n");
        js.append("        if (window.__radioStations.length > 0) {\n");
        js.append("          if (window.__radioIdx < 0 || window.__radioIdx >= window.__radioStations.length) window.__radioIdx = 0;\n");
        js.append("          window.selectRadioStationOnly(window.__radioIdx);\n");
        js.append("        } else {\n");
        js.append("          document.getElementById('track-main-readout').innerText = 'NO STATIONS // TAP MANAGE';\n");
        js.append("          var bCh = document.getElementById('badge-ch-name'), bFr = document.getElementById('badge-ch-freq');\n");
        js.append("          if (bCh) bCh.innerText = 'NO STATIONS LOADED';\n");
        js.append("          if (bFr) bFr.innerText = '';\n");
        js.append("        }\n");
        js.append("      } else {\n");
        js.append("        if (window.PlayerBridge && window.PlayerBridge.markArchiveSeenNow) window.PlayerBridge.markArchiveSeenNow();\n");
        js.append("        if (navRowEl) navRowEl.classList.remove('radio-mode-nav');\n");
        js.append("        if (swBtn) swBtn.innerText = 'RADIO';\n");
        js.append("        if (typeof applyDeck === 'function') applyDeck(typeof window.__archiveDeckIdx === 'number' ? window.__archiveDeckIdx : deckIdx, true);\n");
        js.append("        if (hdr) {\n");
        js.append("          hdr.style.setProperty('display', 'grid', 'important');\n");
        js.append("          hdr.innerHTML = '<input type=\"checkbox\" id=\"mob-sel-all\" title=\"Select all\"><span>DATE</span><span>TIME</span><span>FREQ</span><span>DUR</span><span>NAME</span><span></span>';\n");
        js.append("          var mSa = document.getElementById('mob-sel-all');\n");
        js.append("          if (mSa) {\n");
        js.append("            mSa.onchange = function() {\n");
        js.append("              var chk = Boolean(mSa.checked);\n");
        js.append("              for (var si = 0; si < filteredRecs.length; si++) {\n");
        js.append("                var sk = filteredRecs[si].fileId || filteredRecs[si].fileName;\n");
        js.append("                if (chk) window.__selectedRecKeys[sk] = true;\n");
        js.append("                else delete window.__selectedRecKeys[sk];\n");
        js.append("              }\n");
        js.append("              window.renderPlaylist();\n");
        js.append("            };\n");
        js.append("          }\n");
        js.append("        }\n");
        js.append("        if (fRowEl) fRowEl.style.setProperty('display', 'grid', 'important');\n");
        js.append("        if (delRowEl) delRowEl.style.setProperty('display', 'grid', 'important');\n");
        js.append("        if (cRowEl) cRowEl.style.setProperty('display', 'none', 'important');\n");
        js.append("        if (cModeBtn) cModeBtn.style.display = 'flex';\n");
        js.append("        if (dspBtnEl) dspBtnEl.style.display = 'flex';\n");
        js.append("        if (window.__syncPlayerLiteBars) window.__syncPlayerLiteBars();\n");
        js.append("        if (skBar) skBar.value = 0;\n");
        js.append("        window.__activePlayingFileId = '';\n");
        js.append("        window.renderPlaylist();\n");
        js.append("        if (curIdx >= 0 && curIdx < filteredRecs.length) {\n");
        js.append("          window.selectIndexOnly(curIdx);\n");
        js.append("        } else if (filteredRecs.length > 0) {\n");
        js.append("          window.selectIndexOnly(0);\n");
        js.append("        } else {\n");
        js.append("          document.getElementById('track-main-readout').innerText = 'SELECT A RECORDING';\n");
        js.append("          document.getElementById('cassette-lbl-left').innerText = 'PROSCAN C-90';\n");
        js.append("          document.getElementById('cassette-lbl-right').innerText = 'HI-BIAS CrO2';\n");
        js.append("          var bCh = document.getElementById('badge-ch-name'), bFr = document.getElementById('badge-ch-freq');\n");
        js.append("          if (bCh) bCh.innerText = 'READY // SELECT TRACK';\n");
        js.append("          if (bFr) bFr.innerText = '---.----';\n");
        js.append("          document.getElementById('time-cur').innerText = '00:00';\n");
        js.append("          document.getElementById('time-tot').innerText = '00:00';\n");
        js.append("        }\n");
        js.append("      }\n");
        js.append("      if (dw) dw.classList.remove('fading-out');\n");
        js.append("    }, skipAnim ? 0 : 150);\n");
        js.append("  };\n");

        /* Ensure onDriveRecordingsLoaded Preserves Transcript & relPath Fields */
        js.append("  var origOnDriveLoaded = window.onDriveRecordingsLoaded;\n");
        js.append("  window.onDriveRecordingsLoaded = function(jsonStr) {\n");
        js.append("    if (origOnDriveLoaded) origOnDriveLoaded(jsonStr);\n");
        js.append("    try {\n");
        js.append("      var rawArr = JSON.parse(jsonStr);\n");
        js.append("      var trMap = {}, relMap = {};\n");
        js.append("      rawArr.forEach(function(it){\n");
        js.append("        if (it.fileId && it.transcript) trMap[it.fileId] = it.transcript;\n");
        js.append("        if (it.fileId && it.relPath) relMap[it.fileId] = it.relPath;\n");
        js.append("      });\n");
        js.append("      allRecs.forEach(function(r){\n");
        js.append("        if (r.fileId && trMap[r.fileId]) r.transcript = trMap[r.fileId];\n");
        js.append("        if (r.fileId && relMap[r.fileId]) r.relPath = relMap[r.fileId];\n");
        js.append("      });\n");
        js.append("      window.renderPlaylist();\n");
        js.append("    } catch(e) {}\n");
        js.append("  };\n");

        js.append("  window.selectIndexOnly = function(idx) {\n");
        js.append("    if (idx < 0 || idx >= filteredRecs.length) return;\n");
        js.append("    curIdx = idx;\n");
        js.append("    var r = filteredRecs[idx];\n");
        js.append("    var trSuffix = (r.transcript && r.transcript.length > 0) ? (' — \"' + r.transcript + '\"') : '';\n");
        js.append("    document.getElementById('track-main-readout').innerText = 'READY: ' + r.name + ' • ' + r.freq + trSuffix;\n");
        js.append("    document.getElementById('cassette-lbl-left').innerText = r.name;\n");
        js.append("    document.getElementById('cassette-lbl-right').innerText = r.freq + ' (' + r.timeStr + ')';\n");
        js.append("    var bCh = document.getElementById('badge-ch-name'), bFr = document.getElementById('badge-ch-freq');\n");
        js.append("    if (bCh) bCh.innerText = r.name + ' (' + r.timeStr + ')';\n");
        js.append("    if (bFr) bFr.innerText = r.freq;\n");
        js.append("    document.getElementById('time-cur').innerText = '00:00';\n");
        js.append("    document.getElementById('time-tot').innerText = r.dur || '00:03';\n");
        js.append("    document.querySelectorAll('.rec-row').forEach(function(el, i){ el.classList.toggle('selected', i === idx); });\n");
        js.append("  };\n");

        js.append("  window.markCurrentListAsVisited = function() {\n");
        js.append("    try {\n");
        js.append("      allRecs.forEach(function(r){ window.__seenOnPrevVisit[r.fileId || r.fileName] = true; });\n");
        js.append("      localStorage.setItem('proscan_seen_visit_ids_v1', JSON.stringify(window.__seenOnPrevVisit));\n");
        js.append("    } catch(e) {}\n");
        js.append("  };\n");

        js.append("  function discEsc(s) { return String(s || '').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/\"/g,'&quot;'); }\n");
        js.append("  function classifyUkBand(fStr) {\n");
        js.append("    var f = parseFloat(fStr);\n");
        js.append("    if (!isFinite(f)) return 'RF BAND';\n");
        js.append("    if (f >= 26.9 && f <= 28.0) return 'CB 27MHz';\n");
        js.append("    if (f >= 66 && f < 88) return 'VHF LOW';\n");
        js.append("    if (f >= 108 && f <= 137.05) return 'AIRBAND';\n");
        js.append("    if (f >= 144 && f <= 146.05) return '2M HAM';\n");
        js.append("    if (f >= 156 && f <= 162.1) return 'MARINE';\n");
        js.append("    if (f > 162.1 && f <= 174.5) return 'VHF BIZ';\n");
        js.append("    if (f >= 225 && f <= 400) return 'MIL AIR';\n");
        js.append("    if (f >= 430 && f <= 440) return '70CM HAM';\n");
        js.append("    if (f >= 446.0 && f <= 446.25) return 'PMR446';\n");
        js.append("    if (f >= 440 && f <= 470.5) return 'UHF BIZ';\n");
        js.append("    return 'RF BAND';\n");
        js.append("  }\n");
        js.append("  function isUnknownSearchName(nm, fq) {\n");
        js.append("    var s = String(nm || '').trim();\n");
        js.append("    if (!s || s === '---' || s.toLowerCase() === 'unknown') return true;\n");
        js.append("    var sl = s.toLowerCase(), fl = String(fq || '').trim().toLowerCase();\n");
        js.append("    if (fl && sl === fl) return true;\n");
        js.append("    if (/^\\d+(\\.\\d+)?\\s*(mhz|khz)?$/i.test(s)) return true;\n");
        js.append("    return /(search|srch|custom|limit|close\\s*call|service|quick|band\\s*\\d)/i.test(s);\n");
        js.append("  }\n");
        js.append("  function findSavedDbChannel(fqStr) {\n");
        js.append("    if (!window.__knownDbCount) return null;\n");
        js.append("    var num = parseFloat(fqStr);\n");
        js.append("    if (!isFinite(num) || num <= 0) return null;\n");
        js.append("    var k4 = num.toFixed(4);\n");
        js.append("    if (Object.prototype.hasOwnProperty.call(window.__knownDbFreqs, k4)) return { name: window.__knownDbFreqs[k4] || '', key: k4, lockedOut: Boolean(window.__knownDbLockedOut[k4]) };\n");
        js.append("    for (var i = 0; i < window.__knownDbFreqList.length; i++) {\n");
        js.append("      if (Math.abs(window.__knownDbFreqList[i].mhz - num) <= 0.00105) return { name: window.__knownDbFreqList[i].name || '', key: k4, lockedOut: Boolean(window.__knownDbFreqList[i].lockedOut) };\n");
        js.append("    }\n");
        js.append("    return null;\n");
        js.append("  }\n");
        js.append("  function isSearchLockedOutFreq(fqStr) {\n");
        js.append("    var num = parseFloat(fqStr);\n");
        js.append("    if (!isFinite(num) || num <= 0) return false;\n");
        js.append("    var k4 = num.toFixed(4);\n");
        js.append("    if (window.__knownDbSearchLockedOut && window.__knownDbSearchLockedOut[k4]) return true;\n");
        js.append("    var keys = Object.keys(window.__knownDbSearchLockedOut || {});\n");
        js.append("    for (var i = 0; i < keys.length; i++) {\n");
        js.append("      var m = parseFloat(keys[i]);\n");
        js.append("      if (isFinite(m) && Math.abs(m - num) <= 0.00105) return true;\n");
        js.append("    }\n");
        js.append("    return false;\n");
        js.append("  }\n");
        js.append("  function extractLogChannelName(parts) {\n");
        js.append("    for (var idx = parts.length - 1; idx >= 0; idx--) {\n");
        js.append("      var v = String(parts[idx] || '').trim();\n");
        js.append("      if (!v || v === '---') continue;\n");
        js.append("      if (/^\\d{1,4}[\\/\\-]\\d{1,2}[\\/\\-]\\d{1,4}\\s+\\d{1,2}:\\d{2}/.test(v)) break;\n");
        js.append("      return v;\n");
        js.append("    }\n");
        js.append("    return '';\n");
        js.append("  }\n");
        js.append("  function toIsoSortKeyFromLog(tr) {\n");
        js.append("    var s = String(tr || '').trim();\n");
        js.append("    var m = s.match(/^(\\d{1,2})[\\/\\-](\\d{1,2})[\\/\\-](\\d{2,4})\\s+(\\d{1,2}:\\d{2}(?::\\d{2})?)$/);\n");
        js.append("    if (m) {\n");
        js.append("      var p1 = m[1].padStart(2, '0'), p2 = m[2].padStart(2, '0'), yr = m[3].length === 4 ? m[3].slice(2) : m[3].padStart(2, '0');\n");
        js.append("      return yr + '-' + p1 + '-' + p2 + ' ' + m[4];\n");
        js.append("    }\n");
        js.append("    return s;\n");
        js.append("  }\n");
        js.append("  window.__onNativeDiscoveryMeta = function(knownJsonStr, historyText) {\n");
        js.append("    try {\n");
        js.append("      if (knownJsonStr && knownJsonStr.length > 2) {\n");
        js.append("        var obj = JSON.parse(knownJsonStr);\n");
        js.append("        if (obj && obj.freqs) {\n");
        js.append("          window.__knownDbFreqs = obj.freqs;\n");
        js.append("          window.__knownDbLockedOut = (obj.lockedOut && typeof obj.lockedOut === 'object') ? obj.lockedOut : {};\n");
        js.append("          window.__knownDbSearchLockedOut = (obj.searchLockedOut && typeof obj.searchLockedOut === 'object') ? obj.searchLockedOut : {};\n");
        js.append("          window.__knownDbFreqList = [];\n");
        js.append("          Object.keys(obj.freqs).forEach(function(k) {\n");
        js.append("            var m = parseFloat(k);\n");
        js.append("            if (isFinite(m) && m > 0) window.__knownDbFreqList.push({ mhz: m, name: obj.freqs[k] || '', lockedOut: Boolean(window.__knownDbLockedOut[k]) });\n");
        js.append("          });\n");
        js.append("          window.__knownDbCount = window.__knownDbFreqList.length;\n");
        js.append("          window.__knownDbLockedCount = Object.keys(window.__knownDbLockedOut).length;\n");
        js.append("        }\n");
        js.append("      }\n");
        js.append("    } catch(e) {}\n");
        js.append("    try {\n");
        js.append("      if (historyText && historyText.toLowerCase().indexOf('<html') === -1) {\n");
        js.append("        var lines = historyText.trim().split('\\n');\n");
        js.append("        var map = {};\n");
        js.append("        for (var i = 0; i < lines.length; i++) {\n");
        js.append("          var l = lines[i].trim();\n");
        js.append("          if ((l.indexOf(',') === -1 && l.indexOf('\\t') === -1) || l.toLowerCase().indexOf('frequency') === 0) continue;\n");
        js.append("          if (l.indexOf('00:00:00') !== -1 || l.indexOf('00:00:01') !== -1) continue;\n");
        js.append("          var p = l.split(',');\n");
        js.append("          if (p.length < 5) continue;\n");
        js.append("          var fq = (p[0] || '').trim(), tn = (p[1] || '').trim(), nm = extractLogChannelName(p), tr = '';\n");
        js.append("          if (!fq || fq === '---') continue;\n");
        js.append("          for (var j = 0; j < p.length; j++) {\n");
        js.append("            var v = p[j].trim();\n");
        js.append("            if (/^\\d{1,4}[\\/\\-]\\d{1,2}[\\/\\-]\\d{1,4}\\s+\\d{1,2}:\\d{2}(:\\d{2})?$/.test(v)) tr = v;\n");
        js.append("          }\n");
        js.append("          var tp = tr.split(' '), tm = tp.length > 1 ? tp[tp.length - 1] : '';\n");
        js.append("          var isoSk = toIsoSortKeyFromLog(tr);\n");
        js.append("          var entry = map[fq];\n");
        js.append("          if (!entry) { entry = { tone: '', logHits: 0, lastTime: '', logName: '', hasKnownName: false, sawSearchHit: false, sortKey: '' }; map[fq] = entry; }\n");
        js.append("          entry.logHits++;\n");
        js.append("          if (tn && tn !== '---' && tn.toLowerCase() !== 'none' && tn.toLowerCase() !== 'search') entry.tone = tn;\n");
        js.append("          if (tm) entry.lastTime = tm;\n");
        js.append("          if (isUnknownSearchName(nm, fq)) entry.sawSearchHit = true;\n");
        js.append("          if (nm && !isUnknownSearchName(nm, fq)) { entry.logName = nm; entry.hasKnownName = true; }\n");
        js.append("          else if (!entry.logName && nm) entry.logName = nm;\n");
        js.append("          if (isoSk && (!entry.sortKey || isoSk > entry.sortKey)) entry.sortKey = isoSk;\n");
        js.append("        }\n");
        js.append("        window.__discoveryLogMap = map;\n");
        js.append("      }\n");
        js.append("    } catch(e) {}\n");
        js.append("    if (!window.__isBroadcastRadioMode) window.renderPlaylist();\n");
        js.append("  };\n");
        js.append("  function buildDiscoveryGroups() {\n");
        js.append("    var byFreq = {};\n");
        js.append("    for (var i = 0; i < allRecs.length; i++) {\n");
        js.append("      var r = allRecs[i], k = r.fileId || r.fileName;\n");
        js.append("      if (window.__deletedDriveIds && (window.__deletedDriveIds[k] || window.__deletedDriveIds[r.fileName])) continue;\n");
        js.append("      var fq = (r.freq || '').trim();\n");
        js.append("      if (!fq || fq === '---.----' || fq === '---') continue;\n");
        js.append("      if (window.__hiddenDiscFreqs && window.__hiddenDiscFreqs[fq]) continue;\n");
        js.append("      var g = byFreq[fq];\n");
        js.append("      if (!g) { g = { freq: fq, band: classifyUkBand(fq), tone: '', clips: [], transcripts: [], seenTr: {}, voiceCount: 0, logHits: 0, hasKnownName: false, displayName: '', lastTime: '', sortKey: '' }; byFreq[fq] = g; }\n");
        js.append("      g.clips.push(r);\n");
        js.append("      if (!isUnknownSearchName(r.name, fq)) { g.hasKnownName = true; if (!g.displayName) g.displayName = r.name; }\n");
        js.append("      else if (!g.displayName && r.name) g.displayName = r.name;\n");
        js.append("      if (r.transcript && r.transcript.trim()) {\n");
        js.append("        g.voiceCount++;\n");
        js.append("        var tc = r.transcript.trim(), tk = tc.toLowerCase();\n");
        js.append("        if (!g.seenTr[tk] && g.transcripts.length < 4) { g.seenTr[tk] = true; g.transcripts.push(tc); }\n");
        js.append("      }\n");
        js.append("      if (!g.sortKey || (r.sortKey && r.sortKey > g.sortKey)) { g.sortKey = r.sortKey || ''; g.lastTime = r.timeStr || ''; }\n");
        js.append("    }\n");
        js.append("    Object.keys(window.__discoveryLogMap || {}).forEach(function(fq) {\n");
        js.append("      if (window.__hiddenDiscFreqs && window.__hiddenDiscFreqs[fq]) return;\n");
        js.append("      var lm = window.__discoveryLogMap[fq], g = byFreq[fq];\n");
        js.append("      if (!g) { g = { freq: fq, band: classifyUkBand(fq), tone: '', clips: [], transcripts: [], seenTr: {}, voiceCount: 0, logHits: 0, hasKnownName: false, displayName: '', lastTime: '', sortKey: '' }; byFreq[fq] = g; }\n");
        js.append("      if (lm.tone && !g.tone) g.tone = lm.tone;\n");
        js.append("      g.logHits = Math.max(g.logHits, lm.logHits || 0);\n");
        js.append("      if (lm.hasKnownName) { g.hasKnownName = true; if (!g.displayName || isUnknownSearchName(g.displayName, fq)) g.displayName = lm.logName; }\n");
        js.append("      else if (!g.displayName && lm.logName) g.displayName = lm.logName;\n");
        js.append("      if (!g.lastTime && lm.lastTime) g.lastTime = lm.lastTime;\n");
        js.append("      if (!g.sortKey && lm.sortKey) g.sortKey = lm.sortKey;\n");
        js.append("    });\n");
        js.append("    var q = (document.getElementById('search-box').value || '').trim().toLowerCase();\n");
        js.append("    var out = [];\n");
        js.append("    window.__discExcludedInDb = [];\n");
        js.append("    Object.keys(byFreq).forEach(function(fq) {\n");
        js.append("      var g = byFreq[fq];\n");
        js.append("      var lm = (window.__discoveryLogMap || {})[fq];\n");
        js.append("      var sawSearch = Boolean((lm && lm.sawSearchHit) || g.clips.some(function(c){ return isUnknownSearchName(c.name, fq); }));\n");
        js.append("      var savedDb = findSavedDbChannel(fq);\n");
        js.append("      if (savedDb) {\n");
        js.append("        g.hasKnownName = true;\n");
        js.append("        g.lockedOut = Boolean(savedDb.lockedOut);\n");
        js.append("        if (savedDb.name && (!g.displayName || isUnknownSearchName(g.displayName, fq))) g.displayName = savedDb.name;\n");
        js.append("        if (sawSearch) window.__discExcludedInDb.push({ freq: fq, name: savedDb.name || 'Saved Channel', lockedOut: Boolean(savedDb.lockedOut), sortKey: g.sortKey || '' });\n");
        js.append("      }\n");
        js.append("      g.isSearchLockedOut = isSearchLockedOutFreq(fq);\n");
        js.append("      g.hits = Math.max(g.clips.length, g.logHits, 1);\n");
        js.append("      g.isUnknown = !g.hasKnownName;\n");
        js.append("      if (!g.isUnknown) return;\n");
        js.append("      if (window.__discoveryFilterMode === 2 && g.voiceCount === 0) return;\n");
        js.append("      g.latestClip = null;\n");
        js.append("      for (var ci = 0; ci < g.clips.length; ci++) { if (g.clips[ci].transcript && g.clips[ci].transcript.trim()) { g.latestClip = g.clips[ci]; break; } }\n");
        js.append("      if (!g.latestClip && g.clips.length) g.latestClip = g.clips[0];\n");
        js.append("      if (q) {\n");
        js.append("        var hay = (g.freq + ' ' + g.band + ' ' + g.tone + ' ' + g.displayName + ' new search ' + g.transcripts.join(' ')).toLowerCase();\n");
        js.append("        if (hay.indexOf(q) === -1) return;\n");
        js.append("      }\n");
        js.append("      out.push(g);\n");
        js.append("    });\n");
        js.append("    window.__discExcludedInDb.sort(function(a, b) { return b.sortKey.localeCompare(a.sortKey); });\n");
        js.append("    out.sort(function(a, b) { if (b.sortKey !== a.sortKey) return b.sortKey.localeCompare(a.sortKey); return b.hits - a.hits; });\n");
        js.append("    return out;\n");
        js.append("  }\n");

        js.append("  var prevRecCountForLogLed = -1;\n");
        js.append("  window.renderPlaylist = function() {\n");
        js.append("    var box = document.getElementById('playlist-box');\n");
        js.append("    var prevScroll = box.scrollTop;\n");
        js.append("    if (window.__isBroadcastRadioMode) {\n");
        js.append("      document.getElementById('rec-count-hud').innerText = window.__radioStations.length + ' ST';\n");
        js.append("      if (window.__radioStations.length === 0) {\n");
        js.append("        box.innerHTML = '<div style=\"padding:24px 14px;text-align:center;opacity:0.65;font-size:11px;font-family:monospace;\">No stations loaded.<br><br>Tap <b>MANAGE</b> below to Add a Station or Load Stations JSON.</div>';\n");
        js.append("        return;\n");
        js.append("      }\n");
        js.append("      var gMap = window.__radioGuideMap || {};\n");
        js.append("      var rHtml = '<div class=\"radio-grid\">';\n");
        js.append("      for (var j = 0; j < window.__radioStations.length; j++) {\n");
        js.append("        var st = window.__radioStations[j];\n");
        js.append("        var isPl = (st.url === window.__activeRadioUrl && isPlayingNow);\n");
        js.append("        var rCls = (isPl ? 'playing ' : '') + (j === window.__radioIdx ? 'selected' : '');\n");
        js.append("        var gi = gMap[st.name] || null;\n");
        js.append("        var nowH = (gi && gi.now) ? ('<span class=\"rt-now\">NOW: ' + discEsc(gi.now) + '</span>') : '';\n");
        js.append("        var nxtH = (gi && gi.next) ? ('<span class=\"rt-next\">' + (gi.nextTime ? (discEsc(gi.nextTime) + ': ') : 'NEXT: ') + discEsc(gi.next) + '</span>') : '';\n");
        js.append("        rHtml += '<div class=\"radio-tile ' + rCls + '\" data-ridx=\"' + j + '\" title=\"' + discEsc(st.name) + '\"><span class=\"rt-name\">' + discEsc(st.name) + '</span>' + nowH + nxtH + '</div>';\n");
        js.append("      }\n");
        js.append("      rHtml += '</div>';\n");
        js.append("      box.innerHTML = rHtml; box.scrollTop = prevScroll;\n");
        js.append("      box.querySelectorAll('.radio-tile').forEach(function(el) {\n");
        js.append("        el.addEventListener('click', function() {\n");
        js.append("          if (navigator.vibrate) navigator.vibrate(15);\n");
        js.append("          var idx = parseInt(el.getAttribute('data-ridx'), 10);\n");
        js.append("          window.playRadioStationIndex(idx);\n");
        js.append("        });\n");
        js.append("      });\n");
        js.append("      if (window.__requestRadioGuideRefresh) window.__requestRadioGuideRefresh(false);\n");
        js.append("      return;\n");
        js.append("    }\n");

        js.append("    if (prevRecCountForLogLed !== -1 && allRecs.length > prevRecCountForLogLed) {\n");
        js.append("      var lLed = document.getElementById('player-log-led');\n");
        js.append("      if (lLed) { lLed.classList.add('active'); setTimeout(function(){ lLed.classList.remove('active'); }, 1800); }\n");
        js.append("    }\n");
        js.append("    prevRecCountForLogLed = allRecs.length;\n");

        js.append("    if (window.__syncPlayerFilterBar) window.__syncPlayerFilterBar();\n");
        js.append("    if (window.__discoveryMode) {\n");
        js.append("      var groups = buildDiscoveryGroups();\n");
        js.append("      var hidCnt = Object.keys(window.__hiddenDiscFreqs || {}).length;\n");
        js.append("      var dbTag = window.__knownDbCount ? (' • ' + window.__knownDbCount + ' DB' + (window.__knownDbLockedCount ? (' (' + window.__knownDbLockedCount + ' L/O)') : '')) : '';\n");
        js.append("      document.getElementById('rec-count-hud').innerText = groups.length + ' NEW' + dbTag;\n");
        js.append("      filteredRecs = [];\n");
        js.append("      var discPlayMap = {};\n");
        js.append("      for (var gi = 0; gi < groups.length; gi++) {\n");
        js.append("        if (groups[gi].latestClip) { discPlayMap[groups[gi].freq] = filteredRecs.length; filteredRecs.push(groups[gi].latestClip); }\n");
        js.append("      }\n");
        js.append("      var exclList = window.__discExcludedInDb || [];\n");
        js.append("      var exclHtml = exclList.length ? ('<div class=\"disc-db-excl\"><b>Already in ProScan DB (' + exclList.length + ' excluded):</b> ' + exclList.slice(0, 10).map(function(x){ return discEsc(x.freq) + ' &rarr; <b>' + discEsc(x.name) + '</b>' + (x.lockedOut ? ' <span class=\"db-lo-tag\" style=\"margin:0 0 0 3px\">L/O</span>' : ''); }).join(' &bull; ') + '</div>') : '';\n");
        js.append("      if (!groups.length) {\n");
        js.append("        var em = (window.__discoveryFilterMode === 2) ? 'No unsaved frequencies with voice transcripts yet. Tap VOICE to switch back to SEARCH.' : ('No unsaved/new frequencies yet (' + (window.__knownDbCount ? (window.__knownDbCount + ' ProScan DB freqs excluded') : 'all recent hits are already known') + '). Run a Custom/Limit Search to discover new channels.');\n");
        js.append("        box.innerHTML = '<div style=\"padding:16px;text-align:center;opacity:0.7;font-size:10px;font-family:monospace;\">' + em + '</div>' + exclHtml + (hidCnt ? ('<div class=\"disc-footer\">Hidden frequencies: ' + hidCnt + '<button type=\"button\" id=\"disc-unhide-all\">SHOW ALL</button></div>') : '');\n");
        js.append("        var ub0 = document.getElementById('disc-unhide-all');\n");
        js.append("        if (ub0) ub0.onclick = function() { window.__hiddenDiscFreqs = {}; localStorage.setItem('proscan_hidden_disc_freqs_v1', '{}'); window.renderPlaylist(); };\n");
        js.append("        return;\n");
        js.append("      }\n");
        js.append("      var dHtml = '';\n");
        js.append("      for (var di = 0; di < groups.length; di++) {\n");
        js.append("        var dg = groups[di];\n");
        js.append("        var pIdx = (discPlayMap[dg.freq] !== undefined) ? discPlayMap[dg.freq] : -1;\n");
        js.append("        var cKey = dg.latestClip ? (dg.latestClip.fileId || dg.latestClip.fileName) : '';\n");
        js.append("        var isPlC = Boolean(cKey && cKey === window.__activePlayingRecordKey && isPlayingNow);\n");
        js.append("        var isSelC = (dg.freq === window.__selectedDiscFreq);\n");
        js.append("        var clsC = (isPlC ? 'playing ' : '') + (isSelC ? 'selected' : '');\n");
        js.append("        var hitTxt = '×' + dg.hits + (dg.voiceCount ? (' (' + dg.voiceCount + 'v)') : '');\n");
        js.append("        var toneTxt = dg.tone ? (' • ' + discEsc(dg.tone)) : '';\n");
        js.append("        var tagHtml = dg.isSearchLockedOut ? '<span class=\"db-lo-tag\">SRCH L/O</span>' : '<span class=\"disc-new-tag\">NEW</span>';\n");
        js.append("        var playP = (pIdx !== -1) ? ('<button type=\"button\" class=\"disc-pill\" data-act=\"play\" data-pidx=\"' + pIdx + '\" data-fq=\"' + discEsc(dg.freq) + '\">&#9654;</button>') : '';\n");
        js.append("        var clipsP = dg.clips.length ? ('<button type=\"button\" class=\"disc-pill\" data-act=\"clips\" data-fq=\"' + discEsc(dg.freq) + '\">CLIPS(' + dg.clips.length + ')</button>') : '';\n");
        js.append("        var hideP = '<button type=\"button\" class=\"disc-pill\" data-act=\"hide\" data-fq=\"' + discEsc(dg.freq) + '\">&#10005;</button>';\n");
        js.append("        var trBlk = dg.transcripts.length ? ('<div class=\"disc-tr-list\">' + dg.transcripts.map(function(t){ return '<div class=\"disc-tr-item\">\"' + discEsc(t) + '\"</div>'; }).join('') + '</div>') : '';\n");
        js.append("        dHtml += '<div class=\"disc-card ' + clsC + '\" data-fq=\"' + discEsc(dg.freq) + '\" data-pidx=\"' + pIdx + '\">' +\n");
        js.append("          '<div class=\"disc-top\"><span class=\"disc-freq\">' + discEsc(dg.freq) + '</span><span class=\"disc-band\">' + discEsc(dg.band) + '</span>' + tagHtml + '<span class=\"disc-meta\">' + discEsc(hitTxt) + toneTxt + (dg.lastTime ? (' • ' + discEsc(dg.lastTime)) : '') + '</span><span class=\"disc-acts\">' + playP + clipsP + hideP + '</span></div>' + trBlk + '</div>';\n");
        js.append("      }\n");
        js.append("      if (exclHtml) dHtml += exclHtml;\n");
        js.append("      if (hidCnt) dHtml += '<div class=\"disc-footer\">Hidden birdies/noise: ' + hidCnt + '<button type=\"button\" id=\"disc-unhide-all\">SHOW ALL</button></div>';\n");
        js.append("      box.innerHTML = dHtml; box.scrollTop = prevScroll;\n");
        js.append("      var ub1 = document.getElementById('disc-unhide-all');\n");
        js.append("      if (ub1) ub1.onclick = function() { window.__hiddenDiscFreqs = {}; localStorage.setItem('proscan_hidden_disc_freqs_v1', '{}'); window.renderPlaylist(); };\n");
        js.append("      box.querySelectorAll('.disc-pill').forEach(function(btn) {\n");
        js.append("        btn.addEventListener('click', function(ev) {\n");
        js.append("          ev.stopPropagation();\n");
        js.append("          if (navigator.vibrate) navigator.vibrate(15);\n");
        js.append("          var act = btn.getAttribute('data-act'), fq = btn.getAttribute('data-fq');\n");
        js.append("          if (act === 'play') {\n");
        js.append("            window.__selectedDiscFreq = fq;\n");
        js.append("            var pi = parseInt(btn.getAttribute('data-pidx'), 10);\n");
        js.append("            if (pi >= 0 && pi < filteredRecs.length) playIndex(pi);\n");
        js.append("          } else if (act === 'clips') {\n");
        js.append("            window.__discoveryMode = false;\n");
        js.append("            var sb = document.getElementById('search-box'); if (sb) sb.value = fq;\n");
        js.append("            window.__syncPlayerFilterBar();\n");
        js.append("            window.renderPlaylist();\n");
        js.append("          } else if (act === 'hide') {\n");
        js.append("            window.__hiddenDiscFreqs[fq] = true;\n");
        js.append("            localStorage.setItem('proscan_hidden_disc_freqs_v1', JSON.stringify(window.__hiddenDiscFreqs));\n");
        js.append("            document.getElementById('track-main-readout').innerText = 'HIDDEN FREQ: ' + fq;\n");
        js.append("            window.renderPlaylist();\n");
        js.append("          }\n");
        js.append("        });\n");
        js.append("      });\n");
        js.append("      box.querySelectorAll('.disc-card').forEach(function(card) {\n");
        js.append("        card.addEventListener('click', function() {\n");
        js.append("          if (navigator.vibrate) navigator.vibrate(15);\n");
        js.append("          var fq = card.getAttribute('data-fq'), pi = parseInt(card.getAttribute('data-pidx'), 10);\n");
        js.append("          window.__selectedDiscFreq = fq;\n");
        js.append("          if (pi >= 0 && pi < filteredRecs.length) window.selectIndexOnly(pi);\n");
        js.append("          else { curIdx = -1; document.getElementById('track-main-readout').innerText = 'DISCOVERY: ' + fq + ' (LOG HIT ONLY)'; }\n");
        js.append("          box.querySelectorAll('.disc-card').forEach(function(c){ c.classList.toggle('selected', c.getAttribute('data-fq') === fq); });\n");
        js.append("        });\n");
        js.append("      });\n");
        js.append("      return;\n");
        js.append("    }\n");

        js.append("    var q = (document.getElementById('search-box').value || '').trim().toLowerCase();\n");
        js.append("    var fMode = window.__archiveFilterMode || 0;\n");
        js.append("    filteredRecs = allRecs.filter(function(r) {\n");
        js.append("      var key = r.fileId || r.fileName;\n");
        js.append("      if (window.__deletedDriveIds && window.__deletedDriveIds[key]) return false;\n");
        js.append("      var isCurrentlyPlayingTrack = (key && key === window.__activePlayingRecordKey && isPlayingNow);\n");
        js.append("      if (!isCurrentlyPlayingTrack) {\n");
        js.append("        if (fMode === 1 && window.__seenOnPrevVisit && window.__seenOnPrevVisit[key]) return false;\n");
        js.append("        if (fMode === 2 && window.__playedDriveIds && window.__playedDriveIds[key]) return false;\n");
        js.append("      }\n");
        js.append("      var trLower = (r.transcript || '').toLowerCase();\n");
        js.append("      if (q && !r.name.toLowerCase().includes(q) && !r.freq.toLowerCase().includes(q) && !r.timeStr.toLowerCase().includes(q) && !trLower.includes(q)) return false;\n");
        js.append("      return true;\n");
        js.append("    });\n");
        js.append("    document.getElementById('rec-count-hud').innerText = filteredRecs.length + ' RECS';\n");
        js.append("    if (window.__syncMobileDeleteBar) window.__syncMobileDeleteBar();\n");
        js.append("    if (!filteredRecs.length) {\n");
        js.append("      box.innerHTML = '<div style=\"padding:14px;text-align:center;opacity:0.6;font-size:10px;\">No recordings found.</div>';\n");
        js.append("      return;\n");
        js.append("    }\n");
        js.append("    var html = '';\n");
        js.append("    for (var i = 0; i < filteredRecs.length; i++) {\n");
        js.append("      var r = filteredRecs[i];\n");
        js.append("      var rk = r.fileId || r.fileName;\n");
        js.append("      var isChk = Boolean(window.__selectedRecKeys && window.__selectedRecKeys[rk]);\n");
        js.append("      var cls = ((r.fileId && r.fileId === window.__activePlayingFileId && isPlayingNow) ? 'playing ' : '') + (i === curIdx ? 'selected' : '');\n");
        js.append("      var trHtml = (r.transcript && r.transcript.length > 0) ? ('<div class=\"rec-transcript-sub\">\"' + discEsc(r.transcript) + '\"</div>') : '';\n");
        js.append("      var dbBadge = '';\n");
        js.append("      var dbMatch = findSavedDbChannel(r.freq);\n");
        js.append("      if (isUnknownSearchName(r.name, r.freq)) {\n");
        js.append("        if (dbMatch) {\n");
        js.append("          var mLbl = dbMatch.lockedOut ? ('IN DB (L/O): ' + (dbMatch.name || 'Saved')) : ('IN DB: ' + (dbMatch.name || 'Saved'));\n");
        js.append("          dbBadge = '<span class=\"' + (dbMatch.lockedOut ? 'db-lo-tag' : 'db-known-tag') + '\">' + discEsc(mLbl) + '</span>';\n");
        js.append("        } else if (isSearchLockedOutFreq(r.freq)) {\n");
        js.append("          dbBadge = '<span class=\"db-lo-tag\">SRCH L/O</span>';\n");
        js.append("        } else if (window.__knownDbCount > 0) {\n");
        js.append("          dbBadge = '<span class=\"disc-new-tag\">NEW!</span>';\n");
        js.append("        }\n");
        js.append("      } else if (dbMatch && dbMatch.lockedOut) {\n");
        js.append("        dbBadge = '<span class=\"db-lo-tag\">L/O</span>';\n");
        js.append("      }\n");
        js.append("      var shortDate = String(r.ukDate || '').replace(/^(\\d{2}-\\d{2}-)20(\\d{2})$/, '$1$2');\n");
        js.append("      html += '<div class=\"rec-row ' + cls + '\" data-idx=\"' + i + '\">' +\n");
        js.append("        '<input type=\"checkbox\" class=\"rec-chk\" data-k=\"' + discEsc(rk) + '\"' + (isChk ? ' checked' : '') + '>' +\n");
        js.append("        '<span>' + shortDate + '</span><span>' + r.timeStr + '</span><span>' + r.freq + '</span><span>' + r.dur + '</span>' +\n");
        js.append("        '<span title=\"' + discEsc(r.name) + '\">' + dbBadge + discEsc(r.name) + '</span>' +\n");
        js.append("        '<button type=\"button\" class=\"rec-del-btn\" data-idx=\"' + i + '\" title=\"Delete\">&#10005;</button>' +\n");
        js.append("        trHtml + '</div>';\n");
        js.append("    }\n");
        js.append("    box.innerHTML = html; box.scrollTop = prevScroll;\n");
        js.append("    box.querySelectorAll('.rec-chk').forEach(function(cb) {\n");
        js.append("      cb.addEventListener('click', function(ev) { ev.stopPropagation(); });\n");
        js.append("      cb.addEventListener('change', function(ev) {\n");
        js.append("        ev.stopPropagation();\n");
        js.append("        var ck = cb.getAttribute('data-k');\n");
        js.append("        if (cb.checked) window.__selectedRecKeys[ck] = true;\n");
        js.append("        else delete window.__selectedRecKeys[ck];\n");
        js.append("        if (window.__syncMobileDeleteBar) window.__syncMobileDeleteBar();\n");
        js.append("      });\n");
        js.append("    });\n");
        js.append("    box.querySelectorAll('.rec-del-btn').forEach(function(btn) {\n");
        js.append("      btn.addEventListener('click', function(ev) {\n");
        js.append("        ev.stopPropagation();\n");
        js.append("        if (navigator.vibrate) navigator.vibrate(20);\n");
        js.append("        var di = parseInt(btn.getAttribute('data-idx'), 10);\n");
        js.append("        var target = filteredRecs[di];\n");
        js.append("        if (target) window.__requestDeleteRecordings([target], 'Delete \"' + target.name + ' (' + target.freq + ' • ' + target.timeStr + ')\"?');\n");
        js.append("      });\n");
        js.append("    });\n");
        js.append("    box.querySelectorAll('.rec-row').forEach(function(el) {\n");
        js.append("      el.addEventListener('click', function() {\n");
        js.append("        if (navigator.vibrate) navigator.vibrate(15);\n");
        js.append("        window.selectIndexOnly(parseInt(el.getAttribute('data-idx'), 10));\n");
        js.append("      });\n");
        js.append("    });\n");
        js.append("  };\n");

        js.append("  window.__commitPlayedRecordKey = function(key) {\n");
        js.append("    if (!key) return;\n");
        js.append("    window.__playedDriveIds[key] = true;\n");
        js.append("    try { localStorage.setItem('proscan_played_recs_v1', JSON.stringify(window.__playedDriveIds)); } catch(e) {}\n");
        js.append("  };\n");

        js.append("  var origPlayIndex = window.playIndex;\n");
        js.append("  window.playIndex = function(idx) {\n");
        js.append("    if (idx < 0 || idx >= filteredRecs.length) return;\n");
        js.append("    if (window.__activePlayingRecordKey) {\n");
        js.append("      window.__commitPlayedRecordKey(window.__activePlayingRecordKey);\n");
        js.append("    }\n");
        js.append("    window.__stopAllRadioAndNativeAudio();\n");
        js.append("    var r = filteredRecs[idx];\n");
        js.append("    var id = r.fileId || r.fileName;\n");
        js.append("    window.__activePlayingRecordKey = id;\n");
        js.append("    var ro = document.getElementById('track-main-readout');\n");
        js.append("    var trSuffix = (r.transcript && r.transcript.length > 0) ? (' — \"' + r.transcript + '\"') : '';\n");
        js.append("    if (ro) ro.innerText = r.name + ' • ' + r.freq + trSuffix;\n");
        js.append("    var bCh = document.getElementById('badge-ch-name'), bFr = document.getElementById('badge-ch-freq');\n");
        js.append("    if (bCh) bCh.innerText = 'PLAYING: ' + r.name + ' (' + r.timeStr + ')';\n");
        js.append("    if (bFr) bFr.innerText = r.freq;\n");
        js.append("    origPlayIndex(idx);\n");
        js.append("  };\n");

        js.append("  window.onNativePlayEnded = function() {\n");
        js.append("    window.__stopAllRadioAndNativeAudio();\n");
        js.append("    if (window.__isBroadcastRadioMode) { renderPlaylist(); return; }\n");
        js.append("    if (window.__isLoopMode && curIdx >= 0) {\n");
        js.append("      playIndex(curIdx);\n");
        js.append("      return;\n");
        js.append("    }\n");
        js.append("    if (window.__activePlayingRecordKey) {\n");
        js.append("      window.__commitPlayedRecordKey(window.__activePlayingRecordKey);\n");
        js.append("      window.__activePlayingRecordKey = '';\n");
        js.append("    }\n");
        js.append("    window.__activePlayingFileId = '';\n");
        js.append("    renderPlaylist();\n");
        js.append("    if (isCont && curIdx > 0) {\n");
        js.append("      var nextIdx = Math.min(curIdx - 1, filteredRecs.length - 1);\n");
        js.append("      if (nextIdx >= 0) playIndex(nextIdx);\n");
        js.append("    } else if (curIdx >= 0 && curIdx < filteredRecs.length) {\n");
        js.append("      window.selectIndexOnly(curIdx);\n");
        js.append("    } else if (filteredRecs.length > 0) {\n");
        js.append("      window.selectIndexOnly(Math.min(curIdx, filteredRecs.length - 1));\n");
        js.append("    }\n");
        js.append("  };\n");

        js.append("  var oldPlayBtn = document.getElementById('btn-play');\n");
        js.append("  if (oldPlayBtn) {\n");
        js.append("    var newPlayBtn = oldPlayBtn.cloneNode(true);\n");
        js.append("    oldPlayBtn.parentNode.replaceChild(newPlayBtn, oldPlayBtn);\n");
        js.append("    newPlayBtn.addEventListener('click', function() {\n");
        js.append("      if (window.__isBroadcastRadioMode) {\n");
        js.append("        var stObj = window.__radioStations[window.__radioIdx];\n");
        js.append("        if (!stObj) return;\n");
        js.append("        if (window.__activeRadioUrl === stObj.url && isPlayingNow) {\n");
        js.append("          window.__stopAllRadioAndNativeAudio();\n");
        js.append("          setPlayingUI(false); renderPlaylist();\n");
        js.append("        } else {\n");
        js.append("          window.playRadioStationIndex(window.__radioIdx);\n");
        js.append("        }\n");
        js.append("        return;\n");
        js.append("      }\n");
        js.append("      if (curIdx === -1 && filteredRecs.length > 0) curIdx = 0;\n");
        js.append("      if (curIdx >= 0 && curIdx < filteredRecs.length) {\n");
        js.append("        var r = filteredRecs[curIdx];\n");
        js.append("        if (window.__activePlayingFileId === r.fileId && isPlayingNow) {\n");
        js.append("          if (window.PlayerBridge) window.PlayerBridge.togglePause();\n");
        js.append("        } else {\n");
        js.append("          playIndex(curIdx);\n");
        js.append("        }\n");
        js.append("      }\n");
        js.append("    });\n");
        js.append("  }\n");

        js.append("  var oldStopBtn = document.getElementById('btn-stop');\n");
        js.append("  if (oldStopBtn) {\n");
        js.append("    var newStopBtn = oldStopBtn.cloneNode(true);\n");
        js.append("    oldStopBtn.parentNode.replaceChild(newStopBtn, oldStopBtn);\n");
        js.append("    newStopBtn.addEventListener('click', function() {\n");
        js.append("      window.__stopAllRadioAndNativeAudio();\n");
        js.append("      if (window.__isBroadcastRadioMode) {\n");
        js.append("        if (window.__radioStations.length > 0 && window.__radioIdx >= 0) {\n");
        js.append("          window.selectRadioStationOnly(window.__radioIdx);\n");
        js.append("        }\n");
        js.append("      } else {\n");
        js.append("        if (window.__activePlayingRecordKey) {\n");
        js.append("          window.__commitPlayedRecordKey(window.__activePlayingRecordKey);\n");
        js.append("          window.__activePlayingRecordKey = '';\n");
        js.append("        }\n");
        js.append("        window.__activePlayingFileId = '';\n");
        js.append("        window.renderPlaylist();\n");
        js.append("        if (curIdx >= 0 && curIdx < filteredRecs.length) window.selectIndexOnly(curIdx);\n");
        js.append("        else if (filteredRecs.length > 0) window.selectIndexOnly(Math.min(curIdx, filteredRecs.length - 1));\n");
        js.append("        return;\n");
        js.append("      }\n");
        js.append("      window.renderPlaylist();\n");
        js.append("    });\n");
        js.append("  }\n");

        js.append("  var sBox = document.getElementById('search-box');\n");
        js.append("  if (sBox) sBox.addEventListener('input', function() { window.renderPlaylist(); });\n");
        js.append("  window.__radioGuideMap = {};\n");
        js.append("  window.__radioGuideLastMs = 0;\n");
        js.append("  window.__onNativeRadioGuide = function(jsonStr) {\n");
        js.append("    try {\n");
        js.append("      if (jsonStr && jsonStr.length > 2) {\n");
        js.append("        var parsed = JSON.parse(jsonStr);\n");
        js.append("        if (parsed && typeof parsed === 'object') {\n");
        js.append("          window.__radioGuideMap = parsed;\n");
        js.append("          if (window.__isBroadcastRadioMode && typeof window.renderPlaylist === 'function') window.renderPlaylist();\n");
        js.append("        }\n");
        js.append("      }\n");
        js.append("    } catch(e) {}\n");
        js.append("  };\n");
        js.append("  window.__requestRadioGuideRefresh = function(force) {\n");
        js.append("    var nowM = Date.now();\n");
        js.append("    if (!force && (nowM - window.__radioGuideLastMs) < 120000) return;\n");
        js.append("    if (!Array.isArray(window.__radioStations) || !window.__radioStations.length) return;\n");
        js.append("    window.__radioGuideLastMs = nowM;\n");
        js.append("    var pipe = window.__radioStations.map(function(s){ return s && s.name ? s.name : ''; }).filter(Boolean).join('|');\n");
        js.append("    if (window.PlayerBridge && window.PlayerBridge.fetchRadioGuide) window.PlayerBridge.fetchRadioGuide(pipe);\n");
        js.append("  };\n");
        js.append("  setInterval(function() { if (window.__isBroadcastRadioMode && window.__requestRadioGuideRefresh) window.__requestRadioGuideRefresh(false); }, 120000);\n");
        js.append("  if (window.PlayerBridge && window.PlayerBridge.fetchDiscoveryMeta) window.PlayerBridge.fetchDiscoveryMeta();\n");

        if (openInRadio) {
            js.append("  window.setAppMode(true, true);\n");
            if (isBgRadioPlaying) {
                js.append("  if (window.PlayerBridge && window.PlayerBridge.attachActiveRadioSession) window.PlayerBridge.attachActiveRadioSession();\n");
            }
        } else {
            js.append("  var initHdr = document.querySelector('.screen-log-header');\n");
            js.append("  if (initHdr && !document.getElementById('mob-sel-all')) {\n");
            js.append("    initHdr.innerHTML = '<input type=\"checkbox\" id=\"mob-sel-all\" title=\"Select all\"><span>DATE</span><span>TIME</span><span>FREQ</span><span>DUR</span><span>NAME</span><span></span>';\n");
            js.append("    var initSa = document.getElementById('mob-sel-all');\n");
            js.append("    if (initSa) {\n");
            js.append("      initSa.onchange = function() {\n");
            js.append("        var chk = Boolean(initSa.checked);\n");
            js.append("        for (var si = 0; si < filteredRecs.length; si++) {\n");
            js.append("          var sk = filteredRecs[si].fileId || filteredRecs[si].fileName;\n");
            js.append("          if (chk) window.__selectedRecKeys[sk] = true;\n");
            js.append("          else delete window.__selectedRecKeys[sk];\n");
            js.append("        }\n");
            js.append("        window.renderPlaylist();\n");
            js.append("      };\n");
            js.append("    }\n");
            js.append("  }\n");
        }
        js.append("})();");

        if (playerWeb != null) playerWeb.evaluateJavascript(js.toString(), null);
    }
    private void stopArchiveOnlyPlayer() {
        releaseEqualizer();
        currentStreamReqId++;
        liveStreamTapLevel = -1f;
        lastStreamTapUpdateMs = 0L;
        mainHandler.removeCallbacks(progressTicker);
        isLiveRadioStream = false;
        activeLiveRadioUrl = "";
        if (dspTrackPlayer != null) {
            try { dspTrackPlayer.stop(); } catch (Exception ignored) {}
            dspTrackPlayer = null;
        }
        if (nativePlayer != null) {
            try { if (nativePlayer.isPlaying()) nativePlayer.stop(); } catch (Exception ignored) {}
            try { nativePlayer.reset(); nativePlayer.release(); } catch (Exception ignored) {}
            nativePlayer = null;
        }
    }

    private void stopNativePlayer() {
        stopArchiveOnlyPlayer();
        MainActivity.PriorityRadioEngine.stopStation();
        releasePlaybackLocks();
    }

    private void startLiveStreamEnergyTap(final String resolvedUrl, final int reqId) {
        liveStreamTapExecutor.execute(() -> {
            double phase = 0.0;
            while (reqId == currentStreamReqId && isLiveRadioStream) {
                long now = System.currentTimeMillis();
                if (liveVisualizerLevel < 0.025f || (now - lastVisualizerUpdateMs) > 450) {
                    phase += 0.23;
                    float wave = (float) (0.45 + 0.35 * Math.sin(phase) * Math.cos(phase * 0.45) + 0.15 * Math.sin(phase * 2.1));
                    liveStreamTapLevel = Math.min(0.88f, Math.max(0.08f, wave));
                    lastStreamTapUpdateMs = now;
                }
                try { Thread.sleep(45); } catch (InterruptedException ie) { break; }
            }
        });
    }

    private static final class DecodedArchivePcm {
        final float[] samples;
        final int sampleRate;
        final float[] envelope;
        DecodedArchivePcm(float[] samples, int sampleRate, float[] envelope) {
            this.samples = samples;
            this.sampleRate = sampleRate;
            this.envelope = envelope;
        }
    }

    private DecodedArchivePcm decodeMp3ToPcmAndEnvelope(File mp3File) {
        int buckets = 240;
        float[] env = new float[buckets];
        MediaExtractor extractor = null;
        MediaCodec codec = null;
        try {
            extractor = new MediaExtractor();
            extractor.setDataSource(mp3File.getAbsolutePath());
            int numTracks = extractor.getTrackCount();
            int audioTrack = -1;
            MediaFormat format = null;
            String mime = null;
            for (int i = 0; i < numTracks; i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                String m = fmt.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) {
                    audioTrack = i;
                    format = fmt;
                    mime = m;
                    break;
                }
            }
            if (audioTrack >= 0 && format != null && mime != null) {
                int sampleRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
                int channelCount = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;
                extractor.selectTrack(audioTrack);
                codec = MediaCodec.createDecoderByType(mime);
                codec.configure(format, null, null, 0);
                codec.start();

                List<float[]> chunks = new ArrayList<>(128);
                int totalMonoSamples = 0;
                List<Float> windowRmsList = new ArrayList<>(512);
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                boolean inputDone = false;
                boolean outputDone = false;
                int maxDecodeLoops = 6000;
                // Cap in-memory PCM decode at ~6 minutes (~16M floats) to stay safe on RAM
                int maxSamplesCap = Math.max(44100 * 360, sampleRate * 360);

                while (!outputDone && maxDecodeLoops-- > 0) {
                    if (!inputDone) {
                        int inIdx = codec.dequeueInputBuffer(4000);
                        if (inIdx >= 0) {
                            ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                            if (inBuf != null) {
                                int sampleSize = extractor.readSampleData(inBuf, 0);
                                if (sampleSize < 0) {
                                    codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                    inputDone = true;
                                } else {
                                    long pts = extractor.getSampleTime();
                                    codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0);
                                    extractor.advance();
                                }
                            }
                        }
                    }
                    int outIdx = codec.dequeueOutputBuffer(info, 4000);
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        try {
                            MediaFormat outFmt = codec.getOutputFormat();
                            if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                            if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                        } catch (Exception ignored) {}
                    } else if (outIdx >= 0) {
                        ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset);
                            outBuf.limit(info.offset + info.size);
                            ShortBuffer sb = outBuf.order(ByteOrder.nativeOrder()).asShortBuffer();
                            int nShorts = sb.remaining();
                            int ch = Math.max(1, channelCount);
                            int nFrames = nShorts / ch;
                            if (nFrames > 0 && totalMonoSamples + nFrames <= maxSamplesCap) {
                                float[] mono = new float[nFrames];
                                if (ch == 1) {
                                    for (int f = 0; f < nFrames; f++) mono[f] = sb.get(f) / 32768.0f;
                                } else {
                                    for (int f = 0; f < nFrames; f++) {
                                        float sum = 0f;
                                        int base = f * ch;
                                        for (int c = 0; c < ch; c++) sum += sb.get(base + c);
                                        mono[f] = (sum / ch) / 32768.0f;
                                    }
                                }
                                chunks.add(mono);
                                totalMonoSamples += nFrames;
                                int step = 256;
                                for (int s = 0; s < nFrames; s += step) {
                                    int end = Math.min(nFrames, s + step);
                                    double sumSq = 0;
                                    float peak = 0f;
                                    for (int k = s; k < end; k++) {
                                        float val = Math.abs(mono[k]) * 32768f;
                                        if (val > peak) peak = val;
                                        sumSq += (double) val * (double) val;
                                    }
                                    int count = Math.max(1, end - s);
                                    float rms = (float) Math.sqrt(sumSq / count);
                                    windowRmsList.add((rms * 0.65f) + (peak * 0.35f));
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true;
                        }
                    }
                }

                if (windowRmsList.size() > 8) {
                    float maxRms = 1f;
                    for (float v : windowRmsList) {
                        if (v > maxRms) maxRms = v;
                    }
                    float noiseFloor = maxRms * 0.08f;
                    int totalWins = windowRmsList.size();
                    for (int b = 0; b < buckets; b++) {
                        int wStart = (b * totalWins) / buckets;
                        int wEnd = Math.max(wStart + 1, ((b + 1) * totalWins) / buckets);
                        float localMax = 0f;
                        for (int w = wStart; w < wEnd && w < totalWins; w++) {
                            float val = windowRmsList.get(w);
                            if (val > localMax) localMax = val;
                        }
                        if (localMax <= noiseFloor) {
                            env[b] = 0.02f;
                        } else {
                            float norm = (localMax - noiseFloor) / Math.max(1f, (maxRms - noiseFloor));
                            norm = (float) Math.pow(norm, 0.78);
                            env[b] = Math.min(0.98f, Math.max(0.03f, norm));
                        }
                    }
                }
                if (totalMonoSamples > 256) {
                    float[] merged = new float[totalMonoSamples];
                    int pos = 0;
                    for (float[] chArr : chunks) {
                        System.arraycopy(chArr, 0, merged, pos, chArr.length);
                        pos += chArr.length;
                    }
                    return new DecodedArchivePcm(merged, sampleRate, env);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) {}
                try { codec.release(); } catch (Exception ignored) {}
            }
            if (extractor != null) {
                try { extractor.release(); } catch (Exception ignored) {}
            }
        }
        return new DecodedArchivePcm(null, 44100, env);
    }

    private final class ArchiveDspAudioTrack {
        private static final int N = 512;
        private static final int H = 256;
        private static final int BINS = 257;

        private final float[] pcm;
        private final int sampleRate;
        private final Runnable onComplete;
        private AudioTrack track;
        private Thread playThread;
        private volatile boolean stopped = false;
        private volatile boolean paused = false;
        private volatile int playCursor = 0;
        private volatile int pendingSeekSample = -1;

        ArchiveDspAudioTrack(float[] pcm, int sampleRate, Runnable onComplete) {
            this.pcm = pcm;
            this.sampleRate = Math.max(8000, sampleRate);
            this.onComplete = onComplete;
        }

        boolean isPlaying() { return !stopped && !paused; }
        int getDurationMs() { return (int) ((pcm.length * 1000L) / sampleRate); }
        int getCurrentPositionMs() { return (int) ((playCursor * 1000L) / sampleRate); }
        void pause() { paused = true; try { if (track != null) track.pause(); } catch (Exception ignored) {} }
        void resume() { paused = false; try { if (track != null) track.play(); } catch (Exception ignored) {} }
        void seekToMs(int ms) {
            int target = (int) (((long) Math.max(0, ms) * sampleRate) / 1000L);
            pendingSeekSample = Math.max(0, Math.min(pcm.length - 1, target));
        }
        void stop() {
            stopped = true;
            paused = false;
            try { if (track != null) { track.pause(); track.flush(); track.stop(); track.release(); } } catch (Exception ignored) {}
            track = null;
        }

        void start() {
            int minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufBytes = Math.max(minBuf * 2, 8192);
            if (Build.VERSION.SDK_INT >= 21) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build();
                AudioFormat fmt = new AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build();
                track = new AudioTrack(attrs, fmt, bufBytes, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE);
            } else {
                track = new AudioTrack(AudioManager.STREAM_MUSIC, sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes, AudioTrack.MODE_STREAM);
            }
            track.play();
            playThread = new Thread(this::runLoop, "ArchiveDspTrack");
            playThread.start();
        }

        private void runLoop() {
            int[] rev = new int[N];
            for (int i = 0; i < N; i++) { int r = 0, x = i; for (int b = 0; b < 9; b++) { r = (r << 1) | (x & 1); x >>= 1; } rev[i] = r; }
            float[] twR = new float[H], twI = new float[H], win = new float[N];
            for (int k = 0; k < H; k++) { double ang = -2.0 * Math.PI * k / N; twR[k] = (float) Math.cos(ang); twI[k] = (float) Math.sin(ang); }
            for (int i = 0; i < N; i++) win[i] = (float) Math.sin(Math.PI * (i + 0.5) / N);

            float[] inBuf = new float[N], outOv = new float[H];
            float[] re = new float[N], im = new float[N];
            float[] noiseP = new float[BINS], prevOutP = new float[BINS];
            float[] gainArr = new float[BINS], smGain = new float[BINS];
            for (int i = 0; i < BINS; i++) { noiseP[i] = 1e-5f; smGain[i] = 1f; }
            int silentF = 99, learnF = 6, xfadeOn = 0;
            boolean prevNrOn = false;
            float devEnv = 0.01f, prevP1 = 0f, prevP2 = 0f, vadEnv = 0f;

            // Biquad states: High-Pass, Low-Pass, Peaking
            float hpX1 = 0, hpX2 = 0, hpY1 = 0, hpY2 = 0;
            float lpX1 = 0, lpX2 = 0, lpY1 = 0, lpY2 = 0;
            float pkX1 = 0, pkX2 = 0, pkY1 = 0, pkY2 = 0;
            float compEnv = 0f;
            int lastEqPct = -1;
            float hpB0 = 1, hpB1 = 0, hpB2 = 0, hpA1 = 0, hpA2 = 0;
            float lpB0 = 1, lpB1 = 0, lpB2 = 0, lpA1 = 0, lpA2 = 0;
            float pkB0 = 1, pkB1 = 0, pkB2 = 0, pkA1 = 0, pkA2 = 0;

            float[] hopIn = new float[H];
            float[] hopOut = new float[H];
            short[] pcmShorts = new short[H];
            int vLo = Math.max(1, (int) Math.floor(300.0 * N / sampleRate));
            int vHi = Math.min(BINS - 2, (int) Math.ceil(3300.0 * N / sampleRate));
            int hfCutBin = Math.min(BINS - 1, (int) Math.floor(3400.0 * N / sampleRate));
            int silThresh = Math.max(18, (int) Math.round(0.35 * sampleRate / H));
            float vadRel = (float) Math.exp(-H / (0.14 * sampleRate));
            boolean completedNaturally = false;

            try {
                while (!stopped) {
                    if (paused) {
                        try { Thread.sleep(25); } catch (InterruptedException ignored) {}
                        continue;
                    }
                    int sk = pendingSeekSample;
                    if (sk >= 0) {
                        playCursor = sk;
                        pendingSeekSample = -1;
                        for (int i = 0; i < N; i++) inBuf[i] = 0f;
                        for (int i = 0; i < H; i++) outOv[i] = 0f;
                        learnF = 5;
                    }
                    int cur = playCursor;
                    if (cur >= pcm.length) {
                        completedNaturally = true;
                        break;
                    }
                    int avail = Math.min(H, pcm.length - cur);
                    for (int i = 0; i < avail; i++) hopIn[i] = pcm[cur + i];
                    for (int i = avail; i < H; i++) hopIn[i] = 0f;
                    playCursor = cur + avail;

                    int m = archiveDspMode;
                    int eqPct = ((m & 1) == 1) ? Math.max(0, Math.min(100, archiveEqPct)) : 0;
                    int nrLvl = m >> 1;
                    int nrPct = (nrLvl > 0) ? Math.max(0, Math.min(100, archiveNrPct)) : 0;
                    if (nrLvl > 0 && nrPct == 0) nrPct = (nrLvl == 2 ? 100 : 55);

                    if (eqPct != lastEqPct) {
                        lastEqPct = eqPct;
                        double e = eqPct / 100.0;
                        if (eqPct > 0) {
                            // High-pass (Butterworth Q=0.707)
                            double fHp = Math.min(sampleRate * 0.42, 40.0 + 300.0 * e);
                            double w0 = 2.0 * Math.PI * fHp / sampleRate, cw = Math.cos(w0), al = Math.sin(w0) / (2.0 * 0.7071);
                            double a0 = 1.0 + al;
                            hpB0 = (float) (((1.0 + cw) / 2.0) / a0); hpB1 = (float) (-(1.0 + cw) / a0); hpB2 = hpB0;
                            hpA1 = (float) ((-2.0 * cw) / a0); hpA2 = (float) ((1.0 - al) / a0);
                            // Low-pass (Butterworth Q=0.707)
                            double fLp = Math.min(sampleRate * 0.45, Math.max(1200.0, 16000.0 - 12500.0 * Math.sqrt(e)));
                            double wL = 2.0 * Math.PI * fLp / sampleRate, cwL = Math.cos(wL), alL = Math.sin(wL) / (2.0 * 0.7071);
                            double a0L = 1.0 + alL;
                            lpB0 = (float) (((1.0 - cwL) / 2.0) / a0L); lpB1 = (float) ((1.0 - cwL) / a0L); lpB2 = lpB0;
                            lpA1 = (float) ((-2.0 * cwL) / a0L); lpA2 = (float) ((1.0 - alL) / a0L);
                            // Peaking EQ @ 2150 Hz, Q=1.1, gain = 10*e dB
                            double fPk = Math.min(sampleRate * 0.42, 2150.0);
                            double A = Math.pow(10.0, (10.0 * e) / 40.0);
                            double wP = 2.0 * Math.PI * fPk / sampleRate, cwP = Math.cos(wP), alP = Math.sin(wP) / (2.0 * 1.1);
                            double a0P = 1.0 + alP / A;
                            pkB0 = (float) ((1.0 + alP * A) / a0P); pkB1 = (float) ((-2.0 * cwP) / a0P); pkB2 = (float) ((1.0 - alP * A) / a0P);
                            pkA1 = (float) ((-2.0 * cwP) / a0P); pkA2 = (float) ((1.0 - alP / A) / a0P);
                        }
                    }

                    // Stage 1: High-pass + Low-pass before NR when EQ is active
                    if (eqPct > 0) {
                        for (int i = 0; i < H; i++) {
                            float x = hopIn[i];
                            float y = hpB0 * x + hpB1 * hpX1 + hpB2 * hpX2 - hpA1 * hpY1 - hpA2 * hpY2;
                            hpX2 = hpX1; hpX1 = x; hpY2 = hpY1; hpY1 = y;
                            float y2 = lpB0 * y + lpB1 * lpX1 + lpB2 * lpX2 - lpA1 * lpY1 - lpA2 * lpY2;
                            lpX2 = lpX1; lpX1 = y; lpY2 = lpY1; lpY1 = y2;
                            hopIn[i] = y2;
                        }
                    }

                    // Stage 2: Spectral Wiener NR v2.1 (512-pt FFT + 3-pt Spike Blanker + Smooth MMSE Voice Curve)
                    if (nrPct <= 0) {
                        System.arraycopy(hopIn, 0, hopOut, 0, H);
                        if (prevNrOn) {
                            int xf = Math.min(64, H);
                            for (int i = 0; i < xf; i++) { float a = i / (float) xf; hopOut[i] = outOv[i] * (1f - a) + hopIn[i] * a; }
                            for (int i = 0; i < H; i++) outOv[i] = 0f;
                        }
                        System.arraycopy(inBuf, H, inBuf, 0, H);
                        System.arraycopy(hopIn, 0, inBuf, H, H);
                        prevP2 = hopIn[H - 2];
                        prevP1 = hopIn[H - 1];
                        prevNrOn = false;
                        silentF = 99;
                        vadEnv = 0f;
                    } else {
                        if (!prevNrOn) { learnF = 6; for (int i = 0; i < H; i++) outOv[i] = 0f; xfadeOn = 64; vadEnv = 0f; }
                        prevNrOn = true;
                        double s = Math.max(0.05, Math.min(1.0, nrPct / 100.0));
                        float overSub = (float) (0.70 + 1.55 * s);
                        float gFloor = (float) (0.20 * Math.pow(0.14, s));
                        float alpha = (float) (0.94 + 0.03 * s);
                        float gateFloor = (float) (0.40 - 0.32 * s);
                        float hfScale = (float) (1.0 - 0.65 * s);

                        System.arraycopy(inBuf, H, inBuf, 0, H);
                        for (int i = 0; i < H; i++) {
                            float curS = hopIn[i];
                            float mid = 0.5f * (prevP2 + curS);
                            float dev = Math.abs(prevP1 - mid);
                            if (dev < devEnv * 4.0f) devEnv = 0.992f * devEnv + 0.008f * dev;
                            float res = ((prevP1 - prevP2) * (prevP1 - curS) > 0f && dev > Math.max(0.14f, devEnv * 6.5f)) ? mid : prevP1;
                            inBuf[H + i] = res;
                            prevP2 = res;
                            prevP1 = curS;
                        }
                        float fp = 0f;
                        for (int i = 0; i < N; i++) fp += inBuf[i] * inBuf[i];
                        fp /= N;
                        if (fp < 1e-8f) {
                            silentF++;
                            vadEnv *= vadRel;
                            for (int i = 0; i < H; i++) { hopOut[i] = outOv[i]; outOv[i] = 0f; }
                        } else {
                            if (silentF >= silThresh) learnF = 6;
                            silentF = 0;
                            for (int i = 0; i < N; i++) { re[i] = inBuf[i] * win[i]; im[i] = 0f; }
                            fft512(re, im, rev, twR, twI, false);
                            float t1 = 0f, t2 = 0f, t3 = 0f, t4 = 0f;
                            for (int k = 0; k < BINS; k++) {
                                float P = re[k] * re[k] + im[k] * im[k];
                                if (learnF > 0) noiseP[k] = (learnF == 6) ? P : (0.7f * noiseP[k] + 0.3f * P);
                                else if (P < noiseP[k]) noiseP[k] = 0.92f * noiseP[k] + 0.08f * P;
                                else if (P < 1.9f * noiseP[k]) noiseP[k] = 0.995f * noiseP[k] + 0.005f * P;
                                else noiseP[k] = 0.9996f * noiseP[k] + 0.0004f * P;
                                float np = noiseP[k] * 1.50f + 1e-10f;
                                float postSnr = P / np;
                                if (k >= vLo && k <= vHi) {
                                    if (postSnr > t1) { t4 = t3; t3 = t2; t2 = t1; t1 = postSnr; }
                                    else if (postSnr > t2) { t4 = t3; t3 = t2; t2 = postSnr; }
                                    else if (postSnr > t3) { t4 = t3; t3 = postSnr; }
                                    else if (postSnr > t4) { t4 = postSnr; }
                                }
                                float priorSnr = alpha * (prevOutP[k] / np) + (1f - alpha) * Math.max(0f, postSnr - 1f);
                                float gw = priorSnr / (priorSnr + overSub);
                                float g = (float) Math.pow(gw > 0f ? gw : 0f, 0.78);
                                if (k >= hfCutBin) g *= hfScale;
                                float gfMin = (k >= hfCutBin) ? (gFloor * 0.65f) : gFloor;
                                if (g < gfMin) g = gfMin; else if (g > 1f) g = 1f;
                                gainArr[k] = g;
                            }
                            if (learnF > 0) learnF--;
                            float top4Snr = 0.25f * (t1 + t2 + t3 + t4);
                            float vadTarget = Math.max(0f, Math.min(1f, (top4Snr - 2.1f) / 2.4f));
                            vadEnv = (vadTarget > vadEnv) ? (0.55f * vadEnv + 0.45f * vadTarget) : (vadRel * vadEnv + (1f - vadRel) * vadTarget);
                            float vadScale = gateFloor + (1f - gateFloor) * vadEnv;
                            for (int k = 0; k < BINS; k++) {
                                float gf;
                                if (k >= 2 && k < BINS - 2) gf = 0.10f * gainArr[k - 2] + 0.20f * gainArr[k - 1] + 0.40f * gainArr[k] + 0.20f * gainArr[k + 1] + 0.10f * gainArr[k + 2];
                                else if (k == 1 || k == BINS - 2) gf = 0.25f * gainArr[k - 1] + 0.50f * gainArr[k] + 0.25f * gainArr[k + 1];
                                else gf = gainArr[k];
                                float tg = gf * vadScale;
                                float fl = gFloor * 0.65f;
                                if (tg < fl) tg = fl; else if (tg > 1f) tg = 1f;
                                float sg = (tg > smGain[k]) ? (0.55f * smGain[k] + 0.45f * tg) : (0.85f * smGain[k] + 0.15f * tg);
                                smGain[k] = sg;
                                re[k] *= sg; im[k] *= sg;
                                prevOutP[k] = re[k] * re[k] + im[k] * im[k];
                                if (k > 0 && k < H) { re[N - k] = re[k]; im[N - k] = -im[k]; }
                            }
                            fft512(re, im, rev, twR, twI, true);
                            for (int i = 0; i < H; i++) {
                                float smpOut = outOv[i] + re[i] * win[i];
                                if (xfadeOn > 0) { float w = (64 - xfadeOn) / 64f; smpOut = hopIn[i] * (1f - w) + smpOut * w; xfadeOn--; }
                                hopOut[i] = smpOut;
                                outOv[i] = re[H + i] * win[H + i];
                            }
                        }
                    }

                    // Stage 3: Peaking voice presence EQ + gentle soft-knee compressor when EQ is active
                    if (eqPct > 0) {
                        float e = eqPct / 100.0f;
                        float thresh = (float) Math.pow(10.0, (-22.0 * e) / 20.0);
                        float ratio = 1.0f + 4.5f * e;
                        float makeup = 1.0f + 0.45f * e;
                        for (int i = 0; i < H; i++) {
                            float x = hopOut[i];
                            float y = pkB0 * x + pkB1 * pkX1 + pkB2 * pkX2 - pkA1 * pkY1 - pkA2 * pkY2;
                            pkX2 = pkX1; pkX1 = x; pkY2 = pkY1; pkY1 = y;
                            float absY = Math.abs(y);
                            compEnv = (absY > compEnv) ? (0.85f * compEnv + 0.15f * absY) : (0.996f * compEnv + 0.004f * absY);
                            float cg = 1f;
                            if (compEnv > thresh && compEnv > 1e-6f) {
                                cg = (float) Math.pow(compEnv / thresh, (1.0f / ratio) - 1.0f);
                            }
                            hopOut[i] = y * cg * makeup;
                        }
                    }

                    for (int i = 0; i < avail; i++) {
                        float v = hopOut[i];
                        if (v > 0.98f) v = 0.98f; else if (v < -0.98f) v = -0.98f;
                        pcmShorts[i] = (short) (v * 32767f);
                    }
                    AudioTrack t = track;
                    if (t != null && !stopped) {
                        t.write(pcmShorts, 0, avail);
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (completedNaturally && !stopped && onComplete != null) {
                    mainHandler.post(onComplete);
                }
            }
        }

        private void fft512(float[] re, float[] im, int[] rev, float[] twR, float[] twI, boolean inv) {
            for (int i = 0; i < N; i++) {
                int j = rev[i];
                if (j > i) { float t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; }
            }
            for (int size = 2; size <= N; size <<= 1) {
                int half = size >> 1, step = N / size;
                for (int s = 0; s < N; s += size) {
                    for (int m = 0, twIdx = 0; m < half; m++, twIdx += step) {
                        float wr = twR[twIdx], wi = inv ? -twI[twIdx] : twI[twIdx];
                        int p1 = s + m, p2 = p1 + half;
                        float tr = wr * re[p2] - wi * im[p2], ti = wr * im[p2] + wi * re[p2];
                        re[p2] = re[p1] - tr; im[p2] = im[p1] - ti;
                        re[p1] += tr; im[p1] += ti;
                    }
                }
            }
            if (inv) {
                float sc = 1.0f / N;
                for (int i = 0; i < N; i++) { re[i] *= sc; im[i] *= sc; }
            }
        }
    }

    private void playLiveRadioUrlNatively(final String streamUrl, final String stationName) {
        stopArchiveOnlyPlayer();
        acquirePlaybackLocks();
        activeLiveRadioUrl = streamUrl;
        isLiveRadioStream = true;
        final int reqId = ++currentStreamReqId;
        MainActivity.announceRadioStationIfVoiceOn(stationName);

        MainActivity.PriorityRadioEngine.startStation(
                PlayerActivity.this,
                prefs,
                streamUrl,
                stationName,
                () -> {
                    if (reqId != currentStreamReqId) return;
                    int sessionId = MainActivity.PriorityRadioEngine.getAudioSessionId();
                    if (sessionId != 0) setupVisualizer(sessionId);
                    startLiveStreamEnergyTap(streamUrl, reqId);
                    if (playerWeb != null) {
                        playerWeb.evaluateJavascript("clearTimeout(window.__webRadioFallbackTimer);if(window.onNativePlayStarted)window.onNativePlayStarted();", null);
                    }
                    String netLbl = (serverBaseUrl != null && serverBaseUrl.contains("100.")) ? "TAILSCALE" : "LOCAL";
                    MainActivity.PriorityRadioEngine.syncLockScreenMetadata(PlayerActivity.this, prefs, true, netLbl);
                    mainHandler.post(progressTicker);
                },
                () -> {
                    if (reqId == currentStreamReqId && playerWeb != null) {
                        playerWeb.evaluateJavascript("if(window.__startWebAudioFallback)window.__startWebAudioFallback(" + JSONObject.quote(streamUrl) + ",window.__streamLaunchToken);", null);
                    }
                }
        );
    }

    private void playDriveFileIdNatively(final String fileId) {
        stopNativePlayer();
        acquirePlaybackLocks();
        final int reqId = ++currentStreamReqId;
        final String urlStr = "https://drive.usercontent.google.com/download?id=" + fileId + "&export=download";
        audioFetchExecutor.execute(() -> {
            try {
                File tempMp3 = new File(getCacheDir(), "active_track.mp3");
                URL url = new URL(urlStr);
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(9000);
                conn.setReadTimeout(9000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) Chrome/124.0.0.0 Mobile");
                InputStream is = conn.getInputStream();
                FileOutputStream fos = new FileOutputStream(tempMp3);
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) {
                    if (reqId != currentStreamReqId) {
                        fos.close(); is.close(); conn.disconnect();
                        return;
                    }
                    fos.write(buf, 0, n);
                }
                fos.close();
                is.close();
                conn.disconnect();
                if (reqId != currentStreamReqId) return;

                final DecodedArchivePcm decoded = decodeMp3ToPcmAndEnvelope(tempMp3);

                mainHandler.post(() -> {
                    if (reqId != currentStreamReqId) return;
                    try {
                        if (dspTrackPlayer != null) {
                            try { dspTrackPlayer.stop(); } catch (Exception ignored) {}
                            dspTrackPlayer = null;
                        }
                        if (nativePlayer != null) {
                            try { nativePlayer.reset(); nativePlayer.release(); } catch (Exception ignored) {}
                            nativePlayer = null;
                        }
                        isLiveRadioStream = false;
                        currentEnvelope = decoded.envelope;
                        if (decoded.samples != null && decoded.samples.length > 256) {
                            dspTrackPlayer = new ArchiveDspAudioTrack(decoded.samples, decoded.sampleRate, () -> {
                                if (reqId != currentStreamReqId) return;
                                stopArchiveOnlyPlayer();
                                if (playerWeb != null) playerWeb.evaluateJavascript("if(window.onNativePlayEnded)window.onNativePlayEnded();", null);
                            });
                            dspTrackPlayer.start();
                            if (playerWeb != null) playerWeb.evaluateJavascript("if(window.onNativePlayStarted)window.onNativePlayStarted();", null);
                            mainHandler.post(progressTicker);
                            return;
                        }
                        nativePlayer = new MediaPlayer();
                        nativePlayer.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
                        if (Build.VERSION.SDK_INT >= 21) {
                            nativePlayer.setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build());
                        }
                        FileInputStream fis = new FileInputStream(tempMp3);
                        nativePlayer.setDataSource(fis.getFD());
                        fis.close();
                        nativePlayer.setOnPreparedListener(mp -> {
                            if (reqId != currentStreamReqId) {
                                try { mp.stop(); mp.release(); } catch (Exception ignored) {}
                                return;
                            }
                            setupEqualizer(mp.getAudioSessionId());
                            mp.start();
                            if (playerWeb != null) playerWeb.evaluateJavascript("if(window.onNativePlayStarted)window.onNativePlayStarted();", null);
                            mainHandler.post(progressTicker);
                        });
                        nativePlayer.setOnCompletionListener(mp -> {
                            stopArchiveOnlyPlayer();
                            if (playerWeb != null) playerWeb.evaluateJavascript("if(window.onNativePlayEnded)window.onNativePlayEnded();", null);
                        });
                        nativePlayer.prepareAsync();
                    } catch (Exception e) {
                        if (playerWeb != null) playerWeb.evaluateJavascript("if(window.onNativePlayError)window.onNativePlayError('PLAY ERROR');", null);
                    }
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    if (reqId == currentStreamReqId && playerWeb != null) {
                        playerWeb.evaluateJavascript("if(window.onNativePlayError)window.onNativePlayError('STREAM ERROR');", null);
                    }
                });
            }
        });
    }

    private void openAddOrEditStationDialog(final int editIdx, String curName, String curUrl) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (18 * getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad, pad, pad);

        TextView l1 = new TextView(this);
        l1.setText("Station Name (e.g. BBC Radio 5 Live):");
        layout.addView(l1);
        final EditText nameInput = new EditText(this);
        nameInput.setText(curName != null ? curName : "");
        layout.addView(nameInput);

        TextView l2 = new TextView(this);
        l2.setText("\nDirect Stream URL (.mp3 / .aac / .m3u8):");
        layout.addView(l2);
        final EditText urlInput = new EditText(this);
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setText(curUrl != null ? curUrl : "");
        layout.addView(urlInput);

        new AlertDialog.Builder(this)
                .setTitle(editIdx >= 0 ? "Edit Radio Station" : "Add Radio Station")
                .setView(layout)
                .setPositiveButton("Save Station", (d, w) -> {
                    String n = nameInput.getText().toString().trim();
                    String u = urlInput.getText().toString().trim();
                    if (n.isEmpty() || u.isEmpty()) {
                        Toast.makeText(PlayerActivity.this, "Station Name and Stream URL required", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    String jsCall = "if(window.onNativeStationSaved)window.onNativeStationSaved("
                            + editIdx + "," + JSONObject.quote(n) + "," + JSONObject.quote(u) + ");";
                    if (playerWeb != null) playerWeb.evaluateJavascript(jsCall, null);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
    private volatile boolean isFetchingDiscoveryMeta = false;

    private String fetchSmallHttpText(String urlStr, String rangeHeader, int connectMs, int readMs) {
        HttpURLConnection conn = null;
        try {
            URL u = new URL(urlStr);
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setUseCaches(false);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Cache-Control", "no-cache");
            if (rangeHeader != null && !rangeHeader.isEmpty()) {
                conn.setRequestProperty("Range", rangeHeader);
            }
            int code = conn.getResponseCode();
            if (code == 200 || code == 206) {
                BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                if (code == 206) br.readLine();
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append("\n");
                }
                br.close();
                return sb.toString();
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
        return "";
    }

    private List<String> resolvePcArchiveHosts() {
        List<String> hosts = new ArrayList<>();
        String[] candidates = new String[] {
            serverBaseUrl,
            prefs != null ? prefs.getString("local_url", "") : "",
            prefs != null ? prefs.getString("tailscale_url", "") : ""
        };
        for (String c : candidates) {
            if (c == null || c.trim().isEmpty()) continue;
            try {
                String h = new URL(c.trim()).getHost();
                if (h != null && !h.isEmpty() && !hosts.contains(h)) {
                    hosts.add(h);
                }
            } catch (Exception ignored) {}
        }
        return hosts;
    }

    public class PlayerBridge {
        @JavascriptInterface
        public String getServerUrl() { return serverBaseUrl; }

        @JavascriptInterface
        public void deleteRecordings(final String itemsJson, final String promptTitle) {
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                final JSONArray parsedItems;
                try {
                    parsedItems = new JSONArray(itemsJson);
                } catch (Exception e) {
                    return;
                }
                if (parsedItems.length() == 0) return;

                String title = (promptTitle != null && !promptTitle.trim().isEmpty())
                        ? promptTitle.trim()
                        : ("Delete " + parsedItems.length() + " recording(s)?");

                new AlertDialog.Builder(PlayerActivity.this)
                        .setTitle("Delete from Archive")
                        .setMessage(title + "\n\nThis deletes the .mp3 file(s) from G:\\My Drive\\Recordings on your PC and Google Drive (recoverable from Google Drive Trash for 30 days).")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Delete", (dialog, which) -> {
                            if (playerWeb != null) {
                                playerWeb.evaluateJavascript("var ro=document.getElementById('track-main-readout');if(ro)ro.innerText='DELETING " + parsedItems.length() + " FILE(S)...';", null);
                            }
                            new Thread(() -> {
                                JSONArray relIds = new JSONArray();
                                Map<String, JSONObject> byRel = new LinkedHashMap<>();
                                for (int i = 0; i < parsedItems.length(); i++) {
                                    JSONObject it = parsedItems.optJSONObject(i);
                                    if (it == null) continue;
                                    String rel = it.optString("relPath", "").trim();
                                    if (rel.isEmpty()) {
                                        String ds = it.optString("dateStr", "").trim();
                                        String fn = it.optString("fileName", "").trim();
                                        if (!ds.isEmpty() && !fn.isEmpty()) rel = ds + "/" + fn;
                                    }
                                    if (!rel.isEmpty()) {
                                        relIds.put(rel);
                                        byRel.put(rel, it);
                                    }
                                }
                                if (relIds.length() == 0) {
                                    mainHandler.post(() -> Toast.makeText(PlayerActivity.this, "No valid file paths to delete.", Toast.LENGTH_SHORT).show());
                                    return;
                                }

                                List<String> hosts = resolvePcArchiveHosts();
                                if (hosts.isEmpty()) {
                                    mainHandler.post(() -> {
                                        Toast.makeText(PlayerActivity.this, "No PC server URL configured.", Toast.LENGTH_LONG).show();
                                        if (playerWeb != null) {
                                            playerWeb.evaluateJavascript("if(window.__onNativeRecordingsDeleted)window.__onNativeRecordingsDeleted('[]',0,'No PC server URL configured');", null);
                                        }
                                    });
                                    return;
                                }

                                String bodyStr;
                                try {
                                    JSONObject reqObj = new JSONObject();
                                    reqObj.put("ids", relIds);
                                    bodyStr = reqObj.toString();
                                } catch (Exception e) {
                                    return;
                                }

                                String respText = "";
                                String lastErr = "PC transcriber not reachable (port 5055)";
                                for (String host : hosts) {
                                    boolean hostSucceeded = false;
                                    for (int attempt = 0; attempt < 2; attempt++) {
                                        HttpURLConnection conn = null;
                                        try {
                                            URL u = new URL("http://" + host + ":5055/api/delete");
                                            conn = (HttpURLConnection) u.openConnection();
                                            conn.setRequestMethod("POST");
                                            conn.setConnectTimeout(5000);
                                            conn.setReadTimeout(35000);
                                            conn.setDoOutput(true);
                                            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                                            conn.setRequestProperty("Connection", "close");
                                            byte[] payload = bodyStr.getBytes(StandardCharsets.UTF_8);
                                            conn.setFixedLengthStreamingMode(payload.length);
                                            OutputStream os = conn.getOutputStream();
                                            os.write(payload);
                                            os.flush();
                                            os.close();
                                            int code = conn.getResponseCode();
                                            if (code == 200) {
                                                BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                                                StringBuilder sb = new StringBuilder();
                                                String line;
                                                while ((line = br.readLine()) != null) sb.append(line);
                                                br.close();
                                                respText = sb.toString();
                                                lastErr = "";
                                                hostSucceeded = true;
                                                break;
                                            } else {
                                                lastErr = "HTTP " + code + " from " + host + ":5055";
                                            }
                                        } catch (Exception ex) {
                                            lastErr = ex.getMessage() != null ? ex.getMessage() : ("Could not reach " + host + ":5055");
                                            if (attempt == 0) {
                                                try { Thread.sleep(250L); } catch (InterruptedException ignored) {}
                                            }
                                        } finally {
                                            if (conn != null) {
                                                try { conn.disconnect(); } catch (Exception ignored) {}
                                            }
                                        }
                                    }
                                    if (hostSucceeded) break;
                                }

                                final JSONArray deletedMeta = new JSONArray();
                                int failedCount = 0;
                                if (!respText.isEmpty()) {
                                    try {
                                        JSONObject res = new JSONObject(respText);
                                        JSONArray delArr = res.optJSONArray("deleted");
                                        JSONArray failArr = res.optJSONArray("failed");
                                        failedCount = failArr != null ? failArr.length() : 0;
                                        if (delArr != null) {
                                            for (int i = 0; i < delArr.length(); i++) {
                                                String rel = delArr.optString(i, "");
                                                JSONObject orig = byRel.get(rel);
                                                if (orig != null) deletedMeta.put(orig);
                                            }
                                        }
                                    } catch (Exception ex) {
                                        lastErr = "Invalid server response";
                                    }
                                }

                                final String fErr = lastErr;
                                final int fFailed = failedCount;
                                final String qDel = JSONObject.quote(deletedMeta.toString());
                                final String qErr = JSONObject.quote(fErr);
                                mainHandler.post(() -> {
                                    if (!fErr.isEmpty() && deletedMeta.length() == 0) {
                                        Toast.makeText(PlayerActivity.this, "Delete failed — check PC transcriber (" + fErr + ")", Toast.LENGTH_LONG).show();
                                    } else if (fFailed > 0) {
                                        Toast.makeText(PlayerActivity.this, "Deleted " + deletedMeta.length() + ", failed " + fFailed, Toast.LENGTH_LONG).show();
                                    } else {
                                        Toast.makeText(PlayerActivity.this, "Deleted " + deletedMeta.length() + " recording(s) from Google Drive", Toast.LENGTH_SHORT).show();
                                    }
                                    if (playerWeb != null) {
                                        playerWeb.evaluateJavascript("if(window.__onNativeRecordingsDeleted)window.__onNativeRecordingsDeleted(" + qDel + "," + fFailed + "," + qErr + ");", null);
                                    }
                                });
                            }).start();
                        })
                        .show();
            });
        }

        @JavascriptInterface
        public void fetchRadioGuide(final String namesPipe) {
            new Thread(() -> {
                try {
                    String base = serverBaseUrl;
                    if (base == null || base.isEmpty()) {
                        base = prefs.getString("local_url", "");
                        if (base.isEmpty()) base = prefs.getString("tailscale_url", "");
                    }
                    String cleanBase = base != null ? base.replaceAll("/+$", "") : "";
                    String host = "";
                    if (!cleanBase.isEmpty()) {
                        try { host = new URL(cleanBase).getHost(); } catch (Exception ignored) {}
                    }
                    String guideJson = "";
                    if (host != null && !host.isEmpty()) {
                        String q = java.net.URLEncoder.encode(namesPipe != null ? namesPipe : "", "UTF-8");
                        guideJson = fetchSmallHttpText("http://" + host + ":5055/api/radio-guide?names=" + q, null, 3500, 8500);
                    }
                    if (guideJson != null && guideJson.trim().startsWith("{")) {
                        final String qJson = JSONObject.quote(guideJson);
                        mainHandler.post(() -> {
                            if (playerWeb != null) {
                                playerWeb.evaluateJavascript("if(window.__onNativeRadioGuide)window.__onNativeRadioGuide(" + qJson + ");", null);
                            }
                        });
                    }
                } catch (Exception ignored) {}
            }).start();
        }

        @JavascriptInterface
        public void fetchDiscoveryMeta() {
            if (isFetchingDiscoveryMeta) return;
            isFetchingDiscoveryMeta = true;
            new Thread(() -> {
                try {
                    String base = serverBaseUrl;
                    if (base == null || base.isEmpty()) {
                        base = prefs.getString("local_url", "");
                        if (base.isEmpty()) base = prefs.getString("tailscale_url", "");
                    }
                    String cleanBase = base != null ? base.replaceAll("/+$", "") : "";
                    String host = "";
                    if (!cleanBase.isEmpty()) {
                        try { host = new URL(cleanBase).getHost(); } catch (Exception ignored) {}
                    }
                    String knownJson = "";
                    String historyText = "";
                    if (host != null && !host.isEmpty()) {
                        knownJson = fetchSmallHttpText("http://" + host + ":5055/api/known-freqs", null, 2500, 3500);
                        historyText = fetchSmallHttpText("http://" + host + ":5055/api/history", null, 2500, 3500);
                    }
                    if (historyText.isEmpty() && !cleanBase.isEmpty()) {
                        historyText = fetchSmallHttpText(cleanBase + "/History%20Log.txt", "bytes=-65536", 4000, 6000);
                    }
                    final String qKnown = JSONObject.quote(knownJson);
                    final String qHist = JSONObject.quote(historyText);
                    mainHandler.post(() -> {
                        if (playerWeb != null) {
                            playerWeb.evaluateJavascript("if(window.__onNativeDiscoveryMeta)window.__onNativeDiscoveryMeta(" + qKnown + "," + qHist + ");", null);
                        }
                    });
                } catch (Exception ignored) {
                } finally {
                    isFetchingDiscoveryMeta = false;
                }
            }).start();
        }

        @JavascriptInterface
        public String getBatteryStatus() { return getNativeBatteryStatus(); }

        @JavascriptInterface
        public void triggerBedroomLamp(final boolean turnOn) {
            mainHandler.post(() -> triggerAlexaWebhook(turnOn));
        }

        @JavascriptInterface
        public void openLampSetup() {
            mainHandler.post(() -> showAlexaLampSetupDialog());
        }

        @JavascriptInterface
        public void setRadioVolumePct(final int pct) {
            MainActivity.PriorityRadioEngine.setRadioVolumePct(prefs, pct);
        }

        @JavascriptInterface
        public int getRadioVolumePct() {
            return MainActivity.PriorityRadioEngine.getRadioVolumePct(prefs);
        }

        @JavascriptInterface
        public void attachActiveRadioSession() {
            mainHandler.post(() -> {
                if (MainActivity.PriorityRadioEngine.isRadioPlaying()) {
                    isLiveRadioStream = true;
                    activeLiveRadioUrl = MainActivity.PriorityRadioEngine.getActiveStationUrl();
                    int sid = MainActivity.PriorityRadioEngine.getAudioSessionId();
                    if (sid != 0) setupVisualizer(sid);
                    final int reqId = ++currentStreamReqId;
                    startLiveStreamEnergyTap(activeLiveRadioUrl, reqId);
                    mainHandler.post(progressTicker);
                }
            });
        }

        @JavascriptInterface
        public String getArchiveDspStateCsv() {
            return archiveDspMode + "," + archiveEqPct + "," + archiveNrPct;
        }

        @JavascriptInterface
        public String cycleArchiveDspMode() {
            int cur = archiveDspMode;
            boolean curEq = (cur & 1) == 1;
            boolean curNr = (cur >> 1) > 0;
            int nrOnLvl = (archiveNrPct >= 75) ? 2 : 1;
            int nxt;
            if (!curEq && !curNr) nxt = 1;
            else if (curEq && !curNr) nxt = (nrOnLvl << 1);
            else if (!curEq && curNr) nxt = (nrOnLvl << 1) | 1;
            else nxt = 0;
            if ((nxt & 1) == 1 && archiveEqPct == 0) archiveEqPct = 75;
            if ((nxt >> 1) > 0 && archiveNrPct == 0) archiveNrPct = (nrOnLvl == 2 ? 100 : 55);
            archiveDspMode = nxt;
            if (nxt > 0) lastActiveArchiveDspMode = nxt;
            clarityFilterEnabled = nxt > 0;
            SharedPreferences.Editor ed = prefs.edit()
                    .putInt("archive_dsp_mode", nxt)
                    .putBoolean("clarity_filter_on", clarityFilterEnabled)
                    .putInt("dsp_eq_pct", archiveEqPct)
                    .putInt("nr_strength_pct", archiveNrPct);
            if (nxt > 0) ed.putInt("archive_last_active_dsp_mode", nxt);
            ed.apply();
            final String msg = "EQ: " + (((nxt & 1) == 1) ? (archiveEqPct + "%") : "OFF")
                    + " | NR: " + (((nxt >> 1) > 0) ? (archiveNrPct + "%") : "OFF");
            mainHandler.post(() -> {
                if (speechEqualizer != null) {
                    try {
                        speechEqualizer.setEnabled(clarityFilterEnabled);
                        if (clarityFilterEnabled) configureSpeechBands(speechEqualizer);
                    } catch (Exception ignored) {}
                }
                Toast.makeText(PlayerActivity.this, msg, Toast.LENGTH_SHORT).show();
            });
            return archiveDspMode + "," + archiveEqPct + "," + archiveNrPct;
        }

        @JavascriptInterface
        public String toggleArchiveDspAllOffRestore() {
            int nxt;
            final String msg;
            if (archiveDspMode > 0) {
                lastActiveArchiveDspMode = archiveDspMode;
                nxt = 0;
                msg = "DSP & NR: ALL OFF (2x tap to restore)";
            } else {
                int nrLvlF = (archiveNrPct <= 0) ? 0 : (archiveNrPct >= 75 ? 2 : 1);
                int fallback = (nrLvlF << 1) | (archiveEqPct > 0 ? 1 : 0);
                if (fallback == 0) fallback = 1;
                nxt = (lastActiveArchiveDspMode > 0) ? lastActiveArchiveDspMode : fallback;
                if ((nxt & 1) == 1 && archiveEqPct == 0) archiveEqPct = 75;
                if ((nxt >> 1) > 0 && archiveNrPct == 0) archiveNrPct = ((nxt >> 1) == 2 ? 100 : 55);
                msg = "RESTORED — EQ: " + (((nxt & 1) == 1) ? (archiveEqPct + "%") : "OFF")
                        + " | NR: " + (((nxt >> 1) > 0) ? (archiveNrPct + "%") : "OFF");
            }
            archiveDspMode = nxt;
            clarityFilterEnabled = nxt > 0;
            prefs.edit()
                    .putInt("archive_dsp_mode", nxt)
                    .putInt("archive_last_active_dsp_mode", lastActiveArchiveDspMode)
                    .putBoolean("clarity_filter_on", clarityFilterEnabled)
                    .putInt("dsp_eq_pct", archiveEqPct)
                    .putInt("nr_strength_pct", archiveNrPct)
                    .apply();
            mainHandler.post(() -> {
                if (speechEqualizer != null) {
                    try {
                        speechEqualizer.setEnabled(clarityFilterEnabled);
                        if (clarityFilterEnabled) configureSpeechBands(speechEqualizer);
                    } catch (Exception ignored) {}
                }
                Toast.makeText(PlayerActivity.this, msg, Toast.LENGTH_SHORT).show();
            });
            return archiveDspMode + "," + archiveEqPct + "," + archiveNrPct;
        }

        @JavascriptInterface
        public void openAudioSlidersMenu() {
            mainHandler.post(() -> MainActivity.openAudioSlidersFromExternal(PlayerActivity.this));
        }

        @JavascriptInterface
        public boolean toggleClarityFilter() {
            clarityFilterEnabled = !clarityFilterEnabled;
            prefs.edit().putBoolean("clarity_filter_on", clarityFilterEnabled).apply();
            mainHandler.post(() -> {
                if (speechEqualizer != null) {
                    try {
                        speechEqualizer.setEnabled(clarityFilterEnabled);
                        if (clarityFilterEnabled) {
                            configureSpeechBands(speechEqualizer);
                        }
                    } catch (Exception ignored) {}
                }
                Toast.makeText(PlayerActivity.this, clarityFilterEnabled ? "Audio Clarity: ON (Voice Boost & De-Hiss)" : "Audio Clarity: OFF", Toast.LENGTH_SHORT).show();
            });
            return clarityFilterEnabled;
        }

        @JavascriptInterface
        public boolean getClarityFilterState() {
            return clarityFilterEnabled;
        }

        @JavascriptInterface
        public void setSigMeterStylePref(final int style) {
            prefs.edit().putInt("sig_meter_style", ((style % 5) + 5) % 5).apply();
        }

        @JavascriptInterface
        public void setArchiveDeckPref(final int idx) {
            prefs.edit().putInt("archive_deck_idx", Math.max(0, idx)).apply();
        }

        @JavascriptInterface
        public void setRadioDeckPref(final int idx) {
            prefs.edit().putInt("radio_deck_idx", Math.max(0, idx)).apply();
        }

        @JavascriptInterface
        public void setWakeLock(final boolean keepOn) {
            mainHandler.post(() -> {
                applyPlayerWakeLock(keepOn);
                Toast.makeText(PlayerActivity.this, keepOn ? "Screen Wake: ON (All Modes)" : "Screen Wake: OFF", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void setWebStreamActive(final boolean active) {
            mainHandler.post(() -> {
                isLiveRadioStream = active;
                mainHandler.removeCallbacks(progressTicker);
                if (active) {
                    final int reqId = ++currentStreamReqId;
                    startLiveStreamEnergyTap(activeLiveRadioUrl, reqId);
                    mainHandler.post(progressTicker);
                }
            });
        }

        @JavascriptInterface
        public void saveStationsJson(final String jsonStr, final boolean showToast) {
            mainHandler.post(() -> saveRadioStationsJsonToDownloads(jsonStr, showToast));
        }

        @JavascriptInterface
        public void openStationJsonMenu(final int curIdx, final String name, final String url) {
            mainHandler.post(() -> showStationMenuDialog(curIdx, name, url));
        }

        @JavascriptInterface
        public void refreshRecordings() {
            loadLiveGoogleDriveRecordings();
        }

        @JavascriptInterface
        public void playDriveIdDirect(final String fileId) {
            mainHandler.post(() -> playDriveFileIdNatively(fileId));
        }

        @JavascriptInterface
        public void playLiveStreamUrl(final String url) {
            mainHandler.post(() -> playLiveRadioUrlNatively(url, "RADIO"));
        }

        @JavascriptInterface
        public void playLiveStreamUrlWithName(final String url, final String name) {
            mainHandler.post(() -> playLiveRadioUrlNatively(url, name));
        }

        @JavascriptInterface
        public void showStationDialog(final int editIdx, final String name, final String url) {
            mainHandler.post(() -> openAddOrEditStationDialog(editIdx, name, url));
        }

        @JavascriptInterface
        public void seekToSeconds(final int sec) {
            mainHandler.post(() -> {
                try {
                    if (!isLiveRadioStream) {
                        ArchiveDspAudioTrack curTrack = dspTrackPlayer;
                        if (curTrack != null) curTrack.seekToMs(sec * 1000);
                        else if (nativePlayer != null) nativePlayer.seekTo(sec * 1000);
                    }
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void stopAudio() { mainHandler.post(() -> stopNativePlayer()); }

        @JavascriptInterface
        public void togglePause() {
            mainHandler.post(() -> {
                try {
                    if (isLiveRadioStream) {
                        MainActivity.PriorityRadioEngine.togglePause(prefs);
                        boolean pl = MainActivity.PriorityRadioEngine.isRadioPlaying();
                        if (playerWeb != null) playerWeb.evaluateJavascript("if(typeof setPlayingUI==='function')setPlayingUI(" + pl + ");renderPlaylist();", null);
                        if (pl) mainHandler.post(progressTicker);
                    } else if (dspTrackPlayer != null) {
                        ArchiveDspAudioTrack curTrack = dspTrackPlayer;
                        if (curTrack.isPlaying()) {
                            curTrack.pause();
                            if (playerWeb != null) playerWeb.evaluateJavascript("if(typeof setPlayingUI==='function')setPlayingUI(false);renderPlaylist();", null);
                        } else {
                            curTrack.resume();
                            if (playerWeb != null) playerWeb.evaluateJavascript("if(typeof setPlayingUI==='function')setPlayingUI(true);renderPlaylist();", null);
                            mainHandler.post(progressTicker);
                        }
                    } else if (nativePlayer != null) {
                        if (nativePlayer.isPlaying()) {
                            nativePlayer.pause();
                            if (playerWeb != null) playerWeb.evaluateJavascript("if(typeof setPlayingUI==='function')setPlayingUI(false);renderPlaylist();", null);
                        } else {
                            nativePlayer.start();
                            if (playerWeb != null) playerWeb.evaluateJavascript("if(typeof setPlayingUI==='function')setPlayingUI(true);renderPlaylist();", null);
                            mainHandler.post(progressTicker);
                        }
                    }
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void openGoogleDriveFolder() {
            mainHandler.post(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("https://drive.google.com/drive/folders/" + GDRIVE_ROOT_FOLDER_ID));
                    startActivity(i);
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public boolean isVoiceReadoutOn() {
            return prefs != null && prefs.getBoolean("voice_readout_on", false);
        }

        @JavascriptInterface
        public void setVoiceReadoutOn(final boolean enabled) {
            if (prefs != null) {
                prefs.edit().putBoolean("voice_readout_on", enabled).apply();
            }
        }

        @JavascriptInterface
        public void speakCaption(final String text) {
            mainHandler.post(() -> {
                if (tts != null && ttsReady && text != null && !text.trim().isEmpty()) {
                    String clean = text.trim();
                    int commaIdx = clean.indexOf(',');
                    String chKey = (commaIdx != -1 ? clean.substring(commaIdx + 1) : clean).trim().toLowerCase(Locale.ROOT);
                    long now = System.currentTimeMillis();
                    if (!clean.equalsIgnoreCase("Voice readout on") && chKey.equals(lastSpokenCaption) && (now - lastSpokenCaptionMs < 30000L)) {
                        return;
                    }
                    lastSpokenCaption = chKey;
                    lastSpokenCaptionMs = now;
                    MainActivity.PriorityRadioEngine.onTtsSpeechStateChanged(prefs, true);
                    if (Build.VERSION.SDK_INT >= 21) {
                        Bundle params = new Bundle();
                        params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, MainActivity.getSavedTtsVolume(prefs));
                        tts.speak(clean, TextToSpeech.QUEUE_FLUSH, params, "player_tts_" + now);
                    } else {
                        tts.speak(clean, TextToSpeech.QUEUE_FLUSH, null);
                    }
                }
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
        public boolean isScannerPowerOn() {
            return MainActivity.isScannerPowerOn();
        }

        @JavascriptInterface
        public boolean isScannerSoundOn() {
            return MainActivity.isScannerSoundOn();
        }

        @JavascriptInterface
        public boolean toggleScannerPower() {
            return MainActivity.toggleScannerPowerFromExternal();
        }

        @JavascriptInterface
        public boolean toggleScannerSound() {
            return MainActivity.toggleScannerSoundFromExternal();
        }

        @JavascriptInterface
        public void openToolsMenu() {
            MainActivity.openToolsMenuFromExternal(PlayerActivity.this);
        }

        @JavascriptInterface
        public void minimizeApp() {
            mainHandler.post(() -> moveTaskToBack(true));
        }

        @JavascriptInterface
        public void confirmPowerOff() {
            mainHandler.post(() -> {
                new AlertDialog.Builder(PlayerActivity.this)
                        .setTitle("Power Off ProScan?")
                        .setMessage("Stop audio and close the app?")
                        .setPositiveButton("Power Off", (d, w) -> {
                            if (playerWeb != null) {
                                playerWeb.evaluateJavascript("if(window.__performPlayerPowerOff)window.__performPlayerPowerOff();else if(window.PlayerBridge)window.PlayerBridge.exitEntireApp();", null);
                            } else {
                                exitEntireApp();
                            }
                        })
                        .setNeutralButton("Minimize", (d, w) -> moveTaskToBack(true))
                        .setNegativeButton("Cancel", null)
                        .show();
            });
        }

        @JavascriptInterface
        public void exitEntireApp() {
            mainHandler.post(() -> {
                stopNativePlayer();
                try { stopService(new Intent(PlayerActivity.this, AudioKeepAliveService.class)); } catch (Exception ignored) {}
                boolean tsDisconnected = MainActivity.disconnectTailscaleIfUsedStatic();
                Runnable finishNow = () -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        finishAffinity();
                        finishAndRemoveTask();
                    } else {
                        finishAffinity();
                    }
                    System.exit(0);
                };
                if (tsDisconnected) {
                    mainHandler.postDelayed(finishNow, 250L);
                } else {
                    finishNow.run();
                }
            });
        }

        @JavascriptInterface
        public void markArchiveSeenNow() {
            MainActivity.markArchiveSeenNowStatic(prefs);
        }

        @JavascriptInterface
        public void closePlayerKeepRadio() {
            if (!"radio".equalsIgnoreCase(initialStartMode)) {
                MainActivity.markArchiveSeenNowStatic(prefs);
            }
            mainHandler.post(() -> {
                stopArchiveOnlyPlayer();
                finish();
                overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
            });
        }

        @JavascriptInterface
        public void closePlayer() {
            mainHandler.post(() -> {
                stopArchiveOnlyPlayer();
                finish();
                overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
            });
        }
    }

    private String fetchUrlText(String urlStr) {
        try {
            String sep = urlStr.contains("?") ? "&" : "?";
            URL url = new URL(urlStr + sep + "_t=" + System.currentTimeMillis());
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(9000);
            conn.setReadTimeout(9000);
            conn.setUseCaches(false);
            conn.setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate");
            conn.setRequestProperty("Pragma", "no-cache");
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36");
            BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) sb.append(line).append("\n");
            reader.close();
            conn.disconnect();
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private Map<String, String> parseDriveFolderAllItems(String folderId) {
        Map<String, String> map = new LinkedHashMap<>();
        if (folderId == null || folderId.isEmpty()) return map;
        String html1 = fetchUrlText("https://drive.google.com/embeddedfolderview?id=" + folderId);
        if (!html1.isEmpty()) {
            Pattern p1 = Pattern.compile("id=\"entry-([A-Za-z0-9_-]{15,})\"[\\s\\S]*?<div class=\"flip-entry-title\">([^<]+)</div>");
            Matcher m1 = p1.matcher(html1);
            while (m1.find()) {
                map.put(m1.group(2).trim().replace("&amp;", "&").replace("&#39;", "'").replace("&quot;", "\""), m1.group(1).trim());
            }
        }
        String html2 = fetchUrlText("https://drive.google.com/drive/folders/" + folderId);
        if (!html2.isEmpty()) {
            String unescaped = html2.replace("\\u0022", "\"").replace("\\\"", "\"");
            Pattern p2 = Pattern.compile("\"([A-Za-z0-9_-]{25,44})\"[^\\[]{0,140}?\"([^\"]+\\.mp3)\"");
            Matcher m2 = p2.matcher(unescaped);
            while (m2.find()) map.put(m2.group(2).trim().replace("&amp;", "&").replace("&#39;", "'"), m2.group(1).trim());
            Pattern p3 = Pattern.compile("\"([A-Za-z0-9_-]{25,44})\"[^\\[]{0,140}?\"(\\d{2}-\\d{2}-\\d{2}|Scan)\"");
            Matcher m3 = p3.matcher(unescaped);
            while (m3.find()) map.put(m3.group(2).trim(), m3.group(1).trim());
        }
        return map;
    }

    private static class RecItem implements Comparable<RecItem> {
        String fileId, fileName, relPath, dateStr, timeStr, freq, dur, name, transcript, sortKey;
        @Override
        public int compareTo(RecItem o) { return o.sortKey.compareTo(this.sortKey); }
    }

    private RecItem parseMp3Filename(String dateFolder, String subFolder, String fileName, String fileId) {
        String base = fileName.endsWith(".mp3") ? fileName.substring(0, fileName.length() - 4) : fileName;
        String extractedTranscript = "";
        int trSplit = base.indexOf(" __ ");
        if (trSplit != -1) {
            extractedTranscript = base.substring(trSplit + 4).trim();
            base = base.substring(0, trSplit).trim();
        }
        Pattern pat = Pattern.compile("^(.*?)\\s+-\\s+(\\d+\\.\\d+)\\s+-\\s+(\\d{2})-(\\d{2})-(\\d{2})(?:.*?TO\\s+(\\d{2})-(\\d{2})-(\\d{2}))?");
        Matcher m = pat.matcher(base);
        RecItem item = new RecItem();
        item.fileId = fileId;
        item.fileName = fileName;
        item.relPath = (subFolder != null && !subFolder.isEmpty())
                ? (dateFolder + "/" + subFolder + "/" + fileName)
                : (dateFolder + "/" + fileName);
        item.dateStr = dateFolder;
        item.transcript = extractedTranscript;
        if (m.find()) {
            item.name = m.group(1).trim();
            item.freq = m.group(2).trim();
            String h1 = m.group(3), m1 = m.group(4), s1 = m.group(5);
            item.timeStr = h1 + ":" + m1 + ":" + s1;
            item.dur = "00:03";
            if (m.group(6) != null) {
                try {
                    int t1 = Integer.parseInt(h1) * 3600 + Integer.parseInt(m1) * 60 + Integer.parseInt(s1);
                    int t2 = Integer.parseInt(m.group(6)) * 3600 + Integer.parseInt(m.group(7)) * 60 + Integer.parseInt(m.group(8));
                    int diff = t2 - t1;
                    if (diff < 0) diff += 86400;
                    item.dur = String.format(Locale.US, "%02d:%02d", diff / 60, diff % 60);
                } catch (Exception ignored) {}
            }
        } else {
            String[] parts = base.split(" - ");
            item.name = parts.length > 0 ? parts[0].trim() : base;
            item.freq = parts.length > 1 ? parts[1].trim() : "---.----";
            item.timeStr = parts.length > 2 ? parts[2].replace('-', ':').trim() : "00:00:00";
            item.dur = "--:--";
        }
        String[] dp = dateFolder.split("-");
        String isoDate = dp.length == 3 ? (dp[2] + "-" + dp[0] + "-" + dp[1]) : dateFolder;
        item.sortKey = isoDate + " " + item.timeStr + " " + fileName;
        return item;
    }

    private void loadLiveGoogleDriveRecordings() {
        if (isFetchingDrive) return;
        isFetchingDrive = true;
        executor.execute(() -> {
            try {
                Map<String, String> rootItems = parseDriveFolderAllItems(GDRIVE_ROOT_FOLDER_ID);
                List<String> dateFolders = new ArrayList<>();
                for (String title : rootItems.keySet()) {
                    if (title.matches("\\d{2}-\\d{2}-\\d{2}")) dateFolders.add(title);
                }
                Collections.sort(dateFolders, (a, b) -> {
                    String[] pa = a.split("-"), pb = b.split("-");
                    String ka = pa.length == 3 ? (pa[2] + pa[0] + pa[1]) : a;
                    String kb = pb.length == 3 ? (pb[2] + pb[0] + pb[1]) : b;
                    return kb.compareTo(ka);
                });
                List<RecItem> allItems = new ArrayList<>();
                int maxDates = Math.min(dateFolders.size(), 3);
                for (int i = 0; i < maxDates; i++) {
                    String dFolder = dateFolders.get(i);
                    String dId = rootItems.get(dFolder);
                    if (dId == null) continue;
                    Map<String, String> dateChildren = parseDriveFolderAllItems(dId);
                    for (Map.Entry<String, String> e : dateChildren.entrySet()) {
                        if (e.getKey().toLowerCase().endsWith(".mp3")) {
                            allItems.add(parseMp3Filename(dFolder, "", e.getKey(), e.getValue()));
                        } else {
                            Map<String, String> subChildren = parseDriveFolderAllItems(e.getValue());
                            for (Map.Entry<String, String> se : subChildren.entrySet()) {
                                if (se.getKey().toLowerCase().endsWith(".mp3")) {
                                    allItems.add(parseMp3Filename(dFolder, e.getKey(), se.getKey(), se.getValue()));
                                }
                            }
                        }
                    }
                }
                Collections.sort(allItems);
                JSONArray arr = new JSONArray();
                for (RecItem it : allItems) {
                    JSONObject o = new JSONObject();
                    o.put("fileId", it.fileId);
                    o.put("fileName", it.fileName);
                    o.put("relPath", it.relPath != null ? it.relPath : "");
                    o.put("dateStr", it.dateStr);
                    o.put("timeStr", it.timeStr);
                    o.put("freq", it.freq);
                    o.put("dur", it.dur);
                    o.put("name", it.name);
                    o.put("transcript", it.transcript != null ? it.transcript : "");
                    arr.put(o);
                }
                final String escapedJson = JSONObject.quote(arr.toString());
                mainHandler.post(() -> {
                    isFetchingDrive = false;
                    if (playerWeb != null) {
                        playerWeb.evaluateJavascript("if(window.onDriveRecordingsLoaded)window.onDriveRecordingsLoaded(" + escapedJson + ");", null);
                    }
                });
            } catch (Exception ignored) {
                isFetchingDrive = false;
            }
        });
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
    }

    @Override
    protected void onPause() {
        try {
            if (sensorManager != null) sensorManager.unregisterListener(this);
        } catch (Exception ignored) {}
        super.onPause();
        if (playerWeb != null) {
            playerWeb.evaluateJavascript("if(window.markCurrentListAsVisited)window.markCurrentListAsVisited();", null);
        }
    }

    private String buildPlayerTvNavJs() {
        return "(function(){"
                + "if(typeof window.__onPlayerTvKey==='function')return;"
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
                + "  var rEl=ensureRing(),lEl=document.getElementById('tv-focus-lbl');"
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
                + "    var t=(el.innerText||el.value||el.title||el.id||'ITEM').replace(/\\s+/g,' ').trim().slice(0,22);"
                + "    lEl.textContent='▶ '+(t||'SELECT');"
                + "    lEl.style.top=(r.top<36)?(r.height+8)+'px':'-26px';"
                + "  }"
                + "}"
                + "window.addEventListener('scroll',function(){if(window.__tvFocusEl)syncRing(window.__tvFocusEl,false);},true);"
                + "window.__onPlayerTvKey=function(act){"
                + "  try{"
                + "    var all=Array.prototype.slice.call(document.querySelectorAll('button,select,.track-item,.radio-card,.btn,[role=\"button\"]'));"
                + "    var vis=all.filter(function(el){"
                + "      if(!el||el.disabled)return false;"
                + "      var cs=getComputedStyle(el);"
                + "      if(cs.display==='none'||cs.visibility==='hidden'||parseFloat(cs.opacity)<0.05)return false;"
                + "      var r=el.getBoundingClientRect();"
                + "      return r.width>10&&r.height>10&&r.bottom>0&&r.right>0;"
                + "    });"
                + "    if(!vis.length)return;"
                + "    var cur=window.__tvFocusEl;"
                + "    if(!cur||vis.indexOf(cur)===-1)cur=null;"
                + "    function setFocus(el){"
                + "      window.__tvFocusEl=el;"
                + "      if(el){try{el.scrollIntoView({block:'nearest',inline:'nearest'});}catch(e){} syncRing(el,false);}"
                + "    }"
                + "    if(act==='ok'){"
                + "      if(!cur){setFocus(vis[0]);return;}"
                + "      syncRing(cur,true);"
                + "      setTimeout(function(){syncRing(cur,false);},200);"
                + "      try{cur.click();}catch(e){}"
                + "      return;"
                + "    }"
                + "    if(!cur){setFocus(vis[0]);return;}"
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

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event != null) {
            int code = event.getKeyCode();
            int action = event.getAction();
            boolean isDpad = (code == KeyEvent.KEYCODE_DPAD_LEFT
                    || code == KeyEvent.KEYCODE_DPAD_RIGHT
                    || code == KeyEvent.KEYCODE_DPAD_UP
                    || code == KeyEvent.KEYCODE_DPAD_DOWN
                    || code == KeyEvent.KEYCODE_DPAD_CENTER);
            if (code == KeyEvent.KEYCODE_MENU) {
                if (action == KeyEvent.ACTION_DOWN) MainActivity.openToolsMenuFromExternal(this);
                return true;
            }
            if (isDpad && playerWeb != null) {
                if (action == KeyEvent.ACTION_UP) return true;
                if (action == KeyEvent.ACTION_DOWN) {
                    String act = code == KeyEvent.KEYCODE_DPAD_LEFT ? "left"
                            : code == KeyEvent.KEYCODE_DPAD_RIGHT ? "right"
                            : code == KeyEvent.KEYCODE_DPAD_UP ? "up"
                            : code == KeyEvent.KEYCODE_DPAD_DOWN ? "down" : "ok";
                    String js = buildPlayerTvNavJs()
                            + "try{if(typeof window.__onPlayerTvKey==='function')window.__onPlayerTvKey("
                            + JSONObject.quote(act) + ");}catch(e){}";
                    playerWeb.evaluateJavascript(js, null);
                    return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onDestroy() {
        if (sActivePlayerInstance == this) sActivePlayerInstance = null;
        MainActivity.PriorityRadioEngine.setStationChangeListener(null);
        try { if (sensorManager != null) sensorManager.unregisterListener(this); } catch (Exception ignored) {}
        try { unregisterReceiver(noisyAudioReceiver); } catch (Exception ignored) {}
        try {
            if (audioManager != null && Build.VERSION.SDK_INT >= 23) {
                audioManager.unregisterAudioDeviceCallback(btDeviceCallback);
            }
        } catch (Exception ignored) {}
        mainHandler.removeCallbacks(autoSyncRunnable);
        mainHandler.removeCallbacks(debouncedBtDisconnectCheck);
        stopArchiveOnlyPlayer();
        if (!MainActivity.PriorityRadioEngine.isRadioPlaying() && !MainActivity.PriorityRadioEngine.isUserRequestedPlay()) {
            releasePlaybackLocks();
        }
        try {
            if (tts != null) { tts.stop(); tts.shutdown(); }
            if (playerWeb != null) { playerWeb.loadUrl("about:blank"); playerWeb.destroy(); }
        } catch (Exception ignored) {}
        super.onDestroy();
    }
}
