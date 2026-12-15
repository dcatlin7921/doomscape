package com.doomscape.wallpaper;

import android.content.Context;

/** Periodic resource, engine-health and gameplay snapshots. This sampler never wakes the device. */
public final class DiagSampler {

    private static final String TAG = "DoomScape/Sample";

    private static volatile boolean running;
    private static volatile Thread thread;
    private static volatile Context appContext;

    /** Last health state seen, for transition detection. -1 = none yet. */
    private static volatile int lastState = -1;

    /*
     * Leak watches.
     *
     * Thresholds are set from the v1.8.1 finding of 1,132 accumulated graphics
     * fences, and chosen so that ordinary churn never trips them: an engine
     * start legitimately opens files, and memory legitimately grows when a level
     * loads. What is being watched for is a line that only goes up.
     */
    private static final GrowthWatch FD_WATCH = new GrowthWatch(200L, 10L * 60L * 1000L);
    private static final GrowthWatch RSS_WATCH = new GrowthWatch(64L * 1024L, 30L * 60L * 1000L);

    /** Target state last seen by the sampler. -1 before the first sample. */
    private static int lastTargetPresent = -1;

    /** Engine generation the watches are baselined against. Long.MIN_VALUE = none. */
    private static volatile long lastEpoch = Long.MIN_VALUE;

    private DiagSampler() {}

    /** Start sampling. Idempotent. */
    public static synchronized void start(Context ctx) {
        if (running) return;
        appContext = ctx.getApplicationContext();
        running = true;
        Thread sampler = new Thread(DiagSampler::loop, "DiagSampler");
        sampler.setDaemon(true);
        sampler.setPriority(Thread.MIN_PRIORITY);
        thread = sampler;
        sampler.start();
        DiagLog.i(TAG, "sampler started");
    }

    /** Stop sampling and wake the thread if it was waiting. */
    public static synchronized void stop() {
        if (!running) return;
        running = false;
        thread.interrupt();
        thread = null;
        DiagLog.i(TAG, "sampler stopped");
    }

    public static boolean isRunning() {
        return running;
    }

    private static void loop() {
        boolean baseline = true;
        while (Thread.currentThread() == thread) {
            try {
                Context ctx = appContext;
                int seconds = Settings.getDiagSampleSeconds(ctx);
                if (seconds <= 0) {
                    baseline = true;
                    Thread.sleep(15_000L);
                    continue;
                }
                if (!baseline) Thread.sleep(seconds * 1000L);
                baseline = false;
                if (Thread.currentThread() == thread && Settings.getDiagSampleSeconds(ctx) > 0) {
                    sample(ctx, false);
                    DiagSnapshot.refreshDamageHistory(false);
                }
            } catch (InterruptedException ie) {
                return;
            } catch (Throwable t) {
                DiagLog.e(TAG, "sample failed", t);
            }
        }
    }

