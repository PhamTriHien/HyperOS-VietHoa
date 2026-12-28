package dev.hypervh.mi;

import android.app.WallpaperManager;
import android.content.ComponentName;
import android.content.Context;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;
import java.io.File;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class SilentThemeRunner {
    private static final String THEME_MANAGER_PKG = "com.android.thememanager";
    private static final String THEME_DETAIL_ACTIVITY = "ThemeDetailActivity";
    private static final String MIX_BUTTON_ID = "app:id/operation_btn_1";
    private static final String WALLPAPER_PKG = "com.miui.miwallpaper";
    private static final String IMAGE_WALLPAPER_CLS =
        "com.miui.miwallpaper.wallpaperservice.ImageWallpaper";
    private static final String THEME_RUNTIME_DIR = "/data/system/theme";

    private static final String[] CRITICAL_PROBES = {
        "com.android.settings",
        "com.android.systemui",
        "com.miui.securitycenter"
    };
    private static final String[] RESET_PROBES = {
        "com.android.settings",
        "com.android.systemui",
        "miui.systemui.plugin",
        "com.miui.securitycenter",
        "framework-miui-res",
        "framework-res"
    };

    private static final Pattern SAFE_THEME_ID = Pattern.compile("^[0-9A-Fa-f-]{1,64}$");
    private static final Pattern SAFE_COMPONENT = Pattern.compile("^[A-Za-z0-9_.$]{1,192}$");
    private static final Pattern VIEW_BOUNDS =
        Pattern.compile("\\s(-?\\d+),(-?\\d+)-(-?\\d+),(-?\\d+)[\\s}]");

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

    private static final long MIX_BTN_TIMEOUT_MS = 6_000L;
    private static final long APPLY_TIMEOUT_MS = 18_000L;
    private static final long RETRY_TAP_AFTER_MS = 2_500L;
    private static final long POLL_STEP_MS = 100L;
    private static final long DIALOG_ANIM_SETTLE_MS = 180L;
    private static final long SETTLE_MS = 450L;
    private static final long CMD_TIMEOUT_MS = 3_500L;

    private static final int DEFAULT_VD_WIDTH = 1080;
    private static final int DEFAULT_VD_HEIGHT = 2400;
    private static final int DEFAULT_VD_DPI = 440;
    // Measured from ThemeManager ApplyMixDialog layout on 1280x2772 @ 438dpi:
    // Apply button center = 62dp from bottom; System elements checkbox = 165dp above button at x=79%.
    private static final float FALLBACK_APPLY_BOTTOM_DP = 62f;
    private static final float SYSTEM_CHECKBOX_ABOVE_APPLY_DP = 165f;
    private static final float SYSTEM_CHECKBOX_X_RATIO = 0.79f;

    private static final class DisplaySpec {
        final int width;
        final int height;
        final int dpi;

        DisplaySpec(int width, int height, int dpi) {
            this.width = width;
            this.height = height;
            this.dpi = dpi;
        }

        int dp(float value) {
            return Math.round(value * dpi / 160f);
        }
    }

    private static final class OffscreenDisplay {
        final VirtualDisplay display;
        final boolean destroysOnRemoval;

        OffscreenDisplay(VirtualDisplay display, boolean destroysOnRemoval) {
            this.display = display;
            this.destroysOnRemoval = destroysOnRemoval;
        }
    }

    private static final class MixTargets {
        final int applyX;
        final int applyY;
        final boolean systemChecked;
        final boolean detectedFromFrame;

        MixTargets(int applyX, int applyY, boolean systemChecked, boolean detectedFromFrame) {
            this.applyX = applyX;
            this.applyY = applyY;
            this.systemChecked = systemChecked;
            this.detectedFromFrame = detectedFromFrame;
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

            DisplaySpec spec = resolveNativeDisplaySpec(dm, shellCtx);
            imageReader = ImageReader.newInstance(spec.width, spec.height, PixelFormat.RGBA_8888, 2);
            Surface surface = imageReader.getSurface();
            OffscreenDisplay offscreen = createOffscreenDisplay(dm, surface, spec);
            if (offscreen == null || offscreen.display == null || offscreen.display.getDisplay() == null) {
                System.out.println("SILENT_APPLY_FAIL:create_display_failed");
                return;
            }
            virtualDisplay = offscreen.display;
            destroysOnRemoval = offscreen.destroysOnRemoval;
            displayId = virtualDisplay.getDisplay().getDisplayId();

            long[] beforeMtimes = snapshotCriticalMtimes();
            boolean done;
            if ("0".equals(themeId)) {
                if (!startThemeDetail(displayId, themeId, activity, true)) {
                    System.out.println("SILENT_APPLY_FAIL:am_start_error");
                    return;
                }
                done = waitForResetComplete(APPLY_TIMEOUT_MS, -1, 0, 0);
            } else {
                done = executeSystemOnlyMixApply(
                    mode,
                    themeId,
                    activity,
                    displayId,
                    spec,
                    imageReader,
                    beforeMtimes
                );
            }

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

    private static boolean executeSystemOnlyMixApply(
        String mode,
        String themeId,
        String activity,
        int displayId,
        DisplaySpec spec,
        ImageReader imageReader,
        long[] beforeMtimes
    ) throws Exception {
        if (!startThemeDetail(displayId, themeId, activity, false)) {
            return false;
        }

        boolean mixDialogReady = false;
        boolean everFoundMixBtn = false;
        long openDeadline = System.currentTimeMillis() + MIX_BTN_TIMEOUT_MS;
        while (System.currentTimeMillis() < openDeadline) {
            Thread.sleep(250L);
            int[] mixBtn = findViewCenterInActivityTop(
                runCommand(List.of("dumpsys", "activity", "top"), CMD_TIMEOUT_MS),
                displayId,
                MIX_BUTTON_ID
            );
            if (mixBtn == null) {
                continue;
            }
            everFoundMixBtn = true;
            tap(displayId, mixBtn[0], mixBtn[1]);
            if (waitForMixDialogReady(displayId, 900L)) {
                mixDialogReady = true;
                break;
            }
        }

        if (!mixDialogReady) {
            if (!everFoundMixBtn && "apply".equals(mode)
                && startThemeDetail(displayId, themeId, activity, true)) {
                return waitForApplyComplete(beforeMtimes, APPLY_TIMEOUT_MS, -1, 0, 0);
            }
            return false;
        }
        Thread.sleep(DIALOG_ANIM_SETTLE_MS);

        MixTargets targets = detectMixTargets(imageReader, spec);
        if (targets.detectedFromFrame && !targets.systemChecked) {
            int checkX = Math.round(spec.width * SYSTEM_CHECKBOX_X_RATIO);
            int checkY = Math.max(0, targets.applyY - spec.dp(SYSTEM_CHECKBOX_ABOVE_APPLY_DP));
            tap(displayId, checkX, checkY);
            Thread.sleep(220L);
            targets = detectMixTargets(imageReader, spec);
        }

        tap(displayId, targets.applyX, targets.applyY);
        if ("reset".equals(mode)) {
            return waitForResetComplete(APPLY_TIMEOUT_MS, displayId, targets.applyX, targets.applyY);
        }
        return waitForApplyComplete(beforeMtimes, APPLY_TIMEOUT_MS, displayId, targets.applyX, targets.applyY);
    }

    private static boolean startThemeDetail(
        int displayId,
        String themeId,
        String activity,
        boolean autoApply
    ) throws Exception {
        List<String> amArgs = new ArrayList<>();
        amArgs.add("am");
        amArgs.add("start");
        amArgs.add("-W");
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
        if (autoApply) {
            amArgs.add("--ez");
            amArgs.add("REQUEST_APPLY_EVENT");
            amArgs.add("true");
        }
        String amOut = runCommand(amArgs, 6_000L);
        return !amOut.contains("Error:") && !amOut.contains("Exception");
    }

    private static int[] findViewCenterInActivityTop(String dump, int displayId, String viewIdToken) {
        if (dump == null || dump.isEmpty()) {
            return null;
        }
        String displayNeedle = "displayId=" + displayId + "(";
        boolean inTargetActivity = false;
        boolean inViewHierarchy = false;
        Deque<int[]> ancestors = new ArrayDeque<>();

        for (String line : dump.split("\n")) {
            if (line.startsWith("  ACTIVITY ")) {
                inTargetActivity = line.contains(THEME_DETAIL_ACTIVITY) && line.contains(displayNeedle);
                inViewHierarchy = false;
                ancestors.clear();
                continue;
            }
            if (!inTargetActivity) {
                continue;
            }
            if (line.contains("View Hierarchy:")) {
                inViewHierarchy = true;
                ancestors.clear();
                continue;
            }
            if (!inViewHierarchy) {
                continue;
            }
            if (line.trim().isEmpty()
                || line.startsWith("  Looper")
                || line.startsWith("  Local FragmentActivity")) {
                inViewHierarchy = false;
                ancestors.clear();
                continue;
            }

            int indent = 0;
            while (indent < line.length() && line.charAt(indent) == ' ') {
                indent++;
            }
            Matcher m = VIEW_BOUNDS.matcher(line);
            if (!m.find()) {
                continue;
            }
            int l = Integer.parseInt(m.group(1));
            int t = Integer.parseInt(m.group(2));
            int r = Integer.parseInt(m.group(3));
            int b = Integer.parseInt(m.group(4));

            while (!ancestors.isEmpty() && ancestors.peek()[0] >= indent) {
                ancestors.pop();
            }
            int parentX = ancestors.isEmpty() ? 0 : ancestors.peek()[1];
            int parentY = ancestors.isEmpty() ? 0 : ancestors.peek()[2];
            int absL = parentX + l;
            int absT = parentY + t;
            int absR = parentX + r;
            int absB = parentY + b;

            if (line.contains(viewIdToken) && !line.contains("G.E") && !line.contains("GFE")) {
                int w = absR - absL;
                int h = absB - absT;
                if (w > 10 && h > 10) {
                    return new int[]{(absL + absR) / 2, (absT + absB) / 2};
                }
            }
            ancestors.push(new int[]{indent, absL, absT});
        }
        return null;
    }

    private static boolean waitForMixDialogReady(int displayId, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (isMixDialogVisible(displayId)) {
                return true;
            }
            Thread.sleep(POLL_STEP_MS);
        }
        return false;
    }

    private static boolean isMixDialogVisible(int displayId) throws Exception {
        String winDump = runCommand(List.of("dumpsys", "window", "windows"), CMD_TIMEOUT_MS);
        if (winDump == null || winDump.isEmpty()) {
            return false;
        }
        String displayNeedle = "mDisplayId=" + displayId + " ";
        boolean inTargetWin = false;
        boolean isAppDialog = false;
        boolean isThemePkg = false;
        boolean hasSurface = false;
        boolean ready = false;

        for (String line : winDump.split("\n")) {
            if (line.startsWith("  Window #")) {
                if (inTargetWin && isAppDialog && isThemePkg && hasSurface && ready) {
                    return true;
                }
                inTargetWin = false;
                isAppDialog = false;
                isThemePkg = false;
                hasSurface = false;
                ready = false;
                continue;
            }
            if (line.contains(displayNeedle)) {
                inTargetWin = true;
            }
            if (!inTargetWin) {
                continue;
            }
            if (line.contains("ty=APPLICATION ") && !line.contains("ty=BASE_APPLICATION")) {
                isAppDialog = true;
            }
            if (line.contains(THEME_MANAGER_PKG)) {
                isThemePkg = true;
            }
            if (line.contains("mHasSurface=true")) {
                hasSurface = true;
            }
            if (line.contains("isReadyForDisplay()=true")) {
                ready = true;
            }
        }
        return inTargetWin && isAppDialog && isThemePkg && hasSurface && ready;
    }

    private static MixTargets detectMixTargets(ImageReader imageReader, DisplaySpec spec) {
        int fallbackX = spec.width / 2;
        int fallbackY = Math.max(0, spec.height - spec.dp(FALLBACK_APPLY_BOTTOM_DP));
        try (Image image = imageReader.acquireLatestImage()) {
            if (image == null) {
                return new MixTargets(fallbackX, fallbackY, true, false);
            }
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int w = Math.min(spec.width, image.getWidth());
            int h = Math.min(spec.height, image.getHeight());
            int minBtnWidth = (int) (w * 0.40f);
            int yStart = (int) (h * 0.35f);
            int step = 2;

            int btnMinY = Integer.MAX_VALUE;
            int btnMaxY = -1;
            int btnMinX = Integer.MAX_VALUE;
            int btnMaxX = -1;

            for (int y = yStart; y < h; y += step) {
                int rowBase = y * rowStride;
                int rowMinX = Integer.MAX_VALUE;
                int rowMaxX = -1;
                for (int x = 0; x < w; x += step) {
                    int off = rowBase + x * pixelStride;
                    int r = buf.get(off) & 0xFF;
                    int b = buf.get(off + 2) & 0xFF;
                    if (b > 190 && r < 100 && (b - r) > 100) {
                        if (x < rowMinX) {
                            rowMinX = x;
                        }
                        rowMaxX = x;
                    }
                }
                if (rowMaxX - rowMinX >= minBtnWidth) {
                    if (y < btnMinY) {
                        btnMinY = y;
                    }
                    btnMaxY = y;
                    if (rowMinX < btnMinX) {
                        btnMinX = rowMinX;
                    }
                    if (rowMaxX > btnMaxX) {
                        btnMaxX = rowMaxX;
                    }
                }
            }

            if (btnMaxY <= btnMinY || btnMaxX <= btnMinX) {
                return new MixTargets(fallbackX, fallbackY, true, false);
            }

            int applyX = (btnMinX + btnMaxX) / 2;
            int applyY = (btnMinY + btnMaxY) / 2;
            int checkScanTop = Math.max(yStart, applyY - spec.dp(280f));
            int checkScanBot = Math.max(checkScanTop, btnMinY - spec.dp(30f));
            int checkScanLeft = (int) (w * 0.55f);
            int blueCheckPixels = 0;

            for (int y = checkScanTop; y < checkScanBot; y += step) {
                int rowBase = y * rowStride;
                for (int x = checkScanLeft; x < w; x += step) {
                    int off = rowBase + x * pixelStride;
                    int r = buf.get(off) & 0xFF;
                    int b = buf.get(off + 2) & 0xFF;
                    if (b > 190 && r < 100 && (b - r) > 100) {
                        blueCheckPixels++;
                    }
                }
            }
            boolean systemChecked = blueCheckPixels >= 20;
            return new MixTargets(applyX, applyY, systemChecked, true);
        } catch (Throwable ignored) {
            return new MixTargets(fallbackX, fallbackY, true, false);
        }
    }

    private static void tap(int displayId, int x, int y) throws Exception {
        runCommand(
            List.of("input", "-d", Integer.toString(displayId), "tap", Integer.toString(x), Integer.toString(y)),
            CMD_TIMEOUT_MS
        );
    }

    private static DisplaySpec resolveNativeDisplaySpec(DisplayManager dm, Context shellCtx) {
        int width = DEFAULT_VD_WIDTH;
        int height = DEFAULT_VD_HEIGHT;
        int dpi = DEFAULT_VD_DPI;
        try {
            Display defaultDisplay = dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (defaultDisplay != null) {
                Display.Mode mode = defaultDisplay.getMode();
                if (mode != null) {
                    int mw = mode.getPhysicalWidth();
                    int mh = mode.getPhysicalHeight();
                    if (mw >= 320 && mw <= 4096 && mh >= 320 && mh <= 4096) {
                        width = mw;
                        height = mh;
                    }
                }
                Context displayCtx = shellCtx.createDisplayContext(defaultDisplay);
                DisplayMetrics metrics = displayCtx.getResources().getDisplayMetrics();
                if (metrics != null && metrics.densityDpi >= 120 && metrics.densityDpi <= 800) {
                    dpi = metrics.densityDpi;
                }
            }
        } catch (Throwable ignored) {
        }
        return new DisplaySpec(width, height, dpi);
    }

    private static OffscreenDisplay createOffscreenDisplay(
        DisplayManager dm,
        Surface surface,
        DisplaySpec spec
    ) {
        for (int flags : FLAG_CANDIDATES) {
            try {
                VirtualDisplay vd = createVirtualDisplayCompat(dm, surface, spec, flags);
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
        DisplaySpec spec,
        int flags
    ) {
        return dm.createVirtualDisplay(
            "hypervh_silent",
            spec.width,
            spec.height,
            spec.dpi,
            surface,
            flags
        );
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

    private static boolean waitForApplyComplete(
        long[] beforeMtimes,
        long timeoutMs,
        int retryDisplayId,
        int retryX,
        int retryY
    ) throws Exception {
        File dir = new File(THEME_RUNTIME_DIR);
        long start = System.currentTimeMillis();
        long deadline = start + timeoutMs;
        boolean retried = false;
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
            if (!retried
                && retryDisplayId > 0
                && System.currentTimeMillis() - start >= RETRY_TAP_AFTER_MS) {
                retried = true;
                if (isMixDialogVisible(retryDisplayId)) {
                    tap(retryDisplayId, retryX, retryY);
                }
            }
        }
        return false;
    }

    private static boolean waitForResetComplete(
        long timeoutMs,
        int retryDisplayId,
        int retryX,
        int retryY
    ) throws Exception {
        File dir = new File(THEME_RUNTIME_DIR);
        long start = System.currentTimeMillis();
        long deadline = start + timeoutMs;
        boolean retried = false;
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
            if (!retried
                && retryDisplayId > 0
                && System.currentTimeMillis() - start >= RETRY_TAP_AFTER_MS) {
                retried = true;
                if (isMixDialogVisible(retryDisplayId)) {
                    tap(retryDisplayId, retryX, retryY);
                }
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
