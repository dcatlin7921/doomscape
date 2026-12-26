package com.doomscape.wallpaper;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/** Lifetime stats and recent map attempts, written by a single process-wide ledger. */
public final class Stats {
    private static final String PREFS = "doomscape_stats";
    private static final String ATTEMPTS = "recent_attempts";
    private static final String CURSOR = "attempt_cursor";
    private static final int MAX_ATTEMPTS = 20;
    private static final long SAMPLE_GAP_MS = 5000L;
    private static final long FLUSH_INTERVAL_MS = 30000L;
    private static final long TICS_PER_SECOND = 35L;
    private static volatile Accumulator ledger;

    private Stats() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static Accumulator ledger() {
        Accumulator result = ledger;
        if (result == null) {
            synchronized (Stats.class) {
                result = ledger;
                if (result == null) {
                    result = new Accumulator(DoomEngine.getAppContext());
                    ledger = result;
                }
            }
        }
        return result;
    }

    public static long getTotalKills(Context ctx) {
        return prefs(ctx).getLong("total_kills", 0L);
    }

    public static long getTotalDeaths(Context ctx) {
        return prefs(ctx).getLong("total_deaths", 0L);
    }

    public static long getLevelsCompleted(Context ctx) {
        return prefs(ctx).getLong("levels_completed", 0L);
    }

    public static long getPlaySeconds(Context ctx) {
        return prefs(ctx).getLong("play_seconds", 0L);
    }

    public static long getGameSeconds(Context ctx) {
        return prefs(ctx).getLong("game_seconds", 0L);
    }

    public static long getBestKills(Context ctx) {
        return prefs(ctx).getLong("best_kills", 0L);
    }

    public static String getBestKillsMap(Context ctx) {
        return prefs(ctx).getString("best_kills_map", "");
    }

    public static long getSecretsFound(Context ctx) {
        return prefs(ctx).getLong("secrets_found", 0L);
    }

    public enum Outcome {
        CLEARED("Cleared"), DIED("Died"), RESTARTED("Restarted"), ABANDONED("Abandoned");

        public final String label;

        Outcome(String label) {
            this.label = label;
        }
    }

    public static final class Attempt {
        public final String map;
        public final Outcome outcome;
        public final long kills, secrets, deaths, activeSeconds, simulationSeconds;
        public final String completionDetail;

        private Attempt(String map, Outcome outcome, long kills, long secrets, long deaths,
                        long activeSeconds, long simulationSeconds, String completionDetail) {
            this.map = map;
            this.outcome = outcome;
            this.kills = kills;
            this.secrets = secrets;
            this.deaths = deaths;
            this.activeSeconds = activeSeconds;
            this.simulationSeconds = simulationSeconds;
            this.completionDetail = completionDetail;
        }
    }

    /** The most recent finished attempts, newest first. */
    public static List<Attempt> getRecentAttempts(Context ctx) {
        return readAttempts(prefs(ctx).getString(ATTEMPTS, ""));
    }

    public static boolean reset(Context ctx) {
        return resetWith(ctx, ledger());
    }

    public static boolean resetWith(Context ctx, Accumulator accumulator) {
        if (ctx == null || accumulator == null) return false;
        synchronized (accumulator) {
            accumulator.discardPendingLocked();
            accumulator.recent.clear();
            prefs(ctx).edit().clear().apply();
        }
        return true;
    }

    public static String formatDuration(long seconds) {
        if (seconds < 60) return seconds + "s";
        long minutes = seconds / 60L;
        if (minutes < 60) return minutes + "m " + (seconds % 60L) + "s";
        return (minutes / 60L) + "h " + (minutes % 60L) + "m";
    }

    private static List<Attempt> readAttempts(String saved) {
        List<Attempt> attempts = new ArrayList<>();
        for (String line : saved.split("\n")) {
            if (attempts.size() == MAX_ATTEMPTS) break;
            String[] fields = line.split("\t", -1);
            if ((fields.length != 7 && fields.length != 8) || fields[0].isEmpty()) continue;
            try {
                Outcome outcome = Outcome.valueOf(fields[1]);
                String detail = fields.length == 8 && outcome == Outcome.CLEARED ? fields[7] : "";
                attempts.add(new Attempt(fields[0], outcome,
                        nonnegative(fields[2]), nonnegative(fields[3]), nonnegative(fields[4]),
                        nonnegative(fields[5]), nonnegative(fields[6]), detail));
            } catch (IllegalArgumentException ignored) {
                // Preserve other entries when one record cannot be read.
            }
        }
        return attempts;
    }

