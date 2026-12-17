package org.alex_melan.strata.format;

import java.util.Optional;

/** The three kinds of per-region data in a Minecraft world, each living in its own folder next to {@code level.dat}. */
public enum StorageType {
    CHUNK("region"),
    ENTITIES("entities"),
    POI("poi");

    private final String dirName;

    StorageType(String dirName) {
        this.dirName = dirName;
    }

    /** Name of the folder that holds this type's region files, e.g. {@code region}. */
    public String dirName() {
        return dirName;
    }

    /** The type stored in a folder with the given name (case-sensitive), or empty for any other folder. */
    public static Optional<StorageType> fromDirName(String dirName) {
        for (StorageType type : values()) {
            if (type.dirName.equals(dirName)) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }
}
