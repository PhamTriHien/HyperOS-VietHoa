package dev.hypervh.mi;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class VietHoaGuardReceiver extends BroadcastReceiver {
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null || intent.getAction() == null) {
            return;
        }
        Context appCtx = context.getApplicationContext();
        if (!VietHoaGuard.isUserUnlocked(appCtx)) {
            return;
        }
        if (!VietHoaGuard.isAutoKeepEnabled(appCtx)) {
            return;
        }
        String action = intent.getAction();
        VietHoaGuard.scheduleWatchdogJob(appCtx);
        VietHoaGuard.startServiceSafely(appCtx, VietHoaGuardService.ACTION_START);

        boolean shouldCheckImmediately = Intent.ACTION_BOOT_COMPLETED.equals(action)
            || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
            || Intent.ACTION_LOCALE_CHANGED.equals(action);
        if (!shouldCheckImmediately) {
            return;
        }

        PendingResult pending = goAsync();
        boolean ignoreCooldown = Intent.ACTION_LOCALE_CHANGED.equals(action);
        EXECUTOR.execute(() -> {
            try {
                VietHoaGuard.restoreIfNeeded(appCtx, action, ignoreCooldown);
            } finally {
                pending.finish();
            }
        });
    }
}