    private static String writeAttempts(Deque<Attempt> attempts) {
        StringBuilder result = new StringBuilder();
        for (Attempt attempt : attempts) {
            result.append(storedField(attempt.map)).append('\t').append(attempt.outcome)
                    .append('\t').append(attempt.kills).append('\t').append(attempt.secrets)
                    .append('\t').append(attempt.deaths).append('\t').append(attempt.activeSeconds)
                    .append('\t').append(attempt.simulationSeconds);
            if (!attempt.completionDetail.isEmpty()) {
                result.append('\t').append(storedField(attempt.completionDetail));
            }
            result.append('\n');
        }
        return result.toString();
    }

    private static long nonnegative(String raw) {
        long value = Long.parseLong(raw);
        if (value < 0) throw new IllegalArgumentException("Negative stats value");
        return value;
    }

    private static String storedField(String value) {
        return value.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ');
    }

    private static long increase(int value, int baseline) {
        return Math.max(0L, (long) value - baseline);
    }

    private static boolean live(DoomGame.Telemetry sample) {
        return TelemetryDelta.inLevel(sample) && sample.health > 0 && sample.suspended == 0
                && sample.writerIdleMs < SAMPLE_GAP_MS;
    }

    private static final class OpenAttempt {
        final String map;
        long kills, secrets, deaths, wallMs, gameTics;

        OpenAttempt(String map) {
            this.map = map;
        }

        boolean hasProgress() {
            return kills > 0 || secrets > 0 || deaths > 0 || wallMs > 0 || gameTics > 0;
        }
    }

    /** All visible game views share the same ledger. */
    public static final class Accumulator {
        private final SharedPreferences prefs;
        private final Deque<Attempt> recent = new ArrayDeque<>();
        private DoomGame.Telemetry prev;
        private OpenAttempt active;
        private long lastSampleElapsedMs = -1;
        private long lastFlushElapsedMs = -1;
        private long pendingKills, pendingDeaths, pendingLevels, pendingSecrets;
        private long pendingWallMs, pendingGameTics;
        private long bestKills;
        private String bestMap;
        private boolean dirty;

        public Accumulator(Context ctx) {
            prefs = ctx == null ? null : Stats.prefs(ctx);
            if (prefs != null) {
                recent.addAll(readAttempts(prefs.getString(ATTEMPTS, "")));
                restoreCursor(prefs.getString(CURSOR, ""));
            }
        }

        /** Keep the game counters across a pause but exclude time with no viewers. */
        synchronized void onIdle() {
            lastSampleElapsedMs = -1;
            flushLocked();
        }

