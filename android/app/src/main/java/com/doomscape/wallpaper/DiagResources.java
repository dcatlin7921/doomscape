package com.doomscape.wallpaper;

import android.content.Context;
import android.os.Build;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

/**
 * Cheap readings of the process's own resource use, and of the device state it
 * is running in.
 *
 * WHY THIS EXISTS
 *
 * The roadmap has carried "no recorded soak, RSS/fd measurements, or battery
 * figure" as an open gap for several releases. That is not a missing
 * measurement so much as a missing instrument: nothing in the app could say how
 * large it had grown or how many descriptors it held, so a slow leak was only
 * visible as a system kill with nothing recorded before it.
 *
 * Everything here is read from /proc or from a framework getter — no
 * allocation of consequence, no wakeups, no permissions. That matters: this is
 * called from a wallpaper that may be sampled for days, and an instrument that
 * changes the thing it measures is worse than none.
 *
 * Deliberately never throws. A reading that cannot be taken returns -1, which
 * is a distinct answer from zero and is reported as such rather than as "0 KB",
 * so a missing measurement cannot be mistaken for an idle process.
 */
public final class DiagResources {

    private DiagResources() {}

    /** Page size in bytes, or 4096 when it cannot be read. */
    private static long pageSize() {
        try {
            long sz = android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE);
            if (sz > 0) return sz;
        } catch (Throwable ignored) {
            // Fall through: the usual value on every Android ABI.
        }
        return 4096L;
    }

    /**
     * Resident set size in kilobytes, or -1 when unreadable.
     *
     * From /proc/self/statm's second field rather than VmRSS in status: statm is
     * a single small read, and this is called on a schedule.
     */
    public static long rssKb() {
        BufferedReader r = null;
        try {
            r = new BufferedReader(new FileReader("/proc/self/statm"), 128);
            String line = r.readLine();
            if (line == null) return -1;
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 2) return -1;
            long pages = Long.parseLong(parts[1]);
            return (pages * pageSize()) / 1024L;
        } catch (Throwable t) {
            return -1;
        } finally {
            close(r);
        }
    }

    /** Virtual size in kilobytes, or -1. The first statm field. */
    public static long vmKb() {
        BufferedReader r = null;
        try {
            r = new BufferedReader(new FileReader("/proc/self/statm"), 128);
            String line = r.readLine();
            if (line == null) return -1;
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 1) return -1;
            return (Long.parseLong(parts[0]) * pageSize()) / 1024L;
        } catch (Throwable t) {
            return -1;
        } finally {
            close(r);
        }
    }

    /**
     * Open file descriptors, or -1.
     *
     * The leak to watch for in this app specifically: every engine frame read,
     * checkpoint write and screenshot capture opens something, and a native
     * thread that dies holding a descriptor is invisible until the process hits
     * its limit and stops being able to open anything at all.
     */
    public static int fdCount() {
        try {
            File dir = new File("/proc/self/fd");
            String[] names = dir.list();
            return names == null ? -1 : names.length;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** Thread count, or -1. */
    public static int threadCount() {
        BufferedReader r = null;
        try {
            r = new BufferedReader(new FileReader("/proc/self/status"), 2048);
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("Threads:")) {
                    return Integer.parseInt(line.substring(8).trim());
                }
            }
            return -1;
        } catch (Throwable t) {
            return -1;
        } finally {
            close(r);
        }
    }

    /** Peak RSS in kilobytes, or -1. Shows a high-water mark statm cannot. */
    public static long peakRssKb() {
        BufferedReader r = null;
        try {
            r = new BufferedReader(new FileReader("/proc/self/status"), 2048);
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("VmHWM:")) {
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length >= 2) return Long.parseLong(parts[1]);
                }
            }
            return -1;
        } catch (Throwable t) {
            return -1;
        } finally {
            close(r);
        }
    }

    /** One line of process resources: "rss=… peak=… fd=… threads=…". */
    public static String processSummary() {
        return "rss=" + rssKb() + "kB"
                + " peak=" + peakRssKb() + "kB"
                + " vm=" + vmKb() + "kB"
                + " fd=" + fdCount()
                + " threads=" + threadCount();
    }

    /**
     * One line of device state: battery, charging and thermal status.
     *
     * Thermal is the one that matters most for this app. The engine is the
     * largest sustained load the wallpaper can place on the device, and the
     * first sign of trouble on a real phone is the platform throttling rather
     * than anything the app can see from inside.
     */
    public static String deviceSummary(Context ctx) {
        if (ctx == null) return "battery=? charging=? thermal=?";
        return "battery=" + batteryPercent(ctx) + "%"
                + " charging=" + isCharging(ctx)
                + " thermal=" + thermalStatus(ctx);
    }

    /** Battery percentage, or -1. */
    public static int batteryPercent(Context ctx) {
        try {
            android.os.BatteryManager bm = (android.os.BatteryManager)
                    ctx.getSystemService(Context.BATTERY_SERVICE);
            if (bm == null) return -1;
            int pct = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
            return (pct < 0 || pct > 100) ? -1 : pct;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** Whether the device is charging, or null when unknown. */
    public static Boolean isCharging(Context ctx) {
        try {
            android.os.BatteryManager bm = (android.os.BatteryManager)
                    ctx.getSystemService(Context.BATTERY_SERVICE);
            if (bm == null) return null;
            if (Build.VERSION.SDK_INT >= 23) return bm.isCharging();
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Thermal status as a readable name, or "unknown".
     *
     * Named rather than numeric because the numbers are meaningless without the
     * framework's constant table to hand, and the point of the log line is that
     * a reader can act on it. Names match PowerManager's constants, lowercased.
     */
    public static String thermalStatus(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT < 29) return "unsupported";
            android.os.PowerManager pm = (android.os.PowerManager)
                    ctx.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return "unknown";
            switch (pm.getCurrentThermalStatus()) {
                case android.os.PowerManager.THERMAL_STATUS_NONE: return "none";
                case android.os.PowerManager.THERMAL_STATUS_LIGHT: return "light";
                case android.os.PowerManager.THERMAL_STATUS_MODERATE: return "moderate";
                case android.os.PowerManager.THERMAL_STATUS_SEVERE: return "severe";
                case android.os.PowerManager.THERMAL_STATUS_CRITICAL: return "critical";
                case android.os.PowerManager.THERMAL_STATUS_EMERGENCY: return "emergency";
                case android.os.PowerManager.THERMAL_STATUS_SHUTDOWN: return "shutdown";
                default: return "unknown";
            }
        } catch (Throwable t) {
            return "unknown";
        }
    }

    private static void close(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Throwable ignored) {
            // A failed close on a read-only /proc file is not actionable.
        }
    }
}
