package net.thoughttodo.app;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.Vad;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Streaming offline audio file decoder (MP3 / M4A / AAC / AMR / OGG / OPUS / WAV / FLAC)
 * using Android's hardware/system MediaExtractor + MediaCodec, resampling on the fly
 * to 16 kHz mono PCM and feeding Silero VAD + SenseVoice INT8.
 */
final class AudioFileTranscriber {
    interface ProgressListener {
        void onProgress(int percent, int segmentsCount);
    }

    static final class Result {
        final int segmentsCount;
        final String dayKey;
        final String timeRange;
        final String transcriptText;

        Result(int segmentsCount, String dayKey, String timeRange, String transcriptText) {
            this.segmentsCount = segmentsCount;
            this.dayKey = dayKey;
            this.timeRange = timeRange;
            this.transcriptText = transcriptText;
        }
    }

    private static final TimeZone BEIJING = TimeZone.getTimeZone("Asia/Shanghai");

    private AudioFileTranscriber() {}

    static int transcribeToAmbient(Context context, Uri uri, String sourceLabel,
                                   long fileLastModifiedMs, ProgressListener listener) throws IOException {
        return transcribeToAmbientDetailed(context, uri, sourceLabel, fileLastModifiedMs, listener).segmentsCount;
    }

    private static final class SpeechTask {
        final int seq;
        final long segWallMs;
        final float[] samples;

        SpeechTask(int seq, long segWallMs, float[] samples) {
            this.seq = seq;
            this.segWallMs = segWallMs;
            this.samples = samples;
        }
    }

    private static final SpeechTask POISON = new SpeechTask(-1, 0L, new float[0]);

    private static final class DecodedItem {
        final long segWallMs;
        final String text;

        DecodedItem(long segWallMs, String text) {
            this.segWallMs = segWallMs;
            this.text = text;
        }
    }

    static Result transcribeToAmbientDetailed(Context context, Uri uri, String sourceLabel,
                                              long fileLastModifiedMs, ProgressListener listener) throws IOException {
        ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(uri, "r");
        if (pfd == null) throw new IOException("无法打开音频文件");

        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        Vad vad = null;
        List<OfflineRecognizer> recognizers = new ArrayList<>();
        List<Thread> workers = new ArrayList<>();
        try {
            extractor.setDataSource(pfd.getFileDescriptor());
            int trackIndex = -1;
            MediaFormat inputFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    trackIndex = i;
                    inputFormat = fmt;
                    break;
                }
            }
            if (trackIndex < 0 || inputFormat == null) {
                throw new IOException("文件中未找到音频轨道");
            }
            extractor.selectTrack(trackIndex);

