package com.doomscape.wallpaper;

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
 * Serves diagnostic bundles as {@code content://} URIs so they can be shared.
 *
 * WHY THIS IS SEPARATE FROM ScreenshotProvider
 *
 * The two serve different directories with different contents and different
 * lifetimes: screenshots are user-visible artefacts in external storage that the
 * user may keep, while a diagnostic bundle is app-private state written on
 * demand. One provider serving both would mean one resolve() deciding which
 * directory a name belongs to, and the security argument for the screenshot
 * provider currently rests on "it serves only images this app captured itself" —
 * a claim that stops being true the moment it can also serve log files.
 *
 * Two providers keep each one's worst case small: compromising this one exposes
 * diagnostics, not the user's pictures, and vice versa.
 *
 * The hardening is the same as ScreenshotProvider's, deliberately:
 *   - exported="false" keeps the provider private; a temporary read grant still
 *     lets the selected share recipient open its URI
 *   - grantUriPermissions="true" allows the explicit URI grant
 *   - no android:permission is needed, so nothing can read without that grant
 *   - openFile accepts read-only mode only
 *   - resolve() rejects separators and "..", so a crafted URI cannot escape the
 *     export directory
 *   - nothing outside filesDir/diag/export is reachable
 */
public class DiagProvider extends ContentProvider {

    public static final String AUTHORITY = "com.doomscape.wallpaper.diag";

    /** Where export bundles are written, shared with the snapshot builder. */
    static File exportDir(android.content.Context ctx) {
        return new File(new File(ctx.getFilesDir(), "diag"), "export");
    }

    /** A content URI for a bundle file, or null if it is not one of ours. */
    public static Uri uriFor(File file) {
        if (file == null) return null;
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

    /** Resolve to a plain file name inside the export directory, or refuse. */
    private File resolve(Uri uri) throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        if (name == null || name.isEmpty()
                || name.contains("/") || name.contains("..") || name.contains("\\")) {
            throw new FileNotFoundException("bad name");
        }
        if (getContext() == null) throw new FileNotFoundException("no context");
        File f = new File(exportDir(getContext()), name);
        if (!f.isFile()) throw new FileNotFoundException(name);
        return f;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        // Read-only: this exists to hand a report out, never to take one in.
        if (!"r".equals(mode)) throw new FileNotFoundException("read-only");
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        try {
            File f = resolve(uri);
            String[] cols = {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
            MatrixCursor c = new MatrixCursor(cols, 1);
            c.addRow(new Object[]{f.getName(), f.length()});
            return c;
        } catch (FileNotFoundException e) {
            return null;
        }
    }

    @Override
    public String getType(Uri uri) {
        return "text/plain";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read-only provider");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only provider");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only provider");
    }
}
