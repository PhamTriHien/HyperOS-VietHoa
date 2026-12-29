package dev.hypervh.mi;

import android.app.job.JobParameters;
import android.app.job.JobService;

public final class VietHoaGuardJobService extends JobService {
    @Override
    public boolean onStartJob(JobParameters params) {
        if (!VietHoaGuard.isAutoKeepEnabled(this)) {
            VietHoaGuard.stopRuntime(this);
            return false;
        }
        final int jobId = params.getJobId();
        final String reason;
        if (jobId == VietHoaGuard.WATCHDOG_CONTENT_JOB_ID) {
            reason = "content_uri_trigger";
        } else if (jobId == VietHoaGuard.WATCHDOG_NOW_JOB_ID) {
            reason = "alarm_restore_job";
        } else {
            reason = "periodic_watchdog";
        }
        VietHoaGuard.sharedExecutor().execute(() -> {
            try {
                VietHoaGuard.syncRuntime(VietHoaGuardJobService.this, true);
                VietHoaGuard.restoreIfNeeded(VietHoaGuardJobService.this, reason, false);
            } finally {
                if (VietHoaGuard.isAutoKeepEnabled(VietHoaGuardJobService.this)) {
                    VietHoaGuard.scheduleContentTriggerJob(VietHoaGuardJobService.this);
                    VietHoaGuard.scheduleAlarmWatchdog(VietHoaGuardJobService.this);
                }
                try {
                    NativeThemeEngine.nativeTrimMemory();
                } catch (Throwable ignored) {
                }
                jobFinished(params, false);
            }
        });
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }
}
