package org.alex_melan.strata.format;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.alex_melan.strata.format.container.FailingForceChannel;
import org.alex_melan.strata.format.testutil.TestFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FolderSyncTest {

    private static FolderSync.Opener failingWith(IOException e) {
        return (p, o) -> new FailingForceChannel(TestFiles.openFolder(p, o), e);
    }

    @Test
    void aFolderThatCannotBeOpenedOrForcedOnThisPlatformIsNotAnError(@TempDir Path dir) {
        Path file = dir.resolve("a");
        assertThatCode(() -> FolderSync.forceEntryOf(file, (p, o) -> { // Windows
            throw new AccessDeniedException(p.toString());
        })).doesNotThrowAnyException();
        assertThatCode(() -> FolderSync.forceEntryOf(file, failingWith(new IOException("Invalid argument"))))
                .doesNotThrowAnyException();
    }

    @Test
    void aDiskErrorIsReported(@TempDir Path dir) {
        assertThatThrownBy(() -> FolderSync.forceEntryOf(dir.resolve("a"),
                        failingWith(new IOException("Input/output error"))))
                .isInstanceOf(IOException.class)
                .hasMessageContaining(dir.toString())
                .hasMessageContaining("Input/output error");
    }

    @Test
    void anyFailureIsReportedForAFolderThatWasForcedBefore(@TempDir Path dir) throws IOException {
        Path sub = Files.createDirectory(dir.resolve("sub"));
        FolderSync.forceEntryOf(sub.resolve("a"), TestFiles::openFolder);
        // e.g. a message in another language
        assertThatThrownBy(() -> FolderSync.forceEntryOf(sub.resolve("a"), failingWith(new IOException("Fehler"))))
                .isInstanceOf(IOException.class);
    }

    @Test
    void anInterruptIsPassedOn(@TempDir Path dir) {
        assertThatThrownBy(() -> FolderSync.forceEntryOf(dir.resolve("a"),
                        failingWith(new ClosedByInterruptException())))
                .isInstanceOf(ClosedByInterruptException.class);
        assertThat(dir).exists();
    }
}
