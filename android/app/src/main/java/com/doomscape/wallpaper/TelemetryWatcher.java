package com.doomscape.wallpaper;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** Turns shared frame-header samples into the wallpaper event feed and recent history. */
public final class TelemetryWatcher {

    private static final String TAG = "DoomScape";

    /** How long an event stays on screen. */
    public static final long EVENT_TTL_MS = 4000L;

    /** Hard cap so a long quiet period cannot grow the deque without bound. */
    private static final int MAX_EVENTS = 12;

    /** Sampling period. 500 ms halves the worst-case latency of a kill
     *  relative to the HUD's existing 1 Hz read, at negligible cost: the
     *  header is one page of a mapping that is already resident. */
    private static final long SAMPLE_MS = 500L;

    /**
     * What happened.
     *
     * The ordering matters: everything below SALIENT_THRESHOLD is ambient, and
     * gets less of the screen for less time. A feed that says three near-identical
     * things a second trains the user to ignore it, which wastes the whole
     * telemetry layer — so kills and item pickups are quiet, and a death or a
     * completed level is not.
     */
    public enum Kind {
        ITEM, ARMOR, DAMAGE, KILL, INFO, SECRET, DEATH, LEVEL_DONE;

        /** True when this deserves a plate, motion and the full dwell time. */
        public boolean salient() {
            return this == DEATH || this == LEVEL_DONE || this == SECRET;
        }
    }

    /** One feed line, with the wall-clock time it was observed. */
    public static final class Event {
        public final Kind kind;
        public final String text;
        public final long atMs;

        public Event(Kind kind, String text, long atMs) {
            this.kind = kind;
            this.text = text;
            this.atMs = atMs;
        }

        /** True once the event is older than the fade window. */
        public boolean expired(long nowMs) {
            return nowMs - atMs > EVENT_TTL_MS;
        }
    }

    public interface Listener {
        /** Called on the polling thread with every event that just happened. */
        void onEvent(Event event);
    }

