package com.doomscape.wallpaper;

import android.app.WallpaperInfo;
import android.app.WallpaperManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

/**
 * Tracks whether DoomScape is actually the active wallpaper.
 *
 * Android silently reverts the wallpaper to the stock image in several
 * situations — an uninstall/reinstall, a force-stopped picker, or an OEM
 * wallpaper app resetting dynamic wallpapers. Nothing tells the app, so the
 * user opens it, sees the settings screen, and assumes it is running.
 *
 * This class makes that state detectable and recoverable.
 */
public final class WallpaperBinding {
    private static final String TAG = "DoomScape";
    private static final String PREFS = "doomscape_settings";
    private static final String KEY_EVER_APPLIED = "ever_applied";

    /** The wallpaper is definitely ours. */
    public static final int BOUND = 0;
    /** The wallpaper is definitely something else. */
    public static final int NOT_BOUND = 1;
    /** Could not tell (a static wallpaper reports no info). */
    public static final int UNKNOWN = 2;

    private WallpaperBinding() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Our wallpaper service component. */
    public static ComponentName component(Context ctx) {
        return new ComponentName(ctx.getApplicationContext(), DoomWallpaperService.class);
    }

    /**
     * Whether DoomScape is the current wallpaper.
     *
     * Returns UNKNOWN rather than NOT_BOUND when the platform gives us nothing
     * to go on, so the caller never raises a false alarm. On API 34+ we can ask
     * directly which component is set; below that, getWallpaperInfo() returns
     * null for static wallpapers and we cannot distinguish "stock image" from
     * "no information".
     */
    public static int state(Context ctx) {
        try {
            WallpaperManager wm = WallpaperManager.getInstance(ctx.getApplicationContext());

            ComponentName ours = component(ctx);
            WallpaperInfo info = wm.getWallpaperInfo();
            if (info != null && ours.equals(info.getComponent())) return BOUND;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Android can apply a live wallpaper just to the lock screen.
                WallpaperInfo lock = wm.getWallpaperInfo(WallpaperManager.FLAG_LOCK);
                return lock != null && ours.equals(lock.getComponent()) ? BOUND : NOT_BOUND;
            }

            if (info == null) {
                // A static wallpaper: we know ours is not active, but we also
                // cannot confirm the user ever wanted ours.
                return wasEverApplied(ctx) ? NOT_BOUND : UNKNOWN;
            }
            return NOT_BOUND;
        } catch (Exception e) {
            DiagLog.w(TAG, "could not read wallpaper state", e);
            return UNKNOWN;
        }
    }

    /** True once the user has successfully applied DoomScape at least once. */
    public static boolean wasEverApplied(Context ctx) {
        return prefs(ctx).getBoolean(KEY_EVER_APPLIED, false);
    }

    /**
     * Record that the user applied the wallpaper — ONLY once it is confirmed.
     *
     * This used to be written the instant the picker was opened. That is a
     * false record whenever the user backs out of the picker without choosing
     * anything, and it is not harmless: {@link #needsRepair} is
     * {@code wasEverApplied && state == NOT_BOUND}, so a cancelled first-ever
     * attempt on a device that cannot report the current wallpaper (any Android
     * below API 34 with a static one) immediately told the user their wallpaper
     * "was replaced" and offered to repair a wallpaper they had never set.
     *
     * The fix is ordering, not a new state: the flag is only ever set from a
     * confirmed BOUND, so a cancel leaves it exactly as it was. An existing true
     * is never cleared — a user who applied DoomScape last month and has since
     * switched away still deserves the replacement warning.
     *
     * @return true when the binding is now known to be ours
     */
    public static boolean confirmApplied(Context ctx) {
        if (state(ctx) != BOUND) return false;
        markApplied(ctx);
        return true;
    }

    /** Record that the user applied the wallpaper. Prefer {@link #confirmApplied}. */
    public static void markApplied(Context ctx) {
        prefs(ctx).edit().putBoolean(KEY_EVER_APPLIED, true).apply();
    }

    /**
     * True when the wallpaper used to be ours and is not any more — the state
     * that is worth telling the user about.
     */
    public static boolean needsRepair(Context ctx) {
        return wasEverApplied(ctx) && state(ctx) == NOT_BOUND;
    }

    /** Build the intent that opens the system live-wallpaper picker for us. */
    public static Intent applyIntent(Context ctx) {
        Intent intent = new Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER);
        intent.putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, component(ctx));
        return intent;
    }
}
