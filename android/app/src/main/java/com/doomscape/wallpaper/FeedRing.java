package com.doomscape.wallpaper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * The event feed's bounded history on disk.
 *
 * Format: one {@code <epochMillis>TAB<KIND>TAB<text>} record per line.
 * A malformed line from an older build is skipped.
 */
public final class FeedRing {

    /** The file name, in the app's files directory. */
    public static final String FILE_NAME = "feed_ring.txt";

    /** How many events the ring keeps. Bounded so it cannot grow without limit. */
    public static final int MAX_LINES = 64;

    /** Settings history window, separate from the overlay fade time. */
    public static final long RESTORE_WINDOW_MS = 30L * 60L * 1000L;

    private FeedRing() {}

    /** The path of the ring inside {@code filesDir}. */
    public static File fileIn(File filesDir) {
        return new File(filesDir, FILE_NAME);
    }

    /**
     * Read the ring, oldest first.
     *
     * A missing file is an empty history, not an error: the first run has no
     * history and that is the normal case. Lines that do not parse are skipped.
     */
    public static List<TelemetryWatcher.Event> read(File f) {
        List<TelemetryWatcher.Event> out = new ArrayList<>();
        if (f == null || !f.isFile()) return out;
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(new FileInputStream(f), "UTF-8"))) {
            LinkedHashSet<String> seen = new LinkedHashSet<>();
            String line;
            while ((line = r.readLine()) != null) {
                TelemetryWatcher.Event event = parse(line);
                if (event != null && seen.add(format(event))) out.add(event);
            }
        } catch (Exception e) {
            // A read failure means no history, never a crash on the settings
            // screen. The feed itself is unaffected: it does not read this.
            return out;
        }
        // Oldest first. The file is append-ordered already, but a ring that has
        // been rewritten after a crash need not be, and the callers all assume
        // the order.
        // List.sort() was added to Android's API surface in API 24. Use the
        // older Collections.sort() entry point for API 21-23 devices.
        Collections.sort(out, new Comparator<TelemetryWatcher.Event>() {
            @Override
            public int compare(TelemetryWatcher.Event a, TelemetryWatcher.Event b) {
                return Long.compare(a.atMs, b.atMs);
            }
        });
        return out;
    }

    /**
     * Parse one line, or null when it is not a usable record.
     *
     * Package-private so the test can drive the format directly rather than
     * going through a file for every malformed case.
     */
    public static TelemetryWatcher.Event parse(String line) {
        if (line == null) return null;
        String[] parts = line.split("\t", 3);
        if (parts.length != 3) return null;
        long atMs;
        try {
            atMs = Long.parseLong(parts[0].trim());
        } catch (NumberFormatException e) {
            return null;
        }
        if (atMs <= 0) return null;
        TelemetryWatcher.Kind kind;
        try {
            kind = TelemetryWatcher.Kind.valueOf(parts[1].trim());
        } catch (IllegalArgumentException e) {
            // A kind this build does not know about: a newer version wrote it,
            // or the line is corrupt. Either way it is not showable.
            return null;
        }
        String text = parts[2];
        if (text.isEmpty()) return null;
        return new TelemetryWatcher.Event(kind, text, atMs);
    }

    /** One line, as it is written. */
    public static String format(TelemetryWatcher.Event e) {
        return e.atMs + "\t" + e.kind.name() + "\t" + e.text;
    }

    /** Merge just the pending records and replace the small ring atomically. */
    public static synchronized boolean append(File file, List<TelemetryWatcher.Event> events) {
        if (file == null || events == null || events.isEmpty()) return false;
        File temporary = null;
        try {
            LinkedHashSet<String> lines = new LinkedHashSet<>();
            for (TelemetryWatcher.Event event : read(file)) lines.add(format(event));
            for (TelemetryWatcher.Event event : events) {
                if (event != null) lines.add(format(event));
            }

            File parent = file.getAbsoluteFile().getParentFile();
            if (!parent.isDirectory() && !parent.mkdirs()) {
                throw new java.io.IOException("could not create feed directory");
            }
            temporary = new File(parent, file.getName() + ".tmp");
            try (BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(new FileOutputStream(temporary), "UTF-8"))) {
                int skip = lines.size() - MAX_LINES;
                for (String line : lines) {
                    if (skip-- > 0) continue;
                    writer.write(line);
                    writer.newLine();
                }
            }
            if (!temporary.renameTo(file)) {
                throw new java.io.IOException("could not replace feed history");
            }
            return true;
        } catch (Exception e) {
            DiagLog.w("DoomScape", "could not persist the feed ring", e);
            return false;
        } finally {
            if (temporary != null && temporary.exists()) temporary.delete();
        }
    }

    /**
     * The events still worth restoring, oldest first, at most {@code max} of them.
     *
     * The window is the whole point of item 44. A ring is a file that outlives
     * the process, so on a device that has been idle overnight it holds events
     * from yesterday; presenting those as "what happened while you were away"
     * would be a worse lie than showing nothing. Anything older than
     * {@link #RESTORE_WINDOW_MS} is dropped here, in one place, so the wallpaper
     * and the settings screen cannot disagree about what "recent" means.
     */
    public static List<TelemetryWatcher.Event> restore(File f, long nowMs, int max) {
        List<TelemetryWatcher.Event> fresh = new ArrayList<>();
        long cutoff = nowMs - RESTORE_WINDOW_MS;
        for (TelemetryWatcher.Event e : read(f)) {
            if (e.atMs >= cutoff && e.atMs <= nowMs) fresh.add(e);
        }
        while (fresh.size() > max) fresh.remove(0);
        return fresh;
    }

    /**
     * The most recent event in the ring whatever its age, or null when there is
     * none. Used only to say "nothing recent; the last thing was N ago", which
     * is a more useful answer than a blank card.
     */
    public static TelemetryWatcher.Event mostRecent(File f) {
        List<TelemetryWatcher.Event> all = read(f);
        return all.isEmpty() ? null : all.get(all.size() - 1);
    }
}
