package dev.hypervh.mi;

import android.app.WallpaperManager;
import android.content.ComponentName;
import android.content.Context;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.ImageReader;
import android.os.Looper;
import android.view.Surface;
import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

public final class SilentThemeRunner {
    private static final String THEME_MANAGER_PKG = "com.android.thememanager";
    private static final String WALLPAPER_PKG = "com.miui.miwallpaper";
    private static final String IMAGE_WALLPAPER_CLS =
        "com.miui.miwallpaper.wallpaperservice.ImageWallpaper";
    private static final String THEME_RUNTIME_DIR = "/data/system/theme";
    private static final String[] CRITICAL_PROBES = {
        "com.android.settings",
        "com.android.systemui",
        "framework-miui-res"
    };
    private static final String[] RESET_PROBES = {
        "com.android.settings",
        "com.android.systemui",
        "framework-miui-res",
        "framework-res"
    };

    private static final Pattern SAFE_THEME_ID = Pattern.compile("^[0-9A-Fa-f-]{1,64}$");
    private static final Pattern SAFE_COMPONENT = Pattern.compile("^[A-Za-z0-9_.$]{1,192}$");

    private static final int FLAG_PUBLIC = 1;
    private static final int FLAG_OWN_CONTENT_ONLY = 1 << 3;
    private static final int FLAG_SUPPORTS_TOUCH = 1 << 6;
    private static final int FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    private static final int FLAG_TRUSTED = 1 << 10;
    private static final int FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    private static final int FLAG_ALWAYS_UNLOCKED = 1 << 12;
    private static final int FLAG_STEAL_TOP_FOCUS_DISABLED = 1 << 16;

    private static final int[] FLAG_CANDIDATES = {
        FLAG_PUBLIC | FLAG_OWN_CONTENT_ONLY | FLAG_SUPPORTS_TOUCH
            | FLAG_DESTROY_CONTENT_ON_REMOVAL | FLAG_TRUSTED
            | FLAG_OWN_DISPLAY_GROUP | FLAG_ALWAYS_UNLOCKED
            | FLAG_STEAL_TOP_FOCUS_DISABLED,
        FLAG_PUBLIC | FLAG_OWN_CONTENT_ONLY | FLAG_SUPPORTS_TOUCH
            | FLAG_DESTROY_CONTENT_ON_REMOVAL | FLAG_TRUSTED
            | FLAG_OWN_DISPLAY_GROUP | FLAG_ALWAYS_UNLOCKED,
        FLAG_PUBLIC | FLAG_OWN_CONTENT_ONLY | FLAG_SUPPORTS_TOUCH
            | FLAG_DESTROY_CONTENT_ON_REMOVAL | FLAG_TRUSTED,
        FLAG_PUBLIC | FLAG_OWN_CONTENT_ONLY | FLAG_DESTROY_CONTENT_ON_REMOVAL,
        FLAG_PUBLIC | FLAG_OWN_CONTENT_ONLY
    };

    private static final long APPLY_TIMEOUT_MS = 18_000L;
    private static final long POLL_STEP_MS = 300L;
    private static final long SETTLE_MS = 2_000L;

    private SilentThemeRunner() {}

