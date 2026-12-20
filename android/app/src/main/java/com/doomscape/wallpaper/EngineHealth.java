package com.doomscape.wallpaper;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * The single answer to "is the engine actually working?".
 *
 * WHY THIS EXISTS
 *
 * Before this class, six different places each invented their own guess:
 *
 *   - the settings screen printed "Engine running." whenever {@code hasFrame()}
 *     was true — and {@code hasFrame()} never decays, so it still said that with
 *     a forty-minute-old frame
 *   - the Quick Settings tile printed "Paused - HP 87" for a paused engine, a
 *     dead engine, and a merely-old value alike
 *   - the HUD redrew its last text for up to a second without saying so
 *   - the stats card showed zero with no way to tell an empty history from a
 *     broken counter
 *
 * Every one of those is the same question, and v1.1.0 made it answerable: the
 * engine stamps {@code writer_beat_ms} (a monotonic clock in its own process) and
 * {@code epoch} (which changes when the writer is replaced). This class reads
 * both and produces one state that every surface renders.
 *
 * THE ONE RULE
 *
 * A value is only "live" if the writer is actually beating. Age is a first-class
 * part of the answer, not something a caller is trusted to remember.
 *
 * The rule itself lives in {@link HealthRules}, which is Android-free and shared
 * with the Quick Settings tile. This class adds the facts only the app process
 * has — whether a start was requested, whether the header decodes — and the
 * fault accounting.
 *
 * {@link DoomGame#getWriterIdleMs} compares CLOCK_MONOTONIC to uptimeMillis.
 * Only the wait for the header uses elapsedRealtime on both sides.
 */
public final class EngineHealth {

    /*
     * The state codes and the staleness threshold live in HealthRules, because
     * the Quick Settings tile runs in another process and cannot consult this
     * class. They used to be declared here AND re-derived there, and the two
     * copies disagreed about the order of the suspended and stalled checks.
     * These aliases keep every existing reference compiling and reading the
     * same way.
     */

    /** The engine has never been asked to start in this process. */
    public static final int NOT_STARTED = HealthRules.NOT_STARTED;
    /** Start was requested and no frame has appeared yet. */
    public static final int STARTING = HealthRules.STARTING;
    /** A header exists but its magic is wrong: a stale or foreign file. */
    public static final int NO_HEADER = HealthRules.NO_HEADER;
    /** The engine is running and its writer is beating. */
    public static final int RUNNING = HealthRules.RUNNING;
    /** The writer stopped beating while not suspended: wedged or dead. */
    public static final int STALLED = HealthRules.STALLED;
    /** Deliberately suspended by the app (screen off, or hidden). */
    public static final int SUSPENDED = HealthRules.SUSPENDED;
    /** The game is paused in-level, e.g. the bot died and is respawning. */
    public static final int PAUSED = HealthRules.PAUSED;

    /**
     * How long without a beat before the engine counts as stalled.
     *
     * Deliberately generous. The engine renders well below 1 Hz on a title
     * screen, an intermission, or during a finale hold, and a badge that cries
     * wolf is worse than no badge. Five seconds is longer than any legitimate
     * gap between beats while running.
     */
    public static final long STALE_MS = HealthRules.STALE_MS;

    // The first graphics initialization can take 20 seconds before DD_Init
    // creates the header. Native exits are still reported immediately.
    public static final long START_TIMEOUT_MS = 30000L;

    public final int state;
    /** Milliseconds since the writer's last beat, or -1 when unknown. */
    public final long writerIdleMs;
    /** The engine epoch, or -1 when unknown. */
    public final long epoch;
    /** True when the value below is current rather than merely the last known one. */
    public final boolean live;
    /** How long the engine has been in this state, in ms; 0 when not tracked. */
    public final long stateAgeMs;

    private EngineHealth(int state, long writerIdleMs, long epoch,
                         boolean live, long stateAgeMs) {
        this.state = state;
        this.writerIdleMs = writerIdleMs;
        this.epoch = epoch;
        this.live = live;
        this.stateAgeMs = stateAgeMs;
    }

    /** True when the engine is doing useful work right now. */
    public boolean isRunning() { return state == RUNNING; }

    /** True when the engine is not running and the user could act on it. */
    public boolean needsAttention() {
        return state == STALLED || state == NO_HEADER;
    }

    /** A short human phrase for a status line. Never claims more than is known. */
    public String describe() {
        switch (state) {
            case RUNNING:
                return "Engine running.";
            case STARTING:
                return epoch < 0 ? "Starting the engine…" : "Rook is preparing your level…";
            case NOT_STARTED:
                return "No frames yet: the engine has not started. "
                        + "Set the wallpaper to start it.";
            case NO_HEADER:
                return "No frames yet: the engine's frame file is not readable.";
            case STALLED:
                return "Engine stalled: no update for "
                        + (writerIdleMs / 1000) + "s. It may have stopped.";
            case SUSPENDED:
                return "Paused while hidden. It resumes when visible.";
            case PAUSED:
                return "Bot is down; respawning.";
            default:
                return "Engine state unknown.";
        }
    }

    /**
     * How the current values should be presented.
     *
     * Every surface that shows a number must consult this rather than deciding
     * for itself, which is what the old code did.
     */
    public String stalenessNote() {
        if (live) return null;
        if (writerIdleMs < 0) return "age unknown";
        return (writerIdleMs / 1000) + "s old";
    }

    /**
     * Observe the engine's current state.
     *
     * @param started whether a start has been requested in this process
     * @param startedAtMs elapsedRealtime when the start was requested, or 0
     * @param lastError   the last frame-read failure, or null
     */
    public static EngineHealth observe(Context ctx, boolean started,
                                       long startedAtMs, String lastError) {
        DoomGame g = DoomGame.get();

        long idle = g.getWriterIdleMs();
        long epoch = g.getEpoch();
        boolean haveFrame = g.hasFrame();

        // No frame file at all.
        if (idle < 0 && epoch < 0) {
            if (!started) {
                return new EngineHealth(NOT_STARTED, -1, -1, false, 0);
            }
            // Bounded patience: an engine that never produced a frame within the
            // window is not "starting" any more, it failed.
            long waited = startedAtMs > 0
                    ? android.os.SystemClock.elapsedRealtime() - startedAtMs : 0;
            if (waited > START_TIMEOUT_MS) {
                return new EngineHealth(NO_HEADER, -1, -1, false, waited);
            }
            return new EngineHealth(STARTING, -1, -1, false, waited);
        }

        DoomGame.Telemetry t = g.readTelemetry();
        if (t == null) {
            // A busy writer can span every read attempt. Its last beat still
            // tells us whether it stopped, but no player stats are live here.
            int state = haveFrame && idle >= 0
                    ? HealthRules.stateOf(g.isAppSuspended() ? 1 : 0, idle,
                            HealthRules.HEALTH_UNKNOWN)
                    : NO_HEADER;
            return new EngineHealth(state, idle, epoch, false, state == STALLED ? idle : 0);
        }

        /*
         * Order matters, and this was wrong until v1.8.4.
         *
         * A suspended engine does not beat — it stops exporting, and it never
         * says so again — so asking "is it beating?" first made SUSPENDED
         * reachable only inside the 5 s STALE_MS window, and reported a
         * deliberately paused wallpaper as STALLED for the rest of the session.
         * Every field report since v1.8.0 headlined that false alarm, and this
         * one showed the transition exactly: RUNNING -> SUSPENDED at idle 4154ms,
         * then SUSPENDED -> STALLED at idle 8168ms.
         *
         * Intent is checked first because it is the more specific fact: "we
         * paused this" explains a stopped beat, while a stopped beat does not
         * explain itself.
         *
         * The decision now lives in HealthRules so the Quick Settings tile —
         * which runs in the launcher's process and cannot call this class —
         * cannot drift from it again. That copy checked staleness first and
         * labelled a hidden wallpaper "Stalled 900s ago".
         */
        // Read frame number and heartbeat from the same writer sequence.
        idle = t.writerIdleMs;
        int state = HealthRules.stateOf(t.suspended, idle, t.health, t.frame);
        boolean live = HealthRules.isLive(state);
        return new EngineHealth(state, idle, t.epoch, live, state == STALLED ? idle : 0);
    }

    // ---- fault accounting and the crash-loop breaker ----------------------

    private static final String PREFS = "doomscape_health";
    private static final String KEY_FAULTS = "fault_count";
    private static final String KEY_LAST_FAULT = "last_fault_ms";
    private static final String KEY_WINDOW_START = "window_start_ms";
    private static final String KEY_WINDOW_COUNT = "window_count";

    /** More than this many failed restarts inside the window stops auto-retry. */
    private static final int FAULT_LIMIT = 3;
    private static final long WINDOW_MS = 60L * 60L * 1000L;   // one hour
    /** A run this long without a further fault resets the breaker. */
    private static final long HEALTHY_MS = 10L * 60L * 1000L;

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Total engine faults ever observed (across process deaths). */
    public static long faultCount(Context ctx) {
        return prefs(ctx).getLong(KEY_FAULTS, 0L);
    }

    /**
     * Record that an engine generation failed, and decide whether to keep trying.
     *
     * A crash loop is strictly worse than a single crash: it burns battery and
     * thrashes flash with a checkpoint write every 30 seconds, and it buries the
     * original cause behind a rotating log. Bounding it converts an unbounded
     * retry into a state the user can see and report.
     *
     * @return true when a restart should still be attempted
     */
    public static boolean recordFault(Context ctx) {
        SharedPreferences p = prefs(ctx);
        long now = System.currentTimeMillis();
        long total = p.getLong(KEY_FAULTS, 0L) + 1L;

        long windowStart = p.getLong(KEY_WINDOW_START, 0L);
        int windowCount = p.getInt(KEY_WINDOW_COUNT, 0);
        if (windowStart == 0L || now - windowStart > WINDOW_MS) {
            windowStart = now;
            windowCount = 0;
        }
        windowCount++;

        /*
         * If the engine had been healthy for a long stretch before this fault,
         * this is not a loop: forget the earlier ones. Without this, an app used
         * for a month would eventually accumulate three unrelated faults and
         * refuse to start.
         */
        long lastFault = p.getLong(KEY_LAST_FAULT, 0L);
        if (lastFault > 0 && now - lastFault > HEALTHY_MS) {
            windowStart = now;
            windowCount = 1;
        }

        p.edit()
                .putLong(KEY_FAULTS, total)
                .putLong(KEY_LAST_FAULT, now)
                .putLong(KEY_WINDOW_START, windowStart)
                .putInt(KEY_WINDOW_COUNT, windowCount)
                .apply();

        return windowCount <= FAULT_LIMIT;
    }

    /** How many faults fall inside the current window. */
    public static int faultsThisWindow(Context ctx) {
        SharedPreferences p = prefs(ctx);
        long windowStart = p.getLong(KEY_WINDOW_START, 0L);
        if (windowStart == 0L) return 0;
        if (System.currentTimeMillis() - windowStart > WINDOW_MS) return 0;
        return p.getInt(KEY_WINDOW_COUNT, 0);
    }

    /** True when auto-restart has been suspended to stop a loop. */
    public static boolean breakerTripped(Context ctx) {
        return faultsThisWindow(ctx) > FAULT_LIMIT;
    }

    /** Clear the breaker after a manual action or a sustained healthy run. */
    public static void clearFaults(Context ctx) {
        prefs(ctx).edit()
                .putLong(KEY_WINDOW_START, 0L)
                .putInt(KEY_WINDOW_COUNT, 0)
                .apply();
    }
}
