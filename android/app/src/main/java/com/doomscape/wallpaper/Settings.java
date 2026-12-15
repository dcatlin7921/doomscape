package com.doomscape.wallpaper;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.os.PowerManager;

import java.util.List;
import java.util.Locale;

/**
 * Persistent user settings for the wallpaper.
 *
 * Both the activity and the wallpaper service read from here, so a change made
 * in the settings screen takes effect on the next redraw without restarting
 * the engine.
 */
public final class Settings {
    private static final String PREFS = "doomscape_settings";

    /** Scale the 4:3 frame to cover the screen and crop the overflow. */
    public static final int DISPLAY_FILL = 0;
    /** Show the whole 4:3 frame, letterboxed with black bars. */
    public static final int DISPLAY_FIT = 1;

    /** User-selectable display update ceilings. */
    public static final int MIN_FPS = 15;
    /**
     * Upper bound for the stored preference.
     *
     * The *effective* ceiling is the panel's own refresh rate, read at runtime:
     * on a 60 Hz display every value above 60 schedules handler re-posts and
     * canvas pairs the compositor discards. Keeping this at 120 lets the stored
     * value survive a move to a higher-refresh device, while
     * the effective limit follows the display's current refresh rate.
     */
    public static final int MAX_FPS = 120;
    public static final int DEFAULT_FPS = 30;
    static final int ENGINE_MAX_FPS = 35;
    static final int PREVIEW_MAX_FPS = 12;
    static final long THERMAL_RECOVERY_MS = 30_000L;

    /**
     * Refresh rate of the display used for presentation.
     *
     * Falls back to MAX_FPS when the refresh rate cannot be read or is
     * implausible, so a broken reading can never clamp the slider to something
     * useless.
     */
    static int displayRefreshRate(Context ctx) {
        try {
            // The typed getSystemService(Class) overload was added in API 23.
            // Use the string service lookup so API 21-22 can read refresh rate.
            android.view.WindowManager wm = (android.view.WindowManager)
                    ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return MAX_FPS;
            android.view.Display d = wm.getDefaultDisplay();
            float hz = d.getRefreshRate();
            if (hz >= 30f && hz <= 240f) {
                return Math.round(hz);
            }
        } catch (Exception ignored) {
            // Fall through to the constant.
        }
        return MAX_FPS;
    }

    /**
     * The largest interval the panel can actually show, as an integer frame rate.
     *
     * Picking a divisor of the refresh rate rather than an arbitrary value is
     * what removes the beat between the presentation cadence and the display.
     * At 30 fps on a 60 Hz panel every frame lands on a vsync; at 25 fps it does
     * not, and the result is visible stutter at the same average rate.
     */
    private static int snapToRefresh(int hz, int wanted) {
        if (wanted >= hz) return hz;
        // Largest integer divisor of hz that does not exceed the wanted rate.
        for (int div = 1; div <= hz / 5; div++) {
            int candidate = Math.round((float) hz / div);
            if (candidate <= wanted) return candidate;
        }
        return wanted;
    }

    static FramePacing framePacing(int requested, int refreshHz, boolean saver,
            int thermalCap, boolean editorPreview) {
        int displayCap = snapToRefresh(refreshHz, requested);
        int viewCap = editorPreview ? Math.min(PREVIEW_MAX_FPS, displayCap) : displayCap;
        int saverCap = saver ? Math.max(5, Math.min(viewCap, ENGINE_MAX_FPS) / 2) : viewCap;
        int effective = thermalCap > 0 ? Math.min(saverCap, thermalCap) : saverCap;
        effective = snapToRefresh(refreshHz, effective);
        int nativeCap = Math.min(effective, ENGINE_MAX_FPS);
        String reason = "";
        if (thermalCap > 0 && thermalCap <= saverCap && thermalCap < viewCap) {
            reason = "thermal limit";
        }
        if (saver && (thermalCap <= 0 || saverCap <= thermalCap)) {
            reason = appendLimit(reason, "Battery Saver");
        }
        if (editorPreview && viewCap < displayCap && effective == viewCap) {
            reason = appendLimit(reason, "editor preview");
        }
        if ((effective == displayCap && displayCap < requested)
                || effective < Math.min(saverCap, thermalCap > 0 ? thermalCap : saverCap)) {
            reason = appendLimit(reason, "display refresh");
        }
        if (nativeCap < effective) reason = appendLimit(reason, "game renderer");
        return new FramePacing(requested, effective, nativeCap, reason);
    }