    public static void main(String[] args) {
        int exitCode = 1;
        VirtualDisplay virtualDisplay = null;
        ImageReader imageReader = null;
        int displayId = -1;
        try {
            if (args == null || args.length < 2) {
                System.out.println("SILENT_APPLY_FAIL:missing_args");
                return;
            }
            String mode = args[0] != null ? args[0].trim() : "";
            String themeId = args[1] != null ? args[1].trim() : "";
            String activity = (args.length >= 3 && args[2] != null) ? args[2].trim() : "";

            if (!"apply".equals(mode) && !"reset".equals(mode)) {
                System.out.println("SILENT_APPLY_FAIL:invalid_mode");
                return;
            }
            if (!isSafeThemeId(themeId)) {
                System.out.println("SILENT_APPLY_FAIL:invalid_theme_id");
                return;
            }
            if (!activity.isEmpty() && !SAFE_COMPONENT.matcher(activity).matches()) {
                activity = "";
            }

            prepareMainLooperCompat();
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object at = atCls.getMethod("systemMain").invoke(null);
            Context sysCtx = (Context) atCls.getMethod("getSystemContext").invoke(at);
            Context shellCtx = sysCtx.createPackageContext("com.android.shell", 0);
            DisplayManager dm = shellCtx.getSystemService(DisplayManager.class);
            if (dm == null) {
                System.out.println("SILENT_APPLY_FAIL:no_display_manager");
                return;
            }

            imageReader = ImageReader.newInstance(720, 1280, PixelFormat.RGBA_8888, 2);
            Surface surface = imageReader.getSurface();
            virtualDisplay = createOffscreenDisplay(dm, surface);
            if (virtualDisplay == null || virtualDisplay.getDisplay() == null) {
                System.out.println("SILENT_APPLY_FAIL:create_display_failed");
                return;
            }

            displayId = virtualDisplay.getDisplay().getDisplayId();
            long[] beforeMtimes = snapshotCriticalMtimes();

            String targetFlag = activity.isEmpty()
                ? "-p '" + THEME_MANAGER_PKG + "'"
                : "-n '" + THEME_MANAGER_PKG + "/" + activity + "'";
            String startCmd = "am start --display " + displayId
                + " -a android.intent.action.VIEW"
                + " -c android.intent.category.DEFAULT"
                + " -d 'ViewLocalResource://view.local.resource#" + themeId + "'"
                + " " + targetFlag
                + " -f 0x18008000"
                + " --es REQUEST_RESOURCE_CODE theme"
                + " --ei REQUEST_SOURCE_TYPE 1"
                + " --ez REQUEST_APPLY_EVENT true";
            String amOut = runShell(startCmd);
            if (amOut.contains("Error:") || amOut.contains("Exception")) {
                System.out.println("SILENT_APPLY_FAIL:am_start_error");
                return;
            }

            boolean done = "reset".equals(mode)
                ? waitForResetComplete()
                : waitForApplyComplete(beforeMtimes);

            if (done) {
                Thread.sleep(SETTLE_MS);
                healDeadWallpaperIfNeeded(shellCtx);
                System.out.println("SILENT_APPLY_OK");
                exitCode = 0;
            } else {
                System.out.println("SILENT_APPLY_FAIL:timeout");
            }
        } catch (Throwable t) {
            System.out.println("SILENT_APPLY_FAIL:" + t.getClass().getSimpleName());
        } finally {
            if (displayId > 0) {
                try {
                    runShell("input -d " + displayId + " keyevent 4");
                    Thread.sleep(250L);
                } catch (Throwable ignored) {
                }
            }
            if (virtualDisplay != null) {
                try {
                    virtualDisplay.release();
                } catch (Throwable ignored) {
                }
            }
            if (imageReader != null) {
                try {
                    imageReader.close();
                } catch (Throwable ignored) {
                }
            }
            System.out.flush();
            System.exit(exitCode);
        }
    }

