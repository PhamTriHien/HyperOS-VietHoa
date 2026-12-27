package dev.hypervh.mi;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

public final class ShizukuInstaller {
    private static final String SHIZUKU_NEXT_API =
        "https://api.github.com/repos/rushiranpise/Shizuku-Next/releases/latest";

    public static final class ReleaseInfo {
        public final String tagName;
        public final String apkName;
        public final String apkUrl;
        public final long apkSize;

        public ReleaseInfo(String tagName, String apkName, String apkUrl, long apkSize) {
            this.tagName = tagName;
            this.apkName = apkName;
            this.apkUrl = apkUrl;
            this.apkSize = apkSize;
        }
    }

    private ShizukuInstaller() {}

    public static ReleaseInfo fetchLatestRelease(Context ctx) throws Exception {
        String ua = "HyperOS-VietHoa/" + AppUpdater.getCurrentVersion(ctx);
        String jsonStr = AppUpdater.readText(SHIZUKU_NEXT_API, "application/vnd.github+json", ua);
        JSONObject root = new JSONObject(jsonStr);
        String tagName = root.optString("tag_name", "").trim();
        JSONArray assets = root.optJSONArray("assets");
        if (assets == null || assets.length() == 0) {
            throw new IllegalStateException("Không tìm thấy gói cài đặt Shizuku-Next.");
        }

        String bestName = "";
        String bestUrl = "";
        long bestSize = 0;

        for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.optJSONObject(i);
            if (a == null) {
                continue;
            }
            String name = a.optString("name", "").trim();
            String lower = name.toLowerCase(Locale.ROOT);
            if (!lower.endsWith(".apk") || lower.contains("debug") || lower.contains("unaligned")) {
                continue;
            }
            String url = a.optString("browser_download_url", "").trim();
            if (url.isEmpty()) {
                continue;
            }
            long size = a.optLong("size", 0);
            if (lower.equals("shizuku-next.apk")) {
                return new ReleaseInfo(tagName, name, url, size);
            }
            if (bestUrl.isEmpty()) {
                bestName = name;
                bestUrl = url;
                bestSize = size;
            }
        }

        if (bestUrl.isEmpty()) {
            throw new IllegalStateException("Không tìm thấy bản Shizuku-Next phù hợp.");
        }
        return new ReleaseInfo(tagName, bestName, bestUrl, bestSize);
    }

    public static File downloadAndVerify(
        Context ctx,
        ReleaseInfo info,
        AppUpdater.ProgressListener listener
    ) throws Exception {
        String ua = "HyperOS-VietHoa/" + AppUpdater.getCurrentVersion(ctx);
        File updatesDir = new File(ctx.getFilesDir(), "updates");
        if (!updatesDir.exists() && !updatesDir.mkdirs()) {
            throw new IllegalStateException("Không tạo được thư mục tải Shizuku-Next.");
        }

        String safeTag = info.tagName.replaceAll("[^a-zA-Z0-9._-]", "");
        if (safeTag.isEmpty()) {
            safeTag = "latest";
        }
        File partFile = new File(updatesDir, "shizuku-next-" + safeTag + ".apk.part");
        File finalFile = new File(updatesDir, "shizuku-next-" + safeTag + ".apk");

        if (listener != null) {
            listener.onProgress(0, "Đang tải Shizuku-Next " + info.tagName + "...");
        }

        HttpURLConnection conn = AppUpdater.openGet(info.apkUrl, "application/octet-stream", ua);
        try {
            long totalLen = conn.getContentLengthLong();
            if (totalLen <= 0) {
                totalLen = info.apkSize;
            }
            try (InputStream in = conn.getInputStream();
                 OutputStream out = new FileOutputStream(partFile)) {
                byte[] buf = new byte[65536];
                long read = 0;
                int lastPct = -1;
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    read += n;
                    if (listener != null && totalLen > 0) {
                        int pct = (int) Math.min(99, (read * 100L) / totalLen);
                        if (pct != lastPct) {
                            lastPct = pct;
                            listener.onProgress(
                                pct,
                                String.format(Locale.US, "Đang tải Shizuku-Next %s... %d%%", info.tagName, pct)
                            );
                        }
                    }
                }
            }
        } finally {
            conn.disconnect();
        }

        if (info.apkSize > 0 && partFile.length() != info.apkSize) {
            //noinspection ResultOfMethodCallIgnored
            partFile.delete();
            throw new IllegalStateException("Tệp Shizuku-Next tải về chưa đầy đủ, vui lòng thử lại.");
        }

        if (listener != null) {
            listener.onProgress(99, "Đang kiểm tra gói cài đặt Shizuku-Next...");
        }
        PackageInfo pkgInfo = readArchiveInfo(ctx.getPackageManager(), partFile.getAbsolutePath());
        if (pkgInfo == null || !ShizukuBridge.SHIZUKU_PKG.equals(pkgInfo.packageName)) {
            //noinspection ResultOfMethodCallIgnored
            partFile.delete();
            throw new IllegalStateException("Gói Shizuku-Next tải về không hợp lệ.");
        }

        if (finalFile.exists() && !finalFile.delete()) {
            //noinspection ResultOfMethodCallIgnored
            partFile.delete();
            throw new IllegalStateException("Không ghi đè được tệp Shizuku-Next cũ.");
        }
        if (!partFile.renameTo(finalFile)) {
            //noinspection ResultOfMethodCallIgnored
            partFile.delete();
            throw new IllegalStateException("Không hoàn tất được tệp Shizuku-Next.");
        }

        if (listener != null) {
            listener.onProgress(100, "Sẵn sàng cài đặt Shizuku-Next " + info.tagName);
        }
        return finalFile;
    }

    private static PackageInfo readArchiveInfo(PackageManager pm, String apkPath) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return pm.getPackageArchiveInfo(apkPath, PackageManager.PackageInfoFlags.of(0));
        }
        return readArchiveInfoLegacy(pm, apkPath);
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo readArchiveInfoLegacy(PackageManager pm, String apkPath) {
        return pm.getPackageArchiveInfo(apkPath, 0);
    }
}
