package com.doomscape.wallpaper;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/** Catalog and persistent editor state for wallpaper backgrounds. */
public final class WallpaperScenes {
    public static final String FULL_SCREEN = "fullscreen";
    static final String FLOOR_MODEL = "floor_model";

    private static final String PREFS = "doomscape_wallpaper";
    private static final String ACTIVE_ID = "wallpaper_scene_id";
    private static final String LAYOUT_PREFIX = "wallpaper_layout_";
    private static final String PHOTO_NAME_PREFIX = "wallpaper_photo_name_";
    private static final String PHOTO_ID_PREFIX = "photo-";
    private static final String PHOTO_DIRECTORY = "wallpaper-photos";
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    private static final float MIN_OFFSET = -0.5f;
    private static final float MAX_OFFSET = 0.5f;
    private static final float MIN_ZOOM = 0.25f;
    private static final float MAX_ZOOM = 2.0f;
    private static final float MIN_BRIGHTNESS = 0.25f;
    private static final float MAX_BRIGHTNESS = 1.5f;
    private static final float MIN_GLOW = 0.0f;
    private static final float MAX_GLOW = 1.0f;
    private static final float MIN_VISIBLE_SPAN = 0.65f;

    private static final SceneSpec[] PRESETS = {
            new SceneSpec(FLOOR_MODEL, "Floor Model",
                    "wallpaper-scenes/floor_model.png",
                    // 4:3 inset inside the curved glass of the remade cabinet.
                    new float[] {0.182f, 0.272f, 0.744f, 0.272f,
                            0.744f, 0.507f, 0.182f, 0.507f}),
            new SceneSpec("empty_chair", "The Empty Chair",
                    "wallpaper-scenes/empty_chair.jpg",
                    new float[] {0.318f, 0.416f, 0.837f, 0.416f,
                            0.839f, 0.654f, 0.318f, 0.654f}),
            new SceneSpec("rain_on_glass", "Rain on the Glass",
                    "wallpaper-scenes/rain_on_glass.jpg",
                    new float[] {0.309f, 0.335f, 0.818f, 0.335f,
                            0.820f, 0.560f, 0.309f, 0.560f}),
            new SceneSpec("midnight_repair_bench", "Midnight Repair Bench",
                    "wallpaper-scenes/midnight_repair_bench.jpg",
                    new float[] {0.213f, 0.405f, 0.864f, 0.405f,
                            0.870f, 0.689f, 0.208f, 0.689f}),
            new SceneSpec("late_night_attic", "Late-Night Attic",
                    "wallpaper-scenes/late_night_attic.jpg",
                    new float[] {0.233f, 0.371f, 0.866f, 0.371f,
                            0.868f, 0.653f, 0.233f, 0.653f}),
            new SceneSpec("dawn_at_the_motel", "Dawn at the Motel",
                    "wallpaper-scenes/dawn_at_the_motel.jpg",
                    new float[] {0.267f, 0.412f, 0.885f, 0.412f,
                            0.887f, 0.689f, 0.265f, 0.689f})
    };

    private WallpaperScenes() {}

    /** A selectable fullscreen, illustrated-room, or imported-photo scene. */
    public static final class Scene {
        public final String id;
        public final String name;
        /** Relative to the app's assets directory; empty for fullscreen and photos. */
        public final String assetPath;
        /** App-private source image for imported photos; null for bundled scenes. */
        public final File file;
        /** Normalized TL, TR, BR, BL x/y pairs for a room's CRT aperture. */
        public final float[] aperture;

        public Scene(String id, String name, String assetPath, File file, float[] aperture) {
            this.id = id;
            this.name = name;
            this.assetPath = assetPath;
            this.file = file;
            this.aperture = aperture == null ? null : aperture.clone();
        }
    }

    /** Per-scene transform and image treatment, stored independently by scene ID. */
    public static final class Layout {
        public final float x;
        public final float y;
        public final float zoom;
        public final float brightness;
        public final float glow;

        public Layout(float x, float y, float zoom, float brightness, float glow) {
            this.x = x;
            this.y = y;
            this.zoom = zoom;
            this.brightness = brightness;
            this.glow = glow;
        }
    }

    private static final class SceneSpec {
        final String id;
        final String name;
        final String assetPath;
        final float[] aperture;

        SceneSpec(String id, String name, String assetPath, float[] aperture) {
            this.id = id;
            this.name = name;
            this.assetPath = assetPath;
            this.aperture = aperture;
        }

        Scene toScene() {
            return new Scene(id, name, assetPath, null, aperture);
        }
    }

