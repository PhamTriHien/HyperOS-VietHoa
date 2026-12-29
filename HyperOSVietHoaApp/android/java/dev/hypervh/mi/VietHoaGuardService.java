package dev.hypervh.mi;

import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

public final class VietHoaGuardService extends Service {
    public static final String ACTION_START = "dev.hypervh.mi.action.GUARD_START";
    public static final String ACTION_CHECK_NOW = "dev.hypervh.mi.action.GUARD_CHECK_NOW";
    public static final String ACTION_FORCE_RESTORE = "dev.hypervh.mi.action.GUARD_FORCE_RESTORE";
    public static final String ACTION_STOP = "dev.hypervh.mi.action.GUARD_STOP";

    private static final long WAKE_LOCK_TIMEOUT_MS = 25_000L;

    private static volatile boolean running = false;
    private static volatile boolean foregroundRunning = false;

    public static boolean isRunning() {
        return running;
    }

    public static boolean isForegroundRunning() {
        return foregroundRunning;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        VietHoaGuard.ensureNotificationChannels(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (!ACTION_FORCE_RESTORE.equals(action) && !ACTION_CHECK_NOW.equals(action)) {
            VietHoaGuard.syncRuntime(this, true);
            finishTransient(startId);
            return START_NOT_STICKY;
        }
        if (!VietHoaGuard.isAutoKeepEnabled(this)) {
            VietHoaGuard.stopRuntime(this);
            finishTransient(startId);
            return START_NOT_STICKY;
        }

        running = true;
        try {
            startForegroundCompat();
            foregroundRunning = true;
        } catch (Throwable ignored) {
            foregroundRunning = false;
        }

        final int currentStartId = startId;
        final String reason = ACTION_FORCE_RESTORE.equals(action) ? "force_restore" : "check_now";
        final boolean ignoreBackoff = ACTION_FORCE_RESTORE.equals(action);
        VietHoaGuard.sharedExecutor().execute(() -> {
            PowerManager.WakeLock wakeLock = acquireShortWakeLock();
            try {
                VietHoaGuard.restoreIfNeeded(VietHoaGuardService.this, reason, ignoreBackoff);
            } finally {
                releaseQuietly(wakeLock);
                finishTransient(currentStartId);
            }
        });
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        foregroundRunning = false;
        super.onDestroy();
    }

    private void finishTransient(int startId) {
        running = false;
        foregroundRunning = false;
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {
        }
        stopSelf(startId);
    }

    private void startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                VietHoaGuard.NOTIF_ID_GUARD,
                VietHoaGuard.buildGuardNotification(this),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            );
        } else {
            startForeground(
                VietHoaGuard.NOTIF_ID_GUARD,
                VietHoaGuard.buildGuardNotification(this)
            );
        }
    }

    private PowerManager.WakeLock acquireShortWakeLock() {
        try {
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm == null) {
                return null;
            }
            PowerManager.WakeLock wl = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "dev.hypervh.mi:VietHoaGuard"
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
