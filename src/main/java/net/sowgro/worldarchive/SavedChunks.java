package net.sowgro.worldarchive;

import java.io.DataInputStream;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A snapshot of the Anvil location tables, including holes inside region files.
 */
final class SavedChunks {
    record Pos(int x, int z) {
        /**
         * Computes the squared horizontal distance from the origin.
         *
         * @return the sum of the squared coordinates
         */
        double distanceSquared() {
            return (double) x * x + (double) z * z;
        }
    }

    private static final Pattern REGION = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");
    private final Map<Pos, BitSet> regions = new HashMap<>();

    /**
     * Indexes saved chunks whose location-table entries fall within their region files.
     *
     * @param directory directory containing Anvil region files
     * @return the saved chunk index
     * @throws IOException if the index cannot be read or contains no saved chunks
     */
    static SavedChunks read(Path directory) throws IOException {
        SavedChunks chunks = new SavedChunks();
        try (var files = Files.newDirectoryStream(directory, "*.mca")) {
            for (Path file : files) {
                var name = REGION.matcher(file.getFileName().toString());
                if (!name.matches()) continue;
                var region = new Pos(Integer.parseInt(name.group(1)), Integer.parseInt(name.group(2)));
                var present = new BitSet(1024);
                long sectors = Files.size(file) / 4096;
                try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
                    for (int i = 0; i < 1024; i++) {
                        int entry = in.readInt();
                        int start = entry >>> 8;
                        int length = entry & 255;
                        if (start >= 2 && length > 0 && (long) start + length <= sectors) present.set(i);
                    }
                }
                if (!present.isEmpty()) chunks.regions.put(region, present);
            }
        }
        if (chunks.regions.isEmpty()) throw new IOException("This archive contains no saved chunks.");
        return chunks;
    }

    /**
     * Checks the saved location table for a chunk.
     *
     * @param x chunk X coordinate
     * @param z chunk Z coordinate
     * @return whether the chunk has an indexed entry
     */
    boolean contains(int x, int z) {
        BitSet present = regions.get(new Pos(x >> 5, z >> 5));
        return present != null && present.get((x & 31) + 32 * (z & 31));
    }

    /**
     * Visits regions in order of distance from the origin, then saved chunks within each region
     * in distance order.
     *
     * @return an iterator over candidate entry chunks
     */
    Iterator<Pos> entryCandidates() {
        return regions.entrySet().stream().sorted(Map.Entry.comparingByKey(
                Comparator.comparingDouble(Pos::distanceSquared))).flatMap(entry ->
                entry.getValue().stream().mapToObj(i -> new Pos(
                                entry.getKey().x * 32 + (i & 31), entry.getKey().z * 32 + (i >> 5)))
                        .sorted(Comparator.comparingDouble(Pos::distanceSquared))).iterator();
    }
}
