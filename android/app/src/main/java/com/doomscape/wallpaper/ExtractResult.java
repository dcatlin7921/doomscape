package com.doomscape.wallpaper;

/** Outcome of an asset extraction, with the real reason when it fails. */
public final class ExtractResult {
    public static final int OK = 0, ALREADY_RUNNING = 1, NO_SPACE = 2,
            IO_ERROR = 3, SHORT_WRITE = 4;

    public final int code;
    public final String message;
    public final long bytesCopied, bytesTotal, bytesFree;
    public final int filesCopied, filesSkipped;

    private ExtractResult(int code, String message, long copied, long total,
                          long free, int nCopied, int nSkipped) {
        this.code = code;
        this.message = message;
        this.bytesCopied = copied;
        this.bytesTotal = total;
        this.bytesFree = free;
        this.filesCopied = nCopied;
        this.filesSkipped = nSkipped;
    }

    public boolean ok() { return code == OK || code == ALREADY_RUNNING; }

    static ExtractResult ok(long copied, long total, int nCopied, int nSkipped) {
        return new ExtractResult(OK, "Game data ready.", copied, total, 0, nCopied, nSkipped);
    }

    static ExtractResult running() {
        return new ExtractResult(ALREADY_RUNNING, "Extraction is already in progress...",
                0, 0, 0, 0, 0);
    }

    static ExtractResult noSpace(long need, long free) {
        return new ExtractResult(NO_SPACE, "Not enough storage: need " + mb(need)
                + " MB, " + mb(free) + " MB free. Free some space and try again.",
                need, free, free, 0, 0);
    }

    static ExtractResult ioError(String what, Throwable t) {
        return new ExtractResult(IO_ERROR, "Extraction failed on " + what + ": " + t + ".",
                0, 0, 0, 0, 0);
    }

    static ExtractResult shortWrite(String name, long got, long want) {
        return new ExtractResult(SHORT_WRITE, "Extraction of " + name + " wrote "
                + got + " of " + want + " bytes. Check storage space.",
                got, want, 0, 0, 0);
    }

    private static long mb(long bytes) { return (bytes + 999_999L) / 1_000_000L; }
}
