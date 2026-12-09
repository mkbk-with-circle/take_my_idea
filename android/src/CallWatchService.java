package net.thoughttodo.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.util.concurrent.Executor;

/**
 * Zero-microphone, zero-idle-CPU call watcher service.
 * Keeps the microphone completely OFF while idle; automatically detects incoming/outgoing
 * phone calls and WeChat/QQ VoIP voice calls via AudioManager mode events, and immediately
 * transcribes + summarizes the dual-party call recording upon hangup.
 */
public final class CallWatchService extends Service {
    static final String ACTION_STOP = "net.thoughttodo.app.STOP_CALL_WATCH";
    static final String PREF_CALL_AUTO_WATCH = "call_auto_watch";
    private static final String CHANNEL = "call_auto_watch";
    private static final int NOTIFICATION_ID = 77;

    static volatile boolean running;
    static volatile boolean callActiveNow;

    private final Handler main = new Handler(Looper.getMainLooper());
    private AudioManager audioManager;
    private Object modeListener; // AudioManager.OnModeChangedListener on API 31+
    private Runnable legacyPoller;
    private boolean wasInCall;

    static boolean isEnabled(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("thought_todo", Context.MODE_PRIVATE);
        return prefs.getBoolean(PREF_CALL_AUTO_WATCH, CallRecordingScanner.hasAuthorizedFolder(context));
    }

    static void startIfEnabled(Context context) {
        if (!isEnabled(context) || !CallRecordingScanner.hasAuthorizedFolder(context)) return;
        try {
            context.startForegroundService(new Intent(context, CallWatchService.class));
        } catch (RuntimeException ignored) {
            // If OS blocks background FGS start, JobScheduler backup still handles hangup transcription.
            CallTranscribeJobService.schedulePeriodic(context);
        }
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        SharedPreferences prefs = getSharedPreferences("thought_todo", MODE_PRIVATE);
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            prefs.edit().putBoolean(PREF_CALL_AUTO_WATCH, false).apply();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!CallRecordingScanner.hasAuthorizedFolder(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        prefs.edit().putBoolean(PREF_CALL_AUTO_WATCH, true).apply();

        if (!running) {
            audioManager = getSystemService(AudioManager.class);
            boolean inCall = VoiceRecordingService.isSystemInCall(audioManager);
            wasInCall = inCall;
            callActiveNow = inCall;
            try {
                Notification notif = buildNotification(inCall, null);
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                } else {
                    startForeground(NOTIFICATION_ID, notif);
                }
                running = true;
                registerCallModeWatcher();
                CallTranscribeJobService.schedulePeriodic(this);
            } catch (RuntimeException e) {
                running = false;
                stopSelf();
                return START_NOT_STICKY;
            }
        }
        return START_STICKY;
    }

    private void registerCallModeWatcher() {
        if (audioManager == null) return;
        if (Build.VERSION.SDK_INT >= 31) {
            Executor mainExec = main::post;
            AudioManager.OnModeChangedListener listener = this::onAudioModeChanged;
            modeListener = listener;
            audioManager.addOnModeChangedListener(mainExec, listener);
        } else {
            legacyPoller = new Runnable() {
                @Override public void run() {
                    if (!running) return;
                    onAudioModeChanged(audioManager.getMode());
                    main.postDelayed(this, 4000L);
                }
            };
            main.postDelayed(legacyPoller, 4000L);
        }
    }

    private void onAudioModeChanged(int mode) {
        boolean nowInCall = (mode == AudioManager.MODE_IN_CALL
                || mode == AudioManager.MODE_IN_COMMUNICATION
                || mode == AudioManager.MODE_RINGTONE);
        callActiveNow = nowInCall;
        if (nowInCall && !wasInCall) {
            wasInCall = true;
            VoiceRecordingService.callImportStatus = "检测到通话进行中 · 挂断后将自动转写双端录音";
            VoiceRecordingService.ambientVersion++;
            notifyStatus(true, "检测到语音通话中 · 挂断后自动离线转写并生成纪要");
        } else if (!nowInCall && wasInCall) {
            wasInCall = false;
            VoiceRecordingService.callImportStatus = "通话已结束，正在自动提取双端录音转写…";
            VoiceRecordingService.ambientVersion++;
            notifyStatus(false, "正在自动转写刚结束的通话录音…");
            triggerPostCallImport();
        }
    }

    private void triggerPostCallImport() {
        final Context appCtx = getApplicationContext();
        CallTranscribeJobService.scheduleImmediate(appCtx, 2500L);
        new Thread(() -> {
            int[] delays = new int[]{2500, 6000, 13000};
            for (int delay : delays) {
                if (!running) return;
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    return;
                }
                int count = VoiceRecordingService.scanAndTranscribeNewCalls(appCtx);
                if (count > 0) {
                    main.post(() -> notifyStatus(false, VoiceRecordingService.callImportStatus));
                    return;
                }
            }
            main.post(() -> notifyStatus(false, null));
        }, "call-watch-import").start();
    }

    private Notification buildNotification(boolean inCall, String customSub) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL, "通话自动转写守护", NotificationManager.IMPORTANCE_MIN));
        Intent openIntent = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("open_tab", 1);
        PendingIntent openPi = PendingIntent.getActivity(
                this, 10, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String title = inCall ? "随手待办 · 通话录音自动监听中" : "随手待办 · 来电/微信通话自动转写已就绪";
        String text = customSub != null ? customSub
                : (inCall ? "挂断后将自动离线转写双端对话并整理纪要" : "平时不占用麦克风，仅在通话结束后自动转写");
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(openPi)
                .setOngoing(true)
                .build();
    }

    private void notifyStatus(boolean inCall, String customSub) {
        if (!running) return;
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification(inCall, customSub));
        } catch (RuntimeException ignored) {
        }
    }

    @Override public void onDestroy() {
        running = false;
        callActiveNow = false;
        if (Build.VERSION.SDK_INT >= 31 && audioManager != null && modeListener != null) {
            try {
                audioManager.removeOnModeChangedListener((AudioManager.OnModeChangedListener) modeListener);
            } catch (Exception ignored) {
            }
        }
        if (legacyPoller != null) {
            main.removeCallbacks(legacyPoller);
        }
        super.onDestroy();
    }
}