        /** One sample per shared main-looper poll. */
        public synchronized void onSample(DoomGame.Telemetry now) {
            if (now == null || !TelemetryDelta.hasMap(now)) return;
            long elapsed = SystemClock.elapsedRealtime();
            if (lastFlushElapsedMs < 0) lastFlushElapsedMs = elapsed;

            if (prev == null || TelemetryDelta.isReset(prev, now)) {
                boolean ended = finish(Outcome.ABANDONED);
                // These values can already include a restored checkpoint's progress.
                if (TelemetryDelta.inLevel(now) && now.health > 0) active = new OpenAttempt(now.map);
                prev = now;
                lastSampleElapsedMs = elapsed;
                dirty = true;
                if (ended) flushLocked();
                return;
            }

            long deaths = increase(now.deaths, prev.deaths);
            long clears = increase(now.levelsCompleted, prev.levelsCompleted);
            long restarts = increase(now.restarts, prev.restarts);
            pendingDeaths += deaths;
            pendingLevels += clears;

            boolean mapChanged = TelemetryDelta.isNewLevel(prev, now);
            boolean newAttempt = TelemetryDelta.startsAttempt(prev, now);
            boolean exitSample = active != null && !mapChanged && restarts == 0
                    && TelemetryDelta.inExit(now);
            boolean ended = false;
            if (newAttempt) {
                boolean respawned = TelemetryDelta.respawned(prev, now);
                if (active != null) {
                    if (clears == 1 && deaths == 0 && restarts == 0) {
                        ended = finish(Outcome.CLEARED, completionDetail(now));
                    } else if (respawned && deaths == 1 && clears == 0 && restarts == 0) {
                        active.deaths++;
                        ended = finish(Outcome.DIED);
                    } else {
                        ended = finish(!mapChanged && restarts > 0
                                ? Outcome.RESTARTED : Outcome.ABANDONED);
                    }
                }
                active = new OpenAttempt(now.map);
                if (TelemetryDelta.isFreshAttempt(prev, now)) {
                    recordProgress(now, 0, 0, 0, 0);
                }
                if (now.health <= 0 && deaths > 0) {
                    // The current world is visibly dead. Other missed deaths need no map label.
                    active.deaths++;
                    ended = finish(Outcome.DIED) || ended;
                }
            } else if (active != null && (TelemetryDelta.inLevel(now) || exitSample)) {
                long wallMs = observedWallMs(now, elapsed);
                recordProgress(now, prev.kills, prev.secrets, prev.levelTime, wallMs);
                if (deaths == 1) active.deaths++;
                if (exitSample) {
                    ended = clears == 1
                            ? finish(Outcome.CLEARED, deaths == 0 ? completionDetail(now) : "")
                            : finish(Outcome.ABANDONED);
                } else if (now.health <= 0 && deaths > 0) {
                    ended = finish(Outcome.DIED);
                }
            } else if (active != null) {
                ended = finish(Outcome.ABANDONED);
            }

            if (lastSampleElapsedMs < 0 || newAttempt || now.levelTime != prev.levelTime
                    || !live(now) || !live(prev)) {
                lastSampleElapsedMs = elapsed;
            }
            if (newAttempt || deaths > 0 || clears > 0 || ended) dirty = true;
            prev = now;
            if (ended || elapsed - lastFlushElapsedMs >= FLUSH_INTERVAL_MS) flushLocked();
        }

        private long observedWallMs(DoomGame.Telemetry now, long elapsed) {
            long gap = elapsed - lastSampleElapsedMs;
            return live(prev) && live(now) && now.levelTime > prev.levelTime
                    && lastSampleElapsedMs >= 0 && gap > 0 && gap < SAMPLE_GAP_MS ? gap : 0;
        }

        private void recordProgress(DoomGame.Telemetry now, int kills, int secrets, int levelTime,
                                    long wallMs) {
            long newKills = increase(now.kills, kills);
            long newSecrets = increase(now.secrets, secrets);
            long gameTics = increase(now.levelTime, levelTime);
            pendingKills += newKills;
            pendingSecrets += newSecrets;
            pendingWallMs += wallMs;
            pendingGameTics += gameTics;
            active.kills += newKills;
            active.secrets += newSecrets;
            active.wallMs += wallMs;
            active.gameTics += gameTics;
            if (active.kills > bestKills) {
                bestKills = active.kills;
                bestMap = active.map;
            }
            if (newKills > 0 || newSecrets > 0 || wallMs > 0 || gameTics > 0) dirty = true;
        }

        private boolean finish(Outcome outcome) {
            return finish(outcome, "");
        }

        private String completionDetail(DoomGame.Telemetry now) {
            if (!active.map.equals(now.completedMap)
                    || now.completedReason == null || now.completedReason.isEmpty()) return "";
            return "Kills " + now.completedKills + "/" + now.completedTotalKills
                    + " · Items " + now.completedItems + "/" + now.completedTotalItems
                    + " · Secrets " + now.completedSecrets + "/" + now.completedTotalSecrets
                    + " · " + now.completedReason;
        }

        private boolean finish(Outcome outcome, String completionDetail) {
            OpenAttempt finished = active;
            active = null;
            if (finished == null || (outcome == Outcome.ABANDONED && !finished.hasProgress())) {
                return false;
            }
            recent.addFirst(new Attempt(finished.map, outcome, finished.kills, finished.secrets,
                    finished.deaths, finished.wallMs / 1000L, finished.gameTics / TICS_PER_SECOND,
                    completionDetail));
            if (recent.size() > MAX_ATTEMPTS) recent.removeLast();
            return true;
        }

        public synchronized void flush() {
            flushLocked();
        }

