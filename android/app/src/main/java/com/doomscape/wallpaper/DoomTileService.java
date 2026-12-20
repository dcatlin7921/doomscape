package com.doomscape.wallpaper;

import android.app.WallpaperManager;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;

/**
 * Quick Settings tile: current map and health, read straight from the engine's
 * frame header.
 *
 * This service deliberately does NOT go through DoomGame. DoomGame owns the
 * engine lifecycle, and a tile is instantiated in the app process, not the
 * wallpaper process, so touching DoomGame here would either fail or, worse,
 * start a second engine. The tile therefore opens the frame file read-only and
 * parses only the handful of fields it needs.
 *
 * The frame file only advances while the engine runs, and the engine only runs
 * while the wallpaper is visible. When it is not, the tile says so rather than
 * presenting a frozen value as current.
 */
public class DoomTileService extends TileService {

    private static final String TAG = "DoomScape";

    // Offsets come from the generated HeaderOffsets, the same file every other
    // reader uses. This service previously kept its own private copy of the
    // table, unguarded by the build-time ABI check, in a different process from
    // the wallpaper — the worst place for a silent drift to land.
    private static final int HEADER_SIZE = HeaderOffsets.HEADER_SIZE;
    private static final int MAGIC = HeaderOffsets.MAGIC_VALUE;

    private static final int OFF_MAGIC = HeaderOffsets.MAGIC;
    private static final int OFF_VERSION = HeaderOffsets.VERSION;
    private static final int OFF_SEQ = HeaderOffsets.SEQ;
    private static final int OFF_PAUSED = HeaderOffsets.PAUSED;
    private static final int OFF_SUSPENDED = HeaderOffsets.SUSPENDED;
    private static final int OFF_FRAME = HeaderOffsets.FRAME;
    private static final int OFF_LEVELTIME = HeaderOffsets.LEVELTIME;
    private static final int OFF_HEALTH = HeaderOffsets.HEALTH;
    private static final int OFF_KILLS = HeaderOffsets.KILLS;
    private static final int OFF_MAP = HeaderOffsets.MAP;
    private static final int OFF_MAP_LEN = HeaderOffsets.MAP_LEN;
    private static final int OFF_WRITER_BEAT_MS = HeaderOffsets.WRITER_BEAT_MS;
    private static final int OFF_EPOCH = HeaderOffsets.EPOCH;

    /** A snapshot of just the fields the tile shows. */
    private static final class Snapshot {
        String map = "";
        int health;
        int kills;
        int levelTime;
        int paused;
        int suspended;
        long frame;
        long writerIdleMs = -1;
        long epoch = -1;
        boolean valid;
    }

    @Override
    public void onStartListening() {
        super.onStartListening();
        update();
    }

