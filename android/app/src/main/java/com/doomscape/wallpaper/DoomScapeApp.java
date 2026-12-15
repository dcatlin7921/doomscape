package com.doomscape.wallpaper;

import android.app.Application;

/**
 * Process entry point: the earliest place the app can start recording.
 *
 * WHY AN APPLICATION CLASS
 *
 * The diagnostic log and the crash handler must be live before anything that
 * can fail, and the two obvious alternative hooks are both too late:
 * {@code MainActivity.onCreate} does not run when the wallpaper is restored by
 * the launcher after a reboot, and {@code WallpaperService.onCreate} does not
 * run when the user opens the settings screen without the wallpaper applied.
 * {@code Application.onCreate} runs once, first, in every case — including the
 * Quick Settings tile's process.
 *
 * This is also where a crash that happened in a previous life is noticed, so
 * the user is told rather than left to find the file.
 */
public final class DoomScapeApp extends Application {

    private static final String TAG = "DoomScape/App";

    @Override
    public void onCreate() {
        super.onCreate();

        // Point the native wrapper at the application context before anything can
        // ask it a question.
        //
        // The activity and the wallpaper service each call this too, but both run
        // later: the sampler's startup baseline happens during onCreate, and
        // without this it reached DoomGame with a null context and died with a
        // NullPointerException. That was the first entry this log ever recorded,
        // which is the release working as intended — but the fix belongs here,
        // where the ordering is actually guaranteed.
        DoomEngine.init(this);

        // Order matters. The log first, so that everything after this line —
        // including the crash handler's own installation — can be recorded.
        DiagLog.init(this);
        DiagLog.i(TAG, "process start: " + DiagSnapshot.versionName(this)
                + " (" + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                + ", API " + android.os.Build.VERSION.SDK_INT + ")");

        // Then the handler, as early as it can be.
        CrashRecorder.install(this);

        // A crash in a previous process is worth a line at startup as well as a
        // banner: it puts the crash in the timeline even if the user dismisses
        // the banner without reading it.
        if (CrashRecorder.hasPending(this)) {
            DiagLog.w(TAG, "previous run ended in a crash: " + CrashRecorder.describePending(this));
        }

        DiagSampler.start(this);
        DiagLog.i(TAG, "startup complete: " + DiagLog.stats());
    }
}
