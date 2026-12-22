package org.alex_melan.strata.plugin;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Ruling R18: whether another server holds a world, told by its {@code session.lock}. */
class SessionLockTest {

    @TempDir
    Path world;

    @TempDir
    Path scratch;

    @Test
    void aMissingSessionLockIsNotInUse() {
        try (SessionLock lock = SessionLock.probe(world)) {
            assertThat(lock.state()).isEqualTo(SessionLock.State.ABSENT);
            assertThat(lock.inUse()).isFalse();
        }
        assertThat(world.resolve("session.lock")).doesNotExist(); // Paper creates it, never the probe
    }

    @Test
    void aFreeLockIsHeldWhileTheProbeIsOpenAndReleasedAfter() throws Exception {
        Path file = Files.write(world.resolve("session.lock"), new byte[] {(byte) 0xe2, (byte) 0x98, (byte) 0x83});

        try (SessionLock lock = SessionLock.probe(world)) {
            assertThat(lock.state()).isEqualTo(SessionLock.State.FREE);
            assertThat(lock.inUse()).isFalse();
            // no other server can open the world while the guard writes
            assertThat(OtherProcessLock.heldForOthers(file, scratch)).isTrue();
        }

        // released before Paper takes it (in this same JVM)
        try (FileChannel paper = FileChannel.open(file, StandardOpenOption.WRITE);
                FileLock taken = paper.tryLock()) {
            assertThat(taken).isNotNull();
        }
    }

    @Test
    void aLockHeldByAnotherProcessIsInUse() throws Exception {
        Path file = Files.write(world.resolve("session.lock"), new byte[3]);

        try (OtherProcessLock other = OtherProcessLock.hold(file, scratch);
                SessionLock lock = SessionLock.probe(world)) {
            assertThat(lock.state()).isEqualTo(SessionLock.State.HELD_ELSEWHERE);
            assertThat(lock.inUse()).isTrue();
        }
    }

    @Test
    void aLockHeldInThisJvmIsInUseAndTheProbeDoesNotReleaseIt() throws Exception {
        Path file = Files.write(world.resolve("session.lock"), new byte[3]);
        try (FileChannel holder = FileChannel.open(file, StandardOpenOption.WRITE);
                FileLock held = holder.lock()) {

            try (SessionLock lock = SessionLock.probe(world)) {
                assertThat(lock.state()).isEqualTo(SessionLock.State.HELD_IN_THIS_JVM);
                assertThat(lock.inUse()).isTrue();
            }

            // On Linux, closing any channel of the file would drop the holder's lock: the probe must not
            assertThat(held.isValid()).isTrue();
            assertThat(OtherProcessLock.heldForOthers(file, scratch)).isTrue();
        }
    }

    @Test
    void aSessionLockThatCannotBeOpenedIsNotKnownToBeFree() throws IOException {
        Path file = Files.write(world.resolve("session.lock"), new byte[3]);
        Assumptions.assumeTrue(world.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--r--r--"));
        try {
            Assumptions.assumeFalse(Files.isWritable(file), "running as root: permissions do not apply");

            try (SessionLock lock = SessionLock.probe(world)) {
                assertThat(lock.state()).isEqualTo(SessionLock.State.UNKNOWN);
                assertThat(lock.inUse()).isTrue();
                assertThat(lock.describe()).contains("session.lock");
            }
        } finally {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        }
    }
}
