package com.doomscape.wallpaper;

import android.content.Context;
import android.content.pm.PackageInfo;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The one description of "what state was the app in", as text.
 *
 * WHY IT IS ONE CLASS
 *
 * There are three places that want this: a crash report, the diagnostics export,
 * and the header-inspector dialog. Written separately they would be three
 * descriptions of the same state, and this project has already paid for that
 * mistake once — four hand-written copies of the frame-header offsets, only one
 * of them guarded, which is how the offset-drift bug happened. The offsets were
 * fixed by generating them; this is the same move for state description.
 *
 * So every surface that reports state calls {@link #build}. If a field is worth
 * reporting, it is reported identically everywhere.
 *
 * A dump is bounded: the log tail is capped, and no section can grow without
 * limit. A diagnostic that is too large to share is not a diagnostic.
 */
public final class DiagSnapshot {

    /** Log lines included in a dump. Enough to cover a failure, small enough to share. */
    public static final int LOG_TAIL_LINES = 150;
    private static final String DAMAGE_REPLY = "OK damagehistory\t";
    private static long lastDamageRequestMs = -30_000L;
    private static volatile String lastDamageHistory;

    private DiagSnapshot() {}

    /** Full state dump. Never throws; a failing section says so and continues. */
    public static String build(Context ctx) {
        StringBuilder sb = new StringBuilder(4096);

        section(sb, "DoomScape diagnostics");
        sb.append("generated: ").append(timestamp()).append('\n');
        sb.append("version:   ").append(versionName(ctx)).append('\n');
        sb.append("device:    ").append(deviceLine()).append('\n');
        sb.append("process:   pid=").append(android.os.Process.myPid())
          .append(" uptime=").append(android.os.SystemClock.elapsedRealtime() / 1000L)
          .append("s\n");

        engineState(ctx, sb);
        appIntent(ctx, sb);
        frameHeader(sb);
        damageHistory(sb);
        resources(ctx, sb);
        settings(ctx, sb);
        logTail(sb);

        return sb.toString();
    }

    /** Refresh on a worker. A missed reply leaves the last successful capture available. */
    static void refreshDamageHistory(boolean explicit) {
        DoomGame game = DoomGame.get();
        if (!game.isEngineStarted()) return;
        long now = android.os.SystemClock.elapsedRealtime();
        synchronized (DiagSnapshot.class) {
            if (!explicit && now - lastDamageRequestMs < 30_000L) return;
            lastDamageRequestMs = now;
        }
        long epoch = game.getEpoch();
        // The engine keeps a single newline at the end of the bounded reply.
        String reply = game.sendCommandLong("damagehistory\n", 16_384);
        if (reply == null || !reply.startsWith(DAMAGE_REPLY) || reply.length() >= 16_384
                || epoch != game.getEpoch()) return;
        lastDamageHistory = "Captured " + timestamp() + ", engine epoch " + epoch + '\n'
                + reply.substring(DAMAGE_REPLY.length()).replace('\t', '\n') + '\n';
    }

    private static void damageHistory(StringBuilder sb) {
        section(sb, "Damage and deaths");
        String history = lastDamageHistory;
        sb.append(history == null ? "No engine damage history captured.\n" : history);
    }

    /**
     * Just the engine-state section, as a standalone block.
     *
     * Exposed so the header inspector can show the same text rather than a
     * second rendering of the same fields. If a field is worth showing in one
     * place it is worth showing identically in the other — this project has
     * already paid once for two copies of one contract drifting apart.
     */
    public static String engineStateText(Context ctx) {
        StringBuilder sb = new StringBuilder(1024);
        engineState(ctx, sb);
        return sb.toString();
    }

    /** Just the decoded frame-header section, as a standalone block. */
    public static String frameHeaderText() {
        StringBuilder sb = new StringBuilder(1024);
        frameHeader(sb);
        return sb.toString();
    }

    // ---- sections ---------------------------------------------------------

    /**
     * The shareable bundle: the state dump plus every retained crash report.
     *
     * One self-contained file on purpose. A report that requires the recipient
     * to also fetch a second file is a report that arrives incomplete, and the
     * usual recipient here is a developer reading a message, not a tool.
     *
     * Bounded: report text stops at {@link #MAX_EXPORT_CHARS} with a note, so a
     * pathological history cannot produce a file that is awkward to send.
     */
    public static String buildExport(Context ctx) {
        StringBuilder sb = new StringBuilder(8192);
        sb.append(build(ctx));

        section(sb, "Engine output captured at exit");
        try {
            String tail = DoomEngine.nativeEngineLogTail();
            sb.append(tail == null || tail.isEmpty()
                    ? "(nothing captured)\n"
                    : tail);
        } catch (Throwable t) {
            sb.append("(unavailable: ").append(t.getClass().getSimpleName()).append(")\n");
        }

        section(sb, "Crash reports");
        try {
            List<java.io.File> crashes = CrashRecorder.list(ctx);
            if (crashes.isEmpty()) {
                sb.append("(none on file)\n");
            } else {
                for (java.io.File f : crashes) {
                    if (sb.length() > MAX_EXPORT_CHARS) {
                        sb.append("\n(bundle truncated at ")
                          .append(MAX_EXPORT_CHARS).append(" characters; ")
                          .append("older reports omitted)\n");
                        break;
                    }
                    sb.append("\n--- ").append(f.getName()).append(" ---\n");
                    String text = CrashRecorder.read(f);
                    sb.append(text == null ? "(unreadable)" : text);
                }
            }
        } catch (Throwable t) {
            sb.append("(crash reports unavailable: ").append(t.getClass().getSimpleName())
              .append(")\n");
        }
        return sb.toString();
    }

    /** Ceiling on a shared bundle, in characters. */
    public static final int MAX_EXPORT_CHARS = 256 * 1024;

    private static void engineState(Context ctx, StringBuilder sb) {
        section(sb, "Engine state");
        try {
            DoomGame g = DoomGame.get();
            EngineHealth h = EngineHealth.observe(ctx, g.isEngineStarted(),
                    g.getStartRequestedAtMs(), g.getLastFrameError());
            sb.append("started:      ").append(g.isEngineStarted()).append('\n');
            sb.append("health:       ").append(h.describe()).append('\n');
            sb.append("health code:  ").append(h.state).append('\n');
            sb.append("epoch:        ").append(g.getEpoch()).append('\n');
            sb.append("frame id:     ").append(g.peekFrameId()).append('\n');
            sb.append("has frame:    ").append(g.hasFrame()).append('\n');
            sb.append("writer idle:  ").append(g.getWriterIdleMs()).append(" ms\n");
            /*
             * A request and a measurement, labelled as such. These used to be
             * printed as bare numbers, which invited reading the 120 fps
             * presentation CEILING as though it were an achieved rate and the
             * last cached reading as though it were current.
             */
            long age = g.getFpsAgeMs();
            boolean stale = g.isRateStale();
            int requested = Settings.getTargetFps(ctx);
            Settings.FramePacing pacing = DoomWallpaperService.getWallpaperPacing(ctx, requested);
            sb.append("requested wallpaper fps: ").append(requested).append('\n');
            sb.append("effective wallpaper fps cap: ").append(pacing.viewCap);
            if (!pacing.reason.isEmpty()) sb.append(" (").append(pacing.reason).append(')');
            sb.append('\n');
            sb.append("engine fps:    ")
              .append(g.isAppSuspended() ? "Paused (engine is not rendering)"
                      : stale ? "unknown (no recent measurement)"
                              : DiagSampler.fpsText(g.getEngineFps()))
              .append('\n');
            sb.append("wallpaper fps: ").append(DiagSampler.fpsText(DoomWallpaperService.getWallpaperFps())).append('\n');
            sb.append("picker fps:    ").append(DiagSampler.fpsText(DoomWallpaperService.getPickerFps())).append('\n');
            sb.append("preview fps:   ").append(DiagSampler.fpsText(WallpaperEditorActivity.getPreviewFps())).append('\n');
            sb.append("measured age:  ").append(age < 0 ? "never" : (age + " ms")).append('\n');
            sb.append("last frame error: ").append(nullToDash(g.getLastFrameError()))
              .append(" (age ").append(g.getLastFrameErrorAgeMs()).append(" ms)\n");
            sb.append("faults:       ").append(EngineHealth.faultsThisWindow(ctx))
              .append(" this hour, ").append(EngineHealth.faultCount(ctx))
              .append(" total, breaker=").append(EngineHealth.breakerTripped(ctx)).append('\n');
            sb.append("engine errors: ").append(engineFaultSummary())
              .append('\n');
            sb.append("log:          ").append(DiagLog.stats()).append('\n');
        } catch (Throwable t) {
            sb.append("engine state unavailable: ").append(DiagLog.stackTrace(t)).append('\n');
        }
    }

    /**
     * What the app itself decided, as distinct from what the engine last said.
     *
     * Added after a debate over a field report could not settle whether the
     * engine had stalled or been paused: the bundle carried only the engine's
     * last published word, and a paused engine publishes nothing. These four
     * fields make the difference explicit, and none of them existed before.
     */
    private static void appIntent(Context ctx, StringBuilder sb) {
        section(sb, "App intent");
        try {
            DoomGame g = DoomGame.get();
            sb.append("app suspended:  ").append(g.isAppSuspended()).append('\n');
            sb.append("pause reason:   ").append(g.getLastPauseReason()).append('\n');
            sb.append("viewers:        ").append(g.getViewerCount()).append('\n');
            sb.append("screen on:      ").append(g.isScreenOn()).append('\n');
            sb.append("last resume:    ").append(g.getLastResumeMs() == 0 ? "never"
                    : ((android.os.SystemClock.elapsedRealtime() - g.getLastResumeMs()) / 1000L)
                      + "s ago").append('\n');
        } catch (Throwable t) {
            sb.append("app intent unavailable: ").append(DiagLog.stackTrace(t)).append('\n');
        }
    }

    /**
     * The decoded frame header.
     *
     * Kept whole rather than "the fields we currently use", because the
     * questions worth asking are usually about a field nobody has looked at yet:
     * the red/blue investigation in this project turned on exactly that.
     */
    private static void frameHeader(StringBuilder sb) {
        section(sb, "Frame header");
        try {
            DoomGame.Telemetry t = DoomGame.get().readTelemetry();
            if (t == null) {
                sb.append("(no decodable header)\n");
                return;
            }
            kv(sb, "map", t.map);
            kv(sb, "health", t.health);
            kv(sb, "armor", t.armor);
            kv(sb, "kills", t.kills);
            kv(sb, "items", t.items);
            kv(sb, "secrets", t.secrets);
            kv(sb, "deaths", t.deaths);
            kv(sb, "levels_completed", t.levelsCompleted);
            kv(sb, "leveltime (tics)", t.levelTime);
            kv(sb, "weapon", t.weapon);
            kv(sb, "paused", t.paused);
            kv(sb, "suspended", t.suspended);
            kv(sb, "native render cap", DiagSampler.fpsText(t.renderFps > 0 ? t.renderFps : -1));
            kv(sb, "native FOV", t.fov > 0 ? t.fov + "°" : "unavailable");
            kv(sb, "epoch", t.epoch);
            kv(sb, "writer idle ms", t.writerIdleMs);
            kv(sb, "bot", t.bot);
            kv(sb, "bot stance", t.botStance);
            kv(sb, "bot search stage", t.botSearchStage);
            kv(sb, "bot search tics", t.botSearchTics);
            kv(sb, "bot target present", t.botTargetPresent);
            kv(sb, "bot threat count", t.botThreatCount);
            kv(sb, "restarts", t.restarts);
            kv(sb, "replans", t.replans);
            kv(sb, "damage source", t.damageSource);
            kv(sb, "position", t.posX + "," + t.posY + " angle " + t.angle);
            kv(sb, "weapons owned", t.weaponsOwned);
            kv(sb, "keys", t.keys);
            kv(sb, "pixel aspect", t.pixelAspectNum + ":" + t.pixelAspectDen);
        } catch (Throwable t) {
            sb.append("header unavailable: ").append(DiagLog.stackTrace(t)).append('\n');
        }
    }

    private static void resources(Context ctx, StringBuilder sb) {
        section(sb, "Resources");
        try {
            sb.append("process: ").append(DiagResources.processSummary()).append('\n');
            sb.append("device:  ").append(DiagResources.deviceSummary(ctx)).append('\n');
        } catch (Throwable t) {
            sb.append("resources unavailable: ").append(DiagLog.stackTrace(t)).append('\n');
        }
    }

    private static void settings(Context ctx, StringBuilder sb) {
        section(sb, "Settings");
        try {
            sb.append("display=").append(Settings.getDisplayMode(ctx))
              .append(" fps=").append(Settings.getTargetFps(ctx))
              .append(" resolution=")
              .append(Settings.resolutionLabel(Settings.getResolutionIndex(ctx)))
              .append(" speed=").append(Settings.getBotSpeed(ctx)).append("%\n");
            sb.append("hud=").append(Settings.isHudEnabled(ctx))
              .append(" feed=").append(Settings.isFeedEnabled(ctx))
              .append(" performanceOverlay=").append(Settings.isPerformanceOverlayEnabled(ctx))
              .append(" lockscreen=").append(Settings.isLockScreenOverlayEnabled(ctx)).append('\n');
            WadLibrary.Selection selectedWad = WadLibrary.getSelected(ctx);
            sb.append("skill=").append(Settings.getSkill(ctx))
              .append(" campaign=").append(selectedWad == null ? "unknown"
                      : Settings.getCampaignStart(ctx, selectedWad.id, selectedWad.maps))
              .append(" wad=").append(selectedWad == null ? "unknown" : selectedWad.id)
              .append('\n');
            sb.append("diag level=").append(DiagLogCore.levelName(Settings.getDiagLevel(ctx)))
              .append(" sample=").append(Settings.getDiagSampleSeconds(ctx)).append("s\n");
        } catch (Throwable t) {
            sb.append("settings unavailable: ").append(DiagLog.stackTrace(t)).append('\n');
        }
    }

    private static void logTail(StringBuilder sb) {
        section(sb, "Recent log (last " + LOG_TAIL_LINES + " entries)");
        try {
            List<DiagLog.Entry> entries = DiagLog.tail(LOG_TAIL_LINES);
            if (entries.isEmpty()) {
                sb.append("(empty — either a clean start or the log is not being written; ")
                  .append(DiagLog.stats()).append(")\n");
                return;
            }
            for (DiagLog.Entry e : entries) {
                sb.append(clockTime(e.wallMs)).append(' ')
                  .append(e.levelName()).append(' ')
                  .append(e.tag).append(": ").append(e.message).append('\n');
            }
        } catch (Throwable t) {
            sb.append("log unavailable: ").append(DiagLog.stackTrace(t)).append('\n');
        }
    }

    // ---- helpers ----------------------------------------------------------

    /**
     * What the engine itself has said, or why that is unknown.
     *
     * Three distinct answers, kept distinct on purpose: an engine that has said
     * nothing, an engine whose capture is unavailable (a stale native library),
     * and an engine that complained. Collapsing the middle case into the first
     * would make a broken instrument look like a quiet engine.
     */
    private static String engineFaultSummary() {
        if (!EngineFaults.isAvailable()) {
            return "capture unavailable (native library lacks the entry points)";
        }
        if (EngineFaults.hasExited()) {
            String last = EngineFaults.lastError();
            return "engine thread has EXITED; last error: "
                    + (last == null ? "(none captured)" : last);
        }
        String last = EngineFaults.lastError();
        return last == null ? "none reported" : last;
    }

    /** True for settings whose getters may not exist; kept separate for clarity. */
    private static void kv(StringBuilder sb, String name, Object value) {
        sb.append("  ").append(name).append(" = ").append(value).append('\n');
    }

    private static void section(StringBuilder sb, String title) {
        sb.append('\n').append("== ").append(title).append(" ==\n");
    }

    private static String nullToDash(String s) {
        return (s == null || s.isEmpty()) ? "-" : s;
    }

    private static String timestamp() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
    }

    private static String clockTime(long wallMs) {
        return new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date(wallMs));
    }

    /** App versionName, or "?" — read from the APK, not a constant. */
    public static String versionName(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.versionName + " (" + pi.versionCode + ")";
        } catch (Throwable t) {
            return "?";
        }
    }

    /** Manufacturer, model, Android release and API level, and the primary ABI. */
    private static String deviceLine() {
        String abi = "?";
        try {
            String[] abis = android.os.Build.SUPPORTED_ABIS;
            if (abis != null && abis.length > 0) abi = abis[0];
        } catch (Throwable ignored) {
            // Leave "?".
        }
        return android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                + " / Android " + android.os.Build.VERSION.RELEASE
                + " (API " + android.os.Build.VERSION.SDK_INT + ") / " + abi;
    }
}
