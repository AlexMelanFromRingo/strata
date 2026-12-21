package org.alex_melan.strata.cli;

import java.io.IOException;
import org.alex_melan.strata.format.guard.WorldGuard;

/**
 * What {@code convert} and {@code export} do with the world guard ({@link WorldGuard}, spec 6.6): a world that holds
 * {@code .strata} files must be armed, so that a server without Strata refuses to open it instead of generating new
 * terrain where its chunks are; a world without them is disarmed, so that any server opens it.
 */
final class WorldProtection {

    private WorldProtection() {}

    /**
     * Arms the world before {@code convert} writes its first {@code .strata} file: an interrupted run must not leave a
     * converted region in a world that servers without Strata would open.
     *
     * @return false if the world cannot be armed; the error is reported and nothing may be converted
     */
    static boolean armBeforeConverting(WorldContext ctx) {
        try {
            WorldGuard.arm(ctx.root());
            return true;
        } catch (IOException e) {
            ctx.reporter().error("level.dat: cannot protect the world against servers without Strata ("
                    + Text.message(e) + "), so nothing was converted");
            return false;
        }
    }

    /**
     * After a run: arms the world if it holds {@code .strata} files (whatever the run did) and disarms it if it holds
     * none; tells the user which. A world whose folders cannot all be read stays as it is.
     */
    static void settle(WorldContext ctx) {
        boolean holdsStrataData;
        try {
            holdsStrataData = WorldGuard.hasStrataData(ctx.root());
        } catch (IOException e) {
            ctx.reporter().error("cannot tell whether the world still holds .strata files (" + Text.message(e)
                    + "); its protection against servers without Strata (level.dat) was left as it was");
            return;
        }
        if (holdsStrataData) {
            try {
                WorldGuard.arm(ctx.root());
                ctx.out().println("The world holds .strata files, so it is protected: a server without Strata refuses"
                        + " to open it (level.dat). Run 'strata export' to open it without Strata.");
            } catch (IOException e) {
                ctx.reporter().error("level.dat: the world holds .strata files but cannot be protected against"
                        + " servers without Strata: " + Text.message(e));
            }
            return;
        }
        boolean armed;
        try {
            armed = WorldGuard.isArmed(ctx.root());
        } catch (IOException e) {
            // Nothing to protect: a level.dat that cannot be read is the server's business, not Strata's.
            ctx.reporter().warning("level.dat cannot be read (" + Text.message(e) + "); the world holds no .strata"
                    + " file, so Strata left it as it is");
            return;
        }
        try {
            WorldGuard.disarm(ctx.root()); // also a level.dat_old that is still armed
            if (armed) {
                ctx.out().println("No .strata file is left: level.dat is no longer protected, and the world opens in"
                        + " any server.");
            }
        } catch (IOException e) {
            ctx.reporter().error("level.dat: no .strata file is left, but the protection against servers without"
                    + " Strata cannot be removed: " + Text.message(e));
        }
    }
}
