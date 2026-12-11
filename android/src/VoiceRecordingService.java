package net.thoughttodo.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.Vad;

import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class VoiceRecordingService extends Service {
    static final String STOP = "net.thoughttodo.app.STOP_VOICE";
    static final String START_AMBIENT = "net.thoughttodo.app.START_AMBIENT";
    static final String ATTACH_PROJECTION = "net.thoughttodo.app.ATTACH_PROJECTION";
    static final String NEW_SEGMENT = "net.thoughttodo.app.NEW_SEGMENT";
    static final String EXTRA_PROJECTION_CODE = "projection_result_code";
    static final String EXTRA_PROJECTION_DATA = "projection_result_data";
    static final String PREF_CAPTURE_INTERNAL = "capture_internal_audio_v2";
    static final String PREF_FORCE_BT_MIC = "force_bt_sco_mic";
    static final String PREF_EXCLUDE_NETEASE = "exclude_netease_music";
    private static final String[] NETEASE_PACKAGES = {
            "com.netease.cloudmusic",
            "com.netease.cloudmusic.lite",
            "com.netease.cloudmusic.hd"
    };
    private static final String PREF_AMBIENT_ON = "ambient_listening_on";
    private static final String CHANNEL = "voice_capture";
    private static final int NOTIFICATION = 76;
    private static final float[] END = new float[0];
    private static final int LIVE_MAX_SAMPLES = LocalSpeech.SAMPLE_RATE * 10;
    private static final int LIVE_MIN_SAMPLES = (int) (LocalSpeech.SAMPLE_RATE * 0.7f);
    private static final long LIVE_PARTIAL_INTERVAL_MS = 850L;

    static final AtomicBoolean IMPORTING_CALL = new AtomicBoolean(false);
    static volatile boolean active, finishing, ambientMode, inVoiceCall, internalAudioActive;
    static volatile long startedAt;
    static volatile int writtenSegments;
    static volatile long ambientVersion;
    static volatile long activeAmbientSessionId = -1L;
    static volatile String activeAmbientSessionDay = "";
    static volatile String ambientStatusText = "";
    static volatile String activeRouteLabel = "";
    static volatile String callImportStatus = "";
    static volatile String livePartialText = "";
    static volatile String error;

    private volatile boolean stopping;
    private Thread captureThread;
    private MediaProjection mediaProjection;

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    static boolean isSystemInCall(AudioManager am) {
        if (am == null) return false;
        int mode = am.getMode();
        return mode == AudioManager.MODE_IN_CALL
                || mode == AudioManager.MODE_IN_COMMUNICATION
                || mode == AudioManager.MODE_RINGTONE;
    }

    /** Scans authorized MIUI/sound_recorder folder and transcribes any new dual-party call recordings. */
    static int scanAndTranscribeNewCalls(Context appContext) {
        if (!CallRecordingScanner.hasAuthorizedFolder(appContext)) return 0;
        if (!IMPORTING_CALL.compareAndSet(false, true)) return 0;
        SharedPreferences prefs = appContext.getSharedPreferences("thought_todo", Context.MODE_PRIVATE);
        boolean autoOrganize = prefs.getBoolean("call_auto_organize", true);
        String origin = prefs.getString("origin", AppConfig.DEFAULT_ORIGIN);
        if (origin.isEmpty()) origin = AppConfig.DEFAULT_ORIGIN;
        String token = prefs.getString("token", AppConfig.DEFAULT_API_KEY);
        if (token.isEmpty()) token = AppConfig.DEFAULT_API_KEY;

        int importedFiles = 0;
        try {
            List<CallRecordingScanner.AudioEntry> entries = CallRecordingScanner.findNewRecordings(appContext);
            for (CallRecordingScanner.AudioEntry entry : entries) {
                callImportStatus = "正在离线转写" + entry.sourceLabel + "…";
                ambientVersion++;
                try {
                    AudioFileTranscriber.Result res = AudioFileTranscriber.transcribeToAmbientDetailed(
                            appContext, entry.uri, entry.sourceLabel, entry.lastModified,
                            (pct, count) -> {
                                callImportStatus = "正在离线转写" + entry.sourceLabel + "（" + pct + "% · " + count + "段）";
                                ambientVersion++;
                            });
                    CallRecordingScanner.markImported(appContext, entry.docId, entry.lastModified);
                    writtenSegments += res.segmentsCount;
                    importedFiles++;
                    boolean organized = false;
                    if (autoOrganize && res.segmentsCount > 0 && !res.transcriptText.isEmpty()
                            && !origin.isEmpty() && !token.isEmpty()) {
                        try {
                            String noteText = "【" + entry.sourceLabel + "】\n" + res.transcriptText;
                            if (noteText.length() > 60000) noteText = noteText.substring(0, 60000);
                            JSONObject body = new JSONObject()
                                    .put("request_id", "call-" + UUID.randomUUID().toString())
                                    .put("time_range", res.timeRange)
                                    .put("text", noteText);
                            Api.post(origin, "/api/notes/organize", token, body);
                            organized = true;
                        } catch (Exception ignored) {
                        }
                    }
                    String sessionContent = res.transcriptText.isEmpty()
                            ? "（该段通话录音未识别出有效人声）" : res.transcriptText;
                    LocalTodoStore.getInstance(appContext).createAmbientSession(
                            res.dayKey, entry.sourceLabel, "call", entry.lastModified, sessionContent, organized);
                    callImportStatus = "已自动转写" + entry.sourceLabel + "（" + res.segmentsCount + "段）"
                            + (organized ? " · 已自动生成纪要" : "");
                    ambientVersion++;
                } catch (Exception e) {
                    android.util.Log.w("ThoughtTodoVoice", "Failed to transcribe call recording: " + entry.name, e);
                    callImportStatus = "通话录音转写失败：" + entry.name;
                    ambientVersion++;
                }
            }
        } finally {
            IMPORTING_CALL.set(false);
        }
        return importedFiles;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        SharedPreferences prefs = getSharedPreferences("thought_todo", MODE_PRIVATE);
        if (intent != null && STOP.equals(intent.getAction())) {
            prefs.edit().putBoolean(PREF_AMBIENT_ON, false).apply();
            finishing = true;
            stopping = true;
            if (captureThread == null) {
                releaseProjection();
                ambientMode = false;
                active = false;
                inVoiceCall = false;
                internalAudioActive = false;
                activeRouteLabel = "";
                livePartialText = "";
                stopSelf();
            }
            return START_NOT_STICKY;
        }

        boolean wantAmbient = (intent != null && START_AMBIENT.equals(intent.getAction()))
                || (intent == null && prefs.getBoolean(PREF_AMBIENT_ON, false));

        int projCode = intent != null ? intent.getIntExtra(EXTRA_PROJECTION_CODE, 0) : 0;
        Intent projData = intent != null ? intent.getParcelableExtra(EXTRA_PROJECTION_DATA) : null;
        boolean hasProjectionGrant = Build.VERSION.SDK_INT >= 29
                && projCode == Activity.RESULT_OK && projData != null;

        if (captureThread != null) {
            if (intent != null && NEW_SEGMENT.equals(intent.getAction())) {
                activeAmbientSessionId = -1L;
                activeAmbientSessionDay = "";
                ambientVersion++;
                return ambientMode ? START_STICKY : START_NOT_STICKY;
            }
            if (hasProjectionGrant && intent != null && ATTACH_PROJECTION.equals(intent.getAction())) {
                try {
                    if (Build.VERSION.SDK_INT >= 30) {
                        int fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                                | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
                        startForeground(NOTIFICATION, notification(ambientMode, writtenSegments, inVoiceCall), fgsType);
                    }
                    releaseProjection();
                    initMediaProjection(projCode, projData);
                } catch (RuntimeException e) {
                    android.util.Log.w("ThoughtTodoVoice", "Live attach MediaProjection failed", e);
                }
            }
            return ambientMode ? START_STICKY : START_NOT_STICKY;
        }

        error = null;
        ambientMode = wantAmbient;
        if (wantAmbient) {
            prefs.edit().putBoolean(PREF_AMBIENT_ON, true).apply();
        }
        active = true;
        finishing = false;
        stopping = false;
        inVoiceCall = false;
        internalAudioActive = false;
        activeRouteLabel = "";
        activeAmbientSessionId = -1L;
        activeAmbientSessionDay = "";
        startedAt = 0;
        writtenSegments = 0;
        livePartialText = "";
        ambientStatusText = wantAmbient ? "正在启动常驻听写…" : "";
        try {
            Notification notif = notification(wantAmbient, 0, false);
            if (Build.VERSION.SDK_INT >= 30) {
                int fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                if (hasProjectionGrant) {
                    fgsType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
                }
                startForeground(NOTIFICATION, notif, fgsType);
            } else {
                startForeground(NOTIFICATION, notif);
            }
            if (hasProjectionGrant) {
                initMediaProjection(projCode, projData);
            }
            captureThread = new Thread(() -> record(wantAmbient), wantAmbient ? "ambient-voice" : "voice-recording");
            captureThread.start();
        } catch (RuntimeException problem) {
            releaseProjection();
            error = "无法启动音频采集，请检查录音权限。";
            active = false;
            ambientMode = false;
            internalAudioActive = false;
            livePartialText = "";
            prefs.edit().putBoolean(PREF_AMBIENT_ON, false).apply();
            stopSelf();
            return START_NOT_STICKY;
        }
        return wantAmbient ? START_STICKY : START_NOT_STICKY;
    }

    private void initMediaProjection(int resultCode, Intent data) {
        if (Build.VERSION.SDK_INT < 29) return;
        try {
            MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            if (mpm == null) return;
            MediaProjection mp = mpm.getMediaProjection(resultCode, data);
            if (mp == null) return;
            mp.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() {
                    mediaProjection = null;
                    internalAudioActive = false;
                    ambientVersion++;
                }
            }, new Handler(Looper.getMainLooper()));
            mediaProjection = mp;
            internalAudioActive = true;
        } catch (Exception e) {
            android.util.Log.w("ThoughtTodoVoice", "MediaProjection init failed", e);
            mediaProjection = null;
            internalAudioActive = false;
        }
    }

    private void releaseProjection() {
        MediaProjection mp = mediaProjection;
        mediaProjection = null;
        internalAudioActive = false;
        if (mp != null) {
            try { mp.stop(); } catch (Exception ignored) {}
        }
    }

    @SuppressLint("MissingPermission")
    private AudioRecord openInternalPlaybackRecord() {
        if (Build.VERSION.SDK_INT < 29) return null;
        MediaProjection mp = mediaProjection;
        if (mp == null) return null;
        try {
            SharedPreferences prefs = getSharedPreferences("thought_todo", MODE_PRIVATE);
            boolean excludeNetease = prefs.getBoolean(PREF_EXCLUDE_NETEASE, true);
            AudioPlaybackCaptureConfiguration.Builder configBuilder =
                    new AudioPlaybackCaptureConfiguration.Builder(mp)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN);
            if (excludeNetease) {
                for (String pkg : NETEASE_PACKAGES) {
                    try {
                        int uid = getPackageManager().getApplicationInfo(pkg, 0).uid;
                        if (uid > 0) {
                            configBuilder.excludeUid(uid);
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
            AudioPlaybackCaptureConfiguration config = configBuilder.build();
            int minBuf = AudioRecord.getMinBufferSize(LocalSpeech.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(LocalSpeech.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build();
            AudioRecord rec = new AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(config)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(Math.max(minBuf * 2, 8192))
                    .build();
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                rec.release();
                return null;
            }
            rec.startRecording();
            internalAudioActive = true;
            return rec;
        } catch (Exception e) {
            android.util.Log.w("ThoughtTodoVoice", "AudioPlaybackCapture open failed", e);
            internalAudioActive = false;
            return null;
        }
    }

    /**
     * Routes microphone input without disrupting ongoing Bluetooth A2DP stereo music by default.
     * Wired/USB headsets do not conflict with stereo playback and auto-switch immediately;
     * Bluetooth SCO/HFP mic is only activated if the user explicitly opted into PREF_FORCE_BT_MIC.
     */
    private String applyDynamicInputRouting(AudioManager am, AudioRecord micRecord) {
        if (am == null || micRecord == null) return "手机麦";
        SharedPreferences prefs = getSharedPreferences("thought_todo", MODE_PRIVATE);
        boolean allowBtMic = prefs.getBoolean(PREF_FORCE_BT_MIC, false);

        AudioDeviceInfo wiredOrUsb = null;
        AudioDeviceInfo btInput = null;
        boolean hasBtA2dpOutput = false;
        try {
            AudioDeviceInfo[] inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
            for (AudioDeviceInfo dev : inputs) {
                int type = dev.getType();
                if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                        || type == AudioDeviceInfo.TYPE_USB_HEADSET
                        || type == AudioDeviceInfo.TYPE_USB_DEVICE) {
                    wiredOrUsb = dev;
                    break;
                }
                if (allowBtMic && (type == AudioDeviceInfo.TYPE_BLE_HEADSET
                        || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO)) {
                    btInput = dev;
                }
            }
            AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            for (AudioDeviceInfo out : outputs) {
                int t = out.getType();
                if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        || t == AudioDeviceInfo.TYPE_BLE_HEADSET
                        || t == AudioDeviceInfo.TYPE_BLE_SPEAKER) {
                    hasBtA2dpOutput = true;
                    break;
                }
            }
        } catch (Exception ignored) {
        }

        String micLabel = hasBtA2dpOutput ? "手机麦·不打断蓝牙音乐" : "手机麦";
        try {
            if (wiredOrUsb != null) {
                clearBtCommRoute(am);
                if (Build.VERSION.SDK_INT >= 28) micRecord.setPreferredDevice(wiredOrUsb);
                int t = wiredOrUsb.getType();
                micLabel = (t == AudioDeviceInfo.TYPE_USB_HEADSET || t == AudioDeviceInfo.TYPE_USB_DEVICE)
                        ? "USB耳机麦" : "有线耳机麦";
            } else if (allowBtMic && btInput != null) {
                boolean routed = enableBtCommRoute(am);
                if (Build.VERSION.SDK_INT >= 28) micRecord.setPreferredDevice(btInput);
                micLabel = routed || btInput.getType() == AudioDeviceInfo.TYPE_BLE_HEADSET
                        ? "蓝牙耳机麦" : micLabel;
            } else {
                clearBtCommRoute(am);
                if (Build.VERSION.SDK_INT >= 28) micRecord.setPreferredDevice(null);
            }
        } catch (Exception ignored) {
        }
        String fullLabel = internalAudioActive ? (micLabel + " + 手机内录") : micLabel;
        activeRouteLabel = fullLabel;
        ambientVersion++;
        return fullLabel;
    }

    private boolean enableBtCommRoute(AudioManager am) {
        if (am == null) return false;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                List<AudioDeviceInfo> commDevs = am.getAvailableCommunicationDevices();
                for (AudioDeviceInfo dev : commDevs) {
                    int t = dev.getType();
                    if (t == AudioDeviceInfo.TYPE_BLE_HEADSET || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                        return am.setCommunicationDevice(dev);
                    }
                }
            } else if (am.isBluetoothScoAvailableOffCall()) {
                am.startBluetoothSco();
                am.setBluetoothScoOn(true);
                return true;
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    private void clearBtCommRoute(AudioManager am) {
        if (am == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                AudioDeviceInfo cur = am.getCommunicationDevice();
                if (cur != null && (cur.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        || cur.getType() == AudioDeviceInfo.TYPE_BLE_HEADSET)) {
                    am.clearCommunicationDevice();
                }
            } else if (am.isBluetoothScoOn()) {
                am.setBluetoothScoOn(false);
                am.stopBluetoothSco();
            }
        } catch (RuntimeException ignored) {
        }
    }

    private Notification notification(boolean ambient, int count, boolean inCall) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "本机语音转写", NotificationManager.IMPORTANCE_LOW));
        Intent screen = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (ambient) screen.putExtra("open_tab", 1);
        PendingIntent open = PendingIntent.getActivity(this, ambient ? 2 : 0, screen, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent stop = new Intent(this, VoiceRecordingService.class).setAction(STOP);
        PendingIntent end = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE);
        String title = ambient
                ? (inCall ? "随手待办 · 通话进行中" : "随手待办 · 常驻实时听写中")
                : "随手待办正在本机转写";
        String text;
        if (!ambient) {
            text = "音频不保存，完成后可编辑文字";
        } else if (inCall) {
            text = CallRecordingScanner.hasAuthorizedFolder(this)
                    ? "通话挂断后将自动离线转写双端通话录音"
                    : "系统通话占用麦克风，可在听写页授权系统通话录音自动转写";
        } else {
            String route = activeRouteLabel.isEmpty() ? "" : ("（" + activeRouteLabel + "）");
            text = (count > 0 ? "已实时记录 " + count + " 段" : "持续监听中") + route + " · 仅存本机";
        }
        String actionLabel = ambient ? "关闭听写" : "结束录音";
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, actionLabel, end).build())
                .setOngoing(true)
                .build();
    }

    private void updateNotification(boolean ambient, int count, boolean inCall) {
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) manager.notify(NOTIFICATION, notification(ambient, count, inCall));
        } catch (RuntimeException ignored) {
        }
    }

    private void triggerPostCallScans() {
        final Context appCtx = getApplicationContext();
        new Thread(() -> {
            int[] delaysMs = new int[]{2500, 6000, 12000};
            for (int delay : delaysMs) {
                if (stopping) return;
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    return;
                }
                if (scanAndTranscribeNewCalls(appCtx) > 0) {
                    updateNotification(true, writtenSegments, inVoiceCall);
                    return;
                }
            }
        }, "post-call-import").start();
    }

    private void decode(BlockingQueue<float[]> segments, AtomicReference<float[]> pendingPartial, boolean ambient)
            throws InterruptedException, IOException {
        OfflineRecognizer recognizer = LocalSpeech.recognizer(getAssets());
        try {
            if (ambient) {
                for (;;) {
                    float[] samples = segments.poll(120, TimeUnit.MILLISECONDS);
                    if (samples == END) {
                        livePartialText = "";
                        return;
                    }
                    if (samples != null) {
                        pendingPartial.set(null);
                        String text = LocalSpeech.decode(recognizer, samples);
                        livePartialText = "";
                        if (!text.isEmpty()) {
                            long nowMs = System.currentTimeMillis();
                            String today = VoiceFiles.todayDateKey();
                            String line = "[" + VoiceFiles.nowTimeTag() + "] " + text.trim();
                            VoiceFiles.appendAmbientLineAt(this, nowMs, text);
                            LocalTodoStore store = LocalTodoStore.getInstance(this);
                            store.importLegacyDayIfNeeded(this, today);
                            boolean appended = activeAmbientSessionId > 0
                                    && today.equals(activeAmbientSessionDay)
                                    && store.appendLineToAmbientSession(activeAmbientSessionId, line, nowMs);
                            if (!appended) {
                                activeAmbientSessionId = store.createAmbientSession(
                                        today, "常驻听写 · " + VoiceFiles.nowHmTag(), "ambient", nowMs, line, false);
                                activeAmbientSessionDay = today;
                            }
                            writtenSegments++;
                            updateNotification(true, writtenSegments, inVoiceCall);
                        }
                        ambientVersion++;
                        continue;
                    }
                    float[] partial = pendingPartial.getAndSet(null);
                    if (partial != null && partial.length >= LIVE_MIN_SAMPLES && !stopping) {
                        String draft = LocalSpeech.decode(recognizer, partial);
                        if (!draft.isEmpty() && !draft.equals(livePartialText)) {
                            livePartialText = draft;
                            ambientVersion++;
                        }
                    }
                }
            } else {
                try (BufferedWriter writer = VoiceFiles.newTranscript(this)) {
                    for (;;) {
                        float[] samples = segments.poll(120, TimeUnit.MILLISECONDS);
                        if (samples == END) {
                            livePartialText = "";
                            return;
                        }
                        if (samples != null) {
                            pendingPartial.set(null);
                            String text = LocalSpeech.decode(recognizer, samples);
                            livePartialText = "";
                            if (!text.isEmpty()) {
                                if (writtenSegments > 0) writer.newLine();
                                writer.write(text);
                                writer.flush();
                                writtenSegments++;
                            }
                            continue;
                        }
                        float[] partial = pendingPartial.getAndSet(null);
                        if (partial != null && partial.length >= LIVE_MIN_SAMPLES && !stopping) {
                            String draft = LocalSpeech.decode(recognizer, partial);
                            if (!draft.isEmpty()) livePartialText = draft;
                        }
                    }
                }
            }
        } finally {
            livePartialText = "";
            recognizer.release();
        }
    }

    private static void enqueue(BlockingQueue<float[]> segments, float[] samples, FutureTask<Void> decoder, boolean ambient)
            throws InterruptedException, ExecutionException {
        while (!decoder.isDone()) {
            if (segments.offer(samples, 200, TimeUnit.MILLISECONDS)) return;
            if (ambient && samples != END) return;
        }
        decoder.get();
    }

    private static void drain(Vad vad, BlockingQueue<float[]> segments, FutureTask<Void> decoder, boolean ambient)
            throws InterruptedException, ExecutionException {
        while (!vad.empty()) {
            float[] samples = vad.front().getSamples();
            vad.pop();
            if (samples.length > 0) enqueue(segments, samples, decoder, ambient);
        }
    }

    /** Returns true if exited because a voice call started (caller should enter call-wait loop). */
    @SuppressLint("MissingPermission")
    private boolean captureOnce(Vad vad, BlockingQueue<float[]> segments, AtomicReference<float[]> pendingPartial,
                                FutureTask<Void> decoder, boolean ambient, AudioManager audioManager)
            throws IOException, InterruptedException, ExecutionException {
        if (ambient && isSystemInCall(audioManager)) {
            return true;
        }
        int minimum = AudioRecord.getMinBufferSize(LocalSpeech.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new IOException("麦克风不支持 16 kHz");
        final AudioRecord microphone = new AudioRecord(MediaRecorder.AudioSource.MIC, LocalSpeech.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(minimum * 2, 8192));
        AudioRecord playbackRecord = null;
        AudioDeviceCallback deviceCallback = null;
        Handler mainHandler = new Handler(Looper.getMainLooper());

        short[] pcm = new short[LocalSpeech.FRAME_SAMPLES];
        short[] pbPcm = new short[LocalSpeech.FRAME_SAMPLES];
        float[] frame = new float[LocalSpeech.FRAME_SAMPLES];
        float[] liveBuf = new float[LIVE_MAX_SAMPLES];
        int liveLen = 0;
        long lastPartialAt = 0L;
        long lastCallCheckAt = 0L;
        long lastFolderPollAt = SystemClock.elapsedRealtime();
        int filled = 0;
        try {
            if (microphone.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("麦克风初始化失败");
            if (stopping) return false;
            playbackRecord = openInternalPlaybackRecord();
            microphone.startRecording();
            applyDynamicInputRouting(audioManager, microphone);

            if (audioManager != null) {
                deviceCallback = new AudioDeviceCallback() {
                    @Override public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                        if (!stopping && !inVoiceCall) {
                            applyDynamicInputRouting(audioManager, microphone);
                            updateNotification(ambient, writtenSegments, false);
                        }
                    }
                    @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                        if (!stopping && !inVoiceCall) {
                            applyDynamicInputRouting(audioManager, microphone);
                            updateNotification(ambient, writtenSegments, false);
                        }
                    }
                };
                audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler);
            }

            SharedPreferences livePrefs = getSharedPreferences("thought_todo", MODE_PRIVATE);
            boolean lastAllowBtMic = livePrefs.getBoolean(PREF_FORCE_BT_MIC, false);
            if (startedAt == 0) startedAt = SystemClock.elapsedRealtime();
            if (ambient) {
                inVoiceCall = false;
                ambientStatusText = "持续监听中";
                updateNotification(true, writtenSegments, false);
            }
            while (!stopping) {
                if (decoder.isDone()) decoder.get();
                long now = SystemClock.elapsedRealtime();
                if (now - lastCallCheckAt >= 900L) {
                    lastCallCheckAt = now;
                    boolean curAllowBtMic = livePrefs.getBoolean(PREF_FORCE_BT_MIC, false);
                    if (curAllowBtMic != lastAllowBtMic) {
                        lastAllowBtMic = curAllowBtMic;
                        applyDynamicInputRouting(audioManager, microphone);
                        updateNotification(ambient, writtenSegments, false);
                    }
                    boolean wantInternal = livePrefs.getBoolean(PREF_CAPTURE_INTERNAL, false);
                    if (playbackRecord != null && !wantInternal) {
                        try { playbackRecord.stop(); } catch (Exception ignored) {}
                        try { playbackRecord.release(); } catch (Exception ignored) {}
                        playbackRecord = null;
                        releaseProjection();
                        applyDynamicInputRouting(audioManager, microphone);
                        updateNotification(ambient, writtenSegments, false);
                    } else if (playbackRecord == null && wantInternal && mediaProjection != null) {
                        playbackRecord = openInternalPlaybackRecord();
                        applyDynamicInputRouting(audioManager, microphone);
                        updateNotification(ambient, writtenSegments, false);
                    }
                    if (ambient) {
                        if (isSystemInCall(audioManager)) {
                            return true;
                        }
                        if (now - lastFolderPollAt >= 20_000L) {
                            lastFolderPollAt = now;
                            final Context appCtx = getApplicationContext();
                            if (CallRecordingScanner.hasAuthorizedFolder(appCtx) && !IMPORTING_CALL.get()) {
                                new Thread(() -> scanAndTranscribeNewCalls(appCtx), "periodic-call-scan").start();
                            }
                        }
                    }
                }

                int count = microphone.read(pcm, filled, pcm.length - filled);
                if (count <= 0) throw new IOException("麦克风读取中断");
                filled += count;
                if (filled < pcm.length) continue;

                int pbRead = 0;
                if (playbackRecord != null) {
                    try {
                        pbRead = playbackRecord.read(pbPcm, 0, pbPcm.length, AudioRecord.READ_NON_BLOCKING);
                    } catch (Exception ignored) {
                        pbRead = 0;
                    }
                }

                for (int i = 0; i < pcm.length; i++) {
                    float m = pcm[i] / 32768.0f;
                    if (i < pbRead) {
                        float p = pbPcm[i] / 32768.0f;
                        float sum = m + p;
                        frame[i] = sum > 1.0f ? 1.0f : (sum < -1.0f ? -1.0f : sum);
                    } else {
                        frame[i] = m;
                    }
                }
                vad.acceptWaveform(frame);

                boolean finalizedAny = false;
                while (!vad.empty()) {
                    float[] samples = vad.front().getSamples();
                    if (samples.length > 0 && !segments.offer(samples, 200, TimeUnit.MILLISECONDS)) {
                        if (!ambient) throw new IOException("本机转写速度跟不上录音");
                    }
                    vad.pop();
                    finalizedAny = true;
                }

                if (finalizedAny) {
                    liveLen = 0;
                    pendingPartial.set(null);
                } else if (vad.isSpeechDetected()) {
                    if (liveLen + frame.length <= LIVE_MAX_SAMPLES) {
                        System.arraycopy(frame, 0, liveBuf, liveLen, frame.length);
                        liveLen += frame.length;
                    }
                    if (liveLen >= LIVE_MIN_SAMPLES && now - lastPartialAt >= LIVE_PARTIAL_INTERVAL_MS && segments.isEmpty()) {
                        pendingPartial.set(Arrays.copyOf(liveBuf, liveLen));
                        lastPartialAt = now;
                    }
                } else if (liveLen > 0) {
                    liveLen = 0;
                    pendingPartial.set(null);
                    if (!livePartialText.isEmpty()) {
                        livePartialText = "";
                        ambientVersion++;
                    }
                }
                filled = 0;
            }
            return false;
        } finally {
            pendingPartial.set(null);
            if (audioManager != null && deviceCallback != null) {
                try { audioManager.unregisterAudioDeviceCallback(deviceCallback); } catch (Exception ignored) {}
            }
            clearBtCommRoute(audioManager);
            if (playbackRecord != null) {
                try {
                    if (playbackRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) playbackRecord.stop();
                } catch (Exception ignored) {
                } finally {
                    playbackRecord.release();
                }
            }
            try {
                if (microphone.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) microphone.stop();
            } catch (IllegalStateException ignored) {
            } finally {
                microphone.release();
            }
            if (filled > 0 && filled < pcm.length && !decoder.isDone()) {
                Arrays.fill(frame, 0);
                for (int i = 0; i < filled; i++) frame[i] = pcm[i] / 32768.0f;
                vad.acceptWaveform(frame);
            }
        }
    }

    private void waitForCallEnd(AudioManager audioManager) throws InterruptedException {
        inVoiceCall = true;
        livePartialText = "";
        boolean hasFolder = CallRecordingScanner.hasAuthorizedFolder(this);
        ambientStatusText = hasFolder
                ? "通话进行中 · 挂断后将自动转写双端通话录音"
                : "通话进行中（系统静音麦克风）· 授权录音目录可自动转写双端通话";
        ambientVersion++;
        updateNotification(true, writtenSegments, true);

        while (!stopping && isSystemInCall(audioManager)) {
            Thread.sleep(500);
        }

        inVoiceCall = false;
        if (!stopping) {
            ambientStatusText = "通话已结束，恢复实时监听…";
            ambientVersion++;
            updateNotification(true, writtenSegments, false);
            if (CallRecordingScanner.hasAuthorizedFolder(this)) {
                callImportStatus = "正在检测刚结束的通话录音…";
                ambientVersion++;
                triggerPostCallScans();
            }
        }
    }

    private void record(boolean ambient) {
        PowerManager power = getSystemService(PowerManager.class);
        AudioManager audioManager = getSystemService(AudioManager.class);
        PowerManager.WakeLock wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "thought-todo:voice");
        Vad vad = null;
        BlockingQueue<float[]> segments = new ArrayBlockingQueue<>(ambient ? 16 : 6);
        AtomicReference<float[]> pendingPartial = new AtomicReference<>(null);
        FutureTask<Void> decoder = new FutureTask<>(() -> { decode(segments, pendingPartial, ambient); return null; });
        try {
            wake.acquire();
            vad = LocalSpeech.detector(getAssets());
            new Thread(decoder, "offline-asr").start();
            try {
                if (!ambient) {
                    captureOnce(vad, segments, pendingPartial, decoder, false, audioManager);
                } else {
                    if (startedAt == 0) startedAt = SystemClock.elapsedRealtime();
                    while (!stopping) {
                        try {
                            boolean enteredCall = captureOnce(vad, segments, pendingPartial, decoder, true, audioManager);
                            if (enteredCall && !stopping) {
                                vad.flush();
                                drain(vad, segments, decoder, true);
                                waitForCallEnd(audioManager);
                            }
                        } catch (IOException micInterrupted) {
                            if (stopping) break;
                            livePartialText = "";
                            vad.flush();
                            drain(vad, segments, decoder, true);
                            if (isSystemInCall(audioManager)) {
                                waitForCallEnd(audioManager);
                            } else {
                                ambientStatusText = "音频设备切换或暂被占用，正在自动恢复…";
                                for (int i = 0; i < 12 && !stopping; i++) {
                                    Thread.sleep(250);
                                }
                            }
                        }
                    }
                }
            } finally {
                finishing = true;
                try {
                    vad.flush();
                    drain(vad, segments, decoder, ambient);
                } finally {
                    enqueue(segments, END, decoder, ambient);
                    decoder.get();
                }
            }
        } catch (IOException | RuntimeException | ExecutionException | LinkageError problem) {
            error = ambient ? "常驻听写已中断，已转写的文字均保存在手机。" : "本机录音或转写中断。已完成的文字保留在手机。";
            android.util.Log.w("ThoughtTodoVoice", "Local capture failed", problem);
        } catch (InterruptedException problem) {
            Thread.currentThread().interrupt();
            error = "本机转写已结束。";
        } finally {
            releaseProjection();
            clearBtCommRoute(audioManager);
            if (vad != null) vad.release();
            if (wake.isHeld()) wake.release();
            new Handler(Looper.getMainLooper()).post(() -> {
                captureThread = null;
                active = false;
                finishing = false;
                ambientMode = false;
                inVoiceCall = false;
                internalAudioActive = false;
                activeRouteLabel = "";
                ambientStatusText = "";
                livePartialText = "";
                stopSelf();
            });
        }
    }

    @Override public void onDestroy() {
        stopping = true;
        releaseProjection();
        super.onDestroy();
    }
}
