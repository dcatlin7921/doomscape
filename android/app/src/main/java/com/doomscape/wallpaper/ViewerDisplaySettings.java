package com.doomscape.wallpaper;

import android.os.Handler;
import android.os.Looper;

import java.util.LinkedHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** Serializes render settings for the one engine shared by the visible viewers. */
final class ViewerDisplaySettings {
    static final int EDITOR = 1;
    static final int PICKER = 2;
    static final int WALLPAPER = 3;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Executor ENGINE = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "doom-runtime-settings");
        thread.setDaemon(true);
        return thread;
    });
    private static final long DEBOUNCE_MS = 200L;
    private static final long RETRY_MS = 250L;
    private static final LinkedHashMap<Object, Request> viewers = new LinkedHashMap<>();
    private static final Runnable APPLY = ViewerDisplaySettings::apply;
    private static volatile Request active;
    private static long resumeTime = -1;
    private static int acknowledgedCap = -1;
    private static int acknowledgedFov = -1;
    private static boolean applying;
    private static boolean failureLogged;

    private ViewerDisplaySettings() {}

    /** Calls that change ownership all run on the main looper. */
    static void update(Object owner, int priority, int cap, int fov) {
        Request previous = viewers.get(owner);
        if (previous != null && previous.priority == priority
                && previous.cap == cap && previous.fov == fov) return;
        viewers.put(owner, new Request(owner, priority, cap, fov));
        chooseOwner();
    }

    static void remove(Object owner) {
        if (viewers.remove(owner) != null) chooseOwner();
    }

    static boolean controlsEngine(Object owner) {
        Request current = active;
        return current != null && current.owner == owner;
    }

    static void reapply() {
        schedule(0);
    }

    private static void chooseOwner() {
        Request selected = null;
        for (Request request : viewers.values()) {
            if (selected == null || selected.priority < request.priority) selected = request;
        }
        if (active == selected) return;
        active = selected;
        schedule(DEBOUNCE_MS);
    }

    private static void schedule(long delay) {
        MAIN.removeCallbacks(APPLY);
        if (active != null) MAIN.postDelayed(APPLY, delay);
    }

    private static boolean ready(DoomGame game, long resume) {
        return game.isEngineStarted() && game.isScreenOn() && !game.isAppSuspended()
                && resume > 0 && resume >= game.getStartRequestedAtMs()
                && resume == game.getLastResumeMs();
    }

    private static void apply() {
        Request request = active;
        if (request == null || applying) return;
        DoomGame game = DoomGame.get();
        long resume = game.getLastResumeMs();
        if (!ready(game, resume)) {
            if (game.isScreenOn()) schedule(game.isEngineStarted() ? RETRY_MS : 1000L);
            return;
        }
        if (resume != resumeTime) {
            resumeTime = resume;
            acknowledgedCap = -1;
            acknowledgedFov = -1;
        }
        boolean changeCap = request.cap != acknowledgedCap;
        boolean changeFov = request.fov != acknowledgedFov;
        if (!changeCap && !changeFov) {
            schedule(1000L);
            return;
        }
        applying = true;
        ENGINE.execute(() -> {
            boolean capOk = !changeCap || (active == request && ready(game, resume)
                    && game.sendCommand("render " + request.cap + "\n"));
            boolean fovOk = !changeFov || (active == request && ready(game, resume)
                    && game.sendCommand("fov " + request.fov + "\n"));
            MAIN.post(() -> {
                applying = false;
                if (capOk) acknowledgedCap = request.cap;
                if (fovOk) acknowledgedFov = request.fov;
                if (active == request && (!capOk || !fovOk) && !failureLogged) {
                    DiagLog.w("DoomDisplay", "runtime settings pending engine acknowledgment");
                    failureLogged = true;
                } else if (capOk && fovOk) {
                    failureLogged = false;
                }
                schedule(active == request ? RETRY_MS : 0);
            });
        });
    }

    private static final class Request {
        final Object owner;
        final int priority;
        final int cap;
        final int fov;

        Request(Object owner, int priority, int cap, int fov) {
            this.owner = owner;
            this.priority = priority;
            this.cap = cap;
            this.fov = fov;
        }
    }
}
