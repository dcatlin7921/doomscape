package com.doomscape.wallpaper;

/**
 * Notices a resource that only ever grows.
 *
 * WHY THIS EXISTS
 *
 * A v1.8.1 verification run on the emulator showed the wallpaper process
 * holding 1,404 file descriptors, 1,132 of them {@code anon_inode:sync_file} —
 * graphics fences, accumulating at roughly the presentation rate. Growth stopped
 * the moment the wallpaper was hidden, so it is one descriptor per presented
 * frame. Nothing in the app had ever said so; it was found by reading
 * {@code /proc} by hand, which is exactly the kind of measurement this release
 * set out to stop requiring.
 *
 * A leak is not an event. There is no moment at which the app can log "I leaked
 * a descriptor" — only a line that climbs. That is why this is a watcher rather
 * than another log statement: it holds a baseline and reports the climb, once,
 * with the numbers needed to act on it.
 *
 * REPORTED ONCE PER CLIMB
 *
 * A leak produces a new sample every minute. Reporting each one would bury the
 * first — the one that matters — under hundreds of identical lines, and the
 * log's repeat-collapsing cannot help because the numbers keep changing. So a
 * climb is reported once and then stays quiet until the value comes back down,
 * which re-arms it. Recovery is what makes "reported once" safe: a fixed leak
 * announces itself again rather than being suppressed for the process lifetime.
 *
 * Android-free on purpose, so {@code proof/verify_diag_log.sh} can pin the
 * behaviour — including the case that matters most, that a value which is merely
 * large is never reported.
 */
public final class GrowthWatch {

    /** Absolute growth that counts as suspicious. */
    private final long threshold;
    /** Growth must happen within this window to count. */
    private final long windowMs;

    private long baseline = Long.MIN_VALUE;
    private long baselineAtMs;
    private long peak = Long.MIN_VALUE;
    private boolean reported;

    public GrowthWatch(long threshold, long windowMs) {
        this.threshold = Math.max(1L, threshold);
        this.windowMs = Math.max(1L, windowMs);
    }

    /**
     * Feed one observation.
     *
     * @return a message to log when this observation completes a suspicious
     *         climb, or null when there is nothing to say
     */
    public String observe(long value, long nowMs) {
        if (value < 0L) return null;            // unreadable; not evidence of anything

        if (baseline == Long.MIN_VALUE) {
            baseline = value;
            peak = value;
            baselineAtMs = nowMs;
            return null;
        }

        /*
         * A release of at least the threshold ends the episode and re-arms.
         *
         * Measured against the PEAK, not the baseline. The first version
         * compared against the baseline and the test caught what that means: a
         * climb from 100 to 400 that then falls back to 120 has plainly released
         * most of what it took, but 120 is not below 100, so the watch stayed
         * silent for the rest of the process's life and would never report a
         * second leak.
         *
         * Requiring a full threshold of release rather than any dip keeps
         * ordinary jitter — descriptors opening and closing around a steady
         * level — from re-arming constantly and turning a real leak into a
         * warning every few samples.
         */
        if (value + threshold <= peak) {
            baseline = value;
            peak = value;
            baselineAtMs = nowMs;
            reported = false;
            return null;
        }

        if (value > peak) peak = value;

        long growth = value - baseline;
        long elapsed = nowMs - baselineAtMs;

        if (growth >= threshold && elapsed <= windowMs) {
            if (reported) return null;
            reported = true;
            return "growth: +" + growth + " in " + (elapsed / 1000L) + "s ("
                    + baseline + " -> " + value + ") — possible leak";
        }

        // Window expired without reaching the threshold: the value settled at a
        // higher level, which is a new baseline rather than an ongoing climb.
        if (elapsed > windowMs) {
            baseline = value;
            baselineAtMs = nowMs;
            reported = false;
        }
        return null;
    }

    /** Whether a climb has been reported and not yet re-armed. */
    public boolean hasReported() {
        return reported;
    }

    /** Highest value seen since the last re-arm, or Long.MIN_VALUE if none. */
    public long peak() {
        return peak;
    }

    /**
     * Forget everything and start again from the next observation.
     *
     * Needed because some growth is expected rather than suspicious, and the app
     * knows when: starting an engine allocates its zone memory in one go. The
     * first version of this class did not know that, and a v1.8.1 field report
     * from a real phone caught it reporting
     *
     *   resident memory growth: +129216 in 60s (82856 -> 212072) — possible leak
     *
     * for an engine that had simply started. A warning that fires on normal
     * operation is worse than no warning: it trains the reader to ignore the one
     * that matters. See the call site, which resets on an epoch change.
     */
    public void reset() {
        baseline = Long.MIN_VALUE;
        peak = Long.MIN_VALUE;
        baselineAtMs = 0L;
        reported = false;
    }
}