package org.alex_melan.strata.live;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.alex_melan.strata.format.guard.WorldGuard;

/**
 * Looks at a world's {@code level.dat} all the time, from another process than the server's, and remembers every moment
 * at which a server without Strata would have opened the world: the file it would read ({@code level.dat}, or
 * {@code level.dat_old} without it) is there and not armed. It looks about once a millisecond; what it never sees is
 * no proof on its own, but the windows of mode A last tens of milliseconds to minutes.
 */
final class ArmedWatch implements AutoCloseable {

    private final Path world;
    private final Thread thread;
    private final AtomicLong looks = new AtomicLong();
    private final AtomicLong versions = new AtomicLong();
    private final AtomicLong absent = new AtomicLong();
    private final List<String> unarmed = new CopyOnWriteArrayList<>();
    private volatile boolean closed;

    ArmedWatch(Path world) {
        this.world = world;
        this.thread = new Thread(this::watch, "armed-watch");
        thread.setDaemon(true);
        thread.start();
    }

    private void watch() {
        Object seen = null;
        while (!closed) {
            try {
                Object now = version();
                if (now == null) {
                    if (seen != null) {
                        absent.incrementAndGet(); // it had a level.dat before: Paper's own folder swap
                    }
                } else if (!now.equals(seen)) { // reading 0.5 KiB of NBT only for a new file
                    boolean armed = WorldGuard.isArmed(world);
                    if (!now.equals(version())) {
                        continue; // replaced meanwhile: look again
                    }
                    seen = now;
                    versions.incrementAndGet();
                    if (!armed) {
                        unarmed.add(java.time.LocalTime.now() + " " + now);
                    }
                }
                looks.incrementAndGet();
                Thread.sleep(1);
            } catch (IOException e) {
                // between two renames, or the folder itself is being replaced
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Which file a server would read now; null if there is none. */
    private Object version() throws IOException {
        for (String name : new String[] {WorldGuard.LEVEL_DAT, WorldGuard.LEVEL_DAT_OLD}) {
            Path file = world.resolve(name);
            if (Files.exists(file)) {
                return LiveScenariosTest.version(file);
            }
        }
        return null;
    }

    /** The unarmed files seen so far. */
    List<String> unarmed() {
        return List.copyOf(unarmed);
    }

    /** How many different {@code level.dat} files were seen. */
    long versions() {
        return versions.get();
    }

    /** For {@code observations.txt}. */
    String summary() {
        return versions + " versions of level.dat seen in " + looks + " looks, " + unarmed.size() + " unarmed, "
                + absent + " looks without any level.dat";
    }

    @Override
    public void close() {
        closed = true;
        thread.interrupt();
    }
}
