package com.doomscape.wallpaper;

import android.content.Context;
import android.content.res.AssetManager;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Process-wide, single-flight preparation of the game files used by Eternity.
 *
 * Both Settings and a wallpaper preview use this same operation. Subscribers
 * receive the result of the operation they joined, so an Activity recreation
 * during the copy does not mistake "already running" for success.
 */
final class GameDataPreparation {
    interface Listener {
        void onComplete(ExtractResult result);
    }

    static final class Progress {
        final long done;
        final long total;
        final int filesDone;
        final int filesTotal;

        Progress(long done, long total, int filesDone, int filesTotal) {
            this.done = done;
            this.total = total;
            this.filesDone = filesDone;
            this.filesTotal = filesTotal;
        }
    }

    private static final String TAG = "DoomScape";
    private static final long SPACE_HEADROOM = 2_000_000L;
    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** Listeners waiting on the current operation and their request tokens. */
    private static final Map<Listener, Long> listeners = new LinkedHashMap<>();
    /** Latest subscription token, so lifecycle cancellation can revoke posted callbacks. */
    private static final Map<Listener, Long> latestSubscriptions = new HashMap<>();

    private static boolean running;
    private static long nextSubscriptionToken;
    private static ExtractResult lastResult;
    private static File preparedDirectory;
    private static Map<String, Long> preparedPlan;
    private static Progress progress = new Progress(0, 0, 0, 0);

    private GameDataPreparation() {}

    /**
     * Join the current operation or reuse its result. A caller retries a prior
     * failure only when the user or a newly visible preview asks to try again.
     */
    static void prepare(Context context, Listener listener, boolean retryFailure) {
        final Context app = context.getApplicationContext();
        ExtractResult cached = null;
        Long cachedToken = null;
        boolean start = false;

        synchronized (LOCK) {
            Long token = registerListenerLocked(listener);
            if (running) {
                return;
            }
            if (lastResult != null && !lastResult.ok() && !retryFailure) {
                cached = lastResult;
                cachedToken = token;
            } else if (lastResult != null && lastResult.ok()
                    && preparedDirectory != null && preparedPlan != null
                    && preparedDirectory.equals(app.getFilesDir())
                    && filesMatch(preparedDirectory, preparedPlan)) {
                cached = lastResult;
                cachedToken = token;
            } else {
                running = true;
                progress = new Progress(0, 0, 0, 0);
                if (listener != null) listeners.put(listener, token);
                start = true;
            }
        }

        if (cached != null) {
            postResult(listener, cached, cachedToken);
        } else if (start) {
            new Thread(() -> runPreparation(app), "doom-game-data").start();
        }
    }

    /** Stop retaining a screen or Engine that no longer wants the result. */
    static void removeListener(Listener listener) {
        if (listener == null) return;
        synchronized (LOCK) {
            listeners.remove(listener);
            latestSubscriptions.remove(listener);
        }
    }

    static Progress getProgress() {
        synchronized (LOCK) {
            return progress;
        }
    }

    private static void runPreparation(Context app) {
        final Map<String, Long> plan = new LinkedHashMap<>();
        ExtractResult result;
        try {
            result = extractAssets(app, plan);
        } catch (Throwable t) {
            DiagLog.e(TAG, "unexpected game-data preparation failure", t);
            result = ExtractResult.ioError("preparing game data", t);
        }

        final List<Delivery> completed;
        synchronized (LOCK) {
            running = false;
            lastResult = result;
            if (result.ok()) {
                preparedDirectory = app.getFilesDir();
                preparedPlan = new LinkedHashMap<>(plan);
            } else {
                preparedDirectory = null;
                preparedPlan = null;
            }
            completed = new ArrayList<>();
            for (Map.Entry<Listener, Long> e : listeners.entrySet()) {
                completed.add(new Delivery(e.getKey(), e.getValue()));
            }
            listeners.clear();
        }
        for (Delivery delivery : completed) {
            postResult(delivery.listener, result, delivery.token);
        }
    }

    private static Long registerListenerLocked(Listener listener) {
        if (listener == null) return null;
        long token = ++nextSubscriptionToken;
        latestSubscriptions.put(listener, token);
        if (running) listeners.put(listener, token);
        return token;
    }

    private static void postResult(Listener listener, ExtractResult result, Long token) {
        if (listener == null || token == null) return;
        MAIN.post(() -> {
            synchronized (LOCK) {
                Long current = latestSubscriptions.get(listener);
                if (current == null || current.longValue() != token.longValue()) return;
                latestSubscriptions.remove(listener);
            }
            listener.onComplete(result);
        });
    }