    private static VirtualDisplay createOffscreenDisplay(DisplayManager dm, Surface surface) {
        for (int flags : FLAG_CANDIDATES) {
            try {
                VirtualDisplay vd = createVirtualDisplayCompat(dm, surface, flags);
                if (vd != null) {
                    return vd;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    @SuppressWarnings("deprecation")
    private static void prepareMainLooperCompat() {
        Looper.prepareMainLooper();
    }

    @SuppressWarnings("deprecation")
    private static VirtualDisplay createVirtualDisplayCompat(
        DisplayManager dm,
        Surface surface,
        int flags
    ) {
        return dm.createVirtualDisplay("hypervh_silent", 720, 1280, 320, surface, flags);
    }

    private static boolean isSafeThemeId(String id) {
        if (!SAFE_THEME_ID.matcher(id).matches()) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            if (id.charAt(i) != '-') {
                return true;
            }
        }
        return false;
    }

    private static long[] snapshotCriticalMtimes() {
        long[] out = new long[CRITICAL_PROBES.length];
        File dir = new File(THEME_RUNTIME_DIR);
        for (int i = 0; i < CRITICAL_PROBES.length; i++) {
            File f = new File(dir, CRITICAL_PROBES[i]);
            out[i] = (f.isFile() && f.length() > 0L) ? f.lastModified() : -1L;
        }
        return out;
    }

    private static boolean waitForApplyComplete(long[] beforeMtimes) throws InterruptedException {
        File dir = new File(THEME_RUNTIME_DIR);
        long deadline = System.currentTimeMillis() + APPLY_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(POLL_STEP_MS);
            int present = 0;
            boolean updated = false;
            for (int i = 0; i < CRITICAL_PROBES.length; i++) {
                File f = new File(dir, CRITICAL_PROBES[i]);
                if (f.isFile() && f.length() > 0L) {
                    present++;
                    long mtime = f.lastModified();
                    if (beforeMtimes[i] <= 0L || mtime != beforeMtimes[i]) {
                        updated = true;
                    }
                }
            }
            if (present >= 2 && updated) {
                return true;
            }
        }
        return false;
    }

    private static boolean waitForResetComplete() throws InterruptedException {
        File dir = new File(THEME_RUNTIME_DIR);
        long deadline = System.currentTimeMillis() + APPLY_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(POLL_STEP_MS);
            boolean anyPresent = false;
            for (String probe : RESET_PROBES) {
                File f = new File(dir, probe);
                if (f.isFile() && f.length() > 0L) {
                    anyPresent = true;
                    break;
                }
            }
            if (!anyPresent) {
                return true;
            }
        }
        return false;
    }

    private static void healDeadWallpaperIfNeeded(Context shellCtx) {
        try {
            String wpDump = runShell("dumpsys wallpaper");
            boolean engineDead = wpDump.contains("mEngine=null")
                && wpDump.contains(IMAGE_WALLPAPER_CLS);
            String svcDump = runShell("dumpsys activity service " + WALLPAPER_PKG);
            boolean badDefaultType = hasInvalidDefaultWallpaperType(svcDump);
            if (!engineDead && !badDefaultType) {
                return;
            }

            runShell(
                "wp=$(settings get secure flag_lock_wallpaper_type 2>/dev/null | tr -d '\\r\\n'); "
                    + "case \"$wp\" in ''|null|image|video|dark|sensor|default) ;; "
                    + "*) settings put secure flag_lock_wallpaper_type image 2>/dev/null || true ;; esac; "
                    + "am force-stop " + WALLPAPER_PKG + " 2>/dev/null || true"
            );
            Thread.sleep(500L);

            String afterStop = runShell("dumpsys wallpaper");
            if (!afterStop.contains("mEngine=null")) {
                return;
            }
            WallpaperManager wm = WallpaperManager.getInstance(shellCtx);
            if (wm == null) {
                return;
            }
            try {
                Method setComp = WallpaperManager.class.getMethod(
                    "setWallpaperComponent",
                    ComponentName.class
                );
                setComp.invoke(wm, new ComponentName(WALLPAPER_PKG, IMAGE_WALLPAPER_CLS));
                Thread.sleep(500L);
            } catch (Throwable ignored) {
            }
            String afterRebind = runShell("dumpsys wallpaper");
            if (afterRebind.contains("mEngine=null")) {
                wm.clear(WallpaperManager.FLAG_SYSTEM | WallpaperManager.FLAG_LOCK);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean hasInvalidDefaultWallpaperType(String svcDump) {
        if (svcDump == null || svcDump.isEmpty()) {
            return false;
        }
        String marker = "defaultWallpaperType = ";
        int idx = svcDump.indexOf(marker);
        if (idx < 0) {
            return false;
        }
        int start = idx + marker.length();
        int end = svcDump.indexOf('\n', start);
        String val = (end >= 0 ? svcDump.substring(start, end) : svcDump.substring(start)).trim();
        return !val.isEmpty()
            && !"image".equals(val)
            && !"video".equals(val)
            && !"dark".equals(val)
            && !"sensor".equals(val);
    }

    private static String runShell(String cmd) throws Exception {
        Process p = new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
        byte[] bytes = p.getInputStream().readAllBytes();
        p.waitFor();
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
