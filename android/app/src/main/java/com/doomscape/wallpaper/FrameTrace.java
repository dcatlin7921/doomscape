package com.doomscape.wallpaper;

import java.util.Arrays;

/**
 * Why the presentation loop runs at the rate it does.
 *
 * THE QUESTION
 *
 * The engine produces about 29 exports a second and the wallpaper presents about
 * 16, against a requested 30. Two very different faults look identical from the
 * outside:
 *
 *   (a) the loop is not being CALLED on time — the handler's delay is late, the
 *       main looper is busy with something else, or the device is throttling; or
 *   (b) the loop is called on time and the WORK is slow — a blocking
 *       lockCanvas(), a large bitmap transfer, composition.
 *
 * A rate cannot tell them apart. Two numbers can: the interval between one tick
 * starting and the next, and the time each tick's own work took. If the interval
 * is near the target and the rate is still low, the loop is not running; if the
 * interval is target+work, the work is the cost; if the interval is late but the
 * work is short, something outside this loop owns the main thread.
 *
 * The loop as written schedules the next tick AFTER its work:
 *
 *     handler.postDelayed(this, frameIntervalMs);
 *
 * so the real period is work + interval, not interval. That is a drift the code
 * cannot see and a rate cannot attribute. This records it.
 *
 * WHY IT IS OPT-IN AND BOUNDED
 *
 * Timing every tick forever would be a measurement that changes the thing it
 * measures — a few hundred nanoseconds of clock reads is nothing next to a
 * 640x480 upload, but the summary work is not, and a wallpaper that is always
 * profiling is a wallpaper that is never idle. So a trace collects a fixed
 * number of ticks, summarises once, publishes, and switches itself off. The
 * default is off; nothing runs unless a caller asks.
 *
 * This class is Android-free and holds no timing calls of its own: it is handed
 * the numbers. That is what lets {@code proof/verify_frame_trace.sh} pin the
 * percentile arithmetic and the bounds on the host, where a wrong p95 is easy to
 * see and impossible to notice on a device.
 */
public final class FrameTrace {

    /** How many ticks one trace collects before it summarises and stops. */
    public static final int DEFAULT_CAPACITY = 300;

    /** The stages a tick's work is divided into, in the order they happen. */
    public static final int STAGE_PEEK = 0;     // read the header, build the overlay stamp
    public static final int STAGE_LOCK = 1;     // lockCanvas
    public static final int STAGE_CLEAR = 2;    // the full-canvas drawColor
    public static final int STAGE_COPY = 3;     // mmap -> Bitmap, under the seqlock
    public static final int STAGE_BLIT = 4;     // Bitmap -> Canvas, scaled and cropped
    public static final int STAGE_OVERLAY = 5;  // HUD and event feed
    public static final int STAGE_POST = 6;     // unlockCanvasAndPost
    public static final int STAGES = 7;

    /** Short names, indexed by the STAGE_ constants, for the summary line. */
    public static final String[] STAGE_NAMES =
            {"peek", "lock", "clear", "copy", "blit", "ovl", "post"};

    private final long[] intervals;
    private final long[] work;
    /**
     * Per-stage work, so a slow tick can be attributed rather than described.
     *
     * The first trace answered "is the loop late or is its work slow?" and found
     * the scheduling. The next question is which part of the work, because the
     * three candidates have three different fixes: waiting for the canvas is a
     * compositor problem, copying the frame is what item 94's Surface path
     * exists to remove, and posting is the price of showing anything at all.
     */
    private final long[][] stages;
    private int count = 0;
    private boolean enabled = false;

    /** The most recent completed summary, or null. Read by the diagnostic. */
    private volatile String lastSummary = null;
    private volatile long lastSummaryAtMs = 0;

    public FrameTrace() {
        this(DEFAULT_CAPACITY);
    }

    public FrameTrace(int capacity) {
        int n = Math.max(8, capacity);
        intervals = new long[n];
        work = new long[n];
        stages = new long[STAGES][n];
    }

    /** Start collecting. Calling this while already enabled restarts the trace. */
    public synchronized void start() {
        count = 0;
        enabled = true;
    }

    /** Stop collecting without summarising. */
    public synchronized void stop() {
        enabled = false;
    }

    public synchronized boolean isEnabled() {
        return enabled;
    }

    public synchronized int sampleCount() {
        return count;
    }

