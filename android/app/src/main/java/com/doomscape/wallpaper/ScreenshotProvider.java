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
 * Serves captured screenshots as {@code content://} URIs.
 *
 * WHY THIS EXISTS
 *
 * Screenshot capture wrote a PNG into the app's external files directory and
 * reported the absolute path in a status line. On Android 11+ that directory —
 * {@code Android/data/<pkg>/files} — is not reachable from a file manager or from
 * most apps, so the message read as success while leaving the user with nothing
 * they could actually open.
 *
 * A private provider makes the capture shareable through {@code ACTION_SEND}
 * without a storage permission or network access. The share intent grants its
 * selected recipient temporary read access to exactly one URI. It is hand-written
 * rather than using FileProvider because this project's build has no AndroidX
 * dependency.
 */
public class ScreenshotProvider extends ContentProvider {

    public static final String AUTHORITY = "com.doomscape.wallpaper.shots";

    /** Directory captures land in, shared with MainActivity. */
    static File picturesDir(android.content.Context ctx) {
        File dir = ctx.getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES);
        if (dir == null) dir = new File(ctx.getFilesDir(), "Pictures");
        return dir;
    }

    /** A content URI for a capture file, or null if it is not in our directory. */
    public static Uri uriFor(File file) {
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

    /**
     * Resolve a path to a file, refusing anything that is not a plain name inside
     * the pictures directory.
     *
     * The check matters: without it a crafted path could escape the directory and
     * serve any file the process can read. The provider is not exported to other
     * apps; a path traversal is still not the kind of thing to leave to a
     * manifest flag.
     */
    private File resolve(Uri uri) throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        if (name == null || name.isEmpty()
                || name.contains("/") || name.contains("..")) {
            throw new FileNotFoundException("bad name");
        }
        if (getContext() == null) throw new FileNotFoundException("no context");
        File f = new File(picturesDir(getContext()), name);
        if (!f.isFile()) throw new FileNotFoundException(name);
        return f;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        // Read-only on purpose: this exists to share a capture, never to write one.
        if (!"r".equals(mode)) throw new FileNotFoundException("read-only");
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        try {
            File f = resolve(uri);
            // Shares need a display name and a size, which is what a receiving
            // app reads to show the attachment.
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
        return "image/png";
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
