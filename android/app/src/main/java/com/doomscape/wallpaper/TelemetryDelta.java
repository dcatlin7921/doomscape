package com.doomscape.wallpaper;

/** Interprets the engine header consistently for the feed and the stats ledger. */
public final class TelemetryDelta {
    private static final int LEVEL = 0;
    private static final int INTERMISSION = 1;
    private static final int FINALE = 2;

    private TelemetryDelta() {}

    public static boolean isReset(DoomGame.Telemetry prev, DoomGame.Telemetry now) {
        if (prev == null || now == null) return false;
        return (prev.epoch > 0 && now.epoch > 0 && now.epoch != prev.epoch)
                || now.deaths < prev.deaths || now.levelsCompleted < prev.levelsCompleted
                || now.restarts < prev.restarts;
    }

    static boolean hasMap(DoomGame.Telemetry sample) {
        return sample != null && sample.map != null && !sample.map.isEmpty();
    }

    static boolean inLevel(DoomGame.Telemetry sample) {
        return hasMap(sample) && (sample.gameState == LEVEL || sample.gameState == -1);
    }

    static boolean inExit(DoomGame.Telemetry sample) {
        return sample.gameState == INTERMISSION || sample.gameState == FINALE;
    }

    public static boolean isNewLevel(DoomGame.Telemetry prev, DoomGame.Telemetry now) {
        return hasMap(prev) && hasMap(now) && !prev.map.equals(now.map);
    }

    static boolean respawned(DoomGame.Telemetry prev, DoomGame.Telemetry now) {
        return inLevel(prev) && inLevel(now) && !isNewLevel(prev, now) && now.health > 0
                && (prev.health <= 0 || now.deaths > prev.deaths);
    }

    static boolean startsAttempt(DoomGame.Telemetry prev, DoomGame.Telemetry now) {
        return inLevel(now) && (!inLevel(prev) || isNewLevel(prev, now)
                || now.restarts > prev.restarts || respawned(prev, now)
                || now.levelTime < prev.levelTime || now.kills < prev.kills
                || now.secrets < prev.secrets);
    }

    static boolean isFreshAttempt(DoomGame.Telemetry prev, DoomGame.Telemetry now) {
        // A rewind alone might be a restored save. Explicit restarts, respawns and
        // normal map transitions give us a zero origin for the incoming counters.
        return now.restarts > prev.restarts || respawned(prev, now) || inExit(prev)
                || (inLevel(prev) && isNewLevel(prev, now));
    }

    /** The first kill and each new group of ten raw kills get a feed line. */
    public static int killMilestone(int lastBand, int kills, boolean newAttempt) {
        int band = kills / 10;
        return kills > 0 && band > (newAttempt ? -1 : lastBand) ? band : -1;
    }
}
