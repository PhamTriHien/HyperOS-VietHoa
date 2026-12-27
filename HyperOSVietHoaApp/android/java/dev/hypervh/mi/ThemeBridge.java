package dev.hypervh.mi;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import java.util.Locale;
import java.util.regex.Pattern;

public final class ThemeBridge {
    public static final String THEME_MANAGER_PKG = "com.android.thememanager";
    public static final String DEFAULT_THEME_ID = "0";
    private static final Pattern BCP47_PATTERN =
        Pattern.compile("^[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*$");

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

    public static ExecResult execPrivileged(Context ctx, String shellCommand) throws Exception {
        LocalAdbManager adb = LocalAdbManager.getInstance();
        LocalAdbManager.State adbState = adb.getState();
        if (adbState == LocalAdbManager.State.READY_TLS || adbState == LocalAdbManager.State.READY_TCP) {
            return adb.exec(ctx, shellCommand);
        }
        throw new IllegalStateException("Chưa kết nối Gỡ lỗi không dây hoặc Gỡ lỗi USB.");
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
            ResolveInfo resolved = pm.resolveActivity(legacy, 0);
            if (resolved != null) {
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

    private static boolean launchLocalThemeUri(Context ctx, String themeId, boolean autoApply) {
        if (themeId == null || themeId.trim().isEmpty()) {
            return false;
        }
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
        ResolveInfo resolved = ctx.getPackageManager().resolveActivity(intent, 0);
        if (resolved == null) {
            return false;
        }
        ctx.startActivity(intent);
        return true;
    }

    public static final class DeviceThemeProfile {
        public final int platform;
        public final String adapterVersion;

        public DeviceThemeProfile(int platform, String adapterVersion) {
            this.platform = platform;
            this.adapterVersion = adapterVersion;
        }
    }

    public static DeviceThemeProfile detectDeviceThemeProfile(Context ctx) {
        try {
            ExecResult r = execPrivileged(
                ctx,
                "echo \"$(getprop ro.mi.os.version.code)|$(getprop ro.miui.ui.version.code)\""
            );
            if (r.exitCode == 0 && r.stdout != null) {
                String line = r.stdout.trim();
                int sep = line.indexOf('|');
                if (sep >= 0) {
                    int osCode = parseIntSafe(line.substring(0, sep).trim());
                    int uiCode = parseIntSafe(line.substring(sep + 1).trim());
                    if (osCode > 0) {
                        return new DeviceThemeProfile(Math.min(14 + osCode, 17), osCode + ".0");
                    }
                    if (uiCode >= 12 && uiCode <= 17) {
                        return new DeviceThemeProfile(uiCode, "1.0");
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        int sdk = Build.VERSION.SDK_INT;
        if (sdk >= 36) {
            return new DeviceThemeProfile(17, "3.0");
        }
        if (sdk == 35) {
            return new DeviceThemeProfile(16, "2.0");
        }
        if (sdk == 34) {
            return new DeviceThemeProfile(15, "1.0");
        }
        return new DeviceThemeProfile(14, "1.0");
    }

    private static int parseIntSafe(String raw) {
        if (raw == null || raw.isEmpty()) {
            return 0;
        }
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    public static String normalizePrimaryLocale(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed)) {
            return "";
        }
        int comma = trimmed.indexOf(',');
        String first = (comma >= 0 ? trimmed.substring(0, comma) : trimmed).trim().replace('_', '-');
        if (!BCP47_PATTERN.matcher(first).matches()) {
            return "";
        }
        return first;
    }

    public static String formatLocaleLabel(String localeTag) {
        String norm = normalizePrimaryLocale(localeTag);
        if (norm.isEmpty()) {
            return localeTag == null ? "" : localeTag.trim();
        }
        String lower = norm.toLowerCase(Locale.ROOT);
        if (lower.equals("en-us") || lower.equals("en-gb") || lower.equals("en")) {
            return "Tiếng Anh (" + norm + ")";
        }
        if (lower.equals("zh-cn") || lower.equals("zh-hans") || lower.equals("zh")) {
            return "Tiếng Trung giản thể (" + norm + ")";
        }
        if (lower.equals("zh-tw") || lower.equals("zh-hk") || lower.equals("zh-hant")) {
            return "Tiếng Trung phồn thể (" + norm + ")";
        }
        if (lower.equals("vi-vn") || lower.equals("vi")) {
            return "Tiếng Việt (" + norm + ")";
        }
        return norm;
    }

    public static String detectCurrentLocale(Context ctx) {
        try {
            ExecResult r = execPrivileged(
                ctx,
                "echo \"$(settings get system system_locales)|$(getprop persist.sys.locale)|$(getprop ro.product.locale)\""
            );
            if (r.exitCode == 0 && r.stdout != null) {
                String[] parts = r.stdout.trim().split("\\|", -1);
                for (String p : parts) {
                    String norm = normalizePrimaryLocale(p);
                    if (!norm.isEmpty()) {
                        return norm;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    public static String detectFactoryLocale(Context ctx) {
        try {
            ExecResult r = execPrivileged(ctx, "getprop ro.product.locale");
            if (r.exitCode == 0 && r.stdout != null) {
                return normalizePrimaryLocale(r.stdout);
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    public static ExecResult setDeviceLocale(Context ctx, String localeTag) throws Exception {
        String safe = normalizePrimaryLocale(localeTag);
        if (safe.isEmpty()) {
            throw new IllegalArgumentException("Mã ngôn ngữ không hợp lệ.");
        }
        String cmd = "settings put system system_locales '" + safe + "'; "
            + "cmd locale set-device-locale '" + safe + "' 2>/dev/null || true; "
            + "setprop persist.sys.locale '" + safe + "' 2>/dev/null || true; "
            + "getprop persist.sys.locale";
        return execPrivileged(ctx, cmd);
    }

    public static ExecResult setVietnameseLocale(Context ctx) throws Exception {
        return setDeviceLocale(ctx, "vi-VN");
    }
}
