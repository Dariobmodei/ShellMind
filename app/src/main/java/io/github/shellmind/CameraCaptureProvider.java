package io.github.shellmind;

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
import java.util.Locale;

/**
 * Pure-framework ContentProvider (zero AndroidX dependency) serving camera capture JPEGs
 * stored strictly inside {@code getContext().getCacheDir()/camera_captures/}.
 */
public class CameraCaptureProvider extends ContentProvider {

    private static final String CAPTURE_DIR_NAME = "camera_captures";
    private static final String SHARED_DIR_NAME = "exo_shared";
    private static final String MIME_JPEG = "image/jpeg";

    public static String getAuthority(Context ctx) {
        String pkg = (ctx != null && ctx.getPackageName() != null && !ctx.getPackageName().isEmpty())
                ? ctx.getPackageName()
                : "io.github.shellmind";
        return pkg + ".camerafileprovider";
    }

    public static Uri createCaptureUri(Context ctx) {
        if (ctx == null) return null;
        File dir = new File(ctx.getCacheDir(), CAPTURE_DIR_NAME);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        String fileName = "capture_" + System.currentTimeMillis() + ".jpg";
        return new Uri.Builder()
                .scheme("content")
                .authority(getAuthority(ctx))
                .appendPath(fileName)
                .build();
    }

    public static Uri saveAndCreateSharedFileUri(Context ctx, String rawFileName, byte[] bytes) throws IOException {
        if (ctx == null || bytes == null) throw new IOException("empty_file_payload");
        String base = rawFileName != null ? rawFileName.trim() : "exo_file.bin";
        base = base.replaceAll("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]", "_");
        if (base.isEmpty() || base.startsWith(".")) base = "exo_" + System.currentTimeMillis() + ".bin";
        File dir = new File(ctx.getCacheDir(), SHARED_DIR_NAME);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        File target = new File(dir, base);
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(target)) {
            fos.write(bytes);
            fos.flush();
        }
        return new Uri.Builder()
                .scheme("content")
                .authority(getAuthority(ctx))
                .appendPath("shared")
                .appendPath(base)
                .build();
    }

    public static String inferMimeForName(String name) {
        String low = name != null ? name.toLowerCase(Locale.ROOT) : "";
        if (low.endsWith(".pdf")) return "application/pdf";
        if (low.endsWith(".png")) return "image/png";
        if (low.endsWith(".webp")) return "image/webp";
        if (low.endsWith(".jpg") || low.endsWith(".jpeg")) return "image/jpeg";
        if (low.endsWith(".gif")) return "image/gif";
        if (low.endsWith(".bmp")) return "image/bmp";
        if (low.endsWith(".svg")) return "image/svg+xml";
        if (low.endsWith(".md") || low.endsWith(".markdown")) return "text/markdown";
        if (low.endsWith(".txt") || low.endsWith(".log")) return "text/plain";
        if (low.endsWith(".csv")) return "text/csv";
        if (low.endsWith(".json")) return "application/json";
        if (low.endsWith(".xml") || low.endsWith(".cdxml")) return "application/xml";
        if (low.endsWith(".html") || low.endsWith(".htm")) return "text/html";
        if (low.endsWith(".docx")) return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        if (low.endsWith(".doc")) return "application/msword";
        if (low.endsWith(".xlsx")) return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        if (low.endsWith(".xls")) return "application/vnd.ms-excel";
        if (low.endsWith(".pptx")) return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
        if (low.endsWith(".ppt")) return "application/vnd.ms-powerpoint";
        if (low.endsWith(".zip")) return "application/zip";
        return "application/octet-stream";
    }

    public static File resolveCaptureFile(Context ctx, Uri uri) {
        if (ctx == null || uri == null) return null;
        java.util.List<String> segs = uri.getPathSegments();
        boolean isShared = segs != null && segs.size() == 2 && "shared".equals(segs.get(0));
        String segment = isShared ? segs.get(1) : uri.getLastPathSegment();
        if (segment == null) return null;
        String cleanName = segment.trim();
        if (cleanName.isEmpty() || cleanName.contains("..") || cleanName.contains("/") || cleanName.contains("\\")) {
            return null;
        }
        File dir = new File(ctx.getCacheDir(), isShared ? SHARED_DIR_NAME : CAPTURE_DIR_NAME);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        File target = new File(dir, cleanName);
        try {
            String canonDir = dir.getCanonicalPath();
            String canonTarget = target.getCanonicalPath();
            if (!canonTarget.startsWith(canonDir + File.separator)) {
                return null;
            }
            return target;
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        File f = resolveCaptureFile(getContext(), uri);
        if (f != null) return inferMimeForName(f.getName());
        return MIME_JPEG;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        Context ctx = getContext();
        File file = resolveCaptureFile(ctx, uri);
        String[] cols = (projection != null && projection.length > 0)
                ? projection
                : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(cols, 1);
        if (file == null) {
            return cursor;
        }
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            String col = cols[i];
            if (OpenableColumns.DISPLAY_NAME.equals(col)) {
                row[i] = file.getName();
            } else if (OpenableColumns.SIZE.equals(col)) {
                row[i] = file.exists() ? file.length() : 0L;
            } else if ("mime_type".equals(col)) {
                row[i] = inferMimeForName(file.getName());
            } else {
                row[i] = null;
            }
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        Context ctx = getContext();
        File file = resolveCaptureFile(ctx, uri);
        if (file == null) {
            throw new FileNotFoundException("Invalid camera capture URI: " + uri);
        }
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        int pfdMode = parseMode(mode);
        return ParcelFileDescriptor.open(file, pfdMode);
    }

    private static int parseMode(String mode) throws FileNotFoundException {
        String m = mode != null ? mode.trim().toLowerCase(Locale.ROOT) : "r";
        if ("r".equals(m)) {
            return ParcelFileDescriptor.MODE_READ_ONLY;
        }
        if ("w".equals(m)) {
            return ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_CREATE;
        }
        if ("wt".equals(m)) {
            return ParcelFileDescriptor.MODE_WRITE_ONLY
                    | ParcelFileDescriptor.MODE_CREATE
                    | ParcelFileDescriptor.MODE_TRUNCATE;
        }
        if ("wa".equals(m)) {
            return ParcelFileDescriptor.MODE_WRITE_ONLY
                    | ParcelFileDescriptor.MODE_CREATE
                    | ParcelFileDescriptor.MODE_APPEND;
        }
        if ("rw".equals(m)) {
            return ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE;
        }
        if ("rwt".equals(m)) {
            return ParcelFileDescriptor.MODE_READ_WRITE
                    | ParcelFileDescriptor.MODE_CREATE
                    | ParcelFileDescriptor.MODE_TRUNCATE;
        }
        throw new FileNotFoundException("Unsupported mode for CameraCaptureProvider: " + mode);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        File file = resolveCaptureFile(getContext(), uri);
        if (file != null && file.exists() && file.delete()) {
            return 1;
        }
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
