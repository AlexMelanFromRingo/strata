package org.alex_melan.strata.cli;

import java.nio.file.FileSystemException;
import java.nio.file.Path;
import java.util.Locale;

/** Wording and number formatting shared by the commands. */
final class Text {

    private Text() {}

    /** What went wrong, in one line: the message, or the exception's name for those that have none. */
    static String message(Throwable t) {
        String message = t.getMessage();
        if (message == null || message.isBlank()) {
            return t.getClass().getSimpleName();
        }
        // NoSuchFileException and its kin carry only a path, which says nothing without the exception's name
        return t instanceof FileSystemException ? t.getClass().getSimpleName() + ": " + message : message;
    }

    /**
     * The reason in a format error of the Anvil reader or the region container, without the parts the report line
     * already says: the path of {@code file} and the chunk's coordinates.
     */
    static String chunkReason(Throwable e, Path file, int localX, int localZ) {
        String reason = message(e);
        reason = reason.replace(" in chunk (" + localX + ", " + localZ + ") of " + file, "");
        reason = reason.replace(" in region file " + file, "");
        reason = reason.replace(file + ": ", "");
        reason = reason.replace("chunk (" + localX + ", " + localZ + ") is ", "");
        return reason.replace(String.valueOf(file), String.valueOf(file.getFileName()));
    }

    /** {@code 1,234,567}. */
    static String count(long n) {
        return String.format(Locale.ROOT, "%,d", n);
    }

    /** {@code 12.3 MiB}. */
    static String size(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        double value = bytes;
        String[] units = {"KiB", "MiB", "GiB", "TiB"};
        int unit = -1;
        while (value >= 1024 && unit < units.length - 1) {
            value /= 1024;
            unit++;
        }
        return String.format(Locale.ROOT, "%.1f %s", value, units[unit]);
    }

    /** {@code 2.50x}; "-" if either size is zero. */
    static String ratio(long before, long after) {
        if (before <= 0 || after <= 0) {
            return "-";
        }
        return String.format(Locale.ROOT, "%.2fx", (double) before / after);
    }

    /** {@code (3,4)} of a slot index ({@code localZ * 32 + localX}). */
    static String chunk(int index) {
        return "chunk (" + (index & 31) + "," + (index >> 5) + ")";
    }
}
