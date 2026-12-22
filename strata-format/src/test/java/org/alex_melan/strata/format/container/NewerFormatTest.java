package org.alex_melan.strata.format.container;

import static java.nio.file.StandardOpenOption.APPEND;
import static org.alex_melan.strata.format.container.RegionContainerTest.randomChunk;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.alex_melan.strata.format.NewerFormatException;
import org.alex_melan.strata.format.container.RecordCodec.RecordType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A chunk codec that this version does not know is no damage: the whole file is refused, and stays as it is. */
class NewerFormatTest {

    @Test
    void aFileWithAnUnknownCodecIsRefusedUntouched(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        try (RegionContainer region = RegionContainer.open(file, 0, 0, ContainerOptions.DEFAULT)) {
            region.write(1, 0, randomChunk(1, 100), 1);
        }
        long nonce = RecordCodec.decodeFileHeader(Arrays.copyOf(Files.readAllBytes(file), 64)).nonce();
        byte[] body = {1, 2, 3};
        Files.write(file, RecordCodec.encodeRecordHeader(nonce, RecordType.CHUNK, 99, 2, 0, 1, 10, body), APPEND);
        Files.write(file, body, APPEND);
        byte[] before = Files.readAllBytes(file);

        assertThatThrownBy(() -> RegionContainer.open(file, 0, 0, ContainerOptions.DEFAULT))
                .isInstanceOf(NewerFormatException.class)
                .hasMessageContaining("newer version of Strata")
                .hasMessageContaining("codec 99");
        assertThatThrownBy(() -> RegionContainer.openReadOnly(file, 0, 0)).isInstanceOf(NewerFormatException.class);

        assertThat(Files.readAllBytes(file)).isEqualTo(before);
    }
}
