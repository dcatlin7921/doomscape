package com.doomscape.wallpaper;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;

/**
 * The app's persistent diagnostic log.
 *
 * WHY THIS EXISTS
 *
 * Everything DoomScape knew about its own failures went to logcat. That is fine
 * on a developer's desk and useless everywhere else: the buffer is small and
 * rotates within minutes on a busy device, it is unreadable without a PC and
 * adb, and it dies with the process. The failures worth diagnosing here are the
 * slow ones — a wallpaper that has been running for days, an engine that wedged
 * at 3am, a crash while the screen was off — and for those logcat is reliably
 * empty by the time anyone looks.
 *
 * So: one append-only file, bounded in size, with a severity and a tag on every
 * line, written from both the activity and the wallpaper service.
 *
 * WHAT IT IS NOT
 *
 * Not an analytics channel. Nothing here leaves the device except through the
 * user's own share action (see DiagProvider). Nothing identifies the user;
 * there is no account, no device id and no network code.
 *
 * THE RULES
 *
 *   1. Logging never breaks the app. Every entry point swallows its exceptions
 *      and records the failure in a counter instead. A wallpaper that dies
 *      because its log file was full would be a worse bug than the one it was
 *      trying to report.
 *   2. The file is bounded. Three files of 256 KB, oldest deleted first. The app
 *      can run for weeks on a device with almost no free space.
 *   3. A repeating event collapses to a count rather than filling the file. See
 *      {@link DiagLogCore.Throttle} — the 35-hour stuck bot is the reason.
 *   4. One event is one line, parseable back into its fields. See
 *      {@link DiagLogCore} — the format is pinned by proof/verify_diag_log.sh.
 *
 * The policy decisions live in DiagLogCore, which has no Android imports and is
 * unit-tested on the host. This class is the plumbing around it.
 */
public final class DiagLog {

    private static final String TAG = "DoomScape/Diag";

    /** Directory under filesDir(). */
    private static final String DIR = "diag";
    /** Newest file; the numbered ones are older. */
    private static final String CURRENT = "doomscape.log";

    /**
     * Rotation size per file.
     *
     * Chosen against the thing being diagnosed, not by feel: a sample line every
     * minute is about 120 bytes, so a day of sampling is ~170 KB. At 256 KB a
     * file holds more than a day of history, and three of them hold several —
     * enough to cover "it went wrong some time last night".
     */
    public static final long MAX_FILE_BYTES = 256L * 1024L;

    /**
     * How many files the log may occupy in total.
     *
     * Total ceiling is (MAX_FILES - 1) * MAX_FILE_BYTES plus the live file, so
     * under 1 MB. Deliberately small: this ships inside a wallpaper, and a
     * diagnostic aid that can fill a phone is a liability.
     */
    public static final int MAX_FILES = 3;

    /**
     * Identical events inside this window are counted, not written.
     *
     * One minute: long enough that a per-frame complaint becomes a single line
     * with a count, short enough that a genuinely intermittent fault still shows
     * its rhythm in the file.
     */
    private static final long THROTTLE_WINDOW_MS = 60_000L;

    /**
     * How many suppressions pass before a heartbeat line is written anyway.
     *
     * Without this, an event repeating for hours would appear exactly once and
     * the file would suggest it stopped.
     */
    private static final int THROTTLE_HEARTBEAT = 50;

    // ---- state ------------------------------------------------------------

    private static volatile Context appContext;
    private static volatile int level = DiagLogCore.DEFAULT_LEVEL;
    private static final Object LOCK = new Object();
    private static final DiagLogCore.Throttle THROTTLE =
            new DiagLogCore.Throttle(THROTTLE_WINDOW_MS, THROTTLE_HEARTBEAT);

    private static BufferedWriter writer;
    private static long currentBytes;

    // Counters, so the diagnostics screen can say whether the log itself is
    // healthy rather than only showing what it managed to write.
    private static long written, suppressed, dropped;

    private DiagLog() {}

