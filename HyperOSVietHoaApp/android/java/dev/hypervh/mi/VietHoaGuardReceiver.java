package dev.hypervh.mi;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import java.util.concurrent.atomic.AtomicBoolean;

public final class VietHoaGuardReceiver extends BroadcastReceiver {
    private static final long RECEIVER_FINISH_TIMEOUT_MS = 7_500L;
    private static final long WAKE_LOCK_TIMEOUT_MS = 25_000L;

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
            VietHoaGuard.stopRuntime(appCtx);
            return;
        }
        String action = intent.getAction();
        VietHoaGuard.syncRuntime(appCtx, true);

        boolean isAlarmTick = VietHoaGuard.ACTION_ALARM_TICK.equals(action);
        boolean shouldCheckImmediately = isAlarmTick
            || Intent.ACTION_BOOT_COMPLETED.equals(action)
            || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
            || Intent.ACTION_LOCALE_CHANGED.equals(action);
        if (!shouldCheckImmediately) {
            return;
        }

        final PowerManager.WakeLock wakeLock = acquireShortWakeLock(appCtx);
        final PendingResult pending = goAsync();
        final AtomicBoolean finished = new AtomicBoolean(false);
        final Runnable finishOnce = () -> {
            if (finished.compareAndSet(false, true)) {
                try {
                    pending.finish();
                } catch (Throwable ignored) {
                }
            }
        };
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        mainHandler.postDelayed(finishOnce, RECEIVER_FINISH_TIMEOUT_MS);

        final boolean ignoreCooldown = Intent.ACTION_LOCALE_CHANGED.equals(action);
        VietHoaGuard.sharedExecutor().execute(() -> {
            try {
                if (isAlarmTick) {
                    VietHoaGuard.LiveStatus pre = VietHoaGuard.inspectLiveState(appCtx, false);
                    if (pre.needsThemeRestore() || pre.needsLocaleRestore()) {
                        VietHoaGuard.scheduleImmediateRestoreJob(appCtx);
                        VietHoaGuard.restoreIfNeeded(appCtx, "alarm_watchdog", false);
                    } else {
                        boolean changed = NativeThemeEngine.nativeGuardMarkHealthy(
                            VietHoaGuard.getGuardStateDir(appCtx).getAbsolutePath()
                        );
                        VietHoaGuard.dismissAlertNotification(appCtx);
                        if (changed) {
                            VietHoaGuard.notifyStateChanged(appCtx);
                        }
                    }
                } else {
                    VietHoaGuard.restoreIfNeeded(appCtx, action, ignoreCooldown);
                }
            } finally {
                try {
                    VietHoaGuard.scheduleContentTriggerJob(appCtx);
                    VietHoaGuard.scheduleAlarmWatchdog(appCtx);
                    NativeThemeEngine.nativeTrimMemory();
                } catch (Throwable ignored) {
                }
                releaseQuietly(wakeLock);
                mainHandler.removeCallbacks(finishOnce);
                finishOnce.run();
            }
        });
    }

    private static PowerManager.WakeLock acquireShortWakeLock(Context ctx) {
        try {
            PowerManager pm = ctx.getSystemService(PowerManager.class);
            if (pm == null) {
                return null;
            }
            PowerManager.WakeLock wl = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "dev.hypervh.mi:VietHoaGuardAlarm"
            );
            wl.setReferenceCounted(false);
            wl.acquire(WAKE_LOCK_TIMEOUT_MS);
            return wl;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void releaseQuietly(PowerManager.WakeLock wakeLock) {
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (Throwable ignored) {
            }
        }
    }
}
