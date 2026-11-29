package ai.deepseek.dsh;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Minimal read-only ContentProvider so the shell can hand a file to another app
 * (MT Manager, system viewers, ...) without tripping Android's file:// ban.
 */
public class DshFileProvider extends ContentProvider {

    public static final String AUTHORITY = "ai.deepseek.dsh.files";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String path = uri.getPath();
        if (!isAllowed(path)) {
            throw new FileNotFoundException("not allowed: " + path);
        }
        File f = new File(path);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    /**
     * D13: 白名单 —— 只放行共享存储与应用私有 rootfs，且永远排除 .dsh
     * （内含 .credentials.yaml 等凭据）。
     */
    private boolean isAllowed(String path) {
        if (path == null || path.length() == 0) {
            return false;
        }
        try {
            String p = new File(path).getCanonicalPath();
            if (p.endsWith("/.dsh") || p.contains("/.dsh/")) {
                return false;
            }
            if (p.startsWith("/storage/emulated/0/") || p.startsWith("/sdcard/")) {
                return true;
            }
            if (getContext() != null) {
                String filesDir = getContext().getFilesDir().getCanonicalPath();
                if (p.startsWith(filesDir + "/rootfs/")) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public String getType(Uri uri) {
        // N5: 返回真实 MIME，接收方按类型分发/二次查询时才不会拿到 null
        String path = uri.getPath();
        if (!isAllowed(path)) {
            return null;
        }
        return MainActivity.mimeOf(path);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        String path = uri.getPath();
        if (!isAllowed(path)) {
            return null;
        }
        File f = new File(path);
        if (!f.exists()) {
            return null;
        }
        String[] cols = projection != null ? projection
                : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(cols, 1);
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String col : cols) {
            if (OpenableColumns.DISPLAY_NAME.equals(col)) {
                row.add(f.getName());
            } else if (OpenableColumns.SIZE.equals(col)) {
                row.add(f.isDirectory() ? 0L : f.length());
            } else {
                row.add(null);
            }
        }
        return cursor;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
