package com.doomscape.wallpaper;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.SurfaceHolder;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Process-wide game singleton.
 *
 * Owns the native engine thread and the frame-file reader. Wallpaper Engines
 * attach and detach; the game keeps running while at least one is attached.
 * This matches the Android wallpaper model where preview and real wallpaper
 * are separate Engine instances.
 */
public final class DoomGame {
    private static final String TAG = "DoomScape";
    private static final DoomGame INSTANCE = new DoomGame();

    // Frame file layout and header offsets are GENERATED from src/bridge.h by
    // src/gen_offsets.c, so the two languages cannot drift. HeaderOffsets.java
    // is rewritten on every build; never edit it by hand.
    //
    // This replaced four hand-written copies of the offset table, only one of
    // which was guarded by the build-time ABI check. The generated version also
    // corrected a latent bug: the old OFF_GAMESTATE was 32, which is `audible`;
    // `gamestate` is at 36. Nothing read it yet, which is why it never showed.
    private static final int HEADER_SIZE = HeaderOffsets.HEADER_SIZE;
    private static final int MAX_W = HeaderOffsets.MAX_WIDTH;
    private static final int MAX_H = HeaderOffsets.MAX_HEIGHT;
    private static final int FILE_SIZE = HeaderOffsets.FILE_SIZE;
    private static final int MAGIC = HeaderOffsets.MAGIC_VALUE;

    private static final int OFF_MAGIC = HeaderOffsets.MAGIC;
    private static final int OFF_VERSION = HeaderOffsets.VERSION;
    private static final int OFF_SEQ = HeaderOffsets.SEQ;
    private static final int OFF_WIDTH = HeaderOffsets.WIDTH;
    private static final int OFF_HEIGHT = HeaderOffsets.HEIGHT;
    private static final int OFF_STRIDE = HeaderOffsets.STRIDE;
    private static final int OFF_BOT = HeaderOffsets.BOT;
    private static final int OFF_PAUSED = HeaderOffsets.PAUSED;
    private static final int OFF_GAMESTATE = HeaderOffsets.GAMESTATE;
    private static final int OFF_FRAME = HeaderOffsets.FRAME;
    private static final int OFF_TIC = HeaderOffsets.TIC;
    private static final int OFF_LEVELTIME = HeaderOffsets.LEVELTIME;
    private static final int OFF_HEALTH = HeaderOffsets.HEALTH;
    private static final int OFF_KILLS = HeaderOffsets.KILLS;
    private static final int OFF_ITEMS = HeaderOffsets.ITEMS;
    private static final int OFF_SECRETS = HeaderOffsets.SECRETS;
    private static final int OFF_MAP = HeaderOffsets.MAP;
    private static final int OFF_MAP_LEN = HeaderOffsets.MAP_LEN;
    private static final int OFF_PIXEL_ASPECT_NUM = HeaderOffsets.PIXEL_ASPECT_NUM;
    private static final int OFF_PIXEL_ASPECT_DEN = HeaderOffsets.PIXEL_ASPECT_DEN;
    private static final int OFF_ARMOR = HeaderOffsets.ARMOR;
    private static final int OFF_READY_WEAPON = HeaderOffsets.READY_WEAPON;
    private static final int OFF_DEATHS = HeaderOffsets.DEATHS;
    private static final int OFF_LEVELS_COMPLETED = HeaderOffsets.LEVELS_COMPLETED;

    // Added in v1.1.0. writerBeatMs is the liveness predicate: a reader compares
    // it against a freshly read monotonic clock in its OWN process, never as an
    // absolute across processes. epoch changes when the writer is replaced.
    private static final int OFF_WRITER_BEAT_MS = HeaderOffsets.WRITER_BEAT_MS;
    private static final int OFF_EPOCH = HeaderOffsets.EPOCH;
    private static final int OFF_SUSPENDED = HeaderOffsets.SUSPENDED;
    private static final int OFF_SAVE_GENERATION = HeaderOffsets.SAVE_GENERATION;
    private static final int OFF_BOT_SEARCH_STAGE = HeaderOffsets.BOT_SEARCH_STAGE;
    private static final int OFF_BOT_TARGET_PRESENT = HeaderOffsets.BOT_TARGET_PRESENT;
    private static final int OFF_BOT_THREAT_COUNT = HeaderOffsets.BOT_THREAT_COUNT;
    private static final int OFF_BOT_SEARCH_TICS = HeaderOffsets.BOT_SEARCH_TICS;
    private static final int OFF_BOT_STANCE = HeaderOffsets.BOT_STANCE;
    private static final int OFF_RESTARTS = HeaderOffsets.RESTARTS;
    private static final int OFF_REPLANS = HeaderOffsets.REPLANS;
    private static final int OFF_X = HeaderOffsets.X;
    private static final int OFF_Y = HeaderOffsets.Y;
    private static final int OFF_RENDER_ANGLE = HeaderOffsets.RENDER_ANGLE;
    private static final int OFF_WEAPONS_OWNED = HeaderOffsets.WEAPONS_OWNED;
    private static final int OFF_KEYS = HeaderOffsets.KEYS;
    private static final int OFF_DAMAGE_SOURCE = HeaderOffsets.DAMAGE_SOURCE;
    private static final int OFF_DAMAGE_SOURCE_LEN = HeaderOffsets.DAMAGE_SOURCE_LEN;

    /*
     * Per-phase cost attribution, published by the engine about once a second.
     *
     * These were already in the header and read by nothing. The headline
     * performance number in this project had no breakdown, so every optimisation
     * was a guess — and the presentation gap (engine ~29 fps, display showing
     * fewer) could not be attributed to the engine's tic loop, its renderer, or
     * the wallpaper's own copy-and-post. The engine's share is now readable.
     *
     * The units are microseconds per second of wall time, so the two are
     * directly comparable and neither depends on the sampling interval.
     */
    private static final int OFF_PROF_TIC_US = HeaderOffsets.PROF_TIC_US;
    private static final int OFF_PROF_RENDER_US = HeaderOffsets.PROF_RENDER_US;
    private static final int OFF_PROF_TICS = HeaderOffsets.PROF_TICS;
    private static final int OFF_PROF_FRAMES = HeaderOffsets.PROF_FRAMES;

    /** Header version this build understands. */
    private static final int EXPECTED_VERSION = HeaderOffsets.VERSION_VALUE;

    private final Object lock = new Object();
    /**
     * Attached viewers, by identity.
     *
     * A Set rather than a counter: see attach() for the double-detach that made
     * a counter wrong. Guarded by {@link #lock} for every access.
     */
    private final ViewerRegistry viewers = new ViewerRegistry();
    private volatile boolean engineStarted = false;
    /** WAD identity actually passed to the native engine in this process. */
    private volatile String activeWadId;
    private volatile String activeWadName;
    private volatile List<String> activeWadMaps = Collections.emptyList();
    private volatile String wadStartError;
    /** Prevents a concurrent attach/resume from waking the old engine mid-switch. */
    private volatile boolean wadSwitchInProgress;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean stopping = false;
    /** elapsedRealtime when the current start was requested, or 0 if none. */
    private volatile long startRequestedAtMs = 0;

    /**
     * elapsedRealtime when the app last asked the engine to resume, or 0.
     *
     * The watchdog needs this because a suspended engine publishes nothing, so
     * its own `suspended` flag freezes at whatever it was when it stopped
     * exporting. On resume the header is therefore stale in both directions —
     * an old beat AND an old "I am not suspended" — and the first liveness check
     * after resuming would read a deliberate pause as a failure. A v1.8.2
     * verification run produced exactly that:
     *
     *   WARN engine stalled: no writer beat for 121s (epoch 4, health 4)
     *   INFO engine recovered: writer beating again after 0s
     *
     * The engine had been paused by the app while the settings screen was open.
     */
    private volatile long lastResumeMs = 0;

    /** When the engine rate was last measured, or 0 if never. */
    private volatile long fpsMeasuredAtMs = 0;

    /** True while the app has the engine paused on purpose. See isAppSuspended. */
    private volatile boolean appSuspended = false;

    /**
     * Why the engine was last paused, in words.
     *
     * The log recorded "detach: count=0" and nothing about the decision behind
     * it, so a reader could not tell a hidden wallpaper from a screen-off from a
     * memory-pressure pause — three different situations with three different
     * expected durations. A debate over a field report spent real effort on
     * exactly this ambiguity.
     */
    private volatile String lastPauseReason = "never paused";

    private volatile LevelDispatch levelDispatch;
    private String continuedCheckpoint;

    private static final class LevelDispatch {
        final Settings.LevelRequest request;
        final long epoch;
        final String reply;
        final java.util.concurrent.atomic.AtomicBoolean finishing =
                new java.util.concurrent.atomic.AtomicBoolean();
        volatile boolean checkpointed;

        LevelDispatch(Settings.LevelRequest request, long epoch, String reply) {
            this.request = request;
            this.epoch = epoch;
            this.reply = reply;
        }
    }

    enum LevelStatus { QUEUED, ACCEPTED, LOADED, CHECKPOINTED, REFUSED, SUPERSEDED }

    private String socketPath;
    private RandomAccessFile frameFile;
    private FileChannel frameChannel;
    private volatile MappedByteBuffer frameBuffer;
    /** Last stable image published to readers. */
    private Bitmap frameBitmap;
    /** Reusable copy target; never visible until its sequence check passes. */
    private Bitmap stagingBitmap;
    /** Throttled ambient color from accepted, published game frames. */
    private final Object frameColorLock = new Object();
    private volatile int publishedFrameColor = Color.rgb(48, 64, 82);
    private long lastFrameColorSampleAtMs;
    private long lastSeq = -1;
    private long lastFrame = -1;
    private long diagLastMs = 0;
    private long diagLastFrame = 0;
    private volatile int engineFps = 0;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    // Reused source rect for crop-to-fill blits (avoids per-frame allocation).
    private final Rect srcRect = new Rect();

