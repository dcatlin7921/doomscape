package com.doomscape.wallpaper;

import android.content.Context;

/**
 * Collects the engine's own error output and its exit status into the app log.
 *
 * WHY THIS EXISTS
 *
 * The engine is a C program that reports failure by printing. On the desktop
 * that is fine; on Android those lines went into a logcat pipe and stopped
 * existing shortly afterwards. The worst case was already observed in this
 * project: a corrupt checkpoint reached {@code I_Error}, which calls
 * {@code exit(0)} — status zero, no exception, nothing in the app — and the
 * wallpaper process simply vanished. "It stopped working" was the entire
 * available report.
 *
 * The native side now keeps the engine's recent output and an error count (see
 * {@code android_jni.cpp}); this class polls them and publishes anything new
 * into {@link DiagLog}, so engine failures land in the same file, with the same
 * rotation, as everything else.
 *
 * REPORT, DO NOT ACT
 *
 * Nothing here changes the engine's state. The wallpaper's existing watchdog
 * already decides when to stop trusting a stalled writer, and a second component
 * trying to recover would be two authorities on one question. This one answers
 * "what did it say?" and nothing else.
 */
public final class EngineFaults {

    private static final String TAG = "DoomScape/Engine";

    /** Error lines already published. Monotonic, mirrors the native counter. */
    private static volatile int reportedErrors = 0;
    private static volatile boolean exitReported = false;
    private static volatile String lastError = null;

    /**
     * Cleared if the native library turns out not to have these entry points.
     *
     * Reachable in practice: the APK's .so and the Java classes are built
     * separately, so a stale library is a real possibility. One
     * UnsatisfiedLinkError should disable the collector quietly, not throw once
     * a second forever.
     */
    private static volatile boolean available = true;

    private EngineFaults() {}

    /** Start a fresh engine run. Called just before the engine is started. */
    public static void reset() {
        reportedErrors = 0;
        exitReported = false;
        lastError = null;
    }

    /**
     * Poll the engine for new complaints. Cheap: one integer read when nothing
     * has happened, which is the overwhelmingly common case.
     */
    public static void check(Context ctx) {
        if (!available) return;
        try {
            boolean exited = DoomEngine.nativeEngineHasExited();
            int errors = DoomEngine.nativeEngineErrorCount();

            if (errors > reportedErrors) {
                // Report only the newest line plus the surrounding tail: the
                // count can jump by many at once during startup, and dumping all
                // of them would bury the one that mattered.
                String newest = DoomEngine.nativeLastEngineError();
                lastError = newest;
                reportedErrors = errors;
                DiagLog.e(TAG, "engine reported an error (" + errors + " so far): "
                        + (newest == null ? "(no line captured)" : newest));
                String tail = DoomEngine.nativeEngineLogTail();
                if (tail != null) {
                    DiagLog.i(TAG, "engine output tail:\n" + tail);
                }
            }

            if (exited && !exitReported) {
                exitReported = true;
                int rc = DoomEngine.nativeEngineExitRc();
                String reason = DoomEngine.nativeLastEngineError();
                DiagLog.e(TAG, "engine thread ended: rc=" + rc
                        + " lastError=" + (reason == null ? "(none captured)" : reason));
                String tail = DoomEngine.nativeEngineLogTail();
                if (tail != null) DiagLog.i(TAG, "engine output at exit:\n" + tail);

                // Count it: an engine generation that ended by itself is exactly
                // what the breaker exists for. Recorded, not acted on — the
                // wallpaper owns the decision to restart.
                if (ctx != null) EngineHealth.recordFault(ctx);
            }
        } catch (UnsatisfiedLinkError e) {
            // A library without these symbols: keep working, stop asking.
            available = false;
            DiagLog.w(TAG, "engine fault capture unavailable (stale native library?)", e);
        } catch (Throwable t) {
            available = false;
            DiagLog.w(TAG, "engine fault capture failed", t);
        }
    }

    /** True when the native entry points answered at least once. */
    public static boolean isAvailable() {
        return available;
    }

    /** Whether the engine thread has ended in this run. */
    public static boolean hasExited() {
        return exitReported;
    }

    /** The most recent error-shaped engine line, or null. */
    public static String lastError() {
        return lastError;
    }
}
