package com.doomscape.wallpaper;

/**
 * The one decision table that turns raw frame-header facts into an engine state.
 *
 * WHY THIS IS ITS OWN CLASS
 *
 * Two different processes need the same answer from the same three fields, and
 * before this class each had written its own copy of the rules:
 *
 *   - {@link EngineHealth} runs in the app process and has extra facts (was a
 *     start requested, did the header fail to decode), so it answers
 *     NOT_STARTED / STARTING / NO_HEADER itself before consulting these rules.
 *   - {@link DoomTileService} runs in the launcher's process, deliberately does
 *     not touch DoomGame, and reads only the header. It had its own ordering.
 *
 * The copies disagreed. EngineHealth checks {@code suspended} FIRST, because a
 * deliberate pause explains a stopped beat while a stopped beat does not explain
 * itself — the v1.8.4 field report showed a paused wallpaper reported as
 * STALLED for the rest of the session. The tile checked staleness first, so a
 * wallpaper hidden behind another app was labelled "Stalled 900s ago" on the
 * Quick Settings panel: the same false alarm, in the one place a user looks
 * when they are trying to work out what the wallpaper is doing.
 *
 * ORDER, AND WHY
 *
 *   1. Unknown liveness is not a fault. When there is no beat field at all the
 *      writer cannot be judged, so the engine is reported running on whatever
 *      else is known rather than called stalled. (An engine older than v1.1.0
 *      has no beat field; that is an incompatibility, not a stall.)
 *   2. Suspended beats everything: "we paused this" is the specific fact.
 *   3. Then staleness: a writer that stopped beating while it should be running.
 *   4. Then health: a live engine whose player is dead is PAUSED, not RUNNING.
 *
 * This class is deliberately Android-free and holds no state, so
 * {@code proof/verify_tile_api.sh} compiles it on the host and pins the whole
 * table — including the suspended-before-stalled ordering that was wrong.
 */
public final class HealthRules {

    /** State codes, shared with {@link EngineHealth} and the diagnostic sampler. */
    public static final int NOT_STARTED = 0;
    public static final int STARTING = 1;
    public static final int NO_HEADER = 2;
    public static final int RUNNING = 3;
    public static final int STALLED = 4;
    public static final int SUSPENDED = 5;
    public static final int PAUSED = 6;

    /** How long without a beat before the engine counts as stalled. */
    public static final long STALE_MS = 5000L;

    // DD_Init publishes a header before the bot has built its navigation map.
    // DD_Export numbers actual images from 1. Bound the wait for image 1
    // separately so a slow map cannot relax the watchdog during play.
    static final long FIRST_FRAME_TIMEOUT_MS = 60000L;

    /**
     * A health value meaning "not known", for callers that could not read it.
     *
     * The tile always reads the field, so it passes the real value. The sentinel
     * exists so a future caller cannot accidentally pass 0 — which is the
     * "player is dead" value — and have a live engine reported as PAUSED.
     */
    public static final int HEALTH_UNKNOWN = -1;

    private HealthRules() {}

    /**
     * Decide the engine state from header facts alone.
     *
     * @param suspended      the header's suspended field; non-zero means the app
     *                       paused the engine on purpose
     * @param writerIdleMs   milliseconds since the writer's last beat, or a
     *                       negative number when that cannot be known
     * @param health         the player's health, or {@link #HEALTH_UNKNOWN}
     * @return one of the state codes above
     */
    public static int stateOf(int suspended, long writerIdleMs, int health) {
        if (suspended != 0) return SUSPENDED;
        // A missing beat field is not evidence of a stall. Judging it as one is
        // what produced the multi-day "stalled" readings on a healthy engine.
        if (writerIdleMs < 0) return RUNNING;
        if (writerIdleMs >= STALE_MS) return STALLED;
        if (health != HEALTH_UNKNOWN && health <= 0) return PAUSED;
        return RUNNING;
    }

    /** Frame zero is the initialized header before the first image. */
    public static int stateOf(int suspended, long writerIdleMs, int health, long frame) {
        if (suspended == 0 && frame == 0 && writerIdleMs >= 0
                && writerIdleMs < FIRST_FRAME_TIMEOUT_MS) return STARTING;
        return stateOf(suspended, writerIdleMs, health);
    }

    /** True when the engine is doing useful work right now. */
    public static boolean isRunning(int state) {
        return state == RUNNING;
    }

    /**
     * True when the values are current enough to present as live numbers.
     *
     * SUSPENDED is deliberately excluded: the last known health is still worth
     * showing, but it is not being updated, and every surface that prints it
     * must say so rather than implying it is current.
     */
    public static boolean isLive(int state) {
        return state == RUNNING || state == PAUSED;
    }
}
