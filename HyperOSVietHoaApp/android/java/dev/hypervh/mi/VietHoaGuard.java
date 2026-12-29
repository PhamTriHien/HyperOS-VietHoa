package dev.hypervh.mi;

import android.app.AlarmManager;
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
import android.net.Uri;
import android.os.Build;
import android.os.LocaleList;
import android.os.SystemClock;
import android.os.UserManager;
import android.provider.Settings;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

public final class VietHoaGuard {
    public static final String ASSET_MTZ_NAME = "HyperOS_Stock_Full_VH.mtz";
    public static final String APP_PREFS = "hypervh_app_prefs";
    public static final String KEY_ASSET_VERSION_CODE = "mtz_asset_version_code";
    public static final String KEY_LAST_THEME_ID = "last_installed_theme_id";
    public static final String KEY_ORIGINAL_LOCALE = "original_device_locale";

    private static final String LEGACY_AUTO_KEEP = "auto_keep_viethoa_enabled";
    private static final String LEGACY_LAST_APPLY = "last_apply_trigger_ms";
    private static final String LEGACY_LAST_RESTORE = "last_auto_restore_ms";
    private static final String LEGACY_FAIL_COUNT = "auto_restore_fail_count";
    private static final String LEGACY_PENDING_UNLOCK = "auto_restore_pending_unlock";

    public static final String ACTION_STATE_CHANGED = "dev.hypervh.mi.action.GUARD_STATE_CHANGED";
    public static final String ACTION_ALARM_TICK = "dev.hypervh.mi.action.GUARD_ALARM_TICK";
    public static final String CHANNEL_GUARD = "viethoa_guard_status";
    public static final String CHANNEL_ALERT = "viethoa_guard_alert";
    public static final int NOTIF_ID_GUARD = 4201;
    public static final int NOTIF_ID_ALERT = 4202;
    public static final int WATCHDOG_JOB_ID = 4210;
    public static final int WATCHDOG_NOW_JOB_ID = 4211;
    public static final int WATCHDOG_ALARM_REQ_CODE = 4212;
    public static final int WATCHDOG_CONTENT_JOB_ID = 4213;

    private static final long WATCHDOG_INTERVAL_MS = 15L * 60L * 1000L;
    private static final long ALARM_DEFAULT_INTERVAL_MS = 5L * 60L * 1000L;
    private static final long MIN_ALARM_DELAY_MS = 30_000L;
    private static final long CONTENT_UPDATE_DELAY_MS = 1_500L;
    private static final long CONTENT_MAX_DELAY_MS = 5_000L;
    private static final AtomicBoolean LEGACY_MIGRATED = new AtomicBoolean(false);
    private static final AtomicInteger WORKER_SEQ = new AtomicInteger(1);
    private static final ThreadPoolExecutor SHARED_EXECUTOR = createSharedExecutor();

