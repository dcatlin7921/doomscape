package com.doomscape.wallpaper;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Private, content-addressed storage for standalone Doom IWAD files.
 *
 * Imports preserve the source bytes. Only classic episode-format Doom IWADs
 * are accepted in this build; add-on PWADs, Raven games, archives, and
 * Doom-II-style MAP## IWADs are reported as unsupported.
 */
public final class WadLibrary {
    /** ID for Freedoom data already saved by older installs. */
    public static final String DEFAULT_ID = "freedoom";
    // The legacy file used a fixed save directory. A second import of the
    // very same game must not silently start a different campaign.
    private static final String LEGACY_FREEDOOM_SHA256 =
            "7323bcc168c5a45ff10749b339960e98314740a734c30d4b9f3337001f9e703d";
    private static final String LEGACY_NAME = "Freedoom Phase 1 (saved)";
    public static final long MAX_IMPORT_BYTES = 128L * 1024L * 1024L;
    private static final String SUPPORTED_GAME_FILES =
            "Import freedoom1.wad (Phase 1) or your own DOOM.WAD.";
    private static final String SHORT_FILE =
            "The file is too short to be a complete game. " + SUPPORTED_GAME_FILES;
    private static final String FILE_TOO_LARGE =
            "The file exceeds 128 MiB. " + SUPPORTED_GAME_FILES;

    private static final String TAG = "DoomScape";
    private static final String PREFS = "doomscape_wad_library";
    private static final String KEY_SELECTED = "selected_id";
    private static final String KEY_NAME_PREFIX = "name_";
    private static final int MAX_LUMPS = 250_000;
    private static final Object PUBLISH_LOCK = new Object();

