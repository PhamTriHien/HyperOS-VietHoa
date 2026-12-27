package dev.hypervh.mi;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.provider.Settings;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

public final class AppUpdater {
    public static final String REPO = "PhamTriHien/HyperOS-VietHoa";
    private static final String LATEST_API_URL =
        "https://api.github.com/repos/" + REPO + "/releases/latest";
    private static final int TIMEOUT_MS = 12000;
    private static final int MAX_REDIRECTS = 5;

    public interface ProgressListener {
        void onProgress(int percent, String label);
    }

    public static final class UpdateInfo {
        public final boolean hasUpdate;
        public final String currentVersion;
        public final String latestTag;
        public final String releaseUrl;
        public final String notes;
        public final String apkName;
        public final String apkUrl;
        public final long apkSize;
        public final String sumsUrl;

        public UpdateInfo(
            boolean hasUpdate,
            String currentVersion,
            String latestTag,
            String releaseUrl,
            String notes,
            String apkName,
            String apkUrl,
            long apkSize,
            String sumsUrl
        ) {
            this.hasUpdate = hasUpdate;
            this.currentVersion = currentVersion;
            this.latestTag = latestTag;
            this.releaseUrl = releaseUrl;
            this.notes = notes;
            this.apkName = apkName;
            this.apkUrl = apkUrl;
            this.apkSize = apkSize;
            this.sumsUrl = sumsUrl;
        }
    }

    private AppUpdater() {}

    public static String getCurrentVersion(Context ctx) {
        try {
            PackageInfo info = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (info.versionName != null && !info.versionName.isEmpty()) {
                return info.versionName;
            }
        } catch (Throwable ignored) {
        }
        return "1.0.0";
    }

    private static HttpURLConnection openGet(String rawUrl, String accept, String ua) throws Exception {
        String current = rawUrl;
        for (int hop = 0; hop < MAX_REDIRECTS; hop++) {
            URL url = new URI(current).toURL();
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", ua);
            if (accept != null) {
                conn.setRequestProperty("Accept", accept);
            }
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                || code == HttpURLConnection.HTTP_MOVED_TEMP
                || code == HttpURLConnection.HTTP_SEE_OTHER
                || code == 307
                || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IllegalStateException("Chuyển hướng tải xuống không hợp lệ.");
                }
                current = url.toURI().resolve(loc).toString();
                continue;
            }
            if (code != HttpURLConnection.HTTP_OK) {
                conn.disconnect();
                throw new IllegalStateException("Không kết nối được máy chủ cập nhật (mã " + code + ").");
            }
            return conn;
        }
        throw new IllegalStateException("Quá nhiều lần chuyển hướng khi tải xuống.");
    }

    private static String readText(String url, String accept, String ua) throws Exception {
        HttpURLConnection conn = openGet(url, accept, ua);
        try (InputStream in = conn.getInputStream();
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toString(StandardCharsets.UTF_8.name());
        } finally {
            conn.disconnect();
        }
    }

    public static UpdateInfo checkForUpdate(Context ctx) throws Exception {
        String current = getCurrentVersion(ctx);
        String ua = "HyperOS-VietHoa/" + current;
        String jsonStr = readText(LATEST_API_URL, "application/vnd.github+json", ua);
        JSONObject root = new JSONObject(jsonStr);

        String tagName = root.optString("tag_name", "").trim();
        String htmlUrl = root.optString("html_url", "");
        String body = root.optString("body", "").trim();

        String apkName = "";
        String apkUrl = "";
        long apkSize = 0;
        String sumsUrl = "";

        JSONArray assets = root.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.optJSONObject(i);
                if (a == null) {
                    continue;
                }
                String name = a.optString("name", "");
                String dlUrl = a.optString("browser_download_url", "");
                long size = a.optLong("size", 0);
                if (name.equals("SHA256SUMS.txt")) {
                    sumsUrl = dlUrl;
                } else if (name.toLowerCase(Locale.ROOT).endsWith(".apk")) {
                    boolean preferThis = apkUrl.isEmpty()
                        || name.toLowerCase(Locale.ROOT).contains("arm64");
                    if (preferThis) {
                        apkName = name;
                        apkUrl = dlUrl;
                        apkSize = size;
                    }
                }
            }
        }

        boolean hasUpdate = !tagName.isEmpty()
            && !apkUrl.isEmpty()
            && NativeThemeEngine.nativeIsNewerVersion(current, tagName);

        return new UpdateInfo(hasUpdate, current, tagName, htmlUrl, body, apkName, apkUrl, apkSize, sumsUrl);
    }

    public static File downloadAndVerify(Context ctx, UpdateInfo info, ProgressListener listener) throws Exception {
        if (info.sumsUrl == null || info.sumsUrl.isEmpty()) {
            throw new IllegalStateException("Bản cập nhật thiếu tệp xác minh toàn vẹn.");
        }
        String ua = "HyperOS-VietHoa/" + info.currentVersion;
        if (listener != null) {
            listener.onProgress(0, "Đang kiểm tra thông tin bản mới...");
        }
        String sumsText = readText(info.sumsUrl, "text/plain", ua);
        String expected = NativeThemeEngine.nativeFindExpectedSha256(sumsText, info.apkName);
        if (expected == null || expected.isEmpty()) {
            throw new IllegalStateException("Không tìm thấy mã xác minh cho bản cập nhật.");
        }

        File updatesDir = new File(ctx.getFilesDir(), "updates");
        if (!updatesDir.exists() && !updatesDir.mkdirs()) {
            throw new IllegalStateException("Không tạo được thư mục tải cập nhật.");
        }
        String safeName = new File(info.apkName).getName();
        File partFile = new File(updatesDir, safeName + ".part");
        File finalFile = new File(updatesDir, safeName);

        HttpURLConnection conn = openGet(info.apkUrl, "application/octet-stream", ua);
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
                            listener.onProgress(pct, String.format(Locale.US, "Đang tải bản mới... %d%%", pct));
                        }
                    }
                }
            }
        } finally {
            conn.disconnect();
        }

        if (listener != null) {
            listener.onProgress(99, "Đang xác minh tệp cài đặt...");
        }
        if (!NativeThemeEngine.nativeVerifySha256(partFile.getAbsolutePath(), expected)) {
            //noinspection ResultOfMethodCallIgnored
            partFile.delete();
            throw new IllegalStateException("Tệp cập nhật không khớp mã xác minh, đã huỷ.");
        }

        if (finalFile.exists() && !finalFile.delete()) {
            //noinspection ResultOfMethodCallIgnored
            partFile.delete();
            throw new IllegalStateException("Không ghi đè được tệp cập nhật cũ.");
        }
        if (!partFile.renameTo(finalFile)) {
            //noinspection ResultOfMethodCallIgnored
            partFile.delete();
            throw new IllegalStateException("Không hoàn tất được tệp cập nhật.");
        }
        if (listener != null) {
            listener.onProgress(100, "Sẵn sàng cài đặt bản mới");
        }
        return finalFile;
    }

    public static boolean installApk(Activity activity, File apkFile) {
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            Intent perm = new Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + activity.getPackageName())
            );
            perm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(perm);
            return false;
        }
        Uri contentUri = ApkFileProvider.getUriForFile(apkFile);
        Intent install = new Intent(Intent.ACTION_VIEW);
        install.setDataAndType(contentUri, "application/vnd.android.package-archive");
        install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        activity.startActivity(install);
        return true;
    }
}
