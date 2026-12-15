package com.doomscape.wallpaper;

import android.content.Context;

/**
 * Native DOOM engine wrapper.
 *
 * The native library (libdoomscape.so) runs the Eternity engine on a background
 * thread with a synthesized argv. The engine renders into an internal buffer and
 * exports frames through the desktop bridge frame file; the Java wallpaper
 * Engine reads that file and blits it to its Canvas.
 */
public final class DoomEngine {
    static {
        System.loadLibrary("doomscape");
    }

    private static Context appContext;

    private DoomEngine() {}

    static void init(Context context) {
        appContext = context.getApplicationContext();
    }

    static Context getAppContext() {
        return appContext;
    }

    /** Start the engine thread. Returns true if the thread started. */
    public static native boolean nativeStartEngine(
            String wadPath, String baseDir, String userDir,
            String framePath, String socketPath, int width, int height, int skill,
            String campaignStart, boolean autoSkill);

    /** Request the engine to stop. */
    public static native void nativeStopEngine();

    // ---- engine fault capture -------------------------------------------
    //
    // The engine reports failures by printing, and on Android that output used
    // to reach logcat and nothing else. These entry points expose what it said
    // and how it ended, so {@link EngineFaults} can put it in the app's own
    // log. See the fault-capture section of android_jni.cpp.

    /** Engine lines that looked like errors this run. Monotonic. */
    public static native int nativeEngineErrorCount();

    /** The most recent error-shaped engine line, or null. */
    public static native String nativeLastEngineError();

    /** Recent engine output, oldest first, newline separated, or null. */
    public static native String nativeEngineLogTail();

    /** Whether the engine thread has returned in this process. */
    public static native boolean nativeEngineHasExited();

    /** The engine thread's exit status; meaningful once it has exited. */
    public static native int nativeEngineExitRc();
}
