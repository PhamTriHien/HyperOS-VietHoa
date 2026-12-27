package dev.hypervh.mi;

public final class NativeThemeEngine {
    static {
        System.loadLibrary("hyper_vh");
    }

    private NativeThemeEngine() {}

    public static native String nativeInspectMtz(String mtzPath);

    public static native String nativePrepareThemeData(
        String mtzPath,
        String stagingDir,
        int targetPlatform,
        String targetAdapter
    );

    public static native boolean nativeVerifySha256(String path, String expectedHex);

    public static native String nativeBuildInstallScript(String stagingDataDir, String stagingMtzPath);

    public static native String nativeBuildResetScript(
        String currentThemeId,
        String lastThemeId,
        String mtzSha1
    );

    public static native boolean nativeIsNewerVersion(String currentVersion, String latestTag);

    public static native String nativeFindExpectedSha256(String sumsText, String assetName);

    public static native String nativeAdbProbe(String keyDir, String host, int port, boolean allowPrompt);

    public static native String nativeAdbExec(String keyDir, String host, int port, String command);

    public static native String nativeAdbPair(String keyDir, String host, int port, String pairingCode);
}