    /**
     * Serialises pause/resume dispatch, so commands reach the engine in the
     * order they were decided.
     *
     * Each of these used to spawn its own thread. Two rapid calls — a hide
     * followed by a show, or the reverse — then raced, and the engine could
     * finish in the state belonging to whichever thread the scheduler happened
     * to run last rather than the state the app last asked for. On a wallpaper
     * that is toggled as the user moves between apps, that is a wallpaper left
     * running behind another app, or paused while visible.
     *
     * Single-threaded and daemon: order is guaranteed, and the queue cannot keep
     * the process alive.
     */
    private final java.util.concurrent.ExecutorService engineControl =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "engine-control");
                t.setDaemon(true);
                return t;
            });

    enum GameSetting { RENDER_DETAIL, GAME_SPEED, BOT_GOAL, CAMPAIGN_START, DIFFICULTY, AUTO_SKILL }

    enum SettingStatus { WAITING, DEFERRED, ACCEPTED, CONFIRMED, FAILED }

    static final class SettingFeedback {
        final SettingStatus status;
        final String choice;
        final String reason;

        SettingFeedback(SettingStatus status, String choice, String reason) {
            this.status = status;
            this.choice = choice;
            this.reason = reason;
        }
    }

    private static final class SettingChange {
        final GameSetting setting;
        final String wadId;
        final String command;
        final int requestedValue;
        SettingFeedback feedback;
        boolean waitingForRelease;
        long confirmedEngineStart;

        SettingChange(GameSetting setting, String wadId, String command, String choice) {
            this(setting, wadId, command, choice, -1);
        }

        SettingChange(GameSetting setting, String wadId, String command, String choice,
                      int requestedValue) {
            this.setting = setting;
            this.wadId = wadId;
            this.command = command;
            this.requestedValue = requestedValue;
            feedback = new SettingFeedback(SettingStatus.WAITING, choice, null);
        }
    }

    private final Object settingsLock = new Object();
    private final Map<String, SettingChange> settingChanges = new HashMap<>();
    private int activeBotGoal = -1;
    private long activeBotGoalEngineStart;
    // Registered and notified on the main thread only.
    private final List<Runnable> settingListeners = new ArrayList<>();

    private DoomGame() {}

    /**
     * The engine state the app most recently decided on.
     *
     * A pause must interrupt startup and resume retries even when the control
     * queue is busy waiting for the first level.
     */
    private volatile boolean wantRunning = false;

    public static DoomGame get() { return INSTANCE; }

    /** Called by each Engine when it becomes visible. */
    public void attach(Object viewer) {
        synchronized (lock) {
            /*
             * Keyed on the viewer, not counted.
             *
             * attach() has one caller but detach() had two - visibility false
             * AND surface destroyed - so an Engine that both hid and was
             * destroyed decremented twice for one increment. The clamp stopped
             * the counter going negative but not the imbalance: the count could
             * reach zero while another viewer was still attached (pausing a
             * visible wallpaper) or never reach it (leaving one running behind
             * another app). Both are the release gate for v1.8.6.
             *
             * With a set, a repeat attach or detach from the same viewer is a
             * no-op by construction, and the count is the set's size rather than
             * something that has to be kept in step by hand.
             */
            boolean first = viewers.attach(viewer);
            boolean added = viewers.contains(viewer);
            int count = viewers.count();
            DiagLog.i(TAG, "attach: " + (added ? "registered" : "already registered")
                    + " viewer, count=" + count + " " + DiagResources.processSummary());
            if (!added || !first) {
                return; // already counted, or another viewer is running it
            }
            if (wadSwitchInProgress) return;
            if (!engineStarted) {
                startEngine();
            } else if (screenOn) {
                // Engine is already loaded but was paused when the last viewer
                // left. Resume it so the wallpaper animates again - unless the
                // screen is off, in which case it should stay idle.
                engineControl.execute(this::resumeEngine);
            }
        }
    }

    /**
     * Screen state, tracked separately from the engine refcount.
     *
     * A wallpaper can be nominally "visible" while the screen is off (a lock
     * screen keeps the surface attached), so visibility alone is not enough to
     * guarantee the engine is idle. This gate is independent of attach/detach
     * on purpose: folding it into the viewer count would let a screen-off pause
     * consume a viewer and skip the resume.
     */
    private volatile boolean screenOn = true;

    /** Called by the power receiver when the screen turns off. */
    public void onScreenOff() {
        synchronized (lock) {
            screenOn = false;
            DiagLog.i(TAG, "screen off -> pausing simulation");
            if (engineStarted) {
                pauseSimulation("screen off");
            }
        }
    }

    /** Called by the power receiver when the screen turns on or user present. */
    public void onScreenOn() {
        synchronized (lock) {
            screenOn = true;
            DiagLog.i(TAG, "screen on -> resuming if a viewer is attached");
            // Only resume if something is actually watching; otherwise the
            // engine stays paused until attach() asks for it.
            if (engineStarted && getViewerCount() > 0) {
                engineControl.execute(this::resumeEngine);
            }
        }
    }

    /** True when the screen is on. */
    public boolean isScreenOn() {
        return screenOn;
    }

    /** Called by each Engine when it becomes invisible or destroyed. */
    public void detach(Object viewer) {
        synchronized (lock) {
            boolean last = viewers.detach(viewer);
            boolean removed = !viewers.contains(viewer);
            int count = viewers.count();
            DiagLog.i(TAG, "detach: " + (removed ? "unregistered" : "not registered")
                    + " viewer, count=" + count + " " + DiagResources.processSummary());
            if (!removed) {
                return; // already gone; a second detach must not count twice
            }
            if (last && engineStarted) {
                // Pause rather than exit: keeps game state and makes resume
                // instant. The engine also checkpoints while paused.
                pauseSimulation("no viewer attached");
            }
        }
    }


    /**
     * Make {@code files/user} a directory Eternity will accept, migrating any
     * state a previous version left in {@code files/base}.
     *
     * Migration is deliberate rather than incidental: the engine has been
     * writing saves into the base directory on every install so far, so an
     * upgrade that simply started using the user path would silently discard
     * every existing checkpoint. Files are copied, never moved, and only when
     * the destination is absent — so a half-finished migration, or a genuine
     * save in the new location, is never overwritten.
     *
     * @return a one-line summary for the log
     */
    private static String ensureUserPath(File base, File user) {
        File doom = new File(user, "doom");
        File shots = new File(user, "shots");
        StringBuilder sb = new StringBuilder();
        if (!doom.isDirectory() && !doom.mkdirs()) sb.append("doom/:FAILED ");
        if (!shots.isDirectory() && !shots.mkdirs()) sb.append("shots/:FAILED ");

        int copied = 0;
        // system.cfg sits at the root; eternity.cfg and the .dsg saves live
        // under doom/, which is where the engine will now look for them.
        copied += migrate(new File(base, "system.cfg"), new File(user, "system.cfg"));
        copied += migrate(new File(base, "doom/eternity.cfg"), new File(doom, "eternity.cfg"));
        File baseDoom = new File(base, "doom");
        File[] saves = baseDoom.listFiles();
        if (saves != null) {
            for (File f : saves) {
                if (f.isFile() && (f.getName().endsWith(".dsg")
                        || f.getName().endsWith(".dsg.prev"))) {
                    copied += migrate(f, new File(doom, f.getName()));
                }
            }
        }
        sb.append("migrated=").append(copied);
        return sb.toString();
    }

    /** Copy src to dst when src exists and dst does not. Returns 1 when copied. */
    private static int migrate(File src, File dst) {
        if (!src.isFile() || dst.exists()) return 0;
        try (java.io.InputStream in = new java.io.FileInputStream(src);
             java.io.OutputStream out = new java.io.FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
            return 1;
        } catch (Exception e) {
            DiagLog.w(TAG, "could not migrate " + src.getName()
                    + " to the user path", e);
            return 0;
        }
    }

    /** Create an isolated user tree for an imported IWAD without legacy migration. */
    private static String ensureIsolatedWadUserPath(File user) {
        File doom = new File(user, "doom");
        File shots = new File(user, "shots");
        if (!doom.isDirectory() && !doom.mkdirs()) return "doom/:FAILED";
        if (!shots.isDirectory() && !shots.mkdirs()) return "shots/:FAILED";
        if (!doom.canWrite() || !shots.canWrite()) return "user tree is not writable";
        return "isolated user tree ready; migrated=0";
    }

    private void startEngine() {
        activeWadId = null;
        activeWadName = null;
        activeWadMaps = Collections.emptyList();
        wadStartError = null;
        final Context context = DoomEngine.getAppContext();
        final File files = context.getFilesDir();
        final File base = new File(files, "base");
        final File frame = new File(files, "doom_frame.bin");
        final File socket = new File(files, "doom_engine.sock");

        final WadLibrary.Selection selection;
        try {
            selection = WadLibrary.getSelected(context);
            if (selection == null) return;
            if (!selection.file.isFile() || !selection.file.canRead()) {
                throw new IOException("selected IWAD is missing or unreadable");
            }
        } catch (IOException e) {
            wadStartError = "Selected game data is unavailable: " + e.getMessage();
            DiagLog.e(TAG, wadStartError, e);
            return;
        }

        // Legacy Freedoom keeps its long-standing checkpoint path. Each
        // imported IWAD gets an engine-valid directory keyed by content
        // identity; no saves, config or bot cache are copied across.
        final File user = selection.legacyFreedoom
                ? new File(files, "user")
                : new File(new File(files, "iwad-users"), selection.id);

        base.mkdirs();
        final String userPathResult = selection.legacyFreedoom
                ? ensureUserPath(base, user) : ensureIsolatedWadUserPath(user);
        if (userPathResult.contains("FAILED") || userPathResult.contains("not writable")) {
            wadStartError = "Could not prepare the selected WAD save directory: "
                    + userPathResult;
            DiagLog.e(TAG, wadStartError);
            return;
        }
        socketPath = socket.getAbsolutePath();

        // Start the engine at the user's chosen internal resolution. The
        // engine's own default is 640x480; lower resolutions cut the per-pixel
        // cost of the software renderer several-fold.
        int resIndex = Settings.getResolutionIndex(context);
        int startW = Settings.resolutionWidth(resIndex);
        int startH = Settings.resolutionHeight(resIndex);

        // Start from a clean complaint history. The native side resets its own
        // counters at the same moment, so the two cannot disagree about which
        // run an error belonged to.
        EngineFaults.reset();
        DiagLog.i(TAG, "user path prepared for wad=" + selection.id + ": "
                + userPathResult);

        int startupSkill = Settings.getSkill(context);
        String campaign = Settings.getCampaignStart(context, selection.id, selection.maps);
        boolean ok = DoomEngine.nativeStartEngine(
                selection.file.getAbsolutePath(),
                base.getAbsolutePath(),
                user.getAbsolutePath(),
                frame.getAbsolutePath(),
                socket.getAbsolutePath(),
                startW, startH, startupSkill, campaign, Settings.getAutoSkill(context));
        DiagLog.i(TAG, "nativeStartEngine -> " + ok + " (" + startW + "x" + startH
                + ", skill=" + startupSkill + ", wad=" + selection.id + ")");
        if (ok) {
            activeWadId = selection.id;
            activeWadName = selection.displayName == null
                    ? selection.id : selection.displayName;
            List<String> supportedMaps = selection.maps == null
                    ? Collections.emptyList() : selection.maps;
            activeWadMaps = Collections.unmodifiableList(new ArrayList<>(supportedMaps));
            wadStartError = null;
        } else {
            String displayName = selection.displayName == null
                    ? selection.id : selection.displayName;
            wadStartError = "The engine did not start with " + displayName;
            activeWadId = null;
            activeWadName = null;
            activeWadMaps = Collections.emptyList();
        }
        engineStarted = ok;
        startRequestedAtMs = SystemClock.elapsedRealtime();
        stopping = false;
        if (ok) {
            // The bridge starts paused; tell it to run now that a viewer is
            // attached. Retry briefly because the socket appears as the
            // engine thread initialises.
            engineControl.execute(this::resumeEngine);
        }
    }

    public static final String WAD_SWITCH_SELECTED_FOR_NEXT_START = "SELECTED_FOR_NEXT_START";
    public static final String WAD_SWITCH_RESTARTING = "RESTARTING";
    public static final String WAD_SWITCH_ALREADY_ACTIVE = "ALREADY_ACTIVE";
    public static final String WAD_SWITCH_ERROR = "ERR";

    public interface WadSwitchCallback {
        void onResult(String status, String message);
    }

    private volatile boolean wadSwitchRestartAuthorized;

    /**
     * Select an IWAD. A live engine is paused and must ACK a checkpoint before
     * the preference changes; a definitely exited engine can switch without a
     * new save because its per-WAD files are already isolated. With no native
     * engine in this process, the selection applies to the next ordinary start.
     */
    public void requestWadSwitch(String targetId, WadSwitchCallback callback) {
        final Context context = DoomEngine.getAppContext();
        if (context == null || targetId == null || targetId.trim().isEmpty()) {
            postWadSwitchResult(callback, WAD_SWITCH_ERROR,
                    "The selected game is not available.");
            return;
        }
        synchronized (lock) {
            if (wadSwitchInProgress) {
                postWadSwitchResult(callback, WAD_SWITCH_ERROR,
                        "A game switch is already in progress.");
                return;
            }
            wadSwitchInProgress = true;
        }
        engineControl.execute(() -> performWadSwitch(context, targetId, callback));
    }

    private void performWadSwitch(Context context, String targetId,
                                  WadSwitchCallback callback) {
        final WadLibrary.Selection target;
        try {
            target = WadLibrary.resolve(context, targetId);
        } catch (Exception e) {
            finishWadSwitchError(callback, "The selected game could not be opened: "
                    + e.getMessage(), false);
            return;
        }
        if (target == null || target.file == null || !target.file.isFile()
                || !target.file.canRead()) {
            finishWadSwitchError(callback,
                    "The selected game file is missing or unreadable.", false);
            return;
        }

        final boolean started = engineStarted;
        final boolean nativeExited = DoomEngine.nativeEngineHasExited();
        if (!started && !nativeExited) {
            if (!selectWad(context, target.id)) {
                finishWadSwitchError(callback,
                        "Could not save the selected game choice.", false);
                return;
            }
            synchronized (lock) {
                wadSwitchInProgress = false;
                // A wallpaper preview can attach while Settings is changing the
                // choice. If it did, start the requested WAD now; otherwise the
                // next ordinary service bind will pick it up.
                if (viewers.count() > 0 && !engineStarted) startEngine();
            }
            postWadSwitchResult(callback, WAD_SWITCH_SELECTED_FOR_NEXT_START,
                    "Selected " + target.displayName + " for the next engine start.");
            return;
        }

        if (nativeExited) {
            // A definite native exit has no live world left to save. Imported
            // WADs have independent user trees, so selecting another one cannot
            // alter the exited campaign's checkpoint.
            if (!selectWad(context, target.id)) {
                finishWadSwitchError(callback,
                        "Could not save the selected game choice.", false);
                return;
            }
            wadSwitchRestartAuthorized = true;
            postWadSwitchResult(callback, WAD_SWITCH_RESTARTING,
                    "The previous engine has exited. Restarting with "
                            + target.displayName + "; its checkpoint files are preserved.");
            return;
        }

        if (target.id.equals(activeWadId)) {
            if (!selectWad(context, target.id)) {
                finishWadSwitchError(callback,
                        "Could not save the selected game choice.", false);
                return;
            }
            synchronized (lock) { wadSwitchInProgress = false; }
            applySavedGameSettings();
            postWadSwitchResult(callback, WAD_SWITCH_ALREADY_ACTIVE,
                    target.displayName + " is already running.");
            return;
        }

        final boolean resumeAfterFailure = wantRunning && !appSuspended && screenOn
                && getViewerCount() > 0;
        final long saveGenerationBeforePause = readSaveGeneration();
        String pauseReply = sendCommandRaw("pause 1\n", 5000);
        if (pauseReply == null || !pauseReply.startsWith("OK")) {
            finishWadSwitchError(callback,
                    "The current game did not confirm its pause; selection was not changed.",
                    resumeAfterFailure);
            return;
        }

        long saveGenerationAfterPause = readSaveGeneration();
        boolean pauseSavedCheckpoint = saveGenerationAdvanced(
                saveGenerationBeforePause, saveGenerationAfterPause);
        if (!pauseSavedCheckpoint) {
            // An already-paused engine does not save again on pause 1. The
            // native pause reply also does not report save failure, so require
            // an explicit save ACK unless the header proves the transition
            // save advanced its generation.
            String saveReply = sendCommandRaw("save\n", 15000);
            if (saveReply == null || !saveReply.startsWith("OK")) {
                finishWadSwitchError(callback,
                        saveReply == null
                                ? "The checkpoint write was not acknowledged; selection was not changed."
                                : "The current game could not save a checkpoint (" + saveReply
                                        + "); selection was not changed.",
                        resumeAfterFailure);
                return;
            }
        }

        if (!selectWad(context, target.id)) {
            finishWadSwitchError(callback,
                    "The checkpoint was saved, but the selected game choice could not be stored.",
                    resumeAfterFailure);
            return;
        }

        // The Activity owns the user-visible clean process restart. The
        // one-shot authorization is published only after pause, save, and
        // preference persistence all succeeded.
        wadSwitchRestartAuthorized = true;
        postWadSwitchResult(callback, WAD_SWITCH_RESTARTING,
                "Checkpoint saved. Restarting with " + target.displayName + ".");
    }

    private long readSaveGeneration() {
        if (!openFrameFile()) return -1;
        MappedByteBuffer buf = frameBuffer;
        if (buf == null) return -1;
        try {
            if (buf.getInt(OFF_MAGIC) != MAGIC || versionProblem(buf) != null) return -1;
            for (int attempt = 0; attempt < 4; attempt++) {
                int seq = buf.getInt(OFF_SEQ);
                if ((seq & 1) != 0) {
                    Thread.yield();
                    continue;
                }
                long generation = buf.getInt(OFF_SAVE_GENERATION) & 0xFFFFFFFFL;
                if (buf.getInt(OFF_SEQ) == seq) return generation;
            }
        } catch (Exception ignored) {
            // The save command ACK below remains the fallback proof.
        }
        return -1;
    }

    private static boolean saveGenerationAdvanced(long before, long after) {
        if (before < 0 || after < 0) return false;
        return ((after - before) & 0xFFFFFFFFL) != 0;
    }

    private boolean selectWad(Context context, String id) {
        try {
            return WadLibrary.select(context, id);
        } catch (Exception e) {
            DiagLog.w(TAG, "could not persist WAD selection " + id, e);
            return false;
        }
    }

    private void finishWadSwitchError(WadSwitchCallback callback, String message,
                                      boolean resumeAfterFailure) {
        synchronized (lock) { wadSwitchInProgress = false; }
        if (resumeAfterFailure && wantRunning && !appSuspended && screenOn
                && getViewerCount() > 0) {
            engineControl.execute(this::resumeEngine);
        } else {
            applySavedGameSettings();
        }
        postWadSwitchResult(callback, WAD_SWITCH_ERROR, message);
    }

    private void postWadSwitchResult(WadSwitchCallback callback, String status,
                                     String message) {
        if (callback == null) return;
        mainHandler.post(() -> callback.onResult(status, message));
    }

    /** Complete a WAD switch requested by MainActivity after its status message. */
    public void restartProcessForWadSwitch() {
        synchronized (lock) {
            if (!wadSwitchRestartAuthorized) {
                DiagLog.w(TAG, "ignored WAD restart without a saved-switch authorization");
                return;
            }
            wadSwitchRestartAuthorized = false;
        }
        DiagLog.i(TAG, "restarting process to load selected WAD");
        DiagLog.flush();
        Runtime.getRuntime().exit(0);
    }

    /** Send "pause 0" to the engine, retrying until the socket is ready. */
    private void resumeEngine() {
        synchronized (lock) {
            if (wadSwitchInProgress || !screenOn || viewers.count() == 0) return;
            wantRunning = true;
        }
        for (int attempts = 0; attempts < 40 && !stopping; ) {
            if (wadSwitchInProgress || DoomEngine.nativeEngineHasExited()) return;
            if (!wantRunning) {
                DiagLog.i(TAG, "resume abandoned: superseded by a pause ("
                        + lastPauseReason + ")");
                return;
            }
            // The bridge publishes one paused image before play. A cold map
            // can take longer than all 40 command retries. Wait for that image
            // without sending commands into a socket nobody is servicing yet.
            long age = SystemClock.elapsedRealtime() - startRequestedAtMs;
            boolean loading = age < EngineHealth.START_TIMEOUT_MS
                    + HealthRules.FIRST_FRAME_TIMEOUT_MS && peekFrameId() <= 0;
            if (!loading) attempts++;
            // A new world and a restored checkpoint both start suspended.
            // Confirm the saved goal and adaptive mode before the first bot tic.
            if (!loading && applyPendingLevelAction() && restoreBotSettings()
                    && wantRunning && !wadSwitchInProgress && sendCommand("pause 0\n")) {
                DiagLog.i(TAG, "engine resumed (was paused for: " + lastPauseReason + ")");
                lastResumeMs = SystemClock.elapsedRealtime();
                appSuspended = false;
                /*
                 * Drop the measurement window rather than carry it across the
                 * pause. A rate averaged over hidden time is not a rate for
                 * anything: it is why reports showed 0-8 fps for seconds after a
                 * resume while the engine was in fact rendering at 34.
                 */
                resetRateWindow();
                applySavedGameSettings();

                return;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                return;
            }
        }
        DiagLog.w(TAG, "could not resume engine");
    }

    /**
     * Resume after a pause the app forced on itself, if that is still correct.
     *
     * Used by the critical-memory-trim path, which pauses to release the frame
     * map and must not leave a visible wallpaper frozen afterwards. Checks both
     * conditions rather than assuming: if nothing is attached, or the screen is
     * off, the pause is the right state and the normal attach / screen-on paths
     * own the resume.
     */
    public void resumeAfterForcedPause() {
        if (engineStarted && screenOn && getViewerCount() > 0) {
            DiagLog.i(TAG, "resuming after a forced pause: viewers=" + getViewerCount());
            engineControl.execute(this::resumeEngine);
        } else {
            DiagLog.i(TAG, "staying paused after a forced pause: viewers=" + getViewerCount()
                    + " screenOn=" + screenOn + " started=" + engineStarted);
        }
    }

    private static String settingKey(GameSetting setting, String wadId) {
        return wadId == null ? setting.name() : setting.name() + "/" + wadId;
    }

    SettingFeedback getSettingFeedback(GameSetting setting, String wadId) {
        synchronized (settingsLock) {
            SettingChange change = settingChanges.get(settingKey(setting, wadId));
            return change == null ? null : change.feedback;
        }
    }

    void addSettingListener(Runnable listener) {
        settingListeners.add(listener);
    }

    void removeSettingListener(Runnable listener) {
        settingListeners.remove(listener);
    }

    private void notifySettingListeners() {
        mainHandler.post(() -> {
            for (Runnable listener : settingListeners) listener.run();
        });
    }

    private static String videoCommand(int resolution) {
        return "video " + Settings.resolutionWidth(resolution) + " "
                + Settings.resolutionHeight(resolution) + "\n";
    }

    void changeRenderDetail(int resolution) {
        queueSetting(renderDetailChange(resolution), () -> Settings.setResolutionIndex(
                DoomEngine.getAppContext(), resolution), 0);
    }

    private static SettingChange renderDetailChange(int resolution) {
        return new SettingChange(GameSetting.RENDER_DETAIL, null,
                videoCommand(resolution), Settings.resolutionLabel(resolution), resolution);
    }

    void changeGameSpeed(int speed, boolean dragging) {
        SettingChange change = gameSpeedChange(speed);
        change.waitingForRelease = dragging;
        queueSetting(change, () -> Settings.setBotSpeed(DoomEngine.getAppContext(), speed),
                120);
    }

    private static SettingChange gameSpeedChange(int speed) {
        return new SettingChange(GameSetting.GAME_SPEED, null,
                "bot-speed " + speed + "\n", speed + "%", speed);
    }

    void changeBotGoal(int goal) {
        if (!Settings.isBotGoal(goal)) return;
        queueSetting(botGoalChange(goal),
                () -> Settings.setBotGoal(DoomEngine.getAppContext(), goal), 0);
    }

    private static SettingChange botGoalChange(int goal) {
        return new SettingChange(GameSetting.BOT_GOAL, null,
                "bot-goal " + goal + "\n", Settings.BOT_GOAL_NAMES[goal], goal);
    }

    int getActiveBotGoal() {
        if (getActiveWadId() == null || wadSwitchInProgress) return -1;
        synchronized (settingsLock) {
            return activeBotGoalEngineStart == startRequestedAtMs ? activeBotGoal : -1;
        }
    }

    private int readEffectiveBotGoal() {
        String reply = sendCommandRaw("bot-goal\n");
        if (reply == null || !reply.startsWith("OK ")) return -1;
        try {
            int goal = Integer.parseInt(reply.substring(3));
            return Settings.isBotGoal(goal) ? goal : -1;
        } catch (NumberFormatException malformed) {
            return -1;
        }
    }

    void releaseGameSpeed() {
        SettingChange change;
        synchronized (settingsLock) {
            change = settingChanges.get(settingKey(GameSetting.GAME_SPEED, null));
            if (change == null || !change.waitingForRelease) return;
            change.waitingForRelease = false;
        }
        engineControl.execute(() -> sendSettingChange(change));
    }

    void changeCampaignStart(String wadId, String label, List<String> maps) {
        String saved = Settings.setCampaignStart(DoomEngine.getAppContext(), wadId, label, maps);
        if (saved != null) {
            queueSetting(campaignStartChange(wadId, saved), null, 0);
        } else {
            SettingChange failure = new SettingChange(GameSetting.CAMPAIGN_START, wadId,
                    null, label);
            failure.feedback = new SettingFeedback(SettingStatus.FAILED, label,
                    "The choice could not be saved.");
            queueSetting(failure, null, 0);
        }
    }

    private static SettingChange campaignStartChange(String wadId, String label) {
        return new SettingChange(GameSetting.CAMPAIGN_START, wadId,
                "campaign " + label + "\n", label);
    }

    void changeDifficulty(int skill) {
        queueSetting(difficultyChange(skill),
                () -> Settings.setSkill(DoomEngine.getAppContext(), skill), 0);
    }

    private static SettingChange difficultyChange(int skill) {
        return new SettingChange(GameSetting.DIFFICULTY, null,
                "skill " + skill + "\n", Settings.SKILL_NAMES[skill]);
    }

    void changeAutoSkill(boolean enabled) {
        queueSetting(autoSkillChange(enabled),
                () -> Settings.setAutoSkill(DoomEngine.getAppContext(), enabled), 0);
    }

    private static SettingChange autoSkillChange(boolean enabled) {
        return new SettingChange(GameSetting.AUTO_SKILL, null,
                enabled ? "auto-skill 1\n" : "auto-skill 0\n", enabled ? "On" : "Off");
    }

    private void queueSetting(SettingChange change, Runnable savePreference, long delayMs) {
        synchronized (settingsLock) {
            if (savePreference != null) savePreference.run();
            settingChanges.put(settingKey(change.setting, change.wadId), change);
        }
        notifySettingListeners();
        if (change.waitingForRelease || change.command == null) return;
        Runnable dispatch = () -> engineControl.execute(() -> sendSettingChange(change));
        if (delayMs == 0) dispatch.run();
        else mainHandler.postDelayed(dispatch, delayMs);
    }

    /** Runs on engineControl, in the same order as resume and WAD switches. */
    private void sendSettingChange(SettingChange change) {
        String key = settingKey(change.setting, change.wadId);
        long engineStart = startRequestedAtMs;
        synchronized (settingsLock) {
            if (change != settingChanges.get(key) || change.waitingForRelease
                    || change.command == null
                    || (engineStart != 0 && engineStart == change.confirmedEngineStart)) return;
        }
        String active = getActiveWadId();
        SettingStatus status;
        String reason = null;
        if (wadSwitchInProgress || active == null
                || (change.wadId != null && !change.wadId.equals(active))) {
            status = SettingStatus.DEFERRED;
        } else {
            // The bridge accepts settings while gameplay itself is suspended.
            String reply = sendCommandRaw(change.command);
            int goal = change.setting == GameSetting.BOT_GOAL ? readEffectiveBotGoal() : -1;
            if (change.setting == GameSetting.BOT_GOAL) {
                synchronized (settingsLock) {
                    activeBotGoal = goal;
                    activeBotGoalEngineStart = engineStart;
                }
            }
            if (goal >= 0 && goal == change.requestedValue) {
                status = SettingStatus.CONFIRMED;
            } else if ("OK".equals(reply)) {
                status = SettingStatus.CONFIRMED;
                if (change.setting == GameSetting.BOT_GOAL) {
                    reason = goal >= 0 ? "The engine reports " + Settings.BOT_GOAL_NAMES[goal] + "."
                            : "The engine did not confirm the effective goal.";
                    status = SettingStatus.ACCEPTED;
                }
                if (change.setting == GameSetting.RENDER_DETAIL || change.setting == GameSetting.GAME_SPEED) {
                    reason = verifyEffectiveSetting(change, sendCommandRaw("game-settings\n"));
                    if (reason != null) status = SettingStatus.ACCEPTED;
                }
            } else {
                status = SettingStatus.FAILED;
                reason = reply != null && reply.startsWith("ERR ")
                        ? "Engine rejected the choice (" + reply.substring(4) + ")."
                        : "No confirmation from the engine.";
            }
        }
        synchronized (settingsLock) {
            if (change != settingChanges.get(key)) return;
            if (status == SettingStatus.CONFIRMED) {
                change.confirmedEngineStart = engineStart;
            }
            change.feedback = new SettingFeedback(status, change.feedback.choice, reason);
        }
        notifySettingListeners();
    }

    private static String verifyEffectiveSetting(SettingChange change, String reply) {
        String unavailable = "The engine did not confirm the effective value.";
        if (reply == null) return unavailable;
        String[] values = reply.split(" ");
        if (values.length != 4 || !values[0].equals("OK")) return unavailable;
        try {
            if (change.setting == GameSetting.RENDER_DETAIL) {
                int width = Integer.parseInt(values[1]);
                int height = Integer.parseInt(values[2]);
                return width == Settings.resolutionWidth(change.requestedValue)
                        && height == Settings.resolutionHeight(change.requestedValue)
                        ? null : "The engine reports " + width + " × " + height + ".";
            }
            int speed = Integer.parseInt(values[3]);
            return speed == change.requestedValue ? null : "The engine reports " + speed + "%.";
        } catch (NumberFormatException malformed) {
            return unavailable;
        }
    }

    private boolean restoreBotSettings() {
        Context context = DoomEngine.getAppContext();
        return applySavedSetting(botGoalChange(Settings.getBotGoal(context)))
                && applySavedSetting(autoSkillChange(Settings.getAutoSkill(context)));
    }

    private void applySavedGameSettings() {
        Context context = DoomEngine.getAppContext();
        String wadId = getActiveWadId();
        if (wadId == null || wadSwitchInProgress) return;

        applySavedSetting(gameSpeedChange(Settings.getBotSpeed(context)));
        applySavedSetting(renderDetailChange(Settings.getResolutionIndex(context)));
        String campaign = Settings.getCampaignStart(context, wadId, activeWadMaps);
        if (campaign != null) applySavedSetting(campaignStartChange(wadId, campaign));

        applySavedSetting(difficultyChange(Settings.getSkill(context)));
    }

    private boolean applySavedSetting(SettingChange saved) {
        SettingChange change;
        synchronized (settingsLock) {
            String key = settingKey(saved.setting, saved.wadId);
            change = settingChanges.get(key);
            if (change == null) {
                change = saved;
                settingChanges.put(key, change);
            }
        }
        if (change.command != null) {
            sendSettingChange(change);
            synchronized (settingsLock) {
                return change == settingChanges.get(settingKey(change.setting, change.wadId))
                        && change.confirmedEngineStart != 0
                        && change.confirmedEngineStart == startRequestedAtMs;
            }
        }
        boolean ok = sendCommand(saved.command);
        if (!ok) DiagLog.w(TAG, "could not restore saved " + saved.setting);
        return ok;
    }

    /** Send a command on a background thread; safe to call from the UI. */
    public void sendCommandAsync(String cmd) {
        new Thread(() -> sendCommand(cmd)).start();
    }

    /** Queue the latest confirmed map action for this IWAD before native dispatch. */
    Settings.LevelRequest requestLevelAction(String wadId, List<String> maps,
                                             Settings.LevelAction action, String map, int skill) {
        Settings.LevelRequest request = Settings.setLevelRequest(
                DoomEngine.getAppContext(), wadId, maps, action, map, skill);
        if (request != null) engineControl.execute(() -> dispatchLevelAction(request, 4));
        return request;
    }

    private void dispatchLevelAction(Settings.LevelRequest request, int attemptsLeft) {
        if (!request.wadId.equals(getActiveWadId())) return;
        Settings.LevelRequest pending = Settings.getLevelRequest(DoomEngine.getAppContext(), request.wadId);
        if (pending == null || pending.id != request.id) return;
        if (!applyPendingLevelAction() && attemptsLeft > 1) {
            mainHandler.postDelayed(() -> engineControl.execute(() ->
                    dispatchLevelAction(request, attemptsLeft - 1)), 500);
        }
    }

    /** Apply only the active IWAD's newest durable request. Runs on engineControl. */
    private boolean applyPendingLevelAction() {
        String wadId = getActiveWadId();
        if (wadId == null || wadSwitchInProgress) return true;
        Context context = DoomEngine.getAppContext();
        Settings.LevelRequest request = Settings.getLevelRequest(context, wadId);
        if (request == null) return true;

        Telemetry current = readCurrentTelemetry();
        if (current == null) return false;
        LevelDispatch previous = levelDispatch;
        if (isDispatchFor(previous, request, current.epoch)) return true;

        if (current.savedLevelRequestId == request.id) {
            LevelDispatch restored = new LevelDispatch(request, current.epoch, "OK");
            levelDispatch = restored;
            confirmSavedLevelAction(current);
            return true;
        }

        String reply = sendCommandRaw("level " + request.id + " " + current.epoch + " "
                + request.skill + " " + request.action.command + " " + request.map + "\n");
        if (reply == null || reply.equals("ERR engine epoch changed")) return false;
        if (!reply.equals("OK") && !reply.startsWith("ERR ")) return false;

        levelDispatch = new LevelDispatch(request, current.epoch, reply);
        if (reply.startsWith("ERR ")) {
            Settings.clearLevelRequest(context, request);
            DiagLog.w(TAG, "level action refused request=" + request.id + ": " + reply);
        } else {
            DiagLog.i(TAG, "level action accepted request=" + request.id + " epoch="
                    + current.epoch + " wad=" + wadId + " map=" + request.map
                    + " skill=" + request.skill);
        }
        return true;
    }

    private static boolean isDispatchFor(LevelDispatch dispatch, Settings.LevelRequest request,
                                         long epoch) {
        return dispatch != null && dispatch.epoch == epoch
                && dispatch.request.id == request.id && dispatch.request.wadId.equals(request.wadId);
    }

    LevelStatus getLevelStatus(Settings.LevelRequest request) {
        Settings.LevelRequest pending = Settings.getLevelRequest(
                DoomEngine.getAppContext(), request.wadId);
        if (pending != null && pending.id != request.id) return LevelStatus.SUPERSEDED;
        LevelDispatch dispatch = levelDispatch;
        if (dispatch == null || !dispatch.request.wadId.equals(request.wadId)) {
            return LevelStatus.QUEUED;
        }
        if (dispatch.request.id != request.id) {
            return dispatch.request.id > request.id ? LevelStatus.SUPERSEDED : LevelStatus.QUEUED;
        }

        if (!"OK".equals(dispatch.reply)) return LevelStatus.REFUSED;
        if (request.wadId.equals(getActiveWadId())) {
            Telemetry now = readCurrentTelemetry();
            if (now != null && now.epoch == dispatch.epoch) {
                if (now.appliedLevelRequestId == request.id && request.map.equals(now.map)
                        && now.skill == request.skill && now.hasLevel()) return LevelStatus.LOADED;
                if (now.savedLevelRequestId == request.id) return LevelStatus.CHECKPOINTED;
            }
            if (!dispatch.checkpointed) return LevelStatus.ACCEPTED;
        }
        return dispatch.checkpointed ? LevelStatus.CHECKPOINTED : LevelStatus.QUEUED;
    }

    String getLevelRefusal(Settings.LevelRequest request) {
        LevelDispatch dispatch = levelDispatch;
        return dispatch != null && dispatch.request.id == request.id
                && dispatch.reply.startsWith("ERR ") ? dispatch.reply.substring(4) : null;
    }

    /** Retire only the durable request named by the current engine's saved checkpoint. */
    private void confirmSavedLevelAction(Telemetry t) {
        LevelDispatch dispatch = levelDispatch;
        if (dispatch == null || dispatch.epoch != t.epoch || !t.currentProcess()
                || dispatch.request.id != t.savedLevelRequestId
                || !dispatch.request.wadId.equals(getActiveWadId())
                || dispatch.checkpointed || !dispatch.finishing.compareAndSet(false, true)) return;

        engineControl.execute(() -> {
            try {
                if (levelDispatch == dispatch && dispatch.request.wadId.equals(getActiveWadId())) {
                    dispatch.checkpointed = true;
                    boolean removed = Settings.clearLevelRequest(DoomEngine.getAppContext(), dispatch.request);
                    DiagLog.i(TAG, "level action checkpointed request=" + dispatch.request.id
                            + " epoch=" + dispatch.epoch + " wad=" + dispatch.request.wadId
                            + " queueCleared=" + removed);
                }
            } finally {
                dispatch.finishing.set(false);
            }
        });
    }

    /** A header from a previous app process cannot supply level-action proof. */
    Telemetry readCurrentTelemetry() {
        if (getActiveWadId() == null) return null;
        Telemetry current = readTelemetry();
        return current != null && current.currentProcess() && current.epoch > 0 ? current : null;
    }

    boolean hasCheckpointDifficultyChoice(Telemetry t, int selected) {
        String wadId = getActiveWadId();
        return wadId != null && t != null && t.hasLevel() && t.checkpointSource != 0
                && t.skill >= 0 && t.skill < Settings.SKILL_NAMES.length && t.skill != selected
                && Settings.getLevelRequest(DoomEngine.getAppContext(), wadId) == null
                && !checkpointChoiceKey(t, selected).equals(continuedCheckpoint);
    }

    void continueCheckpoint(Telemetry t, int selected) {
        continuedCheckpoint = checkpointChoiceKey(t, selected);
    }

    private static String checkpointChoiceKey(Telemetry t, int selected) {
        return t.epoch + "/" + t.map + "/" + t.skill + "/" + selected;
    }

    /** Pause the engine so it stops simulating while nothing is visible.
     *  Runs off the caller's thread: Engine callbacks must never block. */
    public void pauseSimulation() { pauseSimulation("unspecified"); }

    /**
     * Pause the engine, and record both the reason and whether it acknowledged.
     *
     * The old version discarded sendCommand()'s result, so a pause that never
     * reached the engine was silent: the wallpaper would keep simulating behind
     * another app and nothing in the log would say so.
     */
    public void pauseSimulation(String reason) {
        appSuspended = true;
        wantRunning = false;
        lastPauseReason = reason;
        DiagLog.i(TAG, "pause requested: " + reason
                + " viewers=" + getViewerCount() + " screenOn=" + screenOn);
        engineControl.execute(() -> {
            if (!sendCommand("pause 1\n")) {
                DiagLog.w(TAG, "pause NOT acknowledged by the engine: " + reason
                        + " (it may still be simulating)");
            }
        });
    }

    /** Why the engine was last paused. See lastPauseReason. */
    public String getLastPauseReason() { return lastPauseReason; }

    /** How many wallpaper viewers are attached (0 = nothing is showing it). */
    public int getViewerCount() { synchronized (lock) { return viewers.count(); } }

    /**
     * True while the app itself has the engine paused.
     *
     * The watchdog asks this before calling a stale beat a failure. A suspended
     * engine publishes nothing, so its header freezes — including the
     * `suspended` flag — which means the engine cannot be asked whether it is
     * paused on purpose. The app knows, because it is the one that paused it.
     *
     * The resume grace in the watchdog is the other half: this flag covers the
     * window between attaching and the resume completing, and the grace covers
     * the window after it.
     */
    public boolean isAppSuspended() { return appSuspended; }

    /**
     * Send a command to the engine over its socket. Public so the settings
     * screen can drive engine-side controls (bot speed, checkpoint, map).
     * Runs on the calling thread; callers should not use the UI thread.
     *
     * @return true when the engine answered "OK". An "ERR" reply is also an
     *         answer, so use {@link #sendCommandRaw} when that distinction
     *         matters (a save with no live level legitimately replies ERR).
     */
    public boolean sendCommand(String cmd) {
        String reply = sendCommandRaw(cmd);
        return reply != null && reply.startsWith("OK");
    }

    /**
     * Send a command and return the engine's verbatim reply, or null when the
     * socket is unavailable. Any non-null reply means the engine was reached.
     */
    public String sendCommandRaw(String cmd) {
        return sendCommandRaw(cmd, 500);
    }

    private String sendCommandRaw(String cmd, int timeoutMs) {
        if (socketPath == null) return null;
        LocalSocket sock = null;
        try {
            sock = new LocalSocket();
            sock.connect(new LocalSocketAddress(socketPath,
                    LocalSocketAddress.Namespace.FILESYSTEM));
            sock.setSoTimeout(Math.max(1, timeoutMs));
            sock.getOutputStream().write(cmd.getBytes(StandardCharsets.UTF_8));
            sock.getOutputStream().flush();

            // The engine replies "OK\n" per accepted command. Waiting for it
            // proves the engine (not just the socket) is ready.
            byte[] buf = new byte[64];
            int n = sock.getInputStream().read(buf);
            if (n <= 0) return null;
            return new String(buf, 0, n, StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return null;
        } finally {
            if (sock != null) {
                try { sock.close(); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * Send a command and return its full reply, for replies larger than a status
     * word. The fixed 64-byte read in sendCommandRaw truncates a list, so this
     * reads until the engine closes or the buffer is full.
     *
     * @return the reply, or null when the engine is unreachable.
     */
    public String sendCommandLong(String cmd, int maxBytes) {
        if (socketPath == null) return null;
        LocalSocket sock = null;
        try {
            sock = new LocalSocket();
            sock.connect(new LocalSocketAddress(socketPath,
                    LocalSocketAddress.Namespace.FILESYSTEM));
            sock.setSoTimeout(1000);
            sock.getOutputStream().write(cmd.getBytes(StandardCharsets.UTF_8));
            sock.getOutputStream().flush();

            byte[] buf = new byte[Math.max(64, maxBytes)];
            int total = 0;
            while (total < buf.length) {
                int n = sock.getInputStream().read(buf, total, buf.length - total);
                if (n <= 0) break;
                total += n;
                // The engine terminates every reply with a newline.
                if (buf[total - 1] == '\n') break;
            }
            return total > 0 ? new String(buf, 0, total, StandardCharsets.UTF_8).trim() : null;
        } catch (Exception e) {
            return null;
        } finally {
            if (sock != null) {
                try { sock.close(); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * Ask the engine which maps the loaded WAD actually contains.
     *
     * @return the labels, or an empty list when the engine is unreachable or the
     *         WAD has no recognisable levels.
     */
    public java.util.List<String> queryMaps() {
        java.util.List<String> out = new java.util.ArrayList<>();
        String reply = sendCommandLong("maps\n", 2048);
        if (reply == null || !reply.startsWith("OK maps")) return out;
        for (String label : reply.substring("OK maps".length()).trim().split("\\s+")) {
            if (!label.isEmpty()) out.add(label);
        }
        return out;
    }

    /**
     * Ask the engine to checkpoint now. Runs off the caller's thread because
     * Engine/Service callbacks must never block.
     *
     * A null return means the engine was not reachable; an ERR reply means it
     * was reached but had nothing to save (title screen), which is normal.
     */
    public void requestCheckpoint() {
        new Thread(() -> {
            String reply = sendCommandRaw("save\n");
            DiagLog.i(TAG, "checkpoint: " + (reply == null ? "engine not reachable" : reply));
        }, "doom-checkpoint").start();
    }

    /**
     * Drop the frame mapping and both decoded bitmaps under memory pressure.
     * They are caches: the engine still owns the file on disk and the next
     * draw() re-maps and re-reads it. Order matters - pause first so the
     * engine is not writing into the map while it goes away.
     */
    public void releaseFrameMemory() {
        synchronized (lock) {
            Bitmap published = frameBitmap;
            Bitmap staging = stagingBitmap;
            frameBitmap = null;
            stagingBitmap = null;
            if (published != null && !published.isRecycled()) published.recycle();
            if (staging != null && staging != published && !staging.isRecycled()) {
                staging.recycle();
            }
            bitmapStride = 0;
            hadPrevious = false;
            closeFrameFile();           // drops the MappedByteBuffer reference
            DiagLog.i(TAG, "releaseFrameMemory: frame map and bitmap dropped");
        }
    }

    private void stopEngine() {
        if (!engineStarted) return;
        DiagLog.i(TAG, "stopping engine");
        DoomEngine.nativeStopEngine();
        engineStarted = false;
        stopping = true;
        closeFrameFile();
    }

    // A game switch or update can leave the previous process's frame on disk.
    // Keep the mapping so DD_Init can refresh it, but do not display or judge
    // that old writer while this process is starting its own engine.
    private boolean currentWriter(MappedByteBuffer buffer) {
        return !engineStarted || buffer.getInt(HeaderOffsets.PID) == android.os.Process.myPid();
    }

    // The renderer and the resume task may see the first file together.
    // Serialize ownership of the file and channel, including failed opens.
    private synchronized boolean openFrameFile() {
        MappedByteBuffer existing = frameBuffer;
        if (existing != null) return currentWriter(existing);
        File f = new File(DoomEngine.getAppContext().getFilesDir(), "doom_frame.bin");
        if (!f.exists()) return false;
        try {
            frameFile = new RandomAccessFile(f, "r");
            frameChannel = frameFile.getChannel();
            MappedByteBuffer mapped = frameChannel.map(FileChannel.MapMode.READ_ONLY, 0, FILE_SIZE);
            mapped.order(ByteOrder.LITTLE_ENDIAN);
            frameBuffer = mapped;
            return currentWriter(mapped);
        } catch (IOException e) {
            DiagLog.w(TAG, "openFrameFile failed", e);
            closeFrameFile();
            return false;
        }
    }

    private synchronized void closeFrameFile() {
        try {
            if (frameChannel != null) frameChannel.close();
        } catch (IOException ignored) {}
        try {
            if (frameFile != null) frameFile.close();
        } catch (IOException ignored) {}
        frameChannel = null;
        frameFile = null;
        frameBuffer = null;
        lastSeq = -1;
        lastFrame = -1;
    }

    private volatile boolean hadPrevious = false;
    private int bitmapStride = 0;
    // Horizontal correction factor for a non-square pixel aspect (1.0 normally).
    private volatile float aspectCorrection = 1f;
    private ByteBuffer rowScratch;
    // Why the last draw was refused. Read by the settings screen so a hidden
    // failure is visible instead of only appearing in logcat. Written from the
    // drawing thread, read from the UI thread; both are volatile so the read
    // cannot see a torn or stale pair.
    private volatile String lastFrameError;
    private volatile long lastFrameErrorAt;
    private String lastEarlyReason;
    private long lastEarlyLog;

    /** Log the first occurrence of each early-return reason, rate limited. */
    private void noteEarlyReturn(String reason) {
        lastFrameError = reason;
        lastFrameErrorAt = SystemClock.elapsedRealtime();
        long now = lastFrameErrorAt;
        if (!reason.equals(lastEarlyReason) || now - lastEarlyLog > 5000) {
            DiagLog.w(TAG, "draw deferred: " + reason);
            lastEarlyReason = reason;
            lastEarlyLog = now;
        }
    }

    /**
     * Blit the current frame into the canvas. Returns false if no frame is
     * available yet (caller should draw a placeholder).
     */
    /**
     * Draws the cached frame into {@code dst}, scaling to fill and cropping
     * the overflow so the aspect ratio is preserved (crop-to-fill).
     *
     * The engine renders 4:3 only, so a portrait wallpaper surface cannot be
     * filled by stretching - that would squash the image. Instead we scale the
     * frame to cover the destination and crop the sides. Falls back to a plain
     * stretch when the bitmap is not usable yet.
     */
    /** Blit, recording how long it took when a stage array is supplied. */
    private void blitTimed(Canvas canvas, Rect dst, long[] stageMs) {
        if (stageMs == null || stageMs.length <= FrameTrace.STAGE_BLIT) {
            blit(canvas, dst);
            return;
        }
        long t0 = SystemClock.elapsedRealtime();
        blit(canvas, dst);
        stageMs[FrameTrace.STAGE_BLIT] = SystemClock.elapsedRealtime() - t0;
    }

    private void blit(Canvas canvas, Rect dst) {
        Bitmap bmp = frameBitmap;
        if (bmp == null || bmp.isRecycled()) {
            return;
        }
        int bw = bmp.getWidth();
        int bh = bmp.getHeight();
        if (bw <= 0 || bh <= 0) {
            return;
        }
        int dw = dst.width();
        int dh = dst.height();
        if (dw <= 0 || dh <= 0) {
            return;
        }

        // Honour the engine's pixel aspect ratio. Legacy modes such as 320x200
        // are reported as 5:6, meaning each source pixel is slightly narrower
        // than it is tall and the image must be scaled horizontally to look
        // correct. Without this, low-resolution mode renders squashed.
        final float aspect = aspectCorrection;
        // Effective source dimensions after aspect correction.
        final float effW = bw * aspect;
        final float effH = bh;
        if (effW <= 0 || effH <= 0) {
            return;
        }

        // Scale so the corrected frame covers the destination, then crop.
        float scale = Math.max(dw / effW, dh / effH);
        int srcW = Math.min(bw, Math.round(dw / (scale * aspect)));
        int srcH = Math.min(bh, Math.round(dh / scale));
        if (srcW <= 0 || srcH <= 0) {
            canvas.drawBitmap(bmp, null, dst, paint);
            return;
        }
        int srcLeft = (bw - srcW) / 2;
        int srcTop = (bh - srcH) / 2;
        srcRect.set(srcLeft, srcTop, srcLeft + srcW, srcTop + srcH);
        canvas.drawBitmap(bmp, srcRect, dst, paint);
    }

    public boolean draw(Canvas canvas, Rect dst) {
        return drawOutcome(canvas, dst) == DrawOutcome.FRESH;
    }

    /**
     * What one draw call actually achieved.
     *
     * A boolean could not tell "a new image was copied and blitted" from "the
     * same image was blitted again from the cache", and the caller needs the
     * difference: the first is a frame the engine produced and the wallpaper
     * showed, the second is the wallpaper re-presenting something the engine had
     * already produced. Counting them together is how a presentation rate comes
     * out higher than the engine's own frame rate.
     */
    public enum DrawOutcome {
        /** New pixels were copied from the header and blitted. */
        FRESH,
        /** The cached bitmap was blitted: no new export, or the copy was torn. */
        REPEATED,
        /** Nothing was drawn. The reason is in {@link #getLastFrameError()}. */
        FAILED
    }

    /**
     * Blit the current frame into the canvas, and say what it did.
     *
     * Returns {@link DrawOutcome#FRESH} only when a new export was copied AND the
     * post-copy sequence check passed. A torn copy keeps the previous good image
     * and reports REPEATED, so a caller counting frames cannot count a frame the
     * engine never finished writing.
     */
    public DrawOutcome drawOutcome(Canvas canvas, Rect dst) {
        return drawOutcome(canvas, dst, null);
    }

    /**
     * Draw, reporting how long the copy and the blit each took.
     *
     * The two are the wallpaper's own cost and they have different fixes. The
     * copy moves the engine's pixels out of the mapping into a Bitmap — that is
     * the transfer item 94's Surface path exists to remove. The blit scales and
     * crops that Bitmap onto the Canvas, which no ownership change can avoid
     * while the engine renders at a different size from the display.
     *
     * @param stageMs filled at STAGE_COPY and STAGE_BLIT when non-null
     */
    public DrawOutcome drawOutcome(Canvas canvas, Rect dst, long[] stageMs) {
        if (!openFrameFile()) {
            noteEarlyReturn("no frame file");
            return DrawOutcome.FAILED;
        }
        MappedByteBuffer buf = frameBuffer;
        if (buf == null) {
            noteEarlyReturn("no mapping");
            return DrawOutcome.FAILED;
        }

        try {
            int magic = buf.getInt(OFF_MAGIC);
            if (magic != MAGIC) {
                noteEarlyReturn("bad magic 0x" + Integer.toHexString(magic));
                return DrawOutcome.FAILED;
            }
            String verr = versionProblem(buf);
            if (verr != null) {
                noteEarlyReturn(verr);
                return DrawOutcome.FAILED;
            }

            // Seqlock read: wait for a stable even sequence number. The
            // engine writes continuously while animating, so a single sample
            // can easily land mid-write; retry briefly rather than giving up.
            long seq = 0;
            boolean stable = false;
            for (int attempt = 0; attempt < 8; attempt++) {
                seq = buf.getInt(OFF_SEQ) & 0xFFFFFFFFL;
                if ((seq & 1) == 0 && seq == (buf.getInt(OFF_SEQ) & 0xFFFFFFFFL)) {
                    stable = true;
                    break;
                }
                Thread.yield();
            }
            if (!stable) {
                // Fall back to the last good bitmap; the writer never idles.
                if (hasPublishedFrame()) {
                    blit(canvas, dst);
                    return DrawOutcome.REPEATED;
                }
                noteEarlyReturn("seqlock never settled");
                return DrawOutcome.FAILED;
            }

            long frame = buf.getLong(OFF_FRAME);
            if (frame == lastFrame) {
                // Same image; redraw from the cached bitmap.
                if (hasPublishedFrame()) {
                    blit(canvas, dst);
                    return DrawOutcome.REPEATED;
                }
                return DrawOutcome.FAILED;
            }

            int w = buf.getInt(OFF_WIDTH);
            int h = buf.getInt(OFF_HEIGHT);
            int stride = buf.getInt(OFF_STRIDE);
            // DD_Init has published the header but no pixels yet.
            if (frame == 0 && w == 0 && h == 0 && stride == 0) return DrawOutcome.FAILED;
            int pan = buf.getInt(OFF_PIXEL_ASPECT_NUM);
            int pad = buf.getInt(OFF_PIXEL_ASPECT_DEN);
            if (w <= 0 || h <= 0 || w > MAX_W || h > MAX_H || stride != w * 4) {
                noteEarlyReturn("bad geometry " + w + "x" + h + " stride=" + stride);
                return DrawOutcome.FAILED;
            }

            Bitmap copyTarget = stagingBitmap;
            if (copyTarget == null || copyTarget.isRecycled()
                    || copyTarget.getWidth() != w || copyTarget.getHeight() != h) {
                copyTarget = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                stagingBitmap = copyTarget;
            }
            // Bitmap row stride can exceed width*4; copy row by row using the
            // copy target's own stride so both stay correct.
            bitmapStride = copyTarget.getRowBytes();

            // The engine already writes ARGB8888, which is exactly what
            // ARGB_8888 expects in memory. Copy straight across - no per-pixel
            // Java loop, no intermediate arrays, no per-frame allocation.
            final int base = HEADER_SIZE;
            final long copyStartMs = SystemClock.elapsedRealtime();
            if (bitmapStride == stride) {
                buf.limit(base + stride * h);
                buf.position(base);
                copyTarget.copyPixelsFromBuffer(buf);
                buf.limit(buf.capacity());
            } else {
                // Rare: bitmap stride differs. Copy each row into a reusable
                // buffer sized to one row.
                if (rowScratch == null || rowScratch.capacity() < stride) {
                    rowScratch = ByteBuffer.allocateDirect(stride);
                }
                for (int y = 0; y < h; y++) {
                    rowScratch.clear();
                    buf.limit(base + y * stride + stride);
                    buf.position(base + y * stride);
                    rowScratch.put(buf);
                    rowScratch.flip();
                    copyTarget.copyPixelsFromBuffer(rowScratch);
                }
                buf.limit(buf.capacity());
            }
            if (stageMs != null && stageMs.length > FrameTrace.STAGE_COPY) {
                stageMs[FrameTrace.STAGE_COPY] =
                        SystemClock.elapsedRealtime() - copyStartMs;
            }

            long seq2 = buf.getInt(OFF_SEQ) & 0xFFFFFFFFL;
            if (seq2 != seq) {
                // The writer advanced while we copied. The frame may be torn;
                // discard only the staging copy, keep the published image, and
                // try again next tick.
                if (hasPublishedFrame()) {
                    blit(canvas, dst);
                    return DrawOutcome.REPEATED;
                }
                noteEarlyReturn("torn frame");
                return DrawOutcome.FAILED;
            }

            // Publish only after the second seqlock read proves the pixels were
            // copied from one complete writer sequence. Swap buffers so the
            // prior published image becomes the next reusable copy target.
            Bitmap previous = frameBitmap;
            frameBitmap = copyTarget;
            stagingBitmap = previous;

            // Publish the aspect ratio from the same writer sequence as the pixels.
            aspectCorrection = Telemetry.pixelWidthScale(pan, pad);

            if (lastFrame < 0) {
                DiagLog.i(TAG, "first frame: " + w + "x" + h + " seq=" + seq
                        + " aspect=" + pan + ":" + pad);
            }
            lastSeq = seq;
            lastFrame = frame;
            hadPrevious = true;
            // Rate diagnostic: how fast is the engine actually producing frames?
            long now = SystemClock.uptimeMillis();
            if (now - diagLastMs >= 5000) {
                long dt = now - diagLastMs;
                long df = frame - diagLastFrame;
                if (diagLastMs > 0 && dt > 0) {
                    /*
                     * frame ids belong to one writer, so a replaced engine
                     * restarts them at zero and this interval's delta is
                     * negative. EngineClock.ratePerSecond reports that as 0
                     * (unknown) instead of the "-23 fps" a v1.8.0 field report
                     * recorded — a wrong number stated as fact is worse than a
                     * missing one.
                     */
                    engineFps = EngineClock.ratePerSecond(df, dt);
                    fpsMeasuredAtMs = SystemClock.elapsedRealtime();
                    DiagLog.d(TAG, "RATE engine " + engineFps + " fps");
                }
                diagLastMs = now;
                diagLastFrame = frame;
            }
            blitTimed(canvas, dst, stageMs);
            lastFrameError = null;
            lastFrameErrorAt = 0;
            return DrawOutcome.FRESH;
        } catch (Exception e) {
            DiagLog.w(TAG, "draw failed", e);
            lastFrameError = "draw exception: " + e;
            lastFrameErrorAt = SystemClock.elapsedRealtime();
            closeFrameFile();
            return DrawOutcome.FAILED;
        }
    }

    /** True only when a complete, stable image has been published. */
    private boolean hasPublishedFrame() {
        Bitmap bmp = frameBitmap;
        return hadPrevious && bmp != null && !bmp.isRecycled();
    }

    /**
     * Returns a coarse color sample of the currently published game image.
     * Callers should request this only after FRESH; this method also throttles
     * bitmap readback to four samples per second at most.
     */
    public int samplePublishedFrameColor() {
        long now = SystemClock.elapsedRealtime();
        synchronized (frameColorLock) {
            if (now - lastFrameColorSampleAtMs < 250L) return publishedFrameColor;
            lastFrameColorSampleAtMs = now;
            Bitmap bitmap = frameBitmap;
            if (bitmap == null || bitmap.isRecycled()
                    || bitmap.getWidth() <= 0 || bitmap.getHeight() <= 0) {
                return publishedFrameColor;
            }

            int width = bitmap.getWidth();
            int height = bitmap.getHeight();
            long red = 0L;
            long green = 0L;
            long blue = 0L;
            int samples = 0;
            try {
                // A 3x3 interior grid avoids the image border while staying a
                // tiny readback compared with the whole published frame.
                for (int gy = 0; gy < 3; gy++) {
                    int y = Math.min(height - 1, Math.max(0, (gy + 1) * height / 4));
                    for (int gx = 0; gx < 3; gx++) {
                        int x = Math.min(width - 1, Math.max(0, (gx + 1) * width / 4));
                        int color = bitmap.getPixel(x, y);
                        red += Color.red(color);
                        green += Color.green(color);
                        blue += Color.blue(color);
                        samples++;
                    }
                }
            } catch (RuntimeException ignored) {
                return publishedFrameColor;
            }
            if (samples == 0) return publishedFrameColor;

            int old = publishedFrameColor;
            int nextRed = (Color.red(old) * 2 + (int) (red / samples)) / 3;
            int nextGreen = (Color.green(old) * 2 + (int) (green / samples)) / 3;
            int nextBlue = (Color.blue(old) * 2 + (int) (blue / samples)) / 3;
            publishedFrameColor = Color.rgb(nextRed, nextGreen, nextBlue);
            return publishedFrameColor;
        }
    }

    /** Reason the last draw() returned false, or null after a successful draw. */
    /**
     * Check the header's own version against what this build was generated for.
     *
     * The build-time ABI guard proves bridge.h and the generator agree at BUILD
     * time. It cannot prove the .so on the user's phone was built from that same
     * bridge.h — a sideloaded mismatched pair would otherwise produce confident
     * garbage telemetry with no signal at all. This is the runtime half.
     *
     * @return null when the version is acceptable, else a human-readable reason.
     */
    private static String versionProblem(MappedByteBuffer buf) {
        int v = buf.getInt(OFF_VERSION);
        if (v == EXPECTED_VERSION) return null;
        return "engine header v" + v + ", app expects v" + EXPECTED_VERSION
                + " - reinstall DoomScape";
    }

    /**
     * Milliseconds since the engine last did anything, or -1 when unknown.
     *
     * The engine stamps CLOCK_MONOTONIC, which does not advance while the device
     * is suspended. This must therefore read uptimeMillis(), which is the same
     * clock, and NOT elapsedRealtime(), which counts deep sleep. The difference
     * between those two is simply how long the phone has been asleep, and it is
     * what made a running engine read as a three-day stall on a real device —
     * see {@link EngineClock} and the v1.8.1 section of BUILD_LOG.md.
     */
    public long getWriterIdleMs() {
        if (!openFrameFile()) return -1;
        MappedByteBuffer buf = frameBuffer;
        if (buf == null) return -1;
        try {
            if (buf.getInt(OFF_MAGIC) != MAGIC) return -1;
            long beat = buf.getInt(OFF_WRITER_BEAT_MS) & 0xFFFFFFFFL;
            return EngineClock.idleMs(beat, SystemClock.uptimeMillis());
        } catch (Exception e) {
            return -1;
        }
    }

    /** Engine frames produced per second, from the 5-second diagnostic. 0 if unknown. */
    public int getEngineFps() { return engineFps; }

    /**
     * How long ago the rate figures were measured, or -1 if never.
     *
     * The numbers above are only updated inside draw()'s five-second window, so
     * a report can print "34 fps" for an engine that stopped fifteen seconds
     * ago. Age is what makes them readable.
     */
    public long getFpsAgeMs() {
        return fpsMeasuredAtMs == 0 ? -1
                : SystemClock.elapsedRealtime() - fpsMeasuredAtMs;
    }

    /** True when the rates are too old to describe what is happening now. */
    public boolean isRateStale() {
        long age = getFpsAgeMs();
        return age < 0 || age > 12_000L;
    }

    /** Drop the rate window. Call on any transition that would skew it. */
    public void resetRateWindow() {
        diagLastMs = 0;
        diagLastFrame = 0;
        engineFps = 0;
        fpsMeasuredAtMs = 0;
    }

    /**
     * elapsedRealtime when the engine was last resumed, or 0 if never.
     *
     * Used by the watchdog to allow a writer time to beat again before it is
     * judged — see {@link #lastResumeMs}.
     */
    public long getLastResumeMs() { return lastResumeMs; }

    /** Render ceiling reported by the native engine in its latest stable frame. */
    int getNativeRenderCap() {
        if (!openFrameFile()) return -1;
        MappedByteBuffer buffer = frameBuffer;
        if (buffer == null) return -1;
        try {
            if (buffer.getInt(OFF_MAGIC) != MAGIC || versionProblem(buffer) != null) return -1;
            for (int attempt = 0; attempt < 3; attempt++) {
                int sequence = buffer.getInt(OFF_SEQ);
                if ((sequence & 1) != 0) continue;
                int cap = buffer.getInt(HeaderOffsets.RENDER_FPS);
                if (buffer.getInt(OFF_SEQ) == sequence) return cap > 0 ? cap : -1;
            }
            return -1;
        } catch (RuntimeException ignored) {
            return -1;
        }
    }

    /** The engine epoch, or -1 when there is no header. Changes on writer restart. */
    public long getEpoch() {
        if (!openFrameFile()) return -1;
        MappedByteBuffer buf = frameBuffer;
        if (buf == null) return -1;
        try {
            if (buf.getInt(OFF_MAGIC) != MAGIC) return -1;
            return buf.getInt(OFF_EPOCH) & 0xFFFFFFFFL;
        } catch (Exception e) {
            return -1;
        }
    }

    public String getLastFrameError() { return lastFrameError; }

    /** Age of the last draw failure in ms, or 0 if there is none. */
    public long getLastFrameErrorAgeMs() {
        long at = lastFrameErrorAt;
        return at == 0 ? 0 : SystemClock.elapsedRealtime() - at;
    }

    /** True once nativeStartEngine() succeeded in this process. */
    public boolean isEngineStarted() {
        synchronized (lock) { return engineStarted; }
    }

    /** WAD identity in the live native engine, or null when it is stopped. */
    public String getActiveWadId() {
        return engineStarted && !DoomEngine.nativeEngineHasExited() ? activeWadId : null;
    }

    /** Alias used by the Settings UI. */
    public String getRunningWadId() { return getActiveWadId(); }

    /** Supported maps from the active IWAD, or empty before a start. */
    public List<String> getActiveWadMaps() {
        return getActiveWadId() == null ? Collections.emptyList() : activeWadMaps;
    }

    /** Display name for the active IWAD, or null before a start. */
    public String getRunningWadName() {
        return getActiveWadId() == null ? null : activeWadName;
    }

    /** Most recent local selection/setup error, if startup could not begin. */
    public String getWadStartError() { return wadStartError; }

    /** elapsedRealtime when the current start was requested, or 0 if none. */
    public long getStartRequestedAtMs() { return startRequestedAtMs; }

    /**
     * Copy the current frame into a fresh Bitmap, or null when no frame is
     * available.
     *
     * This duplicates the seqlock discipline in draw() rather than sharing it:
     * draw() owns a cached bitmap and the lastFrame bookkeeping that the
     * render loop depends on, and a screenshot must not perturb either. The
     * copy is bounded (one 640x480 frame is 1.2 MB) and only runs on a user
     * action.
     */
    public Bitmap captureFrame() {
        if (!openFrameFile()) return null;
        MappedByteBuffer buf = frameBuffer;
        if (buf == null) return null;
        try {
            if (buf.getInt(OFF_MAGIC) != MAGIC) return null;
            if (versionProblem(buf) != null) return null;

            for (int attempt = 0; attempt < 8; attempt++) {
                int seq = buf.getInt(OFF_SEQ);
                if ((seq & 1) != 0) {
                    Thread.yield();
                    continue;
                }

                int w = buf.getInt(OFF_WIDTH);
                int h = buf.getInt(OFF_HEIGHT);
                int stride = buf.getInt(OFF_STRIDE);
                if (w <= 0 || h <= 0 || w > MAX_W || h > MAX_H || stride != w * 4) {
                    return null;
                }

                Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                int bitmapStride = bmp.getRowBytes();
                final int base = HEADER_SIZE;

                if (bitmapStride == stride) {
                    buf.limit(base + stride * h);
                    buf.position(base);
                    bmp.copyPixelsFromBuffer(buf);
                    buf.limit(buf.capacity());
                } else {
                    ByteBuffer row = ByteBuffer.allocateDirect(stride);
                    for (int y = 0; y < h; y++) {
                        row.clear();
                        buf.limit(base + y * stride + stride);
                        buf.position(base + y * stride);
                        row.put(buf);
                        row.flip();
                        bmp.copyPixelsFromBuffer(row);
                    }
                    buf.limit(buf.capacity());
                }

                // Only accept the copy if the writer did not advance during it.
                if (buf.getInt(OFF_SEQ) == seq) {
                    return bmp;
                }
                bmp.recycle();
            }
            return null; // never settled: no screenshot rather than a torn one
        } catch (Exception e) {
            DiagLog.w(TAG, "captureFrame failed", e);
            return null;
        }
    }

    /** True once the engine has exported at least one frame. */
    public boolean hasFrame() {
        return frameBitmap != null && lastFrame >= 0;
    }

    /**
     * Read game state from the frame header. Returns null when no frame is
     * available. Uses the same seqlock discipline as draw(): retry briefly for
     * a stable even sequence rather than giving up on the first odd read.
     */
    public Telemetry readTelemetry() {
        if (!openFrameFile()) return null;
        MappedByteBuffer buf = frameBuffer;
        if (buf == null) return null;
        try {
            if (buf.getInt(OFF_MAGIC) != MAGIC) return null;
            if (versionProblem(buf) != null) return null;
            for (int attempt = 0; attempt < 4; attempt++) {
                int seq = buf.getInt(OFF_SEQ);
                if ((seq & 1) != 0) {
                    Thread.yield();
                    continue;
                }
                Telemetry t = new Telemetry();
                t.frame = buf.getLong(OFF_FRAME);
                t.health = buf.getInt(OFF_HEALTH);
                t.armor = buf.getInt(OFF_ARMOR);
                t.levelTime = buf.getInt(OFF_LEVELTIME);
                t.tic = buf.getLong(OFF_TIC);
                t.kills = buf.getInt(OFF_KILLS);
                t.items = buf.getInt(OFF_ITEMS);
                t.secrets = buf.getInt(OFF_SECRETS);
                t.deaths = buf.getInt(OFF_DEATHS);
                t.levelsCompleted = buf.getInt(OFF_LEVELS_COMPLETED);
                t.weapon = buf.getInt(OFF_READY_WEAPON);
                t.bot = buf.getInt(OFF_BOT);
                t.paused = buf.getInt(OFF_PAUSED);
                t.gameState = buf.getInt(OFF_GAMESTATE);
                t.suspended = buf.getInt(OFF_SUSPENDED);
                t.epoch = buf.getInt(OFF_EPOCH) & 0xFFFFFFFFL;
                t.pid = buf.getInt(HeaderOffsets.PID);
                t.skill = buf.getInt(HeaderOffsets.SKILL);
                t.selectedSkill = buf.getInt(HeaderOffsets.SELECTED_SKILL);
                t.autoSkill = buf.getInt(HeaderOffsets.AUTO_SKILL) != 0;
                t.appliedLevelRequestId = buf.getLong(HeaderOffsets.APPLIED_LEVEL_REQUEST_ID);
                t.savedLevelRequestId = buf.getLong(HeaderOffsets.SAVED_LEVEL_REQUEST_ID);
                t.checkpointSource = buf.getInt(HeaderOffsets.CHECKPOINT_SOURCE);
                t.campaignStart = readAscii(buf, HeaderOffsets.CAMPAIGN_START, OFF_MAP_LEN);
                t.botSearchStage = buf.getInt(OFF_BOT_SEARCH_STAGE);
                t.botTargetPresent = buf.getInt(OFF_BOT_TARGET_PRESENT);
                t.botThreatCount = buf.getInt(OFF_BOT_THREAT_COUNT);
                t.botSearchTics = buf.getInt(OFF_BOT_SEARCH_TICS);
                t.botStance = buf.getInt(OFF_BOT_STANCE);
                t.restarts = buf.getInt(OFF_RESTARTS);
                t.replans = buf.getInt(OFF_REPLANS);
                t.posX = buf.getInt(OFF_X);
                t.posY = buf.getInt(OFF_Y);
                t.angle = buf.getInt(OFF_RENDER_ANGLE);
                t.damageSource = readAscii(buf, OFF_DAMAGE_SOURCE, OFF_DAMAGE_SOURCE_LEN);
                t.weaponsOwned = buf.getInt(OFF_WEAPONS_OWNED);
                t.keys = buf.getInt(OFF_KEYS);
                long beat = buf.getInt(OFF_WRITER_BEAT_MS) & 0xFFFFFFFFL;
                if (beat != 0) {
                    // uptimeMillis, not elapsedRealtime: the engine's beat comes
                    // from CLOCK_MONOTONIC, which stops during deep sleep. See
                    // EngineClock for why mixing the two clocks lied.
                    t.writerIdleMs = EngineClock.idleMs(beat, SystemClock.uptimeMillis());
                }
                t.pixelAspectNum = buf.getInt(OFF_PIXEL_ASPECT_NUM);
                t.pixelAspectDen = buf.getInt(OFF_PIXEL_ASPECT_DEN);
                t.fov = buf.getInt(HeaderOffsets.FOV);
                t.renderFps = buf.getInt(HeaderOffsets.RENDER_FPS);
                t.profTicUs = buf.getInt(OFF_PROF_TIC_US);
                t.profRenderUs = buf.getInt(OFF_PROF_RENDER_US);
                t.profTics = buf.getInt(OFF_PROF_TICS);
                t.profFrames = buf.getInt(OFF_PROF_FRAMES);
                t.map = readAscii(buf, OFF_MAP, OFF_MAP_LEN);
                t.completedMap = readAscii(buf, HeaderOffsets.COMPLETED_MAP, OFF_MAP_LEN);
                t.completedReason = readAscii(buf, HeaderOffsets.COMPLETED_REASON, 48);
                t.completedKills = buf.getInt(HeaderOffsets.COMPLETED_KILLS);
                t.completedItems = buf.getInt(HeaderOffsets.COMPLETED_ITEMS);
                t.completedSecrets = buf.getInt(HeaderOffsets.COMPLETED_SECRETS);
                t.completedTotalKills = buf.getInt(HeaderOffsets.COMPLETED_TOTAL_KILLS);
                t.completedTotalItems = buf.getInt(HeaderOffsets.COMPLETED_TOTAL_ITEMS);
                t.completedTotalSecrets = buf.getInt(HeaderOffsets.COMPLETED_TOTAL_SECRETS);
                if (buf.getInt(OFF_SEQ) == seq) {
                    confirmSavedLevelAction(t);
                    return t;
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String readAscii(ByteBuffer buffer, int offset, int limit) {
        byte[] bytes = new byte[limit];
        int length = 0;
        while (length < limit) {
            byte value = buffer.get(offset + length);
            if (value == 0) break;
            bytes[length++] = value;
        }
        return new String(bytes, 0, length, StandardCharsets.US_ASCII);
    }

    /**
     * The engine's current image revision, read from the header alone.
     *
     * This is cheap (one 8-byte read, no pixel traffic) and is what the
     * presentation loop uses to decide whether a new frame is available. It
     * lets the wallpaper poll faster than the engine produces frames without
     * paying for a bitmap copy each time.
     *
     * Returns -1 when no frame is available yet.
     */
    public long peekFrameId() {
        if (!openFrameFile()) return -1;
        MappedByteBuffer buf = frameBuffer;
        if (buf == null) return -1;
        try {
            if (buf.getInt(OFF_MAGIC) != MAGIC) return -1;
            return buf.getLong(OFF_FRAME);
        } catch (Exception e) {
            return -1;
        }
    }

    /** Snapshot of the game state exported in the frame header. */
    public static final class Telemetry {
        public long frame;
        public int health, armor, levelTime, kills, items, secrets;
        /** Monotonic engine tic count, used to confirm simulation actually ran. */
        public long tic;
        public int deaths, levelsCompleted, weapon, bot, paused;
        public String completedMap = "";
        public String completedReason = "";
        public int completedKills, completedItems, completedSecrets;
        public int completedTotalKills, completedTotalItems, completedTotalSecrets;
        public int gameState = -1;
        /** Nonzero when suspended by the app. Distinct from the in-game pause. */
        public int suspended;
        /** Changes when the engine writer is replaced. -1 when unknown. */
        public long epoch = -1;
        private int pid;
        public int skill = -1;
        public int selectedSkill = -1;
        public boolean autoSkill;
        public String campaignStart = "";
        public long appliedLevelRequestId;
        public long savedLevelRequestId;
        /** 0 for a newly loaded world, 1 for slot 7, 2 for the previous slot. */
        public int checkpointSource;

        boolean currentProcess() {
            return pid == android.os.Process.myPid();
        }

        boolean hasLevel() {
            return gameState == 0 && Settings.isValidCampaign(map);
        }
        /**
         * What the bot is trying to do. Mirrors its own search progression:
         * 0 normal, 1 exit-secret, 2 exit-normal, 3 pit-items. Exported because
         * a viewer cannot tell "hunting the exit" from "fighting in a corridor"
         * without it.
         */
        public int botSearchStage;
        /** Whether the bot currently has a live combat target. */
        public int botTargetPresent;
        /** Monsters whose current target is the player. */
        public int botThreatCount;
        /** Tics the current search stage has been unchanged. */
        public int botSearchTics;
        /**
         * The bot's combat stance: 0 Scavenger, 1 Soldier, 2 Berserker.
         *
         * It moves by itself — up when a level is cleared without dying, down
         * after a death — so it tracks how the run is actually going rather than
         * sitting at whatever was last chosen.
         */
        public int botStance;
        /** Aggregate restart count for diagnostics, independent of command identity. */
        public int restarts;
        /** Navigation re-plans this session, by the stuck ladder or a nudge. */
        public int replans;
        /**
         * The player's world position and heading.
         *
         * These were already in the header and read by nothing. Together with a
         * coarse trail they let the HUD draw a small map of where the bot has
         * been — no engine-side rendering, just arithmetic on values the frame
         * already carries.
         */
        public int posX, posY, angle;
        /** Name of whatever last damaged the player, or empty. */
        public String damageSource = "";
        /**
         * Inventory bitmasks. The feed reads these to tell a genuinely new weapon
         * or key from another shell box, which the raw item count cannot.
         */
        public int weaponsOwned;
        public int keys;
        /** Milliseconds since the writer last beat. -1 when unknown. */
        public long writerIdleMs = -1;
        public String map = "";
        /** Pixel aspect numerator/denominator; 1/1 unless a legacy mode. */
        public int pixelAspectNum = 1;
        public int pixelAspectDen = 1;
        public int fov;
        public int renderFps;

        /**
         * The engine's own per-phase cost, in microseconds per second of wall
         * time, over its last one-second window.
         *
         * {@code profTicUs} is the simulation (the tic loop) and
         * {@code profRenderUs} is rendering plus the frame export. They are
         * per-second figures so two builds are comparable without knowing the
         * interval, and they are the engine's share of the cost only — the
         * wallpaper's own bitmap copy and canvas post are measured separately,
         * because a total with no breakdown cannot say which side to fix.
         */
        public int profTicUs;
        public int profRenderUs;
        /** How many tics and frames that window contained. */
        public int profTics;
        public int profFrames;

        /**
         * True when the engine has published a profile sample.
         *
         * An engine older than the field, or one that has not reached its first
         * one-second boundary, reports zeros — and "0 us of tic work" is not a
         * measurement, it is a missing one. Callers must ask.
         */
        public boolean hasProfile() {
            return profTics > 0 || profFrames > 0;
        }

        /** A one-line summary for the status card, or null when unavailable. */
        public String profileSummary() {
            if (!hasProfile()) return null;
            return "engine cost " + profTicUs + " us/s tics + "
                    + profRenderUs + " us/s render";
        }

        /** Horizontal scale needed to correct a non-square pixel aspect. */
        public float aspectCorrection() {
            return pixelWidthScale(pixelAspectNum, pixelAspectDen);
        }

        private static float pixelWidthScale(int numerator, int denominator) {
            return numerator > 0 && denominator > 0 ? (float) numerator / denominator : 1f;
        }
    }
}
