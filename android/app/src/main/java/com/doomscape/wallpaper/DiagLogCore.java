package com.doomscape.wallpaper;

/**
 * The policy half of the diagnostic log: line format, severity filtering,
 * repeat collapsing, line bounding and rotation arithmetic.
 *
 * WHY THIS IS A SEPARATE, ANDROID-FREE CLASS
 *
 * {@link DiagLog} does the file I/O and needs a running Android process, which
 * makes it awkward to test and easy to leave unverified. The decisions that
 * actually go wrong — a line that a parser cannot round-trip, a severity filter
 * that hides the one line you needed, a log that grows without bound on a
 * wallpaper left running for a week — are pure arithmetic and string handling.
 *
 * Keeping them here means {@code proof/verify_diag_log.sh} can compile this one
 * file with javac on the host and exercise those decisions directly, including
 * the ones that only show up after millions of calls. The same reasoning as
 * {@code verify_frame_contract.sh}: pin the semantics, not the plumbing.
 *
 * FORMAT
 *
 * One event is exactly one line, five tab-separated fields:
 *
 *     wallMs &lt;TAB&gt; elapsedMs &lt;TAB&gt; LEVEL &lt;TAB&gt; tag &lt;TAB&gt; message
 *
 * Tabs and newlines inside tag or message are escaped, so a stack trace or an
 * engine line full of control characters can never forge a field or split an
 * entry in two. This is the same shape as the telemetry feed ring, deliberately:
 * one parser style for the whole app.
 */
public final class DiagLogCore {

    /** Verbose detail, off by default: per-frame and per-command chatter. */
    public static final int DEBUG = 1;
    /** Normal lifecycle events: start, stop, settings change, level change. */
    public static final int INFO = 2;
    /** Something unexpected that the app recovered from. */
    public static final int WARN = 3;
    /** Something that failed: a fault a reader must not miss. */
    public static final int ERROR = 4;

    /** What is written when nothing has been chosen yet. */
    public static final int DEFAULT_LEVEL = INFO;

    /**
     * Longest message kept, in characters, before truncation.
     *
     * A log line is evidence, not a document. Engine stderr can emit a path
     * thousands of characters long, and one such line must not be able to push
     * several useful entries out of the rotation.
     */
    public static final int MAX_MESSAGE_CHARS = 512;

    /** Marker appended to a shortened line, so truncation is never silent. */
    public static final String TRUNCATION_MARK = "...[truncated]";

    private DiagLogCore() {}

    /** Stable, greppable name for a level. Never localised. */
    public static String levelName(int level) {
        switch (level) {
            case DEBUG: return "DEBUG";
            case INFO:  return "INFO";
            case WARN:  return "WARN";
            case ERROR: return "ERROR";
            default:    return "L" + level;
        }
    }

    /** Parse a level name back to its constant, or -1 when unknown. */
    public static int levelFromName(String name) {
        if (name == null) return -1;
        if ("DEBUG".equals(name)) return DEBUG;
        if ("INFO".equals(name))  return INFO;
        if ("WARN".equals(name))  return WARN;
        if ("ERROR".equals(name)) return ERROR;
        return -1;
    }

