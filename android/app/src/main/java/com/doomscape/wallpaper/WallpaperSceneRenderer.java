package com.doomscape.wallpaper;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.ColorSpace;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Draws a selected photo/room scene and maps the live game image into it. */
public final class WallpaperSceneRenderer implements AutoCloseable {
    private static final int MAX_DECODE_SIDE = 2048;
    private static final int MAX_BACKGROUND_PIXELS = 24 * 1024 * 1024 / 4;
    private static final float DEFAULT_GLOW_ALPHA = 34.0f;
    private static final long GLOW_FADE_MS = 1500L;
    private static final float[] GLOW_EXPANSION = {1.14f, 1.09f, 1.045f};
    private static final float[] GLOW_LAYER_ALPHA = {0.20f, 0.28f, 0.42f};

    private final AssetManager assets;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService imageLoader = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "wallpaper-scene-loader");
        thread.setDaemon(true);
        return thread;
    });
    private WallpaperScenes.Scene scene = fullscreenScene();
    private WallpaperScenes.Layout layout =
            WallpaperScenes.defaultLayout(WallpaperScenes.FULL_SCREEN);
    private String requestedKey = keyFor(scene);
    private String loadedKey = requestedKey;
    private Bitmap loadedBitmap;
    private volatile Runnable invalidationListener;
    private boolean closed;
    private long loadGeneration;

    private final Paint photoPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint edgePhotoPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Canvas backgroundCanvas = new Canvas();
    private final Rect fullSource = new Rect();
    private final Rect fullDestination = new Rect();
    private final Rect coverSource = new Rect();
    private final Rect localGameRect = new Rect(0, 0, 800, 600);
    private final RectF photoRect = new RectF();
    private final Path aperturePath = new Path();
    private final Path glowPath = new Path();
    private final Matrix warp = new Matrix();
    private final float[] sourceQuad = {0f, 0f, 800f, 0f, 800f, 600f, 0f, 600f};
    private final float[] baseQuad = new float[8];
    private final float[] expandedQuad = new float[8];

    private int cachedPhotoWidth = -1;
    private int cachedPhotoHeight = -1;
    private int cachedCanvasWidth = -1;
    private int cachedCanvasHeight = -1;
    private float cachedBrightness = 1f;
    private Bitmap background;
    private int backgroundWidth;
    private int backgroundHeight;
    private float backgroundBrightness = Float.NaN;
    private int lastGlowColor = Color.rgb(48, 64, 82);
    private long lastGlowAtMs;

    public WallpaperSceneRenderer(Context context) {
        if (context == null) throw new IllegalArgumentException("context is required");
        Context app = context.getApplicationContext();
        Context applicationContext = app == null ? context : app;
        this.assets = applicationContext.getAssets();
        maskPaint.setColor(Color.BLACK);
        edgePhotoPaint.setAlpha(72);
        glowPaint.setStyle(Paint.Style.FILL);
    }

    /**
     * Selects a scene/layout. Image decoding is asynchronous and only happens
     * when the scene image changes; changing its sliders does not decode again.
     */
    public void setScene(WallpaperScenes.Scene nextScene, WallpaperScenes.Layout nextLayout) {
        WallpaperScenes.Scene selected = nextScene == null ? fullscreenScene() : nextScene;
        WallpaperScenes.Layout selectedLayout = !WallpaperScenes.isValid(nextLayout)
                ? WallpaperScenes.defaultLayout(selected.id) : nextLayout;
        String loadKey;
        long generation;
        boolean shouldLoad;

        synchronized (this) {
            if (closed) return;
            WallpaperScenes.Scene previous = scene;
            scene = selected;
            layout = selectedLayout;
            if (sameImageSource(previous, selected)) return;
            loadKey = keyFor(selected);
            requestedKey = loadKey;
            generation = ++loadGeneration;
            shouldLoad = needsImage(selected);
            replaceLoadedBitmap(null, shouldLoad ? null : loadKey);
        }

        if (!shouldLoad) {
            invalidatePreview();
            return;
        }

        try {
            imageLoader.execute(() -> loadAndPublish(selected, loadKey, generation));
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // close() may shut down the loader before this request is queued.
        }
    }

    /** Optional callback for an editor preview after its asynchronous image arrives. */
    public void setInvalidationListener(Runnable listener) {
        invalidationListener = listener;
    }

    /**
     * Draws the scene and live Doom frame, preserving the engine frame outcome.
     * Fullscreen with glow disabled takes the original blit path directly.
     */
    public synchronized DoomGame.DrawOutcome draw(
            Canvas canvas, Rect fullscreenDest, long[] stageMs, float glowMultiplier) {
        if (canvas == null || fullscreenDest == null) return DoomGame.DrawOutcome.FAILED;

        WallpaperScenes.Scene selected = scene;
        WallpaperScenes.Layout selectedLayout = layout;
        if (selected == null || WallpaperScenes.FULL_SCREEN.equals(selected.id)) {
            return drawFullscreen(canvas, fullscreenDest, stageMs, selectedLayout, glowMultiplier);
        }

        int width = canvas.getWidth();
        int height = canvas.getHeight();
        if (width <= 0 || height <= 0) return DoomGame.DrawOutcome.FAILED;

        Bitmap photo = currentBitmap();
        long clearStart = SystemClock.elapsedRealtime();
        // The Floor Model lamp crosses the edge of a cover crop on tall displays.
        boolean fillWithCover = !WallpaperScenes.FLOOR_MODEL.equals(selected.id);
        calculatePhotoRect(photo, width, height);
        drawSceneBackground(canvas, photo, width, height,
                selectedLayout.brightness, fillWithCover);
        if (stageMs != null && stageMs.length > FrameTrace.STAGE_CLEAR) {
            stageMs[FrameTrace.STAGE_CLEAR] = SystemClock.elapsedRealtime() - clearStart;
        }

        if (isPreset(selected)) {
            if (!validAperture(selected.aperture)) {
                makeDefaultAperture(photoRect, baseQuad);
                buildQuadPath(aperturePath, baseQuad);
            } else {
                mapNormalizedQuad(selected.aperture, photoRect, baseQuad);
                buildQuadPath(aperturePath, baseQuad);
            }
        } else {
            makeDefaultAperture(photoRect, baseQuad);
            buildQuadPath(aperturePath, baseQuad);
        }

        float glowStrength = glowStrength(selectedLayout.glow, glowMultiplier);
        drawApertureGlow(canvas, baseQuad, glowStrength, photoRect);
        canvas.drawPath(aperturePath, maskPaint);

        DoomGame.DrawOutcome outcome = drawGameWarped(canvas, baseQuad, selectedLayout, stageMs);
        rememberAcceptedColor(outcome, glowStrength);
        return outcome;
    }

    /** Stops queued work and releases scene images without waiting for I/O. */
    @Override
    public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            loadGeneration++;
            replaceLoadedBitmap(null, null);
        }
        imageLoader.shutdownNow();
        invalidationListener = null;
    }

    private DoomGame.DrawOutcome drawFullscreen(
            Canvas canvas, Rect dest, long[] stageMs,
            WallpaperScenes.Layout selectedLayout, float glowMultiplier) {
        float strength = selectedLayout == null ? 0f
                : glowStrength(selectedLayout.glow, glowMultiplier);
        boolean enabled = strength > 0f;
        if (enabled && !isFullCanvas(dest, canvas.getWidth(), canvas.getHeight())) {
            drawFitGlow(canvas, dest, strength);
        }
        DoomGame.DrawOutcome outcome = DoomGame.get().drawOutcome(canvas, dest, stageMs);
        if (enabled && isFullCanvas(dest, canvas.getWidth(), canvas.getHeight())) {
            drawFillEdgeGlow(canvas, strength);
        }
        rememberAcceptedColor(outcome, enabled ? strength : 0f);
        return outcome;
    }

    private void drawSceneBackground(Canvas canvas, Bitmap bitmap, int width, int height,
            float brightness, boolean fillWithCover) {
        if (bitmap == null) {
            canvas.drawColor(Color.BLACK);
            return;
        }
        configureBrightness(brightness);
        fullDestination.set(0, 0, width, height);
        if (canCacheBackground(canvas, bitmap, width, height)) {
            prepareBackground(bitmap, width, height, fillWithCover);
            if (background != null) {
                canvas.drawBitmap(background, null, fullDestination, null);
                return;
            }
        } else {
            releaseBackground();
        }
        paintSceneBackground(canvas, bitmap, width, height, fillWithCover);
    }

    private boolean canCacheBackground(Canvas canvas, Bitmap bitmap, int width, int height) {
        if (canvas.isHardwareAccelerated() || (long) width * height > MAX_BACKGROUND_PIXELS) {
            return false;
        }
        // Keep the direct color conversion for photos with non-sRGB profiles.
        if (Build.VERSION.SDK_INT >= 26) {
            ColorSpace colorSpace = bitmap.getColorSpace();
            return colorSpace == null || colorSpace.isSrgb();
        }
        return true;
    }

    private void prepareBackground(Bitmap bitmap, int width, int height, boolean fillWithCover) {
        try {
            if (backgroundWidth != width || backgroundHeight != height) {
                releaseBackground();
                // Remember the attempted size so allocation failure falls back for this surface.
                backgroundWidth = width;
                backgroundHeight = height;
                background = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                background.setHasAlpha(false);
            }
            if (background != null && backgroundBrightness != cachedBrightness) {
                // Bake the opaque room once so steady-state software frames use a 1:1 copy.
                // The aperture, glow, and game frame are still drawn live in their original order.
                backgroundCanvas.setBitmap(background);
                try {
                    paintSceneBackground(backgroundCanvas, bitmap, width, height, fillWithCover);
                } finally {
                    backgroundCanvas.setBitmap(null);
                }
                backgroundBrightness = cachedBrightness;
            }
        } catch (OutOfMemoryError ignored) {
            if (background != null) background.recycle();
            background = null;
        }
    }

    private void paintSceneBackground(Canvas canvas, Bitmap bitmap, int width, int height,
            boolean fillWithCover) {
        canvas.drawColor(Color.BLACK);
        fullSource.set(0, 0, bitmap.getWidth(), bitmap.getHeight());

        // A very wide surface can crop a calibrated portrait CRT out of a
        // cover-fit image. Keep the complete authored crop centered and use a
        // dimmed cover image only for the surrounding edge space.
        if (fillWithCover && (photoRect.width() < width - 1f || photoRect.height() < height - 1f)) {
            calculateCenterCoverSource(bitmap.getWidth(), bitmap.getHeight(), width, height,
                    coverSource);
            canvas.drawBitmap(bitmap, coverSource, fullDestination, edgePhotoPaint);
        }
        canvas.drawBitmap(bitmap, fullSource, photoRect, photoPaint);
    }

    private void configureBrightness(float brightness) {
        float value = clamp(brightness, 0.25f, 1.5f);
        if (Math.abs(value - cachedBrightness) < 0.001f) return;
        cachedBrightness = value;
        if (Math.abs(value - 1f) < 0.001f) {
            photoPaint.setColorFilter(null);
            edgePhotoPaint.setColorFilter(null);
            return;
        }
        float[] matrix = {
                value, 0, 0, 0, 0,
                0, value, 0, 0, 0,
                0, 0, value, 0, 0,
                0, 0, 0, 1, 0
        };
        ColorMatrixColorFilter filter = new ColorMatrixColorFilter(matrix);
        photoPaint.setColorFilter(filter);
        edgePhotoPaint.setColorFilter(filter);
    }

    private void calculatePhotoRect(Bitmap bitmap, int width, int height) {
        if (bitmap == null || bitmap.getWidth() <= 0 || bitmap.getHeight() <= 0) {
            photoRect.set(0, 0, width, height);
            cachedPhotoWidth = -1;
            cachedPhotoHeight = -1;
            cachedCanvasWidth = width;
            cachedCanvasHeight = height;
            return;
        }
        int bw = bitmap.getWidth();
        int bh = bitmap.getHeight();
        if (bw == cachedPhotoWidth && bh == cachedPhotoHeight
                && width == cachedCanvasWidth && height == cachedCanvasHeight
                && photoRect.width() > 0f && photoRect.height() > 0f) {
            return;
        }
        cachedPhotoWidth = bw;
        cachedPhotoHeight = bh;
        cachedCanvasWidth = width;
        cachedCanvasHeight = height;
        float scale = Math.min((float) width / bw, (float) height / bh);
        float drawnWidth = bw * scale;
        float drawnHeight = bh * scale;
        float left = (width - drawnWidth) * 0.5f;
        float top = (height - drawnHeight) * 0.5f;
        photoRect.set(left, top, left + drawnWidth, top + drawnHeight);
    }

    private void calculateCenterCoverSource(int bitmapWidth, int bitmapHeight,
            int width, int height, Rect source) {
        float bitmapAspect = (float) bitmapWidth / bitmapHeight;
        float viewAspect = (float) width / height;
        if (bitmapAspect > viewAspect) {
            int sourceWidth = Math.max(1, Math.round(bitmapHeight * viewAspect));
            int left = (bitmapWidth - sourceWidth) / 2;
            source.set(left, 0, left + sourceWidth, bitmapHeight);
        } else {
            int sourceHeight = Math.max(1, Math.round(bitmapWidth / viewAspect));
            int top = (bitmapHeight - sourceHeight) / 2;
            source.set(0, top, bitmapWidth, top + sourceHeight);
        }
    }

    private void mapNormalizedQuad(float[] normalized, RectF photo, float[] out) {
        for (int i = 0; i < 8; i += 2) {
            out[i] = photo.left + normalized[i] * photo.width();
            out[i + 1] = photo.top + normalized[i + 1] * photo.height();
        }
    }

    private void makeDefaultAperture(RectF photo, float[] out) {
        float width = Math.min(photo.width() * 0.84f, photo.height() * 0.48f);
        float height = width * 0.75f;
        float left = photo.centerX() - width * 0.5f;
        float top = photo.centerY() - height * 0.5f;
        out[0] = left;          out[1] = top;
        out[2] = left + width;  out[3] = top;
        out[4] = left + width;  out[5] = top + height;
        out[6] = left;          out[7] = top + height;
    }

    private DoomGame.DrawOutcome drawGameWarped(Canvas canvas, float[] aperture,
            WallpaperScenes.Layout layout, long[] stageMs) {
        if (!warp.setPolyToPoly(sourceQuad, 0, aperture, 0, 4)) {
            return DoomGame.DrawOutcome.FAILED;
        }
        int save = canvas.save();
        try {
            canvas.clipPath(aperturePath);
            canvas.concat(warp);
            float width = localGameRect.width();
            float height = localGameRect.height();
            canvas.translate(width * WallpaperScenes.apertureOffset(layout.x, layout.zoom),
                    height * WallpaperScenes.apertureOffset(layout.y, layout.zoom));
            canvas.scale(layout.zoom, layout.zoom, width / 2f, height / 2f);
            return DoomGame.get().drawOutcome(canvas, localGameRect, stageMs);
        } finally {
            canvas.restoreToCount(save);
        }
    }

    private void drawApertureGlow(Canvas canvas, float[] aperture, float strength, RectF photo) {
        if (strength <= 0f || lastGlowAtMs <= 0L) return;
        float fade = clamp(1f - (SystemClock.elapsedRealtime() - lastGlowAtMs)
                / (float) GLOW_FADE_MS, 0f, 1f);
        if (fade <= 0f) return;
        float radius = Math.max(1f, Math.min(photo.width(), photo.height()) * 0.022f);
        for (int layer = 0; layer < GLOW_EXPANSION.length; layer++) {
            expandQuad(aperture, expandedQuad, GLOW_EXPANSION[layer], radius);
            buildQuadPath(glowPath, expandedQuad);
            glowPaint.setColor(lastGlowColor);
            glowPaint.setAlpha(Math.round(
                    DEFAULT_GLOW_ALPHA * strength * fade * GLOW_LAYER_ALPHA[layer]));
            canvas.drawPath(glowPath, glowPaint);
        }
    }

    private void drawFitGlow(Canvas canvas, Rect dest, float strength) {
        if (!hasRecentGlow()) return;
        float alpha = glowAlpha(strength);
        if (alpha <= 0f) return;
        int width = canvas.getWidth();
        int height = canvas.getHeight();
        float band = Math.max(1f, Math.min(dest.width(), dest.height()) * 0.045f);
        glowPaint.setColor(lastGlowColor);
        drawVerticalGlowBand(canvas, 0, Math.max(0, dest.top - band), width,
                Math.min(height, dest.top), alpha, true);
        drawVerticalGlowBand(canvas, 0, Math.max(0, dest.bottom), width,
                Math.min(height, dest.bottom + band), alpha, false);
        drawHorizontalGlowBand(canvas, Math.max(0, dest.left - band), Math.max(0, dest.top),
                Math.min(width, dest.left), Math.min(height, dest.bottom), alpha, true);
        drawHorizontalGlowBand(canvas, Math.max(0, dest.right), Math.max(0, dest.top),
                Math.min(width, dest.right + band), Math.min(height, dest.bottom), alpha, false);
    }

    private void drawFillEdgeGlow(Canvas canvas, float strength) {
        if (!hasRecentGlow()) return;
        float alpha = glowAlpha(strength);
        if (alpha <= 0f) return;
        int width = canvas.getWidth();
        int height = canvas.getHeight();
        float band = Math.max(1f, Math.min(width, height) * 0.024f);
        glowPaint.setColor(lastGlowColor);
        // A restrained tint only on the outer screen edge; the game image
        // remains untouched everywhere else.
        int layers = 4;
        float layerHeight = band / layers;
        float layerWidth = band / layers;
        for (int i = 0; i < layers; i++) {
            float fraction = (float) i / layers;
            float layerAlpha = alpha * (1f - fraction * 0.72f) * 0.34f;
            float top = i * layerHeight;
            float bottom = Math.min(height, (i + 1) * layerHeight);
            float left = i * layerWidth;
            float right = Math.min(width, (i + 1) * layerWidth);
            drawSolidBand(canvas, 0, top, width, bottom, layerAlpha);
            drawSolidBand(canvas, 0, height - bottom, width, height - top, layerAlpha);
            drawSolidBand(canvas, left, band, right, height - band, layerAlpha * 0.85f);
            drawSolidBand(canvas, width - right, band, width - left,
                    height - band, layerAlpha * 0.85f);
        }
    }

    private void drawVerticalGlowBand(Canvas canvas, float left, float top, float right,
            float bottom, float alpha, boolean strongAtBottom) {
        float extent = bottom - top;
        if (extent <= 0f || right <= left) return;
        int layers = 4;
        for (int i = 0; i < layers; i++) {
            float f0 = (float) i / layers;
            float f1 = (float) (i + 1) / layers;
            float strength = strongAtBottom ? f1 : 1f - f0;
            drawSolidBand(canvas, left, top + extent * f0,
                    right, top + extent * f1, alpha * strength * 0.55f);
        }
    }

    private void drawHorizontalGlowBand(Canvas canvas, float left, float top, float right,
            float bottom, float alpha, boolean strongAtRight) {
        float extent = right - left;
        if (extent <= 0f || bottom <= top) return;
        int layers = 4;
        for (int i = 0; i < layers; i++) {
            float f0 = (float) i / layers;
            float f1 = (float) (i + 1) / layers;
            float strength = strongAtRight ? f1 : 1f - f0;
            drawSolidBand(canvas, left + extent * f0, top,
                    left + extent * f1, bottom, alpha * strength * 0.55f);
        }
    }

    private void drawSolidBand(Canvas canvas, float left, float top, float right,
            float bottom, float alpha) {
        if (right <= left || bottom <= top || alpha <= 0f) return;
        glowPaint.setAlpha(Math.round(clamp(alpha, 0f, 36f)));
        canvas.drawRect(left, top, right, bottom, glowPaint);
    }

    private boolean hasRecentGlow() {
        return lastGlowAtMs > 0L
                && SystemClock.elapsedRealtime() - lastGlowAtMs < GLOW_FADE_MS;
    }

    private float glowAlpha(float strength) {
        float fade = clamp(1f - (SystemClock.elapsedRealtime() - lastGlowAtMs)
                / (float) GLOW_FADE_MS, 0f, 1f);
        return DEFAULT_GLOW_ALPHA * strength * fade;
    }

    private void expandQuad(float[] source, float[] out, float factor, float radius) {
        float cx = 0f;
        float cy = 0f;
        for (int i = 0; i < 8; i += 2) {
            cx += source[i] * 0.25f;
            cy += source[i + 1] * 0.25f;
        }
        for (int i = 0; i < 8; i += 2) {
            float dx = source[i] - cx;
            float dy = source[i + 1] - cy;
            out[i] = cx + dx * factor + Math.signum(dx) * radius;
            out[i + 1] = cy + dy * factor + Math.signum(dy) * radius;
        }
    }

    private void rememberAcceptedColor(DoomGame.DrawOutcome outcome, float strength) {
        if (outcome != DoomGame.DrawOutcome.FRESH || strength <= 0f) return;
        lastGlowColor = DoomGame.get().samplePublishedFrameColor();
        lastGlowAtMs = SystemClock.elapsedRealtime();
    }

    private float glowStrength(float configured, float multiplier) {
        return clamp(configured, 0f, 1f) * clamp(multiplier, 0f, 1f);
    }

    private boolean isFullCanvas(Rect rect, int width, int height) {
        return rect.left <= 0 && rect.top <= 0 && rect.right >= width && rect.bottom >= height;
    }

    private void buildQuadPath(Path path, float[] quad) {
        path.reset();
        path.moveTo(quad[0], quad[1]);
        path.lineTo(quad[2], quad[3]);
        path.lineTo(quad[4], quad[5]);
        path.lineTo(quad[6], quad[7]);
        path.close();
    }

    private boolean validAperture(float[] aperture) {
        if (aperture == null || aperture.length != 8) return false;
        float minX = 1f;
        float minY = 1f;
        float maxX = 0f;
        float maxY = 0f;
        for (int i = 0; i < 8; i += 2) {
            if (Float.isNaN(aperture[i]) || Float.isNaN(aperture[i + 1])
                    || Float.isInfinite(aperture[i]) || Float.isInfinite(aperture[i + 1])) {
                return false;
            }
            minX = Math.min(minX, aperture[i]);
            maxX = Math.max(maxX, aperture[i]);
            minY = Math.min(minY, aperture[i + 1]);
            maxY = Math.max(maxY, aperture[i + 1]);
        }
        return maxX - minX > 0.02f && maxY - minY > 0.02f
                && minX >= -0.25f && minY >= -0.25f && maxX <= 1.25f && maxY <= 1.25f;
    }

    private boolean isPreset(WallpaperScenes.Scene selected) {
        return selected.aperture != null && selected.file == null;
    }

    private Bitmap currentBitmap() {
        String key = requestedKey;
        Bitmap bitmap = loadedBitmap;
        return key.equals(loadedKey) && bitmap != null && !bitmap.isRecycled() ? bitmap : null;
    }

    private boolean sameImageSource(WallpaperScenes.Scene left, WallpaperScenes.Scene right) {
        if (left == right) return true;
        if (left == null || right == null || !left.id.equals(right.id)) return false;
        if (left.file != null || right.file != null) {
            return left.file != null && right.file != null
                    && left.file.equals(right.file);
        }
        return left.assetPath == null ? right.assetPath == null
                : left.assetPath.equals(right.assetPath);
    }

    private void loadAndPublish(WallpaperScenes.Scene selected, String key, long generation) {
        Bitmap decoded = decode(selected);
        synchronized (this) {
            if (closed || generation != loadGeneration || !key.equals(requestedKey)) {
                if (decoded != null && !decoded.isRecycled()) decoded.recycle();
                return;
            }
            replaceLoadedBitmap(decoded, key);
        }
        invalidatePreview();
    }

    /** Updates the source and its derived raster while holding the draw lock. */
    private void replaceLoadedBitmap(Bitmap bitmap, String key) {
        Bitmap old = loadedBitmap;
        loadedBitmap = bitmap;
        loadedKey = key;
        releaseBackground();
        if (old != null && old != bitmap && !old.isRecycled()) old.recycle();
    }

    synchronized void releaseBackground() {
        if (background != null) background.recycle();
        background = null;
        backgroundWidth = 0;
        backgroundHeight = 0;
        backgroundBrightness = Float.NaN;
    }

    private Bitmap decode(WallpaperScenes.Scene selected) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            decodeBounds(selected, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

            int sample = 1;
            while (bounds.outWidth / sample > MAX_DECODE_SIDE
                    || bounds.outHeight / sample > MAX_DECODE_SIDE) {
                sample *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            options.inDither = false;
            if (selected.file != null) {
                return BitmapFactory.decodeFile(selected.file.getAbsolutePath(), options);
            }
            try (InputStream input = assets.open(selected.assetPath)) {
                return BitmapFactory.decodeStream(input, null, options);
            }
        } catch (Exception | OutOfMemoryError ignored) {
            return null;
        }
    }

    private void decodeBounds(WallpaperScenes.Scene selected, BitmapFactory.Options options)
            throws Exception {
        if (selected.file != null) {
            BitmapFactory.decodeFile(selected.file.getAbsolutePath(), options);
            return;
        }
        try (InputStream input = assets.open(selected.assetPath)) {
            BitmapFactory.decodeStream(input, null, options);
        }
    }

    private boolean needsImage(WallpaperScenes.Scene selected) {
        return selected != null && !WallpaperScenes.FULL_SCREEN.equals(selected.id)
                && (selected.file != null || (selected.assetPath != null
                && !selected.assetPath.isEmpty()));
    }

    private void invalidatePreview() {
        Runnable listener = invalidationListener;
        if (listener == null) return;
        mainHandler.post(() -> {
            Runnable current = invalidationListener;
            if (current != null) current.run();
        });
    }

    private static WallpaperScenes.Scene fullscreenScene() {
        return new WallpaperScenes.Scene(WallpaperScenes.FULL_SCREEN,
                "Full Screen", "", null, null);
    }

    private static String keyFor(WallpaperScenes.Scene selected) {
        if (selected == null || WallpaperScenes.FULL_SCREEN.equals(selected.id)) return "fullscreen";
        if (selected.file != null) {
            File file = selected.file;
            return selected.id + "|" + file.getAbsolutePath() + "|"
                    + file.length() + "|" + file.lastModified();
        }
        return selected.id + "|" + selected.assetPath;
    }

    private float clamp(float value, float min, float max) {
        if (Float.isNaN(value) || Float.isInfinite(value)) return min;
        return Math.max(min, Math.min(max, value));
    }
}
