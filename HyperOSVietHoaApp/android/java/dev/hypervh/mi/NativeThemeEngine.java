package dev.hypervh.mi;

public final class NativeThemeEngine {
    static {
        System.loadLibrary("hyper_vh");
    }

    private NativeThemeEngine() {}

    public static native String nativeInspectMtz(String mtzPath);

    public static native String nativePrepareThemeData(String mtzPath, String stagingDir);

    public static native boolean nativeVerifySha256(String path, String expectedHex);

    public static native String nativeBuildInstallScript(String stagingDataDir, String stagingMtzPath);

    public static native boolean nativeIsNewerVersion(String currentVersion, String latestTag);

    public static native String nativeFindExpectedSha256(String sumsText, String assetName);
}
