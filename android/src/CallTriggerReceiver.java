package net.thoughttodo.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.telephony.TelephonyManager;

/**
 * Manifest receiver that wakes up automatically on cellular phone calls (RINGING / OFFHOOK / IDLE)
 * and device reboot, even if the app was completely closed and ambient microphone mode was OFF.
 */
public final class CallTriggerReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            if (CallRecordingScanner.hasAuthorizedFolder(context)) {
                CallTranscribeJobService.schedulePeriodic(context);
                CallWatchService.startIfEnabled(context);
            }
            return;
        }
        if (TelephonyManager.ACTION_PHONE_STATE_CHANGED.equals(action)) {
            if (!CallWatchService.isEnabled(context) || !CallRecordingScanner.hasAuthorizedFolder(context)) {
                return;
            }
            String state = intent.getStringExtra(TelephonyManager.EXTRA_STATE);
            if (TelephonyManager.EXTRA_STATE_OFFHOOK.equals(state)
                    || TelephonyManager.EXTRA_STATE_RINGING.equals(state)) {
                VoiceRecordingService.callImportStatus = "检测到电话通话中 · 挂断后将自动转写双端录音";
                VoiceRecordingService.ambientVersion++;
                CallWatchService.startIfEnabled(context);
            } else if (TelephonyManager.EXTRA_STATE_IDLE.equals(state)) {
                // Phone call just hung up: schedule immediate offline transcription + summary job!
                CallTranscribeJobService.scheduleImmediate(context, 2500L);
                CallWatchService.startIfEnabled(context);
            }
        }
    }
}
