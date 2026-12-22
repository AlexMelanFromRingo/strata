package org.alex_melan.strata.format;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

/**
 * Links to folders: symbolic links, and the junctions and mounted volumes of Windows, which Java does not count as
 * symbolic links. Worlds have their dimensions on other disks through either.
 */
public final class Links {

    private Links() {}

    /**
     * Whether {@code path} itself is a link, wherever it leads. Java calls a junction "other"; so are pipes and devices,
     * and files that a cloud drive has not fetched yet.
     */
    public static boolean isLink(Path path) {
        try {
            BasicFileAttributes own =
                    Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return own.isSymbolicLink() || own.isOther();
        } catch (IOException e) {
            return false;
        }
    }

    /** Whether {@code path} is a link to something that is not there, or that the system does not show. */
    public static boolean isBroken(Path path) {
        return isLink(path) && !Files.exists(path);
    }
}
