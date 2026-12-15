package com.doomscape.wallpaper;

/**
 * The arithmetic that decides whether the engine's writer is still alive.
 *
 * WHY THIS IS ITS OWN CLASS, AND WHY IT EXISTS AT ALL
 *
 * This computation shipped in v1.1.0 and was wrong in a way that took a real
 * phone to expose. A diagnostics bundle from a Galaxy Z Fold 7 (Android 17,
 * arm64) showed the engine rendering at 34 fps while the app reported "Engine
 * stalled: no update for 262167s" — three days.
 *
 * The cause was a clock-domain mistake. The engine stamps {@code writer_beat_ms}
 * from {@code CLOCK_MONOTONIC}, which does not advance while the device is
 * suspended. The reader compared it against {@code SystemClock.elapsedRealtime()},
 * which is {@code CLOCK_BOOTTIME} and does. The difference between those two
 * clocks is exactly how long the phone has spent asleep, so every reading after
 * a night off the charger came out as a multi-day stall.
 *
 * The consequence was not cosmetic. The watchdog counts a stall as a fault and
 * only clears it when the writer looks alive again — which, with a permanently
 * huge idle figure, never happened. The fault counter therefore ratcheted up
 * one per wake, and after three inside an hour the breaker stops the wallpaper
 * restarting its engine at all. The report showed six accumulated faults and not
 * one "engine recovered" line.
 *
 * THE RULE
 *
 * Compare a monotonic timestamp only against a monotonic clock that stops when
 * the device suspends. On Android that is {@link android.os.SystemClock#uptimeMillis},
 * whose documented behaviour ("milliseconds since boot, not counting time spent
 * in deep sleep") is the same clock the engine uses.
 *
 * This class is Android-free so {@code proof/verify_engine_clock.sh} can pin the
 * wrap and skew arithmetic on the host. The clock choice itself is pinned by the
 * same test's source assertions, because that is where the bug actually was —
 * not in the arithmetic, which was always right.
 */
public final class EngineClock {

    /** 2^32, the modulus both timestamps live in. */
    private static final long MOD = 0x100000000L;

    /**
     * Half the modulus: any difference larger than this is read as the past
     * rather than the future.
     *
     * Both sides are unsigned 32-bit milliseconds, so a subtraction near the
     * 49-day wrap gives a large positive number. Treating anything above
     * 2^31 as negative is the standard signed-distance reading, and it also
     * catches genuine clock skew: a beat stamped after "now" would otherwise
     * appear as a 49-day stall.
     */
    private static final long FUTURE_THRESHOLD = 0x80000000L;

    private EngineClock() {}

    /**
     * Milliseconds since the writer last beat, or -1 when that cannot be known.
     *
     * @param beatMs the engine's {@code writer_beat_ms} (uint32 width)
     * @param nowMs  the reader's clock, in the SAME domain as the writer's
     * @return a non-negative idle in milliseconds, or -1 when the beat is
     *         missing or appears to be in the future
     */
    public static long idleMs(long beatMs, long nowMs) {
        if (beatMs <= 0L || nowMs <= 0L) return -1L;
        long delta = (nowMs - beatMs) & (MOD - 1L);
        return delta > FUTURE_THRESHOLD ? -1L : delta;
    }

    /**
     * True when a writer's timestamp is old enough to call it stopped.
     *
     * Kept next to {@link #idleMs} so the two cannot drift: a caller that gets
     * one right and the other wrong is the same failure.
     */
    public static boolean looksStopped(long beatMs, long nowMs, long staleMs) {
        long idle = idleMs(beatMs, nowMs);
        return idle >= 0L && idle >= staleMs;
    }

    /**
     * A rate in units per second, or 0 when the inputs cannot support one.
     *
     * Exists because the frame counter is a per-writer value: when the engine is
     * replaced, frame ids restart at zero, so the first interval after a restart
     * has a negative delta. Dividing that by a positive interval produced
     * "-23 fps" in a v1.8.0 field report — a number the sampler faithfully
     * recorded and the settings screen would have shown.
     *
     * A rate that cannot be computed is reported as 0, meaning unknown, rather
     * than as a negative rate that reads as fact.
     */
    public static int ratePerSecond(long count, long elapsedMs) {
        if (elapsedMs <= 0L || count <= 0L) return 0;
        // Guard the multiply, not just the result: count * 1000 overflows to a
        // negative number long before the quotient does, and the first version of
        // this method returned -1000 for an absurd input rather than saturating.
        if (count > Long.MAX_VALUE / 1000L) return Integer.MAX_VALUE;
        long rate = (count * 1000L) / elapsedMs;
        return rate > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) rate;
    }
}