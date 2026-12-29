package dev.hypervh.mi;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.PowerManager;
import android.provider.Settings;
import org.json.JSONObject;

public final class ThemeBridge {
    public static final String THEME_MANAGER_PKG = "com.android.thememanager";
    public static final String DEFAULT_THEME_ID = "0";

    public enum Status {
        READY_ADB_TLS,
        READY_ADB_TCP,
        ADB_NEEDS_USB_AUTH,
        ADB_NEEDS_PAIRING,
        DISCONNECTED
    }

    public static final class ExecResult {
        public final int exitCode;
        public final String stdout;
        public final String stderr;

        public ExecResult(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }

    private ThemeBridge() {}

    public static boolean isReadyStatus(Status st) {
        return st == Status.READY_ADB_TLS || st == Status.READY_ADB_TCP;
    }

    public static Status getStatus() {
        LocalAdbManager.State adbState = LocalAdbManager.getInstance().getState();
        switch (adbState) {
            case READY_TLS:
                return Status.READY_ADB_TLS;
            case READY_TCP:
                return Status.READY_ADB_TCP;
            case NEEDS_USB_AUTH:
                return Status.ADB_NEEDS_USB_AUTH;
            case NEEDS_PAIRING:
                return Status.ADB_NEEDS_PAIRING;
            case DISCONNECTED:
            default:
                return Status.DISCONNECTED;
        }
    }

    public static boolean openDeveloperOptions(Context ctx) {
        Intent dev = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        dev.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (ctx.getPackageManager().resolveActivity(dev, 0) != null) {
            ctx.startActivity(dev);
            return true;
        }
        Intent settings = new Intent(Settings.ACTION_SETTINGS);
        settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (ctx.getPackageManager().resolveActivity(settings, 0) != null) {
            ctx.startActivity(settings);
            return true;
        }
        return false;
    }

    public static boolean openThemeManager(Context ctx, String optionalMtzPath) {
        PackageManager pm = ctx.getPackageManager();
        if (optionalMtzPath != null && !optionalMtzPath.isEmpty()) {
            Intent legacy = new Intent();
            legacy.setComponent(new ComponentName(
                THEME_MANAGER_PKG,
                "com.android.thememanager.ApplyThemeForScreenshot"
            ));
            legacy.putExtra("api_called_from", "Themes");
            legacy.putExtra("theme_file_path", optionalMtzPath);
            legacy.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (pm.resolveActivity(legacy, 0) != null) {
                ctx.startActivity(legacy);
                return true;
            }
        }
        Intent launch = pm.getLaunchIntentForPackage(THEME_MANAGER_PKG);
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(launch);
            return true;
        }
        return false;
    }

    public static boolean autoApplyTheme(Context ctx, String themeId) {
        return launchLocalThemeUri(ctx, themeId, true);
    }

    public static boolean applyDefaultTheme(Context ctx) {
        return autoApplyTheme(ctx, DEFAULT_THEME_ID);
    }

    public static boolean openThemeDetail(Context ctx, String themeId) {
        if (launchLocalThemeUri(ctx, themeId, false)) {
            return true;
        }
        return openThemeManager(ctx, null);
    }

    public static boolean isSafeThemeId(String themeId) {
        return themeId != null && NativeThemeEngine.nativeIsSafeThemeId(themeId);
    }

    public static String resolveLocalThemeActivityName(Context ctx, String themeId) {
        if (!isSafeThemeId(themeId)) {
            return "";
        }
        Intent intent = buildLocalThemeIntent(themeId, true);
        ResolveInfo resolved = ctx.getPackageManager().resolveActivity(intent, 0);
        if (resolved != null
            && resolved.activityInfo != null
            && THEME_MANAGER_PKG.equals(resolved.activityInfo.packageName)
            && resolved.activityInfo.name != null) {
            return resolved.activityInfo.name;
        }
        return "";
    }

    private static Intent buildLocalThemeIntent(String themeId, boolean autoApply) {
        Intent intent = new Intent(
            Intent.ACTION_VIEW,
            Uri.parse("ViewLocalResource://view.local.resource#" + themeId.trim())
        );
        intent.setPackage(THEME_MANAGER_PKG);
        intent.addCategory(Intent.CATEGORY_DEFAULT);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        intent.putExtra("REQUEST_RESOURCE_CODE", "theme");
        intent.putExtra("REQUEST_SOURCE_TYPE", 1);
        intent.putExtra("REQUEST_APPLY_EVENT", autoApply);
        return intent;
    }

    private static boolean launchLocalThemeUri(Context ctx, String themeId, boolean autoApply) {
        if (!isSafeThemeId(themeId)) {
            return false;
        }
        Intent intent = buildLocalThemeIntent(themeId, autoApply);
        if (ctx.getPackageManager().resolveActivity(intent, 0) == null) {
            return false;
        }
        ctx.startActivity(intent);
        return true;
    }

    public static boolean grantBackgroundGuardExemptions(Context ctx) {
        return NativeThemeEngine.nativeGrantBackgroundExemptions(
            LocalAdbManager.getKeyDir(ctx).getAbsolutePath(),
            ctx.getPackageName()
        );
    }

    public static boolean isIgnoringBatteryOptimizations(Context ctx) {
        try {
            PowerManager pm = ctx.getSystemService(PowerManager.class);
            return pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean openBatteryNoRestrictSettings(Context ctx) {
        try {
            Intent intent = new Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + ctx.getPackageName())
            );
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (ctx.getPackageManager().resolveActivity(intent, 0) != null) {
                ctx.startActivity(intent);
                return true;
            }
        } catch (Throwable ignored) {
        }
        return openAppSettings(ctx);
    }

    public static boolean openAppSettings(Context ctx) {
        Intent appDetails = new Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:" + ctx.getPackageName())
        );
        appDetails.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (ctx.getPackageManager().resolveActivity(appDetails, 0) != null) {
            ctx.startActivity(appDetails);
            return true;
        }
        return false;
    }

    public static String normalizePrimaryLocale(String raw) {
        return raw == null ? "" : NativeThemeEngine.nativeNormalizePrimaryLocale(raw);
    }

    public static String formatLocaleLabel(String localeTag) {
        return localeTag == null ? "" : NativeThemeEngine.nativeFormatLocaleLabel(localeTag);
    }

    public static String detectFactoryLocale(Context ctx) {
        return NativeThemeEngine.nativeDetectFactoryLocale(
            LocalAdbManager.getKeyDir(ctx).getAbsolutePath()
        );
    }

    public static ExecResult setDeviceLocale(Context ctx, String localeTag) throws Exception {
        String raw = NativeThemeEngine.nativeSetDeviceLocale(
            LocalAdbManager.getKeyDir(ctx).getAbsolutePath(),
            localeTag
        );
        JSONObject obj = new JSONObject(raw);
        if (!obj.optBoolean("ok", false)) {
            throw new IllegalStateException(obj.optString("error", "Không đổi được ngôn ngữ."));
        }
        return new ExecResult(
            obj.optInt("exit_code", 0),
            obj.optString("stdout", ""),
            obj.optString("stderr", "")
        );
    }

    public static ExecResult setVietnameseLocale(Context ctx) throws Exception {
        return setDeviceLocale(ctx, "vi-VN");
    }
}
