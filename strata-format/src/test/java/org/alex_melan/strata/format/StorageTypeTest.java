package org.alex_melan.strata.format;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class StorageTypeTest {

    @Test
    void dirNamesMatchMinecraftFolders() {
        assertThat(StorageType.CHUNK.dirName()).isEqualTo("region");
        assertThat(StorageType.ENTITIES.dirName()).isEqualTo("entities");
        assertThat(StorageType.POI.dirName()).isEqualTo("poi");
    }

    @Test
    void fromDirNameFindsTypesAndRejectsUnknownNames() {
        for (StorageType type : StorageType.values()) {
            assertThat(StorageType.fromDirName(type.dirName())).contains(type);
        }
        assertThat(StorageType.fromDirName("DIM-1")).isEmpty();
        assertThat(StorageType.fromDirName("Region")).isEmpty();
        assertThat(StorageType.fromDirName("")).isEmpty();
    }
}
