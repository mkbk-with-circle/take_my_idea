package net.thoughttodo.app;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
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

import java.io.BufferedWriter;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

public final class VoiceRecordingService extends Service {
    static final String STOP = "net.thoughttodo.app.STOP_VOICE";
    static final String START_AMBIENT = "net.thoughttodo.app.START_AMBIENT";
    private static final String PREF_AMBIENT_ON = "ambient_listening_on";
    private static final String CHANNEL = "voice_capture";
    private static final int NOTIFICATION = 76;
    private static final float[] END = new float[0];

    static volatile boolean active, finishing, ambientMode;
    static volatile long startedAt;
    static volatile int writtenSegments;
    static volatile long ambientVersion;
    static volatile String ambientStatusText = "";
    static volatile String error;

    private volatile boolean stopping;
    private Thread captureThread;

    @Override public IBinder onBind(Intent intent) {
        return null;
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
        startedAt = 0;
        writtenSegments = 0;
        ambientStatusText = wantAmbient ? "正在启动常驻听写…" : "";
        try {
            Notification notif = notification(wantAmbient, 0);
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
            prefs.edit().putBoolean(PREF_AMBIENT_ON, false).apply();
            stopSelf();
            return START_NOT_STICKY;
        }
        return wantAmbient ? START_STICKY : START_NOT_STICKY;
    }

    private Notification notification(boolean ambient, int count) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "本机语音转写", NotificationManager.IMPORTANCE_LOW));
        Intent screen = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (ambient) screen.putExtra("open_tab", 1);
        PendingIntent open = PendingIntent.getActivity(this, ambient ? 2 : 0, screen, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent stop = new Intent(this, VoiceRecordingService.class).setAction(STOP);
        PendingIntent end = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE);
        String title = ambient ? "随手待办 · 常驻听写开启中" : "随手待办正在本机转写";
        String text = ambient
                ? (count > 0 ? "已实时记录 " + count + " 段 · 文字仅存本机" : "持续监听人声中 · 音频不保存")
                : "音频不保存，完成后可编辑文字";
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

    private void updateNotification(boolean ambient, int count) {
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) manager.notify(NOTIFICATION, notification(ambient, count));
        } catch (RuntimeException ignored) {
        }
    }

    private void decode(BlockingQueue<float[]> segments, boolean ambient) throws InterruptedException, IOException {
        OfflineRecognizer recognizer = LocalSpeech.recognizer(getAssets());
        try {
            if (ambient) {
                for (;;) {
                    float[] samples = segments.take();
                    if (samples == END) return;
                    String text = LocalSpeech.decode(recognizer, samples);
                    if (!text.isEmpty()) {
                        VoiceFiles.appendAmbientLine(this, text);
                        writtenSegments++;
                        ambientVersion++;
                        updateNotification(true, writtenSegments);
                    }
                }
            } else {
                try (BufferedWriter writer = VoiceFiles.newTranscript(this)) {
                    for (;;) {
                        float[] samples = segments.take();
                        if (samples == END) return;
                        String text = LocalSpeech.decode(recognizer, samples);
                        if (!text.isEmpty()) {
                            if (writtenSegments > 0) writer.newLine();
                            writer.write(text);
                            writer.flush();
                            writtenSegments++;
                        }
                    }
                }
            }
        } finally {
            recognizer.release();
        }
    }

    private static void enqueue(BlockingQueue<float[]> segments, float[] samples, FutureTask<Void> decoder, boolean ambient)
            throws InterruptedException, ExecutionException {
        while (!decoder.isDone()) {
            if (segments.offer(samples, 200, TimeUnit.MILLISECONDS)) return;
            if (ambient && samples != END) return; // Never crash long-running ambient mode on temporary backlog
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

    @SuppressLint("MissingPermission")
    private void captureOnce(Vad vad, BlockingQueue<float[]> segments, FutureTask<Void> decoder, boolean ambient)
            throws IOException, InterruptedException, ExecutionException {
        int minimum = AudioRecord.getMinBufferSize(LocalSpeech.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new IOException("麦克风不支持 16 kHz");
        AudioRecord microphone = new AudioRecord(MediaRecorder.AudioSource.MIC, LocalSpeech.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(minimum * 2, 8192));
        short[] pcm = new short[LocalSpeech.FRAME_SAMPLES];
        float[] frame = new float[LocalSpeech.FRAME_SAMPLES];
        int filled = 0;
        try {
            if (microphone.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("麦克风初始化失败");
            if (stopping) return;
            microphone.startRecording();
            if (startedAt == 0) startedAt = SystemClock.elapsedRealtime();
            if (ambient) ambientStatusText = "持续监听中";
            while (!stopping) {
                if (decoder.isDone()) decoder.get();
                int count = microphone.read(pcm, filled, pcm.length - filled);
                if (count <= 0) throw new IOException("麦克风读取中断");
                filled += count;
                if (filled < pcm.length) continue;
                for (int i = 0; i < pcm.length; i++) frame[i] = pcm[i] / 32768.0f;
                vad.acceptWaveform(frame);
                while (!vad.empty()) {
                    float[] samples = vad.front().getSamples();
                    if (samples.length > 0 && !segments.offer(samples, 200, TimeUnit.MILLISECONDS)) {
                        if (!ambient) throw new IOException("本机转写速度跟不上录音");
                    }
                    vad.pop();
                }
                filled = 0;
            }
        } finally {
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

    private void record(boolean ambient) {
        PowerManager power = getSystemService(PowerManager.class);
        PowerManager.WakeLock wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "thought-todo:voice");
        Vad vad = null;
        BlockingQueue<float[]> segments = new ArrayBlockingQueue<>(ambient ? 16 : 6);
        FutureTask<Void> decoder = new FutureTask<>(() -> { decode(segments, ambient); return null; });
        try {
            wake.acquire();
            vad = LocalSpeech.detector(getAssets());
            new Thread(decoder, "offline-asr").start();
            try {
                if (!ambient) {
                    captureOnce(vad, segments, decoder, false);
                } else {
                    while (!stopping) {
                        try {
                            captureOnce(vad, segments, decoder, true);
                        } catch (IOException micInterrupted) {
                            if (stopping) break;
                            // Phone call or another app preempted the microphone; pause & retry automatically.
                            ambientStatusText = "麦克风暂被占用，等待自动恢复…";
                            vad.flush();
                            drain(vad, segments, decoder, true);
                            for (int i = 0; i < 12 && !stopping; i++) {
                                Thread.sleep(250);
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
                ambientStatusText = "";
                stopSelf();
            });
        }
    }

    @Override public void onDestroy() {
        stopping = true;
        super.onDestroy();
    }
}
