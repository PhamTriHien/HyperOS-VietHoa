package dev.hypervh.mi;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class VietHoaGuardService extends Service {
    public static final String ACTION_START = "dev.hypervh.mi.action.GUARD_START";
    public static final String ACTION_CHECK_NOW = "dev.hypervh.mi.action.GUARD_CHECK_NOW";
    public static final String ACTION_FORCE_RESTORE = "dev.hypervh.mi.action.GUARD_FORCE_RESTORE";
    public static final String ACTION_STOP = "dev.hypervh.mi.action.GUARD_STOP";

    private static final String ACTION_CHECK_TIME_UP = "miui.intent.action.CHECK_TIME_UP";
    private static final String ACTION_THEME_CHANGED = "miui.intent.action.ACTION_THEME_CHANGED";
    private static final long WAKE_LOCK_TIMEOUT_MS = 25_000L;

    private static volatile boolean running = false;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock receiverWakeLock;
    private Runnable pendingCheckTask;
    private boolean receiverRegistered = false;

    public static boolean isRunning() {
        return running;
    }

    private final LocalAdbManager.Listener adbObserver = state -> {
        if (state == LocalAdbManager.State.READY_TLS || state == LocalAdbManager.State.READY_TCP) {
            if (!VietHoaGuard.isWithinApplyGraceWindow(VietHoaGuardService.this)) {
                scheduleCoalescedCheck("adb_connected", 3_000L, true);
            }
        }
    };

    private final BroadcastReceiver systemReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) {
                return;
            }
            String action = intent.getAction();
            if (ACTION_CHECK_TIME_UP.equals(action)) {
                if (isOrderedBroadcast()) {
                    abortBroadcast();
                }
                if (!VietHoaGuard.isWithinApplyGraceWindow(VietHoaGuardService.this)) {
                    holdWakeLockBriefly();
                    scheduleCoalescedCheck("check_time_up_early", 8_000L, true);
                    scheduleFollowUpCheck("check_time_up_late", 22_000L, true);
                }
                return;
            }
            if (VietHoaGuard.isWithinApplyGraceWindow(VietHoaGuardService.this)) {
                return;
            }
            if (ACTION_THEME_CHANGED.equals(action)) {
                scheduleCoalescedCheck("theme_changed", 4_000L, false);
            } else if (Intent.ACTION_LOCALE_CHANGED.equals(action)) {
                scheduleCoalescedCheck("locale_changed", 4_000L, false);
            } else if (Intent.ACTION_CONFIGURATION_CHANGED.equals(action)) {
                scheduleCoalescedCheck("config_changed", 5_000L, false);
            } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                boolean urgent = VietHoaGuard.isPendingOnUnlock(VietHoaGuardService.this);
                scheduleCoalescedCheck("user_present", urgent ? 1_000L : 2_000L, urgent);
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                if (VietHoaGuard.isPendingOnUnlock(VietHoaGuardService.this)) {
                    scheduleCoalescedCheck("screen_on_pending", 2_000L, false);
                }
            }
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        VietHoaGuard.ensureNotificationChannels(this);
        registerWatchReceiver();
        LocalAdbManager.getInstance().addObserver(adbObserver);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action) || !VietHoaGuard.isAutoKeepEnabled(this)) {
            running = false;
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        startForegroundCompat();
        running = true;
        VietHoaGuard.scheduleWatchdogJob(this);

        if (ACTION_FORCE_RESTORE.equals(action)) {
            scheduleCoalescedCheck("force_restore", 0L, true);
        } else if (ACTION_CHECK_NOW.equals(action)) {
            scheduleCoalescedCheck("check_now", 1_000L, false);
        } else if (!VietHoaGuard.isWithinApplyGraceWindow(this)) {
            scheduleCoalescedCheck("service_start", 3_000L, false);
        }
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (VietHoaGuard.isAutoKeepEnabled(this)) {
            VietHoaGuard.scheduleWatchdogJob(this);
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running = false;
        mainHandler.removeCallbacksAndMessages(null);
        LocalAdbManager.getInstance().removeObserver(adbObserver);
        unregisterWatchReceiver();
        releaseQuietly(receiverWakeLock);
        receiverWakeLock = null;
        executor.shutdownNow();
        super.onDestroy();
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

    private void registerWatchReceiver() {
        if (receiverRegistered) {
            return;
        }
        IntentFilter filter = new IntentFilter();
        filter.setPriority(1000);
        filter.addAction(ACTION_CHECK_TIME_UP);
        filter.addAction(ACTION_THEME_CHANGED);
        filter.addAction(Intent.ACTION_CONFIGURATION_CHANGED);
        filter.addAction(Intent.ACTION_LOCALE_CHANGED);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(systemReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiverLegacy(filter);
        }
        receiverRegistered = true;
    }

    private void registerReceiverLegacy(IntentFilter filter) {
        registerReceiver(systemReceiver, filter);
    }

    private void unregisterWatchReceiver() {
        if (!receiverRegistered) {
            return;
        }
        receiverRegistered = false;
        try {
            unregisterReceiver(systemReceiver);
        } catch (Throwable ignored) {
        }
    }

    private void scheduleCoalescedCheck(String reason, long delayMs, boolean ignoreFailureBackoff) {
        if (pendingCheckTask != null) {
            mainHandler.removeCallbacks(pendingCheckTask);
        }
        Runnable task = () -> runCheckAsync(reason, ignoreFailureBackoff);
        pendingCheckTask = task;
        if (delayMs <= 0L) {
            mainHandler.post(task);
        } else {
            mainHandler.postDelayed(task, delayMs);
        }
    }

    private void scheduleFollowUpCheck(String reason, long delayMs, boolean ignoreFailureBackoff) {
        mainHandler.postDelayed(() -> runCheckAsync(reason, ignoreFailureBackoff), delayMs);
    }

    private void runCheckAsync(String reason, boolean ignoreFailureBackoff) {
        if (VietHoaGuard.isWithinApplyGraceWindow(this)) {
            return;
        }
        executor.execute(() -> {
            PowerManager.WakeLock wakeLock = acquireShortWakeLock();
            try {
                if (!VietHoaGuard.isAutoKeepEnabled(VietHoaGuardService.this)) {
                    stopSelf();
                    return;
                }
                VietHoaGuard.restoreIfNeeded(VietHoaGuardService.this, reason, ignoreFailureBackoff);
            } finally {
                releaseQuietly(wakeLock);
            }
        });
    }

    private void holdWakeLockBriefly() {
        try {
            if (receiverWakeLock == null) {
                PowerManager pm = getSystemService(PowerManager.class);
                if (pm == null) {
                    return;
                }
                receiverWakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "dev.hypervh.mi:VietHoaGuardEvent"
                );
                receiverWakeLock.setReferenceCounted(false);
            }
            receiverWakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
        } catch (Throwable ignored) {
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
