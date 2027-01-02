package com.proscan.interfaceapp;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.UiModeManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.drawable.Icon;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;
import android.view.KeyEvent;

public class AudioKeepAliveService extends Service {

    public static final String ACT_PLAY_PAUSE = "com.proscan.interfaceapp.ACT_PLAY_PAUSE";
    public static final String ACT_PAUSE_STOP = "com.proscan.interfaceapp.ACT_PAUSE_STOP";
    public static final String ACT_BT_TAP = "com.proscan.interfaceapp.ACT_BT_TAP";
    public static final String ACT_NEXT = "com.proscan.interfaceapp.ACT_NEXT";
    public static final String ACT_PREV = "com.proscan.interfaceapp.ACT_PREV";
    public static final String ACT_TOGGLE_DUCK = "com.proscan.interfaceapp.ACT_TOGGLE_DUCK";
    public static final String ACT_RECONNECT = "com.proscan.interfaceapp.ACT_RECONNECT";
    public static final String ACT_UPDATE_META = "com.proscan.interfaceapp.ACT_UPDATE_META";

    public static final String EXTRA_TITLE = "meta_title";
    public static final String EXTRA_SUBTITLE = "meta_subtitle";
    public static final String EXTRA_PLAYING = "meta_playing";
    public static final String EXTRA_DUCK_ON = "meta_duck_on";

    public interface MediaControlListener {
        void onMediaControlAction(String action);
    }

    private static volatile MediaControlListener sControlListener = null;
    private static volatile AudioKeepAliveService sRunningInstance = null;

    private static final String CHANNEL_ID = "proscan_audio_channel";
    private PowerManager.WakeLock cpuWakeLock;
    private WifiManager.WifiLock wifiLock;
    private MediaSession mediaSession;

    private String curTitle = "ProScan Interface";
    private String curSubtitle = "Scanner & Priority Radio Audio Engine Active";
    private boolean curPlaying = true;
    private boolean curDuckOn = true;

    public static void setMediaControlListener(MediaControlListener listener) {
        sControlListener = listener;
    }

    public static void updateNotificationState(Context ctx, String title, String subtitle, boolean playing, boolean duckOn) {
        AudioKeepAliveService inst = sRunningInstance;
        if (inst != null) {
            inst.applyMetadataAndNotify(title, subtitle, playing, duckOn);
            return;
        }
        if (ctx == null) return;
        try {
            Intent i = new Intent(ctx.getApplicationContext(), AudioKeepAliveService.class);
            i.setAction(ACT_UPDATE_META);
            i.putExtra(EXTRA_TITLE, title != null ? title : "ProScan Interface");
            i.putExtra(EXTRA_SUBTITLE, subtitle != null ? subtitle : "Scanner & Priority Radio");
            i.putExtra(EXTRA_PLAYING, playing);
            i.putExtra(EXTRA_DUCK_ON, duckOn);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Exception ignored) {}
    }

