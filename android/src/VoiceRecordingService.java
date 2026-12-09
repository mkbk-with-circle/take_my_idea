package net.thoughttodo.app;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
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
    private static final String PREF_AMBIENT_ON = "ambient_listening_on";
    private static final String CHANNEL = "voice_capture";
    private static final int NOTIFICATION = 76;
    private static final float[] END = new float[0];
    private static final int LIVE_MAX_SAMPLES = LocalSpeech.SAMPLE_RATE * 10;
    private static final int LIVE_MIN_SAMPLES = (int) (LocalSpeech.SAMPLE_RATE * 0.7f);
    private static final long LIVE_PARTIAL_INTERVAL_MS = 850L;

    static final AtomicBoolean IMPORTING_CALL = new AtomicBoolean(false);
    static volatile boolean active, finishing, ambientMode, inVoiceCall;
    static volatile long startedAt;
    static volatile int writtenSegments;
    static volatile long ambientVersion;
    static volatile String ambientStatusText = "";
    static volatile String callImportStatus = "";
    static volatile String livePartialText = "";
    static volatile String error;

    private volatile boolean stopping;
    private Thread captureThread;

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
                            if (noteText.length() > 12000) noteText = noteText.substring(0, 12000);
                            JSONObject body = new JSONObject()
                                    .put("request_id", "call-" + UUID.randomUUID().toString())
                                    .put("time_range", res.timeRange)
                                    .put("text", noteText);
                            Api.post(origin, "/api/notes/organize", token, body);
                            organized = true;
                        } catch (Exception ignored) {
                        }
                    }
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
                ambientMode = false;
                active = false;
                inVoiceCall = false;
                livePartialText = "";
                stopSelf();
            }
            return START_NOT_STICKY;
        }

        boolean wantAmbient = (intent != null && START_AMBIENT.equals(intent.getAction()))
                || (intent == null && prefs.getBoolean(PREF_AMBIENT_ON, false));

        if (captureThread != null) {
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
        startedAt = 0;
        writtenSegments = 0;
        livePartialText = "";
        ambientStatusText = wantAmbient ? "正在启动常驻听写…" : "";
        try {
            Notification notif = notification(wantAmbient, 0, false);
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIFICATION, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIFICATION, notif);
            }
            captureThread = new Thread(() -> record(wantAmbient), wantAmbient ? "ambient-voice" : "voice-recording");
            captureThread.start();
        } catch (RuntimeException problem) {
            error = "无法启动麦克风。请检查录音权限。";
            active = false;
            ambientMode = false;
            livePartialText = "";
            prefs.edit().putBoolean(PREF_AMBIENT_ON, false).apply();
            stopSelf();
            return START_NOT_STICKY;
        }
        return wantAmbient ? START_STICKY : START_NOT_STICKY;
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
            text = count > 0 ? "已实时记录 " + count + " 段 · 文字仅存本机" : "持续监听人声中 · 实时转写不存音频";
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
                            VoiceFiles.appendAmbientLine(this, text);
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
        AudioRecord microphone = new AudioRecord(MediaRecorder.AudioSource.MIC, LocalSpeech.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(minimum * 2, 8192));
        short[] pcm = new short[LocalSpeech.FRAME_SAMPLES];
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
            microphone.startRecording();
            if (startedAt == 0) startedAt = SystemClock.elapsedRealtime();
            if (ambient) {
                inVoiceCall = false;
                ambientStatusText = "持续监听中";
            }
            while (!stopping) {
                if (decoder.isDone()) decoder.get();
                long now = SystemClock.elapsedRealtime();
                if (ambient && now - lastCallCheckAt >= 900L) {
                    lastCallCheckAt = now;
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

                int count = microphone.read(pcm, filled, pcm.length - filled);
                if (count <= 0) throw new IOException("麦克风读取中断");
                filled += count;
                if (filled < pcm.length) continue;
                for (int i = 0; i < pcm.length; i++) frame[i] = pcm[i] / 32768.0f;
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
                                ambientStatusText = "麦克风暂被占用，等待自动恢复…";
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
            if (vad != null) vad.release();
            if (wake.isHeld()) wake.release();
            new Handler(Looper.getMainLooper()).post(() -> {
                captureThread = null;
                active = false;
                finishing = false;
                ambientMode = false;
                inVoiceCall = false;
                ambientStatusText = "";
                livePartialText = "";
                stopSelf();
            });
        }
    }

    @Override public void onDestroy() {
        stopping = true;
        super.onDestroy();
    }
}
