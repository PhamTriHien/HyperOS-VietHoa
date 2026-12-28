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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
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
    private static final long POLL_STEP_MS = 100L;
    private static final long SETTLE_MS = 800L;
    private static final long CMD_TIMEOUT_MS = 2_500L;
    private static final int VD_WIDTH = 360;
    private static final int VD_HEIGHT = 640;
    private static final int VD_DPI = 160;

    private static final class OffscreenDisplay {
        final VirtualDisplay display;
        final boolean destroysOnRemoval;

        OffscreenDisplay(VirtualDisplay display, boolean destroysOnRemoval) {
            this.display = display;
            this.destroysOnRemoval = destroysOnRemoval;
        }
    }

    private SilentThemeRunner() {}

    public static void main(String[] args) {
        int exitCode = 1;
        VirtualDisplay virtualDisplay = null;
        ImageReader imageReader = null;
        int displayId = -1;
        boolean destroysOnRemoval = false;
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

            imageReader = ImageReader.newInstance(VD_WIDTH, VD_HEIGHT, PixelFormat.RGBA_8888, 1);
            Surface surface = imageReader.getSurface();
            OffscreenDisplay offscreen = createOffscreenDisplay(dm, surface);
            if (offscreen == null || offscreen.display == null || offscreen.display.getDisplay() == null) {
                System.out.println("SILENT_APPLY_FAIL:create_display_failed");
                return;
            }
            virtualDisplay = offscreen.display;
            destroysOnRemoval = offscreen.destroysOnRemoval;

            displayId = virtualDisplay.getDisplay().getDisplayId();
            long[] beforeMtimes = snapshotCriticalMtimes();

            List<String> amArgs = new ArrayList<>();
            amArgs.add("am");
            amArgs.add("start");
            amArgs.add("--display");
            amArgs.add(Integer.toString(displayId));
            amArgs.add("-a");
            amArgs.add("android.intent.action.VIEW");
            amArgs.add("-c");
            amArgs.add("android.intent.category.DEFAULT");
            amArgs.add("-d");
            amArgs.add("ViewLocalResource://view.local.resource#" + themeId);
            if (activity.isEmpty()) {
                amArgs.add("-p");
                amArgs.add(THEME_MANAGER_PKG);
            } else {
                amArgs.add("-n");
                amArgs.add(THEME_MANAGER_PKG + "/" + activity);
            }
            amArgs.add("-f");
            amArgs.add("0x18008000");
            amArgs.add("--es");
            amArgs.add("REQUEST_RESOURCE_CODE");
            amArgs.add("theme");
            amArgs.add("--ei");
            amArgs.add("REQUEST_SOURCE_TYPE");
            amArgs.add("1");
            amArgs.add("--ez");
            amArgs.add("REQUEST_APPLY_EVENT");
            amArgs.add("true");

            String amOut = runCommand(amArgs, 6_000L);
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
            if (displayId > 0 && !destroysOnRemoval) {
                try {
                    runCommand(List.of("input", "-d", Integer.toString(displayId), "keyevent", "4"), 1_500L);
                    Thread.sleep(200L);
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

    private static OffscreenDisplay createOffscreenDisplay(DisplayManager dm, Surface surface) {
        for (int flags : FLAG_CANDIDATES) {
            try {
                VirtualDisplay vd = createVirtualDisplayCompat(dm, surface, flags);
                if (vd != null) {
                    boolean destroys = (flags & FLAG_DESTROY_CONTENT_ON_REMOVAL) != 0;
                    return new OffscreenDisplay(vd, destroys);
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
        return dm.createVirtualDisplay("hypervh_silent", VD_WIDTH, VD_HEIGHT, VD_DPI, surface, flags);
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
            String wpDump = runCommand(List.of("dumpsys", "wallpaper"), CMD_TIMEOUT_MS);
            boolean engineDead = wpDump.contains("mEngine=null")
                && wpDump.contains(IMAGE_WALLPAPER_CLS);
            if (!engineDead) {
                return;
            }

            String curType = runCommand(
                List.of("settings", "get", "secure", "flag_lock_wallpaper_type"),
                CMD_TIMEOUT_MS
            ).trim();
            if (!curType.isEmpty()
                && !"null".equals(curType)
                && !"image".equals(curType)
                && !"video".equals(curType)
                && !"dark".equals(curType)
                && !"sensor".equals(curType)
                && !"default".equals(curType)) {
                runCommand(
                    List.of("settings", "put", "secure", "flag_lock_wallpaper_type", "image"),
                    CMD_TIMEOUT_MS
                );
            }
            runCommand(List.of("am", "force-stop", WALLPAPER_PKG), CMD_TIMEOUT_MS);
            Thread.sleep(400L);

            String afterStop = runCommand(List.of("dumpsys", "wallpaper"), CMD_TIMEOUT_MS);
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
                Thread.sleep(400L);
            } catch (Throwable ignored) {
            }
            String afterRebind = runCommand(List.of("dumpsys", "wallpaper"), CMD_TIMEOUT_MS);
            if (afterRebind.contains("mEngine=null")) {
                wm.clear(WallpaperManager.FLAG_SYSTEM | WallpaperManager.FLAG_LOCK);
            }
        } catch (Throwable ignored) {
        }
    }

    private static String runCommand(List<String> cmd, long timeoutMs) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        final byte[][] holder = new byte[1][];
        Thread reader = new Thread(() -> {
            try {
                holder[0] = p.getInputStream().readAllBytes();
            } catch (Throwable ignored) {
                holder[0] = new byte[0];
            }
        });
        reader.setDaemon(true);
        reader.start();
        if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            p.destroyForcibly();
            return "";
        }
        reader.join(500L);
        return holder[0] != null ? new String(holder[0], StandardCharsets.UTF_8) : "";
    }
}