    private static ThreadPoolExecutor createSharedExecutor() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
            2,
            2,
            10L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            r -> {
                Thread t = new Thread(
                    null,
                    r,
                    "hypervh-bg-" + WORKER_SEQ.getAndIncrement(),
                    256L * 1024L
                );
                t.setDaemon(true);
                return t;
            }
        );
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    public static ExecutorService sharedExecutor() {
        return SHARED_EXECUTOR;
    }

    public static void trimMemoryAsync() {
        SHARED_EXECUTOR.execute(() -> {
            try {
                NativeThemeEngine.nativeTrimMemory();
            } catch (Throwable ignored) {
            }
        });
    }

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
        public final String currentLocaleLabel;
        public final String targetThemeId;
        public final boolean autoKeepEnabled;
        public final long lastAutoRestoreMs;
        public final boolean batteryUnrestricted;
        public final boolean smartPowerKnown;
        public final boolean smartPowerNoRestrict;
        public final boolean smartPowerLocked;
        public final boolean smartPowerHibernated;

        public LiveStatus(
            OverlayState overlayState,
            boolean localeVietnamese,
            String currentLocaleTag,
            String currentLocaleLabel,
            String targetThemeId,
            boolean autoKeepEnabled,
            long lastAutoRestoreMs,
            boolean batteryUnrestricted,
            boolean smartPowerKnown,
            boolean smartPowerNoRestrict,
            boolean smartPowerLocked,
            boolean smartPowerHibernated
        ) {
            this.overlayState = overlayState;
            this.localeVietnamese = localeVietnamese;
            this.currentLocaleTag = currentLocaleTag;
            this.currentLocaleLabel = currentLocaleLabel;
            this.targetThemeId = targetThemeId;
            this.autoKeepEnabled = autoKeepEnabled;
            this.lastAutoRestoreMs = lastAutoRestoreMs;
            this.batteryUnrestricted = batteryUnrestricted;
            this.smartPowerKnown = smartPowerKnown;
            this.smartPowerNoRestrict = smartPowerNoRestrict;
            this.smartPowerLocked = smartPowerLocked;
            this.smartPowerHibernated = smartPowerHibernated;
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
    }

    public static final class EventPlan {
        public final boolean shouldRun;
        public final boolean acquireWakeLock;
        public final long delayMs;
        public final boolean ignoreBackoff;
        public final String reason;
        public final long followupDelayMs;
        public final String followupReason;

        public EventPlan(
            boolean shouldRun,
            boolean acquireWakeLock,
            long delayMs,
            boolean ignoreBackoff,
            String reason,
            long followupDelayMs,
            String followupReason
        ) {
            this.shouldRun = shouldRun;
            this.acquireWakeLock = acquireWakeLock;
            this.delayMs = delayMs;
            this.ignoreBackoff = ignoreBackoff;
            this.reason = reason;
            this.followupDelayMs = followupDelayMs;
            this.followupReason = followupReason;
        }

        static EventPlan noop() {
            return new EventPlan(false, false, 0L, false, "", 0L, "");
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

    public static boolean isDeviceLocked(Context ctx) {
        try {
            KeyguardManager km = ctx.getSystemService(KeyguardManager.class);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static File getBaseDataDir(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        File extBase = appCtx.getExternalFilesDir(null);
        return extBase != null ? extBase : appCtx.getFilesDir();
    }

    public static File getGuardStateDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "guard");
    }

    public static File getBundledMtzFile(Context ctx) {
        return new File(getBaseDataDir(ctx), ASSET_MTZ_NAME);
    }

    public static File getStagingDir(Context ctx) {
        return new File(getBaseDataDir(ctx), "staging");
    }

    private static void ensureLegacyMigrated(Context ctx) {
        if (!isUserUnlocked(ctx) || LEGACY_MIGRATED.get()) {
            return;
        }
        if (!LEGACY_MIGRATED.compareAndSet(false, true)) {
            return;
        }
        try {
            Context appCtx = ctx.getApplicationContext();
            SharedPreferences sp = appCtx.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE);
            JSONObject req = new JSONObject();
            req.put("last_installed_theme_id", sp.getString(KEY_LAST_THEME_ID, ""));
            req.put("original_device_locale", sp.getString(KEY_ORIGINAL_LOCALE, ""));
            req.put("auto_keep_enabled", sp.getBoolean(LEGACY_AUTO_KEEP, true));
            req.put("last_apply_trigger_ms", sp.getLong(LEGACY_LAST_APPLY, 0L));
            req.put("last_auto_restore_ms", sp.getLong(LEGACY_LAST_RESTORE, 0L));
            req.put("consecutive_failures", sp.getInt(LEGACY_FAIL_COUNT, 0));
            req.put("pending_on_unlock", sp.getBoolean(LEGACY_PENDING_UNLOCK, false));
            NativeThemeEngine.nativeGuardMigrateLegacy(
                getGuardStateDir(appCtx).getAbsolutePath(),
                req.toString()
            );
        } catch (Throwable ignored) {
        }
    }

    private static JSONObject readGuardStateJson(Context ctx) {
        if (!isUserUnlocked(ctx)) {
            return new JSONObject();
        }
        ensureLegacyMigrated(ctx);
        try {
            String raw = NativeThemeEngine.nativeGuardGetState(
                getGuardStateDir(ctx).getAbsolutePath()
            );
            return new JSONObject(raw);
        } catch (Throwable ignored) {
            return new JSONObject();
        }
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

    public static String getLastInstalledThemeId(Context ctx) {
        return readGuardStateJson(ctx).optString("last_installed_theme_id", "").trim();
    }

    public static String getOriginalLocale(Context ctx) {
        return readGuardStateJson(ctx).optString("original_device_locale", "").trim();
    }

    public static String resolveTargetThemeId(Context ctx) {
        if (!isUserUnlocked(ctx)) {
            return "";
        }
        ensureLegacyMigrated(ctx);
        String id = NativeThemeEngine.nativeGuardResolveTargetThemeId(
            getGuardStateDir(ctx).getAbsolutePath(),
            getBundledMtzFile(ctx).getAbsolutePath()
        );
        return id != null ? id.trim() : "";
    }

    public static boolean isAutoKeepEnabled(Context ctx) {
        return readGuardStateJson(ctx).optBoolean("effective_auto_keep", false);
    }

    public static void setAutoKeepEnabled(Context ctx, boolean enabled) {
        if (!isUserUnlocked(ctx)) {
            return;
        }
        ensureLegacyMigrated(ctx);
        NativeThemeEngine.nativeGuardSetAutoKeep(
            getGuardStateDir(ctx).getAbsolutePath(),
            enabled
        );
        syncRuntime(ctx);
        notifyStateChanged(ctx);
    }

    public static void onThemeInstalled(Context ctx, String themeId) {
        if (!isUserUnlocked(ctx) || !ThemeBridge.isSafeThemeId(themeId)) {
            return;
        }
        ensureLegacyMigrated(ctx);
        NativeThemeEngine.nativeGuardOnThemeInstalled(
            getGuardStateDir(ctx).getAbsolutePath(),
            themeId
        );
        dismissAlertNotification(ctx);
        syncRuntime(ctx);
        notifyStateChanged(ctx);
    }

    public static void onStockReset(Context ctx) {
        if (!isUserUnlocked(ctx)) {
            return;
        }
        ensureLegacyMigrated(ctx);
        NativeThemeEngine.nativeGuardOnStockReset(getGuardStateDir(ctx).getAbsolutePath());
        dismissAlertNotification(ctx);
        stopRuntime(ctx);
        notifyStateChanged(ctx);
    }

    public static void recordApplyTriggered(Context ctx) {
        if (!isUserUnlocked(ctx)) {
            return;
        }
        ensureLegacyMigrated(ctx);
        NativeThemeEngine.nativeGuardRecordApplyTriggered(getGuardStateDir(ctx).getAbsolutePath());
    }

    public static long getLastAutoRestoreMs(Context ctx) {
        return readGuardStateJson(ctx).optLong("last_auto_restore_ms", 0L);
    }

    public static String formatClockTime(long epochMs) {
        if (epochMs <= 0L) {
            return "";
        }
        return new SimpleDateFormat("HH:mm dd/MM", Locale.getDefault()).format(new Date(epochMs));
    }

    private static String readSystemLocaleHint(Context ctx) {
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

    private static String readSettingsLabelHint(Context ctx) {
        try {
            Resources res = ctx.getPackageManager().getResourcesForApplication("com.android.settings");
            int id = res.getIdentifier("Sound_Settings", "string", "com.android.settings");
            if (id != 0) {
                String value = res.getString(id);
                if (value != null) {
                    return value;
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static OverlayState parseOverlayState(String raw) {
        if ("ACTIVE".equals(raw)) {
            return OverlayState.ACTIVE;
        }
        if ("LOST".equals(raw)) {
            return OverlayState.LOST;
        }
        return OverlayState.UNKNOWN;
    }

    private static RestoreOutcome parseOutcome(String raw) {
        try {
            return RestoreOutcome.valueOf(raw);
        } catch (Throwable ignored) {
            return RestoreOutcome.NEEDS_USER_TAP;
        }
    }

    public static LiveStatus inspectLiveState(Context ctx, boolean allowAdbFallback) {
        Context appCtx = ctx.getApplicationContext();
        ensureLegacyMigrated(appCtx);
        boolean aospUnrestricted = ThemeBridge.isIgnoringBatteryOptimizations(appCtx);
        try {
            JSONObject req = new JSONObject();
            req.put("state_dir", getGuardStateDir(appCtx).getAbsolutePath());
            req.put("key_dir", LocalAdbManager.getKeyDir(appCtx).getAbsolutePath());
            req.put("package_name", appCtx.getPackageName());
            req.put("allow_adb_fallback", allowAdbFallback);
            req.put("aosp_battery_unrestricted", aospUnrestricted);
            req.put("system_locale_hint", readSystemLocaleHint(appCtx));
            req.put("settings_label_hint", "");
            JSONObject obj = new JSONObject(NativeThemeEngine.nativeGuardInspectLive(req.toString()));
            String overlayRaw = obj.optString("overlay_state", "UNKNOWN");
            if ("UNKNOWN".equals(overlayRaw)) {
                String fallbackLabel = readSettingsLabelHint(appCtx);
                if (!fallbackLabel.isEmpty()) {
                    req.put("settings_label_hint", fallbackLabel);
                    obj = new JSONObject(NativeThemeEngine.nativeGuardInspectLive(req.toString()));
                    overlayRaw = obj.optString("overlay_state", "UNKNOWN");
                }
            }
            String tag = obj.optString("current_locale_tag", "");
            return new LiveStatus(
                parseOverlayState(overlayRaw),
                obj.optBoolean("locale_vietnamese", false),
                tag,
                obj.optString("current_locale_label", tag),
                obj.optString("target_theme_id", ""),
                obj.optBoolean("auto_keep_enabled", false),
                obj.optLong("last_auto_restore_ms", 0L),
                obj.optBoolean("battery_unrestricted", aospUnrestricted),
                obj.optBoolean("smartpower_known", false),
                obj.optBoolean("smartpower_no_restrict", false),
                obj.optBoolean("smartpower_locked", false),
                obj.optBoolean("smartpower_hibernated", false)
            );
        } catch (Throwable ignored) {
            return new LiveStatus(
                OverlayState.UNKNOWN,
                true,
                "",
                "",
                "",
                false,
                0L,
                aospUnrestricted,
                false,
                false,
                false,
                false
            );
        }
    }

    public static EventPlan planEvent(Context ctx, String action) {
        if (!isUserUnlocked(ctx) || action == null) {
            return EventPlan.noop();
        }
        ensureLegacyMigrated(ctx);
        try {
            String raw = NativeThemeEngine.nativeGuardPlanEvent(
                getGuardStateDir(ctx).getAbsolutePath(),
                action
            );
            JSONObject obj = new JSONObject(raw);
            return new EventPlan(
                obj.optBoolean("should_run", false),
                obj.optBoolean("acquire_wakelock", false),
                obj.optLong("delay_ms", 0L),
                obj.optBoolean("ignore_backoff", false),
                obj.optString("reason", ""),
                obj.optLong("followup_delay_ms", 0L),
                obj.optString("followup_reason", "")
            );
        } catch (Throwable ignored) {
            return EventPlan.noop();
        }
    }

    public static final class ImmediateRestoreOutcome {
        public final String themeId;
        public final boolean appliedSilently;

        public ImmediateRestoreOutcome(String themeId, boolean appliedSilently) {
            this.themeId = themeId;
            this.appliedSilently = appliedSilently;
        }
    }

    public static ImmediateRestoreOutcome prepareImmediateRestore(Context ctx, String themeId) {
        Context appCtx = ctx.getApplicationContext();
        ensureLegacyMigrated(appCtx);
        try {
            File mtz = ensureBundledMtzExtracted(appCtx);
            JSONObject req = new JSONObject();
            req.put("state_dir", getGuardStateDir(appCtx).getAbsolutePath());
            req.put("key_dir", LocalAdbManager.getKeyDir(appCtx).getAbsolutePath());
            req.put("package_name", appCtx.getPackageName());
            req.put("bundled_mtz_path", mtz.getAbsolutePath());
            req.put("staging_dir", getStagingDir(appCtx).getAbsolutePath());
            req.put("theme_id", themeId);
            req.put("sdk_int", Build.VERSION.SDK_INT);
            req.put(
                "resolved_activity",
                ThemeBridge.resolveLocalThemeActivityName(appCtx, themeId)
            );
            JSONObject res = new JSONObject(
                NativeThemeEngine.nativeGuardPrepareImmediateRestore(req.toString())
            );
            String resolved = res.optString("theme_id", themeId);
            String finalId = ThemeBridge.isSafeThemeId(resolved) ? resolved : themeId;
            return new ImmediateRestoreOutcome(
                finalId,
                res.optBoolean("applied_silently", false)
            );
        } catch (Throwable ignored) {
            recordApplyTriggered(appCtx);
            return new ImmediateRestoreOutcome(themeId, false);
        }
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
        ensureLegacyMigrated(appCtx);

        LocalAdbManager adb = LocalAdbManager.getInstance();
        LiveStatus preCheck = inspectLiveState(appCtx, false);
        if (!preCheck.needsThemeRestore() && !preCheck.needsLocaleRestore()) {
            boolean changed = NativeThemeEngine.nativeGuardMarkHealthy(
                getGuardStateDir(appCtx).getAbsolutePath()
            );
            dismissAlertNotification(appCtx);
            if (changed) {
                notifyStateChanged(appCtx);
            }
            scheduleContentTriggerJob(appCtx);
            scheduleAlarmWatchdog(appCtx);
            NativeThemeEngine.nativeTrimMemory();
            return RestoreOutcome.ALREADY_ACTIVE;
        }

        LocalAdbManager.State st = adb.getState();
        if (st != LocalAdbManager.State.READY_TLS && st != LocalAdbManager.State.READY_TCP) {
            adb.probeWithDiscovery(appCtx, 2500L);
        }

        String targetThemeId = resolveTargetThemeId(appCtx);
        String resolvedAct = ThemeBridge.resolveLocalThemeActivityName(appCtx, targetThemeId);
        String sysLocale = readSystemLocaleHint(appCtx);
        String settingsLabel = preCheck.overlayState == OverlayState.UNKNOWN
            ? readSettingsLabelHint(appCtx)
            : "";
        boolean locked = isDeviceLocked(appCtx);

        File bundledMtz;
        try {
            bundledMtz = ensureBundledMtzExtracted(appCtx);
        } catch (Throwable ignored) {
            bundledMtz = getBundledMtzFile(appCtx);
        }

        try {
            JSONObject req = new JSONObject();
            req.put("state_dir", getGuardStateDir(appCtx).getAbsolutePath());
            req.put("key_dir", LocalAdbManager.getKeyDir(appCtx).getAbsolutePath());
            req.put("package_name", appCtx.getPackageName());
            req.put("bundled_mtz_path", bundledMtz.getAbsolutePath());
            req.put("staging_dir", getStagingDir(appCtx).getAbsolutePath());
            req.put("sdk_int", Build.VERSION.SDK_INT);
            req.put("legacy_adb_port", LocalAdbManager.getLegacyCachedTlsPort(appCtx));
            req.put("resolved_activity", resolvedAct);
            req.put("system_locale_hint", sysLocale);
            req.put("settings_label_hint", settingsLabel);
            req.put("device_locked", locked);
            req.put("ignore_failure_backoff", ignoreFailureBackoff);

            JSONObject step = new JSONObject(NativeThemeEngine.nativeGuardBeginRestore(req.toString()));
            adb.syncFromRust();

            if ("NEED_DIRECT_APPLY".equals(step.optString("outcome", ""))) {
                String applyThemeId = step.optString("theme_id", targetThemeId);
                boolean launched = false;
                try {
                    launched = ThemeBridge.autoApplyTheme(appCtx, applyThemeId);
                } catch (Throwable ignored) {
                } finally {
                    JSONObject finishReq = new JSONObject();
                    finishReq.put("state_dir", getGuardStateDir(appCtx).getAbsolutePath());
                    finishReq.put("key_dir", LocalAdbManager.getKeyDir(appCtx).getAbsolutePath());
                    finishReq.put("theme_id", applyThemeId);
                    finishReq.put("launched", launched);
                    finishReq.put("device_locked", isDeviceLocked(appCtx));
                    finishReq.put("system_locale_hint", readSystemLocaleHint(appCtx));
                    finishReq.put(
                        "settings_label_hint",
                        preCheck.overlayState == OverlayState.UNKNOWN
                            ? readSettingsLabelHint(appCtx)
                            : ""
                    );
                    step = new JSONObject(
                        NativeThemeEngine.nativeGuardFinishDirectRestore(finishReq.toString())
                    );
                }
            }

            if (step.optBoolean("dismiss_alert", false)) {
                dismissAlertNotification(appCtx);
            }
            if (step.optBoolean("show_alert", false)) {
                showRestoreNeededNotification(
                    appCtx,
                    step.optBoolean("locale_also_lost", false),
                    step.optBoolean("adb_ready", false)
                );
            }
            if (step.optBoolean("update_guard_notif", false)) {
                updateGuardServiceNotification(appCtx);
            }
            if (step.optBoolean("notify_state_changed", false)) {
                notifyStateChanged(appCtx);
            }
            RestoreOutcome out = parseOutcome(step.optString("outcome", "NEEDS_USER_TAP"));
            if (out != RestoreOutcome.SKIPPED_DISABLED && out != RestoreOutcome.SKIPPED_NO_THEME) {
                scheduleContentTriggerJob(appCtx);
                scheduleAlarmWatchdog(appCtx);
            }
            return out;
        } catch (Throwable ignored) {
            scheduleContentTriggerJob(appCtx);
            scheduleAlarmWatchdog(appCtx);
            return RestoreOutcome.NEEDS_USER_TAP;
        } finally {
            try {
                NativeThemeEngine.nativeTrimMemory();
            } catch (Throwable ignored) {
            }
        }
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
        syncRuntime(ctx, false);
    }

    public static void syncRuntime(Context ctx, boolean fromBackground) {
        Context appCtx = ctx.getApplicationContext();
        if (!isUserUnlocked(appCtx)) {
            return;
        }
        ensureLegacyMigrated(appCtx);
        try {
            String raw = NativeThemeEngine.nativeGuardPlanRuntimeSync(
                getGuardStateDir(appCtx).getAbsolutePath(),
                fromBackground,
                VietHoaGuardService.isRunning()
            );
            JSONObject plan = new JSONObject(raw);
            if (!plan.optBoolean("keep_active", false)) {
                stopRuntime(appCtx);
                return;
            }
            if (plan.optBoolean("schedule_job", true)) {
                scheduleWatchdogJob(appCtx);
            }
            if (plan.optBoolean("schedule_content_job", true)) {
                scheduleContentTriggerJob(appCtx);
            }
            if (plan.optBoolean("schedule_alarm", true)) {
                scheduleAlarmWatchdogWithDelay(
                    appCtx,
                    plan.optLong("alarm_delay_ms", ALARM_DEFAULT_INTERVAL_MS),
                    plan.optBoolean("alarm_prefer_exact", false),
                    plan.optBoolean("alarm_wakeup", false)
                );
            }
            if (plan.optBoolean("stop_fgs", false)) {
                stopGuardServiceQuietly(appCtx);
            }
        } catch (Throwable ignored) {
            if (!isAutoKeepEnabled(appCtx)) {
                stopRuntime(appCtx);
                return;
            }
            scheduleWatchdogJob(appCtx);
            scheduleContentTriggerJob(appCtx);
            scheduleAlarmWatchdog(appCtx);
            stopGuardServiceQuietly(appCtx);
        }
    }

    public static void stopRuntime(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        cancelWatchdogJob(appCtx);
        cancelImmediateRestoreJob(appCtx);
        cancelContentTriggerJob(appCtx);
        cancelAlarmWatchdog(appCtx);
        dismissAlertNotification(appCtx);
        stopGuardServiceQuietly(appCtx);
    }

    private static void stopGuardServiceQuietly(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        NotificationManager nm = appCtx.getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.cancel(NOTIF_ID_GUARD);
        }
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
            return false;
        }
    }

    public static void scheduleAlarmWatchdog(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        if (!isUserUnlocked(appCtx)) {
            return;
        }
        ensureLegacyMigrated(appCtx);
        try {
            String raw = NativeThemeEngine.nativeGuardPlanAlarm(
                getGuardStateDir(appCtx).getAbsolutePath()
            );
            JSONObject plan = new JSONObject(raw);
            if (!plan.optBoolean("should_schedule", false)) {
                cancelAlarmWatchdog(appCtx);
                return;
            }
            scheduleAlarmWatchdogWithDelay(
                appCtx,
                plan.optLong("delay_ms", ALARM_DEFAULT_INTERVAL_MS),
                plan.optBoolean("prefer_exact", false),
                plan.optBoolean("wakeup", false)
            );
        } catch (Throwable ignored) {
        }
    }

    private static void scheduleAlarmWatchdogWithDelay(
        Context ctx,
        long delayMs,
        boolean preferExact,
        boolean wakeup
    ) {
        Context appCtx = ctx.getApplicationContext();
        AlarmManager am = appCtx.getSystemService(AlarmManager.class);
        if (am == null) {
            return;
        }
        Intent intent = new Intent(appCtx, VietHoaGuardReceiver.class);
        intent.setAction(ACTION_ALARM_TICK);
        PendingIntent pi = PendingIntent.getBroadcast(
            appCtx,
            WATCHDOG_ALARM_REQ_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        long safeDelay = Math.max(MIN_ALARM_DELAY_MS, delayMs);
        long triggerAt = SystemClock.elapsedRealtime() + safeDelay;
        int alarmType = wakeup
            ? AlarmManager.ELAPSED_REALTIME_WAKEUP
            : AlarmManager.ELAPSED_REALTIME;
        try {
            boolean canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || am.canScheduleExactAlarms();
            if (preferExact && canExact) {
                try {
                    am.setExactAndAllowWhileIdle(alarmType, triggerAt, pi);
                    return;
                } catch (SecurityException ignored) {
                }
            }
            am.setAndAllowWhileIdle(alarmType, triggerAt, pi);
        } catch (Throwable ignored) {
        }
    }

    public static void cancelAlarmWatchdog(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        AlarmManager am = appCtx.getSystemService(AlarmManager.class);
        if (am == null) {
            return;
        }
        try {
            Intent intent = new Intent(appCtx, VietHoaGuardReceiver.class);
            intent.setAction(ACTION_ALARM_TICK);
            PendingIntent pi = PendingIntent.getBroadcast(
                appCtx,
                WATCHDOG_ALARM_REQ_CODE,
                intent,
                PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE
            );
            if (pi != null) {
                am.cancel(pi);
                pi.cancel();
            }
        } catch (Throwable ignored) {
        }
    }

    public static void scheduleWatchdogJob(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        JobScheduler scheduler = appCtx.getSystemService(JobScheduler.class);
        if (scheduler == null || scheduler.getPendingJob(WATCHDOG_JOB_ID) != null) {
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

    public static void scheduleImmediateRestoreJob(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        JobScheduler scheduler = appCtx.getSystemService(JobScheduler.class);
        if (scheduler == null || scheduler.getPendingJob(WATCHDOG_NOW_JOB_ID) != null) {
            return;
        }
        ComponentName component = new ComponentName(appCtx, VietHoaGuardJobService.class);
        JobInfo job = new JobInfo.Builder(WATCHDOG_NOW_JOB_ID, component)
            .setOverrideDeadline(0L)
            .build();
        try {
            scheduler.schedule(job);
        } catch (Throwable ignored) {
        }
    }

    public static void scheduleContentTriggerJob(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        JobScheduler scheduler = appCtx.getSystemService(JobScheduler.class);
        if (scheduler == null || scheduler.getPendingJob(WATCHDOG_CONTENT_JOB_ID) != null) {
            return;
        }
        Uri overlayUri = Settings.Secure.getUriFor("theme_customization_overlay_packages");
        Uri alarmAlertUri = Settings.System.getUriFor("default_alarm_alert");
        Uri localesUri = Settings.System.getUriFor("system_locales");
        ComponentName component = new ComponentName(appCtx, VietHoaGuardJobService.class);
        JobInfo.Builder builder = new JobInfo.Builder(WATCHDOG_CONTENT_JOB_ID, component)
            .setTriggerContentUpdateDelay(CONTENT_UPDATE_DELAY_MS)
            .setTriggerContentMaxDelay(CONTENT_MAX_DELAY_MS);
        int flags = JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS;
        if (overlayUri != null) {
            builder.addTriggerContentUri(new JobInfo.TriggerContentUri(overlayUri, flags));
        }
        if (alarmAlertUri != null) {
            builder.addTriggerContentUri(new JobInfo.TriggerContentUri(alarmAlertUri, flags));
        }
        if (localesUri != null) {
            builder.addTriggerContentUri(new JobInfo.TriggerContentUri(localesUri, flags));
        }
        try {
            scheduler.schedule(builder.build());
        } catch (Throwable ignored) {
        }
    }

    private static void cancelContentTriggerJob(Context ctx) {
        JobScheduler scheduler = ctx.getApplicationContext().getSystemService(JobScheduler.class);
        if (scheduler == null) {
            return;
        }
        try {
            scheduler.cancel(WATCHDOG_CONTENT_JOB_ID);
        } catch (Throwable ignored) {
        }
    }

    private static void cancelImmediateRestoreJob(Context ctx) {
        JobScheduler scheduler = ctx.getApplicationContext().getSystemService(JobScheduler.class);
        if (scheduler == null) {
            return;
        }
        try {
            scheduler.cancel(WATCHDOG_NOW_JOB_ID);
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
        if (!VietHoaGuardService.isForegroundRunning()) {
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
        String text = (localeAlsoLost && !adbReady)
            ? "Nhấn để áp dụng lại giao diện Tiếng Việt (bật Gỡ lỗi nếu cần đặt lại ngôn ngữ vi-VN)."
            : "Nhấn để tự động áp dụng lại giao diện Tiếng Việt ngay.";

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
