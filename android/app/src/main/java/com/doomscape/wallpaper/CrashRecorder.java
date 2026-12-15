package com.doomscape.wallpaper;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Records an uncaught exception before the process dies.
 *
 * WHY THIS EXISTS
 *
 * A Java crash in a wallpaper is close to invisible. There is no window to close
 * and usually no user watching; the process is killed, the launcher silently
 * falls back to the previous wallpaper, and the only trace is a tombstone the
 * user cannot read and logcat, which has already rotated by the time anyone
 * thinks to look. Every field report of "it just stopped working" was, until
 * this class, unfalsifiable.
 *
 * So: install the last-chance handler, write everything knowable to a file, and
 * then hand the exception on to the platform's own handler so normal behaviour
 * (the developer dialog, the tombstone, the crash loop accounting) is unchanged.
 * This observes a crash; it does not swallow one.
 *
 * WHAT A REPORT CONTAINS
 *
 *   - the exception, its cause chain and the full stack
 *   - which thread died
 *   - the app version and device
 *   - the engine snapshot: health, epoch, frame id, telemetry
 *   - process resources
 *   - the tail of the diagnostic log, which is usually the most useful part
 *
 * THE RULES
 *
 * Writing a crash report is itself running on a dying process, possibly out of
 * memory, possibly with a full disk. Every step is therefore individually
 * guarded and the fallback is to write less, never to throw: an exception
 * thrown from an uncaught-exception handler replaces a diagnosable crash with
 * an undiagnosable one.
 */
public final class CrashRecorder {

    private static final String TAG = "DoomScape/Crash";
    private static final String DIR = "diag";
    private static final String PREFIX = "crash-";
    private static final String SUFFIX = ".txt";

    /** How many reports to keep. Beyond this the oldest is deleted. */
    public static final int MAX_CRASH_FILES = 5;

    private static final String PREFS = "doomscape_crash";
    private static final String KEY_PENDING_AT = "pending_crash_at";
    private static final String KEY_PENDING_CLASS = "pending_crash_class";
    private static final String KEY_PENDING_FILE = "pending_crash_file";

    private static volatile boolean installed;

    private CrashRecorder() {}

