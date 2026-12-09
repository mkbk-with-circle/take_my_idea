package net.thoughttodo.app;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

/**
 * Background JobService triggered immediately upon phone call hangup (from CallTriggerReceiver)
 * and periodically every 15 minutes as a zero-drain safety net.
 * Uses zero microphone permissions so Android 14-16 allows it freely from background.
 */
public final class CallTranscribeJobService extends JobService {
    private static final int JOB_IMMEDIATE = 901;
    private static final int JOB_PERIODIC = 902;
    private volatile Thread worker;

    static void scheduleImmediate(Context context, long minLatencyMs) {
        if (!CallRecordingScanner.hasAuthorizedFolder(context)) return;
        JobScheduler js = context.getSystemService(JobScheduler.class);
        if (js == null) return;
        ComponentName comp = new ComponentName(context, CallTranscribeJobService.class);
        JobInfo job = new JobInfo.Builder(JOB_IMMEDIATE, comp)
                .setMinimumLatency(Math.max(500L, minLatencyMs))
                .setOverrideDeadline(Math.max(4000L, minLatencyMs + 8000L))
                .build();
        js.schedule(job);
    }

    static void schedulePeriodic(Context context) {
        if (!CallRecordingScanner.hasAuthorizedFolder(context)) return;
        JobScheduler js = context.getSystemService(JobScheduler.class);
        if (js == null) return;
        if (js.getPendingJob(JOB_PERIODIC) != null) return;
        ComponentName comp = new ComponentName(context, CallTranscribeJobService.class);
        JobInfo job = new JobInfo.Builder(JOB_PERIODIC, comp)
                .setPeriodic(15 * 60 * 1000L)
                .setPersisted(true)
                .build();
        try {
            js.schedule(job);
        } catch (Exception ignored) {
        }
    }

    @Override
    public boolean onStartJob(final JobParameters params) {
        if (!CallRecordingScanner.hasAuthorizedFolder(this)) {
            return false;
        }
        final Context appCtx = getApplicationContext();
        final boolean isImmediate = (params.getJobId() == JOB_IMMEDIATE);
        worker = new Thread(() -> {
            try {
                int got = VoiceRecordingService.scanAndTranscribeNewCalls(appCtx);
                if (got == 0 && isImmediate) {
                    // System recorder may still be finalizing file right after hangup; retry once after 5s
                    Thread.sleep(5000L);
                    VoiceRecordingService.scanAndTranscribeNewCalls(appCtx);
                }
            } catch (InterruptedException ignored) {
            } finally {
                jobFinished(params, false);
            }
        }, "call-job-transcribe");
        worker.start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        Thread t = worker;
        if (t != null) t.interrupt();
        return true;
    }
}
