package dev.hypervh.mi;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.res.AssetFileDescriptor;
import android.content.res.Resources;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.LocaleList;
import android.os.UserManager;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

public final class VietHoaGuard {
    public static final String ASSET_MTZ_NAME = "HyperOS_Stock_Full_VH.mtz";
    public static final String APP_PREFS = "hypervh_app_prefs";
    public static final String KEY_ASSET_VERSION_CODE = "mtz_asset_version_code";
    public static final String KEY_LAST_THEME_ID = "last_installed_theme_id";
    public static final String KEY_ORIGINAL_LOCALE = "original_device_locale";

    private static final String KEY_AUTO_KEEP_ENABLED = "auto_keep_viethoa_enabled";
    private static final String KEY_LAST_APPLY_TRIGGER_MS = "last_apply_trigger_ms";
    private static final String KEY_LAST_AUTO_RESTORE_MS = "last_auto_restore_ms";
    private static final String KEY_CONSECUTIVE_FAILURES = "auto_restore_fail_count";
    private static final String KEY_PENDING_ON_UNLOCK = "auto_restore_pending_unlock";

    public static final String ACTION_STATE_CHANGED = "dev.hypervh.mi.action.GUARD_STATE_CHANGED";
    public static final String CHANNEL_GUARD = "viethoa_guard_status";
    public static final String CHANNEL_ALERT = "viethoa_guard_alert";
    public static final int NOTIF_ID_GUARD = 4201;
    public static final int NOTIF_ID_ALERT = 4202;
    public static final int WATCHDOG_JOB_ID = 4210;

    private static final long WATCHDOG_INTERVAL_MS = 15L * 60L * 1000L;
    private static final long APPLY_GRACE_WINDOW_MS = 60_000L;
    private static final long ADB_POLL_TIMEOUT_MS = 15_000L;
    private static final long DIRECT_POLL_TIMEOUT_MS = 12_000L;
    private static final long POLL_STEP_MS = 1_500L;

    private static final String THEME_RUNTIME_DIR = "/data/system/theme";
    private static final String[] CORE_THEME_PROBES = {
        "com.android.settings",
        "com.android.systemui",
        "framework-res",
        "framework-miui-res",
        "com.miui.home"
    };
    private static final String[] CRITICAL_THEME_PROBES = {
        "com.android.settings",
        "com.android.systemui",
        "framework-res"
    };
    private static final String[] THEME_DIR_MARKERS = {
        "rights",
        "fonts",
        "compatibility-v12",
        "ai_icon"
    };
    private static final String VIETNAMESE_CHARS =
        "ăâđêôơưĂÂĐÊÔƠƯáàảãạắằẳẵặấầẩẫậéèẻẽẹếềểễệíìỉĩịóòỏõọốồổỗộớờởỡợúùủũụứừửữựýỳỷỹỵ";

    private static final AtomicBoolean RESTORING = new AtomicBoolean(false);

    public enum OverlayState {
        ACTIVE,
        LOST,
        UNKNOWN
    }

    public enum RestoreOutcome {
        SKIPPED_DISABLED,
        SKIPPED_NO_THEME,
        SKIPPED_BUSY,
        SKIPPED_COOLDOWN,
        ALREADY_ACTIVE,
        RESTORED,
        PARTIAL_LOCALE_PENDING,
        DEFERRED_LOCKED,
        NEEDS_USER_TAP
    }

    public static final class LiveStatus {
        public final OverlayState overlayState;
        public final boolean localeVietnamese;
        public final String currentLocaleTag;
        public final String targetThemeId;
        public final boolean autoKeepEnabled;
        public final long lastAutoRestoreMs;

        public LiveStatus(
            OverlayState overlayState,
            boolean localeVietnamese,
            String currentLocaleTag,
            String targetThemeId,
            boolean autoKeepEnabled,
            long lastAutoRestoreMs
        ) {
            this.overlayState = overlayState;
            this.localeVietnamese = localeVietnamese;
            this.currentLocaleTag = currentLocaleTag;
            this.targetThemeId = targetThemeId;
            this.autoKeepEnabled = autoKeepEnabled;
            this.lastAutoRestoreMs = lastAutoRestoreMs;
        }

        public boolean hasInstalledTheme() {
            return ThemeBridge.isSafeThemeId(targetThemeId);
        }

