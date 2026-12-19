package org.alex_melan.strata.cli;

import java.io.IOException;
import java.util.List;

/**
 * A region cannot be processed because of what is in its files. Each line is a complete report, normally
 * {@code <storage dir>/<file> chunk (x,z): <reason>}. The region is skipped; the others go on.
 */
final class RegionFailure extends IOException {

    private static final long serialVersionUID = 1L;

    private final transient List<String> lines;

    RegionFailure(List<String> lines) {
        super(lines.isEmpty() ? "region failed" : lines.get(0));
        this.lines = List.copyOf(lines);
    }

    RegionFailure(String line) {
        this(List.of(line));
    }

    List<String> lines() {
        return lines;
    }
}