    private static synchronized boolean sample(Context ctx, boolean explicit) {
        if (ctx == null || DoomEngine.getAppContext() == null) return false;

        EngineFaults.check(ctx);
        DoomGame g = DoomGame.get();
        EngineHealth h = EngineHealth.observe(ctx, g.isEngineStarted(),
                g.getStartRequestedAtMs(), g.getLastFrameError());
        DoomGame.Telemetry telemetry = g.readTelemetry();
        long elapsed = android.os.SystemClock.elapsedRealtime();
        long epoch = g.getEpoch();
        String sample = "sample=" + elapsed + (explicit ? " manual" : "");

        if (epoch != lastEpoch) {
            lastEpoch = epoch;
            lastTargetPresent = -1;
            FD_WATCH.reset();
            RSS_WATCH.reset();
        }

        String engine = sample + " engine health=" + healthName(h.state)
                + " appSusp=" + g.isAppSuspended() + " viewers=" + g.getViewerCount()
                + " epoch=" + epoch + " frame=" + g.peekFrameId()
                + " idle=" + g.getWriterIdleMs() + "ms"
                + " pauseWhy=" + shortField(g.getLastPauseReason());
        int previous = lastState;
        lastState = h.state;
        boolean worsening = previous != -1 && severity(h.state) > severity(previous);
        if (previous != -1 && previous != h.state) {
            engine += " previousHealth=" + healthName(previous);
        }
        boolean recorded = writeSample(explicit,
                worsening ? DiagLogCore.WARN : DiagLogCore.INFO, engine);

        String gameplay = telemetry == null ? "unavailable"
                : "map=" + telemetry.map + " hp=" + telemetry.health + " armor=" + telemetry.armor
                + " kills=" + telemetry.kills + " leveltime=" + telemetry.levelTime
                + " hdrSusp=" + telemetry.suspended + " threats=" + telemetry.botThreatCount
                + " target=" + telemetry.botTargetPresent + " stage=" + telemetry.botSearchStage
                + " deaths=" + telemetry.deaths;
        recorded &= writeSample(explicit, DiagLogCore.INFO, sample + " gameplay " + gameplay);

        String engineCost = telemetry != null && telemetry.hasProfile()
                ? telemetry.profTicUs + "us/s+" + telemetry.profRenderUs + "us/s" : "unavailable";
        int nativeCap = telemetry == null || telemetry.renderFps <= 0 ? -1 : telemetry.renderFps;
        recorded &= writeSample(explicit, DiagLogCore.INFO,
                sample + " performance engine=" + fpsText(g.isRateStale() ? -1 : g.getEngineFps())
                + " nativeRenderCap=" + fpsText(nativeCap)
                + " wallpaper=" + fpsText(DoomWallpaperService.getWallpaperFps())
                + " picker=" + fpsText(DoomWallpaperService.getPickerFps())
                + " preview=" + fpsText(WallpaperEditorActivity.getPreviewFps())
                + " engineCost=" + engineCost);
        recorded &= writeSample(explicit, DiagLogCore.INFO,
                sample + " resources " + DiagResources.processSummary()
                + ' ' + DiagResources.deviceSummary(ctx));
        String window = DoomWallpaperService.LastPresentationWindow.get();
        if (window != null && !window.startsWith("not ")) {
            recorded &= writeSample(explicit, DiagLogCore.INFO,
                    sample + " presentWindow=" + shortField(window));
        }
        String trace = DoomWallpaperService.LastFrameTrace.get();
        if (trace != null && !trace.startsWith("not ")) {
            recorded &= writeSample(explicit, DiagLogCore.INFO,
                    sample + " frameTrace=" + shortField(trace));
        }

        String fdGrowth = FD_WATCH.observe(DiagResources.fdCount(), elapsed);
        if (fdGrowth != null) DiagLog.w(TAG, "file descriptors " + fdGrowth);
        String rssGrowth = RSS_WATCH.observe(DiagResources.rssKb(), elapsed);
        if (rssGrowth != null) DiagLog.w(TAG, "resident memory " + rssGrowth);

        if (telemetry != null) {
            if (lastTargetPresent != -1 && telemetry.botTargetPresent != lastTargetPresent) {
                DiagLog.i(TAG, "sampled target "
                        + (telemetry.botTargetPresent == 1 ? "acquired" : "lost")
                        + " at leveltime=" + telemetry.levelTime
                        + " threats=" + telemetry.botThreatCount
                        + " stage=" + telemetry.botSearchStage);
            }
            lastTargetPresent = telemetry.botTargetPresent;
        }
        return recorded;
    }

    private static boolean writeSample(boolean explicit, int level, String message) {
        if (explicit) return DiagLog.writeNow(level, TAG, message);
        DiagLog.write(level, TAG, message);
        return true;
    }

    static String fpsText(int fps) {
        return fps < 0 ? "unavailable" : fps + "fps";
    }

    private static String shortField(String text) {
        if (text == null) return "unavailable";
        int limit = 320;
        return text.length() <= limit ? text : text.substring(0, limit) + "...";
    }

    /** Record a sample now, bypassing the timer and automatic log filtering. */
    public static boolean sampleNow(Context ctx) {
        return sample(ctx, true);
    }

    /**
     * Ordering used to decide whether a transition is bad news.
     *
     * STALLED and NO_HEADER are the states that mean "the thing you are looking
     * at is not the thing you think": a wedged writer, or a file from a dead
     * one. Everything else is a normal state to be in.
     */
    private static int severity(int state) {
        switch (state) {
            case EngineHealth.STALLED:   return 3;
            case EngineHealth.NO_HEADER: return 2;
            case EngineHealth.STARTING:  return 1;
            default:                     return 0;
        }
    }

    /** Readable name for a health state. Mirrors EngineHealth's constants. */
    public static String healthName(int state) {
        switch (state) {
            case EngineHealth.NOT_STARTED: return "NOT_STARTED";
            case EngineHealth.STARTING:    return "STARTING";
            case EngineHealth.NO_HEADER:   return "NO_HEADER";
            case EngineHealth.RUNNING:     return "RUNNING";
            case EngineHealth.STALLED:     return "STALLED";
            case EngineHealth.SUSPENDED:   return "SUSPENDED";
            case EngineHealth.PAUSED:      return "PAUSED";
            default:                       return "UNKNOWN(" + state + ")";
        }
    }
}
