package com.doomscape.wallpaper;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Process;
import android.os.SystemClock;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Low-frequency process metrics and per-view FPS for the wallpaper and editor. */
final class PerformanceOverlay {
    private static final long SAMPLE_MS = 1000L;
    private static final String GPU_LINE = "GPU unavailable";
    private static final ThreadPoolExecutor RAM_READER = new ThreadPoolExecutor(
            0, 1, 10L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), task -> {
                Thread thread = new Thread(task, "performance-overlay-ram");
                thread.setDaemon(true);
                thread.setPriority(Thread.MIN_PRIORITY);
                return thread;
            });
    private static long lastRamRequest = -SAMPLE_MS;
    private static volatile boolean ramReadPending;
    private static volatile long rssKb = -1;

    private final String viewLabel;
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint background = new Paint(Paint.ANTI_ALIAS_FLAG);
    private boolean enabled;
    private long lastSample = -1;
    private long lastCpu;
    private long lastFrame = -1;
    private long lastEpoch = -1;
    private String fpsLine;
    private String capsLine;
    private String engineCapLine;
    private String resourceLine;
    private int layoutWidth;
    private int layoutHeight;
    private float panelWidth;

    PerformanceOverlay(String viewLabel) {
        this.viewLabel = viewLabel;
        text.setTypeface(Typeface.MONOSPACE);
        text.setColor(0xFFF5F5F5);
        background.setColor(0xDE101216);
    }

    void setEnabled(boolean value) {
        if (enabled == value) return;
        enabled = value;
        reset();
    }

    boolean isEnabled() {
        return enabled;
    }

    void reset() {
        lastSample = -1;
        lastFrame = -1;
        lastEpoch = -1;
    }

    void draw(Canvas canvas, FrameRate frameRate, Settings.FramePacing pacing,
            boolean controlsEngine) {
        long now = SystemClock.uptimeMillis();
        if (lastSample < 0 || now - lastSample >= SAMPLE_MS) {
            sample(now, frameRate, pacing, controlsEngine);
        }

        int width = canvas.getWidth();
        int height = canvas.getHeight();
        if (width != layoutWidth || height != layoutHeight) {
            layoutWidth = width;
            layoutHeight = height;
            text.setTextSize(Math.min(width * 0.028f, height * 0.038f));
            panelWidth = Math.max(Math.max(text.measureText(fpsLine), text.measureText(capsLine)),
                    Math.max(text.measureText(engineCapLine),
                            Math.max(text.measureText(resourceLine), text.measureText(GPU_LINE))));
            float maxWidth = width - 4 * text.getTextSize();
            if (maxWidth > 0 && panelWidth > maxWidth) {
                text.setTextSize(text.getTextSize() * maxWidth / panelWidth);
                panelWidth = maxWidth;
            }
        }
        float size = text.getTextSize();
        float padding = size * 0.60f;
        float right = width - padding;
        float left = right - panelWidth - 2 * padding;
        float top = height * 0.15f;
        float spacing = size * 1.30f;
        float bottom = top + 5 * spacing + padding;
        canvas.drawRoundRect(left, top, right, bottom, padding, padding, background);
        float x = left + padding;
        float y = top + padding + size;
        canvas.drawText(fpsLine, x, y, text);
        canvas.drawText(capsLine, x, y + spacing, text);
        canvas.drawText(engineCapLine, x, y + 2 * spacing, text);
        canvas.drawText(resourceLine, x, y + 3 * spacing, text);
        canvas.drawText(GPU_LINE, x, y + 4 * spacing, text);
    }

    private void sample(long now, FrameRate frameRate, Settings.FramePacing pacing,
            boolean controlsEngine) {
        DoomGame game = DoomGame.get();
        long epoch = game.getEpoch();
        long frame = game.peekFrameId();
        long cpu = Process.getElapsedCpuTime();
        long elapsed = lastSample < 0 ? 0 : now - lastSample;
        long engineFps = rate(epoch >= 0 && epoch == lastEpoch && lastFrame >= 0
                && frame >= 0 ? frame - lastFrame : -1, elapsed, 1000);
        long cpuPercent = rate(cpu - lastCpu, elapsed, 100);
        fpsLine = "Game " + value(engineFps, "") + " · " + viewLabel + " "
                + value(frameRate.get(), "") + " FPS";
        capsLine = "Requested " + pacing.requested + " · " + viewLabel + " cap "
                + pacing.viewCap + " FPS";
        int actualCap = game.getNativeRenderCap();
        String detail = controlsEngine
                ? (actualCap == pacing.nativeCap ? pacing.reason : "target " + pacing.nativeCap)
                : "shared engine";
        engineCapLine = "Game cap " + value(actualCap, "") + " FPS"
                + (detail.isEmpty() ? "" : " (" + detail + ")");
        long ram = rssKb;
        resourceLine = "CPU " + value(cpuPercent, "%") + " · RAM "
                + value(ram >= 0 ? (ram + 512) / 1024 : -1, " MiB");
        layoutWidth = 0;
        requestRam(now);
        lastSample = now;
        lastCpu = cpu;
        lastFrame = frame;
        lastEpoch = epoch;
    }

    /** Each surface supplies its own successful post or draw count. */
    static final class FrameRate {
        private long windowStart = -1;
        private int frames;
        private volatile int fps = -1;

        void reset() {
            windowStart = -1;
            frames = 0;
            fps = -1;
        }

        void record() {
            sample(SystemClock.uptimeMillis());
            frames++;
        }

        void sample(long now) {
            if (windowStart < 0) windowStart = now;
            long elapsed = now - windowStart;
            if (elapsed < SAMPLE_MS) return;
            fps = (int) rate(frames, elapsed, 1000);
            windowStart = now;
            frames = 0;
        }

        int get() { return fps; }
    }

    static long rate(long change, long elapsedMs, int scale) {
        return change < 0 || elapsedMs <= 0 ? -1 : Math.round((double) change * scale / elapsedMs);
    }

    private static String value(long number, String unit) {
        return number < 0 ? "—" : number + unit;
    }

    /** Both viewers draw on the main looper and share one asynchronous RSS reading. */
    private static void requestRam(long now) {
        if (ramReadPending || now - lastRamRequest < SAMPLE_MS) return;
        lastRamRequest = now;
        ramReadPending = true;
        RAM_READER.execute(() -> {
            try {
                rssKb = DiagResources.rssKb();
            } finally {
                ramReadPending = false;
            }
        });
    }
}