    private static final Set<String> MAP_CORE = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("THINGS", "LINEDEFS", "SIDEDEFS", "VERTEXES",
                    "SEGS", "SSECTORS", "NODES", "SECTORS", "REJECT", "BLOCKMAP")));

    private static final Map<String, Integer> MAP_CORE_MIN_SIZE = mapCoreMinimums();

    private static final Map<String, HashCache> HASH_CACHE = new HashMap<>();

    private WadLibrary() {}

    /** User-facing metadata for one installed IWAD. */
    public static class Entry {
        public final String id;
        public final String sha256;
        public final String displayName;
        public final List<String> maps;
        public final boolean legacyFreedoom;
        public final boolean repaired;

        private Entry(String id, String sha256, String displayName,
                      List<String> maps, boolean legacyFreedoom) {
            this(id, sha256, displayName, maps, legacyFreedoom, false);
        }

        private Entry(String id, String sha256, String displayName,
                      List<String> maps, boolean legacyFreedoom, boolean repaired) {
            this.id = id;
            this.sha256 = sha256;
            this.displayName = displayName;
            this.maps = Collections.unmodifiableList(new ArrayList<>(maps));
            this.legacyFreedoom = legacyFreedoom;
            this.repaired = repaired;
        }
    }

    /** Resolved selection, including the app-private IWAD path for the engine. */
    public static final class Selection extends Entry {
        public final File file;

        private Selection(File file, String id, String sha256, String displayName,
                          List<String> maps, boolean legacyFreedoom) {
            super(id, sha256, displayName, maps, legacyFreedoom);
            this.file = file;
        }
    }

    /** Parsed, validated map metadata. Package-visible for focused parser checks. */
    static final class Metadata {
        final List<String> maps;
        final int episodeCount;
        final long fileLength;

        Metadata(List<String> maps, int episodeCount, long fileLength) {
            this.maps = Collections.unmodifiableList(new ArrayList<>(maps));
            this.episodeCount = episodeCount;
            this.fileLength = fileLength;
        }
    }

    /** Return the selected ID, or the legacy Freedoom ID if that data is already on disk. */
    public static String selectedId(Context context) {
        String value = preferences(context).getString(KEY_SELECTED, null);
        if (value != null && !value.isEmpty()) return value;
        return hasLegacyFreedoom(context) ? DEFAULT_ID : null;
    }

    /** Fast availability check for setup and placeholder UI. The engine validates on start. */
    public static boolean hasSelectedFile(Context context) {
        Context app = applicationContext(context);
        String id = selectedId(app);
        if (DEFAULT_ID.equals(id)) return hasLegacyFreedoom(app);
        return isDigest(id) && importedFile(app, id).isFile();
    }

    public static boolean hasLegacyFreedoom(Context context) {
        return legacyFreedoomFile(applicationContext(context)).isFile();
    }

    private static File legacyFreedoomFile(Context context) {
        return new File(context.getFilesDir(), "freedoom1.wad");
    }

    /** Return null before the first selection. Missing selected data raises an error. */
    public static Selection getSelected(Context context) throws IOException {
        String id = selectedId(context);
        return id == null ? null : resolve(context, id);
    }

    /** Resolve a known library id to its private WAD file and map list. */
    public static Selection resolve(Context context, String id) throws IOException {
        Context app = applicationContext(context);
        if (DEFAULT_ID.equals(id)) return resolveDefault(app);
        if (!isDigest(id)) throw new IOException("Unknown Doom IWAD selection.");

        File file = importedFile(app, id);
        if (!file.isFile()) {
            throw new IOException("The selected Doom IWAD is missing from app storage. "
                    + "Re-import it or select another IWAD.");
        }
        Metadata metadata;
        try {
            metadata = inspect(file);
            String actual = sha256Cached(file);
            if (!id.equals(actual)) {
                throw new IOException("The stored IWAD no longer matches its SHA-256 identity. "
                        + "Re-import it or select another IWAD.");
            }
        } catch (IOException e) {
            throw new IOException("The selected Doom IWAD is damaged or unsupported: "
                    + e.getMessage(), e);
        }
        String displayName = storedDisplayName(app, id);
        return new Selection(file, id, id, displayName, metadata.maps, false);
    }

    /** Offer saved and imported games together, keeping each original save path. */
    public static List<Entry> listGames(Context context) {
        Context app = applicationContext(context);
        File directory = wadDirectory(app);
        File[] files = directory.listFiles();
        List<Entry> out = new ArrayList<>();
        if (hasLegacyFreedoom(app)) {
            try {
                out.add(resolveDefault(app));
            } catch (IOException ignored) {
                // The user can repair this profile by importing the original file.
            }
        }
        if (files == null) return out;
        Arrays.sort(files, new Comparator<File>() {
            @Override
            public int compare(File left, File right) {
                return left.getName().compareTo(right.getName());
            }
        });
        for (File file : files) {
            String name = file.getName();
            if (!name.endsWith(".wad")) continue;
            String id = name.substring(0, name.length() - 4);
            if (!isDigest(id) || !file.isFile()) continue;
            try {
                Metadata metadata = inspect(file);
                if (!id.equals(sha256Cached(file))) continue;
                String displayName = storedDisplayName(app, id);
                out.add(new Entry(id, id, displayName, metadata.maps, false));
            } catch (IOException ignored) {
                // Keep damaged app-private files untouched; they are not usable entries.
            }
        }
        return out;
    }

    /**
     * Persist an existing choice only after it resolves to a valid IWAD and the
     * preference commit succeeds. False leaves the previous choice intact.
     */
    public static boolean select(Context context, String id) {
        if (id == null) return false;
        try {
            resolve(context, id);
        } catch (IOException invalid) {
            return false;
        }
        return preferences(context).edit().putString(KEY_SELECTED, id).commit();
    }

    /**
     * Copy a selected local SAF document into app-private storage. The URI is
     * used only for this stream and is never persisted.
     */
    public static Entry importDocument(Context context, Uri uri) throws IOException {
        if (uri == null) throw new IOException("Choose a local Doom IWAD file first.");
        String scheme = uri.getScheme();
        if (!"content".equalsIgnoreCase(scheme) && !"file".equalsIgnoreCase(scheme)) {
            throw new IOException("Only local Android document and file URIs are supported.");
        }
        Context app = applicationContext(context);
        ContentResolver resolver = app.getContentResolver();
        String displayName = documentName(resolver, uri);
        InputStream opened;
        try {
            opened = resolver.openInputStream(uri);
        } catch (IOException | SecurityException e) {
            throw new IOException("Could not open the selected local document.", e);
        }
        if (opened == null) throw new IOException("The selected document could not be opened.");
        return importStream(app, opened, displayName);
    }

    /**
     * Validate a local file without changing it. Package-visible for parser
     * verification using a tiny synthetic fixture or a user-supplied WAD path.
     */
    static Metadata inspect(File file) throws IOException {
        if (file == null || !file.isFile()) throw new IOException("File is unavailable.");
        long length = file.length();
        if (length < 12L) throw new IOException(SHORT_FILE);
        if (length > MAX_IMPORT_BYTES) {
            throw new IOException(FILE_TOO_LARGE);
        }

        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            byte[] header = new byte[12];
            raf.readFully(header);
            String magic = new String(header, 0, 4, "US-ASCII");
            if ("PWAD".equals(magic)) {
                throw new IOException("This PWAD is an add-on. DoomScape needs a standalone game. "
                        + SUPPORTED_GAME_FILES);
            }
            if (!"IWAD".equals(magic)) {
                String archive = archiveType(header, 12);
                if (archive == null) archive = tarArchiveType(raf, length);
                if (archive != null) {
                    throw archiveError(archive);
                }
                throw new IOException("The file does not contain a standalone game (IWAD). "
                        + SUPPORTED_GAME_FILES);
            }

            long lumpCount = unsignedIntLE(header, 4);
            long directoryOffset = unsignedIntLE(header, 8);
            if (lumpCount < 1 || lumpCount > MAX_LUMPS) {
                throw new IOException("The game file has an invalid entry count. "
                        + "Try a fresh copy of the original game file.");
            }
            long directoryBytes = lumpCount * 16L;
            if (directoryOffset < 12L || directoryOffset > length
                    || directoryBytes > length - directoryOffset) {
                throw new IOException("The game file has a damaged directory. "
                        + "Try a fresh copy of the original game file.");
            }

            Map<String, Boolean> episodeLevels = new HashMap<>();
            Set<String> allNames = new HashSet<>();
            Map<String, Long> allLumpSizes = new HashMap<>();
            boolean hasNumberedMap = false;
            MapBuilder current = null;
            raf.seek(directoryOffset);
            byte[] entry = new byte[16];
            for (int i = 0; i < (int) lumpCount; i++) {
                raf.readFully(entry);
                long filePosition = unsignedIntLE(entry, 0);
                long lumpSize = unsignedIntLE(entry, 4);
                if (lumpSize > 0) {
                    if (filePosition < 12L || filePosition > directoryOffset
                            || lumpSize > directoryOffset - filePosition) {
                        throw new IOException("The game file points to data outside its bounds. "
                                + "Try a fresh copy of the original game file.");
                    }
                } else if (filePosition > directoryOffset) {
                    throw new IOException("The game file has a damaged empty entry. "
                            + "Try a fresh copy of the original game file.");
                }
                String lumpName = decodeLumpName(entry, 8);
                if (lumpName.isEmpty()) continue;
                allNames.add(lumpName);
                allLumpSizes.put(lumpName, lumpSize);

                if (isEpisodeMap(lumpName) || isNumberedMap(lumpName)) {
                    if (current != null) episodeLevels.put(current.name, current.isPlayable());
                    if (isNumberedMap(lumpName)) hasNumberedMap = true;
                    current = new MapBuilder(lumpName, lumpSize == 0L);
                } else if (current != null && MAP_CORE.contains(lumpName)) {
                    current.record(lumpName, lumpSize);
                }
            }
            if (current != null) episodeLevels.put(current.name, current.isPlayable());

            if (hasNumberedMap) {
                throw new IOException("MAP01-style games such as Doom II and Freedoom Phase 2 "
                        + "are unsupported. " + SUPPORTED_GAME_FILES);
            }
            if (allNames.contains("ADVISOR") && allNames.contains("TINTTAB")
                    && allNames.contains("SNDCURVE")) {
                throw new IOException("The Heretic game format is unsupported. "
                        + SUPPORTED_GAME_FILES);
            }
            if (!hasMinimum(allLumpSizes, "PLAYPAL", 768L)
                    || !hasMinimum(allLumpSizes, "COLORMAP", 256L)
                    || !hasMinimum(allLumpSizes, "PNAMES", 4L)
                    || !hasMinimum(allLumpSizes, "TEXTURE1", 4L)) {
                throw new IOException("The file is missing required Doom colors or textures. "
                        + SUPPORTED_GAME_FILES);
            }

            List<String> maps = validateEpisodes(episodeLevels);
            return new Metadata(maps, maps.size() / 9, length);
        } catch (FileNotFoundException e) {
            throw new IOException("Could not read the WAD file.", e);
        }
    }

    private static List<String> validateEpisodes(Map<String, Boolean> levels)
            throws IOException {
        boolean[] complete = new boolean[5];
        boolean sawAny = false;
        for (int episode = 1; episode <= 4; episode++) {
            int present = 0;
            boolean allPlayable = true;
            for (int map = 1; map <= 9; map++) {
                String label = "E" + episode + "M" + map;
                Boolean playable = levels.get(label);
                if (playable != null) {
                    present++;
                    if (!playable) allPlayable = false;
                } else {
                    allPlayable = false;
                }
            }
            if (present > 0) {
                sawAny = true;
                if (present != 9 || !allPlayable) {
                    throw new IOException("Episode E" + episode + " is incomplete. "
                            + SUPPORTED_GAME_FILES);
                }
                complete[episode] = true;
            }
        }
        for (String label : levels.keySet()) {
            if (!isEpisodeMap(label)) continue;
            int episode = label.charAt(1) - '0';
            if (episode < 1 || episode > 4) {
                throw new IOException("The file has an unsupported episode outside E1–E4. "
                        + SUPPORTED_GAME_FILES);
            }
        }
        if (!sawAny || !complete[1]) {
            throw new IOException("The file is missing a complete first Doom episode (E1M1–E1M9). "
                    + SUPPORTED_GAME_FILES);
        }

        int episodeCount = 1;
        if (complete[2] || complete[3] || complete[4]) {
            if (!complete[2] || !complete[3]) {
                throw new IOException("Doom episodes must be complete and in sequence from E1. "
                        + SUPPORTED_GAME_FILES);
            }
            episodeCount = 3;
            if (complete[4]) episodeCount = 4;
        }
        for (int episode = episodeCount + 1; episode <= 4; episode++) {
            if (complete[episode]) {
                throw new IOException("Doom episodes must be complete and in sequence from E1. "
                        + SUPPORTED_GAME_FILES);
            }
        }

        List<String> maps = new ArrayList<>(episodeCount * 9);
        for (int episode = 1; episode <= episodeCount; episode++) {
            for (int map = 1; map <= 9; map++) maps.add("E" + episode + "M" + map);
        }
        return maps;
    }

    private static boolean hasMinimum(Map<String, Long> lumps, String name, long size) {
        Long found = lumps.get(name);
        return found != null && found >= size;
    }

    private static Entry importStream(Context app, InputStream source, String displayName)
            throws IOException {
        File directory = wadDirectory(app);
        if (!directory.isDirectory() && !directory.mkdirs()) {
            closeQuietly(source);
            throw new IOException("Could not create private Doom IWAD storage.");
        }
        final File temporary;
        try {
            temporary = File.createTempFile("wad-import-", ".part", directory);
        } catch (IOException e) {
            closeQuietly(source);
            throw e;
        }
        try {
            MessageDigest digest = sha256Digest();
            byte[] buffer = new byte[65536];
            byte[] prefix = new byte[12];
            int prefixLength = 0;
            long copied = 0;
            try (InputStream in = source; FileOutputStream out = new FileOutputStream(temporary)) {
                int n;
                while ((n = in.read(buffer)) != -1) {
                    if (n == 0) continue;
                    if (copied > MAX_IMPORT_BYTES - n) {
                        throw new IOException(FILE_TOO_LARGE);
                    }
                    if (prefixLength < prefix.length) {
                        int take = Math.min(n, prefix.length - prefixLength);
                        System.arraycopy(buffer, 0, prefix, prefixLength, take);
                        prefixLength += take;
                        String archive = archiveType(prefix, prefixLength);
                        if (archive != null) throw archiveError(archive);
                    }
                    out.write(buffer, 0, n);
                    digest.update(buffer, 0, n);
                    copied += n;
                }
                out.flush();
                out.getFD().sync();
            }
            if (copied < 12L) throw new IOException(SHORT_FILE);

            Metadata metadata = inspect(temporary);
            String id = toHex(digest.digest());
            String safeName = sanitizeDisplayName(displayName);
            return publish(app, temporary, id, safeName, metadata);
        } finally {
            if (temporary.exists() && !temporary.delete()) {
                DiagLog.w(TAG, "could not remove temporary WAD import file");
            }
        }
    }

    private static boolean usesLegacyProfile(Context app, String id) {
        if (!LEGACY_FREEDOOM_SHA256.equals(id)) return false;
        String selected = selectedId(app);
        // If an earlier import has its own saves, keep both profiles intact.
        File importedUsers = new File(app.getFilesDir(), "iwad-users");
        if (id.equals(selected) || importedFile(app, id).exists()
                || new File(importedUsers, id).isDirectory()) return false;
        // Only a previous install has this file, selection or save directory.
        return hasLegacyFreedoom(app) || DEFAULT_ID.equals(selected)
                || new File(app.getFilesDir(), "user").isDirectory();
    }

    private static Entry publish(Context app, File temporary, String id,
                                 String displayName, Metadata metadata) throws IOException {
        synchronized (PUBLISH_LOCK) {
            boolean legacy = usesLegacyProfile(app, id);
            File target = legacy ? legacyFreedoomFile(app) : importedFile(app, id);
            boolean exists = target.exists();
            if (exists && !target.isFile()) {
                throw new IOException("The IWAD library path is occupied by something other than a file.");
            }
            String resultName = legacy ? LEGACY_NAME
                    : hasStoredDisplayName(app, id) ? storedDisplayName(app, id) : displayName;
            // Re-read the actual bytes here. Repair must detect even same-size damage.
            boolean repair = exists && !id.equals(sha256(target));
            if (!legacy) persistDisplayName(app, id, resultName);
            try {
                if (repair) {
                    // Keep the damaged file for recovery. Linking leaves the old WAD in place
                    // until an atomic rename publishes the staged, already verified bytes.
                    File backup = new File(target.getParentFile(),
                            id + "." + UUID.randomUUID() + ".damaged");
                    Os.link(target.getAbsolutePath(), backup.getAbsolutePath());
                }
                if (!exists || repair) Os.rename(temporary.getAbsolutePath(), target.getAbsolutePath());
            } catch (ErrnoException e) {
                throw new IOException("Could not atomically publish the validated Doom IWAD.", e);
            }
            rememberHash(target, id);
            return new Entry(legacy ? DEFAULT_ID : id, id, resultName, metadata.maps,
                    legacy, repair || (legacy && !exists));
        }
    }

    private static Selection resolveDefault(Context app) throws IOException {
        File file = legacyFreedoomFile(app);
        if (!file.isFile()) {
            throw new IOException("Saved Freedoom data is missing. Import Freedoom Phase 1 again "
                    + "or select another IWAD.");
        }
        Metadata metadata;
        String digest;
        try {
            metadata = inspect(file);
            digest = sha256Cached(file);
        } catch (IOException e) {
            throw new IOException("Saved Freedoom data is damaged: " + e.getMessage(), e);
        }
        return new Selection(file, DEFAULT_ID, digest, LEGACY_NAME,
                metadata.maps, true);
    }

    private static String documentName(ContentResolver resolver, Uri uri) {
        Cursor cursor = null;
        try {
            cursor = resolver.query(uri, new String[] { OpenableColumns.DISPLAY_NAME },
                    null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) return sanitizeDisplayName(cursor.getString(index));
            }
        } catch (RuntimeException ignored) {
            // Providers may not expose display metadata; the WAD bytes remain authoritative.
        } finally {
            if (cursor != null) cursor.close();
        }
        String segment = uri.getLastPathSegment();
        return sanitizeDisplayName(segment == null ? "Imported Doom IWAD" : segment);
    }

    private static String sanitizeDisplayName(String value) {
        if (value == null) return "Imported Doom IWAD";
        StringBuilder clean = new StringBuilder();
        boolean pendingSpace = false;
        for (int i = 0; i < value.length() && clean.length() < 80; i++) {
            char c = value.charAt(i);
            if (c == '/' || c == '\\' || Character.isISOControl(c)) {
                pendingSpace = clean.length() > 0;
            } else if (Character.isWhitespace(c)) {
                pendingSpace = clean.length() > 0;
            } else {
                if (pendingSpace && clean.length() < 80) clean.append(' ');
                pendingSpace = false;
                clean.append(c);
            }
        }
        String result = clean.toString().trim();
        return result.isEmpty() ? "Imported Doom IWAD" : result;
    }

    private static boolean hasStoredDisplayName(Context context, String id) {
        return preferences(context).contains(KEY_NAME_PREFIX + id);
    }

    private static String storedDisplayName(Context context, String id) {
        String value = preferences(context).getString(KEY_NAME_PREFIX + id, null);
        return value == null ? "Doom IWAD " + id.substring(0, 8)
                : sanitizeDisplayName(value);
    }

    private static void persistDisplayName(Context context, String id, String name)
            throws IOException {
        if (!preferences(context).edit().putString(KEY_NAME_PREFIX + id, name).commit()) {
            throw new IOException("Could not save Doom IWAD library metadata.");
        }
    }

    private static SharedPreferences preferences(Context context) {
        return applicationContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static Context applicationContext(Context context) {
        Context app = context.getApplicationContext();
        return app == null ? context : app;
    }

    private static File wadDirectory(Context context) {
        return new File(context.getFilesDir(), "wads");
    }

    private static File importedFile(Context context, String id) {
        return new File(wadDirectory(context), id + ".wad");
    }

    private static boolean isDigest(String id) {
        if (id == null || id.length() != 64) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    private static String sha256Cached(File file) throws IOException {
        String path = file.getAbsolutePath();
        long length = file.length();
        long modified = file.lastModified();
        synchronized (HASH_CACHE) {
            HashCache cached = HASH_CACHE.get(path);
            if (cached != null && cached.length == length && cached.modified == modified) {
                return cached.digest;
            }
        }
        String value = sha256(file);
        synchronized (HASH_CACHE) {
            HASH_CACHE.put(path, new HashCache(length, modified, value));
        }
        return value;
    }

    private static String sha256(File file) throws IOException {
        MessageDigest digest = sha256Digest();
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[65536];
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (n > 0) digest.update(buffer, 0, n);
            }
        }
        return toHex(digest.digest());
    }

    private static void rememberHash(File file, String digest) {
        synchronized (HASH_CACHE) {
            HASH_CACHE.put(file.getAbsolutePath(),
                    new HashCache(file.length(), file.lastModified(), digest));
        }
    }

    private static MessageDigest sha256Digest() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IOException("SHA-256 is unavailable on this device.", impossible);
        }
    }

    private static String toHex(byte[] bytes) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            out[i * 2] = hex[value >>> 4];
            out[i * 2 + 1] = hex[value & 0x0f];
        }
        return new String(out);
    }

    private static Map<String, Integer> mapCoreMinimums() {
        Map<String, Integer> out = new HashMap<>();
        out.put("THINGS", 10);
        out.put("LINEDEFS", 14);
        out.put("SIDEDEFS", 30);
        out.put("VERTEXES", 4);
        out.put("SEGS", 12);
        out.put("SSECTORS", 4);
        out.put("NODES", 28);
        out.put("SECTORS", 26);
        out.put("REJECT", 0);
        out.put("BLOCKMAP", 8);
        return Collections.unmodifiableMap(out);
    }

    private static boolean isEpisodeMap(String name) {
        return name.length() == 4 && name.charAt(0) == 'E'
                && name.charAt(1) >= '1' && name.charAt(1) <= '9'
                && name.charAt(2) == 'M'
                && name.charAt(3) >= '1' && name.charAt(3) <= '9';
    }

    private static boolean isNumberedMap(String name) {
        return name.length() == 5 && name.startsWith("MAP")
                && name.charAt(3) >= '0' && name.charAt(3) <= '9'
                && name.charAt(4) >= '0' && name.charAt(4) <= '9';
    }

    private static long unsignedIntLE(byte[] bytes, int offset) {
        return ((long) bytes[offset] & 0xffL)
                | (((long) bytes[offset + 1] & 0xffL) << 8)
                | (((long) bytes[offset + 2] & 0xffL) << 16)
                | (((long) bytes[offset + 3] & 0xffL) << 24);
    }

    private static String decodeLumpName(byte[] bytes, int offset) {
        StringBuilder name = new StringBuilder(8);
        for (int i = 0; i < 8; i++) {
            int b = bytes[offset + i] & 0xff;
            if (b == 0) break;
            if (b < 0x20 || b > 0x7e) return "";
            name.append((char) b);
        }
        return name.toString().toUpperCase(Locale.US);
    }

    private static String archiveType(byte[] prefix, int length) {
        if (length >= 4 && prefix[0] == 'P' && prefix[1] == 'K'
                && ((prefix[2] == 3 && prefix[3] == 4)
                || (prefix[2] == 5 && prefix[3] == 6)
                || (prefix[2] == 7 && prefix[3] == 8))) return "ZIP";
        if (length >= 4 && prefix[0] == 'R' && prefix[1] == 'a'
                && prefix[2] == 'r' && prefix[3] == '!') return "RAR";
        if (length >= 6 && (prefix[0] & 0xff) == 0x37
                && (prefix[1] & 0xff) == 0x7a && (prefix[2] & 0xff) == 0xbc
                && (prefix[3] & 0xff) == 0xaf && (prefix[4] & 0xff) == 0x27
                && (prefix[5] & 0xff) == 0x1c) return "7z";
        if (length >= 2 && (prefix[0] & 0xff) == 0x1f
                && (prefix[1] & 0xff) == 0x8b) return "gzip";
        if (length >= 6 && (prefix[0] & 0xff) == 0xfd && prefix[1] == '7'
                && prefix[2] == 'z' && prefix[3] == 'X'
                && prefix[4] == 'Z') return "XZ";
        if (length >= 3 && prefix[0] == 'B' && prefix[1] == 'Z'
                && prefix[2] == 'h') return "bzip2";
        return null;
    }

    private static String tarArchiveType(RandomAccessFile raf, long fileLength)
            throws IOException {
        if (fileLength < 262L) return null;
        long original = raf.getFilePointer();
        try {
            raf.seek(257L);
            byte[] magic = new byte[5];
            raf.readFully(magic);
            return "ustar".equals(new String(magic, "US-ASCII")) ? "TAR" : null;
        } finally {
            raf.seek(original);
        }
    }

    private static IOException archiveError(String archive) {
        return new IOException("The selected file is a " + archive + " archive. Extract it, then "
                + "import freedoom1.wad (Phase 1) or your own DOOM.WAD.");
    }

    private static void closeQuietly(InputStream in) {
        if (in == null) return;
        try { in.close(); } catch (IOException ignored) {}
    }

    private static final class MapBuilder {
        final String name;
        final boolean markerIsEmpty;
        final Map<String, Long> core = new HashMap<>();

        MapBuilder(String name, boolean markerIsEmpty) {
            this.name = name;
            this.markerIsEmpty = markerIsEmpty;
        }

        void record(String lump, long length) {
            core.put(lump, length);
        }

        boolean isPlayable() {
            if (!markerIsEmpty) return false;
            for (Map.Entry<String, Integer> required : MAP_CORE_MIN_SIZE.entrySet()) {
                Long length = core.get(required.getKey());
                if (length == null || length < required.getValue()) return false;
                int recordSize = mapRecordSize(required.getKey());
                if (recordSize > 0 && length % recordSize != 0) return false;
            }
            return true;
        }

        private static int mapRecordSize(String lump) {
            if ("THINGS".equals(lump)) return 10;
            if ("LINEDEFS".equals(lump)) return 14;
            if ("SIDEDEFS".equals(lump)) return 30;
            if ("VERTEXES".equals(lump)) return 4;
            if ("SEGS".equals(lump)) return 12;
            if ("SSECTORS".equals(lump)) return 4;
            if ("NODES".equals(lump)) return 28;
            if ("SECTORS".equals(lump)) return 26;
            return 0;
        }
    }

    private static final class HashCache {
        final long length;
        final long modified;
        final String digest;
        HashCache(long length, long modified, String digest) {
            this.length = length;
            this.modified = modified;
            this.digest = digest;
        }
    }
}
