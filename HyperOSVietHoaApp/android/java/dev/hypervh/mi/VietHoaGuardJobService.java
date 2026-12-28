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
            VietHoaGuard.cancelWatchdogJob(this);
            return false;
        }
        executor.execute(() -> {
            try {
                VietHoaGuard.startServiceSafely(this, VietHoaGuardService.ACTION_START);
                VietHoaGuard.restoreIfNeeded(this, "periodic_watchdog", false);
            } finally {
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
