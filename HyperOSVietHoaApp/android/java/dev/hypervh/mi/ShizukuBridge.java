package dev.hypervh.mi;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import moe.shizuku.server.IRemoteProcess;
import moe.shizuku.server.IShizukuService;
import rikka.shizuku.Shizuku;

public final class ShizukuBridge {
    public static final String SHIZUKU_PKG = "moe.shizuku.privileged.api";
    public static final String THEME_MANAGER_PKG = "com.android.thememanager";
    public static final String GUARD_SERVICE_COMPONENT = "dev.hypervh.mi/dev.hypervh.mi.ThemeGuardService";
    public static final int REQUEST_CODE = 1001;

    public enum Status {
        READY_SHIZUKU,
        READY_ROOT,
        NEEDS_PERMISSION,
        NOT_RUNNING,
        NOT_INSTALLED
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

    private ShizukuBridge() {}

    public static boolean isShizukuInstalled(Context ctx) {
        try {
            ctx.getPackageManager().getPackageInfo(SHIZUKU_PKG, 0);
            return true;
        } catch (PackageManager.NameNotFoundException ignored) {
            return false;
        }
    }

    public static boolean isRootAvailable() {
        String[] candidates = {"/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su"};
        for (String p : candidates) {
            if (new File(p).exists()) {
                return true;
            }
        }
        return false;
    }

    public static Status getStatus(Context ctx) {
        if (Shizuku.pingBinder()) {
            try {
                if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                    return Status.READY_SHIZUKU;
                }
                return Status.NEEDS_PERMISSION;
            } catch (Throwable ignored) {
                return Status.NEEDS_PERMISSION;
            }
        }
        if (isRootAvailable()) {
            return Status.READY_ROOT;
        }
        return isShizukuInstalled(ctx) ? Status.NOT_RUNNING : Status.NOT_INSTALLED;
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        return bos.toString(StandardCharsets.UTF_8.name());
    }

    public static ExecResult execPrivileged(String shellCommand) throws Exception {
        if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            IBinder binder = Shizuku.getBinder();
            if (binder == null) {
                throw new IllegalStateException("Chưa kết nối được Shizuku");
            }
            IShizukuService service = IShizukuService.Stub.asInterface(binder);
            IRemoteProcess proc = service.newProcess(new String[]{"sh", "-c", shellCommand}, null, null);
            try {
                String out;
                String err;
                try (ParcelFileDescriptor outFd = proc.getInputStream();
                     InputStream outIn = new ParcelFileDescriptor.AutoCloseInputStream(outFd)) {
                    out = readAll(outIn);
                }
                try (ParcelFileDescriptor errFd = proc.getErrorStream();
                     InputStream errIn = new ParcelFileDescriptor.AutoCloseInputStream(errFd)) {
                    err = readAll(errIn);
                }
                int code = proc.waitFor();
                return new ExecResult(code, out, err);
            } finally {
                try {
                    proc.destroy();
                } catch (Throwable ignored) {
                }
            }
        }

        if (isRootAvailable()) {
            Process proc = Runtime.getRuntime().exec(new String[]{"su", "-c", shellCommand});
            String out = readAll(proc.getInputStream());
            String err = readAll(proc.getErrorStream());
            int code = proc.waitFor();
            return new ExecResult(code, out, err);
        }

        throw new IllegalStateException("Chưa có quyền Shizuku hoặc Root");
    }

    public static boolean openShizuku(Context ctx) {
        Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(SHIZUKU_PKG);
        if (launch == null) {
            return false;
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(launch);
        return true;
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

    public static ExecResult enableThemeGuard(Context ctx) throws Exception {
        String pkg = ctx.getPackageName();
        String svc = GUARD_SERVICE_COMPONENT;
        String cmd = "appops set " + pkg + " ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null || true; "
            + "cur=$(settings get secure enabled_accessibility_services 2>/dev/null || true); "
            + "case \":$cur:\" in "
            + "  *:\"" + svc + "\":*) ;; "
            + "  *) if [ -z \"$cur\" ] || [ \"$cur\" = \"null\" ]; then "
            + "       settings put secure enabled_accessibility_services '" + svc + "'; "
            + "     else "
            + "       settings put secure enabled_accessibility_services \"$cur:" + svc + "\"; "
            + "     fi ;; "
            + "esac; "
            + "settings put secure accessibility_enabled 1; "
            + "settings get secure enabled_accessibility_services";
        return execPrivileged(cmd);
    }

    public static ExecResult setVietnameseLocale() throws Exception {
        String cmd = "settings put system system_locales vi-VN; "
            + "cmd locale set-device-locale vi-VN 2>/dev/null || true; "
            + "setprop persist.sys.locale vi-VN 2>/dev/null || true; "
            + "getprop persist.sys.locale";
        return execPrivileged(cmd);
    }
}
