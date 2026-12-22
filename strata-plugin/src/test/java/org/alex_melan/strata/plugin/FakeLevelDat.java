package org.alex_melan.strata.plugin;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Stands in for Paper's {@code CompoundTag} ({@link LevelDatHooks} finds its methods by name): mode B without a server.
 * The hooks run on Paper's real classes in the adapters' {@code agentTest}.
 */
public final class FakeLevelDat {

    private final Map<String, Object> values = new HashMap<>();

    static LevelDatHooks hooks(GuardLog log) {
        try {
            return new LevelDatHooks(new LevelDatHooks.PaperNbt(FakeLevelDat.class), log);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** The series Paper gets when it reads a {@code level.dat} of {@code world} that names {@code series} on disk. */
    static String read(LevelDatHooks hooks, Path world, String series) {
        return ((FakeLevelDat) hooks.reading(world.resolve("level.dat"), of(series))).series();
    }

    /** The series that goes to disk when Paper writes the {@code level.dat} of {@code world}. */
    static String written(LevelDatHooks hooks, Path world, String series) {
        FakeLevelDat root = of(series);
        String written = ((FakeLevelDat) hooks.writing(world, root)).series();
        if (!root.series().equals(series)) {
            throw new AssertionError("the hook changed Paper's own tag, which Paper may go on using");
        }
        return written;
    }

    private static FakeLevelDat of(String series) {
        FakeLevelDat version = new FakeLevelDat();
        version.values.put("Series", series);
        FakeLevelDat data = new FakeLevelDat();
        data.values.put("Version", version);
        FakeLevelDat root = new FakeLevelDat();
        root.values.put("Data", data);
        return root;
    }

    private String series() {
        return getCompound("Data").orElseThrow().getCompound("Version").orElseThrow().getString("Series")
                .orElseThrow();
    }

    public Optional<FakeLevelDat> getCompound(String key) {
        return values.get(key) instanceof FakeLevelDat tag ? Optional.of(tag) : Optional.empty();
    }

    public Optional<String> getString(String key) {
        return values.get(key) instanceof String s ? Optional.of(s) : Optional.empty();
    }

    public void putString(String key, String value) {
        values.put(key, value);
    }

    public FakeLevelDat copy() {
        FakeLevelDat copy = new FakeLevelDat();
        values.forEach((k, v) -> copy.values.put(k, v instanceof FakeLevelDat tag ? tag.copy() : v));
        return copy;
    }
}
