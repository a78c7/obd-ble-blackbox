package io.github.a78c7.obdblackbox;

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

/**
 * 零第三方依赖的文件分享 ContentProvider：
 * 供「纯本地模式」一键通过系统分享导出 trips/*.csv 与 probes/*.json，
 * 无需申请外部存储读写权限，也不依赖 AndroidX FileProvider。
 */
public class TripExportProvider extends ContentProvider {

    public static final String AUTHORITY = "io.github.a78c7.obdblackbox.fileprovider";

    public static Uri buildTripUri(String fileName) {
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("trips")
                .appendPath(fileName)
                .build();
    }

    public static Uri buildProbeUri(String fileName) {
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("probes")
                .appendPath(fileName)
                .build();
    }

    public static Uri buildArchiveUri(String fileName) {
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("exports")
                .appendPath(fileName)
                .build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    private File resolveSafeFile(Uri uri) throws FileNotFoundException {
        Context ctx = getContext();
        if (ctx == null || uri == null) throw new FileNotFoundException("Invalid context or URI");
        java.util.List<String> segs = uri.getPathSegments();
        if (segs == null || segs.size() != 2) {
            throw new FileNotFoundException("Invalid export path");
        }
        String folder = segs.get(0);
        String name = segs.get(1);
        final File baseDir;
        if ("exports".equals(folder)) {
            if (!ConfigValidator.isSafeArchiveFileName(name)) {
                throw new FileNotFoundException("Unsafe archive name");
            }
            baseDir = new File(ctx.getCacheDir(), "exports");
        } else if ("trips".equals(folder) || "probes".equals(folder)) {
            if (!ConfigValidator.isSafeExportFileName(name)) {
                throw new FileNotFoundException("Unsafe file name");
            }
            baseDir = new File(ctx.getFilesDir(), folder);
        } else {
            throw new FileNotFoundException("Unsupported export folder");
        }
        File target = new File(baseDir, name);
        try {
            String baseCanon = baseDir.getCanonicalPath();
            String targetCanon = target.getCanonicalPath();
            if (!targetCanon.startsWith(baseCanon + File.separator) || !target.isFile()) {
                throw new FileNotFoundException("File not found");
            }
        } catch (FileNotFoundException fnf) {
            throw fnf;
        } catch (Exception e) {
            throw new FileNotFoundException("Path check failed");
        }
        return target;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (mode != null && !mode.equals("r")) {
            throw new SecurityException("Read-only provider");
        }
        File f = resolveSafeFile(uri);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        try {
            File f = resolveSafeFile(uri);
            String[] cols = (projection != null && projection.length > 0)
                    ? projection
                    : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
            MatrixCursor cursor = new MatrixCursor(cols, 1);
            Object[] row = new Object[cols.length];
            for (int i = 0; i < cols.length; i++) {
                if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) {
                    row[i] = f.getName();
                } else if (OpenableColumns.SIZE.equals(cols[i])) {
                    row[i] = f.length();
                }
            }
            cursor.addRow(row);
            return cursor;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public String getType(Uri uri) {
        String p = uri != null ? uri.getLastPathSegment() : "";
        if (p != null && p.endsWith(".zip")) return "application/zip";
        if (p != null && p.endsWith(".json")) return "application/json";
        return "text/csv";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("Read-only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Read-only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Read-only");
    }
}
