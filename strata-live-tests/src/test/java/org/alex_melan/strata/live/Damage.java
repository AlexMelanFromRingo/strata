package org.alex_melan.strata.live;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.IntPredicate;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.RegionContainer;

/**
 * Bit rot in a {@code .strata} file, for the quarantine scenarios: the body of a slot's latest record gets one byte
 * flipped, so its body checksum fails while its header stays valid. The record with the highest offset is never
 * damaged: a damaged record must be followed by an intact one, else the container treats it as a torn tail and rolls
 * it back (ruling R7) instead of reporting it.
 */
final class Damage {

    /** A damaged record: its slot and where it was. */
    record Damaged(Path file, int index, long offset) {}

    private Damage() {}

    /** Damages the latest record of every chunk slot (not tombstones) that {@code which} accepts. */
    static List<Damaged> damage(Path file, int regionX, int regionZ, IntPredicate which) throws IOException {
        List<ChunkEntry> entries = new ArrayList<>();
        try (RegionContainer c = RegionContainer.openReadOnly(file, regionX, regionZ)) {
            for (int index : c.presentIndexes().toArray()) {
                ChunkEntry e = c.entry(index % 32, index / 32).orElseThrow();
                if (!e.tombstone() && !e.corrupted() && e.bodyLength() > 0) {
                    entries.add(e);
                }
            }
        }
        entries.sort(Comparator.comparingLong(ChunkEntry::offset));
        if (!entries.isEmpty()) {
            entries.removeLast();
        }
        List<Damaged> damaged = new ArrayList<>();
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            for (ChunkEntry e : entries) {
                if (!which.test(e.index())) {
                    continue;
                }
                long at = e.offset() + 32 + e.bodyLength() / 2;
                ByteBuffer one = ByteBuffer.allocate(1);
                ch.read(one, at);
                one.flip();
                byte b = one.get();
                ch.write(ByteBuffer.wrap(new byte[] {(byte) (b ^ 0x5A)}), at);
                damaged.add(new Damaged(file, e.index(), e.offset()));
            }
            ch.force(true);
        }
        return damaged;
    }
}