    private void dispatchControlAction(final String action) {
        MediaControlListener l = sControlListener;
        if (l != null && action != null) {
            try {
                l.onMediaControlAction(action);
            } catch (Exception ignored) {}
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sRunningInstance = this;
        ensureMediaSession();
        acquireLocks();
    }

    private void ensureMediaSession() {
        try {
            if (mediaSession == null) {
                mediaSession = new MediaSession(this, "ProScanAudioSession");
                mediaSession.setFlags(
                        MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
                );
                mediaSession.setCallback(new MediaSession.Callback() {
                    @Override
                    public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
                        if (mediaButtonIntent != null) {
                            KeyEvent ke = mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                            if (ke != null && ke.getAction() == KeyEvent.ACTION_DOWN && ke.getRepeatCount() == 0) {
                                int code = ke.getKeyCode();
                                // Pause / Stop MUST always stop playback cleanly (never trigger radio toggle!)
                                if (code == KeyEvent.KEYCODE_MEDIA_PAUSE || code == KeyEvent.KEYCODE_MEDIA_STOP) {
                                    stopAllPlaybackFromNotification();
                                    return true;
                                }
                                // Ignore unsolicited KEYCODE_MEDIA_PLAY sent automatically by car Bluetooth / AA on connect
                                if (code == KeyEvent.KEYCODE_MEDIA_PLAY) {
                                    if (curPlaying) {
                                        dispatchControlAction(ACT_PLAY_PAUSE);
                                    }
                                    return true;
                                }
                                // Earbud single/double tap (HEADSETHOOK / MEDIA_PLAY_PAUSE) and Next/Prev
                                if (code == KeyEvent.KEYCODE_HEADSETHOOK
                                        || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                                        || code == KeyEvent.KEYCODE_MEDIA_NEXT
                                        || code == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
                                    dispatchControlAction(ACT_BT_TAP);
                                    return true;
                                }
                            }
                        }
                        return super.onMediaButtonEvent(mediaButtonIntent);
                    }

                    @Override
                    public void onPlay() {
                        // Never auto-start radio on unsolicited car Bluetooth / Android Auto connect
                        if (MainActivity.PriorityRadioEngine.isRadioPlaying() || MainActivity.isScannerSoundOn()) {
                            return;
                        }
                        try {
                            UiModeManager um = (UiModeManager) getSystemService(UI_MODE_SERVICE);
                            if (um != null && um.getCurrentModeType() == Configuration.UI_MODE_TYPE_CAR) {
                                return;
                            }
                        } catch (Exception ignored) {}
                        dispatchControlAction(ACT_PLAY_PAUSE);
                    }

                    @Override
                    public void onPause() {
                        // Notification dropdown Pause button MUST immediately pause/stop playback
                        stopAllPlaybackFromNotification();
                    }

                    @Override
                    public void onStop() {
                        stopAllPlaybackFromNotification();
                    }

                    @Override
                    public void onSkipToNext() {
                        dispatchControlAction(ACT_NEXT);
                    }

                    @Override
                    public void onSkipToPrevious() {
                        dispatchControlAction(ACT_PREV);
                    }

                    @Override
                    public void onCustomAction(String action, Bundle extras) {
                        if (ACT_TOGGLE_DUCK.equals(action) || ACT_RECONNECT.equals(action)) {
                            dispatchControlAction(action);
                        }
                    }
                });
            }
            updateMediaSessionState();
            if (!mediaSession.isActive()) {
                mediaSession.setActive(true);
            }
        } catch (Exception ignored) {}
    }

    private void stopAllPlaybackFromNotification() {
        try {
            MainActivity.PriorityRadioEngine.pauseForAudioFocusLoss();
            MainActivity.PriorityRadioEngine.notifyStationChanged(
                    MainActivity.PriorityRadioEngine.getActiveStationUrl(),
                    MainActivity.PriorityRadioEngine.getActiveStationName(),
                    false,
                    "notif_pause"
            );
        } catch (Exception ignored) {}
        try {
            ProScanAutoMediaService.stopAllAudioFromExternal();
        } catch (Exception ignored) {}
        dispatchControlAction(ACT_PAUSE_STOP);
        applyMetadataAndNotify("ProScan Paused", "Tap Play or open app to resume", false, curDuckOn);
    }

