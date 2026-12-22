package org.alex_melan.strata.format.testutil;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Random;
import org.alex_melan.strata.format.nbt.ArrayTags.LongArrayTag;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.ListTag;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.NumericTags.ByteTag;
import org.alex_melan.strata.format.nbt.NumericTags.IntTag;
import org.alex_melan.strata.format.nbt.StringTag;

/** Invented chunks that the dense codec stores in less space than zstd, for the tests of every module. */
public final class Terrain {

    private Terrain() {}

    /** A chunk with blocks as Minecraft stores them: hills of deepslate, stone, dirt and grass with round caves. */
    public static byte[] chunk(int chunkX, int chunkZ) throws IOException {
        String[] names = {"air", "stone", "dirt", "grass_block", "deepslate"};
        ListTag sections = new ListTag();
        for (int s = -4; s < 8; s++) {
            long[] data = new long[256];
            for (int i = 0; i < 4096; i++) {
                double x = chunkX * 16 + (i & 15);
                double z = chunkZ * 16 + (i >> 4 & 15);
                int y = s * 16 + (i >> 8);
                int depth = (int) (55 + 20 * noise(x / 16, 0, z / 16)) - y;
                boolean cave = noise(x / 7, y / 5.0, z / 7) > 0.65;
                long block = depth < 0 ? 0 : depth == 0 ? 3 : depth < 4 ? 2 : cave ? 0 : y < 0 ? 4 : 1;
                data[i >> 4] |= block << (i & 15) * 4;
            }
            ListTag palette = new ListTag();
            for (String name : names) {
                palette.add(new CompoundTag().put("Name", new StringTag("minecraft:" + name)));
            }
            CompoundTag blocks = new CompoundTag().put("palette", palette).put("data", new LongArrayTag(data));
            sections.add(new CompoundTag().put("Y", new ByteTag((byte) s)).put("block_states", blocks));
        }
        CompoundTag root = new CompoundTag()
                .put("DataVersion", new IntTag(4671))
                .put("xPos", new IntTag(chunkX))
                .put("yPos", new IntTag(-4))
                .put("zPos", new IntTag(chunkZ))
                .put("Status", new StringTag("minecraft:full"))
                .put("sections", sections);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        NbtIo.writeNamedRoot(new DataOutputStream(bytes), "", root);
        return bytes.toByteArray();
    }

    /** Random numbers from 0 to 1 at the whole coordinates, with smooth transitions between them. */
    private static double noise(double x, double y, double z) {
        double sum = 0;
        for (int corner = 0; corner < 8; corner++) {
            int cx = (int) Math.floor(x) + (corner & 1);
            int cy = (int) Math.floor(y) + (corner >> 1 & 1);
            int cz = (int) Math.floor(z) + (corner >> 2);
            double weight = (1 - Math.abs(x - cx)) * (1 - Math.abs(y - cy)) * (1 - Math.abs(z - cz));
            sum += weight * new Random((cx * 73_856_093L ^ cy * 19_349_663L ^ cz * 83_492_791L) * 31).nextDouble();
        }
        return sum;
    }
}