    /**
     * Install the handler. Safe to call more than once; only the first takes
     * effect, because chaining the same handler twice would produce two reports
     * per crash, and the second would be written by a handler whose "previous"
     * is the first — a chain that grows every time the app is started.
     */
    public static void install(final Context context) {
        if (installed) return;
        installed = true;

        final Context app = context.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();

        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable error) {
                // Phase 1: our record. Guarded on its own, so a failure here
                // still lets the platform see the original exception.
                try {
                    record(app, thread, error);
                } catch (Throwable ignored) {
                    // Nothing left to try: the platform handler runs next.
                }

                // Phase 2: hand over unchanged. Not rethrown from here — the
                // contract is that the default handler is called, and it is what
                // produces the tombstone and the system's own reporting.
                if (previous != null) {
                    previous.uncaughtException(thread, error);
                }
            }
        });

        DiagLog.i(TAG, "crash recorder installed");
    }

    /** Test seam: whether a handler is installed in this process. */
    public static boolean isInstalled() {
        return installed;
    }

    // ---- recording --------------------------------------------------------

    private static void record(Context ctx, Thread thread, Throwable error) {
        long now = System.currentTimeMillis();
        String name = PREFIX + now + SUFFIX;
        File dir = crashDir(ctx);
        if (dir == null) return;
        if (!dir.exists() && !dir.mkdirs()) return;
        File out = new File(dir, name);

        // The log tail is gathered before the file is written, so that the
        // report and the log agree about what had happened.
        String snapshot = null;
        try {
            snapshot = DiagSnapshot.build(ctx);
        } catch (Throwable t) {
            snapshot = null;
        }

        Writer w = null;
        try {
            w = new OutputStreamWriter(new FileOutputStream(out, false), "UTF-8");
            w.write(header(now, thread, error));
            w.write(causeChain(error));
            w.write("\n\n===== STATE AT CRASH =====\n");
            w.write(snapshot != null ? snapshot
                    : "(snapshot unavailable — the process was too far gone)\n");
            w.flush();
        } catch (Throwable t) {
            // Even the file may be unwritable. Leave it partially written rather
            // than throwing: a partial report still names the exception.
        } finally {
            if (w != null) {
                try { w.close(); } catch (Throwable ignored) { }
            }
        }

        // Mark it for the UI, so the next launch can say a crash happened rather
        // than the user having to know where to look.
        //
        // commit(), NOT apply(), and that distinction was found the hard way:
        // apply() writes on a background thread, and this process is about to be
        // killed by the platform handler we are chaining to. The first version
        // used apply() and the flag was never written — the report file appeared
        // and the banner did not, because the file write is synchronous and the
        // preference write was not. commit() blocks, which is exactly what is
        // wanted in the last few milliseconds of a process's life.
        try {
            SharedPreferences.Editor e = prefs(ctx).edit();
            e.putLong(KEY_PENDING_AT, now);
            e.putString(KEY_PENDING_CLASS, error == null ? "?" : error.getClass().getName());
            e.putString(KEY_PENDING_FILE, name);
            e.commit();
        } catch (Throwable ignored) {
            // The file is the durable record; the flag is a convenience.
        }

        // Also put it in the main log, so the timeline shows the crash in
        // context rather than the log simply stopping.
        try {
            DiagLog.e(TAG, "uncaught exception on thread '"
                    + (thread == null ? "?" : thread.getName()) + "': "
                    + DiagLog.stackTrace(error));
            DiagLog.flush();
        } catch (Throwable ignored) {
            // Already recorded on disk.
        }

        prune(ctx);
    }

    private static String header(long now, Thread thread, Throwable error) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("DoomScape crash report\n");
        sb.append("======================\n\n");
        sb.append("when:       ")
          .append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date(now)))
          .append('\n');
        sb.append("thread:     ")
          .append(thread == null ? "?" : thread.getName())
          .append(" (id ").append(thread == null ? -1 : thread.getId()).append(")\n");
        sb.append("exception:  ")
          .append(error == null ? "?" : error.getClass().getName())
          .append('\n');
        sb.append("message:    ")
          .append(error == null || error.getMessage() == null ? "(none)" : error.getMessage())
          .append('\n');
        return sb.toString();
    }

    /**
     * The exception's full stack plus every cause and suppressed exception.
     *
     * Printed by hand rather than with printStackTrace because the cause chain
     * is the part that is usually missing from a report, and the default
     * rendering truncates a deeply nested chain.
     */
    private static String causeChain(Throwable error) {
        if (error == null) return "(no exception object)\n";
        StringBuilder sb = new StringBuilder(2048);
        Throwable t = error;
        int depth = 0;
        while (t != null && depth < 12) {
            sb.append('\n');
            if (depth > 0) sb.append("Caused by: ");
            sb.append(t.getClass().getName());
            if (t.getMessage() != null) sb.append(": ").append(t.getMessage());
            sb.append('\n');
            for (StackTraceElement el : t.getStackTrace()) {
                sb.append("    at ").append(el).append('\n');
            }
            Throwable[] suppressed = t.getSuppressed();
            if (suppressed != null) {
                for (Throwable s : suppressed) {
                    sb.append("    suppressed: ").append(s).append('\n');
                }
            }
            t = t.getCause();
            depth++;
        }
        if (depth >= 12) sb.append("    ... cause chain truncated at 12\n");
        return sb.toString();
    }

    // ---- access -----------------------------------------------------------

    private static File crashDir(Context ctx) {
        try {
            File d = new File(ctx.getFilesDir(), DIR);
            return d;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Crash reports, newest first. */
    public static List<File> list(Context ctx) {
        List<File> out = new ArrayList<File>();
        try {
            File dir = crashDir(ctx);
            if (dir == null || !dir.exists()) return out;
            File[] files = dir.listFiles();
            if (files == null) return out;
            for (File f : files) {
                String n = f.getName();
                if (n.startsWith(PREFIX) && n.endsWith(SUFFIX)) out.add(f);
            }
            // Name is crash-<wallMs>.txt, so a lexical sort is chronological.
            java.util.Collections.sort(out, new Comparator<File>() {
                @Override public int compare(File a, File b) {
                    return b.getName().compareTo(a.getName());
                }
            });
        } catch (Throwable t) {
            // An unreadable directory reads as "no crashes", which is honest.
        }
        return out;
    }

    /** Delete the oldest reports beyond {@link #MAX_CRASH_FILES}. */
    private static void prune(Context ctx) {
        try {
            List<File> files = list(ctx);
            for (int i = MAX_CRASH_FILES; i < files.size(); i++) {
                files.get(i).delete();
            }
        } catch (Throwable ignored) {
            // Failing to prune costs a little space, nothing more.
        }
    }

    /** Read a report, or null if it cannot be read. */
    public static String read(File f) {
        if (f == null || !f.exists()) return null;
        java.io.BufferedReader r = null;
        try {
            r = new java.io.BufferedReader(new java.io.InputStreamReader(
                    new java.io.FileInputStream(f), "UTF-8"));
            StringBuilder sb = new StringBuilder(4096);
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            return sb.toString();
        } catch (Throwable t) {
            return null;
        } finally {
            if (r != null) {
                try { r.close(); } catch (Throwable ignored) { }
            }
        }
    }

    // ---- the "a crash happened" flag --------------------------------------

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** When the last unacknowledged crash happened, or 0. */
    public static long pendingAt(Context ctx) {
        try {
            return prefs(ctx).getLong(KEY_PENDING_AT, 0L);
        } catch (Throwable t) {
            return 0L;
        }
    }

    /** The exception class of the last unacknowledged crash, or null. */
    public static String pendingClass(Context ctx) {
        try {
            return prefs(ctx).getString(KEY_PENDING_CLASS, null);
        } catch (Throwable t) {
            return null;
        }
    }

    /** The file name of the last unacknowledged crash, or null. */
    public static String pendingFile(Context ctx) {
        try {
            return prefs(ctx).getString(KEY_PENDING_FILE, null);
        } catch (Throwable t) {
            return null;
        }
    }

    /** True when a crash has happened that the user has not seen yet. */
    public static boolean hasPending(Context ctx) {
        return pendingAt(ctx) > 0L;
    }

    /** The pending report's file, or null. */
    public static File pendingReport(Context ctx) {
        String name = pendingFile(ctx);
        File dir = crashDir(ctx);
        if (name == null || dir == null) return null;
        File f = new File(dir, name);
        return f.exists() ? f : null;
    }

    /** Clear the flag. The report file itself is kept until it rotates out. */
    public static void acknowledge(Context ctx) {
        try {
            prefs(ctx).edit()
                    .remove(KEY_PENDING_AT)
                    .remove(KEY_PENDING_CLASS)
                    .remove(KEY_PENDING_FILE)
                    .apply();
        } catch (Throwable ignored) {
            // Worst case the banner appears once more.
        }
    }

    /**
     * One line for the banner: what died and when.
     *
     * Deliberately names the exception class rather than saying "an error
     * occurred": the class is the single most useful word in the report and it
     * is already known at the moment the banner is drawn.
     */
    public static String describePending(Context ctx) {
        long at = pendingAt(ctx);
        if (at <= 0L) return null;
        String cls = pendingClass(ctx);
        if (cls == null) cls = "unknown error";
        int dot = cls.lastIndexOf('.');
        if (dot >= 0) cls = cls.substring(dot + 1);
        return "DoomScape stopped unexpectedly at "
                + new SimpleDateFormat("HH:mm", Locale.US).format(new Date(at))
                + " (" + cls + ")";
    }

    /** Test seam: how many reports are retained. */
    public static int count(Context ctx) {
        return list(ctx).size();
    }
}