    /**
     * Point the log at a context and read the configured level.
     *
     * Called from {@link DoomScapeApp}, which is the earliest hook the platform
     * offers, so a crash during startup is still recorded. Safe to call again.
     */
    public static void init(Context context) {
        if (context == null) return;
        try {
            appContext = context.getApplicationContext();
            level = Settings.getDiagLevel(appContext);
            synchronized (LOCK) {
                if (writer != null) return;
                File f = currentFile();
                if (f == null) return;
                currentBytes = f.exists() ? f.length() : 0L;
            }
        } catch (Throwable t) {
            note(TAG, "init failed", t);
        }
    }

    /** The directory the log lives in, or null before init. */
    public static File dir() {
        Context ctx = appContext;
        if (ctx == null) return null;
        return new File(ctx.getFilesDir(), DIR);
    }

    /** The live log file, or null before init. */
    public static File currentFile() {
        File d = dir();
        if (d == null) return null;
        return new File(d, CURRENT);
    }

    /** The numbered files, newest first. Missing entries are skipped. */
    public static List<File> olderFiles() {
        List<File> out = new ArrayList<File>();
        File d = dir();
        if (d == null) return out;
        for (int i = 1; i < MAX_FILES; i++) {
            File f = new File(d, "doomscape." + i + ".log");
            if (f.exists()) out.add(f);
        }
        return out;
    }

    /** Every file that makes up the log, newest first. */
    public static List<File> allFiles() {
        List<File> out = new ArrayList<File>();
        File cur = currentFile();
        if (cur != null && cur.exists()) out.add(cur);
        out.addAll(olderFiles());
        return out;
    }

    // ---- configuration ----------------------------------------------------

    public static int getLevel() {
        return level;
    }

    /** Change the level at runtime; persists through {@link Settings}. */
    public static void setLevel(Context ctx, int newLevel) {
        level = newLevel;
        if (ctx != null) Settings.setDiagLevel(ctx, newLevel);
    }

    // ---- writing ----------------------------------------------------------

    public static void d(String tag, String message) { write(DiagLogCore.DEBUG, tag, message); }
    public static void i(String tag, String message) { write(DiagLogCore.INFO, tag, message); }
    public static void w(String tag, String message) { write(DiagLogCore.WARN, tag, message); }
    public static void e(String tag, String message) { write(DiagLogCore.ERROR, tag, message); }

    public static void w(String tag, String message, Throwable t) {
        write(DiagLogCore.WARN, tag, message + ": " + stackTrace(t));
    }

    public static void e(String tag, String message, Throwable t) {
        write(DiagLogCore.ERROR, tag, message + ": " + stackTrace(t));
    }

    /**
     * Record one event.
     *
     * The one entry point everything else funnels through, so the ordering,
     * the throttling and the failure accounting exist in exactly one place.
     */
    public static void write(int atLevel, String tag, String message) {
        record(atLevel, tag, message, false);
    }

    /** An explicit diagnostics action bypasses automatic filtering and throttling. */
    static boolean writeNow(int atLevel, String tag, String message) {
        return record(atLevel, tag, message, true);
    }

    private static boolean record(int atLevel, String tag, String message, boolean explicit) {
        try {
            if (appContext == null || (!explicit && !DiagLogCore.passes(atLevel, level))) {
                return false;
            }

            long wall = System.currentTimeMillis();
            long elapsed = android.os.SystemClock.elapsedRealtime();
            String line = DiagLogCore.formatLine(wall, elapsed, atLevel, tag, message);

            synchronized (LOCK) {
                /*
                 * The throttle key is also what a burst's summary line quotes, so
                 * it has to read as a log entry rather than as a serialisation of
                 * one. The first version built it as "level\ttag\tmessage" and the
                 * summary came out as "last message repeated 1 more time:
                 * 2\tDoomScape\tengine resumed" — correct, and useless to read.
                 * The level stays part of the key so that the same words at WARN
                 * and at INFO are counted separately.
                 */
                String key = DiagLogCore.throttleKey(atLevel, tag, message);

                // Throttle first: a suppressed line must not force a rotation or
                // a disk write, or a repeating fault becomes a write storm.
                if (!explicit && !THROTTLE.allow(key, elapsed)) {
                    suppressed++;
                    return false;
                }
                String summary = explicit ? null : THROTTLE.drainSummary();
                if (summary != null) appendRaw(DiagLogCore.formatLine(
                        wall, elapsed, DiagLogCore.INFO, "DiagLog", summary));
                appendRaw(line);
                written++;
            }

            // Mirror to logcat so an attached adb session loses nothing. Wrapped
            // because a misbehaving Log must not take the app down either.
            try {
                Log.println(logcatPriority(atLevel), TAG, tag + ": " + message);
            } catch (Throwable ignored) {
                // Nothing useful to do: the file already has it.
            }
            return true;
        } catch (Throwable t) {
            // Rule 1: logging never breaks the app.
            note(TAG, "write failed", t);
            return false;
        }
    }