    @Override
    public void onClick() {
        super.onClick();
        // Tapping opens the settings screen; the wallpaper picker is one tap
        // further on, where the user actually expects it.
        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        /*
         * The branch direction was inverted, and it crashed on every device.
         *
         * The platform's own record (platforms/android-36/data/api-versions.xml)
         * says exactly this:
         *
         *   startActivityAndCollapse(Intent)        since 24, deprecated in 34
         *   startActivityAndCollapse(PendingIntent) since 34
         *
         * The code called the PendingIntent overload on API 24-33 — a method
         * that does not exist there, so the tile threw NoSuchMethodError the
         * moment it was tapped — and the Intent overload on API 34+, where it is
         * deprecated. The guard was checking the right version for the wrong
         * branch, which is why it read as correct: `SDK_INT >= 34` is the
         * PendingIntent side, and the code put the Intent call there.
         *
         * The PendingIntent must be created with FLAG_IMMUTABLE, which is
         * required from API 31 and available from API 23 — below this app's
         * minSdk of 21 only the (Intent) path is ever taken.
         */
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                    android.app.PendingIntent.getActivity(this, 0, intent,
                            android.app.PendingIntent.FLAG_IMMUTABLE));
        } else {
            //noinspection deprecation
            startActivityAndCollapse(intent);
        }
    }

    /** Ask the system to call onStartListening again, so the tile refreshes. */
    public static void requestRefresh(android.content.Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                requestListeningState(ctx,
                        new ComponentName(ctx, DoomTileService.class));
            } catch (Exception e) {
                DiagLog.w(TAG, "tile refresh request failed", e);
            }
        }
    }

    private void update() {
        Tile tile = getQsTile();
        if (tile == null) return;

        Snapshot s = readSnapshot();

        /*
         * Five states, not two, and the ordering is now the app's ordering.
         *
         * A tile that says "Paused - HP 87" to someone who never applied the
         * wallpaper is actively misleading, and the old code could not tell
         * "user paused the game" from "the engine is gone" from "the value is
         * simply old". The writer beat makes all three answerable.
         *
         * This used to decide for itself, and decided in the wrong order: it
         * asked "is the writer beating?" before "did the app pause it?", so a
         * wallpaper deliberately hidden behind another app — the normal state
         * whenever the user opens Quick Settings over a full-screen app — was
         * reported as "Stalled 900s ago". EngineHealth has checked intent first
         * since v1.8.4 for exactly this reason. Both now call HealthRules, so
         * the tile and the settings screen cannot disagree.
         */
        if (!s.valid) {
            tile.setState(Tile.STATE_INACTIVE);
            tile.setLabel("DoomScape");
            setSubtitle(tile, isCurrentWallpaper()
                    ? "Not started - tap to open settings"
                    : "Not the wallpaper - tap to set it");
        } else {
            final int state = HealthRules.stateOf(s.suspended, s.writerIdleMs, s.health, s.frame);
            boolean live = HealthRules.isLive(state);

            tile.setState(live ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
            tile.setLabel(s.map.isEmpty() ? "DoomScape" : s.map);

            if (state == HealthRules.STARTING) {
                setSubtitle(tile, "Preparing level…");
            } else if (state == HealthRules.SUSPENDED) {
                // The beat is stopped because the app stopped it. Say which,
                // and keep the last known health readable without implying it
                // is current.
                setSubtitle(tile, "Paused while hidden - HP " + s.health);
            } else if (state == HealthRules.STALLED) {
                setSubtitle(tile, "Stalled " + (s.writerIdleMs / 1000)
                        + "s ago - HP " + s.health);
            } else if (state == HealthRules.PAUSED) {
                setSubtitle(tile, "Down - respawning");
            } else if (s.writerIdleMs < 0) {
                // No beat field at all: an engine older than this build. It is
                // not stalled — the writer cannot be judged — so do not claim a
                // stall time that does not exist.
                setSubtitle(tile, "Engine idle - HP " + s.health);
            } else {
                setSubtitle(tile, "HP " + s.health
                        + "  K " + s.kills
                        + "  " + (s.levelTime / 35) + "s");
            }
        }

        try {
            tile.setIcon(Icon.createWithResource(this, android.R.drawable.ic_media_play));
        } catch (Exception ignored) {
            // An icon is optional; a missing one must not stop the label.
        }
        tile.updateTile();
    }

    /**
     * Set the tile's second line, on the platforms that have one.
     *
     * {@code Tile.setSubtitle} was added in API 29, and this app runs from API
     * 21. The call was unguarded, so on API 24-28 — every device where the tile
     * is actually present, since TileService itself starts at 24 — the tile
     * threw NoSuchMethodError and the whole update was lost: no label, no state,
     * no icon either, because the exception escaped before them.
     *
     * The guard keeps the label, state and icon updates on the older platforms;
     * only the extra line is skipped, and the label already carries the map.
     */
    private void setSubtitle(Tile tile, String text) {
        if (Build.VERSION.SDK_INT < 29) return;
        try {
            tile.setSubtitle(text);
        } catch (Exception e) {
            // A refused subtitle must not cost the label and state too.
            DiagLog.w(TAG, "tile subtitle refused", e);
        }
    }

    /**
     * Read the frame header with the same seqlock discipline the wallpaper
     * uses: an even, unchanged sequence number brackets the read. Returns a
     * snapshot with valid=false when there is no frame file, the magic is
     * wrong, or the sequence never settled.
     */
    private Snapshot readSnapshot() {
        Snapshot s = new Snapshot();
        File f = new File(getFilesDir(), "doom_frame.bin");
        if (!f.exists()) return s;

        RandomAccessFile raf = null;
        FileChannel channel = null;
        try {
            raf = new RandomAccessFile(f, "r");
            channel = raf.getChannel();
            // Map only the header page: the tile never needs pixels, and a
            // 33 MB mapping in the launcher's process would be rude.
            ByteBuffer buf = channel.map(FileChannel.MapMode.READ_ONLY, 0, HEADER_SIZE);
            buf.order(ByteOrder.LITTLE_ENDIAN);

            if (buf.getInt(OFF_MAGIC) != MAGIC) return s;

            for (int attempt = 0; attempt < 4; attempt++) {
                int seq = buf.getInt(OFF_SEQ);
                if ((seq & 1) != 0) {
                    Thread.yield();
                    continue;
                }
                if (buf.getInt(OFF_VERSION) != HeaderOffsets.VERSION_VALUE) return s;
                s.health = buf.getInt(OFF_HEALTH);
                s.kills = buf.getInt(OFF_KILLS);
                s.levelTime = buf.getInt(OFF_LEVELTIME);
                s.paused = buf.getInt(OFF_PAUSED);
                s.suspended = buf.getInt(OFF_SUSPENDED);
                s.frame = buf.getLong(OFF_FRAME);
                s.epoch = buf.getInt(OFF_EPOCH) & 0xFFFFFFFFL;
                long beat = buf.getInt(OFF_WRITER_BEAT_MS) & 0xFFFFFFFFL;
                if (beat != 0) {
                    // uptimeMillis, matching the engine's CLOCK_MONOTONIC. Using
                    // elapsedRealtime here made the tile say "Stalled 262167s
                    // ago" for an engine rendering at 34 fps — the tile was hit
                    // by the same clock-domain bug as the settings screen.
                    s.writerIdleMs = EngineClock.idleMs(beat,
                            android.os.SystemClock.uptimeMillis());
                }
                byte[] name = new byte[OFF_MAP_LEN];
                buf.position(OFF_MAP);
                buf.get(name);
                int end = 0;
                while (end < name.length && name[end] != 0) end++;
                s.map = new String(name, 0, end, java.nio.charset.StandardCharsets.UTF_8);
                if (buf.getInt(OFF_SEQ) == seq) {
                    s.valid = true;
                    return s;
                }
            }
            return s;
        } catch (Exception e) {
            DiagLog.w(TAG, "tile frame read failed", e);
            return s;
        } finally {
            try { if (channel != null) channel.close(); } catch (Exception ignored) {}
            try { if (raf != null) raf.close(); } catch (Exception ignored) {}
        }
    }

    /** True when DoomScape is the current wallpaper. Drives the honest label. */
    private boolean isCurrentWallpaper() {
        try {
            WallpaperManager wm = WallpaperManager.getInstance(this);
            android.app.WallpaperInfo info = wm.getWallpaperInfo();
            return info != null
                    && info.getComponent().equals(
                            new ComponentName(this, DoomWallpaperService.class));
        } catch (Exception e) {
            return false;
        }
    }
}
