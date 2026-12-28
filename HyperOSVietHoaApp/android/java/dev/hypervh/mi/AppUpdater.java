package dev.hypervh.mi;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import org.json.JSONObject;

public final class AppUpdater {
    public static final String REPO = "PhamTriHien/HyperOS-VietHoa";
    public static final String ACTION_INSTALL_RESULT = "dev.hypervh.mi.action.SELF_UPDATE_STATUS";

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

    public static final class VerifiedUpdate {
        public final File apkFile;
        public final String sha256;
        public final String tagName;

        public VerifiedUpdate(File apkFile, String sha256, String tagName) {
            this.apkFile = apkFile;
            this.sha256 = sha256;
            this.tagName = tagName;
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

    public static void cleanUpdateCache(Context ctx) {
        File updatesDir = new File(ctx.getCacheDir(), "updates");
        NativeThemeEngine.nativeUpdaterCleanCache(updatesDir.getAbsolutePath());
    }

    public static UpdateInfo checkForUpdate(Context ctx) throws Exception {
        String raw = NativeThemeEngine.nativeUpdaterCheck(getCurrentVersion(ctx));
        JSONObject obj = new JSONObject(raw);
        if (!obj.optBoolean("ok", false)) {
            throw new IllegalStateException(
                obj.optString("error", "Không kiểm tra được cập nhật.")
            );
        }
        return new UpdateInfo(
            obj.optBoolean("has_update", false),
            obj.optString("current_version", getCurrentVersion(ctx)),
            obj.optString("latest_tag", ""),
            obj.optString("release_url", ""),
            obj.optString("notes", ""),
            obj.optString("apk_name", ""),
            obj.optString("apk_url", ""),
            obj.optLong("apk_size", 0L),
            obj.optString("sums_url", "")
        );
    }

    public static VerifiedUpdate downloadAndVerifyInCache(
        Context ctx,
        UpdateInfo info,
        ProgressListener listener
    ) throws Exception {
        File updatesDir = new File(ctx.getCacheDir(), "updates");
        JSONObject req = new JSONObject();
        req.put("updates_dir", updatesDir.getAbsolutePath());
        req.put("current_version", info.currentVersion);
        req.put("latest_tag", info.latestTag);
        req.put("apk_name", info.apkName);
        req.put("apk_url", info.apkUrl);
        req.put("apk_size", info.apkSize);
        req.put("sums_url", info.sumsUrl);

        String raw = NativeThemeEngine.nativeUpdaterDownloadAndVerify(req.toString(), listener);
        JSONObject obj = new JSONObject(raw);
        if (!obj.optBoolean("ok", false)) {
            throw new IllegalStateException(
                obj.optString("error", "Tải bản cập nhật thất bại.")
            );
        }
        return new VerifiedUpdate(
            new File(obj.getString("apk_path")),
            obj.getString("sha256"),
            obj.optString("tag_name", info.latestTag)
        );
    }

    public static void commitPackageInstallerSession(Context ctx, File apkFile) throws Exception {
        if (apkFile == null || !apkFile.isFile() || apkFile.length() <= 0) {
            throw new IllegalStateException("Tệp cập nhật tạm không tồn tại.");
        }
        long length = apkFile.length();
        PackageInstaller installer = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL
        );
        params.setAppPackageName(ctx.getPackageName());
        params.setSize(length);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }

        int sessionId = installer.createSession(params);
        PackageInstaller.Session session = installer.openSession(sessionId);
        boolean committed = false;
        try {
            try (InputStream in = new FileInputStream(apkFile);
                 OutputStream out = session.openWrite("hypervh_update", 0, length)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                session.fsync(out);
            }

            Intent statusIntent = new Intent(ACTION_INSTALL_RESULT);
            statusIntent.setPackage(ctx.getPackageName());
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                piFlags |= PendingIntent.FLAG_MUTABLE;
            }
            PendingIntent pendingIntent = PendingIntent.getBroadcast(
                ctx,
                sessionId,
                statusIntent,
                piFlags
            );
            session.commit(pendingIntent.getIntentSender());
            committed = true;
        } finally {
            if (!committed) {
                try {
                    session.abandon();
                } catch (Throwable ignored) {
                }
            }
            session.close();
        }
    }

    public static Intent extractConfirmationIntent(Intent src) {
        if (src == null) {
            return null;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return src.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
        }
        return extractConfirmationIntentLegacy(src);
    }

    @SuppressWarnings("deprecation")
    private static Intent extractConfirmationIntentLegacy(Intent src) {
        return src.getParcelableExtra(Intent.EXTRA_INTENT);
    }

    public static void openUnknownSourcesSettings(Context ctx) {
        Uri pkgUri = Uri.parse("package:" + ctx.getPackageName());
        Intent unknownSources = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkgUri);
        unknownSources.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (ctx.getPackageManager().resolveActivity(unknownSources, 0) != null) {
            ctx.startActivity(unknownSources);
            return;
        }
        Intent appDetails = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri);
        appDetails.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (ctx.getPackageManager().resolveActivity(appDetails, 0) != null) {
            ctx.startActivity(appDetails);
        }
    }
}