    private static int logcatPriority(int atLevel) {
        switch (atLevel) {
            case DiagLogCore.ERROR: return Log.ERROR;
            case DiagLogCore.WARN:  return Log.WARN;
            case DiagLogCore.DEBUG: return Log.DEBUG;
            default:                return Log.INFO;
        }
    }

    /** Must be called with LOCK held. */
    private static void appendRaw(String line) throws Exception {
        File f = currentFile();
        if (f == null) throw new java.io.IOException("diagnostic log unavailable");

        if (writer == null) {
            File d = f.getParentFile();
            if (d != null && !d.exists() && !d.mkdirs()) {
                throw new java.io.IOException("cannot create " + d);
            }
            if (DiagLogCore.needsRotation(f.exists() ? f.length() : 0L, MAX_FILE_BYTES)) {
                rotate();
            }
            currentBytes = f.exists() ? f.length() : 0L;
            writer = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(f, true), "UTF-8"), 4096);
        }

        writer.write(line);
        writer.newLine();
        // Flushed per line rather than left buffered: the events most worth
        // having are the ones immediately before a crash, and a buffer that
        // dies with the process would lose exactly those.
        writer.flush();
        currentBytes += line.length() + 1;

        if (DiagLogCore.needsRotation(currentBytes, MAX_FILE_BYTES)) {
            // Close and let the next write perform the shift, so rotation never
            // happens in the middle of a line.
            closeWriter();
        }
    }

    /**
     * Shift the numbered files down and start a new current file.
     *
     * Deliberately a rename chain rather than a copy: renames are atomic within
     * a directory, so an interruption leaves a consistent set of files.
     */
    private static void rotate() {
        try {
            File d = dir();
            if (d == null) return;
            closeWriter();
            File oldest = new File(d, "doomscape." + (MAX_FILES - 1) + ".log");
            if (oldest.exists()) oldest.delete();
            for (int i = MAX_FILES - 2; i >= 1; i--) {
                File from = new File(d, "doomscape." + i + ".log");
                if (from.exists()) from.renameTo(new File(d, "doomscape." + (i + 1) + ".log"));
            }
            File cur = currentFile();
            if (cur != null && cur.exists()) {
                cur.renameTo(new File(d, "doomscape.1.log"));
            }
            currentBytes = 0L;
        } catch (Throwable t) {
            note(TAG, "rotation failed", t);
        }
    }

    /** Force a rotation now. Used by the diagnostics screen to bound a session. */
    public static void rotateNow() {
        synchronized (LOCK) {
            rotate();
        }
    }

    /**
     * Delete every log file and start again.
     *
     * The open writer must be closed FIRST, and that is not tidiness: on Linux,
     * deleting a file that still has an open descriptor leaves the inode alive,
     * so the writer would keep appending to a file with no name. The visible
     * symptom is the worst possible one for a diagnostic — the log appears
     * empty, the app reports zero entries, and writes silently go nowhere.
     *
     * File lifecycle belongs here rather than in the caller for the same reason:
     * anything that deletes these files has to know about the descriptor, and
     * the only place that is guaranteed to know is this class.
     *
     * @return how many files were removed
     */
    public static int deleteAll() {
        synchronized (LOCK) {
            closeWriter();
            int removed = 0;
            for (File f : allFiles()) {
                if (f.delete()) removed++;
            }
            currentBytes = 0L;
            written = 0;
            suppressed = 0;
            // Deliberately NOT clearing `dropped`: a failure count that resets
            // itself on request is not a failure count.
            return removed;
        }
    }

    private static void closeWriter() {
        if (writer == null) return;
        try {
            writer.close();
        } catch (Throwable ignored) {
            // Closing a log file is not worth a crash.
        }
        writer = null;
    }

    public static void flush() {
        synchronized (LOCK) {
            try {
                if (writer != null) writer.flush();
            } catch (Throwable t) {
                note(TAG, "flush failed", t);
            }
        }
    }

    /** Close the file. The next write reopens it. */
    public static void close() {
        synchronized (LOCK) {
            closeWriter();
        }
    }

    // ---- reading ----------------------------------------------------------

    /** One parsed entry. */
    public static final class Entry {
        public final long wallMs;
        public final long elapsedMs;
        public final int level;
        public final String tag;
        public final String message;

        Entry(long wallMs, long elapsedMs, int level, String tag, String message) {
            this.wallMs = wallMs;
            this.elapsedMs = elapsedMs;
            this.level = level;
            this.tag = tag;
            this.message = message;
        }

        public String levelName() { return DiagLogCore.levelName(level); }

        @Override public String toString() {
            return levelName() + " " + tag + ": " + message;
        }
    }

    /**
     * The most recent entries, oldest first.
     *
     * Reads the live file and falls back to the rotated ones, newest first, so a
     * request for more lines than the current file holds still gets history
     * rather than an empty list.
     */
    public static List<Entry> tail(int maxEntries) {
        List<Entry> all = new ArrayList<Entry>();
        try {
            // Oldest first overall: reversed file order, then line order within
            // each file.
            List<File> files = allFiles();
            for (int i = files.size() - 1; i >= 0; i--) {
                readInto(files.get(i), all);
            }
        } catch (Throwable t) {
            note(TAG, "tail failed", t);
        }
        if (all.size() <= maxEntries) return all;
        return new ArrayList<Entry>(all.subList(all.size() - maxEntries, all.size()));
    }

    /** Everything in the log, oldest first. Bounded by the rotation budget. */
    public static List<Entry> all() {
        return tail(Integer.MAX_VALUE);
    }

    private static void readInto(File f, List<Entry> out) {
        if (f == null || !f.exists()) return;
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) {
                String[] parts = DiagLogCore.splitFields(line);
                if (parts == null) continue;   // skip, never fail the read
                out.add(new Entry(Long.parseLong(parts[0]), Long.parseLong(parts[1]),
                        DiagLogCore.levelFromName(parts[2]), parts[3], parts[4]));
            }
        } catch (Throwable t) {
            note(TAG, "read failed for " + f.getName(), t);
        } finally {
            if (r != null) {
                try { r.close(); } catch (Throwable ignored) { }
            }
        }
    }

    /** The whole log as text, for the export bundle. */
    public static String readAll() {
        StringBuilder sb = new StringBuilder();
        for (Entry e : all()) {
            sb.append(e.wallMs).append('\t').append(e.elapsedMs).append('\t')
              .append(e.levelName()).append('\t')
              .append(DiagLogCore.escape(e.tag)).append('\t')
              .append(DiagLogCore.escape(e.message)).append('\n');
        }
        return sb.toString();
    }

    // ---- health of the logger itself --------------------------------------

    /** A stack trace as one bounded, single-line-friendly string. */
    public static String stackTrace(Throwable t) {
        if (t == null) return "(no exception)";
        try {
            StringWriter sw = new StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            t.printStackTrace(pw);
            pw.flush();
            return DiagLogCore.bound(sw.toString());
        } catch (Throwable inner) {
            return t.getClass().getName();
        }
    }

    /**
     * Counts for the diagnostics screen.
     *
     * Reported rather than only logged, because "the log is not working" is
     * itself a diagnosis and a silently empty log is the worst outcome: it looks
     * like nothing went wrong.
     */
    public static String stats() {
        synchronized (LOCK) {
            long bytes = 0;
            for (File f : allFiles()) bytes += f.length();
            return "written=" + written
                    + " throttled=" + suppressed
                    + " failed=" + dropped
                    + " bytes=" + bytes
                    + " files=" + allFiles().size()
                    + " level=" + DiagLogCore.levelName(level);
        }
    }

    public static long failedWrites() {
        synchronized (LOCK) { return dropped; }
    }

    /** Record a failure of the logger itself. Never recurses into write(). */
    private static void note(String tag, String what, Throwable t) {
        synchronized (LOCK) {
            dropped++;
        }
        try {
            Log.w(TAG, what + ": " + t);
        } catch (Throwable ignored) {
            // Truly nothing left to do.
        }
    }
}
