package dev.hypervh.mi;

import android.app.job.JobParameters;
import android.app.job.JobService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class VietHoaGuardJobService extends JobService {
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @Override
    public boolean onStartJob(JobParameters params) {
        if (!VietHoaGuard.isAutoKeepEnabled(this)) {
            VietHoaGuard.stopRuntime(this);
            return false;
        }
        final String reason = params.getJobId() == VietHoaGuard.WATCHDOG_NOW_JOB_ID
            ? "alarm_restore_job"
            : "periodic_watchdog";
        executor.execute(() -> {
            try {
                VietHoaGuard.syncRuntime(VietHoaGuardJobService.this, true);
                VietHoaGuard.restoreIfNeeded(VietHoaGuardJobService.this, reason, false);
            } finally {
                VietHoaGuard.scheduleAlarmWatchdog(VietHoaGuardJobService.this);
                jobFinished(params, false);
            }
        });
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }

    @Override
    public void onDestroy() {
        executor.shutdownNow();
        super.onDestroy();
    }
}