    public int capacity() {
        return intervals.length;
    }

    /**
     * Record one tick.
     *
     * @param intervalMs milliseconds since the previous tick started; pass a
     *                   negative value for the first tick, which has no
     *                   predecessor and must not be counted as a slow one
     * @param workMs     milliseconds this tick's own work took
     * @return true when this sample completed the trace
     */
    public synchronized boolean record(long intervalMs, long workMs) {
        return record(intervalMs, workMs, null);
    }

    /**
     * Record one tick, with its stages.
     *
     * @param stageMs per-stage milliseconds indexed by the STAGE_ constants, or
     *                null when the caller only has the total
     */
    public synchronized boolean record(long intervalMs, long workMs, long[] stageMs) {
        if (!enabled) return false;
        if (intervalMs >= 0) {
            intervals[count] = intervalMs;
            work[count] = Math.max(0L, workMs);
            if (stageMs != null) {
                for (int i = 0; i < STAGES; i++) {
                    stages[i][count] = i < stageMs.length ? Math.max(0L, stageMs[i]) : 0L;
                }
            }
            count++;
        }
        if (count >= intervals.length) {
            enabled = false;
            return true;
        }
        return false;
    }

    /** True when there are enough samples for a percentile to mean anything. */
    public synchronized boolean hasEnough() {
        return count >= 8;
    }

    /**
     * A one-line summary of the collected samples, or null when there are too
     * few to summarise.
     *
     * Median and p95 for both quantities, because an average hides exactly the
     * case that matters: a loop that is usually on time and occasionally stalls
     * for 200 ms has a fine mean and a terrible p95, and the stall is what a user
     * sees as a freeze.
     */
    public synchronized String summarise() {
        if (!hasEnough()) return null;
        long[] iv = Arrays.copyOf(intervals, count);
        long[] wk = Arrays.copyOf(work, count);
        Arrays.sort(iv);
        Arrays.sort(wk);
        StringBuilder sb = new StringBuilder(220);
        sb.append("ticks=").append(count)
          .append(" interval med=").append(percentile(iv, 50))
          .append("ms p95=").append(percentile(iv, 95))
          .append("ms max=").append(iv[iv.length - 1]).append("ms")
          .append(" work med=").append(percentile(wk, 50))
          .append("ms p95=").append(percentile(wk, 95))
          .append("ms max=").append(wk[wk.length - 1]).append("ms");
        /*
         * Where the work went, medians only.
         *
         * A median per stage is enough to point at the right one, and four
         * medians plus four p95s on one log line is a line nobody reads. The
         * total's p95 is already there for the tail.
         */
        sb.append(" stages");
        for (int i = 0; i < STAGES; i++) {
            long[] st = Arrays.copyOf(stages[i], count);
            Arrays.sort(st);
            sb.append(' ').append(STAGE_NAMES[i]).append('=')
              .append(percentile(st, 50)).append("ms");
        }
        return sb.toString();
    }

    /** Summarise, publish for the diagnostic, and stop. Returns the summary. */
    public String finishAndPublish() {
        String s = summarise();
        if (s != null) {
            lastSummary = s;
            lastSummaryAtMs = android.os.SystemClock.elapsedRealtime();
        }
        synchronized (this) {
            enabled = false;
        }
        return s;
    }

    /** The last published summary, or null when none has completed. */
    public String lastSummary() {
        return lastSummary;
    }

    /** How long ago the last summary was published, or -1. */
    public long lastSummaryAgeMs() {
        long at = lastSummaryAtMs;
        return at == 0 ? -1L : android.os.SystemClock.elapsedRealtime() - at;
    }

    /**
     * Nearest-rank percentile of a sorted array.
     *
     * Nearest-rank rather than interpolated: every value in the array is a real
     * measurement, and an interpolated p95 is a number no tick ever produced.
     * With 300 samples the difference is small; with the eight samples a short
     * trace has, it is the difference between a measurement and a fabrication.
     */
    public static long percentile(long[] sorted, int pct) {
        if (sorted == null || sorted.length == 0) return 0;
        if (pct <= 0) return sorted[0];
        if (pct >= 100) return sorted[sorted.length - 1];
        int rank = (int) Math.ceil(pct / 100.0 * sorted.length);
        if (rank < 1) rank = 1;
        if (rank > sorted.length) rank = sorted.length;
        return sorted[rank - 1];
    }
}