    /**
     * Escape the field separators and the escape character itself.
     *
     * Order matters: the backslash is replaced first, otherwise the backslashes
     * introduced by the later replacements would be doubled a second time and
     * the round-trip would not hold.
     */
    public static String escape(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': b.append("\\\\"); break;
                case '\t': b.append("\\t");  break;
                case '\n': b.append("\\n");  break;
                case '\r': b.append("\\r");  break;
                default:   b.append(c);
            }
        }
        return b.toString();
    }

    /** Inverse of {@link #escape}. Used by the tests and the log viewer. */
    public static String unescape(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i == s.length() - 1) {
                b.append(c);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
                case 't':  b.append('\t'); break;
                case 'n':  b.append('\n'); break;
                case 'r':  b.append('\r'); break;
                case '\\': b.append('\\'); break;
                default:   b.append('\\').append(n);
            }
        }
        return b.toString();
    }

    /** Shorten to {@link #MAX_MESSAGE_CHARS}, marking that it happened. */
    public static String bound(String message) {
        if (message == null) return "";
        if (message.length() <= MAX_MESSAGE_CHARS) return message;
        int keep = MAX_MESSAGE_CHARS - TRUNCATION_MARK.length();
        if (keep < 0) keep = 0;
        return message.substring(0, keep) + TRUNCATION_MARK;
    }

    /**
     * Render one event as a single line, without its trailing newline.
     *
     * Splitting the fields back out is {@link #splitFields}, and the two are
     * tested against each other: a format that cannot be read back is not a
     * format.
     */
    public static String formatLine(long wallMs, long elapsedMs, int level,
                                    String tag, String message) {
        return wallMs + "\t" + elapsedMs + "\t" + levelName(level) + "\t"
                + escape(tag) + "\t" + escape(bound(message));
    }

    /**
     * Split a line produced by {@link #formatLine}.
     *
     * Returns a five-element array, or null when the line is not one of ours —
     * a malformed line is skipped by the reader rather than failing the read,
     * the same choice the telemetry ring makes.
     */
    public static String[] splitFields(String line) {
        if (line == null) return null;
        String[] parts = line.split("\t", 5);
        if (parts.length != 5) return null;
        try {
            Long.parseLong(parts[0]);
            Long.parseLong(parts[1]);
        } catch (NumberFormatException e) {
            return null;
        }
        if (levelFromName(parts[2]) < 0) return null;
        return new String[] { parts[0], parts[1], parts[2],
                              unescape(parts[3]), unescape(parts[4]) };
    }

    /** True when a message at {@code level} should be written at {@code threshold}. */
    public static boolean passes(int level, int threshold) {
        return level >= threshold;
    }

    /**
     * The identity of an event for repeat-collapsing.
     *
     * Also the text a burst's summary line quotes, which is why it is built to
     * read like a log entry: the first version joined the fields with tabs and
     * the summary came out as "repeated 1 more time: 2\tDoomScape\tengine
     * resumed" — right, and unreadable.
     *
     * The level is part of the key so the same words at WARN and at INFO are
     * counted separately: they mean different things.
     */
    public static String throttleKey(int level, String tag, String message) {
        return levelName(level) + " " + tag + ": " + message;
    }

    /**
     * Collapses a burst of identical messages into one line plus a count.
     *
     * WHY. The failure this exists for was real: the bot sat on E1M8 for
     * thirty-five hours, and anything that logged per-frame or per-tick during
     * that time would have written millions of identical lines and rotated every
     * other diagnostic out of the file. A log that only survives interesting
     * runs is not a diagnostic aid.
     *
     * Semantics:
     *   - the first occurrence is always written
     *   - identical follow-ups inside the window are counted, not written
     *   - a line reappears when the window expires, and every
     *     {@code heartbeatEvery} suppressions, so a permanently repeating event
     *     still shows that it is still happening
     *   - when the burst ends, the count is drained as a summary line, so the
     *     number is never lost
     *
     * Not thread-safe: {@link DiagLog} owns one of these and holds its lock.
     */
    public static final class Throttle {
        private final long windowMs;
        private final int heartbeatEvery;

        private String lastKey;
        private long windowStartMs;
        private int suppressed;
        private String pendingSummary;

        public Throttle(long windowMs, int heartbeatEvery) {
            this.windowMs = windowMs;
            this.heartbeatEvery = Math.max(1, heartbeatEvery);
        }

        /**
         * Ask whether this occurrence should be written.
         *
         * When this returns true, {@link #drainSummary()} must be called and, if
         * it returns non-null, that line written before the new one.
         */
        public boolean allow(String key, long nowMs) {
            boolean sameBurst = key.equals(lastKey) && (nowMs - windowStartMs) < windowMs;
            if (sameBurst) {
                suppressed++;
                if (suppressed % heartbeatEvery != 0) return false;
                // Still happening: let a heartbeat through, carrying the count.
                pendingSummary = summaryLine(lastKey, suppressed);
                suppressed = 0;
                windowStartMs = nowMs;
                return true;
            }

            // The burst is over (or a different message arrived): account for it.
            if (suppressed > 0) {
                pendingSummary = summaryLine(lastKey, suppressed);
            }
            suppressed = 0;
            lastKey = key;
            windowStartMs = nowMs;
            return true;
        }

        /** The pending "repeated N times" line, or null. Clears it. */
        public String drainSummary() {
            String s = pendingSummary;
            pendingSummary = null;
            return s;
        }

        /** Occurrences collapsed since the last written line. For the tests. */
        public int suppressedCount() {
            return suppressed;
        }

        private String summaryLine(String key, int count) {
            return "last message repeated " + count + " more time"
                    + (count == 1 ? "" : "s") + ": " + key;
        }
    }

    /**
     * How many of a numbered file series to delete to fit a byte budget.
     *
     * {@code sizes} is ordered newest-first, so the tail is the oldest and is
     * what gets dropped. The newest file is never dropped, however large it is:
     * losing the current log to enforce a budget would defeat the purpose, and
     * rotation bounds it at the next write anyway.
     */
    public static int filesToDelete(long[] sizes, long budgetBytes) {
        if (sizes == null || sizes.length <= 1) return 0;
        long total = 0;
        for (long s : sizes) total += Math.max(0, s);
        int drop = 0;
        while (total > budgetBytes && drop < sizes.length - 1) {
            total -= Math.max(0, sizes[sizes.length - 1 - drop]);
            drop++;
        }
        return drop;
    }

    /**
     * Whether the newest file has reached the size that triggers a rotation.
     *
     * Checked before a write rather than after, so a single pathological line
     * cannot produce a file over the cap by much: the worst case is one bounded
     * line of {@link #MAX_MESSAGE_CHARS} plus its fields.
     */
    public static boolean needsRotation(long currentBytes, long maxFileBytes) {
        return currentBytes >= maxFileBytes;
    }
}