    private static String appendLimit(String limits, String limit) {
        return limits.isEmpty() ? limit : limits + ", " + limit;
    }

    static final class FramePacing {
        final int requested;
        final int viewCap;
        final int nativeCap;
        final String reason;

        FramePacing(int requested, int viewCap, int nativeCap, String reason) {
            this.requested = requested;
            this.viewCap = viewCap;
            this.nativeCap = nativeCap;
            this.reason = reason;
        }

        String effectiveLabel(String viewLabel) {
            return "Effective cap " + viewLabel + " " + viewCap + " FPS · game " + nativeCap
                    + " FPS" + (reason.isEmpty() ? "" : " (" + reason + ")");
        }
    }

    static int thermalCapForStatus(int status) {
        switch (status) {
            case PowerManager.THERMAL_STATUS_MODERATE:
                return 15;
            case PowerManager.THERMAL_STATUS_SEVERE:
                return 10;
            case PowerManager.THERMAL_STATUS_CRITICAL:
            case PowerManager.THERMAL_STATUS_EMERGENCY:
            case PowerManager.THERMAL_STATUS_SHUTDOWN:
                return 5;
            default:
                return 0;
        }
    }

    static int fieldOfView(int width, int height, boolean fullScreen, int mode, int resolution) {
        if (width <= 0 || height <= 0 || !fullScreen || mode != DISPLAY_FILL
                || isClassicShape(resolution)) return 90;
        double visibleFraction = Math.min(1.0, (double) width / height * 0.75);
        return Math.min(120, (int) Math.round(Math.toDegrees(2.0 * Math.atan(1.0 / visibleFraction))));
    }

    static void displayDestination(Rect out, int width, int height, boolean fullScreen, int mode) {
        if (!fullScreen || mode != DISPLAY_FIT) {
            out.set(0, 0, width, height);
            return;
        }
        int destWidth = width;
        int destHeight = width * 3 / 4;
        if (destHeight > height) {
            destHeight = height;
            destWidth = height * 4 / 3;
        }
        int left = (width - destWidth) / 2;
        int top = (height - destHeight) / 2;
        out.set(left, top, left + destWidth, top + destHeight);
    }
    public static final int DEFAULT_DISPLAY = DISPLAY_FILL;

    private Settings() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static int getDisplayMode(Context ctx) {
        return prefs(ctx).getInt("display_mode", DEFAULT_DISPLAY);
    }

    public static void setDisplayMode(Context ctx, int mode) {
        prefs(ctx).edit().putInt("display_mode", mode).apply();
    }

    static final String[] BOT_GOAL_NAMES = {
            "Balanced", "Explore & Clear", "Hunt Enemies", "Reach Exit"
    };
    private static final String KEY_BOT_GOAL = "bot_goal";

    static boolean isBotGoal(int goal) {
        return goal >= 0 && goal < BOT_GOAL_NAMES.length;
    }

    static int getBotGoal(Context ctx) {
        try {
            int saved = prefs(ctx).getInt(KEY_BOT_GOAL, 0);
            return isBotGoal(saved) ? saved : 0;
        } catch (ClassCastException invalidPreference) {
            return 0;
        }
    }

    static void setBotGoal(Context ctx, int goal) {
        prefs(ctx).edit().putInt(KEY_BOT_GOAL, goal).apply();
    }

    /**
     * Game speed as a percentage of real time. The engine accepts 25..100 in
     * steps of 5; lower values slow the simulation and cut CPU proportionally.
     */
    public static int getBotSpeed(Context ctx) {
        return prefs(ctx).getInt("bot_speed", 100);
    }