            String mime = inputFormat.getString(MediaFormat.KEY_MIME);
            long durationUs = inputFormat.containsKey(MediaFormat.KEY_DURATION)
                    ? inputFormat.getLong(MediaFormat.KEY_DURATION) : 0L;
            int srcRate = inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : LocalSpeech.SAMPLE_RATE;
            int channels = inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? Math.max(1, inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)) : 1;
            int pcmEncoding = AudioFormat.ENCODING_PCM_16BIT;

            long endWallMs = fileLastModifiedMs > 0 ? fileLastModifiedMs : System.currentTimeMillis();
            long startWallMs = durationUs > 0 ? Math.max(0, endWallMs - durationUs / 1000L) : endWallMs;

            vad = LocalSpeech.detector(context.getAssets());

            // Parallel ASR pool: overlap MediaCodec + VAD with multi-worker SenseVoice decoding
            int cores = Runtime.getRuntime().availableProcessors();
            int desiredWorkers = cores >= 6 ? 2 : 1;
            int threadsPerWorker = desiredWorkers == 2 ? Math.max(2, Math.min(3, cores / 2)) : Math.max(2, Math.min(4, cores));
            recognizers.add(LocalSpeech.recognizer(context.getAssets(), threadsPerWorker));
            if (desiredWorkers == 2) {
                try {
                    recognizers.add(LocalSpeech.recognizer(context.getAssets(), threadsPerWorker));
                } catch (Throwable oomOrErr) {
                    // Gracefully fall back to single recognizer with more threads if memory is tight
                    try { recognizers.get(0).release(); } catch (Exception ignored) {}
                    recognizers.clear();
                    recognizers.add(LocalSpeech.recognizer(context.getAssets(), Math.max(2, Math.min(4, cores))));
                }
            }

            final int workerCount = recognizers.size();
            final BlockingQueue<SpeechTask> queue = new ArrayBlockingQueue<>(Math.max(16, workerCount * 16));
            final TreeMap<Integer, DecodedItem> orderedResults = new TreeMap<>();
            final AtomicInteger decodedCount = new AtomicInteger(0);
            final AtomicReference<Throwable> workerError = new AtomicReference<>(null);
            final Object resultLock = new Object();

            for (int w = 0; w < workerCount; w++) {
                final OfflineRecognizer rec = recognizers.get(w);
                Thread t = new Thread(() -> {
                    try {
                        for (;;) {
                            SpeechTask task = queue.take();
                            if (task == POISON) return;
                            String text = LocalSpeech.decode(rec, task.samples);
                            if (!text.isEmpty()) {
                                synchronized (resultLock) {
                                    orderedResults.put(task.seq, new DecodedItem(task.segWallMs, text.trim()));
                                }
                                decodedCount.incrementAndGet();
                            }
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } catch (Throwable err) {
                        workerError.compareAndSet(null, err);
                    }
                }, "offline-asr-worker-" + w);
                t.start();
                workers.add(t);
            }

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(inputFormat, null, null, 0);
            codec.start();

            String durLabel = durationUs > 0 ? formatDuration(durationUs / 1_000_000L) : "";
            String header = "── " + sourceLabel + (durLabel.isEmpty() ? "" : "（" + durLabel + "）") + " ──";
            VoiceFiles.appendAmbientLineAt(context, startWallMs, header);
            String timeRange = formatTimeRange(startWallMs, endWallMs);

            Resampler resampler = new Resampler(srcRate, LocalSpeech.SAMPLE_RATE);
            float[] vadFrame = new float[LocalSpeech.FRAME_SAMPLES];
            int vadFilled = 0;
            long total16kSamples = 0L;
            int nextSeq = 0;
            int lastReportedPct = -1;

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;

            while (!outputDone) {
                Throwable err = workerError.get();
                if (err != null) {
                    throw new IOException("并行转写失败：" + err.getMessage(), err);
                }
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10_000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            int sampleSize = extractor.readSampleData(inBuf, 0);
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                long ptsUs = extractor.getSampleTime();
                                codec.queueInputBuffer(inIdx, 0, sampleSize, Math.max(0L, ptsUs), 0);
                                extractor.advance();
                            }
                        }
                    }
                }

                int outIdx = codec.dequeueOutputBuffer(info, 10_000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = codec.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        int newRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                        if (newRate > 0 && newRate != srcRate) {
                            srcRate = newRate;
                            resampler = new Resampler(srcRate, LocalSpeech.SAMPLE_RATE);
                        }
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = Math.max(1, outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    }
                } else if (outIdx >= 0) {
                    ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        outBuf.order(ByteOrder.LITTLE_ENDIAN);

                        float[] monoSrc = extractMonoFloats(outBuf, info.size, channels, pcmEncoding);
                        float[] resampled = resampler.process(monoSrc);

                        int idx = 0;
                        while (idx < resampled.length) {
                            int copy = Math.min(LocalSpeech.FRAME_SAMPLES - vadFilled, resampled.length - idx);
                            System.arraycopy(resampled, idx, vadFrame, vadFilled, copy);
                            vadFilled += copy;
                            idx += copy;
                            total16kSamples += copy;
                            if (vadFilled == LocalSpeech.FRAME_SAMPLES) {
                                vad.acceptWaveform(vadFrame);
                                vadFilled = 0;
                                nextSeq = enqueueVadSegments(vad, queue, startWallMs, total16kSamples, nextSeq);
                            }
                        }

                        if (listener != null && durationUs > 0) {
                            int pct = (int) Math.min(95, (info.presentationTimeUs * 95L) / durationUs);
                            if (pct >= lastReportedPct + 5) {
                                lastReportedPct = pct;
                                listener.onProgress(pct, decodedCount.get());
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                }
            }

            if (vadFilled > 0) {
                for (int i = vadFilled; i < LocalSpeech.FRAME_SAMPLES; i++) vadFrame[i] = 0f;
                vad.acceptWaveform(vadFrame);
            }
            vad.flush();
            nextSeq = enqueueVadSegments(vad, queue, startWallMs, total16kSamples, nextSeq);

            // Signal workers to finish remaining queued segments
            for (int w = 0; w < workers.size(); w++) {
                try {
                    queue.put(POISON);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            for (Thread t : workers) {
                try {
                    t.join();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            Throwable err = workerError.get();
            if (err != null) {
                throw new IOException("并行转写失败：" + err.getMessage(), err);
            }

            SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.ROOT);
            timeFmt.setTimeZone(BEIJING);
            StringBuilder collected = new StringBuilder();
            int writtenSegments = 0;
            for (DecodedItem item : orderedResults.values()) {
                VoiceFiles.appendAmbientLineAt(context, item.segWallMs, item.text);
                collected.append("[").append(timeFmt.format(new Date(item.segWallMs))).append("] ")
                        .append(item.text).append("\n");
                writtenSegments++;
            }

            if (writtenSegments == 0) {
                VoiceFiles.appendAmbientLineAt(context, endWallMs, "（该段通话录音未识别出有效人声）");
            }
            if (listener != null) listener.onProgress(100, writtenSegments);
            return new Result(writtenSegments, VoiceFiles.dayKeyFor(startWallMs), timeRange, collected.toString().trim());
        } finally {
            for (Thread t : workers) {
                if (t.isAlive()) t.interrupt();
            }
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) {}
                try { codec.release(); } catch (Exception ignored) {}
            }
            try { extractor.release(); } catch (Exception ignored) {}
            if (vad != null) vad.release();
            for (OfflineRecognizer rec : recognizers) {
                try { rec.release(); } catch (Exception ignored) {}
            }
            try { pfd.close(); } catch (IOException ignored) {}
        }
    }

    private static int enqueueVadSegments(Vad vad, BlockingQueue<SpeechTask> queue,
                                          long startWallMs, long current16kSamples, int nextSeq) throws IOException {
        while (!vad.empty()) {
            float[] samples = vad.front().getSamples();
            vad.pop();
            if (samples != null && samples.length > 0) {
                long segStartSamples = Math.max(0L, current16kSamples - samples.length);
                long segWallMs = startWallMs + (segStartSamples * 1000L) / LocalSpeech.SAMPLE_RATE;
                try {
                    queue.put(new SpeechTask(nextSeq++, segWallMs, samples));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("转写任务被中断", ie);
                }
            }
        }
        return nextSeq;
    }

    private static String formatTimeRange(long startMs, long endMs) {
        SimpleDateFormat dayFmt = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
        dayFmt.setTimeZone(BEIJING);
        SimpleDateFormat hmFmt = new SimpleDateFormat("HH:mm", Locale.ROOT);
        hmFmt.setTimeZone(BEIJING);
        String day = dayFmt.format(new Date(startMs));
        String s = hmFmt.format(new Date(startMs));
        String e = hmFmt.format(new Date(Math.max(startMs, endMs)));
        return s.equals(e) ? (day + " " + s) : (day + " " + s + "–" + e);
    }

    private static float[] extractMonoFloats(ByteBuffer buf, int byteCount, int channels, int encoding) {
        if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
            int totalFloats = byteCount / 4;
            int frames = totalFloats / channels;
            float[] mono = new float[frames];
            for (int f = 0; f < frames; f++) {
                float sum = 0f;
                for (int c = 0; c < channels; c++) {
                    sum += buf.getFloat();
                }
                mono[f] = Math.max(-1f, Math.min(1f, sum / channels));
            }
            return mono;
        }
        // Default: ENCODING_PCM_16BIT
        int totalShorts = byteCount / 2;
        int frames = totalShorts / channels;
        float[] mono = new float[frames];
        for (int f = 0; f < frames; f++) {
            int sum = 0;
            for (int c = 0; c < channels; c++) {
                sum += buf.getShort();
            }
            mono[f] = (sum / (float) channels) / 32768.0f;
        }
        return mono;
    }

    private static String formatDuration(long seconds) {
        if (seconds < 60) return seconds + "秒";
        long mins = seconds / 60;
        long secs = seconds % 60;
        return secs > 0 ? (mins + "分" + secs + "秒") : (mins + "分钟");
    }

    /** Streaming linear-interpolation resampler across chunk boundaries. */
    private static final class Resampler {
        private final double step;
        private final boolean passthrough;
        private double pos = 0.0;
        private float prevSample = 0f;
        private boolean hasPrev = false;

        Resampler(int srcRate, int dstRate) {
            this.passthrough = (srcRate == dstRate || srcRate <= 0);
            this.step = passthrough ? 1.0 : ((double) srcRate / (double) dstRate);
        }

        float[] process(float[] input) {
            if (passthrough || input.length == 0) return input;
            int maxOut = (int) Math.ceil((input.length + 2) / step) + 2;
            float[] temp = new float[maxOut];
            int outCount = 0;

            while (true) {
                double idx = pos;
                int i0;
                float s0, s1;
                if (hasPrev) {
                    // Virtual array of length input.length + 1 where index 0 is prevSample
                    int vi = (int) Math.floor(idx);
                    if (vi + 1 >= input.length + 1) break;
                    double frac = idx - vi;
                    s0 = (vi == 0) ? prevSample : input[vi - 1];
                    s1 = input[vi];
                    temp[outCount++] = (float) (s0 + (s1 - s0) * frac);
                } else {
                    i0 = (int) Math.floor(idx);
                    if (i0 + 1 >= input.length) break;
                    double frac = idx - i0;
                    s0 = input[i0];
                    s1 = input[i0 + 1];
                    temp[outCount++] = (float) (s0 + (s1 - s0) * frac);
                }
                pos += step;
            }

            int totalAvailable = input.length + (hasPrev ? 1 : 0);
            pos -= (totalAvailable - 1);
            if (pos < 0.0) pos = 0.0;
            prevSample = input[input.length - 1];
            hasPrev = true;

            if (outCount == temp.length) return temp;
            float[] out = new float[outCount];
            System.arraycopy(temp, 0, out, 0, outCount);
            return out;
        }
    }
}
