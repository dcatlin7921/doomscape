package com.doomscape.wallpaper;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Imports a user-selected image into app-private storage for the wallpaper editor.
 *
 * Call {@link #importSelected(Context, Uri)} from a background executor. The source
 * URI is opened only while this method runs; the importer does not retain it or
 * request a persistent grant. The stored image is a bounded, freshly encoded
 * JPEG/PNG copy, so source EXIF, GPS, and other container metadata are not kept.
 *
 * The digest-named files in {@code files/wallpaper-photos} are the durable photo
 * catalog. A file becomes visible only after the fully written temporary copy is
 * synced and atomically renamed into its digest name.
 */
public final class WallpaperPhotoImport {
    private static final String PHOTO_DIRECTORY = "wallpaper-photos";
    private static final String NAME_PREF_PREFIX = "wallpaper_photo_name_";
    private static final long MAX_SOURCE_BYTES = 100L * 1024L * 1024L;
    private static final long MAX_INPUT_PIXELS = 200_000_000L;
    private static final long MAX_OUTPUT_PIXELS = 12_000_000L;
    private static final int MAX_OUTPUT_DIMENSION = 4096;
    private static final long MAX_OUTPUT_BYTES = 48L * 1024L * 1024L;
    private static final int MAX_EXIF_PREFIX_BYTES = 1024 * 1024;
    private static final int MAX_DISPLAY_NAME_CHARS = 160;
    private static final Pattern DIGEST_NAME = Pattern.compile("[0-9a-f]{64}");
    private static final Object IMPORT_LOCK = new Object();

    private WallpaperPhotoImport() {
    }

    /**
     * One normalized, app-private photo.
     *
     * The public fields make the small result convenient for the editor UI;
     * getters are also provided for call sites that prefer accessor methods.
     */
    public static final class Photo {
        public final String id;
        public final File file;
        public final String displayName;
        public final int width;
        public final int height;

        private Photo(String id, File file, String displayName, int width, int height) {
            this.id = id;
            this.file = file;
            this.displayName = displayName;
            this.width = width;
            this.height = height;
        }

        public String getId() {
            return id;
        }

        public File getFile() {
            return file;
        }

        public String getDisplayName() {
            return displayName;
        }

        public int getWidth() {
            return width;
        }

        public int getHeight() {
            return height;
        }
    }

    /**
     * Copies, or deduplicates, a URI returned by the local image picker.
     *
     * @throws IOException if the selected item is unreadable, is not a supported
     *                     bitmap image, exceeds the import limits, or cannot be
     *                     published safely
     */
    public static Photo importSelected(Context context, Uri uri) throws IOException {
        if (context == null) {
            throw new IOException("App context is unavailable");
        }
        if (uri == null) {
            throw new IOException("No image was selected");
        }

        Context appContext = context.getApplicationContext();
        if (appContext == null) {
            appContext = context;
        }
        ContentResolver resolver = appContext.getContentResolver();
        if (resolver == null) {
            throw new IOException("Image access is unavailable");
        }

        synchronized (IMPORT_LOCK) {
            File directory = photoDirectory(appContext, true);
            long declaredSize = querySize(resolver, uri);
            if (declaredSize > MAX_SOURCE_BYTES) {
                throw new IOException("Selected image is too large");
            }

            int orientation = readExifOrientation(resolver, uri);
            Bitmap boundsBitmap = null;
            Bitmap orientedBitmap = null;
            Bitmap storedBitmap = null;
            File temporary = null;
            try {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                try (InputStream input = openBoundedInput(resolver, uri)) {
                    BitmapFactory.decodeStream(input, null, bounds);
                } catch (RuntimeException e) {
                    throw new IOException("Selected image could not be inspected", e);
                }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    throw new IOException("Selected item is not a supported image");
                }
                long sourcePixels = (long) bounds.outWidth * (long) bounds.outHeight;
                if (sourcePixels <= 0L || sourcePixels > MAX_INPUT_PIXELS) {
                    throw new IOException("Selected image dimensions are too large");
                }

                boundsBitmap = decodeSampled(resolver, uri, bounds.outWidth, bounds.outHeight);
                if (boundsBitmap == null || boundsBitmap.getWidth() <= 0 || boundsBitmap.getHeight() <= 0) {
                    throw new IOException("Selected image could not be decoded");
                }

                orientedBitmap = applyOrientation(boundsBitmap, orientation);
                if (orientedBitmap != boundsBitmap) {
                    boundsBitmap.recycle();
                    boundsBitmap = null;
                }
                storedBitmap = scaleForOutput(orientedBitmap);
                if (storedBitmap != orientedBitmap) {
                    orientedBitmap.recycle();
                    orientedBitmap = null;
                }

                temporary = File.createTempFile("photo-import-", ".tmp", directory);
                MessageDigest outputDigest = newSha256();
                boolean keepAlpha = storedBitmap.hasAlpha();
                if (keepAlpha) {
                    writeEncoded(temporary, storedBitmap, Bitmap.CompressFormat.PNG, 100, outputDigest,
                            MAX_OUTPUT_BYTES);
                } else {
                    writeEncoded(temporary, storedBitmap, Bitmap.CompressFormat.JPEG, 92, outputDigest,
                            MAX_OUTPUT_BYTES);
                }
                String digest = toHex(outputDigest.digest());
                File published = new File(directory, digest);
                String displayName = queryDisplayName(resolver, uri);

                if (published.exists()) {
                    if (!published.isFile() || !hasExpectedDigest(published, digest)) {
                        throw new IOException("A photo with this ID already exists but is unreadable");
                    }
                    // A complete earlier import wins; a duplicate does not create
                    // another copy or silently replace the existing display name.
                    temporary.delete();
                    temporary = null;
                    displayName = saveNameIfMissing(appContext, digest, displayName);
                } else {
                    if (!temporary.renameTo(published)) {
                        if (!published.isFile() || !hasExpectedDigest(published, digest)) {
                            throw new IOException("Photo could not be published safely");
                        }
                        temporary.delete();
                        temporary = null;
                    } else {
                        temporary = null;
                    }
                    displayName = saveNameIfMissing(appContext, digest, displayName);
                }

                return new Photo("photo-" + digest, published, displayName,
                        storedBitmap.getWidth(), storedBitmap.getHeight());
            } catch (SecurityException e) {
                throw new IOException("The selected image is no longer available", e);
            } finally {
                recycle(storedBitmap);
                recycle(orientedBitmap);
                recycle(boundsBitmap);
                if (temporary != null && temporary.exists()) {
                    temporary.delete();
                }
            }
        }
    }

    /**
     * Lists complete, decodable private photos in stable digest order.
     * Invalid names and incomplete temporary files are not exposed as photos.
     */
    public static List<Photo> list(Context context) {
        if (context == null) {
            return Collections.emptyList();
        }
        Context appContext = context.getApplicationContext();
        if (appContext == null) {
            appContext = context;
        }
        synchronized (IMPORT_LOCK) {
            File directory;
            try {
                directory = photoDirectory(appContext, false);
            } catch (IOException | RuntimeException ignored) {
                return Collections.emptyList();
            }
            File[] files = directory == null ? null : directory.listFiles();
            if (files == null || files.length == 0) {
                return Collections.emptyList();
            }
            ArrayList<Photo> result = new ArrayList<>();
            SharedPreferences prefs = WallpaperScenes.prefs(appContext);
            for (File file : files) {
                String digest = file.getName();
                if (!DIGEST_NAME.matcher(digest).matches() || !file.isFile() || file.length() <= 0L) {
                    continue;
                }
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                try (InputStream input = new FileInputStream(file)) {
                    BitmapFactory.decodeStream(input, null, bounds);
                } catch (IOException | RuntimeException ignored) {
                    continue;
                }
                // Stored files are already bounded. A digest-shaped filename
                // by itself is not enough to make a catalog entry.
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0
                        || bounds.outWidth > MAX_OUTPUT_DIMENSION || bounds.outHeight > MAX_OUTPUT_DIMENSION
                        || (long) bounds.outWidth * (long) bounds.outHeight > MAX_OUTPUT_PIXELS) {
                    continue;
                }
                String fallback = fallbackName(digest);
                String displayName = prefs.getString(NAME_PREF_PREFIX + digest, fallback);
                if (displayName == null || displayName.trim().isEmpty()) {
                    displayName = fallback;
                }
                result.add(new Photo("photo-" + digest, file, displayName,
                        bounds.outWidth, bounds.outHeight));
            }
            Collections.sort(result, new Comparator<Photo>() {
                @Override
                public int compare(Photo left, Photo right) {
                    return left.id.compareTo(right.id);
                }
            });
            return Collections.unmodifiableList(result);
        }
    }

    /** Returns true only for a digest-only photo filename used by this class. */
    public static boolean isPhotoFilename(String filename) {
        return filename != null && DIGEST_NAME.matcher(filename).matches();
    }

    private static Bitmap decodeSampled(ContentResolver resolver, Uri uri, int width, int height)
            throws IOException {
        int sample = 1;
        while (exceedsOutputBounds(width, height, sample) && sample < (1 << 15)) {
            sample <<= 1;
        }
        while (sample <= (1 << 15)) {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            try (InputStream input = openBoundedInput(resolver, uri)) {
                Bitmap bitmap = BitmapFactory.decodeStream(input, null, options);
                if (bitmap == null) {
                    throw new IOException("Selected image could not be decoded");
                }
                if ((long) bitmap.getWidth() * (long) bitmap.getHeight() > MAX_OUTPUT_PIXELS) {
                    bitmap.recycle();
                    sample <<= 1;
                    continue;
                }
                return bitmap;
            } catch (OutOfMemoryError exhausted) {
                if (sample >= (1 << 15)) {
                    throw new IOException("Not enough memory to import this image", exhausted);
                }
                sample <<= 1;
            } catch (RuntimeException invalidImage) {
                throw new IOException("Selected image could not be decoded", invalidImage);
            }
        }
        throw new IOException("Selected image dimensions are too large");
    }

    private static boolean exceedsOutputBounds(int width, int height, int sample) {
        long sampledWidth = ((long) width + sample - 1L) / sample;
        long sampledHeight = ((long) height + sample - 1L) / sample;
        return sampledWidth > MAX_OUTPUT_DIMENSION || sampledHeight > MAX_OUTPUT_DIMENSION
                || sampledWidth * sampledHeight > MAX_OUTPUT_PIXELS;
    }

    private static Bitmap applyOrientation(Bitmap source, int orientation) throws IOException {
        if (orientation < 2 || orientation > 8) {
            return source;
        }
        float width = source.getWidth();
        float height = source.getHeight();
        Matrix matrix = new Matrix();
        switch (orientation) {
            case 2:
                matrix.setValues(new float[]{-1f, 0f, width, 0f, 1f, 0f, 0f, 0f, 1f});
                break;
            case 3:
                matrix.setValues(new float[]{-1f, 0f, width, 0f, -1f, height, 0f, 0f, 1f});
                break;
            case 4:
                matrix.setValues(new float[]{1f, 0f, 0f, 0f, -1f, height, 0f, 0f, 1f});
                break;
            case 5:
                matrix.setValues(new float[]{0f, 1f, 0f, 1f, 0f, 0f, 0f, 0f, 1f});
                break;
            case 6:
                matrix.setValues(new float[]{0f, -1f, height, 1f, 0f, 0f, 0f, 0f, 1f});
                break;
            case 7:
                matrix.setValues(new float[]{0f, -1f, height, -1f, 0f, width, 0f, 0f, 1f});
                break;
            case 8:
                matrix.setValues(new float[]{0f, 1f, 0f, -1f, 0f, width, 0f, 0f, 1f});
                break;
            default:
                return source;
        }
        try {
            return Bitmap.createBitmap(source, 0, 0, source.getWidth(), source.getHeight(), matrix, true);
        } catch (IllegalArgumentException e) {
            throw new IOException("Selected image orientation could not be applied", e);
        } catch (OutOfMemoryError e) {
            throw new IOException("Not enough memory to orient this image", e);
        }
    }

    private static Bitmap scaleForOutput(Bitmap source) throws IOException {
        int width = source.getWidth();
        int height = source.getHeight();
        double factor = Math.min(1d, Math.min(
                Math.min((double) MAX_OUTPUT_DIMENSION / width, (double) MAX_OUTPUT_DIMENSION / height),
                Math.sqrt((double) MAX_OUTPUT_PIXELS / ((long) width * (long) height))));
        if (factor >= 1d) {
            return source;
        }
        int targetWidth = Math.max(1, (int) Math.floor(width * factor));
        int targetHeight = Math.max(1, (int) Math.floor(height * factor));
        try {
            Bitmap scaled = Bitmap.createScaledBitmap(source, targetWidth, targetHeight, true);
            return scaled == null ? source : scaled;
        } catch (OutOfMemoryError e) {
            throw new IOException("Not enough memory to prepare this image", e);
        }
    }

    private static void writeEncoded(File target, Bitmap bitmap, Bitmap.CompressFormat format, int quality,
            MessageDigest digest, long maxBytes) throws IOException {
        FileOutputStream fileOutput = new FileOutputStream(target);
        try {
            OutputStream digesting = new DigestOutputStream(fileOutput, digest);
            OutputStream limited = new LimitedOutputStream(digesting, maxBytes);
            boolean compressed;
            try {
                compressed = bitmap.compress(format, quality, limited);
            } catch (OutOfMemoryError e) {
                throw new IOException("Not enough memory to encode this image", e);
            }
            limited.flush();
            fileOutput.getFD().sync();
            if (!compressed) {
                throw new IOException("Image encoder did not finish");
            }
        } finally {
            closeQuietly(fileOutput);
        }
        if (target.length() <= 0L || target.length() > maxBytes) {
            throw new IOException("Encoded photo size is invalid");
        }
    }

    private static final class LimitedOutputStream extends FilterOutputStream {
        private final long maximum;
        private long count;

        LimitedOutputStream(OutputStream output, long maximum) {
            super(output);
            this.maximum = maximum;
        }

        @Override
        public void write(int value) throws IOException {
            ensureCapacity(1L);
            out.write(value);
            count++;
        }

        @Override
        public void write(byte[] buffer, int offset, int length) throws IOException {
            if (length < 0) {
                throw new IndexOutOfBoundsException("length < 0");
            }
            ensureCapacity(length);
            out.write(buffer, offset, length);
            count += length;
        }

        private void ensureCapacity(long length) throws IOException {
            if (length < 0L || count > maximum - length) {
                throw new IOException("Optimized photo exceeds the size limit");
            }
        }
    }

    private static InputStream openBoundedInput(ContentResolver resolver, Uri uri) throws IOException {
        InputStream input;
        try {
            input = resolver.openInputStream(uri);
        } catch (SecurityException e) {
            throw new IOException("The selected image is no longer available", e);
        }
        if (input == null) {
            throw new IOException("The selected image could not be opened");
        }
        return new LimitedInputStream(input, MAX_SOURCE_BYTES);
    }

    private static final class LimitedInputStream extends FilterInputStream {
        private final long maximum;
        private long count;

        LimitedInputStream(InputStream input, long maximum) {
            super(input);
            this.maximum = maximum;
        }

        @Override
        public int read() throws IOException {
            int value = in.read();
            if (value >= 0) {
                count++;
                checkLimit();
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = in.read(buffer, offset, length);
            if (read > 0) {
                count += read;
                checkLimit();
            }
            return read;
        }

        @Override
        public long skip(long byteCount) throws IOException {
            long skipped = 0L;
            byte[] discard = new byte[8192];
            while (skipped < byteCount) {
                int count = read(discard, 0, (int) Math.min(discard.length, byteCount - skipped));
                if (count < 0) {
                    break;
                }
                if (count == 0) {
                    continue;
                }
                skipped += count;
            }
            return skipped;
        }

        private void checkLimit() throws IOException {
            if (count > maximum) {
                throw new IOException("Selected image is too large");
            }
        }
    }

    private static File photoDirectory(Context context, boolean create) throws IOException {
        File directory = new File(context.getFilesDir(), PHOTO_DIRECTORY);
        if (create && !directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Private photo storage is unavailable");
        }
        if (!directory.exists()) {
            return null;
        }
        if (!directory.isDirectory() || directory.getCanonicalFile().getParentFile() == null
                || !directory.getCanonicalFile().getParentFile().equals(context.getFilesDir().getCanonicalFile())) {
            throw new IOException("Private photo storage is invalid");
        }
        return directory;
    }

    private static long querySize(ContentResolver resolver, Uri uri) {
        Cursor cursor = null;
        try {
            cursor = resolver.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (index >= 0 && !cursor.isNull(index)) {
                    return cursor.getLong(index);
                }
            }
        } catch (RuntimeException ignored) {
            // Some document providers do not expose a size column. The stream
            // limit remains enforced while reading.
        } finally {
            closeQuietly(cursor);
        }
        return -1L;
    }

    private static String queryDisplayName(ContentResolver resolver, Uri uri) {
        Cursor cursor = null;
        try {
            cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0 && !cursor.isNull(index)) {
                    return sanitizeDisplayName(cursor.getString(index));
                }
            }
        } catch (RuntimeException ignored) {
            // A display name is helpful but is not required to import the pixels.
        } finally {
            closeQuietly(cursor);
        }
        return "Photo";
    }

    private static String saveNameIfMissing(Context context, String digest, String proposedName) {
        SharedPreferences prefs = WallpaperScenes.prefs(context);
        String key = NAME_PREF_PREFIX + digest;
        String existing = prefs.getString(key, null);
        if (existing != null && !existing.trim().isEmpty()) {
            return existing;
        }
        String safeName = sanitizeDisplayName(proposedName);
        if (safeName.isEmpty()) {
            safeName = fallbackName(digest);
        }
        if (!prefs.edit().putString(key, safeName).commit()) {
            return fallbackName(digest);
        }
        return safeName;
    }

    private static String sanitizeDisplayName(String name) {
        if (name == null) {
            return "";
        }
        StringBuilder clean = new StringBuilder(Math.min(name.length(), MAX_DISPLAY_NAME_CHARS));
        for (int i = 0; i < name.length() && clean.length() < MAX_DISPLAY_NAME_CHARS; i++) {
            char ch = name.charAt(i);
            if (Character.isISOControl(ch) || ch == '/' || ch == '\\') {
                continue;
            }
            clean.append(ch);
        }
        return clean.toString().trim();
    }

    private static String fallbackName(String digest) {
        return "Photo " + digest.substring(0, Math.min(8, digest.length())).toUpperCase(Locale.US);
    }

    private static int readExifOrientation(ContentResolver resolver, Uri uri) throws IOException {
        byte[] prefix;
        try (InputStream input = openBoundedInput(resolver, uri)) {
            prefix = readPrefix(input, MAX_EXIF_PREFIX_BYTES);
        }
        if (prefix.length >= 4 && unsigned(prefix[0]) == 0xff && unsigned(prefix[1]) == 0xd8) {
            return jpegOrientation(prefix);
        }
        if (prefix.length >= 8 && isPng(prefix)) {
            return pngOrientation(prefix);
        }
        if (prefix.length >= 12 && isWebp(prefix)) {
            return webpOrientation(resolver, uri);
        }
        return 1;
    }

    private static byte[] readPrefix(InputStream input, int maximum) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(maximum, 16384));
        byte[] buffer = new byte[8192];
        int total = 0;
        while (total < maximum) {
            int count = input.read(buffer, 0, Math.min(buffer.length, maximum - total));
            if (count < 0) {
                break;
            }
            if (count == 0) {
                continue;
            }
            output.write(buffer, 0, count);
            total += count;
        }
        return output.toByteArray();
    }

    private static int jpegOrientation(byte[] data) {
        int index = 2;
        int segments = 0;
        while (index + 4 <= data.length && segments++ < 256) {
            if (unsigned(data[index]) != 0xff) {
                return 1;
            }
            while (index < data.length && unsigned(data[index]) == 0xff) {
                index++;
            }
            if (index >= data.length) {
                break;
            }
            int marker = unsigned(data[index++]);
            if (marker == 0xda || marker == 0xd9) {
                break;
            }
            if (marker == 0xd8 || marker == 0x01 || (marker >= 0xd0 && marker <= 0xd7)) {
                continue;
            }
            if (index + 2 > data.length) {
                break;
            }
            int length = unsigned(data[index]) * 256 + unsigned(data[index + 1]);
            if (length < 2) {
                return 1;
            }
            int payload = index + 2;
            int end = index + length;
            if (end < payload || end > data.length) {
                break;
            }
            if (marker == 0xe1 && end - payload >= 6
                    && data[payload] == 'E' && data[payload + 1] == 'x'
                    && data[payload + 2] == 'i' && data[payload + 3] == 'f'
                    && data[payload + 4] == 0 && data[payload + 5] == 0) {
                int orientation = tiffOrientation(data, payload + 6, end);
                if (orientation != 1) {
                    return orientation;
                }
            }
            index = end;
        }
        return 1;
    }

    private static boolean isPng(byte[] data) {
        return data[0] == (byte) 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G'
                && data[4] == 0x0d && data[5] == 0x0a && data[6] == 0x1a && data[7] == 0x0a;
    }

    private static int pngOrientation(byte[] data) {
        int index = 8;
        int chunks = 0;
        while (index + 12 <= data.length && chunks++ < 256) {
            long length = unsignedInt(data, index);
            if (length > Integer.MAX_VALUE) {
                return 1;
            }
            int dataStart = index + 8;
            long endLong = (long) dataStart + length + 4L;
            if (endLong > data.length || endLong < dataStart) {
                return 1;
            }
            int end = (int) endLong;
            if (matches(data, index + 4, "eXIf")) {
                int tiffStart = dataStart;
                if (length >= 6 && data[tiffStart] == 'E' && data[tiffStart + 1] == 'x'
                        && data[tiffStart + 2] == 'i' && data[tiffStart + 3] == 'f') {
                    tiffStart += 6;
                }
                return tiffOrientation(data, tiffStart, end - 4);
            }
            if (matches(data, index + 4, "IEND")) {
                break;
            }
            index = end;
        }
        return 1;
    }

    private static boolean isWebp(byte[] data) {
        return data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P';
    }

    private static int webpOrientation(ContentResolver resolver, Uri uri) throws IOException {
        try (InputStream input = openBoundedInput(resolver, uri)) {
            byte[] header = new byte[12];
            if (!readFully(input, header, 0, header.length) || !isWebp(header)) {
                return 1;
            }
            long riffSize = unsignedIntLittle(header, 4);
            long remaining = riffSize - 4L; // The RIFF size includes the WEBP fourcc.
            if (remaining < 8L || riffSize > MAX_SOURCE_BYTES) {
                return 1;
            }
            int chunks = 0;
            byte[] chunkHeader = new byte[8];
            while (remaining >= 8L && chunks++ < 4096) {
                if (!readFully(input, chunkHeader, 0, chunkHeader.length)) {
                    return 1;
                }
                long length = unsignedIntLittle(chunkHeader, 4);
                long paddedLength = length + (length & 1L);
                if (paddedLength < length || paddedLength > remaining - 8L) {
                    return 1;
                }
                if (matches(chunkHeader, 0, "EXIF")) {
                    if (length > MAX_EXIF_PREFIX_BYTES) {
                        return 1;
                    }
                    byte[] exif = new byte[(int) length];
                    if (!readFully(input, exif, 0, exif.length)) {
                        return 1;
                    }
                    int tiffStart = 0;
                    if (exif.length >= 6 && exif[0] == 'E' && exif[1] == 'x'
                            && exif[2] == 'i' && exif[3] == 'f') {
                        tiffStart = 6;
                    }
                    return tiffOrientation(exif, tiffStart, exif.length);
                }
                if (!skipFully(input, paddedLength)) {
                    return 1;
                }
                remaining -= 8L + paddedLength;
            }
        }
        return 1;
    }

    private static boolean readFully(InputStream input, byte[] buffer, int offset, int length) throws IOException {
        int total = 0;
        while (total < length) {
            int count = input.read(buffer, offset + total, length - total);
            if (count < 0) {
                return false;
            }
            if (count == 0) {
                continue;
            }
            total += count;
        }
        return true;
    }

    private static boolean skipFully(InputStream input, long length) throws IOException {
        byte[] discard = new byte[8192];
        long remaining = length;
        while (remaining > 0L) {
            int count = input.read(discard, 0, (int) Math.min(discard.length, remaining));
            if (count < 0) {
                return false;
            }
            if (count == 0) {
                continue;
            }
            remaining -= count;
        }
        return true;
    }

    private static int tiffOrientation(byte[] data, int start, int end) {
        if (start < 0 || end > data.length || start + 8 > end) {
            return 1;
        }
        boolean littleEndian;
        if (data[start] == 'I' && data[start + 1] == 'I') {
            littleEndian = true;
        } else if (data[start] == 'M' && data[start + 1] == 'M') {
            littleEndian = false;
        } else {
            return 1;
        }
        if (readU16(data, start + 2, littleEndian) != 42) {
            return 1;
        }
        long ifdOffset = readU32(data, start + 4, littleEndian);
        long ifdLong = (long) start + ifdOffset;
        if (ifdLong < start || ifdLong + 2 > end) {
            return 1;
        }
        int ifd = (int) ifdLong;
        int entries = readU16(data, ifd, littleEndian);
        long entriesEnd = (long) ifd + 2L + (long) entries * 12L;
        if (entriesEnd + 4L > end) {
            return 1;
        }
        for (int i = 0; i < entries; i++) {
            int entry = ifd + 2 + i * 12;
            if (readU16(data, entry, littleEndian) != 0x0112) {
                continue;
            }
            int type = readU16(data, entry + 2, littleEndian);
            long count = readU32(data, entry + 4, littleEndian);
            if (type != 3 || count < 1L) {
                return 1;
            }
            int value = readU16(data, entry + 8, littleEndian);
            return value >= 1 && value <= 8 ? value : 1;
        }
        return 1;
    }

    private static int readU16(byte[] data, int offset, boolean littleEndian) {
        if (littleEndian) {
            return unsigned(data[offset]) | (unsigned(data[offset + 1]) << 8);
        }
        return (unsigned(data[offset]) << 8) | unsigned(data[offset + 1]);
    }

    private static long readU32(byte[] data, int offset, boolean littleEndian) {
        if (littleEndian) {
            return (long) unsigned(data[offset]) | ((long) unsigned(data[offset + 1]) << 8)
                    | ((long) unsigned(data[offset + 2]) << 16) | ((long) unsigned(data[offset + 3]) << 24);
        }
        return ((long) unsigned(data[offset]) << 24) | ((long) unsigned(data[offset + 1]) << 16)
                | ((long) unsigned(data[offset + 2]) << 8) | (long) unsigned(data[offset + 3]);
    }

    private static int unsigned(byte value) {
        return value & 0xff;
    }

    private static long unsignedInt(byte[] data, int offset) {
        return ((long) unsigned(data[offset]) << 24) | ((long) unsigned(data[offset + 1]) << 16)
                | ((long) unsigned(data[offset + 2]) << 8) | (long) unsigned(data[offset + 3]);
    }

    private static long unsignedIntLittle(byte[] data, int offset) {
        return (long) unsigned(data[offset]) | ((long) unsigned(data[offset + 1]) << 8)
                | ((long) unsigned(data[offset + 2]) << 16) | ((long) unsigned(data[offset + 3]) << 24);
    }

    private static boolean matches(byte[] data, int offset, String text) {
        if (offset < 0 || offset + text.length() > data.length) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (data[offset + i] != (byte) text.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasExpectedDigest(File file, String expected) throws IOException {
        MessageDigest digest = newSha256();
        try (InputStream input = new DigestInputStream(new FileInputStream(file), digest)) {
            byte[] buffer = new byte[16384];
            while (input.read(buffer) >= 0) {
                // DigestInputStream updates as bytes are consumed.
            }
        }
        return expected.equals(toHex(digest.digest()));
    }

    private static MessageDigest newSha256() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 is unavailable", e);
        }
    }

    private static String toHex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] hex = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            hex[i * 2] = digits[value >>> 4];
            hex[i * 2 + 1] = digits[value & 0x0f];
        }
        return new String(hex);
    }

    private static void recycle(Bitmap bitmap) {
        if (bitmap != null && !bitmap.isRecycled()) {
            bitmap.recycle();
        }
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Cleanup must not hide the import result or the primary exception.
        }
    }
}