    public static void setBotSpeed(Context ctx, int speed) {
        // The engine only accepts 25..100 in steps of 5.
        int clamped = Math.max(25, Math.min(100, speed));
        clamped = (clamped / 5) * 5;
        prefs(ctx).edit().putInt("bot_speed", clamped).apply();
    }

    /** Whether to overlay the game-state strip on the wallpaper. */
    /** Feed anchored above the launcher dock on the right (the default). */
    public static final int FEED_BOTTOM_RIGHT = 0;
    /** Feed anchored at the top left, under the status bar. */
    public static final int FEED_TOP_LEFT = 1;

    /** Where the event feed is drawn. */
    public static int getFeedPosition(Context ctx) {
        return prefs(ctx).getInt("feed_position", FEED_BOTTOM_RIGHT);
    }

    public static void setFeedPosition(Context ctx, int position) {
        prefs(ctx).edit().putInt("feed_position", position).apply();
    }

    public static boolean isHudEnabled(Context ctx) {
        return prefs(ctx).getBoolean("hud_enabled", true);
    }

    public static void setHudEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean("hud_enabled", enabled).apply();
    }

    public static boolean isPerformanceOverlayEnabled(Context ctx) {
        return prefs(ctx).getBoolean("performance_overlay", false);
    }

    public static void setPerformanceOverlayEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean("performance_overlay", enabled).apply();
    }

    /**
     * Whether to draw overlays on the lock screen.
     *
     * Android can show a wallpaper on the lock screen with different visible
     * regions than on the home screen. The status strip and feed are useful when
     * the home screen is otherwise empty, but on the lock screen they compete
     * with notifications and can sit under the keyguard scrim — where a bare
     * "HP 42" reads as clutter rather than information.
     *
     * Default on, because a lock-screen glance is the most common way this
     * wallpaper is actually seen; the toggle exists so a user who keeps a busy
     * lock screen can turn it off.
     */
    public static boolean isLockScreenOverlayEnabled(Context ctx) {
        return prefs(ctx).getBoolean("lockscreen_overlay", true);
    }

    public static void setLockScreenOverlayEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean("lockscreen_overlay", enabled).apply();
    }

    /** Whether to show the event feed (kills, damage, secrets, deaths). */
    public static boolean isFeedEnabled(Context ctx) {
        return prefs(ctx).getBoolean("feed_enabled", true);
    }

    public static void setFeedEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean("feed_enabled", enabled).apply();
    }

    /**
     * Engine-side presentation cap, in frames per second. This is sent to the
     * engine as the "render" command and is separate from the Java redraw
     * interval: the engine stops producing frames it does not need to.
     * 0 means "no cap" (use the engine's natural rate).
     */
    /**
     * Internal render resolution. Lower resolutions quarter the per-pixel work
     * in the software renderer, the palette conversion and the frame copy,
     * which is the biggest single lever on CPU for this wallpaper.
     *
     * 0 = 320x200 (fastest, period-correct), 1 = 400x300, 2 = 640x480 (sharpest),
     * 3 = 640x400 (classic demo shape).
     *
     * The last one is not a quality step, it is a different LOOK. 320x200 and
     * 640x400 are the shapes DOOM was authored for, and the engine special-cases
     * both to a 90-degree field of view rather than widening it for a modern
     * aspect. On a 4:3-shaped screen that reproduces the frame a Doom player
     * remembers, which is the difference between "Doom running in my wallpaper"
     * and "my wallpaper is a Doom demo".
     */
    public static final int RES_320x200 = 0;
    public static final int RES_400x300 = 1;
    public static final int RES_640x480 = 2;
    public static final int RES_640x400 = 3;
    public static final int RES_COUNT = 4;
    public static final int DEFAULT_RESOLUTION = RES_640x480;

    public static int getResolutionIndex(Context ctx) {
        return prefs(ctx).getInt("resolution", DEFAULT_RESOLUTION);
    }

    public static void setResolutionIndex(Context ctx, int index) {
        prefs(ctx).edit().putInt("resolution",
                Math.max(0, Math.min(RES_COUNT - 1, index))).apply();
    }

    /** Width for a resolution index. */
    public static int resolutionWidth(int index) {
        switch (index) {
            case RES_320x200: return 320;
            case RES_400x300: return 400;
            default: return 640;
        }
    }

    /** Height for a resolution index. */
    public static int resolutionHeight(int index) {
        switch (index) {
            case RES_320x200: return 200;
            case RES_400x300: return 300;
            case RES_640x400: return 400;
            default: return 480;
        }
    }

    /**
     * True for the shapes the engine treats as period-correct: it pins their
     * field of view to 90 degrees instead of widening it with the aspect.
     */
    public static boolean isClassicShape(int index) {
        return index == RES_320x200 || index == RES_640x400;
    }

    /** Human-readable label for a resolution index. */
    public static String resolutionLabel(int index) {
        return resolutionWidth(index) + "\u00d7" + resolutionHeight(index);
    }

    public static int getTargetFps(Context ctx) {
        return Math.max(MIN_FPS, Math.min(MAX_FPS, prefs(ctx).getInt("target_fps", DEFAULT_FPS)));
    }

    public static void setTargetFps(Context ctx, int fps) {
        int clamped = Math.max(MIN_FPS, Math.min(MAX_FPS, fps));
        prefs(ctx).edit().putInt("target_fps", clamped).apply();
    }

    // ---- campaign skill ---------------------------------------------------

    /** Selected difficulty for new levels. 0..4 (easy..nightmare). */
    public static final int DEFAULT_SKILL = 2;

    public static final String[] SKILL_NAMES = {
            "I'm too young to die", "Hey, not too rough", "Hurt me plenty",
            "Ultra-Violence", "Nightmare!"
    };

    public static int getSkill(Context ctx) {
        return Math.max(0, Math.min(4, prefs(ctx).getInt("skill", DEFAULT_SKILL)));
    }

    public static void setSkill(Context ctx, int skill) {
        prefs(ctx).edit().putInt("skill", Math.max(0, Math.min(4, skill))).apply();
    }

    public static boolean getAutoSkill(Context ctx) {
        return prefs(ctx).getBoolean("adaptive_difficulty", false);
    }

    static void setAutoSkill(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean("adaptive_difficulty", enabled).apply();
    }

    static String skillName(int skill) {
        return skill >= 0 && skill < SKILL_NAMES.length ? SKILL_NAMES[skill] : "Unknown";
    }

    // ---- campaign start ---------------------------------------------------

    /** Where the next campaign begins. Must be a label the engine accepts. */
    public static final String DEFAULT_CAMPAIGN = "E1M1";

    /** Legacy bundled map list, retained for callers during settings migration. */
    public static final String[] CAMPAIGN_CHOICES = {
            "E1M1", "E1M2", "E1M3", "E1M4", "E1M5",
            "E1M6", "E1M7", "E1M8", "E1M9",
            "E2M1", "E2M2", "E2M3", "E2M4", "E2M5",
            "E2M6", "E2M7", "E2M8", "E2M9",
            "E3M1", "E3M2", "E3M3", "E3M4", "E3M5",
            "E3M6", "E3M7", "E3M8", "E3M9",
            "E4M1", "E4M2", "E4M3", "E4M4", "E4M5",
            "E4M6", "E4M7", "E4M8", "E4M9"
    };

    private static final String KEY_PENDING_LEVEL_START = "pending_level_start";
    private static final String KEY_PENDING_LEVEL_START_ID = "pending_level_start_id";
    private static final String KEY_LEVEL_ACTION = "pending_level_action";
    private static final String KEY_LAST_LEVEL_ACTION_ID = "last_level_action_id";
    private static final String DEFAULT_WAD_ID = "freedoom";
    private static final String KEY_FREEDOOM_PREFS_MIGRATED =
            "wad_preferences_migrated_freedoom_v1";

    /**
     * True when {@code label} has the shape the engine accepts: ExMy or MAPxy.
     * Mirrors the engine's own check so an invalid value can never reach the
     * socket.
     */
    public static boolean isValidCampaign(String label) {
        if (label == null) return false;
        if (label.length() == 4
                && label.charAt(0) == 'E'
                && label.charAt(1) >= '1' && label.charAt(1) <= '9'
                && label.charAt(2) == 'M'
                && label.charAt(3) >= '1' && label.charAt(3) <= '9') {
            return true;
        }
        return label.length() == 5
                && label.startsWith("MAP")
                && label.charAt(3) >= '0' && label.charAt(3) <= '9'
                && label.charAt(4) >= '0' && label.charAt(4) <= '9';
    }

    /**
     * Return the campaign start saved for this IWAD. The first map from that
     * IWAD is the default, so an imported WAD never inherits another WAD's
     * campaign choice.
     */
    public static String getCampaignStart(Context ctx, String wadId, List<String> supportedMaps) {
        String first = firstSupportedMap(supportedMaps);
        if (!isValidWadId(wadId) || first == null) return first;
        if (DEFAULT_WAD_ID.equals(wadId)) migrateLegacyFreedoomPreferences(ctx, supportedMaps);
        String saved = prefs(ctx).getString(wadKey("campaign_start", wadId), null);
        return supportedMap(saved, supportedMaps) ? canonicalMap(saved) : first;
    }

    /** Store a campaign choice only if the selected IWAD supports it. */
    public static String setCampaignStart(Context ctx, String wadId, String label,
                                          List<String> supportedMaps) {
        String canonical = canonicalMap(label);
        if (!isValidWadId(wadId) || !supportedMap(canonical, supportedMaps)) return null;
        if (DEFAULT_WAD_ID.equals(wadId)) migrateLegacyFreedoomPreferences(ctx, supportedMaps);
        prefs(ctx).edit().putString(wadKey("campaign_start", wadId), canonical).apply();
        return canonical;
    }

    enum LevelAction {
        RESTART("restart"), START("goto");

        final String command;

        LevelAction(String command) {
            this.command = command;
        }
    }

    static final class LevelRequest {
        final String wadId;
        final long id;
        final LevelAction action;
        final String map;
        final int skill;

        LevelRequest(String wadId, long id, LevelAction action, String map, int skill) {
            this.wadId = wadId;
            this.id = id;
            this.action = action;
            this.map = map;
            this.skill = skill;
        }
    }

    /** Store the newest confirmed action and all its parameters in one commit. */
    static synchronized LevelRequest setLevelRequest(Context ctx, String wadId,
            List<String> supportedMaps, LevelAction action, String map, int skill) {
        String canonical = canonicalMap(map);
        if (!isValidWadId(wadId) || !supportedMap(canonical, supportedMaps)
                || skill < 0 || skill >= SKILL_NAMES.length) return null;
        if (DEFAULT_WAD_ID.equals(wadId)) migrateLegacyFreedoomPreferences(ctx, supportedMaps);
        SharedPreferences p = prefs(ctx);
        long previousId = p.getLong(KEY_LAST_LEVEL_ACTION_ID, 0);
        if (previousId == Long.MAX_VALUE) return null;
        String actionKey = wadKey(KEY_LEVEL_ACTION, wadId);
        String legacyMapKey = wadKey(KEY_PENDING_LEVEL_START, wadId);
        String legacyIdKey = wadKey(KEY_PENDING_LEVEL_START_ID, wadId);
        String previousAction = p.getString(actionKey, null);
        String legacyMap = p.getString(legacyMapKey, null);
        String legacyId = p.getString(legacyIdKey, null);
        long id = previousId + 1;
        boolean saved = p.edit().putLong(KEY_LAST_LEVEL_ACTION_ID, id)
                .putString(actionKey, id + " " + action.name() + " " + canonical + " " + skill)
                .remove(legacyMapKey).remove(legacyIdKey)
                .commit();
        if (!saved) {
            // SharedPreferences changes its in-memory values even when commit fails.
            // Restore the earlier queue before another reader can dispatch it.
            p.edit().putLong(KEY_LAST_LEVEL_ACTION_ID, previousId)
                    .putString(actionKey, previousAction)
                    .putString(legacyMapKey, legacyMap).putString(legacyIdKey, legacyId).commit();
            return null;
        }
        return new LevelRequest(wadId, id, action, canonical, skill);
    }

    static synchronized LevelRequest getLevelRequest(Context ctx, String wadId) {
        if (!isValidWadId(wadId)) return null;
        String record = prefs(ctx).getString(wadKey(KEY_LEVEL_ACTION, wadId), null);
        if (record == null) return null;
        String[] fields = record.split(" ");
        if (fields.length != 4 || !isValidCampaign(fields[2])) return null;
        try {
            long id = Long.parseLong(fields[0]);
            LevelAction action = LevelAction.valueOf(fields[1]);
            int skill = Integer.parseInt(fields[3]);
            return id > 0 && skill >= 0 && skill < SKILL_NAMES.length
                    ? new LevelRequest(wadId, id, action, fields[2], skill) : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    /** A result for an older action cannot clear the newest action. */
    static synchronized boolean clearLevelRequest(Context ctx, LevelRequest request) {
        LevelRequest current = getLevelRequest(ctx, request.wadId);
        return current != null && current.id == request.id
                && prefs(ctx).edit().remove(wadKey(KEY_LEVEL_ACTION, request.wadId)).commit();
    }

    /** Old commands had no load proof or selected skill. Ask again before replaying one. */
    static String getUnconfirmedLegacyStart(Context ctx, String wadId, List<String> maps) {
        if (!isValidWadId(wadId)) return null;
        if (DEFAULT_WAD_ID.equals(wadId)) migrateLegacyFreedoomPreferences(ctx, maps);
        String label = prefs(ctx).getString(wadKey(KEY_PENDING_LEVEL_START, wadId), null);
        return supportedMap(label, maps) ? canonicalMap(label) : null;
    }

    /** Backwards-compatible view of the legacy Freedoom campaign setting. */
    @Deprecated
    public static String getCampaignStart(Context ctx) {
        return getCampaignStart(ctx, DEFAULT_WAD_ID,
                java.util.Arrays.asList(CAMPAIGN_CHOICES));
    }

    /** Backwards-compatible setter for the legacy Freedoom campaign setting. */
    @Deprecated
    public static void setCampaignStart(Context ctx, String label) {
        setCampaignStart(ctx, DEFAULT_WAD_ID, label, java.util.Arrays.asList(CAMPAIGN_CHOICES));
    }

    private static String firstSupportedMap(List<String> maps) {
        if (maps == null) return null;
        for (String map : maps) {
            String canonical = canonicalMap(map);
            if (isValidCampaign(canonical)) return canonical;
        }
        return null;
    }

    private static boolean supportedMap(String label, List<String> maps) {
        String canonical = canonicalMap(label);
        if (canonical == null || !isValidCampaign(canonical) || maps == null) return false;
        for (String supported : maps) {
            if (canonical.equals(canonicalMap(supported))) return true;
        }
        return false;
    }

    private static String canonicalMap(String label) {
        return label == null ? null : label.trim().toUpperCase(Locale.US);
    }

    private static boolean isValidWadId(String wadId) {
        if (DEFAULT_WAD_ID.equals(wadId)) return true;
        if (wadId == null || wadId.length() != 64) return false;
        for (int i = 0; i < wadId.length(); i++) {
            char c = wadId.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    private static String wadKey(String key, String wadId) {
        return key + "." + wadId;
    }

    /** Copy legacy unscoped settings once into the legacy Freedoom profile. */
    private static void migrateLegacyFreedoomPreferences(Context ctx, List<String> maps) {
        synchronized (Settings.class) {
            SharedPreferences p = prefs(ctx);
            if (p.getBoolean(KEY_FREEDOOM_PREFS_MIGRATED, false)) return;
            SharedPreferences.Editor edit = p.edit();
            String campaignKey = wadKey("campaign_start", DEFAULT_WAD_ID);
            String legacyCampaign = p.getString("campaign_start", null);
            if (!p.contains(campaignKey) && supportedMap(legacyCampaign, maps)) {
                edit.putString(campaignKey, canonicalMap(legacyCampaign));
            }
            String pendingKey = wadKey(KEY_PENDING_LEVEL_START, DEFAULT_WAD_ID);
            String legacyPending = p.getString(KEY_PENDING_LEVEL_START, null);
            if (!p.contains(pendingKey) && supportedMap(legacyPending, maps)) {
                edit.putString(pendingKey, canonicalMap(legacyPending));
            }
            // Keep legacy keys intact; the migration marker prevents a cleared
            // pending request from being resurrected on a later read.
            edit.putBoolean(KEY_FREEDOOM_PREFS_MIGRATED, true).commit();
        }
    }

    // ---- diagnostics ------------------------------------------------------

    /**
     * How much the diagnostic log keeps.
     *
     * Defaults to INFO rather than DEBUG deliberately. DEBUG records per-frame
     * and per-command detail, which on a wallpaper left running is a great deal
     * of writing for information that is rarely the answer; INFO still captures
     * every lifecycle change, fault and recovery, which is what a report is
     * usually about. A report from a user who never opened this screen is an
     * INFO report, so INFO is the level that has to be useful.
     *
     * An unrecognised stored value falls back to the default rather than being
     * clamped silently, so a corrupted preference cannot mute the log.
     */
    public static int getDiagLevel(Context ctx) {
        int stored = prefs(ctx).getInt("diag_level", DiagLogCore.DEFAULT_LEVEL);
        switch (stored) {
            case DiagLogCore.DEBUG:
            case DiagLogCore.INFO:
            case DiagLogCore.WARN:
            case DiagLogCore.ERROR:
                return stored;
            default:
                return DiagLogCore.DEFAULT_LEVEL;
        }
    }

    public static void setDiagLevel(Context ctx, int level) {
        switch (level) {
            case DiagLogCore.DEBUG:
            case DiagLogCore.INFO:
            case DiagLogCore.WARN:
            case DiagLogCore.ERROR:
                break;
            default:
                return; // never persist an unknown level
        }
        prefs(ctx).edit().putInt("diag_level", level).apply();
    }

    /** Names for the level picker, indexed to match {@link #DIAG_LEVELS}. */
    public static final String[] DIAG_LEVEL_NAMES = {
            "Errors only", "Warnings and errors", "Normal (recommended)", "Everything"
    };

    /** The levels {@link #DIAG_LEVEL_NAMES} describes, in the same order. */
    public static final int[] DIAG_LEVELS = {
            DiagLogCore.ERROR, DiagLogCore.WARN, DiagLogCore.INFO, DiagLogCore.DEBUG
    };

    /** Index into {@link #DIAG_LEVELS} for the current setting. */
    public static int diagLevelIndex(Context ctx) {
        int current = getDiagLevel(ctx);
        for (int i = 0; i < DIAG_LEVELS.length; i++) {
            if (DIAG_LEVELS[i] == current) return i;
        }
        return 2; // "Normal": the default, and the only safe fallback.
    }

    /**
     * Seconds between resource samples, or 0 to sample only on demand.
     *
     * 60 s by default: frequent enough to show a leak developing over a night,
     * rare enough that the samples themselves do not become the reason the
     * battery drains — which, on a wallpaper, would be an own goal.
     */
    public static int getDiagSampleSeconds(Context ctx) {
        return prefs(ctx).getInt("diag_sample_seconds", 60);
    }

    public static void setDiagSampleSeconds(Context ctx, int seconds) {
        prefs(ctx).edit().putInt("diag_sample_seconds", Math.max(0, Math.min(3600, seconds))).apply();
    }
}
