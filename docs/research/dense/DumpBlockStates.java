import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.shapes.Shapes;

/**
 * Lists every block state of a Minecraft version with the properties that the dense codec predicts light and height
 * maps from, one line each: name, flags (1 default state, 2 air, 4 blocks motion, 8 fluid, 16 leaves), how much light
 * it takes away, how much it emits, the faces that stop light (bit i is the direction with the 3D data value i).
 * {@link DenseTool} puts the lists of two versions into a model.
 *
 * <pre>
 * java -cp &lt;the server's classes and libraries&gt; docs/research/dense/DumpBlockStates.java states-26.3.txt
 * </pre>
 */
public class DumpBlockStates {

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        int count = 0;
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(Path.of(args[0])))) {
            for (Block block : BuiltInRegistries.BLOCK) {
                String id = BuiltInRegistries.BLOCK.getKey(block).toString();
                for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                    boolean directional = state.useShapeForLightOcclusion() && state.canOcclude();
                    int faces = 0;
                    for (Direction d : Direction.values()) {
                        if (directional && Shapes.faceShapeOccludes(Shapes.empty(), state.getFaceOcclusionShape(d))) {
                            faces |= 1 << d.get3DDataValue();
                        }
                    }
                    int flags = (state == block.defaultBlockState() ? 1 : 0)
                            | (state.isAir() ? 2 : 0)
                            | (state.blocksMotion() ? 4 : 0)
                            | (state.getFluidState().isEmpty() ? 0 : 8)
                            | (block instanceof LeavesBlock ? 16 : 0);
                    out.println(id + properties(state) + "\t" + flags + "\t" + state.getLightDampening() + "\t"
                            + state.getLightEmission() + "\t" + faces);
                    count++;
                }
            }
        }
        System.out.println(count + " states");
        System.exit(0);
    }

    /** {@code [key=value,...]} with sorted keys, or nothing. */
    private static String properties(BlockState state) {
        Map<String, String> values = new TreeMap<>();
        for (Property<?> property : state.getProperties()) {
            values.put(property.getName(), value(state, property));
        }
        return values.isEmpty() ? "" : values.toString().replace('{', '[').replace('}', ']').replace(", ", ",");
    }

    private static <T extends Comparable<T>> String value(BlockState state, Property<T> property) {
        return property.getName(state.getValue(property));
    }
}