        public boolean needsThemeRestore() {
            return overlayState == OverlayState.LOST;
        }

        public boolean needsLocaleRestore() {
            return !localeVietnamese;
        }

        public boolean needsAnyRestore() {
            return needsThemeRestore() || needsLocaleRestore();
        }

        public boolean isHealthy() {
            return overlayState == OverlayState.ACTIVE && localeVietnamese;
        }
    }

    private VietHoaGuard() {}

    public static boolean isUserUnlocked(Context ctx) {
        try {
            UserManager um = ctx.getSystemService(UserManager.class);
            return um == null || um.isUserUnlocked();
        } catch (Throwable ignored) {
            return true;
        }
    }

    public static File getBaseDataDir(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        File extBase = appCtx.getExternalFilesDir(null);
        return extBase != null ? extBase : appCtx.getFilesDir();
    }

    public static File getBundledMtzFile(Context ctx) {
        return new File(getBaseDataDir(ctx), ASSET_MTZ_NAME);
    }

    public static File getStagingDir(Context ctx) {
        return new File(getBaseDataDir(ctx), "staging");
    }

    public static File ensureBundledMtzExtracted(Context ctx) throws Exception {
        Context appCtx = ctx.getApplicationContext();
        File mtzFile = getBundledMtzFile(appCtx);
        File parent = mtzFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IllegalStateException("Không tạo được thư mục dữ liệu");
        }
        SharedPreferences prefs = appCtx.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE);
        long verCode = currentVersionCode(appCtx);
        long storedVer = prefs.getLong(KEY_ASSET_VERSION_CODE, -1L);
        long assetLen = getBundledAssetLength(appCtx);
        boolean canReuse = mtzFile.isFile()
            && mtzFile.length() > 0
            && storedVer == verCode
            && (assetLen < 0 || mtzFile.length() == assetLen);
        if (!canReuse) {
            long expectedSize;
            try (InputStream assetIn = appCtx.getAssets().open(ASSET_MTZ_NAME);
                 OutputStream out = new FileOutputStream(mtzFile)) {
                byte[] buf = new byte[65536];
                long total = 0;
                int n;
                while ((n = assetIn.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    total += n;
                }
                expectedSize = total;
            }
            if (mtzFile.length() != expectedSize) {
                throw new IllegalStateException("Dữ liệu gói giao diện không khớp kích thước");
            }
            prefs.edit().putLong(KEY_ASSET_VERSION_CODE, verCode).apply();
        }
        return mtzFile;
    }

    private static long currentVersionCode(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return pi.getLongVersionCode();
            }
            return legacyVersionCode(pi);
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    @SuppressWarnings("deprecation")
    private static long legacyVersionCode(PackageInfo pi) {
        return pi.versionCode;
    }

    private static long getBundledAssetLength(Context ctx) {
        try (AssetFileDescriptor afd = ctx.getAssets().openFd(ASSET_MTZ_NAME)) {
            return afd.getLength();
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE);
    }

    public static String getLastInstalledThemeId(Context ctx) {
        if (!isUserUnlocked(ctx)) {
            return "";
        }
        return prefs(ctx).getString(KEY_LAST_THEME_ID, "").trim();
    }

    public static String resolveTargetThemeId(Context ctx) {
        String stored = getLastInstalledThemeId(ctx);
        if (ThemeBridge.isSafeThemeId(stored)) {
            return stored;
        }
        try {
            File mtz = getBundledMtzFile(ctx);
            if (mtz.isFile() && mtz.length() > 0) {
                String json = NativeThemeEngine.nativeInspectMtz(mtz.getAbsolutePath());
                JSONObject obj = new JSONObject(json);
                if (obj.optBoolean("ok", false)) {
                    String id = obj.optString("theme_id", "").trim();
                    if (ThemeBridge.isSafeThemeId(id)) {
                        return id;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    public static boolean isAutoKeepEnabled(Context ctx) {
        if (!isUserUnlocked(ctx)) {
            return false;
        }
        SharedPreferences sp = prefs(ctx);
        String themeId = sp.getString(KEY_LAST_THEME_ID, "").trim();
        if (!ThemeBridge.isSafeThemeId(themeId)) {
            return false;
        }
        return sp.getBoolean(KEY_AUTO_KEEP_ENABLED, true);
    }

    public static void setAutoKeepEnabled(Context ctx, boolean enabled) {
        if (!isUserUnlocked(ctx)) {
            return;
        }
        SharedPreferences.Editor ed = prefs(ctx).edit().putBoolean(KEY_AUTO_KEEP_ENABLED, enabled);
        if (!enabled) {
            ed.putBoolean(KEY_PENDING_ON_UNLOCK, false);
            ed.putInt(KEY_CONSECUTIVE_FAILURES, 0);
        }
        ed.apply();
        syncRuntime(ctx);
        notifyStateChanged(ctx);
    }

    public static void onThemeInstalled(Context ctx, String themeId) {
        if (!isUserUnlocked(ctx) || !ThemeBridge.isSafeThemeId(themeId)) {
            return;
        }
        long now = System.currentTimeMillis();
        prefs(ctx).edit()
            .putString(KEY_LAST_THEME_ID, themeId.trim())
            .putBoolean(KEY_AUTO_KEEP_ENABLED, true)
            .putLong(KEY_LAST_APPLY_TRIGGER_MS, now)
            .putInt(KEY_CONSECUTIVE_FAILURES, 0)
            .putBoolean(KEY_PENDING_ON_UNLOCK, false)
            .apply();
        dismissAlertNotification(ctx);
        syncRuntime(ctx);
        notifyStateChanged(ctx);
    }

    public static void onStockReset(Context ctx) {
        if (!isUserUnlocked(ctx)) {
            return;
        }
        prefs(ctx).edit()
            .remove(KEY_LAST_THEME_ID)
            .putBoolean(KEY_AUTO_KEEP_ENABLED, false)
            .putInt(KEY_CONSECUTIVE_FAILURES, 0)
            .putBoolean(KEY_PENDING_ON_UNLOCK, false)
            .remove(KEY_LAST_AUTO_RESTORE_MS)
            .apply();
        dismissAlertNotification(ctx);
        stopRuntime(ctx);
        notifyStateChanged(ctx);
    }

    public static void recordApplyTriggered(Context ctx) {
        if (!isUserUnlocked(ctx)) {
            return;
        }
        prefs(ctx).edit().putLong(KEY_LAST_APPLY_TRIGGER_MS, System.currentTimeMillis()).apply();
    }

    public static boolean isWithinApplyGraceWindow(Context ctx) {
        if (!isUserUnlocked(ctx)) {
            return false;
        }
        long lastTrigger = prefs(ctx).getLong(KEY_LAST_APPLY_TRIGGER_MS, 0L);
        return lastTrigger > 0L && (System.currentTimeMillis() - lastTrigger) < APPLY_GRACE_WINDOW_MS;
    }

    public static boolean isPendingOnUnlock(Context ctx) {
        return isUserUnlocked(ctx) && prefs(ctx).getBoolean(KEY_PENDING_ON_UNLOCK, false);
    }

    public static long getLastAutoRestoreMs(Context ctx) {
        if (!isUserUnlocked(ctx)) {
            return 0L;
        }
        return prefs(ctx).getLong(KEY_LAST_AUTO_RESTORE_MS, 0L);
    }

    public static String formatClockTime(long epochMs) {
        if (epochMs <= 0L) {
            return "";
        }
        return new SimpleDateFormat("HH:mm dd/MM", Locale.getDefault()).format(new Date(epochMs));
    }

    public static void ensureNotificationChannels(Context ctx) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        NotificationChannel guardChannel = new NotificationChannel(
            CHANNEL_GUARD,
            "Giữ Việt hoá chạy ngầm",
            NotificationManager.IMPORTANCE_MIN
        );
        guardChannel.setDescription("Theo dõi và tự động khôi phục giao diện Tiếng Việt khi hệ thống đặt lại");
        guardChannel.setShowBadge(false);
        guardChannel.setSound(null, null);
        guardChannel.enableVibration(false);
        nm.createNotificationChannel(guardChannel);

        NotificationChannel alertChannel = new NotificationChannel(
            CHANNEL_ALERT,
            "Khôi phục Việt hoá",
            NotificationManager.IMPORTANCE_HIGH
        );
        alertChannel.setDescription("Thông báo khi cần 1 chạm để áp dụng lại giao diện Tiếng Việt");
        nm.createNotificationChannel(alertChannel);
    }

    public static void syncRuntime(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        if (!isAutoKeepEnabled(appCtx)) {
            stopRuntime(appCtx);
            return;
        }
        scheduleWatchdogJob(appCtx);
        if (!VietHoaGuardService.isRunning()) {
            startServiceSafely(appCtx, VietHoaGuardService.ACTION_START);
        }
    }

    public static void stopRuntime(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        cancelWatchdogJob(appCtx);
        dismissAlertNotification(appCtx);
        try {
            Intent stop = new Intent(appCtx, VietHoaGuardService.class);
            stop.setAction(VietHoaGuardService.ACTION_STOP);
            appCtx.stopService(stop);
        } catch (Throwable ignored) {
        }
    }

    public static boolean startServiceSafely(Context ctx, String action) {
        Context appCtx = ctx.getApplicationContext();
        if (!isAutoKeepEnabled(appCtx)) {
            return false;
        }
        Intent intent = new Intent(appCtx, VietHoaGuardService.class);
        intent.setAction(action);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appCtx.startForegroundService(intent);
            } else {
                appCtx.startService(intent);
            }
            return true;
        } catch (Throwable ignored) {
            // Android 15+ may block background FGS start until user interaction; JobScheduler keeps running.
            return false;
        }
    }

    public static void scheduleWatchdogJob(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        JobScheduler scheduler = appCtx.getSystemService(JobScheduler.class);
        if (scheduler == null) {
            return;
        }
        if (scheduler.getPendingJob(WATCHDOG_JOB_ID) != null) {
            return;
        }
        ComponentName component = new ComponentName(appCtx, VietHoaGuardJobService.class);
        JobInfo job = new JobInfo.Builder(WATCHDOG_JOB_ID, component)
            .setPeriodic(WATCHDOG_INTERVAL_MS)
            .setPersisted(true)
            .build();
        try {
            scheduler.schedule(job);
        } catch (Throwable ignored) {
        }
    }

    public static void cancelWatchdogJob(Context ctx) {
        JobScheduler scheduler = ctx.getApplicationContext().getSystemService(JobScheduler.class);
        if (scheduler == null) {
            return;
        }
        try {
            scheduler.cancel(WATCHDOG_JOB_ID);
        } catch (Throwable ignored) {
        }
    }

    public static LiveStatus inspectLiveState(Context ctx, boolean allowAdbFallback) {
        Context appCtx = ctx.getApplicationContext();
        String themeId = getLastInstalledThemeId(appCtx);
        boolean enabled = isAutoKeepEnabled(appCtx);
        long lastRestore = getLastAutoRestoreMs(appCtx);

        OverlayState overlay = detectOverlayState(appCtx, allowAdbFallback);
        String localeTag = detectCurrentLocaleTag(appCtx, allowAdbFallback);
        boolean localeVi = localeTag.toLowerCase(Locale.ROOT).startsWith("vi");

        return new LiveStatus(overlay, localeVi, localeTag, themeId, enabled, lastRestore);
    }

    private static OverlayState detectOverlayState(Context ctx, boolean allowAdbFallback) {
        File themeDir = new File(THEME_RUNTIME_DIR);
        int presentCount = 0;
        boolean hasCritical = false;
        for (String probe : CORE_THEME_PROBES) {
            File f = new File(themeDir, probe);
            if (f.isFile() && f.length() > 0L) {
                presentCount++;
                if (isCriticalProbe(probe)) {
                    hasCritical = true;
                }
            }
        }
        if (presentCount >= 2 || (presentCount == 1 && hasCritical)) {
            return OverlayState.ACTIVE;
        }

        boolean dirAccessible = presentCount > 0 || isThemeDirAccessible(themeDir);
        if (dirAccessible) {
            return OverlayState.LOST;
        }

        if (allowAdbFallback) {
            Boolean adbActive = ThemeBridge.isThemeOverlayActiveViaAdb(ctx);
            if (adbActive != null) {
                return adbActive ? OverlayState.ACTIVE : OverlayState.LOST;
            }
        }

        return detectOverlayBySettingsResource(ctx);
    }

    private static boolean isCriticalProbe(String name) {
        for (String c : CRITICAL_THEME_PROBES) {
            if (c.equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isThemeDirAccessible(File themeDir) {
        if (!themeDir.isDirectory()) {
            return false;
        }
        for (String marker : THEME_DIR_MARKERS) {
            if (new File(themeDir, marker).exists()) {
                return true;
            }
        }
        String[] entries = themeDir.list();
        return entries != null;
    }

    private static OverlayState detectOverlayBySettingsResource(Context ctx) {
        try {
            Resources res = ctx.getPackageManager().getResourcesForApplication("com.android.settings");
            int id = res.getIdentifier("Sound_Settings", "string", "com.android.settings");
            if (id != 0) {
                String value = res.getString(id);
                if (value != null && !value.trim().isEmpty()) {
                    return containsVietnameseDiacritic(value)
                        ? OverlayState.ACTIVE
                        : OverlayState.LOST;
                }
            }
        } catch (Throwable ignored) {
        }
        return OverlayState.UNKNOWN;
    }

    private static boolean containsVietnameseDiacritic(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (VIETNAMESE_CHARS.indexOf(text.charAt(i)) >= 0) {
                return true;
            }
        }
        return false;
    }

    private static String detectCurrentLocaleTag(Context ctx, boolean allowAdbFallback) {
        if (allowAdbFallback && ThemeBridge.isReadyStatus(ThemeBridge.getStatus())) {
            String adbLocale = ThemeBridge.detectCurrentLocale(ctx);
            if (!adbLocale.isEmpty()) {
                return adbLocale;
            }
        }
        try {
            LocaleList locales = ctx.getResources().getConfiguration().getLocales();
            if (locales != null && !locales.isEmpty()) {
                Locale primary = locales.get(0);
                if (primary != null) {
                    return primary.toLanguageTag();
                }
            }
        } catch (Throwable ignored) {
        }
        Locale def = Locale.getDefault();
        return def != null ? def.toLanguageTag() : "";
    }

    public static boolean isDeviceLocked(Context ctx) {
        try {
            KeyguardManager km = ctx.getSystemService(KeyguardManager.class);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static long computeBackoffMs(int failures) {
        if (failures <= 0) {
            return APPLY_GRACE_WINDOW_MS;
        }
        if (failures == 1) {
            return 2L * 60L * 1000L;
        }
        if (failures == 2) {
            return 5L * 60L * 1000L;
        }
        return 15L * 60L * 1000L;
    }

    public static RestoreOutcome restoreIfNeeded(
        Context ctx,
        String reason,
        boolean ignoreFailureBackoff
    ) {
        Context appCtx = ctx.getApplicationContext();
        if (!isAutoKeepEnabled(appCtx)) {
            return RestoreOutcome.SKIPPED_DISABLED;
        }
        String themeId = resolveTargetThemeId(appCtx);
        if (!ThemeBridge.isSafeThemeId(themeId)) {
            return RestoreOutcome.SKIPPED_NO_THEME;
        }
        if (isWithinApplyGraceWindow(appCtx)) {
            return RestoreOutcome.SKIPPED_COOLDOWN;
        }
        if (!RESTORING.compareAndSet(false, true)) {
            return RestoreOutcome.SKIPPED_BUSY;
        }

        try {
            if (isWithinApplyGraceWindow(appCtx)) {
                return RestoreOutcome.SKIPPED_COOLDOWN;
            }
            LiveStatus before = inspectLiveState(appCtx, false);
            if (!before.needsAnyRestore()) {
                markHealthyState(appCtx);
                return RestoreOutcome.ALREADY_ACTIVE;
            }

            SharedPreferences sp = prefs(appCtx);
            long now = System.currentTimeMillis();
            if (!ignoreFailureBackoff) {
                long lastTrigger = sp.getLong(KEY_LAST_APPLY_TRIGGER_MS, 0L);
                int failCount = sp.getInt(KEY_CONSECUTIVE_FAILURES, 0);
                long cooldown = computeBackoffMs(failCount);
                if (now - lastTrigger < cooldown) {
                    return RestoreOutcome.SKIPPED_COOLDOWN;
                }
            }

            boolean locked = isDeviceLocked(appCtx);
            LocalAdbManager adb = LocalAdbManager.getInstance();
            LocalAdbManager.State adbState = adb.getState();
            if (adbState != LocalAdbManager.State.READY_TLS
                && adbState != LocalAdbManager.State.READY_TCP) {
                adbState = adb.probeWithDiscovery(appCtx, 2500L);
            }
            boolean adbReady = adbState == LocalAdbManager.State.READY_TLS
                || adbState == LocalAdbManager.State.READY_TCP;

            if (adbReady) {
                LiveStatus confirmed = inspectLiveState(appCtx, true);
                if (!confirmed.needsAnyRestore()) {
                    markHealthyState(appCtx);
                    return RestoreOutcome.ALREADY_ACTIVE;
                }
                ThemeBridge.grantBackgroundGuardExemptions(appCtx);

                if (confirmed.needsLocaleRestore()) {
                    try {
                        ThemeBridge.ensureVietnameseLocale(appCtx);
                    } catch (Throwable ignored) {
                    }
                }

                if (confirmed.needsThemeRestore()) {
                    String activeThemeId = ensureThemeDataPresentViaAdb(appCtx, themeId);
                    recordApplyTriggered(appCtx);
                    boolean launched = ThemeBridge.autoApplyThemeViaAdb(appCtx, activeThemeId);
                    if (launched) {
                        waitUntilOverlayActive(appCtx, false, ADB_POLL_TIMEOUT_MS);
                    }
                }
            } else {
                if (before.needsThemeRestore()) {
                    if (locked) {
                        sp.edit().putBoolean(KEY_PENDING_ON_UNLOCK, true).apply();
                        showRestoreNeededNotification(appCtx, before.needsLocaleRestore(), false);
                        notifyStateChanged(appCtx);
                        return RestoreOutcome.DEFERRED_LOCKED;
                    }
                    recordApplyTriggered(appCtx);
                    boolean launched = false;
                    try {
                        launched = ThemeBridge.autoApplyTheme(appCtx, themeId);
                    } catch (Throwable ignored) {
                    }
                    if (launched) {
                        waitUntilOverlayActive(appCtx, false, DIRECT_POLL_TIMEOUT_MS);
                    }
                }
            }

            LiveStatus after = inspectLiveState(appCtx, adbReady);
            if (!after.needsThemeRestore()) {
                long doneAt = System.currentTimeMillis();
                sp.edit()
                    .putLong(KEY_LAST_AUTO_RESTORE_MS, doneAt)
                    .putInt(KEY_CONSECUTIVE_FAILURES, 0)
                    .putBoolean(KEY_PENDING_ON_UNLOCK, false)
                    .apply();
                if (!after.needsLocaleRestore()) {
                    dismissAlertNotification(appCtx);
                    updateGuardServiceNotification(appCtx);
                    notifyStateChanged(appCtx);
                    return RestoreOutcome.RESTORED;
                }
                showRestoreNeededNotification(appCtx, true, adbReady);
                updateGuardServiceNotification(appCtx);
                notifyStateChanged(appCtx);
                return RestoreOutcome.PARTIAL_LOCALE_PENDING;
            }

            if (locked) {
                sp.edit().putBoolean(KEY_PENDING_ON_UNLOCK, true).apply();
                showRestoreNeededNotification(appCtx, after.needsLocaleRestore(), adbReady);
                notifyStateChanged(appCtx);
                return RestoreOutcome.DEFERRED_LOCKED;
            }

            int nextFails = sp.getInt(KEY_CONSECUTIVE_FAILURES, 0) + 1;
            sp.edit()
                .putInt(KEY_CONSECUTIVE_FAILURES, nextFails)
                .putBoolean(KEY_PENDING_ON_UNLOCK, true)
                .apply();
            showRestoreNeededNotification(appCtx, after.needsLocaleRestore(), adbReady);
            notifyStateChanged(appCtx);
            return RestoreOutcome.NEEDS_USER_TAP;
        } finally {
            RESTORING.set(false);
        }
    }

    public static String ensureThemeDataPresentViaAdb(Context ctx, String themeId) {
        Boolean installed = ThemeBridge.isThemeInstalledOnDeviceViaAdb(ctx, themeId);
        if (Boolean.TRUE.equals(installed)) {
            return themeId;
        }
        try {
            File mtz = ensureBundledMtzExtracted(ctx);
            ThemeBridge.DeviceThemeProfile profile = ThemeBridge.detectDeviceThemeProfile(ctx);
            String prepJson = NativeThemeEngine.nativePrepareThemeData(
                mtz.getAbsolutePath(),
                getStagingDir(ctx).getAbsolutePath(),
                profile.platform,
                profile.adapterVersion
            );
            JSONObject prep = new JSONObject(prepJson);
            if (!prep.optBoolean("ok", false)) {
                return themeId;
            }
            String preparedId = prep.optString("theme_id", themeId).trim();
            String dataPath = prep.getString("staging_data_dir");
            String script = NativeThemeEngine.nativeBuildInstallScript(dataPath, mtz.getAbsolutePath());
            ThemeBridge.ExecResult res = ThemeBridge.execPrivileged(ctx, script);
            if (res.exitCode == 0 && res.stdout != null && res.stdout.contains("INSTALL_OK")) {
                if (ThemeBridge.isSafeThemeId(preparedId)) {
                    prefs(ctx).edit().putString(KEY_LAST_THEME_ID, preparedId).apply();
                    return preparedId;
                }
            }
        } catch (Throwable ignored) {
        }
        return themeId;
    }

    private static boolean waitUntilOverlayActive(Context ctx, boolean allowAdbFallback, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            sleepQuietly(POLL_STEP_MS);
            if (detectOverlayState(ctx, allowAdbFallback) == OverlayState.ACTIVE) {
                return true;
            }
        }
        return detectOverlayState(ctx, allowAdbFallback) == OverlayState.ACTIVE;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void markHealthyState(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        boolean dirty = sp.getInt(KEY_CONSECUTIVE_FAILURES, 0) != 0
            || sp.getBoolean(KEY_PENDING_ON_UNLOCK, false);
        if (dirty) {
            sp.edit()
                .putInt(KEY_CONSECUTIVE_FAILURES, 0)
                .putBoolean(KEY_PENDING_ON_UNLOCK, false)
                .apply();
        }
        dismissAlertNotification(ctx);
        notifyStateChanged(ctx);
    }

    public static Notification buildGuardNotification(Context ctx) {
        ensureNotificationChannels(ctx);
        Intent openApp = new Intent(ctx, MainActivity.class);
        openApp.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(
            ctx,
            4201,
            openApp,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        long lastRestore = getLastAutoRestoreMs(ctx);
        String body = lastRestore > 0L
            ? "Đã tự động khôi phục gần nhất lúc " + formatClockTime(lastRestore)
            : "Tự động áp dụng lại Tiếng Việt nếu hệ thống đặt lại giao diện";

        return new Notification.Builder(ctx, CHANNEL_GUARD)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Đang giữ Việt hoá chạy ngầm")
            .setContentText(body)
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build();
    }

    public static void updateGuardServiceNotification(Context ctx) {
        if (!VietHoaGuardService.isRunning()) {
            return;
        }
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm != null && isAutoKeepEnabled(ctx)) {
            nm.notify(NOTIF_ID_GUARD, buildGuardNotification(ctx));
        }
    }

    public static void showRestoreNeededNotification(
        Context ctx,
        boolean localeAlsoLost,
        boolean adbReady
    ) {
        ensureNotificationChannels(ctx);
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        Intent tapIntent = new Intent(ctx, VietHoaRestoreActivity.class);
        tapIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent tapPi = PendingIntent.getActivity(
            ctx,
            4202,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        String title = "Việt hoá vừa bị mất hiệu lực";
        String text;
        if (localeAlsoLost && !adbReady) {
            text = "Nhấn để áp dụng lại giao diện Tiếng Việt (bật Gỡ lỗi nếu cần đặt lại ngôn ngữ vi-VN).";
        } else {
            text = "Nhấn để tự động áp dụng lại giao diện Tiếng Việt ngay.";
        }

        Notification.Action applyAction = new Notification.Action.Builder(
            (Icon) null,
            "Áp dụng lại ngay",
            tapPi
        ).build();

        Notification notif = new Notification.Builder(ctx, CHANNEL_ALERT)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(new Notification.BigTextStyle().bigText(text))
            .setContentIntent(tapPi)
            .setAutoCancel(true)
            .addAction(applyAction)
            .build();
        nm.notify(NOTIF_ID_ALERT, notif);
    }

    public static void dismissAlertNotification(Context ctx) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.cancel(NOTIF_ID_ALERT);
        }
    }

    public static void notifyStateChanged(Context ctx) {
        try {
            Intent intent = new Intent(ACTION_STATE_CHANGED);
            intent.setPackage(ctx.getPackageName());
            ctx.getApplicationContext().sendBroadcast(intent);
        } catch (Throwable ignored) {
        }
    }
}