    /** Shared editor/service preference store. Kept separate from game settings. */
    public static SharedPreferences prefs(Context context) {
        if (context == null) throw new IllegalArgumentException("context is required");
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Returns fullscreen, all bundled rooms, and valid imported local photos. */
    public static List<Scene> list(Context context) {
        if (context == null) throw new IllegalArgumentException("context is required");

        ArrayList<Scene> scenes = new ArrayList<>();
        scenes.add(new Scene(FULL_SCREEN, "Full Screen", "", null, null));
        for (SceneSpec spec : PRESETS) scenes.add(spec.toScene());

        File photoDirectory = new File(context.getFilesDir(), PHOTO_DIRECTORY);
        File[] photos = photoDirectory.listFiles();
        if (photos != null) {
            ArrayList<File> validPhotos = new ArrayList<>();
            for (File photo : photos) {
                if (photo != null && photo.isFile() && SHA256.matcher(photo.getName()).matches()) {
                    validPhotos.add(photo);
                }
            }
            Collections.sort(validPhotos,
                    (left, right) -> left.getName().compareTo(right.getName()));
            SharedPreferences preferences = prefs(context);
            for (File photo : validPhotos) {
                String digest = photo.getName();
                String id = PHOTO_ID_PREFIX + digest;
                String name = preferences.getString(PHOTO_NAME_PREFIX + digest, null);
                if (name == null || name.trim().isEmpty()) name = "Custom Photo";
                scenes.add(new Scene(id, name.trim(), "", photo, null));
            }
        }
        return Collections.unmodifiableList(scenes);
    }

    /** Finds a scene by its stable ID, or returns null when it is unavailable. */
    public static Scene find(Context context, String id) {
        if (id == null) return null;
        for (Scene scene : list(context)) {
            if (id.equals(scene.id)) return scene;
        }
        return null;
    }

    /** Selected scene, falling back safely when a previously imported photo is gone. */
    public static String activeId(Context context) {
        SharedPreferences preferences = prefs(context);
        String id = preferences.getString(ACTIVE_ID, FULL_SCREEN);
        return find(context, id) == null ? FULL_SCREEN : id;
    }

    /** Saved layout for this scene, or its default when it has not been edited. */
    public static Layout layout(Context context, String id) {
        if (id == null || find(context, id) == null) return defaultLayout(id);
        SharedPreferences preferences = prefs(context);
        String prefix = layoutPrefix(id);
        if (!preferences.contains(prefix + "x")
                || !preferences.contains(prefix + "y")
                || !preferences.contains(prefix + "zoom")
                || !preferences.contains(prefix + "brightness")
                || !preferences.contains(prefix + "glow")) {
            return defaultLayout(id);
        }

        Layout saved = new Layout(
                preferences.getFloat(prefix + "x", 0.0f),
                preferences.getFloat(prefix + "y", 0.0f),
                preferences.getFloat(prefix + "zoom", 1.0f),
                preferences.getFloat(prefix + "brightness", 1.0f),
                preferences.getFloat(prefix + "glow", 0.0f));
        return isValid(saved) ? saved : defaultLayout(id);
    }

    /** Centered defaults for fullscreen and photos; subtle glow for CRT-room presets. */
    public static Layout defaultLayout(String id) {
        float glow = isPreset(id) ? 0.18f : 0.0f;
        return new Layout(0.0f, 0.0f, 1.0f, 1.0f, glow);
    }

    /** Atomically persists the selected scene and only that scene's editor layout. */
    public static void apply(Context context, String id, Layout layout) {
        if (context == null) throw new IllegalArgumentException("context is required");
        if (find(context, id) == null) throw new IllegalArgumentException("unknown wallpaper scene");
        if (!isValid(layout)) throw new IllegalArgumentException("invalid wallpaper layout");

        String prefix = layoutPrefix(id);
        prefs(context).edit()
                .putString(ACTIVE_ID, id)
                .putFloat(prefix + "x", layout.x)
                .putFloat(prefix + "y", layout.y)
                .putFloat(prefix + "zoom", layout.zoom)
                .putFloat(prefix + "brightness", layout.brightness)
                .putFloat(prefix + "glow", layout.glow)
                .apply();
    }

    private static String layoutPrefix(String id) {
        return LAYOUT_PREFIX + id + "_";
    }

    private static boolean isPreset(String id) {
        if (id == null) return false;
        for (SceneSpec preset : PRESETS) {
            if (preset.id.equals(id)) return true;
        }
        return false;
    }

    static boolean isValid(Layout layout) {
        return layout != null
                && inRange(layout.x, MIN_OFFSET, MAX_OFFSET)
                && inRange(layout.y, MIN_OFFSET, MAX_OFFSET)
                && inRange(layout.zoom, MIN_ZOOM, MAX_ZOOM)
                && inRange(layout.brightness, MIN_BRIGHTNESS, MAX_BRIGHTNESS)
                && inRange(layout.glow, MIN_GLOW, MAX_GLOW);
    }

    private static boolean inRange(float value, float min, float max) {
        return !Float.isNaN(value) && !Float.isInfinite(value) && value >= min && value <= max;
    }

    /** Resolves saved positions in aperture coordinates, before perspective mapping. */
    static float apertureOffset(float position, float zoom) {
        // At either travel limit, at least 65% of the smaller span remains
        // visible along this axis. All existing slider values use this range.
        float travel = (1f + zoom) * 0.5f - MIN_VISIBLE_SPAN * Math.min(1f, zoom);
        return position * 2f * travel;
    }
}
