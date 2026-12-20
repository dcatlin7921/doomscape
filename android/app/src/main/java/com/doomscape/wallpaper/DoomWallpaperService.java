package com.doomscape.wallpaper;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.content.BroadcastReceiver;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.res.Configuration;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.Handler;
import android.os.Looper;
import android.service.wallpaper.WallpaperService;
import android.util.Log;
import android.view.SurfaceHolder;
import android.view.WindowInsets;

import java.util.Iterator;

/**
 * DoomScape live wallpaper service.
 *
 * The Engine is a thin view: it attaches to the process-wide DoomGame
 * singleton while visible, and blits the latest exported frame to its Canvas.
 * The game thread is owned by the singleton so preview and real wallpaper
 * share one running engine.
 */
public class DoomWallpaperService extends WallpaperService
        implements ComponentCallbacks2 {

    private static final String TAG = "DoomScape";

    /** Live engines, so a settings change can reach them immediately. */
    private final java.util.List<DoomWallpaperEngine> engines =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * The service instance currently registered, for settings-screen requests.
     *
     * The settings screen runs in the app process and the engines live here, so
     * a control that needs to reach them needs a way in. Weakly held: a service
     * the platform has destroyed must not be kept alive by a static.
     */
    private static volatile DoomWallpaperService INSTANCE;
    private static volatile int lastWallpaperFps = -1;

    static int getWallpaperFps() {
        return getSurfaceFps(false);
    }

    static int getPickerFps() {
        return getSurfaceFps(true);
    }

    static int getLastWallpaperFps() {
        return lastWallpaperFps;
    }

    private static int getSurfaceFps(boolean picker) {
        DoomWallpaperEngine engine = visibleSurface(picker);
        return engine == null ? -1 : engine.wallpaperFps.get();
    }

    static Settings.FramePacing getWallpaperPacing(Context context, int requested) {
        DoomWallpaperEngine engine = visibleSurface(false);
        if (engine == null) engine = visibleSurface(true);
        if (engine != null) return engine.framePacing(requested);
        PowerManager manager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        boolean saver = manager != null && manager.isPowerSaveMode();
        int thermal = 0;
        if (manager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            thermal = Settings.thermalCapForStatus(manager.getCurrentThermalStatus());
        }
        return Settings.framePacing(requested, Settings.displayRefreshRate(context),
                saver, thermal, false);
    }

    private static DoomWallpaperEngine visibleSurface(boolean picker) {
        DoomWallpaperService service = INSTANCE;
        if (service == null || !DoomGame.get().isScreenOn()) return null;
        for (DoomWallpaperEngine engine : service.engines) {
            if (engine.visible && engine.surfaceReady && !engine.destroyed
                    && engine.isPreview() == picker) return engine;
        }
        return null;
    }

    /**
     * Ask every live viewer to trace its own frame loop, once.
     *
     * Bounded by construction — a trace collects a fixed number of ticks,
     * summarises, publishes and stops — so this is safe to expose as a button.
     *
     * @return how many viewers were asked, or -1 when no service is running
     */
    public static int requestFrameTrace() {
        DoomWallpaperService svc = INSTANCE;
        if (svc == null) return -1;
        int n = 0;
        for (DoomWallpaperEngine e : svc.engines) {
            e.startFrameTrace();
            n++;
        }
        return n;
    }

    private SharedPreferences.OnSharedPreferenceChangeListener settingsListener;
    private SharedPreferences.OnSharedPreferenceChangeListener wallpaperSceneListener;

    /**
     * Watches screen state and thermal status.
     *
     * Visibility callbacks are not sufficient: a lock-screen wallpaper can stay
     * attached with the screen off, and nothing tells the engine the device is
     * hot. Both are handled here and forwarded to the singleton.
     */
    private BroadcastReceiver powerReceiver;
    private PowerManager.OnThermalStatusChangedListener thermalListener;

    @Override
    public void onCreate() {
        super.onCreate();
        INSTANCE = this;
        // The wallpaper service runs in its own process; initialise the
        // native wrapper with this process's context.
        DoomEngine.init(this);

        // Apply settings changes to running engines without requiring the
        // user to re-pick the wallpaper.
        settingsListener = (prefs, key) -> {
            for (DoomWallpaperEngine e : engines) {
                e.onSettingsChanged();
            }
        };
        getSharedPreferences("doomscape_settings", MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(settingsListener);

        // Scene selection and placement live in their own preference store so
        // ordinary Doom settings do not rebuild the wallpaper compositor.
        wallpaperSceneListener = (prefs, key) -> {
            for (DoomWallpaperEngine e : engines) {
                e.onWallpaperSceneChanged();
            }
        };
        WallpaperScenes.prefs(this)
                .registerOnSharedPreferenceChangeListener(wallpaperSceneListener);

        registerPowerReceiver();
    }

    /** Screen on/off, and battery-saver, delivered to the engine singleton. */
    private void registerPowerReceiver() {
        powerReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                final String action = intent.getAction();
                if (action == null) return;
                DiagLog.i(TAG, "power event: " + action);
                if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                    DoomGame.get().onScreenOff();
                } else if (Intent.ACTION_SCREEN_ON.equals(action)
                        || Intent.ACTION_USER_PRESENT.equals(action)) {
                    DoomGame.get().onScreenOn();
                    ViewerDisplaySettings.reapply();
                    /*
                     * Repaint now instead of waiting for the next tick. Screen-on
                     * is the most common transition a wallpaper sees — every
                     * unlock — and the resume travels over a socket with retries,
                     * so leaving the surface black until the following frame is
                     * the moment a user is most likely to judge the product.
                     */
                    for (DoomWallpaperEngine e : engines) {
                        e.repaintNow();
                    }
                } else if (PowerManager.ACTION_POWER_SAVE_MODE_CHANGED.equals(action)) {
                    // Battery saver: drop to the lowest presentation rate for
                    // the duration, without touching simulation speed.
                    PowerManager pm = (PowerManager)
                            getSystemService(Context.POWER_SERVICE);
                    boolean saver = pm != null && pm.isPowerSaveMode();
                    DiagLog.i(TAG, "power save mode: " + saver);
                    for (DoomWallpaperEngine e : engines) {
                        e.setPowerSaver(saver);
                    }
                }
            }
        };

        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        filter.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        /*
         * API 33 requires an explicit export flag for a runtime-registered
         * receiver. Without it this throws SecurityException, which on
         * targetSdk 36 means the wallpaper service fails on first bind — the
         * single most likely first-launch crash, and one that only appears on
         * newer devices.
         *
         * NOT_EXPORTED is correct here: these are protected system broadcasts
         * sent by the platform, and nothing else should be able to trigger them.
         */
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(powerReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(powerReceiver, filter);
        }

        registerThermalListener();
    }

    /**
     * Downshift the presentation rate as the device heats up, before the kernel
     * starts clamping frequencies. API 29+ only; older devices simply skip it.
     */
    private void registerThermalListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm == null) return;
        thermalListener = status -> {
            DiagLog.i(TAG, "thermal status: " + status);
            for (DoomWallpaperEngine e : engines) {
                e.setThermalStatus(status);
            }
        };
        pm.addThermalStatusListener(getMainExecutor(), thermalListener);
    }

    @Override
    public void onDestroy() {
        if (INSTANCE == this) INSTANCE = null;
        if (settingsListener != null) {
            getSharedPreferences("doomscape_settings", MODE_PRIVATE)
                    .unregisterOnSharedPreferenceChangeListener(settingsListener);
            settingsListener = null;
        }
        if (wallpaperSceneListener != null) {
            WallpaperScenes.prefs(this)
                    .unregisterOnSharedPreferenceChangeListener(wallpaperSceneListener);
            wallpaperSceneListener = null;
        }
        if (powerReceiver != null) {
            try {
                unregisterReceiver(powerReceiver);
            } catch (IllegalArgumentException ignored) {
                // Already unregistered.
            }
            powerReceiver = null;
        }
        if (thermalListener != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) pm.removeThermalStatusListener(thermalListener);
            thermalListener = null;
        }
        super.onDestroy();
    }

    @Override
    public Engine onCreateEngine() {
        return new DoomWallpaperEngine();
    }

    /**
     * Memory-pressure policy for the wallpaper process.
     *
     * Engine is not a ComponentCallbacks2 target, so the callback arrives here
     * on the Service - the registered component. The frame map is pure cache
     * and the game state is protected by the engine's own checkpoint, so the
     * policy is: checkpoint early, release late, and never stop the engine.
     */
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);

        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            DiagLog.w(TAG, "onTrimMemory CRITICAL: pause and release frame memory");
            // Pause first so the engine is not writing the map while it goes.
            DoomGame.get().pauseSimulation("trim-memory CRITICAL");
            // Stop every viewer before dropping the shared image cache. The
            // trim callback and these Handler callbacks run on the main looper,
            // so no in-flight presentation can race the release.
            for (DoomWallpaperEngine e : engines) e.enterCriticalMemory();
            DoomGame.get().releaseFrameMemory();
            // Re-arm each live surface exactly once, after the cache is gone.
            // Hidden engines and engines without a usable surface stay idle;
            // their normal visibility/surface callbacks own the next start.
            for (DoomWallpaperEngine e : engines) e.resumeAfterCriticalMemory();

            /*
             * Then resume, if anyone is still watching.
             *
             * The pause exists so the frame map can be released without the
             * engine writing into it. That is done by the line above, and
             * staying paused afterwards buys nothing: it trades about 1.2 MB of
             * cache for a permanently frozen wallpaper, because nothing on this
             * path produces an attach event to resume it. A v1.8.4 review found
             * the state and the class comment above already claimed the
             * opposite — "never stop the engine" — so the code was contradicting
             * its own stated policy.
             *
             * Deliberately conservative: only when a viewer is attached AND the
             * screen is on. If the wallpaper is hidden or the screen is off, the
             * engine is supposed to be paused, and the existing attach or
             * screen-on path will start it.
             */
            DoomGame.get().resumeAfterForcedPause();
        } else if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            DiagLog.i(TAG, "onTrimMemory LOW: checkpoint");
            for (DoomWallpaperEngine e : engines) e.requestCheckpoint();
        } else if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            DiagLog.i(TAG, "onTrimMemory MODERATE: no action");
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        // No configuration-dependent state is held here; the engine loop reads
        // geometry per frame. Declared so the interface is satisfied.
    }

    @Override
    public void onLowMemory() {
        // Legacy callback, roughly CRITICAL urgency: same policy.
        onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
    }

    /**
     * The most recent presentation window's counters.
     *
     * Written when a viewer goes hidden and read by the per-minute diagnostic
     * sampler. The counters are per-Engine — the preview and the wallpaper have
     * separate surfaces and separate rates — so the sampler cannot hold them
     * itself; this carries the last window's summary across the gap so a field
     * report can say whether the loop presented what the engine produced.
     */
    static final class LastPresentationWindow {
        private static volatile String summary = "not measured yet";
        private LastPresentationWindow() {}
        static void set(String s) { summary = s; }
        static String get() { return summary; }
    }

    /**
     * The most recent completed frame trace, for the diagnostic.
     *
     * A trace runs for a few hundred ticks and stops, so the sampler's once-a-
     * minute line would almost always miss it. Publishing the last one means a
     * field report carries the loop's own timing without anyone having to catch
     * the exact moment it finished.
     */
    static final class LastFrameTrace {
        private static volatile String summary = "not traced";
        private LastFrameTrace() {}
        static void set(String s) { summary = s; }
        static String get() { return summary; }
    }

    private final class DoomWallpaperEngine extends Engine {
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final Paint bgPaint = new Paint();
        private final Paint textPaint = new Paint();
        private volatile boolean visible = false;
        private volatile boolean surfaceReady = false;
        private volatile boolean destroyed = false;
        private volatile boolean attachedToGame = false;
        private int width = 0;
        private int height = 0;
        private final Rect dst = new Rect();
        /** Scene composition and per-viewer image cache. */
        private WallpaperSceneRenderer sceneRenderer;
        /** Last scene accepted by the compositor; FULL_SCREEN keeps legacy framing. */
        private volatile String wallpaperSceneId = WallpaperScenes.FULL_SCREEN;
        private long frameIntervalMs = 1000L / Settings.DEFAULT_FPS;
        /** Current power and thermal limits. A thermal cap of zero means unrestricted. */
        private volatile boolean powerSaverOn = false;
        private volatile int thermalCapFps = 0;

        /** Last observed bot_target_present, and whether one has been seen. */
        private int lastTargetState = -1;
        private boolean targetSeen = false;
        private long lastPublishedFrame = -1;
        /** Engine image revision most recently blitted to the screen. */
        private long lastDrawnEngineFrame = -1;
        /** Changes whenever an overlay's appearance would differ. */
        private long lastDrawnOverlayStamp = -1;

        /*
         * Presentation counters, per viewer.
         *
         * These five are separate because they answer different questions:
         *
         *   attempts        the loop ran and decided to draw
         *   freshPosts      new engine pixels were copied AND posted
         *   repeatedPosts   the same pixels were posted again (an overlay
         *                   change, or a re-present of the cached image)
         *   failedPosts     a draw or a post did not happen
         *   skippedExports  the loop looked and decided nothing had changed
         *
         * They are per Engine, not process-wide, because the preview and the
         * wallpaper are separate surfaces with separate presentation rates; the
         * stats ledger is shared precisely because counters are not.
         */
        private long presAttempts = 0;
        private long presFreshPosts = 0;
        private long presRepeatedPosts = 0;
        private long presFailedPosts = 0;
        private long presSkippedExports = 0;
        private long presWindowStartMs = 0;

        /**
         * The loop's timing trace, off until asked for.
         *
         * Bounded by design: it collects a fixed number of ticks, summarises,
         * publishes and stops. A wallpaper that is always profiling is a
         * wallpaper that is never idle.
         */
        private final FrameTrace trace = new FrameTrace();

        /** A one-line summary for the diagnostic log and the settings screen. */
        private String presentationSummary() {
            return "attempts=" + presAttempts
                    + " fresh=" + presFreshPosts
                    + " repeated=" + presRepeatedPosts
                    + " failed=" + presFailedPosts
                    + " skipped=" + presSkippedExports;
        }

        /**
         * Drop the presentation baseline and its counters.
         *
         * Called on every transition that would otherwise mix two different
         * conditions into one average: becoming visible, losing the surface, and
         * the engine writer being replaced. Without this the first rate after a
         * resume is an average over the hidden window — the figure the roadmap
         * calls out as including the prior hidden window.
         */
        private void resetPresentationBaseline() {
            lastDrawnEngineFrame = -1;
            lastDrawnOverlayStamp = -1;
            // The first tick after a transition has no predecessor, and counting
            // the hidden interval as one enormous tick would poison the p95.
            lastTickStartMs = -1;
            /*
             * Tracing the whole visible window, when the user has asked for
             * verbose recording.
             *
             * Started here rather than at construction so the trace begins with
             * the window it describes. A trace started while hidden would spend
             * its samples on a loop that is not running.
             */
            if (DiagLog.getLevel() <= DiagLogCore.DEBUG) {
                tickStages = new long[FrameTrace.STAGES];
                trace.start();
            }
            presAttempts = 0;
            presFreshPosts = 0;
            presRepeatedPosts = 0;
            presFailedPosts = 0;
            presSkippedExports = 0;
            presWindowStartMs = SystemClock.elapsedRealtime();
        }

        /**
         * A cheap stamp of everything an overlay draws from.
         *
         * Any change here means the next frame's pixels differ even if the game
         * image did not, so it must be presented. Bucketed to whole seconds for
         * the HUD, because that is the rate its content changes at.
         */
        private long overlayRevision() {
            if ((!hudEnabled && !feedEnabled && !performanceOverlay.isEnabled())
                    || !overlaysAllowed()) return 0L;
            long stamp = (System.currentTimeMillis() / 1000L) << 8;
            if (feedEnabled) {
                stamp ^= (long) feedLines.size() * 31L;
                for (TelemetryWatcher.Event e : feedLines) stamp ^= e.atMs;
            }
            return stamp;
        }

        /*
         * Watchdog state. The engine writes a monotonic beat into the header on
         * every export and every heartbeat, so a stalled writer is detectable
         * without polling the process. This loop runs at the presentation rate
         * already, so the check is free.
         *
         * Only the VISIBLE engine watches: when the wallpaper is hidden the
         * engine is deliberately suspended and a missing beat means nothing.
         */
        private long lastWatchdogCheckMs = 0;
        private Settings.FramePacing pacing;
        private final PerformanceOverlay.FrameRate wallpaperFps =
                new PerformanceOverlay.FrameRate();

        /*
         * Overlay enablement, cached.
         *
         * render() asked Settings.isHudEnabled() and Settings.isFeedEnabled() on
         * every presented frame, and each call does a getApplicationContext() plus
         * a SharedPreferences lookup. That is a per-frame Context touch on the same
         * main looper the launcher's wallpaper host shares. onSettingsChanged()
         * already fires for every live engine on every preference write, so the
         * cache is refreshed exactly when it can change.
         */
        private volatile boolean hudEnabled = true;
        private volatile boolean feedEnabled = true;
        private final PerformanceOverlay performanceOverlay = new PerformanceOverlay("Wallpaper");
        /** Where the feed is anchored; see Settings.FEED_*. */
        private volatile int feedPosition = Settings.FEED_BOTTOM_RIGHT;
        /** Whether overlays should be suppressed when shown on the lock screen. */
        private volatile boolean lockScreenOverlays = true;
        private boolean stallLogged = false;
        private long lastHudRead = 0;
        private String hudText = null;
        private final Paint hudPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint hudBgPaint = new Paint();
        private final Rect hudPlate = new Rect();
        private int overlayTopInset;

        // Event feed. The watcher polls the header and turns counter deltas
        // into lines; the engine only renders what it is handed.
        private final TelemetryWatcher watcher = new TelemetryWatcher();
        /**
         * The process-wide stats ledger, NOT one per Engine.
         *
         * Android gives the preview and the applied wallpaper an Engine each,
         * and both poll the same header. With an accumulator apiece, one kill
         * was added to the lifetime total twice — the v1.8.9 gate clause "two
         * viewers count stats once". Ownership is the fix: every Engine feeds
         * the same accumulator, and the accumulator's own lock makes a flush
         * from one Engine and a sample from the other safe.
         *
         * The per-Engine state that genuinely IS per-viewer — the feed lines
         * and the presentation counters — stays where it is.
         */
        private final Stats.Accumulator stats = Stats.ledger();
        private final java.util.List<TelemetryWatcher.Event> feedLines =
                new java.util.ArrayList<>(4);
        private final Paint feedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint barPaint = new Paint();
        private final Paint mapLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mapBgPaint = new Paint();
        private final Rect mapPlate = new Rect();
        private final Paint feedBgPaint = new Paint();
        private final Rect feedPlate = new Rect();
        // Feed layout cache, keyed on the contents and the canvas width.
        private String feedLayoutKey = "";
        private int feedLayoutCanvasWidth = -1;
        private float feedLayoutWidest = 0f;

        private final Runnable frameTick = new Runnable() {
            @Override
            public void run() {
                /*
                 * Present only when the image or an overlay has changed.
                 *
                 * The overlay changes without the image changing — a feed line
                 * expires, the HUD's second ticks over — so the gate is on both.
                 * Presenting an identical frame re-uploads the same pixels to the
                 * compositor for nothing.
                 */
                /*
                 * The loop's own timing, when a trace has been asked for.
                 *
                 * The interval is measured from the previous tick's START, not
                 * from the previous tick's end, because the question is what
                 * period the loop actually achieved. The work is measured to the
                 * end of checkEngineLiveness(), so it covers everything this
                 * tick does rather than only the draw.
                 */
                final long tickStartMs = SystemClock.elapsedRealtime();
                wallpaperFps.sample(SystemClock.uptimeMillis());
                final long intervalMs = lastTickStartMs < 0
                        ? -1L : tickStartMs - lastTickStartMs;
                lastTickStartMs = tickStartMs;

                final long engineFrame = DoomGame.get().peekFrameId();
                final long overlayStamp = overlayRevision();
                if (tickStages != null) {
                    tickStages[FrameTrace.STAGE_PEEK] =
                            SystemClock.elapsedRealtime() - tickStartMs;
                }
                final boolean due = engineFrame < 0
                        || engineFrame != lastDrawnEngineFrame
                        || overlayStamp != lastDrawnOverlayStamp;
                if (due) {
                    presAttempts++;
                    DoomGame.DrawOutcome outcome = drawNowTimed(tickStages);
                    switch (outcome) {
                        case FRESH:
                            presFreshPosts++;
                            lastDrawnEngineFrame = engineFrame;
                            lastDrawnOverlayStamp = overlayStamp;
                            break;
                        case REPEATED:
                            presRepeatedPosts++;
                            lastDrawnEngineFrame = engineFrame;
                            lastDrawnOverlayStamp = overlayStamp;
                            break;
                        default:
                            // Deliberately NOT recorded as presented, and the
                            // baseline is left alone so the same frame is tried
                            // again rather than being marked as shown.
                            presFailedPosts++;
                            break;
                    }
                } else {
                    presSkippedExports++;
                }
                checkEngineLiveness();

                /*
                 * Summarise once the trace has its samples, and say which of the
                 * two faults this is.
                 *
                 * The comparison is against the interval the loop ASKED for. A
                 * tick that takes as long as its own target period cannot keep
                 * up however promptly it is scheduled, and a tick whose work is
                 * a small fraction of a late interval was not delayed by its own
                 * drawing.
                 */
                if (trace.record(intervalMs, SystemClock.elapsedRealtime() - tickStartMs,
                        tickStages)) {
                    // The trace is over: stop paying four clock reads a tick for
                    // numbers nobody is collecting.
                    tickStages = null;
                    String summary = trace.finishAndPublish();
                    if (summary != null) {
                        DiagLog.i(TAG, "frame trace: target=" + frameIntervalMs
                                + "ms " + summary);
                        LastFrameTrace.set("target=" + frameIntervalMs + "ms " + summary);
                    }
                }

                if (visible && !destroyed) {
                    /*
                     * Schedule the next tick so the PERIOD is the target, not
                     * the target plus this tick's work.
                     *
                     * The loop used to post the full interval after its work, so
                     * the real period was work + interval. That is invisible in
                     * the code and invisible in a rate, and the trace measured
                     * it exactly on the emulator:
                     *
                     *   target=33ms  interval med=60ms  work med=27ms
                     *
                     * 27 + 33 = 60. The loop was asking for 30 fps, achieving
                     * 16.6, and the arithmetic of its own scheduling explained
                     * the whole gap — the engine was producing 29 frames a
                     * second the wallpaper then declined to show at the rate the
                     * user had asked for.
                     *
                     * Subtracting the work is the smallest correction that
                     * fixes the period. It does not reduce the work: a tick that
                     * overruns its target still takes as long as it takes, and
                     * the delay floors at zero so a slow tick runs again
                     * immediately rather than accumulating debt.
                     */
                    long workMs = SystemClock.elapsedRealtime() - tickStartMs;
                    long delayMs = frameIntervalMs - workMs;
                    if (delayMs < 0) delayMs = 0;
                    handler.postDelayed(this, delayMs);
                }
            }
        };

        /** Coalesce scene/layout edits, then redraw through the existing loop. */
        private final Runnable wallpaperSceneRefresh = () -> {
            if (destroyed) return;
            refreshWallpaperScene();
            updateDisplaySettings();
            lastDrawnEngineFrame = -1;
            lastDrawnOverlayStamp = -1;
            if (visible && surfaceReady && attachedToGame) {
                handler.removeCallbacks(frameTick);
                handler.post(frameTick);
            }
        };
        /** Re-present the current frame when a newly selected image finishes decoding. */
        private final Runnable wallpaperSceneInvalidation = () -> {
            if (destroyed || !visible || !surfaceReady || !attachedToGame) return;
            lastDrawnEngineFrame = -1;
            lastDrawnOverlayStamp = -1;
            handler.removeCallbacks(frameTick);
            handler.post(frameTick);
        };

        /** When the previous tick started, or -1 before the first one. */
        private long lastTickStartMs = -1;

        /**
         * Per-stage scratch for the trace, or null when nothing is tracing.
         *
         * Null is the common case and the check that guards every write to it,
         * so an untraced tick pays one reference comparison rather than four
         * clock reads.
         */
        private long[] tickStages = null;

        /**
         * Start a bounded trace of this viewer's frame loop.
         *
         * Called from the settings screen's Trace button, and automatically when
         * the diagnostic level is "Everything" — so the trace is opt-in through a
         * control that already exists rather than a new setting.
         */
        void startFrameTrace() {
            tickStages = new long[FrameTrace.STAGES];
            trace.start();
            DiagLog.i(TAG, "frame trace started (" + trace.capacity()
                    + " ticks, target " + frameIntervalMs + "ms)");
        }

        /**
         * Notice a wedged or dead engine and report it, at most once per stall.
         *
         * The distinction that matters: an engine that is suspended (screen off,
         * or hidden) is not stalled, and an engine that is merely between beats
         * is not stalled either. Only a writer that has stopped beating while it
         * is supposed to be running counts.
         *
         * Recovery is deliberately conservative. This process shares a process
         * with the launcher's wallpaper host, so the response is to report and
         * stop trusting the values, not to start tearing down threads.
         */
        private void checkEngineLiveness() {
            long now = SystemClock.elapsedRealtime();
            if (now - lastWatchdogCheckMs < 1000L) return;
            lastWatchdogCheckMs = now;

            DoomGame g = DoomGame.get();
            if (!g.isEngineStarted()) return;

            /*
             * Pick up anything the engine said, including that it has ended.
             *
             * This runs once a second rather than on the sampler's minute: an
             * engine that has died is the one event where the reason is worth
             * having promptly, and the call is an integer read when nothing has
             * happened. Note it reports and returns — the recovery decision stays
             * with the stall logic below, so there is still one authority.
             */
            EngineFaults.check(DoomWallpaperService.this);

            /*
             * Target-state transitions, at the watchdog's 1 Hz.
             *
             * Round 81 put this in DiagSampler, which runs once a MINUTE — a
             * sampler cannot resolve an event shorter than its own period, and
             * the question is whether the bot loses its target for one tic
             * (ordinary re-acquisition between kills) or for tens of tics (the
             * defect). The watchdog already runs at 1 Hz and already reads
             * engine state, so this is the least-change correct home.
             *
             * Pairs of lines give the gap exactly: leveltime is the engine's own
             * per-level tic counter.
             */
            {
                DoomGame.Telemetry tt = g.readTelemetry();
                if (tt != null) {
                    if (targetSeen && tt.botTargetPresent == 0 && tt.botThreatCount > 0) {
                        DiagLog.w(TAG, "target LOST with " + tt.botThreatCount
                                + " threats at leveltime=" + tt.levelTime);
                    } else if (targetSeen && tt.botTargetPresent == 1
                            && lastTargetState == 0) {
                        DiagLog.i(TAG, "target re-acquired at leveltime=" + tt.levelTime
                                + " threats=" + tt.botThreatCount);
                    }
                    lastTargetState = tt.botTargetPresent;
                    targetSeen = true;
                }
            }

            long idle = g.getWriterIdleMs();
            if (idle < 0) return;                    // no header yet

            /*
             * Ask EngineHealth, rather than re-deriving "stalled" from the idle
             * figure. The two disagreed, and the field report shows what that
             * looked like on a real phone:
             *
             *   WARN engine stalled: no writer beat for 17s (epoch 2)
             *   INFO engine recovered: writer beating again after 0s
             *
             * ten milliseconds apart, twice in the same report. The engine had
             * not stalled at all — the app had suspended it when the screen went
             * off, and the watchdog was looking only at the idle figure, which
             * says nothing about intent. EngineHealth already distinguishes
             * "stopped" from "paused on purpose" (SUSPENDED) and from "the bot
             * is dead" (PAUSED); this is the authority the rest of the app
             * renders, so it is the authority to ask.
             */
            EngineHealth health = EngineHealth.observe(DoomWallpaperService.this,
                    g.isEngineStarted(), g.getStartRequestedAtMs(), g.getLastFrameError());
            boolean stalled = health.state == EngineHealth.STALLED;

            /*
             * Do not judge a writer that has just been resumed.
             *
             * A suspended engine publishes nothing, so on resume the header is
             * stale in both directions: an old beat, and an old `suspended` flag
             * saying it was never suspended. EngineHealth therefore reports
             * STALLED, correctly by its own inputs, for an engine the app itself
             * paused — and the first check after resuming fires before the writer
             * has had any chance to beat. Waiting one stale-window past the
             * resume removes the whole class: a genuine failure still reports,
             * four seconds later than it would have.
             */
            long resumedAt = g.getLastResumeMs();
            if (resumedAt > 0 && now - resumedAt < EngineHealth.STALE_MS + 1000L) {
                stalled = false;
            }

            /*
             * And never call it a failure while the app is the one holding it
             * paused. This covers the gap the resume grace cannot: the watchdog
             * runs the moment a viewer attaches, which is *before* the resume
             * request is sent, so `lastResumeMs` is still the old one. A
             * v1.8.2 field report caught exactly that hole — three stalls logged
             * 11 ms after attach and 24 ms before "engine resumed".
             */
            if (g.isAppSuspended()) {
                stalled = false;
            }

            if (stalled && !stallLogged) {
                stallLogged = true;
                DiagLog.w(TAG, "engine stalled: no writer beat for " + (idle / 1000) + "s"
                        + " (epoch " + g.getEpoch() + ", health " + health.state + ")");
                /*
                 * Count it as a fault so a machine that stalls repeatedly trips
                 * the breaker instead of restarting forever. Note this is
                 * recorded, not acted on: the engine may recover on its own, and
                 * a wallpaper that fights its own engine is worse than one that
                 * reports honestly.
                 */
                EngineHealth.recordFault(DoomWallpaperService.this);
            } else if (!stalled && stallLogged) {
                stallLogged = false;
                DiagLog.i(TAG, "engine recovered: writer beating again after "
                        + (idle / 1000) + "s");
                // A clean recovery means the earlier fault was transient.
                EngineHealth.clearFaults(DoomWallpaperService.this);
            }

            /*
             * A replaced writer is a new measurement generation.
             *
             * Frame ids restart at zero and the engine's counters restart with
             * them, so a rate or a frame count that spans the replacement
             * averages two different engines. The epoch is the engine's own
             * statement that this happened; when it changes, the presentation
             * baseline and the process-wide rate window are both dropped.
             */
            long epoch = g.getEpoch();
            if (epoch >= 0 && epoch != lastSeenEpoch) {
                if (lastSeenEpoch >= 0) {
                    DiagLog.i(TAG, "writer replaced (epoch " + lastSeenEpoch
                            + " -> " + epoch + "); measurement baselines reset");
                    resetPresentationBaseline();
                    g.resetRateWindow();
                }
                lastSeenEpoch = epoch;
            }
        }

        /** The engine epoch this viewer last measured against, or -1. */
        private long lastSeenEpoch = -1;

        DoomWallpaperEngine() {
            // Pick up the user's saved presentation settings.
            PowerManager pm = (PowerManager)
                    getSystemService(Context.POWER_SERVICE);
            powerSaverOn = pm != null && pm.isPowerSaveMode();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null) {
                try {
                    lastThermalStatus = pm.getCurrentThermalStatus();
                    thermalCapFps = Settings.thermalCapForStatus(lastThermalStatus);
                } catch (RuntimeException e) {
                    DiagLog.w(TAG, "could not read initial thermal status", e);
                }
            }
            /*
             * Seed the interval AND tell the engine. Seeding the field alone
             * left the render cap unsent until a thermal or power-saver event
             * happened to fire applyEffectiveFps(), so on a healthy device the
             * engine kept rendering at its natural rate indefinitely — the exact
             * bug this release exists to fix.
             */
            applyEffectiveFps();
            engines.add(this);
            preparingFirstRun = !new java.io.File(
                    DoomWallpaperService.this.getFilesDir(), "base/root.edf").isFile();
            bgPaint.setColor(Color.BLACK);
            textPaint.setColor(Color.WHITE);
            textPaint.setTextSize(28f);
            textPaint.setAntiAlias(true);
            hudPaint.setColor(Color.WHITE);
            hudPaint.setTextSize(30f);
            hudPaint.setShadowLayer(3f, 0f, 0f, Color.BLACK);
            hudBgPaint.setColor(0x99000000);
            feedPaint.setColor(0xFFFFFFFF);
            feedPaint.setTextSize(24f);
            feedPaint.setShadowLayer(3f, 0f, 0f, Color.BLACK);
            feedBgPaint.setColor(0x99000000);
            watcher.setListener(event -> {
                feedLines.add(event);
                while (feedLines.size() > 4) feedLines.remove(0);
            });
            // Stats rides the same poll: one header read feeds both.
            watcher.setSampleListener(stats::onSample);
            refreshOverlayFlags();
            refreshWallpaperScene();
        }

        @Override
        public void onCreate(SurfaceHolder holder) {
            super.onCreate(holder);
            DiagLog.i(TAG, "engine onCreate");
            setOffsetNotificationsEnabled(false);
            overlayTopInset = defaultOverlayTopInset();
        }

        @Override
        public void onApplyWindowInsets(WindowInsets insets) {
            super.onApplyWindowInsets(insets);
            overlayTopInset = Math.max(defaultOverlayTopInset(),
                    Math.max(insets.getStableInsetTop(), insets.getSystemWindowInsetTop()));
        }

        private int defaultOverlayTopInset() {
            return isPreview() ? 0 : Math.round(24f * getResources().getDisplayMetrics().density);
        }

        @Override
        public void onSurfaceCreated(SurfaceHolder holder) {
            super.onSurfaceCreated(holder);
            // A new surface means this engine is live again.
            destroyed = false;
            surfaceReady = true;
            DiagLog.i(TAG, "onSurfaceCreated");
            refreshWallpaperScene();

            /*
             * Record the geometry HERE as well as in onSurfaceChanged.
             *
             * Some launchers create the surface without a subsequent change
             * callback, so relying on onSurfaceChanged alone left width and
             * height at zero — which meant the field of view was never computed
             * and the render cap's re-assert had nothing to work with.
             */
            try {
                android.graphics.Rect r = holder.getSurfaceFrame();
                if (r != null && r.width() > 0 && r.height() > 0) {
                    width = r.width();
                    height = r.height();
                    DiagLog.i(TAG, "surface frame " + width + "x" + height);
                }
            } catch (Throwable t) {
                DiagLog.w(TAG, "could not read the surface frame", t);
            }

            if (visible) prepareAndAttach();
            updateDisplaySettings();
            ViewerDisplaySettings.reapply();

            drawNow();
            if (visible) {
                // A surface can be recreated while its Engine remains visible.
                // If a memory trim found it unavailable, this is the point that
                // makes the single frame loop eligible to run again.
                handler.removeCallbacks(frameTick);
                handler.post(frameTick);
            }
        }

        @Override
        public void onSurfaceChanged(SurfaceHolder holder, int format, int w, int h) {
            super.onSurfaceChanged(holder, format, w, h);
            width = w;
            height = h;
            applyEffectiveFps();
            DiagLog.i(TAG, "onSurfaceChanged " + w + "x" + h);
            // A resized canvas invalidates every cached text measurement.
            hudLayoutValid = false;
            drawNow();
        }

        @Override
        public void onSurfaceRedrawNeeded(SurfaceHolder holder) {
            super.onSurfaceRedrawNeeded(holder);
            drawNow();
        }

        @Override
        public void onVisibilityChanged(boolean isVisible) {
            super.onVisibilityChanged(isVisible);
            DiagLog.i(TAG, "onVisibilityChanged " + isVisible);
            visible = isVisible;
            performanceOverlay.reset();
            if (isVisible) wallpaperFps.reset();
            else rememberWallpaperFps();
            if (isVisible) {
                refreshWallpaperScene();
                prepareAndAttach();
            } else {
                handler.removeCallbacks(frameTick);
                watcher.stop();
                /*
                 * Report the window before it is discarded: these are the only
                 * numbers that say whether the loop presented what the engine
                 * produced, and the log is where a field report can carry them.
                 *
                 * Only when the window actually ran. A viewer that attached and
                 * detached inside the same tick — which is what happens when the
                 * settings screen is opened immediately — produced a window of
                 * zero seconds and zero of everything, and logging that adds a
                 * line saying nothing at the moment a reader is looking for
                 * signal.
                 */
                long windowMs = SystemClock.elapsedRealtime() - presWindowStartMs;
                if (windowMs >= 1000L && presAttempts + presSkippedExports > 0) {
                    String summary = presentationSummary() + " over " + (windowMs / 1000) + "s";
                    DiagLog.i(TAG, "presentation window: " + summary);
                    // Keep the last one for the per-minute sampler, so a field
                    // report carries the presentation split without anyone
                    // having to catch the moment the wallpaper was hidden.
                    LastPresentationWindow.set(summary);
                }
                stats.flush();
                GameDataPreparation.removeListener(preparationListener);
                preparingFirstRun = false;
                detachFromGame();
            }
        }

        @Override
        public void onDestroy() {
            watcher.stop();
            rememberWallpaperFps();
            handler.removeCallbacks(wallpaperSceneRefresh);
            handler.removeCallbacks(wallpaperSceneInvalidation);
            handler.removeCallbacks(thermalRecoveryCheck);
            stats.flush();
            GameDataPreparation.removeListener(preparationListener);
            preparingFirstRun = false;
            detachFromGame();
            closeWallpaperSceneRenderer();
            engines.remove(this);
            super.onDestroy();
        }

        @Override
        public void onSurfaceDestroyed(SurfaceHolder holder) {
            super.onSurfaceDestroyed(holder);
            surfaceReady = false;
            resetPresentationBaseline();
            performanceOverlay.reset();
            rememberWallpaperFps();
            if (sceneRenderer != null) sceneRenderer.releaseBackground();
            destroyed = true;
            handler.removeCallbacks(frameTick);
            DiagLog.i(TAG, "onSurfaceDestroyed");
            detachFromGame();
        }

        private void applyEffectiveFps() {
            int requested = Settings.getTargetFps(DoomWallpaperService.this);
            pacing = framePacing(requested);
            long interval = (1000L + pacing.viewCap - 1) / pacing.viewCap;
            if (frameIntervalMs != interval) {
                frameIntervalMs = interval;
                if (visible && !destroyed && surfaceReady) {
                    handler.removeCallbacks(frameTick);
                    handler.post(frameTick);
                }
            }
            updateDisplaySettings();
        }

        private Settings.FramePacing framePacing(int requested) {
            Context display = Build.VERSION.SDK_INT >= 29 && surfaceReady
                    ? getDisplayContext() : DoomWallpaperService.this;
            if (display == null) display = DoomWallpaperService.this;
            return Settings.framePacing(requested, Settings.displayRefreshRate(display),
                    powerSaverOn, thermalCapFps, false);
        }

        /** Battery saver halves the presentation rate. */
        void setPowerSaver(boolean on) {
            if (powerSaverOn == on) return;
            powerSaverOn = on;
            applyEffectiveFps();
            // Lighting is disabled in Battery Saver; invalidate the cached
            // presentation so the change is visible even if Doom is idle.
            lastDrawnEngineFrame = -1;
            lastDrawnOverlayStamp = -1;
            if (visible && !destroyed) {
                handler.removeCallbacks(frameTick);
                handler.post(frameTick);
            }
        }

        /** Thermal pressure lowers the rate in steps. */
        /**
         * Thermal response, with hysteresis.
         *
         * Two problems with the previous version. First, it had no memory: a
         * device oscillating around a threshold adopted every status change
         * immediately, so the rate flapped and the listener — registered on the
         * main executor — re-posted the frame tick on each flap. Second, and more
         * seriously, capping only the presentation rate did not reduce heat at
         * all: the engine still rasterised at its natural rate, so a throttled
         * device paid full render cost and the user simply saw fewer of those
         * frames. The worst of both.
         *
         * Now the cap reaches the engine's render rate through applyEffectiveFps,
         * so thermal pressure genuinely reduces the work that caused it. Recovery
         * is deliberately slower than adoption: dropping the cap the instant a
         * status clears would let the device heat straight back up.
         */
        private int pendingThermalCap = -1;
        private int pendingThermalStatus = -1;
        private int lastThermalStatus = -1;
        private final Runnable thermalRecoveryCheck = () -> {
            if (pendingThermalCap < 0) return;

            int currentStatus = lastThermalStatus;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                PowerManager pm = (PowerManager)
                        getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    try {
                        currentStatus = pm.getCurrentThermalStatus();
                    } catch (RuntimeException e) {
                        DiagLog.w(TAG, "could not recheck thermal status after recovery delay", e);
                    }
                }
            }

            // A newer status supersedes this timer. Re-enter through the same
            // transition path so a worsening status tightens immediately and
            // a different recovery target gets its own full cooling interval.
            if (currentStatus != lastThermalStatus) {
                setThermalStatus(currentStatus);
                return;
            }

            int wanted = Settings.thermalCapForStatus(currentStatus);
            if (currentStatus != pendingThermalStatus
                    || wanted != pendingThermalCap
                    || !isThermalRecovery(wanted)) {
                clearPendingThermalRecovery();
                return;
            }

            clearPendingThermalRecovery();
            thermalCapFps = wanted;
            DiagLog.i(TAG, "thermal recovery confirmed at status " + currentStatus
                    + " -> cap " + wanted + " fps");
            applyEffectiveFps();
        };

        void setThermalStatus(int status) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;

            int wanted = Settings.thermalCapForStatus(status);
            boolean statusChanged = status != lastThermalStatus;
            lastThermalStatus = status;
            if (statusChanged) clearPendingThermalRecovery();

            /*
             * Tightening is immediate — heat is a reason to act now. Loosening
             * waits, so a brief dip below the threshold does not restore full
             * rate and immediately re-heat the device.
             */
            if (isThermalRecovery(wanted) && wanted != thermalCapFps) {
                if (pendingThermalCap != wanted || pendingThermalStatus != status) {
                    clearPendingThermalRecovery();
                    pendingThermalCap = wanted;
                    pendingThermalStatus = status;
                    handler.postDelayed(thermalRecoveryCheck, Settings.THERMAL_RECOVERY_MS);
                    DiagLog.i(TAG, "thermal recovery pending at status " + status
                            + " for " + Settings.THERMAL_RECOVERY_MS + "ms");
                }
                return;
            }

            if (wanted == thermalCapFps) return;

            clearPendingThermalRecovery();
            thermalCapFps = wanted;
            DiagLog.i(TAG, "thermal status " + status + " -> cap " + wanted + " fps");
            applyEffectiveFps();
        }

        private boolean isThermalRecovery(int wanted) {
            return thermalCapFps > 0
                    && (wanted == 0 || wanted > thermalCapFps);
        }

        private void clearPendingThermalRecovery() {
            handler.removeCallbacks(thermalRecoveryCheck);
            pendingThermalCap = -1;
            pendingThermalStatus = -1;
        }

        /**
         * Re-read settings after the user changes them. Called by the service
         * when SharedPreferences change, so a new frame rate takes effect
         * without the user having to re-pick the wallpaper.
         */
        /** Re-read the overlay toggles; called on construction and on settings change. */
        private void refreshOverlayFlags() {
            hudEnabled = Settings.isHudEnabled(DoomWallpaperService.this);
            feedEnabled = Settings.isFeedEnabled(DoomWallpaperService.this);
            performanceOverlay.setEnabled(
                    Settings.isPerformanceOverlayEnabled(DoomWallpaperService.this));
            feedPosition = Settings.getFeedPosition(DoomWallpaperService.this);
            lockScreenOverlays = Settings.isLockScreenOverlayEnabled(DoomWallpaperService.this);
        }

        /**
         * Whether overlays should be drawn right now.
         *
         * The lock screen is where a wallpaper is most often seen, and also where
         * a status strip competes with the user's own notifications. Rather than
         * guess the window from a callback whose semantics vary by OEM, this uses
         * the keyguard state, which is unambiguous and cheap to query.
         *
         * On any error it returns the permissive answer: showing an overlay the
         * user did not want is a smaller failure than blanking the screen.
         */
        private boolean overlaysAllowed() {
            if (lockScreenOverlays) return true;
            try {
                android.app.KeyguardManager km = (android.app.KeyguardManager)
                        getSystemService(Context.KEYGUARD_SERVICE);
                return km == null || !km.isKeyguardLocked();
            } catch (Throwable t) {
                return true;
            }
        }

        void onSettingsChanged() {
            refreshOverlayFlags();
            applyEffectiveFps();
            lastDrawnEngineFrame = -1;
            drawNow();
        }

        /** Reload scene selection or layout after the dedicated store changes. */
        void onWallpaperSceneChanged() {
            handler.removeCallbacks(wallpaperSceneRefresh);
            handler.post(wallpaperSceneRefresh);
        }

        /**
         * Resolve an invalid or missing selection to the built-in fullscreen
         * scene, then apply the matching saved layout to this Engine's renderer.
         */
        private void refreshWallpaperScene() {
            WallpaperScenes.Scene scene = null;
            try {
                String requestedId = WallpaperScenes.activeId(DoomWallpaperService.this);
                scene = WallpaperScenes.find(DoomWallpaperService.this, requestedId);
                if (scene == null) {
                    DiagLog.w(TAG, "wallpaper scene unavailable; using fullscreen fallback");
                    scene = WallpaperScenes.find(DoomWallpaperService.this,
                            WallpaperScenes.FULL_SCREEN);
                }
                if (scene == null) {
                    DiagLog.w(TAG, "fullscreen wallpaper scene unavailable; using legacy renderer");
                    wallpaperSceneId = WallpaperScenes.FULL_SCREEN;
                    closeWallpaperSceneRenderer();
                    return;
                }

                WallpaperScenes.Layout layout = WallpaperScenes.layout(
                        DoomWallpaperService.this, scene.id);
                if (layout == null) {
                    layout = WallpaperScenes.defaultLayout(scene.id);
                }
                if (sceneRenderer == null) {
                    sceneRenderer = new WallpaperSceneRenderer(DoomWallpaperService.this);
                    sceneRenderer.setInvalidationListener(
                            () -> handler.post(wallpaperSceneInvalidation));
                }
                sceneRenderer.setScene(scene, layout);
                wallpaperSceneId = scene.id;
            } catch (RuntimeException e) {
                DiagLog.w(TAG, "could not apply wallpaper scene; using legacy renderer", e);
                wallpaperSceneId = WallpaperScenes.FULL_SCREEN;
                closeWallpaperSceneRenderer();
            }
        }

        /** Release renderer-owned bitmaps when this Engine is finished. */
        private void closeWallpaperSceneRenderer() {
            WallpaperSceneRenderer renderer = sceneRenderer;
            sceneRenderer = null;
            if (renderer != null) {
                try {
                    renderer.close();
                } catch (RuntimeException e) {
                    DiagLog.w(TAG, "could not close wallpaper scene renderer", e);
                }
            }
        }

        /**
         * Persist now, off the trim callback's thread. Either reply means the
         * engine answered; "ERR no live level to save" is normal at a title
         * screen and is not a fault.
         */
        void requestCheckpoint() {
            DoomGame.get().requestCheckpoint();
        }

        /**
         * Stop presenting while the shared image cache is released.
         */
        void enterCriticalMemory() {
            handler.removeCallbacks(frameTick);
            if (sceneRenderer != null) sceneRenderer.releaseBackground();
            DiagLog.w(TAG, "critical memory: frame tick stopped");
        }

        /** Resume the visible, live surface once after a cache release. */
        void resumeAfterCriticalMemory() {
            handler.removeCallbacks(frameTick);
            SurfaceHolder holder = getSurfaceHolder();
            android.view.Surface surface = holder == null ? null : holder.getSurface();
            if (visible && surfaceReady && !destroyed && holder != null
                    && surface != null && surface.isValid()) {
                ViewerDisplaySettings.reapply();
                handler.post(frameTick);
                DiagLog.i(TAG, "critical memory: visible frame tick resumed");
            }
        }

        /** Draw one frame. Returns true if the canvas was updated. */
        /**
         * Draw the current frame and post it, reporting what actually happened.
         *
         * The old version returned true from inside the try block and ignored
         * unlockCanvasAndPost()'s failure in the finally block, so a post that
         * threw was indistinguishable from one that succeeded — and the caller
         * recorded the frame as presented either way. The post is now the last
         * statement, and its failure is a FAILED outcome.
         *
         * The outcome also distinguishes a new image from a re-present of the
         * cached one, which is what makes "presents per second" comparable to
         * the engine's own frame rate rather than to the draw loop's cadence.
         */
        private DoomGame.DrawOutcome drawNow() {
            return drawNowTimed(null);
        }

        /**
         * Draw and post, reporting how long each stage took.
         *
         * The three stages have three different fixes, so the trace has to
         * separate them: waiting for the canvas is the compositor's cost,
         * copying and blitting the frame is the wallpaper's own cost and the one
         * item 94's Surface path exists to remove, and posting is the price of
         * showing anything at all.
         *
         * @param stageMs filled with per-stage milliseconds when non-null
         */
        private DoomGame.DrawOutcome drawNowTimed(long[] stageMs) {
            if (!visible || destroyed || !surfaceReady) return DoomGame.DrawOutcome.FAILED;
            SurfaceHolder holder = getSurfaceHolder();
            if (holder == null || !holder.getSurface().isValid()) {
                return DoomGame.DrawOutcome.FAILED;
            }
            Canvas canvas = null;
            DoomGame.DrawOutcome outcome = DoomGame.DrawOutcome.FAILED;
            boolean postFailed = false;
            long t0 = SystemClock.elapsedRealtime();
            try {
                // The Android 16 emulator retains a sync fence for each software
                // post. Keep one renderer for the entire life of a surface.
                canvas = Build.VERSION.SDK_INT >= 36
                        ? holder.lockHardwareCanvas() : holder.lockCanvas();
                long t1 = SystemClock.elapsedRealtime();
                if (stageMs != null && stageMs.length > FrameTrace.STAGE_LOCK) {
                    stageMs[FrameTrace.STAGE_LOCK] = t1 - t0;
                }
                if (canvas == null) return DoomGame.DrawOutcome.FAILED;
                outcome = render(canvas, stageMs);

            } catch (Exception e) {
                DiagLog.w(TAG, "draw failed", e);
                outcome = DoomGame.DrawOutcome.FAILED;
            } finally {
                if (canvas != null) {
                    long t2 = SystemClock.elapsedRealtime();
                    try {
                        holder.unlockCanvasAndPost(canvas);
                    } catch (Exception e) {
                        // A post that did not land is not a presented frame. Say
                        // so rather than counting it.
                        postFailed = true;
                        DiagLog.w(TAG, "unlockCanvasAndPost failed", e);
                    }
                    if (stageMs != null && stageMs.length > FrameTrace.STAGE_POST) {
                        stageMs[FrameTrace.STAGE_POST] =
                                SystemClock.elapsedRealtime() - t2;
                    }
                }
            }
            if (postFailed) return DoomGame.DrawOutcome.FAILED;
            if (outcome != DoomGame.DrawOutcome.FAILED) wallpaperFps.record();
            return outcome;
        }

        /**
         * Draw one frame into the canvas and report what it achieved.
         *
         * The outcome is the engine's, not the overlay's: a placeholder drawn
         * because no frame is available is not a presented frame, and a
         * re-present of the cached image is not a new one. The caller counts
         * them separately for exactly that reason.
         */
        private DoomGame.DrawOutcome render(Canvas canvas) {
            return render(canvas, null);
        }

        private DoomGame.DrawOutcome render(Canvas canvas, long[] stageMs) {
            int w = canvas.getWidth();
            int h = canvas.getHeight();

            boolean fullScreen = WallpaperScenes.FULL_SCREEN.equals(wallpaperSceneId);
            int mode = Settings.getDisplayMode(DoomWallpaperService.this);
            Settings.displayDestination(dst, w, h, fullScreen || sceneRenderer == null, mode);

            DoomGame.DrawOutcome outcome;
            WallpaperSceneRenderer renderer = sceneRenderer;
            if (renderer != null) {
                if (WallpaperScenes.FULL_SCREEN.equals(wallpaperSceneId)) {
                    // The legacy Fit/Fill path relies on black bars. Clear only
                    // this scene here; room/photo scenes draw their own canvas.
                    long clearStartMs = SystemClock.elapsedRealtime();
                    canvas.drawColor(Color.BLACK);
                    if (stageMs != null && stageMs.length > FrameTrace.STAGE_CLEAR) {
                        stageMs[FrameTrace.STAGE_CLEAR] =
                                SystemClock.elapsedRealtime() - clearStartMs;
                    }
                }
                try {
                    outcome = renderer.draw(canvas, dst, stageMs,
                            powerSaverOn ? 0f : 1f);
                } catch (RuntimeException e) {
                    DiagLog.w(TAG, "wallpaper scene draw failed; using legacy renderer", e);
                    closeWallpaperSceneRenderer();
                    wallpaperSceneId = WallpaperScenes.FULL_SCREEN;
                    updateDisplaySettings();
                    Settings.displayDestination(dst, w, h, true, mode);
                    outcome = drawLegacyFrame(canvas, dst, stageMs);
                }
            } else {
                // A compositor construction failure should not take down the
                // wallpaper; retain the original Doom-only presentation path.
                outcome = drawLegacyFrame(canvas, dst, stageMs);
            }
            if (outcome == DoomGame.DrawOutcome.FAILED) {
                // Photo and preset scenes already provide their background and
                // opaque screen aperture while the game frame is unavailable.
                if (WallpaperScenes.FULL_SCREEN.equals(wallpaperSceneId)) {
                    drawPlaceholder(canvas, w, h);
                }
                if (!performanceOverlay.isEnabled()) return outcome;
            }

            long ovlStartMs = SystemClock.elapsedRealtime();
            boolean overlays = (hudEnabled || feedEnabled || performanceOverlay.isEnabled())
                    && overlaysAllowed();
            if (outcome != DoomGame.DrawOutcome.FAILED && hudEnabled && overlays) {
                int save = canvas.save();
                canvas.translate(0, overlayTopInset);
                drawHud(canvas);
                canvas.restoreToCount(save);
            }
            if (outcome != DoomGame.DrawOutcome.FAILED && feedEnabled && overlays) {
                drawFeed(canvas);
            }
            if (performanceOverlay.isEnabled()) {
                if (overlays) performanceOverlay.draw(canvas, wallpaperFps,
                        pacing, ViewerDisplaySettings.controlsEngine(this));
                else performanceOverlay.reset();
            }
            if (stageMs != null && stageMs.length > FrameTrace.STAGE_OVERLAY) {
                stageMs[FrameTrace.STAGE_OVERLAY] =
                        SystemClock.elapsedRealtime() - ovlStartMs;
            }
            return outcome;
        }

        /** Original Doom-only path used if scene composition is unavailable. */
        private DoomGame.DrawOutcome drawLegacyFrame(Canvas canvas, Rect destination,
                long[] stageMs) {
            long clearStartMs = SystemClock.elapsedRealtime();
            canvas.drawColor(Color.BLACK);
            if (stageMs != null && stageMs.length > FrameTrace.STAGE_CLEAR) {
                stageMs[FrameTrace.STAGE_CLEAR] =
                        SystemClock.elapsedRealtime() - clearStartMs;
            }
            return DoomGame.get().drawOutcome(canvas, destination, stageMs);
        }

        /**
         * Draw the event feed in the top-right corner: what the bot just did.
         *
         * The watcher has already decided which lines are worth showing; this
         * only lays them out and drops the ones that have faded. Drawn newest
         * last so the most recent event sits nearest the corner and the eye
         * lands on it first.
         */
        private void drawFeed(Canvas canvas) {
            long now = System.currentTimeMillis();
            for (Iterator<TelemetryWatcher.Event> it = feedLines.iterator(); it.hasNext();) {
                if (it.next().expired(now)) it.remove();
            }
            if (feedLines.isEmpty()) return;

            float size = Math.max(20f, canvas.getWidth() * 0.026f);
            feedPaint.setTextSize(size);
            float pad = size * 0.5f;
            float lineHeight = size * 1.35f;

            /*
             * Measure only when the feed contents actually changed. The feed
             * changes on events, but this method runs per presented frame, so a
             * per-frame measureText over up to four lines was pure waste at the
             * user's chosen rate.
             */
            String feedKey = feedLines.size() + ":";
            for (TelemetryWatcher.Event e : feedLines) feedKey += e.atMs + "," + e.text + "|";
            float widest;
            if (feedKey.equals(feedLayoutKey) && canvas.getWidth() == feedLayoutCanvasWidth) {
                widest = feedLayoutWidest;
            } else {
                widest = 0f;
                for (TelemetryWatcher.Event e : feedLines) {
                    widest = Math.max(widest, feedPaint.measureText(e.text));
                }
                feedLayoutKey = feedKey;
                feedLayoutCanvasWidth = canvas.getWidth();
                feedLayoutWidest = widest;
            }
            float plateW = widest + pad * 2;
            float plateH = lineHeight * feedLines.size() + pad;

            /*
             * Two anchors, because one does not fit every launcher.
             *
             * The default sits ABOVE THE DOCK rather than at the top of the
             * canvas: a top-right feed collides with the first row of launcher
             * icons and sits under the notification shade, and a wallpaper that
             * fights the launcher is a wallpaper that gets uninstalled.
             *
             * But "above the dock" is not universal either — a launcher with a
             * tall dock, a large display-size setting or a big font pushes the
             * feed into the icons — so the top-left anchor is offered as well.
             * Both are measured from the canvas, so neither depends on a device.
             */
            final float right;
            final float top;
            if (feedPosition == Settings.FEED_TOP_LEFT) {
                top = overlayTopInset + Math.max(size * 2.5f,
                        hudEnabled && hudText != null ? hudPlate.height() : 0);
                right = pad * 2 + plateW;
            } else {
                float bottom = canvas.getHeight() - size * 4f;
                top = bottom - plateH;
                right = canvas.getWidth() - pad * 2;
            }
            feedPlate.set((int) (right - plateW), (int) top,
                    (int) right, (int) (top + plateH));

            // Only salient events get a plate; ambient lines are dim text so the
            // top of the screen stays calm during ordinary play.
            boolean anySalient = false;
            for (TelemetryWatcher.Event e : feedLines) {
                if (e.kind.salient()) { anySalient = true; break; }
            }
            if (anySalient) {
                canvas.drawRect(feedPlate, feedBgPaint);
            }

            float y = top + pad + size;
            for (TelemetryWatcher.Event e : feedLines) {
                boolean salient = e.kind.salient();
                feedPaint.setAlpha(salient ? 255 : 150);
                feedPaint.setTextSize(salient ? size * 1.08f : size);
                canvas.drawText(e.text, feedPlate.left + pad, y, feedPaint);
                y += lineHeight;
            }
            feedPaint.setAlpha(255);
            feedPaint.setTextSize(size);
        }

        /**
         * The empty state, which is the first frame a user ever sees.
         *
         * The system wallpaper picker can open before the user has imported an IWAD.
         * Show the action it needs, or the current engine startup state.
         */
        private void drawPlaceholder(Canvas canvas, int w, int h) {
            float size = Math.max(24f, w * 0.030f);
            textPaint.setTextSize(size);

            String title = "DOOMSCAPE";
            String detail;

            DoomGame g = DoomGame.get();
            if (preparingFirstRun) {
                detail = "preparing engine resources…";
            } else if (preparationFailed) {
                detail = "open DoomScape to prepare engine resources";
            } else if (!g.isEngineStarted()
                    && !WadLibrary.hasSelectedFile(DoomWallpaperService.this)) {
                detail = "open DoomScape to import or select an IWAD";
            } else if (!g.isEngineStarted() && g.getWadStartError() != null) {
                detail = "check the selected IWAD in DoomScape";
            } else if (!g.isEngineStarted()) {
                detail = "waiting for the engine to start";
            } else {
                String err = g.getLastFrameError();
                EngineHealth health = EngineHealth.observe(DoomWallpaperService.this,
                        true, g.getStartRequestedAtMs(), err);
                if (EngineFaults.hasExited()) {
                    detail = "The engine stopped. Open DoomScape for details.";
                } else if (health.state == EngineHealth.STARTING) {
                    detail = health.describe();
                } else if (err != null && g.getLastFrameErrorAgeMs() > 10000) {
                    detail = "no frames: " + err;
                } else if (health.state == EngineHealth.STALLED) {
                    detail = "engine stalled " + (health.writerIdleMs / 1000) + "s";
                } else if (health.state == EngineHealth.NO_HEADER) {
                    detail = "Still waiting for frames. Open DoomScape for details.";
                } else {
                    detail = "starting the engine...";
                }
            }

            float titleW = textPaint.measureText(title);
            float detailW = textPaint.measureText(detail);
            float pad = size;
            float plateW = Math.max(titleW, detailW) + pad * 2;
            float plateH = size * 3.6f;

            hudPlate.set((int) ((w - plateW) / 2f), (int) ((h - plateH) / 2f),
                    (int) ((w + plateW) / 2f), (int) ((h + plateH) / 2f));
            canvas.drawRect(hudPlate, hudBgPaint);

            float cx = w / 2f;
            textPaint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(title, cx, hudPlate.top + size * 1.5f, textPaint);
            textPaint.setTextSize(size * 0.62f);
            canvas.drawText(detail, cx, hudPlate.top + size * 2.8f, textPaint);
            textPaint.setTextAlign(Paint.Align.LEFT);
        }

        private void updateDisplaySettings() {
            if (!attachedToGame || !visible || destroyed || !surfaceReady || pacing == null) return;
            int mode = Settings.getDisplayMode(DoomWallpaperService.this);
            int resolution = Settings.getResolutionIndex(DoomWallpaperService.this);
            int fov = Settings.fieldOfView(width, height,
                    WallpaperScenes.FULL_SCREEN.equals(wallpaperSceneId), mode, resolution);
            ViewerDisplaySettings.update(this, isPreview() ? ViewerDisplaySettings.PICKER
                    : ViewerDisplaySettings.WALLPAPER, pacing.nativeCap, fov);
        }

        private void rememberWallpaperFps() {
            int measured = wallpaperFps.get();
            if (!isPreview() && measured >= 0) lastWallpaperFps = measured;
            wallpaperFps.reset();
        }

        /** Force an immediate repaint; used on screen-on so unlock is not black. */
        void repaintNow() {
            if (destroyed || !surfaceReady) return;
            rememberWallpaperFps();
            performanceOverlay.reset();
            applyEffectiveFps();
            handler.removeCallbacks(frameTick);
            handler.post(frameTick);
            drawNow();
        }

        /** True while this engine instance believes extraction is in flight. */
        private volatile boolean preparingFirstRun = false;
        private volatile boolean preparationFailed = false;
        private final GameDataPreparation.Listener preparationListener = result -> {
            preparingFirstRun = false;
            preparationFailed = !result.ok();
            if (!result.ok()) {
                DiagLog.e(TAG, "game-data preparation failed: " + result.message);
                drawNow();
                return;
            }
            attachVisibleViewer();
            drawNow();
        };

        /** Request shared data preparation before this preview can start the game. */
        private void prepareAndAttach() {
            if (!visible || destroyed || attachedToGame) return;
            preparingFirstRun = true;
            preparationFailed = false;
            GameDataPreparation.prepare(
                    DoomWallpaperService.this, preparationListener, true);
        }

        /** Run the existing visible-engine setup only after preparation succeeds. */
        private void attachVisibleViewer() {
            if (!visible || destroyed || attachedToGame) return;
            DoomGame.get().attach(this);
            attachedToGame = true;

            /*
             * Re-assert the render cap on every attach. The constructor runs
             * before DoomGame has a socket path, so the saved cap can only be
             * applied after this successful attachment.
             */
            applyEffectiveFps();
            ViewerDisplaySettings.reapply();
            watcher.start();
            feedLines.clear();
            feedLines.addAll(watcher.activeEvents(System.currentTimeMillis()));
            while (feedLines.size() > 4) feedLines.remove(0);
            resetPresentationBaseline();
            handler.removeCallbacks(frameTick);
            handler.post(frameTick);
        }

        private void detachFromGame() {
            if (!attachedToGame) return;
            attachedToGame = false;
            ViewerDisplaySettings.remove(this);
            DoomGame.get().detach(this);
        }

        /**
         * Draw a small telemetry strip over the gameplay: map, health, armour,
         * kills. Values come from the frame header the engine already exports.
         * Reads once per second rather than per frame to keep the cost trivial.
         */
        private void drawHud(Canvas canvas) {
            long now = System.currentTimeMillis();
            if (now - lastHudRead < 1000) {
                if (hudText != null) drawHudText(canvas);
                return;
            }
            lastHudRead = now;

            DoomGame.Telemetry t = DoomGame.get().readTelemetry();
            if (t == null) return;

            /*
             * The strip should read as a status panel, not as four numbers.
             *
             * Two things it used to get wrong. "HP 0" whenever the bot died is
             * indistinguishable from a broken frame, so health zero now says so
             * in words. And nothing indicated WHAT the bot was doing, which is
             * the whole difference between watching a game and watching a
             * screensaver — the bot's own search stage is exported for this.
             */
            StringBuilder sb = new StringBuilder();
            if (t.map != null && !t.map.isEmpty()) sb.append(t.map).append("  ");

            if (t.health <= 0) {
                sb.append("DOWN - respawning");
            } else {
                sb.append("HP ").append(t.health).append("  ");
                sb.append("AR ").append(t.armor).append("  ");
                sb.append("K ").append(t.kills);

                String intent = describeIntent(t);
                if (intent != null) sb.append("  ").append(intent);
            }

            hudText = sb.toString();
            hudHealthFraction = Math.max(0f, Math.min(1f, t.health / 100f));
            maybeResetTrail(t);
            lastAngle = t.angle;
            if (t.map != null && !t.map.isEmpty()) noteTrailPosition(t.posX, t.posY);
            hudDown = t.health <= 0;

            // Any change to the strip resets the fade, so a viewer looking at a
            // quiet screen still sees the numbers when something happens.
            if (!hudText.equals(lastHudTextForFade)) {
                lastHudTextForFade = hudText;
                hudFadeStartMs = System.currentTimeMillis();
            }
            drawHudText(canvas);
        }

        /**
         * Draw the HUD strip, reusing the measured layout when nothing changed.
         *
         * The text only changes once a second, but this runs on every presented
         * frame — up to 120 times a second if the user raises the slider. Text
         * measurement is one of the more expensive Canvas operations, so the
         * width and plate are cached against (text, canvas width) and only
         * recomputed when one of those changes.
         */
        /**
         * A short phrase for what the bot is trying to do.
         *
         * The search stage is the bot's own progression (normal exploration,
         * hunting a secret exit, hunting the normal exit, topping up at pit
         * items) and the target flag says whether it is in a fight. Neither was
         * exported before, which is why a viewer could not tell intent from a
         * fight scene.
         */
        /** Clear the trail on a level change, so the map is of THIS level. */
        private String lastTrailMap = "";
        private void maybeResetTrail(DoomGame.Telemetry t) {
            String m = t.map == null ? "" : t.map;
            if (!m.equals(lastTrailMap)) {
                lastTrailMap = m;
                trail.clear();
                trailMinX = trailMinY = Integer.MAX_VALUE;
                trailMaxX = trailMaxY = Integer.MIN_VALUE;
                lastTrailX = lastTrailY = Integer.MIN_VALUE;
            }
        }

        private String describeIntent(DoomGame.Telemetry t) {
            /*
             * A long search is worth naming. The bot wandering new ground without
             * progress never trips the engine's own 25-second stuck timer, so
             * without this the least watchable part of autonomous play looks the
             * same as ordinary exploration.
             */
            int searchSeconds = t.botSearchTics / 35;
            if (searchSeconds > 45 && t.botTargetPresent == 0) {
                return "searching " + searchSeconds + "s";
            }
            switch (t.botSearchStage) {
                case 1: return "seeking secret exit";
                case 2: return "heading for exit";
                case 3: return "collecting";
                default:
                    if (t.botTargetPresent != 0) {
                        // Name the stance in a fight: it is the bot's mood, and
                        // it moves by itself as the run goes well or badly.
                        String[] names = {"scavenging", "soldiering", "berserk"};
                        int s = Math.max(0, Math.min(2, t.botStance));
                        return "engaged (" + names[s] + ")";
                    }
                    return "exploring";
            }
        }

        private void drawHudText(Canvas canvas) {
            if (hudText == null) return;

            final int cw = canvas.getWidth();
            if (hudLayoutValid && cw == hudLayoutCanvasWidth && hudText.equals(hudLayoutText)) {
                // The layout is reusable but the fade still advances with time.
                long quiet = System.currentTimeMillis() - hudFadeStartMs;
                int alpha = 255;
                if (quiet > HUD_FADE_AFTER_MS) {
                    float f = Math.min(1f, (quiet - HUD_FADE_AFTER_MS) / (float) HUD_FADE_MS);
                    alpha = (int) (255 - f * 155);
                }
                hudBgPaint.setAlpha(hudDown ? Math.max(alpha, 200) : alpha);
                hudPaint.setAlpha(hudDown ? 255 : alpha);
                canvas.drawRect(hudPlate, hudBgPaint);

                float barY = hudPlate.bottom - hudPaint.getTextSize() * 0.42f;
                float barH = hudPaint.getTextSize() * 0.16f;
                float barMaxW = hudPlate.width() - hudLayoutPad * 2f;
                barPaint.setColor(hudDown ? 0xFFFF5252 : 0xFF66BB6A);
                canvas.drawRect(hudLayoutPad, barY,
                        hudLayoutPad + barMaxW * hudHealthFraction, barY + barH, barPaint);

                canvas.drawText(hudText, hudLayoutPad, hudPlate.height() * 0.60f, hudPaint);
                hudPaint.setAlpha(255);
                hudBgPaint.setAlpha(0x99);

                /*
                 * The map must be drawn on THIS path too.
                 *
                 * drawMiniMap was originally only on the slow path below, which
                 * runs when the text layout is invalidated — and the layout is
                 * cached almost always. So the map accumulated a trail and then
                 * was never drawn, which is exactly the kind of bug a screenshot
                 * finds and a code read does not.
                 */
                drawMiniMap(canvas, hudPlate.right + hudLayoutPad, hudPlate.top);
                return;
            }

            // Scale the strip with the surface so it stays legible on any
            // display size rather than being a fixed pixel size.
            float size = Math.max(28f, cw * 0.032f);
            hudPaint.setTextSize(size);
            float pad = size * 0.7f;
            float textWidth = hudPaint.measureText(hudText);
            hudPlate.set(0, 0, (int) (textWidth + pad * 2), (int) (size * 2.2f));

            hudLayoutValid = true;
            hudLayoutCanvasWidth = cw;
            hudLayoutText = hudText;
            hudLayoutPad = pad;

            /*
             * Quiet-period fade: after a few seconds with no change, the strip
             * recedes so the wallpaper is the game rather than a dashboard. Any
             * new event or health change resets it.
             */
            long quiet = System.currentTimeMillis() - hudFadeStartMs;
            int alpha = 255;
            if (quiet > HUD_FADE_AFTER_MS) {
                float f = Math.min(1f, (quiet - HUD_FADE_AFTER_MS) / (float) HUD_FADE_MS);
                alpha = (int) (255 - f * 155);   // floor at ~40% so it stays readable
            }
            hudBgPaint.setAlpha(hudDown ? Math.max(alpha, 200) : alpha);
            hudPaint.setAlpha(hudDown ? 255 : alpha);

            canvas.drawRect(hudPlate, hudBgPaint);

            float barY = hudPlate.bottom - size * 0.42f;
            float barH = size * 0.16f;
            float barMaxW = hudPlate.width() - pad * 2f;

            barPaint.setColor(hudDown ? 0xFFFF5252 : 0xFF66BB6A);
            canvas.drawRect(pad, barY, pad + barMaxW * hudHealthFraction, barY + barH, barPaint);

            canvas.drawText(hudText, pad, hudPlate.height() * 0.60f, hudPaint);

            drawMiniMap(canvas, hudPlate.right + pad, hudPlate.top);

            // Restore full alpha for every other painter that shares the field.
            hudPaint.setAlpha(255);
            hudBgPaint.setAlpha(0x99);
        }

        /**
         * A small trail map of where the bot has been in this level.
         *
         * Drawn from positions the frame already carries, so there is no second
         * render. It answers the question a viewer actually has when joining
         * mid-run — where is it, and how much has it covered — which four numbers
         * in a strip cannot.
         */
        private void drawMiniMap(Canvas canvas, float left, float top) {
            if (trail.size() < 2) return;

            final float size = Math.max(90f, canvas.getWidth() * 0.13f);
            if (left + size > canvas.getWidth()) return;   // no room beside the strip

            float w = Math.max(1f, trailMaxX - trailMinX);
            float h = Math.max(1f, trailMaxY - trailMinY);
            // Preserve aspect so the trail is not sheared into a different shape.
            float scale = Math.min(size / w, size / h);

            mapPlate.set((int) left, (int) top, (int) (left + size), (int) (top + size));
            mapBgPaint.setAlpha(0x66);
            canvas.drawRect(mapPlate, mapBgPaint);

            // The trail, oldest dimmest.
            float prevX = 0, prevY = 0;
            boolean first = true;
            int i = 0, n = trail.size();
            for (float[] p : trail) {
                float px = mapPlate.left + (p[0] - trailMinX) * scale;
                // Screen Y grows downward; world Y grows up.
                float py = mapPlate.bottom - (p[1] - trailMinY) * scale;
                if (!first) {
                    mapLinePaint.setAlpha(60 + (140 * i / Math.max(1, n)));
                    canvas.drawLine(prevX, prevY, px, py, mapLinePaint);
                }
                prevX = px; prevY = py; first = false; i++;
            }

            // The bot, as a heading arrow.
            float[] last = trail.peekLast();
            float bx = mapPlate.left + (last[0] - trailMinX) * scale;
            float by = mapPlate.bottom - (last[1] - trailMinY) * scale;
            float heading = (float) Math.toRadians(lastAngle / 65536.0 * 360.0);
            float len = size * 0.13f;
            mapLinePaint.setAlpha(255);
            mapLinePaint.setColor(0xFFFFD54F);
            canvas.drawLine(bx, by,
                    bx + (float) Math.cos(heading) * len,
                    by - (float) Math.sin(heading) * len, mapLinePaint);
            mapLinePaint.setColor(0xFF64B5F6);
        }

        /** Most recent heading, in the engine's angle units. */
        private volatile int lastAngle = 0;

        /** How long the strip stays fully opaque before it starts to recede. */
        private static final long HUD_FADE_AFTER_MS = 3000L;
        /** How long the fade takes once it starts. */
        private static final long HUD_FADE_MS = 1000L;

        // HUD layout cache. Invalidated by a changed string or a resized canvas,
        // which is exactly when the measurement would differ.
        /*
         * A coarse trail of the bot's world positions, for the mini-map.
         *
         * Sampled from the header the frame already carries, so the map costs a
         * little arithmetic and no engine rendering at all. That matters: the
         * engine's own automap drawer needs a full second view, which would
         * compete with the simulation on a single-threaded bridge.
         */
        private final java.util.ArrayDeque<float[]> trail = new java.util.ArrayDeque<>();
        private static final int TRAIL_MAX = 120;
        /** World bounds seen so far, so the map can scale to the level. */
        private int trailMinX = Integer.MAX_VALUE, trailMaxX = Integer.MIN_VALUE;
        private int trailMinY = Integer.MAX_VALUE, trailMaxY = Integer.MIN_VALUE;
        private int lastTrailX = Integer.MIN_VALUE, lastTrailY = Integer.MIN_VALUE;

        private void noteTrailPosition(int x, int y) {
            // Only record a point when the bot has actually moved, or a standing
            // bot fills the trail with duplicates.
            if (x == lastTrailX && y == lastTrailY) return;
            lastTrailX = x; lastTrailY = y;
            trail.addLast(new float[]{x, y});
            while (trail.size() > TRAIL_MAX) trail.removeFirst();
            trailMinX = Math.min(trailMinX, x); trailMaxX = Math.max(trailMaxX, x);
            trailMinY = Math.min(trailMinY, y); trailMaxY = Math.max(trailMaxY, y);
        }

        private float hudHealthFraction = 1f;
        private boolean hudDown = false;
        private long hudFadeStartMs = 0;
        private String lastHudTextForFade = "";

        private boolean hudLayoutValid = false;
        private int hudLayoutCanvasWidth = -1;
        private String hudLayoutText = "";
        private float hudLayoutPad = 0f;
    }
}
