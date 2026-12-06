package net.thoughttodo.app;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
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
    private static final String CHANNEL = "voice_capture";
    private static final int NOTIFICATION = 76;
    private static final float[] END = new float[0];
    static volatile boolean active, finishing;
    static volatile long startedAt;
    static volatile int writtenSegments;
    static volatile String error;
    private volatile boolean stopping;
    private Thread captureThread;

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            finishing = true;
            stopping = true;
            if (captureThread == null) stopSelf();
            return START_NOT_STICKY;
        }
        if (captureThread != null) return START_NOT_STICKY;

        error = null;
        active = true;
        finishing = false;
        startedAt = 0;
        writtenSegments = 0;
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIFICATION, notification());
            }
            captureThread = new Thread(this::record, "voice-recording");
            captureThread.start();
        } catch (RuntimeException problem) {
            error = "无法启动麦克风。请检查录音权限。";
            active = false;
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private Notification notification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "本机语音转写", NotificationManager.IMPORTANCE_LOW));
        Intent screen = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent open = PendingIntent.getActivity(this, 0, screen, PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, VoiceRecordingService.class).setAction(STOP);
        PendingIntent end = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("随手待办正在本机转写")
                .setContentText("音频不保存，完成后可编辑文字")
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "结束录音", end).build())
                .setOngoing(true)
                .build();
    }

    private void decode(BlockingQueue<float[]> segments) throws InterruptedException, IOException {
        OfflineRecognizer recognizer = LocalSpeech.recognizer(getAssets());
        try {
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
        } finally {
            recognizer.release();
        }
    }

    private static void enqueue(BlockingQueue<float[]> segments, float[] samples, FutureTask<Void> decoder)
            throws InterruptedException, ExecutionException {
        while (!decoder.isDone()) {
            if (segments.offer(samples, 200, TimeUnit.MILLISECONDS)) return;
        }
        decoder.get();
    }

    private static void drain(Vad vad, BlockingQueue<float[]> segments, FutureTask<Void> decoder)
            throws InterruptedException, ExecutionException {
        while (!vad.empty()) {
            float[] samples = vad.front().getSamples();
            vad.pop();
            if (samples.length > 0) enqueue(segments, samples, decoder);
        }
    }

    @SuppressLint("MissingPermission")
    private void capture(Vad vad, BlockingQueue<float[]> segments, FutureTask<Void> decoder)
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
            startedAt = SystemClock.elapsedRealtime();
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
                        throw new IOException("本机转写速度跟不上录音");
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

    private void record() {
        PowerManager power = getSystemService(PowerManager.class);
        PowerManager.WakeLock wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "thought-todo:voice");
        Vad vad = null;
        BlockingQueue<float[]> segments = new ArrayBlockingQueue<>(6);
        FutureTask<Void> decoder = new FutureTask<>(() -> { decode(segments); return null; });
        try {
            wake.acquire();
            vad = LocalSpeech.detector(getAssets());
            new Thread(decoder, "offline-asr").start();
            try {
                capture(vad, segments, decoder);
            } finally {
                finishing = true;
                try {
                    vad.flush();
                    drain(vad, segments, decoder);
                } finally {
                    enqueue(segments, END, decoder);
                    decoder.get();
                }
            }
        } catch (IOException | RuntimeException | ExecutionException | LinkageError problem) {
            error = "本机录音或转写中断。已完成的文字保留在手机。";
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
                stopSelf();
            });
        }
    }

    @Override public void onDestroy() {
        stopping = true;
        super.onDestroy();
    }
}
