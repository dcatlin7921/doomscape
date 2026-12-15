package com.doomscape.wallpaper;

import java.util.Collections;
import java.util.HashMap;
import java.util.Set;

/**
 * Which wallpaper viewers are attached, by identity.
 *
 * WHY THIS IS ITS OWN CLASS
 *
 * The v1.8.6 release gate is "rapid hide/show and closing a preview leave the
 * remaining viewer running". That is a statement about this arithmetic and
 * nothing else — and it was originally a counter, which could not express it.
 *
 * The bug it replaces: {@code attach()} had one caller but {@code detach()} had
 * two ({@code onVisibilityChanged false} and {@code onSurfaceDestroyed}), so an
 * Engine that both hid and was destroyed decremented twice for one increment. A
 * clamp stopped the count going negative but not the imbalance, so the count
 * could reach zero while another viewer was still attached — pausing a visible
 * wallpaper — or never reach it, leaving one running behind another app.
 *
 * Testing that on a device needs two concurrent viewers, which the emulator's
 * single-viewer launch flow does not produce. Keyed on identity it becomes pure
 * arithmetic, so {@code proof/verify_diag_log.sh} pins it on the host, including
 * the interleavings that are awkward to stage by hand.
 *
 * The return values are the transitions the caller cares about, not the count:
 * {@link #attach} reports "the engine should be running" and {@link #detach}
 * reports "nothing is watching any more". Expressed that way the caller cannot
 * get the edge conditions subtly wrong.
 *
 * Not thread-safe; {@link DoomGame} holds its own lock around every call.
 */
public final class ViewerRegistry {

    private final Set<Object> viewers =
            Collections.newSetFromMap(new HashMap<Object, Boolean>());

    /**
     * Register a viewer.
     *
     * @return true when this is the first viewer — start or resume the engine
     */
    public boolean attach(Object viewer) {
        boolean added = viewers.add(viewer);
        return added && viewers.size() == 1;
    }

    /**
     * Unregister a viewer.
     *
     * A viewer that was never registered, or that has already been removed, is
     * ignored: that is the whole point of keying on identity, and it is what
     * makes a second detach from the same Engine harmless.
     *
     * @return true when this removed the last viewer — pause the engine
     */
    public boolean detach(Object viewer) {
        boolean removed = viewers.remove(viewer);
        return removed && viewers.isEmpty();
    }

    /** Attached viewers. */
    public int count() {
        return viewers.size();
    }

    /** Whether anything is attached. */
    public boolean isEmpty() {
        return viewers.isEmpty();
    }

    /**
     * Whether this viewer is currently counted.
     *
     * For diagnostics: the log distinguishes "registered" from "already
     * registered" so a report can show a double attach rather than hiding it.
     */
    public boolean contains(Object viewer) {
        return viewers.contains(viewer);
    }
}