    private void updateMediaSessionState() {
        if (mediaSession == null) return;
        try {
            mediaSession.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, curTitle)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, curSubtitle)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, "ProScan UBCD260DN")
                    .build());

            long actions = PlaybackState.ACTION_PLAY
                    | PlaybackState.ACTION_PAUSE
                    | PlaybackState.ACTION_PLAY_PAUSE
                    | PlaybackState.ACTION_SKIP_TO_NEXT
                    | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    | PlaybackState.ACTION_STOP;

            PlaybackState.Builder psb = new PlaybackState.Builder()
                    .setActions(actions)
                    .setState(curPlaying ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                            PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                            curPlaying ? 1.0f : 0.0f);

            psb.addCustomAction(new PlaybackState.CustomAction.Builder(
                    ACT_TOGGLE_DUCK,
                    "talkSPORT / 5 Live",
                    android.R.drawable.ic_menu_revert
            ).build());

            psb.addCustomAction(new PlaybackState.CustomAction.Builder(
                    ACT_RECONNECT,
                    "Reconnect Audio",
                    android.R.drawable.ic_popup_sync
            ).build());

            mediaSession.setPlaybackState(psb.build());
        } catch (Exception ignored) {}
    }

    private PendingIntent buildServiceActionIntent(String action, int reqCode) {
        Intent i = new Intent(this, AudioKeepAliveService.class);
        i.setAction(action);
        int flags = Build.VERSION.SDK_INT >= 23
                ? (PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)
                : PendingIntent.FLAG_UPDATE_CURRENT;
        return PendingIntent.getService(this, reqCode, i, flags);
    }

    private Notification buildMediaNotification() {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                this, 0, openIntent,
                Build.VERSION.SDK_INT >= 23
                        ? (PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)
                        : PendingIntent.FLAG_UPDATE_CURRENT
        );

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        builder
                .setContentTitle(curTitle)
                .setContentText(curSubtitle)
                .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
                .setContentIntent(pendingIntent)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true);

        int playPauseIcon = curPlaying ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play;
        String playPauseLabel = curPlaying ? "Pause" : "Play";

        builder.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_media_previous),
                "Prev",
                buildServiceActionIntent(ACT_PREV, 201)
        ).build());
        builder.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, playPauseIcon),
                playPauseLabel,
                buildServiceActionIntent(curPlaying ? ACT_PAUSE_STOP : ACT_PLAY_PAUSE, 202)
        ).build());
        builder.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_media_next),
                "Next",
                buildServiceActionIntent(ACT_NEXT, 203)
        ).build());
        builder.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_menu_revert),
                "TS / 5 Live",
                buildServiceActionIntent(ACT_TOGGLE_DUCK, 204)
        ).build());
        builder.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_popup_sync),
                "Reconnect",
                buildServiceActionIntent(ACT_RECONNECT, 205)
        ).build());

        if (mediaSession != null) {
            builder.setStyle(new Notification.MediaStyle()
                    .setMediaSession(mediaSession.getSessionToken())
                    .setShowActionsInCompactView(0, 1, 2));
        }

        return builder.build();
    }

    private void applyMetadataAndNotify(String title, String subtitle, boolean playing, boolean duckOn) {
        if (title != null && !title.trim().isEmpty()) curTitle = title.trim();
        if (subtitle != null && !subtitle.trim().isEmpty()) curSubtitle = subtitle.trim();
        curPlaying = playing;
        curDuckOn = duckOn;
        ensureMediaSession();
        ProScanAutoMediaService.syncExternalMetadata(curTitle, curSubtitle, curPlaying);
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(1001, buildMediaNotification());
            }
        } catch (Exception ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        createChannelIfNeeded();
        if (intent != null && intent.getAction() != null) {
            String act = intent.getAction();
            if (ACT_PAUSE_STOP.equals(act)) {
                stopAllPlaybackFromNotification();
            } else if (ACT_PLAY_PAUSE.equals(act)
                    || ACT_NEXT.equals(act)
                    || ACT_PREV.equals(act)
                    || ACT_TOGGLE_DUCK.equals(act)
                    || ACT_RECONNECT.equals(act)) {
                dispatchControlAction(act);
            } else if (ACT_UPDATE_META.equals(act)) {
                String t = intent.getStringExtra(EXTRA_TITLE);
                String s = intent.getStringExtra(EXTRA_SUBTITLE);
                if (t != null && !t.trim().isEmpty()) curTitle = t.trim();
                if (s != null && !s.trim().isEmpty()) curSubtitle = s.trim();
                curPlaying = intent.getBooleanExtra(EXTRA_PLAYING, curPlaying);
                curDuckOn = intent.getBooleanExtra(EXTRA_DUCK_ON, curDuckOn);
            }
        }
        ensureMediaSession();
        Notification notification = buildMediaNotification();

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(1001, notification);
        }
        acquireLocks();
        return START_STICKY;
    }

    private void acquireLocks() {
        try {
            if (cpuWakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    cpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ProScan:CpuAudioLock");
                    cpuWakeLock.setReferenceCounted(false);
                }
            }
            if (cpuWakeLock != null && !cpuWakeLock.isHeld()) {
                cpuWakeLock.acquire();
            }

            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                if (wm != null) {
                    int lockMode = Build.VERSION.SDK_INT >= 29
                            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifiLock = wm.createWifiLock(lockMode, "ProScan:WifiAudioLock");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) {
                wifiLock.acquire();
            }
        } catch (Exception ignored) {}
    }

    private void createChannelIfNeeded() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "ProScan Background Audio", NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Keeps scanner and radio streams active when the screen is off");
            channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(channel);
        }
    }

    @Override
    public void onDestroy() {
        sRunningInstance = null;
        try {
            if (mediaSession != null) {
                mediaSession.setActive(false);
                mediaSession.release();
                mediaSession = null;
            }
        } catch (Exception ignored) {}
        try {
            if (cpuWakeLock != null && cpuWakeLock.isHeld()) cpuWakeLock.release();
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {}
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
