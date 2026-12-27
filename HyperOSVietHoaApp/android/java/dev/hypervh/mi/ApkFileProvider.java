package dev.hypervh.mi;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

public final class ApkFileProvider extends ContentProvider {
    public static final String AUTHORITY = "dev.hypervh.mi.updateprovider";
    private static final String MIME_APK = "application/vnd.android.package-archive";

    public static Uri getUriForFile(File file) {
        return new Uri.Builder()
            .scheme("content")
            .authority(AUTHORITY)
            .appendPath(file.getName())
            .build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    private File resolveSafeApk(Uri uri) throws FileNotFoundException {
        Context ctx = getContext();
        if (ctx == null) {
            throw new FileNotFoundException("Không có ngữ cảnh ứng dụng");
        }
        String name = uri.getLastPathSegment();
        if (name == null || name.isEmpty() || name.contains("/") || name.contains("\\") || name.contains("..")) {
            throw new FileNotFoundException("Đường dẫn không hợp lệ");
        }
        if (!name.toLowerCase(java.util.Locale.ROOT).endsWith(".apk")) {
            throw new FileNotFoundException("Chỉ hỗ trợ tệp APK");
        }
        File updatesDir = new File(ctx.getFilesDir(), "updates");
        File target = new File(updatesDir, name);
        try {
            String baseCanonical = updatesDir.getCanonicalPath() + File.separator;
            String fileCanonical = target.getCanonicalPath();
            if (!fileCanonical.startsWith(baseCanonical)) {
                throw new FileNotFoundException("Truy cập ngoài thư mục cho phép");
            }
        } catch (IOException e) {
            throw new FileNotFoundException("Không xác minh được đường dẫn tệp");
        }
        if (!target.isFile()) {
            throw new FileNotFoundException("Không tìm thấy tệp cập nhật");
        }
        return target;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) {
            throw new FileNotFoundException("Chỉ cho phép đọc tệp");
        }
        return ParcelFileDescriptor.open(resolveSafeApk(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return MIME_APK;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File file;
        try {
            file = resolveSafeApk(uri);
        } catch (FileNotFoundException e) {
            return null;
        }
        String[] cols = projection != null
            ? projection
            : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) {
                row[i] = file.getName();
            } else if (OpenableColumns.SIZE.equals(cols[i])) {
                row[i] = file.length();
            }
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("Không hỗ trợ ghi");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Không hỗ trợ xoá");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Không hỗ trợ sửa");
    }
}