    private static final class Delivery {
        final Listener listener;
        final long token;
        Delivery(Listener listener, long token) {
            this.listener = listener;
            this.token = token;
        }
    }

    private static ExtractResult extractAssets(Context context, Map<String, Long> plan) {
        final AssetManager assets = context.getAssets();
        final File files = context.getFilesDir();

        try {
            collectAssetPlan(assets, "base", plan);
            if (plan.isEmpty()) {
                return ExtractResult.ioError("listing assets",
                        new IOException("engine resources are missing or empty"));
            }
        } catch (IOException e) {
            return ExtractResult.ioError("listing assets", e);
        }

        long total = 0, alreadyValid = 0;
        for (Map.Entry<String, Long> e : plan.entrySet()) {
            total += e.getValue();
            File dest = destinationFor(files, e.getKey());
            if (dest.isFile() && dest.length() == e.getValue()) alreadyValid += e.getValue();
        }
        setProgress(0, total, 0, plan.size());

        long remaining = total - alreadyValid;
        long usable = files.getUsableSpace();
        if (remaining > 0 && usable - SPACE_HEADROOM < remaining) {
            return ExtractResult.noSpace(remaining + SPACE_HEADROOM, usable);
        }

        long copiedBytes = alreadyValid;
        int copied = 0, skipped = 0;
        byte[] buffer = new byte[65536];
        for (Map.Entry<String, Long> e : plan.entrySet()) {
            String name = e.getKey();
            long size = e.getValue();
            File dest = destinationFor(files, name);
            if (dest.isFile() && dest.length() == size) {
                skipped++;
                setProgress(copiedBytes, total, copied + skipped, plan.size());
                continue;
            }
            try {
                long written = copyAssetAtomic(assets, name, dest, size, buffer);
                if (written != size) return ExtractResult.shortWrite(name, written, size);
                copied++;
                copiedBytes += size;
                setProgress(copiedBytes, total, copied + skipped, plan.size());
            } catch (IOException ex) {
                DiagLog.e(TAG, "extract failed on " + name, ex);
                return ExtractResult.ioError(name, ex);
            }
        }
        DiagLog.i(TAG, "extractAssets: copied=" + copied + " skipped=" + skipped
                + " bytes=" + copiedBytes + "/" + total);
        return ExtractResult.ok(copiedBytes, total, copied, skipped);
    }

    private static void setProgress(long done, long total, int filesDone, int filesTotal) {
        synchronized (LOCK) {
            progress = new Progress(done, total, filesDone, filesTotal);
        }
    }

    private static boolean filesMatch(File root, Map<String, Long> plan) {
        if (plan.isEmpty()) return false;
        for (Map.Entry<String, Long> e : plan.entrySet()) {
            File file = destinationFor(root, e.getKey());
            if (!file.isFile() || file.length() != e.getValue()) return false;
        }
        return true;
    }

    private static File destinationFor(File root, String assetName) {
        File out = root;
        for (String part : assetName.split("/")) out = new File(out, part);
        return out;
    }

    private static void collectAssetPlan(AssetManager assets, String dir,
                                         Map<String, Long> out) throws IOException {
        String[] children = assets.list(dir);
        if (children == null) return;
        for (String child : children) {
            String src = dir + "/" + child;
            long length = assetLength(assets, src);
            if (length >= 0L) out.put(src, length);
            else collectAssetPlan(assets, src, out);
        }
    }

    private static long assetLength(AssetManager assets, String name) {
        try (InputStream in = assets.open(name)) {
            return in.available();
        } catch (IOException notAFile) {
            return -1L;
        }
    }

    private static long copyAssetAtomic(AssetManager assets, String assetName, File dest,
                                        long expected, byte[] buffer) throws IOException {
        File part = new File(dest.getParentFile(), dest.getName() + ".part");
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("cannot create " + parent);
        }
        if (part.exists() && !part.delete()) throw new IOException("stale " + part.getName());
        long written = 0;
        try (InputStream in = assets.open(assetName);
             FileOutputStream out = new FileOutputStream(part)) {
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
                written += n;
            }
            out.flush();
            out.getFD().sync();
        }
        if (written != expected) {
            part.delete();
            return written;
        }
        if (!part.renameTo(dest)) throw new IOException("rename failed for " + dest.getName());
        return written;
    }
}
