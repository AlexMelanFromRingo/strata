package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Size and modification time of an {@code .mca} file and of its {@code .mcc} files, taken before they are read. If
 * they differ right before the originals are deleted, someone wrote to them in the meantime and what was proven no
 * longer is what would be deleted.
 */
final class FileStates {

    private record State(Path path, long size, FileTime modified) {}

    private final Path mca;
    private final List<State> states;

    private FileStates(Path mca, List<State> states) {
        this.mca = mca;
        this.states = states;
    }

    /** @param externals the {@code .mcc} files of the region ({@link WorldContext#externalFiles}) */
    static FileStates of(Path mca, List<Path> externals) throws IOException {
        List<State> states = new ArrayList<>();
        states.add(state(mca));
        for (Path external : externals) {
            states.add(state(external));
        }
        return new FileStates(mca, states);
    }

    private static State state(Path file) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
        return new State(file, attributes.size(), attributes.lastModifiedTime());
    }

    /** Bytes of the {@code .mca} file and its {@code .mcc} files. */
    long totalBytes() {
        return states.stream().mapToLong(State::size).sum();
    }

    /** The {@code .mcc} files, which belong to the {@code .mca} file and go with it. */
    List<Path> externals() {
        return states.stream().skip(1).map(State::path).toList();
    }

    /** @throws IOException if any of the files was changed or removed since they were looked at */
    void requireUnchanged() throws IOException {
        requireUnchanged("converted");
    }

    /**
     * @param what what is being done to the region, in the past tense: {@code "converted"} or {@code "exported"}
     * @throws IOException if any of the files was changed or removed since they were looked at. (A server that adds an
     *     {@code .mcc} file changes the {@code .mca}, too.)
     */
    void requireUnchanged(String what) throws IOException {
        List<State> now = new ArrayList<>();
        try {
            for (State state : states) {
                now.add(state(state.path()));
            }
        } catch (NoSuchFileException removed) {
            // fewer states than before
        }
        if (!now.equals(states)) {
            throw new IOException(mca.getFileName() + " (or one of its .mcc files) changed while it was being " + what
                    + ": is a server running on this world? Nothing was deleted or replaced");
        }
    }
}