    /**
     * Receives every non-null sample, before any diffing.
     *
     * Stats accumulates from this so the two consumers share one read of the
     * header per tick rather than opening the mapping twice.
     */
    public interface SampleListener {
        void onSample(DoomGame.Telemetry sample);
    }

    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static final List<TelemetryWatcher> viewers = new ArrayList<>();
    private static final Deque<Event> history = new ArrayDeque<>();
    private static final Deque<Event> pending = new ArrayDeque<>();
    private static final long FLUSH_DELAY_MS = 2000L;
    private static final Executor writer = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "DoomScapeFeed");
        thread.setDaemon(true);
        return thread;
    });

    private static DoomGame.Telemetry prev;
    private static int lastKillBand = -1;
    private static int lastThreat;
    private static boolean historyLoaded;
    private static boolean writing;

    private Listener listener;
    private SampleListener sampleListener;

    private static final Runnable poll = new Runnable() {
        @Override
        public void run() {
            sample();
            if (!viewers.isEmpty()) handler.postDelayed(this, SAMPLE_MS);
        }
    };
    private static final Runnable flush = TelemetryWatcher::persistPending;

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setSampleListener(SampleListener listener) {
        sampleListener = listener;
    }

    public void start() {
        if (viewers.contains(this)) return;
        loadHistory(DoomEngine.getAppContext());
        viewers.add(this);
        if (viewers.size() == 1) {
            handler.post(poll);
            if (!pending.isEmpty()) persistPending();
        }
    }

    public void stop() {
        if (!viewers.remove(this)) return;
        if (viewers.isEmpty()) {
            handler.removeCallbacks(poll);
            prev = null;
            lastKillBand = -1;
            lastThreat = 0;
        }
        handler.removeCallbacks(flush);
        persistPending();
    }

    /** Snapshot of the events still inside the fade window. */
    public List<Event> activeEvents(long nowMs) {
        return eventsSince(nowMs, EVENT_TTL_MS, MAX_EVENTS);
    }

    /** Read one sample and emit whatever changed since the previous one. */
    private static void sample() {
        DoomGame.Telemetry now = DoomGame.get().readTelemetry();
        if (now == null) return;

        for (TelemetryWatcher viewer : viewers) {
            SampleListener listener = viewer.sampleListener;
            if (listener != null) listener.onSample(now);
        }

        if (!TelemetryDelta.hasMap(now)) return;
        if (prev == null) {
            prev = now;
            lastKillBand = now.kills > 0 ? now.kills / 10 : -1;
            return;
        }

        if (TelemetryDelta.isReset(prev, now)) {
            DiagLog.i(TAG, "telemetry reset detected (engine restarted); re-baselining");
            prev = now;
            lastKillBand = now.kills > 0 ? now.kills / 10 : -1;
            lastThreat = 0;
            emit(Kind.INFO, "new session");
            return;
        }

        boolean newLevel = TelemetryDelta.isNewLevel(prev, now);
        boolean newAttempt = TelemetryDelta.startsAttempt(prev, now);
        boolean freshAttempt = newAttempt && TelemetryDelta.isFreshAttempt(prev, now);
        if (newAttempt) {
            lastKillBand = freshAttempt || now.kills <= 0 ? -1 : now.kills / 10;
            lastThreat = 0;
        }
        int baseKills = freshAttempt ? 0 : prev.kills;
        int baseSecrets = freshAttempt ? 0 : prev.secrets;
        int baseItems = newAttempt ? now.items : prev.items;

        if (now.levelsCompleted > prev.levelsCompleted) {
            int n = now.levelsCompleted - prev.levelsCompleted;
            boolean attributed = n == 1 && now.restarts == prev.restarts
                    && (!newLevel || now.deaths == prev.deaths);
            String where = attributed ? prev.map : "level";
            emit(Kind.LEVEL_DONE, where + " FINISHED" + (n > 1 ? " x" + n : ""));
        }

        if (now.deaths > prev.deaths) {
            int n = now.deaths - prev.deaths;
            emit(Kind.DEATH, "bot died" + (n > 1 ? " x" + n : "")
                    + (newLevel ? "" : " on " + now.map));
        }

        boolean sampleProgress = (!newAttempt || freshAttempt)
                && (TelemetryDelta.inLevel(now) || (!newLevel && TelemetryDelta.inExit(now)));
        if (sampleProgress && now.kills > baseKills) {
            int band = TelemetryDelta.killMilestone(lastKillBand, now.kills, newAttempt);
            if (band >= 0) {
                lastKillBand = band;
                emit(Kind.KILL, now.kills + (now.kills == 1 ? " kill" : " kills"));
            }
        }

        if (sampleProgress && now.secrets > baseSecrets) {
            emit(Kind.SECRET, "secret found (" + now.secrets + ")");
        }

        /*
         * Items are suppressed unless the owned-weapons or keys bitmask changed.
         * A raw count increment fires for every shell box and medikit, which is
         * noise; a new weapon or key is an event.
         */
        if (now.items > baseItems) {
            if (now.weaponsOwned != prev.weaponsOwned || now.keys != prev.keys) {
                emit(Kind.ITEM, "new equipment (" + now.items + ")");
            }
        }

        // Health and armour are per-life, so they are never part of the reset
        // test. Damage requires the bot to still be alive: a death shows up as
        // health 0 followed by a respawn at 100, and reporting both would be
        // noise on top of the DEATH event.
        if (!newAttempt && now.health > 0 && now.health < prev.health) {
            int lost = prev.health - now.health;
            /* Name the attacker when the engine knows it: "HIT BY A CACODEMON"
             * reads as a scene, where "took 12 damage" reads as a number. */
            String who = now.damageSource == null || now.damageSource.isEmpty()
                    ? "" : " by " + now.damageSource.toUpperCase(java.util.Locale.US);
            emit(Kind.DAMAGE, "took " + lost + " damage" + who);
        }

        /* Surrounded is a state worth naming once, not once per monster. */
        int threat = now.botThreatCount;
        if (threat >= 3 && lastThreat < 3) {
            emit(Kind.DAMAGE, "SURROUNDED by " + threat);
        }
        lastThreat = threat;

        if (!newAttempt && now.armor > prev.armor) {
            emit(Kind.ARMOR, "armour " + prev.armor + " -> " + now.armor);
        }

        if (newLevel && TelemetryDelta.inLevel(now)) {
            emit(Kind.INFO, "entering " + now.map);
        }

        prev = now;
    }

    private static void emit(Kind kind, String text) {
        Event event = new Event(kind, text, System.currentTimeMillis());
        history.addLast(event);
        while (history.size() > FeedRing.MAX_LINES) history.removeFirst();
        pending.addLast(event);
        while (pending.size() > FeedRing.MAX_LINES) pending.removeFirst();
        if (pending.size() == 1) handler.postDelayed(flush, FLUSH_DELAY_MS);

        for (TelemetryWatcher viewer : viewers) {
            Listener listener = viewer.listener;
            if (listener != null) listener.onEvent(event);
        }
    }

    private static void persistPending() {
        Context ctx = DoomEngine.getAppContext();
        if (writing || pending.isEmpty() || ctx == null) return;
        List<Event> batch = new ArrayList<>(pending);
        java.io.File file = FeedRing.fileIn(ctx.getFilesDir());
        writing = true;
        writer.execute(() -> {
            boolean saved = FeedRing.append(file, batch);
            handler.post(() -> {
                writing = false;
                if (saved) pending.removeAll(batch);
                if (!pending.isEmpty()) {
                    handler.removeCallbacks(flush);
                    if (saved && viewers.isEmpty()) persistPending();
                    else if (!viewers.isEmpty()) handler.postDelayed(flush, FLUSH_DELAY_MS);
                }
            });
        });
    }

    private static void loadHistory(Context ctx) {
        if (ctx == null || historyLoaded) return;
        historyLoaded = true;
        for (Event event : FeedRing.read(FeedRing.fileIn(ctx.getFilesDir()))) {
            if (isValidKillCount(event)) history.addLast(event);
        }
        while (history.size() > FeedRing.MAX_LINES) history.removeFirst();
    }

    /** The most recent events in the settings window, oldest first. */
    public static List<Event> restore(Context ctx, long nowMs) {
        loadHistory(ctx);
        return eventsSince(nowMs, FeedRing.RESTORE_WINDOW_MS, MAX_EVENTS);
    }

    private static List<Event> eventsSince(long nowMs, long ageMs, int max) {
        List<Event> events = new ArrayList<>();
        for (Event event : history) {
            if (event.atMs >= nowMs - ageMs && event.atMs <= nowMs) events.add(event);
        }
        if (events.size() > max) {
            events = new ArrayList<>(events.subList(events.size() - max, events.size()));
        }
        return events;
    }

    /** The last recorded event, including events waiting for the disk flush. */
    public static Event mostRecent(Context ctx) {
        loadHistory(ctx);
        return history.peekLast();
    }

    private static boolean isValidKillCount(Event event) {
        // Older builds saved percentages calculated from raw counts.
        return event.kind != Kind.KILL || !event.text.contains("%");
    }

    /**
     * A short human age for an event: "just now", "4m ago", "3h ago".
     *
     * Lives here rather than at the call site because two surfaces now show feed
     * history and an age rendered two ways is the kind of difference a reader
     * notices before they notice the events themselves.
     */
    public static String describeAge(long atMs, long nowMs) {
        long age = nowMs - atMs;
        if (age < 0) return "just now";              // clock skew: not the future
        long secs = age / 1000L;
        if (secs < 45) return "just now";
        long mins = secs / 60L;
        if (mins < 60) return mins + "m ago";
        long hours = mins / 60L;
        if (hours < 24) return hours + "h ago";
        return (hours / 24L) + "d ago";
    }
}
