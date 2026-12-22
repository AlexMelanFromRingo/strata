package org.alex_melan.strata.format.anvil;

import java.util.Optional;

/** Names of region files: {@code r.<x>.<z>.<ext>}, and of the external chunk files {@code c.<x>.<z>.mcc}. */
public final class RegionFileNames {

    private RegionFileNames() {}

    /**
     * The region coordinates in {@code fileName} if it is exactly {@code r.<x>.<z>.<ext>} with canonical decimal
     * integers (no sign other than {@code -}, no leading zeros, no {@code -0}); empty for any other name, so that
     * {@code name(parse(n))} gives {@code n} back and one region never has two names.
     *
     * @param ext the extension, case-sensitive, with or without its leading dot ({@code "mca"} or {@code ".mca"})
     */
    public static Optional<RegionCoords> parse(String fileName, String ext) {
        return parse("r.", fileName, ext);
    }

    /** {@code "r.<x>.<z>.<ext>"}; {@code ext} may be given with or without its leading dot. */
    public static String name(int x, int z, String ext) {
        return "r." + x + "." + z + "." + stripDot(ext);
    }

    /** {@code "c.<chunkX>.<chunkZ>.mcc"}: the file vanilla keeps an oversized chunk in, next to the region file. */
    static String externalChunkName(int chunkX, int chunkZ) {
        return "c." + chunkX + "." + chunkZ + ".mcc";
    }

    /** The chunk coordinates in an external chunk file name, if it is one. */
    public static Optional<RegionCoords> parseExternalChunkName(String fileName) {
        return parse("c.", fileName, "mcc");
    }

    /** The region that holds chunk {@code chunkX}, {@code chunkZ}. */
    public static RegionCoords regionOfChunk(int chunkX, int chunkZ) {
        return new RegionCoords(Math.floorDiv(chunkX, AnvilFormat.SIDE), Math.floorDiv(chunkZ, AnvilFormat.SIDE));
    }

    private static Optional<RegionCoords> parse(String prefix, String fileName, String ext) {
        String suffix = "." + stripDot(ext);
        if (fileName.length() < prefix.length() + 3 + suffix.length()
                || !fileName.startsWith(prefix)
                || !fileName.endsWith(suffix)) {
            return Optional.empty();
        }
        String middle = fileName.substring(prefix.length(), fileName.length() - suffix.length());
        int dot = middle.indexOf('.');
        if (dot < 0 || middle.indexOf('.', dot + 1) >= 0) {
            return Optional.empty();
        }
        Integer x = canonicalInt(middle.substring(0, dot));
        Integer z = canonicalInt(middle.substring(dot + 1));
        return x == null || z == null ? Optional.empty() : Optional.of(new RegionCoords(x, z));
    }

    private static String stripDot(String ext) {
        String bare = ext.startsWith(".") ? ext.substring(1) : ext;
        if (bare.isEmpty()) {
            throw new IllegalArgumentException("empty file extension");
        }
        return bare;
    }

    /** {@code 0} or {@code -?[1-9][0-9]*} in the int range, as an Integer; else null. */
    private static Integer canonicalInt(String s) {
        int start = s.startsWith("-") ? 1 : 0;
        int digits = s.length() - start;
        if (digits == 0 || digits > 10) {
            return null;
        }
        for (int i = start; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return null;
            }
        }
        if (s.charAt(start) == '0' && (digits > 1 || start == 1)) {
            return null; // leading zero or "-0"
        }
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