        private void flushLocked() {
            lastFlushElapsedMs = SystemClock.elapsedRealtime();
            if (!dirty || prefs == null) return;

            long wallMs = pendingWallMs + prefs.getLong("play_remainder_ms", 0L);
            long gameTics = pendingGameTics + prefs.getLong("game_remainder_tics", 0L);
            SharedPreferences.Editor edit = prefs.edit()
                    .putLong("total_kills", prefs.getLong("total_kills", 0L) + pendingKills)
                    .putLong("total_deaths", prefs.getLong("total_deaths", 0L) + pendingDeaths)
                    .putLong("levels_completed", prefs.getLong("levels_completed", 0L) + pendingLevels)
                    .putLong("secrets_found", prefs.getLong("secrets_found", 0L) + pendingSecrets)
                    .putLong("play_seconds", prefs.getLong("play_seconds", 0L) + wallMs / 1000L)
                    .putLong("game_seconds", prefs.getLong("game_seconds", 0L) + gameTics / TICS_PER_SECOND)
                    .putLong("play_remainder_ms", wallMs % 1000L)
                    .putLong("game_remainder_tics", gameTics % TICS_PER_SECOND)
                    .putString(ATTEMPTS, writeAttempts(recent))
                    .putString(CURSOR, writeCursor());
            if (bestKills > prefs.getLong("best_kills", 0L)) {
                edit.putLong("best_kills", bestKills).putString("best_kills_map", bestMap);
            }
            edit.apply();
            pendingKills = pendingDeaths = pendingLevels = pendingSecrets = 0L;
            pendingWallMs = pendingGameTics = 0L;
            dirty = false;
        }

        public synchronized void discardPending() {
            discardPendingLocked();
        }

        private void discardPendingLocked() {
            pendingKills = pendingDeaths = pendingLevels = pendingSecrets = 0L;
            pendingWallMs = pendingGameTics = bestKills = 0L;
            bestMap = null;
            prev = null;
            active = null;
            lastSampleElapsedMs = lastFlushElapsedMs = -1;
            dirty = false;
        }

        /** Persist the baseline in the same preference edit as the totals it represents. */
        private String writeCursor() {
            if (prev == null) return "";
            String value = storedField(prev.map) + "\t" + prev.epoch + "\t" + prev.levelTime
                    + "\t" + prev.kills + "\t" + prev.secrets + "\t" + prev.deaths
                    + "\t" + prev.levelsCompleted + "\t" + prev.restarts + "\t" + prev.health
                    + "\t" + prev.gameState;
            if (active == null) return value;
            return value + "\t" + active.kills + "\t" + active.secrets + "\t" + active.deaths
                    + "\t" + active.wallMs + "\t" + active.gameTics;
        }

        private void restoreCursor(String saved) {
            String[] fields = saved.split("\t", -1);
            if ((fields.length != 10 && fields.length != 15) || fields[0].isEmpty()) return;
            try {
                DoomGame.Telemetry baseline = new DoomGame.Telemetry();
                baseline.map = fields[0];
                baseline.epoch = Long.parseLong(fields[1]);
                baseline.levelTime = Integer.parseInt(fields[2]);
                baseline.kills = Integer.parseInt(fields[3]);
                baseline.secrets = Integer.parseInt(fields[4]);
                baseline.deaths = Integer.parseInt(fields[5]);
                baseline.levelsCompleted = Integer.parseInt(fields[6]);
                baseline.restarts = Integer.parseInt(fields[7]);
                baseline.health = Integer.parseInt(fields[8]);
                baseline.gameState = Integer.parseInt(fields[9]);
                if (fields.length == 15) {
                    OpenAttempt attempt = new OpenAttempt(baseline.map);
                    attempt.kills = nonnegative(fields[10]);
                    attempt.secrets = nonnegative(fields[11]);
                    attempt.deaths = nonnegative(fields[12]);
                    attempt.wallMs = nonnegative(fields[13]);
                    attempt.gameTics = nonnegative(fields[14]);
                    active = attempt;
                }
                prev = baseline;
            } catch (IllegalArgumentException ignored) {
                // Resume from the next observed sample if the saved cursor cannot be read.
            }
        }

        public synchronized long pendingKills() { return pendingKills; }
        public synchronized long pendingWallMs() { return pendingWallMs; }
        public synchronized long pendingGameTics() { return pendingGameTics; }
        public synchronized boolean hasBaseline() { return prev != null; }
    }
}
