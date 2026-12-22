package org.alex_melan.strata.live;

import java.io.IOException;
import java.nio.file.Path;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

/** Reads the {@code jdk.FileForce} events of a flight recording made by a server. */
final class Jfr {

    private Jfr() {}

    /** {@code FileChannel.force} calls on files whose path ends with {@code suffix}. */
    static long forces(Path recording, String suffix) throws IOException {
        long n = 0;
        try (RecordingFile file = new RecordingFile(recording)) {
            while (file.hasMoreEvents()) {
                RecordedEvent event = file.readEvent();
                if (!event.getEventType().getName().equals("jdk.FileForce")) {
                    continue;
                }
                String path = event.getString("path");
                if (path != null && path.endsWith(suffix)) {
                    n++;
                }
            }
        }
        return n;
    }
}
