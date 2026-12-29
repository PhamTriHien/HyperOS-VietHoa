package dev.hypervh.mi;

public final class NativeThemeEngine {
    static {
        System.loadLibrary("hyper_vh");
    }

    private NativeThemeEngine() {}

    public static native String nativeInspectMtz(String mtzPath);

    public static native boolean nativeVerifySha256(String path, String expectedHex);

    public static native void nativeAdbSetDiscoveredPort(int port);

    public static native String nativeAdbGetState();

    public static native String nativeAdbProbeSession(String keyDir, int legacyCachedPort);

    public static native String nativeAdbRequestUsbAuth(String keyDir);

    public static native String nativeAdbExecSession(String keyDir, String command);

    public static native String nativeAdbPairSession(String keyDir, int port, String pairingCode);

    public static native boolean nativeIsSafeThemeId(String themeId);

    public static native String nativeNormalizePrimaryLocale(String raw);

    public static native String nativeFormatLocaleLabel(String tag);

    public static native String nativeDetectFactoryLocale(String keyDir);

    public static native String nativeSetDeviceLocale(String keyDir, String localeTag);

    public static native boolean nativeGrantBackgroundExemptions(String keyDir, String pkg);

    public static native void nativeGuardMigrateLegacy(String stateDir, String requestJson);

    public static native String nativeGuardGetState(String stateDir);

    public static native String nativeGuardResolveTargetThemeId(
        String stateDir,
        String bundledMtzPath
    );

    public static native boolean nativeGuardSetAutoKeep(String stateDir, boolean enabled);

    public static native boolean nativeGuardOnThemeInstalled(String stateDir, String themeId);

    public static native void nativeGuardOnStockReset(String stateDir);

    public static native void nativeGuardRecordApplyTriggered(String stateDir);

    public static native String nativeGuardInspectLive(String requestJson);

    public static native String nativeGuardPlanAlarm(String stateDir);

    public static native String nativeGuardPlanRuntimeSync(
        String stateDir,
        boolean fromBackground,
        boolean serviceRunningFg
    );

    public static native boolean nativeGuardMarkHealthy(String stateDir);

    public static native void nativeTrimMemory();

    public static native String nativeGuardPlanEvent(String stateDir, String action);

    public static native String nativeGuardBeginRestore(String requestJson);

    public static native String nativeGuardFinishDirectRestore(String requestJson);

    public static native String nativeGuardPrepareImmediateRestore(String requestJson);

    public static native String nativeInstallBundledTheme(String requestJson);

    public static native String nativeResetToStock(String requestJson);

    public static native void nativeUpdaterCleanCache(String updatesDir);

    public static native String nativeUpdaterCheck(String currentVersion);

    public static native String nativeUpdaterDownloadAndVerify(
        String requestJson,
        AppUpdater.ProgressListener listener
    );
}
